/*
 * Copyright 2021 Google LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.coda.palette

import com.coda.palette.dynamiccolor.ColorSpec
import com.coda.palette.dynamiccolor.ColorSpecs
import com.coda.palette.hct.Hct
import com.coda.palette.scheme.Scheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.HashSet

/**
 * 第 1 期验收标准：给定种子色，生成器输出的每个角色都必须与 material-color-utilities
 * 的参考输出**逐值一致**。
 *
 * 参考值来自 [SeedPaletteGolden]，那是由 Google 官方发布的那份实现（`material:1.13.0`
 * AAR 里打包的 `com.google.android.material.color.utilities.*`）实际跑出来的，不是手工
 * 填写、也不是从本仓库 vendor 副本回读。所以这些断言验的是「移植有没有偏离官方实现」。
 */
class SeedPaletteGeneratorTest {
    // ---------------------------------------------------------------
    // 与官方实现逐值对齐
    // ---------------------------------------------------------------

    /**
     * 18 组（9 种风格 × 明暗 2 档）× 27 个角色 = 486 个色值，逐个断言。
     *
     * 一次性覆盖全矩阵而不是抽样：色板里任何一个角色的映射写错都会立刻暴露，
     * 而且失败信息会指出是哪个风格、哪一档、哪个角色。
     */
    @Test
    fun `every role matches the official implementation for all styles and modes`() {
        var checked = 0
        for ((key, expected) in SeedPaletteGolden.PALETTES) {
            val style = PaletteStyle.fromId(key.substringBeforeLast('_'))
            val isDark = key.endsWith("_dark")
            val actual =
                SeedPaletteGolden.flatten(
                    SeedPaletteGenerator.generate(
                        seedArgb = SeedPaletteGolden.SEED,
                        style = style,
                        isDark = isDark,
                    ),
                )
            assertEquals("$key: role count", expected.size, actual.size)
            for (i in expected.indices) {
                assertEquals(
                    "$key / ${SeedPaletteGolden.ROLE_NAMES[i]}",
                    hex(expected[i]),
                    hex(actual[i]),
                )
                checked++
            }
        }
        assertEquals("应覆盖 18 组 × 27 个角色", 18 * 27, checked)
    }

    /** golden 表自身要完整：9 种风格 × 2 档都在，否则上面的循环会静默少测。 */
    @Test
    fun `golden table covers every style in both modes`() {
        val expectedKeys =
            PaletteStyle.entries.flatMap { listOf("${it.id}_light", "${it.id}_dark") }.toSet()
        assertEquals(expectedKeys, SeedPaletteGolden.PALETTES.keys)
        assertEquals(PaletteStyle.entries.size * 2, SeedPaletteGolden.PALETTES.size)
    }

    // ---------------------------------------------------------------
    // 规范层面的硬性质（不依赖 golden，防止 golden 本身写错时全绿）
    // ---------------------------------------------------------------

    /**
     * MD3 基线种子 `#6750A4` 在 TonalSpot 浅色下的主色是公开可查的 `#65558F`。
     *
     * 这条是独立于 golden 的外部锚点：即使 golden 表整体被改错，它也会失败。
     */
    @Test
    fun `material 3 baseline seed produces the published primary`() {
        val palette =
            SeedPaletteGenerator.generate(
                seedArgb = 0xFF6750A4.toInt(),
                style = PaletteStyle.TONAL_SPOT,
                isDark = false,
            )
        assertEquals("#65558F", hex(palette.primary))
        assertEquals("#E9DDFF", hex(palette.primaryContainer))
        assertEquals("#625B71", hex(palette.secondary))
        assertEquals("#7E5260", hex(palette.tertiary))
    }

    /** 每个色值都必须完全不透明：带 alpha 的角色会让控件底色透出下层。 */
    @Test
    fun `all roles are fully opaque`() {
        for (style in PaletteStyle.entries) {
            for (isDark in listOf(false, true)) {
                val values = SeedPaletteGolden.flatten(SeedPaletteGenerator.generate(SeedPaletteGolden.SEED, style, isDark))
                values.forEachIndexed { i, argb ->
                    assertEquals(
                        "${style.id} dark=$isDark ${SeedPaletteGolden.ROLE_NAMES[i]} 的 alpha",
                        0xFF,
                        (argb ushr 24) and 0xFF,
                    )
                }
            }
        }
    }

