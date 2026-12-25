package com.coda.mobileui.ui

import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * 同一张卡片内的多步流程必须走 [ComposeCodaSheet.navigate]，不许 dismiss 后再 new 一张（#1097）。
 *
 * #1136 把界面迁到 Jetpack Compose 后，卡片换页的实现是 [ComposeCodaSheet]；
 * #1097 要求的「多步流程同一张卡里换页、进度帧原地更新」在这里以同一套口径守住：
 *
 *  - 引导三步（选形象 / 写人设 / 选模型）在同一张卡里换页；
 *  - 更新提示的「下载并安装」与「立即安装」结果页在同一张卡里换页；
 *  - 工作流卡 → 子智能体输出页在同一张卡里换页；
 *  - 设置页的多步流程（导入、克隆、ASR、钩子、供应商表单 ↔ 接口类型）同样在同一张卡里换页；
 *  - 子页关闭手势由当前页接管（onCloseRequest / dismiss(force)），退回上一页而不是关掉整条流程；
 *  - 全仓不再出现「dismiss() 之后同一回调里又 new 一张卡」的写法。
 *
 * 与 #1116 的 CodaSheetNavigateGuardTest 同一做法：读源码、去注释、按花括号取函数体，
 * 不依赖 Android 运行时。Compose 的组件函数名与旧 View 版不同，逐条对应到 Compose 的写法。
 */
class ComposeSheetNavigateGuardTest {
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
        // 先跳过参数列表（默认值里可能有 `{}`）：第一个括号深度为 0 的 `{` 才是函数体。
        var depth = 0
        var open = -1
        for (i in start until code.length) {
            when (code[i]) {
                '(' -> {
                    depth++
                }

                ')' -> {
                    depth--
                }

                '{' -> {
                    if (depth == 0) {
                        open = i
                        break
                    }
                }
            }
        }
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

    private fun settingsDetail(): String? = source("app/src/main/java/com/coda/mobileui/SettingsDetailActivity.kt")?.let(::code)

    private fun oauthSheet(): String? = source("app/src/main/java/com/coda/mobileui/OAuthSheet.kt")?.let(::code)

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
        val skinPage = functionBody(code, "private fun ComposeCodaSheet.bindBotSkinPage(")
        assertTrue("#1097：找不到 bindBotSkinPage()", skinPage != null)
        assertTrue(
            "#1097：选形象之后应当 sheet.navigate { bindBotPersonaPage(...) }，不能关卡片",
            skinPage!!.contains("navigate {") && skinPage.contains("bindBotPersonaPage("),
        )

        val personaPage = functionBody(code, "private fun ComposeCodaSheet.bindBotPersonaPage(")
        assertTrue("#1097：找不到 bindBotPersonaPage()", personaPage != null)
        assertTrue(
            "#1097：写人设之后应当换页到选模型，不能 dismiss 后再 new 一张卡",
            personaPage!!.contains("openBotModelsPage("),
        )
        assertTrue(
            "#1097：人设页的「返回」应当 navigate 回形象页，而不是重新开卡片",
            personaPage.contains("navigate { bindBotSkinPage("),
        )

        val modelsPage = functionBody(code, "private fun ComposeCodaSheet.openBotModelsPage(")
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
        val prompt = functionBody(mainCode, "private fun showUpdatePrompt(")
        assertTrue("#1097：MainActivity 里找不到 showUpdatePrompt()", prompt != null)
        assertTrue(
            "#1097：安装结果应当用 s.navigate { ... } 换页，而不是 refreshContent 原地重建",
            prompt!!.contains("navigate {") && !prompt.contains("refreshContent"),
        )

        // 下载进度：先建面板再换页，进度行原地更新（不能整页 refresh）。
        val startUpdate = functionBody(mainCode, "private fun startUpdate(")
        assertTrue("#1097：MainActivity 里找不到 startUpdate()", startUpdate != null)
        assertTrue(
            "#1097：下载进度页应当用 navigate 换过去，卡片不关闭",
            startUpdate!!.contains("navigate {") && !startUpdate.contains("refreshContent"),
        )
        assertTrue(
            "#1097：下载进度行要原地更新（ProgressLogState 原地追加/改行），不能每来一次回调就整页重建",
            startUpdate.contains("log.append("),
        )
        assertTrue(
            "#1097：下载防连点：上一轮还在时不重入",
            startUpdate.contains("updateDownloadCancel != null") && startUpdate.contains("snack("),
        )

