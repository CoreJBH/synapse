package com.corejbh.synapse.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.coroutines.CoroutineContext

/**
 * v0.6.7 — the Wake-Sleep teacher drain, taken off the learning cycle.
 *
 * `[device-20261219-0727]` reported "학습 멈춤 · 마지막 52초 전 · run 100 / rest
 * 1000 · #12 · 열 NONE · 35.9 °C · 22 %". Cycle 12 is a NORMAL cadence drain
 * (`12 % WakeSleep.IDLE_EVERY == 0`). `BgLearningService.runCycle()` used to call
 * `teacher.drain(WakeSleep.BATCH)` **inside the `worker.withCore` block**: the
 * Qwen 0.5B inference ran for 52 s+ holding the single `CoreWorker` mutex, so
 * the cycle counter sat at `#12` and Chat / Lab / the learning loop all waited on
 * the same lock.
 *
 * This class is the rule that replaces it, in pure Kotlin so `TeacherDrainTest`
 * drives exactly what the service runs:
 *
 *   - [afterCycle] is called **outside** `CoreWorker`, right after a cycle's
 *     engine work. It starts a drain only when [WakeSleep.shouldDrain] says so
 *     (NORMAL every 6th cycle, BURST after cycle 0, never THROTTLE/PAUSE) and
 *     **only when no drain is already in flight** — single-flight, so a 52 s
 *     judge delays nothing and never piles up a second one. It returns true when
 *     it started the one job.
 *   - The job runs on [dispatch] (`Dispatchers.IO`) and turns [onDraining] on at
 *     the start and off when the job ends or is cancelled, on a real change only,
 *     so the indicator flips exactly once per drain.
 *   - [cancel] (user Pause/Stop, an Auto Run taking the card, onDestroy) cancels
 *     the job and clears the indicator. [inFlight] stays true until the blocking
 *     judge actually returns, so a second drain can never overlap the tail of a
 *     cancelled one. The job's [abort] lambda is handed to
 *     `TeacherBridge.drain(..., abort)` which checks it before and **after** the
 *     judge: a cancelled drain requeues its case instead of settling a correction
 *     into the engine while the Auto Run owns it.
 *   - [onResult] is called once for a judged batch (not for an aborted one), so
 *     the service can write the same `event=teacher reason=drain judged=…` line
 *     to `bg_learn.log` it wrote before.
 */
class BgTeacherDrain(
    private val scope: CoroutineScope,
    /** Cases waiting for the teacher (`TeacherBridge.pendingCount()`). */
    private val pending: () -> Int,
    /** Whether the teacher switch is on (`TeacherBridge.teacherEnabled`). */
    private val teacherEnabled: () -> Boolean,
    /** Whether a model on the phone would do the judging. */
    private val usesModel: () -> Boolean = { false },
    /** One drain of [WakeSleep.BATCH] cases; `abort` is checked around the judge. */
    private val drain: (abort: () -> Boolean) -> TeacherBatchResult?,
    /** Called true when the job starts and false when it ends / is cancelled. */
    private val onDraining: (Boolean) -> Unit = {},
    /** Called for a batch that judged at least one case. Runs on the drain thread. */
    private val onResult: (GuardDecision, Int, TeacherBatchResult) -> Unit = { _, _, _ -> },
    /** Where the blocking judge runs. `Dispatchers.IO` in the service; injectable for tests. */
    private val dispatch: CoroutineContext = Dispatchers.IO,
) {

    private val lock = Any()

    @Volatile
    private var job: Job? = null

    /** True from the moment a drain is started until its job body really ends. */
    @Volatile
    private var inFlight: Boolean = false

    /** Last value handed to [onDraining]; guarded by [lock]. */
    private var indicatorOn: Boolean = false

    /** True while the one drain is in flight (including a cancelled one still in the judge). */
    val active: Boolean get() = inFlight

    private fun setIndicator(on: Boolean) = synchronized(lock) {
        if (indicatorOn == on) return
        indicatorOn = on
        onDraining(on)
    }

    /**
     * Offer a finished cycle to Wake-Sleep. Returns true when this call started
     * the drain job (never when one is already active).
     */
    fun afterCycle(
        decision: GuardDecision,
        cycleIndex: Int,
        abort: () -> Boolean = { false },
    ): Boolean = synchronized(lock) {
        // A stop / host hand-over that raced the cycle end: do not start.
        if (abort()) return false
        if (inFlight) return false
        if (!WakeSleep.shouldDrain(decision.mode, cycleIndex, pending(), teacherEnabled(), usesModel())) return false

        inFlight = true
        setIndicator(true)
        val started = scope.launch(dispatch) {
            val self = coroutineContext[Job]
            val aborted = { abort() || self?.isActive != true }
            try {
                val batch = runCatching { drain(aborted) }.getOrNull()
                if (batch != null && batch.judged > 0 && !aborted()) {
                    onResult(decision, cycleIndex, batch)
                }
            } finally {
                synchronized(lock) {
                    inFlight = false
                    setIndicator(false)
                }
            }
        }
        job = started
        true
    }

    /**
     * Cancel the in-flight drain (if any) and clear the indicator **now**. Safe to
     * call repeatedly and from any thread. The job's coroutine checks its own
     * cancellation through [abort] after the judge returns, so a judge already in
     * native code requeues its case instead of mutating the engine; [active] stays
     * true until that return so a new drain cannot overlap it.
     */
    fun cancel() {
        synchronized(lock) {
            job?.cancel()
            setIndicator(false)
        }
    }
}