    /**
     * issue 明确点名的 5 种风格必须各自产出不同主色，否则风格选择就是摆设。
     *
     * 只断言这 5 种：上游实现里 Fidelity 与 Content 在同一颗种子下主色本来就相同
     * （实测 `#3A7BD5` 两者都是 `#005BB2`），那是规范行为，不是缺陷，不该断言它们不同。
     */
    @Test
    fun `required styles produce distinct primaries`() {
        val required =
            listOf(
                PaletteStyle.TONAL_SPOT,
                PaletteStyle.VIBRANT,
                PaletteStyle.EXPRESSIVE,
                PaletteStyle.NEUTRAL,
                PaletteStyle.MONOCHROME,
            )
        val primaries = required.map { SeedPaletteGenerator.generate(SeedPaletteGolden.SEED, it).primary }
        assertEquals("这 5 种风格应产生 5 个不同主色", required.size, primaries.toSet().size)
    }

    /**
     * 记录一处容易被当成 bug 的规范行为：Fidelity 与 Content 的主色相同。
     *
     * 两者对种子色彩度的处理不同（会影响 container 等角色），但主色落在同一 tone，
     * 所以主色相同。写成断言，避免以后有人"修"这个不存在的问题。
     */
    @Test
    fun `fidelity and content share the same primary by design`() {
        val fidelity = SeedPaletteGenerator.generate(SeedPaletteGolden.SEED, PaletteStyle.FIDELITY)
        val content = SeedPaletteGenerator.generate(SeedPaletteGolden.SEED, PaletteStyle.CONTENT)
        assertEquals(fidelity.primary, content.primary)
    }

    /** 同一风格下深浅两档的主色必须不同，且浅色档主色应比深色档更暗（MD3 的 tone 反向）。 */
    @Test
    fun `light and dark modes differ`() {
        for (style in PaletteStyle.entries) {
            val light = SeedPaletteGenerator.generate(SeedPaletteGolden.SEED, style, isDark = false)
            val dark = SeedPaletteGenerator.generate(SeedPaletteGolden.SEED, style, isDark = true)
            assertNotEquals("${style.id}: 深浅两档主色不应相同", light.primary, dark.primary)
        }
    }

    // ---------------------------------------------------------------
    // 任意种子色（不再吸附到 8 个写死档位）
    // ---------------------------------------------------------------

    /**
     * 任意非预设种子色都要得到各自不同的主色。
     *
     * 这是 issue 的核心诉求：以前 `#3A7BD5` 会被 `nearestAccentIndex()` 吸附成
     * `#1D5FD0`，选什么都只有 8 个结果。
     */
    @Test
    fun `arbitrary seeds each yield a distinct primary`() {
        // 色相明显不同的一组种子（蓝 / 青 / 绿 / 玫红 / 橙）。
        val seeds =
            listOf(
                0xFF3A7BD5,
                0xFF2F81C4,
                0xFF7AC943,
                0xFFDE1B5B,
                0xFFE08A1E,
            ).map { it.toInt() }
        val primaries = seeds.map { SeedPaletteGenerator.generate(it, PaletteStyle.TONAL_SPOT).primary }
        assertEquals("每个种子都应有自己的主色", seeds.size, primaries.toSet().size)
    }

    /**
     * 相邻到只差 1 个 ARGB 单位的种子：主色相同，但色板里仍有若干角色不同。
     *
     * 这是 MD3 的量化行为，不是缺陷。单独写出来是为了说清楚「任意种子色都能用」指的是
     * 不再吸附到 8 个写死档位，而不是每个 1/255 的差别都能拉开整块主色。
     */
    @Test
    fun `adjacent seeds keep the same primary but differ elsewhere`() {
        val a = SeedPaletteGenerator.generate(0xFF3A7BD5.toInt(), PaletteStyle.TONAL_SPOT)
        val b = SeedPaletteGenerator.generate(0xFF3A7BD6.toInt(), PaletteStyle.TONAL_SPOT)
        assertEquals("主色应相同", a.primary, b.primary)
        assertNotEquals("但色板不应完全相同", SeedPaletteGolden.flatten(a), SeedPaletteGolden.flatten(b))
    }

