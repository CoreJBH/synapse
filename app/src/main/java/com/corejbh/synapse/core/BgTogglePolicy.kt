package com.corejbh.synapse.core

/**
 * The rules behind the `Lab` switch and the Auto Run card, with no Android in
 * them, so `BgTogglePolicyTest` runs the three cases Kaya checks on the phone:
 *
 *  ① an Auto Run keeps its foreground card, and hands it back only to a user
 *    switch that was already on;
 *  ② a denied notification permission never leaves the toggle reading "on" —
 *    the switch stays off and the row says what to do;
 *  ③ an app switch or channel the user turned off is the same honest refusal,
 *    pointing at system settings.
 */

/** What one tap on the background-learning switch must do. */
enum class ToggleAction {
    /** Off: remove the card, stop the service, persist the switch off. */
    STOP,

    /** On and the card can be shown: start now. */
    START,

    /**
     * On but `POST_NOTIFICATIONS` is still askable: put the dialog up and start
     * **only** when the result is a grant. Starting first is what used to leave a
     * running service with a suppressed card and a switch that said "on".
     */
    ASK_THEN_START,

    /**
     * On but no card can appear (permission denied for good, app notifications
     * off, or the channel at `IMPORTANCE_NONE`): keep the switch off and tell the
     * user where to fix it. Never a silent "on".
     */
    REFUSE,
}

object BgTogglePolicy {

    fun decide(turnOn: Boolean, access: NotificationAccess): ToggleAction = when {
        !turnOn -> ToggleAction.STOP
        access == NotificationAccess.GRANTED -> ToggleAction.START
        access == NotificationAccess.ASK -> ToggleAction.ASK_THEN_START
        else -> ToggleAction.REFUSE
    }

    /**
     * The switch value that may be persisted for [action] — the point of case ②:
     * only [ToggleAction.START] is allowed to leave it on.
     */
    fun switchOn(action: ToggleAction): Boolean = action == ToggleAction.START
}

/** What the service does with the card once an Auto Run has finished. */
enum class RunHandoff {
    /** The user's background-learning switch was on: keep the card as "Idle". */
    RESUME_LEARNING,

    /** The card was only lent to the run: remove it and stop the service. */
    REMOVE_CARD,
}

object BgRunHandoff {

    fun afterRun(userSwitchOn: Boolean): RunHandoff =
        if (userSwitchOn) RunHandoff.RESUME_LEARNING else RunHandoff.REMOVE_CARD
}

/**
 * The foreground-service lease an Auto Run holds while it runs.
 *
 * The run itself is a coroutine, and a coroutine tied to the activity dies with
 * the task. With a lease the run is hosted by `BgLearningService` — a foreground
 * service `stopWithTask="false"` — so swiping the app away keeps both the
 * process and the card; [release] is always called from a `finally`, and it only
 * ever ends a host this lease actually started.
 */
class RunCardLease(
    private val startHost: () -> Boolean,
    private val endHost: () -> Unit,
) {

    /** True when the foreground service accepted the run. */
    var hosted: Boolean = false
        private set

    fun acquire(): Boolean {
        hosted = runCatching { startHost() }.getOrDefault(false)
        return hosted
    }

    fun release() {
        if (!hosted) return
        hosted = false
        runCatching { endHost() }
    }

    /** Acquire, run, and release however [block] ends — including by throwing. */
    fun <T> use(block: () -> T): T {
        acquire()
        try {
            return block()
        } finally {
            release()
        }
    }
}
