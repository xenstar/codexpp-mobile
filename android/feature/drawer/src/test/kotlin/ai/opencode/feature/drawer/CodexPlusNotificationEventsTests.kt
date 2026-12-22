package ai.opencode.feature.drawer

import ai.opencode.core.dependencies.Clock
import ai.opencode.core.dependencies.DateClient
import ai.opencode.core.dependencies.TestClock
import ai.opencode.core.store.TestStore
import ai.opencode.core.testing.TestIsolationRule
import ai.opencode.feature.system.notifications.PushLevel
import ai.opencode.feature.system.notifications.PushSetting
import ai.opencode.feature.system.notifications.SessionNotificationsClient
import ai.opencode.server.OpenCodeClient
import ai.opencode.server.OpenCodeClientError
import ai.opencode.server.OpenCodeProtocol
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.OpenCodeServerEvent
import ai.opencode.server.model.OpenCodeHomeSnapshot
import ai.opencode.server.model.OpenCodePendingRequests
import ai.opencode.server.model.OpenCodePermissionRequest
import ai.opencode.server.model.OpenCodeSession
import ai.opencode.server.model.OpenCodeSessionPage
import ai.opencode.server.model.OpenCodeSessionPageRequest
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.time.Instant
import kotlin.time.Duration.Companion.seconds

class CodexPlusNotificationEventsTests {
    @get:Rule val isolation = TestIsolationRule()

    private val server = OpenCodeServer("http://localhost", "", "", protocol = OpenCodeProtocol.CodexPlus)
    private val snapshot = OpenCodeHomeSnapshot(emptyList(), emptyList(), emptySet())

    @Test fun disabledSettingDoesNotReadOrEmit() = runTest {
        var reads = 0
        val sent = mutableListOf<String>()
        val client = OpenCodeClient.testValue.copy(homeSnapshot = { reads++; snapshot })
        val notifications = SessionNotificationsClient(isAvailable = false,
            settingForServer = { PushSetting(isOn = false) }, localEvent = { _, id, _ -> sent.add(id) })
        val observer = CodexPlusNotificationEvents(server, client, notifications)
        observer.accept(OpenCodeServerEvent.Connected)
        observer.notificationsEnabled()
        observer.accept(OpenCodeServerEvent.ExecutionEnded("thread"))
        assertEquals(0, reads)
        assertEquals(emptyList<String>(), sent)
    }

