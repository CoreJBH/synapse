package com.corejbh.synapse.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The buffer layout is a contract with C++: these numbers are asserted, not assumed. */
class BufferLayoutTest {

    @Test
    fun totalSizeMatchesNativeBuffer() {
        // v0.6.8: 38,400 + the 32-byte int64 counter block {timestep, seqId, ltp, ltd}.
        assertEquals(38432, BufferLayout.TOTAL)
        assertEquals(38432, BufferLayout.TOTAL)
    }

    @Test
    fun headerFieldsAreInt32Aligned() {
        val header = listOf(
            BufferLayout.VERSION_COUNTER, BufferLayout.TIMESTEP, BufferLayout.SEQUENCE_ID,
            BufferLayout.DROPPED_EVENTS, BufferLayout.SEED, BufferLayout.BUFFER_BYTES,
            BufferLayout.NEURON_COUNT, BufferLayout.SYNAPSE_COUNT, BufferLayout.RING_COUNT,
            BufferLayout.RING_HEAD, BufferLayout.LTP_COUNT, BufferLayout.LTD_COUNT,
            BufferLayout.MEMORY_COUNT, BufferLayout.LAST_RECALL_SERIAL,
            BufferLayout.LAST_RECALL_SCORE_PPM, BufferLayout.FLAGS,
        )
        header.forEach { assertEquals(0, it % 4) }
        assertEquals(16, header.size)
        assertEquals(64, BufferLayout.VMEM)
    }

    @Test
    fun sectionsDoNotOverlapAndEndInsideTheBuffer() {
        data class Section(val name: String, val start: Int, val bytes: Int)
        val sections = listOf(
            Section("vmem", BufferLayout.VMEM, BufferLayout.NEURONS * 4),
            Section("theta", BufferLayout.THETA, BufferLayout.NEURONS * 4),
            Section("mask", BufferLayout.SPIKE_MASK, (BufferLayout.NEURONS / 32) * 4),
            Section("ring", BufferLayout.RING, BufferLayout.RING_CAP * BufferLayout.RING_STRIDE),
            Section("dw", BufferLayout.DW_TABLE, BufferLayout.DW_CAP * BufferLayout.DW_STRIDE),
            Section(
                "grid", BufferLayout.WEIGHT_GRID,
                BufferLayout.GRID_N * BufferLayout.GRID_N * 2,
            ),
            Section("sig", BufferLayout.MEMORY_SIGNATURE, BufferLayout.MAX_MEMORIES * 32),
            Section("score", BufferLayout.MEMORY_SCORE, BufferLayout.MAX_MEMORIES * 4),
            Section(
                "hdc", BufferLayout.MEMORY_HDC,
                BufferLayout.MAX_MEMORIES * BufferLayout.HDC_DIM * 2,
            ),
            Section("activity", BufferLayout.ACTIVITY, BufferLayout.NEURONS * 4),
            Section("telemetry", BufferLayout.TELEMETRY, 32),
        )
        var cursor = 64
        for (s in sections) {
            assertTrue("${s.name} starts at/after the previous section", s.start >= cursor)
            assertEquals("${s.name} is 4-byte aligned", 0, s.start % 4)
            cursor = s.start + s.bytes
            assertTrue("${s.name} fits in the buffer", cursor <= BufferLayout.TOTAL)
        }
    }

    @Test
    fun hdcTelemetryBlockFitsInReservedPadding() {
        assertEquals(38304, BufferLayout.HDC_TELEMETRY)
        assertEquals(48, BufferLayout.HDC_TELEMETRY_BYTES)
        assertTrue(BufferLayout.HDC_TELEMETRY % 4 == 0)
        assertTrue(BufferLayout.HDC_TELEMETRY + BufferLayout.HDC_TELEMETRY_BYTES <= BufferLayout.TOTAL)
        // The old telemetry block ends where the HDC block begins.
        assertEquals(BufferLayout.TELEMETRY + 32, BufferLayout.HDC_TELEMETRY)
        assertEquals(38304, BufferLayout.HDC_TEL_WM_USED)
        assertEquals(38348, BufferLayout.HDC_TEL_LAST_TAG)
        assertEquals(64, BufferLayout.HDC_WM_SLOTS)
        assertEquals(256, BufferLayout.HDC_LTM_SLOTS)
        assertEquals(3, BufferLayout.HDC_CONSOLIDATE_HITS)
    }

