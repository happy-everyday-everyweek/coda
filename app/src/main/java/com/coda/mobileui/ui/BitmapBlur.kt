package com.coda.mobileui.ui

/**
 * 位图模糊的纯逻辑：不引用任何 Android 类型，可在 JVM 单测里直接驱动。
 *
 * 抽出来的动机有两个。一是半屏卡片遮罩要用「背景快照 + 模糊」替掉半透明压黑
 * （#1105），降采样倍数、模糊半径、回落色都是会决定观感的常数，散在 View 代码里
 * 既测不到也容易改坏。二是长按发送模式的背景虚化早已在 MainActivity 手写过一份
 * 同样的盒式模糊，两处各写一遍，改一处漏一处就会让两种虚化看起来不一样，
 * 所以统一收口到这里。
 */
object BitmapBlur {
    /**
     * 快照降采样倍数。
     *
     * 模糊后的画面本来就是大色块，1/8 尺寸足够表达；内存只有全分辨率的 1/64，
     * 模糊运算量同样降到 1/64——全分辨率模糊又慢又没必要。
     */
    const val DOWNSAMPLE = 8

    /**
     * 模糊强度三档的盒式模糊半径（降采样后的像素），对应设置里的「轻 / 标准 / 强」。
     *
     * 标准档就是原先写死的 3；放大回全屏约等于 24px，接近系统毛玻璃。
     */
    val RADII: List<Int> = listOf(1, 3, 5)

    /** 默认档位（「标准」）的下标。 */
    const val DEFAULT_STRENGTH = 1

    /**
     * 把强度档位下标换成模糊半径；越界时钳到合法范围。
     *
     * 暴露成函数而不是让调用方直接取 `RADII[i]`，是因为调用方拿到的下标
     * 来自持久化设置或旧版本遗留值，越界数组访问会直接抛异常。
     */
    fun radiusFor(
        strength: Int,
        radii: List<Int> = RADII,
    ): Int {
        // 空列表不能 coerceIn：coerceIn 对空区间会抛 IllegalArgumentException。
        if (radii.isEmpty()) return 0
        return radii[strength.coerceIn(radii.indices)]
    }

    /**
     * 模糊不可用时的遮罩色：与改造前的 `0x88000000` 完全一致。
     *
     * 截图失败、内存不足、后台任务被丢弃都回落到这里——视觉与旧版一模一样，
     * 既不白屏也不跳变。
     */
    const val FALLBACK_DIM = 0x88000000.toInt()

    /**
     * 模糊可用时的遮罩色。
     *
     * 模糊本身已经承担了「压暗背景」的职责，底色必须退到很淡；
     * 留一点点暗度只是为了保证卡片边缘和浅色背景仍有对比。
     */
    const val BLUR_DIM = 0x33000000.toInt()

    /**
     * 降采样后的目标尺寸；宽高不合法时返回 null。
     *
     * 两维都至少 1 像素：极窄或极矮的窗口整除后会得到 0，
     * `Bitmap.createBitmap(0, …)` 会直接抛 IllegalArgumentException。
     */
    fun downsampleSize(
        width: Int,
        height: Int,
        factor: Int = DOWNSAMPLE,
    ): Pair<Int, Int>? {
        if (width <= 0 || height <= 0 || factor < 1) return null
        return (width / factor).coerceAtLeast(1) to (height / factor).coerceAtLeast(1)
    }

    /**
     * 三次盒式模糊近似高斯，不依赖任何图形库。
     *
     * 逐行/逐列滑动窗口累加，单趟复杂度与半径无关；三次横竖交替后边缘足够平滑。
     * 入参不被修改（内部先复制），调用方可以继续复用原数组。
     */
    fun boxBlur(
        pixels: IntArray,
        width: Int,
        height: Int,
        radius: Int,
    ): IntArray {
        // 尺寸与数组对不上时不做任何运算，原样返回副本：
        // 越界会让 getPixels/createBitmap 抛异常，模糊失败不该把卡片拖下水。
        if (width <= 0 || height <= 0 || width * height != pixels.size) return pixels.copyOf()
        if (radius < 1) return pixels.copyOf()
        // 两张缓冲交替读写：每趟从 src 读、写到 dst，趟结束交换角色。
        // 比「每趟 out.copyOf() 冻结快照」少 5 次整块拷贝。
        var src = pixels.copyOf()
        var dst = IntArray(pixels.size)

        fun pass(horizontal: Boolean) {
            // 读 src（本趟开始前的内容），写 dst，不读本趟刚写进去的值。
            val span = radius * 2 + 1
            val limit = if (horizontal) width else height
            val other = if (horizontal) height else width
            for (line in 0 until other) {
                var sumA = 0
                var sumR = 0
                var sumG = 0
                var sumB = 0
                for (i in -radius..radius) {
                    val idx = i.coerceIn(0, limit - 1)
                    val p = if (horizontal) src[line * width + idx] else src[idx * width + line]
                    sumA += (p ushr 24) and 0xFF
                    sumR += (p ushr 16) and 0xFF
                    sumG += (p ushr 8) and 0xFF
                    sumB += p and 0xFF
                }
                for (i in 0 until limit) {
                    val value =
                        ((sumA / span) shl 24) or ((sumR / span) shl 16) or
                            ((sumG / span) shl 8) or (sumB / span)
                    if (horizontal) dst[line * width + i] = value else dst[i * width + line] = value

                    val addIdx = (i + radius + 1).coerceAtMost(limit - 1)
                    val subIdx = (i - radius).coerceAtLeast(0)
                    val add = if (horizontal) src[line * width + addIdx] else src[addIdx * width + line]
                    val sub = if (horizontal) src[line * width + subIdx] else src[subIdx * width + line]
                    sumA += ((add ushr 24) and 0xFF) - ((sub ushr 24) and 0xFF)
                    sumR += ((add ushr 16) and 0xFF) - ((sub ushr 16) and 0xFF)
                    sumG += ((add ushr 8) and 0xFF) - ((sub ushr 8) and 0xFF)
                    sumB += (add and 0xFF) - (sub and 0xFF)
                }
            }
        }

        repeat(3) {
            pass(true)
            src = dst.also { dst = src } // 交换：写满的缓冲成为下一趟的输入
            pass(false)
            src = dst.also { dst = src }
        }
        return src
    }
}
