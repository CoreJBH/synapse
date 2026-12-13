package com.corejbh.synapse.core

/** Raw offsets of the 38,400-byte shared snapshot buffer.
 *
 * Must match `synapse/app/src/main/cpp/snn_core.h` (`namespace layout`) and the
 * table in HANDOFF.md. All fields are little-endian; NativeBuffer uses
 * ByteOrder.nativeOrder() (arm64/x86_64 Android devices are little-endian).
 */
object BufferLayout {
    const val TOTAL = 38400

    // header (int32 each)
    const val VERSION_COUNTER = 0
    const val TIMESTEP = 4
    const val SEQUENCE_ID = 8
    const val DROPPED_EVENTS = 12
    const val SEED = 16
    const val BUFFER_BYTES = 20
    const val NEURON_COUNT = 24
    const val SYNAPSE_COUNT = 28
    const val RING_COUNT = 32
    const val RING_HEAD = 36
    const val LTP_COUNT = 40
    const val LTD_COUNT = 44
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
    const val MEMORY_SIGNATURE = 20576 // 8 x uint32[8]
    const val MEMORY_SCORE = 20832 // int32 x 8
    const val MEMORY_HDC = 20864   // int16 x 8 x 1024
    const val ACTIVITY = 37248     // int32 x 256
    const val TELEMETRY = 38272    // int32 x 8
    const val TEL_GAP_STEPS = 38272
    const val TEL_RING_WRAPS = 38276
    const val TEL_SATURATIONS = 38280
    const val TEL_WEIGHT_CLAMPS = 38284
    const val TEL_STEPS_REQUESTED = 38288
    const val TEL_LEARN_OPS = 38292
    const val TEL_RECALL_OPS = 38296

    // dimensions
    const val NEURONS = 256
    const val L0 = 160
    const val L1 = 96
    const val HDC_DIM = 1024
    const val RING_CAP = 512
    const val DW_CAP = 256
    const val MAX_MEMORIES = 8
    const val GRID_N = 64
}
