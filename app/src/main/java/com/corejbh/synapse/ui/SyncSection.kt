package com.corejbh.synapse.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.corejbh.synapse.R
import com.corejbh.synapse.core.CoreWorker
import com.corejbh.synapse.core.EngineMutations
import com.corejbh.synapse.core.FileStateStore
import com.corejbh.synapse.core.SyncApplyResult
import com.corejbh.synapse.core.SyncApplier
import com.corejbh.synapse.core.SyncBlockReason
import com.corejbh.synapse.core.SyncEnvelope
import com.corejbh.synapse.core.SyncFiles
import com.corejbh.synapse.core.SyncFormat
import com.corejbh.synapse.core.SyncNode
import com.corejbh.synapse.core.SyncPreview
import com.corejbh.synapse.core.SynapseCore
import com.corejbh.synapse.core.TeacherBridge
import com.corejbh.synapse.core.exportEnvelope
import com.corejbh.synapse.core.isoUtc
import com.corejbh.synapse.core.localNode
import com.corejbh.synapse.core.logicalStep
import com.corejbh.synapse.core.previewSync
import com.corejbh.synapse.core.syncFilePort
import com.corejbh.synapse.core.syncPort
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Two-phone state sync: export this core to a `.synapse` file, import one from
 * the other phone. Every import is previewed against the live state and applied
 * through the single [CoreWorker] with rollback, so the file never lands silently.
 */
@Composable
fun SyncSection(
    core: SynapseCore,
    worker: CoreWorker,
    teacher: TeacherBridge?,
    deviceId: String,
    fileStore: FileStateStore,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf("") }
    var failed by remember { mutableStateOf(false) }
    var preview by remember { mutableStateOf<SyncPreview?>(null) }

    val filePort = remember(fileStore) { fileStore.syncFilePort() }

    // ---- export -------------------------------------------------------------
    val createDoc = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument(SyncFiles.MIME)
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        busy = true
        scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                val envelope = worker.withCore { core ->
                    exportEnvelope(core.syncPort(), deviceId, System.currentTimeMillis())
                }
                if (envelope == null) return@withContext null
                val bytes = SyncFormat.encode(envelope)
                val ok = SyncFiles.write(context, uri, bytes)
                if (!ok) null else envelope to bytes.size
            }
            busy = false
            if (outcome == null) {
                failed = true
                note = context.getString(R.string.sync_export_failed, "io")
            } else {
                failed = false
                note = context.getString(
                    R.string.sync_exported,
                    outcome.first.deviceId,
                    groupDigits(outcome.second),
                    groupDigits(outcome.first.logicalStep),
                )
            }
        }
    }

    // ---- import: read → parse → preview --------------------------------------
    val openDoc = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        busy = true
        scope.launch {
            val built = withContext(Dispatchers.IO) {
                val bytes = SyncFiles.read(context, uri) ?: return@withContext null
                val parsed = SyncFormat.decode(bytes)
                val local: SyncNode = worker.withCore { core ->
                    localNode(core.syncPort(), deviceId, fileStore.lastModifiedMs())
                }
                previewSync(local, parsed, bytes.size)
            }
            busy = false
            if (built == null) {
                failed = true
                note = context.getString(R.string.sync_read_failed)
            } else {
                failed = false
                preview = built
            }
        }
    }

    fun startExport() {
        if (busy) return
        // The name carries this device and the logicalStep it was taken at, so
        // two files on one drive never look alike. A seqlock read, no worker trip.
        createDoc.launch(SyncFiles.suggestName(deviceId, core.logicalStep()))
    }

    fun applyNow(envelope: SyncEnvelope) {
        preview = null
        busy = true
        scope.launch {
            val result = worker.withCore { core ->
                // An applied import replaces the whole engine state
                // (`nativeDeserialize`), so it is announced like any other
                // engine move: a batch from before it must not be restorable.
                // A refused import that rolled back is announced too — the
                // cheap mistake is refusing an undo, not deleting a fact.
                EngineMutations.announce(teacher) {
                    SyncApplier(core.syncPort(), filePort).apply(envelope)
                }
            }
            busy = false
            failed = result !is SyncApplyResult.Applied
            note = when (result) {
                is SyncApplyResult.Applied -> context.getString(
                    R.string.sync_applied,
                    groupDigits(result.logicalStep),
                    groupDigits(result.payloadBytes),
                )
                is SyncApplyResult.Failed -> context.getString(
                    R.string.sync_apply_failed,
                    result.reason.code + " — " + result.detail,
                    context.getString(
                        if (result.rolledBack) R.string.sync_rolled_back
                        else R.string.sync_rollback_failed
                    ),
                )
            }
        }
    }

    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        LabAction(stringResource(R.string.sync_export), enabled = !busy) { startExport() }
        LabAction(stringResource(R.string.sync_import), enabled = !busy) { openDoc.launch(SyncFiles.IMPORT_MIME) }
    }
    Spacer(Modifier.height(6.dp))
    Text(
        stringResource(R.string.sync_device, deviceId),
        color = SynapseMuted,
        fontSize = 10.sp,
        fontFamily = FontFamily.Monospace,
    )
    Text(
        when {
            busy -> stringResource(R.string.sync_working)
            note.isNotEmpty() -> note
            else -> stringResource(R.string.sync_subtitle)
        },
        color = if (failed) SynapseBad else if (note.isNotEmpty()) SynapseCyan else SynapseMuted,
        fontSize = 10.sp,
        fontFamily = if (note.isNotEmpty()) FontFamily.Monospace else FontFamily.Default,
        modifier = Modifier.padding(top = 4.dp),
    )

    preview?.let { p ->
        SyncPreviewDialog(
            preview = p,
            onDismiss = { preview = null },
            onConfirm = { envelope -> applyNow(envelope) },
        )
    }
}

