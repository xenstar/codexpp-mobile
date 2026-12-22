package ai.opencode.server

import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.server.model.OpenCodeTranscriptItem
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.test.runTest

/** Incremental Codex++ thread reads over a real WebSocket upgrade (MockWebServer). */
class CodexPlusThreadStreamTests {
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

    private fun json(body: String, status: Int = 200): MockResponse = MockResponse().setResponseCode(status).setBody(body)

    private fun view(text: String, prefix: String?, itemID: String = "a1"): String {
        val prefixField = if (prefix == null) "" else ""","prefix":"$prefix""""
        return """{"ok":true,"data":{"threadId":"t1","title":"Work","cwd":"/work/app","runtime":"active"$prefixField,
            "turns":[{"turnId":"turn-1","items":[{"id":"$itemID","type":"agentMessage","text":"$text"}]}]}}"""
    }

    private fun cursorFor(seq: Int): String = "${10 + seq}." + seq.toString(16).padStart(2, '0').repeat(32)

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

    // `keep` excludes the appended turn, so appending to the single turn of these fixtures is
    // `keep: 0` and patches `turns[0]` at append index 0.
    private fun delta(
        prefix: String,
        seq: Int = 2,
        base: Int = seq - 1,
        keep: Int = 0,
        append: String? = null,
        cursor: String? = cursorFor(seq),
        threadID: String = "t1",
    ): String {
        val appendField = append?.let { ""","append":{"index":0,"text":"${it.replace("\"", "\\\"")}"}""" } ?: ""
        val cursorField = cursor?.let { ""","cursor":"$it"""" } ?: ""
        return """{"type":"delta","seq":$seq,"base":$base,"prefix":"$prefix"$cursorField,"keep":$keep,
            "meta":{"threadId":"$threadID","title":"Work","cwd":"/work/app","runtime":"active"},"turns":[]$appendField}"""
    }

    private class SocketProbe {
        val opened = LinkedBlockingQueue<Boolean>()
        val received = LinkedBlockingQueue<String>()

        fun listener(onOpenSend: (WebSocket) -> Unit): WebSocketListener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                onOpenSend(webSocket)
                opened.offer(true)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                received.offer(text)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }
        }
    }

    private fun upgrade(onOpenSend: (WebSocket) -> Unit): Pair<MockResponse, SocketProbe> {
        val probe = SocketProbe()
        return MockResponse().withWebSocketUpgrade(probe.listener(onOpenSend)) to probe
    }

    private suspend fun transcriptText(server: OpenCodeServer, limit: Int = 50): String =
        OpenCodeClient.liveValue.transcript(server, "t1", limit)
            .filterIsInstance<OpenCodeTranscriptItem.AssistantMarkdown>()
            .joinToString("|") { it.text }

    private fun RecordedRequest.query(name: String): String? = requestUrl?.queryParameter(name)

    private fun assertStreamRequest(
        request: RecordedRequest,
        have: String?,
        resume: String = "1",
        lastSeq: Int? = null,
    ) {
        assertEquals("GET", request.method)
        assertEquals("/api/threads/t1/stream", request.requestUrl!!.encodedPath)
        assertEquals("1", request.query("sync"))
        assertEquals(have, request.query("have"))
        assertEquals(resume, request.query("resume"))
        assertEquals(lastSeq?.toString(), request.query("lastSeq"))
        assertEquals("Bearer device-token", request.getHeader("Authorization"))
    }

    @Test
    fun aFirstReadSeedsFromTheStreamViewAndTheNextReadUsesADelta() = runTest {
        val (ws1, probe1) = upgrade { socket -> socket.send(viewFrame("Hel", "p1")) }
        mock.enqueue(ws1)
        val (ws2, probe2) = upgrade { socket -> socket.send(delta(prefix = "p2", append = "lo")) }
        mock.enqueue(ws2)

        val api = codex()
        assertEquals("Hel", transcriptText(api))
        assertStreamRequest(mock.takeRequest(5, TimeUnit.SECONDS)!!, have = null)
        assertEquals("""{"ack":1}""", probe1.received.poll(5, TimeUnit.SECONDS))

        assertEquals("Hello", transcriptText(api))
        assertStreamRequest(mock.takeRequest(5, TimeUnit.SECONDS)!!, have = "p1", resume = cursorFor(1), lastSeq = 1)
        assertEquals("""{"ack":2}""", probe2.received.poll(5, TimeUnit.SECONDS))

        // Neither read fell back to the full thread GET.
        assertNull(mock.takeRequest(200, TimeUnit.MILLISECONDS))
    }

    @Test
    fun anEmptyPrefixThreadStaysOnTheStreamForItsViewAndContinuingDeltas() = runTest {
        // Desktop returns `prefix: ""` for live threads with zero or one turn. It must not be
        // rejected (which would add a full GET to every refresh).
        val (ws1, probe1) = upgrade { socket -> socket.send(viewFrame("Hel", "")) }
        mock.enqueue(ws1)
        val (ws2, probe2) = upgrade { socket -> socket.send(delta(prefix = "", seq = 2, base = 1, append = "lo")) }
        mock.enqueue(ws2)

        val api = codex()
        assertEquals("Hel", transcriptText(api))
        assertStreamRequest(mock.takeRequest(5, TimeUnit.SECONDS)!!, have = null)
        assertEquals("""{"ack":1}""", probe1.received.poll(5, TimeUnit.SECONDS))

        assertEquals("Hello", transcriptText(api))
        // Empty prefix is not sent as `have`, but the cursor/seq pair still resumes.
        assertStreamRequest(mock.takeRequest(5, TimeUnit.SECONDS)!!, have = null, resume = cursorFor(1), lastSeq = 1)
        assertEquals("""{"ack":2}""", probe2.received.poll(5, TimeUnit.SECONDS))
        assertNull(mock.takeRequest(200, TimeUnit.MILLISECONDS))
    }

    @Test
    fun aResumeMissThatFallsBackToSeqOneDeltaIsAcceptedWithoutAFullGet() = runTest {
        val (ws1, _) = upgrade { socket -> socket.send(viewFrame("Hel", "p1")) }
        mock.enqueue(ws1)
        // Server could not use the cursor but the completed prefix still matches: it silently
        // restarts at base 0 / seq 1 with the same prefix instead of sending a view.
        val (ws2, probe2) = upgrade { socket ->
            socket.send(delta(prefix = "p1", seq = 1, base = 0, append = "lo", cursor = cursorFor(1)))
        }
        mock.enqueue(ws2)

        val api = codex()
        assertEquals("Hel", transcriptText(api))
        assertStreamRequest(mock.takeRequest(5, TimeUnit.SECONDS)!!, have = null)

        assertEquals("Hello", transcriptText(api))
        assertStreamRequest(mock.takeRequest(5, TimeUnit.SECONDS)!!, have = "p1", resume = cursorFor(1), lastSeq = 1)
        assertEquals("""{"ack":1}""", probe2.received.poll(5, TimeUnit.SECONDS))
        assertNull(mock.takeRequest(200, TimeUnit.MILLISECONDS))
    }

    @Test
    fun aValidFrameWithoutCursorClearsTheHeldResumeCursor() = runTest {
        val (ws1, probe1) = upgrade { socket -> socket.send(viewFrame("Hel", "p1")) }
        mock.enqueue(ws1)
        // Turns that end in tool calls omit `cursor`; this is valid and must reset resume state.
        val (ws2, probe2) = upgrade { socket -> socket.send(delta(prefix = "p2", seq = 2, base = 1, append = "lo", cursor = null)) }
        mock.enqueue(ws2)
        val (ws3, probe3) = upgrade { socket -> socket.send(delta(prefix = "p3", seq = 3, base = 2, append = "!")) }
        mock.enqueue(ws3)

        val api = codex()
        assertEquals("Hel", transcriptText(api))
        assertStreamRequest(mock.takeRequest(5, TimeUnit.SECONDS)!!, have = null)
        assertEquals("""{"ack":1}""", probe1.received.poll(5, TimeUnit.SECONDS))

        assertEquals("Hello", transcriptText(api))
        assertStreamRequest(mock.takeRequest(5, TimeUnit.SECONDS)!!, have = "p1", resume = cursorFor(1), lastSeq = 1)
        assertEquals("""{"ack":2}""", probe2.received.poll(5, TimeUnit.SECONDS))

        // No cursor was issued with seq 2: ask for one again instead of replaying the old cursor.
        assertEquals("Hello!", transcriptText(api))
        assertStreamRequest(mock.takeRequest(5, TimeUnit.SECONDS)!!, have = "p2", resume = "1", lastSeq = null)
        assertEquals("""{"ack":3}""", probe3.received.poll(5, TimeUnit.SECONDS))
        assertNull(mock.takeRequest(200, TimeUnit.MILLISECONDS))
    }

    @Test
    fun aChangedPrefixReturnsAViewFrameThatIsUsedWithoutAFullGet() = runTest {
        val (ws1, _) = upgrade { socket -> socket.send(viewFrame("Hel", "p1")) }
        mock.enqueue(ws1)
        val (ws2, probe2) = upgrade { socket -> socket.send(viewFrame("Hello!", "p3")) }
        mock.enqueue(ws2)
        val (ws3, probe3) = upgrade { socket -> socket.send(delta(prefix = "p4", append = " again")) }
        mock.enqueue(ws3)

        val api = codex()
        assertEquals("Hel", transcriptText(api))
        assertStreamRequest(mock.takeRequest(5, TimeUnit.SECONDS)!!, have = null)

        // The server rejected the p1 baseline with a fresh full view: use it, do not GET again.
        assertEquals("Hello!", transcriptText(api))
        assertStreamRequest(mock.takeRequest(5, TimeUnit.SECONDS)!!, have = "p1", resume = cursorFor(1), lastSeq = 1)
        assertEquals("""{"ack":1}""", probe2.received.poll(5, TimeUnit.SECONDS))

        assertEquals("Hello! again", transcriptText(api))
        assertStreamRequest(mock.takeRequest(5, TimeUnit.SECONDS)!!, have = "p3", resume = cursorFor(1), lastSeq = 1)
        assertEquals("""{"ack":2}""", probe3.received.poll(5, TimeUnit.SECONDS))
        assertNull(mock.takeRequest(200, TimeUnit.MILLISECONDS))
    }

    @Test
    fun anUnusableDeltaIsNotAcknowledgedAndFallsBackToGetAndReseeds() = runTest {
        val (ws1, _) = upgrade { socket -> socket.send(viewFrame("Hel", "p1")) }
        mock.enqueue(ws1)
        val (ws2, probe) = upgrade { socket ->
            // keep points past the only baseline turn: must not be merged.
            socket.send(delta(prefix = "p2", keep = 3))
        }
        mock.enqueue(ws2)
        mock.enqueue(json(view(text = "Fresh", prefix = "p9")))
        val (ws3, probe3) = upgrade { socket -> socket.send(viewFrame("Fresh!", "p10")) }
        mock.enqueue(ws3)

        val api = codex()
        assertEquals("Hel", transcriptText(api))
        assertStreamRequest(mock.takeRequest(5, TimeUnit.SECONDS)!!, have = null)

        assertEquals("Fresh", transcriptText(api))
        assertStreamRequest(mock.takeRequest(5, TimeUnit.SECONDS)!!, have = "p1", resume = cursorFor(1), lastSeq = 1)
        assertNull("A rejected delta must not be acknowledged", probe.received.poll(300, TimeUnit.MILLISECONDS))
        val fallback = mock.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("/api/threads/t1", fallback.requestUrl!!.encodedPath)
        assertEquals("1", fallback.query("viewer"))
        assertEquals("1", fallback.query("sync"))

        // The prefix from the fallback view seeds the next stream request.
        assertEquals("Fresh!", transcriptText(api))
        assertStreamRequest(mock.takeRequest(5, TimeUnit.SECONDS)!!, have = "p9")
        assertEquals("""{"ack":1}""", probe3.received.poll(5, TimeUnit.SECONDS))
    }

    @Test
    fun aStreamClosedBeforeAFrameFallsBackToGet() = runTest {
        val (ws1, _) = upgrade { socket -> socket.close(1000, "bye") }
        mock.enqueue(ws1)
        mock.enqueue(json(view(text = "Hello", prefix = "p2")))
        val (ws2, probe2) = upgrade { socket -> socket.send(delta(prefix = "p2", seq = 1, base = 0, append = "!")) }
        mock.enqueue(ws2)

        val api = codex()
        assertEquals("Hello", transcriptText(api))
        assertStreamRequest(mock.takeRequest(5, TimeUnit.SECONDS)!!, have = null)
        assertEquals("/api/threads/t1", mock.takeRequest(5, TimeUnit.SECONDS)!!.requestUrl!!.encodedPath)

        assertEquals("Hello!", transcriptText(api))
        assertStreamRequest(mock.takeRequest(5, TimeUnit.SECONDS)!!, have = "p2")
        assertEquals("""{"ack":1}""", probe2.received.poll(5, TimeUnit.SECONDS))
    }

    @Test
    fun aRefusedStreamUpgradeFallsBackToGet() = runTest {
        mock.enqueue(MockResponse().setResponseCode(404))
        mock.enqueue(json(view(text = "Hello", prefix = "p2")))

        val api = codex()
        assertEquals("Hello", transcriptText(api))
        assertStreamRequest(mock.takeRequest(5, TimeUnit.SECONDS)!!, have = null)
        assertEquals("/api/threads/t1", mock.takeRequest(5, TimeUnit.SECONDS)!!.requestUrl!!.encodedPath)
        assertNull(mock.takeRequest(200, TimeUnit.MILLISECONDS))
    }

    @Test
    fun anErrorFrameFallsBackToGet() = runTest {
        val (ws1, _) = upgrade { socket -> socket.send("""{"type":"error","error":"no stream source"}""") }
        mock.enqueue(ws1)
        mock.enqueue(json(view(text = "Hello", prefix = "p2")))

        val api = codex()
        assertEquals("Hello", transcriptText(api))
        assertStreamRequest(mock.takeRequest(5, TimeUnit.SECONDS)!!, have = null)
        assertEquals("/api/threads/t1", mock.takeRequest(5, TimeUnit.SECONDS)!!.requestUrl!!.encodedPath)
    }

    @Test
    fun anOlderServerWhoseStreamIsRefusedReadsGetEveryTime() = runTest {
        mock.enqueue(MockResponse().setResponseCode(404))
        mock.enqueue(json(view(text = "Hel", prefix = null)))
        mock.enqueue(MockResponse().setResponseCode(404))
        mock.enqueue(json(view(text = "Hello", prefix = null)))

        val api = codex()
        assertEquals("Hel", transcriptText(api))
        assertEquals("Hello", transcriptText(api))
        assertStreamRequest(mock.takeRequest(5, TimeUnit.SECONDS)!!, have = null)
        assertEquals("/api/threads/t1", mock.takeRequest(5, TimeUnit.SECONDS)!!.requestUrl!!.encodedPath)
        assertStreamRequest(mock.takeRequest(5, TimeUnit.SECONDS)!!, have = null)
        val second = mock.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("/api/threads/t1", second.requestUrl!!.encodedPath)
        assertEquals("1", second.query("viewer"))
        assertNull(mock.takeRequest(200, TimeUnit.MILLISECONDS))
    }

    @Test
    fun anUnauthorizedStreamThrowsInsteadOfFallingBack() = runTest {
        mock.enqueue(MockResponse().setResponseCode(401))

        val api = codex()
        try {
            transcriptText(api)
            fail("Expected the 401 to surface")
        } catch (error: OpenCodeClientError) {
            assertEquals(401, error.statusCode)
        }
        assertStreamRequest(mock.takeRequest(5, TimeUnit.SECONDS)!!, have = null)
        assertNull("No full GET after an auth refusal", mock.takeRequest(200, TimeUnit.MILLISECONDS))
    }

    @Test
    fun aRevokedStreamThrowsInsteadOfFallingBack() = runTest {
        val (ws1, _) = upgrade { socket -> socket.send("""{"type":"revoked"}""") }
        mock.enqueue(ws1)

        val api = codex()
        try {
            transcriptText(api)
            fail("Expected the revocation to surface")
        } catch (error: OpenCodeClientError) {
            assertEquals(401, error.statusCode)
        }
        assertStreamRequest(mock.takeRequest(5, TimeUnit.SECONDS)!!, have = null)
        assertNull("No full GET after revocation", mock.takeRequest(200, TimeUnit.MILLISECONDS))
    }

    @Test
    fun aTransientSwitchFailureKeepsTheBaselineAndTheNextReadResumesWithADelta() = runTest {
        val (ws1, _) = upgrade { socket -> socket.send(viewFrame("Hel", "p1")) }
        mock.enqueue(ws1)
        val (wsDrop, _) = upgrade { socket -> socket.close(1001, "network switched") }
        mock.enqueue(wsDrop)
        mock.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        val (ws3, probe3) = upgrade { socket -> socket.send(delta(prefix = "p2", append = "lo")) }
        mock.enqueue(ws3)

        val api = codex()
        assertEquals("Hel", transcriptText(api))
        assertStreamRequest(mock.takeRequest(5, TimeUnit.SECONDS)!!, have = null)

        // Wi-Fi drops mid-response: the stream attempt dies and the fallback GET fails at the radio too.
        try {
            transcriptText(api)
            fail("Expected the interrupted read to surface")
        } catch (_: OpenCodeClientError) {
        }
        assertStreamRequest(mock.takeRequest(5, TimeUnit.SECONDS)!!, have = "p1", resume = cursorFor(1), lastSeq = 1)
        assertEquals("/api/threads/t1", mock.takeRequest(5, TimeUnit.SECONDS)!!.requestUrl!!.encodedPath)

        // Back on Wi-Fi: the retained baseline still matches, so only a delta is needed.
        assertEquals("Hello", transcriptText(api))
        assertStreamRequest(mock.takeRequest(5, TimeUnit.SECONDS)!!, have = "p1", resume = cursorFor(1), lastSeq = 1)
        assertEquals("""{"ack":2}""", probe3.received.poll(5, TimeUnit.SECONDS))
    }

    @Test
    fun aMidResponseSwitchRecoversWithoutGapsOrDuplicates() = runTest {
        val (ws1, _) = upgrade { socket -> socket.send(viewFrame("Hel", "p1")) }
        mock.enqueue(ws1)
        val (wsDrop, _) = upgrade { socket -> socket.close(1001, "network switched") }
        mock.enqueue(wsDrop)
        mock.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        // Back online, the response has advanced and completed history changed, so the server
        // answers the retained have=p1 with a fresh full view instead of a delta.
        val (ws2, probe2) = upgrade { socket -> socket.send(viewFrame("Hello world", "p3", cursor = cursorFor(9))) }
        mock.enqueue(ws2)
        val (ws3, probe3) = upgrade { socket -> socket.send(delta(prefix = "p4", append = "!")) }
        mock.enqueue(ws3)

        val api = codex()
        assertEquals("Hel", transcriptText(api))
        assertStreamRequest(mock.takeRequest(5, TimeUnit.SECONDS)!!, have = null)
        try {
            transcriptText(api)
            fail("Expected the interrupted read to surface")
        } catch (_: OpenCodeClientError) {
        }
        assertStreamRequest(mock.takeRequest(5, TimeUnit.SECONDS)!!, have = "p1", resume = cursorFor(1), lastSeq = 1)
        assertEquals("/api/threads/t1", mock.takeRequest(5, TimeUnit.SECONDS)!!.requestUrl!!.encodedPath)

        assertEquals("Hello world", transcriptText(api))
        assertStreamRequest(mock.takeRequest(5, TimeUnit.SECONDS)!!, have = "p1", resume = cursorFor(1), lastSeq = 1)
        assertEquals("""{"ack":1}""", probe2.received.poll(5, TimeUnit.SECONDS))

        assertEquals("Hello world!", transcriptText(api))
        assertStreamRequest(mock.takeRequest(5, TimeUnit.SECONDS)!!, have = "p3", resume = cursorFor(9), lastSeq = 1)
        assertEquals("""{"ack":2}""", probe3.received.poll(5, TimeUnit.SECONDS))
        assertNull(mock.takeRequest(200, TimeUnit.MILLISECONDS))
    }

    @Test
    fun consecutiveStreamingAppendsDoNotDuplicateText() = runTest {
        val (ws1, _) = upgrade { socket -> socket.send(viewFrame("Hel", "p1")) }
        mock.enqueue(ws1)
        val (ws2, probe2) = upgrade { socket -> socket.send(delta(prefix = "p2", append = "lo")) }
        mock.enqueue(ws2)
        val (ws3, probe3) = upgrade { socket -> socket.send(delta(prefix = "p3", seq = 3, base = 2, append = " world")) }
        mock.enqueue(ws3)

        val api = codex()
        assertEquals("Hel", transcriptText(api))
        assertStreamRequest(mock.takeRequest(5, TimeUnit.SECONDS)!!, have = null)
        assertEquals("Hello", transcriptText(api))
        assertStreamRequest(mock.takeRequest(5, TimeUnit.SECONDS)!!, have = "p1", resume = cursorFor(1), lastSeq = 1)
        assertEquals("""{"ack":2}""", probe2.received.poll(5, TimeUnit.SECONDS))
        assertEquals("Hello world", transcriptText(api))
        assertStreamRequest(mock.takeRequest(5, TimeUnit.SECONDS)!!, have = "p2", resume = cursorFor(2), lastSeq = 2)
        assertEquals("""{"ack":3}""", probe3.received.poll(5, TimeUnit.SECONDS))
        assertNull(mock.takeRequest(200, TimeUnit.MILLISECONDS))
    }
}
