package com.coda.mobileui.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import org.json.JSONObject
import java.io.File

/**
 * 镜像站的历史表现账本。
 *
 * 【为什么需要】
 * 原来只有两条路：ping 筛活、大文件测速。小文件（<1MB）为了省时间跳过测速，
 * 于是只能按 GhMirrors.DEFAULT 的写死顺序盲试——那个顺序是几个月前某次网络下
 * 的历史观测，跟用户此刻在 Wi-Fi 还是流量、连的是哪家运营商毫无关系。
 * 结果就是几 KB 的文件卡在某个半死的镜像上，握手能过、传数据龟速，
 * 一路拖着不超时，用户看着进度条几分钟不动。
 *
 * 【做什么】
 * 每完成一次真实下载就把结果记下来（成功/哈希是否通过/字节数/耗时），
 * 下次开始前用它给候选源打分。小文件也能受益：不需要重新测速，
 * 直接看历史谁在「当前这类网络」下真的递过内容。
 *
 * 【为什么按网络分桶】
 * 同一条镜像在 Wi-Fi 和蜂窝下的表现经常差两个数量级：有的镜像对移动网络
 * 限速、有的对家宽友好。合并统计会让两边互相污染，所以 Wi-Fi、蜂窝、
 * 其他各存一份，切换网络后自然用另一套历史。
 *
 * 【打分倾向】
 * 哈希校验通过是最高权重——这条信息最稀缺也最可信：它证明「这个源在这类
 * 网络下真的把正确内容递完了」。速度次之，且对失败做时间衰减，
 * 让坏源有机会恢复（镜像确实会修好、也会新挂）。
 */
object MirrorScoreboard {
    private const val TAG = "MirrorScore"
    private const val FILE_NAME = "mirror_scores.json"

    /** 账本文件的读改写互斥锁，见 [record]。 */
    private val lock = Any()

    /** 网络分桶。键写进 JSON，改名等于清空历史，别随意改。 */
    enum class Net { WIFI, CELLULAR, OTHER }

    /**
     * 一条镜像在某类网络下的累计成绩。
     *
     * 次数（[verified] 等）用于展示，也是旧账本没有权重字段时的评分回退值；
     * 评分真正看的是 [verifiedWeight] 等「按事件年龄加权后的等效次数」。
     * 只记一个 last*Ms 再对总次数乘一次衰减，等于把所有历史事件都当成最后一次
     * 事件发生（#858）：静默一年后一次失败会把上百次旧惩罚一起拽回现在。
     * 权重在每次记账时先按半衰期衰减到当前时刻再加 1，每个事件保留自己的年龄。
     */
    data class Stat(
        val id: String,
        /** 成功且哈希（或大小）校验通过的次数。 */
        val verified: Int = 0,
        /** 下载完成但内容校验不通过的次数——被改写/被截断，比连不上更该避。 */
        val hashFailed: Int = 0,
        /** 连不上、HTTP 错误、超时等硬失败次数。 */
        val failed: Int = 0,
        /** 成功下载的累计字节与累计毫秒，用来算平均速度。 */
        val okBytes: Long = 0,
        val okMs: Long = 0,
        /** 最近一次成功/失败的时间戳（epoch ms）。0 表示旧账本没记，评分退化为不衰减。 */
        val lastOkMs: Long = 0,
        val lastFailMs: Long = 0,
        /** 最近一次哈希失败的时间戳。与 [lastFailMs] 分开记：两类失败的衰减年龄往往不同步。 */
        val lastHashFailMs: Long = 0,
        /**
         * 按事件年龄加权后的累计次数，值折算到该类最近一次事件的时刻。
         * 0 表示旧账本没有该字段，评分回退到 [verified] 等原始计数。
         */
        val verifiedWeight: Double = 0.0,
        val hashFailedWeight: Double = 0.0,
        val failedWeight: Double = 0.0,
    ) {
        /** 平均速度（字节/秒）。样本不足或没成功过时为 0。 */
        val avgBps: Double
            get() = if (okMs <= 0 || okBytes <= 0) 0.0 else okBytes * 1000.0 / okMs

        val samples: Int get() = verified + hashFailed + failed
    }

    // ------------------------------------------------------------ 网络判定

