package com.coda.mobileui.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Compose 迁移后的 UI 层契约（#1136）。
 *
 * 迁移的验收点是「UI 全部是 Jetpack Compose」：不能一边删布局一边又在代码里
 * `R.layout.*` / `LayoutInflater` 偷偷把 View 树拼回来，也不能有 Activity 还停在
 * `setContentView`。这些约束编译器不会报错（旧 API 还在 classpath 上），只能按源码钉住。
 *
 * 允许的 View 例外（各有明确理由，不在迁移范围内）：
 * - `android.widget.Toast`：Compose 没有等价的内置轻提示，仍用 Toast；
 * - `android.widget.TextView`：workspace/FilesPage 的 Markdown 预览用 AndroidView 承载
 *   MarkdownRender（只提供 View 渲染器），是 W9 范围内唯一的 View 宿主；
 * - `android.view.ViewGroup`：ComposeCodaSheet / OAuthSheet 把浮层或 WebView 挂到
 *   decorView 上、workspace/Motion.kt 保留的旧淡入淡出动画助手；
 * - `core/BrowserControl.kt`：WebView 宿主，属于核心逻辑，不是本轮 UI 迁移范围。
 */
class ComposeUiContractTest {
    private val mainDir: File =
        listOf(File("."), File("app"), File(".."))
            .firstOrNull { dir ->
                File(dir, "src/main/res/values/strings.xml").isFile
            }?.let { File(it, "src/main") }
            ?: error("cannot locate app/src/main from ${File(".").absolutePath}")

    private fun main(path: String): File = File(mainDir, path)

    private fun kotlinSources(): List<File> = File(mainDir, "java").walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()

    private fun sourcesContaining(needle: String): List<String> =
        kotlinSources().filter { it.readText().contains(needle) }.map { it.relativeTo(mainDir).path }

    // ------------------------------------------------------------ 布局 XML 全部退场

    @Test
    fun `res layout 目录为空且没有 R layout 引用`() {
        val layoutDir = main("res/layout")
        val xmls = if (layoutDir.isDirectory) layoutDir.listFiles { f -> f.extension == "xml" } ?: emptyArray() else emptyArray()
        assertTrue("res/layout 下不应再有布局 XML，实际：${xmls.map { it.name }}", xmls.isEmpty())
        val refs = sourcesContaining("R.layout.")
        assertTrue("主源码里不应再有 R.layout 引用，实际：$refs", refs.isEmpty())
        val inflaters = sourcesContaining("LayoutInflater")
        assertTrue("主源码里不应再有 LayoutInflater，实际：$inflaters", inflaters.isEmpty())
    }

    // ------------------------------------------------------------ 不再用 View API 搭页面

    @Test
    fun `主源码不再 setContentView 或 findViewById`() {
        val contentView = sourcesContaining("setContentView")
        assertTrue("主源码里不应再有 setContentView，实际：$contentView", contentView.isEmpty())
        // WebView 宿主需要按 id 找容器，是唯一保留的 findViewById（核心逻辑，非 UI 迁移范围）。
        val finders = sourcesContaining("findViewById")
        assertEquals(
            "findViewById 只允许留在 core/BrowserControl.kt",
            listOf("java/com/coda/mobileui/core/BrowserControl.kt"),
            finders,
        )
    }

    @Test
    fun `android widget 导入只剩 Toast 与 Markdown 预览的 TextView`() {
        val widgetImports = mutableMapOf<String, MutableSet<String>>()
        kotlinSources().forEach { file ->
            Regex("""^import android\.widget\.(\w+)""", RegexOption.MULTILINE)
                .findAll(file.readText())
                .forEach { match ->
                    widgetImports
                        .getOrPut(match.groupValues[1]) { mutableSetOf() }
                        .add(file.relativeTo(mainDir).path)
                }
        }
        assertEquals(
            "android.widget.* 只应剩 Toast / TextView / Motion.kt 的 LinearLayout",
            setOf("Toast", "TextView", "LinearLayout"),
            widgetImports.keys,
        )
        assertEquals(
            "TextView 只允许 workspace/FilesPage 的 Markdown 预览宿主与 Motion.kt 的旧动画助手",
            setOf("java/com/coda/mobileui/workspace/FilesPage.kt", "java/com/coda/mobileui/workspace/Motion.kt"),
            widgetImports["TextView"],
        )
        // LinearLayout 只剩 Motion.kt 里保留的旧淡入淡出助手；不能再有新的布局容器。
        val linearLayout = sourcesContaining("import android.widget.LinearLayout")
        assertEquals(
            "LinearLayout 只允许留在 workspace/Motion.kt",
            listOf("java/com/coda/mobileui/workspace/Motion.kt"),
            linearLayout,
        )
    }

