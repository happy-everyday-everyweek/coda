package com.coda.mobileui

import com.coda.mobileui.core.AgentAssets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * 快照键的单一出处（OCR #902）。
 *
 * 快照键原来在 [SnapshotFallback] 与 SettingsData（snapshotKeyFor / hasSnapshot /
 * cached* / prewarm）里各写一遍字面量。两边只要有一处改名，预热就会把空快照落在
 * 一个没人查的键上，`hasSnapshot` 永远为 false，
 * ensureSnapshot → prewarm → onDone → renderPage 退化成死循环，页面停在「正在读取」。
 *
 * 这里锁两件事：
 * 1. 页面键 → 快照键的映射与各页面构建器预热/读取的键完全一致；
 * 2. 两个文件里不再出现裸键字面量（只允许 SnapshotKeys 与 `settings_reload:` 拼装）。
 */
class SnapshotKeyParityTest {
    private fun source(relative: String): String? {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            val candidate = File(dir, relative)
            if (candidate.isFile) return candidate.readText()
            dir = dir.parentFile
        }
        return null
    }

    /** 去掉注释，避免 KDoc 里引用的键名与 `it.message ?: …` 之类被误判成字面量。 */
    private fun code(text: String): String {
        val out = StringBuilder(text.length)
        var i = 0
        var inString = false
        while (i < text.length) {
            val c = text[i]
            val next = text.getOrNull(i + 1)
            val escaped = inString && c == '\\'
            val quote = c == '"'
            val lineComment = !inString && c == '/' && next == '/'
            val blockComment = !inString && c == '/' && next == '*'
            when {
                escaped -> {
                    out.append(c)
                    if (i + 1 < text.length) out.append(text[i + 1])
                    i += 2
                    continue
                }

                quote -> {
                    inString = !inString
                    out.append(c)
                }

                lineComment -> {
                    while (i < text.length && text[i] != '\n') i++
                    continue
                }

                blockComment -> {
                    val end = text.indexOf("*/", i + 2)
                    i = if (end < 0) text.length else end + 2
                    continue
                }

                else -> {
                    out.append(c)
                }
            }
            i++
        }
        return out.toString()
    }

    @Test
    fun `每个设置页的快照键都能被预热与查询一致地构造`() {
        // snapshotKeyFor 的每个分支都必须是「预热能认、hasSnapshot 能认」的键。
        val cases =
            listOf(
                SettingsDetailActivity.PAGE_PROVIDERS to SnapshotKeys.PROVIDERS,
                SettingsDetailActivity.PAGE_PROVIDERS_OF_KIND to SnapshotKeys.PROVIDERS,
                SettingsDetailActivity.PAGE_SUBAGENTS to SnapshotKeys.assets(AgentAssets.Kind.SUBAGENT.name),
                SettingsDetailActivity.PAGE_SKILLS to SnapshotKeys.assets(AgentAssets.Kind.SKILL.name),
                SettingsDetailActivity.PAGE_COMMANDS to SnapshotKeys.assets(AgentAssets.Kind.COMMAND.name),
                SettingsDetailActivity.PAGE_AUTOMATIONS to SnapshotKeys.AUTOMATIONS,
                SettingsDetailActivity.PAGE_HOOKS to SnapshotKeys.HOOKS,
                SettingsDetailActivity.PAGE_SYSTEM_PROMPT to SnapshotKeys.SYSPROMPTS,
                SettingsDetailActivity.PAGE_PET to SnapshotKeys.PETS,
                SettingsDetailActivity.PAGE_PET_APPEARANCE to SnapshotKeys.PETS,
                SettingsDetailActivity.PAGE_CODA_BOT_APPEARANCE to SnapshotKeys.PETS,
            )
        cases.forEach { (page, expected) ->
            assertEquals("#902：$page 页的快照键应与预热用的一致", expected, SettingsData.snapshotKeyFor(page))
        }
        assertNull("不读磁盘的页面不该有快照键", SettingsData.snapshotKeyFor(SettingsDetailActivity.PAGE_ABOUT))
    }

    @Test
    fun `assets 键的构造与解析是同一份规则`() {
        AgentAssets.Kind.values().forEach { kind ->
            val key = SnapshotKeys.assets(kind.name)
            assertTrue("#902：$key 应被认作资产键", key.startsWith(SnapshotKeys.ASSETS_PREFIX))
            assertEquals("#902：$key 应解析回 $kind", kind, SnapshotKeys.assetKindOrNull(key))
            // 空快照兜底落下的键必须与预热/查询的键逐字相同，否则落了也没人读。
            val (fallbackKey, value) = SnapshotFallback.emptyFor(key, null)!!
            assertEquals(key, fallbackKey)
            assertTrue(value is List<*> && value.isEmpty())
        }
        assertNull("未知资产类型解析不出种类", SnapshotKeys.assetKindOrNull("assets:NOPE"))
        assertNull("不是资产键就不该解析", SnapshotKeys.assetKindOrNull("providers"))
    }

    @Test
    fun `hooks 键的构造与识别是同一份规则`() {
        val wp = "/sdcard/Coda/workspace"
        val key = SnapshotKeys.hooks(wp)
        assertEquals("hooks:$wp", key)
        assertTrue("裸 hooks 页键属于 hooks 一类", SnapshotKeys.isHooks(SnapshotKeys.HOOKS))
        assertTrue("带工作区路径的键属于 hooks 一类", SnapshotKeys.isHooks(key))
        assertFalse("providers 不是 hooks 键", SnapshotKeys.isHooks(SnapshotKeys.PROVIDERS))
        // 页面用裸键预热，hasSnapshot 与缓存查的是带路径的键，两者必须对得上。
        val (fallbackKey, _) = SnapshotFallback.emptyFor(SnapshotKeys.HOOKS, wp)!!
        assertEquals(key, fallbackKey)
    }

    @Test
    fun `失败原因兜底只有一份字面量`() {
        assertEquals("读取失败", SNAPSHOT_READ_FAILED_REASON)
        // 默认原因与常量一致：页面错误行与快照里记的原因不会各写各的。
        SnapshotFallback.emptyFor(SnapshotKeys.PROVIDERS, null)
        assertEquals(SNAPSHOT_READ_FAILED_REASON, SnapshotFallback.reasonFor(SnapshotKeys.PROVIDERS))
        SnapshotFallback.clearReason(SnapshotKeys.PROVIDERS)
    }

    @Test
    fun `SettingsData 里不再有裸快照键字面量`() {
        // 键的定义只留在 SnapshotKeys / 前缀常量里；SettingsData 一旦重新写字面量，
        // 就又回到「两边各写一遍、靠巧合一致」的状态（OCR #902 的原始缺陷）。
        val text = source("app/src/main/java/com/coda/mobileui/SettingsData.kt")
        assumeTrue("找不到 SettingsData.kt，跳过源码级守卫", text != null)
        val code = code(text!!)
        listOf(
            "\"providers\"",
            "\"automations\"",
            "\"sysprompts\"",
            "\"hooks\"",
            "\"hooks:",
            "\"assets:",
        ).forEach { literal ->
            assertFalse("#902：SettingsData.kt 里还有裸快照键字面量 $literal", code.contains(literal))
        }
        // 失败原因的兜底不再另写一遍字面量（页面上的「读取失败」标题是另一回事）。
        assertFalse("#902：失败原因兜底应引用 SNAPSHOT_READ_FAILED_REASON", code.contains("?: \"读取失败\""))
    }

    @Test
    fun `快照键字面量在 SnapshotFallback 里只出现一次`() {
        // 单一出处：每个键的字面量只允许出现在 SnapshotKeys / 前缀常量声明处。
        val text = source("app/src/main/java/com/coda/mobileui/SnapshotFallback.kt")
        assumeTrue("找不到 SnapshotFallback.kt，跳过源码级守卫", text != null)
        val code = code(text!!)
        listOf("\"providers\"", "\"automations\"", "\"sysprompts\"", "\"hooks\"", "\"hooks:\"", "\"assets:\"", "\"读取失败\"")
            .forEach { literal ->
                assertEquals("#902：$literal 应只在 SnapshotKeys 里定义一次", 1, Regex(Regex.escape(literal)).findAll(code).count())
            }
    }
}
