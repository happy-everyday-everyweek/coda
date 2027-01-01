package com.coda.mobileui.core

import android.content.Context
import com.coda.mobileui.SettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import java.io.File

/**
 * 工作区目录的解析与元数据落点。
 *
 * 根目录由用户选定，未选定时使用设备上的默认位置。工作区自己的状态都放在根目录下的
 * [STATE_DIR] 里，与文件放在一起，换设备时只要带上这个目录就能恢复。
 */
object Workspaces {
    /** 工作区元数据目录名。 */
    const val STATE_DIR = ".coda"

    private const val STATE_FILE = "workspace.json"
    private const val BRAND_NAME = "Coda"
    private const val LEGACY_NAME = "ZCode"

    /** 兼容候选：有些设备没有 /sdcard 这个链接，但它仍是最常见的写法。 */
    private const val BRAND_DIR = "/sdcard/Coda"
    private const val LEGACY_DIR = "/sdcard/ZCode"

    /**
     * 上一次解析为什么回落到应用私有目录（#93）。
     *
     * null 表示没有回落。界面据此给出可见说明，否则用户在文件管理器里
     * 找不到工作区文件，会以为文件被删了。
     */
    @Volatile
    var fallbackReason: String? = null
        private set

    /** 旧目录迁移失败时的说明；迁移成功或没有旧目录时为 null。 */
    @Volatile
    var migrationWarning: String? = null
        private set

    /**
     * 当前工作区根目录。
     *
     * 存储彻底不可写时返回私有目录的**路径**而不再抛异常（#764）：
     * 主线程有多个调用点（WorkspaceActivity.onCreate、MainActivity 的文件入口、
     * ZController.workspacePath），硬抛会把「存储降级」变成启动崩溃。
     * 真正的失败通过 [rootOrNull] 与 [storageError] 暴露，界面据此给错误提示。
     */
    fun root(ctx: Context): File = rootOrNull(ctx) ?: File(ctx.filesDir, "workspace")

    /** 存储不可用时的说明；null 表示可用。 */
    @Volatile
    var storageError: String? = null
        private set

    // 共享的迁移不属于某一个 Activity，旋转/关闭一个等待者不能取消其他等待者。
    // 不用迁移锁登记等待者，否则即便没有在主线程复制，也会在主线程等完整棵树。
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val flightLock = Any()
    private var flight: Deferred<File>? = null
    private var recovery: Deferred<Unit>? = null
    private var selection = 0L
    internal val rootGeneration: Long get() = synchronized(flightLock) { selection }
    private var cachedRoot: File? = null

    // 复用核心和服务的恢复门。只允许后台等待，且必须先取门再取迁移锁；回滚自身会调用 root。
    internal fun requireRecovered(ctx: Context) {
        var recovered = false
        BackupRollback.withRecoveredSettings(ctx) { recovered = true }
        check(recovered) { "上次导入尚未恢复，无法打开工作区，请重启应用重试" }
    }

    // 不缓存成功或失败：下一次打开可能已经跨过另一轮导入，也可能是用户修复后的重试。
    internal suspend fun awaitRecovery(ctx: Context) {
        val app = ctx.applicationContext
        val task =
            synchronized(flightLock) {
                recovery?.takeUnless { it.isCompleted } ?: io.async { requireRecovered(app) }.also { recovery = it }
            }
        task.await()
        BackupTransaction.checkActive()
    }

    /** UI 入口。只合并在途工作，完成后下次仍在后台复核存储是否可用。 */
    suspend fun resolve(ctx: Context): File {
        val app = ctx.applicationContext
        while (true) {
            val version: Long
            val task =
                synchronized(flightLock) {
                    version = selection
                    flight?.takeUnless { it.isCompleted } ?: io
                        .async {
                            awaitRecovery(app)
                            root(app)
                        }.also { flight = it }
                }
            val result = task.await()
            BackupTransaction.checkActive()
            if (synchronized(flightLock) { version == selection }) return result
        }
    }

    /** 同步接口只供后台使用。迁移互斥，但 select 不等文件 IO；旧结果不能回填新选择。 */
    @Synchronized
    fun rootOrNull(ctx: Context): File? {
        while (true) {
            val (version, cached) = synchronized(flightLock) { selection to cachedRoot }
            val result = if (cached != null && WorkspaceRoots.existsUsable(cached)) cached else resolveRootLocked(ctx)
            synchronized(flightLock) {
                if (selection == version) {
                    cachedRoot = result?.takeIf { fallbackReason == null && migrationWarning == null && !temporaryRoot }
                    return result
                }
            }
        }
    }

