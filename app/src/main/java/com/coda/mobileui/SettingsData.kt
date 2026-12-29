package com.coda.mobileui

import android.content.Context
import com.coda.mobileui.core.AgentAssets
import com.coda.mobileui.core.AsrTester
import com.coda.mobileui.core.Bg
import com.coda.mobileui.core.BrowserControl
import com.coda.mobileui.core.BuiltinMarketplaces
import com.coda.mobileui.core.CodaExtras
import com.coda.mobileui.core.HooksCore
import com.coda.mobileui.core.OAuthProviders
import com.coda.mobileui.core.PetSkin
import com.coda.mobileui.core.PetSkins
import com.coda.mobileui.core.PhoneAccessibilityService
import com.coda.mobileui.core.PhoneControl
import com.coda.mobileui.core.ProviderStore
import com.coda.mobileui.core.SystemPrompts
import com.coda.mobileui.core.UpdateChecker
import com.coda.mobileui.core.WebUiHost
import com.coda.mobileui.core.ZController
import org.json.JSONObject
import java.io.File
import java.util.Locale

/** 设置行类型。key 非空表示该行接入真实交互。 */
sealed class SettingRow {
    /** 分组标题。 */
    data class Header(
        val title: String,
    ) : SettingRow()

    /** 一级分类入口。 */
    data class Category(
        val page: String,
        val title: String,
        val summary: String,
        val iconRes: Int,
    ) : SettingRow()

    /** 值行（值为副标题）；key 形如 theme=1，或普通标识。 */
    data class Value(
        val title: String,
        val value: String,
        val key: String = "",
    ) : SettingRow()

    /** 开关行。 */
    data class Toggle(
        val title: String,
        val subtitle: String,
        val checked: Boolean,
        val key: String = "",
    ) : SettingRow()

    /** 单选项行。 */
    data class Radio(
        val title: String,
        val checked: Boolean,
        val key: String = "",
    ) : SettingRow()

    /**
     * 自定义视图行。
     *
     * 有些内容用「标题 + 一行文字」表达不了，比如热力图这种需要自己画布的控件。
     * 这一行不自带 UI，只把数据交出去，由渲染方按 [kind] 构造对应视图。
     */
    data class Custom(
        val kind: String,
        val data: org.json.JSONObject? = null,
        val key: String = "",
    ) : SettingRow() {
        companion object {
            /** 活跃度热力图。数据是 usage/stats 的原始返回体。 */
            const val KIND_HEATMAP = "heatmap"

            /** 宠物站台：趴着的那只宠物，画在第一张卡片上方。 */
            const val KIND_PET_STAGE = "petStage"
        }
    }
}

/** 二级页面定义。 */
data class SettingsPage(
    val title: String,
    val rows: List<SettingRow>,
)

/**
 * 设置数据。
 *
 * 一级列表对齐桌面端的分区。
 * 外观页已接入真实设置（主题模式、主色、自动取色、界面字号、代码显示）。
 */
object SettingsData {
    fun home(ctx: Context): List<SettingRow> {
        val profile = codaBotProfile(ctx)
        return listOf(
            SettingRow.Header("基础设置"),
            SettingRow.Category("system", "系统", "运行状态、存储与日志", R.drawable.ic_settings),
            SettingRow.Category("general", "通用", "界面语言与交互行为", R.drawable.ic_chat),
            SettingRow.Category("appearance", "外观", "主题、主色、界面字号与代码显示", R.drawable.ic_sun),
            SettingRow.Category(SettingsDetailActivity.PAGE_PROVIDERS, "模型设置", "管理自定义模型供应商", R.drawable.ic_logo_spark),
            SettingRow.Category("browser", "浏览器控制", "内置浏览器与浏览器数据", R.drawable.ic_globe),
            SettingRow.Category("computer", "手机控制", "Agent 操作本机屏幕，需开启无障碍服务", R.drawable.ic_monitor),
            SettingRow.Category("integrations", "集成", "云服务与第三方平台连接", R.drawable.ic_integrations),
            SettingRow.Header("Agent 能力"),
            SettingRow.Category("subagents", "子智能体", "管理用户级子智能体 Markdown 文件", R.drawable.ic_hierarchy),
            SettingRow.Category("plugins", "插件", "启用或停用已安装的插件", R.drawable.ic_layers),
            SettingRow.Category("mcp", "MCP 服务器", "管理 Agent 使用的 MCP 服务器配置", R.drawable.ic_server),
            SettingRow.Category("skills", "技能", "管理项目级与用户级技能", R.drawable.ic_zap),
            SettingRow.Category("commands", "命令", "管理 .md 命令文件", R.drawable.ic_terminal),
            SettingRow.Category(SettingsDetailActivity.PAGE_AUTOMATIONS, "定时任务", "按计划自动运行任务", R.drawable.ic_clock),
            SettingRow.Category(SettingsDetailActivity.PAGE_HOOKS, "钩子", "任务生命周期内自动执行命令", R.drawable.ic_anchor),
            SettingRow.Category("systemprompt", "系统提示词", "编辑内核内置的提示词段落", R.drawable.ic_edit),
            SettingRow.Header("Coda Bot"),
            SettingRow.Category(
                "coda_bot_appearance",
                "形象与名称",
                "${profile.name} · ${codaBotSkinTitle(profile.avatarSkinId, profile.avatarUri)}",
                R.drawable.ic_person,
            ),
            // 人设与系统提示词并成一页（#1106「顺手检查」）：删掉说明行之后，
            // 系统提示词页只剩一行可点的内容，单独成页没有意义。
            SettingRow.Category(
                "coda_bot_persona",
                "人设与提示词",
                codaBotBrief(profile.persona, "描述它是谁、如何说话"),
                R.drawable.ic_chat,
            ),
            SettingRow.Category(
                "coda_bot_memory",
                "了解你",
                "${profile.userName} · ${codaBotBrief(profile.userAbout, "补充你的资料")}",
                R.drawable.ic_person,
            ),
            SettingRow.Category(
                "coda_bot_models",
                "规划与回复模型",
                "${codaBotModelBrief(profile.plannerModel)} / ${codaBotModelBrief(profile.replyModel)}",
                R.drawable.ic_logo_spark,
            ),
            SettingRow.Category(
                "coda_bot_chat",
                "聊天与数据",
                "气泡样式、导出与清除聊天记录",
                R.drawable.ic_layers,
            ),
            // 实验性功能：默认全部关闭，开启即代表用户知情尝试。Web UI 的前端资产
            // 不打进 APK，运行时从 GitHub Release 拉取（见 WebUiHost）。
            SettingRow.Header("实验性功能"),
            SettingRow.Category("webui", "Web UI", "局域网网页端，运行时从 GitHub 拉取", R.drawable.ic_globe),
            SettingRow.Header("数据与统计"),
            SettingRow.Category("usage", "使用统计", "会话活跃度与模型用量", R.drawable.ic_chart),
            // 日志是诊断入口，和"使用统计"同属"看清应用在做什么"这一类，归到数据与统计下。
            SettingRow.Category("logs", "日志", "运行日志，可查看、复制与导出", R.drawable.ic_file),
            SettingRow.Category("backup", "数据备份", "整体导出与导入设置、供应商与提示词", R.drawable.ic_archive),
            SettingRow.Category("about", "关于", "版本、开源许可与项目主页", R.drawable.ic_info),
        )
    }

    /** 通用页：界面语言与交互行为。 */
    fun general(store: SettingsStore): SettingsPage =
        SettingsPage(
            "通用",
            listOf(
                SettingRow.Header("语言"),
                SettingRow.Value("界面语言", Locale.getDefault().displayName),
                SettingRow.Header("交互"),
                SettingRow.Value(
                    "默认发送模式",
                    when (store.defaultSendMode) {
                        0 -> "Yolo"
                        2 -> "Chat"
                        else -> "Build"
                    },
                    "chat_default_send_mode",
                ),
                SettingRow.Toggle(
                    "发送后自动滚动到底部",
                    "关闭后发送与生成过程中不再自动滚动",
                    store.chatAutoScroll,
                    "chat_auto_scroll",
                ),
                SettingRow.Toggle(
                    "输入框即时渲染 Markdown",
                    "边写边看到粗体、标题、代码的最终形态；关闭则为纯文本",
                    store.inputMarkdownPreview,
                    "input_md_preview",
                ),
            ),
        )

    /**
     * 外观页：全部是真实生效的设置。
     * 主题模式、主色、自动取色、界面字号会立即应用并持久化；代码显示项会被保存。
     */
    fun appearance(store: SettingsStore): SettingsPage =
        SettingsPage(
            "外观",
            listOf(
                SettingRow.Header("主题"),
                SettingRow.Radio("跟随系统", store.themeMode == SettingsStore.MODE_SYSTEM, "theme=${SettingsStore.MODE_SYSTEM}"),
                SettingRow.Radio("浅色", store.themeMode == SettingsStore.MODE_LIGHT, "theme=${SettingsStore.MODE_LIGHT}"),
                SettingRow.Radio("深色", store.themeMode == SettingsStore.MODE_DARK, "theme=${SettingsStore.MODE_DARK}"),
                SettingRow.Header("主题色"),
                SettingRow.Toggle(
                    "自动取色",
                    "跟随系统壁纸取色；系统不支持时使用下面的主色",
                    store.autoColor,
                    "auto_color",
                ),
                SettingRow.Value("主色", store.accentName(), "accent"),
                SettingRow.Value("配色风格", PaletteStyleLabels.name(store.paletteStyle), "palette_style"),
                SettingRow.Header("界面"),
                SettingRow.Value("界面字号", store.fontScaleName(), "font_scale"),
                *blurRows(store),
                SettingRow.Header("代码设置"),
                SettingRow.Value("浅色代码主题", SettingsStore.codeThemeName(store.codeThemeLightIndex), "code_theme_light"),
                SettingRow.Value("深色代码主题", SettingsStore.codeThemeName(store.codeThemeDarkIndex), "code_theme_dark"),
                SettingRow.Value("代码字号", store.codeFontSizeName(), "code_font_size"),
                // 副标题原本把标题又说了一遍（#1115）；这里唯一需要补的是范围，
                // 而范围已经由上面的「代码显示」分组标题说明了，所以留空。
                SettingRow.Toggle("显示行号", "", store.showLineNumbers, "code_line_numbers"),
                SettingRow.Toggle("长行自动换行", "代码内容过长时自动换行", store.wrapLongLines, "code_wrap"),
            ),
        )

