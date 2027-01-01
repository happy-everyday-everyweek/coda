package com.coda.mobileui.workspace

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import com.coda.mobileui.core.LinuxEnv
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.util.ReflectionHelpers
import java.io.File

/** 走 GitPage 的真实菜单、写队列与输入框；只截住后台任务，手动决定交付时机。 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class GitPageDraftTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private lateinit var page: GitPage
    private lateinit var refreshes: MutableList<(Boolean) -> Unit>
    private val writes = ArrayDeque<(Git.Result?) -> Unit>()
    private val visible = mutableStateOf(true)
    private val draft = "fix: preserve my edits"

    @Before
    fun setUp() {
        val host = Robolectric.buildActivity(WorkspaceActivity::class.java).get()
        ReflectionHelpers.setField(host, "root", compose.activity.cacheDir)
        ReflectionHelpers.setField(host, "env", LinuxEnv(host))
        // 让 refresh 等待环境准备，不执行任何外部 Git 命令。
        ReflectionHelpers.setField(host, "envState", 1)
        refreshes = ReflectionHelpers.getField(host, "envWaiters")
        page = GitPage(host, JSONObject())
        val queue = ReflectionHelpers.getField<GitWorkQueue<Git.Result>>(page, "queue")
        val submit: (() -> Git.Result?, (Git.Result?) -> Unit) -> Unit = { _, complete -> writes.addLast(complete) }
        ReflectionHelpers.setField(queue, "submit", submit)

        // 已读到有改动、有远端的仓库：推送和提交变更都能从菜单进入。
        val snapshot = GitPage::class.java.declaredClasses.single { it.simpleName == "Snapshot" }
        val ctor = snapshot.declaredConstructors.single { !it.isSynthetic }.apply { isAccessible = true }
        val empty = emptyList<String>()
        ReflectionHelpers.setField(
            page,
            "snapshot",
            ctor.newInstance(true, "main", "", listOf(" M file"), empty, empty, empty, listOf("origin"), true, false, Git.MergeState()),
        )
        compose.setContent { if (visible.value) page.Content(rememberLayerBackdrop()) }
    }

    private fun typeCommit() {
        compose.runOnIdle { page.onMenuItem("提交变更") }
        compose.onNode(hasSetTextAction()).performTextReplacement(draft)
    }

    private fun assertDraft() {
        compose.onNodeWithText("提交变更").assertExists()
        compose.onNode(hasSetTextAction()).assertTextEquals(draft)
    }

    private fun slowPush(ok: Boolean) {
        compose.runOnIdle { page.onMenuItem("推送") }
        typeCommit()
        compose.runOnIdle { writes.removeFirst()(Git.Result(ok, "push output")) }
        assertDraft()
        // 写完成仍须刷新底下的画布；即使刷新失败也不能动输入页。
        compose.runOnIdle { refreshes.removeAt(0)(false) }
        assertDraft()
    }

    @Test
    fun slowPushSuccessKeepsNewerCommit() = slowPush(true)

    @Test
    fun slowPushFailureKeepsNewerCommit() = slowPush(false)

    @Test
    fun pushStartedFromInputAndRepeatedCommitMenuCannotDiscardDraft() {
        typeCommit()
        compose.runOnIdle {
            page.onMenuItem("提交变更")
            page.onMenuItem("推送")
            writes.removeFirst()(Git.Result(true, "pushed"))
        }
        assertDraft()
        compose.runOnIdle {
            assertTrue(page.onBack())
            page.onMenuItem("提交变更")
        }
        compose.onNode(hasSetTextAction()).assertTextEquals("更新")
    }

    @Test
    fun refreshFailureAloneDoesNotReplaceNewerCommit() {
        compose.runOnIdle { page.onMenuItem("刷新") }
        typeCommit()
        compose.runOnIdle { refreshes.removeAt(0)(false) }
        assertDraft()
    }

    @Test
    fun pushFailureOnOriginalPageStillShowsOutput() {
        compose.runOnIdle {
            page.onMenuItem("推送")
            writes.removeFirst()(Git.Result(false, "push output"))
        }
        compose.onNodeWithText("未能完成").assertExists()
        compose.onNodeWithText("push output").assertExists()
    }

    @Test
    fun queuedPushCannotReplaceSamePageAfterPushAndPop() {
        val pages = ReflectionHelpers.getField<GitDetailPages>(page, "pages")
        compose.runOnIdle {
            pages.open("list") { pages.state.showCode("still here") }
            page.onMenuItem("刷新")
            page.onMenuItem("推送")
            assertTrue(writes.isEmpty())
            pages.push("file") { pages.state.showCode("details") }
            assertTrue(page.onBack())
            // 导航发生在入队之后、写真正开始之前；回到同一标题也已经换代。
            refreshes.removeAt(0)(false)
            writes.removeFirst()(Git.Result(false, "stale failure"))
        }
        compose.onNodeWithText("list").assertExists()
        compose.onNodeWithText("still here").assertExists()
    }

    @Test
    fun conflictCompletionsCannotReloadCloseOrCoverNewerCommit() {
        val pages = ReflectionHelpers.getField<GitDetailPages>(page, "pages")
        val conflictOp =
            GitPage::class.java.declaredMethods
                .single { it.name == "conflictOp" }
                .apply { isAccessible = true }
        val action: (File) -> Git.Result = { error("不应执行 Git") }
        for ((finish, ok) in listOf(false to true, true to true, false to false)) {
            compose.runOnIdle {
                pages.open("合并冲突")
                conflictOp.invoke(page, "解决冲突", finish, action)
            }
            typeCommit()
            compose.runOnIdle { writes.removeFirst()(Git.Result(ok, "conflict output")) }
            assertDraft()
            compose.runOnIdle {
                assertTrue(page.onBack())
                assertFalse(pages.isOpen)
                if (refreshes.isNotEmpty()) refreshes.removeAt(0)(false)
            }
        }
    }

    @Test
    fun switchingTabsWhilePushFinishesKeepsTypedTextAfterRecomposition() {
        compose.runOnIdle { page.onMenuItem("推送") }
        typeCommit()
        compose.runOnIdle {
            page.onHidden()
            visible.value = false
        }
        compose.onNode(hasSetTextAction()).assertDoesNotExist()
        compose.runOnIdle {
            writes.removeFirst()(Git.Result(false, "stale failure"))
            page.onShown()
            visible.value = true
        }
        assertDraft()
    }

    @Test
    fun failedRefreshDoesNotShowOldBadgeAndCanRetry() {
        compose.runOnIdle {
            page.onMenuItem("刷新")
            refreshes.removeAt(0)(false)
        }
        compose.onNodeWithText("刷新失败，显示上次读取的结果").assertExists()
        compose.onNodeWithText("1 项改动").assertDoesNotExist()
        compose.onNodeWithText("重试").performClick()
        compose.runOnIdle { assertTrue(refreshes.size == 1) }
    }

    @Test
    fun emptyConfirmationShowsInlineErrorAndKeepsForm() {
        typeCommit()
        compose.onNode(hasSetTextAction()).performTextReplacement("  ")
        compose.onNodeWithText("确定").performClick()
        compose.onNodeWithText("不能为空").assertExists()
        compose.runOnIdle { assertTrue(writes.isEmpty()) }
        compose.onNode(hasSetTextAction()).performTextReplacement(draft)
        compose.onNodeWithText("不能为空").assertDoesNotExist()
        compose.onNodeWithText("确定").performClick()
        compose.runOnIdle { assertTrue(writes.size == 1) }
    }

    @Test
    fun branchRowsShowCurrentBadgeAndDispatchTheirOwnKey() {
        var picked = ""
        compose.runOnIdle {
            val pages = ReflectionHelpers.getField<GitDetailPages>(page, "pages")
            val view = pages.open("分支")
            val entries = listOf(GitEntry("main", "b:main", badge = "当前分支"), GitEntry("feature", "b:feature"))
            view.showRows(emptyList(), listOf(GitDetailBlock.Group("本地分支", entries, com.coda.mobileui.R.drawable.ic_branch)))
            view.keys = entries.associate { entry -> entry.key to { picked = entry.name } }
        }
        compose.onNodeWithText("当前分支").assertExists()
        compose.onNodeWithText("feature").performClick()
        compose.runOnIdle { assertTrue(picked == "feature") }
    }

    @Test
    fun loadFailureAndRetryNeverShowAnEmptyRepository() {
        compose.runOnIdle {
            ReflectionHelpers.setField(page, "snapshot", null)
            page.onMenuItem("刷新")
        }
        compose.onNodeWithText("正在读取仓库").assertExists()
        compose.runOnIdle { refreshes.removeAt(0)(false) }
        compose.onNodeWithText("暂无提交", substring = true).assertDoesNotExist()
        compose.onNodeWithText("读取仓库失败").assertExists()
        compose.onNodeWithText("重试").performClick()
        compose.onNodeWithText("正在读取仓库").assertExists()
    }

    @Test
    fun graphTapShowsCommitActionsAndDragCanBeResetWithoutLosingSelection() {
        compose.runOnIdle {
            val canvas = ReflectionHelpers.getField<GitCanvasState>(page, "canvas")
            canvas.commits = (0..48).map { Git.Commit("c$it", listOf("c${it + 1}"), "author", 0, "", "subject $it") }
            GitPage::class.java
                .getDeclaredMethod("rebuildControl")
                .apply { isAccessible = true }
                .invoke(page)
        }
        val graph = compose.onNodeWithContentDescription("提交图：", substring = true)
        graph.performTouchInput { click(Offset(center.x, 32.dp.toPx())) }
        compose.onNodeWithText("提交 c0").assertExists()
        compose.onNodeWithText("查看详情").assertExists()
        graph.performTouchInput { swipeUp() }
        compose.onNodeWithContentDescription("复位提交图").performClick()
        compose.onNodeWithText("提交 c0").assertExists()
        compose.onNodeWithContentDescription("取消选择").performClick()
        compose.onNodeWithText("1 项改动").assertExists()
    }
}
