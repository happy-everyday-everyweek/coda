package com.coda.mobileui.core

import java.util.Random
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * 要画的一个字形：x/y 是它在基框坐标里的左上格（y 向下，地面 = 第 rows 行）。
 * 必须是 data class：ActorSnapshot 的值相等依赖它（#331）。
 */
data class GlyphDraw(
    val glyph: String,
    val color: String,
    val x: Int,
    val y: Int,
    val alpha: Double,
)

/**
 * 一个 tick 的完整绘制指令；相等的快照画出完全一样的画面，可直接跳过重绘。
 *
 * 必须是 data class（#331）：原先是普通 class，equals 按引用比较，
 * PetView 里 `current != lastSnapshot` 恒为 true，注释承诺的跳过重绘从未生效。
 * List<GlyphDraw> 的相等由元素逐个比较得出，因此 GlyphDraw 也一并改成 data class。
 */
data class ActorSnapshot(
    val visible: Boolean,
    val pose: String,
    /** 帧位移 + 摆动，格。 */
    val bodyX: Int,
    /** 帧位移 + 抬起，格，向上为正；决定地面裁切。 */
    val bodyY: Int,
    val tintDim: Boolean,
    val accessory: GlyphDraw?,
    val badge: GlyphDraw?,
    val particles: List<GlyphDraw>,
    val props: List<GlyphDraw>,
    val shadowWidth: Int,
)

/** 四舍五入到整数格。粒子在类外，所以放成文件级函数。 */
private fun round(v: Double): Int = v.roundToInt()

/** 状态自带的目光姿态；某个方向没配置（空串）时返回 null，交给交互姿态兜底。 */
private fun GazePoses.lookFor(zone: GazeZone?): String? {
    val pose =
        when (zone) {
            GazeZone.LEFT -> left
            GazeZone.RIGHT -> right
            GazeZone.UP -> up
            GazeZone.DOWN -> down
            GazeZone.CENTER -> center
            null -> return null
        }
    return pose.takeIf { it.isNotEmpty() }
}

/** 一个活着的粒子。坐标为基框格，y 向下，地面为第 rows 行；速度单位是格/秒。 */
private class Particle(
    var glyph: String,
    val color: String,
    var x: Double,
    var y: Double,
    var vx: Double,
    var vy: Double,
    val ay: Double,
    val sway: Double,
    val life: Int,
    var age: Int,
    val pop: Boolean,
    val shrinkTo: String?,
) {
    fun step(dt: Double) {
        vy += ay * dt
        x += vx * dt
        y += vy * dt
        age++
    }

    val alive: Boolean get() = age < life

    fun draw(): GlyphDraw {
        val swayShift = round(sin(age * 0.5) * sway)
        var gx = round(x + swayShift)
        var gy = round(y) + if (pop && age < 2) -1 else 0
        var g = glyph
        if (shrinkTo != null && age > life / 2.0) {
            g = shrinkTo
            gx += 1
            gy += 1
        }
        val alpha = if (age > 0.65 * life) 0.5 else 1.0
        return GlyphDraw(g, color, gx, gy, alpha)
    }
}

/**
 * 一个宠物的运动逻辑。
 *
 * 严格照 critter 的 MotionActor 实现（MIT）：
 * 三层播放优先级从高到低是一次性片段（play）、模式循环（setMode，如被拎起）与基础循环（setLoop）。
 * 每 tick 推进一次：先跑"脑子"（小动作、睡眠、不耐烦、变体防抖），时钟加一，粒子前进，
 * 然后推进当前片段的关键帧。输出一个 ActorSnapshot，画面不变就不重绘。
 *
 * 不是线程安全的，只在一个线程（主线程）上使用。
 */
