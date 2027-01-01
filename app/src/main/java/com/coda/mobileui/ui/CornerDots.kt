package com.coda.mobileui.ui

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/*
 * corner-dots 六态点阵加载动画：数学模型与状态机（#1137）。
 *
 * 出处与许可：
 * - 依据 sentacraft/corner-dots（https://github.com/sentacraft/corner-dots）的数学重实现，
 *   原项目为 MIT 许可（Copyright (c) 2026 SentaCraft，见仓库 LICENSE）。
 * - 本文件是 Kotlin 独立重实现：只移植六态周期 / seams / 点数 / 参数方程与
 *   hub 过渡状态机的数学，不包含任何 Anthropic 资产（无 Claude 图标、字体、
 *   私有资源或源码），也不搬运 JS/SVG DOM 绘制代码。
 * - 原许可要求：再分发时保留版权声明与许可全文（MIT 许可证可从上面的仓库地址取得）。
 *
 * 状态机：seam → out(0.18s) → hub → in(0.22s) → loop；transitionMode 为 cut 时直接在
 * seam 处切换。reduced motion 下不做过渡，直接显示新状态的静态帧（phase 0）。
 */

/** 六个语义状态（对应 corner-dots 的 `DotState`）。 */
enum class CornerDotsState(
    val id: String,
) {
    DEFAULT("default"),
    SEARCH("search"),
    WRITE("write"),
    READ("read"),
    CODE("code"),
    THINK("think"),
}

/** 状态过渡阶段：循环中 / 收拢到 hub / 从 hub 展开。 */
enum class CornerDotsTransitionPhase { LOOP, OUT, IN }

/** 状态切换方式：经 hub 收拢再展开 / 直接在 seam 处切换。 */
enum class CornerDotsTransitionMode { HUB, CUT }

/** hub 过渡方向。 */
enum class CornerDotsHubDirection { OUT, IN }

/** 48×48 viewBox 坐标系里的一个点样本（椭圆中心与半径、不透明度）。 */
data class CornerDotSample(
    val cx: Double,
    val cy: Double,
    val rx: Double,
    val ry: Double = rx,
    val opacity: Double = 1.0,
)

/** 单个状态的循环配置。 */
data class CornerDotsConfig(
    /** 循环周期（秒）。 */
    val period: Double,
    /** 归一化相位 seams（[0, 1)），是离开当前循环最干净的位置。 */
    val seams: List<Double>,
    /** 活跃点数（3 或 4）。 */
    val dots: Int,
    /** 每个点回到自身轨迹所需的循环数（search 为 3，其余为 1）。 */
    val identityLoops: Int = 1,
)

object CornerDotsModel {
    private const val TAU = 2.0 * PI

    /** `STATE_CONFIGS`（与 corner-dots 一致：周期秒、seams、点数）。 */
    val STATE_CONFIGS: Map<CornerDotsState, CornerDotsConfig> =
        mapOf(
            CornerDotsState.DEFAULT to CornerDotsConfig(period = 1.3333, seams = listOf(0.0, 0.5), dots = 3),
            CornerDotsState.SEARCH to
                CornerDotsConfig(
                    period = 0.6667,
                    seams = listOf(0.0, 0.5),
                    dots = 3,
                    // 三个点错开 1/3 相位，每圈互换轨道，三圈后才回到各自的轨迹（点身份连续）。
                    identityLoops = 3,
                ),
            CornerDotsState.WRITE to CornerDotsConfig(period = 2.0, seams = listOf(0.0, 0.333, 0.667), dots = 3),
            CornerDotsState.READ to CornerDotsConfig(period = 2.0, seams = listOf(0.0, 0.5), dots = 3),
            CornerDotsState.CODE to CornerDotsConfig(period = 2.5, seams = listOf(0.0, 0.25, 0.5, 0.75), dots = 4),
            CornerDotsState.THINK to CornerDotsConfig(period = 3.6667, seams = listOf(0.0, 0.5), dots = 3),
        )

