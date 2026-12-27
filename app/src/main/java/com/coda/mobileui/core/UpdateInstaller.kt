package com.coda.mobileui.core

import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.annotation.MainThread
import androidx.annotation.WorkerThread
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import androidx.lifecycle.Lifecycle
import com.coda.mobileui.BuildConfig
import java.io.File
import java.nio.file.Files
import java.util.UUID

/**
 * 应用内更新的「取」这一半：下载 APK 并交给系统安装器。
 *
 * 下载复用 [AssetFetcher]：它已经带了 ping 筛活、测速排序、逐源 sha256 校验和
 * 「校验不过就换源」的降级。这里不重复实现，只负责把「更新」翻译成它的 Spec。
 *
 * 一个刻意的取舍：清单给了 sha256 就强制校验，校验不过一律不安装。
 * 镜像返回被改写的内容是真实发生过的事故（大小完全相同、内容不同、装上去报
 * 「没有签名」），更新通道比普通资产更该守住这条线。
 */
internal object UpdateInstaller {
    /** 一次下载绑定的内容身份。无清单摘要时，sha256 仅用于锁定本次新下载的字节，不能跨请求复用。 */
    data class Apk(
        val file: File,
        val versionCode: Int,
        val channel: String,
        val sha256: String,
    )

    /** 下载进度。 */
    fun interface Progress {
        fun onBytes(
            done: Long,
            total: Long,
        )
    }

    /**
     * 下载更新包到应用私有目录。
     *
     * 放私有目录而不是 Download：安装完就删，不占用户可见空间，也不需要存储权限。
     * FileProvider 已经把 files-path 纳入可共享范围（见 res/xml/file_paths.xml），
     * 所以这里能直接把它交给安装器。
     *
     * 同步执行，必须放后台线程。
     */
    fun download(
        ctx: Context,
        result: UpdateChecker.Result,
        onProgress: Progress? = null,
        onLog: (String) -> Unit = {},
        cancel: Downloader.Cancel? = null,
    ): Apk? {
        if (result.channel != UpdateChecker.channel) {
            onLog("更新渠道不匹配，已拒绝下载")
            return null
        }
        if (result.apkUrl.isEmpty() || result.versionCode <= 0) {
            onLog("更新信息不完整，无法下载")
            return null
        }
        // 更新包地址来自清单/接口，必须限制成 https 且带主机名：
        // 允许 http 或相对地址等于把安装包交给中间人替换。
        if (!isTrustedUrl(result.apkUrl)) {
            onLog("更新地址不合法，已拒绝下载：${result.apkUrl.take(120)}")
            return null
        }

        return try {
            val dir = File(ctx.filesDir, "updates").apply { mkdirs() }
            fetchApk(dir, result, onLog, cancel) { target, spec ->
                AssetFetcher.ensure(
                    ctx = ctx,
                    target = target,
                    spec = spec,
                    onProgress = onProgress?.let { AssetFetcher.Progress { d, t -> it.onBytes(d, t) } },
                    onLog = onLog,
                    cancel = cancel,
                )
            }
        } catch (e: java.util.concurrent.CancellationException) {
            // 取消或异常都要补完 UI 回调，不能让面板一直停在「下载中」。
            onLog("下载已取消：${e.message.orEmpty()}")
            null
        } catch (e: Exception) {
            onLog("下载失败：${e.javaClass.simpleName}: ${e.message}")
            null
        }
    }

    @WorkerThread
    internal fun fetchApk(
        dir: File,
        result: UpdateChecker.Result,
        onLog: (String) -> Unit = {},
        cancel: Downloader.Cancel? = null,
        ensure: (File, AssetFetcher.Spec) -> Boolean,
    ): Apk? {
        val sha = result.sha256?.takeIf { it.isNotBlank() }?.lowercase()
        if (sha != null && !SHA256.matches(sha)) return null
        // 同版本重发不能改写已交给卡片或 FileProvider 的路径。没有摘要时每次使用新路径，
        // 连同 Downloader 按目标名派生的分片一起隔离，绝不按大小复用。
        val id = sha ?: randomId()
        val target = File(dir, "coda-${result.versionCode}-$id.apk")
        if (!ensure(target, specFor(result, sha))) return null
        if (sha == null) {
            val sizeOk = result.apkSize <= 0L || target.length() == result.apkSize
            val zipOk =
                runCatching {
                    java.util.zip.ZipFile(target).use { z ->
                        z.getEntry("AndroidManifest.xml") != null && z.size() > 0
                    }
                }.getOrDefault(false)
            if (!sizeOk || !zipOk) {
                onLog("更新包校验失败：缺少哈希，且大小或包结构不符")
                target.delete()
                return null
            }
            onLog("注意：本次更新包没有哈希，已按大小与包结构校验，安装前仍会核对签名")
        }
        if (!target.setReadOnly()) return null
        val digest = sha ?: AssetFetcher.sha256(target, cancel) ?: return null
        return Apk(target, result.versionCode, result.channel, digest)
    }

