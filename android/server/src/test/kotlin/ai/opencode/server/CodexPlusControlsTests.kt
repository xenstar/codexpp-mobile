package ai.opencode.server

import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.server.model.OpenCodeTranscriptItem
import ai.opencode.server.testing.WireFixture
import ai.opencode.server.testing.WireFixture.Reply
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Codex++ thread options/settings mapped onto the stock model and agent surfaces, and paging. */
class CodexPlusControlsTests {
    @get:Rule val isolation = TestIsolationRule()

    private fun codex(fixture: WireFixture, role: String = "full"): OpenCodeServer = fixture.server.copy(
        protocol = OpenCodeProtocol.CodexPlus,
        password = "device-token",
        codexPlusRole = role,
    )

    private val optionsJson = """{"ok":true,"data":{
        "models":[
            {"id":"openai/codex-mock","label":"Codex Mock","description":"Mock","efforts":["low","medium","high"],"defaultEffort":"medium","isDefault":true},
            {"id":"openai/codex-mock-mini","label":"Codex Mock Mini","efforts":["low","medium"],"isDefault":false}
        ],
        "permissionModes":[
            {"id":"read-only","label":"read only","detail":"no writes"},
            {"id":"auto","label":"default","detail":"asks first"},
            {"id":"full-access","label":"full access"}
        ],
        "collaborationModes":[{"id":"default","label":"Default"},{"id":"plan","label":"Plan"}],
        "current":{"model":"openai/codex-mock","effort":"medium","serviceTier":null,"permissionMode":"auto","collaborationMode":"default"}
    }}"""

    private val viewJson = """{"ok":true,"data":{
        "threadId":"t1","title":"Mock thread","cwd":"/work/app","runtime":"idle",
        "model":"openai/codex-mock","controls":{"model":"openai/codex-mock","effort":"medium","permissionMode":"auto"},
        "turns":[{"turnId":"turn-1","items":[{"id":"u1","type":"userMessage","text":"Hello"},{"id":"a1","type":"agentMessage","text":"Hi"}]}]
    }}"""

    private val threadsJson = """{"ok":true,"data":{"threads":[
        {"id":"t1","title":"Mock thread","cwd":"/work/app","model":"openai/codex-mock","updatedAt":"2026-12-20T10:00:00Z","archived":false,"status":"idle"}
    ]}}"""

    /** A picker opened on a cold start mounts before the first thread read: the index answers. */
    @Test
    fun aPickerOpenedBeforeAnyThreadReadStillFindsTheOptions() = runTest {
        val fixture = WireFixture { request ->
            when (request.route) {
                "GET /api/threads" -> Reply.Json(200, threadsJson)
                "GET /api/threads/t1/options" -> Reply.Json(200, optionsJson)
                else -> Reply.status(404)
            }
        }
        try {
            val client = OpenCodeClient.liveValue
            val server = codex(fixture)
            val catalog = client.modelCatalog(server, "/work/app")
            assertEquals(listOf("Codex Mock", "Codex Mock Mini"), catalog.models.map { it.name })
            assertEquals(1, fixture.requests.count { it.route == "GET /api/threads" })
            val agents = client.primaryAgents(server, "/work/app")
            assertEquals(listOf("read-only", "auto", "full-access"), agents.map { it.id })
            // The index is remembered: the second picker does not list threads again.
            assertEquals(1, fixture.requests.count { it.route == "GET /api/threads" })
        } finally {
            fixture.close()
        }
    }

