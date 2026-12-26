package com.corejbh.synapse.ui

import android.app.Activity
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat.startForegroundService
import com.corejbh.synapse.AutoRunHost
import com.corejbh.synapse.R
import com.corejbh.synapse.SynapseApplication
import com.corejbh.synapse.bg.BgLearningService
import com.corejbh.synapse.bg.BgLearningSwitch
import com.corejbh.synapse.AppExit
import com.corejbh.synapse.bg.NotificationStatus
import com.corejbh.synapse.core.AutoRunHostMode
import com.corejbh.synapse.core.BgProgressBoard
import com.corejbh.synapse.core.AutoRunStep
import com.corejbh.synapse.core.BgTogglePolicy
import com.corejbh.synapse.core.NotificationAccess
import com.corejbh.synapse.core.SelfQuizBoard
import com.corejbh.synapse.core.ToggleAction
import kotlinx.coroutines.delay

@Composable
fun AutoRunPanel(
    host: AutoRunHost,
    onRun: () -> Unit,
    environment: String,
    onRequestNotifications: (onResult: (Boolean) -> Unit) -> Unit,
) {
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    val running by host.running.collectAsState()
    val steps by host.steps.collectAsState()
    val log by host.log.collectAsState()
    val logPath by host.logPath.collectAsState()
    val report by host.report.collectAsState()
    val hosted by host.hosted.collectAsState()
    val hostMode by host.hostMode.collectAsState()
    val access by NotificationStatus.access.collectAsState()
    val stopped by host.stopped.collectAsState()
    var copied by remember { mutableStateOf(false) }
    // A new run clears the log, so the Copy label must not stay on "Copied".
    LaunchedEffect(log) { if (log.isEmpty()) copied = false }

    // The Lab card already carries the title; this row carries the state of the
    // phone the run will happen on, and the one button.
    Row(Modifier.fillMaxWidth().padding(top = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            environment,
            color = SynapseMuted,
            fontSize = 9.sp,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier.weight(1f),
        )
        // v0.6.2 — 종료: a run in flight is stoppable. The cancel restores the
        // user's saved engine inside `AutoRunRunner`, releases the card and saves,
        // so "Stop" means "you are where you were", not "half a bench run left in
        // the engine".
        if (running) {
            Box(
                Modifier
                    .background(SynapsePanel, RoundedCornerShape(10.dp))
                    .clickable { host.stop() }
                    .padding(horizontal = 14.dp, vertical = 11.dp),
            ) {
                Text(
                    stringResource(R.string.auto_run_stop),
                    color = SynapseBad,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                )
            }
            Spacer(Modifier.width(8.dp))
        }
        Box(
            Modifier
                .background(
                    if (running) SynapsePanel else SynapseCyanDim.copy(alpha = 0.45f),
                    RoundedCornerShape(10.dp),
                )
                .clickable(enabled = !running) { onRun() }
                .padding(horizontal = 14.dp, vertical = 11.dp),
        ) {
            Text(
                if (running) stringResource(R.string.auto_run_running) else stringResource(R.string.auto_run_start),
                color = if (running) SynapseMuted else SynapseText,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
            )
        }
    }

    // The run is hosted by the foreground service, so the card in the shade is
    // the promise that a swipe of the task cannot end it. Say which of the three
    // states the phone is in instead of leaving it to be guessed — and when the
    // run was refused a card (permission denied, app switch off, channel at
    // IMPORTANCE_NONE), say that and point at the setting, never "hosted".
    if (running) {
        HostedLine(
            hosted = hosted,
            hostMode = hostMode,
            access = access,
            onRequestNotifications = onRequestNotifications,
        )
    }

    // A run that was stopped says so: it ends without a report, and an empty log
    // over a stopped step list would otherwise read like a run that never started.
    if (stopped && !running) {
        Text(
            stringResource(R.string.auto_run_stopped),
            color = SynapseWarn,
            fontSize = 9.sp,
            modifier = Modifier.padding(top = 6.dp),
        )
    }

    if (steps.isEmpty() && !running) {
        Text(
            stringResource(R.string.auto_run_idle),
            color = SynapseMuted,
            fontSize = 10.sp,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier.padding(top = 6.dp),
        )
    }

    steps.forEach { step ->
        val ok = step.state != AutoRunStep.State.FAILED
        Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            GlyphIcon(
                when (step.state) {
                    AutoRunStep.State.DONE -> if (ok) Glyph.Check else Glyph.Cross
                    AutoRunStep.State.RUNNING -> Glyph.Dot
                    AutoRunStep.State.FAILED -> Glyph.Cross
                    AutoRunStep.State.PENDING -> Glyph.Dot
                },
                tint = when (step.state) {
                    AutoRunStep.State.DONE -> SynapseGood
                    AutoRunStep.State.FAILED -> SynapseBad
                    else -> SynapseMuted
                },
                size = 12,
            )
            Spacer(Modifier.width(8.dp))
            Text(
                "${step.index}. ${step.label}",
                color = SynapseText,
                fontSize = 11.sp,
                modifier = Modifier.weight(1f),
            )
            Text(
                step.detail,
                color = SynapseMuted,
                fontSize = 9.sp,
                fontFamily = FontFamily.Monospace,
            )
        }
    }

    if (log.isNotEmpty()) {
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                if (report?.pass == true) "RESULT: PASS" else "RESULT: FAIL",
                color = if (report?.pass == true) SynapseGood else SynapseBad,
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier.weight(1f),
            )
            Box(
                Modifier
                    .background(SynapsePanel, RoundedCornerShape(8.dp))
                    .clickable {
                        clipboard.setText(AnnotatedString(log))
                        copied = true
                    }
                    .padding(horizontal = 10.dp, vertical = 7.dp),
            ) {
                Text(
                    if (copied) stringResource(R.string.auto_run_copied) else stringResource(R.string.auto_run_copy),
                    color = SynapseCyan,
                    fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }
        if (logPath.isNotEmpty()) {
            Text(logPath, color = SynapseMuted, fontSize = 9.sp, fontFamily = FontFamily.Monospace)
        }
        Column(
            Modifier
                .fillMaxWidth()
                .height(240.dp)
                .background(SynapsePanel, RoundedCornerShape(10.dp))
                .padding(10.dp)
                .horizontalScroll(rememberScrollState()),
        ) {
            Text(
                log,
                color = SynapseText,
                fontSize = 9.sp,
                fontFamily = FontFamily.Monospace,
            )
        }
    }

    Spacer(Modifier.height(10.dp))
    BackgroundLearningRow(context = context, onRequestNotifications = onRequestNotifications)
}

