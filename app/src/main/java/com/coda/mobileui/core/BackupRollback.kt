package com.coda.mobileui.core

import android.content.Context
import org.json.JSONObject
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

/**
 * 导入前的回滚点（#1107）。
 *
 * `importPackage` 边解压边覆盖：中途失败（磁盘满、权限、条目损坏）时本机数据
 * 已经写了一半，而 `shared_prefs`、`databases`、`rootfs` 被写坏一半是无法自愈的。
 * 原先唯一的处理是「失败也重启应用以恢复一致状态」——那其实是承认回不来。
 *
 * ## 做法
 *
 * 导入前把**将要被覆盖的分类**按普通备份包的格式写一份到 `noBackupFilesDir`，
 * 失败时再把它导回去。用同一套包格式而不是另建机制：回滚本身就是一次导入，
 * 校验、路径防护、上限全部复用，不存在「回滚路径比导入路径更宽松」的缺口。
 *
 * ## 约束（issue 明确要求）
 *
 * - 回滚点会占双倍存储，**必须在界面上说清**；
 * - 仅回滚点放不下时跳过并告知；连导入本身都放不下则必须在写入前中止；
 * - 不写进包格式：`SCHEMA` 不变，回滚点是纯运行时机制；
 * - 导入成功后删除，失败恢复后也删除（留着只会在下次导入前被覆盖）。
 */
internal object BackupRollback {
    /**
     * 回滚点所在目录（`noBackupFilesDir/backup-rollback`）。
     *
     * 单独一层目录而不是直接放在 noBackupFilesDir 根下：导出侧要按目录名
     * 整体跳过它，散着放就得逐文件判断，漏一个就会把回滚包打进备份里。
     */
    const val DIR_NAME = "backup-rollback"

    /** 回滚点文件名：固定名字，一次只保留最新一份。 */
    private const val FILE_NAME = "rollback-point.zip"

    /**
     * 随包记录的元信息（分类、时间）。
     *
     * 不是装饰：[recoverPending] 靠它判断回滚点是否完整、覆盖了哪几类。
     * 包在、元信息读不出时按「残局」处理——保留文件但不自动恢复。
     */
    private const val META_NAME = "rollback-point.json"
    private const val WORKSPACE_ROOT = "workspaceRoot"
    private const val VALIDATED_PHONE_PAIRING = "validatedPhonePairing"
    private const val BOUNDED_TEXT = "boundedText"
    private const val VALIDATED_PROVIDERS = "validatedProviders"
    private const val VALIDATED_PROVIDERS_VERSION = "validatedProvidersVersion"
    private const val CURRENT_VALIDATED_PROVIDERS_VERSION = 1
    private const val LINK_POLICY_VERSION = "linkPolicyVersion"
    private const val CURRENT_LINK_POLICY_VERSION = 1

    /**
     * 回滚点体积上限。
     *
     * issue 建议 2GB。超过就跳过：为了一次可能成功的导入先占掉 2GB，
     * 在本来就可能「磁盘满」的场景里只会让导入更容易失败。
     */
    const val MAX_BYTES = 2L * 1024 * 1024 * 1024

    /** 建点结果。每种都要能直接展示给用户，不能只说「跳过」。 */
    sealed interface Outcome {
        /** 已建好，[categories] 是它覆盖的分类。 */
        data class Created(
            val categories: Set<BackupCategory>,
            val bytes: Long,
        ) : Outcome

        /**
         * 没有建点。仅 [SkipCause.OTHER] 允许继续导入。
         *
         * [reason] 必须能解释「为什么没有」以及「失败后不能回滚」——
         * 用户需要在按下确认前就知道这一点。
         *
         * [cause] 是给调用方做控制流判断用的类型化原因：不能靠匹配 [reason]
         * 的文案——文案改一个字，调用方就会从「中止导入」悄悄退化成「照常继续」。
         */
        data class Skipped(
            val reason: String,
            val cause: SkipCause = SkipCause.OTHER,
        ) : Outcome
    }

    /** [Outcome.Skipped] 的类型化原因；只有需要调用方区别对待的才单列。 */
    enum class SkipCause {
        /** 存在上一次未消费的回滚点：必须先重启完成自动恢复，本次不能再导入。 */
        PENDING_POINT,

