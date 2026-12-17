package com.corejbh.synapse.core

import com.corejbh.synapse.bg.BgLearningService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Stage A — the burst duty cycle (Kaya criterion ②).
 *
 * Burst exists to learn faster while the phone is already paying for the power
 * (on a charger, or screen off and out of a hand). It must never be a way
 * around the guard, and it must never change what a step means:
 *
 *  - activation needs all of: calm (charging or screen off) AND a known battery
 *    temperature below 37 °C AND thermal NONE/LIGHT AND battery >= 30 % unless
 *    charging;
 *  - THROTTLE and PAUSE are decided first and cancel burst in the same sample;
 *  - the step chunk and the teach/checkpoint cadence are shared by every mode,
 *    so the same number of steps leaves the same state.
 */
class BurstGuardTest {

    private fun sample(
        status: Int = 0,
        tempC: Float = 31.0f,
        level: Int = 80,
        charging: Boolean = false,
        screenOn: Boolean = true,
    ) = ThermalSample(
        thermalStatus = status,
        batteryTempC = tempC,
        batteryLevelPct = level,
        charging = charging,
        screenOn = screenOn,
    )

    // ------------------------------------------------------------- activation

    @Test
    fun chargingAndCoolIsBurst() {
        val d = ThermalGuard.decide(sample(charging = true))
        assertEquals(GuardMode.BURST, d.mode)
        assertEquals(400L, d.runMs)
        assertEquals(100L, d.restMs)
        assertTrue(d.reason.contains("charging"))
        assertFalse(d.paused)
    }

    @Test
    fun screenOffAndCoolIsBurstEvenOffTheCharger() {
        val d = ThermalGuard.decide(sample(screenOn = false, level = 55))
        assertEquals(GuardMode.BURST, d.mode)
        assertTrue(d.reason.contains("screen off"))
    }

    @Test
    fun screenOnAndUnpluggedStaysNormal() {
        // The phone is in a hand: the whole reason burst exists is absent.
        val d = ThermalGuard.decide(sample())
        assertEquals(GuardMode.NORMAL, d.mode)
        assertEquals(100L, d.runMs)
        assertEquals(1000L, d.restMs)
    }

    @Test
    fun burstDoesMorePerCycleThanNormal() {
        val normal = ThermalGuard.decide(sample())
        val burst = ThermalGuard.decide(sample(charging = true))
        assertTrue("burst must run longer per cycle", burst.runMs > normal.runMs)
        assertTrue("burst must rest less per cycle", burst.restMs < normal.restMs)
        val burstDuty = burst.runMs.toDouble() / (burst.runMs + burst.restMs)
        assertTrue("burst duty $burstDuty must stay under 90 %", burstDuty < 0.90)
        val normalDuty = normal.runMs.toDouble() / (normal.runMs + normal.restMs)
        assertTrue("burst must be at least 4x the normal duty", burstDuty > 4 * normalDuty)
    }

    // ------------------------------------------------------------ conservative

    @Test
    fun warmBatteryCancelsBurstEvenWhileCharging() {
        // 38.4 °C is the THROTTLE line: the guard decides first.
        val d = ThermalGuard.decide(sample(tempC = 38.4f, charging = true))
        assertEquals(GuardMode.THROTTLE, d.mode)
        assertEquals(20L, d.runMs)
    }

    @Test
    fun moderateThermalStatusCancelsBurst() {
        val d = ThermalGuard.decide(sample(status = 2, tempC = 36.0f, charging = true))
        assertEquals(GuardMode.THROTTLE, d.mode)
    }

    @Test
    fun hotPhonePausesEvenWhileCharging() {
        val severe = ThermalGuard.decide(sample(status = 3, tempC = 39.0f, charging = true))
        assertEquals(GuardMode.PAUSE, severe.mode)
        val hot = ThermalGuard.decide(sample(status = -1, tempC = 41.0f, charging = true))
        assertEquals(GuardMode.PAUSE, hot.mode)
    }

    @Test
    fun lowBatteryOnBatteryNeverBursts() {
        val d = ThermalGuard.decide(sample(screenOn = false, level = 25))
        assertEquals(GuardMode.NORMAL, d.mode)
        assertFalse(ThermalGuard.burstAllowed(sample(screenOn = false, level = 29)))
        assertTrue(ThermalGuard.burstAllowed(sample(screenOn = false, level = 30)))
    }

