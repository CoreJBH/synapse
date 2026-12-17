package com.corejbh.synapse.core

/**
 * The sign-out sequence — "종료", pressed while the phone is *running*.
 *
 * JBH asked for a way out that works from the run too: "Synapse에 종료 기능도
 * 넣어. 실행 중 상태에서도 끌 수 있어야 해." The app had no exit at all, and the
 * two ways out it did have were each half a way out:
 *
 *  - the card's Pause only stopped the *learning loop*; during an Auto Run the
 *    card has no Pause and no other action, so a run could only be ended by
 *    swiping the app away (which is exactly what a hosted run is built to
 *    survive);
 *  - closing the activity left the foreground service learning in the shade.
 *
 * So one press has to do three things in this order, and the order is the
 * design:
 *
 *  1. [ExitStep.CANCEL_RUN] — cancel the run's coroutine. Its own `finally`
 *     releases the foreground lease (`ACTION_RUN_END`) and
 *     [AutoRunRunner] puts the user's saved engine blob back and saves it, so a
 *     run cut in the middle never leaves the bench fixture in the engine.
 *  2. [ExitStep.STOP_LEARNING] — `ACTION_STOP` to the service: the user-pause
 *     path, i.e. one atomic checkpoint, the card swept
 *     (`STOP_FOREGROUND_REMOVE` + `cancel`) and `stopSelf()`. Sent after (1) so
 *     the run is no longer hosting; if the two ever arrive the other way round
 *     the service defers the pause to `ACTION_RUN_END` and still ends clean
 *     ([LearningCommandPlan]).
 *  3. [ExitStep.FINISH_TASK] — `Activity.finishAndRemoveTask()`, last, so the
 *     activity goes away only once the work above has been asked for.
 *
 * Pure Kotlin, so `ExitPlanTest` pins every combination without a phone.
 */
enum class ExitStep {
    /** Cancel the Auto Run in flight (its `finally` restores and saves the engine). */
    CANCEL_RUN,

    /** Stop the background learner the way its own Pause does: checkpoint, card, `stopSelf`. */
    STOP_LEARNING,

    /** `Activity.finishAndRemoveTask()` — always the last step. */
    FINISH_TASK,
}

/**
 * @param steps        what to do, in order
 * @param checkpoint   whether this exit owes the engine a checkpoint (the loop
 *                     owned it, so `ACTION_STOP` writes one; a run-only exit
 *                     already saved in its own restore)
 */
data class ExitPlan(
    val steps: List<ExitStep>,
    val checkpoint: Boolean,
) {
    operator fun contains(step: ExitStep): Boolean = step in steps
}

object ExitPlanner {

    /**
     * @param runRunning `AutoRunHost.running` — a run is in flight
     * @param hosted     `AutoRunHost.hosted` — that run holds the foreground card
     * @param learningOn the persisted background-learning switch
     * @param cardPosted `NotificationStatus.isCardPosted` — card 4101 is really
     *                   in the shade (a run card counts; the switch does not
     *                   have to be on for one to be there)
     */
    fun plan(
        runRunning: Boolean,
        hosted: Boolean,
        learningOn: Boolean,
        cardPosted: Boolean,
    ): ExitPlan {
        val steps = ArrayList<ExitStep>(3)
        // ① A run in flight is cancelled first: it restores the user's engine and
        // only then stops hosting, so the checkpoint that follows is the user's
        // state and not the bench fixture.
        if (runRunning) steps += ExitStep.CANCEL_RUN
        // ② Whatever still owns the shade is stopped: the user's own loop, or a
        // card a run borrowed. `hosted` alone is not enough — the lease release
        // may have failed (Android 12+ refuses a background service start), and
        // a card left behind after "exit" is the bug this whole plan is for.
        if (learningOn || cardPosted || hosted) steps += ExitStep.STOP_LEARNING
        // ③ The task goes away last, always.
        steps += ExitStep.FINISH_TASK
        return ExitPlan(steps = steps, checkpoint = learningOn)
    }
}
