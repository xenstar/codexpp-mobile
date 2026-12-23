package ai.opencode.server.codexpp

import ai.opencode.core.dependencies.dependency
import ai.opencode.core.log.AppLog
import ai.opencode.core.strings.localized
import ai.opencode.server.ConnectionFailureDetail
import ai.opencode.server.OpenCodeClientError
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.OpenCodeTransport
import ai.opencode.server.R
import ai.opencode.server.ServerLinkClient
import ai.opencode.server.UrlErrorCode
import ai.opencode.server.internal.WireJson
import ai.opencode.server.live.awaitResponse
import ai.opencode.server.live.transportError
import ai.opencode.server.live.withTimeout
import ai.opencode.server.retry.ServerContact
import ai.opencode.server.retry.TransportFailure
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.io.IOException
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private val JSON_MEDIA_TYPE = "application/json".toMediaType()

/** One pinned TLS identity per fingerprint, so OkHttp's pooled connections stay reusable. */
private class PinnedTls(
    val socketFactory: SSLSocketFactory,
    val manager: X509TrustManager,
    val verifier: HostnameVerifier,
)

private val pinnedTlsByFingerprint = ConcurrentHashMap<String, PinnedTls>()

/**
 * One authenticated Codex++ envelope request. It deliberately uses the shared transport pools
 * (so tests and connection resets still work) without going through the stock OpenCode client.
 */
internal suspend fun codexPlusRequest(
    server: OpenCodeServer,
    method: String,
    path: String,
    query: List<Pair<String, String>> = emptyList(),
    body: JsonElement? = null,
    timeout: Duration = 10.seconds,
    followsRedirects: Boolean = false,
    isConnectionProbe: Boolean = false,
    longPoll: Boolean = false,
    allowEmpty: Boolean = false,
): JsonElement {
    val startedAt = System.nanoTime()
    val link = dependency(ServerLinkClient)
    val target = if (isConnectionProbe) server else link.route(server)
    val url = target.endpoint(path, query) ?: throw OpenCodeClientError(localized(R.string.server_error_invalid_url))
    val builder = Request.Builder()
        .url(url)
        .method(
            method,
            body?.let { WireJson.encodeToString(JsonElement.serializer(), it).toByteArray().toRequestBody(JSON_MEDIA_TYPE) }
                ?: if (method == "POST" || method == "PUT" || method == "PATCH") {
                    ByteArray(0).toRequestBody(null)
                } else {
                    null
                },
        )
        .header("Accept", "application/json")
    target.authorize(builder)

    val transport = dependency(OpenCodeTransport)
    val base = if (longPoll) transport.longPoll else transport.request
    val response = try {
        base
            .withCodexPlusPin(target)
            .withTimeout(timeout, followsRedirects = false)
            .newCall(builder.build())
            .awaitResponse()
    } catch (error: IOException) {
        val failure = TransportFailure.of(error, url, ServerContact.shared)
        var clientError = transportError(error, failure)
        if (isConnectionProbe) {
            val addresses = if (clientError.statusCode == null) ConnectionFailureDetail.resolve(url.host) else emptyList()
            clientError = clientError.copy(
                connectionFailures = listOf(ConnectionFailureDetail(url, clientError, addresses)),
            )
        }
        logCodexPlusFailure(method, path, elapsedMillis(startedAt), status = null, detail = codexPlusDiagnosticDetail(error))
        throw clientError
    }
    val responseBytes = response.body.size.toLong()

    // Callers (session effects) run on the main dispatcher and a thread view can be megabytes, so
    // decoding and parsing never happen there.
    val parsed = try {
        withContext(Dispatchers.Default) { parseObject(response.body.decodeToString(), allowEmpty) }
    } catch (error: IOException) {
        logCodexPlusFailure(
            method,
            path,
            elapsedMillis(startedAt),
            response.code,
            codexPlusDiagnosticDetail(error),
            bytes = responseBytes,
        )
        throw transportError(error, TransportFailure.of(error, url, ServerContact.shared))
    }
    val root = parsed.root
    if (response.code !in 200..299) {
        val envelopeError = root?.string("error")
        logCodexPlusFailure(
            method,
            path,
            elapsedMillis(startedAt),
            response.code,
            safeRemoteMessage(envelopeError) ?: "http_${response.code}",
            bytes = responseBytes,
        )
        // The desktop may have tightened or widened this phone's role since the last pairing/health
        // read. Refresh once so the next local permission check uses the new role.
        if (response.code == 403 && path != "/api/me") refreshCodexPlusRole(server)
        throw codexPlusStatusError(
            status = response.code,
            retryAfter = response.headers["Retry-After"],
            envelopeError = envelopeError,
        )
    }
    val ok = root?.get("ok") as? JsonPrimitive
    if (root == null || ok?.booleanOrNull != true) {
        val envelopeError = root?.string("error")
        if (envelopeError != null) {
            logCodexPlusFailure(
                method,
                path,
                elapsedMillis(startedAt),
                response.code,
                safeRemoteMessage(envelopeError) ?: "rejected",
                bytes = responseBytes,
            )
            throw OpenCodeClientError(
                message = safeRemoteMessage(envelopeError) ?: "Codex++ rejected the request.",
                statusCode = response.code.takeIf { it != 200 },
            )
        }
        logCodexPlusFailure(
            method,
            path,
            elapsedMillis(startedAt),
            response.code,
            if (root == null) parsed.failure ?: "invalid_response" else "rejected_without_error",
            bytes = responseBytes,
        )
        throw OpenCodeClientError("The server did not return a Codex++ response.", statusCode = response.code)
    }
    ServerContact.shared.heard(target.persistenceID, response.url)
    link.noteAnswer(if (isConnectionProbe) null else target.persistenceID)
    val data = root["data"] ?: JsonNull
    if (data is JsonObject) rememberCodexPlusRole(server, data)
    return data
}