    /**
     * 模糊 / 玻璃设置行（#1105 / #1136）。
     *
     * 只在支持跨窗口模糊的系统版本（API 31+，RenderEffect）上显示；低版本整组隐藏，
     * 键仍保留。开关默认跟随系统开关，用户按位置手动覆盖（SettingsStore 的显式布尔值优先）。
     * 按 #1115 的提示最小化原则，开关行不写解释性副标题。
     */
    private fun blurRows(store: SettingsStore): Array<SettingRow> {
        if (!store.blurSettingsAvailable()) return emptyArray()
        val strengthIndex = store.blurStrengthIndex
        return arrayOf(
            SettingRow.Header("模糊"),
            SettingRow.Toggle(
                "卡片遮罩模糊",
                "",
                store.blurSheetScrim,
                SettingsStore.KEY_BLUR_SHEET_SCRIM,
            ),
            SettingRow.Toggle(
                "顶栏模糊",
                "",
                store.blurTopBar,
                SettingsStore.KEY_BLUR_TOP_BAR,
            ),
            SettingRow.Toggle(
                "底部栏模糊",
                "",
                store.blurBottomBar,
                SettingsStore.KEY_BLUR_BOTTOM_BAR,
            ),
            SettingRow.Header("玻璃"),
            SettingRow.Toggle(
                "顶栏玻璃",
                "",
                store.glassTopBar,
                SettingsStore.KEY_GLASS_TOP_BAR,
            ),
            SettingRow.Toggle(
                "底部栏玻璃",
                "",
                store.glassBottomBar,
                SettingsStore.KEY_GLASS_BOTTOM_BAR,
            ),
            SettingRow.Header("模糊强度"),
            *blurStrengthRows(strengthIndex),
        )
    }

    /** 模糊强度三档单选：key 为 `blur_strength=<下标>`，与 SettingsDetailActivity 的值解析一致。 */
    private fun blurStrengthRows(strengthIndex: Int): Array<SettingRow> =
        SettingsStore.BLUR_STRENGTH_NAMES
            .mapIndexed { index, name ->
                SettingRow.Radio(
                    name,
                    strengthIndex == index,
                    "${SettingsStore.KEY_BLUR_STRENGTH}=$index",
                )
            }.toTypedArray()

    // ------------------------------------------------------------ 读快照（#615）

    /**
     * 页面数据的读缓存。
     *
     * 之前 providers / providersOfKind / agentAssetsPage / automations / hooks
     * 都在 currentPage() 里同步读磁盘（JSON、资产目录、tasks-index.sqlite、钩子文件），
     * 存储慢时直接卡渲染甚至 ANR。现在构建器只读快照，IO 由 [prewarm] 在后台做。
     */
    private val snapshots = SettingsSnapshotCache()

    private fun now(): Long = android.os.SystemClock.elapsedRealtime()

    /** 快照未就位时的占位页：不阻塞、不抛异常，给一个可见的加载态。 */
    private fun loadingPage(
        title: String,
        key: String,
    ): SettingsPage =
        SettingsPage(
            title,
            listOf(
                SettingRow.Header("正在读取"),
                SettingRow.Value("正在读取数据…", "首次进入需要读一次本地配置"),
                SettingRow.Value("重新读取", "如果长时间停在这里可以点这里", "settings_reload:$key"),
            ),
        )

    // 只读快照缓存，不再收用不到的 ctx/dbFile/home 参数（OCR low #829）：
    // 那些参数会让调用方以为传什么路径就读什么路径，而实际键是固定的。
    private fun cachedProviders(): List<ProviderStore.Provider>? = snapshots.get(SnapshotKeys.PROVIDERS, now())

    private fun cachedAssets(kind: AgentAssets.Kind): List<AgentAssets.Item>? = snapshots.get(SnapshotKeys.assets(kind.name), now())

    private fun cachedAutomations(): List<CodaExtras.AutomationItem>? = snapshots.get(SnapshotKeys.AUTOMATIONS, now())

    /**
     * 钩子页快照：发现结果 + 已信任摘要（OCR medium）。
     *
     * readTrustedDigests 要读 trust store JSON 并规范化路径，之前 hooks() 每次渲染
     * 都在主线程跑一遍。现在与 discover 一起在 [prewarm] 的后台线程算好，
     * 渲染只读内存。
     */
    private data class HooksSnapshot(
        val snapshot: HooksCore.Snapshot,
        val trusted: Set<String>,
    )

    private fun cachedHooks(workspacePath: String): HooksSnapshot? = snapshots.get(SnapshotKeys.hooks(workspacePath), now())

    /** 系统提示词状态表（#743）：14 份文件的读盘与摘要只在后台算一次。 */
    private fun cachedPromptStatus(): Map<String, String>? = snapshots.get(SnapshotKeys.SYSPROMPTS, now())

    /**
     * 皮肤库快照（#922）。
     *
     * 优先用 [SnapshotKeys.PETS] 这份页面快照；没预热过时退回 PetSkins 自己发布的
     * 内存结果（应用启动时会 [com.coda.mobileui.core.PetSkins.prime]，通常已经就绪）。
     * 两条路都只读内存——这一页再也不会因为读皮肤目录而卡住。
     *
     * 空快照视为「没有」：预热失败会落一份空列表（[SnapshotFallback]），若让它压过
     * 内存兜底，用户会被锁在错误页上，而内存里其实有一份能用的皮肤库（OCR #922 medium）。
     */
    private fun cachedPets(): List<PetSkin>? = cachedPetsFromSnapshot(cachedPetsSnapshot())

    /** 快照 → 可用皮肤列表：空快照视为「没有」，退回 PetSkins 内存兜底（OCR #922 low）。 */
    private fun cachedPetsFromSnapshot(snapshot: List<PetSkin>?): List<PetSkin>? = snapshot?.takeIf { it.isNotEmpty() } ?: PetSkins.cached()

    /**
     * 只看页面快照本身，不含 PetSkins 的内存兜底。
     *
     * [hasSnapshot] 必须用它：页面快照过期后要重新预热一次，才能发现新装的自定义皮肤。
     * 若 hasSnapshot 也用带兜底的 [cachedPets]，第一次加载后它就永远为 true，
     * 自定义皮肤只能等下次启动才出现。
     */
    private fun cachedPetsSnapshot(): List<PetSkin>? = snapshots.get(SnapshotKeys.PETS, now())

    /**
     * 后台预热某个键的数据，完成后回调（调用方负责切回主线程重绘）。
     *
     * 读取异常一律收进日志并落一份空结果，避免页面永远停在加载态。
     */
    fun prewarm(
        ctx: Context,
        key: String,
        workspacePath: String? = null,
        onDone: () -> Unit,
    ) {
        val app = ctx.applicationContext
        submitPrewarm(key, workspacePath, onDone) {
            runCatching {
                // 成功读到就清掉上次的失败记录，错误行不再挂着。
                SnapshotFallback.clearReason(key)
                when {
                    key == SnapshotKeys.PROVIDERS -> {
                        val list = ProviderStore.load(app)
                        // load 自己吞掉 JSON 损坏（返回部分列表），不会抛到这里，
                        // reasonFor 永远不置位、页面保护永不激活（OCR r6 high）。
                        // 显式查损坏状态并记录原因，让 providers/providersOfKind
                        // 的错误行与添加/编辑拦截真正生效。
                        if (ProviderStore.anyCorrupt()) {
                            SnapshotFallback.recordReason(SnapshotKeys.PROVIDERS, "配置文件损坏，已保留原件与 .corrupt 备份")
                        }
                        snapshots.put(SnapshotKeys.PROVIDERS, list, now())
                    }

                    key.startsWith(SnapshotKeys.ASSETS_PREFIX) -> {
                        // 解析规则只在 SnapshotKeys 里写一遍（OCR #902）：
                        // hasSnapshot / 空快照兜底用同一份，避免三处对后缀宽容度不同。
                        val kind = SnapshotKeys.assetKindOrNull(key)
                        if (kind != null) {
                            snapshots.put(SnapshotKeys.assets(kind.name), AgentAssets.list(app, kind), now())
                        } else {
                            // 后缀解析不出类型时也要落一份空快照：什么都不存的话
                            // hasSnapshot 永远为 false，又会退回
                            // ensureSnapshot → prewarm → onDone → renderPage 的死循环（OCR medium）。
                            SnapshotFallback.emptyFor(key, null, "未知资产类型")?.let { (k, v) ->
                                snapshots.put(k, v, now())
                            }
                        }
                    }

                    key == SnapshotKeys.AUTOMATIONS -> {
                        val db = File(File(app.filesDir, "zcode-data/.zcode/v2"), "tasks-index.sqlite")
                        snapshots.put(SnapshotKeys.AUTOMATIONS, CodaExtras.readAutomations(db), now())
                    }

                    // 提示词状态（#743）：读 14 份文件 + SHA-256，必须留在后台。
                    key == SnapshotKeys.SYSPROMPTS -> {
                        snapshots.put(SnapshotKeys.SYSPROMPTS, SystemPrompts.statuses(app), now())
                    }

                    // 皮肤库（#922）：读 7 份内置资产 + 自定义 manifest，必须留在后台。
                    key == SnapshotKeys.PETS -> {
                        // all() 对单个资产的失败只跳过不抛：全部内置资产读失败时会
                        // 「成功」地返回空列表，不走 onFailure 的 emptyFor，reasonFor
                        // 就永远是 null，unavailableSkinsPage 只能显示「请重装应用」
                        // （OCR #922 medium）。与 providers 的 anyCorrupt 处理一致：显式记下原因。
                        val skins = PetSkins.all(app)
                        if (skins.isEmpty()) {
                            SnapshotFallback.recordReason(SnapshotKeys.PETS, "内置皮肤资产读取失败")
                        }
                        snapshots.put(SnapshotKeys.PETS, skins, now())
                    }

                    SnapshotKeys.isHooks(key) -> {
                        // workspacePath() 是非空返回值，Elvis 之后 wp 一定非空（OCR low #829）：
                        // 原来的 if (wp != null) 恒真，编译器也会报冗余判断。
                        val wp = workspacePath ?: ZController.get(app).workspacePath()
                        val home = File(app.filesDir, "home")
                        // 信任摘要与发现结果一起在后台读好（OCR medium）：
                        // 渲染时不再同步读 trust store 的 JSON。
                        snapshots.put(
                            SnapshotKeys.hooks(wp),
                            HooksSnapshot(HooksCore.discover(wp, home), HooksCore.readTrustedDigests(wp, home)),
                            now(),
                        )
                    }
                }
            }.onFailure {
                com.coda.mobileui.core.AppLog
                    .w("Settings", "预热 $key 失败：${it.message}")
                // 必须落一份空结果（#751）：只打日志的话 hasSnapshot 永远为 false，
                // ensureSnapshot → prewarm → onDone → renderPage → ensureSnapshot
                // 会变成没有退避的后台 IO/渲染死循环，页面却一直停在「正在读取」。
                // hooks 的键含工作区路径：参数为 null 时成功路径会现场解析，
                // 失败路径也必须同样解析（OCR medium），否则 emptyFor 拿 null
                // 构造不出键，死循环照旧。解析本身也可能抛，用 runCatching 兜住；
                // 仍拿不到路径时 hasSnapshot 对 null 路径本就短路，不会循环。
                val wpForFallback =
                    if (SnapshotKeys.isHooks(key)) {
                        workspacePath ?: runCatching { ZController.get(app).workspacePath() }.getOrNull()
                    } else {
                        workspacePath
                    }
                publishSnapshotFailure(key, wpForFallback, it.message ?: SNAPSHOT_READ_FAILED_REASON)
            }
        }
    }