    /** `HUB`：hub 过渡中点所有点共享的姿态（viewBox 中心 24,24）。 */
    val HUB: CornerDotSample =
        CornerDotSample(cx = 24.0, cy = 24.0, rx = 4.1, ry = 4.1, opacity = 1.0)

    /**
     * 把 "idle" 别名映射为 DEFAULT，其余已知状态名原样返回；未知状态抛
     * [IllegalArgumentException]（对应原实现的 RangeError）。
     */
    fun normalize(input: String): CornerDotsState {
        if (input == "idle") return CornerDotsState.DEFAULT
        return CornerDotsState.entries.firstOrNull { it.id == input }
            ?: throw IllegalArgumentException("Unknown CornerDots state: \"$input\"")
    }

    /** `evaluateState(state, u)`：u 为展开后的循环位置（任意实数，1 为一圈）。 */
    fun evaluateState(
        state: CornerDotsState,
        u: Double,
    ): List<CornerDotSample> {
        // 对应参考实现的 `u - Math.floor(u / loops) * loops`，loops 为每个点回到自身轨迹
        // 所需的循环数（search 为 3，其余为 1）。对所有状态都折叠（loops = 1 时即 u - floor(u)），
        // 这样负 u 与参考实现一致（code 的 beat = floor(u * 4) 在负 u 下不是周期函数）。
        val loops = STATE_CONFIGS.getValue(state).identityLoops
        val folded = u - floor(u / loops) * loops
        return when (state) {
            CornerDotsState.DEFAULT -> defaultModel(folded)
            CornerDotsState.SEARCH -> searchModel(folded)
            CornerDotsState.WRITE -> writeModel(folded)
            CornerDotsState.READ -> readModel(folded)
            CornerDotsState.CODE -> codeModel(folded)
            CornerDotsState.THINK -> thinkModel(folded)
        }
    }

    /**
     * `evaluateHubTransition(state, direction, progress, seamPhase)`：
     * OUT 把 seamPhase 处的姿态收拢到 HUB（easeInOutCubic）；IN 从 HUB 展开到 phase 0
     * 处的姿态（easeOutCubic）。progress 钳制在 [0, 1]；渲染层可用主题的 [easing] 代替参考曲线。
     */
    fun evaluateHubTransition(
        state: CornerDotsState,
        direction: CornerDotsHubDirection,
        progress: Double,
        seamPhase: Double = 0.0,
        easing: ((Double) -> Double)? = null,
    ): List<CornerDotSample> {
        val t = min(1.0, max(0.0, progress))
        return when (direction) {
            CornerDotsHubDirection.OUT -> {
                val e = easing?.invoke(t) ?: easeInOutCubic(t)
                evaluateState(state, seamPhase).map { lerpSample(it, HUB, e) }
            }

            CornerDotsHubDirection.IN -> {
                val e = easing?.invoke(t) ?: easeOutCubic(t)
                evaluateState(state, 0.0).map { lerpSample(HUB, it, e) }
            }
        }
    }

    /** `sampleOrbits(state, samples)`：预计算每个点在规范 48×48 viewBox 里的闭合轨迹。 */
    fun sampleOrbits(
        state: CornerDotsState,
        samples: Int = 240,
    ): List<List<Pair<Double, Double>>> {
        val loops = STATE_CONFIGS.getValue(state).identityLoops
        val orbits = List(STATE_CONFIGS.getValue(state).dots) { ArrayList<Pair<Double, Double>>(samples + 1) }
        for (i in 0..samples) {
            evaluateState(state, (i.toDouble() / samples) * loops).forEachIndexed { k, pose ->
                orbits[k].add(pose.cx to pose.cy)
            }
        }
        return orbits
    }

    // ---------------------------------------------------------------------
    // 数学工具（与 corner-dots.ts 一一对应）
    // ---------------------------------------------------------------------

