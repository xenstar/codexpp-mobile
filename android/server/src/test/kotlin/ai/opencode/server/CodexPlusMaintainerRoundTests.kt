package ai.opencode.server

import ai.opencode.core.log.AppLog
import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.server.codexpp.CodexPlusAdapter
import ai.opencode.server.codexpp.codexPlusRequest
import ai.opencode.server.codexpp.readCodexPlusThreadFrame
import ai.opencode.server.model.OpenCodeDelivery
import ai.opencode.server.model.OpenCodePendingInput
import ai.opencode.server.model.OpenCodeToolCall
import ai.opencode.server.model.OpenCodeTranscriptItem
import ai.opencode.server.testing.WireFixture
import ai.opencode.server.testing.WireFixture.Reply
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.time.Instant
import java.util.Base64
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Maintainer-guided round 1: item projection, image route, diagnostics, sync, queue roles, send 200. */
class CodexPlusMaintainerRoundTests {
    @get:Rule val isolation = TestIsolationRule()

    private val WireFixture.httpRequests: List<WireFixture.Request>
        get() = requests.filterNot { it.path.endsWith("/stream") }

    private fun server(fixture: WireFixture, role: String = "full") = fixture.server.copy(
        protocol = OpenCodeProtocol.CodexPlus,
        password = "device-token",
        codexPlusRole = role,
    )

    // ---- AC #1: documented view items and image attachments -------------------------------

    @Test
    fun documentedStatusItemsAndToolsAreProjectedAndUnknownItemsIgnored() = runTest {
        val body = """
            {"ok":true,"data":{"threadId":"t1","cwd":"/work/app","turns":[{"turnId":"turn-1","items":[
              {"id":"cmd","type":"commandExecution","command":"ls -la","status":"completed","exitCode":0,"aggregatedOutput":"a.txt\nb.txt"},
              {"id":"edit","type":"fileChange","status":"completed","changes":[
                {"path":"src/A.kt","kind":"update","diff":"@@ -1 +1 @@"},
                {"path":"src/B.kt","kind":{"type":"add"},"patch":"@@ -0,0 +1 @@"}
              ]},
              {"id":"search","type":"webSearch","query":"opencode codex++ protocol"},
              {"id":"model","type":"modelChanged","toModel":"openai/gpt-5.2-codex"},
              {"id":"compact","type":"contextCompaction"},
              {"id":"answer","type":"userInputResponse","completed":true,"answers":{"q1":["Yes"]}},
              {"id":"unanswered","type":"userInputResponse","completed":false,"answers":{}},
              {"id":"pending-answer","type":"userInputResponse","delivery":"async","questions":[{"id":"q1"}],"answers":{}},
              {"id":"future","type":"quantumTeleport","payload":{"anything":true}},
              {"id":"future-two","type":"agentMessageDelta","text":"ignore me"}
            ]}]}}
        """.trimIndent()
        val fixture = WireFixture { request ->
            if (request.route == "GET /api/threads/t1") Reply.Json(200, body) else Reply.status(404)
        }
        try {
            val items = OpenCodeClient.liveValue.transcript(server(fixture), "t1", 50)
            assertEquals(
                listOf("cmd", "edit", "search", "model", "compact", "answer"),
                items.map(OpenCodeTranscriptItem::id),
            )

            val command = items[0] as OpenCodeTranscriptItem.Tool
            assertEquals("shell", command.call.name)
            assertEquals(OpenCodeToolCall.Status.Completed, command.call.status)
            assertEquals(listOf("a.txt", "b.txt"), command.call.output)

            val change = items[1] as OpenCodeTranscriptItem.Tool
            assertEquals("apply_patch", change.call.name)
            assertEquals(OpenCodeToolCall.Status.Completed, change.call.status)
            assertEquals(listOf("src/A.kt", "src/B.kt"), change.call.fileChanges.map { it.path })
            assertEquals("@@ -1 +1 @@", change.call.fileChanges[0].patch)

            val search = items[2] as OpenCodeTranscriptItem.Tool
            assertEquals("web_search", search.call.name)
            assertEquals(OpenCodeToolCall.Status.Completed, search.call.status)
            assertEquals("opencode codex++ protocol", search.call.subtitle)

            val model = items[3] as OpenCodeTranscriptItem.ModelSwitch
            assertEquals("openai", model.model.providerID)
            assertEquals("gpt-5.2-codex", model.model.id)
            assertEquals("openai/gpt-5.2-codex", model.name)

            assertTrue(items[4] is OpenCodeTranscriptItem.Compaction)

            val answer = items[5] as OpenCodeTranscriptItem.Info
            assertTrue(answer.text.contains("Answered", ignoreCase = true))
        } finally {
            fixture.close()
        }
    }

