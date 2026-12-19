package com.corejbh.synapse.core

import android.content.Context
import android.net.Uri
import java.io.FileOutputStream

/**
 * Android side of the two ports in `StateSync.kt`.
 *
 * Everything here is a thin adapter: the engine port forwards to the same JNI
 * calls the rest of the app uses, the file port to `FileStateStore`'s atomic
 * write. The import/rollback logic itself stays in pure Kotlin so it is tested
 * on the JVM.
 */

/** The engine's `timestep`, named the one way the sync surfaces use. */
fun SynapseCore.logicalStep(): Long = timestep()

/** [SyncEnginePort] over the one native engine. */
fun SynapseCore.syncPort(): SyncEnginePort = object : SyncEnginePort {
    override fun snapshot(): ByteArray? = snapshotState()
    override fun applyState(bytes: ByteArray): Boolean = restoreState(bytes)
    override fun logicalStep(): Long = timestep()
    override fun wmUsed(): Int = hdcWmUsed()
    override fun ltmUsed(): Int = hdcLtmUsed()
    override fun resTotalSteps(): Int = resTotalSteps()
}

/** [SyncFilePort] over `filesDir/snn_state.bin`. */
fun FileStateStore.syncFilePort(): SyncFilePort = object : SyncFilePort {
    override fun read(): ByteArray? = this@syncFilePort.read()
    override fun write(bytes: ByteArray): Boolean = writeAtomic(bytes)
    override fun delete(): Boolean = this@syncFilePort.delete()
}

/**
 * Storage Access Framework I/O: the user picks the file, this app never asks for
 * storage permission and never touches the network. A `.synapse` file can travel
 * by Quick Share, LocalSend, USB, or any drive app — all of them hand back a Uri.
 */
object SyncFiles {

    const val MIME = "application/octet-stream"
    const val EXTENSION = ".synapse"

    /** OpenDocument needs a list; some pickers only offer the wildcard type. */
    val IMPORT_MIME = arrayOf(MIME, "*/*")

    fun suggestName(deviceId: String, logicalStep: Long): String =
        "synapse-$deviceId-$logicalStep$EXTENSION"

    fun read(context: Context, uri: Uri): ByteArray? = runCatching {
        context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
    }.getOrNull()

    /**
     * `"wt"` truncates first: CreateDocument can hand back a Uri to an existing
     * file the user chose to replace, and appending would corrupt the envelope.
     */
    fun write(context: Context, uri: Uri, bytes: ByteArray): Boolean = runCatching {
        val stream = context.contentResolver.openOutputStream(uri, "wt")
            ?: return@runCatching false
        stream.use { out ->
            out.write(bytes)
            out.flush()
            if (out is FileOutputStream) out.fd.sync()
        }
        true
    }.getOrDefault(false)
}
