package com.corejbh.synapse.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The thermal / battery guard and its NORMAL → THROTTLE → PAUSE → RESUME state
 * machine. Pure Kotlin, so this runs on the JVM with no phone attached.
 */
class ThermalGuardTest {

    private fun sample(status: Int, tempC: Float, level: Int) =
        ThermalSample(thermalStatus = status, batteryTempC = tempC, batteryLevelPct = level)

    @Test
    fun coolPhoneRunsTheNormalDutyCycle() {
        val d = ThermalGuard.decide(sample(0, 31.4f, 88))
        assertEquals(GuardMode.NORMAL, d.mode)
        assertEquals(100L, d.runMs)
        // Battery-friendly cadence: 100 ms run / 1000 ms rest (was 100 / 200,
        // which woke the CPU 3.3 times a second continuously).
        assertEquals(1000L, d.restMs)
        assertEquals("NONE", sample(0, 31.4f, 88).thermalName)
    }

    @Test
    fun normalDutyCycleStaysUnderTenPercent() {
        val d = ThermalGuard.decide(sample(0, 31.4f, 88))
        val duty = d.runMs.toDouble() / (d.runMs + d.restMs).toDouble()
        assertTrue("NORMAL duty $duty must stay battery friendly (< 0.10)", duty < 0.10)
        assertTrue("NORMAL must sleep at least a second between bursts", d.restMs >= 1000L)
    }

    @Test
    fun lightThermalStatusIsStillNormal() {
        val d = ThermalGuard.decide(sample(1, 36.9f, 70))
        assertEquals(GuardMode.NORMAL, d.mode)
    }

    @Test
    fun moderateThermalStatusThrottles() {
        val d = ThermalGuard.decide(sample(2, 38.4f, 64))
        assertEquals(GuardMode.THROTTLE, d.mode)
        assertEquals(20L, d.runMs)
        assertEquals(800L, d.restMs)
    }

    @Test
    fun temperatureAloneCanThrottle() {
        // Status still LIGHT but the battery is already 38.6 °C.
        val d = ThermalGuard.decide(sample(1, 38.6f, 64))
        assertEquals(GuardMode.THROTTLE, d.mode)
    }

    @Test
    fun severeThermalStatusPauses() {
        val d = ThermalGuard.decide(sample(3, 39.0f, 60))
        assertEquals(GuardMode.PAUSE, d.mode)
        assertTrue(d.reason.contains("SEVERE"))
        assertEquals(0L, d.runMs)
        assertEquals(0L, d.restMs)
    }

    @Test
    fun fortyOneDegreesPausesEvenWhenStatusIsUnknown() {
        val d = ThermalGuard.decide(sample(-1, 41.0f, 60))
        assertEquals(GuardMode.PAUSE, d.mode)
        assertEquals("UNKNOWN", sample(-1, 41.0f, 60).thermalName)
    }

    @Test
    fun lowBatteryPausesRegardlessOfTemperature() {
        val d = ThermalGuard.decide(sample(0, 30.0f, 19))
        assertEquals(GuardMode.PAUSE, d.mode)
        assertTrue(d.reason.contains("battery 19%"))
    }

    @Test
    fun twentyPercentBatteryIsStillAllowed() {
        val d = ThermalGuard.decide(sample(0, 30.0f, 20))
        assertEquals(GuardMode.NORMAL, d.mode)
    }

    @Test
    fun stateMachineWalksNormalThrottlePauseResume() {
        var now = 1_000L
        val m = GuardStateMachine { now }

        assertEquals(GuardMode.NORMAL, m.update(sample(0, 31.0f, 90)).mode)
        assertEquals(0, m.transitions)

        // Warms up: THROTTLE, no pause recorded.
        assertEquals(GuardMode.THROTTLE, m.update(sample(2, 38.5f, 90)).mode)
        assertEquals(1, m.transitions)
        assertEquals("", m.pauseReason)

        // Gets hot: PAUSE, with a reason and a timestamp.
        now = 5_000L
        assertEquals(GuardMode.PAUSE, m.update(sample(3, 41.5f, 90)).mode)
        assertEquals(2, m.transitions)
        assertEquals(5_000L, m.pausedAtMs)
        assertTrue(m.pauseReason.contains("SEVERE"))

        // Cools back down: RESUME records when, and clears the reason.
        now = 12_000L
        assertEquals(GuardMode.NORMAL, m.update(sample(0, 33.0f, 90)).mode)
        assertEquals(3, m.transitions)
        assertEquals(12_000L, m.resumedAtMs)
        assertEquals("", m.pauseReason)
        assertEquals(100L, m.last.runMs)
    }

    @Test
    fun pauseIsStickyWhileTheReasonPersists() {
        val m = GuardStateMachine { 1L }
        m.update(sample(3, 42.0f, 80))
        val transitions = m.transitions
        repeat(5) { m.update(sample(4, 43.0f, 80)) }
        assertEquals(transitions, m.transitions) // no flapping
        assertEquals(GuardMode.PAUSE, m.mode)
    }

    @Test
    fun batteryPauseResumesWhenCharged() {
        var now = 100L
        val m = GuardStateMachine { now }
        m.update(sample(1, 35.0f, 18))
        assertEquals(GuardMode.PAUSE, m.mode)
        now = 900L
        m.update(sample(1, 35.0f, 45))
        assertEquals(GuardMode.NORMAL, m.mode)
        assertEquals(900L, m.resumedAtMs)
    }
}
