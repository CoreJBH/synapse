package com.corejbh.synapse.core

/**
 * v0.6.8 — the int64 counter contract shared with `snn_core.cpp`.
 *
 * The phone's saved `SYN1` v3 blob had `timestep`, `sequenceId`, `ltp` and `ltd`
 * as signed 32-bit counters. Past `INT32_MAX` they wrapped negative (the device
 * report read `LTP -1638779978 / LTD -538303958` at `t=1586237816`). The C++
 * deserializer ([Engine]'s `deserialize`) migrates a v3 blob by re-reading the
 * raw bit pattern as `uint32_t` and widening it to `int64_t`; this object is the
 * same rule in Kotlin, so `EngineCountersTest` pins the arithmetic the phone
 * runs, and the blob layout is written down where a reader can compare it with
 * the C++ (`snn_core.h` `layout`, `kVersion`).
 *
 * Blob layout (`SYN1`, little-endian):
 *
 * ```
 *   0   magic "SYN1"                 16  int32 counters[16]
 *   4   int32 version (3, 4 or 5)         counter[1] timestep   counter[2] seqId
 *   8   int32 total length                counter[7] ltp        counter[8] ltd
 *   12  int32 checksum (FNV-1a, 16..len) 80 int64 wide[4] {timestep, seqId, ltp, ltd}  (v4 on)
 * ```
 *
 * v5 (0.8.0) keeps everything read here; it replaces the eight dense memories with
 * the memory network at the end of the blob.
 */
object EngineCounters {

    const val BLOB_MAGIC = "SYN1"
    const val BLOB_VERSION_LEGACY = 3
    const val BLOB_VERSION_WIDE = 4  // first version with the int64 block
    const val BLOB_VERSION = 5
    const val COUNTERS_OFFSET = 16
    const val COUNTER_COUNT = 16
    const val WIDE_OFFSET = COUNTERS_OFFSET + COUNTER_COUNT * 4  // 80
    const val WIDE_COUNT = 4
    const val WIDE_BYTES = WIDE_COUNT * 8

    /** Counters decoded from a saved engine blob. */
    data class BlobCounters(
        val timestep: Long,
        val sequenceId: Long,
        val ltp: Long,
        val ltd: Long,
        val legacy: Boolean,
    )

    /**
     * Re-read a wrapped legacy int32 counter as its original unsigned 32-bit
     * count, widened to Long: `-1638779978` → `2656187318`. A positive value is
     * returned unchanged.
     */
    fun recoverLegacyInt32(raw: Int): Long = raw.toLong() and 0xFFFF_FFFFL

    /** `n + 1`, saturating at [Long.MAX_VALUE] instead of wrapping negative. */
    fun saturatingIncrement(value: Long): Long =
        if (value >= Long.MAX_VALUE) Long.MAX_VALUE else value + 1

    /**
     * Read the four 64-bit counters from a `SYN1` v3, v4 or v5 blob, applying the
     * same migration as the C++ deserializer. Returns null for a blob that is
     * too short, has the wrong magic, an unknown version, or a negative int64
     * counter.
     */
    fun readBlobCounters(blob: ByteArray?): BlobCounters? {
        if (blob == null || blob.size < WIDE_OFFSET) return null
        if (String(blob, 0, 4, Charsets.US_ASCII) != BLOB_MAGIC) return null
        val version = int32Le(blob, 4)
        return when (version) {
            BLOB_VERSION_LEGACY -> BlobCounters(
                timestep = recoverLegacyInt32(int32Le(blob, COUNTERS_OFFSET + 1 * 4)),
                sequenceId = recoverLegacyInt32(int32Le(blob, COUNTERS_OFFSET + 2 * 4)),
                ltp = recoverLegacyInt32(int32Le(blob, COUNTERS_OFFSET + 7 * 4)),
                ltd = recoverLegacyInt32(int32Le(blob, COUNTERS_OFFSET + 8 * 4)),
                legacy = true,
            )
            in BLOB_VERSION_WIDE..BLOB_VERSION -> {
                if (blob.size < WIDE_OFFSET + WIDE_BYTES) return null
                val wide = LongArray(WIDE_COUNT) { int64Le(blob, WIDE_OFFSET + it * 8) }
                if (wide.any { it < 0L }) return null
                BlobCounters(wide[0], wide[1], wide[2], wide[3], legacy = false)
            }
            else -> null
        }
    }

    /**
     * The version of a blob an older app wrote, or 0 when it is this app's own
     * format or not an engine blob. The first save after an update writes the new
     * format, which the older app cannot read back.
     */
    fun olderFormat(blob: ByteArray?): Int {
        if (blob == null || blob.size < COUNTERS_OFFSET) return 0
        if (String(blob, 0, 4, Charsets.US_ASCII) != BLOB_MAGIC) return 0
        val version = int32Le(blob, 4)
        return if (version in 1 until BLOB_VERSION) version else 0
    }

    /** Little-endian int32 at [offset] (blobs are written little-endian). */
    fun int32Le(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)

    /** Little-endian int64 at [offset]. */
    fun int64Le(bytes: ByteArray, offset: Int): Long =
        (int32Le(bytes, offset).toLong() and 0xFFFF_FFFFL) or
            (int32Le(bytes, offset + 4).toLong() shl 32)

    /** Test/blob-writer helper: write a little-endian int32. */
    fun putInt32Le(bytes: ByteArray, offset: Int, value: Int) {
        bytes[offset] = (value and 0xFF).toByte()
        bytes[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        bytes[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        bytes[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }

    /** Test/blob-writer helper: write a little-endian int64. */
    fun putInt64Le(bytes: ByteArray, offset: Int, value: Long) {
        putInt32Le(bytes, offset, value.toInt())
        putInt32Le(bytes, offset + 4, (value ushr 32).toInt())
    }
}
