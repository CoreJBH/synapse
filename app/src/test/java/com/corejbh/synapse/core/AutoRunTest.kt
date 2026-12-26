package com.corejbh.synapse.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The one-touch log and the 57-field GateResult mapping. Both are pure Kotlin,
 * so CI can prove them on the JVM; the numbers come from the C++ gate run.
 */
class AutoRunTest {

    private fun gateArray(pass: Int = 1, orderSeparated: Int = 10, resPass: Int = 1): IntArray {
        val a = IntArray(57)
        a[0] = pass
        a[1] = 3
        a[2] = 2
        a[6] = 10000
        a[13] = 10
        a[14] = 10
        a[20] = 1
        a[22] = 0
        a[23] = 1
        a[24] = 1
        a[26] = 1
        a[27] = 1
        a[28] = 1
        a[29] = 1
        a[30] = 1
        a[31] = 1
        a[32] = 1
        a[33] = 1
        a[34] = 1
        a[35] = 1
        a[36] = resPass
        a[37] = 2
        a[38] = 1
        a[39] = 1
        a[40] = 10000
        a[41] = 21255
        a[42] = 20082
        a[43] = 24152
        a[47] = orderSeparated
        a[48] = 10
        a[49] = 900436
        a[50] = 900421
        a[51] = 1034
        a[52] = 1
        a[53] = 1
        a[54] = 1
        a[55] = 1
        a[56] = 159856
        return a
    }

    private fun report(
        gates: GateResult,
        recallBefore: Int = 0,
        recallAfter: Int = 10,
        recallReload: Int = 10,
        recallUnrelated: Int = 0,
        orderSeparated: Int = 10,
        p95: Long = 1500,
        teachAccepted: Int = 3,
        memories: Int = 1,
        failedSteps: List<String> = emptyList(),
    ) = AutoRunReport(
        teachAccepted = teachAccepted,
        memories = memories,
        failedSteps = failedSteps,
        appId = "com.corejbh.synapse",
        versionName = "0.3.0-stage2",
        versionCode = 3,
        device = "Google Pixel 7",
        sdk = 36,
        seed = 42,
        startedAtMs = 1_766_000_000_000L,
        durationMs = 3412,
        teachSerial = 1,
        wmUsed = 0,
        ltmUsed = 1,
        recallBefore = recallBefore,
        recallAfter = recallAfter,
        recallReload = recallReload,
        recallUnrelated = recallUnrelated,
        orderSeparated = orderSeparated,
        orderPairs = 10,
        orderClass = 1,
        orderScorePpm = 743210,
        gates = gates,
        bench = AutoRunBench(
            p50Us = 1204,
            p95Us = p95,
            ramPeakMb = 74,
            thermalStart = ThermalSample(0, 31.2f, 88),
            thermalEnd = ThermalSample(0, 32.4f, 87),
            throttled = false,
        ),
        stateFileBytes = 616812,
        reservoir = ReservoirSnapshot(
            neurons = 1024,
            synapses = 16384,
            meanRatePpm = 21255,
            rhoPpm = 900436,
            eiRatioQ8 = 1034,
            arenaBytes = 159856,
            totalSteps = 372,
            stepUs = 31,
        ),
    )

    @Test
    fun mapsAllFiftySevenNativeGateFields() {
        val g = GateResult.from(gateArray())
        assertTrue(g.pass)
        assertEquals(3, g.reproRuns)
        assertEquals(2, g.reproIdentical)
        assertTrue(g.hdcPass)
        assertEquals(1, g.hdcLtmUsed)
        assertTrue(g.hdcCorruptOk)
        // Stage 2 block starts at index 36 — the indices the bridge writes.
        assertTrue(g.resPass)
        assertEquals(2, g.resReproIdentical)
        assertTrue(g.resParityOk)
        assertTrue(g.resVectorPathNeon)
        assertEquals(10000, g.resSteps)
        assertEquals(21255, g.resMeanRatePpm)
        assertEquals(10, g.resOrderSeparated)
        assertEquals(900436, g.resRhoPpm)
        assertEquals(900421, g.resRhoVerifyPpm)
        assertEquals(1034, g.resEiRatioQ8)
        assertTrue(g.resDaleOk)
        assertTrue(g.resBufferIsolationOk)
        assertTrue(g.resStage1Intact)
        assertTrue(g.resTelemetryOk)
        assertEquals(159856, g.resArenaBytes)
    }

