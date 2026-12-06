package com.coda.mobileui.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 导入备份的收尾规则。
 *
 * 之前失败分支直接 return：核心停着、数据可能已半覆盖，用户回到会话只得到一句「导入失败」，
 * 对话、工具、终端全都不可用，还得自己找地方重启。
 */
class BackupImportFlowTest {
    @Test
    fun `broken package never stops the runtime`() {
        val a = BackupImportFlow.precheck("备份缺少 manifest.json")
        val b = BackupImportFlow.precheck("无法读取备份文件")
        assertTrue(a is BackupImportFlow.Precheck.Reject)
        assertTrue(b is BackupImportFlow.Precheck.Reject)
        // 原因要能原样带回界面，否则用户只看到一句笼统的「导入失败」。
        assertEquals("无法读取备份文件", (b as BackupImportFlow.Precheck.Reject).reason)
    }

    @Test
    fun `valid package is allowed to stop the runtime`() {
        assertTrue(BackupImportFlow.precheck(null) is BackupImportFlow.Precheck.CanStopRuntime)
    }

    @Test
    fun `successful import relaunches`() {
        val finish = BackupImportFlow.finish(runtimeStopped = true, importError = null)
        assertTrue(finish is BackupImportFlow.Finish.Relaunch)
    }

    @Test
    fun `failed import relaunches too`() {
        // 失败同样发生在运行环境已停之后，不能把用户留在核心停着的进程里。
        val finish = BackupImportFlow.finish(runtimeStopped = true, importError = "磁盘已满")
        assertTrue(finish is BackupImportFlow.Finish.Relaunch)
        assertTrue((finish as BackupImportFlow.Finish.Relaunch).reason.contains("磁盘已满"))
    }

    @Test
    fun `nothing to restore when the runtime was never stopped`() {
        assertTrue(BackupImportFlow.finish(runtimeStopped = false, importError = null) is BackupImportFlow.Finish.Stay)
        // 预检没过时运行环境没被停过，即便后续报错也不需要重启。
        assertTrue(
            BackupImportFlow.finish(runtimeStopped = false, importError = "x") is BackupImportFlow.Finish.Stay,
        )
    }
}
