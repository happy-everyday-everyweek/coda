package com.coda.mobileui.core

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.CancellationException

/**
 * 随包资产的解析与获取。
 *
 * 目标：**资产不再必须全部塞进 APK**。调用方只要声明「我是谁、原始下载地址、
 * 期望大小、期望 sha256」，这一层负责按顺序找：
 *
 *  1. 目标位置已经有完整文件 → 直接用（内容校验通过才算数）
 *  2. APK 内 assets 里有 → 释放出来（同样校验）
 *  3. 都没有 → 依次尝试镜像站下载（GitLink 那套前缀镜像），逐个校验
 *
 * 为什么校验这么较真：真实踩过坑——镜像站返回了大小完全相同但内容被改写的
 * APK（219,309,172 字节一致、sha256 不一致），安装时报「应用没有签名」。
 * 所以这里宁可多算一遍哈希，也不接受「大小对就当作对」。
 *
 * 校验失败不是终止条件，而是换下一个镜像的理由：坏源换掉就好，不该让用户
 * 面对一个无法自愈的失败。
 */
internal object AssetFetcher {
    /** 日志标签。 */
    private const val TAG = "AssetFetcher"

    /** 下载进度回调：当前、总量（字节）。 */
    fun interface Progress {
        /**
         * 下载进度。
         *
         * [total] 是总字节数，**可能为 0**（总长度未知时仍会回调已下载字节，
         * #1096）。实现里不能直接 `done * 100 / total`，要自己判断总量是否已知
         * （未知时不要显示百分比）。
         */
        fun onBytes(
            done: Long,
            total: Long,
        )
    }

    /**
     * 一个可获取的资产。
     *
     * @param assetPath APK 内的相对路径（`assets/` 之下）；本地已有则跳过。
     * @param remoteUrl 原始 GitHub 链接（不带镜像前缀）。
     * @param sha256 小写十六进制；null 表示不校验内容（**不推荐**，仅用于无法确定哈希的临时场景）。
     * @param size 期望字节数；0 表示不校验长度。
     */
    data class Spec(
        val assetPath: String,
        val remoteUrl: String,
        val sha256: String?,
        val size: Long,
    )

    /**
     * 确保目标文件就位。
     *
     * [target] 是落盘位置；[spec] 描述来源。整个过程在调用线程同步执行，
     * 大文件（几十 MB）必须放在后台线程调用。
     *
     * 返回 true 表示「target 现在是内容已校验的完整文件」。
     *
     * OCR #819：传入 [cancel] 且被触发时抛 [CancellationException]（#776 取消
     * 传播）——传 cancel 的调用方必须自行捕获并收尾 UI（见 UpdateInstaller.download）；
     * 不传 cancel 时本方法不会抛该异常，保持阻塞 Boolean 契约。
     */
    fun ensure(
        ctx: Context,
        target: File,
        spec: Spec,
        onProgress: Progress? = null,
        onLog: (String) -> Unit = {},
        cancel: Downloader.Cancel? = null,
    ): Boolean =
        // 同一目标串行（#806）：续传用的是确定性 `.part` 与共享 sidecar，
        // 启动补资源与设置页同时获取同一资产会互写字节、互删断点。
        AssetLocks.withLock(target, cancel) { ensureLocked(ctx, target, spec, onProgress, onLog, cancel) }

