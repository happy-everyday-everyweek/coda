package com.coda.mobileui.core

import android.content.Context
import android.system.Os
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream

/**
 * CLIProxyAPI 宿主进程的生命周期管理。
 *
 * 这里只做一件事：把别人写好的 Go 网关当作常驻子进程在本机的 Linux 环境里拉起来，并保证它
 * 可启、可探、可停。它自己不实现任何反代逻辑——账号调度、故障转移、模型转发、插件加载都在
 * 宿主里，那些能力通过 HTTP 管理接口对外，客户端只负责把界面接上去。
 *
 * 为什么是子进程而不是移植：宿主与插件之间是一套 60 个方法的 RPC 契约（插件注册、模型注册、
 * 请求翻译、流式转发、认证登录轮询等），插件是"零件"、宿主是"另一半"。要把插件改成不依赖
 * 宿主，等于把宿主重写一遍。所以这里让宿主保持原样跑起来，插件按 `plugins/` 目录原样加载。
 *
 * 进程走 [LinuxEnv.builder]，与终端页同一条 proot 通路，因此不需要另造一套容器启动逻辑。
 *
 * 分发方式：为了压 APK 体积，宿主二进制（约 64MB）与八家 arm64 插件（约 60MB）**不再随包发布**，
 * 首次启用某个 OAuth 供应商时才按需下载一次，装进 rootfs 后长期复用（见 [ensureInstalled] /
 * [ensurePlugin]）。`assets/proxy-host` 只保留面板页、glibc 运行时与 WorkBuddy 网关这几个小件。
 */
object ProxyHost {
    /** 宿主发布版本；升级只需改这里，随包资产与目录名跟着变。 */
    const val VERSION = "8.0.32"

    /** 内置端口：避开常用端口，冲突时按 [PORT_CANDIDATES] 依次重试。 */
    private const val DEFAULT_PORT = 8317

    private val PORT_CANDIDATES = intArrayOf(8317, 18317, 28317, 38317)

    /** 就绪探测：给宿主留足冷启动时间（解包后首次启动会拉模型目录）。 */
    private const val READY_TIMEOUT_MS = 45_000L

    /** 单次 HTTP 探测的超时；探测本身很快，慢说明进程没起来。 */
    private const val PROBE_TIMEOUT_MS = 1_500

    private const val PROBE_INTERVAL_MS = 500L

    /**
     * 管理接口密钥。
     *
     * 宿主对管理接口有硬要求：即使是回环地址也必须有密钥，留空则整个管理面返回 404。
     *
     * 原来是两个写死的公开常量（#19）：本机任何有 INTERNET 权限的 App 都能拿它
     * 调管理 API 读取/篡改 OAuth 账号与 token。现在改成按安装随机生成并落在私有偏好里，
     * 由 [initKeys] 在启动路径上注入 Context 后就位。
     */
    @Volatile
    private var managementKeyValue: String = ""

    /** 网关给下游用的调用密钥；同样按安装随机生成。 */
    @Volatile
    private var clientKeyValue: String = ""

    private const val KEY_PREFS = "proxy_keys"
    private const val KEY_MANAGEMENT = "management"
    private const val KEY_CLIENT = "client"

    /**
     * 就位本机密钥。幂等：已生成过就复用，不会每次启动换一把
     * （换掉会让已写进网关配置的旧密钥失效）。
     */
    // 必须串行（OCR low #827）：两个首次调用者（start 与 OAuthLogin）同时进来时，
    // 都会读到空的 prefs 并各自生成一对密钥，内存里的与落盘的可能不是同一对，
    // 重启后写进网关配置的密钥与调用方发出的对不上，整个管理面 401。
    @Synchronized
    fun initKeys(ctx: android.content.Context) {
        if (managementKeyValue.isNotEmpty() && clientKeyValue.isNotEmpty()) return
        val prefs = ctx.applicationContext.getSharedPreferences(KEY_PREFS, android.content.Context.MODE_PRIVATE)
        var management = prefs.getString(KEY_MANAGEMENT, "").orEmpty()
        var client = prefs.getString(KEY_CLIENT, "").orEmpty()
        if (management.isEmpty() || client.isEmpty()) {
            management = randomKey()
            client = randomKey()
            prefs.edit().putString(KEY_MANAGEMENT, management).putString(KEY_CLIENT, client).apply()
        }
        managementKeyValue = management
        clientKeyValue = client
    }

    private fun randomKey(): String {
        val bytes = ByteArray(24)
        java.security.SecureRandom().nextBytes(bytes)
        return android.util.Base64.encodeToString(bytes, android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING)
    }

    /** 管理接口密钥。 */
    fun managementKey(): String = managementKeyValue

    /**
     * 网关给下游（也就是内核）用的调用密钥。
     *
     * 与管理密钥分开：管理密钥能改配置、删账号，调用密钥只能发请求。内核只需要后者，
     * 把权限更大的那把交给它没有好处。
     */
    fun clientKey(): String = clientKeyValue

    @Volatile
    private var process: Process? = null

    @Volatile
    private var booting = false

    @Volatile
    private var activePort = DEFAULT_PORT

    /**
     * 守护 process/booting/activePort/loadedPlugins 的检查与置位（与 WorkBuddyGateway 同一套约定）。
     *
     * 启动最长 45 秒，锁只覆盖开头的检查与置位，不能整段持锁：stop() 会从主线程
     * 进来（备份导入导出），整段持锁会把主线程卡过 ANR 线。
     */
    private val stateLock = Any()

    /** 启动期间收到过停止请求：解包/拉起/探针之后必须放弃启动，不能让宿主继续跑。 */
    @Volatile
    private var stopRequested = false

    /**
     * 当前运行中的进程实际启用了哪些插件（写进 config.yaml 的那些）。
     *
     * 网关只在启动时扫描插件目录，进程活着的时候往目录里丢 `.so` 不会被加载。
     * 记录这份清单，是为了在插件集合变化时判断「必须重启」，而不是让新的渠道
     * 一直挂在"装好了但用不了"的状态里。
     */
    @Volatile
    private var loadedPlugins: Set<String> = emptySet()

    /**
     * 最近一次失败的原因。
     *
     * 这个字段是必要的：之前所有失败都只通过 onProgress 回调出去，接口层拿到 false 之后
     * 只会说一句"网关启动失败"，用户和日志都看不到究竟卡在哪一步（资产缺失、环境未就绪、
     * 端口全占、进程起不来、还是就绪超时）。现在每一步都写这里，界面可以直接显示。
     */
    @Volatile
    var lastError: String? = null
        private set

    /** 日志标签。 */
    private const val TAG = "ProxyHost"
    /** 插件 .so 的最小可信大小；配置写入与已安装判定共用同一门槛（#393）。 */
    private const val PLUGIN_MIN_BYTES = 500_000L

    /** 网关日志上限：与 WorkBuddyGateway 同一口径（2MB），到顶后停止追加。 */
    private const val MAX_LOG_BYTES = 2L * 1024 * 1024

    /**
     * 就绪探测的首个失败原因。
     *
     * 探测失败可能来自明文策略拒绝、连接被拒、端口未监听，三者对外都只表现为
     * "45 秒超时"。留下第一条异常的类名与消息，超时提示里直接带出来。
     */
    private val probeFailure =
        java.util.concurrent.atomic
            .AtomicReference<String?>(null)

    /** 宿主进程是否存活。 */
    val isRunning: Boolean
        get() = process?.isAlive == true

    /** 是否正在启动（覆盖解包与等待就绪阶段）。 */
    val isStarting: Boolean
        get() = booting

