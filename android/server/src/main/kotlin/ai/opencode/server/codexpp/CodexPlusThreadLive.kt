package ai.opencode.server.codexpp

import ai.opencode.core.dependencies.dependency
import ai.opencode.core.log.AppLog
import ai.opencode.core.strings.localized
import ai.opencode.server.OpenCodeClientError
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.OpenCodeTransport
import ai.opencode.server.R
import ai.opencode.server.ServerLinkClient
import ai.opencode.server.retry.ServerContact
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

internal data class CodexPlusLiveTiming(
    val pingInterval: Duration = 10.seconds,
    val deadAfter: Duration = 25.seconds,
    val reconnectDelay: Duration = 600.milliseconds,
    val errorDelay: Duration = 5.seconds,
    val transportDelay: Duration = 1.seconds,
    val maxBackoff: Duration = 15.seconds,
) {
    companion object {
        val Default = CodexPlusLiveTiming()
    }
}

internal sealed interface CodexPlusLiveWait {
    data class Accepted(val accepted: CodexPlusThreadSync.Accepted) : CodexPlusLiveWait
    data class Auth(val error: OpenCodeClientError) : CodexPlusLiveWait
    data object Unsupported : CodexPlusLiveWait
    data object TimedOut : CodexPlusLiveWait
}

/**
 * One persistent Codex++ thread stream (`sync=1`). The socket acknowledges every accepted
 * `view`/`delta` before the next frame is processed, sends plain-text `ping` heartbeats, resumes
 * with `have`/`resume`/`lastSeq`, and discards an unusable baseline before reconnecting without
 * resume parameters. [close] is terminal and clears the held cursor.
 */