    private fun ensureLocked(
        ctx: Context,
        target: File,
        spec: Spec,
        onProgress: Progress?,
        onLog: (String) -> Unit,
        cancel: Downloader.Cancel?,
    ): Boolean {
        // 排队等锁期间可能已被取消（#776）：拿到锁先查，不再白跑探测与下载。
        if (cancel?.isCancelled == true) throw CancellationException("资产获取已取消：${target.name}")
        // 1. 已经就位：先校验，避免把上次写坏的半截文件当成好的。
        // 只判 isFile，不额外要求非空：合法的空资源（spec.size == 0）也该能复用，
        // 有效性交给 verify 判断——size == 0 且无 sha256 时不限制长度，空文件也合法。
        if (target.isFile) {
            if (verify(target, spec, cancel)) {
                onLog("已就位：${target.name}")
                return true
            }
            onLog("本地文件校验不通过，重新获取：${target.name}")
            runCatching { target.delete() }
        }

        // 2. 上次下载并校验通过、只因写入失败留下的分片：先尝试直接就位（#859）。
        // 内容是否可用只由 spec 校验决定，与镜像 URL/ETag 无关；先放上线，
        // 就不用重新探测镜像、也不必为同一个本地写入问题再下一次几十 MB。
        when (reuseVerifiedPart(target, spec, onLog, cancel)) {
            PartReuse.PLACED -> return true

            // 分片已校验通过、目标仍写不进去：换源重下只会再撞一次同一处存储错误。
            PartReuse.PLACEMENT_FAILED -> return false

            PartReuse.NONE -> Unit
        }

        target.parentFile?.mkdirs()
        // 低频清扫陈旧 .part 孤儿（OCR #819）：进程被杀留下的纳秒临时文件
        // 没人复用也没人删，装配入口顺手清 24h 前的。
        target.parentFile?.let { Downloader.sweepStaleParts(it) }
        // 临时名带纳秒后缀：启动补资源与设置页同时触发同一资产的获取时，
        // 共用 `<name>.part` 会让一个线程把另一个还没写完的文件 rename 上线。
        val tmp = File(target.parentFile, target.name + "." + System.nanoTime() + ".part")

        // 3. 先看 APK 内有没有。
        if (assetExists(ctx, spec.assetPath)) {
            // 释放可能拷贝上百 MB：开始前先查取消（#776），别让用户退出页面后还白等一次解压。
            if (cancel?.isCancelled == true) throw CancellationException("资产获取已取消：${target.name}")
            val extracted = extractAsset(ctx, spec.assetPath, tmp, cancel)
            if (cancel?.isCancelled == true) {
                runCatching { tmp.delete() }
                throw CancellationException("资产获取已取消：${target.name}")
            }
            // OCR：解压本身失败（磁盘满/权限/其他本地 I/O）与「内容校验不过」不是一回事。
            // 前者转下载会撞上同一个本地写错误、白烧带宽，按写入失败快速失败
            // （与下面就位失败的处理一致）；只有解压成功但内容对不上才换下载源。
            if (!extracted) {
                AppLog.w(TAG, "释放资产失败（本地 I/O） ${target.name}")
                onLog("释放资产失败（写入）：${target.name}")
                runCatching { tmp.delete() }
                return false
            }
            if (verify(tmp, spec, cancel)) {
                when (val placed = AssetPlacement.place(tmp, target)) {
                    is AssetPlacement.Result.Placed -> {
                        onLog("从安装包释放：${target.name}")
                        return true
                    }

                    is AssetPlacement.Result.Failed -> {
                        // 校验已经过了，失败在文件系统这一步。归因到「校验失败」会误导排查。
                        AppLog.w(TAG, "释放资产未能就位 ${target.name}：${placed.reason}")
                        // OCR #819：转下载写的是同一个 target，必然撞上同一个本地
                        // 写入失败（目录/权限/满盘），白烧几十 MB 带宽。如实报错
                        // 快速失败，让用户修复存储后重试，不再联网。
                        onLog("释放资产失败（写入）：${target.name}：${placed.reason}")
                        runCatching { tmp.delete() }
                        return false
                    }
                }
            } else {
                onLog("安装包内资产校验失败，转下载：${target.name}")
            }
            runCatching { tmp.delete() }
        }

        // 4. 联网：ping 筛活 → 测速排序 → 按序下载。
        //
        // 三步的策略本身在 GhMirrors.rank 里，这里只负责「拿到顺序后逐个降级下载」。
        // 之所以把这套排序抽走：检查更新（UpdateChecker）要做完全一样的挑选，
        // 两边各写一份必然出现「改了这边漏了那边」。
        // 打分要区分网络环境：Wi-Fi 和蜂窝下同一镜像的表现常差两个数量级，
// 合并统计会互相污染，所以按当前网络取对应那本账。
        val net = MirrorScoreboard.currentNet(ctx)
        val history = MirrorScoreboard.load(ctx, net)
        // 排序是最长的阻塞段（OCR r9 medium）：ping + 测速可达分钟级，
        // cancel 必须穿透进 rank，否则退出页面后探测还在跑。
        val ranked =
            GhMirrors.rank(
                probeUrl = spec.remoteUrl,
                mirrors = GhMirrors.DEFAULT,
                // 体积决定要不要测速：小文件不值当（见 SPEEDTEST_MIN_BYTES），
                // 但小文件更要靠历史成绩排序，否则只能按写死的清单顺序盲试。
                bytes = spec.size,
                history = history,
                onLog = onLog,
                cancel = cancel,
            )
        onLog("网络环境：${netLabel(net)}")
        val errors = StringBuilder()
        // 下载并校验通过、但没能就位的临时文件：留着它，换源重下解决不了写入问题。
        var verifiedTmp: File? = null
        for (m in ranked) {
            // 每个源开试前查取消（#776）：用户退出页面后镜像循环不得继续跑。
            if (cancel?.isCancelled == true) {
                // 这里原先删 tmp，但 tmp 是解压用的临时文件（上面各分支已删或从未创建），
                // 下载分片按续传契约由 Downloader 保留，残留由 sweepStaleParts 清扫（OCR low #860）。
                throw CancellationException("资产获取已取消：${target.name}")
            }
            val url = GhMirrors.wrap(m.prefix, spec.remoteUrl)
            onLog("下载 ${m.id}…")
            val t0 = System.currentTimeMillis()
            // 连接、写盘、校验、上线全部走统一引擎（#729）。这里只负责挑源与记账。
            val res =
                Downloader.fetch(
                    Downloader.Request(
                        url = url,
                        out = target,
                        expectedSize = spec.size,
                        expectedSha256 = spec.sha256,
                        // 断点续传（#730）：资产动辄几十 MB，网络抖动一次不该前功尽弃。
                        resume = true,
                        // 多线程分块（#731）：默认 4 并发，小文件与不支持 Range 的源
                        // 由引擎自动退回单连接，这里不需要判断。
                        concurrency = ChunkPlan.DEFAULT_CONCURRENCY,
                    ),
                    onProgress = onProgress?.let { p -> Downloader.Progress { d, t, _ -> p.onBytes(d, t) } },
                    onLog = onLog,
                    cancel = cancel,
                )
            val cost = System.currentTimeMillis() - t0
            when (res.kind) {
                DownloadOutcome.Kind.OK -> {
                    MirrorScoreboard.record(
                        ctx,
                        net,
                        m.id,
                        MirrorScoreboard.Outcome.VERIFIED,
                        // 用引擎回报的真实字节数：文件已被重命名，读临时文件会得到 0，
                        // 而账本只在 bytes > 0 时累加吞吐，记 0 等于测速样本全作废。
                        bytes = res.bytes,
                        elapsedMs = cost,
                    )
                    onLog("完成（${m.id}）：${target.name}")
                    AppLog.i(TAG, "资产就位 ${target.name} 来源=${m.id} 体积=${res.bytes}")
                    return true
                }

                DownloadOutcome.Kind.PLACE_FAILED -> {
                    // OCR：Downloader.fetch 也可能在联网之前就返回 PLACE_FAILED
                    // （目标父目录建不出来，见 Downloader 的「无法创建下载目录」分支），
                    // 此时 res.bytes == 0 且 res.partial == null。既没下也没校验，
                    // 记成 VERIFIED 会把账本记脏、日志还谎称「下载成功」。这种本地失败
                    // 换源也必撞同一堵墙，如实报错并终止，不再试后面的镜像。
                    if (res.bytes <= 0 && res.partial == null) {
                        AppLog.w(TAG, "资产落盘位置不可用 ${target.name} 来源=${m.id}：${res.detail}")
                        onLog("${m.id} 写入位置不可用：${res.detail}")
                        errors.append(m.id).append(":place ")
                        break
                    }
                    // 下载与校验都成功了，失败在写入。不能不记分也不能不记错误，
                    // 否则最后只剩一句「所有源都失败：」而详情是空的。
                    MirrorScoreboard.record(
                        ctx,
                        net,
                        m.id,
                        MirrorScoreboard.Outcome.VERIFIED,
                        bytes = res.bytes,
                        elapsedMs = cost,
                    )
                    AppLog.w(TAG, "资产未能就位 ${target.name} 来源=${m.id}：${res.detail}")
                    onLog("${m.id} 下载成功但写入失败：${res.detail}")
                    errors.append(m.id).append(":place ")
                    // 内容已经校验通过，写入失败与镜像无关：换源重下解决不了问题，
                    // 保留这份文件，循环结束后再试一次就位，别白白浪费带宽。
                    verifiedTmp = res.partial
                    break
                }

                DownloadOutcome.Kind.CANCELLED -> {
                    // 取消不是「这次失败，换下一个源」：吞掉它会让协程取消失效，
                    // 循环继续跑下去，用户已经退出页面了下载还在继续。
                    // 分片按续传契约由 Downloader 保留：resume=true 时取消不清半成品
                    // 与 sidecar，下次入口接着下；残留靠下次 sweepStaleParts 清扫
                    // 24h 前的孤儿。这里原先还删过解压用的 tmp，但该临时文件早已删除
                    // 或从未创建，是空操作，去掉（OCR low #860）。
                    throw CancellationException("资产获取已取消：${target.name}")
                }

                DownloadOutcome.Kind.VERIFY_FAILED -> {
                    // 大小对、内容不对：镜像返回了被改写的内容。换源重试，这是唯一可靠的应对。
                    // 记账要单独记成 HASH_FAILED：它比「连不上」更该被拉黑。
                    MirrorScoreboard.record(
                        ctx,
                        net,
                        m.id,
                        MirrorScoreboard.Outcome.HASH_FAILED,
                        elapsedMs = cost,
                    )
                    onLog("${m.id} 内容校验不通过，换源")
                    errors.append(m.id).append(":hash ")
                }

                else -> {
                    AppLog.w(TAG, "下载失败 $url → ${res.kind} ${res.detail}")
                    MirrorScoreboard.record(
                        ctx,
                        net,
                        m.id,
                        MirrorScoreboard.Outcome.FAILED,
                        elapsedMs = cost,
                    )
                    errors.append(m.id).append(":fail ")
                }
            }
        }
        // 已经下载并校验通过、只是没写进去：再试一次就位（比如目标是目录这种情况，
        // 用户清理后重试就能成功），不要让用户为一个本地写入问题重新下载几十 MB。
        verifiedTmp?.let { kept ->
            if (kept.isFile && verify(kept, spec, cancel)) {
                when (val retry = AssetPlacement.place(kept, target)) {
                    is AssetPlacement.Result.Placed -> {
                        deleteSidecarAfterPlacement(kept)
                        onLog("重试写入成功：${target.name}")
                        return true
                    }

                    is AssetPlacement.Result.Failed -> {
                        // OCR：重试仍失败说明存储问题（目录/只读/满盘），用户没机会在本次调用里修好。
                        // 这份文件已经校验通过，而且 Downloader 续传用的 `.part` 是确定性名字，
                        // 下次 ensure 能凭它本地校验/续传，不必重下整份资产——现在删掉才是白费带宽。
                        // 陈旧孤儿交给 sweepStaleParts 按 24h 清扫，这里保留。
                        AppLog.w(TAG, "重试就位仍失败 ${target.name}：${retry.reason}，保留临时文件待下次复用")
                    }
                }
            } else {
                // 文件不存在或内容校验不过：留着没用，删掉重下。
                runCatching { kept.delete() }
            }
        }
        onLog("所有源都失败：$errors")
        // 汇总一行：排错了要看是哪几类失败（:fail 连不上，:hash 内容被改写）。
        AppLog.w(TAG, "资产获取失败 ${target.name} 试过=${ranked.size} 详情=$errors")
        return false
    }

