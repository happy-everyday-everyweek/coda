package com.coda.mobileui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.widget.Toast
import androidx.annotation.MainThread
import androidx.annotation.WorkerThread
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.coda.mobileui.core.AgentAssets
import com.coda.mobileui.core.AppLog
import com.coda.mobileui.core.AsrClient
import com.coda.mobileui.core.AsrTester
import com.coda.mobileui.core.AutomationSchedule
import com.coda.mobileui.core.AutomationStore
import com.coda.mobileui.core.BackupCategory
import com.coda.mobileui.core.BackupImportFlow
import com.coda.mobileui.core.BackupRollback
import com.coda.mobileui.core.BackupTransaction
import com.coda.mobileui.core.Bg
import com.coda.mobileui.core.BrowserControl
import com.coda.mobileui.core.BuiltinMarketplaces
import com.coda.mobileui.core.ChatImportRunner
import com.coda.mobileui.core.CodaExtras
import com.coda.mobileui.core.DataBackup
import com.coda.mobileui.core.HooksCore
import com.coda.mobileui.core.ImportCancelToken
import com.coda.mobileui.core.ImportSessionOutcome
import com.coda.mobileui.core.OAuthProviders
import com.coda.mobileui.core.PetSkins
import com.coda.mobileui.core.PhoneControl
import com.coda.mobileui.core.ProviderStore
import com.coda.mobileui.core.ProxyHost
import com.coda.mobileui.core.SilentUpdater
import com.coda.mobileui.core.SystemPrompts
import com.coda.mobileui.core.UpdateChecker
import com.coda.mobileui.core.UpdateInstaller
import com.coda.mobileui.core.WebUiHost
import com.coda.mobileui.core.WorkBuddyGateway
import com.coda.mobileui.core.ZController
import com.coda.mobileui.ui.BackupProgressSheet
import com.coda.mobileui.ui.ComposeCodaSheet
import com.coda.mobileui.ui.DownloadProgress
import com.coda.mobileui.ui.PaletteSwatch
import com.coda.mobileui.ui.ProgressLog
import com.coda.mobileui.ui.ProgressLogState
import com.coda.mobileui.ui.SettingsAccentSwatch
import com.coda.mobileui.ui.SettingsList
import com.coda.mobileui.ui.SettingsPaletteStyleRow
import com.coda.mobileui.ui.SettingsSheetBody
import com.coda.mobileui.ui.SettingsSheetButton
import com.coda.mobileui.ui.SettingsSheetCheckbox
import com.coda.mobileui.ui.SettingsSheetError
import com.coda.mobileui.ui.SettingsSheetField
import com.coda.mobileui.ui.SettingsSheetOutlinedButton
import com.coda.mobileui.ui.SettingsSheetPickRow
import com.coda.mobileui.ui.SettingsSheetSection
import com.coda.mobileui.ui.SettingsSheetText
import com.coda.mobileui.ui.codaSystemBarsInset
import com.coda.mobileui.ui.rememberSeedPalette
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File

/** 可聚焦的供应商字段；提交失败时由表单把第一个错误项滚入视口。 */
internal enum class ProviderFormField {
    ID,
    API_KEY,
    MODELS,
    CONTEXT_WINDOW,
}

/** 供应商编辑表单状态。状态与持久化回调分离，便于在卡片内校验并保留草稿。 */
internal class ProviderFormState(
    existing: ProviderStore.Provider?,
    apiType: String,
    kind: ProviderStore.ProviderKind,
) {
    val kindOfRecord: ProviderStore.ProviderKind = existing?.kind ?: kind
    private val origin: ProviderStore.ProviderOrigin? = existing?.origin
    val typeOfRecord = mutableStateOf(existing?.apiType ?: apiType)
    val id = mutableStateOf(existing?.id ?: "")
    val name = mutableStateOf(existing?.name ?: "")
    val baseUrl = mutableStateOf(existing?.baseUrl ?: "")
    val apiKey = mutableStateOf(existing?.apiKey ?: "")
    val models = mutableStateOf(existing?.models?.joinToString(",") ?: "")
    val contextWindow = mutableStateOf((existing?.contextWindow ?: 200000).toString())
    val supportsImage = mutableStateOf(existing?.supportsImage ?: true)
    val supportsVideo = mutableStateOf(existing?.supportsVideo ?: false)
    val supportsAudio = mutableStateOf(existing?.supportsAudio ?: false)
    val supportsPdf = mutableStateOf(existing?.supportsPdf ?: true)
    val supportsToolCall = mutableStateOf(existing?.supportsToolCall ?: true)
    val idEditable: Boolean = existing == null

    // 只存资源 ID，避免把服务端回显、异常详情或密钥带入提示。
    private val errors = mutableStateOf<Map<ProviderFormField, Int>>(emptyMap())
    private val focusTarget = mutableStateOf<ProviderFormField?>(null)
    private val focusGeneration = mutableStateOf(0)

    fun errorFor(field: ProviderFormField): Int? = errors.value[field]

    fun focusFor(field: ProviderFormField): Int? = if (focusTarget.value == field) focusGeneration.value else null

    private fun showErrors(messages: Map<ProviderFormField, Int>) {
        errors.value = messages
        focusTarget.value = messages.keys.firstOrNull()
        focusGeneration.value += 1
    }

    private fun clearError(field: ProviderFormField) {
        errors.value = errors.value - field
        if (focusTarget.value == field) focusTarget.value = null
    }

    fun updateId(value: String) {
        id.value = value
        clearError(ProviderFormField.ID)
    }

    fun updateModels(value: String) {
        models.value = value
        clearError(ProviderFormField.MODELS)
        clearError(ProviderFormField.API_KEY)
    }

    fun updateContextWindow(value: String) {
        contextWindow.value = value
        clearError(ProviderFormField.CONTEXT_WINDOW)
    }

    fun updateApiKey(value: String) {
        apiKey.value = value
        clearError(ProviderFormField.API_KEY)
    }

    fun updateBaseUrl(value: String) {
        baseUrl.value = value
        clearError(ProviderFormField.API_KEY)
    }

    /** 一次标出全部错误，按表单顺序定位首项。ASR 表单没有上下文输入框。 */
    private fun validate(): ProviderStore.Provider? {
        val idValue = id.value.trim()
        val modelList =
            models.value
                .split(',', '，')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .toMutableList()
        val context =
            contextWindow.value
                .trim()
                .toIntOrNull()
                ?.takeIf { it > 0 }
        val messages =
            buildMap {
                if (idValue.isEmpty()) put(ProviderFormField.ID, R.string.provider_id_required)
                if (modelList.isEmpty()) put(ProviderFormField.MODELS, R.string.provider_models_required)
                if (kindOfRecord == ProviderStore.ProviderKind.LLM && context == null) {
                    put(ProviderFormField.CONTEXT_WINDOW, R.string.provider_context_invalid)
                }
            }
        showErrors(messages)
        if (messages.isNotEmpty()) return null
        return ProviderStore.Provider(
            id = idValue,
            name = name.value.trim().ifEmpty { idValue },
            apiType = typeOfRecord.value.ifEmpty { "openai-chat-completions" },
            baseUrl = ProviderStore.normalizeBaseUrl(baseUrl.value, typeOfRecord.value),
            // 内核的 access.apiKey 是非空必填；无鉴权本地网关也必须有占位字符串。
            apiKey = apiKey.value.trim().ifEmpty { "coda-no-key" },
            models = modelList,
            contextWindow = context ?: 200000,
            supportsImage = supportsImage.value,
            supportsVideo = supportsVideo.value,
            supportsAudio = supportsAudio.value,
            supportsPdf = supportsPdf.value,
            supportsToolCall = supportsToolCall.value,
            kind = kindOfRecord,
            origin = origin ?: ProviderStore.ProviderOrigin.MANUAL,
        )
    }

    /** 校验并尝试落盘；失败时保留草稿、显示卡片内错误，不把敏感值带入文案。 */
    fun submit(persist: (ProviderStore.Provider) -> Boolean): ProviderStore.Provider? {
        val record = validate() ?: return null
        val persisted =
            try {
                persist(record)
            } catch (_: Exception) {
                false
            }
        if (!persisted) {
            // 修改现有配置时 ID 不可编辑，定位到两个表单共有、可聚焦的最后一项。
            showErrors(mapOf(ProviderFormField.MODELS to R.string.provider_save_failed))
            return null
        }
        return record
    }

    fun markTestFailed(message: Int = R.string.provider_test_failed) {
        showErrors(mapOf(ProviderFormField.API_KEY to message))
    }
}

/** 供应商表单字段；所有校验错误都留在 Sheet 内，并且 API key 默认使用密码语义。 */
@Composable
@Suppress("FunctionName")
internal fun ProviderFormFields(
    state: ProviderFormState,
    onSaveAndTest: (() -> Unit)? = null,
    onTypeClick: () -> Unit,
) {
    val isLlm = state.kindOfRecord == ProviderStore.ProviderKind.LLM
    val isAsr = state.kindOfRecord == ProviderStore.ProviderKind.ASR
    Text(
        text = stringResource(R.string.provider_type, state.typeOfRecord.value),
        color = MaterialTheme.colorScheme.onSurface,
        fontSize = 13.sp,
        modifier =
            Modifier
                .fillMaxWidth()
                .clickable(onClick = onTypeClick)
                .heightIn(min = 48.dp)
                .padding(vertical = 12.dp),
    )
    SettingsSheetField(
        value = state.id.value,
        onValueChange = state::updateId,
        placeholder = stringResource(R.string.provider_id_hint),
        enabled = state.idEditable,
        errorText = state.errorFor(ProviderFormField.ID)?.let { stringResource(it) },
        focusRequest = state.focusFor(ProviderFormField.ID),
    )
    SettingsSheetField(
        value = state.name.value,
        onValueChange = { state.name.value = it },
        placeholder = stringResource(R.string.provider_name_hint),
    )
    SettingsSheetField(
        value = state.baseUrl.value,
        onValueChange = state::updateBaseUrl,
        placeholder = stringResource(if (isAsr) R.string.provider_asr_endpoint_hint else R.string.provider_endpoint_hint),
        keyboardType = KeyboardType.Uri,
    )
    SettingsSheetField(
        value = state.apiKey.value,
        onValueChange = state::updateApiKey,
        placeholder = stringResource(R.string.provider_api_key_hint),
        password = true,
        allowReveal = true,
        errorText = state.errorFor(ProviderFormField.API_KEY)?.let { stringResource(it) },
        focusRequest = state.focusFor(ProviderFormField.API_KEY),
    )
    SettingsSheetField(
        value = state.models.value,
        onValueChange = state::updateModels,
        placeholder = stringResource(if (isAsr) R.string.provider_asr_models_hint else R.string.provider_models_hint),
        errorText = state.errorFor(ProviderFormField.MODELS)?.let { stringResource(it) },
        focusRequest = state.focusFor(ProviderFormField.MODELS),
    )
    if (isLlm) {
        SettingsSheetField(
            value = state.contextWindow.value,
            onValueChange = state::updateContextWindow,
            placeholder = stringResource(R.string.provider_context_window_hint),
            keyboardType = KeyboardType.Number,
            errorText = state.errorFor(ProviderFormField.CONTEXT_WINDOW)?.let { stringResource(it) },
            focusRequest = state.focusFor(ProviderFormField.CONTEXT_WINDOW),
        )
        SettingsSheetCheckbox(
            stringResource(R.string.provider_supports_image),
            state.supportsImage.value,
        ) { state.supportsImage.value = it }
        SettingsSheetCheckbox(
            stringResource(R.string.provider_supports_video),
            state.supportsVideo.value,
        ) { state.supportsVideo.value = it }
        SettingsSheetCheckbox(
            stringResource(R.string.provider_supports_audio),
            state.supportsAudio.value,
        ) { state.supportsAudio.value = it }
        SettingsSheetCheckbox(stringResource(R.string.provider_supports_pdf), state.supportsPdf.value) { state.supportsPdf.value = it }
        SettingsSheetCheckbox(stringResource(R.string.provider_supports_tools), state.supportsToolCall.value) {
            state.supportsToolCall.value =
                it
        }
    }
    if (isAsr && onSaveAndTest != null) {
        SettingsSheetText(
            text = stringResource(R.string.provider_test_note),
            fontSize = 12.sp,
            modifier = Modifier.padding(top = 8.dp),
        )
        SettingsSheetOutlinedButton(label = stringResource(R.string.provider_save_and_test), onClick = onSaveAndTest)
    }
}

/** 从识别到最后一条创建只占一个批次（#813）。只有主线程能交接批次、交付结果。 */
internal class SettingsChatImports(
    private val hostClosed: () -> Boolean,
) {
    companion object {
        // 识别失败、取消或宿主已销毁时也要清理，不能依赖已取消的页面 scope。
        fun deleteAsync(file: File?) {
            if (file == null) return
            Dispatchers.IO.asExecutor().execute { runCatching { file.delete() } }
        }
    }

    /** 识别时固定确认页显示的目录；其他任务切换工作区不能改变本批次的写入目标。 */
    class Destination(
        val controller: ZController,
    ) {
        val workspacePath = controller.workspacePath()

        @WorkerThread
        fun create(
            history: JSONObject,
            token: ImportCancelToken,
        ): ImportSessionOutcome = controller.createImportedSessionDetailed(history, workspaceOverride = workspacePath, cancelToken = token)
    }

    @Volatile private var current: Batch? = null

    @MainThread
    fun begin(): Batch? {
        if (current != null || hostClosed()) return null
        return Batch().also { current = it }
    }

    @MainThread
    fun destroy() {
        current?.cancel()
        current = null
    }

    inner class Batch {
        private val token = ImportCancelToken()

        @Volatile private var worker: Thread? = null

        // 结果未知也要停写，但与用户主动关闭不同：仍须展示核对提示。
        private var dismissed = false
        private var unknownTitle: String? = null

        @MainThread
        fun cancel() {
            token.cancel()
            dismissed = true
            worker?.interrupt()
        }

        fun isActive(): Boolean = !token.isCancelled && current === this && !hostClosed()

        private fun shouldStop(): Boolean = !isActive() || Thread.currentThread().isInterrupted

        @WorkerThread
        fun <T> work(block: () -> T): T? {
            // 先登记再检查：提前取消由 token 兜底，稍后取消能中断已经开始的解析。
            worker = Thread.currentThread()
            return try {
                if (shouldStop()) null else block()
            } catch (e: Exception) {
                token.cancel()
                AppLog.w("ChatImport", "导入中断：${e.javaClass.simpleName}")
                null
            } finally {
                worker = null
            }
        }

        @WorkerThread
        fun importPrepared(
            prepared: File,
            adapterId: String?,
            onProgress: (Int, Int) -> Unit,
            createSession: (JSONObject, ImportCancelToken) -> ImportSessionOutcome,
        ): ChatImportRunner.Report? =
            try {
                work {
                    ChatImportRunner.importPrepared(
                        prepared = prepared,
                        adapterId = adapterId,
                        onProgress = onProgress,
                        isCancelled = ::shouldStop,
                        createSession = { history -> create(history, createSession) },
                    )
                }
            } finally {
                token.cancel()
                runCatching { prepared.delete() }
            }

        @WorkerThread
        private fun create(
            history: JSONObject,
            createSession: (JSONObject, ImportCancelToken) -> ImportSessionOutcome,
        ): Boolean {
            // 单条解析也可能耗时；提交前再查，之后由同一 token 守住内核写入。
            if (shouldStop()) return false
            val outcome =
                try {
                    createSession(history, token)
                } catch (_: Exception) {
                    // runner 会把回调异常吞成普通失败；此处不能假定未发送。
                    ImportSessionOutcome.OUTCOME_UNKNOWN
                }
            return when (outcome) {
                ImportSessionOutcome.CREATED -> {
                    true
                }

                ImportSessionOutcome.FAILED_NOT_SENT -> {
                    false
                }

                ImportSessionOutcome.OUTCOME_UNKNOWN -> {
                    token.cancel()
                    unknownTitle = history.optString("title")
                    false
                }
            }
        }

        @MainThread
        fun finish(): Boolean {
            if (current !== this) return false
            token.cancel()
            current = null
            return !hostClosed()
        }

        /** 只交付一次。已发出但未确认的创建只能刷新列表核对，不能沿用 runner 的失败摘要。 */
        @MainThread
        fun complete(
            report: ChatImportRunner.Report?,
            refresh: () -> Unit,
        ): String? {
            if (!finish()) return null
            val title = unknownTitle
            if (!dismissed || title != null) refresh()
            if (dismissed) return null
            if (title == null) return report?.summary() ?: "导入中断"
            return buildString {
                append("「$title」的创建结果未知，可能已导入。本批已停止，未重试。请先核对会话列表，避免重复导入。")
                if (report != null) {
                    // 布尔接口把结果未知的这一条也计入 skipped，不能把它算作确定跳过。
                    append("\n此前已确认导入 ${report.imported} 个会话，跳过 ${report.skipped - 1} 个。")
                    report.degradations?.let { append("\n$it") }
                }
            }
        }
    }
}

/**
 * 设置的二级页面（Compose 版，#1136）。
 *
 * 页面本体是 [SettingsList] 渲染的 [SettingRow] 列表；页内层级由 [SettingsNavStack]
 * 记录，返回键 / 顶栏返回先回上一层、栈底才退出。所有弹卡改用 [ComposeCodaSheet]，
 * 弹卡内容由状态驱动重组（替代旧版手工 `refreshContent` 重建视图）。
 */
