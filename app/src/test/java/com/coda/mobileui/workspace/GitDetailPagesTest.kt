package com.coda.mobileui.workspace

import com.coda.mobileui.SettingRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** 不跑 Git 或线程池：截住真实详情栈提交的成功/失败回调，按指定顺序交付。 */
class GitDetailPagesTest {
    private class Read(
        val success: (String) -> Unit,
        val error: () -> Unit,
    )

    private val pages = GitDetailPages()
    private val state = pages.state
    private val reads = mutableListOf<Read>()
    private val actions = mutableListOf<String>()

    // 和提交页/冲突页一样，行和闭包都绑定到发起读时的目标，而不是回调时的当前标题。
    private fun render(target: String): () -> Unit = {
        pages.load<String>(
            loading = "loading $target",
            failure = "failed $target",
            submit = { success, error -> reads += Read(success, error) },
            then = { body ->
                state.showRows(listOf(SettingRow.Value(target, body, "checkout")))
                state.keys =
                    listOf("checkout", "merge", "ours").associateWith { action ->
                        { actions += "$action:$target" }
                    }
                state.appendCode(body)
            },
        )
    }

    private fun assertLoading(target: String) {
        assertEquals(target, state.title)
        assertEquals("loading $target", (state.blocks.single() as GitDetailBlock.Loading).text)
        assertTrue(state.keys.isEmpty())
    }

    private fun assertBound(
        target: String,
        body: String,
    ) {
        assertEquals(target, state.title)
        assertEquals(listOf(SettingRow.Value(target, body, "checkout")), (state.blocks.first() as GitDetailBlock.Rows).rows)
        assertEquals(body, (state.blocks.last() as GitDetailBlock.Code).text)
        state.keys.getValue("checkout")()
        state.keys.getValue("merge")()
        state.keys.getValue("ours")()
        assertEquals(listOf("checkout:$target", "merge:$target", "ours:$target"), actions)
        actions.clear()
    }

    @Test
    fun backFromLoadingAThenBFinishesBeforeA() {
        pages.open("A", render = render("A"))
        pages.back()
        assertFalse(pages.isOpen)
        pages.open("B", render = render("B"))
        reads[1].success("new")
        reads[0].success("old")
        assertBound("B", "new")
    }

    @Test
    fun replacingOrPushingWhileLoadingRejectsOldSuccessAndErrorBeforeCurrentCompletes() {
        pages.open("A", render = render("A"))
        pages.open("B", render = render("B"))
        reads[0].success("old")
        assertLoading("B")
        pages.push("file", render = render("file"))
        reads[1].error()
        assertLoading("file")
        reads[2].success("conflict")
        assertBound("file", "conflict")
    }

    @Test
    fun popReloadsParentAndRejectsOldParentAndPoppedFile() {
        pages.open("list", render = render("list"))
        pages.push("A", render = render("A"))
        pages.back()
        reads[0].success("stale list")
        assertLoading("list")
        reads[2].success("fresh list")
        pages.push("B", render = render("B"))
        assertLoading("B")
        reads[1].success("stale file")
        assertLoading("B")
        reads[3].success("fresh file")
        assertBound("B", "fresh file")
        pages.back()
        assertLoading("list")
    }

    @Test
    fun hiddenReadIsRetriedOnceEvenIfOldResultArrivesBeforeOrAfterShow() {
        pages.open("A", render = render("A"))
        pages.onHidden()
        reads[0].success("hidden")
        assertLoading("A")
        pages.onShown()
        pages.onShown()
        assertEquals(2, reads.size)
        pages.onHidden()
        pages.onShown()
        reads[1].error()
        assertLoading("A")
        reads[2].success("visible")
        pages.onHidden()
        pages.onShown()
        assertEquals(3, reads.size)
        assertBound("A", "visible")
    }

    @Test
    fun closeWhileHiddenInvalidatesReadAndCancelsReplay() {
        pages.open("A", render = render("A"))
        pages.onHidden()
        pages.close()
        pages.onShown()
        reads.single().success("old")
        assertFalse(pages.isOpen)
        assertTrue(state.blocks.isEmpty())
        assertTrue(state.keys.isEmpty())
    }

    @Test
    fun finishedErrorAndInputAreNotPendingLoads() {
        pages.open("A", render = render("A"))
        reads.single().error()
        pages.onHidden()
        pages.onShown()
        assertEquals(1, reads.size)
        assertEquals("failed A", (state.blocks.single() as GitDetailBlock.Loading).text)
        pages.open("input").showInput("name") {}
        val input = state.blocks.single()
        pages.onHidden()
        pages.onShown()
        assertSame(input, state.blocks.single())
    }
}
