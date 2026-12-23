package com.coda.mobileui

import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * 同一张卡片内的多步流程必须走 [CodaSheet.navigate]，不许 dismiss 后再 new 一张（#1097）。
 *
 * 问题现象：半屏卡片里「选形象 → 写人设 → 选模型」「发现新版本 → 下载并安装」这类
 * 多步流程，原来是在按钮回调里 `sheet.dismiss()` 之后紧接着 `CodaSheet(this)...show()`。
 * 两段动画（旧卡下沉、新卡升起）之间有一段空白，用户看到的是「整张卡闪了一下」，
 * 而不是「卡片没动、内容换了」。
 *
 * `CodaSheet.navigate` 就是为这件事写的：卡片外壳不动，内容区淡出、换内容、再淡入。
 * 但它是可选调用，新写代码很容易又退回 dismiss+new。这个用例按源码锁住已经改过的
 * 几条流程：
 *
 *  - 引导三步（选形象 / 写人设 / 选模型）在同一张卡里换页；
 *  - 更新提示的「下载并安装」与「立即安装」结果页在同一张卡里换页；
 *  - 工作流卡 → 子智能体输出页在同一张卡里换页；
 *  - 全仓不再出现「`dismiss()` 之后同一回调里又 new CodaSheet」的写法。
 *
 * 与 `CodaAppProcessNameGuardTest` 同样的做法：读源码、去注释、按花括号取函数体，
 * 所以不依赖 Android 运行时（本项目没有 Robolectric）。
 */
