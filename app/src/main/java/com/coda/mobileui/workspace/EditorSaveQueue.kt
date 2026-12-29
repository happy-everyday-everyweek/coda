package com.coda.mobileui.workspace

import java.io.File

/**
 * 一次打开/绑定对应一条保存队列。主线程串行交付，后台只读取 closed。
 * 连续点击时只留最新待写快照；上一笔确认落盘后，下一笔才拿新版本做基线。
 */
internal class EditorSaveQueue(
    val file: File,
    version: String,
    private val start: (EditorSaveQueue, Request) -> Unit,
) {
    class Request(
        val revision: Long,
        val text: String,
        val bytes: ByteArray,
        val onDone: ((Boolean) -> Unit)? = null,
    )

    var version = version
        private set

    @Volatile
    var closed = false
        private set

    private var writing: Request? = null
    private var pending: Request? = null
    val busy: Boolean get() = writing != null

    fun enqueue(request: Request) {
        if (closed) return
        if (busy) {
            val previous = pending
            pending = request
            previous?.onDone?.invoke(false)
        } else {
            writing = request
            start(this, request)
        }
    }

    fun complete(
        request: Request,
        savedVersion: String?,
        currentRevision: Long,
    ) {
        if (closed || writing !== request) return
        if (savedVersion != null) version = savedVersion
        val next = pending
        writing = next
        pending = null
        // 写入旧快照不等于当前页可以关闭，即使用户恰好又改回相同的文字。
        request.onDone?.invoke(savedVersion != null && request.revision == currentRevision && next == null)
        if (!closed && next != null) start(this, next)
    }

    fun close() {
        closed = true
        writing = null
        pending = null
    }
}
