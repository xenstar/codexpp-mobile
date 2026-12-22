package ai.opencode.server

import ai.opencode.core.strings.localized
import ai.opencode.server.internal.UrlParts
import ai.opencode.server.internal.WireJson
import ai.opencode.server.internal.parseQueryItems
import ai.opencode.server.internal.percentEncodeQueryComponent
import ai.opencode.server.model.trimmedWhitespace
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonObject
import java.util.Base64

/**
 * A one-time `opencode pair` code: JSON `{"code","urls","name"?}`, the `https://opencode.ai/pair#…` page,
 * an `opencode(-ios)://pair?code=…&url=…` deep link, or one `…/auth/connect/<code>` link. Never log
 * [code].
 */
data class OpenCodePairingLink(
    /** Scheme, host and port only; the first listed address. */
    val origin: String,
    val code: String,
    /** The other addresses a QR payload listed, redeemed concurrently with [origin]. */
    val alternateOrigins: List<String> = emptyList(),
    /** The name the link suggests for the server it pairs, such as “Anomaly Box”. */
    val name: String? = null,
    /** Which remote-control protocol the link pairs. */
    val protocol: OpenCodeProtocol = OpenCodeProtocol.OpenCode,
    /** SHA-256 certificate pin from a Codex++ LAN link, lowercase hex without colons. */
    val fingerprint: String? = null,
    /**
     * The subset of origins reached through the public OpenTunnel/Cloudflare entry (`cf`).
     * They never use [fingerprint]: public TLS is verified with the system CA and hostname.
     */
    val publicOrigins: List<String> = emptyList(),
) {
    /** Every address to redeem at, in listed order, deduplicated. */
    val candidateOrigins: List<String> get() = (listOf(origin) + alternateOrigins).distinct()

    /** Validate even links constructed by callers rather than decoded from a QR code. */
    fun validatedCodexPlus(): OpenCodePairingLink? {
        if (protocol != OpenCodeProtocol.CodexPlus) return null
        return validatedLink(Payload(code, candidateOrigins, name, protocol, fingerprint, publicOrigins))
    }

    /** Origins the pairing link's certificate pin applies to; never a public tunnel origin. */
    val pinnedOrigins: List<String>
        get() {
            if (fingerprint == null) return emptyList()
            val public = publicOrigins.map(::originDedupKey).toSet()
            return candidateOrigins.filter { originDedupKey(it) !in public }
        }

    /**
     * A custom-scheme deep link that opens the app without a web preview fetching (and
     * spending) the code: `opencode-ios://pair?code=…&url=…`.
     */
    val deepLinkURL: String
        get() {
            val items = buildList {
                add("code" to code)
                candidateOrigins.forEach { add("url" to it) }
                if (protocol == OpenCodeProtocol.CodexPlus) add("protocol" to "codexplus")
                fingerprint?.let { add("fp" to it) }
                publicOrigins.forEach { add("cf" to it) }
                name?.let { add("name" to it) }
            }
            return "opencode-ios://pair?" + items.joinToString("&") {
                percentEncodeQueryComponent(it.first) + "=" + percentEncodeQueryComponent(it.second)
            }
        }

    /**
     * The deduplicated origins redemption will contact, omitting loopback addresses whenever
     * a non-loopback one is present. Deduplicated by (scheme, host, effective port).
     */
    val redeemOrigins: List<String>
        get() {
            val reachable = candidateOrigins.filter { !OpenCodeServer.isLoopback(it) }
            val candidates = reachable.ifEmpty { candidateOrigins }
            val seen = HashSet<String>()
            return candidates.filter { seen.add(originDedupKey(it)) }
        }

    /** A copy restricted to [redeemOrigins], so confirmation and redemption use the same list. */
    val normalizedForRedemption: OpenCodePairingLink
        get() {
            val origins = redeemOrigins
            val first = origins.firstOrNull() ?: return this
            return OpenCodePairingLink(
                first,
                code,
                origins.drop(1),
                name,
                protocol,
                fingerprint,
                publicOrigins.filter { it in origins },
            )
        }

    /** The unauthenticated server descriptor for this link's reachable addresses. */
    val server: OpenCodeServer
        get() {
            val candidates = redeemOrigins
            val pinned = if (protocol == OpenCodeProtocol.CodexPlus) pinnedOrigins.filter { it in candidates } else emptyList()
            return OpenCodeServer(
                url = candidates[0],
                username = "opencode",
                password = "",
                alternateURLs = candidates.drop(1),
                name = name,
                protocol = protocol,
                certificateFingerprint = fingerprint?.takeIf { protocol == OpenCodeProtocol.CodexPlus && pinned.isNotEmpty() },
                pinnedURLs = pinned,
            )
        }

    /** Every saved server entry this pairing link would replace. */
    fun replacedServers(savedServers: List<OpenCodeServer>): List<OpenCodeServer> {
        val candidate = server
        val origins = redeemOrigins
        val seen = HashSet<String>()
        return savedServers.filter { saved ->
            val matches = candidate.supersedes(saved) || (saved.protocol == candidate.protocol && origins.any { origin ->
                saved.url == origin || origin in saved.candidateURLs || saved.matchesOrigin(origin)
            })
            matches && seen.add(saved.persistenceID)
        }
    }

    /** No candidate is reachable from another device. */
    val isLoopback: Boolean get() = candidateOrigins.all(OpenCodeServer::isLoopback)

    /** An address in a pairing code the app can't use, and why ([reason] finishes “it …”). */
    data class UnusableAddress(val address: String, val reason: String)

    companion object {
        fun decode(text: String): OpenCodePairingLink? {
            val trimmed = text.trimmedWhitespace()
            if (trimmed.startsWith("{")) return decodePayload(trimmed)?.let(::validatedLink)
            return decodeDeepLink(trimmed)?.let(::validatedLink)
                ?: decodePairPage(trimmed)?.let(::validatedLink)
                ?: decodeCodexPlusLink(trimmed)
                ?: decodeLink(trimmed)
        }

        /**
         * The first address that keeps [text], an otherwise well-formed pairing code, from
         * decoding; null when it isn't one or every address is fine. For the error only: one
         * unusable address still rejects the whole code.
         */
        fun unusableAddress(text: String): UnusableAddress? {
            val trimmed = text.trimmedWhitespace()
            val raw = if (trimmed.startsWith("{")) decodePayload(trimmed) else decodeDeepLink(trimmed) ?: decodePairPage(trimmed)
            if (raw == null) return null
            for (address in raw.urls) {
                val reason = originProblem(address) ?: continue
                return UnusableAddress(shownAddress(address), reason)
            }
            return null
        }

        /** [address] as an error may show it: no user name, password, query or fragment, at most 80 characters. */
        private fun shownAddress(address: String): String {
            var shown = address.trimmedWhitespace()
            val end = shown.indexOfFirst { it == '?' || it == '#' }
            if (end >= 0) shown = shown.substring(0, end)
            shown = shown.replace(userInfo, "://")
            if (shown.length > 80) shown = shown.take(79) + "…"
            return shown
        }

        private val userInfo = Regex("""://[^/]*@""")

        /**
         * [decode], or else the pairing link in text as people copy it: wrapped across
         * lines by a terminal (`opencode pair --remote`'s 88-character link plus its indent passes
         * 80 columns, and the TUI's `/pair` box is 29 wide), inside the command's whole output or a
         * sentence, or with brackets or punctuation around it. Every link in it with the first
         * one's code becomes one link with all their addresses (the TUI lists one per address). For
         * pasted, scanned and typed text; opened URLs are exact ([decode]).
         */
        fun decodeCopied(text: String): OpenCodePairingLink? {
            decode(text)?.let { return it }
            // A wrapped link goes on after the line break and the next line's indent; a blank line
            // or a line starting another link ends it. Taken first, so a code cut by the wrap isn't
            // read short from the first line.
            val unwrapped = text.replace(wrapBreak, "")
            val links = copiedLinks(unwrapped).ifEmpty { copiedLinks(text) }
            val first = links.firstOrNull() ?: return null
            val matching = links.filter {
                it.code == first.code && it.protocol == first.protocol && it.fingerprint == first.fingerprint
            }
            val origins = matching.flatMap { it.candidateOrigins }.distinct()
            // Rebuilding the link must keep which origins are public: a copied `cf` address uses
            // system-CA TLS, never the LAN certificate pin carried by the same link.
            val publicOrigins = matching.flatMap { it.publicOrigins }.distinct().filter { it in origins }
            return OpenCodePairingLink(
                origins[0],
                first.code,
                origins.drop(1),
                first.name,
                first.protocol,
                first.fingerprint,
                publicOrigins,
            )
        }

        private val wrapBreak = Regex("""[ \t]*\r?\n[ \t]*(?![ \t]*\r?\n|(?i:https?|opencode(?:-ios)?)://)""")
        private val copiedLink = Regex("""(?i)(?:https?|opencode(?:-ios)?)://[^\s<>"'`()\[\]{}]+""")

        private fun copiedLinks(text: String): List<OpenCodePairingLink> =
            copiedLink.findAll(text).mapNotNull { decode(it.value.trimEnd('.', ',', ';', ':', '!', '?')) }.toList()

        /** Whether [text] is `https://opencode.ai/pair`, even with a malformed fragment. */
        fun isPairPage(text: String): Boolean {
            val parts = UrlParts.parse(text.trimmedWhitespace()) ?: return false
            if (parts.scheme?.lowercase() != "https" || parts.host?.lowercase() != "opencode.ai") return false
            return parts.path == "/pair" || parts.path == "/pair/"
        }

        /** `https://opencode.ai/pair#<payload>`: base64url JSON in the fragment. Never log the fragment. */
        private fun decodePairPage(text: String): Payload? {
            if (!isPairPage(text)) return null
            val parts = UrlParts.parse(text) ?: return null
            if (parts.user != null || parts.password != null || parts.port != null || parts.rawQuery != null) return null
            val fragment = parts.rawFragment?.ifEmpty { null } ?: return null
            val json = base64URLDecoded(fragment) ?: return null
            return decodePayload(json)
        }

        /** Base64url with or without padding; null for anything else. */
        private fun base64URLDecoded(text: String): String? {
            if (!text.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_' || it == '=' }) return null
            var base64 = text.replace('-', '+').replace('_', '/').trim('=')
            base64 += "=".repeat((4 - base64.length % 4) % 4)
            val data = try { Base64.getDecoder().decode(base64) } catch (_: IllegalArgumentException) { return null }
            return try { Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(data)).toString() } catch (_: Exception) { null }
        }

        /**
         * Whether [text] uses the app's pairing deep-link scheme and host (`opencode://pair`,
         * `opencode-ios://pair`, `…://connect`), even when its query or code is malformed.
         */
        fun isPairingScheme(text: String): Boolean {
            val parts = UrlParts.parse(text.trimmedWhitespace()) ?: return false
            val scheme = parts.scheme?.lowercase() ?: return false
            if (scheme != "opencode" && scheme != "opencode-ios") return false
            val host = parts.host?.lowercase() ?: return false
            return host == "pair" || host == "connect"
        }

        /** Whether [text] is an HTTP(S) URL targeting the reserved `/auth/connect` pairing route. */
        fun isPairingHTTPPath(text: String): Boolean {
            val parts = UrlParts.parse(text.trimmedWhitespace()) ?: return false
            val scheme = parts.scheme?.lowercase()
            if (scheme != "http" && scheme != "https") return false
            if (parts.host.isNullOrEmpty()) return false
            val segments = parts.path.split("/").filter { it.isNotEmpty() }
            return segments.size >= 2 && segments[0] == "auth" && segments[1] == "connect"
        }

        /** Whether [text] targets a pairing deep link or the `/auth/connect` endpoint, decodable or not. */
        fun isPairingEndpoint(text: String): Boolean =
            isPairingScheme(text) || isPairingHTTPPath(text) || isPairPage(text) || isCodexPlusPairingLink(text)

        fun shouldHandleOpenURL(url: String): Boolean = decode(url) != null || isPairingEndpoint(url)

        /**
         * The URL to copy or share: for a valid pairing link its non-fetching deep link, so a
         * preview can't consume the single-use code; null for a malformed pairing link; else [url].
         */
        fun shareableURL(url: String): String? {
            if (!shouldHandleOpenURL(url)) return url
            return decode(url)?.deepLinkURL
        }

        /** A code and its addresses as listed, before [validatedLink] checks them. */
        @Serializable
        private data class Payload(
            val code: String,
            val urls: List<String>,
            val name: String? = null,
            val protocol: OpenCodeProtocol = OpenCodeProtocol.OpenCode,
            val fingerprint: String? = null,
            val publicOrigins: List<String> = emptyList(),
        )

        private fun decodePayload(text: String): Payload? {
            val payload = try { WireJson.decodeFromString(Payload.serializer(), text) } catch (_: Exception) { return null }
            if (payload.protocol == OpenCodeProtocol.CodexPlus) {
                val fields = try { WireJson.parseToJsonElement(text) as? JsonObject } catch (_: Exception) { null } ?: return null
                if (fields.keys.any { it !in setOf("code", "urls", "name", "protocol", "fingerprint", "publicOrigins") }) return null
            }
            if (!isCode(payload.code)) return null
            return payload
        }

        private fun decodeDeepLink(text: String): Payload? {
            if (!isPairingScheme(text)) return null
            val link = UrlParts.parse(text) ?: return null
            if (link.user != null || link.password != null || link.port != null || link.rawFragment != null) return null
            val queryItems = parseQueryItems(link.rawQuery)?.ifEmpty { null } ?: return null
            val pathCode: String? = if (link.path.isEmpty() || link.path == "/") null else {
                val parts = link.path.split("/")
                if (parts.size != 2 || parts[0].isNotEmpty() || parts[1].isEmpty()) return null
                parts[1]
            }
            var queryCode: String? = null
            val rawURLs = mutableListOf<String>()
            var linkName: String? = null
            var rawProtocol: String? = null
            var rawFingerprint: String? = null
            val rawPublicOrigins = mutableListOf<String>()
            for ((name, value) in queryItems) {
                when (name.lowercase()) {
                    "code" -> {
                        if (queryCode != null || value.isNullOrEmpty()) return null
                        queryCode = value
                    }
                    "url" -> {
                        if (value.isNullOrEmpty()) return null
                        rawURLs += value
                    }
                    "urls" -> {
                        val trimmed = value?.trimmedWhitespace()?.ifEmpty { null } ?: return null
                        if (trimmed.startsWith("[")) {
                            val decoded = try {
                                WireJson.decodeFromString(ListSerializer(String.serializer()), trimmed)
                            } catch (_: Exception) { return null }
                            if (decoded.isEmpty()) return null
                            rawURLs += decoded
                        } else {
                            rawURLs += trimmed
                        }
                    }
                    "name" -> {
                        if (linkName != null) return null
                        linkName = value.orEmpty()
                    }
                    "protocol" -> {
                        if (rawProtocol != null || value.isNullOrEmpty()) return null
                        rawProtocol = value
                    }
                    "fp" -> {
                        if (rawFingerprint != null || value.isNullOrEmpty()) return null
                        rawFingerprint = value
                    }
                    "cf" -> {
                        if (value.isNullOrEmpty()) return null
                        rawPublicOrigins += value
                    }
                    // Reject credential-bearing (`username`, `password`, `token`) or unknown parameters.
                    else -> return null
                }
            }
            if (pathCode != null && queryCode != null && pathCode != queryCode) return null
            val code = queryCode ?: pathCode ?: return null
            if (!isCode(code)) return null
            val protocol = when (rawProtocol?.lowercase()) {
                null -> OpenCodeProtocol.OpenCode
                "codexplus", "codex++" -> OpenCodeProtocol.CodexPlus
                else -> return null
            }
            val fingerprint = if (rawFingerprint == null) null else normalizedFingerprint(rawFingerprint) ?: return null
            return Payload(code, rawURLs, linkName, protocol, fingerprint, rawPublicOrigins)
        }

        private fun isCodexPlusPairingLink(text: String): Boolean {
            val link = UrlParts.parse(text.trimmedWhitespace()) ?: return false
            if (link.scheme?.lowercase() != "https" || link.host.isNullOrEmpty()) return false
            if (link.user != null || link.password != null || link.rawQuery != null) return false
            if (link.path.isNotEmpty() && link.path != "/") return false
            val fragment = link.rawFragment?.ifEmpty { null } ?: return false
            return parseQueryItems(fragment)?.any { it.first.equals("pair", ignoreCase = true) } == true
        }

        /**
         * A Codex++ remote-control link:
         * `https://<address>/#pair=<code>&fp=<sha256>&alt=<host,host>&net=<id>&ticket=<proof>&cf=<host>`.
         * `cf` names the public OpenTunnel/Cloudflare host and is never given the LAN `fp` pin;
         * `net`/`ticket` are accepted and ignored. The code and pin are never logged.
         */
        private fun decodeCodexPlusLink(text: String): OpenCodePairingLink? {
            val link = UrlParts.parse(text) ?: return null
            if (link.scheme?.lowercase() != "https" || link.host.isNullOrEmpty() || link.rawAuthority == null) return null
            if (link.user != null || link.password != null || link.rawQuery != null) return null
            if (link.path.isNotEmpty() && link.path != "/") return null
            if (link.port != null && link.port !in 1..65535) return null
            val fragment = link.rawFragment?.ifEmpty { null } ?: return null
            val items = parseQueryItems(fragment) ?: return null
            var rawPair: String? = null
            var rawFingerprint: String? = null
            var rawAlternates: String? = null
            var rawPublicHost: String? = null
            for ((name, value) in items) {
                when (name.lowercase()) {
                    "pair" -> {
                        if (rawPair != null || value.isNullOrEmpty()) return null
                        rawPair = value
                    }
                    "fp" -> {
                        if (rawFingerprint != null || value.isNullOrEmpty()) return null
                        rawFingerprint = value
                    }
                    "alt" -> {
                        if (rawAlternates != null) return null
                        rawAlternates = value
                    }
                    "cf" -> {
                        if (rawPublicHost != null || value.isNullOrEmpty()) return null
                        rawPublicHost = value
                    }
                    "net", "ticket" -> Unit
                    else -> return null
                }
            }
            val code = rawPair?.let(::normalizedCodexPlusCode) ?: return null
            val fingerprint = if (rawFingerprint == null) null else normalizedFingerprint(rawFingerprint) ?: return null
            val primary = normalizedOrigin("https://${link.rawAuthority}") ?: return null
            val alternates = rawAlternates?.split(',')?.map { it.trimmedWhitespace() }.orEmpty()
            // An explicit `alt` must list real hosts: `alt=`, a trailing comma, or a blank entry is malformed.
            if (rawAlternates != null && (alternates.isEmpty() || alternates.any { it.isEmpty() || it.any { c -> c.isWhitespace() || c in "/?#@," } })) {
                return null
            }
            val alternateOrigins = alternates.map { host ->
                val port = link.port?.let { ":$it" }.orEmpty()
                normalizedOrigin("https://$host$port") ?: return null
            }.distinct().filter { it != primary }
            val publicOrigin = rawPublicHost?.let { host ->
                // `cf` is a public hostname with an optional port (custom-port fixed tunnels carry
                // `host:port`): no scheme, path, credentials, whitespace or extra colons.
                if (host.any { it.isWhitespace() || it in "/?#@," }) return null
                if (host.count { it == ':' } > 1 || host.startsWith(':') || host.endsWith(':')) return null
                normalizedOrigin("https://$host") ?: return null
            }
            val publicOrigins = listOfNotNull(publicOrigin)
            val allAlternates = (alternateOrigins + publicOrigins).distinct().filter { it != primary }
            return OpenCodePairingLink(
                primary,
                code,
                allAlternates,
                protocol = OpenCodeProtocol.CodexPlus,
                fingerprint = fingerprint,
                publicOrigins = publicOrigins,
            )
        }

        /** One malformed address rejects the whole code. A blank name counts as none. */
        private fun validatedLink(listed: Payload): OpenCodePairingLink? {
            val code = if (listed.protocol == OpenCodeProtocol.CodexPlus) {
                normalizedCodexPlusCode(listed.code) ?: return null
            } else listed.code
            val addresses = listed.urls.map(::normalizedOrigin)
            if (addresses.isEmpty() || addresses.any { it == null }) return null
            val publicAddresses = listed.publicOrigins.map(::normalizedOrigin)
            if (publicAddresses.any { it == null }) return null
            val publicOrigins = publicAddresses.filterNotNull().distinct()
            val origins = (addresses.filterNotNull() + publicOrigins).distinct()
            val name = listed.name?.trimmedWhitespace()?.ifEmpty { null }
            if (listed.protocol == OpenCodeProtocol.CodexPlus && origins.any { !it.startsWith("https://") }) return null
            // A Codex++ pin stored in a JSON payload must be as well-formed as one from a link.
            val fingerprint = when {
                listed.protocol != OpenCodeProtocol.CodexPlus -> listed.fingerprint
                listed.fingerprint == null -> null
                else -> normalizedFingerprint(listed.fingerprint) ?: return null
            }
            return OpenCodePairingLink(
                origins[0],
                code,
                origins.drop(1),
                name,
                listed.protocol,
                fingerprint,
                publicOrigins,
            )
        }

        private fun decodeLink(text: String): OpenCodePairingLink? {
            val link = UrlParts.parse(text) ?: return null
            val parts = link.path.split("/")
            if (parts.size != 4 || parts[0].isNotEmpty() || parts[1] != "auth" || parts[2] != "connect" || !isCode(parts[3])) return null
            val scheme = link.scheme ?: return null
            val authority = link.rawAuthority ?: return null
            var origin = "$scheme://$authority"
            link.rawQuery?.let { origin += "?$it" }
            link.rawFragment?.let { origin += "#$it" }
            val address = normalizedOrigin(origin) ?: return null
            return OpenCodePairingLink(address, parts[3])
        }

        /** A server base URL normalized to its origin: HTTP(S), a host, no credentials, query, fragment or path. */
        private fun normalizedOrigin(address: String): String? {
            if (originProblem(address) != null) return null
            val parts = UrlParts.parse(address) ?: return null
            val scheme = parts.scheme?.lowercase() ?: return null
            val authority = (parts.rawAuthority ?: return null).removeSuffix(":")
            return "$scheme://$authority"
        }

        /** Why [address] can't be a server's base URL, finishing “it …”; null when it can. */
        private fun originProblem(address: String): String? {
            val parts = UrlParts.parse(address) ?: return localized(R.string.server_pairing_origin_not_web_address)
            val scheme = parts.scheme?.lowercase()
            if (scheme != "http" && scheme != "https") return localized(R.string.server_pairing_origin_bad_scheme)
            if (parts.host.isNullOrEmpty() || parts.rawAuthority == null) return localized(R.string.server_pairing_origin_no_host)
            if (parts.user != null || parts.password != null) return localized(R.string.server_pairing_origin_credentials)
            if (parts.rawQuery != null || parts.rawFragment != null) return localized(R.string.server_pairing_origin_query)
            parts.port?.let { if (it !in 1..65535) return localized(R.string.server_pairing_origin_port) }
            if (parts.path.isNotEmpty() && parts.path != "/") return localized(R.string.server_pairing_origin_path)
            return null
        }

        private fun originDedupKey(origin: String): String {
            val parts = UrlParts.parse(origin.trimmedWhitespace())
            val scheme = parts?.scheme?.lowercase()
            val host = parts?.host?.lowercase()
            if (scheme == null || host.isNullOrEmpty()) return origin.lowercase()
            val port = parts.port ?: if (scheme == "https") 443 else 80
            return "$scheme://$host:$port"
        }

        /** Base64url, as the server mints them. */
        private fun isCode(code: String): Boolean =
            code.isNotEmpty() && code.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_' }

        private fun normalizedCodexPlusCode(raw: String): String? {
            if (raw.any { it !in 'A'..'Z' && it !in 'a'..'z' && it !in '0'..'9' && it != '-' && !it.isWhitespace() }) return null
            val code = raw.uppercase().filter { it in 'A'..'Z' || it in '0'..'9' }
            return code.takeIf { it.length == 8 }
        }

        private fun normalizedFingerprint(raw: String): String? {
            val normalized = raw.trimmedWhitespace().replace(":", "").lowercase()
            return normalized.takeIf { it.length == 64 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }
        }
    }
}
