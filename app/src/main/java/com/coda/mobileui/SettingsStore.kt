package com.coda.mobileui

import android.content.Context
import android.content.SharedPreferences
import androidx.appcompat.app.AppCompatDelegate
import com.coda.mobileui.core.AppLog
import com.coda.palette.PaletteStyle

/**
 * 用户设置存储。
 *
 * 外观相关的项已经是真实功能：主题模式、自定义主色、自动取色、界面字号都会持久化，
 * 并在页面重建后立即生效。
 */
class SettingsStore private constructor(
    context: Context,
) {
    init {
        // 并列列表必须等长（OCR #895）：名字/颜色/主题、字号与字号名都按同一下标取值，
        // 只加一处就会静默错位（主色名与颜色对不上、图标套件错档）。这里启动即失败。
        requireSameSize(
            "ACCENT_NAMES" to ACCENT_NAMES.size,
            "ACCENT_COLORS" to ACCENT_COLORS.size,
            "ACCENT_THEMES" to ACCENT_THEMES.size,
        )
        requireSameSize("FONT_SCALES" to FONT_SCALES.size, "FONT_SCALE_NAMES" to FONT_SCALE_NAMES.size)
        requireSameSize("CODE_FONT_SIZES" to CODE_FONT_SIZES.size, "CODE_FONT_SIZE_NAMES" to CODE_FONT_SIZE_NAMES.size)
    }

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** 读取系统模糊开关需要 application context（WindowManager 不持有 Activity）。 */
    private val appContext: Context = context.applicationContext

    /**
     * 固定键设置的内存快照（OCR #898）。
     *
     * 主题、字号、宠物、代码显示等固定键会在启动、页面重建与抽屉重绘等热路径上被反复读取，
     * 每次 getX 都要过 SharedPreferences 的全局锁并复检加载状态。这里在构造时用
     * `prefs.all` 一次性把固定键读进内存，之后 getter 只读快照（无锁、不碰磁盘），
     * setter 先更新快照、再异步落盘，同一进程内读写保持一致。
     *
     * 只覆盖固定键：`slashRecent` 与 `session_seen_*` 是读-改-写 / 按数量修剪的动态键，
     * 语义依赖 SharedPreferences 本身，仍直接读写，避免重写它们的并发与淘汰逻辑。
     */
    @Volatile
    private var snapshot = readSnapshot()

    private fun readSnapshot(): SettingsMemoryCache =
        SettingsMemoryCache(
            prefs.all.filterKeys { it != KEY_SLASH_RECENT && !it.startsWith(KEY_SESSION_SEEN) },
        )

    /** 写快照与落盘的互斥锁：保证同一键在快照与持久层里的先后顺序一致。 */
    private val snapshotWriteLock = Any()

    /** 启动回滚晚于 CodaApp 读主题。原地换整份快照，已持有本实例的调用方也能读到恢复值。 */
    internal fun reloadAfterRestore() {
        synchronized(snapshotWriteLock) { snapshot = readSnapshot() }
    }

    private fun readInt(
        key: String,
        def: Int,
    ): Int = snapshot.getInt(key, def)

    private fun readBoolean(
        key: String,
        def: Boolean,
    ): Boolean = snapshot.getBoolean(key, def)

    private fun readString(
        key: String,
        def: String,
    ): String = snapshot.getString(key, def)

    private fun writeInt(
        key: String,
        value: Int,
    ) {
        synchronized(snapshotWriteLock) {
            snapshot.put(key, value)
            prefs.edit().putInt(key, value).apply()
        }
    }

    private fun writeBoolean(
        key: String,
        value: Boolean,
    ) {
        synchronized(snapshotWriteLock) {
            snapshot.put(key, value)
            prefs.edit().putBoolean(key, value).apply()
        }
    }

    private fun writeString(
        key: String,
        value: String,
    ) {
        synchronized(snapshotWriteLock) {
            snapshot.put(key, value)
            prefs.edit().putString(key, value).apply()
        }
    }

    /** 主题模式：随系统 / 浅色 / 深色。读写都收口到合法范围（OCR R1）。 */
    var themeMode: Int
        get() = readInt(KEY_THEME_MODE, MODE_SYSTEM).coerceIn(MODE_SYSTEM, MODE_DARK)
        set(value) = writeInt(KEY_THEME_MODE, value.coerceIn(MODE_SYSTEM, MODE_DARK))

    /** 自动取色：开启且系统支持时跟随壁纸取色，否则使用自定义主色。 */
    var autoColor: Boolean
        get() = readBoolean(KEY_AUTO_COLOR, true)
        set(value) = writeBoolean(KEY_AUTO_COLOR, value)

    /**
     * 自定义主色（对应 ACCENT_THEMES 的下标）。读写都在合法范围内收口。
     *
     * ACCENT_NAMES / ACCENT_COLORS / ACCENT_THEMES 必须等长且下标对齐（OCR #895）：
     * 名称取 NAMES、主题取 THEMES、图标套件按同一下标 +1，任一处漏加都会静默错位。
     */
    var accentIndex: Int
        get() = readInt(KEY_ACCENT, 0).coerceIn(ACCENT_THEMES.indices)
        set(value) = writeInt(KEY_ACCENT, value.coerceIn(ACCENT_THEMES.indices))

    /** 界面字号档位（对应 FONT_SCALES 的下标）。 */
    var fontScaleIndex: Int
        get() = readInt(KEY_FONT_SCALE, 1).coerceIn(FONT_SCALES.indices)
        set(value) = writeInt(KEY_FONT_SCALE, value.coerceIn(FONT_SCALES.indices))

    /** 代码显示：显示行号。 */
    var showLineNumbers: Boolean
        get() = readBoolean(KEY_SHOW_LINE_NUMBERS, true)
        set(value) = writeBoolean(KEY_SHOW_LINE_NUMBERS, value)

    /** 代码显示：长行自动换行。 */
    var wrapLongLines: Boolean
        get() = readBoolean(KEY_WRAP_LONG_LINES, false)
        set(value) = writeBoolean(KEY_WRAP_LONG_LINES, value)

    // ---- 模糊与玻璃（#1105 / #1136） ----
    //
    // 粒度沿用 #1105：卡片遮罩 / 顶栏 / 底部栏各一个模糊开关，顶栏 / 底部栏各一个玻璃开关，
    // 模糊强度三档。键名保持 blur_* / glass_* 不变，已有配置不丢。
    //
    // 默认值改为「跟随系统」：系统通过 WindowManager.addCrossWindowBlurEnabledListener
    // 暴露模糊开关（省电模式/无障碍会关掉），未显式覆盖的位置直接取系统开关；
    // 用户手动拨过某个位置的开关后写入显式布尔值，以用户覆盖为准（#1136）。
    // 低于 Android 12 没有 RenderEffect 模糊，整组设置隐藏，但键仍保留。

    /** 当前系统模糊开关（API 31+ 的 isCrossWindowBlurEnabled；低版本恒为 false）。 */
    fun isSystemBlurEnabled(): Boolean {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.S) return false
        val wm = appContext.getSystemService(android.view.WindowManager::class.java) ?: return false
        return wm.isCrossWindowBlurEnabled
    }

    /** 某个位置的模糊/玻璃是否被用户显式覆盖（而非跟随系统）。 */
    fun hasExplicitOverride(key: String): Boolean = snapshot.contains(key)

    /**
     * 某个位置的模糊/玻璃最终是否生效。
     *
     * 显式覆盖优先；没覆盖时跟随 [systemEnabled]（Compose 侧传入实时监听的系统开关，
     * 默认读 [isSystemBlurEnabled]）。
     */
    fun isBlurEffective(
        key: String,
        systemEnabled: Boolean = isSystemBlurEnabled(),
    ): Boolean = if (hasExplicitOverride(key)) readBoolean(key, false) else systemEnabled

    /** 模糊/玻璃设置被修改时递增，Compose 读它触发重组（用户手动覆盖后立即生效）。 */
    private val blurRevisionState = androidx.compose.runtime.mutableIntStateOf(0)

    val blurRevision: Int
        get() = blurRevisionState.value

    private fun writeBlur(
        key: String,
        value: Boolean,
    ) {
        writeBoolean(key, value)
        blurRevisionState.intValue = blurRevisionState.intValue + 1
    }

    /** 半屏卡片遮罩的模糊。 */
    var blurSheetScrim: Boolean
        get() = isBlurEffective(KEY_BLUR_SHEET_SCRIM)
        set(value) = writeBlur(KEY_BLUR_SHEET_SCRIM, value)

    /** 顶栏模糊：把顶栏背后经过的内容糊掉。 */
    var blurTopBar: Boolean
        get() = isBlurEffective(KEY_BLUR_TOP_BAR)
        set(value) = writeBlur(KEY_BLUR_TOP_BAR, value)

    /** 底部栏模糊：把底部栏背后经过的内容糊掉。 */
    var blurBottomBar: Boolean
        get() = isBlurEffective(KEY_BLUR_BOTTOM_BAR)
        set(value) = writeBlur(KEY_BLUR_BOTTOM_BAR, value)

    /** 顶栏玻璃：半透明 + 描边 + 高光的玻璃拟态表面。 */
    var glassTopBar: Boolean
        get() = isBlurEffective(KEY_GLASS_TOP_BAR)
        set(value) = writeBlur(KEY_GLASS_TOP_BAR, value)

    /** 底部栏玻璃：半透明 + 描边 + 高光的玻璃拟态表面。 */
    var glassBottomBar: Boolean
        get() = isBlurEffective(KEY_GLASS_BOTTOM_BAR)
        set(value) = writeBlur(KEY_GLASS_BOTTOM_BAR, value)

    /** 模糊强度档位（对应 BLUR_STRENGTH_NAMES 的下标：轻 / 标准 / 强）。 */
    var blurStrengthIndex: Int
        get() = readInt(KEY_BLUR_STRENGTH, DEFAULT_BLUR_STRENGTH_INDEX).coerceIn(BLUR_STRENGTH_NAMES.indices)
        set(value) {
            writeInt(KEY_BLUR_STRENGTH, value.coerceIn(BLUR_STRENGTH_NAMES.indices))
            blurRevisionState.value = blurRevisionState.value + 1
        }

    /** 模糊/玻璃相关的设置项是否在当前系统版本上可用（低版本隐藏这些开关）。 */
    fun blurSettingsAvailable(): Boolean = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S

    /** 代码字号档位（对应 CODE_FONT_SIZES 的下标）。 */
    var codeFontSizeIndex: Int
        get() = readInt(KEY_CODE_FONT_SIZE, 1).coerceIn(CODE_FONT_SIZES.indices)
        set(value) = writeInt(KEY_CODE_FONT_SIZE, value.coerceIn(CODE_FONT_SIZES.indices))

    /** 浅色代码主题（对应 CODE_THEMES 的下标）。 */
    var codeThemeLightIndex: Int
        get() = readInt(KEY_CODE_THEME_LIGHT, 0).coerceIn(CODE_THEMES.indices)
        set(value) = writeInt(KEY_CODE_THEME_LIGHT, value.coerceIn(CODE_THEMES.indices))

    /** 深色代码主题（对应 CODE_THEMES 的下标）。 */
    var codeThemeDarkIndex: Int
        get() = readInt(KEY_CODE_THEME_DARK, 0).coerceIn(CODE_THEMES.indices)
        set(value) = writeInt(KEY_CODE_THEME_DARK, value.coerceIn(CODE_THEMES.indices))

    /** 发送消息后自动滚动到底部。 */
    var chatAutoScroll: Boolean
        get() = readBoolean(KEY_CHAT_AUTO_SCROLL, true)
        set(value) = writeBoolean(KEY_CHAT_AUTO_SCROLL, value)

    /** 输入框即时渲染 Markdown（粗体、标题、代码等边写边生效）。 */
    var inputMarkdownPreview: Boolean
        get() = readBoolean(KEY_INPUT_MD_PREVIEW, true)
        set(value) = writeBoolean(KEY_INPUT_MD_PREVIEW, value)

    /** 默认发送模式（0=Yolo，1=Build，2=Chat）。 */
    var defaultSendMode: Int
        get() = readInt(KEY_DEFAULT_SEND_MODE, 1).coerceIn(0, 2)
        set(value) = writeInt(KEY_DEFAULT_SEND_MODE, value.coerceIn(0, 2))

    /**
     * 斜杠命令最近使用（最多 5 个，去重）。
     *
     * 存储用 JSON 数组：逗号分隔会把含逗号的命令拆成两条，round-trip 不可逆。
     * 旧格式（非 JSON 数组）按逗号读一次，读到时就地迁移成 JSON，避免每次读取
     * 都重复走有损的旧格式；解析失败时退回逗号分隔，不会整条记录丢掉。
     * 损坏的 JSON 会写一条 WARN 日志（OCR #979），降级不再无声无息。
     */
    var slashRecent: List<String>
        get() {
            // 读也进锁（OCR #897）：addSlashRecent 是读-改-写，无锁读会看到写之间的
            // 中间态（旧值/新值交替），同一调用方前后两次读到的列表可能不一致。
            // 解码与「是否需要迁移」的判定在锁内完成，原值复核见下。
            synchronized(slashLock) {
                val raw = prefs.getString(KEY_SLASH_RECENT, "") ?: ""
                if (raw.isEmpty()) return emptyList()
                val items =
                    SlashRecentCodec.decode(raw) { corrupt ->
                        // 只记长度不记内容：日志目录对外可读，命令名可能来自用户输入。
                        AppLog.w(TAG, "slash_recent 是损坏的 JSON，已按旧逗号格式抢救（原值 ${corrupt.length} 字符）")
                    }
                // 在锁内复核原值：并发 addSlashRecent 已经写成新 JSON 时不能再用
                // 旧快照覆盖它。addSlashRecent 持锁调用本 getter，锁可重入。
                if (prefs.getString(KEY_SLASH_RECENT, "") == raw) {
                    val migrated = SlashRecentCodec.encode(items)
                    if (migrated != raw) {
                        // 旧格式只在这里完整读一次：写回后后续读取都走 JSON。
                        prefs.edit().putString(KEY_SLASH_RECENT, migrated).apply()
                    }
                }
                return items
            }
        }
        set(value) {
            // 与 addSlashRecent 共用 slashLock：两条写路径互斥，读-改-写不被覆盖（OCR R1）。
            // addSlashRecent 在持锁状态下走本 setter，synchronized 可重入，不会自锁。
            synchronized(slashLock) {
                prefs.edit().putString(KEY_SLASH_RECENT, SlashRecentCodec.encode(value)).apply()
            }
        }

    /** 记录一次斜杠命令使用。读-改-写加锁，并发调用不互相覆盖。 */
    fun addSlashRecent(name: String) {
        synchronized(slashLock) {
            slashRecent = listOf(name) + slashRecent.filter { it != name }
        }
    }

    /** 工作区根目录；为空表示尚未选定，由默认位置接管。 */
    var workspaceRoot: String
        get() = readString(KEY_WORKSPACE_ROOT, "")
        set(value) = writeString(KEY_WORKSPACE_ROOT, value)

    /** 主题模式对应的 AppCompat 夜间模式。 */
    val nightMode: Int
        get() =
            when (themeMode) {
                MODE_LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
                MODE_DARK -> AppCompatDelegate.MODE_NIGHT_YES
                else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
            }

    /**
     * 自定义主色的十六进制文本（仅用于回显）。非法格式一律当空串收口（OCR R1）。
     * 读写在 [normalizeHex] 里归一：去空白、大写、去 #、8 位色值取后 6 位（OCR #896）。
     */
    var customAccentHex: String
        get() = normalizeHex(readString(KEY_ACCENT_HEX, ""))
        set(value) = writeString(KEY_ACCENT_HEX, normalizeHex(value))

    /**
     * 配色风格（见 [com.coda.palette.PaletteStyle]）。持久化的是风格的 [PaletteStyle.id]，
     * 认不出的值（更早/更晚版本的安装包写的）回落到默认风格，不抛异常。
     */
    var paletteStyle: PaletteStyle
        get() = PaletteStyle.fromId(readString(KEY_PALETTE_STYLE, ""))
        set(value) = writeString(KEY_PALETTE_STYLE, value.id)

    // ---------------------------------------------------------------- 宠物

    /** 宠物形象 id（对应 PetSkins.all 里的一份皮肤）。 */
    var petSkinId: String
        // 默认形象是 Clawd（原项目的默认）。旧版本存过 "coda"，那是我自造的形象、
        // 现在已不存在；读到它时回退到 Clawd，否则会取不到皮肤而整只不显示。
        get() =
            readString(KEY_PET_SKIN, "clawd").let {
                if (it == "coda" || it.isEmpty()) "clawd" else it
            }
        set(value) = writeString(KEY_PET_SKIN, value)

    /** 宠物总开关。关掉后输入框上方不再出现，设置页里的装饰也一并隐藏。 */
    var petEnabled: Boolean
        // 实验性功能统一默认关闭（2026-10-21）：宠物移入实验性分组后，新用户
        // 不再默认看到它；已打开过的用户不受影响（SharedPreferences 里已存 true）。
        get() = readBoolean(KEY_PET_ENABLED, false)
        set(value) = writeBoolean(KEY_PET_ENABLED, value)

    /** 减少动态效果；跟随系统无障碍设置时可以单独覆盖。 */
    var petReduceMotion: Boolean
        get() = readBoolean(KEY_PET_REDUCE_MOTION, false)
        set(value) = writeBoolean(KEY_PET_REDUCE_MOTION, value)

    /**
     * 实际生效的"减少动态效果"。
     *
     * 用户手动打开，或者系统里开了「移除动画」时为真。系统那档是硬性偏好，
     * 不该被应用里的默认值盖掉，所以这里取或。
     */
    fun petReduceMotionEffective(ctx: Context): Boolean {
        if (petReduceMotion) return true
        val scale =
            runCatching {
                android.provider.Settings.Global.getFloat(
                    ctx.contentResolver,
                    android.provider.Settings.Global.ANIMATOR_DURATION_SCALE,
                    1f,
                )
            }.getOrDefault(1f)
        return scale == 0f
    }

    // ------------------------------------------------- 宠物出现在哪些场景

    /** 输入框上方。这里是主战场，默认开。 */
    var petInComposer: Boolean
        get() = readBoolean(KEY_PET_IN_COMPOSER, true)
        set(value) = writeBoolean(KEY_PET_IN_COMPOSER, value)

    /** 宠物设置页顶部那只趴着的。默认开，关掉后连设置页里的装饰也不出现。 */
    var petInSettings: Boolean
        get() = readBoolean(KEY_PET_IN_SETTINGS, true)
        set(value) = writeBoolean(KEY_PET_IN_SETTINGS, value)

    /** 其它设置页（外观、使用统计等）。默认关，避免到处都有它。 */
    var petInOtherSettings: Boolean
        get() = readBoolean(KEY_PET_IN_OTHER_SETTINGS, false)
        set(value) = writeBoolean(KEY_PET_IN_OTHER_SETTINGS, value)

