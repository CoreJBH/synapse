package com.corejbh.synapse.bg

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.corejbh.synapse.BuildConfig
import com.corejbh.synapse.MainActivity
import com.corejbh.synapse.R
import com.corejbh.synapse.SynapseApplication
import com.corejbh.synapse.core.BgCycle
import com.corejbh.synapse.core.CoreWorker
import com.corejbh.synapse.core.GuardDecision
import com.corejbh.synapse.core.GuardMode
import com.corejbh.synapse.core.GuardStateMachine
import com.corejbh.synapse.core.NotificationPalette
import com.corejbh.synapse.core.ThermalSample
import com.corejbh.synapse.core.formatBgLearnLine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

/**
 * Background auto-learning with a thermal / battery guard.
 *
 * The service owns the duty cycle, never the engine: every native call goes
 * through the process-wide [CoreWorker], so it can never overlap Chat, Lab or a
 * one-touch Auto Run. The guard decides between:
 *
 *   NORMAL    100 ms run / 200 ms rest
 *   THROTTLE   20 ms run / 800 ms rest
 *   PAUSE     checkpoint (atomic save), notification "Cooldown", poll every 5 s
 *             and resume by itself as soon as the phone cools down or charges
 *
 * The one-line notification shows Idle / Learning / Cooldown and carries a
 * Pause/Resume action. Each cycle and each transition is appended to
 * `filesDir/bg_learn.log` with app version, seed, thermal status, battery
 * temperature, pause reason and the teach/recall result.
 */
