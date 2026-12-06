package com.coda.mobileui.core

import java.io.File
import java.util.concurrent.ArrayBlockingQueue

/**
 * 日志落盘。
 *
 * 内核日志既来自高频的 stderr 读线程，也来自主线程（反向请求、各类回调）。
 * 原来在锁里同步 `appendText`，等于把磁盘 IO 与锁等待压到调用线程上，主线程会卡顿。
 *
 * 这里改成有界队列 + 单独的写线程批量追加：调用方只做入队，队列满时丢弃最旧的行
 * 而不是阻塞——日志不该反过来拖住业务。
 */
internal class LogSink(
    private val file: File,
) {
    private val queue = ArrayBlockingQueue<String>(CAPACITY)

    // 原子状态统一声明在 worker/drain 之前（OCR R1）：消除「字段在引用之后才初始化」
    // 的顺序依赖，未来提前 start()/offer() 也不会碰到未初始化字段。
    @Volatile
    private var running = true

    /** 写失败与到达上限各只提示一次，避免每批都刷。 */
    private val writeFailed =
        java.util.concurrent.atomic
            .AtomicBoolean(false)
    private val capped =
        java.util.concurrent.atomic
            .AtomicBoolean(false)

    private val droppedCount =
        java.util.concurrent.atomic
            .AtomicLong(0)

    /** start() 只允许成功一次；close() 先于 start() 时改走同步排空。 */
    private val started =
        java.util.concurrent.atomic
            .AtomicBoolean(false)

    /** close() 只执行一次，重复调用直接返回。 */
    private val closed =
        java.util.concurrent.atomic
            .AtomicBoolean(false)

    // 构造期不发布 this（OCR #819）：属性初始化里 start() 会让写线程
    // 在对象构造完成前跑起来。由调用方显式 start。
    private val worker =
        Thread({ drain() }, "coda-log-writer").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }

    /** 构造后显式启动写线程；重复 start 不再抛 IllegalThreadStateException。 */
    fun start() {
        if (closed.get() || !started.compareAndSet(false, true)) return
        worker.start()
    }

    /** 入队一行；队列满时丢掉最旧的一行腾位置，绝不阻塞调用线程。 */
    fun offer(line: String) {
        // close() 已开始就拒绝并入丢弃计数（OCR R1）：此后入队的行没有消费者兜底
        // （未 start 时 drainSync 已返回，started 时 worker 也可能已退出），
        // 原来只查 running 会把这些行无声丢掉且不计数。
        if (closed.get() || !running) {
            droppedCount.incrementAndGet()
            return
        }
        while (!queue.offer(line)) {
            // poll 为 null 说明别的消费者刚取空：容量已恢复，重试入队（OCR R1）。
            // 这里 break 会把这行悄悄丢掉且不计数；只有真的挤掉一行才记丢弃。
            if (queue.poll() != null) {
                droppedCount.incrementAndGet()
            } else {
                // 挤不动也没挤掉东西（容量正在恢复）：让一步再试，别在这里
                // busy-spin 烧 CPU——调用方可能是主线程，而这恰是本类要保护
                // 的对象（OCR R1）。
                Thread.yield()
            }
        }
        // 复检（OCR R1）：入队与 close() 并发时，这行可能正好落在排空之后，没人再写它。
        // 取回并计数；若已被 worker/drainSync 写走，remove 失败即照常落盘。
        if (closed.get() && queue.remove(line)) {
            droppedCount.incrementAndGet()
        }
    }

    /** 停止并把队列里剩下的写完：有界 join，进程退出不丢尾行（OCR #819）。 */
    fun close() {
        if (!closed.compareAndSet(false, true)) return
        running = false
        if (!started.get()) {
            // 从未 start（或 start 失败）：没有写线程来排空，同步写完再返回（OCR R1）。
            // close() 只在入口检查 running，并发 offer() 仍可能把行塞进队里却没人来取
            // ——循环同步排空到队列真空为止，并把这些迟到行计入丢弃（OCR R1）。
            while (queue.isNotEmpty()) {
                drainSync()
            }
            return
        }
        worker.interrupt()
        runCatching { worker.join(2_000) }
    }

    /** 未 start 就 close 的兜底：同步把队列里剩余的行写完。 */
    private fun drainSync() {
        val batch = ArrayList<String>(BATCH)
        while (queue.drainTo(batch, BATCH) > 0) {
            runCatching {
                if (file.length() < MAX_FILE_BYTES) {
                    file.appendText(batch.joinToString(separator = "\n", postfix = "\n"))
                } else if (capped.compareAndSet(false, true)) {
                    android.util.Log.w("CodaLog", "会话日志已达上限，停止写入：${file.absolutePath}")
                }
            }.onFailure {
                if (writeFailed.compareAndSet(false, true)) {
                    android.util.Log.w("CodaLog", "日志写盘失败，后续内容将被丢弃：${file.absolutePath}", it)
                }
            }
            batch.clear()
        }
    }

    /** 因为队列满挤掉最旧行、或 close() 后拒绝入队而被丢弃的行数，用于说明「这里缺了一段」。 */
    val dropped: Long get() = droppedCount.get()

    private fun drain() {
        val batch = ArrayList<String>(BATCH)
        while (running || queue.isNotEmpty()) {
            batch.clear()
            val first =
                try {
                    queue.poll(200, java.util.concurrent.TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    null
                }
            if (first != null) {
                batch.add(first)
                queue.drainTo(batch, BATCH - 1)
            }
            if (batch.isEmpty()) continue
            runCatching {
                // 单文件上限（OCR low #827）：per-session 的 core-*.log 原来没有上界，
                // 长跑的内核会把存储填满。到顶就停止追加，只留一条 logcat 说明。
                if (file.length() >= MAX_FILE_BYTES) {
                    if (capped.compareAndSet(false, true)) {
                        android.util.Log.w("CodaLog", "会话日志已达上限，停止写入：${file.absolutePath}")
                    }
                    // 非局部返回：彻底退出排空循环，而不是只跳过这一批（OCR R1）。
                    // 否则线程每 200ms 醒来丢弃并继续空转，且这批不计入 dropped。
                    // 线程退出后队列自然填满，offer() 接手丢弃并计数。
                    return
                }
                file.appendText(batch.joinToString(separator = "\n", postfix = "\n"))
            }.onFailure {
                // 写盘失败不能静默（OCR low #827）：磁盘满或文件不可写时，日志会停止增长，
                // 而没有这条提示就完全查不出原因。用 logcat 直写，避免经 AppLog 绕回本类。
                if (writeFailed.compareAndSet(false, true)) {
                    android.util.Log.w("CodaLog", "日志写盘失败，后续内容将被丢弃：${file.absolutePath}", it)
                }
            }
        }
    }

    private companion object {
        /** 队列容量：够缓冲一阵高频输出，又不至于占太多内存。 */
        const val CAPACITY = 4096

        /** 单次写盘的最大行数：批量追加，减少 IO 次数。 */
        const val BATCH = 128

        /** 单个会话日志的上限：到顶就停写，避免长跑进程把存储填满。 */
        const val MAX_FILE_BYTES = 8L * 1024 * 1024
    }
}
