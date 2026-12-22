package ai.opencode.server

import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.server.model.OpenCodeDelivery
import ai.opencode.server.model.OpenCodeTranscriptItem
import ai.opencode.server.testing.WireFixture
import ai.opencode.server.testing.WireFixture.Reply
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * Maintainer round 3: new-echo discrimination, live role refresh, queued 200 aliases, and
 * unnamed thread creation.
 */
class CodexPlusMaintainerRound3Tests {
    @get:Rule val isolation = TestIsolationRule()

    private val WireFixture.httpRequests: List<WireFixture.Request>
        get() = requests.filterNot { it.path.endsWith("/stream") }

    private fun server(fixture: WireFixture, role: String = "full"): OpenCodeServer = fixture.server.copy(
        protocol = OpenCodeProtocol.CodexPlus,
        password = "device-token",
        codexPlusRole = role,
    )

    private fun user(id: String, text: String = "Hello", type: String = "userMessage"): String =
        """{"id":"$id","type":"$type","text":"$text"}"""

    private fun thread(vararg items: String): String =
        """{"ok":true,"data":{"threadId":"t1","cwd":"/work/app","turns":[{"turnId":"turn-1","items":[${items.joinToString(",")}]}]}}"""

    @Test
    fun anOldIdenticalEchoKeepsItsIdAndOnlyTheNewEchoTakesThePhoneAlias() = runTest {
        var posted = false
        val fixture = WireFixture { request ->
            when (request.route) {
                "POST /api/threads/t1/messages" -> {
                    posted = true
                    Reply.Json(200, """{"ok":true,"data":{"kind":"start","result":{}}}""")
                }
                "GET /api/threads/t1" -> Reply.Json(
                    200,
                    thread(*(if (posted) arrayOf(user("u-old"), user("u-new")) else arrayOf(user("u-old")))),
                )
                else -> Reply.status(404)
            }
        }
        try {
            val api = OpenCodeClient.liveValue
            val s = server(fixture)
            val phoneID = api.sendDeliveredPrompt(s, "t1", "Hello", OpenCodeDelivery.Steer)
            assertTrue(phoneID.startsWith("codexpp-"))

            val echoed = api.message(s, "t1", phoneID)
            assertEquals(listOf(phoneID), echoed.filterIsInstance<OpenCodeTranscriptItem.UserText>().map { it.id })

            val transcript = api.transcript(s, "t1", 50)
            assertEquals(
                listOf("u-old", phoneID),
                transcript.filterIsInstance<OpenCodeTranscriptItem.UserText>().map { it.id },
            )
            assertEquals(
                listOf("Hello", "Hello"),
                transcript.filterIsInstance<OpenCodeTranscriptItem.UserText>().map { it.text },
            )
        } finally {
            fixture.close()
        }
    }

