package com.corejbh.synapse.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.ContextCompat.startForegroundService
import com.corejbh.synapse.R
import com.corejbh.synapse.bg.BgLearningService
import com.corejbh.synapse.bg.BgLearningSwitch
import com.corejbh.synapse.core.AutoRunReport
import com.corejbh.synapse.core.AutoRunStep

/** UI state of the one-touch Auto Run, shared by Lab and Bench. */
class AutoRunUi {
    var running by mutableStateOf(false)
    var steps by mutableStateOf<List<AutoRunStep>>(emptyList())
    var log by mutableStateOf("")
    var logPath by mutableStateOf("")
    var copied by mutableStateOf(false)
    var report by mutableStateOf<AutoRunReport?>(null)
}

@Composable
fun AutoRunPanel(ui: AutoRunUi, onRun: () -> Unit, environment: String) {
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    val report = ui.report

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
        Box(
            Modifier
                .background(
                    if (ui.running) SynapsePanel else SynapseCyanDim.copy(alpha = 0.45f),
                    RoundedCornerShape(10.dp),
                )
                .clickable(enabled = !ui.running) { onRun() }
                .padding(horizontal = 14.dp, vertical = 11.dp),
        ) {
            Text(
                if (ui.running) stringResource(R.string.auto_run_running) else stringResource(R.string.auto_run_start),
                color = if (ui.running) SynapseMuted else SynapseText,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
            )
        }
    }

    if (ui.steps.isEmpty() && !ui.running) {
        Text(
            stringResource(R.string.auto_run_idle),
            color = SynapseMuted,
            fontSize = 10.sp,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier.padding(top = 6.dp),
        )
    }

    ui.steps.forEach { step ->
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

    if (ui.log.isNotEmpty()) {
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
                        clipboard.setText(AnnotatedString(ui.log))
                        ui.copied = true
                    }
                    .padding(horizontal = 10.dp, vertical = 7.dp),
            ) {
                Text(
                    if (ui.copied) stringResource(R.string.auto_run_copied) else stringResource(R.string.auto_run_copy),
                    color = SynapseCyan,
                    fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }
        if (ui.logPath.isNotEmpty()) {
            Text(ui.logPath, color = SynapseMuted, fontSize = 9.sp, fontFamily = FontFamily.Monospace)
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
                ui.log,
                color = SynapseText,
                fontSize = 9.sp,
                fontFamily = FontFamily.Monospace,
            )
        }
    }

    Spacer(Modifier.height(10.dp))
    BackgroundLearningRow(context = context)
}

@Composable
private fun BackgroundLearningRow(context: Context) {
    // One switch, shared with the service: the card's Pause button writes it too,
    // and Lab re-reads it whenever the card comes up.
    val on by BgLearningSwitch.enabled.collectAsState()
    LaunchedEffect(context) { BgLearningSwitch.refresh(context) }
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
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
                    "NORMAL 100/1000 ms · BURST 400/100 ms (charging / screen off) · " +
                        "THROTTLE 20/800 ms · PAUSE ≤ 41 °C",
                ),
                color = SynapseMuted,
                fontSize = 9.sp,
            )
        }
        Switch(
            checked = on,
            onCheckedChange = { next -> setBackgroundLearning(context, next) },
        )
    }
}

/**
 * Flip the one background-learning switch and start / stop the service with it.
 *
 * Off is a real stop: the service removes its card, checkpoints and shuts down,
 * and the switch is persisted so neither a guard auto-resume nor a sticky
 * restart brings it back. On starts the foreground service again.
 */
fun setBackgroundLearning(context: Context, on: Boolean) {
    if (on && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        if (!granted) {
            (context as? Activity)?.let {
                ActivityCompat.requestPermissions(it, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 41)
            }
        }
    }
    if (!on) {
        BgLearningSwitch.setEnabled(context, false)
        runCatching { context.startService(BgLearningService.intent(context, BgLearningService.ACTION_STOP)) }
        return
    }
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
