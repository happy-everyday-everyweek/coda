package com.coda.mobileui.ui

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.coda.mobileui.Motion
import com.coda.mobileui.SettingsStore
import com.coda.mobileui.core.ActorSnapshot
import com.coda.mobileui.core.AppLog
import com.coda.mobileui.core.GlyphDraw
import com.coda.mobileui.core.PetActor
import com.coda.mobileui.core.PetInteractions
import com.coda.mobileui.core.PetMood
import com.coda.mobileui.core.PetSkin
import com.coda.mobileui.core.PetSkins
import com.coda.mobileui.core.PixelGrid
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.min

/*
 * 宠物相关的 Compose 组件（#1136）：[PetBar] 是输入框上方的宠物提示条，[PetStage] 是
 * 设置页顶部的宠物站台，[PetSprite] 是像素宠物渲染器（对应旧 PetView）。
 *
 * 保留旧 PetView / PetBar / PetStageView 的行为要点：
 * - 宠物是**常驻**的：空闲时也在，会呼吸、眨眼、张望、打瞌睡；有事情发生时切到对应状态
 *   并在气泡里补一句话，事情结束后回到空闲，而不是整条消失；
 * - 渲染完全由 [PetActor] 的 ActorSnapshot 驱动，快照不变就不重绘；
 * - 减少动态效果由 PetActor 的 reduceMotion 统一处理（仍保留表情切换）；
 * - 长按拎起 / 松手放下（held/drop 片段）、点一下逗它（pet 片段）。
 *
 * 与 View 版的差异：表演用的「渲染循环」是组合里的 LaunchedEffect（离开组合自动停），
 * 皮肤解析放到后台线程（PetSkins.resolve 含阻塞 IO）。
 */

/** 宠物条气泡的提示色（与旧 PetBar 一致）：等待黄 / 完成绿 / 出错红。 */
private const val TINT_WAITING = 0xFFFF9F0A.toInt()
private const val TINT_DONE = 0xFF34C759.toInt()
private const val TINT_ERROR = 0xFFFF3B30.toInt()

/** 宠物条的宠物宽度（dp）：高度按皮肤比例自适应（18×16 网格约 44dp 高）。 */
private const val PET_BAR_PET_DP = 46f

/** 宠物站台的宠物宽度（dp）。 */
private const val PET_STAGE_PET_DP = 78f

/** 宠物条气泡的圆角（dp）。 */
private const val BUBBLE_CORNER_DP = 14f

/**
 * 宠物提示条的状态：皮肤、动作、气泡文字与情绪。
 *
 * 与旧 PetBar 的对外接口一一对应：`showRunning` / `updateText` / `showWaiting` /
 * `showDone` / `showError` / `hideNow` / `setActivity` / `applySkin` / `petMood`。
 * 文字的生灭（done/error 几秒后清掉）由内部的 Handler 延迟任务负责；[PetBar] 离开组合时
 * 取消未到点的任务（对应旧 PetBar.onDetachedFromWindow）。
 */
