package com.coda.mobileui.core

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertFalse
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
class BackupRollbackMarkerVersionTest {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun clean() {
        BackupRollback.discard(ctx)
        BackupRollback.takeNotice(ctx)?.let { BackupRollback.ackNotice(ctx) }
    }

    @After
    fun tearDown() {
        BackupRollback.discard(ctx)
        BackupRollback.takeNotice(ctx)?.let { BackupRollback.ackNotice(ctx) }
    }

    @Test
    fun `legacy validated provider marker is checked and preserved for manual recovery`() {
        val dir = File(ctx.noBackupFilesDir, BackupRollback.DIR_NAME).apply { mkdirs() }
        val archive = File(dir, "rollback-point.zip")
        ZipOutputStream(archive.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry(BackupCategory.ENTRY_MANIFEST))
            zip.write("{\"app\":\"coda\",\"schema\":3}".toByteArray())
            zip.putNextEntry(ZipEntry(BackupCategory.ENTRY_PROVIDER_CONFIG))
            zip.write(unsafeProvider.toByteArray())
        }
        File(dir, "rollback-point.json").writeText(
            """{"categories":["providers"],"boundedText":true,"validatedProviders":true}""",
        )

        // A legacy boolean marker must not leave an invalid point in Pending forever.
        assertFalse(BackupRollback.recoverPending(ctx))
        assertFalse("invalid legacy point must not block startup retries", BackupRollback.isPendingRetryable(ctx))
        assertTrue("the original point remains available for manual recovery", archive.isFile)
        assertTrue(BackupRollback.takeNotice(ctx)!!.contains("人工恢复"))

        // Manual preservation moved the old slot aside; a later import can still publish a new point.
        assertTrue(BackupRollback.create(ctx, setOf(BackupCategory.PREFS)) is BackupRollback.Outcome.Created)
    }

    private val unsafeProvider =
        """{
        "schemaVersion":1,
        "config":{
            "providerOrder":["p"],
            "providerConfigRules":{"providerRules":[{"providerId":"p","config":{"access":null}}]},
            "modelConfigRules":{"manualProviderModelRules":[],"providerModelRules":[
                {"providerId":"p","modelId":"m","config":{
                    "properties":{"contextWindow":9007199254740992},
                    "optionSpecs":{"maxOutputTokens":{"max":512,"map":"{\\"n\\": maxOutputTokens}"}}
                }}
            ]}
        }
    }"""
}
