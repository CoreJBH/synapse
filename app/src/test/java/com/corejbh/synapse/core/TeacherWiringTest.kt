package com.corejbh.synapse.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Stage B fix pass — the wiring, not the bridge.
 *
 * Kaya's review of the *real* paths (not the bridge in isolation) found three
 * things this file pins:
 *
 *   ① `before` was captured after `teach` in both `ChatScreen` and
 *      `BgLearningService`;
 *   ② `Chat` locked every prompt as a `USER_EXPLICIT` fact with an empty
 *      `reference`, so a teacher `PASS` / `CORRECT` could never be applied;
 *   ③ nothing ever drained the queue, so Wake-Sleep never happened.
 *
 * A second round added a fourth: the engine also moves from the Lab card (teach,
 * reset, restart, bench, the native gate suite, the overflow probe), from the
 * Brain card's reset, from a one-touch Auto Run and from a `SYNSYNC1` import, and
 * none of them told the bridge — so an older batch stayed "undoable" while the
 * engine under it had changed. [EngineMutations] is the wrapper those call sites
 * now use, and the tests below walk every one of them. Auto Run is the one path
 * that cannot use it: a run is a dozen `withCore` calls with the worker's mutex
 * free between any two, so it is announced at both ends by [announceAutoRun].
 *
 * [TeacherTurnFlow] and [ChatTurnPolicy] are the pure objects the app calls, so
 * these tests drive exactly the production order.
 */
class TeacherWiringTest {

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
        var novel = false
        val taught = mutableListOf<String>()
        val events = mutableListOf<String>()

        /** The engine blob a batch checkpoint would restore, and how often it was. */
        var state = byteArrayOf(1)
        var restores = 0

        override fun captureSnapshot(prompt: String, topic: String): BeforeSnapshot {
            events += "snapshot"
            return BeforeSnapshot(
                prompt = prompt,
                topic = topic,
                prediction = prediction,
                serial = serial,
                scorePpm = scorePpm,
                tier = if (serial > 0) 2 else 0,
                novel = novel,
                uncertain = serial <= 0 || scorePpm < 420_000,
                capturedAtMs = 0L,
            )
        }

        /**
         * What a real `teach` does to the next recall: the engine now answers the
         * taught text with the memory it just formed. That is the state that used
         * to leak into `before`.
         */
        override fun applyCorrection(text: String): Int {
            events += "teach"
            taught += text
            prediction = text
            serial = taught.size
            scorePpm = 900_000
            novel = false
            state = state + byteArrayOf(text.length.toByte())
            return taught.size
        }

        override fun captureEngineState(): ByteArray? = state.copyOf()

        override fun restoreEngineState(bytes: ByteArray): Boolean {
            state = bytes.copyOf()
            restores++
            return true
        }

        override fun flush() {}

