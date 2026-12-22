package com.coda.mobileui.ui

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.hypot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 状态机测试（对应 corner-dots 参考实现的 `CornerDots` 类测试，#1137）。
 *
 * 纯 JVM 测试，不依赖 Android/Robolectric：直接调用 [CornerDotsMachine.step] 驱动时间，
 * 不涉及 DOM / 帧调度。
 */
class CornerDotsMachineTest {
    private val frame = 1.0 / 120.0

    private class Log {
        val states = mutableListOf<CornerDotsState>()
        val phases = mutableListOf<CornerDotsTransitionPhase>()
    }

    private fun machine(
        initial: CornerDotsState = CornerDotsState.DEFAULT,
        speed: Double = 1.0,
        transitionMode: CornerDotsTransitionMode = CornerDotsTransitionMode.HUB,
        outDuration: Double = 0.18,
        inDuration: Double = 0.22,
        reducedMotion: Boolean = false,
        log: Log = Log(),
    ): CornerDotsMachine =
        CornerDotsMachine(
            initial = initial,
            speed = speed,
            transitionMode = transitionMode,
            outDuration = outDuration,
            inDuration = inDuration,
            reducedMotion = reducedMotion,
            onStateChange = { log.states.add(it) },
            onPhaseChange = { log.phases.add(it) },
        )

    private fun stepUntil(
        dots: CornerDotsMachine,
        limit: Int = 2000,
        predicate: () -> Boolean,
    ) {
        for (i in 0 until limit) {
            if (predicate()) return
            dots.step(frame)
        }
        throw AssertionError("condition was not reached")
    }

    // 当前渲染出来的点：opacity > 0 的样本（对应参考测试里可见的 SVG ellipse）。
    private fun visible(dots: CornerDotsMachine): List<CornerDotSample> =
        dots.currentPose().filter { it.opacity > 0.0 }

    private fun normalizedPhase(dots: CornerDotsMachine): Double =
        dots.phase - floor(dots.phase)

    // ------------------------------------------------------------------
    // 构造与参数校验
    // ------------------------------------------------------------------

    @Test
    fun constructorClampsSpeedAndDurations() {
        assertEquals(1.0, machine().speed, 0.0)
        assertEquals(0.05, machine(speed = 0.01).speed, 0.0)
        assertEquals(0.05, machine(speed = -3.0).speed, 0.0)
        assertEquals(0.2, machine(speed = 0.2).speed, 0.0)
        // 非有限 speed 被忽略，保留默认 1.0。
        assertEquals(1.0, machine(speed = Double.NaN).speed, 0.0)
        assertEquals(1.0, machine(speed = Double.POSITIVE_INFINITY).speed, 0.0)
        assertEquals(1.0, machine(speed = Double.NEGATIVE_INFINITY).speed, 0.0)

        // 过渡时长取 max(0, duration)：负值等同 0，step 时立即越过该阶段。
        val negative = machine(outDuration = -1.0, inDuration = -2.0)
        negative.setState(CornerDotsState.READ, immediate = true)
        assertEquals(CornerDotsTransitionPhase.OUT, negative.transitionPhase)
        negative.step(0.0)
        assertEquals(CornerDotsTransitionPhase.LOOP, negative.transitionPhase)
        assertEquals(CornerDotsState.READ, negative.state)
        negative.step(0.5 * CornerDotsModel.STATE_CONFIGS.getValue(CornerDotsState.READ).period)
        assertEquals(0.5, normalizedPhase(negative), 1e-12)
    }

    // ------------------------------------------------------------------
    // 参考实现的状态机测试
    // ------------------------------------------------------------------

