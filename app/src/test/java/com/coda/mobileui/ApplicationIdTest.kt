package com.coda.mobileui

import android.app.Application
import android.content.ComponentName
import android.content.pm.PackageManager
import com.coda.mobileui.core.PhoneAccessibilityService
import com.coda.mobileui.core.ShizukuShell
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** 用合并后的清单核对安装包名、服务和启动器别名，避免把 applicationId 当成类的命名空间。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ApplicationIdTest {
    @Test
    fun channelOwnsItsProvidersAndAccessibilityService() {
        val app = RuntimeEnvironment.getApplication()
        val id = if (BuildConfig.DEBUG) "com.coda.dev" else "com.coda.mobile"
        assertEquals(id, BuildConfig.APPLICATION_ID)
        assertEquals(if (BuildConfig.DEBUG) "dev" else "release", BuildConfig.UPDATE_CHANNEL)
        assertEquals(id, app.packageName)
        for (authority in listOf("$id.workspacefiles", "$id.shizuku")) {
            assertEquals(id, app.packageManager.resolveContentProvider(authority, 0)?.packageName)
        }
        val service = ComponentName(app, PhoneAccessibilityService::class.java)
        assertEquals(service.flattenToString(), ShizukuShell.SELF_ACCESSIBILITY)
        assertEquals(id, app.packageManager.getServiceInfo(service, 0).packageName)
    }

    @Test
    fun iconSwitchUsesManifestAliasWithinInstalledPackage() {
        val app = RuntimeEnvironment.getApplication()
        AppIconManager.apply(app, 2)
        val alias = ComponentName(app, "com.coda.mobileui.LauncherBlue")
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_ENABLED, app.packageManager.getComponentEnabledSetting(alias))
        assertEquals(MainActivity::class.java.name, app.packageManager.getActivityInfo(alias, 0).targetActivity)
    }
}