    @Test
    fun logIsStructuredAndPasses() {
        val r = report(GateResult.from(gateArray()))
        val log = formatAutoRunLog(r)
        assertTrue(log.startsWith("SYNAPSE AUTO RUN"))
        // Version and seed are required by the brief, on their own lines.
        assertTrue(log.contains("app       com.corejbh.synapse 0.3.0-stage2 (code 3)"))
        assertTrue(log.contains("seed      42"))
        // Every step has a section, in order.
        val order = listOf("[1] TEACH + RECALL", "[2] STAGE 2 ORDER SEPARATION", "[3] NATIVE QA GATES", "[4] BENCH", "[5] RESERVOIR")
        var cursor = -1
        for (section in order) {
            val at = log.indexOf(section)
            assertTrue("$section present", at > cursor)
            cursor = at
        }
        assertTrue(log.contains("recall after     10/10"))
        assertTrue(log.contains("pairs separated  10/10"))
        assertTrue(log.contains("rho 900436 ppm (verify 900421)"))
        assertTrue(log.contains("p95 1500 µs"))
        assertTrue(log.trimEnd().endsWith("RESULT: PASS"))
        assertTrue(r.pass)
    }

    @Test
    fun aFailedRecallFlipsTheVerdict() {
        val r = report(GateResult.from(gateArray()), recallAfter = 4)
        assertFalse(r.pass)
        assertFalse(r.recallOk)
        assertTrue(formatAutoRunLog(r).trimEnd().endsWith("RESULT: FAIL"))
    }

    @Test
    fun weakOrderSeparationFlipsTheVerdict() {
        val r = report(GateResult.from(gateArray(orderSeparated = 8)), orderSeparated = 8)
        assertFalse(r.orderOk)
        assertFalse(r.pass)
    }

    @Test
    fun aFailingNativeGateFlipsTheVerdict() {
        val r = report(GateResult.from(gateArray(resPass = 0)))
        assertFalse(r.pass)
    }

    @Test
    fun slowBenchFlipsTheVerdict() {
        val r = report(GateResult.from(gateArray()), p95 = 900_000)
        assertFalse(r.benchOk)
        assertFalse(r.pass)
    }

    // ------------------------------------------------ Stage 1 recall accounting

    /**
     * A stand-in for the native engine up to 0.7.7: teaching the same text three times
     * creates serials 1, 2, 3, and a cue may come back as any of them.
     */
    private class FakeCore(
        private val trainedAnswer: (taught: List<Int>) -> Int,
        private val remembersBeforeTeaching: Int = -1,
    ) : RecallProbe {
        private val serials = ArrayList<Int>()
        private var released = 0
        private var last = -1
        val taught: List<Int> get() = serials

        override fun teach(text: String): Int {
            if (!learningOn) return -1
            val serial = ++released
            serials += serial
            last = serial
            return serial
        }

        override fun recall(text: String): Int {
            last = if (serials.isEmpty()) remembersBeforeTeaching else trainedAnswer(serials)
            return 0
        }

        override fun lastSerial(): Int = last

        var learningOn = true
    }

    private val tenCues = Fixtures.cues

    /**
     * The exact device failure: every cue ties onto slot 0, so recall answered
     * serial 1 every time. Counting against the 3rd teach's serial 3 gave 0/10 for
     * a core that was working; counting against the taught set gives 10/10.
     */
    @Test
    fun deviceTieOnTheFirstTaughtSerialIsTenOfTenNotZero() {
        val core = FakeCore(trainedAnswer = { it.first() })
        val taught = AutoRunRecall.teachFixture(core, Fixtures.TAUGHT).serials
        assertEquals(setOf(1, 2, 3), taught)
        assertEquals(10, AutoRunRecall.taughtRecalls(core, tenCues, taught))

        // What the first on-device build compared against: only the last teach.
        val oldRule = tenCues.count {
            core.recall(it)
            core.lastSerial() == taught.last()
        }
        assertEquals(0, oldRule)
    }

