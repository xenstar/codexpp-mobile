package ai.opencode.server

import ai.opencode.core.dependencies.DependencyValues
import ai.opencode.core.dependencies.asContextElement
import ai.opencode.core.log.AppLog
import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.server.codexpp.CodexPlusLiveTiming
import ai.opencode.server.codexpp.CodexPlusLiveWait
import ai.opencode.server.codexpp.CodexPlusThreadLive
import ai.opencode.server.codexpp.CodexPlusThreadSync
import ai.opencode.server.model.OpenCodeTranscriptItem
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** CPM-22: one persistent Codex++ thread socket with ack, heartbeat, resume and controls. */
class CodexPlusPersistentStreamTests {
    @get:Rule val isolation = TestIsolationRule()

    private lateinit var mock: MockWebServer

    @Before
    fun startServer() {
        mock = MockWebServer()
        mock.start()
    }

    @After
    fun stopServer() {
        mock.shutdown()
    }

    private fun codex(): OpenCodeServer = OpenCodeServer(
        url = mock.url("/").toString().removeSuffix("/"),
        username = "opencode",
        password = "device-token",
        protocol = OpenCodeProtocol.CodexPlus,
    )

    private fun json(body: String, status: Int = 200): MockResponse =
        MockResponse().setResponseCode(status).setBody(body)

    private fun cursorFor(seq: Int): String =
        "${10 + seq}." + seq.toString(16).padStart(2, '0').repeat(32)

    private fun viewFrame(
        text: String,
        prefix: String,
        seq: Int = 1,
        threadID: String = "t1",
        cursor: String? = cursorFor(seq),
    ): String {
        val cursorField = cursor?.let { ""","cursor":"$it"""" } ?: ""
        return """{"type":"view","seq":$seq,"prefix":"$prefix"$cursorField,"view":{"threadId":"$threadID","title":"Work","cwd":"/work/app","runtime":"active",
            "turns":[{"turnId":"turn-1","items":[{"id":"a1","type":"agentMessage","text":"$text"}]}]}}"""
    }

    private fun delta(
        prefix: String,
        seq: Int = 2,
        base: Int = seq - 1,
        keep: Int = 0,
        append: String? = null,
        cursor: String? = cursorFor(seq),
        threadID: String = "t1",
    ): String {
        val appendField = append?.let {
            ""","append":{"index":0,"text":"${it.replace("\"", "\\\"")}"}"""
        } ?: ""
        val cursorField = cursor?.let { ""","cursor":"$it"""" } ?: ""
        return """{"type":"delta","seq":$seq,"base":$base,"prefix":"$prefix"$cursorField,"keep":$keep,
            "meta":{"threadId":"$threadID","title":"Work","cwd":"/work/app","runtime":"active"},"turns":[]$appendField}"""
    }

    private fun plainView(text: String, prefix: String, threadID: String = "t1"): String =
        """{"ok":true,"data":{"threadId":"$threadID","title":"Work","cwd":"/work/app","runtime":"active","prefix":"$prefix",
            "turns":[{"turnId":"turn-1","items":[{"id":"a1","type":"agentMessage","text":"$text"}]}]}}"""

    private fun acceptedText(accepted: CodexPlusThreadSync.Accepted): String {
        val turns = accepted.data["turns"] as JsonArray
        val turn = turns[0] as JsonObject
        val items = turn["items"] as JsonArray
        val item = items[0] as JsonObject
        return (item["text"] as JsonPrimitive).content
    }

    private class SocketProbe {
        val opened = LinkedBlockingQueue<Boolean>()
        val received = LinkedBlockingQueue<String>()
        val closed = LinkedBlockingQueue<Boolean>()
        var onMessage: ((WebSocket, String) -> Unit)? = null

        fun listener(onOpenSend: (WebSocket) -> Unit): WebSocketListener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                onOpenSend(webSocket)
                opened.offer(true)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                received.offer(text)
                onMessage?.invoke(webSocket, text)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                closed.offer(true)
                webSocket.close(1000, null)
            }
        }
    }