    @Test
    fun queuedChangeWaitsForSeamThenRunsOutInLoop() {
        val log = Log()
        val dots = machine(initial = CornerDotsState.CODE, log = log)
        val codePeriod = CornerDotsModel.STATE_CONFIGS.getValue(CornerDotsState.CODE).period
        dots.step(0.1 * codePeriod)
        dots.setState(CornerDotsState.THINK)

        // 仍在 0.25 seam 之前
        dots.step(0.13 * codePeriod)
        assertEquals(CornerDotsTransitionPhase.LOOP, dots.transitionPhase)
        assertEquals(CornerDotsState.THINK, dots.queuedState)

        stepUntil(dots) { dots.transitionPhase == CornerDotsTransitionPhase.OUT }
        assertEquals(CornerDotsState.CODE, dots.state)
        assertTrue(
            "phase is frozen on the seam: ${dots.phase}",
            abs(normalizedPhase(dots) - 0.25) < 1e-9,
        )
        assertTrue("no state announced yet: ${log.states}", log.states.isEmpty())

        stepUntil(dots) { dots.transitionPhase == CornerDotsTransitionPhase.IN }
        assertEquals(CornerDotsState.THINK, dots.state)
        assertNull(dots.queuedState)
        assertEquals(listOf(CornerDotsState.THINK), log.states)
        for (dot in visible(dots)) {
            assertTrue(
                "dots are near the hub: $dot",
                hypot(dot.cx - CornerDotsModel.HUB.cx, dot.cy - CornerDotsModel.HUB.cy) < 3.0,
            )
        }

        stepUntil(dots) { dots.transitionPhase == CornerDotsTransitionPhase.LOOP }
        assertTrue("the new loop starts at phase 0: ${normalizedPhase(dots)}", normalizedPhase(dots) < frame)
        assertEquals(
            listOf(
                CornerDotsTransitionPhase.OUT,
                CornerDotsTransitionPhase.IN,
                CornerDotsTransitionPhase.LOOP,
            ),
            log.phases,
        )
    }

    @Test
    fun changesRequestedMidTransitionQueueWithoutInterruptingIt() {
        val log = Log()
        val dots = machine(log = log)
        dots.setState(CornerDotsState.READ, immediate = true)
        assertEquals(CornerDotsTransitionPhase.OUT, dots.transitionPhase)

        dots.setState(CornerDotsState.WRITE)
        assertEquals(CornerDotsTransitionPhase.OUT, dots.transitionPhase)
        stepUntil(dots) { dots.transitionPhase == CornerDotsTransitionPhase.IN }
        assertEquals(CornerDotsState.WRITE, dots.state)

        dots.setState(CornerDotsState.SEARCH)
        assertEquals(CornerDotsState.WRITE, dots.state)
        assertEquals(CornerDotsState.SEARCH, dots.queuedState)
        stepUntil(dots) { dots.transitionPhase == CornerDotsTransitionPhase.LOOP }

        // 新循环先播到自己下一个 seam，而不是在 phase 0 就离开
        dots.step(frame)
        assertEquals(CornerDotsTransitionPhase.LOOP, dots.transitionPhase)
        stepUntil(dots) { dots.state == CornerDotsState.SEARCH }
        stepUntil(dots) { dots.transitionPhase == CornerDotsTransitionPhase.LOOP }
        assertEquals(listOf(CornerDotsState.WRITE, CornerDotsState.SEARCH), log.states)
    }

    @Test
    fun reselectingCurrentStateDuringOutBloomsBackIntoIt() {
        val log = Log()
        val dots = machine(log = log)
        dots.setState(CornerDotsState.READ, immediate = true)
        dots.setState(CornerDotsState.DEFAULT)
        stepUntil(dots) { dots.transitionPhase == CornerDotsTransitionPhase.LOOP }
        assertEquals(CornerDotsState.DEFAULT, dots.state)
        assertTrue("no state change announced: ${log.states}", log.states.isEmpty())
        assertEquals(
            listOf(
                CornerDotsTransitionPhase.OUT,
                CornerDotsTransitionPhase.IN,
                CornerDotsTransitionPhase.LOOP,
            ),
            log.phases,
        )
    }

