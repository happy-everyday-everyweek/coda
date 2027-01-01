package com.coda.mobileui.core

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** 手机控制业务错误（转成 MCP 工具错误返回）。 */
class ToolException(
    message: String,
) : Exception(message)

/**
 * 手机控制管理器：开关、token、本地 MCP 服务器与内核配置同步。
 *
 * 方案：Coda 在 127.0.0.1 上提供 MCP（Streamable HTTP）服务器，暴露手机操作工具；
 * 内核以 type=http 的 MCP 服务器连接它（配置写入 HOME/.zcode/cli/config.json 的 mcp.servers）。
 * 安全模型借鉴 google/artemis 助手：仅回环地址 + Bearer token 鉴权，默认关闭。
 */
object PhoneControl {
    const val PORT = 39217
    internal const val CONFIG_PATH = "home/.zcode/cli/config.json"
    internal const val PREFS = "coda_phone_control"
    private const val SERVER_NAME = "coda-mobile"

    @Volatile
    private var server: PhoneControlServer? = null

    @Volatile
    private var pairingRetryPending = false

    private val HEX = "0123456789abcdef".toCharArray()

    fun isEnabled(ctx: Context): Boolean = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("enabled", false)

    /** 会话 token：首次生成后持久化；写进 MCP 配置的 Authorization 头。 */
    @Synchronized
    fun token(ctx: Context): String {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val existing = sp.getString("token", null)
        if (!existing.isNullOrEmpty()) return existing
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        val sb = StringBuilder(64)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append(HEX[v ushr 4]).append(HEX[v and 0x0F])
        }
        val t = sb.toString()
        sp.edit().putString("token", t).apply()
        return t
    }

    fun isServerRunning(): Boolean = server?.isAlive() == true

    fun statusText(ctx: Context): String =
        when {
            !isEnabled(ctx) -> "已停用"
            isServerRunning() -> "运行中 · 127.0.0.1:$PORT"
            pairingRetryPending -> "已停止 · 暂无法验证配对，请稍后重试"
            else -> "已停止"
        }

    /** 启动时配对校验的三态；读不到配置不能冒充「明确失配」。 */
    internal enum class PairingCheck { MATCH, MISMATCH, UNVERIFIABLE }

    internal fun classifyPairedConfig(
        root: JSONObject?,
        token: String?,
    ): PairingCheck =
        when {
            root == null -> PairingCheck.UNVERIFIABLE
            isPairedMcpConfig(root, token) -> PairingCheck.MATCH
            else -> PairingCheck.MISMATCH
        }

    /**
     * App 启动时调用：开关开启则确保服务器在跑。
     *
     * 必须和 [applyEnabled] 拿同一把监视器（OCR #988）：先读开关再起服务若不在同一个
     * 临界区里，停用刚写完 prefs、移除完内核配置后这里还能把服务器拉起来，留下
     * 「已停用但 127.0.0.1:39217 仍在监听」的影子服务。
     */
    @Synchronized
    fun startIfEnabled(ctx: Context) {
        if (!isEnabled(ctx)) return
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val savedToken = prefs.getString("token", null)
        val config =
            try {
                configFile(ctx).takeIf { it.isFile }?.let { JSONObject(it.readText()) }
            } catch (_: Exception) {
                // 包括路径查询、读文件和解析异常。异常消息可能含配置原文，不能写入日志。
                null
            }
        when (classifyPairedConfig(config, savedToken)) {
            PairingCheck.MATCH -> {
                startServer(ctx)
            }

            PairingCheck.UNVERIFIABLE -> {
                // 不进入会留档并重建配置的同步路径。下次补启重新读取并完整校验两端。
                stopServer()
                pairingRetryPending = true
                AppLog.w("PhoneControl", "MCP 配置暂不可验证，已停服，保留配对信息并等待重试")
            }

            PairingCheck.MISMATCH -> {
                // Do not start a local server with a token that the CLI is not configured to use.
                stopServer()
                prefs
                    .edit()
                    .remove("enabled")
                    .remove("token")
                    .commit()
                syncMcpConfig(ctx, false)
            }
        }
    }

    @Synchronized
    fun startServer(ctx: Context): String? {
        pairingRetryPending = false
        val old = server
        // 用 isAlive() 而不是 isRunning 判断：acceptLoop 意外结束后 isRunning 已复位，
        // 但旧实例还占着引用——必须先 stop() 它（关 socket、关线程池）再建新的，
        // 否则旧 connPool 和残留的 handleConnection 线程被整体遗弃。
        if (old?.isAlive() == true) return null
        old?.stop()
        val s = PhoneControlServer(ctx.applicationContext, PORT, token(ctx))
        val err = s.start()
        if (err != null) return err
        server = s
        return null
    }

    @Synchronized
    fun stopServer() {
        pairingRetryPending = false
        server?.stop()
        server = null
    }

    /**
     * 开关切换总入口：启停服务器 + 同步内核 MCP 配置。
     *
     * 返回 null 表示完全成功；非 null 是提示文本。OCR #819：开关状态以 prefs 为准，
     * 停用路径先落状态再同步配置——服务器已经停了，配置同步失败不能把开关卡在
     * 「enabled=true 但没有服务」的假状态里。调用方用 [isEnabled] 判断开关是否达成。
     */
    @Synchronized
    fun applyEnabled(
        ctx: Context,
        enable: Boolean,
    ): String? {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (enable) {
            // 先写内核配置，失败就不改开关状态，避免界面显示已开启但 agent 根本连不上。
            if (!syncMcpConfig(ctx, true)) return "写入内核 MCP 配置失败"
            val err = startServer(ctx)
            if (err != null) {
                syncMcpConfig(ctx, false)
                return "服务启动失败：$err"
            }
            prefs.edit().putBoolean("enabled", true).commit()
            return null
        }
        stopServer()
        prefs.edit().putBoolean("enabled", false).commit()
        if (!syncMcpConfig(ctx, false)) return "已停用，但移除内核 MCP 配置失败，可在设置里重写配置"
        return null
    }

    /**
     * 增删 MCP 配置里的手机控制条目。
     *
     * 损坏文件会留档后重建；启动时若无法验证配对，不得调用此写入路径。
     * 写入走临时文件再替换，避免中断留下半个 JSON。
     */
    @Synchronized
    fun syncMcpConfig(
        ctx: Context,
        enable: Boolean,
    ): Boolean =
        try {
            val f = configFile(ctx)
            val root =
                if (f.exists() && f.length() > 0L) {
                    try {
                        JSONObject(f.readText())
                    } catch (parse: Throwable) {
                        // OCR #819：损坏的 config.json 以前让开关永远卡死（读写都失败，
                        // 没有任何恢复路径）。把损坏文件改名留档后从空配置重建：
                        // 用户其它 MCP 配置仍在 .corrupt 备份里，可手动找回。
                        val backup = File(f.parentFile, "config.json.corrupt-${System.currentTimeMillis()}")
                        if (!f.renameTo(backup)) return false
                        AppLog.w("PhoneControl", "config.json 损坏，已备份到 ${backup.name} 并重建")
                        JSONObject()
                    }
                } else {
                    JSONObject()
                }
            val mcp = root.optJSONObject("mcp") ?: JSONObject().also { root.put("mcp", it) }
            val servers = mcp.optJSONObject("servers") ?: JSONObject().also { mcp.put("servers", it) }
            if (enable) {
                servers.put(
                    SERVER_NAME,
                    JSONObject()
                        .put("type", "http")
                        .put("url", "http://127.0.0.1:$PORT/mcp")
                        .put("enabled", true)
                        .put(
                            "headers",
                            JSONObject().put("Authorization", "Bearer " + token(ctx)),
                        ),
                )
            } else {
                servers.remove(SERVER_NAME)
            }
            f.parentFile?.mkdirs()
            // 每次调用用唯一临时文件，避免并发调用互踩同一个固定名 tmp；
            // 写入后 fsync 再原子改名，中断不会留下半个 JSON。
            val tmp = File.createTempFile("config.json.coda-", ".tmp", f.parentFile)
            FileOutputStream(tmp).use { out ->
                out.write(root.toString(2).toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            if (!tmp.renameTo(f)) {
                tmp.delete()
                false
            } else {
                true
            }
        } catch (e: Throwable) {
            AppLog.w("PhoneControl", "同步 MCP 配置失败：${e.message}")
            false
        }

    fun configFile(ctx: Context): File = File(ctx.filesDir, CONFIG_PATH)

    /**
     * coda-mobile 的 CLI 条目必须是 PhoneControl 写出的 HTTP MCP 形状，且 Authorization
     * 里的 Bearer token 必须与 SharedPreferences 中保存的会话 token 完全一致。
     */
    internal fun isPairedMcpConfig(
        root: JSONObject?,
        token: String?,
    ): Boolean {
        if (root == null || token.isNullOrEmpty()) return false
        val server =
            root.optJSONObject("mcp")
                ?.optJSONObject("servers")
                ?.optJSONObject(SERVER_NAME)
                ?: return false
        if (server.optString("type") != "http" ||
            server.optString("url") != "http://127.0.0.1:$PORT/mcp" ||
            !server.optBoolean("enabled", false)
        ) {
            return false
        }
        val headers = server.optJSONObject("headers") ?: return false
        val authorization = headers.opt("Authorization") as? String ?: return false
        return constantTimeEquals(authorization, "Bearer $token")
    }

    /** 恒定时间字符串比较：长度不同直接判否，等长时始终比较全部字节。 */
    internal fun constantTimeEquals(a: String, b: String): Boolean =
        java.security.MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

    fun openAccessibilitySettings(ctx: Context) {
        try {
            val intent = Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(intent)
        } catch (_: Throwable) {
        }
    }
}

/**
 * 本地 MCP 服务器（MCP Streamable HTTP 的 JSON 响应模式）。
 * 单请求短连接：应答后关闭连接（Connection: close），客户端自动重连。
 */
class PhoneControlServer(
    private val ctx: Context,
    private val port: Int,
    private val token: String,
) {
    @Volatile
    var isRunning = false
        private set

    @Volatile
    private var serverSocket: ServerSocket? = null

    /**
     * 连接处理线程池：固定上限，满员即拒绝（拒绝时由 acceptLoop 关闭该 socket），
     * 避免本地进程连发连接把线程/内存耗尽（单请求最长可占线程 30s）。
     */
    private val connPool =
        ThreadPoolExecutor(
            MAX_CONN_THREADS,
            MAX_CONN_THREADS,
            30L,
            TimeUnit.SECONDS,
            SynchronousQueue(),
        ) { r -> Thread(r, "coda-phone-conn") }
            .apply { allowCoreThreadTimeOut(true) }

    /** 服务器是否真实存活（socket 仍有效且未被停用）。 */
    fun isAlive(): Boolean {
        val ss = serverSocket ?: return false
        return isRunning && !ss.isClosed
    }

    fun start(): String? =
        try {
            val ss = ServerSocket()
            ss.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 8)
            serverSocket = ss
            isRunning = true
            Thread({ acceptLoop(ss) }, "coda-phone-control").start()
            null
        } catch (e: Throwable) {
            "端口 $port 不可用：${e.message}"
        }

    fun stop() {
        isRunning = false
        // 清空引用与 close 放进同一把锁：避免 acceptLoop 的 finally 读到旧引用后再写 null，
        // 造成「看起来已停止但 socket 仍占着端口」的错位状态。
        synchronized(this) {
            try {
                serverSocket?.close()
            } catch (_: Throwable) {
            }
            serverSocket = null
        }
        connPool.shutdown()
    }

    private fun acceptLoop(ss: ServerSocket) {
        try {
            while (isRunning) {
                val socket =
                    try {
                        ss.accept()
                    } catch (_: Throwable) {
                        break
                    }
                try {
                    connPool.execute { handleConnection(socket) }
                } catch (_: RejectedExecutionException) {
                    // 满员：回 503 让客户端拿到明确可重试的信号，而不是裸 EOF
                    // （裸 EOF 会被当成服务崩溃而非背压）。
                    runCatching {
                        Response(socket.getOutputStream()).writeEmpty(503)
                    }
                    runCatching { socket.close() }
                }
            }
        } finally {
            // accept 循环意外结束（如 socket 被系统回收）：复位状态，避免界面误报“运行中”。
            isRunning = false
            // 还必须关掉监听 socket：只复位标志的话端口仍被占着，
            // 之后即便先 stopServer 再 startServer 也绑不上，服务无法恢复（#363）。
            runCatching { ss.close() }
            synchronized(this) {
                if (serverSocket === ss) serverSocket = null
            }
        }
    }

    internal fun handleConnection(socket: Socket) {
        // 诊断需要的字段必须在 try 之外声明：catch 里看不到 try 内的局部变量。
        var reply: Response? = null
        var method = "?"
        var path = "?"
        try {
            socket.soTimeout = 30_000
            val input = BufferedInputStream(socket.getInputStream())
            reply = Response(BufferedOutputStream(socket.getOutputStream()))
            val requestLine = readLine(input) ?: return
            val parts = requestLine.trim().split(" ")
            if (parts.size < 2) return
            method = parts[0].uppercase()
            path = parts[1].substringBefore('?')
            var contentLength = 0
            var sawContentLength = false
            var auth: String? = null
            var headerCount = 0
            var headerBytes = 0
            var chunked = false
            while (true) {
                val line = readLine(input) ?: return
                if (line.isEmpty()) break
                headerCount++
                headerBytes += line.length
                if (headerCount > MAX_HEADER_COUNT || headerBytes > MAX_HEADER_TOTAL) {
                    reply.writeEmpty(431)
                    return
                }
                val idx = line.indexOf(':')
                if (idx <= 0) continue
                val name = line.substring(0, idx).trim().lowercase()
                val value = line.substring(idx + 1).trim()
                when (name) {
                    "content-length" -> {
                        val parsed = value.toIntOrNull()
                        // 非法或重复的 Content-Length 是畸形帧头：明确回 400，
                        // 不能静默当成 0（等于把坏请求当作无 body 接受）。
                        if (parsed == null || sawContentLength) {
                            reply.writeEmpty(400)
                            return
                        }
                        sawContentLength = true
                        contentLength = parsed
                    }
                    "authorization" -> auth = value
                    "transfer-encoding" -> chunked = value.contains("chunked", ignoreCase = true)
                }
            }
            // 不实现 chunked：明确回 411，而不是把空 body 当完整请求解析。
            if (chunked) {
                reply.writeEmpty(411)
                return
            }
            if (contentLength < 0 || contentLength > MAX_BODY_BYTES) {
                reply.writeEmpty(413)
                return
            }
            val body = if (contentLength > 0) readExactly(input, contentLength) else ByteArray(0)
            if (body == null) {
                reply.writeEmpty(400)
                return
            }
            route(reply, method, path, auth, body)
        } catch (e: Exception) {
            // 空 catch 会把任何异常都变成「连接被静默丢弃」，客户端只看到空响应（#369）。
            AppLog.w("PhoneControl", "处理请求失败 $method $path：${e.javaClass.simpleName}: ${e.message}")
            runCatching { reply?.writeEmpty(500) }
        } finally {
            try {
                socket.close()
            } catch (_: Throwable) {
            }
        }
    }

    private fun route(
        reply: Response,
        method: String,
        path: String,
        auth: String?,
        body: ByteArray,
    ) {
        when {
            method == "POST" && path == "/mcp" -> {
                // OCR low #364：Bearer 令牌用恒定时间比较，避免逐字节比较的时序侧信道。
                if (!PhoneControl.constantTimeEquals(auth.orEmpty(), "Bearer $token")) {
                    reply.writeEmpty(401)
                    return
                }
                val text = String(body, Charsets.UTF_8)
                val response =
                    try {
                        PhoneMcp.handle(ctx, text)
                    } catch (e: Throwable) {
                        PhoneMcp.protocolError(text, e)
                    }
                if (response == null) {
                    reply.writeEmpty(202)
                } else {
                    reply.writeJson(200, response)
                }
            }

            method == "GET" && path == "/mcp" -> {
                reply.writeEmpty(405)
            }

            method == "GET" && path == "/ping" -> {
                reply.writeJson(200, """{"ok":true,"name":"coda-mobile"}""")
            }

            else -> {
                reply.writeEmpty(404)
            }
        }
    }

    private class Response(
        private val output: OutputStream,
    ) {
        private var committed = false

        fun writeJson(
            code: Int,
            body: String,
        ) {
            val bytes = body.toByteArray(Charsets.UTF_8)
            val head =
                "HTTP/1.1 $code OK\r\n" +
                    "Content-Type: application/json; charset=utf-8\r\n" +
                    "Content-Length: ${bytes.size}\r\n" +
                    "Connection: close\r\n\r\n"
            write(head, bytes)
        }

        fun writeEmpty(code: Int) {
            write("HTTP/1.1 $code\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
        }

        private fun write(
            head: String,
            body: ByteArray? = null,
        ) {
            if (committed) return
            val header = head.toByteArray(Charsets.US_ASCII)
            // write 或 flush 抛错时可能已发送部分数据，首次写入前就要标记提交，禁止再补 500（#871）。
            committed = true
            output.write(header)
            if (body != null) output.write(body)
            output.flush()
        }
    }

    private fun readLine(input: InputStream): String? {
        val buf = ByteArrayOutputStream(256)
        var b = input.read()
        if (b < 0) return null
        while (b >= 0) {
            if (b == '\n'.code) break
            if (b != '\r'.code) buf.write(b)
            if (buf.size() > MAX_HEADER_BYTES) throw IllegalStateException("header too long")
            b = input.read()
        }
        return String(buf.toByteArray(), Charsets.ISO_8859_1)
    }

    private fun readExactly(
        input: InputStream,
        length: Int,
    ): ByteArray? {
        val buf = ByteArray(length)
        var total = 0
        while (total < length) {
            val r = input.read(buf, total, length - total)
            if (r < 0) break
            total += r
        }
        // 短读是连接中断，不是“内容变短”：返回 null，让调用方回 400。
        return if (total == length) buf else null
    }

    companion object {
        private const val MAX_HEADER_BYTES = 32 * 1024
        private const val MAX_HEADER_TOTAL = 64 * 1024
        private const val MAX_HEADER_COUNT = 100
        private const val MAX_BODY_BYTES = 2 * 1024 * 1024
        private const val MAX_CONN_THREADS = 4
    }
}

/**
 * MCP 协议处理：initialize / tools/list / tools/call / ping；
 * 通知类消息（无 id）返回 202。工具执行全部经由无障碍服务。
 */
object PhoneMcp {
    fun handle(
        ctx: Context,
        body: String,
    ): String? {
        val req =
            try {
                JSONObject(body)
            } catch (_: Throwable) {
                return """{"jsonrpc":"2.0","id":null,"error":{"code":-32700,"message":"parse error"}}"""
            }
        val method = req.optString("method")
        val id = if (req.has("id") && !req.isNull("id")) req.get("id") else null
        if (id == null) {
            // 通知（initialized / cancelled 等）：接受并返回空 202。
            return null
        }
        return try {
            val result: Any =
                when (method) {
                    "initialize" -> initializeResult(req)
                    "ping" -> JSONObject()
                    "tools/list" -> JSONObject().put("tools", toolsList())
                    "tools/call" -> callTool(ctx, req.optJSONObject("params") ?: JSONObject())
                    "resources/list" -> JSONObject().put("resources", JSONArray())
                    "prompts/list" -> JSONObject().put("prompts", JSONArray())
                    else -> return errorJson(id, -32601, "Method not found: $method")
                }
            JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", id)
                .put("result", result)
                .toString()
        } catch (e: Throwable) {
            errorJson(id, -32603, e.toString())
        }
    }

    /** 服务器无法判断请求 id 时的兜底错误（解析失败等）。 */
    fun protocolError(
        body: String,
        e: Throwable,
    ): String {
        val id =
            try {
                val o = JSONObject(body)
                if (o.has("id") && !o.isNull("id")) o.get("id") else null
            } catch (_: Throwable) {
                null
            }
        return JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", id ?: JSONObject.NULL)
            .put("error", JSONObject().put("code", -32603).put("message", e.toString()))
            .toString()
    }

    private fun initializeResult(req: JSONObject): JSONObject {
        val pv =
            req
                .optJSONObject("params")
                ?.optString("protocolVersion")
                ?.takeIf { it.isNotEmpty() } ?: "2025-06-18"
        return JSONObject()
            .put("protocolVersion", pv)
            .put("capabilities", JSONObject().put("tools", JSONObject()))
            .put("serverInfo", JSONObject().put("name", "coda-mobile").put("version", "1.0.0"))
    }

    private fun errorJson(
        id: Any,
        code: Int,
        message: String,
    ): String =
        JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", id)
            .put("error", JSONObject().put("code", code).put("message", message))
            .toString()

    // ------------------------------------------------------------ 工具定义

    private fun strProp(desc: String): JSONObject = JSONObject().put("type", "string").put("description", desc)

    private fun numProp(desc: String): JSONObject = JSONObject().put("type", "number").put("description", desc)

    private fun boolProp(desc: String): JSONObject = JSONObject().put("type", "boolean").put("description", desc)

    private fun tool(
        name: String,
        desc: String,
        props: JSONObject,
        required: List<String>,
    ): JSONObject {
        val schema = JSONObject().put("type", "object").put("properties", props)
        if (required.isNotEmpty()) schema.put("required", JSONArray(required))
        return JSONObject().put("name", name).put("description", desc).put("inputSchema", schema)
    }

    private fun toolsList(): JSONArray {
        val arr = JSONArray()
        arr.put(
            tool(
                "dump_ui",
                "读取当前屏幕的界面树（包名、控件文本/ID/类型/坐标/可点击等）。操作手机前先用它确认界面。",
                JSONObject().put("include_invisible", boolProp("是否包含不可见节点，默认 false")),
                emptyList(),
            ),
        )
        arr.put(
            tool(
                "screenshot",
                "截取当前屏幕。默认保存为 PNG 文件并返回路径；inline=true 时同时在结果里内嵌图片。",
                JSONObject()
                    .put("inline", boolProp("是否内嵌图片数据（消耗较多上下文），默认 false")),
                emptyList(),
            ),
        )
        arr.put(
            tool(
                "tap",
                "点击屏幕坐标。坐标可用 dump_ui 的 bounds 计算（取中心点）。",
                JSONObject().put("x", numProp("横坐标")).put("y", numProp("纵坐标")),
                listOf("x", "y"),
            ),
        )
        arr.put(
            tool(
                "long_press",
                "长按屏幕坐标。",
                JSONObject()
                    .put("x", numProp("横坐标"))
                    .put("y", numProp("纵坐标"))
                    .put("duration_ms", numProp("按住时长毫秒，默认 600")),
                listOf("x", "y"),
            ),
        )
        arr.put(
            tool(
                "swipe",
                "从一点滑动到另一点（滚动列表/翻页）。",
                JSONObject()
                    .put("x1", numProp("起点横坐标"))
                    .put("y1", numProp("起点纵坐标"))
                    .put("x2", numProp("终点横坐标"))
                    .put("y2", numProp("终点纵坐标"))
                    .put("duration_ms", numProp("滑动时长毫秒，默认 300")),
                listOf("x1", "y1", "x2", "y2"),
            ),
        )
        arr.put(
            tool(
                "tap_element",
                "按文本/描述/资源 ID 查找控件并点击其中心（自动寻找可点击祖先）。比坐标点击更稳。",
                JSONObject()
                    .put("text", strProp("控件文本（包含匹配）"))
                    .put("desc", strProp("contentDescription（包含匹配）"))
                    .put("id", strProp("资源 ID 短名，如 btn_ok")),
                emptyList(),
            ),
        )
        arr.put(
            tool(
                "type_text",
                "向当前焦点输入框写入文本（会替换原有内容）。",
                JSONObject().put("text", strProp("要输入的文本")),
                listOf("text"),
            ),
        )
        arr.put(
            tool(
                "press_key",
                "执行系统按键：back / home / recents / notifications。",
                JSONObject().put("key", strProp("按键名")),
                listOf("key"),
            ),
        )
        arr.put(
            tool(
                "open_app",
                "启动一个已安装的应用（按名称模糊匹配或包名）。",
                JSONObject()
                    .put("name", strProp("应用名（模糊匹配）"))
                    .put("package", strProp("包名（精确）")),
                emptyList(),
            ),
        )
        arr.put(
            tool(
                "wait",
                "等待一段时间（页面加载等），最长 5000 毫秒。",
                JSONObject().put("ms", numProp("等待毫秒数")),
                listOf("ms"),
            ),
        )
        return arr
    }

    // ------------------------------------------------------------ 工具执行

    private class ToolOutput(
        val text: String,
        val imageBase64: String? = null,
    )

    private fun callTool(
        ctx: Context,
        params: JSONObject,
    ): JSONObject {
        val name = params.optString("name")
        val args = params.optJSONObject("arguments") ?: JSONObject()
        return try {
            val out = executeTool(ctx, name, args)
            val content = JSONArray()
            content.put(JSONObject().put("type", "text").put("text", out.text))
            out.imageBase64?.let {
                content.put(JSONObject().put("type", "image").put("data", it).put("mimeType", "image/png"))
            }
            JSONObject().put("content", content).put("isError", false)
        } catch (e: ToolException) {
            errorResult(e.message ?: "工具执行失败")
        } catch (e: Throwable) {
            errorResult(e.toString())
        }
    }

    private fun errorResult(message: String): JSONObject {
        val content = JSONArray()
        content.put(JSONObject().put("type", "text").put("text", message))
        return JSONObject().put("content", content).put("isError", true)
    }

    private fun service(): PhoneAccessibilityService =
        PhoneAccessibilityService.get()
            ?: throw ToolException("无障碍服务未启用：请在 Coda → 设置 → 手机控制 中开启无障碍授权")

    private fun executeTool(
        ctx: Context,
        name: String,
        args: JSONObject,
    ): ToolOutput =
        when (name) {
            "dump_ui" -> {
                val json = service().dumpUi(args.optBoolean("include_invisible", false))
                ToolOutput(json.toString())
            }

            "screenshot" -> {
                screenshot(ctx, args.optBoolean("inline", false))
            }

            "tap" -> {
                val x = requireCoord(args, "x")
                val y = requireCoord(args, "y")
                val ok = service().tap(x, y)
                ToolOutput(if (ok) "已点击 (${fmt(x)}, ${fmt(y)})" else "点击失败")
            }

            "long_press" -> {
                val x = requireCoord(args, "x")
                val y = requireCoord(args, "y")
                val ok =
                    service().longPress(
                        x,
                        y,
                        args.optLong("duration_ms", 600L).coerceIn(100L, 10_000L),
                    )
                ToolOutput(if (ok) "已长按 (${fmt(x)}, ${fmt(y)})" else "长按失败")
            }

            "swipe" -> {
                val x1 = requireCoord(args, "x1")
                val y1 = requireCoord(args, "y1")
                val x2 = requireCoord(args, "x2")
                val y2 = requireCoord(args, "y2")
                val ok =
                    service().swipe(
                        x1,
                        y1,
                        x2,
                        y2,
                        args.optLong("duration_ms", 300L),
                    )
                ToolOutput(if (ok) "已从 (${fmt(x1)}, ${fmt(y1)}) 滑到 (${fmt(x2)}, ${fmt(y2)})" else "滑动失败")
            }

            "tap_element" -> {
                tapElement(args)
            }

            "type_text" -> {
                val text = args.optString("text")
                if (text.isEmpty()) throw ToolException("text 不能为空")
                val ok = service().setText(text)
                ToolOutput(if (ok) "已输入文本（${text.length} 字）" else "输入失败：未找到可编辑的输入框")
            }

            "press_key" -> {
                val key = args.optString("key")
                val ok = service().globalAction(key)
                ToolOutput(if (ok) "已执行 $key" else "不支持的按键: $key（可用 back/home/recents/notifications）")
            }

            "open_app" -> {
                openApp(ctx, args)
            }

            "wait" -> {
                // 压低上限：等待期间 Thread.sleep 会占住仅有的 4 个连接处理线程之一
                // （30s soTimeout + 30s sleep，4 个并发等待就能耗尽线程池，
                // 之后的连接只会被静默拒绝）；且 connPool.shutdown() 不中断在跑
                // 的任务，stopServer 后仍会继续睡满。
                val ms = args.optLong("ms", 1000L).coerceIn(0L, 5_000L)
                Thread.sleep(ms)
                ToolOutput("已等待 ${ms}ms")
            }

            else -> {
                throw ToolException("未知工具: $name")
            }
        }

    /** 必填坐标：缺参直接报错，不能退化成 0 在左上角静默点击。 */
    private fun requireCoord(
        args: JSONObject,
        key: String,
    ): Float {
        if (!args.has(key) || args.isNull(key)) throw ToolException("缺少参数: $key")
        val value =
            args.optDouble(key, Double.NaN)
        if (value.isNaN() || value.isInfinite()) throw ToolException("参数 $key 不是有效数字")
        return value.toFloat()
    }

    private fun fmt(value: Float): String =
        if (value == value.toInt().toFloat()) value.toInt().toString() else String.format(java.util.Locale.US, "%.1f", value)

    private fun screenshot(
        ctx: Context,
        inline: Boolean,
    ): ToolOutput {
        val bmp =
            service().screenshotBitmap()
                ?: throw ToolException("截图失败（需要 Android 11+，且无障碍服务已授权）")
        val width = bmp.width
        val height = bmp.height
        val dir = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "screenshots")
        dir.mkdirs()
        val f = File(dir, "screen-${System.currentTimeMillis()}.png")
        try {
            val bytes =
                try {
                    ByteArrayOutputStream().apply { bmp.compress(Bitmap.CompressFormat.PNG, 100, this) }.toByteArray()
                } catch (e: Throwable) {
                    throw ToolException("截图编码失败: ${e.message}")
                }
            try {
                FileOutputStream(f).use { it.write(bytes) }
            } catch (e: Throwable) {
                throw ToolException("截图保存失败: ${e.message}")
            }
            val info = "saved: ${f.absolutePath} (${width}x${height})"
            return if (inline) {
                ToolOutput(info, Base64.encodeToString(bytes, Base64.NO_WRAP))
            } else {
                ToolOutput(info)
            }
        } finally {
            // native 像素缓冲不靠 GC 及时回收：循环截图必须显式释放。
            bmp.recycle()
        }
    }

    private fun tapElement(args: JSONObject): ToolOutput {
        val text = args.optString("text").takeIf { it.isNotEmpty() }
        val desc = args.optString("desc").takeIf { it.isNotEmpty() }
        val rid = args.optString("id").takeIf { it.isNotEmpty() }
        if (text == null && desc == null && rid == null) {
            throw ToolException("需提供 text / desc / id 之一")
        }
        val svc = service()
        val root = svc.rootInActiveWindow ?: throw ToolException("当前没有活动窗口")
        val node =
            findNode(root, text, desc, rid)
                ?: throw ToolException("未找到匹配的控件（可先调用 dump_ui 查看界面）")
        val nodeRect = Rect()
        node.getBoundsInScreen(nodeRect)
        var target: android.view.accessibility.AccessibilityNodeInfo? = node
        var clickable: android.view.accessibility.AccessibilityNodeInfo? = null
        while (target != null) {
            if (target.isClickable) {
                clickable = target
                break
            }
            target = target.parent
        }
        val cx: Float
        val cy: Float
        if (clickable != null) {
            val r = Rect()
            clickable.getBoundsInScreen(r)
            cx = r.exactCenterX()
            cy = r.exactCenterY()
        } else {
            cx = nodeRect.exactCenterX()
            cy = nodeRect.exactCenterY()
        }
        if (cx <= 0f || cy <= 0f) throw ToolException("控件坐标为 0，可能不可见")
        val ok = svc.tap(cx, cy)
        return ToolOutput(
            if (ok) {
                "已点击「${text ?: desc ?: rid}」(${cx.toInt()}, ${cy.toInt()})"
            } else {
                "点击失败"
            },
        )
    }

    private fun findNode(
        node: android.view.accessibility.AccessibilityNodeInfo,
        text: String?,
        desc: String?,
        rid: String?,
    ): android.view.accessibility.AccessibilityNodeInfo? {
        if (node.isVisibleToUser) {
            val t = node.text?.toString()
            if (text != null && t != null && t.contains(text, ignoreCase = true)) return node
            val d = node.contentDescription?.toString()
            if (desc != null && d != null && d.contains(desc, ignoreCase = true)) return node
            val id = node.viewIdResourceName?.substringAfterLast('/')
            if (rid != null && id != null && id.contains(rid, ignoreCase = true)) return node
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            findNode(child, text, desc, rid)?.let { return it }
        }
        return null
    }

    private fun openApp(
        ctx: Context,
        args: JSONObject,
    ): ToolOutput {
        var target = args.optString("package").takeIf { it.isNotEmpty() }
        val query = args.optString("name").takeIf { it.isNotEmpty() }
        if (target == null && query == null) throw ToolException("需提供 name 或 package")
        val pm = ctx.packageManager
        if (target == null && query != null) {
            // Android 11+ 的包可见性会过滤 getInstalledApplications；只查可启动应用既准确又更快。
            val launchable =
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val apps =
                try {
                    pm.queryIntentActivities(launchable, 0)
                } catch (e: Throwable) {
                    AppLog.w("PhoneControl", "枚举可启动应用失败：${e.message}")
                    emptyList()
                }
            val hit =
                apps.firstOrNull { info ->
                    val pkg = info.activityInfo?.packageName ?: return@firstOrNull false
                    val label = runCatching { info.loadLabel(pm).toString() }.getOrDefault("")
                    label.contains(query, ignoreCase = true) || pkg.contains(query, ignoreCase = true)
                } ?: throw ToolException("未找到可启动的应用：$query")
            target = hit.activityInfo?.packageName
        }
        val pkg = target ?: throw ToolException("需提供 name 或 package")
        val intent =
            pm.getLaunchIntentForPackage(pkg)
                ?: throw ToolException("应用不可启动：$pkg")
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            ctx.startActivity(intent)
            ToolOutput("已启动 $pkg")
        } catch (e: Throwable) {
            throw ToolException("启动失败（系统可能限制后台启动）：${e.message}")
        }
    }
}
