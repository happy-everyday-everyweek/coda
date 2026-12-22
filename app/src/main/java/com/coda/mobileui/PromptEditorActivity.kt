package com.coda.mobileui

import android.os.Bundle
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.coda.mobileui.core.AgentPrompt
import com.coda.mobileui.ui.ComposeCodaSheet
import com.coda.mobileui.ui.MarkdownEditor
import com.coda.mobileui.ui.codaSystemBarsInset
import java.io.File

/**
 * 纯文本模板编辑器（Compose 版，#1136）。
 *
 * 系统提示词模板与 AGENTS.md 都用它：给一个文件路径就能编辑，保存即写回，
 * 不做结构化限制。清空等于删除文件，调用方据此决定是恢复默认还是表示未设置。
 */
class PromptEditorActivity : BaseActivity() {
    private lateinit var file: File
    private var title = ""
    private var hint = ""

    /**
     * 编辑框正文。
     *
     * 旧版是代码创建的 EditText（无视图 ID）；Compose 下由这份状态承载，
     * 未保存草稿仍由 [onSaveInstanceState] 显式持久化（旋转/进程重建恢复用）。
     */
    private val textState = mutableStateOf("")

    /**
     * 加载与保存的闸门（#739、#741）。
     *
     * 判定逻辑在 [com.coda.mobileui.core.PromptLoadGate] 里单测：
     * 加载期间用户输入、读失败这两条分支都会导致整份提示词被覆盖，
     * 而它们只在真机的时序缝隙里出现。
     */
    private val gate =
        com.coda.mobileui.core
            .PromptLoadGate()

    /**
     * 用户是否真的动过输入框。
     *
     * 不能用「输入框非空」代替：异步读盘回填的正文也会进输入框，
     * 回填期间用 [applyingText] 屏蔽，避免把磁盘内容误判成「用户改过」。
     * 旋转/进程重建的未保存草稿由 [onSaveInstanceState] 显式持久化。
     */
    private var userEdited = false

    /** 保存进行中：避免连点提交两次写盘，把基线记账弄乱。 */
    private var saving = false

    /** 正在用代码回填正文：这段时间的文本变化不算用户编辑。 */
    private var applyingText = false

    /** 回填磁盘正文后递增，让编辑框把光标移到末尾（旧 EditText 的 setSelection 口径）。 */
    private val selectionEndTick = mutableIntStateOf(0)