internal class CodexPlusThreadLive(
    private val server: OpenCodeServer,
    val sessionID: String,
    initialBaseline: CodexPlusThreadSync.Baseline?,
    context: CoroutineContext,
    private val timing: CodexPlusLiveTiming = CodexPlusLiveTiming.Default,
    private val onAccepted: (CodexPlusThreadSync.Accepted) -> Unit = {},
    private val onAuthError: (OpenCodeClientError) -> Unit = {},
    private val onUnsupported: () -> Unit = {},
) {
    private val scope = CoroutineScope(context + SupervisorJob())
    private val baseline = AtomicReference(initialBaseline)
    private val latest = AtomicReference<CodexPlusThreadSync.Accepted?>(null)
    private val firstOutcome = CompletableDeferred<CodexPlusLiveWait>()
    private val authFailure = AtomicReference<OpenCodeClientError?>(null)
    private val unsupported = AtomicBoolean(false)
    private val stopped = AtomicBoolean(false)
    private val activeSocket = AtomicReference<WebSocket?>(null)
    private var job: Job? = null

    fun start() {
        if (stopped.get() || job != null) return
        job = scope.launch { runLoop() }
    }

    fun latestAccepted(): CodexPlusThreadSync.Accepted? = latest.get()

    fun authError(): OpenCodeClientError? = authFailure.get()

    fun isUnsupported(): Boolean = unsupported.get()

    suspend fun awaitFirst(timeout: Duration): CodexPlusLiveWait =
        withTimeoutOrNull(timeout) { firstOutcome.await() } ?: CodexPlusLiveWait.TimedOut

    fun close() {
        if (!stopped.compareAndSet(false, true)) return
        baseline.set(null)
        latest.set(null)
        runCatching { activeSocket.getAndSet(null)?.close(1000, null) }
        job?.cancel()
        scope.cancel()
        if (!firstOutcome.isCompleted) firstOutcome.complete(CodexPlusLiveWait.TimedOut)
    }

    private suspend fun runLoop() {
        var backoff = timing.transportDelay
        while (!stopped.get() && scope.isActive) {
            if (unsupported.get()) {
                finishUnsupported()
                return
            }
            val held = baseline.get()
            AppLog.network.info {
                "codex++ live thread: connect resume=${held?.cursor != null} lastSeq=${held?.seq ?: 0}"
            }
            val end = try {
                openOnce(held)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                AppLog.network.info { "codex++ live thread: connect failed (${error::class.java.simpleName})" }
                End(EndKind.TRANSPORT, acceptedAny = false, hadBaseline = held != null)
            }
            if (stopped.get()) return
            AppLog.network.info {
                "codex++ live thread: closed kind=${end.kind} accepted=${end.acceptedAny} baseline=${end.hadBaseline}"
            }
            when (end.kind) {
                EndKind.AUTH -> {
                    AppLog.network.info { "codex++ live thread: reconnect disabled reason=auth" }
                    val error = end.error ?: OpenCodeClientError(
                        localized(R.string.server_error_credentials_rejected),
                        statusCode = 401,
                    )
                    authFailure.set(error)
                    if (!firstOutcome.isCompleted) firstOutcome.complete(CodexPlusLiveWait.Auth(error))
                    runCatching { onAuthError(error) }
                    return
                }
                EndKind.UNSUPPORTED -> {
                    AppLog.network.info { "codex++ live thread: reconnect disabled reason=unsupported" }
                    finishUnsupported()
                    return
                }
                EndKind.MISMATCH -> {
                    if (end.hadBaseline) {
                        // Drop the stale cursor and ask the server for a fresh view without resume.
                        baseline.set(null)
                        AppLog.network.info {
                            "codex++ live thread: reconnect scheduled reason=frame_mismatch delayMs=${timing.reconnectDelay.inWholeMilliseconds}"
                        }
                        delay(timing.reconnectDelay)
                    } else {
                        // The server answered a no-resume request with another unusable frame;
                        // stop instead of reconnecting in a loop and let the adapter use HTTP.
                        AppLog.network.info { "codex++ live thread: reconnect disabled reason=unusable_frame" }
                        finishUnsupported()
                        return
                    }
                }
                EndKind.RECONNECT -> {
                    val scheduled = end.delay ?: timing.reconnectDelay
                    AppLog.network.info {
                        "codex++ live thread: reconnect scheduled reason=server_closed delayMs=${scheduled.inWholeMilliseconds}"
                    }
                    delay(scheduled)
                }
                EndKind.BACKOFF -> {
                    val scheduled = end.delay ?: timing.errorDelay
                    AppLog.network.info {
                        "codex++ live thread: reconnect scheduled reason=server_error delayMs=${scheduled.inWholeMilliseconds}"
                    }
                    delay(scheduled)
                }
                EndKind.TRANSPORT -> {
                    val next = if (end.acceptedAny) timing.transportDelay else backoff
                    AppLog.network.info {
                        "codex++ live thread: reconnect scheduled reason=transport delayMs=${next.inWholeMilliseconds}"
                    }
                    delay(next)
                    if (!end.acceptedAny) {
                        backoff = minOf(backoff * 2, timing.maxBackoff)
                    } else {
                        backoff = timing.transportDelay
                    }
                }
            }
            if (end.acceptedAny) backoff = timing.transportDelay
        }
    }

    private fun finishUnsupported() {
        unsupported.set(true)
        if (firstOutcome.isCompleted) {
            runCatching { onUnsupported() }
        } else {
            firstOutcome.complete(CodexPlusLiveWait.Unsupported)
        }
    }

    private suspend fun openOnce(held: CodexPlusThreadSync.Baseline?): End {
        val link = dependency(ServerLinkClient)
        val target = link.route(server)
        val url = codexPlusThreadStreamUrl(target, sessionID, held)
            ?: throw OpenCodeClientError(localized(R.string.server_error_invalid_url))
        val builder = Request.Builder().url(url).get()
        target.authorize(builder)
        val request = builder.build()
        val client = dependency(OpenCodeTransport).eventStream.withCodexPlusPin(target)
        val events = Channel<SocketEvent>(Channel.UNLIMITED)
        val lastDownstream = AtomicLong(System.nanoTime())
        val loggedClosed = AtomicBoolean(false)

        fun closeNormally(webSocket: WebSocket) {
            runCatching { webSocket.close(1000, null) }
        }

        val listener = object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                events.trySend(SocketEvent.Frame(text))
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                onMessage(webSocket, bytes.utf8())
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                closeNormally(webSocket)
                if (loggedClosed.compareAndSet(false, true)) events.trySend(SocketEvent.Closed(code, reason))
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (loggedClosed.compareAndSet(false, true)) events.trySend(SocketEvent.Closed(code, reason))
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                events.trySend(
                    SocketEvent.Failed(
                        status = response?.code,
                        retryAfter = response?.header("Retry-After"),
                        failure = t::class.java.simpleName,
                    ),
                )
            }
        }

        val socket = client.newWebSocket(request, listener)
        activeSocket.set(socket)
        if (stopped.get()) socket.cancel()

        return coroutineScope {
            val heartbeat = launch {
                while (isActive && !stopped.get()) {
                    delay(timing.pingInterval)
                    val idleMs = (System.nanoTime() - lastDownstream.get()) / 1_000_000
                    if (idleMs > timing.deadAfter.inWholeMilliseconds) {
                        events.trySend(SocketEvent.Stale("ack_timeout", idleMs))
                        runCatching { socket.cancel() }
                        break
                    }
                    if (!socket.send("ping")) {
                        events.trySend(SocketEvent.Stale("ping_send_failed", idleMs))
                        break
                    }
                }
            }
            try {
                var acceptedAny = false
                while (isActive && !stopped.get()) {
                    val event = events.receiveCatching().getOrNull() ?: break
                    when (event) {
                        is SocketEvent.Frame -> {
                            lastDownstream.set(System.nanoTime())
                            val frame = runCatching {
                                Json.parseToJsonElement(event.text) as? JsonObject
                            }.getOrNull()
                            if (frame == null) {
                                closeNormally(socket)
                                return@coroutineScope End(
                                    EndKind.MISMATCH,
                                    acceptedAny = acceptedAny,
                                    hadBaseline = baseline.get() != null,
                                )
                            }
                            when {
                                CodexPlusThreadSync.isPong(frame) -> continue
                                CodexPlusThreadSync.isRevoked(frame) -> {
                                    AppLog.network.notice { "codex++ live thread: auth refused (revoked)" }
                                    closeNormally(socket)
                                    return@coroutineScope End(
                                        EndKind.AUTH,
                                        acceptedAny = acceptedAny,
                                        hadBaseline = baseline.get() != null,
                                        error = OpenCodeClientError(
                                            localized(R.string.server_error_credentials_rejected),
                                            statusCode = 401,
                                        ),
                                    )
                                }
                                else -> {
                                    val type = (frame["type"] as? JsonPrimitive)
                                        ?.takeIf { it.isString }?.contentOrNull
                                    when (type) {
                                        "closed" -> {
                                            val reconnect = (frame["reconnect"] as? JsonPrimitive)
                                                ?.takeIf { !it.isString }?.booleanOrNull == true
                                            AppLog.network.info { "codex++ live thread: server closed reconnect=$reconnect" }
                                            closeNormally(socket)
                                            return@coroutineScope End(
                                                EndKind.RECONNECT,
                                                acceptedAny = acceptedAny,
                                                hadBaseline = baseline.get() != null,
                                                delay = if (reconnect) timing.reconnectDelay else timing.errorDelay,
                                            )
                                        }
                                        "error" -> {
                                            AppLog.network.info { "codex++ live thread: server error frame" }
                                            closeNormally(socket)
                                            return@coroutineScope End(
                                                EndKind.BACKOFF,
                                                acceptedAny = acceptedAny,
                                                hadBaseline = baseline.get() != null,
                                                delay = timing.errorDelay,
                                            )
                                        }
                                        "view", "delta" -> {
                                            val current = baseline.get()
                                            val accepted = (current?.let {
                                                CodexPlusThreadSync.accept(it, frame, sessionID)
                                            }) ?: CodexPlusThreadSync.acceptView(frame, sessionID)
                                            if (accepted == null) {
                                                AppLog.network.info { "codex++ live thread: frame mismatch type=$type" }
                                                closeNormally(socket)
                                                return@coroutineScope End(
                                                    EndKind.MISMATCH,
                                                    acceptedAny = acceptedAny,
                                                    hadBaseline = current != null,
                                                )
                                            }
                                            val ack = """{"ack":${accepted.seq}}"""
                                            if (!socket.send(ack)) {
                                                AppLog.network.info { "codex++ live thread: ack send failed" }
                                                return@coroutineScope End(
                                                    EndKind.TRANSPORT,
                                                    acceptedAny = acceptedAny,
                                                    hadBaseline = current != null,
                                                )
                                            }
                                            baseline.set(accepted.baseline)
                                            latest.set(accepted)
                                            acceptedAny = true
                                            if (!firstOutcome.isCompleted) {
                                                firstOutcome.complete(CodexPlusLiveWait.Accepted(accepted))
                                            }
                                            ServerContact.shared.heard(target.persistenceID, url)
                                            link.noteAnswer(target.persistenceID)
                                            AppLog.network.info { "codex++ live thread: $type accepted seq=${accepted.seq}" }
                                            runCatching { onAccepted(accepted) }
                                        }
                                        else -> Unit
                                    }
                                }
                            }
                        }
                        is SocketEvent.Closed -> {
                            val reason = sanitizeCodexPlusLogText(event.reason, sessionID) ?: "-"
                            AppLog.network.info {
                                "codex++ live thread: transport closed source=close_frame code=${event.code} reason=$reason"
                            }
                            return@coroutineScope End(
                                EndKind.TRANSPORT,
                                acceptedAny = acceptedAny,
                                hadBaseline = baseline.get() != null,
                            )
                        }
                        is SocketEvent.Stale -> {
                            AppLog.network.info {
                                "codex++ live thread: watchdog stale cause=${event.cause} idleMs=${event.idleMs}"
                            }
                            runCatching { socket.cancel() }
                            return@coroutineScope End(
                                EndKind.TRANSPORT,
                                acceptedAny = acceptedAny,
                                hadBaseline = baseline.get() != null,
                            )
                        }
                        is SocketEvent.Failed -> {
                            val status = event.status
                            val end = when {
                                status == 401 || status == 403 -> End(
                                    EndKind.AUTH,
                                    acceptedAny = acceptedAny,
                                    hadBaseline = baseline.get() != null,
                                    error = codexPlusStatusError(status, event.retryAfter, null),
                                )
                                status != null && (status in 400..499 || status == 501) -> End(
                                    EndKind.UNSUPPORTED,
                                    acceptedAny = acceptedAny,
                                    hadBaseline = baseline.get() != null,
                                )
                                else -> End(
                                    EndKind.TRANSPORT,
                                    acceptedAny = acceptedAny,
                                    hadBaseline = baseline.get() != null,
                                )
                            }
                            AppLog.network.info {
                                "codex++ live thread: transport failure status=${status ?: "-"} failure=${event.failure} next=${end.kind}"
                            }
                            return@coroutineScope end
                        }
                    }
                }
                End(EndKind.TRANSPORT, acceptedAny = acceptedAny, hadBaseline = baseline.get() != null)
            } finally {
                heartbeat.cancel()
                events.close()
                activeSocket.set(null)
                runCatching { socket.cancel() }
            }
        }
    }

    private sealed interface SocketEvent {
        data class Frame(val text: String) : SocketEvent
        data class Failed(val status: Int?, val retryAfter: String?, val failure: String) : SocketEvent
        data class Closed(val code: Int, val reason: String) : SocketEvent
        data class Stale(val cause: String, val idleMs: Long) : SocketEvent
    }

    private enum class EndKind { AUTH, UNSUPPORTED, MISMATCH, RECONNECT, BACKOFF, TRANSPORT }

    private data class End(
        val kind: EndKind,
        val acceptedAny: Boolean,
        val hadBaseline: Boolean,
        val error: OpenCodeClientError? = null,
        val delay: Duration? = null,
    )
}
