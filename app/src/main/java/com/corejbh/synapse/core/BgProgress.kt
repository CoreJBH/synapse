package com.corejbh.synapse.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * What the background learner is *actually* doing, as one number-bearing object.
 *
 * JBH's on-device report was "알림 카드 표시 중인데 실행 중만 뜨고 안 돌아감. 대기 0,
 * 추론 시간 0": a card that says "Learning" is not evidence that a cycle ever
 * ran, because the card only restates the guard's decision. This object is the
 * evidence — a counter that can only move when [com.corejbh.synapse.bg.BgLearningService]
 * finishes a cycle, the wall-clock time of the last one, the duty cycle it ran
 * under, and the last cycle that *failed*.
 *
 * Two surfaces read the same values ([BgProgressBoard.state]):
 *
 *  - the notification's detail line, `run 100 ms · rest 1000 ms · #7`
 *    ([duty]);
 *  - the Lab panel under the switch (`cycles #7 · last 2 s ago`).
 *
 * Pure Kotlin (no Android, no native core), so `BgProgressTest` runs the same
 * arithmetic the phone runs.
 */
data class BgProgress(
    /** True between the loop starting and it being stopped. */
    val learning: Boolean = false,
    /** Finished cycles since the loop started. Only a real cycle moves it. */
    val cycles: Int = 0,
    /** `System.currentTimeMillis()` of the last finished cycle, 0 = none yet. */
    val lastCycleAtMs: Long = 0L,
    /** The guard mode the last cycle ran under (NORMAL / BURST / THROTTLE). */
    val mode: GuardMode = GuardMode.NORMAL,
    val runMs: Long = 0L,
    val restMs: Long = 0L,
    /** Cycles that threw and were contained — the loop kept going. */
    val errors: Int = 0,
    /** Why the last of those threw, for the card and the Lab line. */
    val lastError: String = "",
    /**
     * v0.6.4 — times the `PARTIAL_WAKE_LOCK` could not be taken, renewed or
     * released, and why the last one failed. A lock that silently fails is a
     * loop that silently sleeps: the count is what makes it visible on a device.
     */
    val wakeErrors: Int = 0,
    val lastWakeError: String = "",
    /**
     * v0.6.6 — why Wake-Sleep is holding the teacher queue right now
     * (`"THROTTLE"` / `"PAUSE"` while the phone is hot with cases waiting,
     * `""` when it is not held).
     *
     * `[device-20261219-0220]` showed `39.3 °C` with the queue held: the loop
     * was still learning at THROTTLE, the Qwen drain was deliberately skipped,
     * and nothing on screen said so. The same word goes to `bg_learn.log` as
     * `event=teacher-drain-paused reason=…`.
     */
    val drainPaused: String = "",
    /**
     * v0.6.7 — a Wake-Sleep teacher drain is judging right now on its own job,
     * off the learning cycle. The cycle counter keeps moving while this is true;
     * the flag says why the phone is busy with a Qwen inference for tens of
     * seconds and that the loop itself is not stuck.
     */
    val draining: Boolean = false,
) {

    /** `run 100 ms · rest 1000 ms · #7` — the card's detail line. */
    fun duty(): String = duty(mode, runMs, restMs, cycles)

    /** True while a cycle has never finished, so a card cannot claim progress. */
    val neverRan: Boolean get() = cycles == 0

    companion object {
        /** The one duty-cycle format: card detail and Lab line never drift apart. */
        fun duty(mode: GuardMode, runMs: Long, restMs: Long, cycles: Int): String = buildString {
            when (mode) {
                // Burst is the one mode the shade should call by name: it learns
                // four times harder than NORMAL, and that is worth seeing.
                GuardMode.BURST -> append("burst · run $runMs ms · rest $restMs ms")
                // v0.6.6: a guard pause has no duty cycle to show. `run 0 ms ·
                // rest 0 ms` read as a stuck loop; say what it really is.
                GuardMode.PAUSE -> append("cooldown · paused")
                GuardMode.NORMAL, GuardMode.THROTTLE -> append("run $runMs ms · rest $restMs ms")
            }
            append(" · #$cycles")
        }
    }
}

