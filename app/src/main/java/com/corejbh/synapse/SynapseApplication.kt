package com.corejbh.synapse

import android.app.Application
import com.corejbh.synapse.core.ChatSendCoordinator
import com.corejbh.synapse.core.ChatStore
import com.corejbh.synapse.core.CoreWorker
import com.corejbh.synapse.core.DeviceIds
import com.corejbh.synapse.core.EvalFact
import com.corejbh.synapse.core.FileStateStore
import com.corejbh.synapse.core.HttpLearningRoomFetcher
import com.corejbh.synapse.core.HttpLearningRoomPoster
import com.corejbh.synapse.core.LearningRoomManager
import com.corejbh.synapse.core.LearningRoomStore
import com.corejbh.synapse.core.LearningRoomSyncer
import com.corejbh.synapse.core.LearningScoreManager
import com.corejbh.synapse.core.LearningScoreStore
import com.corejbh.synapse.core.LlamaBlindGrader
import com.corejbh.synapse.core.PrefsKV
import com.corejbh.synapse.core.SynapseCore
import com.corejbh.synapse.core.SynapseEvalProbeCore
import com.corejbh.synapse.core.SynapseLearningRoomEngine
import com.corejbh.synapse.core.SynapseTeacherCore
import com.corejbh.synapse.core.ConfidenceCalibrator
import com.corejbh.synapse.core.TeacherBridge
import com.corejbh.synapse.core.TeacherLog
import com.corejbh.synapse.core.TeacherTelemetry
import com.corejbh.synapse.core.ThermalSample
import com.corejbh.synapse.core.chatReplyStrings
import com.corejbh.synapse.core.chatSendStrings
import com.corejbh.synapse.core.chatTurnRunner
import com.corejbh.synapse.bg.LearningRoomSyncJob
import com.corejbh.synapse.teacher.FallbackTeacher
import com.corejbh.synapse.teacher.JniLlamaRuntime
import com.corejbh.synapse.teacher.LlamaTeacher
import com.corejbh.synapse.teacher.TeacherEngineState
import com.corejbh.synapse.teacher.TeacherHealth
import com.corejbh.synapse.teacher.TeacherModelDownloader
import com.corejbh.synapse.teacher.TeacherModelLibrary
import android.os.Debug
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File

/**
 * Process-wide singletons, so the activity and the background learning service
 * share ONE native engine and ONE worker. Two engines would mean two states and
 * a race the mutex could not fix.
 */
class SynapseApplication : Application() {

    lateinit var core: SynapseCore
        private set
    lateinit var chat: ChatStore
        private set
    lateinit var worker: CoreWorker
        private set

    /**
     * Stage B: the teacher bridge. It shares the one native engine through the
     * worker, and its own store lives in the same `synapse` prefs, so the switch,
     * facts and counters survive a restart.
     */
    lateinit var teacher: TeacherBridge
        private set

    /** Stable per-install id the sync preview compares ('this phone' vs 'the file'). */
    private lateinit var deviceIds: DeviceIds
    val deviceId: String get() = deviceIds.deviceId()

    /**
     * The one-touch Auto Run. It lives on the application, not on a composition:
     * the run is hosted by the foreground service and must survive the activity
     * being swiped away.
     */
    lateinit var autoRun: AutoRunHost
        private set

    /**
     * Stage B follow-up: where the teacher's `.gguf` lives and whether the engine
     * is using it. The Lab card reads both; nothing here starts a load — the
     * first queued case does, on the worker thread.
     */
    lateinit var teacherModels: TeacherModelLibrary
        private set

    /**
     * The in-app model download (v0.6.1): one published artifact, written to
     * `files/models` by [com.corejbh.synapse.teacher.TeacherModelDownloader]. It
     * keeps no state of its own beyond a busy flag; the Lab owns the progress.
     */
    lateinit var teacherDownloads: TeacherModelDownloader
        private set

    lateinit var teacherHealth: TeacherHealth
        private set

    /** The teacher's measurement store (also read by the Lab card). */
    lateinit var teacherTelemetry: TeacherTelemetry
        private set

    /** The engine itself, so the Lab can free the loaded model after an import. */
    lateinit var teacherEngine: LlamaTeacher
        private set

