package com.corejbh.synapse.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * v0.7.0 — the uncapped **Learning Score** (`[iq6-20261219]`).
 *
 * Kaya's three QA gates are the three groups at the top:
 *
 *   ① re-evaluation stability — the same engine state gives the same anchor
 *      score / trend even when the rotating paraphrase items (and the Qwen
 *      grades) vary;
 *   ② a `USER_EXPLICIT` correction changes the Adaptation sub-score and the
 *      composite score (and before it, Adaptation honestly reads 측정 중);
 *   ③ `EVAL` isolation — an evaluation leaves `memoryCount`, `hdcWmUsed`,
 *      `hdcLtmUsed`, `pdLtp`, `pdLtd`, `timestep`, the engine state hash and the
 *      `TeacherBridge` pending queue bit-for-bit identical.
 *
 * The rest pins the guards: `temp >= 38.0 °C` skips Qwen, `confidence < 0.65`
 * / NaN / unavailable → N/A, an interrupted run commits nothing, at most 2
 * automatic runs per day, state-hash dedupe, atomic `learning_score.json`, and
 * the Lab button / notification / version wiring.
 */
class LearningScoreTest {

    @Before
    fun setUp() = LearningScoreBoard.reset()

    @After
    fun tearDown() = LearningScoreBoard.reset()

    // ------------------------------------------------------------- fakes

    /**
     * A live engine that behaves like the worst case: `probeRecall` mutates
     * every counter the isolation gate names (timestep, LTP/LTD, HDC used,
     * memoryCount, labels). Only a real snapshot → restore round trip brings
     * them back, so the isolation test would fail if the evaluator skipped it.
     */
    private class FakeEngine : EvalProbeCore {
        var memoryCount: Int = 0
        val labels: MutableList<String> = mutableListOf()
        var hdcWmUsed: Int = 0
        var hdcLtmUsed: Int = 0
        var pdLtp: Long = 0
        var pdLtd: Long = 0
        var timestep: Long = 0

        var snapshotCalls = 0
        var restoreCalls = 0
        var failSnapshot = false
        var failRestore = false
        val recalls = mutableListOf<String>()

        fun corpus() {
            labels.clear()
            labels += CORPUS
            memoryCount = labels.size
            hdcWmUsed = 2
            hdcLtmUsed = 3
            pdLtp = 120
            pdLtd = 40
            timestep = 9_000
        }

        fun forget(keyword: String) {
            labels.removeAll { it.contains(keyword) }
            memoryCount = labels.size
        }

        fun replace(old: String, new: String) {
            val i = labels.indexOfFirst { it.contains(old) }
            if (i >= 0) labels[i] = new else labels += new
            memoryCount = labels.size
        }

        override fun snapshotState(): ByteArray? {
            snapshotCalls++
            if (failSnapshot) return null
            val text = listOf(
                memoryCount.toString(), hdcWmUsed.toString(), hdcLtmUsed.toString(),
                pdLtp.toString(), pdLtd.toString(), timestep.toString(),
                labels.joinToString("\u0001"),
            ).joinToString("\u0002")
            return text.toByteArray(Charsets.UTF_8)
        }

        override fun restoreState(bytes: ByteArray): Boolean {
            restoreCalls++
            if (failRestore) return false
            val p = String(bytes, Charsets.UTF_8).split("\u0002")
            memoryCount = p[0].toInt()
            hdcWmUsed = p[1].toInt()
            hdcLtmUsed = p[2].toInt()
            pdLtp = p[3].toLong()
            pdLtd = p[4].toLong()
            timestep = p[5].toLong()
            labels.clear()
            if (p[6].isNotEmpty()) labels += p[6].split("\u0001")
            return true
        }

        override fun stateHash(): Long {
            var h = 17L
            for (v in listOf(memoryCount.toLong(), hdcWmUsed.toLong(), hdcLtmUsed.toLong(), pdLtp, pdLtd, timestep)) {
                h = h * 31L + v
            }
            for (l in labels) h = h * 31L + l.hashCode()
            return h
        }

        override fun probeRecall(cue: String): EvalRecall {
            recalls += cue
            // Worst-case mutation, undone only by restoreState().
            timestep += 1
            pdLtp += 3
            pdLtd += 2
            hdcWmUsed = minOf(hdcWmUsed + 1, 4)
            memoryCount += 1
            labels += "임시"

            val topicMatch: (String) -> Boolean = { label ->
                when {
                    cue.contains("강아지") -> label.contains("강아지")
                    cue.contains("고양이") -> label.contains("고양이")
                    cue.contains("회의") || cue.contains("시작") -> label.contains("회의") || label.contains("시작")
                    cue.contains("비트코인") || cue.contains("발행량") -> label.contains("비트코인") || label.contains("발행")
                    cue.contains("지하철") || cue.contains("2호선") -> label.contains("지하철") || label.contains("2호선")
                    else -> false
                }
            }
            val label = labels.firstOrNull { it != "임시" && topicMatch(it) }
            return if (label != null) {
                EvalRecall(
                    serial = labels.indexOf(label) + 1,
                    scorePpm = 820_000,
                    label = label,
                    hdcTier = 2,
                    hdcMaxPpm = 480_000,
                )
            } else {
                EvalRecall(serial = -1, scorePpm = 0, label = "", hdcTier = 1, hdcMaxPpm = 110_000)
            }
        }

        override fun memoryCount(): Int = memoryCount
        override fun memoryLabels(): List<String> = labels.toList()
        override fun hdcWmUsed(): Int = hdcWmUsed
        override fun hdcLtmUsed(): Int = hdcLtmUsed
        override fun pdLtp(): Long = pdLtp
        override fun pdLtd(): Long = pdLtd
        override fun timestep(): Long = timestep
    }

    private class ScriptedGrader(var fn: (String, String, String) -> QwenGrade?) : QwenBlindGrader {
        val calls = mutableListOf<Triple<String, String, String>>()
        override fun grade(question: String, fact: String, candidate: String): QwenGrade? {
            calls += Triple(question, fact, candidate)
            return fn(question, fact, candidate)
        }
    }

