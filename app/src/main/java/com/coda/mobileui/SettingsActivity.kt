package com.coda.mobileui

import android.content.Intent
import android.os.Bundle
import android.view.MotionEvent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.coda.mobileui.ui.SettingsList
import com.coda.mobileui.ui.codaSystemBarsInset
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * 设置（一级）：分类列表，对齐桌面端的全部设置分区（Compose 版，#1136）。
 */
class SettingsActivity : BaseActivity() {
    private var swipeStartX = 0f
    private var swipeStartY = 0f
    private var swipeArmed = false

    /** 底部提示（「更多」占位）。 */
    private val snackbarHostState = SnackbarHostState()

    /** 刷新计数：从二级页返回（onResume）时自增，让首页分类的副标题/状态重新取数（OCR medium）。 */
    private var homeRefreshTick by mutableIntStateOf(0)
    private val pageScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setupEdgeToEdge()

        // 系统返回键/返回手势也要走同一条路径：之前它只 finish()，抽屉不展开，
        // 与返回按钮、右滑手势的行为不一致（#598）。
        onBackPressedDispatcher.addCallback(
            this,
            object : androidx.activity.OnBackPressedCallback(true) {
                override fun handleOnBackPressed() = backToDrawer()
            },
        )
        setCodaContent { _ -> SettingsHomeScreen() }
    }

    override fun onResume() {
        super.onResume()
        // 二级页改过的设置在返回后要反映到首页副标题（配色风格、Coda Bot 形象名等）；
        // 之前 rows 只 remember 一次，整场 Activity 生命周期都是旧快照（OCR medium）。
        homeRefreshTick++
    }

    /** 整页内容：顶栏（菜单 / 更多）+ 标题 + 设置分类列表。 */
    @Composable
    @Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
    private fun SettingsHomeScreen() {
        val rows = remember(homeRefreshTick) { SettingsData.home(this@SettingsActivity) }
        Box(modifier = Modifier.fillMaxSize().codaSystemBarsInset()) {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .height(56.dp)
                            .padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = { backToDrawer() }) {
                        Icon(
                            painter = painterResource(R.drawable.ic_menu),
                            contentDescription = stringResource(R.string.settings_open_drawer),
                            tint = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                    Spacer(Modifier.weight(1f))
                    IconButton(onClick = { showMorePlaceholder() }) {
                        Icon(
                            painter = painterResource(R.drawable.ic_more_vert),
                            contentDescription = stringResource(R.string.settings_more),
                            tint = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
                Text(
                    text = stringResource(R.string.settings_title),
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 32.dp)
                            .padding(bottom = 12.dp),
                )
                Column(
                    modifier =
                        Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState())
                            .padding(bottom = 24.dp),
                ) {
                    SettingsList(
                        rows = rows,
                        onCategoryClick = { page ->
                            startActivity(
                                Intent(this@SettingsActivity, SettingsDetailActivity::class.java)
                                    .putExtra(SettingsDetailActivity.EXTRA_PAGE, page),
                            )
                        },
                    )
                }
            }
            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier.align(Alignment.BottomCenter),
            )
        }
    }

    /** 「更多」目前只是占位提示（沿用旧版 LENGTH_SHORT）。 */
    private fun showMorePlaceholder() {
        if (isFinishing || isDestroyed) return
        pageScope.launch {
            snackbarHostState.showSnackbar(
                message = getString(R.string.settings_more_placeholder),
                duration = SnackbarDuration.Short,
            )
        }
    }

    /**
     * 右滑返回：只观察事件，不抢着消费。
     *
     * 之前挂在根布局的 OnTouchListener 上，且 ACTION_DOWN 返回 false——列表项、
     * 按钮这些可交互子控件先把事件吃掉，根布局根本收不到 ACTION_UP，手势在这些
     * 区域自然失效。放在 Activity 的事件入口就绕开了这一层：子控件照常收到事件，
     * 只有确认是右滑的那一次抬手才被消费。
     */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                swipeStartX = ev.x
                swipeStartY = ev.y
                swipeArmed = true
            }

            // 多指/取消会让起点与抬手属于不同手指，dx 全是乱值（OCR #820）：
            // 一律解除本次判定，宁可漏一次返回也不误触。
            MotionEvent.ACTION_POINTER_DOWN,
            MotionEvent.ACTION_POINTER_UP,
            MotionEvent.ACTION_CANCEL,
            -> {
                swipeArmed = false
            }

            MotionEvent.ACTION_UP -> {
                val dx = ev.x - swipeStartX
                val dy = kotlin.math.abs(ev.y - swipeStartY)
                if (swipeArmed && isRightBackSwipe(dx, dy, dp(36).toFloat())) {
                    // 消费 UP 前先给子控件发 CANCEL（OCR #820）：直接吞掉 UP
                    // 会让收到 DOWN 的按钮/列表项永远停在按压态、涟漪不消散。
                    val cancel = MotionEvent.obtain(ev)
                    cancel.action = MotionEvent.ACTION_CANCEL
                    super.dispatchTouchEvent(cancel)
                    cancel.recycle()
                    swipeArmed = false
                    backToDrawer()
                    return true
                }
                swipeArmed = false
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onDestroy() {
        pageScope.cancel()
        super.onDestroy()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    /** 回到主界面并展开抽屉。 */
    private fun backToDrawer() {
        // 走一次性登记 API，不再直接写别处的公开静态字段（#599）。
        MainActivity.requestOpenDrawer()
        finish()
    }
}

/** 右滑返回判定：横向位移过阈值，且明显大于纵向（避免把竖滑当成返回）。 */
internal fun isRightBackSwipe(
    dx: Float,
    dy: Float,
    thresholdPx: Float,
): Boolean = dx > thresholdPx && dx > dy