@Composable
private fun HostedLine(
    hosted: Boolean,
    hostMode: AutoRunHostMode?,
    access: NotificationAccess,
    onRequestNotifications: (onResult: (Boolean) -> Unit) -> Unit,
) {
    val context = LocalContext.current
    when {
        hosted -> Text(
            stringResource(R.string.bg_run_hosted),
            color = SynapseMuted,
            fontSize = 9.sp,
            modifier = Modifier.padding(top = 4.dp),
        )
        // Asked for the host and the system refused the call: a card was allowed
        // but the service never took it.
        hostMode == AutoRunHostMode.HOST -> Text(
            stringResource(R.string.bg_run_unhosted),
            color = SynapseWarn,
            fontSize = 9.sp,
            modifier = Modifier.padding(top = 4.dp),
        )
        // Never asked: the dialog was denied, the app switch is off or the
        // channel is silenced. Only the user can undo the last two.
        access == NotificationAccess.ASK -> NotificationLine(
            text = R.string.bg_run_unhosted_ask,
            color = SynapseWarn,
            action = R.string.bg_notif_allow,
        ) { onRequestNotifications { } }
        access == NotificationAccess.BLOCKED -> NotificationLine(
            text = R.string.bg_run_unhosted_blocked,
            color = SynapseWarn,
            action = R.string.bg_notif_settings,
        ) { NotificationStatus.openSettings(context) }
        else -> Text(
            stringResource(R.string.bg_run_unhosted),
            color = SynapseWarn,
            fontSize = 9.sp,
            modifier = Modifier.padding(top = 4.dp),
        )
    }
}

