package com.corejbh.synapse.core

/**
 * The two Auto Run / card rules Kaya's re-QA found the phone still breaking, as
 * pure Kotlin, so `AutoRunHostGateTest` runs the very branch `SynapseApp` and
 * `BgLearningService` run.
 *
 * ## Hole 1 — a run that starts its foreground service before it may have a card
 *
 * `SynapseApp.startAutoRun` used to hand the permission answer to nobody:
 * `onRequestNotifications { autoRun.start() }` started the service whatever the
 * user answered. On a phone where `POST_NOTIFICATIONS` was denied (or the app
 * switch / channel was off) that posted a card the system suppresses for the
 * whole session, and the panel still read "앱을 밀어도 이어진다" — `hosted = true`
 * over an empty shade.
 *
 * [AutoRunGate.hostMode] is the one decision that replaces the discarded answer:
 * only a real grant **and** a card-capable app/channel may borrow the foreground
 * slot. Anything else runs **unhosted**: `startForegroundService` is never called
 * for the run, `hosted` stays false, and the panel says so and points at the
 * setting that would fix it. The run itself still happens — it is a valid run in
 * the open app, it just never claims a card it cannot show.
 */
enum class AutoRunHostMode {
    /** Show the card: `startForegroundService(ACTION_RUN)` and `hosted = true`. */
    HOST,

    /**
     * No card can appear (denied, denied twice, app notifications off, or the
     * learning channel at `IMPORTANCE_NONE`). The service must **not** be started
     * for the run: a post made while notifications are denied stays suppressed
     * even after a later grant, so the only honest answer is an unhosted run.
     */
    UNHOSTED_NO_CARD,
}

object AutoRunGate {

    /**
     * @param granted  the answer `onRequestNotifications` reported (the real
     *                 dialog result; `true` below API 33, where there is no
     *                 runtime permission)
     * @param access   [NotificationGate]'s verdict on the same phone, which also
     *                 catches the app switch and the channel the permission
     *                 cannot override
     */
    fun hostMode(granted: Boolean, access: NotificationAccess): AutoRunHostMode =
        if (granted && access == NotificationAccess.GRANTED) AutoRunHostMode.HOST
        else AutoRunHostMode.UNHOSTED_NO_CARD

    /** Only [AutoRunHostMode.HOST] may take the foreground lease — never a guess. */
    fun mayAcquireHost(mode: AutoRunHostMode): Boolean = mode == AutoRunHostMode.HOST
}

/**
 * What one command must actually do to the service, decided in one place.
 *
 * The three effect flags are separate on purpose: a user pause normally sweeps
 * the card, writes the checkpoint and stops the service **in that step**, while a
 * pause that arrives during an Auto Run must write none of them and wait for the
 * run to end (hole 2).
 */
data class LearningPlan(
    /** Persist this as the user's switch. */
    val switchOn: Boolean,
    /** Sweep the card and `stopSelf()` in this step. */
    val stopNow: Boolean,
    /** Write the checkpoint (`core.save`) in this step. */
    val checkpointNow: Boolean,
    /** Start the learning loop in this step. */
    val startLoopNow: Boolean,
    /**
     * The switch was recorded and nothing else: the card, the service and the
     * checkpoint wait for `ACTION_RUN_END`.
     */
    val deferToRunEnd: Boolean,
    /** The one `bg_learn.log` word this step writes, if any. */
    val logEvent: String = "",
)

/**
 * Hole 2 — an OFF / PAUSE during an Auto Run used to kill the run's own card.
 *
 * `d5f0a75` deferred only the `ON` side: a `START` during a hosted run recorded
 * the switch. `PAUSE` / `STOP` still produced `BgStep(stopService = true)`, and
 * `BgLearningService.stopForUser` never looked at `runHost` — it hid the card,
 * called `stopSelf()` and wrote `core.save()` **between** the run's `withCore`
 * calls. The card and the swipe protection disappeared mid-run and the
 * checkpoint landed in the middle of the run's own teach / gate / bench sequence.
 *
 * The rule now: while a run owns the card, a learning command may only ever write
 * the user's switch; the card, the service and the checkpoint are
 * `ACTION_RUN_END`'s job, once the run's last engine call is behind it.
 */
object LearningCommandPlan {

    /**
     * @param step       what [BgLearningController] made of the command
     * @param userEnabled the switch after that step
     * @param hostedRun  true while `ACTION_RUN` .. `ACTION_RUN_END` owns the card
     */
    fun of(step: BgStep, userEnabled: Boolean, hostedRun: Boolean): LearningPlan {
        if (hostedRun) {
            // The card belongs to the run; the engine belongs to the run. Record
            // the switch and nothing else.
            return if (step.stopService) {
                LearningPlan(
                    switchOn = false,
                    stopNow = false,
                    checkpointNow = false,
                    startLoopNow = false,
                    deferToRunEnd = true,
                    logEvent = step.logEvent,
                )
            } else {
                LearningPlan(
                    switchOn = userEnabled,
                    stopNow = false,
                    checkpointNow = false,
                    startLoopNow = false,
                    deferToRunEnd = false,
                )
            }
        }
        return LearningPlan(
            switchOn = userEnabled,
            stopNow = step.stopService,
            // A user pause checkpoints; there is nothing to save when the service
            // only ever kept a card.
            checkpointNow = step.stopService,
            startLoopNow = !step.stopService,
            deferToRunEnd = false,
            logEvent = step.logEvent,
        )
    }

    /**
     * The other half of hole 2: what `ACTION_RUN_END` owes after the run.
     *
     * When the switch is on the card goes back to background learning (nothing to
     * tidy up, no checkpoint — the run's own step 6 already restored and saved the
     * engine). When it is off — either it was off before the run, or a pause was
     * deferred to here — the card and the service go away and the checkpoint and
     * the `pause` log line that the user's OFF would have written are written now.
     */
    fun atRunEnd(handoff: RunHandoff, deferredPause: Boolean): LearningPlan =
        when (handoff) {
            RunHandoff.RESUME_LEARNING -> LearningPlan(
                switchOn = true,
                stopNow = false,
                checkpointNow = false,
                startLoopNow = true,
                deferToRunEnd = false,
            )
            RunHandoff.REMOVE_CARD -> LearningPlan(
                switchOn = false,
                stopNow = true,
                checkpointNow = true,
                startLoopNow = false,
                deferToRunEnd = false,
                // Only an OFF that actually arrived mid-run gets the line; a run
                // started with the switch already off must not invent a pause.
                logEvent = if (deferredPause) "pause" else "",
            )
        }
}
