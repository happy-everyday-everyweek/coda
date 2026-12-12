package com.coda.mobileui.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WorkflowKit 文本解析与 VoiceGenie 协议解码的守卫。
 *
 * 对应 issue：#440（正则一次匹配）、#441（时长格式校验）、#442（task 行归属）、
 * #443（空演员过滤）、#449（data 字段语义）、#450（常量不重复构建）。
 */
class WorkflowParseGuardTest {
    // ------------------------------------------------------------ #441
    @Test
    fun unknownColumnIsNotShownAsDuration() {
        val output =
            """
            <phases>
              1. plan  done  2 rounds  3 steps settled  12s  4567 tok
            </phases>
            """.trimIndent()
        val phases = ZWorkflowKit.parsePhases(output)
        assertEquals(1, phases.size)
        // "4567 tok" 不是时长格式，不得填进 duration。
        assertEquals("12s", phases[0].duration)
    }

    @Test
    fun durationLikeCellsStillParse() {
        for (d in listOf("12s", "1m30s", "2h5m", "450ms", "1.5s")) {
            val output = "<phases>\n  1. plan  done  $d\n</phases>"
            assertEquals("时长 '$d' 应被识别", d, ZWorkflowKit.parsePhases(output)[0].duration)
        }
    }

    @Test
    fun kernelRealDurationFormsParse() {
        // #768：内核 formatWorkflowRunDuration 的双单位是**单空格**分隔，
        // 还有 d 单位与进行中阶段的 " so far" 后缀。旧白名单全漏，
        // ≥1 分钟的阶段全部丢时长列。
        for (d in listOf("5m 10s", "2h 15m", "3d 2h", "1d", "12s so far", "5m 10s so far")) {
            val output = "<phases>\n  1. plan  done  $d\n</phases>"
            assertEquals("时长 '$d' 应被识别", d, ZWorkflowKit.parsePhases(output)[0].duration)
        }
    }

    // ------------------------------------------------------------ #440（行为不回归）
    @Test
    fun roundsAndCountsParse() {
        val output =
            """
            <phases>
              1. plan  done  3 rounds  5 settled, 2 running  10s
              2. build  current  1 round  4 steps settled  8s
            </phases>
            """.trimIndent()
        val phases = ZWorkflowKit.parsePhases(output)
        assertEquals(3, phases[0].rounds)
        assertEquals(5, phases[0].stepsSettled)
        assertEquals(2, phases[0].stepsRunning)
        assertEquals(1, phases[1].rounds)
        assertEquals(4, phases[1].stepsSettled)
    }

    // ------------------------------------------------------------ #443
    @Test
    fun stateOnlyRowDoesNotCreateEmptyActor() {
        val output =
            """
            <subagents>
              executing
              worker  w@1  executing
            </subagents>
            """.trimIndent()
        val actors = ZWorkflowKit.parseActors(output)
        assertEquals("单状态词行不得生成空演员", 1, actors.size)
        assertEquals("worker", actors[0].name)
    }

    // ------------------------------------------------------------ #442
    @Test
    fun taskLineAttachesToTheRightActorWithoutMutatingSharedState() {
        val output =
            """
            <subagents>
              worker  w@1  executing
              task: build the thing
              helper  h@2  waiting
            </subagents>
            """.trimIndent()
        val actors = ZWorkflowKit.parseActors(output)
        assertEquals(2, actors.size)
        assertEquals("build the thing", actors[0].task)
        assertEquals(null, actors[1].task)
        // 重新解析同一文本得到相等结果：解析不得依赖上次调用留下的可变状态。
        val again = ZWorkflowKit.parseActors(output)
        assertEquals(actors[0].task, again[0].task)
        assertEquals(null, again[1].task)
    }

    // ------------------------------------------------------------ #936 / #937 / #938
    @Test
    fun phantomPhaseWithoutStateIsDropped() {
        // 标题行/分隔行/格式异常行没有状态词也没有数值列，不能被当成阶段产出：
        // 它会满足 currentPhase 的「非 ahead」兜底，被渲染成当前步骤。
        val output =
            """
            <phases>
              Phases
              1. plan  done  2 rounds
              ----------
              2. build  current
            </phases>
            """.trimIndent()
        val phases = ZWorkflowKit.parsePhases(output)
        assertEquals(2, phases.size)
        assertEquals(listOf("plan", "build"), phases.map { it.name })
        assertEquals("build", ZWorkflowKit.currentPhase(phases)?.name)
    }

    @Test
    fun malformedIndexDoesNotCollideWithExplicitOne() {
        val output =
            """
            <phases>
              2. B  done
              1x. Foo  current
            </phases>
            """.trimIndent()
        val phases = ZWorkflowKit.parsePhases(output)
        assertEquals(2, phases.size)
        assertEquals(3, phases[1].index)
    }

    @Test
    fun currentPhaseIgnoresEmptyState() {
        // 别处构造的畸形阶段（state 为空）不得被当成当前步骤。
        val phases =
            listOf(
                ZWorkflowPhase(1, "a", "done", 0, 0, 0, ""),
                ZWorkflowPhase(2, "b", "", 0, 0, 0, ""),
            )
        assertEquals("a", ZWorkflowKit.currentPhase(phases)?.name)
    }

