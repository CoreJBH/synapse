package com.corejbh.synapse

import android.os.Build
import androidx.core.content.ContextCompat
import com.corejbh.synapse.bg.BgLearningService
import com.corejbh.synapse.core.AutoRunGate
import com.corejbh.synapse.core.AutoRunHostMode
import com.corejbh.synapse.core.AutoRunMeta
import com.corejbh.synapse.core.AutoRunReport
import com.corejbh.synapse.core.AutoRunRunner
import com.corejbh.synapse.core.AutoRunStep
import com.corejbh.synapse.core.Fixtures
import com.corejbh.synapse.core.RunCardLease
import com.corejbh.synapse.core.formatAutoRunLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File

/**
 * The one-touch Auto Run, owned by the **process** rather than by the screen.
 *
 * It used to be a `rememberCoroutineScope` coroutine in `SynapseApp`: no card in
 * the shade, and a swipe of the task cancelled the run halfway. Now:
 *
 *  - the run holds a [RunCardLease] on `BgLearningService`, so the card says
 *    "Synapse · Auto Run" and the process is a foreground service — swiping the
 *    app away neither stops the engine nor hides the card;
 *  - the coroutine lives on the application scope, not on the composition, so the
 *    activity going away is not a cancellation;
 *  - when the run ends the lease hands the card back to background learning only
 *    if the user's switch was already on, and otherwise removes it
 *    (`BgRunHandoff`).
 *
 * Progress, the log and the report are [StateFlow]s, so a `Lab` screen that comes
 * back after a swipe still shows the run that finished while it was gone.
 */
