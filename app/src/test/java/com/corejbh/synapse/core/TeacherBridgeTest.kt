package com.corejbh.synapse.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Stage B — the teacher bridge, driven through exactly the object the phone runs.
 *
 * The five things this file exists to prove (Kaya's Stage B gates):
 *
 *   ① the `before` snapshot is frozen before the teacher is asked, and the
 *      engine moving afterwards cannot rewrite it;
 *   ② `confidence < 0.65` is quarantined — 0.649 quarantined, 0.650 promoted;
 *   ③ a `USER_EXPLICIT` fact can never be overwritten by a teacher (and a
 *      teacher cannot claim that authority for itself);
 *   ④ `originTag` separation survives a restart, and teacher-off keeps recall
 *      and rollback working;
 *   ⑤ malformed JSON / GBNF-schema violations fall back to REJECT, never PASS.
 */
class TeacherBridgeTest {

    // --------------------------------------------------------------- fakes

    private class MapKV : KVStore {
        val map = HashMap<String, String>()
        override fun getString(key: String): String? = map[key]
        override fun putString(key: String, value: String) { map[key] = value }
    }

    private class FakeCore : TeacherCoreApi {
        var prediction = ""
        var serial = -1
        var scorePpm = 0
        var tier = 0
        var novel = false
        var snapshotCount = 0
        var refuseTeach = false
        val taught = mutableListOf<String>()
        var state = byteArrayOf(1)
        var restores = 0
        var flushes = 0

        /** Call order, so "snapshot before teach" can be asserted, not assumed. */
        val events = mutableListOf<String>()

        override fun captureSnapshot(prompt: String, topic: String): BeforeSnapshot {
            snapshotCount++
            events += "snapshot"
            return BeforeSnapshot(
                prompt = prompt,
                topic = topic,
                prediction = prediction,
                serial = serial,
                scorePpm = scorePpm,
                tier = tier,
                novel = novel,
                uncertain = serial <= 0 || scorePpm < 420_000,
                capturedAtMs = 0L,
            )
        }

        override fun applyCorrection(text: String): Int {
            events += "teach"
            if (refuseTeach) return -1
            taught += text
            state = state + byteArrayOf(text.length.toByte())
            return taught.size
        }

        override fun captureEngineState(): ByteArray? = state.copyOf()
        override fun restoreEngineState(bytes: ByteArray): Boolean {
            state = bytes.copyOf()
            restores++
            return true
        }

        override fun flush() { flushes++ }
    }

    private class ScriptedTeacher(private var raw: String) : TeacherEngine {
        val seen = mutableListOf<TeacherCase>()

        /** What the engine reports about its own tokens (v0.6.4: content only). */
        var signal: TeacherSignal? = null

        override val name: String = "scripted"
        override fun judge(case: TeacherCase): String {
            seen += case
            return raw
        }
        override fun lastSignal(): TeacherSignal? = signal
        fun answer(next: String) { raw = next }
    }

    private var tick = 0L

    private fun bridge(
        core: TeacherCoreApi,
        engine: TeacherEngine,
        kv: KVStore = MapKV(),
    ): TeacherBridge = TeacherBridge(
        store = TeacherMemoryStore(kv),
        quarantine = QuarantineStore(kv),
        engine = engine,
        core = core,
        clock = { 10_000L + (tick++) },
    ).also { it.teacherEnabled = true }

    /**
     * The bridge the Qwen engine actually runs with (v0.6.4): the rule-based
     * teacher keeps [TeacherCalibrator.None] because its numbers are exact by
     * construction, but a model's self-report must go through the calibrator.
     */
    private fun calibratedBridge(
        core: TeacherCoreApi,
        engine: TeacherEngine,
        kv: KVStore = MapKV(),
    ): TeacherBridge = TeacherBridge(
        store = TeacherMemoryStore(kv),
        quarantine = QuarantineStore(kv),
        engine = engine,
        core = core,
        clock = { 10_000L + (tick++) },
        calibrator = ConfidenceCalibrator(),
    ).also { it.teacherEnabled = true }

    private fun verdict(
        kind: TeacherVerdictKind,
        correction: String = "",
        rewardPpm: Int = 200_000,
        confidencePpm: Int = 900_000,
        origin: OriginTag = OriginTag.TEACHER_HINT,
    ): String = TeacherVerdictJson.encode(
        TeacherVerdict(kind, correction, rewardPpm, confidencePpm, origin)
    )

    private fun teacherCase(topic: String): TeacherCase = TeacherCase(
        id = 1L,
        reason = OfferReason.AUTO,
        before = BeforeSnapshot(
            prompt = topic,
            topic = topic,
            prediction = "",
            serial = -1,
            scorePpm = 0,
            tier = 0,
            novel = true,
            uncertain = true,
            capturedAtMs = 0L,
        ),
        reference = "",
        createdAtMs = 0L,
    )

    // --------------------------------------------------- ① before is frozen

    @Test
    fun beforeSnapshotIsFrozenBeforeTheTeacherSeesIt() {
        val core = FakeCore().apply {
            prediction = "내 강아지 이름은 콩이야"
            serial = 1
            scorePpm = 700_000
        }
        val engine = ScriptedTeacher(verdict(TeacherVerdictKind.CORRECT, "내 강아지 이름은 나비야"))
        val b = bridge(core, engine)

        val prompt = "강아지 이름"
        val case = b.observe(prompt, userStated = false, reason = OfferReason.POST_TURN)
        assertNotNull(case)

        // The engine moves after the case was queued — the record must not move.
        core.prediction = "내 강아지 이름은 나비야"
        core.serial = 2
        core.scorePpm = 900_000

        val r = b.drain()

        assertEquals("snapshot is captured once, at observe", 1, core.snapshotCount)
        assertEquals("내 강아지 이름은 콩이야", engine.seen.single().before.prediction)
        assertEquals(700_000, engine.seen.single().before.scorePpm)
        assertEquals(1, r.applied)

        val entry = b.journalFor(r.batchId).single()
        assertEquals(OriginTag.SYNAPSE_MEMORY, entry.before?.originTag)
        assertEquals("내 강아지 이름은 콩이야", entry.before?.text)
        assertEquals(OriginTag.TEACHER_HINT, entry.after.originTag)
        assertEquals("내 강아지 이름은 나비야", entry.after.text)
    }

    @Test
    fun aSnapshotPinnedByTheCallerIsUsedAsItIsAndNeverRecaptured() {
        val core = FakeCore().apply {
            prediction = "내 강아지 이름은 콩이야"
            serial = 1
            scorePpm = 800_000
        }
        val b = bridge(core, ScriptedTeacher(verdict(TeacherVerdictKind.PASS)))

        val pinned = b.captureBefore("강아지 이름")
        // Between the pin and the queue the caller teaches: the engine now answers
        // the same prompt with the text it just learned.
        core.prediction = "내 강아지 이름은 나비야"
        core.serial = 2
        core.scorePpm = 900_000

        val case = b.observe(
            "강아지 이름", userStated = false, reason = OfferReason.POST_TURN,
            reference = "내 강아지 이름은 콩이야", before = pinned,
        )

        assertEquals("captureBefore is the only capture", 1, core.snapshotCount)
        assertNotNull(case)
        assertEquals("내 강아지 이름은 콩이야", case!!.before.prediction)
        assertEquals(800_000, case.before.scorePpm)
        assertEquals("강아지 이름", case.before.topic)
    }

    @Test
    fun onlyNovelOrUncertainCasesAreOfferedAutomatically() {
        val core = FakeCore()
        val b = bridge(core, ScriptedTeacher(verdict(TeacherVerdictKind.PASS)))

        core.serial = 3
        core.scorePpm = 800_000
        core.novel = false
        assertNull("a confident prediction is not worth a teacher", b.observe("사실 A"))
        assertEquals(0, b.status().pending)
        assertEquals(1, b.status().skipped)

        core.serial = -1
        assertNotNull("nothing recalled is an uncertainty", b.observe("사실 A"))

        core.serial = 4
        core.scorePpm = 800_000
        core.novel = true
        assertNotNull("novel counts", b.observe("사실 C"))
        assertEquals(2, b.status().pending)
    }

    @Test
    fun postTurnAndIdleBatchesOfferEvenAConfidentCase() {
        val core = FakeCore().apply {
            serial = 7
            scorePpm = 900_000
            novel = false
            prediction = "사실"
        }
        val b = bridge(core, ScriptedTeacher(verdict(TeacherVerdictKind.PASS)))

        assertNotNull(b.observe("턴 A", userStated = false, reason = OfferReason.POST_TURN))
        assertNotNull(b.observe("턴 B", userStated = false, reason = OfferReason.IDLE_CHARGING))
        assertNull(b.observe("턴 C", userStated = false, reason = OfferReason.AUTO))
        assertEquals(2, b.status().pending)
    }

    @Test
    fun queueIsBoundedAndDeduplicatedByTopic() {
        val q = TeacherQueue(capacity = 2)
        assertTrue(q.offer(teacherCase("a")))
        assertFalse("same topic waits once", q.offer(teacherCase("a")))
        assertEquals(1, q.duplicates)
        assertTrue(q.offer(teacherCase("b")))
        assertFalse("capacity is a hard bound", q.offer(teacherCase("c")))
        assertEquals(1, q.droppedFull)
        assertEquals(listOf("a", "b"), q.peek().map { it.before.topic })
        assertEquals(listOf("a", "b"), q.take(5).map { it.before.topic })
        assertEquals(0, q.size())
    }

    // ---------------------------------------- ② confidence gate (0.649/0.650)

    @Test
    fun confidenceBelowTheGateIsQuarantinedAtExactly0649() {
        val core = FakeCore()
        val b = bridge(core, ScriptedTeacher(verdict(TeacherVerdictKind.CORRECT, "나비", confidencePpm = 649_000)))
        b.observe("강아지 이름", userStated = false, reason = OfferReason.POST_TURN)

        val r = b.drain()

        assertEquals(0, r.applied)
        assertEquals(1, r.quarantined)
        assertEquals(0, r.blockedUser)
        assertTrue("nothing reached the engine", core.taught.isEmpty())
        assertNull("no fact was created", b.memory("강아지 이름"))
        assertEquals(1, b.status().quarantine)
        assertEquals(listOf("confidence-below-gate"), b.quarantined().map { it.reason })
        assertEquals(0, b.status().applied)
    }

    @Test
    fun confidenceAtTheGateIsPromotedAtExactly0650() {
        val core = FakeCore()
        val engine = ScriptedTeacher(verdict(TeacherVerdictKind.CORRECT, "나비", confidencePpm = 650_000))
        val b = bridge(core, engine)
        b.observe("강아지 이름", userStated = false, reason = OfferReason.POST_TURN)

        val r = b.drain()

        assertEquals(1, r.applied)
        assertEquals(0, r.quarantined)
        assertEquals(listOf("나비"), core.taught)
        val fact = b.memory("강아지 이름")
        assertNotNull(fact)
        assertEquals(OriginTag.TEACHER_HINT, fact!!.originTag)
        assertEquals(650_000, fact.confidencePpm)
        assertEquals(0, b.status().quarantine)
        assertEquals(1, b.status().applied)
    }

    @Test
    fun theGateIsDecidedByTheDecimalTheTeacherWrote() {
        // 0.649999 is still below 0.65; 0.650001 is above it. No float rounding.
        assertEquals(649_999, TeacherVerdictParser.numberToPpm("0.649999"))
        assertEquals(650_000, TeacherVerdictParser.numberToPpm("0.65"))
        assertEquals(650_001, TeacherVerdictParser.numberToPpm("0.650001"))
        assertEquals(1_000_000, TeacherVerdictParser.numberToPpm("1"))
        assertEquals(-1_000_000, TeacherVerdictParser.numberToPpm("-1.0"))
    }

    // ------------------ ④ a seventh decimal is refused, never rounded up

    @Test
    fun aSeventhDecimalIsRefusedInsteadOfRounded() {
        // 0.6499999 is BELOW the 0.65 gate. Rounding the seventh digit used to
        // promote it to exactly 650_000 ppm — a promotion the teacher never asked
        // for. Six digits is ppm and is the only precision the gate can decide.
        assertNull(TeacherVerdictParser.numberToPpm("0.6499999"))
        assertNull(TeacherVerdictParser.numberToPpm("0.64999999"))
        assertNull(TeacherVerdictParser.numberToPpm("-0.2500001"))
        assertEquals("6 fraction digits is exact", 649_999, TeacherVerdictParser.numberToPpm("0.649999"))
        assertEquals(7, TeacherVerdictParser.fractionDigits("0.6499999"))

        fun body(reward: String, confidence: String) =
            "{\"verdict\":\"CORRECT\",\"correction\":\"x\",\"reward\":$reward," +
                "\"confidence\":$confidence,\"originTag\":\"TEACHER_HINT\"}"

        assertEquals(
            "schema:confidence-precision",
            (TeacherVerdictParser.parse(body("0", "0.6499999")) as TeacherParse.Rejected).reason,
        )
        assertEquals(
            "schema:reward-precision",
            (TeacherVerdictParser.parse(body("0.2000001", "0.9")) as TeacherParse.Rejected).reason,
        )
    }

    @Test
    fun aCaseAboutToBePromotedByARoundedDecimalIsQuarantinedInstead() {
        val core = FakeCore()
        val b = bridge(
            core,
            ScriptedTeacher(
                "{\"verdict\":\"CORRECT\",\"correction\":\"나비\",\"reward\":0.2," +
                    "\"confidence\":0.6499999,\"originTag\":\"TEACHER_HINT\"}"
            ),
        )
        b.observe("강아지 이름", userStated = false, reason = OfferReason.POST_TURN)

        val r = b.drain()

        assertEquals(0, r.applied)
        assertEquals(1, r.rejected)
        assertEquals(1, r.parseFailures)
        assertTrue("a rounded promotion is still no promotion", core.taught.isEmpty())
        assertNull(b.memory("강아지 이름"))
        assertEquals(listOf("schema:confidence-precision"), b.quarantined().map { it.reason })
    }

    // -------------------------------------------- ③ USER_EXPLICIT wins always

    @Test
    fun userExplicitFactCannotBeOverwrittenByATeacher() {
        val core = FakeCore().apply {
            prediction = "콩이"
            serial = 1
            scorePpm = 800_000
        }
        val engine = ScriptedTeacher(
            verdict(TeacherVerdictKind.CORRECT, "나비", rewardPpm = 900_000, confidencePpm = 999_000)
        )
        val b = bridge(core, engine)

        b.observe("강아지 이름은 콩이야", userStated = true, reason = OfferReason.POST_TURN)
        val r = b.drain()

        assertEquals(0, r.applied)
        assertEquals(1, r.blockedUser)
        assertTrue(core.taught.isEmpty())
        val fact = b.memory("강아지 이름은 콩이야")
        assertEquals(OriginTag.USER_EXPLICIT, fact?.originTag)
        assertEquals("강아지 이름은 콩이야", fact?.text)
    }

    @Test
    fun aTeacherCannotClaimUserOrSynapseAuthority() {
        for (forged in listOf(OriginTag.USER_EXPLICIT, OriginTag.SYNAPSE_MEMORY)) {
            val core = FakeCore()
            val b = bridge(core, ScriptedTeacher(verdict(TeacherVerdictKind.CORRECT, "나비", origin = forged)))
            b.observe("강아지 이름", userStated = false, reason = OfferReason.POST_TURN)

            val r = b.drain()

            assertEquals("$forged must be refused", 0, r.applied)
            assertEquals(1, r.rejected)
            assertNull(b.memory("강아지 이름"))
            assertTrue(core.taught.isEmpty())
            assertEquals(listOf("claimed-authority"), b.quarantined().map { it.reason })
        }
    }

    @Test
    fun aNewUserStatementBeatsAnAppliedTeacherHint() {
        val core = FakeCore()
        val b = bridge(core, ScriptedTeacher(verdict(TeacherVerdictKind.CORRECT, "나비")))
        b.observe("강아지 이름", userStated = false, reason = OfferReason.POST_TURN)
        b.drain()
        assertEquals(OriginTag.TEACHER_HINT, b.memory("강아지 이름")?.originTag)

        b.recordUserFact("강아지 이름", "강아지 이름은 콩이야")
        assertEquals(OriginTag.USER_EXPLICIT, b.memory("강아지 이름")?.originTag)
        assertEquals("강아지 이름은 콩이야", b.memory("강아지 이름")?.text)
    }

    // --------------------------- ④ origin separation, teacher off, restart, rollback

    @Test
    fun originTagsStaySeparatedAndTheSupersededTagIsJournaled() {
        val core = FakeCore().apply {
            prediction = "오늘 회의는 세 시에 시작해"
            serial = 4
            scorePpm = 820_000
        }
        val b = bridge(core, ScriptedTeacher(verdict(TeacherVerdictKind.CORRECT, "오늘 회의는 네 시에 시작해")))

        b.recordUserFact("강아지 이름", "콩이")
        b.observe("회의 시간", userStated = false, reason = OfferReason.POST_TURN)
        b.observe("새 사실", userStated = false, reason = OfferReason.POST_TURN)

        val r = b.drain()

        assertEquals(2, r.applied)
        assertEquals(OriginTag.USER_EXPLICIT, b.memory("강아지 이름")?.originTag)
        assertEquals(OriginTag.TEACHER_HINT, b.memory("회의 시간")?.originTag)
        assertEquals(OriginTag.TEACHER_HINT, b.memory("새 사실")?.originTag)

        val meeting = b.journalFor(r.batchId).first { it.topic == "회의 시간" }
        assertEquals(OriginTag.SYNAPSE_MEMORY, meeting.before?.originTag)
        assertEquals("오늘 회의는 세 시에 시작해", meeting.before?.text)
        assertEquals(OriginTag.TEACHER_HINT, meeting.after.originTag)
        assertEquals("오늘 회의는 네 시에 시작해", meeting.after.text)
    }

    @Test
    fun teacherOffKeepsFactsRecallAndQueueButAppliesNothing() {
        val core = FakeCore()
        val b = bridge(core, ScriptedTeacher(verdict(TeacherVerdictKind.CORRECT, "나비")))
        b.observe("강아지 이름", userStated = false, reason = OfferReason.POST_TURN)
        b.drain()
        assertEquals("나비", b.memory("강아지 이름")?.text)

        b.teacherEnabled = false
        b.observe("고양이 이름", userStated = false, reason = OfferReason.POST_TURN)
        assertEquals(0, b.status().pending)

        b.teacherEnabled = true
        b.observe("고양이 이름", userStated = false, reason = OfferReason.POST_TURN)
        b.teacherEnabled = false

        val r = b.drain()
        assertTrue(r.disabled)
        assertEquals(0, r.judged)
        assertEquals(1, b.status().pending)

        // Teacher off must not touch what the bridge already knows.
        assertEquals("나비", b.memory("강아지 이름")?.text)
        assertEquals(OriginTag.TEACHER_HINT, b.memory("강아지 이름")?.originTag)
    }

    @Test
    fun aRestartKeepsFactsTagsCountersQuarantineAndTheSwitch() {
        val kv = MapKV()
        val core = FakeCore()
        val engine = ScriptedTeacher(verdict(TeacherVerdictKind.CORRECT, "나비"))
        val first = bridge(core, engine, kv)
        first.observe("강아지 이름", userStated = false, reason = OfferReason.POST_TURN)
        first.drain()
        engine.answer(verdict(TeacherVerdictKind.UNCERTAIN, confidencePpm = 900_000))
        first.observe("모르는 것", userStated = false, reason = OfferReason.POST_TURN)
        first.drain()

        val second = TeacherBridge(
            store = TeacherMemoryStore(kv),
            quarantine = QuarantineStore(kv),
            engine = ScriptedTeacher(verdict(TeacherVerdictKind.PASS)),
            core = core,
            clock = { 20_000L + (tick++) },
        )

        assertTrue(second.teacherEnabled)
        assertEquals("나비", second.memory("강아지 이름")?.text)
        assertEquals(OriginTag.TEACHER_HINT, second.memory("강아지 이름")?.originTag)
        assertEquals(1, second.status().applied)
        assertEquals(1, second.status().quarantine)
        assertEquals("the queued work list is not a fact store", 0, second.status().pending)
        assertNull(second.memory("모르는 것"))
    }

    @Test
    fun rollbackUndoesTheBatchAndTheEngineTeachingEvenWithTheTeacherOff() {
        val core = FakeCore().apply {
            prediction = "콩이"
            serial = 1
            scorePpm = 800_000
        }
        val engine = ScriptedTeacher(verdict(TeacherVerdictKind.CORRECT, "나비"))
        val b = bridge(core, engine)
        val engineBeforeBatch = core.state.copyOf()

        b.observe("강아지 이름", userStated = false, reason = OfferReason.POST_TURN)
        val r = b.drain()
        assertEquals(listOf("나비"), core.taught)
        assertEquals(OriginTag.TEACHER_HINT, b.memory("강아지 이름")?.originTag)

        b.teacherEnabled = false
        val undo = b.rollback(r.batchId)

        assertTrue(undo.found)
        assertEquals(1, undo.entries)
        assertTrue("engine checkpoint restored", undo.engineRestored)
        assertEquals(1, core.restores)
        assertTrue(core.state.contentEquals(engineBeforeBatch))
        assertEquals(OriginTag.SYNAPSE_MEMORY, b.memory("강아지 이름")?.originTag)
        assertEquals("콩이", b.memory("강아지 이름")?.text)
        assertEquals(1, b.status().rolledBack)
    }

    @Test
    fun aRollbackRefusesItsEngineCheckpointWhenANewerTeachExists() {
        val core = FakeCore().apply {
            prediction = "콩이"
            serial = 1
            scorePpm = 800_000
        }
        val b = bridge(core, ScriptedTeacher(verdict(TeacherVerdictKind.CORRECT, "나비")))
        b.observe("강아지 이름", userStated = false, reason = OfferReason.POST_TURN)
        val r = b.drain()
        assertEquals(listOf("나비"), core.taught)

        // A later teach — a chat turn, a background cycle, or another batch — moved
        // the engine on. Restoring this batch's checkpoint would delete it from the
        // engine while the store kept it: the mismatch Kaya's fifth finding named.
        core.applyCorrection("오늘 회의는 네 시에 시작해")
        b.markEngineMutation()
        val newerState = core.state.copyOf()

        val undo = b.rollback(r.batchId)

        assertTrue("the batch was found", undo.found)
        assertFalse(undo.ok)
        assertEquals(TeacherRollbackResult.REFUSED_NEWER_TEACH, undo.refused)
        assertEquals(0, undo.entries)
        assertFalse(undo.engineRestored)
        assertEquals(0, core.restores)
        assertTrue("the newer fact survives on the engine", core.state.contentEquals(newerState))
        assertEquals("nothing was half-undone", "나비", b.memory("강아지 이름")?.text)
        assertEquals(0, b.status().rolledBack)
    }

    @Test
    fun aRollbackAfterTheNewerBatchIsUndoneSucceeds() {
        val core = FakeCore()
        val b = bridge(core, ScriptedTeacher(verdict(TeacherVerdictKind.CORRECT, "교정")))
        b.observe("주제 A", userStated = false, reason = OfferReason.POST_TURN)
        val first = b.drain()
        b.observe("주제 B", userStated = false, reason = OfferReason.POST_TURN)
        val second = b.drain()

        // The older batch is still there, but it cannot be undone over the newer one.
        val refused = b.rollback(first.batchId)
        assertEquals(TeacherRollbackResult.REFUSED_NEWER_TEACH, refused.refused)
        assertEquals("교정", b.memory("주제 A")?.text)
        assertEquals("교정", b.memory("주제 B")?.text)

        // `Rollback last batch` picks the newest batch it can actually undo.
        val undo = b.rollbackLast()
        assertTrue(undo.ok)
        assertEquals(second.batchId, undo.batchId)
        assertNull(b.memory("주제 B"))
        assertEquals(1, core.restores)
        assertTrue(undo.engineRestored)

        // Now the older batch is the newest generation again, so it can be undone.
        val again = b.rollback(first.batchId)
        assertTrue(again.ok)
        assertNull(b.memory("주제 A"))
        assertFalse("a batch can only be undone once", b.rollback(first.batchId).found)
    }

    @Test
    fun rollbackLastNamesTheNewerTeachWhenEveryBatchIsStale() {
        val core = FakeCore()
        val b = bridge(core, ScriptedTeacher(verdict(TeacherVerdictKind.CORRECT, "교정")))
        b.observe("주제 A", userStated = false, reason = OfferReason.POST_TURN)
        val r = b.drain()
        val stateAfterBatch = core.state.copyOf()
        core.applyCorrection("채팅으로 배운 새 사실")
        b.markEngineMutation()

        val undo = b.rollbackLast()

        // Nothing was undone, and the answer says *why* instead of "nothing to
        // roll back": a teach (or a reset / reload / import, §2h ⑤) came after
        // the batch, so its checkpoint is no longer the engine.
        assertEquals(TeacherRollbackResult.REFUSED_NEWER_TEACH, undo.refused)
        assertFalse(undo.ok)
        assertEquals(0, undo.entries)
        assertEquals(0, core.restores)
        assertTrue("the engine keeps the newer teach", !stateAfterBatch.contentEquals(core.state))
        assertEquals("교정", b.memory("주제 A")?.text)
        assertTrue("a stale batch was not silently rolled back", b.rollback(r.batchId).refused.isNotEmpty())
    }

    @Test
    fun rollbackLastStillReportsNothingWhenThereIsNoBatchAtAll() {
        val core = FakeCore()
        val b = bridge(core, ScriptedTeacher(verdict(TeacherVerdictKind.CORRECT, "교정")))
        val undo = b.rollbackLast()
        assertFalse("no batch, nothing to name", undo.found)
        assertTrue(undo.refused.isEmpty())
    }

    // ------------------------------------- ⑤ malformed JSON / schema defence

    @Test
    fun malformedJsonNeverBecomesAVerdict() {
        val malformed = listOf(
            "" to "schema:empty",
            "not json" to "schema:not-an-object",
            "{\"verdict\":\"PASS\"}" to "schema:missing-field:correction",
            "{\"verdict\":\"PASS\",\"correction\":\"\",\"reward\":0,\"confidence\":0.9,\"originTag\":\"TEACHER_HINT\"" to
                "schema:expected-comma-or-brace",
            "{\"verdict\":\"PASS\",\"correction\":\"\",\"reward\":0,\"confidence\":0.9,\"originTag\":\"TEACHER_HINT\"} x" to
                "schema:trailing-data",
            "[]" to "schema:not-an-object",
            "{\"verdict\":\"PASS\",\"verdict\":\"REJECT\",\"correction\":\"\",\"reward\":0,\"confidence\":0.9,\"originTag\":\"TEACHER_HINT\"}" to
                "schema:duplicate-field:verdict",
            "{\"verdict\":\"PASS\",\"correction\":\"\",\"reward\":0,\"confidence\":0.9,\"originTag\":\"TEACHER_HINT\",\"extra\":1}" to
                "schema:unknown-field:extra",
            "{\"verdict\":\"MAYBE\",\"correction\":\"\",\"reward\":0,\"confidence\":0.9,\"originTag\":\"TEACHER_HINT\"}" to
                "schema:verdict-not-allowed:MAYBE",
            "{\"verdict\":\"PASS\",\"correction\":\"\",\"reward\":\"0.5\",\"confidence\":0.9,\"originTag\":\"TEACHER_HINT\"}" to
                "schema:reward-not-a-number",
            "{\"verdict\":\"PASS\",\"correction\":\"\",\"reward\":0,\"confidence\":0.9,\"originTag\":\"TEACHER\"}" to
                "schema:origin-not-allowed:TEACHER",
            "{\"verdict\":\"PASS\",\"correction\":{},\"reward\":0,\"confidence\":0.9,\"originTag\":\"TEACHER_HINT\"}" to
                "schema:nested-value",
        )
        for ((raw, reason) in malformed) {
            val parsed = TeacherVerdictParser.parse(raw)
            assertTrue("$raw -> Rejected", parsed is TeacherParse.Rejected)
            assertEquals(reason, (parsed as TeacherParse.Rejected).reason)
        }
    }

    @Test
    fun outOfRangeNumbersAreRejected() {
        fun body(reward: String, confidence: String) =
            "{\"verdict\":\"CORRECT\",\"correction\":\"x\",\"reward\":$reward," +
                "\"confidence\":$confidence,\"originTag\":\"TEACHER_HINT\"}"

        assertEquals(
            "schema:reward-out-of-range",
            (TeacherVerdictParser.parse(body("1.5", "0.9")) as TeacherParse.Rejected).reason,
        )
        assertEquals(
            "schema:reward-out-of-range",
            (TeacherVerdictParser.parse(body("-1.000001", "0.9")) as TeacherParse.Rejected).reason,
        )
        assertEquals(
            "schema:confidence-out-of-range",
            (TeacherVerdictParser.parse(body("0", "1.01")) as TeacherParse.Rejected).reason,
        )
        assertEquals(
            "schema:confidence-out-of-range",
            (TeacherVerdictParser.parse(body("0", "-0.01")) as TeacherParse.Rejected).reason,
        )
        assertEquals(
            "schema:expected-comma-or-brace",
            (TeacherVerdictParser.parse(body("0", "1e-3")) as TeacherParse.Rejected).reason,
        )
        assertEquals(
            "schema:reward-format",
            (TeacherVerdictParser.parse(body("01", "0.9")) as TeacherParse.Rejected).reason,
        )
    }

    @Test
    fun aSchemaFailureInTheBridgeIsQuarantinedAndAppliesNothing() {
        val core = FakeCore()
        val b = bridge(core, ScriptedTeacher("{\"verdict\":\"PASS\"}"))
        b.observe("강아지 이름", userStated = false, reason = OfferReason.POST_TURN)

        val r = b.drain()

        assertEquals(1, r.parseFailures)
        assertEquals(0, r.applied)
        assertEquals(1, r.rejected)
        assertTrue(core.taught.isEmpty())
        assertNull(b.memory("강아지 이름"))
        assertEquals(1, b.status().quarantine)
    }

    @Test
    fun aBlankOrRefusedCorrectionNeverPromotes() {
        val core = FakeCore()
        val blank = bridge(core, ScriptedTeacher(verdict(TeacherVerdictKind.CORRECT, "   ")))
        blank.observe("강아지 이름", userStated = false, reason = OfferReason.POST_TURN)
        assertEquals(1, blank.drain().rejected)
        assertNull(blank.memory("강아지 이름"))

        val refusing = FakeCore().apply { refuseTeach = true }
        val b = bridge(refusing, ScriptedTeacher(verdict(TeacherVerdictKind.CORRECT, "나비")))
        b.observe("강아지 이름", userStated = false, reason = OfferReason.POST_TURN)
        val r = b.drain()
        assertEquals(0, r.applied)
        assertEquals(1, r.rejected)
        assertNull("a refused teach is not a fact", b.memory("강아지 이름"))
    }

    @Test
    fun passReinforcesAnExistingMemoryWithoutCreatingAFact() {
        val core = FakeCore().apply {
            prediction = "콩이"
            serial = 5
            scorePpm = 850_000
        }
        val b = bridge(core, ScriptedTeacher(verdict(TeacherVerdictKind.PASS, rewardPpm = 300_000)))
        b.observe("강아지 이름", userStated = false, reason = OfferReason.POST_TURN)

        val r = b.drain()

        assertEquals(0, r.applied)
        assertEquals(1, r.reinforced)
        val fact = b.memory("강아지 이름")
        assertEquals(OriginTag.SYNAPSE_MEMORY, fact?.originTag)
        assertEquals("콩이", fact?.text)
        assertEquals(300_000, fact?.rewardPpm)
        assertTrue(core.taught.isEmpty())
    }

    // ------------------------------ v0.6.4 — the 0.65 gate on the Qwen path
    //
    // These three drive the *calibrated* bridge — the one the model runs with —
    // through the same drain the phone runs. Before v0.6.4 a PASS was anchored at a
    // hard-coded 1.0, so `"confidence":0.95` cleared the gate on the model's own
    // word with no measured token behind it, and the fact was reinforced.

    @Test
    fun aPassFromTheModelAloneIsQuarantinedInsteadOfReinforcingTheMemory() {
        val core = FakeCore().apply {
            prediction = "보리"
            serial = 5
            scorePpm = 900_000
        }
        val engine = ScriptedTeacher(verdict(TeacherVerdictKind.PASS, confidencePpm = 950_000)).apply {
            // A PASS has no correction, so there is no content token to measure:
            // the engine reports "nothing measured", not confidence 1.0.
            signal = TeacherSignal(meanLogprob = null, tokens = 24, contentTokens = 0)
        }
        val b = calibratedBridge(core, engine)
        b.observe("강아지 이름", userStated = false, reason = OfferReason.POST_TURN)

        val r = b.drain()

        assertEquals("nothing was promoted", 0, r.applied)
        assertEquals("and nothing was reinforced", 0, r.reinforced)
        assertEquals(1, r.quarantined)
        assertEquals("confidence-below-gate", b.quarantined().single().reason)
        assertFalse(
            "the cached reward was not raised by a PASS that measured nothing",
            (b.memory("강아지 이름")?.rewardPpm ?: 0) > 0,
        )
    }

    @Test
    fun aPassThatContradictsTheStoredFactIsQuarantined() {
        // The user's own words are the stored fact; the prediction says something
        // else and the teacher approves the prediction. That is not a PASS.
        val core = FakeCore().apply {
            prediction = "보리"
            serial = 5
            scorePpm = 900_000
        }
        val engine = ScriptedTeacher(verdict(TeacherVerdictKind.PASS, confidencePpm = 1_000_000)).apply {
            signal = TeacherSignal(meanLogprob = 0f, tokens = 24, contentTokens = 0)
        }
        val b = calibratedBridge(core, engine)
        b.observe("강아지 이름", userStated = true, reason = OfferReason.POST_TURN)

        val r = b.drain()

        assertEquals(0, r.applied)
        assertEquals("a contradiction does not reinforce", 0, r.reinforced)
        assertEquals(1, r.quarantined)
        assertEquals("confidence-below-gate", b.quarantined().single().reason)
        assertEquals("the user's fact is untouched", OriginTag.USER_EXPLICIT, b.memory("강아지 이름")?.originTag)
    }

    @Test
    fun aCorrectionWithAConfidentClaimAndGuessedTokensIsNotApplied() {
        // claim 0.95, tokens p ≈ 0.05, correction matching nothing it was given:
        // (500*0.95 + 300*0.0498 + 200*0.5) / 1000 ≈ 0.59 → quarantined.
        val core = FakeCore().apply {
            prediction = "보리"
            serial = 5
            scorePpm = 900_000
        }
        val engine = ScriptedTeacher(
            verdict(TeacherVerdictKind.CORRECT, "나비", confidencePpm = 950_000),
        ).apply { signal = TeacherSignal(meanLogprob = -3f, tokens = 30, contentTokens = 4) }
        val b = calibratedBridge(core, engine)
        b.observe("강아지 이름", userStated = false, reason = OfferReason.POST_TURN)

        val r = b.drain()

        assertEquals(0, r.applied)
        assertEquals(1, r.quarantined)
        assertTrue("nothing was taught", core.taught.isEmpty())
        assertNull(b.memory("강아지 이름")?.takeIf { it.originTag == OriginTag.TEACHER_HINT })
    }

    // ------------------------------ v0.6.5 — NaN token signal on a CORRECT

    @Test
    fun aCorrectionWithANanTokenSignalIsQuarantinedNotTaught() {
        // claim 1.0, correction repeats the reference (anchor 1.0), but the token
        // signal is NaN: before the fix the token weight vanished and claim+anchor
        // alone cleared 0.65 → taught. Now it is quarantined.
        val core = FakeCore().apply {
            prediction = "보리"
            serial = 5
            scorePpm = 900_000
        }
        val engine = ScriptedTeacher(
            verdict(TeacherVerdictKind.CORRECT, "콩이", confidencePpm = 1_000_000),
        ).apply { signal = TeacherSignal(meanLogprob = Float.NaN, tokens = 30, contentTokens = 4) }
        val b = calibratedBridge(core, engine)
        b.observe(
            "강아지 이름", userStated = false, reason = OfferReason.POST_TURN, reference = "콩이",
        )

        val r = b.drain()

        assertEquals("a NaN token signal may not be applied", 0, r.applied)
        assertEquals(1, r.quarantined)
        assertTrue("nothing was taught", core.taught.isEmpty())
        assertNull(b.memory("강아지 이름")?.takeIf { it.originTag == OriginTag.TEACHER_HINT })
        assertEquals("invalid-token-signal", b.quarantined().single().reason)
    }

    @Test
    fun aCorrectionWithNoContentMeasurementIsQuarantinedEvenWithoutTheCalibrator() {
        // What LlamaTeacher actually reports when the engine's content mean was
        // NaN: NaN becomes null, the signal object is still there. Even the
        // identity-calibrated bridge refuses to teach on claim + anchor alone.
        val core = FakeCore().apply {
            prediction = "보리"
            serial = 5
            scorePpm = 900_000
        }
        val engine = ScriptedTeacher(
            verdict(TeacherVerdictKind.CORRECT, "콩이", confidencePpm = 1_000_000),
        ).apply { signal = TeacherSignal(meanLogprob = null, tokens = 30, contentTokens = 0) }
        val b = bridge(core, engine)
        b.observe(
            "강아지 이름", userStated = false, reason = OfferReason.POST_TURN, reference = "콩이",
        )

        val r = b.drain()

        assertEquals(0, r.applied)
        assertEquals(1, r.quarantined)
        assertTrue(core.taught.isEmpty())
        assertEquals("invalid-token-signal", b.quarantined().single().reason)
    }

    @Test
    fun aCorrectionThatRepeatsTheReferenceStillApplies() {
        // The fix must not close the good path: claim 0.9, tokens p ≈ 0.95, and the
        // correction is the reference the caller supplied → applied.
        val core = FakeCore().apply {
            prediction = "보리"
            serial = 5
            scorePpm = 900_000
        }
        val engine = ScriptedTeacher(
            verdict(TeacherVerdictKind.CORRECT, "콩이", confidencePpm = 900_000),
        ).apply { signal = TeacherSignal(meanLogprob = -0.05f, tokens = 30, contentTokens = 2) }
        val b = calibratedBridge(core, engine)
        b.observe(
            "강아지 이름", userStated = false, reason = OfferReason.POST_TURN, reference = "콩이",
        )

        val r = b.drain()

        assertEquals(1, r.applied)
        assertEquals(0, r.quarantined)
        assertEquals("콩이", b.memory("강아지 이름")?.text)
    }

    @Test
    fun drainRespectsItsBatchLimit() {
        val core = FakeCore()
        val b = bridge(core, ScriptedTeacher(verdict(TeacherVerdictKind.PASS)))
        for (i in 1..3) b.observe("주제 $i", userStated = false, reason = OfferReason.POST_TURN)
        val r = b.drain(limit = 2)
        assertEquals(2, r.judged)
        assertEquals(1, b.status().pending)
    }

    @Test
    fun theFactStoreStaysBounded() {
        val b = bridge(FakeCore(), ScriptedTeacher(verdict(TeacherVerdictKind.PASS)))
        for (i in 0 until 520) b.recordUserFact("주제 $i", "사실 $i")
        assertEquals(512, b.status().facts)
        // The newest fact survives the trim, so the current turn is never lost.
        assertEquals("사실 519", b.memory("주제 519")?.text)
    }

    // ------------------------------------------------------ schema / grammar

    @Test
    fun theGrammarAndTheSchemaDescribeTheSameObject() {
        val gbnf = TEACHER_VERDICT_GBNF
        for (field in TeacherVerdictSchema.REQUIRED_FIELDS) {
            assertTrue("$field in grammar", gbnf.contains("\"\\\"$field\\\"\""))
        }
        for (literal in TeacherVerdictSchema.VERDICT_LITERALS + TeacherVerdictSchema.ORIGIN_LITERALS) {
            assertTrue("$literal in grammar", gbnf.contains("\\\"$literal\\\""))
        }
        assertEquals(TeacherVerdictSchema.GBNF, TEACHER_VERDICT_GBNF)
        assertTrue(TEACHER_VERDICT_GBNF.startsWith("root ::="))
        assertTrue(TEACHER_VERDICT_GBNF.contains("number ::= \"-\"? ( \"0\" | [1-9] [0-9]* )"))
        // The grammar must not offer a seventh decimal the parser now refuses:
        // a model that followed a wider grammar would be rejected every time.
        assertTrue(
            "grammar bounds the fraction to ppm digits",
            TEACHER_VERDICT_GBNF.contains("( \".\" [0-9]{1,${TeacherVerdictSchema.DECIMAL_DIGITS}} )?"),
        )
        assertEquals(6, TeacherVerdictSchema.DECIMAL_DIGITS)
        assertTrue(TEACHER_VERDICT_GBNF.contains("ws ::= [ \\t\\n\\r]*"))
    }

    @Test
    fun everyVerdictAndOriginRoundTripsThroughTheEncoder() {
        for (kind in TeacherVerdictKind.entries) {
            for (origin in OriginTag.entries) {
                val v = TeacherVerdict(kind, "교정 \"텍스트\"\n둘째 줄", -250_000, 650_000, origin)
                val parsed = TeacherVerdictParser.parse(TeacherVerdictJson.encode(v))
                assertTrue(parsed is TeacherParse.Accepted)
                assertEquals(v, (parsed as TeacherParse.Accepted).verdict)
            }
        }
        assertEquals("0.65", TeacherVerdictJson.decimal(650_000))
        assertEquals("-1", TeacherVerdictJson.decimal(-1_000_000))
        assertEquals("0", TeacherVerdictJson.decimal(0))
        assertEquals("0.000001", TeacherVerdictJson.decimal(1))
    }

    @Test
    fun theRuleBasedTeacherIsDeterministicAndCannotInvent() {
        val teacher = RuleBasedTeacher()
        val known = TeacherCase(
            id = 1,
            reason = OfferReason.POST_TURN,
            before = BeforeSnapshot("p", "t", "콩이", 2, 800_000, 2, false, false, 0),
            reference = "콩이",
            createdAtMs = 0,
        )
        val first = teacher.judge(known)
        assertEquals(first, teacher.judge(known))
        val pass = TeacherVerdictParser.parse(first) as TeacherParse.Accepted
        assertEquals(TeacherVerdictKind.PASS, pass.verdict.kind)

        val unknown = known.copy(
            before = known.before.copy(prediction = "", serial = -1, scorePpm = 0, uncertain = true),
            reference = "",
        )
        val uncertain = TeacherVerdictParser.parse(teacher.judge(unknown)) as TeacherParse.Accepted
        assertEquals(TeacherVerdictKind.UNCERTAIN, uncertain.verdict.kind)
        assertEquals("", uncertain.verdict.correction)

        val corrected = known.copy(
            before = known.before.copy(prediction = "나비", serial = 1, scorePpm = 620_000, uncertain = false),
            reference = "콩이",
        )
        val fix = TeacherVerdictParser.parse(teacher.judge(corrected)) as TeacherParse.Accepted
        assertEquals(TeacherVerdictKind.CORRECT, fix.verdict.kind)
        assertEquals("콩이", fix.verdict.correction)
    }

    // ------------------------------------- v0.6.3 ANR regression: slow judge

    /**
     * A teacher whose inference blocks until the test lets it finish — the phone
     * case is Qwen 0.5B in llama.cpp taking seconds to tens of seconds.
     */
    private class BlockingTeacher(
        private val entered: CountDownLatch,
        private val release: CountDownLatch,
        private val answer: String,
    ) : TeacherEngine {
        override val name: String = "slow-qwen"
        override fun judge(case: TeacherCase): String {
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
            return answer
        }
    }

    /**
     * JBH's device ANR after v0.6.2: `TeacherBridge.drain()` held the bridge
     * monitor (`@Synchronized`) for the whole of `engine.judge(...)`, while
     * `TeacherBlock`'s 1 s Lab tick called `status()` on the main thread — also
     * `@Synchronized` — so the UI thread sat blocked for the length of a Qwen
     * inference until Android raised an ANR.
     *
     * This test pins the fix: while a judge is blocked (≥ 500 ms, here held by a
     * latch on another thread), `status()` from a second thread returns in well
     * under 50 ms — it never waits on the inference.
     */
    @Test
    fun statusReturnsWithin50MsWhileASlowJudgeIsRunning() {
        val core = FakeCore().apply {
            prediction = "콩이"
            serial = 2
            scorePpm = 800_000
            tier = 2
            novel = true
        }
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val engine = BlockingTeacher(entered, release, verdict(TeacherVerdictKind.PASS))
        val b = bridge(core, engine)
        b.observe("오래 걸리는 판단", userStated = false, reason = OfferReason.POST_TURN)
        assertEquals(1, b.status().pending)

        val pool = Executors.newFixedThreadPool(2)
        try {
            val draining = pool.submit<TeacherBatchResult> { b.drain() }
            assertTrue("the slow judge started", entered.await(2, TimeUnit.SECONDS))

            // Hold the judge blocked for at least 500 ms while status() is read.
            val probe = pool.submit<TeacherStatus> { b.status() }
            val started = System.nanoTime()
            val snap = probe.get(50, TimeUnit.MILLISECONDS)
            val elapsedMs = (System.nanoTime() - started) / 1_000_000
            assertTrue("status() took ${elapsedMs}ms while judge was running", elapsedMs < 50)
            assertEquals("the slow engine is what status reports", "slow-qwen", snap.engine)
            assertFalse("the drain has not returned yet", draining.isDone)

            // Same thread, repeated: lock-free means instant every time.
            val t0 = System.nanoTime()
            repeat(20) { b.status() }
            assertTrue("20 status() reads took ${(System.nanoTime() - t0) / 1_000_000}ms",
                (System.nanoTime() - t0) / 1_000_000 < 50)

            // Hold the judge a little longer than 500 ms, then let it answer.
            Thread.sleep(500)
            assertFalse("still blocked after 500 ms", draining.isDone)
            release.countDown()
            val result = draining.get(2, TimeUnit.SECONDS)
            assertEquals(1, result.judged)
            assertEquals(1, b.status().reinforced)
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    /**
     * The rest of the bridge must not wait for an inference either: `observe()`
     * (a chat turn), `pendingCount()` (the background loop's Wake-Sleep check)
     * and `rollbackLast()` (the Lab button) all take only the short monitor.
     */
    @Test
    fun observePendingCountAndRollbackDoNotWaitForASlowJudge() {
        val core = FakeCore().apply { novel = true }
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val engine = BlockingTeacher(entered, release, verdict(TeacherVerdictKind.PASS))
        val b = bridge(core, engine)
        b.observe("첫 번째 질문", reason = OfferReason.POST_TURN)

        val pool = Executors.newFixedThreadPool(2)
        try {
            val draining = pool.submit<TeacherBatchResult> { b.drain() }
            assertTrue(entered.await(2, TimeUnit.SECONDS))

            val started = System.nanoTime()
            val queued = b.observe("두 번째 질문", reason = OfferReason.POST_TURN)
            assertEquals("observe still queues while the judge runs", 1, b.pendingCount())
            val rollback = b.rollbackLast()
            val elapsedMs = (System.nanoTime() - started) / 1_000_000
            assertTrue("observe/pendingCount/rollbackLast took ${elapsedMs}ms", elapsedMs < 50)
            assertTrue(rollback.refused.isNotEmpty() || !rollback.found || rollback.ok)
            assertFalse(draining.isDone)

            release.countDown()
            val result = draining.get(2, TimeUnit.SECONDS)
            assertEquals(1, result.judged)
            assertEquals("the case queued mid-judge is still waiting", 1, b.status().pending)
            assertNotNull(queued)
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

}
