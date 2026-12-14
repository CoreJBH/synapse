package com.corejbh.synapse.core

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Where the learned SNN state is kept between app launches. */
interface StateStore {
    fun read(): ByteArray?
    fun write(bytes: ByteArray)
}

/** One spike event as shown in the raw stream. */
data class SpikeEvent(val neuronId: Int, val layer: Int, val timestep: Int, val seq: Int)

/** One plasticity delta as shown in the dW table. */
data class DwDelta(val pre: Int, val post: Int, val delta: Int, val ltp: Boolean)

/** Result of the Kaya QA gate suite, as run by Lab and Bench. */
data class GateResult(
    val pass: Boolean,
    val reproRuns: Int,
    val reproIdentical: Int,
    val saturations: Int,
    val int32Errors: Int,
    val int16Errors: Int,
    val steps: Int,
    val gaps: Int,
    val drops: Int,
    val ringWraps: Int,
    val overflowDropped: Int,
    val overflowBuffer: Int,
    val recallBefore: Int,
    val recallAfter: Int,
    val recallAfterReload: Int,
    val recallUnrelated: Int,
    val recallAblation: Int,
    val ltp: Int,
    val ltd: Int,
    val memoryCount: Int,
    // ---- Stage 1: LifeHD 2-tier HDC memory
    val hdcPass: Boolean,
    val hdcReproIdentical: Int,
    val hdcWmUsed: Int,
    val hdcLtmUsed: Int,
    val hdcPromotions: Int,
    val hdcEvictions: Int,
    val hdcNoveltyOk: Boolean,
    val hdcConsolidateOk: Boolean,
    val hdcEvictOk: Boolean,
    val hdcPersistOk: Boolean,
    val hdcAblationOk: Boolean,
    val hdcIntegrationOk: Boolean,
    val hdcBoundaryOk: Boolean,
    val hdcDotParityOk: Boolean,
    val hdcArenaOk: Boolean,
    val hdcCorruptOk: Boolean,
) {
    companion object {
        fun from(a: IntArray): GateResult = GateResult(
            pass = a[0] == 1,
            reproRuns = a[1],
            reproIdentical = a[2],
            saturations = a[3],
            int32Errors = a[4],
            int16Errors = a[5],
            steps = a[6],
            gaps = a[7],
            drops = a[8],
            ringWraps = a[9],
            overflowDropped = a[10],
            overflowBuffer = a[11],
            recallBefore = a[12],
            recallAfter = a[13],
            recallAfterReload = a[14],
            recallUnrelated = a[15],
            recallAblation = a[16],
            ltp = a[17],
            ltd = a[18],
            memoryCount = a[19],
            hdcPass = a[20] == 1,
            hdcReproIdentical = a[21],
            hdcWmUsed = a[22],
            hdcLtmUsed = a[23],
            hdcPromotions = a[24],
            hdcEvictions = a[25],
            hdcNoveltyOk = a[26] == 1,
            hdcConsolidateOk = a[27] == 1,
            hdcEvictOk = a[28] == 1,
            hdcPersistOk = a[29] == 1,
            hdcAblationOk = a[30] == 1,
            hdcIntegrationOk = a[31] == 1,
            hdcBoundaryOk = a[32] == 1,
            hdcDotParityOk = a[33] == 1,
            hdcArenaOk = a[34] == 1,
            hdcCorruptOk = a[35] == 1,
        )
    }
}

/**
 * The one SNN/HDC engine of this process.
 *
 * The direct ByteBuffer is allocated here, handed to native once, and read
 * back field by field: no snapshot is ever copied into a Kotlin object. Writes
 * are guarded by an even/odd version counter (seqlock) so a read that raced a
 * step is retried instead of showing a torn value.
 */
class SynapseCore(private val store: StateStore? = null) {

    val buffer: ByteBuffer = ByteBuffer.allocateDirect(BufferLayout.TOTAL)
        .order(ByteOrder.nativeOrder())

    init {
        SynapseNative.nativeInit(buffer, SEED)
        restore()
    }

    // ---------------------------------------------------------------- state
    private inline fun <T> consistent(read: () -> T): T {
        repeat(8) {
            val v1 = buffer.getInt(BufferLayout.VERSION_COUNTER)
            if (v1 and 1 == 0) {
                val value = read()
                if (buffer.getInt(BufferLayout.VERSION_COUNTER) == v1) return value
            }
        }
        return read()
    }

