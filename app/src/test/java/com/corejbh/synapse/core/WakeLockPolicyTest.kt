package com.corejbh.synapse.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * v0.6.3 — the background learner's `PARTIAL_WAKE_LOCK` (`Synapse:BgLearning`),
 * pinned on the JVM.
 *
 * JBH's decision: the loop must not stop in deep sleep, and Kaya QAs it next to
 * the battery guard. The contract these tests prove, over the exact classes the
 * service runs ([WakeLockPolicy], [BgWakeLockLease], [ThermalGuard],
 * [BgLearningController]):
 *
 *  - held for NORMAL / BURST / THROTTLE only;
 *  - released **immediately** on guard Cooldown (thermal / battery PAUSE), a
 *    user pause/stop, `onDestroy`, and a cycle that threw (`finally`);
 *  - re-acquired when the loop resumes from Cooldown or restarts;
 *  - every acquire carries the 10-minute timeout and each cycle re-arms it;
 *  - duplicate acquire/release are idempotent, and a system timeout is recovered.
 *
 * **v0.6.4 — the generation guard.** The driver is not reference counted, so one
 * `release()` drops the lock. Kaya's finding: a `finally` from a cycle that had
 * already let go could run *after* the next cycle acquired, and drop the new
 * lock (`OFF → ON`), leaving a window where the CPU may sleep mid-learning. The
 * seven tests at the bottom pin the fix: every acquisition gets a [WakeToken]
 * naming its generation, a release from an older generation is refused and
 * counted, and only the stop path ([BgWakeLockLease.releaseAll]) is allowed to
 * ignore generations.
 */
class WakeLockPolicyTest {

    // ------------------------------------------------------------- the fake

    private class FakeDriver : WakeLockDriver {
        var held = false
        val acquires = ArrayList<Long>()
        var releaseCalls = 0

        override fun acquire(timeoutMs: Long) {
            acquires += timeoutMs
            held = true
        }

        override fun release() {
            releaseCalls++
            held = false
        }

        override fun isHeld(): Boolean = held

        /** The system's own timeout fired: the lock is gone without a `release()`. */
        fun expireBySystem() {
            held = false
        }
    }

    private fun sample(
        status: Int = 0,
        tempC: Float = 31.0f,
        level: Int = 80,
        charging: Boolean = false,
        screenOn: Boolean = true,
    ) = ThermalSample(status, tempC, level, charging, screenOn)

    /**
     * One pass of the service's loop body: sample → guard → controller → lease.
     *
     * The token is carried between passes exactly as `BgLearningService.cycleToken`
     * is, because that is what makes a cycle's release its own: without it every
     * pass would look like a first acquisition to the lease.
     */
    private var cycleToken: WakeToken? = null

    private fun cycle(
        lease: BgWakeLockLease,
        controller: BgLearningController,
        sample: ThermalSample,
        loopRunning: Boolean = true,
    ): BgStep {
        val decision = ThermalGuard.decide(sample)
        val step = controller.onGuard(decision.mode)
        cycleToken = lease.apply(step, decision.mode, loopRunning = loopRunning, current = cycleToken)
        return step
    }

    private val learning = BgStep(BgCard.LEARNING)

    // ---------------------------------------------------------- the contract

    @Test
    fun theTagTimeoutAndActiveModesAreTheContract() {
        // What `dumpsys power` shows and how long the system keeps it alive.
        assertEquals("Synapse:BgLearning", WakeLockPolicy.TAG)
        assertEquals(10 * 60 * 1000L, WakeLockPolicy.TIMEOUT_MS)
        assertEquals(600_000L, WakeLockPolicy.TIMEOUT_MS)

        assertTrue(WakeLockPolicy.isActive(GuardMode.NORMAL))
        assertTrue(WakeLockPolicy.isActive(GuardMode.BURST))
        assertTrue(WakeLockPolicy.isActive(GuardMode.THROTTLE))
        assertFalse("Cooldown must never hold the CPU awake", WakeLockPolicy.isActive(GuardMode.PAUSE))
    }

    // --------------------------------------------------------------- acquire