        // 设置页的更新流程同理：检查结果换页、下载进度换页。
        val settings = settingsDetail()
        assumeTrue("找不到 SettingsDetailActivity.kt 源码，跳过源码级守卫", settings != null)
        val settingsCode = settings!!
        val bindUpdate = functionBody(settingsCode, "private fun ComposeCodaSheet.bindUpdatePage(")
        assertTrue("#1097：找不到 bindUpdatePage()", bindUpdate != null)
        assertTrue(
            "#1097：设置页的「立即安装」结果页应当 navigate 换页",
            bindUpdate!!.contains("navigate {"),
        )
        val startDownload = functionBody(settingsCode, "private fun startUpdateDownload(")
        assertTrue("#1097：找不到 startUpdateDownload()", startDownload != null)
        assertTrue(
            "#1097：设置页的下载进度页应当 navigate 换页",
            startDownload!!.contains("navigate {") && !startDownload.contains("refreshContent"),
        )
    }

    @Test
    fun `工作流卡片打开子智能体输出不叠新卡`() {
        val main = mainActivity()
        assumeTrue("找不到 MainActivity.kt 源码，跳过源码级守卫", main != null)
        val code = main!!

        val output = functionBody(code, "internal fun showWorkflowActorOutput(")
        assertTrue("#1097：找不到 showWorkflowActorOutput()", output != null)
        assertTrue(
            "#1097：从工作流卡进来时，输出页应当在同一张卡里 navigate",
            output!!.contains("into.navigate(outputPage)"),
        )
        assertTrue(
            "#1097：输出页要给出「返回工作流」的退路，否则换页之后回不去",
            output.contains("返回工作流"),
        )

        // 子智能体行要拿到当前卡与返回动作（MainSubagent.kt 的 MainActorRow）。
        val subagent =
            source("app/src/main/java/com/coda/mobileui/ui/MainSubagent.kt")?.let(::code)
        assumeTrue("找不到 MainSubagent.kt 源码，跳过源码级守卫", subagent != null)
        assertTrue(
            "#1097：子智能体行的点击要把当前卡片传给输出页（into/back），否则又叠一张新卡",
            subagent!!.contains("showWorkflowActorOutput(actor, sessionId, into, back)"),
        )
    }

    @Test
    fun `原地进度只改一行字不重建内容`() {
        val settings = settingsDetail()
        assumeTrue("找不到 SettingsDetailActivity.kt 源码，跳过源码级守卫", settings != null)
        val code = settings!!

        // 进度类回调（每 500ms 一次、下载几百次）只能改那一行状态：
        // 整页重建会清空重排，卡片高度跟着抖（#1097 要求 2）。
        val importBody = functionBody(code, "private fun runChatImport(")
        assertTrue("#1097：找不到 runChatImport()", importBody != null)
        assertTrue(
            "#1097：导入进度应当原地改 progress 状态，不能每次回调都整页重建",
            importBody!!.contains("progress.value =") && !importBody.contains("refreshContent"),
        )
        assertTrue(
            "#1097：确认页 → 进度页 → 结果页应当同一张卡片换页",
            importBody.contains("into.navigate(progressPage)") && importBody.contains("navigate(resultPage)"),
        )
        assertTrue(
            "#1097：导入结果页描述单独成页，卡片被关后新开也用它",
            code.contains("private fun ComposeCodaSheet.bindImportResultPage("),
        )

        val webUiBody = functionBody(code, "private fun downloadWebUiAssets(")
        assertTrue("#1097：找不到 downloadWebUiAssets()", webUiBody != null)
        assertTrue(
            "#1097：Web UI 资产下载的进度也应当原地改状态",
            webUiBody!!.contains("lines.value =") || webUiBody.contains("progress.value ="),
        )

        // 卡片的 refreshContent 只作兼容保留：生产代码不应再用它做进度刷新。
        listOf("MainActivity.kt", "SettingsDetailActivity.kt", "OAuthSheet.kt").forEach { name ->
            val src = source("app/src/main/java/com/coda/mobileui/$name")?.let(::code) ?: return@forEach
            assertTrue(
                "#1097：$name 不应再调用 refreshContent 做进度/内容刷新",
                !src.contains(".refreshContent"),
            )
        }
    }

    @Test
    fun `子页接管关闭手势而不是关掉整条流程`() {
        val code = source("app/src/main/java/com/coda/mobileui/ui/ComposeCodaSheet.kt")?.let(::code)
        assumeTrue("找不到 ComposeCodaSheet.kt 源码，跳过源码级守卫", code != null)

        // dismiss() 必须先问当前页：给了 onCloseRequestBlock 就走它，而不是直接关卡片。
        // force = true 是程序性关闭的绕行出口（OCR medium），不能挡住真正的收尾。
        val dismiss = functionBody(code!!, "fun dismiss(force: Boolean = false)")
        assertTrue("#1097：ComposeCodaSheet 里找不到带 force 参数的 dismiss()", dismiss != null)
        assertTrue(
            "#1097：dismiss() 应当先让当前页接管关闭手势（onCloseRequestBlock）",
            dismiss!!.contains("onCloseRequestBlock") &&
                dismiss.indexOf("onCloseRequestBlock") < dismiss.indexOf("isShowing = false"),
        )
        assertTrue(
            "#1097：dismiss() 要保留 force 绕行出口，否则程序性关闭会被子页拦截成死循环",
            dismiss.contains("force") && dismiss.contains("if (!force)"),
        )

        // 每页重建时复位，否则子页的接管会带到下一页；空页回滚要把旧页的接管带回来。
        val nav = functionBody(code, "fun navigate(block: ComposeCodaSheet.() -> Unit)")
        assertTrue("#1097：找不到 navigate()", nav != null)
        assertTrue(
            "#1097：换页时必须复位 onCloseRequestBlock，不能带到下一页",
            nav!!.contains("onCloseRequestBlock = null"),
        )
        assertTrue(
            "#1097：空页回滚时要恢复旧页的 onCloseRequestBlock",
            nav.contains("onCloseRequestBlock = oldCloseRequest"),
        )

        // OAuthSheet 的「登录站点」页确实接上了：点遮罩/返回退回授权流程。
        val oauth = oauthSheet()
        assumeTrue("找不到 OAuthSheet.kt 源码，跳过源码级守卫", oauth != null)
        assertTrue(
            "#1097：「登录站点」选择页要接管关闭手势，退回授权流程而不是关掉整条登录",
            oauth!!.contains("onCloseRequest { hostSheet.navigate { bindStepPage() } }"),
        )
        assertTrue(
            "#1097：站点选择是同一张卡片换页，不再 new 一张选择卡",
            !oauth.contains("val picker = ComposeCodaSheet(host)"),
        )
    }

    @Test
    fun `原先的关卡片再开一张写法已经不存在`() {
        val main = mainActivity()
        assumeTrue("找不到 MainActivity.kt 源码，跳过源码级守卫", main != null)
        val code = main!!

        // 引导流程里原来这几处是 dismiss() + 立刻 new 一张卡，是「闪断」的直接来源。
        // 现在必须只剩 navigate。逐条锁住，避免以后又退回老写法。
        listOf(
            "sheet.dismiss()\n                        askPersonaThenStart(",
            "s.dismiss()\n            ensureBotModelsThenStart(",
            "s.dismiss()\n            ensureBotOnboarding(",
        ).forEach { oldShape ->
            assertTrue(
                "#1097：引导流程里不应再出现「关卡片再开一张」的写法：$oldShape",
                !code.contains(oldShape),
            )
        }

        // 老的「先问形象」「再选模型」入口整个函数都应该没了：它们的唯一作用就是 dismiss 后另开一张卡。
        assertTrue(
            "#1097：askPersonaThenStart / ensureBotModelsThenStart 应当已被同卡片换页取代",
            !code.contains("private fun askPersonaThenStart(") &&
                !code.contains("private fun ensureBotModelsThenStart("),
        )

        // 设置页的「选事件 → 填命令」「选平台 → 授权」「详情 → 克隆」「菜单 → 录音」也都换了写法：
        // 这些入口不再先 dismiss 再调用下一页。
        val settings = settingsDetail()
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

    @Test
    fun `设置页其余多步流程也在同一张卡片里换页`() {
        val settings = settingsDetail()
        assumeTrue("找不到 SettingsDetailActivity.kt 源码，跳过源码级守卫", settings != null)
        val code = settings!!

        // 单选列表：afterPick 接管「选完之后去哪」，仍是同一张卡换页。
        val pickList = functionBody(code, "private fun sheetPickList(")
        assertTrue("#1097：找不到 sheetPickList()", pickList != null)
        assertTrue(
            "#1097：sheetPickList 要有 afterPick 参数并有页面描述 bindPickListPage",
            code.contains("afterPick: ((ComposeCodaSheet, Int) -> Unit)? = null") &&
                pickList!!.contains("bindPickListPage(") &&
                code.contains("private fun ComposeCodaSheet.bindPickListPage("),
        )
        assertTrue(
            "#1097：OAuth 供应商点选后在同一张卡片里 attachTo",
            code.contains("OAuthSheet(this, p).attachTo(sheet)"),
        )
        assertTrue(
            "#1097：钩子入口选完事件在同一张卡片里进填命令页",
            code.contains("afterPick = { sheet, which -> addHookInputDialog(eventNames[which], into = sheet) }") ||
                code.contains("addHookInputDialog(eventNames[which], into = sheet)"),
        )

        // 供应商表单 ↔ 接口类型选择器：同卡换页 + 子页接管关闭手势退回表单。
        val typePicker = functionBody(code, "private fun showProviderTypePicker(")
        assertTrue("#1097：找不到 showProviderTypePicker()", typePicker != null)
        assertTrue(
            "#1097：接口类型选择器要接 into/back，并接管关闭手势退回表单",
            code.contains("private fun showProviderTypePicker(") &&
                code.contains("into: ComposeCodaSheet? = null,") &&
                code.contains("back: ((ComposeCodaSheet) -> Unit)? = null,") &&
                typePicker!!.contains("onCloseRequest { back(this) }") &&
                typePicker.contains("into.navigate(pickPage)"),
        )

        // ASR：菜单 → 录音 → 识别中 → 结果 都是同一张卡片。
        val asr = functionBody(code, "private fun startAsrTest(")
        assertTrue("#1097：找不到 startAsrTest()", asr != null)
        assertTrue(
            "#1097：ASR 入口页换页进来（into）并记住等权限返回后的卡片",
            code.contains("into: ComposeCodaSheet? = null,") && asr!!.contains("pendingAsrSheet"),
        )
        val once = functionBody(code, "private fun startOnceAsr(")
        assertTrue("#1097：找不到 startOnceAsr()", once != null)
        assertTrue(
            "#1097：ASR 菜单 → 录音页 → 识别中 → 结果页同一张卡换页",
            once!!.contains("showIn.navigate(recordPage)") &&
                once.contains("s.navigate {") &&
                once.contains("showAsrResult(provider, model, result, into = sheet)") &&
                once.contains("asrRunToken"),
        )
        val result = functionBody(code, "private fun showAsrResult(")
        assertTrue("#1097：找不到 showAsrResult()", result != null)
        assertTrue(
            "#1097：结果页接 into 并在原卡换页；卡片被关后兜底新开",
            code.contains("result: AsrTester.Result,\n        into: ComposeCodaSheet? = null,") &&
                result!!.contains("into.navigate(resultPage)"),
        )
        assertTrue(
            "#1097：权限返回后继续用同一张卡",
            functionBody(code, "override fun onRequestPermissionsResult(")?.contains("pendingAsrSheet") == true,
        )

        // 克隆：详情页 → 克隆进度页同卡换页；晚到的分支/PR 不得盖掉进度页。
        val clone = functionBody(code, "private fun cloneRepoToWorkspace(")
        assertTrue("#1097：找不到 cloneRepoToWorkspace()", clone != null)
        assertTrue(
            "#1097：克隆接 into 并在原卡换页，状态行原地改",
            code.contains("into: ComposeCodaSheet? = null,") &&
                clone!!.contains("into.navigate(startPage)") &&
                clone.contains("text.value ="),
        )
        val repo = functionBody(code, "private fun openRepoDetail(")
        assertTrue("#1097：找不到 openRepoDetail()", repo != null)
        assertTrue(
            "#1097：详情页换到克隆页后要设 leftDetailPage，晚到的刷新不得盖回",
            repo!!.contains("leftDetailPage = true") && repo.contains("cloneRepoToWorkspace(repo, s)"),
        )
    }
}
