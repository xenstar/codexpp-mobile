package ai.opencode.server

import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.server.model.OpenCodeDelivery
import ai.opencode.server.model.OpenCodeFileReference
import ai.opencode.server.model.OpenCodeFormValue
import ai.opencode.server.model.OpenCodePermissionReply
import ai.opencode.server.model.OpenCodeSession
import ai.opencode.server.model.OpenCodeTranscriptItem
import ai.opencode.server.retry.TransportFailure
import ai.opencode.server.testing.WireFixture
import ai.opencode.server.testing.WireFixture.Reply
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Codex++ remote-control links and adapter routes, captured over the real OkHttp path. */
class CodexPlusAdapterTests {
    @get:Rule val isolation = TestIsolationRule()

    /**
     * HTTP requests without the one-shot `/stream` upgrade attempt that precedes each thread view
     * read. WireFixture answers that attempt as plain HTTP, so the adapter falls back to the view
     * GET; stream behaviour itself is covered by CodexPlusThreadStreamTests.
     */
    private val WireFixture.httpRequests: List<WireFixture.Request>
        get() = requests.filterNot { it.path.endsWith("/stream") }

    private val fingerprint = "ab".repeat(32)
    private val colonFingerprint = fingerprint.chunked(2).joinToString(":")

    private fun codex(
        fixture: WireFixture,
        role: String = "full",
        pin: String? = null,
    ): OpenCodeServer = fixture.server.copy(
        protocol = OpenCodeProtocol.CodexPlus,
        password = "device-token",
        codexPlusRole = role,
        certificateFingerprint = pin,
    )

    private suspend fun expectClientError(block: suspend () -> Unit): OpenCodeClientError {
        try {
            block()
        } catch (error: OpenCodeClientError) {
            return error
        }
        fail("Expected an OpenCodeClientError")
        throw AssertionError()
    }

    @Test
    fun aCodexPlusLinkCarriesItsCodePinAndAlternates() {
        val link = OpenCodePairingLink.decode(
            "https://box.example:7443/#pair=ab12-cd34&fp=$colonFingerprint&alt=lan.example,10.0.0.2&net=n1&ticket=t1&cf=relay.example",
        )!!
        assertEquals(OpenCodeProtocol.CodexPlus, link.protocol)
        assertEquals("AB12CD34", link.code)
        assertEquals("https://box.example:7443", link.origin)
        assertEquals(fingerprint, link.fingerprint)
        assertEquals(
            listOf("https://lan.example:7443", "https://10.0.0.2:7443", "https://relay.example"),
            link.alternateOrigins,
        )
        assertEquals(listOf("https://relay.example"), link.publicOrigins)
        // Redemption tries every listed address, including the public entry.
        assertEquals(listOf(link.origin) + link.alternateOrigins, link.redeemOrigins)
        assertEquals(link.alternateOrigins, link.server.alternateURLs)
        assertEquals(OpenCodeProtocol.CodexPlus, link.server.protocol)
        // The link's pin covers only its direct LAN/tailnet origins, never the cf public host.
        val pinned = listOf("https://box.example:7443", "https://lan.example:7443", "https://10.0.0.2:7443")
        assertEquals(pinned, link.pinnedOrigins)
        assertEquals(pinned, link.server.pinnedURLs)
        assertEquals(fingerprint, link.server.certificatePinFor("https://box.example:7443"))
        assertEquals(fingerprint, link.server.certificatePinFor("https://10.0.0.2:7443"))
        assertNull(link.server.certificatePinFor("https://relay.example"))
        assertNull(link.server.certificatePinFor("https://other.example"))
        // Sharing the link keeps the protocol and pin.
        assertEquals(link, OpenCodePairingLink.decode(link.deepLinkURL))
    }

    @Test
    fun aCloudflareCodexPlusLinkNeedsNoPinAndIgnoresTunnelFields() {
        val link = OpenCodePairingLink.decode("https://relay.example/#pair=abcd1234&net=n1&ticket=t1&cf=relay.example")!!
        assertEquals(OpenCodeProtocol.CodexPlus, link.protocol)
        assertNull(link.fingerprint)
        assertTrue(link.pinnedOrigins.isEmpty())
        assertEquals("https://relay.example", link.origin)
        assertNull(link.server.certificateFingerprint)
        assertNull(link.server.certificatePinFor("https://relay.example"))
        assertTrue(OpenCodePairingLink.isPairingEndpoint("https://relay.example/#pair=abcd1234"))
    }

    @Test
    fun aCustomPortCfOriginSurvivesCopiedPairingTextAndNeverUsesTheLanPin() {
        val raw = "https://box.example:7443/#pair=ab12-cd34&fp=$colonFingerprint&cf=relay.example:8443"
        val link = OpenCodePairingLink.decode(raw)!!
        assertEquals(listOf("https://relay.example:8443"), link.publicOrigins)
        assertNull(link.server.certificatePinFor("https://relay.example:8443"))
        assertEquals(fingerprint, link.server.certificatePinFor("https://box.example:7443"))

        // Pasting a link inside a sentence rebuilds it from the matched URLs. The public origin
        // must stay public, otherwise the rebuilt link tries to pin the public relay certificate.
        val copied = OpenCodePairingLink.decodeCopied("Pair with this link: $raw")!!
        assertEquals(link.code, copied.code)
        assertEquals(listOf("https://relay.example:8443"), copied.publicOrigins)
        assertEquals(link.pinnedOrigins, copied.pinnedOrigins)
        assertTrue(copied.server.pinnedURLs.none { it.contains("relay.example") })
        assertNull(copied.server.certificatePinFor("https://relay.example:8443"))
        assertEquals(fingerprint, copied.server.certificatePinFor("https://box.example:7443"))
    }

    @Test
    fun malformedCodexPlusLinksAreRejected() {
        for (text in listOf(
            "http://box.example/#pair=abcd1234",
            "https://box.example/path#pair=abcd1234",
            "https://box.example/?x=1#pair=abcd1234",
            "https://box.example/#pair=abc",
            "https://box.example/#pair=abcd1234&fp=abcd",
            "https://box.example/#pair=abcd1234&fp=${"zz".repeat(32)}",
            "https://box.example/#pair=abcd1234&alt=",
            "https://box.example/#pair=abcd1234&alt=lan.example,",
            "https://box.example/#pair=abcd1234&alt=,lan.example",
            "https://box.example/#pair=abcd1234&alt=lan.example/path",
            "https://box.example/#pair=abcd1234&cf=",
            "https://box.example/#pair=abcd1234&cf=relay.example:",
            "https://box.example/#pair=abcd1234&cf=relay.example:0",
            "https://box.example/#pair=abcd1234&cf=relay.example:70000",
            "https://box.example/#pair=abcd1234&cf=relay.example:abc",
            "https://box.example/#pair=abcd1234&cf=:443",
            "https://box.example/#pair=abcd1234&cf=relay.example:443:1",
            "https://box.example/#pair=abcd1234&cf=https://relay.example",
            "https://box.example/#pair=abcd1234&cf=relay.example&cf=other.example",
            "https://box.example/#pair=abcd1234&unknown=1",
            "https://user@box.example/#pair=abcd1234",
        )) {
            assertNull(text, OpenCodePairingLink.decode(text))
        }
    }

    @Test
    fun pairingPostsTheCodeOnceAndStoresTheDeviceToken() = runTest {
        val fixture = WireFixture { request ->
            if (request.route == "POST /api/pair") {
                Reply.Json(200, """{"ok":true,"data":{"token":"issued-token","device":{"name":"Studio Box","role":"message"}}}""")
            } else {
                Reply.status(404)
            }
        }
        try {
            val link = OpenCodePairingLink.decode("https://${fixture.host}/#pair=ab12cd34&fp=$fingerprint")!!
            val paired = OpenCodeClient.liveValue.redeemPairing(link)
            val sent = fixture.httpRequests.single()
            assertEquals("POST /api/pair", sent.route)
            assertNull(sent.header("Authorization"))
            assertNull(sent.header("Origin"))
            assertEquals("AB12CD34", sent.json().getValue("code").toString().trim('"'))
            assertEquals("Codex++ Mobile (Android)", sent.json().getValue("name").toString().trim('"'))
            assertEquals(OpenCodeProtocol.CodexPlus, paired.protocol)
            assertEquals("issued-token", paired.password)
            assertEquals("message", paired.codexPlusRole)
            assertEquals("Studio Box", paired.name)
            assertEquals(fingerprint, paired.certificateFingerprint)
            assertEquals(listOf(fixture.url), paired.pinnedURLs)
            assertEquals(fixture.url, paired.url)
            assertTrue(paired.alternateURLs.isEmpty())
        } finally {
            fixture.close()
        }
    }