    // 选定目录暂时不可用时不缓存替代路径，SD 卡恢复后应回到原选择。
    private var temporaryRoot = false

    private fun resolveRootLocked(ctx: Context): File? {
        temporaryRoot = false
        val chosen = SettingsStore.get(ctx).workspaceRoot
        if (chosen.isNotEmpty() && usable(File(chosen))) {
            fallbackReason = null
            // 选定目录直接可用时不会进入 brandDir()，必须在这里清掉上一轮的迁移警告，
            // 否则切换工作区后界面仍展示过期的「旧工作区未能迁移」。
            migrationWarning = null
            storageError = null
            return File(chosen)
        }
        val brand = brandDir()
        if (brand != null) {
            val dir = File(brand, "workspace")
            if (usable(dir)) {
                fallbackReason = null
                storageError = null
                // 只有没有选定目录、且本轮没有迁移失败时才缓存品牌目录：
                // 选定目录若暂时不可用（如 SD 卡被拔），或迁移失败要保留重试机会，
                // 都必须每次重新探测，条件恢复后才能自动纠正。
                temporaryRoot = chosen.isNotEmpty()
                return dir
            }
        }
        val fallback = File(ctx.filesDir, "workspace")
        // 回退目录也要校验：忽略 mkdirs 失败会返回不存在的路径，
        // 后续写入在随机调用点抛 IOException，错误现场远离根因。
        if (!usable(fallback)) {
            // 先存进局部变量再用：storageError 是 @Volatile，另一个线程的成功解析
            // 可能在赋值与读取之间把它置回 null，`!!` 会在「防崩溃」的路径上抛 NPE。
            val why = "无法创建工作区目录：$fallback（存储不可写或空间不足）"
            storageError = why
            AppLog.e("Workspaces", why)
            return null
        }
        storageError = null
        // 回落必须留原因（#93）：私有目录卸载即清空，用户有权知道。
        fallbackReason =
            if (chosen.isNotEmpty()) {
                "选定的工作区目录不可用（可能已删除或没有写入权限），暂时使用应用私有目录。"
            } else {
                "外置存储不可用或未授予存储权限，暂时使用应用私有目录；该目录会随应用卸载一起清空。"
            }
        return fallback
    }

    /** 回滚会直接覆盖 SharedPreferences；与 select 一样，在同一把锁里刷新设置并清根目录缓存。 */
    @Synchronized
    internal fun reloadAfterRestore(ctx: Context) {
        SettingsStore.get(ctx).reloadAfterRestore()
        synchronized(flightLock) { invalidateRoot() }
    }

    /** 选定工作区根目录。 */
    fun select(
        ctx: Context,
        path: String,
    ) {
        SettingsStore.get(ctx).workspaceRoot = File(path).absolutePath
        synchronized(flightLock) { invalidateRoot() }
    }

    private fun invalidateRoot() {
        selection++
        cachedRoot = null
        flight = null
    }

    fun stateDir(root: File): File = File(root, STATE_DIR)

    fun stateFile(root: File): File = File(stateDir(root), STATE_FILE)

