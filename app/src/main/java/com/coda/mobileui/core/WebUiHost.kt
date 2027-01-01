package com.coda.mobileui.core

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URL
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipInputStream

/**
 * 实验性 Web UI：运行时从 GitHub Release 拉取前端资产并本地承载。
 *
 * 设计约束：
 * - 前端不打进 APK（包体积已 80MB+），首次开启时下载 zip 到 filesDir/webui/，解压后由
 *   内置 HTTP 服务直接回源文件，浏览器访问 http://<局域网IP>:<端口>/。
 * - 后端不复用内核的 WebSocket RPC（那需要把 server 包编进内核，改动大），而是在本
 *   Host 内桥接 ZController 的既有 API：会话列表/消息/发送/停止，够"远程看与发"。
 * - 资产来源是本仓库（happy-everyday-everyweek/coda）的 Release 附件 coda-webui.zip；
 *   拉取走 GitHub API（匿名有速率限制，登录后用令牌；拿不到就用匿名）。
 * - 实验性：默认关闭，全部失败路径都要给用户明确的文字原因，不静默。
 */
object WebUiHost {
    /** 资产仓库：与本 App 同仓库，Release 附件名固定。 */
    private const val REPO = "happy-everyday-everyweek/coda"
    private const val ASSET_NAME = "coda-webui.zip"

    /** 本地资产根：filesDir/webui/。 */
    fun root(ctx: Context): File = File(ctx.filesDir, "webui")

    /** 解压后的静态文件目录：filesDir/webui/dist/。 */
    private fun distDir(ctx: Context): File = File(root(ctx), "dist")

    /** 版本戳：资产根下 version.txt，内容是 release tag。 */
    private fun versionFile(ctx: Context): File = File(root(ctx), "version.txt")

    /** 是否已下载过资产。 */
    fun isDownloaded(ctx: Context): Boolean = distDir(ctx).isDirectory && File(distDir(ctx), "index.html").isFile

    /** 已下载的版本；没有时为 null。 */
    fun downloadedVersion(ctx: Context): String? =
        runCatching { versionFile(ctx).readText().trim() }.getOrNull()?.takeIf { it.isNotEmpty() }

    // 由 start()/stop() 与 acceptLoop 写、连接 worker 与回调线程读，
    // 没有锁建立 happens-before，必须 volatile，否则会读到陈旧的 socket/池。
    @Volatile
    private var serverSocket: ServerSocket? = null
    private var running = AtomicBoolean(false)

    @Volatile
    private var boundPort: Int = 0

    @Volatile
    private var lastError: String? = null

    @Volatile
    private var lastStatus: String = "未启动"

    /** 连接处理池：固定 worker + 有界队列，拒绝时回 503，避免局域网把线程打爆。 */
    @Volatile
    private var connPool: ThreadPoolExecutor? = null

    /** /api/send 的共享超时调度器：单线程守护，取消即出队（OCR r9 medium）。 */
    private var sendTimeout: java.util.concurrent.ScheduledThreadPoolExecutor? = null

    /** 已移交所有权的连接（OCR r11）：stop 丢任务时必须兜底关 socket，否则 fd 泄漏。 */
    private val deferredSockets = java.util.Collections.synchronizedSet(mutableSetOf<java.net.Socket>())

    @Synchronized
    private fun sendTimeoutScheduler(): java.util.concurrent.ScheduledThreadPoolExecutor {
        sendTimeout?.takeIf { !it.isShutdown }?.let { return it }
        // OCR r12：宿主已停时拒绝再建——否则 post-stop 请求会造出一个
        // 没人 shutdown 的调度器（核心守护线程常驻到下一次 stop）。
        check(running.get()) { "WebUiHost 已停止" }
        return java.util.concurrent
            .ScheduledThreadPoolExecutor(1) { r ->
                Thread(r, "coda-webui-send-timeout").apply { isDaemon = true }
            }.also {
                it.removeOnCancelPolicy = true
                sendTimeout = it
            }
    }

    /**
     * 本次运行的访问凭据：32 字节随机值的十六进制。
     *
     * 服务绑全部网卡，`/api/state` 能读全部对话、`/api/send` 能驱动 agent 执行工具，
     * 没有凭据就等于把这两件事开放给同一局域网。每次启动重新生成，停止即失效。
     */
    @Volatile
    private var accessToken: String = ""

    /** 本次运行的访问凭据；未启动时为空。 */
    fun token(): String = accessToken

    /**
     * 带凭据的访问地址：浏览器首次用 `?token=` 换 cookie，之后不必再带。
     * 端口为 0 说明服务没起来。
     *
     * 主机按 URL 的 authority 规则写（IPv6 补方括号），否则展示出来的
     * `http://fd00::1:<port>/` 不是合法 URL，点开也打不开。
     */
    fun accessUrl(host: String): String =
        if (boundPort <= 0 || accessToken.isEmpty()) {
            ""
        } else {
            "http://${WebUiOrigin.urlHost(host)}:$boundPort/?${WebUiAuth.QUERY}=$accessToken"
        }

    private const val MAX_HEADER_LINE = 8 * 1024
    private const val MAX_HEADER_COUNT = 100
    private const val MAX_HEADER_BYTES = 32 * 1024
    private const val MAX_BODY_BYTES = 1 * 1024 * 1024
    private const val MAX_UNZIP_BYTES = 200L * 1024 * 1024
    private const val MAX_UNZIP_ENTRIES = 5_000

    /** 需要手动跟随的重定向状态码，含 303 See Other 与 308 Permanent Redirect（#423）。 */
    private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
    private const val MAX_UNZIP_ENTRY_BYTES = 50L * 1024 * 1024

    fun status(): String = lastStatus

    fun lastFailure(): String? = lastError

    fun port(): Int = boundPort

    // ---------------------------------------------------------------- 下载