        /** 即使不建回滚点也放不下导入数据，必须中止。 */
        IMPORT_SPACE,

        /** 其他原因（回滚点体积超限、写入失败等）：可以继续，只是不能自动回滚。 */
        OTHER,
    }

    internal fun importSpaceProblem(ctx: Context, bytes: Long): String? {
        val free = runCatching { ctx.noBackupFilesDir.usableSpace }.getOrDefault(0L)
        return if (bytes > free) {
            "可用空间 ${DataBackup.formatBytes(free)} 不足导入所需 ${DataBackup.formatBytes(bytes)}"
        } else {
            null
        }
    }

    private fun rollbackDir(ctx: Context): File = File(ctx.noBackupFilesDir, DIR_NAME)

    // 只在升级遇到需要人工恢复的旧点时切换槽位。保留原来的 zip、元信息和删除清单，
    // 不拆开搬运、不复制大文件。新旧槽都在禁止导入、导出的目录内。
    private fun activeDir(ctx: Context): File = File(rollbackDir(ctx), "active")

    private fun pointDir(ctx: Context): File = activeDir(ctx).takeIf { Files.isDirectory(it.toPath(), NOFOLLOW_LINKS) } ?: rollbackDir(ctx)

    private fun pointFile(ctx: Context): File = File(pointDir(ctx), FILE_NAME)

    private fun metaFile(ctx: Context): File = File(pointDir(ctx), META_NAME)

    private fun journalFile(ctx: Context): File = File(pointDir(ctx), "rollback-created.bin")

    // 工作区可以在应用私有目录外。只接受本机建点时固定的真实目录，不从导入包、
    // 删除清单或已被导入覆盖的设置取目标。父目录换成链接后必须拒绝，不能跟到另一工作区。
    private fun checkedWorkspacePrompt(
        ctx: Context,
        root: File,
    ): File {
        check(root.isAbsolute && root.canonicalFile == root && Files.isDirectory(root.toPath(), NOFOLLOW_LINKS)) {
            "回滚工作区目录已改变"
        }
        check(!root.toPath().startsWith(rollbackDir(ctx).canonicalFile.toPath())) { "工作区不能位于回滚点目录" }
        return AgentPrompt.workspaceFile(root).also {
            check(!Files.isSymbolicLink(it.toPath())) { "工作区提示词是符号链接" }
        }
    }

    /** 只在实际写入或清理工作区提示词时读取。旧点缺少目标时不得猜测当前工作区。 */
    fun workspacePrompt(ctx: Context): File {
        val root = JSONObject(metaFile(ctx).readText()).getString(WORKSPACE_ROOT)
        return checkedWorkspacePrompt(ctx, File(root))
    }

    /** 仅普通导入记账，回滚包自身的写入绝不能再记入日志。 */
    @Synchronized
    fun openJournal(ctx: Context): DataOutputStream? =
        if (isPendingRetryable(ctx)) DataOutputStream(FileOutputStream(journalFile(ctx), true)) else null

