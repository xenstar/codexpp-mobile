package ai.opencode.server

import ai.opencode.server.retry.RequestIdempotency
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Saved-server identity stays stock for OpenCode and distinct for Codex++. */
class CodexPlusIdentityTests {
    private val fingerprint = "ab".repeat(32)
    private val otherFingerprint = "cd".repeat(32)
    private val stock = OpenCodeServer(
        url = "https://box.example",
        username = "opencode",
        password = "secret",
        alternateURLs = listOf("https://10.0.0.2:443"),
        name = "Studio",
    )
    private val codex = stock.copy(
        protocol = OpenCodeProtocol.CodexPlus,
        password = "device-token",
        certificateFingerprint = fingerprint,
        codexPlusRole = "message",
    )

    @Test
    fun stockPersistenceIDIsByteIdenticalToBefore() {
        assertEquals(
            "opencode|https://10.0.0.2:443|https://box.example",
            stock.persistenceID,
        )
    }

    @Test
    fun stockAndCodexPlusAtTheSameOriginDoNotReplaceEachOther() {
        assertNotEquals(stock.persistenceID, codex.persistenceID)
        assertFalse(codex.supersedes(stock))
        assertFalse(stock.supersedes(codex))
        assertTrue(codex.isNewComputer(listOf(stock)))
        assertTrue(stock.isNewComputer(listOf(codex)))
    }

    @Test
    fun grantedRoleNeverChangesIdentity() {
        val view = codex.copy(codexPlusRole = "view")
        val full = codex.copy(codexPlusRole = "full")
        assertEquals(codex.persistenceID, view.persistenceID)
        assertEquals(codex.persistenceID, full.persistenceID)
        assertTrue(view.supersedes(codex))
        assertTrue(full.supersedes(codex))
    }

    @Test
    fun pinAndAddressOrderFollowTheProtocolIdentity() {
        val reordered = codex.copy(
            url = "https://10.0.0.2:443",
            alternateURLs = listOf("https://box.example"),
        )
        val otherPin = codex.copy(certificateFingerprint = otherFingerprint)
        assertEquals(codex.persistenceID, reordered.persistenceID)
        assertNotEquals(codex.persistenceID, otherPin.persistenceID)
        assertEquals("https://box.example", reordered.keepingAddressOrder(codex).url)
        // Re-pairing the same protocol at the same origin replaces the old pin entry.
        assertTrue(otherPin.supersedes(codex))
    }

    @Test
    fun codexPairingDoesNotReplaceAStockEntryAtTheSameOrigin() {
        val link = OpenCodePairingLink.decode(
            "https://box.example/#pair=ab12cd34&fp=$fingerprint",
        )!!
        assertEquals(OpenCodeProtocol.CodexPlus, link.protocol)
        assertTrue(link.replacedServers(listOf(stock)).isEmpty())
        assertEquals("Old", link.replacedServers(listOf(codex.copy(name = "Old"))).single().name)
    }

    @Test
    fun onlyStockPromptSendsMayBeRetriedByClientMessageID() {
        assertEquals(RequestIdempotency.Idempotent, OpenCodeClient.liveValue.promptSendIdempotency(stock))
        assertEquals(RequestIdempotency.Unsafe, OpenCodeClient.liveValue.promptSendIdempotency(codex))
    }
}