    /**
     * 从 GitHub Release 拉取 Web UI 资产包并解压。
     *
     * 返回 null 表示成功，否则是失败原因。调用方负责放后台线程。
     */
    fun download(
        ctx: Context,
        onProgress: (String) -> Unit,
    ): String? {
        val token = runCatching { GitHub.token(ctx) }.getOrNull()
        val headers =
            mutableMapOf<String, String>(
                "User-Agent" to "Coda-Android",
                "Accept" to "application/vnd.github+json",
            )
        if (!token.isNullOrEmpty()) headers["Authorization"] = "Bearer $token"

        onProgress("查询最新 Release…")
        // 注意 releases/latest 不含预发行版，而 dev 预览包固定是 prerelease；
        // 用列表接口取第一个（GitHub 按 created_at 倒序），保证 dev-latest 也能命中。
        val releases =
            httpGetJsonArray(
                "https://api.github.com/repos/$REPO/releases?per_page=10",
                headers,
            ) ?: return "无法访问 GitHub API（网络受限或速率限制），可稍后重试"
        var found = false
        var assetUrl: String? = null
        var assetSize = 0L
        var assetDigest = ""
        var tag = ""
        for (i in 0 until releases.length()) {
            val rel = releases.optJSONObject(i) ?: continue
            val assets = rel.optJSONArray("assets") ?: continue
            for (j in 0 until assets.length()) {
                val a = assets.optJSONObject(j) ?: continue
                if (a.optString("name") == ASSET_NAME) {
                    found = true
                    tag = rel.optString("tag_name")
                    assetUrl = a.optString("url")
                    assetSize = a.optLong("size")
                    assetDigest = a.optString("digest")
                    break
                }
            }
            if (found) break
        }
        if (!found || assetUrl == null) {
            return "最近的 Release 里没有附件 $ASSET_NAME（构建端尚未上传）"
        }

        onProgress("下载 $ASSET_NAME（${assetSize / 1024}KB）…")
        val zip = File(root(ctx), ASSET_NAME)
        root(ctx).mkdirs()
        val dlError = httpDownload(assetUrl, zip, headers)
        if (dlError != null) {
            runCatching { zip.delete() }
            return dlError
        }
        // 供应链校验：大小与 GitHub 给出的 digest 必须一致，否则不进入解压。
        if (assetSize > 0 && zip.length() != assetSize) {
            zip.delete()
            return "下载不完整：期望 $assetSize 字节，实际 ${zip.length()} 字节"
        }
        // 缺 digest 一律拒绝（OCR #819）：旧 Release/镜像/被裁剪的 API 响应
        // 都可能不带 digest，放行等于完全不做完整性校验。
        if (!assetDigest.startsWith("sha256:")) {
            zip.delete()
            return "Release 未提供 sha256 digest，无法校验资产完整性，已拒绝安装"
        }
        run {
            val expected = assetDigest.removePrefix("sha256:")
            val actual = sha256(zip)
            if (!actual.equals(expected, ignoreCase = true)) {
                zip.delete()
                return "下载文件校验失败（sha256 不匹配）"
            }
        }
        onProgress("解压…")
        val staging = File(root(ctx), "dist.staging")
        deleteRecursive(staging)
        val unpackError = unzip(zip, staging)
        if (unpackError != null) {
            deleteRecursive(staging)
            return unpackError
        }
        // 解压完的目录可能套了一层 dist/，找 index.html 对齐
        val realRoot =
            locateIndexRoot(staging) ?: run {
                deleteRecursive(staging)
                return "资产包里没有 index.html，不是有效的 Web UI"
            }
        val finalDir = distDir(ctx)
        val backup = File(root(ctx), "dist.bak")
        deleteRecursive(backup)
        if (finalDir.exists() && !finalDir.renameTo(backup)) {
            deleteRecursive(staging)
            return "更新失败：无法备份旧 dist"
        }
        if (!realRoot.renameTo(finalDir)) {
            // 首次安装时根本没有旧 dist 可回滚，别报「已回滚旧版本」误导用户。
            val hadBackup = backup.exists()
            val rolledBack = if (hadBackup) backup.renameTo(finalDir) else true
            deleteRecursive(staging)
            return when {
                !hadBackup -> "更新失败：无法写入 dist（无旧版本可回滚）"
                rolledBack -> "更新失败：无法写入 dist，已回滚旧版本"
                else -> "更新失败：写入与回滚都失败，需重新下载"
            }
        }
        // 版本戳先写进新目录（OCR #819）：换入后再写失败会留下
        // 「报错但新版已上线」的分裂状态。写不进就回滚旧版。
        val stamped = runCatching { File(finalDir, "version.txt").writeText(tag) }.isSuccess
        if (!stamped) {
            deleteRecursive(finalDir)
            if (backup.exists()) backup.renameTo(finalDir)
            deleteRecursive(staging)
            return "更新失败：写入版本号失败，已回滚旧版本"
        }
        runCatching { versionFile(ctx).writeText(tag) }
            .onFailure { AppLog.w("WebUi", "写外层版本戳失败：${it.message}") }
        deleteRecursive(backup)
        deleteRecursive(staging)
        onProgress("就绪（$tag）")
        return null
    }

