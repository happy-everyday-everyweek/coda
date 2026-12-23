package com.coda.mobileui.ui

import android.app.Activity
import android.os.SystemClock
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.coda.mobileui.core.AppLog
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 备份 / 导入的进度卡片（#1107，Compose 实现）。
 *
 * 导出与导入原先只在开始时弹一句「导出」「导入」，几百 MB 的包要跑几分钟，
 * 期间界面没有任何变化——用户以为卡死，然后强杀应用，正好杀掉一个写到一半的包。
 *
 * ## 为什么不是 Toast 或 Snackbar
 *
 * 这两者都会自己消失，也放不下「当前条目 + 第几条/共几条 + 已处理字节」。
 * 这里用半屏卡片 + 确定态进度条，并把当前条目名单独一行原地更新：
 * 条目一秒变几十次，逐条 append 会把有用的信息立刻挤出可视区。
 *
 * ## 线程
 *
 * [log] / [progress] / [indeterminate] / [dismiss] 都自己切回 UI 线程，调用方在
 * 后台线程直接调即可——备份线程每秒回调十几次，让每个调用点自己 runOnUiThread
 * 迟早漏一个。
 *
 * [show] 是**例外**：它只能在主线程调用，而且是同步的。同步这点必须保留：
 * 调用方 show() 之后立刻起后台线程，第一帧回调就要求内容区已经建好。
 */