    /**
     * The first run of 0.9.0 on a phone: the network keeps one memory of a sentence it
     * hears three times, and the old rule called that "no memory formed (1/3)".
     */
    @Test
    fun threePresentationsInOneMemoryIsALearnedFixture() {
        val merging = object : RecallProbe {
            override fun teach(text: String) = 1
            override fun recall(text: String) = 0
            override fun lastSerial() = 1
        }
        val taught = AutoRunRecall.teachFixture(merging, Fixtures.TAUGHT)
        assertEquals(setOf(1), taught.serials)
        assertEquals(3, taught.accepted)
        assertEquals(AutoRunStep.State.DONE, teachStepState(taught.accepted, memories = 1))
        assertEquals(AutoRunStep.State.FAILED, teachStepState(2, memories = 1))
        assertEquals(AutoRunStep.State.FAILED, teachStepState(3, memories = 0))
    }

    /** A cross on any step and a PASS underneath must be impossible. */
    @Test
    fun anyFailedStepFailsTheRun() {
        val gates = GateResult.from(gateArray())
        assertFalse(report(gates, teachAccepted = 1).pass)
        for (label in listOf("1. teach", "2. recall", "3. native QA gates", "5. bench", "6. restore engine state")) {
            val r = report(gates, failedSteps = listOf(label))
            assertFalse(label, r.pass)
            val log = formatAutoRunLog(r)
            assertTrue(log.contains("failed           $label"))
            assertTrue(log.trimEnd().endsWith("RESULT: FAIL"))
        }
    }

    /** The limit the log shows is the network's, not the comparison store's. */
    @Test
    fun theLogTellsTheMemoriesFromTheYardstick() {
        val log = formatAutoRunLog(report(GateResult.from(gateArray())))
        assertTrue(log.contains("memories         1/1024"))
        assertTrue(log.contains("LTM 1/256   for comparison"))
    }

    /** On the host the same ties break the other way (serial 3): still 10/10. */
    @Test
    fun hostTieOnTheThirdTaughtSerialIsTenOfTen() {
        val core = FakeCore(trainedAnswer = { it.last() })
        val taught = AutoRunRecall.teachFixture(core, Fixtures.TAUGHT).serials
        assertEquals(10, AutoRunRecall.taughtRecalls(core, tenCues, taught))
    }

    /** A clean engine answers a cue with "nothing stored" (serial -1): 0/10 false. */
    @Test
    fun cleanEngineHasNoFalseRecallBeforeTeaching() {
        val core = FakeCore(trainedAnswer = { it.first() })
        assertEquals(0, AutoRunRecall.falseRecalls(core, tenCues))
    }

    /** A dirty engine that still answers from an old memory must not pass. */
    @Test
    fun dirtyEngineThatStillRecallsIsCountedAsAFalseRecall() {
        val core = FakeCore(trainedAnswer = { it.first() }, remembersBeforeTeaching = 4)
        assertEquals(10, AutoRunRecall.falseRecalls(core, tenCues))
        val r = report(GateResult.from(gateArray()), recallBefore = 10)
        assertFalse(r.recallOk)
        assertFalse(r.pass)
    }

    /** An unrelated cue that matches a taught memory is a false recall (want ≤1). */
    @Test
    fun unrelatedCueThatMatchesIsAFalseRecall() {
        val core = FakeCore(trainedAnswer = { it.first() })
        val taught = AutoRunRecall.teachFixture(core, Fixtures.TAUGHT).serials
        assertEquals(10, AutoRunRecall.taughtRecalls(core, AutoRunRunner.unrelatedCues, taught))
    }

