package com.coda.mobileui.core

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 皮肤库。
 *
 * 内置的五份形象是 critter（https://github.com/Brayn-Studio/critter，MIT）原样搬来的 manifest，
 * 放在 assets/pet/ 下，文件名即形象名。Clawd 是它的默认形象（Claude Code 的吉祥物，
 * 形象版权归 Anthropic）；小芽 Sprig、团子 Mochi、啾啾 Peep、刺球 Bristle 是该项目原创。
 *
 * 这里不再自造任何像素：要改形象就改 manifest，代码不认识具体部件名。
 */
object PetSkins {
    private const val TAG = "PetSkins"

    /** 队列饱和被拒后的重试间隔。 */
    private const val RETRY_DELAY_MS = 500L

    /** 被拒后最多重试多少次：防止队列长期饱和时无限重排。 */
    private const val MAX_RETRIES = 3

    /** 空库时自动重载的最小间隔：避免每帧都压队列。 */
    private const val EMPTY_RELOAD_INTERVAL_MS = 5_000L

    /**
     * 空库重载等待的轮询预算：覆盖整个限频窗口（ceil(window/step)），OCR #922 high。
     *
     * 多留 1 次余量：postDelayed 偶尔会比预期早一毫秒触发，恰好卡在窗口边界时
     * 不至于把本来该触发重载的那次轮询判成超预算。
     */
    private const val EMPTY_RELOAD_POLL_BUDGET = ((EMPTY_RELOAD_INTERVAL_MS + RETRY_DELAY_MS - 1) / RETRY_DELAY_MS).toInt() + 1

    /** 单份自定义 manifest 的大小上限：超过就拒读，防超大文件拖出 OOM。 */
    private const val MAX_MANIFEST_BYTES = 1 shl 20

    /** assets 下的七个内置形象，顺序与原项目设置页一致。 */
    private val BUILTIN = listOf("clawd", "sprig", "mochi", "peep", "bristle", "deepy", "whalegirl")

    /** 原项目没给 clawd 写 title，设置里就叫它 Clawd。 */
    private val TITLE_OVERRIDE = mapOf("clawd" to "Clawd")

    @Volatile
    private var cache: List<PetSkin>? = null

    /**
     * 已成功完成过一次**非空**内置加载。全失败的空结果不置这个标志（OCR #922 medium）：
     * 那多半是瞬时 IO 失败，记死会让缓存整场会话粘在空列表上，设置页的「重新读取」
     * 也救不回来。空结果时 load() 会在后台重试；resolveCooperatively 走 published
     * 空列表短路，不会在主线程反复读盘。
     */
    @Volatile
    private var builtinLoaded = false

    /**
     * 上次「全部内置资产加载失败」的时间（elapsedRealtime）；0 表示没有失败记录。
     *
     * 在 [load] 的 loadLock 下写入，[maybeReloadEmpty] 在锁外读取。
     * 内置全失败但自定义皮肤解析成功时 published
     * 非空，若不限频，每次后台 load() 都会把 7 份内置资产重新打开一遍再合并
     * （OCR #922 medium）。与 [EMPTY_RELOAD_INTERVAL_MS] 同一窗口限频。
     */
    @Volatile
    private var builtinFailedAt = 0L

    /** 最近一次后台加载完成的结果：主线程 [all]/[resolve] 只读这一份（#922）。 */
    @Volatile
    private var published: List<PetSkin>? = null

    /** 上次因空库触发自动重载的时间：限频用（OCR #922 medium）。 */
    @Volatile
    private var lastEmptyReloadAt = 0L

    /**
     * 上次记录「空库交付占位」告警的时间：节流用，避免每次交互都刷日志（OCR #922 low）。
     *
     * resolveCooperatively 首提交可能来自任意线程（只有重试 post 到主线程），
     * 用 AtomicLong + CAS 做节流，避免 check-then-set 的竞态重复/漏记（OCR low）。
     */
    private val lastEmptyWarnAt = AtomicLong(0L)

    /** load() 的内部锁：用私有对象而不是 this，避免外部对单例加锁拖住 IO 段（OCR #922 low）。 */
    private val loadLock = Any()

    /**
     * 已经加载好的皮肤列表；从未加载过时返回 null（#922）。
     *
     * 纯内存读取，任何线程都能调，绝不触碰磁盘：给设置页这类「有就显示、没有就先画加载态」
     * 的调用方用，配合 [prime]/[allAsync] 在后台完成真正的加载。
     */
    fun cached(): List<PetSkin>? = published

    /** 默认形象：原项目的默认是 Clawd。 */
    val defaultId: String = "clawd"

