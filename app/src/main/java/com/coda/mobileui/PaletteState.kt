package com.coda.mobileui

import com.coda.mobileui.core.AppLog
import com.coda.mobileui.core.Bg
import com.coda.palette.PaletteStyle
import com.coda.palette.SeedPalette
import com.coda.palette.SeedPaletteGenerator
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 种子色色板的运行时状态与缓存（路线 A：有色角色走代码侧收口）。
 *
 * 为什么要有这一层：
 * - `?attr/colorPrimary` 的解析走 AssetManager（native），主题属性在运行期改不了；
 *   minSdk 26 又拿不到 `ResourcesLoader`。所以「任意种子色」只能把**有色角色**
 *   从主题属性搬到代码层：各处取色改走 [PaletteColors.getColor]，命中这里的色板
 *   就返回生成值，否则回落主题属性（静态预设、系统动态取色、中性角色都走回落）。
 * - 色板计算（HCT 求解 + 色域裁剪）约 1.7 ms，对启动热路径来说不能放主线程，
 *   所以全部在 [Bg] 里算，主线程只做一次 volatile 读。
 *
 * 线程约定：
 * - [request] 的 `onReady` 回调**在后台线程**触发，调用方自己切回主线程。
 * - [active] 是 volatile，可在任意线程读。
 */
object PaletteState {
    /** 一份色板的身份：种子色 + 风格 + 明暗。三者任一变化都要重算。 */
    data class Key(
        val seed: Int,
        val style: PaletteStyle,
        val isDark: Boolean,
    )

    /** 当前生效的一份色板及其身份。 */
    class Entry(
        val key: Key,
        val palette: SeedPalette,
    )

    /**
     * 已经算好的色板。键是 [Key]，值不可变，可以放心跨线程读。
     *
     * 用 [ConcurrentHashMap] 而不是 LruCache：一份色板不可变、读取无副作用，
     * 而且条目数由「当前种子 × 风格 × 明暗」决定，上限见 [MAX_CACHED_PALETTES]。
     */
    private val cache = ConcurrentHashMap<Key, SeedPalette>()

    /** 正在算的键，避免同一份色板被重复提交到线程池。 */
    private val inFlight = ConcurrentHashMap.newKeySet<Key>()

    /** 等某份色板算完的调用方回调。 */
    private val waiters = ConcurrentHashMap<Key, CopyOnWriteArrayList<(SeedPalette) -> Unit>>()

    /**
     * 序列化「登记 waiter + 认领计算」与「发布结果 + 释放认领」两组动作。
     * 只在读写在内存里做、不包住 compute()，所以持锁时间极短。
     */
    private val lock = Any()

    /**
     * 当前生效的色板。由 [BaseActivity] 在 onCreate 里确认，[PaletteColors] 读取。
     *
     * volatile：写可能来自后台计算完成的线程，读在主线程的取色点。
     */
    @Volatile
    private var active: Entry? = null

    /** 当前生效的色板（没有则为 null，取色会回落到主题属性）。 */
    fun active(): Entry? = active

    /** 直接取已算好的色板，不算。命中缓存或恰好是当前生效的那份才算命中。 */
    fun paletteFor(key: Key): SeedPalette? = cache[key] ?: active?.takeIf { it.key == key }?.palette

    /** 把某份色板设为当前生效（[BaseActivity] 在确认后调用）。顺手写进缓存。 */
    fun activate(
        key: Key,
        palette: SeedPalette,
    ) {
        synchronized(lock) { cache[key] = palette }
        active = Entry(key, palette)
    }

    /** 清掉当前生效的色板：非自定义种子（预设 / 系统取色）时用。 */
    fun clearActive() {
        active = null
    }

    /** 纯计算，不含状态；抽出来是为了让单测能直接覆盖。 */
    fun compute(key: Key): SeedPalette =
        SeedPaletteGenerator.generate(
            key.seed,
            key.style,
            key.isDark,
            SeedPaletteGenerator.CONTRAST_STANDARD,
        )

