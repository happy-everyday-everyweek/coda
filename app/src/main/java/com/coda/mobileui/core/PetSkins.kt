package com.coda.mobileui.core

import android.content.Context
import android.os.SystemClock
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream

/**
 * 皮肤库。
 *
 * 内置的五份形象是 critter（https://github.com/Brayn-Studio/critter，MIT）原样搬来的 manifest，
 * 放在 assets/pet/ 下，文件名即形象名。Clawd 是它的默认形象（Claude Code 的吉祥物，
 * 形象版权归 Anthropic）；小芽 Sprig、团子 Mochi、啾啾 Peep、刺球 Bristle 是该项目原创。
 *
 * 这里不再自造任何像素：要改形象就改 manifest，代码不认识具体部件名。
 */
object PetSkins {
    private const val TAG = "PetSkins"

    /** 单份自定义 manifest 的大小上限：超过就拒读，防超大文件拖出 OOM。 */
    private const val MAX_MANIFEST_BYTES = 1 shl 20

    /** assets 下的七个内置形象，顺序与原项目设置页一致。 */
    private val BUILTIN = listOf("clawd", "sprig", "mochi", "peep", "bristle", "deepy", "whalegirl")

    /** 原项目没给 clawd 写 title，设置里就叫它 Clawd。 */
    private val TITLE_OVERRIDE = mapOf("clawd" to "Clawd")

    @Volatile
    private var cache: List<PetSkin>? = null

    /**
     * 已成功完成过一次内置加载（哪怕一份都没读出来）。assets 是打包时固化的，
     * 空结果不会自愈：没有这个标志的话，全部内置加载失败后每次 all()/resolve()
     * 都会在调用线程上重开七个资产再重复打一遍告警。
     */
    @Volatile
    private var builtinLoaded = false

    /** 默认形象：原项目的默认是 Clawd。 */
    val defaultId: String = "clawd"

    /**
     * 全部可用皮肤：七个内置 + filesDir/pet 下的自定义。
     *
     * 自定义 manifest 解析失败的会被跳过（不会让设置页炸掉）；id 与内置重名时优先用自定义那份。
     *
     * 线程契约：本函数含 listFiles、逐文件 stat、readText 与 JSON 解析等同步阻塞
     * I/O，**切勿在主线程调用**——UI 反复调用会掉帧甚至 ANR。UI 侧请先调度到
     * 后台线程（如 viewModelScope.launch(Dispatchers.IO)）再消费结果。
     */
    fun all(ctx: Context): List<PetSkin> {
        // 空列表也算已加载：assets 是打包时固化的，全失败不会自愈，
        // 别在每次 UI 调用里重复重开资产重打告警。
        cache?.let { if (builtinLoaded) return mergeCustom(ctx, it) }
        val loaded = ArrayList<PetSkin>(BUILTIN.size)
        for (name in BUILTIN) {
            // 不能静默跳过：资产缺失时后面 resolve 会回落到默认皮肤并抛异常，
            // 没有这里的日志就查不到是哪一个 manifest 坏的。
            val skin =
                try {
                    loadAsset(ctx, name)
                } catch (e: Exception) {
                    AppLog.w(TAG, "内置皮肤 $name 加载失败：${e.message ?: e.javaClass.simpleName}")
                    continue
                }
            loaded.add(skin)
        }
        cache = loaded
        builtinLoaded = true
        return mergeCustom(ctx, loaded)
    }

    /**
     * 自定义目录的指纹（文件名 + 长度 + 修改时间）。
     * 内容没变就不必重新读盘解析——all()/resolve() 会被 UI 反复调用（#338）。
     */
    // 签名与列表必须原子发布（OCR #820）：分开的两个 var 会让并发 all()
    // 看到新签名配旧列表，之后一直走快路径，自定义皮肤永远加载不出来。
    private class CustomEntry(
        val signature: String,
        val skins: List<PetSkin>,
        /** 合并后的完整列表：指纹没变时原样返回，避免每次调用都新建实例。 */
        val merged: List<PetSkin>,
    )

    @Volatile
    private var customEntry: CustomEntry? = null

    /**
     * 指纹重扫的最小间隔：signatureOf 要 listFiles + 每文件两次 stat，
     * all()/resolve() 会被 UI 反复调用（#338），每次都重扫等于在主线程上
     * 连续打文件系统。节流窗口内沿用手头指纹；窗口外才真正重扫。
     */
    private const val SIGNATURE_THROTTLE_MS = 1_500L

    /**
     * 节流指纹状态：时间戳与签名一次性发布为一个不可变值，避免并发读取到
     * 「新时间戳 + 旧签名」的错位组合（OCR #820 的原子发布纪律）。
     */
    private class SignatureState(
        val at: Long,
        val value: String,
    )

    @Volatile
    private var signatureState: SignatureState? = null

    /** 节流窗口内的指纹缓存；窗口外重新 stat 目录。 */
    private fun signatureOfThrottled(dir: File): String {
        val now = SystemClock.elapsedRealtime()
        signatureState?.let { if (now - it.at < SIGNATURE_THROTTLE_MS) return it.value }
        val sig = signatureOf(dir)
        signatureState = SignatureState(now, sig)
        return sig
    }