    /** 拒绝时任务体根本不会执行：先发布可重试的失败，再让页面释放加载标记。 */
    internal fun submitPrewarm(
        key: String,
        workspacePath: String?,
        onDone: () -> Unit,
        submit: (() -> Unit) -> Boolean = Bg::tryRun,
        read: () -> Unit,
    ) {
        val queued =
            submit {
                try {
                    read()
                } finally {
                    onDone()
                }
            }
        if (!queued) {
            // 当前可能是主线程，只用调用方给的路径，不在这里重新解析工作区。
            publishSnapshotFailure(key, workspacePath, "后台队列繁忙，请点击重试")
            onDone()
        }
    }

    private fun publishSnapshotFailure(
        key: String,
        workspacePath: String?,
        reason: String,
    ) {
        SnapshotFallback.emptyFor(key, workspacePath, reason)?.let { (k, v) ->
            // hooks 必须与成功路径统一成 HooksSnapshot，否则渲染时类型不符。
            val value = if (v is HooksCore.Snapshot) HooksSnapshot(v, emptySet()) else v
            snapshots.put(k, value, now())
        }
    }

    /**
     * 皮肤库的页面状态（OCR #922 low / medium）。
     *
     * pet() / petAppearance() / codaBotAppearance() 共用：快照未就绪返回 [Loading]，
     * 快照已落空（且无内存兜底）返回 [Unavailable]，否则返回非空列表 [Ready]。
     * 各页各写一遍这段判定，容易在改文案或重试键时只改到一处。
     *
     * 纯读取：不修改任何快照或失败记录（清理交给写路径，OCR #922 low）。
     */
    private sealed interface SkinsView {
        object Loading : SkinsView

        object Unavailable : SkinsView

        data class Ready(
            val skins: List<PetSkin>,
        ) : SkinsView
    }

    private fun skinsView(): SkinsView {
        // 只读一次快照（OCR #922 low）：分成两次读时，中间后台 prewarm 可能刚写入非空
        // 快照，第二次读返回非 null，就会误判成「快照为空但内存也没有」而闪一下错误页。
        val snapshot = cachedPetsSnapshot()
        val skins = cachedPetsFromSnapshot(snapshot)
        // skins 为 null（快照缺失/为空且内存兜底也没有）与为空（内存兜底返回空列表）
        // 两种情况的判定结果完全一致：快照已落空（预热真的交付了空库）才算「不可用」，
        // 否则一律按加载态处理，等预热完成后由 onDone 重绘再判定，避免预热窗口内
        // 闪一下错误页（OCR #922 medium/low，两个分支合并到一处防漂移）。
        if (skins.isNullOrEmpty()) {
            return if (snapshot != null) SkinsView.Unavailable else SkinsView.Loading
        }
        return SkinsView.Ready(skins)
    }

    /**
     * 皮肤资源不可用时的兜底页（OCR #922 medium）。
     *
     * pet() / petAppearance() / codaBotAppearance() 共用，避免同一套文案与
     * `settings_reload:PETS` 的关键字在手写复制里漂移。
     * 必须带重试入口：空快照也可能是预热的瞬时 IO 失败，而 hasSnapshot 已为 true，
     * 重进页面不会再预热，没有这行用户就被锁在「请重装应用」上没有任何出路。
     */
    private fun unavailableSkinsPage(title: String): SettingsPage {
        // 带上快照记录的失败原因：否则「请重装应用」会误导——多数情况只是皮肤目录
        // 瞬时 IO 失败（OCR #922 low）。reasonFor 为 null 时只显示固定文案。
        return SettingsPage(
            title,
            listOf(
                // petsUnavailableRow 本身已带 settings_reload:PETS 动作，不再重复放一行「重新读取」
                // 触发同一动作（OCR #922 low）。
                petsUnavailableRow("内置皮肤加载失败，请重装应用（如果只是暂时读取失败，点这里重读）"),
            ),
        )
    }

    /**
     * 皮肤不可用行：统一标题、失败原因文案与重试键，避免各页手写复制漂移（OCR #922 medium）。
     * [fallbackText] 是 reasonFor 为空时的兜底文案；有原因时统一显示「内置皮肤加载失败：原因」。
     */
    private fun petsUnavailableRow(fallbackText: String): SettingRow.Value {
        val reason = SnapshotFallback.reasonFor(SnapshotKeys.PETS)
        val detail = if (reason.isNullOrBlank()) fallbackText else "内置皮肤加载失败：$reason"
        return SettingRow.Value("皮肤资源不可用", detail, "settings_reload:${SnapshotKeys.PETS}")
    }

    /** 当前页面需要哪个快照键；null 表示这一页不读磁盘。 */
    fun snapshotKeyFor(pageKey: String): String? =
        when (pageKey) {
            SettingsDetailActivity.PAGE_PROVIDERS, SettingsDetailActivity.PAGE_PROVIDERS_OF_KIND -> SnapshotKeys.PROVIDERS
            SettingsDetailActivity.PAGE_SUBAGENTS -> SnapshotKeys.assets(AgentAssets.Kind.SUBAGENT.name)
            SettingsDetailActivity.PAGE_SKILLS -> SnapshotKeys.assets(AgentAssets.Kind.SKILL.name)
            SettingsDetailActivity.PAGE_COMMANDS -> SnapshotKeys.assets(AgentAssets.Kind.COMMAND.name)
            SettingsDetailActivity.PAGE_AUTOMATIONS -> SnapshotKeys.AUTOMATIONS
            SettingsDetailActivity.PAGE_HOOKS -> SnapshotKeys.HOOKS
            SettingsDetailActivity.PAGE_SYSTEM_PROMPT -> SnapshotKeys.SYSPROMPTS

            // 三个宠物页与 Coda Bot 形象页都要 PetSkins.all()（#922）。
            SettingsDetailActivity.PAGE_PET,
            SettingsDetailActivity.PAGE_PET_APPEARANCE,
            SettingsDetailActivity.PAGE_CODA_BOT_APPEARANCE,
            -> SnapshotKeys.PETS

            else -> null
        }

    /** 快照是否已就位；未就位时调用方应先 prewarm。 */
    fun hasSnapshot(
        ctx: Context,
        key: String,
        workspacePath: String? = null,
    ): Boolean =
        when {
            key == SnapshotKeys.PROVIDERS -> {
                cachedProviders() != null
            }

            key.startsWith(SnapshotKeys.ASSETS_PREFIX) -> {
                SnapshotKeys.assetKindOrNull(key)?.let { cachedAssets(it) != null } ?: false
            }

            key == SnapshotKeys.AUTOMATIONS -> {
                cachedAutomations() != null
            }

            key == SnapshotKeys.HOOKS -> {
                workspacePath != null && cachedHooks(workspacePath) != null
            }

            key == SnapshotKeys.SYSPROMPTS -> {
                cachedPromptStatus() != null
            }

            key == SnapshotKeys.PETS -> {
                cachedPetsSnapshot() != null
            }

            else -> {
                true
            }
        }

    /** 写操作后作废相关快照，下次渲染重新读。 */
    fun invalidateSnapshots(prefix: String) {
        snapshots.invalidatePrefix(prefix)
    }

    /**
     * 把已经读好的皮肤列表直接写进快照（OCR #922 low）。
     *
     * 皮肤选择器刚用 [com.coda.mobileui.core.PetSkins.allAsync] 读完列表，
     * 若走 [invalidateSnapshots] 再让 [prewarm] 重读一遍，等于刚读过的 7 份内置资产
     * 加自定义 manifest 又读一次。这里直接用手里这份结果更新快照与失败原因。
     * 在主线程调用（选择器回调所在线程）；快照缓存是并发的（内存安全），但与 prewarm 的
     * 后台写入是「后写覆盖」：若在途的 prewarm 晚于本次 publish 落盘，会用旧结果覆盖这里
     * 刚写的新快照（极端情况是瞬时 IO 失败落的空快照）。已知取舍：TTL 过期后再次渲染会
     * 重新预热，用户也可通过兜底页的重新读取恢复（OCR #922 low）。
     */
    fun publishPets(skins: List<PetSkin>) {
        // 空列表只由预热失败经 SnapshotFallback 落：发布侧写空会留下一份无原因的
        // Unavailable 快照，让兜底页只能显示「请重装应用」（OCR #922 low）。
        if (skins.isEmpty()) return
        SnapshotFallback.clearReason(SnapshotKeys.PETS)
        snapshots.put(SnapshotKeys.PETS, skins, now())
    }

    /** 模型设置页：读取真实的供应商配置（provider_config.json），支持增删改。 */
    fun providers(ctx: Context): SettingsPage {
        val all = cachedProviders() ?: return loadingPage("模型设置", SnapshotKeys.PROVIDERS)
        // 读失败落的空快照与「真的没配置」不可区分（OCR medium）：
        // 先渲染错误行，避免用户以为配置丢了、在坏文件上重建。
        // 失败原因作为**头部行**而不是整页替换：早退会把添加/编辑入口全丢掉，
        // 持续性失败时用户被锁死在模型设置外（OCR medium）。
        val providerError = SnapshotFallback.reasonFor(SnapshotKeys.PROVIDERS)
        val llm = all.filter { it.kind == ProviderStore.ProviderKind.LLM }
        val asr = all.filter { it.kind == ProviderStore.ProviderKind.ASR }
        val rows = mutableListOf<SettingRow>()
        providerError?.let {
            rows += SettingRow.Header("读取失败")
            rows += SettingRow.Value("配置文件读取失败", it)
            rows += SettingRow.Value("重新读取", "修复文件后点这里重试", "settings_reload:${SnapshotKeys.PROVIDERS}")
        }
        // 第一层只放两类模型的入口。以后再加模型类型（图像、向量、重排…）
        // 就在这一层加一行，点进去是同一个「某类模型的供应商列表」页。
        rows +=
            SettingRow.Category(
                "providers_llm",
                "LLM 模型",
                "${llm.size} 个供应商 · 对话与补全" + if (llm.any { it.isOAuthManaged }) "，含 OAuth" else "",
                R.drawable.ic_chat,
            )
        rows +=
            SettingRow.Category(
                "providers_asr",
                "ASR 模型",
                if (asr.isEmpty()) {
                    "未配置 · 语音转文字"
                } else {
                    "${asr.size} 个供应商 · 语音转文字"
                },
                R.drawable.ic_mic,
            )
        return SettingsPage("模型设置", rows)
    }