    private class MapKV : KVStore {
        val map = HashMap<String, String>()
        override fun getString(key: String): String? = map[key]
        override fun putString(key: String, value: String) { map[key] = value }
    }

    private class FakeTeacherCore : TeacherCoreApi {
        var serial = 1
        override fun captureSnapshot(prompt: String, topic: String) = BeforeSnapshot(
            prompt = prompt, topic = topic, prediction = "콩이", serial = serial,
            scorePpm = 800_000, tier = 2, novel = true, uncertain = false, capturedAtMs = 0L,
        )
        override fun applyCorrection(text: String): Int = 2
    }

    private class SilentTeacher : TeacherEngine {
        override val name: String = "scripted"
        override fun judge(case: TeacherCase): String = ""
    }

    private fun tempDir(): File = Files.createTempDirectory("synapse-score-test").toFile()

    private fun store(dir: File): LearningScoreStore = LearningScoreStore(File(dir, "learning_score.json"))

    private fun passingGrader() = ScriptedGrader { _, _, _ -> QwenGrade(true, 900_000) }

    private fun newScope() = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    private fun manager(
        engine: FakeEngine,
        store: LearningScoreStore,
        facts: () -> List<EvalFact> = { emptyList() },
        grader: QwenBlindGrader? = passingGrader(),
        tempC: () -> Float = { 30f },
        clock: () -> Long = { T0 },
        dayKey: (Long) -> String = { "2026-12-19" },
        scope: CoroutineScope = newScope(),
    ): LearningScoreManager = LearningScoreManager(
        probe = engine,
        store = store,
        facts = facts,
        grader = grader,
        thermalTempC = tempC,
        engineSection = { block -> block() },
        scope = scope,
        clock = clock,
        dayKey = dayKey,
        dispatch = Dispatchers.Unconfined,
    )

    // ------------------------------------------------ ① re-evaluation stability

    @Test
    fun sameEngineStateKeepsAnchorScoreAndTrendEvenWhenRotatingItemsVary() {
        val engine = FakeEngine().apply { corpus() }
        val evaluator = LearningScoreEvaluator(engine) { T0 }

        // Run 1: rotation 0, Qwen passes everything.
        val probe0 = evaluator.probe(LearningScoreBank.items(0), emptyList())!!
        val first = evaluator.complete(probe0, passingGrader(), 30f, previous = null, trigger = "manual")!!

        // Run 2: rotation 1 (different paraphrases), Qwen now FAILS everything.
        val failing = ScriptedGrader { _, _, _ -> QwenGrade(false, 900_000) }
        val probe1 = evaluator.probe(LearningScoreBank.items(1), emptyList())!!
        val second = evaluator.complete(probe1, failing, 30f, previous = first, trigger = "manual")!!

        // The rotating set really changed…
        assertNotEquals(
            LearningScoreBank.rotatingItems(0).map { it.id },
            LearningScoreBank.rotatingItems(1).map { it.id },
        )
        // …the rotating generalization score moved…
        assertNotEquals(first.rotatingScore, second.rotatingScore)
        // …but the fixed anchor did not: same score, same pass count, delta 0.
        assertEquals(first.anchorScore, second.anchorScore)
        assertEquals(first.anchorPassed, second.anchorPassed)
        assertEquals(first.anchorTotal, second.anchorTotal)
        assertEquals(0, second.anchorDelta)
        assertEquals(95, first.anchorScore) // 19 tier units × 5

        // And a third run on the same state with rotation 0 again gives the same anchor too.
        val probe2 = evaluator.probe(LearningScoreBank.items(0), emptyList())!!
        val third = evaluator.complete(probe2, passingGrader(), 30f, previous = second, trigger = "manual")!!
        assertEquals(first.anchorScore, third.anchorScore)
        assertEquals(0, third.anchorDelta)
    }

    @Test
    fun forgettingDropsTheCompositeAndTheAnchorTrend() {
        val engine = FakeEngine().apply { corpus() }
        val evaluator = LearningScoreEvaluator(engine) { T0 }

        val before = evaluator.complete(
            evaluator.probe(LearningScoreBank.items(0), emptyList())!!,
            passingGrader(), 30f, previous = null, trigger = "manual",
        )!!
        assertEquals(165, before.composite) // uncapped: 33 tier units × 5
        assertTrue("the composite is not capped at 100", before.composite > 100)

        // The dog fact is forgotten: the memory is gone from the store.
        engine.forget("콩이")
        val after = evaluator.complete(
            evaluator.probe(LearningScoreBank.items(0), emptyList())!!,
            passingGrader(), 30f, previous = before, trigger = "manual",
        )!!

        assertTrue("forgetting must lower the composite", after.composite < before.composite)
        assertTrue("the anchor trend must go negative", after.anchorDelta < 0)
        assertEquals(after.anchorScore - before.anchorScore, after.anchorDelta)
        assertTrue(after.sub(LearningSubScore.RECALL).passed < before.sub(LearningSubScore.RECALL).passed)
        assertTrue(after.sub(LearningSubScore.RETENTION).passed < before.sub(LearningSubScore.RETENTION).passed)
    }

    @Test
    fun theBankIsTwelveFixedAnchorsPlusEightRotatingIncludingFiveBlindQwenItems() {
        val baseline = LearningScoreBank.baselineItems()
        assertEquals(LearningScoreSchema.BASELINE_ITEMS, baseline.size)
        assertEquals(20, baseline.size)
        assertEquals(12, baseline.count { it.set == EvalSetKind.ANCHOR })
        assertEquals(8, baseline.count { it.set == EvalSetKind.ROTATING })

        // Every evaluation item is tagged EVAL — never a teacher origin.
        assertTrue(baseline.all { it.originTag == EvalOrigin.EVAL })
        assertTrue(OriginTag.entries.none { it.name == "EVAL" })
        assertFalse(TeacherVerdictSchema.GBNF.contains("\"EVAL\""))

        // Blind Qwen grades Reasoning only, 5–8 items, and never an anchor item.
        val qwen = baseline.filter { it.grader == EvalGraderKind.QWEN }
        assertEquals(5, qwen.size)
        assertTrue(qwen.all { it.category == LearningSubScore.REASONING })
        assertTrue(qwen.all { it.set == EvalSetKind.ROTATING })
        assertTrue(LearningScoreSchema.QWEN_MAX_ITEMS in 5..8)
        assertTrue(qwen.size <= LearningScoreSchema.QWEN_MAX_ITEMS)

        // All five sub-scores are represented by the deterministic bank
        // (adaptation comes from USER_EXPLICIT corrections, so it starts empty).
        assertEquals(
            setOf(LearningSubScore.RECALL, LearningSubScore.REASONING, LearningSubScore.INSTRUCTION, LearningSubScore.RETENTION),
            baseline.map { it.category }.toSet(),
        )

        // The anchor set is identical for every rotation and lists the same 5 sub-score topics.
        for (r in 0 until LearningScoreBank.rotationCount) {
            assertEquals(LearningScoreBank.ANCHOR, LearningScoreBank.items(r).take(12))
        }
    }

