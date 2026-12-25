package com.corejbh.synapse.core

/** Raw offsets of the 38,400-byte shared snapshot buffer.
 *
 * Must match `synapse/app/src/main/cpp/snn_core.h` (`namespace layout`) and the
 * table in HANDOFF.md. All fields are little-endian; NativeBuffer uses
 * ByteOrder.nativeOrder() (arm64/x86_64 Android devices are little-endian).
 */
object BufferLayout {
    // v0.6.8: the int32 header keeps saturating mirrors at the old offsets; the
    // real 64-bit timestep/sequenceId/ltp/ltd live in the appended block at 38400.
    const val TOTAL = 38432

    // header (int32 each)
    const val VERSION_COUNTER = 0
    const val TIMESTEP = 4          // int32 saturated mirror of TIMESTEP64
    const val SEQUENCE_ID = 8       // int32 saturated mirror of SEQUENCE_ID64
    const val DROPPED_EVENTS = 12
    const val SEED = 16
    const val BUFFER_BYTES = 20
    const val NEURON_COUNT = 24
    const val SYNAPSE_COUNT = 28
    const val RING_COUNT = 32
    const val RING_HEAD = 36
    const val LTP_COUNT = 40        // int32 saturated mirror of LTP_COUNT64
    const val LTD_COUNT = 44        // int32 saturated mirror of LTD_COUNT64
    const val MEMORY_COUNT = 48
    const val LAST_RECALL_SERIAL = 52
    const val LAST_RECALL_SCORE_PPM = 56
    const val FLAGS = 60

    // sections
    const val VMEM = 64            // int32 x 256, microvolts
    const val THETA = 1088         // int32 x 256, microvolts
    const val SPIKE_MASK = 2112    // uint32 x 8 (bit per neuron, current step)
    const val RING = 2144          // 512 x {int32 neuronId, layer, timestep, seq}
    const val RING_STRIDE = 16
    const val DW_TABLE = 10336     // 256 x {int16 pre, post, dW, flags}
    const val DW_STRIDE = 8
    const val WEIGHT_GRID = 12384  // int16 x 64 x 64
    const val MEMORY_SIGNATURE = 20576 // 8 x uint32[8]   reserved, zero since 0.8.0
    const val MEMORY_SCORE = 20832 // int32 x 8          reserved, zero since 0.8.0
    const val MEMORY_HDC = 20864   // int16 x 8 x 1024   reserved, zero since 0.8.0
    const val ACTIVITY = 37248     // int32 x 256
    const val TELEMETRY = 38272    // int32 x 8
    const val TEL_GAP_STEPS = 38272
    const val TEL_RING_WRAPS = 38276
    const val TEL_SATURATIONS = 38280
    const val TEL_WEIGHT_CLAMPS = 38284
    const val TEL_STEPS_REQUESTED = 38288
    const val TEL_LEARN_OPS = 38292
    const val TEL_RECALL_OPS = 38296

    // Stage 1: LifeHD 2-tier HDC telemetry, int32 x 12 in the reserved padding.
    const val HDC_TELEMETRY = 38304
    const val HDC_TEL_WM_USED = 38304
    const val HDC_TEL_WM_CAP = 38308
    const val HDC_TEL_LTM_USED = 38312
    const val HDC_TEL_LTM_CAP = 38316
    const val HDC_TEL_NOVELTY = 38320      // 1 = the last remember allocated a slot
    const val HDC_TEL_LAST_MAX_PPM = 38324 // last max cosine over WM + LTM
    const val HDC_TEL_PROMOTIONS = 38328
    const val HDC_TEL_EVICTIONS = 38332
    const val HDC_TEL_DIM = 38336
    const val HDC_TEL_RAM_BYTES = 38340
    const val HDC_TEL_LAST_TIER = 38344    // 0 none, 1 WM, 2 LTM
    const val HDC_TEL_LAST_TAG = 38348
    const val HDC_TELEMETRY_BYTES = 48

    // Stage 2: LSM reservoir telemetry, int32 x 12 — the last 48 bytes of the
    // buffer. Stage 1's block (38304..38352) is never written by Stage 2.
    const val RESERVOIR_TELEMETRY = 38352
    const val RES_TEL_NEURONS = 38352      // 1024
    const val RES_TEL_SYNAPSES = 38356     // 16384
    const val RES_TEL_ACTIVE = 38360       // spikes in the last step
    const val RES_TEL_MEAN_RATE_PPM = 38364 // 10,000..200,000 = 1..20 %
    const val RES_TEL_RHO_PPM = 38368      // 880,000..920,000
    const val RES_TEL_EI_RATIO_Q8 = 38372  // 1024 == w_I = -4 * w_E
    const val RES_TEL_READOUT_PPM = 38376  // last order-readout score
    const val RES_TEL_ORDER_CLASS = 38380  // 0/1, -1 = none
    const val RES_TEL_ARENA_BYTES = 38384  // sizeof(Reservoir)
    const val RES_TEL_TOTAL_STEPS = 38388
    const val RES_TEL_SATURATIONS = 38392
    const val RES_TEL_STEP_US = 38396      // last reservoir step, microseconds
    const val RESERVOIR_TELEMETRY_BYTES = 48

    // v0.6.8: int64 x 4 counters appended after the reservoir block (38400..38432).
    // Read with ByteBuffer.getLong (little-endian native order) inside the same
    // seqlock as the rest of the snapshot.
    const val COUNTER64 = 38400
    const val TIMESTEP64 = 38400         // int64 simulated ms
    const val SEQUENCE_ID64 = 38408      // int64 steps since reset
    const val LTP_COUNT64 = 38416        // int64 cumulative LTP events
    const val LTD_COUNT64 = 38424        // int64 cumulative LTD events
    const val COUNTER64_BYTES = 32

    // dimensions
    const val NEURONS = 256
    const val L0 = 160
    const val L1 = 96
    const val HDC_DIM = 1024
    const val RING_CAP = 512
    const val DW_CAP = 256
    const val MAX_MEMORIES = 8      // slots of the reserved MEMORY_* sections
    const val NET_MEMORIES = 1024   // kNetMemCap: memories the network can hold
    const val GRID_N = 64
    const val HDC_WM_SLOTS = 64
    const val HDC_LTM_SLOTS = 256
    const val HDC_CONSOLIDATE_HITS = 3
    const val HDC_MATCH_PPM = 300_000
    const val RES_NEURONS = 1024
    const val RES_EXCITATORY = 819
    const val RES_INHIBITORY = 205
    const val RES_FANOUT = 16
    const val RES_SYNAPSES = 16384
    const val RES_ORDER_CLASSES = 2
}
