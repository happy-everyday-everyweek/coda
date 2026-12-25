package com.coda.mobileui.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.coda.mobileui.personal.CodaBotProfile
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 自定义控件 Compose 迁移（#1136）的冒烟测试。
 *
 * 两层：
 * - 纯逻辑（JVM 可直接跑）：点阵脉冲的相位/缓动、发送模式拖动映射、强度滑杆的 x→档位、
 *   热力图解析与描述、Markdown 样式片段、进度日志 append/updateLastLine/finish 语义；
 * - Robolectric 渲染（NATIVE 图形）：把组件真的画成位图，确认没有崩、且确有像素落下。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "zh-rCN-w393dp-h873dp-notnight-440dpi")
class CodaWidgetsTest {
    // ------------------------------------------------------------ 纯逻辑

    @Test
    fun latticeTimingMatchesLegacyCurve() {
        // 关键帧：0/100% IDLE、18/42% peak、62% 回到 IDLE（与旧 LatticeLoaderView 一致）。
        assertEquals(LatticeTiming.IDLE, latticePulse(0f), 0.001f)
        assertEquals(1f, latticePulse(0.18f), 0.001f)
        assertEquals(1f, latticePulse(0.42f), 0.001f)
        assertEquals(LatticeTiming.IDLE, latticePulse(0.62f), 0.001f)
        assertEquals(LatticeTiming.IDLE, latticePulse(0.99f), 0.001f)
        // 单格错相 108ms、全程 864ms：第 0 格在 0ms 是 IDLE，108ms 之后第 1 格开始动。
        assertEquals(LatticeTiming.IDLE, latticeCellAlpha(0L, 0), 0.001f)
        assertEquals(LatticeTiming.IDLE, latticeCellAlpha(107L, 1), 0.001f)
        assertTrue("错相后应进入脉冲", latticeCellAlpha(300L, 0) > LatticeTiming.IDLE)
        // 洞（-1）不参与动画：调用方按 IDLE*0.47 画。
        assertEquals(0f, latticeEase(0f), 0.01f)
        assertEquals(1f, latticeEase(1f), 0.01f)
    }

    @Test
    fun sendModeDragMapsToModes() {
        // 向上移动（deltaY 为负）选上一项；半行以内不切档。
        assertEquals(1, sendModeSelectionForDrag(1, 0f, 58f))
        assertEquals(0, sendModeSelectionForDrag(1, -58f, 58f))
        assertEquals(2, sendModeSelectionForDrag(1, 58f, 58f))
        assertEquals("越界夹到最后一档", 2, sendModeSelectionForDrag(2, 580f, 58f))
        assertEquals("越界夹到第一档", 0, sendModeSelectionForDrag(0, -580f, 58f))
        // 回到按下点附近＝取消态：半个行距内。
        assertTrue(sendModeIsCancelling(0f, 58f))
        assertTrue(sendModeIsCancelling(28f, 58f))
        assertFalse(sendModeIsCancelling(30f, 58f))
        // rowStep 非法（0/负）时不崩：取消态成立、映射保持基准项。
        assertTrue(sendModeIsCancelling(0f, 0f))
        assertEquals(1, sendModeSelectionForDrag(1, 10f, 0f))
    }

    @Test
    fun sendModeStateKeepsSelectionAndCancelFlag() {
        val state = SendModeState()
        assertEquals("默认选中 Build", 1, state.selectedIndex)
        assertFalse(state.visible)
        state.show()
        assertTrue(state.visible)
        state.beginDrag()
        state.updateDrag(-58f, 58f)
        assertEquals(0, state.selectedIndex)
        assertFalse(state.isCancelling)
        // 回到起点：进入取消态并回到基准项。
        state.updateDrag(4f, 58f)
        assertTrue(state.isCancelling)
        assertEquals("取消态回到基准项", 1, state.selectedIndex)
        // 松手：取消态清掉。
        state.endDrag()
        assertFalse(state.isCancelling)
        state.hide()
        assertFalse(state.visible)
    }

    @Test
    fun strengthSliderMapsXToLevels() {
        assertEquals(0, strengthLevelAtX(0f, 0f, 100f))
        assertEquals(0, strengthLevelAtX(12f, 0f, 100f))
        assertEquals(2, strengthLevelAtX(50f, 0f, 100f))
        assertEquals(4, strengthLevelAtX(100f, 0f, 100f))
        assertEquals(4, strengthLevelAtX(999f, 0f, 100f))
        assertEquals("宽度非法时不崩", 0, strengthLevelAtX(10f, 10f, 10f))
        assertEquals(
            "档位名与旧 StrengthSliderView.LEVELS 一致",
            listOf("轻度", "中", "高", "极高", "Max"),
            StrengthSliderView.LEVELS,
        )
        assertEquals(
            "模式名与旧 SendModeView.MODES 一致",
            listOf("Yolo", "Build", "Chat"),
            SendModeView.MODES.toList(),
        )
        assertEquals(
            "状态集合与旧 StatusMarkView.STATUS_VALUES 一致",
            setOf("pending", "running", "done", "failed", "cancelled"),
            StatusMark.STATUS_VALUES,
        )
    }

