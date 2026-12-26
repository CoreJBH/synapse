package com.corejbh.synapse.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.corejbh.synapse.R
import com.corejbh.synapse.SynapseApplication
import com.corejbh.synapse.core.QuizSchedule
import com.corejbh.synapse.core.SelfQuizUi
import com.corejbh.synapse.core.ThermalSample
import com.corejbh.synapse.teacher.BonsaiModel
import com.corejbh.synapse.teacher.DownloadError
import com.corejbh.synapse.teacher.DownloadErrorKind
import com.corejbh.synapse.teacher.LlamaTeacher
import com.corejbh.synapse.teacher.ModelStatus
import com.corejbh.synapse.teacher.describeBytes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The phone's AI in one line and, when something is up to the user, one button.
 *
 * Chat, the learning card and the background-learning row all draw this, from the same
 * state, so no two screens can tell different stories about the model.
 *
 * @param onlyWhenNeeded draw nothing while there is nothing for the user to do or wait for.
 */
@Composable
fun ModelPanel(modifier: Modifier = Modifier, onlyWhenNeeded: Boolean = false) {
    val app = LocalContext.current.applicationContext as SynapseApplication
    val download by app.modelFetch.state.collectAsState()
    val change by app.teacherHealth.changes.collectAsState()
    val status by produceState<ModelStatus>(ModelStatus.Resting, download, change) {
        value = withContext(Dispatchers.IO) {
            ModelStatus.of(download, app.teacherModels.resolve(), app.teacherHealth)
        }
    }
    var asking by remember { mutableStateOf(false) }
    val now = status
    if (onlyWhenNeeded && (now is ModelStatus.Resting || now is ModelStatus.InUse || now is ModelStatus.Loading)) return

    Column(
        modifier
            .fillMaxWidth()
            .background(SynapsePanel, RoundedCornerShape(10.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Text(
            statusText(now),
            color = when (now) {
                is ModelStatus.DownloadFailed, is ModelStatus.LoadFailed -> SynapseBad
                is ModelStatus.Missing, is ModelStatus.WaitingForWifi -> SynapseWarn
                else -> SynapseCyan
            },
            fontSize = 12.sp,
        )
        if (now is ModelStatus.Downloading) {
            LinearProgressIndicator(
                progress = { now.percent / 100f },
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp).height(6.dp),
                color = SynapseCyan,
                trackColor = SynapseBlack,
            )
        }
        Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            when (now) {
                is ModelStatus.Missing ->
                    ModelButton(stringResource(R.string.teacher_download, BonsaiModel.artifact.sizeLabel)) { asking = true }
                is ModelStatus.DownloadFailed ->
                    ModelButton(stringResource(R.string.teacher_download_retry)) { asking = true }
                is ModelStatus.WaitingForWifi -> {
                    ModelButton(stringResource(R.string.model_use_mobile)) { asking = true }
                    ModelButton(stringResource(R.string.teacher_download_cancel)) { app.modelFetch.cancel() }
                }
                is ModelStatus.Downloading, is ModelStatus.Checking ->
                    ModelButton(stringResource(R.string.teacher_download_cancel)) { app.modelFetch.cancel() }
                is ModelStatus.LoadFailed -> {
                    ModelButton(stringResource(R.string.model_try_again)) { app.retryModel() }
                    // The file is checked first and fetched only if it is damaged.
                    ModelButton(stringResource(R.string.model_check_file)) { app.modelFetch.start() }
                }
                else -> Unit
            }
        }
    }

    if (asking) {
        val wifi = remember { app.onWifiNow() }
        AlertDialog(
            onDismissRequest = { asking = false },
            containerColor = SynapsePanel,
            title = { Text(stringResource(R.string.model_ask_title), color = SynapseText, fontSize = 16.sp) },
            text = {
                Text(
                    stringResource(
                        if (wifi) R.string.model_ask_wifi else R.string.model_ask_no_wifi,
                        BonsaiModel.artifact.sizeLabel,
                    ),
                    color = SynapseText,
                    fontSize = 13.sp,
                )
            },
            confirmButton = {
                TextButton(onClick = { asking = false; app.modelFetch.start() }) {
                    Text(
                        stringResource(if (wifi) R.string.model_ask_yes else R.string.model_ask_later_wifi),
                        color = SynapseCyan,
                    )
                }
            },
            dismissButton = {
                Row {
                    if (!wifi) {
                        TextButton(onClick = { asking = false; app.modelFetch.start(allowMobile = true) }) {
                            Text(stringResource(R.string.model_ask_mobile), color = SynapseWarn)
                        }
                    }
                    TextButton(onClick = { asking = false }) {
                        Text(stringResource(R.string.model_ask_no), color = SynapseMuted)
                    }
                }
            },
        )
    }
}