    @Test
    fun imageAttachmentsResolveThroughTheAuthenticatedThreadImageRoute() = runTest {
        val inlineBytes = byteArrayOf(1, 2, 3, 4)
        val inlineURL = "data:image/png;base64," + Base64.getEncoder().encodeToString(inlineBytes)
        val body = """
            {"ok":true,"data":{"threadId":"t1","cwd":"/work/app","turns":[{"turnId":"turn-1","items":[
              {"id":"u1","type":"userMessage","text":"look at these","attachments":[
                {"kind":"image","path":"C:\\work\\shot one.png","name":"shot one.png"},
                {"kind":"file","path":"C:\\work\\notes.txt","name":"notes.txt"}
              ],"input":[
                {"type":"text","text":"look at these"},
                {"type":"localImage","path":"C:/work/shot one.png"},
                {"type":"localImage","path":"C:/work/plain.jpg"},
                {"type":"image","url":"$inlineURL"},
                {"type":"mention","path":"/tmp/readme.md","name":"readme.md"}
              ]}
            ]}]}}
        """.trimIndent()
        val missingReply = """{"ok":false,"error":"图片不存在"}"""
        val fixture = WireFixture { request ->
            when (request.route) {
                "GET /api/threads/t1" -> Reply.Json(200, body)
                "GET /api/threads/t1/image" -> when (request.queryValue("path")) {
                    "C:\\work\\shot one.png", "C:/work/plain.jpg" -> Reply.Json(200, "image-bytes")
                    else -> Reply.Json(404, missingReply)
                }
                else -> Reply.status(404)
            }
        }
        try {
            val s = server(fixture)
            val items = OpenCodeClient.liveValue.transcript(s, "t1", 50)
            val images = items.filterIsInstance<OpenCodeTranscriptItem.UserImages>().single().images
            assertEquals(3, images.size)

            val first = images[0]
            assertFalse(first.isUnavailable)
            assertEquals("t1", first.codexPlusThreadID)
            assertEquals("C:\\work\\shot one.png", first.codexPlusPath)
            assertEquals("user_attachment", first.codexPlusSource)
            assertEquals("image/png", first.mime)
            assertEquals("shot one.png", first.name)

            val second = images[1]
            assertEquals("C:/work/plain.jpg", second.codexPlusPath)
            assertEquals("image/jpeg", second.mime)
            assertFalse(second.isUnavailable)

            val inline = images[2]
            assertArrayEquals(inlineBytes, inline.data)
            assertEquals("image/png", inline.mime)
            assertNull(inline.codexPlusPath)
            assertFalse(inline.isUnavailable)

            // Files stay cards and never fetch; image parts are not repeated as files.
            val files = items.filterIsInstance<OpenCodeTranscriptItem.UserFiles>().single().files
            assertEquals(listOf("notes.txt", "readme.md"), files.map { it.name })
            assertTrue(files.all { it.isUnavailable })

            // The loader uses GET /api/threads/{id}/image?path=... with Authorization: Bearer.
            val bytes = CodexPlusAdapter.loadThreadImage(s, "t1", first.codexPlusPath!!)
            assertArrayEquals("image-bytes".toByteArray(), bytes)
            val imageRequest = fixture.requests.single { it.route == "GET /api/threads/t1/image" }
            assertEquals("C:\\work\\shot one.png", imageRequest.queryValue("path"))
            assertNull("the token must never be put in the URL", imageRequest.queryValue("token"))
            assertEquals("Bearer device-token", imageRequest.header("Authorization"))

            // Missing images keep the HTTP status for the media layer, and the desktop's error
            // text is recorded in the diagnostics without leaking the image path query.
            val started = Instant.now().minusSeconds(1)
            val missing = runCatching {
                CodexPlusAdapter.loadThreadImage(s, "t1", "C:/work/missing.png", "user_attachment")
            }.exceptionOrNull()
            assertTrue(missing is OpenCodeClientError)
            assertEquals(404, (missing as OpenCodeClientError).statusCode)
            val line = AppLog.recentLines(started)
                .lastOrNull { it.contains("codex++ request failed") && it.contains("path=/api/threads/:id/image") }
            assertNotNull("expected image failure diagnostics", line)
            assertTrue(line!!.contains("status=404"))
            assertTrue(line.contains("detail=图片不存在"))
            assertTrue(line.contains("source=user_attachment"))
            assertTrue(line.contains("bytes=${missingReply.encodeToByteArray().size}"))
            assertFalse("thread ids must be redacted", line.contains("/api/threads/t1"))
            assertFalse("the local image path must not be logged", line.contains("missing.png"))
            assertFalse(line.contains("device-token"))
        } finally {
            fixture.close()
        }
    }