    @Test
    fun stage2ReservoirBlockIsAdjacentAndInsideTheBuffer() {
        assertEquals(38352, BufferLayout.RESERVOIR_TELEMETRY)
        assertEquals(48, BufferLayout.RESERVOIR_TELEMETRY_BYTES)
        // Stage 1 ends exactly where Stage 2 begins: no overlap, nothing lost.
        assertEquals(BufferLayout.HDC_TELEMETRY + BufferLayout.HDC_TELEMETRY_BYTES,
            BufferLayout.RESERVOIR_TELEMETRY)
        // v0.6.8: the int64 counter block starts right after Stage 2 and ends the buffer.
        assertEquals(BufferLayout.COUNTER64,
            BufferLayout.RESERVOIR_TELEMETRY + BufferLayout.RESERVOIR_TELEMETRY_BYTES)
        assertEquals(BufferLayout.TOTAL,
            BufferLayout.COUNTER64 + BufferLayout.COUNTER64_BYTES)
        // The 12 int32 fields are contiguous from 38352 to 38396.
        val fields = listOf(
            BufferLayout.RES_TEL_NEURONS, BufferLayout.RES_TEL_SYNAPSES,
            BufferLayout.RES_TEL_ACTIVE, BufferLayout.RES_TEL_MEAN_RATE_PPM,
            BufferLayout.RES_TEL_RHO_PPM, BufferLayout.RES_TEL_EI_RATIO_Q8,
            BufferLayout.RES_TEL_READOUT_PPM, BufferLayout.RES_TEL_ORDER_CLASS,
            BufferLayout.RES_TEL_ARENA_BYTES, BufferLayout.RES_TEL_TOTAL_STEPS,
            BufferLayout.RES_TEL_SATURATIONS, BufferLayout.RES_TEL_STEP_US,
        )
        assertEquals(12, fields.size)
        fields.forEachIndexed { i, off ->
            assertEquals("field $i", 38352 + i * 4, off)
            assertEquals("field $i aligned", 0, off % 4)
        }
        assertEquals(1024, BufferLayout.RES_NEURONS)
        assertEquals(1024, BufferLayout.RES_EXCITATORY + BufferLayout.RES_INHIBITORY)
        assertEquals(819, BufferLayout.RES_EXCITATORY)
        assertEquals(16384, BufferLayout.RES_SYNAPSES)
    }

    @Test
    fun int64CounterBlockIsAppendedAfterStage2AndRoundTrips() {
        assertEquals(38400, BufferLayout.COUNTER64)
        assertEquals(38400, BufferLayout.TIMESTEP64)
        assertEquals(38408, BufferLayout.SEQUENCE_ID64)
        assertEquals(38416, BufferLayout.LTP_COUNT64)
        assertEquals(38424, BufferLayout.LTD_COUNT64)
        assertEquals(32, BufferLayout.COUNTER64_BYTES)
        assertEquals(0, BufferLayout.TIMESTEP64 % 8)
        assertEquals(0, BufferLayout.SEQUENCE_ID64 % 8)
        assertEquals(0, BufferLayout.LTP_COUNT64 % 8)
        assertEquals(0, BufferLayout.LTD_COUNT64 % 8)
        // A direct buffer with the same size carries the four Long values at the
        // documented offsets (little-endian like the phone).
        val buf = java.nio.ByteBuffer.allocateDirect(BufferLayout.TOTAL)
            .order(java.nio.ByteOrder.nativeOrder())
        val ts = 1_586_237_816L + 5_000_000_000L
        val ltp = 2_656_187_318L
        val ltd = 3_756_663_338L
        buf.putLong(BufferLayout.TIMESTEP64, ts)
        buf.putLong(BufferLayout.SEQUENCE_ID64, ts)
        buf.putLong(BufferLayout.LTP_COUNT64, ltp)
        buf.putLong(BufferLayout.LTD_COUNT64, ltd)
        assertEquals(ts, buf.getLong(BufferLayout.TIMESTEP64))
        assertEquals(ts, buf.getLong(BufferLayout.SEQUENCE_ID64))
        assertEquals(ltp, buf.getLong(BufferLayout.LTP_COUNT64))
        assertEquals(ltd, buf.getLong(BufferLayout.LTD_COUNT64))
        // The legacy int32 header mirrors stay where they were.
        assertEquals(40, BufferLayout.LTP_COUNT)
        assertEquals(44, BufferLayout.LTD_COUNT)
    }

    @Test
    fun documentedOffsetsAreStable() {
        assertEquals(64, BufferLayout.VMEM)
        assertEquals(1088, BufferLayout.THETA)
        assertEquals(2112, BufferLayout.SPIKE_MASK)
        assertEquals(2144, BufferLayout.RING)
        assertEquals(10336, BufferLayout.DW_TABLE)
        assertEquals(12384, BufferLayout.WEIGHT_GRID)
        assertEquals(37248, BufferLayout.ACTIVITY)
        assertEquals(38272, BufferLayout.TELEMETRY)
    }
}
