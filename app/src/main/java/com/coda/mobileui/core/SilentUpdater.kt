package com.coda.mobileui.core

import android.content.Context
import androidx.annotation.VisibleForTesting
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * 启动时的静默更新：有摘要时后台下载；没有摘要时只提示，等用户确认后再下载。
 *
 * 为什么不直接弹卡片问：用户每次启动都会被问一遍「要不要更新」，而多数时候
 * 他正急着用应用。反过来，等用户主动去设置里点检查，又很可能已经过了很久。
 * 折中做法是——后台悄悄下好，等到合适的时候只需要用户点一下「安装」。
 *
 * 三条约束：
 *
 * 1. **同一进程只跑一次**。启动、切回前台、设置页恢复都可能触发检查，
 *    没有这道闸门就会出现多个下载线程抢同一个 .part 文件。
 * 2. **失败不重试、不提示**。静默路径的失败对用户没有意义（多半是弱网），
 *    下个版本再查即可；把错误弹出来反而制造焦虑。
 * 3. **不覆盖用户在下载的东西**。UpdateInstaller.download 只复用相同版本、相同摘要的文件。
 */
internal object SilentUpdater {
    private const val TAG = "SilentUpdater"

    /** 正在跑（或已跑过）的标记。跨启动不做持久化：每次冷启动都算新机会。 */
    private val started = AtomicBoolean(false)

    /**
     * 是否有流程正在跑。started 锁住不等于在跑：流程失败后闸门也会一直锁着
     * （约束 2「失败不重试」），所以 takeReady 复位闸门前要单独确认这个标记。
     */
    private val inFlight = AtomicBoolean(false)

    /**
     * takeReady 清失效快照时若恰有流程在跑，会推迟 started 复位并置此标记，
     * 要求该流程结束后补课：否则该流程一旦失败（未发布新包），started 会永久
     * 为 true，本进程再也无法重新下载（OCR #819 的重试意图被锁死）。
     */
    private val retryPending = AtomicBoolean(false)

    /**
     * 已经下好、可以安装的包。
     *
     * 结果与文件必须成对发布：拆成两个 volatile 字段时，读者可能看到不成对的组合，
     * 而且每个调用点都要自己重建「是否仍然有效」这个判断，三处写法各不相同。
     */
    data class Ready(
        val result: UpdateChecker.Result,
        val file: File,
    ) {
        /** 包还在且非空才算可用（系统清理缓存后文件可能已消失）。 */
        fun usable(): Boolean = usableApk(file)
    }

    /** 最近一次后台下载完成的包；单个引用发布，保证成对可见。 */
    private val readyRef = AtomicReference<Ready?>()

    /** 标题和安装按钮共用一次快照。缺少摘要时无法确认是同一个包，交回常规下载流程。 */
    fun readyFor(candidate: UpdateChecker.Result): UpdateInstaller.Apk? {
        val (cached, file) = takeReady() ?: return null
        if (cached.versionCode != candidate.versionCode || cached.channel != candidate.channel) return null
        val digest = candidate.sha256?.takeIf { it.isNotBlank() } ?: return null
        if (!digest.equals(cached.sha256, ignoreCase = true)) return null
        return UpdateInstaller.Apk(file, candidate.versionCode, candidate.channel, digest)
    }

    /** 上一次静默流程的结论，用于排查（不上界面）。 */
    @Volatile
    var lastOutcome: String = ""
        private set

    /**
     * 查一次并在需要时下载。
     *
     * 同步执行，必须放后台线程（主线程调用会被直接拒绝并记 error）；
     * 结果通过 [onReady] 回调交出，无结果时不回调。
     *
     * @param onReady 在主线程提示更新。无摘要时文件为 null，交由用户确认下载。
     */
    fun checkAndFetch(
        ctx: Context,
        onReady: ((UpdateChecker.Result, File?) -> Unit)? = null,
    ) {
        // 契约是同步阻塞、必须后台线程（否则主线程会 ANR / NetworkOnMainThreadException）。
        // 在代码里强制，而不是只靠 KDoc；放在闸门之前：拒绝不算跑过，闸门保持打开。
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            lastOutcome = "在主线程调用，已拒绝"
            AppLog.e(TAG, "checkAndFetch 必须在后台线程调用")
            return
        }

