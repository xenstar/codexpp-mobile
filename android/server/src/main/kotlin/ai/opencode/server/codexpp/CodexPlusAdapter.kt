package ai.opencode.server.codexpp

import ai.opencode.core.dependencies.DependencyValues
import ai.opencode.core.dependencies.asContextElement
import ai.opencode.core.log.AppLog
import ai.opencode.server.OpenCodeClientError
import ai.opencode.server.OpenCodePairingLink
import ai.opencode.server.OpenCodeProtocol
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.OpenCodeServerEvent
import ai.opencode.server.ServerLinkStore
import ai.opencode.server.live.CursorPayload
import ai.opencode.server.live.TranscriptContextCapture
import ai.opencode.server.internal.WireJson
import ai.opencode.server.model.OpenCodeAutocompleteAgent
import ai.opencode.server.model.OpenCodeContextReading
import ai.opencode.server.model.OpenCodeDelivery
import ai.opencode.server.model.OpenCodeFileReference
import ai.opencode.server.model.OpenCodeHomeSnapshot
import ai.opencode.server.model.OpenCodeImageAttachment
import ai.opencode.server.model.OpenCodeJSONValue
import ai.opencode.server.model.OpenCodeModel
import ai.opencode.server.model.OpenCodeModelCatalog
import ai.opencode.server.model.OpenCodeModelRef
import ai.opencode.server.model.OpenCodeOutgoingAttachment
import ai.opencode.server.model.OpenCodePendingInput
import ai.opencode.server.model.OpenCodePendingRequests
import ai.opencode.server.model.OpenCodePermissionReply
import ai.opencode.server.model.OpenCodePermissionRequest
import ai.opencode.server.model.OpenCodeProject
import ai.opencode.server.model.OpenCodeRunError
import ai.opencode.server.model.OpenCodeSession
import ai.opencode.server.model.OpenCodeSessionFamily
import ai.opencode.server.model.OpenCodeSessionPage
import ai.opencode.server.model.OpenCodeSessionPageRequest
import ai.opencode.server.model.OpenCodeToolCall
import ai.opencode.server.model.OpenCodeTranscriptFile
import ai.opencode.server.model.OpenCodeTranscriptItem
import ai.opencode.server.model.OpenCodeTranscriptPage
import ai.opencode.server.model.ProjectMark
import ai.opencode.server.model.SessionTitle
import ai.opencode.server.model.trimmedWhitespace
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import java.time.Instant
import java.time.format.DateTimeParseException
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

/**
 * Codex++ remote-control protocol behind the existing OpenCode client value surface.
 *
 * The adapter owns only the desktop app's documented mobile routes. Stock OpenCode routes and
 * transports stay untouched; the live transport guard rejects accidental cross-protocol use.
 */
object CodexPlusAdapter {
    private data class ThreadRow(val raw: JsonObject, val session: OpenCodeSession, val active: Boolean)
    private data class ThreadPage(val rows: List<ThreadRow>, val nextCursor: String?)
    private data class CodexTurn(
        val id: String,
        val items: List<JsonObject>,
        val error: String?,
        val status: String? = null,
    )
    private data class ThreadView(
        val threadId: String,
        val title: String?,
        val preview: String?,
        val cwd: String,
        val model: OpenCodeModelRef?,
        val effort: String?,
        val permissionMode: String?,
        val runtime: String?,
        val truncatedTurns: Int,
        val earlierCursor: String?,
        val turns: List<CodexTurn>,
        val requests: List<JsonObject>,
    )
    private data class HistoryCursor(val before: String, val earlier: String?, val end: Int? = null)

    /** One fetched older-history batch; pages inside it are served from here instead of refetching. */
    private data class HistoryFeed(
        val before: String,
        val earlier: String?,
        val turns: List<CodexTurn>,
        val earlierCursor: String?,
        val truncatedTurns: Int,
    )

    /** The model string the Codex++ server knows each catalog entry by (ids need not be `p/id`). */
    private val modelRawKeys = ConcurrentHashMap<String, String>()