    /**
     * 某一类模型的供应商列表。
     *
     * 第一项永远是「添加供应商」（数量固定为 1），后面是该类已添加的供应商
     * （数量随用户添加情况变化）。OAuth 添加的供应商点进去直接回到它自己的
     * 管理页，而不是显示一堆手填字段——那些字段对它没有意义。
     */
    fun providersOfKind(
        ctx: Context,
        kind: ProviderStore.ProviderKind,
    ): SettingsPage {
        val list = (cachedProviders() ?: return loadingPage("供应商", SnapshotKeys.PROVIDERS)).filter { it.kind == kind }
        val rows = mutableListOf<SettingRow>()
        // 损坏保护下不给「添加/编辑」入口（OCR r5 high）：添加/编辑表会现场
        // load 出空列表再 save，把读不出但存在的配置原子替换成空。
        SnapshotFallback.reasonFor(SnapshotKeys.PROVIDERS)?.let {
            rows += SettingRow.Header("读取失败")
            rows += SettingRow.Value("配置文件读取失败", it)
            rows += SettingRow.Value("重新读取", "修复文件后点这里重试", "settings_reload:${SnapshotKeys.PROVIDERS}")
            return SettingsPage("供应商", rows)
        }
        val addKey = if (kind == ProviderStore.ProviderKind.ASR) "providers_add_asr" else "providers_add"
        rows +=
            SettingRow.Value(
                "添加供应商",
                when (kind) {
                    ProviderStore.ProviderKind.ASR -> "OpenAI 兼容的语音转写端点"
                    else -> "OpenAI / Anthropic 通用格式，或 OAuth 授权"
                },
                addKey,
            )
        if (list.isEmpty()) {
            rows += SettingRow.Value("尚未添加", "点上面一行开始添加")
        } else {
            rows += SettingRow.Header("已添加")
            list.forEach { p ->
                rows +=
                    SettingRow.Value(
                        p.name,
                        when {
                            // 内置实现不需要端点与密钥，标明「免配置」，
                            // 点进去是测试页而不是编辑表单。
                            ProviderStore.isBuiltin(p) -> {
                                // OCR low #617：实时能力只对 ASR 有意义（realtimeSupported
                                // 实际只是「是否内置」）。内置 LLM 不能标成「支持实时/仅一次性」。
                                if (p.kind == ProviderStore.ProviderKind.ASR) {
                                    "内置 · 免密钥 · ${if (AsrTester.realtimeSupported(p)) "支持实时" else "仅一次性"}"
                                } else {
                                    "内置 · 免密钥"
                                }
                            }

                            p.isOAuthManaged -> {
                                "${p.vendorOrChannel()} · OAuth 授权"
                            }

                            else -> {
                                "${p.models.size} 个模型 · ${p.baseUrl}"
                            }
                        },
                        // 内置的进自测页；OAuth 的进平台管理页；手填的进编辑页。
                        when {
                            ProviderStore.isBuiltin(p) -> "providers_test:${p.id}"
                            p.isOAuthManaged -> "providers_oauth_open:${p.id}"
                            else -> "providers_edit:${p.id}"
                        },
                    )
                if (p.isOAuthManaged) {
                    rows +=
                        SettingRow.Value(
                            "输入能力",
                            inputCapabilitySummary(p),
                            "providers_caps:${p.id}",
                        )
                }
            }
        }
        // OAuth 的入口不在这里：它属于「添加供应商」那一步（半屏第一屏选类型），
        // 不要在列表页重复开一个入口，否则同一个动作有两个来源，用户不知道该点哪。
        return SettingsPage(if (kind == ProviderStore.ProviderKind.ASR) "ASR 模型" else "LLM 模型", rows)
    }

    /** OAuth 供应商显示的平台归属（腾讯 / GitHub 等）。 */
    private fun ProviderStore.Provider.vendorOrChannel(): String = OAuthProviders.all.firstOrNull { it.id == id }?.vendor ?: "OAuth"

    /** 输入能力的一句话摘要，放在 OAuth 供应商的二级行里。 */
    private fun inputCapabilitySummary(p: ProviderStore.Provider): String {
        val parts = mutableListOf<String>()
        if (p.supportsImage) parts += "图片"
        if (p.supportsVideo) parts += "视频"
        if (p.supportsAudio) parts += "音频"
        if (p.supportsPdf) parts += "PDF"
        return if (parts.isEmpty()) "仅文本" else parts.joinToString("、")
    }

    /** 子智能体页：用户级 agents 目录的真实文件。 */
    fun subagents(ctx: Context): SettingsPage = agentAssetsPage(ctx, AgentAssets.Kind.SUBAGENT, "子智能体")

    /** 技能页：用户级 skills 目录的真实技能。 */
    fun skills(ctx: Context): SettingsPage = agentAssetsPage(ctx, AgentAssets.Kind.SKILL, "技能")

    /** 命令页：用户级 commands 目录的真实命令。 */
    fun commands(ctx: Context): SettingsPage = agentAssetsPage(ctx, AgentAssets.Kind.COMMAND, "命令")

    /** 子智能体 / 技能 / 命令共用同一套文件管理页面（存储格式与桌面端一致）。 */
    private fun agentAssetsPage(
        ctx: Context,
        kind: AgentAssets.Kind,
        title: String,
    ): SettingsPage {
        val items = cachedAssets(kind) ?: return loadingPage(title, SnapshotKeys.assets(kind.name))
        val rows = mutableListOf<SettingRow>()
        // 读失败的空快照要先说明，且**不再渲染「暂无/新建」**（OCR medium）：
        // 目录读不出来时引导新建，可能覆盖存在但读不出的定义。
        SnapshotFallback.reasonFor(SnapshotKeys.assets(kind.name))?.let {
            rows += SettingRow.Header("读取失败")
            rows += SettingRow.Value("目录读取失败", it)
            rows += SettingRow.Value("重新读取", "修复后点这里重试", "settings_reload:${SnapshotKeys.assets(kind.name)}")
            return SettingsPage(title, rows)
        }
        rows += SettingRow.Header("已保存")
        if (items.isEmpty()) {
            // OCR low #619：空状态行与下方「新建」行曾共用同一 key，页面出现两个等价入口。
            // 空状态用独立的只读 key，不参与点击分发。
            rows += SettingRow.Value("暂无$title", "用下方入口新建", "assets_empty:${kind.name}")
        } else {
            items.forEach { item ->
                rows +=
                    SettingRow.Value(
                        item.name,
                        item.description.ifEmpty { item.path },
                        "assets_edit:${kind.name}:${item.path}",
                    )
            }
        }
        rows += SettingRow.Value("新建$title", "创建一个新的${title}定义文件", "assets_new:${kind.name}")
        // 「存储位置 → 目录」删掉（#1106）：三页各一行的 ~/<relDir> 是给维护者看的，
        // 用户在这里唯一要做的事是新建与编辑。
        return SettingsPage(title, rows)
    }

    /** 使用统计页：数据来自运行时 usage/stats（界面层异步加载后传入）。 */
    fun usage(
        range: String,
        data: JSONObject?,
    ): SettingsPage {
        val rows = mutableListOf<SettingRow>()
        val rangeLabel =
            when (range) {
                "30d" -> "近 30 日"
                "all" -> "全部时间"
                else -> "近 7 日"
            }
        rows += SettingRow.Header("统计范围")
        rows += SettingRow.Value("时间范围", rangeLabel, "usage_range")
        if (data == null) {
            rows += SettingRow.Value("正在读取…", "从运行时获取使用统计")
            return SettingsPage("使用统计", rows)
        }
        val s = data.optJSONObject("summary")
        if (s == null || s.optInt("totalSessions", 0) == 0) {
            // 没有会话统计时，热力图仍可能有数据（比如只跑过工具），所以照画。
            val heat = data.optJSONObject("heatmap")
            if (heat != null && (heat.optJSONArray("weeks")?.length() ?: 0) > 0) {
                rows += SettingRow.Header("活跃度")
                rows += SettingRow.Custom(SettingRow.Custom.KIND_HEATMAP, data)
            }
            rows += SettingRow.Value("暂无统计数据", "还没有产生用量记录")
            rows += SettingRow.Value("刷新", "重新读取统计", "extras_refresh:usage")
            return SettingsPage("使用统计", rows)
        }
        rows += SettingRow.Header("用量概览")
        rows += SettingRow.Value("总 Token", CodaExtras.formatCount(s.optLong("totalTokens")))
        rows +=
            SettingRow.Value(
                "输入 / 输出",
                CodaExtras.formatCount(s.optLong("inputTokens")) + " / " +
                    CodaExtras.formatCount(s.optLong("outputTokens")),
            )
        rows +=
            SettingRow.Value(
                "缓存命中率",
                "${(s.optDouble("cacheHitRate", 0.0) * 100).toInt()}%",
            )
        s.optJSONObject("favoriteModel")?.let { fm ->
            val model = fm.optString("modelId")
            if (model.isNotEmpty()) {
                rows +=
                    SettingRow.Value(
                        "最常用模型",
                        "$model · ${(fm.optDouble("share", 0.0) * 100).toInt()}%",
                    )
            }
        }
        rows += SettingRow.Header("会话与工具")
        rows +=
            SettingRow.Value(
                "会话 / 回合",
                "${s.optInt("totalSessions")} / ${s.optInt("totalTurns")}",
            )
        rows += SettingRow.Value("工具调用", "${s.optInt("toolCallCount")} 次")
        rows +=
            SettingRow.Value(
                "平均首字 / 回合时长",
                "${s.optLong("avgTimeToFirstTokenMs")} / ${s.optLong("avgTurnDurationMs")} ms",
            )
        rows += SettingRow.Header("活跃度")
        // 热力图用内核算好的按日数据，一格一天，颜色越深当天用量越大。
        rows += SettingRow.Custom(SettingRow.Custom.KIND_HEATMAP, data)
        rows +=
            SettingRow.Value(
                "活跃天数",
                "${s.optInt("activeDays")} 天 · 当前连续 ${s.optInt("currentStreakDays")} 天",
            )
        rows += SettingRow.Value("最长连续", "${s.optInt("longestStreakDays")} 天")
        rows +=
            SettingRow.Value(
                "单日峰值",
                CodaExtras.formatCount(s.optLong("peakDayTokens")) + " Token",
            )

        // 模型用量：各模型占比，按 token 从多到少。原页面只显示最常用的一个。
        val models = data.optJSONArray("models")
        if (models != null && models.length() > 0) {
            rows += SettingRow.Header("模型用量")
            val list =
                (0 until models.length())
                    .mapNotNull { i -> models.optJSONObject(i) }
                    .sortedByDescending { it.optLong("totalTokens", 0) }
            for (m in list.take(6)) {
                val id = m.optString("modelId").ifEmpty { "未知模型" }
                val share = (m.optDouble("share", 0.0) * 100).toInt()
                rows +=
                    SettingRow.Value(
                        id,
                        "${CodaExtras.formatCount(m.optLong("totalTokens"))} Token · $share%" +
                            " · ${m.optInt("requestCount")} 次",
                    )
            }
        }

        // 工具用量：哪些工具被调用得最多。
        val tools = data.optJSONArray("tools")
        if (tools != null && tools.length() > 0) {
            rows += SettingRow.Header("工具用量")
            val list =
                (0 until tools.length())
                    .mapNotNull { i -> tools.optJSONObject(i) }
                    .sortedByDescending { it.optInt("callCount", 0) }
            for (t in list.take(6)) {
                val name = t.optString("toolName").ifEmpty { t.optString("name") }
                if (name.isEmpty()) continue
                val calls = t.optInt("callCount")
                val errors = t.optInt("errorCount")
                val rate = (t.optDouble("errorRate", 0.0) * 100).toInt()
                rows +=
                    SettingRow.Value(
                        name,
                        if (errors > 0) "$calls 次 · 失败 $errors 次（$rate%）" else "$calls 次",
                    )
            }
        }

        rows += SettingRow.Value("刷新", "重新读取统计", "extras_refresh:usage")
        return SettingsPage("使用统计", rows)
    }

