package com.coda.mobileui.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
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
        // 主线程不读盘由 all()/resolve() 的 isMainThread() 守卫强制：这里用源码级
        // 断言守住「没有绕过守卫的磁盘读」——直接调 all()/resolve() 的入口都先判线程。
        val source = sourceOf("core/PetSkins.kt")
        val allGuard = Regex("fun all\\(ctx: Context\\): List<PetSkin> \\{\\s*if \\(isMainThread\\(\\)\\)")
        assertEquals(
            "all() 必须先判 isMainThread()，主线程直接返回内存结果",
            1,
            allGuard.findAll(source).count(),
        )
        val resolveGuard =
            Regex(
                "if \\(isMainThread\\(\\)\\) \\{\\s*(?://[^\\n]*\\n\\s*)*if \\(PetSkinsThreadPolicy\\.warnResolveOnce\\(\\)\\)",
            )
        assertEquals(
            "resolve() 必须先判 isMainThread()，主线程直接返回占位",
            1,
            resolveGuard.findAll(source).count(),
        )
    }

    @Test
    fun backgroundThreadLoadsFromDisk() {
        // 非主线程路径直接走 load(ctx)（磁盘读）：守卫只拦主线程，不能把后台读也堵死。
        val source = sourceOf("core/PetSkins.kt")
        val allBody =
            source
                .substringAfter("fun all(ctx: Context): List<PetSkin>")
                .substringBefore("\n    }")
        assertTrue(
            "all() 的后台路径必须调用 load(ctx) 做真正的磁盘加载",
            "return load(ctx)" in allBody,
        )
    }

    @Test
    fun emptyReloadWaitsForBothThrottleWindows() {
        assertEquals(0L, PetSkins.emptyReloadWaitMs(now = 100L, lastReloadAt = 0L, failedAt = 0L))
        assertEquals(4_900L, PetSkins.emptyReloadWaitMs(now = 12_100L, lastReloadAt = 0L, failedAt = 12_000L))
        assertEquals(4_500L, PetSkins.emptyReloadWaitMs(now = 13_000L, lastReloadAt = 12_500L, failedAt = 12_000L))
        assertEquals(4_500L, PetSkins.emptyReloadWaitMs(now = 13_000L, lastReloadAt = 12_000L, failedAt = 12_500L))
        assertEquals(0L, PetSkins.emptyReloadWaitMs(now = 17_500L, lastReloadAt = 12_000L, failedAt = 12_500L))
    }

    @Test
    fun unchangedCustomSkinsDoNotHideRecoveredBuiltins() {
        val custom = realSkin().copy(title = "custom")
        val failed = PetSkins.CustomEntry("same", listOf(custom), emptyList())
        val sprig = realSkin().copy(id = "sprig")
        val builtins = listOf(realSkin(), sprig)
        val recovered = failed.withBase(builtins)
        assertEquals(listOf(custom, sprig), recovered.merged)
        assertSame(recovered, recovered.withBase(builtins))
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
    fun placeholderNeverReplacesARealSkin() {
        // OCR #922 high：慢路径/解析失败时交付的是空调色板，若直接套到已有真实形象的
        // 视图上，宠物会凭空消失、CodaBotAvatar 会在 prepareCells 后渲染成纯底色。
        val real = realSkin()
        assertFalse(
            "占位皮肤不能覆盖已渲染的真实形象",
            PetSkinsThreadPolicy.shouldApply(current = real, next = PetSkins.placeholder),
        )
    }

    @Test
    fun placeholderIsAcceptedWhileNothingRenderedYet() {
        // 首次布局恰恰需要占位：视图还没有任何形象，用它先把网格尺寸定下来。
        assertTrue(PetSkinsThreadPolicy.shouldApply(current = null, next = PetSkins.placeholder))
        assertTrue(PetSkinsThreadPolicy.shouldApply(current = PetSkins.placeholder, next = PetSkins.placeholder))
    }

    @Test
    fun realSkinAlwaysReplacesPlaceholder() {
        // 后台解析回来的真实皮肤必须能盖掉占位，否则视图会永远停在空白骨架。
        assertTrue(
            PetSkinsThreadPolicy.shouldApply(current = PetSkins.placeholder, next = realSkin()),
        )
    }

    @Test
    fun blankSkinIsJudgedByContentNotIdentity() {
        // OCR #922 medium：PetSkin 是 data class，值相等的副本不能绕过占位过滤。
        val copy = PetSkins.placeholder.copy()
        assertTrue("值相等的占位副本必须被拦下", PetSkinsThreadPolicy.isBlank(copy))
        assertFalse("带调色板的是真实皮肤", PetSkinsThreadPolicy.isBlank(realSkin()))
        assertFalse(
            "已有真实形象时，占位副本不能覆盖它",
            PetSkinsThreadPolicy.shouldApply(current = realSkin(), next = copy),
        )
    }

    /** 一份最小可用的真实皮肤：与占位同为 18×10 网格，但带调色板。 */
    private fun realSkin(): PetSkin {
        val placeholder = PetSkins.placeholder
        return placeholder.copy(palette = mapOf("a" to "#FFFFFF"))
    }

    @Test
    fun slowPathParsesOffTheMainThread() {
        val source = sourceOf("core/PetSkins.kt")
        val cold = source.substringAfter("private fun resolveCooperativelyRetry(").substringBefore("private fun scheduleResolveRetry(")
        val shared = source.substringAfter("internal class Reload(").substringBefore("private val mainHandler:")
        // 真机外没有 Looper：冷启动与补载都必须在后台任务内读取，不能只把 IO post 到主线程。
        assertTrue(Regex("Bg\\.tryRun\\s*\\{\\s*try\\s*\\{\\s*load\\(app\\)").containsMatchIn(cold))
        assertTrue(Regex("submit\\s*\\{\\s*try\\s*\\{\\s*load\\(\\)").containsMatchIn(shared))
        assertTrue("submit = Bg::tryRun" in source)
        assertTrue("if (isMainThread()) bind() else mainHandler.post(bind)" in source)
        assertTrue("mainHandler.postDelayed(block, delay)" in source)
        assertTrue("post(0L, ::finish)" in shared)
    }

    @Test
    fun retryBudgetIsPerRequestNotGlobal() {
        // OCR #922 high：被拒重试的预算不能是全局共享计数器，否则一个调用方成功入队
        // 会把另一方的预算清零，一方被拒又吃掉另一方的预算。
        val source = sourceOf("core/PetSkins.kt")
        assertFalse(
            "重试预算不能是共享计数器",
            Regex("""\bretryCount\b""").containsMatchIn(source),
        )
        assertTrue(
            "重试预算应按请求的 attempt 参数传递",
            Regex("""resolveCooperativelyRetry\(\s*app,\s*id,\s*onReady,\s*attempt \+ 1,\s*isCancelled\s*\)""").containsMatchIn(source),
        )
    }

    /** 读取被检源码：测试从仓库根运行，app/ 是兄弟目录。 */
    private fun sourceOf(relative: String): String {
        val candidates =
            listOf(
                java.io.File("app/src/main/java/com/coda/mobileui/$relative"),
                java.io.File("src/main/java/com/coda/mobileui/$relative"),
            )
        return candidates.firstOrNull { it.isFile }?.readText()
            ?: throw AssertionError("找不到源码 $relative（cwd=${java.io.File(".").absolutePath}）")
    }

    @Test
    fun resolveWarningIsLoggedOnceOnItsOwnFlag() {
        // OCR #922 low：resolve() 会先调 all()（消费 warnMainThreadOnce），
        // 共用标志会让 resolve 专属日志永远打不出来，所以它有独立的一次性标志。
        assertTrue("resolve 误用告警首次应记录", PetSkinsThreadPolicy.warnResolveOnce())
        assertFalse("resolve 误用告警只打一次", PetSkinsThreadPolicy.warnResolveOnce())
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
