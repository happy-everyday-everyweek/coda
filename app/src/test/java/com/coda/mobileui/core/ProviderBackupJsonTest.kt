package com.coda.mobileui.core

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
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
class ProviderBackupJsonTest {
    private val fixture = """{"schemaVersion":1,"config":{
        "providerOrder":["p"],"providerConfigRules":{"providerRules":[
            {"providerId":"\u0070","enabled":true,"providerName":"example\/name","config":{"access":null}}
        ]},
        "modelConfigRules":{"manualProviderModelRules":[],"providerModelRules":[
            {"providerId":"p","modelId":"m","config":{
                "properties":{"contextWindow":9007199254740991},
                "optionSpecs":{"maxOutputTokens":{"max":5.12e+2,"map":"{\"n\": maxOutputTokens}"}}
            }}
        ]}
    }}"""

    // 直接把原始字节装进备份，避免 JSONObject 在预检前修正语法或覆盖重复键。
    private fun canStopRuntime(bytes: ByteArray): Boolean {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val file = File.createTempFile("provider-", ".zip", ctx.cacheDir)
        DataBackup.StagedPackage(file).use { staged ->
            ZipOutputStream(file.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry(BackupCategory.ENTRY_MANIFEST))
                zip.write("""{"app":"coda","schema":3}""".toByteArray())
                zip.putNextEntry(ZipEntry(BackupCategory.ENTRY_PROVIDER_CONFIG))
                zip.write(bytes)
            }
            val decision = BackupImportFlow.precheck(DataBackup.validateStaged(ctx, staged))
            return decision is BackupImportFlow.Precheck.CanStopRuntime
        }
    }

    @Test
    fun `strict provider config with valid escapes and safe numbers passes preflight`() {
        assertTrue(canStopRuntime(fixture.toByteArray()))
    }

    @Test
    fun `invalid JSON cannot reach writer shutdown`() {
        val invalid =
            listOf(
                "'modelId':'m'",
                "modelId:\"m\"",
                "\"modelId\":bare",
                "\"modelId\"=\"m\"",
                "\"modelId\":/*comment*/\"m\"",
                "\"modelId\":\"bad\\q\"",
                "\"modelId\":\"bad\tvalue\"",
            )
        for (replacement in invalid) {
            assertFalse(replacement, canStopRuntime(fixture.replace("\"modelId\":\"m\"", replacement).toByteArray()))
        }
        assertFalse(canStopRuntime(fixture.replace("[\"p\"]", "[\"p\",]").toByteArray()))
        assertFalse(canStopRuntime((fixture.dropLast(1) + ",}").toByteArray()))
        assertFalse(canStopRuntime((fixture + "\u0000").toByteArray()))
        assertFalse(canStopRuntime(("[".repeat(1000) + fixture + "]".repeat(1000)).toByteArray()))
        val malformedUtf8 = fixture.toByteArray().apply { this[fixture.indexOf("\"m\"") + 1] = 0xff.toByte() }
        assertFalse(canStopRuntime(malformedUtf8))
    }

    @Test
    fun `duplicate keys including escaped spellings cannot reach writer shutdown`() {
        for (key in listOf("modelId", "model\\u0049d")) {
            val duplicate = fixture.replace("\"modelId\"", "\"$key\":\"another\",\"modelId\"")
            assertFalse(key, canStopRuntime(duplicate.toByteArray()))
        }
    }

    @Test
    fun `nonstandard numbers and values rounded to integers cannot reach writer shutdown`() {
        val invalid =
            listOf(
                "9007199254740993",
                "9007199254740992",
                "-9007199254740993",
                "9.007199254740993e15",
                "1.00000000000000001",
                "1e309",
                "NaN",
                "Infinity",
                "-Infinity",
                "01",
                "+1",
                "1.",
                "0x10",
            )
        for (number in invalid) {
            assertFalse(number, canStopRuntime(fixture.replace("5.12e+2", number).toByteArray()))
        }
    }
}