    /** Math.floor(x) → Int（向 -inf 取整，对应 `const beat = Math.floor(u * 4)`）。 */
    private fun floorInt(x: Double): Int = floor(x).toInt()

    /** 欧几里得取模：结果落在 [0, b)，用于负数安全地把相位折进一圈。 */
    private fun euclideanMod(
        a: Double,
        b: Double,
    ): Double = ((a % b) + b) % b

    /** 这形式在 t = 0 时精确返回 a、t = 1 时精确返回 b（与参考实现相同的 lerp）。 */
    private fun lerp(
        a: Double,
        b: Double,
        t: Double,
    ): Double = (1.0 - t) * a + t * b

    private fun dot(
        cx: Double,
        cy: Double,
        rx: Double,
        ry: Double = rx,
        opacity: Double = 1.0,
    ): CornerDotSample = CornerDotSample(cx = cx, cy = cy, rx = rx, ry = ry, opacity = opacity)

    private fun lerpSample(
        a: CornerDotSample,
        b: CornerDotSample,
        t: Double,
    ): CornerDotSample =
        CornerDotSample(
            cx = lerp(a.cx, b.cx, t),
            cy = lerp(a.cy, b.cy, t),
            rx = lerp(a.rx, b.rx, t),
            ry = lerp(a.ry, b.ry, t),
            opacity = lerp(a.opacity, b.opacity, t),
        )

    private fun easeInOutCubic(t: Double): Double = if (t < 0.5) 4.0 * t * t * t else 1.0 - (-2.0 * t + 2.0).pow(3) / 2.0

    private fun easeOutCubic(t: Double): Double = 1.0 - (1.0 - t).pow(3)

    // ---------------------------------------------------------------------
    // 六个参数方程：u 为循环位置 [0, 1)，坐标系为 48×48 viewBox，中心 (24, 24)
    // ---------------------------------------------------------------------

    // Depth breath：外侧两点向中心滑动并缩小，中心点变大。
    private fun defaultModel(u: Double): List<CornerDotSample> {
        var w = 0.5 - 0.5 * cos(TAU * u)
        w = w * w * (3.0 - 2.0 * w)
        val spread = lerp(16.2, 11.2, w)
        val r = lerp(4.2, 2.85, w)
        return listOf(
            dot(24.0 - spread, 24.0, r, r),
            dot(24.0, 24.0, lerp(2.85, 4.15, w), lerp(2.85, 4.15, w)),
            dot(24.0 + spread, 24.0, r, r),
        )
    }

    // Carousel：一个大点在前面向右扫过，两个小点从后面返回。点身份每 3 圈重复一次；
    // u 已被 evaluateState 按 loops = 3 折叠到 [0, 3)。
    private fun searchModel(u: Double): List<CornerDotSample> {
        val offsets = doubleArrayOf(0.0, 2.0 / 3.0, 1.0 / 3.0)
        return offsets.map { offset ->
            val a = TAU * (u / 3.0 + offset)
            // 平滑单调的时间扭曲：前半圈走 1 个循环，后半圈走 2 个。
            val orbit =
                a + (PI / 6.0) * (1.0 - cos(a)) + (PI / (6.0 * sqrt(3.0))) * sin(a)
            val back = (1.0 - sin(orbit)) / 2.0
            dot(24.0 - 15.8 * cos(orbit), 24.0, 4.15 - 2.0 * back.pow(3), 4.15 - 2.0 * back.pow(3))
        }
    }

