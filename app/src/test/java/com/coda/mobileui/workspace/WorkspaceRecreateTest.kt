package com.coda.mobileui.workspace

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ActivityScenario
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.util.ReflectionHelpers
import java.io.File
import java.nio.charset.Charset

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w393dp-h873dp-440dpi")
class WorkspaceRecreateTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    @get:Rule
    val folder = TemporaryFolder()

    // 概览占位页不必安装 Linux 环境；仍走真实 Activity 创建、切根与保存/恢复。
    private val skipInstall =
        ActivityLifecycleCallback { activity, stage ->
            if (activity is WorkspaceActivity && stage == Stage.PRE_ON_CREATE) {
                ReflectionHelpers.setField(activity, "envState", 1)
            }
        }

    @Before
    fun setUp() = ActivityLifecycleMonitorRegistry.getInstance().addLifecycleCallback(skipInstall)

    @After
    fun tearDown() = ActivityLifecycleMonitorRegistry.getInstance().removeLifecycleCallback(skipInstall)

    private fun launch(root: File): ActivityScenario<WorkspaceActivity> =
        ActivityScenario
            .launch<WorkspaceActivity>(WorkspaceActivity.intent(RuntimeEnvironment.getApplication(), root.absolutePath))
            .onActivity { it.awaitWorkspaceStart() }

    private fun WorkspaceActivity.open(
        file: File,
        encoding: Charset = Charsets.UTF_8,
    ) {
        val bytes = file.readBytes()
        openEditor(
            file.absolutePath,
            markdown = file.extension == "md",
            prefetched = EditorContent(String(bytes, encoding), encoding, false, EditorSavePolicy.version(bytes)),
        )
    }

    private fun editorBody(): String =
        compose
            .onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.EditableText))
            .fetchSemanticsNode()
            .config[SemanticsProperties.EditableText]
            .text

    @Test
    fun recreateAfterExplicitRootSwitchKeepsNewRootAndActiveTab() {
        val a = folder.newFolder("A")
        val b = folder.newFolder("B")
        val file = b.resolve("note.txt").apply { writeText("B") }
        launch(a).use { scenario ->
            scenario.onActivity {
                it.switchRoot(b)
                it.open(file)
            }
            scenario.recreate().onActivity { it.awaitWorkspaceStart() }
            scenario.onActivity {
                assertEquals(b, it.root)
                assertEquals(file.absolutePath, it.activePage()?.subtitle())
            }
        }
    }

    @Test
    fun oversizedSnapshotKeepsDeletedDraftWithoutRebindingTheFile() {
        val root = folder.newFolder("root")
        val file = root.resolve("removed.txt").apply { writeText("disk") }
        launch(root).use { scenario ->
            scenario.onActivity {
                // 让快照超过 Bundle 预算，但不必把整份大文本排版到屏幕上。
                it.openReadOnlyEditor("large.txt", "x".repeat(128_000))
                it.promotePage(checkNotNull(it.activePage()))
                it.open(file)
            }
            compose.onNode(hasSetTextAction()).performTextReplacement("only copy")
            scenario.onActivity {
                assertTrue(file.delete())
                it.onFilesDeleted(file.absolutePath)
            }
            scenario.recreate().onActivity { it.awaitWorkspaceStart() }
            scenario.onActivity {
                val page = it.activePage() as EditorPage
                assertEquals(file.name, page.title)
                assertNull(page.subtitle())
                assertTrue(page.hasUnsavedEditor())
            }
            assertEquals("only copy", editorBody())
            compose.onNode(hasSetTextAction()).assertDoesNotExist()
            compose.onNodeWithContentDescription("关闭编辑器").performClick()
            compose.onNodeWithText("仍然关闭").assertExists()
        }
    }

    @Test
    fun recreatedForegroundAndBackgroundEditorsKeepDraftsAndAskBeforeClosing() {
        val root = folder.newFolder("root")
        val gbk = charset("GBK")
        val first = root.resolve("one.txt").apply { writeText("原文", gbk) }
        val second = root.resolve("two.md").apply { writeText("original") }
        launch(root).use { scenario ->
            scenario.onActivity { it.open(first, gbk) }
            compose.onNode(hasSetTextAction()).performTextReplacement("新稿") // 等长替换
            scenario.onActivity {
                it.open(second)
                assertEquals(second.absolutePath, it.activePage()?.subtitle())
            }
            compose.onNode(hasSetTextAction()).performTextReplacement("# draft")
            scenario.recreate().onActivity { it.awaitWorkspaceStart() }

            // 上一张卡片退场时，其按钮仍在语义树里，但已禁用。
            fun action(label: String) = compose.onNode(hasText(label) and isEnabled())

            fun checkDraft(
                file: File,
                draft: String,
            ) {
                scenario.onActivity {
                    val page = it.activePage() as EditorPage
                    assertEquals(file.absolutePath, page.subtitle())
                    assertTrue(page.hasUnsavedEditor())
                    assertTrue(it.isPagePinned(page))
                }
                assertEquals(draft, editorBody())
                compose.onNodeWithContentDescription("关闭编辑器").performClick()
                action("保存并关闭").assertExists()
                action("放弃修改").assertExists()
            }
            // recreate 返回时，新 Activity 的编辑器可能还没进入 Compose 语义树。
            val title = "two.md · Markdown •"
            compose.waitUntil(5_000) {
                compose.onAllNodes(hasText(title)).fetchSemanticsNodes().size == 1 &&
                    compose.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().size == 1
            }
            compose.onNodeWithText(title).assertExists()
            checkDraft(second, "# draft")
            action("放弃修改").performClick()
            checkDraft(first, "新稿")
            action("保存并关闭").performClick()
            compose.waitUntil(5_000) { first.readText(gbk) == "新稿" }
            assertEquals("original", second.readText())
        }
    }
}