    /**
     * 判定当前是哪类网络。
     *
     * 用 ConnectivityManager 的 activeNetwork，不用 NetworkInfo（已废弃且
     * 多网络场景下取值不准）。拿不到就归 OTHER——宁可少用历史，
     * 也不要把 Wi-Fi 的成绩当成流量的。
     */
    fun currentNet(ctx: Context): Net =
        runCatching {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return Net.OTHER
            // VPN 的底层网络拿不到：getUnderlyingNetworks 是 @SystemApi（还要
            // NETWORK_SETTINGS 权限），普通应用反射读取在 Android 9+ 的隐藏 API
            // 限制下基本必失败。曾用 runCatching 反射试过，失败被静默吞掉后
            // VPN 恒落 OTHER 桶——逻辑看起来生效、实际从不生效，这类问题
            // 潜伏得比没有还糟。所以直面事实：VPN（含 VPN-over-Wi-Fi /
            // VPN-over-Cellular）统一归 OTHER，两种会话共用一份「其他」历史，
            // 等公开 API 可用后再区分。
            // （netOf 仍保留 underlying 参数与对应分支，供单测和未来接入用。）
            netOf(
                wifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
                cellular = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR),
                vpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN),
                underlyingWifi = false,
                underlyingCellular = false,
            )
        }.getOrDefault(Net.OTHER)

    /** 网络归类的纯逻辑（与 Android API 解耦，便于单测）。直连判定优先于 VPN。 */
    internal fun netOf(
        wifi: Boolean,
        cellular: Boolean,
        vpn: Boolean,
        underlyingWifi: Boolean,
        underlyingCellular: Boolean,
    ): Net =
        when {
            wifi -> Net.WIFI
            cellular -> Net.CELLULAR
            vpn && underlyingWifi -> Net.WIFI
            vpn && underlyingCellular -> Net.CELLULAR
            else -> Net.OTHER
        }

    // ------------------------------------------------------------ 读写

    private fun fileOf(ctx: Context): File = File(ctx.filesDir, FILE_NAME)

    /**
     * 读出全部历史。结构：{ "wifi": { mirrorId: {...} }, "cellular": {...}, ... }
     *
     * 读失败一律当空表：账本只是加速用的，坏了不该让下载流程失败。
     */
    fun load(
        ctx: Context,
        net: Net,
    ): Map<String, Stat> =
        // 读也要持锁：record 的读-改-写中间态是半截文件，
        // 不加锁的读取会把它解析失败后退化成空历史，战绩「消失」。
        synchronized(lock) {
            runCatching {
                val f = fileOf(ctx)
                // 注意：这里不能用裸 return（会从 runCatching 的 lambda 非局部返回，
                // 语义上能过编译但可读性差且容易在后续改动里出错），改成 if/else 求值。
                if (!f.isFile) {
                    emptyMap()
                } else {
                    val root = JSONObject(f.readText())
                    val bucket = root.optJSONObject(bucketKey(net))
                    if (bucket == null) {
                        emptyMap()
                    } else {
                        val out = HashMap<String, Stat>(bucket.length())
                        val keys = bucket.keys()
                        while (keys.hasNext()) {
                            val id = keys.next()
                            val o = bucket.optJSONObject(id) ?: continue
                            out[id] = statOf(id, o)
                        }
                        out
                    }
                }
            }.getOrElse { e ->
                // 与 record（#762）相同的处理：备份成功后清掉损坏原件。
                // 只备份不清理的话，此后每次 load 都在同一份坏文件上重复
                // 解析失败→备份已存在变 no-op→按空表返回，读多写少的流程里
                // 历史看起来永久丢失。原件已留 .corrupt 副本，可手工恢复。
                val f = fileOf(ctx)
                if (backupCorrupt(f)) {
                    runCatching { f.delete() }
                    AppLog.w(TAG, "读取镜像账本失败，已备份原件并按空账本继续：${e.javaClass.simpleName}: ${e.message}")
                } else {
                    // 备份失败不动原件：保留手工抢救机会。
                    AppLog.w(TAG, "读取镜像账本失败，按空账本处理：${e.javaClass.simpleName}: ${e.message}")
                }
                emptyMap()
            }
        }

    /**
     * 从账本 JSON 还原一条成绩。旧账本没有权重字段（[Stat.verifiedWeight] 等）时留 0，
     * 评分回退到原始次数；也兼容把哈希失败时间记在 lastFailMs 的更旧版本。
     */
    private fun statOf(
        id: String,
        o: JSONObject,
    ): Stat =
        Stat(
            id = id,
            verified = o.optInt("verified", 0),
            hashFailed = o.optInt("hashFailed", 0),
            failed = o.optInt("failed", 0),
            okBytes = o.optLong("okBytes", 0),
            okMs = o.optLong("okMs", 0),
            lastOkMs = o.optLong("lastOkMs", 0),
            lastFailMs = o.optLong("lastFailMs", 0),
            // 旧账本把哈希失败的时间也记在 lastFailMs 里（本键为新增），
            // 缺失时回退过去：旧条目的哈希惩罚按原时间戳继续衰减，
            // 否则 0 时间戳会让它变成永不衰减的固定惩罚。
            lastHashFailMs = o.optLong("lastHashFailMs", o.optLong("lastFailMs", 0)),
            verifiedWeight = weightOf(o, "verifiedWeight"),
            hashFailedWeight = weightOf(o, "hashFailedWeight"),
            failedWeight = weightOf(o, "failedWeight"),
        )

    /** 读权重字段；坏值（NaN/负数）按缺失处理，让评分回退到原始次数。 */
    private fun weightOf(
        o: JSONObject,
        key: String,
    ): Double = o.optDouble(key, 0.0).takeIf { it.isFinite() && it > 0 } ?: 0.0

    private fun jsonOf(stat: Stat): JSONObject =
        JSONObject()
            .put("verified", stat.verified)
            .put("hashFailed", stat.hashFailed)
            .put("failed", stat.failed)
            .put("okBytes", stat.okBytes)
            .put("okMs", stat.okMs)
            .put("lastOkMs", stat.lastOkMs)
            .put("lastFailMs", stat.lastFailMs)
            .put("lastHashFailMs", stat.lastHashFailMs)
            .put("verifiedWeight", stat.verifiedWeight)
            .put("hashFailedWeight", stat.hashFailedWeight)
            .put("failedWeight", stat.failedWeight)

    /** 把一条结果合并进账本并落盘。写失败只记日志，不影响下载结果。 */
    fun record(
        ctx: Context,
        net: Net,
        id: String,
        outcome: Outcome,
        bytes: Long = 0,
        elapsedMs: Long = 0,
    ) {
        if (id.isBlank()) return
        // 账本是「读-改-写」一个共享 JSON 文件。检查更新会并发拉 dev 与 release
        // 两份清单，资产下载也可能与它并行，不加锁就会互相覆盖，
        // 表现是「明明下载成功过，账本里却没几条」。
        runCatching {
            synchronized(lock) {
                val f = fileOf(ctx)
                // 账本损坏时不能拿空表接着写：那会把还能手工抢救的历史直接抹掉。
                val root =
                    if (f.isFile) {
                        runCatching { JSONObject(f.readText()) }.getOrElse { e ->
                            // 备份成功后清掉损坏原件并用空表继续（#762）：
                            // 只备份不清理的话，此后每次 record 都在同一份坏文件上
                            // 解析失败→备份已存在变 no-op→跳过写，账本永久停摆。
                            // 原件已留 .corrupt 副本，从空表重新积累是安全的。
                            val backed = backupCorrupt(f)
                            if (backed) {
                                runCatching { f.delete() }
                                AppLog.w(TAG, "镜像账本解析失败，已备份原件并从空账本重新记账：${e.message}")
                                JSONObject()
                            } else {
                                // 备份失败不能动原件：跳过本次写，保留手工抢救机会。
                                AppLog.w(TAG, "镜像账本解析失败且备份未成功，本次不记账：${e.message}")
                                return@synchronized
                            }
                        }
                    } else {
                        JSONObject()
                    }
                val key = bucketKey(net)
                val bucket = root.optJSONObject(key) ?: JSONObject().also { root.put(key, it) }
                val old = bucket.optJSONObject(id)?.let { statOf(id, it) } ?: Stat(id)
                val next = advance(old, outcome, System.currentTimeMillis(), bytes, elapsedMs)
                bucket.put(id, jsonOf(next))
                if (!writeAtomic(f, root.toString())) {
                    AppLog.w(TAG, "写镜像账本失败：替换未完成")
                }
                AppLog.i(
                    TAG,
                    "记账 $key/$id $outcome bytes=$bytes ms=$elapsedMs " +
                        "→ 校验通过=${next.verified} 哈希失败=${next.hashFailed} " +
                        "硬失败=${next.failed} 有效权重=${next.verifiedWeight}/${next.hashFailedWeight}/${next.failedWeight}",
                )
            }
        }.onFailure {
            AppLog.w(TAG, "写镜像账本失败：${it.javaClass.simpleName}: ${it.message}")
        }
    }

    /**
     * 把一次下载结果并入 [stat]，不落盘，便于单测。
     *
     * 关键在 [bringForward]：只把「本次同类事件」已有的权重按半衰期衰减到 [nowMs]，
     * 再加这一次的 1；其他计数器保持各自最后事件时刻的权重不动，打分时再按各自
     * 年龄衰减。旧实现只更新 last*Ms 再用 ln(1+总数) 乘一次衰减，等价于把所有
     * 历史事件都当成刚发生——静默越久，一次新事件复活的旧账越多（#858）。
     */
    internal fun advance(
        stat: Stat,
        outcome: Outcome,
        nowMs: Long,
        bytes: Long = 0,
        elapsedMs: Long = 0,
    ): Stat {
        var verified = stat.verified
        var hashFailed = stat.hashFailed
        var failed = stat.failed
        var verifiedWeight = stat.verifiedWeight
        var hashFailedWeight = stat.hashFailedWeight
        var failedWeight = stat.failedWeight
        var okBytes = stat.okBytes
        var okMs = stat.okMs
        var lastOkMs = stat.lastOkMs
        var lastFailMs = stat.lastFailMs
        var lastHashFailMs = stat.lastHashFailMs
        when (outcome) {
            Outcome.VERIFIED -> {
                verified += 1
                // 先把旧权重衰减到本次事件时刻，再加本次事件；等价于每个事件
                // 独立按自己的年龄计权，而不是把总次数整体拽到 now。
                verifiedWeight =
                    bringForward(stat.verifiedWeight, stat.verified, stat.lastOkMs, nowMs) + 1.0
                lastOkMs = nowMs
                // 只有成功样本才计入速度，失败的耗时不代表带宽。
                if (bytes > 0 && elapsedMs > 0) {
                    okBytes += bytes
                    okMs += elapsedMs
                }
            }

            // 哈希失败与硬失败分开记账，两类计数器各自衰减，互不刷新对方的年龄。
            Outcome.HASH_FAILED -> {
                hashFailed += 1
                hashFailedWeight =
                    bringForward(stat.hashFailedWeight, stat.hashFailed, stat.lastHashFailMs, nowMs) + 1.0
                lastHashFailMs = nowMs
            }

            Outcome.FAILED -> {
                failed += 1
                failedWeight =
                    bringForward(stat.failedWeight, stat.failed, stat.lastFailMs, nowMs) + 1.0
                lastFailMs = nowMs
            }
        }
        return stat.copy(
            verified = verified,
            hashFailed = hashFailed,
            failed = failed,
            okBytes = okBytes,
            okMs = okMs,
            lastOkMs = lastOkMs,
            lastFailMs = lastFailMs,
            lastHashFailMs = lastHashFailMs,
            verifiedWeight = verifiedWeight,
            hashFailedWeight = hashFailedWeight,
            failedWeight = failedWeight,
        )
    }

    /**
     * 把上次记账时存下的权重衰减到 [nowMs]。
     *
     * 旧账本没有权重字段时用原始次数当权重（它们与最后一次事件同一时刻），
     * 升级后不会凭空多出或丢掉信用。没有时间戳时按不衰减处理。
     */
    private fun bringForward(
        weight: Double,
        count: Int,
        lastEventMs: Long,
        nowMs: Long,
    ): Double {
        if (count <= 0) return 0.0
        val base = if (weight > 0) weight else count.toDouble()
        return base * decay(lastEventMs, nowMs)
    }

    /** 7 天半衰期；时间戳缺失（旧账本）时不衰减。 */
    private fun decay(
        lastEventMs: Long,
        nowMs: Long,
    ): Double {
        if (lastEventMs <= 0) return 1.0
        val ageDays = ((nowMs - lastEventMs).coerceAtLeast(0L)) / (24.0 * 3600 * 1000)
        return Math.pow(0.5, ageDays / 7.0)
    }

    /** 备份一份解析失败的账本；已有备份时保留最早那份。 */
    /** 备份损坏原件；返回是否已有可用副本（新拷成功或副本已存在）。 */
    private fun backupCorrupt(f: File): Boolean =
        runCatching {
            val backup = File(f.parentFile, f.name + ".corrupt")
            if (backup.exists()) return@runCatching true
            if (f.isFile) {
                f.copyTo(backup, overwrite = false)
                true
            } else {
                false
            }
        }.getOrDefault(false)

    /**
     * 先写临时文件再改名。
     *
     * 直接 writeText 会在目标文件上留下半截 JSON：下载流程同时读账本时读到半截就当空表，
     * 历史成绩白丢。
     */
    private fun writeAtomic(
        target: File,
        text: String,
    ): Boolean =
        runCatching {
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, target.name + "." + System.nanoTime() + ".tmp")
            try {
                tmp.writeText(text)
                if (!tmp.renameTo(target)) throw IllegalStateException("替换 ${target.name} 失败")
                true
            } finally {
                if (tmp.exists()) runCatching { tmp.delete() }
            }
        }.getOrDefault(false)

    private fun bucketKey(net: Net): String =
        when (net) {
            Net.WIFI -> "wifi"
            Net.CELLULAR -> "cellular"
            Net.OTHER -> "other"
        }

    /** 一次下载的结论。 */
    enum class Outcome { VERIFIED, HASH_FAILED, FAILED }

    // ------------------------------------------------------------ 打分

    /**
     * 给一个镜像打分，越大越优先。
     *
     * 权重设计：
     *  · 哈希通过 +1000/次：最可信的证据，说明这个源在这类网络下真能递对内容。
     *  · 哈希失败 −1500/次：比连不上更该躲。连不上只是慢，递错内容是白下。
     *  · 硬失败 −200/次：握手都过不去或超时。
     *  · 速度项：以 1MB/s 为基准换算成「等效成功加成」，上限 ±600，
     *    避免一个超快的大文件样本把整张表永久压死。
     *
     * 没样本时返回 0（中性），由调用方用 ping 延迟做次级排序。
     */
    fun scoreOf(
        stat: Stat?,
        nowMs: Long = System.currentTimeMillis(),
    ): Double {
        if (stat == null || stat.samples == 0) return 0.0
        var s = 0.0
        // 每个事件在记账时就按自己的年龄折算成权重（见 advance），这里只把
        // 权重从「最后一次同类事件」再衰到 now。一次新事件只会加上它自己的 1，
        // 不会把历史惩罚/信用整体刷新到当前时刻（#858）。
        s += credit(stat.verified, stat.verifiedWeight, stat.lastOkMs, nowMs) * 1000.0
        s -= credit(stat.hashFailed, stat.hashFailedWeight, stat.lastHashFailMs, nowMs) * 1500.0
        s -= credit(stat.failed, stat.failedWeight, stat.lastFailMs, nowMs) * 200.0
        val bps = stat.avgBps
        if (bps > 0) {
            // log2 压缩：1MB/s → 0，8MB/s → +180，64KB/s → −240。
            // OCR low #295：bps>0 已保证 ratio>0，原来那层 if(ratio>0) 是死分支，
            // 反而把真正的守卫条件藏起来了。拉平。
            val ref = 1024.0 * 1024.0
            val pts = (Math.log(bps / ref) / Math.log(2.0)) * 60.0
            s += pts.coerceIn(-600.0, 600.0)
        }
        return s
    }

    /**
     * 把一个计数器的加权次数折算成「当前有效信用」：
     *  · 权重已按每个事件的年龄累乘衰减（见 [advance]），这里只是再衰到 now；
     *  · 对数压缩 ln(1+w)：即使事件频繁，有效权重也有上限，历史不会无限膨胀；
     *  · 旧账本没有权重字段时退回原始次数；时间戳缺失时不衰减。
     */
    private fun credit(
        count: Int,
        weight: Double,
        lastEventMs: Long,
        nowMs: Long,
    ): Double {
        if (count <= 0) return 0.0
        // 没有权重字段时用原始次数：旧账本的所有事件都与最后一次事件同一时刻，
        // 不能丢信用，也不能退回线性计数让 verified=50 永久霸榜。
        val base = if (weight > 0) weight else count.toDouble()
        return Math.log1p(base * decay(lastEventMs, nowMs))
    }
}