    // ------------------------------------------- ② USER_EXPLICIT correction

    @Test
    fun userExplicitCorrectionChangesAdaptationAndCompositeScore() {
        val engine = FakeEngine().apply { corpus() }
        val evaluator = LearningScoreEvaluator(engine) { T0 }

        // Before any correction: Adaptation has n = 0 → 측정 중 (never a fake number).
        val before = evaluator.complete(
            evaluator.probe(LearningScoreBank.items(0), emptyList())!!,
            passingGrader(), 30f, previous = null, trigger = "manual",
        )!!
        val adaptBefore = before.sub(LearningSubScore.ADAPTATION)
        assertTrue(adaptBefore.measuring)
        assertEquals(0, adaptBefore.graded)
        assertEquals(0, adaptBefore.passed)
        assertEquals(-1, adaptBefore.passRatePpm)
        assertNull(LearningScoreFormat.subScoreText(adaptBefore, "14:00"))
        assertEquals(165, before.composite)

        // The user corrects the dog's name and the engine learns it.
        engine.replace("콩이", "강아지 이름은 나비야")
        val correction = EvalFact(
            topic = "강아지 이름은 나비야",
            text = "강아지 이름은 나비야",
            originTag = OriginTag.USER_EXPLICIT.name,
        )
        val after = evaluator.complete(
            evaluator.probe(LearningScoreBank.items(0), listOf(correction))!!,
            passingGrader(), 30f, previous = before, trigger = "manual",
        )!!

        val adaptAfter = after.sub(LearningSubScore.ADAPTATION)
        assertFalse(adaptAfter.measuring)
        assertEquals(1, adaptAfter.graded)
        assertEquals(1, adaptAfter.passed)
        assertEquals(1_000_000, adaptAfter.passRatePpm)
        assertEquals("100.0%", LearningScoreFormat.percentText(adaptAfter.passRatePpm))
        assertEquals(T0, adaptAfter.lastEvaluatedAtMs)
        assertNotNull(LearningScoreFormat.subScoreText(adaptAfter, "14:00"))

        // Contradicted 강아지 anchor items are invalidated (7 items across anchor+rotating),
        // the correction-driven Adaptation probe (+10) replaces them, so the composite changed.
        assertEquals(7, after.invalidated)
        assertEquals(130, after.composite)
        assertNotEquals(before.composite, after.composite)

        // Items about the other topics are still graded — only the corrected topic was invalidated.
        assertTrue(after.sub(LearningSubScore.RECALL).passed > 0)
        assertTrue(after.anchorPassed < before.anchorPassed)
    }

    @Test
    fun aCorrectionTheEngineDidNotLearnFailsAdaptationAndLowersTheComposite() {
        val engine = FakeEngine().apply { corpus() } // still recalls the old fact
        val evaluator = LearningScoreEvaluator(engine) { T0 }
        val correction = EvalFact(
            topic = "강아지 이름은 나비야",
            text = "강아지 이름은 나비야",
            originTag = OriginTag.USER_EXPLICIT.name,
        )
        val record = evaluator.complete(
            evaluator.probe(LearningScoreBank.items(0), listOf(correction))!!,
            passingGrader(), 30f, previous = null, trigger = "manual",
        )!!
        val adapt = record.sub(LearningSubScore.ADAPTATION)
        assertFalse(adapt.measuring)
        assertEquals(1, adapt.graded)
        assertEquals(0, adapt.passed) // penalized: the corrected fact was not reflected
        assertEquals(0, adapt.passRatePpm)
        // The old label still says 콩이, so the contradicted items were invalidated
        // and the failed adaptation probe adds nothing.
        assertTrue(record.composite < 165)
    }

    @Test
    fun evalTaggedFactsNeverDriveAdaptation() {
        val engine = FakeEngine().apply { corpus() }
        val evaluator = LearningScoreEvaluator(engine) { T0 }
        val evalFact = EvalFact(topic = "강아지 이름은 나비야", text = "강아지 이름은 나비야", originTag = "EVAL")
        val record = evaluator.complete(
            evaluator.probe(LearningScoreBank.items(0), listOf(evalFact))!!,
            passingGrader(), 30f, previous = null, trigger = "manual",
        )!!
        assertTrue(record.sub(LearningSubScore.ADAPTATION).measuring)
        assertEquals(0, record.invalidated)
        assertEquals(165, record.composite)
        assertEquals(EvalOrigin.EVAL, record.originTag)
    }

    // -------------------------------------------------- ③ EVAL isolation

