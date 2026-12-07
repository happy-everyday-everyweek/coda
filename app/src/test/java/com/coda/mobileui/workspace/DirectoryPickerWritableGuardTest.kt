package com.coda.mobileui.workspace

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 目录选择器的可写探测必须无副作用（OCR #958）。
 *
 * 选择器同时用于「跳转到目录」「移动到目录」，确认的目标不一定会成为工作区。
 * 旧实现调用 `Workspaces.ensureState`，探测时就在用户浏览到的任意目录里 mkdirs
 * 出 `.coda`；onPicked 之后放弃也会留下这个空状态目录。这里直接读源码钉住实现：
 * 只允许复用无副作用的 [com.coda.mobileui.core.WorkspaceRoots.existsUsable]，
 * 不许再调 ensureState。
 */
class DirectoryPickerWritableGuardTest {
    private fun source(relative: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            val candidate = File(dir, relative)
            if (candidate.isFile) return candidate.readText()
            dir = dir.parentFile
        }
        error("找不到源文件：$relative")
    }

    @Test
    fun `writable 只复用无副作用的 existsUsable`() {
        val text = source("app/src/main/java/com/coda/mobileui/workspace/DirectoryPicker.kt")
        val start = text.indexOf("private fun writable(")
        assertTrue("DirectoryPicker.kt 里找不到 writable 定义", start >= 0)
        val end = text.indexOf("private fun currentDirOf(", start)
        assertTrue("找不到 writable 的结束边界", end > start)
        val body = text.substring(start, end)

        assertTrue(
            "可写探测必须复用 WorkspaceRoots.existsUsable：$body",
            body.contains("WorkspaceRoots.existsUsable"),
        )
        assertFalse(
            "可写探测不得再调 ensureState（会在目标目录里 mkdirs 出 .coda）：$body",
            body.contains("ensureState"),
        )
    }
}
