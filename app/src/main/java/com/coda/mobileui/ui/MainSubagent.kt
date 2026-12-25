package com.coda.mobileui.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.coda.mobileui.MainActivity
import com.coda.mobileui.R
import com.coda.mobileui.core.ZPart
import com.coda.mobileui.core.ZWorkflowKit
import com.coda.mobileui.core.ZWorkflowLive
import com.coda.mobileui.core.ZWorkflowPhase
import com.coda.mobileui.core.ZWorkflowRun
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * 子代理半屏的正文（#1136）：与主界面几乎一致的整页会话视图，只是没有输入框。
 *
 * 父代理下发给子代理的任务以用户气泡呈现，其余按子会话真实消息渲染；
 * 消息尚未缓存时先请求内核，回来后（[revision] 变化）重渲染。子代理仍在运行时
 * 每 3 秒跟随刷新一轮，关闭半屏即随组合销毁停止。
 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
fun MainSubagentConversation(
    host: MainActivity,
    prompt: String?,
    childSessionId: String?,
    active: Boolean,
    revision: MainSheetRevision,
) {
    // 订阅刷新版本号（半屏浮层是独立组合，控制器没有 Compose 状态）
    revision.value
    val scheme = MaterialTheme.colorScheme
    val neutral = scheme.onSurfaceVariant
    // 100ms 轮询到上限仍未拿到结果：界面要给出超时提示，不能永远停在「加载中」（OCR medium）。
    var timedOut by remember(childSessionId) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth()) {
        if (childSessionId.isNullOrEmpty()) {
            if (!prompt.isNullOrBlank()) MainUserBubble(prompt)
            Text(
                text = "未找到该子代理的子会话，内核尚未上报",
                fontSize = 12.sp,
                color = neutral,
                modifier = Modifier.padding(top = 6.dp),
            )
            return@Column
        }
        val messages = host.zc.cachedChildMessages(childSessionId)
        if (messages == null) {
            if (!prompt.isNullOrBlank()) MainUserBubble(prompt)
            val failed = host.zc.childMessagesFailed(childSessionId)
            Text(
                text =
                    when {
                        failed -> "子会话消息读取失败"
                        timedOut -> "子会话消息读取超时"
                        else -> "加载子代理会话…"
                    },
                fontSize = 12.sp,
                color = neutral,
                modifier = Modifier.padding(top = 6.dp),
            )
        } else {
            if (!prompt.isNullOrBlank() && !host.childHasTask(messages, prompt)) MainUserBubble(prompt)
            messages.forEach { message ->
                MainRealMessageForSheet(host, message)
            }
            if (messages.isEmpty()) {
                Text(text = "子代理暂无消息", fontSize = 12.sp, color = neutral)
            }
        }
    }
    // 消息为空且未失败：加载直到有结果（与旧版 fillSubagentConversation 的「载入后再画」一致）
    LaunchedEffect(childSessionId) {
        val id = childSessionId ?: return@LaunchedEffect
        var guard = 0
        while (
            host.zc.cachedChildMessages(id) == null &&
            !host.zc.childMessagesFailed(id) &&
            guard < 500
        ) {
            guard++
            awaitChildLoad(host, id)
            revision.bump()
            delay(100)
        }
        if (host.zc.cachedChildMessages(id) == null && !host.zc.childMessagesFailed(id)) {
            timedOut = true
            revision.bump()
        }
    }
    // 仍在运行的子代理：每 3 秒跟随刷新一轮，关闭半屏时随组合取消
    LaunchedEffect(childSessionId, active) {
        val id = childSessionId ?: return@LaunchedEffect
        if (!active) return@LaunchedEffect
        while (true) {
            delay(3_000)
            awaitChildLoad(host, id)
            revision.bump()
        }
    }
}

/** 等一次子会话消息读取完成（回调转挂起）。 */
private suspend fun awaitChildLoad(
    host: MainActivity,
    childSessionId: String,
) {
    suspendCancellableCoroutine<Unit> { cont ->
        host.zc.loadChildMessages(childSessionId) {
            if (cont.isActive) cont.resumeWith(Result.success(Unit))
        }
    }
}