class CodaSheetNavigateGuardTest {
    private fun source(relative: String): String? {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            val candidate = File(dir, relative)
            if (candidate.isFile) return candidate.readText()
            dir = dir.parentFile
        }
        return null
    }

    /** 去掉注释，避免说明文字里的示例代码参与匹配（字符串字面量要保留）。 */
    private fun code(text: String): String {
        val out = StringBuilder(text.length)
        var i = 0
        var inString = false
        while (i < text.length) {
            val c = text[i]
            val next = text.getOrNull(i + 1)
            val escaped = inString && c == '\\'
            val quote = c == '"'
            val lineComment = !inString && c == '/' && next == '/'
            val blockComment = !inString && c == '/' && next == '*'
            when {
                escaped -> {
                    out.append(c)
                    if (i + 1 < text.length) out.append(text[i + 1])
                    i += 2
                    continue
                }

                quote -> {
                    inString = !inString
                    out.append(c)
                }

                lineComment -> {
                    while (i < text.length && text[i] != '\n') i++
                    continue
                }

                blockComment -> {
                    val end = text.indexOf("*/", i + 2)
                    i = if (end < 0) text.length else end + 2
                    continue
                }

                else -> {
                    out.append(c)
                }
            }
            i++
        }
        return out.toString()
    }

    /** 取 `signature` 之后的函数体（含花括号），找不到返回 null。 */
    private fun functionBody(
        code: String,
        signature: String,
    ): String? {
        val start = code.indexOf(signature)
        if (start < 0) return null
        val open = code.indexOf('{', start)
        if (open < 0) return null
        val close = matchingBrace(code, open)
        if (close < 0) return null
        return code.substring(open, close + 1)
    }

    private fun matchingBrace(
        code: String,
        open: Int,
    ): Int {
        if (open !in code.indices || code[open] != '{') return -1
        var depth = 0
        for (i in open until code.length) {
            when (code[i]) {
                '{' -> {
                    depth++
                }

                '}' -> {
                    depth--
                    if (depth == 0) return i
                }
            }
        }
        return -1
    }

    private fun mainActivity(): String? = source("app/src/main/java/com/coda/mobileui/MainActivity.kt")?.let(::code)

    @Test
    fun `引导三步在同一张卡片里换页`() {
        val text = mainActivity()
        assumeTrue("找不到 MainActivity.kt 源码，跳过源码级守卫", text != null)
        val code = text!!

        // 第一步必须直接开卡片并绑定第一页，不再经过「先问形象、再 dismiss 换卡」的老写法。
        val onboarding = functionBody(code, "private fun ensureBotOnboarding(")
        assertTrue("#1097：MainActivity 里找不到 ensureBotOnboarding()", onboarding != null)
        assertTrue(
            "#1097：ensureBotOnboarding 应当把同一张卡片交给 bindBotSkinPage()",
            onboarding!!.contains("bindBotSkinPage("),
        )

        // 三步之间必须是 navigate：选形象 → 写人设、写人设 → 选模型、返回形象页。
        val skinPage = functionBody(code, "private fun CodaSheet.bindBotSkinPage(")
        assertTrue("#1097：找不到 bindBotSkinPage()", skinPage != null)
        assertTrue(
            "#1097：选形象之后应当 sheet.navigate { bindBotPersonaPage(...) }，不能关卡片",
            skinPage!!.contains("navigate {") && skinPage.contains("bindBotPersonaPage("),
        )

        val personaPage = functionBody(code, "private fun CodaSheet.bindBotPersonaPage(")
        assertTrue("#1097：找不到 bindBotPersonaPage()", personaPage != null)
        assertTrue(
            "#1097：写人设之后应当换页到选模型，不能 dismiss 后再 new 一张卡",
            personaPage!!.contains("openBotModelsPage("),
        )
        assertTrue(
            "#1097：人设页的「返回」应当 navigate 回形象页，而不是重新开卡片",
            personaPage.contains("navigate { bindBotSkinPage("),
        )

        val modelsPage = functionBody(code, "private fun CodaSheet.openBotModelsPage(")
        assertTrue("#1097：找不到 openBotModelsPage()", modelsPage != null)
        assertTrue(
            "#1097：进入选模型页应当走 navigate",
            modelsPage!!.contains("navigate { bindBotModelsPage("),
        )
    }

    @Test
    fun `更新提示与下载进度在同一张卡片里换页`() {
        val main = mainActivity()
        assumeTrue("找不到 MainActivity.kt 源码，跳过源码级守卫", main != null)
        val mainCode = main!!

        // 首页的更新提示：安装结果页换页，不再 refreshContent 原地重建。
        val install = functionBody(mainCode, "private fun showUpdatePrompt(")
        assertTrue("#1097：MainActivity 里找不到 showUpdatePrompt()", install != null)
        assertTrue(
            "#1097：安装结果应当用 s.navigate { ... } 换页，而不是 refreshContent 原地重建",
            install!!.contains("navigate {"),
        )

        // 下载进度：先建面板再换页，进度行原地更新（不能整页 refresh）。
        val startUpdate = functionBody(mainCode, "private fun startUpdate(")
        assertTrue("#1097：MainActivity 里找不到 startUpdate()", startUpdate != null)
        assertTrue(
            "#1097：下载进度页应当用 navigate 换过去，卡片不关闭",
            startUpdate!!.contains("navigate {"),
        )
        assertTrue(
            "#1097：下载进度行要原地改 text（panel.append / lastLine），" +
                "不能每来一次回调就 refreshContent 整块重建，否则进度条会跟着跳",
            startUpdate.contains("lastLine()"),
        )

        // 设置页的更新流程同理：检查结果换页、下载进度换页。
        val settings = source("app/src/main/java/com/coda/mobileui/SettingsDetailActivity.kt")?.let(::code)
        assumeTrue("找不到 SettingsDetailActivity.kt 源码，跳过源码级守卫", settings != null)
        val settingsCode = settings!!
        val bindUpdate = functionBody(settingsCode, "private fun CodaSheet.bindUpdatePage(")
        assertTrue("#1097：找不到 bindUpdatePage()", bindUpdate != null)
        assertTrue(
            "#1097：设置页的「立即安装」结果页应当 navigate 换页",
            bindUpdate!!.contains("navigate {"),
        )
        val startDownload = functionBody(settingsCode, "private fun startUpdateDownload(")
        assertTrue("#1097：找不到 startUpdateDownload()", startDownload != null)
        assertTrue(
            "#1097：设置页的下载进度页应当 navigate 换页",
            startDownload!!.contains("navigate {"),
        )
    }

    @Test
    fun `工作流卡片打开子智能体输出不叠新卡`() {
        val main = mainActivity()
        assumeTrue("找不到 MainActivity.kt 源码，跳过源码级守卫", main != null)
        val code = main!!

        val actorRow = functionBody(code, "private fun buildActorRow(")
        assertTrue("#1097：MainActivity 里找不到 buildActorRow()", actorRow != null)
        assertTrue(
            "#1097：子智能体行的点击要把当前卡片传给输出页（into），否则又叠一张新卡",
            actorRow!!.contains("showWorkflowActorOutput(actor, runId, sessionId, into, back)"),
        )

        val output = functionBody(code, "private fun showWorkflowActorOutput(")
        assertTrue("#1097：找不到 showWorkflowActorOutput()", output != null)
        assertTrue(
            "#1097：从工作流卡进来时，输出页应当在同一张卡里 navigate",
            output!!.contains("into.navigate(outputPage)"),
        )
        assertTrue(
            "#1097：输出页要给出「返回工作流」的退路，否则换页之后回不去",
            output.contains("返回工作流"),
        )
    }

    @Test
    fun `原地进度只改一行字不重建内容`() {
        val settings = source("app/src/main/java/com/coda/mobileui/SettingsDetailActivity.kt")?.let(::code)
        assumeTrue("找不到 SettingsDetailActivity.kt 源码，跳过源码级守卫", settings != null)
        val code = settings!!

        // 进度类回调（每 500ms 一次、下载几百次）只能改那一行的 text：
        // refreshContent 会清空内容列重排，卡片高度跟着抖（#1097 要求 2）。
        val importBody = functionBody(code, "private fun runChatImport(")
        assertTrue("#1097：找不到 runChatImport()", importBody != null)
        assertTrue(
            "#1097：导入进度应当原地改 progressText.text，不能每次回调都 refreshContent",
            importBody!!.contains("progressText.text ="),
        )

        val webUiBody = functionBody(code, "private fun downloadWebUiAssets(")
        assertTrue("#1097：找不到 downloadWebUiAssets()", webUiBody != null)
        assertTrue(
            "#1097：Web UI 资产下载的进度也应当原地改字",
            webUiBody!!.contains("progressText.text ="),
        )

        val main = mainActivity()
        assumeTrue("找不到 MainActivity.kt 源码，跳过源码级守卫", main != null)
        val updateBody = functionBody(main!!, "private fun startUpdate(")
        assertTrue("#1097：找不到 MainActivity.startUpdate()", updateBody != null)
        // 进度行通过 progressLine 定位、直接改它的 text；只有首次（行还不存在时）
        // 才 append 一行并把 progressLine 指过去（#1113 之后首次走 DownloadProgress.ProgressLine）。
        assertTrue(
            "#1097：下载进度行要原地改 text（line.text =），不要整页重建",
            updateBody!!.contains("line.text = text") && updateBody.contains("progressLine = p.lastLine()"),
        )
    }

    @Test
    fun `子页接管关闭手势而不是关掉整条流程`() {
        val code =
            source("app/src/main/java/com/coda/mobileui/CodaSheet.kt")
                ?.let(::code)
        assumeTrue("找不到 CodaSheet.kt 源码，跳过源码级守卫", code != null)

        // dismiss() 必须先问当前页：给了 onCloseRequestBlock 就走它，而不是直接关卡片。
        // force = true 是程序性关闭的绕行出口（OCR medium），不能挡住真正的收尾。
        val dismiss = functionBody(code!!, "fun dismiss(force: Boolean = false)")
        assertTrue("#1097：CodaSheet 里找不到带 force 参数的 dismiss()", dismiss != null)
        assertTrue(
            "#1097：dismiss() 应当先让当前页接管关闭手势（onCloseRequestBlock）",
            dismiss!!.contains("onCloseRequestBlock") &&
                dismiss.indexOf("onCloseRequestBlock") < dismiss.indexOf("isShowing = false"),
        )
        assertTrue(
            "#1097：dismiss() 要保留 force 绕行出口，否则程序性关闭会被子页拦截成死循环",
            dismiss.contains("force") && dismiss.contains("if (!force)"),
        )

        // 每页重建时复位，否则子页的接管会带到下一页。
        val apply = functionBody(code, "private fun applyNextPage(")
        assertTrue("#1097：找不到 applyNextPage()", apply != null)
        assertTrue(
            "#1097：换页时必须复位 onCloseRequestBlock，不能带到下一页",
            apply!!.contains("onCloseRequestBlock = null"),
        )

        // OAuthSheet 的「登录站点」页确实接上了：点遮罩/返回退回授权流程。
        val oauth =
            source("app/src/main/java/com/coda/mobileui/OAuthSheet.kt")
                ?.let(::code)
        assumeTrue("找不到 OAuthSheet.kt 源码，跳过源码级守卫", oauth != null)
        assertTrue(
            "#1097：「登录站点」选择页要接管关闭手势，退回授权流程而不是关掉整条登录",
            oauth!!.contains("onCloseRequest { hostSheet.navigate { bindStepPage() } }"),
        )
    }

    @Test
    fun `原先的关卡片再开一张写法已经不存在`() {
        val main = mainActivity()
        assumeTrue("找不到 MainActivity.kt 源码，跳过源码级守卫", main != null)
        val code = main!!

        // 引导流程里原来这三处是 dismiss() + 立刻 new 一张卡，是「闪断」的直接来源。
        // 现在必须只剩 navigate。逐条锁住，避免以后又退回老写法。
        listOf(
            "sheet.dismiss()\n                askPersonaThenStart(",
            "s.dismiss()\n                ensureBotModelsThenStart(",
            "s.dismiss()\n                ensureBotOnboarding(",
        ).forEach { oldShape ->
            assertTrue(
                "#1097：引导流程里不应再出现「关卡片再开一张」的写法：$oldShape",
                !code.contains(oldShape),
            )
        }

        // 老的「先问形象」入口整个函数都应该没了：它的唯一作用就是 dismiss 后另开一张卡。
        assertTrue(
            "#1097：askPersonaThenStart / ensureBotModelsThenStart 应当已被同卡片换页取代",
            !code.contains("private fun askPersonaThenStart(") &&
                !code.contains("private fun ensureBotModelsThenStart("),
        )

        // 设置页的「选事件 → 填命令」「选平台 → 授权」「详情 → 克隆」也都换了写法：
        // 这些入口不再先 dismiss 再调用下一页。
        val settings = source("app/src/main/java/com/coda/mobileui/SettingsDetailActivity.kt")?.let(::code)
        assumeTrue("找不到 SettingsDetailActivity.kt 源码，跳过源码级守卫", settings != null)
        listOf(
            "s.dismiss()\n            cloneRepoToWorkspace(repo)",
            "sheet.dismiss()\n                                    startAsrTest(",
            "sheet.dismiss()\n                        runChatImport(",
        ).forEach { oldShape ->
            assertTrue(
                "#1097：设置页里不应再出现「关卡片再开一张」的写法：$oldShape",
                !settings!!.contains(oldShape),
            )
        }
    }
}