    // ---- AC #2: view timeouts and structured failure diagnostics --------------------------

    @Test
    fun failedViewLoadRecordsMethodPathDurationStatusAndServerErrorWithoutSecrets() = runTest {
        val failureBody = """{"ok":false,"error":"desktop snapshot timed out"}"""
        val fixture = WireFixture { request ->
            when (request.route) {
                "GET /api/threads/t1" -> Reply.Json(500, failureBody)
                else -> Reply.status(404)
            }
        }
        try {
            val started = Instant.now().minusSeconds(1)
            val error = runCatching { OpenCodeClient.liveValue.transcript(server(fixture), "t1", 50) }.exceptionOrNull()
            assertTrue(error is OpenCodeClientError)
            assertEquals(500, (error as OpenCodeClientError).statusCode)

            val viewGet = fixture.requests.single { it.route == "GET /api/threads/t1" }
            assertEquals("view reads must tolerate the desktop's 30s call", 60.0, viewGet.timeoutInterval, 0.001)

            val line = AppLog.recentLines(started)
                .lastOrNull { it.contains("codex++ request failed") && it.contains("path=/api/threads/:id") }
            assertNotNull("expected a structured failure line in AppLog.network", line)
            assertTrue(line!!.contains("method=GET"))
            assertTrue(line.contains("elapsedMs="))
            assertTrue(line.contains("status=500"))
            assertTrue(line.contains("detail=desktop snapshot timed out"))
            assertTrue(line.contains("bytes=${failureBody.encodeToByteArray().size}"))
            assertFalse(line.contains("device-token"))
            assertFalse(line.contains("secret"))
            assertFalse("query parameters must never be logged", line.contains("viewer=1"))
        } finally {
            fixture.close()
        }
    }

    @Test
    fun failedViewLoadRecordsTheLocalExceptionTypeForATimeout() = runTest {
        val fixture = WireFixture { request ->
            when (request.route) {
                "GET /api/threads/t2" -> Reply.Failure(UrlErrorCode.TIMED_OUT)
                else -> Reply.status(404)
            }
        }
        try {
            val started = Instant.now().minusSeconds(1)
            val error = runCatching { OpenCodeClient.liveValue.transcript(server(fixture), "t2", 50) }.exceptionOrNull()
            assertTrue(error is OpenCodeClientError)

            val line = AppLog.recentLines(started)
                .lastOrNull { it.contains("codex++ request failed") && it.contains("path=/api/threads/:id") }
            assertNotNull("expected a structured failure line for the timeout", line)
            assertTrue(line!!.contains("method=GET"))
            assertTrue(line.contains("elapsedMs="))
            assertTrue("timeout has no HTTP status", line.contains("status=-"))
            assertTrue("local exception type must be recorded: $line", line.contains("SocketTimeoutException"))
            assertFalse("a transport timeout has no received response body: $line", line.contains("bytes="))
            assertFalse(line.contains("device-token"))
        } finally {
            fixture.close()
        }
    }

