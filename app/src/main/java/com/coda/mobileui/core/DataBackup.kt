package com.coda.mobileui.core

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * 设置与本地数据的整体备份。
 *
 * 导出为一个 zip：两份 SharedPreferences（界面设置、核心桥设置）、模型供应商配置、
 * 用户级与工作区级两份提示词文件。会话记录、日志与应用本身不在备份范围内。
 */
object DataBackup {
    /** 备份格式版本。3 起支持选择性导出（categories + partial）。 */
    private const val SCHEMA = 3

    /**
     * files 目录下不备份的顶层项。
     *
     * core 是内核载荷，装包或首次启动会按清单重新释放；tmp 是临时目录。
     * 其余目录全部带走，包括 linux 根文件系统——终端里装过的包、网关凭据与
     * 代理配置都在里面，不带就无法恢复到原状。
     */
    private val SKIP_FILES_TOP = setOf("core", "tmp", "cache")
    private val TREE_CATEGORIES =
        setOf(BackupCategory.USER_FILES, BackupCategory.ROOTFS, BackupCategory.DATABASES, BackupCategory.NO_BACKUP)

    // 条目名统一由 BackupCategory 提供（OCR #918）：导出侧重抄一份字面量时，
    // 任何一次改名都会让分类判定与打包静默错位，包里的条目不再属于任何分类。
    private const val ENTRY_MANIFEST = BackupCategory.ENTRY_MANIFEST
    private const val ENTRY_PROVIDERS = BackupCategory.ENTRY_PROVIDER_CONFIG
    private const val ENTRY_PROVIDER_META = BackupCategory.ENTRY_PROVIDER_META
    private const val ENTRY_ASR_PROVIDERS = BackupCategory.ENTRY_ASR_PROVIDERS
    private const val ENTRY_GLOBAL_PROMPT = BackupCategory.ENTRY_GLOBAL_PROMPT
    private const val ENTRY_WORKSPACE_PROMPT = BackupCategory.ENTRY_WORKSPACE_PROMPT
    private const val ENTRY_SYMLINKS = BackupCategory.ENTRY_SYMLINKS
    private const val ENTRY_FILE_MODES = BackupCategory.ENTRY_FILE_MODES
    private const val ENTRY_CLI_CONFIG = BackupCategory.ENTRY_CLI_CONFIG
    private const val ENTRY_PHONE_PREFS = "${BackupCategory.PREFS_PREFIX}${PhoneControl.PREFS}.json"

    private const val ROLLBACK_PATH = "${BackupCategory.NO_BACKUP_PREFIX}${BackupRollback.DIR_NAME}"

    private const val ENTRY_LINUX_MARKER = "${BackupCategory.ROOTFS_PREFIX}${LinuxEnv.MARKER}"
    private const val MAX_LINUX_MARKER_BYTES = 4096

    // 分类前缀 files/linux/ 下还包括宿主侧的 proot；guest 链接不得退到这一层。
    private const val GUEST_ROOT = "${BackupCategory.ROOTFS_PREFIX}rootfs/"

    // 不能把整份 8 MiB 清单当成单个路径逐段折叠。Linux 路径本身最多 4096 字节。
    private const val MAX_LINK_CHARS = 4096

    /** 文本条目上限；导入时用流式限长读取，不信任 ZipEntry 自报的大小。 */
    private const val MAX_TEXT_BYTES = 8 * 1024 * 1024

    /** 单文件与整包解压上限，阻止高压缩比备份耗尽存储。 */
    private const val MAX_FILE_BYTES = 4L * 1024 * 1024 * 1024
    private const val MAX_TOTAL_BYTES = 8L * 1024 * 1024 * 1024
    private const val MAX_ENTRIES = 200_000

    /**
     * 两次进度回调的最小间隔。
     *
     * rootfs 里小文件动辄十几万个，逐条回调会让界面一秒刷新几百次，
     * 反而卡住滚动。跨整百分点时不受这个间隔限制，保证 0→100 都有可见变化。
     */
    private const val PROGRESS_INTERVAL_MS = 120L
    private val PREFS_NAME = Regex("[A-Za-z0-9_-]+(\\.[A-Za-z0-9_-]+)*")

    /** 需要备份的 SharedPreferences。 */
    private val PREFS = listOf("zcode_ui_settings", "zcode_bridge")

    /**
     * 一次进度快照（#1107）。
     *
     * 全量备份含 Linux rootfs，可达数百 MB、几十万个条目，耗时以分钟计。
     * 没有这条通道时界面只能显示一句「导出」，用户看到的是「界面卡死」。
     *
     * [bytesTotal] / [entriesTotal] 是**估算**值：条目要等真正写进包才知道
     * 压缩后大小，而解压端只有包内声明的未压缩大小。所以它们只用于进度条
     * 的分母，不参与任何上限判定（上限一律按实际读到的字节数算）。
     */
    data class Progress(
        /** 当前正在处理的条目名（包内路径）。 */
        val entry: String,
        val entriesDone: Int,
        val entriesTotal: Int,
        val bytesDone: Long,
        val bytesTotal: Long,
    ) {
        /** 0f..1f；总数未知时返回 0f，调用方据此退回不确定态进度条。 */
        val fraction: Float
            get() =
                // 用 Double 算比例：Float 在 2^24（约 16MB）以上就没有 1 字节的
                // 分辨率了，多 GB 备份上比例会长时间不动再突然跳一格。
                when {
                    entriesTotal > 0 -> (entriesDone.toDouble() / entriesTotal).coerceIn(0.0, 1.0).toFloat()
                    bytesTotal > 0 -> (bytesDone.toDouble() / bytesTotal).coerceIn(0.0, 1.0).toFloat()
                    else -> 0f
                }

        /** 总量是否已知：未知时界面应显示不确定态，而不是一个永远不动的 0%。 */
        val hasTotal: Boolean get() = entriesTotal > 0 || bytesTotal > 0
    }

    /**
     * 进度回调；默认 [NO_PROGRESS]，旧调用点不必改签名。
     *
     * 默认值是一个具名单例而不是现造的 lambda，这样写路径可以靠引用相等
     * （`onProgress === NO_PROGRESS`）判断「没人看进度」，跳过不必要的预估遍历。
     */
    fun interface ProgressListener {
        fun onProgress(progress: Progress)
    }

    /** 默认的无操作监听器；见 [ProgressListener] 的说明。 */
    internal val NO_PROGRESS = ProgressListener { }

    /**
     * 导出到给定 Uri，返回写入的条目数；失败抛出异常。
     *
     * [selected] 决定打包哪些分类，默认全选（与旧版全量行为一致）。
     * 只勾选设置或提示词时不会碰 rootfs 与凭据文件，包体积显著小于全量。
     */
    fun export(
        ctx: Context,
        uri: Uri,
        selected: Set<BackupCategory> = BackupCategory.DEFAULT,
        onProgress: ProgressListener = NO_PROGRESS,
    ): Int =
        BackupTransaction.withActiveProcess {
            // 先数一遍再打包：进度条需要分母，而 zip 条目数/字节数只有走完才知道。
            // 这一遍只做 stat，不读内容，代价远小于随后的压缩写入。
            //
            // 顺序不能反：统计要遍历整棵树，可能因权限或 IO 抛错。先开输出流再统计的话，
            // 统计一抛错就再没有代码去关那个流，目标文件会留着一个没写完的句柄。
            // 有任意文件树时即使没有进度监听也要先检查路径，不能先截断 SAF 目标。
            val totals = lazy(LazyThreadSafetyMode.NONE) { estimateTotals(ctx, selected) }
            if (onProgress !== NO_PROGRESS || selected.any { it in TREE_CATEGORIES }) {
                totals.value
            }
            writePackage(ctx, selected, totals, onProgress) {
                ctx.contentResolver.openOutputStream(uri, "wt") ?: throw IllegalStateException("无法写入目标文件")
            }
        }

    /** 用户可以选 filesDir 内的任意工作区。不能把它的提示词当普通文件再写一次。 */
    private fun workspaceAlias(ctx: Context, prompt: File = AgentPrompt.workspaceFile(ctx)): String? {
        val base = ctx.filesDir.canonicalFile
        val file = File(prompt.parentFile!!.canonicalFile, prompt.name)
        return if (inside(file, base)) BackupCategory.FILES_PREFIX + file.relativeTo(base).path else null
    }