    @Test
    fun cutModeSwitchesWithoutOutOrInPhases() {
        val log = Log()
        val dots = machine(transitionMode = CornerDotsTransitionMode.CUT, log = log)
        dots.step(0.2)
        dots.setState(CornerDotsState.CODE, immediate = true)
        assertEquals(CornerDotsState.CODE, dots.state)
        assertEquals(0.0, normalizedPhase(dots), 0.0)
        assertEquals(CornerDotsTransitionPhase.LOOP, dots.transitionPhase)

        dots.setState(CornerDotsState.THINK)
        stepUntil(dots) { dots.state == CornerDotsState.THINK }
        assertEquals(0.0, normalizedPhase(dots), 0.0)
        assertEquals(CornerDotsTransitionPhase.LOOP, dots.transitionPhase)
        assertEquals(listOf(CornerDotsState.CODE, CornerDotsState.THINK), log.states)
        assertTrue("cut mode never emits phase callbacks: ${log.phases}", log.phases.isEmpty())

        // cut 模式在 seam 停下的那一步丢弃剩余 dt：换状态后仍需等到下一个 seam 才再次切换。
        dots.setState(CornerDotsState.WRITE)
        dots.step(frame)
        assertEquals(CornerDotsTransitionPhase.LOOP, dots.transitionPhase)
        assertEquals(CornerDotsState.THINK, dots.state)
    }

    @Test
    fun cutModeImmediateSwitchResetsPhase() {
        val log = Log()
        val dots = machine(transitionMode = CornerDotsTransitionMode.CUT, log = log)
        dots.step(0.3)
        val before = dots.phase
        assertTrue("setup advanced the loop", before > 0.0)
        dots.setState(CornerDotsState.CODE, immediate = true)
        assertEquals(CornerDotsState.CODE, dots.state)
        assertEquals(0.0, dots.phase, 0.0)
        assertEquals(CornerDotsTransitionPhase.LOOP, dots.transitionPhase)
        assertEquals(listOf(CornerDotsState.CODE), log.states)
        assertTrue("cut mode never emits phase callbacks: ${log.phases}", log.phases.isEmpty())
        // 切换发生的那一刻不会自动推进新状态的相位。
        dots.step(0.0)
        assertEquals(0.0, normalizedPhase(dots), 0.0)
    }

    @Test
    fun cutModeDiscardsTheRemainderOfTheStepAtTheSeam() {
        val log = Log()
        val dots = machine(transitionMode = CornerDotsTransitionMode.CUT, log = log)
        val period = CornerDotsModel.STATE_CONFIGS.getValue(CornerDotsState.DEFAULT).period
        dots.step(0.99 * period)
        dots.setState(CornerDotsState.SEARCH)
        assertEquals(CornerDotsTransitionPhase.LOOP, dots.transitionPhase)
        // 步进越过回绕 seam 的同一帧里就切换状态；在 hub 模式下剩余时间会推进新循环的相位，
        // cut 模式则在切换后直接结束这一步。
        dots.step(0.02 * period)
        assertEquals(CornerDotsState.SEARCH, dots.state)
        assertEquals(CornerDotsTransitionPhase.LOOP, dots.transitionPhase)
        assertEquals(0.0, dots.phase, 0.0)
        assertNull(dots.queuedState)
        assertEquals(listOf(CornerDotsState.SEARCH), log.states)
        assertTrue(log.phases.isEmpty())
        // 下一步才从 0 开始推进新循环。
        dots.step(0.01 * period)
        val searchPeriod = CornerDotsModel.STATE_CONFIGS.getValue(CornerDotsState.SEARCH).period
        assertEquals(0.01 * period / searchPeriod, dots.phase, 1e-12)
    }