    /**
     * 网关程序与其数据的存放根目录，位于 rootfs 之内。
     *
     * 这里有一个必须绕开的坑：早先把二进制放在 `ctx.filesDir/proxy-host`，再靠
     * `guestPath()` 把宿主路径换算成容器路径交给 proot。这条路依赖"应用沙箱以同名路径
     * 绑定进容器"这个假设，实测在真机上不成立——proot 起得来（`env` 正常执行），
     * 但容器里没有那个路径，于是报：
     * `env: can't execute '/data/user/0/.../cli-proxy-api': No such file or directory`
     *
     * 现在改成直接放进 rootfs：rootfs 是以 `-r <rootfs>` 作为容器根挂进去的，
     * 所以宿主上的 `<rootfs>/root/.coda/proxy-host/cli-proxy-api` 在容器里必然就是
     * `/root/.coda/proxy-host/cli-proxy-api`，路径由我们自己完全决定，不经过任何绑定推导。
     * 数据单独放 `data/`，升级宿主时只换二进制、不动账号与配置。
     */
    private fun guestRoot(ctx: Context): File = File(File(LinuxEnv(ctx).rootfs, "root"), ".coda/proxy-host").apply { mkdirs() }

    /** 宿主侧的存放目录（rootfs 内），保留这个入口给日志与配置。 */
    fun dirFor(ctx: Context): File = guestRoot(ctx)

    fun binaryFor(ctx: Context): File = File(guestRoot(ctx), "cli-proxy-api")

    /**
     * glibc 运行时目录，位于 rootfs 内。
     *
     * rootfs 是 Alpine（musl），而网关二进制是 glibc 构建，声明的解释器是
     * `/lib/ld-linux-aarch64.so.1`——musl 系统里没有这个文件，内核 execve 找不到
     * 解释器时返回 ENOENT，`env` 把它报成 `can't execute <二进制>: No such file or
     * directory`。报错里的路径是二进制的，真正缺失的是解释器，所以"文件明明在却报
     * 不存在"。
     *
     * 修法：随包带一小套 glibc 运行时（loader + libc + 它的依赖），启动时不再直接
     * execve 二进制，而是 `ld-linux --library-path <glibc 目录> 二进制`，让加载器
     * 用这套库把程序拉起来，绕开 musl rootfs 里不存在的 `/lib/ld-linux-aarch64.so.1`。
     */
    fun glibcDirFor(ctx: Context): File = File(guestRoot(ctx), "glibc").apply { mkdirs() }

    fun pluginsDirFor(ctx: Context): File = File(guestRoot(ctx), "plugins").apply { mkdirs() }

    fun dataDirFor(ctx: Context): File = File(guestRoot(ctx), "data").apply { mkdirs() }

    fun configFor(ctx: Context): File = File(guestRoot(ctx), "config.yaml")

    /**
     * 管理面板静态目录（rootfs 内），必须与网关自己的推导一致：
     * StaticDir = config 文件所在目录 + static/，config 在 /root/.coda/proxy-host/，
     * 所以面板资产释放到 /root/.coda/proxy-host/static/management.html。
     */
    fun staticDirFor(ctx: Context): File = File(guestRoot(ctx), "static").apply { mkdirs() }

    /**
     * 释放管理面板资产（management.html，3.3MB）。
     *
     * 网关对这份资产的态度：本地有就直接伺服，没有才联网下载——而"联网下载"正是
     * 启动被拖死的根源（直连挂起时健康探测永远等不到应答）。因此随包带一份、
     * 启动前释放到位，网关就再没有理由在启动路径上碰网络。
     *
     * 失败不阻塞启动：面板是管理入口，转发与账号能力都不依赖它，缺了顶多
     * 打不开面板，网关本身照常工作。
     */
    private fun ensureManagementAsset(ctx: Context) {
        val target = File(staticDirFor(ctx), "management.html")
        val expected = runCatching { assetSize(ctx, "proxy-host/management.html") }.getOrNull() ?: return
        if (target.isFile && target.length() == expected) return
        runCatching { target.delete() }
        val ok =
            runCatching {
                ctx.assets.open("proxy-host/management.html").use { input ->
                    FileOutputStream(target).use { out -> input.copyTo(out, 256 * 1024) }
                }
                true
            }.getOrDefault(false)
        if (ok) {
            AppLog.i("ProxyHost", "管理面板资产就位：${target.absolutePath}")
        } else {
            AppLog.e("ProxyHost", "管理面板资产释放失败（不阻塞网关启动）")
        }
    }

    fun logFor(ctx: Context): File = File(guestRoot(ctx), "host.log")

    /**
     * 容器内的绝对路径。
     *
     * 因为上面所有文件都在 rootfs 内，容器路径就是把 rootfs 的宿主前缀换成根 `/`。
     * 不再走 `guestPath()` 的绑定推导，避免依赖"沙箱同名绑定"这个不可靠假设。
     */
    private fun guestPathOf(
        ctx: Context,
        file: File,
    ): String {
        val root = LinuxEnv(ctx).rootfs.absolutePath.trimEnd('/')
        val abs = file.absolutePath
        val rel = if (abs.startsWith("$root/")) abs.removePrefix("$root") else "/$abs"
        return rel.ifEmpty { "/" }
    }

    /** 网关程序在容器内的路径。 */
    fun guestBinary(ctx: Context): String = guestPathOf(ctx, binaryFor(ctx))

    /** 配置文件在容器内的路径。 */
    fun guestConfig(ctx: Context): String = guestPathOf(ctx, configFor(ctx))

    /**
     * 实际交给 proot 执行的启动命令。
     *
     * 不是二进制本身：rootfs 是 musl 系，直接 execve 一个 glibc 程序会因解释器
     * `/lib/ld-linux-aarch64.so.1` 不存在而报 ENOENT。这里用随包的 glibc loader
     * 显式加载二进制，库查找也限定在 `glibc/` 目录，与 musl 的库完全隔离。
     */
    private fun launchCommand(
        ctx: Context,
        args: List<String>,
    ): List<String> {
        val loader = guestPathOf(ctx, File(glibcDirFor(ctx), "ld-linux-aarch64.so.1"))
        val libDir = guestPathOf(ctx, glibcDirFor(ctx))
        val binary = guestBinary(ctx)
        return listOf(loader, "--library-path", libDir, binary) + args
    }

    /** 随包 glibc 运行时的文件清单；释放与安装校验共用一份，避免两处漂移。 */
    private val GLIBC_LIBS =
        listOf(
            "ld-linux-aarch64.so.1",
            "libc.so.6",
            "libm.so.6",
            "libpthread.so.0",
            "libdl.so.2",
            "libresolv.so.2",
            "libgcc_s.so.1",
        )

    /**
     * 宿主二进制安装成功时记下的确切字节数（OCR r1 #4）。
     *
     * 只靠"大于 10MB + ELF 头"认不出半截文件：64MB 的二进制写到一半被进程杀死，
     * 仍然是"ELF 开头且大于 10MB"，isInstalled() 会把它当成装好，下一次启动就用一个
     * 残缺的程序。安装路径在写盘之前就把确切长度记在这里，之后逐字节核对。
     */
    private fun binSizeRecordFor(ctx: Context): File = File(guestRoot(ctx), "cli-proxy-api.length")

    private fun recordBinSize(
        ctx: Context,
        length: Long,
    ) {
        runCatching { binSizeRecordFor(ctx).writeText(length.toString()) }
    }

    private fun recordedBinSize(ctx: Context): Long? =
        runCatching { binSizeRecordFor(ctx).readText().trim().toLongOrNull() }.getOrNull()