    /**
     * 确保 [key] 的色板算好。
     *
     * 已在缓存里 → 立刻用已算好的值回调（**在调用线程**，不切线程）。
     * 未在缓存里 → 提交后台计算，算完（或失败时）在**后台线程**回调。
     * 同一个键重复调用只会算一次：后来的调用方挂在 [waiters] 上等同一份结果。
     *
     * 失败（计算抛异常）时不回调：宁可一直用回落色板，也不能让调用方在
     * 「色板永远算不出来」的情况下反复重建页面。
     */
    fun request(
        key: Key,
        onReady: (SeedPalette) -> Unit,
    ) {
        val ready = cache[key]
        if (ready != null) {
            onReady(ready)
            return
        }
        // 登记 waiter 与认领计算必须在同一把锁里，且与后台任务的「发布」互斥：
        // 否则并发调用可能把回调挂到已被任务摘走的列表上（inFlight 也被清掉了，
        // 于是又提交一份重复任务），这个回调就永远等不到结果。
        val claim =
            synchronized(lock) {
                val published = cache[key]
                if (published != null) {
                    Claim.Published(published)
                } else {
                    waiters.computeIfAbsent(key) { CopyOnWriteArrayList() }.add(onReady)
                    if (inFlight.add(key)) Claim.Compute else Claim.Wait
                }
            }
        when (claim) {
            is Claim.Published -> {
                // 回调放在锁外，避免用户回调持锁。
                onReady(claim.palette)
                return
            }

            Claim.Wait -> {
                return
            }

            Claim.Compute -> {
                // 自己去算，见下方 Bg.run
            }
        }
        val submitted =
            Bg.tryRun {
                val computed =
                    runCatching { compute(key) }
                        .onFailure { AppLog.e(TAG, "色板计算失败：$key", it) }
                        .getOrNull()
                val pending =
                    synchronized(lock) {
                        if (computed != null) {
                            // 条目上限：风格选择页会一次算出「9 风格 × 当前种子 × 明暗」，用户多换
                            // 几次种子后缓存会持续增长。超限就整体清掉重新积累——最坏多算一次。
                            if (cache.size >= MAX_CACHED_PALETTES) cache.clear()
                            cache[key] = computed
                        }
                        inFlight.remove(key)
                        waiters.remove(key).orEmpty()
                    }
                if (computed == null) return@tryRun
                pending.forEach { callback ->
                    runCatching { callback(computed) }
                        .onFailure { AppLog.e(TAG, "色板回调失败", it) }
                }
            }
        if (!submitted) {
            // 线程池拒绝了任务（队列满 / 池已关闭）：清掉认领，否则这个键会永远卡在
            // inFlight 里，之后所有 request(key) 都会挂在 waiters 上等不到结果。
            synchronized(lock) {
                inFlight.remove(key)
                waiters.remove(key)
            }
        }
    }

    /** [request] 在锁内决定的三条路：命中缓存直接回调、等别人算、自己算。 */
    private sealed interface Claim {
        class Published(
            val palette: SeedPalette,
        ) : Claim

        data object Compute : Claim

        data object Wait : Claim
    }

    /**
     * 冷启动预热：把当前设置对应的色板先算出来，让首个页面直接命中缓存。
     *
     * 只填充缓存、不改变 [active]（那是 [BaseActivity] 按页面配置确认的事）：
     * 明暗两套都预热的场景下，最后算完的那套不一定就是当前配置要用的。
     * 调用方不关心结果；失败时页面会走回落色板并在需要时重新 [request]。
     */
    fun warm(
        seed: Int,
        style: PaletteStyle,
        isDark: Boolean,
    ) {
        request(Key(seed, style, isDark)) { /* 只预热缓存，不需要回调 */ }
    }

    /** 测试用：清空缓存与当前生效项。 */
    internal fun resetForTest() {
        synchronized(lock) {
            cache.clear()
            inFlight.clear()
            waiters.clear()
            active = null
        }
    }

    private const val TAG = "PaletteState"

    /** 缓存上限（份）。一份色板 27 个 Int，上限 64 份约 100 KB 量级。 */
    private const val MAX_CACHED_PALETTES = 64
}
