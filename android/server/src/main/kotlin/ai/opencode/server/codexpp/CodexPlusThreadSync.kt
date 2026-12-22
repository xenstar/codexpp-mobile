package ai.opencode.server.codexpp

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Client-side rules for Codex++ incremental thread reads.
 *
 * A [Baseline] is the last server-validated `prefix` (SHA-256 over completed turns) together with
 * the raw turns it covers. Threads with zero or one turn have no completed turns to hash, so an
 * empty `prefix` is a valid baseline value for them (it is simply not sent as `have`). A stream
 * frame is applied only when it is structurally valid and matches that baseline; anything else
 * returns null so the adapter falls back to a full GET. This is not a cache: the server decides
 * whether a delta is still valid, and a new prefix replaces the baseline after every accepted frame.
 */
internal object CodexPlusThreadSync {
    data class Baseline(
        val prefix: String,
        val turns: List<JsonObject>,
        /** Last acknowledged stream sequence; 0 when seeded by a plain GET. */
        val seq: Int = 0,
        /** Opaque resume cursor issued with [seq]; null when the server did not issue one. */
        val cursor: String? = null,
    )

    data class Accepted(val seq: Int, val data: JsonObject, val baseline: Baseline)

    private data class Append(val index: Int, val text: String)

    private sealed interface Frame {
        data class Delta(
            val seq: Int,
            val base: Int,
            val prefix: String,
            val cursor: String?,
            val keep: Int,
            val meta: JsonObject,
            val turns: List<JsonObject>,
            val append: Append?,
        ) : Frame

        data class View(val seq: Int, val prefix: String, val cursor: String?, val view: JsonObject) : Frame
    }

    /**
     * The baseline carried by a full GET (`?viewer=1&sync=1`) response body, or null when the
     * server does not support incremental sync (no prefix field), the response is for another
     * thread, or its turns are not usable for patching. An empty prefix is accepted: desktop sends
     * it for live threads with zero or one turn.
     */
    fun baselineFromView(data: JsonObject, threadID: String): Baseline? {
        if (data.strictString("threadId") != threadID) return null
        val prefix = data.strictString("prefix") ?: return null
        return Baseline(prefix, turnsOf(data) ?: return null)
    }

    fun isPong(frame: JsonObject): Boolean = frame.strictString("type") == "pong"

    fun isRevoked(frame: JsonObject): Boolean = frame.strictString("type") == "revoked"

    /**
     * Accepts a `delta` that validates against [baseline] and [threadID], merging it into a full
     * thread view body. A continuing delta must carry `base == baseline.seq` and
     * `seq == baseline.seq + 1`; a sequence reset (`base == 0, seq == 1`) is accepted only when
     * the frame prefix still matches the held nonempty prefix (a reset can never carry an empty
     * prefix). Continuing deltas (`base > 0`) may carry an empty prefix: desktop omits it for
     * zero/one-turn threads. `view`, `error`, `closed`, `revoked`, malformed frames, or any
     * mismatch return null: the caller must discard the baseline and read a fresh full view.
     */
    fun accept(baseline: Baseline, frame: JsonObject, threadID: String): Accepted? {
        val delta = parseFrame(frame) as? Frame.Delta ?: return null
        if (delta.meta.strictString("threadId") != threadID) return null
        if (delta.cursor != null && !validCursor(delta.cursor)) return null
        val sequenceValid = when {
            delta.base == 0 -> delta.seq == 1 && baseline.prefix.isNotEmpty() && baseline.prefix == delta.prefix
            baseline.seq > 0 -> delta.base == baseline.seq && delta.seq == baseline.seq + 1
            else -> false
        }
        if (!sequenceValid) return null

        val previous = baseline.turns
        val merged = ArrayList<JsonObject>(previous.size + delta.turns.size + 1)
        val append = delta.append
        if (delta.keep !in 0..previous.size) return null
        merged += previous.subList(0, delta.keep)
        if (append != null) {
            // `keep` excludes the appended turn: the append patches `previous.turns[keep]` and
            // that patched turn is pushed before the frame's trailing turns.
            if (delta.keep >= previous.size) return null
            val patched = appendText(previous[delta.keep], append) ?: return null
            merged += patched
        }
        merged += delta.turns
        val turns = merged.toList()

        val data = LinkedHashMap<String, JsonElement>(delta.meta)
        // The merged turns replace any history block the metadata may carry.
        data.remove("turnHistory")
        data["turns"] = JsonArray(turns)
        data["prefix"] = JsonPrimitive(delta.prefix)
        return Accepted(
            seq = delta.seq,
            data = JsonObject(data),
            baseline = Baseline(delta.prefix, turns, seq = delta.seq, cursor = delta.cursor),
        )
    }