    @Test
    fun kernelTaskLineIsIndentedDeeperAndStillAttaches() {
        // 内核 formatWorkflowRunSubagentsBlock 的真实形状：演员行 0 缩进，任务摘要行用
        // TASK_LINE_INDENT="  " 缩进两格挂在演员下面。缩进更深是**正常**形态，不是附注：
        // 曾按「更深即附注」跳过，导致真实花名册里的任务全部丢失。
        val output =
            "<subagents>\n" +
                "worker  w@1  executing  phase plan  w@1 2m on this step  1200 tokens\n" +
                "  task: build the thing\n" +
                "helper  h@2  waiting\n" +
                "</subagents>"
        val actors = ZWorkflowKit.parseActors(output)
        assertEquals(2, actors.size)
        assertEquals("build the thing", actors[0].task)
        assertEquals(null, actors[1].task)
    }

    @Test
    fun noteLineIsStillNotATask() {
        // 附注仍指非 task 的缩进行：它不得被当成新演员，也不得改写成 actor.task。
        val output =
            """
            <subagents>
              worker  w@1  executing
                this is an annotation
              task: build the thing
            </subagents>
            """.trimIndent()
        val actors = ZWorkflowKit.parseActors(output)
        assertEquals(1, actors.size)
        assertEquals("build the thing", actors[0].task)
    }

    @Test
    fun taskAfterLastActorAttachesToIt() {
        // 演员之后的 task 归属最近一个演员（#442 的既有语义）；只有整块没有任何演员时
        // 才会走「无归属，显式丢弃」那条路。
        val output =
            """
            <subagents>
              worker  w@1  executing
              task: tail task
            </subagents>
            """.trimIndent()
        val actors = ZWorkflowKit.parseActors(output)
        assertEquals(1, actors.size)
        assertEquals("tail task", actors[0].task)
    }

    @Test
    fun taskBlockWithoutAnyActorYieldsNoActors() {
        // 没有任何演员行：task 无归属，不产出演员、不崩（OCR #936 第 (2) 条）。
        val output =
            """
            <subagents>
              task: orphan task
            </subagents>
            """.trimIndent()
        assertTrue(ZWorkflowKit.parseActors(output).isEmpty())
    }

    @Test
    fun leadingTaskBeforeFirstActorAttachesToIt() {
        val output =
            """
            <subagents>
              task: leading task
              worker  w@1  executing
            </subagents>
            """.trimIndent()
        val actors = ZWorkflowKit.parseActors(output)
        assertEquals(1, actors.size)
        assertEquals("leading task", actors[0].task)
    }

    @Test
    fun consecutiveLeadingTasksKeepLastOne() {
        // 连续多行前置 task 只有最后一行生效（OCR #936 第 (3) 条），且不崩。
        val output =
            """
            <subagents>
              task: first
              task: second
              worker  w@1  executing
            </subagents>
            """.trimIndent()
        val actors = ZWorkflowKit.parseActors(output)
        assertEquals(1, actors.size)
        assertEquals("second", actors[0].task)
    }

    // ------------------------------------------------------------ #989
    @Test
    fun explicitNullSubagentTypeIsAbsentNotLiteralNull() {
        // 内核返回 {"subagentType": null} 时 optString 会给出字面量 "null"，
        // 污染模型；子代理字符串字段统一走 stringOrNull，显式 null 当缺席。
        val root =
            org.json.JSONObject(
                """
                {"running":[{"childSessionId":"c1","subagentType":null,"title":null},
                            {"childSessionId":"c2","subagentType":"worker","title":"t"}],
                 "ended":{"items":[{"childSessionId":"c3","subagentType":null}]}}
                """.trimIndent(),
            )
        val subs = ZWorkflowKit.parseSubagents(root)
        assertEquals(listOf("c1", "c2", "c3"), subs.map { it.childSessionId })
        assertEquals("", subs[0].subagentType)
        assertEquals("", subs[0].title)
        assertEquals("worker", subs[1].subagentType)
        assertEquals("", subs[2].subagentType)
        assertTrue("显式 null 不得变成字面量 \"null\"", subs.none { it.subagentType == "null" })
    }

    // ------------------------------------------------------------ #449 / #450
    @Test
    fun voiceGenieDataFieldCarriesContentNotLength() {
        // 手工拼一帧二进制响应：field 4=event(text), field 8=data(bytes), field 5=status(varint)。
        fun text(
            field: Int,
            s: String,
        ): ByteArray {
            val b = s.toByteArray()
            return VoiceGenieProtocol.varint(((field shl 3) or 2).toLong()) +
                VoiceGenieProtocol.varint(b.size.toLong()) + b
        }
        val payload = byteArrayOf(1, 2, 3, 0xFF.toByte())
        val frame =
            text(4, "AudioOnly") +
                VoiceGenieProtocol.varint(((8 shl 3) or 2).toLong()) +
                VoiceGenieProtocol.varint(payload.size.toLong()) + payload +
                VoiceGenieProtocol.varint((5 shl 3).toLong()) + VoiceGenieProtocol.varint(0)
        val decoded =
            try {
                VoiceGenieProtocol.decodeResponse(frame, isText = false)
            } catch (e: Exception) {
                throw AssertionError("解码抛异常：${e.message}，帧=${frame.joinToString(",")}", e)
            }
        // data 发布的必须是可还原的字节内容（Base64），长度放独立键 data_length。
        val b64 = decoded.optString("data")
        if (b64.isEmpty()) throw AssertionError("data 为空，实际 keys=${decoded.keys().asSequence().toList()}，值=$decoded")
        assertTrue("data 应是 Base64 内容而不是长度数字", b64.isNotEmpty())
        val bytes =
            java.util.Base64
                .getDecoder()
                .decode(b64)
        assertEquals(payload.size, bytes.size)
        assertEquals(1.toByte(), bytes[0])
        assertEquals(payload.size, decoded.optInt("data_length"))
        assertEquals("AudioOnly", decoded.optString("event"))
        assertEquals(0, decoded.optInt("status_code"))
    }
}
