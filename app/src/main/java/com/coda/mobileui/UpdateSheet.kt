package com.coda.mobileui

import android.widget.TextView
import androidx.activity.ComponentActivity
import com.coda.mobileui.core.UpdateInstaller
import com.coda.mobileui.core.UpdateInstaller.InstallResult

/** 首页和设置页复用同一个就绪包操作。连点时只有最后一次校验可以启动安装器。 */
internal fun CodaSheet.bindReadyInstall(
    activity: ComponentActivity,
    apk: UpdateInstaller.Apk,
    bodyText: (String) -> TextView,
) {
    var generation = 0
    primaryAction("立即安装") { sheet ->
        val request = ++generation
        sheet.refreshContent { it.addView(bodyText("正在校验更新包签名…")) }
        UpdateInstaller.install(activity, apk, isCurrent = { sheet.isShowing && request == generation }) { result ->
            sheet.refreshContent { it.addView(bodyText(result.message)) }
        }
    }
}

internal val InstallResult.message: String
    get() =
        when (this) {
            InstallResult.LAUNCHED -> "已交给系统安装器，按提示完成安装。"
            InstallResult.FAILED -> "校验或启动安装器失败，请重新检查更新并确认安装权限。"
            InstallResult.PAUSED -> "已暂停安装，可点击下方按钮重试。"
        }