    /**
     * 全部可用皮肤：七个内置 + filesDir/pet 下的自定义。
     *
     * 自定义 manifest 解析失败的会被跳过（不会让设置页炸掉）；id 与内置重名时优先用自定义那份。
     *
     * 线程契约（#922，已由本函数强制）：磁盘 I/O 只在后台线程发生。
     * 主线程调用**不会**读盘——直接返回内存里已发布的结果；还没加载完就返回空列表
     * 并记一条告警。因此主线程调用永远不会掉帧或 ANR，但可能暂时看不到皮肤，
     * 所以 UI 侧仍应优先用 [allAsync]（或先在后台 [prime]）。
     */
    fun all(ctx: Context): List<PetSkin> {
        if (isMainThread()) {
            published?.let { return it }
            if (PetSkinsThreadPolicy.warnMainThreadOnce()) {
                AppLog.w(TAG, "all() 在主线程调用：只返回内存缓存，磁盘加载已跳过（#922）")
            }
            // 缓存还没就绪：prime 可能从未调用，或被拒后已放弃重试。这里补一次
            // 限频的后台预热，否则主线程调用方整场会话都拿空列表、没有自愈路径
            // （OCR medium）。
            maybePrimeFromMainThread(ctx.applicationContext)
            return emptyList()
        }
        return load(ctx)
    }

    /** 上次主线程 [all] 兜底预热的时间：节流用，只在主线程读写（OCR medium）。 */
    private var lastFallbackPrimeAt = 0L

    /**
     * 主线程 [all] 在内存缓存未就绪时的兜底预热：限频调用 [prime]，
     * 避免渲染路径每帧都往队列压任务（OCR medium）。
     */
    private fun maybePrimeFromMainThread(app: Context) {
        val now = SystemClock.elapsedRealtime()
        if (lastFallbackPrimeAt != 0L && now - lastFallbackPrimeAt < EMPTY_RELOAD_INTERVAL_MS) return
        lastFallbackPrimeAt = now
        prime(app)
    }

    /**
     * [all] 的后台版本：协程调用方用这个，就不会误在主线程读盘（#922）。
     *
     * 用法：`lifecycleScope.launch { PetSkins.allAsync(this@Activity) }`。
     */
    suspend fun allAsync(ctx: Context): List<PetSkin> = withContext(Dispatchers.IO) { load(ctx) }

    /**
     * 进程内预热：在后台把皮肤库加载进内存，之后主线程的 [all]/[resolve] 直接命中缓存。
     *
     * 应用启动时调用一次即可；重复调用是廉价的（命中 [cache]/指纹节流）。
     *
     * 线程约定：任意线程可调。被拒后的延迟重试一律 post 到主线程（[mainHandler]），
     * 本方法不交付任何结果，也不会在调用线程上读盘（OCR #922 low）。
     */
    fun prime(ctx: Context) {
        val app = ctx.applicationContext
        // prime 被 Bg 拒绝时任务根本不会执行，连任务里的失败日志都打不出来：
        // 缓存整场会话都不会预热，之后每次主线程 all()/resolve() 都只拿得到空列表/占位皮肤
        // （OCR #922 medium）。用 tryRun 把「没排上队」这条信号打到调用方这一侧。
        if (!submitPrime(app)) {
            // 冷启动窗口正是队列最饱和的时刻：与 resolveCooperatively 对齐，
            // 被拒后按小预算延迟重试，而不是整场会话只拿占位（OCR #922 medium）。
            primeRetry(app, attempt = 0)
        }
    }

    /**
     * [prime] 的任务体：被拒返回 false，加载失败只记日志。
     *
     * prime 与 primeRetry 共用，避免预热逻辑与失败日志各写一遍后漂移（OCR #922 low）。
     */
    private fun submitPrime(app: Context): Boolean =
        Bg.tryRun {
            // 只兜 Exception：Error（OOM 等）到达不了这里——Bg 的工作线程包装
            // 已先一步捕获 Error 并记日志，本任务的失败/重试语义对其不生效
            // （OCR low：此前注释声称「Error 不吞」与实际行为不符）。
            try {
                load(app)
            } catch (e: Exception) {
                AppLog.w(TAG, "皮肤预热失败：${e.message ?: e.javaClass.simpleName}")
            }
        }

    /** [prime] 被拒后的延迟重试：预算同 [resolveCooperatively]，避免队列长期饱和时无限重排。 */
    private fun primeRetry(
        app: Context,
        attempt: Int,
    ) {
        if (attempt >= MAX_RETRIES) {
            AppLog.w(TAG, "皮肤预热任务仍未能排队，放弃重试")
            return
        }
        AppLog.w(TAG, "皮肤预热任务未能排队，稍后重试（第 ${attempt + 1} 次）")
        mainHandler.postDelayed(
            {
                // 复用 submitPrime：prime 与 primeRetry 共用同一段任务体与失败日志，
                // 不再各写一份（OCR #922 low）。
                val queued = submitPrime(app)
                if (!queued) primeRetry(app, attempt + 1)
            },
            RETRY_DELAY_MS,
        )
    }