@Composable
private fun ModelButton(label: String, onClick: () -> Unit) {
    Box(
        Modifier
            .background(SynapseCyanDim.copy(alpha = 0.45f), RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 9.dp),
    ) {
        Text(label, color = SynapseText, fontSize = 12.sp)
    }
}

@Composable
private fun statusText(status: ModelStatus): String = when (status) {
    is ModelStatus.Missing -> stringResource(R.string.model_missing)
    is ModelStatus.WaitingForWifi -> stringResource(R.string.model_waiting_wifi)
    is ModelStatus.Downloading -> stringResource(R.string.model_downloading, status.percent)
    is ModelStatus.Checking -> stringResource(R.string.model_checking)
    is ModelStatus.DownloadFailed -> downloadErrorText(status.error)
    is ModelStatus.Loading -> stringResource(R.string.model_loading)
    is ModelStatus.Resting -> stringResource(R.string.model_resting)
    is ModelStatus.InUse -> stringResource(R.string.model_in_use)
    is ModelStatus.LoadFailed -> stringResource(R.string.model_load_failed, loadErrorText(status.reason))
}

/** The engine's own word for it, said plainly where there is a plain way to say it. */
@Composable
private fun loadErrorText(reason: String): String = when {
    reason == LlamaTeacher.LOAD_CRASHED -> stringResource(R.string.model_error_crashed)
    reason in setOf("NOT_GGUF", "TRUNCATED", "FILE_EMPTY", "UNSUPPORTED_VERSION") ->
        stringResource(R.string.model_error_damaged)
    reason == "ENGINE_MISSING" || reason.startsWith("libsynapse_llama") -> stringResource(R.string.model_error_engine)
    reason == "CONTEXT_INIT_FAILED" -> stringResource(R.string.model_error_memory)
    else -> reason
}

@Composable
private fun downloadErrorText(e: DownloadError): String = when (e.kind) {
    DownloadErrorKind.HTTP ->
        if (e.detail.startsWith("text/") || e.detail.startsWith("application/")) {
            stringResource(R.string.teacher_download_failed_page)
        } else {
            stringResource(R.string.teacher_download_failed_http, e.code)
        }
    DownloadErrorKind.NETWORK -> stringResource(R.string.teacher_download_failed_network, e.detail.ifEmpty { "I/O" })
    DownloadErrorKind.SHORT ->
        stringResource(R.string.teacher_download_failed_short, describeBytes(e.actual), describeBytes(e.expected))
    DownloadErrorKind.NOT_GGUF -> stringResource(R.string.teacher_download_failed_not_gguf)
    DownloadErrorKind.SHA_MISMATCH -> stringResource(R.string.teacher_download_failed_sha)
    DownloadErrorKind.SIZE_MISMATCH ->
        stringResource(R.string.teacher_download_failed_size, describeBytes(e.actual), describeBytes(e.expected))
    DownloadErrorKind.DISK -> stringResource(R.string.teacher_download_failed_disk, describeBytes(e.expected))
    DownloadErrorKind.BUSY -> stringResource(R.string.teacher_download_busy)
    DownloadErrorKind.NO_WIFI -> stringResource(R.string.model_waiting_wifi)
}

/** What the self-quiz is doing right now, or what it is waiting for. */
@Composable
fun quizNowText(ui: SelfQuizUi, sample: ThermalSample): String = stringResource(
    if (ui.running) R.string.self_quiz_running
    else when (QuizSchedule.hold(sample)) {
        QuizSchedule.Hold.HOT -> R.string.self_quiz_hold_hot
        QuizSchedule.Hold.LOW_BATTERY -> R.string.self_quiz_hold_battery
        QuizSchedule.Hold.IN_HAND -> R.string.self_quiz_hold_in_hand
        QuizSchedule.Hold.WARM -> R.string.self_quiz_hold_warm
        null -> R.string.self_quiz_resting
    },
)