class PetActor(
    var skin: PetSkin,
    seed: Long = System.nanoTime(),
) {
    private val rng = Random(seed)

    /** 减少动态效果：不播进场、不播粒子，姿态直接落到 still。 */
    var reduceMotion: Boolean = false

    /** 隐藏时不画，也不让小动作把时钟弄醒。 */
    var hidden: Boolean = false

    /** 目光方向，由外部根据指针位置设置。 */
    var gaze: GazeZone? = null

    var mood: PetMood = PetMood.IDLE
        private set

    private var clock = 0
    private var baseClip: List<PetFrame> = emptyList()
    private var baseName: String? = null
    private var modeClip: List<PetFrame>? = null
    private var modeName: String? = null
    private var current: List<PetFrame> = emptyList()
    private var currentName: String? = null
    private var currentIndex = 0
    private var keyTicks = 0
    private var onceActive = false

    private var asleep = false
    private var idleTicks = 0
    private var waitTicks = 0
    private var fidgetIn = 80
    private var badgeVisible = true
    private var badgeAge = 99

    private var variant = ""
    private var desiredVariant = ""
    private var desiredTicks = 0
    private var variantShownTicks = 0

    private var accessoryName: String? = null
    private var propName: String? = null
    private var particles = ArrayList<Particle>()
    private val effectCycles = HashMap<String, Int>()

    init {
        variant = skin.state(PetMood.RUNNING).defaultVariant ?: ""
        desiredVariant = variant
        accessoryName = skin.state(PetMood.IDLE).accessory
        setLoop(stateLoopName())
    }

    // ------------------------------------------------------------ 播放

    private fun stateLoopName(): String {
        val st = skin.state(mood)
        if (asleep) st.sleep?.let { return it.loop }
        if (mood == PetMood.RUNNING) variantSpec(variant)?.let { return it.loop }
        if (isImpatient) skin.state(PetMood.WAITING).impatient?.let { return it.loop }
        return st.loop ?: ""
    }

    private fun variantSpec(name: String): VariantSpec? = skin.state(PetMood.RUNNING).variants[name]

    private val isImpatient: Boolean
        get() {
            if (mood != PetMood.WAITING) return false
            val imp = skin.state(PetMood.WAITING).impatient ?: return false
            return waitTicks >= imp.after
        }

    private fun setLoop(name: String) {
        baseClip = skin.clip(name)
        baseName = name
        // 循环基准换了，旧的排队进场已经失去意义（#327）。
        pendingEnter = null
        if (!onceActive && modeClip == null) start(baseClip, baseName)
    }

    /**
     * 模式循环：优先级高于基础循环、低于一次性片段（如被拎起时的挣扎动画）。
     *
     * 文档一直声明有这一层，但 modeClip/modeName 从未被赋值，判断恒为 null，
     * 等于这层根本不存在（#333）。传 null 或片段不存在时退回基础循环。
     */
    fun setMode(name: String?) {
        val clip = name?.let { skin.clip(it) }.orEmpty()
        if (name == null || clip.isEmpty()) {
            modeClip = null
            modeName = null
        } else {
            modeClip = clip
            modeName = name
        }
        // 一次性片段仍在播时不打断它，播完由 resumeLoop 接管。
        if (!onceActive) resumeLoop()
    }

    /**
     * 一次性片段，播完回到循环。
     *
     * 新的 one-shot 必须清掉上一轮排队的进场片段（#327）：否则那次 finishOnce()
     * 会消费一个与当前状态无关的旧 pendingEnter，覆盖当前循环动画。
     * 片段不存在时同样要清——旧实现直接 return，把旧值留在队列里。
     */
    fun play(name: String) {
        pendingEnter = null
        val clip = skin.clip(name)
        if (clip.isEmpty()) {
            // 没有可播的片段：不能把 onceActive 留在 true，否则 advanceKey 会
            // 在循环片段播完时误走 finishOnce 分支。
            onceActive = false
            resumeLoop()
            return
        }
        onceActive = true
        start(clip, name)
    }

    private fun start(
        clip: List<PetFrame>,
        name: String?,
    ) {
        current = clip
        currentName = name
        currentIndex = 0
        keyTicks = 0
        enterKey()
    }

    private fun resumeLoop() {
        pendingEnter = null
        val m = modeClip
        if (m != null) start(m, modeName) else start(baseClip, baseName)
    }

    private fun enterKey() {
        current.getOrNull(currentIndex)?.effect?.let { emit(it) }
    }

    /** 触发一次粒子特效。名字以 @ 开头的是引擎内部事件，不是粒子。 */
    private fun emit(effect: String) {
        if (effect.startsWith("@")) return
        if (reduceMotion) return
        val spec = skin.effects[effect] ?: return
        val turn = effectCycles[effect] ?: 0
        effectCycles[effect] = turn + 1
        particles.addAll(spawn(spec, turn))
    }

    private fun spawn(
        spec: EffectSpec,
        cycleIndex: Int,
    ): List<Particle> {
        val group = ArrayList<ParticleSpec>(spec.particles)
        if (spec.cycle.isNotEmpty()) group.addAll(spec.cycle[cycleIndex % spec.cycle.size])
        val out = ArrayList<Particle>()
        for (p in group) {
            // 没有颜色就画不出粒子：跳过整组，而不是拿 0 去做除数
            if (p.colors.isEmpty()) continue
            for (i in 0 until p.count.coerceAtLeast(1)) {
                val color = p.colors[i % p.colors.size]
                out.add(
                    Particle(
                        glyph = p.glyph,
                        color = color,
                        x = p.x.sample(rng),
                        y = p.y.sample(rng),
                        vx = p.vx?.sample(rng) ?: 0.0,
                        vy = p.vy?.sample(rng) ?: 0.0,
                        ay = p.ay,
                        sway = p.sway,
                        life = p.life.sampleInt(rng).coerceIn(1, 300),
                        age = 0,
                        pop = p.pop,
                        shrinkTo = p.shrinkTo,
                    ),
                )
            }
        }
        return out
    }

    // ------------------------------------------------------------ 状态

    /**
     * 切状态。
     *
     * 与原项目一致：先播旧变体的退出（只有 running → 别的状态才有），再播新状态的进场。
     * 减少动态效果时两端都不播，直接落到 still。
     */
    fun setMood(
        next: PetMood,
        animate: Boolean = true,
    ) {
        if (next == mood && currentName != null) return
        val st = skin.state(next)
        mood = next
        asleep = false
        idleTicks = 0
        waitTicks = 0
        accessoryName = st.accessory
        if (next == PetMood.RUNNING) {
            variant = desiredVariant
            desiredTicks = 0
            variantShownTicks = 0
        }
        propName = if (next == PetMood.RUNNING) variantSpec(variant)?.prop else null
        setLoop(stateLoopName())
        fidgetIn = 40 + rng.nextInt(51)
        badgeVisible = reduceMotion || !animate
        if (!animate) return
        if (reduceMotion) {
            onceActive = false
            // 只清 onceActive 不够：current 还停在旧片段上，而 baseClip 已经换成新状态。
            // 关掉减少动态后会接着播一半的旧片段，这里把循环重新对齐。
            resumeLoop()
            return
        }
        // 动画切换时徽标一律重新出现并重置跳动年龄：此前只有带进场片段的切换才恢复，
        // 没有 enter 的动画切换会让 badgeVisible 一直停在 false，整段情绪的徽标都不画。
        badgeVisible = true
        badgeAge = 0
        val enter =
            if (next == PetMood.RUNNING) {
                variantSpec(variant)?.enter ?: st.enter
            } else {
                st.enter
            }
        if (enter != null) {
            play(enter)
        } else {
            onceActive = false
            // 从"做完了"回到空闲时用 seen 收尾，这是原项目的行为
            // 查一次、用局部变量，避免重复查询与 !! 强制解包（#335）。
            val seen = skin.state(PetMood.DONE).seen
            if (next == PetMood.IDLE && seen != null) {
                play(seen)
            } else {
                // 没有进场片段时也要把 current 对齐到新状态的循环：setLoop 在一次性片段
                // 仍在播时不会 start，只清 onceActive 会继续循环上一个状态的片段。
                resumeLoop()
            }
        }
    }

    /** 记录会话正在做哪类事；传 null 用默认变体。运行中会做防抖。 */
    fun setActivity(activity: String?) {
        val running = skin.state(PetMood.RUNNING)
        val v =
            if (activity != null && running.variants.containsKey(activity)) {
                activity
            } else {
                running.defaultVariant ?: ""
            }
        if (v == desiredVariant) return
        desiredVariant = v
        desiredTicks = 0
    }

    fun wake() {
        if (!asleep) return
        asleep = false
        idleTicks = 0
        setLoop(stateLoopName())
        skin
            .state(mood)
            .sleep
            ?.wake
            ?.let { play(it) }
    }

    /** 点击逗一下：播一次 pet 片段。 */
    fun pet() {
        wake()
        skin.interactions.pet
            .takeIf { it.isNotEmpty() }
            ?.let { play(it) }
    }

    // ------------------------------------------------------------ 推进

    fun step() {
        brainStep()
        clock++
        badgeAge++
        val dt = skin.tickMs / 1000.0
        for (p in particles) p.step(dt)
        particles.removeAll { !it.alive }
        val spec = accessorySpec
        // 周期为 0 时 clock % 0 直接抛 ArithmeticException；负数则每 tick 都闪
        val twinkleEvery = spec?.twinkleEvery ?: 0
        if (spec?.twinkle != null && twinkleEvery > 0 && clock % twinkleEvery == 0) {
            emit(spec.twinkle)
        }
        advanceKey()
    }

    private fun brainStep() {
        // hidden 的语义是「隐藏即冻结」：不绘制、也不让情绪自行演化。
        // 旧实现只挡住了小动作，idleTicks/waitTicks 仍在推进，于是后台一段时间后
        // 宠物自己睡着甚至变得不耐烦，重新显示时用户看到一个情绪变差的家伙（#332）。
        // held 模式同样冻结（OCR #820）：拎着时 doze/fidget 会打断 held 循环，
        // 甚至拎着拎着被标记 asleep，松手再播 drop 就成「睡着落地」。
        if (hidden || modeClip != null) return
        val st = skin.state(mood)
        if (mood == PetMood.IDLE && !asleep) {
            val sleep = st.sleep
            if (sleep != null) {
                idleTicks++
                if (idleTicks >= sleep.after) {
                    asleep = true
                    setLoop(sleep.loop)
                    play(sleep.doze)
                    return
                }
            }
        }
        if (mood == PetMood.WAITING) {
            val imp = st.impatient
            if (imp != null) {
                waitTicks++
                if (waitTicks == imp.after) setLoop(imp.loop)
            }
        }
        if (mood == PetMood.RUNNING) debounceVariant()
        val fidget = st.fidget
        if (fidget != null && !onceActive && !asleep && !reduceMotion && !hidden) {
            fidgetIn--
            if (fidgetIn <= 0) {
                pickWeighted(fidget.pick)?.let { play(it) }
                fidgetIn = fidget.everyMin + rng.nextInt((fidget.everyMax - fidget.everyMin).coerceAtLeast(1) + 1)
            }
        }
    }

    private fun pickWeighted(list: List<WeightedClip>): String? {
        if (list.isEmpty()) return null
        val total = list.sumOf { it.weight }
        var r = rng.nextDouble() * total
        for (w in list) {
            r -= w.weight
            if (r <= 0) return w.clip
        }
        return list.first().clip
    }

    private fun debounceVariant() {
        variantShownTicks++
        if (desiredVariant == variant) {
            // 目标变体就是当前变体：清掉攒到一半的防抖计数，
            // 否则下一次真正要切换时会沿用这些 ticks，一 tick 就切走。
            desiredTicks = 0
            return
        }
        desiredTicks++
        if (desiredTicks >= VARIANT_SETTLE_TICKS && variantShownTicks >= VARIANT_MIN_SHOW_TICKS) {
            switchVariant(desiredVariant)
        }
    }

    private fun switchVariant(v: String) {
        val old = variantSpec(variant)
        val new = variantSpec(v)
        variant = v
        desiredTicks = 0
        variantShownTicks = 0
        propName = new?.prop
        setLoop(stateLoopName())
        if (reduceMotion) return
        val exit = old?.exit
        val enter = new?.enter
        if (exit != null && skin.clip(exit).isNotEmpty()) {
            play(exit)
            // 只有退出片段真的启动了才排队进场：play() 会先清 pendingEnter，
            // 所以必须在它之后赋值；exit 片段为空时不能留下悬空的进场（#327）。
            pendingEnter = enter
        } else if (enter != null) {
            play(enter)
        }
    }

    private var pendingEnter: String? = null

    private fun advanceKey() {
        val key =
            current.getOrNull(currentIndex) ?: run {
                if (onceActive) finishOnce()
                return
            }
        keyTicks++
        if (keyTicks < key.ticks) return
        keyTicks = 0
        currentIndex++
        if (currentIndex >= current.size) {
            if (onceActive) {
                finishOnce()
                return
            }
            currentIndex = 0
        }
        enterKey()
    }

    private fun finishOnce() {
        onceActive = false
        val next = pendingEnter
        pendingEnter = null
        if (next != null && skin.clip(next).isNotEmpty()) {
            onceActive = true
            start(skin.clip(next), next)
        } else {
            resumeLoop()
        }
    }

    // ------------------------------------------------------------ 输出

    fun snapshot(): ActorSnapshot {
        val frame = current.getOrNull(currentIndex)
        val pose: String
        val dx: Int
        val dy: Int
        val st = skin.state(mood)
        if (reduceMotion) {
            pose = if (asleep) (st.sleep?.still ?: st.still) else st.still
            dx = 0
            dy = st.stillDy
        } else {
            // 目光方向由外部按指针设置：没有当前帧、或当前帧正停在中性（看向中间）姿态时，
            // 换成状态自带 / 交互的目光姿态，让眼睛跟着指针走，又不打断眨眼、挥手等帧。
            val gazeCenter = st.gaze?.center ?: skin.interactions.lookCenter
            pose =
                if (gaze != null && (frame == null || frame.pose == gazeCenter)) {
                    st.gaze?.lookFor(gaze) ?: skin.interactions.lookFor(gaze) ?: gazeCenter
                } else {
                    frame?.pose ?: skin.interactions.lookCenter
                }
            dx = frame?.dx ?: 0
            dy = frame?.dy ?: 0
        }
        val markers = !hidden
        val markerOk = markers && !asleep && dy > -6 && dy < 7
        val particleDraws =
            if (hidden) {
                emptyList()
            } else {
                particles.map { p ->
                    val d = p.draw()
                    GlyphDraw(d.glyph, d.color, d.x + dx, d.y + dy, d.alpha)
                }
            }
        return ActorSnapshot(
            visible = !hidden,
            pose = pose,
            bodyX = dx,
            bodyY = dy,
            tintDim = st.tintDim,
            accessory = if (markerOk) accessoryDraw() else null,
            badge = if (markerOk) badgeDraw() else null,
            particles = particleDraws,
            props = if (hidden) emptyList() else propDraws(dx),
            shadowWidth = shadowWidth(dy),
        )
    }

    private val accessorySpec: AccessorySpec?
        get() = accessoryName?.let { skin.accessories[it] }

    /** 头顶挂件：转圈用 frames + periodMs，静止用 glyph，可上下浮动。 */
    private fun accessoryDraw(): GlyphDraw? {
        val spec = accessorySpec ?: return null
        var bob = 0
        val glyph: String
        val top: Int
        val frames = spec.frames
        if (frames != null && frames.isNotEmpty()) {
            glyph =
                if (reduceMotion) {
                    spec.reduced ?: frames[0]
                } else {
                    frames[spinnerFrame(spec, frames)]
                }
            val h = glyphHeight(glyph)
            val box = spec.box ?: h
            top = -2 - box + ((box - h) / 2.0).toInt()
        } else {
            val g = spec.glyph ?: return null
            glyph = g
            top = -2 - glyphHeight(g)
            val every = spec.bobEvery
            if (every != null && every > 0 && !reduceMotion && (clock / every) % 2 == 1) bob = -1
        }
        return GlyphDraw(glyph, spec.color, centeredX(glyph), top + bob, 1.0)
    }

    /** 等确认时头顶那颗橙色的 !。 */
    private fun badgeDraw(): GlyphDraw? {
        val badge = skin.state(mood).badge ?: return null
        if (!badgeVisible) return null
        val hop = if (!reduceMotion && badgeHops(badge)) -1 else 0
        return GlyphDraw(
            badge.glyph,
            badge.color,
            badge.x,
            -2 - glyphHeight(badge.glyph) + hop,
            1.0,
        )
    }

    private fun badgeHops(badge: BadgeSpec): Boolean {
        val period = if (isImpatient) badge.impatientHopEvery else badge.hopEvery
        return badgeAge < 2 || (period > 0 && clock % period < 2)
    }

    /** 抛接的球，只在对应变体的循环播放时出现。 */
    private fun propDraws(dx: Int): List<GlyphDraw> {
        if (reduceMotion || mood != PetMood.RUNNING) return emptyList()
        val name = propName ?: return emptyList()
        val prop = skin.props[name] ?: return emptyList()
        val loop = variantSpec(variant)?.loop ?: return emptyList()
        if (currentName != loop) return emptyList()
        return prop.colors.mapIndexed { i, color ->
            val ph = ((clock + 6 * i) % 18) / 18.0
            GlyphDraw(
                prop.glyph,
                color,
                3 + round(11 * ph) + dx,
                -2 - round(7 * sin(Math.PI * ph)),
                1.0,
            )
        }
    }

    private fun spinnerFrame(
        spec: AccessorySpec,
        frames: List<String>,
    ): Int {
        val period = spec.periodMs ?: return 0
        if (period <= 0) return 0
        val t = clock.toDouble() * skin.tickMs
        val i = round((1 - kotlin.math.cos(2 * Math.PI * t / period)) / 2 * (frames.size - 1))
        return i.coerceIn(0, frames.size - 1)
    }

    private fun glyphHeight(name: String): Int = skin.glyph(name).size

    private fun centeredX(glyph: String): Int {
        val w = skin.glyph(glyph).firstOrNull()?.length ?: 0
        return round(skin.cols / 2.0 - w / 2.0)
    }

    /** 离地越高影子越小；贴地时没有影子。 */
    private fun shadowWidth(air: Int): Int =
        when {
            air <= 0 -> 0
            air <= 2 -> 10
            air <= 5 -> 6
            else -> 2
        }

    companion object {
        private const val VARIANT_SETTLE_TICKS = 20
        private const val VARIANT_MIN_SHOW_TICKS = 40
    }
}