class PetBarState(
    context: Context,
) {
    /**
     * 当前皮肤（默认取设置里选的形象，资产缺失时回落默认）。
     *
     * 初始值是个不碰磁盘的占位皮肤（空字形），真实皮肤在后台线程解析后换上——
     * [resolveSkinSafely] 会读 assets / 自定义目录（阻塞 IO），不能在构造期（主线程）做。
     */
    var skin: PetSkin by mutableStateOf(PENDING_SKIN)
        private set

    /** 减少动态效果（[PetBar] 组合时从 SettingsStore.petReduceMotionEffective 同步）。 */
    var reduceMotion: Boolean by mutableStateOf(false)

    /** 当前情绪（宠物的表情）。 */
    val mood: PetMood
        get() = actor.mood

    /** 气泡文字（空串表示不显示气泡）。 */
    var text: String by mutableStateOf("")
        private set

    /** 气泡提示色 ARGB；null 表示普通文字（中性气泡）。 */
    var tint: Int? by mutableStateOf(null)
        private set

    /** 气泡是否可见（文字非空）。 */
    val bubbleVisible: Boolean get() = text.isNotEmpty()

    /** 当前是否被拎起（长按中）。 */
    internal var holding: Boolean by mutableStateOf(false)
        private set

    /**
     * 最近一次皮肤请求的轮次号：皮肤解析是阻塞 IO，放到后台线程做，回来时只有
     * 仍然是最后一轮请求才生效（比对轮次号而不是 resolved.id：自定义皮肤缺失时
     * resolveSkinSafely 会回落成默认皮肤，id 与请求 id 不同但仍是这次的结果）。
     */
    private val skinRequestGen = AtomicInteger(0)

    init {
        applySkin(context, SettingsStore.get(context).petSkinId)
    }

    /**
     * 宠物动画器。皮肤变化时重建（旧 PetView.skin setter 同口径：清缓存、补回按住状态）。
     * 不是线程安全的，只在主线程（组合）上使用。
     */
    internal var actor: PetActor = PetActor(skin).also { it.reduceMotion = reduceMotion }

    /** 未到点的清字任务；[PetBar] 离开组合时调用它取消。 */
    internal var cancelPendingDismiss: (() -> Unit)? = null

    private val mainHandler = Handler(Looper.getMainLooper())

    /**
     * 注入皮肤。
     *
     * 原项目的五个形象各有自己的调色板，颜色全写在 manifest 里，所以这里不再注入主题色；
     * 保留签名只是为了少改调用点。皮肤解析（读 assets / 自定义目录）是阻塞 IO，
     * 放到后台线程，解析完再切回主线程更新 [skin]。
     */
    fun applySkin(
        ctx: Context,
        skinId: String,
        accent: Int = 0,
        accentLight: Int = 0,
        accentSoft: Int = 0,
    ) {
        // 三个主题色参数保留签名（旧调用点会传），这里不使用：皮肤颜色全在 manifest 里。
        val gen = skinRequestGen.incrementAndGet()
        val app = ctx.applicationContext
        Thread {
            val resolved = resolveSkinSafely(app, skinId)
            mainHandler.post {
                if (gen == skinRequestGen.get() && actor.skin !== resolved) setSkin(resolved)
            }
        }.apply {
            name = "coda-pet-skin"
            isDaemon = true
        }.start()
    }

    /**
     * 换上皮肤：重建 actor，并把「按住」状态补回去（旧 PetView.skin setter 的 OCR #829 修复）。
     * 皮肤已解析好时直接调用（组合里同步设置）。
     */
    internal fun setSkin(value: PetSkin) {
        if (value === skin && actor.skin === value) return
        val next = PetActor(value)
        next.reduceMotion = reduceMotion
        next.hidden = actor.hidden
        // 换皮肤时手指可能还按着：新 actor 不继承按住状态，松手时那记 drop 会落在
        // 从没被拾起过的 actor 上。这里把模式补回去。
        if (holding) next.setMode(value.interactions.held.takeIf { it.isNotEmpty() })
        skin = value
        actor = next
    }

    /** 开始跑任务。text 是当前动作，例如"正在读文件"。 */
    fun showRunning(text: String) {
        show(text, PetMood.RUNNING, tint = null)
    }

    /**
     * 只换文字，不动状态。
     *
     * 一个回合里工具会连续切换（读文件 → 改文件 → 跑命令），每次都重播进场动画
     * 会显得很吵。已经在运行中时走这条路径，只把气泡文字换掉。
     */
    fun updateText(text: String) {
        cancelDismissTask()
        this.text = text
    }

    /** 需要用户确认。 */
    fun showWaiting(text: String) {
        show(text, PetMood.WAITING, tint = TINT_WAITING)
    }

    /** 做完了。文字停留几秒后清掉，但宠物本体继续在（它会自己回到空闲）。 */
    fun showDone(text: String) {
        show(text, PetMood.DONE, tint = TINT_DONE)
        scheduleDismiss(6_000L)
    }

    /** 出错。 */
    fun showError(text: String) {
        show(text, PetMood.ERROR, tint = TINT_ERROR)
        scheduleDismiss(9_000L)
    }

    /**
     * 回到空闲。
     *
     * 只清气泡文字并把表情切回 idle；宠物本体继续显示，不会整条消失。
     * 名字保留 hideNow 以免改动调用点，但它不再隐藏任何东西。
     */
    fun hideNow() {
        cancelDismissTask()
        clearBubble()
        actor.setMood(PetMood.IDLE, animate = false)
    }

    private fun show(
        text: String,
        mood: PetMood,
        tint: Int?,
    ) {
        cancelDismissTask()
        this.text = text
        this.tint = tint
        actor.setMood(mood)
    }

    /** 几秒后只清气泡文字，宠物继续；它自己会从 done/error 回到空闲。 */
    private fun scheduleDismiss(delayMs: Long) {
        cancelDismissTask()
        val task = Runnable { clearBubble() }
        cancelPendingDismiss = { mainHandler.removeCallbacks(task) }
        mainHandler.postDelayed(task, delayMs)
    }

    private fun cancelDismissTask() {
        cancelPendingDismiss?.invoke()
        cancelPendingDismiss = null
    }

    /** 清掉气泡文字，并把行高收回仅宠物的高度（Compose 下按内容自动收回）。 */
    private fun clearBubble() {
        text = ""
        tint = null
    }

    /** 换工作变体（laptop / think / read / bash / juggle）。 */
    fun setActivity(activity: String?) {
        actor.setActivity(activity)
    }

    /** 点一下逗它。 */
    fun pet() {
        actor.pet()
    }

    /** 当前情绪。 */
    fun petMood(): PetMood = actor.mood

    /** 拎起/放下。减少动态效果时不进 held 循环，也不播落地动画。 */
    internal fun hold(up: Boolean) {
        if (holding == up) return
        holding = up
        if (reduceMotion) {
            actor.setMode(null)
            return
        }
        if (up) {
            actor.setMode(skin.interactions.held.takeIf { it.isNotEmpty() })
        } else {
            actor.setMode(null)
            skin.interactions.drop
                .takeIf { it.isNotEmpty() }
                ?.let { actor.play(it) }
        }
    }
}

