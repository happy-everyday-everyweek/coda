package com.coda.mobileui

import androidx.compose.runtime.mutableStateListOf
import com.coda.mobileui.core.NewSessionRequest
import org.json.JSONArray
import org.json.JSONObject

/** 一个输入框草稿。切换会话时替换整个草稿，迟到的导入与发送回调不能修改新草稿。 */
internal class ComposerDraft(
    sessionId: String? = null,
) {
    var sessionId = sessionId
        private set
    val attachments = mutableStateListOf<Attachment>()
    private var sending: Submission? = null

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
        if (sending != null) return null
        return Submission(text, sessionId, newSession, attachments).also { sending = it }
    }

    fun owns(submission: Submission): Boolean = sending === submission

    /** 只移除这一批已确认的 id；失败保留原件，发送期间新加的同名文件也保留。 */
    fun finish(
        submission: Submission,
        success: Boolean,
    ): Boolean {
        if (!owns(submission)) return false
        sending = null
        if (success) attachments.removeAll { it.id in submission.attachmentIds }
        return true
    }

    /** 自己的首条消息建好会话时沿用草稿；其它会话不继承附件。 */
    fun forSession(id: String): ComposerDraft {
        if (sessionId != id && sending?.newSession?.sessionId != id) return ComposerDraft(id)
        sessionId = id
        return this
    }
}