    @Test
    fun idleIsAnAliasForDefault() {
        assertEquals(CornerDotsState.DEFAULT, CornerDotsModel.normalize("idle"))
        assertEquals(
            CornerDotsModel.evaluateState(CornerDotsState.DEFAULT, 0.3),
            CornerDotsModel.evaluateState(CornerDotsModel.normalize("idle"), 0.3),
        )
        val dots = machine(initial = CornerDotsModel.normalize("idle"))
        assertEquals(CornerDotsState.DEFAULT, dots.state)
        dots.setState(CornerDotsState.SEARCH, immediate = true)
        dots.setState(CornerDotsModel.normalize("idle"))
        stepUntil(dots) { dots.transitionPhase == CornerDotsTransitionPhase.LOOP }
        assertEquals(CornerDotsState.DEFAULT, dots.state)
    }

    @Test
    fun currentPoseIsPaintedInAscendingSize() {
        for (state in listOf(CornerDotsState.READ, CornerDotsState.THINK)) {
            val dots = machine(initial = state)
            repeat(400) {
                dots.step(frame)
                val radii = visible(dots).map { it.rx }
                assertEquals(3, radii.size)
                assertEquals("$state radii must be ascending: $radii", radii.sorted(), radii)
            }
        }
    }

    @Test
    fun currentPoseIsSortedAscendingDuringTransitionsToo() {
        val dots = machine(initial = CornerDotsState.CODE)
        val seen = mutableSetOf<CornerDotsTransitionPhase>()
        repeat(600) { i ->
            if (i == 100) dots.setState(CornerDotsState.THINK, immediate = true)
            dots.step(frame)
            val radii = dots.currentPose().map { it.rx }
            assertEquals("radii must be ascending: $radii", radii.sorted(), radii)
            seen.add(dots.transitionPhase)
        }
        assertEquals(
            setOf(
                CornerDotsTransitionPhase.LOOP,
                CornerDotsTransitionPhase.OUT,
                CornerDotsTransitionPhase.IN,
            ),
            seen,
        )
    }

    @Test
    fun reducedMotionAppliesStateChangesToStaticPose() {
        val log = Log()
        val dots = machine(reducedMotion = true, log = log)
        dots.setState(CornerDotsState.CODE)
        assertEquals(CornerDotsState.CODE, dots.state)
        assertEquals(4, visible(dots).size)
        assertEquals(CornerDotsTransitionPhase.LOOP, dots.transitionPhase)
        assertEquals(0.0, normalizedPhase(dots), 0.0)
        assertNull(dots.queuedState)
        assertEquals(listOf(CornerDotsState.CODE), log.states)
        assertTrue("no transition phases in reduced motion: ${log.phases}", log.phases.isEmpty())

        dots.setState(CornerDotsState.THINK)
        assertEquals(CornerDotsState.THINK, dots.state)
        assertEquals(3, visible(dots).size)
        assertEquals(0.0, normalizedPhase(dots), 0.0)
        assertEquals(listOf(CornerDotsState.CODE, CornerDotsState.THINK), log.states)

        // 重复选择当前状态：状态不变、不重复回调。
        dots.setState(CornerDotsState.THINK)
        assertEquals(CornerDotsState.THINK, dots.state)
        assertEquals(listOf(CornerDotsState.CODE, CornerDotsState.THINK), log.states)
    }

    @Test
    fun invalidStateThrowsWithoutChangingTheMachine() {
        val dots = machine()
        listOf("nope", "toString", "").forEach { bad ->
            var threw = false
            try {
                dots.setState(CornerDotsModel.normalize(bad), immediate = true)
            } catch (e: IllegalArgumentException) {
                threw = true
            }
            assertTrue("normalize($bad) should throw", threw)
        }
        assertEquals(CornerDotsState.DEFAULT, dots.state)
        assertNull(dots.queuedState)
        assertEquals(CornerDotsTransitionPhase.LOOP, dots.transitionPhase)
    }

