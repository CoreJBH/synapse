package com.corejbh.synapse.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v0.6.8 — the int64 counter contract with `snn_core.cpp`.
 *
 * The phone's saved `SYN1` v3 blob wrapped `timestep`, `sequenceId`, `ltp` and
 * `ltd` negative at `INT32_MAX` (the device report: `LTP -1638779978 / LTD
 * -538303958`). The C++ deserializer recovers them as `static_cast<uint32_t>`
 * → `int64_t`; [EngineCounters] is the same rule on the JVM, so these tests pin
 * the arithmetic and the blob offsets without needing the native library.
 */
class EngineCountersTest {

    private fun blob(version: Int, size: Int = 200): ByteArray {
        val b = ByteArray(size)
        "SYN1".toByteArray(Charsets.US_ASCII).copyInto(b, 0)
        EngineCounters.putInt32Le(b, 4, version)
        return b
    }

    @Test
    fun aWrappedLegacyInt32RecoversItsUnsignedCount() {
        // The exact two numbers from [chat2-20261219] on the phone.
        assertEquals(2_656_187_318L, EngineCounters.recoverLegacyInt32(-1_638_779_978))
        assertEquals(3_756_663_338L, EngineCounters.recoverLegacyInt32(-538_303_958))
        // A count that never wrapped is unchanged; INT32_MAX stays positive.
        assertEquals(0L, EngineCounters.recoverLegacyInt32(0))
        assertEquals(123_456L, EngineCounters.recoverLegacyInt32(123_456))
        assertEquals(2_147_483_647L, EngineCounters.recoverLegacyInt32(Int.MAX_VALUE))
        // The unsigned view is what [Integer.toUnsignedLong] gives.
        assertEquals(
            Integer.toUnsignedLong(-1_638_779_978),
            EngineCounters.recoverLegacyInt32(-1_638_779_978),
        )
        // Never negative.
        assertTrue(EngineCounters.recoverLegacyInt32(Int.MIN_VALUE) > 0)
    }

    @Test
    fun saturatingIncrementStopsAtLongMaxAndNeverWraps() {
        assertEquals(1L, EngineCounters.saturatingIncrement(0L))
        assertEquals(1_586_237_817L, EngineCounters.saturatingIncrement(1_586_237_816L))
        assertEquals(Long.MAX_VALUE, EngineCounters.saturatingIncrement(Long.MAX_VALUE))
        assertEquals(
            Long.MAX_VALUE,
            EngineCounters.saturatingIncrement(EngineCounters.saturatingIncrement(Long.MAX_VALUE)),
        )
        assertTrue(EngineCounters.saturatingIncrement(Long.MAX_VALUE) > 0)
    }

    @Test
    fun aLegacyV3BlobRecoversAllFourWrappedCounters() {
        val b = blob(EngineCounters.BLOB_VERSION_LEGACY)
        val rawTs = -1_638_779_978
        val rawLtp = -1_638_779_978
        val rawLtd = -538_303_958
        EngineCounters.putInt32Le(b, EngineCounters.COUNTERS_OFFSET + 1 * 4, rawTs)
        EngineCounters.putInt32Le(b, EngineCounters.COUNTERS_OFFSET + 2 * 4, rawTs)
        EngineCounters.putInt32Le(b, EngineCounters.COUNTERS_OFFSET + 7 * 4, rawLtp)
        EngineCounters.putInt32Le(b, EngineCounters.COUNTERS_OFFSET + 8 * 4, rawLtd)
        EngineCounters.putInt32Le(b, EngineCounters.COUNTERS_OFFSET + 9 * 4, 8) // memCount

        val c = EngineCounters.readBlobCounters(b)
        assertNotNull(c)
        assertTrue(c!!.legacy)
        assertEquals(2_656_187_318L, c.timestep)
        assertEquals(2_656_187_318L, c.sequenceId)
        assertEquals(2_656_187_318L, c.ltp)
        assertEquals(3_756_663_338L, c.ltd)
        assertTrue(c.timestep > 0 && c.sequenceId > 0 && c.ltp > 0 && c.ltd > 0)
    }