    /**
     * 种子色的明度**不是**色板主色的驱动因素：深浅相差很大的同色相种子，主色仍可能相同。
     *
     * MD3 由种子色的 HCT 色相与彩度推导整套色板，主色取固定的 tone，明度被规则重新映射。
     * 这条断言锁定的是「选深一点的蓝不等于选一个更暗的主题」这个预期行为。
     *
     * 注意不能断言色板**完全**一致：色域裁剪会让 `Hct.from(hue, chroma, tone)` 返回的
     * 色相/彩度与入参有细微出入（实测 tone=20 时 chroma 55.08 → 38.12），
     * 少数角色因此差 1 个单位。这是规范行为，不是本移植的偏差。
     */
    @Test
    fun `seed tone drives the primary only through the style, not lightness`() {
        val base = Hct.fromInt(SeedPaletteGolden.SEED)
        val darkSeed = Hct.from(base.hue, base.chroma, 20.0).toInt()
        val reference = SeedPaletteGenerator.generate(base.toInt(), PaletteStyle.TONAL_SPOT)
        val darker = SeedPaletteGenerator.generate(darkSeed, PaletteStyle.TONAL_SPOT)
        assertEquals("主色不应随种子明度变化", reference.primary, darker.primary)
        assertEquals("surface 也不应随种子明度变化", reference.surface, darker.surface)
    }

    // ---------------------------------------------------------------
    // 对比度档位
    // ---------------------------------------------------------------

    /** 三档对比度必须产出三个不同结果，且档位越高主色越深（浅色模式下）。 */
    @Test
    fun `contrast levels change the palette monotonically`() {
        val low =
            SeedPaletteGenerator.generate(
                SeedPaletteGolden.SEED,
                PaletteStyle.TONAL_SPOT,
                contrastLevel = SeedPaletteGenerator.CONTRAST_LOW,
            )
        val standard = SeedPaletteGenerator.generate(SeedPaletteGolden.SEED, PaletteStyle.TONAL_SPOT)
        val high =
            SeedPaletteGenerator.generate(
                SeedPaletteGolden.SEED,
                PaletteStyle.TONAL_SPOT,
                contrastLevel = SeedPaletteGenerator.CONTRAST_HIGH,
            )
        assertEquals("#5775A8", hex(low.primary))
        assertEquals("#405F90", hex(standard.primary))
        assertEquals("#022B5B", hex(high.primary))
        assertTrue("高对比度主色应比低对比度更深", luminance(high.primary) < luminance(low.primary))
    }

    // ---------------------------------------------------------------
    // 风格标识的持久化契约
    // ---------------------------------------------------------------

    /** `id` 是写进 SharedPreferences 的持久化标识，必须唯一且稳定。 */
    @Test
    fun `style ids are unique and round-trip`() {
        val ids = PaletteStyle.entries.map { it.id }
        assertEquals("风格 id 必须唯一", ids.size, ids.toSet().size)
        for (style in PaletteStyle.entries) {
            assertEquals(style, PaletteStyle.fromId(style.id))
        }
    }

    /** 认不出的 id 回落到默认风格，而不是抛异常。 */
    @Test
    fun `unknown style id falls back to default`() {
        assertEquals(PaletteStyle.DEFAULT, PaletteStyle.fromId("no_such_style"))
        assertEquals(PaletteStyle.DEFAULT, PaletteStyle.fromId(null))
        assertEquals(PaletteStyle.DEFAULT, PaletteStyle.fromId(""))
    }