class SettingsDetailActivity :
    BaseActivity(),
    SettingsActionListener {
    private lateinit var store: SettingsStore
    private var pageKey: String = PAGE_SYSTEM

    /**
     * 页内层级栈（#612）。栈底是进入时的初始页，pop 到 null 才 finish。
     * onCreate 里按 intent/savedInstanceState 重建。
     */
    private var nav: SettingsNavStack = SettingsNavStack(PAGE_SYSTEM)

    /** 当前正在看的供应商类型（两级页面共用一页时靠它区分）。 */
    private var providerKind: ProviderStore.ProviderKind = ProviderStore.ProviderKind.LLM
    private var firstResume = true

    /** 进入插件页时的一次性内置市场源同步标记。 */
    private var marketSyncedOnEnter = false

    /** 提示词编辑器返回后刷新状态；系统提示词改过则重启内核生效。 */
    private var pendingPromptRestart = false

    /** 当前页内容（标题 + 行）。Compose 读它重组；renderPage 负责刷新。 */
    private val pageFrame = mutableStateOf(PageFrame(0, SettingsPage("", emptyList())))

    /** 页内导航代际：只有 push / pop 才递增，触发页面切换动画。 */
    private var nextPageGeneration = 0

    private var motionForward = true

    /** 底部提示（旧版挂在页面内容根上的 Snackbar，Compose 下改用 SnackbarHost）。 */
    private val snackbarHostState = SnackbarHostState()
    private var snackJob: Job? = null
    private val pageScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val promptEditorLauncher =
        registerForActivityResult(
            androidx.activity.result.contract.ActivityResultContracts
                .StartActivityForResult(),
        ) { result ->
            if (pendingPromptRestart && result.resultCode == RESULT_OK) restartCoreForPrompts()
            pendingPromptRestart = false
            // 保存/恢复默认后必须作废状态快照：TTL 内 ensureSnapshot 会短路，
            // 行里会一直显示旧状态（刚改成「已修改」却仍写「默认」）。
            if (result.resultCode == RESULT_OK) SettingsData.invalidateSnapshots(SnapshotKeys.SYSPROMPTS)
            renderPage()
        }

    /** 导出备份：由系统文件选择器给出目标 zip。 */
    private val backupExportLauncher =
        registerForActivityResult(
            androidx.activity.result.contract.ActivityResultContracts
                .CreateDocument("application/zip"),
        ) { uri: Uri? -> if (uri != null) doExportBackup(uri) }

    /** 导入备份：选一个 zip 文件。 */
    private val backupImportLauncher =
        registerForActivityResult(
            androidx.activity.result.contract.ActivityResultContracts
                .OpenDocument(),
        ) { uri: Uri? -> if (uri != null) confirmImportCategories(uri) }

    /** 从已注册平台的导出包导入聊天记录（#733 / #1107，入口对各来源通用）。 */
    private val chatImportLauncher =
        registerForActivityResult(
            androidx.activity.result.contract.ActivityResultContracts
                .OpenDocument(),
        ) { uri: Uri? -> if (uri != null) confirmChatImport(uri) }

    private val chatImports = SettingsChatImports { isFinishing || isDestroyed }

    /** Coda Bot 本地图片：选图后写入 Bot 配置。 */
    private val codaBotAvatarLauncher =
        registerForActivityResult(
            androidx.activity.result.contract.ActivityResultContracts
                .OpenDocument(),
        ) { uri: Uri? ->
            if (uri != null) {
                runCatching {
                    contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                val profile =
                    com.coda.mobileui.personal.CodaBotStore
                        .profile(this)
                com.coda.mobileui.personal.CodaBotStore
                    .setAvatar(this, profile.avatarSkinId, uri)
                renderPage()
            }
        }

    /** 供应商配置防抖重启（连续保存合并为一次）。 */
    private val providerRestartHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var pendingProviderRestart: Runnable? = null

    /** GitHub 登录轮询。 */
    private val ghHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var ghPollRunnable: Runnable? = null

    /**
     * 轮询是否仍然有效（#608）。
     *
     * 网络回调可能晚于 onDestroy 返回，只靠 removeCallbacks 挡不住已在途的那一次；
     * 回调入口先看这个标记，避免把 Runnable 重新挂回 Handler 并改已销毁页面的 UI。
     */
    @Volatile
    private var ghPolling = false

    // ---- 扩展页异步数据（使用统计 / 插件 / MCP）----
    private val extrasCache = HashMap<String, org.json.JSONObject>()
    private val extrasLoading = HashSet<String>()

    /** 拉取失败的原因：有值就渲染错误页并给出重试入口，不把「正在读取…」永久留在界面上。 */
    private val extrasError = HashMap<String, String>()

    /** 正在后台预热的快照键，防止 renderPage 与预热回调互相触发成循环（#615）。 */
    private val snapshotLoading = HashSet<String>()

    /** 当前页面属于哪一个异步数据源。 */
    private fun extrasKind(): String? =
        when (pageKey) {
            PAGE_USAGE -> "usage"

            PAGE_PLUGINS -> "plugins"

            // 市场页同样吃 plugins 数据源（OCR #820）：漏了它时拉取失败
            // 只会永远停在「正在读取…」，没有错误页与重试。
            PAGE_PLUGIN_MARKET -> "plugins"

            PAGE_MCP -> "mcp"

            else -> null
        }

    /** 失败且没有缓存时给出错误页；返回 null 表示正常渲染。 */
    private fun extrasFailurePage(): SettingsPage? {
        val kind = extrasKind() ?: return null
        if (extrasCache.containsKey(kind)) return null
        val message = extrasError[kind] ?: return null
        return SettingsPage(
            "加载失败",
            listOf(
                SettingRow.Value("没能读取数据", message),
                SettingRow.Value("重试", "重新从运行时拉取", "extras_refresh:$kind"),
                SettingRow.Value("说明", "内核未启动或正在重启时会失败，稍后重试即可"),
            ),
        )
    }

    private fun usageRange(): String =
        getSharedPreferences("zcode_bridge", MODE_PRIVATE)
            .getString("usage_range", "7d") ?: "7d"

    /** 首次进入异步页时拉取数据；成功后缓存并重渲染。 */
    private fun ensureExtrasLoaded(kind: String) {
        // automations/hooks 的刷新走快照作废（OCR #820）：它们没有 extras 拉取
        // 分支，落进下面的 when 会白占 extrasLoading 且永不移除（永久泄漏），
        // 「刷新」行也毫无效果。
        if (kind == SnapshotKeys.AUTOMATIONS || kind == SnapshotKeys.HOOKS) {
            SettingsData.invalidateSnapshots(kind)
            renderPage()
            return
        }
        if (extrasCache.containsKey(kind) || extrasLoading.contains(kind)) return
        // 未知类别在触碰 extrasLoading 之前拒绝，防止泄漏卡住后续拉取。
        if (kind != "usage" && kind != "plugins" && kind != "mcp") return
        extrasLoading.add(kind)
        extrasError.remove(kind)
        val zc = ZController.get(this)
        val done: (Boolean, org.json.JSONObject?) -> Unit = { ok, data ->
            extrasLoading.remove(kind)
            if (ok && data != null) {
                extrasCache[kind] = data
                extrasError.remove(kind)
            } else {
                // 失败要落到界面上：否则页面永远停在「正在读取…」，也没有重试入口。
                extrasError[kind] = "运行时没有返回数据，可能是内核尚未就绪或正在重启"
            }
            runOnUiThread {
                // 迟到的 RPC 结果不能在已销毁的实例上重建视图（OCR low #829）：
                // renderPage 会调 ZController.get/ensureSnapshot 并重排整棵树。
                if (isFinishing || isDestroyed) return@runOnUiThread
                renderPage()
            }
        }
        when (kind) {
            "usage" -> zc.fetchUsageStats(usageRange(), done)
            "plugins" -> zc.fetchPluginsOverview(done)
            "mcp" -> zc.fetchMcpList(done)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        store = SettingsStore.get(this)
        pageKey = savedInstanceState?.getString(KEY_PAGE) ?: intent.getStringExtra(EXTRA_PAGE) ?: PAGE_SYSTEM
        // 层级栈也要恢复：否则旋转后子页的返回会直接退出设置（#612）。
        nav =
            SettingsNavStack.restore(
                SettingsNavStack.decode(savedInstanceState?.getString(KEY_PAGE_TRAIL)),
                fallback = pageKey,
            )
        pageKey = nav.current
        // 恢复供应商二级页的类别；解析失败时保持默认 LLM。
        savedInstanceState?.getString(KEY_PROVIDER_KIND)?.let { name ->
            runCatching { ProviderStore.ProviderKind.valueOf(name) }.getOrNull()?.let { providerKind = it }
        }
        // 恢复导出勾选（#805）：SAF 对话框开着时旋转/进程死亡会重建 Activity，
        // 不恢复就退回 DEFAULT 全选，用户明确取消的凭据类被静默导出。
        // 键缺失（旧版本存的 state）时不导出而是让用户重选：宁可多一步，
        // 不能把「不知道选了什么」当成「全选」。
        savedInstanceState?.getStringArrayList(KEY_BACKUP_CATEGORIES)?.let { keys ->
            val restored = keys.mapNotNull { k -> BackupCategory.entries.firstOrNull { it.key == k } }.toSet()
            pendingBackupCategories = restored
            backupSelectionRestored = true
        }
        if (savedInstanceState != null && !backupSelectionRestored) {
            // 重建前可能正停在 SAF 对话框：选择丢了就清空，回调来时拒绝导出。
            pendingBackupCategories = emptySet()
        }

        // 系统返回键与顶栏返回保持一致：子页先回上一层，根页才退出。
        onBackPressedDispatcher.addCallback(
            this,
            object : androidx.activity.OnBackPressedCallback(true) {
                override fun handleOnBackPressed() = goBack()
            },
        )
        setCodaContent { _ -> SettingsDetailScreen() }
        renderPage()
        // 进入插件页时自动写入内置市场源并刷新市场索引。
        syncMarketplacesOnEnter()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        // 记住当前所在的二级页：旋转、分屏尺寸变化后重新创建时回到同一层。
        outState.putString(KEY_PAGE, pageKey)
        outState.putString(KEY_PAGE_TRAIL, SettingsNavStack.encode(nav.trail()))
        // 供应商二级页的类别也要存：否则 ASR 列表旋转后会退回 LLM。
        outState.putString(KEY_PROVIDER_KIND, providerKind.name)
        // 导出勾选也要存（#805）：SAF 对话框开着时重建，回调落到新实例，
        // 不存就退回全选，用户取消的凭据类被静默导出。
        outState.putStringArrayList(KEY_BACKUP_CATEGORIES, ArrayList(pendingBackupCategories.map { it.key }))
        super.onSaveInstanceState(outState)
    }

    // ------------------------------------------------------------ 页面骨架（Compose）

    /** 整页内容：顶栏返回 + 页面标题 + 设置列表 + 底部提示。 */
    @Composable
    @Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
    private fun SettingsDetailScreen() {
        Box(modifier = Modifier.fillMaxSize().codaSystemBarsInset()) {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .height(56.dp)
                            .padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = { goBack() }) {
                        Icon(
                            painter = painterResource(R.drawable.ic_arrow_back),
                            contentDescription = stringResource(R.string.settings_back),
                            tint = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
                AnimatedContent(
                    targetState = pageFrame.value,
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    contentKey = { it.generation },
                    transitionSpec = {
                        // 方向与旧 navigatePage 一致：前进时旧页左移、新页从右进；返回相反。
                        val forward = motionForward
                        val enter =
                            slideInHorizontally(tween(Motion.QUICK.toInt())) { w ->
                                if (forward) w / 3 else -w / 3
                            } + fadeIn(tween(Motion.QUICK.toInt()))
                        val exit =
                            slideOutHorizontally(tween(Motion.QUICK.toInt())) { w ->
                                if (forward) -w / 3 else w / 3
                            } + fadeOut(tween(Motion.QUICK.toInt()))
                        enter togetherWith exit
                    },
                    label = "settingsPage",
                ) { frame ->
                    Column(
                        modifier =
                            Modifier
                                .fillMaxSize()
                                .verticalScroll(rememberScrollState())
                                .padding(bottom = 24.dp),
                    ) {
                        Text(
                            text = frame.page.title,
                            style = MaterialTheme.typography.headlineMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier =
                                Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 32.dp)
                                    .padding(bottom = 12.dp),
                        )
                        SettingsList(
                            rows = frame.page.rows,
                            listener = this@SettingsDetailActivity,
                            onCategoryClick = { target -> onCategoryClick(target) },
                        )
                    }
                }
            }
            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier.align(Alignment.BottomCenter),
            )
        }
    }

    /** 一级分类入口：子页统一从 providers_kind 走。 */
    private fun onCategoryClick(target: String) {
        when (target) {
            "providers_llm" -> {
                providerKind = ProviderStore.ProviderKind.LLM
                pushPage(PAGE_PROVIDERS_OF_KIND)
            }

            "providers_asr" -> {
                providerKind = ProviderStore.ProviderKind.ASR
                pushPage(PAGE_PROVIDERS_OF_KIND)
            }

            else -> {
                Unit
            }
        }
    }

    /**
     * 页内换页（push / pop）。
     *
     * 旧版用 View 属性动画先滑出旧内容、换内容后再滑入；这里只递增导航代际，
     * 由 [SettingsDetailScreen] 的 AnimatedContent 按方向播过渡。
     */
    private fun navigatePage(
        forward: Boolean,
        block: () -> Unit,
    ) {
        motionForward = forward
        // 直接递增导航代际：不再用「下一次 render 消费」的布尔标记——block 若把
        // renderPage 推迟到回调（异步结果）里，finally 复位会把标记吃掉，过渡就丢了。
        ++nextPageGeneration
        block()
    }

    /** 返回：按真实层级弹栈，栈底才退出（#612）。 */
    private fun goBack() {
        val back = nav.pop()
        if (back != null) {
            // 回到上一级：方向相反（旧页右滑出、新页从左推入）。
            navigatePage(forward = false) {
                pageKey = back
                renderPage()
            }
            return
        }
        finish()
    }

    /** 页内前进一层：记录来源，返回时才回得到上一级（#612）。 */
    private fun pushPage(page: String) {
        navigatePage(forward = true) {
            nav.push(page)
            pageKey = page
            renderPage()
        }
    }

    override fun onResume() {
        super.onResume()
        // 从供应商管理页返回时刷新列表；首次进入不重复渲染
        if (firstResume) {
            firstResume = false
            return
        }
        if (pageKey == PAGE_COMPUTER) {
            // 该跑未跑（如从系统设置授权返回）：尝试补启；失败时状态行会显示“已停止”。
            // 走 startIfEnabled：开关判定在 PhoneControl 的临界区内完成，不会和停用交错（#988）。
            Bg.run {
                BackupRollback.withRecoveredSettings(applicationContext) { PhoneControl.startIfEnabled(applicationContext) }
            }
        }
        if (pageKey == PAGE_PROVIDERS || pageKey == PAGE_PROVIDERS_OF_KIND || pageKey == PAGE_SUBAGENTS ||
            pageKey == PAGE_SKILLS || pageKey == PAGE_COMMANDS ||
            pageKey == PAGE_AUTOMATIONS || pageKey == PAGE_HOOKS || pageKey == PAGE_COMPUTER ||
            pageKey == PAGE_GITHUB || pageKey == PAGE_BROWSER
        ) {
            renderPage()
        }
    }

    override fun onDestroy() {
        // 先撤销尚未写出的创建请求，再中断识别或导入线程。已写入的会话保留。
        chatImports.destroy()
        // 在途更新下载与检查随页面终止（#776，OCR r9 medium）。
        updateDownloadCancel?.cancel()
        updateDownloadCancel = null
        updateCheckCancel?.cancel()
        updateCheckCancel = null
        // ASR 测试可能还在录音或挂着实时会话，页面退出时必须收干净，
        // 否则麦克风会一直被占用。取消 scope 会连带触发
        // transcribeStream 的 awaitClose，那里负责停录音与关会话。
        AppLog.i("AsrUi", "页面销毁，取消全部 ASR 任务")
        asrJob?.cancel()
        asrScope.cancel()
        // 页面自己的提示协程也要收干净。
        pageScope.cancel()
        snackJob = null
        // 只取消页面自己的 scope 不够：AsrClient 内部的计时协程挂在它自己的 scope 上，
        // 录音器与实时会话也要由它显式释放。close() 是终态，本实例随页面一起作废（#181）。
        // 用 Lazy.isInitialized 判断：没进过 ASR 测试就不必为了关闭而凭空创建一个客户端。
        if (asrClientLazy.isInitialized()) {
            val client = asrClientLazy.value
            Thread {
                // close 会 cancelAndJoin 内部任务，卡在 IO 上就没有返回值（OCR low #829）：
                // 这个守护线程会一直握着 AsrClient 与 Activity context，进程退出时才被硬杀，
                // 录音器可能停在打开状态。给个上限，超时也当作清理完成。
                runCatching {
                    kotlinx.coroutines.runBlocking {
                        kotlinx.coroutines.withTimeout(5_000) { client.close() }
                    }
                }
            }.apply { isDaemon = true }.start()
        }
        stopGitHubPolling()
        // OCR low #606：保存供应商后的 700ms 延迟重启挂在 Activity 上，页面先退
        // 就会带着已销毁的实例执行并弹提示。销毁时撤掉挂起任务。
        pendingProviderRestart?.let { providerRestartHandler.removeCallbacks(it) }
        pendingProviderRestart = null
        super.onDestroy()
    }

    private fun currentPage(): SettingsPage {
        // 异步页拉取失败时先给错误页与重试入口，不再停在「正在读取…」。
        extrasFailurePage()?.let { return it }
        return when (pageKey) {
            PAGE_APPEARANCE -> {
                SettingsData.appearance(store)
            }

            PAGE_GENERAL -> {
                SettingsData.general(store)
            }

            PAGE_ABOUT -> {
                SettingsData.about(this)
            }

            PAGE_PLUGIN_MARKET -> {
                ensureExtrasLoaded("plugins")
                SettingsData.pluginMarket(extrasCache["plugins"])
            }

            PAGE_PROVIDERS -> {
                SettingsData.providers(this)
            }

            PAGE_PROVIDERS_OF_KIND -> {
                SettingsData.providersOfKind(this, providerKind)
            }

            PAGE_SUBAGENTS -> {
                SettingsData.subagents(this)
            }

            PAGE_SKILLS -> {
                SettingsData.skills(this)
            }

            PAGE_COMMANDS -> {
                SettingsData.commands(this)
            }

            PAGE_USAGE -> {
                ensureExtrasLoaded("usage")
                SettingsData.usage(usageRange(), extrasCache["usage"])
            }

            PAGE_PLUGINS -> {
                ensureExtrasLoaded("plugins")
                SettingsData.plugins(extrasCache["plugins"])
            }

            PAGE_GITHUB -> {
                SettingsData.github(this)
            }

            PAGE_INTEGRATIONS -> {
                SettingsData.integrations(this)
            }

            PAGE_CLOUD -> {
                SettingsData.cloud(this)
            }

            PAGE_MCP -> {
                ensureExtrasLoaded("mcp")
                SettingsData.mcp(extrasCache["mcp"])
            }

            PAGE_AUTOMATIONS -> {
                SettingsData.automations(this)
            }

            PAGE_HOOKS -> {
                SettingsData.hooks(this, ZController.get(this).workspacePath())
            }

            PAGE_SYSTEM_PROMPT -> {
                SettingsData.systemPrompt()
            }

            PAGE_BACKUP -> {
                SettingsData.backup()
            }

            PAGE_PET -> {
                SettingsData.pet(store)
            }

            PAGE_CODA_BOT_APPEARANCE -> {
                SettingsData.codaBotAppearance(this)
            }

            // 人设与系统提示词已并成一页（#1106）：旧 key 仍落到同一页，
            // 老的快捷入口/恢复的页面栈不会因为合并变成空白页。
            PAGE_CODA_BOT_PERSONA, PAGE_CODA_BOT_PROMPT -> {
                SettingsData.codaBotPersona(this)
            }

            PAGE_CODA_BOT_MEMORY -> {
                SettingsData.codaBotMemory(this)
            }

            PAGE_CODA_BOT_MODELS -> {
                SettingsData.codaBotModels(this)
            }

            PAGE_CODA_BOT_CHAT -> {
                SettingsData.codaBotChat(this)
            }

            PAGE_WEB_UI -> {
                SettingsData.webUi(store, this)
            }

            PAGE_PET_APPEARANCE -> {
                SettingsData.petAppearance(store)
            }

            PAGE_PET_PLACES -> {
                SettingsData.petPlaces(store)
            }

            PAGE_PET_BEHAVIOR -> {
                SettingsData.petBehavior(store)
            }

            PAGE_COMPUTER -> {
                SettingsData.phoneControl(this)
            }

            PAGE_BROWSER -> {
                SettingsData.browser(this)
            }

            PAGE_SYSTEM -> {
                SettingsData.system(this)
            }

            else -> {
                // 日志页每次打开都重新统计，不读启动时的缓存快照。
                // 静态页表现已为空（OCR low #829）：直接按 key 分派，不再查表。
                if (pageKey == "logs") SettingsData.logsPage(this) else SettingsData.system(this)
            }
        }
    }

    /**
     * 确保当前页需要的磁盘快照已就位（#615）。
     *
     * 未就位时后台读一次再重绘；同一键同时只跑一次预热，
     * 否则 renderPage → 加载态 → onDone → renderPage 会自激成循环。
     */
    private fun ensureSnapshot() {
        val key = SettingsData.snapshotKeyFor(pageKey) ?: return
        // 解析本身可能抛（ZController 未就绪）：不能让它把整个渲染炸掉，
        // 也不能拿 null 去 hasSnapshot——hooks 对 null 判 false，会无退避循环。
        val wp =
            if (key == SnapshotKeys.HOOKS) {
                runCatching { ZController.get(this).workspacePath() }.getOrNull() ?: return
            } else {
                null
            }
        if (SettingsData.hasSnapshot(this, key, wp)) return
        if (!snapshotLoading.add(key)) return
        SettingsData.prewarm(this, key, wp) {
            // 拒绝时 onDone 在主线程同步执行；仍要 post，避免在 renderPage 内重入。
            ContextCompat.getMainExecutor(this).execute {
                snapshotLoading.remove(key)
                if (isFinishing || isDestroyed) return@execute
                renderPage()
            }
        }
    }

    private fun renderPage() {
        // 需要读磁盘的页面：快照没就位就先画加载态并后台预热，
        // 不在这里同步读 JSON/SQLite/资产目录（#615）。
        ensureSnapshot()
        val page = currentPage()
        pageFrame.value = PageFrame(nextPageGeneration, page)
    }

    // ------------------------------------------------------------ 设置行回调

    override fun onRadioSelect(key: String) {
        if (key.startsWith("coda_bot_skin=")) {
            com.coda.mobileui.personal.CodaBotStore
                .setAvatar(this, key.removePrefix("coda_bot_skin="))
            renderPage()
            return
        }
        if (key.startsWith("coda_bot_bubble=")) {
            val profile =
                com.coda.mobileui.personal.CodaBotStore
                    .profile(this)
            profile.bubbleStyle = key.removePrefix("coda_bot_bubble=").toIntOrNull() ?: 0
            com.coda.mobileui.personal.CodaBotStore
                .saveProfile(this, profile)
            renderPage()
            return
        }
        // 宠物形象单选：key 是 pet_pick=<形象 id>，不是数字，单独处理。
        if (key.startsWith("pet_pick=")) {
            store.petSkinId = key.removePrefix("pet_pick=")
            renderPage()
            return
        }
        // 模糊强度三档（#1105 / #1136）：key 是 blur_strength=<下标>。
        if (key.startsWith("${SettingsStore.KEY_BLUR_STRENGTH}=")) {
            val index = key.substringAfter('=').toIntOrNull() ?: return
            store.blurStrengthIndex = index
            renderPage()
            return
        }
        val value = key.substringAfter('=', "").toIntOrNull() ?: return
        when {
            key.startsWith("theme=") -> {
                store.themeMode = value
                AppCompatDelegate.setDefaultNightMode(store.nightMode)
                recreate()
            }

            key.startsWith("accent=") -> {
                store.accentIndex = value
                store.autoColor = false
                recreate()
            }

            key.startsWith("font_scale=") -> {
                store.fontScaleIndex = value
                recreate()
            }
        }
    }

    override fun onToggleChange(
        key: String,
        checked: Boolean,
    ) {
        // 模糊 / 玻璃开关（#1105 / #1136）：写到 SettingsStore 的显式覆盖位，
        // 写后重绘本页（开关与其它位置的生效状态都跟着变）。
        when (key) {
            SettingsStore.KEY_BLUR_SHEET_SCRIM -> {
                store.blurSheetScrim = checked
                renderPage()
                return
            }

            SettingsStore.KEY_BLUR_TOP_BAR -> {
                store.blurTopBar = checked
                renderPage()
                return
            }

            SettingsStore.KEY_BLUR_BOTTOM_BAR -> {
                store.blurBottomBar = checked
                renderPage()
                return
            }

            SettingsStore.KEY_GLASS_TOP_BAR -> {
                store.glassTopBar = checked
                renderPage()
                return
            }

            SettingsStore.KEY_GLASS_BOTTOM_BAR -> {
                store.glassBottomBar = checked
                renderPage()
                return
            }
        }
        // 实验性 Web UI 总开关：开启时若资产已就位则顺手拉起服务，关闭时停掉。
        if (key == "webui_enabled") {
            if (checked && !store.webUiNoticeDismissed) {
                // 第一次开启：数据来源与安全边界改成在这里讲一次（#1106），
                // 不再常驻设置页占掉大半屏。取消时开关要回到真实状态。
                showWebUiNotice()
                return
            }
            if (checked) enableWebUi() else disableWebUi()
            return
        }
        // key → 字段写入器：单一事实来源。加开关只改这张表，不会出现
        // if 条件与 when 分支失配（编译通过、存了个没变的 profile、开关静默失效）。
        val writeCodaBotToggle: ((com.coda.mobileui.personal.CodaBotProfile, Boolean) -> Unit)? =
            when (key) {
                "coda_bot_reply_paused" -> { p, v -> p.privateReplyPaused = v }
                "coda_bot_pet_animation" -> { p, v -> p.petAnimation = v }
                "kernel_debug_log" -> { p, v -> p.kernelDebugLog = v }
                else -> null
            }
        if (writeCodaBotToggle != null) {
            val profile =
                com.coda.mobileui.personal.CodaBotStore
                    .profile(this)
            writeCodaBotToggle(profile, checked)
            com.coda.mobileui.personal.CodaBotStore
                .saveProfile(this, profile)
            renderPage()
            return
        }
        if (key == "coda_bot_forward_events") {
            com.coda.mobileui.personal.CodaBotStore
                .setForwardsCodingEvents(this, checked)
            renderPage()
            return
        }
        if (key.startsWith("pet")) {
            when (key) {
                "pet_enabled" -> store.petEnabled = checked
                "pet_reduce_motion" -> store.petReduceMotion = checked
                "pet_in_composer" -> store.petInComposer = checked
                "pet_in_settings" -> store.petInSettings = checked
                "pet_in_other_settings" -> store.petInOtherSettings = checked
                else -> return
            }
            // 这些都只影响显示，改完就地重画这一页即可（宠物站台会按新设置决定是否出现）
            renderPage()
            return
        }
        if (key.startsWith("plugins_toggle:")) {
            val id = key.removePrefix("plugins_toggle:")
            ZController.get(this).setPluginEnabled(id, checked) { ok, msg ->
                runOnUiThread {
                    snack(
                        if (ok) {
                            if (checked) "已启用插件" else "已停用插件"
                        } else {
                            "插件设置失败: $msg"
                        },
                    )
                    extrasCache.remove("plugins")
                    renderPage()
                }
            }
            return
        }
        if (key == "phone_control_enable") {
            // 第一次开启先讲一次安全边界（#1115）：原来这段常驻在设置页，
            // 占掉半屏；关掉开关时不需要它，开关本身就是提示。
            if (checked && !store.phoneControlNoticeDismissed) {
                showPhoneControlNotice()
                return
            }
            applyPhoneControl(checked)
            return
        }
        if (key == "browser_enabled") {
            BrowserControl.setEnabled(this, checked)
            renderPage()
            return
        }
        if (key == "chat_auto_scroll") {
            store.chatAutoScroll = checked
            renderPage()
            return
        }
        if (key == "input_md_preview") {
            store.inputMarkdownPreview = checked
            renderPage()
            return
        }
        val needRecreate =
            when (key) {
                KEY_AUTO_COLOR -> {
                    store.autoColor = checked
                    true
                }

                KEY_CODE_LINE_NUMBERS -> {
                    store.showLineNumbers = checked
                    false
                }

                KEY_CODE_WRAP -> {
                    store.wrapLongLines = checked
                    false
                }

                else -> {
                    false
                }
            }
        if (needRecreate) recreate() else renderPage()
    }

    override fun onValueClick(key: String) {
        when {
            key.startsWith("coda_bot_") -> {
                handleCodaBotKey(key)
            }

            key == "backup_export" -> {
                // 先勾选分类再选文件（#732）：默认全选，与旧版全量行为一致。
                pickBackupCategories()
            }

            key == "backup_import" -> {
                confirmImportBackup()
            }

            key == "chat_import" -> {
                // 通用入口（#1107）：选完文件后由注册表判断是哪个来源，
                // 不再要求用户先知道自己的导出属于哪个平台。
                chatImportLauncher.launch(arrayOf("application/zip", "application/octet-stream", "*/*"))
            }

            key == "chat_import_sources" -> {
                showChatImportSources()
            }

            key.startsWith("sysprompt_edit:") -> {
                openSystemPromptEditor(key.removePrefix("sysprompt_edit:"))
            }

            key == "check_update" -> {
                checkUpdate()
            }

            key == "webui_download" -> {
                downloadWebUiAssets()
            }

            key == "webui_start" -> {
                startWebUi()
            }

            key == "webui_stop" -> {
                WebUiHost.stop()
                snack("Web UI 已停止")
                renderPage()
            }

            key == "pet_skin" -> {
                // 皮肤列表要读皮肤目录（#922）：用 PetSkins 的协程包装在 IO 线程读，
                // 回到主线程再弹选择框。这一页本身已经靠 pets 快照渲染，这里只是
                // 用户主动点开选择器，读一次目录无妨——但不能读在主线程上。
                val ctx = applicationContext

                // 失败分支与空结果分支共用：先确认 Activity 未在销毁再 snack（OCR #922 low）。
                fun fail(msg: String) {
                    if (!isFinishing && !isDestroyed) snack(msg)
                }
                asrScope.launch {
                    // allAsync 可能抛异常：load() 只在「单个资产」外面包了 try/catch，
                    // 而 signatureOf 会 readBytes 刚才 listFiles 出来的自定义清单——
                    // 这中间文件被删掉就会抛 IOException。asrScope 是 SupervisorJob 且
                    // 没有 CoroutineExceptionHandler，未捕获的异常会走到默认处理器直接崩掉进程。
                    val skins =
                        runCatching { PetSkins.allAsync(ctx) }
                            .getOrElse { e ->
                                // CancellationException 不是失败：用户离页时 asrScope.cancel() 会
                                // 让 withContext 在恢复点抛它，吞掉就等于假装成功继续往下跑，
                                // 随后在已销毁的 Activity 上弹 snack/sheet。原样抛出保持协作式取消。
                                // Error（OOM 等）同样不吞：与 PetSkins.submitPrime 的异常策略一致。
                                if (e is CancellationException || e is Error) throw e
                                AppLog.w("Settings", "读取皮肤列表失败：${e.message ?: e.javaClass.simpleName}")
                                fail("皮肤资源读取失败，请重试")
                                return@launch
                            }
                    // 读盘期间用户可能已经离开本页：此时不要再弹选择框。
                    if (isFinishing || isDestroyed) return@launch
                    // 一份都没读到（资产损坏或瞬时 IO 失败）时不能弹空选择框：sheetPickList 的
                    // 回调按下标取 skins[which]，空列表会直接越界崩溃。
                    if (skins.isEmpty()) {
                        // 空结果也可能是瞬时 IO 失败，别断言「请重装应用」（OCR #922 low）；
                        // 此时「重新读取」行通常不在页面上，措辞只提示稍后重试。
                        fail("皮肤资源读取失败，请稍后重试")
                        return@launch
                    }
                    sheetPickList(
                        "宠物形象",
                        skins.map { it.title },
                        // 当前 id 不在列表里（例如自定义皮肤已删）时不标记任何项为已选，
                        // 而不把第一项当作选中项（OCR #922 low）。
                        skins.indexOfFirst { it.id == store.petSkinId },
                    ) { which ->
                        store.petSkinId = skins[which].id
                        // 用刚读到的列表直接更新 PETS 快照（OCR #922 low）：走 invalidateSnapshots
                        // 会让 ensureSnapshot 再触发一次 prewarm，刚读的 7 份内置资产重读一遍。
                        SettingsData.publishPets(skins)
                        renderPage()
                    }
                }
            }

            key == "chat_default_send_mode" -> {
                sheetPickList("默认发送模式", listOf("Yolo", "Build", "Chat"), store.defaultSendMode) { which ->
                    store.defaultSendMode = which
                    renderPage()
                }
            }

            key == "browser_clear_data" -> {
                BrowserControl.clearData(this)
                snack("已清除浏览器数据")
                renderPage()
            }

            // 日志：查看/导出与清空。
            // 放在设置里而不是工作区标签：它属于诊断与排障，不是工作区的一种"页"。
            key == "logs_view" -> {
                showLogsSheet()
            }

            key == "logs_clear" -> {
                AppLog.clear()
                snack("日志已清空")
                renderPage()
            }

            key == KEY_ACCENT -> {
                pickAccent()
            }

            key == KEY_PALETTE_STYLE -> {
                pickPaletteStyle()
            }

            key == KEY_FONT_SCALE -> {
                pickFontScale()
            }

            key == KEY_CODE_FONT_SIZE -> {
                pickCodeFontSize()
            }

            key == KEY_CODE_THEME_LIGHT -> {
                pickCodeTheme(getString(R.string.appearance_code_theme_light), isLight = true)
            }

            key == KEY_CODE_THEME_DARK -> {
                pickCodeTheme(getString(R.string.appearance_code_theme_dark), isLight = false)
            }

            key == "providers_add" -> {
                showAddProviderKind()
            }

            key == "providers_add_asr" -> {
                editProvider(null, kind = ProviderStore.ProviderKind.ASR)
            }

            key == "providers_oauth_pick" -> {
                pickOAuthProvider()
            }

            key == "providers_oauth_accounts" -> {
                OAuthAccountsSheet(this).show()
            }

            key.startsWith("providers_caps:") -> {
                editProviderCapabilities(key.removePrefix("providers_caps:"))
            }

            key.startsWith("providers_oauth_open:") -> {
                // 点已添加的供应商 = 进它的管理页，而不是再走一遍授权向导。
                // 之前的写法直接开 OAuthSheet（授权流程），用户点自己已有的供应商
                // 却看到「添加账号」的界面，与「点进去看/管这条配置」的预期不符。
                // 加号（headerAction）才是「再加一个账号」的入口。
                val id = key.removePrefix("providers_oauth_open:")
                if (OAuthProviders.byId(id) != null) {
                    OAuthAccountsSheet(this, onlyProviderId = id).show()
                } else {
                    // 注册表里没有的（理论上不该出现）退回手填编辑页，至少能改能删。
                    val p = ProviderStore.load(this).firstOrNull { it.id == id }
                    if (p != null) editProvider(p) else renderPage()
                }
            }

            key.startsWith("providers_edit:") -> {
                val id = key.removePrefix("providers_edit:")
                val p = ProviderStore.load(this).firstOrNull { it.id == id }
                if (p != null) editProvider(p) else renderPage()
            }

            key.startsWith("providers_test:") -> {
                val id = key.removePrefix("providers_test:")
                val p = ProviderStore.load(this).firstOrNull { it.id == id }
                if (p != null) showAsrTestMenu(p) else renderPage()
            }

            key.startsWith("assets_new:") -> {
                val kind = parseAssetKind(key.removePrefix("assets_new:"))
                if (kind != null) editAsset(kind, null)
            }

            key.startsWith("assets_edit:") -> {
                val rest = key.removePrefix("assets_edit:")
                val kind = parseAssetKind(rest.substringBefore(':'))
                val path = rest.substringAfter(':', "")
                val item = if (path.isNotEmpty()) AgentAssets.readItem(path) else null
                if (kind != null && item != null) editAsset(kind, item) else renderPage()
            }

            key == "usage_range" -> {
                pickUsageRange()
            }

            key.startsWith("automation_edit:") -> {
                automationDialog(key.removePrefix("automation_edit:"))
            }

            key == "hooks_new" -> {
                addHookDialog()
            }

            key.startsWith("hooks_edit:") -> {
                hookDialog(key.removePrefix("hooks_edit:"))
            }

            key == "system_restart" -> {
                ZController.get(this).restartCore { ok, msg ->
                    runOnUiThread {
                        snack(if (ok) "核心已重启" else "重启失败: $msg")
                        renderPage()
                    }
                }
            }

            key == "system_clear_tmp" -> {
                clearTmp()
            }

            key == "system_copy_logs" -> {
                copyLogsPath()
            }

            // 关于页把许可拆成「Coda 许可 / 内置内核许可」两条可点的行（#1106），
            // 两行打开的是同一张卡片：正文本来就同时讲 AGPL 与 Apache。
            key == "system_license" || key == "system_license_kernel" -> {
                showLicense()
            }

            key == "system_github" -> {
                openUrl("https://github.com/happy-everyday-everyweek/coda")
            }

            key == "phone_control_accessibility" -> {
                PhoneControl.openAccessibilitySettings(this)
            }

            key == "phone_control_sync" -> {
                PhoneControl.syncMcpConfig(this, true)
                snack("已重新写入内核 MCP 配置")
                renderPage()
            }

            key == "plugins_market" -> {
                openSettingsPage(PAGE_PLUGIN_MARKET)
            }

            key == "plugins_market_sources" -> {
                openMarketplaceManager()
            }

            key == "market_refresh" -> {
                refreshMarketplaces()
            }

            key.startsWith("market_install:") -> {
                val rest = key.removePrefix("market_install:")
                // 与 SettingsData 的编码对应：解码后再用，含 | 的插件名不再错位。
                val name = runCatching { java.net.URLDecoder.decode(rest.substringBefore('|'), "UTF-8") }.getOrDefault("")
                val market = runCatching { java.net.URLDecoder.decode(rest.substringAfter('|', ""), "UTF-8") }.getOrDefault("")
                if (name.isNotEmpty()) installFromMarket(name, market) else renderPage()
            }

            key.startsWith("plugins_add_builtin:") -> {
                addBuiltinMarketplace(key.removePrefix("plugins_add_builtin:"))
            }

            key.startsWith("plugins_detail:") -> {
                openPluginDetail(key.removePrefix("plugins_detail:"))
            }

            key.startsWith("plugins_restore:") -> {
                restoreBuiltinPlugin(key.removePrefix("plugins_restore:"))
            }

            key == "github_login" -> {
                startGitHubLogin()
            }

            key == "github_repos" -> {
                openGitHubRepos()
            }

            key == "github_logout" -> {
                confirmGitHubLogout()
            }

            key == "integrations_cloud" -> {
                openSettingsPage(PAGE_CLOUD)
            }

            key == "cloud_github" -> {
                if (com.coda.mobileui.core.GitHub
                        .loginName(this) != null
                ) {
                    openSettingsPage(PAGE_GITHUB)
                } else {
                    startGitHubLogin()
                }
            }

            key == "cloud_add" -> {
                showCloudProviderPicker()
            }

            key.startsWith("settings_reload:") -> {
                // 加载态里的「重新读取」：作废快照后重画，ensureSnapshot 会再预热一次（#615）。
                val target = key.removePrefix("settings_reload:")
                SettingsData.invalidateSnapshots(target)
                renderPage()
            }

            key.startsWith("extras_refresh:") -> {
                val kind = key.removePrefix("extras_refresh:")
                extrasCache.remove(kind)
                extrasError.remove(kind)
                renderPage()
                // 重试要真的重新拉一次，只重绘会立刻又回到失败页。
                ensureExtrasLoaded(kind)
            }

            else -> {
                snack(getString(R.string.setting_not_wired), short = true)
            }
        }
    }

    /**
     * 半屏单选列表：点击项后自动关闭。
     *
     * 给了 [afterPick] 就把「选中之后去哪」交给它——多步流程（选事件 → 填命令、
     * 选平台 → 授权）用它在同一张卡片里换页，不再关掉列表另开一张（#1097）。
     */
    private fun sheetPickList(
        heading: String,
        options: List<String>,
        current: Int,
        afterPick: ((ComposeCodaSheet, Int) -> Unit)? = null,
        onPick: (Int) -> Unit = {},
    ) {
        val sheet = ComposeCodaSheet(this)
        sheet.bindPickListPage(heading, options, current, afterPick, onPick)
        sheet.show()
    }

    /** [sheetPickList] 那一页的描述，单独拎出来给「换页回来」复用（#1097）。 */
    private fun ComposeCodaSheet.bindPickListPage(
        heading: String,
        options: List<String>,
        current: Int,
        afterPick: ((ComposeCodaSheet, Int) -> Unit)?,
        onPick: (Int) -> Unit = {},
    ) {
        val sheet = this
        title(heading)
        content {
            options.forEachIndexed { index, label ->
                SettingsSheetPickRow(
                    label = label,
                    selected = index == current,
                    onClick = {
                        onPick(index)
                        val next = afterPick
                        if (next != null) next(sheet, index) else sheet.dismiss()
                    },
                )
            }
        }
    }

    /** 半屏确认卡片：紧凑模式 + 取消/确认双按钮。 */
    private fun sheetConfirm(
        title: String,
        message: String,
        confirmText: String,
        // 从另一张半屏卡片进来时传它：就地换页，不关卡片再开一张，
        // 这样走的是标准换页动画，而不是「先沉下去再升起来」。
        into: ComposeCodaSheet? = null,
        onConfirm: () -> Unit,
    ) {
        if (into != null) {
            into.navigate {
                this.title(title)
                subtitle(message)
                secondaryAction("取消") { it.dismiss() }
                primaryAction(confirmText) { sheet ->
                    sheet.dismiss()
                    onConfirm()
                }
            }
            return
        }
        ComposeCodaSheet(this)
            .compact()
            .title(title)
            .subtitle(message)
            .secondaryAction("取消") { it.dismiss() }
            .primaryAction(confirmText) { sheet ->
                sheet.dismiss()
                onConfirm()
            }.show()
    }

    // ------------------------------------------------------------ 插件管理

    /** 插件详情：读取 plugins/list 全量数据，找到目标插件后弹出半屏卡片。 */
    private fun openPluginDetail(pluginId: String) {
        ZController.get(this).fetchPlugins { ok, data ->
            runOnUiThread {
                if (!ok || data == null) {
                    snack("读取插件详情失败")
                } else {
                    val detail = CodaExtras.findPluginDetail(data, pluginId)
                    if (detail == null) snack("未找到插件：$pluginId") else showPluginDetailSheet(detail)
                }
            }
        }
    }

    /** 插件详情卡：信息、组件清单、配置编辑与操作按钮。 */
    private fun showPluginDetailSheet(d: CodaExtras.PluginDetail) {
        val states = d.options.map(::PluginOptionState)
        val sheet =
            ComposeCodaSheet(this)
                .title(d.name)
                .subtitle(
                    buildString {
                        append(if (d.enabled) "启用中" else "已停用")
                        d.version?.let { append(" · v$it") }
                        if (d.marketplace.isNotEmpty()) append(" · ${d.marketplace}")
                    },
                )
        sheet.content {
            d.description?.let { desc -> SettingsSheetBody(desc) }
            val meta = mutableListOf<String>()
            d.author?.let { meta += "作者：$it" }
            if (d.source.isNotEmpty()) meta += "来源：${d.source}"
            d.homepage?.let { meta += it }
            if (meta.isNotEmpty()) SettingsSheetBody(meta.joinToString("\n"))
            if (d.components.isNotEmpty()) {
                SettingsSheetSection("包含组件")
                d.components.forEach { g ->
                    SettingsSheetBody(
                        "${CodaExtras.componentKindLabel(g.kind)}（${g.names.size}）：${g.names.joinToString("、")}",
                    )
                }
            } else {
                val counts = mutableListOf<String>()
                if (d.skillRootCount > 0) counts += "${d.skillRootCount} 技能"
                if (d.commandRootCount > 0) counts += "${d.commandRootCount} 命令"
                if (d.mcpServerNames.isNotEmpty()) counts += "${d.mcpServerNames.size} MCP"
                if (counts.isNotEmpty()) {
                    SettingsSheetSection("包含组件")
                    SettingsSheetBody(counts.joinToString(" · "))
                }
            }
            if (d.hookSummaries.isNotEmpty()) {
                SettingsSheetSection("钩子")
                d.hookSummaries.take(8).forEach { h -> SettingsSheetBody(h) }
            }
            SettingsSheetSection("配置")
            if (d.options.isEmpty()) {
                SettingsSheetBody("此插件没有可配置项")
            } else {
                states.forEach { PluginOptionRow(it) }
            }
            SettingsSheetSection("操作")
            if (d.options.isNotEmpty()) {
                SettingsSheetButton("重置配置为默认值") {
                    sheetConfirm("重置配置", "将「${d.name}」的配置恢复为默认值？", "重置") {
                        ZController.get(this@SettingsDetailActivity).resetPluginConfig(d.id) { ok, msg ->
                            runOnUiThread {
                                snack(if (ok) "已重置配置" else "重置失败: $msg")
                                if (ok) extrasCache.remove("plugins")
                            }
                        }
                    }
                }
            }
            SettingsSheetButton(if (d.enabled) "停用此插件" else "启用此插件") {
                ZController.get(this@SettingsDetailActivity).setPluginEnabled(d.id, !d.enabled) { ok, msg ->
                    runOnUiThread {
                        val text =
                            if (ok) {
                                if (d.enabled) "已停用插件" else "已启用插件"
                            } else {
                                "插件设置失败: $msg"
                            }
                        snack(text)
                        extrasCache.remove("plugins")
                        if (ok) renderPage()
                    }
                }
            }
            SettingsSheetButton("卸载此插件", danger = true) {
                sheetConfirm("卸载插件", "确定卸载「${d.name}」？其配置将一并移除。", "卸载") {
                    ZController.get(this@SettingsDetailActivity).uninstallPlugin(d.id) { ok, msg ->
                        runOnUiThread {
                            snack(if (ok) "已卸载 ${d.name}" else "卸载失败: $msg")
                            extrasCache.remove("plugins")
                            if (ok) renderPage()
                        }
                    }
                }
            }
        }
        if (d.options.isNotEmpty()) {
            sheet.primaryAction("保存配置") { s ->
                val options = org.json.JSONObject()
                val clear = mutableListOf<String>()
                for (state in states) {
                    if (!state.writeTo(options, clear)) return@primaryAction
                }
                ZController.get(this).configurePlugin(d.id, options, clear) { ok, msg ->
                    runOnUiThread {
                        if (ok) {
                            s.dismiss()
                            snack("配置已保存")
                            extrasCache.remove("plugins")
                            renderPage()
                        } else {
                            snack("保存失败: $msg")
                        }
                    }
                }
            }
        }
        sheet.show()
    }

    // KeyboardType.Decimal 只请求小数点；旧版 number 输入框还允许键入正负号。
    @OptIn(ExperimentalComposeUiApi::class)
    private val signedDecimalIme =
        PlatformTextInputInterceptor { request, session ->
            session.startInputMethod { info ->
                request.createInputConnection(info).also {
                    info.inputType = info.inputType or InputType.TYPE_NUMBER_FLAG_SIGNED
                }
            }
        }

    /** 插件配置项控件：布尔开关 / 数字 / 文本输入（敏感项用密码框）。 */
    @OptIn(ExperimentalComposeUiApi::class)
    @Composable
    @Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
    private fun PluginOptionRow(state: PluginOptionState) {
        val opt = state.option
        Column(modifier = Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 2.dp)) {
            Text(
                text = opt.title ?: opt.key,
                color = MaterialTheme.colorScheme.onSurface,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
            )
            opt.description?.let {
                SettingsSheetText(text = it, fontSize = 12.sp)
            }
            if (opt.type == "boolean") {
                SettingsSheetCheckbox(
                    label = "",
                    checked = state.checked,
                    onCheckedChange = { state.checked = it },
                )
            } else if (opt.type == "number") {
                InterceptPlatformTextInput(signedDecimalIme) {
                    SettingsSheetField(
                        value = state.text,
                        onValueChange = state::edit,
                        placeholder = opt.key,
                        keyboardType = KeyboardType.Decimal,
                        password = opt.sensitive,
                    )
                }
                if (state.numberError) SettingsSheetError(text = "数字无效，请重新输入")
            } else {
                SettingsSheetField(
                    value = state.text,
                    onValueChange = state::edit,
                    placeholder = opt.key,
                    password = opt.sensitive,
                )
            }
        }
    }

    // ------------------------------------------------------------ 日志卡片

    //
    // 日志卡片：看当前日志、按级别过滤、导出。
    //
    // 直接用可滚动的内容列展示：日志的价值在于"一眼看到最近发生了什么"，
    // 再套一层列表或代码块反而让长行难读、也难选中复制。
    //
    private fun showLogsSheet() {
        // 只用一条路径：每次打开或切换级别都重新拼正文，不在闭包里维护可变状态，
        // 这样连续点"切换级别"不会出现上一轮的字漏进来。
        showLogsSheetAt(AppLog.Level.INFO)
    }

    /** 在卡片里展示指定级别以上的日志；切换级别时由它自己重进一次。 */
    private fun showLogsSheetAt(minLevel: AppLog.Level) {
        val snapshot = mutableStateOf<LogSnapshot?>(null)
        val sheet =
            ComposeCodaSheet(this)
                .title("日志")
                .subtitle("正在读取…")
                .content { LogsBody(minLevel, snapshot.value) }
                .secondaryAction("切换级别") { self ->
                    switchLogLevelInPlace(self, nextLogLevel(minLevel))
                }.primaryAction("导出") { self -> exportLogs(self) }
        sheet.show()
        // 读取放后台：日志大时全量 readLines 会卡住主线程（#611）。
        // 请求代际（OCR #820）：快速切换级别时慢的旧请求可能最后回来，
        // 把新级别的内容盖掉。每张卡片一个代际计数，迟到快照直接丢弃。
        val gen = nextLogsGeneration(sheet)
        loadLogsThen { loaded ->
            if (gen != logsGeneration[sheet]) return@loadLogsThen
            sheet.subtitle(logSubtitle(minLevel, loaded))
            snapshot.value = loaded
        }
    }

    /** 日志卡片的请求代际：按卡片身份计数，切一次级别递增一次（WeakHashMap 随卡片关闭回收）。 */
    private val logsGeneration = java.util.WeakHashMap<ComposeCodaSheet, Int>()

    private fun nextLogsGeneration(sheet: ComposeCodaSheet): Int {
        val next = (logsGeneration[sheet] ?: 0) + 1
        logsGeneration[sheet] = next
        return next
    }

    /** 已打开卡片里的级别切换：只重画内容与副标题。 */
    private fun switchLogLevelInPlace(
        sheet: ComposeCodaSheet,
        next: AppLog.Level,
    ) {
        val snapshot = mutableStateOf<LogSnapshot?>(null)
        sheet.navigate {
            title("日志")
            subtitle("正在读取…")
            content { LogsBody(next, snapshot.value) }
            secondaryAction("切换级别") { again -> switchLogLevelInPlace(again, nextLogLevel(next)) }
            primaryAction("导出") { s -> exportLogs(s) }
        }
        val gen = nextLogsGeneration(sheet)
        loadLogsThen { loaded ->
            if (gen != logsGeneration[sheet]) return@loadLogsThen
            sheet.subtitle(logSubtitle(next, loaded))
            snapshot.value = loaded
        }
    }

    /** 日志卡正文：统计行 + 等宽可选中日志文本。 */
    @Composable
    @Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
    private fun LogsBody(
        minLevel: AppLog.Level,
        snapshot: LogSnapshot?,
    ) {
        if (snapshot == null) {
            SettingsSheetBody("正在读取日志…")
            return
        }
        SettingsSheetBody(logSubtitle(minLevel, snapshot))
        SelectionContainer {
            Text(
                text = logTextFor(minLevel, snapshot),
                color = MaterialTheme.colorScheme.onSurface,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
            )
        }
    }

    private fun nextLogLevel(level: AppLog.Level): AppLog.Level =
        when (level) {
            AppLog.Level.INFO -> AppLog.Level.DEBUG
            AppLog.Level.DEBUG -> AppLog.Level.VERBOSE
            AppLog.Level.VERBOSE -> AppLog.Level.ERROR
            AppLog.Level.ERROR -> AppLog.Level.WARN
            AppLog.Level.WARN -> AppLog.Level.INFO
        }

    private fun logLevelLabel(level: AppLog.Level): String =
        when (level) {
            AppLog.Level.VERBOSE -> "全部"
            AppLog.Level.DEBUG -> "调试+"
            AppLog.Level.INFO -> "信息+"
            AppLog.Level.WARN -> "警告+"
            AppLog.Level.ERROR -> "错误"
        }

    /**
     * 一次日志读取的结果（#611）。
     *
     * 副标题与正文共用同一份快照：之前两者各调一次 logLines()，
     * 同一个文件在主线程被 readLines() 全量读两遍。
     */
    private class LogSnapshot(
        val lines: List<String>,
        val dirAvailable: Boolean,
    )

    /**
     * 读日志尾部。只在后台线程调用。
     *
     * 用 bufferedReader 逐行滚动保留最后 [LOG_TAIL_LINES] 行，
     * 不再把整个文件读进内存后才 takeLast。
     */
    private fun readLogSnapshot(): LogSnapshot {
        val dirOk = AppLog.dir() != null
        val file = AppLog.currentFile() ?: return LogSnapshot(emptyList(), dirOk)
        if (!file.isFile) return LogSnapshot(emptyList(), dirOk)
        val tail = ArrayDeque<String>()
        runCatching {
            file.bufferedReader().use { reader ->
                reader.forEachLine { line ->
                    tail.addLast(line)
                    if (tail.size > LOG_TAIL_LINES) tail.removeFirst()
                }
            }
        }
        return LogSnapshot(tail.toList(), dirOk)
    }

    /** 后台读一次，回主线程渲染；页面已销毁就丢弃结果。 */
    private fun loadLogsThen(render: (LogSnapshot) -> Unit) {
        Bg.run {
            val snapshot = readLogSnapshot()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                render(snapshot)
            }
        }
    }

    private fun logSubtitle(
        minLevel: AppLog.Level,
        snapshot: LogSnapshot,
    ): String {
        if (!snapshot.dirAvailable) return "日志目录不可用"
        val all = snapshot.lines
        return "共 ${all.size} 行 · 显示 ${all.count { keepLogLine(it, minLevel) }} · ${logLevelLabel(minLevel)}"
    }

    /** 按级别拼出日志正文。 */
    private fun logTextFor(
        minLevel: AppLog.Level,
        snapshot: LogSnapshot,
    ): String {
        val shown = snapshot.lines.filter { keepLogLine(it, minLevel) }
        return if (shown.isEmpty()) {
            if (!snapshot.dirAvailable) "日志目录不可用" else "当前级别下没有日志"
        } else {
            shown.joinToString("\n")
        }
    }

    /** 导出日志到应用私有目录，并提示文件名。 */
    private fun exportLogs(sheet: ComposeCodaSheet) {
        val stamp =
            java.text
                .SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US)
                .format(java.util.Date())
        val target = java.io.File(filesDir, "coda-logs-$stamp.txt")
        if (AppLog.exportTo(target)) {
            snack("已导出：${target.name}")
        } else {
            snack("导出失败")
        }
        sheet.dismiss()
    }

    // ------------------------------------------------------------ 系统提示词与数据备份

    /** 打开某一份系统提示词模板；保存后需要重启内核才会被读取。 */
    private fun openSystemPromptEditor(name: String) {
        val item = SystemPrompts.itemOf(name)
        if (item == null) {
            snack("未知的模板文件：$name")
            return
        }
        pendingPromptRestart = true
        promptEditorLauncher.launch(
            Intent(this, PromptEditorActivity::class.java)
                .putExtra(PromptEditorActivity.EXTRA_PATH, SystemPrompts.fileOf(this, name).absolutePath)
                .putExtra(PromptEditorActivity.EXTRA_TITLE, item.title),
        )
    }

    private fun restartCoreForPrompts() {
        snack("重启内核")
        ZController.get(this).restartCore { ok, msg ->
            runOnUiThread {
                Toast
                    .makeText(
                        this,
                        if (ok) "内核已重启" else "重启失败：$msg",
                        Toast.LENGTH_LONG,
                    ).show()
            }
        }
    }

    /**
     * 把一次 [DataBackup.Progress] 映射到进度卡片（#1107）。
     *
     * 导出、导入、建回滚点、回滚四处都要做同一件事：有总量走确定态并带上
     * 「第几条/共几条」，没总量退回不确定态。原先这段 if/else 抄了四遍，
     * 将来给 Progress 加字段时四处都得改，漏一处就有一处不显示。
     */
    private fun reportProgress(
        sheet: BackupProgressSheet,
        p: DataBackup.Progress,
        verb: String,
    ) {
        if (p.hasTotal) {
            // hasTotal 只要求「任一总量已知」：entriesTotal==0 而 bytesTotal>0 时
            // 仍走确定态，但那时拼「（0/0）」是误导的计数文案，只显示条目名。
            val detail =
                if (p.entriesTotal > 0) {
                    "$verb ${p.entry}（${p.entriesDone}/${p.entriesTotal}）"
                } else {
                    "$verb ${p.entry}"
                }
            sheet.progress(p.fraction, detail)
        } else {
            sheet.indeterminate("$verb ${p.entry}")
        }
    }

    private fun confirmImportBackup() {
        sheetConfirm(
            "导入数据",
            "只覆盖包内包含的分类，其余数据保持原样；完成后重启内核。",
            "选择文件",
        ) {
            backupImportLauncher.launch(arrayOf("application/zip", "application/octet-stream", "*/*"))
        }
    }

    /**
     * 选完文件后先展示「这个包会覆盖什么」再确认（#732）。
     *
     * 部分包只含设置或提示词，用户必须明确知道哪些分类会被覆盖、哪些不动。
     * 分类预览只在后台流式读取，确认导入后才在事务内暂存。
     */
    private fun confirmImportCategories(uri: Uri) {
        snack("正在读取包内容…")
        Thread {
            val preview = DataBackup.preview(applicationContext, uri)
            val present = preview?.categories.orEmpty()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (preview == null || present.isEmpty()) {
                    snack("读不出包内分类，未改动任何数据")
                    return@runOnUiThread
                }
                val included = BackupCategory.entries.filter { it in present }
                val untouched = BackupCategory.entries.filter { it !in present }
                ComposeCodaSheet(this)
                    .title("确认导入")
                    .content {
                        SettingsSheetText(
                            text =
                                if (BackupCategory.isPartial(present)) {
                                    "这是一个部分备份包，只会覆盖下面列出的分类。"
                                } else {
                                    "这是一个全量备份包，会覆盖全部分类。"
                                },
                            color = MaterialTheme.colorScheme.onSurface,
                            fontSize = 14.sp,
                            modifier = Modifier.padding(bottom = 8.dp),
                        )
                        SettingsSheetText(
                            text = "将被覆盖：" + included.joinToString("、") { it.title },
                            color = MaterialTheme.colorScheme.onSurface,
                            fontSize = 14.sp,
                            modifier = Modifier.padding(bottom = 4.dp),
                        )
                        if (untouched.isNotEmpty()) {
                            SettingsSheetBody("保持原样：" + untouched.joinToString("、") { it.title })
                        }
                    }.primaryAction("确认导入") { sheet ->
                        sheet.dismiss()
                        doImportBackup(uri, preview)
                    }.secondaryAction("取消") { it.dismiss() }
                    .show()
            }
        }.start()
    }

    /**
     * 来源能力矩阵（#734）。
     *
     * 明确列出每个源能带过来什么、缺什么。缺失是源固有有损，
     * 不是导入器缺陷——用户看到「ChatGPT 没有工具结果」才不会以为导入坏了。
     * 已实现与仅预留分开列，避免用户选了却导不了。
     */
    private fun showChatImportSources() {
        ComposeCodaSheet(this)
            .title("支持的导入来源")
            .content {
                SettingsSheetText(
                    text = "选好文件后会自动识别来源；下面每个源能带过来什么、缺什么都是固定的。",
                    modifier = Modifier.padding(bottom = 8.dp),
                )
                com.coda.mobileui.core.ChatImportRegistry.all().forEach { a ->
                    SettingsSheetText(
                        text = a.title,
                        color = MaterialTheme.colorScheme.onSurface,
                        fontSize = 14.sp,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                    SettingsSheetBody(a.capability)
                }
                SettingsSheetText(
                    text =
                        "仅预留未实现：" +
                            com.coda.mobileui.core.ChatImportRegistry
                                .reserved()
                                .joinToString("、"),
                    modifier = Modifier.padding(top = 10.dp),
                )
            }.primaryAction("知道了") { it.dismiss() }
            .show()
    }

    /**
     * 聊天记录导入前确认（#733 / #1107）：展示识别出的来源、会话数与写入目标。
     *
     * 入口对所有已注册来源通用：识别交给 [com.coda.mobileui.core.ChatImportRegistry]，
     * 不再只认 DeepSeek。来源不对就直说，不进导入流程；识别与计数都要落盘读包，放后台。
     */
    private fun confirmChatImport(uri: Uri) {
        val batch = chatImports.begin() ?: return snack("导入正在进行，请等它结束")
        snack("正在识别导出包…")
        Thread {
            // 一次物化（OCR #820）：包文件保留给导入用；不可导入、销毁或用户取消时删除。
            var prepared: File? = null
            val result =
                batch.work {
                    prepared = ChatImportRunner.materialize(applicationContext, uri)
                    if (!batch.isActive()) return@work null
                    val probe =
                        prepared?.let { ChatImportRunner.probePrepared(it) }
                            ?: ChatImportRunner.Probe(ChatImportRunner.Source.UNKNOWN, 0, 0)
                    if (!batch.isActive()) return@work null
                    probe to SettingsChatImports.Destination(ZController.get(this))
                }
            runOnUiThread {
                if (result == null || !batch.isActive()) {
                    SettingsChatImports.deleteAsync(prepared)
                    if (batch.finish()) snack("无法识别导出包")
                    return@runOnUiThread
                }
                val (probe, destination) = result
                val source = probe.source
                val count = probe.count
                val file = prepared
                // 来源不认识、是 Coda 备份（该走「导入数据」），或识别出 0 条会话：
                // 三种都走「不能导入」分支。拆成具名变量，比一行串三个条件好读。
                val notImportable =
                    source == ChatImportRunner.Source.UNKNOWN ||
                        source == ChatImportRunner.Source.CODA_BACKUP ||
                        count == 0
                if (file == null || notImportable) {
                    batch.finish()
                    SettingsChatImports.deleteAsync(file)
                    val hint =
                        when {
                            // 读不了/太大的文件单独说一句：格式判定条件列表帮不上忙。
                            file == null -> {
                                "无法读取所选文件，或文件过大。"
                            }

                            source == ChatImportRunner.Source.CODA_BACKUP -> {
                                "这是 Coda 自己的备份包，请用上面的「导入数据」。"
                            }

                            source == ChatImportRunner.Source.DEEPSEEK -> {
                                // count==0 是错误态而不是可导入包（OCR #820）：
                                // 索引读不出/没有会话，点开始只会报 MISSING_INDEX。
                                // 条目数超限在 probePrepared 里归为 UNKNOWN，不会落到这个分支。
                                "包里没有可导入的会话（索引缺失、为空或无法读取）。"
                            }

                            source == ChatImportRunner.Source.UNKNOWN -> {
                                // 全部未命中时逐个说明为什么放弃，比一句「不支持」有用（#734）。
                                // 条目数超过 DeepSeekImport.MAX_ENTRIES 的包在 probePrepared
                                // 里也会归到 UNKNOWN，而 rejectReasons() 不含这条——补一句，
                                // 否则一个本来认得的格式会被说成「不认识」。
                                "没能识别出支持的格式。各来源的判定条件：\n" +
                                    com.coda.mobileui.core.ChatImportRegistry
                                        .rejectReasons()
                                        .joinToString("\n") +
                                    "\n（也可能是条目数超过导入上限）"
                            }

                            else -> {
                                // 非 DeepSeek 来源的 0 条：会话文件为空、超过堆预算
                                // （ChatGPT 的 conversations.json 有 64MB 上限）或读不出来。
                                "包里没有可导入的会话（会话文件为空、过大、条目数超限或无法读取）。"
                            }
                        }
                    ComposeCodaSheet(this)
                        .title("无法导入")
                        .content {
                            SettingsSheetText(
                                text = hint,
                                color = MaterialTheme.colorScheme.onSurface,
                                fontSize = 14.sp,
                            )
                        }.primaryAction("知道了") { it.dismiss() }
                        .show()
                    return@runOnUiThread
                }
                var handedOff = false
                val title = probe.adapterTitle ?: "聊天记录"
                ComposeCodaSheet(this)
                    .title("导入 $title")
                    .content {
                        SettingsSheetText(
                            text =
                                if (probe.totalInIndex > count) {
                                    "检测到 $title，共 ${probe.totalInIndex} 个会话；仅导入最近更新的 $count 个。"
                                } else {
                                    "检测到 $title，将导入 $count 个会话。"
                                },
                            color = MaterialTheme.colorScheme.onSurface,
                            fontSize = 14.sp,
                            modifier = Modifier.padding(bottom = 4.dp),
                        )
                        SettingsSheetText(
                            text = "将写入工作区：${destination.workspacePath}",
                            modifier = Modifier.padding(bottom = 4.dp),
                        )
                        SettingsSheetBody(
                            // 能力矩阵随来源变化：缺什么是源固有的，不是导入器坏了。
                            buildString {
                                probe.capability?.takeIf { it.isNotBlank() }?.let { append("$it。\n") }
                                append("重复导入同一份导出会产生重复会话。")
                            },
                        )
                    }.primaryAction("开始导入") { sheet ->
                        if (handedOff || !sheet.canReceiveResults || !batch.isActive()) return@primaryAction
                        // 所有权移交导入线程后 dismiss 不得删包（OCR #820）。
                        handedOff = true
                        // 确认页 → 进度页是同一张卡片换页，不再关一张开一张（#1097）。
                        // adapterId 沿用确认页的识别结果（#1107），避免导入时重读大包再识别。
                        runChatImport(batch, file, sheet, probe.adapterId, destination)
                    }.secondaryAction("取消") { it.dismiss() }
                    .onDismiss {
                        if (!handedOff) {
                            batch.finish()
                            SettingsChatImports.deleteAsync(file)
                        }
                    }.show()
            }
        }.start()
    }

    /** 在确认卡片内换页，逐条创建；取消或销毁后不重新弹出结果卡片。 */
    private fun runChatImport(
        batch: SettingsChatImports.Batch,
        prepared: File,
        into: ComposeCodaSheet,
        adapterId: String?,
        destination: SettingsChatImports.Destination,
    ) {
        val progress = mutableStateOf("正在导入…")
        val progressPage: ComposeCodaSheet.() -> Unit = {
            title("导入聊天记录")
            content { SettingsSheetText(text = progress.value) }
            secondaryAction("取消导入") { it.dismiss() }
        }
        into.navigate(progressPage)
        // 按钮、遮罩、下拉和返回都走此处，不能等退出动画后的 onDismiss 才撤销。
        into.onCloseRequest {
            batch.cancel()
            into.dismiss(force = true)
        }
        Thread {
            var lastProgressAt = 0L
            var report: ChatImportRunner.Report? = null
            try {
                report =
                    batch.importPrepared(
                        prepared = prepared,
                        adapterId = adapterId,
                        onProgress = { done, total ->
                            // 节流：≥500ms 或最后一条才刷卡片。
                            val now = System.currentTimeMillis()
                            if (done == total || now - lastProgressAt >= 500L) {
                                lastProgressAt = now
                                runOnUiThread {
                                    if (batch.isActive() && into.canReceiveResults) {
                                        progress.value = "正在导入 $done/$total"
                                    }
                                }
                            }
                        },
                        createSession = destination::create,
                    )
            } finally {
                runOnUiThread {
                    val summary = batch.complete(report) { destination.controller.refreshSessions(null) } ?: return@runOnUiThread
                    if (!into.canReceiveResults) return@runOnUiThread
                    val resultPage: ComposeCodaSheet.() -> Unit = { bindImportResultPage(summary) }
                    into.navigate(resultPage)
                }
            }
        }.start()
    }

    private fun ComposeCodaSheet.bindImportResultPage(summary: String) {
        title("导入结果")
        content {
            SettingsSheetText(
                text = summary,
                color = MaterialTheme.colorScheme.onSurface,
                fontSize = 14.sp,
            )
        }
        primaryAction("知道了") { it.dismiss() }
    }

    @WorkerThread
    private fun stopBackupWriters(controller: ZController): String? =
        runCatching {
            check(WorkBuddyGateway.stop()) { "WorkBuddy 网关尚未退出" }
            check(ProxyHost.stop()) { "代理网关尚未退出" }
            controller.runtime.stopForBackup()
            BackupTransaction.quiesceAutomation()
        }.exceptionOrNull()?.let { it.message ?: "无法停止数据写入" }

    private fun backupBusy(progress: BackupProgressSheet) {
        progress.dismiss()
        runOnUiThread {
            if (!isFinishing && !isDestroyed) snack("正在备份、恢复或启动核心，请稍后再试")
        }
    }

    private fun launchExport(
        progress: BackupProgressSheet,
        job: (ZController) -> Unit,
    ) {
        val controller = ZController.get(this)
        Thread {
            val ran =
                BackupTransaction.tryRun {
                    val error = stopBackupWriters(controller)
                    if (error == null) {
                        job(controller)
                    } else {
                        progress.dismiss()
                        runOnUiThread {
                            controller.restartCore { _, _ -> }
                            if (!isFinishing && !isDestroyed) snack("导出已中止：$error")
                        }
                    }
                }
            if (!ran) backupBusy(progress)
        }.start()
    }

    private fun doExportBackup(uri: Uri) {
        // 重建后勾选丢失（#805）：不能拿默认全选顶替，拒绝导出让用户重选。
        if (!backupSelectionRestored || pendingBackupCategories.isEmpty()) {
            snack("导出选择已失效，请重新发起导出")
            return
        }
        snack("导出")
        val selected = pendingBackupCategories
        // 进度卡片（#1107）：几百 MB 的导出要跑几分钟，原先只有一句「导出」，
        // 用户以为卡死就强杀应用——正好杀掉一个写到一半的包。
        // 副标题按是否部分导出区分：只勾了设置与提示词时也写「全量导出含
        // Linux 环境、可能要几分钟」，与结尾「已导出所选分类」自相矛盾。
        val subtitle =
            if (BackupCategory.isPartial(selected)) {
                "导出所选分类，可能需要几分钟，请勿离开。"
            } else {
                "全量导出含 Linux 环境，可能需要几分钟，请勿离开。"
            }
        val progress = BackupProgressSheet(this, "导出数据", subtitle).show()
        progress.indeterminate("正在统计条目…")
        launchExport(progress) { controller ->
            val result =
                runCatching {
                    DataBackup.export(this, uri, selected) { p -> reportProgress(progress, p, "正在打包") }
                }
            runOnUiThread {
                // 备份结束恢复运行环境；用户不需要为此手动重启。
                // 必须先于 UI 存活判：导出开始时已停掉网关与核心（WorkBuddyGateway、
                // ProxyHost、stopCore），用户若中途按返回（Activity finishing），
                // 这里再直接 return 就会让核心一直停着，直到整个应用重启。
                // 重启核心与视图无关，先恢复。
                val uiAlive = !isFinishing && !isDestroyed
                controller.restartCore { ok, msg ->
                    if (!ok) {
                        // 回调在 600ms 延时 + 核心启动耗时之后才触发，此刻界面可能已销毁：
                        // 必须在回调时刻重新判，不能复用上面的 uiAlive 快照（否则
                        // snack() 会落空）。
                        if (!isFinishing && !isDestroyed) {
                            snack("核心重启失败：$msg")
                        } else {
                            AppLog.w("SettingsDetail", "导出后重启核心失败：$msg")
                        }
                    }
                }
                // 导出可能跑几分钟，回到主线程时 Activity 可能已经 finishing/销毁：
                // 与同文件其他后台→UI 路径一致先守卫。
                if (!uiAlive) {
                    // 结果没有 snack 可落，至少留一行日志，否则导出失败在这里完全无声。
                    AppLog.w(
                        "SettingsDetail",
                        "导出结束但界面已销毁：${result.exceptionOrNull()?.message ?: "成功，count=${result.getOrNull()}"}",
                    )
                    return@runOnUiThread
                }
                progress.dismiss()
                val count = result.getOrNull()
                if (count != null && count > 0) {
                    snack(if (BackupCategory.isPartial(selected)) "已导出所选分类" else "已导出")
                } else {
                    snack("导出失败：${result.exceptionOrNull()?.message ?: "空文件"}")
                }
                renderPage()
            }
        }
    }

    /** 本次导出勾选的分类，默认全选（#732）。 */
    private var pendingBackupCategories: Set<BackupCategory> = BackupCategory.DEFAULT

    /** 重建后是否成功恢复了导出勾选（#805）；false 时 doExportBackup 拒绝导出。 */
    private var backupSelectionRestored = true

    /**
     * 导出前勾选分类（#732）。
     *
     * 每项附体积估算与敏感提示：含凭据的分类明确标注，rootfs 这类大项给出耗时预期。
     * 体积统计要遍历 rootfs，放后台算，算完再弹卡片。
     */
    private fun pickBackupCategories() {
        snack("正在统计各分类体积…")
        Thread {
            val sizes = runCatching { DataBackup.categorySizes(this) }.getOrDefault(emptyMap())
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val chosen = mutableStateOf(pendingBackupCategories)
                ComposeCodaSheet(this)
                    .title("选择要备份的内容")
                    .content {
                        // 「不包含」原来常驻备份页一行，改成导出前在这里讲一次（#1106）。
                        //
                        // 文案按 #1107 的实际行为核实后改写：原句说「不含 Coda 会话记录、
                        // 日志」，但 filesDir/coda-bot/messages.jsonl 与 filesDir/logs 都
                        // 落在 USER_FILES 分类里、也不在跳过名单里，全量备份确实会带走。
                        // 那句与实际相反，改文案而不是改行为——这些正是换机时想保住的数据。
                        val intro =
                            "本备份含设置、供应商、提示词、Coda 会话记录、Coding Agent 数据、" +
                                "Linux 环境与日志；不含内核载荷与应用本身。" +
                                "取消勾选可减小包体积；分享给别人前建议剔除含凭据的分类。"
                        SettingsSheetText(
                            text = intro,
                            modifier = Modifier.padding(bottom = 8.dp),
                        )
                        BackupCategory.entries.forEach { cat ->
                            val size = sizes[cat] ?: 0L
                            val marks =
                                buildString {
                                    if (cat.sensitive) append(" · 含凭据")
                                    if (cat.bulky) append(" · 体积大耗时较长")
                                }
                            SettingsSheetCheckbox(
                                label = "${cat.title}（${DataBackup.formatBytes(size)}$marks）",
                                checked = cat in chosen.value,
                                onCheckedChange = { on ->
                                    chosen.value =
                                        if (on) {
                                            chosen.value + cat
                                        } else {
                                            chosen.value - cat
                                        }
                                },
                            )
                        }
                    }.primaryAction("开始导出") { sheet ->
                        if (chosen.value.isEmpty()) {
                            snack("至少勾选一项")
                        } else {
                            pendingBackupCategories = chosen.value
                            // 用户刚亲手选过：重建恢复标志复位（#805）。
                            backupSelectionRestored = true
                            sheet.dismiss()
                            // 文件名带全量/部分标记（#1107）：导出目录里一堆
                            // coda-backup-*.zip 时，能一眼看出哪个是全量。
                            backupExportLauncher.launch(DataBackup.defaultFileName(chosen.value))
                        }
                    }.secondaryAction("取消") { it.dismiss() }
                    .show()
            }
        }.start()
    }

    private fun doImportBackup(uri: Uri, preview: DataBackup.Preview) {
        // 暂存也可能耗时几分钟。先在主线程展示卡片，后台事务就不必为了显示进度交出临时包。
        val progress =
            BackupProgressSheet(
                this,
                "导入数据",
                "导入前会先尝试建回滚点（最多占约 2GB 存储）；导入失败时若回滚点可用则自动恢复。",
            ).show()
        progress.indeterminate("正在读取并校验备份…")
        val controller = ZController.get(this)
        Thread {
            val ran =
                BackupImportFlow.tryImport(
                    this,
                    uri,
                    preview = preview,
                    onRejected = { reason ->
                        progress.dismiss()
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) {
                                snack("导入失败：$reason（未改动任何数据）")
                            } else {
                                AppLog.w("SettingsDetail", "导入预检失败（界面已销毁）：$reason")
                            }
                        }
                    },
                ) { staged ->
                    // 预检未通过或预检期间已退出页面，不停运行环境，不写入数据。
                    if (isFinishing || isDestroyed) return@tryImport
                    val importBytes = DataBackup.declaredUncompressedBytes(staged)
                    if (importBytes == null) {
                        progress.dismiss()
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed) snack("无法估算导入所需空间，未改动任何数据")
                        }
                        return@tryImport
                    }
                    stopBackupWriters(controller)?.let { reason ->
                        staged.close()
                        progress.dismiss()
                        postBackupImportCompletion(reason, ::relaunchApp) {
                            if (!isFinishing && !isDestroyed) snack("导入已中止：$reason（未写入数据）")
                        }
                        return@tryImport
                    }
                    // 回滚点（#1107）：导入是边解压边覆盖，中途失败会留下半截状态。
                    // 先把「本次会被覆盖的分类」按普通备份包写一份，失败再导回去。
                    //
                    // tryImport 已比对暂存包与确认页的摘要和实际分类，直接用核对过的范围建点。
                    val rollback =
                        runCatching {
                            BackupRollback.create(this, preview.categories, importBytes) { p ->
                                reportProgress(progress, p, "正在建回滚点")
                            }
                        }.getOrElse {
                            BackupRollback.Outcome.Skipped("回滚点创建异常：${it.message}")
                        }
                    when (rollback) {
                        is BackupRollback.Outcome.Created -> {
                            progress.log("已建回滚点（${DataBackup.formatBytes(rollback.bytes)}）")
                        }

                        is BackupRollback.Outcome.Skipped -> {
                            // 放不下解压数据或存在上次未消费的回滚点时不能继续。后者：那种情况下本次导入若失败，
                            // 下次启动 recoverPending 拿到的是「上一次」的旧快照，会把数据
                            // 退到更早的状态，而本次已写入的部分也被一起覆盖。文案已经
                            // 要求先重启，这里就真的中止，而不是继续导入又说一遍。
                            //
                            // 用类型化的 cause 判，不匹配文案：文案改一个字，这里就会
                            // 从「中止」悄悄退化成「照常继续」。
                            if (rollback.cause != BackupRollback.SkipCause.OTHER) {
                                // 先释放多 GB 的副本，再投递延时重启。
                                staged.close()
                                progress.log("已中止：${rollback.reason}", emphasis = true)
                                progress.dismiss()
                                postBackupImportCompletion(rollback.reason, ::relaunchApp) {
                                    if (!isFinishing && !isDestroyed) {
                                        snack("导入已中止：${rollback.reason}")
                                    }
                                }
                                return@tryImport
                            }
                            // 没有回滚点也允许继续，但必须在开始前说清后果。
                            progress.log("未建回滚点：${rollback.reason}", emphasis = true)
                        }
                    }
                    // 不在这里预先切不确定态：importStaged 起步的第一个回调就带 hasTotal，
                    // 会让进度的形态「确定 → 不确定 → 确定」白切一次。
                    // 真正的无总量情况下，reportProgress 的 else 分支会自行切到不确定态。
                    val result =
                        try {
                            runCatching {
                                DataBackup.importStaged(this, staged) { p -> reportProgress(progress, p, "正在恢复") }
                            }
                        } finally {
                            staged.close()
                        }
                    val count = result.getOrNull()
                    val err = result.exceptionOrNull()?.message
                    val succeeded = count != null && count > 0
                    // 成功返回但 count==0：预检通过（包可读、条目齐）而包里只有 manifest/
                    // 清单这类 ALWAYS 元数据条目，导入循环没写过任何东西、本机数据原封未动。
                    // 这时绝不能走回滚（restore 会把整个回滚点重写一遍，数 GB/数分钟），
                    // 也不该留着回滚点——否则下次启动 recoverPending 会把这次「什么都没写」
                    // 的导入当成未完成再回滚一次。走 commit + discard 直接收掉。
                    val wroteNothing = count != null && count == 0
                    // 失败就回滚，前提是这次导入**确实建成了**回滚点。
                    //
                    // 判据必须是「建成的那个 Outcome」，不是磁盘上有没有文件：目录里可能
                    // 躺着上一次导入遗留的旧快照，它对应的是更早的状态，拿它回滚会把数据
                    // 退到不止一步之前。而本次 create 失败时我们已经什么都不删了（旧快照
                    // 要留着给下次启动的 recoverPending 用），所以只查 hasPoint 会把
                    // 两种情况混在一起。
                    val rollbackAvailable = rollback is BackupRollback.Outcome.Created
                    val rolledBack =
                        if (!succeeded && !wroteNothing && rollbackAvailable) {
                            progress.log("导入失败，正在回滚…", emphasis = true)
                            BackupRollback.restore(this) { p -> reportProgress(progress, p, "正在回滚") }.isSuccess
                        } else {
                            false
                        }
                    // 导入写完就立刻落「已完成」标记（#1107），早于任何清理：
                    // 清理会失败，进程也可能在「写完」与「删点」之间被强杀。
                    // 没有这个标记，下次启动的 recoverPending 会把一次成功的导入
                    // 当成没做完整体回滚掉。
                    if (succeeded || wroteNothing) {
                        val committed = BackupRollback.commit(this)
                        if (!committed) {
                            // 标记没落盘时仍会 discard（下面）：若进程在重启前被杀，
                            // 下次启动 recoverPending 会把这个点当成未完成导入而回滚，
                            // 把刚导好的数据退回去。这比「留下旧点」的代价更小——
                            // 至少留日志。
                            AppLog.w(
                                "SettingsDetail",
                                "导入完成标记写入失败；若进程在重启前被杀，下次启动可能回滚本次导入",
                            )
                        }
                    }
                    // 删回滚点的条件不对称，别合并：
                    //
                    // - 成功：无条件删。此时目录里留着的任何快照（本次建的、或上一次
                    //   遗留的）对应的都是导入前的状态，留着只会让下次启动把刚导好的
                    //   数据整体退回去。
                    // - 回滚完成：只在本次确实建了点时删——本次没建成而目录里有旧快照，
                    //   那份是更早状态的唯一副本，该留给用户，不该由我们销毁。
                    // - 失败且没回滚成：什么都不删，留着给下次启动的 recoverPending。
                    //
                    // 必须包 runCatching：删文件抛错时若让线程直接死掉，
                    // 下面的收尾（关卡片、重启应用）就再也执行不到，
                    // 用户会停在一个核心已停止、进度卡片不动的界面上。
                    // rolledBack 只可能在 rollbackAvailable 为真时成立（restore
                    // 只在该分支被调用），所以这里不必再判一次 rollbackAvailable。
                    if (succeeded || rolledBack || wroteNothing) {
                        runCatching { BackupRollback.discard(this) }
                    }
                    postBackupImportCompletion(if (succeeded) null else err, ::relaunchApp) {
                        // 必须先把「用户自己关掉了卡片」快照下来：紧接着的 progress.dismiss()
                        // 在主线程上同步执行，而 dismiss() 会把 dismissedByUser 显式清回
                        // false（调用方主动关闭不算用户退出）。放在 dismiss 之后读，
                        // 这里永远是 false。
                        val userClosedCard = progress.dismissedByUser
                        progress.dismiss()
                        val message =
                            when {
                                succeeded -> "已导入，应用将重启以完全生效"
                                wroteNothing -> "包里没有需要恢复的数据，本机数据未改动"
                                rolledBack -> "导入失败：${err ?: "文件里没有可恢复的数据"}；已回滚到导入前的状态，应用将重启"
                                else -> {
                                    val recoveryHint =
                                        when {
                                            rollback is BackupRollback.Outcome.Skipped -> "；${rollback.reason}"
                                            rollbackAvailable -> "；回滚未完成，应用重启后将继续尝试恢复"
                                            else -> ""
                                        }
                                    "导入失败：${err ?: "文件里没有可恢复的数据"}$recoveryHint，应用将重启以恢复一致状态"
                                }
                            }
                        // 用户中途关掉进度卡片，就是不想再盯着了；结果仍要下结论，
                        // 所以重启照做、异常写日志，只是不再弹 Toast 打断他正在做的事。
                        // 失败必须例外：那种情况用户需要知道数据没有导进来。
                        if (succeeded && userClosedCard) {
                            AppLog.i("SettingsDetail", "导入完成（用户已关闭进度卡片）：$message")
                        } else {
                            Toast
                                .makeText(this, message, Toast.LENGTH_LONG)
                                .show()
                        }
                    }
                }
            if (!ran) backupBusy(progress)
        }.start()
    }

    /** 重启应用进程：清掉任务栈后重新拉起自己，再结束当前进程。 */
    private fun relaunchApp() {
        val intent = packageManager.getLaunchIntentForPackage(packageName)
        if (intent != null) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            startActivity(intent)
        }
        Runtime.getRuntime().exit(0)
    }

    /** 按行首级别标记过滤；续行（堆栈）跟随上一条显示。 */
    private fun keepLogLine(
        line: String,
        minLevel: AppLog.Level,
    ): Boolean {
        val marker =
            LEVEL_MARKER.find(line)?.groupValues?.get(1)
                ?: return true
        val level =
            when (marker) {
                "V" -> AppLog.Level.VERBOSE
                "D" -> AppLog.Level.DEBUG
                "I" -> AppLog.Level.INFO
                "W" -> AppLog.Level.WARN
                "E" -> AppLog.Level.ERROR
                else -> return true
            }
        return level.ordinal >= minLevel.ordinal
    }

    /** 刷新市场索引（插件页与市场全页共用）。 */
    private fun refreshMarketplaces() {
        snack("正在刷新市场索引…")
        ZController.get(this).updatePluginMarketplace(null) { ok, msg ->
            runOnUiThread {
                if (ok) {
                    snack("市场索引已更新")
                    extrasCache.remove("plugins")
                    renderPage()
                } else {
                    snack("更新失败: $msg")
                }
            }
        }
    }

    /** 市场源管理半屏：列出已配置的市场源，支持移除与新增。 */
    private fun openMarketplaceManager() {
        val render: (CodaExtras.PluginOverview?) -> Unit = { ov ->
            val sheet = ComposeCodaSheet(this).title("插件市场源")
            sheet.content {
                SettingsSheetSection("已配置的市场源")
                if (ov == null || ov.marketplaces.isEmpty()) {
                    SettingsSheetBody("尚未配置市场源，可点击下方按钮新增。")
                } else {
                    ov.marketplaces.forEach { m ->
                        SettingsSheetBody(
                            buildString {
                                append(m.name)
                                append(" · ${m.pluginCount} 个插件")
                                if (m.isOfficial) append(" · 官方")
                            },
                        )
                        SettingsSheetButton("移除「${m.name}」") {
                            ZController.get(this@SettingsDetailActivity).removePluginMarketplace(m.id) { ok, msg ->
                                runOnUiThread {
                                    snack(if (ok) "已移除市场源" else "移除失败: $msg")
                                    if (ok) {
                                        extrasCache.remove("plugins")
                                        sheet.dismiss()
                                        renderPage()
                                    }
                                }
                            }
                        }
                    }
                }
                SettingsSheetSection("新增市场源")
                SettingsSheetButton("添加插件市场源") {
                    // 就地换成"添加"那一页，不关闭当前卡片
                    addMarketplaceDialog(sheet)
                }
            }
            sheet.primaryAction("关闭") { it.dismiss() }
            sheet.show()
        }
        val cached = extrasCache["plugins"]?.let { CodaExtras.parsePluginsOverview(it) }
        if (cached != null) {
            render(cached)
        } else {
            ZController.get(this).fetchPluginsOverview { ok, data ->
                val ov = if (ok) CodaExtras.parsePluginsOverview(data) else null
                runOnUiThread { render(ov) }
            }
        }
    }

    /** 从市场安装插件。 */
    private fun installFromMarket(
        name: String,
        marketplace: String,
    ) {
        snack("正在安装 $name…")
        ZController.get(this).installPlugin(name, marketplace) { ok, msg ->
            runOnUiThread {
                if (ok) {
                    snack("已安装 $name")
                    extrasCache.remove("plugins")
                    renderPage()
                } else {
                    snack("安装失败: $msg")
                }
            }
        }
    }

    /** 手动添加一个内置市场源，成功后刷新索引。 */
    private fun addBuiltinMarketplace(source: String) {
        snack("正在添加市场源…")
        ZController.get(this).addPluginMarketplace(source) { ok, msg ->
            runOnUiThread {
                snack(if (ok) "已添加市场源" else "添加失败: $msg")
                if (ok) {
                    extrasCache.remove("plugins")
                    ZController.get(this).updatePluginMarketplace(null) { _, _ ->
                        runOnUiThread {
                            // 迟到的 RPC 结果不能在已销毁的实例上重建视图（OCR low #829）：
                            // renderPage 会调 ZController.get/ensureSnapshot 并重排整棵树。
                            if (isFinishing || isDestroyed) return@runOnUiThread
                            renderPage()
                        }
                    }
                }
            }
        }
    }

    /** 进入插件页时：写入内置市场源并刷新市场索引。 */
    private fun syncMarketplacesOnEnter() {
        if (marketSyncedOnEnter || pageKey != PAGE_PLUGINS) return
        marketSyncedOnEnter = true
        val zc = ZController.get(this)
        zc.fetchPluginsOverview { ok, data ->
            val ov = if (ok) CodaExtras.parsePluginsOverview(data) else null
            val pending = BuiltinMarketplaces.all.filterNot { it.isConfigured(ov?.marketplaces.orEmpty()) }
            addBuiltinsSequentially(pending, 0) {
                zc.updatePluginMarketplace(null) { _, _ ->
                    runOnUiThread {
                        extrasCache.remove("plugins")
                        renderPage()
                    }
                }
            }
        }
    }

    /** 依次添加内置市场源，全部完成后回调。 */
    private fun addBuiltinsSequentially(
        items: List<BuiltinMarketplaces.Builtin>,
        index: Int,
        done: () -> Unit,
    ) {
        if (index >= items.size) {
            done()
            return
        }
        ZController.get(this).addPluginMarketplace(items[index].source) { _, _ ->
            runOnUiThread { addBuiltinsSequentially(items, index + 1, done) }
        }
    }

    // 添加市场源：输入 Git 仓库或 URL。

    //
    // 添加插件市场源。
    //
    // [into] 不为空时表示"就地换页"：复用那张已经打开的卡片，不新开一张。
    // 插件市场源页点「添加」就走这条路，避免先关卡片再弹新卡的空档。
    //
    private fun addMarketplaceDialog(into: ComposeCodaSheet? = null) {
        val input = mutableStateOf("")
        // 就地换页只换面板内容，卡片外壳（高度、拖拽方式）保持不变，
        // 因此这里不能调 compact()：compactMode 与已建好的外壳不一致会让拖拽走错分支。
        if (into != null) {
            into.navigate {
                title("添加插件市场源")
                secondaryAction("取消") { it.dismiss() }
                content {
                    SettingsSheetField(
                        value = input.value,
                        onValueChange = { input.value = it },
                        placeholder = "Git 仓库或 URL，如 owner/repo",
                        modifier = Modifier.padding(top = 10.dp),
                    )
                }
                primaryAction("添加") { s -> submitMarketplace(s, input) }
            }
            return
        }
        val sheet =
            ComposeCodaSheet(this)
                .compact()
                .title("添加插件市场源")
                .secondaryAction("取消") { it.dismiss() }
        sheet.content {
            SettingsSheetField(
                value = input.value,
                onValueChange = { input.value = it },
                placeholder = "Git 仓库或 URL，如 owner/repo",
                modifier = Modifier.padding(top = 10.dp),
            )
        }
        sheet.primaryAction("添加") { s -> submitMarketplace(s, input) }
        sheet.show()
    }

    /** 提交市场源：抽出来，卡片内换页与独立弹卡共用同一套逻辑。 */
    private fun submitMarketplace(
        s: ComposeCodaSheet,
        input: MutableState<String>,
    ) {
        val source = input.value.trim()
        if (source.isEmpty()) {
            snack("请输入市场来源")
            return
        }
        snack("正在添加市场…")
        ZController.get(this).addPluginMarketplace(source) { ok, msg ->
            runOnUiThread {
                if (ok) {
                    s.dismiss()
                    snack("已添加市场")
                    extrasCache.remove("plugins")
                    renderPage()
                } else {
                    snack("添加失败: $msg")
                }
            }
        }
    }

    /** 恢复一个内置插件（从插件页或市场页触发）。 */
    private fun restoreBuiltinPlugin(pluginId: String) {
        snack("正在恢复…")
        ZController.get(this).restoreBuiltinPlugin(pluginId) { ok, msg ->
            runOnUiThread {
                snack(if (ok) "已恢复内置插件" else "恢复失败: $msg")
                extrasCache.remove("plugins")
                if (ok) renderPage()
            }
        }
    }

    // ------------------------------------------------------------ GitHub 集成

    /** 页内跳转：打开另一个设置页面实例（返回键自然回到上一屏）。 */
    private fun openSettingsPage(page: String) {
        try {
            startActivity(
                Intent(this, SettingsDetailActivity::class.java)
                    .putExtra(EXTRA_PAGE, page),
            )
        } catch (e: Throwable) {
            snack("打开页面失败: ${e.message}")
        }
    }

    /** 云服务：选择要连接的提供商。 */
    private fun showCloudProviderPicker() {
        sheetPickList("添加云服务提供商", listOf("GitHub"), -1) { _ ->
            if (com.coda.mobileui.core.GitHub
                    .loginName(this) != null
            ) {
                snack("GitHub 已连接")
                openSettingsPage(PAGE_GITHUB)
            } else {
                startGitHubLogin()
            }
        }
    }

    /** 发起设备码登录：申请设备码 → 弹卡片 + 打开浏览器 → 轮询授权结果。 */
    private fun startGitHubLogin() {
        snack("正在申请设备码…")
        com.coda.mobileui.core.GitHub.requestDeviceCode { ok, dc, err ->
            if (!ok || dc == null) {
                snack("申请失败: ${err ?: "未知错误"}")
            } else {
                showGitHubLoginSheet(dc)
            }
        }
    }

    /** 设备码登录卡：大字号代码 + 指引；自动跳转系统浏览器打开 GitHub 授权页。 */
    private fun showGitHubLoginSheet(dc: com.coda.mobileui.core.GitHub.DeviceCode) {
        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("GitHub device code", dc.userCode))
        val status = mutableStateOf("等待浏览器中完成授权…")
        val sheet =
            ComposeCodaSheet(this)
                .compact()
                .title("连接 GitHub")
                .subtitle("代码已复制，粘贴到浏览器完成授权")
        sheet.content {
            SettingsSheetBody("1. 在打开的浏览器页面粘贴代码：github.com/login/device")
            SettingsSheetBody("2. 点击继续并确认授权")
            Text(
                text = dc.userCode,
                color = MaterialTheme.colorScheme.primary,
                fontFamily = FontFamily.Monospace,
                fontSize = 28.sp,
                modifier = Modifier.padding(vertical = 8.dp),
            )
            SettingsSheetText(text = status.value, modifier = Modifier.padding(top = 10.dp))
        }
        sheet.primaryAction("打开浏览器") { openGitHubDevicePage(dc.verificationUri) }
        sheet.secondaryAction("取消") { s ->
            stopGitHubPolling()
            s.dismiss()
        }
        sheet.show()
        openGitHubDevicePage(dc.verificationUri)
        startGitHubPolling(dc, sheet, status)
    }

    private fun openGitHubDevicePage(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (e: Throwable) {
            snack("无法打开浏览器: ${e.message}")
        }
    }

    /** 轮询设备码授权状态；成功后保存令牌并刷新页面。 */
    private fun startGitHubPolling(
        dc: com.coda.mobileui.core.GitHub.DeviceCode,
        sheet: ComposeCodaSheet,
        status: MutableState<String>,
    ) {
        stopGitHubPolling()
        ghPolling = true
        var delayMs = dc.interval * 1000L
        var attempts = (dc.expiresIn / dc.interval.coerceAtLeast(1)).coerceAtLeast(1)
        val schedule =
            object : Runnable {
                override fun run() {
                    com.coda.mobileui.core.GitHub.pollAccessToken(this@SettingsDetailActivity, dc.deviceCode) { statusCode, _, msg ->
                        // 网络回调返回时页面可能已销毁或用户已取消：一律不再动 UI、不再排下一次（#608）。
                        val alive = ghPolling && ghPollRunnable === this && !isFinishing && !isDestroyed
                        if (statusCode == "ok") {
                            if (!alive) return@pollAccessToken
                            stopGitHubPolling()
                            com.coda.mobileui.core.GitHub.fetchUser(this@SettingsDetailActivity) { ok2, u, _ ->
                                if (isFinishing || isDestroyed) return@fetchUser
                                status.value = if (ok2 && u != null) "已连接：@${u.login}" else "已连接"
                                snack("GitHub 已连接")
                                sheet.dismiss()
                                renderPage()
                            }
                            return@pollAccessToken
                        }
                        // slow_down 也要消耗配额，否则「正在等待授权」可以无限转（#608）。
                        val step = GitHubPollStep.of(statusCode, attempts, delayMs, alive)
                        attempts = step.attempts
                        delayMs = step.delayMs
                        if (!alive) return@pollAccessToken
                        if (step.schedule) {
                            ghPollRunnable = this
                            ghHandler.postDelayed(this, delayMs)
                            return@pollAccessToken
                        }
                        status.value =
                            when {
                                step.timedOut -> "已超时，请重新发起连接"
                                else -> msg ?: "连接失败"
                            }
                        stopGitHubPolling()
                    }
                }
            }
        ghPollRunnable = schedule
        ghHandler.postDelayed(schedule, delayMs)
    }

    private fun stopGitHubPolling() {
        ghPolling = false
        ghPollRunnable?.let { ghHandler.removeCallbacks(it) }
        ghPollRunnable = null
    }

    /** 退出 GitHub 登录（清除本机令牌）。 */
    private fun confirmGitHubLogout() {
        sheetConfirm("退出登录", "确定断开 GitHub 连接？本机保存的访问令牌将被清除。", "退出") {
            // OCR #819：磁盘清除在后台做，结果如实提示；失败时不能谎称已断开。
            com.coda.mobileui.core.GitHub.logout(this) { cleared ->
                if (isFinishing || isDestroyed) return@logout
                snack(if (cleared) "已断开 GitHub 连接" else "清除令牌失败，请重试")
                renderPage()
            }
        }
    }

    /** 仓库浏览：加载仓库列表后弹出半屏卡片。 */
    private fun openGitHubRepos() {
        val repos = mutableStateOf<List<com.coda.mobileui.core.GitHub.Repo>?>(null)
        val error = mutableStateOf<String?>(null)
        val sheet = ComposeCodaSheet(this).title("GitHub 仓库")
        sheet.content {
            val list = repos.value
            when {
                error.value != null -> SettingsSheetBody("加载失败：${error.value}")
                list == null -> SettingsSheetBody("正在加载仓库…")
                list.isEmpty() -> SettingsSheetBody("没有可见的仓库")
                else -> list.forEach { r -> RepoRow(r) { openRepoDetail(r, sheet) } }
            }
        }
        sheet.show()
        com.coda.mobileui.core.GitHub.fetchRepos(this) { ok, list, err ->
            if (!ok || list == null) {
                error.value = err ?: "未知错误"
                repos.value = null
            } else {
                repos.value = list
                error.value = null
            }
        }
    }

    /** 仓库行：名称 + 私有标记 + 描述 + 最近推送。 */
    @Composable
    @Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
    private fun RepoRow(
        repo: com.coda.mobileui.core.GitHub.Repo,
        onClick: () -> Unit,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 10.dp),
        ) {
            Text(
                text =
                    buildString {
                        append(repo.name)
                        if (repo.privateRepo) append(" · 私有")
                    },
                color = MaterialTheme.colorScheme.onSurface,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium,
            )
            repo.description?.let {
                Text(
                    text = it,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 12.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            SettingsSheetBody(
                buildString {
                    repo.defaultBranch?.let { append("默认分支 $it") }
                    repo.pushedAt?.let {
                        if (this.isNotEmpty()) append(" · ")
                        append("最近推送 ${ghDate(it)}")
                    }
                },
            )
        }
    }

    // 仓库详情：分支与 PR 两个区块（异步加载，就绪后刷新卡片）。

    //
    // 仓库详情：分支与 PR 列表。
    //
    // [into] 不为空时表示就地换页（从仓库列表点进来），复用那张已打开的卡片；
    // 为空则照旧新开一张。
    //
    private fun openRepoDetail(
        repo: com.coda.mobileui.core.GitHub.Repo,
        into: ComposeCodaSheet? = null,
    ) {
        val branches = mutableStateOf<List<com.coda.mobileui.core.GitHub.Branch>?>(null)
        val pulls = mutableStateOf<List<com.coda.mobileui.core.GitHub.Pull>?>(null)
        val failMsg = mutableStateOf<String?>(null)
        val loaded = mutableStateOf(0)
        val sheet = into ?: ComposeCodaSheet(this)
        if (into != null) {
            // 复用宿主：把标题、副标题与"加载中"内容整体推进去
            into.navigate {
                title(repo.name)
                subtitle(repo.fullName + if (repo.privateRepo) " · 私有" else "")
                content { RepoDetailContent(loaded, branches, pulls, failMsg) }
            }
        } else {
            sheet
                .title(repo.name)
                .subtitle(repo.fullName + if (repo.privateRepo) " · 私有" else "")
            sheet.content { RepoDetailContent(loaded, branches, pulls, failMsg) }
            sheet.show()
        }
        // 换到克隆进度页之后，晚到的分支/PR 刷新不得再把进度页盖掉（OCR medium）：
        // 原流程是关掉详情卡再开一张卡，refreshContent 落在已关的卡上是空操作。
        var leftDetailPage = false
        // 克隆到工作区：仓库浏览的最后一公里。私有仓库凭容器内已同步的 hosts.yml 认证。
        sheet.primaryAction("克隆到工作区") { s ->
            // 详情页 → 克隆进度页是同一张卡片换页，不再关一张开一张（#1097）。
            leftDetailPage = true
            cloneRepoToWorkspace(repo, s)
        }
        com.coda.mobileui.core.GitHub.fetchBranches(this, repo.owner, repo.name) { ok, list, err ->
            if (leftDetailPage) return@fetchBranches
            if (ok) {
                branches.value = list
            } else if (failMsg.value == null) {
                failMsg.value = err
            }
            loaded.value = loaded.value + 1
        }
        com.coda.mobileui.core.GitHub.fetchPulls(this, repo.owner, repo.name) { ok, list, err ->
            if (leftDetailPage) return@fetchPulls
            if (ok) {
                pulls.value = list
            } else if (failMsg.value == null) {
                failMsg.value = err
            }
            loaded.value = loaded.value + 1
        }
    }

    /** 仓库详情的正文：分支与 PR 两块，两个请求都回来后才渲染。 */
    @Composable
    @Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
    private fun RepoDetailContent(
        loaded: MutableState<Int>,
        branches: MutableState<List<com.coda.mobileui.core.GitHub.Branch>?>,
        pulls: MutableState<List<com.coda.mobileui.core.GitHub.Pull>?>,
        failMsg: MutableState<String?>,
    ) {
        if (loaded.value < 2) {
            SettingsSheetBody("正在加载分支与 PR…")
            return
        }
        val bs = branches.value
        val ps = pulls.value
        val fm = failMsg.value
        SettingsSheetSection("分支")
        if (bs == null || bs.isEmpty()) {
            SettingsSheetBody(fm ?: "无分支")
        } else {
            bs.take(20).forEach { b ->
                SettingsSheetBody(
                    buildString {
                        append("• ")
                        append(b.name)
                        b.sha?.take(7)?.let { append(" · $it") }
                    },
                )
            }
            if (bs.size > 20) SettingsSheetBody("…共 ${bs.size} 个")
        }
        SettingsSheetSection("Pull Requests")
        if (ps == null || ps.isEmpty()) {
            SettingsSheetBody(if (ps != null) "没有 PR" else (fm ?: "无 PR"))
        } else {
            ps.forEach { p ->
                val state =
                    when {
                        p.draft -> "草稿"
                        p.state == "open" -> "开启"
                        p.state == "closed" -> "已关闭"
                        else -> p.state
                    }
                SettingsSheetBody(
                    buildString {
                        append("#")
                        append(p.number)
                        append(" ")
                        append(p.title)
                        append("（")
                        append(state)
                        append(" · @")
                        append(p.user)
                        append("）")
                        p.updatedAt?.let {
                            append("\n")
                            append(p.headRef)
                            append(" → ")
                            append(p.baseRef)
                            append(" · ")
                            append(ghDate(it))
                        }
                    },
                )
            }
        }
    }

    /** ISO 时间取日期部分。 */
    private fun ghDate(iso: String): String = if (iso.length >= 10) iso.substring(0, 10) else iso

    /** 下载 Web UI 前端资产：半屏卡片展示进度，后台拉 GitHub Release。 */
    private fun downloadWebUiAssets() {
        val lines = mutableStateOf(listOf("正在查询最新版本…"))
        val sheet = ComposeCodaSheet(this).title("下载 Web UI").subtitle("从 GitHub Release 拉取")
        sheet.content {
            lines.value.forEach { line -> SettingsSheetBody(line) }
        }
        sheet.show()
        Bg.run {
            val err =
                WebUiHost.download(this) { text ->
                    runOnUiThread {
                        lines.value = listOf(text)
                    }
                }
            // 版本号从 WebUiHost 读回，不依赖进度回调的临时变量跨线程传递。
            val version = WebUiHost.downloadedVersion(this)
            runOnUiThread {
                if (err == null) {
                    // 下载成功后若总开关已开，直接把服务拉起来，省一次点击。
                    var startErr: String? = null
                    if (store.webUiEnabled) startErr = WebUiHost.start(this)
                    val addr = WebUiHost.localAddresses().firstOrNull()
                    val port = WebUiHost.port()
                    lines.value =
                        buildList {
                            add(
                                if (startErr == null) {
                                    "已就绪（$version）"
                                } else {
                                    "资产已就绪（$version），服务启动失败：$startErr"
                                },
                            )
                            if (startErr == null && port > 0) {
                                // 带凭据的地址：裸地址会被服务以 401 拒绝。
                                add("访问地址：${WebUiHost.accessUrl(addr ?: "本机IP")}")
                            }
                        }
                } else {
                    lines.value = listOf("下载失败：$err")
                }
                renderPage()
            }
        }
    }

    /** 检查应用更新：只查当前构建渠道；下载后交给系统安装器。 */
    private fun checkUpdate(silent: Boolean = false) {
        val checker = UpdateChecker

        // 架构先拦一道：目前只出 arm64 包，装在别的架构上会得到一次无意义的下载。
        if (!UpdateInstaller.isSupportedAbi()) {
            if (!silent) snack("当前设备架构不受支持（仅提供 arm64 安装包）")
            return
        }

        val log = ProgressLogState()
        val sheet =
            if (silent) {
                null
            } else {
                ComposeCodaSheet(this)
                    .title("检查更新")
                    .subtitle("${checker.channelLabel} · 当前 ${checker.currentVersionName}")
            }
        // 检查过程本身也要有日志：它要先 ping 一遍镜像、再逐个试源。
        // 之前这里只有一句「正在查询…」，失败时用户完全不知道卡在哪。
        sheet?.content { ProgressLog(log, Modifier.fillMaxWidth()) }
        sheet?.show()
        // 检查阶段的取消接线（OCR r9 medium）：check 里的 ping 排名 + 最长 90s
        // 清单预算也是后台长任务，关卡片/销毁页面必须能停，与下载同口径。
        // 二次点击先取消上一轮（OCR r11）：与下载同口径，字段覆盖后旧检查无人能停。
        updateCheckCancel?.cancel()
        val checkCancel =
            com.coda.mobileui.core.Downloader
                .Cancel()
        updateCheckCancel = checkCancel
        sheet?.onDismiss { checkCancel.cancel() }
        Bg.run {
            val r =
                checker.check(
                    applicationContext,
                    onLog = { msg ->
                        runOnUiThread {
                            // OCR r12：被取消的旧轮次日志不再刷进面板。
                            if (!checkCancel.isCancelled && sheet?.canReceiveResults == true) log.append(msg)
                        }
                    },
                    cancel = checkCancel,
                )
            runOnUiThread {
                // OCR r12：取消只停网络，完成回调还会照常投递——旧轮次的
                // 「检查失败：检查已取消」会当成真失败展示，迟到成功还会叠一张
                // 过期更新卡。捕获令牌复核，被取消的轮次一律不再动 UI。
                if (checkCancel.isCancelled) return@runOnUiThread
                if (sheet == null) {
                    // 静默检查只在新版本时打扰用户。
                    if (r.ok && r.hasUpdate) showUpdateSheet(r)
                } else {
                    showManualUpdateResult(sheet, log, r)
                }
            }
        }
    }

    internal fun showManualUpdateResult(
        sheet: ComposeCodaSheet,
        log: ProgressLogState,
        r: UpdateChecker.Result,
    ) {
        // onDismiss 要等退出过渡结束才会取消检查；手动检查不能在这段时间重新开卡。
        if (!sheet.canReceiveResults) return
        log.finish()
        when {
            !r.ok -> log.append("检查失败：${r.error ?: "未知原因"}", emphasis = true)
            !r.hasUpdate -> {
                log.append("已是最新版本（${UpdateChecker.currentVersionName}）", emphasis = true)
                log.append("渠道：${UpdateChecker.channelLabel}")
            }
            else -> sheet.navigate { bindUpdatePage(r) }
        }
    }

    /** 只有缓存与本次检查的候选一致时才展示立即安装。 */
    private fun showUpdateSheet(r: UpdateChecker.Result) {
        val sheet = ComposeCodaSheet(this)
        sheet.bindUpdatePage(r)
        sheet.show()
    }

    /**
     * 「发现新版本」这一页的描述。
     *
     * 抽成独立函数，是因为它有两个承载方式：静默检查时新开一张卡片（[showUpdateSheet]），
     * 用户点「检查更新」时则在原来那张卡里换页（[checkUpdate]）——两种入口共用同一份
     * 标题、内容与按钮，避免改一处漏一处（#1097）。
     */
    private fun ComposeCodaSheet.bindUpdatePage(r: UpdateChecker.Result) {
        val checker = UpdateChecker
        val sizeMb = if (r.apkSize > 0) "%.1f MB".format(r.apkSize / 1024.0 / 1024.0) else "未知大小"

        val ready = SilentUpdater.readyFor(r)
        title(if (ready != null) "新版本已就绪" else "发现新版本")
        subtitle("${checker.channelLabel} · ${r.versionName} · $sizeMb")

        if (ready != null) {
            bindReadyInstall(this@SettingsDetailActivity, ready, { SettingsSheetBody(it) }) { result ->
                navigate { bindInstallResult(result) { SettingsSheetBody(it) } }
            }
        } else {
            primaryAction("下载并安装") { startUpdateDownload(it, r) }
        }
        content {
            if (checker.isDevBuild) {
                SettingsSheetBody(getString(R.string.dev_signature_warning))
            }
            SettingsSheetBody("版本号 ${r.versionCode}（当前 ${checker.currentVersionCode}）")
            if (r.notes.isNotBlank()) {
                // 更新说明可能很长，截断到 600 字避免卡片被撑爆。
                SettingsSheetBody(r.notes.replace("\r", "").take(600))
                if (r.notes.length > 600) SettingsSheetBody("…（说明过长已截断）")
            }
        }
    }

    /** 在途更新下载的取消句柄（#776）：onDestroy 与卡片 dismiss 都会触发。 */
    private var updateDownloadCancel: com.coda.mobileui.core.Downloader.Cancel? = null

    /** 检查更新阶段的取消（OCR r9 medium）：与下载分开，互不误伤。 */
    private var updateCheckCancel: com.coda.mobileui.core.Downloader.Cancel? = null

    private fun startUpdateDownload(
        sheet: ComposeCodaSheet,
        r: UpdateChecker.Result,
    ) {
        val activity = this
        // 取消接线（#776）：关卡片/销毁页面都停掉镜像循环。
        // 防连点：上一轮下载还在（或卡片还在换页过渡中）时不重入——
        // 否则第二次会取消第一次下载再开一轮，用户看到的进度页会错乱（OCR medium）。
        // 与 MainActivity.startUpdate 同一道守卫。
        if (updateDownloadCancel != null) {
            snack("已有下载在进行")
            return
        }
        val cancel =
            com.coda.mobileui.core.Downloader
                .Cancel()
        updateDownloadCancel = cancel
        sheet.onDismiss {
            cancel.cancel()
            if (updateDownloadCancel === cancel) updateDownloadCancel = null
        }
        val log = ProgressLogState()
        // 面板先建好再换页：先把「开始下载」写进去，换页只是把这块已经写好一行的
        // 面板挂上去，早期回调不会丢（#1097）。
        log.append("开始下载：版本 ${r.versionCode}（${r.versionName}）", emphasis = true)
        // 「发现新版本」→「正在下载」换的是整页（标题、按钮都要变），走 navigate 才有过渡。
        sheet.navigate {
            title("正在下载更新")
            subtitle(r.versionName)
            secondaryAction("取消") { it.dismiss() }
            content { ProgressLog(log, Modifier.fillMaxWidth()) }
        }
        Bg.run {
            // 一个进度行一个 tracker：换行（换源/重试/新阶段）即新建，乱序旧帧丢弃（#1096）。
            var progress: DownloadProgress.ProgressLine? = null
            val apk =
                UpdateInstaller.download(
                    activity,
                    r,
                    cancel = cancel,
                    onProgress = { done, total ->
                        runOnUiThread {
                            if (updateDownloadCancel !== cancel || !sheet.canReceiveResults) return@runOnUiThread
                            val tracker = progress
                            if (tracker != null) {
                                // 已有行：乱序旧帧丢弃，不倒退；总量未知不写百分比（#1096）。
                                val text = tracker.render(done, total) ?: return@runOnUiThread
                                log.updateLastLine(text)
                            } else {
                                // 新的一行（换源/重试/新阶段）：新阶段=新行，天然是新的一轮。
                                val fresh = DownloadProgress.ProgressLine()
                                progress = fresh
                                // 新实例首帧必可渲染（#1096）：start 直接返回文本并记下基线。
                                log.append(fresh.start(done, total))
                            }
                        }
                    },
                    onLog = { msg ->
                        runOnUiThread {
                            if (updateDownloadCancel !== cancel || !sheet.canReceiveResults) return@runOnUiThread
                            // 行失效时 tracker 一起清掉：tracker 的生命周期恰等于这一行。
                            progress = null
                            log.append(msg)
                        }
                    },
                )
            runOnUiThread {
                // 校验也可能耗时；保留本次请求的身份，直到安装器回调或卡片关闭。
                if (updateDownloadCancel !== cancel || cancel.isCancelled || !sheet.canReceiveResults) return@runOnUiThread
                if (apk == null) {
                    updateDownloadCancel = null
                    log.finish()
                    log.append("下载失败：可稍后重试，或到 Release 页面手动下载。", emphasis = true)
                    return@runOnUiThread
                }
                log.append("已下载 ${apk.file.name}，正在校验更新包签名…", emphasis = true)
                UpdateInstaller.install(
                    activity,
                    apk,
                    isCurrent = { updateDownloadCancel === cancel && !cancel.isCancelled && sheet.canReceiveResults },
                ) { result ->
                    updateDownloadCancel = null
                    log.finish()
                    log.append(result.message, emphasis = true)
                    if (result == UpdateInstaller.InstallResult.PAUSED) {
                        sheet.bindReadyInstall(activity, apk, { SettingsSheetBody(it) }) { retry ->
                            navigate { bindInstallResult(retry) { SettingsSheetBody(it) } }
                        }
                    } else if (result == UpdateInstaller.InstallResult.LAUNCHED) {
                        log.append("安装完成后旧版本的下载包会自动清理。")
                    }
                }
            }
        }
    }

    /** 真正打开 Web UI：开关落库、资产已就位就顺手拉起服务。 */
    private fun enableWebUi() {
        store.webUiEnabled = true
        if (WebUiHost.isDownloaded(this)) {
            val err = WebUiHost.start(this)
            snack(err ?: "Web UI 已启动")
        } else {
            snack("已启用：请先下载前端资产")
        }
        renderPage()
    }

    private fun disableWebUi() {
        store.webUiEnabled = false
        WebUiHost.stop()
        snack("Web UI 已关闭")
        renderPage()
    }

    /**
     * Web UI 首次开启前的一次性说明（#1106）。
     *
     * 原来这两段话是设置页里两行常驻的纯文字（「数据来源」「安全边界」），
     * 删掉之后真正需要用户知道的只剩两件事：数据留在本机、访问链接等同凭证。
     * 勾「不再提示」后不再出现；取消则保持关闭，不静默改状态。
     */
    private fun showWebUiNotice() {
        val dontAskAgain = mutableStateOf(false)
        // 卡片可能不是由这两个按钮关掉的：点外部、按返回都会 dismiss，
        // 那两条路不经过 primaryAction。开关此时已经被拨开，而 store 仍是关闭，
        // 不重绘就会停在「看起来开了、实际没开」的假状态上。
        var applied = false
        ComposeCodaSheet(this)
            .compact()
            .title("启用 Web UI 之前")
            .content {
                SettingsSheetBody("会话与消息来自本机 App，仅限局域网内访问。")
                SettingsSheetBody(
                    "访问需携带本次运行的令牌；停止服务后令牌失效。" +
                        "链接等同于访问凭证，请勿公开分享。",
                )
                SettingsSheetCheckbox(
                    label = "不再提示",
                    checked = dontAskAgain.value,
                    onCheckedChange = { dontAskAgain.value = it },
                )
            }.secondaryAction("取消") { sheet -> sheet.dismiss() }
            .primaryAction("启用") { sheet ->
                if (dontAskAgain.value) store.webUiNoticeDismissed = true
                applied = true
                sheet.dismiss()
                enableWebUi()
            }.onDismiss {
                // 没有真的开启（取消 / 点外部 / 返回）：把开关拉回真实状态。
                // enableWebUi 自己会重绘，这里只补其余路径。
                if (!applied) renderPage()
            }.show()
    }

    /** 启动 Web UI 服务（资产需已下载）。 */
    private fun startWebUi() {
        val err = WebUiHost.start(this)
        if (err != null) {
            snack(err)
        } else {
            val addr = WebUiHost.localAddresses().firstOrNull()
            snack("已启动：${WebUiHost.accessUrl(addr ?: "本机IP")}")
        }
        renderPage()
    }

    /**
     * 把 GitHub 仓库克隆进工作区根目录。
     *
     * 克隆是网络操作（Git 层给了 10 分钟超时），整个过程在后台跑，卡片里给进度与
     * 结果。目标目录撞名时直接失败——仓库已存在时用户要的是提示，不是静默覆盖。
     */
    private fun cloneRepoToWorkspace(
        repo: com.coda.mobileui.core.GitHub.Repo,
        into: ComposeCodaSheet? = null,
    ) {
        val sheet = into ?: ComposeCodaSheet(this)
        // 状态行先建好：换页的过渡窗口内（以及快速失败分支——目录已存在 / 环境不可用——
        // 几毫秒内就会撞上）只改它的文本，不能整页重建（#1097）。
        val text = mutableStateOf("正在克隆到工作区…")
        val startPage: ComposeCodaSheet.() -> Unit = {
            title("克隆 ${repo.name}")
            subtitle(repo.fullName)
            content { SettingsSheetBody(text.value) }
        }
        if (into != null) {
            into.navigate(startPage)
        } else {
            sheet.startPage()
            sheet.show()
        }
        Bg.run {
            val target =
                java.io.File(
                    com.coda.mobileui.core.Workspaces
                        .root(this),
                    repo.name,
                )
            if (target.exists()) {
                runOnUiThread {
                    text.value = "目录已存在：${target.name}"
                }
                return@run
            }
            val env =
                com.coda.mobileui.core
                    .LinuxEnv(this)
            if (!env.isReady() && !env.ensureReady {}) {
                runOnUiThread {
                    text.value = "Linux 环境不可用，无法克隆"
                }
                return@run
            }
            val url = "https://github.com/${repo.fullName}.git"
            val result =
                com.coda.mobileui.workspace.Git
                    .clone(env, url, target)
            runOnUiThread {
                if (result.ok) {
                    // 先设按钮再刷新内容：primaryAction 只写字段，靠 rebuild 渲染；
                    // 顺序反了会出现"内容已更新、按钮不出现"。
                    sheet.primaryAction("打开工作区") { s ->
                        s.dismiss()
                        startActivity(
                            com.coda.mobileui.workspace.WorkspaceActivity
                                .intent(this, null),
                        )
                    }
                    text.value = "已克隆到 ${target.absolutePath}"
                } else {
                    text.value =
                        "克隆失败：" + result.output.take(500).ifEmpty { "未知错误" }
                }
            }
        }
    }

    /** 主色：色板选择 + 自定义颜色入口；选中即关闭自动取色、同步更换应用图标。 */
    private fun pickAccent() {
        val sheet = ComposeCodaSheet(this).title(getString(R.string.appearance_accent))
        sheet.content {
            SettingsStore.ACCENT_COLORS.chunked(4).forEachIndexed { rowIndex, colors ->
                Row(modifier = Modifier.fillMaxWidth()) {
                    colors.forEachIndexed { colIndex, color ->
                        val index = rowIndex * 4 + colIndex
                        SettingsAccentSwatch(
                            color = color,
                            selected = index == store.accentIndex && !store.autoColor,
                            contentDescription = SettingsStore.ACCENT_NAMES[index],
                            onClick = {
                                // 手动选色即关闭自动取色：并明确告诉用户，否则会以为选了却没生效
                                // （自动取色开着时壁纸取色会盖过手动选择）。
                                val wasAuto = store.autoColor
                                store.accentIndex = index
                                store.customAccentHex = ""
                                store.autoColor = false
                                sheet.dismiss()
                                // 用 Toast 而不是 snack：紧跟着 recreate()，Snackbar 挂在旧视图树上
                                // 会随 Activity 销毁立刻消失。
                                if (wasAuto) {
                                    Toast.makeText(this@SettingsDetailActivity, "已关闭自动取色，改用所选主色", Toast.LENGTH_SHORT).show()
                                }
                                recreate()
                            },
                        )
                    }
                }
            }
            // 当前自定义种子色的三段弧预览：让用户直接看到这套色板长什么样
            // （纯色圆点看不出容器色与整体观感）。
            SettingsStore.accentArgb(store.customAccentHex)?.let { seed ->
                val palette = rememberSeedPalette(seed = seed, style = store.paletteStyle)
                Row(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(start = 8.dp, end = 8.dp, top = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    PaletteSwatch(palette = palette, modifier = Modifier.size(44.dp))
                    Text(
                        text = "当前种子色预览 · ${PaletteStyleLabels.name(store.paletteStyle)}",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 13.sp,
                        modifier = Modifier.padding(start = 14.dp),
                    )
                }
            }
            SettingsSheetButton(
                label = getString(R.string.appearance_accent_custom),
                modifier = Modifier.padding(top = 16.dp),
            ) {
                // 就地换成"自定义颜色"那一页，不关闭色板卡片
                pickCustomAccent(sheet)
            }
        }
        sheet.show()
    }

    /**
     * 配色风格选择：每种风格用三段弧预览**当前种子色**在该风格下的真实色板。
     *
     * 预览用的种子色：有自定义种子色就用它，否则用当前选中的预设色（让用户在没选
     * 自定义色时也能看出风格差异）。色板在后台线程算，色块算完自动重绘。
     */
    private fun pickPaletteStyle() {
        val seed = previewSeed()
        val sheet = ComposeCodaSheet(this).title("配色风格")
        sheet.content {
            if (store.autoColor) {
                // 自动取色开着时系统壁纸取色会盖过种子色色板（BaseActivity 的 dynamicColor），
                // 风格暂时不起作用——在页面上说明，别让用户以为点了没反应。
                SettingsSheetText(
                    text = "自动取色已开启：配色风格只作用于手动选的主色，关闭自动取色后生效。",
                    fontSize = 12.sp,
                    modifier = Modifier.padding(bottom = 8.dp),
                )
            }
            com.coda.palette.PaletteStyle.entries.forEach { style ->
                val selected = style == store.paletteStyle
                SettingsPaletteStyleRow(
                    seed = seed,
                    style = style,
                    selected = selected,
                    onClick = {
                        if (style == store.paletteStyle) {
                            sheet.dismiss()
                            return@SettingsPaletteStyleRow
                        }
                        store.paletteStyle = style
                        sheet.dismiss()
                        recreate()
                    },
                )
            }
        }
        sheet.show()
    }

    /** 三段弧预览用的种子色：自定义种子色优先，否则用当前预设色。 */
    private fun previewSeed(): Int =
        SettingsStore.accentArgb(store.customAccentHex)
            ?: SettingsStore.ACCENT_COLORS[
                store.accentIndex.coerceIn(SettingsStore.ACCENT_COLORS.indices),
            ]

    // 自定义颜色：输入 #RRGGBB，落到最接近的色板档位，主题与图标一起切换。

    //
    // 自定义颜色：输入 #RRGGBB，落到最接近的色板档位，主题与图标一起切换。
    //
    // [into] 不为空时表示就地换页（从色板卡片点"自定义"进来），复用那张卡片。
    //
    private fun pickCustomAccent(into: ComposeCodaSheet? = null) {
        val input = mutableStateOf(store.customAccentHex.removePrefix("#"))
        val error = mutableStateOf<String?>(null)

        fun submit(s: ComposeCodaSheet) {
            val hex =
                input.value
                    .trim()
                    .removePrefix("#")
            // 3 位缩写要逐位加倍展开（OCR #820）："#FFF" 是白色，按 0xFFF 解析
            // 再 padStart 会存成 #000FFF（蓝色）。4/5 位不是合法颜色，直接拒绝。
            val expanded = if (hex.length == 3) hex.map { "$it$it" }.joinToString("") else hex
            val parsed =
                if (expanded.length == 6 && expanded.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) {
                    expanded.toLongOrNull(16)
                } else {
                    null
                }
            if (parsed == null) {
                // 非法值之前被静默吞掉：用户以为已生效，实际主题没变。
                error.value = "请输入 3 或 6 位十六进制颜色，例如 #6750A4 或 #FFF"
                return
            }
            error.value = null
            val color = parsed.toInt() or 0xFF000000.toInt()
            // 手动选色即关闭自动取色，并明确提示（自动取色开着时会盖过手动选择的颜色）。
            val wasAuto = store.autoColor
            store.customAccentHex = "#" + expanded.uppercase()
            store.accentIndex = SettingsStore.nearestAccentIndex(color)
            store.autoColor = false
            s.dismiss()
            // 同主色选择：紧跟着 recreate()，snack 会随旧视图树消失，改用 Toast。
            if (wasAuto) {
                Toast.makeText(this@SettingsDetailActivity, "已关闭自动取色，改用自定义种子色", Toast.LENGTH_SHORT).show()
            }
            recreate()
        }

        val contentBlock: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit = {
            SettingsSheetField(
                value = input.value,
                onValueChange = {
                    input.value = it
                    error.value = null
                },
                placeholder = getString(R.string.appearance_accent_custom_hint),
                modifier = Modifier.padding(top = 10.dp),
            )
            error.value?.let { message ->
                SettingsSheetError(text = message, modifier = Modifier.padding(top = 6.dp))
            }
        }
        if (into != null) {
            into.navigate {
                title(getString(R.string.appearance_accent_custom))
                secondaryAction(getString(android.R.string.cancel)) { it.dismiss() }
                content(contentBlock)
                primaryAction(getString(android.R.string.ok)) { s -> submit(s) }
            }
            return
        }
        val sheet =
            ComposeCodaSheet(this)
                .compact()
                .title(getString(R.string.appearance_accent_custom))
                .secondaryAction(getString(android.R.string.cancel)) { it.dismiss() }
        sheet.content(contentBlock)
        sheet.primaryAction(getString(android.R.string.ok)) { s -> submit(s) }
        sheet.show()
    }

    /** 界面字号：调整后整站文字随之缩放。 */
    private fun pickFontScale() {
        sheetPickList(
            getString(R.string.appearance_font_scale),
            SettingsStore.FONT_SCALE_NAMES.toList(),
            store.fontScaleIndex,
        ) { which ->
            store.fontScaleIndex = which
            recreate()
        }
    }

    private fun pickCodeFontSize() {
        sheetPickList(
            getString(R.string.appearance_code_font_size),
            SettingsStore.CODE_FONT_SIZE_NAMES.toList(),
            store.codeFontSizeIndex,
        ) { which ->
            store.codeFontSizeIndex = which
            renderPage()
        }
    }

    private fun pickCodeTheme(
        title: String,
        isLight: Boolean,
    ) {
        val current = if (isLight) store.codeThemeLightIndex else store.codeThemeDarkIndex
        sheetPickList(title, SettingsStore.CODE_THEMES.toList(), current) { which ->
            if (isLight) store.codeThemeLightIndex = which else store.codeThemeDarkIndex = which
            renderPage()
        }
    }

    /** 选一个 OAuth 供应商，然后进授权面板。 */
    private fun pickOAuthProvider() {
        val providers = OAuthProviders.all
        sheetPickList(
            "选择 OAuth 供应商",
            providers.map { it.name },
            -1,
            afterPick = { sheet, which ->
                val p = providers.getOrNull(which)
                if (p == null) {
                    sheet.dismiss()
                } else {
                    // 选完在同一张卡片里换页进授权面板（#1097）。
                    OAuthSheet(this, p).attachTo(sheet)
                }
            },
        )
    }

    /**
     * 「添加供应商」第一屏：先选类型。
     *
     * 分两块：
     *  1. 通用格式 —— OpenAI / Anthropic 这类手填端点与密钥的
     *  2. OAuth 授权 —— 扫码/跳转授权，凭据落在本机网关
     *
     * 版式按系统设置的标准分组：同一块里首行上方大圆角、末行下方大圆角、中间行直角，
     * 相邻行之间插一条与背景同色的细线把卡片断开。直接用 [SettingsList] 的分组实现，
     * 不另画一套，避免两处样式漂移。
     */
    private fun showAddProviderKind() {
        val sheet = ComposeCodaSheet(this).title("添加供应商").subtitle("先选类型，再填参数")
        sheet.content {
            SettingsList(
                rows = addProviderKindRows(detailed = false),
                listener = addProviderKindListener(sheet),
                // 本列表已在 CodaSheet 的内容区里，那层已有 content_padding_h（16dp）留白；
                // 这里传 0 让卡片内文字（+16dp 卡片内距 = 32dp）与缩进后的 sheet 标题对齐。
                horizontalInset = 0.dp,
            )
        }
        sheet.show()
    }

    /** 「选类型」页的行定义；[detailed] 为 true 时带副标题（从子页返回时重建用）。 */
    private fun addProviderKindRows(detailed: Boolean): List<SettingRow> =
        buildList {
            add(SettingRow.Header("通用格式"))
            add(
                SettingRow.Value(
                    "OpenAI 兼容",
                    if (detailed) "chat/completions 格式，最常见的端点" else "",
                    "add_openai",
                ),
            )
            add(SettingRow.Value("Anthropic 兼容", if (detailed) "messages 格式" else "", "add_anthropic"))
            add(SettingRow.Value("OpenAI Responses", if (detailed) "responses 格式" else "", "add_openai_responses"))
            add(SettingRow.Header("OAuth 授权"))
            add(
                SettingRow.Value(
                    "OAuth 登录",
                    if (detailed) "扫码或跳转授权，凭据由本机网关托管" else "",
                    "add_oauth",
                ),
            )
        }

    /** 「选类型」页的点击处理：填参数 → 供应商编辑器；OAuth → 平台选择。 */
    private fun addProviderKindListener(sheet: ComposeCodaSheet): SettingsActionListener =
        object : SettingsActionListener {
            override fun onRadioSelect(key: String) = Unit

            override fun onToggleChange(
                key: String,
                checked: Boolean,
            ) = Unit

            override fun onValueClick(key: String) {
                when (key) {
                    // 这三条都在同一张卡片里换页（navigate），沿用项目统一的过渡动画，
                    // 不再 dismiss 再另开——那样会出现关-开两个动画互相抢同一层。
                    "add_openai", "add_anthropic", "add_openai_responses" -> {
                        val t =
                            when (key) {
                                "add_anthropic" -> "anthropic-messages"
                                "add_openai_responses" -> "openai-responses"
                                else -> "openai-chat-completions"
                            }
                        editProvider(null, t, providerKind, into = sheet)
                    }

                    "add_oauth" -> {
                        showOAuthPicker(sheet)
                    }
                }
            }
        }

    /**
     * 选 OAuth 平台，在同一张卡片里换页（沿用 navigate 的过渡动画）。
     */
    private fun showOAuthPicker(sheet: ComposeCodaSheet) {
        val providers = OAuthProviders.all
        sheet.navigate {
            title("选择 OAuth 供应商")
            subtitle("授权后由本机网关托管")
            // navigate 开始时已把上一页的按钮字段清空，这一步本来就没有主按钮，不必再设。
            secondaryAction("返回") { self ->
                // 返回上一层：重建「选类型」页
                self.navigate { rebuildAddProviderKindPage() }
            }
            content {
                val rows =
                    providers.map { p ->
                        SettingRow.Value(p.name, "${p.vendor} · ${p.note}", "oauth_pick:${p.id}")
                    }
                SettingsList(
                    rows = rows,
                    listener =
                        object : SettingsActionListener {
                            override fun onRadioSelect(key: String) = Unit

                            override fun onToggleChange(
                                key: String,
                                checked: Boolean,
                            ) = Unit

                            override fun onValueClick(key: String) {
                                val p = OAuthProviders.byId(key.removePrefix("oauth_pick:")) ?: return
                                OAuthSheet(this@SettingsDetailActivity, p).attachTo(sheet)
                            }
                        },
                    // 本列表已在 CodaSheet 的内容区里，那层已有 content_padding_h（16dp）留白；
                    // 这里传 0 让卡片内文字（+16dp 卡片内距 = 32dp）与缩进后的 sheet 标题对齐。
                    horizontalInset = 0.dp,
                )
            }
        }
    }

    /** 接口类型选择器：允许创建后再切换，避免选错一次就只能删掉重建。 */
    private fun showProviderTypePicker(
        state: ProviderFormState,
        // 从供应商表单进来时传那张卡：选择器在同一张卡片里换页（#1097）。
        // [back] 用来把那张卡换回表单页；为空时选完/关闭即关闭整张卡（旧行为）。
        into: ComposeCodaSheet? = null,
        back: ((ComposeCodaSheet) -> Unit)? = null,
    ) {
        val options =
            listOf(
                "openai-chat-completions" to "OpenAI 兼容（chat/completions）",
                "anthropic-messages" to "Anthropic 兼容（messages）",
                "openai-responses" to "OpenAI Responses（responses）",
            )
        val sheet = into ?: ComposeCodaSheet(this)
        val pickPage: ComposeCodaSheet.() -> Unit = {
            val currentType = state.typeOfRecord.value
            title("接口类型")
            if (back != null) {
                // 点遮罩 / 按返回：退回表单页，不把整张表单卡关掉（#1097）。
                onCloseRequest { back(this) }
            }
            content {
                options.forEach { (value, label) ->
                    SettingsSheetPickRow(
                        label = if (value == currentType) "$label · 当前" else label,
                        selected = value == currentType,
                        onClick = {
                            state.typeOfRecord.value = value
                            // 选完回到表单那一页，同一张卡片换页（#1097）。
                            if (back != null) back(sheet) else sheet.dismiss()
                        },
                    )
                }
            }
        }
        if (into != null) {
            into.navigate(pickPage)
        } else {
            sheet.pickPage()
            sheet.show()
        }
    }

    /**
     * 把「选类型」那一页的内容填回一张卡片（供 navigate 里重建用）。
     *
     * 写成 ComposeCodaSheet 的扩展函数：title / subtitle / secondaryAction / content
     * 都是 ComposeCodaSheet 的成员，不在扩展接收者上调用会全部解析不到。
     */
    private fun ComposeCodaSheet.rebuildAddProviderKindPage() {
        val sheet = this
        title("添加供应商")
        subtitle("先选类型，再填参数")
        secondaryAction("取消") { it.dismiss() }
        content {
            SettingsList(
                rows = addProviderKindRows(detailed = true),
                listener = addProviderKindListener(sheet),
                // 本列表已在 CodaSheet 的内容区里，那层已有 content_padding_h（16dp）留白；
                // 这里传 0 让卡片内文字（+16dp 卡片内距 = 32dp）与缩进后的 sheet 标题对齐。
                horizontalInset = 0.dp,
            )
        }
    }

    /** 供应商记录落盘（同 ID 覆盖），并作废列表快照。 */
    private fun saveProviderRecord(record: ProviderStore.Provider): Boolean {
        val ok = ProviderStore.update(this) { ProviderStore.upsert(it, record) }
        if (ok) {
            // 写盘后作废快照，否则页面会继续显示旧列表（#615）。
            SettingsData.invalidateSnapshots(SnapshotKeys.PROVIDERS)
        }
        return ok
    }

    /**
     * 编辑输入能力。OAuth 供应商没有手填表单，但图片/视频/音频/PDF 的声明
     * 仍要能改：不同模型对这些输入的支持并不一致，缺了这个入口就只能用默认值。
     */
    private fun editProviderCapabilities(id: String) {
        val list = ProviderStore.load(this)
        val provider = list.firstOrNull { it.id == id } ?: return
        val image = mutableStateOf(provider.supportsImage)
        val video = mutableStateOf(provider.supportsVideo)
        val audio = mutableStateOf(provider.supportsAudio)
        val pdf = mutableStateOf(provider.supportsPdf)
        val tool = mutableStateOf(provider.supportsToolCall)
        ComposeCodaSheet(this)
            .title("${provider.name} 的输入能力")
            .subtitle("按模型实际支持的类型勾选")
            .content {
                SettingsSheetCheckbox(
                    label = "支持图片输入",
                    checked = image.value,
                    onCheckedChange = { image.value = it },
                )
                SettingsSheetCheckbox(
                    label = "支持视频输入",
                    checked = video.value,
                    onCheckedChange = { video.value = it },
                )
                SettingsSheetCheckbox(
                    label = "支持音频输入",
                    checked = audio.value,
                    onCheckedChange = { audio.value = it },
                )
                SettingsSheetCheckbox(
                    label = "支持 PDF 输入",
                    checked = pdf.value,
                    onCheckedChange = { pdf.value = it },
                )
                SettingsSheetCheckbox(
                    label = "支持工具调用",
                    checked = tool.value,
                    onCheckedChange = { tool.value = it },
                )
            }.primaryAction("保存") { sheet ->
                provider.supportsImage = image.value
                provider.supportsVideo = video.value
                provider.supportsAudio = audio.value
                provider.supportsPdf = pdf.value
                provider.supportsToolCall = tool.value
                ProviderStore.save(this, list)
                // 写盘后作废快照，否则页面会继续显示旧列表（#615）。
                SettingsData.invalidateSnapshots(SnapshotKeys.PROVIDERS)
                sheet.dismiss()
                applyProviderChange()
            }.secondaryAction("取消") { it.dismiss() }
            .show()
    }

    /** 供应商编辑（添加 / 修改）：保存后重启核心使配置生效。 */
    private fun editProvider(
        existing: ProviderStore.Provider?,
        apiType: String = "openai-chat-completions",
        kind: ProviderStore.ProviderKind = ProviderStore.ProviderKind.LLM,
        into: ComposeCodaSheet? = null,
    ) {
        // 编辑已有供应商时，沿用它的类型；新增时用调用方指定的类型。
        val state = ProviderFormState(existing, apiType, kind)
        val sheet = into ?: ComposeCodaSheet(this)
        // 表单页的描述：首屏与「接口类型选择器返回」共用同一份（#1097）。
        lateinit var formPage: ComposeCodaSheet.() -> Unit
        formPage = {
            title(
                when {
                    existing != null -> getString(R.string.provider_edit)
                    state.kindOfRecord == ProviderStore.ProviderKind.ASR -> getString(R.string.provider_add_asr)
                    else -> getString(R.string.provider_add_llm)
                },
            )
            secondaryAction(getString(android.R.string.cancel)) { it.dismiss() }
            if (existing != null) {
                headerAction(getString(R.string.provider_delete)) { s ->
                    // 就地换页到确认页，复用标准卡片切换动画。
                    confirmDeleteProvider(existing, into = s)
                }
            }
            content {
                ProviderFormFields(
                    state = state,
                    onSaveAndTest = {
                        // 先落库再测：用户在表单里改过的端点/密钥应该立即生效，
                        // 否则测的还是旧配置，结论没有意义。
                        state.submit(::saveProviderRecord)?.let { record ->
                            // 同卡测试不一定触发 onResume，落盘后就刷新宿主列表；ASR 无需重启内核。
                            renderPage()
                            startAsrTest(record, into = sheet) { message ->
                                // 录音页已替换表单。失败时回同一份草稿，并定位到密钥字段。
                                state.markTestFailed(message)
                                sheet.navigate(formPage)
                            }
                        }
                    },
                    onTypeClick = {
                        // 表单 ↔ 接口类型选择器同卡换页（#1097）。
                        // 选完退回表单页时由 formPage 现读 state 里的类型，不需要先改字幕。
                        showProviderTypePicker(
                            state = state,
                            into = sheet,
                            back = { s -> s.navigate { formPage() } },
                        )
                    },
                )
            }
            primaryAction(getString(R.string.provider_save)) { s ->
                if (state.submit(::saveProviderRecord) != null) {
                    s.dismiss()
                    applyProviderChange()
                }
            }
        }
        if (into != null) {
            into.navigate(formPage)
        } else {
            sheet.formPage()
            sheet.show()
        }
    }

    // ------------------------------------------------------------ ASR 测试

    /**
     * ASR 测试入口菜单。
     *
     * 内置豆包支持两种模式，所以先让用户选：
     *   · 实时识别：边说边出字，走豆包的流式协议。
     *   · 录完再识别：录一段音，一次性上传或一次性推流。
     * 普通 OpenAI 兼容端点只有后者。
     */
    private fun showAsrTestMenu(provider: ProviderStore.Provider) {
        val sheet =
            ComposeCodaSheet(this)
                .title("测试 ${provider.name}")
                .subtitle(AsrTester.endpointLabel(provider))
        val rows = mutableListOf<SettingRow>()
        if (AsrTester.realtimeSupported(provider)) {
            rows += SettingRow.Value("实时识别", "边说边出字，说完自动收尾", "asr_live")
        }
        rows +=
            SettingRow.Value(
                "录完再识别",
                if (ProviderStore.isBuiltin(provider)) "录一段音，推流后一次返回" else "录一段音，上传到转写端点",
                "asr_once",
            )
        sheet.content {
            SettingsList(
                rows = rows,
                listener =
                    object : SettingsActionListener {
                        override fun onRadioSelect(key: String) = Unit

                        override fun onToggleChange(
                            key: String,
                            checked: Boolean,
                        ) = Unit

                        override fun onValueClick(key: String) {
                            when (key) {
                                "asr_live" -> {
                                    // 入口页 → 录音页同一张卡片换页（#1097）。
                                    startAsrTest(provider, live = true, into = sheet)
                                }

                                "asr_once" -> {
                                    startAsrTest(provider, live = false, into = sheet)
                                }
                            }
                        }
                    },
                horizontalInset = 0.dp,
            )
        }
        sheet.secondaryAction("关闭") { it.dismiss() }
        sheet.show()
    }

    // ------------------------------------------------------------ ASR 测试

    /** 统一入口。录音、转写、流式会话、超时与清理都在它内部。 */
    private val asrClientLazy = lazy { AsrClient(this) }
    private val asrClient: AsrClient by asrClientLazy

    /**
     * 本页的协程作用域。
     *
     * 不用 lifecycleScope：那需要 activity-ktx 依赖，本项目没引。
     * 自己建一个反而更明确——页面销毁时在 onDestroy 里 cancel 掉，
     * 本页所有异步任务（ASR 录音器/WebSocket 会话，以及皮肤列表等 UI 侧 IO）一起收干净。
     */
    private val asrScope =
        kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main.immediate,
        )

    /** 本页正在跑的识别任务；换页或取消时一起取消。 */
    private var asrJob: kotlinx.coroutines.Job? = null

    /** 权限申请返回后要接着测的供应商。 */
    private var pendingAsrTest: ProviderStore.Provider? = null

    /** 权限申请返回后要接着测的模式（实时 / 一次性）。 */
    private var pendingAsrLive: Boolean = false

    /** 权限申请返回后要接着用的那张卡（#1097：从入口页换页进来，权限返回后继续同一张卡）。 */
    private var pendingAsrSheet: ComposeCodaSheet? = null

    private var pendingAsrFailure: ((Int) -> Unit)? = null

    /** 识别任务的身份标记（#1097 OCR high）：卡片复用后 onDismiss 链会叠加，旧闭包不能取消新一轮的 asrJob。 */
    private var asrRunToken: Any? = null

    /**
     * ASR 测试主流程：要权限 → 交给 AsrClient。
     *
     * 这里只剩「要权限」和「按模式分派」两件事。录音生命周期、
     * 收尾顺序、异常归类都在 AsrClient 里，调用方不再各写一套
     * Thread + postToUi + postDelayed。
     */
    private fun startAsrTest(
        provider: ProviderStore.Provider,
        live: Boolean = false,
        // 从入口页（菜单 / 结果页「重测」）换页进来时传那张卡（#1097）。
        into: ComposeCodaSheet? = null,
        onFormFailure: ((Int) -> Unit)? = null,
    ) {
        if (asrJob?.isActive == true) {
            reportAsrFailure(provider, into, onFormFailure, R.string.provider_test_busy)
            return
        }
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            pendingAsrTest = provider
            pendingAsrLive = live
            // 权限弹窗期间卡片仍开着：记下来，返回后接着在同一张卡里换页（#1097）。
            pendingAsrSheet = into
            pendingAsrFailure = onFormFailure
            requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), REQ_ASR_AUDIO)
            return
        }
        val model = provider.models.firstOrNull().orEmpty()
        if (live && !asrClient.supportsStreaming(provider)) {
            showAsrResult(
                provider,
                model,
                AsrTester.Result.Fail("这个供应商不支持实时识别，请用「录完再识别」"),
                into = into,
            )
            return
        }
        if (live) startLiveAsr(provider, into) else startOnceAsr(provider, model, into, onFormFailure)
    }

    /** 不显示服务端返回或异常原文；仍在编辑时回到表单，不在浮层背后发提示。 */
    private fun reportAsrFailure(
        provider: ProviderStore.Provider,
        sheet: ComposeCodaSheet?,
        onFormFailure: ((Int) -> Unit)?,
        message: Int,
    ) {
        when {
            sheet?.canReceiveResults != true -> snack(getString(message))
            onFormFailure != null -> onFormFailure(message)
            else -> showAsrResult(provider, provider.models.firstOrNull().orEmpty(), AsrTester.Result.Fail(getString(message)), sheet)
        }
    }

    /** 一次性模式：录成 wav，停止后上传或推流。 */
    private fun startOnceAsr(
        provider: ProviderStore.Provider,
        model: String,
        into: ComposeCodaSheet? = null,
        onFormFailure: ((Int) -> Unit)? = null,
    ) {
        // 传进来的卡已被关掉时不能依赖 navigate（空操作），改新开一张（与旧 CodaSheet 同口径）。
        val showIn = into?.takeIf { it.isShowing }
        val sheet = showIn ?: ComposeCodaSheet(this)
        // 用信号控制「什么时候停」，而不是让 UI 直接碰录音器。
        val stop = kotlinx.coroutines.CompletableDeferred<Unit>()
        // 这一轮的身份标记：卡片复用后 onDismiss 链会叠加，旧闭包不能拿共享 asrJob 去取消新一轮（OCR high）。
        val runToken = Any()
        asrRunToken = runToken
        // 用意图标记区分「停止并识别」与「其它关闭」：前者要留着任务去上传，
        // 只看 isActive 会把它一起取消掉。
        var keepIdentifying = false
        val recordPage: ComposeCodaSheet.() -> Unit = {
            title("录完再识别")
            subtitle(asrClient.describe(provider))
            content {
                SettingsSheetText(
                    text = "正在录音…说一句话后点「停止并识别」",
                    color = MaterialTheme.colorScheme.onSurface,
                    fontSize = 14.sp,
                    modifier = Modifier.padding(vertical = 8.dp),
                )
            }
            secondaryAction("取消") { s ->
                s.dismiss()
                stop.complete(Unit)
                asrJob?.cancel()
                asrJob = null
            }
            primaryAction("停止并识别") { s ->
                keepIdentifying = true
                // 停止录音但不取消任务：让 transcribe 拿着已录到的音频去识别。
                stop.complete(Unit)
                // 录音页 → 识别中：同一张卡片换页，不再关掉等结果页重新升上来（#1097）。
                s.navigate {
                    title("正在识别")
                    subtitle(asrClient.describe(provider))
                    content {
                        SettingsSheetText(
                            text = "已录完，正在上传并识别…",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontSize = 14.sp,
                            modifier = Modifier.padding(vertical = 8.dp),
                        )
                    }
                    secondaryAction("取消") {
                        it.dismiss()
                        asrJob?.cancel()
                        asrJob = null
                    }
                }
            }
            onDismiss {
                // 幂等：complete 对已完成的 Deferred 返回 false，cancel 对已结束的 Job 是空操作。
                // 只对属于自己这一轮的回调生效：卡片被复用后 onDismiss 链叠加，
                // 旧闭包不能拿共享 asrJob 字段取消新一轮的识别任务（OCR high）。
                if (!keepIdentifying && asrRunToken === runToken && asrJob?.isActive == true) {
                    stop.complete(Unit)
                    asrJob?.cancel()
                    asrJob = null
                }
            }
        }
        if (showIn != null) {
            showIn.navigate(recordPage)
        } else {
            sheet.recordPage()
            sheet.show()
        }
        asrJob =
            asrScope.launch {
                // 先记住自己这个 Job（OCR low #829）：无条件置 null 会把用户刚发起的
                // 新一轮录音的引用抹掉，之后 onDismiss 再也取消不到正在跑的那次。
                val self = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]
                val result =
                    asrClient.transcribe(
                        provider = provider,
                        model = model,
                        stopSignal = stop,
                    )
                // 任务结束就清掉引用，否则 isActive 残留会拦住下一次录音（#607）。
                if (asrJob === self) asrJob = null
                if (isFinishing || isDestroyed) return@launch
                // 结果页复用同一张卡片（「正在识别」→ 结果），卡片全程不关（#1097）。
                if (result is AsrTester.Result.Fail) {
                    reportAsrFailure(provider, sheet, onFormFailure, R.string.provider_test_failed)
                } else {
                    showAsrResult(provider, model, result, into = sheet)
                }
            }
    }

    /** 实时模式：边说边出字。collect 这个 Flow 就是「开始」，取消就是「停止」。 */
    private fun startLiveAsr(
        provider: ProviderStore.Provider,
        into: ComposeCodaSheet? = null,
    ) {
        val model = provider.models.firstOrNull().orEmpty()
        // 同 startOnceAsr：传进来的卡已被关掉时改新开一张。
        val showIn = into?.takeIf { it.isShowing }
        val sheet = showIn ?: ComposeCodaSheet(this)
        // 与一次性模式同一套身份标记：卡片复用后 onDismiss 链会叠加，旧闭包不能拿共享
        // asrJob 字段去取消新一轮的识别任务（OCR high）。
        val runToken = Any()
        asrRunToken = runToken
        val liveText = mutableStateOf("")
        val statusText = mutableStateOf("正在连接…")
        val livePage: ComposeCodaSheet.() -> Unit = {
            title("实时识别")
            subtitle(asrClient.describe(provider))
            content {
                SettingsSheetText(
                    text = liveText.value,
                    color = MaterialTheme.colorScheme.onSurface,
                    fontSize = 16.sp,
                    modifier = Modifier.padding(vertical = 8.dp),
                )
                SettingsSheetText(text = statusText.value, fontSize = 12.sp)
            }
            secondaryAction("取消") { s ->
                s.dismiss()
                asrJob?.cancel()
                asrJob = null
            }
            primaryAction("结束") { s ->
                s.dismiss()
                // 取消 collect 即让 Flow 走 awaitClose，那里会收录音、关会话。
                asrJob?.cancel()
                asrJob = null
            }
            // 返回键 / 点卡片外区域同样要停：否则实时会话与麦克风会一直挂着（#607）。
            onDismiss {
                // 只对属于自己这一轮的任务生效（OCR high）：旧页面的 onDismiss 闭包不能取消新一轮。
                if (asrRunToken === runToken && asrJob?.isActive == true) {
                    asrJob?.cancel()
                    asrJob = null
                }
            }
        }
        if (showIn != null) {
            showIn.navigate(livePage)
        } else {
            sheet.livePage()
            sheet.show()
        }
        asrJob =
            asrScope.launch {
                // 已定稿的文本。中间结果每次都覆盖「最后一句」，不追加。
                val settled = StringBuilder()
                try {
                    asrClient.transcribeStream(provider).collect { chunk ->
                        statusText.value = "正在录音…说完点「结束」"
                        liveText.value =
                            if (chunk.isFinal) {
                                settled.append(chunk.text)
                                settled.toString()
                            } else {
                                // 中间结果接在已定稿内容之后覆盖显示。
                                settled.toString() + chunk.text
                            }
                    }
                } catch (_: kotlinx.coroutines.CancellationException) {
                    // 用户主动结束，不是错误。
                    AppLog.i("AsrUi", "实时识别由用户结束，已定稿 ${settled.length} 字")
                } catch (e: Throwable) {
                    AppLog.i("AsrUi", "实时识别出错：${e.javaClass.simpleName}")
                    if (!isFinishing && !isDestroyed) {
                        showAsrResult(
                            provider,
                            model,
                            AsrTester.Result.Fail(getString(R.string.provider_test_failed)),
                            into = sheet,
                        )
                    }
                }
            }
    }

    /** 把测试结果摊开显示：成功给文本，失败给具体原因。 */
    private fun showAsrResult(
        provider: ProviderStore.Provider,
        model: String,
        result: AsrTester.Result,
        into: ComposeCodaSheet? = null,
    ) {
        if (into?.canReceiveResults == false && result is AsrTester.Result.Fail) {
            snack(getString(R.string.provider_test_failed))
            return
        }
        val body: String
        val meta: String
        when (result) {
            is AsrTester.Result.Ok -> {
                body = result.text
                meta = "耗时 ${result.elapsedMs} ms · 端点 ${AsrTester.endpoint(provider.baseUrl)}"
            }

            is AsrTester.Result.Fail -> {
                body = result.reason
                meta = ""
            }
        }
        val resultPage: ComposeCodaSheet.() -> Unit = {
            title(if (result is AsrTester.Result.Ok) "识别成功" else "测试失败")
            subtitle("${provider.name} · ${model.ifEmpty { "未填模型" }}")
            content {
                SelectionContainer {
                    SettingsSheetText(
                        text = body,
                        color = MaterialTheme.colorScheme.onSurface,
                        fontSize = 14.sp,
                        modifier = Modifier.padding(vertical = 8.dp),
                    )
                }
                if (meta.isNotEmpty()) SettingsSheetText(text = meta, fontSize = 12.sp)
            }
            primaryAction("知道了") { it.dismiss() }
            if (result is AsrTester.Result.Ok) {
                secondaryAction("重测") { s ->
                    // 结果页 → 录音页还是同一张卡片（#1097）。
                    startAsrTest(provider, into = s)
                }
            }
        }
        // 卡片在「正在识别」期间被用户关掉了的话（navigate 对已关的卡是空操作），
        // 照 runChatImport 的兜底新开一张把结果交代清楚，别把识别结果丢了。
        if (into != null && into.isShowing) {
            into.navigate(resultPage)
        } else {
            val fresh = ComposeCodaSheet(this)
            fresh.resultPage()
            fresh.show()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_ASR_AUDIO) return
        val target = pendingAsrTest
        pendingAsrTest = null
        if (target == null) return
        val granted =
            grantResults.isNotEmpty() &&
                grantResults[0] == android.content.pm.PackageManager.PERMISSION_GRANTED
        val into = pendingAsrSheet
        pendingAsrSheet = null
        val onFormFailure = pendingAsrFailure
        pendingAsrFailure = null
        if (granted) {
            // 授权期间已关闭，不能在用户离开后启动录音。
            if (into?.canReceiveResults != false) startAsrTest(target, pendingAsrLive, into, onFormFailure)
        } else {
            reportAsrFailure(target, into, onFormFailure, R.string.provider_test_permission)
        }
    }

    /** 保存后的统一步骤：防抖合并连续保存，随后重启核心使配置生效。 */
    private fun applyProviderChange() {
        renderPage()
        val debouncing = pendingProviderRestart != null
        pendingProviderRestart?.let { providerRestartHandler.removeCallbacks(it) }
        val job =
            Runnable {
                pendingProviderRestart = null
                ZController.get(this).restartCore { ok, msg ->
                    snack(if (ok) "已保存，核心已重启；返回后可在模型面板选择新模型" else "核心重启失败: $msg")
                }
            }
        pendingProviderRestart = job
        providerRestartHandler.postDelayed(job, 700)
        if (!debouncing) snack("已保存，正在应用新配置…")
    }

    private fun confirmDeleteProvider(
        p: ProviderStore.Provider,
        into: ComposeCodaSheet? = null,
    ) {
        sheetConfirm("删除供应商", "确定删除「${p.name}」及其全部模型配置？", "删除", into = into) {
            val list = ProviderStore.load(this)
            list.removeAll { it.id == p.id }
            ProviderStore.save(this, list)
            // 写盘后作废快照，否则页面会继续显示旧列表（#615）。
            SettingsData.invalidateSnapshots(SnapshotKeys.PROVIDERS)
            applyProviderChange()
        }
    }

    /** 子智能体 / 技能 / 命令 的编辑对话框（与设置系统其它对话框同套组件）。 */
    private fun editAsset(
        kind: AgentAssets.Kind,
        item: AgentAssets.Item?,
    ) {
        val name = mutableStateOf(item?.name ?: "")
        val desc = mutableStateOf(item?.description ?: "")
        val body = mutableStateOf(item?.body ?: "")
        val sheet =
            ComposeCodaSheet(this)
                .title(if (item == null) "新建${kind.label}" else "编辑${kind.label}")
                .secondaryAction("取消") { it.dismiss() }
        if (item != null) {
            sheet.headerAction("删除") { s ->
                s.dismiss()
                val removed = AgentAssets.delete(this, kind, item.path)
                if (kind == AgentAssets.Kind.COMMAND) {
                    ZController.get(this).refreshWorkspacePresentation(null)
                }
                snack(if (removed) "已删除" else "删除失败：路径不在资产目录内")
                SettingsData.invalidateSnapshots(SnapshotKeys.ASSETS_PREFIX)
                renderPage()
            }
        }
        sheet.content {
            SettingsSheetField(
                value = name.value,
                onValueChange = { name.value = it },
                placeholder = "名称，仅字母、数字、- 与 _",
                enabled = item == null,
            )
            SettingsSheetField(
                value = desc.value,
                onValueChange = { desc.value = it },
                placeholder = "描述",
            )
            SettingsSheetField(
                value = body.value,
                onValueChange = { body.value = it },
                placeholder = "正文，支持 Markdown",
                singleLine = false,
                minLines = 6,
            )
        }
        sheet.primaryAction("保存") { s ->
            val err =
                AgentAssets.save(
                    this,
                    kind,
                    name.value.trim(),
                    desc.value.trim(),
                    body.value,
                    item?.path,
                )
            if (err != null) {
                snack(err)
            } else {
                if (kind == AgentAssets.Kind.COMMAND) {
                    ZController.get(this).refreshWorkspacePresentation(null)
                }
                snack("已保存；新建会话后生效")
                // 资产写盘后作废对应快照，否则列表还是旧的（#615）。
                SettingsData.invalidateSnapshots(SnapshotKeys.ASSETS_PREFIX)
                s.dismiss()
                renderPage()
            }
        }
        sheet.show()
    }

    // ------------------------------------------------------------ 定时任务管理

    /** 定时任务管理：查看详情，可启停或删除。 */
    private fun automationDialog(id: String) {
        runAutomation {
            val row = AutomationStore(applicationContext).getRow(id)
            runOnUiThread {
                if (!isFinishing && !isDestroyed) showAutomationDialog(id, row)
            }
        }
    }

    private fun runAutomation(work: () -> Unit) {
        if (!BackupTransaction.submitAutomation(work = work)) snack("暂时无法操作任务，请稍后再试")
    }

    private fun showAutomationDialog(id: String, row: org.json.JSONObject?) {
        if (row == null) {
            snack("任务不存在，可能已被删除")
            renderPage()
            return
        }
        val title = row.optString("title").ifEmpty { "（未命名任务）" }
        val enabled = row.optLong("enabled", 0L) != 0L
        val runCount = row.optLong("run_count", 0L)
        val detail =
            buildString {
                append("计划：").append(row.optString("cron_expr")).append('\n')
                append("提示词：").append(row.optString("prompt").take(160)).append('\n')
                if (!row.isNull("next_run_at")) {
                    append("下次运行：").append(CodaExtras.formatTs(row.optLong("next_run_at"))).append('\n')
                }
                if (!row.isNull("last_error")) {
                    append("上次错误：").append(row.optString("last_error").take(120))
                }
            }
        val sheet =
            ComposeCodaSheet(this)
                .title(title)
                .subtitle(
                    (if (enabled) "启用中" else "已停用") + " · 已运行 $runCount 次",
                )
        sheet.content {
            SettingsSheetText(
                text = detail,
                color = MaterialTheme.colorScheme.onSurface,
                fontSize = 14.sp,
                modifier = Modifier.padding(top = 10.dp, bottom = 4.dp),
            )
        }
        sheet.secondaryAction("关闭") { it.dismiss() }
        sheet.primaryAction(if (enabled) "停用" else "启用") { s ->
            s.dismiss()
            toggleAutomation(id, !enabled)
        }
        sheet.headerAction("删除") { s ->
            // 就地换页到确认页，复用标准卡片切换动画。
            confirmDeleteAutomation(id, title, into = s)
        }
        sheet.show()
    }

    private fun toggleAutomation(
        id: String,
        enable: Boolean,
    ) {
        runAutomation {
            val store = AutomationStore(applicationContext)
            val row = store.getRow(id)
            val next: Long? =
                if (enable && row != null) {
                    val rule =
                        AutomationSchedule.parseRule(
                            row.optString("schedule_rule").takeIf { it != "null" },
                        )
                    AutomationSchedule.computeNext(
                        row.optString("cron_expr"),
                        rule,
                        System.currentTimeMillis(),
                    )
                } else {
                    null
                }
            val ok = store.setEnabled(id, enable, next, System.currentTimeMillis())
            runOnUiThread {
                snack(if (ok) (if (enable) "已启用" else "已停用") else "操作失败")
                // 写后必须作废快照（OCR #820）：否则 5s TTL 内页面仍渲染旧状态。
                if (ok) SettingsData.invalidateSnapshots(SnapshotKeys.AUTOMATIONS)
                renderPage()
            }
        }
    }

    private fun confirmDeleteAutomation(
        id: String,
        title: String,
        into: ComposeCodaSheet? = null,
    ) {
        sheetConfirm("删除任务", "确定删除「$title」？此操作不可恢复。", "删除", into = into) {
            runAutomation {
                val ok = AutomationStore(applicationContext).delete(id)
                runOnUiThread {
                    snack(if (ok) "已删除" else "删除失败")
                    if (ok) SettingsData.invalidateSnapshots(SnapshotKeys.AUTOMATIONS)
                    renderPage()
                }
            }
        }
    }

    // ------------------------------------------------------------ 手机控制

    /**
     * 手机控制首次开启前的一次性说明（#1115）。
     *
     * 原来「读取屏幕、点击、输入、滑动」这串能力说明常驻在开关副标题里，
     * 与开关说的是同一件事。删掉之后真正需要用户知道的只剩一句：
     * 开启后 Agent 能读屏并操作界面。其余（回环访问、令牌、默认关闭）
     * 属实现细节，审查时判定没必要在卡片上再讲一遍。
     * 勾「不再提示」后不再出现——启用成功时记住；取消/点外部时也记住（那是
     * 对卡片的明确选择）。但启用**失败**时不留标记：开关没达成，安全说明还没
     * 真正生效过，下次再点还应看到它。取消本身不会静默改开关状态。
     */
    private fun showPhoneControlNotice() {
        val dontAskAgain = mutableStateOf(false)
        var applied = false
        ComposeCodaSheet(this)
            .compact()
            .title("启用手机控制之前")
            .content {
                SettingsSheetBody("开启后，Agent 可以在对话中读取屏幕内容并执行点击、输入、滑动、截图。")
                SettingsSheetCheckbox(
                    label = "不再提示",
                    checked = dontAskAgain.value,
                    onCheckedChange = { dontAskAgain.value = it },
                )
            }.secondaryAction("取消") { sheet -> sheet.dismiss() }
            .primaryAction("启用") { sheet ->
                // 退出动画期间按钮仍可点（视图要到 finishExit 才移除）：
                // 双击会跑两遍 applyPhoneControl，重复 snack 与两次重启内核。
                if (applied) return@primaryAction
                applied = true
                sheet.dismiss()
                applyPhoneControl(true)
                // 只有真的启用成功才算「说过并采纳了」：applyPhoneControl 失败时
                // 开关没达成，用户会再点一次，那时卡片还得在（OCR #1127）。
                if (dontAskAgain.value && PhoneControl.isEnabled(this)) {
                    store.phoneControlNoticeDismissed = true
                }
            }.onDismiss {
                // 勾了「不再提示」却没有选择启用（取消 / 点外部 / 返回）：那是用户
                // 对这张卡片的明确选择，与「是否现在启用」是两件事，照样记住。
                if (dontAskAgain.value && !applied) store.phoneControlNoticeDismissed = true
                // 没有真的开启：开关已经被拨开，把它拉回真实状态。
                if (!applied) renderPage()
            }.show()
    }

    /** 手机控制开关：启停本地 MCP 服务器、同步内核配置，并重启核心使配置生效。 */
    private fun applyPhoneControl(enable: Boolean) {
        val err = PhoneControl.applyEnabled(this, enable)
        // OCR #819：开关是否达成以持久化状态为准；配置同步失败只是附加警告，
        // 停用已生效时仍要重启核心，不能当成整体失败回滚界面。
        if (PhoneControl.isEnabled(this) != enable) {
            snack(err ?: "切换失败")
            renderPage()
            return
        }
        if (err != null) snack(err)
        if (enable) {
            snack("已启用手机控制；正在重启核心使配置生效")
            ZController.get(this).restartCore { ok, msg ->
                runOnUiThread {
                    snack(if (ok) "核心已重启，手机控制工具已就绪" else "核心重启失败: $msg")
                    renderPage()
                }
            }
        } else {
            snack("已停用手机控制")
            ZController.get(this).restartCore { _, _ -> runOnUiThread { renderPage() } }
        }
    }

    // ------------------------------------------------------------ 钩子管理

    /** 钩子详情：显示命令与信任状态，可信任或删除工作区源条目。 */
    private fun hookDialog(digestPrefix: String) {
        val ctrl = ZController.get(this)
        val home = File(filesDir, "home")
        val wp = ctrl.workspacePath()
        val snap = HooksCore.discover(wp, home)
        val entry =
            snap.entries.firstOrNull { it.declarationDigest.startsWith(digestPrefix) }
                ?: snap.userEntries.firstOrNull { it.declarationDigest.startsWith(digestPrefix) }
        if (entry == null) {
            snack("钩子已变化，请刷新后重试")
            renderPage()
            return
        }
        val isProject = snap.entries.any { it.declarationDigest == entry.declarationDigest }
        val trusted = HooksCore.readTrustedDigests(wp, home).contains(entry.declarationDigest)
        val detail =
            buildString {
                append("事件：").append(HooksCore.EVENT_LABELS[entry.event] ?: entry.event).append('\n')
                if (entry.matcher != null) append("匹配：").append(entry.matcher).append('\n')
                append("类型：").append(if (entry.hook.optString("type") == "process") "进程" else "命令").append('\n')
                append("命令：").append(entry.command.take(300)).append('\n')
                append("来源：").append(entry.source.relPath).append('\n')
                append("信任：").append(
                    when {
                        !isProject -> "用户级，不可在此信任"
                        trusted -> "已信任"
                        else -> "未信任，运行时不会执行"
                    },
                )
            }
        val sheet =
            ComposeCodaSheet(this)
                .title(entry.event)
        sheet.content {
            SettingsSheetText(
                text = detail,
                color = MaterialTheme.colorScheme.onSurface,
                fontSize = 14.sp,
                modifier = Modifier.padding(top = 10.dp, bottom = 4.dp),
            )
        }
        sheet.secondaryAction("关闭") { it.dismiss() }
        val bundle = snap.bundleDigest
        if (isProject && !trusted && bundle != null) {
            sheet.primaryAction("信任") { s ->
                s.dismiss()
                grantHook(ctrl, wp, bundle, entry.declarationDigest)
            }
        }
        if (isProject && entry.source.editable) {
            sheet.headerAction("删除") { s ->
                s.dismiss()
                val err =
                    HooksCore.removeHook(
                        snap,
                        entry.source.canonicalPath,
                        entry.event,
                        entry.matcherIndex,
                        entry.hookIndex,
                    )
                snack(err ?: "已删除")
                // 写后作废快照（OCR #820）：否则 TTL 内列表仍显示已删钩子。
                if (err == null) SettingsData.invalidateSnapshots(SnapshotKeys.HOOKS)
                renderPage()
            }
        }
        sheet.show()
    }

    private fun grantHook(
        ctrl: ZController,
        wp: String,
        bundleDigest: String,
        declarationDigest: String,
    ) {
        HooksCore.grant(ctrl.runtime, wp, bundleDigest, declarationDigest) { ok, reason ->
            runOnUiThread {
                snack(
                    if (ok) {
                        "已授予信任"
                    } else {
                        "未授予: ${reason ?: "未知原因"}，可尝试重新打开本页后重试"
                    },
                )
                if (ok) SettingsData.invalidateSnapshots(SnapshotKeys.HOOKS)
                renderPage()
            }
        }
    }

    /** 新建钩子：先选事件，再填命令。两步在同一张卡片里换页（#1097）。 */
    private fun addHookDialog() {
        val eventNames = HooksCore.EVENT_NAMES.toTypedArray()
        val labels = eventNames.map { "${HooksCore.EVENT_LABELS[it] ?: it}（$it）" }
        sheetPickList(
            "选择事件",
            labels,
            -1,
            afterPick = { sheet, which -> addHookInputDialog(eventNames[which], into = sheet) },
        )
    }

    private fun addHookInputDialog(
        event: String,
        into: ComposeCodaSheet? = null,
    ) {
        val matcherInput = mutableStateOf("")
        val commandInput = mutableStateOf("")
        val timeoutInput = mutableStateOf("")
        val timeoutError = mutableStateOf<Int?>(null)
        val sheet = into ?: ComposeCodaSheet(this)
        val formPage: ComposeCodaSheet.() -> Unit = {
            title("添加钩子 · $event")
            secondaryAction("取消") { it.dismiss() }
            content {
                SettingsSheetField(
                    value = matcherInput.value,
                    onValueChange = { matcherInput.value = it },
                    placeholder = "匹配条件，可选，如工具名前缀",
                )
                SettingsSheetField(
                    value = commandInput.value,
                    onValueChange = { commandInput.value = it },
                    placeholder = "命令，如 echo hook-ok",
                    singleLine = false,
                    minLines = 2,
                )
                SettingsSheetField(
                    value = timeoutInput.value,
                    onValueChange = {
                        timeoutInput.value = it
                        timeoutError.value = null
                    },
                    errorText = timeoutError.value?.let { stringResource(R.string.settings_positive_timeout) },
                    focusRequest = timeoutError.value,
                    placeholder = "超时毫秒，可选，默认 60000",
                    keyboardType = KeyboardType.Number,
                )
            }
            // 主按钮必须写在这一页的描述里：navigate 会把上一页的按钮字段清空再跑
            // 这段 block，放在 navigate 之后设会被随后的重建抹掉。
            primaryAction("保存") { s ->
                val matcher =
                    matcherInput.value
                        .trim()
                        .takeIf { it.isNotEmpty() }
                val command = commandInput.value.trim()
                val rawTimeout = timeoutInput.value.trim()
                val timeout = rawTimeout.toLongOrNull()
                if (rawTimeout.isNotEmpty() && (timeout == null || timeout <= 0)) {
                    timeoutError.value = (timeoutError.value ?: 0) + 1
                    return@primaryAction
                }
                val err =
                    HooksCore.addHook(
                        ZController.get(this@SettingsDetailActivity).workspacePath(),
                        event,
                        matcher,
                        command,
                        timeout,
                    )
                snack(err ?: "已保存；未信任的钩子需要在本页授予信任后才会执行")
                s.dismiss()
                if (err == null) SettingsData.invalidateSnapshots(SnapshotKeys.HOOKS)
                renderPage()
            }
        }
        if (into != null) {
            // 事件选择页 → 填命令页：同一张卡片换页，不关卡片再开一张（#1097）。
            into.navigate(formPage)
        } else {
            sheet.formPage()
            sheet.show()
        }
    }

    // ------------------------------------------------------------ 系统页操作

    private fun clearTmp() {
        Bg.run {
            val tmp = File(filesDir, "tmp")
            var freed = 0L
            var count = 0

            fun wipe(f: File) {
                if (f.isDirectory) {
                    f.listFiles()?.forEach { wipe(it) }
                } else {
                    freed += f.length()
                    if (f.delete()) count++
                }
            }
            tmp.listFiles()?.forEach { wipe(it) }
            val mb = freed / (1024.0 * 1024.0)
            runOnUiThread {
                snack(String.format(java.util.Locale.US, "已清理 %d 个文件，释放 %.1f MB", count, mb))
            }
        }
    }

    private fun copyLogsPath() {
        val path =
            try {
                val ext = getExternalMediaDirs()
                if (ext != null && ext.isNotEmpty() && ext[0] != null) {
                    File(ext[0], "logs").absolutePath
                } else {
                    File(filesDir, "run-logs").absolutePath
                }
            } catch (_: Throwable) {
                File(filesDir, "run-logs").absolutePath
            }
        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("coda-logs", path))
        snack("已复制日志目录路径：$path")
    }

    private fun showLicense() {
        ComposeCodaSheet(this)
            .compact()
            .title("开源许可")
            .content {
                SettingsSheetText(
                    text =
                        "Coda 以 AGPL-3.0 许可证发布。\n\n" +
                            "内置运行时内核来自 zCode 开源项目，遵循 Apache-2.0 许可，版权归其各自作者所有；" +
                            "再分发时保留上游许可与声明。\n\n" +
                            "完整许可证文本见项目仓库 LICENSE 文件。",
                    color = MaterialTheme.colorScheme.onSurface,
                    fontSize = 14.sp,
                    modifier = Modifier.padding(top = 8.dp, bottom = 4.dp),
                )
            }.primaryAction("关闭") { it.dismiss() }
            .show()
    }

    private fun openUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (e: Throwable) {
            snack("无法打开链接: $e")
        }
    }

    private fun parseAssetKind(name: String): AgentAssets.Kind? =
        when (name) {
            AgentAssets.Kind.SUBAGENT.name -> AgentAssets.Kind.SUBAGENT
            AgentAssets.Kind.COMMAND.name -> AgentAssets.Kind.COMMAND
            AgentAssets.Kind.SKILL.name -> AgentAssets.Kind.SKILL
            else -> null
        }

    /** 使用统计的时间范围：近 7 日 / 近 30 日 / 全部。 */
    private fun pickUsageRange() {
        val labels = listOf("近 7 日", "近 30 日", "全部时间")
        val values = arrayOf("7d", "30d", "all")
        val current = values.indexOf(usageRange()).coerceAtLeast(0)
        sheetPickList("统计范围", labels, current) { which ->
            getSharedPreferences("zcode_bridge", MODE_PRIVATE)
                .edit()
                .putString("usage_range", values[which])
                .apply()
            extrasCache.remove("usage")
            renderPage()
        }
    }

    /** Coda Bot 分区的行点击。 */
    private fun handleCodaBotKey(key: String) {
        val profile =
            com.coda.mobileui.personal.CodaBotStore
                .profile(this)
        when (key) {
            "coda_bot_avatar_pick" -> {
                codaBotAvatarLauncher.launch(arrayOf("image/*"))
            }

            "coda_bot_avatar_clear" -> {
                com.coda.mobileui.personal.CodaBotStore
                    .setAvatar(this, profile.avatarSkinId)
                renderPage()
            }

            "coda_bot_name" -> {
                codaBotTextSheet("显示名称", "聊天页与聊天记录里显示的名字", profile.name, multiline = false) {
                    profile.name = it
                    com.coda.mobileui.personal.CodaBotStore
                        .saveProfile(this, profile)
                    renderPage()
                }
            }

            "coda_bot_persona_edit" -> {
                codaBotTextSheet("人设", "描述它是谁、性格如何、如何和你说话", profile.persona, multiline = true) {
                    profile.persona = it
                    com.coda.mobileui.personal.CodaBotStore
                        .saveProfile(this, profile)
                    renderPage()
                }
            }

            "coda_bot_reply_style" -> {
                codaBotTextSheet(
                    "回复口吻",
                    "Bot 平时说话的风格；留空沿用内核默认",
                    profile.replyStyle,
                    multiline = true,
                ) {
                    profile.replyStyle = it
                    com.coda.mobileui.personal.CodaBotStore
                        .saveProfile(this, profile)
                    renderPage()
                }
            }

            "coda_bot_context_size" -> {
                // 条数范围写成常量再拼进文案，避免以后改范围时UI文案和夹紧逻辑对不上。
                val sizingMin = com.coda.mobileui.personal.CodaBotContextSize.MIN
                val sizingMax = com.coda.mobileui.personal.CodaBotContextSize.MAX
                codaBotNumberSheet(
                    "上下文条数",
                    "回复时参考的最近消息数量（$sizingMin–$sizingMax）",
                    profile.privateContextSize,
                    min = sizingMin,
                    max = sizingMax,
                ) { value ->
                    // 范围已在卡片保存回调里校验过，这里直接赋值；
                    // 落盘的兜底夹紧在 saveProfile 里，不在 UI 再夹一遍。
                    profile.privateContextSize = value
                    com.coda.mobileui.personal.CodaBotStore
                        .saveProfile(this, profile)
                    renderPage()
                }
            }

            "coda_bot_persona_reset" -> {
                sheetConfirm("恢复默认人设？", "当前人设会被内置描述替换", "恢复") {
                    profile.persona =
                        com.coda.mobileui.personal
                            .CodaBotProfile()
                            .persona
                    com.coda.mobileui.personal.CodaBotStore
                        .saveProfile(this, profile)
                    renderPage()
                }
            }

            "coda_bot_prompt_edit" -> {
                codaBotTextSheet("系统提示词", "与人设一起注入规划与回复模型", profile.systemPrompt, multiline = true) {
                    profile.systemPrompt = it
                    com.coda.mobileui.personal.CodaBotStore
                        .saveProfile(this, profile)
                    renderPage()
                }
            }

            "coda_bot_user_name" -> {
                codaBotTextSheet("你的称呼", "Bot 在对话里怎么称呼你", profile.userName, multiline = false) {
                    profile.userName = it
                    com.coda.mobileui.personal.CodaBotStore
                        .saveProfile(this, profile)
                    renderPage()
                }
            }

            "coda_bot_user_about" -> {
                codaBotTextSheet("关于你", "偏好、习惯和重要背景，会注入对话", profile.userAbout, multiline = true) {
                    profile.userAbout = it
                    com.coda.mobileui.personal.CodaBotStore
                        .saveProfile(this, profile)
                    renderPage()
                }
            }

            "coda_bot_planner" -> {
                pickCodaBotModel(planner = true)
            }

            "coda_bot_reply" -> {
                pickCodaBotModel(planner = false)
            }

            "coda_bot_open_providers" -> {
                pushPage(PAGE_PROVIDERS)
            }

            "coda_bot_export" -> {
                exportCodaBotMessages()
            }

            "coda_bot_clear" -> {
                // 内核侧的会话与记忆库还没有 clear 接口（#29），这里只删本机显示。
                // 文案必须说清楚，否则用户以为模型也忘了，下一条回复却还在引用旧内容。
                sheetConfirm(
                    "清除聊天记录？",
                    "只清除本机显示的聊天记录，不影响 Coding Agent。\n\n注意：模型侧的上下文与记忆仍保留，之后的回复可能仍会提到之前的内容。",
                    "清除本机记录",
                ) {
                    com.coda.mobileui.personal.CodaBotStore
                        .clearMessages(this)
                    snack("已清除本机记录；模型仍保留上下文")
                    renderPage()
                }
            }
        }
    }

    /** 标准半屏输入卡：Coda Bot 的文字类设置都走这里。 */
    private fun codaBotTextSheet(
        title: String,
        subtitle: String,
        initial: String,
        multiline: Boolean,
        onSave: (String) -> Unit,
    ) {
        val input = mutableStateOf(initial)
        ComposeCodaSheet(this)
            .compact()
            .title(title)
            .subtitle(subtitle)
            .content {
                SettingsSheetField(
                    value = input.value,
                    onValueChange = { input.value = it },
                    singleLine = !multiline,
                    minLines = if (multiline) 4 else 1,
                    modifier = Modifier.padding(top = 10.dp),
                )
            }.secondaryAction("取消") { it.dismiss() }
            .primaryAction("保存") { sheet ->
                sheet.dismiss()
                onSave(input.value.trim())
            }.show()
    }

    /** 数字类设置卡：与文字卡同一套半屏样式，只收整数。 */
    private fun codaBotNumberSheet(
        title: String,
        subtitle: String,
        initial: Int,
        min: Int,
        max: Int,
        onSave: (Int) -> Unit,
    ) {
        val input = mutableStateOf(initial.toString())
        // 校验文案必须画在卡片里：snack 挂在页面底部，卡片是追加到 decor 的独立一层，
        // 底部提示会被不透明面板整个压住（OCR 2 轮）。
        val error = mutableStateOf<String?>(null)
        ComposeCodaSheet(this)
            .compact()
            .title(title)
            .subtitle(subtitle)
            .content {
                SettingsSheetField(
                    value = input.value,
                    onValueChange = {
                        input.value = it
                        error.value = null
                    },
                    keyboardType = KeyboardType.Number,
                    modifier = Modifier.padding(top = 10.dp),
                )
                error.value?.let { message ->
                    SettingsSheetError(text = message, modifier = Modifier.padding(top = 6.dp))
                }
            }.secondaryAction("取消") { it.dismiss() }
            .primaryAction("保存") { sheet ->
                // 空输入和纯数字但越界分开报，否则用户不知道是没填还是填错了；
                // 越界在卡片内挡住并保留卡片，不关掉后悄悄夹紧——那样用户看不出值被改过。
                val raw =
                    input.value
                        .trim()
                if (raw.isEmpty()) {
                    error.value = "请输入数字"
                    return@primaryAction
                }
                // 用 Long 解析：超出 Int 范围的纯数字串（如 99999999999）也是数字，
                // 应该落到范围提示，而不是笼统的「无效数字」。
                val parsed = raw.toLongOrNull()
                if (parsed == null) {
                    error.value = "请输入有效数字"
                    return@primaryAction
                }
                if (parsed !in min.toLong()..max.toLong()) {
                    error.value = "请输入 $min–$max 之间的数字"
                    return@primaryAction
                }
                sheet.dismiss()
                onSave(parsed.toInt())
            }.show()
    }

    /** 选规划或回复模型：选项来自模型设置里的 LLM 供应商。 */
    private fun pickCodaBotModel(planner: Boolean) {
        val providers = ProviderStore.load(this).filter { it.kind == ProviderStore.ProviderKind.LLM }
        val options = mutableListOf<String>()
        val targets = mutableListOf<Pair<String, String>>()
        providers.forEach { provider ->
            provider.models.forEach { model ->
                options += "$model · ${provider.name}"
                targets += provider.id to model
            }
        }
        if (options.isEmpty()) {
            snack("还没有可用的 LLM 供应商，请先到模型设置添加")
            return
        }
        val profile =
            com.coda.mobileui.personal.CodaBotStore
                .profile(this)
        val currentProvider = if (planner) profile.plannerProviderId else profile.replyProviderId
        val currentModel = if (planner) profile.plannerModel else profile.replyModel
        val current = targets.indexOfFirst { it.first == currentProvider && it.second == currentModel }.coerceAtLeast(0)
        sheetPickList(if (planner) "规划模型" else "回复模型", options, current) { which ->
            val target = targets[which]
            val fresh =
                com.coda.mobileui.personal.CodaBotStore
                    .profile(this)
            if (planner) {
                fresh.plannerProviderId = target.first
                fresh.plannerModel = target.second
            } else {
                fresh.replyProviderId = target.first
                fresh.replyModel = target.second
            }
            com.coda.mobileui.personal.CodaBotStore
                .saveProfile(this, fresh)
            renderPage()
        }
    }

    private fun exportCodaBotMessages() {
        val text =
            com.coda.mobileui.personal.CodaBotStore
                .exportMessages(this)
        // Binder 事务上限约 1MB：历史很长时直接塞 EXTRA_TEXT 会抛
        // TransactionTooLargeException，而且崩在 startActivity 上很难归因。
        if (text.length <= 64 * 1024) {
            val intent =
                Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, text)
                }
            startActivity(Intent.createChooser(intent, "导出 Coda Bot 聊天记录"))
            return
        }
        val file = java.io.File(filesDir, "coda-bot-chat.txt")
        val written = runCatching { file.writeText(text) }.isSuccess
        if (!written) {
            snack("导出失败：无法写入临时文件")
            return
        }
        val uri =
            runCatching {
                androidx.core.content.FileProvider
                    .getUriForFile(this, "$packageName.workspacefiles", file)
            }.getOrNull()
        if (uri == null) {
            snack("导出失败：无法共享文件")
            return
        }
        val intent =
            Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        startActivity(Intent.createChooser(intent, "导出 Coda Bot 聊天记录"))
    }

    /** 底部提示：与旧 Snackbar 一致（长提示），连续调用时替换上一条而不是排队。 */
    private fun snack(
        text: String,
        short: Boolean = false,
    ) {
        if (isFinishing || isDestroyed) return
        snackbarHostState.currentSnackbarData?.dismiss()
        snackJob?.cancel()
        snackJob =
            pageScope.launch {
                snackbarHostState.showSnackbar(
                    message = text,
                    duration = if (short) SnackbarDuration.Short else SnackbarDuration.Long,
                )
            }
    }

    /** 一帧页面：导航代际（决定是否播切换动画）+ 页面内容。 */
    private data class PageFrame(
        val generation: Int,
        val page: SettingsPage,
    )

    companion object {
        /**
         * 导入已停核心，成功、失败和因旧点中止都要重启。必须在后台事务内先封住入口，
         * 再投递界面收尾；否则回调排队或延时期间，新任务可能写到一半就被 exit 杀掉。
         * 用主线程 Handler 而非 decorView：进度卡关闭、Activity 销毁也不能取消重启。
         */
        internal fun postBackupImportCompletion(
            importError: String?,
            relaunch: () -> Unit,
            report: () -> Unit,
        ) {
            val finish = BackupImportFlow.finish(runtimeStopped = true, importError = importError)
            if (finish is BackupImportFlow.Finish.Relaunch) BackupTransaction.markRelaunchPending()
            val main = Handler(Looper.getMainLooper())
            main.post {
                if (finish is BackupImportFlow.Finish.Relaunch) {
                    main.postDelayed({ relaunch() }, 900)
                    AppLog.i("SettingsDetail", "备份导入收尾：${finish.reason}")
                }
                report()
            }
        }

        const val EXTRA_PAGE = "extra_page"

        /** 旋转或小窗切换后要回到同一层，不能退回入口页。 */
        const val KEY_PAGE = "settings_page_key"

        /** 页内层级栈的序列化键（#612）。 */
        const val KEY_PAGE_TRAIL = "settings_page_trail"

        /**
         * 日志行的级别标记（#609）。
         *
         * Regex 不可变且线程安全，之前写在 keepLogLine 函数体里，
         * 2000 行日志就要编译 2000 次；提到这里全进程复用一份。
         */
        private val LEVEL_MARKER = Regex("""^\S+\s+\S+\s+([VDIWE])/""")

        /** 日志卡最多展示的行数（#611）。 */
        private const val LOG_TAIL_LINES = 2000

        /** 供应商二级页当前类别（LLM/ASR），配置变更后据此恢复。 */
        const val KEY_PROVIDER_KIND = "settings_provider_kind"
        const val KEY_BACKUP_CATEGORIES = "settings_backup_categories"

        /** ASR 测试申请录音权限的请求码。 */
        const val REQ_ASR_AUDIO = 1002

        const val PAGE_SYSTEM = "system"
        const val PAGE_APPEARANCE = "appearance"
        const val PAGE_GENERAL = "general"
        const val PAGE_ABOUT = "about"
        const val PAGE_PLUGIN_MARKET = "plugin_market"
        const val PAGE_PROVIDERS = "providers"

        /** 某一类模型的供应商列表。两级页面共用同一个 pageKey，靠 extra 区分类型。 */
        const val PAGE_PROVIDERS_OF_KIND = "providers_kind"
        const val EXTRA_PROVIDER_KIND = "extra_provider_kind"
        const val PAGE_SUBAGENTS = "subagents"
        const val PAGE_SKILLS = "skills"
        const val PAGE_COMMANDS = "commands"
        const val PAGE_USAGE = "usage"
        const val PAGE_PLUGINS = "plugins"
        const val PAGE_MCP = "mcp"
        const val PAGE_AUTOMATIONS = "automations"
        const val PAGE_HOOKS = "hooks"
        const val PAGE_SYSTEM_PROMPT = "systemprompt"
        const val PAGE_BACKUP = "backup"
        const val PAGE_PET = "pet"
        const val PAGE_CODA_BOT_APPEARANCE = "coda_bot_appearance"
        const val PAGE_CODA_BOT_PERSONA = "coda_bot_persona"
        const val PAGE_CODA_BOT_PROMPT = "coda_bot_prompt"
        const val PAGE_CODA_BOT_MEMORY = "coda_bot_memory"
        const val PAGE_CODA_BOT_MODELS = "coda_bot_models"
        const val PAGE_CODA_BOT_CHAT = "coda_bot_chat"
        const val PAGE_WEB_UI = "webui"
        const val PAGE_PET_APPEARANCE = "pet_appearance"
        const val PAGE_PET_PLACES = "pet_places"
        const val PAGE_PET_BEHAVIOR = "pet_behavior"
        const val PAGE_COMPUTER = "computer"
        const val PAGE_GITHUB = "github"
        const val PAGE_INTEGRATIONS = "integrations"
        const val PAGE_CLOUD = "cloud"
        const val PAGE_BROWSER = "browser"

        /** 接入真实交互的设置键。 */
        const val KEY_AUTO_COLOR = "auto_color"
        const val KEY_ACCENT = "accent"
        const val KEY_PALETTE_STYLE = "palette_style"
        const val KEY_FONT_SCALE = "font_scale"
        const val KEY_CODE_FONT_SIZE = "code_font_size"
        const val KEY_CODE_THEME_LIGHT = "code_theme_light"
        const val KEY_CODE_THEME_DARK = "code_theme_dark"
        const val KEY_CODE_LINE_NUMBERS = "code_line_numbers"
        const val KEY_CODE_WRAP = "code_wrap"
    }
}
