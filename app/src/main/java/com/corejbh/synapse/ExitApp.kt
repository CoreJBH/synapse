package com.corejbh.synapse

import android.app.Activity
import android.content.Context
import android.content.Intent
import com.corejbh.synapse.bg.BgLearningService
import com.corejbh.synapse.bg.BgLearningSwitch
import com.corejbh.synapse.bg.NotificationStatus
import com.corejbh.synapse.core.ExitPlan
import com.corejbh.synapse.core.ExitPlanner
import com.corejbh.synapse.core.ExitStep

/**
 * Where "종료" actually happens, Android side.
 *
 * [ExitPlanner] decides *what* the exit owes; this object does it, in that order,
 * from exactly two surfaces so they cannot behave differently:
 *
 *  - the Lab panel's Exit button (`ui/AutoRunPanel.kt`), which has the activity;
 *  - the shade card's Exit action, which is a `PendingIntent.getActivity` to
 *    `MainActivity` carrying [ACTION_EXIT] — a service cannot call
 *    `finishAndRemoveTask()`, so the card asks the activity to do the whole
 *    sequence (cancel the run → `ACTION_STOP` → finish).
 *
 * Nothing here is a promise: each step is the same call the app already makes
 * (the Stop button's cancel, the Pause path's `ACTION_STOP`, and the task's own
 * finish), so an exit leaves no card, no foreground service and no half-run
 * engine behind.
 */
object AppExit {

    /** The action the shade card's Exit item sends to `MainActivity`. */
    const val ACTION_EXIT = "com.corejbh.synapse.EXIT"

    /** True when this launch/`onNewIntent` is an exit request, not a normal open. */
    fun isExit(intent: Intent?): Boolean = intent?.action == ACTION_EXIT

    /** The plan for the phone as it is right now. */
    fun plan(context: Context): ExitPlan {
        val app = SynapseApplication.of(context)
        return ExitPlanner.plan(
            runRunning = app.autoRun.running.value,
            hosted = app.autoRun.hosted.value,
            learningOn = BgLearningSwitch.isEnabled(context),
            cardPosted = NotificationStatus.isCardPosted(context),
        )
    }

    /**
     * Run the exit sequence and close the task. Safe to call twice (a second
     * `ACTION_EXIT` arrives after the service is already gone): every step is
     * idempotent — there is no run to cancel, stopping a stopped service is a
     * no-op, and finishing a finished activity does nothing.
     */
    fun run(activity: Activity) {
        val plan = plan(activity)
        val app = SynapseApplication.of(activity)
        for (step in plan.steps) {
            when (step) {
                // ① A run in flight: cancel it. Its own catch restores and saves the
                // user's engine blob; its `finally` hands the card back or removes it.
                ExitStep.CANCEL_RUN -> app.autoRun.stop()
                // ② The service's user-pause path: atomic checkpoint, card swept,
                // `stopSelf()`. Plain `startService` — the app is in the foreground
                // every time this runs (a button press, or the activity the card
                // opened), so there is no background-start restriction to hit.
                ExitStep.STOP_LEARNING -> runCatching {
                    activity.startService(
                        BgLearningService.intent(activity, BgLearningService.ACTION_STOP),
                    )
                }
                // ③ Last: the task (and its entry in recents) goes away.
                ExitStep.FINISH_TASK -> activity.finishAndRemoveTask()
            }
        }
    }
}
