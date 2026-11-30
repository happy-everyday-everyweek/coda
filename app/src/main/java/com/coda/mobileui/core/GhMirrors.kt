package com.coda.mobileui.core

import android.os.Looper

/**
 * GitHub 加速镜像清单。
 *
 * 语义与 GitLink（happy-everyday-everyweek/gitlink 的 Mirror.kt）一致：
 * 最终 URL = prefix + 原始 GitHub 链接。清单按实测延迟排序，靠前的先试。
 *
 * 为什么把直连也放进来：镜像全挂时直连是最后一个可用选项，放在末尾而不是排除，
 * 否则网络好的用户反而下载不了。但直连对 /releases/download 大文件容易被限速，
 * 所以排最后。
 */
data class GhMirror(
    val id: String,
    val prefix: String,
    val note: String = "",
)

object GhMirrors {
    private const val TAG = "GhMirrors"

    /**
     * 不发网络请求的排序：只按历史成绩，没历史就保持清单顺序。
     *
     * 主线程调用与离线场景共用这一条路径。
     */
    internal fun rankOffline(
        mirrors: List<GhMirror>,
        history: Map<String, MirrorScoreboard.Stat>,
    ): List<GhMirror> {
        if (history.isEmpty()) return mirrors
        return mirrors.sortedByDescending { MirrorScoreboard.scoreOf(history[it.id]) }
    }

    /**
     * host 需要以分隔符结尾，否则拼出来的 URL 会把主机名和路径粘在一起。
     * `?` 与 `=` 是查询串前缀（如 npee 的 `https://down.npee.cn/?`）的合法结尾，
     * 再补 `/` 会把目标 URL 变成查询串里的路径片段，镜像端解析不到目标地址。
     */
    internal fun normalizePrefix(host: String): String =
        if (host.endsWith("/") || host.endsWith("?") || host.endsWith("=")) host else "$host/"
    private fun p(host: String): String = normalizePrefix(host)

    /**
     * 内置清单。
     *
     * 前一段是实测可用、按延迟升序的镜像；后一段是历史上用过但近期观测异常的，
     * 保留在队尾——镜像会恢复，删掉反而要重新找。每条的 note 只写结论，
     * 不写具体毫秒数：延迟随网络变化，写死会误导。
     */
    val DEFAULT: List<GhMirror> =
        listOf(
            GhMirror("cxkpro", p("https://ghproxy.cxkpro.top"), "实测可用"),
            GhMirror("gh-proxy", p("https://gh-proxy.com"), "实测可用"),
            GhMirror("geekertao", p("https://ghfile.geekertao.top"), "实测可用"),
            GhMirror("nxnow", p("https://gh.nxnow.top"), "实测可用"),
            GhMirror("ghfast", p("https://ghfast.top"), "实测可用，大文件曾验证"),
            GhMirror("npee", p("https://down.npee.cn/?"), "实测可用"),
            GhMirror("jasonzeng", p("https://gh.jasonzeng.dev"), "实测可用"),
            GhMirror("chjina", p("https://gh.chjina.com"), "实测可用"),
            GhMirror("monlor", p("https://gh.monlor.com"), "实测可用"),
            GhMirror("ghproxynethyph", p("https://gh-proxy.net"), "实测可用"),
            GhMirror("ednovas", p("https://github.ednovas.xyz"), "实测可用"),
            GhMirror("ghproxynet", p("https://ghproxy.net"), "大流量长连接不稳"),
            GhMirror("zwy", p("https://gh.zwy.one"), "实测可用"),
            GhMirror("mrhjx", p("https://gitproxy.mrhjx.cn"), "实测可用"),
            GhMirror("bokimoe", p("https://github.boki.moe"), "实测可用"),
            GhMirror("fastgitcc", p("https://fastgit.cc"), "实测可用"),
            GhMirror("crashmc", p("https://cdn.crashmc.com"), "实测可用"),
            GhMirror("monkeyray", p("https://ghproxy.monkeyray.net"), "实测可用"),
            // ---- 历史上观测异常，留作后续重试 ----
            GhMirror("ghproxymirror", p("https://mirror.ghproxy.com"), "曾异常"),
            GhMirror("workers", p("https://github.abskoop.workers.dev"), "曾异常"),
            GhMirror("tbedu", p("https://github.tbedu.top"), "曾异常"),
            GhMirror("yylx", p("https://git.yylx.win"), "曾异常"),
            GhMirror("xxooo", p("https://gh.xxooo.cf"), "曾异常"),
            GhMirror("xx9527", p("https://gh.xx9527.cn"), "曾异常"),
            // ---- 直连兜底：放最后 ----
            GhMirror("github", p("https://github.com"), "官方直连"),
        )