    @Test
    fun evaluationLeavesEngineCountersAndTeacherQueueBitForBitIdentical() {
        val engine = FakeEngine().apply { corpus() }
        val bridge = TeacherBridge(
            store = TeacherMemoryStore(MapKV()),
            quarantine = QuarantineStore(MapKV()),
            engine = SilentTeacher(),
            core = FakeTeacherCore(),
        ).also { it.teacherEnabled = true }
        // One queued case and one USER_EXPLICIT fact in the bridge before evaluating.
        bridge.observe("내 강아지 이름은 콩이야", userStated = true, reason = OfferReason.POST_TURN)
        assertEquals(1, bridge.pendingCount())
        val statusBefore = bridge.status()
        val factsBefore = bridge.facts()

        val before = snapshotOf(engine)
        val storeDir = tempDir()
        val scope = newScope()
        val mgr = manager(engine, store(storeDir), facts = { EvalFact.from(bridge.facts()) }, scope = scope)
        val record = runBlocking { mgr.runEvaluation(LearningScoreSchema.TRIGGER_MANUAL) }
        scope.cancel()

        assertNotNull(record)
        assertTrue("the evaluator must restore the snapshot", record!!.restored)
        assertEquals(1, engine.snapshotCalls)
        assertEquals(1, engine.restoreCalls)
        assertEquals(before, snapshotOf(engine))

        // The exact counters Kaya's gate names:
        assertEquals(5, engine.memoryCount)
        assertEquals(2, engine.hdcWmUsed)
        assertEquals(3, engine.hdcLtmUsed)
        assertEquals(120L, engine.pdLtp)
        assertEquals(40L, engine.pdLtd)
        assertEquals(9_000L, engine.timestep)
        assertEquals(before.hash, engine.stateHash())
        assertEquals(record.stateHash, engine.stateHash())

        // The TeacherBridge queue and its counters were never touched.
        assertEquals(1, bridge.pendingCount())
        assertEquals(statusBefore, bridge.status())
        assertEquals(factsBefore, bridge.facts())
        assertEquals(1, bridge.status().offered)
        assertEquals(0, bridge.status().quarantined)
    }

    @Test
    fun anInterruptedProbeStillRestoresTheEngineAndReturnsNoScore() {
        val engine = FakeEngine().apply { corpus() }
        val before = snapshotOf(engine)
        val evaluator = LearningScoreEvaluator(engine) { T0 }
        var calls = 0
        val result = evaluator.probe(LearningScoreBank.items(0), emptyList()) { ++calls > 2 }
        assertNull(result)
        assertTrue(engine.restoreCalls >= 1)
        assertEquals(before, snapshotOf(engine))
    }

    @Test
    fun aSnapshotThatCannotBeTakenProducesNoScore() {
        val engine = FakeEngine().apply { corpus() }
        engine.failSnapshot = true
        val evaluator = LearningScoreEvaluator(engine) { T0 }
        assertNull(evaluator.probe(LearningScoreBank.items(0), emptyList()))
        assertEquals(0, engine.restoreCalls)
    }

    @Test
    fun theEvaluatorSourceOnlyTouchesRecallThroughSnapshotRestore() {
        val core = File("src/main/java/com/corejbh/synapse/core/LearningScore.kt").readText()
        val mgr = File("src/main/java/com/corejbh/synapse/core/LearningScoreManager.kt").readText()
        // The probe phase restores in a `finally` (interrupt/exception safe).
        assertTrue(core.contains("finally {\n            restored = core.restoreState(blob)"))
        assertTrue(core.contains("val blob = core.snapshotState() ?: return null"))
        // EVAL probes never teach: the evaluator has no teach/observe/applyCorrection call.
        assertFalse(core.contains(".teach("))
        assertFalse(core.contains("applyCorrection"))
        assertFalse(core.contains("bridge.observe"))
        // The probe adapter uses recall + snapshot/restore and nothing that writes memory.
        val adapter = mgr.substringAfter("class SynapseEvalProbeCore").substringBefore("class LlamaBlindGrader")
        assertTrue(adapter.contains("core.snapshotState()"))
        assertTrue(adapter.contains("core.restoreState(bytes)"))
        assertTrue(adapter.contains("core.recall(cue)"))
        assertFalse(adapter.contains(".teach("))
        assertFalse(adapter.contains("applyCorrection"))
        assertFalse(adapter.contains("TeacherBridge"))
    }

    // ------------------------------------------------- blind Qwen grading

    @Test
    fun thermalAtOrAbove38SkipsQwenAndRecordsNaWithoutFaking() {
        val engine = FakeEngine().apply { corpus() }
        val evaluator = LearningScoreEvaluator(engine) { T0 }
        val grader = passingGrader()
        val record = evaluator.complete(
            evaluator.probe(LearningScoreBank.items(0), emptyList())!!,
            grader, 38.0f, previous = null, trigger = "manual",
        )!!
        assertEquals(0, grader.calls.size)
        assertTrue(record.qwenSkipped)
        assertEquals(0, record.qwenGraded)
        assertEquals(5, record.qwenNa)
        val reasoning = record.sub(LearningSubScore.REASONING)
        assertTrue(reasoning.measuring)
        assertEquals(0, reasoning.graded)
        assertEquals(5, reasoning.na)
        assertEquals(-1, reasoning.passRatePpm)
        // The deterministic score is still real (anchor 95; rotating deterministic 15).
        assertEquals(95, record.anchorScore)
        assertEquals(110, record.composite)
        assertEquals(15, record.rotatingScore)

        // Just below 38 °C grades normally.
        val grader2 = passingGrader()
        val cool = evaluator.complete(
            evaluator.probe(LearningScoreBank.items(0), emptyList())!!,
            grader2, 37.9f, previous = record, trigger = "manual",
        )!!
        assertEquals(5, grader2.calls.size)
        assertFalse(cool.qwenSkipped)
        assertEquals(5, cool.qwenGraded)
        assertEquals(0, cool.qwenNa)
        assertEquals(5, cool.sub(LearningSubScore.REASONING).passed)
        assertEquals(5, cool.sub(LearningSubScore.REASONING).graded)
        assertEquals(165, cool.composite)

        // An unreadable sensor (NaN) is conservative: skip, N/A.
        val nanTemp = evaluator.complete(
            evaluator.probe(LearningScoreBank.items(0), emptyList())!!,
            passingGrader(), Float.NaN, previous = cool, trigger = "manual",
        )!!
        assertTrue(nanTemp.qwenSkipped)
        assertTrue(nanTemp.sub(LearningSubScore.REASONING).measuring)
    }