/** A small button in the Lab visual language, with an explicit disabled state. */
@Composable
private fun LabAction(label: String, enabled: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .background(SynapsePanel, RoundedCornerShape(10.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Text(
            label,
            color = if (enabled) SynapseCyan else SynapseMuted,
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace,
        )
    }
}

/**
 * The Conflict & Compatibility Preview.
 *
 * Hard blocks leave the confirm button disabled — there is no way past a bad
 * checksum, a newer schema or a truncated file. An older checkpoint is only a
 * warning, but the button says "replace anyway" so the user reads what is lost.
 */
@Composable
private fun SyncPreviewDialog(
    preview: SyncPreview,
    onDismiss: () -> Unit,
    onConfirm: (SyncEnvelope) -> Unit,
) {
    val envelope = preview.envelope
    val local = preview.local
    val incoming = preview.incoming

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = SynapsePanel,
        titleContentColor = SynapseText,
        textContentColor = SynapseText,
        title = {
            Text(stringResource(R.string.sync_preview_title), fontSize = 15.sp)
        },
        text = {
            Column(Modifier.fillMaxWidth()) {
                Row(Modifier.fillMaxWidth().padding(bottom = 4.dp)) {
                    Text("", modifier = Modifier.width(96.dp))
                    Text(
                        stringResource(R.string.sync_col_local),
                        color = SynapseMuted,
                        fontSize = 10.sp,
                        modifier = Modifier.weight(1f),
                        fontFamily = FontFamily.Monospace,
                    )
                    Text(
                        stringResource(R.string.sync_col_incoming),
                        color = SynapseMuted,
                        fontSize = 10.sp,
                        modifier = Modifier.weight(1f),
                        fontFamily = FontFamily.Monospace,
                    )
                }
                CompareRow(
                    stringResource(R.string.sync_row_device),
                    local.deviceId,
                    incoming?.deviceId ?: "—",
                    warn = incoming != null && !preview.sameDevice,
                )
                CompareRow(
                    stringResource(R.string.sync_row_step),
                    groupDigits(local.logicalStep),
                    incoming?.let { groupDigits(it.logicalStep) } ?: "—",
                    warn = preview.olderLogicalStep,
                )
                CompareRow(
                    stringResource(R.string.sync_row_wm_ltm),
                    "${local.wmUsed} / ${local.ltmUsed}",
                    incoming?.let { "${it.wmUsed} / ${it.ltmUsed}" } ?: "—",
                )
                CompareRow(
                    stringResource(R.string.sync_row_schema),
                    "${local.schemaVersion}",
                    incoming?.let { "${it.schemaVersion}" } ?: "—",
                    warn = preview.block == SyncBlockReason.SCHEMA_TOO_NEW,
                )
                CompareRow(
                    stringResource(R.string.sync_row_exported),
                    isoUtc(local.exportedAt),
                    incoming?.let { isoUtc(it.exportedAt) } ?: "—",
                    warn = preview.olderExport,
                )
                CompareRow(
                    stringResource(R.string.sync_row_payload),
                    "—",
                    envelope?.let { "${groupDigits(it.payloadBytes)} B" } ?: "—",
                )
                CompareRow(
                    stringResource(R.string.sync_row_sha),
                    "—",
                    envelope?.let { it.payloadSha256().take(12) + "…" } ?: "—",
                )

                if (preview.block != null) {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        stringResource(R.string.sync_blocked),
                        color = SynapseBad,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        blockReasonText(preview.block),
                        color = SynapseBad,
                        fontSize = 11.sp,
                    )
                    if (preview.blockDetail.isNotEmpty()) {
                        Text(
                            preview.blockDetail,
                            color = SynapseMuted,
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                } else {
                    Spacer(Modifier.height(10.dp))
                    if (preview.olderLogicalStep) {
                        Text(
                            stringResource(R.string.sync_warn_older_step),
                            color = SynapseWarn,
                            fontSize = 11.sp,
                        )
                    }
                    if (preview.olderExport) {
                        Text(
                            stringResource(R.string.sync_warn_older_export),
                            color = SynapseWarn,
                            fontSize = 11.sp,
                        )
                    }
                    Text(
                        stringResource(R.string.sync_replace_note),
                        color = SynapseMuted,
                        fontSize = 10.sp,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            }
        },
        confirmButton = {
            if (envelope != null && preview.importable) {
                TextButton(onClick = { onConfirm(envelope) }) {
                    Text(
                        stringResource(
                            if (preview.needsConfirm) R.string.sync_confirm_force
                            else R.string.sync_confirm_replace
                        ),
                        color = if (preview.needsConfirm) SynapseWarn else SynapseCyan,
                        fontSize = 12.sp,
                    )
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(
                    stringResource(if (preview.importable) R.string.sync_cancel else R.string.sync_close),
                    color = SynapseMuted,
                    fontSize = 12.sp,
                )
            }
        },
    )
}

@Composable
private fun CompareRow(label: String, local: String, incoming: String, warn: Boolean = false) {
    Row(Modifier.fillMaxWidth().padding(vertical = 1.dp)) {
        Text(
            label,
            color = SynapseMuted,
            fontSize = 10.sp,
            modifier = Modifier.width(96.dp),
            fontFamily = FontFamily.Monospace,
        )
        Text(
            local,
            color = SynapseText,
            fontSize = 10.sp,
            modifier = Modifier.weight(1f),
            fontFamily = FontFamily.Monospace,
        )
        Text(
            incoming,
            color = if (warn) SynapseWarn else SynapseText,
            fontSize = 10.sp,
            modifier = Modifier.weight(1f),
            fontFamily = FontFamily.Monospace,
        )
    }
}

@Composable
private fun blockReasonText(reason: SyncBlockReason): String = when (reason) {
    SyncBlockReason.INVALID_MAGIC -> stringResource(R.string.sync_block_magic)
    SyncBlockReason.UNSUPPORTED_CONTAINER -> stringResource(R.string.sync_block_container)
    SyncBlockReason.TRUNCATED -> stringResource(R.string.sync_block_truncated)
    SyncBlockReason.BAD_HEADER -> stringResource(R.string.sync_block_header)
    SyncBlockReason.CHECKSUM -> stringResource(R.string.sync_block_checksum)
    SyncBlockReason.PAYLOAD_MAGIC -> stringResource(R.string.sync_block_payload)
    SyncBlockReason.SCHEMA_TOO_NEW -> stringResource(R.string.sync_block_schema_new)
    SyncBlockReason.SCHEMA_INVALID -> stringResource(R.string.sync_block_schema_invalid)
}