    @Test
    fun malformedThreadJsonRecordsTheClientDecodeClassAndRedactedPath() = runTest {
        val malformedBody = """{"ok":true,"data":"""
        val fixture = WireFixture { request ->
            when (request.route) {
                "GET /api/threads/ses_private_123" -> Reply.Json(200, malformedBody)
                else -> Reply.status(404)
            }
        }
        try {
            val started = Instant.now().minusSeconds(1)
            val error = runCatching {
                codexPlusRequest(
                    server(fixture),
                    "GET",
                    "/api/threads/ses_private_123",
                    query = listOf("viewer" to "1"),
                    timeout = 5.seconds,
                )
            }.exceptionOrNull()
            assertTrue(error is OpenCodeClientError)

            val line = AppLog.recentLines(started)
                .lastOrNull { it.contains("codex++ request failed") && it.contains("path=/api/threads/:id") }
            assertNotNull("expected a structured decode failure line", line)
            assertTrue(line!!.contains("method=GET"))
            assertTrue(line.contains("elapsedMs="))
            assertTrue(line.contains("status=200"))
            assertTrue("decode exception class must be recorded: $line", line.contains("Exception"))
            assertTrue(line.contains("bytes=${malformedBody.encodeToByteArray().size}"))
            assertFalse("must not collapse a decode failure to invalid_response", line.contains("detail=invalid_response"))
            assertFalse("thread id must be redacted", line.contains("ses_private_123"))
            assertFalse("query parameters must never be logged", line.contains("viewer=1"))
            assertFalse(line.contains("device-token"))
        } finally {
            fixture.close()
        }
    }

    @Test
    fun rejectedEnvelopesRecordResponseBodyBytes() = runTest {
        val errorBody = """{"ok":false,"error":"cached response is stale"}"""
        val rejectedBody = """{"ok":false}"""
        val fixture = WireFixture { request ->
            when (request.route) {
                "GET /api/threads/private_a" -> Reply.Json(200, errorBody)
                "GET /api/threads/private_b" -> Reply.Json(200, rejectedBody)
                else -> Reply.status(404)
            }
        }
        try {
            val started = Instant.now().minusSeconds(1)
            assertTrue(
                runCatching {
                    codexPlusRequest(server(fixture), "GET", "/api/threads/private_a", timeout = 5.seconds)
                }.exceptionOrNull() is OpenCodeClientError,
            )
            assertTrue(
                runCatching {
                    codexPlusRequest(server(fixture), "GET", "/api/threads/private_b", timeout = 5.seconds)
                }.exceptionOrNull() is OpenCodeClientError,
            )

            val lines = AppLog.recentLines(started)
                .filter { it.contains("codex++ request failed") && it.contains("path=/api/threads/:id") }
            val withError = lines.lastOrNull { it.contains("detail=cached response is stale") }
            val withoutError = lines.lastOrNull { it.contains("detail=rejected_without_error") }
            assertNotNull("expected an envelope error diagnostic", withError)
            assertNotNull("expected a rejected-without-error diagnostic", withoutError)
            assertTrue(withError!!.contains("bytes=${errorBody.encodeToByteArray().size}"))
            assertTrue(withoutError!!.contains("bytes=${rejectedBody.encodeToByteArray().size}"))
            assertTrue(lines.none { it.contains("private_a") || it.contains("private_b") })
        } finally {
            fixture.close()
        }
    }

