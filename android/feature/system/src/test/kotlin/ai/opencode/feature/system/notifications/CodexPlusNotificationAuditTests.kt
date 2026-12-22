package ai.opencode.feature.system.notifications

import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.feature.system.NotificationDestination
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import kotlinx.coroutines.test.runTest

/** Documents the existing push renderer and destination constraints before Codex++ integration. */
class CodexPlusNotificationAuditTests {
    @get:Rule val isolation = TestIsolationRule()

    @Test fun notificationDestinationAcceptsUuidThreadIdsAndRejectsUnsafePaths() {
        assertTrue(NotificationDestination("server", "ses_123").isValid)
        assertTrue(NotificationDestination("server", "019b1234-1234-7123-8123-123456789abc").isValid)
        assertFalse(NotificationDestination("server", "019b1234-1234-7123-8123-123456789abc/../secret").isValid)
        assertFalse(NotificationDestination("server", "ses_/../secret").isValid)
        assertFalse(NotificationDestination("", "ses_123").isValid)
    }

    @Test fun stockApprovalRendererIncludesPrivateTitleAndCommand() {
        val message = PushMessage.parse(
            """{"v":1,"type":"permission","id":"per_1","title":"Private project","data":{"requestID":"per_1","replySessionID":"ses_a","action":"shell","resources":["private command"],"decisions":["once","reject"]}}""",
        )!!
        val shown = PushShown.from(message)!!
        assertEquals("Private project", shown.title)
        assertTrue(shown.text.contains("private command"))
        assertTrue(shown.code.any { it.contains("private command") })
    }

    @Test fun localAuthorizationFailsClosedAndDisabledSkipsCheck() = runTest {
        var checks = 0
        assertFalse(CodexPlusLocalNotifications.authorized(false) { checks++ })
        assertEquals(0, checks)
        assertFalse(CodexPlusLocalNotifications.authorized(true) { throw IllegalStateException("revoked") })
        assertTrue(CodexPlusLocalNotifications.authorized(true) { checks++ })
        assertEquals(1, checks)
    }
}
