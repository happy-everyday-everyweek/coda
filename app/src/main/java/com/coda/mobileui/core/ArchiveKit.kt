package com.coda.mobileui.core

import java.io.File
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.zip.ZipFile

/**
 * 压缩包浏览。
 *
 * 目标：压缩包点开后的操作与目录一致——列条目、进出子目录、看文件内容。
 * 这里只做「读」，解压落盘是另一件事（[ArchiveOpener] 之外的单次解压）。
 *
 * 支持面刻意收窄到 Android 自带的 java.util.zip：zip / jar / apk / war 都能直接读。
 * tar / tar.gz / tgz 走容器里的系统 tar（容器本身带 busybox tar），不额外引依赖。
 */
object ArchiveKit {
    /** 一个可浏览的压缩包条目（目录或文件）。 */
    data class Entry(
        /** 包内完整路径，例如 `src/main/AndroidManifest.xml`。 */
        val path: String,
        val name: String,
        val isDir: Boolean,
        val size: Long,
        val compressedSize: Long,
        val modifiedAt: Long,
    )

    /** 压缩包类型。决定用哪条读取路径。 */
    enum class Kind(
        val label: String,
    ) {
        ZIP("zip"),
        TAR("tar"),
        TAR_GZ("tar.gz"),
        GZ("gz"),
        UNKNOWN("压缩包"),
    }

    /** 按扩展名判断类型。压缩包后缀在不同场景下写法差异很大，这里一并覆盖。 */
    fun kindOf(file: File): Kind {
        val n = file.name.lowercase()
        return when {
            n.endsWith(".zip") || n.endsWith(".jar") || n.endsWith(".apk") ||
                n.endsWith(".war") || n.endsWith(".aar") || n.endsWith(".whl") ||
                n.endsWith(".xpi") || n.endsWith(".epub") || n.endsWith(".docx") ||
                n.endsWith(".xlsx") || n.endsWith(".pptx") -> Kind.ZIP

            n.endsWith(".tar.gz") || n.endsWith(".tgz") -> Kind.TAR_GZ

            n.endsWith(".tar") -> Kind.TAR

            n.endsWith(".gz") -> Kind.GZ

            else -> Kind.UNKNOWN
        }
    }

    /**
     * 是否是可浏览的压缩包（用于列表里换图标与点击行为）。
     *
     * 纯 `.gz` 排除在外：它只是单个文件的压缩流，没有成员表，
     * 而 list/readText 也没有对应分支。放进来只会得到一个永远为空的列表，
     * 让用户分不清「包是空的」与「不支持这个格式」。
     */
    fun isArchive(file: File): Boolean {
        if (file.isDirectory) return false
        return when (kindOf(file)) {
            Kind.UNKNOWN, Kind.GZ -> false
            else -> true
        }
    }

    /**
     * 按文件头判断是不是 zip 容器。
     *
     * 后缀不可信：apk 改名成 .bin、从网络下来的无后缀文件、`.ZIP` 大写、`.zipx` 都存在。
     * zip 的本地文件头固定是 `PK\x03\x04`；空包是 `PK\x05\x06`；跨卷分片是 `PK\x07\x08`。
     * 只读前 4 字节，对任意大小的文件都是常数开销。
     */
    fun looksLikeZip(file: File): Boolean {
        if (!file.isFile || file.length() < 4) return false
        return runCatching {
            java.io.FileInputStream(file).use { input ->
                val head = ByteArray(4)
                if (input.read(head) != 4) {
                    false
                } else {
                    head[0] == 0x50.toByte() && head[1] == 0x4B.toByte() &&
                        (
                            (head[2] == 0x03.toByte() && head[3] == 0x04.toByte()) ||
                                (head[2] == 0x05.toByte() && head[3] == 0x06.toByte()) ||
                                (head[2] == 0x07.toByte() && head[3] == 0x08.toByte())
                        )
                }
            }
        }.getOrDefault(false)
    }

    /**
     * 打开某个文件时该走哪条路。
     *
     * 判断顺序就是需求里的优先级：先看后缀明确是压缩包；后缀不明时，只要有别的打开方式
     * （系统里注册过这个 MIME/后缀的应用），就交给系统；确实没有别的办法，才按二进制内容
     * 试一次 ZIP。
     */
    enum class Route {
        /** 后缀是压缩包，直接包内浏览。 */
        ARCHIVE,

        /** 后缀未知，但内容像 ZIP，且没有别的打开方式。 */
        ARCHIVE_BY_CONTENT,