    @Test
    fun confidenceBelowTheGateIsNaAndAtTheGateIsGraded() {
        val engine = FakeEngine().apply { corpus() }
        val evaluator = LearningScoreEvaluator(engine) { T0 }

        val low = evaluator.complete(
            evaluator.probe(LearningScoreBank.items(0), emptyList())!!,
            ScriptedGrader { _, _, _ -> QwenGrade(true, 649_000) }, 30f, null, "manual",
        )!!
        assertEquals(0, low.qwenGraded)
        assertEquals(5, low.qwenNa)
        assertTrue(low.sub(LearningSubScore.REASONING).measuring)
        assertEquals(110, low.composite)

        val atGate = evaluator.complete(
            evaluator.probe(LearningScoreBank.items(0), emptyList())!!,
            ScriptedGrader { _, _, _ -> QwenGrade(true, 650_000) }, 30f, null, "manual",
        )!!
        assertEquals(5, atGate.qwenGraded)
        assertEquals(0, atGate.qwenNa)
        assertEquals(5, atGate.sub(LearningSubScore.REASONING).passed)
        assertEquals(5, atGate.sub(LearningSubScore.REASONING).graded)
    }

    @Test
    fun nanConfidenceUnavailableBusyAndUncertainAllBecomeNa() {
        val engine = FakeEngine().apply { corpus() }
        val evaluator = LearningScoreEvaluator(engine) { T0 }

        fun run(grader: QwenBlindGrader?) = evaluator.complete(
            evaluator.probe(LearningScoreBank.items(0), emptyList())!!,
            grader, 30f, null, "manual",
        )!!

        // NaN confidence (null ppm)
        val nan = run(ScriptedGrader { _, _, _ -> QwenGrade(true, null) })
        assertEquals(5, nan.qwenNa)
        assertTrue(nan.sub(LearningSubScore.REASONING).measuring)

        // Model missing / busy: the grader answers null.
        val none = run(ScriptedGrader { _, _, _ -> null })
        assertEquals(5, none.qwenNa)
        assertEquals(0, none.qwenGraded)

        // UNCERTAIN (pass == null) is neither a pass nor a fail.
        val uncertain = run(ScriptedGrader { _, _, _ -> QwenGrade(null, 900_000) })
        assertEquals(5, uncertain.qwenNa)

        // A grader that throws is contained, not a fake score.
        val threw = run(ScriptedGrader { _, _, _ -> throw IllegalStateException("boom") })
        assertEquals(5, threw.qwenNa)
        assertEquals(110, threw.composite)

        // No grader at all (e.g. before the model is wired) → N/A.
        val noGrader = run(null)
        assertEquals(5, noGrader.qwenNa)
    }

    @Test
    fun blindGradeParserReadsGradeAndConfidenceAndRejectsGarbage() {
        assertEquals(QwenGrade(true, 820_000), BlindGradeParser.parse("GRADE=PASS CONF=0.82"))
        assertEquals(QwenGrade(false, 700_000), BlindGradeParser.parse("grade=fail confidence=0.7"))
        assertEquals(QwenGrade(null, 900_000), BlindGradeParser.parse("GRADE=UNCERTAIN CONF=0.9"))
        // NaN / unreadable confidence is kept as null → the evaluator records N/A.
        assertEquals(QwenGrade(true, null), BlindGradeParser.parse("GRADE=PASS CONF=nan"))
        assertEquals(QwenGrade(true, null), BlindGradeParser.parse("GRADE=PASS CONF=NaN"))
        assertEquals(QwenGrade(true, null), BlindGradeParser.parse("GRADE=PASS CONF=abc"))
        assertEquals(QwenGrade(true, null), BlindGradeParser.parse("GRADE=PASS"))
        assertEquals(QwenGrade(true, null), BlindGradeParser.parse("GRADE=PASS CONF=1.5"))
        assertNull(BlindGradeParser.parse(""))
        assertNull(BlindGradeParser.parse("I think it is fine."))
        assertNull(BlindGradeParser.parseConfidencePpm("NaN"))
        assertNull(BlindGradeParser.parseConfidencePpm("-0.2"))
        assertEquals(1_000_000, BlindGradeParser.parseConfidencePpm("1.0"))
        assertEquals(0, BlindGradeParser.parseConfidencePpm("0"))
    }

    @Test
    fun theQwenPromptIsBlindAndCarriesQuestionFactCandidate() {
        val prompt = BlindGradePrompt.build("강아지의 이름은 무엇인가?", "내 강아지 이름은 콩이야", "내 강아지 이름은 콩이야")
        assertTrue(prompt.contains("QUESTION: 강아지의 이름은 무엇인가?"))
        assertTrue(prompt.contains("FACT: 내 강아지 이름은 콩이야"))
        assertTrue(prompt.contains("CANDIDATE: 내 강아지 이름은 콩이야"))
        assertTrue(prompt.contains("blind grader"))
        assertTrue(prompt.contains("GRADE=PASS"))
        // Blind: the prompt never says whether the candidate came from Synapse's own memory.
        assertFalse(prompt.contains("Synapse"))
        assertFalse(prompt.contains("anchor"))
        assertFalse(prompt.contains("rotating"))
    }

    // ------------------------------------------------------ schedule & guards

    @Test
    fun autoDecisionNeedsChargingIdleChangedHashAndAllowsTwoPerDay() {
        val base = LearningScoreState(
            latest = sampleRecord(), baselineDone = true, dayKey = "2026-12-19",
            autoCount = 0, lastEvaluatedStateHash = 111L, totalEvaluations = 1,
        )
        val day = { _: Long -> "2026-12-19" }

        assertFalse(LearningScoreScheduler.autoDecision(base, T0, charging = false, idle = true, mode = GuardMode.NORMAL, stateHash = 222L, dayKey = day).run)
        assertFalse(LearningScoreScheduler.autoDecision(base, T0, charging = true, idle = false, mode = GuardMode.BURST, stateHash = 222L, dayKey = day).run)
        assertFalse(LearningScoreScheduler.autoDecision(base, T0, charging = true, idle = true, mode = GuardMode.PAUSE, stateHash = 222L, dayKey = day).run)
        assertFalse(LearningScoreScheduler.autoDecision(base, T0, charging = true, idle = true, mode = GuardMode.NORMAL, stateHash = 111L, dayKey = day).run)

        val ok = LearningScoreScheduler.autoDecision(base, T0, charging = true, idle = true, mode = GuardMode.BURST, stateHash = 222L, dayKey = day)
        assertTrue(ok.run)
        assertEquals("ok", ok.reason)

        // A phone with no score gets the baseline first, never an auto run.
        val fresh = LearningScoreState()
        assertEquals("baseline-pending", LearningScoreScheduler.autoDecision(fresh, T0, true, true, GuardMode.BURST, 222L, day).reason)
        assertTrue(LearningScoreScheduler.shouldRunBaseline(fresh))
        assertFalse(LearningScoreScheduler.shouldRunBaseline(base))

        // Daily cap: two already counted today → refused; a new day → allowed again.
        assertEquals("daily-max", LearningScoreScheduler.autoDecision(base.copy(autoCount = 2), T0, true, true, GuardMode.NORMAL, 222L, day).reason)
        assertTrue(LearningScoreScheduler.autoDecision(base.copy(autoCount = 2), T0, true, true, GuardMode.NORMAL, 222L) { "2026-12-20" }.run)
    }

