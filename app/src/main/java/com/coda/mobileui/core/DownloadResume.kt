package com.coda.mobileui.core

import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.UUID

/**
 * Range 能力探测与响应判定（#730）。
 *
 * 服务端「支持续传」这件事不能靠猜：有的镜像接受 Range 头却回 200 全量，
 * 有的代理回 206 但起点根本不是请求的位置。照着拼会拼出损坏文件，
 * 而且最终 sha256 失败会被误记成镜像内容被改写。
 */
internal object ResumeProbe {
    enum class Kind {
        /** 206 且区间起点吻合：可以从断点接着写。 */
        RESUMED,

        /** 请求了 Range 却回 200：这个源不支持，全量重下。 */
        NOT_SUPPORTED,

        /** 206 但 Content-Range 缺失或起点不符：不可信，全量重下。 */
        UNTRUSTED,

        /** 416：断点已超出远端范围（远端变小了），作废重下。 */
        INVALID_RANGE,

        /** 其它非 2xx：交给 DownloadOutcome.ofHttp 分类，这里不下结论。 */
        HTTP_FAILURE,
    }

    /** `Accept-Ranges: bytes` 才算支持；`none` 与缺失都按不支持处理。 */
    fun acceptsRanges(header: String?): Boolean = header?.trim()?.equals("bytes", ignoreCase = true) == true

    /** 解析出的区间：[total] 为 0 表示服务端用 `*` 表示总长未知。[to] 为闭区间终点（OCR #819）。 */
    data class Range(
        val from: Long,
        val total: Long,
        val to: Long = from,
    )

    /**
     * 解析 `Content-Range: bytes <from>-<to>/<total|*>`。
     *
     * 任何不符格式的内容都返回 null，不做「尽力猜」——猜错的代价是拼出坏文件。
     */
    fun parseContentRange(header: String?): Range? {
        val s = header?.trim() ?: return null
        if (!s.startsWith("bytes ", ignoreCase = true)) return null
        val body = s.substring(6).trim()
        val slash = body.indexOf('/')
        if (slash <= 0) return null
        val span = body.substring(0, slash)
        val dash = span.indexOf('-')
        if (dash <= 0) return null
        val from = span.substring(0, dash).trim().toLongOrNull() ?: return null
        val to = span.substring(dash + 1).trim().toLongOrNull() ?: return null
        if (from < 0 || to < from) return null
        val totalText = body.substring(slash + 1).trim()
        val total = if (totalText == "*") 0L else (totalText.toLongOrNull() ?: return null)
        if (total < 0) return null
        // 总长已知时闭区间终点必须小于 total（最后一个合法字节下标是 total-1）；
        // 形如 `bytes 0-100/100` 的越界区间不可信，直接作废。
        if (total > 0 && (from >= total || to >= total)) return null
        return Range(from, total, to)
    }

    /** 按响应码与 Content-Range 判定这次续传请求的结果。 */
    fun ofResponse(
        code: Int,
        requestedFrom: Long,
        contentRange: String?,
    ): Kind =
        when {
            code == 206 -> {
                val r = parseContentRange(contentRange)
                if (r != null && r.from == requestedFrom) Kind.RESUMED else Kind.UNTRUSTED
            }

            code == 416 -> Kind.INVALID_RANGE
            code in 200..299 -> Kind.NOT_SUPPORTED
            else -> Kind.HTTP_FAILURE
        }
}

/**
 * 断点记录（sidecar）。
 *
 * 设计参考 Ghost-Downloader-3 的 `.ghd` 侧车文件（GPL-3.0，仅借鉴设计不复制代码）：
 * 状态与数据分开存，数据文件只追加字节，元信息单独一份 JSON，
 * 写入用临时文件加原子替换，半截 JSON 不会让下次续传读出错乱的断点。
 *
 * @param done 已确认落盘的字节数。磁盘实际字节可能比它多（写完还没更新记录就被杀），
 *   这种情况以磁盘为准，见 [check]。
 * @param etag 远端 ETag；与 [lastModified] 至少有一个才敢续传。
 */