    fun timestep(): Int = consistent { buffer.getInt(BufferLayout.TIMESTEP) }
    fun sequenceId(): Int = consistent { buffer.getInt(BufferLayout.SEQUENCE_ID) }
    fun droppedEvents(): Int = consistent { buffer.getInt(BufferLayout.DROPPED_EVENTS) }
    fun seed(): Int = consistent { buffer.getInt(BufferLayout.SEED) }
    fun bufferBytes(): Int = consistent { buffer.getInt(BufferLayout.BUFFER_BYTES) }
    fun pdLtp(): Int = consistent { buffer.getInt(BufferLayout.LTP_COUNT) }
    fun pdLtd(): Int = consistent { buffer.getInt(BufferLayout.LTD_COUNT) }
    fun memoryCount(): Int = consistent { buffer.getInt(BufferLayout.MEMORY_COUNT) }
    fun lastRecallSerial(): Int = consistent { buffer.getInt(BufferLayout.LAST_RECALL_SERIAL) }
    fun lastRecallScorePpm(): Int = consistent { buffer.getInt(BufferLayout.LAST_RECALL_SCORE_PPM) }
    fun ringWraps(): Int = consistent { buffer.getInt(BufferLayout.TEL_RING_WRAPS) }
    fun saturations(): Int = consistent { buffer.getInt(BufferLayout.TEL_SATURATIONS) }

    fun running(): Boolean = consistent { buffer.getInt(BufferLayout.FLAGS) and 1 != 0 }
    fun learningEnabled(): Boolean = consistent { buffer.getInt(BufferLayout.FLAGS) and 2 != 0 }
    fun hasStimulus(): Boolean = consistent { buffer.getInt(BufferLayout.FLAGS) and 4 != 0 }

    fun vmem(neuron: Int): Int = consistent { buffer.getInt(BufferLayout.VMEM + neuron * 4) }
    fun theta(neuron: Int): Int = consistent { buffer.getInt(BufferLayout.THETA + neuron * 4) }
    fun activity(neuron: Int): Int = consistent { buffer.getInt(BufferLayout.ACTIVITY + neuron * 4) }

    // ------------------------------------- Stage 1: LifeHD 2-tier HDC memory
    fun hdcWmUsed(): Int = consistent { buffer.getInt(BufferLayout.HDC_TEL_WM_USED) }
    fun hdcWmCap(): Int = consistent { buffer.getInt(BufferLayout.HDC_TEL_WM_CAP) }
    fun hdcLtmUsed(): Int = consistent { buffer.getInt(BufferLayout.HDC_TEL_LTM_USED) }
    fun hdcLtmCap(): Int = consistent { buffer.getInt(BufferLayout.HDC_TEL_LTM_CAP) }
    fun hdcNovelty(): Boolean = consistent { buffer.getInt(BufferLayout.HDC_TEL_NOVELTY) != 0 }
    fun hdcLastMaxPpm(): Int = consistent { buffer.getInt(BufferLayout.HDC_TEL_LAST_MAX_PPM) }
    fun hdcPromotions(): Int = consistent { buffer.getInt(BufferLayout.HDC_TEL_PROMOTIONS) }
    fun hdcEvictions(): Int = consistent { buffer.getInt(BufferLayout.HDC_TEL_EVICTIONS) }
    fun hdcDim(): Int = consistent { buffer.getInt(BufferLayout.HDC_TEL_DIM) }
    fun hdcRamBytes(): Int = consistent { buffer.getInt(BufferLayout.HDC_TEL_RAM_BYTES) }
    /** 0 = none, 1 = Working Memory, 2 = Long-Term Memory. */
    fun hdcLastTier(): Int = consistent { buffer.getInt(BufferLayout.HDC_TEL_LAST_TIER) }
    fun hdcLastTag(): Int = consistent { buffer.getInt(BufferLayout.HDC_TEL_LAST_TAG) }
    fun hdcMatchLabel(): String = SynapseNative.nativeHdcMatchLabel()

    fun spikedThisStep(neuron: Int): Boolean = consistent {
        val word = buffer.getInt(BufferLayout.SPIKE_MASK + (neuron / 32) * 4)
        word and (1 shl (neuron % 32)) != 0
    }

    fun ringEntries(limit: Int = BufferLayout.RING_CAP): List<SpikeEvent> = consistent {
        val count = buffer.getInt(BufferLayout.RING_COUNT)
        val head = buffer.getInt(BufferLayout.RING_HEAD)
        val n = minOf(limit, count)
        val out = ArrayList<SpikeEvent>(n)
        for (i in 0 until n) {
            val slot = (head - 1 - i + BufferLayout.RING_CAP) % BufferLayout.RING_CAP
            val base = BufferLayout.RING + slot * BufferLayout.RING_STRIDE
            out.add(
                SpikeEvent(
                    neuronId = buffer.getInt(base),
                    layer = buffer.getInt(base + 4),
                    timestep = buffer.getInt(base + 8),
                    seq = buffer.getInt(base + 12),
                )
            )
        }
        out
    }

