package com.coda.mobileui.core

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * 豆包网页版匿名 ASR 反代。
 *
 * 移植自 kuxiaowo/wechat-asr-bridge（MIT License）的
 * `experiments/doubao_asr/client.py` 与 `doubao_backend.py`，去掉了它依赖的
 * Windows / Frida / 微信客户端部分，只保留「网页匿名身份 + 语音 WebSocket」。
 *
 * 流程与参考实现一致：
 *   1. GET https://www.doubao.com/chat/ ，从 window._ROUTER_DATA 里取
 *      `chat_layout.launchCore.web_id`（游客设备标识）与 pc_version、aid。
 *   2. 连 wss://frontier-audio-web-ws.doubao.com/api/v2/sami/voicegenie，
 *      query 里带上上面那套 context。
 *   3. StartTask → TaskStarted → StartSession → SessionStarted →
 *      TaskRequest（PCM 分片，按实时速率发）→ EndASR → ASREnded →
 *      FinishSession → SessionFinished，只取 is_interim=false 的最终文本。
 *
 * 音频要求：单声道 16kHz PCM16。参考实现只接受这种输入，服务端也只接受这种。
 * 本类不做重采样，调用方负责把录音转成该格式。
 */
object DoubaoAsr {
    private const val TAG = "DoubaoAsr"

    private const val HOMEPAGE = "https://www.doubao.com/chat/"
    private const val GATEWAY = "wss://frontier-audio-web-ws.doubao.com/api/v2/sami/voicegenie"

    /** 网页前端里的公开应用标识，不是账号 API Key。 */
    private const val APP_KEY = "GOqQpfo1fO7slHv8"

    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/155.0.0.0 Safari/537.36"

    /** 参考实现的上限，超过就拒绝，避免把大文件直接推给服务端。 */
    const val MAX_AUDIO_BYTES = 25 * 1024 * 1024

    /** 每片 3200 字节 = 100ms 的 16kHz PCM16。 */
    private const val CHUNK_BYTES = 3200

    /** 喂音频与 16kHz 单声道 PCM16 的换算：字节 / 32000 = 秒。 */
    private const val BYTES_PER_SECOND = 32000

    class AsrError(
        message: String,
    ) : Exception(message)

    /** 转写结果。 */
    data class Transcription(
        val text: String,
        val durationSec: Double,
        val elapsedMs: Long,
    )

    private val http: OkHttpClient by lazy {
        OkHttpClient
            .Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()
    }

    /**
     * 取一次游客身份。
     *
     * 每次调用都用全新的内存会话，不读也不写任何 Cookie 文件，不借用浏览器资料。
     * 首页返回的 Cookie 与 ttwid 不转发给语音连接（与参考实现一致）。
     */
    /**
     * 网关查询串：键排序后逐个 URL 编码。
     * start() 与 transcribePcm() 原先各写一份，改一处忘另一处就会签名不一致（#263）。
     */
    private fun gatewayQuery(context: JSONObject): String =
        buildString {
            val names = mutableListOf<String>()
            val it = context.keys()
            while (it.hasNext()) names += it.next()
            names.sorted().forEachIndexed { index, key ->
                if (index > 0) append('&')
                append(java.net.URLEncoder.encode(key, "UTF-8"))
                append('=')
                append(java.net.URLEncoder.encode(context.optString(key), "UTF-8"))
            }
        }

