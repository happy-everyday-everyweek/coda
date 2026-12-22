package com.coda.palette

import com.coda.palette.scheme.Scheme
import com.coda.palette.scheme.SchemeContent
import com.coda.palette.scheme.SchemeExpressive
import com.coda.palette.scheme.SchemeFidelity
import com.coda.palette.scheme.SchemeFruitSalad
import com.coda.palette.scheme.SchemeMonochrome
import com.coda.palette.scheme.SchemeNeutral
import com.coda.palette.scheme.SchemeRainbow
import com.coda.palette.scheme.SchemeTonalSpot
import com.coda.palette.scheme.SchemeVibrant
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 对 vendored 的 `Scheme*` 子类与 `Scheme.equals` 做的小修验证（见 docs/vendor-material-color-utilities.md）。
 *
 * 这些不是算法改动：`Scheme*` 的列表构造器在 `super(...)` 参数里先用第一个种子色算调色板，
 * 空列表原本会先抛 IndexOutOfBoundsException；`Scheme.equals` 原本用 `instanceof`，
 * 与 hashCode 的字段比较不对称。
 */
class SchemeBehaviorTest {
    /** 一个只用来验证 equals 对称性的 Scheme 子类（与父类字段全同）。 */
    private class SubScheme : Scheme()

    @Test
    fun emptySourceColorListIsRejectedByAllSchemeSubclasses() {
        val constructors: List<Pair<String, () -> Any>> =
            listOf(
                "SchemeContent" to { SchemeContent(emptyList(), false, 0.0) },
                "SchemeExpressive" to { SchemeExpressive(emptyList(), false, 0.0) },
                "SchemeFidelity" to { SchemeFidelity(emptyList(), false, 0.0) },
                "SchemeFruitSalad" to { SchemeFruitSalad(emptyList(), false, 0.0) },
                "SchemeMonochrome" to { SchemeMonochrome(emptyList(), false, 0.0) },
                "SchemeNeutral" to { SchemeNeutral(emptyList(), false, 0.0) },
                "SchemeRainbow" to { SchemeRainbow(emptyList(), false, 0.0) },
                "SchemeTonalSpot" to { SchemeTonalSpot(emptyList(), false, 0.0) },
                "SchemeVibrant" to { SchemeVibrant(emptyList(), false, 0.0) },
            )
        for ((name, make) in constructors) {
            val ex =
                runCatching { make() }.exceptionOrNull()
            assertTrue("$name 空列表应抛 IllegalArgumentException，实际是 $ex", ex is IllegalArgumentException)
        }
    }

    @Test
    fun schemeEqualsIsSymmetricAcrossSubclasses() {
        val base = Scheme()
        val sub = SubScheme()
        // 字段都为 0，以前 instanceof 会让 base.equals(sub) 为 true、sub.equals(base) 为 false。
        assertFalse("base.equals(sub) 应为 false", base == sub)
        assertFalse("sub.equals(base) 应为 false", sub == base)
        assertTrue("同一类型空 Scheme 仍相等", Scheme() == Scheme())
        assertTrue("同一子类不同实例仍相等", SubScheme() == SubScheme())
    }
}