    /** 集成页：第三方连接入口。 */
    fun integrations(ctx: Context): SettingsPage =
        SettingsPage(
            "集成",
            listOf(
                SettingRow.Header("第三方"),
                SettingRow.Value("云服务", "GitHub 等云平台账号连接", "integrations_cloud"),
            ),
        )

    /** 云服务页：提供商的连接状态与添加入口。 */
    fun cloud(ctx: Context): SettingsPage {
        val rows = mutableListOf<SettingRow>()
        val login =
            com.coda.mobileui.core.GitHub
                .loginName(ctx)
        rows += SettingRow.Header("云服务提供商")
        if (login != null) {
            rows += SettingRow.Value("GitHub", "已连接：@$login · 点击管理", "cloud_github")
        } else {
            rows += SettingRow.Value("GitHub", "未连接 · 点击连接", "cloud_github")
        }
        rows += SettingRow.Value("添加云服务提供商", "选择要连接的云平台", "cloud_add")
        return SettingsPage("云服务", rows)
    }

    /** GitHub 页：未登录显示登录入口；已登录显示账号与浏览入口。 */
    fun github(ctx: Context): SettingsPage {
        val rows = mutableListOf<SettingRow>()
        val login =
            com.coda.mobileui.core.GitHub
                .loginName(ctx)
        if (login == null) {
            rows += SettingRow.Header("GitHub 集成")
            rows += SettingRow.Value("使用 GitHub 登录", "设备码授权：App 显示代码，浏览器输入即可", "github_login")
            rows += SettingRow.Value("说明", "登录后可浏览仓库、分支与 PR，并供 Agent 使用", "")
        } else {
            rows += SettingRow.Header("账号")
            rows += SettingRow.Value("已登录：@$login", "Coda 已连接到你的 GitHub", "")
            rows += SettingRow.Header("浏览")
            // 副标题「查看仓库列表、分支与 PR」描述的就是点进去必然看到的（#1115）。
            rows += SettingRow.Value("仓库", "", "github_repos")
            rows += SettingRow.Header("管理")
            rows += SettingRow.Value("退出登录", "清除本机保存的访问令牌", "github_logout")
        }
        return SettingsPage("GitHub", rows)
    }

    /** 插件页：数据来自运行时 plugins/overview（界面层异步加载后传入）。 */
    fun plugins(data: JSONObject?): SettingsPage {
        val rows = mutableListOf<SettingRow>()
        val ov = CodaExtras.parsePluginsOverview(data)
        if (ov == null) {
            rows += SettingRow.Header("已安装插件")
            rows += SettingRow.Value("正在读取…", "从运行时获取插件列表")
            return SettingsPage("插件", rows)
        }
        if (!ov.capabilitySupported) {
            rows += SettingRow.Header("插件能力")
            rows += SettingRow.Value("当前环境暂不支持插件", ov.capabilityReason ?: "内核报告插件能力不可用")
            rows += SettingRow.Value("刷新", "重新读取插件列表", "extras_refresh:plugins")
            return SettingsPage("插件", rows)
        }
        rows += SettingRow.Header("已安装插件")
        if (ov.installed.isEmpty()) {
            rows += SettingRow.Value("未安装插件", "从下方「浏览插件市场」安装")
        } else {
            ov.installed.forEach { p ->
                val parts = mutableListOf<String>()
                parts += if (p.enabled) "启用中" else "已停用"
                p.version?.let { parts += "v$it" }
                if (p.updateStatus != null) {
                    parts += p.latestVersion?.let { "有更新 → v$it" } ?: "有更新"
                }
                if (p.componentTypes.isNotEmpty()) {
                    parts += p.componentTypes.joinToString("·") { CodaExtras.componentKindLabel(it) }
                }
                rows += SettingRow.Value(p.name, parts.joinToString(" · "), "plugins_detail:${p.id}")
            }
        }
        if (ov.restorable.isNotEmpty()) {
            rows += SettingRow.Header("可恢复的内置插件")
            ov.restorable.forEach { p ->
                rows += SettingRow.Value(p.name, "点击恢复内置插件", "plugins_restore:${p.id}")
            }
        }
        rows += SettingRow.Header("插件市场")
        rows += SettingRow.Value("浏览插件市场", "打开全页查看市场源与可用插件", "plugins_market")
        rows +=
            SettingRow.Value(
                "已配置的插件市场源",
                if (ov.marketplaces.isEmpty()) {
                    "尚未配置，点开后可以新增"
                } else {
                    "${ov.marketplaces.size} 个源 · 点开后可以管理或新增"
                },
                "plugins_market_sources",
            )
        val pending = BuiltinMarketplaces.all.filterNot { it.isConfigured(ov.marketplaces) }
        if (pending.isNotEmpty()) {
            rows += SettingRow.Header("推荐市场源")
            pending.forEach { b ->
                rows += SettingRow.Value(b.title, b.summary, "plugins_add_builtin:${b.source}")
            }
        }
        rows += SettingRow.Value("刷新", "重新读取插件列表与市场", "extras_refresh:plugins")
        return SettingsPage("插件", rows)
    }

    /** 插件市场全页：市场源列表、可用插件安装与索引刷新。 */
    fun pluginMarket(data: JSONObject?): SettingsPage {
        val rows = mutableListOf<SettingRow>()
        val ov = CodaExtras.parsePluginsOverview(data)
        if (ov == null) {
            rows += SettingRow.Header("市场源")
            rows += SettingRow.Value("正在读取…", "从运行时获取市场数据")
            return SettingsPage("插件市场", rows)
        }
        rows += SettingRow.Header("市场源")
        if (ov.marketplaces.isEmpty()) {
            rows += SettingRow.Value("尚未配置市场源", "在插件页的「已配置的插件市场源」中新增")
        } else {
            ov.marketplaces.forEach { m ->
                val detail =
                    buildString {
                        append(m.pluginCount).append(" 个插件")
                        if (m.isOfficial) append(" · 官方")
                        m.lastUpdated?.let { append(" · 更新于 ").append(it) }
                        m.refreshFailure?.let { append(" · 刷新失败：").append(it) }
                    }
                rows += SettingRow.Value(m.name, detail)
            }
        }
        rows += SettingRow.Value("更新市场索引", "重新拉取全部市场源的插件索引", "market_refresh")
        rows += SettingRow.Value("管理市场源", "新增或移除已配置的市场源", "plugins_market_sources")
        rows += SettingRow.Header("可用插件")
        if (ov.available.isEmpty()) {
            rows += SettingRow.Value("没有可用插件", "先添加市场源，再更新索引")
        } else {
            ov.available.forEach { p ->
                val detail =
                    buildString {
                        append(p.marketplace)
                        p.version?.let { append(" · v").append(it) }
                        if (p.installed) append(" · 已安装")
                    }
                // 插件名来自外部市场索引（不可信），可能含分隔符 |：URL 编码后再拼 key。
                val enc = java.net.URLEncoder.encode(p.name, "UTF-8")
                val encMarket = java.net.URLEncoder.encode(p.marketplace, "UTF-8")
                rows += SettingRow.Value(p.name, detail, "market_install:$enc|$encMarket")
            }
        }
        if (ov.restorable.isNotEmpty()) {
            rows += SettingRow.Header("可恢复的内置插件")
            ov.restorable.forEach { p ->
                rows += SettingRow.Value(p.name, "点击恢复内置插件", "plugins_restore:${p.id}")
            }
        }
        rows += SettingRow.Value("刷新", "重新读取市场数据", "extras_refresh:plugins")
        return SettingsPage("插件市场", rows)
    }

    /** MCP 服务器页：数据来自运行时 mcp/list（界面层异步加载后传入）。 */
    fun mcp(data: JSONObject?): SettingsPage {
        val rows = mutableListOf<SettingRow>()
        rows += SettingRow.Header("已配置服务器")
        if (data == null) {
            rows += SettingRow.Value("正在读取…", "从运行时获取 MCP 状态")
            return SettingsPage("MCP 服务器", rows)
        }
        val items = CodaExtras.parseMcpServers(data)
        if (items.isEmpty()) {
            rows += SettingRow.Value("未配置 MCP 服务器", "配置后在此查看连接状态")
        } else {
            items.forEach { m ->
                val detail =
                    buildString {
                        append(CodaExtras.mcpStatusLabel(m.status))
                        append(" · ").append(m.transport)
                        if (m.toolCount > 0) append(" · ").append(m.toolCount).append(" 工具")
                        m.error?.let { append(" · ").append(it.take(60)) }
                    }
                rows += SettingRow.Value(m.name, detail)
            }
        }
        rows += SettingRow.Value("刷新", "重新读取 MCP 状态", "extras_refresh:mcp")
        return SettingsPage("MCP 服务器", rows)
    }