    /** 确保元数据目录存在且可写；失败立即报错，不把失败拖到写文件时才暴露。 */
    fun ensureState(root: File): File {
        val dir = stateDir(root)
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) {
            error("无法创建工作区状态目录：$dir")
        }
        // isDirectory 为真不代表能写：只读挂载的 .coda 会一路通过，直到首次写元数据
        // 才在调用点抛 IOException。这里把「可写」一并校验，与 usable/ensureUsable 对齐。
        if (!dir.canWrite()) error("工作区状态目录不可写：$dir")
        return dir
    }

    /**
     * 品牌目录候选（#93）。
     *
     * 优先用 Environment.getExternalStorageDirectory() 推导，不再只认硬编码 /sdcard；
     * 后者在部分设备上不存在。两个候选都试，任一可用即可。
     */
    private fun brandCandidates(): List<Pair<File, File>> {
        val external = runCatching { android.os.Environment.getExternalStorageDirectory() }.getOrNull()
        val pairs = mutableListOf<Pair<File, File>>()
        if (external != null) {
            pairs += File(external, BRAND_NAME) to File(external, LEGACY_NAME)
        }
        pairs += File(BRAND_DIR) to File(LEGACY_DIR)
        // 去重（OCR low #827）：多数设备上 getExternalStorageDirectory() 就是 /sdcard，
        // 与 BRAND_DIR 指向同一处。不去重时迁移分支与 usable() 会对同一路径各跑一遍
        // mkdirs/canWrite，每次 root() 都多一轮存储 IO。
        return pairs.distinctBy {
            runCatching { it.first.canonicalPath }.getOrDefault(it.first.absolutePath)
        }
    }

    private fun brandDir(): File? {
        // OCR #819：每次解析先归零，失败分支再写入；没有旧目录（或用户已手动
        // 移走）时不能继续展示上一轮的迁移失败警告。调用方持有 this 锁。
        migrationWarning = null
        for ((brand, legacy) in brandCandidates()) {
            // 只探测一次 exists()：迁移判定与下面的分支必须用同一个快照。若第二次探测
            // 在介质短暂不可用（卸载、权限抖动）时返回 false，会走 ensureUsable(brand)
            // 建出空目录，下次解析看到 brand 存在就再也不会迁移，旧数据被永久孤立。
            val legacyExists = legacy.exists()
            val step = WorkspaceRoots.migrationStep(brandExists = brand.exists(), legacyExists = legacyExists)
            if (step == WorkspaceRoots.Migration.MOVE) {
                // 迁移失败不能静默（#93）：老工作区的标签与文件会留在原地不再被读取，
                // 用户看到的是「文件全没了」。rename 失败先试拷贝，仍失败就留下可读警告。
                val renamed = runCatching { legacy.renameTo(brand) }.getOrDefault(false)
                if (renamed) {
                    // OCR #819：成功后必须清掉旧警告，否则第一对候选失败、
                    // 第二对成功后，restoreTabs 仍展示过期的「文件未迁移」。
                    migrationWarning = null
                }
                if (!renamed) {
                    // 拷贝前再确认目标仍不存在（TOCTOU）：从 migrationStep 判定到这里，
                    // 别的进程或用户可能已在文件管理器里建出 brand。此时不能往里拷，
                    // 失败后更不能删它——那不是本次迁移创建的数据。
                    val targetAppeared = brand.exists()
                    val copyResult =
                        if (targetAppeared) {
                            null
                        } else {
                            runCatching { legacy.copyRecursively(brand, overwrite = false) }
                        }
                    val copied = copyResult?.getOrDefault(false) == true
                    if (copied) migrationWarning = null
                    if (!copied) {
                        // 半份拷贝必须清掉（#765）：留着它，下次 `!brand.exists()` 为假
                        // 就再也不会重试迁移，工作区静默指向不完整的副本。
                        // 但只有确认 brand 由本次拷贝创建、且失败不是「目标已有文件」时才删：
                        // overwrite=false 下目标出现文件会以 FileAlreadyExistsException 失败，
                        // 那种情况说明有并发写入，删了会丢别人的数据。
                        val destConflict =
                            targetAppeared || copyResult?.exceptionOrNull() is FileAlreadyExistsException
                        if (!destConflict) WorkspaceRoots.discardPartial(brand)
                        migrationWarning =
                            "旧工作区未能迁移：${legacy.absolutePath} → ${brand.absolutePath}。" +
                            "旧文件仍在原位置，可在文件页手动移动。"
                        // 迁移彻底失败时优先用完整的旧目录（#769），而不是让 usable 的
                        // mkdirs 建出一个空 brand 把旧数据永久孤立。
                        WorkspaceRoots.afterFailedMigration(legacy, brand)?.let { return it }
                        continue
                    }
                }
            }
            // 有旧目录在等着迁移时，判定不能带创建副作用（#769）：mkdirs 会凭空造出
            // 空 brand，让下次 root() 认为「已迁移」而把完整的旧数据永久孤立。
            // 但没有旧目录时（全新安装的常态）必须照常创建，否则品牌目录永远建不出来，
            // 每台设备都静默落到应用私有目录——那里的内容会随卸载一起清空。
            if (legacyExists) {
                if (WorkspaceRoots.existsUsable(brand)) return brand
            } else if (WorkspaceRoots.ensureUsable(brand)) {
                return brand
            }
        }
        return null
    }

    /**
     * 目录可用性判定：存在（或能创建）且可写。
     *
     * 名字承诺的是纯判断加必要创建，但只读目录以前也能通过 isDirectory 检查，
     * 之后所有写入都在运行期静默失败。canWrite 把这类根在入口处拒掉。
     * 捕获 Exception 而非 Throwable：OOM 等致命错误不该被当成「目录不可用」。
     */
    private fun usable(dir: File): Boolean =
        try {
            (dir.isDirectory || dir.mkdirs()) && dir.canWrite()
        } catch (_: Exception) {
            false
        }
}