    /**
     * 宿主二进制是否已就位。
     *
     * 不只看大小：写了一半的 64MB 文件同样大于 10MB，却不可执行。这里额外核对 ELF 文件头，
     * 让"半截文件"当场被判为未安装并触发重写，而不是等到启动时才报 can't execute。
     */
    fun isInstalled(ctx: Context): Boolean {
        val bin = binaryFor(ctx)
        // glibc 运行时整套一并算作安装条件，且 loader 必须有执行位：loader 是被 env
        // 直接 execve 的，缺执行位时报 Permission denied（上一版释放时漏了 chmod，
        // 存量设备靠这个校验触发补装修复）。
        val glibcDir = glibcDirFor(ctx)
        val libsReady =
            GLIBC_LIBS.all { name ->
                val lib = File(glibcDir, name)
                // 每个库都按资产声明的精确长度核对（OCR r1 #5）：截断的库同样是"文件存在"，
                // 带着半截 glibc 去启动只会得到加载失败。资产本身就取不到长度时退回存在性
                // 判据，让这类设备仍能启动。
                val expected = assetSize(ctx, "proxy-host/glibc/$name")
                lib.isFile && (expected == null || lib.length() == expected)
            } && File(glibcDir, "ld-linux-aarch64.so.1").canExecute()
        // 二进制长度必须与安装时记下的确切字节数一致（OCR r1 #4）；没有记录的老设备退回
        // "大于 10MB + ELF 头"的旧判据，避免升级后离线无法启动，下次成功安装会补上记录。
        val expectedBin = recordedBinSize(ctx)
        val binReady =
            if (expectedBin != null) {
                bin.isFile && bin.length() == expectedBin && looksExecutable(bin)
            } else {
                bin.isFile && bin.length() > 10_000_000L && looksExecutable(bin)
            }
        val ok = binReady && libsReady
        if (!ok) {
            AppLog.i(
                "ProxyHost",
                "isInstalled=false: isFile=${bin.isFile} length=${bin.length()} " +
                    "expectedBin=$expectedBin elf=${looksExecutable(bin)} glibc=$libsReady",
            )
        }
        return ok
    }

    /**
     * 确保宿主二进制就位。
     *
     * 先看包内有没有随包资产（`assets/proxy-host/cli-proxy-api-<VERSION>`），有就本地复制；
     * 精简载荷后默认没有，于是按需从上游 Release 下载一次 linux/aarch64 包并解出二进制。
     * 两条路都失败时把具体原因写进 [lastError]，由调用方展示，避免用户只看到"启动失败"。
     */
    fun ensureInstalled(
        ctx: Context,
        onProgress: (String) -> Unit = {},
    ): Boolean {
        val target = binaryFor(ctx)
        AppLog.i("ProxyHost", "ensureInstalled: target=${target.absolutePath} isFile=${target.isFile}")
        if (isInstalled(ctx)) return true

        onProgress("释放网关程序…")
        if (installFromAsset(ctx, target)) {
            AppLog.i("ProxyHost", "网关程序释放成功：${target.absolutePath} ${target.length()}B")
            return true
        }

        // 包内没带（精简载荷后就是这种情况）：按需从上游 Release 拉一次并解出二进制。
        onProgress("下载网关程序…")
        if (installFromNetwork(ctx, target)) {
            AppLog.i("ProxyHost", "网关程序下载安装成功：${target.absolutePath} ${target.length()}B")
            return true
        }

        // 走到这里说明既没打包也没下载成功，要让用户看到明确原因而不是干等。
        val reason = lastError ?: "安装包内缺少网关程序，且下载失败（CLIProxyAPI $VERSION）"
        lastError = reason
        onProgress(reason)
        return false
    }

    /**
     * 从上游 Release 下载 linux/aarch64 包并取出网关二进制。
     *
     * 精简 APK 后不再预置这台 64MB 的二进制，只在首次启用网关时下载一次；
     * 下载成功即写入 rootfs 内的固定路径，后续启动不再联网。
     */
    private fun installFromNetwork(
        ctx: Context,
        target: File,
    ): Boolean {
        val archive = "CLIProxyAPI_${VERSION}_linux_aarch64.tar.gz"
        // 摘要必须来自上游官方 API 直连，不走镜像：镜像同时给包和摘要就等于自证清白。
        val expected = releaseAssetDigest(archive)
        if (expected == null) {
            lastError = "网关程序无法校验：上游未提供 $archive 的 SHA-256 摘要，已拒绝安装"
            AppLog.w("ProxyHost", lastError ?: "")
            return false
        }
        val url = "https://github.com/router-for-me/CLIProxyAPI/releases/download/v$VERSION/$archive"
        val zip = File(dirFor(ctx), archive)
        if (!download(ctx, url, zip)) {
            lastError = "网关程序下载失败：$url"
            return false
        }
        // 先校验下载包本身，再解包执行：解出来的二进制同样要过 ELF 与体积检查。
        val actual = AssetFetcher.sha256(zip)
        if (!ArtifactDigest.matches(expected, actual)) {
            lastError = "网关程序摘要不符，已拒绝安装（可能是镜像被污染或传输被篡改）"
            AppLog.w("ProxyHost", lastError ?: "")
            runCatching { zip.delete() }
            return false
        }
        // tar 头声明的条目长度就是要写盘的精确字节数，用它做解包完整性判据（OCR r1 #4）：
        // 大于 10MB 只说明「不算太小」，截断的文件照样能过。
        val declared =
            runCatching {
                GZIPInputStream(BufferedInputStream(FileInputStream(zip))).use { gz ->
                    extractTarEntry(gz, target, "cli-proxy-api")
                }
            }.getOrNull()
        zip.delete()
        if (declared == null) {
            lastError = "网关程序解包失败：$archive"
            runCatching { target.delete() }
            return false
        }
        // 解包完成后立刻记下精确长度：此后即便本次安装中途失败被清理，长度记录也随文件一起清掉。
        recordBinSize(ctx, declared)
        if (target.length() != declared || target.length() < 10_000_000L || !looksExecutable(target)) {
            lastError = "网关程序内容不完整"
            runCatching { target.delete() }
            runCatching { binSizeRecordFor(ctx).delete() }
            return false
        }
        // chmod 抛 ErrnoException 时不能穿透 ensureRuntime（它在 start 的 try 之外）：
        // 既不填 lastError 又会留下 64MB 的"已安装但不可用"文件（#389）。
        val chmod = runCatching { Os.chmod(target.absolutePath, 493) }
        if (chmod.isFailure) {
            lastError = "网关程序无法设置可执行权限：${chmod.exceptionOrNull()?.message}"
            runCatching { target.delete() }
            runCatching { binSizeRecordFor(ctx).delete() }
            return false
        }
        return installGlibc(ctx)
    }

    /**
     * 从上游官方 API 取某个 Release 附件的 SHA-256。
     *
     * 只连 api.github.com，不经 GhMirrors：镜像能同时替换附件与元数据，
     * 用它取摘要等于让不可信来源给自己背书。取不到就返回 null，由调用方拒绝安装。
     */
    private fun releaseAssetDigest(assetName: String): String? =
        runCatching {
            val conn =
                (
                    URL("https://api.github.com/repos/router-for-me/CLIProxyAPI/releases/tags/v$VERSION")
                        .openConnection() as HttpURLConnection
                ).apply {
                    connectTimeout = 15_000
                    readTimeout = 20_000
                    setRequestProperty("Accept", "application/vnd.github+json")
                }
            // OCR #819：非 2xx 直接 return、responseCode/readBytes 抛异常都会跳过
            // disconnect——GitHub 限流 403 时反复重试安装会耗尽 socket/fd。
            // try/finally 保证释放；非 2xx 把 errorStream 排干，连接才能被复用/回收。
            try {
                if (conn.responseCode !in 200..299) {
                    runCatching { conn.errorStream?.use { it.readBytes() } }
                    return null
                }
                val text = conn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
                val assets = org.json.JSONObject(text).optJSONArray("assets") ?: return null
                for (i in 0 until assets.length()) {
                    val asset = assets.optJSONObject(i) ?: continue
                    if (asset.optString("name") != assetName) continue
                    return ArtifactDigest.fromReleaseAsset(asset.optString("digest"))
                }
                null
            } finally {
                runCatching { conn.disconnect() }
            }
        }.getOrNull()

