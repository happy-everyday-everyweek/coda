package com.coda.mobileui.ui

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import com.coda.mobileui.ComposerDraft
import com.coda.mobileui.MainActivity
import com.coda.mobileui.R
import com.coda.mobileui.SessionSearchPage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class MainDrawerSearchTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun bothDrawerButtonsOfferTextOnlyUndoWithoutOverwritingLaterEdits() {
        val host = Robolectric.buildActivity(MainActivity::class.java).get()
        val state = host.ui
        val label = host.getString(R.string.nav_new_chat)
        rule.setContent { MainDrawer(host, state, wide = false) }
        for (full in listOf(false, true)) {
            rule.runOnIdle {
                state.composerDraft =
                    ComposerDraft("A").apply {
                        text = "private"
                        workspace = "/workspace/A"
                        attachments += ComposerDraft.Attachment("a", "/file", "file", "text/plain", 42)
                    }
                state.drawerOpen = true
                state.fullDrawer = full
            }
            if (full) rule.onNodeWithContentDescription(label).performClick() else rule.onNodeWithText(label).performClick()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(450))
            rule.runOnIdle {
                val undo = requireNotNull(state.snack?.action)
                assertEquals("", state.input)
                undo()
                assertEquals("private", state.input)
                assertTrue(state.composerDraft.attachments.isEmpty())
                assertNull(state.composerWorkspace)
                assertNull(state.composerDraft.sessionId)
                host.newChat()
                val stale = requireNotNull(state.snack?.action)
                host.onInputChange("new draft")
                stale()
                assertEquals("new draft", state.input)
                host.onInputChange("")
                stale()
                assertEquals("", state.input)
            }
        }
    }

    @Test
    @Config(qualifiers = "sw360dp-w360dp-h780dp")
    fun phoneSearchEntryClosesTheDrawer() = checkSearch(wide = false, entry = 0)

    @Test
    @Config(qualifiers = "sw800dp-w1000dp-h800dp")
    fun tabletBottomSearchOpensRealQueryBesideCollapsedSidebar() = checkSearch(wide = true, entry = 1)

    private fun checkSearch(wide: Boolean, entry: Int) {
        val host = Robolectric.buildActivity(MainActivity::class.java).get()
        assertEquals(wide, host.isWideLayout())
        val search = host.ensureSearchState()
        val hint = host.getString(R.string.drawer_search_hint)
        val newChat = host.getString(R.string.nav_new_chat)
        host.ui.drawerOpen = true
        host.ui.fullDrawer = true
        try {
            rule.setContent {
                Box(Modifier.fillMaxSize()) {
                    if (host.ui.page == MainPage.SEARCH) {
                        SessionSearchPage(
                            state = search,
                            onClose = host::hideSearchPage,
                            onPick = host::openSessionFromSearch,
                            modifier = Modifier.padding(start = if (wide) 304.dp else 0.dp),
                        )
                    }
                    MainDrawer(host, host.ui, wide)
                }
            }
            val entries = rule.onAllNodesWithText(hint)
            entries.assertCountEquals(2)
            entries[entry].assertIsDisplayed().performClick()
            rule.onNode(hasSetTextAction()).assertIsDisplayed().performTextInput("needle")
            rule.runOnIdle {
                assertEquals(MainPage.SEARCH, host.ui.page)
                assertEquals("needle", search.query)
                assertFalse(host.ui.drawerOpen)
                assertFalse(host.ui.fullDrawer)
            }
            val sidebar = rule.onNodeWithText(newChat)
            if (wide) sidebar.assertIsDisplayed() else sidebar.assertDoesNotExist()

            // 搜索页仍能拉出抽屉；再次点入口也应收起，且不重置正在用的查询。
            rule.runOnIdle {
                host.ui.drawerOpen = true
                host.ui.fullDrawer = true
            }
            rule.onAllNodesWithText(hint)[1 - entry].performClick()
            rule.runOnIdle {
                assertFalse(host.ui.fullDrawer)
                assertFalse(host.ui.drawerOpen)
                assertEquals("needle", search.query)
            }
        } finally {
            search.release()
        }
    }
}
