package com.coda.mobileui.ui

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 数学模型测试（对应 corner-dots 参考实现的数学测试，#1137）。
 *
 * 纯 JVM 测试，不依赖 Android/Robolectric；数值期望来自 corner-dots.ts 的参考方程
 * （Node 24 计算）。
 */
class CornerDotsModelTest {
    private val states = CornerDotsState.entries

    private fun assertClose(
        message: String,
        expected: Double,
        actual: Double,
        eps: Double,
    ) {
        assertTrue("$message: expected $expected but was $actual (eps=$eps)", abs(expected - actual) <= eps)
    }

    private fun assertSample(
        message: String,
        expected: List<CornerDotSample>,
        actual: List<CornerDotSample>,
        eps: Double = 1e-9,
    ) {
        assertEquals("$message: dot count", expected.size, actual.size)
        expected.zip(actual).forEachIndexed { k, (e, a) ->
            assertClose("$message: dot $k cx", e.cx, a.cx, eps)
            assertClose("$message: dot $k cy", e.cy, a.cy, eps)
            assertClose("$message: dot $k rx", e.rx, a.rx, eps)
            assertClose("$message: dot $k ry", e.ry, a.ry, eps)
            assertClose("$message: dot $k opacity", e.opacity, a.opacity, eps)
        }
    }

    // ------------------------------------------------------------------
    // 配置与常量
    // ------------------------------------------------------------------

    @Test
    fun stateConfigsMatchReference() {
        val expected =
            mapOf(
                CornerDotsState.DEFAULT to CornerDotsConfig(1.3333, listOf(0.0, 0.5), 3),
                CornerDotsState.SEARCH to CornerDotsConfig(0.6667, listOf(0.0, 0.5), 3),
                CornerDotsState.WRITE to CornerDotsConfig(2.0, listOf(0.0, 0.333, 0.667), 3),
                CornerDotsState.READ to CornerDotsConfig(2.0, listOf(0.0, 0.5), 3),
                CornerDotsState.CODE to CornerDotsConfig(2.5, listOf(0.0, 0.25, 0.5, 0.75), 4),
                CornerDotsState.THINK to CornerDotsConfig(3.6667, listOf(0.0, 0.5), 3),
            )
        assertEquals(expected.keys, CornerDotsModel.STATE_CONFIGS.keys)
        expected.forEach { (state, config) ->
            val actual = CornerDotsModel.STATE_CONFIGS.getValue(state)
            assertEquals("$state period", config.period, actual.period, 0.0)
            assertEquals("$state seams", config.seams, actual.seams)
            assertEquals("$state dots", config.dots, actual.dots)
        }
        // 只有 search 的身份周期是 3 圈，其余每圈回到自身轨迹。
        states.forEach { state ->
            val loops = CornerDotsModel.STATE_CONFIGS.getValue(state).identityLoops
            assertEquals("$state identity loops", if (state == CornerDotsState.SEARCH) 3 else 1, loops)
        }
    }

    @Test
    fun hubConstantMatchesReference() {
        assertEquals(CornerDotSample(24.0, 24.0, 4.1, 4.1, 1.0), CornerDotsModel.HUB)
    }

    @Test
    fun normalizeMapsIdleAliasAndRejectsUnknownStates() {
        assertEquals(CornerDotsState.DEFAULT, CornerDotsModel.normalize("idle"))
        states.forEach { state ->
            assertEquals(state, CornerDotsModel.normalize(state.id))
        }
        // 未知 / 空串 / 原型属性名都抛 IllegalArgumentException（对应 RangeError）。
        listOf("nope", "toString", "", "DEFAULT", "Default", " idle", "idle ").forEach { bad ->
            val error = assertThrows(IllegalArgumentException::class.java) { CornerDotsModel.normalize(bad) }
            assertTrue("message mentions the bad state", error.message.orEmpty().contains(bad))
        }
    }

    // ------------------------------------------------------------------
    // 有限性与跨循环连续性
    // ------------------------------------------------------------------