    @Test
    fun managerRunsBaselineOnceThenAutoAtMostTwicePerDayWithHashDedupe() {
        val engine = FakeEngine().apply { corpus() }
        val dir = tempDir()
        val scope = newScope()
        var now = T0
        var today = "2026-12-19"
        val mgr = manager(engine, store(dir), clock = { now }, dayKey = { today }, scope = scope)

        // First run: the compact baseline runs automatically and is persisted.
        assertNotNull(mgr.maybeRunBaseline())
        val baseline = mgr.current
        assertNotNull(baseline.latest)
        assertTrue(baseline.baselineDone)
        assertEquals(LearningScoreSchema.TRIGGER_BASELINE, baseline.latest!!.trigger)
        assertEquals(1, baseline.totalEvaluations)
        assertEquals(0, baseline.autoCount)
        assertTrue(File(dir, "learning_score.json").isFile)
        // Second call is a no-op — the baseline is recorded.
        assertNull(mgr.maybeRunBaseline())

        // Same state hash: auto-eval is refused (nothing changed).
        assertNull(mgr.afterWakeSleepCycle(GuardMode.NORMAL, charging = true, idle = true, stateHash = baseline.lastEvaluatedStateHash))

        // Hash changed, charging + idle: auto run 1 and 2 happen, the third is refused.
        assertNotNull(mgr.afterWakeSleepCycle(GuardMode.NORMAL, charging = true, idle = true, stateHash = 101L))
        assertEquals(1, mgr.current.autoCount)
        assertEquals(LearningScoreSchema.TRIGGER_AUTO, mgr.current.latest!!.trigger)
        // Same engine state → the anchor did not move: delta 0.
        assertEquals(0, mgr.current.latest!!.anchorDelta)

        assertNotNull(mgr.afterWakeSleepCycle(GuardMode.BURST, charging = true, idle = true, stateHash = 202L))
        assertEquals(2, mgr.current.autoCount)

        assertNull(mgr.afterWakeSleepCycle(GuardMode.NORMAL, charging = true, idle = true, stateHash = 303L))
        assertEquals(2, mgr.current.autoCount)

        // Not charging / not idle also refused.
        today = "2026-12-20"
        assertNull(mgr.afterWakeSleepCycle(GuardMode.NORMAL, charging = false, idle = true, stateHash = 404L))
        assertNull(mgr.afterWakeSleepCycle(GuardMode.NORMAL, charging = true, idle = false, stateHash = 404L))
        assertEquals(2, mgr.current.autoCount)

        // A new day resets the daily budget; manual is never capped.
        assertNotNull(mgr.afterWakeSleepCycle(GuardMode.NORMAL, charging = true, idle = true, stateHash = 505L))
        assertEquals("2026-12-20", mgr.current.dayKey)
        assertEquals(1, mgr.current.autoCount)
        assertNotNull(mgr.evaluateNow())
        assertEquals(1, mgr.current.autoCount) // manual does not spend the auto budget
        assertEquals(LearningScoreSchema.TRIGGER_MANUAL, mgr.current.latest!!.trigger)
        scope.cancel()
    }

    @Test
    fun aFailedRestoreIsMarkedNotRestoredAndAbortsTheCommit() {
        val engine = FakeEngine().apply { corpus() }
        val evaluator = LearningScoreEvaluator(engine) { T0 }
        engine.failRestore = true
        val probe = evaluator.probe(LearningScoreBank.items(0), emptyList())!!
        assertFalse("restored must be false when restoreState() refused", probe.restored)
        val record = evaluator.complete(probe, passingGrader(), 30f, previous = null, trigger = "manual")!!
        assertFalse(record.restored)
    }

    @Test
    fun restoredFalseAbortsCommitAndLeavesPreviousScoreStateAndFileUntouched() {
        val engine = FakeEngine().apply { corpus() }
        val dir = tempDir()
        val scope = newScope()
        val mgr = manager(engine, store(dir), scope = scope)
        // A committed baseline first: the file and in-memory state exist.
        assertNotNull(mgr.maybeRunBaseline())
        val file = File(dir, "learning_score.json")
        val rawBefore = file.readText()
        val stateBefore = mgr.current
        assertEquals(1, stateBefore.totalEvaluations)

        // Kaya's 0.7.0 condition: the probe's snapshot cannot be restored.
        val restoresBefore = engine.restoreCalls
        engine.failRestore = true
        val result = runBlocking { mgr.runEvaluation(LearningScoreSchema.TRIGGER_MANUAL) }
        assertNull("restored == false must not commit a record", result)
        assertEquals("the previous file stays byte-for-byte identical", rawBefore, file.readText())
        assertEquals(stateBefore, mgr.current)
        assertEquals(stateBefore, store(dir).load())
        assertEquals(1, engine.restoreCalls - restoresBefore)

        // The single-flight job path (`evaluateNow`) obeys the same guard.
        assertNotNull(mgr.evaluateNow())
        assertEquals(rawBefore, file.readText())
        assertEquals(stateBefore, mgr.current)
        assertEquals(stateBefore, store(dir).load())

        // Once restore works again the next evaluation commits normally.
        engine.failRestore = false
        val ok = runBlocking { mgr.runEvaluation(LearningScoreSchema.TRIGGER_MANUAL) }
        assertNotNull(ok)
        assertTrue(ok!!.restored)
        assertEquals(2, mgr.current.totalEvaluations)
        assertNotEquals(rawBefore, file.readText())
        scope.cancel()
    }