    /**
     * 更新地址是否可信。
     *
     * 只接受 https 且带主机名的绝对地址；`file:`、`content:`、`http:` 与相对路径一律拒绝，
     * 否则镜像被劫持时可以直接把下载目标换成任意地址。
     */
    private fun isTrustedUrl(url: String): Boolean {
        val uri =
            runCatching { java.net.URI(url.trim()) }.getOrElse { return false }
        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        val host = uri.host ?: return false
        return host.isNotBlank() && !host.contains(' ')
    }

    private fun specFor(
        result: UpdateChecker.Result,
        sha: String?,
    ) = AssetFetcher.Spec(
        // 更新包不在 APK 内，assetPath 给一个必然不存在的名字，让 AssetFetcher 跳过释放步骤。
        assetPath = "updates/not-bundled",
        remoteUrl = result.apkUrl,
        sha256 = sha,
        size = result.apkSize,
    )

    enum class InstallResult {
        LAUNCHED,
        FAILED,
        PAUSED,
    }

    /** 后台校验安装包，只有页面和发起安装的卡片仍有效时才启动安装器。 */
    @MainThread
    fun install(
        activity: ComponentActivity,
        apk: Apk,
        isCurrent: () -> Boolean,
        onResult: (InstallResult) -> Unit,
    ) {
        val app = activity.applicationContext
        verifyAndLaunch(
            apk = apk,
            verifyArchive = { UpdateTrust.signerMatches(ownSigner(app), archiveSigner(app, it)) },
            postToMain = activity::runOnUiThread,
            lifecycle = activity.lifecycle,
            isCurrent = { !activity.isFinishing && !activity.isDestroyed && isCurrent() },
            launch = { launchInstaller(activity, it) },
            onResult = onResult,
        )
    }

    /** 解析可能很慢，必须在主线程真正执行回调时再判断页面是否仍有效。 */
    @MainThread
    internal fun verifyAndLaunch(
        apk: Apk,
        verifyArchive: (Apk) -> Boolean,
        postToMain: (Runnable) -> Unit,
        lifecycle: Lifecycle,
        isCurrent: () -> Boolean,
        launch: (File) -> Boolean,
        onResult: (InstallResult) -> Unit,
    ) {
        fun finish(verified: File?) {
            val state = lifecycle.currentState
            if (state == Lifecycle.State.DESTROYED || !isCurrent()) return
            // 停止的页面仍保留卡片：结束「校验中」并允许重试，恢复前台时不自动启动安装器。
            val result =
                when {
                    verified == null -> InstallResult.FAILED
                    !state.isAtLeast(Lifecycle.State.STARTED) -> InstallResult.PAUSED
                    launch(verified) -> InstallResult.LAUNCHED
                    else -> InstallResult.FAILED
                }
            onResult(result)
        }
        val accepted =
            Bg.tryRun {
                val verified = prepareForInstall(apk, verifyArchive)
                postToMain { finish(verified) }
            }
        if (!accepted) finish(null)
    }