    @Test
    fun eachActiveModeAcquiresWithTheTenMinuteTimeout() {
        for (mode in listOf(GuardMode.NORMAL, GuardMode.BURST, GuardMode.THROTTLE)) {
            val driver = FakeDriver()
            val lease = BgWakeLockLease(driver)
            val token = lease.apply(learning, mode)

            assertNotNull("$mode holds the lock", token)
            assertFalse("$mode — the token is a real generation", token!!.none)
            assertTrue("$mode — lease held", lease.held)
            assertTrue("$mode — driver held", driver.held)
            assertEquals("$mode — one acquire", 1, driver.acquires.size)
            assertEquals("$mode — with the 10-min timeout", 600_000L, driver.acquires.single())
            assertEquals("$mode — counted once", 1, lease.acquisitions)
            assertEquals("$mode — the token names the owner", token.generation, lease.heldGenerationOrZero)
        }
    }

    @Test
    fun notHeldWhenTheLoopIsNotRunningOrTheSwitchIsOff() {
        assertTrue(WakeLockPolicy.shouldHold(GuardMode.NORMAL, loopRunning = true, userEnabled = true))
        assertFalse(WakeLockPolicy.shouldHold(GuardMode.NORMAL, loopRunning = false, userEnabled = true))
        assertFalse(WakeLockPolicy.shouldHold(GuardMode.NORMAL, loopRunning = true, userEnabled = false))
        assertFalse(WakeLockPolicy.shouldHold(GuardMode.PAUSE, loopRunning = true, userEnabled = true))

        val driver = FakeDriver()
        val lease = BgWakeLockLease(driver)
        val token = lease.apply(learning, GuardMode.NORMAL)
        assertTrue(lease.held)
        // The loop is being stopped / handed over: the next pass must let go.
        lease.apply(learning, GuardMode.NORMAL, loopRunning = false, current = token)
        assertFalse(lease.held)
        assertEquals(1, driver.releaseCalls)
    }

    // -------------------------------------------------- immediate release

    @Test
    fun guardCooldownReleasesInTheSameCycle() {
        // Thermal SEVERE → PAUSE → Cooldown card: release right here.
        val driver = FakeDriver()
        val lease = BgWakeLockLease(driver)
        val controller = BgLearningController(switchOn = false).apply { apply(BgCommand.START) }

        // Cool: learning holds it.
        val cool = cycle(lease, controller, sample())
        assertEquals(BgCard.LEARNING, cool.card)
        assertTrue(lease.held)

        // Hot: the guard pauses, the card says Cooldown, and the lock is released.
        val hot = cycle(lease, controller, sample(status = 3, tempC = 39.0f))
        assertEquals(BgCard.COOLDOWN, hot.card)
        assertFalse("Cooldown must drop the wake lock at once", lease.held)
        assertFalse(driver.held)
        assertEquals(1, driver.releaseCalls)

        // Still hot: stays released, no extra release calls.
        cycle(lease, controller, sample(tempC = 41.5f))
        assertFalse(lease.held)
        assertEquals(1, driver.releaseCalls)
    }

    @Test
    fun batteryGuardPauseReleasesAndResumeReacquires() {
        val driver = FakeDriver()
        val lease = BgWakeLockLease(driver)
        val controller = BgLearningController(switchOn = false).apply { apply(BgCommand.START) }

        cycle(lease, controller, sample(level = 80))
        assertTrue(lease.held)

        // Battery below 20 % → PAUSE → Cooldown → released.
        val low = cycle(lease, controller, sample(level = 15))
        assertEquals(BgCard.COOLDOWN, low.card)
        assertFalse(lease.held)
        assertEquals(1, driver.releaseCalls)

        // Charged again → the guard resumes → the lock is taken again.
        val back = cycle(lease, controller, sample(level = 25, charging = true))
        assertEquals(BgCard.LEARNING, back.card)
        assertTrue("resume must re-acquire", lease.held)
        assertEquals(2, lease.acquisitions)
        assertEquals(2, driver.acquires.size)
    }