/**
 * The process-wide holder the service writes and the UI reads.
 *
 * An `object` on purpose: the service and the activity are different components
 * that share one process and one engine ([com.corejbh.synapse.SynapseApplication]),
 * so they must also share one progress record — a second copy would be a second
 * truth.
 */
object BgProgressBoard {

    private val _state = MutableStateFlow(BgProgress())
    val state: StateFlow<BgProgress> = _state.asStateFlow()

    /** The loop is up: a card may now say it is learning, with no cycle behind it yet. */
    fun onStart(mode: GuardMode = GuardMode.NORMAL, runMs: Long = 0L, restMs: Long = 0L) {
        _state.update {
            it.copy(
                learning = true,
                mode = mode,
                runMs = runMs,
                restMs = restMs,
                drainPaused = "",
                draining = false,
            )
        }
    }

    /**
     * v0.6.6 — the guard's decision for the cycle that is about to run, shown
     * **now** instead of after the cycle finishes.
     *
     * [onCycle] is what moves [BgProgress.cycles] (a fact about finished work),
     * but the duty cycle was only ever written there — so a first cycle waiting
     * inside a teacher drain, or any cycle before it finished, kept showing
     * `run 0 ms · rest 0 ms` while the guard had already chosen 20/800 at 39.3 °C.
     * The cycle count still moves only on a finished cycle.
     */
    fun onDecision(mode: GuardMode, runMs: Long, restMs: Long) {
        _state.update {
            if (it.mode == mode && it.runMs == runMs && it.restMs == restMs) it
            else it.copy(mode = mode, runMs = runMs, restMs = restMs)
        }
    }

    /**
     * v0.6.6 — Wake-Sleep is holding the teacher queue for [reason]
     * (`"THROTTLE"` / `"PAUSE"`), or `""` when it is not held.
     */
    fun onDrainPaused(reason: String) {
        _state.update {
            if (it.drainPaused == reason) it else it.copy(drainPaused = reason)
        }
    }

    /**
     * v0.6.7 — a teacher drain is running (true) or has ended / been cancelled
     * (false). The Lab row and Auto Run panel read this to say a Qwen inference
     * is in flight while the cycle counter keeps moving.
     */
    fun onDraining(active: Boolean) {
        _state.update {
            if (it.draining == active) it else it.copy(draining = active)
        }
    }

    /**
     * One *finished* cycle. This is the only place [BgProgress.cycles] moves, so
     * the number on the card is a fact about completed work.
     *
     * The count lives here, not in the service's own `cycleIndex`, so it can only
     * ever go up: a service the system restarted mid-day would otherwise take the
     * card from `#42` back to `#1`, which reads like the work was lost.
     */
    fun onCycle(
        mode: GuardMode,
        runMs: Long,
        restMs: Long,
        atMs: Long = System.currentTimeMillis(),
    ) {
        _state.update {
            it.copy(
                learning = true,
                cycles = it.cycles + 1,
                lastCycleAtMs = atMs,
                mode = mode,
                runMs = runMs,
                restMs = restMs,
            )
        }
    }

    /**
     * A cycle threw and was contained. Recorded instead of thrown, so a phone
     * that keeps failing says so on the card and in Lab instead of showing a
     * frozen "Learning" over a loop that died.
     */
    fun onError(message: String, atMs: Long = System.currentTimeMillis()) {
        _state.update {
            it.copy(
                errors = it.errors + 1,
                lastError = message,
                lastCycleAtMs = atMs,
            )
        }
    }

    /**
     * The wake lock failed (v0.6.4). Counted separately from a failed cycle: the
     * cycle may have finished its work while the CPU was allowed to sleep through
     * the next one, which is a different problem with a different fix.
     */
    fun onWakeError(message: String, atMs: Long = System.currentTimeMillis()) {
        _state.update {
            it.copy(
                wakeErrors = it.wakeErrors + 1,
                lastWakeError = message,
                lastCycleAtMs = atMs,
            )
        }
    }

    /**
     * The loop is gone; the counts stay, so "it ran 42 cycles" survives the stop.
     * v0.6.7: a stopped loop is not draining either.
     */
    fun onStop() {
        _state.update { it.copy(learning = false, drainPaused = "", draining = false) }
    }

    /** Test / fresh-install reset. */
    fun reset() {
        _state.value = BgProgress()
    }
}