        /**
         * One engine move, as the non-chat call sites perform it on the real
         * core: each leaves a different state behind, so a checkpoint taken
         * before it is visibly not the current engine any more.
         */
        fun moveEngine(path: String) {
            when (path) {
                "Lab reset", "Brain reset" -> { events += "reset"; state = byteArrayOf(0) }
                "Lab reload" -> { events += "reload"; state = byteArrayOf(7) }
                "Lab gates" -> { events += "gate"; state = state + byteArrayOf(2) }
                "Lab overflow" -> { events += "overflow"; state = state + byteArrayOf(3) }
                "SYNSYNC import" -> { events += "import"; state = byteArrayOf(9, 9) }
                // Teach, bench and Auto Run all teach the engine.
                else -> applyCorrection(path)
            }
        }
    }

    private class ScriptedTeacher(private var raw: String) : TeacherEngine {
        val seen = mutableListOf<TeacherCase>()
        override val name: String = "scripted"
        override fun judge(case: TeacherCase): String {
            seen += case
            return raw
        }
        fun answer(next: String) { raw = next }
    }

    private var tick = 0L

    private fun bridge(
        core: TeacherCoreApi,
        engine: TeacherEngine,
        logLine: ((String) -> Unit)? = null,
    ): TeacherBridge =
        TeacherBridge(
            store = TeacherMemoryStore(MapKV()),
            quarantine = QuarantineStore(MapKV()),
            engine = engine,
            core = core,
            clock = { 10_000L + (tick++) },
            logLine = logLine,
        ).also { it.teacherEnabled = true }

    private fun verdict(
        kind: TeacherVerdictKind,
        correction: String = "",
        rewardPpm: Int = 200_000,
        confidencePpm: Int = 900_000,
    ): String = TeacherVerdictJson.encode(
        TeacherVerdict(kind, correction, rewardPpm, confidencePpm, OriginTag.TEACHER_HINT)
    )

    // ------------------------------------------------- ② the turn classifier

    @Test
    fun aReasonEndingIsNotAQuestion() {
        assertFalse(ChatTurnPolicy.isQuestion("나는 채식하니까"))
        assertFalse(ChatTurnPolicy.isQuestion("내일은 쉬는 날이니까"))
        assertTrue(ChatTurnPolicy.isQuestion("오늘 회의합니까"))
        assertTrue(ChatTurnPolicy.isQuestion("이게 고양이입니까"))
        assertTrue(ChatTurnPolicy.isQuestion("내가 갈까"))
    }

    @Test
    fun aQuestionIsNeverATopicALockedFactOrAReference() {
        for (question in listOf(
            "강아지 이름이 뭐야?",
            "강아지 이름이 뭐야",
            "회의 몇 시야",
            "오늘 뭐 했어",
            "내 강아지 이름 알아?",
            "비트코인 시세 알려줘",
            "지하철 막차 언제야",
        )) {
            val plan = ChatTurnPolicy.plan(question)
            assertEquals("$question is a question", ChatIntent.QUESTION, plan.intent)
            assertFalse("$question asserts nothing", plan.userStated)
            assertEquals("$question gives no reference", "", plan.reference)
        }
    }

    @Test
    fun anExplicitDeclarationOrCorrectionIsUserExplicit() {
        for (declaration in listOf(
            "내 강아지 이름은 콩이야",
            "회의실은 3층이에요",
            "정정: 강아지 이름은 나비야",
            "아니야, 나비야",
            "틀렸어. 회의는 네 시야",
            "이거 기억해: 내 차는 검정이야",
        )) {
            val plan = ChatTurnPolicy.plan(declaration)
            assertEquals("$declaration is a declaration", ChatIntent.DECLARATION, plan.intent)
            assertTrue("$declaration claims a fact", plan.userStated)
            assertTrue("$declaration gives a reference", plan.reference.isNotEmpty())
        }
        // The correction prefix is stripped, so the store is keyed on the fact.
        assertEquals(
            "강아지 이름은 나비야",
            ChatTurnPolicy.plan("정정: 강아지 이름은 나비야").fact,
        )
        assertEquals(
            "강아지 이름은 나비야",
            ChatTurnPolicy.plan("정정: 강아지 이름은 나비야").topic,
        )
    }

    @Test
    fun everythingElseIsContextNotAuthority() {
        for (utterance in listOf(
            "오늘 회의는 네 시에 시작해",
            "음 그건 나중에 얘기하자",
            "콩이가 아파서 병원에 갔어",
            "",
        )) {
            val plan = ChatTurnPolicy.plan(utterance)
            assertEquals("$utterance is context", ChatIntent.UTTERANCE, plan.intent)
            assertFalse("$utterance does not lock a fact", plan.userStated)
        }
        // A context turn is the teacher's reference: it may correct a wrong
        // prediction toward what the user said.
        assertEquals(
            "오늘 회의는 네 시에 시작해",
            ChatTurnPolicy.plan("오늘 회의는 네 시에 시작해").reference,
        )
    }

    // ---------------------------------------- ② end-to-end through the bridge

    @Test
    fun aChatQuestionQueuesNothingAsAUserFact() {
        val core = FakeCore()
        val b = bridge(core, ScriptedTeacher(verdict(TeacherVerdictKind.UNCERTAIN)))
        TeacherTurnFlow.chatTurn(b, "강아지 이름이 뭐야?") { core.applyCorrection("강아지 이름이 뭐야?") }

        assertEquals("no USER_EXPLICIT fact was registered", 0, b.status().facts)
        assertNull(b.memory("강아지 이름이 뭐야?"))

        val r = b.drain()
        // The rule-based teacher has no reference for a question, so it says
        // UNCERTAIN and nothing is promoted.
        assertEquals(0, r.applied)
        assertEquals(1, r.quarantined)
        assertNull(b.memory("강아지 이름이 뭐야?"))
    }

    @Test
    fun aChatUtteranceCanReachAppliedBecauseItsTopicIsNotLocked() {
        // Synapse recalls the wrong time for the cue; the user mentions the right one.
        val core = FakeCore().apply {
            prediction = "오늘 회의는 세 시에 시작해"
            serial = 1
            scorePpm = 820_000
            novel = false
        }
        val b = bridge(core, RuleBasedTeacher())

        TeacherTurnFlow.chatTurn(b, "오늘 회의는 네 시에 시작해") {
            core.applyCorrection("오늘 회의는 네 시에 시작해")
        }

        val r = b.drain()

        assertEquals("a chat turn reached applied", 1, r.applied)
        assertEquals(0, r.blockedUser)
        assertEquals(listOf("오늘 회의는 네 시에 시작해"), core.taught.drop(1))
        val fact = b.memory("오늘 회의는 네 시에 시작해")
        assertNotNull(fact)
        assertEquals(OriginTag.TEACHER_HINT, fact!!.originTag)
        assertEquals("오늘 회의는 네 시에 시작해", fact.text)
    }

    @Test
    fun aChatDeclarationIsStillAbsoluteThroughTheChatPath() {
        val core = FakeCore().apply {
            prediction = "오늘 회의는 세 시에 시작해"
            serial = 1
            scorePpm = 820_000
            novel = false
        }
        val b = bridge(core, RuleBasedTeacher())

        TeacherTurnFlow.chatTurn(b, "정정: 오늘 회의는 네 시에 시작해") {
            core.applyCorrection("오늘 회의는 네 시에 시작해")
        }

        val r = b.drain()

        assertEquals("a user correction is never overwritten", 0, r.applied)
        assertEquals(1, r.blockedUser)
        val fact = b.memory("오늘 회의는 네 시에 시작해")
        assertEquals(OriginTag.USER_EXPLICIT, fact?.originTag)
        // The store keeps the fact, not the correction prefix: that is the topic
        // the next turn about the same thing is keyed on.
        assertEquals("오늘 회의는 네 시에 시작해", fact?.text)
        assertEquals("no teacher teach reached the engine", listOf("오늘 회의는 네 시에 시작해"), core.taught)
    }

    // --------------------------------------------- ① the freeze-first order

    @Test
    fun theChatPathPinsTheBeforeSnapshotBeforeItTeaches() {
        val core = FakeCore().apply {
            prediction = "오늘 회의는 세 시에 시작해"
            serial = 1
            scorePpm = 820_000
        }
        val b = bridge(core, ScriptedTeacher(verdict(TeacherVerdictKind.PASS)))

        TeacherTurnFlow.chatTurn(b, "오늘 회의는 네 시에 시작해") {
            core.applyCorrection("오늘 회의는 네 시에 시작해")
        }

        assertEquals(listOf("snapshot", "teach"), core.events)
        val queued = b.pending().single()
        // Not the text the turn taught: the answer the engine had *before* it.
        assertEquals("오늘 회의는 세 시에 시작해", queued.before.prediction)
        assertEquals(820_000, queued.before.scorePpm)
        assertEquals(OfferReason.POST_TURN, queued.reason)
    }

    @Test
    fun theBackgroundPathPinsBeforeItTeachesTooAndMarksTheEngineMove() {
        val core = FakeCore().apply {
            prediction = "오늘 회의는 세 시에 시작해"
            serial = 3
            scorePpm = 880_000
        }
        val b = bridge(core, ScriptedTeacher(verdict(TeacherVerdictKind.PASS)))
        val generationBefore = b.generation()

        TeacherTurnFlow.rehearsal(b, "오늘 회의는 네 시에 시작해") {
            core.applyCorrection("오늘 회의는 네 시에 시작해")
        }

        assertEquals(listOf("snapshot", "teach"), core.events)
        assertEquals("the engine moved, so an old checkpoint is refused", generationBefore + 1, b.generation())
        val queued = b.pending().single()
        assertEquals("오늘 회의는 세 시에 시작해", queued.before.prediction)
        assertEquals(OfferReason.IDLE_CHARGING, queued.reason)
        assertEquals("오늘 회의는 네 시에 시작해", queued.reference)
    }

    @Test
    fun aBridgeFailureLosesTheCaseButNeverTheTurn() {
        val exploding = object : TeacherEngine {
            override val name: String = "exploding"
            override fun judge(case: TeacherCase): String = throw IllegalStateException("boom")
        }
        val core = FakeCore()
        val b = bridge(core, exploding)
        val reply = TeacherTurnFlow.chatTurn(b, "강아지 이름은 콩이야") { "the reply" }
        assertEquals("the chat turn still produced its reply", "the reply", reply)
        assertTrue(b.drain().parseFailures <= 1) // a thrown engine is quarantined, not fatal
    }

    // ------------------------------------------------ ③ Wake-Sleep decisions

    @Test
    fun wakeSleepDrainsOnBurstAndPeriodicallyOtherwise() {
        // v0.6.6 — cycle 0 is the teach + save cycle and never drains; a drain
        // needs cycleIndex > 0.
        assertFalse("cycle 0 never drains, even in burst", WakeSleep.shouldDrain(GuardMode.BURST, 0, 1, true))
        assertFalse("cycle 0 never drains on normal", WakeSleep.shouldDrain(GuardMode.NORMAL, 0, 1, true))
        // A cool charging phone: every cycle after the first that has work.
        assertTrue(WakeSleep.shouldDrain(GuardMode.BURST, 1, 1, true))
        assertTrue(WakeSleep.shouldDrain(GuardMode.BURST, 5, 8, true))
        // NORMAL: every IDLE_EVERYth cycle only (6, 12, …).
        assertFalse(WakeSleep.shouldDrain(GuardMode.NORMAL, 1, 1, true))
        assertTrue(WakeSleep.shouldDrain(GuardMode.NORMAL, WakeSleep.IDLE_EVERY, 1, true))
        assertFalse(WakeSleep.shouldDrain(GuardMode.NORMAL, WakeSleep.IDLE_EVERY + 1, 1, true))
        // v0.6.6 — THROTTLE (38–41 °C) never drains: the device report's 39.3 °C.
        assertFalse(WakeSleep.shouldDrain(GuardMode.THROTTLE, 1, 1, true))
        assertFalse(WakeSleep.shouldDrain(GuardMode.THROTTLE, 5, 1, true))
        assertFalse(WakeSleep.shouldDrain(GuardMode.THROTTLE, WakeSleep.IDLE_EVERY, 1, true))
        assertFalse(WakeSleep.shouldDrain(GuardMode.THROTTLE, 600, 8, true))
        // PAUSE: the phone asked for quiet.
        assertFalse(WakeSleep.shouldDrain(GuardMode.PAUSE, 0, 8, true))
        assertFalse(WakeSleep.shouldDrain(GuardMode.PAUSE, 12, 8, true))
        // Nothing to do, or the teacher is off.
        assertFalse(WakeSleep.shouldDrain(GuardMode.BURST, 1, 0, true))
        assertFalse(WakeSleep.shouldDrain(GuardMode.BURST, 1, 8, false))
        assertFalse(WakeSleep.shouldDrain(GuardMode.NORMAL, 12, 8, false))
    }

    @Test
    fun wakeSleepDrainsOneCaseAtATime() {
        // v0.6.6 — BATCH 4 → 1: one slow judge delays the loop by one case.
        assertEquals(1, WakeSleep.BATCH)
        val core = FakeCore().apply {
            prediction = ""
            serial = -1
            novel = true
        }
        val b = bridge(core, RuleBasedTeacher())
        for (i in 0 until 3) {
            TeacherTurnFlow.rehearsal(b, "사실 $i") {
                core.applyCorrection("사실 $i")
                core.prediction = ""
                core.serial = -1
            }
        }
        assertEquals(3, b.pendingCount())
        assertTrue(WakeSleep.shouldDrain(GuardMode.BURST, 1, b.pendingCount(), b.teacherEnabled))
        b.drain(WakeSleep.BATCH)
        assertEquals("one case per pass, two still waiting", 2, b.pendingCount())
    }

    @Test
    fun aThermalHoldNamesWhyTheQueueIsNotDraining() {
        // v0.6.6 — pending > 0 and the teacher is on, but the phone is hot:
        assertTrue(WakeSleep.thermalHold(GuardMode.THROTTLE, 1, true) == "THROTTLE")
        assertTrue(WakeSleep.thermalHold(GuardMode.PAUSE, 3, true) == "PAUSE")
        // Cool modes are not a hold (NORMAL between drains is cadence).
        assertEquals("", WakeSleep.thermalHold(GuardMode.NORMAL, 5, true))
        assertEquals("", WakeSleep.thermalHold(GuardMode.BURST, 5, true))
        // Nothing queued or teacher off: not a hold either.
        assertEquals("", WakeSleep.thermalHold(GuardMode.THROTTLE, 0, true))
        assertEquals("", WakeSleep.thermalHold(GuardMode.THROTTLE, 5, false))
        assertEquals("", WakeSleep.thermalHold(GuardMode.PAUSE, 5, false))
        // A hot phone with work never drains, so the hold and the decision agree.
        assertEquals(
            WakeSleep.shouldDrain(GuardMode.THROTTLE, 12, 5, true),
            WakeSleep.thermalHold(GuardMode.THROTTLE, 5, true).isEmpty(),
        )
    }

    @Test
    fun aThrottledPhoneKeepsLearningWhileTheTeacherQueueWaits() {
        // Kaya QA ②: at 39.3 °C the background loop keeps running its 20 ms
        // learning cycles; only the teacher drain is held. The queued case is not
        // lost, the teacher is never called while the phone is hot, and when the
        // phone cools the NORMAL cadence drains it.
        val core = FakeCore()
        val teacher = ScriptedTeacher(verdict(TeacherVerdictKind.CORRECT, "콩이"))
        val b = bridge(core, teacher)
        b.observe("강아지 이름은 콩이야", userStated = false, reason = OfferReason.IDLE_CHARGING, reference = "콩이")
        assertEquals(1, b.pendingCount())

        var learningCycles = 0
        for (cycleIndex in 0 until 20) {
            // One background cycle under a THROTTLE guard decision.
            learningCycles++
            assertFalse(
                "cycle $cycleIndex: THROTTLE must not drain (drain would delay the learning cycle)",
                WakeSleep.shouldDrain(GuardMode.THROTTLE, cycleIndex, b.pendingCount(), b.teacherEnabled),
            )
            assertEquals(
                "cycle $cycleIndex: the hold is named",
                "THROTTLE",
                WakeSleep.thermalHold(GuardMode.THROTTLE, b.pendingCount(), b.teacherEnabled),
            )
        }
        assertEquals("all 20 learning cycles ran", 20, learningCycles)
        assertEquals("the teacher was never called while hot", 0, teacher.seen.size)
        assertEquals("the case waited and was not lost", 1, b.pendingCount())

        // The phone cools to NORMAL (cycle 6 is a cadence drain): the hold ends,
        // and one case is judged.
        assertEquals("", WakeSleep.thermalHold(GuardMode.NORMAL, b.pendingCount(), b.teacherEnabled))
        assertTrue(WakeSleep.shouldDrain(GuardMode.NORMAL, WakeSleep.IDLE_EVERY, b.pendingCount(), b.teacherEnabled))
        val r = b.drain(WakeSleep.BATCH)
        assertEquals(1, r.judged)
        assertEquals(1, teacher.seen.size)
        assertEquals(0, b.pendingCount())
    }

    @Test
    fun theBridgeShowsTheDrainHoldUntilTheHoldEnds() {
        val b = bridge(FakeCore(), RuleBasedTeacher())
        assertEquals("", b.status().drainPaused)
        b.noteDrainPaused("THROTTLE")
        assertEquals("THROTTLE", b.status().drainPaused)
        // A status refresh from a later state change keeps the hold.
        b.observe("강아지 이름은 콩이야", userStated = false, reason = OfferReason.POST_TURN, reference = "콩이")
        assertEquals("THROTTLE", b.status().drainPaused)
        b.noteDrainPaused("")
        assertEquals("", b.status().drainPaused)
    }

    @Test
    fun aWakeSleepPassJudgesTheQueueTheLoopFilled() {
        // The background loop fills the queue with a rehearsal, then Wake-Sleep
        // drains it — the path that used to be the Lab button only.
        val core = FakeCore().apply {
            prediction = ""
            serial = -1
            novel = true
        }
        val b = bridge(core, RuleBasedTeacher())
        for (i in 0 until 3) {
            TeacherTurnFlow.rehearsal(b, "사실 $i") {
                core.applyCorrection("사실 $i")
                core.prediction = ""
                core.serial = -1
            }
        }
        assertEquals("three rehearsals wait", 3, b.pendingCount())

        // A cycle that Wake-Sleep says may drain.
        assertTrue(WakeSleep.shouldDrain(GuardMode.BURST, 1, b.pendingCount(), b.teacherEnabled))
        val batch = b.drain(8)

        assertTrue(batch.judged > 0)
        assertEquals("the queue was worked off in one pass", 0, b.pendingCount())
        assertEquals(3, batch.judged)
    }

    // -------------------------------------------- v0.6.6 teacher.log per case

    @Test
    fun aCaseWithNoReferenceLogsWhyItWasQuarantined() {
        // The device report's shape: a background (IDLE_CHARGING) case with no
        // reference, judged UNCERTAIN at 0.48 by the rule-based fallback and
        // quarantined. The batch line only said `quarantined=1`; the per-case line
        // says which verdict, which outcome and why.
        val lines = mutableListOf<String>()
        val core = FakeCore().apply { prediction = ""; serial = -1; novel = true }
        val b = bridge(core, RuleBasedTeacher(), logLine = { lines += it })
        b.observe(
            prompt = "오늘 회의는 세 시에 시작해",
            userStated = false,
            reason = OfferReason.IDLE_CHARGING,
            reference = "",
        )
        val r = b.drain()
        assertEquals(1, r.quarantined)
        assertEquals(0, r.applied)
        val note = lines.single { it.contains("case=") }
        assertTrue(note, note.contains("offer=IDLE_CHARGING"))
        assertTrue(note, note.contains("verdict=UNCERTAIN"))
        assertTrue(note, note.contains("outcome=quarantined"))
        assertTrue(note, note.contains("reason=uncertain"))
        assertTrue(note, note.contains("ref=0"))
        assertTrue(note, note.contains("claim=0.48"))
        assertTrue(note, note.contains("calibrated=0.48"))
    }

    @Test
    fun appliedPassAndGateQuarantineEachLogTheirTransition() {
        // ① an applied CORRECT: `outcome=applied reason=gate-passed`.
        run {
            val lines = mutableListOf<String>()
            val core = FakeCore().apply {
                prediction = "오늘 회의는 세 시에 시작해"
                serial = 1
                scorePpm = 820_000
                novel = false
            }
            val b = bridge(core, RuleBasedTeacher(), logLine = { lines += it })
            TeacherTurnFlow.chatTurn(b, "오늘 회의는 네 시에 시작해") {
                core.applyCorrection("오늘 회의는 네 시에 시작해")
            }
            assertEquals(1, b.drain().applied)
            val note = lines.single { it.contains("case=") }
            assertTrue(note, note.contains("verdict=CORRECT"))
            assertTrue(note, note.contains("outcome=applied"))
            assertTrue(note, note.contains("reason=gate-passed"))
            assertTrue(note, note.contains("offer=POST_TURN"))
            assertTrue(note, note.contains("ref=1"))
        }

        // ② a PASS below the 0.65 gate: quarantined, with the gate named.
        run {
            val lines = mutableListOf<String>()
            val core = FakeCore()
            val b = bridge(core, ScriptedTeacher(verdict(TeacherVerdictKind.PASS, confidencePpm = 500_000)), logLine = { lines += it })
            b.observe("강아지 이름", userStated = false, reason = OfferReason.POST_TURN, reference = "콩이")
            assertEquals(1, b.drain().quarantined)
            val note = lines.single { it.contains("case=") }
            assertTrue(note, note.contains("verdict=PASS"))
            assertTrue(note, note.contains("outcome=quarantined"))
            assertTrue(note, note.contains("reason=confidence-below-gate"))
        }

        // ③ a PASS with an earlier taught fact behind it: reinforced.
        run {
            val lines = mutableListOf<String>()
            val core = FakeCore()
            val engine = ScriptedTeacher(verdict(TeacherVerdictKind.CORRECT, "콩이"))
            val b = bridge(core, engine, logLine = { lines += it })
            b.observe("강아지 이름", userStated = false, reason = OfferReason.POST_TURN, reference = "콩이")
            assertEquals(1, b.drain().applied)
            lines.clear()
            engine.answer(verdict(TeacherVerdictKind.PASS, confidencePpm = 900_000))
            core.prediction = "콩이"
            b.observe("강아지 이름", userStated = false, reason = OfferReason.POST_TURN, reference = "콩이")
            assertEquals(1, b.drain().reinforced)
            val note = lines.single { it.contains("case=") }
            assertTrue(note, note.contains("verdict=PASS"))
            assertTrue(note, note.contains("outcome=reinforced"))
            assertTrue(note, note.contains("reason=pass-reinforced"))
        }
    }

    // ---------------------------- ④ every engine move that is not a chat turn

    /**
     * One entry per call site in `app/src/main` that moves the engine outside a
     * chat turn. The list is the audit trail: a path added to the app without an
     * entry here is a path nobody announced.
     */
    private val engineMovePaths = listOf(
        "Lab teach",       // ui/LabScreen.kt — Teach button
        "Lab reset",       // ui/LabScreen.kt — Reset button
        "Lab reload",      // ui/LabScreen.kt — restart (save → reloadFromDisk)
        "Lab bench",       // ui/LabScreen.kt — Bench run (reset + 3× teach)
        "Lab gates",       // ui/LabScreen.kt — Run gate (nativeRunGate)
        "Lab overflow",    // ui/LabScreen.kt — overflow probe
        "Brain reset",     // ui/BrainSection.kt — Brain Reset
        "SYNSYNC import",  // ui/SyncSection.kt — SyncApplier.apply
        "Auto Run",        // core/AutoRun.kt — AutoRunRunner (announceAutoRun: both ends)
    )

    @Test
    fun everyEngineMoveOutsideAChatTurnRefusesTheRollbackOfAnOlderBatch() {
        for (path in engineMovePaths) {
            val core = FakeCore()
            val b = bridge(core, ScriptedTeacher(verdict(TeacherVerdictKind.CORRECT, "교정")))
            b.observe("주제 A", userStated = false, reason = OfferReason.POST_TURN)
            val batch = b.drain()
            assertEquals("$path: the batch taught", 1, batch.applied)
            val stateAfterBatch = core.state.copyOf()

            // Exactly what the call site now does:
            //   EngineMutations.announce(teacher) { <the engine work> }
            EngineMutations.announce(b) { core.moveEngine(path) }
            assertFalse(
                "$path: the engine really moved",
                stateAfterBatch.contentEquals(core.state),
            )

            // `Rollback last batch` names the reason instead of doing nothing.
            val last = b.rollbackLast()
            assertEquals(
                "$path: rollbackLast refuses the stale batch",
                TeacherRollbackResult.REFUSED_NEWER_TEACH,
                last.refused,
            )
            assertFalse("$path: rollbackLast undid nothing", last.ok)

            // And the batch itself cannot be forced through either.
            val refused = b.rollback(batch.batchId)
            assertEquals(
                "$path: rollback refuses the stale batch",
                TeacherRollbackResult.REFUSED_NEWER_TEACH,
                refused.refused,
            )
            assertEquals("$path: no journal entry was undone", 0, refused.entries)
            assertEquals("$path: the checkpoint was not restored", 0, core.restores)
            assertEquals("$path: the batch's fact survives", "교정", b.memory("주제 A")?.text)
            assertEquals(
                "$path: the engine keeps its move",
                false,
                stateAfterBatch.contentEquals(core.state),
            )
        }
    }

    @Test
    fun announceCountsOneMoveEvenWhenTheBlockThrowsAndRunsWithoutABridge() {
        val core = FakeCore()
        val b = bridge(core, RuleBasedTeacher())
        val before = b.generation()

        EngineMutations.announce(b) { core.moveEngine("Lab reset") }
        assertEquals(before + 1, b.generation())

        // A bench that died midway, an import that failed after the deserialize:
        // the engine moved anyway, so the batch must not be called undoable.
        runCatching {
            EngineMutations.announce(b) {
                core.moveEngine("SYNSYNC import")
                error("half-applied")
            }
        }
        assertEquals(before + 2, b.generation())

        // No bridge (echo mode, or a path reused by a JVM test): the block still runs.
        var ran = false
        EngineMutations.announce(null as TeacherBridge?) { ran = true }
        assertTrue("the engine work still happened", ran)
        assertEquals(before + 2, b.generation())
    }

    @Test
    fun aBatchNothingMovedAfterIsStillUndoable() {
        val core = FakeCore()
        val b = bridge(core, ScriptedTeacher(verdict(TeacherVerdictKind.CORRECT, "교정")))
        b.observe("주제 A", userStated = false, reason = OfferReason.POST_TURN)
        val batch = b.drain()

        // Reading the engine is not a move: the Brain card, the drawer footer and
        // the sync preview recall and snapshot all day without announcing anything.
        core.captureSnapshot("주제 A", "주제 a")
        b.captureBefore("주제 A")

        val undo = b.rollbackLast()
        assertTrue("the batch is still undoable", undo.ok)
        assertEquals(batch.batchId, undo.batchId)
        assertEquals(1, undo.entries)
        assertEquals(1, core.restores)
        assertNull(b.memory("주제 A"))
    }

    // ------------------- ⑤ a run that is still going is already an engine move

    /**
     * The runner is a dozen `withCore` calls, not one: `Rollback last batch` can
     * be pressed **between** two of them, while the run is in flight. The opening
     * mark is what refuses it — without it the batch's `generationAfter` still
     * matched the engine and the old checkpoint was restored over the run's own
     * teach.
     */
    @Test
    fun anAutoRunRefusesTheRollbackOfAnOlderBatchWhileItIsStillRunning() {
        val core = FakeCore()
        val b = bridge(core, ScriptedTeacher(verdict(TeacherVerdictKind.CORRECT, "교정")))
        b.observe("주제 A", userStated = false, reason = OfferReason.POST_TURN)
        val batch = b.drain()
        assertEquals("the batch taught", 1, batch.applied)
        val stateAfterBatch = core.state.copyOf()

        // Exactly what AutoRunRunner.run() opens with, and the Lab button pressed
        // between two of the run's steps.
        var pressed: TeacherRollbackResult? = null
        announceAutoRun(b) {
            core.moveEngine("Auto Run")          // step 1: resetTransient + teach ×3
            pressed = b.rollbackLast()
        }

        assertEquals(
            "the rollback is refused while the run is in flight",
            TeacherRollbackResult.REFUSED_NEWER_TEACH,
            pressed?.refused,
        )
        assertFalse("nothing was undone", pressed!!.ok)
        assertEquals("no checkpoint was restored", 0, core.restores)
        assertEquals("the batch's fact survives", "교정", b.memory("주제 A")?.text)
        assertFalse("the engine keeps the run's move", stateAfterBatch.contentEquals(core.state))
    }

    /**
     * The `finally`: a run that threw halfway (a bench that died, a gate that
     * failed after the reset) has still moved the engine, and step 6 putting the
     * user's blob back does not make the batch undoable again either.
     */
    @Test
    fun anAutoRunThatThrowsHalfwayStillMovesTheGeneration() {
        val core = FakeCore()
        val b = bridge(core, ScriptedTeacher(verdict(TeacherVerdictKind.CORRECT, "교정")))
        b.observe("주제 A", userStated = false, reason = OfferReason.POST_TURN)
        b.drain()
        val beforeRun = b.generation()

        runCatching {
            announceAutoRun(b) {
                core.moveEngine("Auto Run")
                error("bench died mid-run")
            }
        }

        assertEquals("both ends were announced", beforeRun + 2, b.generation())
        assertEquals(
            "the older batch stays refused after the throw",
            TeacherRollbackResult.REFUSED_NEWER_TEACH,
            b.rollbackLast().refused,
        )
        assertEquals("no checkpoint was restored", 0, core.restores)
        assertEquals("the batch's fact survives", "교정", b.memory("주제 A")?.text)
    }
}
