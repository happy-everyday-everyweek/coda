package com.coda.mobileui.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 镜像与更新链路的纯逻辑守卫。
 *
 * 对应 issue：#242（? 结尾前缀不补斜杠）、#243（直连判定用 startsWith）、
 * #292（评分时间衰减）、#294（VPN 归类）、#404（清单字段校验）、
 * #406（响应体读取上限）、#410（更新包缓存保留）、#858（事件按各自年龄衰减）。
 */
class MirrorLedgerGuardTest {
    // ------------------------------------------------------------ #242
    @Test
    fun querySuffixPrefixIsNotGivenASlash() {
        assertEquals("https://down.npee.cn/?", GhMirrors.normalizePrefix("https://down.npee.cn/?"))
        assertEquals("https://m.example/?u=", GhMirrors.normalizePrefix("https://m.example/?u="))
        assertEquals("https://m.example/", GhMirrors.normalizePrefix("https://m.example"))
        assertEquals("https://m.example/", GhMirrors.normalizePrefix("https://m.example/"))
    }

    @Test
    fun npeeMirrorWrapsWithoutSlashAfterQueryMark() {
        val npee = GhMirrors.DEFAULT.first { it.id == "npee" }
        val raw = "https://github.com/o/r/releases/download/v1/a.apk"
        assertEquals(npee.prefix + raw, GhMirrors.wrap(npee.prefix, raw))
        assertTrue(!GhMirrors.wrap(npee.prefix, raw).contains("?/"))
    }

    // ------------------------------------------------------------ #243
    @Test
    fun wrapOnlyTreatsRealDirectPrefixAsDirect() {
        val raw = "https://github.com/o/r/archive/main.zip"
        // 真正的直连前缀：原样返回。
        assertEquals(raw, GhMirrors.wrap("https://github.com/", raw))
        // 代理参数里带 github.com 的前缀不能被误判成直连。
        val proxy = "https://p.example/?u=https://github.com/"
        assertEquals(proxy + raw, GhMirrors.wrap(proxy, raw))
        // 含 github.com 子串的其他主机也不能被误判。
        val cdn = "https://cdn.github.com.example.net/"
        assertEquals(cdn + raw, GhMirrors.wrap(cdn, raw))
    }

    // ------------------------------------------------------------ #292
    @Test
    fun failurePenaltyDecaysWithAge() {
        val now = 1_000_000_000_000L
        val day = 24L * 3600 * 1000
        val fresh = MirrorScoreboard.Stat("m", failed = 3, lastFailMs = now)
        val old = MirrorScoreboard.Stat("m", failed = 3, lastFailMs = now - 60 * day)
        val freshScore = MirrorScoreboard.scoreOf(fresh, now)
        val oldScore = MirrorScoreboard.scoreOf(old, now)
        assertTrue("旧失败应该比新失败扣分少：$oldScore vs $freshScore", oldScore > freshScore)
        assertTrue("久远失败应几乎不再扣分", oldScore > -50.0)
    }

    @Test
    fun verifiedCreditDoesNotGrowForever() {
        val now = 1_000_000_000_000L
        val few = MirrorScoreboard.Stat("m", verified = 3, lastOkMs = now)
        val tons = MirrorScoreboard.Stat("m", verified = 3000, lastOkMs = now)
        val diff = MirrorScoreboard.scoreOf(tons, now) - MirrorScoreboard.scoreOf(few, now)
        // 线性计分下 3000 vs 3 次会差出约 300 万分；对数压缩后差距应在数千分以内。
        assertTrue("历史成功计数不能无限膨胀压死其他镜像，diff=$diff", diff < 10_000.0)
    }

    @Test
    fun statWithoutTimestampsKeepsLegacyBehaviour() {
        val stat = MirrorScoreboard.Stat("m", verified = 2)
        // 旧账本没有时间戳：不衰减，保持既有测试语义（2 次成功 > 5 次失败）。
        assertTrue(MirrorScoreboard.scoreOf(stat) > 0)
        val bad = MirrorScoreboard.Stat("m", failed = 5)
        assertTrue(MirrorScoreboard.scoreOf(bad) < 0)
    }

    // ------------------------------------------------------------ #858
    @Test
    fun newFailureAfterLongSilenceDoesNotReviveHistoricalPenalty() {
        val now = 1_000_000_000_000L
        val year = 365L * 24 * 3600 * 1000
        // 一年前攒下 100 次失败；旧账本没有权重字段，得分只能靠总次数和单一时间戳。
        val slept =
            MirrorScoreboard.Stat("m", failed = 100, lastFailMs = now - year)
        val before = MirrorScoreboard.scoreOf(slept, now)
        val after =
            MirrorScoreboard.scoreOf(
                MirrorScoreboard.advance(slept, MirrorScoreboard.Outcome.FAILED, now),
                now,
            )
        val oneFreshFailure =
            MirrorScoreboard.scoreOf(
                MirrorScoreboard.Stat("m", failed = 1, lastFailMs = now, failedWeight = 1.0),
                now,
            )
        assertTrue("一年前的失败此时应几乎不再扣分：$before", before > -1.0)
        assertTrue("一次新失败不应把 100 次旧失败一起复活：before=$before after=$after", after > -200.0)
        assertEquals("新失败只该记它自己的权重", oneFreshFailure, after, 0.01)
    }

