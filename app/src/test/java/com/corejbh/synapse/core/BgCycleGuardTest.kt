package com.corejbh.synapse.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * v0.6.2 — the loop must not die silently.
 *
 * Before this guard, `BgLearningService.startLoop()` called `runCycle()` straight
 * inside its `while`: a throw from a native call or a checkpoint write ended the
 * coroutine, the service kept its "Learning" card, and the cycle counter never
 * moved. `BgCycleGuard.attempt` is the one place that decision now lives, so the
 * service runs exactly what this test runs.
 */
class BgCycleGuardTest {

    @Test
    fun aGoodCycleIsNotAFailure() = runBlocking {
        var calls = 0
        val ok = BgCycleGuard.attempt(1, body = { calls++ }, onFail = { _, _ -> fail("no failure") })
        assertTrue(ok)
        assertEquals(1, calls)
    }

    @Test
    fun aThrowingCycleIsContainedAndTheNextOneRuns() = runBlocking {
        var ran = 0
        val failures = mutableListOf<Pair<Int, String>>()
        val handle: (Int, Throwable) -> Unit =
            { cycle, t -> failures += cycle to BgCycleGuard.describe(t) }

        // Cycle 3 throws, the loop keeps going, cycle 4 succeeds.
        val first = BgCycleGuard.attempt(
            3,
            body = { throw IllegalStateException("nativeStep failed") },
            onFail = handle,
        )
        val second = BgCycleGuard.attempt(4, body = { ran++ }, onFail = handle)

        assertFalse("the failing pass is reported as not finished", first)
        assertTrue("the loop survives it", second)
        assertEquals(1, ran)
        assertEquals(listOf(3 to "nativeStep failed"), failures)
    }

    @Test
    fun everyKindOfThrowIsContainedNotJustException() = runBlocking {
        // A JNI failure arrives as an Error (UnsatisfiedLinkError), not an
        // Exception: catching only Exception would have left the bug in place.
        var seen: String? = null
        val ok = BgCycleGuard.attempt(
            9,
            body = { throw UnsatisfiedLinkError("libsynapse is not in this build") },
            onFail = { _, t -> seen = BgCycleGuard.describe(t) },
        )
        assertFalse(ok)
        assertTrue(seen!!.startsWith("libsynapse is not in this build"))
    }

    @Test
    fun stoppingIsNotAFailureAndIsRethrown() = runBlocking {
        // `stopLoop()` cancels the coroutine; swallowing that would make the
        // service unstoppable and the card impossible to remove.
        var failed = false
        try {
            BgCycleGuard.attempt(
                1,
                body = { throw CancellationException("stopLoop") },
                onFail = { _, _ -> failed = true },
            )
            fail("the cancellation must pass through")
        } catch (c: CancellationException) {
            assertEquals("stopLoop", c.message)
        }
        assertFalse("a stop is not counted as a failed cycle", failed)
    }

    @Test
    fun theReasonFallsBackToTheTypeWhenTheMessageIsBlank() {
        assertEquals("IllegalStateException", BgCycleGuard.describe(IllegalStateException()))
        assertEquals("IllegalStateException", BgCycleGuard.describe(IllegalStateException("   ")))
        assertEquals("disk full", BgCycleGuard.describe(IllegalStateException("disk full")))
    }
}