private data class ParsedCodexPlusObject(val root: JsonObject?, val failure: String? = null)

private fun parseObject(text: String, allowEmpty: Boolean): ParsedCodexPlusObject {
    if (text.isBlank()) {
        return ParsedCodexPlusObject(if (allowEmpty) JsonObject(emptyMap()) else null)
    }
    return try {
        val root = Json.parseToJsonElement(text) as? JsonObject
        ParsedCodexPlusObject(root, if (root == null) "non_object_response" else null)
    } catch (error: Exception) {
        ParsedCodexPlusObject(null, codexPlusDiagnosticDetail(error))
    }
}

private fun JsonObject.string(name: String): String? =
    (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

private fun safeRemoteMessage(raw: String?): String? =
    raw?.trim()?.replace(Regex("\\s+"), " ")?.take(240)?.ifEmpty { null }

internal fun codexPlusStatusError(status: Int, retryAfter: String?, envelopeError: String?): OpenCodeClientError {
    val message = when (status) {
        401 -> localized(R.string.server_error_credentials_rejected)
        403 -> safeRemoteMessage(envelopeError) ?: "This phone's Codex++ pairing does not allow that action."
        400 -> safeRemoteMessage(envelopeError) ?: "Codex++ rejected the request."
        else -> "Codex++ returned HTTP $status."
    }
    return OpenCodeClientError(
        message = message,
        statusCode = status,
        retryAfter = OpenCodeClientError.retryAfter(retryAfter),
    )
}

private fun elapsedMillis(startedAt: Long): Long = ((System.nanoTime() - startedAt) / 1_000_000).coerceAtLeast(0)

/** Local exception class chain only: exception messages and addresses never enter the log. Public so media diagnostics use the same format. */
fun codexPlusDiagnosticDetail(error: Throwable): String = buildList {
    var current: Throwable? = error
    var depth = 0
    while (current != null && depth < 4) {
        add(current::class.java.simpleName.ifEmpty { "Throwable" })
        val cause = current.cause
        current = if (cause === current) null else cause
        depth += 1
    }
}.joinToString("<-")

private val codexPlusThreadPath = Regex("""(/api/threads/)([^/?#\s]+)""")
private val diagnosticUrl = Regex("""(?i)\b(?:https?|wss?)://[^\s"'<>]+""")
private val diagnosticWindowsPath = Regex("""(?i)\b[A-Z]:\\[^\s"'<>]+""")
private val diagnosticPrivateUnixPath = Regex("""(?<![\w])/(?:Users|home|root|var/folders)/[^\s"'<>]+""")
private val diagnosticBearer = Regex("""(?i)\bBearer\s+[A-Za-z0-9._~+/=-]+""")
private val diagnosticSecretQuery = Regex("""(?i)\b(token|key|secret|code)=([^&\s"'<>]+)""")

/** Removes query strings and replaces the thread id so a failure line is safe to share publicly. */
internal fun sanitizeCodexPlusLogPath(path: String): String {
    val withoutQuery = path.substringBefore('?').substringBefore('#')
    return codexPlusThreadPath.replace(withoutQuery) { "${it.groupValues[1]}:id" }
}

private fun threadIDFromPath(path: String): String? =
    codexPlusThreadPath.find(path.substringBefore('?').substringBefore('#'))?.groupValues?.get(2)

/** Bounds and redacts server error text / close reasons before they enter the shareable ring buffer. */
internal fun sanitizeCodexPlusLogText(raw: String?, threadID: String? = null): String? {
    var text = raw?.trim()?.replace(Regex("\\s+"), " ") ?: return null
    text = codexPlusThreadPath.replace(text) { "${it.groupValues[1]}:id" }
    threadID?.trim()?.takeIf { it.isNotEmpty() }?.let { id ->
        val escaped = Regex.escape(id)
        text = Regex("""(?<![A-Za-z0-9_-])$escaped(?![A-Za-z0-9_-])""").replace(text, ":id")
    }
    text = diagnosticUrl.replace(text, "<url>")
    text = diagnosticWindowsPath.replace(text, "<path>")
    text = diagnosticPrivateUnixPath.replace(text, "<path>")
    text = diagnosticBearer.replace(text, "Bearer <redacted>")
    text = diagnosticSecretQuery.replace(text) { "${it.groupValues[1]}=<redacted>" }
    return text.take(240).trim().ifEmpty { null }
}

private fun diagnosticSourceName(value: String?): String? =
    value?.trim()?.take(40)?.filter { it.isLetterOrDigit() || it == '_' || it == '-' }?.ifEmpty { null }

/**
 * Structured failure diagnostics for a Codex++ call. The path is stripped of any query string so
 * pairing tokens and image paths are never logged; detail is the bounded server error text or the
 * local exception class chain.
 */
private fun logCodexPlusFailure(
    method: String,
    path: String,
    elapsedMs: Long,
    status: Int?,
    detail: String?,
    source: String? = null,
    bytes: Long? = null,
) {
    val cleanPath = sanitizeCodexPlusLogPath(path)
    val cleanDetail = sanitizeCodexPlusLogText(detail, threadIDFromPath(path)) ?: "-"
    val sourcePart = diagnosticSourceName(source)?.let { " source=$it" }.orEmpty()
    val bytesPart = bytes?.let { " bytes=$it" }.orEmpty()
    AppLog.network.notice {
        "codex++ request failed: method=$method path=$cleanPath elapsedMs=$elapsedMs status=${status ?: "-"} detail=$cleanDetail$sourcePart$bytesPart"
    }
}

/**
 * An authenticated raw-bytes GET against the Codex++ desktop, used for thread images served by
 * `GET /api/threads/{id}/image?path=...`. Bearer auth comes from [ServerLinkClient.route] and the
 * response is capped at the desktop route's own 20 MiB `MAX_IMAGE_BYTES` limit
 * (`uploads.rs`) so one attachment cannot exhaust phone memory.
 */
internal suspend fun codexPlusBytes(
    server: OpenCodeServer,
    path: String,
    query: List<Pair<String, String>> = emptyList(),
    timeout: Duration = 60.seconds,
    maxBytes: Long = MAX_CODEX_PLUS_IMAGE_BYTES,
    source: String? = null,
): ByteArray {
    val startedAt = System.nanoTime()
    val link = dependency(ServerLinkClient)
    val target = link.route(server)
    val url = target.endpoint(path, query) ?: throw OpenCodeClientError(localized(R.string.server_error_invalid_url))
    val builder = Request.Builder().url(url).get().header("Accept", "image/*,*/*;q=0.8")
    target.authorize(builder)
    val transport = dependency(OpenCodeTransport)
    val response = try {
        transport.request
            .withCodexPlusPin(target)
            .withTimeout(timeout, followsRedirects = false)
            .newCall(builder.build())
            .awaitResponse()
    } catch (error: IOException) {
        logCodexPlusFailure("GET", path, elapsedMillis(startedAt), null, codexPlusDiagnosticDetail(error), source = source)
        throw transportError(error, TransportFailure.of(error, url, ServerContact.shared))
    }
    if (response.code !in 200..299) {
        val envelope = withContext(Dispatchers.Default) {
            runCatching { parseObject(response.body.decodeToString(), allowEmpty = false).root }.getOrNull()
        }
        val envelopeError = envelope?.string("error")
        logCodexPlusFailure(
            "GET",
            path,
            elapsedMillis(startedAt),
            response.code,
            safeRemoteMessage(envelopeError) ?: "http_${response.code}",
            source = source,
            bytes = response.body.size.toLong(),
        )
        throw codexPlusStatusError(response.code, response.headers["Retry-After"], envelopeError)
    }
    val bytes = response.body
    if (bytes.size.toLong() > maxBytes) {
        logCodexPlusFailure(
            "GET",
            path,
            elapsedMillis(startedAt),
            response.code,
            "image_too_large",
            source = source,
            bytes = bytes.size.toLong(),
        )
        throw OpenCodeClientError("The Codex++ image is too large to load on this phone.")
    }
    ServerContact.shared.heard(target.persistenceID, response.url)
    link.noteAnswer(target.persistenceID)
    return bytes
}

/** Mirrors `MAX_IMAGE_BYTES` in the desktop's `uploads.rs` for `/api/threads/{id}/image`. */
internal const val MAX_CODEX_PLUS_IMAGE_BYTES = 20L * 1024 * 1024

/**
 * Installs a leaf-certificate pin from the pairing link without touching the process-wide TLS
 * verifier. The verifier accepts a session only when that same pinned leaf is present.
 */
internal fun OkHttpClient.withCodexPlusPin(server: OpenCodeServer): OkHttpClient {
    // Only the address the link scoped the pin to may use it; public tunnel hosts keep the
    // system trust store and standard hostname verification.
    val pin = server.certificatePinFor(server.url)?.let(::normalizeCodexPlusFingerprint) ?: return this
    // OkHttp compares the socket factory and hostname verifier by identity when deciding whether
    // a pooled connection may be reused. Minting them per request silently disabled keep-alive
    // (one TLS handshake per call); share one instance per pin instead.
    val pinned = pinnedTlsByFingerprint.computeIfAbsent(pin, ::pinnedTls)
    return newBuilder()
        .sslSocketFactory(pinned.socketFactory, pinned.manager)
        .hostnameVerifier(pinned.verifier)
        .build()
}

private fun pinnedTls(pin: String): PinnedTls {
    val expected = pin.hexBytes()
    val manager = object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            throw CertificateException("Client certificates are not accepted by Codex++.")
        }

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            val leaf = chain?.firstOrNull() ?: throw CertificateException("The server sent no certificate.")
            if (!MessageDigest.isEqual(sha256(leaf.encoded), expected)) {
                throw CertificateException("The server certificate does not match the Codex++ pairing pin.")
            }
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }
    val context = SSLContext.getInstance("TLS")
    context.init(null, arrayOf(manager), null)
    val verifier = HostnameVerifier { _, session ->
        try {
            val leaf = session.peerCertificates.firstOrNull() as? X509Certificate ?: return@HostnameVerifier false
            MessageDigest.isEqual(sha256(leaf.encoded), expected)
        } catch (_: Exception) {
            false
        }
    }
    return PinnedTls(context.socketFactory, manager, verifier)
}

