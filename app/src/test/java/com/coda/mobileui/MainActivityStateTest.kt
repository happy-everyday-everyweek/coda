package com.coda.mobileui

import org.junit.Assert.assertEquals
import org.junit.Test

class MainActivityStateTest {
    @Test
    fun composerDraftIsBoundedForRecreation() {
        val source = "x".repeat(MAX_MAIN_INPUT_DRAFT_CHARS + 17)
        assertEquals(MAX_MAIN_INPUT_DRAFT_CHARS, boundedMainInputDraft(source).length)
        assertEquals("draft", boundedMainInputDraft("draft"))
        assertEquals("", boundedMainInputDraft(null))
    }

    @Test
    fun draftLimitDoesNotSplitEmoji() {
        val prefix = "a".repeat(MAX_MAIN_INPUT_DRAFT_CHARS - 1)
        assertEquals(prefix, boundedMainInputDraft(prefix + "🙂"))
    }
}
