package com.coda.mobileui.core

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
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
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PhoneBackupPairingTest {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    @After
    fun clean() {
        BackupRollback.discard(ctx)
        BackupRollback.ackNotice(ctx)
        PhoneControl.stopServer()
        ctx
            .getSharedPreferences(PhoneControl.PREFS, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        PhoneControl.configFile(ctx).delete()
    }

    private fun startPairedPhone() {
        localPhone(cliConfig("local"))
        PhoneControl.startIfEnabled(ctx)
        assertTrue(PhoneControl.isServerRunning())
    }

    private fun assertRetryableStartup(context: Context = ctx) {
        val prefs = ctx.getSharedPreferences(PhoneControl.PREFS, Context.MODE_PRIVATE)
        val before = prefs.all
        val file = PhoneControl.configFile(ctx)
        val files = file.parentFile!!.listFiles()!!.associate { it.name to it.readText() }

        PhoneControl.startIfEnabled(context)

        assertFalse(PhoneControl.isServerRunning())
        assertEquals(before, prefs.all)
        assertEquals(files, file.parentFile!!.listFiles()!!.associate { it.name to it.readText() })
        assertTrue(PhoneControl.statusText(ctx).contains("重试"))
    }

    @Test
    fun `startup missing config stops service but keeps enabled pairing for retry`() {
        startPairedPhone()
        assertTrue(PhoneControl.configFile(ctx).delete())
        assertRetryableStartup()
        assertRetryableStartup()
        assertFalse(PhoneControl.configFile(ctx).exists())
    }

    @Test
    fun `startup config access exception stops service without invalidating pairing`() {
        startPairedPhone()
        val unavailable =
            object : ContextWrapper(ctx) {
                override fun getFilesDir(): File = throw IOException("storage unavailable")
            }
        assertRetryableStartup(unavailable)
        PhoneControl.startIfEnabled(ctx)
        assertTrue(PhoneControl.isServerRunning())
    }

    @Test
    fun `bad JSON is left untouched until the complete pair can be verified again`() {
        startPairedPhone()
        val file = PhoneControl.configFile(ctx)
        file.writeText("{not-json")
        assertRetryableStartup()
        file.writeText(cliConfig("local"))
        PhoneControl.startIfEnabled(ctx)
        assertTrue(PhoneControl.isServerRunning())
        assertFalse(PhoneControl.statusText(ctx).contains("重试"))
    }

    @Test
    fun `startup rechecks recovered config and removes only confirmed mismatch`() {
        startPairedPhone()
        val file = PhoneControl.configFile(ctx)
        file.writeText("")
        assertRetryableStartup()
        val mismatch = JSONObject(cliConfig("different")).put("other", 7)
        file.writeText(mismatch.toString())

        PhoneControl.startIfEnabled(ctx)

        assertFalse(PhoneControl.isEnabled(ctx))
        assertNull(ctx.getSharedPreferences(PhoneControl.PREFS, Context.MODE_PRIVATE).getString("token", null))
        assertFalse(PhoneControl.isServerRunning())
        val root = JSONObject(file.readText())
        assertFalse(root.getJSONObject("mcp").getJSONObject("servers").has("coda-mobile"))
        assertEquals(7, root.getInt("other"))
    }

    @Test
    fun `a matching token alone cannot keep a misconfigured listener running`() {
        startPairedPhone()
        PhoneControl.configFile(ctx).writeText(cliConfig("local").replace("/mcp", "/wrong"))
        PhoneControl.startIfEnabled(ctx)
        assertFalse(PhoneControl.isServerRunning())
        assertFalse(PhoneControl.isEnabled(ctx))
    }

    @Test
    fun `explicit disable racing retry cannot leave a listener running`() {
        localPhone(null)
        assertRetryableStartup()
        PhoneControl.configFile(ctx).writeText(cliConfig("local"))
        val reading = CountDownLatch(1)
        val release = CountDownLatch(1)
        val disabling = CountDownLatch(1)
        val watched =
            object : ContextWrapper(ctx) {
                override fun getFilesDir(): File {
                    reading.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                    return super.getFilesDir()
                }
            }
        val workers = Executors.newFixedThreadPool(2)
        try {
            val retry = workers.submit { PhoneControl.startIfEnabled(watched) }
            assertTrue(reading.await(5, TimeUnit.SECONDS))
            val disable =
                workers.submit<String?> {
                    disabling.countDown()
                    PhoneControl.applyEnabled(ctx, false)
                }
            assertTrue(disabling.await(5, TimeUnit.SECONDS))
            assertFalse(disable.isDone)
            release.countDown()
            retry.get(5, TimeUnit.SECONDS)
            assertNull(disable.get(5, TimeUnit.SECONDS))
            PhoneControl.startIfEnabled(ctx)
            assertFalse(PhoneControl.isEnabled(ctx))
            assertFalse(PhoneControl.isServerRunning())
            assertFalse(PhoneControl.configFile(ctx).readText().contains("coda-mobile"))
        } finally {
            release.countDown()
            workers.shutdownNow()
            assertTrue(workers.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test
    fun `enabled phone prefs with an empty CLI config are rejected`() {
        staged(
            phonePrefs("paired-token"),
            BackupCategory.ENTRY_CLI_CONFIG to "{}",
        ).use { pkg ->
            val reason = DataBackup.validateStaged(ctx, pkg)
            assertNotNull(reason)
            assertTrue(reason!!.contains("未配对"))
        }
    }

    @Test
    fun `mismatched coda-mobile authorization is rejected`() {
        staged(
            phonePrefs("paired-token"),
            BackupCategory.ENTRY_CLI_CONFIG to cliConfig("different-token"),
        ).use { pkg ->
            val reason = DataBackup.validateStaged(ctx, pkg)
            assertNotNull(reason)
            assertTrue(reason!!.contains("未配对"))
        }
    }

    @Test
    fun `matching coda-mobile authorization restores enabled phone control`() {
        val token = "paired-token"
        staged(
            phonePrefs(token),
            BackupCategory.ENTRY_CLI_CONFIG to cliConfig(token),
        ).use { pkg ->
            assertNull(DataBackup.validateStaged(ctx, pkg))
            DataBackup.importStaged(ctx, pkg)
        }
        assertTrue(PhoneControl.isEnabled(ctx))
        assertEquals(token, PhoneControl.token(ctx))
        assertTrue(PhoneControl.isPairedMcpConfig(org.json.JSONObject(PhoneControl.configFile(ctx).readText()), token))
        assertFalse(PhoneControl.isServerRunning())
    }

    private val settings = setOf(BackupCategory.PREFS)
    private val pointDir get() = File(ctx.noBackupFilesDir, BackupRollback.DIR_NAME)

    private fun localPhone(config: String?) {
        val prefs = ctx.getSharedPreferences(PhoneControl.PREFS, Context.MODE_PRIVATE)
        assertTrue(
            prefs
                .edit()
                .putBoolean("enabled", true)
                .putString("token", "local")
                .commit(),
        )
        val file = PhoneControl.configFile(ctx)
        file.parentFile!!.mkdirs()
        if (config == null) file.delete() else file.writeText(config)
    }

    @Test
    fun `export rejects enabled unpaired phone settings before truncating destination`() {
        val output = File(ctx.cacheDir, "settings.zip").apply { writeText("previous backup") }
        for (config in listOf("{}", cliConfig("different"), null)) {
            localPhone(config)
            val error =
                assertThrows(IllegalStateException::class.java) {
                    DataBackup.export(ctx, Uri.fromFile(output), settings)
                }
            assertTrue(error.message!!.contains("未配对"))
            assertEquals("previous backup", output.readText())
        }
        DataBackup.export(ctx, Uri.fromFile(output), setOf(BackupCategory.USER_FILES))
    }

    @Test
    fun `rollback cannot publish enabled phone settings with empty mismatched or missing config`() {
        for (config in listOf("{}", cliConfig("different"), null)) {
            localPhone(config)
            val outcome = BackupRollback.create(ctx, settings)
            assertTrue(outcome is BackupRollback.Outcome.Skipped)
            assertTrue((outcome as BackupRollback.Outcome.Skipped).reason.contains("未配对"))
            assertFalse(File(pointDir, "rollback-point.zip").exists())
            assertFalse(File(pointDir, "rollback-point.json").exists())
            assertFalse(BackupRollback.isPendingRetryable(ctx))
        }
    }

    private fun legacyPoint(config: String): File {
        pointDir.mkdirs()
        val archive = File(pointDir, "rollback-point.zip")
        staged(phonePrefs("old"), BackupCategory.ENTRY_CLI_CONFIG to config).use { it.file.copyTo(archive) }
        File(pointDir, "rollback-point.json").writeText(
            """{"categories":["prefs"],"boundedText":true,"validatedProviders":true,"validatedProvidersVersion":1}""",
        )
        return archive
    }

    @Test
    fun `legacy unpaired point is preserved for manual recovery without blocking startup or the next import`() {
        localPhone(cliConfig("local"))
        val archive = legacyPoint(cliConfig("different"))
        val snapshot = archive.readBytes()
        val journal = File(pointDir, "rollback-created.bin").apply { writeText("unchanged") }
        assertFalse(BackupRollback.isPendingRetryable(ctx))
        assertFalse(BackupRollback.recoverPending(ctx))
        assertFalse(BackupRollback.isPendingRetryable(ctx))
        assertTrue(BackupRollback.takeNotice(ctx)!!.contains("人工恢复"))
        assertEquals("local", PhoneControl.token(ctx))
        var started = false
        BackupRollback.withRecoveredSettings(ctx) { started = true }
        assertTrue(started)
        assertTrue(BackupRollback.create(ctx, settings) is BackupRollback.Outcome.Created)
        assertTrue(BackupRollback.recoverPending(ctx))
        assertArrayEquals(snapshot, archive.readBytes())
        assertEquals("unchanged", journal.readText())
    }

    @Test
    fun `an import arriving before startup preserves an older point with empty CLI config`() {
        val archive = legacyPoint("{}")
        val snapshot = archive.readBytes()
        assertTrue(BackupRollback.create(ctx, settings) is BackupRollback.Outcome.Created)
        assertTrue(BackupRollback.takeNotice(ctx)!!.contains("人工恢复"))
        assertTrue(BackupRollback.recoverPending(ctx))
        assertArrayEquals(snapshot, archive.readBytes())
    }

    @Test
    fun `a progress callback changing live config cannot invalidate a published pair`() {
        localPhone(cliConfig("local"))
        val output = File(ctx.cacheDir, "settings.zip")
        DataBackup.export(ctx, Uri.fromFile(output), settings) { PhoneControl.configFile(ctx).writeText("{}") }
        DataBackup.StagedPackage(output).use { pkg ->
            assertNull(DataBackup.validateStaged(ctx, pkg))
            DataBackup.importStaged(ctx, pkg)
        }
        assertEquals(cliConfig("local"), PhoneControl.configFile(ctx).readText())
    }

    @Test
    fun `legacy paired point remains retryable and restores both halves`() {
        legacyPoint(cliConfig("old"))
        assertTrue(BackupRollback.isPendingRetryable(ctx))
        assertTrue(BackupRollback.recoverPending(ctx))
        assertTrue(PhoneControl.isEnabled(ctx))
        assertEquals("old", PhoneControl.token(ctx))
        assertEquals(cliConfig("old"), PhoneControl.configFile(ctx).readText())
    }

    private fun phonePrefs(token: String): Pair<String, String> =
        "${BackupCategory.PREFS_PREFIX}${PhoneControl.PREFS}.json" to
            """{"enabled":{"t":"b","v":true},"token":{"t":"s","v":"$token"}}"""

    private fun cliConfig(token: String): String =
        """{"mcp":{"servers":{"coda-mobile":{"type":"http","url":"http://127.0.0.1:${PhoneControl.PORT}/mcp","enabled":true,"headers":{"Authorization":"Bearer $token"}}}}}"""

    private fun staged(vararg entries: Pair<String, String>): DataBackup.StagedPackage {
        val file = File.createTempFile("phone-backup-pairing-", ".zip", ctx.cacheDir)
        ZipOutputStream(file.outputStream()).use { zip ->
            for ((name, contents) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(contents.toByteArray())
                zip.closeEntry()
            }
            zip.putNextEntry(ZipEntry(BackupCategory.ENTRY_MANIFEST))
            zip.write("{\"app\":\"coda\",\"schema\":3}".toByteArray())
            zip.closeEntry()
        }
        return DataBackup.StagedPackage(file)
    }
}