internal class BackupProgressSheet(
    private val activity: Activity,
    title: String,
    // 必须是 val：show() 是成员函数，普通构造参数在那里不可见。
    private val subtitle: String? = null,
) {
    private val log = BackupProgressState()
    private val sheet = ComposeCodaSheet(activity).title(title).compact()

    /** 「当前条目」那一行：原地更新，不追加。 */
    private var entry: String? by mutableStateOf(null)

    /** 是否已经关掉：迟到的回调不能再往一张已 dismiss 的卡片上写。 */
    @Volatile
    private var closed = false

    /**
     * 用户自己退出（返回键/下拉）。
     *
     * 与 [closed] 分开记：用户关掉卡片时作业还在后台跑，这不是「完成」。
     * 两者混成一个标志会让调用方无法区分「用户不想看了」和「已经结束」。
     */
    @Volatile
    var dismissedByUser: Boolean = false
        private set

    /** 上一次刷新的时间与百分比，用于节流（后台可能每秒回调上百次）。 */
    private var lastAt = 0L
    private var lastPercent = -1

    /**
     * 后台侧的预判状态：`ui {}` 里那次节流判断要先把 runnable 排进主线程队列才生效，
     * 而 rootfs 上小文件极多时一秒可能排进上百个「注定被丢掉」的 runnable，
     * 把主线程消息队列灌满、拖慢同队列里的其他 UI 消息。这里先在调用线程做一次
     * 同样口径的轻量判断，不过关就连队都不排。用原子量而不是锁：
     * 热路径上不能有锁竞争。
     */
    private val gateAt = AtomicLong(0L)
    private val gatePercent = AtomicInteger(-1)

    /**
     * 「阶段代号」：每次 [indeterminate] 复位节流闸时自增。
     *
     * 后台 [progress] 通过闸门后只把 runnable 排进主线程队列；如果随后
     * [indeterminate] 在另一个线程复位了闸门，这个已排队的 runnable 仍会在
     * 不确定态之后执行，把旧的确定态进度画回去。progress 记住通过闸门时的
     * 代号，UI 块里代号变了就丢弃。
     */
    private val gateEpoch = AtomicInteger(0)

    /** 节流规则（后台闸门与 UI 块共用同一份定义）：跨整百分点必过，否则看 120ms 窗口。 */
    private fun passThrottle(
        percent: Int,
        lastPercent: Int,
        lastAt: Long,
        now: Long,
    ): Boolean = percent != lastPercent || now - lastAt >= THROTTLE_MS

    fun show(): BackupProgressSheet {
        // show() 是唯一必须主线程、且同步的函数（见类注释）：后台线程调用会在
        // 主线程之外建视图，崩在卡片里且难以归因，这里把契约做成自检。
        check(android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) { "show() 必须在主线程调用" }
        sheet
            .content {
                subtitle?.let {
                    SettingsSheetText(
                        text = it,
                        modifier = Modifier.padding(bottom = 8.dp),
                    )
                }
                BackupProgressBody(log, entry)
            }
            // 没有按钮：这一页是过程态，结束后由调用方关掉并给出结果。
            // 但必须能返回键关闭——卡住时用户至少要能退出这张卡片。
            .onDismiss {
                // 只有「非调用方主动 dismiss」才算用户退出：dismiss() 会先把
                // closed 置位，那条路径不该被记成用户关掉的。
                if (!closed) dismissedByUser = true
                closed = true
            }.show()
        return this
    }

    /** 追加一行日志（阶段切换、回滚点结果等）。 */
    fun log(
        text: String,
        emphasis: Boolean = false,
    ) {
        ui {
            if (closed) return@ui
            log.append(text, emphasis)
        }
    }

    /** 更新进度；[detail] 是当前条目的可读描述。 */
    fun progress(
        fraction: Float,
        detail: String? = null,
    ) {
        // 卡片已关掉（用户退出或调用方 dismiss）就别再排 runnable 了：多分钟的后台
        // 作业仍会持续回调，每个都走一遍闸门+格式化+主线程消息队列纯属浪费。
        if (closed) return
        // 后台预判（与下面 ui 块共用 passThrottle：跨整百分点必过，否则看 120ms 窗口）。
        val percent = (fraction.coerceIn(0f, 1f) * 100).toInt()
        val now = SystemClock.uptimeMillis()
        // 代号在过闸之前取：若 indeterminate() 在这之后复位阶段，这里记住的是旧代号，
        // UI 块里对不上就会自弃；若它在这之前发生，闸门已复位，本次按新阶段正常通过。
        val epoch = gateEpoch.get()
        // 闸门是 get→判→set 的非原子序列：每个作业只有一条工作线程串行调用
        // progress()，没有并发写者。若将来允许多条线程同时回调，需改成
        // compareAndSet 循环或加锁。
        if (!passThrottle(percent, gatePercent.get(), gateAt.get(), now)) return
        gatePercent.set(percent)
        gateAt.set(now)
        ui {
            if (closed) return@ui
            // 通过闸门后若 indeterminate() 已复位阶段（代号变了），这条是旧阶段的
            // 残旧 runnable：丢掉，别把确定态进度画回不确定态之上。
            if (epoch != gateEpoch.get()) return@ui
            // 节流：跨整百分点或间隔超过 120ms 才刷新，和核心侧的节流同量级。
            // 百分比变化必须无条件通过：回滚点建完是 100%，紧接着的导入从 0 开始，
            // 只按时间窗口判会把新阶段的前几次回调全丢掉，条目行停在旧文字上。
            // 必须用单调钟：System.currentTimeMillis 会被 NTP/手动改时间往回拨，
            // 那时 now - lastAt 变负，整段回调都会被判成「没到时间」而丢掉，
            // 进度条与条目行一直冻着，直到墙钟追上来。
            val uiNow = SystemClock.uptimeMillis()
            if (!passThrottle(percent, lastPercent, lastAt, uiNow)) return@ui
            lastAt = uiNow
            lastPercent = percent
            log.progress(fraction)
            detail?.let { entry = it }
        }
    }

    /** 总量未知：退回不确定态，并说明为什么没有百分比。 */
    fun indeterminate(detail: String? = null) {
        // 在调用线程同步复位闸门与阶段代号，不能只靠 ui{} 里那次：progress 的
        // runnable 可能已经排进主线程队列，等 ui{} 跑起来时它可能先/后插进来，
        // 把确定态进度画在不确定态之上。代号一变，那些残旧 runnable 会在 UI 块里自弃。
        gateEpoch.incrementAndGet()
        gatePercent.set(-1)
        gateAt.set(0L)
        ui {
            if (closed) return@ui
            log.indeterminate()
            // 形态切换时清掉节流状态：lastPercent 还停在上一个确定阶段的值，
            // 新阶段的回调会被窗口判成「没变化」而整段丢掉。
            lastPercent = -1
            lastAt = 0L
            detail?.let { entry = it }
        }
    }

    /** 收尾：停掉进度条并关掉卡片。 */
    fun dismiss() {
        ui {
            // 用户已经自己关掉时不能再 return：进度条还在树上、sheet 还占着
            // dismissed 状态，必须把 closed/finish 收干净。重复调用是幂等的。
            closed = true
            // 调用方主动关闭不算用户退出，显式覆盖：不能只靠 onDismiss 的触发
            // 顺序来推断用户意图——用户刚关掉卡片与这里的 dismiss 可能交错。
            dismissedByUser = false
            // 吞掉也要留痕：这两步失败的表现是「进度卡片关不掉」，
            // 不留日志就只能靠复现去猜。
            runCatching { log.finish() }
                .onFailure { AppLog.w("BackupProgressSheet", "停进度条失败：${it.message}") }
            runCatching { sheet.dismiss() }
                .onFailure { AppLog.w("BackupProgressSheet", "关卡片失败：${it.message}") }
        }
    }

    /**
     * 切回 UI 线程执行。
     *
     * Activity 已销毁时整体跳过（视图树随之丢弃，再动它会崩）。
     * **注意**：跳过时不会执行 [block]，所以 `dismiss()` 走这条路时 `closed` 保持
     * 原值——好在视图树已销毁，状态无人再读。急着改这里前先确认调用方是否依赖
     * 销毁后的 `closed`/`dismissedByUser` 语义。
     */
    private fun ui(block: () -> Unit) {
        if (activity.isFinishing || activity.isDestroyed) return
        activity.runOnUiThread { if (!activity.isFinishing && !activity.isDestroyed) block() }
    }

    private companion object {
        /** 节流时间窗口（与核心侧的节流同量级）。 */
        const val THROTTLE_MS = 120L
    }
}