    /**
     * FileProvider 在安装器读取 URI 时才打开文件。先给只读包建独占硬链接，再对该链接验签、
     * 验版本和摘要；即使主线程排队期间下载路径被替换，安装器打开的仍是校验过的那份字节。
     */
    @WorkerThread
    internal fun prepareForInstall(
        apk: Apk,
        verifyArchive: (Apk) -> Boolean,
    ): File? {
        if (apk.channel != UpdateChecker.channel || !apk.file.isFile || apk.file.length() == 0L) return null
        // 硬链接与原包共享 mtime，可能早在几天前就下载好了。把本次交付时间记在链接名里。
        val link = File(apk.file.parentFile, "install-${System.currentTimeMillis()}-${randomId()}.apk")
        try {
            Files.createLink(link.toPath(), apk.file.toPath())
            if (verifyArchive(apk.copy(file = link)) && apk.sha256.equals(AssetFetcher.sha256(link), ignoreCase = true)) {
                return link
            }
            AppLog.w("Update", "更新包身份、签名或摘要与预期不一致，已拒绝安装")
            // 损坏的缓存不能一直让静默卡片显示「已就绪」。不删除已经被替换的新文件。
            if (Files.isSameFile(apk.file.toPath(), link.toPath())) apk.file.delete()
        } catch (e: Exception) {
            AppLog.w("Update", "准备安装包失败：${e.javaClass.simpleName}: ${e.message}")
        }
        link.delete()
        return null
    }

    @MainThread
    private fun launchInstaller(
        activity: ComponentActivity,
        apk: File,
    ): Boolean =
        try {
            val uri =
                FileProvider.getUriForFile(
                    activity,
                    "${BuildConfig.APPLICATION_ID}.workspacefiles",
                    apk,
                )
            val intent =
                Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            activity.startActivity(intent)
            true
        } catch (e: Exception) {
            // 不能静默：无安装器（ActivityNotFound）、FileProvider 配置错
            // （IllegalArgument）、URI 授权失败（Security）都要留下可排查的日志，
            // 否则用户侧只剩「点了没反应」。Error 不拦，让它照常传播。
            AppLog.w("Update", "启动安装器失败：${e.javaClass.simpleName}: ${e.message}")
            false
        }

    /**
     * 本应用当前的签名证书 SHA-256。
     *
     * 以运行时自身的证书为基准，dev 与 release 各自成立，不需要构建期注入常量；
     * 取不到时返回 null，调用方据此拒绝安装。
     */
    private fun ownSigner(ctx: Context): String? =
        runCatching {
            // GET_SIGNING_CERTIFICATES/signingInfo 仅 API 28+（#754）：
            // minSdk 26，Android 8.x 上标志被忽略、signingInfo 为 null，
            // 两个指纹都取不到 → 所有更新被拒。低版本退回 GET_SIGNATURES。
            if (android.os.Build.VERSION.SDK_INT >= 28) {
                val info =
                    ctx.packageManager.getPackageInfo(
                        ctx.packageName,
                        android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES,
                    )
                signerOf(info.signingInfo)
            } else {
                @Suppress("DEPRECATION")
                val info =
                    ctx.packageManager.getPackageInfo(
                        ctx.packageName,
                        android.content.pm.PackageManager.GET_SIGNATURES,
                    )
                @Suppress("DEPRECATION")
                fingerprintOf(info.signatures)
            }
        }.getOrNull()

    /** 待安装 APK 的签名证书 SHA-256。 */
    @Suppress("DEPRECATION")
    private fun archiveSigner(
        ctx: Context,
        apk: Apk,
    ): String? =
        runCatching {
            val flags =
                if (Build.VERSION.SDK_INT >= 28) {
                    android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES
                } else {
                    android.content.pm.PackageManager.GET_SIGNATURES
                }
            val info = ctx.packageManager.getPackageArchiveInfo(apk.file.absolutePath, flags) ?: return null
            if (info.packageName != ctx.packageName || PackageInfoCompat.getLongVersionCode(info) != apk.versionCode.toLong()) {
                return null
            }
            if (Build.VERSION.SDK_INT >= 28) signerOf(info.signingInfo) else fingerprintOf(info.signatures)
        }.getOrNull()

    private val hexDigits = "0123456789ABCDEF".toCharArray()