    @Test
    fun modelCatalogComesFromThreadOptionsAndSwitchWritesModelAndEffort() = runTest {
        val fixture = WireFixture { request ->
            when (request.route) {
                "GET /api/threads/t1" -> Reply.Json(200, viewJson)
                "GET /api/threads/t1/options" -> Reply.Json(200, optionsJson)
                "POST /api/threads/t1/settings" -> Reply.Json(200, viewJson)
                else -> Reply.status(404)
            }
        }
        try {
            val client = OpenCodeClient.liveValue
            val server = codex(fixture)
            val session = client.getSession(server, "t1")
            assertEquals("/work/app", session.directory)
            assertEquals("auto", session.agent)
            assertEquals("medium", session.model?.variant)
            val catalog = client.modelCatalog(server, "/work/app")
            assertEquals(listOf("Codex Mock", "Codex Mock Mini"), catalog.models.map { it.name })
            assertEquals(listOf("openai/codex-mock", "openai/codex-mock-mini"), catalog.models.map { it.id })
            assertEquals(listOf("low", "medium", "high"), catalog.models.first().variants)
            assertEquals("openai/codex-mock", catalog.defaultModel?.id)
            val picked = catalog.models[1].ref("high")
            client.switchModel(server, "t1", picked)
            val post = fixture.requests.last { it.route == "POST /api/threads/t1/settings" }
            assertTrue(post.bodyText, post.bodyText.contains("\"model\":\"openai/codex-mock-mini\""))
            assertTrue(post.bodyText, post.bodyText.contains("\"effort\":\"high\""))
        } finally {
            fixture.close()
        }
    }

    @Test
    fun permissionModesAreTheAgentChoicesAndSwitchWritesPermissionMode() = runTest {
        val fixture = WireFixture { request ->
            when (request.route) {
                "GET /api/threads/t1" -> Reply.Json(200, viewJson)
                "GET /api/threads/t1/options" -> Reply.Json(200, optionsJson)
                "POST /api/threads/t1/settings" -> Reply.Json(200, viewJson)
                else -> Reply.status(404)
            }
        }
        try {
            val client = OpenCodeClient.liveValue
            val server = codex(fixture)
            client.getSession(server, "t1")
            val agents = client.primaryAgents(server, "/work/app")
            assertEquals(listOf("read-only", "auto", "full-access"), agents.map { it.id })
            assertEquals(listOf("read only", "default", "full access"), agents.map { it.name })
            assertTrue(agents.all { it.mode == "primary" })
            client.switchAgent(server, "t1", "full-access")
            val post = fixture.requests.last { it.route == "POST /api/threads/t1/settings" }
            assertTrue(post.bodyText, post.bodyText.contains("\"permissionMode\":\"full-access\""))
            assertFalse(post.bodyText.contains("\"model\""))
        } finally {
            fixture.close()
        }
    }

    @Test
    fun switchingAnUncachedUnprefixedDesktopModelDoesNotInventACodexPrefix() = runTest {
        val fixture = WireFixture { request ->
            when (request.route) {
                "GET /api/threads/t1" -> Reply.Json(200, viewJson)
                "POST /api/threads/t1/settings" -> Reply.Json(200, viewJson)
                else -> Reply.status(404)
            }
        }
        try {
            val client = OpenCodeClient.liveValue
            val server = codex(fixture)
            // No catalog was loaded for this server, so the raw options id is not cached.
            // `providerID == "codex"` is the synthetic provider for an unprefixed desktop id.
            client.switchModel(
                server,
                "t1",
                ai.opencode.server.model.OpenCodeModelRef(id = "gpt-5.4", providerID = "codex", variant = "high"),
            )
            val post = fixture.requests.last { it.route == "POST /api/threads/t1/settings" }
            assertTrue(post.bodyText, post.bodyText.contains("\"model\":\"gpt-5.4\""))
            assertFalse(post.bodyText, post.bodyText.contains("\"model\":\"codex/gpt-5.4\""))
            assertTrue(post.bodyText, post.bodyText.contains("\"effort\":\"high\""))
        } finally {
            fixture.close()
        }
    }

