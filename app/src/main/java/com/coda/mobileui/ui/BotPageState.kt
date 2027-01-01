package com.coda.mobileui.ui

import android.app.Activity
import android.content.ActivityNotFoundException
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
import com.coda.mobileui.personal.CodaBotAttachments
import com.coda.mobileui.personal.CodaBotHistoryBatch
import com.coda.mobileui.personal.CodaBotMessage
import com.coda.mobileui.personal.CodaBotProfile
import com.coda.mobileui.personal.CodaBotRuntime
import com.coda.mobileui.personal.CodaBotStore
import java.io.File
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/**
 * Coda Bot 页的状态与业务逻辑（#1136 迁移）。
 *
 * 从旧 View 版 personal/CodaBotPage 搬来：聊天记录、运行时生命周期、代际守卫、
 * 语音/附件输入都保持原有行为，只把「操作 View」换成写 Compose 状态，由
 * [CodaBotPage] 组合读取；页面进出组合时调用 [open] / [close]。
 */
internal class BotPageState(
    private val host: Activity,
    /** 打开文件选择器（Compose 侧用 ActivityResultLauncher 实现）。 */
    private val openDocument: () -> Unit,
    private val startRecording: () -> Recording? = {
        val recorder = AsrTester.Recorder(host)
        if (recorder.start()) Recording(recorder::stop, recorder::cancel) else null
    },
    private val submitAsr: (() -> Unit) -> Boolean = Bg::tryRun,
    private val transcribe: (File) -> AsrTester.Result = ::transcribeRecording,
    private val recordingExecutor: Executor = recordingWorker,
    private val submitBotIo: (() -> Unit) -> Boolean = Bg::tryRun,
) {
    /** 已启动的录音：结束时交出 WAV，取消时由录音器自行清理。 */
    class Recording(
        val stop: () -> File?,
        val cancel: () -> Unit,
    )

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

    private val draftAttachments = CodaBotAttachments.References()
    private val replyAttachments = CodaBotAttachments.References()
    private var draft by mutableStateOf("")

    /** 只更新内存中的引用；编辑框每次改动都不能访问磁盘。 */
    var input: String
        get() = draft
        set(value) {
            draftAttachments.replace(value)
            draft = value
        }

    /** 正在引用回复的消息；null 表示没有。 */
    var pendingReply by mutableStateOf<CodaBotMessage?>(null)
        private set

    /** 新消息到达时自增，用来触发滚到底（加载更早时不触发，保持滚动锚点）。 */
    var scrollTick by mutableStateOf(0)
        private set

    /** 是否显示宠物（人设里的 petAnimation 开关）。 */
    var petVisible by mutableStateOf(true)
        private set

    enum class VoicePhase { IDLE, STARTING, RECORDING, STOPPING, TRANSCRIBING }

    var voicePhase by mutableStateOf(VoicePhase.IDLE)
        private set

    val recording get() = voicePhase == VoicePhase.STARTING || voicePhase == VoicePhase.RECORDING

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

    /** 仅主线程换代；录音工作器和转写任务在开始耗时操作前也检查。 */
    @Volatile
    private var asrGeneration = 0

    /**
     * 页面代际（#152）：只在 open()/close() 时自增。
     *
     * 不用 runtimeGeneration：改人设/模型/密钥时后者也会递增，那样附件拷贝、
     * 历史读取在途时配置一变，成功的结果就会被误判为过期丢弃（附件还会留下孤儿文件）。
     */
    private var pageGeneration = 0

    /** 等待 Compose 启动的系统识别请求；真正启动前还需复查代际。 */
    var recognizerRequest by mutableStateOf<Int?>(null)
        private set

    /** 已启动、尚未收到结果的请求。共用一个 launcher，不能被后来的请求覆盖。 */
    private var fallbackAsrGeneration: Int? = null

    /** 仅在 recordingExecutor 上读写。启动、停止、取消按提交顺序独占录音器。 */
    private var recorder: Recording? = null
    private val handler = Handler(Looper.getMainLooper())

    /** 录音上限；到点自动结束并转写，不在后台无限占麦克风。 */
    private val recordingTimeout = Runnable { finishRecording(auto = true) }

    /** 打开 Bot 页：每次进入都按最新配置重建运行时并读历史。 */
    fun open() {
        // 重建即换代：上一轮页面在途的回复/转写/附件结果都不该落到这一轮（#150 #151 #152）。
        runtimeGeneration++
        pageGeneration++
        clearReply()
        // 开页前先收掉上一轮可能还在跑的录音：旧运行时会在 ensureRuntime 里重建，
        // 但录音只有 close() 收，open() 不管就会一直占着麦克风。
        cancelVoiceInput()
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
        // 换代作废在途转写，收麦交给同一个工作器，不能让主线程等读线程退出。
        cancelVoiceInput()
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
        clearReply()
        draftAttachments.clear()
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
                    saveMessage(message) { saved ->
                        // 写盘期间页面换代：这条回复不再渲染进可能已重建的新页面。
                        if (generation != runtimeGeneration) return@saveMessage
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

    /** 读历史：长会话一次读盘并逐行解析，放后台；读完回主线程填状态。 */
    private fun loadHistory() {
        // 捕获页面代际：读取期间关页/重开就丢弃这份历史，别画进新页面。
        val historyGen = pageGeneration
        submitBotIo {
            val history = CodaBotAttachments.loadHistory(host)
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
            saveMessage(message) { if (!it) toast("回复未能保存到本地历史") }
        }
    }

    /** 保护清空草稿到后台追加历史之间的空窗，包括关页后仍在排队的写入。 */
    private fun saveMessage(
        message: CodaBotMessage,
        onSaved: (Boolean) -> Unit,
    ) {
        val writing = CodaBotAttachments.References()
        writing.replace(message.text)
        writing.retain(message.replyToText)
        val accepted =
            submitBotIo {
                val saved =
                    try {
                        CodaBotStore.appendMessage(host, message)
                    } finally {
                        writing.clear()
                    }
                host.runOnUiThread { onSaved(saved) }
            }
        if (!accepted) {
            writing.clear()
            onSaved(false)
        }
    }

    /** 发送当前输入框里的消息（引用回复随消息一起带上）。 */
    fun sendMessage() {
        val text = input.trim()
        if (text.isEmpty()) return
        val quoted = pendingReply
        // 发送即进入 think：这些 manifest 里的 clip 名是 think，不是 thinking。
        pet.setActivity("think")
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
        saveMessage(message) { if (!it) toast("消息未能保存到本地历史") }
        val generation = runtimeGeneration
        runtime?.send(text, message.replyToId, message.id, message.replyToText) { error ->
            host.runOnUiThread {
                // 页面关闭/重开或运行时重建后，迟到的错误回调不能打到新一代页面（OCR medium）。
                if (generation != runtimeGeneration) return@runOnUiThread
                pet.showError(error)
                toast(error)
            }
        }
        clearReply()
        input = ""
    }

    /** 长按一条消息：把它设为下一条消息的引用回复。 */
    fun quoteReply(message: CodaBotMessage) {
        replyAttachments.replace(message.text)
        pendingReply = message
    }

    /** 取消引用回复。 */
    fun clearReply() {
        replyAttachments.clear()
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
        if (voicePhase == VoicePhase.STOPPING) return
        // 从尝试启动就换代（包括麦克风不可用时的系统识别），不能等到停止才作废上一段。
        val generation = ++asrGeneration
        recognizerRequest = null
        voicePhase = VoicePhase.STARTING
        recordingExecutor.execute {
            if (generation != asrGeneration) return@execute
            val started = runCatching(startRecording).getOrNull()
            // 即使启动过程中已经离页，也要交给排在后面的 cancel 释放。
            recorder = started
            host.runOnUiThread {
                if (generation != asrGeneration || voicePhase != VoicePhase.STARTING) return@runOnUiThread
                if (started == null) {
                    voicePhase = VoicePhase.IDLE
                    recognizerRequest = generation
                } else {
                    voicePhase = VoicePhase.RECORDING
                    toast("正在录音，再点一下结束")
                    handler.postDelayed(recordingTimeout, RECORDING_LIMIT_MS)
                }
            }
        }
    }

    /** 即使在启动中按停止，也会排在 start 之后；重复点击或迟到的超时不重复 stop。 */
    fun finishRecording(auto: Boolean = false) {
        if (!recording) return
        voicePhase = VoicePhase.STOPPING
        handler.removeCallbacks(recordingTimeout)
        val generation = asrGeneration
        recordingExecutor.execute {
            if (generation != asrGeneration) return@execute // 离页的 cancel 会收掉录音器
            val current = recorder
            recorder = null
            // stop 包含 AudioRecord.stop、join 和 WAV 头回填，整个过程都不占用主线程。
            val audio =
                runCatching { current?.let { it.stop() } }
                    .onFailure { runCatching { current?.let { it.cancel() } } }
                    .getOrNull()
            host.runOnUiThread {
                if (generation != asrGeneration) {
                    if (audio != null) discardAudio(audio)
                    return@runOnUiThread
                }
                if (audio == null) {
                    voicePhase = VoicePhase.IDLE
                    toast("没有录到音频")
                } else {
                    submitRecording(audio, generation, auto)
                }
            }
        }
    }

    private fun discardAudio(audio: File) {
        recordingExecutor.execute { runCatching { audio.delete() } }
    }

    private fun submitRecording(
        audio: File,
        generation: Int,
        auto: Boolean,
    ) {
        voicePhase = VoicePhase.TRANSCRIBING
        val accepted =
            submitAsr {
                val result =
                    try {
                        if (generation != asrGeneration) return@submitAsr
                        transcribe(audio)
                    } catch (e: Throwable) {
                        AsrTester.Result.Fail(e.message ?: e.javaClass.simpleName)
                    } finally {
                        // 找不到供应商、任务过期或调用前抛错时，AsrTester 没机会清理 WAV。
                        runCatching { audio.delete() }
                    }
                host.runOnUiThread {
                    if (generation != asrGeneration) return@runOnUiThread
                    voicePhase = VoicePhase.IDLE
                    applyTranscription(result)
                }
            }
        // Bg.tryRun 拒绝时不会执行任务，文件仍归本次录音所有；不要改动新录音或草稿。
        if (!accepted) discardAudio(audio)
        if (generation != asrGeneration || voicePhase != VoicePhase.TRANSCRIBING) return
        if (!accepted) {
            voicePhase = VoicePhase.IDLE
            toast("语音识别正忙，请稍后重新录音")
        } else if (auto) {
            toast("已到录音上限，开始识别")
        }
    }

    private fun applyTranscription(result: AsrTester.Result) {
        when (result) {
            is AsrTester.Result.Ok -> {
                val text = result.text.trim()
                if (text.isNotEmpty()) appendInput(text) else toast("没听清")
            }

            is AsrTester.Result.Fail -> {
                toast(result.reason.ifBlank { "识别失败" })
                recognizerRequest = asrGeneration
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

    /** 已经启动系统识别器也会触发暂停，不能误作废它的返回值。 */
    fun onHostPause() {
        if (voicePhase == VoicePhase.IDLE && recognizerRequest == null) return
        val wasRecording = recording
        cancelVoiceInput()
        if (wasRecording) toast("已停止录音")
    }

    /** 先在主线程作废回调；启动未返回或停止正在等待时，清理也必须串行排队。 */
    fun cancelVoiceInput() {
        asrGeneration++
        recognizerRequest = null
        handler.removeCallbacks(recordingTimeout)
        if (recording || voicePhase == VoicePhase.STOPPING) {
            recordingExecutor.execute {
                val current = recorder
                recorder = null
                runCatching { current?.let { it.cancel() } }
            }
        }
        voicePhase = VoicePhase.IDLE
    }

    /** 失败回调与 Compose 实际启动之间可能又开始了录音；此时不能再打开系统识别器。 */
    fun launchPendingRecognizer(launch: () -> Unit) {
        val generation = recognizerRequest ?: return
        recognizerRequest = null
        if (generation != asrGeneration) return
        if (fallbackAsrGeneration != null) {
            toast("语音识别正忙，请稍后重试")
            return
        }
        fallbackAsrGeneration = generation
        try {
            launch()
        } catch (_: ActivityNotFoundException) {
            fallbackAsrGeneration = null
            toast("当前设备没有可用的语音识别服务")
        }
    }

    /** 系统识别器返回（含取消）：只消费一次，迟到的转写不能写进新输入框。 */
    fun handleVoiceResult(text: String) {
        val generation = fallbackAsrGeneration ?: return
        fallbackAsrGeneration = null
        if (generation == asrGeneration && text.isNotBlank()) appendInput(text)
    }

    /** 选附件：结果由组合里的 ActivityResultLauncher 转交进来。 */
    fun pickAttachment() {
        runCatching { openDocument() }
            .onFailure { toast("无法打开文件选择器") }
    }

    /** 附件与页面代际绑定，不因运行时配置变化作废（#152）。 */
    fun importAttachment(uri: Uri) {
        val name = (uri.lastPathSegment ?: "attachment").substringAfterLast("/")
        val targetPage = pageGeneration
        toast("正在读取附件…")
        val accepted =
            submitBotIo {
                val outcome =
                    runCatching {
                        CodaBotAttachments.copy(host, name, declaredSize(uri)) {
                            host.contentResolver.openInputStream(uri) ?: error("无法读取文件")
                        }
                    }
                host.runOnUiThread {
                    if (targetPage != pageGeneration) {
                        outcome.onSuccess { target ->
                            CodaBotAttachments.delivered(target)
                            submitBotIo { target.delete() }
                        }
                        return@runOnUiThread
                    }
                    outcome
                        .onSuccess { target ->
                            input = input + (if (input.isBlank()) "" else "\n") + "请读取附件文件：${target.absolutePath}"
                            CodaBotAttachments.delivered(target)
                            toast("已附加：$name")
                        }.onFailure { toast(it.message ?: "附件读取失败") }
                }
            }
        if (!accepted) toast("后台繁忙，请稍后重试")
    }

    /** 只从确认按钮进入，始终重新核对引用。 */
    fun clearUnusedAttachments() {
        val targetPage = pageGeneration
        val accepted =
            submitBotIo {
                val result = runCatching { CodaBotAttachments.clean(host, confirmed = true) }
                host.runOnUiThread {
                    if (targetPage != pageGeneration) return@runOnUiThread
                    result
                        .onSuccess { toast("已清理 $it 个未使用的附件副本") }
                        .onFailure { toast(it.message ?: "附件清理失败") }
                }
            }
        if (!accepted) toast("后台繁忙，请稍后重试")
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
        // 跨页面实例共用一个串行工作器，返回 Bot 时也先等上一页归还麦克风；网络转写仍走 Bg。
        private val recordingWorker =
            Executors.newSingleThreadExecutor { task ->
                Thread(task, "coda-bot-recorder").apply { isDaemon = true }
            }

        private fun transcribeRecording(audio: File): AsrTester.Result {
            val provider =
                ProviderStore.builtins().firstOrNull { it.id == ProviderStore.BUILTIN_DOUBAO_ASR }
                    ?: return AsrTester.Result.Fail("没有可用的语音识别供应商")
            return AsrTester.transcribe(provider, audio, "doubao-voice")
        }

        /** 首屏渲染的历史条数。 */
        const val HISTORY_FIRST_SCREEN = 60

        /** 点「加载更早」时每次补的条数。 */
        const val HISTORY_BATCH = 100

        /** 单次录音上限，到点自动结束并转写。 */
        private const val RECORDING_LIMIT_MS = 60_000L
    }
}
