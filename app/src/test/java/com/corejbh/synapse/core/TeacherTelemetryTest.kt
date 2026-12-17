package com.corejbh.synapse.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Stage B follow-up — the three measurements, on their own.
 *
 * The bridge test drives them end to end through a fake engine; this file pins
 * the arithmetic and the two properties a phone needs over weeks: the latency
 * list is bounded and the counters survive a restart.
 */
class TeacherTelemetryTest {

    private class MapKV : KVStore {
        val map = HashMap<String, String>()
        override fun getString(key: String): String? = map[key]
        override fun putString(key: String, value: String) { map[key] = value }
    }

    private fun call(
        latencyMs: Long = 100,
        rawPpm: Int = 800_000,
        calibratedPpm: Int = 800_000,
        kind: TeacherVerdictKind? = TeacherVerdictKind.CORRECT,
        malformed: Boolean = false,
        tokens: Int = 40,
        meanLogprob: Float? = -0.2f,
    ) = TeacherCallRecord(
        engine = "qwen-gguf",
        latencyMs = latencyMs,
        generatedTokens = tokens,
        meanLogprob = meanLogprob,
        rawPpm = rawPpm,
        calibratedPpm = calibratedPpm,
        kind = kind,
        malformed = malformed,
    )

    @Test
    fun percentilesAreNearestRank() {
        // 1..100 ms: p50 = 50, p95 = 95, max = 100 — the plain reading a report
        // needs, with integer math so the phone and the test agree.
        val sorted = (1L..100L).toList()
        assertEquals(50L, TeacherTelemetry.percentile(sorted, 50))
        assertEquals(95L, TeacherTelemetry.percentile(sorted, 95))
        assertEquals(7L, TeacherTelemetry.percentile(listOf(7L), 50))
        assertEquals(7L, TeacherTelemetry.percentile(listOf(7L), 95))
        assertEquals(0L, TeacherTelemetry.percentile(emptyList(), 50))
        // Four samples: p50 is the 2nd, p95 is the 4th.
        assertEquals(2L, TeacherTelemetry.percentile(listOf(1L, 2L, 3L, 4L), 50))
        assertEquals(4L, TeacherTelemetry.percentile(listOf(1L, 2L, 3L, 4L), 95))
    }

    @Test
    fun malformedRateIsOverEveryCall() {
        val t = TeacherTelemetry()
        repeat(4) { t.onCall(call()) }
        t.onCall(call(malformed = true, kind = null, rawPpm = 0, calibratedPpm = 0, meanLogprob = null))
        val s = t.summary()
        assertEquals(5, s.calls)
        assertEquals(1, s.malformed)
        assertEquals(200_000, s.malformedPpm)
        assertTrue(s.line().contains("malformed 1 (20.0%)"))
    }

    @Test
    fun theGateRateCountsOnlyAnswersThatReachedTheComparison() {
        val t = TeacherTelemetry()
        // A PASS and a CORRECT above the gate, one CORRECT below, one UNCERTAIN.
        t.onCall(call(calibratedPpm = 800_000))
        t.onCall(call(calibratedPpm = 650_000))
        t.onCall(call(calibratedPpm = 640_000, rawPpm = 800_000))
        t.onCall(call(calibratedPpm = 400_000, kind = TeacherVerdictKind.UNCERTAIN))
        val s = t.summary()
        assertEquals(3, s.gateChecked)
        assertEquals(1, s.gateQuarantined)
        assertEquals(333_333, s.gateQuarantinePpm)
    }

    @Test
    fun calibrationMeansAreOverParsedAnswersOnly() {
        val t = TeacherTelemetry()
        t.onCall(call(rawPpm = 900_000, calibratedPpm = 600_000))
        t.onCall(call(rawPpm = 700_000, calibratedPpm = 700_000))
        t.onCall(call(malformed = true, kind = null, rawPpm = 0, calibratedPpm = 0))
        val s = t.summary()
        assertEquals(800_000, s.meanRawPpm)
        assertEquals(650_000, s.meanCalibratedPpm)
    }