    @Test
    fun aViewOnlyDeviceGetsNoPickersAndASwitchIsRefused() = runTest {
        val fixture = WireFixture { Reply.status(404) }
        try {
            val client = OpenCodeClient.liveValue
            val server = codex(fixture, role = "view")
            assertTrue(client.modelCatalog(server, "/work/app").models.isEmpty())
            assertTrue(client.primaryAgents(server, "/work/app").isEmpty())
            var refused: OpenCodeClientError? = null
            try {
                client.switchModel(server, "t1", ai.opencode.server.model.OpenCodeModelRef("codex-mock", "openai"))
            } catch (error: OpenCodeClientError) {
                refused = error
            }
            assertEquals(403, refused?.statusCode)
            assertTrue(fixture.requests.none { it.route.startsWith("POST") })
        } finally {
            fixture.close()
        }
    }

    @Test
    fun aShortThreadIsComplete() = runTest {
        val fixture = WireFixture { request ->
            when (request.route) {
                "GET /api/threads/t1" -> Reply.Json(200, viewJson)
                else -> Reply.status(404)
            }
        }
        try {
            val client = OpenCodeClient.liveValue
            val server = codex(fixture)
            val short = client.transcriptWithContextUsageAndCursor(server, "t1", 30)
            assertEquals(listOf("u1", "a1"), short.items.map(OpenCodeTranscriptItem::id))
            assertNotNull(short.pageCursor)
            assertTrue(short.pageCursor!!.isComplete)
            assertNull(short.pageCursor!!.next)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun aMultiTurnThreadPagesFromTheLoadedViewBeforeAnyEarlierRequest() = runTest {
        val turns = (1..25).joinToString(",") { n ->
            """{"turnId":"turn-$n","items":[{"id":"u$n","type":"userMessage","text":"question $n"},{"id":"a$n","type":"agentMessage","text":"answer $n"}]}"""
        }
        val fixture = WireFixture { request ->
            when (request.route) {
                "GET /api/threads/t1" ->
                    Reply.Json(200, """{"ok":true,"data":{"threadId":"t1","cwd":"/work/app","turns":[$turns]}}""")
                else -> Reply.status(404)
            }
        }
        try {
            val client = OpenCodeClient.liveValue
            val server = codex(fixture)
            val window = client.transcriptWithContextUsageAndCursor(server, "t1", 4)
            assertEquals(listOf("u24", "a24", "u25", "a25"), window.items.map(OpenCodeTranscriptItem::id))
            assertNotNull(window.pageCursor)
            assertFalse(window.pageCursor!!.isComplete)
            val first = client.historyPage(server, "t1", window.pageCursor!!.next)
            assertEquals(40, first.items.size)
            assertEquals("u4", first.items.first().id)
            assertNotNull(first.next)
            val second = client.historyPage(server, "t1", first.next)
            assertEquals(6, second.items.size)
            assertEquals("u1", second.items.first().id)
            assertNull(second.next)
            assertTrue(fixture.requests.none { it.path.endsWith("/earlier") })
        } finally {
            fixture.close()
        }
    }

    @Test
    fun aThreadListRowKeepsTheLastReportedPermissionModeAndEffort() = runTest {
        val fixture = WireFixture { request ->
            when (request.route) {
                "GET /api/threads/t1" -> Reply.Json(200, viewJson)
                "GET /api/threads" -> Reply.Json(200, threadsJson)
                else -> Reply.status(404)
            }
        }
        try {
            val client = OpenCodeClient.liveValue
            val server = codex(fixture)
            val viewed = client.getSession(server, "t1")
            assertEquals("auto", viewed.agent)
            assertEquals("medium", viewed.model?.variant)
            // Home's list snapshot arrives later (e.g. on reconnect) from a row that carries no
            // permission mode or effort: the session it replaces must keep the same values.
            val listed = client.homeSnapshot(server).sessions.single()
            assertEquals("t1", listed.id)
            assertEquals("auto", listed.agent)
            assertEquals("medium", listed.model?.variant)
        } finally {
            fixture.close()
        }
    }
}