    @Test
    fun nonFiniteSpeedAndDtAreIgnored() {
        val dots = machine(speed = 2.0)
        val period = CornerDotsModel.STATE_CONFIGS.getValue(CornerDotsState.DEFAULT).period
        for (bad in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
            dots.setSpeed(bad)
            dots.step(bad)
        }
        assertEquals(2.0, dots.speed, 0.0)
        assertEquals(0.0, dots.phase, 0.0)
        dots.step(0.1)
        assertTrue(
            "speed 2 is still in effect: ${dots.phase}",
            abs(normalizedPhase(dots) - 0.2 / period) < 1e-9,
        )

        // 负 dt 视为 0；0.05 下限生效；setSpeed 接受大于 0.05 的任意值。
        dots.setSpeed(0.01)
        assertEquals(0.05, dots.speed, 0.0)
        val before = dots.phase
        dots.step(-1.0)
        dots.step(-0.0001)
        assertEquals(before, dots.phase, 0.0)
        dots.setSpeed(0.05)
        dots.step(0.1)
        assertTrue(abs(dots.phase - (before + 0.1 * 0.05 / period)) < 1e-12)
    }

    @Test
    fun oneLargeStepRunsThroughEveryTransitionPhase() {
        val log = Log()
        val dots = machine(log = log)
        dots.step(0.1)
        dots.setState(CornerDotsState.READ)
        dots.step(10.0)
        assertEquals(CornerDotsState.READ, dots.state)
        assertEquals(CornerDotsTransitionPhase.LOOP, dots.transitionPhase)
        assertEquals(
            listOf(
                CornerDotsTransitionPhase.OUT,
                CornerDotsTransitionPhase.IN,
                CornerDotsTransitionPhase.LOOP,
            ),
            log.phases,
        )
        assertEquals(listOf(CornerDotsState.READ), log.states)

        // 0.5 seam 之后、out 与 in 之后的剩余时间延续到新循环
        val defaultPeriod = CornerDotsModel.STATE_CONFIGS.getValue(CornerDotsState.DEFAULT).period
        val readPeriod = CornerDotsModel.STATE_CONFIGS.getValue(CornerDotsState.READ).period
        val toSeam = 0.5 * defaultPeriod - 0.1
        val expected = ((10.0 - toSeam - 0.18 - 0.22) / readPeriod) % 1.0
        assertTrue(
            "leftover carries into the new loop: expected $expected but was ${normalizedPhase(dots)}",
            abs(normalizedPhase(dots) - expected) < 1e-9,
        )
    }

    @Test
    fun changeQueuedNearLoopEndLeavesAtWrappedSeam() {
        val dots = machine()
        val period = CornerDotsModel.STATE_CONFIGS.getValue(CornerDotsState.DEFAULT).period
        dots.step(0.99 * period)
        dots.setState(CornerDotsState.SEARCH)
        assertEquals(CornerDotsTransitionPhase.LOOP, dots.transitionPhase)
        dots.step(0.02 * period)
        assertEquals(CornerDotsTransitionPhase.OUT, dots.transitionPhase)
        assertEquals(0.0, normalizedPhase(dots), 0.0)
        // OUT 期间冻结在（展开后的）seam 上。
        assertEquals(1.0, dots.phase, 1e-12)
        assertEquals(CornerDotsState.DEFAULT, dots.state)
    }

    @Test
    fun codeCollapsesFourDotsIntoHubAndBloomsIntoThreeAndBack() {
        val dots = machine(initial = CornerDotsState.CODE)
        val atHub: (CornerDotSample) -> Boolean = { dot ->
            hypot(dot.cx - CornerDotsModel.HUB.cx, dot.cy - CornerDotsModel.HUB.cy) < 0.1
        }
        for ((next, before, after) in listOf(
            Triple(CornerDotsState.THINK, 4, 3),
            Triple(CornerDotsState.CODE, 3, 4),
        )) {
            dots.setState(next, immediate = true)
            assertEquals("$next: pose before collapse", before, visible(dots).size)
            dots.step(0.179)
            assertEquals("$next: still at previous dot count during out", before, visible(dots).size)
            assertTrue("$next: dots have collapsed: ${visible(dots)}", visible(dots).all(atHub))
            dots.step(0.001001)
            assertEquals(CornerDotsTransitionPhase.IN, dots.transitionPhase)
            assertEquals("$next: new dot count during in", after, visible(dots).size)
            assertTrue("$next: dots start at the hub: ${visible(dots)}", visible(dots).all(atHub))
            dots.step(0.22)
            assertEquals(CornerDotsTransitionPhase.LOOP, dots.transitionPhase)
            assertEquals("$next: new dot count in loop", after, visible(dots).size)
        }
    }