internal data class ResumeState(
    val url: String,
    val done: Long,
    val total: Long,
    val etag: String?,
    val lastModified: String?,
) {
    enum class Verdict {
        RESUME,

        /** 字节已够，不必再连网。 */
        ALREADY_COMPLETE,

        /** 记录是 0 字节，等于没有断点。 */
        DISCARD_EMPTY,

        /** URL 变了（换镜像或换资产），旧字节不属于这次下载。 */
        DISCARD_URL,

        /** ETag/Last-Modified 变了：远端文件已改，拼接必然损坏。 */
        DISCARD_REMOTE_CHANGED,

        /** 两侧都没有校验标识，无法判断远端是否变过，不敢拼。 */
        DISCARD_NO_VALIDATOR,

        /** 磁盘字节比记录少：文件被截断或被清理过。 */
        DISCARD_FILE_MISMATCH,
    }

    fun encode(): String =
        JSONObject()
            .put("v", SCHEMA)
            .put("url", url)
            .put("done", done)
            .put("total", total)
            .put("etag", etag ?: JSONObject.NULL)
            .put("lastModified", lastModified ?: JSONObject.NULL)
            .toString()

    companion object {
        /**
         * 判断这份断点能不能用。
         *
         * 顺序有意如此：先排除「根本不属于这次下载」（URL/空记录），
         * 再排除「远端已变」，最后才看磁盘字节。反过来会把远端变更误报成文件不符，
         * 排查时看错方向。
         */
        fun check(
            state: ResumeState,
            url: String,
            fileBytes: Long,
            etag: String?,
            lastModified: String?,
        ): Verdict {
            if (state.url != url) return Verdict.DISCARD_URL
            if (state.done <= 0 && fileBytes <= 0) return Verdict.DISCARD_EMPTY
            // 必须存在「两侧都有」的同一类校验标识才能比对：只有 ETag 对上
            // Last-Modified 是比不了的，否则远端已变也会被放行拼出坏文件。
            val canCompareEtag = !state.etag.isNullOrBlank() && !etag.isNullOrBlank()
            val canCompareLastModified =
                !state.lastModified.isNullOrBlank() && !lastModified.isNullOrBlank()
            if (!canCompareEtag && !canCompareLastModified) return Verdict.DISCARD_NO_VALIDATOR
            if (canCompareEtag && state.etag != etag) return Verdict.DISCARD_REMOTE_CHANGED
            if (canCompareLastModified && state.lastModified != lastModified) {
                return Verdict.DISCARD_REMOTE_CHANGED
            }
            if (fileBytes < state.done) return Verdict.DISCARD_FILE_MISMATCH
            if (state.total > 0) {
                if (fileBytes == state.total) return Verdict.ALREADY_COMPLETE
                // 比总长还多说明文件被拼接污染或不属于这份负载，作废而不是当成已完成上线。
                if (fileBytes > state.total) return Verdict.DISCARD_FILE_MISMATCH
            }
            return Verdict.RESUME
        }

        /** sidecar 结构版本：字段语义变了要升，旧记录直接作废而不是猜。 */
        const val SCHEMA = 1

        fun decode(text: String?): ResumeState? {
            if (text.isNullOrBlank()) return null
            return runCatching {
                val o = JSONObject(text)
                if (o.optInt("v", 0) != SCHEMA) return null
                val url = o.optString("url")
                if (url.isEmpty()) return null
                val done = o.optLong("done", -1)
                val total = o.optLong("total", -1)
                if (done < 0 || total < 0) return null
                ResumeState(
                    url = url,
                    done = done,
                    total = total,
                    etag = optNullable(o, "etag"),
                    lastModified = optNullable(o, "lastModified"),
                )
            }.getOrNull()
        }

        /**
         * 取可空字符串。
         *
         * 不能直接用 optString：它对 JSONObject.NULL 会返回字面量 "null"，
         * 于是「没有 ETag」被读成「ETag 是字符串 null」，下次比对必然判远端已变，
         * 断点永远续不上。
         */
        private fun optNullable(
            o: JSONObject,
            key: String,
        ): String? {
            if (o.isNull(key)) return null
            return o.optString(key).takeIf { it.isNotEmpty() }
        }

        /**
         * 确定性临时文件名。
         *
         * 以前是 `<name>.<nanoTime>.part`，进程重启后根本找不到上次的半成品，
         * 等于每次启动都从 0 开始。改成按目标名取短哈希：同一目标恒定，
         * 不同目标不冲突，也不把 URL 里的字符带进文件名。
         */
        fun partNameFor(targetName: String): String {
            // 只取 basename 并挡掉 "."/".."：调用方若把服务端元数据（如
            // Content-Disposition）里的 `../` 或路径分隔符带进来，直接拼进
            // 文件名会让临时文件逃出下载目录。
            val base =
                File(targetName).name.takeIf { it.isNotEmpty() && it != "." && it != ".." }
                    ?: "download"
            val digest = MessageDigest.getInstance("SHA-256").digest(targetName.toByteArray())
            val tag = digest.take(4).joinToString("") { "%02x".format(it) }
            return "$base.$tag.part"
        }

        /** sidecar 落在临时文件旁边，名字由临时名派生。 */
        fun sidecarFor(part: File): File = File(part.parentFile, part.name + ".dlstate")

        /**
         * 侧车文件的唯一原子写实现（#847）。
         *
         * 单连接记录（[save]）与分块记录（[encodeChunks] 的文本）都走这里。以前分块路径
         * 在 `Downloader` 里自带一份「临时文件 → 改名 → 失败拷贝」，两处是同一套逻辑的
         * 两份拷贝，任何一侧改进（例如 fsync）都不会自动同步到另一侧。
         *
         * 写入顺序固定为：同目录唯一临时名 → 写入并 fsync 数据 → 改名替换 → fsync 父目录。
         * 直接覆盖写会在断电/被杀时留下半截 JSON，下次解析失败还算好，更坏的情况是恰好截在
         * 合法边界上，读出一个错误的 done。只 fsync 数据而不 fsync 目录，掉电后目录项可能
         * 仍指向旧记录，断点会悄悄回退。
         *
         * 改名失败时先退到 `ATOMIC_MOVE`，仍失败才保留旧记录并返回 false——任何一步都
         * **不会**就地截断旧记录。
         *
         * @return 侧车文件是否已是这次写入的内容。
         */
        fun saveText(
            sidecar: File,
            text: String,
        ): Boolean =
            runCatching {
                sidecar.parentFile?.mkdirs()
                // 每次写用唯一临时名：固定名会让同一任务的并发写者撞在一起，
                // 互相覆盖后 rename 出半截/混合的 sidecar。
                val tmp = tempFor(sidecar)
                try {
                    // 必须 fsync 后再改名（OCR #847）：writeText 只关流，数据可能还在
                    // page cache 里。掉电时目录项（改名）可能已落盘而数据块没有，
                    // sidecar 变成 0 字节或半截——正是这个原子替换要避免的损坏。
                    FileOutputStream(tmp).use { out ->
                        out.write(text.toByteArray(Charsets.UTF_8))
                        out.flush()
                        out.fd.sync()
                    }
                    // 目标已存在时某些文件系统不允许覆盖 rename（OCR #847）。
                    // 此时**不能**退回原地覆盖拷贝：copyTo(overwrite=true) 会一边读
                    // 一边把还合法的旧 sidecar 截断重写，中途失败（满盘、IO 错误、
                    // 进程被杀）就留下半截 JSON——截在合法边界上还能解出一个错误的
                    // done，续传从错的偏移开始，产出损坏文件。
                    //
                    // 退回 ATOMIC_MOVE 而不是直接放弃（OCR #847 medium）：File.renameTo
                    // 的覆盖行为由实现决定，而 ATOMIC_MOVE 明确允许覆盖且同样是原子替换，
                    // 失败时旧记录保持完好。只在它也不可用时才保留旧记录、报告这次没写成——
                    // save/saveText 的失败对调用方是非致命的（只记日志），下次写入或
                    // 重新下载都会自然恢复。
                    if (tmp.renameTo(sidecar) || moveAtomically(tmp, sidecar)) {
                        // 改名后 fsync 父目录（OCR #847）：上面 fsync 的是临时文件的数据块，
                        // 目录项（改名本身）还没落盘。掉电后目录项可能仍指向旧记录——
                        // sidecar 悄悄回退、断点丢失，只能整份重下。与
                        // EditorSavePolicy.writeAtomic 的 syncDir 同一口径：内容与目录项
                        // 都真正落盘才算写成。
                        syncDir(sidecar.parentFile)
                        true
                    } else {
                        AppLog.w(TAG, "侧车改名失败，保留旧记录不动 ${sidecar.name}")
                        false
                    }
                } finally {
                    // 唯一临时名若不清理，反复失败会堆积残留文件。
                    runCatching { tmp.delete() }
                }
            }.getOrElse {
                AppLog.w(TAG, "侧车写入失败 ${sidecar.name}：${it.javaClass.simpleName}: ${it.message}")
                false
            }

        /**
         * 本次写入专用的临时文件。
         *
         * 只靠 `nanoTime` 不够（OCR #847）：两次写入可能取到同一个值，于是两个写者
         * 往同一个临时文件里写，rename 出来是半新半旧的混合记录。续传开启时单连接与
         * 分块两条路径都从目标名派生同一个 part 名、因而共享同一个 sidecar，
         * 并发写者是真会发生的场景，后缀必须真的唯一。
         *
         * 抽成独立函数是为了让「同一次写入内唯一」这条不变量能被直接断言，
         * 不必靠并发时序碰运气。
         */
        internal fun tempFor(sidecar: File): File =
            File(
                sidecar.parentFile,
                sidecar.name + "." + System.nanoTime() + "-" + UUID.randomUUID() + ".tmp",
            )

        /**
         * 用 `ATOMIC_MOVE` 再试一次改名。
         *
         * `File.renameTo` 对「目标已存在」的处理交给底层实现，部分文件系统直接失败；
         * `ATOMIC_MOVE` 的语义是允许覆盖、且替换本身原子，正好补上这个缺口。
         * 失败时旧文件不受影响，因此这里可以直接放弃并让调用方保留旧记录。
         */
        private fun moveAtomically(
            tmp: File,
            target: File,
        ): Boolean =
            runCatching {
                java.nio.file.Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                )
                true
            }.onFailure {
                // 与写入失败同样留证（OCR #847）：ATOMIC_MOVE 不支持、权限、IO 错误
                // 是不同的现场问题，被吞成一句「改名失败」会让排查全靠猜。
                AppLog.w(TAG, "ATOMIC_MOVE 不可用 ${target.name}：${it.javaClass.simpleName}: ${it.message}")
            }.getOrDefault(false)

        /** fsync 目录，让改名产生的目录项也落盘；不支持或失败只放弃这层保证，不影响结果。 */
        private fun syncDir(dir: File?) {
            if (dir == null) return
            runCatching {
                java.nio.channels.FileChannel
                    .open(dir.toPath(), java.nio.file.StandardOpenOption.READ)
                    .use { it.force(true) }
            }
        }

        private const val TAG = "ResumeState"

        /**
         * 原子写入单连接断点。
         *
         * 落盘细节全部在 [saveText]，这里只负责把记录编码成文本。
         */
        fun save(
            sidecar: File,
            state: ResumeState,
        ): Boolean = saveText(sidecar, state.encode())

        fun load(sidecar: File): ResumeState? =
            runCatching { if (sidecar.isFile) decode(sidecar.readText()) else null }.getOrNull()

        /** 作废断点：数据与记录一起清，避免下次拿旧记录配新文件。 */
        fun discard(
            part: File,
            sidecar: File,
        ) {
            runCatching { part.delete() }
            runCatching { sidecar.delete() }
        }

        /**
         * 分块任务的断点（#731）。
         *
         * 与单连接断点分开存：分块的已完成量是「每块各自的进度」，不是一个连续前缀，
         * 用 [ResumeState.done] 那种单值表达不了。schema 升到 2，多出 chunks 数组。
         *
         * @param ranges 每块的闭区间，顺序与 [done] 一一对应。
         * @param done 每块已落盘字节数。
         */
        @JvmStatic
        fun encodeChunks(
            url: String,
            total: Long,
            etag: String?,
            lastModified: String?,
            ranges: List<ChunkPlan.Chunk>,
            done: List<Long>,
        ): String {
            val arr = org.json.JSONArray()
            ranges.forEach { c ->
                arr.put(
                    org.json.JSONObject()
                        .put("from", c.from)
                        .put("to", c.to)
                        .put("done", (done.getOrNull(c.index) ?: 0L).coerceIn(0, c.length)),
                )
            }
            return org.json.JSONObject()
                .put("v", CHUNK_SCHEMA)
                .put("url", url)
                .put("total", total)
                .put("etag", etag ?: org.json.JSONObject.NULL)
                .put("lastModified", lastModified ?: org.json.JSONObject.NULL)
                .put("chunks", arr)
                .toString()
        }

        /** 分块 sidecar 的结构版本。与单连接的 [SCHEMA] 互不兼容，读到不匹配就作废。 */
        const val CHUNK_SCHEMA = 2

        /** 解出来的分块断点。 */
        data class ChunkState(
            val url: String,
            val total: Long,
            val etag: String?,
            val lastModified: String?,
            val ranges: List<ChunkPlan.Chunk>,
            val done: List<Long>,
        )

        /**
         * 解析分块断点。
         *
         * 任何一项不合法就整份作废，不做部分采用：半套区间配半套进度会拼出坏文件，
         * 而重下一份的代价只是流量。
         */
        fun decodeChunks(text: String?): ChunkState? {
            if (text.isNullOrBlank()) return null
            return runCatching {
                val o = org.json.JSONObject(text)
                if (o.optInt("v", 0) != CHUNK_SCHEMA) return null
                val url = o.optString("url")
                if (url.isEmpty()) return null
                val total = o.optLong("total", -1)
                if (total <= 0) return null
                val arr = o.optJSONArray("chunks") ?: return null
                if (arr.length() == 0) return null
                val ranges = ArrayList<ChunkPlan.Chunk>(arr.length())
                val done = ArrayList<Long>(arr.length())
                var cursor = 0L
                for (i in 0 until arr.length()) {
                    val c = arr.getJSONObject(i)
                    val from = c.optLong("from", -1)
                    val to = c.optLong("to", -1)
                    val d = c.optLong("done", -1)
                    if (from < 0 || to < from || d < 0) return null
                    // 区间必须首尾相接且从 0 开始，否则这份记录描述的字节覆盖不完整。
                    if (from != cursor) return null
                    val len = to - from + 1
                    if (d > len) return null
                    ranges.add(ChunkPlan.Chunk(index = i, from = from, to = to))
                    done.add(d)
                    cursor = to + 1
                }
                if (cursor != total) return null
                ChunkState(
                    url = url,
                    total = total,
                    etag = if (o.isNull("etag")) null else o.optString("etag").takeIf { it.isNotEmpty() },
                    lastModified =
                        if (o.isNull("lastModified")) null else o.optString("lastModified").takeIf { it.isNotEmpty() },
                    ranges = ranges,
                    done = done,
                )
            }.getOrNull()
        }
    }
}