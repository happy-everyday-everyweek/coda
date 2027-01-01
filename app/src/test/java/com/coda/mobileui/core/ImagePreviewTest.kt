package com.coda.mobileui.core

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStreamWriter
import java.util.Base64
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** 从 session/read 进入真实的解析、租约、分页路径；只替换内核的管道。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ImagePreviewTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val main get() = shadowOf(Looper.getMainLooper())
    private val wire = ByteArrayOutputStream()
    private lateinit var controller: ZController
    private val runtime get() = controller.runtime
    private val ref = "zcode-artifact://A/photo"
    private val png = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="
    private val data = "data:image/png;base64,$png"

    @Before
    fun setup() {
        controller =
            ZController::class.java.getDeclaredConstructor(Context::class.java).run {
                isAccessible = true
                newInstance(ApplicationProvider.getApplicationContext<Context>())
            }
        CoreRuntime::class.java.getDeclaredField("writer").apply {
            isAccessible = true
            set(runtime, OutputStreamWriter(wire))
        }
    }

    @After
    fun cleanup() {
        scope.cancel()
        runtime.stopCore()
    }

    private fun calls(method: String): List<JSONObject> {
        val executor =
            CoreRuntime::class.java.getDeclaredField("writeQueue").run {
                isAccessible = true
                get(runtime) as ThreadPoolExecutor
            }
        executor.submit {}.get(5, TimeUnit.SECONDS)
        return wire
            .toString("UTF-8")
            .lineSequence()
            .filter { it.isNotBlank() }
            .map { JSONObject(it) }
            .filter { it.getString("method") == method }
            .toList()
    }

    private fun reply(
        request: JSONObject,
        body: JSONObject,
        error: Boolean = false,
    ) {
        val frame = JSONObject().put("id", request.get("id")).put(if (error) "error" else "result", body)
        CoreRuntime::class.java.getDeclaredMethod("handleFrame", JSONObject::class.java).apply {
            isAccessible = true
            invoke(runtime, frame)
        }
        main.idle()
    }

    private fun until(condition: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!condition()) {
            check(System.nanoTime() < end) { "image work did not settle" }
            main.idle()
            Thread.yield()
        }
    }

    private fun file(
        url: String,
        artifact: String? = null,
    ) = JSONObject()
        .put("type", "file")
        .put("mime", "image/png")
        .put("filename", "same.png")
        .put("url", url)
        .put("metadata", JSONObject().put("artifactUri", artifact).put("image", JSONObject().put("width", 1).put("height", 1)))

    private fun open(
        sid: String,
        vararg parts: JSONObject,
    ): List<ZPart.FilePart> {
        var result: Boolean? = null
        controller.openSession(sid) { result = it }
        val messages = JSONArray()
        parts.forEachIndexed { index, part ->
            val info = JSONObject().put("id", "m$index").put("role", "user")
            messages.put(JSONObject().put("info", info).put("parts", JSONArray().put(part)))
        }
        val snapshot =
            JSONObject()
                .put("session", JSONObject().put("sessionId", sid))
                .put("runtime", JSONObject().put("deliveryKind", "desktop-continuous"))
                .put("messages", messages)
        reply(calls("session/read").last(), JSONObject().put("snapshot", snapshot))
        until { result != null }
        assertEquals(true, result)
        return controller.messages.map { it.parts.single() as ZPart.FilePart }
    }

    @Test
    fun snapshotKeepsDurableRefAndNeverExposesInlineBytesAsAFilePath() {
        val files = open("A", file(data, ref), file(data), file(ref), file("/local/a.png"))
        assertEquals(ref, files[0].url)
        assertFalse(files[1].url.startsWith("data:"))
        assertEquals(ref, files[2].url)
        assertEquals("/local/a.png", files[3].url)
        assertTrue(calls("session/messages").isEmpty())
    }

    @Test
    fun reopenedLeaseCannotReadAnEarlierGenerationsBytes() {
        open("A", file(ref))
        var hits = 0
        controller.readAttachment(ref) { ok, _ -> if (ok) hits++ }
        reply(calls("v4/attachment/read").single(), JSONObject().put("dataBase64", png))
        until { hits == 1 }
        open("B")
        open("A", file(ref))
        controller.readAttachment(ref) { ok, _ -> if (ok) hits++ }
        assertEquals(1, hits)
        assertEquals(2, calls("v4/attachment/read").size)
    }

    private fun load(
        part: ZPart.FilePart,
        target: Int = 128,
        key: ImagePreviewKey? = controller.imagePreviewKey(part),
    ) = scope.async { key?.let { controller.loadImagePreview(part, it, target) } }

    private fun Deferred<Bitmap?>.result(): Bitmap? {
        until { isCompleted }
        return runBlocking { await() }
    }

    private fun picture(
        color: Int,
        width: Int = 1,
        height: Int = 1,
    ): String {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(color)
        val out = ByteArrayOutputStream()
        assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
        bitmap.recycle()
        return Base64.getEncoder().encodeToString(out.toByteArray())
    }

    @Test
    fun thumbnailAndFullscreenShareAnAuthorizedReadAndCancelIndependently() {
        val part = open("A", file(data, ref)).single()
        val source = part.imageSource as ImageSource.Artifact
        assertEquals(ref, source.ref)
        val thumb = load(part)
        val full = load(part, 2048)
        val rpc = calls("v4/attachment/read").single()
        val params = rpc.getJSONObject("params")
        assertEquals("A", params.getString("sessionId"))
        assertEquals(ref, params.getString("ref"))
        thumb.cancel()
        reply(rpc, JSONObject().put("dataBase64", picture(Color.RED)))
        assertEquals(Color.RED, full.result()!!.getPixel(0, 0))
        assertTrue(thumb.isCancelled)
        assertEquals(Color.RED, load(part).result()!!.getPixel(0, 0))
        assertEquals(1, calls("v4/attachment/read").size)
    }

    @Test
    fun onlySnapshotBytesCanRescueAnUnreadableOrForeignArtifact() {
        val files =
            open("A", file(data, ref), file(data, "zcode-artifact://B/photo"), file("zcode-artifact://B/photo"), file(data, "$ref/../x"))
        val first = load(files.first())
        reply(calls("v4/attachment/read").single(), JSONObject(), error = true)
        assertEquals(1, first.result()!!.width)
        assertTrue(files[1].imageSource is ImageSource.Inline)
        assertEquals(1, load(files[1]).result()!!.width)
        assertNull(load(files[2]).result())
        assertEquals(1, load(files[3]).result()!!.width)
        assertEquals(1, calls("v4/attachment/read").size)
    }

    @Test
    fun sameOriginalPathAcrossTurnsUsesDistinctArtifactsEvenAfterMutationOrDeletion() {
        val path = File(ApplicationProvider.getApplicationContext<Context>().cacheDir, "same.png")
        val red = picture(Color.RED)
        val blue = picture(Color.BLUE)
        val files = open("A", file(path.path, ref), file(path.path, "${ref}2"), file(path.path))
        assertNotEquals(controller.imagePreviewKey(files[0]), controller.imagePreviewKey(files[1]))
        assertTrue(files[2].imageSource is ImageSource.Local)
        path.writeBytes(Base64.getDecoder().decode(blue))
        try {
            val first = load(files[0])
            assertEquals(ref, calls("v4/attachment/read").single().getJSONObject("params").getString("ref"))
            reply(calls("v4/attachment/read").last(), JSONObject().put("dataBase64", red))
            assertEquals(Color.RED, first.result()!!.getPixel(0, 0))
            assertEquals(Color.BLUE, load(files[2]).result()!!.getPixel(0, 0))
            path.writeBytes(Base64.getDecoder().decode(red))
            assertEquals(Color.RED, load(files[2]).result()!!.getPixel(0, 0))
        } finally {
            path.delete()
        }
        val second = load(files[1])
        val rpc = calls("v4/attachment/read").last()
        assertEquals("${ref}2", rpc.getJSONObject("params").getString("ref"))
        reply(rpc, JSONObject().put("dataBase64", blue))
        assertEquals(Color.BLUE, second.result()!!.getPixel(0, 0))
        assertNull(load(files[2]).result())
    }

    @Test
    fun lateReplyCannotSettleRetryOrFallBackAcrossSessionSwitchOrRuntimeStop() {
        val part = open("A", file(data, ref)).single()
        val key = controller.imagePreviewKey(part)
        val cancelled = load(part)
        cancelled.cancel()
        val original = calls("v4/attachment/read").single()
        val retry = load(part)
        val latest = calls("v4/attachment/read").last()
        assertNotEquals(original.get("id"), latest.get("id"))
        reply(original, JSONObject().put("dataBase64", png))
        assertFalse(retry.isCompleted)
        open("B", file(data))
        reply(latest, JSONObject().put("dataBase64", png))
        assertNull(retry.result())
        assertNull(load(part).result())
        val again = open("A", file(data, ref)).single()
        assertNull(load(again, key = key).result())
        val stopped = load(again)
        runtime.stopCore()
        assertNull(stopped.result())
    }

    @Test
    fun cacheToOnlineChangesTheKeyAndRetriesTheAuthoritativeSource() {
        val part = open("A", file(data, ref)).single()
        val live = controller.imagePreviewKey(part)
        controller.enterReadOnly()
        val cached = controller.imagePreviewKey(part)
        assertNotEquals(live, cached)
        assertEquals(1, load(part).result()!!.width)
        assertTrue(calls("v4/attachment/read").isEmpty())
        controller.refreshSessions(null)
        val list = JSONArray().put(JSONObject().put("sessionId", "A"))
        reply(calls("session/list").last(), JSONObject().put("sessions", list))
        until { calls("session/read").size == 2 }
        val info = JSONObject().put("id", "m0").put("role", "user")
        val message = JSONObject().put("info", info).put("parts", JSONArray().put(file(data, ref)))
        val snapshot =
            JSONObject()
                .put("session", JSONObject().put("sessionId", "A"))
                .put("runtime", JSONObject().put("deliveryKind", "desktop-continuous"))
                .put("messages", JSONArray().put(message))
        reply(calls("session/read").last(), snapshot)
        until { !controller.cacheOnly }
        val online =
            controller.messages
                .single()
                .parts
                .single() as ZPart.FilePart
        assertNotEquals(live, controller.imagePreviewKey(online))
        assertNull(load(online, key = cached).result())
        val restored = load(online)
        reply(calls("v4/attachment/read").single(), JSONObject().put("dataBase64", picture(Color.RED)))
        assertEquals(Color.RED, restored.result()!!.getPixel(0, 0))
    }

    @Test
    fun inlineSamplesUseRealDimensionsAndStableContentIdentityWithoutAnRpc() {
        val large = "data:image/png;base64,${picture(Color.RED, 4096, 256)}"
        val files = open("A", file(large), file(large), file(data))
        assertEquals(files[0].imageSource, files[1].imageSource)
        assertNotEquals(files[0].imageSource, files[2].imageSource)
        assertFalse(files[0].toString().contains("base64"))
        val thumb = load(files.first())
        val full = load(files.first(), Int.MAX_VALUE)
        assertTrue(thumb.result()!!.width in 128..256)
        val result = full.result()!!
        assertTrue(result.width in 1024..2048)
        assertTrue(result.allocationByteCount <= 16 * 1024 * 1024)
        assertTrue(calls("v4/attachment/read").isEmpty())
    }

    @Test
    fun rejectsOversizedOrMalformedDataAndImpossiblePixelBudgetsBeforeAllocatingABitmap() {
        val invalid =
            listOf("data:text/plain;base64,$png", "DATA:image/png,$png", "data:image/png;base64,!!$png", "data:image/png;base64,YQ==")
        val parts = open("A", *invalid.map { file(it) }.toTypedArray())
        parts.forEach { assertNull(load(it).result()) }
        assertNull(previewSampleSize(Int.MAX_VALUE, Int.MAX_VALUE, 128))
        assertNull(previewSampleSize(32768, 32768, 128))
        assertNull(previewSampleSize(0, 1, 128))
        assertNull(previewSampleSize(1, 1, 0))
        assertEquals(4, previewSampleSize(8192, 8192, Int.MAX_VALUE))
        val huge = "data:image/png;base64," + "A".repeat(20 * 1024 * 1024)
        assertNull(open("A", file(huge)).single().imageSource)
        assertTrue(calls("v4/attachment/read").isEmpty())
    }

    @Test
    fun corruptReadUsesInlineFallbackAndEncodedSessionIsMatchedExactly() {
        val sid = "A/B +猫"
        val encoded = "zcode-artifact://A%2FB%20%2B%E7%8C%AB/photo%201"
        val part = open(sid, file(data, encoded)).single()
        assertEquals(encoded, part.url)
        val preview = load(part)
        val rpc = calls("v4/attachment/read").single()
        assertEquals(sid, rpc.getJSONObject("params").getString("sessionId"))
        assertEquals(encoded, rpc.getJSONObject("params").getString("ref"))
        reply(rpc, JSONObject().put("dataBase64", "YQ=="))
        assertEquals(1, preview.result()!!.width)
        for (bad in listOf("", "..", "%2F", "a/b", "a#b", "a?b", "%ZZ")) {
            assertFalse("zcode-artifact://A/$bad".isSessionArtifact("A"))
        }
    }

    @Test
    fun queuedCancellationDoesNotReadAndDecodedInlineCannotPublishAfterALeaseChange() {
        val files = open("A", file(ref), file("${ref}2"), file("${ref}3"), file(data))
        val first = load(files[0])
        val second = load(files[1])
        // Keep both preview permits held by suspended attachment reads before queueing the
        // cancellation and inline work; otherwise cancelling the reads can let the inline
        // decode finish before the lease is invalidated.
        until { calls("v4/attachment/read").size == 2 }
        val third = load(files[2])
        third.cancel()
        val inline = load(files[3])
        assertFalse(inline.isCompleted)
        controller.enterReadOnly()
        first.cancel()
        second.cancel()
        assertNull(inline.result())
        assertEquals(2, calls("v4/attachment/read").size)
    }

    private fun cached(source: ImageSource.Inline) =
        ZController::class.java.getDeclaredField("attachmentCache").run {
            isAccessible = true
            (get(controller) as AttachmentByteCache)["A" to source.id]
        }

    @Test
    fun largeInlinePairSharesOneBoundedEntryAndLeavingTheLeaseDropsIt() {
        // PNG 后附无关字节，跨过多个 64 KiB 边界；略低于 20 MiB 的回填上限。
        val large = data.dropLast(1) + "A".repeat(20 * 1024 * 1024 - data.length - 1)
        val part = open("A", file(large)).single()
        val source = part.imageSource as ImageSource.Inline
        val thumb = load(part)
        val full = load(part, 2048)
        assertFalse(thumb.isCompleted)
        assertEquals(1, thumb.result()!!.width)
        val bytes = checkNotNull(cached(source))
        assertEquals((large.length - source.offset) / 4 * 3, bytes.size)
        assertTrue(bytes.size <= 15 * 1024 * 1024)
        assertEquals(1, full.result()!!.width)
        assertSame(bytes, cached(source))
        controller.enterReadOnly()
        assertNull(cached(source))
    }

    @Test
    fun inlineCancellationDoesNotFillCacheAndStalePartCannotReadInNewLease() {
        val parts = open("A", file(data), file(ref))
        val source = parts[0].imageSource as ImageSource.Inline
        // Occupy both preview slots with real attachment reads so inline work cannot
        // start (and potentially finish) between load() and cancel().
        val holder1 = load(parts[1])
        val holder2 = load(parts[1], 2048)
        assertEquals(1, calls("v4/attachment/read").size)
        val pending = load(parts[0])
        assertFalse(pending.isCompleted)
        pending.cancel()
        until { pending.isCompleted }
        assertTrue(pending.isCancelled)
        assertNull(cached(source))
        holder1.cancel()
        holder2.cancel()
        open("A", file(data))
        assertNull(load(parts[1]).result())
        listOf(data, "zcode-artifact://B/photo").forEach { wrong ->
            var called = false
            controller.readAttachment(wrong) { ok, bytes -> called = !ok && bytes == null }
            assertTrue(called)
        }
        assertEquals(1, calls("v4/attachment/read").size)
    }

    @Test
    fun sharedByteBudgetEvictsLeastRecentlyUsedAndCapsTinyEntries() {
        val cache = AttachmentByteCache(6)
        val inline = "A" to "inline:1"
        val bytes = ByteArray(3)
        cache[inline] = bytes
        cache["A" to ref] = ByteArray(3)
        assertSame(bytes, cache[inline])
        cache["A" to "new"] = ByteArray(2)
        assertNull(cache["A" to ref])
        assertSame(bytes, cache[inline])
        cache[inline] = ByteArray(7)
        assertNull(cache[inline])
        repeat(129) { cache["A" to "$it"] = ByteArray(0) }
        assertNull(cache["A" to "0"])
    }
}
