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

/** SNN state blob (weights + memories) in filesDir: survives process death. */
class FileStateStore(context: Context) : StateStore {
    private val file = File(context.filesDir, "snn_state.bin")

    override fun read(): ByteArray? = try {
        if (file.exists()) file.readBytes() else null
    } catch (e: IOException) {
        null
    }

    override fun write(bytes: ByteArray) {
        try {
            file.writeBytes(bytes)
        } catch (e: IOException) {
            // A failed save must not kill the session; the next save retries.
        }
    }
}