    /**
     * 打包到给定输出流，返回写入的条目数。
     *
     * 导出与回滚点共用这一份写入逻辑（#1107）：回滚点就是把「导入将要覆盖的
     * 分类」按同一格式写成一个普通备份包，恢复时直接走 [importLocal]（**不是**
     * [importStaged]：后者拿着会在 close() 时删文件的 StagedPackage，回滚点
     * 绝不能被那样删掉）。不存在第二套包格式。
     */
    private fun writePackage(
        ctx: Context,
        selected: Set<BackupCategory>,
        totals: Lazy<Totals>,
        onProgress: ProgressListener,
        workspacePrompt: File? = null,
        rollback: Boolean = false,
        openOutput: () -> java.io.OutputStream,
    ): Int {
        var count = 0
        // 导出端也累计未压缩字节数：导入端按解压后大小判上限，不在这里拦就会
        // 写出一个能被创建、却永远导入失败的包。
        var totalBytes = 0L
        // 实际写进包的路径集合：清单只能引用这里面的条目，否则部分包恢复时
        // 会出现悬空链接或对不存在的文件 chmod。
        val exportedPaths = mutableSetOf<String>()

        // 进度节流：rootfs 里小文件极多，每个条目都回调会让界面一秒刷新几百次。
        // 只在跨过整百分点、或距离上次回调超过 [PROGRESS_INTERVAL_MS] 时上报。
        var lastReportAt = 0L
        var lastPercent = -1

        fun report(name: String) {
            if (onProgress === NO_PROGRESS) return
            val pct =
                when {
                    totals.value.entries > 0 -> (count * 100 / totals.value.entries).coerceIn(0, 100)
                    else -> -1
                }
            // 单调钟（与 BackupProgressSheet 同款）：System.currentTimeMillis 会被
            // NTP/手动改时间往回拨，now - lastReportAt 变负，时间窗口内的回调全被
            // 判成「没到时间」丢掉，条目行冻结到墙钟追上来为止。
            val now = SystemClock.uptimeMillis()
            val crossed = pct >= 0 && pct != lastPercent
            if (!crossed && now - lastReportAt < PROGRESS_INTERVAL_MS) return
            lastReportAt = now
            lastPercent = pct
            // 回调异常只丢一次进度刷新，不能让已经写了半天的包因为界面崩掉而失败。
            runCatching {
                onProgress.onProgress(
                    Progress(
                        entry = name,
                        entriesDone = count,
                        entriesTotal = totals.value.entries,
                        bytesDone = totalBytes,
                        bytesTotal = totals.value.bytes,
                    ),
                )
            }
        }

        // 在打开（截断）导出目标前校验；必须写入同一次读取的两份数据，不能在进度回调或
        // 遍历文件树后再读一次。未选设置时不读取 CLI 凭据，也不因本机未配对阻止其它分类。
        fun encodedPrefs(name: String): JSONObject {
            val obj = JSONObject()
            ctx.getSharedPreferences(name, Context.MODE_PRIVATE).all.forEach { (k, v) -> obj.put(k, encode(v)) }
            return obj
        }
        val phonePrefs = if (BackupCategory.PREFS in selected) encodedPrefs(PhoneControl.PREFS) else null
        val cliBytes =
            phonePrefs?.let {
                val path = restoreTarget(ctx, BackupCategory.CLI_CONFIG_ALIAS).path
                if (Files.isRegularFile(path, NOFOLLOW_LINKS)) {
                    Files.newInputStream(path, NOFOLLOW_LINKS).use { it.readLimited(MAX_TEXT_BYTES) }
                } else {
                    null
                }
            }
        validatePhoneBackupPairing(phonePrefs, cliBytes?.let { parseObject(ENTRY_CLI_CONFIG, it) }, allowMissingCli = false)

        // 只要会带出 Linux 文件或链接，就必须在截断 URI 前通过正向导入的同一检查。
        // 本机回滚点不是可移植备份，必须能原样记录未装配完或探测失败的现场。
        val linuxMarker =
            if (!rollback && BackupCategory.ROOTFS in selected && totals.value.hasLinux) exportLinuxMarker(ctx) else null

        ZipOutputStream(openOutput()).use { zip ->
            fun putText(
                name: String,
                text: String,
            ) {
                if (!BackupCategory.shouldExport(name, selected)) return
                val bytes = text.toByteArray(Charsets.UTF_8)
                check(bytes.size <= MAX_TEXT_BYTES) { "备份文本条目过大：$name" }
                checkExportLimit(name, bytes.size.toLong(), count, totalBytes)
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
                exportedPaths += name
                totalBytes += bytes.size
                count++
                report(name)
            }

            fun putTextFile(
                name: String,
                file: File,
            ) {
                if (!BackupCategory.shouldExport(name, selected) || !file.isFile) return
                // 输入也按实际字节限长，不能为拒绝一个超大提示词先把它整个读进内存。
                val bytes = file.inputStream().use { it.readLimited(MAX_TEXT_BYTES) }
                // 回滚点和导出包都不能写出一份恢复预检永远无法接受的供应商配置。
                if (name in BackupCategory.PROVIDER_ENTRIES) ProviderStore.validateRestore(name, parseObject(name, bytes))
                putText(name, String(bytes, Charsets.UTF_8))
            }

            val execEntries = mutableListOf<String>()

            fun putFile(
                name: String,
                file: File,
            ) {
                if (!BackupCategory.shouldExport(name, selected)) return
                val size = file.length()
                // 导出端与导入端同口径：超过单文件上限的条目写进包里也会在导入时被拒。
                if (size > MAX_FILE_BYTES) throw IllegalStateException("文件过大，无法备份：$name")
                checkExportLimit(name, size, count, totalBytes)
                zip.putNextEntry(ZipEntry(name))
                file.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
                exportedPaths += name
                totalBytes += size
                if (file.canExecute()) execEntries += name
                count++
                report(name)
            }

            val symlinks = linkedMapOf<String, String>()
            val prompt = workspacePrompt ?: AgentPrompt.workspaceFile(ctx)
            val privatePrompt = workspaceAlias(ctx, prompt)

            fun addTree(
                entry: String,
                file: File,
            ) {
                if (entry == privatePrompt || entry == BackupCategory.CLI_CONFIG_ALIAS) return
                if (!rollback && entry.startsWith(BackupCategory.ROOTFS_PREFIX)) {
                    // 只用打开输出前校验过的标记；预扫时没有 Linux 数据也不能中途夹带。
                    if (linuxMarker == null || entry == ENTRY_LINUX_MARKER) return
                }
                checkExportPath(entry, selected)
                // zip 不保留符号链接：把链接当普通文件读会把目标内容复制一份。
                // Linux 根文件系统里大量工具是链接，复制会让备份膨胀且丢语义，
                // 所以单独记下链接目标，恢复时重建。
                if (isSymlink(file)) {
                    if (BackupCategory.shouldExport(entry, selected)) symlinks[entry] = readLink(file)
                    return
                }
                if (file.isFile) {
                    putFile(entry, file)
                    return
                }
                file.listFiles()?.forEach { child -> addTree("$entry/${child.name}", child) }
            }

            // 设置：收集全部 SharedPreferences，而不只是内置的两份。
            val prefNames = LinkedHashSet(PREFS)
            // 与 validatePackage 同一正则：第三方 prefs 文件名可能含空格、冒号、
            // 非 ASCII 等字符，导出后必被导入端拒绝，等于产出无法恢复的备份。
            File(ctx.filesDir.parentFile, "shared_prefs")
                .listFiles { f -> f.isFile && f.name.endsWith(".xml") }
                ?.map { it.name.removeSuffix(".xml") }
                ?.filter { PREFS_NAME.matches(it) }
                ?.forEach { prefNames += it }
            if (phonePrefs != null) {
                if (phonePrefs.length() > 0) prefNames += PhoneControl.PREFS
                prefNames.forEach { name ->
                    val obj = if (name == PhoneControl.PREFS) phonePrefs else encodedPrefs(name)
                    putText("${BackupCategory.PREFS_PREFIX}$name.json", obj.toString(2))
                }
                cliBytes?.let { putText(ENTRY_CLI_CONFIG, String(it, Charsets.UTF_8)) }
            }

            putTextFile(ENTRY_PROVIDERS, ProviderStore.fileFor(ctx))
            // 旁路文件必须一起备份：少了 meta，OAuth 供应商会被当成手填条目；
            // 少了 ASR 文件，换设备后所有转写供应商直接消失。
            putTextFile(ENTRY_PROVIDER_META, ProviderStore.metaFileFor(ctx))
            putTextFile(ENTRY_ASR_PROVIDERS, ProviderStore.asrFileFor(ctx))

            linuxMarker?.let { putText(ENTRY_LINUX_MARKER, it) }
            // 用户状态目录：除可重新释放的内核载荷外全带走，linux 根文件系统也在内。
            ctx.filesDir.listFiles()?.forEach { top ->
                if (top.name !in SKIP_FILES_TOP) addTree("${BackupCategory.FILES_PREFIX}${top.name}", top)
            }
            // 应用数据库（若存在）不属于 filesDir，需要单独收。
            File(ctx.filesDir.parentFile, BackupCategory.DATABASES_DIR).takeIf { it.exists() }?.let {
                addTree(BackupCategory.DATABASES_DIR, it)
            }
            // no_backup 也是应用私有持久区，部分凭据与缓存放在这里。
            // 回滚点目录必须跳过：它本身是一份备份包，打进去会让备份里再套一份
            // 自己，体积翻倍且每导出一次就套一层。
            noBackupChildren(ctx).forEach { child ->
                addTree("${BackupCategory.NO_BACKUP_DIR}/${child.name}", child)
            }

            // 遍历完文件再写两份清单：恢复时预读执行位，最后重建链接。
            // 只收录已导出路径：部分包里留下未导出路径会造成悬空链接与 chmod 失败。
            val keptExec = BackupCategory.filterManifest(execEntries, exportedPaths)
            if (keptExec.isNotEmpty()) putText(ENTRY_FILE_MODES, keptExec.joinToString("\n"))
            val keptLinks = restorableLinks(ctx, symlinks, exportedPaths.asSequence())
            if (keptLinks.isNotEmpty()) {
                putText(ENTRY_SYMLINKS, keptLinks.entries.joinToString("\n") { "${it.key}\t${it.value}" })
            }

            putTextFile(ENTRY_GLOBAL_PROMPT, AgentPrompt.globalFile(ctx))
            putTextFile(ENTRY_WORKSPACE_PROMPT, prompt)

            val manifest =
                JSONObject()
                    .put("schema", SCHEMA)
                    .put("app", "coda")
                    .put("exportedAt", System.currentTimeMillis())
                    .put("entries", count)
                    // 分类清单与 partial 标记：**仅供参考**（#867）。导入端不读这两个
                    // 字段，覆盖范围由包内实际条目决定；留着它们只是让人能看出这个包
                    // 当初勾了什么，别在这里写成「导入端据此恢复」。
                    .put("categories", BackupCategory.toJson(selected))
                    .put("partial", BackupCategory.isPartial(selected))
            putText(ENTRY_MANIFEST, manifest.toString(2))
        }
        // 收尾一次 100%：估算总量与实际写入量总有细微差（内置 prefs 可能还没落成
        // xml、清单条目按 3 条估算），不补这一下进度条会停在 98% 上，
        // 用户看到的仍是「没做完」。
        runCatching {
            onProgress.onProgress(
                Progress(
                    entry = ENTRY_MANIFEST,
                    entriesDone = count,
                    entriesTotal = count,
                    bytesDone = totalBytes,
                    bytesTotal = totalBytes,
                ),
            )
        }
        return count
    }

    /** 执行位和链接清单都按行解析。预扫和实际打包时各检查一次，防止期间新增文件。 */
    private fun checkExportPath(
        entry: String,
        selected: Set<BackupCategory>,
    ) {
        if ('\n' in entry || '\r' in entry) {
            check(!BackupCategory.shouldExport(entry, selected)) { "备份路径不能包含换行符" }
        }
    }

    /** 导出端上限校验：与导入端同一组上限，避免写出「能导出、不能导入」的包。 */
    private fun checkExportLimit(
        name: String,
        size: Long,
        count: Int,
        totalBytes: Long,
    ) {
        if (count + 1 > MAX_ENTRIES) throw IllegalStateException("备份条目过多")
        if (totalBytes + size > MAX_TOTAL_BYTES) throw IllegalStateException("备份内容超过上限：$name")
    }

    /**
     * 只做预检：把外部文件落到私有临时文件并跑完所有校验，不写任何正式数据。
     *
     * 调用方据此决定要不要先停运行环境：一个损坏或不受支持的包，根本不该让核心停下来。
     *
     * @return 预检通过返回 null，否则返回可直接展示的原因。
     */
    fun validate(
        ctx: Context,
        uri: Uri,
    ): String? =
        try {
            withPackage(ctx, uri) { file -> validatePackage(ctx, file) }
            null
        } catch (e: Exception) {
            AppLog.w("Backup", "备份预检未通过：${e.message}")
            e.message ?: "无法读取备份文件"
        }

    /** 从给定 Uri 恢复，返回恢复的条目数；失败抛出异常。 */
    fun import(
        ctx: Context,
        uri: Uri,
        onProgress: ProgressListener = NO_PROGRESS,
    ): Int =
        withPackage(ctx, uri) { packageFile ->
            val executable = validatePackage(ctx, packageFile)
            importPackage(ctx, packageFile, executable, onProgress)
        }

    /** 把 Uri 复制到私有临时文件后交给 [block]，结束时一定删掉临时文件。 */
    private fun <T> withPackage(
        ctx: Context,
        uri: Uri,
        block: (File) -> T,
    ): T = BackupTransaction.withActiveProcess { stage(ctx, uri).use { block(it.file) } }