    /**
     * 导入前建点：把 [willRestore] 里的分类打成回滚包。
     *
     * 只打包**包里确实存在**的分类。未包含的分类导入时本来就不动，
     * 把它们也打进回滚点纯属浪费空间，还会在回滚时把它们一并覆盖回去。
     *
     * 调用方必须放后台线程：这里会遍历 rootfs。
     */
    @Synchronized
    fun create(
        ctx: Context,
        willRestore: Set<BackupCategory>,
        // 本次要导入的包**解压后**的声明总量，用于可用空间闸：只按「本机将要被
        // 覆盖的内容」算会漏掉「把一个大包导到一个小环境上」——那种情况下
        // 回滚点还没建完，导入自己就已经把磁盘写满了。传 0 表示未知（保守取 0，
        // 仍保留「两倍当前体积」那道闸）。
        importBytes: Long = 0L,
        onProgress: DataBackup.ProgressListener = DataBackup.NO_PROGRESS,
    ): Outcome {
        BackupTransaction.checkActive()
        if (willRestore.isEmpty()) return Outcome.Skipped("包里没有可恢复的分类")
        // 上一次导入留下一个尚未消费、且可重试的回滚点（启动回滚失败时我们故意保留它）：
        // 再建新点会把它整个覆盖掉，而它对应的才是真正的导入前状态；被覆盖后
        // 万一本次又失败，回滚只会退回到「上一次的半截状态」，真正的前状态就没了。
        // 这里直接跳过建点，让用户先重启完成恢复。
        when (val state = pointState(ctx)) {
            PointState.Pending -> {
                return Outcome.Skipped(
                    "存在上次未完成导入的回滚点，请先重启应用完成自动恢复；本次导入失败将无法自动回滚",
                    cause = SkipCause.PENDING_POINT,
                )
            }

            // 新导入可能早于首次核心启动。不能把需要人工恢复的旧点当作残局覆盖掉。
            is PointState.Manual -> {
                if (!preserveLegacy(ctx, state)) {
                    return Outcome.Skipped("无法建立独立回滚目录；已保留旧点，本次导入失败将无法自动回滚")
                }
            }

            PointState.Incomplete -> {
                AppLog.w(TAG, "回滚点残局（元信息不可读），清理后继续建点")
                runCatching { pointFile(ctx).delete() }
                runCatching { metaFile(ctx).delete() }
            }

            PointState.Committed, PointState.None -> {
                Unit
            }
        }
        importSpaceProblem(ctx, importBytes)?.let { return Outcome.Skipped(it, SkipCause.IMPORT_SPACE) }
        // 先按分类估算体积，超上限就不必真的写一遍再删。
        //
        // 估算失败必须**跳过建点**（fail-closed）：把异常吞成空表会让 estimated 变成 0，
        // 同时绕过下面两道闸——MAX_BYTES 上限与可用空间检查——于是回滚包在毫无
        // 体积约束的情况下写出，可能超过 2GB 策略并把磁盘写满，正好是这个特性要防的
        // ENOSPC 场景。读不出体积时宁可没有回滚点，也不能无界地写。
        val (sizes, totals) =
            runCatching { DataBackup.scanTotals(ctx, willRestore) }.getOrElse {
                AppLog.w(TAG, "分类体积读取失败，跳过建点：${it.message}")
                return Outcome.Skipped("无法估算回滚点体积；本次导入失败将无法自动回滚")
            }
        val estimated = willRestore.sumOf { sizes[it] ?: 0L }
        if (estimated > MAX_BYTES) {
            return Outcome.Skipped(
                "预计 ${DataBackup.formatBytes(estimated)}，超过回滚点上限 " +
                    "${DataBackup.formatBytes(MAX_BYTES)}；本次导入失败将无法自动回滚",
            )
        }
        // 估算之外还要看真实可用空间：估算只看要备份的内容，没算上同时存在
        // 的旧回滚点与导入本身要解压出来的量。留一倍余量，宁可不建点也不要在
        // 写回滚点的途中把磁盘写满——那正好是导入最容易失败的时刻。
        //
        // 读不出可用空间时按 0 处理并**跳过建点**：这类检查必须 fail-closed。
        // 旧写法 `free in 1 until …` 把 0 排除在下界外，等于「读不出就当空间够」，
        // 恰好把这道检查要防的磁盘满场景放了过去。
        val free = runCatching { ctx.noBackupFilesDir.usableSpace }.getOrDefault(0L)
        // 两笔账都要算：回滚点自身占 estimated（留一倍余量取 2×），
        // 导入解压本身还要 importBytes——后者可能是前者的很多倍（大包覆盖小环境）。
        // 两者取和的保守上界，宁可不建点也不要写到一半把磁盘写满。
        val needed = estimated * 2 + importBytes.coerceAtLeast(0L)
        if (free < needed) {
            return Outcome.Skipped(
                "可用空间 ${DataBackup.formatBytes(free)} 不足回滚与导入所需 " +
                    "${DataBackup.formatBytes(needed)}；本次导入失败将无法自动回滚",
            )
        }

        val target = pointFile(ctx)
        val tmp = File(pointDir(ctx), "$FILE_NAME.tmp")
        return try {
            pointDir(ctx).mkdirs()
            runCatching { tmp.delete() }
            val workspacePrompt =
                if (BackupCategory.PROMPTS in willRestore) {
                    checkedWorkspacePrompt(ctx, Workspaces.root(ctx).canonicalFile)
                } else {
                    null
                }
            tmp.outputStream().use { out ->
                DataBackup.writeRollbackPackage(ctx, out, willRestore, totals, onProgress, workspacePrompt)
            }
            // 先删旧元信息再换包：两者分两次 rename，进程可能死在中间。
            // 死在「包已换新、元信息还是旧的」那一刻，旧元信息写的是上一次导入的分类，
            // pointState 会放行并拿错的分类去恢复——比不恢复更糟。先删掉元信息，
            // 中间态必然不是 PENDING，只会被当成残局处理。
            runCatching { metaFile(ctx).delete() }
            // 与体积闸同款 fail-closed：旧 meta 删不掉时不能继续换包。否则 rename
            // 到 target 之后、新 meta 就位之前进程若被杀，「新包 + 旧 meta」共存，
            // pointState 会拿旧分类去恢复新包——比不恢复更糟。旧 meta 还在就跳过建点。
            if (metaFile(ctx).isFile) {
                runCatching { tmp.delete() }
                return Outcome.Skipped("旧回滚点元信息无法清除；本次导入失败将无法自动回滚")
            }
            // 发布新点前清掉前一次的删除清单和完成标记，不能把旧记录套在新点上。
            for (stale in listOf(journalFile(ctx), commitFile(ctx))) {
                if (stale.exists() && !stale.delete()) {
                    runCatching { tmp.delete() }
                    return Outcome.Skipped("旧回滚记录无法清除；本次导入失败将无法自动回滚")
                }
            }
            // 先写临时文件再改名：写到一半失败时不能留下一个看起来可用的回滚点，
            // 否则失败路径会拿一个截断的包去恢复，把半截状态变成更糟的状态。
            if (!tmp.renameTo(target)) {
                runCatching { tmp.delete() }
                // 旧 meta 已经在上面删掉了：target 现在若是旧包，就没有 meta 可用，
                // 状态为 INCOMPLETE → recoverPending 当残局保留 → 没有清理路径 → 泄漏。
                // 既然 meta 已不在，这份 target 也救不回来；删掉，让状态回到「没有回滚点」。
                if (!metaFile(ctx).isFile) runCatching { target.delete() }
                return Outcome.Skipped("回滚点写入失败（无法落盘）；本次导入失败将无法自动回滚")
            }
            val bytes = target.length()
            // 元信息先写临时文件再改名：writeText 原地截断，进程死在写一半时
            // 会留下一个半截 JSON，而 [recoverPending] 正要靠它判断回滚点是否完整。
            val metaTmp = File(pointDir(ctx), "$META_NAME.tmp")
            // 上一轮若在 writeText 之后、renameTo 之前被杀，会留下孤儿 metaTmp；
            // 残局状态下 recoverPending 只保留文件不清理，它会反复累积。
            // 与开头对 FILE_NAME.tmp 的预清理保持一致。
            runCatching { metaTmp.delete() }
            metaTmp.writeText(
                JSONObject()
                    .put("createdAt", System.currentTimeMillis())
                    .put("bytes", bytes)
                    .put("categories", BackupCategory.toJson(willRestore))
                    .put(BOUNDED_TEXT, true)
                    .put(VALIDATED_PHONE_PAIRING, true)
                    .put(VALIDATED_PROVIDERS, true)
                    .put(VALIDATED_PROVIDERS_VERSION, CURRENT_VALIDATED_PROVIDERS_VERSION)
                    .put(LINK_POLICY_VERSION, CURRENT_LINK_POLICY_VERSION)
                    .put(WORKSPACE_ROOT, workspacePrompt?.parent)
                    .toString(),
            )
            if (!metaTmp.renameTo(metaFile(ctx))) {
                runCatching { metaTmp.delete() }
                // 包已经 rename 到 target（可能高达 2GB），元信息却写失败：这份点
                // 已注定不可用。顶部守卫已确认没有 pending 点，删掉不会破坏任何
                // 可恢复快照；不删就是导入场景下白白占最多 2GB。
                runCatching { target.delete() }
                // 包已经是新的、元信息还是旧的：旧元信息写的是上一次导入的分类，
                // 拿它去恢复会导错分类。[recoverPending] 靠 pointState 能拦住
                // （分类读不出就不自动恢复）。这里再把过期元信息删掉，
                // 让这份残局不能进入 PENDING：宁可当没有回滚点，
                // 也不要用错分类去恢复。
                runCatching { metaFile(ctx).delete() }
                return Outcome.Skipped("回滚点元信息写入失败；本次导入失败将无法自动回滚")
            }
            Outcome.Created(willRestore, bytes)
        } catch (t: Throwable) {
            // 只清临时文件，**不动 target**。
            //
            // 写到一半失败（磁盘满、IO 错——正是这个特性要防的场景）时，本次什么都没建成；
            // 而 target 可能还是上一次导入留下的、唯一一份可恢复的快照。删掉它等于在
            // 旧快照已被销毁、新快照还不存在的位置留下一段无法回滚的窗口，
            // 恰好把「导入失败就半截状态」这个原始问题重新造出来。
            // 成功路径靠 renameTo 原子替换 target，本来就不需要失败路径参与清理。
            runCatching { tmp.delete() }
            // metaTmp 也要清：writeText 本身抛错（ENOSPC 正是要防的场景）时
            // 会留下一个半截的 rollback-point.json.tmp，之后没有别的路径会删它。
            runCatching { File(pointDir(ctx), "$META_NAME.tmp").delete() }
            // 例外：renameTo(target) 已经做完、偏偏 meta 写失败（比如 ENOSPC）。
            // 这时 target 是新包、meta 却不存在：状态为 INCOMPLETE，recoverPending 走
            // 残局分支保留文件，之后没有任何路径会删它——最多 2GB 永久泄漏，而且
            // 「导入前状态」的回滚点也没了（新包本来就不是它）。既然没有可用的 meta，
            // 这份 target 无论新旧都救不回来：删掉，让状态回到「没有回滚点」。
            // 注意必须在 meta 删除之后才判：这里 metaFile 已不存在，恰好说明
            // 旧 meta 已被清、新 meta 没写成——正是要清理的情形。
            if (!metaFile(ctx).isFile) runCatching { target.delete() }
            // VM 级错误（OOM 等）要在清理之后继续上抛：把它说成「回滚点创建失败」
            // 会误导用户以为是磁盘问题，且进程本身可能即将退出。
            if (t is Error) throw t
            AppLog.w(TAG, "回滚点创建失败：${t.message}")
            Outcome.Skipped("回滚点创建失败（${t.message ?: "未知错误"}）；本次导入失败将无法自动回滚")
        }
    }

