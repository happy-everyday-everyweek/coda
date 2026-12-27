package com.coda.mobileui

import android.widget.TextView
import androidx.activity.ComponentActivity
import com.coda.mobileui.core.UpdateInstaller
import java.io.File

/** 首页和设置页复用同一个就绪包操作。连点时只有最后一次校验可以启动安装器。 */
internal fun CodaSheet.bindReadyInstall(
    activity: ComponentActivity,
    apk: File,
    bodyText: (String) -> TextView,
) {
    var generation = 0
    primaryAction("立即安装") { sheet ->
        val request = ++generation
        sheet.refreshContent { it.addView(bodyText("正在校验更新包签名…")) }
        UpdateInstaller.install(activity, apk, isCurrent = { sheet.isShowing && request == generation }) { ok ->
            val message =
                if (ok) {
                    "已交给系统安装器，按提示完成安装。"
                } else {
                    "校验或启动安装器失败，请重新检查更新并确认安装权限。"
                }
            sheet.refreshContent { it.addView(bodyText(message)) }
        }
    }
}
