package com.coda.mobileui.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 内置市场的「是否已添加」判定（#209/#210）。
 *
 * 旧实现用原始字符串的子串包含：fork 仓库会被误判成已添加，
 * 而 URL 写法或 .git 后缀又匹配不上。这里断言归一化后的精确匹配口径。
 */
class BuiltinMarketplacesTest {
    private fun mp(
        id: String,
        name: String = "",
    ) = CodaExtras.PluginMarketplace(
        id = id,
        name = name,
        description = null,
        pluginCount = 0,
        isOfficial = false,
        lastUpdated = null,
        refreshFailure = null,
    )

    @Test
    fun exactSourceMatches() {
        assertTrue(BuiltinMarketplaces.claudeCodeOfficial.isConfigured(listOf(mp("anthropics/claude-code"))))
    }

    @Test
    fun aliasMatches() {
        assertTrue(BuiltinMarketplaces.claudeCodeOfficial.isConfigured(listOf(mp("claude-code-plugins"))))
    }

    @Test
    fun nameFieldAlsoMatches() {
        assertTrue(BuiltinMarketplaces.claudeCodeOfficial.isConfigured(listOf(mp("x", "claude-code-plugins"))))
    }

    @Test
    fun forkRepoIsNotTreatedAsConfigured() {
        // 子串匹配的老毛病：fork 与近似名会把内置条目从「待添加」里抹掉。
        assertFalse(BuiltinMarketplaces.claudeCodeWorkflows.isConfigured(listOf(mp("claude-code-workflows-fork"))))
        assertFalse(BuiltinMarketplaces.anthropicSkills.isConfigured(listOf(mp("my-anthropics/skills"))))
    }

    @Test
    fun urlFormMatches() {
        assertTrue(
            BuiltinMarketplaces.anthropicSkills.isConfigured(listOf(mp("https://github.com/anthropics/skills"))),
        )
    }

    @Test
    fun gitSuffixAndTrailingSlashMatch() {
        assertTrue(BuiltinMarketplaces.anthropicSkills.isConfigured(listOf(mp("anthropics/skills.git"))))
        assertTrue(BuiltinMarketplaces.anthropicSkills.isConfigured(listOf(mp("anthropics/skills/"))))
    }

    @Test
    fun sshFormMatches() {
        assertTrue(BuiltinMarketplaces.anthropicSkills.isConfigured(listOf(mp("git@github.com:anthropics/skills.git"))))
    }

    @Test
    fun caseInsensitive() {
        assertTrue(BuiltinMarketplaces.anthropicSkills.isConfigured(listOf(mp("Anthropics/Skills"))))
    }

    @Test
    fun unrelatedEntryDoesNotMatch() {
        assertFalse(BuiltinMarketplaces.anthropicSkills.isConfigured(listOf(mp("someone/other"))))
        assertFalse(BuiltinMarketplaces.anthropicSkills.isConfigured(emptyList()))
    }

    @Test
    fun sourceAlwaysParticipatesEvenIfAliasesOmitIt() {
        // #210：source 必须是单一数据源，aliases 不再手抄一份。
        val b =
            BuiltinMarketplaces.Builtin(
                source = "owner/repo",
                title = "t",
                summary = "s",
                aliases = listOf("some-alias"),
            )
        assertTrue(b.isConfigured(listOf(mp("owner/repo"))))
        assertTrue(b.isConfigured(listOf(mp("some-alias"))))
    }

    @Test
    fun aliasesNoLongerDuplicateSource() {
        BuiltinMarketplaces.all.forEach { b ->
            assertFalse("${b.source} 的 aliases 不应再抄一遍 source", b.aliases.contains(b.source))
        }
    }

