package com.coda.mobileui.core

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 共享后台线程池。
 *
 * 在此之前各处用裸 `Thread { ... }.start()` 发起网络与文件任务：每次调用都新建一条线程，
 * 高频触发（抽屉同时拉仓库、分支、用户信息）会瞬间起好几条，且既不可取消也无法跟随生命周期。
 * 这里统一收口成一个有界线程池，线程按需创建后复用，名字带序号便于排查问题。
 *
 * 注意：长驻线程（内核读帧循环、手机控制服务端 accept 循环、自动化定时 tick）不走这里，
 * 它们需要各自独立且长期存在的线程。
 */
object Bg {
    private const val TAG = "Bg"

    /** 池内线程上限：短任务以网络等待为主，给得比 CPU 核数宽，又避免无界创建。 */
    private const val MAX_THREADS = 16

    private val counter = AtomicInteger(1)
    private val factory =
        ThreadFactory { r ->
            Thread(r, "coda-io-${counter.getAndIncrement()}").apply { isDaemon = true }
        }

    /**
     * 排队上限。
     *
     * 之前直接用 Executors.newFixedThreadPool，它的队列是无界的：调用方狂刷任务时
     * 内存会一路涨到 OOM，而且没有任何「忙不过来」的信号。
     */
    private const val QUEUE_CAPACITY = 128

    /**
     * 队列满时的处置（#738）。
     *
     * 原来是 CallerRunsPolicy：它让**提交线程**自己跑这个任务。绝大多数提交点是
     * UI 触发的，于是饱和之后网络请求会在主线程执行，抛
     * NetworkOnMainThreadException 被外层 catch 吞掉（任务静默失败），
     * 重文件 IO 则直接卡顿甚至 ANR。这与 run 承诺的「等同 Thread{}.start()」相反。
     *
     * 现在改成：记录一条可见的溢出日志，然后**丢弃**这个任务。
     * 不用 queue.put 阻塞提交者——那会把主线程挂住，比丢任务更糟；
     * 也不用 caller-runs——那正是本条 Issue。丢弃有日志、有计数，可观测。
     *
     * 拒绝后必须抛出（同 AbortPolicy）：`ThreadPoolExecutor.execute()` 只有在处理器
     * 抛异常时才会把「被拒」告诉调用方，否则它正常返回，[tryRun] 就永远分不清
     * 「已排队」与「被丢弃」（OCR #922 high）。[run] 经 [tryRun] 的 catch 兜住，
     * 对调用方可见的行为不变：任务照旧被丢弃，只是多了一条可判别的信号。
     */
    private val overflow = AtomicInteger(0)

    private val pool =
        ThreadPoolExecutor(
            MAX_THREADS,
            MAX_THREADS,
            30L,
            TimeUnit.SECONDS,
            ArrayBlockingQueue(QUEUE_CAPACITY),
            factory,
        ) { _, executor ->
            if (executor.isShutdown) {
                // 池已关闭（进程退出阶段）被拒：和「队列满」分开记，避免误报成溢出。
                AppLog.w(TAG, "后台池已关闭，丢弃任务")
            } else {
                val n = overflow.incrementAndGet()
                AppLog.w(TAG, "后台队列已满，丢弃任务（累计 $n）")
            }
            // 拒绝后必须抛出，否则 execute() 正常返回，调用方无法区分「已排队」与「被丢弃」。
            // PaletteState（据此清认领）与皮肤解析（tryRun 的 false 走重试）都依赖这条信号。
            throw RejectedExecutionException("后台任务被拒绝")
        }
    // 核心线程也要能被回收（OCR low #827）：corePoolSize == maximumPoolSize 时
    // 不打开这个开关，30s 的 keepAlive 对核心线程完全不生效，16 条线程会活到进程结束。
    init {
        pool.allowCoreThreadTimeOut(true)
    }

    /** 因队列满而被丢弃的任务数。用于诊断与设置页展示。 */
    fun overflowCount(): Int = overflow.get()

    /**
     * 提交一个后台任务，语义等同原来的 `Thread { block() }.start()`。
     *
     * 池不提供超时与取消，也拿不到 Future：block 必须自身有界（网络读写设超时、
     * 不无限等待）。一个永久阻塞的任务会一直占住 16 条线程之一，叠加「队列满即丢弃」
     * 的策略，后续任务会被静默饿死，且外部无法把它取消掉。
     */
    fun run(block: () -> Unit) {
        tryRun(block)
    }

    /**
     * 同 [run]，但把「任务是否被接受」以返回值告诉调用方。
     *
     * 队列满或池已关闭时任务会被拒绝（见上面的拒绝策略），此前调用方无从得知；需要
     * 「没提交成功就回滚自己状态」的调用方（如 PaletteState 的 inFlight 认领）用这个。
     *
     * @return true 表示任务已提交到线程池；false 表示被拒绝（已记日志，block 不会执行）。
     */
    fun tryRun(block: () -> Unit): Boolean =
        try {
            pool.execute {
                // 单个任务抛异常不能带走进程：之前异常会从工作线程逃到默认处理器，直接杀进程。
                // Exception 与 Error 分开兜：Error（OOM、StackOverflowError 等）不重试、
                // 不吞栈，如实记 e 级日志后让线程继续存活，而不是让未捕获异常直接杀进程
                // （OCR #922 medium）。
                try {
                    block()
                } catch (e: Exception) {
                    AppLog.e(TAG, "后台任务失败", e)
                } catch (e: Error) {
                    AppLog.e(TAG, "后台任务发生 Error", e)
                } catch (t: Throwable) {
                    // 兜底：既非 Exception 也非 Error 的平台 Throwable 同样记日志，
                    // 不让它从工作线程逃逸到默认处理器杀掉进程（OCR #922 low）。
                    AppLog.e(TAG, "后台任务抛出未知 Throwable", t)
                }
            }
            true
        } catch (e: RejectedExecutionException) {
            // 拒绝策略已按「队列满 / 池已关闭」记过日志，这里只回报「未接受」；
            // 带上异常信息便于排查（detekt 也不把该 catch 视为吞异常）。
            AppLog.d(TAG, "后台任务被拒绝：${e.message ?: e.javaClass.simpleName}")
            false
        } catch (e: Exception) {
            // 兜底（例如 execute 内部抛出运行时异常），记录后放弃，不把异常抛给调用方。
            AppLog.w(TAG, "后台任务未被接受：${e.message ?: e.javaClass.simpleName}")
            false
        }
}
