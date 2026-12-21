package com.coda.mobileui.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import org.json.JSONObject

// 占位：真实实现由 W6 写入本文件（UsageHeatmap / PetStage / PetBar / …）。
// Wave A 的 SettingsList 需要这两个签名先存在才能单独编译。

@Composable
fun UsageHeatmap(
    data: JSONObject?,
    modifier: Modifier = Modifier,
) {
    Box(modifier)
}

@Composable
fun PetStage(
    pageKey: String,
    modifier: Modifier = Modifier,
) {
    Box(modifier)
}