    // Keycaps：左到右的紧凑双连跳，空中拉伸、落地压扁。
    private fun writeModel(u: Double): List<CornerDotSample> {
        val r0 = 4.34
        val floor = 28.65
        val t1 = 0.345
        val t2 = 0.686
        return (0..2).map { k ->
            val x = 6.95 + 17.05 * k
            // 两段跳的高度和拉伸/压扁系数不同（第一段 15.48 / 1.29，第二段 13.5 / 1.24），
            // 压扁项都是 -1.09 * sq^2。
            val t = euclideanMod(u + 0.026 - k / 12.0 + 1.0, 1.0)
            when {
                t < t1 -> {
                    val q = t / t1
                    val s = sin(PI * q)
                    val sq = max(0.0, (q - 0.72) / 0.28)
                    val ry = r0 + 1.29 * s - 1.09 * sq * sq
                    dot(x, floor - 15.48 * s.pow(1.35), r0, ry)
                }

                t < t2 -> {
                    val q = (t - t1) / (t2 - t1)
                    val s = sin(PI * q)
                    val sq = max(0.0, (0.22 - q) / 0.22)
                    val ry = r0 + 1.24 * s - 1.09 * sq * sq
                    dot(x, floor - 13.5 * s.pow(1.35), r0, ry)
                }

                else -> {
                    dot(x, floor, r0, r0)
                }
            }
        }
    }

    // Star：三个点沿相隔 60° 的轴摆动，经过中心时急剧缩小。
    private fun readModel(u: Double): List<CornerDotSample> {
        val degrees = doubleArrayOf(30.0, 90.0, -30.0)
        return degrees.mapIndexed { k, deg ->
            val th = TAU * (u + 0.67 - k / 6.0)
            val swing = sin(th)
            val axis = deg * PI / 180.0
            val rad = 0.7 + 4.18 * abs(sin(th + 0.134))
            dot(
                24.0 + 15.24 * swing * cos(axis),
                24.0 + 15.24 * swing * sin(axis),
                rad,
                rad,
            )
        }
    }

    // Square：四拍，每拍一对对角点沿弓形弧线互换，另一对静止。
    private fun codeModel(u: Double): List<CornerDotSample> {
        val beat = floorInt(u * 4.0)
        val t = min(1.0, max(0.0, u * 4.0 - beat))
        val eased = t * t * t * (t * (6.0 * t - 15.0) + 10.0)
        val corners = arrayOf(-11.73 to -11.9, 11.73 to -11.9, 11.73 to 11.9, -11.73 to 11.9)
        return corners.mapIndexed { k, (x, y) ->
            val pair = k % 2
            // `Math.floor((beat + 1 - pair) / 2)`：pair <= 1，所以被除数最小为 0，结果非负；
            // 用 floorDiv 保持与 JS 一致的向 -inf 取整。
            val done = Math.floorDiv(beat + 1 - pair, 2)
            // `done % 2 === 1 ? -1 : 1`（done 非负）。
            val sign = if (done % 2 == 1) -1.0 else 1.0
            val sx = x * sign
            val sy = y * sign
            // `beat % 2 === pair ? Math.PI * eased : 0`（beat、pair 均非负）。
            val theta = if (beat % 2 == pair) PI * eased else 0.0
            val rot = if (pair == 0) -1.0 else 1.0
            val ca = cos(theta)
            val sa = sin(theta)
            val r = 4.4 + 0.34 * sa * sa
            dot(
                24.0 + sx * ca - rot * 0.1 * sy * sa,
                24.0 + sy * ca + rot * 0.81 * sx * sa,
                r,
                r,
            )
        }
    }

    // Gyroscope ring：三个点相隔 120° 位于同一 3D 圆环上，自转两圈并半程前倾 / 半程后仰，
    // 投影时带透视。
    private fun thinkModel(u: Double): List<CornerDotSample> {
        val r = 16.26
        val d = 64.27
        val r0 = 3.62
        val half = if (u < 0.5) 0 else 1
        // `(u * 2) % 1`：u 在 [0,1) 时结果在 [0,1)，用欧几里得取模等价且对负 u 更安全。
        val s = euclideanMod(u * 2.0, 1.0)
        val spin =
            2.475 - TAU * (half + s - (0.383 * sin(TAU * s)) / TAU)
        val bell = sin(PI * s).pow(2) * exp(-0.5 * ((s - 0.365) / 0.182).pow(2))
        val alpha = ((if (half == 0) -37.37 else 32.05) * PI * bell) / 180.0
        val sa = sin(alpha)
        val ca = cos(alpha)
        return (0..2).map { k ->
            val ph = spin + (k * TAU) / 3.0
            val x = r * cos(ph)
            val zp = r * sin(ph)
            val y = -zp * sa
            val z = zp * ca
            val sc = d / (d - z)
            dot(24.0 + x * sc, 24.0 + y * sc, r0 * sc, r0 * sc)
        }
    }
}

