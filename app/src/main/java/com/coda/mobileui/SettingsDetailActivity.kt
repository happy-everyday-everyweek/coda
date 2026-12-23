package com.coda.mobileui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatDelegate
import com.coda.mobileui.core.AgentAssets
import com.coda.mobileui.core.AgentPrompt
import com.coda.mobileui.core.AppLog
import com.coda.mobileui.core.AsrClient
import com.coda.mobileui.core.AsrTester
import com.coda.mobileui.core.AutomationSchedule
import com.coda.mobileui.core.AutomationStore
import com.coda.mobileui.core.BackupCategory
import com.coda.mobileui.core.Bg
import com.coda.mobileui.core.BrowserControl
import com.coda.mobileui.core.BuiltinMarketplaces
import com.coda.mobileui.core.ChatImportRunner
import com.coda.mobileui.core.CodaExtras
import com.coda.mobileui.core.DataBackup
import com.coda.mobileui.core.HooksCore
import com.coda.mobileui.core.OAuthProviders
import com.coda.mobileui.core.PhoneControl
import com.coda.mobileui.core.ProviderStore
import com.coda.mobileui.core.SilentUpdater
import com.coda.mobileui.core.SystemPrompts
import com.coda.mobileui.core.WebUiHost
import com.coda.mobileui.core.ZController
import com.coda.mobileui.ui.DownloadProgress
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File