    @Test
    fun thermalAndMemoryAreRecordedPerBatch() {
        val t = TeacherTelemetry()
        val cool = ThermalSample(thermalStatus = 0, batteryTempC = 31.4f, batteryLevelPct = 80)
        val warm = ThermalSample(thermalStatus = 2, batteryTempC = 38.6f, batteryLevelPct = 79)
        t.onBatchStart(cool, 12 * 1024 * 1024)
        t.onBatchEnd(warm, 96 * 1024 * 1024)
        val s = t.summary()
        assertEquals(1, s.batches)
        assertEquals("NONE", s.thermalBeforeName)
        assertEquals(31.4f, s.thermalBeforeC, 0.01f)
        assertEquals("MODERATE", s.thermalAfterName)
        assertEquals(38.6f, s.thermalAfterC, 0.01f)
        assertEquals(38.6f, s.thermalMaxC, 0.01f)
        assertEquals(12L * 1024 * 1024, s.memBeforeBytes)
        assertEquals(96L * 1024 * 1024, s.memAfterBytes)
        assertTrue(s.line().contains("thermal NONE 31.4→MODERATE 38.6 °C"))
        assertTrue(s.line().contains("mem 12→96 MB"))
    }

    @Test
    fun anUnknownThermalReadingIsNotAZero() {
        val t = TeacherTelemetry()
        t.onBatchStart(ThermalSample(thermalStatus = -1, batteryTempC = Float.NaN, batteryLevelPct = 50), 0)
        t.onBatchEnd(null, 0)
        val s = t.summary()
        assertEquals("UNKNOWN", s.thermalBeforeName)  // -1 is a missing reading, not NONE
        assertTrue(s.thermalBeforeC.isNaN())
        assertTrue(s.thermalMaxC.isNaN())
        assertTrue(s.line().contains("thermal UNKNOWN nan"))
    }

    @Test
    fun latencyKeepsTheNewestSamplesOnly() {
        val t = TeacherTelemetry(capacity = 4)
        for (ms in 1L..10L) t.onCall(call(latencyMs = ms))
        val s = t.summary()
        // The window is 7..10: p50 = 8, p95 = 10.
        assertEquals(8L, s.p50Ms)
        assertEquals(10L, s.p95Ms)
        assertEquals(10L, s.maxMs)
    }

    @Test
    fun countersSurviveARestart() {
        val kv = MapKV()
        val first = TeacherTelemetry(kv)
        first.onBatchStart(ThermalSample(0, 30.5f, 90), 1024)
        first.onCall(call(latencyMs = 250, rawPpm = 900_000, calibratedPpm = 700_000))
        first.onCall(call(malformed = true, kind = null, rawPpm = 0, calibratedPpm = 0))
        first.onBatchEnd(ThermalSample(1, 33.5f, 89), 2048)
        first.onFallback()

        val second = TeacherTelemetry(kv)
        val s = second.summary()
        assertEquals(2, s.calls)
        assertEquals(1, s.malformed)
        assertEquals(1, s.gateChecked)
        assertEquals(900_000, s.meanRawPpm)
        assertEquals(700_000, s.meanCalibratedPpm)
        // Both calls record a latency (the malformed one too): p50 of [100, 250].
        assertEquals(100L, s.p50Ms)
        assertEquals(1, s.batches)
        assertEquals("NONE", s.thermalBeforeName)
        assertEquals("LIGHT", s.thermalAfterName)
        assertEquals(33.5f, s.thermalAfterC, 0.01f)
        assertEquals(1, s.fallbacks)
    }

    @Test
    fun resetForgetsEverything() {
        val kv = MapKV()
        val t = TeacherTelemetry(kv)
        t.onBatchStart(ThermalSample(0, 30f, 90), 1024)
        t.onCall(call())
        t.reset()
        val s = t.summary()
        assertEquals(0, s.calls)
        assertEquals(0, s.batches)
        assertEquals(0L, s.p50Ms)
        assertEquals("no teacher calls yet", s.line())
        // …and the reset is what a restart reads.
        assertEquals(0, TeacherTelemetry(kv).summary().calls)
    }

    @Test
    fun theReportCarriesTheDenominators() {
        val t = TeacherTelemetry()
        repeat(3) { t.onCall(call(calibratedPpm = 700_000)) }
        t.onCall(call(calibratedPpm = 600_000, rawPpm = 900_000))
        t.onCall(call(malformed = true, kind = null, rawPpm = 0, calibratedPpm = 0))
        val report = t.report()
        assertTrue(report.contains("calls=5"))
        assertTrue(report.contains("malformed=1/5"))
        assertTrue(report.contains("gate=1/4"))
        assertTrue(report.contains("raw=0.83"))
        assertTrue(report.contains("calibrated=0.68"))
        assertTrue(report.contains("p50="))
        assertTrue(report.contains("fallbacks=0"))
    }

    @Test
    fun anEmptyStoreSaysSoInsteadOfPrintingZeros() {
        assertEquals("no teacher calls yet", TeacherTelemetry().line())
    }
}
