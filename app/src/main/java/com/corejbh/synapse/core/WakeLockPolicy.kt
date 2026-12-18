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
 * **v0.6.4 — the generation guard (Kaya's finding).** `setReferenceCounted(false)`
 * means one `release()` drops the lock however many times it was acquired, so the
 * app must know *whose* lock it is releasing. It did not: a late `finally` from a
 * cycle that had already been released could run after the next cycle acquired,
 * and drop the new lock (`OFF → ON` race: the CPU sleeps between two cycles that
 * both believe they hold it).
 *
 * Every acquisition now carries a [WakeToken] naming its generation, and the
 * lease only accepts a release from the generation that currently holds:
 *
 * ```
 * cycle A: token 1 ─┐
 * guard pauses ────┴─ release(token 1)          → released
 * resume: acquire → token 2                      → held
 * cycle A's finally: release(token 1)            → stale, ignored (counted)
 * ```
 *
 * A stale release is never silently a no-op — [staleReleases] counts it, so
 * `bg_learn.log` can show how often the race actually fired on a phone. The one
 * escape is [releaseAll], which ignores generations on purpose: a stop, a
 * destroy or a service timeout must never leave the CPU awake because the token
 * that would have freed it has gone out of scope.
 *
 * Pure Kotlin on purpose: `WakeLockPolicyTest` drives this exact class.
 */

/**
 * Proof of ownership for one acquisition. Two tokens are the same owner only when
 * their generations are equal; a token from a previous cycle matches nothing.
 */
@JvmInline
value class WakeToken(val generation: Long) {
    /** True for "no token" (the default/null-ish value), never a real owner. */
    val none: Boolean get() = generation == 0L
}

class BgWakeLockLease(
    private val driver: WakeLockDriver,
    private val timeoutMs: Long = WakeLockPolicy.TIMEOUT_MS,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    /** Every state change below happens inside this monitor. */
    private val monitor = Any()

    /** The last generation handed out. 0 means "never issued"; only ever increases. */
    private var generation: Long = 0L

    /** The generation that owns the lock right now; 0 means nobody does. */
    @Volatile
    private var heldGeneration: Long = 0L

    /** The honest state: a live owner AND the system still reports the lock held. */
    val held: Boolean get() = heldGeneration != 0L && driver.isHeld()

    /** Successful first acquisitions (a renewal is counted in [renewals], not here). */
    @Volatile
    var acquisitions: Int = 0
        private set
    @Volatile
    var renewals: Int = 0
        private set
    @Volatile
    var releases: Int = 0
        private set

    /**
     * Releases refused because their token belonged to an older generation — the
     * `OFF → ON` race, counted instead of swallowed. Kaya reads this on a device.
     */
    @Volatile
    var staleReleases: Int = 0
        private set

    @Volatile
    var lastAcquireAtMs: Long = 0L
        private set
    @Volatile
    var lastRenewAtMs: Long = 0L
        private set
    @Volatile
    var lastReleaseAtMs: Long = 0L
        private set

    /** The generation that currently owns the lock, for logs and tests. 0 = none. */
    val heldGenerationOrZero: Long get() = heldGeneration

    /**
     * The token of the generation that owns the lock **right now**; null when the
     * lock is free.
     *
     * Needed because [renew] can have to re-take a lock the system dropped, which
     * issues a new generation: the owner that asked is no longer the owner the
     * lease holds, and a caller that kept its old token would hold a token that
     * can never release the lock.
     */
    val token: WakeToken?
        get() = heldGeneration.let { if (it == 0L) null else WakeToken(it) }

    /**
     * Take the lock with [timeoutMs] and return this acquisition's token.
     *
     * Returns null when the lock is already held by a live owner (this call is
     * then a no-op: the existing owner keeps its token). A lock the system
     * dropped on its timeout is not "held", so it is taken again under a **new**
     * generation — reusing the old number would let a token issued before the
     * timeout release the new lock.
     */
    fun acquire(): WakeToken? = synchronized(monitor) {
        if (heldGeneration != 0L && driver.isHeld()) return null
        val next = ++generation
        driver.acquire(timeoutMs)
        heldGeneration = next
        acquisitions++
        val now = clock()
        lastAcquireAtMs = now
        lastRenewAtMs = now
        WakeToken(next)
    }

    /**
     * Re-arm the 10-minute timeout — only the current owner may.
     *
     * A token from another generation returns false and changes nothing; a lock
     * the system has already dropped is taken again under a new generation (the
     * old token is not resurrected).
     */
    fun renew(token: WakeToken): Boolean = synchronized(monitor) {
        if (token.none || token.generation != heldGeneration) return false
        if (!driver.isHeld()) {
            val next = ++generation
            driver.acquire(timeoutMs)
            heldGeneration = next
            acquisitions++
            lastAcquireAtMs = clock()
            lastRenewAtMs = lastAcquireAtMs
            return true
        }
        driver.acquire(timeoutMs)
        renewals++
        lastRenewAtMs = clock()
        return true
    }

    /**
     * Release the lock now, if [token] is its owner.
     *
     * A token from an older generation (a `finally` that ran after the loop moved
     * on) is refused and counted in [staleReleases]: the new owner's lock is not
     * the old owner's to drop.
     */
    fun release(token: WakeToken): Boolean = synchronized(monitor) {
        if (token.generation != heldGeneration) {
            staleReleases++
            return false
        }
        heldGeneration = 0L
        if (driver.isHeld()) driver.release()
        releases++
        lastReleaseAtMs = clock()
        return true
    }

    /**
     * Release whatever is held, whatever generation holds it.
     *
     * The stop / `onDestroy` / `onTimeout` path. A generation guard that cannot be
     * bypassed would be a lock that outlives the loop whenever the owning token
     * has gone out of scope, which is worse than the race it fixes.
     */
    fun releaseAll(): Boolean = synchronized(monitor) {
        val was = heldGeneration != 0L || driver.isHeld()
        heldGeneration = 0L
        if (!was) return false
        if (driver.isHeld()) driver.release()
        releases++
        lastReleaseAtMs = clock()
        return true
    }

    /**
     * Apply one pass of the loop: [step] is the controller's answer for guard
     * mode [mode]. LEARNING + active mode → keep/refresh the lock (renew our own
     * generation, or acquire one); anything else → release **our** generation and
     * leave another cycle's lock alone.
     *
     * @param loopRunning false when the loop is stopped / cancelled / hosted by an Auto Run
     * @param current the token this cycle holds from its previous pass, if any
     * @return the token the caller must keep and hand back on its next pass (null
     *   when the lock is not held, or when it is held by another generation)
     */
    fun apply(
        step: BgStep,
        mode: GuardMode,
        loopRunning: Boolean = true,
        current: WakeToken? = null,
    ): WakeToken? {
        if (!WakeLockPolicy.shouldHold(step, mode, loopRunning)) {
            // Own generation → release it; someone else's → leave it (their cycle
            // will release it); no token at all → nothing to protect, so free it.
            if (current == null) releaseAll() else release(current)
            return null
        }
        if (current != null && renew(current)) return token
        return acquire()
        return acquire()
    }
}