    private fun upgrade(
        probe: SocketProbe = SocketProbe(),
        onOpenSend: (WebSocket) -> Unit,
    ): Pair<MockResponse, SocketProbe> =
        MockResponse().withWebSocketUpgrade(probe.listener(onOpenSend)) to probe

    private fun RecordedRequest.query(name: String): String? = requestUrl?.queryParameter(name)

    private fun assertStreamRequest(
        request: RecordedRequest,
        have: String?,
        resume: String?,
        lastSeq: String?,
    ) {
        assertEquals("GET", request.method)
        assertTrue(request.requestUrl!!.encodedPath.endsWith("/stream"))
        assertEquals("1", request.query("sync"))
        assertEquals(have, request.query("have"))
        assertEquals(resume, request.query("resume"))
        assertEquals(lastSeq, request.query("lastSeq"))
    }

    private suspend fun awaitUntil(timeoutMillis: Long = 5_000, condition: () -> Boolean) {
        withContext(Dispatchers.Default) {
            val deadline = System.nanoTime() + timeoutMillis * 1_000_000
            while (!condition()) {
                if (System.nanoTime() > deadline) fail("Condition was not met within ${timeoutMillis}ms")
                delay(20)
            }
        }
    }

    private suspend fun pause(millis: Long) = withContext(Dispatchers.Default) { delay(millis) }

    private suspend fun CodexPlusThreadLive.firstResult(): CodexPlusLiveWait =
        withContext(Dispatchers.Default) { awaitFirst(5.seconds) }

    private fun newLive(
        api: OpenCodeServer,
        timing: CodexPlusLiveTiming = CodexPlusLiveTiming.Default,
        initial: CodexPlusThreadSync.Baseline? = null,
        onAccepted: (CodexPlusThreadSync.Accepted) -> Unit = {},
        onAuthError: (OpenCodeClientError) -> Unit = {},
    ): CodexPlusThreadLive = CodexPlusThreadLive(
        server = api,
        sessionID = "t1",
        initialBaseline = initial,
        context = DependencyValues.current.asContextElement(),
        timing = timing,
        onAccepted = onAccepted,
        onAuthError = onAuthError,
    )

    private suspend fun transcriptText(server: OpenCodeServer, sessionID: String = "t1", limit: Int = 50): String =
        OpenCodeClient.liveValue.transcript(server, sessionID, limit)
            .filterIsInstance<OpenCodeTranscriptItem.AssistantMarkdown>()
            .joinToString("|") { it.text }

    @Test
    fun oneSocketAcknowledgesEveryFrameAndAppliesAppendedDeltas() = runTest {
        val probe = SocketProbe()
        probe.onMessage = { socket, text ->
            if (text == """{"ack":1}""") {
                socket.send(delta(prefix = "p2", seq = 2, base = 1, append = "lo"))
            }
        }
        val (response, _) = upgrade(probe) { it.send(viewFrame("Hel", "p1")) }
        mock.enqueue(response)
        val accepted = CopyOnWriteArrayList<Int>()
        val live = newLive(codex(), onAccepted = { accepted += it.seq })
        live.start()
        try {
            val first = live.firstResult()
            assertTrue(first is CodexPlusLiveWait.Accepted)
            assertEquals(1, (first as CodexPlusLiveWait.Accepted).accepted.seq)
            awaitUntil { live.latestAccepted()?.seq == 2 }
            assertEquals("Hello", acceptedText(live.latestAccepted()!!))
            assertEquals(listOf(1, 2), accepted.toList())

            assertStreamRequest(mock.takeRequest(5, TimeUnit.SECONDS)!!, have = null, resume = "1", lastSeq = null)
            val ack1 = probe.received.poll(2, TimeUnit.SECONDS)
            val ack2 = probe.received.poll(2, TimeUnit.SECONDS)
            assertEquals("""{"ack":1}""", ack1)
            assertEquals("""{"ack":2}""", ack2)
            assertTrue("ack body stays under 80 bytes", ack1!!.length < 80 && ack2!!.length < 80)
            assertNull("the same socket serves both frames", mock.takeRequest(300, TimeUnit.MILLISECONDS))
        } finally {
            live.close()
        }
    }

