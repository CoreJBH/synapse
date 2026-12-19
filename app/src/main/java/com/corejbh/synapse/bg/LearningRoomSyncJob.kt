package com.corejbh.synapse.bg

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import com.corejbh.synapse.SynapseApplication

/**
 * v0.7.4 — the OS 15-minute job that wakes `Synapse 학습방` sync even when the
 * app is closed or background learning is OFF.
 *
 * `androidx.work:work-runtime-ktx` is not a dependency of this project (and the
 * offline build has no cache for it), so this uses the Android SDK's own
 * `JobScheduler` + `JobService`:
 *  - id [JOB_ID], periodic every [PERIOD_MS] (15 minutes, the platform minimum);
 *  - required network: `NETWORK_TYPE_ANY`;
 *  - `setPersisted(true)` so the job survives a reboot
 *    (`RECEIVE_BOOT_COMPLETED` in the manifest);
 *  - one job only: if the pending job already has the same period, network and
 *    persisted flag it is left alone so the timer is not restarted on every
 *    app start.
 *
 * Registered from `SynapseApplication.onCreate()` and
 * `LearningRoomManager.saveServerKey()` when a server key is stored, and
 * cancelled when the key is cleared. [LearningRoomSyncJobService.onStartJob]
 * calls the same `maybeBackgroundSync(charging = false, idle = false)` the
 * Wake-Sleep cycle end uses, so the 5-minute minimum and the failure backoff
 * still apply; a job that lands inside the minimum ends at once.
 */
object LearningRoomSyncJob {

    const val JOB_ID = 4105

    /** 15 minutes — `JobInfo.Builder.setPeriodic` minimum on Android. */
    const val PERIOD_MS = 15 * 60_000L

    @Suppress("DEPRECATION")
    fun schedule(context: Context) {
        val app = context.applicationContext
        val scheduler = app.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
        val existing = runCatching { scheduler.getPendingJob(JOB_ID) }.getOrNull()
        if (existing != null &&
            existing.intervalMillis == PERIOD_MS &&
            existing.networkType == JobInfo.NETWORK_TYPE_ANY &&
            existing.isPersisted
        ) {
            return
        }
        val info = JobInfo.Builder(
            JOB_ID,
            ComponentName(app, LearningRoomSyncJobService::class.java),
        )
            .setPeriodic(PERIOD_MS)
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setPersisted(true)
            .build()
        runCatching { scheduler.schedule(info) }
    }

    fun cancel(context: Context) {
        val scheduler = context.applicationContext
            .getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
        runCatching { scheduler.cancel(JOB_ID) }
    }
}

/**
 * The `JobService` behind [LearningRoomSyncJob]. `onStartJob` runs on the main
 * thread: it only asks the manager for a background sync (which launches on the
 * manager's IO scope and applies the 5-minute/backoff decision) and reports
 * `jobFinished` when that job completes. No report and no state write happens
 * here — the manager owns both.
 */
class LearningRoomSyncJobService : JobService() {

    override fun onStartJob(params: JobParameters): Boolean {
        val app = application as? SynapseApplication ?: return false
        val manager = runCatching { app.learningRoom }.getOrNull() ?: return false
        if (!manager.hasKey) return false
        val job = manager.maybeBackgroundSync(charging = false, idle = false) ?: return false
        job.invokeOnCompletion { jobFinished(params, false) }
        return true
    }

    /** A periodic job is not rescheduled on stop; the next period comes on its own. */
    override fun onStopJob(params: JobParameters): Boolean = false
}
