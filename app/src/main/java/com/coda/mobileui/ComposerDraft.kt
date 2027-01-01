package com.coda.mobileui

import android.os.Bundle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import com.coda.mobileui.core.NewSessionRequest
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty

/** 配置变更沿用同一份草稿和在途回调；进程重建才从 Bundle 恢复，不重放发送。 */
internal class ComposerState : ViewModel() {
    val current = mutableStateOf(ComposerDraft())
    var pickerOwner by mutableStateOf<ComposerDraft?>(null)
    var pendingRestoreId: String? = null
    val sendFailure = MutableLiveData<String?>()
    private var initialized = false

    /** 只有从存档恢复的旧会话需要补订阅；旋转时可能已有一次打开请求在途。 */
    fun restore(
        saved: Bundle?,
        activeSessionId: String?,
    ) {
        if (initialized) return
        initialized = true
        current.value = if (saved == null) ComposerDraft(activeSessionId) else ComposerDraft.restore(saved)
        pickerOwner = current.value.takeIf { it.awaitingPicker }
        pendingRestoreId = current.value.sessionId?.takeIf { it != activeSessionId }
    }

    /** 切走的草稿不能顶掉新会话的提示；旋转间隙则等新宿主开始监听后再展示。 */
    fun fail(submission: ComposerDraft.Submission, message: String) {
        if (current.value.finish(submission, false)) sendFailure.value = message
    }
}

