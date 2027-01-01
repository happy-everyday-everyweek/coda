package com.coda.mobileui.core

import org.json.JSONArray

/**
 * 备份分类（#732）。
 *
 * 之前 export 没有任何选择参数，固定打包全部内容：整个 shared_prefs、供应商三件套、
 * 整个 filesDir（含数百 MB 的 Linux rootfs）、databases、no_backup、两份提示词。
 * 结果是只想备份设置也要等几分钟，想把配置分享给别人又无法剔除 API Key 与 OAuth 凭据。
 *
 * 这里把「条目属于哪一类」抽成纯判定，导出与导入两侧共用同一份规则：
 * 导出按勾选过滤，导入按包内实际存在的分类恢复，未包含的分类保持原样不动。
 * manifest 里的 `categories` / `partial` 只是导出侧留下的说明，导入从不读取（#867）。
 *
 * @param key 写进 manifest 的稳定标识（仅供参考：导入按条目名判定，不读这个字段）。
 * @param sensitive 含凭据（API Key / OAuth token），分享前应提示用户剔除。
 * @param bulky 体积大、耗时长，勾选前给出预期。
 */
enum class BackupCategory(
    val key: String,
    val title: String,
    val sensitive: Boolean = false,
    val bulky: Boolean = false,
) {
    /** 界面与核心设置：全部 SharedPreferences 和含 MCP 凭据的 CLI 配置。 */
    PREFS("prefs", "界面与核心设置", sensitive = true),

    /** 模型供应商：config + meta + ASR 三件套绑为一组，不拆散。 */
    PROVIDERS("providers", "模型供应商", sensitive = true),

    /** 用户级与工作区级提示词。 */
    PROMPTS("prompts", "提示词"),

    /** filesDir 下除 Linux 根文件系统外的用户文件。 */
    USER_FILES("user_files", "用户文件", bulky = true),

    /** Linux 根文件系统：终端装过的包、网关凭据、代理配置都在里面。 */
    ROOTFS("rootfs", "Linux 环境", sensitive = true, bulky = true),

    /** 应用数据库。 */
    DATABASES("databases", "数据库"),

    /** no_backup 私有持久区，部分凭据放在这里。 */
    NO_BACKUP("no_backup", "凭据与缓存区", sensitive = true),
    ;

    /** 这个分类在包内对应的固定条目名（目录型分类为空）。 */
    val entriesInPackage: Set<String>
        get() =
            when (this) {
                PROVIDERS -> PROVIDER_ENTRIES
                PROMPTS -> PROMPT_ENTRIES
                else -> EMPTY_ENTRIES
            }

    companion object {
        // 包格式词汇集中在这里（OCR #918）：导出侧 DataBackup 原先各自重抄一份字面量，
        // 任何一次改名都会让「导出写 A、分类判 B」静默错位——包里的条目不再属于
        // 任何分类，导入时被 shouldRestore 丢掉，分类计数也跟着错。
        // 目录前缀与目录名同样只在这里定义：导出拼条目名、导入拆恢复根（destinationFor）、
        // of() 判分类，三处必须认同一份字符串。
        const val PREFS_PREFIX = "prefs/"
        const val FILES_PREFIX = "files/"
        const val PROMPTS_PREFIX = "prompts/"
        const val DATABASES_DIR = "databases"
        const val NO_BACKUP_DIR = "no-backup"
        const val DATABASES_PREFIX = "$DATABASES_DIR/"
        const val NO_BACKUP_PREFIX = "$NO_BACKUP_DIR/"

        // 仅供系统恢复活跃的工作台实例，不是凭据或缓存；目录里的临时件也包含完整正文。
        internal const val WORKSPACE_RECOVERY_DIR = "workspace-recovery"
        private const val WORKSPACE_RECOVERY_PATH = "$NO_BACKUP_PREFIX$WORKSPACE_RECOVERY_DIR"

        internal fun isWorkspaceRecovery(name: String): Boolean =
            name == WORKSPACE_RECOVERY_PATH || name.startsWith("$WORKSPACE_RECOVERY_PATH/")

        /** Linux rootfs 在包内的路径前缀；它落在 `files/` 之下，判定时必须先于 USER_FILES。 */
        const val ROOTFS_PREFIX = "${FILES_PREFIX}linux/"

        const val ENTRY_MANIFEST = "manifest.json"
        const val ENTRY_SYMLINKS = "symlinks.txt"
        const val ENTRY_FILE_MODES = "file-modes.txt"
        const val ENTRY_CLI_CONFIG = "zcode-cli-config.json"
        internal const val CLI_CONFIG_ALIAS = "$FILES_PREFIX${PhoneControl.CONFIG_PATH}"
        const val ENTRY_PROVIDER_CONFIG = "provider_config.json"
        const val ENTRY_PROVIDER_META = "coda-provider-meta.json"
        const val ENTRY_ASR_PROVIDERS = "coda-asr-providers.json"
        const val ENTRY_GLOBAL_PROMPT = "${PROMPTS_PREFIX}global-AGENTS.md"
        const val ENTRY_WORKSPACE_PROMPT = "${PROMPTS_PREFIX}workspace-AGENTS.md"

        // OCR #819：of() 每个 zip 条目/文件都要查一次，恢复与统计可达几十万次；
        // 计算属性每次访问都新建 setOf 纯属分配浪费。常量集合提升到 companion。
        internal val PROVIDER_ENTRIES = setOf(ENTRY_PROVIDER_CONFIG, ENTRY_PROVIDER_META, ENTRY_ASR_PROVIDERS)
        internal val PROMPT_ENTRIES = setOf(ENTRY_GLOBAL_PROMPT, ENTRY_WORKSPACE_PROMPT)
        private val EMPTY_ENTRIES = emptySet<String>()

        // 旧包会在 files/ 下重复收录专属条目，甚至收录含明文密钥的派生配置。
        // 只接受独立的 provider / prompt 条目；Bot 启动时会用所选模型重新生成 TOML。
        private const val CONFIG_DIR = "${FILES_PREFIX}zcode-data/.zcode/v2/"
        private const val BOT_CONFIG_DIR = "${FILES_PREFIX}coda-bot-kernel/config/"
        private val PRIVATE_ALIASES = PROVIDER_ENTRIES.map { CONFIG_DIR + it } + listOf(
            // MCP / OAuth 共享凭据及其隐藏临时件、损坏备份都不属于用户文件。
            "${CONFIG_DIR}credentials.json",
            "${CONFIG_DIR}.credentials.json",
            "${BOT_CONFIG_DIR}model_config.toml",
            // 包含手机控制的 Authorization 和用户自己的 MCP 配置。旧包的 files/ 副本不能
            // 反过来把用户文件包升级成设置包；只认敏感分类的专属条目，不收临时件和损坏备份。
            CLI_CONFIG_ALIAS,
            "${FILES_PREFIX}home/.zcode/AGENTS.md",
            "${FILES_PREFIX}workspace/AGENTS.md",
        )

        // 内核原子写入时在同目录生成 .<原文件名>.<随机后缀>.tmp，内容仍是明文。
        private val PRIVATE_CONFIG_TEMPS = listOf(CLI_CONFIG_ALIAS, CONFIG_DIR + ENTRY_PROVIDER_CONFIG).map { path ->
            val hidden = "${path.substringBeforeLast('/')}/.${path.substringAfterLast('/')}"
            Regex("""${Regex.escape(hidden)}\.[^/]+\.tmp""")
        } + listOf(CLI_CONFIG_ALIAS.substringBeforeLast('/') + "/", CONFIG_DIR, BOT_CONFIG_DIR).map { dir ->
            // ArchiveDirectory.writeAtomically 的临时文件不含原文件名，只排除敏感配置目录下的直接子文件。
            Regex("""${Regex.escape(dir)}\.coda-[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}\.tmp""")
        }

        internal fun isPrivateAlias(name: String): Boolean =
            PRIVATE_ALIASES.any { alias ->
                // 原子写临时文件、损坏原件备份也可能含有同样的密钥。
                name.startsWith(alias) && (name.length == alias.length || name[alias.length] == '.')
            } || (name.endsWith(".tmp") && PRIVATE_CONFIG_TEMPS.any { it.matches(name) })

        /** 默认全选：保持现有全量备份行为不变。 */
        val DEFAULT: Set<BackupCategory> = entries.toSet()

        /** 必须始终写入的元数据条目，不受勾选影响。 */
        internal val ALWAYS = setOf(ENTRY_MANIFEST, ENTRY_SYMLINKS, ENTRY_FILE_MODES)

        /**
         * 条目属于哪个分类；元数据与未知条目返回 null。
         *
         * rootfs 要先判：它也落在 `files/` 下，先判 USER_FILES 会把整个 Linux 环境
         * 混进「用户文件」，勾选时无法单独剔除。
         */
        fun of(entryName: String): BackupCategory? =
            when {
                entryName.isEmpty() || entryName in ALWAYS -> null
                entryName.startsWith(PREFS_PREFIX) || entryName == ENTRY_CLI_CONFIG -> PREFS
                entryName in PROVIDERS.entriesInPackage -> PROVIDERS
                entryName.startsWith(PROMPTS_PREFIX) -> PROMPTS
                entryName.startsWith(ROOTFS_PREFIX) -> ROOTFS
                entryName.startsWith(FILES_PREFIX) -> if (isPrivateAlias(entryName)) null else USER_FILES
                entryName.startsWith(DATABASES_PREFIX) -> DATABASES
                entryName.startsWith(NO_BACKUP_PREFIX) -> if (isWorkspaceRecovery(entryName)) null else NO_BACKUP
                else -> null
            }

        /** 导出侧：这个条目该不该写进包。元数据无条件写。 */
        fun shouldExport(
            entryName: String,
            selected: Set<BackupCategory>,
        ): Boolean {
            if (entryName in ALWAYS) return true
            val cat = of(entryName) ?: return false
            return cat in selected
        }

        /**
         * 导入侧：这个条目该不该恢复。
         *
         * [inPackage] 是包内**实际存在**的分类，不是用户勾选。部分包里不存在的分类
         * 一律不动——绝不能因为「读不到内容」就写一份空数据覆盖本机配置。
         */
        fun shouldRestore(
            entryName: String,
            inPackage: Set<BackupCategory>,
        ): Boolean {
            if (entryName in ALWAYS) return true
            val cat = of(entryName) ?: return false
            return cat in inPackage
        }

        /**
         * 过滤清单条目：只保留指向已导出路径的那些。
         *
         * 部分包若把未导出路径留在 symlinks.txt / file-modes.txt 里，恢复时会出现
         * 悬空链接或对不存在的文件 chmod。目录级条目按前缀匹配——清单里记的可能是
         * `files/linux/rootfs/bin`，而导出集合里是其下的具体文件。
         */
        fun filterManifest(
            entries: List<String>,
            exported: Set<String>,
        ): List<String> =
            entries.filter { e ->
                // 精确命中先短路；前缀只构造一次——清单条目数与导出集合相乘，
                // 原来每次 startsWith 比较都要新建一个 "$e/" 字符串。
                if (e in exported) return@filter true
                val prefix = "$e/"
                exported.any { it.startsWith(prefix) }
            }

        /**
         * 写进 manifest 的分类清单。
         *
         * 这个字段与 `partial` 一样**仅供参考**（#867）：导入流程从不读取它们，
         * 恢复范围始终由包内实际存在的条目决定（见 [shouldRestore] 与
         * `DataBackup.importPackage`）。不要在这里补一个解析函数就以为导入会用它。
         */
        fun toJson(selected: Set<BackupCategory>): JSONArray {
            val arr = JSONArray()
            // 按枚举声明序输出，保证同一组勾选产生同一份 JSON，便于比对。
            entries.filter { it in selected }.forEach { arr.put(it.key) }
            return arr
        }

        /**
         * 是不是部分包。
         *
         * 只用于导出侧写 manifest 的 `partial` 标记（**仅供参考**，导入不读）；
         * 导入确认界面显示的是包内实际分类，与这个声明无关。
         */
        fun isPartial(selected: Set<BackupCategory>): Boolean = selected.size != entries.size
    }
}