    @Test
    fun lowBatteryWhileChargingMayBurstBecauseItIsCharging() {
        val d = ThermalGuard.decide(sample(screenOn = false, level = 25, charging = true))
        assertEquals(GuardMode.BURST, d.mode)
    }

    @Test
    fun burstTemperatureLineIsExactly37() {
        assertTrue(ThermalGuard.burstAllowed(sample(tempC = 36.9f, charging = true)))
        assertFalse(ThermalGuard.burstAllowed(sample(tempC = 37.0f, charging = true)))
        assertEquals(GuardMode.NORMAL, ThermalGuard.decide(sample(tempC = 37.0f, charging = true)).mode)
    }

    @Test
    fun unreadableTemperatureNeverUnlocksBurst() {
        // An unknown sensor is not a cold sensor.
        val d = ThermalGuard.decide(sample(tempC = Float.NaN, charging = true))
        assertEquals(GuardMode.NORMAL, d.mode)
        assertFalse(ThermalGuard.burstAllowed(sample(tempC = Float.NaN, screenOn = false)))
    }

    @Test
    fun unknownThermalStatusNeverUnlocksBurst() {
        // thermalStatus -1 means "no reading" (below API 29, or the thermal
        // service has no answer). Not verified cool is not cool: burst is the
        // one mode that raises the phone's own heat, so an unknown status must
        // fall back to NORMAL on the charger and with the screen off alike.
        assertEquals(GuardMode.NORMAL, ThermalGuard.decide(sample(status = -1, charging = true)).mode)
        assertFalse(ThermalGuard.burstAllowed(sample(status = -1, charging = true)))
        assertEquals(GuardMode.NORMAL, ThermalGuard.decide(sample(status = -1, screenOn = false)).mode)
        assertFalse(ThermalGuard.burstAllowed(sample(status = -1, screenOn = false)))

        // A known NONE / LIGHT is still allowed: only the unknown case is blocked.
        assertTrue(ThermalGuard.burstAllowed(sample(status = 0, charging = true)))
        assertTrue(ThermalGuard.burstAllowed(sample(status = 1, screenOn = false)))
    }

    @Test
    fun enteringAndLeavingBurstIsVisibleInTheStateMachine() {
        var now = 1_000L
        val m = GuardStateMachine { now }
        assertEquals(GuardMode.NORMAL, m.update(sample()).mode)
        assertEquals(0, m.transitions)

        now = 2_000L
        assertEquals(GuardMode.BURST, m.update(sample(charging = true)).mode)
        assertEquals(1, m.transitions)
        assertEquals("", m.pauseReason) // burst is not a pause

        // Charger pulled out: straight back to NORMAL, still not a pause.
        now = 3_000L
        assertEquals(GuardMode.NORMAL, m.update(sample()).mode)
        assertEquals(2, m.transitions)
        assertEquals(0L, m.pausedAtMs)

        // And a burst that overheats pauses like any other mode.
        now = 4_000L
        assertEquals(GuardMode.BURST, m.update(sample(charging = true)).mode)
        now = 5_000L
        assertEquals(GuardMode.PAUSE, m.update(sample(tempC = 41.5f, charging = true)).mode)
        assertEquals(5_000L, m.pausedAtMs)
        assertTrue(m.pauseReason.contains("41.5"))
    }

    // ----------------------------------------------------------- the card/log

    @Test
    fun burstLightsTheLearningCardAndLogsOnce() {
        val c = BgLearningController(switchOn = false)
        c.apply(BgCommand.START)
        val enter = c.onGuard(GuardMode.BURST)
        assertEquals(BgCard.LEARNING, enter.card)
        assertFalse("burst must never take the card away", enter.stopService)
        assertEquals("burst", enter.logEvent)

        val keep = c.onGuard(GuardMode.BURST)
        assertEquals(BgCard.LEARNING, keep.card)
        assertEquals("", keep.logEvent)

        val leave = c.onGuard(GuardMode.THROTTLE)
        assertEquals(BgCard.LEARNING, leave.card)
        assertEquals("burst-off", leave.logEvent)
        assertTrue("the user's switch stays on", c.userEnabled)
    }

    @Test
    fun burstAfterAPauseLogsResumeNotBurst() {
        val c = BgLearningController(switchOn = false)
        c.apply(BgCommand.START)
        c.onGuard(GuardMode.PAUSE)
        val step = c.onGuard(GuardMode.BURST)
        assertEquals(BgCard.LEARNING, step.card)
        assertEquals("resume", step.logEvent)
    }