    @Test
    fun newSuccessAfterLongSilenceDoesNotReviveHistoricalCredit() {
        val now = 1_000_000_000_000L
        val year = 365L * 24 * 3600 * 1000
        // 已有权重的一年旧成绩：权重是最近一次事件时刻的等效次数（与静默时长无关，
        // 衰减发生在打分与下次记账时），静默一年后打分应接近 0；新成功只加自己。
        val slept =
            MirrorScoreboard.Stat(
                "m",
                verified = 100,
                lastOkMs = now - year,
                verifiedWeight = 100.0,
            )
        val before = MirrorScoreboard.scoreOf(slept, now)
        val after =
            MirrorScoreboard.scoreOf(
                MirrorScoreboard.advance(slept, MirrorScoreboard.Outcome.VERIFIED, now),
                now,
            )
        val oneFreshSuccess =
            MirrorScoreboard.scoreOf(
                MirrorScoreboard.Stat("m", verified = 1, lastOkMs = now, verifiedWeight = 1.0),
                now,
            )
        assertTrue("一年前的成功此时应几乎不再加分：$before", before < 1.0)
        assertTrue("一次新成功不应把 100 次旧信用一起复活：before=$before after=$after", after - before < 1000.0)
        assertEquals("新成功只该记它自己的权重", oneFreshSuccess, after, 0.01)
    }

    @Test
    fun eachEventKeepsItsOwnAgeWhenAccumulating() {
        val now = 1_000_000_000_000L
        val week = 7L * 24 * 3600 * 1000
        // 一周前的一次失败权重为 1；再记一次新失败时旧事件只剩一半，新事件记满 1，
        // 权重按其最近事件时刻（now）折算存盘。
        val stat =
            MirrorScoreboard.Stat("m", failed = 1, lastFailMs = now - week, failedWeight = 1.0)
        val next = MirrorScoreboard.advance(stat, MirrorScoreboard.Outcome.FAILED, now)
        assertEquals(1.5, next.failedWeight, 1e-9)
        val score = MirrorScoreboard.scoreOf(next, now)
        val oneFreshFailure =
            MirrorScoreboard.scoreOf(
                MirrorScoreboard.Stat("m", failed = 1, lastFailMs = now, failedWeight = 1.0),
                now,
            )
        val threeFreshFailures =
            MirrorScoreboard.scoreOf(
                MirrorScoreboard.Stat("m", failed = 3, lastFailMs = now, failedWeight = 3.0),
                now,
            )
        assertTrue("一周前的惩罚只剩一半，不应与三次全新鲜失败同罚：$score", score > threeFreshFailures)
        assertTrue("旧惩罚仍有残留，应比一次新失败扣得多：$score", score < oneFreshFailure)
    }

    @Test
    fun legacyEntryKeepsItsOldScoreBeforeMigration() {
        val now = 1_000_000_000_000L
        val year = 365L * 24 * 3600 * 1000
        // 旧账本（无权重字段）的分数必须与原公式 ln(1+count) × decay 一致，
        // 升级瞬间不能因为「压缩挪到衰减之后」而整体偏重（OCR #858）。
        val legacy = MirrorScoreboard.Stat("m", failed = 50, lastFailMs = now - year)
        val decay = Math.pow(0.5, 365.0 / 7.0)
        val expected = -Math.log1p(50.0) * decay * 200.0
        assertEquals(expected, MirrorScoreboard.scoreOf(legacy, now), 1e-9)
    }

    @Test
    fun migratingLegacyEntryCountsRawEventsNotCompressedScore() {
        val now = 1_000_000_000_000L
        val year = 365L * 24 * 3600 * 1000
        // 旧账本 100 次一年前的失败：迁移时权重取原始次数的等效值（随年龄衰减），
        // 不能把压缩后的 ln 值再当次数、经 exp 放成天文数字（OCR #858）。
        val legacy = MirrorScoreboard.Stat("m", failed = 100, lastFailMs = now - year)
        val migrated = MirrorScoreboard.advance(legacy, MirrorScoreboard.Outcome.FAILED, now)
        val expectedOldWeight = 100.0 * Math.pow(0.5, 365.0 / 7.0)
        assertEquals(expectedOldWeight + 1.0, migrated.failedWeight, 1e-6)
        val score = MirrorScoreboard.scoreOf(migrated, now)
        assertTrue("迁移后只该留下本次失败的量级：$score", score > -200.0)
        assertEquals(
            "迁移后的新事件与新账本记一次失败同分",
            MirrorScoreboard.scoreOf(MirrorScoreboard.Stat("m", failed = 1, lastFailMs = now, failedWeight = 1.0), now),
            score,
            0.01,
        )
        // 远期回归：一年半前的旧账本条目不能让权重溢出成 Infinity/NaN。
        val old = MirrorScoreboard.Stat("m", failed = 100, lastFailMs = now - 2 * year)
        val next = MirrorScoreboard.scoreOf(MirrorScoreboard.advance(old, MirrorScoreboard.Outcome.FAILED, now), now)
        assertTrue("旧条目迁移后分数必须有限：$next", next.isFinite() && next > -200.0)
    }