    @Test
    fun everyStateIsFiniteAndContinuousAcrossLoopWraps() {
        val eps = 1e-7
        for (state in states) {
            for (i in 0..1000) {
                for (dot in CornerDotsModel.evaluateState(state, i / 1000.0)) {
                    assertTrue("$state: non-finite value $dot", dot.isFinite())
                    assertTrue("$state: non-positive rx $dot", dot.rx > 0.0)
                    assertTrue("$state: non-positive ry $dot", dot.ry > 0.0)
                    assertEquals(1.0, dot.opacity, 0.0)
                }
            }
            // 六次回绕覆盖最长的点身份置换周期（search 为 3）。
            for (loop in 1..6) {
                val before = CornerDotsModel.evaluateState(state, loop - eps)
                val after = CornerDotsModel.evaluateState(state, loop.toDouble())
                assertEquals("$state dots are stable across wrap $loop", before.size, after.size)
                assertEquals(
                    "$state dot count matches config",
                    CornerDotsModel.STATE_CONFIGS.getValue(state).dots,
                    before.size,
                )
                before.forEachIndexed { k, dot ->
                    val next = after[k]
                    assertTrue(
                        "$state: dot $k cx jumps at wrap $loop",
                        abs(dot.cx - next.cx) < 1e-3,
                    )
                    assertTrue(
                        "$state: dot $k cy jumps at wrap $loop",
                        abs(dot.cy - next.cy) < 1e-3,
                    )
                    assertTrue(
                        "$state: dot $k rx jumps at wrap $loop",
                        abs(dot.rx - next.rx) < 1e-3,
                    )
                    assertTrue(
                        "$state: dot $k ry jumps at wrap $loop",
                        abs(dot.ry - next.ry) < 1e-3,
                    )
                }
            }
        }
    }

    @Test
    fun dotCountsPerState() {
        states.forEach { state ->
            val expected = CornerDotsModel.STATE_CONFIGS.getValue(state).dots
            listOf(0.0, 0.1, 0.25, 0.5, 0.75, 0.99, 1.0, 2.5, -0.3).forEach { u ->
                assertEquals("$state at u=$u", expected, CornerDotsModel.evaluateState(state, u).size)
            }
        }
        assertEquals(3, CornerDotsModel.evaluateState(CornerDotsState.THINK, 0.0).size)
        assertEquals(4, CornerDotsModel.evaluateState(CornerDotsState.CODE, 0.0).size)
    }

    // ------------------------------------------------------------------
    // hub 过渡边界与缓动
    // ------------------------------------------------------------------

    @Test
    fun hubTransitionBoundariesAreExact() {
        val hub = CornerDotsModel.HUB
        for (state in states) {
            val config = CornerDotsModel.STATE_CONFIGS.getValue(state)
            val hubs = List(config.dots) { hub }
            for (seam in config.seams) {
                assertEquals(
                    "$state out(0, $seam) == evaluateState(seam)",
                    CornerDotsModel.evaluateState(state, seam),
                    CornerDotsModel.evaluateHubTransition(state, CornerDotsHubDirection.OUT, 0.0, seam),
                )
                assertEquals(
                    "$state out(1, $seam) == hub",
                    hubs,
                    CornerDotsModel.evaluateHubTransition(state, CornerDotsHubDirection.OUT, 1.0, seam),
                )
            }
            assertEquals(
                "$state in(0) == hub",
                hubs,
                CornerDotsModel.evaluateHubTransition(state, CornerDotsHubDirection.IN, 0.0),
            )
            assertEquals(
                "$state in(1) == evaluateState(0)",
                CornerDotsModel.evaluateState(state, 0.0),
                CornerDotsModel.evaluateHubTransition(state, CornerDotsHubDirection.IN, 1.0),
            )
        }
    }

    @Test
    fun hubTransitionProgressIsClamped() {
        states.forEach { state ->
            val dots = CornerDotsModel.STATE_CONFIGS.getValue(state).dots
            val hubs = List(dots) { CornerDotsModel.HUB }
            assertEquals(
                hubs,
                CornerDotsModel.evaluateHubTransition(state, CornerDotsHubDirection.IN, -0.5),
            )
            assertEquals(
                CornerDotsModel.evaluateState(state, 0.0),
                CornerDotsModel.evaluateHubTransition(state, CornerDotsHubDirection.IN, 1.7),
            )
            assertEquals(
                hubs,
                CornerDotsModel.evaluateHubTransition(state, CornerDotsHubDirection.OUT, 2.0, 0.5),
            )
            assertEquals(
                CornerDotsModel.evaluateState(state, 0.5),
                CornerDotsModel.evaluateHubTransition(state, CornerDotsHubDirection.OUT, -1.0, 0.5),
            )
        }
    }

