package com.coda.mobileui.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * 选择性备份的分类判定（#732）。
 *
 * 部分包最容易出的两类事故：一是「未包含的分类被当成空数据覆盖掉」——
 * 剔除供应商的包导入后本机配置被清空；二是清单引用了未导出的路径，
 * 恢复时出现悬空链接或对不存在的文件 chmod。这两类都是纯判定，能直接钉住。
 */
class BackupCategoryTest {
    @Test
    fun `默认全选保持现有全量行为`() {
        val all = BackupCategory.DEFAULT
        assertTrue(all.containsAll(BackupCategory.entries))
        assertEquals(BackupCategory.entries.size, all.size)
    }

    @Test
    fun `供应商三件套绑为一组不拆散`() {
        // 少了 meta，OAuth 供应商会被当成手填条目；少了 ASR，转写供应商直接消失。
        val group = BackupCategory.PROVIDERS.entriesInPackage
        assertTrue(group.contains("provider_config.json"))
        assertTrue(group.contains("coda-provider-meta.json"))
        assertTrue(group.contains("coda-asr-providers.json"))
        assertEquals(3, group.size)
    }

    @Test
    fun `按条目名判定所属分类`() {
        assertEquals(BackupCategory.PREFS, BackupCategory.of("prefs/zcode_ui_settings.json"))
        assertEquals(BackupCategory.PROVIDERS, BackupCategory.of("provider_config.json"))
        assertEquals(BackupCategory.PROVIDERS, BackupCategory.of("coda-provider-meta.json"))
        assertEquals(BackupCategory.PROVIDERS, BackupCategory.of("coda-asr-providers.json"))
        assertEquals(BackupCategory.PROMPTS, BackupCategory.of("prompts/global-AGENTS.md"))
        assertEquals(BackupCategory.PROMPTS, BackupCategory.of("prompts/workspace-AGENTS.md"))
        assertEquals(BackupCategory.DATABASES, BackupCategory.of("databases/x.db"))
        assertEquals(BackupCategory.NO_BACKUP, BackupCategory.of("no-backup/token"))
    }

    @Test
    fun `workspace recovery is never a backup category but similarly named files remain eligible`() {
        val path = "no-backup/workspace-recovery"
        val selected = setOf(BackupCategory.NO_BACKUP)
        for (name in listOf(path, "$path/", "$path/a.json", "$path/draft-1.tmp", "$path/nested/other")) {
            assertNull(name, BackupCategory.of(name))
            assertFalse(name, BackupCategory.shouldExport(name, BackupCategory.DEFAULT))
            assertFalse(name, BackupCategory.shouldRestore(name, selected))
        }
        for (name in listOf("$path-other", "no-backup/keys/workspace-recovery", "no-backup/draft-1.tmp")) {
            assertTrue(name, BackupCategory.shouldExport(name, selected))
            assertTrue(name, BackupCategory.shouldRestore(name, selected))
        }
    }

    @Test
    fun `Linux rootfs 单列一项而不是混在用户文件里`() {
        assertEquals(BackupCategory.ROOTFS, BackupCategory.of("files/linux/rootfs/bin/sh"))
        assertEquals(BackupCategory.USER_FILES, BackupCategory.of("files/workspaces/a.txt"))
    }

    @Test
    fun `凭据和隐藏临时文件只排除内核对应路径`() {
        val cli = "files/home/.zcode/cli/"
        val v2 = "files/zcode-data/.zcode/v2/"
        assertNull(BackupCategory.of("${v2}credentials.json"))
        assertNull(BackupCategory.of("${v2}.credentials.json"))
        assertNull(BackupCategory.of("${cli}.config.json.123.tmp"))
        assertNull(BackupCategory.of("${v2}.provider_config.json.123.tmp"))
        for (path in listOf(
            "${cli}.config.json.notes", "${v2}.provider_config.json.notes",
            "${cli}.config.json.other/mcp.tmp", "${v2}credentials.jsonl",
            "files/workspace/credentials.json", "files/workspace/.config.json.123.tmp",
        )) {
            assertEquals(path, BackupCategory.USER_FILES, BackupCategory.of(path))
        }
    }