    /**
     * 上次 `ensure()` 留下的分片能否直接复用。
     *
     * 分片是 Downloader 用确定性命名的 `.part`；只有校验通过才采用，
     * 不完整的分片留给 Downloader 按断点续传处理。
     */
    internal enum class PartReuse {
        /** 没有可复用的分片：继续走 APK 释放/联网下载。 */
        NONE,

        /** 分片已直接就位。 */
        PLACED,

        /** 分片校验通过但写不进目标：本地存储问题，继续下载只会再撞一次。 */
        PLACEMENT_FAILED,
    }

    /**
     * 复用上次下载并校验通过、但因写入失败留下的分片（#859）。
     *
     * 单连接续传与分块下载都用 [ResumeState.partNameFor] 这个确定性名字，
     * 但能否复用 **不能** 依赖 sidecar 或当初的镜像 URL：分块路径成功收尾时
     * 并不写 sidecar，镜像排序也可能在两次调用之间改变。只要按 spec 校验通过，
     * 这份字节就是完整的，应该直接就位，而不是重新走探测与下载。
     *
     * [spec] 没有 sha256 时不做复用：分块分片会被预分配到全长，只看长度
     * 无法发现中间的零洞；这种判断交给 Downloader 按 sidecar/断点完成。
     */
    internal fun reuseVerifiedPart(
        target: File,
        spec: Spec,
        onLog: (String) -> Unit = {},
        cancel: Downloader.Cancel? = null,
    ): PartReuse {
        if (spec.sha256.isNullOrBlank()) return PartReuse.NONE
        val parent = target.parentFile ?: return PartReuse.NONE
        val part = File(parent, ResumeState.partNameFor(target.name))
        if (!part.isFile) return PartReuse.NONE
        if (cancel?.isCancelled == true) throw CancellationException("资产获取已取消：${target.name}")
        // 校验不过说明分片不完整或内容不对，交给 Downloader 决定续传还是重下。
        if (!verify(part, spec, cancel)) return PartReuse.NONE
        return when (val placed = AssetPlacement.place(part, target)) {
            is AssetPlacement.Result.Placed -> {
                deleteSidecarAfterPlacement(part)
                AppLog.i(TAG, "复用已校验分片就位 ${target.name} 体积=${placed.bytes}")
                onLog("复用已校验分片：${target.name}")
                PartReuse.PLACED
            }

            is AssetPlacement.Result.Failed -> {
                // 内容没问题，坏的是目标位置。重新下载既费带宽，又会在同一处写入再失败；
                // 分片原样保留，等用户修好存储后下次 ensure 再试。
                AppLog.w(TAG, "复用分片未能就位 ${target.name}：${placed.reason}")
                onLog("分片已校验但无法就位（写入）：${target.name}：${placed.reason}")
                PartReuse.PLACEMENT_FAILED
            }
        }
    }