    private sealed interface PointState {
        data object None : PointState

        data object Committed : PointState

        data object Incomplete : PointState

        data class Manual(
            val reason: String,
        ) : PointState

        data object Pending : PointState
    }

    private fun metadata(ctx: Context): JSONObject? = runCatching { JSONObject(metaFile(ctx).readText()) }.getOrNull()

    private fun categories(meta: JSONObject?): Set<BackupCategory> {
        val arr = meta?.optJSONArray("categories") ?: return emptySet()
        return (0 until arr.length())
            .mapNotNull { i ->
                BackupCategory.entries.firstOrNull { it.key == arr.optString(i) }
            }.toSet()
    }

    fun categories(ctx: Context): Set<BackupCategory> = categories(metadata(ctx))

    /** 先判整份点能否自动恢复，再允许删除清单或导回任一条目，不能在半途才发现缺少工作区。 */
    private fun pointState(ctx: Context, requireReadable: Boolean = false): PointState {
        val file = pointFile(ctx)
        if (!file.isFile || file.length() == 0L) return PointState.None
        if (commitFile(ctx).isFile) return PointState.Committed
        val meta = metadata(ctx) ?: return PointState.Incomplete
        val covered = categories(meta)
        if (covered.isEmpty()) return PointState.Incomplete
        // 旧版 putText 没有限长；即使只恢复全局提示词，也可能永远过不了预检。
        // 新点已在写出时限长，不必每次查状态都扫描中央目录。缺少工作区的点仍须查删除清单。
        val unpinned = BackupCategory.PROMPTS in covered && meta.isNull(WORKSPACE_ROOT)
        // boundedText 版仍可能留下缺少模型规则、含重复 ID 的旧点；它们永远过不了恢复预检。
        // `validatedProviders=true` 是旧版的布尔标记，不能证明它经过当前严格
        // schema。只有带当前版本号的新点可以直接进入可重试状态；旧点先核对，
        // 确定无效的转成人工恢复，读盘失败仍保留为可重试的 Pending。
        val validatedProvidersVersion = meta.optInt(VALIDATED_PROVIDERS_VERSION, 0)
        val uncheckedProviders =
            BackupCategory.PROVIDERS in covered &&
                (!meta.optBoolean(VALIDATED_PROVIDERS) ||
                    validatedProvidersVersion != CURRENT_VALIDATED_PROVIDERS_VERSION)
        // 旧点即使已校验供应商，也可能写入与本机开关、token 不配对的 CLI 配置。
        // 这种确定无法回放的快照应转人工，不可留在 Pending 让核心反复重启。
        val uncheckedPhone = BackupCategory.PREFS in covered && !meta.optBoolean(VALIDATED_PHONE_PAIRING)
        // 旧版允许 files/ 下的链接跨入 linux/rootfs；只按包内清单判定永久不兼容，
        // 不能把导入中断后磁盘上临时多出的链接当成快照本身有问题。
        val uncheckedLinks = meta.optInt(LINK_POLICY_VERSION, 0) != CURRENT_LINK_POLICY_VERSION
        if (unpinned || uncheckedProviders || uncheckedPhone || uncheckedLinks || !meta.optBoolean(BOUNDED_TEXT)) {
            try {
                DataBackup.legacyRollbackProblem(file, if (unpinned) journalFile(ctx) else null)?.let {
                    return PointState.Manual(it)
                }
            } catch (e: IOException) {
                // 暂时读不到不代表内容永久无效。保留重试，但执行恢复前必须成功核对整份点。
                if (requireReadable) throw e
                AppLog.w(TAG, "无法检查旧回滚点：${e.message}")
            }
        }
        return PointState.Pending
    }

