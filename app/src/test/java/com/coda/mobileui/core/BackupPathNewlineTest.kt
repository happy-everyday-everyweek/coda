package com.coda.mobileui.core

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BackupPathNewlineTest {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    @Test
    fun `literal CR or LF in a file entry is rejected during preflight`() {
        val file = File.createTempFile("backup-path-newline-", ".zip", ctx.cacheDir)
        try {
            ZipOutputStream(file.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("files/a\nb"))
                zip.write("content".toByteArray())
                zip.closeEntry()
                zip.putNextEntry(ZipEntry(BackupCategory.ENTRY_MANIFEST))
                zip.write("{\"app\":\"coda\",\"schema\":3}".toByteArray())
                zip.closeEntry()
            }
            DataBackup.StagedPackage(file).use { pkg ->
                val reason = DataBackup.validateStaged(ctx, pkg)
                assertNotNull(reason)
                assertTrue(reason!!.contains("换行"))
            }
        } finally {
            file.delete()
        }
    }
}
