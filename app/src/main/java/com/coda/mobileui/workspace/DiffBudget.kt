package com.coda.mobileui.workspace

/**
 * diff 渲染预算。
 *
 * diff 视图是同步构建的：先 `split` 整个文本，再为每个文件建一张卡片。
 * 几百个文件、或一个巨大的生成文件没有 `diff --git` 分隔时，会在主线程一次性铺满视图树。
 * 这里先按行数与字节数截断文本，再限制卡片数量，保证单次渲染有上界。
 */
internal object DiffBudget {
    /** 单次渲染最多处理的 diff 行数。 */
    const val MAX_DIFF_LINES = 4000

    /** 单次渲染最多处理的字节数：避免把一个几十 MB 的 diff 读进内存再切分。 */
    const val MAX_DIFF_BYTES = 1_500_000

    /** 单次渲染最多生成的文件夹卡片数。 */
    const val MAX_FILES = 60

    /** 截断后的文本，以及是否发生了截断。 */
    data class TrimmedText(
        val text: String,
        val truncated: Boolean,
    )

    /** 可渲染的文件数与被省略的文件数。 */
    data class VisibleFiles(
        val visible: Int,
        val omitted: Int,
    )

    /** 把文本截到预算内：先看字节，再看行数，两者任一超限都算截断。 */
    fun trimText(text: String): TrimmedText {
        // 按 UTF-8 字节而不是 UTF-16 码元（OCR #821）：CJK/emoji 下 length
        // 只有实际字节的 1/3~1/4，内存上界形同虚设。
        // 逐码点数字节（OCR r10）：toByteArray 会在主线程渲染路径上
        // 为量尺寸复制整份 diff（几十 MB），数一遍就够了。
        // 字节与换行同趟计数（OCR r1）：主线程上不再为量行数单独全文扫描。
        // 度量带上预算（OCR r1）：几十 MB 的生成文件不再先全文扫完才知道要截断，
        // bytes 一超 MAX_DIFF_BYTES 立即返回；顺带杜绝 bytes 溢出 Int。
        val measured = measureUtf8(text, MAX_DIFF_BYTES)
        if (measured.bytes <= MAX_DIFF_BYTES) {
            if (measured.newlines + 1 <= MAX_DIFF_LINES) return TrimmedText(text, false)
            return TrimmedText(text.lineSequence().take(MAX_DIFF_LINES).joinToString("\n"), true)
        }
        val capped = capUtf8(text, MAX_DIFF_BYTES)
        // 与上面分支保持一致，用惰性序列（OCR low #828）：split('\n') 会先把
        // 整个 cap 结果物化成一串 String，1.5M 字符的短行文本就是几十万个对象，
        // 而这里本来就是为了限制主线程上的这部分开销。
        if (capped.newlines + 1 <= MAX_DIFF_LINES) return TrimmedText(capped.text, true)
        return TrimmedText(capped.text.lineSequence().take(MAX_DIFF_LINES).joinToString("\n"), true)
    }

    /** 一趟扫描的度量结果：UTF-8 字节数与 `\n` 个数。 */
    private data class Utf8Measure(
        val bytes: Int,
        val newlines: Int,
    )

    /** capUtf8 的结果：截断后的文本与其中 `\n` 个数。 */
    private data class Utf8Cap(
        val text: String,
        val newlines: Int,
    )

    /**
     * UTF-8 字节数与 `\n` 个数：同趟扫完，不物化字节数组，代理对按一个码点计。
     * bytes 一超过 [budget] 立即返回（newlines 仅在 bytes 未超预算时才会被
     * 消费，提前退出安全），几十 MB 文本不再为一趟度量而全文扫到底。
     */
    private fun measureUtf8(
        text: String,
        budget: Int,
    ): Utf8Measure {
        var bytes = 0
        var newlines = 0
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            bytes += when {
                cp < 0x80 -> {
                    if (cp == '\n'.code) newlines++
                    1
                }
                cp < 0x800 -> 2
                cp < 0x10000 -> 3
                else -> 4
            }
            if (bytes > budget) break
            i += Character.charCount(cp)
        }
        return Utf8Measure(bytes, newlines)
    }

    /** 截到字节预算内，顺带数出截断部分的 `\n` 个数：不切代理对、不切多字节字符。 */
    private fun capUtf8(
        text: String,
        maxBytes: Int,
    ): Utf8Cap {
        var bytes = 0
        var newlines = 0
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val size = when {
                cp < 0x80 -> {
                    if (cp == '\n'.code) newlines++
                    1
                }
                cp < 0x800 -> 2
                cp < 0x10000 -> 3
                else -> 4
            }
            if (bytes + size > maxBytes) break
            bytes += size
            i += Character.charCount(cp)
        }
        return Utf8Cap(text.substring(0, i), newlines)
    }

    /** 卡片数量上限：超出的文件不建视图，只报个数。 */
    fun visibleFiles(total: Int): VisibleFiles {
        if (total <= MAX_FILES) return VisibleFiles(total, 0)
        return VisibleFiles(MAX_FILES, total - MAX_FILES)
    }
}