    private fun preserveLegacy(
        ctx: Context,
        state: PointState.Manual,
    ): Boolean {
        val notice = "上次导入未完成，旧回滚点${state.reason}，无法自动恢复；已保留完整回滚点供人工恢复"
        AppLog.w(TAG, notice)
        rememberNotice(ctx, notice)
        // mkdir 是唯一的切换点。失败时原槽仍不可重试，commit/discard 也不能改它。
        return activeDir(ctx).mkdir()
    }

    /**
     * 是否有一份**可重试**的未消费回滚点：包与元信息完整、且尚未打完成标记。
     *
     * 只有这种状态 [recoverPending] 会真正尝试恢复；它失败（或抛错）后重启
     * 重试才有意义。残局（包在、元信息读不出）不属于此列——recoverPending 设计上
     * 永不重试它，若也拦住启动，应用将永远起不来且「请重启重试」永远无效。
     */
    @Synchronized
    fun isPendingRetryable(ctx: Context): Boolean =
        runCatching { pointState(ctx) == PointState.Pending }.getOrElse {
            AppLog.w(TAG, "判断可重试回滚点时读不出状态：${it.message}")
            false
        }

    /**
     * 把回滚点导回去。
     *
     * 回滚点本身就是一个合法备份包，直接走 [DataBackup.importLocal]——
     * 不另写一条恢复路径，校验与路径防护完全一致。失败时**不删**回滚点：
     * 那是唯一一份能恢复的数据，删掉等于放弃。
     */
    @Synchronized
    fun restore(
        ctx: Context,
        onProgress: DataBackup.ProgressListener = DataBackup.NO_PROGRESS,
    ): Result<Int> =
        runCatching {
            BackupTransaction.checkActive()
            // 只查 isFile 不够：包在而元信息读不出的「残局」也能通过，那样会拿
            // 一份分类未知的包去覆盖用户数据。recoverPending 目前挡在前面，
            // 但 restore 是模块内可调用的，这条不变量要留在本对象里。
            check(pointState(ctx, requireReadable = true) == PointState.Pending) { "回滚点不可用（包缺失、元信息不完整或已提交）" }
            val file = pointFile(ctx)
            DataBackup.importLocal(ctx, file, onProgress, journalFile(ctx))
        }.onFailure { AppLog.w(TAG, "回滚失败：${it.message}") }