    // ------------------------------------------- interruption & atomic storage

    @Test
    fun anInterruptedEvaluationCommitsNothingAndLeavesTheFileUntouched() {
        val engine = FakeEngine().apply { corpus() }
        val dir = tempDir()
        val scope = newScope()
        val mgr = manager(engine, store(dir), scope = scope)
        assertNotNull(mgr.maybeRunBaseline())
        val file = File(dir, "learning_score.json")
        val rawBefore = file.readText()
        val stateBefore = mgr.current

        // Cancel during the Qwen grading phase (after 2 graded items).
        var abort = false
        var n = 0
        val grader = ScriptedGrader { _, _, _ ->
            if (++n == 2) abort = true
            QwenGrade(true, 900_000)
        }
        val mgr2 = manager(
            engine, store(dir), grader = grader, scope = scope,
        )
        // mgr2 loaded the committed baseline from the same file.
        assertEquals(stateBefore.latest, mgr2.current.latest)
        val result = runBlocking { mgr2.runEvaluation(LearningScoreSchema.TRIGGER_MANUAL) { abort } }
        assertNull(result)
        assertEquals(rawBefore, file.readText())
        assertEquals(stateBefore, mgr2.current)
        assertEquals(stateBefore, store(dir).load())

        // Aborted before anything started: nothing written either.
        assertNull(runBlocking { mgr2.runEvaluation(LearningScoreSchema.TRIGGER_MANUAL) { true } })
        assertEquals(rawBefore, file.readText())
        scope.cancel()
    }

    @Test
    fun stateRoundTripsThroughTheAtomicJsonFile() {
        val dir = tempDir()
        val st = store(dir)
        val record = sampleRecord()
        val state = LearningScoreState(
            latest = record, baselineDone = true, dayKey = "2026-12-19",
            autoCount = 2, lastEvaluatedStateHash = -1234567890123456789L, totalEvaluations = 9,
        )
        assertTrue(st.save(state))
        val loaded = st.load()
        assertEquals(state, loaded)
        assertEquals(record, loaded.latest)
        assertEquals(EvalOrigin.EVAL, loaded.latest!!.originTag)
        assertEquals(record.subs, loaded.latest!!.subs)
        // The state hash (a full 64-bit value) survives as a string, not a rounded double.
        assertEquals(-1234567890123456789L, loaded.lastEvaluatedStateHash)
        // Temp file gone; the target is the JSON document.
        assertFalse(File(st.tempPath).exists())
        val raw = st.readRaw()!!
        assertTrue(raw.startsWith("{\"v\":1"))
        assertTrue(raw.contains("\"originTag\":\"EVAL\""))
    }

    @Test
    fun aCorruptFileLoadsAsAFreshStateInsteadOfCrashing() {
        val dir = tempDir()
        val file = File(dir, "learning_score.json")
        file.writeText("{\"v\":1,\"latest\":{\"composite\":")
        val loaded = store(dir).load()
        assertEquals(LearningScoreState(), loaded)
        assertNull(loaded.latest)
        assertFalse(loaded.baselineDone)
    }

    @Test
    fun aFailedWriteLeavesThePreviousCommittedFileIntact() {
        val dir = tempDir()
        val st = store(dir)
        val good = LearningScoreState(latest = sampleRecord(), baselineDone = true, totalEvaluations = 1)
        assertTrue(st.save(good))
        val rawGood = File(dir, "learning_score.json").readText()

        // Make the temp path unwritable by putting a directory there.
        assertTrue(File(st.tempPath).mkdirs())
        assertFalse(st.save(LearningScoreState(baselineDone = true, totalEvaluations = 99)))
        assertEquals(rawGood, File(dir, "learning_score.json").readText())
        assertEquals(good, st.load())
    }

    // ---------------------------------------- notification, Lab & version wiring

    @Test
    fun notificationDetailCarriesTheCompositeOrMeasuring() {
        assertEquals(
            "학습 점수 142 · run 100 ms · rest 1000 ms · #7",
            LearningScoreFormat.notificationDetail("학습 점수 142", "run 100 ms · rest 1000 ms · #7"),
        )
        assertEquals("학습 점수 측정 중", LearningScoreFormat.notificationDetail("학습 점수 측정 중", ""))
        assertEquals("+10", LearningScoreFormat.deltaText(10))
        assertEquals("−5", LearningScoreFormat.deltaText(-5))
        assertEquals("±0", LearningScoreFormat.deltaText(0))
        assertEquals("92.0%", LearningScoreFormat.percentText(920_000))
        assertNull(LearningScoreFormat.percentText(-1))
        val sub = SubScoreSnapshot(LearningSubScore.RECALL, passed = 9, graded = 10, lastEvaluatedAtMs = T0)
        assertEquals("90.0% · n=10 · 14:05", LearningScoreFormat.subScoreText(sub, "14:05"))
        assertNull(LearningScoreFormat.subScoreText(SubScoreSnapshot.measuring(LearningSubScore.ADAPTATION), "14:05"))
    }

    @Test
    fun bgServicePrintsTheScoreInTheCardAndRepaintsOnCommit() {
        val src = File("src/main/java/com/corejbh/synapse/bg/BgLearningService.kt").readText()
        assertTrue(src.contains("R.string.bg_score,"))
        assertTrue(src.contains("R.string.bg_score_measuring"))
        assertTrue(src.contains("withScore(detail)"))
        assertTrue(src.contains("LearningScoreBoard.observer = scoreObserver"))
        assertTrue(src.contains("LearningScoreBoard.observer === scoreObserver"))
        assertTrue(src.contains("private fun refreshCardScore()"))
        assertTrue(src.contains("learningScore.afterWakeSleepCycle("))
        assertTrue(src.contains("charging = sample.charging"))
        assertTrue(src.contains("idle = !sample.screenOn"))
        assertTrue(src.contains("stateHash = stateHashNow"))
        assertTrue(src.contains("stateHashNow = core.stateHash()"))
    }