    /**
     * Kaya's inconsistency: step 1 checked three counts and ignored the unrelated
     * ones, so a run with `unrelated 3/10` painted step 1 DONE while the log said
     * `RESULT: FAIL`. Both sides now read one gate.
     */
    @Test
    fun unrelatedCuesFlipStepOneToFailedAndTheVerdictToFail() {
        val r = report(GateResult.from(gateArray()), recallUnrelated = 3)
        assertFalse(r.recallOk)
        assertFalse(r.pass)
        assertEquals(AutoRunStep.State.FAILED, recallStepState(0, 10, 10, 3))
        assertTrue(formatAutoRunLog(r).trimEnd().endsWith("RESULT: FAIL"))
    }

    /** One unrelated cue is still tolerated — the gate allows ≤1, not 0. */
    @Test
    fun aSingleUnrelatedCueStillPassesStepOne() {
        val r = report(GateResult.from(gateArray()), recallUnrelated = 1)
        assertTrue(r.recallOk)
        assertTrue(r.pass)
        assertEquals(AutoRunStep.State.DONE, recallStepState(0, 10, 10, 1))
    }

    /** No combination may let the step state and the report verdict disagree. */
    @Test
    fun stepOneStateMatchesTheReportVerdictForEveryRecallCount() {
        val counts = listOf(0, 1, 2, 8, 9, 10)
        for (before in counts) {
            for (after in counts) {
                for (reload in counts) {
                    for (unrelated in counts) {
                        val r = report(
                            GateResult.from(gateArray()),
                            recallBefore = before,
                            recallAfter = after,
                            recallReload = reload,
                            recallUnrelated = unrelated,
                        )
                        val state = recallStepState(before, after, reload, unrelated)
                        val where = "before=$before after=$after reload=$reload unrelated=$unrelated"
                        assertEquals("step state agrees with recallOk at $where", r.recallOk, state == AutoRunStep.State.DONE)
                        assertEquals("recallOk and recallGate agree at $where", r.recallOk, recallGate(before, after, reload, unrelated))
                    }
                }
            }
        }
    }

    /** STDP OFF: teach refuses, so nothing can be recalled and the run must fail. */
    @Test
    fun learningOffFormsNoMemoryAndTheRunFails() {
        val core = FakeCore(trainedAnswer = { it.first() })
        core.learningOn = false
        val taught = AutoRunRecall.teachFixture(core, Fixtures.TAUGHT).serials
        assertTrue(taught.isEmpty())
        assertEquals(0, AutoRunRecall.taughtRecalls(core, tenCues, taught))
        val r = report(GateResult.from(gateArray()), recallAfter = 0)
        assertFalse(r.recallOk)
        assertFalse(r.pass)
    }

    /** The log states the direction of every recall number, so no one reads it inverted. */
    @Test
    fun logLabelsTheDirectionOfEachRecallCount() {
        val log = formatAutoRunLog(report(GateResult.from(gateArray())))
        assertTrue(log.contains("recall before    0/10   false recalls, want ≤1"))
        assertTrue(log.contains("recall after     10/10   any taught memory, want ≥9"))
        assertTrue(log.contains("recall reload    10/10   after save + reload, want ≥9"))
        assertTrue(log.contains("teach            ×3 serial #1"))
    }

    @Test
    fun orderClassIsLabelledLikeTheUi() {
        assertEquals("A→B", orderClassLabel(0))
        assertEquals("B→A", orderClassLabel(1))
        assertEquals("none", orderClassLabel(-1))
    }

    @Test
    fun backgroundLogLineCarriesTheRequiredFields() {
        val sample = ThermalSample(2, 38.4f, 64)
        val decision = ThermalGuard.decide(sample)
        val line = formatBgLearnLine(
            atMs = 1_766_000_000_000L,
            appVersion = "0.3.0-stage2(3)",
            seed = 42,
            sample = sample,
            decision = decision,
            cycleIndex = 7,
        )
        assertTrue(line.startsWith("2025-12-17T19:33:20Z"))
        assertTrue(line.contains("app=0.3.0-stage2(3)"))
        assertTrue(line.contains("seed=42"))
        assertTrue(line.contains("mode=THROTTLE"))
        assertTrue(line.contains("thermal=MODERATE"))
        assertTrue(line.contains("battTempC=38.4"))
        assertTrue(line.contains("level=64"))
        assertTrue(line.contains("rest=60000"))
        assertTrue(line.contains("cycle=7"))
    }