    /**
     * 把一个 GitHub 原始链接套上镜像前缀。
     *
     * 直连那条不套前缀——它的 prefix 就是 github.com，再套一次会变成
     * `https://github.com/https://github.com/...`。
     */
    fun wrap(
        prefix: String,
        rawUrl: String,
    ): String =
        // 「该源本身就指向目标」用 startsWith 判定：contains 会把
        // `https://p.example/?u=https://github.com/` 这类代理参数、
        // `https://cdn.github.com.example.net/` 这类主机误判成直连并静默跳过镜像。
        // 只有以 '/' 结尾的前缀才构成主机边界；以 '?'/'=' 结尾的前缀没有边界，
        // 裸主机（无尾斜杠）也不 startsWith 带斜杠的前缀，会拼出双前缀。
        if (prefix.endsWith("/") && (rawUrl == prefix.dropLast(1) || rawUrl.startsWith(prefix))) {
            rawUrl
        } else {
            prefix + rawUrl
        }

    /**
     * 小于这个体积的目标跳过测速。
     *
     * 测速要真实拉一段数据（十几 MB），比几 KB 的清单本身大三个数量级；
     * 在这种量级上比较吞吐没有意义，多等十几秒纯属浪费。ping 仍然做，
     * 因为它只做 TCP 握手、几乎不花流量，筛掉死源的价值还是有的。
     */
    const val SPEEDTEST_MIN_BYTES = 1L * 1024 * 1024

