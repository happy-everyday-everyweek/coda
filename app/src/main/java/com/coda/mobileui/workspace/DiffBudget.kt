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
        // 度量与封顶同一趟（OCR r1）：几十 MB 的生成文件不再走两遍——
        // 一遍量出来超预算、另一遍才截断——capUtf8 在主线程上只扫一遍，
        // 字节超限即停，行数与字节的计数逻辑也只写一份。
        val cap = capUtf8(text, MAX_DIFF_BYTES)
        if (cap.complete) {
            if (cap.newlines + 1 <= MAX_DIFF_LINES) return TrimmedText(text, false)
            // 与下面分支保持一致，用惰性序列（OCR low #828）：split('\n') 会先把
            // 整个文本物化成一串 String，几十万行的短行文本就是几十万个对象，
            // 而这里本来就是为了限制主线程上的这部分开销。
            return TrimmedText(text.lineSequence().take(MAX_DIFF_LINES).joinToString("\n"), true)
        }
        // 与上面分支保持一致，用惰性序列（OCR low #828）：split('\n') 会先把
        // 整个 cap 结果物化成一串 String，1.5M 字符的短行文本就是几十万个对象，
        // 而这里本来就是为了限制主线程上的这部分开销。
        if (cap.newlines + 1 <= MAX_DIFF_LINES) return TrimmedText(cap.text, true)
        return TrimmedText(
            cap.text
                .lineSequence()
                .take(MAX_DIFF_LINES)
                .joinToString("\n"),
            true,
        )
    }

    /** capUtf8 的结果：截断后的文本、其中 `\n` 个数，以及是否完整容纳了整个输入。 */
    private data class Utf8Cap(
        val text: String,
        val newlines: Int,
        val complete: Boolean,
    )

    /**
     * 一趟完成字节封顶与度量：完整输入（[Utf8Cap.complete]）时 text 就是
     * 原文、newlines 是全文 `\n` 数；超预算时 text 是安全截断的原文前缀
     * （不切代理对、不切多字节字符）。不再单独全文扫描，字节大小表也只写一份。
     */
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
        return Utf8Cap(text.substring(0, i), newlines, i == text.length)
    }

    /** 卡片数量上限：超出的文件不建视图，只报个数。 */
    fun visibleFiles(total: Int): VisibleFiles {
        if (total <= MAX_FILES) return VisibleFiles(total, 0)
        return VisibleFiles(MAX_FILES, total - MAX_FILES)
    }
}