    @Test
    fun `android view ViewGroup 导入只在浮层与旧动画助手`() {
        val viewGroups = sourcesContaining("import android.view.ViewGroup")
        assertEquals(
            "ViewGroup 只允许 ComposeCodaSheet / OAuthSheet / workspace/Motion.kt",
            listOf(
                "java/com/coda/mobileui/OAuthSheet.kt",
                "java/com/coda/mobileui/ui/ComposeCodaSheet.kt",
                "java/com/coda/mobileui/workspace/Motion.kt",
            ).sorted(),
            viewGroups.sorted(),
        )
        // 不应再有任何自定义 View 子类（迁移前有 13 个）。
        val viewSubclasses =
            kotlinSources()
                .filter { file ->
                    Regex(
                        """class\s+\w+[^\n]*:\s*(View|ViewGroup|LinearLayout|FrameLayout|ScrollView|ImageView|EditText|TextView|Switch|CheckBox|RadioButton)\s*\(""",
                    ).containsMatchIn(file.readText())
                }.map { it.relativeTo(mainDir).path }
        assertTrue("不应再有自定义 View 子类，实际：$viewSubclasses", viewSubclasses.isEmpty())
    }

    @Test
    fun `已删除的旧 View 组件不再回来`() {
        val removed =
            listOf(
                "java/com/coda/mobileui/CodaSheet.kt",
                "java/com/coda/mobileui/SettingsViewBuilder.kt",
                "java/com/coda/mobileui/LatticeLoaderView.kt",
                "java/com/coda/mobileui/StatusMarkView.kt",
                "java/com/coda/mobileui/SendModeView.kt",
                "java/com/coda/mobileui/StrengthSliderView.kt",
                "java/com/coda/mobileui/PaletteSwatchView.kt",
                "java/com/coda/mobileui/UsageHeatmapView.kt",
                "java/com/coda/mobileui/ProgressLogView.kt",
                "java/com/coda/mobileui/PetBar.kt",
                "java/com/coda/mobileui/PetView.kt",
                "java/com/coda/mobileui/PetStageView.kt",
                "java/com/coda/mobileui/MarkdownEditText.kt",
                "java/com/coda/mobileui/MaxHeightScrollView.kt",
            )
        removed.forEach { path ->
            assertFalse("$path 已随 Compose 迁移删除，不应再出现", main(path).exists())
        }
        // 纯逻辑被保留在新位置：这些是测试与调用方仍在用的 API，删了会编译失败，这里提前钉住。
        val widgets = main("java/com/coda/mobileui/ui/CodaWidgets.kt").readText()
        listOf("fun StatusMark(", "object SendModeView", "object StrengthSliderView", "fun UsageHeatmap(")
            .forEach { api -> assertTrue("ui/CodaWidgets.kt 缺少迁移后的 $api", widgets.contains(api)) }
        // 加载指示器已换成六态 corner-dots（#1137）：Compose 组件在 ui/CornerDotsCanvas.kt、
        // 数学模型与状态机在 ui/CornerDots.kt；旧的 3x3 点阵加载器不应再留在 CodaWidgets.kt。
        val dotsCanvas = main("java/com/coda/mobileui/ui/CornerDotsCanvas.kt").readText()
        assertTrue("ui/CornerDotsCanvas.kt 缺少加载指示器组件 fun CornerDots(", dotsCanvas.contains("fun CornerDots("))
        val dots = main("java/com/coda/mobileui/ui/CornerDots.kt").readText()
        assertTrue("ui/CornerDots.kt 缺少状态枚举 CornerDotsState", dots.contains("enum class CornerDotsState"))
        assertTrue("ui/CornerDots.kt 缺少状态机 CornerDotsMachine", dots.contains("class CornerDotsMachine"))
        assertTrue("ui/CornerDots.kt 缺少工具 → 状态映射 cornerDotsStateForTool", dots.contains("fun cornerDotsStateForTool("))
        assertFalse("旧 LatticeLoader 已删除，不应再留在 CodaWidgets.kt", widgets.contains("fun LatticeLoader("))
        val model = main("java/com/coda/mobileui/UsageHeatmapModel.kt").readText()
        assertTrue("热力图纯逻辑应留在 UsageHeatmapModel.kt", model.contains("object UsageHeatmapView"))
        val swatch = main("java/com/coda/mobileui/PaletteSwatchGeometry.kt").readText()
        assertTrue("色板几何应留在 PaletteSwatchGeometry.kt", swatch.contains("object PaletteSwatchGeometry"))
        val contract = main("java/com/coda/mobileui/SettingsContract.kt").readText()
        assertTrue("设置行高度契约应留在 SettingsContract.kt", contract.contains("object SettingsRowHeight"))
        assertTrue("设置行回调契约应留在 SettingsContract.kt", contract.contains("interface SettingsActionListener"))
    }

