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
        recallAfter: Int = 10,
        orderSeparated: Int = 10,
        p95: Long = 1500,
    ) = AutoRunReport(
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
        recallBefore = 0,
        recallAfter = recallAfter,
        recallReload = 10,
        recallUnrelated = 0,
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
            cycle = BgCycle(teachSerial = 3, recallHits = 2, recallTotal = 3),
        )
        assertTrue(line.startsWith("2025-12-17T19:33:20Z"))
        assertTrue(line.contains("app=0.3.0-stage2(3)"))
        assertTrue(line.contains("seed=42"))
        assertTrue(line.contains("mode=THROTTLE"))
        assertTrue(line.contains("thermal=MODERATE"))
        assertTrue(line.contains("battTempC=38.4"))
        assertTrue(line.contains("level=64"))
        assertTrue(line.contains("run=20"))
        assertTrue(line.contains("rest=800"))
        assertTrue(line.contains("cycle=7"))
        assertTrue(line.contains("teach=#3"))
        assertTrue(line.contains("recall=2/3"))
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
            cycle = null,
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
            cycle = null,
            event = "resume",
            resumedAtMs = 1_766_000_060_000L,
        )
        assertTrue(resume.contains("event=resume"))
        assertTrue(resume.contains("resumedAt=2025-12-17T19:34:20Z"))
        assertFalse(resume.contains("reason="))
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