    /**
     * 真正的加载路径：只允许在后台线程执行（调用方保证，[all] 已做主线程拦截）。
     */
    private fun load(ctx: Context): List<PetSkin> =
        // 缓存检查 + 内置加载 + published 发布必须在同一把锁下（OCR #922 high）：
        // load 的入口可以并发到达——allAsync 在 Dispatchers.IO、prime 与
        // resolveCooperatively 在 Bg 工作线程、all() 在任意后台线程。没有锁时
        // 两个线程会同时通过 cache 检查、重复加载资产，并把 cache/builtinLoaded/
        // published 三个写交错发布，读者可能看到 builtinLoaded=true 配半成品 cache。
        // 只在后台线程执行，锁实际上无竞争。
        synchronized(loadLock) {
            // 只有非空结果才缓存：全部内置资产读失败（空列表）多半是瞬时 IO 失败，
            // 记死会让缓存整场会话粘在空列表上，连设置页的「重新读取」也救不回来
            // （OCR #922 medium）。空结果每次 load() 重试——load() 只在后台线程执行，
            // 不会拖累主线程；resolveCooperatively 走的是 published 空列表短路，不会反复读盘。
            val builtin =
                cache?.takeIf { builtinLoaded } ?: run {
                    val loaded = ArrayList<PetSkin>(BUILTIN.size)
                    val now = SystemClock.elapsedRealtime()
                    // 全部内置资产刚失败过：窗口内不再重复打开 7 份资产（OCR #922 medium），
                    // 否则「内置全失败 + 自定义成功」时每次后台 load() 都会做一遍失败 IO。
                    if (builtinFailedAt != 0L && now - builtinFailedAt < EMPTY_RELOAD_INTERVAL_MS) {
                        loaded
                    } else {
                        for (name in BUILTIN) {
                            // 不能静默跳过：资产缺失时后面 resolve 会回落到默认皮肤并抛异常，
                            // 没有这里的日志就查不到是哪一个 manifest 坏的。
                            val skin =
                                try {
                                    loadAsset(ctx, name)
                                } catch (e: Exception) {
                                    AppLog.w(TAG, "内置皮肤 $name 加载失败：${e.message ?: e.javaClass.simpleName}")
                                    continue
                                }
                            loaded.add(skin)
                        }
                        if (loaded.isNotEmpty()) {
                            cache = loaded
                            builtinLoaded = true
                            builtinFailedAt = 0L
                        } else {
                            AppLog.w(TAG, "内置皮肤全部加载失败，暂不缓存空结果以便稍后重试")
                            builtinFailedAt = now
                        }
                        loaded
                    }
                }
            // 合并结果也要发布（#922）：主线程 all()/resolve() 读的是这一份，
            // 只发布内置部分的话自定义皮肤在主线程上永远看不见。
            // 发布与返回都用副本（OCR #922 low）：没有自定义皮肤时 mergeCustom 返回的
            // base 就是 cache 那个 ArrayList，published === cache；调用方原地改列表
            // 会同时污染 cache 与 published。
            val merged = mergeCustom(ctx, builtin)
            val snapshot = merged.toList()
            published = snapshot
            snapshot
        }

    private fun isMainThread(): Boolean = Looper.myLooper() === Looper.getMainLooper()

    /**
     * 自定义目录的指纹与解析结果、内置列表及合并结果一起发布（#820）。
     * 指纹没变就不用重新读盘解析；内置列表也没变时直接复用合并结果。
     */
    internal class CustomEntry(
        val signature: String,
        private val skins: List<PetSkin>,
        private val base: List<PetSkin>,
    ) {
        val merged = applyCustom(base, skins)

        // 内置加载从全失败恢复时，自定义指纹没有变：复用解析结果，但不能复用旧的合并列表。
        fun withBase(current: List<PetSkin>): CustomEntry = if (current == base) this else CustomEntry(signature, skins, current)
    }

    @Volatile
    private var customEntry: CustomEntry? = null

    /**
     * 指纹重扫的最小间隔：signatureOf 要 listFiles + 每文件两次 stat，
     * all()/resolve() 会被 UI 反复调用（#338），每次都重扫等于在主线程上
     * 连续打文件系统。节流窗口内沿用手头指纹；窗口外才真正重扫。
     */
    private const val SIGNATURE_THROTTLE_MS = 1_500L

    /**
     * 节流指纹状态：时间戳与签名一次性发布为一个不可变值，避免并发读取到
     * 「新时间戳 + 旧签名」的错位组合（OCR #820 的原子发布纪律）。
     */
    private class SignatureState(
        val at: Long,
        val value: String,
    )

    @Volatile
    private var signatureState: SignatureState? = null

    /** 节流窗口内的指纹缓存；窗口外重新 stat 目录。 */
    private fun signatureOfThrottled(dir: File): String {
        val now = SystemClock.elapsedRealtime()
        signatureState?.let { if (now - it.at < SIGNATURE_THROTTLE_MS) return it.value }
        val sig = signatureOf(dir)
        signatureState = SignatureState(now, sig)
        return sig
    }