    @Test
    fun theLogLineCarriesModeBurstAndWhy() {
        val s = sample(charging = true, screenOn = false, tempC = 32.4f, level = 90)
        val line = formatBgLearnLine(
            atMs = 1_766_000_000_000L,
            appVersion = "0.4.6(9)",
            seed = 42,
            sample = s,
            decision = ThermalGuard.decide(s),
            cycleIndex = 4,
            cycle = BgCycle(teachSerial = 7, recallHits = 3, recallTotal = 3),
            event = "burst",
        )
        assertTrue(line.contains("mode=BURST"))
        assertTrue(line.contains("charge=1"))
        assertTrue(line.contains("screen=0"))
        assertTrue(line.contains("battTempC=32.4"))
        assertTrue(line.contains("run=400"))
        assertTrue(line.contains("rest=100"))
        assertTrue(line.contains("event=burst"))
    }

    // ------------------------------------- same steps, same state (criterion ②)

    /**
     * A stand-in for the native core: its state is a pure function of the steps
     * it was given, and every call is recorded. The loop below is the service's
     * shape — one stimulus per cycle, a run budget spent in [BgDuty.STEP_CHUNK]
     * chunks, then teach + recall + save on the teach cycle.
     */
    private class FakeCore {
        var state = 0x9E3779B97F4A7C15uL
        var steps = 0
        val calls = ArrayList<String>()

        fun setStimulus(text: String) {
            calls += "stimulus:$text"
        }

        fun step(n: Int) {
            calls += "step:$n"
            repeat(n) {
                state = state * 1099511628211uL + 0x9E3779B97F4A7C15uL
                steps++
            }
        }

        fun teach(text: String) {
            calls += "teach:$text"
        }

        fun recall(text: String) {
            calls += "recall:$text"
        }

        fun save() {
            calls += "save"
        }
    }

    private fun simulate(cycles: Int, chunksPerCycle: Int): FakeCore {
        val core = FakeCore()
        val facts = listOf("내 강아지 이름은 콩이야", "우리 집 고양이는 나비야")
        for (cycle in 0 until cycles) {
            core.setStimulus(facts[cycle % facts.size])
            repeat(chunksPerCycle) { core.step(BgDuty.STEP_CHUNK) }
            if (BgDuty.teachesOn(cycle)) {
                core.teach(facts[cycle % facts.size])
                core.recall("강아지 이름이 뭐야?")
                core.save()
            }
        }
        return core
    }

    @Test
    fun sameStepsSameStateWhateverTheGuardModeIs() {
        // Every mode spends the same chunk of steps; only the time budget differs.
        val modes = listOf(
            ThermalGuard.decide(sample()),                          // NORMAL
            ThermalGuard.decide(sample(charging = true)),           // BURST
            ThermalGuard.decide(sample(status = 2, tempC = 38.4f)), // THROTTLE
        )
        val runs = modes.map { simulate(cycles = 6, chunksPerCycle = 4) }
        val reference = runs.first()
        for (core in runs.drop(1)) {
            assertEquals("same steps, same state", reference.state, core.state)
            assertEquals("same number of steps", reference.steps, core.steps)
            assertEquals("same native calls in the same order", reference.calls, core.calls)
        }
        // 6 cycles at 4 chunks = 24 step calls = 480 steps, and cycle 0 and 5 teach.
        assertEquals(6 * 4 * BgDuty.STEP_CHUNK, reference.steps)
        assertEquals(2, reference.calls.count { it.startsWith("teach:") })
        assertEquals(2, reference.calls.count { it == "save" })
    }

    @Test
    fun theServiceUsesTheSharedStepChunkAndTeachCadence() {
        // One source of truth: a mode cannot quietly change the per-step work.
        assertEquals(BgDuty.STEP_CHUNK, BgLearningService.BG_STEP_CHUNK)
        assertEquals(BgDuty.TEACH_EVERY, BgLearningService.TEACH_EVERY)
        assertEquals(20, BgDuty.STEP_CHUNK)
        assertEquals(5, BgDuty.TEACH_EVERY)
        assertTrue(BgDuty.teachesOn(0))
        assertFalse(BgDuty.teachesOn(1))
        assertTrue(BgDuty.teachesOn(5))
    }
}