internal fun normalizeCodexPlusFingerprint(raw: String): String? {
    val normalized = raw.trim().replace(":", "").lowercase()
    return normalized.takeIf { it.length == 64 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }
}

private fun String.hexBytes(): ByteArray =
    ByteArray(length / 2) { index -> substring(index * 2, index * 2 + 2).toInt(16).toByte() }

private fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

internal fun codexPlusUnsupported(message: String): OpenCodeClientError =
    OpenCodeClientError(message = message, isUnsupported = true)

/**
 * One-shot incremental thread read: opens the Codex++ thread stream with `sync=1` and, when
 * [baseline] is present, its prefix as `have`; waits for the first frame; and acknowledges it
 * before closing. The first frame is a `delta` merged against [baseline] or, when there is no
 * usable baseline, a full `view` that seeds the next one ([CodexPlusThreadSync.accept] /
 * [CodexPlusThreadSync.acceptView] decide).
 *
 * Returns an [CodexPlusThreadStreamOutcome]: an accepted frame, or an empty outcome whose
 * [CodexPlusThreadStreamOutcome.unusable] flag says whether the server answered in a way that
 * disproves the held baseline (a rejected or malformed frame) as opposed to a transient transport
 * failure or a stream with no source. Either way the caller reads a full thread GET. 401/403
 * handshake answers and `revoked` frames throw the auth error instead, so an invalid pairing is
 * never hidden by a fallback read. The shared event-stream client is never shut down.
 */