/**
 * corner-dots 的状态机（对应原实现 `CornerDots` 类的非 DOM 部分，不含帧调度）。
 *
 * 时间单位：秒。相位 `phase` 为展开后的循环位置；OUT 期间冻结在 seam，IN 期间为 0。
 * 不确定值：非有限 speed 被忽略；非有限 dt 视为 0。
 * 默认参数复现参考模型；[CornerDots] 为 HUB 两段提供主题 spring 的实际时长和采样函数，
 * 六态循环轨迹、seam 与速度倍率不变。
 */
class CornerDotsMachine(
    initial: CornerDotsState = CornerDotsState.DEFAULT,
    speed: Double = 1.0,
    transitionMode: CornerDotsTransitionMode = CornerDotsTransitionMode.HUB,
    outDuration: Double = 0.18,
    inDuration: Double = 0.22,
    reducedMotion: Boolean = false,
    private val hubEasing: ((Double) -> Double)? = null,
    private val onStateChange: (CornerDotsState) -> Unit = {},
    private val onPhaseChange: (CornerDotsTransitionPhase) -> Unit = {},
) {
    /** 当前（正在显示的）状态。 */
    var state: CornerDotsState = initial
        private set

    /** 已排队的下一状态；null 表示没有待切换。 */
    var queuedState: CornerDotsState? = null
        private set

    /** 循环位置（展开后的 loop 单位）。OUT 期间停在 seam，IN 期间为 0。 */
    var phase: Double = 0.0
        private set

    var transitionPhase: CornerDotsTransitionPhase = CornerDotsTransitionPhase.LOOP
        private set

    var speed: Double = 1.0
        private set

    var transitionMode: CornerDotsTransitionMode = transitionMode
        private set

    var reducedMotion: Boolean = reducedMotion
        private set

    // 排队状态是否不等待 seam 立即开始。
    private var queuedImmediate = false

    // 当前 OUT/IN 阶段已经流逝的秒数。
    private var elapsed = 0.0

    private val outDuration: Double = max(0.0, outDuration)
    private val inDuration: Double = max(0.0, inDuration)

    init {
        setSpeed(speed)
    }

    /**
     * 请求切换状态：默认等到当前循环的下一个 seam；`immediate` 立即开始。
     * OUT/IN 过渡期间的新请求只替换排队状态，不打断当前过渡。
     */
    fun setState(
        next: CornerDotsState,
        immediate: Boolean = false,
    ) {
        // 静态的 reduced motion 指示器永远到不了 seam，所以直接切换。
        if (reducedMotion) {
            showStatic(next)
            return
        }

        queuedState = if (next == state) null else next
        queuedImmediate = immediate && queuedState != null

        if (queuedImmediate && transitionPhase == CornerDotsTransitionPhase.LOOP) {
            beginTransition()
        }
    }

    /** 速度倍率：低于 0.05 抬到 0.05；非有限值忽略。 */
    fun setSpeed(speed: Double) {
        if (!speed.isFinite()) return
        this.speed = max(0.05, speed)
    }

    /** 过渡方式：只影响下一次过渡，进行中的过渡按原方式跑完。 */
    fun setTransitionMode(mode: CornerDotsTransitionMode) {
        transitionMode = mode
    }

    /**
     * 跟随减少动画设置（对应原实现的 prefers-reduced-motion 变化）：
     * 开启时立刻把（排队的）状态显示为静态帧（phase 0、loop、清空队列）；
     * 关闭时恢复动画语义，由调用方继续推进 [step]。
     */
    fun setReducedMotion(enabled: Boolean) {
        reducedMotion = enabled
        // 对应原实现 onMotionChange：仅在从动画态切到减少动画时立即显示静态帧；
        // 关闭时恢复动画语义，之后的切换重新等待 seam。
        if (enabled) {
            showStatic(queuedState ?: state)
        }
    }

    /** 推进 dt 秒（hub 模式下超出阶段边界的时间延续到下一阶段；cut 模式在 seam 停下）。 */
    fun step(dt: Double) {
        var remaining = if (dt.isFinite()) max(0.0, dt) * speed else 0.0
        while (true) {
            if (transitionPhase == CornerDotsTransitionPhase.LOOP) {
                val config = CornerDotsModel.STATE_CONFIGS.getValue(state)
                val end = phase + remaining / config.period
                val queued = queuedState
                if (queued == null) {
                    phase = end
                    break
                }
                val start = if (queuedImmediate) phase else nextSeamAfter(phase, config.seams)
                if (start > end + 1e-9) {
                    phase = end
                    break
                }
                remaining = max(0.0, remaining - (start - phase) * config.period)
                phase = start
                val cut = transitionMode == CornerDotsTransitionMode.CUT
                beginTransition()
                if (cut) break
            } else {
                val duration =
                    if (transitionPhase == CornerDotsTransitionPhase.OUT) outDuration else inDuration
                val left = duration - elapsed
                if (remaining < left) {
                    elapsed += remaining
                    break
                }
                remaining -= left
                if (transitionPhase == CornerDotsTransitionPhase.OUT) enterIn() else enterLoop()
            }
        }
    }

    /**
     * 当前姿态（含过渡），按 rx 升序排列（近处/大的点在后面画，盖在上面）。
     * 返回数量等于当前已处于前状态的点数（OUT 期间为旧状态点数，IN 起为新状态点数）。
     */
    fun currentPose(): List<CornerDotSample> {
        val poses =
            if (transitionPhase == CornerDotsTransitionPhase.LOOP) {
                CornerDotsModel.evaluateState(state, phase)
            } else {
                val duration =
                    if (transitionPhase == CornerDotsTransitionPhase.OUT) outDuration else inDuration
                val progress = if (duration > 0.0) elapsed / duration else 1.0
                val direction =
                    if (transitionPhase == CornerDotsTransitionPhase.OUT) {
                        CornerDotsHubDirection.OUT
                    } else {
                        CornerDotsHubDirection.IN
                    }
                CornerDotsModel.evaluateHubTransition(state, direction, progress, phase, hubEasing)
            }
        // Kotlin 的 sortedBy 是稳定排序（Timsort），与 JS Array.prototype.sort 的稳定语义一致：
        // rx 相同的点保持原顺序。
        return poses.sortedBy { it.rx }
    }

    // 离开 loop：cut 直接切换到排队状态，否则开始收拢到 hub。
    private fun beginTransition() {
        val next = queuedState ?: return
        queuedImmediate = false

        if (transitionMode == CornerDotsTransitionMode.CUT) {
            queuedState = null
            state = next
            phase = 0.0
            announceState()
            return
        }

        elapsed = 0.0
        transitionPhase = CornerDotsTransitionPhase.OUT
        onPhaseChange(CornerDotsTransitionPhase.OUT)
    }

    // 到达 hub：切换状态并开始展开。
    private fun enterIn() {
        val next = queuedState ?: state
        val changed = next != state
        state = next
        queuedState = null
        queuedImmediate = false
        phase = 0.0
        elapsed = 0.0
        transitionPhase = CornerDotsTransitionPhase.IN
        if (changed) announceState()
        onPhaseChange(CornerDotsTransitionPhase.IN)
    }

    private fun enterLoop() {
        phase = 0.0
        elapsed = 0.0
        transitionPhase = CornerDotsTransitionPhase.LOOP
        onPhaseChange(CornerDotsTransitionPhase.LOOP)
    }

    // 对应原实现 showStatic：静态显示 state 并把状态机恢复到 loop 的起点。
    private fun showStatic(next: CornerDotsState) {
        val changed = next != state
        val wasTransitioning = transitionPhase != CornerDotsTransitionPhase.LOOP
        state = next
        queuedState = null
        queuedImmediate = false
        phase = 0.0
        elapsed = 0.0
        transitionPhase = CornerDotsTransitionPhase.LOOP
        if (changed) announceState()
        if (wasTransitioning) onPhaseChange(CornerDotsTransitionPhase.LOOP)
    }

    private fun announceState() {
        onStateChange(state)
    }

    // 严格位于 phase 之后的第一个 seam（展开后的 loop 单位）。当前正好踩在 seam 上时跳过
    // 它，这样新进入的循环会先播完自己的一段。
    private fun nextSeamAfter(
        unwrappedPhase: Double,
        seams: List<Double>,
    ): Double {
        var best = Double.POSITIVE_INFINITY
        for (seam in seams) {
            val candidate = floor(unwrappedPhase - seam + 1e-9) + 1.0 + seam
            if (candidate < best) best = candidate
        }
        return best
    }
}