    fun bootstrapGuest(timeoutSec: Long = 15): JSONObject {
        val req =
            Request
                .Builder()
                .url(HOMEPAGE)
                .header("User-Agent", USER_AGENT)
                .header("Accept-Language", "zh-CN,zh;q=0.9")
                .build()
        val html =
            try {
                http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        throw AsrError("访问豆包首页失败：HTTP ${resp.code}")
                    }
                    resp.body?.string() ?: ""
                }
            } catch (e: AsrError) {
                throw e
            } catch (e: Exception) {
                throw AsrError("访问豆包首页失败（${e.javaClass.simpleName}: ${e.message}）")
            }
        if (html.isBlank()) throw AsrError("豆包首页返回空内容")

        val marker =
            Regex("window\\._ROUTER_DATA\\s*=\\s*").find(html)
                ?: throw AsrError("首页缺少游客初始化数据，网页结构可能已改变")
        val json =
            try {
                // 从赋值处开始解析一个完整 JSON 对象，后面还有 <script> 收尾内容，
                // 不能用 JSONObject 直接吃整段。
                val start = marker.range.last + 1
                JSONObject(html.substring(start).trim())
            } catch (e: Exception) {
                throw AsrError("无法解析游客初始化数据（${e.message}）")
            }
        val layout =
            try {
                json
                    .getJSONObject("loaderData")
                    .getJSONObject("chat_layout")
                    .getJSONObject("chat_layout")
            } catch (_: Exception) {
                throw AsrError("无法解析游客初始化数据，网页结构可能已改变")
            }
        val webId =
            try {
                layout.getJSONObject("launchCore").get("web_id").toString()
            } catch (_: Exception) {
                throw AsrError("首页未返回游客设备标识")
            }
        if (webId.isBlank() || !webId.all { it.isDigit() } || webId.toLongOrNull()?.let { it > 0 } != true) {
            throw AsrError("首页未返回有效的游客设备标识")
        }
        val version = layout.optString("pc_version", "20800")
        val aid = layout.optString("aid", "497858")
        AppLog.i(TAG, "游客身份就绪：aid=$aid version=$version")
        return JSONObject().apply {
            put("api_app_key", APP_KEY)
            put("namespace", VoiceGenieProtocol.NAMESPACE)
            // version_code 与 pc_version/doubao_pc_version 必须出自同一个抓取值，
            // 否则首页升版后会出现 21000 + 20800 的自相矛盾上下文。
            put("version_code", version)
            put("language", "zh")
            put("device_platform", "web")
            put("pkg_type", "release_version")
            put("pc_version", version)
            put("doubao_pc_version", version)
            put("region", "CN")
            put("sys_region", "CN")
            put("samantha_web", "1")
            put("use-olympus-account", "1")
            put("doubao_device_platform", "web")
            put("aid", aid)
            put("real_aid", aid)
            put("device_id", webId)
            put("web_platform", "browser")
        }
    }

    /**
     * 用内存里的 PCM 完成一次转写。
     *
     * 只用最终结果，不承诺边说边出字（参考实现同样如此）。
     * 全流程阻塞，必须在后台线程调用。
     */
    fun transcribePcm(
        pcm: ByteArray,
        durationSec: Double = pcm.size / BYTES_PER_SECOND.toDouble(),
        timeoutSec: Long = 20,
        onEvent: ((String) -> Unit)? = null,
    ): Transcription {
        if (pcm.isEmpty() || pcm.size % 2 != 0) {
            throw AsrError("音频必须是非空、偶数字节的 PCM16")
        }
        if (pcm.size > MAX_AUDIO_BYTES) throw AsrError("音频超过 25 MiB")
        val started = System.currentTimeMillis()
        val context = bootstrapGuest()

        val query = gatewayQuery(context)
        val req =
            Request
                .Builder()
                .url("$GATEWAY?$query")
                .header("User-Agent", USER_AGENT)
                .header("Origin", "https://www.doubao.com")
                .build()

        val incoming = LinkedBlockingQueue<Any>()
        val opened = CountDownLatch(1)
        // onOpen 之前就失败时，等待方必须立刻知道原因；否则只能干等到超时，报成「连接超时」。
        val openError = arrayOfNulls<AsrError>(1)
        var taskId = ""
        val finals = mutableListOf<String>()
        var sessionStarted = false
        var sessionFinished = false

        val listener =
            object : WebSocketListener() {
                override fun onOpen(
                    webSocket: WebSocket,
                    response: Response,
                ) {
                    opened.countDown()
                }

                override fun onMessage(
                    webSocket: WebSocket,
                    bytes: ByteString,
                ) {
                    incoming.put(decodeSafely(bytes.toByteArray(), isText = false))
                }

                override fun onMessage(
                    webSocket: WebSocket,
                    text: String,
                ) {
                    incoming.put(decodeSafely(text.toByteArray(), isText = true))
                }

                override fun onFailure(
                    webSocket: WebSocket,
                    t: Throwable,
                    response: Response?,
                ) {
                    openError[0] = AsrError("语音连接失败（${t.javaClass.simpleName}: ${t.message}）")
                    incoming.put(openError[0] as AsrError)
                    opened.countDown()
                }

                override fun onClosed(
                    webSocket: WebSocket,
                    code: Int,
                    reason: String,
                ) {
                    openError[0] = AsrError("语音连接在会话结束前关闭（$code $reason）")
                    incoming.put(openError[0] as AsrError)
                    opened.countDown()
                }
            }

        val ws = http.newWebSocket(req, listener)
        // 先把返回的 socket 存下来：连接还没 open 时失败或超时，也要能 cancel 掉，
        // 否则底层连接会一直挂着，线程和句柄都收不回来。
        if (!opened.await(timeoutSec, TimeUnit.SECONDS)) {
            runCatching { ws.cancel() }
            throw AsrError("语音连接超时")
        }
        openError[0]?.let {
            runCatching { ws.cancel() }
            throw it
        }

        fun send(
            event: String,
            payload: String = "{}",
            audio: ByteArray? = null,
            seq: Long? = null,
        ) {
            val frame =
                VoiceGenieProtocol.encodeRequest(
                    event = event,
                    appKey = APP_KEY,
                    taskId = taskId,
                    payload = payload,
                    audio = audio,
                    sequence = seq,
                )
            if (!ws.send(frame.toByteString())) {
                throw AsrError("发送 $event 失败（连接已关闭）")
            }
        }

        fun process(raw: Any): String {
            if (raw is AsrError) throw raw
            val o = raw as JSONObject
            val event = o.optString("event")
            val code = if (o.has("status_code")) o.optLong("status_code") else null
            if ((code != null && code != 20000000L) || event == "TaskFailed" || event == "SessionFailed") {
                val detail = o.optString("status_text").take(200)
                throw AsrError("语音服务返回失败：$event / $code / $detail")
            }
            onEvent?.invoke(event)
            if (event == "ASRResponse") {
                try {
                    val payloadText = o.optString("payload", "{}")
                    val payload = if (payloadText.startsWith("{")) JSONObject(payloadText) else JSONObject()
                    val results = payload.optJSONArray("results")
                    if (results != null) {
                        for (i in 0 until results.length()) {
                            val item = results.optJSONObject(i) ?: continue
                            // 只要最终结果：is_interim 明确为 false 的才算。
                            if (item.has("is_interim") && !item.optBoolean("is_interim")) {
                                item.optString("text").takeIf { it.isNotEmpty() }?.let { finals += it }
                            }
                        }
                    }
                } catch (e: Exception) {
                    // 与 LiveSession.process() 保持一致：单个 ASRResponse 帧解析失败
                    // （截断/乱码的中间帧）只丢这一帧的可选结果，不应终止整段转写。
                    AppLog.w(TAG, "忽略无法解析的识别结果帧（${e.message}）")
                }
            }
            return event
        }

        /** 等到指定事件并返回整帧，用来取 task_id 这类字段。 */
        fun waitForReturning(expected: String): JSONObject {
            val deadline = System.currentTimeMillis() + timeoutSec * 1000
            while (true) {
                val remain = deadline - System.currentTimeMillis()
                if (remain <= 0) throw AsrError("等待 $expected 超时")
                val raw =
                    incoming.poll(remain, TimeUnit.MILLISECONDS)
                        ?: throw AsrError("等待 $expected 超时")
                process(raw)
                val o = raw as JSONObject
                if (o.optString("event") == expected) return o
            }
        }

        /**
         * 只等事件、不要返回值时的便捷写法。
         *
         * 必须定义在 [waitForReturning] 之后：这两个都是 transcribePcm 内部的
         * 局部函数，顺序反过来会解析不到（CI 报过 278:13 Unresolved reference）。
         */
        fun waitFor(expected: String) {
            waitForReturning(expected)
        }

        try {
            send("StartTask")
            // 必须等到 TaskStarted 这一帧，不能只拿队列里的下一条：
            // 服务端可能先推别的通知，那样会把无关帧当成应答。
            val startedResp = waitForReturning("TaskStarted")
            taskId = startedResp.optString("task_id")
            if (taskId.isEmpty()) throw AsrError("创建语音任务后未收到 task_id")

            send(
                "StartSession",
                payload =
                    JSONObject()
                        .apply {
                            put("business", 1)
                            put("request_type", 3)
                            put(
                                "asr",
                                JSONObject().apply {
                                    put(
                                        "audio_info",
                                        JSONObject().apply {
                                            put("channel", 1)
                                            put("format", "pcm")
                                            put("sample_rate", 16000)
                                        },
                                    )
                                },
                            )
                        }.toString(),
            )
            waitFor("SessionStarted")
            sessionStarted = true

            // 按实时速率喂，服务端对时序敏感；一次发完会被判为异常输入。
            val streamStart = System.currentTimeMillis()
            // 整体截止时间：实时速率上传本身就要音频时长，再多留 timeoutSec 给握手与收尾。
            // 没有这个上限时，调用方会被拖到「音频时长 + 5 * timeoutSec」（#OCR-6）。
            val uploadDeadline =
                streamStart + pcm.size.toLong() * 1000 / BYTES_PER_SECOND + timeoutSec * 1000
            var offset = 0
            var seq = 1L
            while (offset < pcm.size) {
                // 边发边处理服务端已推来的帧（中间结果 / TaskFailed / 断连）：
                // 否则服务端报错要等整段音频发完才被发现，无界队列也会一直堆积。
                while (true) {
                    val raw = incoming.poll() ?: break
                    process(raw)
                }
                if (System.currentTimeMillis() > uploadDeadline) throw AsrError("上传音频超时")
                val end = minOf(offset + CHUNK_BYTES, pcm.size)
                send("TaskRequest", audio = pcm.copyOfRange(offset, end), seq = seq)
                val sentBytes = end
                val due = streamStart + sentBytes.toLong() * 1000 / BYTES_PER_SECOND
                val sleep = due - System.currentTimeMillis()
                if (sleep > 0) {
                    if (System.currentTimeMillis() + sleep > uploadDeadline) throw AsrError("上传音频超时")
                    try {
                        Thread.sleep(sleep)
                    } catch (e: InterruptedException) {
                        // 中断要转成 AsrError，调用方只处理 AsrError（#OCR-6）。
                        Thread.currentThread().interrupt()
                        throw AsrError("上传音频被中断")
                    }
                }
                offset = end
                seq += 1
            }
            send("EndASR")
            waitFor("ASREnded")
            send("FinishSession")
            waitFor("SessionFinished")
            sessionFinished = true

            if (finals.isEmpty()) throw AsrError("会话已结束，但没有最终识别结果")
            val elapsed = System.currentTimeMillis() - started
            AppLog.i(TAG, "转写完成：${finals.joinToString("").length} 字，耗时 ${elapsed}ms")
            return Transcription(finals.joinToString(""), durationSec, elapsed)
        } finally {
            if (sessionStarted && !sessionFinished) {
                // 失败时尽力取消，避免服务端留一个开着的话务。
                runCatching {
                    ws.send(
                        VoiceGenieProtocol
                            .encodeRequest(
                                event = "CancelSession",
                                appKey = APP_KEY,
                                taskId = taskId,
                            ).toByteString(),
                    )
                }
            }
            runCatching { ws.close(1000, "done") }
        }
    }

    private fun decodeSafely(
        bytes: ByteArray,
        isText: Boolean,
    ): Any =
        try {
            VoiceGenieProtocol.decodeResponse(bytes, isText)
        } catch (e: Exception) {
            AsrError("解析语音响应失败（${e.message}）")
        }

    // ------------------------------------------------------------ 实时会话

    /**
     * 实时转写会话。
     *
     * 与 [transcribePcm] 的区别：音频不是一次性给全，而是由调用方边录边喂，
     * 中间结果（is_interim=true）通过 [onInterim] 推出来，最终结果通过
     * [onFinal] 推出来。豆包这套协议本身就是流式的（TaskRequest 分片 +
     * ASRResponse 渐进返回），所以实时识别反而比一次性上传更贴近原生用法。
     *
     * 调用方式：
     *   val s = LiveSession(provider) { text, isFinal -> ... }
     *   s.start()
     *   s.feed(pcmChunk)   // 边录边喂，内部按 3200 字节对齐
     *   s.finish()         // 录完调用，阻塞等到最终结果
     *
     * 所有方法都阻塞，必须在同一后台线程调用；回调也在这个线程上。
     */
    class LiveSession(
        private val onText: (text: String, isFinal: Boolean) -> Unit,
        private val timeoutSec: Long = 20,
    ) {
        // OCR #819：finish()（AsrClient 的超时协程）与 cancel()（awaitClose）
        // 在不同线程进来，ws/closed 必须可见且关闭动作互斥，否则双重 close/竞态漏连接。
        @Volatile
        private var ws: WebSocket? = null

        /** onOpen 之前的失败原因；等待方据此立即失败，而不是干等到超时。 */
        @Volatile
        private var openError: AsrError? = null

        /** 连接是否已被主动关闭，避免重复 close 与重复发取消帧。 */
        @Volatile
        private var closed = false

        private val closeLock = Any()

        // OCR #OCR-5：下面这些状态在 finish()（AsrClient 的超时协程）里写、在
        // cancel()（awaitClose）里读，必须可见。finals 是普通 MutableList，追加与
        // 读取（joinToString）都用 synchronized 包住，避免定型文本被撕裂或丢失。
        @Volatile
        private var taskId = ""
        private val incoming = LinkedBlockingQueue<Any>()
        private val finals = mutableListOf<String>()

        @Volatile
        private var sessionStarted = false

        @Volatile
        private var sessionFinished = false

        @Volatile
        private var startedAt = 0L

        @Volatile
        private var seq = 1L

        @Volatile
        private var pending = ByteArray(0)

        /** finish() 已接管收尾：cancel() 看到它就不要再拆 socket，交给 finish() 关。 */
        @Volatile
        private var finishing = false

        /** cancel() 已接管拆除：finish() 看到它就直接失败，不再往里发帧。 */
        @Volatile
        private var cancelling = false

        /** 建游客身份、连 WebSocket、开任务与会话。 */
        fun start() {
            // 本类按单次会话设计：closeSocket() 只置位 closed 不重置，复用会让第二次
            // start() 之后的 closeSocket() 直接 return，新连接与 OkHttp 读线程永远关不掉。
            // 因此显式拒绝复用，需要新会话请重新创建实例（#OCR-4）。
            if (startedAt != 0L || closed) throw AsrError("实时会话不可复用，请重新创建实例")
            startedAt = System.currentTimeMillis()
            val context = bootstrapGuest()
            val query = gatewayQuery(context)
            val req =
                Request
                    .Builder()
                    .url("$GATEWAY?$query")
                    .header("User-Agent", USER_AGENT)
                    .header("Origin", "https://www.doubao.com")
                    .build()
            val opened = CountDownLatch(1)
            val listener =
                object : WebSocketListener() {
                    override fun onOpen(
                        webSocket: WebSocket,
                        response: Response,
                    ) {
                        ws = webSocket
                        opened.countDown()
                    }

                    override fun onMessage(
                        webSocket: WebSocket,
                        bytes: ByteString,
                    ) {
                        incoming.put(decodeSafely(bytes.toByteArray(), isText = false))
                    }

                    override fun onMessage(
                        webSocket: WebSocket,
                        text: String,
                    ) {
                        incoming.put(decodeSafely(text.toByteArray(), isText = true))
                    }

                    override fun onFailure(
                        webSocket: WebSocket,
                        t: Throwable,
                        response: Response?,
                    ) {
                        openError = AsrError("语音连接失败（${t.javaClass.simpleName}: ${t.message}）")
                        incoming.put(openError as AsrError)
                        opened.countDown()
                    }

                    override fun onClosed(
                        webSocket: WebSocket,
                        code: Int,
                        reason: String,
                    ) {
                        openError = AsrError("语音连接已关闭（$code $reason）")
                        incoming.put(openError as AsrError)
                        opened.countDown()
                    }
                }
            val socket = http.newWebSocket(req, listener)
            // 先存引用再等 open：连不上时也能 cancel，否则底层连接会一直挂着。
            ws = socket
            try {
                if (!opened.await(timeoutSec, TimeUnit.SECONDS)) {
                    closeSocket("connect-timeout")
                    throw AsrError("语音连接超时")
                }
                openError?.let {
                    closeSocket("connect-failed")
                    throw it
                }
                send("StartTask")
                // 与一次性模式一致：必须等到 TaskStarted，不能只取队列下一条。
                val resp = waitForReturning("TaskStarted")
                taskId = resp.optString("task_id")
                if (taskId.isEmpty()) throw AsrError("创建语音任务后未收到 task_id")
                send(
                    "StartSession",
                    payload =
                        JSONObject()
                            .apply {
                                put("business", 1)
                                put("request_type", 3)
                                put(
                                    "asr",
                                    JSONObject().apply {
                                        put(
                                            "audio_info",
                                            JSONObject().apply {
                                                put("channel", 1)
                                                put("format", "pcm")
                                                put("sample_rate", 16000)
                                            },
                                        )
                                    },
                                )
                            }.toString(),
                )
                waitFor("SessionStarted")
                sessionStarted = true
            } catch (t: Throwable) {
                // 启动到一半失败：连接不能留着，否则每次失败都漏一条 WS 和它的读线程。
                closeSocket("start-failed")
                throw t
            }
        }

        /**
         * 喂一段 PCM16。长度不必对齐，内部会攒够 3200 字节再发。
         *
         * 不在这里 sleep 控速：实时识别时音频本身就是按实时速率采出来的，
         * 再人为限速只会让延迟累加。一次性上传才需要控速（见 transcribePcm）。
         */
        fun feed(chunk: ByteArray) {
            if (chunk.isEmpty()) return
            // 空缓冲时必须拷贝：调用方（AudioRecord.read 的循环）几乎总会复用同一块
            // 录音缓冲，直接引用会在下次 feed() 之前被覆盖，静默破坏音频流。
            pending = if (pending.isEmpty()) chunk.copyOf() else pending + chunk
            var offset = 0
            while (pending.size - offset >= CHUNK_BYTES) {
                send("TaskRequest", audio = pending.copyOfRange(offset, offset + CHUNK_BYTES), sequence = seq)
                seq += 1
                offset += CHUNK_BYTES
            }
            if (offset > 0) pending = pending.copyOfRange(offset, pending.size)
            // 顺手把已经到达的中间结果推出去。
            drain()
        }

        /** 收尾：发完尾巴、EndASR、等最终结果。返回拼好的全文。 */
        fun finish(): String {
            // 与 cancel() 在同一个锁下抢占：谁先拿到，谁负责拆连接。这样不会有
            // 「finish() 正在等 ASREnded 时 cancel() 把 ws 抽走」的窗口（#OCR-5）。
            synchronized(closeLock) {
                // 已被 cancel() 或启动失败路径关闭：不在死连接上继续等。
                if (closed || cancelling) throw AsrError("实时会话已关闭")
                // 与并发 finish() 抢占：超时任务与用户停止两条路径都会进来，
                // 后者若也跑到这里，两边会各发一遍 EndASR/FinishSession 并互相偷帧，
                // 最终一方超时、最终文本丢失。已在收尾的直接拒绝。
                if (finishing) throw AsrError("实时会话已在收尾")
                finishing = true
            }
            return try {
                if (pending.isNotEmpty()) {
                    // 协议只吃 16-bit 采样：奇数长度尾帧（含 1 字节）会让服务端按错位采样解析。
                    // 与 transcribePcm 一致，补齐到偶数再发（#262）。
                    val tail = if (pending.size % 2 == 0) pending else pending.copyOf(pending.size + 1)
                    if (tail.size != pending.size) {
                        AppLog.w(TAG, "实时尾帧字节数为奇数（${pending.size}），已补零对齐到 ${tail.size}")
                    }
                    send("TaskRequest", audio = tail, sequence = seq)
                    seq += 1
                    pending = ByteArray(0)
                }
                send("EndASR")
                waitFor("ASREnded")
                send("FinishSession")
                waitFor("SessionFinished")
                sessionFinished = true
                val text = synchronized(finals) { finals.joinToString("") }
                if (text.isEmpty()) throw AsrError("会话已结束，但没有最终识别结果")
                AppLog.i(TAG, "实时转写完成：${text.length} 字，耗时 ${System.currentTimeMillis() - startedAt}ms")
                text
            } finally {
                // 成功也要关：不关的话每条会话都留一条连接和 OkHttp 的读线程。
                closeSocket("finish")
            }
        }

        /** 中途放弃。 */
        fun cancel() {
            // 与 finish() 在同一个锁下抢占：谁先拿到，谁负责拆连接。这样不会有
            // 「finish() 正在等 ASREnded 时 cancel() 把 ws 抽走」的窗口（#OCR-5）。
            synchronized(closeLock) {
                if (finishing || cancelling) return
                cancelling = true
            }
            try {
                if (sessionStarted && !sessionFinished) {
                    runCatching {
                        ws?.send(
                            VoiceGenieProtocol
                                .encodeRequest(
                                    event = "CancelSession",
                                    appKey = APP_KEY,
                                    taskId = taskId,
                                ).toByteString(),
                        )
                    }
                }
            } finally {
                closeSocket("cancel")
            }
        }

        /**
         * 关闭连接；重复调用安全（closeLock 互斥 + closed 可见）。
         *
         * OCR #819：graceful close 只是排队一个 close 帧，对从未 open 的 socket
         * 不会强行拆掉进行中的 connect——connect-timeout/connect-failed/start-failed/
         * cancel 这些失败路径必须 cancel() 立即回收连接与读线程（与 transcribePcm
         * 同一做法）；只有 finish 的正常收尾保留优雅关闭。
         */
        private fun closeSocket(reason: String) {
            val socket =
                synchronized(closeLock) {
                    if (closed) return
                    closed = true
                    val s = ws
                    ws = null
                    s
                }
            runCatching {
                if (reason == "finish") socket?.close(1000, reason) else socket?.cancel()
            }
        }

        private fun drain() {
            while (true) {
                val raw = incoming.poll() ?: return
                // 处理失败要抛给调用方。以前用 runCatching 吞掉，服务端报错时
                // 会话只会一直空转到超时，失败原因完全看不到。
                process(raw)
            }
        }

        private fun send(
            event: String,
            payload: String = "{}",
            audio: ByteArray? = null,
            sequence: Long? = null,
        ) {
            val frame =
                VoiceGenieProtocol.encodeRequest(
                    event = event,
                    appKey = APP_KEY,
                    taskId = taskId,
                    payload = payload,
                    audio = audio,
                    sequence = sequence,
                )
            val socket = ws ?: throw AsrError("语音连接尚未建立")
            if (!socket.send(frame.toByteString())) throw AsrError("发送 $event 失败（连接已关闭）")
        }

        private fun process(raw: Any) {
            if (raw is AsrError) throw raw
            val o = raw as JSONObject
            val event = o.optString("event")
            val code = if (o.has("status_code")) o.optLong("status_code") else null
            if ((code != null && code != 20000000L) || event == "TaskFailed" || event == "SessionFailed") {
                throw AsrError("语音服务返回失败：$event / $code / ${o.optString("status_text").take(200)}")
            }
            if (event == "ASRResponse") {
                val payloadText = o.optString("payload", "{}")
                if (!payloadText.startsWith("{")) return
                val results =
                    runCatching { JSONObject(payloadText).optJSONArray("results") }.getOrNull()
                        ?: return
                for (i in 0 until results.length()) {
                    val item = results.optJSONObject(i) ?: continue
                    val text = item.optString("text")
                    if (text.isEmpty()) continue
                    // 与参考实现严格对齐：只有 is_interim 明确为 false 才是最终结果。
                    // 缺这个字段的一律不认——不能默认当成最终结果，否则会把
                    // 中间态当成定稿拼进正文，出现重复字。
                    val isFinal = item.has("is_interim") && !item.optBoolean("is_interim")
                    if (isFinal) {
                        synchronized(finals) { finals += text }
                        onText(text, true)
                    } else {
                        // 中间结果直接推给界面，不进入 finals。
                        onText(text, false)
                    }
                }
            }
        }

        private fun waitFor(expected: String) {
            waitForReturning(expected)
        }

        /** 等到指定事件，并把它整帧返回（用来取 task_id 这类字段）。 */
        fun waitForReturning(expected: String): JSONObject {
            val deadline = System.currentTimeMillis() + timeoutSec * 1000
            while (true) {
                val remain = deadline - System.currentTimeMillis()
                if (remain <= 0) throw AsrError("等待 $expected 超时")
                val raw =
                    incoming.poll(remain, TimeUnit.MILLISECONDS)
                        ?: throw AsrError("等待 $expected 超时")
                process(raw)
                val o = raw as JSONObject
                if (o.optString("event") == expected) return o
            }
        }
    }
}