    /**
     * Older-history batches, newest used last. The stock client asks for one small page at a time
     * and expects the cursor chain to stay cheap; Codex++ answers with up to 40 whole turns, which
     * can be far more rows than the transcript window steps through. Holding the batch lets the
     * adapter hand back bounded pages without re-downloading the same 40 turns for each one.
     */
    private val historyFeeds = object : LinkedHashMap<String, HistoryFeed>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, HistoryFeed>?): Boolean =
            size > HISTORY_FEED_LIMIT
    }
    private val historyFeedLock = Any()

    /**
     * The phone's own message id for each prompt the desktop recorded under its own item id,
     * keyed by session and desktop id. A stock server takes the client's message id, so the
     * optimistic bubble and its echo share one id; Codex++ assigns its own, so the projection
     * renames the desktop item back to the phone's id and the send reconciles exactly like a
     * stock one (one row, not two).
     */
    private val promptAliases = object : LinkedHashMap<String, String>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean =
            size > PROMPT_ALIAS_LIMIT
    }
    private val promptAliasLock = Any()

    private fun rememberPromptAlias(key: String, recordedID: String, messageID: String) {
        if (recordedID == messageID) return
        synchronized(promptAliasLock) { promptAliases["$key|$recordedID"] = messageID }
    }

    private fun aliasedID(key: String?, rawID: String): String {
        if (key == null) return rawID
        return synchronized(promptAliasLock) { promptAliases["$key|$rawID"] } ?: rawID
    }

    /**
     * A prompt the desktop accepted with HTTP 200 whose recorded user item has not been seen yet.
     * [previousIDs] are the user items that already existed before the send: only a newly appeared
     * item may take this alias, so an older identical prompt ("继续") keeps its own id.
     */
    private data class PendingPromptAlias(
        val text: String,
        val phoneID: String,
        val previousMessageIDs: Set<String>,
        /** Queue rows already present before a Queue add; null for a direct prompt send. */
        val previousQueueIDs: Set<String>? = null,
    )

    /**
     * HTTP 200 means the prompt was delivered even though the desktop's user item can show up
     * later. Remember the phone's id and text so the first matching new echo is renamed to the
     * phone's id without polling the thread after the send.
     */
    private val pendingPromptAliases = ConcurrentHashMap<String, ArrayDeque<PendingPromptAlias>>()
    private val pendingPromptLock = Any()

    /**
     * Reverse of a queue id alias: the desktop queue row id for the phone's own id. Queue
     * mutations need the desktop id, which `pendingInputs` no longer exposes once the alias applied.
     */
    private val queueIDByPromptID = object : LinkedHashMap<String, String>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean =
            size > PROMPT_ALIAS_LIMIT
    }
    private val queueIDLock = Any()

    private fun rememberQueueAlias(key: String, queueID: String, promptID: String) {
        if (queueID == promptID) return
        rememberPromptAlias(key, queueID, promptID)
        synchronized(queueIDLock) { queueIDByPromptID["$key|$promptID"] = queueID }
    }

    private fun queueIDFor(key: String, promptID: String): String =
        synchronized(queueIDLock) { queueIDByPromptID["$key|$promptID"] } ?: promptID

    /**
     * Matches a new queue row against a 200-accepted add on the same text, without consuming the
     * alias: the transcript echo may still arrive with another id.
     */
    private fun aliasQueueRowFromPending(key: String, rawID: String, text: String): String? {
        val normalized = text.trim()
        synchronized(pendingPromptLock) {
            val match = pendingPromptAliases[key]?.lastOrNull {
                it.text == normalized && it.previousQueueIDs != null && rawID !in it.previousQueueIDs
            }
                ?: return null
            rememberQueueAlias(key, rawID, match.phoneID)
            return match.phoneID
        }
    }

    private fun rememberPendingPromptAlias(
        key: String,
        text: String,
        phoneID: String,
        previousMessageIDs: Set<String>,
        previousQueueIDs: Set<String>? = null,
    ) {
        synchronized(pendingPromptLock) {
            val queue = pendingPromptAliases.getOrPut(key) { ArrayDeque() }
            queue.addLast(PendingPromptAlias(text.trim(), phoneID, previousMessageIDs, previousQueueIDs))
            while (queue.size > PENDING_PROMPT_ALIAS_LIMIT) queue.removeFirst()
        }
    }

    private fun consumePendingPromptAlias(key: String, rawID: String, text: String): String? {
        val normalized = text.trim()
        synchronized(pendingPromptLock) {
            val queue = pendingPromptAliases[key] ?: return null
            // Newest matching send first; an item that already existed before that send never matches.
            val index = queue.indexOfLast { it.text == normalized && rawID !in it.previousMessageIDs }
            if (index < 0) return null
            val match = queue.removeAt(index)
            if (queue.isEmpty()) pendingPromptAliases.remove(key)
            rememberPromptAlias(key, rawID, match.phoneID)
            return match.phoneID
        }
    }

    /** The last thread-list projection, used to fill fields the thread view does not carry. */
    private val knownSessions = ConcurrentHashMap<String, OpenCodeSession>()

    /** One idle poller per thread: the send flow, composer commands and the background wait share it. */
    private val idleWaitLocks = ConcurrentHashMap<String, Mutex>()

    /**
     * Thread-view reads in flight per thread. A screen refresh reads the session and the
     * transcript side by side, and a new refresh can start before the last response is in; every
     * caller asking about the same thread shares one request and its result.
     */
    private val threadViewReads = ConcurrentHashMap<String, Deferred<ThreadView>>()
    private val sharedReads = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Last server-validated thread-sync prefix and turns per thread, newest used last. This is
     * not a transcript cache: every read still asks the server, and a prefix change makes the
     * stream answer with a full view (falling back to a full GET) instead of a delta.
     */
    private val threadSyncBaselines = object : LinkedHashMap<String, CodexPlusThreadSync.Baseline>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CodexPlusThreadSync.Baseline>?): Boolean =
            size > THREAD_SYNC_BASELINES
    }
    private val threadSyncLock = Any()

    /**
     * The one persistent live thread stream per server while events are being collected. The map
     * is keyed by [OpenCodeServer.persistenceID]; opening another thread closes the previous socket
     * and clears its resume baseline before a new connection starts.
     */
    private val liveByServer = ConcurrentHashMap<String, CodexPlusThreadLive>()
    private val liveThreadLock = Any()
    private val liveEventSubscribers = HashMap<String, Int>()
    private val liveInvalidationListeners = ConcurrentHashMap<String, CopyOnWriteArrayList<(String) -> Unit>>()
    private val unsupportedLiveServers = ConcurrentHashMap.newKeySet<String>()

    suspend fun redeemPairing(link: OpenCodePairingLink): OpenCodeServer {
        if (link.protocol != OpenCodeProtocol.CodexPlus) {
            throw codexPlusUnsupported("This is not a Codex++ pairing link.")
        }
        val body = JsonObject(
            mapOf(
                "code" to JsonPrimitive(link.code),
                "name" to JsonPrimitive("Codex++ Mobile (Android)"),
            ),
        )
        val failures = mutableListOf<OpenCodeClientError>()
        val pinnedOrigins = link.pinnedOrigins.toSet()
        for (origin in link.redeemOrigins) {
            val anonymous = OpenCodeServer(
                url = origin,
                username = "opencode",
                password = "",
                protocol = OpenCodeProtocol.CodexPlus,
                // Public OpenTunnel/Cloudflare origins have no pin and keep system TLS checks.
                certificateFingerprint = link.fingerprint.takeIf { origin in pinnedOrigins },
            )
            val data = try {
                codexPlusRequest(
                    server = anonymous,
                    method = "POST",
                    path = "/api/pair",
                    body = body,
                    timeout = 15.seconds,
                    followsRedirects = false,
                    isConnectionProbe = true,
                )
            } catch (error: OpenCodeClientError) {
                // A wrong code is HTTP 400 and consumes an attempt, so stop on every definite
                // server answer except a missing Codex++ route. Only connectivity failures try
                // the next address, and never in parallel.
                if (error.statusCode != null && error.statusCode != 404) throw error
                failures += error
                continue
            }
            val dataObject = data as? JsonObject
                ?: throw OpenCodeClientError("The server returned an invalid Codex++ pairing response.")
            val token = dataObject.fieldString("token")?.takeIf { it.isNotEmpty() }
                ?: throw OpenCodeClientError("The server did not issue a Codex++ device token.")
            val device = dataObject["device"] as? JsonObject
            val deviceName = device?.fieldString("name")?.trimmedWhitespace()?.ifEmpty { null }
            val role = device?.fieldString("role")?.takeIf { it in setOf("view", "message", "full") } ?: "view"
            // A new pairing credential must never reuse stream baselines from a previous one.
            synchronized(threadSyncLock) { threadSyncBaselines.clear() }
            val pinned = link.pinnedOrigins.filter { it in link.redeemOrigins }
            val paired = OpenCodeServer(
                url = origin,
                username = "opencode",
                password = token,
                // The other listed addresses stay as failover. Only the link's direct LAN/tailnet
                // origins carry its pin; public tunnel origins use the system CA and hostname.
                alternateURLs = link.redeemOrigins.filter { it != origin },
                name = link.name?.trimmedWhitespace()?.ifEmpty { null } ?: deviceName,
                protocol = OpenCodeProtocol.CodexPlus,
                certificateFingerprint = link.fingerprint.takeIf { pinned.isNotEmpty() },
                pinnedURLs = pinned,
                codexPlusRole = role,
            )
            CodexPlusRoleCache.remember(paired, role)
            return paired
        }
        throw failures.lastOrNull() ?: OpenCodeClientError("No Codex++ address in the pairing link answered.")
    }

    suspend fun health(server: OpenCodeServer) {
        val data = codexPlusRequest(
            server = server,
            method = "GET",
            path = "/api/me",
            timeout = ServerLinkStore.probeTimeout,
            followsRedirects = false,
            isConnectionProbe = true,
        )
        if (data !is JsonObject) throw OpenCodeClientError("The server did not identify itself as Codex++.")
    }

    suspend fun homeSnapshot(server: OpenCodeServer): OpenCodeHomeSnapshot {
        val page = requestThreadPage(server)
        val sessions = page.rows.map(ThreadRow::session)
        val directories = sessions.map(OpenCodeSession::directory).filter { it.isNotBlank() }.distinct()
        return OpenCodeHomeSnapshot(
            projects = directories.map(::projectFor),
            sessions = sessions,
            activeSessionIDs = page.rows.filter(ThreadRow::active).map { it.session.id }.toSet(),
            activeSessionParents = emptyMap(),
            nextCursor = page.nextCursor,
            defaultDirectory = directories.firstOrNull(),
        )
    }

    suspend fun sessionPage(
        server: OpenCodeServer,
        request: OpenCodeSessionPageRequest,
        limit: Int,
    ): OpenCodeSessionPage {
        val (queryText, cursor) = when (request) {
            is OpenCodeSessionPageRequest.Search -> request.text to null
            is OpenCodeSessionPageRequest.After -> decodePageCursor(request.cursor) ?: ("" to request.cursor)
        }
        val page = requestThreadPage(server, query = queryText.ifEmpty { null }, cursor = cursor)
        val next = page.nextCursor?.takeIf { page.rows.isNotEmpty() }?.let { encodePageCursor(queryText, it) }
        return OpenCodeSessionPage(page.rows.map(ThreadRow::session), next)
    }

    suspend fun getSession(server: OpenCodeServer, sessionID: String): OpenCodeSession {
        val view = requestThreadView(server, sessionID)
        val known = knownSessions[sessionKey(server, sessionID)]
        val title = view.title ?: known?.serverTitle ?: SessionTitle.placeholder
        val preview = view.preview ?: known?.firstPrompt
        val session = OpenCodeSession(
            id = sessionID,
            serverTitle = title,
            projectID = known?.projectID ?: projectId(view.cwd),
            directory = view.cwd.ifEmpty { known?.directory.orEmpty() },
            updatedAt = known?.updatedAt ?: Instant.EPOCH,
            model = view.model?.let { it.copy(variant = view.effort) } ?: known?.model,
            agent = view.permissionMode ?: known?.agent,
            firstPrompt = preview,
            archivedMilliseconds = known?.archivedMilliseconds,
        )
        knownSessions[sessionKey(server, sessionID)] = session
        return session
    }

    /**
     * The newest window: whole trailing turns up to about [limit] rows, plus the page cursor for
     * the turns before it. A turn boundary keeps the cursor chain stable while a reply streams.
     */
    suspend fun transcript(server: OpenCodeServer, sessionID: String, limit: Int): List<OpenCodeTranscriptItem> {
        val view = requestThreadView(server, sessionID)
        val key = sessionKey(server, sessionID)
        val budget = limit.coerceAtLeast(1)
        val turns = view.turns
        val start = olderTurnStart(turns, turns.size, budget)
        val items = withContext(Dispatchers.Default) {
            turns.subList(start, turns.size).flatMap { transcriptItems(it, key = key) }
        }
        val next = when {
            start > 0 -> encodeHistoryCursor(HistoryCursor(before = turns[start].id, earlier = null))
            view.truncatedTurns > 0 || view.earlierCursor != null ->
                encodeHistoryCursor(HistoryCursor(before = turns.firstOrNull()?.id ?: return items, earlier = view.earlierCursor))
            else -> null
        }
        TranscriptContextCapture.current.current()?.record(
            OpenCodeContextReading.Inconclusive,
            CursorPayload(next),
            turns.size - start,
        )
        return items
    }

    /**
     * One authoritative projection: the turn or item this thread holds under [messageID]. A
     * missing id is a 404-style error, which callers read as "the server doesn't have it".
     */
    suspend fun message(server: OpenCodeServer, sessionID: String, messageID: String): List<OpenCodeTranscriptItem> {
        val view = requestThreadView(server, sessionID)
        val key = sessionKey(server, sessionID)
        val items = withContext(Dispatchers.Default) {
            val found = mutableListOf<OpenCodeTranscriptItem>()
            for (turn in view.turns) {
                if (turn.id == messageID) {
                    found += transcriptItems(turn, key = key)
                    continue
                }
                for ((index, raw) in turn.items.withIndex()) {
                    if (raw.fieldString("type") in USER_MESSAGE_TYPES) {
                        val rawID = raw.fieldString("id")?.takeIf { it.isNotEmpty() } ?: "${turn.id}:item:$index"
                        // A 200-accepted prompt whose echo has not been aliased yet must be found here
                        // too; comparing itemID() first would return 404 before the alias applies.
                        consumePendingPromptAlias(key, rawID, raw.fieldString("text") ?: userText(raw))
                    }
                    if (itemID(turn, index, raw, key) == messageID) found += transcriptItems(turn, index to raw, key = key)
                }
            }
            found
        }
        if (items.isEmpty()) {
            throw OpenCodeClientError("The Codex++ thread no longer holds that message.", statusCode = 404)
        }
        return items
    }

    suspend fun historyPage(server: OpenCodeServer, sessionID: String, cursor: String?): OpenCodeTranscriptPage {
        if (cursor == null) return newestHistoryPage(server, sessionID)
        val decoded = decodeHistoryCursor(cursor) ?: HistoryCursor(cursor, null)
        return olderHistoryPage(server, sessionID, decoded)
    }

    /** A cursorless request (no page cursor was captured): start from the newest view's batch. */
    private suspend fun newestHistoryPage(server: OpenCodeServer, sessionID: String): OpenCodeTranscriptPage {
        val view = requestThreadView(server, sessionID)
        val turns = view.turns
        if (turns.isEmpty()) return OpenCodeTranscriptPage(emptyList(), null)
        val key = sessionKey(server, sessionID)
        val feed = HistoryFeed(turns.first().id, null, turns, view.earlierCursor, view.truncatedTurns)
        synchronized(historyFeedLock) { historyFeeds[key] = feed }
        return sliceHistoryFeed(key, feed, turns.size)
    }

    /**
     * One bounded page of turns older than the cursor's position. Codex++ pages by whole turns
     * (up to 40 per request), so the adapter keeps the fetched batch and hands the transcript
     * window roughly [HISTORY_ITEM_BUDGET] rows per call; the window's own cursor chain then
     * walks the batch without another download.
     */
    private suspend fun olderHistoryPage(
        server: OpenCodeServer,
        sessionID: String,
        cursor: HistoryCursor,
    ): OpenCodeTranscriptPage {
        val key = sessionKey(server, sessionID)
        val cached = synchronized(historyFeedLock) { historyFeeds[key] }
        if (cursor.end != null && cached != null && cached.before == cursor.before && cached.earlier == cursor.earlier) {
            val end = cursor.end.coerceIn(1, cached.turns.size)
            if (cached.turns.isNotEmpty()) return sliceHistoryFeed(key, cached, end)
        }
        // Earlier turns the newest view already holds need no server round trip.
        if (cursor.earlier == null) {
            val view = requestThreadView(server, sessionID)
            val index = view.turns.indexOfFirst { it.id == cursor.before }
            if (index > 0) {
                val feed = HistoryFeed(cursor.before, null, view.turns, view.earlierCursor, view.truncatedTurns)
                synchronized(historyFeedLock) { historyFeeds[key] = feed }
                val end = cursor.end?.coerceIn(1, index) ?: index
                return sliceHistoryFeed(key, feed, end)
            }
        }
        val query = buildList {
            add("before" to cursor.before)
            cursor.earlier?.let { add("cursor" to it) }
        }
        val data = codexPlusRequest(
            server,
            method = "GET",
            path = "/api/threads/$sessionID/earlier",
            query = query,
            timeout = 60.seconds,
        ) as? JsonObject ?: throw OpenCodeClientError("The server returned an invalid Codex++ history page.")
        val turns = data.arrayField("turns").mapIndexedNotNull { index, element -> parseTurn(element, index) }
        if (turns.isEmpty()) return OpenCodeTranscriptPage(emptyList(), null)
        val feed = HistoryFeed(
            before = cursor.before,
            earlier = cursor.earlier,
            turns = turns,
            earlierCursor = data.fieldString("earlierCursor")?.takeIf { it.isNotEmpty() },
            truncatedTurns = data.longField("truncatedTurns")?.toInt() ?: 0,
        )
        synchronized(historyFeedLock) { historyFeeds[key] = feed }
        val end = cursor.end?.coerceIn(1, turns.size) ?: turns.size
        return sliceHistoryFeed(key, feed, end)
    }

    private fun sliceHistoryFeed(key: String, feed: HistoryFeed, end: Int): OpenCodeTranscriptPage {
        val start = olderTurnStart(feed.turns, end, HISTORY_ITEM_BUDGET)
        val items = feed.turns.subList(start, end).flatMap { transcriptItems(it, key = key) }
        val next = when {
            start > 0 -> encodeHistoryCursor(HistoryCursor(feed.before, feed.earlier, start))
            feed.earlierCursor != null ->
                // Each desktop `earlierCursor` is bound to the oldest turn on the page that issued
                // it. After an older page is fetched, that is this batch's first turn, not the
                // previous page's `before` anchor.
                encodeHistoryCursor(HistoryCursor(feed.turns.first().id, feed.earlierCursor))
            feed.truncatedTurns > 0 -> encodeHistoryCursor(HistoryCursor(feed.turns.first().id, null))
            else -> null
        }
        if (next == null) synchronized(historyFeedLock) { historyFeeds.remove(key, feed) }
        return OpenCodeTranscriptPage(items, next)
    }

    /** The first index of the trailing turns whose rows stay within [budget] (at least one turn). */
    private fun olderTurnStart(turns: List<CodexTurn>, endExclusive: Int, budget: Int): Int {
        var total = 0
        var start = endExclusive
        while (start > 0) {
            val count = turns[start - 1].items.size
            if (start < endExclusive && total + count > budget) break
            total += count
            start -= 1
        }
        return start
    }

    suspend fun isSessionActive(server: OpenCodeServer, sessionID: String): Boolean =
        requestThreadView(server, sessionID).runtime == "active"

    suspend fun sessionFamily(server: OpenCodeServer, root: OpenCodeSession): OpenCodeSessionFamily {
        val view = requestThreadView(server, root.id)
        val updated = root.copy(
            serverTitle = view.title ?: root.serverTitle,
            directory = view.cwd.ifEmpty { root.directory },
            model = view.model ?: root.model,
            firstPrompt = view.preview ?: root.firstPrompt,
        )
        return OpenCodeSessionFamily(
            sessions = listOf(updated),
            activeSessionIDs = if (view.runtime == "active") setOf(root.id) else emptySet(),
        )
    }

    suspend fun createSession(server: OpenCodeServer, directory: String, id: String?): OpenCodeSession {
        requireRole(server, "message")
        // No explicit name: the desktop titles the thread from its first message (and lets Codex
        // refine it later). A fixed name would be kept as a user-chosen title forever.
        val body = JsonObject(
            mapOf(
                "cwd" to JsonPrimitive(directory),
                "text" to JsonPrimitive(""),
            ),
        )
        val data = codexPlusRequest(server, "POST", "/api/threads", body = body, timeout = 30.seconds) as? JsonObject
            ?: throw OpenCodeClientError("The server returned an invalid Codex++ thread response.")
        val threadID = data.fieldString("threadId")?.takeIf { it.isNotEmpty() }
            ?: throw OpenCodeClientError("The server did not return a Codex++ thread ID.")
        return getSession(server, threadID)
    }

    /**
     * The model list for a folder, from the options route of the most recent known thread in it.
     * Codex++ options are per thread and global in practice; a folder with no known thread yields
     * an empty catalog instead of a guess. Changing them needs the full device role.
     */
    suspend fun modelCatalog(server: OpenCodeServer, directory: String?): OpenCodeModelCatalog {
        if (!server.codexPlusAllows("full")) return OpenCodeModelCatalog(emptyList(), null)
        val anchor = anchorSessionID(server, directory) ?: return OpenCodeModelCatalog(emptyList(), null)
        val options = threadOptions(server, anchor) ?: return OpenCodeModelCatalog(emptyList(), null)
        val models = options.models.mapNotNull { raw ->
            val id = raw.fieldString("id")?.trimmedWhitespace()?.ifEmpty { null } ?: return@mapNotNull null
            val ref = parseModelRef(id) ?: return@mapNotNull null
            modelRawKeys[modelRawKey(server, ref)] = id
            OpenCodeModel(
                modelID = ref.id,
                providerID = ref.providerID,
                name = raw.fieldString("label")?.trimmedWhitespace()?.ifEmpty { null } ?: id,
                variants = raw.arrayField("efforts").mapNotNull { effort ->
                    (effort as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
                },
            )
        }
        val defaultRef = options.models
            .firstOrNull { (it["isDefault"] as? JsonPrimitive)?.booleanOrNull == true }
            ?.fieldString("id")
            ?.let(::parseModelRef)
            ?: options.current?.fieldString("model")?.let(::parseModelRef)
        val defaultModel = defaultRef?.let { ref ->
            models.firstOrNull { it.providerID == ref.providerID && it.modelID == ref.id }
        }
        return OpenCodeModelCatalog(models, defaultModel)
    }

    /**
     * Codex++ has no agent roster; its closest control is the thread's permission mode. The
     * composer's agent picker offers those presets and switching writes `permissionMode`.
     */
    suspend fun primaryAgents(server: OpenCodeServer, directory: String?): List<OpenCodeAutocompleteAgent> {
        if (!server.codexPlusAllows("full")) {
            AppLog.network.info {
                "codex++ agents: role ${CodexPlusRoleCache.effective(server) ?: "-"} cannot change settings"
            }
            return emptyList()
        }
        val anchor = anchorSessionID(server, directory)
        if (anchor == null) {
            AppLog.network.info { "codex++ agents: no known thread for directory=${directory ?: "-"} known=${knownSessions.size}" }
            return emptyList()
        }
        val options = threadOptions(server, anchor)
        if (options == null) {
            AppLog.network.info { "codex++ agents: no options for thread=$anchor" }
            return emptyList()
        }
        return options.permissionModes.mapNotNull { raw ->
            val id = raw.fieldString("id")?.trimmedWhitespace()?.ifEmpty { null } ?: return@mapNotNull null
            OpenCodeAutocompleteAgent(
                id = id,
                name = raw.fieldString("label")?.trimmedWhitespace()?.ifEmpty { null } ?: id,
                description = raw.fieldString("detail"),
                mode = "primary",
            )
        }
    }

    /** Writes a model pick (and its reasoning effort, when the model has one) through settings. */
    suspend fun switchModel(server: OpenCodeServer, sessionID: String, model: OpenCodeModelRef) {
        requireRole(server, "full")
        // Codex++ model ids are opaque: desktop may list an unprefixed name such as `gpt-5.4`.
        // `parseModelRef` files those under the synthetic `codex` provider, which must never be
        // written back as a `codex/` prefix. Only a real provider prefix is reconstructed when
        // the raw catalog id was not cached for this server.
        val raw = modelRawKeys[modelRawKey(server, model)] ?: if (model.providerID == "codex") {
            model.id
        } else {
            "${model.providerID}/${model.id}"
        }
        val body = buildMap {
            put("model", JsonPrimitive(raw))
            model.variant?.trimmedWhitespace()?.ifEmpty { null }?.let { put("effort", JsonPrimitive(it)) }
        }
        postThreadSettings(server, sessionID, body)
        val key = sessionKey(server, sessionID)
        knownSessions[key]?.let { knownSessions[key] = it.copy(model = model) }
    }

    /** Writes a permission-mode pick through the same settings route. */
    suspend fun switchAgent(server: OpenCodeServer, sessionID: String, agent: String) {
        requireRole(server, "full")
        val mode = agent.trimmedWhitespace()
        if (mode.isEmpty()) return
        postThreadSettings(server, sessionID, mapOf("permissionMode" to JsonPrimitive(mode)))
        val key = sessionKey(server, sessionID)
        knownSessions[key]?.let { knownSessions[key] = it.copy(agent = mode) }
    }

    private data class ThreadOptions(
        val models: List<JsonObject>,
        val permissionModes: List<JsonObject>,
        val current: JsonObject?,
    )

    private suspend fun threadOptions(server: OpenCodeServer, sessionID: String): ThreadOptions? {
        val data = codexPlusRequest(server, "GET", "/api/threads/$sessionID/options") as? JsonObject ?: return null
        return ThreadOptions(
            models = data.arrayField("models").mapNotNull { it as? JsonObject },
            permissionModes = data.arrayField("permissionModes").mapNotNull { it as? JsonObject },
            current = data["current"] as? JsonObject,
        )
    }

    private suspend fun postThreadSettings(
        server: OpenCodeServer,
        sessionID: String,
        body: Map<String, JsonElement>,
    ) {
        codexPlusRequest(
            server,
            method = "POST",
            path = "/api/threads/$sessionID/settings",
            body = JsonObject(body),
            timeout = 30.seconds,
        )
    }

    private fun modelRawKey(server: OpenCodeServer, model: OpenCodeModelRef): String =
        "${server.persistenceID}|${model.providerID}/${model.id}"

    /**
     * The most recently updated thread for this folder (any thread when it is null). Nothing may
     * have been read yet this run — a picker opened on a cold start mounts before the first thread
     * read lands — so an empty index is filled from the thread list before giving up.
     */
    private suspend fun anchorSessionID(server: OpenCodeServer, directory: String?): String? {
        knownAnchorSessionID(server, directory)?.let { return it }
        val rows = requestThreadPage(server).rows
        return rows.filter { directory == null || it.session.directory == directory }
            .maxByOrNull { it.session.updatedAt }
            ?.session
            ?.id
    }

    /** The most recently updated known thread for this folder (any known thread when it is null). */
    private fun knownAnchorSessionID(server: OpenCodeServer, directory: String?): String? {
        val prefix = "${server.persistenceID}|"
        return knownSessions.entries
            .asSequence()
            .filter { it.key.startsWith(prefix) }
            .map { it.value }
            .filter { directory == null || it.directory == directory }
            .maxByOrNull { it.updatedAt }
            ?.id
    }

    suspend fun sendPrompt(
        server: OpenCodeServer,
        sessionID: String,
        text: String,
        attachments: List<OpenCodeOutgoingAttachment>,
        files: List<OpenCodeFileReference>,
        messageID: String,
        delivery: OpenCodeDelivery,
    ) {
        requireRole(server, "message")
        if (attachments.isNotEmpty() || files.isNotEmpty()) {
            throw codexPlusUnsupported("Attachments and file references are not supported by the Codex++ desktop app yet.")
        }
        if (delivery == OpenCodeDelivery.Queue) {
            // Non-Full pairings may only add to the desktop queue (POST /api/threads/{id}/queue).
            enqueueText(server, sessionID, text, phoneID = messageID)
        } else {
            sendTextConfirmed(server, sessionID, text, messageID)
        }
    }

    suspend fun sendDeliveredPrompt(
        server: OpenCodeServer,
        sessionID: String,
        text: String,
        delivery: OpenCodeDelivery?,
    ): String {
        requireRole(server, "message")
        if (delivery == OpenCodeDelivery.Queue) return enqueueText(server, sessionID, text, phoneID = null)
        return sendTextConfirmed(server, sessionID, text, phoneMessageID = null)
    }

    /**
     * Only the two approval requests whose answer fits the existing permission card are exposed.
     * Codex++ request ids are thread-local, so the public id namespaces them by thread. Questions,
     * permission grants and MCP elicitation need richer reply shapes and stay hidden for now.
     */
    suspend fun pendingRequests(
        server: OpenCodeServer,
        sessionIDs: List<String>,
    ): OpenCodePendingRequests {
        if (!server.codexPlusAllows("full")) return OpenCodePendingRequests(emptyList())
        val permissions = mutableListOf<OpenCodePermissionRequest>()
        for (sessionID in sessionIDs.distinct()) {
            for (raw in requestThreadView(server, sessionID).requests) {
                approvalRequest(sessionID, raw)?.let(permissions::add)
            }
        }
        return OpenCodePendingRequests(permissions)
    }

    /**
     * Threads among [roots] that need an answer: a thread in a hot [directories] whose live view
     * carries an approval the phone's card can answer. Codex++ has no directory-scoped pending
     * list, so the bounded hot thread views are read instead of one request per directory —
     * threads only become hot (busy, flagged or open) while an approval can be pending on them.
     */
    suspend fun attention(
        server: OpenCodeServer,
        roots: List<OpenCodeSession>,
        directories: List<String>,
    ): Set<String> {
        if (!server.codexPlusAllows("full")) return emptySet()
        val hot = directories.toSet()
        val candidates = roots
            .filter { it.directory.isNotEmpty() && it.directory in hot }
            .sortedByDescending { it.updatedAt }
            .take(ATTENTION_THREAD_LIMIT)
        if (candidates.isEmpty()) return emptySet()
        val flagged = coroutineScope {
            candidates.map { session ->
                async {
                    val requests = requestThreadView(server, session.id).requests
                    session.id.takeIf { requests.any { raw -> approvalRequest(session.id, raw) != null } }
                }
            }.awaitAll()
        }
        return flagged.filterNotNull().toCollection(LinkedHashSet())
    }

    suspend fun replyPermission(
        server: OpenCodeServer,
        sessionID: String,
        requestID: String,
        reply: OpenCodePermissionReply,
        message: String?,
    ) {
        requireRole(server, "full")
        val reference = approvalReference(sessionID, requestID)
            ?: throw OpenCodeClientError("This approval does not belong to this Codex++ thread.", statusCode = 404)
        if (reply == OpenCodePermissionReply.Always) {
            throw codexPlusUnsupported("Codex++ command and file approvals do not expose an always-allow choice.")
        }
        if (reply == OpenCodePermissionReply.Reject && !message.isNullOrBlank()) {
            throw codexPlusUnsupported("Codex++ approval rejection does not accept a message.")
        }
        // Re-read the live request instead of trusting the card. The fingerprint binds the reply
        // to the command/reason that was displayed when the ID was projected, not only to its ID.
        val pending = requestThreadView(server, sessionID).requests.firstOrNull { raw ->
            primitiveText(raw["id"]) == reference.rawID
        } ?: throw OpenCodeClientError("This Codex++ approval was already handled or is no longer pending.", statusCode = 404)
        if (approvalMethod(pending) == null) {
            throw codexPlusUnsupported("This Codex++ request type is not supported on Android.")
        }
        if (approvalFingerprint(pending) != reference.fingerprint) {
            throw OpenCodeClientError(
                "This Codex++ approval changed after it was shown. Refresh the request before responding.",
                statusCode = 409,
            )
        }
        val decision = when (reply) {
            OpenCodePermissionReply.Once -> "accept"
            OpenCodePermissionReply.Reject -> "decline"
            OpenCodePermissionReply.Always -> error("handled above")
        }
        codexPlusRequest(
            server = server,
            method = "POST",
            path = "/api/threads/$sessionID/requests/${URLEncoder.encode(reference.rawID, StandardCharsets.UTF_8.name()).replace("+", "%20")}",
            body = JsonObject(mapOf("decision" to JsonPrimitive(decision))),
            timeout = 30.seconds,
        )
    }

    private fun approvalRequest(sessionID: String, raw: JsonObject): OpenCodePermissionRequest? {
        val rawID = primitiveText(raw["id"]) ?: return null
        val params = raw["params"] as? JsonObject ?: JsonObject(emptyMap())
        return when (approvalMethod(raw)) {
            COMMAND_APPROVAL -> {
                val command = when (val value = params["command"]) {
                    is JsonPrimitive -> primitiveText(value)
                    is JsonArray -> value.mapNotNull(::primitiveText).joinToString(" ").takeIf { it.isNotBlank() }
                    else -> null
                }
                OpenCodePermissionRequest(
                    id = approvalPublicID(sessionID, rawID, raw),
                    sessionID = sessionID,
                    action = "shell",
                    resources = listOfNotNull(command),
                )
            }
            FILE_CHANGE_APPROVAL -> OpenCodePermissionRequest(
                id = approvalPublicID(sessionID, rawID, raw),
                sessionID = sessionID,
                action = "edit",
                resources = listOfNotNull(params.fieldString("reason")?.trimmedWhitespace()?.ifEmpty { null }),
            )
            else -> null
        }
    }

    private fun approvalMethod(raw: JsonObject): String? = raw.fieldString("method")?.takeIf {
        it == COMMAND_APPROVAL || it == FILE_CHANGE_APPROVAL
    }

    private fun approvalPrefix(sessionID: String): String = "codexpp:$sessionID:"

    private data class ApprovalReference(val rawID: String, val fingerprint: String)

    /**
     * Public card IDs carry an immutable fingerprint of the displayed request. Older IDs without
     * one are rejected: the reply flow must not fall back to trusting a bare, possibly reused ID.
     */
    private fun approvalPublicID(sessionID: String, rawID: String, raw: JsonObject): String {
        val encoded = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(rawID.toByteArray(StandardCharsets.UTF_8))
        return "${approvalPrefix(sessionID)}$encoded.${approvalFingerprint(raw)}"
    }

    private fun approvalReference(sessionID: String, publicID: String): ApprovalReference? {
        val prefix = approvalPrefix(sessionID)
        val encoded = publicID.removePrefix(prefix)
        if (encoded == publicID) return null
        val separator = encoded.lastIndexOf('.')
        if (separator <= 0 || separator == encoded.lastIndex) return null
        val fingerprint = encoded.substring(separator + 1)
        if (fingerprint.length != 64 || fingerprint.any { it !in '0'..'9' && it !in 'a'..'f' }) return null
        val rawID = try {
            Base64.getUrlDecoder().decode(encoded.substring(0, separator)).decodeToString()
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (rawID.isEmpty()) return null
        return ApprovalReference(rawID, fingerprint)
    }

    private fun approvalFingerprint(raw: JsonObject): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(canonicalJson(raw).toByteArray(StandardCharsets.UTF_8))
            .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

    private fun canonicalJson(element: JsonElement): String = when (element) {
        is JsonObject -> element.entries.sortedBy { it.key }.joinToString(prefix = "{", postfix = "}", separator = ",") {
            canonicalJson(JsonPrimitive(it.key)) + ":" + canonicalJson(it.value)
        }
        is JsonArray -> element.joinToString(prefix = "[", postfix = "]", separator = ",") { canonicalJson(it) }
        else -> element.toString()
    }

    private fun primitiveText(value: JsonElement?): String? {
        val primitive = value as? JsonPrimitive ?: return null
        if (primitive is JsonNull) return null
        return primitive.content.takeIf { it.isNotEmpty() }
    }

    private suspend fun enqueueText(server: OpenCodeServer, sessionID: String, text: String, phoneID: String?): String {
        val key = sessionKey(server, sessionID)
        // Record what was already waiting before the add. Text alone cannot identify the new row:
        // an identical prompt may already be queued, and this add may start before we read it.
        val before = codexPlusRequest(
            server = server,
            method = "GET",
            path = "/api/threads/$sessionID/queue",
            timeout = 30.seconds,
        ) as? JsonObject ?: throw OpenCodeClientError("The server returned an invalid Codex++ queue response.")
        val previousIDs = before.arrayField("items").mapNotNull { element ->
            (element as? JsonObject)?.fieldString("id")?.takeIf { it.isNotEmpty() }
        }.toSet()
        // User items that already exist before this send: a queue add can start at once, and its
        // echo must only ever alias a newly appeared item.
        val previousMessageIDs = userMessageIDs(readThreadSnapshot(server, sessionID), key)
        var queuedID: String? = null
        val data: JsonObject? = try {
            codexPlusRequest(
                server = server,
                method = "POST",
                path = "/api/threads/$sessionID/queue",
                body = JsonObject(mapOf("action" to JsonPrimitive("add"), "text" to JsonPrimitive(text))),
                timeout = 30.seconds,
            ) as? JsonObject
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: OpenCodeClientError) {
            // The add may have been applied even though its answer never arrived. One read
            // settles it; otherwise fail closed so no automatic retry can queue it twice.
            if (!error.mayHaveReachedServer) throw error
            queuedID = findNewQueuedID(readQueueItems(server, sessionID).orEmpty(), text, previousIDs)
            if (queuedID == null) throw queuedPromptUnconfirmed()
            null
        }
        // HTTP 200 means the desktop accepted the add. Its response can omit the row when the
        // prompt started at once, so absence from `items` is not a failure; one re-read only
        // tries to learn the desktop queue id.
        if (queuedID == null) {
            queuedID = findNewQueuedID(data?.arrayField("items").orEmpty(), text, previousIDs)
                ?: findNewQueuedID(readQueueItems(server, sessionID).orEmpty(), text, previousIDs)
        }
        val canonical = phoneID?.takeIf { it.isNotBlank() } ?: queuedID ?: "codexpp-${UUID.randomUUID()}"
        queuedID?.let { rememberQueueAlias(key, it, canonical) }
        // The echo may carry the queue id or another desktop id; alias it only to a user item that
        // appears after this send.
        rememberPendingPromptAlias(key, text, canonical, previousMessageIDs, previousIDs)
        return canonical
    }

    /** The queue rows, or null when that read failed: confirmation then stays unconfirmed. */
    private suspend fun readQueueItems(server: OpenCodeServer, sessionID: String): List<JsonElement>? =
        try {
            (codexPlusRequest(
                server = server,
                method = "GET",
                path = "/api/threads/$sessionID/queue",
                timeout = 30.seconds,
            ) as? JsonObject)?.arrayField("items")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: OpenCodeClientError) {
            null
        }

    private fun queuedPromptUnconfirmed(): OpenCodeClientError =
        OpenCodeClientError(
            "Codex++ did not confirm the queued prompt, so it was not submitted again. Check the desktop queue before retrying.",
            statusCode = 409,
        )

    /**
     * Posts one prompt after recording the user items already in the thread. Codex++ answers
     * HTTP 200 only after the desktop accepted `turn/start` or `turn/steer`, so a 200 is
     * delivery: no read-back is needed and the desktop echo is renamed later through a pending
     * alias. Only an ambiguous transport failure (the POST may have reached the desktop) reads
     * the thread back; a matching new user item confirms it, and any other unresolved outcome
     * fails closed (409) so no retry can submit the same prompt twice. Reports the id the
     * transcript will show for the prompt: the phone's own id when known, otherwise a generated
     * local id (or the desktop item id after an ambiguous read-back).
     */
    private suspend fun sendTextConfirmed(
        server: OpenCodeServer,
        sessionID: String,
        text: String,
        phoneMessageID: String?,
    ): String {
        // A failed snapshot happens before any POST: the prompt was never sent.
        val key = sessionKey(server, sessionID)
        val previousIDs = userMessageIDs(readThreadSnapshot(server, sessionID), key)
        var delivered = false
        try {
            sendText(server, sessionID, text)
            delivered = true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: OpenCodeClientError) {
            // A failure that cannot have reached the desktop is reported as it is: retrying it
            // is safe. Only an ambiguous outcome needs the read-back below.
            if (!error.mayHaveReachedServer) throw error
        }
        if (delivered) {
            // HTTP 200 is delivery. The desktop's user item may become visible later; the pending
            // alias renames its first matching echo to the phone's id without blocking the send.
            val phoneID = phoneMessageID?.takeIf { it.isNotBlank() } ?: "codexpp-${UUID.randomUUID()}"
            rememberPendingPromptAlias(key, text, phoneID, previousIDs)
            return phoneID
        }
        // Ambiguous transport failure: the POST may have been applied. Poll only the read side;
        // the POST is never replayed.
        repeat(PROMPT_CONFIRMATION_POLLS) { poll ->
            val view = try {
                // A plain GET is enough to confirm arrival. Reusing the stream read here would
                // open and close a WebSocket (with TLS + a desktop snapshot) on every poll.
                readThreadSnapshot(server, sessionID)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: OpenCodeClientError) {
                throw promptSendUnconfirmed()
            }
            // A new matching item confirms the prompt landed, including after an interrupted POST
            // whose response was lost. The POST itself is never replayed, so an identical prompt
            // written concurrently on the desktop can at worst be attributed to this send; it is
            // never duplicated by this client.
            findNewUserMessageID(view, text, previousIDs, key)?.let { found ->
                if (phoneMessageID == null || found == phoneMessageID) return found
                rememberPromptAlias(key, found, phoneMessageID)
                return phoneMessageID
            }
            if (poll + 1 < PROMPT_CONFIRMATION_POLLS) delay(PROMPT_CONFIRMATION_DELAY)
        }
        throw promptSendUnconfirmed()
    }

    /** A read-only thread view for confirmation; never touches the stream baseline. */
    private suspend fun readThreadSnapshot(server: OpenCodeServer, sessionID: String): ThreadView {
        val data = codexPlusRequest(server, "GET", "/api/threads/$sessionID", timeout = 60.seconds) as? JsonObject
            ?: throw OpenCodeClientError("The server returned an invalid Codex++ thread view.")
        return parseThreadView(data, sessionID)
    }

    private fun userMessageIDs(view: ThreadView, key: String): Set<String> {
        val ids = mutableSetOf<String>()
        for (turn in view.turns) {
            for ((index, raw) in turn.items.withIndex()) {
                if (raw.fieldString("type") in USER_MESSAGE_TYPES) ids += itemID(turn, index, raw, key)
            }
        }
        return ids
    }

    /** The newest user item with this text that was not already in the thread before the send. */
    private fun findNewUserMessageID(view: ThreadView, text: String, previousIDs: Set<String>, key: String): String? {
        for (turn in view.turns.asReversed()) {
            for ((index, raw) in turn.items.withIndex().reversed()) {
                if (raw.fieldString("type") !in USER_MESSAGE_TYPES || raw.fieldString("text")?.trim() != text.trim()) continue
                val id = itemID(turn, index, raw, key)
                if (id !in previousIDs) return id
            }
        }
        return null
    }

    /** Fail closed: the desktop may hold the prompt, and a replay could add a second copy. */
    private fun promptSendUnconfirmed(): OpenCodeClientError =
        OpenCodeClientError(
            "Codex++ did not confirm that the prompt arrived, so it was not sent again. Check the desktop thread before retrying.",
            statusCode = 409,
        )

    private val USER_MESSAGE_TYPES = setOf("userMessage", "steeringUserMessage")

    private fun findNewQueuedID(items: List<JsonElement>, text: String, previousIDs: Set<String>): String? {
        for (element in items.asReversed()) {
            val item = element as? JsonObject ?: continue
            // Desktop trims queued text before storing it; compare the same normalized form.
            if (item.fieldString("text")?.trim() == text.trim()) {
                val id = item.fieldString("id")?.takeIf { it.isNotEmpty() }
                if (id != null && id !in previousIDs) return id
            }
        }
        return null
    }

    suspend fun interrupt(server: OpenCodeServer, sessionID: String): Boolean {
        requireRole(server, "message")
        codexPlusRequest(server, "POST", "/api/threads/$sessionID/interrupt", timeout = 20.seconds)
        return true
    }

    /** The desktop queue rows; queued rows are all plain queued text. */
    suspend fun pendingInputs(server: OpenCodeServer, sessionID: String): List<OpenCodePendingInput> {
        val key = sessionKey(server, sessionID)
        val data = codexPlusRequest(
            server = server,
            method = "GET",
            path = "/api/threads/$sessionID/queue",
            timeout = 30.seconds,
        ) as? JsonObject ?: throw OpenCodeClientError("The server returned an invalid Codex++ queue response.")
        return data.arrayField("items").mapNotNull { element ->
            val item = element as? JsonObject ?: return@mapNotNull null
            val rawID = item.fieldString("id")?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val text = item.fieldString("text").orEmpty()
            val aliased = aliasedID(key, rawID)
            val id = if (aliased == rawID) aliasQueueRowFromPending(key, rawID, text) ?: rawID else aliased
            OpenCodePendingInput(
                id = id,
                text = text,
                delivery = OpenCodeDelivery.Queue,
            )
        }
    }

    suspend fun cancelPendingInput(server: OpenCodeServer, sessionID: String, inputID: String) {
        queueMutation(server, sessionID, "delete", id = queueIDFor(sessionKey(server, sessionID), inputID))
    }

    suspend fun setPendingInputDelivery(
        server: OpenCodeServer,
        sessionID: String,
        inputID: String,
        delivery: OpenCodeDelivery,
    ) {
        // The desktop queue has no per-row delivery flag: every row is already queued, so only
        // "start it now" (steer) changes anything, and that is a full-control operation.
        if (delivery == OpenCodeDelivery.Queue) return
        queueMutation(server, sessionID, "start", id = queueIDFor(sessionKey(server, sessionID), inputID))
    }

    /**
     * Mutates one row of the desktop queue through `POST /api/threads/{id}/queue`. Desktop
     * permissions only allow `add` for message pairings; `start`, `update`, `delete` and
     * `reorder` need full control, so they are refused here before any request is sent.
     */
    suspend fun queueMutation(
        server: OpenCodeServer,
        sessionID: String,
        action: String,
        id: String? = null,
        text: String? = null,
        ids: List<String>? = null,
    ): JsonObject {
        if (action !in QUEUE_ACTIONS) throw codexPlusUnsupported("This Codex++ queue operation is not supported on Android.")
        if (action == "add") {
            requireRole(server, "message")
        } else {
            requireFullControl(server)
        }
        val key = sessionKey(server, sessionID)
        val desktopID = id?.let { queueIDFor(key, it) }
        val desktopIDs = ids?.map { queueIDFor(key, it) }
        val body = buildMap<String, JsonElement> {
            put("action", JsonPrimitive(action))
            when (action) {
                "add" -> put("text", JsonPrimitive(text.orEmpty()))
                "update" -> {
                    put("id", JsonPrimitive(desktopID.orEmpty()))
                    put("text", JsonPrimitive(text.orEmpty()))
                }
                "delete", "start" -> put("id", JsonPrimitive(desktopID.orEmpty()))
                "reorder" -> put("ids", JsonArray((desktopIDs ?: emptyList()).map { JsonPrimitive(it) }))
            }
        }
        return codexPlusRequest(
            server = server,
            method = "POST",
            path = "/api/threads/$sessionID/queue",
            body = JsonObject(body),
            timeout = 30.seconds,
        ) as? JsonObject ?: throw OpenCodeClientError("The server returned an invalid Codex++ queue response.")
    }

    /**
     * Fetches one image a thread's messages reference, through the documented authenticated route
     * `GET /api/threads/{id}/image?path=...` (Bearer auth, no token in the URL). Throws
     * [OpenCodeClientError] with the HTTP status on failure so the media layer can tell a missing
     * image (404/400) from a transient failure.
     */
    suspend fun loadThreadImage(
        server: OpenCodeServer,
        sessionID: String,
        path: String,
        source: String? = null,
    ): ByteArray {
        if (sessionID.isBlank() || path.isBlank()) {
            throw OpenCodeClientError("This Codex++ image reference is incomplete.", statusCode = 404)
        }
        if (!looksLikeImagePath(path) || path.contains("://")) {
            // The desktop route only serves the bitmap extensions it registered; never ask it
            // for anything else (or an external URL that is not a local thread image at all).
            throw OpenCodeClientError("This Codex++ image type is not available on the phone.", statusCode = 400)
        }
        return codexPlusBytes(
            server = server,
            path = "/api/threads/$sessionID/image",
            query = listOf("path" to path),
            timeout = 60.seconds,
            source = source,
        )
    }

    /**
     * Waits for the thread's run to settle: polls until the thread is no longer active. A freshly
     * posted message can still read idle for a moment, so an idle answer only counts after the
     * run was seen active, or after several consecutive idle polls.
     *
     * Concurrent waiters for one thread share a single poller: the send flow, composer commands
     * and the background activity wait all ask the same question about the same run.
     */
    suspend fun waitForIdle(server: OpenCodeServer, sessionID: String) {
        idleWaitLocks.computeIfAbsent(sessionKey(server, sessionID)) { Mutex() }.withLock {
            waitForIdlePolling(server, sessionID)
        }
    }

    private suspend fun waitForIdlePolling(server: OpenCodeServer, sessionID: String) {
        val pollInterval = 500.milliseconds
        val maxPolls = (20.minutes.inWholeMilliseconds / pollInterval.inWholeMilliseconds).toInt()
        var sawActive = false
        var idlePolls = 0
        var polls = 0
        var transientFailures = 0
        while (currentCoroutineContext().isActive && polls < maxPolls) {
            val active = try {
                threadReadsActive(server, sessionID)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: OpenCodeClientError) {
                // A poll cut off after the request went out (a mid-response TLS failure, say)
                // asks again; an answer that never reached the server ends the wait as before.
                transientFailures += 1
                if (!error.mayHaveReachedServer || transientFailures >= 3) throw error
                delay(pollInterval)
                continue
            }
            transientFailures = 0
            if (active) {
                sawActive = true
                idlePolls = 0
            } else {
                idlePolls += 1
                if (sawActive || idlePolls >= 3) return
            }
            polls += 1
            delay(pollInterval)
        }
    }

    /**
     * Whether the thread reads active, from the thread list's `status` — the same field the
     * live events use for ExecutionStarted/Ended. The list is a few kilobytes where the thread
     * view carries the whole thread. A thread missing from the list page falls back to the view.
     */
    private suspend fun threadReadsActive(server: OpenCodeServer, sessionID: String): Boolean {
        val page = requestThreadPage(server)
        val row = page.rows.firstOrNull { it.session.id == sessionID }
        return row?.active ?: (requestThreadView(server, sessionID).runtime == "active")
    }

    suspend fun defaultDirectory(server: OpenCodeServer): String? =
        homeSnapshot(server).defaultDirectory

    fun events(server: OpenCodeServer): Flow<OpenCodeServerEvent> = channelFlow {
        val liveUpdates = Channel<String>(Channel.UNLIMITED)
        val unregisterLiveEvents = registerLiveEvents(server.persistenceID) { sessionID ->
            liveUpdates.trySend(sessionID)
        }
        suspend fun publish(event: OpenCodeServerEvent) {
            send(event)
            // channelFlow buffers sends, so yield lets a collector that took its last event cancel
            // this loop before it starts another long poll.
            yield()
        }
        val livePump = launch {
            for (sessionID in liveUpdates) {
                publish(OpenCodeServerEvent.MessageInvalidated(sessionID))
            }
        }
        try {
            var cursor: String? = null
            var previous: Map<String, ThreadRow>? = null
            while (currentCoroutineContext().isActive) {
                val known = previous
                if (known == null) {
                    val initialChanges = codexPlusRequest(server, "GET", "/api/changes") as? JsonObject
                        ?: throw OpenCodeClientError("The server returned an invalid Codex++ change response.")
                    val nextCursor = initialChanges.fieldString("cursor") ?: cursor
                    // Deletion is inferred by diffing snapshots, so the snapshot must cover every
                    // thread-list page; an unseen row on page 2 is not a deleted thread.
                    previous = requestEventThreadRows(server).associateBy { it.session.id }
                    // Commit only after the matching thread snapshot was read successfully.
                    cursor = nextCursor
                    publish(OpenCodeServerEvent.Connected)
                    continue
                }
                val query = buildList {
                    cursor?.let { add("since" to it) }
                }
                // Foreground poll: no `idle=1`, so the desktop holds the request for its normal
                // window (~14s). The 20s client timeout covers that hold; the background idle
                // variant (40s server hold) is reserved for a future background worker.
                val data = codexPlusRequest(
                    server = server,
                    method = "GET",
                    path = "/api/changes",
                    query = query,
                    timeout = 20.seconds,
                    longPoll = true,
                ) as? JsonObject ?: throw OpenCodeClientError("The server returned an invalid Codex++ change response.")
                val nextCursor = data.fieldString("cursor") ?: cursor
                if (data.boolField("changed") != true) {
                    cursor = nextCursor
                    continue
                }
                val next = requestEventThreadRows(server).associateBy { it.session.id }
                // Changed polls also refresh pending approvals through the existing attention path.
                // The change cursor is committed only after this reconciliation has succeeded.
                publish(OpenCodeServerEvent.AttentionChanged(null))
                for ((id, row) in next) {
                    val old = known[id]
                    if (old == null) {
                        // Archived rows are kept in the snapshot only to tell archiving apart from
                        // deletion. A thread first seen archived is not announced as newly created;
                        // its later unarchive emits SessionArchiveChanged for the snapshot refresh.
                        if (!row.session.isArchived) publish(OpenCodeServerEvent.SessionCreated(id, null))
                    } else {
                        if (old.session.serverTitle != row.session.serverTitle) {
                            publish(OpenCodeServerEvent.SessionRenamed(id, row.session.title))
                        }
                        if (old.session.directory != row.session.directory) {
                            publish(OpenCodeServerEvent.SessionMoved(id, row.session.directory))
                        }
                        if (old.session.isArchived != row.session.isArchived) {
                            publish(OpenCodeServerEvent.SessionArchiveChanged(id, row.session.isArchived))
                        }
                        if (old.active != row.active) {
                            publish(
                                if (row.active) OpenCodeServerEvent.ExecutionStarted(id)
                                else OpenCodeServerEvent.ExecutionEnded(id),
                            )
                        }
                    }
                    val newlyVisible = old == null && !row.session.isArchived
                    if (newlyVisible || (old != null && (row.active || old.session.updatedAt != row.session.updatedAt))) {
                        publish(OpenCodeServerEvent.MessageInvalidated(id))
                    }
                }
                for (id in known.keys - next.keys) publish(OpenCodeServerEvent.SessionDeleted(id))
                previous = next
                cursor = nextCursor
            }
        } finally {
            unregisterLiveEvents()
            livePump.cancel()
            liveUpdates.close()
        }
    }

    private suspend fun sendText(server: OpenCodeServer, sessionID: String, text: String) {
        codexPlusRequest(
            server = server,
            method = "POST",
            path = "/api/threads/$sessionID/messages",
            body = JsonObject(mapOf("text" to JsonPrimitive(text))),
            timeout = 30.seconds,
        )
    }

    private suspend fun requireRole(server: OpenCodeServer, role: String) {
        if (server.codexPlusAllows(role)) return
        val message = when (role) {
            "message" -> "This Codex++ pairing only allows viewing conversations."
            else -> "This Codex++ pairing does not have full control for this action. Switch this phone to full control in Codex++ and try again."
        }
        throw OpenCodeClientError(message = message, statusCode = 403)
    }

    private suspend fun requireFullControl(server: OpenCodeServer) {
        if (server.codexPlusAllows("full")) return
        throw OpenCodeClientError(
            message = "Changing the desktop queue (start, edit, delete, reorder) requires full control. " +
                "Switch this phone to full control in Codex++, or only add new queued messages.",
            statusCode = 403,
        )
    }

    private suspend fun requestThreadPage(
        server: OpenCodeServer,
        query: String? = null,
        cursor: String? = null,
        archived: Boolean = false,
    ): ThreadPage {
        val parameters = buildList {
            add("archived" to if (archived) "true" else "false")
            query?.takeIf { it.isNotEmpty() }?.let { add("query" to it) }
            cursor?.takeIf { it.isNotEmpty() }?.let { add("cursor" to it) }
        }
        val data = codexPlusRequest(server, "GET", "/api/threads", query = parameters) as? JsonObject
            ?: throw OpenCodeClientError("The server returned an invalid Codex++ thread list.")
        val rows = data.arrayField("threads").mapNotNull { element ->
            val raw = element as? JsonObject ?: return@mapNotNull null
            val session = threadSession(server, raw) ?: return@mapNotNull null
            ThreadRow(raw, session, raw.fieldString("status") == "active")
        }
        return ThreadPage(rows, data.fieldString("nextCursor")?.takeIf { it.isNotEmpty() })
    }

    /**
     * Every thread-list row across all pages. Used where the caller diffs snapshots (deletion,
     * renames, execution state); a single page is only a window of the full list.
     */
    private suspend fun requestAllThreadRows(
        server: OpenCodeServer,
        query: String? = null,
        archived: Boolean = false,
    ): List<ThreadRow> {
        val rows = LinkedHashMap<String, ThreadRow>()
        val seenCursors = HashSet<String>()
        var cursor: String? = null
        var pages = 0
        while (true) {
            val page = requestThreadPage(server, query = query, cursor = cursor, archived = archived)
            for (row in page.rows) rows[row.session.id] = row
            val next = page.nextCursor?.takeIf { it.isNotEmpty() } ?: break
            if (!seenCursors.add(next) || ++pages > MAX_THREAD_LIST_PAGES) {
                throw OpenCodeClientError("Codex++ repeated a thread-list page cursor.")
            }
            cursor = next
        }
        return rows.values.toList()
    }

    /**
     * Every thread in both archive dimensions. `GET /api/threads` defaults to `archived=false`, so
     * diffing only that list would mistake a thread archived on the desktop for a deleted one (and
     * would never see it unarchived). The archive flag travels on each row so callers can emit the
     * right transition; a thread is deleted only when it is absent from both lists.
     */
    private suspend fun requestEventThreadRows(server: OpenCodeServer): List<ThreadRow> {
        val rows = LinkedHashMap<String, ThreadRow>()
        for (row in requestAllThreadRows(server, archived = false)) rows[row.session.id] = row
        for (row in requestAllThreadRows(server, archived = true)) rows[row.session.id] = row
        return rows.values.toList()
    }

    /**
     * Reads the thread view once per thread while a read is in flight; a caller that gives up
     * only stops waiting. Nothing is cached: once the read completes, the next caller reads again.
     */
    @Suppress("LateinitUsage")
    private suspend fun requestThreadView(server: OpenCodeServer, sessionID: String): ThreadView {
        val key = sessionKey(server, sessionID)
        while (true) {
            threadViewReads[key]?.let { return it.await() }
            val dependencies = DependencyValues.current
            lateinit var started: Deferred<ThreadView>
            started = sharedReads.async(
                dependencies.asContextElement(),
                start = CoroutineStart.LAZY,
            ) {
                try {
                    readThreadView(server, sessionID)
                } finally {
                    threadViewReads.remove(key, started)
                }
            }
            val raced = threadViewReads.putIfAbsent(key, started)
            if (raced == null) {
                started.start()
                return started.await()
            }
            started.cancel()
        }
    }

    private suspend fun readThreadView(server: OpenCodeServer, sessionID: String): ThreadView {
        val key = sessionKey(server, sessionID)
        if (liveEnabled(server)) {
            readLiveThreadView(server, sessionID, key)?.let { return it }
        }
        if (server.persistenceID in unsupportedLiveServers) {
            return readThreadViewFull(server, sessionID, key, unusableStream = true)
        }
        val baseline = synchronized(threadSyncLock) { threadSyncBaselines[key] }
        val stream = readCodexPlusThreadFrame(server, sessionID, baseline)
        val streamed = stream.accepted
        if (streamed != null) {
            synchronized(threadSyncLock) { threadSyncBaselines[key] = streamed.baseline }
            return projectThreadView(streamed.data, sessionID, "stream", key)
        }
        // The stream could not deliver a validated frame: read the full view.
        if (stream.unusable) synchronized(threadSyncLock) { threadSyncBaselines.remove(key) }
        return readThreadViewFull(server, sessionID, key, stream.unusable)
    }

    /**
     * Reads a full thread view and reseeds (or clears) the held baseline. This is also the
     * fallback after a persistent stream is unsupported or times out, so no resume cursor from the
     * previous in-memory view survives a full refresh.
     */
    private suspend fun readThreadViewFull(
        server: OpenCodeServer,
        sessionID: String,
        key: String,
        unusableStream: Boolean,
    ): ThreadView {
        val data = codexPlusRequest(
            server,
            "GET",
            "/api/threads/$sessionID",
            query = listOf("viewer" to "1", "sync" to "1"),
            timeout = 60.seconds,
        ) as? JsonObject ?: throw OpenCodeClientError("The server returned an invalid Codex++ thread view.")
        val seeded = CodexPlusThreadSync.baselineFromView(data, sessionID)
        AppLog.network.info {
            "codex++ thread view: sync baseline ${if (seeded != null) "seeded" else "absent"}"
        }
        synchronized(threadSyncLock) {
            when {
                seeded != null -> threadSyncBaselines[key] = seeded
                unusableStream -> threadSyncBaselines.remove(key)
                // Transient stream failure: keep the old baseline; the server re-validates `have`
                // and answers a mismatch with a full view instead of merging.
            }
        }
        return projectThreadView(data, sessionID, "get", key)
    }

    private suspend fun readLiveThreadView(server: OpenCodeServer, sessionID: String, key: String): ThreadView? {
        val live = ensureLiveThread(server, sessionID)
        live.authError()?.let { error ->
            removeLiveThread(server, sessionID, live)
            throw error
        }
        if (live.isUnsupported()) {
            AppLog.network.info { "codex++ thread read: live unsupported; using HTTP" }
            unsupportedLiveServers.add(server.persistenceID)
            removeLiveThread(server, sessionID, live)
            return null
        }
        live.latestAccepted()?.let { accepted ->
            AppLog.network.info { "codex++ thread read: live socket cached seq=${accepted.seq}" }
            return projectThreadView(accepted.data, sessionID, "stream-live", key)
        }
        return when (val first = live.awaitFirst(60.seconds)) {
            is CodexPlusLiveWait.Accepted -> {
                AppLog.network.info { "codex++ thread read: live socket first seq=${first.accepted.seq}" }
                projectThreadView(first.accepted.data, sessionID, "stream-live", key)
            }
            is CodexPlusLiveWait.Auth -> {
                AppLog.network.info { "codex++ thread read: live socket auth failed" }
                removeLiveThread(server, sessionID, live)
                throw first.error
            }
            CodexPlusLiveWait.Unsupported -> {
                AppLog.network.info { "codex++ thread read: live socket unsupported; using HTTP" }
                unsupportedLiveServers.add(server.persistenceID)
                removeLiveThread(server, sessionID, live)
                null
            }
            CodexPlusLiveWait.TimedOut -> {
                AppLog.network.info { "codex++ thread read: live socket timed out; using HTTP" }
                removeLiveThread(server, sessionID, live)
                null
            }
        }
    }

    private fun liveEnabled(server: OpenCodeServer): Boolean {
        if (server.persistenceID in unsupportedLiveServers) return false
        return synchronized(liveThreadLock) {
            (liveEventSubscribers[server.persistenceID] ?: 0) > 0
        }
    }

    private fun ensureLiveThread(server: OpenCodeServer, sessionID: String): CodexPlusThreadLive {
        val serverID = server.persistenceID
        synchronized(liveThreadLock) {
            val current = liveByServer[serverID]
            if (current != null && current.sessionID == sessionID) return current
            if (current != null) {
                liveByServer.remove(serverID, current)
                synchronized(threadSyncLock) {
                    threadSyncBaselines.remove("${serverID}|${current.sessionID}")
                }
                current.close()
            }
            val key = sessionKey(server, sessionID)
            val initial = synchronized(threadSyncLock) { threadSyncBaselines[key] }
            val live = CodexPlusThreadLive(
                server = server,
                sessionID = sessionID,
                initialBaseline = initial,
                context = DependencyValues.current.asContextElement(),
                onAccepted = { accepted ->
                    rememberCodexPlusRole(server, accepted.data)
                    synchronized(threadSyncLock) { threadSyncBaselines[key] = accepted.baseline }
                    notifyLiveInvalidated(serverID, sessionID)
                },
                onAuthError = { notifyLiveInvalidated(serverID, sessionID) },
                onUnsupported = { notifyLiveInvalidated(serverID, sessionID) },
            )
            liveByServer[serverID] = live
            live.start()
            return live
        }
    }

    private fun removeLiveThread(server: OpenCodeServer, sessionID: String, live: CodexPlusThreadLive) {
        synchronized(liveThreadLock) {
            if (liveByServer[server.persistenceID] === live) liveByServer.remove(server.persistenceID)
        }
        synchronized(threadSyncLock) {
            threadSyncBaselines.remove(sessionKey(server, sessionID))
        }
        live.close()
    }

    private fun stopLiveThread(serverID: String) {
        val live = synchronized(liveThreadLock) { liveByServer.remove(serverID) } ?: return
        synchronized(threadSyncLock) {
            threadSyncBaselines.remove("${serverID}|${live.sessionID}")
        }
        live.close()
    }

    private fun notifyLiveInvalidated(serverID: String, sessionID: String) {
        liveInvalidationListeners[serverID]?.forEach { listener ->
            runCatching { listener(sessionID) }
        }
    }

    private fun registerLiveEvents(
        serverID: String,
        listener: (String) -> Unit,
    ): () -> Unit {
        val listeners = liveInvalidationListeners.computeIfAbsent(serverID) { CopyOnWriteArrayList() }
        listeners.add(listener)
        synchronized(liveThreadLock) {
            val previous = liveEventSubscribers[serverID] ?: 0
            if (previous == 0) unsupportedLiveServers.remove(serverID)
            liveEventSubscribers[serverID] = previous + 1
        }
        return {
            listeners.remove(listener)
            if (listeners.isEmpty()) liveInvalidationListeners.remove(serverID, listeners)
            val shouldStop = synchronized(liveThreadLock) {
                val remaining = (liveEventSubscribers[serverID] ?: 1) - 1
                if (remaining <= 0) {
                    liveEventSubscribers.remove(serverID)
                    true
                } else {
                    liveEventSubscribers[serverID] = remaining
                    false
                }
            }
            if (shouldStop) stopLiveThread(serverID)
        }
    }

    /**
     * Turns a validated view body into the [ThreadView] the adapter works with. Session effects run
     * on the main dispatcher and a thread view can be many megabytes of JSON, so the projection
     * (and the debug digest) happens off it.
     */
    private suspend fun projectThreadView(data: JsonObject, sessionID: String, source: String, key: String): ThreadView =
        withContext(Dispatchers.Default) {
            val view = parseThreadView(data, sessionID)
            logThreadViewDigest(view, source, key)
            view
        }

    /**
     * Debug-only diagnostic for recovery tests: a truncated SHA-256 over the projected transcript
     * ids and text, plus counts. Never logs transcript text; release builds skip it entirely.
     */
    private fun logThreadViewDigest(view: ThreadView, source: String, key: String) {
        AppLog.network.debug {
            val items = view.turns.flatMap { transcriptItems(it, key = key) }
            val digest = MessageDigest.getInstance("SHA-256")
            var chars = 0
            for (item in items) {
                val kindAndText = when (item) {
                    is OpenCodeTranscriptItem.UserText -> "user:${item.text}"
                    is OpenCodeTranscriptItem.AssistantMarkdown -> "agent:${item.text}"
                    is OpenCodeTranscriptItem.Reasoning -> "reasoning:${item.text}"
                    is OpenCodeTranscriptItem.Info -> "info:${item.text}"
                    else -> "item:$item"
                }
                chars += kindAndText.length
                digest.update(item.id.toByteArray(StandardCharsets.UTF_8))
                digest.update(0)
                digest.update(kindAndText.toByteArray(StandardCharsets.UTF_8))
                digest.update(0)
            }
            val hash = digest.digest().take(8).joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
            "codex++ thread view: source=$source runtime=${view.runtime ?: "-"} turns=${view.turns.size} items=${items.size} chars=$chars digest=$hash"
        }
    }

    private fun parseThreadView(data: JsonObject, sessionID: String): ThreadView {
        // Live desktop views carry turnHistory.history; older or disk views only have turns.
        val turnHistory = data["turnHistory"] as? JsonObject
        val rawTurns = turnHistory?.arrayField("history") ?: data.arrayField("turns")
        val turns = rawTurns.mapIndexedNotNull { index, element -> parseTurn(element, index) }
        val controls = data["controls"] as? JsonObject
        return ThreadView(
            threadId = data.fieldString("threadId") ?: sessionID,
            title = data.fieldString("title")?.trimmedWhitespace()?.ifEmpty { null },
            preview = null,
            cwd = data.fieldString("cwd").orEmpty(),
            model = parseModelRef(data.fieldString("model")),
            effort = controls?.fieldString("effort")?.trimmedWhitespace()?.ifEmpty { null },
            permissionMode = controls?.fieldString("permissionMode")?.trimmedWhitespace()?.ifEmpty { null },
            runtime = runtimeOf(data),
            truncatedTurns = data.longField("truncatedTurns")?.toInt() ?: 0,
            earlierCursor = data.fieldString("earlierCursor")?.takeIf { it.isNotEmpty() },
            turns = turns,
            requests = data.arrayField("requests").mapNotNull { it as? JsonObject },
        )
    }

    private fun threadSession(server: OpenCodeServer, raw: JsonObject): OpenCodeSession? {
        val id = raw.fieldString("id") ?: return null
        val title = raw.fieldString("title")?.trimmedWhitespace()?.ifEmpty { null }
        val preview = raw.fieldString("preview")?.trimmedWhitespace()?.ifEmpty { null }
        val cwd = raw.fieldString("cwd").orEmpty()
        val archived = raw.boolField("archived") == true
        val updated = instant(raw["updatedAt"])
        val key = sessionKey(server, id)
        val known = knownSessions[key]
        // A thread list row carries no permission mode and no reasoning effort. Keep what a
        // thread view last reported for the same model, so a list refresh (Home's reconnect
        // snapshot) does not drop the composer's agent back to the first preset.
        val rowModel = parseModelRef(raw.fieldString("model"))
        val knownModel = known?.model
        val model = when {
            rowModel == null -> knownModel
            knownModel != null && knownModel.sameModel(rowModel) -> rowModel.copy(variant = knownModel.variant)
            else -> rowModel
        }
        val session = OpenCodeSession(
            id = id,
            serverTitle = title ?: SessionTitle.placeholder,
            projectID = projectId(cwd),
            directory = cwd,
            updatedAt = updated,
            model = model,
            agent = known?.agent,
            firstPrompt = SessionTitle.preview(preview ?: ""),
            archivedMilliseconds = if (archived) updated.toEpochMilli() else null,
        )
        knownSessions[key] = session
        return session
    }

    private fun parseTurn(element: JsonElement, index: Int): CodexTurn? {
        val raw = element as? JsonObject ?: return null
        val id = raw.fieldString("turnId") ?: raw.fieldString("id") ?: "turn-$index"
        return CodexTurn(
            id = id,
            items = raw.arrayField("items").mapNotNull { it as? JsonObject },
            error = turnErrorMessage(raw["error"]),
            status = raw.fieldString("status"),
        )
    }

    private fun itemID(turn: CodexTurn, index: Int, raw: JsonObject, key: String? = null): String {
        val rawID = raw.fieldString("id")?.takeIf { it.isNotEmpty() } ?: "${turn.id}:item:$index"
        return aliasedID(key, rawID)
    }

    private fun transcriptItems(turn: CodexTurn, only: Pair<Int, JsonObject>? = null, key: String? = null): List<OpenCodeTranscriptItem> {
        val items = mutableListOf<OpenCodeTranscriptItem>()
        val entries = if (only != null) listOf(only) else turn.items.withIndex().map { it.index to it.value }
        val threadID = key?.substringAfterLast('|')?.takeIf { it.isNotEmpty() }
        for ((index, raw) in entries) {
            val rawID = raw.fieldString("id")?.takeIf { it.isNotEmpty() } ?: "${turn.id}:item:$index"
            val type = raw.fieldString("type")
            if (key != null && type in USER_MESSAGE_TYPES && aliasedID(key, rawID) == rawID) {
                // A 200-accepted prompt's echo may appear on any later transcript read; rename it
                // to the phone's own id so the optimistic bubble and its echo stay one row.
                consumePendingPromptAlias(key, rawID, raw.fieldString("text") ?: userText(raw))
            }
            val id = itemID(turn, index, raw, key)
            when (type) {
                "userMessage", "steeringUserMessage" -> {
                    items += OpenCodeTranscriptItem.UserText(id, userText(raw))
                    val attachments = userAttachments(raw)
                    val images = attachments.mapIndexedNotNull { imageIndex, attachment ->
                        imageAttachment(id, imageIndex, attachment, threadID)
                    }
                    val files = attachments.mapIndexedNotNull { fileIndex, attachment ->
                        if (attachmentImageKind(attachment) != null) return@mapIndexedNotNull null
                        val path = attachment.fieldString("path") ?: attachment.fieldString("fsPath")
                        val name = attachment.fieldString("name") ?: attachment.fieldString("label") ?: path?.let(::fileName) ?: "Attachment"
                        OpenCodeTranscriptFile(
                            id = "$id:file:$fileIndex",
                            name = name,
                            mime = attachment.fieldString("mime") ?: "application/octet-stream",
                            path = path,
                            // Codex++ serves no stock file reads to phones; show the card, never fetch.
                            isUnavailable = true,
                        )
                    }
                    if (images.isNotEmpty()) items += OpenCodeTranscriptItem.UserImages("$id:images", images)
                    if (files.isNotEmpty()) items += OpenCodeTranscriptItem.UserFiles("$id:files", files)
                }
                "agentMessage" -> {
                    val text = userText(raw)
                    if (text.isNotEmpty()) {
                        items += OpenCodeTranscriptItem.AssistantMarkdown(
                            id = id,
                            text = text,
                            inProgress = raw.fieldString("status") in setOf("inProgress", "streaming"),
                        )
                    }
                }
                "reasoning" -> {
                    val text = userText(raw).trim()
                    if (text.isNotEmpty()) {
                        items += OpenCodeTranscriptItem.Reasoning(
                            id = id,
                            text = text,
                            inProgress = raw.fieldString("status") in setOf("inProgress", "streaming"),
                        )
                    }
                }
                "commandExecution" -> items += OpenCodeTranscriptItem.Tool(id, commandTool(id, raw))
                "fileChange" -> items += OpenCodeTranscriptItem.Tool(id, fileChangeTool(id, raw))
                "webSearch" -> items += OpenCodeTranscriptItem.Tool(id, webSearchTool(id, raw))
                "modelChanged" -> {
                    val toModel = raw.fieldString("toModel")?.trimmedWhitespace()?.ifEmpty { null }
                    val model = parseModelRef(toModel)
                    items += if (model != null) {
                        OpenCodeTranscriptItem.ModelSwitch(id = id, model = model, previous = null, name = toModel)
                    } else {
                        OpenCodeTranscriptItem.Info(id, "Model changed")
                    }
                }
                "contextCompaction" -> items += OpenCodeTranscriptItem.Compaction(id)
                "userInputResponse" -> if (answeredQuestion(raw)) {
                    items += OpenCodeTranscriptItem.Info(id, "Answered a question")
                }
                else -> Unit
            }
        }
        if (only == null) {
            // The desktop normalizes turn failures to `{ message, details, kind }`; older or
            // minimal records only carry `status`. An explicit error always wins over the status.
            val failure = turn.error?.takeIf { it.isNotBlank() }?.let { message ->
                OpenCodeRunError(type = "codexplus", message = message)
            } ?: when (turn.status) {
                "interrupted" -> OpenCodeRunError(type = "aborted", message = "Interrupted")
                "failed" -> OpenCodeRunError(type = "codexplus", message = "The turn failed.")
                else -> null
            }
            failure?.let { error ->
                items += OpenCodeTranscriptItem.RunError(id = "${turn.id}:error", error = error)
            }
        }
        return items
    }

    private fun webSearchTool(id: String, raw: JsonObject): OpenCodeToolCall {
        val query = raw.fieldString("query").orEmpty()
        return OpenCodeToolCall(
            callID = raw.fieldString("id") ?: "$id:call",
            name = "web_search",
            status = OpenCodeToolCall.Status.Completed,
            input = OpenCodeJSONValue.Object(mapOf("query" to OpenCodeJSONValue.Str(query))),
            output = emptyList(),
            metadata = emptyMap(),
        )
    }

    /** Mirrors the desktop's `answeredQuestion`: `completed` when present, else non-empty or absent answers. */
    private fun answeredQuestion(raw: JsonObject): Boolean {
        val completed = raw["completed"] as? JsonPrimitive
        if (completed != null && completed !is JsonNull) {
            completed.booleanOrNull?.let { return it }
        }
        val answers = raw["answers"]
        if (answers == null || answers is JsonNull) return true
        return when (answers) {
            is JsonObject -> answers.isNotEmpty()
            is JsonArray -> answers.isNotEmpty()
            is JsonPrimitive -> answers.contentOrNull?.isNotEmpty() == true
            else -> true
        }
    }

    /**
     * The attachment cards of a user message: its stored `attachments` plus the `localImage`,
     * `image` and `mention` input parts the desktop lists separately (same merge as its view).
     */
    private fun userAttachments(raw: JsonObject): List<JsonObject> {
        val attachments = raw.arrayField("attachments").mapNotNull { it as? JsonObject }.toMutableList()
        val parts = ((raw["content"] ?: raw["input"]) as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        for (part in parts) {
            val mapped: JsonObject = when (part.fieldString("type")) {
                "localImage" -> {
                    val path = part.fieldString("path") ?: continue
                    JsonObject(
                        mapOf(
                            "kind" to JsonPrimitive("image"),
                            "path" to JsonPrimitive(path),
                            "name" to JsonPrimitive(part.fieldString("name") ?: fileName(path)),
                        ),
                    )
                }
                "image" -> {
                    val url = part.fieldString("url") ?: part.fieldString("imageUrl") ?: continue
                    JsonObject(mapOf("kind" to JsonPrimitive("image"), "url" to JsonPrimitive(url)))
                }
                "mention" -> {
                    val path = part.fieldString("path") ?: continue
                    JsonObject(
                        mapOf(
                            "kind" to JsonPrimitive("file"),
                            "path" to JsonPrimitive(path),
                            "name" to JsonPrimitive(part.fieldString("name") ?: fileName(path)),
                        ),
                    )
                }
                else -> continue
            }
            val partPath = mapped.fieldString("path")
            val partUrl = mapped.fieldString("url")
            val existing = attachments.indexOfFirst { card ->
                if (partPath != null) {
                    val wanted = normalizeAttachmentPath(partPath)
                    listOfNotNull(card.fieldString("path"), card.fieldString("fsPath"))
                        .any { normalizeAttachmentPath(it) == wanted }
                } else {
                    val wantedUrl = partUrl?.trim()
                    wantedUrl != null && (card.fieldString("url") ?: card.fieldString("imageUrl"))?.trim() == wantedUrl
                }
            }
            if (existing >= 0) {
                if (mapped.fieldString("kind") == "image" && attachments[existing].fieldString("kind") != "image") {
                    attachments[existing] = JsonObject(attachments[existing] + ("kind" to JsonPrimitive("image")))
                }
            } else {
                attachments += mapped
            }
        }
        return attachments
    }

    /** "image" for an image attachment card, null for a file or anything else. */
    private fun attachmentImageKind(attachment: JsonObject): String? {
        val declared = attachment.fieldString("kind") ?: attachment.fieldString("type")
        return when {
            declared == "image" || declared == "localImage" -> "image"
            declared != null && declared != "file" && declared != "mention" -> null
            attachment.boolField("isImageAttachment") == true -> "image"
            declared == null && looksLikeImagePath(attachment.fieldString("path") ?: attachment.fieldString("fsPath")) -> "image"
            else -> null
        }
    }

    private fun imageAttachment(id: String, imageIndex: Int, attachment: JsonObject, threadID: String?): OpenCodeImageAttachment? {
        if (attachmentImageKind(attachment) == null) return null
        val path = attachment.fieldString("path")?.takeIf { it.isNotBlank() }
            ?: attachment.fieldString("fsPath")?.takeIf { it.isNotBlank() }
        val url = attachment.fieldString("url") ?: attachment.fieldString("imageUrl") ?: attachment.fieldString("imageURL")
        val name = attachment.fieldString("name") ?: attachment.fieldString("label") ?: path?.let(::fileName)
            ?: url?.takeIf { !it.startsWith("data:", ignoreCase = true) }?.let(::fileNameFromUrl)
        val mime = attachment.fieldString("mime")
        val inline = url?.let(::decodeDataUrlImage)
        return when {
            // Only the bitmap extensions the desktop registers are served by the image route;
            // anything else (svg, documents, arbitrary files) degrades to unavailable instead.
            path != null && threadID != null && looksLikeImagePath(path) -> OpenCodeImageAttachment(
                id = "$id:image:$imageIndex",
                name = name,
                mime = mime ?: mimeFromName(name ?: path),
                isUnavailable = false,
                codexPlusThreadID = threadID,
                codexPlusPath = path,
                codexPlusSource = "user_attachment",
            )
            inline != null -> OpenCodeImageAttachment(
                id = "$id:image:$imageIndex",
                data = inline.first,
                name = name,
                mime = mime ?: inline.second,
                byteCount = inline.first.size.toLong(),
            )
            else -> OpenCodeImageAttachment(
                id = "$id:image:$imageIndex",
                name = name,
                mime = mime ?: "image/*",
                isUnavailable = true,
            )
        }
    }

    private fun decodeDataUrlImage(url: String): Pair<ByteArray, String>? {
        if (!url.startsWith("data:", ignoreCase = true)) return null
        val comma = url.indexOf(',')
        if (comma < 0) return null
        val header = url.substring(5, comma)
        if (!header.contains(";base64", ignoreCase = true)) return null
        val mime = header.substringBefore(';').trim().ifEmpty { "image/*" }
        return try {
            Base64.getMimeDecoder().decode(url.substring(comma + 1).trim()) to mime
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun normalizeAttachmentPath(path: String): String = path.trim().replace('\\', '/')

    private fun fileName(path: String): String =
        path.substringAfterLast('/').substringAfterLast('\\').ifEmpty { path }

    /** The last path segment of an http(s) URL, without query or fragment; null when it has none. */
    private fun fileNameFromUrl(url: String): String? {
        val path = url.substringBefore('?').substringBefore('#').trimEnd('/')
        return fileName(path).takeIf { it.isNotBlank() && it != path }
    }

    private fun mimeFromName(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "gif" -> "image/gif"
        "webp" -> "image/webp"
        "bmp" -> "image/bmp"
        "heic", "heif" -> "image/heic"
        "avif" -> "image/avif"
        else -> "image/*"
    }

    private fun looksLikeImagePath(path: String?): Boolean =
        !path.isNullOrBlank() && mimeFromName(path) != "image/*"

    private fun userText(raw: JsonObject): String {
        raw.fieldString("text")?.let { return it }
        raw.fieldString("summary")?.let { return it }
        val source = raw["content"] ?: raw["input"] ?: return ""
        return when (source) {
            is JsonArray -> source.mapNotNull { part ->
                (part as? JsonObject)?.fieldString("text")
                    ?: (part as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            }.joinToString("\n")
            is JsonPrimitive -> source.takeIf { it.isString }?.contentOrNull.orEmpty()
            else -> ""
        }
    }

    private fun commandTool(id: String, raw: JsonObject): OpenCodeToolCall {
        val command = raw.fieldString("command").orEmpty()
        val exit = raw.longField("exitCode")?.toInt()
        val status = when {
            raw.fieldString("status") in setOf("inProgress", "running", "streaming") -> OpenCodeToolCall.Status.Running
            raw.fieldString("status") in setOf("failed", "declined", "error") || (exit != null && exit != 0) -> OpenCodeToolCall.Status.Error
            else -> OpenCodeToolCall.Status.Completed
        }
        val output = raw.fieldString("aggregatedOutput")?.let { text ->
            if (text.isEmpty()) emptyList() else text.split('\n')
        }.orEmpty()
        return OpenCodeToolCall(
            callID = raw.fieldString("id") ?: "$id:call",
            name = "shell",
            status = status,
            input = OpenCodeJSONValue.Object(mapOf("command" to OpenCodeJSONValue.Str(command))),
            output = output,
            error = raw.fieldString("error") ?: exit?.takeIf { it != 0 }?.let { "Command exited with code $it." },
            metadata = emptyMap(),
        )
    }

    private fun fileChangeTool(id: String, raw: JsonObject): OpenCodeToolCall {
        val changes = raw.arrayField("changes").ifEmpty { raw.arrayField("files") }
        val files = changes.mapNotNull { element ->
            val change = element as? JsonObject ?: return@mapNotNull null
            val path = change.fieldString("path") ?: change.fieldString("file") ?: return@mapNotNull null
            val patch = change.fieldString("patch") ?: change.fieldString("diff")
            path to patch
        }
        val metadataFiles = OpenCodeJSONValue.Array(
            files.map { (path, patch) ->
                OpenCodeJSONValue.Object(buildMap {
                    put("file", OpenCodeJSONValue.Str(path))
                    patch?.let { put("patch", OpenCodeJSONValue.Str(it)) }
                })
            },
        )
        val firstPath = files.firstOrNull()?.first
        val input = OpenCodeJSONValue.Object(
            if (firstPath != null) mapOf("filePath" to OpenCodeJSONValue.Str(firstPath))
            else emptyMap(),
        )
        val failed = raw.fieldString("status") in setOf("failed", "declined", "error")
        return OpenCodeToolCall(
            callID = raw.fieldString("id") ?: "$id:call",
            name = "apply_patch",
            status = if (failed) OpenCodeToolCall.Status.Error else OpenCodeToolCall.Status.Completed,
            input = input,
            output = emptyList(),
            error = raw.fieldString("error"),
            metadata = mapOf("files" to metadataFiles),
        )
    }

    private fun turnErrorMessage(error: JsonElement?): String? {
        if (error == null || error is JsonNull) return null
        if (error is JsonPrimitive) return error.contentOrNull?.takeIf { it.isNotBlank() }
        val obj = error as? JsonObject ?: return null
        return obj.fieldString("message")
            ?: obj.fieldString("reason")
            ?: obj.fieldString("details")
            ?: obj.fieldString("additionalDetails")
            ?: obj.fieldString("kind")
    }

    private fun parseModelRef(raw: String?): OpenCodeModelRef? {
        val value = raw?.trimmedWhitespace()?.ifEmpty { null } ?: return null
        val slash = value.indexOf('/')
        return if (slash > 0 && slash < value.lastIndex) {
            OpenCodeModelRef(id = value.substring(slash + 1), providerID = value.substring(0, slash))
        } else {
            OpenCodeModelRef(id = value, providerID = "codex")
        }
    }

    private fun projectId(directory: String): String =
        "codexplus:" + directory.ifBlank { "(unknown)" }

    private fun projectFor(directory: String): OpenCodeProject =
        OpenCodeProject(
            id = projectId(directory),
            name = ProjectMark.folderName(directory).ifEmpty { "Codex++" },
            directory = directory,
        )

    private fun instant(element: JsonElement?): Instant {
        val primitive = element as? JsonPrimitive ?: return Instant.EPOCH
        if (primitive.isString) {
            val text = primitive.contentOrNull ?: return Instant.EPOCH
            try {
                return Instant.parse(text)
            } catch (_: DateTimeParseException) {
                text.trim().toDoubleOrNull()?.let { return instantFromEpoch(it) }
            }
            return Instant.EPOCH
        }
        return primitive.doubleOrNull?.let(::instantFromEpoch) ?: Instant.EPOCH
    }

    private fun instantFromEpoch(value: Double): Instant {
        if (!value.isFinite() || value <= 0.0) return Instant.EPOCH
        val millis = if (value < 100_000_000_000.0) value * 1000.0 else value
        return Instant.ofEpochMilli(millis.toLong())
    }

    private fun encodePageCursor(query: String, cursor: String): String {
        val payload = JsonObject(mapOf("q" to JsonPrimitive(query), "c" to JsonPrimitive(cursor)))
        return Base64.getUrlEncoder().withoutPadding()
            .encodeToString(WireJson.encodeToString(JsonObject.serializer(), payload).toByteArray())
    }

    private fun decodePageCursor(cursor: String): Pair<String, String>? {
        return try {
            val decoded = Base64.getUrlDecoder().decode(cursor).decodeToString()
            val payload = Json.parseToJsonElement(decoded) as? JsonObject ?: return null
            val query = payload.fieldString("q") ?: return null
            val next = payload.fieldString("c") ?: return null
            query to next
        } catch (_: Exception) {
            null
        }
    }

    private fun encodeHistoryCursor(cursor: HistoryCursor): String {
        val payload = JsonObject(buildMap {
            put("before", JsonPrimitive(cursor.before))
            cursor.earlier?.let { put("earlier", JsonPrimitive(it)) }
            cursor.end?.let { put("end", JsonPrimitive(it)) }
        })
        return Base64.getUrlEncoder().withoutPadding()
            .encodeToString(WireJson.encodeToString(JsonObject.serializer(), payload).toByteArray())
    }

    private fun decodeHistoryCursor(cursor: String): HistoryCursor? {
        return try {
            val decoded = Base64.getUrlDecoder().decode(cursor).decodeToString()
            val payload = Json.parseToJsonElement(decoded) as? JsonObject ?: return null
            val before = payload.fieldString("before") ?: return null
            HistoryCursor(before, payload.fieldString("earlier"), payload.longField("end")?.toInt())
        } catch (_: Exception) {
            null
        }
    }

    private fun sessionKey(server: OpenCodeServer, sessionID: String): String =
        "${server.persistenceID}|$sessionID"

    private const val COMMAND_APPROVAL = "item/commandExecution/requestApproval"
    private const val FILE_CHANGE_APPROVAL = "item/fileChange/requestApproval"
    private const val THREAD_SYNC_BASELINES = 8
    private const val MAX_THREAD_LIST_PAGES = 1000
    private const val HISTORY_FEED_LIMIT = 3
    private const val HISTORY_ITEM_BUDGET = 40
    private const val PROMPT_ALIAS_LIMIT = 512
    private const val PENDING_PROMPT_ALIAS_LIMIT = 64
    private const val PROMPT_CONFIRMATION_POLLS = 21
    private val PROMPT_CONFIRMATION_DELAY = 200.milliseconds
    private val QUEUE_ACTIONS = setOf("add", "update", "delete", "start", "reorder")
}

private fun JsonObject.fieldString(name: String): String? =
    (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

/** `runtime` is a status string, or `threadRuntimeStatus` rendered as `{type: ...}`. */
private fun runtimeOf(data: JsonObject): String? {
    val runtime = data["runtime"] ?: return null
    if (runtime is JsonPrimitive) return runtime.takeIf { it.isString }?.contentOrNull
    val status = runtime as? JsonObject ?: return null
    return status.fieldString("type") ?: status.fieldString("status") ?: status.fieldString("state")
}

private fun JsonObject.boolField(name: String): Boolean? =
    (this[name] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull

private fun JsonObject.longField(name: String): Long? {
    val primitive = this[name] as? JsonPrimitive ?: return null
    if (primitive.isString) return null
    return primitive.longOrNull ?: primitive.doubleOrNull?.toLong()
}

private fun JsonObject.arrayField(name: String): List<JsonElement> =
    (this[name] as? JsonArray)?.toList().orEmpty()
private const val ATTENTION_THREAD_LIMIT = 8