    @Test
    fun heatmapParsesWeeksAndFallsBackToDaily() {
        val root =
            JSONObject(
                """
                {"heatmap":{"weeks":[
                  {"days":[{"level":2,"totalTokens":1200,"turnCount":3,"date":"2026-01-04"}]},
                  {"days":null}
                ]}}
                """.trimIndent(),
            )
        val weeks = usageHeatmapWeeks(root)
        assertEquals(2, weeks.size)
        assertEquals("短周补空位到 7", 7, weeks[0].size)
        assertEquals(2, weeks[0][0]?.level)
        assertEquals(1200L, weeks[0][0]?.tokens)
        assertTrue("缺失的 days 整列补空", weeks[1].all { it == null })

        // 没有 heatmap 时从 dailyModelUsage 聚合（按日累加、按分位定级）。
        val daily =
            JSONObject(
                """
                {"dailyModelUsage":[
                  {"date":"2026-01-04","models":[{"totalTokens":10}]},
                  {"date":"2026-01-05","models":[{"totalTokens":900}]}
                ]}
                """.trimIndent(),
            )
        val fromDaily = usageHeatmapWeeks(daily)
        assertTrue("daily 数据应生成至少一列", fromDaily.isNotEmpty())
        assertTrue("应能找回 2026-01-05", fromDaily.flatten().any { it?.date == "2026-01-05" })
        // 统计区间之外的补位是 null，不是 level-0 的「无活动」。
        assertTrue(fromDaily.flatten().filterNotNull().all { it.date >= "2026-01-04" && it.date <= "2026-01-05" })
    }

    @Test
    fun heatmapFallbackFromDailyKeepsTurnCount() {
        // OCR #1136 attempt 4 medium：回退路径把 turns 硬编码为 0，与 heatmap 路径口径不一致。
        val daily =
            JSONObject(
                """
                {"dailyModelUsage":[
                  {"date":"2026-01-04","turnCount":3,"models":[{"totalTokens":10}]},
                  {"date":"2026-01-05","models":[{"totalTokens":900,"turnCount":4}]}
                ]}
                """.trimIndent(),
            )
        val cells = usageHeatmapWeeks(daily).flatten().filterNotNull()
        assertEquals("日级 turnCount 应累计", 3, cells.first { it.date == "2026-01-04" }.turns)
        assertEquals("日级缺失时用模型 turnCount 之和", 4, cells.first { it.date == "2026-01-05" }.turns)
    }

    @Test
    fun heatmapGridHeightIncludesTopPadding() {
        assertEquals("与旧 UsageHeatmapView.onMeasure 同口径", 126, HeatmapLayout.gridHeightDp())
    }

    @Test
    fun heatmapDescribeMatchesLegacyText() {
        assertEquals(null, usageHeatmapDescribe(null))
        assertEquals(
            "2026-01-05 · 无活动",
            usageHeatmapDescribe(
                com.coda.mobileui.UsageHeatmapView
                    .Cell(0, 0, 0, "2026-01-05"),
            ),
        )
        val cell =
            com.coda.mobileui.UsageHeatmapView
                .Cell(2, 1200, 3, "2026-01-05")
        val text = usageHeatmapDescribe(cell) ?: ""
        assertTrue(text.startsWith("2026-01-05 · "))
        assertTrue(text.contains("Token"))
        assertTrue(text.contains("3 回合"))
    }

    @Test
    fun markdownSpansKeepTextAndStyleMarkers() {
        val src = "**粗体** 与 `code` 和 [链接](https://example.com)"
        val spans = markdownSpans(src)
        assertTrue(spans.isNotEmpty())
        assertTrue("语法标记仍保留在文本里", src.contains("**"))
        // 粗体正文被标成 BOLD，两侧 ** 标成 MARK。
        val bold = spans.firstOrNull { it.kind == MarkKind.BOLD }
        assertTrue(bold != null && src.substring(bold.start, bold.end) == "粗体")
        val mono = spans.firstOrNull { it.kind == MarkKind.MONO }
        assertTrue(mono != null && src.substring(mono.start, mono.end) == "code")
        val link = spans.firstOrNull { it.kind == MarkKind.LINK }
        assertTrue(link != null && src.substring(link.start, link.end) == "链接")
        // 样式后的文本与输入逐字相同（不删标记）。
        val annotated =
            markdownAnnotated(
                src,
                renderEnabled = true,
                baseStyle =
                    androidx.compose.ui.text
                        .TextStyle(),
            )
        assertEquals(src, annotated.text)
        // renderEnabled=false 时退化成纯文本（无样式）。
        val plain =
            markdownAnnotated(
                src,
                renderEnabled = false,
                baseStyle =
                    androidx.compose.ui.text
                        .TextStyle(),
            )
        assertEquals(src, plain.text)
        assertEquals(0, plain.spanStyles.size)
    }