/**
 * Coda 活动 → corner-dots 状态映射（工具名比较不区分大小写，先 trim 再匹配）：
 * - null / 空白 → THINK（没有正在执行的工具，在思考）
 * - READ：工具名（小写）命中 "read"/"screen"/"dump_ui"/"screenshot" 子串，或精确等于
 *   read / read_file / context_read_file / read_tool_result / readsessioncontext /
 *   dump_ui / screenshot → READ（读文件 / 读屏）
 * - WRITE：read 以外的 write / edit 类工具（含 "write" / "edit" 子串，以及
 *   applypatch / multiedit / notebookedit）→ WRITE（写文件）
 * - SEARCH：含 "search" 子串（websearch / web_search / tool_search / search），或精确等于
 *   glob / grep / webfetch / web_fetch / list_files / ls → SEARCH（搜索）
 * - 其余（bash / terminal / run / shell / exec / 未知工具）→ CODE（运行终端 / 工具调用）
 *
 * 判定顺序：READ → WRITE → SEARCH → CODE。
 */
fun cornerDotsStateForTool(tool: String?): CornerDotsState {
    if (tool.isNullOrBlank()) return CornerDotsState.THINK
    val name = tool.trim().lowercase()
    return when {
        READ_TOOL_NAMES.contains(name) ||
            READ_TOOL_SUBSTRINGS.any { name.contains(it) } -> CornerDotsState.READ

        WRITE_TOOL_NAMES.contains(name) ||
            WRITE_TOOL_SUBSTRINGS.any { name.contains(it) } -> CornerDotsState.WRITE

        SEARCH_TOOL_NAMES.contains(name) ||
            name.contains("search") -> CornerDotsState.SEARCH

        else -> CornerDotsState.CODE
    }
}

private val READ_TOOL_NAMES =
    setOf(
        "read",
        "read_file",
        "context_read_file",
        "read_tool_result",
        "readsessioncontext",
        "dump_ui",
        "screenshot",
    )
private val READ_TOOL_SUBSTRINGS = listOf("read", "screen", "dump_ui", "screenshot")

private val WRITE_TOOL_NAMES =
    setOf(
        "write",
        "edit",
        "applypatch",
        "multiedit",
        "notebookedit",
        "write_file",
        "edit_file",
    )
private val WRITE_TOOL_SUBSTRINGS = listOf("write", "edit")

private val SEARCH_TOOL_NAMES =
    setOf(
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
    )