/** 子会话里的一条真实消息（无流式增量、不登记视图）。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
private fun MainRealMessageForSheet(
    host: MainActivity,
    message: com.coda.mobileui.core.ZMessage,
) {
    val scheme = MaterialTheme.colorScheme
    val fullText = message.text()
    val tools = message.parts.filterIsInstance<ZPart.ToolPart>()
    val partReasoning =
        message.parts
            .filterIsInstance<ZPart.Reasoning>()
            .joinToString("") { it.text }
    val files = message.parts.filterIsInstance<ZPart.FilePart>()
    if (fullText.isEmpty() && tools.isEmpty() && partReasoning.isEmpty() && files.isEmpty()) return
    if (message.role == "user") {
        MainUserBubble(fullText)
        files.forEach { f -> MainFileRow(host, f) }
        return
    }
    if (partReasoning.isNotEmpty()) {
        Text(
            text = partReasoning,
            fontSize = 13.sp,
            color = scheme.onSurfaceVariant,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        )
    }
    MainAssistantText(fullText)
    tools.forEach { tool ->
        if (ZWorkflowKit.isWorkflowTool(tool.tool)) {
            MainWorkflowCard(host, tool)
        } else {
            MainSheetToolRow(host, tool)
        }
    }
}

/** 半屏里的工具行（点击开详情 / 子代理）。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
private fun MainSheetToolRow(
    host: MainActivity,
    tool: ZPart.ToolPart,
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .clickable {
                    if (ZWorkflowKit.isAgentTool(tool.tool)) {
                        host.showSubagentSheet(tool)
                    } else {
                        host.showToolDetail(tool)
                    }
                }.padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        androidx.compose.material3.Icon(
            painter =
                androidx.compose.ui.res
                    .painterResource(host.toolIcon(tool.tool)),
            contentDescription = null,
            tint = scheme.onSurfaceVariant,
            modifier = Modifier.size(14.dp),
        )
        Text(
            text = host.toolLabel(tool.tool),
            style = MaterialTheme.typography.labelMedium,
            color = scheme.onSurface,
            modifier = Modifier.padding(start = 8.dp),
        )
        Text(
            text = (tool.output ?: tool.input ?: "").take(160),
            style = MaterialTheme.typography.labelMedium,
            color = scheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.MiddleEllipsis,
            modifier = Modifier.padding(start = 8.dp).weight(1f),
        )
        val detail =
            when (tool.status) {
                "running", "scheduled" -> stringResource(R.string.tool_state_running)
                "error", "denied" -> stringResource(R.string.tool_state_failed)
                else -> ""
            }
        if (detail.isNotEmpty()) {
            Text(
                text = detail,
                style = MaterialTheme.typography.labelSmall,
                color = scheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 8.dp),
            )
        }
    }
}

/** 半屏里的附件行（简化：文件名 + 大小，不加载缩略图）。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
private fun MainFileRow(
    host: MainActivity,
    f: ZPart.FilePart,
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(top = 2.dp),
        horizontalArrangement = Arrangement.End,
    ) {
        Row(
            modifier =
                Modifier
                    .padding(end = 16.dp)
                    .background(scheme.surfaceContainerLow, RoundedCornerShape(16.dp))
                    .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            androidx.compose.material3.Icon(
                painter =
                    androidx.compose.ui.res
                        .painterResource(R.drawable.ic_file),
                contentDescription = null,
                tint = scheme.onSurfaceVariant,
                modifier = Modifier.size(16.dp),
            )
            Column(Modifier.padding(start = 8.dp)) {
                Text(
                    text = f.filename,
                    fontSize = 13.sp,
                    color = scheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.MiddleEllipsis,
                )
                Text(
                    text = host.fmtSize(f.sizeBytes),
                    fontSize = 11.sp,
                    color = scheme.onSurfaceVariant,
                )
            }
        }
    }
}

/**
 * 工作流半屏的正文（#1136）：控制条 + 阶段轨 + 当前步骤子智能体 + 工具输出。
 *
 * 每次 [revision] 变化都重读快照（阶段与子智能体随进度事件在变，沿用旧快照会「卡住不动」）。
 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
fun MainWorkflowSheetContent(
    host: MainActivity,
    tool: ZPart.ToolPart,
    revision: MainSheetRevision,
    // 从工作流卡片里点「查看输出」时：输出页在同一张卡里换页（#1097）。
    // [backToWorkflow] 用来把那张卡换回工作流页。
    sheet: ComposeCodaSheet,
    backToWorkflow: (ComposeCodaSheet) -> Unit,
) {
    revision.value
    val scheme = MaterialTheme.colorScheme
    val neutral = scheme.onSurfaceVariant
    val primary = scheme.primary
    val run = host.zc.workflowRunForToolCall(tool.callId)
    val live = host.zc.liveOfWorkflow(run?.runId)
    Column(Modifier.fillMaxWidth()) {
        // ---- 运行控制条 ----
        MainWorkflowControls(
            host = host,
            run = run,
            live = live,
        )
        // ---- 正文 ----
        Box(Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth()) {
                val snapshotNow = host.codaWorkflowText(tool)
                val phasesNow = ZWorkflowKit.parsePhases(snapshotNow)
                val actorsNow = ZWorkflowKit.parseActors(snapshotNow)
                val currentNow = ZWorkflowKit.currentPhase(phasesNow)
                MainSectionLabel("阶段轨")
                if (phasesNow.isEmpty()) {
                    Text(
                        text = "内核尚未提供阶段信息，调用 GetWorkflowRun 后出现",
                        fontSize = 12.sp,
                        color = neutral,
                    )
                } else {
                    MainWorkflowTimeline(phasesNow, primary, neutral, scheme.onSurface)
                    Text(
                        text = MainWorkflowStatus.currentStepText(phasesNow, currentNow, snapshotNow),
                        fontSize = 12.sp,
                        color = primary,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
                host.zc.liveOfWorkflow(run?.runId)?.let { l ->
                    Text(
                        text = "最新：${l.line}",
                        fontSize = 12.sp,
                        color = neutral,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                }
                val onStep = ZWorkflowKit.actorsOfPhase(actorsNow, currentNow)
                val active = onStep.count { it.isActive }
                MainSectionLabel(
                    if (active > 0) "当前步骤正在运行的子智能体（$active）" else "当前步骤的子智能体",
                )
                if (onStep.isEmpty()) {
                    Text(text = "本步骤暂无子智能体记录", fontSize = 12.sp, color = neutral)
                } else {
                    onStep.forEach { a ->
                        MainActorRow(host, a, run?.runId, sheet, backToWorkflow)
                    }
                }
                val others = actorsNow.filter { it.isActive && it.phaseName != currentNow?.name }
                if (others.isNotEmpty()) {
                    MainSectionLabel("其它步骤仍在跑（${others.size}）")
                    others.forEach { a ->
                        MainActorRow(host, a, run?.runId, sheet, backToWorkflow)
                    }
                }
                val out = tool.output?.trim()
                if (!out.isNullOrEmpty()) {
                    MainSectionLabel("工具输出")
                    MainCodeBlock(out.take(6000))
                }
            }
        }
    }
    // 结算后控制条状态可能变化：状态变化由 Activity 的 workflow watcher 触发 revision
}

/** 运行控制条：停止 / 继续，外加一行状态说明。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
private fun MainWorkflowControls(
    host: MainActivity,
    run: ZWorkflowRun?,
    live: ZWorkflowLive?,
) {
    val scheme = MaterialTheme.colorScheme
    val neutral = scheme.onSurfaceVariant
    Column(Modifier.fillMaxWidth().padding(top = 2.dp, bottom = 6.dp)) {
        if (run == null) {
            Text(text = "运行尚未登记，控制按钮暂不可用", fontSize = 12.sp, color = neutral)
            return@Column
        }
        // 只有 pending/running 才算在跑；stopped 已结算，不能因为"非终态"再显示停止按钮。
        val running = run.status == "running" || run.status == "pending"
        // 可继续：内核只允许 cancelled / Interrupted 的 run 恢复。
        // 摘要里的状态词是 stopped（cancel 结算后的值），两套词都要认。
        val canResume =
            live?.resumable == true ||
                (run.isTerminal && (run.status == "stopped" || run.status == "cancelled"))
        if (running || canResume) {
            Row(Modifier.padding(top = 4.dp)) {
                if (running) {
                    MainWorkflowControlButton("停止", filled = false) {
                        host.zc.cancelWorkflowRun(run.runId) { ok, msg ->
                            host.uiHandler.post {
                                if (ok) {
                                    host.snack("已请求停止工作流")
                                } else {
                                    host.snack(host.controlFailText(msg, "停止失败"))
                                }
                            }
                        }
                    }
                }
                if (canResume) {
                    MainWorkflowControlButton("继续", filled = true) {
                        host.zc.resumeWorkflowRun(run.runId) { ok, msg ->
                            host.uiHandler.post {
                                if (ok) host.snack("已请求继续工作流") else host.snack(host.controlFailText(msg, "继续失败"))
                            }
                        }
                    }
                }
            }
        }
        Text(
            text =
                when {
                    running && canResume -> "可停止；停下后仍可继续"
                    running -> "运行中"
                    canResume -> "已停止，可以继续"
                    else -> "该运行已结束，不能再继续"
                },
            fontSize = 11.sp,
            color = neutral,
            modifier = Modifier.padding(top = 4.dp),
        )
    }
}

/** 控制条上的文字按钮（filled 为主色实心，否则描边）。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
private fun MainWorkflowControlButton(
    label: String,
    filled: Boolean,
    click: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    if (filled) {
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = scheme.primary,
            modifier = Modifier.padding(end = 8.dp).clickable(onClick = click),
        ) {
            Text(
                text = label,
                fontSize = 13.sp,
                color = scheme.onPrimary,
                modifier = Modifier.padding(horizontal = 22.dp, vertical = 9.dp),
            )
        }
    } else {
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = scheme.surface,
            border = androidx.compose.foundation.BorderStroke(1.dp, scheme.onSurface.copy(alpha = 0.22f)),
            modifier = Modifier.padding(end = 8.dp).clickable(onClick = click),
        ) {
            Text(
                text = label,
                fontSize = 13.sp,
                color = scheme.onSurface,
                modifier = Modifier.padding(horizontal = 22.dp, vertical = 9.dp),
            )
        }
    }
}

/** 工作流子智能体一行：状态点 + 名称 · 地址 · 状态 · 阶段 + 活动/任务；有子会话时整行可点看输出。 */
@Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
@Composable
private fun MainActorRow(
    host: MainActivity,
    actor: com.coda.mobileui.core.ZWorkflowActor,
    runId: String?,
    // 从工作流卡片里点「查看输出」时传那张卡：输出页在同一张卡里换页，
    // 不再叠一张新卡（#1097）。[back] 用来把那张卡换回工作流页。
    into: ComposeCodaSheet? = null,
    back: ((ComposeCodaSheet) -> Unit)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val primary = scheme.primary
    val neutral = scheme.onSurfaceVariant
    val sessionId = host.zc.actorSessionOf(runId, actor.address)
    val bits = mutableListOf<String>()
    if (actor.address.isNotEmpty()) bits += actor.address
    bits += ZWorkflowKit.actorStateLabel(actor.state)
    actor.phaseName?.takeIf { it.isNotEmpty() }?.let { bits += "阶段 $it" }
    if (actor.tokens.isNotEmpty()) bits += actor.tokens
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(vertical = 6.dp)
                .then(
                    if (sessionId != null) {
                        Modifier
                            .background(scheme.surfaceContainerLow, RoundedCornerShape(16.dp))
                            .clickable { host.showWorkflowActorOutput(actor, sessionId, into, back) }
                    } else {
                        Modifier
                    },
                ).padding(horizontal = 6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            StatusMark(
                status = ZWorkflowKit.actorMarkState(actor.state),
                inkColor = if (actor.isActive) primary else neutral,
            )
            Text(
                text = actor.name.ifEmpty { actor.address.ifEmpty { "actor" } },
                fontSize = 13.sp,
                color = scheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 8.dp, end = 6.dp).weight(1f, fill = false),
            )
            Text(
                text = bits.joinToString(" · "),
                fontSize = 11.sp,
                color = neutral,
                modifier = Modifier.weight(1f),
            )
        }
        if (actor.activity.isNotEmpty()) {
            Text(
                text = actor.activity,
                fontSize = 11.sp,
                color = neutral,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
        actor.task?.takeIf { it.isNotEmpty() }?.let {
            Text(
                text = "任务：$it",
                fontSize = 11.sp,
                color = neutral,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
        if (sessionId != null) {
            Text(
                text = "查看输出 ›",
                fontSize = 11.sp,
                color = primary,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
    }
}
