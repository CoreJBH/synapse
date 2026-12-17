package com.corejbh.synapse.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v0.6.2 — "종료": the way out that also works while Synapse is running.
 *
 * JBH: "Synapse에 종료 기능도 넣어. 실행 중 상태에서도 끌 수 있어야 해." The plan is
 * pure Kotlin so the two surfaces (the Lab Exit button and the shade card's Exit
 * item) cannot disagree about what an exit owes, and Kaya's five checks are
 * asserted here rather than claimed in a commit message:
 *
 *   ① the Auto Run in flight is cancelled
 *   ② a background loop that is running is stopped
 *   ③ the notification card is swept (that is what `ACTION_STOP` does)
 *   ④ the background-learning switch is persisted off (same command)
 *   ⑤ a checkpoint is written before `stopSelf()` — and `finishAndRemoveTask()`
 *      closes the task, always last
 */
class ExitPlanTest {

    @Test
    fun nothingRunningStillClosesTheTask() {
        val plan = ExitPlanner.plan(
            runRunning = false, hosted = false, learningOn = false, cardPosted = false,
        )
        assertEquals(listOf(ExitStep.FINISH_TASK), plan.steps)
        assertFalse(plan.checkpoint)
    }

    @Test
    fun learningOnCheckpointsAndStopsTheServiceFirst() {
        val plan = ExitPlanner.plan(
            runRunning = false, hosted = false, learningOn = true, cardPosted = true,
        )
        assertEquals(listOf(ExitStep.STOP_LEARNING, ExitStep.FINISH_TASK), plan.steps)
        assertTrue("the loop owned the engine, so an exit owes it a checkpoint", plan.checkpoint)
    }

    @Test
    fun aRunInFlightIsCancelledBeforeAnythingElse() {
        val plan = ExitPlanner.plan(
            runRunning = true, hosted = true, learningOn = true, cardPosted = true,
        )
        assertEquals(
            listOf(ExitStep.CANCEL_RUN, ExitStep.STOP_LEARNING, ExitStep.FINISH_TASK),
            plan.steps,
        )
        assertEquals("cancel first: it restores the user's engine", ExitStep.CANCEL_RUN, plan.steps.first())
        assertEquals("the task goes away last", ExitStep.FINISH_TASK, plan.steps.last())
    }

    @Test
    fun anUnhostedRunWithNothingElseJustStopsRunning() {
        // No card, switch off: there is no service to stop, and no loop owned the
        // engine — the run's own restore is the only checkpoint needed.
        val plan = ExitPlanner.plan(
            runRunning = true, hosted = false, learningOn = false, cardPosted = false,
        )
        assertEquals(listOf(ExitStep.CANCEL_RUN, ExitStep.FINISH_TASK), plan.steps)
        assertFalse(plan.checkpoint)
    }

    @Test
    fun aRunCardLeftInTheShadeIsSweptEvenWithTheSwitchOff() {
        // The case that used to survive an exit: a card a run borrowed, with the
        // user's own switch off. `learningOn` is false, so only `cardPosted` can
        // pull `STOP_LEARNING` in — and a card left behind is the bug.
        val plan = ExitPlanner.plan(
            runRunning = false, hosted = false, learningOn = false, cardPosted = true,
        )
        assertTrue(ExitStep.STOP_LEARNING in plan)
        assertFalse("nothing was looping", plan.checkpoint)
    }

    @Test
    fun aHostedRunWithoutAVisibleCardIsStillStopped() {
        val plan = ExitPlanner.plan(
            runRunning = false, hosted = true, learningOn = false, cardPosted = false,
        )
        assertTrue(ExitStep.STOP_LEARNING in plan)
    }

    @Test
    fun theTaskIsAlwaysClosedAndTheRunNeverCancelledTwice() {
        for (run in listOf(true, false)) {
            for (hosted in listOf(true, false)) {
                for (learning in listOf(true, false)) {
                    for (card in listOf(true, false)) {
                        val plan = ExitPlanner.plan(run, hosted, learning, card)
                        assertEquals(
                            "finish is the last step for run=$run hosted=$hosted learning=$learning card=$card",
                            ExitStep.FINISH_TASK, plan.steps.last(),
                        )
                        assertEquals(
                            "one cancel at most",
                            if (run) 1 else 0, plan.steps.count { it == ExitStep.CANCEL_RUN },
                        )
                        assertEquals(
                            "one stop at most",
                            if (learning || card || hosted) 1 else 0,
                            plan.steps.count { it == ExitStep.STOP_LEARNING },
                        )
                    }
                }
            }
        }
    }

    /**
     * Kaya's five checks, mapped onto the plan for the worst case: a hosted run is
     * in flight *and* background learning is on (the state JBH's phone was in).
     */
    @Test
    fun kayaFiveExitChecksAreAllInThePlan() {
        val plan = ExitPlanner.plan(
            runRunning = true, hosted = true, learningOn = true, cardPosted = true,
        )
        // ① the run in flight, ② the learning loop: both are cancelled — ① by the
        // cancel step, ② because `ACTION_STOP` is the same user pause that
        // cancels the loop (`BgLearningController.apply(STOP)` → `BgStep.stopService`).
        assertTrue("① Auto Run cancelled", ExitStep.CANCEL_RUN in plan)
        assertTrue("② background learning stopped", ExitStep.STOP_LEARNING in plan)
        // ③ + ④ + ⑤ are one service command: `BgLearningService.stopForUser`
        // cancels the loop, sweeps card 4101, persists the switch off, writes the
        // checkpoint and calls `stopSelf`. Its own tests pin those; here we pin
        // that the exit actually sends it, and that it owed a checkpoint.
        assertTrue("⑤ a checkpoint is owed", plan.checkpoint)
        assertEquals("the exit is ordered", ExitStep.FINISH_TASK, plan.steps.last())
    }
}