    @Test
    fun labHasTheTopLearningScoreCardAndTheEvaluateNowButton() {
        val lab = File("src/main/java/com/corejbh/synapse/ui/LabScreen.kt").readText()
        val app = File("src/main/java/com/corejbh/synapse/ui/App.kt").readText()
        val application = File("src/main/java/com/corejbh/synapse/SynapseApplication.kt").readText()
        assertTrue(lab.contains("LearningScoreCard(manager = learningScore)"))
        assertTrue(lab.contains("index = \"00\""))
        assertTrue(lab.indexOf("index = \"00\"") < lab.indexOf("index = \"01\""))
        assertTrue(lab.contains("R.string.learning_score_title"))
        assertTrue(lab.contains("R.string.learning_score_eval_now"))
        assertTrue(lab.contains("R.string.learning_score_sub_recall"))
        assertTrue(lab.contains("R.string.learning_score_sub_reasoning"))
        assertTrue(lab.contains("R.string.learning_score_sub_instruction"))
        assertTrue(lab.contains("R.string.learning_score_sub_adaptation"))
        assertTrue(lab.contains("R.string.learning_score_sub_retention"))
        assertTrue(lab.contains("manager.evaluateNow()"))
        assertTrue(lab.contains("LearningScoreFormat.deltaText(record.anchorDelta)"))
        assertTrue(lab.contains("LearningScoreBoard.state.collectAsState()"))
        assertTrue(lab.contains("LearningScoreBoard.evaluating.collectAsState()"))
        // Measuring is shown instead of a number when n == 0.
        assertTrue(lab.contains("if (sub == null || sub.measuring)"))
        assertTrue(app.contains("learningScore = app.learningScore"))
        assertTrue(application.contains("\"learning_score.json\""))
        assertTrue(application.contains("learningScore.maybeRunBaseline()"))
        assertTrue(application.contains("SynapseEvalProbeCore(core)"))
        assertTrue(application.contains("LlamaBlindGrader(llama)"))
    }

    @Test
    fun versionIsBumpedTo077Teacher() {
        val gradle = File("build.gradle.kts").readText()
        assertTrue(gradle.contains("versionCode = 30"))
        assertTrue(gradle.contains("versionName = \"0.7.7-teacher\""))
    }

    @Test
    fun stringsExistInAllThreeLocalesAndNeverCallItIq() {
        val keys = listOf(
            "learning_score_title", "learning_score_sub", "learning_score_composite",
            "learning_score_anchor", "learning_score_rotating", "learning_score_last",
            "learning_score_subs", "learning_score_sub_recall", "learning_score_sub_reasoning",
            "learning_score_sub_instruction", "learning_score_sub_adaptation",
            "learning_score_sub_retention", "learning_score_measuring", "learning_score_eval_now",
            "learning_score_evaluating", "learning_score_none", "learning_score_qwen",
            "learning_score_qwen_skipped", "learning_score_qwen_na", "learning_score_trigger_baseline",
            "learning_score_trigger_auto", "learning_score_trigger_manual", "bg_score", "bg_score_measuring",
        )
        val iqWord = Regex("(?<![A-Za-z])IQ(?![A-Za-z])")
        for (locale in listOf("values", "values-ko", "values-ja")) {
            val text = File("src/main/res/$locale/strings.xml").readText()
            for (k in keys) {
                assertTrue("$locale is missing $k", text.contains("name=\"$k\""))
            }
            assertTrue("$locale still says v0.6.9", !text.contains("v0.6.9"))
            // Never label it "IQ" anywhere in the UI strings.
            assertFalse("$locale mentions IQ", iqWord.containsMatchIn(text))
        }
        val ko = File("src/main/res/values-ko/strings.xml").readText()
        assertTrue(ko.contains(">학습 점수<"))
        assertTrue(ko.contains(">지금 평가<"))
        assertTrue(ko.contains(">측정 중<"))
        assertTrue(ko.contains(">학습 점수 %1\$d<"))
        assertTrue(ko.contains(">학습 점수 측정 중<"))
    }

    // ------------------------------------------------------------- helpers

    private fun snapshotOf(e: FakeEngine) = EngineSnapshot(
        e.memoryCount, e.hdcWmUsed, e.hdcLtmUsed, e.pdLtp, e.pdLtd, e.timestep, e.stateHash(),
    )

    private data class EngineSnapshot(
        val memoryCount: Int, val hdcWmUsed: Int, val hdcLtmUsed: Int,
        val pdLtp: Long, val pdLtd: Long, val timestep: Long, val hash: Long,
    )

    private fun sampleRecord(): LearningScoreRecord = LearningScoreRecord(
        computedAtMs = T0,
        trigger = LearningScoreSchema.TRIGGER_MANUAL,
        composite = 142,
        anchorScore = 80,
        anchorPassed = 10,
        anchorTotal = 12,
        anchorDelta = 5,
        rotatingScore = 40,
        rotatingPassed = 5,
        rotatingTotal = 8,
        subs = listOf(
            SubScoreSnapshot(LearningSubScore.RECALL, passed = 5, graded = 6, na = 0, lastEvaluatedAtMs = T0),
            SubScoreSnapshot(LearningSubScore.REASONING, passed = 4, graded = 5, na = 1, lastEvaluatedAtMs = T0),
            SubScoreSnapshot(LearningSubScore.INSTRUCTION, passed = 3, graded = 3, na = 0, lastEvaluatedAtMs = T0),
            SubScoreSnapshot.measuring(LearningSubScore.ADAPTATION),
            SubScoreSnapshot(LearningSubScore.RETENTION, passed = 2, graded = 3, na = 0, lastEvaluatedAtMs = T0),
        ),
        stateHash = 0x5A5A_1234_5678L,
        qwenSkipped = false,
        qwenGraded = 4,
        qwenNa = 1,
        invalidated = 0,
    )

    companion object {
        private const val T0 = 1_766_112_000_000L // a fixed wall-clock ms; tests inject the day key.

        private val CORPUS = listOf(
            "내 강아지 이름은 콩이야",
            "우리 집 고양이는 나비야",
            "오늘 회의는 세 시에 시작해",
            "비트코인은 21백만 개까지만 발행돼",
            "서울 지하철 2호선은 순환선이야",
        )
    }
}