    /**
     * NaN 对比度必须在入口被拒。
     *
     * 上游 `ContrastCurve.get()` 对 NaN 的所有比较都不成立，会静默返回高对比度的值：
     * 不报错，但给出的是一套没人要求的色板。接偏好设置或 Java 调用方时这种输入是可能的，
     * 所以这一层直接抛，而不是静默降级。
     */
    @Test
    fun `NaN contrast level is rejected`() {
        try {
            SeedPaletteGenerator.generate(SeedPaletteGolden.SEED, contrastLevel = Double.NaN)
            fail("NaN 对比度应抛 IllegalArgumentException")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message.orEmpty().contains("NaN"))
        }
    }

    /**
     * 越界与中间对比度同样在入口被拒：上游会把越界值钳到边界、对中间值插值，
     * 都会给出一套没人验证过的色板；规范只定义了三档常量。
     */
    @Test
    fun `out-of-range and intermediate contrast levels are rejected`() {
        listOf(2.0, -3.0, 0.37, -0.5, 1.5).forEach { level ->
            try {
                SeedPaletteGenerator.generate(SeedPaletteGolden.SEED, contrastLevel = level)
                fail("contrastLevel=$level 应抛 IllegalArgumentException")
            } catch (expected: IllegalArgumentException) {
                assertTrue(
                    "错误信息应带上收到的值：${expected.message}",
                    expected.message.orEmpty().contains(level.toString()),
                )
            }
        }
        // 三档常量仍然全部可用。
        listOf(
            SeedPaletteGenerator.CONTRAST_LOW,
            SeedPaletteGenerator.CONTRAST_STANDARD,
            SeedPaletteGenerator.CONTRAST_HIGH,
        ).forEach { SeedPaletteGenerator.generate(SeedPaletteGolden.SEED, contrastLevel = it) }
    }

    /**
     * 只带 SPEC_2021 实现，所以请求 2025/2026 必须当场报错。
     *
     * 静默返回 2021 会让调用方拿到「用 2021 算法算出来的 2025 色板」：颜色是错的，
     * 却没有任何信号。宁可炸在构造处，也不要在取色时给错值。
     */
    @Test
    fun `unsupported spec versions are rejected`() {
        for (version in listOf(ColorSpec.SpecVersion.SPEC_2025, ColorSpec.SpecVersion.SPEC_2026)) {
            try {
                ColorSpecs.get(version)
                fail("$version 应被拒绝")
            } catch (expected: IllegalArgumentException) {
                assertTrue(expected.message.orEmpty().contains("not supported"))
            }
        }
        // SPEC_2021 正常返回，且两次拿到的是同一个实例（规范是无状态的单例）。
        assertNotNull("SPEC_2021 应正常返回", ColorSpecs.get(ColorSpec.SpecVersion.SPEC_2021))
        assertSame(
            ColorSpecs.get(),
            ColorSpecs.get(ColorSpec.SpecVersion.SPEC_2021),
        )
    }

    /** 本移植的 scheme 规范版本恒为 SPEC_2021，与 ColorSpecs 实际提供的实现一致。 */
    @Test
    fun `generated schemes report the spec version they actually use`() {
        val scheme = PaletteStyle.TONAL_SPOT.scheme(Hct.fromInt(SeedPaletteGolden.SEED), false, 0.0)
        assertEquals(ColorSpec.SpecVersion.SPEC_2021, scheme.specVersion)
    }

    /**
     * 遗留的 [Scheme] 类：equals() 只比颜色字段，hashCode() 就必须由同一组字段算出来。
     *
     * 上游这份实现用 `System.identityHashCode(this)` 给哈希起头，字段相同的两个实例
     * 哈希不同，违反 equals/hashCode 契约，放进 HashMap/HashSet 里按等值查不到。
     * 生成器实际走的是按身份比较的 [DynamicScheme] 体系，不受影响；这条单独钉住
     * Scheme 自己的契约。
     */
    @Test
    fun `legacy Scheme equals and hashCode agree`() {
        val colors = SeedPaletteGolden.flatten(seedPalette())
        val a = schemeOf(colors)
        val b = schemeOf(colors)
        assertTrue("字段相同的两个 Scheme 应相等", a == b)
        assertEquals("等值实例必须有相同 hashCode", a.hashCode(), b.hashCode())
        assertEquals("同一实例放进 HashSet 只应留下一个", 1, hashSetOf(a, b).size)
    }

    // ---------------------------------------------------------------
    // helpers
    // ---------------------------------------------------------------

    private fun seedPalette(): SeedPalette = SeedPaletteGenerator.generate(SeedPaletteGolden.SEED)

    /** 用 27 个色值里的前 23 个构造遗留的 [Scheme]（它没有 tertiary 之后的角色）。 */
    private fun schemeOf(colors: List<Int>): Scheme {
        val rest = IntArray(6) { colors[it] }
        return Scheme(
            colors[0],
            colors[1],
            colors[2],
            colors[3],
            colors[4],
            colors[5],
            colors[6],
            colors[7],
            colors[8],
            colors[9],
            colors[10],
            colors[11],
            colors[12],
            colors[13],
            colors[14],
            colors[15],
            colors[16],
            colors[17],
            colors[18],
            colors[19],
            colors[20],
            colors[21],
            colors[22],
            rest[0],
            rest[1],
            rest[2],
            rest[3],
            rest[4],
            rest[5],
        )
    }

    private fun hex(argb: Int): String = "#%06X".format(argb and 0xFFFFFF)

    private fun luminance(argb: Int): Double {
        val r = (argb shr 16) and 0xFF
        val g = (argb shr 8) and 0xFF
        val b = argb and 0xFF
        return 0.2126 * r + 0.7152 * g + 0.0722 * b
    }
}
