package com.coda.mobileui.core

import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLongArray
import java.util.concurrent.atomic.AtomicReference

/**
 * 分块并发执行器（#731）。
 *
 * 切分与聚合的纯算术在 [ChunkPlan]，这里只负责「开 N 条连接、各自搬自己那段、
 * 把进度合起来」。两部分分开是为了让边界条件能被穷举单测。
 *
 * ## 写盘方案的取舍
 *
 * 选的是**共享 RandomAccessFile 按偏移 seek 写入**，而不是每块独立分片文件再合并。
 * 理由：分片合并要在磁盘上多占一份完整文件的空间（100MB 的 APK 就是 200MB），
 * 移动设备上这个代价比 seek 的开销大得多；而且合并本身是一次额外的全量读写，
 * 反而抵消了并发省下的时间。代价是 seek + write 必须串行化（同一 RAF 不是线程安全的），
 * 所以写入段加了锁——锁只护住「定位 + 写这一批」，网络读取仍在各线程并行，
 * 而网络才是瓶颈，磁盘写在 SSD/UFS 上远快于网络。
 *
 * ## 与镜像机制的协同
 *
 * 同一任务的所有块走**同一个 URL**（由调用方传入已 wrap 好的镜像地址），
 * 不各自挑源：不同镜像的内容可能不一致，拼出来的文件必然校验失败。
 * 整文件 sha256 失败时由调用方整单换源重下并记 HASH_FAILED。
 */
internal object ChunkedFetch {
    /** 一次分块下载的产出。 */
    data class Outcome(
        val kind: DownloadOutcome.Kind,
        val bytes: Long = 0,
        val detail: String = "",
        /**
         * 这个源答不出 206（#814）。
         *
         * 单独立一个标志而不是让调用方匹配 detail 文案：文案会改，
         * 而「退回单连接」这个决定必须稳定。换镜像对这种源没有意义，
         * 同一份内容用一条连接就能下下来。
         */
        val rangeUnsupported: Boolean = false,
    )