    @Test
    fun plainPingAndPongKeepThePersistentSocketAlive() = runTest {
        val timing = CodexPlusLiveTiming(
            pingInterval = 60.milliseconds,
            deadAfter = 200.milliseconds,
            reconnectDelay = 50.milliseconds,
            errorDelay = 100.milliseconds,
            transportDelay = 50.milliseconds,
            maxBackoff = 200.milliseconds,
        )
        val probe = SocketProbe()
        probe.onMessage = { socket, text ->
            if (text == "ping") socket.send("""{"type":"pong"}""")
        }
        val (response, _) = upgrade(probe) { it.send(viewFrame("Hel", "p1")) }
        mock.enqueue(response)
        val live = newLive(codex(), timing = timing)
        live.start()
        try {
            assertTrue(live.firstResult() is CodexPlusLiveWait.Accepted)
            assertStreamRequest(mock.takeRequest(5, TimeUnit.SECONDS)!!, have = null, resume = "1", lastSeq = null)
            assertEquals("""{"ack":1}""", probe.received.poll(2, TimeUnit.SECONDS))
            assertEquals("ping", probe.received.poll(2, TimeUnit.SECONDS))
            pause(350)
            assertNull("pong resets the watchdog; no reconnect", mock.takeRequest(300, TimeUnit.MILLISECONDS))
            assertEquals(1, live.latestAccepted()?.seq)
        } finally {
            live.close()
        }
    }

    @Test
    fun deadConnectionReconnectsResumesAndAppliesDeltaAppend() = runTest {
        val started = Instant.now().minusSeconds(1)
        val timing = CodexPlusLiveTiming(
            pingInterval = 40.milliseconds,
            deadAfter = 120.milliseconds,
            reconnectDelay = 40.milliseconds,
            errorDelay = 100.milliseconds,
            transportDelay = 50.milliseconds,
            maxBackoff = 200.milliseconds,
        )
        val probe1 = SocketProbe()
        val (response1, _) = upgrade(probe1) { it.send(viewFrame("Hel", "p1")) }
        val probe2 = SocketProbe()
        val (response2, _) = upgrade(probe2) {
            it.send(delta(prefix = "p2", seq = 2, base = 1, append = "lo"))
        }
        mock.enqueue(response1)
        mock.enqueue(response2)
        val live = newLive(codex(), timing = timing)
        live.start()
        try {
            assertTrue(live.firstResult() is CodexPlusLiveWait.Accepted)
            assertStreamRequest(mock.takeRequest(5, TimeUnit.SECONDS)!!, have = null, resume = "1", lastSeq = null)
            awaitUntil { live.latestAccepted()?.seq == 2 }
            assertEquals("Hello", acceptedText(live.latestAccepted()!!))
            val reconnect = mock.takeRequest(5, TimeUnit.SECONDS)!!
            assertStreamRequest(reconnect, have = "p1", resume = cursorFor(1), lastSeq = "1")
            assertEquals("""{"ack":1}""", probe1.received.poll(2, TimeUnit.SECONDS))
            assertEquals("ping", probe1.received.poll(2, TimeUnit.SECONDS))
            assertEquals("""{"ack":2}""", probe2.received.poll(2, TimeUnit.SECONDS))
            val logs = AppLog.recentLines(started)
            assertNotNull("expected an ack-timeout diagnostic", logs.lastOrNull { it.contains("watchdog stale cause=ack_timeout") })
            assertNotNull("expected the automatic reconnect to be recorded", logs.lastOrNull { it.contains("reconnect scheduled reason=transport") })
        } finally {
            live.close()
        }
    }

