package ai.opencode.server.codexpp

import ai.opencode.server.OpenCodeClientError
import ai.opencode.server.OpenCodeServer
import ai.opencode.server.ServerLinkStore
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * The desktop can change this phone's permission mode while it stays paired. The paired role is
 * only the starting value: `/api/me`, thread views (`viewerRole`) and a 403 answer refresh the
 * effective role in memory, keyed per pairing so a new pairing or another server keeps its own.
 */
internal object CodexPlusRoleCache {
    private val ROLES = setOf("view", "message", "full")
    private val roles = ConcurrentHashMap<String, String>()

    fun normalize(role: String?): String? = role?.trim()?.lowercase()?.takeIf { it in ROLES }

    private fun key(server: OpenCodeServer): String {
        // The device token identifies the pairing: re-pairing starts again from the paired role.
        val credential = MessageDigest.getInstance("SHA-256")
            .digest(server.password.toByteArray())
            .take(8)
            .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
        return "${server.persistenceID}|$credential"
    }

    fun remember(server: OpenCodeServer, role: String?) {
        val valid = normalize(role) ?: return
        if (server.isCodexPlus) roles[key(server)] = valid
    }

    fun effective(server: OpenCodeServer): String? =
        normalize(if (server.isCodexPlus) roles[key(server)] else null) ?: normalize(server.codexPlusRole)
}

/** Reads the current role from the desktop without failing the caller; used on health and 403. */
internal suspend fun refreshCodexPlusRole(server: OpenCodeServer): String? {
    if (!server.isCodexPlus) return null
    return try {
        val data = codexPlusRequest(
            server = server,
            method = "GET",
            path = "/api/me",
            timeout = ServerLinkStore.probeTimeout,
            followsRedirects = false,
            isConnectionProbe = true,
        ) as? JsonObject ?: return null
        val role = (data["role"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        CodexPlusRoleCache.remember(server, role)
        CodexPlusRoleCache.normalize(role)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: OpenCodeClientError) {
        null
    }
}

/** Thread views and `/api/me` payloads carry the current role; remember it when present. */
internal fun rememberCodexPlusRole(server: OpenCodeServer, data: JsonObject) {
    if (!server.isCodexPlus) return
    val direct = (data["viewerRole"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        ?: (data["role"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
    CodexPlusRoleCache.remember(server, direct)
    val nested = (data["view"] as? JsonObject)?.let { (it["viewerRole"] as? JsonPrimitive)?.takeIf { p -> p.isString }?.contentOrNull }
        ?: (data["thread"] as? JsonObject)?.let { (it["viewerRole"] as? JsonPrimitive)?.takeIf { p -> p.isString }?.contentOrNull }
    CodexPlusRoleCache.remember(server, nested)
}