    private fun signatureOf(dir: File): String {
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".json", true) } ?: return ""
        // 内容摘要也纳入指纹：只靠长度 + 修改时间时，保大小与 mtime 的改写会让
        // 指纹不变，mergeCustom 继续返回缓存，改过的皮肤永远不出现。
        return files.sortedBy { it.name }.joinToString("|") { f ->
            "${f.name}:${f.length()}:${f.lastModified()}:${f.inputStream().readBytes().contentHashCode()}"
        }
    }

    private fun mergeCustom(
        ctx: Context,
        base: List<PetSkin>,
    ): List<PetSkin> {
        val dir = File(ctx.filesDir, "pet")
        if (!dir.isDirectory) return base
        val sig = signatureOfThrottled(dir)
        customEntry?.takeIf { it.signature == sig }?.let { cached ->
            val entry = cached.withBase(base)
            if (entry !== cached) customEntry = entry
            return entry.merged
        }
        val custom = ArrayList<PetSkin>()
        dir
            .listFiles { f -> f.isFile && f.name.endsWith(".json", true) }
            ?.sortedBy { it.name }
            ?.forEach { file ->
                // 超大 manifest 直接拒读：readText 无上限，一个膨胀的自定义文件
                // 就能把解析路径拖进 OOM（那属于 Error，不能当普通解析失败吞掉）。
                if (file.length() > MAX_MANIFEST_BYTES) {
                    AppLog.w(TAG, "自定义皮肤 ${file.name} 过大（${file.length()} B），跳过")
                    return@forEach
                }
                try {
                    PetSkin.fromJson(file.readText())
                } catch (e: Exception) {
                    // 解析失败不能静默（OCR low #829）：加载期校验让一批以前能解析的
                    // 自定义皮肤开始抛异常，用户只会看到它从列表里消失，却查不到原因。
                    // 只捕 Exception：OOM/StackOverflow 这类 Error 要如实抛出，不能
                    // 记条日志就当成「这份皮肤坏了」。
                    AppLog.w(TAG, "自定义皮肤 ${file.name} 解析失败：${e.message}")
                    return@forEach
                }
                    // 同 id 去重（文件名排序后先到先得）：重复 id 会让皮肤列表
                    // 出现重复条目，选择状态也会不一致。
                    .let { parsed ->
                        if (custom.none { it.id == parsed.id }) {
                            custom.add(parsed)
                        } else {
                            AppLog.w(TAG, "自定义皮肤 id 重复，跳过 ${file.name}：${parsed.id}")
                        }
                    }
            }
        // 解析完成后一次性发布签名+列表+合并结果，指纹未变时三次调用返回同一实例。
        val entry = CustomEntry(sig, custom, base)
        customEntry = entry
        return entry.merged
    }

    /** 自定义覆盖同 id 的内置项，其余追加在后。 */
    private fun applyCustom(
        base: List<PetSkin>,
        custom: List<PetSkin>,
    ): List<PetSkin> {
        if (custom.isEmpty()) return base
        val out = ArrayList<PetSkin>(base.size + custom.size)
        for (skin in base) {
            out.add(custom.firstOrNull { it.id == skin.id } ?: skin)
        }
        custom.filter { c -> base.none { it.id == c.id } }.forEach { out.add(it) }
        return out
    }

    /**
     * 按 id 取皮肤；找不到退回默认（Clawd），再找不到退回第一份。
     *
     * 与 [all] 同一线程契约（#922）：主线程调用不读盘，只用已发布的内存结果。
     * 主线程且缓存尚未就绪时返回 [placeholder]，调用方应在后台结果到达后重新 resolve。
     */
    fun resolve(
        ctx: Context,
        id: String,
    ): PetSkin {
        val list = all(ctx)
        return pick(list, id)
            ?: run {
                // 主线程且还没加载完：不能读盘，也不能抛——给一份空白皮肤，
                // 让 UI 先按默认网格布局，等后台结果到了再换（#922）。
                // 与 [all] 共用同一条一次性告警：主线程误用 resolve 同样是掉帧前兆，
                // 之前这里静默返回占位，文档承诺的误用信号对 resolve 路径完全失效。
                if (isMainThread()) {
                    // 独立的一次性标志：all() 已先消费掉 warnMainThreadOnce，
                    // 再共用它的话这条 resolve 专属日志永远打不出来（OCR #922 low）。
                    if (PetSkinsThreadPolicy.warnResolveOnce()) {
                        // 区分「还没加载完」与「加载完但确实为空」（内置资产全读失败）：
                        // 两种状态都返回占位，但排查方向完全不同（OCR #922 low）。
                        val state = if (cached() == null) "缓存未就绪" else "皮肤库为空"
                        AppLog.w(TAG, "resolve() 在主线程调用且$state：返回占位皮肤（#922）")
                    }
                    return placeholder
                }
                try {
                    loadAsset(ctx, defaultId)
                } catch (e: Exception) {
                    // 内置资产随包提供，走到这里说明打包已经坏了。带上皮肤名抛出去，
                    // 比让上层看到一个没有上下文的 IO 异常更容易定位。
                    AppLog.e(TAG, "默认皮肤 $defaultId 加载失败", e)
                    throw IllegalStateException("内置皮肤资源缺失：$defaultId", e)
                }
            }
    }

    /**
     * 主线程友好的 resolve：皮肤库已就绪时同步交付，否则在后台解析后回调（#922）。
     *
     * `onReady` 一定在主线程执行；参数是解析结果。皮肤库已经预热过时，
     * 缓存命中会让 [resolve] 立刻返回正确结果——此时仍在主线程回调里交付，
     * 但不会读盘，调用方无需区分两条路径。
     *
     * 交付占位皮肤的情形只有一种：皮肤库已加载但为空（内置资产全坏）。
     * 占位是空调色板，套到已渲染的宠物上会让它凭空消失——调用方必须用
     * [PetSkinsThreadPolicy.shouldApply] 过滤，视图已有真实形象时跳过这次结果。
     *
     * 任务被队列拒绝时不会立即调用 [onReady]，而是按本次请求自己的预算延迟重试
     * （最多 [MAX_RETRIES] 次），重试仍被拒则放弃。调用方不应依赖「一定会收到回调」。
     * [isCancelled] 会在重试前先问一次，调用方已作废的请求不再入队。
     *
     * 结果可能在视图尚未挂载或已 detach 时到达：往视图上写皮肤是幂等的，挂载后照常
     * 显示，所以调用方**不需要**用 `isAttachedToWindow` 过滤；需要防的是迟到的旧结果，
     * 那由各调用方的请求令牌（如 PetBar/PetStageView 的 skinToken）负责。
     */
    fun resolveCooperatively(
        ctx: Context,
        id: String,
        isCancelled: () -> Boolean,
        onReady: (PetSkin) -> Unit,
    ) {
        resolveCooperativelyRetry(ctx, id, onReady, attempt = 0, isCancelled = isCancelled)
    }

    private fun resolveCooperativelyRetry(
        ctx: Context,
        id: String,
        onReady: (PetSkin) -> Unit,
        attempt: Int,
        isCancelled: () -> Boolean,
    ) {
        // 提交前也问一次：刚作废的请求别再占队列槽位（重试路径已各自检查，这里是首提交）。
        if (isCancelled()) return
        // 绝大多数调用走这条：皮肤库已经在内存里，直接交付。
        // 纯内存读取，不切线程、不排队，也就不会因为 Bg 队列饱和而丢任务（#922）。
        cached()?.let { list ->
            pick(list, id)?.let { skin ->
                // 快路径不切线程：调用方不在主线程时也要保证 onReady 落在主线程。
                deliver(skin, onReady)
                return
            }
        }
        val app = ctx.applicationContext
        // 慢路径只在皮肤库还没就绪（或内置资产全坏、published 是空列表）时才会走到，
        // 而这正是 Bg 队列最可能饱和的启动窗口。空列表期间往已饱和的队列继续压解析
        // 任务也变不出皮肤；真正的重试走 allAsync（设置页的「重新读取」）重新 load()。
        if (cached()?.isEmpty() == true) {
            // 空库期间先交付占位让调用方走完首次布局。调用方必须用
            // [PetSkinsThreadPolicy.shouldApply] 拦一次：已渲染真实形象时采纳占位
            // 会把宠物清空（OCR #922 high）。
            // 告警节流：空库会持续被渲染路径反复命中，逐次打日志会淹掉有用信息（OCR #922 low）。
            val nowWarn = SystemClock.elapsedRealtime()
            val prevWarn = lastEmptyWarnAt.get()
            if (nowWarn - prevWarn >= EMPTY_RELOAD_INTERVAL_MS && lastEmptyWarnAt.compareAndSet(prevWarn, nowWarn)) {
                AppLog.w(TAG, "皮肤库已加载但为空，交付占位皮肤：$id")
            }
            deliver(placeholder, onReady)
            // 空库可能是启动时瞬时 IO 失败；限频重载，成功后把结果送回本次请求的调用方
            // （OCR #922 medium）。调用方通常只请求一次，不送回就永远停在占位。
            maybeReloadEmpty(app, attempt = 0) {
                if (!isCancelled()) resolveCooperativelyRetry(app, id, onReady, attempt, isCancelled)
            }
            return
        }
        // 队列满被拒绝时**不交付占位皮肤**（OCR #922 high）：占位皮肤是空调色板，
        // 交付出去会把已经显示真实形象的视图清空（CodaBotAvatar 变成纯底色，
        // PetBar/PetStageView 的宠物直接消失），与消费方注释承诺的
        // 「期间沿用当前皮肤，不闪空白」冲突。未接受时保持现状，
        // 由调用方下一次 bind/applySkin 或 PetView 的挂载自愈重试。
        // 任务体里先做重活，再回主线程交付（OCR #922 high）：只 post 不解析时，
        // safeResolve 会跑在主线程，而主线程按策略不读盘、只能拿到占位皮肤，
        // 结果「慢路径」永远解析不出任何真实皮肤。
        val queued =
            Bg.tryRun {
                val skin = safeResolve(app, id)
                if (skin != null) {
                    deliver(skin, onReady)
                } else {
                    // 解析失败不当作终态：占位会被 shouldApply 滤掉、本次请求静默结束，
                    // 皮肤会一直空白。按预算重试，下次 IO 很可能就成功了（OCR #922 medium）。
                    scheduleResolveRetry(app, id, onReady, attempt, isCancelled, "结果为空")
                }
            }
        if (!queued) {
            // 启动窗口正是队列最饱和的时刻：被拒之后调用方通常不会再主动 bind/applySkin，
            // 只靠日志的话宠物会整场会话停在空白占位（OCR #922 medium）。延迟重试，
            // 队列缓过来之后自然能解析出真实皮肤。
            scheduleResolveRetry(app, id, onReady, attempt, isCancelled, "未能排队")
        }
    }

    /**
     * 慢路径失败（队列被拒 / 解析异常）后的延迟重试。
     *
     * 重试预算按**本次请求**计数（attempt 参数），不能用全局计数器：
     * 多个调用方/多个皮肤 id 共享一个计数器时，一方的成功会把另一方的预算清零，
     * 一方被拒会吃掉另一方的预算（OCR #922 high）。
     */
    private fun scheduleResolveRetry(
        app: Context,
        id: String,
        onReady: (PetSkin) -> Unit,
        attempt: Int,
        isCancelled: () -> Boolean,
        reason: String,
    ) {
        if (attempt < MAX_RETRIES) {
            AppLog.w(TAG, "皮肤解析任务$reason，稍后重试（$id，第 ${attempt + 1} 次）")
            mainHandler.postDelayed(
                {
                    // 重试前先问一次：调用方已作废（令牌变了/视图销毁）就别再压队列了。
                    if (!isCancelled()) {
                        resolveCooperativelyRetry(app, id, onReady, attempt + 1, isCancelled)
                    }
                },
                RETRY_DELAY_MS,
            )
        } else {
            AppLog.w(TAG, "皮肤解析任务$reason，放弃重试：$id")
        }
    }

    /** 在后台线程解析；失败返回 null（由调用方决定重试），不把异常抛给渲染路径。 */
    private fun safeResolve(
        app: Context,
        id: String,
    ): PetSkin? =
        try {
            resolve(app, id)
        } catch (e: Exception) {
            AppLog.e(TAG, "解析皮肤 $id 失败", e)
            null
        }

    /** 把结果投递到主线程，保证 `onReady` 始终在主线程执行。 */
    private fun deliver(
        skin: PetSkin,
        onReady: (PetSkin) -> Unit,
    ) {
        if (isMainThread()) onReady(skin) else mainHandler.post { onReady(skin) }
    }

    // 预热失败后即使还没提交过重载，load 也会在内置资产的限频窗口内跳过重读。
    // 两个窗口都结束后再入队，否则唯一一次重载会白跑，调用方一直停在占位。
    internal fun emptyReloadWaitMs(
        now: Long,
        lastReloadAt: Long,
        failedAt: Long,
    ): Long {
        val lastAttempt = maxOf(lastReloadAt, failedAt)
        return if (lastAttempt == 0L) 0L else (EMPTY_RELOAD_INTERVAL_MS - (now - lastAttempt)).coerceAtLeast(0L)
    }

    /**
     * 空库时的限频重载（OCR #922 medium）。
     *
     * 内核只在调用方再来要皮肤时才触发重载；空库若是启动时瞬时 IO 失败，
     * 不主动再读一次就整场会话停在占位。限频避免每帧都往队列压任务。
     * 重载成功（非空）时在主线程回调 [onReloaded]，让发起方重新解析拿到真实皮肤。
     */
    private fun maybeReloadEmpty(
        app: Context,
        attempt: Int,
        poll: Int = 0,
        onReloaded: () -> Unit,
    ) {
        // 别的调用方可能已经重载成功：纯内存检查，先于限频判断（OCR #922 medium）。
        if (cached()?.isNotEmpty() == true) {
            mainHandler.post(onReloaded)
            return
        }
        val wait = emptyReloadWaitMs(SystemClock.elapsedRealtime(), lastEmptyReloadAt, builtinFailedAt)
        if (wait > 0) {
            // 限频窗口还没过：轮询间隔封顶在 RETRY_DELAY_MS，别让等待方干等整个窗口
            // （OCR #922 medium：限频静默返回会让这次请求永远停在占位）。
            // 轮询预算必须按整个限频窗口计算（ceil(window/step)）：复用 MAX_RETRIES=3
            // 时 3×500ms=1.5s 在 5s 的窗口内就耗尽，重载永远不会为本次请求触发，
            // 宠物一直停在空白占位（OCR #922 high）。
            // 轮询受预算约束，否则空库期间会留下一条永不结束的 postDelayed 链，
            // 一直扣住 onReloaded 与调用方闭包（OCR #922 medium）。
            if (poll >= EMPTY_RELOAD_POLL_BUDGET) {
                AppLog.w(TAG, "空库重载等待超出轮询预算，放弃本次轮询")
                return
            }
            mainHandler.postDelayed(
                { maybeReloadEmpty(app, attempt, poll + 1, onReloaded) },
                minOf(wait, RETRY_DELAY_MS),
            )
            return
        }
        val queued =
            Bg.tryRun {
                // 只兜 Exception：与 Bg 的线程池策略一致，Error 不吞（OCR #922 low）。
                // 重载完成仍为空时记一条日志（节流由限频窗口保证），
                // 否则这次请求会静默停在占位、没有任何说明（OCR #922 low）。
                try {
                    val merged = load(app)
                    if (merged.isNotEmpty()) {
                        mainHandler.post { onReloaded() }
                    } else {
                        AppLog.w(TAG, "空库重载完成但结果仍为空，本次请求保持占位")
                    }
                } catch (e: Exception) {
                    AppLog.w(TAG, "空库重载失败：${e.message ?: e.javaClass.simpleName}")
                }
            }
        if (queued) {
            lastEmptyReloadAt = SystemClock.elapsedRealtime()
        } else if (attempt < MAX_RETRIES) {
            // 队列饱和：不消耗限频窗口，按重试预算稍后重试（OCR #922 high）。
            AppLog.w(TAG, "空库重载任务未能排队，稍后重试（第 ${attempt + 1} 次）")
            mainHandler.postDelayed({ maybeReloadEmpty(app, attempt + 1, onReloaded = onReloaded) }, RETRY_DELAY_MS)
        } else {
            AppLog.w(TAG, "空库重载任务仍未能排队，放弃重试")
        }
    }

    private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }

    /** 在给定列表里按 id 挑选：精确命中 → 默认形象 → 第一份。 */
    private fun pick(
        list: List<PetSkin>,
        id: String,
    ): PetSkin? = list.firstOrNull { it.id == id } ?: list.firstOrNull { it.id == defaultId } ?: list.firstOrNull()

    /**
     * 皮肤库还没加载完时的占位皮肤（#922）。
     *
     * 不是「假的默认形象」而是空骨架：网格尺寸与内置一致（18×10），
     * 所以首帧布局不会跳；调色板为空 → 一个像素都不画，用户看不到错误的形象，
     * 后台结果一到就被真正的皮肤替换。
     */
    internal val placeholder: PetSkin by lazy {
        PetSkin(
            schema = 2,
            id = defaultId,
            title = "Clawd",
            tickMs = 60,
            cols = 18,
            rows = 10,
            palette = emptyMap(),
            parts = emptyMap(),
            poses = emptyMap(),
            glyphs = emptyMap(),
            clips = emptyMap(),
            effects = emptyMap(),
            accessories = emptyMap(),
            states = emptyMap(),
            interactions = PetInteractions.EMPTY,
            props = emptyMap(),
        )
    }

    /**
     * 有上限地读取资产：边读边累计字节数，超过 [MAX_MANIFEST_BYTES] 立即抛错，
     * 避免 readText 直接物化一个无界字符串（内置资产一旦膨胀就 OOM）。
     *
     * 先按字节收进 [ByteArrayOutputStream]，读完再整体按 UTF-8 解码。不要改成往
     * StringBuilder 里 append(buf, 0, n)：那个重载并不存在，Kotlin 会解析到
     * `append(Object)` 的可变参数版本，把字节数组写成 `[B@1a2b3c` 这样的标识串，
     * 之后 fromJson 必然解析失败（见 #921 的回归）。同样也不能把字节逐个当字符
     * 追加——内置 manifest 里有中文 title，按字节截断会解出乱码。
     */
    private fun readAssetLimited(
        ctx: Context,
        path: String,
    ): String = ctx.assets.open(path).use { readBoundedUtf8(it, MAX_MANIFEST_BYTES, path) }

    /**
     * 有界 UTF-8 读取的实体（#921）：超过 [limit] 立即抛错，绝不先把整份内容读进内存。
     * 抽成 internal 是为了能在 JVM 单测里直接喂各种尺寸的流，不必伪造 AssetManager。
     */
    internal fun readBoundedUtf8(
        input: InputStream,
        limit: Int,
        path: String,
    ): String {
        val bytes = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            // 先判上限再落盘：超限时连这一块都不追加，内存占用不随资产大小增长。
            if (total > limit) {
                throw IOException("$path 超过大小上限（$limit B）")
            }
            bytes.write(buf, 0, n)
        }
        return bytes.toByteArray().decodeToString()
    }

    /** 读一份内置 manifest。读不到是真错误（assets 应该随包提供），抛出来便于定位。 */
    private fun loadAsset(
        ctx: Context,
        name: String,
    ): PetSkin {
        val raw = readAssetLimited(ctx, "pet/$name.json")
        val skin = PetSkin.fromJson(raw)
        val title = TITLE_OVERRIDE[name]
        return if (title != null && skin.title == skin.id) {
            // 原项目 clawd 只有 name 没有 title，标题会退回 name；这里补成 Clawd。
            // data class 的 copy 只改 title：逐字段重建会在新增字段时静默丢数据。
            skin.copy(title = title)
        } else {
            skin
        }
    }
}