    @Test
    fun mismatchedDeltaIsRejectedAndReconnectsWithoutResumeParameters() = runTest {
        val timing = CodexPlusLiveTiming(
            pingInterval = 10.seconds,
            deadAfter = 25.seconds,
            reconnectDelay = 40.milliseconds,
            errorDelay = 100.milliseconds,
            transportDelay = 50.milliseconds,
            maxBackoff = 200.milliseconds,
        )
        val probe1 = SocketProbe()
        val (response1, _) = upgrade(probe1) { socket ->
            socket.send(viewFrame("Hel", "p1"))
            socket.send(delta(prefix = "p2", seq = 2, base = 1, keep = 3))
        }
        val probe2 = SocketProbe()
        val (response2, _) = upgrade(probe2) { it.send(viewFrame("Fresh", "p9")) }
        mock.enqueue(response1)
        mock.enqueue(response2)
        val live = newLive(codex(), timing = timing)
        live.start()
        try {
            assertTrue(live.firstResult() is CodexPlusLiveWait.Accepted)
            assertStreamRequest(mock.takeRequest(5, TimeUnit.SECONDS)!!, have = null, resume = "1", lastSeq = null)
            awaitUntil { acceptedText(live.latestAccepted()!!) == "Fresh" }
            val reconnect = mock.takeRequest(5, TimeUnit.SECONDS)!!
            assertStreamRequest(reconnect, have = null, resume = "1", lastSeq = null)
            assertEquals("""{"ack":1}""", probe1.received.poll(2, TimeUnit.SECONDS))
            assertNull("the mismatched delta is never acknowledged", probe1.received.poll(300, TimeUnit.MILLISECONDS))
            assertEquals("""{"ack":1}""", probe2.received.poll(2, TimeUnit.SECONDS))
        } finally {
            live.close()
        }
    }

    @Test
    fun closedReconnectFrameReconnectsAfterShortDelayAndResumes() = runTest {
        val started = Instant.now().minusSeconds(1)
        val timing = CodexPlusLiveTiming(
            pingInterval = 10.seconds,
            deadAfter = 25.seconds,
            reconnectDelay = 60.milliseconds,
            errorDelay = 100.milliseconds,
            transportDelay = 50.milliseconds,
            maxBackoff = 200.milliseconds,
        )
        val probe1 = SocketProbe()
        val (response1, _) = upgrade(probe1) { socket ->
            socket.send(viewFrame("Hel", "p1"))
            socket.send("""{"type":"closed","reconnect":true}""")
        }
        val probe2 = SocketProbe()
        val (response2, _) = upgrade(probe2) {
            it.send(delta(prefix = "p2", seq = 2, base = 1, append = "lo"))
        }
        mock.enqueue(response1)
        mock.enqueue(response2)
        val live = newLive(codex(), timing = timing)
        live.start()
        try {
            assertTrue(live.firstResult() is CodexPlusLiveWait.Accepted)
            assertStreamRequest(mock.takeRequest(5, TimeUnit.SECONDS)!!, have = null, resume = "1", lastSeq = null)
            awaitUntil { live.latestAccepted()?.seq == 2 }
            assertStreamRequest(mock.takeRequest(5, TimeUnit.SECONDS)!!, have = "p1", resume = cursorFor(1), lastSeq = "1")
            assertEquals("""{"ack":2}""", probe2.received.poll(2, TimeUnit.SECONDS))
            val logs = AppLog.recentLines(started)
            assertNotNull("expected the server closed frame to be recorded", logs.lastOrNull { it.contains("server closed reconnect=true") })
            assertNotNull("expected the automatic reconnect to be recorded", logs.lastOrNull { it.contains("reconnect scheduled reason=server_closed") })
        } finally {
            live.close()
        }
    }