    /** 在 tar 流里找到指定文件名并解出；其余条目跳过。找到时返回条目声明的精确长度，找不到返回 null。
     *
     * [onDeclared] 在读到条目头、开始写盘之前触发：调用方可以借此把精确长度先记下来，
     * 这样写盘途中进程被杀时，磁盘上的半截文件会因长度不符被判定未安装。
     */
    private fun extractTarEntry(
        input: java.io.InputStream,
        out: File,
        wanted: String,
        onDeclared: (Long) -> Unit = {},
    ): Long? {
        val header = ByteArray(512)
        while (true) {
            if (!readFully(input, header, 512)) return null
            // 全 0 的块是 tar 的结束标记。
            if (header.all { it == 0.toByte() }) return null
            val name = String(header, 0, 100, Charsets.UTF_8).trim('\u0000', ' ')
            val sizeText = String(header, 124, 12, Charsets.UTF_8).trim('\u0000', ' ')
            val size = sizeText.trim().toLongOrNull(8) ?: 0L
            val padded = (size + 511L) / 512L * 512L
            if (name.substringAfterLast('/') == wanted) {
                targetParent(out)
                onDeclared(size)
                FileOutputStream(out).use { sink -> copyExactly(input, sink, size) }
                skipFully(input, padded - size)
                return size
            }
            if (!skipFully(input, padded)) return null
        }
    }

    private fun targetParent(file: File) {
        file.parentFile?.mkdirs()
    }

    private fun readFully(
        input: java.io.InputStream,
        buffer: ByteArray,
        length: Int,
    ): Boolean {
        var read = 0
        while (read < length) {
            val n = input.read(buffer, read, length - read)
            if (n <= 0) return false
            read += n
        }
        return true
    }

    private fun copyExactly(
        input: java.io.InputStream,
        out: java.io.OutputStream,
        length: Long,
    ) {
        val buf = ByteArray(256 * 1024)
        var left = length
        while (left > 0) {
            val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (n <= 0) break
            out.write(buf, 0, n)
            left -= n
        }
    }

    private fun skipFully(
        input: java.io.InputStream,
        length: Long,
    ): Boolean {
        var left = length
        val buf = ByteArray(8192)
        while (left > 0) {
            val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (n <= 0) return false
            left -= n
        }
        return true
    }

    /** 从随包资产释放宿主二进制。资产缺失或写出不完整时返回 false。 */
    private fun installFromAsset(
        ctx: Context,
        target: File,
    ): Boolean {
        val names =
            listOf(
                "proxy-host/cli-proxy-api-$VERSION",
                "proxy-host/cli-proxy-api",
            )
        target.parentFile?.mkdirs()
        for (name in names) {
            // 先量出资产真实长度：只靠"写出后超过 10MB"判断会放过被截断的半截文件——
            // 64MB 的二进制写到一半中断仍然大于 10MB，于是被当成"已安装"，
            // 启动时 proot 就会报 can't execute（文件不可执行/不完整）。
            val expected = runCatching { assetSize(ctx, name) }.getOrNull()
            if (expected == null) {
                AppLog.i("ProxyHost", "资产不存在：$name")
                continue
            }
            AppLog.i("ProxyHost", "资产存在：$name ${expected}B")
            if (expected <= 10_000_000L) continue
            // 写之前先删掉可能残留的半截文件，避免追加到旧内容后面。
            runCatching { target.delete() }
            // 写盘之前先把确切长度记下来（OCR r1 #4）：写到一半被进程杀死时，磁盘上的
            // 半截文件会因长度不符被 isInstalled() 判为未安装，而不是被当成已安装。
            recordBinSize(ctx, expected)
            val ok =
                runCatching {
                    ctx.assets.open(name).use { input ->
                        FileOutputStream(target).use { out -> input.copyTo(out, 256 * 1024) }
                    }
                    true
                }.getOrDefault(false)
            if (!ok) {
                runCatching { target.delete() }
                runCatching { binSizeRecordFor(ctx).delete() }
                continue
            }
            // 长度必须与资产完全一致，差一个字节都算失败。
            if (target.length() == expected) {
                // 同上：chmod 失败要落 lastError 并清掉文件，否则 isInstalled() 会误报成功（#389）。
                val chmod = runCatching { Os.chmod(target.absolutePath, 493) }
                if (chmod.isFailure) {
                    lastError = "网关程序无法设置可执行权限：${chmod.exceptionOrNull()?.message}"
                    runCatching { target.delete() }
                    runCatching { binSizeRecordFor(ctx).delete() }
                    continue
                }
                // 再确认文件头是 ELF：长度对但内容被替换/写坏时，proot 同样只会报
                // can't execute（那条错误把"不存在"和"格式不对"混在一起，很难分辨）。
                if (looksExecutable(target) && installGlibc(ctx)) return true
            }
            runCatching { target.delete() }
            runCatching { binSizeRecordFor(ctx).delete() }
        }
        return false
    }

    /**
     * 释放 glibc 运行时到 rootfs 内的 `glibc/` 目录。
     *
     * 这些库从 Ubuntu glibc 2.39（aarch64）取出，而网关二进制只要求 GLIBC_2.17，
     * 版本完全够用。每个文件独立校验长度，任一失败就整体返回 false，让调用方
     * 走"缺少网关程序"的失败路径并提示用户，而不是带着半套库去启动。
     */
    private fun installGlibc(ctx: Context): Boolean {
        val dir = glibcDirFor(ctx)
        for (name in GLIBC_LIBS) {
            val target = File(dir, name)
            val expected =
                runCatching { assetSize(ctx, "proxy-host/glibc/$name") }.getOrNull()
                    ?: run {
                        AppLog.e("ProxyHost", "缺少 glibc 库资产：$name")
                        return false
                    }
            if (target.isFile && target.length() == expected) {
                // 已就位也要补执行位：loader 是被 env 直接 execve 的，没执行位就是
                // Permission denied。老版本释放时漏了 chmod，靠这里把存量文件修好。
                runCatching { Os.chmod(target.absolutePath, 493) } // 0755
                continue
            }
            runCatching { target.delete() }
            val ok =
                runCatching {
                    ctx.assets.open("proxy-host/glibc/$name").use { input ->
                        FileOutputStream(target).use { out -> input.copyTo(out, 256 * 1024) }
                    }
                    true
                }.getOrDefault(false)
            if (!ok || target.length() != expected) {
                AppLog.e("ProxyHost", "释放 glibc 库失败：$name")
                return false
            }
            // FileOutputStream 写出的文件没有执行位，必须显式放开。
            // 失败不能静默：loader 是被 env 直接 execve 的，缺执行位就是 Permission denied，
            // 而 isInstalled() 只看文件存在与 loader.canExecute()，吞掉异常会让状态自相矛盾（#389）。
            val chmod = runCatching { Os.chmod(target.absolutePath, 493) }
            if (chmod.isFailure) {
                lastError = "glibc 库无法设置可执行权限：$name（${chmod.exceptionOrNull()?.message}）"
                AppLog.e("ProxyHost", lastError ?: "")
                runCatching { target.delete() }
                return false
            }
        }
        AppLog.i("ProxyHost", "glibc 运行时就位：${dir.absolutePath}")
        return true
    }

