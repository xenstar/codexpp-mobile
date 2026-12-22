package ai.opencode.server

import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.server.codexpp.CodexPlusAdapter
import ai.opencode.server.codexpp.MAX_CODEX_PLUS_IMAGE_BYTES
import ai.opencode.server.codexpp.codexPlusBytes
import ai.opencode.server.model.OpenCodeToolCall
import ai.opencode.server.model.OpenCodeTranscriptItem
import ai.opencode.server.testing.WireFixture
import ai.opencode.server.testing.WireFixture.Reply
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * Maintainer round 2 (BigPizzaV3/CodexPlusPlus#3898 comment 7960184994): raw item boundaries,
 * attachment dedupe, external images, desktop image limits, turn status and change-feed cursor.
 */
class CodexPlusMaintainerRound2Tests {
    @get:Rule val isolation = TestIsolationRule()

    private fun server(fixture: WireFixture, role: String = "full") = fixture.server.copy(
        protocol = OpenCodeProtocol.CodexPlus,
        password = "device-token",
        codexPlusRole = role,
    )

    @Test
    fun rawItemFieldBoundariesFollowDesktopFallbacks() = runTest {
        val body = """
            {"ok":true,"data":{"threadId":"t1","cwd":"/work/app","turns":[{"turnId":"turn-1","items":[
              {"id":"search-missing","type":"webSearch"},
              {"id":"search-empty","type":"webSearch","query":""},
              {"id":"model-missing","type":"modelChanged"},
              {"id":"model-empty","type":"modelChanged","toModel":"   "},
              {"id":"compact-empty","type":"contextCompaction"},
              {"id":"placeholder-false","type":"userInputResponse","completed":false,"answers":{"q1":["Yes"]}},
              {"id":"placeholder-empty","type":"userInputResponse","completed":false,"answers":{}},
              {"id":"legacy-only-type","type":"userInputResponse"},
              {"id":"answered-true","type":"userInputResponse","completed":true},
              {"id":"answered-answers","type":"userInputResponse","answers":{"q1":["A"]}}
            ]}]}}
        """.trimIndent()
        val fixture = WireFixture { request ->
            if (request.route == "GET /api/threads/t1") Reply.Json(200, body) else Reply.status(404)
        }
        try {
            val items = OpenCodeClient.liveValue.transcript(server(fixture), "t1", 50)
            assertEquals(
                listOf(
                    "search-missing",
                    "search-empty",
                    "model-missing",
                    "model-empty",
                    "compact-empty",
                    "legacy-only-type",
                    "answered-true",
                    "answered-answers",
                ),
                items.map(OpenCodeTranscriptItem::id),
            )

            // webSearch: query may be missing or empty; the row still renders as completed search.
            for (index in 0..1) {
                val search = items[index] as OpenCodeTranscriptItem.Tool
                assertEquals("web_search", search.call.name)
                assertEquals(OpenCodeToolCall.Status.Completed, search.call.status)
                assertTrue("empty query has no subtitle", search.call.subtitle.isNullOrEmpty())
                assertEquals(
                    "",
                    search.call.input.obj?.get("query")?.string.orEmpty(),
                )
            }

            // modelChanged: a missing or blank target falls back to an informational row.
            assertEquals("Model changed", (items[2] as OpenCodeTranscriptItem.Info).text)
            assertEquals("Model changed", (items[3] as OpenCodeTranscriptItem.Info).text)

            // contextCompaction carries no required fields.
            assertTrue(items[4] is OpenCodeTranscriptItem.Compaction)

            // userInputResponse: completed:false placeholders stay hidden even when answers exist;
            // legacy records with only `type` and non-empty answers are shown.
            assertTrue((items[5] as OpenCodeTranscriptItem.Info).text.contains("Answered", ignoreCase = true))
            assertTrue((items[6] as OpenCodeTranscriptItem.Info).text.contains("Answered", ignoreCase = true))
            assertTrue((items[7] as OpenCodeTranscriptItem.Info).text.contains("Answered", ignoreCase = true))
        } finally {
            fixture.close()
        }
    }

    @Test
    fun userAttachmentsDedupeByNormalizedPathAndUrlAndExternalImagesStayOffTheLocalRoute() = runTest {
        val body = """
            {"ok":true,"data":{"threadId":"t1","cwd":"/work/app","turns":[{"turnId":"turn-1","items":[
              {"id":"u1","type":"userMessage","text":"see attachments","attachments":[
                {"kind":"image","path":"C:\\work\\shot.png","name":"shot.png"},
                {"kind":"image","url":"https://example.com/a.png","name":"a.png"},
                {"kind":"image","imageUrl":"https://cdn.example.com/b.png","name":"b.png"},
                {"kind":"file","path":"/tmp/readme.md","name":"readme.md"}
              ],"content":[
                {"type":"text","text":"see attachments"},
                {"type":"localImage","path":"C:/work/shot.png"},
                {"type":"localImage","path":"/work/other.webp"},
                {"type":"image","url":"https://example.com/a.png"},
                {"type":"image","imageUrl":"https://cdn.example.com/b.png"},
                {"type":"image","url":"https://cdn.example.com/new.gif","name":"new.gif"},
                {"type":"mention","path":"/tmp/readme.md","name":"readme.md"}
              ]}
            ]}]}}
        """.trimIndent()
        val fixture = WireFixture { request ->
            if (request.route == "GET /api/threads/t1") Reply.Json(200, body) else Reply.status(404)
        }
        try {
            val s = server(fixture)
            val items = OpenCodeClient.liveValue.transcript(s, "t1", 50)
            val images = items.filterIsInstance<OpenCodeTranscriptItem.UserImages>().single().images
            // Duplicated localImage / image(url / imageUrl) / mention parts must not add cards.
            assertEquals(
                listOf("shot.png", "a.png", "b.png", "other.webp", "new.gif"),
                images.map { it.name },
            )

            val local = images.filter { it.codexPlusPath != null }
            assertEquals(listOf("C:\\work\\shot.png", "/work/other.webp"), local.map { it.codexPlusPath })
            assertTrue(local.all { it.codexPlusThreadID == "t1" && !it.isUnavailable })

            // https:// images are not local thread images: no path, never fetched through the route.
            val external = images.filter { it.codexPlusPath == null }
            assertEquals(listOf("a.png", "b.png", "new.gif"), external.map { it.name })
            assertTrue(external.all { it.isUnavailable })

            val files = items.filterIsInstance<OpenCodeTranscriptItem.UserFiles>().single().files
            assertEquals(listOf("readme.md"), files.map { it.name })
            assertTrue(files.all { it.isUnavailable })

            // An image URL or a non-bitmap extension is refused before any HTTP request is made.
            val externalError = runCatching {
                CodexPlusAdapter.loadThreadImage(s, "t1", "https://example.com/a.png")
            }.exceptionOrNull() as OpenCodeClientError
            assertEquals(400, externalError.statusCode)
            val unsupported = runCatching {
                CodexPlusAdapter.loadThreadImage(s, "t1", "C:/work/diagram.svg")
            }.exceptionOrNull() as OpenCodeClientError
            assertEquals(400, unsupported.statusCode)
            assertTrue(fixture.requests.none { it.path.endsWith("/image") })
        } finally {
            fixture.close()
        }
    }

    @Test
    fun threadImageBytesMatchTheDesktop20MiBLimitAndBitmapExtensions() = runTest {
        // desktop uploads.rs::MAX_IMAGE_BYTES (20 MiB) is the cap the route itself enforces.
        assertEquals(20L * 1024 * 1024, MAX_CODEX_PLUS_IMAGE_BYTES)
        var reply = "1234"
        val fixture = WireFixture { Reply.Json(200, reply) }
        try {
            val s = server(fixture)
            assertEquals("1234", codexPlusBytes(s, "/api/threads/t1/image", maxBytes = 4).decodeToString())
            reply = "12345"
            val tooLarge = runCatching {
                codexPlusBytes(s, "/api/threads/t1/image", maxBytes = 4)
            }.exceptionOrNull() as OpenCodeClientError
            assertTrue(tooLarge.message.orEmpty().contains("too large", ignoreCase = true))

            // Every bitmap extension the desktop registers is accepted by the client guard.
            for (extension in listOf("png", "jpg", "jpeg", "gif", "webp", "bmp", "heic", "heif", "avif")) {
                reply = "ok"
                CodexPlusAdapter.loadThreadImage(s, "t1", "C:/work/picture.$extension")
            }
            assertTrue(
                fixture.requests.none { request ->
                    request.path.endsWith("/image") &&
                        request.url.queryParameterValues("path").any { value -> value?.contains("svg") == true }
                },
            )
        } finally {
            fixture.close()
        }
    }

    @Test
    fun turnStatusAndNormalizedErrorProjectRunNotices() = runTest {
        val body = """
            {"ok":true,"data":{"threadId":"t1","cwd":"/work/app","turns":[
              {"turnId":"error-object","status":"failed","error":{"message":"The model failed","details":"stack","kind":"provider"},"items":[]},
              {"turnId":"details-only","status":"failed","error":{"details":"No detail text","kind":"provider"},"items":[]},
              {"turnId":"failed-status","status":"failed","items":[]},
              {"turnId":"interrupted-status","status":"interrupted","items":[]},
              {"turnId":"ok-status","status":"completed","items":[{"id":"a1","type":"agentMessage","text":"All good"}]}
            ]}}
        """.trimIndent()
        val fixture = WireFixture { request ->
            if (request.route == "GET /api/threads/t1") Reply.Json(200, body) else Reply.status(404)
        }
        try {
            val items = OpenCodeClient.liveValue.transcript(server(fixture), "t1", 50)
            val runErrors = items.filterIsInstance<OpenCodeTranscriptItem.RunError>()
            assertEquals(
                listOf("error-object:error", "details-only:error", "failed-status:error", "interrupted-status:error"),
                runErrors.map { it.id },
            )
            assertEquals("The model failed", runErrors[0].error.message)
            assertEquals("No detail text", runErrors[1].error.message)
            assertEquals("The turn failed.", runErrors[2].error.message)
            assertEquals("aborted", runErrors[3].error.type)
            assertTrue("interrupted is a stop, not a failure", runErrors[3].error.isStop)
            assertNull(items.firstOrNull { it.id == "a1" }?.let { it as? OpenCodeTranscriptItem.RunError })
            assertTrue(items.any { it is OpenCodeTranscriptItem.AssistantMarkdown && it.id == "a1" })
            assertFalse(items.any { it.id == "ok-status:error" })
        } finally {
            fixture.close()
        }
    }

    @Test
    fun expiredChangePollAdvancesCursorAndKeepsForegroundParameters() = runTest {
        fun page(threads: String) =
            Reply.Json(200, """{"ok":true,"data":{"nextCursor":null,"threads":[$threads]}}""")
        val row = """{"id":"t1","title":"One","preview":"","cwd":"/work/app","model":"openai/gpt-5","updatedAt":"2026-12-20T10:00:00Z","archived":false,"status":"idle"}"""
        val fixture = WireFixture { request ->
            when (request.route) {
                "GET /api/changes" -> when (request.queryValue("since")) {
                    null -> Reply.Json(200, """{"ok":true,"data":{"cursor":"c1","changed":false}}""")
                    "c1" -> Reply.Json(200, """{"ok":true,"data":{"cursor":"c2","changed":false}}""")
                    "c2" -> Reply.Json(200, """{"ok":true,"data":{"cursor":"c3","changed":true}}""")
                    else -> Reply.Json(200, """{"ok":true,"data":{"cursor":"c4","changed":false}}""")
                }
                "GET /api/threads" -> page(if (request.queryValue("archived") == "true") "" else row)
                else -> Reply.status(404)
            }
        }
        try {
            val events = OpenCodeClient.liveValue.events(server(fixture)).take(2).toList()
            assertEquals(
                listOf(OpenCodeServerEvent.Connected, OpenCodeServerEvent.AttentionChanged(null)),
                events,
            )
            val polls = fixture.requests.filter { it.route == "GET /api/changes" }
            assertEquals(
                "changed:false expiry must carry the newest cursor into the next poll",
                listOf(null, "c1", "c2"),
                polls.take(3).map { it.queryValue("since") },
            )
            assertTrue("foreground polls must not send idle=1", polls.all { it.queryValue("idle") == null })
            assertTrue("foreground polls keep the 20s timeout", polls.drop(1).all { it.timeoutInterval == 20.0 })
        } finally {
            fixture.close()
        }
    }
}
