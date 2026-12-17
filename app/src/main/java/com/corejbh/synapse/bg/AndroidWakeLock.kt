package com.corejbh.synapse.bg

import android.content.Context
import android.os.PowerManager
import com.corejbh.synapse.core.WakeLockDriver
import com.corejbh.synapse.core.WakeLockPolicy

/**
 * The one real `PowerManager.WakeLock` behind
 * [com.corejbh.synapse.core.BgWakeLockLease] (v0.6.3).
 *
 * `PARTIAL_WAKE_LOCK` keeps the CPU running while the screen is off, which is
 * the state a pocketed phone is in when deep sleep would otherwise stall the
 * background learning loop. It is **not** reference counted: the lease already
 * makes every acquire/release idempotent, and a miscounted reference is a lock
 * that outlives its loop. Every acquire carries the lease's timeout
 * ([WakeLockPolicy.TIMEOUT_MS]), re-armed once per cycle, so a process killed
 * without `onDestroy` cannot leave the CPU awake forever.
 *
 * The tag is [WakeLockPolicy.TAG] = `Synapse:BgLearning`, which is what
 * `dumpsys power` shows next to the held lock when Kaya checks the battery
 * guard on a device.
 */
class AndroidWakeLockDriver(context: Context) : WakeLockDriver {

    private val lock: PowerManager.WakeLock =
        (context.applicationContext.getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WakeLockPolicy.TAG)
            .apply { setReferenceCounted(false) }

    override fun acquire(timeoutMs: Long) {
        lock.acquire(timeoutMs)
    }

    override fun release() {
        if (lock.isHeld) lock.release()
    }

    override fun isHeld(): Boolean = lock.isHeld
}