    /** 未保存草稿的持久化（OCR high）：Compose 状态不会进 Activity 的视图状态存档，
     * 旋转/进程重建会把未保存输入静默丢掉。
     * 必须在 [loadFromDisk] 之前恢复，并把恢复文本作为 typed 交给闸门判定，
     * needsReload 流程才会照常生效。
     */
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_DRAFT, textState.value)
        outState.putBoolean(KEY_USER_EDITED, userEdited)
    }

    /**
     * 读盘代际（OCR #826）：恢复默认/保存与在途 readAsync 排在同一单线程
     * 执行器上，迟到的读结果会把刚删掉的内容重新回填。发起写操作时递增
     * 代际，旧读回调对不上号直接丢弃。
     */
    private var readGeneration = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val scope = intent.getStringExtra(EXTRA_SCOPE) ?: SCOPE_GLOBAL
        val path = intent.getStringExtra(EXTRA_PATH)
        file =
            if (!path.isNullOrEmpty()) {
                File(path)
            } else if (scope == SCOPE_WORKSPACE) {
                AgentPrompt.workspaceFile(this)
            } else {
                AgentPrompt.globalFile(this)
            }
        title =
            intent.getStringExtra(EXTRA_TITLE)
                ?: if (scope == SCOPE_WORKSPACE) "工作区提示词" else "用户级提示词"
        hint = intent.getStringExtra(EXTRA_HINT) ?: ""
        setCodaContent { _ -> PromptEditorScreen() }
        // 草稿恢复必须在 loadFromDisk() 之前：回填期间屏蔽 userEdited，
        // 之后把恢复文本作为 typed 交给闸门判定，needsReload 流程照常生效。
        savedInstanceState?.let {
            applyingText = true
            try {
                textState.value = it.getString(KEY_DRAFT, "")
            } finally {
                applyingText = false
            }
            userEdited = it.getBoolean(KEY_USER_EDITED, false)
        }
        loadFromDisk()
        onBackPressedDispatcher.addCallback(
            this,
            object : androidx.activity.OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    // 在途写会自行收尾（成功 finish、失败保持页面）；此时弹
                    // 「放弃修改」并选放弃，回调会因 isFinishing 提前返回，
                    // 调用方拿到 RESULT_CANCELED 但文件其实已经写盘。
                    if (saving) return
                    if (textState.value != gate.initial) confirmDiscard() else finish()
                }
            },
        )
    }

    /** 整页内容：顶栏（返回 / 重新加载 / 恢复默认 / 保存）+ 编辑器 + 字数。 */
    @Composable
    @Suppress("FunctionName") // Compose 约定：@Composable 组件函数用大驼峰命名。
    private fun PromptEditorScreen() {
        Box(modifier = Modifier.fillMaxSize().codaSystemBarsInset()) {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = { onBackPressedDispatcher.onBackPressed() }) {
                        Icon(
                            painter = painterResource(R.drawable.ic_arrow_back),
                            contentDescription = "返回",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text(
                        text = title,
                        color = MaterialTheme.colorScheme.onSurface,
                        fontSize = 18.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f).padding(start = 6.dp),
                    )
                    // 重新加载入口：读失败或加载期间输入后闸门会关闭，没有它就只剩「返回重进」
                    // 这条死路，而用户刚打的字只能靠放弃修改丢掉——正是本次要防的丢数据。
                    Text(
                        text = "重新加载",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 15.sp,
                        modifier =
                            Modifier
                                .clickable { confirmReload() }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                    )
                    Text(
                        text = "恢复默认",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 15.sp,
                        modifier =
                            Modifier
                                .clickable { confirmClear() }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                    )
                    Text(
                        text = "保存",
                        color = MaterialTheme.colorScheme.primary,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        modifier =
                            Modifier
                                .clickable { saveAndFinish() }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                    )
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Box(
                    modifier =
                        Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                ) {
                    if (textState.value.isEmpty() && hint.isNotEmpty()) {
                        Text(
                            text = hint,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontSize = 16.sp,
                        )
                    }
                    // 提示词模板是纯文本：关闭 Markdown 着色，保持旧编辑框的纯文本口径。
                    MarkdownEditor(
                        value = textState.value,
                        onValueChange = { next ->
                            // 只有真实输入才置位；程序回填不走这里（外部 value 同步不回调）。
                            if (!applyingText) userEdited = true
                            textState.value = next
                        },
                        modifier = Modifier.fillMaxSize(),
                        renderEnabled = false,
                        selectionEndTick = selectionEndTick.value,
                    )
                }
                Text(
                    text = "${textState.value.length} 字",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 12.dp),
                )
            }
        }
    }

    /**
     * 读文件放到 IO 线程：大提示词或慢存储上，主线程 readText 会卡顿甚至 ANR（#173）。
     *
     * 读失败与加载期间的用户输入都不开保存闸门（#739、#741），并给出重新加载入口。
     */
    private fun loadFromDisk() {
        // 每次读取前先关闸（PromptLoadGate 契约）：否则上一轮读成功已开闸后，
        // 点「重新加载」/「替换并重载」会带着开着的闸门发起新读，窗口期按保存
        // 就可能把旧内容或刚清空的正文写盘（#739、#741）。
        gate.onLoadStarted()
        val gen = ++readGeneration
        AgentPrompt.readAsync(file) { read ->
            if (isFinishing || isDestroyed) return@readAsync
            // 写操作已发起：这份读结果过期，回填会覆盖刚保存/删除的内容。
            if (gen != readGeneration) return@readAsync
            // 只看真实输入标志：旋转/进程重建恢复的正文不算「加载期间输入」。
            // 采样放进 onLoaded 内部（OCR #932）：快照必须发生在处理读结果的那一刻，
            // 提前取值会漏掉读盘期间新敲的字，导致闸门对着非空编辑框打开。
            val d = gate.onLoaded(read) { if (userEdited) textState.value else "" }
            d.applyText?.let {
                applyingText = true
                try {
                    textState.value = it
                } finally {
                    applyingText = false
                }
                userEdited = false
                selectionEndTick.intValue++
            }
            // 两种问题合成一条提示：两条 LENGTH_LONG 会互相顶掉，
            // 真正的失败原因反而看不见。
            val msg =
                when {
                    d.error != null && d.needsReload -> {
                        "读取失败：${d.error}；你在加载期间的输入已保留，可点「重新加载」取回磁盘正文"
                    }

                    d.error != null -> {
                        "读取失败：${d.error}；可点「重新加载」重试"
                    }

                    d.needsReload -> {
                        "加载期间已输入内容，未套用磁盘正文；可点「重新加载」用磁盘内容替换，或先复制你的输入"
                    }

                    else -> {
                        null
                    }
                }
            msg?.let { Toast.makeText(this, it, Toast.LENGTH_LONG).show() }
        }
    }

    /**
     * 重新加载磁盘正文。
     *
     * 有未保存输入时先确认：重新加载会用磁盘内容替换编辑框，
     * 不能悄悄把用户刚打的字冲掉。
     */
    private fun confirmReload() {
        // 在途写保护（与 saveAndFinish / confirmClear 同一套）：写操作已排队时，
        // 这次重载的读结果会被 isFinishing/代际检查丢弃，重载意图静默丢失，直接忽略。
        if (saving) return
        if (!userEdited || textState.value.isEmpty()) {
            userEdited = false
            loadFromDisk()
            return
        }
        ComposeCodaSheet(this)
            .compact()
            .title("重新加载")
            .subtitle("将用磁盘上的正文替换当前编辑内容，未保存的输入会丢失")
            .secondaryAction("取消") { it.dismiss() }
            .primaryAction("替换并重载") { sheet ->
                sheet.dismiss()
                // 弹窗确认瞬间也要重查：等待确认期间保存/恢复默认可能已排队。
                if (saving) return@primaryAction
                applyingText = true
                try {
                    textState.value = ""
                } finally {
                    applyingText = false
                }
                userEdited = false
                loadFromDisk()
            }.show()
    }

    private fun saveAndFinish() {
        // 连点保护：单线程执行器上排两次写盘会让基线记账竞态。
        if (saving) return
        // 正文还没可信地读进来就保存，会把磁盘上的内容覆盖成几个字或空（#739、#741）。
        if (!gate.canSave) {
            Toast.makeText(this, "正文尚未就绪，暂不能保存；可点「重新加载」重试", Toast.LENGTH_LONG).show()
            return
        }
        saving = true
        readGeneration++
        val body = textState.value
        // 写盘也走 IO 线程（#173）；失败时保持页面打开，让用户能重试。
        AgentPrompt.saveAsync(file, body) { err ->
            saving = false
            if (isFinishing || isDestroyed) return@saveAsync
            if (err != null) {
                gate.onSaveFailed()
                Toast.makeText(this, "保存失败：$err", Toast.LENGTH_LONG).show()
                return@saveAsync
            }
            gate.onSaved(body)
            userEdited = false
            Toast.makeText(this, "已保存", Toast.LENGTH_SHORT).show()
            setResult(RESULT_OK)
            finish()
        }
    }

    private fun confirmClear() {
        ComposeCodaSheet(this)
            .compact()
            .title("恢复默认")
            .subtitle("删除后恢复默认")
            .secondaryAction("取消") { it.dismiss() }
            .primaryAction("恢复") { sheet ->
                sheet.dismiss()
                // 与保存同一套闸门（OCR #826）：正文没可信读进来就恢复默认，
                // 在途读回调会把刚删的内容重新回填；连点也会排多次删除。
                if (saving) return@primaryAction
                if (!gate.canSave) {
                    Toast.makeText(this, "正文尚未就绪，暂不能恢复默认；可点「重新加载」重试", Toast.LENGTH_LONG).show()
                    return@primaryAction
                }
                saving = true
                readGeneration++
                // 删除失败必须告知并保持页面：旧提示词还在，报成功会让用户以为已重置（#169）。
                AgentPrompt.saveAsync(file, "") { err ->
                    saving = false
                    if (isFinishing || isDestroyed) return@saveAsync
                    if (err != null) {
                        Toast.makeText(this, "恢复失败：$err", Toast.LENGTH_LONG).show()
                        return@saveAsync
                    }
                    // 「恢复默认」是清空文件让内核回落内置模板。清完后必须把基线一起重置，
                    // 否则设置页会把它显示成「已清空」而不是「默认」（#403 的配套消费方）。
                    com.coda.mobileui.core.SystemPrompts.itemOf(file.name)?.let {
                        com.coda.mobileui.core.SystemPrompts
                            .resetBaseline(this, it)
                    } ?: run {
                        // 基线条目缺失时至少留痕（#403 配套契约）：静默跳过会让设置页
                        // 把默认状态显示成「已清空」而非「默认」。
                        com.coda.mobileui.core.AppLog
                            .w("PromptEditor", "恢复默认后找不到基线条目：${file.name}")
                    }
                    setResult(RESULT_OK)
                    finish()
                }
            }.show()
    }

    private fun confirmDiscard() {
        ComposeCodaSheet(this)
            .compact()
            .title("放弃修改")
            .subtitle("修改尚未保存")
            .secondaryAction("继续编辑") { it.dismiss() }
            .primaryAction("放弃") { sheet ->
                sheet.dismiss()
                finish()
            }.show()
    }

    companion object {
        const val EXTRA_SCOPE = "scope"
        const val SCOPE_GLOBAL = "global"
        const val SCOPE_WORKSPACE = "workspace"
        const val EXTRA_PATH = "path"
        const val EXTRA_TITLE = "title"
        const val EXTRA_HINT = "hint"

        /** 未保存草稿的持久化键（进程重建恢复用，见 onSaveInstanceState）。 */
        private const val KEY_DRAFT = "prompt_editor.draft"

        /** [userEdited] 的持久化键。 */
        private const val KEY_USER_EDITED = "prompt_editor.user_edited"
    }
}