class AutoRunHost(private val app: SynapseApplication) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /**
     * The foreground-service lease. Starting it is best effort: an Auto Run in the
     * open app is still a valid run, so a refused host must not refuse the run.
     * Whether the run may ask for the host at all is [AutoRunGate]'s decision — a
     * phone whose notifications are denied or blocked never gets a
     * `startForegroundService` for a run ([AutoRunHostMode.UNHOSTED_NO_CARD]),
     * because a card posted while notifications are denied stays suppressed.
     */
    private val lease = RunCardLease(
        startHost = {
            startService(BgLearningService.ACTION_RUN)
            true
        },
        endHost = {
            app.startService(BgLearningService.intent(app, BgLearningService.ACTION_RUN_END))
        },
    )

    private val _running = MutableStateFlow(false)

    /** True from the tap until the report (or the failure) is written. */
    val running: StateFlow<Boolean> = _running.asStateFlow()

    private val _stopped = MutableStateFlow(false)

    /**
     * True when the last run was ended by its Stop button rather than by finishing.
     * The panel says so, because a run that stops at step 3 and leaves the log
     * empty would otherwise look like a run that never started.
     */
    val stopped: StateFlow<Boolean> = _stopped.asStateFlow()

    /** The run's own coroutine, so [stop] can cancel it (v0.6.2: 종료). */
    private var job: Job? = null

    private val _steps = MutableStateFlow<List<AutoRunStep>>(emptyList())
    val steps: StateFlow<List<AutoRunStep>> = _steps.asStateFlow()

    private val _log = MutableStateFlow("")
    val log: StateFlow<String> = _log.asStateFlow()

    private val _logPath = MutableStateFlow("")
    val logPath: StateFlow<String> = _logPath.asStateFlow()

    private val _report = MutableStateFlow<AutoRunReport?>(null)
    val report: StateFlow<AutoRunReport?> = _report.asStateFlow()

    private val _hosted = MutableStateFlow(false)

    /** True when the foreground service accepted this run (it then has a card). */
    val hosted: StateFlow<Boolean> = _hosted.asStateFlow()

    private val _hostMode = MutableStateFlow<AutoRunHostMode?>(null)

    /**
     * Why this run is (or is not) hosted, so `Lab` can say the truth instead of
     * reading a boolean: `null` before the first run, [AutoRunHostMode.HOST] for a
     * run that asked for the card, [AutoRunHostMode.UNHOSTED_NO_CARD] for one that
     * was refused the foreground service because no card could appear.
     */
    val hostMode: StateFlow<AutoRunHostMode?> = _hostMode.asStateFlow()

    /**
     * @param mode [AutoRunGate.hostMode]'s verdict for this tap. Only
     *   [AutoRunHostMode.HOST] starts the foreground service: a run that asks for
     *   a card the phone has been told to hide would keep that suppression for the
     *   whole session, and `hosted = true` over an empty shade is exactly the lie
     *   Kaya's re-QA caught.
     */
    fun start(mode: AutoRunHostMode) {
        // One run at a time: the engine is single, and the second tap would only
        // restore the first run's checkpoint over it.
        if (!_running.compareAndSet(expect = false, update = true)) return
        _steps.value = emptyList()
        _log.value = ""
        _logPath.value = ""
        _report.value = null
        _stopped.value = false
        _hostMode.value = mode
        // Acquire the foreground slot before the first engine call, so the run is
        // hosted (and its card posted) from its very first step — but only when a
        // card may really be shown.
        _hosted.value = AutoRunGate.mayAcquireHost(mode) && lease.acquire()
        job = scope.launch {
            try {
                val runner = AutoRunRunner(
                    worker = app.worker,
                    meta = AutoRunMeta(
                        appId = app.packageName,
                        versionName = BuildConfig.VERSION_NAME,
                        versionCode = BuildConfig.VERSION_CODE.toLong(),
                        device = "${Build.MANUFACTURER} ${Build.MODEL}",
                        sdk = Build.VERSION.SDK_INT,
                        stateFileBytes = { File(app.filesDir, "snn_state.bin").length().toInt() },
                    ),
                    thermalSample = { SynapseApplication.sampleThermal(app) },
                    // The run moves the engine; the bridge hears about it (§2h ⑥).
                    teacher = app.teacher,
                )
                val report = try {
                    runner.run(
                        onStep = { step ->
                            _steps.value = (_steps.value.filterNot { it.index == step.index } + step)
                                .sortedBy { it.index }
                        },
                        fixture = app.getString(R.string.lab_fixture),
                        cues = Fixtures.cues,
                    )
                } catch (c: CancellationException) {
                    // The Stop button. `AutoRunRunner` has already put the user's
                    // engine blob back and saved it from its NonCancellable block,
                    // and the step list already carries the "stopped" row.
                    _stopped.value = true
                    null
                }
                if (report != null) {
                    val text = formatAutoRunLog(report)
                    val logFile = File(app.filesDir, "auto_run.log")
                    runCatching { logFile.writeText(text) }
                    runCatching {
                        File(app.filesDir, "bench.log").writeText(
                            text.substringAfter("[4] BENCH").substringBefore("[5]")
                        )
                    }
                    _report.value = report
                    _log.value = text
                    _logPath.value = app.getString(R.string.auto_run_saved, logFile.absolutePath)
                }
            } finally {
                _running.value = false
                job = null
                // Runs in every path, including a failure and a stop: the card
                // must never outlive the run that borrowed it. An unhosted run
                // never started a host, so this is a no-op for it.
                lease.release()
                _hosted.value = false
            }
        }
    }

    /**
     * Stop the run in flight — the panel's Stop button and the exit sequence
     * ([com.corejbh.synapse.core.ExitStep.CANCEL_RUN]).
     *
     * Cancelling the job is the whole stop: `AutoRunRunner`'s catch is what
     * restores the user's engine state and saves it, and this class's `finally`
     * releases the card (`ACTION_RUN_END`). Nothing here blocks the caller, so the
     * UI can show "stopped" on the same frame as the tap.
     *
     * @return true when there was a run to cancel
     */
    fun stop(): Boolean {
        val running = job ?: return false
        if (!running.isActive) return false
        _stopped.value = true
        running.cancel(CancellationException("auto run stopped by the user"))
        return true
    }

    private fun startService(action: String) {
        ContextCompat.startForegroundService(app, BgLearningService.intent(app, action))
    }
}