        /** 普通文本/可编辑文件。 */
        TEXT,

        /** 交给系统应用。 */
        SYSTEM,

        /** 没有任何可用方式。 */
        NONE,
    }

    /**
     * 实际读取时采用哪种类型。
     *
     * 调用方显式传 [kind] 时原样返回；否则先按后缀，后缀认不出但文件头是 ZIP 的
     * （[Route.ARCHIVE_BY_CONTENT] 放进来的「apk 改名 .bin」）按 ZIP 读——与
     * [looksLikeZip] 的内容嗅探口径一致。之前 list/readText 只按后缀解析，
     * 内容路由的调用方若按默认 kind=null 进来会拿到 UNKNOWN，列表静默变空，
     * 与「包是空的」无法区分。
     */
    private fun resolveKind(
        file: File,
        kind: Kind?,
    ): Kind =
        kind ?: kindOf(file).let {
            if (it == Kind.UNKNOWN && looksLikeZip(file)) Kind.ZIP else it
        }

    /**
     * 最近一次整包读取失败的指纹。
     *
     * listZip / loadTarMembers 失败时统一折叠成空列表，「读不出来」与「包真的是空的」
     * 在界面上无从区分——[unavailableReason] 只看得到文件存在与否，损坏的包照样
     * 通过预检。这里记下「路径 + 长度 + 修改时间 → 失败时刻」，读取成功即清除，
     * [unavailableReason] 据此报「读取失败」而不是「没有条目」。
     */
    private data class ReadFailureKey(
        val path: String,
        val length: Long,
        val modified: Long,
    )

    private val readFailures = java.util.concurrent.ConcurrentHashMap<ReadFailureKey, Long>()

    /** 失败指纹有效期：超时的指纹视为不存在，瞬时故障（短暂锁文件、IO 抖动）可自愈。 */
    private const val READ_FAILURE_TTL_MS = 60_000L

    private fun readFailureKey(file: File): ReadFailureKey = ReadFailureKey(file.absolutePath, file.length(), file.lastModified())

    private fun markReadFailure(file: File) {
        // 只在读取失败这条罕见路径上写：条目数按失败过的包计，超过上限整体清空
        // 即可，不必做 LRU。
        if (readFailures.size >= 16) readFailures.clear()
        readFailures[readFailureKey(file)] = System.currentTimeMillis()
    }

    private fun clearReadFailure(file: File) {
        readFailures.remove(readFailureKey(file))
    }

    private fun hadReadFailure(file: File): Boolean {
        val markedAt = readFailures[readFailureKey(file)] ?: return false
        if (System.currentTimeMillis() - markedAt > READ_FAILURE_TTL_MS) {
            // 过期即摘除：否则一次瞬时失败会永久压住这个包——调用方若按
            // unavailableReason 短路，就再没有成功的读取来清掉指纹了。
            readFailures.remove(readFailureKey(file))
            return false
        }
        return true
    }

    /**
     * 现在能不能读这个压缩包。
     *
     * tar 系要靠容器里的 tar，容器没就绪时 [list] 只能返回空列表——那与「包确实是空的」
     * 在界面上长得一模一样。调用方先用这个判断，不可读就提示「暂时无法读取」而不是「没有条目」。
     * 损坏/截断/超限的包同样走这里：最近一次列举失败会留有指纹（见 [readFailures]）。
     *
     * @return null 表示可读；否则是可直接展示的原因。
     */
    fun unavailableReason(
        file: File,
        env: LinuxEnv?,
        kind: Kind? = null,
    ): String? {
        // 拆成按格式各自判断的小函数（OCR lint）：单个 when 里混排多行/单行分支时，
        // 括号与空行规则互相拉扯，容易改出语法错误；这里按 kind 分派，分支各自收敛。
        return when (resolveKind(file, kind)) {
            Kind.TAR, Kind.TAR_GZ -> tarUnavailableReason(file, env)
            Kind.UNKNOWN -> "不支持的压缩包格式"
            Kind.GZ -> "单个 gzip 文件不支持按目录浏览"
            else -> zipUnavailableReason(file)
        }
    }

