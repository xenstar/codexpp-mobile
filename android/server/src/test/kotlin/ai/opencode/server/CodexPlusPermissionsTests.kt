package ai.opencode.server

import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.server.retry.RequestIdempotency
import ai.opencode.server.retry.RetryVerdict
import ai.opencode.server.retry.retryVerdict
import ai.opencode.server.testing.WireFixture
import ai.opencode.server.testing.WireFixture.Reply
import ai.opencode.server.model.OpenCodeDelivery
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.Response
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import java.util.concurrent.TimeUnit

class CodexPlusPermissionsTests {
    @get:Rule val isolation = TestIsolationRule()

    private suspend fun failure(block: suspend () -> Unit): OpenCodeClientError {
        try {
            block()
        } catch (error: OpenCodeClientError) {
            return error
        }
        fail("Expected a client error")
        throw AssertionError()
    }

    @Test
    fun rejectedPairingCodeIsNotRetried() = runTest {
        val fixture = WireFixture { Reply.Json(400, """{"ok":false,"error":"invalid code"}""") }
        try {
            val link = OpenCodePairingLink.decode("https://${fixture.host}/#pair=ab12cd34")!!
            val error = failure { OpenCodeClient.liveValue.redeemPairing(link) }
            assertEquals(400, error.statusCode)
            assertEquals(1, fixture.requests.size)
            assertEquals("POST /api/pair", fixture.requests.single().route)
            assertEquals(RetryVerdict.Permanent, error.retryVerdict(RequestIdempotency.Unsafe))
        } finally {
            fixture.close()
        }
    }

    @Test
    fun definitePairingRejectionNeverContactsAlternate() = runTest {
        for (status in listOf(400, 401, 421)) {
            val first = WireFixture { Reply.Json(status, """{"ok":false,"error":"invalid code"}""") }
            val second = WireFixture { Reply.Json(200, """{"ok":true,"data":{"token":"device"}}""") }
            try {
                val link = OpenCodePairingLink(first.url, "AB12CD34", listOf(second.url), protocol = OpenCodeProtocol.CodexPlus)
                assertEquals(status, failure { OpenCodeClient.liveValue.redeemPairing(link) }.statusCode)
                assertEquals(1, first.requests.size)
                assertNull(first.requests.single().header("Authorization"))
                assertTrue(second.requests.isEmpty())
            } finally {
                first.close()
                second.close()
            }
        }
    }

    @Test
    fun deniedHealthWinsOverUnreachableAlternate() = runTest {
        val server = OpenCodeServer(url = "https://one.example", username = "", password = "device",
            alternateURLs = listOf("https://two.example"), protocol = OpenCodeProtocol.CodexPlus)
        val store = ServerLinkStore(health = { candidate ->
            if (candidate.url == server.url) throw OpenCodeClientError("Denied", statusCode = 403)
            throw OpenCodeClientError("Unavailable")
        })
        assertEquals(403, failure { store.probe(server) }.statusCode)
    }

    @Test
    fun tokenShapedInputsAndInsecureOrCredentialBearingOriginsNeverReachNetwork() = runTest {
        val fixture = WireFixture { Reply.status(500) }
        try {
            val secret = "a".repeat(64)
            val links = listOf(
                "https://${fixture.host}/#pair=$secret",
                "https://${fixture.host}/#pair=AB12CD34&token=$secret",
                "http://${fixture.host}/#pair=AB12CD34",
                "https://user:$secret@${fixture.host}/#pair=AB12CD34",
                """{"code":"$secret","urls":["${fixture.url}"],"protocol":"CodexPlus"}""",
                """{"code":"AB12CD34","urls":["${fixture.url}"],"protocol":"CodexPlus","token":"$secret"}""",
                "opencode://pair?code=$secret&url=${fixture.url}&protocol=codexplus",
            )
            links.forEach { assertNull(OpenCodePairingLink.decode(it)) }
            assertEquals("AB12CD34", OpenCodePairingLink.decode(
                """{"code":"ab12cd34","urls":["${fixture.url}"],"protocol":"CodexPlus"}""",
            )?.code)
            for (link in listOf(
                OpenCodePairingLink(fixture.url, secret, protocol = OpenCodeProtocol.CodexPlus),
                OpenCodePairingLink("http://${fixture.host}", "AB12CD34", protocol = OpenCodeProtocol.CodexPlus),
                OpenCodePairingLink("https://user:$secret@${fixture.host}", "AB12CD34", protocol = OpenCodeProtocol.CodexPlus),
            )) failure { OpenCodeClient.liveValue.redeemPairing(link) }
            assertTrue(fixture.requests.isEmpty())
        } finally {
            fixture.close()
        }
    }

    @Test
    fun viewRoleCommandsAreRejectedWithoutNetwork() = runTest {
        val fixture = WireFixture { Reply.status(500) }
        try {
            val view = fixture.server.copy(protocol = OpenCodeProtocol.CodexPlus, codexPlusRole = "view")
            assertEquals(403, failure { OpenCodeClient.liveValue.interrupt(view, "t1") }.statusCode)
            assertEquals(403, failure { OpenCodeClient.liveValue.sendPrompt(view, "t1", "hi", emptyList(), emptyList(), "m1", OpenCodeDelivery.Steer) }.statusCode)
            assertTrue(fixture.requests.isEmpty())
        } finally {
            fixture.close()
        }
    }

    @Test
    fun streamDenialsAndRevocationDoNotFallBackToThreadGet() = runTest {
        for (status in listOf(401, 403, 0)) {
            val mock = MockWebServer()
            mock.start()
            try {
                if (status == 0) {
                    mock.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            webSocket.send("""{"type":"revoked"}""")
                        }
                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            webSocket.close(1000, null)
                        }
                    }))
                } else mock.enqueue(MockResponse().setResponseCode(status))
                val server = OpenCodeServer(url = mock.url("/").toString().removeSuffix("/"), username = "", password = "device", protocol = OpenCodeProtocol.CodexPlus)
                val error = failure { OpenCodeClient.liveValue.transcript(server, "t1", 50) }
                assertEquals(if (status == 0) 401 else status, error.statusCode)
                assertEquals("/api/threads/t1/stream", mock.takeRequest(5, TimeUnit.SECONDS)!!.requestUrl!!.encodedPath)
                assertNull(mock.takeRequest(200, TimeUnit.MILLISECONDS))
            } finally {
                mock.shutdown()
            }
        }
    }

    @Test
    fun rejectedDeviceCredentialAndForbiddenActionArePermanent() = runTest {
        for (status in listOf(401, 403)) {
            val fixture = WireFixture { Reply.Json(status, """{"ok":false,"error":"denied"}""") }
            try {
                val server = fixture.server.copy(protocol = OpenCodeProtocol.CodexPlus, password = "device-token")
                val error = failure { OpenCodeClient.liveValue.health(server) }
                assertEquals(status, error.statusCode)
                assertEquals(RetryVerdict.Permanent, error.retryVerdict(RequestIdempotency.Idempotent))
                assertEquals(1, fixture.requests.size)
            } finally {
                fixture.close()
            }
        }
    }
}
