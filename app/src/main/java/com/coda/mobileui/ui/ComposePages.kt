package com.coda.mobileui.ui

import android.app.Activity
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/**
 * CodaBot 页的 Compose 版本（#1136）。
 *
 * 这里只是 Wave B 的签名占位，W10 会把 [com.coda.mobileui.personal.CodaBotPage] 的
 * 聊天/Bot 页面迁移到本文件的这个 Composable 中。
 */
@Composable
fun CodaBotPage(
    host: Activity,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(modifier)
}
