package com.coda.mobileui.ui

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.coda.mobileui.SettingsStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 模糊/玻璃开关策略（#1136）：
 * - 没有显式覆盖时跟随系统跨窗口模糊开关；
 * - 用户手动按位置覆盖后以覆盖值为准（key 沿用 #1105）；
 * - 模糊强度三档钳制在合法范围。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BlurPolicyTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private val keys =
        listOf(
            SettingsStore.KEY_BLUR_SHEET_SCRIM,
            SettingsStore.KEY_BLUR_TOP_BAR,
            SettingsStore.KEY_BLUR_BOTTOM_BAR,
            SettingsStore.KEY_GLASS_TOP_BAR,
            SettingsStore.KEY_GLASS_BOTTOM_BAR,
        )

    @Test
    fun unsetKeysFollowSystemSwitch() {
        val store = SettingsStore.get(context)
        keys.forEach { key ->
            assertFalse("新安装不应有显式覆盖：$key", store.hasExplicitOverride(key))
            assertTrue("未覆盖时应跟随系统开关：$key", store.isBlurEffective(key, systemEnabled = true))
            assertFalse("未覆盖时应跟随系统开关：$key", store.isBlurEffective(key, systemEnabled = false))
        }
    }

    @Test
    fun explicitOverrideWinsOverSystemSwitch() {
        val store = SettingsStore.get(context)
        val key = SettingsStore.KEY_BLUR_TOP_BAR
        store.blurTopBar = true
        assertTrue(store.hasExplicitOverride(key))
        assertTrue("手动打开后即使系统关了也保持开启", store.isBlurEffective(key, systemEnabled = false))
        store.blurTopBar = false
        assertFalse("手动关闭后即使系统开了也保持关闭", store.isBlurEffective(key, systemEnabled = true))
    }

    @Test
    fun allPositionGettersUseSameFollowSystemRule() {
        val store = SettingsStore.get(context)
        store.blurSheetScrim = true
        store.glassBottomBar = true
        assertTrue(store.isBlurEffective(SettingsStore.KEY_BLUR_SHEET_SCRIM, false))
        assertTrue(store.isBlurEffective(SettingsStore.KEY_GLASS_BOTTOM_BAR, false))
        store.blurSheetScrim = false
        store.glassBottomBar = false
        assertFalse(store.isBlurEffective(SettingsStore.KEY_BLUR_SHEET_SCRIM, true))
        assertFalse(store.isBlurEffective(SettingsStore.KEY_GLASS_BOTTOM_BAR, true))
    }

    @Test
    fun blurStrengthDefaultsToStandardAndClamps() {
        val store = SettingsStore.get(context)
        assertEquals(SettingsStore.DEFAULT_BLUR_STRENGTH_INDEX, store.blurStrengthIndex)
        assertEquals(listOf("轻", "标准", "强"), SettingsStore.BLUR_STRENGTH_NAMES)
        assertEquals(SettingsStore.BLUR_STRENGTH_NAMES.size, SettingsStore.BLUR_STRENGTH_DP.size)
        store.blurStrengthIndex = 99
        assertEquals(SettingsStore.BLUR_STRENGTH_NAMES.lastIndex, store.blurStrengthIndex)
        store.blurStrengthIndex = -5
        assertEquals(0, store.blurStrengthIndex)
    }
}
