package com.coda.mobileui.core

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
class BackupSymlinkValidationTest {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun clean() {
        BackupRollback.discard(ctx)
    }

    @After
    fun tearDown() {
        BackupRollback.discard(ctx)
    }

    private fun stagedLinks(line: String): DataBackup.StagedPackage {
        val file = File.createTempFile("backup-symlink-validation-", ".zip", ctx.cacheDir)
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry(BackupCategory.ENTRY_SYMLINKS))
            zip.write(line.toByteArray())
            zip.putNextEntry(ZipEntry(BackupCategory.ENTRY_MANIFEST))
            zip.write("{\"app\":\"coda\",\"schema\":3}".toByteArray())
        }
        return DataBackup.StagedPackage(file)
    }

    @Test
    fun `rootfs symlink with literal newline target is rejected`() {
        stagedLinks("files/linux/rootfs/bin/tool\t/bin/a\nb").use { packageFile ->
            assertNotNull(DataBackup.validateStaged(ctx, packageFile))
        }
    }

    @Test
    fun `user files absolute symlink target is rejected`() {
        stagedLinks("files/user-link\t/usr/bin/python3").use { packageFile ->
            assertNotNull(DataBackup.validateStaged(ctx, packageFile))
        }
    }

    @Test
    fun `rootfs absolute bin sh symlink remains valid`() {
        stagedLinks("files/linux/rootfs/bin/sh\t/bin/sh").use { packageFile ->
            assertNull(DataBackup.validateStaged(ctx, packageFile))
        }
    }
}
