package com.coda.mobileui.workspace

import android.os.Bundle
import android.util.JsonReader
import android.util.JsonToken
import android.util.JsonWriter
import com.coda.mobileui.core.AppLog
import com.coda.mobileui.core.Workspaces
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

/** 一个标签页：种类固定，状态由各页面自行给出。 */
data class WorkspaceTab(
    val id: String,
    val kind: String,
    var state: JSONObject,
    /**
     * 预览标签：单点文件打开时用。
     *
     * 预览标签不占位：再点别的文件时在原位置换成新文件，标签栏不会被一堆
     * 临时文件塞满；在编辑器里改动或点保存后转成常驻（[preview] 置回 false）。
     */
    var preview: Boolean = false,
)

/** 标签页集合的落点与读写。 */
object WorkspaceTabs {
    const val OVERVIEW = "overview"
    const val FILES = "files"
    const val GIT = "git"
    const val TERMINAL = "terminal"

    /** 文件编辑器：与文件列表是两种页面，打开文件开一个新标签。 */
    const val EDITOR = "editor"

    private const val VERSION = 1

    fun newId(): String =
        UUID
            .randomUUID()
            .toString()
            .replace("-", "")
            .take(10)

    fun label(kind: String): String =
        when (kind) {
            FILES -> "文件"
            GIT -> "Git"
            TERMINAL -> "终端"
            EDITOR -> "编辑器"
            else -> "概览"
        }

    /** 标签上显示的名字：编辑器显示文件名，其余用页面名。 */
    fun labelOf(tab: WorkspaceTab): String =
        if (tab.kind == EDITOR) {
            // OCR low #574：ifEmpty 链式回退，去掉临时变量与多余分支。
            tab.state
                .optString("name")
                .ifEmpty { tab.state.optString("path").substringAfterLast('/') }
                .ifEmpty { label(EDITOR) }
        } else {
            label(tab.kind)
        }

    /**
     * 读回上次的标签页集合与当前标签；没有记录时返回空集合。
     *
     * **阻塞 I/O，不要在主线程调用**（#572）：正常路径 readText、异常路径还会 renameTo。
     * 调用方应与 [save] 一样放到后台线程，冷启动时先渲染空壳再回填。
     */
    fun load(root: File): Pair<MutableList<WorkspaceTab>, String?> =
        try {
            loadForRestore(root)
        } catch (_: Exception) {
            mutableListOf<WorkspaceTab>() to null
        }

    /** 主机要区分暂时读不到与确实没有标签；前者不能打开写盘闸门。 */
    internal fun loadForRestore(root: File): Pair<MutableList<WorkspaceTab>, String?> {
        val file = Workspaces.stateFile(root)
        if (!file.isFile) return mutableListOf<WorkspaceTab>() to null
        return try {
            val saved = JSONObject(file.readText())
            // 磁盘版本比本构建新：按旧语义解析后下一次 save 会用旧格式覆盖新格式，
            // 造成不可逆丢失。留证后直接返回空集合，不解析也不覆盖（#569）。
            if (saved.optInt("version", VERSION) > VERSION) {
                AppLog.w("WorkspaceTabs", "标签状态版本 ${saved.optInt("version")} 高于本构建 $VERSION，已留证并跳过")
                // 留证文件必须唯一（OCR low #828）：固定名会被下一次坏文件覆盖，
                // 反而丢掉「当时那份」的现场。
                val renamed =
                    runCatching {
                        file.renameTo(File(file.parentFile, file.name + ".bad." + System.currentTimeMillis()))
                    }.getOrDefault(false)
                if (!renamed) AppLog.w("WorkspaceTabs", "新版本状态文件留证失败，后续 save 可能覆盖新格式数据")
                return mutableListOf<WorkspaceTab>() to null
            }
            decode(root, saved)
        } catch (e: JSONException) {
            // 内容损坏（多半是上次写入被中断，留下半个 JSON）。
            // 把坏文件改名留证，不要让它挡住后续写入，也别悄悄删掉。
            AppLog.w("WorkspaceTabs", "标签状态已损坏：${e.message}")
            runCatching { file.renameTo(File(file.parentFile, file.name + ".bad." + System.currentTimeMillis())) }
            mutableListOf<WorkspaceTab>() to null
        } catch (e: Exception) {
            // 读取失败（存储抖动/权限等）：文件可能还是好的，保留原文件下次再试，
            // 不改名留证（OCR high）——只有解析损坏才动原文件。
            AppLog.w("WorkspaceTabs", "读取标签状态失败：${e.javaClass.simpleName}: ${e.message}")
            throw e
        }
    }