internal data class CodexPlusThreadStreamOutcome(
    val accepted: CodexPlusThreadSync.Accepted?,
    /** True when the server answered with a frame that did not validate against the baseline. */
    val unusable: Boolean,
) {
    companion object {
        val Unavailable = CodexPlusThreadStreamOutcome(accepted = null, unusable = false)
        val Unusable = CodexPlusThreadStreamOutcome(accepted = null, unusable = true)
    }
}

/**
 * Builds the Codex++ thread WebSocket URL. A held baseline with a sequence and cursor resumes from
 * that point (`have`, `resume`, `lastSeq`); a first connect, or one after discarding an unusable
 * baseline, asks the server to attach a fresh cursor (`resume=1`).
 */
internal fun codexPlusThreadStreamUrl(
    target: OpenCodeServer,
    sessionID: String,
    baseline: CodexPlusThreadSync.Baseline?,
): HttpUrl? = target.endpoint(
    "/api/threads/$sessionID/stream",
    buildList {
        add("sync" to "1")
        baseline?.prefix?.takeIf { it.isNotEmpty() }?.let { add("have" to it) }
        val resumeCursor = baseline?.cursor
        if (baseline != null && baseline.seq > 0 && resumeCursor != null) {
            add("resume" to resumeCursor)
            add("lastSeq" to baseline.seq.toString())
        } else {
            add("resume" to "1")
        }
    },
)

