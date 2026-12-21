package com.coda.mobileui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * 设置页「只有可交互内容才该出现」的守卫（#1106）。
 *
 * 这一轮清理删掉的是一批**纯介绍**行：不可点击、不改变任何状态、只占一屏。
 * 判据只有一条——用户能不能对它做点什么。但同一批改动里还有几类**看起来像说明
 * 却必须留**的行：错误态、加载态、空状态、动态数据。两种边界都容易被后续改动
 * 悄悄推翻（顺手补一句说明、把错误行并进正常分支），所以按源码钉住。
 *
 * 为什么按源码断言而不是渲染：`SettingsData` 的页面函数几乎都要真实 `Context`
 * （包管理器、assets、SharedPreferences），JVM 单测里拿不到，渲染出来的是
 * 「皮肤资源不可用」「日志目录不可用」这类降级分支，断言不到真实行清单。
 * 与 `CodaAppProcessNameGuardTest` / `CodaAppNightModeGuardTest` 同一套做法：
 * 定位页面函数体，只看它里面的字面量。
 */
class SettingsRowInventoryTest {
    private fun source(relative: String): String? {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            val candidate = File(dir, relative)
            if (candidate.isFile) return candidate.readText()
            dir = dir.parentFile
        }
        return null
    }

    /** `app/src/main` 目录（与 [source] 同一套向上查找，找不到就报错）。 */
    private val mainDir: File by lazy {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            val candidate = File(dir, "app/src/main/res/values/strings.xml")
            if (candidate.isFile) return@lazy File(dir, "app/src/main")
            dir = dir.parentFile
        }
        error("cannot locate app/src/main from ${File(".").absolutePath}")
    }

    /** `app/src/main/java` 下的全部 Kotlin 源码（#1136 之后 UI 只在这里）。 */
    private fun mainKotlinSources(): List<File> = File(mainDir, "java").walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()

    private val settingsData: String by lazy {
        source("app/src/main/java/com/coda/mobileui/SettingsData.kt")
            ?: error("SettingsData.kt 未找到")
    }

    /**
     * 取某个函数的函数体（花括号配平）。
     *
     * 必须按**整个文件**扫一遍字符串/注释状态再配平：函数体里到处是
     * `"${appVersion(ctx)}"` 这种带花括号的插值字符串，从函数中间开始扫
     * 会把引号状态搞反，配平结果整体错位（第一版就是这么错的）。
     */
    private fun body(
        text: String,
        signature: String,
    ): String {
        val inCode = codeMask(text)
        val start = text.indexOf(signature)
        require(start >= 0) { "找不到函数签名：$signature" }
        // 两种函数体都要支持：块体 `{ … }`（多数页面）与表达式体
        // `= SettingsPage(…)`（关于页、宠物子页）。先看先遇到哪一个。
        var i = start
        while (i < text.length && !(inCode[i] && (text[i] == '{' || text[i] == '='))) i++
        require(i < text.length) { "签名后既没有 { 也没有 =：$signature" }
        if (text[i] == '=') {
            // 表达式体：从紧随其后的第一个 ( 起做括号配平。
            while (i < text.length && !(inCode[i] && text[i] == '(')) i++
            require(i < text.length) { "表达式体没有调用：$signature" }
        }
        val from = i
        val open = text[i]
        val close = if (open == '{') '}' else ')'
        var depth = 0
        while (i < text.length) {
            if (inCode[i]) {
                when (text[i]) {
                    open -> {
                        depth++
                    }

                    close -> {
                        depth--
                        if (depth == 0) return text.substring(from, i + 1)
                    }
                }
            }
            i++
        }
        error("函数体没有闭合：$signature")
    }

    /**
     * 逐字符标出「这个位置属于代码」：字符串字面量与两种注释都标 false。
     *
     * 与 `CodaAppProcessNameGuardTest.code()` 同一套扫描规则，只是保留长度，
     * 便于按原文下标取子串。
     */
    private fun codeMask(text: String): BooleanArray {
        val mask = BooleanArray(text.length) { true }
        var i = 0
        var inString = false
        while (i < text.length) {
            val c = text[i]
            val next = text.getOrNull(i + 1)
            if (inString) {
                mask[i] = false
                if (c == '\\') {
                    if (i + 1 < text.length) mask[i + 1] = false
                    i += 2
                    continue
                }
                if (c == '"') inString = false
                i++
                continue
            }
            if (c == '"') {
                inString = true
                mask[i] = false
                i++
                continue
            }
            if (c == '/' && next == '/') {
                while (i < text.length && text[i] != '\n') {
                    mask[i] = false
                    i++
                }
                continue
            }
            if (c == '/' && next == '*') {
                mask[i] = false
                mask[i + 1] = false
                i += 2
                while (i < text.length && !(text[i] == '*' && text.getOrNull(i + 1) == '/')) {
                    mask[i] = false
                    i++
                }
                if (i < text.length) {
                    mask[i] = false
                    if (i + 1 < text.length) mask[i + 1] = false
                    i += 2
                }
                continue
            }
            i++
        }
        return mask
    }

    /**
     * 去掉注释、保留字符串字面量。
     *
     * 「不该再出现」这类断言必须基于它：说明这次删了什么的那段注释本身就会提到
     * 「存储位置」「数据来源」，直接在带注释的原文上断言，等于要求以后不许解释
     * 自己删了什么。字符串字面量要保留——那才是页面上真正显示出来的字。
     */
    private fun stripComments(text: String): String {
        val keep = BooleanArray(text.length) { true }
        var i = 0
        var inString = false
        while (i < text.length) {
            val c = text[i]
            val next = text.getOrNull(i + 1)
            if (inString) {
                if (c == '\\') {
                    i += 2
                    continue
                }
                if (c == '"') inString = false
                i++
                continue
            }
            if (c == '"') {
                inString = true
                i++
                continue
            }
            if (c == '/' && next == '/') {
                while (i < text.length && text[i] != '\n') {
                    keep[i] = false
                    i++
                }
                continue
            }
            if (c == '/' && next == '*') {
                keep[i] = false
                keep[i + 1] = false
                i += 2
                while (i < text.length && !(text[i] == '*' && text.getOrNull(i + 1) == '/')) {
                    keep[i] = false
                    i++
                }
                if (i < text.length) {
                    keep[i] = false
                    if (i + 1 < text.length) keep[i + 1] = false
                    i += 2
                }
                continue
            }
            i++
        }
        return buildString(text.length) {
            text.forEachIndexed { index, ch -> if (keep[index]) append(ch) }
        }
    }

    /** 函数体里出现的 `SettingRow.Value("标题"` 的标题，按出现顺序。 */
    private fun valueTitles(block: String): List<String> =
        Regex("""SettingRow\.Value\(\s*(?:")?([^",)\n]+)""")
            .findAll(block)
            .map { it.groupValues[1].trim() }
            .toList()

    /** 页面函数体，已去掉注释：断言只针对代码与字符串字面量。 */
    private fun pageBody(signature: String): String = stripComments(body(settingsData, signature))

    /** 首页（一级列表）的函数体，已去掉注释。 */
    private fun homeBlock(): String = pageBody("fun home(")

    // ------------------------------------------------------------------ 关于页

    /**
     * 关于页必须从 7 行压到 4 行，且 4 行全部可交互（验收条件）。
     *
     * 删掉的是构建号、包名、分支说明，以及纯展示的「Coda 许可 · AGPL-3.0」；
     * 许可信息不能丢，所以两条许可都改成可点的行（key 非空）。
     */
    @Test
    fun aboutPageKeepsFourInteractiveRows() {
        val block = pageBody("fun about(")

        val titles = valueTitles(block)
        assertEquals("关于页应只剩 4 个条目，实际 $titles", 4, titles.size)
        assertEquals(listOf("版本", "Coda 许可", "内置内核许可", "项目主页"), titles)
        // 每一行都必须带 key：不带 key 的 Value 是 `, "")` 结尾的纯展示行，
        // 这一页不允许再出现（被删的「分支说明」就是这种）。
        assertFalse("关于页不允许再出现空 key 的纯展示行", block.contains(", \"\")"))
    }

    /** 关于页不该再出现被删掉的那三项，否则等于没删。 */
    @Test
    fun aboutPageDropsBuildPackageAndBranchRows() {
        val block = pageBody("fun about(")
        listOf("构建号", "包名", "分支说明", "appBuild").forEach {
            assertFalse("「$it」是纯技术细节/给贡献者看的，不该在关于页", block.contains(it))
        }
        // appBuild() 已无人调用，留着就是死代码（detekt UnusedPrivateMember 也会报）。
        assertFalse("appBuild() 应随「构建号」行一起删除", settingsData.contains("fun appBuild("))
    }

    // -------------------------------------------------------------- Web UI 页

    /**
     * Web UI 页不再有数据来源与安全边界两行长文（验收条件）。
     *
     * 这两段信息没有丢，而是改成首次开启时的一次性卡片（showWebUiNotice）；
     * 页面上只剩可操作的行与并进副标题的状态。
     */
    @Test
    fun webUiPageDropsLongSafetyParagraphs() {
        val block = pageBody("fun webUi(")
        assertFalse("「数据来源」应改为首次开启时提示", block.contains("数据来源"))
        assertFalse("「安全边界」应改为首次开启时提示", block.contains("安全边界"))
        assertFalse("「状态」与开关重复，应并进开关副标题", valueTitles(block).contains("状态"))
        assertFalse("「已下载版本」应并进「重新下载」副标题", block.contains("已下载版本"))
        // 原来那段「访问需携带本次运行的令牌…」不该再作为常驻行留在页面里。
        assertFalse("安全边界长文不该留在页面里", block.contains("链接等同于访问凭证"))
    }

    /**
     * 「启动失败」是故障时唯一的线索，删掉状态行之后它必须还看得见。
     *
     * 现在状态挂在开关副标题上（`WebUiHost.status()` 拼进去），所以断言落在
     * 「开关副标题里读了 status()」这一条上，而不是断言页面上还有一行叫「状态」。
     */
    @Test
    fun webUiToggleCarriesStatusIncludingFailures() {
        val block = pageBody("fun webUi(")
        val toggle =
            Regex("""SettingRow\.Toggle\([^)]*\)""", RegexOption.DOT_MATCHES_ALL)
                .find(block)
                ?.value
                ?: error("Web UI 页没有总开关")
        assertTrue("总开关副标题必须带上 WebUiHost.status()，否则「启动失败」就没有出路", toggle.contains("WebUiHost.status()"))
        // 状态文本本身要覆盖故障态：实现侧仍是这四种。
        val host = source("app/src/main/java/com/coda/mobileui/core/WebUiHost.kt") ?: error("WebUiHost.kt 未找到")
        listOf("未启动", "运行中 · 端口", "启动失败", "已停止").forEach {
            assertTrue("WebUiHost 少了状态「$it」", host.contains(it))
        }
    }

    // ----------------------------------------------------------------- 宠物页

    /** 宠物页删掉「它现在会做什么」四行（验收条件）。 */
    @Test
    fun petPageDropsWhatItDoesSection() {
        val block = pageBody("fun pet(")
        assertFalse("「它现在会做什么」整组说明应删除", block.contains("它现在会做什么"))
        listOf("运行中", "等你确认", "做完了", "出错").forEach {
            assertFalse("「$it」是介绍宠物会显示什么，不是可操作项", valueTitles(block).contains(it))
        }
    }

    /** 但宠物页的分类入口与总开关一个都不能少：那是这一页的全部用途。 */
    @Test
    fun petPageKeepsItsRealEntries() {
        val block = pageBody("fun pet(")
        listOf("pet_enabled", "pet_appearance", "pet_places", "pet_behavior").forEach {
            assertTrue("宠物页缺少「$it」，这一页就没有用途了", block.contains(it))
        }
    }

    // ------------------------------------------------------- 其它页删掉的说明行

    /** 系统提示词 / 浏览器控制 / 数据备份 / 系统 / 手机控制页的纯介绍行都删干净。 */
    @Test
    fun introRowsAreGoneFromOtherPages() {
        val prompt = pageBody("fun systemPrompt(")
        listOf("目录", "生效方式", "absolutePath").forEach {
            assertFalse("系统提示词页不该再有「$it」", prompt.contains(it))
        }

        val browser = pageBody("fun browser(")
        listOf("当前状态", "引擎标识", "coda-webview").forEach {
            assertFalse("浏览器控制页不该再有「$it」", browser.contains(it))
        }

        val backup = pageBody("fun backup(")
        listOf("可备份内容", "不包含", "DataBackup.describe").forEach {
            assertFalse("数据备份页不该再有「$it」", backup.contains(it))
        }

        val system = pageBody("fun system(")
        listOf("数据存储路径", "files/zcode-data").forEach {
            assertFalse("系统页不该再有「$it」", system.contains(it))
        }
        // 核心状态是只读状态，但「已停止 / 启动中…」是故障线索：并进重启行的副标题。
        assertFalse("系统页不该再有独立的「核心状态」行", valueTitles(system).contains("核心状态"))
        assertTrue("核心状态必须并进「重启核心」副标题，不能直接丢", system.contains("\$coreState"))

        val phone = pageBody("fun phoneControl(")
        assertFalse("手机控制页不该再有独立的「服务状态」行", valueTitles(phone).contains("服务状态"))
        assertTrue("服务状态必须并进开关副标题", phone.contains("PhoneControl.statusText(ctx)"))
    }

    /**
     * 子智能体 / 技能 / 命令三页的「目录 → ~/<relDir>」全删。
     *
     * 三页共用同一个构建函数，所以一处断言即可覆盖三页。
     */
    @Test
    fun agentAssetPagesDropStorageLocation() {
        val block = pageBody("fun agentAssetsPage(")
        assertFalse("三页共用的构建函数里不该再有「存储位置」分组", block.contains("存储位置"))
        assertFalse("不该再展示 ~/<relDir> 形式的目录", block.contains("relDir"))
        assertTrue("新建入口必须保留", block.contains("assets_new:"))
        // 空状态与读取失败是必须保留的类别，删掉就没有出路了。
        assertTrue("空状态行必须保留", block.contains("暂无"))
        assertTrue("读取失败行必须保留", block.contains("读取失败"))
        assertTrue("重新读取行必须保留", block.contains("重新读取"))
    }

    /** 「聊天记录 N 条」里「N 条」是动态数据要留，「保存在本机」是废话。 */
    @Test
    fun codaBotMemoryKeepsCountButDropsWhereItIsStored() {
        val block = pageBody("fun codaBotMemory(")
        assertTrue("条数是动态数据，必须保留", block.contains("\$count 条"))
        assertFalse("「保存在本机」是纯废话", block.contains("保存在本机"))
    }

    /**
     * Coda Bot 系统提示词页的「生效范围」是说明文字。
     *
     * 删掉它之后这一页只剩一行，于是按 issue 的「顺手检查」并进了「人设」页；
     * 提示词编辑入口必须仍然存在，否则用户就没有地方改提示词了。
     */
    @Test
    fun codaBotPromptDropsScopeExplanationAndMergesIntoPersonaPage() {
        val block = pageBody("fun codaBotPersona(")
        assertFalse("「生效范围」是说明文字", block.contains("生效范围"))
        assertTrue("提示词内容必须仍可点开编辑", block.contains("coda_bot_prompt_edit"))
        assertTrue("人设编辑入口必须仍在同一页", block.contains("coda_bot_persona_edit"))
        // 只剩一行的独立页面不该再存在：合并后没有 codaBotPrompt 页面函数。
        assertFalse(
            "「系统提示词」不应再是独立页面（只剩一行内容）",
            settingsData.contains("fun codaBotPrompt("),
        )
        // 首页也不该再有两个入口。
        assertFalse("首页不该再有独立的「系统提示词」Coda Bot 入口", homeBlock().contains("\"coda_bot_prompt\""))
    }

    /** 日志页删掉绝对路径、文件名与保留策略，但动态统计与故障态要留。 */
    @Test
    fun logsPageKeepsStatsAndFailureButDropsPaths() {
        val block = pageBody("fun logsPage(")
        listOf("日志目录\"", "当前文件", "保留策略", "absolutePath").forEach {
            assertFalse("日志页不该再有「$it」", block.contains(it))
        }
        assertTrue("「大小与行数」是动态数据，必须保留", block.contains("大小与行数"))
        assertTrue("目录不可用是故障态，必须保留出路", block.contains("日志目录不可用"))
        assertTrue("查看与导出入口必须保留", block.contains("logs_view"))
        assertTrue("清空日志入口必须保留", block.contains("logs_clear"))
    }

    // ------------------------------------------------- 必须保留的类别（一行不少）

    // ------------------------------------------------- 提示文本最小化（#1115）

    /**
     * 提示类字符串里，「解释已可见信息」的那几个必须真的从资源里消失。
     *
     * 判定标准（#1115）：这句话删掉之后，用户会不会做错事或不知道该做什么。
     * 不会 → 删。这几个的共同点是：控件本身已经把同一件事说完了。
     */
    @Test
    fun restatingHintStringsAreGoneFromBothLocales() {
        listOf("values/strings.xml", "values-en/strings.xml").forEach { locale ->
            val xml = source("app/src/main/res/$locale") ?: error("$locale 未找到")
            listOf(
                // 只有一项的运行位置选择器，选项本身就是说明
                "run_target_local_note",
                // 分组标题「默认」已经表达「推荐的」
                "model_panel_default_desc",
            ).forEach { key ->
                assertFalse(
                    "$locale 里不该再有 $key（#1115 判定：控件已表达同一件事）",
                    xml.contains("name=\"$key\""),
                )
            }
        }
    }

    /**
     * 删了字符串就得删调用点：代码里不能再引用这些 key。
     *
     * #1136 迁移后 UI 全部是 Compose，旧的 `view_strength_card.xml` / `view_model_list.xml`
     * 已随 `res/layout` 一并删除；引用点只可能出现在 `app/src/main/java` 的 Kotlin 源码里。
     * 这里扫整份主源码（`R.string.<key>` 与 `getString(R.string.<key>)` 两种写法都覆盖），
     * 并顺带确认 `res/layout` 确实为空——否则「没有调用点」可能只是布局被搬走了。
     */
    @Test
    fun deletedHintStringsHaveNoCallSites() {
        val layoutDir = File(mainDir, "res/layout")
        val layouts = layoutDir.listFiles { file -> file.extension == "xml" } ?: emptyArray()
        assertTrue("res/layout 下不应再有布局 XML，实际：${layouts.map { it.name }}", layouts.isEmpty())

        val sources = mainKotlinSources()
        assertTrue("主源码不应为空（路径定位失败？）", sources.isNotEmpty())
        listOf("model_panel_default_desc", "run_target_local_note").forEach { key ->
            val callers =
                sources.filter { file ->
                    val text = file.readText()
                    text.contains("R.string.$key") || text.contains("@string/$key")
                }
            assertTrue(
                "不该再有已删除的 $key 的调用点，实际：${callers.map { it.name }}",
                callers.isEmpty(),
            )
        }
        // 字符串资源本身也必须已删（两个语言各一份），否则「删了字符串」只是假象。
        listOf("values/strings.xml", "values-en/strings.xml").forEach { locale ->
            val xml = source("app/src/main/res/$locale") ?: error("$locale 未找到")
            listOf("model_panel_default_desc", "run_target_local_note").forEach { key ->
                assertFalse("$locale 里不该再有 $key", xml.contains("name=\"$key\""))
            }
        }
    }

    /**
     * Max 档的「更快消耗使用额度」提示**必须保留**（审查意见 #1127）。
     *
     * 这块的语义要对齐 Codex：进入 Max 档整行隐去、只显示这句提示，
     * 2.5 秒后回到常规布局。它不是在复述标题，而是告知「这一档会更快消耗额度」。
     *
     * #1136 迁移后提示不再是 `view_strength_card.xml` 里的 `@+id/strength_hint` 视图：
     * 文案在 `ui/MainScreen.kt` 的强度页里按 `state.strengthHint` 换成提示文本，
     * 状态在 `ui/MainUi.kt`，开关与 2.5 秒回落仍在 `MainActivity.onStrengthChanged`。
     */
    @Test
    fun maxTierHintIsKept() {
        listOf("values/strings.xml" to "更快消耗使用额度", "values-en/strings.xml" to "Consumes your usage quota faster")
            .forEach { (locale, text) ->
                val xml = source("app/src/main/res/$locale") ?: error("$locale 未找到")
                assertTrue("$locale 应保留 strength_hint", xml.contains("name=\"strength_hint\""))
                assertTrue("$locale 的 strength_hint 文案不能改：$text", xml.contains(">$text<"))
            }
        // 展示点：强度页在 state.strengthHint 为真时只显示提示文案（整行隐去档位/模型名）。
        val screen = source("app/src/main/java/com/coda/mobileui/ui/MainScreen.kt") ?: error("MainScreen.kt 未找到")
        val hintAt = screen.indexOf("state.strengthHint")
        assertTrue("强度页必须按 state.strengthHint 切换显示", hintAt >= 0)
        assertTrue("提示文本必须引用 R.string.strength_hint", screen.contains("stringResource(R.string.strength_hint)"))
        // 状态位在 MainUi：默认关，Max 档时由 MainActivity 打开、2.5 秒后关。
        val ui = source("app/src/main/java/com/coda/mobileui/ui/MainUi.kt") ?: error("MainUi.kt 未找到")
        assertTrue("MainUi 应有 strengthHint 状态", ui.contains("var strengthHint by mutableStateOf(false)"))
        val main = source("app/src/main/java/com/coda/mobileui/MainActivity.kt") ?: error("MainActivity 未找到")
        assertTrue("进入 Max 档应置 ui.strengthHint = isMax", main.contains("ui.strengthHint = isMax"))
        assertTrue("离开 Max 档 / 超时后应清掉提示", main.contains("ui.strengthHint = false"))
        assertTrue("Max 档判定取 StrengthSliderView.LEVELS 的末档", main.contains("StrengthSliderView.LEVELS.size - 1"))
        assertTrue("提示应在 2.5 秒后自动回落", main.contains("2_500L"))
        // 旧 View 的 id 引用不该再回到代码里（视图已随布局删除）。
        assertFalse("MainActivity 不应再引用已删除的 R.id.strength_hint", main.contains("R.id.strength_hint"))
    }

    /**
     * 手机控制的安全说明从常驻副标题改成首次开启时的一次性卡片。
     *
     * 删掉之后不能变成「什么都没说」：开关关着时开关本身就是提示，
     * 而首次开启前必须把安全边界讲清楚——所以卡片要真的存在，
     * 并且「不再提示」要落到 SettingsStore 上。
     */
    @Test
    fun phoneControlSafetyTextMovedToFirstEnableNotice() {
        val block = pageBody("fun phoneControl(")
        // 状态必须留：故障时这是唯一线索。
        assertTrue("开关副标题必须仍带运行时状态", block.contains("PhoneControl.statusText(ctx)"))
        // 审查意见（#1127）：「调用方式」那行与「安全边界」同样没必要，已删。
        assertFalse("「调用方式」不该留在手机控制页", block.contains("调用方式"))
        assertFalse("「安全说明」不该留在手机控制页", block.contains("安全说明"))

        val activity =
            source("app/src/main/java/com/coda/mobileui/SettingsDetailActivity.kt")
                ?: error("SettingsDetailActivity 未找到")
        assertTrue("首次开启应弹一次性卡片", activity.contains("fun showPhoneControlNotice()"))
        // 审查意见（#1127）：卡片里那句「服务仅在本机回环上运行…」没必要，已删。
        assertFalse(
            "安全边界那句不该留在卡片里",
            activity.contains("服务仅在本机回环上运行"),
        )
        assertTrue(
            "勾选「不再提示」后应落库，否则每次都弹",
            activity.contains("store.phoneControlNoticeDismissed = true"),
        )
        val store = source("app/src/main/java/com/coda/mobileui/SettingsStore.kt") ?: error("SettingsStore 未找到")
        assertTrue("标记要持久化，才能跨重建与重启只提示一次", store.contains("var phoneControlNoticeDismissed"))
    }

    /**
     * 删文案的地方必须有控件表达（#1115 第 2 条），不能变成「没有反馈」。
     *
     * 浏览器控制页删掉了「当前状态」行，但「开关开着、引擎却从没起来」是个
     * 真实故障态：那时每条命令都回 backend_unavailable，用户否则完全看不出问题。
     */
    @Test
    fun browserPageStillExposesEngineNotReady() {
        val block = pageBody("fun browser(")
        // 措辞不能暗示故障：引擎本来就按需懒启动，功能正常时也可能不在。
        assertTrue("引擎当前不在时必须仍能看见状态", block.contains("按需启动"))
        assertTrue("就绪时也要能区分", block.contains("运行中"))
        assertFalse("coda-webview 是纯实现细节，不该回到界面", block.contains("coda-webview"))

        val control = source("app/src/main/java/com/coda/mobileui/core/BrowserControl.kt") ?: error("BrowserControl 未找到")
        assertTrue("需要一个只暴露状态的访问器", control.contains("fun hasEngineInstance()"))
    }

    /**
     * 副标题只是在复述标题的行，副标题要删掉（#1115 第 4 条）。
     *
     * 这几个是「删掉副标题，用户不会做错事也不会不知道做什么」的典型：
     * 标题已经说完，副标题只是把它说长一遍。
     */
    @Test
    fun subtitlesThatOnlyRestateTheirTitleAreGone() {
        listOf(
            "fun browser(" to "清除浏览器数据", // 副标题原本就是「清除」
            "fun logsPage(" to "查看与导出", // 副标题复述「查看」「导出」
            "fun github(" to "仓库", // 副标题描述点进去必然看到的列表
        ).forEach { (signature, title) ->
            val block = pageBody(signature)
            val row =
                Regex("""SettingRow\.Value\(\s*"${Regex.escape(title)}"\s*,\s*"([^"]*)"""")
                    .find(block)
                    ?: error("$signature 里找不到「$title」这一行")
            assertEquals("「$title」的副标题只是在复述标题，应留空", "", row.groupValues[1])
        }
    }

    /**
     * 错误态 / 加载态 / 空状态 / 动态数据必须留着（验收条件）。
     *
     * 这里直接扫整份 `SettingsData`：只要这些文案还在，就说明清理没有误伤
     * 那几类「看起来像说明、其实是唯一出路」的行。
     */
    @Test
    fun mustKeepRowTextsSurviveTheCleanup() {
        listOf(
            // 错误态与恢复入口
            "读取失败",
            "重新读取",
            "日志目录不可用",
            // 加载态
            "读取中…",
            "正在读取…",
            // 空状态
            "暂无",
            "未配置",
            // 动态数据（使用统计 / 日志 / 备份 / 宠物）
            "总 Token",
            "最长连续",
            "大小与行数",
            "\$count 条",
        ).forEach { text ->
            assertTrue("「$text」属于必须保留的类别，不该被清理掉", settingsData.contains(text))
        }
    }
}