    @Test
    fun currentPoseReportsTheTransitionPoseWhileOutAndIn() {
        val dots = machine(initial = CornerDotsState.CODE)
        dots.setState(CornerDotsState.THINK, immediate = true)
        dots.step(0.09)
        assertEquals(CornerDotsTransitionPhase.OUT, dots.transitionPhase)
        val halfOut = dots.currentPose()
        assertEquals(4, halfOut.size)
        // OUT 一半（easeInOutCubic(0.5) = 0.5）：code 角点 (12.27, 12.1) 与 HUB 的中点。
        assertTrue(abs(halfOut[0].cx - 18.135) < 1e-6)
        assertTrue(abs(halfOut[0].cy - 18.05) < 1e-6)
        assertTrue(abs(halfOut[0].rx - 4.25) < 1e-6)
        // OUT 期间显示的仍是旧状态。
        assertEquals(CornerDotsState.CODE, dots.state)

        // 越过 out 进入 in：状态已切到新状态，姿态仍从 HUB 开始展开。
        dots.step(0.1)
        assertEquals(CornerDotsTransitionPhase.IN, dots.transitionPhase)
        assertEquals(CornerDotsState.THINK, dots.state)
        assertEquals(3, dots.currentPose().size)
    }

    // ------------------------------------------------------------------
    // reduced motion 开关
    // ------------------------------------------------------------------

    @Test
    fun reducedMotionTogglingFollowsReference() {
        val log = Log()
        val dots = machine(log = log)
        dots.step(0.3)
        dots.setState(CornerDotsState.CODE)
        // 还在等 seam；此时开启减少动画 → 把排队中的状态直接显示为静态帧。
        assertEquals(CornerDotsTransitionPhase.LOOP, dots.transitionPhase)
        assertEquals(CornerDotsState.CODE, dots.queuedState)
        dots.setReducedMotion(true)
        assertTrue(dots.reducedMotion)
        assertEquals(CornerDotsState.CODE, dots.state)
        assertEquals(0.0, normalizedPhase(dots), 0.0)
        assertNull(dots.queuedState)
        assertEquals(CornerDotsTransitionPhase.LOOP, dots.transitionPhase)
        assertEquals(listOf(CornerDotsState.CODE), log.states)

        dots.setState(CornerDotsState.WRITE)
        assertEquals(CornerDotsState.WRITE, dots.state)
        assertEquals(0.0, normalizedPhase(dots), 0.0)
        assertEquals(listOf(CornerDotsState.CODE, CornerDotsState.WRITE), log.states)

        // 关闭减少动画：恢复动画语义，新请求重新等待 seam。
        dots.setReducedMotion(false)
        assertEquals(CornerDotsState.WRITE, dots.state)
        dots.setState(CornerDotsState.READ)
        assertEquals(CornerDotsState.WRITE, dots.state)
        assertEquals(CornerDotsState.READ, dots.queuedState)
        assertEquals(CornerDotsTransitionPhase.LOOP, dots.transitionPhase)
        stepUntil(dots) { dots.state == CornerDotsState.READ }
        assertEquals(CornerDotsState.READ, dots.state)
    }