    /**
     * 暂存一次供预检与导入复用（OCR #823）：validate(uri)+import(uri) 各自
     * withPackage 会把同一个多 GB 包拷两遍。调用方先 stage，再用
     * validateStaged/importStaged，最后 close 删临时文件。
     */
    class StagedPackage internal constructor(
        internal val file: File,
    ) : java.io.Closeable {
        override fun close() {
            runCatching { file.delete() }
        }
    }

    /** 只能在事务内暂存并用完后关闭，不能把整个包交给另一个线程等锁。 */
    internal fun stage(
        ctx: Context,
        uri: Uri,
        preview: Preview? = null,
    ): StagedPackage {
        BackupTransaction.checkActive()
        check(BackupTransaction.gate.isHeldByCurrentThread) { "暂存备份前须先取得事务锁" }
        val digest = preview?.let { MessageDigest.getInstance("SHA-256") }
        val packageFile = File(ctx.cacheDir, "backup-import-${System.nanoTime()}.zip")
        try {
            ctx.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(packageFile).use { output ->
                    // 边拷边判上限（OCR #823）：不能先把多 GB 的包灌进内部存储。
                    val buffer = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        total += read
                        if (total > MAX_TOTAL_BYTES) throw IllegalStateException("备份文件超过上限")
                        digest?.update(buffer, 0, read)
                        output.write(buffer, 0, read)
                    }
                }
            } ?: throw IllegalStateException("无法读取备份文件")
            if (preview != null) {
                check(preview.digest.contentEquals(digest!!.digest())) { "备份内容已变化，请重新确认" }
            }
            return StagedPackage(packageFile)
        } catch (t: Throwable) {
            runCatching { packageFile.delete() }
            throw t
        }
    }

    /**
     * 包内声明的未压缩总量（所有非目录条目之和）；读不出返回 null。
     *
     * 供回滚点的可用空间闸用：导入会把包解压到磁盘，这笔空间与回滚点本身
     * 是两笔账，只看本机当前体积会漏掉「大包覆盖小环境」那种必然 ENOSPC 的导入。
     *
     * 流式写入的 zip 条目 size 为 -1（声明未知）：任一未知就整体返回 null，
     * 让调用方按「未知」处理（见 importPackage 里的 declaredBytes 同款判断），
     * 不能把 -1 吞成 0——那会让空间闸误以为这个包是空的而完全失效。
     */
    fun declaredUncompressedBytes(staged: StagedPackage): Long? =
        runCatching {
            ZipFile(staged.file).use { zip ->
                // 流式累加，未知 size 即短路：不必把最多 20 万个 ZipEntry 物化成列表。
                var total = 0L
                val it = zip.entries()
                while (it.hasMoreElements()) {
                    val e = it.nextElement()
                    if (e.isDirectory) continue
                    if (e.size < 0) return@runCatching null
                    total += e.size
                }
                total
            }
        }.getOrNull()

    /** 对已暂存的包做预检；通过返回 null。 */
    fun validateStaged(ctx: Context, staged: StagedPackage): String? =
        try {
            validatePackage(ctx, staged.file)
            null
        } catch (e: Exception) {
            AppLog.w("Backup", "备份预检未通过：${e.message}")
            e.message ?: "无法读取备份文件"
        }

    /**
     * 直接导入应用自己的一个文件（#1107）。
     *
     * 回滚点就在 `noBackupFilesDir` 里，不必也不该经 contentResolver 再拷一遍：
     * 多拷一次就是在磁盘最紧张的时候再多占一倍空间。这里直接按文件路径导入，
     * **不**包成 [StagedPackage]——那个的 close() 会删文件，而回滚点在恢复失败时
     * 必须保留下来，所有权不能交给调用方以外的人。
     */
    internal fun importLocal(
        ctx: Context,
        file: File,
        onProgress: ProgressListener = NO_PROGRESS,
        journal: File? = null,
    ): Int {
        if (!file.isFile) throw IllegalStateException("无法读取备份文件")
        if (file.length() > MAX_TOTAL_BYTES) throw IllegalStateException("备份文件超过上限")
        // 回滚会先清除新文件腾空间，不能按正向导入的总量再拦一次。
        val executable = validatePackage(ctx, file, journal)
        // 先确认快照有效，再清除新文件腾出空间。清理失败与覆盖失败一样，保留点供下次重试。
        if (journal != null && journal.exists()) removeCreatedFiles(ctx, journal)
        return importPackage(ctx, file, executable, onProgress, restoringPoint = journal != null)
    }

    /**
     * 写一个回滚点包（#1107）。
     *
     * 与 [export] 共用 [writePackage]：回滚点就是一份普通备份包，恢复时直接走
     * [importLocal]（**不是** [importStaged]：其 StagedPackage 的 close() 会删掉
     * 回滚点文件）。这样就不存在「回滚路径比导入路径宽松」的缺口，
     * 也不需要第二套包格式。
     *
     * [totals] 可以由调用方传入：`BackupRollback.create` 刚刚为了体积闸遍历过整棵树，
     * 再估一遍就是接连两次全树 stat（大 rootfs 上多花十几秒，而且正好发生在
     * 磁盘最吃紧的时刻）。传 null 时才现算。
     */
    internal fun writeRollbackPackage(
        ctx: Context,
        out: java.io.OutputStream,
        selected: Set<BackupCategory>,
        totals: Totals?,
        onProgress: ProgressListener,
        workspacePrompt: File? = null,
    ): Int =
        writePackage(
            ctx,
            selected,
            lazy(LazyThreadSafetyMode.NONE) { totals ?: estimateTotals(ctx, selected) },
            onProgress,
            workspacePrompt,
            rollback = true,
        ) { out }

    /**
     * 一次遍历同时算出「按分类的字节」与「总条目数/总字节」。
     *
     * 两件事原先各写一遍遍历（[categorySizes] 与 [estimateTotals]），回滚点创建时
     * 接连跑两遍：全树 stat 在大 rootfs 上是十几秒，且正好发生在磁盘最吃紧的时刻。
     * 合并成一次后两边都从同一个结果取，也保证体积闸与进度分母不会各算各的。
     */
    internal fun scanTotals(
        ctx: Context,
        selected: Set<BackupCategory>,
    ): Pair<Map<BackupCategory, Long>, Totals> {
        val perCat = mutableMapOf<BackupCategory, Long>()
        val privatePrompt = workspaceAlias(ctx)
        var entries = 0
        var bytes = 0L
        var hasLinux = false

        fun record(
            name: String,
            size: Long,
        ) {
            BackupCategory.of(name)?.let { cat -> perCat[cat] = (perCat[cat] ?: 0L) + size }
            // 进度分母只算「本次会导出」的条目；per-cat 仍然全部收集，
            // 因为体积闸要的是「将要被覆盖的分类有多大」。
            if (BackupCategory.shouldExport(name, selected)) {
                entries++
                bytes += size
            }
        }

        fun walk(
            entry: String,
            file: File,
        ) {
            // 与导出侧一致：符号链接在包里只是一行清单，不占条目也不占字节。
            if (entry == privatePrompt) return
            checkExportPath(entry, selected)
            val link = isSymlink(file)
            if (link || file.isFile) {
                if (entry.startsWith(BackupCategory.ROOTFS_PREFIX)) hasLinux = true
                if (!link) record(if (entry == BackupCategory.CLI_CONFIG_ALIAS) ENTRY_CLI_CONFIG else entry, file.length())
                return
            }
            file.listFiles()?.forEach { child -> walk("$entry/${child.name}", child) }
        }

        // prefs 以 JSON 形式导出，体积与 xml 原文件不同量级但同一数量级，用原文件估算。
        // 名单与导出侧同一套规则（内置两份 ∪ 已落盘的 xml），否则内置 prefs 还没写出来时
        // 估算会漏条目，进度条提前满格。
        val prefNames = LinkedHashSet(PREFS)
        File(ctx.filesDir.parentFile, "shared_prefs")
            .listFiles { f -> f.isFile && f.name.endsWith(".xml") }
            ?.map { it.name.removeSuffix(".xml") }
            ?.filter { PREFS_NAME.matches(it) }
            ?.forEach { prefNames += it }
        prefNames.forEach { name ->
            val xml = File(File(ctx.filesDir.parentFile, "shared_prefs"), "$name.xml")
            record(
                "${BackupCategory.PREFS_PREFIX}$name.json",
                if (xml.isFile) xml.length() else 0L,
            )
        }
        // 条目名必须用包内常量，不能用磁盘文件名：shouldExport 是按包内路径
        // 判分类的，拿 "providers.json" 这种名字去问会得到 null，条目就被漏算了。
        listOf(
            ENTRY_PROVIDERS to ProviderStore.fileFor(ctx),
            ENTRY_PROVIDER_META to ProviderStore.metaFileFor(ctx),
            ENTRY_ASR_PROVIDERS to ProviderStore.asrFileFor(ctx),
        ).forEach { (entry, file) -> if (file.isFile) record(entry, file.length()) }
        ctx.filesDir.listFiles()?.forEach { top ->
            if (top.name !in SKIP_FILES_TOP) walk("${BackupCategory.FILES_PREFIX}${top.name}", top)
        }
        File(ctx.filesDir.parentFile, BackupCategory.DATABASES_DIR).takeIf { it.exists() }?.let {
            walk(BackupCategory.DATABASES_DIR, it)
        }
        noBackupChildren(ctx).forEach { child ->
            walk("${BackupCategory.NO_BACKUP_DIR}/${child.name}", child)
        }
        listOf(
            ENTRY_GLOBAL_PROMPT to AgentPrompt.globalFile(ctx),
            ENTRY_WORKSPACE_PROMPT to AgentPrompt.workspaceFile(ctx),
        ).forEach { (entry, file) -> if (file.isFile) record(entry, file.length()) }
        return BackupCategory.entries.associateWith { perCat[it] ?: 0L } to Totals(entries, bytes, hasLinux)
    }

    /** 导入已暂存且预检通过的包。校验放在导入路径内部，不能只依赖调用方先 validateStaged。 */
    fun importStaged(
        ctx: Context,
        staged: StagedPackage,
        onProgress: ProgressListener = NO_PROGRESS,
    ): Int =
        BackupTransaction.withActiveProcess {
            val executable = validatePackage(ctx, staged.file)
            BackupRollback.openJournal(ctx).use { journal ->
                importPackage(ctx, staged.file, executable, onProgress, journal)
            }
        }

    /** 预检整个包；返回允许在创建文件时设置执行位的条目名。 */
    private fun validatePackage(
        ctx: Context,
        file: File,
        journal: File? = null,
    ): Set<String> {
        val restoringPoint = journal != null
        var manifest: JSONObject? = null
        val executable = mutableSetOf<String>()
        // 建点时已经排除了当时的工作区提示词。冷启动的临时偏好可能指向快照里的普通用户文件。
        val privatePrompt by lazy { if (restoringPoint) null else workspaceAlias(ctx) }
        ZipFile(file).use { zip ->
            // size() 不物化条目（OCR #823）：百万级中央目录记录先 toList 会
            // 分配数百 MB ZipEntry 直接 OOM，守卫本身成了攻击面。
            if (zip.size() > MAX_ENTRIES) throw IllegalStateException("备份条目过多")
            val names = zip.entries().asSequence().toList()
            // 预检就拦总量（OCR #823）：只查单条会让 zip-bomb 通过 validate、
            // 停掉运行时后在 import 半途才拒，留下新旧混合状态。
            var declaredTotal = 0L
            var phonePrefs: JSONObject? = null
            var cliConfig: JSONObject? = null
            var hasRootfs = false
            for (entry in names) {
                if (entry.isDirectory) continue
                val name = entry.name
                if (name.startsWith(BackupCategory.ROOTFS_PREFIX)) hasRootfs = true
                if ('\n' in name || '\r' in name) {
                    throw IllegalStateException("备份条目路径不能包含换行符")
                }
                val normalized = safeRelative(name)
                if (normalized == null) {
                    AppLog.w("Backup", "拒绝越界备份条目：$name")
                    throw IllegalStateException("备份包含非法路径")
                }
                if (entry.size > MAX_FILE_BYTES) throw IllegalStateException("备份条目过大：$name")
                if (isOversizedText(entry)) {
                    throw IllegalStateException("备份文本条目过大：$name")
                }
                // 导入侧也不能碰回滚点目录（#1107）：no-backup/ 是允许写入的区域，
                // 但里面的 backup-rollback/ 是回滚点自身的家。导出侧已把它排除，
                // 导入侧若不拦，一个精心构造的共享包就能在导入途中覆盖掉唯一一份
                // 回滚快照、或伪造 rollback-committed 让启动恢复放弃回滚。
                if (isRollbackPath(name)) {
                    AppLog.w("Backup", "拒绝写入回滚点目录的备份条目：$name")
                    throw IllegalStateException("备份包含回滚点目录")
                }
                if (!restoringPoint) check(entry.size >= 0) { "无法估算导入所需空间" }
                if (entry.size > 0) {
                    declaredTotal += entry.size
                    if (declaredTotal > MAX_TOTAL_BYTES) throw IllegalStateException("备份声明总量超过上限")
                }
                if (name.startsWith(BackupCategory.PREFS_PREFIX) && name.endsWith(".json")) {
                    val pref = name.removePrefix(BackupCategory.PREFS_PREFIX).removeSuffix(".json")
                    if (!PREFS_NAME.matches(pref)) {
                        AppLog.w("Backup", "拒绝非法设置名：$name")
                        throw IllegalStateException("备份包含非法设置名")
                    }
                    val obj = readObject(zip, entry)
                    validatePrefs(obj)
                    if (pref == PhoneControl.PREFS) phonePrefs = obj
                }
                if (name == ENTRY_CLI_CONFIG) cliConfig = readObject(zip, entry)
                if (name in BackupCategory.PROVIDER_ENTRIES) {
                    ProviderStore.validateRestore(name, readObject(zip, entry))
                }
                if (name == ENTRY_MANIFEST) {
                    if (entry.size > MAX_TEXT_BYTES) throw IllegalStateException("备份清单过大")
                    manifest = JSONObject(
                        String(
                            zip.getInputStream(entry).use { it.readLimited(MAX_TEXT_BYTES) },
                            Charsets.UTF_8,
                        ),
                    )
                }
            }
            validatePhoneBackupPairing(phonePrefs, cliConfig)
            val header = manifest ?: throw IllegalStateException("备份缺少 ${BackupCategory.ENTRY_MANIFEST}")
            if (header.optString("app") != "coda" || header.optInt("schema", 0) !in 1..SCHEMA) {
                throw IllegalStateException("不是受支持的 Coda 备份")
            }
            // 预检和建点后、第一次写入前各核对一次；能放下压缩包并不代表能解压。
            if (!restoringPoint) BackupRollback.importSpaceProblem(ctx, declaredTotal)?.let { error(it) }
            if (zip.getEntry(ENTRY_SYMLINKS) != null && validateLinkManifest(ctx, zip, names, privatePrompt, journal)) {
                hasRootfs = true
            }
            // 正向导入必须在停机、建点前拒绝不兼容的环境；本机回滚点则要原样还原，
            // 包括建点时尚未完成装配、没有版本标记的目录。
            if (hasRootfs && !restoringPoint) validateLinuxVersion(ctx, zip, names)
            // 清单只能描述包内实际恢复的普通文件，不能单独指定本机现有目标或目录。
            val manifests = names.filter { it.name == ENTRY_FILE_MODES }
            check(manifests.size <= 1) { "重复的可执行位清单" }
            val modes = manifests.singleOrNull()
            if (modes != null) {
                if (modes.size > MAX_TEXT_BYTES) throw IllegalStateException("可执行位清单过大")
                val text = String(zip.getInputStream(modes).use { it.readLimited(MAX_TEXT_BYTES) }, Charsets.UTF_8)
                text.lineSequence().filter { it.isNotBlank() }.forEach { entry ->
                    check((!BackupCategory.isPrivateAlias(entry) || legacyCliSnapshot(entry, restoringPoint)) && entry != privatePrompt) {
                        "可执行位不能覆盖专属配置"
                    }
                    val packed = zip.getEntry(entry)
                    check(packed != null && !packed.isDirectory && packed.name == entry) { "可执行位清单引用了包外文件" }
                    val destination =
                        destinationFor(ctx, entry)
                            ?: throw IllegalStateException("可执行位清单包含非法路径")
                    if (safeRelative(destination.second) == null) throw IllegalStateException("可执行位清单包含非法路径")
                    executable += entry
                }
            }
        }
        return executable
    }

    private fun validateLinuxVersion(
        ctx: Context,
        zip: ZipFile,
        entries: List<ZipEntry>,
    ) {
        // LinuxEnv 遇到版本不符会整棵重解 rootfs。只认包内唯一的普通文件，不能用
        // 本机的旧标记或清单里的链接代替；与启动时一样忽略首尾空白。
        val marker =
            entries.singleOrNull { it.name == ENTRY_LINUX_MARKER }
                ?: error("备份缺少 Linux 环境版本标记或标记重复，无法安全恢复")
        check(marker.size in 1L..MAX_LINUX_MARKER_BYTES.toLong()) { "备份中的 Linux 环境版本标记无效" }
        val bytes = zip.getInputStream(marker).use { it.readLimited(MAX_LINUX_MARKER_BYTES) }
        checkedLinuxMarker(ctx, bytes)
    }

    private fun exportLinuxMarker(ctx: Context): String =
        try {
            val path = restoreTarget(ctx, ENTRY_LINUX_MARKER).path
            check(Files.isRegularFile(path, NOFOLLOW_LINKS))
            val bytes = Files.newInputStream(path, NOFOLLOW_LINKS).use { it.readLimited(MAX_LINUX_MARKER_BYTES) }
            checkedLinuxMarker(ctx, bytes)
        } catch (e: Exception) {
            throw IllegalStateException("Linux 环境未就绪或版本不兼容，请先完成装配，或取消勾选「Linux 环境」再导出", e)
        }

    private fun checkedLinuxMarker(
        ctx: Context,
        bytes: ByteArray,
    ): String {
        check(bytes.size in 1..MAX_LINUX_MARKER_BYTES) { "备份中的 Linux 环境版本标记无效" }
        val marker = bytes.decodeToString()
        val wanted = LinuxEnv(ctx).assetVersion()
        check(!wanted.isNullOrBlank()) { "无法读取当前应用的 Linux 环境版本" }
        check(marker.trim() == wanted) { "备份中的 Linux 环境版本与当前应用不兼容，请使用匹配的应用版本恢复" }
        return marker
    }

    private fun isRollbackPath(name: String): Boolean = name == ROLLBACK_PATH || name.startsWith("$ROLLBACK_PATH/")

    /** 返回条目对应的恢复根目录与相对路径；无法识别时返回 null。 */
    private fun destinationFor(
        ctx: Context,
        name: String,
    ): Pair<File, String>? =
        when {
            name.startsWith(BackupCategory.FILES_PREFIX) -> {
                ctx.filesDir to name.removePrefix(BackupCategory.FILES_PREFIX)
            }

            name.startsWith(BackupCategory.DATABASES_PREFIX) -> {
                val dir = File(ctx.filesDir.parentFile, BackupCategory.DATABASES_DIR)
                dir to name.removePrefix(BackupCategory.DATABASES_PREFIX)
            }

            name.startsWith(BackupCategory.NO_BACKUP_PREFIX) -> {
                // 回滚点目录不可写（#1107）：validatePackage 已拦，这里再守一道，
                // 免得将来有人绕过预检直接调导入时把回滚点覆盖掉或被伪造标记。
                if (isRollbackPath(name) || BackupCategory.isWorkspaceRecovery(name)) {
                    null
                } else {
                    ctx.noBackupFilesDir to name.removePrefix(BackupCategory.NO_BACKUP_PREFIX)
                }
            }

            else -> {
                null
            }
        }

    /** 返回清单是否含 Linux 环境条目。只有旧点兼容性检查不传 ctx，完全不查本地文件树。 */
    private fun validateLinkManifest(
        ctx: Context?,
        zip: ZipFile,
        names: List<ZipEntry>,
        privatePrompt: String? = null,
        journal: File? = null,
    ): Boolean {
        val manifests = names.filter { it.name == ENTRY_SYMLINKS }
        check(manifests.size <= 1) { "重复的链接清单" }
        val manifest = manifests.singleOrNull() ?: return false
        val links = parseLinks(String(zip.getInputStream(manifest).use { it.readLimited(MAX_TEXT_BYTES) }, Charsets.UTF_8))
        for (entry in links.keys) {
            check(!BackupCategory.isPrivateAlias(entry) && entry != privatePrompt) { "链接不能覆盖专属配置" }
            check(zip.getEntry(entry) == null) { "链接路径与文件重复" }
        }
        val files =
            names.asSequence().filterNot { it.isDirectory }.map { it.name }.filter {
                isFileEntry(it) && !BackupCategory.isPrivateAlias(it) && !BackupCategory.isWorkspaceRecovery(it) && it != privatePrompt
            }
        // 预检不能提前删文件。只记下会妨碍消解 .. 的本地链接，逐个确认它们在新建清单中；
        // 不把整个 journal 载入内存，也不能把带 NUL 的「还原旧链接」当作删除。
        val requiredDeletes = journal?.let { mutableSetOf<String>() }
        check(restorableLinks(ctx, links, files, requiredDeletes).size == links.size) { "链接目标非法或不在备份中" }
        if (journal != null && !requiredDeletes.isNullOrEmpty()) {
            DataInputStream(journal.inputStream().buffered()).use { input ->
                while (requiredDeletes.isNotEmpty()) {
                    requiredDeletes.remove(input.nextJournalEntry() ?: break)
                }
            }
            check(requiredDeletes.isEmpty()) { "链接目标经过未记入删除清单的本地链接" }
        }
        return links.keys.any { it.startsWith(BackupCategory.ROOTFS_PREFIX) }
    }

    private fun parseLinks(text: String): Map<String, String> {
        val links = linkedMapOf<String, String>()
        text.lineSequence().filter { it.isNotBlank() }.forEach { line ->
            val parts = line.split('\t', limit = 2)
            check(parts.size == 2 && links.put(parts[0], parts[1]) == null) { "链接清单格式错误或路径重复" }
        }
        return links
    }

    private fun linkRoot(path: String): String =
        when {
            path.startsWith(GUEST_ROOT) -> GUEST_ROOT
            path.startsWith(BackupCategory.ROOTFS_PREFIX) -> BackupCategory.ROOTFS_PREFIX
            else -> path.substringBefore('/') + "/"
        }

    /** 返回包内目标路径而非宿主 canonicalPath。只用它判断归属，清单仍保存原始 readlink。 */
    private fun resolveLink(
        ctx: Context?,
        entry: String,
        target: String,
        links: Set<String> = emptySet(),
        requiredDeletes: MutableSet<String>? = null,
    ): String? {
        if (target.length !in 1..MAX_LINK_CHARS || entry.length > MAX_LINK_CHARS) return null
        if (target.any { Character.isISOControl(it) } || entry.any { Character.isISOControl(it) }) return null
        if (BackupCategory.isWorkspaceRecovery(entry)) return null
        if (!isFileEntry(entry) || isRollbackPath(entry) || safeRelative(entry.substringAfter('/')) == null) return null
        val root = linkRoot(entry)
        if (target.startsWith("/")) {
            if (root != GUEST_ROOT || target.split('/').any { it == ".." }) return null
            return target.takeUnless { isHostAbsoluteLink(ctx, File(it).toPath().normalize().toString()) }
        }
        // 在相对路径上折叠，不能先拼上宿主根再 normalize：越界后回到同名目录也必须拒绝。
        var path = entry.substringBeforeLast('/')
        val boundary = root.dropLast(1)
        for (part in target.split('/')) {
            if (part.isEmpty() || part == ".") continue
            if (part == "..") {
                if (path == boundary) return null
                // link/.. 不是普通目录的父段；不能跨过包内或本地链接做词法消解。
                if (path in links) return null
                if (ctx != null) {
                    val (base, rel) = destinationFor(ctx, path) ?: return null
                    if (Files.isSymbolicLink(File(base, rel).toPath())) {
                        if (requiredDeletes == null) return null
                        requiredDeletes += path
                    }
                }
                path = path.substringBeforeLast('/')
            } else {
                path = "$path/$part"
            }
        }
        return path.takeIf { !BackupCategory.isWorkspaceRecovery(it) && linkRoot("$it/") == root }
    }

    /** 以普通文件、合法绝对链接和它们的父目录为起点，按反向引用逐层放行。断链不会使上游误入选。 */
    private fun restorableLinks(
        ctx: Context?,
        links: Map<String, String>,
        files: Sequence<String>,
        requiredDeletes: MutableSet<String>? = null,
    ): Map<String, String> {
        if (links.isEmpty()) return emptyMap()
        val waiting = mutableMapOf<String, MutableList<String>>()
        val ready = ArrayDeque<String>()
        for ((entry, target) in links) {
            val resolved = resolveLink(ctx, entry, target, links.keys, requiredDeletes) ?: continue
            if (resolved.startsWith("/") || entry.startsWith("$resolved/")) {
                // 链接自身也会创建它的父目录。
                ready.addLast(entry)
            } else {
                waiting.getOrPut(resolved) { mutableListOf() }.add(entry)
            }
        }

        fun include(entry: String) {
            if (entry.length > MAX_LINK_CHARS) return
            var path = entry
            while (path.isNotEmpty() && waiting.isNotEmpty()) {
                waiting.remove(path)?.let { ready.addAll(it) }
                path = path.substringBeforeLast('/', "")
            }
        }
        files.forEach(::include)
        val kept = linkedMapOf<String, String>()
        while (ready.isNotEmpty()) {
            val entry = ready.removeFirst()
            kept[entry] = links.getValue(entry)
            include(entry)
        }
        return kept
    }

    private fun inside(
        target: File,
        base: File,
    ): Boolean = target == base || target.path.startsWith(base.path + File.separator)

    /**
     * 绝对链接目标是否落在宿主私有目录或外部存储下。
     *
     * 这类目标在 proot 里按 guest 根解析，但宿主侧就是一个真实的绝对路径：
     * 应用内的文件浏览、打包、配置读取一旦跟随链接，就会读到应用私有数据
     * 或写到恢复根之外（OCR #823）。guest 根里不存在这些宿主路径，直接拒绝。
     */
    private fun isHostAbsoluteLink(
        ctx: Context?,
        target: String,
    ): Boolean {
        if (!target.startsWith("/")) return false
        val roots = mutableListOf<String>()
        ctx?.filesDir?.parentFile?.let {
            roots += it.path
            // /data/data/<pkg> 在设备上是 /data/user/0/<pkg> 的别名，两种写法都要拦。
            roots += File("/data/data", it.name).path
        }
        roots += listOf("/sdcard", "/storage", "/mnt/sdcard", "/mnt/media_rw")
        if (ctx != null) {
            runCatching {
                android.os.Environment
                    .getExternalStorageDirectory()
                    ?.path
            }.getOrNull()
                ?.let { roots += it }
        }
        return roots.any { target == it || target.startsWith("$it/") }
    }

    /**
     * PhoneControl 的开关与 MCP 配置必须成对恢复。仅有 prefs 或任意一个 CLI JSON
     * 条目都不能证明 token 属于 coda-mobile；否则导入后启动会拿未配对的凭据监听端口。
     */
    private fun validatePhoneBackupPairing(
        phonePrefs: JSONObject?,
        cliConfig: JSONObject?,
        allowMissingCli: Boolean = true,
    ): Boolean {
        // 旧 schema-2 包可能把 CLI 配置放在旧的 files/ 别名下；这份副本不能用于
        // 恢复 PhoneControl 凭据，继续走导入时去掉 enabled/token 的安全路径。
        if (phonePrefs == null || (cliConfig == null && allowMissingCli)) return false
        if (phonePrefs.optJSONObject("enabled")?.opt("v") != true) return false
        val tokenItem = phonePrefs.optJSONObject("token")
        val token = if (tokenItem?.optString("t") == "s") tokenItem.opt("v") as? String else null
        check(PhoneControl.isPairedMcpConfig(cliConfig, token)) { "备份中的 PhoneControl 凭据未配对" }
        return true
    }

    private fun safeRelative(name: String): String? {
        if (name.isBlank() || name.startsWith("/") || name.contains('\u0000')) return null
        val parts = name.split('/')
        if (parts.any { it.isEmpty() || it == "." || it == ".." }) return null
        return name
    }

    /** 限长读取：ZipEntry.size 可能缺失或被伪造，必须按实际读到的字节数拒绝。 */
    private fun InputStream.readLimited(limit: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val read = read(buffer)
            if (read < 0) break
            total += read
            if (total > limit) throw IllegalStateException("备份文本条目过大")
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    /** 按已解压的实际字节给下一条目分配预算，写入前同时受单文件与整包上限约束。 */
    internal fun remainingEntryLimit(total: Long): Long {
        check(total in 0..MAX_TOTAL_BYTES) { "备份解压总量超过上限" }
        return minOf(MAX_FILE_BYTES, MAX_TOTAL_BYTES - total)
    }

    private fun isFileEntry(name: String): Boolean =
        name.startsWith(BackupCategory.FILES_PREFIX) ||
            name.startsWith(BackupCategory.DATABASES_PREFIX) ||
            name.startsWith(BackupCategory.NO_BACKUP_PREFIX)

    // 旧版回滚包曾把原始 CLI 配置当作用户文件。只有应用自己的快照可以按旧路径回放它。
    private fun legacyCliSnapshot(name: String, restoringPoint: Boolean) = restoringPoint && name == BackupCategory.CLI_CONFIG_ALIAS

    private fun isOversizedText(entry: ZipEntry): Boolean =
        entry.size > MAX_TEXT_BYTES && !isFileEntry(entry.name) && BackupCategory.of(entry.name) != null

    private fun importPackage(
        ctx: Context,
        packageFile: File,
        executable: Set<String>,
        onProgress: ProgressListener = NO_PROGRESS,
        journal: DataOutputStream? = null,
        restoringPoint: Boolean = false,
    ): Int {
        var count = 0
        var total = 0L
        // 包内**实际存在**的分类，而不是 manifest 声称的：部分包可能只勾了设置，
        // 也可能 manifest 与实际条目不一致（手工改包）。以实际条目为准，
        // 未包含的分类一律不动，绝不因为「读不到」就写空覆盖本机数据。
        val present = mutableSetOf<BackupCategory>()
        // 供应商三件套的缓冲（OCR r12）：循环内只收集，循环后单锁原子应用。
        val providerPayloads = mutableMapOf<String, String>()
        // 链接必须等所有文件条目落盘后再应用。执行位直接跟随对应文件写入，不单独寻址。
        var hasModes = false
        var linksText: String? = null
        // 进度节流，理由与导出侧相同：rootfs 里小文件极多，逐条回调会淹没界面。
        var lastReportAt = 0L
        var lastPercent = -1
        // 分母与包内声明的未压缩总量：在 use 块里算出，收尾 100% 回调（清单/链接
        // 应用之后）还要用，所以提升到外层作用域。
        val privatePrompt = if (restoringPoint) null else workspaceAlias(ctx)
        var toRestore = 0
        var declaredBytes = 0L
        ZipFile(packageFile).use { zip ->
            val entries = zip.entries().asSequence().toList()
            entries.forEach { e ->
                if (!e.isDirectory) BackupCategory.of(e.name)?.let { present.add(it) }
            }
            fun shouldRestore(name: String) =
                name != privatePrompt && (BackupCategory.shouldRestore(name, present) || legacyCliSnapshot(name, restoringPoint))

            // 旧全量包的 files/ 副本不能覆盖本机 MCP 配置。只有 prefs 里的启用开关、
            // token 和 coda-mobile MCP 条目三者成对出现时才恢复 PhoneControl 凭据；
            // validatePackage 已在停机前拒绝启用但未配对的 canonical 包；没有配套
            // config 的旧 alias 包则继续走安全路径，去掉 enabled/token。本机回滚也只有
            // 成对凭据才原样还原。
            val restorePhoneAuth =
                validatePhoneBackupPairing(
                    zip.getEntry(ENTRY_PHONE_PREFS)?.let { readObject(zip, it) },
                    zip.getEntry(ENTRY_CLI_CONFIG)?.let { readObject(zip, it) },
                )

            // 分母是**将要恢复**的条目数，不是包内条目总数：部分包里有大量
            // 未勾选的分类，用总数当分母会让进度条永远走不到头。
            //
            // 也要排除 ALWAYS 那三个元数据条目（manifest / symlinks / file-modes）：
            // 它们在主循环里不计入 count（manifest 根本不进循环，另两个在循环之后才
            // 应用），放进分母会让 entriesDone 最多只到 toRestore-3，进度条卡在比如
            // 66% 直到最后一次强制回调跳到 100%。
            // 分母要与主循环里真正 count++ 的条目一一对应（OCR）：只看
            // BackupCategory.of 会把 prompts/ 下非规范名字、prefs/*.xml 这类条目也
            // 算进分母，而主循环不认它们——entriesDone 永远到不了 entriesTotal，
            // 只能靠收尾那次强行写 100%。
            val isCounted = { name: String ->
                name.startsWith(BackupCategory.FILES_PREFIX) ||
                    name.startsWith(BackupCategory.DATABASES_PREFIX) ||
                    name.startsWith(BackupCategory.NO_BACKUP_PREFIX) ||
                    (name.startsWith(BackupCategory.PREFS_PREFIX) && name.endsWith(".json")) ||
                    name == ENTRY_CLI_CONFIG ||
                    name in BackupCategory.PROVIDER_ENTRIES ||
                    name in BackupCategory.PROMPT_ENTRIES
            }
            val restorable = { e: java.util.zip.ZipEntry ->
                !e.isDirectory && e.name !in BackupCategory.ALWAYS && shouldRestore(e.name) && isCounted(e.name)
            }
            // 单遍统计 toRestore 与 declaredBytes：不再为它们多物化一份过滤后的
            // 列表（最多 20 万条目的引用）。包内声明的未压缩总量只算一次：放进
            // 下面的 report 里会让每次回调都重新遍历一遍中央目录，条目多的包上
            // 就是 O(n²)。
            // 按 restorable 过滤：bytesDone 只累加真正恢复的字节，分母若含全部
            // 条目，部分恢复时两者永远不可能收敛。
            // 任一条目 size 未知（流式写入的包为 -1/0）时整包按未知处理：
            // bytesDone 累加的是真实字节，若分母只加了已知的，bytesDone 会超过
            // bytesTotal，字节型指示器就会超过 100%。此时给 0，界面回退到条目比例。
            var allSizesKnown = true
            for (e in entries) {
                if (!restorable(e)) continue
                toRestore++
                if (e.size >= 0) declaredBytes += e.size else allSizesKnown = false
            }
            if (!allSizesKnown) declaredBytes = 0L

            fun report(name: String) {
                val pct = if (toRestore > 0) (count * 100 / toRestore).coerceIn(0, 100) else -1
                // 单调钟：墙钟回拨会让 now - lastReportAt 变负，时间窗口内的回调
                // 全被丢掉（见 BackupProgressSheet.progress 的同款说明）。
                val now = SystemClock.uptimeMillis()
                // 与导出侧同一套节流：跨整百分点必定上报；百分比未知（分母算不出）
                // 时退回纯时间节流。旧写法 `pct < 0 || …` 会在未知分母时把所有回调
                // 都丢掉，界面连「正在恢复某个条目」都看不到。
                val crossed = pct in 0..100 && pct != lastPercent
                if (!crossed && now - lastReportAt < PROGRESS_INTERVAL_MS) return
                lastReportAt = now
                lastPercent = pct
                runCatching {
                    onProgress.onProgress(
                        Progress(
                            entry = name,
                            entriesDone = count,
                            entriesTotal = toRestore,
                            bytesDone = total,
                            // ZipEntry.size 可能缺失（流式写入的包）：缺失按 0 处理，
                            // 界面据 hasTotal 退回不确定态，而不是显示一个假的 100%。
                            bytesTotal = declaredBytes,
                        ),
                    )
                }
            }

            for (entry in entries) {
                if (entry.isDirectory) continue
                val name = entry.name
                if (!shouldRestore(name)) continue
                val limit = remainingEntryLimit(total)
                zip.getInputStream(entry).use { stream ->
                    when {
                        isFileEntry(name) -> {
                            val target = restoreTarget(ctx, name)
                            journal?.recordTreeEntry(ctx, name, target.path)
                            total += restoreEntry(target, stream, limit, executable = name in executable)
                            count++
                        }

                        name == ENTRY_MANIFEST -> {
                            Unit
                        }

                        else -> {
                            val bytes = stream.readLimited(minOf(MAX_TEXT_BYTES.toLong(), limit).toInt())
                            total += bytes.size
                            when {
                                name.startsWith(BackupCategory.PREFS_PREFIX) && name.endsWith(".json") -> {
                                    val pref = name.removePrefix(BackupCategory.PREFS_PREFIX).removeSuffix(".json")
                                    val obj = JSONObject(String(bytes, Charsets.UTF_8))
                                    if (pref == PhoneControl.PREFS && !restorePhoneAuth) {
                                        obj.remove("enabled")
                                        obj.remove("token")
                                    }
                                    if (journal != null && pref !in PREFS) {
                                        val xml = File(ctx.filesDir.parentFile, "shared_prefs/$pref.xml")
                                        if (!File("${xml.path}.bak").exists()) journal.recordNew(name, xml)
                                    }
                                    applyPrefs(ctx, pref, obj)
                                    count++
                                }

                                name == ENTRY_CLI_CONFIG -> {
                                    val path = BackupCategory.CLI_CONFIG_ALIAS
                                    val target = restoreTarget(ctx, path)
                                    journal?.recordTreeEntry(ctx, path, target.path)
                                    restoreEntry(target, bytes.inputStream(), limit)
                                    count++
                                }

                                // OCR r12：三份供应商文件先缓冲，zip 循环结束后在**一次**
                                // withWriteLock 里原子落盘——逐份各拿各的锁会让并发
                                // load 看到「新 config + 旧 meta」的混合态并触发自动
                                // 迁移；writeText 原地截断也会让内核读到半截 JSON。
                                name == ENTRY_PROVIDERS -> {
                                    providerPayloads[ENTRY_PROVIDERS] = String(bytes, Charsets.UTF_8)
                                    count++
                                }

                                name == ENTRY_PROVIDER_META -> {
                                    providerPayloads[ENTRY_PROVIDER_META] = String(bytes, Charsets.UTF_8)
                                    count++
                                }

                                name == ENTRY_ASR_PROVIDERS -> {
                                    providerPayloads[ENTRY_ASR_PROVIDERS] = String(bytes, Charsets.UTF_8)
                                    count++
                                }

                                name == ENTRY_FILE_MODES -> {
                                    hasModes = true
                                }

                                name == ENTRY_SYMLINKS -> {
                                    linksText = String(bytes, Charsets.UTF_8)
                                }

                                name == ENTRY_GLOBAL_PROMPT -> {
                                    val file = AgentPrompt.globalFile(ctx)
                                    journal?.recordPrivateFile(ctx, file)
                                    savePrompt(file, bytes)
                                    count++
                                }

                                name == ENTRY_WORKSPACE_PROMPT -> {
                                    // 正向写入、清理新文件、回放旧文件必须共用建点时的工作区。
                                    val file =
                                        if (restoringPoint || journal != null) {
                                            BackupRollback.workspacePrompt(ctx)
                                        } else {
                                            AgentPrompt.workspaceFile(ctx)
                                        }
                                    journal?.recordNew("$name\u0000${file.canonicalPath}", file)
                                    savePrompt(file, bytes)
                                    count++
                                }
                            }
                        }
                    }
                }
                report(name)
            }
        }
        // 元数据不计入进度分母，仍计入导入返回值。
        if (hasModes) count++
        linksText?.let {
            addManifestCategories(ENTRY_SYMLINKS, it, present)
            restoreSymlinks(ctx, parseLinks(it), journal)
            count++
        }
        // OCR r12：三件套在同一把写锁里经临时文件+改名落盘（ProviderStore
        // 的原子写路径），锁内先写齐再作废缓存——在途 load 不可能看到混合态，
        // 内核进程也不会读到截断 JSON。
        if (providerPayloads.isNotEmpty()) {
            ProviderStore.withWriteLock {
                fun write(file: File, text: String) {
                    journal?.recordPrivateFile(ctx, file)
                    check(ProviderStore.writeRestoredAtomic(file, text)) { "写入供应商配置失败：${file.name}" }
                }
                try {
                    providerPayloads[ENTRY_PROVIDERS]?.let { write(ProviderStore.fileFor(ctx), it) }
                    providerPayloads[ENTRY_PROVIDER_META]?.let { write(ProviderStore.metaFileFor(ctx), it) }
                    providerPayloads[ENTRY_ASR_PROVIDERS]?.let { write(ProviderStore.asrFileFor(ctx), it) }
                } finally {
                    // 第 2/3 次改名失败也可能已经写了第一份。不要在事务内 load：它会降级并自动迁移写盘。
                    ProviderStore.invalidateReadCache()
                }
            }
        }
        if (!restoringPoint && BackupCategory.ROOTFS in present) {
            // 只刷新导入的普通 DNS 文件。链接和回滚点要保留原貌；也不能跟随 etc 链接删除宿主文件。
            runCatching {
                val dns = restoreTarget(ctx, "${GUEST_ROOT}etc/resolv.conf").path
                if (Files.isRegularFile(dns, NOFOLLOW_LINKS)) Files.deleteIfExists(dns)
            }
        }
        if (restoringPoint && BackupCategory.PREFS in present) Workspaces.reloadAfterRestore(ctx)
        // 收尾一次 100%：放在清单/链接应用之后，让 100% 代表真正收尾。
        // 分母只统计「将要恢复」的条目，但节流会跳过若干次回调，不补这一下进度条
        // 可能停在 99%。
        runCatching {
            onProgress.onProgress(
                Progress(
                    entry = ENTRY_MANIFEST,
                    entriesDone = toRestore,
                    entriesTotal = toRestore,
                    bytesDone = total,
                    bytesTotal = if (declaredBytes > 0) declaredBytes else total,
                ),
            )
        }
        return count
    }

    private fun savePrompt(
        file: File,
        bytes: ByteArray,
    ) {
        AgentPrompt.save(file, String(bytes, Charsets.UTF_8))?.let { throw IllegalStateException(it) }
    }

    /**
     * 判断路径本身是不是符号链接；File.isFile 会跟随链接，不能用来判断。
     *
     * Os 在 JVM 单测里不可用（stub 抛 RuntimeException），退回 NIO 的
     * NOFOLLOW_LINKS 读属性：语义一致，都是不跟随链接看自身。
     */
    private fun isSymlink(file: File): Boolean =
        runCatching {
            OsConstants.S_ISLNK(Os.lstat(file.absolutePath).st_mode)
        }.getOrDefault(false) ||
            runCatching { java.nio.file.Files.isSymbolicLink(file.toPath()) }.getOrDefault(false)

    private fun readLink(file: File): String =
        runCatching { Os.readlink(file.absolutePath) }.getOrNull() ?: Files.readSymbolicLink(file.toPath()).toString()

    private fun replaceLink(
        path: Path,
        link: String,
    ) {
        if (Files.isSymbolicLink(path) && readLink(path.toFile()) == link) return
        check(!Files.isDirectory(path, NOFOLLOW_LINKS)) { "无法用链接替换目录" }
        Files.createDirectories(path.parent)
        Files.deleteIfExists(path)
        // Path 会折叠重复或末尾斜杠；这种情况下必须把原始字符串直接交给系统。
        val target = path.fileSystem.getPath(link)
        if (target.toString() == link) Files.createSymbolicLink(path, target) else Os.symlink(link, path.toString())
        check(readLink(path.toFile()) == link) { "无法恢复原始链接目标" }
    }

    /** 链接父链与普通文件用相同的不跟随检查，不能 canonical 化后写到另一目录。 */
    private fun restoreSymlinks(
        ctx: Context,
        links: Map<String, String>,
        journal: DataOutputStream?,
    ) {
        for ((entry, link) in links) {
            val path = restoreTarget(ctx, entry).path
            check(resolveLink(ctx, entry, link, links.keys) != null) { "链接目标非法" }
            journal?.recordTreeEntry(ctx, entry, path)
            replaceLink(path, link)
        }
    }

    /**
     * 把 zip 当前条目流式写到 [base] 下的 [rel]。
     *
     * 链接检测必须针对未 canonical 化的原始路径；否则会先展开链接再写，直接覆盖链接目标。
     */
    internal fun restoreEntry(
        base: File,
        rel: String,
        input: InputStream,
        limit: Long,
    ): Long = restoreEntry(restoreTarget(base, rel), input, limit)

    private data class RestoreTarget(
        val root: Path,
        val path: Path,
    )

    private fun restoreTarget(ctx: Context, entry: String): RestoreTarget {
        val (base, rel) = destinationFor(ctx, entry) ?: throw IllegalStateException("备份条目路径非法")
        return restoreTarget(base, rel)
    }

    private fun restoreTarget(base: File, rel: String): RestoreTarget {
        if (safeRelative(rel) == null) throw IllegalStateException("备份条目路径非法")
        val root = base.canonicalFile
        // raw 必须从 canonical 根拼（#803）：base 是 /data/user/0/…，
        // root 解析成 /data/data/…，用 base 拼出来的父链永远走不到 root，
        // 循环一路走到 /data/user/0（本身是符号链接 → 抛错）或 /（越界），
        // 常规设备上所有备份条目全部失败。根以下不调用 canonicalFile，
        // 保留符号链接本身供逐层检查。
        val rootPath = root.toPath()
        val path = rootPath.resolve(rel).normalize()
        if (!path.startsWith(rootPath) || path == rootPath) throw IllegalStateException("备份条目越界")
        // normalize 只整理路径组件，不跟随符号链接。后面的检查和写入都使用同一条路径。
        val raw = path.toFile()
        // 父目录也要逐层确认，避免某一级已有符号链接把写入带离恢复根。
        var cursor = raw.parentFile
        while (cursor != null && cursor != root) {
            if (isSymlink(cursor)) throw IllegalStateException("备份父目录是符号链接")
            cursor = cursor.parentFile
        }
        if (cursor != root) throw IllegalStateException("备份条目越界")
        return RestoreTarget(rootPath, path)
    }

    private fun restoreEntry(
        target: RestoreTarget,
        input: InputStream,
        limit: Long,
        executable: Boolean = false,
    ): Long {
        val (rootPath, path) = target
        // databases 等恢复根可能尚未创建。根以下的每一级都相对固定的目录描述符打开。
        if (Files.notExists(rootPath, NOFOLLOW_LINKS)) Files.createDirectory(rootPath)
        return ArchiveDirectory.open(rootPath) { directory ->
            directory.writeAtomically(path, executable) { out ->
                var total = 0L
                val buffer = ByteArray(32 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (read > limit - total) throw IllegalStateException("备份文件过大")
                    out.write(buffer, 0, read)
                    total += read
                }
                total
            }
        }
    }

    // 已有链接可能是断链或指向未选分类，不一定收录在快照里。覆盖前把原始目标记入
    // 本机日志，不能只凭 NOFOLLOW_LINKS 判断为「已存在」就跳过。NUL 不会出现在路径中。
    private fun DataOutputStream.recordTreeEntry(
        ctx: Context,
        entry: String,
        path: Path,
    ) {
        // 单次 lstat 区分不存在和断链。读属性失败不能当成普通文件放行覆盖。
        try {
            if (!Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS).isSymbolicLink) return
        } catch (_: NoSuchFileException) {
            writeUTF(entry)
            flush()
            return
        }
        val old = readLink(path.toFile())
        check(resolveLink(ctx, entry, old) != null) { "不能安全回滚已有链接" }
        writeUTF("$entry\u0000$old")
        flush()
    }

    /**
     * 仅记录真正走到写入且原来不存在的目标，不能将当前目录与快照做差集（会误删其他线程的文件）。
     * 直接写无缓冲文件流，写完一条才允许创建对应文件；进程中断时末尾半条必定还没动目标。
     * 用带长度的 UTF 而非按行拆分，文件名可以含换行。断链也算已存在，不得清理。
     */
    private fun DataOutputStream.recordNew(entry: String, target: File) {
        if (Files.notExists(target.toPath(), NOFOLLOW_LINKS)) {
            // 先把「要清理的目标」落到文件，再开始写目标本身。DataOutputStream
            // 目前直接包 FileOutputStream，但显式 flush 仍保留这个顺序不变量，避免
            // 将来换成带缓冲的流后进程被杀时 journal 还停在用户态缓冲区。
            writeUTF(entry)
            flush()
        }
    }

    private fun DataOutputStream.recordPrivateFile(ctx: Context, file: File) =
        recordNew(BackupCategory.FILES_PREFIX + file.relativeTo(ctx.filesDir).path, file)

    /** 只解压限长的供应商、手机控制和链接清单；缺少原工作区时还要检查删除记录，绝不从它推断目标。 */
    internal fun legacyRollbackProblem(
        file: File,
        unpinnedJournal: File?,
    ): String? {
        val missingWorkspace = "未记录原工作区"
        ZipFile(file).use { zip ->
            if (unpinnedJournal != null && zip.getEntry(ENTRY_WORKSPACE_PROMPT) != null) return missingWorkspace
            // 只把确定的内容错误转人工；读盘异常仍交给 pointState 保留重试。
            if (zip.getEntry(ENTRY_SYMLINKS) != null) {
                try {
                    check(zip.size() <= MAX_ENTRIES)
                    validateLinkManifest(null, zip, zip.entries().asSequence().toList())
                } catch (_: IllegalStateException) {
                    return "链接清单不符合当前恢复规则"
                }
            }
            try {
                val phonePrefs = zip.getEntry(ENTRY_PHONE_PREFS)?.let { readObject(zip, it).also(::validatePrefs) }
                val cliConfig = zip.getEntry(ENTRY_CLI_CONFIG)?.let { readObject(zip, it) }
                validatePhoneBackupPairing(phonePrefs, cliConfig, allowMissingCli = false)
            } catch (_: IllegalStateException) {
                return "PhoneControl 配置无效或凭据未配对"
            }
            for (entry in zip.entries()) {
                if (entry.isDirectory) continue
                if (isOversizedText(entry) || (entry.name in BackupCategory.ALWAYS && entry.size > MAX_TEXT_BYTES)) {
                    return "文本条目过大（超过 ${formatBytes(MAX_TEXT_BYTES.toLong())}）"
                }
                if (entry.name in BackupCategory.PROVIDER_ENTRIES) {
                    try {
                        ProviderStore.validateRestore(entry.name, readObject(zip, entry))
                    } catch (_: IllegalStateException) {
                        // 只判断确定的 JSON / 结构错误；ZipFile 和流的 IOException 交给调用者重试。
                        return "供应商配置格式无效"
                    }
                }
            }
        }
        if (unpinnedJournal == null || !unpinnedJournal.exists()) return null
        DataInputStream(unpinnedJournal.inputStream().buffered()).use { input ->
            while (true) {
                val entry = input.nextJournalEntry() ?: return null
                if (entry.startsWith("$ENTRY_WORKSPACE_PROMPT\u0000")) return missingWorkspace
            }
        }
    }

    private fun DataInputStream.nextJournalEntry(): String? =
        try {
            readUTF()
        } catch (_: EOFException) {
            null
        }

    private fun removeCreatedFiles(ctx: Context, journal: File) {
        val previousLinks = linkedMapOf<String, String>()
        DataInputStream(journal.inputStream().buffered()).use { input ->
            while (true) {
                val entry = input.nextJournalEntry() ?: break
                // 旧包的回滚清单也不能删除另一个任务正在使用的草稿或恢复旧链接。
                if (BackupCategory.isWorkspaceRecovery(entry.substringBefore('\u0000'))) continue
                if (isFileEntry(entry) && '\u0000' in entry) {
                    val name = entry.substringBefore('\u0000')
                    val link = entry.substringAfter('\u0000')
                    previousLinks[name] = link
                    continue
                }
                if (entry.startsWith(BackupCategory.PREFS_PREFIX) && entry.endsWith(".json")) {
                    val pref = entry.removePrefix(BackupCategory.PREFS_PREFIX).removeSuffix(".json")
                    check(PREFS_NAME.matches(pref) && pref !in PREFS) { "回滚清单包含非法设置名" }
                    // 清理必须幂等：进程可能正好死在 SharedPreferences.commit
                    // 写入与 journal 记录之间，或上一次恢复已经删掉了 xml 而在后面失败。
                    // 没有目标时视为清理完成；有目标但删除失败才保留回滚点重试。
                    val xml = File(ctx.filesDir.parentFile, "shared_prefs/$pref.xml")
                    val bak = File("${xml.path}.bak")
                    if (Files.exists(xml.toPath(), NOFOLLOW_LINKS) || Files.exists(bak.toPath(), NOFOLLOW_LINKS)) {
                        check(ctx.deleteSharedPreferences(pref)) { "清理新设置失败" }
                    }
                    continue
                }
                val target =
                    if (entry.startsWith("$ENTRY_WORKSPACE_PROMPT\u0000")) {
                        // 工作区可能在应用目录外，重启后也可能已切换：只认当时的那个提示词文件。
                        BackupRollback.workspacePrompt(ctx).also {
                            check(it.canonicalPath == entry.substringAfter('\u0000')) { "工作区路径已改变" }
                        }
                    } else {
                        restoreTarget(ctx, entry).path.toFile()
                    }
                check(!Files.isDirectory(target.toPath(), NOFOLLOW_LINKS)) { "回滚目标已变成目录" }
                Files.deleteIfExists(target.toPath())
            }
        }
        // 旧链接的记录可以排在新链接之前。先删完再按真实文件树复检父链、目标和 ..，
        // 即使预检时允许按清单推导，实际写入也绝不跳过本地链接保护。
        restoreSymlinks(ctx, previousLinks, journal = null)
    }

    /**
     * 各分类的体积估算（字节），用于勾选界面显示「这一项有多大」。
     *
     * 只统计常规文件，符号链接按 0 算（它在包里只是一行清单）。
     * 遍历在调用线程同步执行，rootfs 大时较慢，调用方必须放后台。
     */
    fun categorySizes(ctx: Context): Map<BackupCategory, Long> = scanTotals(ctx, emptySet()).first

    /**
     * 读一个包实际包含哪些分类，用于导入确认界面展示「会覆盖什么」。
     *
     * 以实际条目为准而不是 manifest 声称的：手工改过的包两者可能不一致。
     * 读不出时返回空集，调用方应据此拒绝导入而不是当成全量包。
     */
    fun categoriesIn(
        ctx: Context,
        uri: Uri,
    ): Set<BackupCategory> =
        runCatching {
            withPackage(ctx, uri) { file -> categoriesInFile(file) }
        }.getOrDefault(emptySet())

    /**
     * 同 [categoriesIn]，但直接读已暂存的包，不再把整包拷一遍（#1107）。
     *
     * **会抛异常**：读包失败与「包里确实没有分类」是两件事，前者必须让调用方
     * 看得见——包已通过预检、这里再读失败说明是 IO 或临时文件问题，把它吞成
     * 空集会让调用方把它当成「包是空的」，从而跳过回滚点保护。
     */
    @Throws(java.io.IOException::class, java.util.zip.ZipException::class)
    fun categoriesInStaged(staged: StagedPackage): Set<BackupCategory> = categoriesInFile(staged.file)

    private fun categoriesInFile(file: File): Set<BackupCategory> {
        val present = mutableSetOf<BackupCategory>()
        ZipFile(file).use { zip ->
            zip.entries().asSequence().forEach { e ->
                if (!e.isDirectory) BackupCategory.of(e.name)?.let { present.add(it) }
                // 清单引用的分类也必须在预览与建点范围内。
                if (e.name == ENTRY_SYMLINKS || e.name == ENTRY_FILE_MODES) {
                    val text = String(zip.getInputStream(e).use { it.readLimited(MAX_TEXT_BYTES) }, Charsets.UTF_8)
                    addManifestCategories(e.name, text, present)
                }
            }
        }
        return present
    }

    private fun addManifestCategories(name: String, text: String, present: MutableSet<BackupCategory>) {
        text.lineSequence().forEach { line ->
            val path = if (name == ENTRY_SYMLINKS) line.substringBefore('\t') else line
            BackupCategory.of(path)?.let { present.add(it) }
        }
    }

    internal class Preview(val categories: Set<BackupCategory>, val digest: ByteArray)

    /** Uri 可变。流式预览时对全部原始字节（含中央目录）做摘要；确认后仅导入完全相同的暂存包。 */
    internal fun preview(ctx: Context, uri: Uri): Preview? = runCatching {
        val present = mutableSetOf<BackupCategory>()
        val digest = MessageDigest.getInstance("SHA-256")
        val input = ctx.contentResolver.openInputStream(uri) ?: error("无法读取备份文件")
        DigestInputStream(input.buffered(), digest).use { raw ->
            ZipInputStream(raw).use { zip ->
                var count = 0
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val entry = zip.nextEntry ?: break
                    check(++count <= MAX_ENTRIES) { "备份条目过多" }
                    if (!entry.isDirectory) BackupCategory.of(entry.name)?.let { present.add(it) }
                    if (entry.name == ENTRY_SYMLINKS || entry.name == ENTRY_FILE_MODES) {
                        addManifestCategories(entry.name, String(zip.readLimited(MAX_TEXT_BYTES), Charsets.UTF_8), present)
                    }
                }
                // nextEntry 在中央目录开头就返回 null；ZipInputStream 预读部分已经过 raw。
                while (raw.read(buffer) != -1) Unit
            }
        }
        Preview(present, digest.digest())
    }.getOrNull()

    fun categoriesInStreaming(ctx: Context, uri: Uri): Set<BackupCategory> = preview(ctx, uri)?.categories.orEmpty()

    /** 人类可读的字节数，用于勾选界面。 */
    fun formatBytes(bytes: Long): String =
        when {
            bytes >= 1024L * 1024 * 1024 -> String.format(java.util.Locale.US, "%.1f GB", bytes / (1024.0 * 1024 * 1024))
            bytes >= 1024L * 1024 -> String.format(java.util.Locale.US, "%.1f MB", bytes / (1024.0 * 1024))
            bytes >= 1024L -> String.format(java.util.Locale.US, "%.0f KB", bytes / 1024.0)
            else -> "$bytes B"
        }

    /**
     * 打包总量估算：进度条的分母。
     *
     * 只 stat 不读内容，代价远小于随后的压缩写入。走与导出完全相同的
     * 遍历与过滤（`SKIP_FILES_TOP`、`shouldExport`、符号链接按 0 算），
     * 所以条目数就是导出真正会写进去的条目数——两处各写一份遍历迟早会漂移，
     * 那时进度条会在 100% 前停住或提前满格。
     */
    internal data class Totals(
        val entries: Int,
        val bytes: Long,
        val hasLinux: Boolean,
    )

    internal fun estimateTotals(
        ctx: Context,
        selected: Set<BackupCategory>,
    ): Totals = scanTotals(ctx, selected).second

    /**
     * `noBackupFilesDir` 下真正参与备份的子项。
     *
     * 回滚点目录必须排除：它本身就是一份备份包，把它打进备份会让每个备份里
     * 再套一份自己，体积翻倍，且每导出一次就多套一层。
     */
    private fun noBackupChildren(ctx: Context): List<File> =
        ctx.noBackupFilesDir
            .takeIf { it.exists() }
            ?.listFiles()
            // 不遍历工作台恢复目录，包括正在写入、尚未原子改名的 draft-*.tmp。
            ?.filter { it.name != BackupRollback.DIR_NAME && it.name != BackupCategory.WORKSPACE_RECOVERY_DIR }
            ?: emptyList()

    private fun encode(value: Any?): JSONObject =
        when (value) {
            is String -> JSONObject().put("t", "s").put("v", value)
            is Boolean -> JSONObject().put("t", "b").put("v", value)
            is Int -> JSONObject().put("t", "i").put("v", value)
            is Long -> JSONObject().put("t", "l").put("v", value)
            is Float -> JSONObject().put("t", "f").put("v", value.toDouble())
            is Set<*> -> JSONObject().put("t", "set").put("v", JSONArray(value.map { it.toString() }))
            else -> JSONObject().put("t", "s").put("v", value?.toString() ?: "")
        }

    // JSON 解析异常可能包含整段输入（包括密钥），不直接展示或写入日志。
    private fun readObject(zip: ZipFile, entry: ZipEntry): JSONObject =
        parseObject(entry.name, zip.getInputStream(entry).use { it.readLimited(MAX_TEXT_BYTES) })

    private fun parseObject(name: String, bytes: ByteArray): JSONObject {
        try {
            if (name == ENTRY_PROVIDERS) return ProviderRestoreSchema.parse(bytes)
            val reader = JSONTokener(String(bytes, Charsets.UTF_8))
            val obj = reader.nextValue()
            check(obj is JSONObject && reader.nextClean() == '\u0000')
            return obj
        } catch (_: Exception) {
            throw IllegalStateException("备份 JSON 格式错误：$name")
        }
    }

    /** 不使用 optInt 等宽松转换：未知类型、缺值、截断和字符串冒充数值都必须在清空之前拒绝。 */
    private fun validatePrefs(obj: JSONObject) {
        obj.keys().forEach { key ->
            val item = obj.optJSONObject(key) ?: error("备份设置条目格式错误")
            val v = item.opt("v")
            val valid = when (item.opt("t")) {
                "s" -> v is String
                "b" -> v is Boolean
                "i" -> v is Int || (v is Long && v in Int.MIN_VALUE..Int.MAX_VALUE)
                "l" -> v is Int || v is Long
                "f" -> v is Number && v.toFloat().isFinite()
                "set" -> v is JSONArray && (0 until v.length()).all { v.opt(it) is String }
                else -> false
            }
            check(valid) { "备份设置类型或值错误" }
        }
    }

    /** 覆盖写入一份 SharedPreferences：先清空，避免旧键残留出两份设置混在一起的配置。 */
    private fun applyPrefs(
        ctx: Context,
        name: String,
        obj: JSONObject,
    ) {
        validatePrefs(obj)
        val editor = ctx.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear()
        obj.keys().forEach { key ->
            val item = obj.getJSONObject(key)
            when (item.getString("t")) {
                "s" -> editor.putString(key, item.getString("v"))
                "b" -> editor.putBoolean(key, item.getBoolean("v"))
                "i" -> editor.putInt(key, item.getInt("v"))
                "l" -> editor.putLong(key, item.getLong("v"))
                "f" -> editor.putFloat(key, item.getDouble("v").toFloat())
                "set" -> {
                    val arr = item.getJSONArray("v")
                    editor.putStringSet(key, (0 until arr.length()).mapTo(HashSet()) { arr.getString(it) })
                }
                else -> error("备份设置类型错误")
            }
        }
        // 立即落盘：紧接着要重启核心，核心启动时就要读到新配置。
        // commit 返回 false 表示真实写盘失败，必须中止导入，不能显示导入成功。
        if (!editor.commit()) throw IllegalStateException("写入设置失败：$name")
    }

    /**
     * 带分类标记的默认文件名（#1107）。
     *
     * 全量 `coda-backup-full-yyyyMMdd-HHmm.zip`，部分
     * `coda-backup-partial-<分类缩写>-yyyyMMdd-HHmm.zip`。
     * 原先无论勾了什么都是同一个名字，导出目录里一堆备份分不清哪个是哪个。
     *
     * 缩写按枚举声明序拼接，保证同一组勾选每次得到同一个名字。全选时仍用
     * `full` 而不是把七个缩写全列上——那是全量的意思，写全反而更难认。
     */
    fun defaultFileName(selected: Set<BackupCategory>): String {
        val ts = java.text.SimpleDateFormat("yyyyMMdd-HHmm", java.util.Locale.US).format(java.util.Date())
        if (!BackupCategory.isPartial(selected)) return "coda-backup-full-$ts.zip"
        // 一个分类都没勾（界面会拦，但函数本身不能产出非法名）：退回不带标记的旧名。
        val tags = BackupCategory.entries.filter { it in selected }.joinToString("-") { it.key }
        return if (tags.isEmpty()) "coda-backup-$ts.zip" else "coda-backup-partial-$tags-$ts.zip"
    }

    /** 备份是否包含指定条目（导入前做一次格式校验，避免拿错文件静默覆盖）。 */
    fun looksLikeBackup(
        ctx: Context,
        uri: Uri,
    ): Boolean =
        try {
            var ok = false
            ctx.contentResolver.openInputStream(uri)?.use { input ->
                ZipInputStream(BufferedInputStream(input)).use { zip ->
                    var entry: ZipEntry? = zip.nextEntry
                    while (entry != null) {
                        if (entry.name == ENTRY_MANIFEST) {
                            val text = String(zip.readLimited(MAX_TEXT_BYTES), Charsets.UTF_8)
                            val manifest = runCatching { JSONObject(text) }.getOrNull()
                            ok = manifest?.optString("app") == "coda" && manifest.optInt("schema", 0) in 1..SCHEMA
                            break
                        }
                        zip.closeEntry()
                        entry = zip.nextEntry
                    }
                }
            }
            ok
        } catch (_: Throwable) {
            false
        }
}
