package com.coda.mobileui.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 皮肤库的线程契约（#922）。
 *
 * 报告要求「document and enforce that this API is only called from a background thread,
 * or provide a suspend/Dispatchers.IO wrapper」。这里钉住三件事：
 * 1. 主线程一律不读盘（enforcement 的核心判断）；
 * 2. 后台线程照常读；
 * 3. 主线程误用的告警只打一次，不会在渲染路径上刷屏。
 */
class PetSkinsThreadPolicyTest {
    @Test
    fun mainThreadNeverLoadsFromDisk() {
        assertFalse(
            "主线程读皮肤目录会掉帧甚至 ANR，这是 #922 要求强制的契约",
            PetSkinsThreadPolicy.shouldLoadFromDisk(mainThread = true),
        )
    }

    @Test
    fun backgroundThreadLoadsFromDisk() {
        assertTrue(PetSkinsThreadPolicy.shouldLoadFromDisk(mainThread = false))
    }

    @Test
    fun placeholderIsRenderableWithoutTouchingAssets() {
        // 主线程在皮肤库就绪前拿到的是占位皮肤：网格尺寸必须与内置一致，
        // 否则首帧布局会跳；调色板为空，保证一个像素都不画（不显示错误形象）。
        val placeholder = PetSkins.placeholder
        assertEquals(PetSkins.defaultId, placeholder.id)
        assertEquals(18, placeholder.cols)
        assertEquals(10, placeholder.rows)
        assertTrue("占位皮肤不应有调色板", placeholder.palette.isEmpty())
        assertTrue("占位皮肤不应有部件", placeholder.parts.isEmpty())
        // 渲染路径必须能安全走通：没有任何 pose/clip 时退化成「不画」，而不是抛异常。
        assertEquals(null, placeholder.gridOf("base"))
        assertTrue(placeholder.clip(null).isEmpty())
    }

    @Test
    fun mainThreadWarningIsLoggedOnlyOnce() {
        // 两个断言必须一起看：先断言首次为 true，再断言之后恒为 false。
        // 渲染路径每帧都可能调用 all()，逐次打日志会淹掉真正有用的信息。
        assertTrue("首次主线程误用应当记一条日志", PetSkinsThreadPolicy.warnMainThreadOnce())
        assertFalse("重复误用不应再打日志", PetSkinsThreadPolicy.warnMainThreadOnce())
        assertFalse("重复误用不应再打日志", PetSkinsThreadPolicy.warnMainThreadOnce())
    }
}