    @Test
    fun enablingReducedMotionDuringTransitionShowsQueuedOrCurrentAsStatic() {
        // 过渡中已有排队状态：显示排队状态。
        val log = Log()
        val dots = machine(log = log)
        dots.setState(CornerDotsState.READ, immediate = true)
        assertEquals(CornerDotsTransitionPhase.OUT, dots.transitionPhase)
        dots.step(0.05)
        dots.setState(CornerDotsState.WRITE)
        assertEquals(CornerDotsState.WRITE, dots.queuedState)
        dots.setReducedMotion(true)
        assertEquals(CornerDotsState.WRITE, dots.state)
        assertNull(dots.queuedState)
        assertEquals(0.0, normalizedPhase(dots), 0.0)
        assertEquals(CornerDotsTransitionPhase.LOOP, dots.transitionPhase)
        assertEquals(listOf(CornerDotsState.WRITE), log.states)
        assertEquals(
            listOf(CornerDotsTransitionPhase.OUT, CornerDotsTransitionPhase.LOOP),
            log.phases,
        )

        // 过渡中没有排队状态：显示当前状态（若 IN 已切状态则显示新状态），不重复回调状态。
        val log2 = Log()
        val other = machine(log = log2)
        other.setState(CornerDotsState.READ, immediate = true)
        stepUntil(other) { other.transitionPhase == CornerDotsTransitionPhase.IN }
        assertEquals(CornerDotsState.READ, other.state)
        assertEquals(listOf(CornerDotsState.READ), log2.states)
        other.setReducedMotion(true)
        assertEquals(CornerDotsState.READ, other.state)
        assertEquals(listOf(CornerDotsState.READ), log2.states)
        assertEquals(
            listOf(
                CornerDotsTransitionPhase.OUT,
                CornerDotsTransitionPhase.IN,
                CornerDotsTransitionPhase.LOOP,
            ),
            log2.phases,
        )
        assertEquals(0.0, normalizedPhase(other), 0.0)
    }

    @Test
    fun enablingReducedMotionDuringLoopDoesNotAnnouncePhases() {
        val log = Log()
        val dots = machine(log = log)
        dots.step(0.4)
        dots.setReducedMotion(true)
        assertEquals(CornerDotsState.DEFAULT, dots.state)
        assertEquals(0.0, normalizedPhase(dots), 0.0)
        assertTrue(log.states.isEmpty())
        assertTrue("was already in loop, no phase callback: ${log.phases}", log.phases.isEmpty())
        // 关闭后恢复：调用方继续 step 会推进相位。
        dots.setReducedMotion(false)
        dots.step(frame)
        assertTrue(normalizedPhase(dots) > 0.0)
    }

    @Test
    fun repeatedReducedMotionEnableIsIdempotent() {
        val log = Log()
        val dots = machine(log = log)
        dots.setReducedMotion(true)
        dots.setReducedMotion(true)
        assertEquals(CornerDotsState.DEFAULT, dots.state)
        assertTrue(log.states.isEmpty())
        assertTrue(log.phases.isEmpty())
        // 重复开启期间的新状态请求仍然直接静态切换。
        dots.setState(CornerDotsState.CODE)
        assertEquals(CornerDotsState.CODE, dots.state)
        assertEquals(0.0, normalizedPhase(dots), 0.0)
        assertEquals(listOf(CornerDotsState.CODE), log.states)
    }

    @Test
    fun stepItselfIsNotGatedByReducedMotion() {
        // 与参考实现的 CornerDots.step 一致：reduced motion 的停帧由调用方（Canvas 帧循环）
        // 负责，机器本身在收到 step 时仍照常推进 loop；静态显示只在 showStatic 那一刻成立。
        val dots = machine(reducedMotion = true)
        val period = CornerDotsModel.STATE_CONFIGS.getValue(CornerDotsState.DEFAULT).period
        dots.step(0.1)
        assertEquals(0.1 / period, normalizedPhase(dots), 1e-12)
        assertEquals(CornerDotsTransitionPhase.LOOP, dots.transitionPhase)
    }

    // ------------------------------------------------------------------
    // 过渡方式
    // ------------------------------------------------------------------