    @Test
    fun healthUsesBearerAuthWithoutAnOriginHeader() = runTest {
        val fixture = WireFixture { Reply.Json(200, """{"ok":true,"data":{"device":"Studio Box"}}""") }
        try {
            OpenCodeClient.liveValue.health(codex(fixture))
            val sent = fixture.httpRequests.single()
            assertEquals("GET /api/me", sent.route)
            assertEquals("Bearer device-token", sent.header("Authorization"))
            assertNull(sent.header("Origin"))
        } finally {
            fixture.close()
        }
    }

    @Test
    fun aRejectedTokenIsReportedAsUnauthorized() = runTest {
        val fixture = WireFixture { Reply.Json(401, """{"ok":false,"error":"unauthorized"}""") }
        try {
            val error = expectClientError { OpenCodeClient.liveValue.health(codex(fixture)) }
            assertEquals(401, error.statusCode)
            assertFalse(error.isUnsupported)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun serverStringNeverCarriesTheDeviceTokenOrHeaderValues() {
        val server = OpenCodeServer(
            url = "https://box.example:7443",
            username = "phone",
            password = "device-token-secret",
            headers = listOf(OpenCodeServer.Header("CF-Access-Client-Secret", "header-value-secret")),
            protocol = OpenCodeProtocol.CodexPlus,
            certificateFingerprint = fingerprint,
            codexPlusRole = "full",
        )
        val rendered = server.toString()
        assertTrue(rendered.contains("password=<redacted>"))
        assertTrue(rendered.contains("headers=1 redacted"))
        assertFalse(rendered.contains("device-token-secret"))
        assertFalse(rendered.contains("header-value-secret"))
    }

    @Test
    fun homeSnapshotProjectsThreadsActiveStatusAndProjects() = runTest {
        val body = """
            {"ok":true,"data":{"nextCursor":"cursor-2","threads":[
              {"id":"t1","title":"First thread","preview":"Hello there","cwd":"/work/app","model":"openai/gpt-5","updatedAt":"2026-12-20T10:00:00Z","archived":false,"status":"active"},
              {"id":"t2","title":"Second thread","preview":"","cwd":"/work/app","model":"openai/gpt-5","updatedAt":"2026-12-19T10:00:00Z","archived":false,"status":"idle"}
            ]}}
        """.trimIndent()
        val fixture = WireFixture { Reply.Json(200, body) }
        try {
            val snapshot = OpenCodeClient.liveValue.homeSnapshot(codex(fixture))
            val sent = fixture.httpRequests.single()
            assertEquals("GET /api/threads", sent.route)
            assertEquals("false", sent.queryValue("archived"))
            assertEquals(listOf("t1", "t2"), snapshot.sessions.map { it.id })
            assertEquals("First thread", snapshot.sessions[0].title)
            assertEquals(setOf("t1"), snapshot.activeSessionIDs)
            assertEquals("cursor-2", snapshot.nextCursor)
            assertEquals("/work/app", snapshot.defaultDirectory)
            assertEquals("/work/app", snapshot.projects.single().directory)
            assertEquals("app", snapshot.projects.single().name)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun transcriptMapsKnownItemsAndIgnoresUnknownOnes() = runTest {
        val body = """
            {"ok":true,"data":{"threadId":"t1","title":"Work","cwd":"/work/app","model":"openai/gpt-5","runtime":"active","truncatedTurns":0,"turns":[
              {"turnId":"turn-1","items":[
                {"id":"u1","type":"userMessage","text":"Run the tests"},
                {"id":"a1","type":"agentMessage","text":"All green."},
                {"id":"r1","type":"reasoning","text":"Checking output."},
                {"id":"c1","type":"commandExecution","command":"gradlew test","status":"completed","exitCode":0,"aggregatedOutput":"BUILD SUCCESSFUL"},
                {"id":"f1","type":"fileChange","status":"completed","changes":[{"path":"Main.kt","patch":"@@ -1 +1 @@"}]},
                {"id":"x1","type":"futureItem","text":"ignore me"}
              ]}
            ]}}
        """.trimIndent()
        val fixture = WireFixture { Reply.Json(200, body) }
        try {
            val items = OpenCodeClient.liveValue.transcript(codex(fixture), "t1", 50)
            val request = fixture.httpRequests.single()
            assertEquals("GET /api/threads/t1", request.route)
            assertEquals("1", request.queryValue("viewer"))
            assertEquals(
                listOf("u1", "a1", "r1", "c1", "f1"),
                items.map(OpenCodeTranscriptItem::id),
            )
            assertEquals("Run the tests", (items[0] as OpenCodeTranscriptItem.UserText).text)
            assertEquals("All green.", (items[1] as OpenCodeTranscriptItem.AssistantMarkdown).text)
            assertEquals("Checking output.", (items[2] as OpenCodeTranscriptItem.Reasoning).text)
            assertEquals("shell", (items[3] as OpenCodeTranscriptItem.Tool).call.name)
            assertEquals("apply_patch", (items[4] as OpenCodeTranscriptItem.Tool).call.name)
            assertTrue(OpenCodeClient.liveValue.isSessionActive(codex(fixture), "t1"))
        } finally {
            fixture.close()
        }
    }

    @Test
    fun historyPageFollowsTheEarlierCursor() = runTest {
        val fixture = WireFixture { request ->
            when (request.route) {
                "GET /api/threads/t1" -> Reply.Json(
                    200,
                    """{"ok":true,"data":{"threadId":"t1","cwd":"/work/app","truncatedTurns":2,"turns":[{"turnId":"turn-3","items":[{"id":"a3","type":"agentMessage","text":"Newest"}]}]}}""",
                )
                "GET /api/threads/t1/earlier" -> Reply.Json(
                    200,
                    """{"ok":true,"data":{"turns":[{"turnId":"turn-2","items":[{"id":"a2","type":"agentMessage","text":"Older"}]}],"truncatedTurns":1,"earlierCursor":"opaque-2"}}""",
                )
                else -> Reply.status(404)
            }
        }
        try {
            val first = OpenCodeClient.liveValue.historyPage(codex(fixture), "t1", null)
            assertEquals(listOf("a3"), first.items.map(OpenCodeTranscriptItem::id))
            assertNotNull(first.next)
            val second = OpenCodeClient.liveValue.historyPage(codex(fixture), "t1", first.next)
            val earlier = fixture.httpRequests.last()
            assertEquals("GET /api/threads/t1/earlier", earlier.route)
            assertEquals("turn-3", earlier.queryValue("before"))
            assertEquals(listOf("a2"), second.items.map(OpenCodeTranscriptItem::id))
            assertNotNull(second.next)
            val third = OpenCodeClient.liveValue.historyPage(codex(fixture), "t1", second.next)
            val nextEarlier = fixture.httpRequests.last()
            // The cursor the server issues for the page it just returned is sent back with that
            // page's oldest turn as the anchor.
            assertEquals("turn-2", nextEarlier.queryValue("before"))
            assertEquals("opaque-2", nextEarlier.queryValue("cursor"))
            assertEquals(listOf("a2"), third.items.map(OpenCodeTranscriptItem::id))
        } finally {
            fixture.close()
        }
    }

    @Test
    fun historyBatchesBindEachEarlierCursorToThatBatchesFirstTurn() = runTest {
        fun turn(n: Int) = """{"turnId":"t$n","items":[{"id":"a$n","type":"agentMessage","text":"m$n"}]}"""
        fun page(turns: String, earlier: String? = null, truncated: Int = 0): Reply = Reply.Json(
            200,
            """{"ok":true,"data":{"turns":[$turns],"truncatedTurns":$truncated${earlier?.let { ""","earlierCursor":"$it"""" }.orEmpty()}}}""",
        )
        val earlierRequests = mutableListOf<Pair<String?, String?>>()
        val fixture = WireFixture { request ->
            when (request.route) {
                "GET /api/threads/t1" -> Reply.Json(
                    200,
                    """{"ok":true,"data":{"threadId":"t1","truncatedTurns":5,"turns":[${turn(6)}]}}""",
                )
                "GET /api/threads/t1/earlier" -> {
                    val before = request.queryValue("before")
                    val cursor = request.queryValue("cursor")
                    earlierRequests += before to cursor
                    // Same guard as the desktop: a cursor is valid only with the first turn of the
                    // batch that issued it. A mismatched pair is HTTP 400.
                    when (before to cursor) {
                        "t6" to null -> page("${turn(4)},${turn(5)}", earlier = "c43", truncated = 3)
                        "t4" to "c43" -> page("${turn(2)},${turn(3)}", earlier = "c21", truncated = 1)
                        "t2" to "c21" -> page(turn(1))
                        else -> Reply.Json(400, """{"ok":false,"error":"历史游标与当前会话不匹配"}""")
                    }
                }
                else -> Reply.status(404)
            }
        }
        try {
            val client = OpenCodeClient.liveValue
            val s = codex(fixture)
            val loaded = mutableListOf<String>()
            var cursor: String? = null
            var pages = 0
            do {
                val page = client.historyPage(s, "t1", cursor)
                loaded += page.items.map(OpenCodeTranscriptItem::id)
                cursor = page.next
                pages++
            } while (cursor != null && pages < 12)
            assertNull("paging must terminate at the oldest batch", cursor)
            assertEquals(listOf("a6", "a4", "a5", "a2", "a3", "a1"), loaded)
            assertEquals(loaded.size, loaded.toSet().size)
            assertEquals(listOf("t6" to null, "t4" to "c43", "t2" to "c21"), earlierRequests)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun threadRefreshWalksEveryIndexPageBeforeReportingDeletions() = runTest {
        fun thread(id: String, updatedAt: String) =
            """{"id":"$id","title":"Thread $id","preview":"","cwd":"/work/app","model":"openai/gpt-5","updatedAt":"$updatedAt","archived":false,"status":"idle"}"""
        fun page(threads: String, next: String? = null): Reply =
            Reply.Json(200, """{"ok":true,"data":{"nextCursor":${next?.let { "\"$it\"" } ?: "null"},"threads":[$threads]}}""")
        var threadCalls = 0
        val fixture = WireFixture { request ->
            when (request.route) {
                "GET /api/changes" -> when (request.queryValue("since")) {
                    null -> Reply.Json(200, """{"ok":true,"data":{"cursor":"c1","changed":true}}""")
                    "c1" -> Reply.Json(200, """{"ok":true,"data":{"cursor":"c2","changed":true}}""")
                    else -> Reply.Json(200, """{"ok":true,"data":{"cursor":"c3","changed":true}}""")
                }
                "GET /api/threads" -> {
                    if (request.queryValue("archived") == "true") {
                        page("")
                    } else {
                        threadCalls++
                        when (threadCalls) {
                            // Initial snapshot: t2 and t3 live on page 2.
                            1 -> page("${thread("t1", "2026-12-20T10:00:00Z")},${thread("t2", "2026-12-20T10:00:00Z")}", next = "p2")
                            2 -> page(thread("t3", "2026-12-20T10:00:00Z"))
                            // Changed poll: page 1 now holds only t1; t2/t3 moved to page 2.
                            3 -> page(thread("t1", "2026-12-20T10:01:00Z"), next = "p2")
                            4 -> page("${thread("t2", "2026-12-20T10:00:00Z")},${thread("t3", "2026-12-20T10:00:00Z")}")
                            else -> page("${thread("t1", "2026-12-20T10:01:00Z")},${thread("t2", "2026-12-20T10:00:00Z")},${thread("t3", "2026-12-20T10:00:00Z")}")
                        }
                    }
                }
                else -> Reply.status(404)
            }
        }
        try {
            val events = OpenCodeClient.liveValue.events(codex(fixture)).take(4).toList()
            assertEquals(
                listOf(
                    OpenCodeServerEvent.Connected,
                    OpenCodeServerEvent.AttentionChanged(null),
                    OpenCodeServerEvent.MessageInvalidated("t1"),
                    OpenCodeServerEvent.AttentionChanged(null),
                ),
                events,
            )
            assertTrue("no unseen thread may be reported deleted", events.none { it is OpenCodeServerEvent.SessionDeleted })
            assertEquals(
                listOf(null, "p2", null, "p2"),
                fixture.httpRequests.filter { it.route == "GET /api/threads" && it.queryValue("archived") != "true" }
                    .map { it.queryValue("cursor") }.take(4),
            )
        } finally {
            fixture.close()
        }
    }

    @Test
    fun archivingAThreadIsAnArchiveChangeAndOnlyAThreadAbsentFromBothListsIsDeleted() = runTest {
        fun thread(id: String, archived: Boolean) =
            """{"id":"$id","title":"Thread $id","preview":"","cwd":"/work/app","model":"openai/gpt-5","updatedAt":"2026-12-20T10:00:00Z","archived":$archived,"status":"idle"}"""
        fun page(threads: String): Reply =
            Reply.Json(200, """{"ok":true,"data":{"nextCursor":null,"threads":[$threads]}}""")
        var afterChange = false
        val fixture = WireFixture { request ->
            when (request.route) {
                "GET /api/changes" -> when (request.queryValue("since")) {
                    null -> Reply.Json(200, """{"ok":true,"data":{"cursor":"c1","changed":true}}""")
                    else -> {
                        afterChange = true
                        Reply.Json(200, """{"ok":true,"data":{"cursor":"c2","changed":true}}""")
                    }
                }
                "GET /api/threads" -> {
                    val archivedOnly = request.queryValue("archived") == "true"
                    when {
                        !afterChange && archivedOnly -> page("")
                        // t2 is archived on the desktop; t3 is actually deleted.
                        !afterChange -> page("${thread("t1", false)},${thread("t2", false)},${thread("t3", false)}")
                        archivedOnly -> page(thread("t2", true))
                        else -> page(thread("t1", false))
                    }
                }
                else -> Reply.status(404)
            }
        }
        try {
            val events = OpenCodeClient.liveValue.events(codex(fixture)).take(4).toList()
            assertEquals(
                listOf(
                    OpenCodeServerEvent.Connected,
                    OpenCodeServerEvent.AttentionChanged(null),
                    OpenCodeServerEvent.SessionArchiveChanged("t2", isArchived = true),
                    OpenCodeServerEvent.SessionDeleted("t3"),
                ),
                events,
            )
            val listRequests = fixture.httpRequests.filter { it.route == "GET /api/threads" }
            assertTrue(listRequests.isNotEmpty())
            assertTrue(listRequests.all { it.queryValue("archived") in setOf("false", "true") })
            assertTrue(listRequests.any { it.queryValue("archived") == "true" })
        } finally {
            fixture.close()
        }
    }

    @Test
    fun aViewOnlyPairingCannotSendOrInterrupt() = runTest {
        val fixture = WireFixture { Reply.Json(200, """{"ok":true,"data":{}}""") }
        try {
            val view = codex(fixture, role = "view")
            val errors = listOf(
                expectClientError {
                    OpenCodeClient.liveValue.sendPrompt(view, "t1", "hi", emptyList(), emptyList(), "m1", OpenCodeDelivery.Steer)
                },
                expectClientError { OpenCodeClient.liveValue.createSession(view, "/work/app", null) },
                expectClientError { OpenCodeClient.liveValue.interrupt(view, "t1") },
            )
            for (error in errors) {
                assertEquals(403, error.statusCode)
            }
            assertTrue(fixture.httpRequests.isEmpty())
        } finally {
            fixture.close()
        }
    }

    @Test
    fun aMessageRoleSendsTextButRejectsFiles() = runTest {
        var added = false
        fun view() = """{"ok":true,"data":{"threadId":"t1","cwd":"/work/app","turns":[{"turnId":"turn-1","items":[${
            if (added) """{"id":"u-new","type":"userMessage","text":"Hello"}""" else ""
        }]}]}}"""
        val fixture = WireFixture { request ->
            when (request.route) {
                "GET /api/threads/t1" -> Reply.Json(200, view())
                "POST /api/threads/t1/messages" -> {
                    added = true
                    Reply.Json(200, """{"ok":true,"data":{}}""")
                }
                else -> Reply.status(404)
            }
        }
        try {
            val message = codex(fixture, role = "message")
            OpenCodeClient.liveValue.sendPrompt(message, "t1", "Hello", emptyList(), emptyList(), "m1", OpenCodeDelivery.Steer)
            val sent = fixture.httpRequests.filter { it.route == "POST /api/threads/t1/messages" }.single()
            assertEquals("POST /api/threads/t1/messages", sent.route)
            assertEquals("Bearer device-token", sent.header("Authorization"))
            assertEquals("Hello", sent.json().getValue("text").toString().trim('"'))
            assertEquals(
                listOf("GET /api/threads/t1", "POST /api/threads/t1/messages"),
                fixture.httpRequests.map { it.route },
            )

            val before = fixture.httpRequests.size
            val error = expectClientError {
                OpenCodeClient.liveValue.sendPrompt(
                    message,
                    "t1",
                    "Hello",
                    emptyList(),
                    listOf(OpenCodeFileReference("notes.txt", "text/plain", "/work/notes.txt")),
                    "m2",
                    OpenCodeDelivery.Steer,
                )
            }
            assertTrue(error.isUnsupported)
            assertEquals("An unsupported file sends nothing", before, fixture.httpRequests.size)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun stockOnlyRoutesAreStoppedBeforeAnyRequestIsSent() = runTest {
        val fixture = WireFixture { Reply.Json(200, """{"ok":true,"data":{}}""") }
        try {
            val error = expectClientError { OpenCodeClient.liveValue.deleteSession(codex(fixture), "t1") }
            assertTrue(error.isUnsupported)
            assertTrue(fixture.httpRequests.isEmpty())
        } finally {
            fixture.close()
        }
    }

    @Test
    fun pairingKeepsTheOtherListedAddressesAsFailover() = runTest {
        val fixture = WireFixture { request ->
            if (request.route == "POST /api/pair") {
                Reply.Json(200, """{"ok":true,"data":{"token":"issued-token","device":{"role":"full"}}}""")
            } else {
                Reply.status(404)
            }
        }
        try {
            val link = OpenCodePairingLink.decode("https://${fixture.host}/#pair=ab12cd34&fp=$fingerprint&alt=other.example")!!
            val paired = OpenCodeClient.liveValue.redeemPairing(link)
            assertEquals(listOf("https://other.example"), paired.alternateURLs)
            assertEquals(listOf("https://${fixture.host}", "https://other.example"), paired.pinnedURLs)
            assertEquals("https://${fixture.host}", paired.url)
            // The link's own descriptor lists every address it can redeem on.
            assertEquals(listOf("https://other.example"), link.server.alternateURLs)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun publicCloudflarePairingUsesSystemTrustAndStoresNoPin() = runTest {
        val fixture = WireFixture { request ->
            if (request.route == "POST /api/pair") {
                Reply.Json(200, """{"ok":true,"data":{"token":"issued-token","device":{"role":"full"}}}""")
            } else {
                Reply.status(404)
            }
        }
        try {
            val link = OpenCodePairingLink.decode("https://${fixture.host}/#pair=ab12cd34&cf=${fixture.host}")!!
            assertEquals(listOf(fixture.url), link.publicOrigins)
            assertTrue(link.pinnedOrigins.isEmpty())
            val paired = OpenCodeClient.liveValue.redeemPairing(link)
            assertNull(paired.certificateFingerprint)
            assertTrue(paired.pinnedURLs.isEmpty())
            assertEquals(fixture.url, paired.url)
            assertEquals("issued-token", paired.password)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun certificatePinScopeNeverExtendsToAPublicOrigin() {
        val legacy = OpenCodeServer(
            url = "https://192.168.1.20:7443",
            username = "opencode",
            password = "",
            alternateURLs = listOf("https://box.tailnet.example:7443"),
            protocol = OpenCodeProtocol.CodexPlus,
            certificateFingerprint = fingerprint,
        )
        // Saved entries from older LAN-only links have no pinnedURLs yet; the pin still applies.
        assertEquals(fingerprint, legacy.certificatePinFor("https://192.168.1.20:7443"))
        assertEquals(fingerprint, legacy.certificatePinFor("https://box.tailnet.example:7443"))

        val scoped = legacy.copy(
            alternateURLs = legacy.alternateURLs + "https://relay.example",
            pinnedURLs = listOf("https://192.168.1.20:7443", "https://box.tailnet.example:7443"),
        )
        assertEquals(fingerprint, scoped.certificatePinFor("https://192.168.1.20:7443"))
        assertEquals(fingerprint, scoped.certificatePinFor("https://box.tailnet.example:7443"))
        assertNull(scoped.certificatePinFor("https://relay.example"))
    }

    @Test
    fun messageProjectsOnlyTheRequestedItem() = runTest {
        val body = """
            {"ok":true,"data":{"threadId":"t1","cwd":"/work/app","turns":[
              {"turnId":"turn-1","items":[
                {"id":"u1","type":"userMessage","text":"First"},
                {"id":"a1","type":"agentMessage","text":"Answer one"}
              ]},
              {"turnId":"turn-2","items":[{"id":"u2","type":"userMessage","text":"Second"}]}
            ]}}
        """.trimIndent()
        val fixture = WireFixture { Reply.Json(200, body) }
        try {
            val client = OpenCodeClient.liveValue
            val items = client.message(codex(fixture), "t1", "a1")
            assertEquals(listOf("a1"), items.map(OpenCodeTranscriptItem::id))
            assertEquals("Answer one", (items.single() as OpenCodeTranscriptItem.AssistantMarkdown).text)
            val absent = expectClientError { client.message(codex(fixture), "t1", "missing") }
            assertEquals(404, absent.statusCode)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun queueDeliveryAddsToTheDesktopQueue() = runTest {
        var added = false
        // Desktop trims queued text before storing it; the confirmation must still match.
        fun items() = """[{"id":"q-old","text":"Old","editable":true}${if (added) """,{"id":"q-new","text":"Later","editable":true}""" else ""}]"""
        val fixture = WireFixture { request ->
            when (request.route) {
                "GET /api/threads/t1" ->
                    Reply.Json(200, """{"ok":true,"data":{"threadId":"t1","cwd":"/work/app","turns":[]}}""")
                "GET /api/threads/t1/queue" -> Reply.Json(200, """{"ok":true,"data":{"items":${items()}}}""")
                "POST /api/threads/t1/queue" -> {
                    added = true
                    Reply.Json(200, """{"ok":true,"data":{"items":${items()}}}""")
                }
                else -> Reply.status(404)
            }
        }
        try {
            OpenCodeClient.liveValue.sendPrompt(
                codex(fixture), "t1", "  Later \n", emptyList(), emptyList(), "m1", OpenCodeDelivery.Queue,
            )
            val sent = fixture.httpRequests.last()
            assertEquals("POST /api/threads/t1/queue", sent.route)
            assertEquals("add", sent.json().getValue("action").toString().trim('"'))
            assertTrue(sent.bodyText, sent.bodyText.contains("Later"))
            assertEquals(
                listOf("GET /api/threads/t1/queue", "GET /api/threads/t1", "POST /api/threads/t1/queue"),
                fixture.httpRequests.map { it.route },
            )
        } finally {
            fixture.close()
        }
    }

    @Test
    fun deliveredPromptReportsTheUserItemTheDesktopRecorded() = runTest {
        var added = false
        val fixture = WireFixture { request ->
            when (request.route) {
                "POST /api/threads/t1/messages" -> {
                    added = true
                    Reply.Json(200, """{"ok":true,"data":{"kind":"start","result":{}}}""")
                }
                "GET /api/threads/t1" ->
                    Reply.Json(
                        200,
                        """
                        {"ok":true,"data":{"threadId":"t1","cwd":"/work/app","turns":[
                          {"turnId":"turn-1","items":[
                            {"id":"u-old","type":"userMessage","text":"Old prompt"},
                            {"id":"a-old","type":"agentMessage","text":"Old answer"},
                            ${if (added) """{"id":"u-new","type":"userMessage","text":"Hello"},""" else ""}
                            {"id":"u-other","type":"userMessage","text":"Hello"}
                          ]}
                        ]}}
                        """.trimIndent(),
                    )
                else -> Reply.status(404)
            }
        }
        try {
            val server = codex(fixture)
            val id = OpenCodeClient.liveValue.sendDeliveredPrompt(server, "t1", "Hello", OpenCodeDelivery.Steer)
            // HTTP 200 is delivery: the desktop's own item id is not known yet, so the send reports
            // a local id and does not poll for the echo.
            assertTrue("expected a generated local id, got $id", id.startsWith("codexpp-"))
            assertEquals(
                listOf("GET /api/threads/t1", "POST /api/threads/t1/messages"),
                fixture.httpRequests.map { it.route },
            )
            // When the echo does appear, it is renamed to the id the send reported.
            val items = OpenCodeClient.liveValue.transcript(server, "t1", 50)
            assertEquals(
                listOf("u-old", id, "u-other"),
                items.filterIsInstance<OpenCodeTranscriptItem.UserText>().map { it.id },
            )
        } finally {
            fixture.close()
        }
    }

    @Test
    fun aSentPromptIsProjectedUnderThePhonesOwnMessageId() = runTest {
        var added = false
        val fixture = WireFixture { request ->
            when (request.route) {
                "POST /api/threads/t1/messages" -> {
                    added = true
                    Reply.Json(200, """{"ok":true,"data":{"kind":"start","result":{}}}""")
                }
                "GET /api/threads/t1" ->
                    Reply.Json(
                        200,
                        """
                        {"ok":true,"data":{"threadId":"t1","cwd":"/work/app","turns":[
                          {"turnId":"turn-1","items":[
                            {"id":"u-old","type":"userMessage","text":"Old prompt"},
                            {"id":"a-old","type":"agentMessage","text":"Old answer"},
                            ${if (added) """{"id":"u-new","type":"userMessage","text":"Hello"},""" else ""}
                            {"id":"u-other","type":"userMessage","text":"Hello"}
                          ]}
                        ]}}
                        """.trimIndent(),
                    )
                else -> Reply.status(404)
            }
        }
        try {
            val server = codex(fixture)
            OpenCodeClient.liveValue.sendPrompt(server, "t1", "Hello", emptyList(), emptyList(), "phone-1", OpenCodeDelivery.Steer)
            // The desktop's own item id is projected as the phone's message id, so the optimistic
            // bubble and its echo carry one id and the send renders once.
            val items = OpenCodeClient.liveValue.transcript(server, "t1", 50)
            assertEquals(
                listOf("u-old", "phone-1", "u-other"),
                items.filterIsInstance<OpenCodeTranscriptItem.UserText>().map { it.id },
            )
            // An echo lookup by the phone's id finds the desktop item too.
            val echoed = OpenCodeClient.liveValue.message(server, "t1", "phone-1")
            assertEquals(listOf("phone-1"), echoed.filterIsInstance<OpenCodeTranscriptItem.UserText>().map { it.id })
            // The desktop's id no longer names the item once aliased.
            val byDesktopID = runCatching { OpenCodeClient.liveValue.message(server, "t1", "u-new") }
            assertTrue(byDesktopID.isFailure)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun anInterruptedPostConfirmedByANewUserItemIsNotResent() = runTest {
        var added = false
        val fixture = WireFixture { request ->
            when (request.route) {
                "GET /api/threads/t1" ->
                    Reply.Json(
                        200,
                        """{"ok":true,"data":{"threadId":"t1","cwd":"/work/app","turns":[{"turnId":"turn-1","items":[
                          {"id":"u-old","type":"userMessage","text":"Hello"}${if (added) """,{"id":"u-new","type":"userMessage","text":"Hello"}""" else ""}
                        ]}]}}""",
                    )
                "POST /api/threads/t1/messages" -> {
                    added = true
                    Reply.Failure(UrlErrorCode.NETWORK_CONNECTION_LOST)
                }
                else -> Reply.status(404)
            }
        }
        try {
            OpenCodeClient.liveValue.sendPrompt(
                codex(fixture), "t1", "Hello", emptyList(), emptyList(), "m1", OpenCodeDelivery.Steer,
            )
            assertEquals(
                "The earlier identical prompt does not hide the newly recorded one",
                listOf("GET /api/threads/t1", "POST /api/threads/t1/messages", "GET /api/threads/t1"),
                fixture.httpRequests.map { it.route },
            )
        } finally {
            fixture.close()
        }
    }

    @Test
    fun anAmbiguousPromptPostThatCannotBeConfirmedFailsClosed() = runTest {
        val fixture = WireFixture { request ->
            when (request.route) {
                "GET /api/threads/t1" ->
                    Reply.Json(200, """{"ok":true,"data":{"threadId":"t1","cwd":"/work/app","turns":[{"turnId":"turn-1","items":[{"id":"u-old","type":"userMessage","text":"Hello"}]}]}}""")
                "POST /api/threads/t1/messages" -> Reply.Failure(UrlErrorCode.TIMED_OUT)
                else -> Reply.status(404)
            }
        }
        try {
            val error = expectClientError {
                OpenCodeClient.liveValue.sendPrompt(
                    codex(fixture), "t1", "Hello", emptyList(), emptyList(), "m1", OpenCodeDelivery.Steer,
                )
            }
            assertEquals(409, error.statusCode)
            assertFalse(error.mayHaveReachedServer)
            assertTrue(error.message.contains("not sent again"))
            val routes = fixture.httpRequests.map { it.route }
            assertEquals(listOf("GET /api/threads/t1", "POST /api/threads/t1/messages"), routes.take(2))
            assertEquals(22, routes.count { it == "GET /api/threads/t1" }) // one snapshot + 21 read-back polls
        } finally {
            fixture.close()
        }
    }

    @Test
    fun anAmbiguousPostWhoseReadBackFailsAlsoFailsClosed() = runTest {
        var reads = 0
        val fixture = WireFixture { request ->
            when (request.route) {
                "GET /api/threads/t1" -> {
                    reads += 1
                    if (reads == 1) {
                        Reply.Json(200, """{"ok":true,"data":{"threadId":"t1","cwd":"/work/app","turns":[]}}""")
                    } else {
                        Reply.Failure(UrlErrorCode.NETWORK_CONNECTION_LOST)
                    }
                }
                "POST /api/threads/t1/messages" -> Reply.Failure(UrlErrorCode.NETWORK_CONNECTION_LOST)
                else -> Reply.status(404)
            }
        }
        try {
            val error = expectClientError {
                OpenCodeClient.liveValue.sendDeliveredPrompt(codex(fixture), "t1", "Hello", OpenCodeDelivery.Steer)
            }
            assertEquals(409, error.statusCode)
            assertEquals(1, fixture.httpRequests.count { it.route == "POST /api/threads/t1/messages" })
        } finally {
            fixture.close()
        }
    }

    @Test
    fun anInterruptedQueueAddConfirmedByTheQueueIsNotResent() = runTest {
        var added = false
        fun items() = if (added) """[{"id":"q-new","text":"Later","editable":true}]""" else "[]"
        val fixture = WireFixture { request ->
            when (request.route) {
                "GET /api/threads/t1" ->
                    Reply.Json(200, """{"ok":true,"data":{"threadId":"t1","cwd":"/work/app","turns":[]}}""")
                "GET /api/threads/t1/queue" -> Reply.Json(200, """{"ok":true,"data":{"items":${items()}}}""")
                "POST /api/threads/t1/queue" -> {
                    added = true
                    Reply.Failure(UrlErrorCode.NETWORK_CONNECTION_LOST)
                }
                else -> Reply.status(404)
            }
        }
        try {
            val id = OpenCodeClient.liveValue.sendDeliveredPrompt(codex(fixture), "t1", "Later", OpenCodeDelivery.Queue)
            assertEquals("q-new", id)
            assertEquals(
                listOf(
                    "GET /api/threads/t1/queue",
                    "GET /api/threads/t1",
                    "POST /api/threads/t1/queue",
                    "GET /api/threads/t1/queue",
                ),
                fixture.httpRequests.map { it.route },
            )
        } finally {
            fixture.close()
        }
    }

    @Test
    fun anAmbiguousQueueAddThatCannotBeConfirmedFailsClosed() = runTest {
        val fixture = WireFixture { request ->
            when (request.route) {
                "GET /api/threads/t1" ->
                    Reply.Json(200, """{"ok":true,"data":{"threadId":"t1","cwd":"/work/app","turns":[]}}""")
                "GET /api/threads/t1/queue" -> Reply.Json(200, """{"ok":true,"data":{"items":[]}}""")
                "POST /api/threads/t1/queue" -> Reply.Failure(UrlErrorCode.TIMED_OUT)
                else -> Reply.status(404)
            }
        }
        try {
            val error = expectClientError {
                OpenCodeClient.liveValue.sendDeliveredPrompt(codex(fixture), "t1", "Later", OpenCodeDelivery.Queue)
            }
            assertEquals(409, error.statusCode)
            assertEquals(
                listOf(
                    "GET /api/threads/t1/queue",
                    "GET /api/threads/t1",
                    "POST /api/threads/t1/queue",
                    "GET /api/threads/t1/queue",
                ),
                fixture.httpRequests.map { it.route },
            )
        } finally {
            fixture.close()
        }
    }

    @Test
    fun queuedDeliveredPromptUsesTheQueueAndReportsTheQueuedItem() = runTest {
        var added = false
        val fixture = WireFixture { request ->
            when (request.route) {
                "GET /api/threads/t1" ->
                    Reply.Json(200, """{"ok":true,"data":{"threadId":"t1","cwd":"/work/app","turns":[]}}""")
                "GET /api/threads/t1/queue" ->
                    Reply.Json(
                        200,
                        if (added) {
                            """{"ok":true,"data":{"items":[{"id":"q-old","text":"Old","editable":true},{"id":"q-new","text":"Later","editable":true}]}}"""
                        } else {
                            """{"ok":true,"data":{"items":[{"id":"q-old","text":"Old","editable":true}]}}"""
                        },
                    )
                "POST /api/threads/t1/queue" -> {
                    added = true
                    Reply.Json(
                        200,
                        """{"ok":true,"data":{"items":[{"id":"q-old","text":"Old","editable":true},{"id":"q-new","text":"Later","editable":true}]}}""",
                    )
                }
                else -> Reply.status(404)
            }
        }
        try {
            val id = OpenCodeClient.liveValue.sendDeliveredPrompt(
                codex(fixture), "t1", "Later", OpenCodeDelivery.Queue,
            )
            assertEquals("q-new", id)
            assertEquals(
                listOf("GET /api/threads/t1/queue", "GET /api/threads/t1", "POST /api/threads/t1/queue"),
                fixture.httpRequests.map { it.route },
            )
            val sent = fixture.httpRequests.last()
            assertEquals("POST /api/threads/t1/queue", sent.route)
            assertEquals("add", sent.json().getValue("action").toString().trim('"'))
            assertEquals("Later", sent.json().getValue("text").toString().trim('"'))
        } finally {
            fixture.close()
        }
    }

    @Test
    fun aQueuedDeliveredPromptAcceptedWith200ReportsAPhoneIdWithoutResubmitting() = runTest {
        val fixture = WireFixture { request ->
            when (request.route) {
                "GET /api/threads/t1" ->
                    Reply.Json(200, """{"ok":true,"data":{"threadId":"t1","cwd":"/work/app","turns":[]}}""")
                "POST /api/threads/t1/queue" ->
                    Reply.Json(200, """{"ok":true,"data":{"items":[]}}""")
                "GET /api/threads/t1/queue" ->
                    Reply.Json(200, """{"ok":true,"data":{"items":[]}}""")
                else -> Reply.status(404)
            }
        }
        try {
            val id = OpenCodeClient.liveValue.sendDeliveredPrompt(
                codex(fixture), "t1", "Later", OpenCodeDelivery.Queue,
            )
            assertTrue(id, id.startsWith("codexpp-"))
            assertEquals(
                listOf(
                    "GET /api/threads/t1/queue",
                    "GET /api/threads/t1",
                    "POST /api/threads/t1/queue",
                    "GET /api/threads/t1/queue",
                ),
                fixture.httpRequests.map { it.route },
            )
        } finally {
            fixture.close()
        }
    }

    @Test
    fun anIdenticalOldQueueRowIsNotAliasedToAnAcceptedAdd() = runTest {
        val queueWithOldPrompt = """{"ok":true,"data":{"items":[{"id":"q-old","text":"Later","editable":true}]}}"""
        val fixture = WireFixture { request ->
            when (request.route) {
                "GET /api/threads/t1" ->
                    Reply.Json(
                        200,
                        """{"ok":true,"data":{"threadId":"t1","cwd":"/work/app","turns":[{"turnId":"turn-1","items":[{"id":"u-old","type":"userMessage","text":"Old"}]}]}}""",
                    )
                "GET /api/threads/t1/queue" -> Reply.Json(200, queueWithOldPrompt)
                "POST /api/threads/t1/queue" -> Reply.Json(200, queueWithOldPrompt)
                else -> Reply.status(404)
            }
        }
        try {
            val server = codex(fixture)
            val id = OpenCodeClient.liveValue.sendDeliveredPrompt(
                server, "t1", "Later", OpenCodeDelivery.Queue,
            )
            assertTrue(id, id.startsWith("codexpp-"))
            val pending = OpenCodeClient.liveValue.pendingInputs(server, "t1")
            assertEquals(listOf("q-old"), pending.map { it.id })
            assertEquals(
                listOf(
                    "GET /api/threads/t1/queue",
                    "GET /api/threads/t1",
                    "POST /api/threads/t1/queue",
                    "GET /api/threads/t1/queue",
                    "GET /api/threads/t1/queue",
                ),
                fixture.httpRequests.map { it.route },
            )
        } finally {
            fixture.close()
        }
    }

    @Test
    fun aChangedPollFailurePropagatesAndAResubscriptionRetriesFromTheUncommittedCursor() = runTest {
        val threadReads = mutableListOf<String?>()
        fun page(text: String, updatedAt: String) =
            """{"ok":true,"data":{"nextCursor":null,"threads":[
              {"id":"t1","title":"Thread","preview":"$text","cwd":"/work/app","model":"openai/gpt-5","updatedAt":"$updatedAt","archived":false,"status":"active"}
            ]}}"""
        val fixture = WireFixture { request ->
            when (request.route) {
                "GET /api/changes" -> when (request.queryValue("since")) {
                    null -> Reply.Json(200, """{"ok":true,"data":{"cursor":"c1","changed":true}}""")
                    "c1" -> Reply.Json(200, """{"ok":true,"data":{"cursor":"c2","changed":true}}""")
                    else -> throw AssertionError("The failed page read committed a cursor too early: ${request.query}")
                }
                "GET /api/threads" -> {
                    if (request.queryValue("archived") == "true") {
                        Reply.Json(200, """{"ok":true,"data":{"nextCursor":null,"threads":[]}}""")
                    } else {
                        threadReads += request.queryValue("since")
                        when (threadReads.size) {
                            1 -> Reply.Json(200, page("old", "2026-12-20T10:00:00Z"))
                            2 -> Reply.Json(500, """{"ok":false,"error":"temporary"}""")
                            else -> Reply.Json(200, page("new", "2026-12-20T10:01:00Z"))
                        }
                    }
                }
                else -> Reply.status(404)
            }
        }
        try {
            val events = mutableListOf<OpenCodeServerEvent>()
            val failures = mutableListOf<OpenCodeClientError>()
            while (events.size < 3) {
                try {
                    OpenCodeClient.liveValue.events(codex(fixture))
                        .take(3 - events.size)
                        .toList(events)
                } catch (error: OpenCodeClientError) {
                    failures += error
                }
            }
            assertEquals(listOf(500), failures.map { it.statusCode })
            assertEquals(
                listOf(
                    OpenCodeServerEvent.Connected,
                    OpenCodeServerEvent.Connected,
                    OpenCodeServerEvent.AttentionChanged(null),
                ),
                events,
            )
            val polls = fixture.httpRequests.filter { it.route == "GET /api/changes" }
            assertEquals(listOf(null, "c1", null, "c1"), polls.map { it.queryValue("since") })
        } finally {
            fixture.close()
        }
    }

    @Test
    fun aViewOnlyPairingCannotSendADeliveredPrompt() = runTest {
        val fixture = WireFixture { Reply.status(500) }
        try {
            val error = expectClientError {
                OpenCodeClient.liveValue.sendDeliveredPrompt(
                    codex(fixture, role = "view"), "t1", "Hello", OpenCodeDelivery.Steer,
                )
            }
            assertEquals(403, error.statusCode)
            assertTrue(fixture.httpRequests.isEmpty())
        } finally {
            fixture.close()
        }
    }

    @Test
    fun turnHistoryHistoryWinsOverTurns() = runTest {
        val body = """
            {"ok":true,"data":{"threadId":"t1","cwd":"/work/app","runtime":{"type":"active"},"turnHistory":{"history":[
              {"turnId":"h1","items":[{"id":"a1","type":"agentMessage","text":"From history"}]}
            ]},"turns":[{"turnId":"ignored","items":[{"id":"x1","type":"agentMessage","text":"Old shape"}]}]}}
        """.trimIndent()
        val fixture = WireFixture { Reply.Json(200, body) }
        try {
            val items = OpenCodeClient.liveValue.transcript(codex(fixture), "t1", 50)
            assertEquals(listOf("a1"), items.map(OpenCodeTranscriptItem::id))
            assertEquals("From history", (items.single() as OpenCodeTranscriptItem.AssistantMarkdown).text)
            assertTrue(OpenCodeClient.liveValue.isSessionActive(codex(fixture), "t1"))
        } finally {
            fixture.close()
        }
    }

    @Test
    fun codexApprovalsProjectOnlySupportedTypesWithThreadScopedIDs() = runTest {
        val fixture = WireFixture {
            Reply.Json(
                200,
                """
                {"ok":true,"data":{"threadId":"t1","cwd":"/work/app","turns":[],"requests":[
                  {"id":0,"method":"item/commandExecution/requestApproval","params":{"command":["git","push"]}},
                  {"id":"r-2","method":"item/fileChange/requestApproval","params":{"reason":"Update docs"}},
                  {"id":3,"method":"item/tool/requestUserInput","params":{}},
                  {"id":4,"method":"item/permissions/requestApproval","params":{}}
                ]}}
                """.trimIndent(),
            )
        }
        try {
            val pending = OpenCodeClient.liveValue.familyPendingRequests(
                codex(fixture), listOf("t1"), "/work/app",
            )
            assertEquals(2, pending.permissions.size)
            assertTrue(pending.permissions[0].id.startsWith("codexpp:t1:MA."))
            assertTrue(pending.permissions[1].id.startsWith("codexpp:t1:ci0y."))
            assertEquals(2, pending.permissions.map { it.id }.toSet().size)
            assertEquals(listOf("t1", "t1"), pending.permissions.map { it.sessionID })
            assertEquals(listOf("shell", "edit"), pending.permissions.map { it.action })
            assertEquals(listOf("git push"), pending.permissions[0].resources)
            assertEquals(listOf("Update docs"), pending.permissions[1].resources)
            assertNull(pending.permissions.first().save)
            assertTrue(pending.forms.isEmpty())
            assertEquals(listOf("GET /api/threads/t1"), fixture.httpRequests.map { it.route })
        } finally {
            fixture.close()
        }
    }

    @Test
    fun codexApprovalDecisionsAreRecheckedAndUseDesktopDecisionValues() = runTest {
        val fixture = WireFixture { request ->
            when (request.route) {
                "GET /api/threads/t1" -> Reply.Json(
                    200,
                    """
                    {"ok":true,"data":{"threadId":"t1","turns":[],"requests":[
                      {"id":0,"method":"item/commandExecution/requestApproval","params":{"command":"git push"}},
                      {"id":"r-2","method":"item/fileChange/requestApproval","params":{"reason":"Update docs"}}
                    ]}}
                    """.trimIndent(),
                )
                "POST /api/threads/t1/requests/0",
                "POST /api/threads/t1/requests/r-2",
                -> Reply.Json(200, """{"ok":true,"data":{}}""")
                else -> Reply.status(404)
            }
        }
        try {
            val client = OpenCodeClient.liveValue
            val pending = client.familyPendingRequests(codex(fixture), listOf("t1"), "/work/app").permissions
            client.replyPermission(codex(fixture), "t1", pending[0].id, OpenCodePermissionReply.Once, null)
            client.replyPermission(codex(fixture), "t1", pending[1].id, OpenCodePermissionReply.Reject, "  ")
            assertEquals(
                listOf(
                    "GET /api/threads/t1",
                    "GET /api/threads/t1", "POST /api/threads/t1/requests/0",
                    "GET /api/threads/t1", "POST /api/threads/t1/requests/r-2",
                ),
                fixture.httpRequests.map { it.route },
            )
            assertEquals("accept", fixture.httpRequests[2].json().getValue("decision").toString().trim('"'))
            assertEquals("decline", fixture.httpRequests[4].json().getValue("decision").toString().trim('"'))
        } finally {
            fixture.close()
        }
    }

    @Test
    fun anApprovalReusingAnIDForDifferentContentCannotBeAnsweredFromTheStaleCard() = runTest {
        var reads = 0
        val fixture = WireFixture { request ->
            if (request.route == "GET /api/threads/t1") {
                reads += 1
                val command = if (reads == 1) "git status" else "git push --force"
                Reply.Json(
                    200,
                    """{"ok":true,"data":{"threadId":"t1","turns":[],"requests":[
                      {"id":0,"method":"item/commandExecution/requestApproval","params":{"command":"$command"}}
                    ]}}""",
                )
            } else {
                Reply.status(404)
            }
        }
        try {
            val client = OpenCodeClient.liveValue
            val shown = client.familyPendingRequests(codex(fixture), listOf("t1"), "/work/app").permissions.single()
            assertEquals(listOf("git status"), shown.resources)
            val changed = expectClientError {
                client.replyPermission(codex(fixture), "t1", shown.id, OpenCodePermissionReply.Once, null)
            }
            assertEquals(409, changed.statusCode)
            assertEquals(listOf("GET /api/threads/t1", "GET /api/threads/t1"), fixture.httpRequests.map { it.route })
        } finally {
            fixture.close()
        }
    }

    @Test
    fun aBareLegacyApprovalIDIsNotTrusted() = runTest {
        val fixture = WireFixture { Reply.status(500) }
        try {
            val error = expectClientError {
                OpenCodeClient.liveValue.replyPermission(
                    codex(fixture), "t1", "codexpp:t1:0", OpenCodePermissionReply.Once, null,
                )
            }
            assertEquals(404, error.statusCode)
            assertTrue(fixture.httpRequests.isEmpty())
        } finally {
            fixture.close()
        }
    }

    @Test
    fun unsupportedCodexRequestsAndNonFullRolesCannotApprove() = runTest {
        val fixture = WireFixture { request ->
            when (request.route) {
                "GET /api/threads/t1" -> Reply.Json(
                    200,
                    """{"ok":true,"data":{"threadId":"t1","turns":[],"requests":[
                      {"id":3,"method":"item/tool/requestUserInput","params":{}}
                    ]}}""",
                )
                else -> Reply.status(500)
            }
        }
        try {
            val client = OpenCodeClient.liveValue
            val pending = client.familyPendingRequests(codex(fixture), listOf("t1"), "/work/app")
            assertTrue(pending.permissions.isEmpty())
            assertTrue(pending.forms.isEmpty())
            assertEquals(listOf("GET /api/threads/t1"), fixture.httpRequests.map { it.route })
            val question = expectClientError {
                client.replyPermission(codex(fixture), "t1", "codexpp:t1:3", OpenCodePermissionReply.Once, null)
            }
            assertEquals(404, question.statusCode)
            assertEquals(listOf("GET /api/threads/t1"), fixture.httpRequests.map { it.route })

            assertTrue(client.familyPendingRequests(codex(fixture, role = "view"), listOf("t1"), "/work/app").permissions.isEmpty())
            assertEquals(1, fixture.httpRequests.size)
            val denied = expectClientError {
                client.replyPermission(codex(fixture, role = "message"), "t1", "codexpp:t1:3", OpenCodePermissionReply.Once, null)
            }
            assertEquals(403, denied.statusCode)
            val unsupported = runCatching {
                client.replyForm(codex(fixture), "t1", "form-1", mapOf("q" to OpenCodeFormValue.Str("yes")))
            }.exceptionOrNull() as OpenCodeClientError
            assertTrue(unsupported.isUnsupported)
            assertEquals(1, fixture.httpRequests.size)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun stockOnlyStockReadsStayInertAndUploadsFailWithoutNetwork() = runTest {
        val fixture = WireFixture { request ->
            if (request.route == "GET /api/threads/t1/queue") Reply.Json(200, """{"ok":true,"data":{"items":[]}}""")
            else Reply.status(500)
        }
        try {
            val server = codex(fixture)
            val client = OpenCodeClient.liveValue
            assertNull(client.assistantReply(server, "t1", "m1"))
            assertNull(client.runReply(server, "t1", "m1"))
            assertEquals(ai.opencode.server.model.OpenCodeRunMessagesPage(emptyList(), null), client.runMessages(server, "t1", null))
            assertTrue(client.findMentionPaths(server, "/work/app", "Main", 10).isEmpty())
            assertTrue(client.findFiles(server, "/work/app", "Main", 10).isEmpty())
            assertTrue(client.mentionSessions(server, "First", 10).isEmpty())
            // Codex++ pending inputs read the desktop queue route, never the stock inbox route.
            assertTrue(client.pendingInputs(server, "t1").isEmpty())
            // Leaving a row queued is already its state, so no mutation request is made.
            client.setPendingInputDelivery(server, "t1", "m1", OpenCodeDelivery.Queue)
            assertEquals(listOf("GET /api/threads/t1/queue"), fixture.httpRequests.map { it.route })
            val upload = runCatching {
                client.uploadFile(server, "/work/app", File("missing.bin"), "missing.bin").toList()
            }.exceptionOrNull()
            assertTrue(upload is OpenCodeClientError)
            assertTrue((upload as OpenCodeClientError).isUnsupported)
            assertEquals(listOf("GET /api/threads/t1/queue"), fixture.httpRequests.map { it.route })
        } finally {
            fixture.close()
        }
    }

    private fun threadList(status: String, id: String = "t1") =
        """{"ok":true,"data":{"threads":[{"id":"$id","title":"Work","preview":"","cwd":"/work/app","model":"openai/gpt-5","updatedAt":"2026-12-20T10:00:00Z","archived":false,"status":"$status"}]}}"""

    @Test
    fun waitForIdlePollsTheThreadListInsteadOfTheThreadView() = runTest {
        var polls = 0
        val fixture = WireFixture { request ->
            if (request.route == "GET /api/threads") {
                polls += 1
                Reply.Json(200, threadList(if (polls <= 2) "active" else "idle"))
            } else {
                Reply.status(404)
            }
        }
        try {
            OpenCodeClient.liveValue.waitForIdle(codex(fixture), "t1")
            // Two active answers, then an idle one once the run was seen active.
            assertEquals(3, polls)
            assertTrue(fixture.httpRequests.all { it.route == "GET /api/threads" })
            assertTrue(fixture.httpRequests.none { it.route == "GET /api/threads/t1" })
            assertTrue(fixture.httpRequests.all { it.queryValue("archived") == "false" })
        } finally {
            fixture.close()
        }
    }

    @Test
    fun waitForIdleFallsBackToTheThreadViewWhenTheThreadIsNotInTheList() = runTest {
        var views = 0
        val fixture = WireFixture { request ->
            when (request.route) {
                "GET /api/threads" -> Reply.Json(200, """{"ok":true,"data":{"threads":[]}}""")
                "GET /api/threads/t1" -> {
                    views += 1
                    Reply.Json(
                        200,
                        """{"ok":true,"data":{"threadId":"t1","cwd":"/work/app","runtime":"${if (views <= 1) "active" else "idle"}","turns":[]}}""",
                    )
                }
                else -> Reply.status(404)
            }
        }
        try {
            OpenCodeClient.liveValue.waitForIdle(codex(fixture), "t1")
            assertEquals(2, views)
            assertEquals(
                listOf("GET /api/threads", "GET /api/threads/t1", "GET /api/threads", "GET /api/threads/t1"),
                fixture.httpRequests.map { it.route },
            )
        } finally {
            fixture.close()
        }
    }

    @Test
    fun waitForIdleReasksAfterAPollCutOffMidResponse() = runTest {
        var polls = 0
        val fixture = WireFixture { request ->
            if (request.route == "GET /api/threads") {
                polls += 1
                if (polls == 1) Reply.Failure(UrlErrorCode.NETWORK_CONNECTION_LOST) else Reply.Json(200, threadList("idle"))
            } else {
                Reply.status(404)
            }
        }
        try {
            OpenCodeClient.liveValue.waitForIdle(codex(fixture), "t1")
            // One cut-off poll, then the three consecutive idle answers that end the wait.
            assertEquals(4, polls)
            assertEquals(4, fixture.httpRequests.size)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun waitForIdleGivesUpAfterRepeatedCutOffPolls() = runTest {
        val fixture = WireFixture { request ->
            if (request.route == "GET /api/threads") Reply.Failure(UrlErrorCode.NETWORK_CONNECTION_LOST) else Reply.status(404)
        }
        try {
            val error = expectClientError { OpenCodeClient.liveValue.waitForIdle(codex(fixture), "t1") }
            assertEquals(TransportFailure.Interrupted, error.transport)
            assertEquals(3, fixture.httpRequests.count { it.route == "GET /api/threads" })
        } finally {
            fixture.close()
        }
    }

    @Test
    fun concurrentIdleWaitsForOneThreadShareASinglePoller() = runTest {
        var polls = 0
        val fixture = WireFixture { request ->
            if (request.route == "GET /api/threads") {
                polls += 1
                // Active for the first waiter's three polls; idle from then on.
                Reply.Json(200, threadList(if (polls <= 3) "active" else "idle"))
            } else {
                Reply.status(404)
            }
        }
        try {
            val first = async { OpenCodeClient.liveValue.waitForIdle(codex(fixture), "t1") }
            val second = async { OpenCodeClient.liveValue.waitForIdle(codex(fixture), "t1") }
            first.await()
            second.await()
            // The first waiter polls three active answers then one idle; the second waits on
            // the shared poller and only confirms idle itself (three polls).
            assertEquals(7, polls)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun concurrentReadsOfOneThreadShareASingleThreadViewRequest() = runTest {
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val body = """{"ok":true,"data":{"threadId":"t1","title":"Work","cwd":"/work/app","runtime":"active","turns":[]}}"""
        val fixture = WireFixture { request ->
            if (request.route == "GET /api/threads/t1") {
                entered.complete(Unit)
                release.await(5, TimeUnit.SECONDS)
                Reply.Json(200, body)
            } else {
                Reply.status(404)
            }
        }
        try {
            val client = OpenCodeClient.liveValue
            val server = codex(fixture)
            // A refresh reads the session and the transcript side by side.
            val session = async { client.getSession(server, "t1") }
            entered.await()
            val transcript = async { client.transcript(server, "t1", 10) }
            yield()
            release.countDown()
            session.await()
            transcript.await()
            assertEquals(1, fixture.httpRequests.count { it.route == "GET /api/threads/t1" })
        } finally {
            release.countDown()
            fixture.close()
        }
    }

    @Test
    fun aCompletedThreadViewReadIsNotReusedByTheNextCaller() = runTest {
        var reads = 0
        val fixture = WireFixture { request ->
            if (request.route == "GET /api/threads/t1") {
                reads += 1
                Reply.Json(
                    200,
                    """{"ok":true,"data":{"threadId":"t1","cwd":"/work/app","runtime":"idle","turns":[]}}""",
                )
            } else {
                Reply.status(404)
            }
        }
        try {
            val client = OpenCodeClient.liveValue
            val server = codex(fixture)
            client.getSession(server, "t1")
            client.transcript(server, "t1", 10)
            assertEquals(2, reads)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun homeAttentionFlagsOnlyHotCodexThreadsWithAnswerableApprovals() = runTest {
        val fixture = WireFixture { request ->
            when (request.route) {
                "GET /api/threads/waiting" -> Reply.Json(
                    200,
                    """{"ok":true,"data":{"threadId":"waiting","cwd":"/work/app","turns":[],"requests":[
                      {"id":0,"method":"item/commandExecution/requestApproval","params":{"command":["git","push"]}}
                    ]}}""",
                )
                "GET /api/threads/question" -> Reply.Json(
                    200,
                    """{"ok":true,"data":{"threadId":"question","cwd":"/work/app","turns":[],"requests":[
                      {"id":3,"method":"item/tool/requestUserInput","params":{}}
                    ]}}""",
                )
                "GET /api/threads/idle" -> Reply.Json(
                    200,
                    """{"ok":true,"data":{"threadId":"idle","cwd":"/work/app","turns":[],"requests":[]}}""",
                )
                "GET /api/threads/cold" -> Reply.Json(
                    200,
                    """{"ok":true,"data":{"threadId":"cold","cwd":"/work/other","turns":[],"requests":[
                      {"id":0,"method":"item/commandExecution/requestApproval","params":{"command":["git","push"]}}
                    ]}}""",
                )
                else -> Reply.status(404)
            }
        }
        fun session(id: String, directory: String, updated: Long) = OpenCodeSession(
            id = id, serverTitle = id, projectID = "p", directory = directory,
            updatedAt = Instant.ofEpochSecond(updated),
        )
        try {
            val sessions = listOf(
                session("waiting", "/work/app", 3),
                session("question", "/work/app", 2),
                session("idle", "/work/app", 1),
                session("cold", "/work/other", 4),
            )
            val flagged = OpenCodeClient.liveValue.homeAttention(codex(fixture), sessions, listOf("/work/app"))
            assertEquals(setOf("waiting"), flagged)
            assertEquals(
                setOf("GET /api/threads/waiting", "GET /api/threads/question", "GET /api/threads/idle"),
                fixture.httpRequests.map { it.route }.toSet(),
            )
            assertEquals(3, fixture.httpRequests.size)
            // A view role cannot answer an approval, so it is never told one is pending.
            assertTrue(OpenCodeClient.liveValue.homeAttention(codex(fixture, role = "view"), sessions, listOf("/work/app")).isEmpty())
            assertEquals(3, fixture.httpRequests.size)
        } finally {
            fixture.close()
        }
    }
}