        if (!started.compareAndSet(false, true)) {
            // 已经跑过：如果上次下好了，这次直接把它交出去，不重复下载。
            // 有效性判定统一走 Ready.usable()，不再各调用点各写一套。
            val cached = readyRef.get()
            if (cached != null && !cached.usable()) {
                // 文件被系统清理是瞬态原因：清掉失效快照后本线程继续走完整流程，
                // 否则 started 永远为 true，本进程再也无法重新下载（与 takeReady
                // 里 OCR #819 的处理意图一致）。下载按版本号命名，天然幂等。
                // 但接手必须排他：有流程在跑时绝不能再起一个下载去抢同一个
                // .part 文件；CAS 清理也必须赢——两个线程同时读到这份 stale
                // 快照时，只有清成功的那一个继续，输的直接退出。
                // 并发准入交给下面 inFlight.compareAndSet 的排他接手统一裁决，
                // 这里不再用非原子的 get 检查（有 check-then-act 竞态窗口）。
                if (!readyRef.compareAndSet(cached, null)) {
                    // 快照刚被并发方动过（发布了新包或已被清理）：交给对方驱动。
                    // 新快照是否可用由 deliver 在真正调用回调的那一刻复验。
                    val fresh = readyRef.get()
                    if (fresh != null) {
                        deliver(onReady, fresh.result, fresh.file)
                    }
                    return
                }
                AppLog.w(TAG, "上次的包已不存在，重新走完整流程")
            } else {
                AppLog.i(TAG, "已在本次会话执行过，跳过；上次结果=$lastOutcome")
                // 包是否还在由 deliver 在回调执行的那一刻复验：post 到主线程是
                // 异步的，这里验过也不代表轮到时文件还在。
                cached?.let { deliver(onReady, it.result, it.file) }
                return
            }
        }