    /** 目录整体复制后，记录中的绝对路径仍指向原工作区，不能在新根下打开。 */
    internal fun decode(
        root: File,
        saved: JSONObject,
    ): Pair<MutableList<WorkspaceTab>, String?> {
        if (saved.optString("root") != root.absolutePath) {
            AppLog.w("WorkspaceTabs", "标签记录与当前工作区目录不匹配，已跳过")
            return mutableListOf<WorkspaceTab>() to null
        }
        val array = saved.optJSONArray("tabs") ?: JSONArray()
        val tabs = mutableListOf<WorkspaceTab>()
        // OCR low #570：重复 id 会让按 id 查找/关闭产生歧义，加载时去重（保留首个）。
        val seenIds = HashSet<String>()
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val id = item.optString("id")
            val kind = item.optString("kind")
            if (id.isEmpty() || kind.isEmpty() || !seenIds.add(id)) continue
            tabs += WorkspaceTab(id, kind, item.optJSONObject("state") ?: JSONObject(), item.optBoolean("preview"))
        }
        // active 必须落在去重后的 tabs 里（OCR medium）：磁盘上的 active 可能指向
        // 已被丢弃（id/kind 为空或重复）或压根不存在的条目，直接返回会让调用方按 id
        // 取下标拿到 -1，选中标签与内容错位。
        val active = saved.optString("active").takeIf { id -> tabs.any { it.id == id } }
        return tabs to active
    }

    /** 磁盘与实例快照共用同一份标签描述；编辑器正文不进 workspace.json。 */
    internal fun encode(
        root: File,
        tabs: List<WorkspaceTab>,
        active: String?,
    ): JSONObject {
        val array = JSONArray()
        for (tab in tabs) {
            // 逐条兜底：整批一次性序列化时，任意一个 tab 的 state 含不可序列化的值
            // 就会让其余标签一起写不进去，故障影响被放大（#571）。
            val entry =
                runCatching {
                    // put(String, Object) 按引用存嵌套 JSONObject，只校验顶层数值：
                    // state 深处的不可序列化值到这里不抛，要到外层 toString 才炸，
                    // 逐条兜底形同虚设（OCR #821）。先强制序列化一遍再入 payload。
                    val stateJson = JSONObject(tab.state.toString())
                    JSONObject()
                        .put("id", tab.id)
                        .put("kind", tab.kind)
                        .put("state", stateJson)
                        .put("preview", tab.preview)
                }.getOrElse { e ->
                    AppLog.w("WorkspaceTabs", "标签 ${tab.id} 序列化失败，本次跳过：${e.message}")
                    // 保留标签本身，只丢掉它的 state，总比整批丢失强。
                    JSONObject().put("id", tab.id).put("kind", tab.kind).put("preview", tab.preview)
                }
            array.put(entry)
        }
        val payload =
            JSONObject()
                .put("version", VERSION)
                .put("root", root.absolutePath)
                .put("tabs", array)
        if (active != null) payload.put("active", active)
        return payload
    }

    // 主线程只保留当前宿主的令牌（不引用 Activity）。旧实例即使最后才 onPause 也不能重新领票。
    private val owners = mutableMapOf<File, Owner>()

    internal fun claim(root: File): Owner = Owner(root).also { owners[root] = it }

    internal class Owner(
        private val root: File,
    ) {
        val isCurrent: Boolean get() = owners[root] === this

        fun release() {
            if (isCurrent) owners.remove(root)
        }

        fun enqueueSave(
            executor: Executor,
            tabs: List<WorkspaceTab>,
            active: String?,
        ) {
            if (!isCurrent) return
            // 同一宿主至多排队一份待写快照。切代后仍允许 drain 已提交的末次写入，直到新宿主提交。
            val pending =
                synchronized(pendingWrites) {
                    val previous = pendingWrites[root]
                    val write = { save(root, tabs, active) }
                    if (previous?.owner === this) {
                        previous.write = write
                        return
                    }
                    Pending(this, write).also { pendingWrites[root] = it }
                }
            try {
                executor.execute {
                    synchronized(writeLock) {
                        val write =
                            synchronized(pendingWrites) {
                                if (pendingWrites.remove(root, pending)) pending.write else null
                            }
                        write?.invoke()
                    }
                }
            } catch (_: RejectedExecutionException) {
                synchronized(pendingWrites) { pendingWrites.remove(root, pending) }
            }
        }
    }

    private class Pending(
        val owner: Owner,
        var write: () -> Unit,
    )

    private val pendingWrites = mutableMapOf<File, Pending>()
    private val writeLock = Any()

    /** 写回落盘；失败不抛出，标签页状态丢失不应影响正在进行的操作。 */
    fun save(
        root: File,
        tabs: List<WorkspaceTab>,
        active: String?,
    ) {
        val payload = encode(root, tabs, active)
        // 先写临时文件再原子改名。
        //
        // 原来直接 writeText 覆盖：写到一半被杀进程（切后台被回收、存储满），
        // 留下的就是半个 JSON，下次 load 解析失败当成「没有记录」，
        // 所有标签静默消失。改名是原子操作，要么旧内容要么新内容。
        try {
            Workspaces.ensureState(root)
            val target = Workspaces.stateFile(root)
            val text = payload.toString(2)
            // OCR medium：save 会从多个后台触发点并发进来，固定 .tmp 名会让两个线程
            // 互相覆盖临时内容、写出交错的半份 JSON。临时名带唯一后缀，各自写各自的。
            var temp: File? = null
            try {
                temp = File.createTempFile(target.name, ".tmp", target.parentFile)
                temp.writeText(text)
                // minSdk 26，renameTo 对已存在目标具备 POSIX 原子替换语义。
                if (!temp.renameTo(target)) {
                    // rename 失败时不退回覆盖写：覆盖写不是原子操作，写到一半被杀进程
                    // 会留下半个 JSON，反而破坏上面的原子改名保证。放弃本次写入并留痕。
                    AppLog.w("WorkspaceTabs", "rename 到目标失败，本次放弃写入以保持原子性")
                }
            } finally {
                // 成功时 temp 已改名成 target，删的是不存在文件（delete 返回 false，
                // 无副作用）；rename 失败时把临时文件删掉，不留 .tmp 残留。
                temp?.delete()
            }
        } catch (e: Exception) {
            // 空 catch 会让「标签全没了」变成没有任何线索的静默故障（#571）。
            // 捕 Exception 而不是 Throwable：OOM/StackOverflowError 不该被吞掉（OCR high）。
            AppLog.w("WorkspaceTabs", "保存标签状态失败：${e.javaClass.simpleName}: ${e.message}")
        }
    }
}