    @Test
    fun threadStreamWaitsUpToItsTimeoutThenFallsBackWithoutThrowing() = runTest {
        val mock = MockWebServer()
        mock.start()
        try {
            mock.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    // Accept the upgrade and never send a frame: a slow or silent desktop stream.
                }
            }))
            val s = OpenCodeServer(
                url = mock.url("/").toString().removeSuffix("/"),
                username = "opencode",
                password = "device-token",
                protocol = OpenCodeProtocol.CodexPlus,
            )
            val started = System.nanoTime()
            // Real time, not runTest's virtual clock: the stream timeout is what is being measured.
            val outcome = withContext(Dispatchers.Default) {
                readCodexPlusThreadFrame(s, "t1", baseline = null, timeout = 300.milliseconds)
            }
            val elapsedMs = (System.nanoTime() - started) / 1_000_000
            assertNull(outcome.accepted)
            assertFalse(outcome.unusable)
            assertTrue("stream should wait for its timeout, not fail early: ${elapsedMs}ms", elapsedMs >= 250)
            assertTrue("stream should give up near its timeout: ${elapsedMs}ms", elapsedMs < 5_000)
        } finally {
            mock.shutdown()
        }
    }

    // ---- AC #3: rename / archive / unarchive and the foreground change poll ----------------

    @Test
    fun foregroundChangePollUsesNoIdleAndAppliesRenameArchiveAndUnarchive() = runTest {
        fun thread(id: String, title: String, archived: Boolean = false) =
            """{"id":"$id","title":"$title","preview":"","cwd":"/work/app","model":"openai/gpt-5","updatedAt":"2026-12-20T10:00:00Z","archived":$archived,"status":"idle"}"""
        fun page(threads: String) =
            Reply.Json(200, """{"ok":true,"data":{"nextCursor":null,"threads":[$threads]}}""")
        var phase = 0
        val fixture = WireFixture { request ->
            when (request.route) {
                "GET /api/changes" -> when (request.queryValue("since")) {
                    null -> Reply.Json(200, """{"ok":true,"data":{"cursor":"c1","changed":false}}""")
                    "c1" -> {
                        phase = 1
                        Reply.Json(200, """{"ok":true,"data":{"cursor":"c2","changed":true}}""")
                    }
                    "c2" -> {
                        phase = 2
                        Reply.Json(200, """{"ok":true,"data":{"cursor":"c3","changed":true}}""")
                    }
                    else -> Reply.Json(200, """{"ok":true,"data":{"cursor":"c4","changed":false}}""")
                }
                "GET /api/threads" -> {
                    val archivedOnly = request.queryValue("archived") == "true"
                    when (phase) {
                        0 -> if (archivedOnly) page("") else page(thread("t1", "Original title"))
                        // Desktop renamed t1 and archived t2; t2 moves to the archived list.
                        1 -> if (archivedOnly) page(thread("t2", "Second", archived = true))
                        else page(thread("t1", "Renamed on desktop"))
                        // Desktop unarchived t2; it returns to the live list from the archived one.
                        else -> if (archivedOnly) page("") else page(
                            "${thread("t1", "Renamed on desktop")},${thread("t2", "Second")}",
                        )
                    }
                }
                else -> Reply.status(404)
            }
        }
        try {
            val events = OpenCodeClient.liveValue.events(server(fixture)).take(5).toList()
            assertEquals(
                listOf(
                    OpenCodeServerEvent.Connected,
                    OpenCodeServerEvent.AttentionChanged(null),
                    OpenCodeServerEvent.SessionRenamed("t1", "Renamed on desktop"),
                    OpenCodeServerEvent.AttentionChanged(null),
                    OpenCodeServerEvent.SessionArchiveChanged("t2", isArchived = false),
                ),
                events,
            )
            val polls = fixture.httpRequests.filter { it.route == "GET /api/changes" }
            assertTrue("expected an initial read and at least two foreground polls", polls.size >= 3)
            assertTrue("foreground polls must not send idle=1", polls.all { it.queryValue("idle") == null })
            assertTrue(
                "foreground /api/changes polls must use a 20s client timeout",
                polls.drop(1).all { it.timeoutInterval == 20.0 },
            )
            // Both archive and live dimensions are read on each reconciliation.
            val lists = fixture.httpRequests.filter { it.route == "GET /api/threads" }
            assertTrue(lists.any { it.queryValue("archived") == "true" })
            assertTrue(lists.any { it.queryValue("archived") == "false" })
        } finally {
            fixture.close()
        }
    }

    // ---- AC #4: queue role gate and desktop 403 text --------------------------------------

    @Test
    fun queueMutationsNeedFullControlBeforeAnyRequestAndAddStillWorksForMessageRole() = runTest {
        val posted = mutableListOf<JsonObject>()
        val fixture = WireFixture { request ->
            when (request.route) {
                "GET /api/threads/t1/queue" -> Reply.Json(
                    200,
                    """{"ok":true,"data":{"items":[{"id":"q1","text":"queued text","editable":true}]}}""",
                )
                "POST /api/threads/t1/queue" -> {
                    posted += request.json()
                    Reply.Json(200, """{"ok":true,"data":{"items":[]}}""")
                }
                else -> Reply.status(404)
            }
        }
        try {
            val client = OpenCodeClient.liveValue
            val full = server(fixture)

            // Queue reads work for view and message roles and map to queued pending inputs.
            for (role in listOf("view", "message")) {
                val limited = server(fixture, role)
                assertEquals(
                    listOf(OpenCodePendingInput(id = "q1", text = "queued text", delivery = OpenCodeDelivery.Queue)),
                    client.pendingInputs(limited, "t1"),
                )
                val before = fixture.requests.size
                for (action in listOf("start", "update", "delete", "reorder")) {
                    val error = runCatching {
                        CodexPlusAdapter.queueMutation(
                            limited, "t1", action, id = "q1", text = "edited", ids = listOf("q1"),
                        )
                    }.exceptionOrNull()
                    assertTrue("$role $action should be refused locally", error is OpenCodeClientError)
                    assertEquals(403, (error as OpenCodeClientError).statusCode)
                    assertTrue("message must say full control is required: ${error.message}", error.message.contains("full control", ignoreCase = true))
                    assertEquals("message must explain what is allowed", true, error.message.contains("Switch this phone to full control"))
                }
                // The client-facing queue entry points go through the same gate.
                val move = runCatching { client.setPendingInputDelivery(limited, "t1", "q1", OpenCodeDelivery.Steer) }.exceptionOrNull()
                assertEquals(403, (move as OpenCodeClientError).statusCode)
                assertTrue(move.message.contains("full control", ignoreCase = true))
                val cancel = runCatching { client.cancelPendingInput(limited, "t1", "q1") }.exceptionOrNull()
                assertEquals(403, (cancel as OpenCodeClientError).statusCode)
                assertTrue(cancel.message.contains("full control", ignoreCase = true))
                assertEquals("no queue mutation may be sent for $role", before, fixture.requests.size)
                // Leaving a row queued is already its state: no request.
                client.setPendingInputDelivery(limited, "t1", "q1", OpenCodeDelivery.Queue)
                assertEquals(before, fixture.requests.size)
            }

            // A view-only pairing cannot even add to the queue.
            val view = server(fixture, "view")
            val viewAdd = runCatching { CodexPlusAdapter.queueMutation(view, "t1", "add", text = "nope") }.exceptionOrNull() as OpenCodeClientError
            assertEquals(403, viewAdd.statusCode)

            // A message pairing may add, and only add.
            val message = server(fixture, "message")
            CodexPlusAdapter.queueMutation(message, "t1", "add", text = "new queued")
            assertEquals(1, posted.size)
            assertEquals("add", posted.single().getValue("action").jsonPrimitive.content)
            assertEquals("new queued", posted.single().getValue("text").jsonPrimitive.content)

            // Full control sends the documented payloads.
            posted.clear()
            client.setPendingInputDelivery(full, "t1", "q1", OpenCodeDelivery.Steer)
            client.cancelPendingInput(full, "t1", "q1")
            CodexPlusAdapter.queueMutation(full, "t1", "update", id = "q1", text = "edited")
            CodexPlusAdapter.queueMutation(full, "t1", "reorder", ids = listOf("q2", "q1"))
            assertEquals(listOf("start", "delete", "update", "reorder"), posted.map { it.getValue("action").jsonPrimitive.content })
            assertEquals("q1", posted[0].getValue("id").jsonPrimitive.content)
            assertEquals("q1", posted[1].getValue("id").jsonPrimitive.content)
            assertEquals("q1", posted[2].getValue("id").jsonPrimitive.content)
            assertEquals("edited", posted[2].getValue("text").jsonPrimitive.content)
            assertEquals(
                listOf("q2", "q1"),
                (posted[3].getValue("ids") as JsonArray).map { it.jsonPrimitive.content },
            )
        } finally {
            fixture.close()
        }
    }

    @Test
    fun desktop403SurfacesTheServerErrorText() = runTest {
        val fixture = WireFixture { request ->
            when (request.route) {
                "GET /api/threads/t1" -> Reply.Json(200, """{"ok":true,"data":{"threadId":"t1","turns":[]}}""")
                "POST /api/threads/t1/queue" -> Reply.Json(403, """{"ok":false,"error":"此操作需要完全控制权限"}""")
                "POST /api/threads/t1/messages" -> Reply.Json(403, """{"ok":false,"error":"这台设备的权限不够"}""")
                else -> Reply.status(404)
            }
        }
        try {
            val full = server(fixture)
            val queueError = runCatching { OpenCodeClient.liveValue.cancelPendingInput(full, "t1", "q1") }.exceptionOrNull()
            assertTrue(queueError is OpenCodeClientError)
            assertEquals(403, (queueError as OpenCodeClientError).statusCode)
            assertEquals("此操作需要完全控制权限", queueError.message)

            val sendError = runCatching {
                OpenCodeClient.liveValue.sendPrompt(full, "t1", "hello", emptyList(), emptyList(), "m1", OpenCodeDelivery.Steer)
            }.exceptionOrNull()
            assertTrue(sendError is OpenCodeClientError)
            assertEquals(403, (sendError as OpenCodeClientError).statusCode)
            assertEquals("这台设备的权限不够", sendError.message)
        } finally {
            fixture.close()
        }
    }
}