    /** 删除回滚点（导入成功、或回滚完成后调用）。 */
    @Synchronized
    fun discard(ctx: Context) {
        if (pointState(ctx) is PointState.Manual) return
        runCatching { pointFile(ctx).delete() }
        runCatching { metaFile(ctx).delete() }
        runCatching { journalFile(ctx).delete() }
        runCatching { commitFile(ctx).delete() }
        runCatching { File(pointDir(ctx), "$META_NAME.tmp").delete() }
        // 包临时文件也要清：进程死在写一半时 create 的 catch 路径不会执行，
        // recoverPending 也不看它，孤儿 tmp（可达 GB 级）会一直占着 noBackupFilesDir。
        runCatching { File(pointDir(ctx), "$FILE_NAME.tmp").delete() }
    }

    /**
     * 标记「这次导入已经写完了」。
     *
     * 必须在 importPackage 返回成功后**立刻**写，早于任何清理动作：清理
     * （[discard]）会失败，进程也可能在「导入写完」与「删回滚点」之间被强杀。
     * 没有这个标记，下次启动的 [recoverPending] 会把一次**成功**的导入当成
     * 「没做完」整体回滚掉，还告诉用户导入失败了——那比不恢复更糟。
     *
     * 写完标记之后才动回滚点本身：标记不落盘时宁可留着点让下次重新判断。
     */
    @Synchronized
    fun commit(ctx: Context): Boolean =
        runCatching {
            if (pointState(ctx) is PointState.Manual) return false
            pointDir(ctx).mkdirs()
            commitFile(ctx).writeText("1")
            true
        }.getOrElse {
            AppLog.w(TAG, "写导入完成标记失败：${it.message}")
            false
        }