    @Test fun enablingDuringALiveStreamRefreshesOnceAndReconnectFindsOnlyNewApprovals() = runTest {
        val otherServer = server.copy(url = "http://other")
        val off = PushSetting(isOn = false)
        val on = PushSetting(isOn = true)
        val settings = mutableMapOf<String, PushSetting>()
        var saveSucceeds = false
        val notificationsSent = mutableListOf<Triple<String, String, Boolean>>()
        val notifications = SessionNotificationsClient(
            isAvailable = false,
            setSetting = { target, wanted ->
                if (saveSucceeds) settings[target.persistenceID] = wanted
                saveSucceeds
            },
            settingForServer = { settings[it.persistenceID] ?: off },
            localEvent = { target, id, approval -> notificationsSent.add(Triple(target.persistenceID, id, approval)) },
        )
        val firstStream = Channel<OpenCodeServerEvent>(Channel.UNLIMITED)
        val secondStream = Channel<OpenCodeServerEvent>(Channel.UNLIMITED)
        val clock = TestClock()
        var subscriptions = 0
        var reads = 0
        var pending = listOf(OpenCodePermissionRequest("request-a", "thread-a", "shell", emptyList()))
        val state = HomeConnectionFeature.State(server = server, isStreaming = true)
        val store = TestStore(state, HomeConnectionFeature(), this) {
            this[Clock] = clock
            this[HomeSnapshotDate] = DateClient.constant(Instant.EPOCH)
            this[SessionNotificationsClient] = notifications
            this[OpenCodeClient] = OpenCodeClient.testValue.copy(
                events = { if (subscriptions++ == 0) firstStream.receiveAsFlow() else secondStream.receiveAsFlow() },
                homeSnapshot = { reads++; snapshot },
                familyPendingRequests = { _, _, _ -> OpenCodePendingRequests(pending) },
            )
        }
        store.send(HomeConnectionFeature.Action.NetworkRerouted)
        firstStream.send(OpenCodeServerEvent.Connected)
        store.receive(HomeConnectionFeature.Action.ServerConnected(server)) {
            it.copy(hasConnected = true, isEventStreamLive = true)
        }
        assertEquals(0, reads)
        assertFalse(notifications.setSetting(server, on))
        runCurrent()
        assertEquals(0, reads)
        assertTrue(notificationsSent.isEmpty())

        saveSucceeds = true
        assertTrue(notifications.setSetting(server, on))
        runCurrent()
        val first = Triple(server.persistenceID, "thread-a", true)
        assertEquals(1, reads)
        assertEquals(listOf(first), notificationsSent)

        assertTrue(notifications.setSetting(server, on.copy(level = PushLevel.Attention)))
        assertTrue(notifications.setSetting(otherServer, on))
        runCurrent()
        assertEquals(1, reads)
        assertEquals(listOf(first), notificationsSent)

        assertTrue(notifications.setSetting(server, off))
        runCurrent()
        assertEquals(1, reads)
        assertEquals(listOf(first), notificationsSent)

        firstStream.close()
        store.receive(HomeConnectionFeature.Action.ConnectionLost) {
            it.copy(
                connectionStatus = HomeConnectionFeature.State.ConnectionStatus.reconnecting,
                isEventStreamLive = false,
                lastKnownActivityDeadline = Instant.EPOCH.plusMillis(HomeFeature.lastKnownActivityLifetime.inWholeMilliseconds),
                isRecovering = true,
                recoveryFailures = 1,
            )
        }
        assertTrue(notifications.setSetting(server, on))
        runCurrent()
        assertEquals(1, subscriptions)
        assertEquals(1, reads)
        assertEquals(listOf(first), notificationsSent)

        pending = pending + OpenCodePermissionRequest("request-b", "thread-b", "edit", emptyList())
        secondStream.send(OpenCodeServerEvent.Connected)
        clock.advance(1.seconds)
        store.receive(HomeConnectionFeature.Action.ServerConnected(server)) {
            it.copy(isEventStreamLive = true).settleRecovery()
        }
        assertEquals(2, subscriptions)
        assertEquals(2, reads)
        assertEquals(listOf(first, Triple(server.persistenceID, "thread-b", true)), notificationsSent)
        store.skipInFlightEffects()
    }

    @Test fun approvalTransitionsAndCompletionCarryTheirThread() = runTest {
        var pending = emptyList<OpenCodePermissionRequest>()
        val sent = mutableListOf<Pair<String, Boolean>>()
        val client = OpenCodeClient.testValue.copy(homeSnapshot = { snapshot },
            familyPendingRequests = { _, _, _ -> OpenCodePendingRequests(pending) })
        val notifications = SessionNotificationsClient(isAvailable = false,
            settingForServer = { PushSetting(isOn = true) }, localEvent = { _, id, approval -> sent.add(id to approval) })
        val observer = CodexPlusNotificationEvents(server, client, notifications)
        observer.accept(OpenCodeServerEvent.Connected)
        pending = listOf(OpenCodePermissionRequest("request", "thread-a", "shell", emptyList()))
        observer.accept(OpenCodeServerEvent.AttentionChanged(null))
        observer.accept(OpenCodeServerEvent.AttentionChanged(null))
        observer.accept(OpenCodeServerEvent.ExecutionEnded("thread-b"))
        assertEquals(listOf("thread-a" to true, "thread-b" to false), sent)
    }

