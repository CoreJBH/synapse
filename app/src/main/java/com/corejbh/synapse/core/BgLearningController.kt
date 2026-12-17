package com.corejbh.synapse.core

/**
 * Who owns the background-learning card in the shade.
 *
 * Two switches decide it, and they are *not* the same switch:
 *
 *  - the **user's** switch — the `Lab` toggle, or the card's Pause button;
 *  - the **thermal / battery guard**, which may only ever cool the loop down
 *    while the user's switch is still on, because it is expected to bring the
 *    loop back by itself once the phone is cold or charging again. It may also
 *    warm it up ([GuardMode.BURST]) while the phone is charging or dark and
 *    cool — that is still the guard's decision, so it still cannot touch the
 *    user's switch.
 *
 * The bug this models: a user pause used to leave the service running with a
 * "Cooldown · paused by you" card, so the shade never went quiet. With the switch
 * off there is nothing for the shade to say, so the answer is [BgCard.NONE] and
 * [BgStep.stopService] in the same step — `BgLearningService` then removes the
 * card and stops itself, and a sticky restart cannot bring either back.
 *
 * Pure Kotlin (no Android, no native core), so `BgLearningControllerTest` is the
 * same experiment the phone runs.
 */

/** What the one-line service card must say, if anything at all. */
enum class BgCard { NONE, IDLE, LEARNING, COOLDOWN }

/** One command the service can receive, already mapped from its Intent action. */
enum class BgCommand {
    /** The user turned the `Lab` toggle on (service start). */
    START,

    /** The card's Pause button: the user wants Synapse out of the shade. */
    PAUSE,

    /** The `Lab` toggle turned off. Same outcome as [PAUSE], different surface. */
    STOP,

    /** A null / unknown intent: the system restarted a sticky service. */
    SYSTEM_RESTART,
}

/**
 * The answer to one event.
 *
 * [card] is what the notification must show; [stopService] means "remove the
 * card and stopSelf() now"; [logEvent] is the one `bg_learn.log` word the event
 * deserves (`pause` / `resume` / empty).
 *
 * [BgCard.NONE] always comes with `stopService = true` — a card-less service is a
 * contradiction, and `BgLearningControllerTest` pins it over every transition.
 */
data class BgStep(
    val card: BgCard,
    val stopService: Boolean = false,
    val logEvent: String = "",
)

/**
 * The user's switch plus the last guard mode, and nothing else.
 *
 * @param switchOn the persisted switch, read once when the service is created, so
 *   a system restart can tell "the user paused me" from "the system killed me
 *   while the switch was on".
 */
class BgLearningController(switchOn: Boolean = false) {

    /** The user's switch. False means the shade shows nothing at all. */
    var userEnabled: Boolean = switchOn
        private set

    private var guardMode: GuardMode = GuardMode.NORMAL

    fun apply(command: BgCommand): BgStep = when (command) {
        BgCommand.START -> {
            userEnabled = true
            BgStep(BgCard.IDLE)
        }
        BgCommand.PAUSE, BgCommand.STOP -> {
            userEnabled = false
            BgStep(BgCard.NONE, stopService = true, logEvent = "pause")
        }
        // The system killed the process, not the user. Keep going only while the
        // switch is still on; a paused service must stay dead and card-less.
        BgCommand.SYSTEM_RESTART ->
            if (userEnabled) BgStep(BgCard.IDLE) else BgStep(BgCard.NONE, stopService = true)
    }

    /**
     * One pass of the loop. The guard can cool the loop down but can never take
     * the card away, and it can never run while the user's switch is off.
     */
    fun onGuard(mode: GuardMode): BgStep {
        val previous = guardMode
        guardMode = mode
        if (!userEnabled) return BgStep(BgCard.NONE, stopService = true)
        return when (mode) {
            GuardMode.PAUSE -> BgStep(
                BgCard.COOLDOWN,
                logEvent = if (previous != GuardMode.PAUSE) "pause" else "",
            )
            // Burst is still "learning" as far as the card goes: same one-line
            // card, different duty cycle. It logs when it starts and when it
            // ends, so `bg_learn.log` shows how long a phone stayed calm.
            GuardMode.BURST -> BgStep(
                BgCard.LEARNING,
                logEvent = when (previous) {
                    GuardMode.PAUSE -> "resume"
                    GuardMode.BURST -> ""
                    else -> "burst"
                },
            )
            GuardMode.NORMAL, GuardMode.THROTTLE -> BgStep(
                BgCard.LEARNING,
                logEvent = when (previous) {
                    GuardMode.PAUSE -> "resume"
                    GuardMode.BURST -> "burst-off"
                    else -> ""
                },
            )
        }
    }
}