@Composable
private fun BackgroundLearningRow(
    context: Context,
    onRequestNotifications: (onResult: (Boolean) -> Unit) -> Unit,
) {
    // One switch, shared with the service: the card's Pause button writes it too,
    // and Lab re-reads it whenever the card comes up.
    val on by BgLearningSwitch.enabled.collectAsState()
    val access by NotificationStatus.access.collectAsState()
    // v0.6.2: what the loop has actually done, straight from the service. A card
    // that says "Learning" is the guard's decision; the cycle number is the work.
    val progress by BgProgressBoard.state.collectAsState()
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    var posted by remember { mutableStateOf(false) }
    val quiz by SelfQuizBoard.state.collectAsState()
    var sample by remember { mutableStateOf(SynapseApplication.sampleThermal(context)) }
    LaunchedEffect(context) {
        BgLearningSwitch.refresh(context)
        NotificationStatus.refresh(context, context as? Activity)
    }
    // The card is a system object, not an app flag: read whether it is really
    // posted, so "learning is on but there is no card" is shown as the fact it is.
    // The same one-second tick ages the cycle counter below.
    LaunchedEffect(on) {
        posted = NotificationStatus.isCardPosted(context)
        while (on) {
            delay(1000)
            now = System.currentTimeMillis()
            sample = SynapseApplication.sampleThermal(context)
            posted = NotificationStatus.isCardPosted(context)
        }
    }

    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    stringResource(R.string.bg_title),
                    color = SynapseCyan,
                    fontSize = 13.sp,
                    fontFamily = FontFamily.Monospace,
                )
                Text(
                    stringResource(
                        R.string.bg_status,
                        if (on) stringResource(R.string.bg_toggle_on) else stringResource(R.string.bg_toggle_off),
                        "NORMAL 30 s · BURST 5 s (charging / screen off) · " +
                            "THROTTLE 60 s · PAUSE ≥ 41 °C",
                    ),
                    color = SynapseMuted,
                    fontSize = 9.sp,
                )
            }
            Switch(
                checked = on,
                onCheckedChange = { next -> setBackgroundLearning(context, next, onRequestNotifications) },
            )
        }
        when (access) {
            // Only the settings screen can put these back, so point there.
            NotificationAccess.BLOCKED -> NotificationLine(
                text = R.string.bg_notif_blocked,
                color = SynapseBad,
                action = R.string.bg_notif_settings,
            ) { NotificationStatus.openSettings(context) }

            NotificationAccess.ASK -> NotificationLine(
                text = R.string.bg_notif_missing,
                color = SynapseWarn,
                action = R.string.bg_notif_allow,
            ) { onRequestNotifications { } }

            // Allowed: say whether the card is really in the shade while it should be.
            NotificationAccess.GRANTED -> when {
                on && !posted -> NotificationLine(R.string.bg_notif_no_card, SynapseWarn, null, null)
                on -> Text(
                    stringResource(R.string.bg_notif_card),
                    color = SynapseMuted,
                    fontSize = 9.sp,
                    modifier = Modifier.padding(top = 6.dp),
                )
                else -> Unit
            }
        }

        // The counter, the duty cycle and the last failure, in the same words the
        // shade card uses (`BgProgress.duty` is one function for both surfaces).
        // "not running yet" and "running" are different facts, so a zero here is
        // visible instead of hidden.
        if (on || progress.cycles > 0) {
            Text(
                // Two wordings on purpose: "last — ago" is not a sentence, and a
                // loop that has not finished a cycle yet is a different fact from
                // one that finished its last one a while back.
                if (progress.lastCycleAtMs > 0L) {
                    stringResource(
                        R.string.bg_cycles,
                        progress.cycles,
                        agoLabel(now - progress.lastCycleAtMs),
                        progress.duty(),
                    )
                } else {
                    stringResource(R.string.bg_cycles_none, progress.cycles, progress.duty())
                },
                color = if (progress.learning) SynapseCyan else SynapseMuted,
                fontSize = 9.sp,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier.padding(top = 6.dp),
            )
        }
        // A look at the phone is not learning: say which of the two is going on.
        if (on) {
            Text(
                quizNowText(quiz, sample),
                color = if (quiz.running) SynapseCyan else SynapseText,
                fontSize = 11.sp,
                modifier = Modifier.padding(top = 6.dp),
            )
            ModelPanel(Modifier.padding(top = 8.dp), onlyWhenNeeded = true)
        }
        if (progress.errors > 0) {
            Text(
                stringResource(R.string.bg_cycle_error, progress.errors, progress.lastError),
                color = SynapseWarn,
                fontSize = 9.sp,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
        // v0.6.4 — the wake lock's own failures, next to the cycle's. A phone
        // whose PARTIAL_WAKE_LOCK cannot be taken still learns (the lock is not
        // fatal), but it sleeps between cycles, which looks like "it is running
        // and nothing happens" unless this row says so.
        if (progress.wakeErrors > 0) {
            Text(
                stringResource(R.string.bg_wake_error, progress.wakeErrors, progress.lastWakeError),
                color = SynapseWarn,
                fontSize = 9.sp,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
        // v0.6.6 — a thermal hold on the teacher drain. At THROTTLE (38 °C+) the
        // learning loop keeps running and only the Qwen drain is skipped; this
        // row says why the queue is not moving instead of leaving it silently
        // stuck, and `bg_learn.log` carries the same `teacher-drain-paused` line.
        if (progress.drainPaused.isNotEmpty()) {
            Text(
                stringResource(R.string.bg_drain_paused, progress.drainPaused),
                color = SynapseWarn,
                fontSize = 9.sp,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
        // v0.6.7 — a teacher drain is judging right now on its own job, off the
        // learning cycle: the cycle counter above keeps moving while this says
        // the Qwen inference is what the phone is busy with.
        if (progress.draining) {
            Text(
                stringResource(R.string.bg_draining),
                color = SynapseCyan,
                fontSize = 9.sp,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier.padding(top = 4.dp),
            )
        }

        // 종료 — the way out that works from the running state too (v0.6.2). The
        // sequence is `core.ExitPlanner`'s: cancel the run, checkpoint + sweep the
        // card + stop the service, then close the task.
        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(R.string.bg_exit_note),
                color = SynapseMuted,
                fontSize = 9.sp,
                modifier = Modifier.weight(1f),
            )
            val activity = context as? Activity
            Box(
                Modifier
                    .background(SynapsePanel, RoundedCornerShape(10.dp))
                    .clickable(enabled = activity != null) {
                        if (activity != null) AppExit.run(activity)
                    }
                    .padding(horizontal = 12.dp, vertical = 9.dp),
            ) {
                Text(
                    stringResource(R.string.bg_exit),
                    color = if (activity != null) SynapseBad else SynapseMuted,
                    fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }
    }
}

/** `last cycle 2 s ago` → the duration only; the sentence template says "ago". */
private fun agoLabel(ms: Long): String {
    if (ms <= 0L) return "—"
    val s = ms / 1000
    return if (s < 60) "${s}s" else "${s / 60}m ${(s % 60).toString().padStart(2, '0')}s"
}

@Composable
private fun NotificationLine(
    text: Int,
    color: Color,
    action: Int?,
    onAction: (() -> Unit)?,
) {
    Row(
        Modifier.fillMaxWidth().padding(top = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            stringResource(text),
            color = color,
            fontSize = 9.sp,
            modifier = Modifier.weight(1f),
        )
        if (action != null && onAction != null) {
            Box(
                Modifier
                    .background(SynapseCyanDim.copy(alpha = 0.45f), RoundedCornerShape(8.dp))
                    .clickable(onClick = onAction)
                    .padding(horizontal = 8.dp, vertical = 5.dp),
            ) {
                Text(
                    stringResource(action),
                    color = SynapseText,
                    fontSize = 9.sp,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }
    }
}

/**
 * Flip the one background-learning switch, and never lie about it.
 *
 * [BgTogglePolicy] decides the plan, and only [ToggleAction.START] — a real grant
 * — persists the switch on. A tap while the permission is still askable waits for
 * the dialog's answer before any service is started, because a foreground service
 * posted before the grant keeps a suppressed card for the whole session; a tap
 * that cannot produce a card at all is refused outright and points at settings.
 */
fun setBackgroundLearning(
    context: Context,
    on: Boolean,
    askNotifications: (onResult: (Boolean) -> Unit) -> Unit = { it(false) },
) {
    val access = NotificationStatus.read(context, context as? Activity)
    when (BgTogglePolicy.decide(turnOn = on, access = access)) {
        ToggleAction.STOP -> {
            BgLearningSwitch.setAutomatic(context, false)
            BgLearningSwitch.setEnabled(context, false)
            runCatching { context.startService(BgLearningService.intent(context, BgLearningService.ACTION_STOP)) }
        }

        ToggleAction.START -> startLearning(context)

        ToggleAction.ASK_THEN_START -> askNotifications { granted ->
            NotificationStatus.refresh(context, context as? Activity)
            if (granted) {
                startLearning(context)
            } else {
                // Denied just now: the switch stays off and the row already says why.
                Toast.makeText(context, R.string.bg_notif_denied, Toast.LENGTH_LONG).show()
            }
        }

        ToggleAction.REFUSE -> {
            Toast.makeText(context, R.string.bg_notif_denied, Toast.LENGTH_LONG).show()
            NotificationStatus.openSettings(context)
        }
    }
}

/** Start the service and persist the switch as on. */
private fun startLearning(context: Context) {
    BgLearningSwitch.setAutomatic(context, true)
    BgLearningSwitch.setEnabled(context, true)
    val started = runCatching {
        startForegroundService(context, BgLearningService.intent(context, BgLearningService.ACTION_START))
    }.isSuccess
    if (!started) {
        // Nothing is learning, so the card must not claim it is on.
        BgLearningSwitch.setEnabled(context, false)
        Toast.makeText(context, context.getString(R.string.bg_start_failed), Toast.LENGTH_SHORT).show()
    }
}
