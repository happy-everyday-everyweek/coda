package com.coda.mobileui.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.coda.mobileui.core.OAuthAccounts

/*
 * 授权登录与 OAuth 账号面板共用的 Compose 小部件（#1136 迁移）。
 *
 * 对应旧版 OAuthSheet / OAuthAccountSheet / OAuthAccountsSheet 里的
 * paragraph / hint / button / 卡片 / 动作行；颜色一律取 MaterialTheme.colorScheme，
 * 尺寸与旧 View 版逐个对齐。
 */

/** 标题 + 说明的段落（对应旧 OAuthSheet.paragraph）。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
internal fun OAuthParagraph(
    title: String,
    body: String,
) {
    Column(modifier = Modifier.fillMaxWidth().padding(bottom = 14.dp)) {
        Text(
            text = title,
            color = MaterialTheme.colorScheme.onSurface,
            fontSize = 14.sp,
            fontWeight = FontWeight.Bold,
        )
        Text(
            text = body,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontSize = 13.sp,
            lineHeight = 19.sp,
            modifier = Modifier.padding(top = 4.dp),
        )
    }
}

/** 居中的小字提示（对应旧 OAuthSheet.hint：12sp、居中、上下 6dp）。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
internal fun OAuthHint(
    text: String,
    modifier: Modifier = Modifier,
) {
    Text(
        text = text,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        fontSize = 12.sp,
        textAlign = TextAlign.Center,
        modifier = modifier.fillMaxWidth().padding(vertical = 6.dp),
    )
}

/** 左对齐的说明文字（对应旧账号面板的 hint：13sp、行高多 3dp、上下 10dp）。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
internal fun OAuthNote(
    text: String,
    modifier: Modifier = Modifier,
) {
    Text(
        text = text,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        fontSize = 13.sp,
        lineHeight = 19.sp,
        modifier = modifier.fillMaxWidth().padding(vertical = 10.dp),
    )
}

/** 通栏描边按钮（对应旧 OAuthSheet.button：22dp 圆角、1dp 主色描边、主色文字）。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
internal fun OAuthPillButton(
    text: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val primary = MaterialTheme.colorScheme.primary
    OutlinedButton(
        onClick = onClick,
        shape = RoundedCornerShape(22.dp),
        border = BorderStroke(1.dp, primary),
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 11.dp),
        modifier = modifier.fillMaxWidth().padding(top = 8.dp),
    ) {
        Text(text = text, color = primary, fontSize = 14.sp)
    }
}

/** 小号描边胶囊按钮（对应旧 OAuthAccountSheet.actionButton）。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
internal fun OAuthInlineButton(
    text: String,
    tint: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(16.dp)
    Text(
        text = text,
        color = tint,
        fontSize = 13.sp,
        modifier =
            modifier
                .clip(shape)
                .border(1.dp, tint.copy(alpha = 0x66 / 255f), shape)
                .clickable(onClick = onClick)
                .padding(horizontal = 14.dp, vertical = 7.dp),
    )
}

/** 圆角信息卡（对应旧账号面板里 surfaceContainerHigh 底、14dp 圆角的卡片）。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
internal fun OAuthCard(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(14.dp),
        modifier = modifier.fillMaxWidth().padding(bottom = 12.dp),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
            content = content,
        )
    }
}

/** 一行可点动作：标题 + 说明 + 箭头（对应旧 OAuthAccountSheet.actionItem）。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
internal fun OAuthActionItem(
    title: String,
    note: String,
    tint: Color,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, color = tint, fontSize = 14.5.sp)
            Text(
                text = note,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 11.5.sp,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
        Text(text = "›", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 16.sp)
    }
}

/** 健康度圆点（旧版用 GradientDrawable.OVAL 画的小圆点）。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
internal fun OAuthHealthDot(
    health: OAuthAccounts.Health,
    sizeDp: Float,
) {
    Box(
        modifier =
            Modifier
                .size(sizeDp.dp)
                .clip(CircleShape)
                .background(oauthHealthColor(health)),
    )
}

/** 健康度对应的颜色（两个账号面板共用）。 */
internal fun oauthHealthColor(health: OAuthAccounts.Health): Color =
    when (health) {
        OAuthAccounts.Health.GOOD -> Color(0xFF2E7D32)
        OAuthAccounts.Health.LOW -> Color(0xFFF9A825)
        OAuthAccounts.Health.COOLING -> Color(0xFF1565C0)
        OAuthAccounts.Health.SUSPECT -> Color(0xFFEF6C00)
        OAuthAccounts.Health.EXHAUSTED, OAuthAccounts.Health.DISABLED -> Color(0xFFC62828)
        OAuthAccounts.Health.UNKNOWN -> Color(0xFF757575)
    }

/** 健康度的文字标签。 */
internal fun oauthHealthLabel(health: OAuthAccounts.Health): String =
    when (health) {
        OAuthAccounts.Health.GOOD -> "正常"
        OAuthAccounts.Health.LOW -> "额度偏低"
        OAuthAccounts.Health.COOLING -> "冷却中"
        OAuthAccounts.Health.SUSPECT -> "探活失败"
        OAuthAccounts.Health.EXHAUSTED -> "额度耗尽"
        OAuthAccounts.Health.DISABLED -> "已停用"
        OAuthAccounts.Health.UNKNOWN -> "状态未知"
    }
