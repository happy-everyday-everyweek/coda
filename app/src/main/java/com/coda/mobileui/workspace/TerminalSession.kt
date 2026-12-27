package com.coda.mobileui.workspace

/** 一次终端启动的进程所有者。主线程关闭与工作线程启动可以按任意顺序完成。 */
internal class TerminalSession : AutoCloseable {
    @Volatile
    private var closed = false

    // reader 追加输出前也要检查这个身份；关闭时先置空，再释放资源。
    @Volatile
    var process: Process? = null
        private set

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

    override fun close() {
        val shell =
            synchronized(this) {
                closed = true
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
}