/** 安全解析皮肤：解析失败（内置资产缺失等）时退回默认皮肤，不把异常抛到 UI 层。 */
internal fun resolveSkinSafely(
    ctx: Context,
    id: String,
): PetSkin {
    val app = ctx.applicationContext
    val first = runCatching { PetSkins.resolve(app, id) }
    first.getOrNull()?.let { return it }
    if (first.exceptionOrNull() != null) {
        AppLog.w("CodaPet", "皮肤 $id 解析失败，回落到默认形象：${first.exceptionOrNull()?.message}")
    }
    val second = runCatching { PetSkins.resolve(app, PetSkins.defaultId) }
    return second.getOrElse { e ->
        // 默认皮肤都拿不到说明打包坏了：与旧 PetSkins.resolve 一致，抛出带上下文的信息。
        throw IllegalStateException("内置皮肤资源缺失：${PetSkins.defaultId}", e)
    }
}

/**
 * 输入框上方的宠物提示条（常驻）：左侧像素宠物 + 右侧气泡。
 *
 * 它是**常驻**的：空闲时也在，会呼吸、眨眼、左右张望，久了我还会打瞌睡。
 * 有事情发生时切到对应状态并在旁边补一句话；事情结束后回到空闲，而不是整条消失。
 *
 * 组合时把设置里的「减少动态」同步进 [PetBarState]；气泡按文字有无淡入淡出。
 */