    @Test
    fun closeFrameRecordsSanitizedCodeReasonAndReconnectDecision() = runTest {
        val timing = CodexPlusLiveTiming(
            pingInterval = 10.seconds,
            deadAfter = 25.seconds,
            reconnectDelay = 80.milliseconds,
            errorDelay = 100.milliseconds,
            transportDelay = 50.milliseconds,
            maxBackoff = 200.milliseconds,
        )
        val started = Instant.now().minusSeconds(1)
        val probe = SocketProbe()
        probe.onMessage = { socket, text ->
            if (text == """{"ack":1}""") {
                socket.close(1001, "maintenance t1 https://public.example/private")
            }
        }
        val (response, _) = upgrade(probe) { it.send(viewFrame("Hel", "p1")) }
        mock.enqueue(response)
        val live = newLive(codex(), timing = timing)
        live.start()
        try {
            assertTrue(live.firstResult() is CodexPlusLiveWait.Accepted)
            awaitUntil {
                AppLog.recentLines(started).any {
                    it.contains("transport closed source=close_frame code=1001") &&
                        it.contains("reason=maintenance :id <url>")
                }
            }
            awaitUntil {
                AppLog.recentLines(started).any { it.contains("reconnect scheduled reason=transport") }
            }
            val line = AppLog.recentLines(started).last { it.contains("transport closed source=close_frame") }
            assertFalse("thread id must be redacted from close reason", line.contains("t1"))
            assertFalse("public host must be redacted from close reason", line.contains("public.example"))
        } finally {
            live.close()
        }
    }

    @Test
    fun revokedFrameStopsReconnectingAndSurfacesAuthFailure() = runTest {
        val (response, _) = upgrade { it.send("""{"type":"revoked"}""") }
        mock.enqueue(response)
        var authNotified = 0
        val live = newLive(codex(), onAuthError = { authNotified += 1 })
        live.start()
        try {
            val first = live.firstResult()
            assertTrue(first is CodexPlusLiveWait.Auth)
            assertEquals(401, (first as CodexPlusLiveWait.Auth).error.statusCode)
            awaitUntil { live.authError()?.statusCode == 401 && authNotified == 1 }
            pause(350)
            assertEquals("revoked must not reconnect", 1, mock.requestCount)
        } finally {
            live.close()
        }
    }

    @Test
    fun errorFrameBacksOffInsteadOfTightRetrying() = runTest {
        val timing = CodexPlusLiveTiming(
            pingInterval = 10.seconds,
            deadAfter = 25.seconds,
            reconnectDelay = 50.milliseconds,
            errorDelay = 200.milliseconds,
            transportDelay = 50.milliseconds,
            maxBackoff = 200.milliseconds,
        )
        repeat(4) {
            mock.enqueue(upgrade { it.send("""{"type":"error"}""") }.first)
        }
        val live = newLive(codex(), timing = timing)
        live.start()
        try {
            pause(550)
            val attempts = mock.requestCount
            assertTrue("error should retry, but not spin: $attempts attempts", attempts in 2..3)
        } finally {
            live.close()
        }
    }