    /**
     * 签名数组 → 第一个签名者的证书 SHA-256 指纹（大写 hex）。
     *
     * ownSigner/archiveSigner 的 API<28 分支与 signerOf 共用这一份
     * （OCR r8 low）：查表拼 hex，不用逐字节 String.format——那有
     * locale 敏感性且每字节一次格式化开销。
     */
    private fun fingerprintOf(signatures: Array<android.content.pm.Signature>?): String? {
        val cert = signatures?.firstOrNull()?.toByteArray() ?: return null
        val digest =
            java.security.MessageDigest
                .getInstance("SHA-256")
                .digest(cert)
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            val v = b.toInt() and 0xFF
            sb.append(hexDigits[v ushr 4]).append(hexDigits[v and 0x0F])
        }
        return sb.toString()
    }

    /** 从 signingInfo 取第一个签名者的证书指纹；多签名者时只认第一个（本应用单签名）。 */
    private fun signerOf(signingInfo: android.content.pm.SigningInfo?): String? =
        fingerprintOf(signingInfo?.apkContentsSigners)

    /**
     * 清理旧的更新包。
     *
     * 升级完成后比 [keepVersionCode] 旧的包没用了，但它可能占几十 MB。
     * OCR #819：待安装的新包只保留版本号最高的一个——dev 渠道每天出更高
     * versionCode 的包，用户推迟安装时「>= 当前版本全保留」会让 updates
     * 目录无限膨胀（每个被推迟的包几十 MB）。当前版本 + 最高版本各留一份。
     */
    fun cleanup(
        ctx: Context,
        keepVersionCode: Int,
    ) = cleanup(File(ctx.filesDir, "updates"), keepVersionCode)

    internal fun cleanup(
        dir: File,
        keepVersionCode: Int,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val files = dir.listFiles() ?: return
        // 同一版本可能有多份重发包或无摘要下载，只保留最后下载的一份。
        val candidates =
            files
                .filter { it.isFile }
                .mapNotNull { f -> apkVersionOf(f.name)?.let { it to f } }
                .filter { it.first >= keepVersionCode }
                .sortedByDescending { it.second.lastModified() }
        val current = candidates.firstOrNull { it.first == keepVersionCode }?.second
        val newest = candidates.maxByOrNull { it.first }?.second
        files.forEach { f ->
            // 只清理本模块产出的 APK（OCR r10 medium）：`.part`/`.dlstate`/`.tmp` 属于
            // Downloader，删掉会毁掉断点与在途传输，它们的生命周期归 sweepStaleParts；
            // 目录等非普通文件也不动。
            if (!f.isFile) return@forEach
            // 安装器首次打开 URI 可能触发本应用冷启动，不能按进程更替清理链接。
            val handoff = HANDOFF_NAME.matchEntire(f.name)
            if (handoff != null) {
                val handedOffAt = handoff.groupValues[1].toLongOrNull() ?: return@forEach
                if (nowMs - handedOffAt >= HANDOFF_GRACE_MS) f.delete()
                return@forEach
            }
            if (apkVersionOf(f.name) == null || f == current || f == newest) return@forEach
            runCatching { f.delete() }
        }
    }

    private fun apkVersionOf(name: String): Int? {
        val match = APK_NAME.matchEntire(name) ?: return null
        return match.groupValues[1].toIntOrNull()
    }

    private fun randomId(): String = UUID.randomUUID().toString().replace("-", "")

    private const val HANDOFF_GRACE_MS = 24L * 60 * 60 * 1000
    private val HANDOFF_NAME = Regex("install-([0-9]{1,19})-[0-9a-f]{32}\\.apk")
    private val SHA256 = Regex("[0-9a-f]{64}")

    /** 同时清理旧版文件、摘要命名的文件和无摘要时的单次下载。 */
    private val APK_NAME = Regex("^coda-(\\d+)(?:-(?:[0-9a-f]{64}|[0-9a-f]{32}))?\\.apk$")

    /** 更新包文件是否该保留：命名合规且版本号 >= 当前已安装版本。 */
    internal fun shouldKeepApk(
        name: String,
        keepVersionCode: Int,
    ): Boolean = apkVersionOf(name)?.let { it >= keepVersionCode } ?: false

    /** 当前设备架构是否受支持。目前只出 arm64 包，这条用于给出准确提示。 */
    // OCR low #415：SUPPORTED_ABIS 不会为 null，空判断是死分支。
    fun isSupportedAbi(): Boolean =
        Build.SUPPORTED_ABIS.any { it.contains("arm64") || it.contains("aarch64") }
}
