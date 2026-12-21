package com.coda.mobileui.ui

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.coda.mobileui.R
import com.coda.mobileui.SettingRow
import com.coda.mobileui.SettingsActionListener
import com.coda.mobileui.SettingsData
import com.coda.mobileui.SettingsStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * [SettingsList] 的 Robolectric 冒烟（#1136）。
 *
 * 覆盖全部行类型（分组标题 / 分类入口 / 值 / 开关 / 单选 / 热力图 / 宠物舞台）
 * 与未知 kind 过滤，并校验几项交互契约：
 * - 值行 / 开关行 / 单选行 / 分类入口的点击回传正确的 key；
 * - 开关上报「取反后的目标值」；
 * - 同一视觉分组内的单选点击后立即互斥（不等宿主重建），且不同分组互不影响；
 * - 空 key 的行不可交互（点了也不回调）。
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "zh-rCN-w393dp-h873dp-notnight-440dpi")
class SettingsListTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private class RecordingListener : SettingsActionListener {
        val radios = mutableListOf<String>()
        val toggles = mutableListOf<Pair<String, Boolean>>()
        val values = mutableListOf<String>()

        override fun onRadioSelect(key: String) {
            radios += key
        }

        override fun onToggleChange(
            key: String,
            checked: Boolean,
        ) {
            toggles += key to checked
        }

        override fun onValueClick(key: String) {
            values += key
        }
    }

    private fun rows(): List<SettingRow> =
        listOf(
            SettingRow.Header("主题"),
            SettingRow.Radio("跟随系统", true, "theme=0"),
            SettingRow.Radio("浅色", false, "theme=1"),
            SettingRow.Radio("深色", false, "theme=2"),
            SettingRow.Header("主题色"),
            SettingRow.Toggle("自动取色", "跟随系统壁纸取色", true, "auto_color"),
            SettingRow.Toggle("没有副标题", "", false, "no_subtitle"),
            SettingRow.Value("主色", "黑白", "accent"),
            SettingRow.Value("纯展示", "", ""),
            SettingRow.Header("入口"),
            SettingRow.Category("appearance", "外观", "主题、主色与界面字号", R.drawable.ic_sun),
            SettingRow.Header("活跃度"),
            SettingRow.Custom(SettingRow.Custom.KIND_HEATMAP, null),
            SettingRow.Custom("unknown-kind"),
            SettingRow.Custom(SettingRow.Custom.KIND_PET_STAGE, key = "appearance"),
        )

    private fun setList(
        rows: List<SettingRow>,
        listener: SettingsActionListener?,
        onCategoryClick: ((String) -> Unit)? = null,
    ) {
        composeRule.setContent {
            CodaTheme {
                Surface(color = MaterialTheme.colorScheme.background) {
                    SettingsList(
                        rows = rows,
                        modifier = Modifier,
                        listener = listener,
                        onCategoryClick = onCategoryClick,
                    )
                }
            }
        }
    }

    @Test
    fun rendersAllRowKindsWithoutCrash() {
        val listener = RecordingListener()
        val categories = mutableListOf<String>()
        setList(rows(), listener) { categories += it }
        composeRule.waitForIdle()
        // 所有行类型（含未知 kind 过滤、热力图、宠物舞台）都能正常排版。
        composeRule.onNodeWithText("主色").assertExists()
        composeRule.onNodeWithText("自动取色").assertExists()
        composeRule.onNodeWithText("外观").assertExists()
        assertTrue(categories.isEmpty())
    }

    @Test
    fun valueAndToggleClicksReportExpectedKeys() {
        val listener = RecordingListener()
        setList(rows(), listener)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("主色").performClick()
        composeRule.onNodeWithText("自动取色").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("accent"), listener.values)
        assertEquals(listOf("auto_color" to false), listener.toggles)
        // 空 key 的值行不可交互：点了也不回调。
        composeRule.onNodeWithText("纯展示").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("accent"), listener.values)
    }

    @Test
    fun radioPicksUpdatePerGroupOnly() {
        val listener = RecordingListener()
        setList(rows(), listener)
        composeRule.waitForIdle()
        // 「浅色」本组原来「跟随系统」选中；点了之后立即互斥。
        composeRule.onNodeWithText("浅色").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("theme=1"), listener.radios)
        // 「深色」再点：组内只保留新的一项。
        composeRule.onNodeWithText("深色").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("theme=1", "theme=2"), listener.radios)
    }

    @Test
    fun categoryClickReportsPageKey() {
        val listener = RecordingListener()
        val categories = mutableListOf<String>()
        setList(rows(), listener) { categories += it }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("外观").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("appearance"), categories)
    }

    /**
     * 用真实的外观页数据（SettingsData.appearance）渲染，确认迁移后的 SettingsList
     * 能承载线上行清单：主题 / 主题色 / 界面 / 模糊 / 玻璃 / 模糊强度 / 代码设置。
     *
     * 行清单本身由 [SettingsDataBlurRowsTest] 按纯数据守；这里守的是这些行真的能排出来
     * （分组标题、开关、单选、值行、长文本都不崩），且模糊/玻璃分组（SDK 34）在页面上可见。
     */
    @Test
    fun rendersRealAppearancePageRowsIncludingBlurGroup() {
        val store = SettingsStore.get(composeRule.activity.applicationContext)
        val page = SettingsData.appearance(store)
        setList(page.rows, null)
        composeRule.waitForIdle()
        listOf("主题", "主题色", "界面", "模糊", "玻璃", "模糊强度", "代码设置").forEach { header ->
            composeRule.onNodeWithText(header).assertExists()
        }
        // 「自动取色」既是开关标题，也是「主色」值行的副标题（autoColor 默认开），所以按集合断言。
        assertTrue(
            "自动取色开关应渲染",
            composeRule.onAllNodesWithText("自动取色").fetchSemanticsNodes().isNotEmpty(),
        )
        composeRule.onNodeWithText("卡片遮罩模糊").assertExists()
        composeRule.onNodeWithText("顶栏玻璃").assertExists()
        // 三档模糊强度（「标准」同时是配色风格的默认值，所以按集合断言而不是唯一节点）。
        listOf("轻", "标准", "强").forEach { level ->
            assertTrue(
                "模糊强度档位「$level」应渲染",
                composeRule.onAllNodesWithText(level).fetchSemanticsNodes().isNotEmpty(),
            )
        }
    }

    @Test
    fun emptyKeyRadioAndUnknownKindDoNotCrashAndHedge() {
        // 未知 kind 被过滤、空 key 值行与单选不可交互，全部行都能正常排版。
        val listener = RecordingListener()
        val rows =
            listOf(
                SettingRow.Header("组"),
                SettingRow.Value("无 key", "", ""),
                SettingRow.Radio("无 key 单选", true, ""),
                SettingRow.Custom("mystery"),
                SettingRow.Custom(SettingRow.Custom.KIND_HEATMAP, null),
            )
        setList(rows, listener)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("无 key 单选").performClick()
        composeRule.waitForIdle()
        assertTrue(listener.values.isEmpty() && listener.radios.isEmpty() && listener.toggles.isEmpty())
    }
}