/**
 * 仅供系统实例恢复。每代使用独立随机索引，不在公开工作区、缓存或云备份里存正文。
 * 流式读写避免同时展开多个大正文的转义副本；不用跨 Android 版本不稳定的 Parcel 格式。
 */
internal class WorkspaceRecovery(
    private val directory: File,
) {
    private companion object {
        const val VERSION = 1
        const val MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000
    }

    private fun file(index: String): File {
        require(UUID.fromString(index).toString() == index)
        return File(directory, "$index.json")
    }

    fun write(
        index: String,
        snapshot: Bundle,
        taskId: Int,
    ) {
        check(directory.isDirectory || directory.mkdirs())
        val target = file(index)
        val temp = File.createTempFile("draft-", ".tmp", directory)
        try {
            temp.outputStream().use { stream ->
                val writer = JsonWriter(stream.bufferedWriter())
                writer
                    .beginObject()
                    .name("version")
                    .value(VERSION.toLong())
                    .name("task")
                    .value(taskId.toLong())
                    .name("snapshot")
                writer.writeState(snapshot)
                writer.endObject()
                writer.flush()
                stream.fd.sync()
            }
            check(temp.renameTo(target))
        } finally {
            temp.delete()
        }
    }

    fun read(index: String): Bundle =
        JsonReader(file(index).bufferedReader()).use { reader ->
            reader.readHeader()
            val result = reader.readState()
            reader.endObject()
            require(reader.peek() == JsonToken.END_DOCUMENT)
            result
        }

    // 旧快照没有 task，仍可正常恢复。清理时只需读文件头，不展开草稿正文。
    private fun JsonReader.readHeader(): Int? {
        beginObject()
        require(nextName() == "version" && nextInt() == VERSION)
        val name = nextName()
        if (name == "snapshot") return null
        require(name == "task")
        val owner = nextInt()
        require(nextName() == "snapshot")
        return owner
    }

    @Suppress("DEPRECATION")
    private fun JsonWriter.writeState(state: Bundle) {
        beginObject()
        for (key in state.keySet()) {
            val item = state.get(key) ?: continue
            name(key)
            when (item) {
                is String -> value(item)
                is Boolean -> value(item)
                is Int -> value(item.toLong())
                is Long -> value(item)
                is Bundle -> writeState(item)
                else -> error("未知草稿字段")
            }
        }
        endObject()
    }

    private fun JsonReader.readState(draft: Boolean = false): Bundle {
        val result = Bundle()
        beginObject()
        while (hasNext()) {
            val key = nextName()
            when (peek()) {
                JsonToken.STRING -> {
                    result.putString(key, nextString())
                }

                JsonToken.BOOLEAN -> {
                    result.putBoolean(key, nextBoolean())
                }

                JsonToken.NUMBER -> {
                    if (key == "revision") result.putLong(key, nextLong()) else result.putInt(key, nextInt())
                }

                JsonToken.BEGIN_OBJECT -> {
                    require(!draft && key.startsWith("draft:"))
                    result.putBundle(key, readState(draft = true))
                }

                else -> {
                    error("草稿字段已损坏")
                }
            }
        }
        endObject()
        require(result.getString(if (draft) "text" else "tabs") != null)
        return result
    }

    fun delete(index: String) {
        file(index).delete()
    }

    /** 单个新实例没有索引，不代表其他任务已消失。仅清理过期临时件和已知任务被移除的世代。 */
    fun prune(
        keep: String?,
        liveTasks: () -> Set<Int>,
    ) {
        val cutoff = System.currentTimeMillis() - MAX_AGE_MS
        val tasks by lazy { runCatching(liveTasks).getOrNull() }
        for (file in directory.listFiles().orEmpty()) {
            if (file.name == "$keep.json" || file.lastModified() >= cutoff) continue
            if (file.name.startsWith("draft-") && file.extension == "tmp") {
                file.delete()
                continue
            }
            if (file.extension != "json") continue
            val owner = runCatching { JsonReader(file.bufferedReader()).use { it.readHeader() } }.getOrNull() ?: continue
            val live = tasks ?: continue
            if (owner >= 0 && live.isNotEmpty() && owner !in live) file.delete()
        }
    }
}
