package com.coda.mobileui

/**
 * `SettingsStore` 的固定键内存快照（OCR #898）。
 *
 * 只负责把「键 → 值」放在内存里并提供带默认值的类型化读取，不碰磁盘；
 * 持久化由 `SettingsStore` 的 setter 负责写回 `SharedPreferences`。
 *
 * 抽成纯逻辑是为了能在 JVM 单测里覆盖默认值、类型回退等分支，不依赖 Android 运行时。
 * 用并发容器：读多写少，且读可能发生在主线程、写可能来自设置页回调等不同线程。
 */
internal class SettingsMemoryCache(
    initial: Map<String, *> = emptyMap<String, Any?>(),
) {
    private val values = java.util.concurrent.ConcurrentHashMap<String, Any>()

    init {
        initial.forEach { (key, value) ->
            if (value != null) values[key] = value
        }
    }

    fun getString(
        key: String,
        def: String,
    ): String = values[key] as? String ?: def

    fun getBoolean(
        key: String,
        def: Boolean,
    ): Boolean = values[key] as? Boolean ?: def

    fun getInt(
        key: String,
        def: Int,
    ): Int = values[key] as? Int ?: def

    /** 快照里是否显式存过这个键（区分「用户显式覆盖」与「跟随默认」）。 */
    fun contains(key: String): Boolean = values.containsKey(key)

    fun put(
        key: String,
        value: Any,
    ) {
        values[key] = value
    }
}
