package com.corejbh.synapse.core

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * v0.6.2 — JBH's first on-device finding, as a number-bearing record.
 *
 * The report was "모델 준비 완료, 백그라운드 ON, 알림 카드 표시 중인데 실행 중만 뜨고
 * 안 돌아감. 대기 0, 추론 시간 0." A card that says "Learning" is the guard's
 * decision; [BgProgress.cycles] is the only thing that can say a cycle *ran*.
 * These tests pin that the counter moves only on a finished cycle, that the same
 * numbers are formatted into the card's detail and Lab's line, and that a cycle
 * that threw is visible instead of silent.
 */
class BgProgressTest {

    @Before
    fun setUp() = BgProgressBoard.reset()

    @After
    fun tearDown() = BgProgressBoard.reset()

    // ------------------------------------------------------------- the counter

    @Test
    fun aLoopThatHasNotCycledSaysZeroInsteadOfLookingAlive() {
        BgProgressBoard.onStart()
        val s = BgProgressBoard.state.value
        assertTrue("the loop is up", s.learning)
        assertEquals("no cycle has finished", 0, s.cycles)
        assertEquals("never ran", 0L, s.lastCycleAtMs)
        assertTrue(s.neverRan)
    }

    @Test
    fun eachFinishedCycleMovesTheCounterAndItsTime() {
        BgProgressBoard.onStart()
        BgProgressBoard.onCycle(GuardMode.NORMAL, 100, 1000, atMs = 1_000)
        BgProgressBoard.onCycle(GuardMode.NORMAL, 100, 1000, atMs = 2_000)
        BgProgressBoard.onCycle(GuardMode.BURST, 400, 100, atMs = 3_000)

        val s = BgProgressBoard.state.value
        assertEquals(3, s.cycles)
        assertEquals("the last cycle's wall clock", 3_000L, s.lastCycleAtMs)
        assertEquals("the last duty cycle it ran under", GuardMode.BURST, s.mode)
        assertEquals(400L, s.runMs)
        assertEquals(100L, s.restMs)
        assertFalse(s.neverRan)
    }

    @Test
    fun stoppingKeepsTheCountsSoTheNumberSurvivesTheLoop() {
        BgProgressBoard.onStart()
        repeat(7) { BgProgressBoard.onCycle(GuardMode.NORMAL, 100, 1000, atMs = 7_000) }
        BgProgressBoard.onStop()

        val s = BgProgressBoard.state.value
        assertFalse("the loop is gone", s.learning)
        assertEquals("what it did stays readable", 7, s.cycles)
        assertEquals(7_000L, s.lastCycleAtMs)
    }

    @Test
    fun aRestartedLoopContinuesTheCountInsteadOfStartingOver() {
        // The system may restart the sticky service mid-day; its own `cycleIndex`
        // starts at 0 again, and a card that fell from #42 to #1 would read like
        // the work had been lost. The count lives in this board, so it only rises.
        BgProgressBoard.onStart()
        repeat(42) { BgProgressBoard.onCycle(GuardMode.NORMAL, 100, 1000) }
        BgProgressBoard.onStop()

        BgProgressBoard.onStart()
        BgProgressBoard.onCycle(GuardMode.NORMAL, 100, 1000)

        assertEquals(43, BgProgressBoard.state.value.cycles)
    }

    @Test
    fun aFailingCycleIsRecordedNotThrownAway() {
        BgProgressBoard.onStart()
        BgProgressBoard.onError("UnsatisfiedLinkError: nativeStep")
        BgProgressBoard.onError("checkpoint write failed")

        val s = BgProgressBoard.state.value
        assertEquals(2, s.errors)
        assertEquals("the newest reason is the one shown", "checkpoint write failed", s.lastError)
        assertEquals("a failure is not a cycle", 0, s.cycles)
    }

    @Test
    fun aWakeLockFailureIsCountedApartFromACycleFailure() {
        // v0.6.4 — the cycle can finish its work while the CPU is allowed to sleep
        // through the next one. That is its own finding, with its own number, so a
        // device check can tell "the lock failed" from "the work failed".
        BgProgressBoard.onStart()
        BgProgressBoard.onWakeError("SecurityException: no WAKE_LOCK permission")
        BgProgressBoard.onWakeError("IllegalStateException: lock not held")

        val s = BgProgressBoard.state.value
        assertEquals(2, s.wakeErrors)
        assertEquals("the newest reason is the one shown", "IllegalStateException: lock not held", s.lastWakeError)
        assertEquals("a cycle still ran", 0, s.cycles)
        assertEquals("and it is not a cycle failure", 0, s.errors)
    }

    // ------------------------------------------------------- one duty format

    @Test
    fun theCardDetailIsRunRestAndTheCycleNumber() {
        // Exactly the words JBH asked to see on the card: `run 100 ms · rest
        // 1000 ms · #N`.
        assertEquals(
            "run 100 ms · rest 1000 ms · #7",
            BgProgress.duty(GuardMode.NORMAL, 100, 1000, 7),
        )
        assertEquals(
            "run 20 ms · rest 800 ms · #41",
            BgProgress.duty(GuardMode.THROTTLE, 20, 800, 41),
        )
    }

    @Test
    fun burstNamesItselfOnTheCard() {
        assertEquals(
            "burst · run 400 ms · rest 100 ms · #3",
            BgProgress.duty(GuardMode.BURST, 400, 100, 3),
        )
    }