    /** 文件头是否是 ELF 可执行。 */
    private fun looksExecutable(file: File): Boolean =
        runCatching {
            java.io.FileInputStream(file).use { input ->
                val head = ByteArray(4)
                if (input.read(head) != 4) return false
                head[0] == 0x7F.toByte() && head[1] == 'E'.code.toByte() &&
                    head[2] == 'L'.code.toByte() && head[3] == 'F'.code.toByte()
            }
        }.getOrDefault(false)

    /**
     * 压缩资产的长度只能实际读一遍才量得到，结果按资产名缓存（#395）。
     *
     * 不缓存时，安装 64MB 二进制要先解压一遍量长度、再解压一遍写盘，每次尝试多花
     * 一倍 I/O；面板资产每次启动也要多读 3.3MB。资产内容随 APK 固定，缓存是安全的。
     */
    private val assetSizeCache = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** 读资产声明的长度；拿不到返回 null。 */
    private fun assetSize(
        ctx: Context,
        name: String,
    ): Long? =
        assetSizeCache[name] ?: runCatching {
            ctx.assets.openFd(name).use { it.length }
        }.getOrNull()?.also { assetSizeCache[name] = it } ?: runCatching {
            // 压缩存储的资产没有 openFd，只能实际读一遍统计字节数（首次安装一次性开销）。
            ctx.assets.open(name).use { input ->
                val buf = ByteArray(256 * 1024)
                var total = 0L
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    total += n
                }
                total
            }
        }.getOrNull()?.also { assetSizeCache[name] = it }

    /**
     * 写配置文件。每次启动前重写，保证端口、插件目录、数据目录与实际路径一致。
     *
     * 配置里必须写**容器内**路径：宿主进程跑在容器里，它只认 `/root/.coda/...` 这种形式，
     * 不认 Android 的 `/data/user/0/...`。
     */
    private fun writeConfig(
        ctx: Context,
        port: Int,
    ) {
        val plugins = guestPathOf(ctx, pluginsDirFor(ctx))
        val data = guestPathOf(ctx, dataDirFor(ctx))
        val text =
            buildString {
                appendLine("config-version: 8")
                appendLine("server:")
                appendLine("  host: \"127.0.0.1\"")
                appendLine("  port: $port")
                appendLine("oauth:")
                // v8 起认证目录从顶层挪到了 oauth 段下，写在顶层会被忽略。
                appendLine("  auth-dir: \"$data/auth\"")
                appendLine("management:")
                // 管理接口即使在回环地址上也要密钥，写操作（登录、签到、删账号）全部经过它。
                appendLine("  allow-remote: false")
                appendLine("  secret-key: \"${managementKey()}\"")
                // 管理面板资产随包发布并释放到 static/，禁掉启动期与运行期的面板自动更新：
                // 否则网关会先查 GitHub API 比对哈希，直连挂起时整个启动被网络拖死
                // （真机实测 45 秒就绪窗口被下载耗尽，健康探测永远等不到应答）。
                appendLine("  disable-auto-update-panel: true")
                appendLine("access:")
                // 下游（内核）用这把密钥调 /v1，权限只到发请求，不能碰管理面。
                appendLine("  api-keys:")
                appendLine("    - \"${clientKey()}\"")
                appendLine("plugins:")
                appendLine("  enabled: true")
                appendLine("  dir: \"$plugins\"")
                // 只为真正装好的插件写启用项。判据必须与 installedPluginIds() 完全一致：
                // 这里只看 isFile 而那边还要求 length>500K 时，半截文件会被写进配置却
                // 不计入已安装集合，installed==loadedPlugins 永不成立，每次 start 都重启（#393）。
                val present = installedPluginIds(ctx)
                if (present.isNotEmpty()) {
                    appendLine("  configs:")
                    for (p in present) {
                        appendLine("    $p:")
                        appendLine("      enabled: true")
                    }
                }
            }
        configFor(ctx).writeText(text)
        // 写盘成功之后才记账：拼接阶段就赋值的话，writeText 失败时 loadedPlugins
        // 会声称磁盘上存在实际并不存在的插件，破坏重启检测（#388）。
        loadedPlugins = presentPluginIds(ctx)
    }

    /**
     * 插件目录里此刻已就位的插件（按 pluginId）。
     *
     * 判据与 [ensurePlugin] 一致：文件存在且大小过槛，半截文件不算装好。
     */
    private fun installedPluginIds(ctx: Context): Set<String> = presentPluginIds(ctx)

    /** 插件「已就位」的唯一判据，writeConfig 与重启检测共用，避免两处漂移（#393）。 */
    private fun presentPluginIds(ctx: Context): Set<String> =
        OAuthProviders.all
            .filter { p ->
                val f = File(pluginsDirFor(ctx), OAuthProviders.pluginFile(p))
                f.isFile && f.length() > PLUGIN_MIN_BYTES
            }.map { it.pluginId }
            .toSet()

    /**
     * 备好运行前提，但不启动进程：装配 Linux 环境 + 释放宿主二进制。
     *
     * 单独拆出来是因为顺序有硬要求：二进制落在 rootfs 内，必须先有 rootfs；插件又必须在
     * 宿主进程拉起之前放到位，宿主启动时才扫描得到。所以调用方的顺序应当是
     * `ensureRuntime` → `ensurePlugin` → `start`。
     */
    fun ensureRuntime(
        ctx: Context,
        onProgress: (String) -> Unit = {},
    ): Boolean {
        lastError = null
        val env = LinuxEnv(ctx)
        if (!env.isReady()) {
            onProgress("装配 Linux 环境…")
            if (!env.ensureReady(onProgress)) {
                lastError = "Linux 环境装配失败，网关无法启动。请先在终端页确认环境可用"
                onProgress(lastError!!)
                return false
            }
        }
        // 面板资产在任何启动路径都先就位：网关本地有它就不会碰网络。
        ensureManagementAsset(ctx)
        return ensureInstalled(ctx, onProgress)
    }

    /**
     * 启动宿主并等到它真正就绪。
     *
     * 调用方必须在后台线程调用：整个过程含解包、进程拉起与最多 [READY_TIMEOUT_MS] 的等待。
     * 端口从候选里挑第一个能用的，挑不到就返回失败，而不是让宿主带着冲突端口起一个假活的进程。
     */
    fun start(
        ctx: Context,
        onProgress: (String) -> Unit = {},
    ): Boolean {
        // 密钥必须在写配置之前就位（#19）：配置里的 secret-key 与后续请求头都取它。
        initKeys(ctx)
        // 检查与置位放进同一临界区（OCR r1 #1）：否则两个调用方都能通过 isRunning 检查，
        // 各起一个宿主，并在 process/activePort/loadedPlugins 上互相踩踏；已有启动在跑时
        // 也会掉进"停旧起新"分支，把正在启动的那个停掉再并排起第二个。
        // 锁只覆盖这一段，启动主体（解包 + 最长 45 秒探针）不持锁：stop() 会从主线程进来，
        // 整段持锁会把主线程卡过 ANR 线。
        val stale =
            synchronized(stateLock) {
                if (isRunning) {
                    // 已经在跑，但插件集合可能已经变了（用户又授权了别的渠道）：网关只在
                    // 启动时扫描插件目录，进程活着时新丢进去的 .so 不会被加载，表现为
                    // "渠道装好了却不可用"。这里比对目录里的插件与运行中进程启用的插件，
                    // 不一致就重启一次。
                    val installed = installedPluginIds(ctx)
                    if (installed == loadedPlugins) return true
                    if (booting) {
                        // 另一个 start() 正在拉起新进程：既不能再停它，也不能并排再起一个。
                        lastError = "网关正在启动，请稍后重试"
                        return false
                    }
                } else if (booting) {
                    // 启动中：等这次启动完成即可，不能并排再起一个宿主。
                    lastError = "网关正在启动，请稍后重试"
                    return false
                }
                booting = true
                stopRequested = false
                lastError = null
                // 插件集合变化时需要先停掉旧进程；取走引用，在锁外再终止（不持锁等待）。
                val old = process
                process = null
                old
            }
        if (stale != null) {
            onProgress("加载新增插件，重启网关…")
            terminate(stale)
        }

        fun fail(reason: String): Boolean {
            lastError = reason
            onProgress(reason)
            // 启动失败必须落日志：这条路径的失败信息此前只存在于界面上，用户一关就没了。
            AppLog.e("ProxyHost", "启动失败：$reason")
            return false
        }

        // 整个启动主体都在 try 里：无论从哪条路径提前返回，finally 都会清掉 booting，
        // 否则一次失败会让后续所有 start() 都卡在"正在启动"。
        return try {
            // 前提条件统一由 ensureRuntime 保证（环境装配 + 二进制释放），顺序与 prepare 一致。
            if (!ensureRuntime(ctx, onProgress)) return false
            // 装配期间用户可能已经点了停止：这里必须放弃启动，不能再把宿主拉起来。
            if (stopRequested) return false

            val env = LinuxEnv(ctx)

            // pickPort/writeConfig 原先在 try 之外，IOException 会直接穿透 start()，
            // lastError 保持为空，调用方拿不到可读原因（#388）。
            val port =
                runCatching { pickPort() }.getOrElse { e ->
                    return fail("探测可用端口失败：${e.message ?: e.javaClass.simpleName}")
                } ?: return fail("端口全部被占用（${PORT_CANDIDATES.joinToString("/")}）")
            activePort = port
            runCatching { writeConfig(ctx, port) }.onFailure { e ->
                return fail("写入网关配置失败：${e.message ?: e.javaClass.simpleName}")
            }
            if (stopRequested) return false
            onProgress("启动网关…")

            val binaryPath = guestBinary(ctx)
            val configPath = guestConfig(ctx)
            // 启动前做一次现场核对：can't execute 这条错误把"文件不存在""不可执行""架构不对"
            // 混在一起，不把真实状态打出来，排查就只能靠猜。
            val hostBinary = binaryFor(ctx)
            if (!hostBinary.isFile) {
                return fail("网关程序未就位（$binaryPath）")
            }
            if (!looksExecutable(hostBinary)) {
                return fail("网关程序文件损坏（大小 ${hostBinary.length()}）")
            }
            if (hostBinary.length() <= 10_000_000L) {
                return fail("网关程序不完整（大小 ${hostBinary.length()}）")
            }
            val builder = env.builder(launchCommand(ctx, listOf("-config", configPath)))

            val log = logFor(ctx)
            log.parentFile?.mkdirs()
            log.writeText("")
            probeFailure.set(null)
            val proc = builder.start()
            synchronized(stateLock) { process = proc }
            pump(proc, log)
            // 拉起后立刻检查停止请求：避免用户已关闭却继续等满 45 秒探针。
            if (stopRequested) {
                stop()
                return false
            }
            val ready = awaitReady(port)
            if (!ready) {
                // 进程活着但不应答，和进程直接退出，是两种完全不同的故障。
                val tail = logTail(log)
                // 探测本身失败时把首条异常带上：明文策略拒绝、连接被拒、端口没监听
                // 三种原因在网关日志里一模一样，区别只在这个异常里。
                val probeNote = probeFailure.get()?.let { "\n探测异常：$it" } ?: ""
                // OCR low #390：stop() 之后 isAlive 几乎必然为 false，两条分支退化成
                // 一条「进程退出」。先取存活状态再停；超时文案跟随常量而不是硬编码。
                val alive = proc.isAlive
                stop()
                return fail(
                    if (alive) {
                        "网关启动超时（${READY_TIMEOUT_MS / 1000} 秒内未应答$port）$probeNote" + tail
                    } else {
                        "网关进程退出$probeNote" + tail
                    },
                )
            }
            true
        } catch (t: Throwable) {
            stop()
            fail("网关启动失败：" + (t.message ?: t.javaClass.simpleName))
        } finally {
            synchronized(stateLock) { booting = false }
        }
    }

    /**
     * 取日志末尾若干行，附在错误里。
     *
     * 宿主起不来时真正的原因（缺动态库、配置语法错、端口绑定失败）都写在它自己的输出里，
     * 不把这几行带出来，界面永远只会显示一句笼统的失败。
     */
    private fun logTail(
        log: File,
        lines: Int = 30,
    ): String =
        runCatching {
            val text = log.readLines()
            if (text.isEmpty()) {
                "（网关没有任何输出）"
            } else {
                "：\n" + text.takeLast(lines).joinToString("\n").take(3000)
            }
        }.getOrDefault("")

    /**
     * 把宿主的输出持续写进日志文件，方便排查。
     *
     * 标准输出与错误输出各一条线程，但它们共用同一个文件，必须串行写：两个线程各自
     * 用 appendText 会互相覆盖偏移，日志会变成残缺的碎片。这里只加锁，不合并流——
     * 合并会丢掉"这条是错误还是普通输出"的区分。
     */
    private fun pump(
        proc: Process,
        log: File,
    ) {
        // 逐行 appendText 每行都要开文件、定位末尾、写、关，两条 pump 线程还在锁里
        // 互相等（#396）。改成常驻 writer：锁只覆盖内存写与 flush，不再覆盖 open/close。
        val writer =
            runCatching {
                java.io.BufferedWriter(
                    java.io.OutputStreamWriter(java.io.FileOutputStream(log, true), Charsets.UTF_8),
                )
            }.getOrNull()
        val lock = Any()
        val remaining = java.util.concurrent.atomic.AtomicInteger(2)
        // 与 WorkBuddyGateway.pump 同一个上限（OCR low #827）：这里原来只在下次 start()
        // 才截断，长跑且话多的网关会把应用存储填满。
        val written = java.util.concurrent.atomic.AtomicLong(0)

        fun drain(stream: java.io.InputStream) {
            Thread {
                runCatching {
                    stream.bufferedReader().useLines { lines ->
                        for (line in lines) {
                            val w = writer ?: break
                            synchronized(lock) {
                                if (written.get() >= MAX_LOG_BYTES) continue
                                runCatching {
                                    w.write(line)
                                    w.newLine()
                                    // 排查时要能实时 tail，缓冲不能攒着不放。
                                    w.flush()
                                }
                                written.addAndGet(line.length + 1L)
                            }
                        }
                    }
                }.onFailure {
                    // 读不到输出不致命：宿主是否可用由 HTTP 探测判定，不看日志。
                }
                // 两条流都结束后才关 writer，避免一条先关导致另一条写失败。
                if (remaining.decrementAndGet() == 0) {
                    synchronized(lock) { runCatching { writer?.close() } }
                }
            }.apply { isDaemon = true }.start()
        }
        drain(proc.inputStream)
        drain(proc.errorStream)
    }

    /** 轮询 `/healthz` 直到宿主应答，或超时。 */
    private fun awaitReady(port: Int): Boolean {
        val deadline = System.currentTimeMillis() + READY_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            if (process?.isAlive != true) return false
            if (probe(port)) return true
            try {
                Thread.sleep(PROBE_INTERVAL_MS)
            } catch (_: InterruptedException) {
                return false
            }
        }
        return false
    }

    private fun probe(port: Int): Boolean =
        try {
            // 必须显式绕过代理：HttpURLConnection 默认吃系统全局代理，代理或 VPN 类应用
            // 在场时把回环请求也一并接管的设备并不罕见，绕过它没有副作用。
            val conn =
                (
                    URL("http://127.0.0.1:$port/healthz")
                        .openConnection(java.net.Proxy.NO_PROXY) as HttpURLConnection
                ).apply {
                    connectTimeout = PROBE_TIMEOUT_MS
                    readTimeout = PROBE_TIMEOUT_MS
                }
            // responseCode 抛异常（探测期间连接被拒/超时是常态）时也必须 disconnect，
            // 否则 awaitReady 每 500ms 探一次就漏一个 socket（OCR r1 #3）。
            try {
                conn.responseCode in 200..299
            } finally {
                runCatching { conn.disconnect() }
            }
        } catch (t: Throwable) {
            // 不能静默返回 false：明文策略拒绝、连接被拒、端口未监听在界面上长得一模一样，
            // 全都表现为"45 秒超时"。把首次失败的真实异常记下来，下次排查直接看日志。
            probeFailure.compareAndSet(null, t.javaClass.simpleName + ": " + (t.message ?: ""))
            false
        }

    /** 挑一个可用端口；全部被占用时返回 null。 */
    private fun pickPort(): Int? {
        for (port in PORT_CANDIDATES) {
            if (portFree(port)) return port
        }
        return null
    }

    private fun portFree(port: Int): Boolean =
        try {
            java.net.ServerSocket().use { socket ->
                socket.reuseAddress = true
                socket.bind(java.net.InetSocketAddress("127.0.0.1", port))
                true
            }
        } catch (_: Throwable) {
            false
        }

    /** 当前宿主正在监听的端口；未启动时是默认端口。 */
    fun port(): Int = activePort

    /** 管理接口基址。 */
    fun baseUrl(): String = "http://127.0.0.1:$activePort"

    /** 停掉宿主。销毁即走，不等待优雅退出——它的状态都落在磁盘上，重启会重新加载。 */
    fun stop() {
        val proc: Process?
        synchronized(stateLock) {
            // 启动中也要记录停止意图：否则解包/探针走完后宿主仍会起来并常驻。
            stopRequested = true
            proc = process
            process = null
        }
        if (proc != null) terminate(proc)
    }

    /**
     * 结束进程；不设置停止意图（供 start 内部因插件集合变化而重启时使用）。
     *
     * 3 秒的等待放在锁外：start() 只短暂持有 [stateLock]，不能让它陪着一起等。
     */
    private fun terminate(proc: Process) {
        runCatching {
            proc.destroy()
            if (!proc.waitFor(3, TimeUnit.SECONDS)) proc.destroyForcibly()
        }
    }

    /**
     * 带鉴权的管理接口调用。
     *
     * 宿主的写操作要求管理密钥；这里用配置里注入的固定值，只被本机回环地址访问。
     * 返回体原样回给调用方，由调用方决定怎么解析——本层只负责发请求，不解释业务语义。
     */
    fun management(
        ctx: Context,
        path: String,
        method: String = "GET",
        body: String? = null,
        timeoutMs: Int = 30_000,
    ): String? =
        try {
            // 与 probe 同理：回环请求必须绕过系统代理，代理软件在场时不能让它截走
            // 管理面调用（发起授权、轮询状态、拉模型列表全在这条路上）。
            val url = baseUrl() + path
            AppLog.i(TAG, "管理面 $method $url（宿主运行中=$isRunning）")
            // 宿主没在跑就绝不发（OCR r1 #2）：此时 activePort 还停在默认端口或上次用的
            // 端口，回环上若正好有别的进程占着它，Authorization 里的管理密钥会被截走，
            // 之后拿去读写 OAuth 账号。拒绝必须发生在拼接请求头之前。
            if (!isRunning) {
                lastError = "管理面请求失败：宿主未运行（$path）"
                AppLog.w(TAG, "管理面请求被拒绝：宿主未运行（$method $path）")
                // 表达式体函数里不能 return：null 就是本函数的返回值。
                null
            }
            val conn =
                (
                    URL(url)
                        .openConnection(java.net.Proxy.NO_PROXY) as HttpURLConnection
                ).apply {
                    requestMethod = method
                    connectTimeout = 10_000
                    readTimeout = timeoutMs
                    // 宿主要求所有管理请求都带密钥，回环地址也不例外。
                    setRequestProperty("Authorization", "Bearer ${managementKey()}")
                    if (body != null) {
                        doOutput = true
                        setRequestProperty("Content-Type", "application/json")
                    }
                }
            if (body != null) {
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            // responseCode/读流抛异常（连接被拒、超时是常态）时也必须 disconnect，
            // 否则每次轮询都漏一个 socket（OCR r1 #3）。
            try {
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val text = stream?.bufferedReader()?.use { it.readText() }
                if (code in 200..299) {
                    text
                } else {
                    // 以前这里只返回 null，状态码丢了。管理面失败的常见形态：
                    // 404 = 插件没注册这条路由；401 = 密钥不对；
                    // 502 = 插件内部报错（登录流程本身失败）。
                    AppLog.w(TAG, "管理面失败 $path → HTTP $code：${text?.take(300)}")
                    lastError = "管理面 HTTP $code（$path）：${text?.take(200).orEmpty()}"
                    null
                }
            } finally {
                runCatching { conn.disconnect() }
            }
        } catch (t: Throwable) {
            // 同样以前是 catch(_)，异常被吞掉，连「连不上」和「超时」都分不出。
            val kind =
                when (t) {
                    is java.net.ConnectException -> "无法连接（宿主未监听该端口）"
                    is java.net.SocketTimeoutException -> "读取超时（${timeoutMs}ms 无响应）"
                    else -> "${t.javaClass.simpleName}: ${t.message}"
                }
            AppLog.w(TAG, "管理面异常 $path：$kind")
            lastError = "管理面请求失败：$kind（$path）"
            null
        }

    /**
     * 取插件自带管理面板的 HTML 原文。
     *
     * 面板挂在 `/v0/resource/plugins/<pluginId>/panel`，是资源路由，不需要管理密钥。
     * 它对我们的价值不在界面，而在它是插件的**能力清单**：面板脚本里用 `api("/xxx")`
     * 调哪些路由，插件就实现了哪些路由。比起拿 POST 空 body 去试探（空 body 在不少插件里
     * 等于「对全部账号执行」，会真的触发签到或停用），读面板是纯只读、且一次拿到全量。
     *
     * 拿不到就返回 null，调用方退回"什么都不显示"而不是瞎猜。
     */
    fun resourceText(
        ctx: Context,
        path: String,
        timeoutMs: Int = 10_000,
    ): String? =
        try {
            val conn =
                // 环回请求必须显式直连：部分代理/VPN 应用接管全部流量，
                // 不写 NO_PROXY 时能力探测会被静默劫持成失败（#391）。
                (URL(baseUrl() + path).openConnection(java.net.Proxy.NO_PROXY) as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 8_000
                    readTimeout = timeoutMs
                }
            // responseCode/读流抛异常时也必须 disconnect（OCR r1 #3）。
            try {
                val code = conn.responseCode
                val text =
                    if (code in 200..299) {
                        conn.inputStream?.bufferedReader()?.use { it.readText() }
                    } else {
                        runCatching { conn.errorStream?.bufferedReader()?.use { it.readText() } }
                        null
                    }
                text
            } finally {
                runCatching { conn.disconnect() }
            }
        } catch (_: Throwable) {
            null
        }

    /**
     * 发一条管理请求，只回状态码。
     *
     * 用来区分"这条路不存在"与"这条路存在但参数不对"：插件把未知路径当 404 回，
     * 而参数缺失这类业务错误仍是 200。探测插件能力时只有这个区分靠得住。
     * 连不上返回 null，与 404 是两回事。
     */
    fun managementStatus(
        ctx: Context,
        path: String,
        // 默认必须是只读的 GET：空 body 的 POST 在不少插件里等于「对全部账号执行」，
        // 探测型 helper 把它设成默认值会真的触发签到或停用（#392）。
        method: String = "GET",
        body: String? = null,
    ): Int? =
        try {
            // 与 management 同理（OCR r1 #2）：宿主未运行时不发请求，避免把管理密钥
            // 交给回环上占着 activePort 的第三方进程。
            if (!isRunning) {
                AppLog.w(TAG, "管理面状态请求被拒绝：宿主未运行（$method $path）")
                // 表达式体函数里不能 return：null 就是本函数的返回值。
                null
            }
            val conn =
                (URL(baseUrl() + path).openConnection(java.net.Proxy.NO_PROXY) as HttpURLConnection).apply {
                    requestMethod = method
                    connectTimeout = 8_000
                    readTimeout = 15_000
                    setRequestProperty("Authorization", "Bearer ${managementKey()}")
                    if (body != null) {
                        doOutput = true
                        setRequestProperty("Content-Type", "application/json")
                    }
                }
            if (body != null) {
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            // responseCode/读流抛异常时也必须 disconnect（OCR r1 #3）。
            try {
                val code = conn.responseCode
                // 必须读掉响应体，否则连接不会被回收，反复探测会把连接池占满。
                runCatching {
                    val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                    stream?.bufferedReader()?.use { it.readText() }
                }
                code
            } finally {
                runCatching { conn.disconnect() }
            }
        } catch (_: Throwable) {
            null
        }

    /** 解析管理接口返回的 JSON；失败返回 null，由界面决定怎么提示。 */
    fun managementJson(
        ctx: Context,
        path: String,
        method: String = "GET",
        body: String? = null,
    ): JSONObject? =
        runCatching {
            ProxyHost.management(ctx, path, method, body)?.let { JSONObject(it) }
        }.getOrNull()

    /**
     * 用下游调用密钥请求数据面接口（`/v1` 下）。
     *
     * 与管理面分开：这里只带 `clientKey`，只能读模型、发对话，动不了账号与配置。
     */
    fun clientJson(
        ctx: Context,
        path: String,
    ): JSONObject? =
        runCatching {
            // 与 probe 同理：数据面请求也走回环，同样绕过系统代理。
            val conn =
                (
                    URL(baseUrl() + path)
                        .openConnection(java.net.Proxy.NO_PROXY) as HttpURLConnection
                ).apply {
                    requestMethod = "GET"
                    connectTimeout = 10_000
                    readTimeout = 15_000
                    setRequestProperty("Authorization", "Bearer ${clientKey()}")
                }
            // responseCode/读流抛异常时也必须 disconnect（OCR r1 #3）。
            try {
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val text = stream?.bufferedReader()?.use { it.readText() }
                if (code in 200..299 && text != null) JSONObject(text) else null
            } finally {
                runCatching { conn.disconnect() }
            }
        }.getOrNull()

    // ---------------------------------------------------------------- 插件

    /**
     * 确保某个 OAuth 供应商的插件已就位。
     *
     * 只下这一个插件的 arm64 包（约 3MB），解出 `.so` 放进宿主扫描的插件目录。
     * 已经装过就跳过，避免每次启动都重新下载。
     */
    fun ensurePlugin(
        ctx: Context,
        provider: OAuthProviders.Provider,
        onProgress: (String) -> Unit = {},
    ): Boolean {
        val target = File(pluginsDirFor(ctx), OAuthProviders.pluginFile(provider))
        if (target.isFile && target.length() > 500_000L) return true

        // 先看包内有没有。八家的 arm64 插件都已随包发布，正常情况下这一步就够了，不联网。
        onProgress("安装 ${provider.name} 插件…")
        val assetName = "proxy-plugins/" + OAuthProviders.pluginFile(provider)
        val fromAsset =
            runCatching {
                ctx.assets.open(assetName).use { input ->
                    target.parentFile?.mkdirs()
                    FileOutputStream(target).use { out -> input.copyTo(out, 256 * 1024) }
                }
                true
            }.getOrDefault(false)
        if (fromAsset && target.length() > 500_000L) {
            Os.chmod(target.absolutePath, 493) // 0755
            return true
        }
        target.delete()

        // 包内没有再走网络：只对将来新增、尚未打进包里的平台有意义。
        // 长度校验挡不住等长的恶意替换（OCR #820）：zip 会被解成 .so 加载执行，
        // 必须连 SHA-256 一起验。统一走 Downloader（与网关二进制同一套校验）。
        onProgress("下载 ${provider.name} 插件…")
        val zip = File(dirFor(ctx), "${provider.pluginId}.zip")
        val fetched =
            Downloader.fetch(
                Downloader.Request(
                    url = OAuthProviders.downloadUrl(provider),
                    out = zip,
                    expectedSize = provider.size,
                    expectedSha256 = provider.sha256,
                    readTimeoutMs = 180_000,
                ),
            )
        if (!fetched.ok) {
            lastError = "获取 ${provider.name} 插件失败：${fetched.detail ?: "下载或校验未通过"}"
            AppLog.w("ProxyHost", lastError ?: "")
            runCatching { zip.delete() }
            return false
        }

        return try {
            // 压缩包里只有一个同名 .so，直接按 zip 结构取，不假设路径深度。
            java.util.zip.ZipInputStream(FileInputStream(zip).buffered()).use { zin ->
                while (true) {
                    val entry = zin.nextEntry ?: break
                    if (entry.isDirectory || !entry.name.endsWith(".so")) continue
                    target.parentFile?.mkdirs()
                    FileOutputStream(target).use { out -> zin.copyTo(out, 256 * 1024) }
                    break
                }
            }
            zip.delete()
            if (target.isFile && target.length() > 500_000L) {
                Os.chmod(target.absolutePath, 493) // 0755
                true
            } else {
                target.delete()
                lastError = "${provider.name} 插件包内容不完整"
                false
            }
        } catch (_: Throwable) {
            zip.delete()
            target.delete()
            lastError = "${provider.name} 插件解包失败"
            false
        }
    }

    /**
     * 下载到文件。
     *
     * raw.githubusercontent.com 在部分网络下会被重置，所以失败时退回 GitHub API 的
     * `contents` 原始通道（带鉴权），两条路都不通才算失败。
     */
    private fun download(
        ctx: Context,
        url: String,
        target: File,
    ): Boolean {
        if (downloadOnce(ctx, url, target, raw = false)) return true
        val apiUrl =
            url
                .replace("https://raw.githubusercontent.com/", "https://api.github.com/repos/")
                .replace("/main/release-assets/", "/contents/release-assets/") + "?ref=main"
        return downloadOnce(ctx, apiUrl, target, raw = true)
    }

    private fun downloadOnce(
        ctx: Context,
        url: String,
        target: File,
        raw: Boolean,
    ): Boolean =
        try {
            val conn =
                (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 20_000
                    readTimeout = 180_000
                    instanceFollowRedirects = true
                    if (raw) {
                        // API 通道需要鉴权才不会被限流；用户没配令牌时也照常尝试匿名访问。
                        setRequestProperty("Accept", "application/vnd.github.raw")
                        GitHub.token(ctx)?.let { setRequestProperty("Authorization", "Bearer $it") }
                    }
                }
            // responseCode/读流抛异常（含非 2xx 分支）时也必须 disconnect（OCR r1 #3）。
            try {
                if (conn.responseCode !in 200..299) {
                    false
                } else {
                    target.parentFile?.mkdirs()
                    conn.inputStream.use { input ->
                        FileOutputStream(target).use { out -> input.copyTo(out, 256 * 1024) }
                    }
                    target.length() > 500_000L
                }
            } finally {
                runCatching { conn.disconnect() }
            }
        } catch (_: Throwable) {
            false
        }
}