    @Test
    fun `Android 原子写残留只在敏感配置目录排除导出和恢复`() {
        val temp = ".coda-12345678-9abc-4def-8012-3456789abcde.tmp"
        val userFiles = setOf(BackupCategory.USER_FILES)
        for (dir in listOf("files/home/.zcode/cli/", "files/zcode-data/.zcode/v2/", "files/coda-bot-kernel/config/")) {
            val path = dir + temp
            assertNull(path, BackupCategory.of(path))
            assertFalse(path, BackupCategory.shouldExport(path, userFiles))
            assertFalse(path, BackupCategory.shouldRestore(path, userFiles))
        }
        // 其他目录的同名文件和配置目录内非 UUID 的用户文件保持正常备份和恢复。
        for (path in listOf(
            "files/workspace/$temp",
            "files/home/.zcode/cli/sub/$temp",
            "files/zcode-data/.zcode/v2/.coda-notes.tmp",
        )) {
            assertEquals(path, BackupCategory.USER_FILES, BackupCategory.of(path))
            assertTrue(path, BackupCategory.shouldExport(path, userFiles))
            assertTrue(path, BackupCategory.shouldRestore(path, userFiles))
        }
    }

    @Test
    fun `清单与 manifest 不属于任何可选分类`() {
        // 它们必须始终写入，否则部分包无法被识别与恢复。
        assertNull(BackupCategory.of("manifest.json"))
        assertNull(BackupCategory.of("symlinks.txt"))
        assertNull(BackupCategory.of("file-modes.txt"))
    }

    @Test
    fun `未知条目不归入任何分类`() {
        assertNull(BackupCategory.of("random/thing.bin"))
        assertNull(BackupCategory.of(""))
    }

    @Test
    fun `只勾选设置时其余分类的条目都不导出`() {
        val sel = setOf(BackupCategory.PREFS)
        assertTrue(BackupCategory.shouldExport("prefs/zcode_ui_settings.json", sel))
        assertFalse(BackupCategory.shouldExport("provider_config.json", sel))
        assertFalse(BackupCategory.shouldExport("prompts/global-AGENTS.md", sel))
        assertFalse(BackupCategory.shouldExport("files/linux/rootfs/bin/sh", sel))
        assertFalse(BackupCategory.shouldExport("files/workspaces/a.txt", sel))
        assertFalse(BackupCategory.shouldExport("databases/x.db", sel))
        assertFalse(BackupCategory.shouldExport("no-backup/token", sel))
    }

    @Test
    fun `清单与 manifest 无论勾选什么都导出`() {
        val sel = setOf(BackupCategory.PROMPTS)
        assertTrue(BackupCategory.shouldExport("manifest.json", sel))
        assertTrue(BackupCategory.shouldExport("symlinks.txt", sel))
        assertTrue(BackupCategory.shouldExport("file-modes.txt", sel))
    }

    @Test
    fun `空选择等于什么都不导出但仍写清单`() {
        assertFalse(BackupCategory.shouldExport("prefs/a.json", emptySet()))
        assertTrue(BackupCategory.shouldExport("manifest.json", emptySet()))
    }

    @Test
    fun `清单只收录已导出路径的条目`() {
        val exported = setOf("files/workspaces/a.txt", "files/workspaces/b.txt")
        val links =
            listOf(
                "files/workspaces/a.txt" to "b.txt",
                "files/linux/rootfs/bin/sh" to "/bin/bash",
            )
        val kept = BackupCategory.filterManifest(links.map { it.first }, exported)
        assertEquals(listOf("files/workspaces/a.txt"), kept)
    }

    @Test
    fun `目录前缀下的文件也算已导出`() {
        // 清单里可能记的是目录级条目，导出集合里是其下的具体文件。
        val exported = setOf("files/linux/rootfs/bin/sh")
        val kept = BackupCategory.filterManifest(listOf("files/linux/rootfs/bin"), exported)
        assertEquals(listOf("files/linux/rootfs/bin"), kept)
    }

