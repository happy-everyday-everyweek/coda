package com.coda.mobileui.core

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.res.AssetManager
import android.net.Uri
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.coda.mobileui.SettingsDetailActivity
import com.coda.mobileui.SettingsStore
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.io.ByteArrayInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * 导入前回滚点（#1107）的回归测试。
 *
 * 验收要求：导入过程中途进程被杀，重启后数据仍是导入前的状态。这里用 Robolectric 的
 * 应用 Context 模拟「建点 → 导入改了偏好 → 进程被杀（没有 commit）→ 启动 recoverPending」，
 * 数据退回导入前、回滚点被消费且留下用户提示。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class BackupRollbackTest {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    /** 内置偏好名之一：导出/回滚列表固定包含它，不依赖 shared_prefs 目录里有文件。 */
    private val prefName = "zcode_ui_settings"

    // CI 冷启动时准备文件和加载类可能很慢。同步靠锁和 latch，超时只用于防止挂死。
    private val backupTimeoutSeconds = 90L

    private fun ExecutorService.stopAndAwait() {
        shutdownNow()
        assertTrue("备份测试线程未退出", awaitTermination(backupTimeoutSeconds, TimeUnit.SECONDS))
    }

    @Before
    fun clean() {
        PhoneControl.stopServer()
        BackupRollback.discard(ctx)
        BackupRollback.takeNotice(ctx)?.let { BackupRollback.ackNotice(ctx) }
        resetProcessCaches()
    }

    // Robolectric 在用例之间更换 Context / SharedPreferences，但不会重置应用的静态字段。
    // 冷启动时同样必须丢掉这两个对象，不能调用被测的回滚刷新逻辑来模拟重启。
    @After
    fun resetProcessCaches() {
        // 真实进程会被 exit；测试复用同一 JVM，模拟新进程以免污染后续用例。
        BackupTransaction::class.java
            .getDeclaredField("relaunchPending")
            .apply { isAccessible = true }
            .setBoolean(null, false)
        SettingsStore::class.java
            .getDeclaredField("instance")
            .apply { isAccessible = true }
            .set(null, null)
        Workspaces::class.java
            .getDeclaredField("cachedRoot")
            .apply { isAccessible = true }
            .set(null, null)
    }

    private fun setPref(
        name: String = prefName,
        key: String,
        value: String?,
    ) {
        val edit = ctx.getSharedPreferences(name, Context.MODE_PRIVATE).edit()
        if (value == null) edit.remove(key) else edit.putString(key, value)
        edit.commit()
    }

    private fun staged(
        vararg entries: Pair<String, String>,
        schema: Int = 3,
    ): DataBackup.StagedPackage {
        val file = File.createTempFile("backup-import-", ".zip", ctx.cacheDir)
        ZipOutputStream(file.outputStream()).use { zip ->
            for ((name, contents) in entries.toList() + ("manifest.json" to """{"app":"coda","schema":$schema}""")) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(contents.toByteArray())
                zip.closeEntry()
            }
        }
        return DataBackup.StagedPackage(file)
    }

    @Test
    fun `backup waits for actual child exit and aborts on timeout even when isRunning is false`() {
        val runtime = CoreRuntime(ctx)
        val exited = CountDownLatch(1)
        val waiting = CountDownLatch(1)
        val child = object : Process() {
            override fun destroy() = Unit
            override fun getOutputStream() = java.io.ByteArrayOutputStream()
            override fun getInputStream() = ByteArrayInputStream(byteArrayOf())
            override fun getErrorStream() = inputStream
            override fun isAlive() = exited.count != 0L
            override fun exitValue(): Int = if (isAlive) throw IllegalThreadStateException() else 0
            override fun waitFor(): Int {
                exited.await()
                return 0
            }
            override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
                if (timeout > 0L) waiting.countDown()
                return exited.await(timeout, unit)
            }
        }
        // 模拟 stopCore 已清掉 process、看门狗仍在等退出的窗口。
        CoreRuntime::class.java.getDeclaredField("dying").apply { isAccessible = true }.set(runtime, child)
        assertFalse(runtime.isRunning)
        assertThrows(IllegalStateException::class.java) {
            BackupTransaction.withActiveProcess { runtime.stopForBackup(0) }
        }
        val executor = Executors.newSingleThreadExecutor()
        try {
            val snapshot = executor.submit<Boolean> { BackupTransaction.tryRun { runtime.stopForBackup() } }
            assertTrue(waiting.await(5, TimeUnit.SECONDS))
            assertFalse(snapshot.isDone)
            exited.countDown()
            assertTrue(snapshot.get(5, TimeUnit.SECONDS))
        } finally {
            exited.countDown()
            executor.stopAndAwait()
        }
    }

    @Test
    fun `queued scheduler settlement drains before snapshot and late callbacks cannot reopen the database`() {
        var queued: (() -> Unit)? = null
        val settlement = File(ctx.filesDir, "settled")
        assertTrue(BackupTransaction.submitAutomation(enqueue = { queued = it; true }) { settlement.writeText("done") })
        try {
            assertThrows(IllegalStateException::class.java) {
                BackupTransaction.withActiveProcess { BackupTransaction.quiesceAutomation(0) }
            }
            val executor = Executors.newSingleThreadExecutor()
            try {
                val started = CountDownLatch(1)
                val snapshot = executor.submit<Boolean> {
                    BackupTransaction.tryRun {
                        started.countDown()
                        BackupTransaction.quiesceAutomation()
                        assertEquals("done", settlement.readText())
                        assertFalse(BackupTransaction.submitAutomation { error("不能重新打开数据库") })
                    }
                }
                assertTrue(started.await(5, TimeUnit.SECONDS))
                assertFalse(snapshot.isDone)
                checkNotNull(queued).invoke()
                queued = null
                assertTrue(snapshot.get(5, TimeUnit.SECONDS))
            } finally {
                executor.stopAndAwait()
            }
        } finally {
            queued?.invoke()
        }
        assertTrue(BackupTransaction.submitAutomation(enqueue = { it(); true }) {})
    }

    @Test
    fun `startup services read restored switches instead of transient enabled settings`() {
        val phone = ctx.getSharedPreferences("coda_phone_control", 0)
        assertTrue(phone.edit().putBoolean("enabled", false).commit())
        assertTrue(ctx.getSharedPreferences(prefName, 0).edit().putBoolean("web_ui_enabled", false).commit())
        assertTrue(BackupRollback.create(ctx, setOf(BackupCategory.PREFS)) is BackupRollback.Outcome.Created)
        assertTrue(phone.edit().putBoolean("enabled", true).commit())
        assertTrue(ctx.getSharedPreferences(prefName, 0).edit().putBoolean("web_ui_enabled", true).commit())
        resetProcessCaches()
        assertTrue(PhoneControl.isEnabled(ctx))
        assertTrue(SettingsStore.get(ctx).webUiEnabled)
        var checked = false
        BackupRollback.withRecoveredSettings(ctx) {
            checked = true
            assertFalse(PhoneControl.isEnabled(ctx))
            assertFalse(SettingsStore.get(ctx).webUiEnabled)
        }
        assertTrue(checked)
        assertFalse(BackupRollback.isPendingRetryable(ctx))
    }

    @Test
    fun `changing content provider is rejected before stop even when categories are unchanged`() {
        val uri = Uri.parse("content://backup/changing")
        fun serve(vararg entries: Pair<String, String>) {
            val bytes = staged(*entries).use { it.file.readBytes() }
            shadowOf(ctx.contentResolver).registerInputStream(uri, ByteArrayInputStream(bytes))
        }
        val settings = "prefs/$prefName.json" to "{}"
        serve(settings)
        val preview = checkNotNull(DataBackup.preview(ctx, uri))
        assertEquals(setOf(BackupCategory.PREFS), preview.categories)
        for (changed in listOf("files/extra" to "new", "prefs/extra.json" to "{}")) {
            serve(settings, changed)
            var rejected = false
            assertTrue(BackupImportFlow.tryImport(ctx, uri, { rejected = true }, preview) { error("不能停机") })
            assertTrue(rejected)
        }
        assertTrue(cachedImports().isEmpty())
        staged(settings).use { pkg ->
            val stable = Uri.fromFile(pkg.file)
            val confirmed = checkNotNull(DataBackup.preview(ctx, stable))
            var validated = false
            assertTrue(BackupImportFlow.tryImport(ctx, stable, { error(it) }, confirmed) { validated = true })
            assertTrue(validated)
        }
    }

    private val linuxMarker: Pair<String, String>
        get() = "files/linux/.installed" to ctx.assets.open("linux/version.txt").use { it.readBytes().decodeToString().trim() }

    @Test
    fun `failed Linux probes prevent export before truncation but not rollback or export without Linux`() {
        val linux = LinuxEnv(ctx)
        val shell = File(linux.rootfs, "bin/sh")
        var probes = 0
        val installed =
            linux.install({}, {
                shell.parentFile!!.mkdirs()
                shell.writeText("shell")
            }) {
                probes++
                false
            }
        assertFalse(installed)
        assertEquals(4, probes)
        val marker = File(linux.home, LinuxEnv.MARKER)
        assertFalse(marker.exists())
        val user = File(linux.rootfs, "user").apply { writeText("local") }
        val out = File(ctx.cacheDir, "export.zip").apply { writeText("previous backup") }
        val uri = Uri.fromFile(out)
        val error = assertThrows(IllegalStateException::class.java) { DataBackup.export(ctx, uri) }
        assertTrue(error.message.orEmpty().contains("Linux"))
        assertTrue(error.message.orEmpty().contains("取消勾选"))
        assertEquals("previous backup", out.readText())
        assertFalse(marker.exists())
        DataBackup.export(ctx, uri, BackupCategory.DEFAULT - BackupCategory.ROOTFS)
        BackupTransaction.withActiveProcess { DataBackup.stage(ctx, uri) }.use {
            assertNull(DataBackup.validateStaged(ctx, it))
            assertFalse(BackupCategory.ROOTFS in DataBackup.categoriesInStaged(it))
        }
        assertTrue(BackupRollback.create(ctx, setOf(BackupCategory.ROOTFS)) is BackupRollback.Outcome.Created)
        staged(linuxMarker, "files/linux/rootfs/user" to "overwritten").use { DataBackup.importStaged(ctx, it) }
        assertTrue(marker.isFile)
        assertEquals("overwritten", user.readText())
        assertTrue(BackupRollback.recoverPending(ctx))
        assertEquals("local", user.readText())
        assertFalse(marker.exists())
        assertTrue(linux.install({}, { error("must not extract twice") }) { true })
        DataBackup.export(ctx, uri)
        BackupTransaction.withActiveProcess { DataBackup.stage(ctx, uri) }.use {
            assertNull(DataBackup.validateStaged(ctx, it))
            assertTrue(BackupCategory.ROOTFS in DataBackup.categoriesInStaged(it))
        }
    }

    @Test
    fun `ordinary Linux export requires a bounded regular matching marker and packages the checked bytes`() {
        val linux = LinuxEnv(ctx)
        linux.home.mkdirs()
        val (name, version) = linuxMarker
        val marker = File(linux.home, LinuxEnv.MARKER)
        val other = File(linux.home, "other").apply { writeText(version) }
        val out = File(ctx.cacheDir, "export.zip").apply { writeText("keep") }
        val uri = Uri.fromFile(out)

        fun reject() {
            assertThrows(IllegalStateException::class.java) { DataBackup.export(ctx, uri, setOf(BackupCategory.ROOTFS)) }
            assertEquals("keep", out.readText())
        }
        for (text in listOf("", "old-$version", version + " ".repeat(4096))) {
            marker.writeText(text)
            reject()
        }
        marker.delete()
        Files.createSymbolicLink(marker.toPath(), other.toPath().fileName)
        reject()
        marker.delete()
        marker.writeText("$version\n")
        DataBackup.export(ctx, uri) { marker.writeText("changed") }
        ZipFile(out).use { assertEquals("$version\n", it.getInputStream(it.getEntry(name)).reader().readText()) }
        BackupTransaction.withActiveProcess { DataBackup.stage(ctx, uri) }.use { assertNull(DataBackup.validateStaged(ctx, it)) }
    }

    @Test
    fun `workspace recovery and its unfinished writes stay private across backups and restores`() {
        val dir = File(ctx.noBackupFilesDir, "workspace-recovery").apply { mkdirs() }
        val secret = "deleted-file-body-7d0b5e"
        val body = JSONObject().put("text", secret + "x".repeat(600_000)).toString()
        val active = File(dir, "${java.util.UUID.randomUUID()}.json").apply { writeText(body) }
        val temp = File.createTempFile("draft-", ".tmp", dir).apply { writeText(secret) }
        File(dir, "nested/body").apply {
            parentFile!!.mkdirs()
            writeText(secret)
        }
        val kept = File(ctx.noBackupFilesDir, "workspace-recovery-other").apply { writeText("allowed") }
        val category = setOf(BackupCategory.NO_BACKUP)
        val (sizes, totals) = DataBackup.scanTotals(ctx, category)
        assertEquals(kept.length(), sizes[BackupCategory.NO_BACKUP])
        assertEquals(kept.length(), totals.bytes)
        assertEquals(1, totals.entries)

        fun checkArchive(file: File) {
            ZipFile(file).use { zip ->
                assertEquals("allowed", zip.getInputStream(zip.getEntry("no-backup/${kept.name}")).reader().readText())
                for (entry in zip.entries()) {
                    assertFalse(entry.name.startsWith("no-backup/workspace-recovery/"))
                    assertFalse(entry.name.contains(temp.name))
                    assertFalse(zip.getInputStream(entry).use { it.readBytes().decodeToString() }.contains(secret))
                }
            }
        }
        val out = File(ctx.cacheDir, "export.zip")
        DataBackup.export(ctx, Uri.fromFile(out))
        checkArchive(out)
        DataBackup.export(ctx, Uri.fromFile(out), category)
        checkArchive(out)
        assertTrue(BackupRollback.create(ctx, category) is BackupRollback.Outcome.Created)
        checkArchive(File(ctx.noBackupFilesDir, "${BackupRollback.DIR_NAME}/rollback-point.zip"))
        kept.writeText("changed")
        assertTrue(BackupRollback.recoverPending(ctx))
        assertEquals("allowed", kept.readText())
        val path = "no-backup/workspace-recovery/${active.name}"
        staged(path to "stale", "no-backup/${kept.name}" to "restored").use {
            DataBackup.importStaged(ctx, it)
        }
        assertEquals("restored", kept.readText())
        // 另一活跃任务仍可读回原快照和正在原子写入的临时文件；不可通过清理磁盘来防泄漏。
        assertEquals(body, active.readText())
        assertEquals(secret, temp.readText())
        staged(path to "stale").use { assertTrue(DataBackup.categoriesInStaged(it).isEmpty()) }
        staged(BackupCategory.ENTRY_SYMLINKS to "$path\t../${kept.name}", "no-backup/${kept.name}" to "ok").use {
            assertNotNull(DataBackup.validateStaged(ctx, it))
        }
    }

    @Test
    fun `rootfs version mismatch is rejected before stopping writers and leaves the local snapshot intact`() {
        val linux = LinuxEnv(ctx)
        val sentinel =
            File(linux.rootfs, "root/keep.txt").apply {
                parentFile!!.mkdirs()
                writeText("local")
            }
        val marker = File(linux.home, ".installed").apply { writeText(linuxMarker.second) }
        val userFile = File(ctx.filesDir, "user.txt").apply { writeText("local user data") }
        val categories = setOf(BackupCategory.ROOTFS, BackupCategory.USER_FILES)
        assertTrue(BackupRollback.create(ctx, categories) is BackupRollback.Outcome.Created)
        val point = File(ctx.noBackupFilesDir, BackupRollback.DIR_NAME)

        fun snapshot() = point.walk().filter { it.isFile }.associate { it.relativeTo(point) to it.readBytes().toList() }

        val before = snapshot()
        staged(
            "files/user.txt" to "overwritten",
            "files/linux/rootfs/root/keep.txt" to "from backup",
            "files/linux/rootfs/root/imported.txt" to "from backup",
            "files/linux/.installed" to "old-${linuxMarker.second}",
        ).use { pkg ->
            val uri = Uri.fromFile(pkg.file)
            val preview = checkNotNull(DataBackup.preview(ctx, uri))
            assertEquals(categories, preview.categories)
            var reason: String? = null
            assertTrue(BackupImportFlow.tryImport(ctx, uri, { reason = it }, preview) { error("不兼容的 Linux 环境不能停机") })
            assertTrue(reason.orEmpty().contains("Linux"))
            assertThrows(IllegalStateException::class.java) { DataBackup.importStaged(ctx, pkg) }
        }
        assertEquals("local", sentinel.readText())
        assertFalse(File(linux.rootfs, "root/imported.txt").exists())
        assertEquals(linuxMarker.second, marker.readText())
        assertEquals("local user data", userFile.readText())
        assertEquals(before, snapshot())
        assertTrue(BackupRollback.isPendingRetryable(ctx))
    }

    @Test
    fun `rootfs missing malformed and symlink markers are rejected even with a valid local marker`() {
        val (path, version) = linuxMarker
        val linux = LinuxEnv(ctx)
        linux.home.mkdirs()
        File(linux.home, ".installed").writeText(version)
        val sentinel = "files/linux/rootfs/root/keep.txt" to "from backup"
        val variants =
            listOf(
                emptyList(),
                listOf(path to ""),
                listOf(path to " \n"),
                listOf(path to "$version\nother"),
                listOf(path to "$version\u0000"),
                listOf(path to version + " ".repeat(8192)),
                listOf("files/linux/version" to version, BackupCategory.ENTRY_SYMLINKS to "$path\tversion"),
            )
        for (entries in variants) {
            staged(sentinel, *entries.toTypedArray()).use { pkg ->
                assertNotNull(DataBackup.validateStaged(ctx, pkg))
                assertThrows(IllegalStateException::class.java) { DataBackup.importStaged(ctx, pkg) }
            }
        }
        assertFalse(File(linux.rootfs, "root/keep.txt").exists())
        assertEquals(version, File(linux.home, ".installed").readText())
    }

    @Test
    fun `rootfs import fails closed if the application version cannot be read`() {
        val noAssets =
            object : ContextWrapper(ctx) {
                override fun getAssets(): AssetManager = error("版本资产丢失")
            }
        staged(linuxMarker, "files/linux/rootfs/root/keep.txt" to "new").use { pkg ->
            assertNotNull(DataBackup.validateStaged(noAssets, pkg))
            assertThrows(IllegalStateException::class.java) { DataBackup.importStaged(noAssets, pkg) }
        }
        staged("files/user.txt" to "new").use { assertNull(DataBackup.validateStaged(noAssets, it)) }
    }

    @Test
    fun `rootfs matching the bundled Linux version remains usable after commit and restart`() {
        val (path, version) = linuxMarker
        staged(
            "files/linux/rootfs/root/keep.txt" to "from backup",
            "files/linux/bin/proot" to "bootstrap",
            path to "$version\n",
        ).use { pkg ->
            assertTrue(
                BackupImportFlow.tryImport(ctx, Uri.fromFile(pkg.file), { error(it) }) { staged ->
                    assertTrue(BackupRollback.create(ctx, setOf(BackupCategory.ROOTFS)) is BackupRollback.Outcome.Created)
                    assertEquals(3, DataBackup.importStaged(ctx, staged))
                    assertTrue(BackupRollback.commit(ctx))
                    BackupRollback.discard(ctx)
                },
            )
        }
        val linux = LinuxEnv(ctx)
        assertTrue(linux.ensureReady())
        assertEquals("from backup", File(linux.rootfs, "root/keep.txt").readText())
    }

    @Test
    fun `rootfs matching the asset version must not be replaced when only the bootstrap is missing`() {
        staged(linuxMarker, "files/linux/rootfs/root/keep.txt" to "from backup").use { pkg ->
            assertEquals(2, DataBackup.importStaged(ctx, pkg))
        }
        val linux = LinuxEnv(ctx)
        assertTrue(linux.ensureReady())
        assertTrue(File(linux.prootPath).isFile)
        assertEquals("from backup", File(linux.rootfs, "root/keep.txt").readText())
    }

    @Test
    fun `low import space rejects even a prefs first archive before writing anything`() {
        val lowSpace = object : ContextWrapper(ctx) {
            override fun getNoBackupFilesDir(): File = object : File(ctx.noBackupFilesDir.path) {
                override fun getUsableSpace(): Long = 1024
            }
        }
        setPref(key = "k", value = "before")
        staged(
            "prefs/$prefName.json" to """{"k":{"t":"s","v":"after"}}""",
            "files/too-large" to "x".repeat(2048),
        ).use { pkg ->
            assertTrue(pkg.file.length() < lowSpace.noBackupFilesDir.usableSpace)
            val outcome = BackupRollback.create(lowSpace, DataBackup.categoriesInStaged(pkg), DataBackup.declaredUncompressedBytes(pkg)!!)
            assertEquals(BackupRollback.SkipCause.IMPORT_SPACE, (outcome as BackupRollback.Outcome.Skipped).cause)
            assertNotNull(DataBackup.validateStaged(lowSpace, pkg))
            assertThrows(IllegalStateException::class.java) { DataBackup.importStaged(lowSpace, pkg) }
            assertFalse(File(ctx.filesDir, "too-large").exists())
            assertEquals("before", ctx.getSharedPreferences(prefName, 0).getString("k", null))
        }
    }

    @Test
    fun `link only categories appear in both previews but unversioned rootfs links cannot be imported`() {
        // 链接自身会创建父目录；不能把指向包外 target 的断链当作合法清单。
        val links = "files/linux/rootfs/bin/sh\t/bin/bash\ndatabases/alias\t."
        staged(BackupCategory.ENTRY_SYMLINKS to links).use { pkg ->
            val expected = setOf(BackupCategory.ROOTFS, BackupCategory.DATABASES)
            assertNotNull(DataBackup.validateStaged(ctx, pkg))
            assertEquals(expected, DataBackup.categoriesInStaged(pkg))
            assertEquals(expected, DataBackup.categoriesInStreaming(ctx, Uri.fromFile(pkg.file)))
        }
    }

    @Test
    fun `file modes cannot chmod a local Linux file omitted from a settings backup`() {
        val target = File(ctx.filesDir, "linux/rootfs/bin/tool").apply {
            parentFile!!.mkdirs()
            writeText("local")
            assertTrue(setExecutable(false, false))
        }
        val path = "files/linux/rootfs/bin/tool"
        val prefs = "prefs/$prefName.json" to "{}"
        val modes = BackupCategory.ENTRY_FILE_MODES to path
        setPref(key = "k", value = "before")
        val before = Files.getPosixFilePermissions(target.toPath())
        staged(prefs, modes).use { pkg ->
            assertNotNull(DataBackup.validateStaged(ctx, pkg))
            assertThrows(IllegalStateException::class.java) { DataBackup.importStaged(ctx, pkg) }
            assertEquals("before", ctx.getSharedPreferences(prefName, 0).getString("k", null))
            assertEquals(before, Files.getPosixFilePermissions(target.toPath()))
            val expected = setOf(BackupCategory.PREFS, BackupCategory.ROOTFS)
            assertEquals(expected, DataBackup.categoriesInStreaming(ctx, Uri.fromFile(pkg.file)))
            assertEquals(expected, DataBackup.categoriesInStaged(pkg))
        }
        staged(linuxMarker, modes, path to "new").use { pkg ->
            assertNull(DataBackup.validateStaged(ctx, pkg))
            assertEquals(setOf(BackupCategory.ROOTFS), DataBackup.categoriesInStaged(pkg))
            DataBackup.importStaged(ctx, pkg)
            assertEquals("new", target.readText())
            assertTrue(Files.isExecutable(target.toPath()))
        }
    }

    @Test
    fun `executable mode belongs to the temporary file before atomic replacement`() {
        val dir = Files.createTempDirectory(ctx.cacheDir.toPath(), "modes")
        val tool = Files.write(dir.resolve("tool"), byteArrayOf(1))
        ArchiveDirectory.open(dir) { archive ->
            archive.writeAtomically(tool, executable = true) { out ->
                out.write(2)
                val temp = Files.newDirectoryStream(dir).use { files -> files.single { it != tool } }
                assertTrue(Files.isExecutable(temp))
                assertFalse(Files.isExecutable(tool))
            }
        }
        assertTrue(Files.isExecutable(tool))
        assertArrayEquals(byteArrayOf(2), Files.readAllBytes(tool))
    }

    @Test
    fun `newline paths cannot be exported or published as rollback points`() {
        val selected = setOf(BackupCategory.USER_FILES)
        val zip = File(ctx.cacheDir, "backup.zip").apply { writeText("keep") }
        for (separator in listOf("\n", "\r", "\r\n")) {
            val tool = File(ctx.filesDir, "tool${separator}name")
            tool.writeText("script")
            assertTrue(tool.setExecutable(true))
            assertTrue(BackupRollback.create(ctx, selected) is BackupRollback.Outcome.Skipped)
            assertFalse(BackupRollback.isPendingRetryable(ctx))
            assertThrows(IllegalStateException::class.java) { DataBackup.export(ctx, Uri.fromFile(zip), selected) }
            assertEquals("keep", zip.readText())
            assertTrue(DataBackup.categorySizes(ctx).getValue(BackupCategory.USER_FILES) >= tool.length())
            assertTrue(tool.delete())
        }
    }

    @Test
    fun `rollback rechecks file names added after its size scan`() {
        val late = File(ctx.filesDir, "late\ntool")
        val selected = setOf(BackupCategory.PREFS, BackupCategory.USER_FILES)
        val result =
            BackupRollback.create(ctx, selected) { progress ->
                if (progress.entry.startsWith(BackupCategory.PREFS_PREFIX)) late.writeText("new")
            }
        assertTrue(late.isFile)
        assertTrue(result is BackupRollback.Outcome.Skipped)
        assertFalse(BackupRollback.isPendingRetryable(ctx))
    }

    @Test
    fun `provider rename failure fails import and keeps the rollback point until a successful retry`() {
        val target = ProviderStore.metaFileFor(ctx).apply { writeText("""{"providers":{"before":{}}}""") }
        assertTrue(BackupRollback.create(ctx, setOf(BackupCategory.PROVIDERS)) is BackupRollback.Outcome.Created)
        // 目录作为目标可以在 root 下稳定地让 rename 失败，不依赖文件权限。
        assertTrue(target.delete())
        assertTrue(target.mkdir())
        staged(BackupCategory.ENTRY_PROVIDER_META to """{"providers":{}}""").use {
            assertThrows(IllegalStateException::class.java) { DataBackup.importStaged(ctx, it) }
        }
        assertTrue(BackupRollback.restore(ctx).isFailure)
        BackupRollback.withRecoveredSettings(ctx) { error("恢复失败时不能启动服务") }
        assertFalse(BackupRollback.recoverPending(ctx))
        assertTrue(BackupRollback.isPendingRetryable(ctx))
        assertTrue(target.delete())
        assertTrue(BackupRollback.recoverPending(ctx))
        assertEquals("""{"providers":{"before":{}}}""", target.readText())
        assertFalse(BackupRollback.isPendingRetryable(ctx))
    }

    @Test
    fun `provider temp write failure cannot be reported as success`() {
        val parent = ProviderStore.fileFor(ctx).parentFile!!
        assertTrue(parent.delete())
        parent.writeText("not a directory")
        staged(BackupCategory.ENTRY_ASR_PROVIDERS to """{"providers":[]}""").use {
            assertThrows(IllegalStateException::class.java) { DataBackup.importStaged(ctx, it) }
        }
        assertEquals("not a directory", parent.readText())
    }

    @Test
    fun `invalid provider or preference is rejected before stopping writers or clearing any data`() {
        val original = ProviderStore.fileFor(ctx).apply { writeText("original") }
        setPref(key = "old", value = "keep")
        val invalid = listOf(
            BackupCategory.ENTRY_PROVIDER_CONFIG to "{",
            BackupCategory.ENTRY_PROVIDER_CONFIG to """{"schemaVersion":1,"config":{}}""",
            BackupCategory.ENTRY_PROVIDER_META to """{"providers":[]}""",
            BackupCategory.ENTRY_ASR_PROVIDERS to """{"providers":[null]}""",
            "prefs/$prefName.json" to "{",
            "prefs/$prefName.json" to """{"k":true}""",
            "prefs/$prefName.json" to """{"k":{"t":"unknown","v":1}}""",
            "prefs/$prefName.json" to """{"k":{"t":"b","v":"true"}}""",
            "prefs/$prefName.json" to """{"k":{"t":"i","v":2147483648}}""",
            "prefs/$prefName.json" to """{"k":{"t":"l","v":1.5}}""",
            "prefs/$prefName.json" to """{"k":{"t":"f","v":1e100}}""",
            "prefs/$prefName.json" to """{"k":{"t":"s","v":null}}""",
            "prefs/$prefName.json" to """{"k":{"t":"set","v":["valid",123]}}""",
        )
        for (bad in invalid) {
            staged("files/first.txt" to "new", bad).use { pkg ->
                var rejected = false
                assertTrue(BackupImportFlow.tryImport(ctx, Uri.fromFile(pkg.file), { rejected = true }) { error("停机: $bad") })
                assertTrue("$bad", rejected)
                assertTrue(runCatching { DataBackup.importStaged(ctx, pkg) }.isFailure)
            }
            assertFalse(File(ctx.filesDir, "first.txt").exists())
            assertEquals("original", original.readText())
            assertEquals("keep", ctx.getSharedPreferences(prefName, 0).getString("old", null))
        }
    }

    @Test
    fun `invalid kernel provider shapes fail before writer stop and leave data and rollback point unchanged`() {
        val provider = ProviderStore.Provider("test", "test", "openai-chat-completions", "https://example.org", "secret", mutableListOf("m"))
        assertTrue(ProviderStore.save(ctx, listOf(provider)))
        val file = ProviderStore.fileFor(ctx)
        val original = file.readText()
        val first = File(ctx.filesDir, "first.txt").apply { writeText("before") }
        assertTrue(BackupRollback.create(ctx, setOf(BackupCategory.PROVIDERS)) is BackupRollback.Outcome.Created)
        val point = File(ctx.noBackupFilesDir, "${BackupRollback.DIR_NAME}/rollback-point.zip")
        val snapshot = point.readBytes()
        fun JSONObject.option(name: String) = getJSONObject("modelConfigRules").getJSONArray("providerModelRules")
            .getJSONObject(0).getJSONObject("config").getJSONObject("optionSpecs").getJSONObject(name)
        val changes = listOf<(JSONObject) -> Unit>(
            { it.put("modelConfigRules", JSONObject()) },
            { it.getJSONObject("modelConfigRules").remove("providerModelRules") },
            { it.getJSONObject("modelConfigRules").put("manualProviderModelRules", false) },
            { it.put("providerOrder", JSONObject.NULL) },
            { it.put("providerOrder", JSONObject()) },
            { it.put("providerOrder", JSONArray().put(7)) },
            { it.getJSONObject("providerConfigRules").getJSONArray("providerRules").apply { put(getJSONObject(0)) } },
            { it.getJSONObject("providerConfigRules").getJSONArray("providerRules").getJSONObject(0).put("enabled", "yes") },
            { it.getJSONObject("providerConfigRules").getJSONArray("providerRules").getJSONObject(0).getJSONObject("config").put("api", true) },
            { it.getJSONObject("modelConfigRules").getJSONArray("providerModelRules").getJSONObject(0).remove("modelId") },
            { it.getJSONObject("modelConfigRules").getJSONArray("providerModelRules").getJSONObject(0).put("config", JSONArray()) },
            { it.getJSONObject("modelConfigRules").getJSONArray("providerModelRules").getJSONObject(0).getJSONObject("config").put("enabled", 1) },
            { it.option("reasoningLevel").put("map", "{") },
            { it.option("maxOutputTokens").put("map", "{'max_tokens': maxOutputTokens + }") },
            { it.getJSONObject("modelConfigRules").getJSONArray("manualProviderModelRules").put(JSONObject()) },
        )
        changes.forEachIndexed { index, change ->
            val root = JSONObject(original)
            change(root.getJSONObject("config"))
            staged("files/first.txt" to "after", BackupCategory.ENTRY_PROVIDER_CONFIG to root.toString()).use { pkg ->
                var rejected = false
                assertTrue(BackupImportFlow.tryImport(ctx, Uri.fromFile(pkg.file), { rejected = true }) { error("停机: $index") })
                assertTrue("case $index", rejected)
                assertThrows(IllegalStateException::class.java) { DataBackup.importStaged(ctx, pkg) }
            }
            assertEquals("before", first.readText())
            assertEquals(original, file.readText())
            assertTrue(BackupRollback.isPendingRetryable(ctx))
            assertArrayEquals(snapshot, point.readBytes())
        }
    }

    @Test
    fun `sparse personal overrides and complete manual models are valid but cannot share a model identity`() {
        val payload = JSONObject(
            """{
                "schemaVersion":1,
                "config":{
                    "providerOrder":["p"],
                    "defaultModelSelection":{"providerId":"p","modelId":"manual"},
                    "providerConfigRules":{"providerRules":[{"providerId":"p","config":{"access":null}}]},
                    "modelConfigRules":{
                        "providerModelRules":[{"providerId":"p","modelId":"smart","config":{"enabled":null}}],
                        "manualProviderModelRules":[{"providerId":"p","modelId":"manual","config":{
                            "properties":{
                                "contextWindow":1024,
                                "inputFormat":{"supportsImage":true,"supportsVideo":false,"supportsPdf":false},
                                "supportsJsonSchemaOutput":true,"supportsNativeWebSearch":false,"supportsMidConversationSystem":false
                            },
                            "optionSpecs":{"reasoningLevel":{"values":["disabled"],"map":"{}"},"maxOutputTokens":{"max":512}}
                        }}]
                    }
                }
            }""",
        )
        val name = BackupCategory.ENTRY_PROVIDER_CONFIG
        ProviderStore.validateRestore(name, payload)
        val manual = payload.getJSONObject("config").getJSONObject("modelConfigRules").getJSONArray("manualProviderModelRules").getJSONObject(0)
        manual.put("modelId", "smart")
        assertThrows(IllegalStateException::class.java) { ProviderStore.validateRestore(name, payload) }
        manual.put("modelId", "manual").getJSONObject("config").remove("properties")
        assertThrows(IllegalStateException::class.java) { ProviderStore.validateRestore(name, payload) }
    }

    @Test
    fun `selected providers and prompts and all supported preference types still round trip`() {
        val provider = ProviderStore.Provider("test", "test", "openai-chat-completions", "https://example.org", "secret", mutableListOf("m"))
        val asr = provider.copy(id = "speech", kind = ProviderStore.ProviderKind.ASR)
        assertTrue(ProviderStore.save(ctx, listOf(provider, asr)))
        val files = listOf(ProviderStore.fileFor(ctx), ProviderStore.metaFileFor(ctx), ProviderStore.asrFileFor(ctx))
        val original = files.associateWith { it.readText() }
        val prompt = AgentPrompt.globalFile(ctx).apply {
            parentFile!!.mkdirs()
            writeText("saved prompt")
        }
        val prefs = ctx.getSharedPreferences(prefName, 0)
        assertTrue(
            prefs.edit().putString("s", "text").putInt("i", Int.MIN_VALUE).putLong("l", Long.MAX_VALUE)
                .putBoolean("b", true).putFloat("f", 1.25f).putStringSet("set", setOf("one", "two")).commit(),
        )
        val values = prefs.all
        val exported = File(ctx.cacheDir, "selected.zip")
        val selected = setOf(BackupCategory.PROVIDERS, BackupCategory.PROMPTS, BackupCategory.PREFS)
        DataBackup.export(ctx, Uri.fromFile(exported), selected)
        files.forEach { it.writeText("changed") }
        prompt.writeText("changed")
        assertTrue(prefs.edit().clear().commit())
        DataBackup.StagedPackage(exported).use {
            assertEquals(selected, DataBackup.categoriesInStaged(it))
            assertNull(DataBackup.validateStaged(ctx, it))
            DataBackup.importStaged(ctx, it)
        }
        assertEquals(values, prefs.all)
        assertEquals("saved prompt", prompt.readText())
        original.forEach { (file, expected) -> assertEquals(expected, file.readText()) }
    }

    @Test
    fun `malformed local providers never publish a rollback point which cannot pass restore preflight`() {
        ProviderStore.fileFor(ctx).writeText("{}")
        assertTrue(BackupRollback.create(ctx, setOf(BackupCategory.PROVIDERS)) is BackupRollback.Outcome.Skipped)
        assertFalse(BackupRollback.isPendingRetryable(ctx))
    }

    @Test
    fun `metadata paths cannot overwrite dedicated providers and prompts`() {
        val prompt = AgentPrompt.globalFile(ctx).apply {
            parentFile!!.mkdirs()
            writeText("untouched")
        }
        val path = "files/${prompt.relativeTo(ctx.filesDir).path}"
        for (entry in listOf(BackupCategory.ENTRY_SYMLINKS to "$path\tother", BackupCategory.ENTRY_FILE_MODES to path)) {
            staged("files/first" to "new", entry).use {
                assertNotNull(DataBackup.validateStaged(ctx, it))
                assertThrows(IllegalStateException::class.java) { DataBackup.importStaged(ctx, it) }
            }
        }
        assertFalse(File(ctx.filesDir, "first").exists())
        assertEquals("untouched", prompt.readText())
    }

    @Test
    fun `user files round trip excludes providers model secrets and private prompts even through legacy aliases`() {
        val workspace = File(ctx.filesDir, "my-workspace").apply { mkdirs() }
        Workspaces.select(ctx, workspace.absolutePath)
        val privateFiles = listOf(
            ProviderStore.fileFor(ctx), ProviderStore.metaFileFor(ctx), ProviderStore.asrFileFor(ctx),
            File(ProviderStore.fileFor(ctx).path + ".corrupt"),
            File(ctx.filesDir, "coda-bot-kernel/config/model_config.toml"),
            AgentPrompt.globalFile(ctx), AgentPrompt.workspaceFile(ctx),
        )
        privateFiles.forEach { it.parentFile!!.mkdirs(); it.writeText("sentinel-secret") }
        val ordinary = File(ctx.filesDir, "ordinary.txt").apply { writeText("before") }
        val exported = File(ctx.cacheDir, "user.zip")
        DataBackup.export(ctx, Uri.fromFile(exported), setOf(BackupCategory.USER_FILES))
        ZipFile(exported).use { zip ->
            for (entry in zip.entries()) {
                assertFalse(entry.name, zip.getInputStream(entry).bufferedReader().use { it.readText() }.contains("sentinel-secret"))
            }
        }
        privateFiles.forEach { it.writeText("untouched") }
        ordinary.writeText("after")
        DataBackup.StagedPackage(exported).use { DataBackup.importStaged(ctx, it) }
        assertEquals("before", ordinary.readText())
        val legacy = privateFiles.map { "files/${it.relativeTo(ctx.filesDir).path}" to "overwrite" }
        staged("files/ordinary.txt" to "legacy", *legacy.toTypedArray()).use { DataBackup.importStaged(ctx, it) }
        assertEquals("legacy", ordinary.readText())
        privateFiles.forEach { assertEquals(it.path, "untouched", it.readText()) }
    }

    @Test
    fun `user files exclude phone control and shared credentials and config temps but keep unrelated MCP files`() {
        val config = PhoneControl.configFile(ctx)
        config.parentFile!!.mkdirs()
        config.writeText("""{"mcp":{"servers":{"other":{"url":"local-only"}}}}""")
        val prefs = ctx.getSharedPreferences("coda_phone_control", 0)
        assertTrue(prefs.edit().putString("token", "phone-marker").putBoolean("enabled", true).commit())
        assertTrue(PhoneControl.syncMcpConfig(ctx, true))
        val original = config.readText()
        assertTrue(original.contains("Bearer phone-marker"))
        val v2 = ProviderStore.fileFor(ctx).parentFile
        val copies = listOf(
            config, File("${config.path}.corrupt-123"), File("${config.path}.coda-123.tmp"),
            File(config.parentFile, ".config.json.123.456.abc.tmp"),
            File(v2, "credentials.json"), File(v2, ".credentials.json"),
            File(v2, "credentials.json.corrupt-123.bak"), File(v2, ".credentials.json.123.456.abc.tmp"),
            File(v2, ".provider_config.json.123.456.abc.tmp"),
        )
        copies.drop(1).forEach { it.writeText(original) }
        val paths = copies.map { "files/${it.relativeTo(ctx.filesDir).path}" }
        val ordinary = File(config.parentFile, "mcp.json").apply { writeText("local") }
        val ordinaryPath = "files/home/.zcode/cli/mcp.json"
        val exported = File(ctx.cacheDir, "user.zip")
        DataBackup.export(ctx, Uri.fromFile(exported), setOf(BackupCategory.USER_FILES))
        ZipFile(exported).use { zip ->
            assertNotNull(zip.getEntry(ordinaryPath))
            for (entry in zip.entries()) {
                assertFalse(entry.name, entry.name in paths)
                val text = zip.getInputStream(entry).bufferedReader().use { it.readText() }
                assertFalse(entry.name, text.contains("phone-marker") || text.contains("local-only"))
            }
        }
        val foreign = paths.map { it to original.replace("phone-marker", "foreign").replace("local-only", "foreign") }
        staged(ordinaryPath to "after", *foreign.toTypedArray()).use { pkg ->
            assertEquals(setOf(BackupCategory.USER_FILES), DataBackup.categoriesInStaged(pkg))
            assertEquals(1, DataBackup.importStaged(ctx, pkg))
        }
        assertEquals("after", ordinary.readText())
        assertEquals("phone-marker", PhoneControl.token(ctx))
        copies.forEach { assertEquals(it.path, original, it.readText()) }
    }

    @Test
    fun `sensitive settings round trip the active CLI config and rollback restores local MCP and auth`() {
        val prefs = ctx.getSharedPreferences("coda_phone_control", 0)
        val config = PhoneControl.configFile(ctx)
        config.parentFile!!.mkdirs()
        fun setConfig(marker: String): String {
            config.writeText("""{"mcp":{"servers":{"other":{"url":"$marker"}}},"hooks":{"other":[]}}""")
            assertTrue(prefs.edit().putString("token", marker).putBoolean("enabled", true).commit())
            assertTrue(PhoneControl.syncMcpConfig(ctx, true))
            return config.readText()
        }
        val exported = setConfig("exported")
        val settings = setOf(BackupCategory.PREFS)
        val zip = File(ctx.cacheDir, "settings.zip")
        DataBackup.export(ctx, Uri.fromFile(zip), settings)
        val local = setConfig("local")
        DataBackup.StagedPackage(zip).use { pkg ->
            assertEquals(settings, DataBackup.categoriesInStreaming(ctx, Uri.fromFile(zip)))
            assertEquals(settings, DataBackup.categoriesInStaged(pkg))
            assertTrue(BackupRollback.create(ctx, settings) is BackupRollback.Outcome.Created)
            DataBackup.importStaged(ctx, pkg)
        }
        assertEquals(exported, config.readText())
        assertEquals("exported", PhoneControl.token(ctx))
        assertTrue(BackupRollback.recoverPending(ctx))
        assertEquals(local, config.readText())
        assertEquals("local", PhoneControl.token(ctx))
    }

    @Test
    fun `legacy full import cannot start phone control with an unpaired token or replace local MCP settings`() {
        val phone = ctx.getSharedPreferences("coda_phone_control", 0)
        assertTrue(
            phone
                .edit()
                .putString("token", "local")
                .putBoolean("enabled", true)
                .commit(),
        )
        val config = PhoneControl.configFile(ctx)
        config.parentFile!!.mkdirs()
        config.writeText("""{"mcp":{"servers":{"other":{"url":"local"}}},"hooks":{"other":[]}}""")
        assertTrue(PhoneControl.syncMcpConfig(ctx, true))
        val original = config.readText()
        staged(
            "prefs/coda_phone_control.json" to """{"enabled":{"t":"b","v":true},"token":{"t":"s","v":"foreign"}}""",
            "files/home/.zcode/cli/config.json" to original.replace("local", "foreign"),
            "files/ordinary.txt" to "restored",
            schema = 2,
        ).use { pkg ->
            assertNull(DataBackup.validateStaged(ctx, pkg))
            assertTrue(BackupRollback.create(ctx, DataBackup.categoriesInStaged(pkg)) is BackupRollback.Outcome.Created)
            DataBackup.importStaged(ctx, pkg)
            assertTrue(BackupRollback.commit(ctx))
        }
        try {
            BackupRollback.withRecoveredSettings(ctx) { PhoneControl.startIfEnabled(ctx) }
            assertFalse(PhoneControl.isServerRunning())
            assertFalse(PhoneControl.isEnabled(ctx))
            assertFalse(phone.contains("token"))
            assertEquals(original, config.readText())
            assertEquals("restored", File(ctx.filesDir, "ordinary.txt").readText())
        } finally {
            PhoneControl.stopServer()
        }
    }

    @Test
    fun `old local rollback snapshot still restores the CLI config from its original user file path`() {
        val dir = File(ctx.noBackupFilesDir, BackupRollback.DIR_NAME).apply { mkdirs() }
        val original = """{"mcp":{"servers":{"other":{"url":"local"}}}}"""
        staged("files/home/.zcode/cli/config.json" to original).use { it.file.copyTo(File(dir, "rollback-point.zip")) }
        File(dir, "rollback-point.json").writeText("""{"categories":["user_files"],"boundedText":true}""")
        val config = PhoneControl.configFile(ctx)
        config.parentFile!!.mkdirs()
        config.writeText("{}")
        assertTrue(BackupRollback.recoverPending(ctx))
        assertEquals(original, config.readText())
    }

    @Test
    fun `中途退出后仅清理本次导入新建的文件并恢复原有文件`() {
        val original = File(ctx.filesDir, "existing.txt").apply { writeText("before") }
        val created =
            listOf(
                File(ctx.filesDir, "nested/new.txt"),
                File(ctx.filesDir, "linux/.installed"),
                File(ctx.filesDir, "linux/rootfs/new.txt"),
                File(ctx.filesDir.parentFile, "databases/new.db"),
                File(ctx.noBackupFilesDir, "new.txt"),
            )
        staged(
            "files/existing.txt" to "after",
            "files/nested/new.txt" to "new",
            linuxMarker,
            "files/linux/rootfs/new.txt" to "new",
            "databases/new.db" to "new",
            "no-backup/new.txt" to "new",
            "prefs/new_pref.json" to """{"k":{"t":"s","v":"new"}}""",
            // 中途原子替换目录失败，模拟写了一半就退出；不执行即时回滚或 commit。
            "files/nested" to "cannot replace directory",
            "files/not-reached.txt" to "unread",
        ).use { staged ->
            assertNull(DataBackup.validateStaged(ctx, staged))
            val point = BackupRollback.create(ctx, DataBackup.categoriesInStaged(staged))
            assertTrue(point is BackupRollback.Outcome.Created)
            assertTrue(runCatching { DataBackup.importStaged(ctx, staged) }.isFailure)
        }
        assertEquals("after", original.readText())
        assertTrue(created.all { it.isFile })
        // 同分类但不是本次导入写的文件不能被误删，哪怕条目在包中。
        val unrelated = File(ctx.filesDir, "not-reached.txt").apply { writeText("keep") }
        assertTrue(BackupRollback.recoverPending(ctx))
        assertEquals("before", original.readText())
        created.forEach { assertFalse("应清理 $it", it.exists()) }
        assertFalse("应清理本次导入新建的偏好", ctx.getSharedPreferences("new_pref", Context.MODE_PRIVATE).contains("k"))
        assertEquals("keep", unrelated.readText())
        assertFalse(BackupRollback.isPendingRetryable(ctx))
    }

    @Test
    fun `即时回滚也会清理新建的偏好与提示词`() {
        staged(
            "prefs/new_pref.json" to """{"k":{"t":"s","v":"new"}}""",
            BackupCategory.ENTRY_GLOBAL_PROMPT to "new prompt",
        ).use { staged ->
            val point = BackupRollback.create(ctx, DataBackup.categoriesInStaged(staged))
            assertTrue(point is BackupRollback.Outcome.Created)
            DataBackup.importStaged(ctx, staged)
        }
        assertTrue(ctx.getSharedPreferences("new_pref", Context.MODE_PRIVATE).contains("k"))
        assertTrue(AgentPrompt.globalFile(ctx).isFile)
        BackupRollback.restore(ctx).getOrThrow()
        assertFalse(ctx.getSharedPreferences("new_pref", Context.MODE_PRIVATE).contains("k"))
        assertFalse(AgentPrompt.globalFile(ctx).exists())
    }

    @Test
    fun `冷启动切到 B 后应清理 A 新建提示词并恢复 B 原文件`() = recoverWorkspaceSwitch(null)

    @Test
    fun `冷启动切到 B 后应恢复 A 旧提示词和 B 原文件`() = recoverWorkspaceSwitch("A original")

    private fun recoverWorkspaceSwitch(original: String?) {
        val a = File(ctx.filesDir, "workspace-A").apply { mkdirs() }
        val b = File(ctx.filesDir, "workspace-B").apply { mkdirs() }
        val promptA = File(a, "AGENTS.md")
        val promptB = File(b, "AGENTS.md").apply { writeText("B unrelated") }
        if (original != null) promptA.writeText(original)
        Workspaces.select(ctx, a.absolutePath)
        SettingsStore.get(ctx).themeMode = SettingsStore.MODE_LIGHT
        assertEquals(promptA, AgentPrompt.workspaceFile(ctx))
        val prefs =
            JSONObject()
                .put("workspace_root", JSONObject().put("t", "s").put("v", b.absolutePath))
                .put("theme_mode", JSONObject().put("t", "i").put("v", SettingsStore.MODE_DARK))
        staged(
            "prefs/$prefName.json" to prefs.toString(),
            BackupCategory.ENTRY_WORKSPACE_PROMPT to "imported",
            "files/workspace-B/AGENTS.md" to "B overwritten as a user file",
        ).use { pkg ->
            val point = BackupRollback.create(ctx, DataBackup.categoriesInStaged(pkg))
            assertTrue("$point", point is BackupRollback.Outcome.Created)
            assertEquals(3, DataBackup.importStaged(ctx, pkg))
        }
        assertEquals("imported", promptA.readText())
        assertEquals("B overwritten as a user file", promptB.readText())
        // 不 commit。模拟冷启动先按导入后的 prefs 构造 SettingsStore，并把 B 缓存在 Workspaces。
        resetProcessCaches()
        val settings = SettingsStore.get(ctx)
        assertEquals(SettingsStore.MODE_DARK, settings.themeMode)
        assertEquals(promptB, AgentPrompt.workspaceFile(ctx))

        assertTrue(BackupRollback.recoverPending(ctx))
        assertFalse(BackupRollback.isPendingRetryable(ctx))
        if (original == null) assertFalse(promptA.exists()) else assertEquals(original, promptA.readText())
        assertEquals("B unrelated", promptB.readText())
        assertEquals(a.absolutePath, ctx.getSharedPreferences(prefName, Context.MODE_PRIVATE).getString("workspace_root", null))
        assertEquals(a.absolutePath, settings.workspaceRoot)
        assertEquals(SettingsStore.MODE_LIGHT, settings.themeMode)
        assertEquals(promptA, AgentPrompt.workspaceFile(ctx))
    }

    @Test
    fun `旧点有工作区提示词但无原目录时停止自动恢复且保留整份点`() = legacyWorkspacePoint(hadPrompt = true)

    @Test
    fun `旧点只有工作区删除记录时也不能猜测路径或让先到的新导入覆盖它`() = legacyWorkspacePoint(hadPrompt = false)

    private fun legacyWorkspacePoint(hadPrompt: Boolean) {
        val a = File(ctx.cacheDir, "workspace-A").apply { mkdirs() }
        val b = File(ctx.cacheDir, "workspace-B").apply { mkdirs() }
        val promptA = File(a, "AGENTS.md")
        val promptB = File(b, "AGENTS.md").apply { writeText("B unrelated") }
        if (hadPrompt) promptA.writeText("A original")
        Workspaces.select(ctx, a.absolutePath)
        staged("files/new.txt" to "keep", BackupCategory.ENTRY_WORKSPACE_PROMPT to "imported").use {
            assertTrue(BackupRollback.create(ctx, DataBackup.categoriesInStaged(it)) is BackupRollback.Outcome.Created)
            DataBackup.importStaged(ctx, it)
        }
        // 升级前的元信息没有 workspaceRoot。工作区可能已在中断的导入中切换。
        val dir = File(ctx.noBackupFilesDir, BackupRollback.DIR_NAME)
        removeWorkspaceRoot(dir)
        val legacy =
            listOf("rollback-point.zip", "rollback-point.json", "rollback-created.bin")
                .associate { File(dir, it).let { file -> file to file.readBytes() } }
        Workspaces.select(ctx, b.absolutePath)
        assertFalse(BackupRollback.isPendingRetryable(ctx))
        assertTrue(BackupRollback.restore(ctx).isFailure)
        if (hadPrompt) {
            assertFalse(BackupRollback.recoverPending(ctx))
            assertFalse(BackupRollback.isPendingRetryable(ctx))
        }

        // 另一路从未启动核心，第一次 create 就要隔离旧点，而且新点的提交和清理不能影响旧点。
        staged("files/next.txt" to "next").use {
            assertTrue(BackupRollback.create(ctx, DataBackup.categoriesInStaged(it)) is BackupRollback.Outcome.Created)
            assertTrue(BackupRollback.isPendingRetryable(ctx))
            DataBackup.importStaged(ctx, it)
            assertTrue(BackupRollback.commit(ctx))
            BackupRollback.discard(ctx)
        }
        assertTrue(BackupRollback.takeNotice(ctx)!!.contains("未记录原工作区"))
        BackupRollback.ackNotice(ctx)
        assertFalse(BackupRollback.recoverPending(ctx))
        assertNull(BackupRollback.takeNotice(ctx))
        assertFalse(BackupRollback.isPendingRetryable(ctx))
        assertEquals("keep", File(ctx.filesDir, "new.txt").readText()) // 删除清单也不得提前执行
        assertEquals("imported", promptA.readText())
        assertEquals("B unrelated", promptB.readText())
        assertEquals("next", File(ctx.filesDir, "next.txt").readText())
        legacy.forEach { (file, bytes) -> assertArrayEquals(bytes, file.readBytes()) }

        val exported = File(ctx.cacheDir, "private.zip")
        DataBackup.export(ctx, Uri.fromFile(exported), setOf(BackupCategory.NO_BACKUP))
        ZipFile(exported).use { zip ->
            assertFalse(zip.entries().asSequence().any { it.name.contains(BackupRollback.DIR_NAME) })
        }
        staged("no-backup/${BackupRollback.DIR_NAME}/active/rollback-committed" to "1").use {
            assertNotNull(DataBackup.validateStaged(ctx, it))
        }
    }

    private fun removeWorkspaceRoot(dir: File) {
        val meta = File(dir, "rollback-point.json")
        meta.writeText(JSONObject(meta.readText()).apply { remove("workspaceRoot") }.toString())
    }

    @Test
    fun `只需恢复全局提示词的旧点继续自动恢复`() {
        Workspaces.select(ctx, File(ctx.cacheDir, "workspace").apply { mkdirs() }.absolutePath)
        val global =
            AgentPrompt.globalFile(ctx).apply {
                parentFile!!.mkdirs()
                writeText("original")
            }
        assertTrue(BackupRollback.create(ctx, setOf(BackupCategory.PROMPTS)) is BackupRollback.Outcome.Created)
        removeWorkspaceRoot(File(ctx.noBackupFilesDir, BackupRollback.DIR_NAME))
        global.writeText("changed")
        assertTrue(BackupRollback.isPendingRetryable(ctx))
        assertTrue(BackupRollback.recoverPending(ctx))
        assertEquals("original", global.readText())
    }

    @Test
    fun `旧点只有超限全局提示词时保留整份点但不拦启动和下次导入`() = oversizedLegacyPoint(startFirst = true)

    @Test
    fun `核心启动前的新导入也不会覆盖超限的旧回滚点`() = oversizedLegacyPoint(startFirst = false)

    @Test
    fun `旧版非提示词文本条目超限时也保留供人工恢复`() = oversizedLegacyPoint(startFirst = true, entry = BackupCategory.ENTRY_PROVIDER_CONFIG)

    @Test
    fun `malformed legacy provider JSON is preserved for manual recovery and never blocks startup`() =
        malformedLegacyProvider("{}", bounded = false)

    @Test
    fun `bounded legacy provider shape rejected by new validation also needs manual recovery`() =
        malformedLegacyProvider(
            """{"schemaVersion":1,"config":{"providerOrder":[],"providerConfigRules":{"providerRules":[]},"modelConfigRules":{}}}""",
            bounded = true,
        )

    private fun malformedLegacyProvider(payload: String, bounded: Boolean) {
        val dir = File(ctx.noBackupFilesDir, BackupRollback.DIR_NAME).apply { mkdirs() }
        val archive = File(dir, "rollback-point.zip")
        staged(BackupCategory.ENTRY_PROVIDER_CONFIG to payload).use { it.file.copyTo(archive) }
        val meta = File(dir, "rollback-point.json").apply {
            writeText("""{"categories":["providers"],"boundedText":$bounded}""")
        }
        val journal = File(dir, "rollback-created.bin")
        DataOutputStream(journal.outputStream()).use { it.writeUTF("files/keep.txt") }
        val before = listOf(archive, meta, journal).associateWith { it.readBytes() }
        val keep = File(ctx.filesDir, "keep.txt").apply { writeText("keep") }
        val current = ProviderStore.fileFor(ctx).apply { writeText("unchanged") }
        assertFalse(BackupRollback.isPendingRetryable(ctx))
        assertFalse(BackupRollback.recoverPending(ctx))
        assertFalse(BackupRollback.isPendingRetryable(ctx))
        assertTrue(BackupRollback.takeNotice(ctx)!!.contains("人工恢复"))
        assertTrue(BackupRollback.create(ctx, setOf(BackupCategory.PREFS)) is BackupRollback.Outcome.Created)
        BackupRollback.discard(ctx)
        assertEquals("keep", keep.readText())
        assertEquals("unchanged", current.readText())
        before.forEach { (file, bytes) -> assertArrayEquals(bytes, file.readBytes()) }
    }

    // f90f6c5e had bounded text and versioned provider validation, but no link policy marker.
    private fun legacyLinkMeta(dir: File): File =
        File(dir, "rollback-point.json").apply {
            writeText(
                JSONObject()
                    .put("categories", JSONArray(listOf("user_files", "rootfs")))
                    .put("boundedText", true)
                    .put("validatedProviders", true)
                    .put("validatedProvidersVersion", 1)
                    .toString(),
            )
        }

    @Test
    fun `legacy cross root link preserves entire point for manual recovery without blocking either startup`() {
        val dir = File(ctx.noBackupFilesDir, BackupRollback.DIR_NAME).apply { mkdirs() }
        val archive = File(dir, "rollback-point.zip")
        staged(
            linuxMarker,
            "files/linux/rootfs/lib/tool" to "guest file",
            "files/user.txt" to "before",
            BackupCategory.ENTRY_SYMLINKS to "files/shortcut\tlinux/rootfs",
        ).use { pkg ->
            assertNotNull(DataBackup.validateStaged(ctx, pkg))
            pkg.file.copyTo(archive)
        }
        val meta = legacyLinkMeta(dir)
        val journal = File(dir, "rollback-created.bin")
        DataOutputStream(journal.outputStream()).use { it.writeUTF("files/keep.txt") }
        val before = listOf(archive, meta, journal).associateWith { it.readBytes() }
        val keep = File(ctx.filesDir, "keep.txt").apply { writeText("keep") }
        val current = File(ctx.filesDir, "user.txt").apply { writeText("current") }

        repeat(2) {
            resetProcessCaches()
            assertFalse(BackupRollback.recoverPending(ctx))
            assertFalse(BackupRollback.isPendingRetryable(ctx))
            assertEquals("keep", keep.readText())
            assertEquals("current", current.readText())
            assertFalse(Files.isSymbolicLink(File(ctx.filesDir, "shortcut").toPath()))
        }
        assertTrue(BackupRollback.takeNotice(ctx)!!.contains("人工恢复"))
        assertTrue(BackupRollback.create(ctx, setOf(BackupCategory.USER_FILES)) is BackupRollback.Outcome.Created)
        val newMeta = JSONObject(File(dir, "active/rollback-point.json").readText())
        assertEquals(1, newMeta.getInt("linkPolicyVersion"))
        BackupRollback.discard(ctx)
        before.forEach { (file, bytes) -> assertArrayEquals(bytes, file.readBytes()) }
    }

    @Test
    fun `legacy link read failure and unjournaled local link are retryable not permanent policy errors`() {
        val dir = File(ctx.noBackupFilesDir, BackupRollback.DIR_NAME).apply { mkdirs() }
        val archive = File(dir, "rollback-point.zip").apply { writeText("unreadable zip") }
        legacyLinkMeta(dir)
        val created = File(ctx.filesDir, "created").apply { writeText("imported") }
        DataOutputStream(File(dir, "rollback-created.bin").outputStream()).use { it.writeUTF("files/created") }
        assertFalse(BackupRollback.recoverPending(ctx))
        assertTrue(BackupRollback.isPendingRetryable(ctx))

        val target = File(ctx.filesDir, "target").apply { writeText("current") }
        val x = File(ctx.filesDir, "x").toPath()
        Files.createSymbolicLink(x, File("target").toPath())
        staged("files/target" to "before", BackupCategory.ENTRY_SYMLINKS to "files/old\tx/../target").use { pkg ->
            assertNotNull(DataBackup.validateStaged(ctx, pkg))
            pkg.file.copyTo(archive, overwrite = true)
        }
        assertFalse(BackupRollback.recoverPending(ctx))
        assertTrue(BackupRollback.isPendingRetryable(ctx))
        assertTrue(Files.isSymbolicLink(x))
        assertEquals("imported", created.readText())
        assertEquals("current", target.readText())

        Files.delete(x)
        assertTrue(BackupRollback.recoverPending(ctx))
        assertFalse(created.exists())
        assertFalse(BackupRollback.isPendingRetryable(ctx))
        assertEquals("before", target.readText())
        assertEquals("x/../target", Files.readSymbolicLink(File(ctx.filesDir, "old").toPath()).toString())
    }

    @Test
    fun `legacy provider zip read failure is retryable and not mistaken for a schema error`() {
        val dir = File(ctx.noBackupFilesDir, BackupRollback.DIR_NAME).apply { mkdirs() }
        val archive = File(dir, "rollback-point.zip").apply { writeText("unreadable zip") }
        File(dir, "rollback-point.json").writeText("""{"categories":["providers"]}""")
        assertFalse(BackupRollback.recoverPending(ctx))
        assertTrue(BackupRollback.isPendingRetryable(ctx))
        val valid = """{"schemaVersion":1,"config":{"providerOrder":[],"providerConfigRules":{"providerRules":[]},"modelConfigRules":{"providerModelRules":[],"manualProviderModelRules":[]}}}"""
        staged(BackupCategory.ENTRY_PROVIDER_CONFIG to valid).use { it.file.copyTo(archive, overwrite = true) }
        assertTrue(BackupRollback.recoverPending(ctx))
        assertEquals(valid, ProviderStore.fileFor(ctx).readText())
    }

    private fun oversizedLegacyPoint(
        startFirst: Boolean,
        entry: String = BackupCategory.ENTRY_GLOBAL_PROMPT,
    ) {
        val workspace = File(ctx.cacheDir, "workspace").apply { mkdirs() }
        Workspaces.select(ctx, workspace.absolutePath)
        val unrelated = AgentPrompt.workspaceFile(ctx).apply { writeText("unrelated") }
        val global =
            AgentPrompt.globalFile(ctx).apply {
                parentFile!!.mkdirs()
                writeText("interrupted")
            }
        // 旧版写点时没有文本上限。直接还原它的磁盘格式，不借用新版建点逻辑。
        val dir = File(ctx.noBackupFilesDir, BackupRollback.DIR_NAME).apply { mkdirs() }
        val archive = File(dir, "rollback-point.zip")
        staged(entry to "é".repeat(4 * 1024 * 1024) + "!").use {
            assertNotNull(DataBackup.validateStaged(ctx, it))
            it.file.copyTo(archive)
        }
        val meta = File(dir, "rollback-point.json")
        meta.writeText("""{"categories":["${BackupCategory.of(entry)!!.key}"],"bytes":${archive.length()},"createdAt":1}""")
        val journal = File(dir, "rollback-created.bin")
        val keep = File(ctx.filesDir, "keep.txt").apply { writeText("keep") }
        DataOutputStream(journal.outputStream()).use { it.writeUTF("files/keep.txt") }
        val original = listOf(archive, meta, journal).associateWith { it.readBytes() }

        assertFalse(BackupRollback.isPendingRetryable(ctx))
        assertTrue(BackupRollback.restore(ctx).isFailure)
        assertFalse(BackupRollback.commit(ctx))
        BackupRollback.discard(ctx)
        if (startFirst) {
            assertFalse(BackupRollback.recoverPending(ctx))
            assertFalse(BackupRollback.isPendingRetryable(ctx))
        }
        assertEquals("interrupted", global.readText())
        staged(BackupCategory.ENTRY_GLOBAL_PROMPT to "next").use {
            assertTrue(BackupRollback.create(ctx, DataBackup.categoriesInStaged(it)) is BackupRollback.Outcome.Created)
            assertEquals(1, DataBackup.importStaged(ctx, it))
            assertTrue(BackupRollback.commit(ctx))
            BackupRollback.discard(ctx)
        }
        assertTrue(BackupRollback.takeNotice(ctx)!!.contains("文本条目过大"))
        BackupRollback.ackNotice(ctx)
        assertFalse(BackupRollback.recoverPending(ctx))
        assertFalse(BackupRollback.isPendingRetryable(ctx))
        assertNull(BackupRollback.takeNotice(ctx))
        assertEquals("next", global.readText())
        assertEquals("unrelated", unrelated.readText())
        assertEquals("keep", keep.readText())
        original.forEach { (file, bytes) -> assertArrayEquals(bytes, file.readBytes()) }
    }

    @Test
    fun `无法切换回滚目录时旧点不拦启动且不被后续清理误删`() {
        Workspaces.select(ctx, File(ctx.cacheDir, "workspace").apply { mkdirs() }.absolutePath)
        AgentPrompt.workspaceFile(ctx).writeText("original")
        val dir = File(ctx.noBackupFilesDir, BackupRollback.DIR_NAME)
        assertTrue(BackupRollback.create(ctx, setOf(BackupCategory.PROMPTS)) is BackupRollback.Outcome.Created)
        removeWorkspaceRoot(dir)
        File(dir, "active").writeText("blocked")
        assertFalse(BackupRollback.recoverPending(ctx))
        assertFalse(BackupRollback.isPendingRetryable(ctx))
        val skipped = BackupRollback.create(ctx, setOf(BackupCategory.PREFS)) as BackupRollback.Outcome.Skipped
        assertEquals(BackupRollback.SkipCause.OTHER, skipped.cause)
        assertFalse(BackupRollback.commit(ctx))
        BackupRollback.discard(ctx)
        assertTrue(File(dir, "rollback-point.zip").isFile)
        assertTrue(File(dir, "rollback-point.json").isFile)
        assertFalse(File(dir, "rollback-committed").exists())
    }

    @Test
    fun `回滚目标目录被换成链接时保留点且不能跟到另一工作区`() {
        val original = File(ctx.cacheDir, "original").apply { mkdirs() }
        val other = File(ctx.cacheDir, "other").apply { mkdirs() }
        Workspaces.select(ctx, original.absolutePath)
        File(original, "AGENTS.md").writeText("original")
        val unrelated = File(other, "AGENTS.md").apply { writeText("keep") }
        assertTrue(BackupRollback.create(ctx, setOf(BackupCategory.PROMPTS)) is BackupRollback.Outcome.Created)
        val moved = File(ctx.cacheDir, "moved")
        assertTrue(original.renameTo(moved))
        Files.createSymbolicLink(original.toPath(), other.toPath())
        assertFalse(BackupRollback.recoverPending(ctx))
        assertEquals("keep", unrelated.readText())
        assertTrue(BackupRollback.isPendingRetryable(ctx))
    }

    @Test
    fun `提示词替换失败不报导入成功且启动回滚失败可重试`() {
        val root = File(ctx.cacheDir, "workspace").apply { mkdirs() }
        Workspaces.select(ctx, root.absolutePath)
        val prompt = AgentPrompt.workspaceFile(ctx).apply { writeText("before") }
        assertTrue(BackupRollback.create(ctx, setOf(BackupCategory.PROMPTS)) is BackupRollback.Outcome.Created)
        // 不能用 chmod 模拟：测试可能以 root 运行。目录会使原子替换真实失败。
        assertTrue(prompt.delete())
        assertTrue(prompt.mkdir())
        val unrelated = File(prompt, "keep").apply { writeText("untouched") }
        staged(BackupCategory.ENTRY_WORKSPACE_PROMPT to "new").use {
            assertThrows(IllegalStateException::class.java) { DataBackup.importStaged(ctx, it) }
        }
        assertFalse(BackupRollback.recoverPending(ctx))
        assertTrue(BackupRollback.isPendingRetryable(ctx))
        assertEquals("untouched", unrelated.readText())
        assertTrue(prompt.deleteRecursively())
        assertTrue(BackupRollback.recoverPending(ctx))
        assertEquals("before", prompt.readText())
        assertFalse(BackupRollback.isPendingRetryable(ctx))
    }

    @Test
    fun `提示词 UTF8 恰好 8 MiB 可以导出导入和回滚`() {
        val exact = "é".repeat(4 * 1024 * 1024)
        val prompt =
            AgentPrompt.globalFile(ctx).apply {
                parentFile!!.mkdirs()
                writeText(exact)
            }
        val selected = setOf(BackupCategory.PROMPTS)
        val exported = File(ctx.cacheDir, "exact.zip")
        DataBackup.export(ctx, Uri.fromFile(exported), selected)
        prompt.writeText("changed")
        DataBackup.StagedPackage(exported).use {
            assertNull(DataBackup.validateStaged(ctx, it))
            assertEquals(1, DataBackup.importStaged(ctx, it))
        }
        assertEquals(exact, prompt.readText())
        val point = BackupRollback.create(ctx, selected)
        assertTrue("$point", point is BackupRollback.Outcome.Created)
        prompt.writeText("changed again")
        assertTrue(BackupRollback.recoverPending(ctx))
        assertEquals(exact, prompt.readText())
    }

    @Test
    fun `提示词 UTF8 超过 8 MiB 一个字节拒绝导出导入和发布回滚点`() {
        val over = "é".repeat(4 * 1024 * 1024) + "!"
        val prompt =
            AgentPrompt.globalFile(ctx).apply {
                parentFile!!.mkdirs()
                writeText(over)
            }
        val selected = setOf(BackupCategory.PROMPTS)
        assertThrows(IllegalStateException::class.java) {
            DataBackup.export(ctx, Uri.fromFile(File(ctx.cacheDir, "over.zip")), selected)
        }
        val point = BackupRollback.create(ctx, selected)
        assertTrue("$point", point is BackupRollback.Outcome.Skipped)
        assertTrue((point as BackupRollback.Outcome.Skipped).reason.contains("过大"))
        val dir = File(ctx.noBackupFilesDir, BackupRollback.DIR_NAME)
        assertFalse(File(dir, "rollback-point.zip").exists())
        assertFalse(File(dir, "rollback-point.json").exists())
        assertFalse(BackupRollback.isPendingRetryable(ctx))
        assertFalse(BackupRollback.recoverPending(ctx))
        prompt.writeText("keep")
        staged("files/first.txt" to "bad", BackupCategory.ENTRY_GLOBAL_PROMPT to over).use {
            assertNotNull(DataBackup.validateStaged(ctx, it))
            assertThrows(IllegalStateException::class.java) { DataBackup.importStaged(ctx, it) }
        }
        assertFalse(File(ctx.filesDir, "first.txt").exists())
        assertEquals("keep", prompt.readText())
    }

    @Test
    fun `导入写完第一份文件时导出回调重启核心不能消费活跃点或导出混合数据`() {
        val first = File(ctx.filesDir, "one.txt").apply { writeText("old1") }
        val second = File(ctx.filesDir, "two.txt").apply { writeText("old2") }
        val runtime = CoreRuntime(ctx)
        val workers = Executors.newFixedThreadPool(3)
        val exportWritten = CountDownLatch(1)
        val firstWritten = CountDownLatch(1)
        val resumeImport = CountDownLatch(1)
        val beforeCommit = CountDownLatch(1)
        val commit = CountDownLatch(1)
        try {
            // 导出文件已经写完，但其 UI 收尾/延迟重启恰好落在下一次导入的两次写入之间。
            val export =
                workers.submit {
                    check(
                        BackupTransaction.tryRun {
                            DataBackup.export(ctx, Uri.fromFile(File(ctx.cacheDir, "previous.zip")), setOf(BackupCategory.USER_FILES))
                        },
                    )
                    exportWritten.countDown()
                    check(firstWritten.await(backupTimeoutSeconds, TimeUnit.SECONDS))
                    runtime.start { _, _ -> }
                }
            assertTrue(exportWritten.await(backupTimeoutSeconds, TimeUnit.SECONDS))
            val importing =
                workers.submit<Boolean> {
                    BackupTransaction.tryRun {
                        staged("files/one.txt" to "new1", "files/two.txt" to "new2").use { pkg ->
                            check(BackupRollback.create(ctx, DataBackup.categoriesInStaged(pkg)) is BackupRollback.Outcome.Created)
                            DataBackup.importStaged(ctx, pkg) { p ->
                                if (p.entry == "files/one.txt") {
                                    firstWritten.countDown()
                                    check(resumeImport.await(backupTimeoutSeconds, TimeUnit.SECONDS))
                                }
                            }
                        }
                        beforeCommit.countDown()
                        check(commit.await(backupTimeoutSeconds, TimeUnit.SECONDS))
                        check(BackupRollback.commit(ctx))
                        BackupRollback.discard(ctx)
                    }
                }
            export.get(backupTimeoutSeconds, TimeUnit.SECONDS)
            awaitWaiters(1)
            assertTrue(runtime.isStarting)
            // 关掉进度卡后再次操作立即拒绝，不触发另一次停机；直接调用恢复也必须排队。
            assertFalse(BackupTransaction.tryRun { error("不应允许第二次备份") })
            val recovery = workers.submit<Boolean> { BackupRollback.recoverPending(ctx) }
            awaitWaiters(2)
            assertTrue(BackupRollback.isPendingRetryable(ctx))
            assertEquals("new1", first.readText())
            assertEquals("old2", second.readText())
            runtime.stopCore() // 等锁时仍可取消，解锁后不应拉起实际核心。
            resumeImport.countDown()
            assertTrue(beforeCommit.await(backupTimeoutSeconds, TimeUnit.SECONDS))
            assertFalse(recovery.isDone)
            assertTrue(BackupRollback.isPendingRetryable(ctx))
            commit.countDown()
            assertTrue(importing.get(backupTimeoutSeconds, TimeUnit.SECONDS))
            assertFalse(recovery.get(backupTimeoutSeconds, TimeUnit.SECONDS))
            assertFalse(BackupRollback.isPendingRetryable(ctx))
            assertEquals("new1", first.readText())
            assertEquals("new2", second.readText())
            assertTrue(runtime.logSnapshot().contains("等待备份期间核心已停止"))
        } finally {
            runtime.stopCore()
            resumeImport.countDown()
            commit.countDown()
            workers.stopAndAwait()
        }
    }

    @Test
    @LooperMode(LooperMode.Mode.PAUSED)
    fun `SettingsDetailActivity 导入收尾排队和 900ms 重启延时均拒绝新任务与已排队的核心启动`() {
        val runtime = CoreRuntime(ctx)
        val worker = Executors.newSingleThreadExecutor()
        val main = shadowOf(Looper.getMainLooper())
        var reported = false
        var relaunched = false
        val target = File(ctx.filesDir, "target.txt").apply { writeText("first") }
        val export = File(ctx.cacheDir, "export.zip").apply { writeText("untouched") }
        try {
            staged("files/target.txt" to "second").use { second ->
                val first =
                    worker.submit<Boolean> {
                        BackupTransaction.tryRun {
                            // 模拟失败后留给新进程的回滚点。核心已在等锁，不能在旧进程里提前消费。
                            check(BackupRollback.create(ctx, setOf(BackupCategory.USER_FILES)) is BackupRollback.Outcome.Created)
                            runtime.start { _, _ -> }
                            awaitWaiters(1)
                            SettingsDetailActivity.postBackupImportCompletion("导入失败", { relaunched = true }) {
                                reported = true
                            }
                        }
                    }
                assertTrue(first.get(backupTimeoutSeconds, TimeUnit.SECONDS))
                // 事务已解锁但主线程还没运行收尾，直接导入也必须在锁内复核。
                assertFalse(reported)
                assertThrows(IllegalStateException::class.java) { DataBackup.importStaged(ctx, second) }
                assertTrue(runtime.logSnapshot().contains("应用即将重启"))
                assertTrue(BackupRollback.isPendingRetryable(ctx))
                assertFalse(BackupTransaction.tryRun { error("不能停掉第二次运行环境") })

                main.idleFor(899, TimeUnit.MILLISECONDS)
                assertTrue(reported)
                assertFalse(relaunched)
                assertFalse(BackupTransaction.tryRun { DataBackup.importStaged(ctx, second) })
                assertFalse(BackupTransaction.tryRun { DataBackup.export(ctx, Uri.fromFile(export)) })
                assertThrows(IllegalStateException::class.java) { DataBackup.stage(ctx, Uri.fromFile(second.file)) }
                assertThrows(IllegalStateException::class.java) { DataBackup.export(ctx, Uri.fromFile(export)) }
                assertThrows(IllegalStateException::class.java) { BackupRollback.create(ctx, setOf(BackupCategory.PREFS)) }
                assertThrows(IllegalStateException::class.java) { BackupRollback.recoverPending(ctx) }
                assertTrue(BackupRollback.restore(ctx).isFailure)
                assertEquals("first", target.readText())
                assertEquals("untouched", export.readText())
                main.idleFor(1, TimeUnit.MILLISECONDS)
                assertTrue(relaunched)
            }
        } finally {
            runtime.stopCore()
            worker.stopAndAwait()
        }
    }

    private fun cachedImports() = ctx.cacheDir.listFiles()!!.filter { it.name.startsWith("backup-import-") && it.extension == "zip" }

    @Test
    @LooperMode(LooperMode.Mode.PAUSED)
    fun `两个慢导入只有第一个能暂存且其重启不会留下半包`() {
        val main = shadowOf(Looper.getMainLooper())
        val workers = Executors.newFixedThreadPool(2)
        val firstPaused = CountDownLatch(1)
        val secondPaused = CountDownLatch(1)
        val copy = CountDownLatch(1)
        val imported = CountDownLatch(1)
        val finish = CountDownLatch(1)
        var relaunched = false

        // 每个源写了前 32 字节后才阻塞，保证观察到已部分落盘的暂存文件。
        fun slowSource(
            name: String,
            paused: CountDownLatch,
        ): Uri {
            val uri = Uri.parse("content://backup/$name")
            val bytes = staged("files/target.txt" to name).use { it.file.readBytes() }
            shadowOf(ctx.contentResolver).registerInputStream(
                uri,
                object : ByteArrayInputStream(bytes) {
                    override fun read(
                        b: ByteArray,
                        off: Int,
                        len: Int,
                    ): Int {
                        if (pos == 0) return super.read(b, off, minOf(len, 32))
                        paused.countDown()
                        check(copy.await(backupTimeoutSeconds, TimeUnit.SECONDS))
                        return super.read(b, off, len)
                    }
                },
            )
            return uri
        }

        val first = slowSource("first", firstPaused)
        val second = slowSource("second", secondPaused)

        fun rejectSecond() {
            val attempt =
                workers.submit<Boolean> {
                    BackupImportFlow.tryImport(ctx, second, { error(it) }) { error("第二次导入不该停核心") }
                }
            assertFalse(attempt.get(10, TimeUnit.SECONDS))
            assertEquals(1L, secondPaused.count)
        }

        try {
            val active =
                workers.submit<Boolean> {
                    BackupImportFlow.tryImport(ctx, first, { error(it) }) { pkg ->
                        pkg.use { assertEquals(1, DataBackup.importStaged(ctx, it)) }
                        imported.countDown()
                        check(finish.await(backupTimeoutSeconds, TimeUnit.SECONDS))
                        SettingsDetailActivity.postBackupImportCompletion(null, { relaunched = true }) {}
                    }
                }
            assertTrue(firstPaused.await(backupTimeoutSeconds, TimeUnit.SECONDS))
            assertEquals(32L, cachedImports().single().length())
            rejectSecond()
            copy.countDown()
            assertTrue(imported.await(backupTimeoutSeconds, TimeUnit.SECONDS))
            rejectSecond() // 已写完、还没有设置重启标志时也不能开始复制
            finish.countDown()
            assertTrue(active.get(backupTimeoutSeconds, TimeUnit.SECONDS))
            main.idleFor(899, TimeUnit.MILLISECONDS)
            assertFalse(relaunched)
            rejectSecond()
            assertTrue(cachedImports().isEmpty())
            main.idleFor(1, TimeUnit.MILLISECONDS)
            assertTrue(relaunched)
            assertEquals("first", File(ctx.filesDir, "target.txt").readText())
            assertTrue(cachedImports().isEmpty())
        } finally {
            copy.countDown()
            finish.countDown()
            workers.stopAndAwait()
        }
    }

    @Test
    fun `预检失败不停核心且预检和导入早退都会清理暂存`() {
        val invalid = Uri.fromFile(File(ctx.cacheDir, "bad.zip").apply { writeText("invalid") })
        assertThrows(IllegalStateException::class.java) { DataBackup.stage(ctx, invalid).close() }
        var rejected = false
        assertTrue(BackupImportFlow.tryImport(ctx, invalid, { rejected = true }) { error("坏包不能停核心") })
        assertTrue(rejected)
        assertTrue(cachedImports().isEmpty())
        val valid = File(ctx.cacheDir, "valid.zip")
        staged("files/unused.txt" to "unused").use { it.file.copyTo(valid) }
        assertTrue(BackupImportFlow.tryImport(ctx, Uri.fromFile(valid), { error(it) }) { assertTrue(it.file.exists()) })
        assertTrue(cachedImports().isEmpty())
        assertFalse(File(ctx.filesDir, "unused.txt").exists())
    }

    // 等到运行线程确实停在锁上再放行，不用 sleep 猜调度顺序。
    private fun awaitWaiters(count: Int) {
        repeat(10_000) {
            if (BackupTransaction.gate.queueLength == count) return
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1))
        }
        assertEquals(count, BackupTransaction.gate.queueLength)
    }

    @Test
    fun `仅回滚点空间不足时跳过建点且导入仍可继续`() {
        File(ctx.filesDir, "existing.txt").writeText("x".repeat(2048))
        val limited = object : ContextWrapper(ctx) {
            override fun getNoBackupFilesDir(): File = object : File(ctx.noBackupFilesDir.path) {
                override fun getUsableSpace(): Long = 1024
            }
        }
        staged("files/new.txt" to "new").use { staged ->
            val point =
                BackupRollback.create(
                    limited,
                    DataBackup.categoriesInStaged(staged),
                    importBytes = DataBackup.declaredUncompressedBytes(staged)!!,
                )
            assertTrue(point is BackupRollback.Outcome.Skipped)
            assertEquals(BackupRollback.SkipCause.OTHER, (point as BackupRollback.Outcome.Skipped).cause)
            assertTrue(point.reason.contains("可用空间"))
            assertTrue(point.reason.contains("无法自动回滚"))
            assertFalse(BackupRollback.isPendingRetryable(ctx))
            assertEquals(1, DataBackup.importStaged(limited, staged))
        }
        assertFalse(BackupRollback.recoverPending(ctx))
        assertEquals("new", File(ctx.filesDir, "new.txt").readText())
    }

    @Test
    fun `导入中断后启动恢复把被覆盖的偏好设置退回导入前`() {
        setPref(key = "k", value = "v1")
        val outcome = BackupRollback.create(ctx, setOf(BackupCategory.PREFS))
        assertTrue("应建成回滚点，实际：$outcome", outcome is BackupRollback.Outcome.Created)
        assertTrue(BackupRollback.isPendingRetryable(ctx))

        // 模拟导入写入了新值并新建了键，随后进程被杀——没有 commit 标记。
        setPref(key = "k", value = "v2")
        setPref(key = "extra", value = "x")

        assertTrue(BackupRollback.recoverPending(ctx))
        val restored = ctx.getSharedPreferences(prefName, Context.MODE_PRIVATE)
        assertEquals("v1", restored.getString("k", null))
        assertNull("导入新建的键不在回滚点里，恢复后应消失", restored.getString("extra", null))
        assertFalse("回滚点已被消费", BackupRollback.isPendingRetryable(ctx))
        val notice = BackupRollback.takeNotice(ctx)
        assertNotNull("恢复后应留下用户提示", notice)
        assertTrue(notice!!.contains("自动恢复"))
    }

    @Test
    fun `已完成导入的 commit 标记让恢复只丢点不回滚`() {
        setPref(key = "k", value = "v1")
        assertTrue(BackupRollback.create(ctx, setOf(BackupCategory.PREFS)) is BackupRollback.Outcome.Created)
        setPref(key = "k", value = "v2")
        // 导入写完：先落完成标记；进程在 discard 之前被杀。
        assertTrue(BackupRollback.commit(ctx))

        assertFalse("已完成标记存在时不应回滚", BackupRollback.recoverPending(ctx))
        assertEquals("v2", ctx.getSharedPreferences(prefName, Context.MODE_PRIVATE).getString("k", null))
        assertFalse("回滚点应被丢弃", BackupRollback.isPendingRetryable(ctx))
        assertNull("丢弃已完成导入的点不应提示回滚", BackupRollback.takeNotice(ctx))
    }

    @Test
    fun `可重试的未消费回滚点会挡住再次建点`() {
        setPref(key = "k", value = "v1")
        assertTrue(BackupRollback.create(ctx, setOf(BackupCategory.PREFS)) is BackupRollback.Outcome.Created)

        val second = BackupRollback.create(ctx, setOf(BackupCategory.PREFS))
        assertTrue("旧点未消费时不能覆盖它：$second", second is BackupRollback.Outcome.Skipped)
        assertEquals(BackupRollback.SkipCause.PENDING_POINT, (second as BackupRollback.Outcome.Skipped).cause)
    }

    @Test
    fun `元信息不可读的残局保留文件但不自动恢复`() {
        setPref(key = "k", value = "v1")
        assertTrue(BackupRollback.create(ctx, setOf(BackupCategory.PREFS)) is BackupRollback.Outcome.Created)
        // 模拟写到一半：包还在、元信息没了。
        val meta = File(File(ctx.noBackupFilesDir, BackupRollback.DIR_NAME), "rollback-point.json")
        assertTrue(meta.isFile)
        assertTrue(meta.delete())

        assertFalse(BackupRollback.recoverPending(ctx))
        val notice = BackupRollback.takeNotice(ctx)
        assertNotNull(notice)
        assertTrue(notice!!.contains("回滚点信息不完整"))
        // 另一次导入不会被残局永久挡住：create 会先清掉不可用的残局再建新点。
        val again = BackupRollback.create(ctx, setOf(BackupCategory.PREFS))
        assertTrue("残局不应永久挡住建点：$again", again is BackupRollback.Outcome.Created)
    }

    @Test
    fun `没有回滚点时 restore 失败而不是静默`() {
        assertTrue(BackupRollback.restore(ctx).isFailure)
    }

    @Test
    fun `建回滚点的进度回调单调递增并收尾到 100`() {
        setPref(key = "k", value = "v1")
        val progress = mutableListOf<DataBackup.Progress>()
        val outcome = BackupRollback.create(ctx, setOf(BackupCategory.PREFS)) { p -> progress.add(p) }
        assertTrue("应建成回滚点，实际：$outcome", outcome is BackupRollback.Outcome.Created)
        assertTrue("应收到进度回调", progress.isNotEmpty())
        // 总量已知：否则界面只能显示不确定态，用户看不到「还剩多少」。
        assertTrue("每次回调都应带总量", progress.all { it.hasTotal })
        val fractions = progress.map { it.fraction }
        assertEquals("进度不应倒退", fractions.sorted(), fractions)
        val last = progress.last()
        assertEquals("收尾时条目数应到分母", last.entriesTotal, last.entriesDone)
        assertEquals("收尾应到 100%", 1f, last.fraction, 0f)
    }

    @Test
    fun `回滚（导入路径）的进度回调收尾到 100`() {
        setPref(key = "k", value = "v1")
        assertTrue(BackupRollback.create(ctx, setOf(BackupCategory.PREFS)) is BackupRollback.Outcome.Created)
        setPref(key = "k", value = "v2")
        val progress = mutableListOf<DataBackup.Progress>()
        val result = BackupRollback.restore(ctx) { p -> progress.add(p) }
        assertTrue("回滚应成功：${result.exceptionOrNull()?.message}", result.isSuccess)
        assertTrue("应收到进度回调", progress.isNotEmpty())
        assertTrue("每次回调都应带总量", progress.all { it.hasTotal })
        val fractions = progress.map { it.fraction }
        assertEquals("进度不应倒退", fractions.sorted(), fractions)
        val last = progress.last()
        assertEquals("收尾时条目数应到分母", last.entriesTotal, last.entriesDone)
        assertEquals("收尾应到 100%", 1f, last.fraction, 0f)
    }
}
