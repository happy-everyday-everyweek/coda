package com.coda.mobileui.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 钩子删除的可写范围（#865）。
 *
 * 验收：只有 `discover` 列出的源可写。早前的实现按父目录形状判断（`.zcode` 或
 * `.zcode/cli`），任意目录下的 `.zcode/config.json` 都算合法，与 discover 能列出的
 * 来源毫无关系；这里把两条边界都钉住：快照外的文件一律拒绝，快照内的可编辑源放行。
 */
class HooksWriteScopeTest {
    private fun tempDir(tag: String): File = Files.createTempDirectory(tag).toFile()

    /** 建一个工作区：`.git` 目录让 discover 只向上收集到工作区自身。 */
    private fun workspace(tag: String): File {
        val ws = tempDir(tag)
        File(ws, ".git").mkdirs()
        return ws
    }

    /** 在 [dir] 下写一个带单条 command 钩子的 hooks 配置。 */
    private fun writeHookConfig(
        file: File,
        command: String = "echo hi",
        event: String = "SessionStart",
    ): File {
        val hook = JSONObject().put("type", "command").put("command", command)
        val matcher = JSONObject().put("hooks", JSONArray().put(hook))
        val events = JSONObject().put(event, JSONArray().put(matcher))
        val root = JSONObject().put("hooks", JSONObject().put("events", events))
        file.parentFile?.mkdirs()
        file.writeText(root.toString(2))
        return file
    }

    private fun commandsIn(file: File): List<String> {
        val events = JSONObject(file.readText()).getJSONObject("hooks").optJSONObject("events")
        val out = mutableListOf<String>()
        val names =
            events
                ?.keys()
                ?.asSequence()
                ?.toList()
                .orEmpty()
        for (event in names) {
            val arr = events!!.getJSONArray(event)
            for (i in 0 until arr.length()) {
                val hs = arr.getJSONObject(i).getJSONArray("hooks")
                for (j in 0 until hs.length()) out += hs.getJSONObject(j).optString("command")
            }
        }
        return out
    }

    @Test
    fun workspaceConfigIsWritable() {
        val home = tempDir("home")
        val ws = workspace("ws")
        val cfg = writeHookConfig(File(ws, ".zcode/config.json"), "echo one", "Stop")
        val snap = HooksCore.discover(ws.absolutePath, home)
        assertTrue("工作区源应在快照里", snap.projectSources.any { it.canonicalPath == cfg.canonicalPath })

        assertNull(HooksCore.removeHook(snap, cfg.canonicalPath, "Stop", 0, 0))
        assertTrue("删除后该钩子应消失", commandsIn(cfg).isEmpty())
    }

    @Test
    fun configOutsideWorkspaceIsRejected() {
        val home = tempDir("home")
        val ws = workspace("ws")
        writeHookConfig(File(ws, ".zcode/config.json"))
        val snap = HooksCore.discover(ws.absolutePath, home)

        // 旧实现只校验父目录形状，这个文件会被放行并原地改写。
        val outside = writeHookConfig(File(tempDir("outside"), ".zcode/config.json"), "echo outside")
        val err = HooksCore.removeHook(snap, outside.canonicalPath, "SessionStart", 0, 0)
        assertNotNull("工作区外的 .zcode/config.json 必须拒绝", err)
        assertEquals("echo outside", commandsIn(outside).single())
    }

    @Test
    fun cliConfigOutsideHomeIsRejected() {
        val home = tempDir("home")
        val ws = workspace("ws")
        writeHookConfig(File(ws, ".zcode/config.json"))
        val snap = HooksCore.discover(ws.absolutePath, home)

        val outside = writeHookConfig(File(tempDir("outside"), ".zcode/cli/config.json"), "echo cli")
        assertNotNull(
            "非 HOME 下的 .zcode/cli/config.json 必须拒绝",
            HooksCore.removeHook(snap, outside.canonicalPath, "SessionStart", 0, 0),
        )
        assertEquals("echo cli", commandsIn(outside).single())
    }