    /**
     * 并发拉取 [chunks] 到 [part] 的对应偏移。
     *
     * [done] 是各块已完成字节数（续传时非零）。执行期间会被原地更新，
     * 取消或失败时调用方可以据此保存断点。
     *
     * [open] 由调用方提供「给定 Range 起点与终点，返回一条已连接的 HttpURLConnection」，
     * 这样引擎不必知道 UA、代理、超时这些请求参数怎么组装。
     *
     * [progress] 会从多个工作线程并发回调，实现必须线程安全。
     *
     * 全部块完成后补报一次 100% 进度，速度取各块**最后一次算出的值**之和（#849）：
     * 块结束时它自己的瞬时速度按 0 聚合（不再传数据），若收尾也用这份 0，
     * 进度条就会在 100% 处跌回 0。最后一次都没算出来时仍报 0，符合
     * [Downloader.Progress] 的「算不出来才为 0」契约。
     */
    fun run(
        part: File,
        chunks: List<ChunkPlan.Chunk>,
        done: AtomicLongArray,
        total: Long,
        cancel: Downloader.Cancel?,
        progress: Downloader.Progress?,
        open: (from: Long, to: Long) -> HttpURLConnection,
        now: () -> Long = { System.currentTimeMillis() },
    ): Outcome {
        if (chunks.isEmpty()) return Outcome(DownloadOutcome.Kind.IO, detail = "没有可下载的分块")
        // done 与 chunks 是两个独立入参，长度不符说明调用方拼错了进度数组：
        // 短了后面 done.get(i) 会越界，长了进度上报按 chunks 快照也读不到，
        // 两种都在工作线程里炸成看不懂的 IndexOutOfBounds。入口直接拒绝。
        if (done.length() != chunks.size) {
            return Outcome(DownloadOutcome.Kind.IO, detail = "进度数组长度 ${done.length()} 与分块数 ${chunks.size} 不一致")
        }
        // 预分配之前先核对 part 的真实长度（#815）：不符就把各块进度清零。
        prepare(part, total, done)
        // OCR #819：setLength 抛异常（满盘/配额/不支持预分配）时 RAF 必须也被关掉，
        // 否则 fd 泄漏 + 半截预分配文件残留，移动端反复失败会耗尽 FD。
        // 构造与预分配都放进 try，finally 统一收口。
        var raf: RandomAccessFile? = null
        val writeLock = Any()
        val failure = AtomicReference<Outcome?>(null)
        // 两个速度数组，语义不同，不能合并：
        //  · speeds 是「此刻正在传的各块速度」，块下完就清零，实时聚合才不会被
        //    已经结束的块虚增（块 0 早就下完却还在给总速度贡献 5MB/s）。
        //  · lastSpeeds 是「各块最后一次算出的速度」，只增不清，专门用于收尾上报（#849）。
        val speeds = AtomicLongArray(chunks.size)
        val lastSpeeds = AtomicLongArray(chunks.size)
        // 停止信号只属于本次分块任务（#807）。调用方的 Cancel 是它的资产：
        // 镜像回退循环要拿同一个令牌去试下一个源，在这里 cancel 它会让下一轮
        // 直接返回 CANCELLED，把镜像故障误报成「用户取消」。
        val stopped = AtomicBoolean(false)
        // 用户是否真的取消过。它与 failure 分开记，最终结果由它优先决定。
        val cancelled = AtomicBoolean(false)
        val pool = Executors.newFixedThreadPool(chunks.size)
        try {
            val handle = RandomAccessFile(part, "rw")
            raf = handle
            // 预分配长度：各块写的是文件中间的偏移，不先把长度撑开，
            // 靠后的块 seek 到超出文件末尾的位置写入会留下空洞（读出来是 0）。
            handle.setLength(total)
            val tasks =
                chunks.map { c ->
                    Runnable {
                        try {
                            fetchChunk(
                                c = c,
                                chunks = chunks,
                                raf = handle,
                                writeLock = writeLock,
                                done = done,
                                speeds = speeds,
                                lastSpeeds = lastSpeeds,
                                total = total,
                                cancel = cancel,
                                stopped = stopped,
                                progress = progress,
                                open = open,
                                now = now,
                            )
                        } catch (e: CancellationException) {
                            // 用户取消必须压过兄弟块的 IO/HTTP 失败：两者都往同一个
                            // failure 里 compareAndSet，谁先谁赢会把真实取消报成 IO，
                            // 而 AssetFetcher 见到 IO 会换镜像继续下——正是 #807 要消除的行为。
                            cancelled.set(true)
                            failure.compareAndSet(null, Outcome(DownloadOutcome.Kind.CANCELLED, detail = "已取消"))
                        } catch (e: Exception) {
                            val kind =
                                if (e is ChunkHttpException) {
                                    ChunkResume.chunkHttpKind(e.code)
                                } else {
                                    DownloadOutcome.Kind.IO
                                }
                            failure.compareAndSet(
                                null,
                                Outcome(
                                    kind,
                                    detail = "块 ${c.index}：${e.javaClass.simpleName}: ${e.message}",
                                    // 2xx 但不是 206：这个源不支持 Range，可以退回单连接。
                                    rangeUnsupported = e is ChunkHttpException && e.code in 200..299 && e.code != 206,
                                ),
                            )
                            // 一块失败就让其余块尽快停下，别继续耗流量；只动本任务的标志。
                            stopped.set(true)
                        }
                    }
                }
            val futures = tasks.map { pool.submit(it) }
            var interruptedWait = false
            for (f in futures) {
                try {
                    f.get()
                } catch (e: InterruptedException) {
                    // 等待被中断（执行器/宿主退出）：恢复中断位，且中断不是下载失败，
                    // 不能记成 IO 去触发换源重下；在跑的块交给 finally 收口。
                    Thread.currentThread().interrupt()
                    interruptedWait = true
                    break
                } catch (e: Exception) {
                    // 任务内部已经把原因记进 failure；这里只兜住执行器层面的异常。
                    failure.compareAndSet(null, Outcome(DownloadOutcome.Kind.IO, detail = "${e.javaClass.simpleName}"))
                }
            }
            val gotSoFar = ChunkPlan.totalDone(chunks, (0 until chunks.size).map { done.get(it) })
            // 取消优先：只要有一块观测到用户取消，整单就是取消，
            // 不管兄弟块的 IO 失败是否先抢到 failure。
            if (cancelled.get() || cancel?.isCancelled == true) {
                return Outcome(DownloadOutcome.Kind.CANCELLED, bytes = gotSoFar, detail = "已取消")
            }
            if (interruptedWait) {
                return Outcome(DownloadOutcome.Kind.CANCELLED, bytes = gotSoFar, detail = "等待分块时被中断")
            }
            failure.get()?.let { return it }
            val got = ChunkPlan.totalDone(chunks, (0 until chunks.size).map { done.get(it) })
            if (!ChunkPlan.allDone(chunks, (0 until chunks.size).map { done.get(it) })) {
                return Outcome(DownloadOutcome.Kind.IO, bytes = got, detail = "有分块未完成")
            }
            // 收尾上报（#849）：各块自己结束时已把瞬时速度清零，这里若沿用
            // speeds 聚合，100% 处必然报 0，进度条看起来像「突然停了」。
            // 用 lastSpeeds 复现最后一次真实速度；一次都没算出来时仍是 0。
            // 用具名参数：这里 speeds 位置故意传 lastSpeeds，与循环内那处不同。
            // 写成位置参数时两个同型数组只差一个标识符，改回 speeds 就会悄悄
            // 退回 #849 的「100% 处速度归零」。
            reportAggregated(chunks = chunks, done = done, speeds = lastSpeeds, total = total, p = progress)
            return Outcome(DownloadOutcome.Kind.OK, bytes = got)
        } finally {
            pool.shutdownNow()
            // 工作线程可能阻塞在不可中断的 socket 读上（shutdownNow 只置中断位），
            // 提前 close RAF 会与它的 seek/write 并发：写入抛 IOException，文件留成半截。
            // 必须等它们真正退出再关盘，但要设硬上限，避免一个卡死的读把 run() 永久挂住。
            var interrupted = false
            var waited = 0L
            while (waited < MAX_DRAIN_MS) {
                val terminated =
                    try {
                        pool.awaitTermination(DRAIN_SLICE_MS, TimeUnit.MILLISECONDS)
                    } catch (e: InterruptedException) {
                        // 被中断不代表工作线程已退出：记下标志继续等，关盘前必须等干净。
                        interrupted = true
                        false
                    }
                if (terminated) break
                waited += DRAIN_SLICE_MS
            }
            if (interrupted) Thread.currentThread().interrupt()
            runCatching { raf?.close() }
        }
    }