    @Test
    fun `部分包导入时未包含的分类保持原样`() {
        val inPackage = setOf(BackupCategory.PREFS, BackupCategory.PROMPTS)
        assertTrue(BackupCategory.shouldRestore("prefs/a.json", inPackage))
        assertTrue(BackupCategory.shouldRestore("prompts/global-AGENTS.md", inPackage))
        // 关键：供应商不在包里，绝不能因为「读不到」就写空覆盖。
        assertFalse(BackupCategory.shouldRestore("provider_config.json", inPackage))
        assertFalse(BackupCategory.shouldRestore("files/linux/rootfs/bin/sh", inPackage))
    }

    @Test
    fun `manifest 的分类清单只是说明，不影响导入判定`() {
        // #867：categories / partial 仅供参考，导入端不解析它们。
        // 恢复范围只由包内实际条目决定，清单里多写或少写分类都改变不了这一点。
        val sel = setOf(BackupCategory.PREFS, BackupCategory.ROOTFS)
        val arr = BackupCategory.toJson(sel)
        assertEquals(listOf("prefs", "rootfs"), (0 until arr.length()).map { arr.optString(it) })
        val inPackage = setOf(BackupCategory.PREFS)
        assertTrue(BackupCategory.shouldRestore("prefs/zcode_ui_settings.json", inPackage))
        assertFalse(BackupCategory.shouldRestore("files/linux/rootfs/bin/sh", inPackage))
    }

    @Test
    fun `含凭据的分类被明确标注`() {
        assertTrue(BackupCategory.PROVIDERS.sensitive)
        assertTrue(BackupCategory.NO_BACKUP.sensitive)
        assertTrue(BackupCategory.PREFS.sensitive)
        assertFalse(BackupCategory.PROMPTS.sensitive)
    }

    @Test
    fun `rootfs 被标注为大项`() {
        assertTrue(BackupCategory.ROOTFS.bulky)
        assertFalse(BackupCategory.PREFS.bulky)
        assertFalse(BackupCategory.PROMPTS.bulky)
    }

    @Test
    fun `每个分类都有可展示的中文名`() {
        BackupCategory.entries.forEach { assertTrue("${it.name} 缺标题", it.title.isNotBlank()) }
    }

    @Test
    fun `部分包标记只在全选时为 false`() {
        assertFalse(BackupCategory.isPartial(BackupCategory.DEFAULT))
        assertTrue(BackupCategory.isPartial(setOf(BackupCategory.PREFS)))
        assertTrue(BackupCategory.isPartial(emptySet()))
    }

    @Test
    fun `体积按量级换单位`() {
        assertEquals("0 B", DataBackup.formatBytes(0))
        assertEquals("512 B", DataBackup.formatBytes(512))
        assertEquals("1 KB", DataBackup.formatBytes(1024))
        assertEquals("1.0 MB", DataBackup.formatBytes(1024L * 1024))
        assertEquals("1.0 GB", DataBackup.formatBytes(1024L * 1024 * 1024))
    }

    @Test
    fun `目录前缀常量自洽且与分类判定一致`() {
        // 前缀是 of() 与导出/导入两侧共用的字符串，拆开定义就会各说各话。
        assertEquals("${BackupCategory.DATABASES_DIR}/", BackupCategory.DATABASES_PREFIX)
        assertEquals("${BackupCategory.NO_BACKUP_DIR}/", BackupCategory.NO_BACKUP_PREFIX)
        assertTrue(BackupCategory.ROOTFS_PREFIX.startsWith(BackupCategory.FILES_PREFIX))
        assertEquals(BackupCategory.PREFS, BackupCategory.of("${BackupCategory.PREFS_PREFIX}ui.json"))
        assertEquals(BackupCategory.PROMPTS, BackupCategory.of("${BackupCategory.PROMPTS_PREFIX}x.md"))
        assertEquals(BackupCategory.ROOTFS, BackupCategory.of("${BackupCategory.ROOTFS_PREFIX}rootfs/bin/sh"))
        assertEquals(BackupCategory.USER_FILES, BackupCategory.of("${BackupCategory.FILES_PREFIX}workspaces/a.txt"))
        assertEquals(BackupCategory.DATABASES, BackupCategory.of("${BackupCategory.DATABASES_PREFIX}x.db"))
        assertEquals(BackupCategory.NO_BACKUP, BackupCategory.of("${BackupCategory.NO_BACKUP_PREFIX}token"))
    }

