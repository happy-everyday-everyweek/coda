package com.coda.mobileui.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS

class GitWorkQueueTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val workers = ArrayDeque<() -> Unit>()
    private val writes = mutableListOf<File>()
    private var refreshes = 0

    private fun page(root: File) =
        GitWorkQueue<File>(
            root,
            submit = { work, complete -> workers.addLast { complete(runCatching(work).getOrNull()) } },
            refresh = { refreshes++ },
        )

    private fun write(root: File): File = root.also { writes.add(it) }

    private fun git(root: File, vararg args: String): String {
        val process =
            ProcessBuilder("git", "-c", "user.name=Test", "-c", "user.email=test@example.org", *args)
                .directory(root)
                .redirectErrorStream(true)
                .apply {
                    environment().keys.removeAll { it.startsWith("GIT_") }
                    environment()["GIT_CONFIG_NOSYSTEM"] = "1"
                    environment()["GIT_CONFIG_GLOBAL"] = File(temp.root, "no-config").path
                }.start()
        try {
            check(process.waitFor(10, SECONDS))
            val output = process.inputStream.bufferedReader().use { it.readText().trim() }
            check(process.exitValue() == 0) { output }
            return output
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }

    /** 持有第一把锁时再让另一线程尝试进入；释放后它必须能完成。 */
    private fun assertLocking(
        holder: File,
        contender: File,
        shared: Boolean,
        whileHeld: () -> Unit = {},
    ) {
        val started = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val worker = Executors.newSingleThreadExecutor()
        try {
            val hold = Git.serialized(holder) {
                whileHeld()
                val compete = Git.serialized(contender) { entered.countDown() }
                val task = worker.submit {
                    started.countDown()
                    compete()
                }
                assertTrue(started.await(5, SECONDS))
                if (shared) {
                    assertFalse("同一仓库的操作发生了交叉", entered.await(1, SECONDS))
                } else {
                    assertTrue("独立仓库的操作被阻塞", entered.await(5, SECONDS))
                }
                task
            }
            hold().get(5, SECONDS)
            assertEquals(0L, entered.count)
        } finally {
            worker.shutdownNow()
        }
    }

    @Test
    fun `主仓库与异地 linked worktree 的子目录共享锁`() {
        val main = temp.newFolder("main repo")
        git(main, "init", "-b", "main")
        git(main, "commit", "--allow-empty", "-m", "base")
        val linked = File(temp.newFolder("elsewhere"), "linked")
        git(main, "worktree", "add", "--detach", linked.path)
        val sub = File(linked, "sub").apply { mkdir() }

        assertLocking(main, sub, shared = true)
    }

    @Test
    fun `父仓库与嵌套的独立仓库可以并行`() {
        val outer = temp.newFolder("outer")
        git(outer, "init")
        val inner = temp.newFolder("outer", "inner")
        git(inner, "init")

        assertLocking(outer, temp.newFolder("outer", "inner", "src"), shared = false)
    }

    @Test
    fun `工作树的规范路径与符号链接共享锁`() {
        val repo = temp.newFolder("repo")
        git(repo, "init")
        val alias = Files.createSymbolicLink(temp.root.toPath().resolve("alias"), repo.toPath())

        assertLocking(repo.canonicalFile, alias.toFile(), shared = true)
    }

    @Test
    fun `首次初始化创建 git 目录前后共享锁`() {
        val repo = temp.newFolder("repo")
        assertLocking(repo, repo, shared = true) { git(repo, "init") }
    }

    @Test
    fun `另一页不能在切换目标分支与合并源分支之间切走 HEAD`() {
        val repo = temp.newFolder("repo")
        git(repo, "init", "-b", "target")
        git(repo, "commit", "--allow-empty", "-m", "base")
        val base = git(repo, "rev-parse", "HEAD")
        git(repo, "branch", "other")
        git(repo, "checkout", "-b", "source")
        git(repo, "commit", "--allow-empty", "-m", "change")
        val source = git(repo, "rev-parse", "HEAD")

        // 用宿主 git 执行 mergeInto 的两步，在 checkout 之后让第二页尝试抢走 HEAD。
        val checkedOut = CountDownLatch(1)
        val competing = CountDownLatch(1)
        val switched = CountDownLatch(1)
        page(repo).enqueue({ root ->
            git(root, "checkout", "target")
            checkedOut.countDown()
            check(competing.await(5, SECONDS))
            switched.await(1, SECONDS)
            git(root, "merge", "--ff-only", "source")
            root
        }) { assertEquals(repo, it) }
        val alias = File(repo, ".")
        page(alias).enqueue({ root ->
            git(root, "checkout", "other")
            switched.countDown()
            root
        }) { assertEquals(alias, it) }

        val merge = workers.removeFirst()
        val checkout = workers.removeFirst()
        val pool = Executors.newFixedThreadPool(2)
        try {
            val first = pool.submit { merge() }
            assertTrue(checkedOut.await(10, SECONDS))
            val second = pool.submit {
                competing.countDown()
                checkout()
            }
            first.get(15, SECONDS)
            second.get(15, SECONDS)
            assertEquals(source, git(repo, "rev-parse", "target"))
            assertEquals(base, git(repo, "rev-parse", "other"))
            assertEquals("other", git(repo, "branch", "--show-current"))
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `等待同仓库读的写可以关闭且不阻塞其他仓库`() {
        val repo = temp.newFolder("repo")
        temp.newFolder("repo", ".git")
        val child = page(temp.newFolder("repo", "sub"))
        val other = temp.newFolder("other")
        val reading = CountDownLatch(1)
        val release = CountDownLatch(1)
        val waiting = CountDownLatch(1)
        val read = Git.serialized(repo) {
            reading.countDown()
            check(release.await(15, SECONDS))
        }
        child.enqueue(::write) { fail("旧页不应收到回调") }
        page(other).enqueue(::write) { assertEquals(other, it) }
        val pending = workers.removeFirst()
        val independent = workers.removeFirst()
        val pool = Executors.newFixedThreadPool(3)
        try {
            val first = pool.submit { read() }
            assertTrue(reading.await(5, SECONDS))
            val second = pool.submit {
                waiting.countDown()
                pending()
            }
            assertTrue(waiting.await(5, SECONDS))
            pool.submit { independent() }.get(5, SECONDS)
            assertFalse(second.isDone)
            child.close()
            release.countDown()
            first.get(5, SECONDS)
            second.get(5, SECONDS)
            assertEquals(listOf(other), writes)
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun `首次读取期间隐藏再显示会为新代际补一次刷新`() {
        var generation = 0
        val reads = mutableListOf<Int>()
        lateinit var queue: GitWorkQueue<File>

        fun refresh() {
            if (queue.beginRead()) reads += generation
        }
        queue = GitWorkQueue(File("A"), submit = { _, _ -> fail("不应写入") }, refresh = ::refresh)
        refresh()
        generation++
        repeat(2) { refresh() }
        assertEquals(listOf(0), reads)

        // 旧代际的结果会被 GitPage 丢弃，不能让新代际一直等它。
        queue.endRead()
        assertEquals(listOf(0, 1), reads)
        assertTrue(queue.busy)
        queue.endRead()
        assertFalse(queue.busy)
        assertEquals(2, reads.size)
    }

    @Test
    fun `写入抛错仍通知失败并排空后续写再刷新`() {
        val a = page(File("A"))
        var failures = 0
        a.enqueue({ error("写入失败") }) {
            assertNull(it)
            failures++
            assertFalse(a.beginRead())
        }
        a.enqueue(::write) { assertEquals(File("A"), it) }

        workers.removeFirst().invoke()
        assertEquals(1, failures)
        assertEquals(0, refreshes)
        workers.removeFirst().invoke()
        assertEquals(listOf(File("A")), writes)
        assertEquals(1, refreshes)
        assertFalse(a.busy)
    }

    @Test
    fun `切根后旧页迟到的读不能启动排队的写`() {
        val a = page(File("A"))
        assertTrue(a.beginRead())
        a.enqueue(::write) { fail("旧页不应收到回调") }
        assertTrue(workers.isEmpty())
        assertFalse(a.beginRead())

        a.close()
        val b = page(File("B"))
        a.endRead()
        a.enqueue(::write) { fail("关闭后不能再入队") }
        assertTrue(workers.isEmpty())
        assertEquals(0, refreshes)

        b.enqueue(::write) { assertEquals(File("B"), it) }
        workers.removeFirst().invoke()
        assertEquals(listOf(File("B")), writes)
    }

    @Test
    fun `已经提交到线程池但尚未执行的写也会取消`() {
        val a = page(File("A"))
        a.enqueue(::write) { fail("旧页不应收到回调") }
        a.close()
        workers.removeFirst().invoke()
        assertTrue(writes.isEmpty())
    }

    @Test
    fun `读后串行写始终使用原始目录并只补一次刷新`() {
        var root = File("A")
        val a = page(root)
        assertTrue(a.beginRead())
        repeat(2) { a.enqueue(::write) { assertFalse(a.beginRead()) } }
        a.endRead()
        root = File("B")
        assertEquals(1, workers.size)
        workers.removeFirst().invoke()
        assertEquals(0, refreshes)
        workers.removeFirst().invoke()
        assertFalse(a.busy)
        assertEquals(listOf(File("A"), File("A")), writes)
        assertFalse(root in writes)
        assertEquals(1, refreshes)
    }
}
