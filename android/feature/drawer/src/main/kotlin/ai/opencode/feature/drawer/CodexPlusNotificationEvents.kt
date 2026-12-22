package ai.opencode.feature.drawer

import ai.opencode.feature.system.notifications.SessionNotificationsClient
import ai.opencode.server.OpenCodeClient
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.OpenCodeServerEvent
import ai.opencode.server.model.OpenCodeSessionPageRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Observes a bounded set of known threads while an authenticated event stream is alive. The
 * memory lives outside one socket attempt so reconnect baselines neither repeat alerts nor lose
 * approvals that appeared while the stream was down.
 */
internal class CodexPlusNotificationEvents(
    private val server: OpenCodeServer,
    private val client: OpenCodeClient,
    private val notifications: SessionNotificationsClient,
    private val memory: Memory = Memory(),
) {
    internal class Memory {
        val mutex = Mutex()
        var knownRequests: Set<Pair<String, String>>? = null
        private val notifiedRequests = LinkedHashSet<Pair<String, String>>()

        /** Returns true only for a request never alerted in this server session. */
        fun remember(request: Pair<String, String>): Boolean {
            if (!notifiedRequests.add(request)) return false
            while (notifiedRequests.size > MAX_REMEMBERED_REQUESTS) {
                notifiedRequests.remove(notifiedRequests.first())
            }
            return true
        }

        fun reset() {
            knownRequests = null
            notifiedRequests.clear()
        }
    }

    suspend fun accept(event: OpenCodeServerEvent) = whileEnabled {
        when (event) {
            OpenCodeServerEvent.Connected, is OpenCodeServerEvent.AttentionChanged -> refreshRequests()
            is OpenCodeServerEvent.ExecutionEnded -> notifications.localEvent(server, event.sessionID, false)
            else -> Unit
        }
    }

    suspend fun notificationsEnabled() = whileEnabled { refreshRequests() }

    private suspend fun whileEnabled(operation: suspend () -> Unit) {
        memory.mutex.withLock {
            if (!server.isCodexPlus || !notifications.settingForServer(server).isOn) {
                memory.reset()
                return
            }
            try {
                operation()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // A failed or partial read cannot establish an approval transition. Remembered
                // requests still suppress duplicates on the next successful baseline.
                memory.knownRequests = null
            }
        }
    }

    private suspend fun refreshRequests() {
        val requests = pendingApprovals()
        if (!notifications.settingForServer(server).isOn) {
            memory.reset()
            return
        }
        val previous = memory.knownRequests
        memory.knownRequests = requests
        val candidates = if (previous == null) requests else requests - previous
        for ((sessionID, requestID) in candidates) {
            if (memory.remember(sessionID to requestID)) {
                notifications.localEvent(server, sessionID, true)
            }
        }
    }

    /**
     * Codex++ exposes pending requests per thread, so read a bounded number of thread pages and
     * then every request in each selected thread. Any failure throws before state is advanced.
     */
    private suspend fun pendingApprovals(): Set<Pair<String, String>> {
        val home = client.homeSnapshot(server)
        val sessionIDs = linkedSetOf<String>()
        home.sessions.mapTo(sessionIDs) { it.id }
        var cursor = home.nextCursor
        var pages = 0
        while (cursor != null && pages < MAX_SESSION_PAGES && sessionIDs.size < MAX_SESSIONS) {
            val page = client.sessionPage(
                server,
                OpenCodeSessionPageRequest.After(cursor),
                MAX_SESSIONS - sessionIDs.size,
            )
            page.sessions.mapTo(sessionIDs) { it.id }
            cursor = page.next
            pages++
        }
        val selected = sessionIDs.take(MAX_SESSIONS)
        return client.familyPendingRequests(server, selected, home.defaultDirectory.orEmpty()).permissions
            .map { it.sessionID to it.id }.toSet()
    }

    private companion object {
        const val MAX_SESSION_PAGES = 4
        const val MAX_SESSIONS = 120
        const val MAX_REMEMBERED_REQUESTS = 256
    }
}