    @Test
    fun hubTransitionUsesReferenceEasing() {
        // easeInOutCubic(0.5) = 4 * 0.5^3 = 0.5；默认态 seam 0.5 处两点 (12.8, 24, r=2.85)
        // 与 HUB (24, 24, r=4.1) 的中点。
        val out = CornerDotsModel.evaluateHubTransition(CornerDotsState.DEFAULT, CornerDotsHubDirection.OUT, 0.5, 0.5)
        assertClose("out cx", 18.4, out[0].cx, 1e-12)
        assertClose("out rx", 3.475, out[0].rx, 1e-12)
        assertClose("out center rx", 4.125, out[1].rx, 1e-12)

        // easeOutCubic(0.5) = 1 - 0.5^3 = 0.875：默认态 phase 0 处 (7.8, 24, r=4.2)
        // 从 HUB 展开 87.5%。
        val inbound = CornerDotsModel.evaluateHubTransition(CornerDotsState.DEFAULT, CornerDotsHubDirection.IN, 0.5)
        assertClose("in cx", 9.825, inbound[0].cx, 1e-12)
        assertClose("in rx", 4.1875, inbound[0].rx, 1e-12)
        assertClose("in center rx", 3.00625, inbound[1].rx, 1e-12)

        // code 在 seam 0.25 处收拢到 hub 一半：4 个点都变成 (18.135/29.865, 18.05/29.95, r=4.25)。
        val codeOut = CornerDotsModel.evaluateHubTransition(CornerDotsState.CODE, CornerDotsHubDirection.OUT, 0.5, 0.25)
        assertEquals(4, codeOut.size)
        assertClose("code out rx", 4.25, codeOut[0].rx, 1e-12)
        assertClose("code out cx", 29.865, codeOut[0].cx, 1e-12)
        assertClose("code out cy", 29.95, codeOut[0].cy, 1e-12)

        // in(0.5) 对 code：HUB 与 phase 0 姿态 (12.27,12.1) 之间 0.875 处。
        val codeIn = CornerDotsModel.evaluateHubTransition(CornerDotsState.CODE, CornerDotsHubDirection.IN, 0.5)
        assertClose("code in cx", 13.73625, codeIn[0].cx, 1e-12)
        assertClose("code in cy", 13.5875, codeIn[0].cy, 1e-12)
        assertClose("code in rx", 4.3625, codeIn[0].rx, 1e-12)
    }

    // ------------------------------------------------------------------
    // 六个参数方程的数值期望（Node 24 对参考实现的输出）
    // ------------------------------------------------------------------

    @Test
    fun defaultDepthBreathMatchesReference() {
        // u = 0：w = 0，外侧两点在 ±16.2、半径 4.2，中心半径 2.85。
        assertSample(
            "default u=0",
            listOf(
                CornerDotSample(7.8, 24.0, 4.2),
                CornerDotSample(24.0, 24.0, 2.85),
                CornerDotSample(40.2, 24.0, 4.2),
            ),
            CornerDotsModel.evaluateState(CornerDotsState.DEFAULT, 0.0),
            1e-12,
        )
        // u = 0.5：w = 1，外侧两点收拢到 ±11.2、半径 2.85，中心半径 4.15。
        assertSample(
            "default u=0.5",
            listOf(
                CornerDotSample(12.8, 24.0, 2.85),
                CornerDotSample(24.0, 24.0, 4.15),
                CornerDotSample(35.2, 24.0, 2.85),
            ),
            CornerDotsModel.evaluateState(CornerDotsState.DEFAULT, 0.5),
            1e-12,
        )
        // u = 0.25：w = 0.5 * 0.5 * (3 - 1) = 0.5 后再 smoothstep：0.5 → 0.5。
        assertSample(
            "default u=0.25",
            listOf(
                CornerDotSample(10.3, 24.0, 3.525),
                CornerDotSample(24.0, 24.0, 3.5),
                CornerDotSample(37.7, 24.0, 3.525),
            ),
            CornerDotsModel.evaluateState(CornerDotsState.DEFAULT, 0.25),
            1e-12,
        )
    }

    @Test
    fun searchCarouselMatchesReference() {
        assertSample(
            "search u=0",
            listOf(
                CornerDotSample(8.2, 24.0, 3.9),
                CornerDotSample(24.0, 24.0, 2.15),
                CornerDotSample(39.8, 24.0, 3.9),
            ),
            CornerDotsModel.evaluateState(CornerDotsState.SEARCH, 0.0),
            1e-12,
        )
        assertSample(
            "search u=0.5",
            listOf(
                CornerDotSample(24.0, 24.0, 4.15),
                CornerDotSample(16.1, 24.0, 2.52560118395),
                CornerDotSample(31.9, 24.0, 2.52560118395),
            ),
            CornerDotsModel.evaluateState(CornerDotsState.SEARCH, 0.5),
            1e-9,
        )
    }