        // 排他接手：用 CAS 拿 inFlight，赢者继续，输者退出。两条路都会落到这里
        // （正常路径与 stale 清理路径），而且 takeReady 可能在别的线程已置 started
        // 但还没走到这一步时复位 started——不能用普通 set，否则两个流程会并发
        // 下载同一个 .part 文件；stale 路径的非原子 get 检查也覆盖不到这个窗口。
        if (!inFlight.compareAndSet(false, true)) {
            AppLog.i(TAG, "已有流程在跑，跳过")
            started.set(false)
            return
        }
        try {
            // 进度步进只属于这一次流程，改成局部变量由进度闭包捕获：
            // 放在实例字段上时两段并发流程会互相把 step 推高，丢掉一整段进度日志。
            var lastStepLogged = -1
            val t0 = System.currentTimeMillis()
            AppLog.i(
                TAG,
                "开始静默更新检查 current=${UpdateChecker.currentVersionCode}" +
                    "(${UpdateChecker.currentVersionName}) channel=${UpdateChecker.channel}",
            )

            if (!UpdateInstaller.isSupportedAbi()) {
                lastOutcome = "架构不支持，跳过"
                AppLog.w(TAG, "架构不支持，跳过（SUPPORTED_ABIS 无 arm64）")
                return
            }

            val r =
                try {
                    UpdateChecker.check(ctx, onLog = { AppLog.i(TAG, it) })
                } catch (t: Exception) {
                    lastOutcome = "检查失败：${t.javaClass.simpleName}: ${t.message}"
                    AppLog.e(TAG, "检查抛异常：$lastOutcome", t)
                    return
                }
            val checkMs = System.currentTimeMillis() - t0
            if (!r.ok) {
                lastOutcome = "检查失败：${r.error}"
                AppLog.w(TAG, "检查失败（${checkMs}ms）：${r.error}")
                return
            }
            if (!r.hasUpdate) {
                lastOutcome = "已是最新"
                AppLog.i(TAG, "已是最新（${checkMs}ms）远端最高=${r.versionCode}")
                return
            }

            AppLog.i(
                TAG,
                "发现新版本 ${r.versionCode}（${r.versionName}）" +
                    " 大小=${fmtSize(r.apkSize)} 渠道=${r.tag} 当前=${UpdateChecker.currentVersionCode}" +
                    " sha256=${r.sha256?.take(12) ?: "无"}",
            )

            // 无摘要的包不能被 readyFor 复用，预下载只会让用户再下一次。
            if (r.sha256.isNullOrBlank()) {
                lastOutcome = "清单缺少摘要，等待用户确认下载"
                AppLog.i(TAG, lastOutcome)
                deliver(onReady, r, file = null)
                return
            }

            val t1 = System.currentTimeMillis()
            val apk =
                try {
                    UpdateInstaller.download(
                        ctx,
                        r,
                        onProgress = { done, total ->
                            // 进度回调太密，只在 25% 的整数倍上落日志，避免刷爆文件。
                            if (total > 0) {
                                val p = (done * 100 / total).toInt()
                                // 按步进比较而不是精确命中 25 的倍数：进度是按块跳变的，
                                // 快速下载可能 12 → 41 → 78，倍数一个都命中不了、日志一行不出。
                                val step = p / 25
                                if (step > lastStepLogged) {
                                    lastStepLogged = step
                                    AppLog.i(TAG, "下载进度 $p%（${fmtSize(done)}/${fmtSize(total)}）")
                                }
                            }
                        },
                        onLog = { AppLog.i(TAG, it) },
                    )
                } catch (t: Exception) {
                    lastOutcome = "下载异常：${t.javaClass.simpleName}: ${t.message}"
                    AppLog.e(TAG, "下载抛异常：$lastOutcome", t)
                    return
                }
            val file = apk?.file
            val dlMs = System.currentTimeMillis() - t1
            if (file == null) {
                // 静默路径不提示失败：弱网下很常见，下个版本再查即可。
                lastOutcome = "下载失败（${dlMs}ms）"
                AppLog.w(TAG, "后台下载失败，本次不再重试。耗时 ${dlMs}ms")
                return
            }

            readyRef.set(Ready(r, file))
            // 本流程已交付新包，takeReady 欠下的重试不再需要（闸门保持锁住）。
            retryPending.set(false)
            lastOutcome = "已就绪：${file.name}"
            AppLog.i(
                TAG,
                "后台下载完成 ${file.name} 体积=${fmtSize(file.length())} 耗时=${dlMs}ms" +
                    " 总计=${System.currentTimeMillis() - t0}ms",
            )
            deliver(onReady, r, file)
        } finally {
            inFlight.set(false)
            // 补课：takeReady 曾在有流程在跑时推迟复位 started 并留下待重试标记，
            // 而本流程可能走了失败路径没有发布新包。此时若不复位闸门，后续
            // checkAndFetch 会被 started 挡住且 readyRef 为 null，本进程永远无法
            // 重新下载（清缓存是瞬态原因）。发布过新包的路径已把重试标记清掉，
            // 闸门保持锁住，维持「一次会话只跑一次」的语义。
            if (readyRef.get() == null && retryPending.compareAndSet(true, false)) {
                started.set(false)
                AppLog.i(TAG, "流程结束且无就绪包：按 takeReady 的请求复位闸门，允许重试")
            }
        }
    }

    /**
     * 把就绪结果交给调用方，统一切到主线程。
     *
     * 本方法由 [checkAndFetch] 在后台线程调用（它已在入口拒绝主线程调用），所以
     * 不能直接 invoke——回调会落在后台线程上，而 KDoc 承诺的是主线程，调用方在
     * 回调里更新 View 就会崩。这里统一 post 到主线程。
     *
     * 投递前先在后台侧做一次廉价预检：包已失效就直接放弃，省掉一次主线程 post 与
     * stat；最终是否交付仍由 [deliverNow] 在回调真正执行的那一刻复验（post 排队
     * 期间文件可能被系统清理），保证不会把已消失的 File 交给调用方。
     */
    private fun deliver(
        onReady: ((UpdateChecker.Result, File?) -> Unit)?,
        result: UpdateChecker.Result,
        file: File?,
    ) {
        val callback = onReady ?: return
        // 后台侧廉价预检：已失效的包直接放弃，避免白跑一次主线程 post + stat；
        // 权威判定仍在 deliverNow（回调执行那一刻）完成。
        if (file != null && !usableApk(file)) {
            AppLog.w(TAG, "投递前包已失效，放弃交付：${file.absolutePath}")
            return
        }
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            deliverNow(callback, result, file)
        }
    }

    /**
     * 真正调用回调前的最后一次复验，在回调执行的那一刻运行。
     *
     * **必须在主线程调用**（[deliver] 已负责 post 切主线程）：本方法会直接执行
     * onReady 回调，回调里的 View 更新必须在主线程，落到其他线程会崩。除 [deliver]
     * 外，仅 [SilentUpdaterReadyTest] 会直接调用本方法（这也是它 `internal` 的原因）。
     *
     * [deliver] 切主线程用的是异步 post：入队时文件还在，轮到执行时系统可能已经
     * 清理了缓存目录，回调就会拿到一个已消失的 File——这正是 [Ready.usable] 要
     * 防的场景，只在生产侧检查一次不够。这里在调用回调的这一刻再验一次，失效就
     * 放弃交付并记日志。此时不会有任何回调（与静默路径的其他失败一致：不重试、
     * 不提示），失效快照无需手动清理：后续任何一次 checkAndFetch 都会在闸门处
     * 通过 [Ready.usable] 检出失效快照、排他接手并重新走完整流程；用户在设置页
     * 手动检查时由 [takeReady] 清理并复位闸门，同样能触发恢复。
     */
    @VisibleForTesting
    internal fun deliverNow(
        callback: (UpdateChecker.Result, File?) -> Unit,
        result: UpdateChecker.Result,
        file: File?,
    ) {
        check(android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            "deliverNow 必须在主线程调用"
        }
        if (file != null && !usableApk(file)) {
            AppLog.w(TAG, "投递时包已失效，放弃交付：${file.absolutePath}")
            return
        }
        try {
            callback(result, file)
        } catch (t: Exception) {
            AppLog.e(TAG, "onReady 回调抛异常：${t.javaClass.simpleName}: ${t.message}", t)
        }
    }

    private fun fmtSize(bytes: Long): String =
        when {
            bytes <= 0 -> "未知"
            bytes >= 1024L * 1024 * 1024 -> "%.2f GB".format(bytes / 1024.0 / 1024.0 / 1024.0)
            bytes >= 1024L * 1024 -> "%.1f MB".format(bytes / 1024.0 / 1024.0)
            bytes >= 1024 -> "%.0f KB".format(bytes / 1024.0)
            else -> "$bytes B"
        }

    /** 一次读取取回成对的（结果，文件），失效时复位下载闸门。界面应使用 [readyFor]。 */
    fun takeReady(): Pair<UpdateChecker.Result, File>? {
        val snapshot = readyRef.get() ?: return null
        if (snapshot.usable()) {
            AppLog.i(TAG, "复用已下载的包：${snapshot.file.name}（${fmtSize(snapshot.file.length())}）")
            return snapshot.result to snapshot.file
        }
        AppLog.w(TAG, "已记录的包不存在了（可能被系统清理）：${snapshot.file.absolutePath}")
        // 只有仍然是这份失效快照时才清理：CAS 防止把并发刚发布的新包误删。
        if (!readyRef.compareAndSet(snapshot, null)) {
            AppLog.i(TAG, "失效快照已被并发更新，放弃本次清理")
            return null
        }
        // OCR #819：只清 ready 不复位 started，下次 checkAndFetch 会被闸门
        // 挡住又发现 ready==null，本进程再也无法重新下载。系统清缓存是
        // 瞬态原因，必须放行完整流程。
        // 但有流程正在跑时不能复位闸门：那等于下载中途重新开门，第二个线程
        // 会跟着抢同一个 .part 文件；跑着的那条结束时自然会发布新包或锁住闸门。
        if (!inFlight.get()) {
            started.set(false)
        } else {
            // 有流程在跑：不能立即复位闸门（等于下载中途重新开门，第二个线程
            // 会跟着抢同一个 .part 文件）。留下待重试标记，让该流程结束后补课——
            // 否则它若走了失败路径，started 会永久锁死本进程的重试能力。
            retryPending.set(true)
        }
        return null
    }
}

/**
 * 包是否仍可交付：文件存在且非空。
 *
 * 生产侧（[SilentUpdater.Ready.usable]）与投递侧（[SilentUpdater.deliverNow]）共用
 * 同一判定：前者保证快照发布时可信，后者保证回调真正执行的那一刻文件还在。
 */
private fun usableApk(file: File): Boolean = file.isFile && file.length() > 0L