    /**
     * 分片成功上线后清掉它的续传 sidecar。
     *
     * 分片已被 rename 成 target，sidecar（`.dlstate`）留下来就是永久孤儿——
     * sweep 只扫 `.part`，扫不到它。复用与「校验通过后重试就位」两条成功路径
     * 都走这里，避免以后改 sidecar 命名/清扫逻辑时漏改其中一处。
     */
    private fun deleteSidecarAfterPlacement(part: File) {
        runCatching { ResumeState.sidecarFor(part).delete() }
    }

    // ---------- 校验 ----------

    /** 网络类型的中文表述，用于界面日志。 */
    fun netLabel(net: MirrorScoreboard.Net): String =
        when (net) {
            MirrorScoreboard.Net.WIFI -> "Wi-Fi"
            MirrorScoreboard.Net.CELLULAR -> "移动数据"
            MirrorScoreboard.Net.OTHER -> "其他网络"
        }

    /**
     * 按 spec 校验文件。
     *
     * spec 没给 sha256 时只看长度：size 为 0 表示不校验长度（合法空资产也算通过），
     * 明确给了正长度才要求长度一致。传 [cancel] 且被触发时抛 [CancellationException]。
     */
    fun verify(
        file: File,
        spec: Spec,
        cancel: Downloader.Cancel? = null,
    ): Boolean {
        if (!file.isFile) return false
        if (spec.size > 0 && file.length() != spec.size) return false
        val want = spec.sha256?.trim()?.lowercase()
        // OCR：spec 约定 size == 0 表示「不校验长度」，合法的空资产也该能复用；
        // 旧实现无条件要求非空，会把空资源判成校验失败、删掉后永远拿不到。
        if (want.isNullOrEmpty()) return spec.size == 0L || file.length() > 0
        val got = sha256(file, cancel) ?: return false
        return got.equals(want, ignoreCase = true)
    }

