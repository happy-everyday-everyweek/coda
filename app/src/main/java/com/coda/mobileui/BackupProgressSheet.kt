package com.coda.mobileui

import android.app.Activity
import android.os.SystemClock
import android.widget.TextView
import com.coda.mobileui.core.AppLog

/**
 * 备份 / 导入的进度卡片（#1107）。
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
 * [show] 是**例外**：它建视图、挂到 decorView 并启动动画，只能在主线程调用，
 * 而且是同步的。同步这点必须保留：调用方 show() 之后立刻起后台线程，
 * 第一帧回调就要求内容区已经建好（`entryLine` 非空）。改成异步 post 反而会
 * 让最先几条进度落到一个还没建好的卡片上。
 */
internal class BackupProgressSheet(
    private val activity: Activity,
    title: String,
    // 必须是 val：show() 是成员函数，普通构造参数在那里不可见。
    private val subtitle: String? = null,
) {
    private val log = ProgressLogView(activity)
    private val sheet = CodaSheet(activity).title(title).compact()

    /** 「当前条目」那一行：原地更新，不追加。 */
    private var entryLine: TextView? = null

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
    private val gateAt =
        java.util.concurrent.atomic
            .AtomicLong(0L)
    private val gatePercent =
        java.util.concurrent.atomic
            .AtomicInteger(-1)

    fun show(): BackupProgressSheet {
        sheet
            .content { col ->
                subtitle?.let {
                    col.addView(
                        TextView(activity).apply {
                            text = it
                            textSize = 13f
                            setPadding(0, 0, 0, dp(8))
                        },
                    )
                }
                col.addView(log.view)
                entryLine =
                    TextView(activity).apply {
                        textSize = 12f
                        setPadding(0, dp(6), 0, 0)
                    }
                col.addView(entryLine)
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
        // 后台预判（口径与下面 ui 块里一致：跨整百分点必过，否则看 120ms 窗口）。
        val percent = (fraction.coerceIn(0f, 1f) * 100).toInt()
        val now = SystemClock.uptimeMillis()
        if (percent == gatePercent.get() && now - gateAt.get() < 120) return
        gatePercent.set(percent)
        gateAt.set(now)
        ui {
            if (closed) return@ui
            // 节流：跨整百分点或间隔超过 120ms 才刷新，和核心侧的节流同量级。
            // 百分比变化必须无条件通过：回滚点建完是 100%，紧接着的导入从 0 开始，
            // 只按时间窗口判会把新阶段的前几次回调全丢掉，条目行停在旧文字上。
            val percent = (fraction.coerceIn(0f, 1f) * 100).toInt()
            // 必须用单调钟：System.currentTimeMillis 会被 NTP/手动改时间往回拨，
            // 那时 now - lastAt 变负，整段回调都会被判成「没到时间」而丢掉，
            // 进度条与条目行一直冻着，直到墙钟追上来。
            val now = SystemClock.uptimeMillis()
            val changed = percent != lastPercent
            if (!changed && now - lastAt < 120) return@ui
            lastAt = now
            lastPercent = percent
            log.progress(fraction)
            detail?.let { entryLine?.text = it }
        }
    }

    /** 总量未知：退回不确定态，并说明为什么没有百分比。 */
    fun indeterminate(detail: String? = null) {
        ui {
            if (closed) return@ui
            log.indeterminate()
            // 形态切换时清掉节流状态：lastPercent 还停在上一个确定阶段的值，
            // 新阶段的回调会被窗口判成「没变化」而整段丢掉。
            lastPercent = -1
            lastAt = 0L
            // 后台预判闸同样要复位：gatePercent 停在旧确定阶段，新阶段开局
            // 若恰好同百分点，回调在排进主线程队列之前就被丢掉了。
            gatePercent.set(-1)
            gateAt.set(0L)
            detail?.let { entryLine?.text = it }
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

    private fun dp(v: Int): Int = (v * activity.resources.displayMetrics.density).toInt()
}
