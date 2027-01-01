package com.coda.mobileui.workspace

import android.os.Looper
import com.coda.mobileui.core.LinuxEnv
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.util.concurrent.PausedExecutorService
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.io.File

/** 只替换 proot 启动器，GitPage 的读写队列、LinuxEnv.exec、git 和临时仓库都走真实路径。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GitRepositoryTest {
    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var repo: File
    private lateinit var project: File
    private lateinit var env: LinuxEnv
    private lateinit var page: GitPage
    private val io = PausedExecutorService()
    private val pages get() = ReflectionHelpers.getField<GitDetailPages>(page, "pages")

    @Before
    fun setUp() {
        repo = folder.newFolder("repo")
        project = File(repo, "project").apply { mkdir() }
        val host = Robolectric.buildActivity(WorkspaceActivity::class.java).get()
        env = LinuxEnv(host)
        File(env.prootPath).apply {
            parentFile!!.mkdirs()
            writeText(
                "#!/bin/sh\n" +
                    "while [ \"\$1\" != git ]; do shift || exit 1; done\n" +
                    "exec env -i PATH=\"\$PATH\" HOME=\"\$PWD\" GIT_CONFIG_NOSYSTEM=1 \"\$@\"\n",
            )
            check(setExecutable(true))
        }
        ReflectionHelpers.setField(host, "worker", io)
        ReflectionHelpers.setField(host, "root", repo)
        ReflectionHelpers.setField(host, "env", env)
        ReflectionHelpers.setField(host, "envState", 2)
        page = GitPage(host, JSONObject())
        git("init", "-b", "main")
        git("config", "user.name", "Test")
        git("config", "user.email", "test@example.org")
        File(project, "a").writeText("base\n")
        File(repo, "sibling").writeText("base\n")
        git("add", ".")
        git("commit", "-m", "base")
        assertTrue(Git.isRepo(env, project))
    }

    @After
    fun tearDown() {
        page.onClosed()
        io.shutdownNow()
    }

    private fun git(vararg args: String): String {
        val builder = ProcessBuilder("git", *args).directory(repo).redirectErrorStream(true)
        builder.environment().keys.removeAll { it.startsWith("GIT_") }
        builder.environment()["GIT_CONFIG_NOSYSTEM"] = "1"
        builder.environment()["HOME"] = env.home.path
        val process = builder.start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        assertEquals(output, 0, process.waitFor())
        return output.trimEnd()
    }

    private fun diverge() {
        git("checkout", "-b", "side")
        File(project, "a").writeText("side\n")
        git("commit", "-am", "side")
        git("checkout", "main")
        File(project, "a").writeText("main\n")
        git("commit", "-am", "main")
    }

    private fun drain() {
        while (io.runNext()) shadowOf(Looper.getMainLooper()).idle()
    }

    private fun actions(): Map<String, () -> Unit> {
        val control = ReflectionHelpers.callInstanceMethod<Any>(page, "getControl")
        return ReflectionHelpers.getField<List<Pair<String, () -> Unit>>>(control, "actions").toMap()
    }

    @Test
    fun subdirectoryCommitLeavesSiblingIndexAndWorkingCopyIntact() {
        val sibling = File(repo, "sibling")
        sibling.writeText("staged\n")
        git("add", "sibling")
        sibling.writeText("unstaged\n")
        val index = git("ls-files", "--stage", "sibling")
        File(project, "a").delete()
        File(project, "new").writeText("new\n")
        val result = Git.commitAll(env, project, "project only")
        assertTrue(result.output, result.ok)
        assertEquals("project/a\nproject/new", git("diff", "--name-only", "HEAD^", "HEAD"))
        assertEquals(index, git("ls-files", "--stage", "sibling"))
        assertEquals("MM sibling", git("status", "--porcelain"))
        assertEquals("unstaged\n", sibling.readText())
        assertTrue(Git.changesOrNull(env, project)!!.isEmpty())
        assertEquals(Git.Diff("", false), Git.diffUncommitted(env, project))
        assertFalse(Git.commitAll(env, project, "nothing here").ok)
        assertEquals(index, git("ls-files", "--stage", "sibling"))
    }

    @Test
    fun firstCommitIsAlsoScopedToTheWorkspace() {
        git("checkout", "--orphan", "new-branch")
        val index = git("ls-files", "--stage", "sibling")
        val result = Git.commitAll(env, project, "first")
        assertTrue(result.output, result.ok)
        assertEquals("", git("log", "-1", "--format=%P"))
        assertEquals("project/a", git("ls-tree", "-r", "--name-only", "HEAD"))
        assertEquals(index, git("ls-files", "--stage", "sibling"))
        assertEquals("A  sibling", git("status", "--porcelain"))
    }

    @Test
    fun fileNamedHeadCannotAuthorizeMergeOnUnbornBranch() {
        git("checkout", "--orphan", "new-branch")
        File(project, "HEAD").writeText("not a ref\n")
        // 模拟残留的合并元数据；缺少真正的目标提交时不能提交整个索引。
        File(repo, ".git/MERGE_HEAD").writeText(git("rev-parse", "main") + "\n")
        File(repo, ".git/MERGE_MSG").writeText("stale merge\n")
        val before = git("status", "--porcelain")
        assertNull(Git.mergeStateOrNull(env, project))
        assertFalse(Git.commitMerge(env, project).ok)
        assertEquals(before, git("status", "--porcelain"))
    }

    @Test
    fun tagNamedMergeHeadCannotAuthorizeARepositoryWideCommit() {
        git("tag", "MERGE_HEAD")
        File(repo, "sibling").writeText("outside\n")
        git("add", "sibling")
        File(project, "a").writeText("local\n")
        val head = git("rev-parse", "HEAD")
        assertFalse(Git.commitMerge(env, project).ok)
        assertEquals(head, git("rev-parse", "HEAD"))
        val result = Git.commitAll(env, project, "project only")
        assertTrue(result.output, result.ok)
        assertEquals("project/a", git("diff", "--name-only", "HEAD^", "HEAD"))
        assertEquals("M  sibling", git("status", "--porcelain"))
    }

    @Test
    fun ordinaryCommitNeverStagesConflictMarkersEvenWithoutMergeHead() {
        diverge()
        assertFalse(Git.merge(env, repo, "side", false).ok)
        val head = git("rev-parse", "HEAD")
        val unmerged = git("ls-files", "-u")
        assertTrue(unmerged.isNotEmpty())
        assertFalse(Git.commitAll(env, repo, "not resolved").ok)
        assertEquals(unmerged, git("ls-files", "-u"))
        git("merge", "--quit")
        assertFalse(Git.commitAll(env, project, "still not resolved").ok)
        assertEquals(unmerged, git("ls-files", "-u"))
        assertEquals(head, git("rev-parse", "HEAD"))
        page.onShown()
        drain()
        assertFalse(page.menuItems().contains("提交变更"))
        assertTrue(actions().containsKey("手动处理"))
        assertFalse(actions().containsKey("中止合并"))
    }

    @Test
    fun previouslyOpenedCommitFormCannotStageANewConflict() {
        diverge()
        File(repo, "unrelated").writeText("keep me unstaged")
        page.onShown()
        drain()
        page.onMenuItem("提交变更")
        val input = pages.state.blocks.single() as GitDetailBlock.Input
        assertFalse(Git.merge(env, repo, "side", false).ok)
        val index = git("ls-files", "--stage")
        input.confirm()
        drain()
        assertEquals(index, git("ls-files", "--stage"))
        assertTrue(actions().containsKey("中止合并"))
    }

    @Test
    fun mergeCompletingWhileHiddenSurvivesRefreshAndCanBeAborted() {
        diverge()
        page.onShown()
        drain()
        ReflectionHelpers.setField(page, "mergeSource", "side")
        ReflectionHelpers.setField(page, "mergeTarget", "main")
        ReflectionHelpers.callInstanceMethod<Unit>(page, "runMerge")
        page.onHidden()
        drain()
        assertTrue(git("ls-files", "-u").isNotEmpty())
        page.onShown()
        drain()
        assertTrue(actions().containsKey("手动处理"))
        page.onMenuItem("刷新")
        drain()
        assertFalse(page.menuItems().contains("提交变更"))
        page.onMenuItem("提交变更")
        assertFalse(pages.isEditing)
        actions().getValue("中止合并")()
        drain()
        assertTrue(git("status", "--porcelain").isEmpty())
        assertFalse(actions().containsKey("中止合并"))
    }

    @Test
    fun refreshedPageCanResumeAndFinishAfterExternalResolution() {
        diverge()
        assertFalse(Git.merge(env, repo, "side", false).ok)
        page.onShown()
        drain()
        assertTrue(actions().containsKey("手动处理"))
        actions().getValue("手动处理")()
        drain()
        assertFalse(pages.state.keys.containsKey("commit"))
        page.onHidden()
        File(project, "a").writeText("resolved\n")
        git("add", "project/a")
        assertFalse(Git.commitAll(env, repo, "ordinary").ok)
        page.onShown()
        drain()
        pages.state.keys.getValue("commit")()
        drain()
        assertEquals(2, git("log", "-1", "--format=%P").split(' ').size)
        assertEquals("resolved", git("show", "HEAD:project/a"))
        assertFalse(actions().containsKey("中止合并"))
    }

    @Test
    fun resolveOneFileThenAbortElsewhereCannotCommitUnrelatedIndex() {
        diverge()
        assertFalse(Git.merge(env, repo, "side", false).ok)
        page.onShown()
        drain()
        actions().getValue("手动处理")()
        drain()
        pages.state.keys.getValue("f:project/a")()
        drain()
        pages.state.keys.getValue("theirs")()
        drain()
        assertEquals("side", git("show", ":project/a"))
        git("merge", "--abort")
        File(repo, "sibling").writeText("unrelated\n")
        git("add", "sibling")
        val head = git("rev-parse", "HEAD")
        pages.state.keys.getValue("commit")()
        drain()
        assertEquals(head, git("rev-parse", "HEAD"))
        assertEquals("M  sibling", git("status", "--porcelain"))
    }

    @Test
    fun staleFileActionsAfterAbortCannotOverwriteOrStageNewEdits() {
        diverge()
        assertFalse(Git.merge(env, repo, "side", false).ok)
        page.onShown()
        drain()
        actions().getValue("手动处理")()
        drain()
        pages.state.keys.getValue("f:project/a")()
        drain()
        val stale = pages.state.keys
        git("merge", "--abort")
        val file = File(project, "a")
        file.writeText("new work\n")
        for (key in listOf("ours", "theirs", "add")) {
            stale.getValue(key)()
            drain()
            assertEquals("new work\n", file.readText())
            assertEquals(" M project/a", git("status", "--porcelain"))
        }
    }

    @Test
    fun staleAbortCannotAbortAReplacementMergeWithTheSameSource() {
        diverge()
        assertFalse(Git.merge(env, repo, "side", false).ok)
        page.onShown()
        drain()
        val staleAbort = actions().getValue("中止合并")

        git("merge", "--abort")
        git("checkout", "-b", "release")
        assertFalse(Git.merge(env, repo, "side", false).ok)
        File(project, "a").writeText("resolved replacement\n")
        git("add", "project/a")
        val replacementHead = git("rev-parse", "HEAD")
        staleAbort()
        drain()

        assertEquals(replacementHead, git("rev-parse", "HEAD"))
        assertEquals(git("rev-parse", "side"), git("rev-parse", "MERGE_HEAD"))
        assertEquals("M  project/a", git("status", "--porcelain"))
        assertEquals("resolved replacement\n", File(project, "a").readText())
    }

    @Test
    fun staleFileResolutionCannotTouchAReplacementMergeWithTheSameSourceAndFile() {
        diverge()
        assertFalse(Git.merge(env, repo, "side", false).ok)
        page.onShown()
        drain()
        actions().getValue("手动处理")()
        drain()
        pages.state.keys.getValue("f:project/a")()
        drain()
        val staleOurs = pages.state.keys.getValue("ours")

        git("merge", "--abort")
        git("checkout", "-b", "release")
        assertFalse(Git.merge(env, repo, "side", false).ok)
        val file = File(project, "a")
        file.writeText("replacement resolution\n")
        val before = file.readText()
        staleOurs()
        drain()

        assertEquals(before, file.readText())
        assertEquals("UU project/a", git("status", "--porcelain"))
        assertEquals(git("rev-parse", "side"), git("rev-parse", "MERGE_HEAD"))
    }

    @Test
    fun staleCompletionCannotFinishTheSameSourceOnAnotherTargetBranch() {
        git("checkout", "-b", "side")
        File(repo, "sibling").writeText("side\n")
        git("commit", "-am", "side")
        git("checkout", "main")
        File(project, "a").writeText("main\n")
        git("commit", "-am", "main")
        git("merge", "--no-ff", "--no-commit", "side")

        page.onShown()
        drain()
        actions().getValue("手动处理")()
        drain()
        val staleCommit = pages.state.keys.getValue("commit")

        git("merge", "--abort")
        git("checkout", "-b", "release")
        git("merge", "--no-ff", "--no-commit", "side")
        val replacementHead = git("rev-parse", "HEAD")
        staleCommit()
        drain()

        assertEquals(replacementHead, git("rev-parse", "HEAD"))
        assertEquals(git("rev-parse", "side"), git("rev-parse", "MERGE_HEAD"))
        assertEquals("M  sibling", git("status", "--porcelain"))
    }

    @Test
    fun completionForPreviousMergeCannotFinishADifferentMerge() {
        diverge()
        git("checkout", "-b", "other")
        File(repo, "sibling").writeText("other\n")
        git("commit", "-am", "other")
        git("checkout", "main")
        assertFalse(Git.merge(env, repo, "side", false).ok)
        git("add", "project/a")
        page.onShown()
        drain()
        actions().getValue("手动处理")()
        drain()
        git("merge", "--abort")
        git("merge", "--no-ff", "--no-commit", "other")
        pages.state.keys.getValue("commit")()
        drain()
        assertEquals(git("rev-parse", "other"), git("rev-parse", "MERGE_HEAD"))
        assertEquals("M  sibling", git("status", "--porcelain"))
    }

    @Test
    fun conflictReadFailureDoesNotOfferCompletionAndCanRetry() {
        diverge()
        assertFalse(Git.merge(env, repo, "side", false).ok)
        val index = File(repo, ".git/index")
        val saved = index.readBytes()
        index.writeText("broken index")
        ReflectionHelpers.callInstanceMethod<Unit>(page, "showConflict")
        drain()
        assertTrue(pages.state.blocks.singleOrNull() is GitDetailBlock.Failure)
        assertTrue(pages.state.keys.isEmpty())
        index.writeBytes(saved)
        (pages.state.blocks.single() as GitDetailBlock.Failure).retry()
        drain()
        assertTrue(pages.state.keys.containsKey("f:project/a"))
        assertFalse(pages.state.keys.containsKey("commit"))
    }

    @Test
    fun corruptedIndexNeverShowsCleanChangesOrDropsTheConflictCard() {
        diverge()
        assertFalse(Git.merge(env, repo, "side", false).ok)
        page.onShown()
        drain()
        val index = File(repo, ".git/index")
        val saved = index.readBytes()
        index.writeText("broken index")
        page.onMenuItem("刷新")
        drain()
        assertTrue(actions().containsKey("中止合并"))
        assertTrue(Git.diffUncommitted(env, repo).failed)
        assertFalse(Git.commitAll(env, repo, "unreadable").ok)
        ReflectionHelpers.callInstanceMethod<Unit>(page, "showChanges")
        drain()
        val failure = pages.state.blocks.single() as GitDetailBlock.Failure
        assertTrue(pages.state.keys.isEmpty())
        index.writeBytes(saved)
        git("merge", "--abort")
        failure.retry()
        drain()
        assertTrue(pages.state.blocks.single() is GitDetailBlock.Empty)
    }

    @Test
    fun failedBranchReadIsNotAnEmptyList() {
        page.onShown()
        drain()
        File(repo, ".git/config").appendText("[broken config\n")
        page.onMenuItem("分支管理")
        drain()
        assertTrue(pages.state.blocks.singleOrNull() is GitDetailBlock.Failure)
        assertTrue(pages.state.keys.isEmpty())
    }
}