    @Test
    fun searchIdentityLoopsEveryThreeLoops() {
        // 第 2 圈整（u = 1）时点在 (39.8)，而不是回到 u = 0 的 (8.2)：点身份跨圈连续，
        // 三圈后才各自回到起始轨迹。
        val one = CornerDotsModel.evaluateState(CornerDotsState.SEARCH, 1.0)
        assertClose("search u=1 dot 0 cx", 39.8, one[0].cx, 1e-9)
        assertClose("search u=1 dot 1 cx", 8.2, one[1].cx, 1e-9)
        assertClose("search u=1 dot 2 cx", 24.0, one[2].cx, 1e-9)
        // 第 4 圈整（u = 3）回到 u = 0。
        assertSample(
            "search u=3 == u=0",
            CornerDotsModel.evaluateState(CornerDotsState.SEARCH, 0.0),
            CornerDotsModel.evaluateState(CornerDotsState.SEARCH, 3.0),
            1e-9,
        )
        // 其余状态一圈一周期。
        for (state in states.filter { it != CornerDotsState.SEARCH }) {
            assertSample(
                "$state u=1 == u=0",
                CornerDotsModel.evaluateState(state, 0.0),
                CornerDotsModel.evaluateState(state, 1.0),
                1e-9,
            )
        }
    }

    @Test
    fun writeKeycapsMatchesReference() {
        assertSample(
            "write u=0",
            listOf(
                CornerDotSample(6.95, 26.4642834180, 4.34, 4.64257210636),
                CornerDotSample(24.0, 28.65, 4.34, 4.34),
                CornerDotSample(41.05, 28.65, 4.34, 4.34),
            ),
            CornerDotsModel.evaluateState(CornerDotsState.WRITE, 0.0),
            1e-9,
        )
        assertSample(
            "write u=0.25",
            listOf(
                CornerDotSample(6.95, 21.0953181176, 4.34, 5.00926338362),
                CornerDotSample(24.0, 13.5203476397, 4.34, 5.60830954410),
                CornerDotSample(41.05, 16.4345903901, 4.34, 5.42241786938),
            ),
            CornerDotsModel.evaluateState(CornerDotsState.WRITE, 0.25),
            1e-9,
        )
        // rx 恒定，只有 ry 随空中拉伸 / 落地压扁变化（第一段末与第二段初的 sq 会把 ry 压到
        // 略小于 r0；sin(pi*q) >= 0 保证拉伸项非负）。
        for (i in 0..200) {
            CornerDotsModel.evaluateState(CornerDotsState.WRITE, i / 200.0).forEach { dot ->
                assertEquals("write rx is constant", 4.34, dot.rx, 0.0)
            }
        }
    }

    @Test
    fun readStarMatchesReference() {
        assertSample(
            "read u=0",
            listOf(
                CornerDotSample(12.4343053805, 17.3225430981, 4.59915808138),
                CornerDotSample(24.0, 23.6808375210, 1.34507733802),
                CornerDotSample(35.2892918047, 17.4821243376, 3.95408074337),
            ),
            CornerDotsModel.evaluateState(CornerDotsState.READ, 0.0),
            1e-9,
        )
        assertSample(
            "read u=0.25",
            listOf(
                CornerDotSample(17.6417055771, 20.3290370033, 2.20630881839),
                CornerDotSample(24.0, 8.76334238384, 4.82992436105),
                CornerDotSample(17.1629618586, 27.9473658114, 3.32361554265),
            ),
            CornerDotsModel.evaluateState(CornerDotsState.READ, 0.25),
            1e-9,
        )
    }

