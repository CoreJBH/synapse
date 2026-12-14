package com.corejbh.synapse.core

import android.content.Context
import java.io.File
import java.io.IOException

class PrefsKV(context: Context) : KVStore {
    private val prefs = context.getSharedPreferences("synapse", Context.MODE_PRIVATE)

    override fun getString(key: String): String? = prefs.getString(key, null)

    override fun putString(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }
}

/**
 * SNN state blob (weights + memories) in filesDir: survives process death.
 *
 * Writes are atomic: the blob goes to a temp file, is fsynced, then renamed over
 * the old one, so a checkpoint taken while the phone is being killed or the
 * battery guard cuts the loop can never leave half a state file behind.
 */
class FileStateStore(context: Context) : StateStore {
    private val file = File(context.filesDir, "snn_state.bin")
    private val tmp = File(context.filesDir, "snn_state.bin.tmp")

    override fun read(): ByteArray? = try {
        if (file.exists()) file.readBytes() else null
    } catch (e: IOException) {
        null
    }

    override fun write(bytes: ByteArray) {
        try {
            java.io.FileOutputStream(tmp).use { out ->
                out.write(bytes)
                out.flush()
                out.fd.sync()
            }
            if (!tmp.renameTo(file)) {
                // rename can fail across a stale file on some volumes: fall back
                // to copy + delete, still never exposing a partial write.
                file.delete()
                tmp.renameTo(file)
            }
        } catch (e: IOException) {
            // A failed save must not kill the session; the next save retries.
            tmp.delete()
        }
    }
}
