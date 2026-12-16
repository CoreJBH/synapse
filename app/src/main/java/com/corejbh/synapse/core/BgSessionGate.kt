package com.corejbh.synapse.core

/**
 * One `onStartCommand` session: the service startId the OS handed us plus a
 * generation counter that tells two sessions with the same startId apart.
 */
data class BgSession(val generation: Long, val startId: Int)

/**
 * The OFF -> ON race guard for [com.corejbh.synapse.bg.BgLearningService].
 *
 * `Service.stopSelf()` (no argument) stops the service no matter what arrived
 * since. A user pause starts a slow checkpoint on `Dispatchers.IO`, and if the
 * user flips the switch back ON before that checkpoint finishes, the old
 * pause's `stopSelf()` (and its final card sweep) used to kill the brand-new
 * session and wipe its notification.
 *
 * Every `onStartCommand` opens a session with [begin]. An exit path may only
 * remove the card and call `stopSelf(startId)` while its own session is still
 * the latest one — [claimStop] checks and marks the claim atomically, so a
 * newer START always wins and the stale exit becomes a no-op.
 *
 * Pure Kotlin (no Android), so `BgSessionGateTest` exercises the same gate the
 * service runs on the phone.
 */
class BgSessionGate {

    private var generation: Long = 0L
    private var current: BgSession? = null
    private var stopClaimed: Boolean = false

    /**
     * Record a new `onStartCommand`. Returns the token this session must carry
     * into its exit paths. Synchronized: commands arrive on the main thread,
     * while an older exit checks its token from `Dispatchers.IO`.
     */
    @Synchronized
    fun begin(startId: Int): BgSession {
        generation++
        val session = BgSession(generation, startId)
        current = session
        stopClaimed = false
        return session
    }

    /**
     * Atomically claim the right to stop the service for this session. Only the
     * newest session may claim it, and only once: a stale exit (an OFF whose
     * checkpoint raced an ON) gets `false` and must not touch the card and must
     * not call `stopSelf`.
     *
     * Also tells whether [session] is still the newest one (`true` = current).
     */
    @Synchronized
    fun claimStop(session: BgSession): Boolean {
        if (current != session) return false
        if (stopClaimed) return false
        stopClaimed = true
        return true
    }

    /** True while [session] is still the newest session. */
    @Synchronized
    fun isCurrent(session: BgSession): Boolean = current == session
}