    @Test
    fun transitionModeAppliesToNextTransitionOnly() {
        val log = Log()
        val dots = machine(log = log)
        dots.setState(CornerDotsState.READ, immediate = true)
        dots.setTransitionMode(CornerDotsTransitionMode.CUT)
        assertEquals(CornerDotsTransitionMode.CUT, dots.transitionMode)
        // 进行中的过渡仍按 hub 方式跑完。
        stepUntil(dots) { dots.state == CornerDotsState.READ }
        assertEquals(CornerDotsTransitionPhase.IN, dots.transitionPhase)
        assertEquals(CornerDotsState.READ, dots.state)
        stepUntil(dots) { dots.transitionPhase == CornerDotsTransitionPhase.LOOP }
        assertEquals(
            listOf(
                CornerDotsTransitionPhase.OUT,
                CornerDotsTransitionPhase.IN,
                CornerDotsTransitionPhase.LOOP,
            ),
            log.phases,
        )
        // 下一次过渡走 cut。
        dots.setTransitionMode(CornerDotsTransitionMode.CUT)
        dots.setState(CornerDotsState.WRITE, immediate = true)
        assertEquals(CornerDotsState.WRITE, dots.state)
        assertEquals(CornerDotsTransitionPhase.LOOP, dots.transitionPhase)
        assertEquals(listOf(CornerDotsState.READ, CornerDotsState.WRITE), log.states)
    }

    // ------------------------------------------------------------------
    // 工具映射
    // ------------------------------------------------------------------

    @Test
    fun toolMappingCoversAllCategories() {
        // 无工具 / 空白 → THINK
        listOf(null, "", " ", "\t\n").forEach { tool ->
            assertEquals("'$tool' → THINK", CornerDotsState.THINK, cornerDotsStateForTool(tool))
        }
        // READ
        listOf(
            "read",
            "read_file",
            "context_read_file",
            "read_tool_result",
            "readsessioncontext",
            "dump_ui",
            "screenshot",
            "Read",
            "READ_FILE",
            "Dump_UI",
            "Screenshot",
            "read_file_lines",
            "screen_capture",
        ).forEach { tool ->
            assertEquals("'$tool' → READ", CornerDotsState.READ, cornerDotsStateForTool(tool))
        }
        // WRITE
        listOf(
            "write",
            "edit",
            "applypatch",
            "multiedit",
            "notebookedit",
            "write_file",
            "edit_file",
            "Write",
            "EDIT_FILE",
            "ApplyPatch",
            "MultiEdit",
            "NotebookEdit",
            "overwrite_file",
        ).forEach { tool ->
            assertEquals("'$tool' → WRITE", CornerDotsState.WRITE, cornerDotsStateForTool(tool))
        }
        // SEARCH
        listOf(
            "glob",
            "grep",
            "websearch",
            "web_search",
            "webfetch",
            "web_fetch",
            "tool_search",
            "search",
            "list_files",
            "ls",
            "Grep",
            "Glob",
            "WebSearch",
            "WEB_FETCH",
            "Tool_Search",
        ).forEach { tool ->
            assertEquals("'$tool' → SEARCH", CornerDotsState.SEARCH, cornerDotsStateForTool(tool))
        }
        // CODE
        listOf(
            "bash",
            "terminal",
            "run",
            "shell",
            "exec",
            "unknown_tool",
            "Bash",
            "TERMINAL",
            "run_command",
            // 只精确匹配 list_files；带后缀的派生名不在映射表内，落到 CODE。
            "list_files_in_dir",
        ).forEach { tool ->
            assertEquals("'$tool' → CODE", CornerDotsState.CODE, cornerDotsStateForTool(tool))
        }
        // 首尾空白也会先 trim。
        assertEquals(CornerDotsState.READ, cornerDotsStateForTool("  Read  "))
        assertEquals(CornerDotsState.THINK, cornerDotsStateForTool("   "))
    }
}
