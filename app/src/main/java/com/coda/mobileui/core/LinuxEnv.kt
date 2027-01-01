package com.coda.mobileui.core

import android.content.Context
import android.system.Os
import org.json.JSONArray
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream

/**
 * 内置 Linux 环境。
 *
 * 应用只随包携带两样东西：PRoot 引导集与一份 Alpine 根文件系统归档。首次启动把它们释放到
 * `files/linux`，之后每次开终端就只是 execve(proot) 加一次 ptrace 初始化，装配开销只付一次。
 *
 * 这里同时产出进容器所需的启动参数。容器内不继承宿主的 PATH 与 HOME，一律由 entry 里的
 * env -i 重新给出，避免把 Android 的目录布局带进去。
 */
class LinuxEnv(
    private val ctx: Context,
) {
    companion object {
        /** 注入内核的环境变量，与内核的终端拓展契约同名。 */
        const val ENV_SHELL = "ZCODE_TERMINAL_SHELL"
        const val ENV_DIALECT = "ZCODE_TERMINAL_DIALECT"
        const val ENV_LOGIN = "ZCODE_TERMINAL_LOGIN"
        const val ENV_PATH = "ZCODE_TERMINAL_PATH"
        const val ENV_LAUNCH_EXEC = "ZCODE_TERMINAL_LAUNCH_EXEC"
        const val ENV_LAUNCH_PREFIX = "ZCODE_TERMINAL_LAUNCH_PREFIX"
        const val ENV_LAUNCH_ENTRY = "ZCODE_TERMINAL_LAUNCH_ENTRY"

        private const val ASSET_ROOT = "linux"
        private const val VERSION_ASSET = "$ASSET_ROOT/version.txt"

        /**
         * 根文件系统归档的候选资产名。
         *
         * 仓库里存的是 gzip 压缩的 `rootfs.tar.gz`，但打包链路会在打 APK 时把它解压掉并去掉
         * `.gz` 扩展名，最终包内出现的是 `rootfs.tar`。两个名字都作为候选，读取时按魔数判断
         * 是否还需要解压，名字变了也不会让装配失败。
         */
        private val ROOTFS_ASSETS = listOf("$ASSET_ROOT/rootfs.tar", "$ASSET_ROOT/rootfs.tar.gz")

        internal const val MARKER = ".installed"
        private const val LOCK = ".installing"
        private const val LINK2SYMLINK_MARK = ".link2symlink"
        private const val MINIMAL_BINDS_MARK = ".minimalbinds"

        /** 引导集：资产路径到运行目录相对路径。总共四个文件，约 300 KB。 */
        private val BOOTSTRAP =
            listOf(
                "$ASSET_ROOT/bin/proot" to "bin/proot",
                "$ASSET_ROOT/bin/loader" to "bin/loader",
                "$ASSET_ROOT/lib/libtalloc.so.2" to "lib/libtalloc.so.2",
                "$ASSET_ROOT/lib/libandroid-shmem.so" to "lib/libandroid-shmem.so",
            )

        /** 容器内的 PATH，固定值，与宿主无关。 */
        private const val GUEST_PATH =
            "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"

        /**
         * 绑进容器的宿主路径，格式为源路径到容器内路径（null 表示同名）。
         *
         * Android 各版本暴露的目录并不一致，这里只登记候选，实际绑定时逐个检查是否存在，
         * 缺哪个就跳过哪个——任何一项缺失都不该让终端起不来。
         */
        private val BIND_CANDIDATES =
            listOf(
                "/dev" to null,
                "/proc" to null,
                "/sys" to null,
                "/dev/pts" to null,
                "/data/local/tmp" to null,
                "/storage/emulated/0" to "/sdcard",
                "/storage/emulated/0" to "/storage/emulated/0",
                "/proc/self/fd" to "/dev/fd",
                "/proc/self/fd/0" to "/dev/stdin",
                "/proc/self/fd/1" to "/dev/stdout",
                "/proc/self/fd/2" to "/dev/stderr",
            )

        private const val LOCK_TIMEOUT_MS = 180_000L
        private const val PROBE_TIMEOUT_SECONDS = 20L

        /** DNS 解析结果的复用窗口：避免每条容器命令都做一次 ConnectivityManager 的 IPC 往返。 */
        private const val DNS_CACHE_MS = 30_000L

        /**
         * 缺了就等于环境残废的符号链接（当前归档里只有 `/bin/sh`）。
         *
         * 解包时这类链接创建失败不能只记一笔日志：探针只跑 `/bin/true`，缺 sh 的
         * rootfs 照样能通过自检，装上去就是一个起不来的终端。
         */
        private val CRITICAL_LINKS = setOf("bin/sh")

        /**
         * 最小绑定集：只保留设备节点与进程文件系统。
         *
         * 完整绑定集里的 `/sys`、`/dev/pts`、`/proc/self/fd`、`/storage/emulated/0`、`/data/local/tmp`
         * 在不同 Android 版本与权限状态下不一定能绑，任一项失败 proot 会直接起不来。
         * 完整集探测不通过时退到这一档，换掉一部分便利性保住终端可用。
         */
        private val MINIMAL_BIND_CANDIDATES =
            listOf(
                "/dev" to null,
                "/dev/pts" to null,
                "/proc" to null,
            )

        /** 权限常量：Kotlin 没有八进制字面量，这里写十进制并在注释里标出八进制。 */
        private const val MODE_EXEC = 493 // 0755
        private const val MODE_FILE = 420 // 0644
        private const val MODE_PRIVATE = 384 // 0600

        /**
         * 符号链接是否仍落在解包目录内。
         *
         * 只做词法归一：`..` 逐段消解后比较前缀。绝对目标不拒绝而是重定位到
         * guest 根（#767）：proot 下 `/bin/sh -> /bin/busybox` 这类 rootfs 标准
         * 链接按 guest 根解析，落点就在 dest 里，一刀切拒绝会静默丢掉 sh、
         * loader 链接，留下探针能过但实际残废的环境。重定位后仍做同一套
         * 包含检查，`/../../etc` 这类穿越照样拒绝。
         *
         * 归档里的链接不需要先存在，所以不能靠 canonicalPath（它会跟随已存在的链接）。
         *
         * 放在 companion 里是为了能直接被单元测试覆盖，不需要构造带 Context 的实例。
         */
        internal fun symlinkStaysInside(
            dest: File,
            relative: String,
            linkName: String,
        ): Boolean {
            if (linkName.isEmpty()) return false
            val base = dest.absolutePath.trimEnd('/')
            val resolved =
                if (linkName.startsWith("/")) {
                    // 绝对目标 = guest 根下的路径：剥掉前导斜杠接到 dest 上。
                    java.nio.file.Paths
                        .get(base, linkName.trimStart('/'))
                        .normalize()
                        .toString()
                } else {
                    val parent = File(dest, relative).parentFile?.absolutePath ?: base
                    java.nio.file.Paths
                        .get(parent, linkName)
                        .normalize()
                        .toString()
                }
            return resolved == base || resolved.startsWith("$base/")
        }

        /**
         * 绝对目标的宿主安全落盘形式（OCR r9 high）。
         *
         * [symlinkStaysInside] 校验的是重定位到 guest 根后的路径，但直接
         * `Os.symlink(原始绝对目标)` 在宿主侧指向真实 `/data` 等目录：后续
         * 普通成员经这条链接写出会穿透到宿主机。这里把绝对目标改写成
         * 「相对链接自身父目录」的相对路径，宿主与 proot 两侧解析到同一落点。
         * 相对目标原样返回；重定位后越界（含 `x -> /`）返回 null，拒绝创建。
         */
        internal fun rebasedLinkTarget(
            dest: File,
            relative: String,
            linkName: String,
        ): String? {
            if (linkName.isEmpty()) return null
            if (!linkName.startsWith("/")) return linkName
            val base = dest.absolutePath.trimEnd('/')
            val rebased =
                java.nio.file.Paths
                    .get(base, linkName.trimStart('/'))
                    .normalize()
                    .toString()
            if (rebased == base || !rebased.startsWith("$base/")) return null
            val parent = File(dest, relative).parentFile?.toPath() ?: java.nio.file.Paths.get(base)
            return parent.relativize(java.nio.file.Paths.get(rebased)).toString()
        }
    }

    val home: File = File(ctx.filesDir, "linux")

    /** 根文件系统目录，装配完成后存在于 [home] 下。 */
    val rootfs: File = File(home, "rootfs")

    /** 宿主页缓存用的临时目录，会作为容器的 /dev/shm。 */
    private val tmpDir: File = File(ctx.filesDir, "tmp")

    private val binDir: File = File(home, "bin")
    private val marker: File = File(home, MARKER)

    // .installed 是备份协议中的成功探测标记。探测失败不应抹掉已经完成的解包。
    private val extracted = File(home, ".rootfs-version")
    private val lockDir: File = File(home, LOCK)
    private val link2symlinkMark: File = File(home, LINK2SYMLINK_MARK)
    private val minimalBindsMark: File = File(home, MINIMAL_BINDS_MARK)

    /**
     * 最近一次解析到的 DNS 与时间。
     *
     * builder() 每条命令都会走 ensureResolvConf()，网络不变时没必要每次都做一遍
     * ConnectivityManager.allNetworks + getLinkProperties 的 IPC 往返；这里按
     * [DNS_CACHE_MS] 复用上一次结果，网络切换后最多延迟一个缓存周期跟上。
     */
    @Volatile
    private var dnsCache: Pair<Long, List<String>>? = null

    val prootPath: String get() = File(binDir, "proot").absolutePath

    private val loaderPath: String get() = File(binDir, "loader").absolutePath

    /** 环境是否已装配就绪。 */
    fun isReady(): Boolean =
        try {
            marker.isFile && rootfs.isDirectory && BOOTSTRAP.all { File(home, it.second).isFile }
        } catch (_: Throwable) {
            false
        }

    private fun File.matchesVersion(version: String) = runCatching { readText().trim() == version }.getOrDefault(false)

    private fun isReadyFor(wanted: String): Boolean = isReady() && marker.matchesVersion(wanted)

    /**
     * 装配环境；已装配且资产版本一致时直接返回。
     *
     * 只做一次的操作都收在这里：释放引导集、解归档、探测 proot 能力。
     * 装配完成后会做一次真实的 proot 启动探测，探测失败也照样返回结果，
     * 由调用方决定要不要退回其他终端。
     */
    fun ensureReady(onProgress: (String) -> Unit = {}): Boolean = install(onProgress, ::extractRootfs, ::probe)

    /**
     * 工作台可能先于核心启动。只在独立入口取恢复门，直到同步解包和探测全部结束。
     * 核心走 [ensureReady]：父线程已经持门并 join 装配线程，子线程不可再次取门。
     */
    internal fun ensureWorkspaceReady(
        onProgress: (String) -> Unit,
        extract: () -> Unit = ::extractRootfs,
        probe: (LaunchPlan) -> Boolean = ::probe,
    ): Boolean {
        var ready = false
        BackupRollback.withRecoveredSettings(ctx) {
            ready = install(onProgress, extract, probe)
        }
        return ready
    }

    internal fun install(
        onProgress: (String) -> Unit,
        extract: () -> Unit,
        probe: (LaunchPlan) -> Boolean,
    ): Boolean {
        val wanted =
            assetVersion() ?: run {
                AppLog.e("LinuxEnv", "读取不到版本资产，无法判断环境版本")
                return false
            }
        // version.txt 版本化的是 rootfs。小引导集另行核对，更新 loader 不需要换掉用户目录。
        if (isReadyFor(wanted) && bootstrapCurrent()) return true
        AppLog.i("LinuxEnv", "开始装配环境：wanted=$wanted，已有根文件系统=${rootfs.isDirectory}")

        home.mkdirs()
        // mkdirs 返回 false 有两种含义：锁目录已被别的装配持有，或者连 home 都建不出来
        // （存储满、被卸载）。后者再等 LOCK_TIMEOUT_MS 也不会好转，直接失败，别空转。
        var locked = lockDir.mkdirs()
        if (!locked && !lockDir.isDirectory) {
            AppLog.e("LinuxEnv", "无法创建装配锁目录：${lockDir.absolutePath}")
            onProgress("Linux 环境装配失败：应用存储不可写")
            return false
        }
        if (!locked && reclaimStaleLock()) {
            locked = lockDir.mkdirs()
        }
        if (!locked) {
            onProgress("Linux 环境正在装配，等待完成…")
            val deadline = System.currentTimeMillis() + LOCK_TIMEOUT_MS
            while (lockDir.exists() && System.currentTimeMillis() < deadline) {
                // 等待期间持有者也可能崩溃退出：锁一旦超过有效期就收回接着装配，
                // 而不是等满 LOCK_TIMEOUT_MS 后返回 false、让环境永久卡住。
                if (reclaimStaleLock()) {
                    locked = lockDir.mkdirs()
                    break
                }
                try {
                    Thread.sleep(300)
                } catch (_: InterruptedException) {
                    break
                }
            }
            if (!locked) {
                // 等到的环境必须正是本次要的版本：并发装配时对方可能装的是旧资产，
                // 只看 isReady 会启动到过期 rootfs，随后所有依赖新版本的操作都会莫名失败。
                return isReadyFor(wanted) && bootstrapCurrent()
            }
        }

        return try {
            tmpDir.mkdirs()
            onProgress("释放 Linux 引导程序…")
            releaseBootstrap()
            // 兼容只有 .installed 的同版备份；不要因补齐宿主引导文件而覆盖已恢复的用户目录。
            if (isReadyFor(wanted)) return true
            val shell = File(rootfs, "bin/sh")
            if (!extracted.matchesVersion(wanted) || !shell.isFile) {
                touchLock()
                onProgress("装配 Linux 环境（首次约需数十秒）…")
                check(!marker.exists() || marker.delete())
                check(!extracted.exists() || extracted.delete())
                extract()
                check(shell.isFile) { "Linux 环境缺少 /bin/sh" }
                extracted.writeText(wanted)
            }
            touchLock()
            // 分级探测：从功能最全到最保守依次试，第一档能起来就按它启动。
            // 组合是 --link2symlink 有无乘绑定集完整与否，共四档。任一档通过即可，
            // 这样宿主上某个可选绑定路径不可用也不会让整个终端消失。
            val plan =
                listOf(
                    LaunchPlan(link2symlink = true, minimalBinds = false),
                    LaunchPlan(link2symlink = true, minimalBinds = true),
                    LaunchPlan(link2symlink = false, minimalBinds = false),
                    LaunchPlan(link2symlink = false, minimalBinds = true),
                ).firstOrNull {
                    val ok = probe(it)
                    // 每次探测最长 20 秒；逐档刷新锁时间戳，避免慢设备上被等待方误判为失效锁。
                    touchLock()
                    ok
                }
            if (plan == null) {
                AppLog.e("LinuxEnv", "四档启动探测全部失败，环境不可用")
                onProgress("Linux 环境自检未通过，将退回内置终端")
                return false
            }
            // 记下最终选用哪一档：绑定集/链接模式的差异是很多"能起但功能缺失"问题的根源。
            AppLog.i(
                "LinuxEnv",
                "环境就绪：link2symlink=${plan.link2symlink} minimalBinds=${plan.minimalBinds}",
            )
            link2symlinkMark.writeText(if (plan.link2symlink) "1" else "0")
            minimalBindsMark.writeText(if (plan.minimalBinds) "1" else "0")
            marker.writeText(wanted)
            onProgress("Linux 环境就绪")
            true
        } catch (t: Throwable) {
            onProgress("Linux 环境装配失败：${t.message}")
            false
        } finally {
            lockDir.delete()
        }
    }

    /** 刷新装配锁的时间戳：持有者还在跑就别让等待方按失效锁收回。 */
    private fun touchLock() {
        runCatching { lockDir.setLastModified(System.currentTimeMillis()) }
    }

    /**
     * 收回失效的装配锁。
     *
     * 进程被杀时 finally 里的 delete 不会执行，锁会永久留在盘上：之后每次
     * ensureReady 都白等满 LOCK_TIMEOUT_MS 再返回 false，环境等于永久不可用。
     * 锁目录的 mtime 由持有者在各装配阶段刷新（见 touchLock），超过
     * [LOCK_TIMEOUT_MS] 没更新即视为失效。
     */
    private fun reclaimStaleLock(): Boolean {
        val age = System.currentTimeMillis() - lockDir.lastModified()
        if (age <= LOCK_TIMEOUT_MS) return false
        if (!lockDir.delete()) return false
        AppLog.w("LinuxEnv", "收回失效的装配锁（${age}ms 未更新）：${lockDir.absolutePath}")
        return true
    }

    /**
     * 把 GitHub 令牌同步进容器，并写容器内的 Git 全局配置。
     *
     * gh 与 git 共用同一份认证：gh 读 hosts.yml，git 的凭据助手直接转调 gh，
     * 这样拿到令牌后两边的 push 与 api 调用都能用。
     *
     * 没有令牌时也照样写 .gitconfig：安全目录这一项与认证无关，缺了它工作区会被 git 判成
     * 属主可疑，读操作全部失败，而写操作照常成功，表现就是初始化完成后界面一直说没初始化。
     */
    fun syncGitHubCredentials() {
        if (!rootfs.isDirectory) return
        val token = GitHub.token(ctx)
        // 登录名来自 GitHub API / SharedPreferences，会被原样拼进 hosts.yml 的
        // `user:` 与 .gitconfig 的 `name`/`email`。带换行或 YAML/gitconfig 元字符的
        // 名字等于往这两个文件里注入额外的键/段，落盘前只保留用户名的合法字符。
        val login = sanitizeLogin(GitHub.loginName(ctx).orEmpty())

        if (!token.isNullOrEmpty()) {
            val hosts =
                buildString {
                    append("github.com:\n")
                    append("    oauth_token: ").append(token).append('\n')
                    append("    git_protocol: https\n")
                    if (login.isNotEmpty()) append("    user: ").append(login).append('\n')
                }
            writeFile(File(rootfs, "root/.config/gh/hosts.yml"), hosts, MODE_PRIVATE)
        } else {
            // 登出后必须把容器里的凭据一并清掉：只清应用侧的 SharedPreferences，
            // hosts.yml 里的旧令牌会一直留着，git push 会带着已作废的令牌去认证，
            // 表现是"明明退出登录了还能推上去/一直报 401"。
            runCatching { File(rootfs, "root/.config/gh/hosts.yml").delete() }
        }

        val gitConfig =
            buildString {
                // gh 的 credential helper 只有登录时才有意义；登出后如果不摘掉，
                // 每次 git push/pull 都会先去调 gh auth git-credential，失败后
                // 还可能弹出 gh 自己的交互提示，把本该干净的失败信息搅浑。
                if (!token.isNullOrEmpty()) {
                    append("[credential \"https://github.com\"]\n")
                    append("\thelper = !gh auth git-credential\n")
                    append("[credential \"https://gist.github.com\"]\n")
                    append("\thelper = !gh auth git-credential\n")
                }
                append("[init]\n")
                append("\tdefaultBranch = main\n")
                // 首次推送自动建立上游（git ≥ 2.37）：init + remote add 之后
                // 裸 git push 会报 "no upstream branch"（#96）。
                // 旧版本 git 会忽略这个未知键，Git.push 里还有显式 -u 重试兜底。
                append("[push]\n")
                append("\tautoSetupRemote = true\n")
                // 容器里的进程身份是伪造的 root，宿主 /sdcard 上的文件属主却是应用自身。
                // 不开这个口子，git 会把工作区判成属主可疑：init 成功，status、rev-parse、log 全挂。
                // 这里保留全局兜底（终端标签里用户手敲 git 也要能用）；
                // 应用自己发起的命令另走 Git.safeDirectory 精确豁免当前工作区（#518）。
                append("[safe]\n")
                append("\tdirectory = *\n")
                if (login.isNotEmpty()) {
                    append("[user]\n")
                    append("\tname = ").append(login).append('\n')
                    append("\temail = ").append(login).append("@users.noreply.github.com\n")
                }
            }
        writeFile(File(rootfs, "root/.gitconfig"), gitConfig, MODE_FILE)
    }

    /** proot 的前缀参数：进入 rootfs、伪造 root、设定初始工作目录并绑定宿主目录。 */
    fun launchPrefix(): List<String> {
        val out = mutableListOf("-0", "-r", rootfs.absolutePath)
        if (runCatching { link2symlinkMark.readText().trim() }.getOrNull() == "1") {
            out += "--link2symlink"
        }
        out += listOf("-w", "/root")
        for ((source, guest) in activeBinds()) {
            out += "-b"
            out += if (guest == null || guest == source) source else "$source:$guest"
        }
        return out
    }

    /** 交给内核的环境变量补丁。 */
    fun env(): Map<String, String> {
        val prefix = JSONArray(launchPrefix())
        val entry =
            JSONArray(
                listOf(
                    "/usr/bin/env",
                    "-i",
                    "HOME=/root",
                    "SHELL=/bin/bash",
                    "TERM=xterm-256color",
                    "LANG=C.UTF-8",
                    "PATH=$GUEST_PATH",
                    "/bin/bash",
                ),
            )
        return mapOf(
            ENV_SHELL to prootPath,
            ENV_DIALECT to "posix",
            ENV_LOGIN to "1",
            ENV_PATH to GUEST_PATH,
            ENV_LAUNCH_EXEC to prootPath,
            ENV_LAUNCH_PREFIX to prefix.toString(),
            ENV_LAUNCH_ENTRY to entry.toString(),
            "PROOT_LOADER" to loaderPath,
            "PROOT_TMP_DIR" to tmpDir.absolutePath,
            // 与 builder()/probe() 一致：显式置空继承的 LD_LIBRARY_PATH，
            // 否则动态加载器优先搜 Node 运行时的库目录，proot 可能加载错库。
            // env -i 已清环境，但内核若把这份 Map 合并进继承环境，空值覆盖仍必要。
            "LD_LIBRARY_PATH" to "",
        )
    }

    /** 宿主路径换算成容器内路径：按当前绑定表取最长前缀匹配，未绑定的路径原样返回。 */
    fun guestPath(hostPath: String): String {
        val absolute = File(hostPath).absolutePath
        var bestLength = -1
        var best = absolute
        for ((source, target) in activeBinds()) {
            val prefix = source.trimEnd('/')
            // 只用"目录前缀"判定：相等的整串匹配留给文件本身不成立的场景，这里按子树处理。
            if (!absolute.startsWith("$prefix/")) continue
            if (prefix.length <= bestLength) continue
            bestLength = prefix.length
            best = if (target == null) absolute else target.trimEnd('/') + absolute.removePrefix(prefix)
        }
        if (bestLength >= 0) return best

        // 应用沙箱的绑定是“宿主路径 → 同名路径”，但 Android 上同一个目录有两个等价前缀：
        // `/data/user/0/<pkg>/...` 与 `/data/data/<pkg>/...`。ctx.filesDir 给出其中一个，
        // 而插件或系统给的路径可能是另一个，字面前缀匹配会失败，函数就会把 Android 绝对路径
        // 原样交给容器，于是报 `env: can't execute '/data/user/0/...': No such file or directory`
        // ——因为那个路径在容器 rootfs 里根本不存在。这里按 filesDir 的两个前缀做兜底换算。
        val filesDirPath = ctx.filesDir.absolutePath
        val altFilesDir =
            filesDirPath
                .replace("/data/user/0/", "/data/data/")
                .let { if (it == filesDirPath) filesDirPath.replace("/data/data/", "/data/user/0/") else it }
        for (prefix in listOf(filesDirPath, altFilesDir)) {
            val trimmed = prefix.trimEnd('/')
            if (!absolute.startsWith("$trimmed/")) continue
            // 沙箱在容器内是原位绑定的，所以 guest 路径就是 file path 的规范形式。
            return filesDirPath.trimEnd('/') + absolute.removePrefix(trimmed)
        }
        return absolute
    }

    /**
     * 容器内执行一条命令的进程构造器。
     *
     * 进容器的开关统一走进程环境，命令行走 proot 参数加一个 env -i 的干净入口；宿主继承来的
     * LD_LIBRARY_PATH 必须清掉，否则动态加载器会先去那里找库。
     */
    fun builder(
        guestArgv: List<String>,
        extraEnv: Map<String, String> = emptyMap(),
    ): ProcessBuilder {
        // 每次起进程前确保容器内 DNS 可用。这一步是必要的，不是保险：
        // `env -i` 会清空宿主环境，Go 静态二进制默认用纯 Go 解析器读
        // /etc/resolv.conf，而 rootfs 里那份通常断链或为空。后果是
        // 监听回环正常（不查 DNS），但任何要解析域名的请求立刻失败——
        // 表现为「网关已就绪」紧接着「面板无响应」，两边都说不清原因。
        ensureResolvConf()
        val command = mutableListOf(prootPath)
        command += launchPrefix()
        command += "/usr/bin/env"
        command += "-i"
        command += "HOME=/root"
        command += "SHELL=/bin/bash"
        command += "TERM=xterm-256color"
        command += "LANG=C.UTF-8"
        command += "PATH=$GUEST_PATH"
        for ((key, value) in extraEnv) command += "$key=$value"
        command += guestArgv

        val builder = ProcessBuilder(command)
        builder.directory(home)
        val environment = builder.environment()
        environment.remove("LD_LIBRARY_PATH")
        environment["PROOT_LOADER"] = loaderPath
        environment["PROOT_TMP_DIR"] = tmpDir.absolutePath
        return builder
    }

    /**
     * 保证容器内 /etc/resolv.conf 指向可用的 DNS。
     *
     * 只在该文件缺失、为空、或内容不含任何 nameserver 时重写，已有可用配置
     * 一律不动——用户可能自己配过。
     *
     * DNS 来源按优先级：当前网络的 LinkProperties（最准，能拿到私有 DNS 与
     * VPN 的服务器），取不到则用公共 DNS 兜底。写入后 Go 的纯解析器就能
     * 正常解析域名，`login/start` 这类需要访问上游的请求才不会立刻失败。
     */
    private fun ensureResolvConf() {
        val target = File(rootfs, "etc/resolv.conf")
        // 这个路径在 rootfs 里常常是指向宿主 /etc/resolv.conf 的链接。isFile 会跟随链接，
        // 直接 writeText 就写穿到宿主机上了；链接一律先删掉，再落成普通文件。
        // OCR #819：删除结果必须核实——delete 失败（或 lstat 出错漏判）后继续写
        // 就是顺着链接写穿宿主。删不掉就放弃本次写入并留痕。
        if (isSymlink(target) || (target.exists() && !target.isFile)) {
            if (!target.delete()) {
                AppLog.w("LinuxEnv", "resolv.conf 是链接且删除失败，跳过写入以免写穿宿主")
                return
            }
        }
        val existing =
            runCatching {
                if (target.isFile) target.readText() else ""
            }.getOrDefault("")
        if (existing.lineSequence().any { it.trim().startsWith("nameserver ") }) return
        val servers = currentDnsServers()
        if (servers.isEmpty()) {
            AppLog.w("LinuxEnv", "拿不到任何 DNS 服务器地址，容器内域名解析可能失败")
            return
        }
        val text = servers.joinToString("\n") { "nameserver $it" } + "\n"
        runCatching {
            target.parentFile?.mkdirs()
            // rootfs 里这份可能是指向宿主路径的符号链接，先删再写，避免写到别处。
            // 同样核实删除结果（OCR #819）：mkdirs 之后可能又被换成链接。
            if (isSymlink(target) || (target.exists() && !target.isFile)) {
                if (!target.delete()) {
                    AppLog.w("LinuxEnv", "resolv.conf 链接删除失败，放弃写入")
                    return@runCatching
                }
            }
            target.writeText(text)
            AppLog.i("LinuxEnv", "写入容器 DNS：${servers.joinToString(", ")}")
        }.onFailure {
            AppLog.w("LinuxEnv", "写 resolv.conf 失败：${it.message ?: it.javaClass.simpleName}")
        }
    }

    /** 当前生效网络的 DNS 地址；取不到时回落到公共 DNS。 */
    private fun currentDnsServers(): List<String> {
        val now = System.currentTimeMillis()
        dnsCache?.let { (at, servers) ->
            if (now - at < DNS_CACHE_MS) return servers
        }
        val fromSystem: List<String> =
            runCatching {
                val cm =
                    ctx.getSystemService(android.content.Context.CONNECTIVITY_SERVICE)
                        as android.net.ConnectivityManager
                cm.allNetworks.flatMap { net ->
                    cm.getLinkProperties(net)?.dnsServers?.mapNotNull { it.hostAddress } ?: listOf()
                }
            }.getOrDefault(listOf())
        val usable = fromSystem.filter { it.isNotBlank() }.distinct()
        // IPv6 链路本地地址在 proot 内不一定可达，优先用 IPv4。
        val ipv4 = usable.filter { !it.contains(':') }
        val resolved =
            if (ipv4.isNotEmpty()) {
                ipv4
            } else if (usable.isNotEmpty()) {
                usable
            } else {
                listOf("223.5.5.5", "119.29.29.29")
            }
        dnsCache = now to resolved
        return resolved
    }

    /** 一次容器内命令的执行结果。 */
    data class ShellResult(
        val ok: Boolean,
        val code: Int,
        val output: String,
    )

    /** 容器内跑一条命令并读回合并后的输出；调用方负责放到后台线程。 */
    fun exec(
        guestArgv: List<String>,
        timeoutMs: Long = 60_000L,
        // 最多读回多少字节；超出部分被丢弃，命令本身继续跑完。
        maxOutputBytes: Int = Int.MAX_VALUE,
    ): ShellResult =
        try {
            val process = builder(guestArgv).redirectErrorStream(true).start()
            // 读流必须放后台：readBytes 会阻塞到进程退出才返回，若在主流程先读，
            // waitFor(timeout) 永远轮不到执行，超时判断形同虚设——命令一旦挂起
            // （网络黑洞、等待认证输入），调用线程就永久卡死。与 probe() 同一套模式。
            val outHolder = arrayOf("")
            val reader =
                Thread {
                    outHolder[0] =
                        runCatching {
                            val buf = ByteArray(64 * 1024)
                            val out = java.io.ByteArrayOutputStream()
                            var dropped = false
                            // 超限后仍要把流读空：停在中间会让子进程因管道写满而阻塞，
                            // 调用方一直等到超时。
                            process.inputStream.use { input ->
                                while (true) {
                                    val n = input.read(buf)
                                    if (n <= 0) break
                                    val room = maxOutputBytes - out.size()
                                    if (room <= 0) {
                                        dropped = true
                                        continue
                                    }
                                    val take = minOf(n, room)
                                    out.write(buf, 0, take)
                                    if (take < n) dropped = true
                                }
                            }
                            if (dropped) out.write("\n[output truncated]".toByteArray())
                            out.toByteArray().toString(Charsets.UTF_8)
                        }.getOrDefault("")
                }.apply { isDaemon = true }
            reader.start()
            val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                // destroy 只给 proot 发 SIGTERM：容器内子进程收不到信号会成为孤儿。
                // destroyForcibly + 短暂 waitFor 确认退出；proot 卡死时 SIGTERM 可能无效。
                process.destroy()
                if (!process.waitFor(500, TimeUnit.MILLISECONDS)) {
                    process.destroyForcibly()
                    process.waitFor(500, TimeUnit.MILLISECONDS)
                }
                AppLog.w("LinuxEnv", "exec 超时（${timeoutMs}ms）：${guestArgv.firstOrNull()}")
            }
            runCatching { reader.join(500) }
            val code = if (finished) process.exitValue() else -1
            ShellResult(code == 0, code, outHolder[0])
        } catch (t: Throwable) {
            ShellResult(false, -1, t.message ?: "执行失败")
        }

    // ---------------------------------------------------------------- 装配

    internal fun assetVersion(): String? =
        try {
            ctx.assets.open(VERSION_ASSET).use { it.readBytes().decodeToString().trim() }
        } catch (_: Throwable) {
            null
        }

    // 引导集只有约 300 KB，核对资产内容，不能只凭 .installed 认为 loader 也可用。
    private fun bootstrapCurrent(): Boolean =
        runCatching {
            BOOTSTRAP.all { (asset, relative) ->
                val target = File(home, relative)
                val expected = ctx.assets.open(asset).use { it.readBytes() }
                target.length() == expected.size.toLong() && target.readBytes().contentEquals(expected)
            }
        }.getOrDefault(false)

    private fun releaseBootstrap() {
        for ((asset, relative) in BOOTSTRAP) {
            val target = File(home, relative)
            target.parentFile?.mkdirs()
            // 修复个别损坏的文件时，其他引导程序可能仍在执行，不能原地截断。
            val temp = File.createTempFile("bootstrap-", ".tmp", target.parentFile)
            try {
                ctx.assets.open(asset).use { input ->
                    FileOutputStream(temp).use { out -> input.copyTo(out, 256 * 1024) }
                }
                Os.chmod(temp.absolutePath, MODE_EXEC)
                check(temp.renameTo(target))
            } finally {
                temp.delete()
            }
        }
    }

    /**
     * 解归档到临时目录再整体就位。
     *
     * 旧环境先原子改名成 rootfs.bak，新目录 rename 成功后才删备份；rename 失败则把备份改名回来。
     * 之前的写法是"先 deleteRecursive(rootfs) 再 rename"，而 Android 上 File.renameTo 会因
     * 跨存储、目标被占用、SELinux 标签差异等原因静默失败，那一刻旧环境已经删掉了，容器永久损坏。
     */
    private fun extractRootfs() {
        val staging = File(home, "rootfs.staging")
        val backup = File(home, "rootfs.bak")
        deleteRecursive(staging)
        staging.mkdirs()
        openRootfsArchive().use { archive -> untar(archive, staging) }
        deleteRecursive(backup)
        if (rootfs.exists() && !rootfs.renameTo(backup)) {
            deleteRecursive(staging)
            throw IllegalStateException("无法备份旧根文件系统，已保留原环境")
        }
        if (!staging.renameTo(rootfs)) {
            // 回退结果必须核实：不检查 renameTo 返回值就宣称「已回退」，
            // 失败时唯一完好副本还在 rootfs.bak，用户却被告知环境已恢复。
            val restored = backup.exists() && backup.renameTo(rootfs)
            deleteRecursive(staging)
            if (restored) {
                throw IllegalStateException("根文件系统无法就位，已回退到上一版")
            }
            // 首次安装时根本没有上一版（backup 从未创建），此时再报「上一版保留在…」
            // 会让用户去找一个不存在的文件（OCR low #827）。
            if (!backup.exists()) {
                throw IllegalStateException("根文件系统无法就位（首次安装，没有可回退的上一版），请检查存储空间后重试")
            }
            throw IllegalStateException(
                "根文件系统无法就位且回退失败：上一版保留在 ${backup.absolutePath}，请检查存储空间后重试",
            )
        }
        deleteRecursive(backup)
    }

    /**
     * 打开根文件系统归档。
     *
     * 按内容判断要不要解压：前两个字节是 gzip 魔数就套一层 GZIPInputStream，否则当裸 tar 读。
     * 两个候选名都没命中时抛出带候选清单的异常，装配失败日志里直接能看到缺的是哪个资产。
     */
    private fun openRootfsArchive(): InputStream {
        for (asset in ROOTFS_ASSETS) {
            val raw =
                try {
                    ctx.assets.open(asset)
                } catch (_: Throwable) {
                    continue
                }
            val buffered = BufferedInputStream(raw, 1 shl 16)
            buffered.mark(2)
            val first = buffered.read()
            val second = buffered.read()
            buffered.reset()
            return if (first == 0x1f && second == 0x8b) {
                GZIPInputStream(buffered)
            } else {
                buffered
            }
        }
        throw java.io.FileNotFoundException("根文件系统归档缺失，候选：${ROOTFS_ASSETS.joinToString("、")}")
    }

    /**
     * 祖先路径不得经过已解出的符号链接（OCR r11 high）。
     *
     * 词法重定基假设父目录是真实目录：`a/b -> ..` 先解出后，`a/b/c` 的
     * 物理位置其实是 dest/c，按词法父目录算出的相对目标会指到宿主机。
     * 这里在写入任何成员前逐段核查祖先，命中链接即拒绝该成员（fail-closed）。
     * 只查已登记的链接表，不碰真实文件系统，可单测。
     */
    internal fun ancestorTraversalSafe(
        relative: String,
        links: Set<String>,
    ): Boolean {
        val segs = relative.split('/').filter { it.isNotEmpty() && it != "." }
        var prefix = ""
        for (s in segs.dropLast(1)) {
            prefix = if (prefix.isEmpty()) s else "$prefix/$s"
            if (prefix in links) return false
        }
        return true
    }

    /**
     * 链接目标路径不得穿过已解出的链接（OCR #819）。
     *
     * `sub/inner -> ..` 合法解出后，`x -> sub/inner/../../outside` 词法归一
     * 仍在 dest 内，但内核逐段解析时先跟随 inner（物理落在 dest），后面的
     * `..` 就从 dest 而不是词法位置往上走——目标逃出解包根。这里按物理
     * 解析顺序逐段核查目标路径（不做词法归一），命中已登记链接即拒绝。
     */
    internal fun linkTargetTraversalSafe(
        relative: String,
        linkName: String,
        links: Set<String>,
    ): Boolean {
        if (links.isEmpty()) return true
        val parentSegs =
            if (linkName.startsWith("/")) {
                emptyList()
            } else {
                relative.split('/').filter { it.isNotEmpty() && it != "." }.dropLast(1)
            }
        val targetSegs = linkName.trimStart('/').split('/').filter { it.isNotEmpty() && it != "." }
        var prefix = ""
        for (s in (parentSegs + targetSegs).dropLast(1)) {
            prefix = if (prefix.isEmpty()) s else "$prefix/$s"
            if (prefix in links) return false
        }
        return true
    }

    /** 精简 ustar 解包器：归档只含常规文件、目录与符号链接，不带 pax 扩展头。 */
    private fun untar(
        input: InputStream,
        dest: File,
    ) {
        val header = ByteArray(512)
        val buffer = ByteArray(1 shl 16)
        // 已解出的链接成员（组件规范化键）：后续成员的祖先核查与物理落点都靠它。
        val extractedLinks = HashSet<String>()
        while (true) {
            if (!readBlock(input, header)) return
            if (header[0] == 0.toByte()) return
            val name = readString(header, 0, 100)
            if (name.isEmpty()) return
            val mode = readOctal(header, 100, 8).toInt()
            val size = readOctal(header, 124, 12)
            val type = header[156].toInt().toChar()
            val linkName = readString(header, 157, 100)
            val prefix = readString(header, 345, 155)
            val full = if (prefix.isEmpty()) name else "$prefix/$name"
            val relative = full.removePrefix("./").trimStart('/')
            val isRegular = type == '0' || type == '\u0000' || type == '7'

            // 归档约定只含常规文件、目录与符号链接（见 untar 注释）。GNU 长名/长链接
            // ('L'/'K') 与 pax 扩展头 ('x'/'g') 都携带数据块，且会改写后续成员的名字与
            // 属性；本解析器不认它们，硬跳过去只会把数据块当成下一个头，整包解析错位。
            // 遇到就明确失败，让 extractRootfs 回滚，好过静默解出一份错位的 rootfs。
            if (type == 'L' || type == 'K' || type == 'x' || type == 'g') {
                throw IllegalStateException("不支持的归档成员类型：$type（$relative）")
            }

            val target =
                if (relative.isEmpty() || relative.split('/').contains("..")) {
                    null
                } else {
                    File(dest, relative)
                }

            var consumed = false
            // 祖先经过已解出的链接：物理落点与词法假设脱钩，一律拒绝（OCR r11 high）。
            val traversalOk = target != null && ancestorTraversalSafe(relative, extractedLinks)
            if (target != null && !traversalOk) {
                AppLog.w("LinuxEnv", "跳过祖先经过符号链接的成员：$relative")
            }
            if (target != null && traversalOk) {
                when {
                    type == '5' -> {
                        target.mkdirs()
                    }

                    type == '2' -> {
                        // 链接指向归档外就等于给容器留了一条写到宿主机的通道，
                        // 装上去之后 rm -rf / 之类的操作会穿透到真机目录。
                        // 绝对目标必须按重定位后的相对形式落盘（OCR r9 high）：
                        // 校验的是 guest 根下的落点，原样 symlink 在宿主侧却指向
                        // 真实 /data，后续成员经它写出会穿透宿主机。
                        val hostSafe = rebasedLinkTarget(dest, relative, linkName)
                        if (hostSafe != null && symlinkStaysInside(dest, relative, linkName) &&
                            linkTargetTraversalSafe(relative, linkName, extractedLinks)
                        ) {
                            target.parentFile?.mkdirs()
                            target.delete()
                            val linkFailure =
                                runCatching { Os.symlink(hostSafe, target.absolutePath) }.exceptionOrNull()
                            if (linkFailure == null) {
                                extractedLinks.add(
                                    relative.split('/').filter { it.isNotEmpty() && it != "." }.joinToString("/"),
                                )
                            } else {
                                // 没建成的链接不能登记：记成「已解出」后，后续祖先经过它的
                                // 成员会被 ancestorTraversalSafe 全部拒掉；失败本身又没日志，
                                // 最后就是探针能过、实际缺链接的残废环境。
                                AppLog.w(
                                    "LinuxEnv",
                                    "创建符号链接失败：$relative -> $hostSafe（${linkFailure.message ?: linkFailure.javaClass.simpleName}）",
                                )
                                if (relative in CRITICAL_LINKS) {
                                    throw IllegalStateException("关键符号链接创建失败：$relative -> $hostSafe")
                                }
                            }
                        } else {
                            AppLog.w("LinuxEnv", "跳过越界的符号链接：$relative -> $linkName")
                        }
                    }

                    isRegular -> {
                        target.parentFile?.mkdirs()
                        FileOutputStream(target).use { out ->
                            copyExactly(input, out, size, buffer)
                        }
                        consumed = true
                        runCatching { Os.chmod(target.absolutePath, mode) }
                    }

                    type == '1' -> {
                        // 硬链接成员：应用私有目录里不还原跨成员硬链接，但要留痕，
                        // 不能像以前那样静默丢弃。
                        AppLog.w("LinuxEnv", "跳过硬链接成员：$relative -> $linkName")
                    }

                    else -> {
                        // 其余类型（设备、管道等）同样不支持，留痕后按 size 跳过数据块。
                        AppLog.w("LinuxEnv", "跳过不支持的归档成员：$relative（type=$type）")
                    }
                }
            }

            // 数据块是否存在只看 size，与类型无关：常规文件已由 copyExactly 消费，
            // 其余成员（含被跳过/被拒绝的）都要按 size 跳过，padding 也按 size 计算。
            val payload = size
            if (!consumed && payload > 0) skipExactly(input, payload, buffer)
            val padding = (512L - (payload % 512L)) % 512L
            if (padding > 0) skipExactly(input, padding, buffer)
        }
    }

    private fun readBlock(
        input: InputStream,
        buffer: ByteArray,
    ): Boolean {
        var offset = 0
        while (offset < buffer.size) {
            val read = input.read(buffer, offset, buffer.size - offset)
            if (read < 0) {
                // 干净的归档末尾只会落在块边界上；读到半个头说明归档被截断，
                // 当成正常结束会把残缺的 rootfs 当完整环境装上去、还会写 marker。
                if (offset > 0) throw IllegalStateException("归档数据不完整")
                return false
            }
            offset += read
        }
        return true
    }

    private fun readString(
        header: ByteArray,
        offset: Int,
        length: Int,
    ): String {
        var end = offset
        val limit = offset + length
        while (end < limit && header[end] != 0.toByte()) end++
        return String(header, offset, end - offset, Charsets.UTF_8).trim()
    }

    private fun readOctal(
        header: ByteArray,
        offset: Int,
        length: Int,
    ): Long {
        var value = 0L
        var started = false
        var index = offset
        val limit = offset + length
        while (index < limit) {
            val c = header[index].toInt().toChar()
            if (!started && (c == ' ' || c == '\u0000')) {
                index++
                continue
            }
            if (c < '0' || c > '7') break
            started = true
            value = value * 8 + (c - '0')
            index++
        }
        return value
    }

    private fun copyExactly(
        input: InputStream,
        out: OutputStream,
        size: Long,
        buffer: ByteArray,
    ) {
        var remaining = size
        while (remaining > 0) {
            val chunk = minOf(remaining, buffer.size.toLong()).toInt()
            val read = input.read(buffer, 0, chunk)
            if (read < 0) throw IllegalStateException("归档数据不完整")
            out.write(buffer, 0, read)
            remaining -= read
        }
    }

    private fun skipExactly(
        input: InputStream,
        size: Long,
        buffer: ByteArray,
    ) {
        var remaining = size
        while (remaining > 0) {
            val chunk = minOf(remaining, buffer.size.toLong()).toInt()
            val read = input.read(buffer, 0, chunk)
            // 和 copyExactly 一致：跳过时撞上 EOF 同样是归档被截断，
            // 不能悄悄停下让调用方把残缺 rootfs 当成完整解包。
            if (read < 0) throw IllegalStateException("归档数据不完整")
            remaining -= read
        }
    }

    // ---------------------------------------------------------------- 探测

    /** 一类启动组合：是否带 --link2symlink、绑定集用完整还是最小。 */
    internal data class LaunchPlan(
        val link2symlink: Boolean,
        val minimalBinds: Boolean,
    )

    /**
     * 用真实 proot 启动一次容器做自检。
     *
     * 不用先拼参数试错：能起就采纳这套组合，起不来就换下一档。
     * 启动前必须清掉 LD_LIBRARY_PATH——内核给终端进程带的那个指向 Node 运行时自己的库目录，
     * 继承下去会让动态加载器先去那里找，可能撞库。引导集的 RUNPATH 已是 $ORIGIN 相对形式，
     * 清空后照样能定位到 libtalloc 与 libandroid-shmem。
     */
    private fun probe(plan: LaunchPlan): Boolean {
        val binds = if (plan.minimalBinds) minimalBinds() else bindPairs()
        val command = mutableListOf<String>()
        command += prootPath
        command += "-0"
        command += "-r"
        command += rootfs.absolutePath
        if (plan.link2symlink) command += "--link2symlink"
        command += "-w"
        command += "/root"
        for ((source, guest) in binds) {
            command += "-b"
            command += if (guest == null || guest == source) source else "$source:$guest"
        }
        command += "/usr/bin/env"
        command += "-i"
        command += "HOME=/root"
        command += "/bin/true"

        return try {
            val builder = ProcessBuilder(command)
            builder.directory(home)
            builder.redirectErrorStream(true)
            val environment = builder.environment()
            environment.remove("LD_LIBRARY_PATH")
            environment["PROOT_LOADER"] = loaderPath
            environment["PROOT_TMP_DIR"] = tmpDir.absolutePath
            val process = builder.start()
            // 读流必须在 waitFor 之前：如果先 waitFor，进程写满管道缓冲就会互相等死。
            // 但读流本身会阻塞到进程关闭输出，所以这里用后台线程读，主线程负责超时判定。
            val outHolder = arrayOf("")
            val reader =
                Thread {
                    outHolder[0] =
                        runCatching {
                            process.inputStream.readBytes().decodeToString()
                        }.getOrDefault("")
                }.apply { isDaemon = true }
            reader.start()
            if (!process.waitFor(PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                process.destroy()
                AppLog.w(
                    "LinuxEnv",
                    "探测超时：link2symlink=${plan.link2symlink} minimalBinds=${plan.minimalBinds}",
                )
                false
            } else {
                // 给读线程一点时间收尾，拿不到也不要紧，输出只是诊断辅助。
                runCatching { reader.join(500) }
                val out = outHolder[0]
                val code = process.exitValue()
                if (code != 0) {
                    AppLog.w(
                        "LinuxEnv",
                        "探测失败($code)：link2symlink=${plan.link2symlink} minimalBinds=${plan.minimalBinds}" +
                            if (out.isBlank()) "" else "，输出：${out.take(300)}",
                    )
                }
                code == 0
            }
        } catch (t: Throwable) {
            AppLog.w("LinuxEnv", "探测异常：${t.message}")
            false
        }
    }

    /** 探测通过后固定下来的绑定集：上次装配时哪一档通过，运行期就用哪一档。 */
    private fun activeBinds(): List<Pair<String, String?>> {
        val minimal = runCatching { minimalBindsMark.readText().trim() }.getOrNull() == "1"
        return if (minimal) minimalBinds() else bindPairs()
    }

    /** 完整绑定集：候选路径挑存在的，再补上应用沙箱自身。 */
    private fun bindPairs(): List<Pair<String, String?>> = collectBinds(BIND_CANDIDATES)

    private fun minimalBinds(): List<Pair<String, String?>> = collectBinds(MINIMAL_BIND_CANDIDATES)

    private fun collectBinds(candidates: List<Pair<String, String?>>): List<Pair<String, String?>> {
        val pairs = mutableListOf<Pair<String, String?>>()
        for ((source, guest) in candidates) {
            if (runCatching { File(source).exists() }.getOrDefault(false)) pairs += source to guest
        }
        // 宿主应用沙箱自身：让内核传下来的工作目录在容器内同样存在，落点才一致。
        val files = ctx.filesDir.absolutePath
        pairs += files to files
        if (tmpDir.isDirectory) pairs += tmpDir.absolutePath to "/dev/shm"
        return pairs
    }

    // ---------------------------------------------------------------- 工具

    /** GitHub 登录名只允许字母、数字与连字符；其余字符一律剔除，避免写进 YAML/gitconfig 时注入。 */
    private fun sanitizeLogin(login: String): String = login.filter { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '-' }

    private fun writeFile(
        file: File,
        text: String,
        mode: Int,
    ) {
        file.parentFile?.mkdirs()
        // 凭据与配置都是整份重写：直接 writeText 中途被杀会留下截断的 hosts.yml，
        // gh 会一直坏到下次同步。先写同目录的临时文件再 rename，替换才是原子的。
        val tmp = File(file.parentFile, "${file.name}.tmp")
        try {
            // #10：凭据类文件（0600）不能先 writeText 再 chmod——默认 umask 下
            // 有一个短暂的 0644 窗口，容器内其它进程/adb 能抢到明文 token。
            // 临时文件同样先以 0600 创建（已存在也先收紧）再写内容。
            if (mode == MODE_PRIVATE) {
                runCatching {
                    if (!tmp.exists()) tmp.createNewFile()
                    Os.chmod(tmp.absolutePath, MODE_PRIVATE)
                }
            }
            tmp.writeText(text)
            if (!tmp.renameTo(file)) {
                // rename 失败（目标被占用等）时退回原地写，至少保证内容落盘。
                file.writeText(text)
            }
        } finally {
            tmp.delete()
        }
        runCatching { Os.chmod(file.absolutePath, mode) }
    }

    private fun deleteRecursive(file: File) {
        // 符号链接本身不展开：链接到目录时 isDirectory 为真，跟进去就会删到链接目标
        // （rootfs 里存在指向宿主 /etc 之类的链接），删的已经不是本应用的文件了。
        if (!isSymlink(file) && file.isDirectory) file.listFiles()?.forEach { deleteRecursive(it) }
        file.delete()
    }

    /** 判断是否是符号链接（不跟随）。 */
    private fun isSymlink(file: File): Boolean =
        try {
            android.system.OsConstants.S_ISLNK(Os.lstat(file.absolutePath).st_mode)
        } catch (_: Throwable) {
            // 判断不出来时要往「是链接」fail-closed（OCR low #827）：deleteRecursive 用它
            // 决定能不能继续往下递归，判成 false 会顺着 file.isDirectory 跟进链接目标，
            // 把宿主上的真实文件删掉——正是这层防护要挡的事。
            true
        }
}
