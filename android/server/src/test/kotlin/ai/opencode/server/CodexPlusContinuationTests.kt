package ai.opencode.server

import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.server.codexpp.CodexPlusThreadSync
import ai.opencode.server.model.OpenCodeTranscriptItem
import ai.opencode.server.model.OpenCodeDelivery
import ai.opencode.server.model.OpenCodePermissionReply
import ai.opencode.server.testing.WireFixture
import ai.opencode.server.testing.WireFixture.Reply
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class CodexPlusContinuationTests {
    @get:Rule val isolation = TestIsolationRule()

    private fun server(fixture: WireFixture) = fixture.server.copy(
        protocol = OpenCodeProtocol.CodexPlus, password = "device-token", codexPlusRole = "full",
    )

    private suspend fun clientError(block: suspend () -> Unit): OpenCodeClientError {
        try { block() } catch (error: OpenCodeClientError) { return error }
        throw AssertionError("Expected OpenCodeClientError")
    }

    private val WireFixture.httpRequests: List<WireFixture.Request>
        get() = requests.filterNot { it.path.endsWith("/stream") }

    @Test
    fun historyTraversesMultiplePagesAndProjectsTheNewestLimitedTranscript() = runTest {
        val turns = (3..102).joinToString(",") { n ->
            """{"turnId":"turn-$n","items":[{"id":"a$n","type":"agentMessage","text":"message $n"}]}"""
        }
        val fixture = WireFixture { request ->
            when (request.route) {
                "GET /api/threads/t1" -> Reply.Json(200, """{"ok":true,"data":{"threadId":"t1","truncatedTurns":2,"turns":[$turns]}}""")
                "GET /api/threads/t1/earlier" -> when (request.queryValue("cursor")) {
                    null -> Reply.Json(200, """{"ok":true,"data":{"turns":[{"turnId":"turn-2","items":[{"id":"a2","type":"agentMessage","text":"older"}]}],"earlierCursor":"next"}}""")
                    "next" -> Reply.Json(200, """{"ok":true,"data":{"turns":[{"turnId":"turn-1","items":[{"id":"u1","type":"userMessage","text":"first"}]}],"truncatedTurns":0}}""")
                    else -> Reply.status(404)
                }
                else -> Reply.status(404)
            }
        }
        try {
            val client = OpenCodeClient.liveValue
            val s = server(fixture)
            val transcript = client.transcript(s, "t1", 3)
            assertEquals(listOf("a100", "a101", "a102"), transcript.map(OpenCodeTranscriptItem::id))
            val first = client.historyPage(s, "t1", null)
            // One page is bounded to roughly one transcript window instead of the whole 100-turn
            // view, and the rest of the view walks out of the adapter without another download.
            assertEquals(40, first.items.size)
            assertEquals("a63", first.items.first().id)
            val pages = mutableListOf(first)
            var cursor = first.next
            while (cursor != null) {
                val page = client.historyPage(s, "t1", cursor)
                assertTrue("page rows ${page.items.size}", page.items.size <= 40)
                pages += page
                cursor = page.next
            }
            val loaded = pages.flatMap { page -> page.items.map(OpenCodeTranscriptItem::id) }
            assertEquals(loaded.size, loaded.toSet().size)
            assertEquals((3..102).map { "a$it" }.toSet() + setOf("a2", "u1"), loaded.toSet())
            assertEquals(listOf("a2", "u1"), pages.takeLast(2).flatMap { it.items.map(OpenCodeTranscriptItem::id) })
            val earlier = fixture.requests.filter { it.path.endsWith("/earlier") }
            assertEquals(listOf("turn-3", "turn-2"), earlier.map { it.queryValue("before") })
            assertEquals("next", earlier.last().queryValue("cursor"))
        } finally { fixture.close() }
    }

    @Test
    fun outOfOrderDeltaCannotMutateThePreviousTranscript() {
        fun obj(value: String) = Json.parseToJsonElement(value).jsonObject
        val baseline = CodexPlusThreadSync.baselineFromView(obj("""{"threadId":"t1","prefix":"p1","turns":[{"turnId":"t","items":[{"id":"a","text":"original"}]}]}"""), "t1")!!
        val frame = obj("""{"type":"delta","seq":2,"base":1,"prefix":"p2","keep":0,"meta":{"threadId":"t1"},"turns":[],"append":{"index":0,"text":"unexpected"}}""")
        assertNull(CodexPlusThreadSync.accept(baseline, frame, "t1"))
        assertTrue(baseline.turns.single().toString().contains("original"))
        assertFalse(baseline.turns.single().toString().contains("unexpected"))
    }

    @Test
    fun unauthorizedInterruptFailsAndTargetsOnlyTheSelectedThread() = runTest {
        val fixture = WireFixture { Reply.Json(401, """{"ok":false,"error":"unauthorized"}""") }
        try {
            try {
                OpenCodeClient.liveValue.interrupt(server(fixture), "t1")
                fail("Expected unauthorized")
            } catch (error: OpenCodeClientError) {
                assertEquals(401, error.statusCode)
            }
            assertEquals(listOf("POST /api/threads/t1/interrupt"), fixture.requests.map { it.route })
        } finally { fixture.close() }
    }

    @Test
    fun successiveIdenticalSubmissionsEachReportTheirOwnLocalId() = runTest {
        var posts = 0
        val fixture = WireFixture { request ->
            when (request.route) {
                "GET /api/threads/t1" -> {
                    val items = (1..posts).joinToString(",") { """{"id":"u$it","type":"userMessage","text":"same"}""" }
                    Reply.Json(200, """{"ok":true,"data":{"threadId":"t1","turns":[{"turnId":"turn","items":[$items]}]}}""")
                }
                "POST /api/threads/t1/messages" -> { posts++; Reply.Json(200, """{"ok":true,"data":{}}""") }
                else -> Reply.status(404)
            }
        }
        try {
            val client = OpenCodeClient.liveValue
            val first = client.sendDeliveredPrompt(server(fixture), "t1", "same", OpenCodeDelivery.Steer)
            val second = client.sendDeliveredPrompt(server(fixture), "t1", "same", OpenCodeDelivery.Steer)
            // HTTP 200 is delivery, so each send reports its own generated id without waiting for
            // the desktop echo; two identical prompts never share an id.
            assertTrue("expected a generated local id, got $first", first.startsWith("codexpp-"))
            assertTrue("expected a generated local id, got $second", second.startsWith("codexpp-"))
            assertNotEquals(first, second)
            assertEquals(2, fixture.httpRequests.count { it.route == "POST /api/threads/t1/messages" })
            // Only the preflight snapshot precedes each POST: no read-back polls after a 200.
            assertEquals(2, fixture.httpRequests.count { it.route == "GET /api/threads/t1" })
        } finally { fixture.close() }
    }

    @Test
    fun ambiguousPostConfirmsANewMatchingItemFromReadBackWithoutReplaying() = runTest {
        var desktopWrote = false
        val fixture = WireFixture { request ->
            when (request.route) {
                "GET /api/threads/t1" -> {
                    val items = if (desktopWrote) """{"id":"desktop","type":"userMessage","text":"same"}""" else ""
                    Reply.Json(200, """{"ok":true,"data":{"threadId":"t1","turns":[{"turnId":"turn","items":[$items]}]}}""")
                }
                "POST /api/threads/t1/messages" -> {
                    desktopWrote = true // The phone POST is lost; the desktop independently writes the same text.
                    Reply.Failure(UrlErrorCode.TIMED_OUT)
                }
                else -> Reply.status(404)
            }
        }
        try {
            val id = OpenCodeClient.liveValue.sendDeliveredPrompt(server(fixture), "t1", "same", OpenCodeDelivery.Steer)
            // The item may have been recorded before the response was lost; read-back confirms it
            // and the ambiguous POST is never repeated.
            assertEquals("desktop", id)
            assertEquals(1, fixture.httpRequests.count { it.route == "POST /api/threads/t1/messages" })
        } finally { fixture.close() }
    }

    @Test
    fun acceptedPostIsDeliveredImmediatelyWithoutWaitingForItsDelayedEcho() = runTest {
        var posts = 0
        var readsAfterPost = 0
        val fixture = WireFixture { request ->
            when (request.route) {
                "GET /api/threads/t1" -> {
                    val items = if (posts == 0) {
                        ""
                    } else {
                        readsAfterPost++
                        // Desktop trims the prompt and a running thread records it as a steering
                        // item; it becomes visible only after a delay.
                        if (readsAfterPost <= 2) "" else """{"id":"recorded-1","type":"steeringUserMessage","text":"hello there"}"""
                    }
                    Reply.Json(200, """{"ok":true,"data":{"threadId":"t1","turns":[{"turnId":"turn","items":[$items]}]}}""")
                }
                "POST /api/threads/t1/messages" -> {
                    posts++
                    Reply.Json(200, """{"ok":true,"data":{}}""")
                }
                else -> Reply.status(404)
            }
        }
        try {
            val id = OpenCodeClient.liveValue.sendDeliveredPrompt(
                server(fixture), "t1", "  hello there \n", OpenCodeDelivery.Steer,
            )
            // The desktop trims the prompt and records it as a steering item only after a delay.
            // HTTP 200 already settled delivery, so the send returns without reading that echo.
            assertTrue("expected a generated local id, got $id", id.startsWith("codexpp-"))
            assertEquals(1, posts)
            assertEquals(0, readsAfterPost)
            assertEquals(
                listOf("GET /api/threads/t1", "POST /api/threads/t1/messages"),
                fixture.httpRequests.map { it.route },
            )
            assertTrue(fixture.requests.none { it.path.endsWith("/stream") })
        } finally { fixture.close() }
    }

    @Test
    fun acceptedPostWhoseEchoNeverArrivesIsStillDelivered() = runTest {
        var posts = 0
        var readsAfterPost = 0
        val fixture = WireFixture { request ->
            when (request.route) {
                "GET /api/threads/t1" -> {
                    if (posts > 0) readsAfterPost++
                    Reply.Json(200, """{"ok":true,"data":{"threadId":"t1","turns":[{"turnId":"turn","items":[]}]}}""")
                }
                "POST /api/threads/t1/messages" -> {
                    posts++
                    Reply.Json(200, """{"ok":true,"data":{}}""")
                }
                else -> Reply.status(404)
            }
        }
        try {
            val id = OpenCodeClient.liveValue.sendDeliveredPrompt(server(fixture), "t1", "lost echo", OpenCodeDelivery.Steer)
            // A 200 with no visible echo is still delivery: only ambiguous transport failures are
            // read back or failed closed.
            assertTrue("expected a generated local id, got $id", id.startsWith("codexpp-"))
            assertEquals(1, posts)
            assertEquals(0, readsAfterPost)
        } finally { fixture.close() }
    }

    @Test
    fun ambiguousPostIsNotConfirmedByAnotherWritersDifferentText() = runTest {
        var desktopWrote = false
        val fixture = WireFixture { request ->
            when (request.route) {
                "GET /api/threads/t1" -> {
                    val items = if (desktopWrote) """{"id":"other","type":"userMessage","text":"different"}""" else ""
                    Reply.Json(200, """{"ok":true,"data":{"threadId":"t1","turns":[{"turnId":"turn","items":[$items]}]}}""")
                }
                "POST /api/threads/t1/messages" -> { desktopWrote = true; Reply.Failure(UrlErrorCode.TIMED_OUT) }
                else -> Reply.status(404)
            }
        }
        try {
            val error = clientError { OpenCodeClient.liveValue.sendDeliveredPrompt(server(fixture), "t1", "same", OpenCodeDelivery.Steer) }
            assertEquals(409, error.statusCode)
            assertEquals(1, fixture.httpRequests.count { it.route == "POST /api/threads/t1/messages" })
        } finally { fixture.close() }
    }

    @Test
    fun authorizationFailureOnApprovalPostIsPropagatedWithoutRetry() = runTest {
        for (status in listOf(401, 403)) {
            val fixture = WireFixture { request ->
                when (request.route) {
                    "GET /api/threads/t1" -> Reply.Json(200, """{"ok":true,"data":{"threadId":"t1","turns":[],"requests":[{"id":"r1","method":"item/fileChange/requestApproval","params":{"reason":"Update docs"}}]}}""")
                    "POST /api/threads/t1/requests/r1" -> Reply.Json(status, """{"ok":false,"error":"denied"}""")
                    else -> Reply.status(404)
                }
            }
            try {
                val client = OpenCodeClient.liveValue
                val permission = client.familyPendingRequests(server(fixture), listOf("t1"), "/work").permissions.single()
                val error = clientError { client.replyPermission(server(fixture), "t1", permission.id, OpenCodePermissionReply.Once, null) }
                assertEquals(status, error.statusCode)
                assertEquals(1, fixture.httpRequests.count { it.route == "POST /api/threads/t1/requests/r1" })
            } finally { fixture.close() }
        }
    }

    @Test
    fun staleFileApprovalCannotBeRejectedAfterItsReasonChanges() = runTest {
        var reads = 0
        val fixture = WireFixture { request ->
            if (request.route == "GET /api/threads/t1") {
                reads++
                val reason = if (reads == 1) "Update docs" else "Replace config"
                Reply.Json(200, """{"ok":true,"data":{"threadId":"t1","turns":[],"requests":[{"id":"r1","method":"item/fileChange/requestApproval","params":{"reason":"$reason"}}]}}""")
            } else Reply.status(500)
        }
        try {
            val client = OpenCodeClient.liveValue
            val permission = client.familyPendingRequests(server(fixture), listOf("t1"), "/work").permissions.single()
            val error = clientError { client.replyPermission(server(fixture), "t1", permission.id, OpenCodePermissionReply.Reject, null) }
            assertEquals(409, error.statusCode)
            assertEquals(2, fixture.httpRequests.size)
            assertTrue(fixture.httpRequests.all { it.route == "GET /api/threads/t1" })
        } finally { fixture.close() }
    }

    @Test
    fun anAlreadyHandledApprovalIsNeverPostedASecondTime() = runTest {
        var handled = false
        val fixture = WireFixture { request ->
            when (request.route) {
                "GET /api/threads/t1" -> {
                    val requests = if (handled) "" else
                        """{"id":"r1","method":"item/fileChange/requestApproval","params":{"reason":"Update docs"}}"""
                    Reply.Json(
                        200,
                        """{"ok":true,"data":{"threadId":"t1","turns":[],"requests":[$requests]}}""",
                    )
                }
                "POST /api/threads/t1/requests/r1" -> {
                    handled = true
                    Reply.Json(200, """{"ok":true,"data":{}}""")
                }
                else -> Reply.status(404)
            }
        }
        try {
            val client = OpenCodeClient.liveValue
            val permission = client.familyPendingRequests(server(fixture), listOf("t1"), "/work")
                .permissions.single()
            client.replyPermission(server(fixture), "t1", permission.id, OpenCodePermissionReply.Once, null)
            val second = clientError {
                client.replyPermission(server(fixture), "t1", permission.id, OpenCodePermissionReply.Once, null)
            }
            assertEquals(404, second.statusCode)
            assertEquals(
                listOf(
                    "GET /api/threads/t1",
                    "GET /api/threads/t1", "POST /api/threads/t1/requests/r1",
                    "GET /api/threads/t1",
                ),
                fixture.httpRequests.map { it.route },
            )
            assertEquals(1, fixture.httpRequests.count { it.route == "POST /api/threads/t1/requests/r1" })
        } finally {
            fixture.close()
        }
    }

    @Test
    fun transportFailureThatNeverSentThePromptIsNotTreatedAsAmbiguous() = runTest {
        val fixture = WireFixture { request ->
            when (request.route) {
                "GET /api/threads/t1" -> Reply.Json(
                    200,
                    """{"ok":true,"data":{"threadId":"t1","turns":[]}}""",
                )
                "POST /api/threads/t1/messages" -> Reply.Failure(UrlErrorCode.CANNOT_CONNECT_TO_HOST)
                else -> Reply.status(404)
            }
        }
        try {
            val error = clientError {
                OpenCodeClient.liveValue.sendDeliveredPrompt(
                    server(fixture),
                    "t1",
                    "hello",
                    OpenCodeDelivery.Steer,
                )
            }
            assertNotEquals(409, error.statusCode)
            assertEquals(
                listOf("GET /api/threads/t1", "POST /api/threads/t1/messages"),
                fixture.httpRequests.map { it.route },
            )
        } finally {
            fixture.close()
        }
    }

    @Test
    fun interruptSuccessAndServerRejectionAreReportedWithoutRetry() = runTest {
        var attempts = 0
        val fixture = WireFixture { request ->
            if (request.route == "POST /api/threads/t1/interrupt") {
                attempts++
                if (attempts == 1) Reply.Json(200, """{"ok":true,"data":{}}""")
                else Reply.Json(403, """{"ok":false,"error":"forbidden"}""")
            } else Reply.status(404)
        }
        try {
            assertTrue(OpenCodeClient.liveValue.interrupt(server(fixture), "t1"))
            val error = clientError { OpenCodeClient.liveValue.interrupt(server(fixture), "t1") }
            assertEquals(403, error.statusCode)
            assertEquals(2, attempts)
        } finally { fixture.close() }
    }

    @Test
    fun failedPreflightAuthorizationNeverPostsPrompt() = runTest {
        for (status in listOf(401, 403)) {
            val fixture = WireFixture { Reply.Json(status, """{"ok":false,"error":"denied"}""") }
            try {
                val error = clientError { OpenCodeClient.liveValue.sendDeliveredPrompt(server(fixture), "t1", "hello", OpenCodeDelivery.Steer) }
                assertEquals(status, error.statusCode)
                assertTrue(fixture.requests.none { it.route.startsWith("POST ") })
            } finally { fixture.close() }
        }
    }

    @Test
    fun truncatedEarlierPageWithoutOpaqueCursorAdvancesAnchor() = runTest {
        val fixture = WireFixture { request ->
            when (request.route) {
                "GET /api/threads/t1" -> Reply.Json(200, """{"ok":true,"data":{"threadId":"t1","truncatedTurns":2,"turns":[{"turnId":"t3","items":[]}]}}""")
                "GET /api/threads/t1/earlier" -> when (request.queryValue("before")) {
                    "t3" -> Reply.Json(200, """{"ok":true,"data":{"truncatedTurns":1,"turns":[{"turnId":"t2","items":[]}]}}""")
                    "t2" -> Reply.Json(200, """{"ok":true,"data":{"truncatedTurns":0,"turns":[{"turnId":"t1","items":[]}]}}""")
                    else -> Reply.status(404)
                }
                else -> Reply.status(404)
            }
        }
        try {
            val client = OpenCodeClient.liveValue
            val first = client.historyPage(server(fixture), "t1", null)
            val second = client.historyPage(server(fixture), "t1", first.next!!)
            val third = client.historyPage(server(fixture), "t1", second.next!!)
            assertNull(third.next)
            assertEquals(listOf("t3", "t2"), fixture.httpRequests.filter { it.path.endsWith("/earlier") }.map { it.queryValue("before") })
        } finally { fixture.close() }
    }
}
