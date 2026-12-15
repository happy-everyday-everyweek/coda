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
     *
     * 用块体而不是表达式体：块体明确表示「忽略 tryRun 的返回值」，
     * `= tryRun(block)` 虽然也合法（Kotlin 允许表达式体向 Unit 协变），
     * 但会让人以为这个函数的返回值有意义，也不需要 `.let { }` 那种无谓包装。
     */
    fun run(block: () -> Unit) {
        tryRun(block)
    }

    /**
     * 同 [run]，但把「任务是否真的进了队列」告诉调用方（OCR #922 high）。
     *
     * [run] 在队列满时按 #738 策略丢弃任务，调用方无从得知；需要「回调一定会到达」
     * 的调用点（如皮肤解析）必须能区分「已排队」与「被丢弃」，否则只能永远等一个
     * 不会来的回调。返回 false 表示未接受，调用方应自行兜底。
     */
    fun tryRun(block: () -> Unit): Boolean {
        try {
            pool.execute {
                // 单个任务抛异常不能带走进程：之前异常会从工作线程逃到默认处理器，直接杀进程。
                // 连 Error（OOM、StackOverflowError）一起兜住，否则仍会走那条杀进程的路径。
                try {
                    block()
                } catch (t: Throwable) {
                    AppLog.e(TAG, "后台任务失败", t)
                }
            }
            return true
        } catch (_: RejectedExecutionException) {
            // 队列满或池已关闭：拒绝策略已把「哪次提交被拒」（含溢出计数）记在日志里，
            // 这里只把结果告诉调用方，不再重复打一条同信息的告警——队列饱和时正是
            // 日志量最敏感的时刻（OCR #922 low）。
            // 用 _ 忽略异常（拒绝策略抛出的是固定消息，没有额外线索），detekt 会把它
            // 当作 swallowed；这里显式抑制，因为日志已由拒绝策略给出。
            @Suppress("SwallowedException")
            return false
        } catch (t: Throwable) {
            // 兜底：execute 内部抛出的其他异常（含建线程时的 OutOfMemoryError）。
            // 这里连 Error 一起兜住才符合 tryRun「不抛、只用返回值报告」的契约，
            // 也与上面任务包装层的 Throwable 一致。
            AppLog.w(TAG, "后台任务未被接受：${t.message ?: t.javaClass.simpleName}")
            return false
        }
    }
}
