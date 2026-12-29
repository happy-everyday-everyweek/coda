package com.coda.mobileui

import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import com.coda.mobileui.core.UpdateInstaller
import com.coda.mobileui.core.UpdateInstaller.InstallResult
import com.coda.mobileui.ui.ComposeCodaSheet

/** 首页和设置页复用同一个就绪包操作。连点时只有最后一次校验可以启动安装器。 */
internal fun ComposeCodaSheet.bindReadyInstall(
    activity: ComponentActivity,
    apk: UpdateInstaller.Apk,
    bodyText: @Composable (String) -> Unit,
    onFinished: ComposeCodaSheet.(InstallResult) -> Unit,
) {
    var generation = 0
    primaryAction("立即安装") { sheet ->
        val request = ++generation
        sheet.refreshContent { bodyText("正在校验更新包签名…") }
        UpdateInstaller.install(activity, apk, isCurrent = { sheet.canReceiveResults && request == generation }) { result ->
            // 暂停时保留安装按钮；只有最终结果才换页（#1097）。
            if (result == InstallResult.PAUSED) {
                sheet.refreshContent { bodyText(result.message) }
            } else {
                sheet.onFinished(result)
            }
        }
    }
}

internal fun ComposeCodaSheet.bindInstallResult(
    result: InstallResult,
    bodyText: @Composable (String) -> Unit,
) {
    title(if (result == InstallResult.LAUNCHED) "已交给系统安装" else "无法拉起安装器")
    content { bodyText(result.message) }
    secondaryAction("知道了") { it.dismiss() }
}

internal val InstallResult.message: String
    get() =
        when (this) {
            InstallResult.LAUNCHED -> "已交给系统安装器，按提示完成安装。"
            InstallResult.FAILED -> "校验或启动安装器失败，请重新检查更新并确认安装权限。"
            InstallResult.PAUSED -> "已暂停安装，可点击下方按钮重试。"
        }