    /**
     * 排出一批「按可信度降序」的候选源，供逐个降级尝试。
     *
     * 这是「ping 筛活 → 测速排序」的唯一实现。之前 AssetFetcher 里有一份，
     * 检查更新又照着写了一份——同一套策略写两遍，改一处必然漏一处。抽到这里
     * 之后两边都只调这一个函数，策略只有一处可改。
     *
     * 测速是固定步骤，不做成可选：清单顺序是历史观测，跟当前网络无关，
     * 只按它挑源等于放弃择优。慢源上多等的时间，比测速本身花掉的更多。
     *
     * 唯一例外是体积：小于 [SPEEDTEST_MIN_BYTES]（1MB）的目标跳过测速，
     * 只按 ping 延迟排序。测速自身要拉的数据比目标还大，为几 KB 的清单
     * 花掉十几秒和十几 MB 不划算；但 ping 仍然做，它几乎不花流量。
     *
     * @param probeUrl 用哪个真实链接测吞吐，必须传。同时它也是被测量的对象，
     *   所以必须是幂等资源（同一链接重复请求得到同样内容）——本类服务的
     *   releases 静态下载正是这种。
     * @param bytes 目标体积，用来判断值不值得测速；<= 0 视为未知，按测速处理。
     * @return 原始清单的一个排列，不会丢源。全部 ping 不通时按清单原顺序返回
     *   ——有些镜像在 TCP 握手阶段就拒，实际 GET 却能过，不能因为 ping 失败就放弃它。
     */
    internal fun rank(
        probeUrl: String,
        mirrors: List<GhMirror> = DEFAULT,
        bytes: Long = 0,
        /** 历史账本（按当前网络类型取出）。传空表示没有历史。 */
        history: Map<String, MirrorScoreboard.Stat> = emptyMap(),
        onLog: (String) -> Unit = {},
        cancel: Downloader.Cancel? = null,
    ): List<GhMirror> {
        require(probeUrl.isNotBlank()) { "rank() 必须给出真实链接用于测速" }
        // 取消检查点（OCR r9 medium）：ping 与测速各是一段长阻塞，
        // 段间查一次让退出页面的调用方尽快解脱。
        if (cancel?.isCancelled == true) throw java.util.concurrent.CancellationException("镜像排序已取消")
        // 主线程调到这里时不做任何网络探测：ping 与测速都是阻塞 IO，
        // 几十条镜像挨个握手足以把界面卡到 ANR。退化成「历史成绩 + 清单顺序」，
        // 并留下日志说明调用点该挪到后台线程。
        if (Looper.myLooper() == Looper.getMainLooper()) {
            AppLog.w(TAG, "rank() 在主线程调用，已跳过连通性探测")
            onLog("在主线程调用镜像排序，跳过连通性探测")
            return rankOffline(mirrors, history)
        }
        onLog("探测镜像连通性…")
        val pinged =
            runCatching { MirrorSpeedTester.pingAll(mirrors, cancel = cancel) }
                .getOrElse { e ->
                    // 线程池创建失败 / 拒绝执行等异常不能被当成「有源可用」继续，
                    // 也不能直接抛给调用方：退化成历史成绩或清单顺序仍然可以试着下载。
                    AppLog.w(TAG, "pingAll 异常，退化为历史排序：${e.javaClass.simpleName}: ${e.message}")
                    onLog("镜像探测异常，按历史成绩排序后盲试")
                    return rankOffline(mirrors, history)
                }
        // OCR r12：pingAll 取消时返回部分/空结果而不是抛异常——不复查会把取消
        // 伪装成「没有镜像能 ping 通」，小文件分支还会拿半份数据排序。
        if (cancel?.isCancelled == true) throw java.util.concurrent.CancellationException("镜像排序已取消")
        // 过滤一次复用：两次 filter 是两份中间集合；latencyOf 只有小文件分支用，
        // 大文件走测速路径时不为它白建一张 map。
        val okPings = pinged.filter { it.ok }
        val alive = okPings.map { it.mirror }
        if (alive.isEmpty()) {
            // 全都不通时也要用历史成绩排序（OCR low #827）：这种情况恰恰是「探测不可信、
            // 只能靠历史成功记录」的场景，而主线程路径的 rankOffline 就是这么做的。
            onLog("没有镜像能 ping 通，按历史成绩排序后盲试")
            return rankOffline(mirrors, history)
        }
        onLog("${alive.size}/${mirrors.size} 个镜像可连通")

        if (bytes in 1 until SPEEDTEST_MIN_BYTES) {
            val latencyOf = okPings.associate { it.mirror.id to it.latencyMs }
            // 小文件的核心改动：以前这里直接 `return alive`，也就是只按 ping 延迟排。
            // 但 ping 只测 TCP 握手，一个「握手 80ms、传数据 3KB/s」的镜像会排在
            // 前面，几 KB 的清单被它拖上几分钟。现在把历史成绩折算成分数参与排序：
            // 大小和延迟之外，谁在这类网络下真递过正确内容，谁就往前站。
            val scored =
                alive
                    .map { m ->
                        val stat = history[m.id]
                        val score = MirrorScoreboard.scoreOf(stat)
                        // 延迟做次级排序：同分时快的在前。把毫秒量级压到很小的权重，
                        // 不至于盖过「校验通过」这种强证据。
                        val latencyPenalty = (latencyOf[m.id] ?: 0L) / 1000.0
                        m to (score - latencyPenalty)
                    }.sortedByDescending { it.second }
            val hasHistory = scored.any { (history[it.first.id]?.samples ?: 0) > 0 }
            onLog(
                if (hasHistory) {
                    // OCR low #247：probeUrl 探测常传 bytes=1，整数除法会打成「0KB」。
                        // 小于 1KB 时按字节显示；指标名按实际算法（历史综合评分）写。
                        "目标 ${if (bytes < 1024) "${bytes}B" else "${bytes / 1024}KB"}，小于 1MB，" +
                            "按「历史校验通过率+失败惩罚+平均速度」的综合评分排序" +
                        "（首选 ${scored.first().first.id}）"
                } else {
                    "目标 ${if (bytes < 1024) "${bytes}B" else "${bytes / 1024}KB"}，小于 1MB，暂无可用的历史成绩，按 ping 延迟排序"
                },
            )
            return scored.map { it.first }
        }

        onLog("测速挑选镜像…")
        if (cancel?.isCancelled == true) throw java.util.concurrent.CancellationException("镜像排序已取消")
        val usable =
            runCatching {
                MirrorSpeedTester
                    .testAll(alive, probeUrl, cancel = cancel)
                    .filter { it.ok && it.sustainedBps > 0 }
            }.getOrElse { e ->
                // 测速阶段整体异常（线程池/OOM 等）同样降级，不让排序把下载流程打断。
                AppLog.w(TAG, "testAll 异常，退化为历史排序：${e.javaClass.simpleName}: ${e.message}")
                onLog("镜像测速异常，按历史成绩排序后盲试")
                return rankOffline(mirrors, history)
            }
        // OCR r12：testAll 取消同样静默返回截断结果，事后复查保证契约一致，
        // 不再基于半份测速数据打「选定 X」的误导日志。
        if (cancel?.isCancelled == true) throw java.util.concurrent.CancellationException("镜像排序已取消")
        if (usable.isEmpty()) {
            onLog("测速无结果，按 ping 延迟顺序尝试")
            return alive
        }
        // 大文件以本次测速为准（当场测的比历史更贴近此刻），
        // 历史只做同档微调：两个源测速接近时，历史上校验通过过的优先。
        val ranked =
            usable
                .map { r ->
                    // bonus 与 score 同量纲：按百分比折算（score 是 bytes/s），
                    // 否则 ±400 B/s 相对几 MB/s 完全不可见，历史永远不参与排序。
                    val bonus = (MirrorScoreboard.scoreOf(history[r.mirror.id]) / 1000.0).coerceIn(-0.15, 0.15)
                    r to (r.score * (1.0 + bonus))
                }.sortedByDescending { it.second }
        val best = ranked.first().first
        onLog("选定 ${best.mirror.id}（${"%.1f MB/s".format(best.sustainedBps / 1024.0 / 1024.0)}）")
        // 测出速度的排前面，剩下的活源接在后面：前者优先，但一个都不丢。
        // OCR low #246：差集用 id 集合一次完成，不再对每个存活镜像扫一遍 usable。
        val scoredIds = usable.map { it.mirror.id }.toHashSet()
        // 兑现「不会丢源」：ping 失败的源接在最后，仍然给它一次 GET 的机会。
        val aliveIds = alive.map { it.id }.toHashSet()
        return ranked.map { it.first.mirror } +
            alive.filter { it.id !in scoredIds } +
            mirrors.filter { it.id !in aliveIds }
    }
}
