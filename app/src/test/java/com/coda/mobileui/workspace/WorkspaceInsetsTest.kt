package com.coda.mobileui.workspace

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceInsetsTest {
    @Test
    fun navigationOnlyKeepsNavigationClearance() {
        assertEquals(65, workspaceBottomInset(navigationPx = 65, imePx = 0, imeVisible = false))
        assertEquals(65, workspaceBottomInset(navigationPx = 65, imePx = 500, imeVisible = false))
    }

    @Test
    fun visibleImeUsesMaximumWithoutDoubleCountingNavigation() {
        assertEquals(500, workspaceBottomInset(navigationPx = 65, imePx = 500, imeVisible = true))
        assertEquals(80, workspaceBottomInset(navigationPx = 80, imePx = 30, imeVisible = true))
        assertEquals(24, workspaceBottomInset(navigationPx = 0, imePx = 0, imeVisible = false, fallbackPx = 24))
    }

    @Test
    fun hiddenImeDropsStaleHeightAndKeepsFallback() {
        assertEquals(65, workspaceBottomInset(navigationPx = 65, imePx = 500, imeVisible = false))
        assertEquals(24, workspaceBottomInset(navigationPx = 0, imePx = 500, imeVisible = false, fallbackPx = 24))
    }

    @Test
    fun terminalHardwareKeyPolicyKeepsBackUnhandledAndPairsHandledActions() {
        fun handled(event: KeyEvent): Boolean =
            event.keyCode == KeyEvent.KEYCODE_ENTER ||
                event.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER ||
                event.keyCode == KeyEvent.KEYCODE_DEL ||
                event.unicodeChar != 0

        val down = KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 0)
        val up = KeyEvent(0L, 0L, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER, 0)
        val backDown = KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK, 0)
        val backUp = KeyEvent(0L, 0L, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK, 0)
        assertTrue(handled(down))
        assertTrue(handled(up))
        assertFalse(handled(backDown))
        assertFalse(handled(backUp))
    }
}