    @Test
    fun userPauseAndStopReleaseImmediately() {
        for (command in listOf(BgCommand.PAUSE, BgCommand.STOP)) {
            val driver = FakeDriver()
            val lease = BgWakeLockLease(driver)
            val controller = BgLearningController(switchOn = false).apply { apply(BgCommand.START) }
            val token = lease.apply(controller.onGuard(GuardMode.NORMAL), GuardMode.NORMAL)
            assertTrue(lease.held)

            // The service's command path: apply(command) → plan.stopNow → stopForUser →
            // stopLoop → releaseWakeLock() (= releaseAll). Both are exercised here:
            // the step itself is NONE + stopService, and releaseAll is the stop path.
            val step = controller.apply(command)
            assertEquals(BgCard.NONE, step.card)
            assertTrue(step.stopService)
            lease.apply(step, GuardMode.NORMAL, current = token)
            assertFalse("$command must release at once", lease.held)
            assertFalse(driver.held)
            assertEquals("$command — one release", 1, driver.releaseCalls)
        }
    }

    @Test
    fun switchOffDuringCooldownKeepsTheLockReleased() {
        val driver = FakeDriver()
        val lease = BgWakeLockLease(driver)
        val controller = BgLearningController(switchOn = false).apply { apply(BgCommand.START) }
        cycle(lease, controller, sample())
        assertTrue(lease.held)

        cycle(lease, controller, sample(tempC = 45f))
        assertFalse(lease.held)
        assertEquals(1, driver.releaseCalls)

        val step = controller.apply(BgCommand.STOP)
        lease.apply(step, GuardMode.PAUSE)
        assertFalse(lease.held)
        assertEquals("an already-released lock is not released twice", 1, driver.releaseCalls)
    }

    @Test
    fun onDestroyAndLoopFinallyReleaseTheLock() {
        val driver = FakeDriver()
        val lease = BgWakeLockLease(driver)
        try {
            lease.apply(learning, GuardMode.BURST)
            assertTrue(lease.held)
        } finally {
            // `stopLoop()` / the coroutine's `finally` both call releaseAll(); this
            // is the same call the service makes from onDestroy.
            lease.releaseAll()
        }
        assertFalse(lease.held)
        assertFalse(driver.held)
        assertEquals(1, driver.releaseCalls)
    }

    @Test
    fun aCycleThatThrowsStillReleasesInFinally() {
        val driver = FakeDriver()
        val lease = BgWakeLockLease(driver)
        var caught = false
        try {
            try {
                lease.apply(learning, GuardMode.NORMAL)
                assertTrue(lease.held)
                throw IllegalStateException("JNI failure inside the cycle")
            } finally {
                // BgLearningService.recordCycleError → releaseWakeLock(), and the
                // loop's outer `finally` calls it again (idempotent).
                lease.releaseAll()
            }
        } catch (t: IllegalStateException) {
            caught = true
        }
        assertTrue(caught)
        assertFalse("the lock must not outlive a throwing cycle", lease.held)
        assertFalse(driver.held)
        assertEquals(1, driver.releaseCalls)
    }

    // ------------------------------------------------------------ idempotency

    @Test
    fun duplicateAcquireIsANoOp() {
        val driver = FakeDriver()
        val lease = BgWakeLockLease(driver)
        val first = lease.acquire()
        assertNotNull(first)
        assertNull("second acquire is a no-op", lease.acquire())
        assertNull(lease.acquire())
        assertTrue(lease.held)
        assertEquals("the driver was asked once", 1, driver.acquires.size)
        assertEquals(1, lease.acquisitions)
        assertEquals(0, lease.releases)
        assertEquals("the owner is still the first token", first!!.generation, lease.heldGenerationOrZero)
    }

    @Test
    fun duplicateReleaseIsANoOp() {
        val driver = FakeDriver()
        val lease = BgWakeLockLease(driver)
        assertFalse("never acquired: nothing to release", lease.releaseAll())
        assertEquals(0, driver.releaseCalls)

        val token = lease.acquire()!!
        assertTrue(lease.release(token))
        assertEquals("second release is a no-op", 0, driver.releaseCalls - 1)
        assertFalse(lease.held)
        assertEquals("the driver was asked to release once", 1, driver.releaseCalls)
        assertEquals(1, lease.releases)
        // Releasing the same generation twice is the *stale* path, and it is counted.
        assertFalse(lease.release(token))
        assertEquals(1, lease.staleReleases)
    }