    @Test
    fun `固定条目名的分类集合与 of 判定必须对得上`() {
        // 集合与 of() 认的是同一批条目名：任一侧改了名字，这里立刻失败，
        // 而不是等到导出写了 A、导入按 B 判、整类被静默跳过（#918）。
        BackupCategory.PROVIDER_ENTRIES.forEach {
            assertEquals("供应商条目被判成了别的分类：$it", BackupCategory.PROVIDERS, BackupCategory.of(it))
        }
        BackupCategory.PROMPT_ENTRIES.forEach {
            assertEquals("提示词条目被判成了别的分类：$it", BackupCategory.PROMPTS, BackupCategory.of(it))
        }
        assertEquals(BackupCategory.PROVIDER_ENTRIES, BackupCategory.PROVIDERS.entriesInPackage)
        assertEquals(BackupCategory.PROMPT_ENTRIES, BackupCategory.PROMPTS.entriesInPackage)
        assertTrue(BackupCategory.ENTRY_MANIFEST.endsWith(".json"))
        assertTrue(BackupCategory.ENTRY_SYMLINKS.endsWith(".txt"))
        assertTrue(BackupCategory.ENTRY_FILE_MODES.endsWith(".txt"))
        assertTrue(BackupCategory.ENTRY_GLOBAL_PROMPT.startsWith(BackupCategory.PROMPTS_PREFIX))
        assertTrue(BackupCategory.ENTRY_WORKSPACE_PROMPT.startsWith(BackupCategory.PROMPTS_PREFIX))
    }

    @Test
    fun `导出侧不再重抄一份包内条目名`() {
        // #918 的原始要求：包格式词汇只有 BackupCategory 一处定义。
        // 这条守卫直接读源码——导出侧重抄一个字面量，改名时就会静默错位。
        val source = sourceFile("app/src/main/java/com/coda/mobileui/core/DataBackup.kt")
        assumeTrue("找不到 DataBackup.kt 源码，跳过源码级守卫", source != null)
        val code =
            source!!
                .readText()
                .replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "")
                .lineSequence()
                .joinToString("\n") { it.substringBefore("//") }
        val duplicated =
            listOf(
                "manifest.json",
                "symlinks.txt",
                "file-modes.txt",
                "provider_config.json",
                "coda-provider-meta.json",
                "coda-asr-providers.json",
                "prompts/global-AGENTS.md",
                "prompts/workspace-AGENTS.md",
                "files/linux/",
                "prefs/",
                "files/",
                "databases/",
                "no-backup/",
            ).filter { code.contains("\"$it\"") }
        assertEquals("DataBackup 又抄了一份包内条目名，请改用 BackupCategory 的常量", emptyList<String>(), duplicated)
    }

    /** 从当前工作目录向上找仓库里的源码文件：单测的工作目录随构建方式变化。 */
    private fun sourceFile(relative: String): File? {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            val candidate = File(dir, relative)
            if (candidate.isFile) return candidate
            dir = dir.parentFile
        }
        return null
    }

    @Test
    fun `分类 key 互不重复且与包内前缀对得上`() {
        val keys = BackupCategory.entries.map { it.key }
        assertEquals(keys.size, keys.toSet().size)
        // key 是 manifest 的稳定标识，改它会让旧包读不出分类。
        assertEquals("prefs", BackupCategory.PREFS.key)
        assertEquals("rootfs", BackupCategory.ROOTFS.key)
    }
}