    @Test
    fun codeSquareMatchesReference() {
        // beat 0 start：四个角点。
        assertSample(
            "code u=0",
            listOf(
                CornerDotSample(12.27, 12.1, 4.4),
                CornerDotSample(35.73, 12.1, 4.4),
                CornerDotSample(35.73, 35.9, 4.4),
                CornerDotSample(12.27, 35.9, 4.4),
            ),
            CornerDotsModel.evaluateState(CornerDotsState.CODE, 0.0),
            1e-9,
        )
        // beat 0 中途：pair 0（k=0,2）已旋转 90° 到对角，pair 1 静止。
        assertSample(
            "code u=0.125",
            listOf(
                CornerDotSample(22.81, 33.5013, 4.74),
                CornerDotSample(35.73, 12.1, 4.4),
                CornerDotSample(25.19, 14.4987, 4.74),
                CornerDotSample(12.27, 35.9, 4.4),
            ),
            CornerDotsModel.evaluateState(CornerDotsState.CODE, 0.125),
            1e-9,
        )
        // beat 0 结束：pair 0 互换到对角，pair 1 原地不动。
        assertSample(
            "code u=0.25",
            listOf(
                CornerDotSample(35.73, 35.9, 4.4),
                CornerDotSample(35.73, 12.1, 4.4),
                CornerDotSample(12.27, 12.1, 4.4),
                CornerDotSample(12.27, 35.9, 4.4),
            ),
            CornerDotsModel.evaluateState(CornerDotsState.CODE, 0.25),
            1e-9,
        )
    }

    @Test
    fun codeKeepsRestingPairStillAndSwapsOneDiagonalPairPerBeat() {
        for (beat in 0 until 4) {
            val start = CornerDotsModel.evaluateState(CornerDotsState.CODE, beat / 4.0)
            val end = CornerDotsModel.evaluateState(CornerDotsState.CODE, (beat + 1) / 4.0)
            for (i in 0..50) {
                val pose = CornerDotsModel.evaluateState(CornerDotsState.CODE, (beat + i / 50.0) / 4.0)
                pose.forEachIndexed { k, dot ->
                    if (k % 2 == beat % 2) return@forEachIndexed
                    assertTrue(
                        "beat $beat dot $k must rest on its start position",
                        hypot(dot.cx - start[k].cx, dot.cy - start[k].cy) < 1e-9,
                    )
                    assertTrue("beat $beat dot $k resting rx", abs(dot.rx - 4.4) < 1e-9)
                }
            }
            // 每次只有一对（2 个点）沿对角线互换。
            for (k in listOf(beat % 2, (beat % 2) + 2)) {
                val other = start[(k + 2) % 4]
                assertTrue(
                    "beat $beat dot $k ends on its diagonal partner's start",
                    hypot(end[k].cx - other.cx, end[k].cy - other.cy) < 1e-9,
                )
            }
            // 对角点始终关于中心对称。
            assertTrue(
                "beat $beat dot 0 and dot 2 stay symmetric",
                abs((end[0].cx + end[2].cx) - 48.0) < 1e-9 && abs((end[0].cy + end[2].cy) - 48.0) < 1e-9,
            )
        }
    }

    @Test
    fun thinkGyroscopeMatchesReference() {
        assertSample(
            "think u=0",
            listOf(
                CornerDotSample(8.85096802356, 24.0, 4.29128513963),
                CornerDotSample(22.1468803738, 24.0, 2.89504335452),
                CornerDotSample(40.6624237394, 24.0, 3.99551086373),
            ),
            CornerDotsModel.evaluateState(CornerDotsState.THINK, 0.0),
            1e-9,
        )
        assertSample(
            "think u=0.25",
            listOf(
                CornerDotSample(35.2332768301, 19.7990837168, 3.18206430650),
                CornerDotSample(26.9719141318, 33.8120612606, 4.64288442882),
                CornerDotSample(10.0564963996, 21.3480113648, 3.34353638973),
            ),
            CornerDotsModel.evaluateState(CornerDotsState.THINK, 0.25),
            1e-9,
        )
        assertSample(
            "think u=0.75",
            listOf(
                CornerDotSample(35.1851255219, 27.6270084742, 3.16842442551),
                CornerDotSample(27.0021003465, 15.4055252227, 4.69004296038),
                CornerDotSample(10.0942873758, 26.2933119722, 3.33447442742),
            ),
            CornerDotsModel.evaluateState(CornerDotsState.THINK, 0.75),
            1e-9,
        )
    }

    @Test
    fun thinkRingStaysCenteredAndAlwaysHasThreeDots() {
        // 3D 圆环带透视：点的 rx 不等，但每个点都是圆（rx == ry），且始终 3 个。
        for (i in 0..100) {
            val pose = CornerDotsModel.evaluateState(CornerDotsState.THINK, i / 100.0)
            assertEquals(3, pose.size)
            pose.forEach { assertTrue("think ry == rx", abs(it.ry - it.rx) < 1e-12) }
        }
        // 透视缩放大于 1（Z 在 (-d, d) 内），半径都为正。
        CornerDotsModel.evaluateState(CornerDotsState.THINK, 0.45).forEach { assertTrue(it.rx > 0.0) }
    }