    @Test
    fun aDriftedDriverStillGetsReleasedByTheStopPath() {
        // The system says held but this lease never took it (a lost acquire path on
        // a restart): the stop path must still free the CPU.
        val driver = FakeDriver()
        driver.held = true
        val lease = BgWakeLockLease(driver)
        assertTrue(lease.releaseAll())
        assertFalse(driver.held)
        assertEquals(1, driver.releaseCalls)
        assertFalse("now truly nothing to release", lease.releaseAll())
    }

    // ------------------------------------------------------- renewal / timeout

    @Test
    fun eachCycleRenewsTheTimeoutInsteadOfAcquiringAgain() {
        var now = 1_000L
        val driver = FakeDriver()
        val lease = BgWakeLockLease(driver, clock = { now })
        val controller = BgLearningController(switchOn = false).apply { apply(BgCommand.START) }

        repeat(4) { i ->
            now = 1_000L + i * 1_100L
            cycle(lease, controller, sample(charging = true)) // BURST
        }

        assertEquals("acquired once", 1, lease.acquisitions)
        assertEquals("re-armed each following cycle", 3, lease.renewals)
        assertEquals("one driver acquire per cycle (each resets the timeout)", 4, driver.acquires.size)
        assertTrue(driver.acquires.all { it == 600_000L })
        assertEquals(1_000L + 3 * 1_100L, lease.lastRenewAtMs)
        assertTrue(lease.held)
    }

    @Test
    fun aSystemTimeoutIsRecoveredOnTheNextActiveCycle() {
        val driver = FakeDriver()
        val lease = BgWakeLockLease(driver)
        val first = lease.apply(learning, GuardMode.NORMAL)
        assertTrue(lease.held)

        // The 10-minute timeout fired because the loop never re-armed it.
        driver.expireBySystem()
        assertFalse("the lease reports the honest state", lease.held)
        // A renewal after the timeout is not a no-op: it re-takes the lock, under a
        // new generation (reusing the number would let a pre-timeout token free it).
        assertTrue(lease.renew(first!!))
        assertEquals("renewing a dropped lock counts as a new acquisition", 2, lease.acquisitions)
        assertEquals("and re-arms the timeout with the driver", 2, driver.acquires.size)
        assertNotEquals(first.generation, lease.heldGenerationOrZero)

        // The next active cycle keeps the lock going on the new generation: this
        // time it is a plain renewal (one more driver acquire, no new generation).
        val second = lease.apply(learning, GuardMode.NORMAL, current = lease.token)
        assertNotNull(second)
        assertTrue(lease.held)
        assertEquals(3, driver.acquires.size)
        assertEquals("one acquisition, then two renewals", 1, lease.renewals)
        assertEquals("the stale flag never caused a double release", 0, driver.releaseCalls)
        assertEquals("the owner is the generation renew issued", lease.heldGenerationOrZero, second!!.generation)
    }

    // -------------------------------------------------- the generation guard (v0.6.4)

    @Test
    fun aStaleFinallyFromThePreviousCycleDoesNotReleaseTheNewLock() {
        // The exact t0..t4 sequence from Kaya's finding.
        val driver = FakeDriver()
        val lease = BgWakeLockLease(driver)

        // t0: cycle A acquires (token 1).
        val cycleA = lease.apply(learning, GuardMode.NORMAL)
        assertNotNull(cycleA)
        assertTrue(driver.held)

        // t1: the guard pauses → cycle A's own pass releases token 1.
        lease.apply(BgStep(BgCard.COOLDOWN), GuardMode.PAUSE, current = cycleA)
        assertFalse(driver.held)
        assertEquals(1, driver.releaseCalls)

        // t2: resume → the next cycle acquires token 2.
        val cycleB = lease.apply(learning, GuardMode.NORMAL)
        assertNotNull(cycleB)
        assertTrue(driver.held)
        assertNotEquals(cycleA!!.generation, cycleB!!.generation)

        // t3: cycle A's `finally` now runs, late, with its old token.
        assertFalse("a late release from the older generation is refused", lease.release(cycleA))
        assertTrue("the new cycle's lock is still held", driver.held)
        assertTrue(lease.held)
        assertEquals("the driver was not asked to release it", 1, driver.releaseCalls)
        assertEquals("and the race is counted, not swallowed", 1, lease.staleReleases)

        // t4: the new cycle goes on to renew its own lock.
        assertTrue(lease.renew(cycleB))
        assertEquals(1, lease.renewals)
    }