    @Test
    fun aV4OrV5BlobReadsTheExact64BitValuesAfterTheCounterBlock() {
        for (version in listOf(4, 5)) readsWideCounters(blob(version))
    }

    private fun readsWideCounters(b: ByteArray) {
        val ts = 5_000_000_000L
        val ltp = 6_500_000_000L
        val ltd = 9_000_000_000L
        EngineCounters.putInt64Le(b, EngineCounters.WIDE_OFFSET + 0, ts)
        EngineCounters.putInt64Le(b, EngineCounters.WIDE_OFFSET + 8, ts)
        EngineCounters.putInt64Le(b, EngineCounters.WIDE_OFFSET + 16, ltp)
        EngineCounters.putInt64Le(b, EngineCounters.WIDE_OFFSET + 24, ltd)
        // The int32 mirrors in the header are saturated at INT32_MAX, not read.
        EngineCounters.putInt32Le(b, EngineCounters.COUNTERS_OFFSET + 1 * 4, Int.MAX_VALUE)
        EngineCounters.putInt32Le(b, EngineCounters.COUNTERS_OFFSET + 7 * 4, Int.MAX_VALUE)

        val c = EngineCounters.readBlobCounters(b)
        assertNotNull(c)
        assertTrue(!c!!.legacy)
        assertEquals(ts, c.timestep)
        assertEquals(ltp, c.ltp)
        assertEquals(ltd, c.ltd)
    }

    @Test
    fun aNegativeV4CounterIsRejectedInsteadOfRecovered() {
        val b = blob(EngineCounters.BLOB_VERSION)
        EngineCounters.putInt64Le(b, EngineCounters.WIDE_OFFSET + 16, -1L)
        assertNull("a v4 wide block is signed; negative is corrupt", EngineCounters.readBlobCounters(b))
    }

    @Test
    fun shortWrongMagicAndUnknownVersionBlobsAreRejected() {
        assertNull(EngineCounters.readBlobCounters(null))
        assertNull(EngineCounters.readBlobCounters(ByteArray(10)))
        val wrongMagic = blob(EngineCounters.BLOB_VERSION)
        wrongMagic[0] = 'X'.code.toByte()
        assertNull(EngineCounters.readBlobCounters(wrongMagic))
        assertNull(EngineCounters.readBlobCounters(blob(2)))
        assertNull(EngineCounters.readBlobCounters(blob(6)))
        // A v4 version tag on a blob without the 32-byte wide block is refused.
        assertNull(EngineCounters.readBlobCounters(blob(EngineCounters.BLOB_VERSION, size = 100)))
    }

    @Test
    fun onlyAnOlderFormatIsWorthABackup() {
        assertEquals(3, EngineCounters.olderFormat(blob(3)))
        assertEquals(4, EngineCounters.olderFormat(blob(4)))
        assertEquals("this app's own format", 0, EngineCounters.olderFormat(blob(5)))
        assertEquals("a newer one is not ours to judge", 0, EngineCounters.olderFormat(blob(6)))
        assertEquals(0, EngineCounters.olderFormat(null))
        assertEquals(0, EngineCounters.olderFormat(ByteArray(64)))
    }

    @Test
    fun blobLayoutMatchesTheNativeContract() {
        assertEquals("SYN1", EngineCounters.BLOB_MAGIC)
        assertEquals(3, EngineCounters.BLOB_VERSION_LEGACY)
        assertEquals(5, EngineCounters.BLOB_VERSION)
        assertEquals(16, EngineCounters.COUNTERS_OFFSET)
        assertEquals(80, EngineCounters.WIDE_OFFSET)
        assertEquals(32, EngineCounters.WIDE_BYTES)
    }
}