    /**
     * v0.6.9 — Chat sends live here, not in the Chat composable: a tab switch
     * unmounts `ChatScreen`, and a send owned by the composition was cancelled
     * with it (the user bubble stayed, no reply came). The scope outlives both
     * the tab switch and the activity.
     */
    lateinit var chatSends: ChatSendCoordinator
        private set

    /**
     * v0.7.0 — the uncapped Learning Score (`[iq6-20261219]`).
     *
     * Created after the teacher bridge (it reads the bridge's USER_EXPLICIT
     * facts) and the llama teacher (blind Qwen grading). The first run gets a
     * compact 20-item baseline automatically when no score has been recorded yet.
     */
    lateinit var learningScore: LearningScoreManager
        private set

    /**
     * v0.7.1 — `Synapse 학습방` (`GRP·rmxtxmsjt34`) connection: the server key
     * lives only in the app-private prefs (entered through Lab), the cursor and
     * learned ids in `learning_room.json`. Manual from Lab; v0.7.4: automatic from
     * BgLearningService and the 15-minute OS JobScheduler job every 5 minutes
     * (screen on/off and charging no longer matter), with backoff after a failure.
     */
    lateinit var learningRoom: LearningRoomManager
        private set

    private val scoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val roomScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val chatScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate() {
        super.onCreate()
        val kv = PrefsKV(this)
        core = SynapseCore(FileStateStore(this))
        chat = ChatStore(kv)
        worker = CoreWorker(core)
        deviceIds = DeviceIds(kv)

        // The on-device teacher: Qwen 0.5B (a GGUF in files/models) judged through
        // Synapse's own llama.cpp, with the deterministic teacher as the fallback
        // when there is no model, the engine is missing, or a load fails.
        teacherModels = TeacherModelLibrary(applicationContext, kv)
        teacherDownloads = TeacherModelDownloader(directory = { teacherModels.directory() })
        teacherHealth = TeacherHealth()
        teacherTelemetry = TeacherTelemetry(kv)
        val llama = LlamaTeacher(
            runtime = JniLlamaRuntime,
            modelFile = { teacherModels.resolve() },
            health = teacherHealth,
        )
        teacherEngine = llama
        val telemetry = teacherTelemetry
        val engine = FallbackTeacher(
            primary = llama,
            health = teacherHealth,
            onFallback = { telemetry.onFallback() },
        )
        teacher = TeacherBridge.forDevice(
            kv = kv,
            // v0.6.7: the drain runs outside CoreWorker; its short engine touches
            // go through the worker (see SynapseTeacherCore).
            core = SynapseTeacherCore(worker),
            engine = engine,
            telemetry = telemetry,
            calibrator = ConfidenceCalibrator(),
            thermal = { sampleThermal(this) },
            memory = { heapFootprintBytes() },
            health = teacherHealth,
            logLine = { record -> TeacherLog.append(filesDir, System.currentTimeMillis(), record) },
        )
        autoRun = AutoRunHost(this)

        // v0.7.0 — Learning Score: atomic learning_score.json, the engine probe
        // adapter (snapshot → probes → restore, originTag = EVAL) and the blind
        // Qwen grader. The deterministic probe phase runs inside CoreWorker; the
        // Qwen grading runs outside it on the score scope.
        learningScore = LearningScoreManager(
            probe = SynapseEvalProbeCore(core),
            store = LearningScoreStore(File(filesDir, "learning_score.json")),
            facts = { EvalFact.from(teacher.facts()) },
            grader = LlamaBlindGrader(llama),
            thermalTempC = { sampleThermal(this).batteryTempC },
            engineSection = { block -> worker.withCore { _ -> block() } },
            scope = scoreScope,
        )
        scoreScope.launch {
            // First run with no recorded score: the compact 20-item baseline.
            runCatching { learningScore.maybeRunBaseline() }
        }

        // v0.7.1 — Synapse 학습방: atomic cursor + id ledger in
        // learning_room.json; the engine adapter teaches inside one CoreWorker
        // section per item; the server key is never a constant and never logged.
        val roomStore = LearningRoomStore(File(filesDir, "learning_room.json"))
        learningRoom = LearningRoomManager(
            kv = kv,
            store = roomStore,
            syncer = LearningRoomSyncer(
                store = roomStore,
                engine = SynapseLearningRoomEngine(worker, teacher),
            ),
            fetcher = HttpLearningRoomFetcher(),
            scope = roomScope,
            // v0.7.5 — the closed-loop `[SYNAPSE-REPORT]` POST (who Stein, pending
            // until accepted) and the short per-install device id it carries.
            poster = HttpLearningRoomPoster(),
            deviceShortId = { DeviceIds.shortId(deviceIds.deviceId()) },
            // v0.7.4 — a stored key registers the 15-minute OS JobScheduler job;
            // clearing the key cancels it.
            onKeyStateChanged = { has ->
                if (has) LearningRoomSyncJob.schedule(this) else LearningRoomSyncJob.cancel(this)
            },
        )
        // v0.7.4 — app start: register the OS 15-minute job when a key is stored,
        // and offer one background sync right away so new room posts are collected
        // even with BgLearningService off (the 5-minute/backoff schedule still applies).
        if (learningRoom.hasKey) {
            LearningRoomSyncJob.schedule(this)
            runCatching { learningRoom.maybeBackgroundSync(charging = false, idle = false) }
        }

        // v0.6.9: Chat sends run on the application scope and write to ChatStore
        // whether or not ChatScreen is mounted. The reply policy's sentences and
        // the fallback/echo lines come from the same string resources.
        val sentences = chatReplyStrings(applicationContext)
        chatSends = ChatSendCoordinator(
            chat = chat,
            scope = chatScope,
            strings = chatSendStrings(applicationContext),
            runner = chatTurnRunner(core, worker, teacher, teacherEngine, sentences),
        )
    }

