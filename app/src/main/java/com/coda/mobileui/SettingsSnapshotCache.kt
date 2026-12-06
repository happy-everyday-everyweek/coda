package com.coda.mobileui

/**
 * 设置页数据的读缓存（#615）。
 *
 * providers / providersOfKind / agentAssetsPage / automations / hooks 这几个页面构建器
 * 原来在 currentPage() 里同步读磁盘（provider_config.json、资产目录、tasks-index.sqlite、
 * 钩子文件），存储慢时直接卡在渲染路径上。
 *
 * 这里把「读」与「用」分开：页面构建器只读快照，真正的 IO 由调用方在后台预热。
 * 快照缺失时构建器仍能画出加载态，不会阻塞、也不会抛异常中断整页。
 *
 * 缓存本身是纯逻辑（键 → 值 + 时间戳），不碰 Android，可以直接单测。
 */
internal class SettingsSnapshotCache(
    private val ttlMs: Long = DEFAULT_TTL_MS,
) {
    /**
     * 必须是并发容器（#750）：put 来自 Bg 工作线程（SettingsData.prewarm），
     * get/invalidatePrefix 在主线程（页面构建、保存后作废）。
     * 普通 HashMap 跨线程读写会丢写、发布半构造状态，甚至在扩容时损坏表——
     * 丢一次 put 就让页面永远停在加载态，还会配合预热重试变成死循环。
     */
    private val entries = java.util.concurrent.ConcurrentHashMap<String, Entry>()

    /**
     * 缓存条目。
     *
     * 必须是**身份相等**的普通类，不能用 `Pair`（OCR #889）：ConcurrentHashMap 的
     * `remove(key, value)` 既按引用也按 equals 匹配，而 `Pair` 是 data class 的结构相等。
     * 后台线程重新写入一份「同一毫秒 + 相等快照」的新条目时，清扫路径会把这个刚写入的
     * 新条目一并删掉，页面退回加载态——正是本缓存要避免的故障。普通类没有重写
     * equals，remove 只会命中同一个实例。
     */
    private class Entry(
        val at: Long,
        val value: Any,
    )

    /** 取一份仍然新鲜的快照；缺失或过期返回 null。 */
    @Suppress("UNCHECKED_CAST")
    fun <T> get(
        key: String,
        now: Long,
    ): T? {
        val entry = entries[key] ?: return null
        // 过期即驱逐（OCR medium）：键不全是静态的（如 hooks:$workspacePath），
        // 只返回 null 会把过期快照连同其整块对象图永久留在无上限的缓存里。
        // Entry 是身份相等的普通类，remove(key, entry) 只会删掉读到的这一个实例，
        // 与并发 put 写入的新条目互不误伤（OCR #889）。
        if (now - entry.at > ttlMs) {
            entries.remove(key, entry)
            return null
        }
        return entry.value as T?
    }

    fun put(
        key: String,
        value: Any,
        now: Long,
    ) {
        entries[key] = Entry(now, value)
        // 兜底清扫（OCR 复核）：get 上的过期驱逐只在键仍被读时生效，
        // 键不再被读（例如换过的 hooks:$workspacePath）过期条目就永远留着。
        // put 都在 Bg 线程执行（SettingsData.prewarm），正好在这里做清扫，
        // 不占渲染路径；超过上限时只清「已过期」的最旧条目——未过期的
        // 快照删了会让页面退回加载态，绝不能被这条路径误删。
        // remove(key, value) 只会命中同一个 Entry 实例（身份相等），
        // 与并发的 put/invalidate 互不误伤（OCR #889）。
        if (entries.size > MAX_ENTRIES) {
            entries.entries
                .asSequence()
                .filter { now - it.value.at > ttlMs }
                .sortedBy { it.value.at }
                .take(entries.size - MAX_ENTRIES)
                .forEach { entries.remove(it.key, it.value) }
        }
    }

    /** 写操作后作废：下一次渲染会重新预热，而不是继续用旧数据。 */
    fun invalidate(key: String) {
        entries.remove(key)
    }

    /** 整类作废（例如供应商增删改后，providers 与 providers_kind 都要重读）。 */
    fun invalidatePrefix(prefix: String) {
        entries.keys.filter { it.startsWith(prefix) }.forEach { entries.remove(it) }
    }

    fun clear() {
        entries.clear()
    }

    companion object {
        /**
         * 快照有效期。
         *
         * 设置页的写操作都会显式 invalidate，TTL 只是兜底：
         * 内核或别的入口在背后改了文件时，最多这么久就会重读。
         */
        const val DEFAULT_TTL_MS = 5_000L

        /**
         * 兜底清扫的软上限（OCR 复核）。
         *
         * 正常使用远到不了这个量级（键是几个固定页 + hooks:$workspacePath 一键一工作区），
         * 只在键持续增长且不再被读时触发：清的是已过期条目，未过期数据不受影响。
         */
        const val MAX_ENTRIES = 64
    }
}