    /**
     * 文件 SHA-256；读盘失败返回 null。
     *
     * 大文件算哈希要很久：传 [cancel] 时每块前查一次取消。runCatching 会把
     * [CancellationException] 也吞成 null（退化成「校验失败」去转下载），
     * 所以必须在这里原样抛出去。
     */
    fun sha256(
        file: File,
        cancel: Downloader.Cancel? = null,
    ): String? =
        runCatching {
            val md = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buf = ByteArray(256 * 1024)
                while (true) {
                    if (cancel?.isCancelled == true) throw CancellationException("资产校验已取消：${file.name}")
                    val n = input.read(buf)
                    if (n <= 0) break
                    md.update(buf, 0, n)
                }
            }
            md.digest().joinToString("") { "%02x".format(it) }
        }.onFailure { e ->
            if (e is CancellationException) throw e
        }.getOrNull()

    // ---------- assets ----------

    fun assetExists(
        ctx: Context,
        path: String,
    ): Boolean = runCatching { ctx.assets.open(path).use { true } }.getOrDefault(false)

    /**
     * 把 APK 内资产释放到 [out]；失败返回 false。
     *
     * 拷贝动辄几十上百 MB，传 [cancel] 时每块前查一次取消：不能等整份拷贝
     * 跑完才在调用点发现取消。[CancellationException] 必须原样抛出，不能被
     * runCatching 吞成「解压失败」。
     */
    private fun extractAsset(
        ctx: Context,
        path: String,
        out: File,
        cancel: Downloader.Cancel? = null,
    ): Boolean =
        runCatching {
            ctx.assets.open(path).use { input ->
                FileOutputStream(out).use { o ->
                    val buf = ByteArray(256 * 1024)
                    while (true) {
                        if (cancel?.isCancelled == true) throw CancellationException("资产释放已取消：${out.name}")
                        val n = input.read(buf)
                        if (n <= 0) break
                        o.write(buf, 0, n)
                    }
                }
            }
            true
        }.onFailure { e ->
            if (e is CancellationException) throw e
        }.getOrDefault(false)

    // ---------- 下载 ----------
    //
    // 连接、写盘、进度、校验与上线已经收进 core/Downloader.kt（#729）。
    // 这里不再持有 HttpURLConnection：以前 AssetFetcher 与 UpdateChecker 各写一套，
    // UA、空读保护、取消传播都出现过一边有一边没有。
}
