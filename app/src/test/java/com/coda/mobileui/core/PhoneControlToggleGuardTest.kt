package com.coda.mobileui.core

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Modifier

/**
 * 手机控制开关的互斥守卫（issue #988）。
 *
 * `applyEnabled` 要一次性改三处状态：prefs 里的 enabled、本地 MCP 服务器、内核 MCP 配置。
 * 它必须与 `startServer` / `stopServer` / `syncMcpConfig` 拿同一把 PhoneControl 监视器，
 * 否则两次重叠的切换会交错，留下「enabled=true 但服务器已停、内核配置也被移除」的假状态。
 * 启动补启 `startIfEnabled` 同样要在临界区内先看开关再起服务，否则停用刚结束时可能反被拉起。
 *
 * 这里用反射钉住方法上的 ACC_SYNCHRONIZED：漏掉 `@Synchronized` 时测试直接失败，
 * 不需要真的跑出竞态（那种时序无法在单测里稳定复现）。
 */
class PhoneControlToggleGuardTest {
    @Test
    fun `toggle entry point holds the monitor across all steps`() {
        assertSynchronized("applyEnabled", Context::class.java, Boolean::class.javaPrimitiveType!!)
    }

    @Test
    fun `launch path checks the switch inside the same critical section`() {
        assertSynchronized("startIfEnabled", Context::class.java)
    }

    @Test
    fun `server lifecycle and config sync share the monitor`() {
        assertSynchronized("startServer", Context::class.java)
        assertSynchronized("stopServer")
        assertSynchronized("syncMcpConfig", Context::class.java, Boolean::class.javaPrimitiveType!!)
    }

    private fun assertSynchronized(
        name: String,
        vararg types: Class<*>,
    ) {
        val method = PhoneControl::class.java.getDeclaredMethod(name, *types)
        assertTrue("$name 必须整体进入 @Synchronized 临界区", Modifier.isSynchronized(method.modifiers))
    }

    @Test
    fun missingOrUnreadableConfigIsRetryableWithoutCallingItMismatch() {
        assertEquals(PhoneControl.PairingCheck.UNVERIFIABLE, PhoneControl.classifyPairedConfig(null, "token"))
    }

    @Test
    fun validConfigMismatchIsConfirmed() {
        val root = org.json.JSONObject().put("mcp", org.json.JSONObject())
        assertEquals(PhoneControl.PairingCheck.MISMATCH, PhoneControl.classifyPairedConfig(root, "token"))
    }
}