    /**
     * 预分配之前核对 part 的真实状态（#815）。
     *
     * 返回 true 表示进度已被清零、这次要从头下。part 不在或长度不等于 total 时，
     * done[] 声称的字节已经不在磁盘上了：照旧 setLength 会把空洞补成 0，
     * 而「已完成」的块会被整块跳过，最终拼出一个长度正确、内容带零洞的文件。
     */
    internal fun prepare(
        part: File,
        total: Long,
        done: AtomicLongArray,
    ): Boolean {
        if (part.isFile && part.length() == total) return false
        for (i in 0 until done.length()) done.set(i, 0L)
        return true
    }

    /** 块请求收到非 206：带上状态码，让上层按 HTTP 分类而不是笼统的 IO。 */
    private class ChunkHttpException(
        val code: Int,
    ) : Exception("HTTP $code")

    private fun fetchChunk(
        c: ChunkPlan.Chunk,
        chunks: List<ChunkPlan.Chunk>,
        raf: RandomAccessFile,
        writeLock: Any,
        done: AtomicLongArray,
        speeds: AtomicLongArray,
        lastSpeeds: AtomicLongArray,
        total: Long,
        cancel: Downloader.Cancel?,
        stopped: AtomicBoolean,
        progress: Downloader.Progress?,
        open: (from: Long, to: Long) -> HttpURLConnection,
        now: () -> Long,
    ) {
        var written = done.get(c.index)
        if (written >= c.length) return
        // 别的块已经失败：本块不必再开连接。抛 IO 而不是取消，
        // 真实失败原因已经记在 failure 里，compareAndSet 不会覆盖它。
        if (stopped.get()) throw java.io.IOException("块 ${c.index}：同批已有块失败")
        var conn: HttpURLConnection? = null
        try {
            conn = open(c.resumeFrom(written), c.to)
            val code = conn.responseCode
            if (code != 206) {
                // 分块必须拿到 206：回 200 说明这个源不支持 Range，
                // 照写会把整个文件写到某一块的偏移上，内容彻底错乱。
                runCatching { conn.errorStream?.close() }
                throw ChunkHttpException(code)
            }
            val range = ResumeProbe.parseContentRange(conn.getHeaderField("Content-Range"))
            // OCR #819：只验 from 不够——起点对但终点/对象版本不同的 206 会被静默
            // 拼接进文件；无校验和的源连 If-Range 都没有。终点必须等于请求终点，
            // 服务端声明总长时也必须与期望一致。
            if (range == null || range.from != c.resumeFrom(written) || range.to != c.to ||
                (range.total != 0L && range.total != total)
            ) {
                throw java.io.IOException("块 ${c.index} 的 Content-Range 与请求不符")
            }
            conn.inputStream.use { input ->
                val buf = ByteArray(BUF_BYTES)
                var left = c.length - written
                var lastReportAt = now()
                var lastReportBytes = written
                var emptyReads = 0
                while (left > 0) {
                    if (cancel?.isCancelled == true) throw CancellationException("下载已取消")
                    if (stopped.get()) throw java.io.IOException("块 ${c.index}：同批已有块失败")
                    val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                    if (n < 0) break
                    if (n == 0) {
                        emptyReads++
                        if (emptyReads > MAX_EMPTY_READS) {
                            throw java.io.IOException("输入流连续 $emptyReads 次返回 0 字节")
                        }
                        continue
                    }
                    emptyReads = 0
                    // 定位与写入必须成对且互斥：两个线程交错 seek/write 会把字节写到别人的区间。
                    synchronized(writeLock) {
                        raf.seek(c.from + written)
                        raf.write(buf, 0, n)
                    }
                    written += n
                    left -= n
                    done.set(c.index, written)
                    val at = now()
                    if (at - lastReportAt >= REPORT_INTERVAL_MS) {
                        val window = at - lastReportAt
                        val speed = if (window > 0) (written - lastReportBytes) * 1000L / window else 0L
                        speeds.set(c.index, speed)
                        // 收尾上报要用的「最后一次真实速度」（#849）：与 speeds 分开存，
                        // 否则块下完清零后，100% 处只能报 0。
                        lastSpeeds.set(c.index, speed)
                        lastReportAt = at
                        lastReportBytes = written
                        // 聚合口径统一走 ChunkPlan（#848）：进度与速度的钳制只保留一份实现。
                        reportAggregated(chunks = chunks, done = done, speeds = speeds, total = total, p = progress)
                    }
                }
                if (left > 0) {
                    throw java.io.IOException("块 ${c.index} 提前结束，还差 $left 字节")
                }
            }
            speeds.set(c.index, 0L)
            reportAggregated(chunks = chunks, done = done, speeds = speeds, total = total, p = progress)
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    /** 聚合上报：总进度与总速度都交给 [ChunkPlan] 的聚合辅助函数，执行器不再维护第二份钳制逻辑（#848）。 */
    internal fun reportAggregated(
        chunks: List<ChunkPlan.Chunk>,
        done: AtomicLongArray,
        speeds: AtomicLongArray,
        total: Long,
        p: Downloader.Progress?,
    ) {
        if (p == null || total <= 0) return
        // 快照成裸数组再交给纯算术：负数夹 0、超量夹到块长的口径只由 ChunkPlan 定义。
        // 用 LongArray 而不是 List<Long>：进度上报是 250ms 热路径，装箱列表每次
        // 上报都新建对象（OCR #848 性能项），裸数组无装箱、分配也更轻。
        // 逐项判长度而非裸 get：reportAggregated 已扩成 internal 且被单测直接调用，
        // 会绕过 run() 入口的长度守卫；长度不符时缺项按 0，与 ChunkPlan.totalDone 的
        // getOrNull 口径一致，不在工作线程里抛 IndexOutOfBounds（OCR #848）。
        val doneNow = LongArray(chunks.size) { if (it < done.length()) done.get(it) else 0L }
        val speedNow = LongArray(chunks.size) { if (it < speeds.length()) speeds.get(it) else 0L }
        // total 是进度回调的契约（done * 100 / total）；块长之和正常就等于 total，
        // 这里再夹一次只是防止调用方给出与 total 不一致的块列表时越界。
        val sum = ChunkPlan.totalDone(chunks, doneNow).coerceAtMost(total)
        val speed = ChunkPlan.totalSpeed(speedNow)
        // 进度回调由多个工作线程并发调用，且这里仍在 try 里：回调自身抛异常
        // （UI/统计代码的 bug）不能把整单下载判成 IO 失败去换镜像重下。
        runCatching { p.onBytes(sum, total, speed) }
    }

    /**
     * 对整个文件算 sha256。
     *
     * 分块写入是乱序的，没法像单连接那样边下边算，只能全部落盘后再扫一遍。
     * 这是分块方案的固有代价（多一次全量读），换来的是并发传输的时间节省。
     */
    fun sha256Of(part: File): String? =
        runCatching {
            val md = MessageDigest.getInstance("SHA-256")
            part.inputStream().use { input ->
                val buf = ByteArray(BUF_BYTES)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (n == 0) continue
                    md.update(buf, 0, n)
                }
            }
            md.digest().joinToString("") { "%02x".format(it) }
        }.getOrNull()

    private const val BUF_BYTES = 256 * 1024
    private const val MAX_EMPTY_READS = 64
    private const val REPORT_INTERVAL_MS = 250L

    /** 关闭 RAF 前等工作线程退出的单次等待片与硬上限。 */
    private const val DRAIN_SLICE_MS = 2_000L
    private const val MAX_DRAIN_MS = 10_000L
}