/**
 * 皮肤库的线程策略（#922）。
 *
 * 抽成独立的纯函数是为了能在单元测试里覆盖：真机之外没法伪造 Looper，
 * 但「主线程要不要读盘」「告警只打一次」这两个决定本身与 Android 无关。
 */
internal object PetSkinsThreadPolicy {
    private val warned = AtomicBoolean(false)
    private val warnedResolve = AtomicBoolean(false)

    /** 主线程误用只记一条日志：渲染路径可能每帧都调，逐次刷日志会淹掉有用的信息。 */
    fun warnMainThreadOnce(): Boolean = warned.compareAndSet(false, true)

    /**
     * [com.coda.mobileui.core.PetSkins.resolve] 专用的误用告警（OCR #922 low）。
     *
     * 与 [warnMainThreadOnce] 分开计数：resolve() 会先调 all()，后者已经消费了
     * 共享的一次性标志，再共用的话这条 resolve 专属日志永远打不出来。
     */
    fun warnResolveOnce(): Boolean = warnedResolve.compareAndSet(false, true)

    /**
     * 这次交付是否应当被视图采纳。
     *
     * 占位皮肤是空调色板，套到已显示真实形象的视图上会让宠物/头像凭空消失
     * （OCR #922 high）。规则：占位只用于「还没有真实形象」的首次布局；
     * 任何真实皮肤一律采纳（包括解析失败后重试成功的那次）。
     */
    fun shouldApply(
        current: PetSkin?,
        next: PetSkin,
    ): Boolean = !isBlank(next) || current === null || isBlank(current)