    /** tar 系不可读的原因；null 表示可读。 */
    private fun tarUnavailableReason(
        file: File,
        env: LinuxEnv?,
    ): String? =
        when {
            // 先判文件还在不在（OCR low #834）：tar 分支原来只要容器就绪就直接报可读，
            // 列目录时会走到失败的 tar -tvf 再返回空列表，界面表现成「包是空的」。
            !file.isFile -> "压缩包文件不存在"

            env == null -> "运行环境尚未就绪，暂时无法读取该压缩包"

            hadReadFailure(file) -> "压缩包读取失败，可能已损坏或格式不支持"

            else -> null
        }

    /** zip 系不可读的原因；null 表示可读。 */
    private fun zipUnavailableReason(file: File): String? =
        when {
            !file.isFile -> "压缩包文件不存在"
            hadReadFailure(file) -> "压缩包读取失败，可能已损坏或格式不支持"
            else -> null
        }

    /**
     * 列出某个目录层级下的直接条目。
     *
     * [dirPath] 是包内路径，空串表示根。只返回这一层的直接子项：中间目录由调用方
     * 通过"存在性"补齐（zip 里常有 `a/b/c.txt` 而没有 `a/` 与 `a/b/` 条目）。
     */
    fun list(
        file: File,
        dirPath: String,
        env: LinuxEnv?,
        kind: Kind? = null,
    ): List<Entry> =
        when (resolveKind(file, kind)) {
            Kind.ZIP -> listZip(file, dirPath)
            Kind.TAR, Kind.TAR_GZ -> if (env == null) emptyList() else listTar(file, dirPath, env)
            else -> emptyList()
        }

    /**
     * 读取包内某个文件的文本内容。
     *
     * [maxBytes] 是硬上限：压缩包里可能躺着几百 MB 的日志，读进内存会把进程拖死。
     * 超过上限返回 null，由调用方提示"文件过大"。
     */
    fun readText(
        file: File,
        path: String,
        env: LinuxEnv?,
        maxBytes: Long = 2L * 1024 * 1024,
        kind: Kind? = null,
    ): String? =
        when (resolveKind(file, kind)) {
            Kind.ZIP -> readZipText(file, path, maxBytes)
            Kind.TAR, Kind.TAR_GZ -> if (env == null) null else readTarText(file, path, env, maxBytes)
            else -> null
        }

    // ------------------------------------------------------------------ zip

    /**
     * 条目的修改时间。
     *
     * `ZipEntry.getTime()` 在没有时间戳时返回 -1（流式生成的包很常见），
     * 直接交给 UI 会渲染成 1969-12-31。这里退回压缩包自身的修改时间。
     */
    internal fun entryTime(
        raw: Long,
        archive: File,
    ): Long = raw.takeIf { it > 0 } ?: archive.lastModified()

    private fun listZip(
        file: File,
        dirPath: String,
    ): List<Entry> {
        val base = normalizeDir(dirPath)
        return runCatching {
            ZipFile(file).use { zf ->
                // 能开包说明这次读取成功：清掉上次留下的失败指纹，否则修复过的包
                // （或被复用的同 key 临时文件）会一直报「读取失败」。
                clearReadFailure(file)
                val seenDirs = LinkedHashMap<String, Entry>()
                val out = ArrayList<Entry>()
                val entries = zf.entries()
                while (entries.hasMoreElements()) {
                    val e = entries.nextElement()
                    // 与成员路径用同一种形式：`zip -r x.zip .` 生成的条目带 ./ 前缀，
                    // 不剥掉的话根层会合成一个假的「.」目录，把真实顶层条目藏进去。
                    val full = TarListing.normalizePath(e.name)
                    if (base.isNotEmpty() && !full.startsWith(base)) continue
                    var rest = full.removePrefix(base)
                    if (rest.isEmpty()) continue
                    // 只看这一层：遇到斜杠就说明还在更深一层，交给"隐式目录"处理
                    val slash = rest.indexOf('/')
                    if (slash >= 0) {
                        val dirName = rest.substring(0, slash)
                        // "." 也要跳过（OCR #915）：条目名形如 `x/./a.txt` 时
                        // normalizePath 只剥开头，dirName 会算出 "."，根层就会多出
                        // 一个假目录把真实条目藏进去。
                        if (dirName.isEmpty() || dirName == ".") continue
                        if (!seenDirs.containsKey(dirName)) {
                            seenDirs[dirName] =
                                Entry(
                                    path = base + dirName,
                                    name = dirName,
                                    isDir = true,
                                    size = 0,
                                    compressedSize = 0,
                                    modifiedAt = entryTime(e.time, file),
                                )
                        }
                    } else {
                        if (e.isDirectory) {
                            if (!seenDirs.containsKey(rest)) {
                                seenDirs[rest] =
                                    Entry(
                                        path = base + rest,
                                        name = rest,
                                        isDir = true,
                                        size = 0,
                                        compressedSize = 0,
                                        modifiedAt = entryTime(e.time, file),
                                    )
                            }
                        } else {
                            out +=
                                Entry(
                                    path = base + rest,
                                    name = rest,
                                    isDir = false,
                                    size = e.size,
                                    compressedSize = e.compressedSize,
                                    modifiedAt = entryTime(e.time, file),
                                )
                        }
                    }
                }
                // 目录在前、同类按名字排，和文件页的排序口径一致
                (seenDirs.values + out).sortedWith(
                    compareBy({ !it.isDir }, { it.name.lowercase() }),
                )
            }
        }.getOrElse {
            // 区分「读不出来」与「包真的是空的」：失败留下指纹，unavailableReason
            // 据此让界面提示「读取失败」而不是「没有条目」。
            markReadFailure(file)
            emptyList()
        }
    }

