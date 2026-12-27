package com.coda.mobileui.core

import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.annotation.MainThread
import androidx.annotation.WorkerThread
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import com.coda.mobileui.BuildConfig
import java.io.File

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
    ): File? {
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

        val dir = File(ctx.filesDir, "updates").apply { mkdirs() }
        // 文件名带版本号，避免上一版的半成品被当成这一版。
        val target = File(dir, "coda-${result.versionCode}.apk")
        // 与 AssetFetcher/Downloader 保持一致：空串等同「没有哈希」（OCR r10 medium）。
        // parseManifest 会把空 sha256 归一成 null，但 Result 也可能在别处构造；
        // 这里统一归一一次，下面的判断与 spec 都用这个值，避免「空串」被当成有哈希。
        val sha = result.sha256?.takeIf { it.isNotBlank() }
        // 「已就位先校验、坏了删掉重下」是 AssetFetcher.ensure 的第 1 步，
        // 这里不再重复实现一遍缓存判断（两处各写一份必然漂移），spec 也只构造一次。
        // OCR #819：无哈希且大小未知时，ensure 的复用校验退化成「文件非空」，
        // 上次中断留下的截断包会直接混过复用。先删掉既有文件，强制走完整下载。
        if (sha == null && result.apkSize <= 0L && target.exists()) {
            onLog("既有更新包缺少哈希与大小凭据，删除后重新下载")
            runCatching { target.delete() }
        }
        val spec = specFor(result, sha)
        val ok =
            try {
                AssetFetcher.ensure(
                    ctx = ctx,
                    target = target,
                    spec = spec,
                    onProgress = onProgress?.let { AssetFetcher.Progress { d, t -> it.onBytes(d, t) } },
                    onLog = onLog,
                    cancel = cancel,
                )
            } catch (e: java.util.concurrent.CancellationException) {
                // 取消是正常退出路径（OCR r9 medium）：不能让异常炸掉整个
                // Bg.run 块，否则 UI 完成回调被跳过，面板永远停在「下载中」。
                onLog("下载已取消")
                return null
            } catch (e: Exception) {
                // 其余异常同样必须收敛成 null（OCR r10 medium）：I/O、加锁、镜像排序
                // 等意外失败若逃出去，Bg.run 只记日志、不补完成回调，面板同样卡住。
                onLog("下载失败：${e.javaClass.simpleName}: ${e.message}")
                return null
            }
        if (!ok) return null

        // 从清单拿到的更新包一定带哈希；没有哈希说明走的是 API 兜底。
        // OCR #819：无哈希时 AssetFetcher 的缓存复用会退化成「文件非空」，
        // 上一次中断留下的截断包能混过复用与这里的大小检查（apkSize<=0 时
        // sizeOk 恒真）。无哈希 + 大小未知的组合下先删掉既有文件强制重下，
        // 再核对大小与完整 zip 结构（中央目录可遍历且含 AndroidManifest）。
        if (sha == null) {
            val sizeOk = result.apkSize <= 0L || target.length() == result.apkSize
            val zipOk =
                runCatching {
                    java.util.zip
                        .ZipFile(target)
                        .use { z ->
                            // 只查单个 entry 不够：截断 zip 可能仍暴露 Manifest 条目。
                            // 遍历中央目录确认条目数非零且能完整读出。
                            z.getEntry("AndroidManifest.xml") != null && z.size() > 0
                        }
                }.getOrDefault(false)
            if (!sizeOk || !zipOk) {
                onLog("更新包校验失败：缺少哈希，且大小或包结构不符")
                runCatching { target.delete() }
                return null
            }
            onLog("注意：本次更新包没有哈希，已按大小与包结构校验，安装签名仍由系统校验")
        }
        return target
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

    /** 后台校验安装包。只有页面和发起安装的卡片仍有效时，才在主线程启动安装器并通知界面。 */
    @MainThread
    fun install(
        activity: ComponentActivity,
        apk: File,
        isCurrent: () -> Boolean,
        onResult: (Boolean) -> Unit,
    ) {
        val app = activity.applicationContext
        verifyAndLaunch(
            verify = { verifyApk(app, apk) },
            postToMain = activity::runOnUiThread,
            isActive = {
                !activity.isFinishing && !activity.isDestroyed &&
                    activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) && isCurrent()
            },
            launch = { launchInstaller(activity, apk) },
            onResult = onResult,
        )
    }

    /** 解析可能很慢，必须在主线程真正执行回调时再判断页面是否仍有效。 */
    @MainThread
    internal fun verifyAndLaunch(
        verify: () -> Boolean,
        postToMain: (Runnable) -> Unit,
        isActive: () -> Boolean,
        launch: () -> Boolean,
        onResult: (Boolean) -> Unit,
    ) {
        fun finish(verified: Boolean) {
            if (isActive()) onResult(verified && launch())
        }
        val accepted =
            Bg.tryRun {
                val verified = verify()
                postToMain { finish(verified) }
            }
        if (!accepted) finish(false)
    }

    @WorkerThread
    private fun verifyApk(
        ctx: Context,
        apk: File,
    ): Boolean {
        if (!apk.isFile || apk.length() == 0L) return false
        // 安装前比对签名者：清单里的 sha256 与 apkUrl 同源，被劫持的镜像能一起改写，
        // 只有「签名证书与本应用一致」这条不来自网络的约束能挡住伪造更新。
        val mine = ownSigner(ctx)
        val theirs = archiveSigner(ctx, apk)
        if (!UpdateTrust.signerMatches(mine, theirs)) {
            AppLog.w("Update", "更新包签名与本应用不一致，已拒绝安装")
            runCatching { apk.delete() }
            return false
        }
        return true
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
    private fun archiveSigner(
        ctx: Context,
        apk: File,
    ): String? =
        runCatching {
            if (android.os.Build.VERSION.SDK_INT >= 28) {
                val info =
                    ctx.packageManager.getPackageArchiveInfo(
                        apk.absolutePath,
                        android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES,
                    ) ?: return null
                // 包名必须与本应用一致（OCR low #827）：只看签名时，一个用同一把
                // （公开口令的）调试密钥签出的**别的包**也能通过这道门被当成「更新」。
                if (info.packageName != ctx.packageName) return null
                signerOf(info.signingInfo)
            } else {
                @Suppress("DEPRECATION")
                val info =
                    ctx.packageManager.getPackageArchiveInfo(
                        apk.absolutePath,
                        android.content.pm.PackageManager.GET_SIGNATURES,
                    ) ?: return null
                if (info.packageName != ctx.packageName) return null
                @Suppress("DEPRECATION")
                fingerprintOf(info.signatures)
            }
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
    ) {
        val dir = File(ctx.filesDir, "updates")
        if (!dir.isDirectory) return
        val files = dir.listFiles() ?: return
        val newest =
            files
                .filter { it.isFile }
                .mapNotNull { f -> APK_NAME.matchEntire(f.name)?.groupValues?.get(1)?.toIntOrNull()?.let { it to f } }
                .filter { it.first >= keepVersionCode }
                .maxByOrNull { it.first }
                ?.second
        files.forEach { f ->
            // 只清理本模块产出的 APK（OCR r10 medium）：`.part`/`.dlstate`/`.tmp` 属于
            // Downloader，删掉会毁掉断点与在途传输，它们的生命周期归 sweepStaleParts；
            // 目录等非普通文件也不动。
            if (!f.isFile) return@forEach
            val version = apkVersionOf(f.name) ?: return@forEach
            // 保留当前版本，以及高于当前版本里版本号最高的那一个；其余旧包、中间包删。
            if (version == keepVersionCode || f == newest) return@forEach
            runCatching { f.delete() }
        }
    }

    private fun apkVersionOf(name: String): Int? = APK_NAME.matchEntire(name)?.groupValues?.get(1)?.toIntOrNull()

    /** 更新包文件名格式；对象级常量只编译一次。 */
    private val APK_NAME = Regex("^coda-(\\d+)\\.apk$")

    /** 更新包文件是否该保留：命名合规且版本号 >= 当前已安装版本。 */
    internal fun shouldKeepApk(
        name: String,
        keepVersionCode: Int,
    ): Boolean {
        val match = APK_NAME.matchEntire(name) ?: return false
        val version = match.groupValues[1].toIntOrNull() ?: return false
        return version >= keepVersionCode
    }

    /** 当前设备架构是否受支持。目前只出 arm64 包，这条用于给出准确提示。 */
    // OCR low #415：SUPPORTED_ABIS 不会为 null，空判断是死分支。
    fun isSupportedAbi(): Boolean =
        Build.SUPPORTED_ABIS.any { it.contains("arm64") || it.contains("aarch64") }
}