    /** 定时任务页：读取运行时数据库的 automations 表；点击条目进入管理（启停/删除）。 */
    fun automations(ctx: Context): SettingsPage {
        val dbFile = File(File(ctx.filesDir, "zcode-data/.zcode/v2"), "tasks-index.sqlite")
        val items = cachedAutomations() ?: return loadingPage("定时任务", SnapshotKeys.AUTOMATIONS)
        val rows = mutableListOf<SettingRow>()
        SnapshotFallback.reasonFor(SnapshotKeys.AUTOMATIONS)?.let {
            rows += SettingRow.Header("读取失败")
            rows += SettingRow.Value("任务数据库读取失败", it)
            rows += SettingRow.Value("重新读取", "修复后点这里重试", "settings_reload:${SnapshotKeys.AUTOMATIONS}")
        }
        rows += SettingRow.Header("已创建任务")
        if (items.isEmpty()) {
            rows += SettingRow.Value("暂无定时任务", "在对话中让 Agent 创建，例如：每天早上 9 点总结待办")
        } else {
            items.forEach { a ->
                val detail =
                    buildString {
                        append(a.cron)
                        append(" · ")
                        append(
                            when {
                                a.lifecycle == "completed" -> "已完成"
                                !a.enabled -> "已停用"
                                else -> "启用中"
                            },
                        )
                        if (!a.recurring) append(" · 一次性")
                        append(" · 已运行 ").append(a.runCount).append(" 次")
                        a.nextRunAt?.let { append(" · 下次 ").append(CodaExtras.formatTs(it)) }
                        if (a.lastError != null) append(" · 上次失败")
                    }
                rows +=
                    SettingRow.Value(
                        a.title.ifEmpty { "（未命名任务）" },
                        detail,
                        "automation_edit:${a.id}",
                    )
            }
        }
        rows += SettingRow.Value("刷新", "重新读取任务列表", "extras_refresh:automations")
        return SettingsPage("定时任务", rows)
    }

    /** 钩子页：读取工作区与用户级钩子配置；条目可查看、信任或删除。 */
    fun hooks(
        ctx: Context,
        workspacePath: String?,
    ): SettingsPage {
        val rows = mutableListOf<SettingRow>()
        val wp = workspacePath
        if (wp == null) {
            rows += SettingRow.Value("无法确定工作区路径", "核心尚未启动")
            return SettingsPage("钩子", rows)
        }
        // 快照里一次带齐发现结果与已信任摘要，渲染只读内存（OCR medium）。
        val cached = cachedHooks(wp) ?: return loadingPage("钩子", SnapshotKeys.HOOKS)
        val snap = cached.snapshot
        val trusted = cached.trusted
        // discover 已经把读取/解析失败收进 errors，但页面此前从不显示：
        // 「读取失败」与「确实没配钩子」在界面上长得一样（#237）。
        if (snap.errors.isNotEmpty()) {
            rows += SettingRow.Header("读取异常")
            snap.errors.forEach { rows += SettingRow.Value("配置读取失败", it) }
        }
        rows += SettingRow.Header("工作区钩子")
        if (snap.entries.isEmpty()) {
            rows +=
                SettingRow.Value(
                    if (snap.errors.isEmpty()) "未配置" else "未读到可用钩子（见上方读取异常）",
                    "点击下方「添加钩子」在工作区配置中新建",
                )
        } else {
            snap.entries.forEach { e ->
                val trust =
                    when {
                        e.declarationDigest in trusted -> "已信任"
                        e.source.editable -> "未信任"
                        else -> "只读来源"
                    }
                val detail =
                    buildString {
                        append(HooksCore.EVENT_LABELS[e.event] ?: e.event)
                        if (e.matcher != null) append(" · ").append(e.matcher)
                        append(" · ").append(trust)
                        if (e.command.isNotEmpty()) append(" · ").append(e.command.take(50))
                    }
                rows += SettingRow.Value(e.event, detail, "hooks_edit:${e.declarationDigest.take(16)}")
            }
        }
        rows += SettingRow.Header("用户级钩子")
        if (snap.userEntries.isEmpty()) {
            rows += SettingRow.Value("未配置", "用户级配置位于 HOME/.zcode/cli/config.json")
        } else {
            snap.userEntries.forEach { e ->
                val detail =
                    buildString {
                        append(HooksCore.EVENT_LABELS[e.event] ?: e.event)
                        if (e.matcher != null) append(" · ").append(e.matcher)
                        if (e.command.isNotEmpty()) append(" · ").append(e.command.take(50))
                    }
                rows += SettingRow.Value(e.event, detail, "hooks_edit:${e.declarationDigest.take(16)}")
            }
        }
        rows += SettingRow.Value("添加钩子", "在工作区 .zcode/config.json 中新建 command 钩子", "hooks_new")
        rows += SettingRow.Value("刷新", "重新扫描钩子配置", "extras_refresh:hooks")
        return SettingsPage("钩子", rows)
    }

    /** 手机控制页：无障碍服务与本机 MCP 服务器开关。 */
    fun phoneControl(ctx: Context): SettingsPage {
        val rows = mutableListOf<SettingRow>()
        val enabled = PhoneControl.isEnabled(ctx)
        val accEnabled =
            PhoneAccessibilityService.isEnabledInSystem(ctx) || PhoneAccessibilityService.isEnabled()
        rows += SettingRow.Header("手机控制")
        // 副标题只说状态，不再复述「能读屏、能点击」（#1115）：那串能力说明既长
        // 又与开关表达同一件事，已挪到首次开启时的一次性卡片。
        // 「已停止」必须留——它是故障时唯一的线索。
        rows +=
            SettingRow.Toggle(
                "启用手机控制",
                PhoneControl.statusText(ctx),
                enabled,
                "phone_control_enable",
            )
        rows +=
            SettingRow.Value(
                "无障碍授权",
                if (accEnabled) "已授权" else "未授权 · 点击前往系统设置开启「Coda 手机控制」",
                "phone_control_accessibility",
            )
        rows += SettingRow.Header("可用工具")
        rows +=
            SettingRow.Value(
                "工具列表",
                "dump_ui / screenshot / tap / long_press / swipe / tap_element / type_text / press_key / open_app / wait",
            )
        if (enabled) {
            rows += SettingRow.Value("重新同步配置", "重新写入内核 MCP 配置", "phone_control_sync")
        }
        return SettingsPage("手机控制", rows)
    }

    /** 系统页：移动端真实可操作项（运行状态、存储与日志、关于）。 */
    fun system(ctx: Context): SettingsPage {
        val rows = mutableListOf<SettingRow>()
        val ctrl = ZController.get(ctx)
        rows += SettingRow.Header("运行状态")
        val coreState =
            when {
                ctrl.runtime.isRunning -> "运行中"
                ctrl.runtime.isStarting -> "启动中…"
                else -> "已停止"
            }
        // 核心状态不再单占一行：它是只读状态，与下面这条唯一的动作行说的是同一件事。
        // 合并后「已停止 / 启动中…」仍然可见（故障时不会静默），但正常运行时不再多占一屏。
        rows += SettingRow.Value("重启核心", "$coreState · 重新启动运行时，供应商等配置变更后生效", "system_restart")
        rows += SettingRow.Header("存储与日志")
        rows += SettingRow.Value("清理临时文件", "删除运行时临时目录中的缓存文件", "system_clear_tmp")
        rows += SettingRow.Value("日志位置", "复制日志目录路径到剪贴板", "system_copy_logs")
        return SettingsPage("系统", rows)
    }

    /** 关于页：版本、开源许可与项目信息（作为设置一级界面）。 */
    fun about(ctx: Context): SettingsPage =
        SettingsPage(
            "关于",
            listOf(
                SettingRow.Header("应用"),
                // 点版本号即检查更新：不额外占一行，符合「关于页看版本」的常见直觉。
                SettingRow.Value(
                    "版本",
                    "${appVersion(ctx)}（${UpdateChecker.channelLabel}）",
                    "check_update",
                ),
                SettingRow.Header("开源许可"),
                // 两条许可都点开同一张许可卡片（正文本来就同时讲 AGPL 与 Apache）：
                // 纯展示的「AGPL-3.0」文字行删掉，但用户仍要能点开看到完整许可。
                SettingRow.Value("Coda 许可", "AGPL-3.0", "system_license"),
                SettingRow.Value("内置内核许可", "来自 zCode 开源项目，Apache-2.0", "system_license_kernel"),
                SettingRow.Header("项目"),
                SettingRow.Value("项目主页", "github.com/happy-everyday-everyweek/coda", "system_github"),
            ),
        )

    private fun appVersion(ctx: Context): String =
        try {
            ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "—"
        } catch (_: Throwable) {
            "—"
        }

    /** 浏览器控制页：开关、引擎状态与数据清理，均由 BrowserControl 提供真实状态。 */
    fun browser(ctx: Context): SettingsPage {
        val enabled = BrowserControl.isEnabled(ctx)
        val rows = ArrayList<SettingRow>()
        // 「引擎标识 · coda-webview」是纯实现细节，删掉（#1106）。
        // 但「开了开关、引擎却从没起来」这个状态必须留一个出口（#1115）：
        // 那时每条命令都会回 backend_unavailable，用户否则完全看不出问题。
        // 措辞只陈述事实，不暗示故障（OCR #1127）：引擎是按需懒启动的——旋转或
        // 离开页面会销毁它，下一条命令再重建。所以「未就绪」在功能完全正常时也会
        // 出现，写成故障口吻会把用户引去排查一个不存在的问题。
        // 「运行中」= 现在已有实例；「按需启动」= 下一条命令会用，这本来就是设计。
        // 这是进入页面那一刻的快照：引擎懒启动且没有状态回调，页面停留期间
        // 后台命令建了实例也不会自动刷新（onResume 重进才更新）。这里只用来
        // 区分「现在有实例」，不承诺实时。
        val engineState = if (BrowserControl.hasEngineInstance()) "运行中" else "按需启动"
        rows.add(
            SettingRow.Toggle(
                "开启浏览器控制",
                "允许 Agent 驱动内置浏览器访问网页 · $engineState",
                enabled,
                "browser_enabled",
            ),
        )
        rows.add(SettingRow.Header("数据"))
        // 副标题「清除」与标题逐字重复，删掉（#1115）。
        rows.add(SettingRow.Value("清除浏览器数据", "", "browser_clear_data"))
        return SettingsPage("浏览器控制", rows)
    }