class BgLearningService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: Job? = null
    private val machine = GuardStateMachine()
    private var cycleIndex = 0
    private var userPaused = false
    private var lastMode: GuardMode? = null
    private var lastCycle: BgCycle? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopLoop()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_PAUSE -> {
                userPaused = true
                publish(NotificationPalette.STATE_COOLDOWN, getString(R.string.bg_paused_by_user))
            }
            ACTION_RESUME -> {
                userPaused = false
            }
            else -> {
                startInForeground()
                startLoop()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        stopLoop()
        scope.cancel()
        super.onDestroy()
    }

    // ------------------------------------------------------------- the loop
    private fun startLoop() {
        if (job?.isActive == true) return
        job = scope.launch {
            while (isActive) {
                val app = SynapseApplication.of(this@BgLearningService)
                val sample = SynapseApplication.sampleThermal(this@BgLearningService)
                val decision = machine.update(sample)
                val transition = decision.mode != lastMode
                lastMode = decision.mode

                if (userPaused) {
                    publish(NotificationPalette.STATE_COOLDOWN, getString(R.string.bg_paused_by_user))
                    if (transition) appendLog(app.worker, sample, decision, "pause", "user")
                    delay(PAUSE_POLL_MS)
                    continue
                }

                when (decision.mode) {
                    GuardMode.PAUSE -> {
                        publish(NotificationPalette.STATE_COOLDOWN, decision.reason)
                        // Atomic checkpoint before the loop goes quiet.
                        app.worker.withCore { core -> core.save() }
                        if (transition || cycleIndex % 30 == 0) {
                            appendLog(app.worker, sample, decision, "pause", decision.reason)
                        }
                        delay(PAUSE_POLL_MS)
                    }
                    else -> {
                        publish(
                            NotificationPalette.STATE_LEARNING,
                            "run ${decision.runMs} ms · rest ${decision.restMs} ms",
                        )
                        if (transition && machine.resumedAtMs > 0) {
                            appendLog(app.worker, sample, decision, "resume", "", machine.resumedAtMs)
                        }
                        runCycle(app.worker, decision)
                        delay(decision.restMs)
                    }
                }
            }
        }
    }

    private fun stopLoop() {
        job?.cancel()
        job = null
    }

    private suspend fun runCycle(worker: CoreWorker, decision: GuardDecision) {
        val app = SynapseApplication.of(this)
        val started = System.currentTimeMillis()
        var serial = -1
        var hits = 0
        var total = 0
        val teachNow = cycleIndex % TEACH_EVERY == 0
        worker.withCore { core ->
            val budgetNs = decision.runMs * 1_000_000L
            var t0 = System.nanoTime()
            core.setStimulus(FACTS[cycleIndex % FACTS.size])
            while (System.nanoTime() - t0 < budgetNs) {
                core.step(20)
            }
            if (teachNow) {
                serial = core.teach(FACTS[cycleIndex % FACTS.size])
                for (cue in CUES) {
                    total++
                    core.recall(cue)
                    if (core.lastSerial() == serial) hits++
                }
                core.save()
            }
        }
        val cycle = if (teachNow) BgCycle(serial, hits, total) else null
        lastCycle = cycle ?: lastCycle
        val sample = SynapseApplication.sampleThermal(app)
        appendLog(worker, sample, decision, "", "", 0, cycle, started)
        cycleIndex++
    }

    // -------------------------------------------------------- notifications
    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java)
        val ch = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.bg_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        )
        ch.description = getString(R.string.bg_channel_desc)
        ch.setShowBadge(false)
        nm.createNotificationChannel(ch)
    }

    private fun buildNotification(state: String, detail: String): Notification {
        val color = NotificationPalette.colorFor(state)
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val toggle = if (userPaused) ACTION_RESUME else ACTION_PAUSE
        val toggleLabel = if (userPaused) getString(R.string.bg_resume) else getString(R.string.bg_pause)
        val toggleIntent = PendingIntent.getService(
            this, 1, Intent(this, BgLearningService::class.java).setAction(toggle),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_synapse)
            .setContentTitle(getString(R.string.bg_notification_title, state))
            .setContentText(detail)
            // Colorized like PocketCore's node card, one step further towards
            // cyan: the system paints the whole card with this colour and puts
            // its own white text on top, so Learning glows deep teal while
            // Idle / Cooldown stays on a dark cyan-slate. Colors and the
            // white-text contrast are pinned by NotificationPaletteTest.
            .setColorized(true)
            .setColor(color)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(open)
            .addAction(0, toggleLabel, toggleIntent)
            .build()
    }

    private fun publish(state: String, detail: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, buildNotification(state, detail))
    }

    private fun startInForeground() {
        val n = buildNotification(NotificationPalette.STATE_IDLE, getString(R.string.bg_starting))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, n)
        }
    }

    // ---------------------------------------------------------------- log
    private fun appendLog(
        worker: CoreWorker,
        sample: ThermalSample,
        decision: GuardDecision,
        event: String,
        reason: String,
        resumedAtMs: Long = 0,
        cycle: BgCycle? = null,
        atMs: Long = System.currentTimeMillis(),
    ) {
        val seed = runCatching { worker.core.seed() }.getOrDefault(0)
        val version = "${BuildConfig.VERSION_NAME}(${BuildConfig.VERSION_CODE})"
        val d = if (reason.isNotEmpty() && decision.mode != GuardMode.PAUSE) {
            decision.copy(reason = reason)
        } else {
            decision
        }
        val line = formatBgLearnLine(
            atMs = atMs,
            appVersion = version,
            seed = seed,
            sample = sample,
            decision = d,
            cycleIndex = cycleIndex,
            cycle = cycle,
            event = event,
            resumedAtMs = resumedAtMs,
        )
        val file = File(filesDir, LOG_NAME)
        try {
            if (file.length() > LOG_MAX_BYTES) {
                val old = File(filesDir, "$LOG_NAME.1")
                old.delete()
                file.renameTo(old)
            }
            file.appendText(line + "\n")
        } catch (t: Throwable) {
            // Logging must never take the service down.
        }
    }

    companion object {
        const val CHANNEL_ID = "synapse_bg_learn"
        const val NOTIFICATION_ID = 4101
        const val LOG_NAME = "bg_learn.log"
        const val LOG_MAX_BYTES = 256 * 1024
        const val PAUSE_POLL_MS = 5_000L
        const val TEACH_EVERY = 5

        const val ACTION_START = "com.corejbh.synapse.bg.START"
        const val ACTION_PAUSE = "com.corejbh.synapse.bg.PAUSE"
        const val ACTION_RESUME = "com.corejbh.synapse.bg.RESUME"
        const val ACTION_STOP = "com.corejbh.synapse.bg.STOP"

        /** The small corpus the background loop rehearses, one fact per cycle. */
        val FACTS = listOf(
            "내 강아지 이름은 콩이야",
            "우리 집 고양이는 나비야",
            "오늘 회의는 세 시에 시작해",
            "비트코인은 21백만 개까지만 발행돼",
            "서울 지하철 2호선은 순환선이야",
        )
        val CUES = listOf("강아지 이름이 뭐야?", "고양이 이름", "회의 몇 시야")

        fun intent(context: Context, action: String): Intent =
            Intent(context, BgLearningService::class.java).setAction(action)
    }
}