    // ------------------------------------------------------------ #294
    @Test
    fun vpnResolvesToUnderlyingTransport() {
        assertEquals(
            MirrorScoreboard.Net.WIFI,
            MirrorScoreboard.netOf(wifi = false, cellular = false, vpn = true, underlyingWifi = true, underlyingCellular = false),
        )
        assertEquals(
            MirrorScoreboard.Net.CELLULAR,
            MirrorScoreboard.netOf(wifi = false, cellular = false, vpn = true, underlyingWifi = false, underlyingCellular = true),
        )
        assertEquals(
            MirrorScoreboard.Net.OTHER,
            MirrorScoreboard.netOf(wifi = false, cellular = false, vpn = true, underlyingWifi = false, underlyingCellular = false),
        )
        // 直连判定优先于 VPN 逻辑。
        assertEquals(
            MirrorScoreboard.Net.WIFI,
            MirrorScoreboard.netOf(wifi = true, cellular = false, vpn = false, underlyingWifi = false, underlyingCellular = false),
        )
    }

    // ------------------------------------------------------------ #404
    @Test
    fun manifestRejectsNegativeSize() {
        val json = org.json.JSONObject(
            """{"versionCode":30,"apkUrl":"https://github.com/o/r/a.apk","size":-5,"sha256":"${"a".repeat(64)}"}""",
        )
        assertNull(UpdateChecker.parseManifest(json, "dev"))
    }

    @Test
    fun manifestRejectsMalformedSha256() {
        for (bad in listOf("xyz", "a".repeat(63), "g".repeat(64), "a".repeat(65))) {
            val json = org.json.JSONObject(
                """{"versionCode":30,"apkUrl":"https://github.com/o/r/a.apk","size":10,"sha256":"$bad"}""",
            )
            assertNull("sha256=$bad 应被拒绝", UpdateChecker.parseManifest(json, "dev"))
        }
    }

    @Test
    fun manifestNormalizesUppercaseSha256() {
        val json = org.json.JSONObject(
            """{"versionCode":30,"apkUrl":"https://github.com/o/r/a.apk","size":10,"sha256":"${"AB".repeat(32)}"}""",
        )
        val r = UpdateChecker.parseManifest(json, "dev")
        assertEquals("ab".repeat(32), r?.sha256)
    }

    @Test
    fun manifestWithoutSha256StillParsesForApiFallback() {
        val json = org.json.JSONObject(
            """{"versionCode":30,"apkUrl":"https://github.com/o/r/a.apk"}""",
        )
        val r = UpdateChecker.parseManifest(json, "dev")
        assertNotEquals(null, r)
        assertNull(r!!.sha256)
    }

    // ------------------------------------------------------------ #406
    @Test
    fun boundedReadStopsAtLimit() {
        val limit = 16
        val small = "0123456789".reader()
        assertEquals("0123456789", UpdateChecker.readBounded(small, limit))
        val exact = "0123456789abcdef".reader()
        assertEquals("0123456789abcdef", UpdateChecker.readBounded(exact, limit))
        val huge = "x".repeat(1024).reader()
        assertNull("超限响应必须判为无效而不是读完", UpdateChecker.readBounded(huge, limit))
    }

    // ------------------------------------------------------------ #410
    @Test
    fun cleanupKeepsDownloadedNewerPackages() {
        // 只保留已安装版本会把「下载好还没装」的包全部删掉，缓存永不命中。
        assertTrue(UpdateInstaller.shouldKeepApk("coda-29.apk", keepVersionCode = 28))
        assertTrue(UpdateInstaller.shouldKeepApk("coda-28.apk", keepVersionCode = 28))
        assertTrue(!UpdateInstaller.shouldKeepApk("coda-27.apk", keepVersionCode = 28))
        assertTrue(!UpdateInstaller.shouldKeepApk("random.apk", keepVersionCode = 28))
        assertTrue(!UpdateInstaller.shouldKeepApk("coda-abc.apk", keepVersionCode = 28))
    }
}