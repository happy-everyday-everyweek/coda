package com.coda.mobileui

import android.content.ContextWrapper
import com.coda.mobileui.core.PetSkins
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SettingsPetSnapshotTest {
    private val key = SnapshotKeys.PETS
    private val skin = PetSkins.placeholder.copy(title = "Test title")

    @Before
    @After
    fun clearPets() {
        SettingsData.invalidateSnapshots(key)
        SnapshotFallback.clearReason(key)
    }

    @Test
    fun rejectedPrewarmPublishesFailureBeforeReleasingClaimAndAllowsReload() {
        val ctx = ContextWrapper(null)
        val loading = mutableSetOf(key)
        var completions = 0
        val done = {
            assertTrue(SettingsData.hasSnapshot(ctx, key))
            assertTrue(loading.remove(key))
            completions += 1
        }
        SettingsData.submitPrewarm(key, null, done, submit = { false }) { error("队列拒绝时不能读盘") }
        assertEquals(1, completions)
        assertTrue(SnapshotFallback.reasonFor(key).orEmpty().contains("重试"))
        SettingsData.invalidateSnapshots(key)
        assertFalse(SettingsData.hasSnapshot(ctx, key))
        assertTrue(loading.add(key))
        val queue = ArrayDeque<() -> Unit>()
        SettingsData.submitPrewarm(key, null, done, submit = { queue.add(it) }) {
            SettingsData.publishPets(listOf(skin))
        }
        assertTrue(loading.contains(key))
        queue.removeFirst()()
        assertEquals(2, completions)
        assertNull(SnapshotFallback.reasonFor(key))
        assertEquals(skin.title, SettingsData.codaBotSkinTitle(skin.id, ""))
    }

    @Test
    fun customImageRequiresUriEvenWhenSkinIsNotCached() {
        val uri = "content://avatar"
        assertEquals("形象待加载", SettingsData.codaBotSkinTitle(skin.id, ""))
        assertEquals("自定义图片", SettingsData.codaBotSkinTitle(skin.id, uri))
        SettingsData.publishPets(listOf(skin))
        assertEquals(skin.title, SettingsData.codaBotSkinTitle(skin.id, ""))
        assertEquals("自定义图片", SettingsData.codaBotSkinTitle(skin.id, uri))
        assertEquals("动画形象", SettingsData.codaBotSkinTitle("unknown", ""))
    }
}