    @Test
    fun persistentStreamUpdatesTheOpenThreadEventFlowAndSwitchesThreadWithoutResume() = runTest {
        val release = java.util.concurrent.CountDownLatch(1)
        val t1Probes = CopyOnWriteArrayList<SocketProbe>()
        val t2Probes = CopyOnWriteArrayList<SocketProbe>()
        val t1Requests = AtomicInteger()
        val t2Requests = AtomicInteger()
        mock.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val url = request.requestUrl ?: return MockResponse().setResponseCode(400)
                return when (url.encodedPath) {
                    "/api/changes" -> when (url.queryParameter("since")) {
                        null -> json("""{"ok":true,"data":{"cursor":"c1","changed":true}}""")
                        else -> {
                            release.await(10, TimeUnit.SECONDS)
                            json("""{"ok":true,"data":{"cursor":"c1","changed":false}}""")
                        }
                    }
                    "/api/threads" -> json(
                        """{"ok":true,"data":{"nextCursor":null,"threads":[
                          {"id":"t1","title":"Work","preview":"","cwd":"/work/app","model":"openai/gpt-5","updatedAt":"2026-12-20T10:00:00Z","archived":false,"status":"active"},
                          {"id":"t2","title":"Other","preview":"","cwd":"/work/app","model":"openai/gpt-5","updatedAt":"2026-12-20T10:00:00Z","archived":false,"status":"idle"}
                        ]}}""",
                    )
                    "/api/threads/t1/stream" -> {
                        t1Requests.incrementAndGet()
                        val probe = SocketProbe()
                        probe.onMessage = { socket, text ->
                            if (text == """{"ack":1}""") {
                                socket.send(delta(prefix = "p2", seq = 2, base = 1, append = "lo"))
                            }
                        }
                        t1Probes += probe
                        upgrade(probe) { it.send(viewFrame("Hel", "p1")) }.first
                    }
                    "/api/threads/t2/stream" -> {
                        t2Requests.incrementAndGet()
                        val probe = SocketProbe()
                        t2Probes += probe
                        upgrade(probe) { it.send(viewFrame("Two", "p20", threadID = "t2")) }.first
                    }
                    "/api/threads/t1" -> json(plainView("Fallback t1", "p7"))
                    "/api/threads/t2" -> json(plainView("Fallback t2", "p7", threadID = "t2"))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        val api = codex()
        val events = CopyOnWriteArrayList<OpenCodeServerEvent>()
        val connected = CompletableDeferred<Unit>()
        backgroundScope.launch(Dispatchers.Default) {
            OpenCodeClient.liveValue.events(api).collect { event ->
                events += event
                if (event is OpenCodeServerEvent.Connected) connected.complete(Unit)
            }
        }
        try {
            withContext(Dispatchers.Default) { withTimeout(5.seconds) { connected.await() } }
            assertEquals("Hel", transcriptText(api, "t1"))
            awaitUntil { events.contains(OpenCodeServerEvent.MessageInvalidated("t1")) }
            assertEquals("Hello", transcriptText(api, "t1"))
            assertEquals("one t1 socket serves view and delta", 1, t1Requests.get())
            assertEquals(1, t1Probes.size)

            assertEquals("Two", transcriptText(api, "t2"))
            assertEquals(1, t2Requests.get())
            assertEquals(1, t2Probes.size)
            assertNotNull("switching threads closes the old socket", t1Probes[0].closed.poll(3, TimeUnit.SECONDS))
        } finally {
            release.countDown()
        }
    }

    @Test
    fun failedUpgradeFallsBackToFullGetOnceAndDoesNotStormOldDesktops() = runTest {
        val release = java.util.concurrent.CountDownLatch(1)
        val streamAttempts = AtomicInteger()
        val gets = AtomicInteger()
        mock.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val url = request.requestUrl ?: return MockResponse().setResponseCode(400)
                return when (url.encodedPath) {
                    "/api/changes" -> when (url.queryParameter("since")) {
                        null -> json("""{"ok":true,"data":{"cursor":"c1","changed":true}}""")
                        else -> {
                            release.await(10, TimeUnit.SECONDS)
                            json("""{"ok":true,"data":{"cursor":"c1","changed":false}}""")
                        }
                    }
                    "/api/threads" -> json(
                        """{"ok":true,"data":{"nextCursor":null,"threads":[
                          {"id":"t1","title":"Work","preview":"","cwd":"/work/app","model":"openai/gpt-5","updatedAt":"2026-12-20T10:00:00Z","archived":false,"status":"active"}
                        ]}}""",
                    )
                    "/api/threads/t1/stream" -> {
                        streamAttempts.incrementAndGet()
                        MockResponse().setResponseCode(404)
                    }
                    "/api/threads/t1" -> {
                        gets.incrementAndGet()
                        json(plainView("Fallback", "p7"))
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        val api = codex()
        val connected = CompletableDeferred<Unit>()
        backgroundScope.launch(Dispatchers.Default) {
            OpenCodeClient.liveValue.events(api).collect {
                if (it is OpenCodeServerEvent.Connected) connected.complete(Unit)
            }
        }
        try {
            withContext(Dispatchers.Default) { withTimeout(5.seconds) { connected.await() } }
            assertEquals("Fallback", transcriptText(api, "t1"))
            assertEquals("one live upgrade attempt, no duplicate one-shot upgrade", 1, streamAttempts.get())
            assertEquals(1, gets.get())

            assertEquals("Fallback", transcriptText(api, "t1"))
            assertEquals("an unsupported desktop is not retried by every refresh", 1, streamAttempts.get())
            assertEquals(2, gets.get())
        } finally {
            release.countDown()
        }
    }
}