    @Test
    fun homeUserSourceIsWritable() {
        val home = tempDir("home")
        val ws = workspace("ws")
        writeHookConfig(File(ws, ".zcode/config.json"))
        val userCfg = writeHookConfig(File(home, ".zcode/cli/config.json"), "echo user")
        val snap = HooksCore.discover(ws.absolutePath, home)
        assertEquals(userCfg.canonicalPath, snap.userSource?.canonicalPath)

        assertNull(HooksCore.removeHook(snap, userCfg.canonicalPath, "SessionStart", 0, 0))
        assertTrue(commandsIn(userCfg).isEmpty())
    }

    @Test
    fun discoveredZcodeJsonSourceIsReadOnly() {
        val home = tempDir("home")
        val ws = workspace("ws")
        writeHookConfig(File(ws, ".zcode/config.json"))
        // discover 能列出这个源，但它不是 App 管理的可编辑配置。
        val zcodeJson = writeHookConfig(File(ws, "zcode.json"), "echo project")
        val snap = HooksCore.discover(ws.absolutePath, home)
        val source = snap.projectSources.first { it.canonicalPath == zcodeJson.canonicalPath }
        assertTrue("zcode.json 应被 discover 列出", source.canonicalPath == zcodeJson.canonicalPath)
        assertTrue("zcode.json 不是可编辑源", !source.editable)

        assertEquals(
            "只读来源的拒绝理由应指向来源能力，而不是路径形状",
            "该来源只读，无法修改",
            HooksCore.removeHook(snap, zcodeJson.canonicalPath, "SessionStart", 0, 0),
        )
        assertEquals("echo project", commandsIn(zcodeJson).single())
    }

    @Test
    fun equivalentSpellingsOfTheSameFileAreAccepted() {
        val home = tempDir("home")
        val ws = workspace("ws")
        val cfg = writeHookConfig(File(ws, ".zcode/config.json"))
        val snap = HooksCore.discover(ws.absolutePath, home)

        // ./ ../ 与符号链接的等价写法必须落到同一身份，否则合法来源会被误拒。
        val dotted = File(ws, "sub/../.zcode/config.json").path
        assertNull(HooksCore.removeHook(snap, dotted, "SessionStart", 0, 0))
        assertTrue(commandsIn(cfg).isEmpty())
    }

    @Test
    fun snapshotFromAnotherWorkspaceDoesNotAuthorize() {
        val home = tempDir("home")
        val wsA = workspace("ws-a")
        val wsB = workspace("ws-b")
        writeHookConfig(File(wsA, ".zcode/config.json"))
        val target = writeHookConfig(File(wsB, ".zcode/config.json"), "echo b")
        val snapA = HooksCore.discover(wsA.absolutePath, home)

        assertNotNull(
            "别的快照不能给自己没列出的文件授权",
            HooksCore.removeHook(snapA, target.canonicalPath, "SessionStart", 0, 0),
        )
        assertEquals("echo b", commandsIn(target).single())
    }

    @Test
    fun missingFileIsReported() {
        val home = tempDir("home")
        val ws = workspace("ws")
        writeHookConfig(File(ws, ".zcode/config.json"))
        val snap = HooksCore.discover(ws.absolutePath, home)
        val gone = File(ws, ".zcode/config.json")
        gone.delete()
        assertEquals("文件不存在", HooksCore.removeHook(snap, gone.path, "SessionStart", 0, 0))
    }

    @Test
    fun indexOutOfRangeDoesNotWrite() {
        val home = tempDir("home")
        val ws = workspace("ws")
        val cfg = writeHookConfig(File(ws, ".zcode/config.json"), "echo keep")
        val snap = HooksCore.discover(ws.absolutePath, home)

        assertEquals("索引越界", HooksCore.removeHook(snap, cfg.canonicalPath, "SessionStart", 0, 5))
        assertEquals("echo keep", commandsIn(cfg).single())
    }
}
