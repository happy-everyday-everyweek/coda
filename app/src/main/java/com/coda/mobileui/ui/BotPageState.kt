package com.coda.mobileui.ui

import android.app.Activity
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.coda.mobileui.core.AsrTester
import com.coda.mobileui.core.Bg
import com.coda.mobileui.core.ProviderStore
import com.coda.mobileui.personal.CodaBotHistoryBatch
import com.coda.mobileui.personal.CodaBotMessage
import com.coda.mobileui.personal.CodaBotProfile
import com.coda.mobileui.personal.CodaBotRuntime
import com.coda.mobileui.personal.CodaBotStore
import java.io.File

/**
 * Coda Bot 页的状态与业务逻辑（#1136 迁移）。
 *
 * 从旧 View 版 personal/CodaBotPage 搬来：聊天记录、运行时生命周期、代际守卫、
 * 语音/附件输入都保持原有行为，只把「操作 View」换成写 Compose 状态，由
 * [CodaBotPage] 组合读取；页面进出组合时调用 [open] / [close]。
 */
internal class BotPageState(
    private val host: Activity,
    /** 打开系统语音识别器（Compose 侧用 ActivityResultLauncher 实现）。 */
    private val openRecognizer: () -> Unit,
    /** 打开文件选择器（同上）。 */
    private val openDocument: () -> Unit,
) {
    /** 输入框上方的宠物条状态（皮肤、气泡、动作）。 */
    val pet = PetBarState(host)

    /** 当前人设（开页时从 [CodaBotStore] 读）。 */
    var profile by mutableStateOf(CodaBotStore.profile(host))
        private set

    /** 已渲染的消息，按时间从旧到新。 */
    val rendered = mutableStateListOf<CodaBotMessage>()

    /** 还没渲染的更早消息（从旧到新）；首屏只渲染最近 [HISTORY_FIRST_SCREEN] 条。 */
    var olderRemaining by mutableStateOf<List<CodaBotMessage>>(emptyList())
        private set

    /** 空会话时的系统提示（历史读完后才出现）。 */
    var systemHint by mutableStateOf<String?>(null)
        private set

    /** 输入框内容。 */
    var input by mutableStateOf("")

    /** 正在引用回复的消息；null 表示没有。 */
    var pendingReply by mutableStateOf<CodaBotMessage?>(null)
        private set

    /** 新消息到达时自增，用来触发滚到底（加载更早时不触发，保持滚动锚点）。 */
    var scrollTick by mutableStateOf(0)
        private set

    /** 是否显示宠物（人设里的 petAnimation 开关）。 */
    var petVisible by mutableStateOf(true)
        private set

    /** 录音中：界面据此显示「正在录音」。 */
    var recording by mutableStateOf(false)
        private set

    private var runtime: CodaBotRuntime? = null

    /** 当前运行时对应的配置指纹；人设、提示词、模型一变就需要重建。 */
    private var runtimeSignature = ""

    /** 建这个运行时时的页面代际；open() 换代后据此强制重建。 */
    private var runtimePageGeneration = -1

    /**
     * 运行时/页面代际（#150）。
     *
     * 回调创建时捕获当前值，回主线程后先比对；close() 与每次重建都自增，
     * 旧运行时的迟到回复据此丢弃，不会被持久化或渲染进新会话。
     */
    private var runtimeGeneration = 0

    /** 语音转写任务的代际（#151）：页面关闭或新录音开始时作废在途结果。 */
    private var asrGeneration = 0

    /**
     * 页面代际（#152）：只在 open()/close() 时自增。
     *
     * 不用 runtimeGeneration：改人设/模型/密钥时后者也会递增，那样附件拷贝、
     * 历史读取在途时配置一变，成功的结果就会被误判为过期丢弃（附件还会留下孤儿文件）。
     */
    private var pageGeneration = 0

    /** 系统识别器启动时捕获的 ASR 代际（#151）：迟到的转写不能写进新输入框。 */
    private var fallbackAsrGeneration = 0

    private var recorder: AsrTester.Recorder? = null
    private val handler = Handler(Looper.getMainLooper())

    /** 录音上限；到点自动结束并转写，不在后台无限占麦克风。 */
    private val recordingTimeout = Runnable { finishRecording(auto = true) }

    /** 打开 Bot 页：每次进入都按最新配置重建运行时并读历史。 */
    fun open() {
        // 重建即换代：上一轮页面在途的回复/转写/附件结果都不该落到这一轮（#150 #151 #152）。
        runtimeGeneration++
        asrGeneration++
        pageGeneration++
        pendingReply = null
        // 开页前先收掉上一轮可能还在跑的录音：旧运行时会在 ensureRuntime 里重建，
        // 但录音只有 close() 收，open() 不管就会一直占着麦克风。
        stopRecording()
        profile = CodaBotStore.profile(host)
        petVisible = profile.petAnimation
        pet.applySkin(host, profile.avatarSkinId)
        rendered.clear()
        olderRemaining = emptyList()
        systemHint = null
        input = ""
        ensureRuntime()
        loadHistory()
    }

    /** 收起 Bot 页：释放运行时与录音，界面状态留待下次重建。 */
    fun close() {
        // 录音中退出页面：先把麦克风收干净，别留下一个还在录的线程。
        stopRecording()
        // 在途的转写结果也要作废，否则它会写进下次重建的输入框（#151）。
        asrGeneration++
        runtime?.let { runCatching { it.close() } }
        runtime = null
        runtimeSignature = ""
        // 代际自增：旧运行时的迟到回调据此丢弃，不再写进新会话（#150）。
        runtimeGeneration++
        // 页面代际也自增：迟到的附件导入/历史读取据此丢弃（#152）。
        pageGeneration++
        handler.removeCallbacksAndMessages(null)
        // 页面级状态一并复位：pendingReply 不清的话，重新进入后
        // 下一次 sendMessage 还会引用上次会话的那条消息（#156）。
        pendingReply = null
        olderRemaining = emptyList()
        rendered.clear()
    }

    private fun signatureOf(
        p: CodaBotProfile,
        providers: List<ProviderStore.Provider>,
    ): String =
        listOf(
            p.name,
            p.persona,
            p.systemPrompt,
            p.userName,
            p.userAbout,
            p.plannerProviderId,
            p.plannerModel,
            p.replyProviderId,
            p.replyModel,
            // 聊天偏好也要进签名（#1102 B1/B2/B3）：它们只在建桥时写进内核配置，
            // 不进签名的话改完设置页面不会重建桥，开关看起来就是坏的。
            p.privateContextSize.toString(),
            p.replyStyle,
            p.privateReplyPaused.toString(),
            p.kernelDebugLog.toString(),
            // 供应商端点与密钥也要进签名：只改 key 或 base URL 时上面几项不变，
            // 不重建运行时的话内核会一直用创建桥时的旧凭据。
            providerSignature(p.plannerProviderId, providers),
            providerSignature(p.replyProviderId, providers),
        ).joinToString("\u0001")

    /**
     * 供应商当前凭据的指纹；只用内存里的签名，不落盘。
     * key 用原值而不是 hashCode（OCR #824）：哈希碰撞会漏掉凭据变更；
     * 签名只活在内存里，不外泄。providers 由调用方一次 load 传入，
     * 不再每个 provider 各读一遍磁盘。
     */
    private fun providerSignature(
        providerId: String,
        providers: List<ProviderStore.Provider>,
    ): String {
        if (providerId.isEmpty()) return ""
        val provider = providers.firstOrNull { it.id == providerId } ?: return ""
        return "${provider.baseUrl}\u0002${provider.apiKey}\u0002${provider.apiType}"
    }

    private fun ensureRuntime() {
        val p = profile
        // 一次 load 供比较与赋值两处用（OCR #824）：此前开页最多 4 次全盘读。
        val providers = runCatching { ProviderStore.load(host) }.getOrDefault(emptyList())
        val sig = signatureOf(p, providers)
        // 页面代际变了也必须重建：open() 自增 runtimeGeneration 后，旧运行时回调
        // 捕获的是上一代，留着它，它发来的每条回复都会被代际守卫丢弃。
        if (runtime != null && sig == runtimeSignature && runtimePageGeneration == pageGeneration) return
        runtime?.let { runCatching { it.close() } }
        runtimeSignature = sig
        runtimePageGeneration = pageGeneration
        // 捕获本次代际：旧运行时在途的回复回来时对不上，直接丢弃（#150）。
        val generation = ++runtimeGeneration
        runtime =
            CodaBotRuntime(host, p) { message ->
                host.runOnUiThread {
                    if (generation != runtimeGeneration) return@runOnUiThread
                    // 持久化先于渲染（#780）：addBubble 是回复唯一的落盘点，页面暂离
                    // （别的 Activity 盖住、relayout 瞬时 detach）时不能把消息整个丢掉。
                    // 落盘放后台：磁盘写不能卡主线程，写完再回主线程渲染。
                    Bg.run {
                        val saved = CodaBotStore.appendMessage(host, message)
                        host.runOnUiThread {
                            // 写盘期间页面换代：这条回复不再渲染进可能已重建的新页面。
                            if (generation != runtimeGeneration) return@runOnUiThread
                            if (!saved) toast("回复未能保存到本地历史")
                            // 已单独落盘，addBubble 不再重复写。
                            addBubble(message, persist = false)
                            // 皮肤里没有 done 这个 clip，用 celebrate 播一次庆祝再回 idle。
                            pet.setActivity("celebrate")
                            handler.postDelayed(
                                { if (generation == runtimeGeneration) pet.setActivity(null) },
                                1_400L,
                            )
                        }
                    }
                }
            }
    }

    /** 读历史：长会话一次读盘并逐行解析，放后台；读完回主线程填状态。 */
    private fun loadHistory() {
        // 捕获页面代际：读取期间关页/重开就丢弃这份历史，别画进新页面。
        val historyGen = pageGeneration
        Bg.run {
            val history = CodaBotStore.messages(host)
            host.runOnUiThread {
                if (historyGen != pageGeneration) return@runOnUiThread
                renderHistory(history)
            }
        }
    }

    /**
     * 渲染历史：首屏只画最近 [HISTORY_FIRST_SCREEN] 条，更早的按批追加。
     *
     * 读取期间可能已经有新消息进来（运行时回复），按 id 去重后补在末尾，
     * 不能整表覆盖把刚收到的消息抹掉。
     */
    private fun renderHistory(history: List<CodaBotMessage>) {
        if (history.isEmpty()) {
            // 读取期间可能已经有运行时回复进来（rendered 非空）：有内容就不显示空会话提示，
            // 否则刚渲染的回复上方会一直挂着「这里只有你…」（OCR medium）。
            if (rendered.isEmpty()) systemHint = "这里只有你和${profile.name}，消息保存在本机。"
            return
        }
        val live = rendered.toList()
        val recent = history.takeLast(HISTORY_FIRST_SCREEN)
        olderRemaining = history.dropLast(recent.size)
        rendered.clear()
        rendered.addAll(recent)
        live.forEach { message ->
            if (rendered.none { it.id == message.id }) rendered.add(message)
        }
        scrollTick++
    }

    /** 往顶部再补一批：每批都是剩余里较新的一段，必须插到最上面（#149）。 */
    fun loadEarlier() {
        val plan = CodaBotHistoryBatch.plan(olderRemaining, HISTORY_BATCH)
        if (plan.batch.isEmpty()) return
        olderRemaining = plan.remaining
        // 插到最前；LazyColumn 按 key 记住首个可见项，插入不会让视口跳动。
        rendered.addAll(CodaBotHistoryBatch.INSERT_INDEX, plan.batch)
    }

    /** 追加一条消息到聊天列表。 */
    fun addBubble(
        message: CodaBotMessage,
        persist: Boolean = true,
        scrollToBottom: Boolean = true,
    ) {
        rendered.add(message)
        // 有消息后不再是空会话：撤掉空会话提示。
        systemHint = null
        // 渲染历史时不要每条都排队滚到底：上百条就是上百次滚动。
        if (scrollToBottom) scrollTick++
        val incoming = !message.fromUser
        if (incoming && persist) {
            pet.showDone(profile.name + "：我在这儿")
            // 落盘放后台线程：与 sendMessage 同口径，不在主线程写磁盘；失败提示回主线程弹。
            Bg.run {
                if (!CodaBotStore.appendMessage(host, message)) {
                    host.runOnUiThread { toast("回复未能保存到本地历史") }
                }
            }
        }
    }

    /** 发送当前输入框里的消息（引用回复随消息一起带上）。 */
    fun sendMessage() {
        val text = input.trim()
        if (text.isEmpty()) return
        val quoted = pendingReply
        clearReply()
        // 发送即进入 think：这些 manifest 里的 clip 名是 think，不是 thinking。
        pet.setActivity("think")
        input = ""
        val message =
            CodaBotMessage(
                fromUser = true,
                text = text,
                replyToId = quoted?.id.orEmpty(),
                replyToText = quoted?.text.orEmpty(),
                replyToFromUser = quoted?.fromUser ?: false,
            )
        // 写盘失败要让用户知道：气泡照样显示，但这条不会留在历史里（#142）。
        // 落盘放后台：保存历史不能卡主线程，失败提示回到主线程再弹。
        addBubble(message)
        Bg.run {
            if (!CodaBotStore.appendMessage(host, message)) {
                host.runOnUiThread { toast("消息未能保存到本地历史") }
            }
        }
        val generation = runtimeGeneration
        runtime?.send(text, message.replyToId, message.id) { error ->
            host.runOnUiThread {
                // 页面关闭/重开或运行时重建后，迟到的错误回调不能打到新一代页面（OCR medium）。
                if (generation != runtimeGeneration) return@runOnUiThread
                pet.showError(error)
                toast(error)
            }
        }
    }

    /** 长按一条消息：把它设为下一条消息的引用回复。 */
    fun quoteReply(message: CodaBotMessage) {
        pendingReply = message
    }

    /** 取消引用回复。 */
    fun clearReply() {
        pendingReply = null
    }

    /**
     * 语音输入：点一下开始录音，再点一下结束并把这段音频交给项目自己的 ASR 封装转写，
     * 转写结果直接追加到输入框。识别失败才退回系统识别器。
     */
    fun startVoiceInput() {
        if (recording) {
            finishRecording(auto = false)
            return
        }
        val r = AsrTester.Recorder(host)
        if (!r.start()) {
            fallbackRecognizer()
            return
        }
        recorder = r
        recording = true
        toast("正在录音，再点一下结束")
        handler.removeCallbacks(recordingTimeout)
        handler.postDelayed(recordingTimeout, RECORDING_LIMIT_MS)
    }

    /** 结束录音并交给 ASR；auto 表示到了时长上限自动收尾。 */
    private fun finishRecording(auto: Boolean) {
        if (!recording) return
        recording = false
        handler.removeCallbacks(recordingTimeout)
        val audio = recorder?.stop()
        recorder = null
        if (auto) toast("已到录音上限，开始识别")
        if (audio == null) {
            toast("没有录到音频")
            return
        }
        toast("正在识别…")
        // 捕获代际：页面关闭或重建后，这段旧录音的结果必须丢弃（#151）。
        val generation = ++asrGeneration
        // 走有界后台池（Bg），不再起裸线程（OCR medium）：线程复用、可观测；
        // 异常仍就地归类成识别失败。
        Bg.run {
            val result =
                runCatching {
                    val provider =
                        ProviderStore
                            .builtins()
                            .firstOrNull { it.id == ProviderStore.BUILTIN_DOUBAO_ASR }
                    if (provider != null) {
                        AsrTester.transcribe(provider, audio, "doubao-voice")
                    } else {
                        AsrTester.Result.Fail("没有可用的语音识别供应商")
                    }
                }.getOrElse {
                    AsrTester.Result.Fail(it.message ?: it.javaClass.simpleName)
                }
            host.runOnUiThread {
                // 代际变了（关页/新录音）：不写、不提示、不退回系统识别器。
                if (generation != asrGeneration) return@runOnUiThread
                when (result) {
                    is AsrTester.Result.Ok -> {
                        val text = result.text.trim()
                        if (text.isNotEmpty()) {
                            appendInput(text)
                        } else {
                            toast("没听清")
                        }
                    }

                    is AsrTester.Result.Fail -> {
                        toast(result.reason.ifBlank { "识别失败" })
                        fallbackRecognizer()
                    }
                }
            }
        }
    }

    /** 把一段听写拼进输入框：旧内容非空且结尾不是空白时补一个空格（#153）。 */
    private fun appendInput(text: String) {
        input =
            if (input.isBlank()) {
                text
            } else if (input.last().isWhitespace()) {
                "$input$text"
            } else {
                "$input $text"
            }
    }

    /**
     * 宿主切到后台时收掉录音。
     *
     * 以前只有 close() 会清录音，按 Home 键或切到别的 App 后麦克风一直被占用。
     */
    fun onHostPause() {
        if (!recording) return
        stopRecording()
        toast("已停止录音")
    }

    /** 收掉正在进行的录音（不进识别）。 */
    private fun stopRecording() {
        if (!recording) return
        recording = false
        handler.removeCallbacks(recordingTimeout)
        runCatching { recorder?.cancel() }
        recorder = null
    }

    /** 退回系统识别器（Compose 侧用 ActivityResultLauncher 启动，结果经 [handleVoiceResult] 回来）。 */
    private fun fallbackRecognizer() {
        // 启动时捕获 ASR 代际（#151）：系统识别器可能停在别的 Activity 很久，
        // 结果回来时页面已关闭或重建，迟到的转写必须丢弃，不能写进新的输入框。
        fallbackAsrGeneration = asrGeneration
        runCatching { openRecognizer() }
            .onFailure { toast("当前设备没有可用的语音识别服务") }
    }

    /** 系统识别器返回的文本（结果由组合里的 ActivityResultLauncher 转交进来）。 */
    fun handleVoiceResult(text: String) {
        // 代际对不上（页面已关闭/重建、又开了新录音）：迟到转写直接丢弃（#151）。
        if (text.isNotBlank() && fallbackAsrGeneration == asrGeneration) appendInput(text)
    }

    /** 选附件：结果由组合里的 ActivityResultLauncher 转交进来。 */
    fun pickAttachment() {
        runCatching { openDocument() }
            .onFailure { toast("无法打开文件选择器") }
    }

    /**
     * 导入附件：拷贝放后台、限制大小、失败删半成品（#152）。
     *
     * 之前整个 openInputStream + copyTo 都在主线程，选个大文件就卡住界面；
     * 失败时只弹一个 Toast，写了一半的临时文件还留在磁盘上。
     */
    fun importAttachment(uri: Uri) {
        val dir = File(host.filesDir, "coda-bot/attachments").apply { mkdirs() }
        val name = (uri.lastPathSegment ?: "attachment").substringAfterLast('/')
        val target = File(dir, "${System.currentTimeMillis()}-$name")
        // 不用 runtimeGeneration（OCR #824）：改人设/模型/密钥都会递增它，
        // 拷贝在途时配置一变，成功拷完的文件被静默丢弃且永远留在磁盘。
        // 用页面代际：只有 open()/close() 才递增（#152）。
        val targetPage = pageGeneration
        toast("正在读取附件…")
        Bg.run {
            val outcome =
                runCatching {
                    // 先按 provider 报告的尺寸挡一道；拿不到尺寸时在拷贝过程中计数兜底。
                    val declared = declaredSize(uri)
                    if (declared > ATTACHMENT_MAX_BYTES) error("附件过大（上限 ${ATTACHMENT_MAX_BYTES / 1024 / 1024}MB）")
                    val stream = host.contentResolver.openInputStream(uri) ?: error("无法读取文件")
                    stream.use { source ->
                        target.outputStream().use { sink ->
                            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                            var total = 0L
                            while (true) {
                                val read = source.read(buffer)
                                if (read <= 0) break
                                total += read
                                if (total > ATTACHMENT_MAX_BYTES) error("附件过大（上限 ${ATTACHMENT_MAX_BYTES / 1024 / 1024}MB）")
                                sink.write(buffer, 0, read)
                            }
                        }
                    }
                }.onFailure {
                    // 半成品必须删掉，否则会被后续逻辑当成有效附件读取。
                    runCatching { if (target.exists()) target.delete() }
                }
            host.runOnUiThread {
                // 页面代际变了（关页/重开）：结果丢弃，拷完的文件不能孤儿在 attachments 里。
                if (targetPage != pageGeneration) {
                    runCatching { if (target.exists()) target.delete() }
                    return@runOnUiThread
                }
                outcome
                    .onSuccess {
                        input = input + (if (input.isBlank()) "" else "\n") + "请读取附件文件：${target.absolutePath}"
                        toast("已附加：$name")
                    }.onFailure { toast(it.message ?: "附件读取失败") }
            }
        }
    }

    /** 向 provider 问文件尺寸；问不到返回 -1，由拷贝时的计数兜底。 */
    private fun declaredSize(uri: Uri): Long =
        runCatching {
            host.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val index = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (index >= 0 && cursor.moveToFirst() && !cursor.isNull(index)) cursor.getLong(index) else -1L
            } ?: -1L
        }.getOrDefault(-1L)

    private fun toast(value: String) = Toast.makeText(host, value, Toast.LENGTH_SHORT).show()

    companion object {
        /** 首屏渲染的历史条数。 */
        const val HISTORY_FIRST_SCREEN = 60

        /** 点「加载更早」时每次补的条数。 */
        const val HISTORY_BATCH = 100

        /** 单次录音上限，到点自动结束并转写。 */
        private const val RECORDING_LIMIT_MS = 60_000L

        /**
         * 附件大小上限（#152）。
         *
         * 附件是给模型读的文本/文档，不是媒体库；超过这个尺寸直接拒绝，
         * 免得把几百 MB 的视频整份拷进应用私有目录。
         */
        private const val ATTACHMENT_MAX_BYTES = 20L * 1024 * 1024
    }
}
