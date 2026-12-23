package ai.opencode.feature.media

import ai.opencode.core.dependencies.withDependencies
import ai.opencode.core.log.AppLog
import ai.opencode.core.store.TestStore
import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.server.OpenCodeProtocol
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.model.OpenCodeImageAttachment
import ai.opencode.server.testing.WireFixture
import ai.opencode.server.testing.WireFixture.Reply
import android.graphics.Bitmap
import android.graphics.Color
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Instant

/** Path-backed Codex++ images must fetch their original even when only a thumbnail is cached. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CodexPlusImageViewerTests {
    @get:Rule val isolation = TestIsolationRule()

    /** A 4x4 24-bit BMP whose every byte is below 0x80, so JSON text wrapping is byte-exact. */
    private fun tinyBmp(): ByteArray {
        val width = 4
        val height = 4
        val pixels = width * height * 3
        val data = ByteArray(54 + pixels)
        data[0] = 'B'.code.toByte()
        data[1] = 'M'.code.toByte()
        putLe(data, 2, data.size, 4)
        putLe(data, 10, 54, 4)
        putLe(data, 14, 40, 4)
        putLe(data, 18, width, 4)
        putLe(data, 22, height, 4)
        putLe(data, 26, 1, 2)
        putLe(data, 28, 24, 2)
        putLe(data, 34, pixels, 4)
        for (index in 54 until data.size) data[index] = 0x40
        return data
    }

    private fun putLe(data: ByteArray, offset: Int, value: Int, bytes: Int) {
        for (index in 0 until bytes) data[offset + index] = ((value ushr (8 * index)) and 0xff).toByte()
    }

    private fun fixture(status: Int = 200, body: ByteArray = tinyBmp()): WireFixture =
        WireFixture { request ->
            if (request.route == "GET /api/threads/t1/image") {
                Reply.Json(status, String(body, Charsets.ISO_8859_1), mapOf("Content-Type" to "image/bmp"))
            } else Reply.status(404)
        }

    private fun server(fixture: WireFixture): OpenCodeServer = fixture.server.copy(
        protocol = OpenCodeProtocol.CodexPlus,
        password = "device-token",
    )

    private fun attachment(): OpenCodeImageAttachment = OpenCodeImageAttachment(
        id = "img-1",
        name = "diagram.png",
        mime = "image/png",
        codexPlusThreadID = "t1",
        codexPlusPath = "C:/work/diagram.png",
        codexPlusSource = "user_attachment",
    )

    private fun FullscreenViewerFeature.State.withTestPage(
        index: Int,
        transform: (TranscriptImagePreview.Page) -> TranscriptImagePreview.Page,
    ): FullscreenViewerFeature.State = copy(
        preview = preview.copy(pages = preview.pages.toMutableList().also { it[index] = transform(it[index]) }),
    )

    private fun FullscreenViewerFeature.State.mediaLoaded(
        action: FullscreenViewerFeature.Action.MediaLoaded,
    ): FullscreenViewerFeature.State = withTestPage(0) { page ->
        page.copy(
            image = action.image ?: page.image.takeUnless { page.codexPlusPath != null },
            isUnavailable = action.unavailable,
            loadFailed = action.image == null && !action.unavailable,
            hasDecodedCodexPlusOriginal = page.codexPlusPath != null && action.image != null,
            placeholderSize = if (action.image != null) null else page.placeholderSize,
        )
    }

    @Test
    fun aCachedThumbnailFetchesTheOriginalThroughTheAuthenticatedThreadImageRoute() = runTest {
        val wire = fixture()
        try {
            val cache = DecodedImageCache()
            val thumbnail = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
            cache.insert(thumbnail, "thumb:attachment:img-1")
            val s = server(wire)
            val preview = withDependencies({ this[DecodedImageCache] = cache }) {
                TranscriptImagePreview.fromAttachments(listOf(attachment()), "img-1", "Attached image", s)
            }!!
            val initial = preview.pages.single()
            assertSame(thumbnail, initial.image)
            assertTrue(initial.codexPlusOriginalPending)

            val store = TestStore(FullscreenViewerFeature.State(preview), FullscreenViewerFeature(), this) {
                this[DecodedImageCache] = cache
            }
            store.send(FullscreenViewerFeature.Action.SaveTapped)
            store.send(FullscreenViewerFeature.Action.ShareTapped())
            store.send(FullscreenViewerFeature.Action.Task)

            var loaded: FullscreenViewerFeature.Action.MediaLoaded? = null
            withContext(Dispatchers.Default.limitedParallelism(1)) {
                store.receive({ action ->
                    if (action is FullscreenViewerFeature.Action.MediaLoaded) {
                        loaded = action
                        true
                    } else false
                }) { state -> state.mediaLoaded(loaded!!) }
            }

            val page = store.state.preview.pages.single()
            val decoded = page.image
            assertNotNull(decoded)
            assertEquals(4, decoded!!.width)
            assertEquals(4, decoded.height)
            assertNotSame(thumbnail, decoded)
            assertTrue(page.hasDecodedCodexPlusOriginal)
            assertFalse(page.codexPlusOriginalPending)
            assertEquals(
                "Bearer device-token",
                wire.requests.single().header("Authorization"),
            )
            assertEquals("GET /api/threads/t1/image", wire.requests.single().route)
            assertEquals("C:/work/diagram.png", wire.requests.single().queryValue("path"))
            assertSame(decoded, store.withDependencies { CachedImage.cached("img-1") })
            store.finish()
        } finally {
            wire.close()
        }
    }

    @Test
    fun aPathBackedPageWithNoPreviewStillLoadsAndA404BecomesUnavailable() = runTest {
        val wire = fixture(status = 404, body = ByteArray(0))
        try {
            val started = Instant.now().minusSeconds(1)
            val cache = DecodedImageCache()
            val s = server(wire)
            val preview = withDependencies({ this[DecodedImageCache] = cache }) {
                TranscriptImagePreview.fromAttachments(listOf(attachment()), "img-1", "Attached image", s)
            }!!
            val initial = preview.pages.single()
            assertEquals(null, initial.image)
            assertFalse(initial.isUnavailable)
            assertTrue(initial.codexPlusOriginalPending)

            val store = TestStore(FullscreenViewerFeature.State(preview), FullscreenViewerFeature(), this) {
                this[DecodedImageCache] = cache
            }
            store.send(FullscreenViewerFeature.Action.SaveTapped)
            store.send(FullscreenViewerFeature.Action.ShareTapped())
            store.send(FullscreenViewerFeature.Action.Task)

            var loaded: FullscreenViewerFeature.Action.MediaLoaded? = null
            withContext(Dispatchers.Default.limitedParallelism(1)) {
                store.receive({ action ->
                    if (action is FullscreenViewerFeature.Action.MediaLoaded) {
                        loaded = action
                        true
                    } else false
                }) { state -> state.mediaLoaded(loaded!!) }
            }

            val page = store.state.preview.pages.single()
            assertEquals(null, page.image)
            assertFalse(page.codexPlusOriginalPending)
            assertTrue(page.isUnavailable)
            assertFalse(page.loadFailed)
            assertEquals("Bearer device-token", wire.requests.single().header("Authorization"))
            val line = AppLog.recentLines(started)
                .lastOrNull { it.contains("codex++ request failed") && it.contains("path=/api/threads/:id/image") }
            assertNotNull("expected a sanitized image request failure", line)
            assertTrue(line!!.contains("status=404"))
            assertTrue(line.contains("source=user_attachment"))
            assertFalse(line.contains("/api/threads/t1"))
            assertFalse(line.contains("device-token"))
            store.finish()
        } finally {
            wire.close()
        }
    }

    @Test
    fun anUndecodableFetchedImageLogsStageBytesAndSource() = runTest {
        val wire = fixture(status = 200, body = "not-an-image".toByteArray())
        try {
            val started = Instant.now().minusSeconds(1)
            val cache = DecodedImageCache()
            val s = server(wire)
            val preview = withDependencies({ this[DecodedImageCache] = cache }) {
                TranscriptImagePreview.fromAttachments(listOf(attachment()), "img-1", "Attached image", s)
            }!!
            val store = TestStore(FullscreenViewerFeature.State(preview), FullscreenViewerFeature(), this) {
                this[DecodedImageCache] = cache
            }
            store.send(FullscreenViewerFeature.Action.SaveTapped)
            store.send(FullscreenViewerFeature.Action.ShareTapped())
            store.send(FullscreenViewerFeature.Action.Task)

            var loaded: FullscreenViewerFeature.Action.MediaLoaded? = null
            withContext(Dispatchers.Default.limitedParallelism(1)) {
                store.receive({ action ->
                    if (action is FullscreenViewerFeature.Action.MediaLoaded) {
                        loaded = action
                        true
                    } else false
                }) { state -> state.mediaLoaded(loaded!!) }
            }

            val page = store.state.preview.pages.single()
            assertEquals(null, page.image)
            assertTrue(page.loadFailed)
            val line = AppLog.recentLines(started).lastOrNull { it.contains("codex++ image open failed") }
            assertNotNull("expected a full-screen image failure line", line)
            assertTrue(line!!.contains("stage=decode"))
            assertTrue(line.contains("bytes=${"not-an-image".length}"))
            assertTrue(line.contains("source=user_attachment"))
            assertFalse(line.contains("C:/work/diagram.png"))
            assertFalse(line.contains("device-token"))
            store.finish()
        } finally {
            wire.close()
        }
    }
}