    @Test
    fun normalizeStripsKnownPrefixesAndSuffixes() {
        assertEquals("a/b", BuiltinMarketplaces.normalize("https://github.com/a/b/"))
        assertEquals("a/b", BuiltinMarketplaces.normalize("http://github.com/a/b.git"))
        assertEquals("a/b", BuiltinMarketplaces.normalize("git@github.com:a/b.git"))
        assertEquals("a/b", BuiltinMarketplaces.normalize("ssh://git@github.com/a/b"))
        assertEquals("a/b", BuiltinMarketplaces.normalize("  A/B  "))
        assertEquals("", BuiltinMarketplaces.normalize(""))
    }

    @Test
    fun normalizeKeepsPlainAliasIntact() {
        assertEquals("claude-code-plugins", BuiltinMarketplaces.normalize("claude-code-plugins"))
    }

    /**
     * 表驱动：#866 要求每一种写法都归一到唯一结果。
     *
     * 右侧每一行都是同一个源的等价写法：协议、userinfo、主机、端口、查询串、`.git`、
     * 尾斜杠的任意组合都不能改变归一化结果。
     */
    @Test
    fun normalizeTableKeepsEquivalentFormsUnique() {
        val table =
            mapOf(
                "anthropics/skills" to
                    listOf(
                        "anthropics/skills",
                        "  Anthropics/Skills  ",
                        "anthropics/skills.git",
                        "anthropics/skills/",
                        "anthropics/skills.git/",
                        "https://github.com/anthropics/skills",
                        "http://github.com/anthropics/skills/",
                        "git://github.com/anthropics/skills",
                        "ssh://git@github.com/anthropics/skills",
                        "ssh://git@github.com:22/anthropics/skills",
                        "git@github.com:anthropics/skills.git",
                        "github.com/anthropics/skills",
                        "github.com:anthropics/skills",
                        "//github.com/anthropics/skills",
                        "https://user:pass@github.com/anthropics/skills",
                        "https://github.com/anthropics/skills?ref=main",
                        "https://github.com/anthropics/skills#readme",
                        "https://github.com/anthropics/skills.git/?ref=main#readme",
                        "https://github.com:443/anthropics/skills",
                        "https://github.com:443/anthropics/skills.git/",
                    ),
                "claude-code-plugins" to listOf("claude-code-plugins", "  Claude-Code-Plugins  "),
            )
        table.forEach { (expected, forms) ->
            forms.forEach { raw -> assertEquals("normalize($raw)", expected, BuiltinMarketplaces.normalize(raw)) }
        }
    }

    /**
     * 主机段与端口在无协议写法下也必须裁掉（#866 的两处边角）。
     *
     * 旧实现只在带协议时才把冒号后的纯数字当端口，于是同一源会多出 `443/`、`22/` 前缀。
     */
    @Test
    fun normalizeStripsHostPortWithoutScheme() {
        assertEquals("anthropics/skills", BuiltinMarketplaces.normalize("github.com:443/anthropics/skills"))
        assertEquals("anthropics/skills", BuiltinMarketplaces.normalize("localhost:8080/anthropics/skills"))
        assertEquals("anthropics/skills", BuiltinMarketplaces.normalize("git@github.com:22/anthropics/skills"))
        assertEquals("anthropics/skills", BuiltinMarketplaces.normalize("git@myhost:anthropics/skills"))
    }

    /** 有协议时首段一定是主机，主机名不含 `.` 也要裁掉，否则 `https://ghe/a/b` 会残留主机。 */
    @Test
    fun normalizeStripsDotlessHostWhenSchemePresent() {
        assertEquals("anthropics/skills", BuiltinMarketplaces.normalize("https://ghe/anthropics/skills"))
        assertEquals("anthropics/skills", BuiltinMarketplaces.normalize("ssh://git@ghe/anthropics/skills"))
    }

    /** 无协议的 `owner/repo/sub` 不能被当成 `host/...`，否则多段路径会被裁掉一段。 */
    @Test
    fun normalizeKeepsMultiSegmentPathWithoutHostEvidence() {
        assertEquals("group/repo/sub", BuiltinMarketplaces.normalize("group/repo/sub"))
    }
}
