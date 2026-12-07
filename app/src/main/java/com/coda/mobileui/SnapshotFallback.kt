package com.coda.mobileui

/**
 * 设置页快照键的唯一来源（OCR #902）。
 *
 * 同一批键原来在 [SnapshotFallback] 与 SettingsData（snapshotKeyFor / hasSnapshot /
 * cachedProviders / cachedAssets / cachedHooks / prewarm）里各写一遍字面量，两边
 * 一致只是巧合：任何一次改名都会让「落下的空快照」与「查的键」对不上，页面继续
 * 停在加载态——正是 [SnapshotFallback] 的 KDoc 警告的那种白落。
 * 现在两边都从这里取，编译期就不可能漂移。
 */
internal object SnapshotKeys {
    const val PROVIDERS = "providers"
    const val AUTOMATIONS = "automations"
    const val SYSPROMPTS = "sysprompts"
    const val HOOKS = "hooks"

    /**
     * 皮肤库（#922）：PetSkins.all() 要 listFiles + 逐文件 stat/readText/JSON 解析，
     * 宠物与 Coda Bot 的几个设置页都读它，必须先在后台读好再渲染。
     */
    const val PETS = "pets"

    /** 资产页：按种类分键。 */
    fun assets(kind: String): String = "assets:$kind"

    /** 钩子页：按工作区路径分键。 */
    fun hooks(workspacePath: String): String = "$HOOKS:$workspacePath"
}

/** `hooks:` 前缀，供 `startsWith` 判断使用。 */
internal const val SNAPSHOT_HOOKS_PREFIX = "hooks:"

/**
 * 预热失败时该落哪一份空快照（#751）。
 *
 * `SettingsData.prewarm` 的 KDoc 承诺「读取异常一律收进日志并落一份空结果」，
 * 但实现只打了日志。持续失败时（provider_config.json 损坏、HooksCore.discover 抛异常）
 * `hasSnapshot` 永远为 false，于是
 * ensureSnapshot → prewarm → onDone → renderPage → ensureSnapshot
 * 成了没有退避的后台 IO/渲染死循环，页面却一直停在「正在读取」，还持续耗电。
 *
 * 键必须与 [SettingsData.hasSnapshot] 查的完全一致，否则落了也白落。
 */
internal object SnapshotFallback {
    /**
     * 最近一次各键的失败原因（OCR medium）。
     *
     * 非 hooks 键的空快照与「真的没配置」不可区分：provider_config.json 损坏时
     * 页面显示「0 个供应商」，用户以为配置丢了、在坏文件上重建配置。
     * 页面构建器查这里，非空就先渲染一行错误说明。进程内存即可：
     * 重启后 prewarm 会重跑，失败会再记。
     */
    private val reasons = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** 该键最近一次预热失败的原因；null 表示没有失败记录。 */
    fun reasonFor(key: String): String? = reasons[key]

    /** 预热成功后清掉失败记录，避免错误行一直挂着。 */
    fun clearReason(key: String) {
        reasons.remove(key)
    }

    /**
     * 只记录失败原因，不构造空快照（OCR r7 low）。
     *
     * 部分读取成功的键（如 providers 损坏时返回部分列表）要保留部分数据，
     * 只挂错误行；借 emptyFor 的副作用记原因容易被后续重构误接返回值，
     * 把部分列表整个换成空的。
     */
    fun recordReason(
        key: String,
        reason: String,
    ) {
        reasons[key] = reason
    }

    /** 返回「键 → 空值」；未知键或无从构造键时返回 null。 */
    fun emptyFor(
        key: String,
        workspacePath: String?,
        reason: String = "读取失败",
    ): Pair<String, Any>? {
        reasons[key] = reason
        return emptyValueFor(key, workspacePath, reason)
    }

    private fun emptyValueFor(
        key: String,
        workspacePath: String?,
        reason: String,
    ): Pair<String, Any>? =
        when {
            key == SnapshotKeys.PROVIDERS -> {
                SnapshotKeys.PROVIDERS to emptyList<Any>()
            }

            key.startsWith("assets:") -> {
                val kind =
                    runCatching {
                        com.coda.mobileui.core.AgentAssets.Kind
                            .valueOf(key.removePrefix("assets:"))
                    }.getOrNull()
                // 键必须与 hasSnapshot / cachedAssets 用的一致，否则落了也没人读
                kind?.let { SnapshotKeys.assets(it.name) to emptyList<Any>() }
            }

            key == SnapshotKeys.AUTOMATIONS -> {
                SnapshotKeys.AUTOMATIONS to emptyList<Any>()
            }

            // 皮肤库读失败：落一份空列表，让宠物设置页显示「不可用」而不是永远停在加载态。
            key == SnapshotKeys.PETS -> {
                SnapshotKeys.PETS to emptyList<com.coda.mobileui.core.PetSkin>()
            }

            key == SnapshotKeys.SYSPROMPTS -> {
                SnapshotKeys.SYSPROMPTS to emptyMap<String, String>()
            }

            key.startsWith(SNAPSHOT_HOOKS_PREFIX) -> {
                key to emptyHooks(key.removePrefix(SNAPSHOT_HOOKS_PREFIX), reason)
            }

            key == SnapshotKeys.HOOKS -> {
                workspacePath?.let { SnapshotKeys.hooks(it) to emptyHooks(it, reason) }
            }

            else -> {
                null
            }
        }

    /**
     * hooks 的空快照。
     *
     * 用真实类型的空实例而不是空列表：页面构建器会按 HooksCore.Snapshot 取字段，
     * 塞错类型会在渲染时抛 ClassCastException，把一个「加载失败」变成崩溃。
     * 失败原因放进 errors，页面能显示出来而不是假装「没有钩子」。
     */
    private fun emptyHooks(
        workspacePath: String,
        reason: String,
    ): Any =
        com.coda.mobileui.core.HooksCore.Snapshot(
            workspacePath = workspacePath,
            projectSources = emptyList(),
            userSource = null,
            runtimeRoot =
                com.coda.mobileui.core.HooksCore
                    .RuntimeRoot(false, 0L, 0L),
            entries = emptyList(),
            userEntries = emptyList(),
            bundleDigest = null,
            errors = listOf(reason),
        )
}
