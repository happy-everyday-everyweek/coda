package com.coda.mobileui.core

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ProviderAccountRestoreTest {
    private val ctx: Context get() = ApplicationProvider.getApplicationContext()
    private val original =
        requireNotNull(javaClass.getResourceAsStream("/provider-account-overlay.json"))
            .bufferedReader()
            .use { it.readText() }

    @After
    fun cleanup() {
        BackupRollback.discard(ctx)
        ProviderStore.invalidateReadCache()
    }

    private fun importOverlay(text: String = original) {
        val file = File.createTempFile("overlay", ".zip", ctx.cacheDir)
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry(BackupCategory.ENTRY_MANIFEST))
            zip.write("""{"app":"coda","schema":3}""".toByteArray())
            zip.putNextEntry(ZipEntry(BackupCategory.ENTRY_PROVIDER_CONFIG))
            zip.write(text.toByteArray())
        }
        DataBackup.StagedPackage(file).use {
            assertNull(DataBackup.validateStaged(ctx, it))
            assertEquals(1, DataBackup.importStaged(ctx, it))
        }
    }

    private fun assertColdStartup() {
        ProviderStore.invalidateReadCache()
        assertEquals(OAuthLogin.GatewayStatus(false, false), OAuthLogin.reconcileStoredGateways(ctx))
        assertFalse(BackupRollback.isPendingRetryable(ctx))
        assertFalse(ProviderStore.anyCorrupt())
        val restored = ProviderStore.fileFor(ctx).readText()
        ProviderStore.validateRestore(BackupCategory.ENTRY_PROVIDER_CONFIG, JSONObject(restored))
        assertEquals(original, restored)
    }

    @Test
    fun `imported account override survives repeated cold reconciliation without migration`() {
        importOverlay()
        repeat(2) { assertColdStartup() }
    }

    @Test
    fun `rollback restores the account overlay before gateway reconciliation`() {
        importOverlay()
        assertTrue(BackupRollback.create(ctx, setOf(BackupCategory.PROVIDERS)) is BackupRollback.Outcome.Created)
        ProviderStore.fileFor(ctx).writeText("interrupted")
        assertColdStartup()
    }

    @Test
    fun `a manual entry cannot overwrite a reserved account or its sidecars`() {
        importOverlay()
        val collision = ProviderStore.Provider("account:zai-start-plan", "manual", "openai-chat-completions", "", "", mutableListOf())
        assertFalse(ProviderStore.save(ctx, listOf(collision)))
        assertFalse(ProviderStore.metaFileFor(ctx).exists())
        assertFalse(ProviderStore.asrFileFor(ctx).exists())
        assertColdStartup()
    }

    @Test
    fun `gateway endpoint and model writes preserve unrelated account and model rules`() {
        importOverlay()
        val gateway =
            ProviderStore.Provider(
                "workbuddy",
                "gateway",
                "openai-chat-completions",
                "http://localhost/v1",
                "old",
                mutableListOf(),
                origin = ProviderStore.ProviderOrigin.OAUTH,
            )
        assertTrue(ProviderStore.update(ctx) { it.add(gateway) })
        val endpoint = "http://localhost:9000/v1"
        assertTrue(
            ProviderStore.update(ctx) {
                assertEquals(1, OAuthLogin.mergeGateway(it, mapOf(gateway.id to (endpoint to "new"))))
                assertEquals(1, OAuthLogin.mergeModels(it, mapOf(gateway.id to listOf("live"))))
            },
        )
        val restored = JSONObject(ProviderStore.fileFor(ctx).readText())
        ProviderStore.validateRestore(BackupCategory.ENTRY_PROVIDER_CONFIG, restored)
        val config = restored.getJSONObject("config")
        val before = JSONObject(original).getJSONObject("config")
        val providers = config.getJSONObject("providerConfigRules").getJSONArray("providerRules")
        val account = before.getJSONObject("providerConfigRules").getJSONArray("providerRules").getJSONObject(0)
        val models = config.getJSONObject("modelConfigRules")
        val expected = before.getJSONObject("modelConfigRules")
        val gatewayConfig = providers.getJSONObject(1).getJSONObject("config")
        assertEquals(account.getString("providerId"), config.getJSONArray("providerOrder").getString(0))
        assertEquals(before.get("defaultModelSelection").toString(), config.get("defaultModelSelection").toString())
        assertEquals(account.toString(), providers.getJSONObject(0).toString())
        assertEquals(expected.get("manualProviderModelRules").toString(), models.get("manualProviderModelRules").toString())
        assertEquals(
            expected.getJSONArray("providerModelRules").get(0).toString(),
            models.getJSONArray("providerModelRules").get(0).toString(),
        )
        assertEquals(endpoint, gatewayConfig.getJSONObject("api").getString("baseUrl"))
        assertEquals("new", gatewayConfig.getJSONObject("access").getString("apiKey"))
        assertEquals("live", models.getJSONArray("providerModelRules").getJSONObject(1).getString("modelId"))
    }

    @Test
    fun `manual models take precedence during legacy migration and follow provider deletion`() {
        val root = JSONObject(original.replace("account:zai-start-plan", "editable"))
        val config = root.getJSONObject("config")
        val rule = config.getJSONObject("providerConfigRules").getJSONArray("providerRules").getJSONObject(0)
        val sparse = rule.getJSONObject("config")
        sparse.put("access", JSONObject().put("type", "api-key").put("apiKey", JSONObject.NULL))
        sparse.put("api", JSONObject().put("baseUrl", JSONObject.NULL))
        importOverlay(root.toString())
        val editable = ProviderStore.load(ctx).single { it.id == "editable" }
        assertEquals("coda-no-key", editable.apiKey)
        assertEquals("openai-chat-completions", editable.apiType)
        assertEquals("", editable.baseUrl)
        assertEquals("editable", editable.name)
        val migrated = JSONObject(ProviderStore.fileFor(ctx).readText())
        ProviderStore.validateRestore(BackupCategory.ENTRY_PROVIDER_CONFIG, migrated)
        val migratedConfig = migrated.getJSONObject("config")
        val provider = migratedConfig.getJSONObject("providerConfigRules").getJSONArray("providerRules").getJSONObject(0)
        assertFalse(provider.getBoolean("enabled"))
        assertEquals(config.get("defaultModelSelection").toString(), migratedConfig.get("defaultModelSelection").toString())
        val models = migratedConfig.getJSONObject("modelConfigRules")
        assertEquals(1, models.getJSONArray("manualProviderModelRules").length())
        assertEquals(0, models.getJSONArray("providerModelRules").length())

        assertTrue(ProviderStore.update(ctx) { list -> list.removeAll { it.id == "editable" } })
        val cleared = JSONObject(ProviderStore.fileFor(ctx).readText()).getJSONObject("config")
        assertFalse(cleared.has("defaultModelSelection"))
        assertEquals(0, cleared.getJSONArray("providerOrder").length())
        assertEquals(0, cleared.getJSONObject("modelConfigRules").getJSONArray("manualProviderModelRules").length())
    }
}
