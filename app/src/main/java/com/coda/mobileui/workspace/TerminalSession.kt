package com.coda.mobileui.workspace

/** 终端页在主线程上持有的会话。重开只替换当前会话，关页后则永久拒绝启动。 */
internal class TerminalLifecycle : AutoCloseable {
    var closed = false
        private set
    var current: TerminalSession? = null
        private set

    fun open(restart: Boolean = false): TerminalSession? {
        if (closed || (!restart && current != null)) return null
        current?.close()
        return TerminalSession().also { current = it }
    }

    override fun close() {
        closed = true
        current?.close()
        current = null
    }
}

/** 一次终端启动的进程所有者。主线程关闭与工作线程启动可以按任意顺序完成。 */
internal class TerminalSession : AutoCloseable {
    @Volatile
    private var closed = false

    // reader 追加输出前也要检查这个身份；关闭时先置空，再释放资源。
    @Volatile
    var process: Process? = null
        private set

    private val incoming = StringBuilder()

    fun start(launch: () -> Process) {
        if (closed) return
        // 启动不能持锁，否则退出页面时主线程会等在这里。
        val shell = launch()
        synchronized(this) {
            if (!closed) {
                process = shell
                return
            }
        }
        // 关闭发生在 launch 期间，不能依赖 Activity 再投递一次回调来收尾。
        destroy(shell)
    }

    fun write(text: String): Boolean {
        val shell = process ?: return false
        return runCatching {
            val stream = shell.outputStream
            stream.write(text.toByteArray(Charsets.UTF_8))
            stream.flush()
        }.isSuccess
    }

    /** 只有缓冲从空变为非空时才需要投递一次泵；旧 reader 不能占用新会话的泵。 */
    @Synchronized
    fun bufferOutput(chunk: String): Boolean {
        if (closed || chunk.isEmpty()) return false
        val schedule = incoming.isEmpty()
        incoming.append(chunk)
        // 主线程忙时只保留最新输出，截断时不拆开代理对。
        if (incoming.length > MAX_INCOMING) {
            var cut = incoming.length - MAX_INCOMING
            if (Character.isHighSurrogate(incoming[cut - 1])) cut++
            incoming.delete(0, cut)
        }
        return schedule
    }

    @Synchronized
    fun takeOutput(): String = incoming.toString().also { incoming.setLength(0) }

    override fun close() {
        val shell =
            synchronized(this) {
                closed = true
                incoming.setLength(0)
                process.also { process = null }
            }
        if (shell != null) destroy(shell)
    }

    private fun destroy(shell: Process) {
        // 先终止进程以唤醒阻塞的 reader，再关闭所有管道。
        runCatching { shell.destroy() }
        if (runCatching { shell.isAlive }.getOrDefault(false)) {
            runCatching { shell.destroyForcibly() }
        }
        runCatching { shell.outputStream.close() }
        runCatching { shell.inputStream.close() }
        runCatching { shell.errorStream?.close() }
    }

    private companion object {
        const val MAX_INCOMING = 65_536
    }
}