    private fun signatureOf(dir: File): String {
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".json", true) } ?: return ""
        // 内容摘要也纳入指纹：只靠长度 + 修改时间时，保大小与 mtime 的改写会让
        // 指纹不变，mergeCustom 继续返回缓存，改过的皮肤永远不出现。
        return files.sortedBy { it.name }.joinToString("|") { f ->
            "${f.name}:${f.length()}:${f.lastModified()}:${f.inputStream().readBytes().contentHashCode()}"
        }
    }

    private fun mergeCustom(
        ctx: Context,
        base: List<PetSkin>,
    ): List<PetSkin> {
        val dir = File(ctx.filesDir, "pet")
        if (!dir.isDirectory) return base
        val sig = signatureOfThrottled(dir)
        customEntry?.let { if (it.signature == sig) return it.merged }
        val custom = ArrayList<PetSkin>()
        dir
            .listFiles { f -> f.isFile && f.name.endsWith(".json", true) }
            ?.sortedBy { it.name }
            ?.forEach { file ->
                // 超大 manifest 直接拒读：readText 无上限，一个膨胀的自定义文件
                // 就能把解析路径拖进 OOM（那属于 Error，不能当普通解析失败吞掉）。
                if (file.length() > MAX_MANIFEST_BYTES) {
                    AppLog.w(TAG, "自定义皮肤 ${file.name} 过大（${file.length()} B），跳过")
                    return@forEach
                }
                try {
                    PetSkin.fromJson(file.readText())
                } catch (e: Exception) {
                    // 解析失败不能静默（OCR low #829）：加载期校验让一批以前能解析的
                    // 自定义皮肤开始抛异常，用户只会看到它从列表里消失，却查不到原因。
                    // 只捕 Exception：OOM/StackOverflow 这类 Error 要如实抛出，不能
                    // 记条日志就当成「这份皮肤坏了」。
                    AppLog.w(TAG, "自定义皮肤 ${file.name} 解析失败：${e.message}")
                    return@forEach
                }
                    // 同 id 去重（文件名排序后先到先得）：重复 id 会让皮肤列表
                    // 出现重复条目，选择状态也会不一致。
                    .let { parsed ->
                        if (custom.none { it.id == parsed.id }) {
                            custom.add(parsed)
                        } else {
                            AppLog.w(TAG, "自定义皮肤 id 重复，跳过 ${file.name}：${parsed.id}")
                        }
                    }
            }
        // 解析完成后一次性发布签名+列表+合并结果，指纹未变时三次调用返回同一实例。
        val entry = CustomEntry(sig, custom, applyCustom(base, custom))
        customEntry = entry
        return entry.merged
    }

    /** 自定义覆盖同 id 的内置项，其余追加在后。 */
    private fun applyCustom(
        base: List<PetSkin>,
        custom: List<PetSkin>,
    ): List<PetSkin> {
        if (custom.isEmpty()) return base
        val out = ArrayList<PetSkin>(base.size + custom.size)
        for (skin in base) {
            out.add(custom.firstOrNull { it.id == skin.id } ?: skin)
        }
        custom.filter { c -> base.none { it.id == c.id } }.forEach { out.add(it) }
        return out
    }

    /** 按 id 取皮肤；找不到退回默认（Clawd），再找不到退回第一份。 */
    fun resolve(
        ctx: Context,
        id: String,
    ): PetSkin {
        val list = all(ctx)
        return list.firstOrNull { it.id == id }
            ?: list.firstOrNull { it.id == defaultId }
            ?: list.firstOrNull()
            ?: runCatching { loadAsset(ctx, defaultId) }.getOrElse { e ->
                // 内置资产随包提供，走到这里说明打包已经坏了。带上皮肤名抛出去，
                // 比让上层看到一个没有上下文的 IO 异常更容易定位。
                AppLog.e(TAG, "默认皮肤 $defaultId 加载失败", e)
                throw IllegalStateException("内置皮肤资源缺失：$defaultId", e)
            }
    }

    /**
     * 有上限地读取资产：边读边累计字节数，超过 [MAX_MANIFEST_BYTES] 立即抛错，
     * 避免 readText 直接物化一个无界字符串（内置资产一旦膨胀就 OOM）。
     *
     * 先按字节收进 [ByteArrayOutputStream]，读完再整体按 UTF-8 解码。不要改成往
     * StringBuilder 里 append(buf, 0, n)：那个重载并不存在，Kotlin 会解析到
     * `append(Object)` 的可变参数版本，把字节数组写成 `[B@1a2b3c` 这样的标识串，
     * 之后 fromJson 必然解析失败（见 #921 的回归）。同样也不能把字节逐个当字符
     * 追加——内置 manifest 里有中文 title，按字节截断会解出乱码。
     */
    private fun readAssetLimited(
        ctx: Context,
        path: String,
    ): String = ctx.assets.open(path).use { readBoundedUtf8(it, MAX_MANIFEST_BYTES, path) }

    /**
     * 有界 UTF-8 读取的实体（#921）：超过 [limit] 立即抛错，绝不先把整份内容读进内存。
     * 抽成 internal 是为了能在 JVM 单测里直接喂各种尺寸的流，不必伪造 AssetManager。
     */
    internal fun readBoundedUtf8(
        input: InputStream,
        limit: Int,
        path: String,
    ): String {
        val bytes = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            // 先判上限再落盘：超限时连这一块都不追加，内存占用不随资产大小增长。
            if (total > limit) {
                throw IOException("$path 超过大小上限（$limit B）")
            }
            bytes.write(buf, 0, n)
        }
        return bytes.toByteArray().decodeToString()
    }

    /** 读一份内置 manifest。读不到是真错误（assets 应该随包提供），抛出来便于定位。 */
    private fun loadAsset(
        ctx: Context,
        name: String,
    ): PetSkin {
        val raw = readAssetLimited(ctx, "pet/$name.json")
        val skin = PetSkin.fromJson(raw)
        val title = TITLE_OVERRIDE[name]
        return if (title != null && skin.title == skin.id) {
            // 原项目 clawd 只有 name 没有 title，标题会退回 name；这里补成 Clawd。
            // data class 的 copy 只改 title：逐字段重建会在新增字段时静默丢数据。
            skin.copy(title = title)
        } else {
            skin
        }
    }

}
