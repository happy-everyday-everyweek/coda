package com.coda.mobileui.ext

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 主线程装载告警的门控条件（OCR #945）。
 *
 * `Extensions.engine()` 原来只看「是否在主线程」，于是每次正常的 UI 访问都会 WARN，
 * 把真正的漏网调用点淹在噪声里。修复后只在「确实还有装载工作」时报警；这条用例把
 * 四种组合锁死，条件退回无条件告警时立刻失败。
 */
class ExtensionsLoadWarningTest {
    @Test
    fun `已装载且已注册时不再告警`() {
        // 两个步骤都是廉价空操作：既没有 registerCategory 的补装载，也没有磁盘扫描。
        assertFalse(
            "#945：引擎已装载、分类已注册时主线程访问只是空操作，不该再 WARN",
            Extensions.shouldWarnMainThreadLoad(onMainThread = true, registered = true, loaded = true),
        )
    }

    @Test
    fun `分类未注册时仍然告警`() {
        // 引擎已装载但分类没注册：registerCategory 会立刻补装载该分类下的包（文件 IO + prepare），
        // isLoaded() 此时已为 true，只看 isLoaded() 会漏报。
        assertTrue(
            "#945：分类未注册时 registerCategory 会补装载，主线程仍要告警",
            Extensions.shouldWarnMainThreadLoad(onMainThread = true, registered = false, loaded = true),
        )
    }

    @Test
    fun `引擎未装载时仍然告警`() {
        assertTrue(
            "#945：引擎未装载时 ensureLoaded 会扫描磁盘，主线程仍要告警",
            Extensions.shouldWarnMainThreadLoad(onMainThread = true, registered = true, loaded = false),
        )
    }

    @Test
    fun `首次调用仍然告警`() {
        assertTrue(
            "#945：首次调用既有注册也有装载，主线程仍要告警",
            Extensions.shouldWarnMainThreadLoad(onMainThread = true, registered = false, loaded = false),
        )
    }

    @Test
    fun `后台线程任何状态都不告警`() {
        for (registered in listOf(true, false)) {
            for (loaded in listOf(true, false)) {
                assertFalse(
                    "#945：后台线程本来就是正确路径，registered=$registered loaded=$loaded 时不该告警",
                    Extensions.shouldWarnMainThreadLoad(onMainThread = false, registered = registered, loaded = loaded),
                )
            }
        }
    }
}