/** 一个输入框草稿。切换会话时替换整个草稿，迟到的导入与发送回调不能修改新草稿。 */
internal class ComposerDraft(
    sessionId: String? = null,
    val origin: String? = null,
) {
    // 同一帧内改动后又改回原值也必须令旧手势、旧撤销失效（不能仅比较最终内容）。
    var version by mutableLongStateOf(0L)
        private set
    private var textVersion = 0L

    private fun <T> tracked(
        initial: T,
        onChange: () -> Unit = {},
    ): ReadWriteProperty<ComposerDraft, T> =
        object : ReadWriteProperty<ComposerDraft, T> {
            private var current by mutableStateOf(initial)

            override fun getValue(
                thisRef: ComposerDraft,
                property: KProperty<*>,
            ): T = current

            override fun setValue(
                thisRef: ComposerDraft,
                property: KProperty<*>,
                value: T,
            ) {
                if (current == value) return
                current = value
                version++
                onChange()
            }
        }

    var sessionId by tracked(sessionId)
        private set
    val pendingNewSession: Boolean get() = sessionId == null
    var text by tracked("") { textVersion++ }
    var workspace by tracked<String?>(null)
    var awaitingPicker by tracked(false)
    var attachments by tracked(emptyList<Attachment>())
    var omittedAttachmentCount by tracked(0)
        private set
    private var pendingImports by tracked(0)
    private var sending by tracked<Submission?>(null)
    val isSending: Boolean get() = sending != null
    val isImporting: Boolean get() = awaitingPicker || pendingImports > 0

    fun confirmRestoredAttachments() {
        omittedAttachmentCount = 0
    }

    fun beginImports(count: Int) {
        pendingImports += count
        awaitingPicker = false
    }

    fun finishImport() {
        pendingImports--
    }

    fun canRestoreText(expectedVersion: Long): Boolean =
        version == expectedVersion && pendingNewSession && text.isEmpty() && workspace == null &&
            attachments.isEmpty() && !isImporting && !isSending

    // 只存缓存文件的句柄，不存文件本身；与文本一样，限制跨进程传递的元数据大小。
    fun save(): Bundle =
        Bundle().apply {
            putString("session", sessionId)
            putString("origin", origin)
            putString("text", boundedMainInputDraft(text))
            putString("workspace", workspace)
            putBoolean("picker", awaitingPicker)
            val handles = arrayListOf<String>()
            var remaining = MAX_HANDLE_CHARS
            for (file in attachments) {
                val encoded = file.toJson().put("id", file.id).toString()
                remaining -= encoded.length
                if (remaining < 0) break
                handles += encoded
            }
            putStringArrayList("files", handles)
            // 只标记存档，不改变旋转时沿用的完整草稿。再次存档时保留尚未确认的遗漏。
            val omitted = omittedAttachmentCount + (attachments.size - handles.size)
            if (omitted > 0) putInt("omittedAttachments", omitted)
        }

    companion object {
        private const val MAX_HANDLE_CHARS = 64_000

        fun restore(saved: Bundle): ComposerDraft =
            ComposerDraft(saved.getString("session"), saved.getString("origin")).apply {
                text = boundedMainInputDraft(saved.getString("text"))
                workspace = saved.getString("workspace")
                awaitingPicker = saved.getBoolean("picker")
                val handles: List<*> = saved.getStringArrayList("files").orEmpty()
                attachments = handles.mapNotNull(::restoreAttachment)
                // 预算截断与逐项跳过的损坏句柄无关；旧存档没有该字段。
                omittedAttachmentCount = saved.getInt("omittedAttachments").coerceAtLeast(0)
            }

        private fun restoreAttachment(encoded: Any?): Attachment? {
            if (encoded !is String) return null
            val file =
                try {
                    JSONObject(encoded)
                } catch (_: JSONException) {
                    return null
                }
            // Android 的 getString/getLong 会强制转换错误类型，只接受 save 写出的字符串和整数。
            val size =
                when (val bytes = file.opt("sizeBytes")) {
                    is Int -> bytes.toLong()
                    is Long -> bytes
                    else -> return null
                }
            if (size < 0) return null
            return Attachment(
                file.opt("id") as? String ?: return null,
                file.opt("localPath") as? String ?: return null,
                file.opt("filename") as? String ?: return null,
                file.opt("mimeType") as? String ?: return null,
                size,
            )
        }
    }

    class Attachment(
        val id: String,
        val path: String,
        val name: String,
        val mime: String,
        val sizeBytes: Long,
    ) {
        fun toJson(): JSONObject =
            JSONObject()
                .put("kind", kindOf(mime))
                .put("filename", name)
                .put("localPath", path)
                .put("mimeType", mime)
                .put("sizeBytes", sizeBytes)

        private fun kindOf(mime: String): String =
            when {
                mime.startsWith("image/") -> "image"
                mime.startsWith("video/") -> "video"
                mime.startsWith("audio/") -> "audio"
                mime == "application/pdf" -> "pdf"
                else -> "file"
            }
    }

    class Submission(
        val text: String,
        val textVersion: Long,
        private val existingSessionId: String?,
        val newSession: NewSessionRequest?,
        attachments: List<Attachment>,
    ) {
        // 新会话在 create 返回前没有目标，绝不回退到之前打开的会话。
        val sessionId: String? get() = if (newSession == null) existingSessionId else newSession.sessionId
        val attachmentIds = attachments.map { it.id }.toSet()
        val files = if (attachments.isEmpty()) null else JSONArray(attachments.map { it.toJson() })
    }

    fun beginSend(
        text: String,
        newSession: NewSessionRequest?,
    ): Submission? {
        if (isSending || isImporting || omittedAttachmentCount > 0) return null
        return Submission(text, textVersion, sessionId, newSession, attachments).also { sending = it }
    }

    fun owns(submission: Submission): Boolean = sending === submission

    /** 只移除这一批已确认的 id；失败保留原件，发送期间新加的同名文件也保留。 */
    fun finish(
        submission: Submission,
        success: Boolean,
    ): Boolean {
        if (!owns(submission)) return false
        sending = null
        if (success) {
            // 等待确认时用户可以继续编辑，只清掉刚发出的那段文本。
            if (textVersion == submission.textVersion && text.trim() == submission.text) text = ""
            attachments = attachments.filterNot { it.id in submission.attachmentIds }
        }
        return true
    }

    /** 自己的首条消息建好会话时沿用草稿；其它会话不继承文本、工作区或附件。 */
    fun forSession(id: String): ComposerDraft {
        if (sessionId != id && sending?.newSession?.sessionId != id) return ComposerDraft(id)
        sessionId = id
        return this
    }
}
