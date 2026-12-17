package com.corejbh.synapse.core

/**
 * v0.6.3 — the background learner's `PARTIAL_WAKE_LOCK`, as a pure decision.
 *
 * Why: a phone in a pocket goes into deep sleep within seconds, and Doze freezes
 * the learning loop with it — JBH's decision was to keep the CPU awake *only*
 * while the loop is actually learning. `PARTIAL_WAKE_LOCK` keeps the CPU running
 * with the screen off; it does not keep the screen on and does not touch the
 * network.
 *
 * The lock is held **only** in the three active guard modes (NORMAL, BURST,
 * THROTTLE). A guard pause (thermal / battery → Cooldown), a user pause / stop,
 * a service timeout or destroy, or a cycle that threw all release it at once, so
 * a hot or low-battery phone is not kept awake by the very feature that just
 * decided to back off.
 *
 * Pure Kotlin (no Android import), so `WakeLockPolicyTest` runs the same rules
 * the phone runs. [AndroidWakeLockDriver] is the thin `PowerManager` adapter.
 */
object WakeLockPolicy {

    /** The single `PowerManager.WakeLock` tag this app takes. */
    const val TAG = "Synapse:BgLearning"

    /**
     * Every acquire carries this timeout, so a process killed without running
     * `onDestroy` cannot leak the lock forever: Android drops it on its own.
     * The loop re-arms it once per cycle while it is alive ([BgWakeLockLease.renew]).
     */
    const val TIMEOUT_MS = 10 * 60 * 1000L

    /** True for the modes in which the loop is doing learning work. */
    fun isActive(mode: GuardMode): Boolean = when (mode) {
        GuardMode.NORMAL, GuardMode.BURST, GuardMode.THROTTLE -> true
        GuardMode.PAUSE -> false
    }

    /**
     * Should the lock be held right now?
     *
     * @param loopRunning the loop coroutine is up (not stopped / not handed to an Auto Run)
     * @param userEnabled the user's persisted switch is on
     */
    fun shouldHold(mode: GuardMode, loopRunning: Boolean, userEnabled: Boolean): Boolean =
        loopRunning && userEnabled && isActive(mode)

    /**
     * The same question after one pass of [BgLearningController.onGuard]: only a
     * LEARNING card holds the lock. COOLDOWN (guard pause) and NONE (switch off /
     * stop) both release it, whatever the mode says.
     */
    fun shouldHold(step: BgStep, mode: GuardMode, loopRunning: Boolean = true): Boolean =
        loopRunning && !step.stopService && step.card == BgCard.LEARNING && isActive(mode)
}

/**
 * The tiny slice of `PowerManager.WakeLock` [BgWakeLockLease] needs. The real
 * implementation is `bg/AndroidWakeLockDriver.kt`; the JVM test supplies a fake
 * that records every call.
 */
interface WakeLockDriver {
    /** Take (or, when already held, re-arm the timeout of) the lock. */
    fun acquire(timeoutMs: Long)
    fun release()
    fun isHeld(): Boolean
}

/**
 * The one owner of the background-learning wake lock.
 *
 * Every rule the QA asks for lives here, not in the service:
 *
 *  - **active only** — [apply] holds the lock for a LEARNING step in NORMAL /
 *    BURST / THROTTLE and releases it for COOLDOWN, NONE or a stopped loop;
 *  - **immediate release** — [release] runs in the same call as the Cooldown
 *    decision, the user pause/stop, `onTimeout`, `onDestroy` and the loop's
 *    `finally`;
 *  - **bounded** — every acquire and every re-arm carries [timeoutMs] (10 min);
 *    [apply] re-arms the timeout once per cycle, so a live loop never lets it
 *    expire and a dead process never holds it forever;
 *  - **idempotent** — a second [acquire] while held is a no-op, a [release] of a
 *    lock that is not held is a no-op, and a lock the system dropped on its
 *    timeout is re-acquired on the next active cycle.
 *
 * Pure Kotlin on purpose: `WakeLockPolicyTest` drives this exact class.
 */
class BgWakeLockLease(
    private val driver: WakeLockDriver,
    private val timeoutMs: Long = WakeLockPolicy.TIMEOUT_MS,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    /** True while this lease took the lock and the system still reports it held. */
    private var flag = false

    /** The honest state: our flag AND the driver's own answer (a timeout clears it). */
    val held: Boolean get() = flag && driver.isHeld()

    /** Successful first acquisitions (a renewal is counted in [renewals], not here). */
    var acquisitions: Int = 0
        private set
    var renewals: Int = 0
        private set
    var releases: Int = 0
        private set
    var lastAcquireAtMs: Long = 0L
        private set
    var lastRenewAtMs: Long = 0L
        private set
    var lastReleaseAtMs: Long = 0L
        private set

    /**
     * Take the lock with [timeoutMs]. If it is already held this is a no-op and
     * returns false; if the system dropped it on its timeout, it is taken again.
     */
    fun acquire(): Boolean {
        if (flag && driver.isHeld()) return false
        driver.acquire(timeoutMs)
        flag = true
        acquisitions++
        val now = clock()
        lastAcquireAtMs = now
        lastRenewAtMs = now
        return true
    }

    /**
     * Re-arm the 10-minute timeout on a held lock — called once per cycle so a
     * live loop never lets the timeout fire. A lock that is not held has
     * nothing to renew (returns false).
     */
    fun renew(): Boolean {
        if (!held) return false
        driver.acquire(timeoutMs)
        renewals++
        lastRenewAtMs = clock()
        return true
    }

    /**
     * Release the lock now. Idempotent: releasing what is not held calls the
     * driver zero times. A driver that still holds the lock while our flag is
     * clear (state drift) is released too, so no lock can outlive the lease.
     */
    fun release(): Boolean {
        val was = flag || driver.isHeld()
        flag = false
        if (!was) return false
        driver.release()
        releases++
        lastReleaseAtMs = clock()
        return true
    }

    /**
     * Apply one pass of the loop: [step] is the controller's answer for guard
     * mode [mode]. LEARNING + active mode → acquire (first time) or renew
     * (following cycles); anything else → release immediately.
     *
     * @param loopRunning false when the loop is stopped / cancelled / hosted by an Auto Run
     * @return true when the lock is held after this call
     */
    fun apply(step: BgStep, mode: GuardMode, loopRunning: Boolean = true): Boolean {
        if (!WakeLockPolicy.shouldHold(step, mode, loopRunning)) {
            release()
            return false
        }
        return if (acquire()) true else renew()
    }
}
