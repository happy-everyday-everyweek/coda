package com.coda.mobileui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * markSessionSeen 的入口形状（OCR #899）。
 *
 * 旧签名是 `markSessionSeen(sessionId, at = now, liveSessionIds = null)`：共享单例上的
 * 默认参数既让 Java 调用方只看到一个三参入口、看不出 `at` 默认取现在，
 * 也让以后加参数时静默改变生成签名。现在拆成四个显式重载，
 * 这里钉住形状，避免有人「顺手合并回默认参数」：
 *
 * 1. 不再生成 `markSessionSeen$default` 桥（Kotlin 为默认参数生成的合成入口）；
 * 2. 四个公开入口分别是「只给 id」「id + 显式时间戳」「id + 会话列表」「三个都给」，
 *    Java 侧没有哪个入口被「默认取现在」悄悄接管。
 */
class SettingsStoreSeenOverloadTest {
    private val seenMethods =
        SettingsStore::class.java.declaredMethods.filter { it.name.startsWith(METHOD_NAME) }

    @Test
    fun doesNotGenerateDefaultArgumentBridge() {
        val bridges = seenMethods.map { it.name }.filter { it.endsWith("\$default") }
        assertEquals(
            "默认参数会生成 $METHOD_NAME\$default 桥，说明又退回默认参数写法：$bridges",
            emptyList<String>(),
            bridges,
        )
    }

    @Test
    fun exposesFourExplicitOverloads() {
        val shapes = seenMethods.map { parameterShape(it.parameterTypes) }.toSet()
        assertEquals(
            setOf(
                STRING,
                "$STRING,long",
                "$STRING,$COLLECTION",
                "$STRING,long,$COLLECTION",
            ),
            shapes,
        )
    }

    @Test
    fun explicitTimestampOverloadStaysDistinctFromLiveListOverload() {
        // `markSessionSeen(id, at)` 与 `markSessionSeen(id, liveSessionIds)` 必须是两个
        // 不同签名：调用方已经知道时间戳时，不能让「默认取现在」的三参入口接走。
        val shapes = seenMethods.map { parameterShape(it.parameterTypes) }.toSet()
        assertTrue("缺少显式时间戳入口：$shapes", "$STRING,long" in shapes)
        assertTrue("缺少会话列表入口：$shapes", "$STRING,$COLLECTION" in shapes)
    }

    private fun parameterShape(types: Array<Class<*>>): String = types.joinToString(",") { it.name }

    private companion object {
        private const val METHOD_NAME = "markSessionSeen"
        private const val STRING = "java.lang.String"
        private const val COLLECTION = "java.util.Collection"
    }
}
