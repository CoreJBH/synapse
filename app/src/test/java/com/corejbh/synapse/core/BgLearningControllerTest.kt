package com.corejbh.synapse.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Who is allowed to show the background-learning card, and who may take it away.
 *
 * JBH's complaint (`v0.4.3-sync`): pausing left a "Cooldown · paused by you" card
 * in the shade, and the service kept running underneath it. These tests pin the
 * contract `BgLearningService` obeys: a user pause means **no card at all** and
 * `stopService` in the same step, while the thermal / battery guard may cool the
 * loop down but never take the card away and never resume on its own once the
 * user has paused.
 */
class BgLearningControllerTest {

    private fun on(): BgLearningController =
        BgLearningController(switchOn = false).apply { apply(BgCommand.START) }

    @Test
    fun turningTheSwitchOnShowsIdleAndKeepsTheService() {
        val c = BgLearningController(switchOn = false)
        val step = c.apply(BgCommand.START)
        assertEquals(BgCard.IDLE, step.card)
        assertFalse(step.stopService)
        assertTrue(c.userEnabled)
    }

    @Test
    fun theCardPauseButtonRemovesTheCardAndStopsTheService() {
        val c = on()
        val step = c.apply(BgCommand.PAUSE)
        assertEquals(BgCard.NONE, step.card)
        assertTrue("a pause must stop the service, not leave it running", step.stopService)
        assertEquals("pause", step.logEvent)
        assertFalse("the switch must be persisted off", c.userEnabled)
    }

    @Test
    fun theLabToggleOffBehavesExactlyLikeTheCardButton() {
        val viaCard = on().apply(BgCommand.PAUSE)
        val viaToggle = on().apply(BgCommand.STOP)
        assertEquals(viaCard, viaToggle)
    }

    @Test
    fun theGuardPauseKeepsTheCardSoItCanResumeByItself() {
        val c = on()
        val step = c.onGuard(GuardMode.PAUSE)
        assertEquals(BgCard.COOLDOWN, step.card)
        assertFalse("the guard pause is automatic and must not stop the service", step.stopService)
        assertEquals("pause", step.logEvent)
        assertTrue("the user's switch stays on", c.userEnabled)

        // Still paused a minute later: the card stays, the log line does not repeat.
        val again = c.onGuard(GuardMode.PAUSE)
        assertEquals(BgCard.COOLDOWN, again.card)
        assertEquals("", again.logEvent)
    }

    @Test
    fun theGuardResumeGoesBackToLearning() {
        val c = on()
        c.onGuard(GuardMode.PAUSE)
        val step = c.onGuard(GuardMode.NORMAL)
        assertEquals(BgCard.LEARNING, step.card)
        assertFalse(step.stopService)
        assertEquals("resume", step.logEvent)
    }

    @Test
    fun learningAndThrottledCyclesBothLightTheCardWithoutLogNoise() {
        val c = on()
        assertEquals(BgCard.LEARNING, c.onGuard(GuardMode.NORMAL).card)
        val throttled = c.onGuard(GuardMode.THROTTLE)
        assertEquals(BgCard.LEARNING, throttled.card)
        assertEquals("", throttled.logEvent)
    }

    @Test
    fun pausingWhileTheGuardIsCoolingDownAlsoClearsTheCard() {
        // The reported bug: Cooldown on screen, then Pause -> Cooldown shows
        // "paused by you" forever. It must disappear instead.
        val c = on()
        c.onGuard(GuardMode.PAUSE)
        val step = c.apply(BgCommand.PAUSE)
        assertEquals(BgCard.NONE, step.card)
        assertTrue(step.stopService)
        assertFalse(c.userEnabled)
    }

    @Test
    fun aPausedServiceNeverComesBackAsACard() {
        val c = on()
        c.apply(BgCommand.PAUSE)
        // No guard sample, cold or hot, may draw a card again.
        assertEquals(BgCard.NONE, c.onGuard(GuardMode.NORMAL).card)
        assertEquals(BgCard.NONE, c.onGuard(GuardMode.PAUSE).card)
        assertEquals(BgCard.NONE, c.apply(BgCommand.PAUSE).card)
    }

    @Test
    fun aStickyRestartContinuesOnlyWhileTheSwitchIsOn() {
        val running = BgLearningController(switchOn = true)
        val restart = running.apply(BgCommand.SYSTEM_RESTART)
        assertEquals(BgCard.IDLE, restart.card)
        assertFalse(restart.stopService)

        val paused = BgLearningController(switchOn = false)
        val dead = paused.apply(BgCommand.SYSTEM_RESTART)
        assertEquals(BgCard.NONE, dead.card)
        assertTrue("a restart after a user pause must not resurrect the card", dead.stopService)
    }

    @Test
    fun aStickyRestartAfterPauseStaysDead() {
        val c = on()
        c.apply(BgCommand.PAUSE)
        val step = c.apply(BgCommand.SYSTEM_RESTART)
        assertEquals(BgCard.NONE, step.card)
        assertTrue(step.stopService)
    }

    @Test
    fun aCardIsNeverHiddenWithoutStoppingTheService() {
        // Every reachable transition, walked in order: NONE <=> stopService.
        val commands = BgCommand.values().toList()
        val modes = GuardMode.values().toList()
        val c = BgLearningController(switchOn = true)
        for (cmd in commands) {
            val step = c.apply(cmd)
            assertEquals("command $cmd", step.card == BgCard.NONE, step.stopService)
            for (mode in modes) {
                val guard = BgLearningController(switchOn = true)
                guard.apply(BgCommand.START)
                guard.apply(cmd)
                val s = guard.onGuard(mode)
                assertEquals("command $cmd, guard $mode", s.card == BgCard.NONE, s.stopService)
            }
        }
    }
}
