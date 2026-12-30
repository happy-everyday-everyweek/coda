package com.coda.mobileui.core

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PhoneBackupPairingTest {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun clean() {
        PhoneControl.stopServer()
        ctx.getSharedPreferences(PhoneControl.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        PhoneControl.configFile(ctx).delete()
    }

    @After
    fun cleanup() {
        PhoneControl.stopServer()
        ctx.getSharedPreferences(PhoneControl.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        PhoneControl.configFile(ctx).delete()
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
