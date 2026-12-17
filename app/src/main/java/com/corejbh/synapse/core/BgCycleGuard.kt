package com.corejbh.synapse.core

import kotlinx.coroutines.CancellationException

/**
 * One guarded pass of the background learner's loop body.
 *
 * Why this exists: `BgLearningService.startLoop()` ran `runCycle()` directly
 * inside its `while`, so *any* throw — a JNI failure, a `SecurityException` from
 * a checkpoint write, an `OutOfMemoryError` — ended the coroutine. The service
 * stayed alive with the card still saying "Learning", the cycle counter never
 * moved, and nothing anywhere said why: the exact shape JBH reported ("실행 중만
 * 뜨고 안 돌아감").
 *
 * A failing cycle is therefore data, not a death:
 *
 *  - the throw is recorded ([onFail]) and the loop takes the next duty cycle;
 *  - a [CancellationException] is *rethrown* unchanged, because that is how
 *    `stopLoop()` ends the loop and swallowing it would make the service
 *    unstoppable.
 *
 * `inline` + `suspend` on purpose: the body is a real cycle (`withCore`, `delay`),
 * and inlining is what lets it suspend without a second wrapper type.
 */
object BgCycleGuard {

    /**
     * @param cycle the cycle index, so the record names the pass that failed
     * @param body  the cycle itself
     * @param onFail called with the cycle and the throw when [body] failed
     * @return true when [body] finished, false when it threw and was contained
     * @throws CancellationException unchanged
     */
    suspend inline fun attempt(
        cycle: Int,
        body: () -> Unit,
        onFail: (Int, Throwable) -> Unit,
    ): Boolean =
        try {
            body()
            true
        } catch (c: CancellationException) {
            // Stopping the loop is not a failure of a cycle.
            throw c
        } catch (t: Throwable) {
            onFail(cycle, t)
            false
        }

    /** The one-word reason a caught throw is shown with: message, else type name. */
    fun describe(t: Throwable): String =
        t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
}