    // ------------------------------------------------------------------
    // 轨迹采样
    // ------------------------------------------------------------------

    @Test
    fun sampleOrbitsReturnsClosedLoopsPerDot() {
        val samples = 240
        states.forEach { state ->
            val orbits = CornerDotsModel.sampleOrbits(state, samples)
            val dots = CornerDotsModel.STATE_CONFIGS.getValue(state).dots
            assertEquals("$state orbit count", dots, orbits.size)
            orbits.forEachIndexed { k, orbit ->
                assertEquals("$state orbit $k length", samples + 1, orbit.size)
                val first = orbit.first()
                val last = orbit.last()
                assertTrue(
                    "$state orbit $k is closed (start ${first} vs end $last)",
                    hypot(first.first - last.first, first.second - last.second) < 1e-6,
                )
            }
        }
    }

    @Test
    fun sampleOrbitsUsesIdentityLoops() {
        // 600 个采样点覆盖 3 圈（搜索的身份周期），所以 search 的每个点都沿整个轨道走一圈，
        // 起止点闭合；若只走 1 圈，点会被换成另一个点的位置。
        val orbits = CornerDotsModel.sampleOrbits(CornerDotsState.SEARCH, 600)
        assertEquals(3, orbits.size)
        assertEquals(601, orbits[0].size)
        assertTrue(hypot(orbits[0].first().first - orbits[0].last().first, orbits[0].first().second - orbits[0].last().second) < 1e-9)
        // 默认采样数 240 也可以：search 仍然闭合。
        val defaults = CornerDotsModel.sampleOrbits(CornerDotsState.SEARCH)
        defaults.forEach { orbit ->
            assertEquals(241, orbit.size)
            assertTrue(hypot(orbit.first().first - orbit.last().first, orbit.first().second - orbit.last().second) < 1e-6)
        }
    }

    // 帮助函数：所有字段有限且为正半径。
    private fun CornerDotSample.isFinite(): Boolean =
        cx.isFinite() && cy.isFinite() && rx.isFinite() && ry.isFinite() && opacity.isFinite()

    @Test
    fun evaluateStateIsPeriodicWithFloatNoiseOnly() {
        // evaluateState(u + 1) 与 evaluateState(u) 一致（除 search 的三圈身份周期外）。
        for (state in states.filter { it != CornerDotsState.SEARCH }) {
            val a = CornerDotsModel.evaluateState(state, 0.37)
            val b = CornerDotsModel.evaluateState(state, 1.37)
            assertSample("$state shifted by one loop", a, b, 1e-9)
            val c = CornerDotsModel.evaluateState(state, -0.63)
            assertSample("$state negative u", a, c, 1e-9)
        }
        // search 的三圈身份周期：u + 3 才回到同一姿态。
        assertSample(
            "search shifted by three loops",
            CornerDotsModel.evaluateState(CornerDotsState.SEARCH, 0.3),
            CornerDotsModel.evaluateState(CornerDotsState.SEARCH, 3.3),
            1e-9,
        )
        // default 的 w = smoothstep(0.5 - 0.5*cos(TAU*u)) 关于 u = 0.5 对称，所以 0.25 与 0.75 相同。
        assertSample(
            "default symmetric at 0.25 / 0.75",
            CornerDotsModel.evaluateState(CornerDotsState.DEFAULT, 0.25),
            CornerDotsModel.evaluateState(CornerDotsState.DEFAULT, 0.75),
            1e-12,
        )
        // u = 0.25：w0 = 0.5 - 0.5*cos(pi/2) = 0.5；smoothstep(0.5) = 0.5；
        // spread = lerp(16.2, 11.2, 0.5) = 13.7 → 外侧点 cx = 24 - 13.7 = 10.3。
        val quarter = CornerDotsModel.evaluateState(CornerDotsState.DEFAULT, 0.25)
        assertClose("cos(pi/2)", 0.0, cos(PI / 2.0), 1e-15)
        assertClose("default spread at u=0.25", 13.7, abs(quarter[0].cx - 24.0), 1e-12)
        assertClose("default outer radius at u=0.25", 3.525, quarter[0].rx, 1e-12)
        assertClose("default center radius at u=0.25", 3.5, quarter[1].rx, 1e-12)
        assertClose("sin sanity", 1.0, sin(PI / 2.0), 1e-15)
    }
}