@Composable
@Suppress("FunctionName")
fun PetBar(
    state: PetBarState,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val store = remember(context) { SettingsStore.get(context) }
    // 组合时同步设置（与旧 MainActivity.applyPetSettings 同口径）。
    LaunchedEffect(state) {
        state.reduceMotion = store.petReduceMotionEffective(context)
        state.actor.reduceMotion = state.reduceMotion
    }
    // 组合销毁时取消未到点的清字任务（旧 PetBar.onDetachedFromWindow 同口径）。
    DisposableEffect(state) {
        onDispose { state.cancelPendingDismiss?.invoke() }
    }
    val bubbleAlpha by animateFloatAsState(
        targetValue = if (state.bubbleVisible) 1f else 0f,
        animationSpec = tween(durationMillis = Motion.QUICK.toInt()),
        label = "pet-bubble",
    )
    val scheme = MaterialTheme.colorScheme
    val tint = state.tint
    val bubbleBg =
        if (tint == null) {
            scheme.surfaceContainerHigh
        } else {
            // 提示色做半透明底，不抢正文
            Color((tint and 0x00FFFFFF) or 0x33000000)
        }
    val bubbleText =
        if (tint == null) {
            scheme.onSurfaceVariant
        } else {
            blendPetBubbleText(tint, scheme.onSurface, scheme.surface)
        }

    Row(
        modifier
            .fillMaxWidth()
            .padding(horizontal = 18.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        PetSprite(
            state = state,
            modifier = Modifier.width(PET_BAR_PET_DP.dp),
        )
        if (bubbleAlpha > 0.01f) {
            Text(
                text = state.text,
                color = bubbleText,
                fontSize = 12.5.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier =
                    Modifier
                        .padding(start = 2.dp, bottom = 6.dp)
                        .weight(1f)
                        .alpha(bubbleAlpha)
                        .background(bubbleBg, RoundedCornerShape(BUBBLE_CORNER_DP.dp))
                        .padding(start = 10.dp, top = 6.dp, end = 12.dp, bottom = 6.dp),
            )
        }
    }
}

/**
 * 气泡文字颜色：浅色主题配深字、深色主题配浅字，各掺一点提示色让语义还在
 * （与旧 PetBar.blendOnSurface 同口径：深色 22%、浅色 30% 的提示色）。
 */
private fun blendPetBubbleText(
    tint: Int,
    onSurface: Color,
    surface: Color,
): Color {
    // 判断深浅：surface 的 RGB 均值低于 128 视为深色主题（与旧 isDark 同口径的近似）。
    val s = surface.toArgb()
    val dark =
        android.graphics.Color.red(s) + android.graphics.Color.green(s) + android.graphics.Color.blue(s) < 3 * 128
    val base = (if (dark) Color.White else onSurface).toArgb()
    val ratio = if (dark) 0.22f else 0.30f
    val r = (android.graphics.Color.red(base) * (1 - ratio) + android.graphics.Color.red(tint) * ratio).toInt()
    val g = (android.graphics.Color.green(base) * (1 - ratio) + android.graphics.Color.green(tint) * ratio).toInt()
    val b = (android.graphics.Color.blue(base) * (1 - ratio) + android.graphics.Color.blue(tint) * ratio).toInt()
    return Color(android.graphics.Color.rgb(r, g, b))
}

/**
 * 设置页顶部的"宠物站台"：宠物趴在卡片上沿，下面一行提示「点一下，它会动一动」。
 *
 * 关掉宠物时（总开关与当前页场景开关任一不满足）这块整体让位，不占高度也不留空白。
 * 形象取设置里选的那份；点一下逗它（原项目的「来回蹭」交互）。
 */
@Composable
@Suppress("FunctionName")
fun PetStage(
    pageKey: String,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val store = remember(context) { SettingsStore.get(context) }
    if (!store.petSettingsVisible(pageKey)) return
    val skin = rememberPetSkin(store.petSkinId) ?: return
    val reduceMotion = store.petReduceMotionEffective(context)
    val state =
        remember(skin, reduceMotion) {
            PetBarState(context).apply {
                setSkin(skin)
                this.reduceMotion = reduceMotion
            }
        }
    val hint = "点一下，它会动一动"
    Column(
        modifier.padding(top = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        PetSprite(
            state = state,
            modifier =
                Modifier
                    .width(PET_STAGE_PET_DP.dp)
                    .pointerInput(state) {
                        detectTapGestures { state.pet() }
                    }.semantics {
                        contentDescription = hint
                        role = Role.Button
                    },
        )
        Text(
            text = hint,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontSize = 11.5.sp,
            modifier = Modifier.padding(top = 2.dp, bottom = 10.dp),
        )
    }
}

/**
 * 像素宠物渲染器（对应旧 PetView）：把 [PetActor] 的 ActorSnapshot 画成像素。
 *
 * 时钟：每 `skin.tickMs` 推进一次 actor，快照相同就跳过重绘（与旧 PetView 同口径）；
 * 减少动态效果由 actor.reduceMotion 处理（不播粒子、直接落到 still）。
 * 长按拎起、松手放下，点一下逗它。高度按基框比例算：宽度定下来一格多大就定了，
 * 控件高度 = 基框 + 上下各两格（旧 onMeasure 同口径）。
 */
@Composable
@Suppress("FunctionName")
fun PetSprite(
    state: PetBarState,
    modifier: Modifier = Modifier,
) {
    val skin = state.skin
    val skinKey = skin.id
    val actor = state.actor
    val reduceMotion = state.reduceMotion
    // 每个皮肤一份绘制缓存：姿态网格与字形颜色（旧 PetView 的 gridCache/colorCache 同口径）。
    val cache = remember(skinKey) { PetDrawCache(skin) }
    var snapshot by remember(skinKey) { mutableStateOf(actor.snapshot()) }
    // 每 tick 推进一次：快照不变就不触发重组（旧 PetView 的「快照相同跳过重绘」同口径）。
    val tickMs = skin.tickMs.coerceAtLeast(16).toLong()
    LaunchedEffect(actor, reduceMotion, skinKey) {
        actor.reduceMotion = reduceMotion
        // 逻辑状态刚变（情绪/活动/皮肤）时先刷新一帧，不必等下一个 tick。
        snapshot = actor.snapshot()
        while (true) {
            if (!reduceMotion) {
                actor.step()
            }
            // 减少动态效果时不推进动画，但仍要刷新快照：showRunning → showWaiting → showDone
            // 这些情绪变化只改 actor，不刷新快照的话像素宠物会停在最初那一帧。
            val next = actor.snapshot()
            if (next != snapshot) snapshot = next
            delay(tickMs)
        }
    }
    // 长按＝拎起来：进入 held 模式循环，松手播 drop 回到原状态；点一下逗它。
    val interaction =
        Modifier.pointerInput(actor, skinKey) {
            detectTapGestures(
                onTap = { actor.pet() },
                onLongPress = { state.hold(true) },
                onPress = {
                    tryAwaitRelease()
                    if (state.holding) state.hold(false)
                },
            )
        }
    val cols = skin.cols.coerceAtLeast(1)
    val rows = skin.rows.coerceAtLeast(1)
    // 上下各留两格：头顶挂件要空间，脚下要影子。
    val aspect = cols.toFloat() / (rows + 4).toFloat()

    Canvas(
        modifier
            .aspectRatio(aspect.coerceAtLeast(0.01f))
            .then(interaction),
    ) {
        val snap = snapshot
        if (!snap.visible) return@Canvas
        // 一整格多少像素：基框宽度铺满控件宽度（旧 unit() 同口径）。
        val u = size.width / cols
        if (u <= 0f) return@Canvas
        // 基框上方要留出两格（头顶挂件、抬手道具都在负 y），地面线 = rows + 2。
        val groundY = (rows + 2) * u
        val baseLeft = 0f
        // 影子：贴在脚下，宽度随离地高度变化（与旧 PetView 相同的 0x47000000 半透明黑）。
        if (snap.shadowWidth > 0) {
            val sw = snap.shadowWidth * u
            val sh = min(2f * u, u * 0.5f).coerceAtLeast(2f)
            val cx = baseLeft + (cols / 2f) * u
            drawRoundRect(
                color = Color(0x47000000),
                topLeft = Offset(cx - sw / 2f, groundY - sh),
                size = Size(sw, sh),
                cornerRadius = CornerRadius(sh, sh),
            )
        }
        // 姿态：按像素包围盒画（旧 drawPose 同口径）。
        val grid = cache.grid(snap.pose)
        if (grid != null) {
            val left = baseLeft + (snap.bodyX + grid.minX) * u
            val top = groundY + (snap.bodyY - grid.minY - grid.height) * u
            drawPetPose(cache, grid, snap, left, top, u)
        }
        // 字形：道具 → 粒子 → 挂件 → 标记，都在身体之上，不裁切。
        for (d in snap.props) drawPetGlyph(cache, d, baseLeft, groundY, u)
        for (d in snap.particles) drawPetGlyph(cache, d, baseLeft, groundY, u)
        snap.accessory?.let { drawPetGlyph(cache, it, baseLeft, groundY, u) }
        snap.badge?.let { drawPetGlyph(cache, it, baseLeft, groundY, u) }
    }
}

/** 宠物绘制缓存：姿态网格（按 pose 名）与字形颜色（按颜色串）。 */
private class PetDrawCache(
    val skin: PetSkin,
) {
    private val grids = HashMap<String, PixelGrid?>()

    /** 颜色串解析结果的缓存：粒子每帧、每个字形都要取色，不能每帧都 parseColor。 */
    private val colors = HashMap<String, Int>()

    fun grid(pose: String): PixelGrid? = grids.getOrPut(pose) { skin.gridOf(pose) }

    fun color(hex: String): Int =
        colors.getOrPut(hex) {
            runCatching { android.graphics.Color.parseColor(hex) }.getOrDefault(0xFFFFFFFF.toInt())
        }
}

/** 画一个姿态：把像素包围盒里每个非 '.' 的格子画成一块。 */
private fun DrawScope.drawPetPose(
    cache: PetDrawCache,
    grid: PixelGrid,
    snap: ActorSnapshot,
    left: Float,
    top: Float,
    u: Float,
) {
    val skin = cache.skin
    for (y in 0 until grid.height) {
        val line = grid.rows[y]
        for (x in 0 until grid.width) {
            val ch = line[x]
            if (ch == '.') continue
            val hex = skin.palette[ch.toString()] ?: continue
            // 原项目里 idle 与 error 会给整个状态加一层 dim（tintDim）。
            val color = skin.resolveColor(hex, snap.tintDim)
            drawRect(
                color = Color(color),
                topLeft = Offset(left + x * u, top + y * u),
                size = Size(u, u),
            )
        }
    }
}

/** 画一个字形。x/y 是左上格，y 向下、地面在第 rows 行。 */
private fun DrawScope.drawPetGlyph(
    cache: PetDrawCache,
    d: GlyphDraw,
    baseLeft: Float,
    groundY: Float,
    u: Float,
) {
    val skin = cache.skin
    val rows = skin.glyph(d.glyph)
    if (rows.isEmpty()) return
    val w = rows.first().length
    val h = rows.size
    if (w <= 0) return
    val color = cache.color(d.color)
    val alpha = d.alpha.coerceIn(0.0, 1.0).toFloat()
    val left = baseLeft + d.x * u
    val top = groundY + (d.y - skin.rows) * u
    for (r in 0 until h) {
        val line = rows[r]
        var c = 0
        while (c < line.length) {
            if (line[c] != '#') {
                c++
                continue
            }
            var end = c + 1
            while (end < line.length && line[end] == '#') end++
            drawRect(
                color = Color(color),
                topLeft = Offset(left + c * u, top + r * u),
                size = Size((end - c) * u, u),
                alpha = alpha,
            )
            c = end
        }
    }
}

// ---------------------------------------------------------------------------------------------
// 供调用方使用的小助手
// ---------------------------------------------------------------------------------------------

/**
 * 组合里按设置里的皮肤 id 取皮肤：后台线程解析（PetSkins.resolve 含阻塞 IO）。
 * 解析完成前返回 null（调用方先不渲染像素形象），不阻塞主线程。
 */
@Composable
fun rememberPetSkin(skinId: String): PetSkin? {
    val context = LocalContext.current
    var skin by remember(skinId) { mutableStateOf<PetSkin?>(null) }
    LaunchedEffect(skinId) {
        val resolved = withContext(Dispatchers.IO) { resolveSkinSafely(context, skinId) }
        skin = resolved
    }
    return skin
}

/** [PetBarState.skin] 的初始占位：空字形/空调色板，不读盘；真实皮肤在后台解析后换上。 */
private val PENDING_SKIN =
    PetSkin(
        schema = 0,
        id = "pending",
        title = "",
        tickMs = 500,
        cols = 18,
        rows = 16,
        palette = emptyMap(),
        parts = emptyMap(),
        poses = emptyMap(),
        glyphs = emptyMap(),
        clips = emptyMap(),
        effects = emptyMap(),
        accessories = emptyMap(),
        states = emptyMap(),
        interactions =
            PetInteractions(
                notice = "",
                pet = "",
                petEnd = "",
                press = "",
                boopEnd = "",
                held = "",
                heldStill = "",
                drop = "",
                blink = "",
                join = "",
                leave = "",
                appear = "",
                vanish = "",
                hop = "",
                land = "",
                blinkPose = "",
                landDust = "",
                walkLeft = emptyList(),
                walkRight = emptyList(),
                lookLeft = "",
                lookRight = "",
                lookUp = "",
                lookDown = "",
                lookCenter = "",
            ),
        props = emptyMap(),
    )