    /**
     * 这份皮肤是否「空到什么都画不出来」。
     *
     * 不能只比引用（`next !== PetSkins.placeholder`）：PetSkin 是 data class，
     * 值相等的副本（反序列化重建、或合法解析出的空调色板）会绕过过滤，
     * 把已渲染的真实形象清空——正是 shouldApply 要防的场景（OCR #922 medium）。
     * 空骨架的判据是所有影响可见输出的集合都为空：调色板、部件、姿态、字形、
     * 片段、特效、挂件、状态与道具（OCR #922 low：只看前三项会把只有字形/特效/
     * 挂件的合法皮肤误判成空骨架而永不采纳）。
     */
    internal fun isBlank(skin: PetSkin): Boolean =
        skin.palette.isEmpty() &&
            skin.parts.isEmpty() &&
            skin.poses.isEmpty() &&
            skin.glyphs.isEmpty() &&
            skin.clips.isEmpty() &&
            skin.effects.isEmpty() &&
            skin.accessories.isEmpty() &&
            skin.states.isEmpty() &&
            skin.props.isEmpty()
}

/**
 * 皮肤请求令牌（OCR #922 low）。
 *
 * 把「自增令牌 → resolveCooperatively(isCancelled) → 只有最新请求才落地」收在一处，
 * 避免 PetBar/PetStageView/CodaBotAvatar/PetView 各自复制一份守卫。视图只需在
 * [request] 里写「采纳」逻辑；作废在途请求（视图隐藏、owner 已注入真实皮肤）调 [invalidate]。
 * 只在主线程使用（与各视图的 UI 状态一致）。
 */