    /**
     * 实验性 Web UI 设置页。
     *
     * 资产不打进 APK：首次开启时从 GitHub Release 拉取 coda-webui.zip，解压到
     * filesDir/webui/dist/，再由内置 HTTP 服务承载。这一页只编排状态展示与入口，
     * 动作处理在 SettingsDetailActivity（webui_download / webui_start / webui_stop）。
     */
    fun webUi(
        store: SettingsStore,
        ctx: Context,
    ): SettingsPage {
        val downloaded = WebUiHost.isDownloaded(ctx)
        val version = WebUiHost.downloadedVersion(ctx)
        val running = WebUiHost.isRunning()
        val rows = mutableListOf<SettingRow>()
        rows.add(SettingRow.Header("实验性功能"))
        rows.add(
            SettingRow.Value(
                "功能状态",
                "实验性：功能与接口可能随时调整，不建议长期依赖",
            ),
        )
        rows.add(SettingRow.Header("总开关"))
        // 运行状态不再单占一行（#1106）：它和开关说的是同一件事。但「启动失败」是故障态，
        // 删掉就没有出路了，所以状态并进开关副标题——正常与故障都还看得见。
        rows.add(
            SettingRow.Toggle(
                "启用 Web UI",
                "在局域网内通过浏览器访问本机会话 · ${WebUiHost.status()}",
                store.webUiEnabled,
                "webui_enabled",
            ),
        )
        rows.add(SettingRow.Header("前端资产"))
        if (downloaded) {
            // 「已下载版本」并进可点的「重新下载」副标题（#1106）：版本信息不丢，但不再单独占一行。
            rows.add(
                SettingRow.Value(
                    "重新下载",
                    "${version ?: "未知版本"} · 从 GitHub Release 拉取最新版",
                    "webui_download",
                ),
            )
        } else {
            rows.add(
                SettingRow.Value(
                    "尚未下载",
                    "首次使用需联网从 GitHub 拉取（约几 MB）",
                    "webui_download",
                ),
            )
        }
        // 删掉状态行之后，未运行且未下载时这一组会只剩一个空标题（截图里已确认）：
        // 标题跟着内容一起加，不留悬空分组。
        if (running) {
            val addr = WebUiHost.localAddresses().firstOrNull()
            rows.add(SettingRow.Header("服务"))
            // 地址必须带本次运行的凭据：服务对全部局域网设备开放，裸地址会被 401 拒绝。
            rows.add(SettingRow.Value("访问地址", WebUiHost.accessUrl(addr ?: "本机IP")))
            rows.add(SettingRow.Value("停止服务", "断开局域网访问", "webui_stop"))
        } else if (downloaded) {
            rows.add(SettingRow.Header("服务"))
            rows.add(SettingRow.Value("启动服务", "开始局域网访问", "webui_start"))
        }
        // 「数据来源」与「安全边界」两行长文改成首次开启时的一次性提示（#1106）：
        // 由 SettingsDetailActivity.showWebUiNotice() 在第一次打开总开关时用卡片讲一次。
        return SettingsPage("Web UI", rows)
    }

    /**
     * 宠物设置页（总入口）。
     *
     * 这一页只放"分类入口 + 总开关"，具体细项拆到子页里：
     * 形象、出现位置、行为。这样以后加新能力（提醒、语气、与其他应用联动）
     * 只需要加一个分类，不会把这一页堆成一大坨。
     */
    fun pet(
        store: SettingsStore,
    ): SettingsPage {
        // 快照未就位就先画加载态，磁盘读取交给 [prewarm]（#922）。
        val skins =
            when (val v = skinsView()) {
                SkinsView.Loading -> return loadingPage("宠物", SnapshotKeys.PETS)
                SkinsView.Unavailable -> return unavailableSkinsPage("宠物")
                is SkinsView.Ready -> v.skins
            }
        // Ready 的非空不变量只在 skinsView() 里隐式保证：保留局部兜底，
        // 避免未来改动让 first() 重新引入旧的整页崩溃（OCR #922 low）。
        val current = skins.firstOrNull { it.id == store.petSkinId } ?: skins.firstOrNull() ?: return unavailableSkinsPage("宠物")
        val rows = mutableListOf<SettingRow>()
        // 顶部留一块给趴着的宠物本体，由设置页自己往里画。
        // key 必须是**页面 key**（这里就是 "pet"），PetStageView 拿它判断
        // petSettingsVisible(pageKey)；写成别的名字会让这一页永远不显示宠物。
        rows.add(
            SettingRow.Custom(
                kind = SettingRow.Custom.KIND_PET_STAGE,
                key = "pet",
            ),
        )
        rows.add(SettingRow.Header("总开关"))
        rows.add(
            SettingRow.Toggle(
                "启用宠物",
                "关掉后任何页面都不再出现",
                store.petEnabled,
                "pet_enabled",
            ),
        )
        rows.add(SettingRow.Header("设置"))
        // 分类入口：指向子页（SettingsDetailActivity 按 key 路由）
        rows.add(SettingRow.Category("pet_appearance", "形象", "当前：${current.title}", R.drawable.ic_logo_spark))
        rows.add(SettingRow.Category("pet_places", "出现位置", "会话页、设置页分别是否显示", R.drawable.ic_layers))
        rows.add(SettingRow.Category("pet_behavior", "行为", "动态效果与提示方式", R.drawable.ic_zap))
        // 「它现在会做什么」四行删掉（#1106）：开了就知道，不需要预先读四条说明。
        return SettingsPage("宠物", rows)
    }

    /** 宠物 → 形象。 */
    fun petAppearance(
        store: SettingsStore,
    ): SettingsPage {
        val skins =
            when (val v = skinsView()) {
                SkinsView.Loading -> return loadingPage("形象", SnapshotKeys.PETS)
                SkinsView.Unavailable -> return unavailableSkinsPage("形象")
                is SkinsView.Ready -> v.skins
            }
        val current = skins.firstOrNull { it.id == store.petSkinId } ?: skins.firstOrNull() ?: return unavailableSkinsPage("形象")
        val rows = mutableListOf<SettingRow>()
        rows.add(SettingRow.Header("形象"))
        rows.add(SettingRow.Value("当前形象", current.title, "pet_skin"))
        rows.add(SettingRow.Value("可用数量", "${skins.size} 个", ""))
        rows.add(SettingRow.Header("来自 critter 的五个形象"))
        for (skin in skins) {
            rows.add(SettingRow.Radio(skin.title, skin.id == current.id, "pet_pick=${skin.id}"))
        }
        return SettingsPage("形象", rows)
    }

    /** 宠物 → 出现位置。 */
    fun petPlaces(store: SettingsStore): SettingsPage =
        SettingsPage(
            "出现位置",
            listOf(
                SettingRow.Header("会话页"),
                // 副标题「会话页输入框上方的提示条」只是把标题展开（#1115），
                // 而分组标题「会话页」已经交代了位置。
                SettingRow.Toggle("输入框上方", "", store.petInComposer, "pet_in_composer"),
                SettingRow.Header("设置页"),
                SettingRow.Toggle("宠物设置页", "也就是宠物页顶部趴着的那只", store.petInSettings, "pet_in_settings"),
                SettingRow.Toggle(
                    "其它设置页",
                    "外观、使用统计等页面顶部；默认关闭，避免到处都有它",
                    store.petInOtherSettings,
                    "pet_in_other_settings",
                ),
            ),
        )

    /** 宠物 → 行为。 */
    fun petBehavior(store: SettingsStore): SettingsPage =
        SettingsPage(
            "行为",
            listOf(
                SettingRow.Header("显示方式"),
                SettingRow.Toggle(
                    "减少动态效果",
                    "只换表情，不播放逐格动画；系统开了移除动画时强制生效",
                    store.petReduceMotion,
                    "pet_reduce_motion",
                ),
            ),
        )

    // 静态页面表；日志页每次打开都要重新统计，不缓存在这里，直接调 [logsPage]。

    /**
     * 系统提示词页。
     *
     * 内核把系统提示词拆成若干段落文件，启动时读取；这里直接编辑那些文件。
     * 修改后需要重启内核生效。AGENTS.md 不在这里维护——用工作区的文件功能即可编辑。
     */
    fun systemPrompt(): SettingsPage {
        val rows = mutableListOf<SettingRow>()
        SnapshotFallback.reasonFor(SnapshotKeys.SYSPROMPTS)?.let {
            rows += SettingRow.Header("读取失败")
            rows += SettingRow.Value("模板状态读取失败", it)
            rows += SettingRow.Value("重新读取", "修复后点这里重试", "settings_reload:${SnapshotKeys.SYSPROMPTS}")
        }
        rows += SettingRow.Header("模板文件")
        // 状态来自后台快照（#743）：这里在主线程渲染，绝不能逐份读文件算摘要。
        val status = cachedPromptStatus()
        SystemPrompts.all.forEach { item ->
            // OCR low #402：Item.summary 之前从未被读取。把模板用途接进副标题，
            // 状态仍跟在后面，信息不丢。
            val state = status?.get(item.file) ?: "读取中…"
            rows += SettingRow.Value(item.title, "${item.summary} · $state", "sysprompt_edit:${item.file}")
        }
        // 「目录」绝对路径与「生效方式 · 重启内核」删掉（#1106）：前者对用户无意义，
        // 后者已由保存后的自动重启承载（openSystemPromptEditor → restartCoreForPrompts）。
        return SettingsPage("系统提示词", rows)
    }

    /** 读取 Coda Bot 配置；设置页与聊天页共用同一份本地存储。 */
    private fun codaBotProfile(ctx: Context) =
        com.coda.mobileui.personal.CodaBotStore
            .profile(ctx)

    /** 首页只读内存，且预热完成不会主动重绘。不能把未就绪的动画形象误报为本地图片。 */
    internal fun codaBotSkinTitle(
        skinId: String,
        avatarUri: String,
    ): String {
        if (avatarUri.isNotBlank()) return "自定义图片"
        val skins = cachedPets() ?: return "形象待加载"
        return skins.firstOrNull { it.id == skinId }?.title ?: "动画形象"
    }

    private fun codaBotBrief(
        value: String,
        fallback: String,
    ): String =
        value
            .trim()
            .replace('\n', ' ')
            .take(24)
            .ifEmpty { fallback }

    private fun codaBotModelBrief(model: String): String = if (model.isBlank()) "未选择" else model

    /** Coda Bot → 形象与名称。 */
    fun codaBotAppearance(ctx: Context): SettingsPage {
        val profile = codaBotProfile(ctx)
        val rows = mutableListOf<SettingRow>()
        // 名称 / 本地图片 / 动画都不依赖皮肤：先渲染，只有「动画形象」的皮肤选项
        // 等 skinsView（OCR #922 low：之前整页都被皮肤快照挡在后面，加载期间名称也看不到）。
        rows += SettingRow.Header("名称")
        rows += SettingRow.Value("显示名称", profile.name, "coda_bot_name")
        rows += SettingRow.Header("动画形象")
        when (val v = skinsView()) {
            SkinsView.Loading -> {
                rows += SettingRow.Value("正在读取皮肤…", "稍后自动更新", "")
            }

            SkinsView.Unavailable -> {
                rows += petsUnavailableRow("请稍后重试或重新读取")
            }

            is SkinsView.Ready -> {
                for (skin in v.skins) {
                    rows +=
                        SettingRow.Radio(
                            skin.title,
                            profile.avatarUri.isEmpty() && profile.avatarSkinId == skin.id,
                            "coda_bot_skin=${skin.id}",
                        )
                }
            }
        }
        rows +=
            SettingRow.Value(
                "本地图片",
                if (profile.avatarUri.isBlank()) "从相册选择" else "已设置，点击更换",
                "coda_bot_avatar_pick",
            )
        if (profile.avatarUri.isNotBlank()) {
            rows += SettingRow.Value("恢复动画形象", "移除本地图片", "coda_bot_avatar_clear")
        }
        rows += SettingRow.Header("动画")
        rows += SettingRow.Toggle("显示动画形象", "聊天页底部的动画形象", profile.petAnimation, "coda_bot_pet_animation")
        return SettingsPage("形象与名称", rows)
    }

