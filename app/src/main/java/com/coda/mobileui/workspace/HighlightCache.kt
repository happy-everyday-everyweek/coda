package com.coda.mobileui.workspace

/**
 * 增量高亮的缓存键与移除阈值（#778、#779、#781）。
 *
 * 增量复用（#495）省下了每敲一键重建数千 span 的开销，但它的正确性依赖
 * 「上一轮的 token 坐标仍与当前 span 对齐」。三个前提缺一不可：
 *
 * - 同一个文本缓冲区。高亮器是单例，多个编辑器标签可能同语言，
 *   不区分 Editable 就会把别人的 token 当成自己的历史（#781）。
 * - 同一套规则实例与**同一份配色**。文本没变时 diff 的 remove 为空，
 *   保留的前缀 span 会留着旧颜色，切主题后文档半新半旧（#779）。
 * - 长度没变。用户删除字符后 Editable 会把后续 span 左移，
 *   而 lastTokens 记的还是旧坐标，拿它当移除阈值会漏掉已移位的陈旧 span，
 *   新旧 span 在同一区间叠加（#778）。
 *
 * 任何一项不满足就整篇重建：正确性优先，重建的代价只是一次线性扫描。
 */
internal object HighlightCache {
    /**
     * 一次扫描的身份。[buffer] 用 Editable 引用本身（按引用比较）。
     *
     * [revision] 是编辑代号，由调用方的 TextWatcher 递增。不能只用长度：
     * 覆盖选区、粘贴替换、输入法组词、撤销回同长度都会让四个字段完全相同，
     * 而 `Editable.replace` 会把落在替换区内的 SPAN_EXCLUSIVE_EXCLUSIVE span 全部丢掉——
     * 重扫得到相同 token、diff.remove 为空、什么都不补，那段就永久失去高亮。
     *
     * revision 没有默认值（OCR #961）：漏传会让等长替换退化成「仅按长度判等」，
     * #778 的失效模式原样复发；不给默认值让漏传直接编译失败，而不是靠注释约定。
     */
    class Key(
        buffer: Any,
        val rules: LanguageRules,
        val palette: CodePalette,
        val length: Int,
        // 不给默认值（OCR #961）：漏传 revision 会让等长替换退化成「只按长度判等」，
        // #778 的陈旧 span 问题原样复发。这里让漏传直接编译失败，而不是靠注释约束。
        val revision: Long,
    ) {
        /**
         * 弱引用持有缓冲区。
         *
         * 高亮器是单例，强引用会把最后一个编辑器的整份文本（上限 20 万字符）
         * 连同 token 列表一直钉在内存里——标签关掉也回收不了。
         * 弱引用不影响身份比较：回收后 get() 为 null，自然判为不可复用。
         */
        private val bufferRef = java.lang.ref.WeakReference(buffer)

        fun sameBuffer(other: Any): Boolean = bufferRef.get() === other

        /** 两个键是否指向同一个仍存活的缓冲区；任一侧被回收都判否。 */
        fun sameAs(other: Key): Boolean {
            val mine = bufferRef.get() ?: return false
            return other.sameBuffer(mine)
        }

        /**
         * 完整的复用判定：缓冲区同一且存活，规则实例、配色、长度、编辑计数全等。
         * 身份字段清单与比较逻辑收敛在这一处（#779）：给 Key 新增身份维度时
         * 只改这里，reusable 不会漏掉新字段而静默放宽判定。
         */
        fun matches(other: Key): Boolean =
            sameAs(other) &&
                rules === other.rules &&
                palette == other.palette &&
                length == other.length &&
                revision == other.revision
    }

    /** 上一轮的历史能否用于本次增量。 */
    fun reusable(
        previous: Key?,
        current: Key,
    ): Boolean {
        if (previous == null) return false
        // 比较逻辑在 Key.matches() 一处维护，新增身份字段时不会漏改（#779）。
        return previous.matches(current)
    }

    // 曾用 31 进制内容指纹判「等长编辑」，已废弃：31 在 mod 2^64 下可逆，
    // "Aa" 与 "BB" 这类相邻差值满足 d2=-31*d1 的文本**必然**碰撞（OCR medium），
    // 且节流窗口内 A→B→A 指纹不变。正确设计是调用方 TextWatcher 的单调计数，
    // 由 Key.revision 承载，见 CodeHighlighter.apply 的 editRevision 参数。

    /**
     * 从哪个偏移开始移除既有 span。
     *
     * 返回 0 表示整篇移除。长度变过或历史不可复用时必须整篇来：
     * span 的实际位置已经与 [firstChanged]（来自旧 token 坐标）不在同一坐标系里。
     *
     * [reusable] 缺省为 false（OCR medium）：默认 true 时调用方漏传会把陈旧历史
     * 当成可增量，#778 的失效模式原样复发；漏传宁可整篇重建。生产调用方
     * CodeHighlighter.apply 显式传入 reusable 判定结果；测试要验证增量路径时
     * 也须显式传 reusable = true。
     */
    fun removeFrom(
        previousLength: Int,
        currentLength: Int,
        firstChanged: Int,
        reusable: Boolean = false,
    ): Int {
        if (!reusable) return 0
        if (previousLength != currentLength) return 0
        return firstChanged.coerceIn(0, currentLength)
    }
}