    private fun commitFile(ctx: Context): File = File(pointDir(ctx), COMMIT_NAME)

    /** 仅供后台自动启动服务。读开关和启服务不能夹在导入、回滚之间，也不能使用中断时的临时开关。 */
    fun withRecoveredSettings(ctx: Context, startIfEnabled: () -> Unit) {
        BackupTransaction.withActiveProcess {
            when (pointState(ctx)) {
                PointState.None, PointState.Committed -> startIfEnabled()
                PointState.Pending -> if (recoverPending(ctx)) startIfEnabled()
                PointState.Incomplete, is PointState.Manual -> AppLog.w(TAG, "回滚点不可用，跳过服务自动启动")
            }
        }
    }

    /**
     * 启动时恢复未完成的导入（#1107）。
     *
     * 导入过程中应用被强杀，数据就停在「写了一半」的状态：回滚点还在，
     * 但没有任何进程会去用它。这里在核心启动**之前**跑一次恢复，
     * 让重启后的数据回到导入前。
     *
     * 必须在核心读到用户数据之前调用。核心和可选服务都在后台持同一把事务锁，
     * 先到者完成恢复，之后才能读取服务开关、拉起进程。
     *
     * 失败时保留回滚点，下次启动再试——删掉它等于放弃唯一一份可恢复的数据。
     */
    fun recoverPending(ctx: Context): Boolean = BackupTransaction.withActiveProcess { recoverPendingLocked(ctx) }

