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
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import com.corejbh.synapse.BuildConfig
import com.corejbh.synapse.MainActivity
import com.corejbh.synapse.R
import com.corejbh.synapse.AppExit
import com.corejbh.synapse.SynapseApplication
import com.corejbh.synapse.core.BgCard
import com.corejbh.synapse.core.BgCommand
import com.corejbh.synapse.core.BgCycleGuard
import com.corejbh.synapse.core.BgLearningController
import com.corejbh.synapse.core.BgProgress
import com.corejbh.synapse.core.BgProgressBoard
import com.corejbh.synapse.core.BgRunHandoff
import com.corejbh.synapse.core.RunHandoff
import com.corejbh.synapse.core.BgSession
import com.corejbh.synapse.core.BgSessionGate
import com.corejbh.synapse.core.BgStep
import com.corejbh.synapse.core.BgTeacherDrain
import com.corejbh.synapse.core.BgWakeLockLease
import com.corejbh.synapse.core.CoreWorker
import com.corejbh.synapse.core.GuardDecision
import com.corejbh.synapse.core.GuardMode
import com.corejbh.synapse.core.GuardStateMachine
import com.corejbh.synapse.core.LearningCommandPlan
import com.corejbh.synapse.core.LearningScoreBoard
import com.corejbh.synapse.core.LearningScoreFormat
import com.corejbh.synapse.core.LearningScoreManager
import com.corejbh.synapse.core.NotificationPalette
import com.corejbh.synapse.core.SelfQuizBoard
import com.corejbh.synapse.core.SelfQuizRunner
import com.corejbh.synapse.core.SynapseCore
import com.corejbh.synapse.core.ThermalSample
import com.corejbh.synapse.core.WakeLockPolicy
import com.corejbh.synapse.core.WakeSleep
import com.corejbh.synapse.core.WakeToken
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
 *   NORMAL    a look every 30 s
 *   BURST     a look every 5 s   (charging or screen off, cool, battery >= 30 % or
 *             charging — see ThermalGuard.burstAllowed)
 *   THROTTLE  a look every 60 s
 *   PAUSE     checkpoint (atomic save), notification "Cooldown", a look every 30 s
 *             and resume by itself as soon as the phone cools down or charges
 *
 * A look costs one thermal sample and one hash of the engine state. The state is
 * written only when that hash moved, and the CPU is let go to sleep between looks
 * unless the model is at work. Until 0.8.0 a cycle spent 100-400 ms stepping the
 * network with nothing to learn, taught the same five example sentences for ever
 * and wrote ~600 KB every fifth cycle; HANDOFF 5v has what that did to the user's
 * own memories. Since 0.9.0 the learning itself is [SelfQuizRunner]'s, in BURST only.
 *
 * The one-line notification shows Idle / Learning / Cooldown. Who is allowed to
 * say what in that card is [BgLearningController]'s decision, and the two
 * pauses are deliberately different:
 *
 *  - **the user's pause** (the card's Pause button, or the Lab toggle off) turns
 *    the whole thing off: `stopForeground(STOP_FOREGROUND_REMOVE)` +
 *    `NotificationManager.cancel()` + `stopSelf()` in the same step, with the
 *    switch persisted off, so no guard auto-resume and no sticky restart can
 *    bring the card back. Only the user turning it on again starts it.
 *  - **the guard's pause** (thermal / battery) keeps the card in "Cooldown" and
 *    resumes on its own, because the user's switch is still on.
 *
 * Race guard: an OFF whose checkpoint is slow must never stop the ON that came
 * after it. Every `onStartCommand` opens a session token in [BgSessionGate], and
 * the exit path only hides the card and calls `stopSelf(startId)` while its own
 * token is still the newest one. The service type is `specialUse`, not
 * `dataSync` (which Android 15+ hard-caps at 6 h per 24 h).
 *
 * **The Auto Run host.** The one-touch run used to live only in the activity's
 * coroutine, so it had no card and a swipe of the task killed it. `ACTION_RUN`
 * lends this service's foreground slot and card to a run: the engine belongs to
 * the run, so the learning loop is stopped (it must never step between the run's
 * `withCore` calls and pollute its bench or recall numbers), and the card says
 * "Auto Run" with no Pause action (pausing learning is not a way to pause a run).
 * `ACTION_RUN_END` hands the card back to background learning if the user's
 * switch is still on, and takes it away otherwise — see [BgRunHandoff]. While
 * the run hosts, a learning command may only write the user's switch: the card,
 * the service and the checkpoint all wait for `ACTION_RUN_END` (see
 * [LearningCommandPlan] — an OFF mid-run must not kill the run's own card).
 *
 * Each cycle and each transition is appended to `filesDir/bg_learn.log` with app
 * version, seed, thermal status, battery temperature and pause reason.
 *
 * **v0.6.3 — the wake lock.** A phone in a pocket deep-sleeps within seconds and
 * freezes this loop with it, so while there is work under way (a cycle, or a
 * teacher drain or a quiz that outlives it) the service holds a `PARTIAL_WAKE_LOCK` named
 * `Synapse:BgLearning` through [BgWakeLockLease]. Between cycles with nothing to do
 * it is released (0.8.0): a sleeping phone is the point. It is also released in the same
 * cycle the guard returns Cooldown (thermal / battery), on a user pause or stop,
 * on `onTimeout`, on `onDestroy`, after a cycle that threw, and in the loop's
 * `finally` — and re-acquired when the loop resumes. Every acquire carries a
 * 10-minute timeout, re-armed each cycle, so a killed process cannot leak it.
 */
class BgLearningService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /**
     * Checkpoint + log line on the way out, on its own scope: the card has to go
     * away in the command itself (main thread), while the atomic save is still
     * allowed to finish before `stopSelf()`.
     */
    private val exitScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var job: Job? = null
    /** True between `startForeground()` and the card being removed. */
    private var foreground = false

    /**
     * True while the card is lent to an Auto Run (`ACTION_RUN` .. `ACTION_RUN_END`).
     * The learning loop stays stopped for the whole time, because the run owns the
     * engine and its own numbers have to stay clean.
     *
     * v0.6.7: volatile — the background drain job reads it on `Dispatchers.IO` to
     * abort after a judge that was already in flight when the run took the card.
     */
    @Volatile
    private var runHost = false

    /**
     * Set before the card is taken away, so the loop on its own thread cannot
     * paint one back over the cancel. Volatile: read from `Dispatchers.Default`,
     * written from the main thread.
     */
    @Volatile
    private var stopping = false

    /**
     * True when the user switched learning OFF while a run owned the card. The
     * switch was recorded then; the card, the `stopSelf()` and the checkpoint are
     * written at `ACTION_RUN_END` ([endRun]), which is the only place the engine
     * is safe to save — see [LearningCommandPlan]. Main thread only (every
     * `onStartCommand` and [endRun] arrive there).
     */
    private var pendingUserPause = false
    private val machine = GuardStateMachine()
    private lateinit var controller: BgLearningController

    /** v0.6.3: the one PARTIAL_WAKE_LOCK (Synapse:BgLearning), held only while learning. */
    private lateinit var wakeLock: BgWakeLockLease

    /**
     * v0.6.4: the wake-lock generation this cycle owns, carried from `cycleOnce`
     * to the release paths. A late `finally` from an earlier cycle holds an older
     * token, and `BgWakeLockLease.release` refuses it (and counts it) instead of
     * dropping the lock the current cycle just took. Written from the loop's
     * thread, cleared from the main thread on stop / destroy.
     */
    @Volatile
    private var cycleToken: WakeToken? = null

    /** Written by the loop thread; read from the drain thread for the log line. */
    @Volatile
    private var cycleIndex = 0

    /** `stateHash` of the engine state last written by this loop; null before the first write. */
    private var savedHash: Long? = null

    /**
     * v0.6.7 — the Wake-Sleep teacher drain runs here, on its own job and off
     * `CoreWorker`, so a tens-of-seconds Qwen judge cannot hold up the cycle
     * counter (the device's `#12` stall). One drain at a time.
     */
    private lateinit var teacherDrain: BgTeacherDrain

    /** 0.9.0 — the self-quiz, on its own job for the same reason. */
    private lateinit var selfQuiz: SelfQuizRunner

    /** The guard's newest answer, for the quiz to read before every question. */
    @Volatile
    private var guardNow: Pair<GuardMode, Boolean> = GuardMode.PAUSE to false

    /**
     * v0.6.6 — the thermal hold last published for the teacher drain (`"THROTTLE"`
     * / `"PAUSE"` / `""`). Loop thread only; kept so one transition writes one
     * `teacher-drain-paused` line instead of one per cycle.
     */
    private var lastDrainHold: String = ""

    /** OFF -> ON race guard: only the newest start session may stop the service. */
    private val gate = BgSessionGate()

    /**
     * v0.7.0 — the uncapped Learning Score: its composite fills the card detail
     * (`학습 점수 142 · …`) and the background auto-eval is offered at the end of
     * a Wake-Sleep cycle (charging + idle + state hash changed, max 2/day).
     */
    private lateinit var learningScore: LearningScoreManager

    /** Last card line, so a committed evaluation can repaint the card immediately. */
    @Volatile
    private var lastCardState: String = ""
    @Volatile
    private var lastCardDetail: String = ""

    /** Registered on [LearningScoreBoard]; fires after every committed evaluation. */
    private val scoreObserver: () -> Unit = { mainHandler.post { refreshCard() } }

    /** The newest `onStartCommand` session (generation + startId), swapped as one reference. */
    @Volatile
    private var session: BgSession? = null

    /** Main-thread serialization for the final card sweep + `stopSelf(startId)`. */
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onCreate() {
        super.onCreate()
        createChannel()
        // The persisted switch is the only memory that survives process death,
        // and it is what tells a sticky restart apart from a user pause.
        controller = BgLearningController(BgLearningSwitch.isEnabled(this))
        wakeLock = BgWakeLockLease(AndroidWakeLockDriver(this))
        // v0.6.7 — the background teacher drain: single-flight on Dispatchers.IO.
        val app = SynapseApplication.of(this)
        teacherDrain = BgTeacherDrain(
            scope = scope,
            pending = { app.teacher.pendingCount() },
            teacherEnabled = { app.teacher.teacherEnabled },
            usesModel = { app.teacherModels.resolve() != null && app.teacherEngine.usable },
            drain = { abort -> app.teacher.drain(WakeSleep.BATCH, abort) },
            onDraining = { active ->
                // Both surfaces: the Lab row / Auto Run panel read the board, the
                // teacher block reads the bridge snapshot.
                BgProgressBoard.onDraining(active)
                runCatching { app.teacher.noteDraining(active) }
            },
            onResult = { decision, _, batch ->
                val sample = runCatching { SynapseApplication.sampleThermal(this) }
                    .getOrElse { ThermalSample(-1, Float.NaN, -1) }
                appendLog(
                    app.worker, sample, decision, "teacher",
                    "drain judged=${batch.judged} applied=${batch.applied} quarantined=${batch.quarantined}",
                )
            },
        )
        selfQuiz = SelfQuizRunner(
            scope = scope,
            quiz = app.selfQuiz,
            writer = app::quizWriter,
            // Half a gigabyte is not kept in memory for a question an hour from now.
            unload = { if (!teacherDrain.active) app.teacherEngine.close() },
            guard = { guardNow },
            onRunEnd = { questions ->
                if (questions > 0) logQuiz(app, questions)
                mainHandler.post { refreshCard() }
            },
        )
        learningScore = app.learningScore
        // v0.7.0 — repaint the card the moment an evaluation (manual, baseline
        // or auto) commits, so `학습 점수 142` replaces `측정 중` at once.
        LearningScoreBoard.observer = scoreObserver
    }

    /** Repaint the foreground card with the latest Learning Score, if it is ours. */
    private fun refreshCard() {
        if (!foreground || runHost) return
        val state = lastCardState
        if (state.isEmpty()) return
        runCatching {
            getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, buildNotification(state, lastCardDetail))
        }
    }

    /** One line per quiz run in `bg_learn.log`: how much was asked and how it went. */
    private fun logQuiz(app: SynapseApplication, questions: Int) {
        val sample = runCatching { SynapseApplication.sampleThermal(this) }
            .getOrElse { ThermalSample(-1, Float.NaN, -1) }
        val s = SelfQuizBoard.state.value.stats
        appendLog(
            app.worker, sample, GuardDecision(guardNow.first, 0, ""), "quiz",
            "run=$questions asked=${s.asked} right=${s.rightPercent ?: -1}% relearned=${s.relearned} undone=${s.undone}",
        )
    }

    /** `학습 점수 142 · every 30 s · #7` — or `학습 점수 측정 중 · …`. */
    private fun withScore(detail: String): String {
        val record = LearningScoreBoard.state.value.latest
        val score = if (record != null) getString(R.string.bg_score, record.composite)
        else getString(R.string.bg_score_measuring)
        val quiz = SelfQuizBoard.state.value.stats
        val right = quiz.rightPercent ?: return LearningScoreFormat.notificationDetail(score, detail)
        // What was learned is the news; the pace of the loop is for the Lab.
        return getString(R.string.bg_quiz, right, quiz.relearned)
    }

    /**
     * Release the wake lock now; safe before `onCreate` finished and on any thread.
     *
     * v0.6.4: `releaseAll`, not `release` — this is the stop / destroy / timeout /
     * error path, and a generation guard that could not be bypassed here would
     * leave the CPU awake whenever the owning token had gone out of scope. The
     * token is dropped with it, so the next cycle starts a new generation.
     */
    private fun releaseWakeLock() {
        cycleToken = null
        if (!::wakeLock.isInitialized) return
        runCatching { wakeLock.releaseAll() }
    }

    private fun wakeLockHeld(): Boolean =
        ::wakeLock.isInitialized && runCatching { wakeLock.held }.getOrDefault(false)

    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * Lend the foreground slot to an Auto Run. The loop stays stopped: the run's
     * own `withCore` calls are the only engine moves while the card says "Auto Run",
     * or its bench and recall numbers would be measured against a loop stepping in
     * between them.
     */
    private fun hostRun(): Int {
        runHost = true
        stopping = false
        stopLoop()
        startInForeground(
            state = NotificationPalette.STATE_AUTO_RUN,
            detail = getString(R.string.bg_run_detail),
            pause = false,
        )
        return START_STICKY
    }

    /**
     * The run is over. Hand the card back to background learning only when the
     * user's own switch is on; a run started with the switch off must not leave a
     * card — or a service — behind. [BgRunHandoff] is the rule, pinned by test.
     */
    private fun endRun(session: BgSession): Int {
        runHost = false
        val deferredPause = pendingUserPause
        pendingUserPause = false
        val handoff = BgRunHandoff.afterRun(BgLearningSwitch.isEnabled(this))
        val plan = LearningCommandPlan.atRunEnd(handoff, deferredPause)
        if (plan.startLoopNow) {
            // The user may have switched learning on while the run was hosting
            // (or this instance was created by the run itself): the persisted
            // switch is the truth now, so hand the controller the same value.
            if (!controller.userEnabled) controller.apply(BgCommand.START)
            stopping = false
            publish(NotificationPalette.STATE_IDLE, getString(R.string.bg_starting))
            startLoop()
            return START_STICKY
        }
        stopping = true
        stopLoop()
        hideCard()
        foreground = false
        BgLearningSwitch.setEnabled(this, plan.switchOn)
        val app = SynapseApplication.of(this)
        val sample = SynapseApplication.sampleThermal(this)
        val paused = GuardDecision(GuardMode.PAUSE, 0, REASON_USER)
        // The checkpoint an OFF mid-run deferred, written here exactly once, with
        // the run's last `withCore` call already behind it. Serialized with the
        // engine by `CoreWorker`'s mutex, like every other native call.
        exitScope.launch {
            if (plan.checkpointNow) {
                runCatching { app.worker.withCore { core -> core.save() } }
            }
            if (plan.logEvent.isNotEmpty()) {
                runCatching { appendLog(app.worker, sample, paused, plan.logEvent, REASON_USER) }
            }
            mainHandler.post {
                if (gate.claimStop(session)) {
                    hideCard()
                    stopSelf(session.startId)
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Every command opens a new session token. A slow OFF checkpoint from
        // an earlier session then cannot stop (or un-card) an ON that came after it.
        val opened = gate.begin(startId)
        session = opened
        // The Auto Run host is not a learning command: it never touches the user's
        // switch, so it is handled before [BgLearningController] is consulted.
        when (intent?.action) {
            ACTION_RUN -> return hostRun()
            ACTION_RUN_END -> return endRun(opened)
        }
        // Pause on the card is the user's no: opening the app will not turn it on again.
        // Exit is not, so it goes through ACTION_STOP and is not remembered.
        if (intent?.action == ACTION_PAUSE) BgLearningSwitch.setAutomatic(this, false)
        val command = when (intent?.action) {
            ACTION_START -> BgCommand.START
            ACTION_PAUSE -> BgCommand.PAUSE
            ACTION_STOP -> BgCommand.STOP
            // Null (the system restarting a sticky service) or an action this
            // build no longer knows: only keep going if the switch is still on.
            else -> BgCommand.SYSTEM_RESTART
        }
        // Whether anything was actually on before this command: an exit sends
        // ACTION_STOP whatever the switch says, and a pause that turned nothing
        // off must not leave a `pause` line in `bg_learn.log` (the same rule
        // `LearningCommandPlan.atRunEnd` follows).
        val wasOn = controller.userEnabled
        val step = controller.apply(command)
        val plan = LearningCommandPlan.of(step, controller.userEnabled, hostedRun = runHost)
        BgLearningSwitch.setEnabled(this, plan.switchOn)
        if (plan.deferToRunEnd) {
            // Hole 2 (Kaya's re-QA): the user switched learning off (or pressed
            // the card's Pause) while an Auto Run owns the card. Only the switch
            // is recorded; the card, the service and the checkpoint wait for
            // ACTION_RUN_END — hiding the card here is what used to kill the run's
            // swipe protection, and saving here is what used to land a checkpoint
            // between the run's own `withCore` calls.
            pendingUserPause = wasOn
            return START_STICKY
        }
        if (plan.stopNow) {
            stopForUser(step, opened)
            return START_NOT_STICKY
        }
        stopping = false
        // A learning command during a run never starts the loop: a loop stepping
        // between the run's `withCore` calls would corrupt its bench and recall
        // numbers. ACTION_RUN_END starts it when the switch is still on.
        if (plan.startLoopNow) {
            startInForeground()
            startLoop()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        stopLoop()
        foreground = false
        if (LearningScoreBoard.observer === scoreObserver) LearningScoreBoard.observer = null
        scope.cancel()
        super.onDestroy()
    }

    /**
     * API 34+ defensive fallback. `specialUse` has no daily cap, so this should
     * not fire; if the OS ever signals a timeout anyway, save the checkpoint
     * atomically and stop cleanly instead of being killed mid-write.
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        handleTimeout(startId)
    }

    /** API 35+ single-argument overload; same handler. */
    override fun onTimeout(startId: Int) {
        handleTimeout(startId)
    }

    private fun handleTimeout(startId: Int) {
        val current = session
        if (current == null || current.startId != startId) return // an old start command: newer session owns the service
        stopping = true
        stopLoop()
        hideCard()
        foreground = false
        val app = SynapseApplication.of(this)
        val sample = SynapseApplication.sampleThermal(this)
        val paused = GuardDecision(GuardMode.PAUSE, 0, REASON_TIMEOUT)
        exitScope.launch {
            runCatching { app.worker.withCore { core -> core.save() } }
            runCatching { appendLog(app.worker, sample, paused, "pause", REASON_TIMEOUT) }
            mainHandler.post {
                if (gate.claimStop(current)) stopSelf(startId)
            }
        }
    }

    // ------------------------------------------------------------- the loop
    private fun startLoop() {
        if (job?.isActive == true) return
        // A fresh loop starts with no drain hold; `onStart` clears the board's copy.
        lastDrainHold = ""
        // The progress record says "a loop is up" before the first cycle, so a card
        // that has not counted a cycle yet reads `#0` instead of nothing.
        BgProgressBoard.onStart()
        job = scope.launch {
            try {
                while (isActive && !stopping) {
                    // v0.6.2: any throw inside one cycle used to end this coroutine,
                    // leaving the service alive with a "Learning" card over a loop
                    // that had died — JBH's "실행 중만 뜨고 안 돌아감". A failed pass is
                    // recorded (card, Lab, `bg_learn.log`) and the next one runs.
                    val finished = BgCycleGuard.attempt(
                        cycle = cycleIndex,
                        body = { cycleOnce() },
                        onFail = { cycle, t -> recordCycleError(cycle, t) },
                    )
                    // A failing cycle must never become a hot loop — and it must not
                    // leave the CPU awake while the loop only sits in ERROR_REST_MS.
                    // The next healthy cycle re-acquires in `cycleOnce`.
                    if (!finished) {
                        releaseWakeLock()
                        delay(ERROR_REST_MS)
                    }
                }
            } finally {
                // The loop is gone — cancelled (pause / stop / timeout / run host),
                // destroyed, or ended by `stopping` — so the lock goes with it.
                releaseWakeLock()
            }
        }
    }

    /** One pass of the loop: sample the phone, ask the guard, act on its answer. */
    private suspend fun cycleOnce() {
        val app = SynapseApplication.of(this@BgLearningService)
        val sample = SynapseApplication.sampleThermal(this@BgLearningService)
        val decision = machine.update(sample)
        guardNow = decision.mode to sample.charging
        val step = controller.onGuard(decision.mode)

        // A pause / stop that landed while this cycle was sampling the phone has
        // already released the lock; never take it again on the way out.
        if (stopping) {
            releaseWakeLock()
            return
        }
        // v0.6.6: the progress board reflects the guard's decision *now*, before
        // the cycle's work (which may wait on a teacher drain) — so the card and
        // the Lab row never show an old pace while the guard has already
        // chosen a slower one at 39.3 °C. The cycle count still moves only on a
        // finished cycle ([BgProgressBoard.onCycle]).
        BgProgressBoard.onDecision(decision.mode, decision.restMs)
        // v0.6.6 — a hot phone holds the teacher queue (Wake-Sleep skips the drain
        // on THROTTLE/PAUSE). The learning cycle keeps going; the hold is said out
        // loud on the Lab row, the teacher block and `bg_learn.log`.
        val teacher = app.teacher
        val hold = if (step.card == BgCard.NONE) {
            // The user turned learning off underneath the loop: nothing is held,
            // the NONE branch below is about to stop the service.
            ""
        } else {
            WakeSleep.thermalHold(decision.mode, teacher.pendingCount(), teacher.teacherEnabled)
        }
        noteDrainHold(app, sample, decision, hold)
        // v0.6.3: hold PARTIAL_WAKE_LOCK only while learning (NORMAL/BURST/THROTTLE).
        // LEARNING acquires (first cycle) or re-arms the 10-min timeout (each cycle);
        // COOLDOWN (thermal / battery guard pause) and NONE release it right here,
        // before the checkpoint write and the slow poll.
        // A wake-lock failure (a revoked permission, a weird OEM) is recorded by the
        // cycle guard; it must not stop the learning cycle itself.
        // v0.6.4: recorded *visibly* — the cycle guard used to swallow it, so a
        // phone whose lock failed every cycle looked exactly like one that held it.
        cycleToken = try {
            wakeLock.apply(step, decision.mode, loopRunning = !stopping, current = cycleToken)
        } catch (t: Throwable) {
            cycleToken = null
            recordWakeLockError(t, sample, decision)
            null
        }

        when (step.card) {
            BgCard.NONE -> {
                // The switch went off underneath the loop: no card may
                // outlive this cycle, and the loop ends here.
                session?.let { stopForUser(step, it) }
                return
            }
            BgCard.IDLE -> Unit
            BgCard.COOLDOWN -> {
                publish(NotificationPalette.STATE_COOLDOWN, decision.reason)
                // Atomic checkpoint before the loop goes quiet.
                app.worker.withCore { core -> saveIfChanged(core) }
                if (step.logEvent.isNotEmpty() || cycleIndex % 30 == 0) {
                    appendLog(app.worker, sample, decision, "pause", decision.reason)
                }
                delay(PAUSE_POLL_MS)
            }
            BgCard.LEARNING -> {
                // Burst says so on the card, and the cycle counter says whether
                // anything is actually running: `every 30 s · #7`
                // is a fact about completed cycles, not a restatement of the
                // guard's decision.
                publish(
                    NotificationPalette.STATE_LEARNING,
                    BgProgress.duty(
                        decision.mode,
                        decision.restMs,
                        BgProgressBoard.state.value.cycles,
                    ),
                )
                // resume / burst / burst-off each get their one log line.
                if (step.logEvent.isNotEmpty()) {
                    val at = if (step.logEvent == "resume") machine.resumedAtMs else 0L
                    appendLog(app.worker, sample, decision, step.logEvent, "", at)
                }
                runCycle(app.worker, decision)
                // Nothing left to compute: let the CPU sleep through the rest. A
                // drain or a quiz that is still going keeps the lock until the next cycle.
                if (!teacherDrain.active && !selfQuiz.active) releaseWakeLock()
                delay(decision.restMs)
            }
        }
    }

    /**
     * Publishes the thermal hold on the teacher drain (v0.6.6).
     *
     * `[device-20261219-0220]` had `39.3 °C` with the queue held: the loop kept
     * learning at THROTTLE, the teacher never drained, and nothing said the skip
     * was deliberate. On the transition this writes one
     * `event=teacher-drain-paused reason=THROTTLE` line to `bg_learn.log`, puts
     * the same word on the Lab row ([BgProgressBoard.onDrainPaused]) and in the
     * teacher block ([com.corejbh.synapse.core.TeacherBridge.noteDrainPaused]).
     * When the phone cools, one `teacher-drain-resumed` line closes the episode.
     */
    private fun noteDrainHold(
        app: SynapseApplication,
        sample: ThermalSample,
        decision: GuardDecision,
        hold: String,
    ) {
        if (hold == lastDrainHold) return
        val wasHeld = lastDrainHold.isNotEmpty()
        lastDrainHold = hold
        BgProgressBoard.onDrainPaused(hold)
        runCatching { app.teacher.noteDrainPaused(hold) }
        if (hold.isNotEmpty()) {
            appendLog(app.worker, sample, decision, "teacher-drain-paused", hold)
            runCatching {
                Log.i(WakeLockPolicy.TAG, "teacher-drain-paused reason=$hold (learning continues)")
            }
        } else if (wasHeld) {
            appendLog(app.worker, sample, decision, "teacher-drain-resumed", "")
            runCatching { Log.i(WakeLockPolicy.TAG, "teacher-drain-resumed") }
        }
    }

    /**
     * The wake lock could not be taken, renewed or released.
     *
     * v0.6.4 — Gilbert's review point: `runCatching { wakeLock.apply(...) }` made
     * the failure invisible, so a phone whose lock threw on every cycle (a revoked
     * permission, an OEM-specific restriction) looked to Kaya exactly like one that
     * held it: `wake=0` lines with no reason and no counter. The cycle still runs —
     * losing the lock must not lose the learning — but the failure is now on every
     * surface a device check reads: `BgProgressBoard` (the Lab row), `bg_learn.log`
     * (one `wake-error` line) and logcat.
     */
    private fun recordWakeLockError(t: Throwable, sample: ThermalSample, decision: GuardDecision) {
        val message = BgCycleGuard.describe(t)
        BgProgressBoard.onWakeError(message)
        val tag = WakeLockPolicy.TAG
        runCatching { Log.w(tag, "wake lock failure: $message", t) }
        runCatching {
            val worker = SynapseApplication.of(this).worker
            // The cause goes in the event field: `reason=` is the guard's own word and
            // is only printed on a Cooldown line, so an error line that used it would
            // say `event=wake-error` and lose what actually failed.
            appendLog(worker, sample, decision, "wake-error: $message", message)
        }
    }

    /**
     * A cycle that threw: recorded, shown and logged, then the loop carries on.
     *
     * The record is the part JBH asked for — a phone whose loop is failing must
     * say so on the card and in Lab instead of sitting on "Learning" forever.
     */
    private fun recordCycleError(cycle: Int, t: Throwable) {
        // Release first: the error line in `bg_learn.log` says wake=0, and a
        // throwing cycle never leaves the CPU awake while the loop rests.
        releaseWakeLock()
        val message = BgCycleGuard.describe(t)
        BgProgressBoard.onError(message)
        runCatching {
            publish(NotificationPalette.STATE_LEARNING, "cycle #$cycle failed · $message")
        }
        val sample = runCatching { SynapseApplication.sampleThermal(this) }
            .getOrElse { ThermalSample(-1, Float.NaN, -1) }
        // `bg_learn.log` gets the reason next to the cycle it happened in; the
        // decision recorded is the cycle that was *not* completed, not a verdict.
        runCatching {
            val worker = SynapseApplication.of(this).worker
            appendLog(
                worker, sample,
                GuardDecision(GuardMode.THROTTLE, 0, "error"),
                "error", message,
            )
        }
    }

    private fun stopLoop() {
        job?.cancel()
        job = null
        // v0.6.7 — the teacher drain belongs to this loop: cancel it with it
        // (user Pause/Stop, onTimeout, onDestroy, or an Auto Run taking the card)
        // and clear the draining indicator right away.
        if (::teacherDrain.isInitialized) teacherDrain.cancel()
        if (::selfQuiz.isInitialized) selfQuiz.cancel()
        // v0.6.3: immediate release on every caller of stopLoop — user pause/stop
        // (stopForUser), onTimeout (handleTimeout), onDestroy, and the Auto Run host
        // taking the service. Idempotent with the loop's own `finally`.
        releaseWakeLock()
        // v0.6.6: a stopped loop is not holding anything; clear the drain-hold word
        // from the teacher block as well (the board clears it in `onStop`).
        if (lastDrainHold.isNotEmpty()) {
            lastDrainHold = ""
            runCatching { SynapseApplication.of(this).teacher.noteDrainPaused("") }
        }
        // The loop is gone; the counts stay, so "it ran 42 cycles" survives the
        // stop and a card that reappears starts from a visible number.
        BgProgressBoard.onStop()
    }

    /**
     * The user turned background learning off — the card's Pause button or the
     * Lab toggle. The card goes away in this same step, the switch is persisted
     * off, and the loop is cancelled, so nothing can publish a "Cooldown" card
     * afterwards. `BgLearningControllerTest` pins this contract.
     */
    private fun stopForUser(step: BgStep, session: BgSession) {
        // A STOP can also arrive at a service that is not running (the toggle was
        // turned off after the process died): nothing had started, so nothing is
        // checkpointed and no log line is invented.
        val wasRunning = foreground
        val running = job
        // Order matters: the flag first (the loop refuses to publish from now
        // on), then the card, then the loop, so no Cooldown card can repaint
        // over the removal.
        stopping = true
        stopLoop()
        hideCard()
        foreground = false
        BgLearningSwitch.setEnabled(this, false)
        if (!wasRunning) {
            // Nothing was looping, so there is no pause to invent a log line for —
            // but the engine may still hold work from the last cycle, and an exit
            // (or a toggle-off after the process died) owes it one checkpoint
            // before `stopSelf()` (v0.6.2, Kaya's exit check).
            val app = SynapseApplication.of(this)
            exitScope.launch {
                runCatching { app.worker.withCore { core -> core.save() } }
                mainHandler.post {
                    if (gate.claimStop(session)) stopSelf(session.startId)
                }
            }
            return
        }
        val app = SynapseApplication.of(this)
        val sample = SynapseApplication.sampleThermal(this)
        // Logged as a pause of the loop with the reason "user", so
        // `bg_learn.log` reads the same way whichever surface paused it.
        val paused = GuardDecision(GuardMode.PAUSE, 0, REASON_USER)
        val event = step.logEvent.ifEmpty { "pause" }
        exitScope.launch {
            // Wait for the loop's last iteration to end.
            runCatching { running?.join() }
            // If the user turned the switch back ON while this OFF was still
            // checkpointing, a newer session token owns the card and the
            // foreground slot: this stale exit must not sweep it or stop it.
            if (!gate.isCurrent(session)) return@launch
            runCatching { app.worker.withCore { core -> core.save() } }
            runCatching { appendLog(app.worker, sample, paused, event, REASON_USER) }
            mainHandler.post {
                // Serialized with onStartCommand on the main thread. The token
                // check and `stopSelf(startId)` both refuse a stale session:
                // stopSelf(startId) is additionally ignored by the OS once a
                // newer start command has arrived.
                if (gate.claimStop(session)) {
                    // Sweep the shade once more in case a `notify()` was already
                    // in flight when the card was first removed.
                    hideCard()
                    stopSelf(session.startId)
                }
            }
        }
    }

    /** `STOP_FOREGROUND_REMOVE` + an explicit cancel: the card must not linger. */
    private fun hideCard() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
    }

    /**
     * Write the engine state if it moved since this loop last wrote it, and return
     * its hash. The state file is over 600 KB, and an unchanged one is not worth the
     * flash or the energy.
     */
    private fun saveIfChanged(core: SynapseCore): Long {
        val now = core.stateHash()
        if (now != savedHash) {
            core.save()
            savedHash = now
        }
        return now
    }

    /** One look: checkpoint what changed, then offer the slower jobs their turn. */
    private suspend fun runCycle(worker: CoreWorker, decision: GuardDecision) {
        val app = SynapseApplication.of(this)
        val started = System.currentTimeMillis()
        // v0.7.0 — the hash is also the Learning Score auto-eval's dedupe: only a
        // changed state earns a background evaluation.
        val stateHashNow = worker.withCore { core -> saveIfChanged(core) }
        val sample = SynapseApplication.sampleThermal(app)
        appendLog(worker, sample, decision, "", "", 0, started)
        val finishedCycle = cycleIndex
        cycleIndex++
        // v0.6.2: the number the card and Lab both show. Written after the cycle's
        // own log line, so a cycle counts as done only once its work and its
        // record are behind it.
        BgProgressBoard.onCycle(
            mode = decision.mode,
            restMs = decision.restMs,
        )
        // Stage B (fix pass ③): Wake-Sleep. The queue used to be filled and
        // never drained — only the Lab button judged anything.
        //
        // v0.6.7 — **outside `CoreWorker`**, on its own single-flight job: the
        // old drain sat inside the `withCore` block above, so a 52 s Qwen judge
        // held the engine lock and froze the cycle counter at the cadence cycle
        // (`#12`). `WakeSleep.shouldDrain` still decides when (NORMAL every 6th
        // cycle, BURST after cycle 0, never THROTTLE/PAUSE, never with the
        // teacher off or the queue empty); `BgTeacherDrain` guarantees one at a
        // time and flips `draining` on start and end. The cycle goes on while the
        // judge runs.
        if (!runHost && !stopping && ::teacherDrain.isInitialized) {
            teacherDrain.afterCycle(decision, finishedCycle) { stopping || runHost }
        }
        // 0.9.0 — learn by being asked. One at a time with the drain: both want the model.
        if (!runHost && !stopping && !teacherDrain.active) {
            selfQuiz.afterCycle(decision.mode, sample.charging) { stopping || runHost }
        }
        // v0.7.0 — the Wake-Sleep cycle end: offer the auto-eval. The schedule
        // (charging + idle + state hash changed, max 2/day) lives in
        // LearningScoreScheduler and is pure; a no-op returns at once.
        if (!runHost && !stopping && ::learningScore.isInitialized) {
            runCatching {
                learningScore.afterWakeSleepCycle(
                    mode = decision.mode,
                    charging = sample.charging,
                    idle = !sample.screenOn,
                    stateHash = stateHashNow,
                )
            }
        }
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

    private fun buildNotification(state: String, detail: String, pause: Boolean = true): Notification {
        val color = NotificationPalette.colorFor(state)
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        // Two actions at most, and both are ways *out* of the card:
        //  - Pause (learning card only): take the card away and stop the loop.
        //    Pausing takes the card with it, so a Resume button could never be
        //    seen on it; turning learning back on lives in the Lab toggle.
        //  - Exit (every card, v0.6.2): the whole way out — cancel a run in
        //    flight, checkpoint, sweep the card and close the task. A service
        //    cannot `finishAndRemoveTask()`, so the item is an activity intent
        //    carrying [AppExit.ACTION_EXIT] and [MainActivity] runs the sequence
        //    ([com.corejbh.synapse.core.ExitPlanner]).
        // The Auto Run host keeps its card action-free apart from Exit: it is a
        // promise that the run is alive, not a learning switch.
        val pauseIntent = PendingIntent.getService(
            this, 1, Intent(this, BgLearningService::class.java).setAction(ACTION_PAUSE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val exitIntent = PendingIntent.getActivity(
            this, 2,
            Intent(this, MainActivity::class.java)
                .setAction(AppExit.ACTION_EXIT)
                // Reuse the activity if it is already in the task, so the exit runs
                // in `onNewIntent` instead of stacking a second instance.
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_synapse)
            .setContentTitle(getString(R.string.bg_notification_title, state))
            .setContentText(withScore(detail))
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
            .apply {
                if (pause) addAction(0, getString(R.string.bg_pause), pauseIntent)
                addAction(0, getString(R.string.bg_exit), exitIntent)
            }
            .build()
    }

    private fun publish(state: String, detail: String) {
        // A learning cycle that was already in flight when the Auto Run took the
        // card over must not paint "Learning" over the run's own card.
        if (runHost) return
        lastCardState = state
        lastCardDetail = detail
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, buildNotification(state, detail))
    }

    private fun startInForeground(
        state: String = NotificationPalette.STATE_IDLE,
        detail: String = getString(R.string.bg_starting),
        pause: Boolean = true,
    ) {
        lastCardState = state
        lastCardDetail = detail
        val n = buildNotification(state, detail, pause)
        // specialUse exists from API 34 (Android 14); below that the manifest
        // type is not enforced and the two-argument call uses the defaults.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                n,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIFICATION_ID, n)
        }
        foreground = true
    }

    // ---------------------------------------------------------------- log
    private fun appendLog(
        worker: CoreWorker,
        sample: ThermalSample,
        decision: GuardDecision,
        event: String,
        reason: String,
        resumedAtMs: Long = 0,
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
            event = event,
            resumedAtMs = resumedAtMs,
            wakeHeld = wakeLockHeld(),
        )
        val file = File(filesDir, LOG_NAME)
        // v0.6.7: the cycle log and the drain job's `event=teacher` line are
        // written from two threads now — one line at a time.
        synchronized(LOG_LOCK) {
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
    }

    companion object {
        const val CHANNEL_ID = "synapse_bg_learn"
        const val NOTIFICATION_ID = 4101
        const val LOG_NAME = "bg_learn.log"
        const val LOG_MAX_BYTES = 256 * 1024

        /** v0.6.7: serializes `bg_learn.log` appends from the loop and the drain job. */
        private val LOG_LOCK = Any()
        const val PAUSE_POLL_MS = 30_000L

        /** How long the loop waits after a cycle threw, so a failing cycle cannot spin. */
        const val ERROR_REST_MS = 2_000L

        /** The one reason word a user pause writes into `bg_learn.log`. */
        const val REASON_USER = "user"

        /** Reason word for a defensive `onTimeout` clean stop (should not fire for specialUse). */
        const val REASON_TIMEOUT = "timeout"

        const val ACTION_START = "com.corejbh.synapse.bg.START"
        const val ACTION_PAUSE = "com.corejbh.synapse.bg.PAUSE"
        const val ACTION_STOP = "com.corejbh.synapse.bg.STOP"

        /** An Auto Run asks for the foreground slot and the card (see [hostRun]). */
        const val ACTION_RUN = "com.corejbh.synapse.bg.RUN"

        /** The Auto Run is over: hand the card back, or remove it (see [endRun]). */
        const val ACTION_RUN_END = "com.corejbh.synapse.bg.RUN_END"

        fun intent(context: Context, action: String): Intent =
            Intent(context, BgLearningService::class.java).setAction(action)
    }
}