    internal fun readZipText(
        file: File,
        path: String,
        maxBytes: Long,
    ): String? =
        try {
            ZipFile(file).use { zf ->
                // 能开包就说明压缩包本身可读（成员缺失/超上限与包损坏无关）：
                // 清掉旧失败指纹，否则 stale 的指纹会让 unavailableReason 一直报「读取失败」。
                clearReadFailure(file)
                val e = findEntry(zf, path) ?: return null
                if (e.size > maxBytes) return null
                zf.getInputStream(e).use { input ->
                    // 按字节计上限：原来数的是字符数，UTF-8 中文一个字符占三字节，
                    // 实际读进内存的量是上限的三倍。
                    val out = java.io.ByteArrayOutputStream()
                    val buf = ByteArray(8192)
                    var total = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        total += n
                        if (total > maxBytes) return null
                        out.write(buf, 0, n)
                    }
                    out.toByteArray().toString(Charsets.UTF_8)
                }
            }
        } catch (e: IOException) {
            // 包本身打不开（损坏/截断）：与 listZip 同口径记指纹，让
            // unavailableReason 报「读取失败」而不是继续当可读包。
            // 成员缺失/超上限的 null 在上面按定向 return 抛出，不落到这里。
            AppLog.w("ArchiveKit", "读取压缩包失败：${file.name}（${e.message}）")
            markReadFailure(file)
            null
        }

    /** 包内定位成员：按列表剥掉 `./` 的形式找不到时，退回带前缀的字面名再试一遍。 */
    private fun findEntry(
        zf: ZipFile,
        path: String,
    ): java.util.zip.ZipEntry? = zf.getEntry(path) ?: zf.getEntry("./$path")

    // ------------------------------------------------------------------ tar

    /**
     * 同一个压缩包的完整成员表缓存。
     *
     * 进出子目录只是换个前缀筛选，不需要重新 `tar -tvf` 一遍。大包每层都全量扫描
     * 会把导航拖得很慢，所以按「路径 + 长度 + 修改时间」缓存解析结果。
     */
    private data class TarCacheKey(
        val path: String,
        val length: Long,
        val modified: Long,
    )

    // accessOrder=true（OCR #823）：插入序 FIFO 会让热包被冷包挤掉，改 LRU。
    private val tarCache = LinkedHashMap<TarCacheKey, List<TarListing.Member>>(16, 0.75f, true)

    /** 缓存上限：压缩包可能很大，只留最近几个包的成员表。 */
    private const val TAR_CACHE_MAX = 4

    /** tar -tvf 输出上限：约 16MB 详细列表，足够几十万条目；超出按无法浏览。 */
    private const val TAR_LISTING_MAX_BYTES = 16 * 1024 * 1024

    /**
     * 在途任务表：key → 占位任务，赢家执行完成后回填并摘除。
     *
     * 之前探测在锁内、`tar -tvf` 与解析在锁外，两个线程同时浏览同一个大包会各起
     * 一遍子进程、各解析几十万行（成员对象也各分配一份），与这块缓存的本意相悖。
     * 注册必须先于执行：若任务先在公共池上起跑再注册，并发方照样各跑一遍，
     * 落败任务还会与赢家并发写缓存。
     */
    private val inFlight = java.util.concurrent.ConcurrentHashMap<TarCacheKey, CompletableFuture<List<TarListing.Member>?>>()

    private fun tarMembers(
        file: File,
        env: LinuxEnv,
    ): List<TarListing.Member>? {
        val key = TarCacheKey(file.absolutePath, file.length(), file.lastModified())
        // 缓存快路径：纯命中时不开任务、不排队，一次锁内查找直接返回。
        synchronized(tarCache) {
            tarCache[key]?.let { return it }
        }
        // 先注册占位任务，再让 putIfAbsent 的赢家执行；赢家就在当前线程同步跑
        // （本就马上要阻塞在 get 上），不派给 commonPool——阻塞型子进程调用
        // 不该占住其他代码也在用的共享池。
        val task = CompletableFuture<List<TarListing.Member>?>()
        val winner = inFlight.putIfAbsent(key, task) == null
        if (winner) {
            return try {
                val members =
                    try {
                        loadTarMembers(file, env, key)
                    } catch (t: Throwable) {
                        // 执行方异常退出必须放行等待者，否则它们会永远卡在 get() 上。
                        task.completeExceptionally(t)
                        throw t
                    }
                task.complete(members)
                members
            } finally {
                inFlight.remove(key, task)
            }
        }
        // 输家等先来者的同一份结果；被中断或先来者异常退出时按「列不出来」处理。
        val shared = inFlight[key]
        if (shared != null) {
            return try {
                shared.get()
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                null
            } catch (e: Exception) {
                // 先来者异常退出（磁盘/容器故障）：这里按「列不出来」处理，但留下根因，
                // 否则列表变空时无法判断是包真的空还是并发任务挂了。
                AppLog.w("ArchiveKit", "等待并发列举失败：${file.name}（${e.message}）")
                null
            }
        }
        // 输家来晚了：赢家已跑完并摘掉 key。成员表大概率已进缓存，
        // loadTarMembers 开头会先复查；取不到再自己完整跑一遍。
        return loadTarMembers(file, env, key)
    }

    /**
     * 真正执行 `tar -tvf` 并解析成员表；失败（进程出错、输出超限）返回 null，
     * 且不写缓存。成功/失败分别清写 [readFailures] 指纹，供 unavailableReason
     * 区分「读不出来」与「包是空的」。
     */
    private fun loadTarMembers(
        file: File,
        env: LinuxEnv,
        key: TarCacheKey,
    ): List<TarListing.Member>? {
        // 拿到执行权后再查一次缓存：注册与执行的交接空档里，先到的任务可能已经回填。
        synchronized(tarCache) {
            tarCache[key]?.let { return it }
        }
        // -tvf 而不是 -tf：只有详细列表才带大小与修改时间，否则列表全是 0 B 与 1970。
        // 限长读回（OCR #823）：默认 Int.MAX_VALUE 会把超大包的整份详细列表
        // 读进内存再缓存 4 份，浏览一个大 tar 就能 OOM。截断的列表不完整，
        // 按「无法浏览」处理而不是缓存半张成员表。
        val raw =
            runCatching {
                val result = env.exec(listOf("tar", "-tvf", file.absolutePath), maxOutputBytes = TAR_LISTING_MAX_BYTES)
                // 必须用 lambda 内的定向返回：runCatching 的 block 是 inline 的，
                // 裸 return 会非本地退出本函数，绕过下面的失败指纹——最常见的
                // 「进程退出非零」（损坏的包）就会不打指纹，unavailableReason
                // 照旧报可读、界面表现成「包是空的」。
                if (!result.ok) return@runCatching null
                if (result.output.toByteArray(Charsets.UTF_8).size >= TAR_LISTING_MAX_BYTES) return@runCatching null
                result.output
            }.getOrNull()
        if (raw == null) {
            markReadFailure(file)
            return null
        }
        clearReadFailure(file)
        val members = raw.split('\n').mapNotNull { TarListing.parseLine(it) }
        synchronized(tarCache) {
            if (tarCache.size >= TAR_CACHE_MAX) {
                tarCache.remove(tarCache.keys.first())
            }
            tarCache[key] = members
        }
        return members
    }

    private fun listTar(
        file: File,
        dirPath: String,
        env: LinuxEnv,
    ): List<Entry> {
        val members = tarMembers(file, env) ?: return emptyList()
        val base = normalizeDir(dirPath)
        val dirs = LinkedHashMap<String, Entry>()
        val out = ArrayList<Entry>()
        for (m in members) {
            if (base.isNotEmpty() && !m.path.startsWith(base)) continue
            val rest = m.path.removePrefix(base)
            if (rest.isEmpty()) continue
            val slash = rest.indexOf('/')
            if (slash >= 0) {
                val dirName = rest.substring(0, slash)
                // 与 zip 侧一致："." 不是真实目录（OCR #915）。
                if (dirName.isNotEmpty() && dirName != "." && !dirs.containsKey(dirName)) {
                    // 中间目录：tar 里不一定有对应条目，先按占位建，遇到真条目再覆盖。
                    // 时间退回包自身的修改时间（与 zip 隐式目录及真实 tar 目录的
                    // 口径一致）：0L 会被渲染成 1970-01-01，与「无时间戳」无从区分。
                    dirs[dirName] =
                        Entry(
                            path = base + dirName,
                            name = dirName,
                            isDir = true,
                            size = 0,
                            compressedSize = 0,
                            modifiedAt = file.lastModified(),
                        )
                }
            } else if (m.isDir) {
                dirs[rest] =
                    Entry(
                        path = m.path,
                        name = rest,
                        isDir = true,
                        size = 0,
                        compressedSize = 0,
                        modifiedAt = m.modifiedAt.takeIf { it > 0 } ?: file.lastModified(),
                    )
            } else {
                out +=
                    Entry(
                        path = m.path,
                        name = rest,
                        isDir = false,
                        size = m.size,
                        // tar 本身不压缩，压缩后大小与原始一致。
                        compressedSize = m.size,
                        modifiedAt = m.modifiedAt.takeIf { it > 0 } ?: file.lastModified(),
                    )
            }
        }
        return (dirs.values + out).sortedWith(compareBy({ !it.isDir }, { it.name.lowercase() }))
    }

    private fun readTarText(
        file: File,
        path: String,
        env: LinuxEnv,
        maxBytes: Long,
    ): String? =
        runCatching {
            // 成员名与列表用同一种形式：列表已剥掉 ./，这里也要剥，否则点击后读不出内容。
            val member =
                TarListing.normalizePath(path).takeIf { isSafeMember(it) } ?: return null
            // 输出上限要在这里就交给 exec：等它把整个成员读成字符串再判断，
            // 一个几百 MB 的成员已经把内存吃掉了。
            val limit = (maxBytes + 1).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            var result = env.exec(listOf("tar", "-xOf", file.absolutePath, member), maxOutputBytes = limit)
            if (!result.ok) {
                // busybox 原样输出成员名（OCR #823）：C 转义还原可能把字面
                // 反斜杠名弄坏。用列表里保留的原始名回退重试一次。
                val raw =
                    tarMembers(file, env)
                        ?.firstOrNull { it.path == member }
                        ?.rawPath
                        ?.takeIf { it != member && isSafeMember(it) }
                if (raw != null) {
                    result = env.exec(listOf("tar", "-xOf", file.absolutePath, raw), maxOutputBytes = limit)
                }
                if (!result.ok) return null
            }
            // 按字节判上限，不是字符数：UTF-8 中文一个字符占三字节，
            // 用 output.length 比较会让实际内存占用达到上限的三倍。
            if (result.output
                    .toByteArray(Charsets.UTF_8)
                    .size
                    .toLong() > maxBytes
            ) {
                return null
            }
            result.output
        }.getOrNull()

    /**
     * 成员名能否直接交给 tar。
     *
     * 以 `-` 开头会被 tar 当成选项（例如 `--checkpoint-action=exec=…` 这类可以直接
     * 执行命令）；换行能让一个名字在输出/日志里伪装成两行。这两种都拒绝。
     */
    internal fun isSafeMember(path: String): Boolean =
        path.isNotEmpty() && !path.startsWith("-") && !path.contains('\n') && !path.contains('\r') &&
            // tar 把成员参数当 glob（OCR #823）：名字含 * ? [ 可能匹配到别的
            // 成员，readTarText 会显示错误文件的内容。容器 tar 未必支持
            // --no-wildcards，直接在守卫侧拒绝元字符。
            path.none { it == '*' || it == '?' || it == '[' }

    private fun normalizeDir(path: String): String {
        // 与成员路径用同一种形式：TarListing 已剥掉开头的 ./，这里也必须剥，
        // 否则从带 ./ 前缀的包进入子目录后 base 与成员路径对不上，逐层导航全部失效。
        val clean = TarListing.normalizePath(path)
        if (clean.isEmpty()) return ""
        return if (clean.endsWith("/")) clean else "$clean/"
    }
}
