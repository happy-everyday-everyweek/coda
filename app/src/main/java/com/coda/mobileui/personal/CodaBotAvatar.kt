package com.coda.mobileui.personal

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.net.Uri
import android.util.AttributeSet
import androidx.appcompat.widget.AppCompatImageView
import com.coda.mobileui.core.AppLog
import com.coda.mobileui.core.PetSkin
import com.coda.mobileui.core.PetSkins
import com.coda.mobileui.core.PetSkinsThreadPolicy
import com.google.android.material.color.MaterialColors

private const val TAG = "CodaBotAvatar"

/** 没有图片时使用 Coda 的圆角图形，聊天页顶部不展示此控件。 */
class CodaBotAvatar @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : AppCompatImageView(context, attrs) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var skin: PetSkin? = null

    /**
     * 预解析好的一格：位置与颜色都算完，onDraw 只负责画矩形。
     *
     * 旧实现每帧都重建网格、给每个单元格 new 一个 String 再 Color.parseColor，
     * 分配量与单元格数成正比（#141）。
     */
    private class Cell(
        val x: Int,
        val y: Int,
        val color: Int,
    )

    private var cells: List<Cell> = emptyList()
    private var gridW = 0
    private var gridH = 0

    /** 主题色只查一次；缺该属性时 MaterialColors 会抛，兜底不崩。 */
    private val background: Int by lazy {
        runCatching {
            MaterialColors.getColor(this, com.google.android.material.R.attr.colorPrimaryContainer)
        }.getOrElse {
            // 不能退回硬编码浅灰（OCR low #832）：暗色主题下会闪一块亮底。
            // 退回窗口底色，两种主题下都与周围一致；再取不到就透明。
            runCatching { MaterialColors.getColor(this, android.R.attr.colorBackground) }.getOrDefault(0)
        }
    }

    /** 圆角半径（dp）：与设计里 36–40dp 头像的观感一致。 */
    private val cornerRadiusPx: Float get() = 12f * resources.displayMetrics.density

    /** 布局未完成（width 仍为 0）时的兜底解码目标（dp）：与 36dp 头像一致。 */
    private val fallbackTargetPx: Int get() = (36 * resources.displayMetrics.density).toInt()

    /** 最近一次请求的头像 uri：布局/旋转拿到真实尺寸后按新目标重新解码用。 */
    private var avatarUri: Uri? = null

    /** 上一次解码实际采用的目标尺寸；onSizeChanged 里与当前目标比较。 */
    private var decodedTarget = 0

    /**
     * 解码请求令牌：发出新请求即自增，旧请求的结果回来时直接丢弃。
     *
     * 主线程写、解码线程读（任务开头的跳过检查），必须 @Volatile 才能保证读到新值，
     * 否则过期任务仍会白跑两次磁盘读加整图解码（OCR #954）。
     */
    @Volatile
    private var decodeToken = 0

    /**
     * 皮肤请求令牌：每次 load 自增，只有最新一次的结果会被应用（OCR #922 high）。
     *
     * 与 [decodeToken] 同理但独立：皮肤走 PetSkins 的 Bg 队列，头像走解码线程，
     * 两条路径互不相关，不能共用一个令牌。后台解析可能乱序完成，
     * 没有这个令牌时快速切换 profile 会让旧皮肤盖掉新皮肤。
     */
    private var skinToken = 0

    private companion object {
        /**
         * 解码专用后台线程：进程内共享一条，串行执行。
         *
         * 之前每次请求起一条裸 Thread：快速换头像/旋转时会同时跑多个解码器，
         * 每个都做两次磁盘读加整图解码；且线程与 lambda 都持着视图强引用，
         * 视图 detach 后在途解码照样跑完、Bitmap 无人回收。
         * 必须挂在 companion（进程级单例）上：CodaBotPage 每次打开页面都新建
         * 头像视图，实例级线程池会随页面反复打开不断泄漏常驻线程。
         * 单线程串行天然限流；任务开头的令牌复查让被新请求顶掉的旧请求直接跳过解码。
         */
        private val decodeExecutor: java.util.concurrent.ExecutorService =
            java.util.concurrent.Executors.newSingleThreadExecutor { r ->
                Thread(r, "coda-avatar-decode").apply {
                    isDaemon = true
                    priority = Thread.MIN_PRIORITY
                }
            }
    }

    init {
        // OCR low #139/#140：clipToOutline 单用不会产生圆角——默认轮廓从 background
        // 推导，本控件没有 background。显式给圆角矩形轮廓，图片与像素网格一起被裁。
        clipToOutline = true
        outlineProvider =
            object : android.view.ViewOutlineProvider() {
                override fun getOutline(
                    view: android.view.View,
                    outline: android.graphics.Outline,
                ) {
                    outline.setRoundRect(0, 0, view.width, view.height, cornerRadiusPx)
                }
            }
        scaleType = ScaleType.CENTER_CROP
    }

    override fun onSizeChanged(
        w: Int,
        h: Int,
        oldw: Int,
        oldh: Int,
    ) {
        super.onSizeChanged(w, h, oldw, oldh)
        // 轮廓依赖宽高：尺寸变化后必须刷新，否则首帧/旋转后圆角过期。
        invalidateOutline()
        // load() 常在首次布局前调用，那时 width 还是 0，只能按 36dp 兜底尺寸解码，
        // 之后头像会一直糊。布局或旋转给出真实尺寸后，按新目标重新解码一次。
        val uri = avatarUri ?: return
        val target = (if (w > 0) w else fallbackTargetPx).coerceAtLeast(1)
        if (target == decodedTarget) return
        loadScaled(uri)
    }

    fun load(profile: CodaBotProfile) {
        // 皮肤解析要读皮肤目录（#922）：放后台做，结果回到主线程再换。
        // 期间沿用当前皮肤/图片，不闪空白。
        val appContext = context.applicationContext
        // 令牌在主线程自增、在回调（也回到主线程）里比对，无需 volatile。
        val token = ++skinToken
        PetSkins.resolveCooperatively(appContext, profile.avatarSkinId, isCancelled = { token != skinToken }) { next ->
            // 迟到的旧请求直接丢弃：只有最新一次 load 的皮肤能落到视图上（OCR #922）。
            // 占位皮肤（空调色板）不覆盖已渲染的真实形象：队列饱和/解析失败时
            // prepareCells(placeholder) 会得到零个格子，头像肉眼可见地变成纯底色，
            // 与上面「期间沿用当前皮肤，不闪空白」的承诺相悖。
            // 不按 isAttachedToWindow 过滤（OCR #922 high）：CodaBotPage 在 addView 之前
            // 就调用 load()，过滤掉会让首帧永远拿不到皮肤；写字段是幂等的，挂载后照常显示。
            val canApply = token == skinToken && skin !== next
            if (canApply && PetSkinsThreadPolicy.shouldApply(skin, next)) {
                skin = next
                prepareCells(next)
                invalidate()
            }
        }
        if (profile.avatarUri.isNotEmpty()) {
            // OCR low #33：直接 setImageURI 会把整张大图解码进控件，相册原图动辄
            // 几十 MB，足以 OOM。先读边界按控件尺寸算采样率再解码。
            // Uri.parse 是宽松解析器，从不抛异常——原来那条 onFailure 实际是死代码。
            // 显式校验 scheme 拒绝畸形输入（本地头像只有 content/file 两类来源，
            // 见 CodaBotStore.setAvatar），并复用空 uri 分支的同一套失效：
            // 只清 drawable 会让在途的旧解码把图贴回来，onSizeChanged 还会按
            // 旧 avatarUri 重解一次，失效的头像反复出现。
            val parsed = runCatching { Uri.parse(profile.avatarUri) }.getOrNull()
            if (parsed != null && parsed.scheme != null) {
                loadScaled(parsed)
            } else {
                AppLog.w(TAG, "头像 uri 解析失败 uri=${profile.avatarUri}")
                avatarUri = null
                decodeToken++
                setImageDrawable(null)
            }
        } else {
            // 令牌加一：让仍在途的旧解码结果作废，避免清空后旧图又被贴回来。
            avatarUri = null
            decodeToken++
            setImageDrawable(null)
        }
        invalidate()
    }

    private fun loadScaled(uri: Uri) {
        avatarUri = uri
        // 每次请求发新令牌：解码在后台线程，回来时令牌已过期就丢弃，
        // 避免慢的旧图覆盖快的新图（或已清空的头像）。
        val token = ++decodeToken
        val target = (if (width > 0) width else fallbackTargetPx).coerceAtLeast(1)
        decodedTarget = target
        val resolver = context.contentResolver
        // 两次 openInputStream 加完整解码都是磁盘 IO + 大图解码，放在主线程
        // 会卡顿甚至 ANR，挪到共享解码线程，结果通过 post 回到主线程再贴。
        decodeExecutor.execute {
            // 开工前复查令牌：排队期间又来了新请求（或清空）的话，
            // 这个任务直接跳过，不再做两次磁盘读加整图解码。
            if (token != decodeToken) return@execute
            val result = runCatching { decodeScaled(resolver, uri, target) }
            post {
                if (token != decodeToken) return@post
                result
                    .onSuccess { bmp ->
                        if (bmp != null) {
                            setImageBitmap(bmp)
                        } else {
                            // 流打不开或数据损坏：不静默吞掉，留一条诊断痕迹。
                            AppLog.w(TAG, "头像解码返回空 uri=$uri")
                            setImageDrawable(null)
                            // 这次目标尺寸并没有真正解出图：清掉记录，下一次同尺寸的
                            // onSizeChanged 才有机会重试（OCR #955）。
                            decodedTarget = 0
                        }
                    }.onFailure {
                        // 权限被收回、文件被删、图损坏……都记一条，否则头像
                        // 消失时无从排查。
                        AppLog.w(TAG, "头像加载失败 uri=$uri: ${it.message}")
                        setImageDrawable(null)
                        decodedTarget = 0
                    }
            }
        }
    }

    /** 后台线程上按 [target] 解码：先读边界算采样率，再真正解码一次。 */
    private fun decodeScaled(
        resolver: ContentResolver,
        uri: Uri,
        target: Int,
    ): Bitmap? {
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val boundsRead =
            runCatching {
                resolver.openInputStream(uri)?.use { android.graphics.BitmapFactory.decodeStream(it, null, bounds) }
            }.isSuccess
        // 边界读不出来（流打不开/权限被收回）或本身不是有效图片时直接放弃：
        // 否则 maxSide = -1、采样恒为 1，第二次解码会按原尺寸整图解码——
        // 正是这个方法要防的 OOM。
        if (!boundsRead || bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        // 采样率改为按总像素预算算：原先只按最长边算，极端宽高比两头都照顾不到——
        // 30000x200 按 200px 目标算出 sample=128，解出来只剩 234x1~2，
        // CENTER_CROP 把 1~2 行源像素放大成整块糊图；而 30000x30000 这类
        // 超大图又会整图解码（正是想防的 OOM）。
        // 现在只要「宽高各降一半后总像素仍在预算内」就继续加倍采样，直到落到
        // 预算内为止：预算取目标的 16 倍面积（约 750KB 位图），选出来的是
        // 内存允许下最大的短边分辨率，两个方向都不会被压没。
        // 全程用 Long：宽高乘积在超大图（30000x30000）下会溢出 Int。
        val w = bounds.outWidth.toLong()
        val h = bounds.outHeight.toLong()
        val targetLong = target.toLong()
        val pixelBudget = targetLong * targetLong * 16
        var sample = 1
        var sampleLong = 1L
        while (w / (sampleLong * 2) * (h / (sampleLong * 2)) > pixelBudget) {
            sample *= 2
            sampleLong *= 2
        }
        val opts = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
        return resolver.openInputStream(uri)?.use { android.graphics.BitmapFactory.decodeStream(it, null, opts) }
    }

    /** 换皮肤时一次性解析网格与颜色，之后每帧零分配。 */
    private fun prepareCells(current: PetSkin) {
        val grid = current.gridOf("base")
        if (grid == null) {
            cells = emptyList()
            gridW = 0
            gridH = 0
            return
        }
        gridW = grid.width
        gridH = grid.height
        val out = ArrayList<Cell>(grid.width * grid.height)
        for (y in 0 until grid.height) {
            for (x in 0 until grid.width) {
                val ch = grid.charAt(grid.minX + x, grid.minY + y) ?: continue
                val hex = current.palette[ch.toString()] ?: continue
                out += Cell(x, y, current.resolveColor(hex, dim = false))
            }
        }
        cells = out
    }

    override fun onDraw(canvas: Canvas) {
        if (drawable != null) {
            super.onDraw(canvas)
            return
        }
        canvas.drawColor(background)
        if (cells.isEmpty() || gridW <= 0 || gridH <= 0) return
        val cell = minOf(width.toFloat() / gridW, height.toFloat() / gridH)
        val left = (width - gridW * cell) / 2f
        val top = (height - gridH * cell) / 2f
        paint.style = Paint.Style.FILL
        // 按下标遍历而不是 for-in（OCR low #832）：List 的 for-in 每帧都会建一个
        // Iterator，与这个视图「每帧零分配」的目标冲突。
        for (i in 0 until cells.size) {
            val c = cells[i]
            paint.color = c.color
            canvas.drawRect(left + c.x * cell, top + c.y * cell, left + (c.x + 1) * cell, top + (c.y + 1) * cell, paint)
        }
    }
}