    /**
     * Coda Bot → 人设与提示词。
     *
     * 两段文字本来是两个页面，删掉各自的说明行之后「系统提示词」只剩一行可点内容，
     * 单独成页要多点一次才看到同样的一个编辑入口（#1106「顺手检查」）。
     */
    fun codaBotPersona(ctx: Context): SettingsPage {
        val profile = codaBotProfile(ctx)
        return SettingsPage(
            "人设与提示词",
            listOf(
                SettingRow.Header("Bot 人设"),
                SettingRow.Value("人设内容", codaBotBrief(profile.persona, "未设置"), "coda_bot_persona_edit"),
                SettingRow.Value("恢复默认", "回到内置的温和、真诚描述", "coda_bot_persona_reset"),
                SettingRow.Header("说话方式"),
                // 回复口吻与上下文条数以前写死在内核默认里，用户填的人设管不到说话风格（#1102 B3/B1）。
                SettingRow.Value("回复口吻", codaBotBrief(profile.replyStyle, "沿用内核默认"), "coda_bot_reply_style"),
                SettingRow.Value("上下文条数", "${profile.privateContextSize} 条", "coda_bot_context_size"),
                // 文案对齐内核语义：这个开关是「私聊整体静音」，连用户主动发消息也不回，
                // 不是「只停主动开口」。写错会让用户以为 Bot 坏了（OCR 3310）。
                SettingRow.Toggle(
                    "暂停私聊回复",
                    "开启后 Bot 不回复任何消息，只记录聊天历史",
                    profile.privateReplyPaused,
                    "coda_bot_reply_paused",
                ),
                SettingRow.Header("系统提示词"),
                SettingRow.Value("提示词内容", codaBotBrief(profile.systemPrompt, "未设置"), "coda_bot_prompt_edit"),
            ),
        )
    }

    /** Coda Bot → 了解你。 */
    fun codaBotMemory(ctx: Context): SettingsPage {
        val profile = codaBotProfile(ctx)
        val count =
            com.coda.mobileui.personal.CodaBotStore
                .messages(ctx)
                .size
        return SettingsPage(
            "了解你",
            listOf(
                SettingRow.Header("你的资料"),
                SettingRow.Value("你的称呼", profile.userName, "coda_bot_user_name"),
                SettingRow.Value("关于你", codaBotBrief(profile.userAbout, "补充偏好与背景"), "coda_bot_user_about"),
                SettingRow.Header("本地记忆"),
                SettingRow.Value("聊天记录", "$count 条"),
                SettingRow.Value("导出聊天记录", "分享为文本", "coda_bot_export"),
                SettingRow.Value("清除聊天记录", "只清除 Coda Bot 的本地会话", "coda_bot_clear"),
            ),
        )
    }

    /** Coda Bot → 规划与回复模型。 */
    fun codaBotModels(ctx: Context): SettingsPage {
        val profile = codaBotProfile(ctx)
        return SettingsPage(
            "规划与回复模型",
            listOf(
                SettingRow.Header("规划模型"),
                SettingRow.Value(
                    "规划模型",
                    "${codaBotModelBrief(profile.plannerModel)} · ${profile.plannerProviderId.ifBlank { "未选择" }}",
                    "coda_bot_planner",
                ),
                SettingRow.Header("回复模型"),
                SettingRow.Value(
                    "回复模型",
                    "${codaBotModelBrief(profile.replyModel)} · ${profile.replyProviderId.ifBlank { "未选择" }}",
                    "coda_bot_reply",
                ),
                SettingRow.Value("模型供应商", "在模型设置里添加或修改", "coda_bot_open_providers"),
            ),
        )
    }

    /** Coda Bot → 聊天与数据。 */
    fun codaBotChat(ctx: Context): SettingsPage {
        val profile = codaBotProfile(ctx)
        val forwardsEvents =
            com.coda.mobileui.personal.CodaBotStore
                .forwardsCodingEvents(ctx)
        return SettingsPage(
            "聊天与数据",
            listOf(
                SettingRow.Header("聊天气泡"),
                SettingRow.Radio("标准", profile.bubbleStyle == 0, "coda_bot_bubble=0"),
                SettingRow.Radio("紧凑", profile.bubbleStyle == 1, "coda_bot_bubble=1"),
                SettingRow.Header("事件"),
                SettingRow.Toggle(
                    "转发 Coding Agent 事件",
                    "会话完成或请求审批时告诉 Bot；关掉后不主动开口",
                    forwardsEvents,
                    "coda_bot_forward_events",
                ),
                SettingRow.Header("数据"),
                SettingRow.Value("导出聊天记录", "分享给其它应用", "coda_bot_export"),
                SettingRow.Value("清除聊天记录", "不影响 Coding Agent", "coda_bot_clear"),
            ),
        )
    }

    /**
     * 数据备份页。
     *
     * 覆盖设置、模型供应商、提示词、Coda 会话记录、Coding Agent 数据与 Linux
     * 根文件系统的整体导出与导入。
     */
    fun backup(): SettingsPage {
        val rows = mutableListOf<SettingRow>()
        rows += SettingRow.Header("备份")
        rows += SettingRow.Value("导出数据", "按分类勾选，默认全选；文件名标注全量/部分", "backup_export")
        rows += SettingRow.Value("导入数据", "从 Coda 备份恢复；导入前自动尝试建回滚点", "backup_import")
        rows += SettingRow.Header("从其他应用导入")
        rows +=
            SettingRow.Value(
                "导入聊天记录",
                "DeepSeek、ChatGPT、Codex、Claude Code、Interchange",
                "chat_import",
            )
        rows += SettingRow.Value("支持的来源与能力", "各来源能带过来什么、缺什么", "chat_import_sources")
        // 「可备份内容」与「不包含」删掉（#1106）：前者与勾选界面里的分类重复，
        // 后者改成导出前在勾选卡片里讲一次（pickBackupCategories）。
        // #1107 核实：那句「不含 Coda 会话记录、日志」与实际行为相反，
        // 修正落在勾选卡片的 intro 上（SettingsDetailActivity.pickBackupCategories）。
        return SettingsPage("数据备份", rows)
    }

    /**
     * 日志页。
     *
     * 只读展示当前日志的统计与最近内容；真正的查看/复制/导出入口是页面里的操作行，
     * 由 SettingsDetailActivity 处理（它拿着 Activity 上下文才能做剪贴板与文件写入）。
     */
    fun logsPage(ctx: Context): SettingsPage {
        val dir =
            com.coda.mobileui.core.AppLog
                .dir()
        val file =
            com.coda.mobileui.core.AppLog
                .currentFile()
        val size = file?.let { if (it.isFile) it.length() else 0L } ?: 0L
        // 行数统计要有上限（OCR high）：日志单文件 4MB，整份 useLines 会把
        // 上万行解码成 String，在 currentPage() 的主线程上做有 ANR 风险。
        // 小文件照旧精确统计；超过阈值只按字节扫尾部，并标明是「最近」的行数。
        val tailBytes = 256L * 1024
        val partial = size > tailBytes
        val lines =
            file?.takeIf { it.isFile }?.let { f ->
                runCatching {
                    if (partial) countTailLines(f, tailBytes) else f.useLines { seq -> seq.count() }
                }.getOrDefault(0)
            } ?: 0
        val lineText = if (partial) "最近 ${readable(tailBytes)} 共 $lines 行" else "$lines 行"
        // 目录取不到是故障态，必须留下出路（#1106 的保留原则）：删掉绝对路径，
        // 但不能把「日志写不出去」这件事一起删掉。
        val storageRow =
            if (dir == null) {
                SettingRow.Value("日志目录不可用", "应用私有目录不可写，日志无法落盘")
            } else {
                SettingRow.Value("大小与行数", "${readable(size)} · $lineText")
            }
        return SettingsPage(
            "日志",
            listOf(
                // 目录绝对路径与文件名删掉（#1106）：要复制路径有「系统 → 日志位置」。
                // 「大小与行数」是动态数据，保留。
                SettingRow.Header("存储位置"),
                storageRow,
                SettingRow.Header("排障"),
                // #1102 B4：内核日志级别（默认 INFO）平时够用，排障时才需要 DEBUG。
                SettingRow.Toggle(
                    "内核调试日志",
                    "开启后内核日志级别调到 DEBUG，重新打开 Bot 页后生效",
                    codaBotProfile(ctx).kernelDebugLog,
                    "kernel_debug_log",
                ),
                SettingRow.Header("操作"),
                // Value 带 key 即可点击：这两个 key 由 SettingsDetailActivity 接。
                // 副标题「在卡片里查看日志并复制或导出」只是把标题说长一遍（#1115）。
                SettingRow.Value("查看与导出", "", "logs_view"),
                SettingRow.Value("清空日志", "删除现有日志文件并重新开始", "logs_clear"),
                SettingRow.Header("说明"),
                SettingRow.Value(
                    "内容范围",
                    "启动、内核通信、网关与环境装配、崩溃前的最近 200 行",
                ),
            ),
        )
    }

    /** 按字节数换行，只扫尾部一段，不把日志解码成 String（OCR high）。 */
    private fun countTailLines(
        file: File,
        tailBytes: Long,
    ): Int =
        java.io.RandomAccessFile(file, "r").use { raf ->
            raf.seek((file.length() - tailBytes).coerceAtLeast(0L))
            var count = 0
            val buf = ByteArray(64 * 1024)
            while (true) {
                val read = raf.read(buf)
                if (read <= 0) break
                for (i in 0 until read) {
                    if (buf[i] == '\n'.code.toByte()) count++
                }
            }
            count
        }

    private fun readable(bytes: Long): String =
        when {
            bytes >= 1024 * 1024 -> String.format(Locale.US, "%.1f MB", bytes / 1024.0 / 1024.0)
            bytes >= 1024 -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
            else -> "$bytes B"
        }
}