    // ------------------------------------------------------------ Activity 全部走 Compose

    @Test
    fun `所有 Activity 都通过 Compose 挂载内容`() {
        // BaseActivity 子类用 setCodaContent（带 backdrop 层）；CrashActivity 是独立
        // ComponentActivity，用 setContent。任何 setContentView 都会让上述守卫失败。
        val baseSubclasses =
            listOf(
                "java/com/coda/mobileui/MainActivity.kt",
                "java/com/coda/mobileui/SettingsActivity.kt",
                "java/com/coda/mobileui/SettingsDetailActivity.kt",
                "java/com/coda/mobileui/PromptEditorActivity.kt",
                "java/com/coda/mobileui/workspace/WorkspaceActivity.kt",
            )
        baseSubclasses.forEach { path ->
            val text = main(path).readText()
            assertTrue("$path 应继承 BaseActivity", Regex("""class\s+\w*Activity\s*:[^{]*BaseActivity\(\)""").containsMatchIn(text))
            assertTrue("$path 应通过 setCodaContent 挂载 Compose 内容", text.contains("setCodaContent"))
        }
        val crash = main("java/com/coda/mobileui/Crash.kt").readText()
        assertTrue("CrashActivity 应继承 ComponentActivity", crash.contains("class CrashActivity : ComponentActivity()"))
        assertTrue("CrashActivity 应通过 setContent 挂载 Compose 内容", crash.contains("setContent {"))
        // 所有 Activity 声明都能被上面的清单覆盖：新增 Activity 必须先想清楚怎么挂内容。
        val declared =
            kotlinSources()
                .filter { file ->
                    Regex("""class\s+\w*Activity\s*:""").containsMatchIn(file.readText())
                }.map { it.relativeTo(mainDir).path }
        assertEquals(
            "新增 Activity 需要同步本守卫",
            (baseSubclasses + listOf("java/com/coda/mobileui/BaseActivity.kt", "java/com/coda/mobileui/Crash.kt")).sorted(),
            declared.sorted(),
        )
    }

    @Test
    fun `ComposeCodaSheet 是唯一的弹卡实现`() {
        val composeSheet = main("java/com/coda/mobileui/ui/ComposeCodaSheet.kt").readText()
        assertTrue("ComposeCodaSheet 应保留叠加关闭守卫 shouldApplyDismiss", composeSheet.contains("internal fun shouldApplyDismiss"))
        // 旧 `CodaSheet(...)` 构造点（类已删除）不能再出现；注意不能把 ComposeCodaSheet( 也算进来。
        val legacy =
            kotlinSources()
                .filter { file ->
                    Regex("""(?<![A-Za-z])CodaSheet\(""").containsMatchIn(file.readText())
                }.map { it.relativeTo(mainDir).path }
        assertTrue("不应再构造已删除的旧 CodaSheet，实际：$legacy", legacy.isEmpty())
        // 迁移后的页面统一走 ComposeCodaSheet。
        listOf(
            "java/com/coda/mobileui/MainActivity.kt",
            "java/com/coda/mobileui/SettingsDetailActivity.kt",
            "java/com/coda/mobileui/OAuthSheet.kt",
            "java/com/coda/mobileui/workspace/DirectoryPicker.kt",
            "java/com/coda/mobileui/workspace/WorkspacePage.kt",
        ).forEach { path ->
            assertTrue("$path 应通过 ComposeCodaSheet 弹卡", main(path).readText().contains("ComposeCodaSheet("))
        }
    }
}