    override fun onTerminate() {
        scoreScope.cancel()
        roomScope.cancel()
        super.onTerminate()
    }

    /**
     * Frees the loaded model so the next queued case loads the file that is on
     * disk now (after an import, a download, or a model copied in by hand).
     *
     * @param warmUp load the file immediately instead of leaving it to the next
     *   case. Used right after a download or an import completes, so the Lab's
     *   `engine state` row reads `MODEL_READY` at the moment the progress bar
     *   disappears — blocking for the load, so callers pass true only from a
     *   worker thread.
     */
    fun reloadTeacherModel(warmUp: Boolean = false): TeacherEngineState {
        teacherEngine.close()
        teacherHealth.markMissing("model freed — the next case loads it again")
        if (!warmUp) return teacherHealth.state
        return teacherEngine.preload()
    }

    companion object {
        fun of(context: Context): SynapseApplication =
            context.applicationContext as SynapseApplication

        /**
         * Java heap + native heap, in bytes.
         *
         * A teacher model is `mmap`'d outside the Java heap, so the Java number
         * alone would report "no change" while the phone's memory went up by the
         * model. The native allocated size is the part the teacher actually
         * adds; both are reported together so the Lab's `mem a→b MB` moves.
         */
        fun heapFootprintBytes(): Long {
            val rt = Runtime.getRuntime()
            val java = rt.totalMemory() - rt.freeMemory()
            val native = runCatching { Debug.getNativeHeapAllocatedSize() }.getOrDefault(0L)
            return java + native
        }

        /**
         * Thermal + battery sample, API guarded: < 29 returns thermal status -1.
         *
         * Stage A also reports whether the phone is charging and whether the
         * screen is on, because the burst duty cycle is only allowed while the
         * phone is calm (charging or dark) — see ThermalGuard.burstAllowed.
         */
        fun sampleThermal(context: Context): ThermalSample {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            val status = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                pm?.currentThermalStatus ?: -1
            } else {
                -1
            }
            // isInteractive needs no permission; an unknown value counts as "on"
            // so a missing reading can never unlock a burst.
            val screenOn = pm?.isInteractive ?: true
            val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val tenths = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
                ?: Int.MIN_VALUE
            val temp = if (tenths == Int.MIN_VALUE) Float.NaN else tenths / 10f
            val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
            val pct = if (level >= 0 && scale > 0) level * 100 / scale else -1
            val plugged = intent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
            val battStatus = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            val charging = plugged != 0 ||
                battStatus == BatteryManager.BATTERY_STATUS_CHARGING ||
                battStatus == BatteryManager.BATTERY_STATUS_FULL
            return ThermalSample(
                thermalStatus = status,
                batteryTempC = temp,
                batteryLevelPct = pct,
                charging = charging,
                screenOn = screenOn,
            )
        }
    }
}