    @Test
    fun theInstanceAndTheStaticFormatsCannotDisagree() {
        // The card builds its detail from BgProgress.duty(...) and Lab prints
        // `progress.duty()`; one state object must give one string.
        BgProgressBoard.onStart()
        repeat(12) { BgProgressBoard.onCycle(GuardMode.BURST, 400, 100, atMs = 1) }
        val s = BgProgressBoard.state.value
        assertEquals(
            BgProgress.duty(GuardMode.BURST, 400, 100, 12),
            s.duty(),
        )
        assertEquals("burst · run 400 ms · rest 100 ms · #12", s.duty())
    }

    @Test
    fun resetClearsEverything() {
        BgProgressBoard.onStart()
        repeat(5) { BgProgressBoard.onCycle(GuardMode.NORMAL, 100, 1000) }
        BgProgressBoard.onError("boom")
        BgProgressBoard.onDrainPaused("THROTTLE")
        BgProgressBoard.reset()
        assertEquals(BgProgress(), BgProgressBoard.state.value)
    }

    // ------------------------------------------ v0.6.6 decision shown immediately

    @Test
    fun aGuardDecisionIsShownBeforeTheFirstCycleFinishes() {
        // The device report showed `#0 · run 0 ms · rest 0 ms` all day because the
        // duty cycle was only written when a cycle finished — and the first one
        // was waiting on a 96 s teacher drain. The guard's decision is published
        // as soon as it is made; the cycle count still moves only on a finished
        // cycle (a fact about completed work).
        BgProgressBoard.onStart()
        BgProgressBoard.onDecision(GuardMode.THROTTLE, 20, 800)

        val s = BgProgressBoard.state.value
        assertEquals("no cycle has finished yet", 0, s.cycles)
        assertEquals(GuardMode.THROTTLE, s.mode)
        assertEquals(20L, s.runMs)
        assertEquals(800L, s.restMs)
        assertEquals("run 20 ms · rest 800 ms · #0", s.duty())
        assertTrue("no zeroed duty while the cycle is running", s.duty().contains("run 20 ms"))

        // The finished cycle still moves the count and keeps the duty it ran under.
        BgProgressBoard.onCycle(GuardMode.THROTTLE, 20, 800, atMs = 5_000)
        assertEquals(1, BgProgressBoard.state.value.cycles)
        assertEquals("run 20 ms · rest 800 ms · #1", BgProgressBoard.state.value.duty())
    }

    @Test
    fun cooldownIsSaidAsCooldownNotAsZeroMilliseconds() {
        // On PAUSE the guard's decision really has run 0 / rest 0. Shown as a duty
        // cycle it read as a stuck loop, so the one duty format names the pause.
        BgProgressBoard.onStart()
        repeat(2) { BgProgressBoard.onCycle(GuardMode.NORMAL, 100, 1000, atMs = 1_000) }
        BgProgressBoard.onDecision(GuardMode.PAUSE, 0, 0)

        val s = BgProgressBoard.state.value
        assertEquals(GuardMode.PAUSE, s.mode)
        assertEquals("cooldown · paused · #2", s.duty())
        assertFalse("a paused loop no longer shows `0 ms`", s.duty().contains("0 ms"))
        assertEquals("the count it had stays", 2, s.cycles)
        assertEquals("cooldown · paused · #2", BgProgress.duty(GuardMode.PAUSE, 0, 0, 2))
    }

    @Test
    fun aDrainInFlightIsPublishedAndClearedByStopAndRestart() {
        // v0.6.7 — the teacher drain runs off the learning cycle; the board says
        // a judge is in flight while the cycle counter keeps moving.
        BgProgressBoard.onStart()
        BgProgressBoard.onCycle(GuardMode.NORMAL, 100, 1000, atMs = 1_000)
        BgProgressBoard.onDraining(true)
        assertTrue("the board says a drain is running", BgProgressBoard.state.value.draining)
        assertEquals("the cycle count stays readable", 1, BgProgressBoard.state.value.cycles)

        // The same value changes nothing.
        val same = BgProgressBoard.state.value
        BgProgressBoard.onDraining(true)
        assertEquals(same, BgProgressBoard.state.value)

        // The drain ended.
        BgProgressBoard.onDraining(false)
        assertFalse(BgProgressBoard.state.value.draining)

        // PAUSE / STOP clears it immediately.
        BgProgressBoard.onDraining(true)
        BgProgressBoard.onStop()
        assertFalse("onStop clears draining", BgProgressBoard.state.value.draining)

        // A restarted loop begins clean too.
        BgProgressBoard.onDraining(true)
        BgProgressBoard.onStart()
        assertFalse("a restart clears draining", BgProgressBoard.state.value.draining)
    }

    @Test
    fun aDrainHoldIsPublishedAndClearedOnCoolStopAndRestart() {
        BgProgressBoard.onStart()
        BgProgressBoard.onDrainPaused("THROTTLE")
        assertEquals("THROTTLE", BgProgressBoard.state.value.drainPaused)

        // The hold ends when the phone cools: the reason is cleared.
        BgProgressBoard.onDrainPaused("")
        assertEquals("", BgProgressBoard.state.value.drainPaused)

        // A stop clears it (a stopped loop holds nothing); the next start begins clean.
        BgProgressBoard.onDrainPaused("PAUSE")
        BgProgressBoard.onStop()
        assertEquals("", BgProgressBoard.state.value.drainPaused)
        BgProgressBoard.onStart()
        assertEquals("", BgProgressBoard.state.value.drainPaused)
    }
}