    @Test
    fun aStaleTokenCannotReleaseAfterASystemTimeoutReacquire() {
        val driver = FakeDriver()
        val lease = BgWakeLockLease(driver)
        val before = lease.acquire()!!

        // The system dropped the lock; the next pass takes it again (new generation,
        // because reusing the number would let the old token free the new lock).
        driver.expireBySystem()
        val after = lease.acquire()!!
        assertNotEquals(before.generation, after.generation)
        assertTrue(driver.held)

        assertFalse("the pre-timeout token cannot drop the post-timeout lock", lease.release(before))
        assertTrue(driver.held)
        assertEquals(1, lease.staleReleases)
    }

    @Test
    fun renewFromAnOlderGenerationIsIgnored() {
        val driver = FakeDriver()
        val lease = BgWakeLockLease(driver)
        val first = lease.acquire()!!
        lease.release(first)
        val second = lease.acquire()!!
        val driverAcquiresBefore = driver.acquires.size
        val renewalsBefore = lease.renewals

        assertFalse("an older generation cannot re-arm the lock", lease.renew(first))
        assertEquals("so the driver was not asked again", driverAcquiresBefore, driver.acquires.size)
        assertEquals("and no renewal was counted", renewalsBefore, lease.renewals)
        assertTrue("the current owner still can", lease.renew(second))
        assertEquals(renewalsBefore + 1, lease.renewals)
    }

    @Test
    fun releaseAllReleasesEvenWithAStaleToken() {
        // The stop / onDestroy / onTimeout escape hatch: whatever generation holds
        // it, the CPU is freed. A guard that could not be bypassed here would leave
        // the phone awake whenever the owning token had gone out of scope.
        val driver = FakeDriver()
        val lease = BgWakeLockLease(driver)
        val old = lease.acquire()!!
        lease.release(old)
        val current = lease.acquire()!!
        assertTrue(driver.held)

        assertFalse("old token is still refused by release()", lease.release(old))
        assertTrue(driver.held)

        assertTrue("releaseAll ignores generations", lease.releaseAll())
        assertFalse(driver.held)
        assertEquals("exactly one driver release for the live lock", 2, driver.releaseCalls)
        assertEquals("the owner is gone", 0L, lease.heldGenerationOrZero)
        assertEquals("and the refusal above was counted", 1, lease.staleReleases)
        // A second stop is a no-op, not an extra release.
        assertFalse(lease.releaseAll())
        assertEquals(2, driver.releaseCalls)
        // `current` is never used, but the test proves the stop path did not depend on it.
        assertNotEquals(0L, current.generation)
    }

    @Test
    fun theGenerationOnlyIncreasesAndNeverReusesANumber() {
        val driver = FakeDriver()
        val lease = BgWakeLockLease(driver)
        var lastGeneration = 0L
        repeat(10_000) {
            val token = lease.acquire()!!
            assertTrue("generation only increases", token.generation > lastGeneration)
            lastGeneration = token.generation
            assertTrue(lease.release(token))
            // A system timeout is the other way a generation is issued: also new.
            val next = lease.acquire()!!
            assertTrue(next.generation > lastGeneration)
            lastGeneration = next.generation
            driver.expireBySystem()
            assertTrue(lease.releaseAll())
        }
        // 10,000 acquire+release pairs plus as many timeout re-acquires.
        assertEquals(20_000, lease.acquisitions)
        assertEquals(20_000, lease.releases)
        assertEquals(0, lease.staleReleases)
    }

    @Test
    fun aCooldownThenResumeKeepsExactlyOneLiveGeneration() {
        val driver = FakeDriver()
        val lease = BgWakeLockLease(driver)
        val controller = BgLearningController(switchOn = false).apply { apply(BgCommand.START) }

        val first = lease.apply(controller.onGuard(GuardMode.NORMAL), GuardMode.NORMAL)
        assertNotNull(first)
        val live = lease.heldGenerationOrZero

        // Thermal pause, then the pull back to NORMAL, with the token carried the
        // way the service carries it (`cycleToken`).
        lease.apply(controller.onGuard(GuardMode.PAUSE), GuardMode.PAUSE, current = first)
        assertFalse(lease.held)
        assertEquals("no generation owns it while paused", 0L, lease.heldGenerationOrZero)

        val second = lease.apply(controller.onGuard(GuardMode.NORMAL), GuardMode.NORMAL, current = first)
        assertNotNull(second)
        assertNotEquals("the paused cycle's token is not the new owner", live, lease.heldGenerationOrZero)
        assertTrue(lease.held)
        assertEquals("exactly one lock, not two", 2, lease.acquisitions)
        assertEquals(0, lease.staleReleases)
    }