/** 按场景判断输入框上方要不要显示（总开关 + 场景开关同时成立才显示）。 */
    fun petComposerVisible(): Boolean = petEnabled && petInComposer

    /** 按场景判断某个设置页要不要那只趴着的。 */
    fun petSettingsVisible(pageKey: String): Boolean {
        if (!petEnabled) return false
        return if (pageKey == "pet") petInSettings else petInOtherSettings
    }

    // ---------------------------------------------------------------- 实验性：Web UI

    /**
     * 实验性 Web UI 总开关。默认关闭；开启后由 WebUiHost 从 GitHub 拉取前端资产
     * 并在局域网内提供访问。
     */
    var webUiEnabled: Boolean
        get() = readBoolean(KEY_WEB_UI_ENABLED, false)
        set(value) = writeBoolean(KEY_WEB_UI_ENABLED, value)

    /**
     * Web UI 首次开启时那次说明卡片是否已被用户勾选「不再提示」。
     *
     * 安全边界与数据来源不再常驻设置页（#1106）：它们只在第一次开启时讲一次。
     * 标记落在这里而不是 Activity 字段，才能跨页面重建与进程重启保持「只提示一次」。
     */
    var webUiNoticeDismissed: Boolean
        get() = readBoolean(KEY_WEB_UI_NOTICE_DISMISSED, false)
        set(value) = writeBoolean(KEY_WEB_UI_NOTICE_DISMISSED, value)

    /**
     * 手机控制首次开启时那次说明卡片是否已被用户勾选「不再提示」。
     *
     * 与 Web UI 同理（#1115）：那段「允许 Agent 读取屏幕、点击、输入」的安全说明
     * 不再常驻设置页占掉半屏，只在第一次开启时讲一次。
     */
    var phoneControlNoticeDismissed: Boolean
        get() = readBoolean(KEY_PHONE_CONTROL_NOTICE_DISMISSED, false)
        set(value) = writeBoolean(KEY_PHONE_CONTROL_NOTICE_DISMISSED, value)

    /** 当前生效的主色名称（自动取色时为系统取色）。 */
    fun accentName(): String =
        when {
            autoColor -> "自动取色"
            customAccentHex.isNotEmpty() -> "自定义 $customAccentHex"
            else -> ACCENT_NAMES[accentIndex.coerceIn(ACCENT_NAMES.indices)]
        }

    /** 当前应启用的图标套件：0 = 自动取色，其余 = 色板下标 + 1。 */
    val iconSlot: Int
        get() = if (autoColor) 0 else accentIndex.coerceIn(ACCENT_NAMES.indices) + 1

    /** 当前界面字号名称。 */
    fun fontScaleName(): String = FONT_SCALE_NAMES[fontScaleIndex.coerceIn(FONT_SCALE_NAMES.indices)]

    /** 会话最近一次被看到的时间（抽屉里的「已完成」标记据此判断未读）。 */
    fun sessionSeenAt(sessionId: String): Long =
        synchronized(slashLock) {
            // 读也进锁（OCR #897）：markSessionSeen 在 slashLock 内写入，这里的读走同一把
            // 锁才能与之建立 happens-before，避免读到标记前的旧值（尤其写盘/并发线程）。
            prefs.getLong(KEY_SESSION_SEEN + sessionId, 0L)
        }

    /** 记录会话已被看到（时间取当前时刻，不修剪）。 */
    fun markSessionSeen(sessionId: String) {
        markSessionSeen(sessionId, System.currentTimeMillis(), null, true)
    }

    /**
     * 记录会话已被看到（显式时间戳，不修剪）。
     *
     * 拆成显式重载而不是默认参数（OCR #899）：`at` 由调用方自己决定时不能被
     * 「默认取现在」的签名悄悄接管，Java 调用方也能看到两个明确入口。
     */
    fun markSessionSeen(
        sessionId: String,
        at: Long,
    ) {
        markSessionSeen(sessionId, at, null, true)
    }

    /**
     * 记录会话已被看到并顺带修剪（时间取当前时刻）。
     *
     * [liveSessionIds] 必须是**最新**的内核会话列表；[liveSessionIdsFresh] 为 false
     * 表示这份快照可能过期（只读缓存、启动早期），此时退化为按数量修剪（OCR #900）。
     */
    fun markSessionSeen(
        sessionId: String,
        liveSessionIds: Collection<String>?,
        liveSessionIdsFresh: Boolean,
    ) {
        markSessionSeen(sessionId, System.currentTimeMillis(), liveSessionIds, liveSessionIdsFresh)
    }

    /**
     * 记录会话已被看到。
     *
     * 顺手修剪失效条目：只保留 [liveSessionIds]（当前会话列表）里的标记，
     * 已删除会话的 key 不再永久累积，偏好文件不会无界增长。
     * 不传列表、或列表不新鲜（[liveSessionIdsFresh] 为 false）时退化为按数量修剪
     * （保留最近 [MAX_SEEN_MARKS] 条），不会按过期快照删掉现存会话的标记。
     */
    fun markSessionSeen(
        sessionId: String,
        at: Long,
        liveSessionIds: Collection<String>?,
        liveSessionIdsFresh: Boolean,
    ) {
        synchronized(slashLock) {
            val key = KEY_SESSION_SEEN + sessionId
            val previous = prefs.getLong(key, 0L)
            val editor = prefs.edit()
            editor.putLong(key, at)
            // 修剪不必每次调用都跑（OCR low #829）：prefs.all 会复制整张偏好表再过滤，
            // 而流式输出期间每次控制器状态变化都会重绘抽屉、逐次调用本方法。
            // 只在「新增了一个标记」或距上次修剪超过间隔时做一次就够了：
            // 已存在的 key 不会改变 key 集合，短时间内重复修剪也删不掉任何东西。
            val nowMs = System.currentTimeMillis()
            val due = nowMs - lastSeenPruneAt > SEEN_PRUNE_INTERVAL_MS
            if (previous == 0L || due) {
                lastSeenPruneAt = nowMs
                pruneSessionSeen(editor, liveSessionIds, liveSessionIdsFresh, sessionId)
            }
            editor.apply()
        }
    }

    /** 已读标记的最近一次修剪时间（见 markSessionSeen 的节流说明）。 */
    private var lastSeenPruneAt = 0L

    /**
     * 修剪失效的已读标记；调用方已持有 [slashLock] 与同一个 editor。
     *
     * [liveSessionIds] 的**新鲜度契约**（OCR #900）：按集合修剪只对「刚从内核会话列表
     * 刷出来」的列表成立——非空但过期的快照会删掉「现在存在、但快照里还没有」的会话
     * 标记。调用方用 [markSessionSeen] 的 `liveSessionIdsFresh` 声明新鲜度；传 false
     * 或列表为空时退化为按数量修剪，不按集合删任何 key。
     *
     * [currentSessionId] 永不修剪（OCR R1）：传入的 [liveSessionIds] 可能是过期快照
     * （新会话刚创建、列表还没回填），按集合修剪会把刚写下的当前会话标记删掉；
     * 按数量修剪同理——[seenKeys]/[prefs] 读的是已落盘的旧时间戳，当前 key 一旦
     * 排进最旧一档，remove 会覆盖调用方刚 putLong 的值。两个分支都排除它。
     */
    private fun pruneSessionSeen(
        editor: android.content.SharedPreferences.Editor,
        liveSessionIds: Collection<String>?,
        liveSessionIdsFresh: Boolean,
        currentSessionId: String,
    ) {
        val seenKeys = prefs.all.keys.filter { it.startsWith(KEY_SESSION_SEEN) }
        val currentKey = KEY_SESSION_SEEN + currentSessionId
        // 空列表当「未知」处理（OCR #820）：内核刚重启时 zc.sessions 还没
        // 回填，按空集修剪会把所有现存会话的已读标记一次清光，
        // 未读/已完成徽标全部复活。退化为按数量修剪。
        val liveRemovals = seenMarksToPruneAgainstLive(seenKeys, liveSessionIds, liveSessionIdsFresh, currentKey)
        if (liveRemovals != null) {
            liveRemovals.forEach { editor.remove(it) }
        } else {
            // 按时间戳从旧到新修剪（OCR #901）：当前 key 刚被调用方 putLong，一定是最新
            // 的一条，因此它**不计入**其余条目的保留名额——否则为了留它就要多删一条更旧
            // 的合法标记。目标改成「其余 key 不超过 MAX_SEEN_MARKS - 1」，无论当前 key
            // 此前是否已存在，修剪后的总数都恰好是 MAX_SEEN_MARKS。
            // 判定只保留 seenMarksToEvict 一份实现（OCR 审查建议）：调用前
            // prefs.all 的整表复制与 key 过滤已经无条件发生，修剪又有 5s 节流，
            // 这里再省一次 ~500 条的 associateWith 意义不大，双份判定反而有漂移风险。
            // 未超限时纯函数返回空列表，不会删任何 key。
            val timestamps = seenKeys.associateWith { prefs.getLong(it, 0L) }
            seenMarksToEvict(timestamps, currentKey, MAX_SEEN_MARKS).forEach(editor::remove)
        }
    }

    /** 当前代码字号名称。 */
    fun codeFontSizeName(): String = CODE_FONT_SIZE_NAMES[codeFontSizeIndex.coerceIn(CODE_FONT_SIZE_NAMES.indices)]

    /** slashRecent 与已读标记的读-改-写互斥锁。 */
    private val slashLock = Any()

    companion object {
        private const val PREFS_NAME = "zcode_ui_settings"

        /** 日志标签：设置解码降级等异常统一归到这里。 */
        private const val TAG = "SettingsStore"

        /** 已读标记的数量上限：超出时按时间淘汰最旧的。 */
        private const val MAX_SEEN_MARKS = 500

        /** 已读标记修剪的最小间隔；流式输出期间抽屉重绘很频繁，逐次修剪没有意义。 */
        private const val SEEN_PRUNE_INTERVAL_MS = 5_000L
        private const val KEY_THEME_MODE = "theme_mode"
        private const val KEY_AUTO_COLOR = "auto_color"
        private const val KEY_ACCENT = "accent"
        private const val KEY_ACCENT_HEX = "accent_hex"
        private const val KEY_PALETTE_STYLE = "palette_style"

        /** 归一化后的 6 位色值（不带 #），自定义主色用（OCR #896）。 */
        private val RGB_REGEX = Regex("^[0-9A-F]{6}$")
        private const val KEY_FONT_SCALE = "font_scale"
        private const val KEY_SHOW_LINE_NUMBERS = "code_show_line_numbers"
        private const val KEY_WRAP_LONG_LINES = "code_wrap_long_lines"
        private const val KEY_CODE_FONT_SIZE = "code_font_size"
        const val KEY_BLUR_SHEET_SCRIM = "blur_sheet_scrim"
        const val KEY_BLUR_TOP_BAR = "blur_top_bar"
        const val KEY_BLUR_BOTTOM_BAR = "blur_bottom_bar"
        const val KEY_GLASS_TOP_BAR = "glass_top_bar"
        const val KEY_GLASS_BOTTOM_BAR = "glass_bottom_bar"
        const val KEY_BLUR_STRENGTH = "blur_strength"
        private const val KEY_CODE_THEME_LIGHT = "code_theme_light"
        private const val KEY_CODE_THEME_DARK = "code_theme_dark"
        private const val KEY_CHAT_AUTO_SCROLL = "chat_auto_scroll"
        private const val KEY_INPUT_MD_PREVIEW = "input_md_preview"
        private const val KEY_DEFAULT_SEND_MODE = "default_send_mode"
        private const val KEY_SLASH_RECENT = "slash_recent"
        private const val KEY_WORKSPACE_ROOT = "workspace_root"
        private const val KEY_SESSION_SEEN = "session_seen_"
        private const val KEY_PET_SKIN = "pet_skin"
        private const val KEY_PET_ENABLED = "pet_enabled"
        private const val KEY_PET_REDUCE_MOTION = "pet_reduce_motion"
        private const val KEY_PET_IN_COMPOSER = "pet_in_composer"
        private const val KEY_PET_IN_SETTINGS = "pet_in_settings"
        private const val KEY_PET_IN_OTHER_SETTINGS = "pet_in_other_settings"
        private const val KEY_WEB_UI_ENABLED = "web_ui_enabled"
        private const val KEY_WEB_UI_NOTICE_DISMISSED = "web_ui_notice_dismissed"
        private const val KEY_PHONE_CONTROL_NOTICE_DISMISSED = "phone_control_notice_dismissed"

        const val MODE_SYSTEM = 0
        const val MODE_LIGHT = 1
        const val MODE_DARK = 2

        // OCR low #624：THEME_MODES 全项目零引用（外观页自行拼装键值），已删除。
        // 自定义主色：设置键 -> 标题，下标与 ACCENT_THEMES 对应。

        // 主色色板；顺序与图标套件一一对应。
        val ACCENT_NAMES: List<String> = listOf("黑", "蓝", "紫", "绿", "琥珀", "玫红", "青", "橙")

        val ACCENT_COLORS: List<Int> =
            listOf(
                0xFF1B1B1B.toInt(),
                0xFF1D5FD0.toInt(),
                0xFF6A4CA8.toInt(),
                0xFF2E6B45.toInt(),
                0xFF8A6100.toInt(),
                0xFFB3325C.toInt(),
                0xFF0F7B8A.toInt(),
                0xFFB4551C.toInt(),
            )

        val ACCENT_THEMES: List<Int> =
            listOf(
                R.style.Theme_Coda,
                R.style.Theme_Coda_Blue,
                R.style.Theme_Coda_Violet,
                R.style.Theme_Coda_Green,
                R.style.Theme_Coda_Amber,
                R.style.Theme_Coda_Rose,
                R.style.Theme_Coda_Teal,
                R.style.Theme_Coda_Orange,
            )

        /**
         * 自定义颜色落到最接近的色板档位。
         * 低版本系统无法由任意种子色生成整套 MD3 色板，因此用最近色近似，
         * 保证主题与图标在任何系统上都能跟着变。
         */
        fun nearestAccentIndex(color: Int): Int {
            var best = 0
            var bestDistance = Long.MAX_VALUE
            ACCENT_COLORS.forEachIndexed { index, candidate ->
                val distance = colorDistance(color, candidate)
                if (distance < bestDistance) {
                    bestDistance = distance
                    best = index
                }
            }
            return best
        }

        /**
         * 归一化自定义色值（OCR #896）：去空白、转大写、去掉 `#`，8 位 #AARRGGBB 丢掉
         * alpha 取后 6 位；不合法的值归一成空串（表示未自定义）。
         *
         * 以前直接拿原值与正则比：粘贴 ` #aabbcc ` 或 8 位色值都会被静默存成 ""，
         * 用户自定义的颜色看起来「没生效」。这里先归一化再校验，合法形式不再丢失。
         *
         * 放在伴生对象里是为了能在 JVM 单测里直接覆盖：实例读写都要 SharedPreferences，
         * 而这里的分支（trim / 大写 / 去 # / 8 位截断 / 拒收）才是 #896 的实质。
         */
        fun normalizeHex(raw: String): String {
            val text = raw.trim().uppercase().removePrefix("#")
            val rgb = if (text.length == 8) text.substring(2) else text
            // 用预编译的 Regex.matches 而不是 String.matches：后者每次调用都重新编译。
            return if (RGB_REGEX.matches(rgb)) "#$rgb" else ""
        }

        /**
         * 把 `customAccentHex` 解析成不透明 ARGB（种子色）；不是合法色值就返回 null。
         *
         * 与 [normalizeHex] 走同一套归一化，所以「存得进去的」就「解得出来」，
         * 两处不会因为规则不同而对不上。种子色一律补满 alpha（`0xFF000000`），
         * 主题色不带透明度。
         */
        fun accentArgb(hex: String): Int? {
            val normalized = normalizeHex(hex)
            if (normalized.isEmpty()) return null
            val rgb = normalized.removePrefix("#").toLongOrNull(16) ?: return null
            return rgb.toInt() or 0xFF000000.toInt()
        }

        /**
         * 按数量修剪已读标记时，算出该删掉哪些 key（OCR #901）。
         *
         * [timestamps] 是 key → 已落盘时间戳，[currentKey] 是调用方刚写入的当前会话，
         * [maxMarks] 是总数上限。[currentKey] 一定是最新的一条，因此它**不占用**其余
         * 条目的保留名额：其余 key 最多留 `maxMarks - 1` 条，修剪后总数恰好 [maxMarks]，
         * 不会为了留刚写的一条而多删一条更旧的合法标记（旧实现跳过当前 key 却仍按
         * 总数算删除名额，于是库里会短暂留下 `maxMarks + 1` 条）。
         *
         * 排序键取 (时间戳, key)：时间戳相同时按 key 排，不依赖 `prefs.all`（HashMap）
         * 的迭代顺序——跨进程的迭代顺序本来就不确定，淘汰结果必须可复现。
         * 返回按淘汰先后（最旧在前）排列的 key 列表，纯函数，便于 JVM 单测直接覆盖。
         */
        fun seenMarksToEvict(
            timestamps: Map<String, Long>,
            currentKey: String,
            maxMarks: Int,
        ): List<String> {
            val keepOthers = (maxMarks - 1).coerceAtLeast(0)
            val others = timestamps.filterKeys { it != currentKey }
            val excess = others.size - keepOthers
            if (excess <= 0) return emptyList()
            return others.entries
                .sortedWith(compareBy({ it.value }, { it.key }))
                .take(excess)
                .map { it.key }
        }

        /** 带权重的 RGB 距离（人眼对绿色更敏感）。 */
        private fun colorDistance(
            a: Int,
            b: Int,
        ): Long {
            val dr = ((a shr 16 and 0xFF) - (b shr 16 and 0xFF)).toLong()
            val dg = ((a shr 8 and 0xFF) - (b shr 8 and 0xFF)).toLong()
            val db = ((a and 0xFF) - (b and 0xFF)).toLong()
            return dr * dr * 3 + dg * dg * 4 + db * db * 2
        }

        val FONT_SCALES: List<Float> = listOf(0.85f, 1.0f, 1.15f, 1.3f)
        val FONT_SCALE_NAMES: List<String> = listOf("小", "默认", "大", "特大")

        val CODE_FONT_SIZES: List<Float> = listOf(11f, 13f, 15f, 17f)
        val CODE_FONT_SIZE_NAMES: List<String> = listOf("小", "默认", "大", "特大")

        val BLUR_STRENGTH_NAMES: List<String> = listOf("轻", "标准", "强")

        /** 默认模糊强度档位（「标准」）。 */
        const val DEFAULT_BLUR_STRENGTH_INDEX = 1

        /** 三档模糊强度对应的 backdrop 模糊半径（dp）：轻 / 标准 / 强。 */
        val BLUR_STRENGTH_DP: List<Float> = listOf(8f, 16f, 24f)

        val CODE_THEMES: List<String> = listOf("默认", "GitHub", "Monokai", "Solarized", "One Dark")

        fun codeThemeName(index: Int): String = CODE_THEMES[index.coerceIn(CODE_THEMES.indices)]

        /**
         * 校验并列列表等长（OCR #895），不等长就抛 [IllegalArgumentException]。
         *
         * 这些列表都靠「同一下标」互相引用，Kotlin 无法在编译期表达这种约束；
         * 抽成函数是为了让单测能直接覆盖判定本身，而不是只验证当前数据恰好对齐。
         */
        fun requireSameSize(vararg namedSizes: Pair<String, Int>) {
            val sizes = namedSizes.map { it.second }.distinct()
            if (sizes.size > 1) {
                val detail = namedSizes.joinToString("/") { "${it.first}=${it.second}" }
                throw IllegalArgumentException("并列列表必须等长：$detail")
            }
        }

        /**
         * 按实时会话集合挑出要删的已读标记 key（OCR #900）。
         *
         * 只看 key 集合与快照，不碰 [SharedPreferences]，所以能在 JVM 单测里钉住
         * 「当前会话永不删」「快照外的会话才删」以及「过期快照不参与按集合修剪」
         * 三条。返回 null 表示应退化为按数量修剪（[liveSessionIdsFresh] 为 false，
         * 或列表为 null/空）。
         */
        fun seenMarksToPruneAgainstLive(
            seenKeys: Collection<String>,
            liveSessionIds: Collection<String>?,
            liveSessionIdsFresh: Boolean,
            currentKey: String,
        ): List<String>? {
            if (!liveSessionIdsFresh) return null
            val live = liveSessionIds?.takeIf { it.isNotEmpty() }?.toHashSet() ?: return null
            return seenKeys.filter { key ->
                key != currentKey && key.removePrefix(KEY_SESSION_SEEN) !in live
            }
        }

        @Volatile
        private var instance: SettingsStore? = null

        fun get(context: Context): SettingsStore =
            instance ?: synchronized(this) {
                instance ?: SettingsStore(context).also { instance = it }
            }
    }
}