internal suspend fun readCodexPlusThreadFrame(
    server: OpenCodeServer,
    sessionID: String,
    baseline: CodexPlusThreadSync.Baseline?,
    timeout: Duration = 60.seconds,
): CodexPlusThreadStreamOutcome {
    val link = dependency(ServerLinkClient)
    val target = link.route(server)
    val url = codexPlusThreadStreamUrl(target, sessionID, baseline)
        ?: throw OpenCodeClientError(localized(R.string.server_error_invalid_url))
    val builder = Request.Builder().url(url).get()
    target.authorize(builder)
    val request = builder.build()
    val client = dependency(OpenCodeTransport).eventStream.withCodexPlusPin(target)
    val outcomeLogged = AtomicBoolean(false)
    fun logFallback(reason: String) {
        if (outcomeLogged.compareAndSet(false, true)) {
            AppLog.network.info { "codex++ thread stream: fallback ($reason)" }
        }
    }

    val outcome = withTimeoutOrNull(timeout) {
        suspendCancellableCoroutine<CodexPlusThreadStreamOutcome> { continuation ->
            val finished = AtomicBoolean(false)
            val socketRef = AtomicReference<WebSocket?>(null)
            fun settle(result: Result<CodexPlusThreadStreamOutcome>) {
                if (!finished.compareAndSet(false, true)) return
                if (continuation.isActive) continuation.resumeWith(result)
            }
            fun closeNormally(webSocket: WebSocket) {
                runCatching { webSocket.close(1000, null) }
            }
            val listener = object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    val frame = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull()
                    if (frame == null) {
                        logFallback("malformed")
                        closeNormally(webSocket)
                        settle(Result.success(CodexPlusThreadStreamOutcome.Unusable))
                        return
                    }
                    when {
                        CodexPlusThreadSync.isPong(frame) -> return
                        CodexPlusThreadSync.isRevoked(frame) -> {
                            AppLog.network.notice { "codex++ thread stream: auth refused (revoked)" }
                            outcomeLogged.set(true)
                            closeNormally(webSocket)
                            settle(
                                Result.failure(
                                    OpenCodeClientError(
                                        localized(R.string.server_error_credentials_rejected),
                                        statusCode = 401,
                                    ),
                                ),
                            )
                        }
                        else -> {
                            val merged = (baseline?.let { CodexPlusThreadSync.accept(it, frame, sessionID) })
                                ?: CodexPlusThreadSync.acceptView(frame, sessionID)
                            if (merged != null) {
                                val kind = if ((frame["type"] as? JsonPrimitive)?.contentOrNull == "view") "view" else "delta"
                                AppLog.network.info { "codex++ thread stream: $kind accepted" }
                                outcomeLogged.set(true)
                                runCatching { webSocket.send("""{"ack":${merged.seq}}""") }
                            } else {
                                val type = when ((frame["type"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull) {
                                    "view", "delta", "error", "closed", "revoked", "pong" -> (frame["type"] as JsonPrimitive).content
                                    else -> "other"
                                }
                                logFallback("frame=$type")
                                closeNormally(webSocket)
                                // A rejected `delta`/`view` means the held baseline no longer matches
                                // the server; `error`/`closed` only say the stream has no source now.
                                val unusable = type == "delta" || type == "view"
                                settle(Result.success(if (unusable) CodexPlusThreadStreamOutcome.Unusable else CodexPlusThreadStreamOutcome.Unavailable))
                                return
                            }
                            closeNormally(webSocket)
                            settle(Result.success(CodexPlusThreadStreamOutcome(merged, unusable = false)))
                        }
                    }
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    onMessage(webSocket, bytes.utf8())
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    closeNormally(webSocket)
                    logFallback("closed")
                    settle(Result.success(CodexPlusThreadStreamOutcome.Unavailable))
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    logFallback("closed")
                    settle(Result.success(CodexPlusThreadStreamOutcome.Unavailable))
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    val status = response?.code
                    if (status == 401 || status == 403) {
                        AppLog.network.notice { "codex++ thread stream: auth refused (HTTP $status)" }
                        outcomeLogged.set(true)
                        settle(
                            Result.failure(
                                codexPlusStatusError(status, response?.header("Retry-After"), null),
                            ),
                        )
                    } else {
                        // Missing route (an older desktop), a refused upgrade or a transport error:
                        // the full GET is the fallback and reports its own failure if it has one.
                        logFallback(if (status != null) "upgrade=HTTP $status" else "transport=${t::class.java.simpleName}")
                        settle(Result.success(CodexPlusThreadStreamOutcome.Unavailable))
                    }
                }
            }
            continuation.invokeOnCancellation { socketRef.get()?.cancel() }
            val socket = client.newWebSocket(request, listener)
            socketRef.set(socket)
            if (continuation.isCancelled) socket.cancel()
        }
    }
    if (outcome?.accepted != null) {
        ServerContact.shared.heard(target.persistenceID, url)
        link.noteAnswer(target.persistenceID)
    } else if (outcome == null) {
        logFallback("timeout")
    }
    return outcome ?: CodexPlusThreadStreamOutcome.Unavailable
}
