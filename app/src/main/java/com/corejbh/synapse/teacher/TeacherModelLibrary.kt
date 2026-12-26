package com.corejbh.synapse.teacher

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.corejbh.synapse.core.KVStore
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale

/**
 * Where the phone keeps its teacher model.
 *
 * One folder — `filesDir/models` — holding `.gguf` files, exactly Coradian's
 * layout, because the same model file can be copied between the two apps and the
 * engine is the same engine. Two ways in, both deliberately explicit:
 *
 *  - **SAF / Download**: the Lab's "Import model" button opens the system file
 *    picker and copies the chosen `.gguf` into `files/models`. This is how a
 *    model that was downloaded to `Download/` reaches the app without any
 *    storage permission: the user picks the file once, and the copy belongs to
 *    the app.
 *  - **a path already in the app's own storage**: [configure] stores an absolute
 *    path in prefs (app-private dirs, or `getExternalFilesDir`), used as-is when
 *    it exists.
 *
 * Nothing is committed to the repository and nothing is downloaded here: a
 * `.gguf` is hundreds of megabytes of third-party weights, so the file is the
 * phone's, and [resolve] returning null is a normal state ([TeacherHealth] says
 * so and the rule-based teacher runs).
 */
class TeacherModelLibrary(
    private val context: Context,
    private val kv: KVStore? = null,
) {

    private val dir: File
        get() = File(context.filesDir, "models")

    fun directory(): File {
        val d = dir
        if (!d.exists()) d.mkdirs()
        return d
    }

    /** Every `.gguf` in the model folder, smallest name first (stable order). */
    fun files(): List<File> = directory()
        .listFiles { f -> f.isFile && f.name.endsWith(".gguf", true) && !f.name.endsWith(".part", true) }
        ?.sortedBy { it.name.lowercase(Locale.ROOT) }
        ?: emptyList()

    /** The path stored by [configure], when it still points at a readable file. */
    fun configured(): File? {
        val path = kv?.getString(KEY_PATH)?.takeIf { it.isNotBlank() } ?: return null
        val file = File(path)
        return if (file.isFile && file.canRead()) file else null
    }

    fun configure(path: String?) {
        if (path.isNullOrBlank()) kv?.putString(KEY_PATH, "") else kv?.putString(KEY_PATH, path)
    }

    /**
     * The model the teacher should use.
     *
     * Preference: the configured path, then the model this version downloads, then the
     * first `.gguf` by name. A wrong-but-valid GGUF still runs — the engine reads its
     * architecture, and the Lab prints which one it got.
     */
    fun resolve(): File? {
        configured()?.let { return it }
        val all = files()
        if (all.isEmpty()) return null
        return all.firstOrNull { BonsaiModel.writes(it) } ?: all.first()
    }

    /** The name of the file in use, for the Lab line. */
    fun displayName(): String = resolve()?.name ?: ""

    /**
     * Copies a SAF document into `files/models`.
     *
     * The copy goes to `<name>.part` first and is renamed only after the GGUF
     * magic has been verified, so a half-copied or wrong file never becomes a
     * model the engine tries to load. A name collision gets `-2`, `-3`, … rather
     * than overwriting a model the user already had.
     */
    @Throws(IOException::class)
    fun importFrom(uri: Uri, displayName: String? = null): File {
        val resolver = context.contentResolver
        val rawName = (displayName ?: nameOf(uri))?.takeIf { it.isNotBlank() }
            ?: uri.lastPathSegment?.substringAfterLast('/')
            ?: "model.gguf"
        val safeName = rawName.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "model.gguf" }
        val name = if (safeName.endsWith(".gguf", true)) safeName else "$safeName.gguf"

        directory()
        var target = File(dir, name)
        var counter = 2
        while (target.exists()) {
            val stem = name.substringBeforeLast('.')
            target = File(dir, "$stem-$counter.gguf")
            counter++
        }
        val part = File(dir, target.name + ".part")
        try {
            resolver.openInputStream(uri)?.use { input ->
                FileOutputStream(part).use { output -> input.copyTo(output) }
            } ?: throw IOException("cannot open the chosen file")
            if (!hasGgufMagic(part)) throw IOException("not a GGUF file")
            if (!part.renameTo(target)) throw IOException("cannot store the model")
            return target
        } finally {
            if (part.exists()) part.delete()
        }
    }

    /** The name the file picker shows; the address alone often ends in a bare number. */
    private fun nameOf(uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { row ->
            if (row.moveToFirst()) row.getString(0) else null
        }
    }.getOrNull()

    /** First four bytes `GGUF`, checked in Kotlin so it works before the engine loads. */
    private fun hasGgufMagic(file: File): Boolean {
        if (file.length() < 8) return false
        val head = ByteArray(4)
        file.inputStream().use { it.read(head) }
        return head[0] == 'G'.code.toByte() && head[1] == 'G'.code.toByte() &&
            head[2] == 'U'.code.toByte() && head[3] == 'F'.code.toByte()
    }

    companion object {
        private const val KEY_PATH = "synapse.teacher.model.path"
    }
}