    fun dwDeltas(limit: Int = 64): List<DwDelta> = consistent {
        val head = buffer.getInt(BufferLayout.DW_TABLE - 4 + BufferLayout.DW_STRIDE * 0) // unused
        val count = BufferLayout.DW_CAP
        val n = minOf(limit, count)
        val out = ArrayList<DwDelta>(n)
        // The table is a ring; the native header does not expose its head, so walk
        // it backwards and skip empty slots (pre==post==0, delta==0).
        for (i in 0 until n) {
            val slot = (BufferLayout.DW_CAP - 1 - i) % BufferLayout.DW_CAP
            val base = BufferLayout.DW_TABLE + slot * BufferLayout.DW_STRIDE
            val pre = buffer.getShort(base).toInt()
            val post = buffer.getShort(base + 2).toInt()
            val delta = buffer.getShort(base + 4).toInt()
            val flags = buffer.getShort(base + 6).toInt()
            if (delta != 0) out.add(DwDelta(pre, post, delta, flags == 1))
        }
        out
    }

    fun weightGrid(): ShortArray = consistent {
        val out = ShortArray(BufferLayout.GRID_N * BufferLayout.GRID_N)
        for (i in out.indices) out[i] = buffer.getShort(BufferLayout.WEIGHT_GRID + i * 2)
        out
    }

    fun memorySignature(slot: Int): IntArray = consistent {
        IntArray(BufferLayout.NEURONS / 32) { w ->
            buffer.getInt(BufferLayout.MEMORY_SIGNATURE + slot * 32 + w * 4)
        }
    }

    fun memoryScorePpm(slot: Int): Int = consistent {
        buffer.getInt(BufferLayout.MEMORY_SCORE + slot * 4)
    }

    fun memoryLabel(slot: Int): String = SynapseNative.nativeMemoryLabel(slot)

    // --------------------------------------------------------------- actions
    fun step(steps: Int = 1) = SynapseNative.nativeStep(steps)
    fun setRunning(on: Boolean) = SynapseNative.nativeSetRunning(on)
    fun setLearningEnabled(on: Boolean) = SynapseNative.nativeSetLearningEnabled(on)
    fun setStimulus(text: String) = SynapseNative.nativeSetStimulus(text)
    fun clearStimulus() = SynapseNative.nativeClearStimulus()
    fun teach(text: String): Int = SynapseNative.nativeTeach(text)
    fun recall(text: String): Int = SynapseNative.nativeRecall(text)
    fun lastSnnPpm(): Int = SynapseNative.nativeLastSnnPpm()
    fun lastHdcPpm(): Int = SynapseNative.nativeLastHdcPpm()
    fun lastSerial(): Int = SynapseNative.nativeLastRecallSerial()
    fun stateHash(): Long = SynapseNative.nativeStateHash()
    fun droppedEventsNow(): Int = SynapseNative.nativeDroppedEvents()
    fun overflowTest(events: Int): Int = SynapseNative.nativeDebugOverflow(events)
    fun runGate(): GateResult = GateResult.from(SynapseNative.nativeRunGate())
    fun version(): String = SynapseNative.nativeVersion()

    fun reset(seed: Int = SEED) {
        SynapseNative.nativeReset(seed)
        save()
    }

    fun topIncoming(neuronId: Int): List<Pair<Int, Int>> {
        val pre = IntArray(8)
        val w = IntArray(8)
        val n = SynapseNative.nativeTopIncoming(neuronId, pre, w)
        return (0 until n).map { pre[it] to w[it] }
    }

    // ----------------------------------------------------------- persistence
    fun save() {
        val bytes = SynapseNative.nativeSerialize() ?: return
        store?.write(bytes)
    }

    private fun restore() {
        val bytes = store?.read() ?: return
        if (bytes.isNotEmpty()) SynapseNative.nativeDeserialize(bytes)
    }

    /** Drop the in-memory engine and reload the last saved state (Lab "restart"). */
    fun reloadFromDisk() {
        SynapseNative.nativeReset(SEED)
        restore()
    }

    companion object {
        const val SEED = 42
        const val NO_LLM_BADGE = "SNN/HDC v0.2 · LifeHD 2-tier · No LLM"
    }
}
