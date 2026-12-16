package com.corejbh.synapse.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The OFF -> ON `stopSelf` race Kaya reported.
 *
 * Sequence: ON (startId 1) → user pauses OFF (startId 2, slow checkpoint on
 * Dispatchers.IO) → user flips ON again (startId 3). The old OFF's cleanup must
 * not remove the new card and must not call `stopSelf` for the new session.
 * `BgSessionGate` is the pure-Kotlin guard `BgLearningService` uses.
 */
class BgSessionGateTest {

    @Test
    fun aSingleSessionCanClaimItsStopOnce() {
        val gate = BgSessionGate()
        val s = gate.begin(1)
        assertTrue(gate.isCurrent(s))
        assertTrue(gate.claimStop(s))
        assertFalse("a session must not stop the service twice", gate.claimStop(s))
    }

    @Test
    fun offThenOnMakesTheOldOffExitStale() {
        val gate = BgSessionGate()
        // ON
        val on = gate.begin(1)
        assertTrue(gate.isCurrent(on))

        // OFF (Pause button / Lab toggle)
        val off = gate.begin(2)
        assertTrue(gate.isCurrent(off))
        assertFalse("the ON session is no longer current", gate.isCurrent(on))

        // User flips ON again before the OFF checkpoint finishes
        val onAgain = gate.begin(3)
        assertTrue(gate.isCurrent(onAgain))

        // Stale OFF cleanup: must not sweep the card, must not stop the service.
        assertFalse(gate.claimStop(off))
        assertFalse(gate.isCurrent(off))

        // The new ON session still owns its stop.
        assertTrue(gate.isCurrent(onAgain))
        assertTrue(gate.claimStop(onAgain))
    }

    @Test
    fun aStartIdMismatchIsNeverCurrent() {
        val gate = BgSessionGate()
        val s = gate.begin(5)
        val wrong = BgSession(s.generation, 4)
        assertFalse(gate.isCurrent(wrong))
        assertFalse(gate.claimStop(wrong))
    }

    @Test
    fun anOlderGenerationWithTheSameStartIdIsStale() {
        // startId normally increases, but the generation must be enough on its own.
        val gate = BgSessionGate()
        val first = gate.begin(7)
        val second = gate.begin(7)
        assertNotEquals(first, second)
        assertFalse(gate.isCurrent(first))
        assertFalse(gate.claimStop(first))
        assertTrue(gate.claimStop(second))
    }

    @Test
    fun timeoutAfterANewerOnCannotStopTheNewSession() {
        val gate = BgSessionGate()
        val firstOn = gate.begin(1)
        // The OS signals a timeout for startId 1 while a newer session (2) runs.
        val newerOn = gate.begin(2)
        assertFalse(gate.claimStop(firstOn))
        assertTrue(gate.isCurrent(newerOn))
        assertTrue(gate.claimStop(newerOn))
    }

    @Test
    fun controllerPauseThenStartGoesBackToLearning() {
        // Same event order the service receives: START -> PAUSE -> START.
        val c = BgLearningController(switchOn = false)
        val on = c.apply(BgCommand.START)
        assertTrue(on.card == BgCard.IDLE && !on.stopService)
        val off = c.apply(BgCommand.PAUSE)
        assertTrue(off.card == BgCard.NONE && off.stopService)
        val again = c.apply(BgCommand.START)
        assertTrue(again.card == BgCard.IDLE && !again.stopService)
        assertTrue(c.userEnabled)
    }
}
