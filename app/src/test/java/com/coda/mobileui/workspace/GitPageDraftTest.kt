package com.coda.mobileui.workspace

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextReplacement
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
            ctor.newInstance(true, "main", "", listOf(" M file"), empty, empty, empty, listOf("origin"), true, false),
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
        val conflictOp = GitPage::class.java.declaredMethods.single { it.name == "conflictOp" }.apply { isAccessible = true }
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
}