/**
 * 设置的二级页面。外观页与代码设置页接入真实设置。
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

    /** 从 DeepSeek 导出包导入聊天记录（#733）。 */
    private val chatImportLauncher =
        registerForActivityResult(
            androidx.activity.result.contract.ActivityResultContracts
                .OpenDocument(),
        ) { uri: Uri? -> if (uri != null) confirmChatImport(uri) }

    /** 导入是否被用户取消：逐会话循环每轮看一次，已写入的会话保留。 */
    @Volatile
    private var chatImportCancelled = false

    /** 导入进行中标志（#813）：入口重入直接拒绝，避免两批交错建会话。 */
    @Volatile
    private var chatImportRunning = false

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
        setContentView(R.layout.activity_settings_detail)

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

        findViewById<View>(R.id.detail_root).applySystemBarsInset()
        findViewById<View>(R.id.btn_back).setOnClickListener { goBack() }
        // 系统返回键与顶栏返回保持一致：子页先回上一层，根页才退出。
        onBackPressedDispatcher.addCallback(
            this,
            object : androidx.activity.OnBackPressedCallback(true) {
                override fun handleOnBackPressed() = goBack()
            },
        )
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

    /**
     * 在同一页内切到下一级（如 providers → providers_kind）。
     *
     * 只有一个内容容器，没法像 NextPlayer 那样两页同时动，所以分两段：
     * 旧内容按方向滑出并淡出，换完内容后新内容从反侧滑入并淡入。
     *
     * 参数对齐 NextPlayer 的页面过渡：总 200ms、线性缓动、行程 30% 屏宽。
     * 之前是 12dp 位移 + 110/150ms，幅度太小（几乎只剩「闪一下」），
     * 而且先把 alpha 淡到 0 再换内容，中间有一段什么都没有的空白；
     * 把行程放大到屏宽的 30% 之后方向才看得出来。
     */
    private fun navigatePage(
        forward: Boolean,
        block: () -> Unit,
    ) {
        val container = findViewById<LinearLayout>(R.id.page_container)
        val out = if (forward) -dp(12).toFloat() else dp(12).toFloat()
        val inFrom = if (forward) dp(16).toFloat() else -dp(16).toFloat()
        container
            .animate()
            .alpha(0f)
            .translationX(out)
            .setDuration(Motion.QUICK)
            .withEndAction {
                block()
                container.translationX = inFrom
                container
                    .animate()
                    .alpha(1f)
                    .translationX(0f)
                    .setDuration(Motion.QUICK)
                    .start()
            }.start()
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
        // 与进入成对：进来是淡入，退回去也要淡出。若这里仍用带位移的
        // settings_pop_*，返回时会跟进入的方向感对不上，看起来又是一次顿挫。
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
            PhoneControl.startIfEnabled(this)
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
        // 在途更新下载与检查随页面终止（#776，OCR r9 medium）。
        updateDownloadCancel?.cancel()
        updateDownloadCancel = null
        updateCheckCancel?.cancel()
        updateCheckCancel = null
        // 聊天导入最长可跑 1000×30s（OCR #820）：页面销毁必须能停，
        // 已写入的会话保留，runner 会在报告里如实说明剩余未导入。
        chatImportCancelled = true
        // ASR 测试可能还在录音或挂着实时会话，页面退出时必须收干净，
        // 否则麦克风会一直被占用。取消 scope 会连带触发
        // transcribeStream 的 awaitClose，那里负责停录音与关会话。
        AppLog.i("AsrUi", "页面销毁，取消全部 ASR 任务")
        asrJob?.cancel()
        asrScope.cancel()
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
                SettingsData.pet(store, this)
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
                SettingsData.petAppearance(store, this)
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
            runOnUiThread {
                snapshotLoading.remove(key)
                if (isFinishing || isDestroyed) return@runOnUiThread
                renderPage()
            }
        }
    }

    private fun renderPage() {
        // 需要读磁盘的页面：快照没就位就先画加载态并后台预热，
        // 不在这里同步读 JSON/SQLite/资产目录（#615）。
        ensureSnapshot()
        val page = currentPage()
        findViewById<TextView>(R.id.detail_title).text = page.title
        val container = findViewById<LinearLayout>(R.id.page_container)
        container.removeAllViews()
        SettingsViewBuilder.render(this, container, page.rows, listener = this) { target ->
            // 一级 Category 都是「进子页」，子页统一从 providers_kind 走。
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
    }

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

            key == "chat_import_deepseek" -> {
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
                val skins =
                    com.coda.mobileui.core.PetSkins
                        .all(this)
                sheetPickList(
                    "宠物形象",
                    skins.map { it.title },
                    skins.indexOfFirst { it.id == store.petSkinId }.coerceAtLeast(0),
                ) { which ->
                    store.petSkinId = skins[which].id
                    renderPage()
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
                Snackbar
                    .make(
                        findViewById(android.R.id.content),
                        R.string.setting_not_wired,
                        Snackbar.LENGTH_SHORT,
                    ).show()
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
        afterPick: ((CodaSheet, Int) -> Unit)? = null,
        onPick: (Int) -> Unit = {},
    ) {
        val sheet = CodaSheet(this)
        sheet.bindPickListPage(heading, options, current, afterPick, onPick)
        sheet.show()
    }

    /** [sheetPickList] 那一页的描述，单独拎出来给「换页回来」复用。 */
    private fun CodaSheet.bindPickListPage(
        heading: String,
        options: List<String>,
        current: Int,
        afterPick: ((CodaSheet, Int) -> Unit)?,
        onPick: (Int) -> Unit = {},
    ) {
        val sheet = this
        title(heading)
        content { col ->
            col.removeAllViews()
            val neutral =
                PaletteColors.getColor(
                    this@SettingsDetailActivity,
                    com.google.android.material.R.attr.colorOnSurfaceVariant,
                    android.graphics.Color.GRAY,
                )
            val primary =
                PaletteColors.getColor(
                    this@SettingsDetailActivity,
                    androidx.appcompat.R.attr.colorPrimary,
                    neutral,
                )
            options.forEachIndexed { index, label ->
                col.addView(
                    TextView(this@SettingsDetailActivity).apply {
                        text = label
                        textSize = 16f
                        setTextColor(if (index == current) primary else neutral)
                        setPadding(dp(2), dp(14), dp(2), dp(14))
                        setOnClickListener {
                            onPick(index)
                            val next = afterPick
                            if (next != null) next(sheet, index) else sheet.dismiss()
                        }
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
        into: CodaSheet? = null,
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
        CodaSheet(this)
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
        val editors = LinkedHashMap<String, View>()
        val sheet =
            CodaSheet(this)
                .title(d.name)
                .subtitle(
                    buildString {
                        append(if (d.enabled) "启用中" else "已停用")
                        d.version?.let { append(" · v$it") }
                        if (d.marketplace.isNotEmpty()) append(" · ${d.marketplace}")
                    },
                )
        sheet.content { col ->
            d.description?.let { desc -> col.addView(sheetBodyText(desc)) }
            val meta = mutableListOf<String>()
            d.author?.let { meta += "作者：$it" }
            if (d.source.isNotEmpty()) meta += "来源：${d.source}"
            d.homepage?.let { meta += it }
            if (meta.isNotEmpty()) col.addView(sheetBodyText(meta.joinToString("\n")))
            if (d.components.isNotEmpty()) {
                col.addView(sheetSectionLabel("包含组件"))
                d.components.forEach { g ->
                    col.addView(
                        sheetBodyText(
                            "${CodaExtras.componentKindLabel(g.kind)}（${g.names.size}）：${g.names.joinToString("、")}",
                        ),
                    )
                }
            } else {
                val counts = mutableListOf<String>()
                if (d.skillRootCount > 0) counts += "${d.skillRootCount} 技能"
                if (d.commandRootCount > 0) counts += "${d.commandRootCount} 命令"
                if (d.mcpServerNames.isNotEmpty()) counts += "${d.mcpServerNames.size} MCP"
                if (counts.isNotEmpty()) {
                    col.addView(sheetSectionLabel("包含组件"))
                    col.addView(sheetBodyText(counts.joinToString(" · ")))
                }
            }
            if (d.hookSummaries.isNotEmpty()) {
                col.addView(sheetSectionLabel("钩子"))
                d.hookSummaries.take(8).forEach { h -> col.addView(sheetBodyText(h)) }
            }
            col.addView(sheetSectionLabel("配置"))
            if (d.options.isEmpty()) {
                col.addView(sheetBodyText("此插件没有可配置项"))
            } else {
                d.options.forEach { opt -> col.addView(buildPluginOptionRow(opt, editors)) }
            }
            col.addView(sheetSectionLabel("操作"))
            if (d.options.isNotEmpty()) {
                col.addView(
                    sheetWideButton("重置配置为默认值") {
                        sheetConfirm("重置配置", "将「${d.name}」的配置恢复为默认值？", "重置") {
                            ZController.get(this).resetPluginConfig(d.id) { ok, msg ->
                                runOnUiThread {
                                    snack(if (ok) "已重置配置" else "重置失败: $msg")
                                    if (ok) extrasCache.remove("plugins")
                                }
                            }
                        }
                    },
                )
            }
            col.addView(
                sheetWideButton(if (d.enabled) "停用此插件" else "启用此插件") {
                    ZController.get(this).setPluginEnabled(d.id, !d.enabled) { ok, msg ->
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
                },
            )
            col.addView(
                sheetWideButton("卸载此插件", danger = true) {
                    sheetConfirm("卸载插件", "确定卸载「${d.name}」？其配置将一并移除。", "卸载") {
                        ZController.get(this).uninstallPlugin(d.id) { ok, msg ->
                            runOnUiThread {
                                snack(if (ok) "已卸载 ${d.name}" else "卸载失败: $msg")
                                extrasCache.remove("plugins")
                                if (ok) renderPage()
                            }
                        }
                    }
                },
            )
        }
        if (d.options.isNotEmpty()) {
            sheet.primaryAction("保存配置") { s ->
                val options = org.json.JSONObject()
                val clear = mutableListOf<String>()
                d.options.forEach { opt ->
                    val view = editors[opt.key] ?: return@forEach
                    if (view is EditText) {
                        val text = view.text.toString().trim()
                        if (text.isNotEmpty()) {
                            if (opt.type == "number") {
                                val number: Any? = text.toLongOrNull() ?: text.toDoubleOrNull()
                                if (number != null) options.put(opt.key, number) else options.put(opt.key, text)
                            } else {
                                options.put(opt.key, text)
                            }
                        } else if (opt.current != null) {
                            clear += opt.key
                        }
                    } else if (view is com.google.android.material.materialswitch.MaterialSwitch) {
                        options.put(opt.key, view.isChecked)
                    }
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

    /** 插件配置项控件：布尔开关 / 文本输入（敏感项用密码框）。 */
    private fun buildPluginOptionRow(
        opt: CodaExtras.PluginConfigOption,
        editors: MutableMap<String, View>,
    ): View {
        val col =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(10), 0, dp(2))
            }
        col.addView(
            TextView(this).apply {
                text = opt.title ?: opt.key
                textSize = 14f
                typeface =
                    android.graphics.Typeface.create(
                        "sans-serif-medium",
                        android.graphics.Typeface.NORMAL,
                    )
            },
        )
        opt.description?.let {
            col.addView(
                TextView(this).apply {
                    text = it
                    textSize = 12f
                    setTextColor(
                        PaletteColors.getColor(
                            this@SettingsDetailActivity,
                            com.google.android.material.R.attr.colorOnSurfaceVariant,
                            android.graphics.Color.GRAY,
                        ),
                    )
                },
            )
        }
        if (opt.type == "boolean") {
            val sw =
                com.google.android.material.materialswitch.MaterialSwitch(this).apply {
                    isChecked = (opt.current as? Boolean) ?: (opt.default as? Boolean) ?: false
                }
            col.addView(sw)
            editors[opt.key] = sw
        } else {
            val et =
                EditText(this).apply {
                    setText(CodaExtras.anyToText(opt.current ?: opt.default))
                    hint = opt.key
                    inputType =
                        when {
                            opt.sensitive -> {
                                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                            }

                            opt.type == "number" -> {
                                InputType.TYPE_CLASS_NUMBER or
                                    InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED
                            }

                            else -> {
                                InputType.TYPE_CLASS_TEXT
                            }
                        }
                }
            col.addView(et)
            editors[opt.key] = et
        }
        return col
    }

    // sheet 小标题（与聊天页工具详情同款样式）。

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
        val sheet =
            CodaSheet(this)
                .title("日志")
                .subtitle("正在读取…")
                .content { col -> col.addView(sheetBodyText("正在读取日志…")) }
                .secondaryAction("切换级别") { self ->
                    switchLogLevelInPlace(self, nextLogLevel(minLevel))
                }.primaryAction("导出") { self -> exportLogs(self) }
        sheet.show()
        // 读取放后台：日志大时全量 readLines 会卡住主线程（#611）。
        // 请求代际（OCR #820）：快速切换级别时慢的旧请求可能最后回来，
        // 把新级别的内容盖掉。每张卡片一个代际计数，迟到快照直接丢弃。
        val gen = nextLogsGeneration(sheet)
        loadLogsThen { snapshot ->
            if (gen != logsGeneration[sheet]) return@loadLogsThen
            sheet.subtitle(logSubtitle(minLevel, snapshot))
            sheet.refreshContent { col ->
                // 统计行放正文首行：subtitle() 只改字段，已显示的卡片不会因此重画。
                col.addView(sheetBodyText(logSubtitle(minLevel, snapshot)))
                col.addView(logBodyFor(minLevel, snapshot))
            }
        }
    }

    /** 日志卡片的请求代际：按卡片身份计数，切一次级别递增一次。 */
    private val logsGeneration = java.util.IdentityHashMap<CodaSheet, Int>()

    private fun nextLogsGeneration(sheet: CodaSheet): Int {
        val next = (logsGeneration[sheet] ?: 0) + 1
        logsGeneration[sheet] = next
        return next
    }

    /** 已打开卡片里的级别切换：只重画内容与副标题。 */
    private fun switchLogLevelInPlace(
        sheet: CodaSheet,
        next: AppLog.Level,
    ) {
        sheet.navigate {
            title("日志")
            subtitle("正在读取…")
            content { col -> col.addView(sheetBodyText("正在读取日志…")) }
            secondaryAction("切换级别") { again -> switchLogLevelInPlace(again, nextLogLevel(next)) }
            primaryAction("导出") { s -> exportLogs(s) }
        }
        val gen = nextLogsGeneration(sheet)
        loadLogsThen { snapshot ->
            if (gen != logsGeneration[sheet]) return@loadLogsThen
            sheet.subtitle(logSubtitle(next, snapshot))
            sheet.refreshContent { col ->
                col.addView(sheetBodyText(logSubtitle(next, snapshot)))
                col.addView(logBodyFor(next, snapshot))
            }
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

    /** 按级别拼出日志正文。每次新建 TextView，避免复用旧实例导致内容串台。 */
    private fun logBodyFor(
        minLevel: AppLog.Level,
        snapshot: LogSnapshot,
    ): TextView {
        val shown = snapshot.lines.filter { keepLogLine(it, minLevel) }
        return TextView(this).apply {
            typeface = android.graphics.Typeface.MONOSPACE
            textSize = 11f
            setTextColor(
                PaletteColors.getColor(
                    this@SettingsDetailActivity,
                    com.google.android.material.R.attr.colorOnSurface,
                    android.graphics.Color.BLACK,
                ),
            )
            setTextIsSelectable(true)
            text =
                if (shown.isEmpty()) {
                    if (!snapshot.dirAvailable) "日志目录不可用" else "当前级别下没有日志"
                } else {
                    shown.joinToString("\n")
                }
        }
    }

    /** 导出日志到应用私有目录，并提示文件名。 */
    private fun exportLogs(sheet: CodaSheet) {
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
                android.widget.Toast
                    .makeText(
                        this,
                        if (ok) "内核已重启" else "重启失败：$msg",
                        Toast.LENGTH_LONG,
                    ).show()
            }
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
     * 读分类要把包落到临时文件，放后台做。
     */
    private fun confirmImportCategories(uri: Uri) {
        snack("正在读取包内容…")
        Thread {
            val present = DataBackup.categoriesInStreaming(applicationContext, uri)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (present.isEmpty()) {
                    snack("读不出包内分类，未改动任何数据")
                    return@runOnUiThread
                }
                val neutral =
                    PaletteColors.getColor(
                        this,
                        com.google.android.material.R.attr.colorOnSurfaceVariant,
                        android.graphics.Color.GRAY,
                    )
                val included = BackupCategory.entries.filter { it in present }
                val untouched = BackupCategory.entries.filter { it !in present }
                CodaSheet(this)
                    .title("确认导入")
                    .content { col ->
                        col.addView(
                            TextView(this).apply {
                                text =
                                    if (BackupCategory.isPartial(present)) {
                                        "这是一个部分备份包，只会覆盖下面列出的分类。"
                                    } else {
                                        "这是一个全量备份包，会覆盖全部分类。"
                                    }
                                textSize = 14f
                                setTextColor(neutral)
                                setPadding(0, 0, 0, dp(8))
                            },
                        )
                        col.addView(
                            TextView(this).apply {
                                text = "将被覆盖：" + included.joinToString("、") { it.title }
                                textSize = 14f
                                setPadding(0, 0, 0, dp(4))
                            },
                        )
                        if (untouched.isNotEmpty()) {
                            col.addView(
                                TextView(this).apply {
                                    text = "保持原样：" + untouched.joinToString("、") { it.title }
                                    textSize = 13f
                                    setTextColor(neutral)
                                },
                            )
                        }
                    }.primaryAction("确认导入") { sheet ->
                        sheet.dismiss()
                        doImportBackup(uri)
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
        val neutral =
            PaletteColors.getColor(
                this,
                com.google.android.material.R.attr.colorOnSurfaceVariant,
                android.graphics.Color.GRAY,
            )
        CodaSheet(this)
            .title("支持的导入来源")
            .content { col ->
                col.addView(
                    TextView(this).apply {
                        text = "当前只有 DeepSeek 接了完整入口，其余来源的解析器已就绪但还没有独立入口。"
                        textSize = 13f
                        setTextColor(neutral)
                        setPadding(0, 0, 0, dp(8))
                    },
                )
                com.coda.mobileui.core.ChatImportRegistry.all().forEach { a ->
                    col.addView(
                        TextView(this).apply {
                            text = a.title
                            textSize = 14f
                            setPadding(0, dp(6), 0, 0)
                        },
                    )
                    col.addView(
                        TextView(this).apply {
                            text = a.capability
                            textSize = 13f
                            setTextColor(neutral)
                        },
                    )
                }
                col.addView(
                    TextView(this).apply {
                        text =
                            "仅预留未实现：" +
                            com.coda.mobileui.core.ChatImportRegistry
                                .reserved()
                                .joinToString("、")
                        textSize = 13f
                        setTextColor(neutral)
                        setPadding(0, dp(10), 0, 0)
                    },
                )
            }.primaryAction("知道了") { it.dismiss() }
            .show()
    }

    /**
     * DeepSeek 导入前确认（#733）：展示识别出的来源、会话数与写入目标。
     *
     * 来源不对就直说，不进导入流程；识别与计数都要落盘读包，放后台。
     */
    private fun confirmChatImport(uri: Uri) {
        snack("正在识别导出包…")
        Thread {
            // 一次物化（OCR #820）：detect/count/import 原先各拷一遍整包。
            // 包文件保留给导入用；非 DeepSeek 或用户取消时删除。
            val prepared = ChatImportRunner.materialize(applicationContext, uri)
            val probe =
                if (prepared != null) {
                    ChatImportRunner.probePrepared(prepared)
                } else {
                    ChatImportRunner.Probe(
                        ChatImportRunner.Source.UNKNOWN, 0, 0,
                    )
                }
            val source = probe.source
            val count = probe.count
            val wp = ZController.get(this).workspacePath()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val neutral =
                    PaletteColors.getColor(
                        this,
                        com.google.android.material.R.attr.colorOnSurfaceVariant,
                        android.graphics.Color.GRAY,
                    )
                if (source != ChatImportRunner.Source.DEEPSEEK || count == 0) {
                    // 不可导入的包不留临时文件（OCR #820）。
                    prepared?.delete()
                    val hint =
                        when {
                            source == ChatImportRunner.Source.CODA_BACKUP -> {
                                "这是 Coda 自己的备份包，请用上面的「导入数据」。"
                            }

                            source == ChatImportRunner.Source.DEEPSEEK -> {
                                // count==0 是错误态而不是可导入包（OCR #820）：
                                // 索引读不出/没有会话，点开始只会报 MISSING_INDEX。
                                "包里没有可导入的会话（索引缺失、为空或无法读取）。"
                            }

                            else -> {
                                "没能识别为 DeepSeek v3 导出包（需要 manifest.json 与 chat_session_index.json）。"
                            }
                        }
                    CodaSheet(this)
                        .title("无法导入")
                        .content { col ->
                            col.addView(
                                TextView(this).apply {
                                    text = hint
                                    textSize = 14f
                                    setTextColor(neutral)
                                },
                            )
                        }.primaryAction("知道了") { it.dismiss() }
                        .show()
                    return@runOnUiThread
                }
                var handedOff = false
                CodaSheet(this)
                    .title("导入 DeepSeek 聊天记录")
                    .content { col ->
                        col.addView(
                            TextView(this).apply {
                                text =
                                    if (probe.totalInIndex > count) {
                                        "识别到 DeepSeek 导出包，共 ${probe.totalInIndex} 个会话；仅导入最近更新的 $count 个。"
                                    } else {
                                        "识别到 DeepSeek 导出包，共 $count 个会话可导入。"
                                    }
                                textSize = 14f
                                setPadding(0, 0, 0, dp(4))
                            },
                        )
                        col.addView(
                            TextView(this).apply {
                                text = "将写入工作区：$wp"
                                textSize = 13f
                                setTextColor(neutral)
                                setPadding(0, 0, 0, dp(4))
                            },
                        )
                        col.addView(
                            TextView(this).apply {
                                text =
                                    "思考内容会并入正文，联网搜索与网页抓取降级为文本行；" +
                                    "图片与附件暂不导入。重复导入同一份导出会产生重复会话。"
                                textSize = 13f
                                setTextColor(neutral)
                            },
                        )
                    }.primaryAction("开始导入") { sheet ->
                        // 所有权移交导入线程后 dismiss 不得删包（OCR #820）。
                        handedOff = true
                        // 确认页 → 进度页是同一张卡片换页，不再关一张开一张（#1097）。
                        runChatImport(prepared, sheet)
                    }.secondaryAction("取消") { it.dismiss() }
                    .onDismiss { if (!handedOff) prepared?.delete() }
                    .show()
            }
        }.start()
    }

    /**
     * 执行导入：逐会话建会话，进度与结果都落到界面上。包由确认页物化并移交。
     *
     * [into] 是确认页那张已经打开的卡片：给了就地换页（确认 → 进度 → 结果全程一张卡），
     * 为空则新开一张（目前没有这种入口，保留给以后直接调用的场景）。
     */
    private fun runChatImport(
        prepared: File?,
        into: CodaSheet? = null,
    ) {
        // 进行中不得再开一批（#813）：两个线程交错 createImportedSession
        // 会产出重复会话，第二批还会重置共享的取消标志。
        if (chatImportRunning) {
            snack("导入正在进行，请等它结束")
            prepared?.delete()
            // 确认页已经交出去了（handedOff 不再删包），这里不能让它停在「开始导入」上。
            into?.dismiss()
            return
        }
        if (prepared == null) {
            snack("导入包已失效，请重新选择文件")
            into?.dismiss()
            return
        }
        chatImportRunning = true
        chatImportCancelled = false
        val controller = ZController.get(this)
        // 进度用一张可反复 refresh 的卡片（OCR #820）：每会话一条 Toast 会把
        // 系统队列灌满，导入结束几分钟后还在弹「正在导入 x/y」。卡片同时提供
        // 取消入口——chatImportCancelled 原先没有任何置 true 的路径，纯死代码。
        val progressSheet = into ?: CodaSheet(this)
        // 进度写成一行可原地改字的文本，不再每 500ms refreshContent 整块重建：
        // 重建会把内容列清空重排，卡片高度跟着抖一下（#1097 要求 2）。
        val progressText = sheetBodyText("正在导入…")
        val progressPage: CodaSheet.() -> Unit = {
            title("导入聊天记录")
            content { col -> col.addView(progressText) }
            secondaryAction("取消导入") {
                chatImportCancelled = true
                it.dismiss()
            }
        }
        if (into != null) {
            into.navigate(progressPage)
        } else {
            progressSheet.progressPage()
            progressSheet.show()
        }
        var lastProgressAt = 0L
        Thread {
            val report =
                ChatImportRunner.importPrepared(
                    prepared = prepared,
                    onProgress = { done, total ->
                        // 节流：≥500ms 或最后一条才刷卡片。
                        val now = System.currentTimeMillis()
                        if (done == total || now - lastProgressAt >= 500L) {
                            lastProgressAt = now
                            runOnUiThread {
                                // 只改这一行的字，不重建内容列：进度条不会跳。
                                if (!isFinishing && !isDestroyed && !chatImportCancelled) {
                                    progressText.text = "正在导入 $done/$total"
                                }
                            }
                        }
                    },
                    isCancelled = { chatImportCancelled },
                    createSession = { history -> controller.createImportedSession(history) },
                )
            // 包用完即删（所有权在本线程）。
            runCatching { prepared.delete() }
            // 无论成败都要清进行中标志；Activity 已销毁时也要清（字段随实例走，
            // 但标志置位与清除必须配对，否则同一实例上再也开不了导入）。
            chatImportRunning = false
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                controller.refreshSessions(null)
                val summary = report.summary()
                // 进度页 → 结果页：同一张卡片换页，不关掉再开一张（#1097）。
                // 用户中途取消过的话卡片已经收了，那就照旧新开一张把结果交代清楚。
                val resultPage: CodaSheet.() -> Unit = { bindImportResultPage(summary) }
                if (progressSheet.isShowing) {
                    progressSheet.navigate(resultPage)
                } else {
                    val fresh = CodaSheet(this@SettingsDetailActivity)
                    fresh.resultPage()
                    fresh.show()
                }
            }
        }.start()
    }

    private fun doExportBackup(uri: Uri) {
        // 重建后勾选丢失（#805）：不能拿默认全选顶替，拒绝导出让用户重选。
        if (!backupSelectionRestored || pendingBackupCategories.isEmpty()) {
            snack("导出选择已失效，请重新发起导出")
            return
        }
        snack("导出")
        // 导出同样要先停写入方：网关会往 rootfs 写配置与凭据，内核会写会话数据库。
        // 边写边打包会得到一份「看起来完整、实际半截」的备份。
        runCatching {
            com.coda.mobileui.core.WorkBuddyGateway
                .stop()
        }
        runCatching {
            com.coda.mobileui.core.ProxyHost
                .stop()
        }
        val controller = ZController.get(this)
        runCatching { controller.runtime.stopCore() }
        val selected = pendingBackupCategories
        Thread {
            val result = runCatching { DataBackup.export(this, uri, selected) }
            runOnUiThread {
                val count = result.getOrNull()
                if (count != null && count > 0) {
                    snack(if (BackupCategory.isPartial(selected)) "已导出所选分类" else "已导出")
                } else {
                    snack("导出失败：${result.exceptionOrNull()?.message ?: "空文件"}")
                }
                // 备份结束恢复运行环境；用户不需要为此手动重启。
                controller.restartCore { ok, msg ->
                    if (!ok) snack("核心重启失败：$msg")
                }
                renderPage()
            }
        }.start()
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
                val chosen = pendingBackupCategories.toMutableSet()
                val neutral =
                    PaletteColors.getColor(
                        this,
                        com.google.android.material.R.attr.colorOnSurfaceVariant,
                        android.graphics.Color.GRAY,
                    )
                CodaSheet(this)
                    .title("选择要备份的内容")
                    .content { col ->
                        // 「不包含」原来常驻备份页一行，改成导出前在这里讲一次（#1106）。
                        val intro =
                            "本备份不含 Coda 会话记录、日志与应用本身。" +
                                "取消勾选可减小包体积；分享给别人前建议剔除含凭据的分类。"
                        col.addView(
                            TextView(this).apply {
                                text = intro
                                setTextColor(neutral)
                                textSize = 13f
                                setPadding(0, 0, 0, dp(8))
                            },
                        )
                        BackupCategory.entries.forEach { cat ->
                            val size = sizes[cat] ?: 0L
                            val marks =
                                buildString {
                                    if (cat.sensitive) append(" · 含凭据")
                                    if (cat.bulky) append(" · 体积大耗时较长")
                                }
                            col.addView(
                                CheckBox(this).apply {
                                    text = "${cat.title}（${DataBackup.formatBytes(size)}$marks）"
                                    isChecked = cat in chosen
                                    minHeight = dp(48)
                                    setOnCheckedChangeListener { _, on ->
                                        if (on) chosen.add(cat) else chosen.remove(cat)
                                    }
                                },
                            )
                        }
                    }.primaryAction("开始导出") { sheet ->
                        if (chosen.isEmpty()) {
                            snack("至少勾选一项")
                        } else {
                            pendingBackupCategories = chosen.toSet()
                            // 用户刚亲手选过：重建恢复标志复位（#805）。
                            backupSelectionRestored = true
                            sheet.dismiss()
                            backupExportLauncher.launch(DataBackup.defaultFileName())
                        }
                    }.secondaryAction("取消") { it.dismiss() }
                    .show()
            }
        }.start()
    }

    private fun doImportBackup(uri: Uri) {
        snack("导入")
        // 先在后台做预检：一个损坏或不受支持的包，不该先把核心停下来。
        Thread {
            // 暂存一次（OCR #823）：validate(uri)+import(uri) 各自落盘会把
            // 多 GB 的包拷两遍。staged 在导入线程 finally 里 close；预检
            // 失败路径也要 close，不能让临时文件活过进程。
            val staged =
                runCatching { com.coda.mobileui.core.DataBackup.stage(this, uri) }.getOrElse {
                    runOnUiThread { snack("导入失败：${it.message ?: "无法读取备份文件"}（未改动任何数据）") }
                    return@Thread
                }
            val precheckFailure =
                com.coda.mobileui.core.DataBackup
                    .validateStaged(this, staged)
            runOnUiThread {
                val precheck =
                    com.coda.mobileui.core.BackupImportFlow
                        .precheck(precheckFailure)
                if (precheck is com.coda.mobileui.core.BackupImportFlow.Precheck.Reject) {
                    staged.close()
                    snack("导入失败：${precheck.reason}（未改动任何数据）")
                    return@runOnUiThread
                }
                // 预检通过才收运行环境：进程还在跑时写 rootfs 与数据库，既可能写坏配置，
                // 也可能让旧网关继续占着端口与凭据。
                runCatching {
                    com.coda.mobileui.core.WorkBuddyGateway
                        .stop()
                }
                runCatching {
                    com.coda.mobileui.core.ProxyHost
                        .stop()
                }
                runCatching { ZController.get(this).runtime.stopCore() }
                Thread {
                    val result =
                        try {
                            runCatching { DataBackup.importStaged(this, staged) }
                        } finally {
                            staged.close()
                        }
                    val count = result.getOrNull()
                    val err = result.exceptionOrNull()?.message
                    runOnUiThread {
                        // 成功要重启才能完全生效；失败同样要重启——失败往往发生在已写入若干条目之后，
                        // 停在半途的进程里核心是停的、界面还按旧 SharedPreferences 显示。
                        // 走到这里说明预检已通过、运行环境已经被停过。
                        val finish =
                            com.coda.mobileui.core.BackupImportFlow.finish(
                                runtimeStopped = true,
                                importError = if (count != null && count > 0) null else err,
                            )
                        val message =
                            if (count != null && count > 0) {
                                "已导入，应用将重启以完全生效"
                            } else {
                                "导入失败：${err ?: "文件里没有可恢复的数据"}，应用将重启以恢复一致状态"
                            }
                        android.widget.Toast
                            .makeText(this, message, Toast.LENGTH_LONG)
                            .show()
                        if (finish is com.coda.mobileui.core.BackupImportFlow.Finish.Relaunch) {
                            AppLog.i("SettingsDetail", "备份导入收尾：${finish.reason}")
                            window.decorView.postDelayed({ relaunchApp() }, 900)
                        }
                    }
                }.start()
            }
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

    private fun sheetSectionLabel(text: String): TextView =
        TextView(this).apply {
            this.text = text
            textSize = 13f
            setTextColor(
                PaletteColors.getColor(
                    this@SettingsDetailActivity,
                    com.google.android.material.R.attr.colorOnSurfaceVariant,
                    android.graphics.Color.GRAY,
                ),
            )
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            setPadding(0, dp(14), 0, dp(6))
        }

    /** sheet 正文小字。 */
    private fun sheetBodyText(text: String): TextView =
        TextView(this).apply {
            this.text = text
            textSize = 13f
            setTextColor(
                PaletteColors.getColor(
                    this@SettingsDetailActivity,
                    com.google.android.material.R.attr.colorOnSurfaceVariant,
                    android.graphics.Color.GRAY,
                ),
            )
            setPadding(0, dp(2), 0, dp(2))
        }

    /** sheet 内整行按钮；danger 时使用主题警示色。 */
    private fun sheetWideButton(
        label: String,
        danger: Boolean = false,
        onClick: () -> Unit,
    ): Button =
        Button(this).apply {
            text = label
            isAllCaps = false
            if (danger) {
                setTextColor(
                    PaletteColors.getColor(
                        this@SettingsDetailActivity,
                        androidx.appcompat.R.attr.colorError,
                        android.graphics.Color.RED,
                    ),
                )
            }
            layoutParams =
                LinearLayout
                    .LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = dp(6) }
            setOnClickListener { onClick() }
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
            val sheet = CodaSheet(this).title("插件市场源")
            sheet.content { col ->
                col.addView(sheetSectionLabel("已配置的市场源"))
                if (ov == null || ov.marketplaces.isEmpty()) {
                    col.addView(sheetBodyText("尚未配置市场源，可点击下方按钮新增。"))
                } else {
                    ov.marketplaces.forEach { m ->
                        col.addView(
                            sheetBodyText(
                                buildString {
                                    append(m.name)
                                    append(" · ${m.pluginCount} 个插件")
                                    if (m.isOfficial) append(" · 官方")
                                },
                            ),
                        )
                        col.addView(
                            sheetWideButton("移除「${m.name}」") {
                                ZController.get(this).removePluginMarketplace(m.id) { ok, msg ->
                                    runOnUiThread {
                                        snack(if (ok) "已移除市场源" else "移除失败: $msg")
                                        if (ok) {
                                            extrasCache.remove("plugins")
                                            sheet.dismiss()
                                            renderPage()
                                        }
                                    }
                                }
                            },
                        )
                    }
                }
                col.addView(sheetSectionLabel("新增市场源"))
                col.addView(
                    sheetWideButton("添加插件市场源") {
                        // 就地换成"添加"那一页，不关闭当前卡片
                        addMarketplaceDialog(sheet)
                    },
                )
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
    private fun addMarketplaceDialog(into: CodaSheet? = null) {
        val input =
            EditText(this).apply {
                hint = "Git 仓库或 URL，如 owner/repo"
            }
        // 就地换页只换面板内容，卡片外壳（高度、拖拽方式）保持不变，
        // 因此这里不能调 compact()：compactMode 与已建好的外壳不一致会让拖拽走错分支。
        if (into != null) {
            into.navigate {
                title("添加插件市场源")
                secondaryAction("取消") { it.dismiss() }
                content { col ->
                    col.addView(
                        input,
                        LinearLayout
                            .LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                            ).apply { topMargin = dp(10) },
                    )
                }
                primaryAction("添加") { s -> submitMarketplace(s, input) }
            }
            return
        }
        val sheet =
            CodaSheet(this)
                .compact()
                .title("添加插件市场源")
                .secondaryAction("取消") { it.dismiss() }
        sheet.content { col ->
            col.addView(
                input,
                LinearLayout
                    .LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = dp(10) },
            )
        }
        sheet.primaryAction("添加") { s -> submitMarketplace(s, input) }
        sheet.show()
    }

    /** 提交市场源：抽出来，卡片内换页与独立弹卡共用同一套逻辑。 */
    private fun submitMarketplace(
        s: CodaSheet,
        input: EditText,
    ) {
        val source = input.text.toString().trim()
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
        val statusView =
            TextView(this).apply {
                text = "等待浏览器中完成授权…"
                textSize = 13f
                setTextColor(
                    PaletteColors.getColor(
                        this@SettingsDetailActivity,
                        com.google.android.material.R.attr.colorOnSurfaceVariant,
                        android.graphics.Color.GRAY,
                    ),
                )
                setPadding(0, dp(10), 0, 0)
            }
        val sheet =
            CodaSheet(this)
                .compact()
                .title("连接 GitHub")
                .subtitle("代码已复制，粘贴到浏览器完成授权")
        sheet.content { col ->
            col.addView(sheetBodyText("1. 在打开的浏览器页面粘贴代码：github.com/login/device"))
            col.addView(sheetBodyText("2. 点击继续并确认授权"))
            col.addView(
                TextView(this).apply {
                    text = dc.userCode
                    textSize = 28f
                    setTextColor(
                        PaletteColors.getColor(
                            this@SettingsDetailActivity,
                            androidx.appcompat.R.attr.colorPrimary,
                            android.graphics.Color.WHITE,
                        ),
                    )
                    typeface = android.graphics.Typeface.MONOSPACE
                    setPadding(0, dp(8), 0, dp(8))
                },
            )
            col.addView(statusView)
        }
        sheet.primaryAction("打开浏览器") { openGitHubDevicePage(dc.verificationUri) }
        sheet.secondaryAction("取消") { s ->
            stopGitHubPolling()
            s.dismiss()
        }
        sheet.show()
        openGitHubDevicePage(dc.verificationUri)
        startGitHubPolling(dc, sheet, statusView)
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
        sheet: CodaSheet,
        statusView: TextView,
    ) {
        stopGitHubPolling()
        ghPolling = true
        var delayMs = dc.interval * 1000L
        var attempts = (dc.expiresIn / dc.interval.coerceAtLeast(1)).coerceAtLeast(1)
        val schedule =
            object : Runnable {
                override fun run() {
                    com.coda.mobileui.core.GitHub.pollAccessToken(this@SettingsDetailActivity, dc.deviceCode) { status, _, msg ->
                        // 网络回调返回时页面可能已销毁或用户已取消：一律不再动 UI、不再排下一次（#608）。
                        val alive = ghPolling && ghPollRunnable === this && !isFinishing && !isDestroyed
                        if (status == "ok") {
                            if (!alive) return@pollAccessToken
                            stopGitHubPolling()
                            com.coda.mobileui.core.GitHub.fetchUser(this@SettingsDetailActivity) { ok2, u, _ ->
                                if (isFinishing || isDestroyed) return@fetchUser
                                statusView.text = if (ok2 && u != null) "已连接：@${u.login}" else "已连接"
                                snack("GitHub 已连接")
                                sheet.dismiss()
                                renderPage()
                            }
                            return@pollAccessToken
                        }
                        // slow_down 也要消耗配额，否则「正在等待授权」可以无限转（#608）。
                        val step = GitHubPollStep.of(status, attempts, delayMs, alive)
                        attempts = step.attempts
                        delayMs = step.delayMs
                        if (!alive) return@pollAccessToken
                        if (step.schedule) {
                            ghPollRunnable = this
                            ghHandler.postDelayed(this, delayMs)
                            return@pollAccessToken
                        }
                        statusView.text =
                            when {
                                step.timedOut -> "已超时，请重新发起连接"
                                status == "pending" || status == "slow_down" -> "连接已结束"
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
        val sheet = CodaSheet(this).title("GitHub 仓库")
        sheet.content { col -> col.addView(sheetBodyText("正在加载仓库…")) }
        sheet.show()
        com.coda.mobileui.core.GitHub.fetchRepos(this) { ok, list, err ->
            if (!ok || list == null) {
                sheet.refreshContent { col -> col.addView(sheetBodyText("加载失败：${err ?: "未知错误"}")) }
            } else if (list.isEmpty()) {
                sheet.refreshContent { col -> col.addView(sheetBodyText("没有可见的仓库")) }
            } else {
                sheet.refreshContent { col ->
                    list.forEach { r ->
                        col.addView(
                            buildRepoRow(r) {
                                // 就地换成仓库详情，不关闭列表卡片
                                openRepoDetail(r, sheet)
                            },
                        )
                    }
                }
            }
        }
    }

    /** 仓库行：名称 + 私有标记 + 描述 + 最近推送。 */
    private fun buildRepoRow(
        repo: com.coda.mobileui.core.GitHub.Repo,
        onClick: () -> Unit,
    ): View {
        val col =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(10), 0, dp(10))
                isClickable = true
                setOnClickListener { onClick() }
            }
        col.addView(
            TextView(this).apply {
                text =
                    buildString {
                        append(repo.name)
                        if (repo.privateRepo) append(" · 私有")
                    }
                textSize = 15f
                typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            },
        )
        repo.description?.let {
            col.addView(
                TextView(this).apply {
                    text = it
                    textSize = 12f
                    maxLines = 2
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    setTextColor(
                        PaletteColors.getColor(
                            this@SettingsDetailActivity,
                            com.google.android.material.R.attr.colorOnSurfaceVariant,
                            android.graphics.Color.GRAY,
                        ),
                    )
                },
            )
        }
        col.addView(
            sheetBodyText(
                buildString {
                    repo.defaultBranch?.let { append("默认分支 $it") }
                    repo.pushedAt?.let {
                        if (this.isNotEmpty()) append(" · ")
                        append("最近推送 ${ghDate(it)}")
                    }
                },
            ),
        )
        return col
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
        into: CodaSheet? = null,
    ) {
        val sheet = into ?: CodaSheet(this)
        if (into != null) {
            // 复用宿主：把标题、副标题与"加载中"内容整体推进去
            into.navigate {
                title(repo.name)
                subtitle(repo.fullName + if (repo.privateRepo) " · 私有" else "")
                content { col -> col.addView(sheetBodyText("正在加载分支与 PR…")) }
            }
        } else {
            sheet
                .title(repo.name)
                .subtitle(repo.fullName + if (repo.privateRepo) " · 私有" else "")
            sheet.content { col -> col.addView(sheetBodyText("正在加载分支与 PR…")) }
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
        var branches: List<com.coda.mobileui.core.GitHub.Branch>? = null
        var pulls: List<com.coda.mobileui.core.GitHub.Pull>? = null
        var failMsg: String? = null
        var done = 0

        fun tryRender() {
            if (done < 2 || leftDetailPage) return
            val bs = branches
            val ps = pulls
            val fm = failMsg
            sheet.refreshContent { col ->
                col.addView(sheetSectionLabel("分支"))
                if (bs == null || bs.isEmpty()) {
                    col.addView(sheetBodyText(fm ?: "无分支"))
                } else {
                    bs.take(20).forEach { b ->
                        col.addView(
                            sheetBodyText(
                                buildString {
                                    append("• ")
                                    append(b.name)
                                    b.sha?.take(7)?.let { append(" · $it") }
                                },
                            ),
                        )
                    }
                    if (bs.size > 20) col.addView(sheetBodyText("…共 ${bs.size} 个"))
                }
                col.addView(sheetSectionLabel("Pull Requests"))
                if (ps == null || ps.isEmpty()) {
                    col.addView(sheetBodyText(if (ps != null) "没有 PR" else (fm ?: "无 PR")))
                } else {
                    ps.forEach { p ->
                        val state =
                            when {
                                p.draft -> "草稿"
                                p.state == "open" -> "开启"
                                p.state == "closed" -> "已关闭"
                                else -> p.state
                            }
                        col.addView(
                            sheetBodyText(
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
                            ),
                        )
                    }
                }
            }
        }
        com.coda.mobileui.core.GitHub.fetchBranches(this, repo.owner, repo.name) { ok, list, err ->
            if (ok) {
                branches = list
            } else if (failMsg == null) {
                failMsg = err
            }
            done += 1
            tryRender()
        }
        com.coda.mobileui.core.GitHub.fetchPulls(this, repo.owner, repo.name) { ok, list, err ->
            if (ok) {
                pulls = list
            } else if (failMsg == null) {
                failMsg = err
            }
            done += 1
            tryRender()
        }
    }

    /** ISO 时间取日期部分。 */
    private fun ghDate(iso: String): String = if (iso.length >= 10) iso.substring(0, 10) else iso

    /** 下载 Web UI 前端资产：半屏卡片展示进度，后台拉 GitHub Release。 */
    private fun downloadWebUiAssets() {
        val sheet = CodaSheet(this).title("下载 Web UI").subtitle("从 GitHub Release 拉取")
        // 进度行原地改字：下载回调很多次，每次 refreshContent 会清空内容列重排，
        // 卡片高度跟着抖（#1097 要求 2）。
        val progressText = sheetBodyText("正在查询最新版本…")
        sheet.content { col -> col.addView(progressText) }
        sheet.show()
        Bg.run {
            val err =
                WebUiHost.download(this) { text ->
                    runOnUiThread { progressText.text = text }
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
                    sheet.refreshContent { col ->
                        col.addView(sheetBodyText(if (startErr == null) "已就绪（$version）" else "资产已就绪（$version），服务启动失败：$startErr"))
                        if (startErr == null && port > 0) {
                            // 带凭据的地址：裸地址会被服务以 401 拒绝。
                            col.addView(sheetBodyText("访问地址：${WebUiHost.accessUrl(addr ?: "本机IP")}"))
                        }
                    }
                } else {
                    sheet.refreshContent { col -> col.addView(sheetBodyText("下载失败：$err")) }
                }
                renderPage()
            }
        }
    }

    /** 检查应用更新：两个渠道都查，取更新的那个；下载后交给系统安装器。 */
    private fun checkUpdate(silent: Boolean = false) {
        val checker = com.coda.mobileui.core.UpdateChecker
        val installer = com.coda.mobileui.core.UpdateInstaller

        // 架构先拦一道：目前只出 arm64 包，装在别的架构上会得到一次无意义的下载。
        if (!installer.isSupportedAbi()) {
            if (!silent) snack("当前设备架构不受支持（仅提供 arm64 安装包）")
            return
        }

        val sheet =
            if (silent) {
                null
            } else {
                CodaSheet(this)
                    .title("检查更新")
                    .subtitle("${checker.channelLabel} · 当前 ${checker.currentVersionName}")
            }
        // 检查过程本身也要有日志：它要先 ping 一遍镜像、再逐个试源。
        // 之前这里只有一句「正在查询…」，失败时用户完全不知道卡在哪。
        var panel: ProgressLogView? = null
        sheet?.content { col ->
            panel = ProgressLogView(this)
            col.addView(panel.view)
        }
        sheet?.show()
        // 检查阶段的取消接线（OCR r9 medium）：check 里的 ping 排名 + 最长 90s
        // 清单预算也是后台长任务，关卡片/销毁页面必须能停，与下载同口径。
        // 二次点击先取消上一轮（OCR r11）：与下载同口径，字段覆盖后旧检查无人能停。
        updateCheckCancel?.cancel()
        val checkCancel = com.coda.mobileui.core.Downloader.Cancel()
        updateCheckCancel = checkCancel
        sheet?.onDismiss { checkCancel.cancel() }
        Bg.run {
            val r =
                checker.check(
                    applicationContext,
                    onLog = { msg ->
                        runOnUiThread {
                            // OCR r12：被取消的旧轮次日志不再刷进面板。
                            if (!checkCancel.isCancelled) panel?.append(msg)
                        }
                    },
                    cancel = checkCancel,
                )
            runOnUiThread {
                // OCR r12：取消只停网络，完成回调还会照常投递——旧轮次的
                // 「检查失败：检查已取消」会当成真失败展示，迟到成功还会叠一张
                // 过期更新卡。捕获令牌复核，被取消的轮次一律不再动 UI。
                if (checkCancel.isCancelled) return@runOnUiThread
                // 静默检查（启动时）只在新版本时打扰用户，其余情况一概不出现。
                if (silent) {
                    if (r.ok && r.hasUpdate) showUpdateSheet(r)
                    return@runOnUiThread
                }
                panel?.finish()
                when {
                    !r.ok -> {
                        panel?.append("检查失败：${r.error ?: "未知原因"}", emphasis = true)
                    }

                    !r.hasUpdate -> {
                        panel?.append("已是最新版本（${checker.currentVersionName}）", emphasis = true)
                        panel?.append("渠道：${checker.channelLabel}")
                    }

                    // 有新版本：把「检查更新」这张卡就地换成「发现新版本」，不关卡片再开一张。
                    // 原来这里是叠第二张卡（下面那张进度卡留在原地），关掉新卡会露出旧卡，
                    // 看起来像卡片重建了一次（#1097）。
                    else -> {
                        // silent 已在上面的 if (silent) 分支里返回，走到这里 sheet 必然非空。
                        val target = sheet ?: return@runOnUiThread
                        if (target.isShowing) {
                            target.navigate { bindUpdatePage(r) }
                        } else {
                            // 卡片在检查期间被用户关掉了：navigate 对已关的卡是空操作，
                            // 别把「有新版本」这个结果吞掉，照旧弹一张新的（OCR medium）。
                            showUpdateSheet(r)
                        }
                    }
                }
            }
        }
    }

    /**
     * 展示「发现新版本」并给下载按钮。
     *
     * 跨渠道时明确写清方向：用户的实际流程是 正式版 → dev → 下一个正式版，
     * 不说清楚的话，dev 用户看到「正式发行版」会以为是降级。
     */
    private fun showUpdateSheet(r: com.coda.mobileui.core.UpdateChecker.Result) {
        val sheet = CodaSheet(this)
        sheet.bindUpdatePage(r)
        sheet.show()
    }

    /** 导入结果页：确认页与（卡片被关后）新开页共用同一份描述。 */
    private fun CodaSheet.bindImportResultPage(summary: String) {
        title("导入结果")
        primaryAction("知道了") { it.dismiss() }
        content { col ->
            col.addView(
                TextView(this@SettingsDetailActivity).apply {
                    text = summary
                    textSize = 14f
                },
            )
        }
    }

    /**
     * 「发现新版本」这一页的描述。
     *
     * 抽成独立函数，是因为它有两个承载方式：静默检查时新开一张卡片（[showUpdateSheet]），
     * 用户点「检查更新」时则在原来那张卡里换页（[checkUpdate]）——两种入口共用同一份
     * 标题、内容与按钮，避免改一处漏一处（#1097）。
     */
    private fun CodaSheet.bindUpdatePage(r: com.coda.mobileui.core.UpdateChecker.Result) {
        val checker = com.coda.mobileui.core.UpdateChecker
        val sizeMb = if (r.apkSize > 0) "%.1f MB".format(r.apkSize / 1024.0 / 1024.0) else "未知大小"

        // 启动时很可能已经后台下好了，那就只差一次点击，不必再下一次。
        // 只取一次：takeReady() 每次都要 stat 一遍包，标题和按钮各取一次会重复两次。
        val ready = SilentUpdater.takeReady()
        title(if (ready != null) "新版本已就绪" else "发现新版本")
        subtitle("${r.versionName} · $sizeMb")

        if (ready != null) {
            // 必须先设按钮再刷内容：CodaSheet 的页脚只在 show/refresh/navigate 时构建。
            // 反过来写按钮永远不会出现。
            primaryAction("立即安装") { s ->
                val ok =
                    com.coda.mobileui.core.UpdateInstaller
                        .install(this@SettingsDetailActivity, ready.second)
                // 整页换掉（标题也要变），走 navigate 而不是 refreshContent（#1097）。
                s.navigate {
                    title(if (ok) "已交给系统安装" else "无法拉起安装器")
                    content { col ->
                        col.addView(
                            sheetBodyText(
                                if (ok) {
                                    "已交给系统安装器，按提示完成安装。"
                                } else {
                                    "无法拉起安装器：请允许本应用「安装未知应用」。"
                                },
                            ),
                        )
                    }
                    secondaryAction("知道了") { it.dismiss() }
                }
            }
        } else {
            primaryAction("下载并安装") { startUpdateDownload(it, r) }
        }
        content { col ->
            if (r.crossesChannel) {
                col.addView(
                    sheetBodyText(
                        "这是${r.candidateChannelLabel}，当前安装的是${checker.channelLabel}。" +
                            "两个渠道的版本可以互相覆盖，装完不会丢数据。",
                    ),
                )
            }
            col.addView(sheetBodyText("版本号 ${r.versionCode}（当前 ${checker.currentVersionCode}）"))
            if (r.notes.isNotBlank()) {
                // 更新说明可能很长，截断到 600 字避免卡片被撑爆。
                col.addView(sheetBodyText(r.notes.replace("\r", "").take(600)))
                if (r.notes.length > 600) col.addView(sheetBodyText("…（说明过长已截断）"))
            }
        }
    }

    /** 在途更新下载的取消句柄（#776）：onDestroy 与卡片 dismiss 都会触发。 */
    private var updateDownloadCancel: com.coda.mobileui.core.Downloader.Cancel? = null

    /** 检查更新阶段的取消（OCR r9 medium）：与下载分开，互不误伤。 */
    private var updateCheckCancel: com.coda.mobileui.core.Downloader.Cancel? = null

    private fun startUpdateDownload(
        sheet: CodaSheet,
        r: com.coda.mobileui.core.UpdateChecker.Result,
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
        val cancel = com.coda.mobileui.core.Downloader.Cancel()
        updateDownloadCancel = cancel
        sheet.onDismiss {
            cancel.cancel()
            if (updateDownloadCancel === cancel) updateDownloadCancel = null
        }
        // 面板先建好再换页：navigate 要等旧内容淡出（Motion.STANDARD）才跑新的内容块，
        // 这期间下载已经开始。先建视图、写好第一行，换页只是把它挂上去。
        val panel = ProgressLogView(activity)
        panel.append("开始下载：版本 ${r.versionCode}（${r.versionName}）", emphasis = true)
        // 进度行原地更新：下载回调几百次，每次追加会把前面步骤挤掉。
        var progressLine: android.widget.TextView? = null
        // 一个进度行一个实例：换行（换源/重试/新阶段）即新建，乱序旧帧丢弃。
        var progress: DownloadProgress.ProgressLine? = null

        // 「发现新版本」→「正在下载」换的是整页（标题、按钮都要变），走 navigate 才有过渡。
        sheet.navigate {
            title("正在下载更新")
            subtitle(r.versionName)
            secondaryAction("取消") { it.dismiss() }
            content { col -> col.addView(panel.view) }
        }
        Bg.run {
            val file =
                com.coda.mobileui.core.UpdateInstaller.download(
                    activity,
                    r,
                    cancel = cancel,
                    onProgress = { done, total ->
                        runOnUiThread {
                            val p = panel
                            val line = progressLine
                            val tracker = progress
                            if (line != null && line.parent != null && tracker != null) {
                                // 已有行：乱序旧帧丢弃，不倒退。
                                val text = tracker.render(done, total) ?: return@runOnUiThread
                                line.text = text
                            } else {
                                // 新的一行（换源/重试/新阶段）：新阶段=新行，
                                // 天然是新的一轮，不用靠阈值猜重启。
                                val fresh =
                                    DownloadProgress
                                        .ProgressLine()
                                progress = fresh
                                // 新实例首帧必可渲染，不需要丢弃判定。
                                p.append(fresh.start(done, total))
                                progressLine = p.lastLine()
                            }
                        }
                    },
                    onLog = { msg ->
                        runOnUiThread {
                            // 行失效时 tracker 一起清掉：tracker 的生命周期恰等于这一行。
                            progressLine = null
                            progress = null
                            panel.append(msg)
                        }
                    },
                )
            runOnUiThread {
                if (updateDownloadCancel === cancel) updateDownloadCancel = null
                if (file == null) {
                    panel.finish()
                    panel.append("下载失败：可稍后重试，或到 Release 页面手动下载。", emphasis = true)
                    return@runOnUiThread
                }
                panel.append("已下载并通过校验：${file.name}", emphasis = true)
                panel.finish()
                val ok =
                    com.coda.mobileui.core.UpdateInstaller
                        .install(activity, file)
                if (ok) {
                    panel.append("已交给系统安装器，按提示完成安装。", emphasis = true)
                    panel.append("安装完成后旧版本的下载包会自动清理。")
                } else {
                    panel.append("无法拉起安装器：请确认已允许本应用「安装未知应用」。", emphasis = true)
                    panel.append("文件位置：${file.absolutePath}")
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
        var dontAskAgain = false
        // 卡片可能不是由这两个按钮关掉的：点外部、按返回都会 dismiss，
        // 那两条路不经过 primaryAction。开关此时已经被拨开，而 store 仍是关闭，
        // 不重绘就会停在「看起来开了、实际没开」的假状态上。
        var applied = false
        CodaSheet(this)
            .compact()
            .title("启用 Web UI 之前")
            .content { col ->
                col.addView(sheetBodyText("会话与消息来自本机 App，仅限局域网内访问。"))
                col.addView(
                    sheetBodyText(
                        "访问需携带本次运行的令牌；停止服务后令牌失效。" +
                            "链接等同于访问凭证，请勿公开分享。",
                    ),
                )
                col.addView(
                    CheckBox(this).apply {
                        text = "不再提示"
                        minHeight = dp(48)
                        setOnCheckedChangeListener { _, on -> dontAskAgain = on }
                    },
                )
            }.secondaryAction("取消") { sheet -> sheet.dismiss() }
            .primaryAction("启用") { sheet ->
                if (dontAskAgain) store.webUiNoticeDismissed = true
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
        into: CodaSheet? = null,
    ) {
        val sheet = into ?: CodaSheet(this)
        // 状态行先建好：navigate 的过渡窗口内 refreshContent 会被 applyNextPage 整页
        // 重建盖掉（快失败分支——目录已存在 / 环境不可用——几毫秒内就会撞上这个窗口，
        // 用户会停在「正在克隆到工作区…」）。先建视图，失败时只改它的文本。
        val statusText = sheetBodyText("正在克隆到工作区…")
        val startPage: CodaSheet.() -> Unit = {
            title("克隆 ${repo.name}")
            subtitle(repo.fullName)
            content { col -> col.addView(statusText) }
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
                    statusText.text = "目录已存在：${target.name}"
                }
                return@run
            }
            val env =
                com.coda.mobileui.core
                    .LinuxEnv(this)
            if (!env.isReady() && !env.ensureReady {}) {
                runOnUiThread {
                    statusText.text = "Linux 环境不可用，无法克隆"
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
                    sheet.refreshContent { col ->
                        col.addView(sheetBodyText("已克隆到 ${target.absolutePath}"))
                    }
                } else {
                    sheet.refreshContent { col ->
                        col.addView(
                            sheetBodyText(
                                "克隆失败：" + result.output.take(500).ifEmpty { "未知错误" },
                            ),
                        )
                    }
                }
            }
        }
    }

    /** 主色：色板选择 + 自定义颜色入口；选中即关闭自动取色、同步更换应用图标。 */
    private fun pickAccent() {
        val sheet = CodaSheet(this).title(getString(R.string.appearance_accent))
        sheet.content { col ->
            val grid =
                GridLayout(this).apply {
                    columnCount = 4
                    rowCount = 2
                }
            val cellSize = dp(48)
            SettingsStore.ACCENT_COLORS.forEachIndexed { index, color ->
                val cell = View(this)
                cell.layoutParams =
                    GridLayout.LayoutParams().apply {
                        width = cellSize
                        height = cellSize
                        setMargins(dp(8), dp(8), dp(8), dp(8))
                    }
                cell.background = accentSwatch(color, index == store.accentIndex && !store.autoColor)
                cell.contentDescription = SettingsStore.ACCENT_NAMES[index]
                cell.setOnClickListener {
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
                }
                grid.addView(cell)
            }
            col.addView(grid)
            // 当前自定义种子色的三段弧预览：让用户直接看到这套色板长什么样
            // （纯色圆点看不出容器色与整体观感）。
            SettingsStore.accentArgb(store.customAccentHex)?.let { seed ->
                val row =
                    LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = android.view.Gravity.CENTER_VERTICAL
                        setPadding(dp(8), dp(16), dp(8), 0)
                    }
                row.addView(
                    PaletteSwatchView(this).apply {
                        layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
                        setSeed(seed, store.paletteStyle)
                    },
                )
                row.addView(
                    TextView(this).apply {
                        text = "当前种子色预览 · ${PaletteStyleLabels.name(store.paletteStyle)}"
                        textSize = 13f
                        setPadding(dp(14), 0, 0, 0)
                        setTextColor(
                            PaletteColors.getColor(
                                this@SettingsDetailActivity,
                                com.google.android.material.R.attr.colorOnSurfaceVariant,
                                0xFF4A4A4A.toInt(),
                            ),
                        )
                    },
                )
                col.addView(row)
            }
            col.addView(
                Button(this).apply {
                    text = getString(R.string.appearance_accent_custom)
                    isAllCaps = false
                    setOnClickListener {
                        // 就地换成"自定义颜色"那一页，不关闭色板卡片
                        pickCustomAccent(sheet)
                    }
                },
                LinearLayout
                    .LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = dp(16) },
            )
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
        val sheet = CodaSheet(this).title("配色风格")
        sheet.content { col ->
            if (store.autoColor) {
                // 自动取色开着时系统壁纸取色会盖过种子色色板（BaseActivity 的 dynamicColor），
                // 风格暂时不起作用——在页面上说明，别让用户以为点了没反应。
                col.addView(
                    TextView(this).apply {
                        text = "自动取色已开启：配色风格只作用于手动选的主色，关闭自动取色后生效。"
                        textSize = 12f
                        setPadding(0, 0, 0, dp(8))
                        setTextColor(
                            PaletteColors.getColor(
                                this@SettingsDetailActivity,
                                com.google.android.material.R.attr.colorOnSurfaceVariant,
                                0xFF4A4A4A.toInt(),
                            ),
                        )
                    },
                )
            }
            com.coda.palette.PaletteStyle.entries.forEach { style ->
                val selected = style == store.paletteStyle
                val row =
                    LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = android.view.Gravity.CENTER_VERTICAL
                        setPadding(dp(4), dp(10), dp(4), dp(10))
                        isClickable = true
                    }
                val swatch =
                    PaletteSwatchView(this).apply {
                        layoutParams =
                            LinearLayout.LayoutParams(dp(44), dp(44))
                        setSeed(seed, style)
                    }
                row.addView(swatch)
                val texts =
                    LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(14), 0, 0, 0)
                    }
                texts.addView(
                    TextView(this).apply {
                        text = PaletteStyleLabels.name(style)
                        textSize = 16f
                        setTextColor(
                            PaletteColors.getColor(
                                this@SettingsDetailActivity,
                                com.google.android.material.R.attr.colorOnSurface,
                                0xFF1B1B1B.toInt(),
                            ),
                        )
                    },
                )
                texts.addView(
                    TextView(this).apply {
                        text = PaletteStyleLabels.description(style)
                        textSize = 12f
                        setTextColor(
                            PaletteColors.getColor(
                                this@SettingsDetailActivity,
                                com.google.android.material.R.attr.colorOnSurfaceVariant,
                                0xFF4A4A4A.toInt(),
                            ),
                        )
                    },
                )
                row.addView(texts)
                row.addView(
                    TextView(this).apply {
                        text = if (selected) "✓" else ""
                        textSize = 18f
                        setPadding(dp(14), 0, 0, 0)
                        setTextColor(
                            PaletteColors.getColor(
                                this@SettingsDetailActivity,
                                androidx.appcompat.R.attr.colorPrimary,
                                0xFF6750A4.toInt(),
                            ),
                        )
                    },
                )
                row.setOnClickListener {
                    if (style == store.paletteStyle) {
                        sheet.dismiss()
                        return@setOnClickListener
                    }
                    store.paletteStyle = style
                    sheet.dismiss()
                    recreate()
                }
                col.addView(row)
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

    /** 色板色块：圆形填充，选中时描边。 */
    private fun accentSwatch(
        color: Int,
        selected: Boolean,
    ): Drawable =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
            if (selected) {
                setStroke(
                    dp(3),
                    PaletteColors.getColor(
                        this@SettingsDetailActivity,
                        com.google.android.material.R.attr.colorOnSurface,
                        color,
                    ),
                )
            }
        }

    // 自定义颜色：输入 #RRGGBB，落到最接近的色板档位，主题与图标一起切换。

    //
    // 自定义颜色：输入 #RRGGBB，落到最接近的色板档位，主题与图标一起切换。
    //
    // [into] 不为空时表示就地换页（从色板卡片点"自定义"进来），复用那张卡片。
    //
    private fun pickCustomAccent(into: CodaSheet? = null) {
        val input =
            EditText(this).apply {
                hint = getString(R.string.appearance_accent_custom_hint)
                setText(store.customAccentHex.removePrefix("#"))
            }

        fun submit(s: CodaSheet) {
            val hex =
                input.text
                    .toString()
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
                input.error = "请输入 3 或 6 位十六进制颜色，例如 #6750A4 或 #FFF"
                return
            }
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
        if (into != null) {
            into.navigate {
                title(getString(R.string.appearance_accent_custom))
                secondaryAction(getString(android.R.string.cancel)) { it.dismiss() }
                content { col ->
                    col.addView(
                        input,
                        LinearLayout
                            .LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT,
                            ).apply { topMargin = dp(10) },
                    )
                }
                primaryAction(getString(android.R.string.ok)) { s -> submit(s) }
            }
            return
        }
        val sheet =
            CodaSheet(this)
                .compact()
                .title(getString(R.string.appearance_accent_custom))
                .secondaryAction(getString(android.R.string.cancel)) { it.dismiss() }
        sheet.content { col ->
            col.addView(
                input,
                LinearLayout
                    .LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = dp(10) },
            )
        }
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

    /** 选一个 OAuth 供应商，然后进授权面板。选完在同一张卡片里换页（#1097）。 */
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
     * 相邻行之间插一条与背景同色的细线把卡片断开。直接复用 SettingsViewBuilder
     * 的分组实现（它已经和 Lawnchair 的 PreferenceGroupItem 对齐），
     * 不另画一套，避免两处样式漂移。
     */
    private fun showAddProviderKind() {
        val sheet = CodaSheet(this).title("添加供应商").subtitle("先选类型，再填参数")
        sheet.content { col ->
            // 用 SettingRow + SettingsViewBuilder 渲染，自动获得分组圆角与分隔线。
            val group = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            col.addView(group)

            val rows = mutableListOf<SettingRow>()
            rows += SettingRow.Header("通用格式")
            rows += SettingRow.Value("OpenAI 兼容", "", "add_openai")
            rows += SettingRow.Value("Anthropic 兼容", "", "add_anthropic")
            rows += SettingRow.Value("OpenAI Responses", "", "add_openai_responses")
            rows += SettingRow.Header("OAuth 授权")
            rows += SettingRow.Value("OAuth 登录", "", "add_oauth")
            SettingsViewBuilder.render(
                this,
                group,
                rows,
                // 这张列表已经在 CodaSheet 的 content 里，而 CodaSheet 本身
                // 已经用 content_padding_h（16dp）做过左右留白。这里传 0 让卡片
                // 贴齐 sheet 留白：卡片内文字 = 内容区 16dp + settings_card_text_inset(16dp)
                // = 32dp，CodaSheet 会把标题同步缩进到 32dp，落在同一条竖线。
                horizontalInsetPx = 0,
                listener =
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
                                    showProviderEditor(sheet, null, t, providerKind)
                                }

                                "add_oauth" -> {
                                    showOAuthPicker(sheet)
                                }
                            }
                        }
                    },
            )
        }
        sheet.show()
    }

    /**
     * 选 OAuth 平台，在同一张卡片里换页（沿用 navigate 的过渡动画）。
     */
    private fun showOAuthPicker(sheet: CodaSheet) {
        val providers = OAuthProviders.all
        sheet.navigate {
            title("选择 OAuth 供应商")
            subtitle("授权后由本机网关托管")
            // navigate 开始时已把上一页的按钮字段清空，这一步本来就没有主按钮，不必再设。
            secondaryAction("返回") { self ->
                // 返回上一层：重建「选类型」页
                self.navigate { rebuildAddProviderKindPage() }
            }
            content { col ->
                val group =
                    LinearLayout(this@SettingsDetailActivity).apply {
                        orientation = LinearLayout.VERTICAL
                    }
                col.addView(group)
                val rows =
                    providers.map { p ->
                        SettingRow.Value(p.name, "${p.vendor} · ${p.note}", "oauth_pick:${p.id}")
                    }
                SettingsViewBuilder.render(
                    this@SettingsDetailActivity,
                    group,
                    rows,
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
                    horizontalInsetPx = 0,
                )
            }
        }
    }

    /**
     * 供应商编辑器，在同一张卡片里换页（沿用 navigate 的过渡动画）。
     *
     * 与 editProvider 的区别只有承载方式：这里不 new 一张新卡片，而是复用调用方的
     * 卡片换页；表单字段与保存逻辑完全一致，避免两套实现漂移。
     */
    private fun showProviderEditor(
        sheet: CodaSheet,
        existing: ProviderStore.Provider?,
        apiType: String,
        kind: ProviderStore.ProviderKind,
    ) {
        val kindOfRecord = existing?.kind ?: kind
        var typeOfRecord = existing?.apiType ?: apiType

        val idInput =
            EditText(this).apply {
                hint = "供应商 ID，仅英文，如 myai"
                setText(existing?.id ?: "")
                isEnabled = existing == null
            }
        val nameInput =
            EditText(this).apply {
                hint = "显示名称"
                setText(existing?.name ?: "")
            }
        val urlInput =
            EditText(this).apply {
                hint =
                    if (kindOfRecord == ProviderStore.ProviderKind.ASR) {
                        "转写端点，如 https://api.example.com/v1"
                    } else {
                        "API 端点，如 https://api.example.com/v1"
                    }
                setText(existing?.baseUrl ?: "")
                inputType = InputType.TYPE_TEXT_VARIATION_URI
            }
        val keyInput =
            EditText(this).apply {
                hint = "API Key"
                setText(existing?.apiKey ?: "")
            }
        val modelsInput =
            EditText(this).apply {
                hint =
                    if (kindOfRecord == ProviderStore.ProviderKind.ASR) {
                        "转写模型名，如 whisper-1；多个用英文逗号分隔"
                    } else {
                        "模型名，多个用英文逗号分隔"
                    }
                setText(existing?.models?.joinToString(",") ?: "")
            }

        val contextInput =
            EditText(this).apply {
                hint = "上下文窗口（tokens），如 128000；默认 200000"
                setText((existing?.contextWindow ?: 200000).toString())
                inputType = InputType.TYPE_CLASS_NUMBER
            }
        val imageBox =
            CheckBox(this).apply {
                text = "支持图片输入"
                isChecked = existing?.supportsImage ?: true
            }
        val videoBox =
            CheckBox(this).apply {
                text = "支持视频输入"
                isChecked = existing?.supportsVideo ?: false
            }
        val audioBox =
            CheckBox(this).apply {
                text = "支持音频输入"
                isChecked = existing?.supportsAudio ?: false
            }
        val pdfBox =
            CheckBox(this).apply {
                text = "支持 PDF 输入"
                isChecked = existing?.supportsPdf ?: true
            }
        val toolBox =
            CheckBox(this).apply {
                text = "支持工具调用"
                isChecked = existing?.supportsToolCall ?: true
            }

        // 表单这一页的描述单独拎出来：接口类型选择器要从这一页换页出去、再换回来（#1097）。
        // 变量先声明后赋值，是因为选择器要能反过来重建这一页。
        var formPage: (CodaSheet.() -> Unit)? = null
        val typeSelector =
            apiTypeSelector(
                typeOfRecord,
                into = sheet,
                back = { self -> formPage?.let { page -> self.navigate(page) } },
            ) { typeOfRecord = it }

        formPage = {
            title(
                when {
                    existing != null -> "编辑供应商"
                    kindOfRecord == ProviderStore.ProviderKind.ASR -> "添加 ASR 供应商"
                    else -> "添加 LLM 供应商"
                },
            )
            subtitle("接口类型：$typeOfRecord")
            secondaryAction("取消") { it.dismiss() }
            content { col ->
                col.removeAllViews()
                col.addView(typeSelector)
                col.addView(idInput)
                col.addView(nameInput)
                col.addView(urlInput)
                col.addView(keyInput)
                col.addView(modelsInput)
                if (kindOfRecord == ProviderStore.ProviderKind.LLM) col.addView(contextInput)
                if (kindOfRecord == ProviderStore.ProviderKind.LLM) col.addView(imageBox)
                if (kindOfRecord == ProviderStore.ProviderKind.LLM) col.addView(videoBox)
                if (kindOfRecord == ProviderStore.ProviderKind.LLM) col.addView(audioBox)
                if (kindOfRecord == ProviderStore.ProviderKind.LLM) col.addView(pdfBox)
                if (kindOfRecord == ProviderStore.ProviderKind.LLM) col.addView(toolBox)
            }
            primaryAction("保存") { s ->
                val id = idInput.text.toString().trim()
                val models =
                    modelsInput.text
                        .toString()
                        .split(',', '，')
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                        .toMutableList()
                if (id.isEmpty() || models.isEmpty()) {
                    snack("供应商 ID 与至少一个模型名不能为空")
                } else {
                    val list = ProviderStore.load(this@SettingsDetailActivity)
                    list.removeAll { it.id == id }
                    list.add(
                        ProviderStore.Provider(
                            id = id,
                            name =
                                nameInput.text
                                    .toString()
                                    .trim()
                                    .ifEmpty { id },
                            apiType = typeOfRecord.ifEmpty { "openai-chat-completions" },
                            baseUrl = ProviderStore.normalizeBaseUrl(urlInput.text.toString(), typeOfRecord),
                            // 内核的 access.apiKey 是非空必填：留空会让整条供应商在注册阶段被跳过，
                            // 模型随之消失。无鉴权的本地网关也必须有字符串占位。
                            apiKey =
                                keyInput.text
                                    .toString()
                                    .trim()
                                    .ifEmpty { "coda-no-key" },
                            models = models,
                            contextWindow =
                                contextInput.text
                                    .toString()
                                    .trim()
                                    .toIntOrNull()
                                    ?.coerceAtLeast(1)
                                    ?: 200000,
                            supportsImage = imageBox.isChecked,
                            supportsVideo = videoBox.isChecked,
                            supportsAudio = audioBox.isChecked,
                            supportsPdf = pdfBox.isChecked,
                            supportsToolCall = toolBox.isChecked,
                            kind = kindOfRecord,
                            origin = existing?.origin ?: ProviderStore.ProviderOrigin.MANUAL,
                        ),
                    )
                    ProviderStore.save(this@SettingsDetailActivity, list)
                    // 写盘后作废快照，否则页面会继续显示旧列表（#615）。
                    SettingsData.invalidateSnapshots(SnapshotKeys.PROVIDERS)
                    s.dismiss()
                    applyProviderChange()
                }
            }
        }
        if (sheet.isShowing) {
            // 从「选类型」那张卡进来：同一张卡换页，不关卡片再开一张（#1097）。
            sheet.navigate { formPage?.invoke(this) }
        } else {
            // 兜底：navigate 只对已显示的卡片有效，没显示就直接渲染再 show。
            formPage?.invoke(sheet)
            sheet.show()
        }
    }

    /**
     * 把「选类型」那一页的内容填回一张卡片（供 navigate 里重建用）。
     *
     * 写成 CodaSheet 的扩展函数：title / subtitle / secondaryAction / content
     * 都是 CodaSheet 的成员，不在扩展接收者上调用会全部解析不到。
     */
    private fun CodaSheet.rebuildAddProviderKindPage() {
        val sheet = this
        title("添加供应商")
        subtitle("先选类型，再填参数")
        secondaryAction("取消") { it.dismiss() }
        content { col ->
            val group =
                LinearLayout(this@SettingsDetailActivity).apply {
                    orientation = LinearLayout.VERTICAL
                }
            col.addView(group)
            val rows = mutableListOf<SettingRow>()
            rows += SettingRow.Header("通用格式")
            rows += SettingRow.Value("OpenAI 兼容", "chat/completions 格式，最常见的端点", "add_openai")
            rows += SettingRow.Value("Anthropic 兼容", "messages 格式", "add_anthropic")
            rows += SettingRow.Value("OpenAI Responses", "responses 格式", "add_openai_responses")
            rows += SettingRow.Header("OAuth 授权")
            rows += SettingRow.Value("OAuth 登录", "扫码或跳转授权，凭据由本机网关托管", "add_oauth")
            SettingsViewBuilder.render(
                this@SettingsDetailActivity,
                group,
                rows,
                listener =
                    object : SettingsActionListener {
                        override fun onRadioSelect(key: String) = Unit

                        override fun onToggleChange(
                            key: String,
                            checked: Boolean,
                        ) = Unit

                        override fun onValueClick(key: String) {
                            when (key) {
                                "add_openai", "add_anthropic", "add_openai_responses" -> {
                                    val t =
                                        when (key) {
                                            "add_anthropic" -> "anthropic-messages"
                                            "add_openai_responses" -> "openai-responses"
                                            else -> "openai-chat-completions"
                                        }
                                    showProviderEditor(sheet, null, t, providerKind)
                                }

                                "add_oauth" -> {
                                    showOAuthPicker(sheet)
                                }
                            }
                        }
                    },
                // 本列表已在 CodaSheet 的内容区里，那层已有 content_padding_h（16dp）留白；
                // 这里传 0 让卡片内文字（+16dp 卡片内距 = 32dp）与缩进后的 sheet 标题对齐。
                horizontalInsetPx = 0,
            )
        }
    }

    /**
     * 接口类型选择器。允许创建后再切换，避免选错一次就只能删掉重建。
     *
     * [into] 是承载编辑表单的那张卡片：给了就在同一张卡里换页选类型、选完换回来，
     * 不再叠一张选择卡（#1097）。[back] 用来把表单那一页重建回去。
     */
    private fun apiTypeSelector(
        initial: String,
        into: CodaSheet? = null,
        back: ((CodaSheet) -> Unit)? = null,
        onChanged: (String) -> Unit,
    ): TextView {
        var current = initial
        return TextView(this).apply {
            text = "接口类型：$current（点击切换）"
            textSize = 13f
            setPadding(0, dp(6), 0, dp(2))
            setOnClickListener {
                val options =
                    listOf(
                        "openai-chat-completions" to "OpenAI 兼容（chat/completions）",
                        "anthropic-messages" to "Anthropic 兼容（messages）",
                        "openai-responses" to "OpenAI Responses（responses）",
                    )
                val sheet = into ?: CodaSheet(this@SettingsDetailActivity)
                val pickPage: CodaSheet.() -> Unit = {
                    title("接口类型")
                    // 用户手势（遮罩/返回）退回表单那一页，而不是把整张编辑卡关掉：
                    // 表单里已填的 ID/端点/密钥还在，误触一次不必全部重打。
                    // 只有真的有上一页可退时才接管关闭手势：独立模式下若把 dismiss
                    // 重定向给自己（dismiss → onCloseRequest → dismiss）会无限递归。
                    if (back != null) onCloseRequest { back(sheet) }
                    content { col ->
                        col.removeAllViews()
                        options.forEach { (value, label) ->
                            col.addView(
                                TextView(this@SettingsDetailActivity).apply row@{
                                    text = if (value == current) "$label · 当前" else label
                                    textSize = 15f
                                    setPadding(0, dp(12), 0, dp(12))
                                    setOnClickListener {
                                        current = value
                                        onChanged(value)
                                        // 显式标到这一行上：外层还有一层 apply（选择器本身），
                                        // 裸 this@apply 会有歧义（编译告警，语义也容易改错）。
                                        this@row.text = "接口类型：$value（点击切换）"
                                        // 选完回到表单那一页，同一张卡片换页（#1097）。
                                        if (back != null) back(sheet) else sheet.dismiss()
                                    }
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
        }
    }

    /**
     * 编辑输入能力。OAuth 供应商没有手填表单，但图片/视频/音频/PDF 的声明
     * 仍要能改：不同模型对这些输入的支持并不一致，缺了这个入口就只能用默认值。
     */
    private fun editProviderCapabilities(id: String) {
        val list = ProviderStore.load(this)
        val provider = list.firstOrNull { it.id == id } ?: return
        val imageBox =
            CheckBox(this).apply {
                text = "支持图片输入"
                isChecked = provider.supportsImage
            }
        val videoBox =
            CheckBox(this).apply {
                text = "支持视频输入"
                isChecked = provider.supportsVideo
            }
        val audioBox =
            CheckBox(this).apply {
                text = "支持音频输入"
                isChecked = provider.supportsAudio
            }
        val pdfBox =
            CheckBox(this).apply {
                text = "支持 PDF 输入"
                isChecked = provider.supportsPdf
            }
        val toolBox =
            CheckBox(this).apply {
                text = "支持工具调用"
                isChecked = provider.supportsToolCall
            }
        CodaSheet(this)
            .title("${provider.name} 的输入能力")
            .subtitle("按模型实际支持的类型勾选")
            .content { col ->
                col.addView(imageBox)
                col.addView(videoBox)
                col.addView(audioBox)
                col.addView(pdfBox)
                col.addView(toolBox)
            }.primaryAction("保存") { sheet ->
                provider.supportsImage = imageBox.isChecked
                provider.supportsVideo = videoBox.isChecked
                provider.supportsAudio = audioBox.isChecked
                provider.supportsPdf = pdfBox.isChecked
                provider.supportsToolCall = toolBox.isChecked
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
    ) {
        // 编辑已有供应商时，沿用它的类型；新增时用调用方指定的类型。
        val kindOfRecord = existing?.kind ?: kind
        var typeOfRecord = existing?.apiType ?: apiType

        val idInput =
            EditText(this).apply {
                hint = "供应商 ID，仅英文，如 myai"
                setText(existing?.id ?: "")
                isEnabled = existing == null
            }
        val nameInput =
            EditText(this).apply {
                hint = "显示名称"
                setText(existing?.name ?: "")
            }
        val urlInput =
            EditText(this).apply {
                // ASR 只要一个能收 /v1/audio/transcriptions 的端点，与 LLM 同形。
                hint =
                    if (kindOfRecord == ProviderStore.ProviderKind.ASR) {
                        "转写端点，如 https://api.example.com/v1"
                    } else {
                        "API 端点，如 https://api.example.com/v1"
                    }
                setText(existing?.baseUrl ?: "")
                inputType = InputType.TYPE_TEXT_VARIATION_URI
            }
        val keyInput =
            EditText(this).apply {
                hint = "API Key"
                setText(existing?.apiKey ?: "")
            }
        val modelsInput =
            EditText(this).apply {
                hint =
                    if (kindOfRecord == ProviderStore.ProviderKind.ASR) {
                        "转写模型名，如 whisper-1；多个用英文逗号分隔"
                    } else {
                        "模型名，多个用英文逗号分隔"
                    }
                setText(existing?.models?.joinToString(",") ?: "")
            }
        val contextInput =
            EditText(this).apply {
                hint = "上下文窗口（tokens），如 128000；默认 200000"
                setText((existing?.contextWindow ?: 200000).toString())
                inputType = InputType.TYPE_CLASS_NUMBER
            }
        val imageBox =
            CheckBox(this).apply {
                text = "支持图片输入"
                isChecked = existing?.supportsImage ?: true
            }
        val videoBox =
            CheckBox(this).apply {
                text = "支持视频输入"
                isChecked = existing?.supportsVideo ?: false
            }
        val audioBox =
            CheckBox(this).apply {
                text = "支持音频输入"
                isChecked = existing?.supportsAudio ?: false
            }
        val pdfBox =
            CheckBox(this).apply {
                text = "支持 PDF 输入"
                isChecked = existing?.supportsPdf ?: true
            }
        val toolBox =
            CheckBox(this).apply {
                text = "支持工具调用"
                isChecked = existing?.supportsToolCall ?: true
            }

        // 接口类型不再让用户手填：路由已经按类型决定了，多一个输入框只会被填错。
        // 仍然留一行可点切换，方便排查（点开在同一张卡里换页，见 apiTypeSelector）。
        var formPage: (CodaSheet.() -> Unit)? = null
        val sheet = CodaSheet(this)
        val apiTypeLabel =
            apiTypeSelector(
                typeOfRecord,
                into = sheet,
                back = { self -> formPage?.let { page -> self.navigate(page) } },
            ) { typeOfRecord = it }

        formPage = {
            title(
                when {
                    existing != null -> "编辑供应商"
                    kindOfRecord == ProviderStore.ProviderKind.ASR -> "添加 ASR 供应商"
                    else -> "添加 LLM 供应商"
                },
            )
            secondaryAction("取消") { it.dismiss() }
            if (existing != null) {
                headerAction("删除") { s ->
                    // 就地换页到确认页，复用标准卡片切换动画。
                    confirmDeleteProvider(existing, into = s)
                }
            }
            content { col ->
                col.removeAllViews()
                col.addView(apiTypeLabel)
                col.addView(idInput)
                col.addView(nameInput)
                col.addView(urlInput)
                col.addView(keyInput)
                col.addView(modelsInput)
                if (kindOfRecord == ProviderStore.ProviderKind.LLM) col.addView(contextInput)
                if (kindOfRecord == ProviderStore.ProviderKind.LLM) col.addView(imageBox)
                if (kindOfRecord == ProviderStore.ProviderKind.LLM) col.addView(videoBox)
                if (kindOfRecord == ProviderStore.ProviderKind.LLM) col.addView(audioBox)
                if (kindOfRecord == ProviderStore.ProviderKind.LLM) col.addView(pdfBox)
                if (kindOfRecord == ProviderStore.ProviderKind.LLM) col.addView(toolBox)
                // ASR 供应商多一个测试入口：录一段音直接打这个端点，
                // 把识别结果或失败原因就地显示。聊天框不接这条通路，
                // 所以这是唯一能验证配置是否可用的地方。
                if (kindOfRecord == ProviderStore.ProviderKind.ASR) {
                    col.addView(
                        TextView(this@SettingsDetailActivity).apply {
                            text = "填完保存后可用下方测试验证端点与密钥是否可用。"
                            textSize = 12f
                            setTextColor(onSurfaceVariantColor())
                            setPadding(0, dp(8), 0, 0)
                        },
                    )
                    val testBtn =
                        com.google.android.material.button
                            .MaterialButton(
                                this@SettingsDetailActivity,
                                null,
                                com.google.android.material.R.attr.materialButtonOutlinedStyle,
                            ).apply {
                                text = "保存并测试"
                                setPadding(0, dp(4), 0, dp(4))
                            }
                    testBtn.setOnClickListener {
                        // 先落库再测：用户在表单里改过的端点/密钥应该立即生效，
                        // 否则测的还是旧配置，结论没有意义。
                        val id = idInput.text.toString().trim()
                        val models =
                            modelsInput.text
                                .toString()
                                .split(',', '，')
                                .map { it.trim() }
                                .filter { it.isNotEmpty() }
                                .toMutableList()
                        if (id.isEmpty() || models.isEmpty()) {
                            snack("供应商 ID 与至少一个模型名不能为空")
                            return@setOnClickListener
                        }
                        val list = ProviderStore.load(this@SettingsDetailActivity)
                        list.removeAll { it.id == id }
                        val record =
                            ProviderStore.Provider(
                                id = id,
                                name =
                                    nameInput.text
                                        .toString()
                                        .trim()
                                        .ifEmpty { id },
                                apiType = typeOfRecord.ifEmpty { "openai-chat-completions" },
                                baseUrl = ProviderStore.normalizeBaseUrl(urlInput.text.toString(), typeOfRecord),
                                // 内核的 access.apiKey 是非空必填：留空会让整条供应商在注册阶段被跳过，
                                // 模型随之消失。无鉴权的本地网关也必须有字符串占位。
                                apiKey =
                                    keyInput.text
                                        .toString()
                                        .trim()
                                        .ifEmpty { "coda-no-key" },
                                models = models,
                                contextWindow =
                                    contextInput.text
                                        .toString()
                                        .trim()
                                        .toIntOrNull()
                                        ?.coerceAtLeast(1)
                                        ?: 200000,
                                supportsImage = imageBox.isChecked,
                                supportsVideo = videoBox.isChecked,
                                supportsAudio = audioBox.isChecked,
                                supportsPdf = pdfBox.isChecked,
                                supportsToolCall = toolBox.isChecked,
                                kind = kindOfRecord,
                                origin = existing?.origin ?: ProviderStore.ProviderOrigin.MANUAL,
                            )
                        list.add(record)
                        ProviderStore.save(this@SettingsDetailActivity, list)
                        // 写盘后作废快照，否则页面会继续显示旧列表（#615）。
                        SettingsData.invalidateSnapshots(SnapshotKeys.PROVIDERS)
                        startAsrTest(record)
                    }
                    col.addView(testBtn)
                }
            }
            primaryAction("保存") { s ->
                val id = idInput.text.toString().trim()
                val models =
                    modelsInput.text
                        .toString()
                        .split(',', '，')
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                        .toMutableList()
                if (id.isEmpty() || models.isEmpty()) {
                    snack("供应商 ID 与至少一个模型名不能为空")
                } else {
                    val list = ProviderStore.load(this@SettingsDetailActivity)
                    list.removeAll { it.id == id }
                    list.add(
                        ProviderStore.Provider(
                            id = id,
                            name =
                                nameInput.text
                                    .toString()
                                    .trim()
                                    .ifEmpty { id },
                            apiType = typeOfRecord.ifEmpty { "openai-chat-completions" },
                            baseUrl = ProviderStore.normalizeBaseUrl(urlInput.text.toString(), typeOfRecord),
                            // 内核的 access.apiKey 是非空必填：留空会让整条供应商在注册阶段被跳过，
                            // 模型随之消失。无鉴权的本地网关也必须有字符串占位。
                            apiKey =
                                keyInput.text
                                    .toString()
                                    .trim()
                                    .ifEmpty { "coda-no-key" },
                            models = models,
                            contextWindow =
                                contextInput.text
                                    .toString()
                                    .trim()
                                    .toIntOrNull()
                                    ?.coerceAtLeast(1)
                                    ?: 200000,
                            supportsImage = imageBox.isChecked,
                            supportsVideo = videoBox.isChecked,
                            supportsAudio = audioBox.isChecked,
                            supportsPdf = pdfBox.isChecked,
                            supportsToolCall = toolBox.isChecked,
                            kind = kindOfRecord,
                            // 手填的一律是 MANUAL；OAuth 的那条由 OAuthLogin 落库时自己标 OAUTH，
                            // 这里覆盖掉会把它降级成普通供应商，所以保留原值。
                            origin = existing?.origin ?: ProviderStore.ProviderOrigin.MANUAL,
                        ),
                    )
                    ProviderStore.save(this@SettingsDetailActivity, list)
                    // 写盘后作废快照，否则页面会继续显示旧列表（#615）。
                    SettingsData.invalidateSnapshots(SnapshotKeys.PROVIDERS)
                    s.dismiss()
                    applyProviderChange()
                }
            }
        }
        // 这张卡还没显示过：直接按字段渲染再 show。navigate 只对已显示的卡片有效
        // （它要靠现有的内容列做淡出），这里用它会静默什么都不做、卡片永远不出现。
        formPage?.invoke(sheet)
        sheet.show()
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
            CodaSheet(this)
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
        sheet.content { col ->
            val group = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            col.addView(group)
            SettingsViewBuilder.render(
                this,
                group,
                rows,
                listener =
                    object : SettingsActionListener {
                        override fun onRadioSelect(key: String) = Unit

                        override fun onToggleChange(
                            key: String,
                            checked: Boolean,
                        ) = Unit

                        override fun onValueClick(key: String) {
                            when (key) {
                                // 菜单 → 录音页是同一张卡片换页，不再关一张开一张（#1097）。
                                "asr_live" -> startAsrTest(provider, live = true, into = sheet)

                                "asr_once" -> startAsrTest(provider, live = false, into = sheet)
                            }
                        }
                    },
                horizontalInsetPx = 0,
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
     * 所有 ASR 任务（含录音器、WebSocket 会话）一起收干净。
     */
    private val asrScope =
        kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main.immediate,
        )

    /** 本页正在跑的识别任务；换页或取消时一起取消。 */
    private var asrJob: kotlinx.coroutines.Job? = null

    /**
     * 当前这一轮一次性识别的身份标记。
     *
     * 卡片被复用后 onDismiss 链会叠加（CodaSheet 的 onDismiss 是累加不是覆盖）：
     * 上一轮的关闭回调还拿着 keepIdentifying=false，却读共享的 asrJob 字段，
     * 会把新一轮正在跑的识别任务取消掉（OCR high）。只让属于当前这一轮的回调动手。
     */
    private var asrRunToken: Any? = null

    /** 权限申请返回后要接着测的供应商。 */
    private var pendingAsrTest: ProviderStore.Provider? = null

    /** 权限申请返回后要接着测的模式（实时 / 一次性）。 */
    private var pendingAsrLive: Boolean = false

    /**
     * 权限申请返回后要接着用的卡片。
     *
     * 菜单那张卡在等权限期间仍然开着（没有关掉），结果必须换到它里面，
     * 否则会在菜单卡之上再叠一张录音卡——正是本 Issue 要消掉的「闪断 + 叠卡」。
     */
    private var pendingAsrSheet: CodaSheet? = null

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
        into: CodaSheet? = null,
    ) {
        if (asrJob?.isActive == true) {
            snack("已有一个录音正在进行")
            return
        }
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            pendingAsrTest = provider
            pendingAsrLive = live
            // 卡片在等权限期间一直开着，回来时接着用同一张；已经关掉了就传 null，
            // 让录音页自己新开一张（不能对已关闭的卡片 navigate，它会直接返回）。
            pendingAsrSheet = into?.takeIf { it.isShowing }
            requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), REQ_ASR_AUDIO)
            return
        }
        val model = provider.models.firstOrNull().orEmpty()
        if (live && !asrClient.supportsStreaming(provider)) {
            showAsrResult(provider, model, AsrTester.Result.Fail("这个供应商不支持实时识别，请用「录完再识别」"))
            return
        }
        AppLog.i("AsrUi", "启动测试：provider=${provider.id} live=$live model=$model")
        if (live) startLiveAsr(provider, into) else startOnceAsr(provider, model, into)
    }

    /** 一次性模式：录成 wav，停止后上传或推流。 */
    private fun startOnceAsr(
        provider: ProviderStore.Provider,
        model: String,
        into: CodaSheet? = null,
    ) {
        // 传进来的卡可能已被用户关掉：对已关的卡 navigate 是空操作，录音却在后台
        // 开始了（没有界面也没有取消入口）。已关时改新开一张（OCR medium）。
        val showIn = into?.takeIf { it.isShowing }
        val sheet = showIn ?: CodaSheet(this)
        val statusText =
            TextView(this).apply {
                text = "正在录音…说一句话后点「停止并识别」"
                textSize = 14f
                setTextColor(onSurfaceColor())
                setPadding(0, dp(8), 0, dp(8))
            }
        // 用信号控制「什么时候停」，而不是让 UI 直接碰录音器。
        val stop = kotlinx.coroutines.CompletableDeferred<Unit>()
        // 这一轮的身份标记：卡片复用后 onDismiss 链会叠加，旧闭包不能拿共享 asrJob 去取消新一轮（OCR high）。
        val runToken = Any()
        asrRunToken = runToken
        // 任意关闭路径都要收尾：返回键 / 点卡片外区域不会走这两个按钮回调，
        // 之前那种情况下 stop 永不 complete，录音会一直跑到 MAX_RECORD_MS（#607）。
        // 用意图标记区分「停止并识别」与「其它关闭」：前者要留着任务去上传，
        // 只看 isActive 会把它一起取消掉。
        var keepIdentifying = false
        val recordPage: CodaSheet.() -> Unit = {
            title("录完再识别")
            subtitle(asrClient.describe(provider))
            content { col -> col.addView(statusText) }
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
                    content { col ->
                        col.addView(
                            TextView(this@SettingsDetailActivity).apply {
                                text = "已录完，正在上传并识别…"
                                textSize = 14f
                                setTextColor(onSurfaceVariantColor())
                                setPadding(0, dp(8), 0, dp(8))
                            },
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
                // 结果页复用同一张卡片（「识别中」→「识别成功」），卡片全程不关。
                showAsrResult(provider, model, result, into = sheet)
            }
    }

    /** 实时模式：边说边出字。collect 这个 Flow 就是「开始」，取消就是「停止」。 */
    private fun startLiveAsr(
        provider: ProviderStore.Provider,
        into: CodaSheet? = null,
    ) {
        val model = provider.models.firstOrNull().orEmpty()
        // 同 startOnceAsr：传进来的卡已被关掉时不能依赖 navigate（空操作），改新开一张。
        val showIn = into?.takeIf { it.isShowing }
        val sheet = showIn ?: CodaSheet(this)
        val liveText =
            TextView(this).apply {
                text = ""
                textSize = 16f
                setTextColor(onSurfaceColor())
                setPadding(0, dp(8), 0, dp(8))
            }
        val statusText =
            TextView(this).apply {
                text = "正在连接…"
                textSize = 12f
                setTextColor(onSurfaceVariantColor())
            }
        val livePage: CodaSheet.() -> Unit = {
            title("实时识别")
            subtitle(asrClient.describe(provider))
            content { col ->
                col.addView(liveText)
                col.addView(statusText)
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
                if (asrJob?.isActive == true) {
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
                        statusText.text = "正在录音…说完点「结束」"
                        liveText.text =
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
                    AppLog.i("AsrUi", "实时识别出错：${e.javaClass.simpleName}: ${e.message}")
                    if (!isFinishing && !isDestroyed) {
                        showAsrResult(
                            provider,
                            model,
                            AsrTester.Result.Fail(e.message ?: e.javaClass.simpleName),
                            into = sheet,
                        )
                    }
                }
            }
    }

    private fun onSurfaceColor(): Int =
        PaletteColors.getColor(
            this,
            com.google.android.material.R.attr.colorOnSurface,
            android.graphics.Color.BLACK,
        )

    private fun onSurfaceVariantColor(): Int =
        PaletteColors.getColor(
            this,
            com.google.android.material.R.attr.colorOnSurfaceVariant,
            android.graphics.Color.GRAY,
        )

    /** 把测试结果摊开显示：成功给文本，失败给具体原因。 */
    private fun showAsrResult(
        provider: ProviderStore.Provider,
        model: String,
        result: AsrTester.Result,
        into: CodaSheet? = null,
    ) {
        val body =
            TextView(this).apply {
                textSize = 14f
                setTextColor(
                    PaletteColors.getColor(
                        this@SettingsDetailActivity,
                        com.google.android.material.R.attr.colorOnSurface,
                        android.graphics.Color.BLACK,
                    ),
                )
                setTextIsSelectable(true)
                setPadding(0, dp(8), 0, dp(8))
            }
        val meta =
            TextView(this).apply {
                textSize = 12f
                setTextColor(
                    PaletteColors.getColor(
                        this@SettingsDetailActivity,
                        com.google.android.material.R.attr.colorOnSurfaceVariant,
                        android.graphics.Color.GRAY,
                    ),
                )
            }
        when (result) {
            is AsrTester.Result.Ok -> {
                body.text = result.text
                meta.text = "耗时 ${result.elapsedMs} ms · 端点 ${AsrTester.endpoint(provider.baseUrl)}"
            }

            is AsrTester.Result.Fail -> {
                body.text = result.reason
                meta.text = "端点 ${AsrTester.endpoint(provider.baseUrl)}"
            }
        }
        val resultPage: CodaSheet.() -> Unit = {
            title(if (result is AsrTester.Result.Ok) "识别成功" else "测试失败")
            subtitle("${provider.name} · ${model.ifEmpty { "未填模型" }}")
            content { col ->
                col.addView(body)
                col.addView(meta)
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
            val fresh = CodaSheet(this@SettingsDetailActivity)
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
        if (granted) {
            startAsrTest(target, pendingAsrLive, into?.takeIf { it.isShowing })
        } else {
            showAsrResult(
                target,
                target.models.firstOrNull().orEmpty(),
                AsrTester.Result.Fail(
                    "没有录音权限。测试必须现场录音，请在系统设置里允许本应用录音后重试。",
                ),
                into = into?.takeIf { it.isShowing },
            )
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
        into: CodaSheet? = null,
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
        val nameInput =
            EditText(this).apply {
                hint = "名称，仅字母、数字、- 与 _"
                setText(item?.name ?: "")
                isEnabled = item == null
            }
        val descInput =
            EditText(this).apply {
                hint = "描述"
                setText(item?.description ?: "")
            }
        val bodyInput =
            EditText(this).apply {
                hint = "正文，支持 Markdown"
                setText(item?.body ?: "")
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                minLines = 6
                gravity = android.view.Gravity.TOP or android.view.Gravity.START
            }
        val sheet =
            CodaSheet(this)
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
        sheet.content { col ->
            col.addView(nameInput)
            col.addView(descInput)
            col.addView(bodyInput)
        }
        sheet.primaryAction("保存") { s ->
            val err =
                AgentAssets.save(
                    this,
                    kind,
                    nameInput.text.toString().trim(),
                    descInput.text.toString().trim(),
                    bodyInput.text.toString(),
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
        val store = AutomationStore(applicationContext)
        val row = store.getRow(id)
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
            CodaSheet(this)
                .title(title)
                .subtitle(
                    (if (enabled) "启用中" else "已停用") + " · 已运行 $runCount 次",
                )
        sheet.content { col ->
            val neutral =
                PaletteColors.getColor(
                    this,
                    com.google.android.material.R.attr.colorOnSurfaceVariant,
                    android.graphics.Color.GRAY,
                )
            col.addView(
                TextView(this).apply {
                    text = detail
                    textSize = 14f
                    setTextColor(neutral)
                    setPadding(0, dp(10), 0, dp(4))
                },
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
        Bg.run {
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
        into: CodaSheet? = null,
    ) {
        sheetConfirm("删除任务", "确定删除「$title」？此操作不可恢复。", "删除", into = into) {
            Bg.run {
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
        var dontAskAgain = false
        var applied = false
        CodaSheet(this)
            .compact()
            .title("启用手机控制之前")
            .content { col ->
                col.addView(
                    sheetBodyText("开启后，Agent 可以在对话中读取屏幕内容并执行点击、输入、滑动、截图。"),
                )
                col.addView(
                    CheckBox(this).apply {
                        text = "不再提示"
                        minHeight = dp(48)
                        setOnCheckedChangeListener { _, on -> dontAskAgain = on }
                    },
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
                if (dontAskAgain && PhoneControl.isEnabled(this)) {
                    store.phoneControlNoticeDismissed = true
                }
            }.onDismiss {
                // 勾了「不再提示」却没有选择启用（取消 / 点外部 / 返回）：那是用户
                // 对这张卡片的明确选择，与「是否现在启用」是两件事，照样记住。
                if (dontAskAgain && !applied) store.phoneControlNoticeDismissed = true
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
            CodaSheet(this)
                .title(entry.event)
        sheet.content { col ->
            val neutral =
                PaletteColors.getColor(
                    this,
                    com.google.android.material.R.attr.colorOnSurfaceVariant,
                    android.graphics.Color.GRAY,
                )
            col.addView(
                TextView(this).apply {
                    text = detail
                    textSize = 14f
                    setTextColor(neutral)
                    setPadding(0, dp(10), 0, dp(4))
                },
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
        into: CodaSheet? = null,
    ) {
        val matcherInput = EditText(this).apply { hint = "匹配条件，可选，如工具名前缀" }
        val commandInput =
            EditText(this).apply {
                hint = "命令，如 echo hook-ok"
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                minLines = 2
            }
        val timeoutInput =
            EditText(this).apply {
                hint = "超时毫秒，可选，默认 60000"
                inputType = InputType.TYPE_CLASS_NUMBER
            }

        val sheet = into ?: CodaSheet(this)
        val formPage: CodaSheet.() -> Unit = {
            title("添加钩子 · $event")
            secondaryAction("取消") { it.dismiss() }
            content { col ->
                col.removeAllViews()
                col.addView(matcherInput)
                col.addView(commandInput)
                col.addView(timeoutInput)
            }
            // 主按钮必须写在这一页的描述里：navigate 会把上一页的按钮字段清空再跑
            // 这段 block，放在 navigate 之后设会被随后的重建抹掉。
            primaryAction("保存") { s ->
                val matcher =
                    matcherInput.text
                        .toString()
                        .trim()
                        .takeIf { it.isNotEmpty() }
                val command = commandInput.text.toString().trim()
                val timeout =
                    timeoutInput.text
                        .toString()
                        .trim()
                        .toLongOrNull()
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
        CodaSheet(this)
            .compact()
            .title("开源许可")
            .content { col ->
                val neutral =
                    PaletteColors.getColor(
                        this,
                        com.google.android.material.R.attr.colorOnSurfaceVariant,
                        android.graphics.Color.GRAY,
                    )
                col.addView(
                    TextView(this).apply {
                        text =
                            "Coda 以 AGPL-3.0 许可证发布。\n\n" +
                            "内置运行时内核来自 zCode 开源项目，遵循 Apache-2.0 许可，版权归其各自作者所有；" +
                            "再分发时保留上游许可与声明。\n\n" +
                            "完整许可证文本见项目仓库 LICENSE 文件。"
                        textSize = 14f
                        setTextColor(neutral)
                        setPadding(0, dp(8), 0, dp(4))
                    },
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
        val input =
            EditText(this).apply {
                setText(initial)
                setSelection(initial.length)
                if (multiline) {
                    minLines = 4
                    maxLines = 10
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                }
            }
        CodaSheet(this)
            .compact()
            .title(title)
            .subtitle(subtitle)
            .content { col ->
                col.addView(
                    input,
                    LinearLayout
                        .LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            if (multiline) dp(160) else ViewGroup.LayoutParams.WRAP_CONTENT,
                        ).apply { topMargin = dp(10) },
                )
            }.secondaryAction("取消") { it.dismiss() }
            .primaryAction("保存") { sheet ->
                sheet.dismiss()
                onSave(input.text.toString().trim())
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
        val input =
            EditText(this).apply {
                setText(initial.toString())
                setSelection(text.length)
                inputType = InputType.TYPE_CLASS_NUMBER
            }
        // 校验文案必须画在卡片里：snack 挂在 android.R.id.content 上，而卡片是
        // 追加到 decor 的独立一层，底部 snack 会被不透明面板整个压住（OCR 2 轮）。
        val errorView =
            TextView(this).apply {
                // 跟随主题错误色（夜间是 #F2B8B5），与 sheetWideButton 的 danger 同一写法；
                // 写死红色在深色模式下会与界面格格不入。
                setTextColor(
                    PaletteColors.getColor(
                        this@SettingsDetailActivity,
                        androidx.appcompat.R.attr.colorError,
                        0xFFFF5252.toInt(),
                    ),
                )
                visibility = View.GONE
            }
        CodaSheet(this)
            .compact()
            .title(title)
            .subtitle(subtitle)
            .content { col ->
                col.addView(
                    input,
                    LinearLayout
                        .LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        ).apply { topMargin = dp(10) },
                )
                col.addView(
                    errorView,
                    LinearLayout
                        .LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        ).apply { topMargin = dp(6) },
                )
            }.secondaryAction("取消") { it.dismiss() }
            .primaryAction("保存") { sheet ->
                // 空输入和纯数字但越界分开报，否则用户不知道是没填还是填错了；
                // 越界在卡片内挡住并保留卡片，不关掉后悄悄夹紧——那样用户看不出值被改过。
                fun fail(message: String) {
                    errorView.text = message
                    errorView.visibility = View.VISIBLE
                }
                val raw =
                    input.text
                        .toString()
                        .trim()
                if (raw.isEmpty()) {
                    fail("请输入数字")
                    return@primaryAction
                }
                // 用 Long 解析：超出 Int 范围的纯数字串（如 99999999999）也是数字，
                // 应该落到范围提示，而不是笼统的「无效数字」。
                val parsed = raw.toLongOrNull()
                if (parsed == null) {
                    fail("请输入有效数字")
                    return@primaryAction
                }
                if (parsed !in min.toLong()..max.toLong()) {
                    fail("请输入 $min–$max 之间的数字")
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

    private fun snack(text: String) {
        Snackbar.make(findViewById(android.R.id.content), text, Snackbar.LENGTH_LONG).show()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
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