    @Test
    fun healthRoleRefreshUnlocksFullControlWithoutAnotherMeRequest() = runTest {
        val posted = mutableListOf<JsonObject>()
        val fixture = WireFixture { request ->
            when (request.route) {
                "GET /api/me" -> Reply.Json(200, """{"ok":true,"data":{"role":"full"}}""")
                "POST /api/threads/t1/queue" -> {
                    posted += request.json()
                    Reply.Json(200, """{"ok":true,"data":{"items":[]}}""")
                }
                else -> Reply.status(404)
            }
        }
        try {
            val api = OpenCodeClient.liveValue
            val s = server(fixture, role = "view")
            api.health(s)
            api.cancelPendingInput(s, "t1", "q1")

            assertEquals(
                listOf("GET /api/me", "POST /api/threads/t1/queue"),
                fixture.httpRequests.map { it.route },
            )
            assertEquals("delete", posted.single().getValue("action").jsonPrimitive.content)
            assertEquals("q1", posted.single().getValue("id").jsonPrimitive.content)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun threadViewerRoleRefreshUnlocksFullControlWithoutMeRequest() = runTest {
        val posted = mutableListOf<JsonObject>()
        val fixture = WireFixture { request ->
            when (request.route) {
                "GET /api/threads/t1" -> Reply.Json(
                    200,
                    """{"ok":true,"data":{"threadId":"t1","viewerRole":"full","cwd":"/work/app","turns":[]}}""",
                )
                "POST /api/threads/t1/queue" -> {
                    posted += request.json()
                    Reply.Json(200, """{"ok":true,"data":{"items":[]}}""")
                }
                else -> Reply.status(404)
            }
        }
        try {
            val api = OpenCodeClient.liveValue
            val s = server(fixture, role = "view")
            api.transcript(s, "t1", 50)
            api.cancelPendingInput(s, "t1", "q1")

            assertEquals(
                listOf("GET /api/threads/t1", "POST /api/threads/t1/queue"),
                fixture.httpRequests.map { it.route },
            )
            assertEquals("delete", posted.single().getValue("action").jsonPrimitive.content)
            assertEquals("q1", posted.single().getValue("id").jsonPrimitive.content)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun aForbiddenResponseRefreshesTheRoleBeforeLaterLocalDenial() = runTest {
        val fixture = WireFixture { request ->
            when (request.route) {
                "GET /api/threads/t1/queue" -> Reply.Json(403, """{"ok":false,"error":"denied"}""")
                "GET /api/me" -> Reply.Json(200, """{"ok":true,"data":{"role":"view"}}""")
                else -> Reply.status(404)
            }
        }
        try {
            val api = OpenCodeClient.liveValue
            val s = server(fixture, role = "full")
            val first = runCatching { api.pendingInputs(s, "t1") }.exceptionOrNull() as OpenCodeClientError
            assertEquals(403, first.statusCode)
            assertEquals(
                listOf("GET /api/threads/t1/queue", "GET /api/me"),
                fixture.httpRequests.map { it.route },
            )

            val before = fixture.httpRequests.size
            val denied = runCatching { api.cancelPendingInput(s, "t1", "q1") }.exceptionOrNull() as OpenCodeClientError
            assertEquals(403, denied.statusCode)
            assertEquals("the refreshed view role must deny locally", before, fixture.httpRequests.size)
            assertFalse(fixture.httpRequests.any { it.route == "POST /api/threads/t1/queue" })
        } finally {
            fixture.close()
        }
    }

    @Test
    fun aQueuedAddAcceptedWith200AliasesQueueAndEchoIdsAndCancelsByDesktopId() = runTest {
        var queueReads = 0
        var posted = false
        val postedBodies = mutableListOf<JsonObject>()
        val fixture = WireFixture { request ->
            when (request.route) {
                "GET /api/threads/t1/queue" -> {
                    queueReads += 1
                    val items = if (queueReads == 1) {
                        """{"id":"q-old","text":"Hello"}"""
                    } else {
                        """{"id":"q-old","text":"Hello"},{"id":"q-new","text":"Hello"}"""
                    }
                    Reply.Json(200, """{"ok":true,"data":{"items":[$items]}}""")
                }
                "GET /api/threads/t1" -> Reply.Json(
                    200,
                    thread(*(if (posted) arrayOf(user("u-old"), user("u-new")) else arrayOf(user("u-old")))),
                )
                "POST /api/threads/t1/queue" -> {
                    val body = request.json()
                    postedBodies += body
                    if (body.getValue("action").jsonPrimitive.content == "add") posted = true
                    Reply.Json(200, """{"ok":true,"data":{"items":[]}}""")
                }
                else -> Reply.status(404)
            }
        }
        try {
            val api = OpenCodeClient.liveValue
            val s = server(fixture)
            api.sendPrompt(s, "t1", "Hello", emptyList(), emptyList(), "phone-1", OpenCodeDelivery.Queue)

            val echoed = api.message(s, "t1", "phone-1")
            assertEquals(listOf("phone-1"), echoed.filterIsInstance<OpenCodeTranscriptItem.UserText>().map { it.id })

            val pending = api.pendingInputs(s, "t1")
            assertEquals(listOf("q-old", "phone-1"), pending.map { it.id })
            assertEquals(listOf("Hello", "Hello"), pending.map { it.text })

            api.cancelPendingInput(s, "t1", "phone-1")
            assertEquals(listOf("add", "delete"), postedBodies.map { it.getValue("action").jsonPrimitive.content })
            assertEquals("Hello", postedBodies[0].getValue("text").jsonPrimitive.content)
            assertEquals("q-new", postedBodies[1].getValue("id").jsonPrimitive.content)
            assertEquals(
                listOf("u-old", "phone-1"),
                api.transcript(s, "t1", 50).filterIsInstance<OpenCodeTranscriptItem.UserText>().map { it.id },
            )
        } finally {
            fixture.close()
        }
    }

    @Test
    fun createSessionLeavesNamingToTheDesktop() = runTest {
        val posted = mutableListOf<JsonObject>()
        val fixture = WireFixture { request ->
            when (request.route) {
                "POST /api/threads" -> {
                    posted += request.json()
                    Reply.Json(200, """{"ok":true,"data":{"threadId":"t-new"}}""")
                }
                "GET /api/threads/t-new" -> Reply.Json(
                    200,
                    """{"ok":true,"data":{"threadId":"t-new","title":"Fresh title","cwd":"/work/app","turns":[]}}""",
                )
                else -> Reply.status(404)
            }
        }
        try {
            val session = OpenCodeClient.liveValue.createSession(server(fixture), "/work/app", null)
            assertEquals("t-new", session.id)
            assertEquals("Fresh title", session.title)
            assertEquals("Fresh title", session.serverTitle)
            val body = posted.single()
            assertFalse(body.containsKey("name"))
            assertEquals("/work/app", body.getValue("cwd").jsonPrimitive.content)
            assertEquals("", body.getValue("text").jsonPrimitive.content)
            assertEquals(
                listOf("POST /api/threads", "GET /api/threads/t-new"),
                fixture.httpRequests.map { it.route },
            )
        } finally {
            fixture.close()
        }
    }
}
