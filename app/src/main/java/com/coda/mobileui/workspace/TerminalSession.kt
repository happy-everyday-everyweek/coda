package com.coda.mobileui.workspace

import java.util.concurrent.ArrayBlockingQueue
import kotlin.concurrent.thread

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

    private class Write(
        val bytes: ByteArray,
        val onResult: (Boolean) -> Unit,
    )

    private val outgoing = ArrayBlockingQueue<Write>(MAX_QUEUED_WRITES)
    private var writer: Thread? = null
    private var unsentBytes = 0

    fun start(launch: () -> Process) {
        if (closed) return
        // 启动不能持锁，否则退出页面时主线程会等在这里。
        val shell = launch()
        synchronized(this) {
            if (!closed) {
                process = shell
                writer = thread(name = "coda-terminal-writer", isDaemon = true) { writeInput(shell) }
                return
            }
        }
        // 关闭发生在 launch 期间，不能依赖 Activity 再投递一次回调来收尾。
        destroy(shell)
    }

    /** 整次提交入队或拒绝，不截断命令。返回值只表示入队；写线程在 flush 后通知送达。 */
    @Synchronized
    fun enqueue(
        text: String,
        onResult: (Boolean) -> Unit,
    ): Boolean {
        // 字节预算包含正在写的那一块。编码前先按 UTF-16 长度拒绝超大粘贴。
        val available = MAX_INPUT_BYTES - unsentBytes
        if (writer == null || text.isEmpty() || text.length > available) return false
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.size > available || !outgoing.offer(Write(bytes, onResult))) return false
        unsentBytes += bytes.size
        return true
    }

    private fun writeInput(shell: Process) {
        while (!closed) {
            val input =
                try {
                    outgoing.take()
                } catch (_: InterruptedException) {
                    return
                }
            if (closed) return
            // 前台命令可能一直不读 stdin；管道操作期间绝不能持有会话锁。
            val sent =
                runCatching {
                    val stream = shell.outputStream
                    stream.write(input.bytes)
                    stream.flush()
                }.isSuccess
            synchronized(this) {
                if (closed) return
                unsentBytes -= input.bytes.size
                if (!sent) {
                    // 不能跳过失败的片段继续执行后面的命令。只报一次错，保留进程给 reader/close。
                    writer = null
                    outgoing.clear()
                    unsentBytes = 0
                }
            }
            input.onResult(sent)
            if (!sent) return
        }
    }

    /** 只有缓冲从空变为非空时才需要投递一次泵；旧 reader 不能占用新会话的泵。 */
    @Synchronized
    fun bufferOutput(chunk: String): Boolean {
        if (closed || chunk.isEmpty()) return false
        val schedule = incoming.isEmpty()
        // 主线程忙或标签隐藏时，只在攒满两批时压缩一次，避免每次 read 都搬动整块缓冲。
        if (chunk.length > MAX_INCOMING) {
            incoming.setLength(0)
        } else if (incoming.length + chunk.length > MAX_INCOMING * 2) {
            incoming.delete(0, retainedStart(incoming))
        }
        incoming.append(chunk, retainedStart(chunk), chunk.length)
        return schedule
    }

    private fun retainedStart(text: CharSequence): Int {
        val cut = text.length - MAX_INCOMING
        if (cut <= 0) return 0
        return if (text[cut].isLowSurrogate()) cut + 1 else cut
    }

    @Synchronized
    fun takeOutput(): String = incoming.substring(retainedStart(incoming)).also { incoming.setLength(0) }

    @Synchronized
    fun discardOutput() = incoming.setLength(0)

    override fun close() {
        val (shell, writing) =
            synchronized(this) {
                closed = true
                incoming.setLength(0)
                val shell = process ?: return
                process = null
                outgoing.clear()
                writer?.interrupt()
                writer = null
                shell to (unsentBytes > 0)
            }
        // 阻塞写可能持有流的锁，destroy/close 也会等这把锁，不能让关页的主线程等它。
        if (writing) {
            thread(name = "coda-terminal-close", isDaemon = true) { destroy(shell) }
        } else {
            destroy(shell)
        }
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

    companion object {
        const val MAX_INPUT_BYTES = 65_536
        const val MAX_QUEUED_WRITES = 128
        private const val MAX_INCOMING = 65_536
    }
}