    @Test
    fun markdownIgnoresSnakeCaseAndEscapes() {
        // snake_case_name 不应被斜体吞掉中段（旧实现 OCR medium 的修正）。
        assertTrue(markdownSpans("snake_case_name").none { it.kind == MarkKind.ITALIC })
        // 前面带反斜杠的符号是转义字面量。
        assertTrue(markdownSpans("\\*not italic\\*").none { it.kind == MarkKind.ITALIC })
        // 行内代码里的 ** 不当粗体。
        assertTrue(markdownSpans("`**not bold**`").none { it.kind == MarkKind.BOLD })
    }

    @Test
    fun progressLogStateKeepsSemantics() {
        val state = ProgressLogState()
        assertTrue(state.running)
        state.append("第一步")
        state.append("   ")
        assertEquals("空白行忽略", 1, state.lines.size)
        state.append("结果", emphasis = true)
        assertEquals(2, state.lines.size)
        assertTrue(state.lines.last().emphasis)
        // 原地更新最后一行：不新增行、保留 emphasis。
        state.updateLastLine("下载中 50%")
        assertEquals(2, state.lines.size)
        assertEquals("下载中 50%", state.lines.last().text)
        assertTrue(state.lines.last().emphasis)
        // 没有行时 updateLastLine 自动追加一行。
        val empty = ProgressLogState()
        empty.updateLastLine("第一行")
        assertEquals(1, empty.lines.size)
        // finish 只停进度条。
        state.finish()
        assertFalse(state.running)
        assertEquals(2, state.lines.size)
        // 超过上限从头部删、保留尾部。
        val many = ProgressLogState()
        repeat(ProgressLogState.MAX_LINES + 10) { many.append("行 $it") }
        assertEquals(ProgressLogState.MAX_LINES, many.lines.size)
        assertEquals("行 10", many.lines.first().text)
        assertEquals("行 ${ProgressLogState.MAX_LINES + 9}", many.lines.last().text)
    }

    // ------------------------------------------------------------ Robolectric 渲染冒烟

    private fun renderBlock(block: @androidx.compose.runtime.Composable () -> Unit): Int {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        activity.setContent {
            CodaTheme {
                Surface(color = MaterialTheme.colorScheme.background) {
                    Column(Modifier.fillMaxWidth().padding(16.dp)) { block() }
                }
            }
        }
        shadowOf(Looper.getMainLooper()).idle()
        val root = activity.window.decorView
        val w = 1080
        val h = 1600
        root.measure(
            View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY),
        )
        root.layout(0, 0, w, h)
        shadowOf(Looper.getMainLooper()).idle()
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(0xFFFFFFFF.toInt())
        root.draw(Canvas(bmp))
        var ink = 0
        val pixels = IntArray(w * h)
        bmp.getPixels(pixels, 0, w, 0, 0, w, h)
        for (p in pixels) {
            if (p != 0xFFFFFFFF.toInt() && (p ushr 24) != 0) ink++
        }
        controller.pause().stop().destroy()
        return ink
    }

    /**
     * 渲染冒烟：只能放「静止态」的组件。
     *
     * Robolectric（PAUSED Looper）下 `shadowOf(looper).idle()` 会把 Compose 的帧回调一直跑下去，
     * 任何无限动画（LatticeLoader 的时钟、StatusMark 的旋转弧、ProgressLog 的
     * LinearProgressIndicator 不确定条、StrengthSlider 的 Max 档星点）都会让 IDLE() 永不返回。
     * 所以这里用 animating=false、status=done、finish() 后的日志等静止形态验证绘制不崩、有像素。
     */
    @Test
    fun smallWidgetsRenderToBitmap() {
        val data =
            JSONObject(
                """
                {"heatmap":{"weeks":[{"days":[{"level":3,"totalTokens":1200,"turnCount":2,"date":"2026-01-04"}]}]}}
                """.trimIndent(),
            )
        val log =
            ProgressLogState().apply {
                append("开始下载", emphasis = true)
                append("下载中 50%")
                finish()
            }
        val ink =
            renderBlock {
                LatticeLoader(animating = false)
                StatusMark(status = "done")
                SendModeStrip(SendModeState())
                StrengthSlider(level = 0, onLevelChanged = {})
                PaletteSwatch(palette = null)
                UsageHeatmap(data = data)
                ProgressLog(state = log)
                CodaBotAvatar(profile = CodaBotProfile())
            }
        println("WIDGETS_SMOKE ink=$ink")
        assertTrue("组件没有画到任何像素", ink > 500)
    }
}