/**
 * 进度卡片的正文：确定/不确定进度条 + 日志行 + 当前条目行。
 *
 * 不用 [ProgressLog]：它自带 `verticalScroll`，而 `ComposeCodaSheet` 的内容区
 * 已经在一个 `verticalScroll` 的 Column 里——同轴嵌套滚动会因父级给子级无限
 * 最大高度而崩（Compose 的 infinity maximum height 检查）。卡片自身的滚动
 * 由 `ComposeCodaSheet` 提供，这里只负责内容。
 */
@Suppress("FunctionName")
@Composable
private fun BackupProgressBody(
    state: BackupProgressState,
    entry: String?,
) {
    val scheme = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth()) {
        if (state.running) {
            val fraction = state.fraction
            if (fraction != null) {
                LinearProgressIndicator(
                    progress = { fraction },
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(bottom = 10.dp),
                    color = scheme.primary,
                    trackColor = scheme.surfaceVariant,
                    strokeCap = StrokeCap.Butt,
                    gapSize = 0.dp,
                )
            } else {
                LinearProgressIndicator(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(bottom = 10.dp),
                    color = scheme.primary,
                    trackColor = scheme.surfaceVariant,
                    strokeCap = StrokeCap.Butt,
                    gapSize = 0.dp,
                )
            }
        }
        state.lines.forEach { line ->
            Text(
                text = line.text,
                color = if (line.emphasis) scheme.primary else scheme.onSurfaceVariant,
                fontSize = 12.sp,
                lineHeight = 13.8.sp,
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .padding(vertical = 2.dp),
            )
        }
        entry?.let {
            SettingsSheetText(
                text = it,
                fontSize = 12.sp,
                modifier = Modifier.padding(top = 6.dp),
            )
        }
    }
}

/** 进度日志的一行（本卡片私有，不依赖 `ui/CodaWidgets.kt` 的 `ProgressLogLine`）。 */
private data class BackupProgressLine(
    val text: String,
    val emphasis: Boolean,
)

/**
 * 进度卡片自己的状态（#1107）。
 *
 * 不放进 `ui/CodaWidgets.kt` 的 `ProgressLogState`：那个类型归 #1138（Compose 迁移）
 * 唯一所有，两边同时改同一个类会在后续同步时互相覆盖。这里只需要「行 + 确定/不确定
 * 进度」，独立一份即可，也顺带避免对 `ProgressLog` 的滚动行为产生耦合。
 */
private class BackupProgressState {
    private val backing = mutableStateListOf<BackupProgressLine>()

    val lines: List<BackupProgressLine> get() = backing

    /** 是否还在展示进度条；[finish] 后为 false。 */
    var running: Boolean by mutableStateOf(true)
        private set

    /** 确定态进度（0f..1f）；null 表示不确定态。 */
    var fraction: Float? by mutableStateOf(null)
        private set

    /** 追加一行；空串/全空白忽略。超出 [MAX_LINES] 时从头部删。 */
    fun append(
        text: String,
        emphasis: Boolean = false,
    ) {
        if (text.isBlank()) return
        backing.add(BackupProgressLine(text, emphasis))
        while (backing.size > MAX_LINES) backing.removeAt(0)
    }

    /** 过程结束：停掉进度条并移除它，只留日志。 */
    fun finish() {
        running = false
    }

    /** 切成确定进度并更新（钳制到 0..1）。总量未知时用 [indeterminate]。 */
    fun progress(fraction: Float) {
        this.fraction = fraction.coerceIn(0f, 1f)
    }

    /** 退回不确定态：总量未知时用，不能拿一个不动的 0% 冒充「有进度」。 */
    fun indeterminate() {
        fraction = null
    }

    /** 清除全部日志并恢复进度条（复用同一个 state 开始新一轮时用）。 */
    fun reset() {
        backing.clear()
        fraction = null
        running = true
    }

    companion object {
        /** 保留的最大行数。再多也不会让视图无限长。 */
        const val MAX_LINES: Int = 80
    }
}