    @Synchronized
    private fun recoverPendingLocked(ctx: Context): Boolean {
        when (val state = pointState(ctx)) {
            PointState.None -> {
                return false
            }

            PointState.Committed -> {
                // 即使上次只删掉了元信息，只要已提交就不能回滚成功的导入。
                AppLog.i(TAG, "回滚点对应一次已完成的导入，丢弃而不是回滚")
                discard(ctx)
                return false
            }

            PointState.Incomplete -> {
                AppLog.w(TAG, "回滚点元信息不可读，保留文件但不自动恢复")
                rememberNotice(ctx, "上次导入未完成，但回滚点信息不完整，无法自动恢复；已保留文件")
                return false
            }

            is PointState.Manual -> {
                preserveLegacy(ctx, state)
                return false
            }

            PointState.Pending -> {
                Unit
            }
        }
        BackupTransaction.quiesceAutomation()
        val restoredCategories = categories(ctx)
        AppLog.i(TAG, "检测到未完成的导入（覆盖 ${restoredCategories.size} 类），开始回滚")
        val result = restore(ctx)
        return if (result.isSuccess) {
            discard(ctx)
            rememberNotice(
                ctx,
                "上次导入未完成，已自动恢复到导入前的状态（回滚 ${result.getOrDefault(0)} 个条目）",
            )
            AppLog.i(TAG, "启动回滚完成：${result.getOrDefault(0)} 个条目")
            true
        } else {
            AppLog.w(TAG, "启动回滚失败，保留回滚点：${result.exceptionOrNull()?.message}")
            rememberNotice(ctx, "上次导入未完成，自动回滚失败，已保留回滚点")
            false
        }
    }

    /**
     * 启动回滚的结论，供界面提示一次。
     *
     * 同时落盘：核心启动失败（解包失败、进程崩溃）正是「上次导入被中断」最容易
     * 发生的场景，而那时界面可能根本没机会读它。落盘后下次启动还能提示，
     * 不会因为一次启动失败就永久丢掉这条信息。
     */
    @Volatile
    private var lastNotice: String? = null

    /**
     * 取结论（不删磁盘副本）：先看内存，再读磁盘上留的那份。
     *
     * 磁盘副本要等界面**确认展示**后再由 [ackNotice] 删除：若这里就把文件删掉，
     * 进程在「已读未展示」之间被杀，这条一次性提示就永久丢了——而磁盘副本的
     * 存在意义正是撑过这种瞬间。
     */
    @Synchronized
    fun takeNotice(ctx: Context): String? {
        val fromMemory = lastNotice
        lastNotice = null
        if (fromMemory != null) return fromMemory
        val file = noticeFile(ctx)
        val text = runCatching { file.takeIf { it.isFile }?.readText() }.getOrNull()
        return text?.takeIf { it.isNotBlank() }
    }

    /** 界面确认展示后调用：删除磁盘副本，避免下次启动重复弹同一条结论。 */
    @Synchronized
    fun ackNotice(ctx: Context) {
        runCatching { noticeFile(ctx).delete() }
        runCatching { File(rollbackDir(ctx), "$NOTICE_NAME.tmp").delete() }
    }

    private fun noticeFile(ctx: Context): File = File(rollbackDir(ctx), NOTICE_NAME)

    /** 记结论：内存 + 磁盘各一份，磁盘那份是启动失败时的唯一线索。 */
    @Synchronized
    internal fun rememberNotice(
        ctx: Context,
        text: String,
    ) {
        lastNotice = text
        runCatching { rollbackDir(ctx).mkdirs() }
        // 与其他持久化状态一样先写 tmp 再 rename：writeText 原地截断，进程被杀
        // 或 ENOSPC 时会在盘上留下半截 notice，下次启动原样显示给用户。
        runCatching {
            val tmp = File(rollbackDir(ctx), "$NOTICE_NAME.tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(noticeFile(ctx))) {
                runCatching { tmp.delete() }
                // 旧 notice 若还在且是完整文本，不动它；本次没能更新。
                AppLog.w(TAG, "回滚通知落盘失败：rename 未成功")
            }
        }.onFailure { AppLog.w(TAG, "回滚通知落盘失败：${it.message}") }
    }

    private const val NOTICE_NAME = "rollback-notice.txt"

    /** 导入完成标记：存在即表示上一次导入已写完，启动时不得回滚。 */
    private const val COMMIT_NAME = "rollback-committed"

    private const val TAG = "BackupRollback"
}