internal class SkinRequest {
    /**
     * 代际令牌。
     *
     * 约定：request()/invalidate() 只在主线程调用；`++token` 是非原子的读改写，
     * 其正确性完全依赖这条主线程独占约定，没有断言兜底（OCR #922 low）。
     * [isCancelled] 会在 resolveCooperatively 的后台线程/重试链里求值，故加
     * @Volatile 只保证后台线程读到最新值（可见性），不提供原子性（OCR #922 medium）。
     */
    @Volatile
    private var token = 0

    /**
     * 发起一次请求；只有最新一次请求、且通过 [PetSkinsThreadPolicy.shouldApply]
     * 的结果才会交给 [apply]。
     *
     * 采纳规则收在这里，各视图不再各自复制 `shouldApply` 守卫——漏掉一次就会把
     * 占位皮肤（空调色板）套到已渲染真实形象的视图上，宠物凭空消失（OCR #922 high）。
     */
    fun request(
        ctx: Context,
        skinId: String,
        current: () -> PetSkin?,
        apply: (PetSkin) -> Unit,
    ) {
        val t = ++token
        PetSkins.resolveCooperatively(
            ctx.applicationContext,
            skinId,
            isCancelled = { t != token },
        ) { skin ->
            if (t == token && PetSkinsThreadPolicy.shouldApply(current(), skin)) apply(skin)
        }
    }

    /** 作废在途请求。 */
    fun invalidate() {
        ++token
    }
}
