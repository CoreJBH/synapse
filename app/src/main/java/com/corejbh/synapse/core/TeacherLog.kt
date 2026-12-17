package com.corejbh.synapse.core

import java.io.File

/**
 * `teacher.log` — one line per judged batch, plus the model's state.
 *
 * The Lab shows the same numbers live; this file is what survives the screen
 * being closed, and what a report is copied from. It is bounded like
 * `bg_learn.log` ([MAX_BYTES]): the oldest half is dropped when it grows, so a
 * phone running for weeks does not accumulate a log larger than the model it
 * describes. Timestamps are UTC ISO-8601, one record per line, greppable.
 */
object TeacherLog {

    const val NAME = "teacher.log"
    const val MAX_BYTES = 128 * 1024

    /** Appends one record, creating the file and rolling it over when needed. */
    fun append(dir: File, atMs: Long, record: String) {
        runCatching {
            val file = File(dir, NAME)
            if (file.length() > MAX_BYTES) roll(file)
            file.appendText("${isoUtc(atMs)} $record\n")
        }
    }

    /**
     * Keeps the newest half. A rename would leave a second file behind; rewriting
     * the tail in place keeps exactly one `teacher.log` on the phone.
     */
    private fun roll(file: File) {
        val bytes = file.readBytes()
        val keepFrom = bytes.size / 2
        // Start at the first newline after the cut so the file begins on a record.
        var start = keepFrom
        while (start < bytes.size && bytes[start] != '\n'.code.toByte()) start++
        if (start < bytes.size) start++
        file.writeBytes(bytes.copyOfRange(start, bytes.size))
    }
}
