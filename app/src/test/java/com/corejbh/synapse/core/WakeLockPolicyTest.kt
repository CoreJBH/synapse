package com.corejbh.synapse.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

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

    /** One pass of the service's loop body: sample → guard → controller → lease. */
    private fun cycle(
        lease: BgWakeLockLease,
        controller: BgLearningController,
        sample: ThermalSample,
        loopRunning: Boolean = true,
    ): BgStep {
        val decision = ThermalGuard.decide(sample)
        val step = controller.onGuard(decision.mode)
        lease.apply(step, decision.mode, loopRunning = loopRunning)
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
            val held = lease.apply(learning, mode)

            assertTrue("$mode holds the lock", held)
            assertTrue("$mode — lease held", lease.held)
            assertTrue("$mode — driver held", driver.held)
            assertEquals("$mode — one acquire", 1, driver.acquires.size)
            assertEquals("$mode — with the 10-min timeout", 600_000L, driver.acquires.single())
            assertEquals("$mode — counted once", 1, lease.acquisitions)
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
        lease.apply(learning, GuardMode.NORMAL)
        assertTrue(lease.held)
        // The loop is being stopped / handed over: the next pass must let go.
        lease.apply(learning, GuardMode.NORMAL, loopRunning = false)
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
            cycle(lease, controller, sample())
            assertTrue(lease.held)

            // The service's command path: apply(command) → plan.stopNow → stopForUser →
            // stopLoop → releaseWakeLock(). The step itself is NONE + stopService,
            // and applying it releases even with a NORMAL guard sample.
            val step = controller.apply(command)
            assertEquals(BgCard.NONE, step.card)
            assertTrue(step.stopService)
            lease.apply(step, GuardMode.NORMAL)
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
            // `stopLoop()` / the coroutine's `finally` both call release(); this is
            // the same call the service makes from onDestroy.
            lease.release()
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
                lease.release()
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
        assertTrue(lease.acquire())
        assertFalse("second acquire is a no-op", lease.acquire())
        assertFalse(lease.acquire())
        assertTrue(lease.held)
        assertEquals("the driver was asked once", 1, driver.acquires.size)
        assertEquals(1, lease.acquisitions)
        assertEquals(0, lease.releases)
    }

    @Test
    fun duplicateReleaseIsANoOp() {
        val driver = FakeDriver()
        val lease = BgWakeLockLease(driver)
        assertFalse("never acquired: nothing to release", lease.release())
        assertEquals(0, driver.releaseCalls)

        lease.acquire()
        assertTrue(lease.release())
        assertFalse("second release is a no-op", lease.release())
        assertFalse(lease.release())
        assertFalse(lease.held)
        assertEquals("the driver was asked to release once", 1, driver.releaseCalls)
        assertEquals(1, lease.releases)
    }

    @Test
    fun aDriftedDriverStillGetsReleased() {
        // Our flag is clear but the system says held (a lost acquire path):
        // release must still go to the driver so no lock outlives the lease.
        val driver = FakeDriver()
        driver.held = true
        val lease = BgWakeLockLease(driver)
        assertTrue(lease.release())
        assertFalse(driver.held)
        assertEquals(1, driver.releaseCalls)
        assertFalse("now truly nothing to release", lease.release())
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
        lease.apply(learning, GuardMode.NORMAL)
        assertTrue(lease.held)

        // The 10-minute timeout fired because the loop never re-armed it.
        driver.expireBySystem()
        assertFalse("the lease reports the honest state", lease.held)
        assertFalse("nothing held to renew", lease.renew())

        // The next active cycle takes it again.
        assertTrue(lease.apply(learning, GuardMode.NORMAL))
        assertTrue(lease.held)
        assertEquals(2, lease.acquisitions)
        assertEquals(2, driver.acquires.size)
        assertEquals("the stale flag never caused a double release", 0, driver.releaseCalls)
    }

    // -------------------------------------------------------------- the log

    @Test
    fun theLearnLogLineCarriesTheWakeState() {
        val s = sample()
        val line = formatBgLearnLine(
            atMs = 1_766_000_000_000L,
            appVersion = "0.6.3-teacher(16)",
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
            appVersion = "0.6.3-teacher(16)",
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
            appVersion = "0.6.3-teacher(16)",
            seed = 42,
            sample = s,
            decision = ThermalGuard.decide(s),
            cycleIndex = 0,
            cycle = null,
        )
        assertTrue(dflt.contains("wake=0"))
    }
}