    /**
     * Accepts a first-frame full `view` (seq 1): the stream sends one when it has no usable
     * baseline (first read, or completed history changed). The view becomes the new full body and
     * its frame-level prefix seeds the next delta request. The prefix may be empty for a live
     * thread with zero or one turn. A frame without a cursor clears any held resume cursor.
     */
    fun acceptView(frame: JsonObject, threadID: String): Accepted? {
        val view = parseFrame(frame) as? Frame.View ?: return null
        if (view.seq != 1) return null
        if (view.view.strictString("threadId") != threadID) return null
        val turns = turnsOf(view.view) ?: return null
        return Accepted(
            seq = view.seq,
            data = view.view,
            baseline = Baseline(view.prefix, turns, seq = view.seq, cursor = view.cursor),
        )
    }

    private fun turnsOf(view: JsonObject): List<JsonObject>? {
        val rawTurns = (view["turnHistory"] as? JsonObject)?.get("history") as? JsonArray
            ?: view["turns"] as? JsonArray
            ?: return null
        return rawTurns.map { it as? JsonObject ?: return null }
    }

    private fun appendText(turn: JsonObject, append: Append): JsonObject? {
        val items = turn["items"] as? JsonArray ?: return null
        if (append.index !in items.indices) return null
        val item = items[append.index] as? JsonObject ?: return null
        val text = item.strictString("text") ?: return null
        val patchedItem = LinkedHashMap<String, JsonElement>(item).apply {
            put("text", JsonPrimitive(text + append.text))
        }
        val patchedItems = ArrayList<JsonElement>(items.size).apply {
            items.forEachIndexed { index, element ->
                add(if (index == append.index) JsonObject(patchedItem) else element)
            }
        }
        return JsonObject(
            LinkedHashMap<String, JsonElement>(turn).apply {
                put("items", JsonArray(patchedItems))
            },
        )
    }

    private fun parseFrame(root: JsonObject): Frame? = when (root.strictString("type")) {
        "delta" -> {
            val seq = root.strictInt("seq") ?: return null
            val base = root.strictInt("base") ?: return null
            val prefix = root.strictString("prefix") ?: return null
            val rawCursor = root.cursorField()
            if (rawCursor == INVALID_CURSOR) return null
            val cursor = rawCursor.takeIf { it != ABSENT_CURSOR }
            val keep = root.strictInt("keep") ?: return null
            val meta = root["meta"] as? JsonObject ?: return null
            val rawTurns = root["turns"] as? JsonArray ?: return null
            val turns = rawTurns.map { it as? JsonObject ?: return null }
            val append = when (val raw = root["append"]) {
                null, is JsonNull -> null
                is JsonObject -> Append(
                    index = raw.strictInt("index") ?: return null,
                    text = raw.strictString("text") ?: return null,
                )
                else -> return null
            }
            Frame.Delta(seq, base, prefix, cursor, keep, meta, turns, append)
        }
        "view" -> {
            val seq = root.strictInt("seq") ?: return null
            val prefix = root.strictString("prefix") ?: return null
            val rawCursor = root.cursorField()
            if (rawCursor == INVALID_CURSOR) return null
            val cursor = rawCursor.takeIf { it != ABSENT_CURSOR }
            val view = root["view"] as? JsonObject ?: return null
            Frame.View(seq, prefix, cursor, view)
        }
        else -> null
    }

    /** [ABSENT_CURSOR] when absent/null, [INVALID_CURSOR] when present but malformed. */
    private fun JsonObject.cursorField(): String {
        val raw = this["cursor"] ?: return ABSENT_CURSOR
        if (raw is JsonNull) return ABSENT_CURSOR
        val primitive = raw as? JsonPrimitive ?: return INVALID_CURSOR
        if (!primitive.isString) return INVALID_CURSOR
        val value = primitive.content
        return if (validCursor(value)) value else INVALID_CURSOR
    }

    private fun validCursor(cursor: String): Boolean {
        val dot = cursor.indexOf('.')
        if (dot <= 0 || dot != cursor.lastIndexOf('.')) return false
        val bytes = cursor.substring(0, dot)
        val digest = cursor.substring(dot + 1)
        if (bytes.any { it !in '0'..'9' }) return false
        if (digest.length != 64 || digest.any { it !in '0'..'9' && it !in 'a'..'f' && it !in 'A'..'F' }) return false
        return bytes.toLongOrNull()?.let { it in 0..0xFFFF_FFFFL } == true
    }

    /** Distinct from an absent cursor so parseFrame can reject malformed present values. */
    private const val ABSENT_CURSOR = "\u0000absent"
    private const val INVALID_CURSOR = "\u0000invalid"

    private fun JsonObject.strictString(name: String): String? =
        (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun JsonObject.strictInt(name: String): Int? {
        val primitive = this[name] as? JsonPrimitive ?: return null
        if (primitive is JsonNull || primitive.isString) return null
        return primitive.content.toIntOrNull()
    }
}
