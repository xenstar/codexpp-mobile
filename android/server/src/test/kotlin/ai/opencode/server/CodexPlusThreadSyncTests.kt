package ai.opencode.server

import ai.opencode.server.codexpp.CodexPlusThreadSync
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure validation and merge rules for Codex++ incremental thread views. */
class CodexPlusThreadSyncTests {
    private fun obj(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    private fun cursor(seq: Int): String = "${10 + seq}." + seq.toString(16).padStart(2, '0').repeat(32)

    private fun baseline(prefix: String = "p1", turns: String = """[
        {"turnId":"turn-1","items":[{"id":"u1","type":"userMessage","text":"Run"},{"id":"a1","type":"agentMessage","text":"Hel"}]}
    ]"""): CodexPlusThreadSync.Baseline =
        CodexPlusThreadSync.baselineFromView(
            obj("""{"threadId":"t1","prefix":"$prefix","turns":$turns}"""),
            "t1",
        )!!

    @Test
    fun baselineNeedsMatchingThreadAndAPrefixField() {
        val view = obj("""{"threadId":"t1","prefix":"abc","turns":[{"turnId":"turn-1","items":[]}]}""")
        assertEquals("abc", CodexPlusThreadSync.baselineFromView(view, "t1")!!.prefix)
        assertNull(CodexPlusThreadSync.baselineFromView(view, "t2"))
        // Desktop sends `""` for live threads with zero or one turn: a valid, usable baseline.
        assertEquals("", CodexPlusThreadSync.baselineFromView(obj("""{"threadId":"t1","prefix":"","turns":[]}"""), "t1")!!.prefix)
        assertNull(CodexPlusThreadSync.baselineFromView(obj("""{"threadId":"t1","turns":[]}"""), "t1"))
        assertNull(CodexPlusThreadSync.baselineFromView(obj("""{"prefix":"abc","turns":[]}"""), "t1"))
        assertNull(CodexPlusThreadSync.baselineFromView(obj("""{"threadId":"t1","prefix":"abc","turns":["x"]}"""), "t1"))
    }

    @Test
    fun baselineUsesTurnHistoryWhenPresent() {
        val view = obj(
            """{"threadId":"t1","prefix":"abc","turnHistory":{"history":[{"turnId":"live","items":[]}]},"turns":[{"turnId":"disk","items":[]}]}""",
        )
        val baseline = CodexPlusThreadSync.baselineFromView(view, "t1")!!
        assertEquals(listOf("live"), baseline.turns.map { it["turnId"].toString().trim('"') })
    }

    @Test
    fun deltaAppliesAppendAndTrailingTurns() {
        val previous = CodexPlusThreadSync.acceptView(
            obj(
                """{"type":"view","seq":1,"prefix":"p1","cursor":"${cursor(1)}",
                   "view":{"threadId":"t1","turns":[{"turnId":"turn-1","items":[
                     {"id":"u1","type":"userMessage","text":"Run"},
                     {"id":"a1","type":"agentMessage","text":"Hel"}]}]}}""",
            ),
            "t1",
        )!!.baseline
        val accepted = CodexPlusThreadSync.accept(
            previous,
            obj(
                """{"type":"delta","seq":2,"base":1,"prefix":"p2","cursor":"${cursor(2)}","keep":0,
                   "meta":{"threadId":"t1","title":"Work","cwd":"/work/app","runtime":"active"},
                   "turns":[{"turnId":"turn-2","items":[{"id":"a2","type":"agentMessage","text":"Done"}]}],
                   "append":{"index":1,"text":"lo"}}""",
            ),
            "t1",
        )
        assertNotNull(accepted)
        accepted!!
        assertEquals(2, accepted.seq)
        assertEquals("p2", accepted.baseline.prefix)
        assertEquals(2, accepted.baseline.seq)
        assertEquals(cursor(2), accepted.baseline.cursor)
        assertEquals(2, accepted.baseline.turns.size)
        val firstItems = accepted.baseline.turns[0]["items"]!!
        assertTrue(firstItems.toString().contains(""""text":"Hello""""))
        assertEquals("Run", (accepted.data["turns"] as kotlinx.serialization.json.JsonArray)[0].let { turn ->
            val items = (turn as JsonObject)["items"] as kotlinx.serialization.json.JsonArray
            ((items[0] as JsonObject)["text"] as kotlinx.serialization.json.JsonPrimitive).content
        })
        assertEquals("t1", (accepted.data["threadId"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals("active", (accepted.data["runtime"] as kotlinx.serialization.json.JsonPrimitive).content)

        // The baseline that was passed in is not mutated.
        assertTrue(previous.turns[0]["items"].toString().contains(""""text":"Hel""""))
        assertFalse(previous.turns[0]["items"].toString().contains(""""text":"Hello""""))
    }

    @Test
    fun appendOnASecondTurnUsesKeepAsItsIndex() {
        val previous = CodexPlusThreadSync.acceptView(
            obj(
                """{"type":"view","seq":1,"prefix":"p1","cursor":"${cursor(1)}","view":{"threadId":"t1","turns":[
                   {"turnId":"turn-1","items":[{"id":"a1","type":"agentMessage","text":"one"}]},
                   {"turnId":"turn-2","items":[{"id":"a2","type":"agentMessage","text":"two"}]}]}}""",
            ),
            "t1",
        )!!.baseline
        val accepted = CodexPlusThreadSync.accept(
            previous,
            obj(
                """{"type":"delta","seq":2,"base":1,"prefix":"p2","keep":1,
                   "meta":{"threadId":"t1"},"turns":[{"turnId":"turn-3","items":[]}],
                   "append":{"index":0,"text":"!"}}""",
            ),
            "t1",
        )!!
        assertEquals(listOf("turn-1", "turn-2", "turn-3"), accepted.baseline.turns.map { it["turnId"].toString().trim('"') })
        assertTrue(accepted.baseline.turns[1]["items"].toString().contains(""""text":"two!""""))
        assertTrue(accepted.baseline.turns[0]["items"].toString().contains(""""text":"one""""))
    }

    @Test
    fun deltaWithoutAppendTruncatesAtKeep() {
        val previous = baseline(
            turns = """[
                {"turnId":"turn-1","items":[]},
                {"turnId":"turn-2","items":[]},
                {"turnId":"turn-3","items":[]}
            ]""",
        )
        val accepted = CodexPlusThreadSync.accept(
            previous,
            obj(
                """{"type":"delta","seq":1,"base":0,"prefix":"p1","keep":1,
                   "meta":{"threadId":"t1","cwd":"/work/app"},"turns":[{"turnId":"turn-new","items":[]}]}""",
            ),
            "t1",
        )!!
        assertEquals(listOf("turn-1", "turn-new"), accepted.baseline.turns.map { it["turnId"].toString().trim('"') })

        // keep == size is a pure append.
        val appended = CodexPlusThreadSync.accept(
            previous,
            obj(
                """{"type":"delta","seq":1,"base":0,"prefix":"p1","keep":3,
                   "meta":{"threadId":"t1","cwd":"/work/app"},"turns":[{"turnId":"turn-new","items":[]}]}""",
            ),
            "t1",
        )!!
        assertEquals(4, appended.baseline.turns.size)
    }

    @Test
    fun malformedOrMismatchedDeltasAreRejected() {
        val previous = baseline()
        // `keep` excludes the appended turn: on a one-turn baseline only keep=0 can append.
        val good = """{"type":"delta","seq":1,"base":0,"prefix":"p1","cursor":"${cursor(1)}","keep":0,
            "meta":{"threadId":"t1","cwd":"/work/app"},"turns":[],
            "append":{"index":1,"text":"lo"}}"""
        assertNotNull(CodexPlusThreadSync.accept(previous, obj(good), "t1"))

        val rejected = listOf(
            good.replace("\"seq\":1", "\"seq\":2"),
            good.replace("\"base\":0", "\"base\":1"),
            good.replace("\"prefix\":\"p1\"", "\"prefix\":\"\""),
            good.replace("\"prefix\":\"p1\"", "\"prefix\":null"),
            good.replace("\"prefix\":\"p1\"", "\"prefix\":\"p2\""),
            good.replace("\"threadId\":\"t1\"", "\"threadId\":\"t2\""),
            good.replace("\"threadId\":\"t1\",", ""),
            good.replace("\"keep\":0", "\"keep\":-1"),
            good.replace("\"keep\":0", "\"keep\":5"),
            good.replace("\"keep\":0", "\"keep\":1"),
            good.replace("\"index\":1", "\"index\":2"),
            good.replace("\"index\":1", "\"index\":-1"),
            good.replace("\"text\":\"lo\"", "\"text\":5"),
            good.replace("\"turns\":[]", "\"turns\":[\"not-a-turn\"]"),
            good.replace("\"turns\":[]", "\"turns\":null"),
            good.replace("\"meta\":{\"threadId\":\"t1\",\"cwd\":\"/work/app\"},", ""),
            good.replace("\"cursor\":\"${cursor(1)}\"", "\"cursor\":\"bad\""),
            good.replace("\"cursor\":\"${cursor(1)}\"", "\"cursor\":5"),
            good.replace("\"cursor\":\"${cursor(1)}\"", "\"cursor\":\"${cursor(1)}0\""),
            """{"type":"view","seq":1,"prefix":"p2","view":{"threadId":"t1","turns":[]}}""",
            """{"type":"error","message":"busy"}""",
            """{"type":"closed","reconnect":true}""",
            """{"type":"revoked"}""",
            """{"type":"unknown"}""",
        )
        for (frame in rejected) {
            assertNull(frame, CodexPlusThreadSync.accept(previous, obj(frame), "t1"))
        }
    }

    @Test
    fun continuingDeltaRequiresPreviousSequenceBaseAndMatchingResetPrefix() {
        val previous = CodexPlusThreadSync.Baseline(
            prefix = "p1",
            turns = listOf(obj("""{"turnId":"turn-1","items":[]}""")),
            seq = 4,
            cursor = cursor(4),
        )
        val good = """{"type":"delta","seq":5,"base":4,"prefix":"p5","cursor":"${cursor(5)}","keep":0,
            "meta":{"threadId":"t1"},"turns":[]}"""
        assertEquals(5, CodexPlusThreadSync.accept(previous, obj(good), "t1")!!.seq)

        val rejected = listOf(
            good.replace("\"seq\":5", "\"seq\":6"),
            good.replace("\"base\":4", "\"base\":3"),
            good.replace("\"seq\":5", "\"seq\":4"),
            // A reset (base 0, seq 1) with the wrong prefix is rejected, not merged.
            """{"type":"delta","seq":1,"base":0,"prefix":"p2","keep":0,"meta":{"threadId":"t1"},"turns":[]}""",
        )
        for (frame in rejected) {
            assertNull(frame, CodexPlusThreadSync.accept(previous, obj(frame), "t1"))
        }
        val reset = CodexPlusThreadSync.accept(
            previous,
            obj("""{"type":"delta","seq":1,"base":0,"prefix":"p1","cursor":"${cursor(1)}","keep":0,"meta":{"threadId":"t1"},"turns":[]}"""),
            "t1",
        )!!
        assertEquals(1, reset.baseline.seq)
    }

    @Test
    fun appendToATurnWithoutTextIsRejected() {
        val previous = baseline(turns = """[{"turnId":"turn-1","items":[{"id":"a1","type":"agentMessage"}]}]""")
        assertNull(
            CodexPlusThreadSync.accept(
                previous,
                obj(
                    """{"type":"delta","seq":1,"base":0,"prefix":"p1","keep":0,
                       "meta":{"threadId":"t1"},"turns":[],"append":{"index":0,"text":"lo"}}""",
                ),
                "t1",
            ),
        )
    }

    @Test
    fun framePredicates() {
        assertTrue(CodexPlusThreadSync.isPong(obj("""{"type":"pong"}""")))
        assertFalse(CodexPlusThreadSync.isPong(obj("""{"type":"delta"}""")))
        assertTrue(CodexPlusThreadSync.isRevoked(obj("""{"type":"revoked"}""")))
        assertFalse(CodexPlusThreadSync.isRevoked(obj("""{"type":"view"}""")))
    }

    @Test
    fun aFirstFrameViewSeedsTheBaselineFromItsPrefix() {
        val frame = obj(
            """{"type":"view","seq":1,"prefix":"p1","cursor":"${cursor(1)}","view":{"threadId":"t1","title":"Work","cwd":"/work/app",
               "turnHistory":{"history":[{"turnId":"live","items":[{"id":"a1","type":"agentMessage","text":"Hi"}]}]},"turns":[]}}""",
        )
        val accepted = CodexPlusThreadSync.acceptView(frame, "t1")!!
        assertEquals(1, accepted.seq)
        assertEquals("p1", accepted.baseline.prefix)
        assertEquals(1, accepted.baseline.seq)
        assertEquals(cursor(1), accepted.baseline.cursor)
        assertEquals(listOf("live"), accepted.baseline.turns.map { it["turnId"].toString().trim('"') })
        assertEquals("t1", (accepted.data["threadId"] as kotlinx.serialization.json.JsonPrimitive).content)
    }

    @Test
    fun aViewFrameWithoutAThreadOrUsableTurnsIsRejected() {
        val good = """{"type":"view","seq":1,"prefix":"p1","cursor":"${cursor(1)}","view":{"threadId":"t1","turns":[{"turnId":"turn-1","items":[]}]}}"""
        assertNotNull(CodexPlusThreadSync.acceptView(obj(good), "t1"))
        val rejected = listOf(
            good.replace("\"seq\":1", "\"seq\":2"),
            good.replace("\"prefix\":\"p1\"", "\"prefix\":null"),
            good.replace("\"threadId\":\"t1\"", "\"threadId\":\"t2\""),
            good.replace("\"threadId\":\"t1\",", ""),
            good.replace("\"cursor\":\"${cursor(1)}\"", "\"cursor\":\"bad\""),
            good.replace("\"turns\":[{\"turnId\":\"turn-1\",\"items\":[]}]", "\"turns\":[\"x\"]"),
            good.replace("\"turns\":[{\"turnId\":\"turn-1\",\"items\":[]}]", "\"turns\":null"),
            """{"type":"delta","seq":1,"base":0,"prefix":"p2","keep":0,"meta":{"threadId":"t1"},"turns":[]}""",
            good.replace("\"view\":{", "\"view\":\"oops\",\"x\":{"),
        )
        for (frame in rejected) {
            assertNull(frame, CodexPlusThreadSync.acceptView(obj(frame), "t1"))
        }
    }

    @Test
    fun emptyPrefixViewAndContinuingDeltasAreAcceptedAndMissingCursorClearsResume() {
        val viewFrame = """{"type":"view","seq":1,"prefix":"","cursor":"${cursor(1)}","view":{"threadId":"t1","turns":[
            {"turnId":"turn-1","items":[{"id":"a1","type":"agentMessage","text":"Hel"}]}]}}"""
        val view = CodexPlusThreadSync.acceptView(obj(viewFrame), "t1")!!
        assertEquals("", view.baseline.prefix)
        assertEquals(1, view.baseline.seq)
        assertEquals(cursor(1), view.baseline.cursor)

        // Desktop omits `cursor` for turns without a text item; the valid frame must still merge
        // and the old resume cursor must be cleared rather than reused.
        val delta = CodexPlusThreadSync.accept(
            view.baseline,
            obj(
                """{"type":"delta","seq":2,"base":1,"prefix":"","keep":0,
                   "meta":{"threadId":"t1","cwd":"/work/app"},"turns":[],
                   "append":{"index":0,"text":"lo"}}""",
            ),
            "t1",
        )!!
        assertEquals(2, delta.baseline.seq)
        assertEquals("", delta.baseline.prefix)
        assertNull(delta.baseline.cursor)
        assertTrue(delta.baseline.turns.single()["items"].toString().contains(""""text":"Hello""""))

        // The next delta is validated against the empty prefix of a still-short thread.
        val continued = CodexPlusThreadSync.accept(
            delta.baseline,
            obj(
                """{"type":"delta","seq":3,"base":2,"prefix":"","keep":0,
                   "meta":{"threadId":"t1"},"turns":[],
                   "append":{"index":0,"text":"!"}}""",
            ),
            "t1",
        )!!
        assertEquals(3, continued.baseline.seq)
        assertTrue(continued.baseline.turns.single()["items"].toString().contains(""""text":"Hello!""""))

        // A resume miss resets with base 0; it is valid only with a nonempty matching held prefix.
        assertNull(
            CodexPlusThreadSync.accept(
                view.baseline,
                obj("""{"type":"delta","seq":1,"base":0,"prefix":"","keep":0,"meta":{"threadId":"t1"},"turns":[]}"""),
                "t1",
            ),
        )
        val withoutCursor = obj(viewFrame.replace(",\"cursor\":\"${cursor(1)}\"", ""))
        assertNull(CodexPlusThreadSync.acceptView(withoutCursor, "t1")!!.baseline.cursor)
    }
}