    @Test
    fun pauseLineCarriesTheReasonAndResumeTimestamp() {
        val sample = ThermalSample(3, 41.6f, 52)
        val decision = ThermalGuard.decide(sample)
        val pause = formatBgLearnLine(
            atMs = 1_766_000_000_000L,
            appVersion = "0.3.0-stage2(3)",
            seed = 42,
            sample = sample,
            decision = decision,
            cycleIndex = 8,
            event = "pause",
        )
        assertTrue(pause.contains("mode=PAUSE"))
        assertTrue(pause.contains("thermal=SEVERE"))
        assertTrue(pause.contains("event=pause"))
        assertTrue(pause.contains("reason=thermal SEVERE"))

        val resume = formatBgLearnLine(
            atMs = 1_766_000_060_000L,
            appVersion = "0.3.0-stage2(3)",
            seed = 42,
            sample = ThermalSample(0, 33.0f, 60),
            decision = ThermalGuard.decide(ThermalSample(0, 33.0f, 60)),
            cycleIndex = 9,
            event = "resume",
            resumedAtMs = 1_766_000_060_000L,
        )
        assertTrue(resume.contains("event=resume"))
        assertTrue(resume.contains("resumedAt=2025-12-17T19:34:20Z"))
        assertFalse(resume.contains("reason="))
    }

    @Test
    fun aTeacherDrainPauseLineCarriesTheThermalReason() {
        // v0.6.6 — at THROTTLE (38–41 °C) Wake-Sleep holds the teacher queue and
        // the service writes what held it, in the same words the Lab row uses.
        val sample = ThermalSample(2, 39.3f, 64)
        val decision = ThermalGuard.decide(sample).copy(reason = "THROTTLE")
        assertEquals(GuardMode.THROTTLE, decision.mode)
        val line = formatBgLearnLine(
            atMs = 1_766_000_000_000L,
            appVersion = "0.6.6-teacher(19)",
            seed = 42,
            sample = sample,
            decision = decision,
            cycleIndex = 3,
            event = "teacher-drain-paused",
            wakeHeld = true,
        )
        assertTrue(line.contains("mode=THROTTLE"))
        assertTrue(line.contains("battTempC=39.3"))
        assertTrue(line.contains("event=teacher-drain-paused"))
        assertTrue(line.contains("reason=THROTTLE"))
        assertTrue(line.contains("cycle=3"))
        // The resumed line closes the episode and carries no reason.
        val resumed = formatBgLearnLine(
            atMs = 1_766_000_060_000L,
            appVersion = "0.6.6-teacher(19)",
            seed = 42,
            sample = ThermalSample(0, 33.0f, 60),
            decision = ThermalGuard.decide(ThermalSample(0, 33.0f, 60)),
            cycleIndex = 9,
            event = "teacher-drain-resumed",
            wakeHeld = true,
        )
        assertTrue(resumed.contains("event=teacher-drain-resumed"))
        assertFalse(resumed.contains("reason="))
    }

    @Test
    fun isoUtcIsStableAndUtc() {
        assertEquals("1970-01-01T00:00:00Z", isoUtc(0L))
        assertEquals("2026-12-14T09:28:28Z", isoUtc(1_797_240_508_000L))
        // Leap day, so nobody discovers the calendar maths in production.
        assertEquals("2024-02-29T12:00:00Z", isoUtc(1_709_208_000_000L))
    }

    @Test
    fun temperatureFormattingIsOneDecimal() {
        assertEquals("31.4", formatTempC(31.4f))
        assertEquals("41.0", formatTempC(41.0f))
        assertEquals("-3.5", formatTempC(-3.5f))
        assertEquals("nan", formatTempC(Float.NaN))
    }
}