    @Test fun failedApprovalReadDropsBaselineAndDoesNotNotify() = runTest {
        var revoked = false
        val sent = mutableListOf<String>()
        val client = OpenCodeClient.testValue.copy(homeSnapshot = {
            if (revoked) throw OpenCodeClientError("Unauthorized", statusCode = 401)
            snapshot
        }, familyPendingRequests = { _, _, _ -> OpenCodePendingRequests(emptyList()) })
        val notifications = SessionNotificationsClient(isAvailable = false,
            settingForServer = { PushSetting(isOn = true) }, localEvent = { _, id, _ -> sent.add(id) })
        val observer = CodexPlusNotificationEvents(server, client, notifications)
        observer.accept(OpenCodeServerEvent.Connected)
        revoked = true
        observer.accept(OpenCodeServerEvent.AttentionChanged(null))
        assertEquals(emptyList<String>(), sent)
    }

    @Test fun alreadyPendingApprovalAlertsOnceAndReconnectDoesNotRepeat() = runTest {
        var pending = listOf(OpenCodePermissionRequest("request-a", "thread-a", "shell", emptyList()))
        val sent = mutableListOf<Pair<String, Boolean>>()
        val client = OpenCodeClient.testValue.copy(
            homeSnapshot = { snapshot },
            familyPendingRequests = { _, _, _ -> OpenCodePendingRequests(pending) },
        )
        val notifications = SessionNotificationsClient(
            isAvailable = false,
            settingForServer = { PushSetting(isOn = true) },
            localEvent = { _, id, approval -> sent.add(id to approval) },
        )
        val memory = CodexPlusNotificationEvents.Memory()
        val first = CodexPlusNotificationEvents(server, client, notifications, memory)
        first.accept(OpenCodeServerEvent.Connected)
        first.accept(OpenCodeServerEvent.AttentionChanged(null))
        assertEquals(listOf("thread-a" to true), sent)

        val reconnected = CodexPlusNotificationEvents(server, client, notifications, memory)
        reconnected.accept(OpenCodeServerEvent.Connected)
        assertEquals(listOf("thread-a" to true), sent)

        pending = pending + OpenCodePermissionRequest("request-b", "thread-b", "edit", emptyList())
        reconnected.accept(OpenCodeServerEvent.AttentionChanged(null))
        assertEquals(listOf("thread-a" to true, "thread-b" to true), sent)
    }

    @Test fun approvalOnLaterThreadPageAlertsAndFailedReadDoesNot() = runTest {
        val first = OpenCodeSession("thread-1", "First", "p", "/work", Instant.EPOCH)
        val second = OpenCodeSession("thread-2", "Second", "p", "/work", Instant.EPOCH)
        var requestedIDs: List<String>? = null
        var fail = false
        val sent = mutableListOf<Pair<String, Boolean>>()
        val client = OpenCodeClient.testValue.copy(
            homeSnapshot = {
                OpenCodeHomeSnapshot(emptyList(), listOf(first), emptySet(), nextCursor = "page-2")
            },
            sessionPage = { _, request, _ ->
                assertEquals(OpenCodeSessionPageRequest.After("page-2"), request)
                if (fail) throw OpenCodeClientError("Offline")
                OpenCodeSessionPage(listOf(second), null)
            },
            familyPendingRequests = { _, ids, _ ->
                requestedIDs = ids
                OpenCodePendingRequests(
                    listOf(OpenCodePermissionRequest("request-b", "thread-2", "shell", emptyList())),
                )
            },
        )
        val notifications = SessionNotificationsClient(
            isAvailable = false,
            settingForServer = { PushSetting(isOn = true) },
            localEvent = { _, id, approval -> sent.add(id to approval) },
        )
        val memory = CodexPlusNotificationEvents.Memory()
        val observer = CodexPlusNotificationEvents(server, client, notifications, memory)

        fail = true
        observer.accept(OpenCodeServerEvent.Connected)
        assertEquals(emptyList<Pair<String, Boolean>>(), sent)
        assertEquals(null, requestedIDs)

        fail = false
        observer.accept(OpenCodeServerEvent.Connected)
        assertEquals(listOf("thread-1", "thread-2"), requestedIDs)
        assertEquals(listOf("thread-2" to true), sent)
        observer.accept(OpenCodeServerEvent.AttentionChanged(null))
        assertEquals(listOf("thread-2" to true), sent)
    }
}