    /** 计算文件 sha256，用于 Release digest 校验。 */
    private fun sha256(file: File): String =
        try {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                }
            }
            digest.digest().joinToString("") { "%02x".format(it) }
        } catch (_: Throwable) {
            ""
        }

    /** 在解压目录里定位真正包含 index.html 的根（容忍 zip 套一层目录）。 */
    private fun locateIndexRoot(dir: File): File? {
        if (File(dir, "index.html").isFile) return dir
        dir.listFiles()?.filter { it.isDirectory }?.forEach { child ->
            if (File(child, "index.html").isFile) return child
        }
        return null
    }

    // ---------------------------------------------------------------- HTTP 服务

    /** 是否在运行。 */
    fun isRunning(): Boolean = running.get() && serverSocket?.isClosed == false

    /**
     * 启动 HTTP 服务。资产必须已就位（[isDownloaded]），否则返回失败原因。
     */
    @Synchronized
    fun start(ctx: Context): String? {
        if (isRunning()) return null
        if (!isDownloaded(ctx)) {
            return "Web UI 资产未下载，请先在设置里点「下载」"
        }
        lastError = null
        return try {
            // 每次启动换一份凭据：停止后旧链接立即失效，不会留下长期有效的入口。
            val fresh = ByteArray(32)
            java.security.SecureRandom().nextBytes(fresh)
            accessToken = fresh.joinToString("") { "%02x".format(it) }
            val ss = ServerSocket()
            ss.reuseAddress = true
            ss.bind(InetSocketAddress(0), 16)
            val pool =
                ThreadPoolExecutor(
                    4,
                    8,
                    60L,
                    TimeUnit.SECONDS,
                    ArrayBlockingQueue(64),
                    { runnable -> Thread(runnable, "coda-webui-conn").apply { isDaemon = true } },
                    ThreadPoolExecutor.AbortPolicy(),
                )
            serverSocket = ss
            connPool = pool
            boundPort = ss.localPort
            running.set(true)
            Thread({ acceptLoop(ss, pool, ctx.applicationContext) }, "coda-webui-http").apply {
                isDaemon = true
                start()
            }
            lastStatus = "运行中 · 端口 $boundPort"
            AppLog.i("WebUi", "HTTP 服务已启动：端口 $boundPort")
            null
        } catch (t: Throwable) {
            running.set(false)
            lastError = t.message ?: t.javaClass.simpleName
            lastStatus = "启动失败"
            runCatching { serverSocket?.close() }
            serverSocket = null
            connPool?.shutdownNow()
            connPool = null
            // 凭据与端口一并清（OCR #819）：token() 不能为没起来的服务
            // 广告一个看似可用的访问凭据。
            accessToken = ""
            boundPort = 0
            "端口绑定失败：$lastError"
        }
    }

    @Synchronized
    fun stop() {
        sendTimeout?.shutdownNow()
        sendTimeout = null
        // shutdownNow 丢掉在途超时与写回任务（OCR r11）：内核同时被拆时
        // 回调可能永远不来，这里兜底关闭全部已移交连接。
        synchronized(deferredSockets) {
            for (sock in deferredSockets) runCatching { sock.close() }
            deferredSockets.clear()
        }
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        connPool?.shutdownNow()
        connPool = null
        boundPort = 0
        accessToken = ""
        lastStatus = "已停止"
        AppLog.i("WebUi", "HTTP 服务已停止")
    }

    /**
     * 本机局域网地址列表，供界面展示访问入口。
     *
     * IPv4 排在前：它是浏览器与局域网设备兼容性最好的一种，展示地址取
     * `firstOrNull()`，不该让一台双栈机器的 IPv6 地址把 IPv4 顶掉。
     */
    fun localAddresses(): List<String> = interfaceHosts(includeLinkLocal = false)

    /**
     * 来源校验用的本机地址：在 [localAddresses] 之外补上 IPv6 链路本地地址。
     *
     * 链路本地地址（`fe80::/10`）只在本链路有效、必须带 zone 才能用，不适合当
     * 展示入口；但它确实是本机地址，浏览器从 `http://[fe80::…%25wlan0]:<port>/`
     * 发来的写请求不该被判成跨站。
     */
    private fun originHosts(): List<String> = interfaceHosts(includeLinkLocal = true)

    private fun interfaceHosts(includeLinkLocal: Boolean): List<String> {
        val v4 = mutableListOf<String>()
        val v6 = mutableListOf<String>()
        runCatching {
            val nis = java.net.NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            for (ni in nis) {
                if (!ni.isUp || ni.isLoopback) continue
                for (ia in ni.inetAddresses) {
                    // 回环、通配（0.0.0.0 / ::）、组播都不是可访问的入口。
                    if (ia.isLoopbackAddress || ia.isAnyLocalAddress || ia.isMulticastAddress) continue
                    val host = ia.hostAddress ?: continue
                    when {
                        ia is java.net.Inet4Address -> v4.add(host)
                        ia is java.net.Inet6Address && (includeLinkLocal || !ia.isLinkLocalAddress) -> v6.add(host)
                    }
                }
            }
        }
        return v4 + v6
    }

    private fun acceptLoop(
        ss: ServerSocket,
        pool: ThreadPoolExecutor,
        appCtx: Context,
    ) {
        while (running.get()) {
            val socket =
                try {
                    ss.accept()
                } catch (_: Throwable) {
                    break
                }
            try {
                pool.execute { runCatching { handle(socket, appCtx) } }
            } catch (_: java.util.concurrent.RejectedExecutionException) {
                // 队列满时直接回 503 并关闭，形成背压，而不是无限建线程。
                runCatching {
                    socket.getOutputStream().write(
                        "HTTP/1.1 503 Service Unavailable\r\nConnection: close\r\nContent-Length: 0\r\n\r\n"
                            .toByteArray(),
                    )
                }
                runCatching { socket.close() }
            }
        }
        // 退出必须收干净（OCR #819）：accept 瞬时失败而 socket 还开着时，
        // 只翻 running 会让下次 start 再建一套池与端口，旧的线程/端口全泄漏。
        runCatching { ss.close() }
        pool.shutdownNow()
        synchronized(this) {
            // 只有仍持有共享状态时才复位：stop() 后紧接着的新 start() 若已装好
            // 新的 socket/池/凭据，这里无条件清零会留下「运行中却报已停止」的死服务。
            if (serverSocket === ss) {
                running.set(false)
                serverSocket = null
                connPool = null
                boundPort = 0
                accessToken = ""
                lastStatus = "已停止"
            }
        }
    }

    // ---------------------------------------------------------------- 请求处理

    private val main by lazy { Handler(Looper.getMainLooper()) }

    private fun handle(
        socket: java.net.Socket,
        appCtx: Context,
    ) {
        socket.soTimeout = 15_000
        // 异步响应分支把关闭权交给回调/定时器；其余路径由 finally 统一关闭。
        var deferredSocket = false
        try {
            val s = socket
            val input = BufferedInputStream(s.getInputStream())
            val output = s.getOutputStream()
            val requestLine =
                try {
                    readLine(input) ?: return
                } catch (_: HeaderTooLarge) {
                    respondJson(output, JSONObject().put("error", "请求头过大"), 431)
                    return
                }
            val parts = requestLine.trim().split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val rawPath = parts[1]
            // 读完头部（Content-Length 需要它），同时限制行数、总字节与单行长度。
            var contentLength = 0
            var headerCount = 0
            var headerBytes = 0
            var authorization: String? = null
            var cookieHeader: String? = null
            var originHeader: String? = null
            while (true) {
                val line =
                    try {
                        readLine(input) ?: return
                    } catch (_: HeaderTooLarge) {
                        respondJson(output, JSONObject().put("error", "请求头过大"), 431)
                        return
                    }
                if (line.isEmpty()) break
                headerCount++
                headerBytes += line.length
                if (headerCount > MAX_HEADER_COUNT || headerBytes > MAX_HEADER_BYTES) {
                    respondJson(output, JSONObject().put("error", "请求头过大"), 431)
                    return
                }
                val idx = line.indexOf(':')
                if (idx <= 0) continue
                val name = line.substring(0, idx).trim().lowercase()
                val value = line.substring(idx + 1).trim()
                when (name) {
                    "content-length" -> contentLength = value.toIntOrNull() ?: 0
                    "authorization" -> authorization = value
                    "cookie" -> cookieHeader = value
                    "origin" -> originHeader = value
                }
            }
            if (contentLength < 0 || contentLength > MAX_BODY_BYTES) {
                respondJson(output, JSONObject().put("error", "请求体过大"), 413)
                return
            }
            // 凭据校验在读 body 之前：没有凭据的请求连请求体都不该被读进内存。
            val queryToken =
                rawPath
                    .substringAfter('?', "")
                    .split('&')
                    .firstOrNull { it.startsWith("${WebUiAuth.QUERY}=") }
                    ?.substringAfter('=')
                    ?.takeIf { it.isNotEmpty() }
            if (!WebUiAuth.authorized(accessToken, authorization, queryToken, cookieHeader)) {
                respondJson(output, JSONObject().put("error", "需要访问凭据"), 401)
                return
            }
            // 跨站写操作一律拒绝：本机浏览器里的任意网页都可能向局域网端口发 POST。
            if (method != "GET" && method != "HEAD" && originHeader != null) {
                // Origin: null（沙箱 iframe、data:/file: 页面、隐私浏览器）与
                // 解析失败的 Origin 一律不可信（#773 fail-closed）：旧实现把
                // null 当本机，跨站写防护对这些来源形同虚设。
                // 主机比较统一走 WebUiOrigin：IPv6 字面量在 URI 里带方括号、
                // 且有多种等价写法，字符串直接比会把 http://[::1]:port/ 判成跨站。
                if (!WebUiOrigin.isLocalOrigin(originHeader) { originHosts() }) {
                    respondJson(output, JSONObject().put("error", "跨站请求被拒绝"), 403)
                    return
                }
            }
            val path = rawPath.substringBefore('?')
            val body =
                if (contentLength > 0) {
                    val buf = ByteArray(contentLength)
                    var read = 0
                    while (read < contentLength) {
                        val n = input.read(buf, read, contentLength - read)
                        if (n <= 0) break
                        read += n
                    }
                    // 提前 EOF（上传被截断）时不能拿半截 body 继续处理：
                    // /api/send 会把截断的 JSON 解析成空 text，客户端还误以为请求成功。
                    if (read != contentLength) {
                        respondJson(output, JSONObject().put("error", "请求体不完整"), 400)
                        return
                    }
                    String(buf, 0, read, Charsets.UTF_8)
                } else {
                    ""
                }

            when {
                method == "GET" && path == "/api/state" -> {
                    respondJson(output, stateJson(appCtx))
                }

                method == "POST" && path == "/api/send" -> {
                    // 异步响应接管 socket：finally 不得在 handler 返回时关闭连接，
                    // 否则回调写回必然落在已关闭的流上（#774）。
                    // 旗标只在所有权真正移交时置位（见下）：校验早退路径
                    // 仍由 finally 统一关闭，否则每个被拒请求都泄漏 fd（OCR r9）。
                    val msg = runCatching { JSONObject(body).optString("text") }.getOrDefault("")
                    if (msg.isBlank()) {
                        respondJson(output, JSONObject().put("error", "text 不能为空"))
                        return
                    }
                    // OCR r12：stop() 之后进来的请求不能走异步移交——工厂会新建
                    // 一个没人 shutdown 的调度器，请求还会打到已拆的内核上，
                    // socket 要干等 30s 超时。已停直接 503，由 finally 关闭。
                    if (!running.get()) {
                        respondJson(output, JSONObject().put("error", "服务已停止"), 503)
                        return
                    }
                    // 发送结果异步写回（#774）：latch.await 会把连接 worker 占住最长 30s，
                    // 4核/8max 的池被几个卡顿发送占满后 /api/state 与静态资源全被 503。
                    // 改成回调里写响应，worker 立即归还；超时由共享调度器兜底，同样不占
                    // worker。一次性旗标、超时与写回细节统一在 DeferredResponder。
                    val responder =
                        DeferredResponder(this, s, output, "coda-webui-send-write", "发送响应写回失败")
                    // 控制器校验也在主线程异步完成，此刻就移交给回调/定时器。
                    deferredSocket = true
                    responder.begin()
                    // stop() 可能恰好在此刻关掉调度器（OCR r11）：无法安排超时就直接回
                    // 503（responder 已写回）并结束，别把连接晾着。
                    val armed =
                        responder.armTimeout(
                            { respondJson(output, JSONObject().put("error", "发送超时"), 504) },
                        )
                    if (!armed) return
                    responder.onController(appCtx, "发送失败") { zc ->
                        if (zc.running) {
                            responder.respond { respondJson(output, JSONObject().put("error", "Agent 正在运行中，请先停止")) }
                            return@onController
                        }
                        if (!zc.runtime.isRunning) {
                            responder.respond {
                                respondJson(output, JSONObject().put("error", "内核未就绪").put("kernelReady", false), 503)
                            }
                            return@onController
                        }
                        // 同一个主线程任务固定目标；send 内同步校验、解析模型并提交，重试沿用该快照。
                        val sid = zc.currentSessionId
                        zc.send(msg, expectedSessionId = sid) { ok, err ->
                            responder.respond {
                                if (ok) {
                                    respondJson(output, JSONObject().put("ok", true))
                                } else {
                                    respondJson(output, JSONObject().put("error", err.ifEmpty { "发送失败" }), 502)
                                }
                            }
                        }
                    }
                }

                method == "POST" && path == "/api/stop" -> {
                    // 停止结果异步回写：stop 回调（经 mainHandler 派发）带回 ok=false
                    // 与原因，必须直接回传，否则客户端拿不到失败、界面会以为已经停了
                    // （此前丢弃回调、恒回 ok，正是本分支被审查指出的问题）。
                    val responder =
                        DeferredResponder(this, s, output, "coda-webui-stop-write", "停止响应写回失败")
                    // 校验通过，所有权移交给回调/超时：finally 不再关这个 socket。
                    deferredSocket = true
                    responder.begin()
                    // 回调迟迟不回时兜底，别把连接 worker 占死（同 /api/send 的超时策略）。
                    val armed =
                        responder.armTimeout(
                            { respondJson(output, JSONObject().put("error", "停止超时"), 504) },
                        )
                    if (!armed) return
                    responder.onController(appCtx, "停止失败") { zc ->
                        // 检查与停止同一个主线程步骤；没有进行中的回合视为已停止。
                        if (!zc.runtime.isRunning || !zc.running) {
                            responder.respond { respondJson(output, JSONObject().put("ok", true).put("stopped", false)) }
                            return@onController
                        }
                        zc.stop { ok, err ->
                            responder.respond {
                                when {
                                    ok -> {
                                        respondJson(
                                            output,
                                            JSONObject().put("ok", true).put("stopped", true),
                                        )
                                    }

                                    // 内核已退出 / 本就没有会话：终态已满足，按成功回，
                                    // 不弹「停止失败」（停止应当是幂等的）。
                                    isNothingToStop(err) -> {
                                        respondJson(
                                            output,
                                            JSONObject().put("ok", true).put("stopped", false),
                                        )
                                    }

                                    else -> {
                                        respondJson(
                                            output,
                                            JSONObject().put("error", err.ifEmpty { "停止失败" }),
                                            503,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // 以下 4 个多会话路由（/api/session/new、/api/session/open/{id}、
                // /api/sessions、/api/messages）目前**没有任何前端调用方**：随包的
                // webui/index.html 只用 /api/state、/api/send、/api/stop。
                // 它们是已实现、未接线的预留能力（#1102 A6）——接会话切换 UI 时直接用，
                // 删之前先确认没有别处在用；要动就一起改 webui/index.html。
                method == "POST" && path == "/api/session/new" -> {
                    // newSession/openSession 都是异步回调（回调在主线程），原先直接回
                    // ok:true 会把内核侧的失败伪装成成功；改走 DeferredResponder 回传结果。
                    val responder =
                        DeferredResponder(this, s, output, "coda-webui-session-write", "会话响应写回失败")
                    deferredSocket = true
                    responder.begin()
                    val armed =
                        responder.armTimeout(
                            { respondJson(output, JSONObject().put("error", "操作超时"), 504) },
                        )
                    if (!armed) return
                    responder.onController(appCtx, "新建会话失败", startKernel = true) { zc ->
                        // 先固定切换代际；慢盘解析期间 UI 的新选择不能被迟到的 create 覆盖。
                        val request = zc.prepareNewSession()
                        val generation = zc.runtime.generation
                        val pool = checkNotNull(connPool) { "服务已停止" }
                        pool.execute {
                            val workspace =
                                runCatching { zc.workspacePath() }.getOrElse {
                                    responder.fail(it, "新建会话失败")
                                    return@execute
                                }
                            responder.onController(appCtx, "新建会话失败") { controller ->
                                check(controller.runtime.generation == generation && controller.runtime.isRunning) { "内核未就绪" }
                                controller.newSession(workspaceOverride = workspace, request = request) { ok, err ->
                                    responder.respond {
                                        if (ok) {
                                            respondJson(output, JSONObject().put("ok", true))
                                        } else {
                                            respondJson(output, JSONObject().put("error", err.ifEmpty { "新建会话失败" }), 502)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                method == "POST" && path.startsWith("/api/session/open/") -> {
                    val sid = path.removePrefix("/api/session/open/")
                    // openSession 同为异步回调，失败（内核未就绪/订阅失败）必须回传。
                    val responder =
                        DeferredResponder(this, s, output, "coda-webui-session-write", "会话响应写回失败")
                    deferredSocket = true
                    responder.begin()
                    val armed =
                        responder.armTimeout(
                            { respondJson(output, JSONObject().put("error", "操作超时"), 504) },
                        )
                    if (!armed) return
                    responder.onController(appCtx, "打开会话失败", startKernel = true) { zc ->
                        zc.openSession(sid) { ok ->
                            responder.respond {
                                if (ok) {
                                    respondJson(output, JSONObject().put("ok", true))
                                } else {
                                    respondJson(output, JSONObject().put("error", "打开会话失败"), 502)
                                }
                            }
                        }
                    }
                }

                method == "GET" && path == "/api/sessions" -> {
                    val zc = ZController.get(appCtx)
                    val arr = JSONArray()
                    // toList() 先做快照：主线程可能在迭代中改写列表，锁实例对象
                    // 挡不住它（写方不持有这把锁），拷贝才是真实的隔离手段。
                    zc.sessions.toList().forEach { si ->
                        arr.put(
                            JSONObject()
                                .put("id", si.id)
                                .put("title", si.title)
                                .put("updatedAt", si.updatedAt)
                                .put("active", si.id == zc.currentSessionId),
                        )
                    }
                    respondJson(output, JSONObject().put("sessions", arr))
                }

                method == "GET" && path.startsWith("/api/messages") -> {
                    val zc = ZController.get(appCtx)
                    // 无尾斜杠时 removePrefix 不命中，旧写法会把整个路径当 sid，永远查不到消息。
                    val tail = path.removePrefix("/api/messages").trimStart('/')
                    val sid = tail.ifEmpty { zc.currentSessionId }
                    val arr = JSONArray()
                    // 非当前会话先回空：客户端用 /api/session/open 切换后由轮询拉到。
                    // 消息列表同样用快照迭代，避免主线程并发写导致 CME。
                    if (sid != null && sid == zc.currentSessionId) {
                        zc.messages.toList().forEach { m ->
                            arr.put(
                                JSONObject()
                                    .put("id", m.id)
                                    .put("role", m.role)
                                    .put("text", m.text())
                                    .put("ts", m.createdAt),
                            )
                        }
                    }
                    respondJson(output, JSONObject().put("messages", arr))
                }

                method == "GET" && path.startsWith("/api/") -> {
                    respondJson(output, JSONObject().put("error", "not found"), 404)
                }

                // 其余 GET 一律走静态文件（含 SPA fallback），其它方法不支持。
                method == "GET" -> {
                    serveStatic(output, distDir(appCtx), path)
                }

                else -> {
                    respondJson(output, JSONObject().put("error", "method not allowed"), 405)
                }
            }
        } finally {
            if (!deferredSocket) runCatching { socket.close() }
        }
    }

    /** 汇总状态：会话、运行态、模型。 */
    private fun stateJson(appCtx: Context): JSONObject {
        val zc = ZController.get(appCtx)
        val out = JSONObject()
        // 与其它读接口一致：快照拷贝隔离主线程的并发写。
        val snapshot = zc.messages.toList()
        // 内核还没起来时 send 会返回 503、newSession 会等待启动，网页端必须能看见，
        // 否则用户点发送后没反应会以为坏了。
        out.put("kernelReady", zc.runtime.isRunning)
        out.put("running", zc.running)
        out.put("sessionId", zc.currentSessionId ?: "")
        val model = zc.currentModel
        if (model != null) {
            out.put("model", JSONObject().put("provider", model.first).put("id", model.second))
        }
        val msgs = JSONArray()
        snapshot.takeLast(200).forEach { m ->
            msgs.put(
                JSONObject()
                    .put("id", m.id)
                    .put("role", m.role)
                    .put("text", m.text())
                    .put("ts", m.createdAt),
            )
        }
        out.put("messages", msgs)
        return out
    }

    // ---------------------------------------------------------------- 静态文件

    /**
     * 请求路径 percent-decode（#850）。
     *
     * 浏览器把文件名里的空格、中文等编码成 %XX，磁盘上的名字是解码后的原文，
     * 不解码就会 404。路径里的 '+' 是字面量（RFC 3986），不能按 query 的
     * form 规则解成空格；非法转义返回 null，由调用方回 400。
     *
     * 解码后的控制字符（`%00` → NUL）必须一并拒绝：`canonicalFile` 遇到内嵌 NUL
     * 会抛未捕获的 IOException，连接被静默丢弃而不是回 400；字面控制字符同样
     * 不能进文件名，所以统一按「非法」处理。
     */
    internal fun decodePath(path: String): String? =
        try {
            val decoded = java.net.URLDecoder.decode(path.replace("+", "%2B"), "UTF-8")
            decoded.takeUnless { it.any { c -> c.code < 0x20 || c.code == 0x7F } }
        } catch (_: IllegalArgumentException) {
            // 只吞 URLDecoder 对畸形转义抛的 IllegalArgumentException；
            // 不吞 runCatching 会掩盖的 Error（OOM/StackOverflow 等），让它们照常传播。
            null
        }

    internal fun serveStatic(
        output: java.io.OutputStream,
        root: File,
        path: String,
    ) {
        val decoded = decodePath(path)
        if (decoded == null) {
            respond(output, "bad request".toByteArray(), "text/plain", 400)
            return
        }
        // 必须先解码再做 canonical 包含校验：%2e%2e 解码后才是越界的 ..，
        // 顺序反了校验就对编码过的穿越路径失效。
        val rel = decoded.trimStart('/').ifEmpty { "index.html" }
        val rootCanonical = root.canonicalFile
        var file = File(root, rel).canonicalFile
        if (!file.path.startsWith(rootCanonical.path + File.separator)) {
            respond(output, "forbidden".toByteArray(), "text/plain", 403)
            return
        }
        if (!file.isFile) {
            // SPA fallback：客户端路由（/settings 等）与深层页刷新在磁盘上没有对应文件，
            // 直接 404 会让页面打不开。带扩展名的请求仍按缺失资源处理，避免把 404 的
            // js/css 请求回成 HTML 让浏览器报 MIME 错（#419）。
            val looksLikeAsset = rel.substringAfterLast('/').contains('.')
            val index = File(rootCanonical, "index.html")
            if (looksLikeAsset || !index.isFile) {
                respond(output, "not found".toByteArray(), "text/plain", 404)
                return
            }
            file = index
        }
        val mime =
            when (file.extension.lowercase()) {
                "html" -> "text/html; charset=utf-8"
                "js", "mjs" -> "text/javascript; charset=utf-8"
                "css" -> "text/css; charset=utf-8"
                "svg" -> "image/svg+xml"
                "png" -> "image/png"
                "ico" -> "image/x-icon"
                "json" -> "application/json"
                "woff2" -> "font/woff2"
                "map" -> "application/json"
                else -> "application/octet-stream"
            }
        respondFile(output, file, mime)
    }

    /** 已打开、长度与内容来自同一个 inode 的静态文件。 */
    internal class OpenedFile(
        val input: InputStream,
        val length: Long,
    )

    /**
     * 打开静态文件，并从同一个 inode 取长度（#852）。
     *
     * `file.length()` 是另一次 stat：它与随后的 open 之间文件可能已被换走
     * （资源更新把 `dist` 改名成 `dist.bak`）或删除。先 open、再用
     * `channel.size()` 取长度，声明长度与真正读到的字节就必然出自同一份文件。
     * 打不开返回 null，由调用方明确报错，而不是先发 200 头。
     */
    internal fun openStaticFile(file: File): OpenedFile? {
        val input =
            try {
                java.io.FileInputStream(file)
            } catch (t: java.io.IOException) {
                AppLog.w("WebUi", "静态文件打不开：${file.name}：${t.message}")
                return null
            }
        return try {
            OpenedFile(input, input.channel.size())
        } catch (t: java.io.IOException) {
            runCatching { input.close() }
            AppLog.w("WebUi", "静态文件取长度失败：${file.name}：${t.message}")
            null
        }
    }

    /**
     * 流式回文件：Content-Length 与正文出自同一个已打开的文件，正文按 64KB 分块拷贝。
     * 原先 readBytes() 把整个文件（含数 MB 的 JS bundle）读进内存，
     * 多客户端轮询时持续产生分配与 GC 压力（#418）。
     *
     * 长度不能先 `file.length()` 再打开（#852）：资源更新正好落在两步之间时，
     * 头里声明 N 字节、状态 200，body 却是空的，浏览器按长度判失败，JS/CSS
     * 一直到刷新前都是坏的。现在先打开、成功后才发 200 头；打不开就直接报错。
     */
    internal fun respondFile(
        output: java.io.OutputStream,
        file: File,
        mime: String,
    ) {
        val opened = openStaticFile(file)
        if (opened == null) {
            // 打开失败（文件刚被换走/删除/不可读）：明确报错。
            // 这里若还发 200 + 0 字节正文，就是本 issue 要消灭的半截响应。
            if (file.isFile) {
                respond(output, "read failed".toByteArray(), "text/plain", 500)
            } else {
                respond(output, "not found".toByteArray(), "text/plain", 404)
            }
            return
        }
        var written = 0L
        opened.input.use { input ->
            output.write(responseHead(200, mime, opened.length).toByteArray(Charsets.ISO_8859_1))
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n =
                    try {
                        input.read(buf)
                    } catch (t: java.io.IOException) {
                        // 头已发出，状态码改不回来了：记下实况，让连接以
                        // 「正文短于声明长度」结束，客户端能明确判失败而不是半截渲染。
                        AppLog.w("WebUi", "静态文件正文读取中断：${file.name}（已写 $written/${opened.length}）：${t.message}")
                        break
                    }
                if (n <= 0) break
                output.write(buf, 0, n)
                written += n
            }
            output.flush()
        }
        if (written != opened.length) {
            AppLog.w("WebUi", "静态文件响应长度不符：${file.name} 声明 ${opened.length} 字节，实写 $written 字节")
        }
    }

    // ---------------------------------------------------------------- HTTP 工具

    private fun respond(
        output: java.io.OutputStream,
        body: ByteArray,
        mime: String,
        code: Int,
    ) {
        output.write(responseHead(code, mime, body.size.toLong()).toByteArray(Charsets.ISO_8859_1))
        output.write(body)
        output.flush()
    }

    /** 响应头构造，字节响应与流式文件响应共用，避免两处漂移。 */
    private fun responseHead(
        code: Int,
        mime: String,
        length: Long,
    ): String {
        val reason =
            when (code) {
                200 -> "OK"

                400 -> "Bad Request"

                401 -> "Unauthorized"

                403 -> "Forbidden"

                404 -> "Not Found"

                405 -> "Method Not Allowed"

                413 -> "Payload Too Large"

                431 -> "Request Header Fields Too Large"

                // 静态文件打开后读失败（#852）：状态行要有可辨识的原因，别落到 else 的 "Error"。
                500 -> "Internal Server Error"

                // 502/504 是发送失败与发送超时（OCR low #827）：原来都落到 else 的
                // "Error"，状态行变成 `HTTP/1.1 504 Error`，devtools 与代理里看不出所以然。
                502 -> "Bad Gateway"

                503 -> "Service Unavailable"

                504 -> "Gateway Timeout"

                else -> "Error"
            }
        // 首次带 ?token= 进来时把凭据写进 cookie，之后前端的 fetch 就不必再带 token。
        // HttpOnly 让页面脚本读不到，SameSite=Lax 挡住跨站 POST 自动携带。
        val cookie =
            if (code == 200 && accessToken.isNotEmpty()) {
                "Set-Cookie: ${WebUiAuth.COOKIE_NAME}=$accessToken; Path=/; HttpOnly; SameSite=Lax\r\n"
            } else {
                ""
            }
        return "HTTP/1.1 $code $reason\r\n" +
            "Content-Type: $mime\r\n" +
            "Content-Length: $length\r\n" +
            cookie +
            "Connection: close\r\n\r\n"
    }

    private fun respondJson(
        output: java.io.OutputStream,
        json: JSONObject,
        code: Int = 200,
    ) {
        respond(output, json.toString().toByteArray(Charsets.UTF_8), "application/json; charset=utf-8", code)
    }

    /** 一次异步响应的统一超时时长（/api/send 与 /api/stop 共用，避免两处硬编码漂移）。 */
    private const val DEFERRED_RESPONSE_TIMEOUT_SECONDS = 30L

    /** 停止时这些原因代表「本来就没有可停的东西」，终态已满足，按成功处理（幂等）。 */
    private const val ERR_CORE_NOT_RUNNING = "核心未运行"

    private const val ERR_NO_SESSION = "无会话"

    // 提到常量，避免行为被内核/控制器侧的中文文案悄悄改掉。
    private fun isNothingToStop(err: String): Boolean = err.contains(ERR_CORE_NOT_RUNNING) || err.contains(ERR_NO_SESSION)

    /**
     * 一次异步响应的写回句柄（/api/send 与 /api/stop 共用）。
     *
     * 内部持有 responded 一次性旗标与 timeoutFuture，调用方无需关心「先 schedule
     * 再 respond」的顺序约束，超时时长也只有 DEFERRED_RESPONSE_TIMEOUT_SECONDS 一处。
     * respond 保证回调与超时竞态时只写一次，取消未到期的超时任务，并在写完后移除、
     * 关闭 socket。回调经 mainHandler.post 派发到主线程，直接写 socket 会抛
     * NetworkOnMainThreadException（客户端只见断连不见响应），所以写回一律回连接池
     * 执行；池满/已停时退到 daemon 线程，保证响应必达且不拖住进程退出。
     *
     * 注：这是 object 里的嵌套类（object 不允许 inner class），因此显式持有 host 引用
     * 来访问 deferredSockets / connPool / sendTimeoutScheduler 等宿主成员。
     */
    private class DeferredResponder(
        private val host: WebUiHost,
        private val socket: java.net.Socket,
        private val output: java.io.OutputStream,
        private val threadName: String,
        private val logPrefix: String,
    ) {
        private val responded =
            java.util.concurrent.atomic
                .AtomicBoolean(false)

        // armTimeout 在 HTTP worker 线程写、respond 可能在 OkHttp 回调/主线程/调度器
        // 线程读；没有内存屏障时可能读到陈旧的 null，导致漏掉 cancel(false)。
        // 影响有限（responded 保证超时最终只是空转），但会白白占着单线程调度器 30s。
        @Volatile
        private var timeoutFuture: java.util.concurrent.ScheduledFuture<*>? = null

        /** 所有权移交：加入待关闭集合（调用方同时把局部 deferredSocket 置 true）。 */
        fun begin() {
            host.deferredSockets.add(socket)
        }

        /**
         * 安排超时兜底：到点按 [onTimeout] 写回。调度器不可用（宿主正在停）时直接
         * 回 503；返回 false 时调用方应立即结束、不要再发起真正的动作。
         */
        fun armTimeout(onTimeout: () -> Unit): Boolean {
            timeoutFuture =
                runCatching {
                    host.sendTimeoutScheduler().schedule(
                        { respond(onTimeout) },
                        WebUiHost.DEFERRED_RESPONSE_TIMEOUT_SECONDS,
                        TimeUnit.SECONDS,
                    )
                }.getOrElse {
                    respond { host.respondJson(output, JSONObject().put("error", "服务已停止"), 503) }
                    return false
                }
            return true
        }

        fun fail(
            t: Throwable,
            fallback: String,
        ) {
            respond { host.respondJson(output, JSONObject().put("error", t.message ?: fallback), 502) }
        }

        /** 热核也必须排入主线程；超时或服务关闭后，不补做尚未执行的操作。 */
        fun onController(
            appCtx: Context,
            failure: String,
            startKernel: Boolean = false,
            action: (ZController) -> Unit,
        ) {
            fun dispatch() {
                if (responded.get() || socket.isClosed) return
                try {
                    val zc = ZController.get(appCtx)
                    if (startKernel && !zc.runtime.isRunning) {
                        zc.ensureStarted { ok, msg ->
                            if (ok) {
                                onController(appCtx, failure, action = action)
                            } else {
                                // 已知启动失败，不等超时，也不把内部路径等启动细节写回 HTTP。
                                AppLog.w("WebUi", "内核启动失败：$msg")
                                respond { host.respondJson(output, JSONObject().put("error", failure), 503) }
                            }
                        }
                    } else {
                        action(zc)
                    }
                } catch (t: Throwable) {
                    fail(t, failure)
                }
            }
            // ensureStarted 的主线程回调直接继续，不再跨一次消息队列让 UI 切换插队。
            if (Looper.myLooper() == Looper.getMainLooper()) dispatch() else host.main.post { dispatch() }
        }

        /** 独占一次写回：与超时竞态时只生效一次。 */
        fun respond(block: () -> Unit) {
            if (!responded.compareAndSet(false, true)) return
            timeoutFuture?.cancel(false)
            val write =
                Runnable {
                    runCatching(block).onFailure { AppLog.w("WebUi", "$logPrefix：${it.message}") }
                    host.deferredSockets.remove(socket)
                    runCatching { socket.close() }
                }
            val dispatched =
                runCatching { host.connPool?.execute(write) ?: throw IllegalStateException("no pool") }
            if (dispatched.isFailure) Thread(write, threadName).apply { isDaemon = true }.start()
        }
    }

    /** 请求头超限：由 handle 转成 431 并断开，不再继续读。 */
    private class HeaderTooLarge : Exception()

    private fun readLine(
        input: InputStream,
        limit: Int = MAX_HEADER_LINE,
    ): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) break
            if (b != '\r'.code) {
                if (sb.length >= limit) throw HeaderTooLarge()
                sb.append(b.toChar())
            }
        }
        return sb.toString()
    }

    private fun httpGetJsonArray(
        url: String,
        headers: Map<String, String>,
    ): JSONArray? =
        try {
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = 15000
            conn.readTimeout = 20000
            headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
            if (conn.responseCode != 200) {
                conn.disconnect()
                null
            } else {
                val text = conn.inputStream.bufferedReader().readText()
                conn.disconnect()
                JSONArray(text)
            }
        } catch (_: Throwable) {
            null
        }

    /**
     * 下载 Release 附件。返回 null 表示成功；其余为具体失败原因。
     *
     * 重定向必须手动跟随：HttpURLConnection 自动跟随时会剥掉 Authorization 头，
     * 而 GitHub Release 的下载 URL 一定 302 到对象存储——第一跳必须带鉴权，
     * 第二跳（对象存储签名 URL）绝不能再带（带了反而 400）。
     */
    private fun httpDownload(
        url: String,
        target: File,
        headers: Map<String, String>,
        depth: Int = 0,
    ): String? {
        if (depth > 5) return "重定向次数过多"
        return try {
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = 20000
            conn.readTimeout = 60000
            conn.instanceFollowRedirects = false
            // Release 附件的 API url 需要显式 Accept 才返回二进制
            conn.setRequestProperty("Accept", "application/octet-stream")
            headers.forEach { (k, v) ->
                if (k != "Accept") conn.setRequestProperty(k, v)
            }
            val code = conn.responseCode
            // 303/308 同样是重定向：漏判时会落进下面的 code!=200 分支，
            // 用户只看到误导性的 "HTTP 308"，真实原因是没跟随（#423）。
            if (code in REDIRECT_CODES) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank()) return "下载重定向失败（无 Location）"
                // 对象存储的签名 URL 自带凭证，任何一跳的目标都不得携带 GitHub 的
                // Authorization——带了会被 S3 判为签名错误。下一跳只留 UA。
                val nextHeaders = mapOf("User-Agent" to "Coda-Android")
                return httpDownload(loc, target, nextHeaders, depth + 1)
            }
            if (code != 200) {
                // 非 200 也要消费 errorStream 并断开，否则底层 socket 不回收（#423）。
                runCatching { conn.errorStream?.use { it.readBytes() } }
                conn.disconnect()
                return "下载失败（HTTP $code）"
            }
            conn.inputStream.use { input ->
                FileOutputStream(target).use { out -> input.copyTo(out, 64 * 1024) }
            }
            conn.disconnect()
            if (target.length() <= 0) "下载的文件是空的" else null
        } catch (t: Throwable) {
            runCatching { target.delete() }
            t.message ?: "下载异常"
        }
    }

    /** 解压 zip 到目标目录；条目路径越界直接跳过。返回 null 表示成功。 */
    internal fun unzip(
        zip: File,
        target: File,
    ): String? =
        try {
            target.mkdirs()
            var total = 0L
            var entries = 0
            ZipInputStream(java.io.FileInputStream(zip).buffered()).use { zis ->
                val root = target.canonicalFile
                // #853：缓冲提到条目循环外，整次解包只分配一次。旧实现每个条目都
                // ByteArray(64 * 1024)，上限 5000 个条目就是 5000 次 64KB 分配，
                // 解包期间的 GC 抖动正来自这里。
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val e = zis.nextEntry ?: break
                    entries++
                    if (entries > MAX_UNZIP_ENTRIES) throw IllegalStateException("压缩包条目过多")
                    val out = File(root, e.name).canonicalFile
                    if (!out.path.startsWith(root.path + File.separator)) {
                        zis.closeEntry()
                        continue
                    }
                    if (e.isDirectory) {
                        out.mkdirs()
                    } else {
                        out.parentFile?.mkdirs()
                        var entryBytes = 0L
                        FileOutputStream(out).use { output ->
                            while (true) {
                                val read = zis.read(buffer)
                                if (read < 0) break
                                entryBytes += read
                                total += read
                                if (entryBytes > MAX_UNZIP_ENTRY_BYTES || total > MAX_UNZIP_BYTES) {
                                    throw IllegalStateException("压缩包解压后过大")
                                }
                                output.write(buffer, 0, read)
                            }
                        }
                    }
                    zis.closeEntry()
                }
            }
            null
        } catch (t: Throwable) {
            runCatching { deleteRecursive(target) }
            t.message ?: "解压失败"
        }

    private fun deleteRecursive(file: File) {
        if (file.isDirectory) file.listFiles()?.forEach { deleteRecursive(it) }
        runCatching { file.delete() }
    }
}