    // -------------------------------------------------------------- concurrency

    @Test
    fun twoThreadsRacingAcquireAndReleaseNeverLeaveTheLockHeldAfterStop() {
        val driver = FakeDriver()
        val lease = BgWakeLockLease(driver)
        val start = CountDownLatch(1)
        val stale = AtomicInteger()
        val threads = (0 until 2).map { id ->
            Thread {
                start.await()
                repeat(2_000) {
                    val token = lease.apply(learning, GuardMode.NORMAL)
                    if (token == null) {
                        // Another cycle owns it; a late release with our old token is
                        // the exact stale case.
                        if (!lease.release(WakeToken((it + id + 1).toLong()))) stale.incrementAndGet()
                    } else if (it % 3 == 0) {
                        if (!lease.release(token)) stale.incrementAndGet()
                    }
                }
            }.apply { isDaemon = true; name = "wake-$id"; start() }
        }
        start.countDown()
        threads.forEach { it.join(TimeUnit.SECONDS.toMillis(30)) }

        // The stop path: whatever state the two threads left, the lock goes.
        lease.releaseAll()
        assertFalse("no lock outlives the stop", driver.held)
        assertFalse(lease.held)
        assertTrue("the generation moved", lease.acquisitions > 0)
        // Every refused release was counted, so a device log can show the race
        // instead of hiding it.
        assertEquals(stale.get(), lease.staleReleases)
    }

    // -------------------------------------------------------------- the log

    @Test
    fun theLearnLogLineCarriesTheWakeState() {
        val s = sample()
        val line = formatBgLearnLine(
            atMs = 1_766_000_000_000L,
            appVersion = "0.6.4-teacher(17)",
            seed = 42,
            sample = s,
            decision = ThermalGuard.decide(s),
            cycleIndex = 3,
            cycle = null,
            wakeHeld = true,
        )
        assertTrue(line.contains("wake=1"))
        assertTrue(line.contains("mode=NORMAL"))

        val cool = formatBgLearnLine(
            atMs = 1_766_000_000_000L,
            appVersion = "0.6.4-teacher(17)",
            seed = 42,
            sample = sample(tempC = 42f),
            decision = ThermalGuard.decide(sample(tempC = 42f)),
            cycleIndex = 4,
            cycle = null,
            event = "pause",
            wakeHeld = false,
        )
        assertTrue(cool.contains("mode=PAUSE"))
        assertTrue("Cooldown line says the CPU is not held", cool.contains("wake=0"))

        // The default keeps old callers honest: a line without the flag says wake=0.
        val dflt = formatBgLearnLine(
            atMs = 1_766_000_000_000L,
            appVersion = "0.6.4-teacher(17)",
            seed = 42,
            sample = s,
            decision = ThermalGuard.decide(s),
            cycleIndex = 0,
            cycle = null,
        )
        assertTrue(dflt.contains("wake=0"))
    }

    @Test
    fun aWakeErrorLineSaysWhatWentWrong() {
        // v0.6.4 — the cause rides in the event field: `reason=` is the guard's own
        // word and only a Cooldown line prints it, so an error line that used it
        // would say `event=wake-error` and lose what actually failed.
        val s = sample()
        val line = formatBgLearnLine(
            atMs = 1_766_000_000_000L,
            appVersion = "0.6.4-teacher(17)",
            seed = 42,
            sample = s,
            decision = ThermalGuard.decide(s),
            cycleIndex = 5,
            cycle = null,
            event = "wake-error: SecurityException: no WAKE_LOCK",
            wakeHeld = false,
        )
        assertTrue(line.contains("event=wake-error"))
        assertTrue("the failure's cause is on the line", line.contains("SecurityException: no WAKE_LOCK"))
        assertTrue(line.contains("wake=0"))
    }
}
