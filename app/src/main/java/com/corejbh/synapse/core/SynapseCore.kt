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
    // ---- Stage 2: LSM reservoir
    val resPass: Boolean,
    val resReproIdentical: Int,
    val resParityOk: Boolean,
    val resVectorPathNeon: Boolean,
    val resSteps: Int,
    val resMeanRatePpm: Int,
    val resMinRatePpm: Int,
    val resMaxRatePpm: Int,
    val resSilentWindows: Int,
    val resDropped: Int,
    val resSaturations: Int,
    val resOrderSeparated: Int,
    val resOrderPairs: Int,
    val resRhoPpm: Int,
    val resRhoVerifyPpm: Int,
    val resEiRatioQ8: Int,
    val resDaleOk: Boolean,
    val resBufferIsolationOk: Boolean,
    val resStage1Intact: Boolean,
    val resTelemetryOk: Boolean,
    val resArenaBytes: Int,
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
            resPass = a[36] == 1,
            resReproIdentical = a[37],
            resParityOk = a[38] == 1,
            resVectorPathNeon = a[39] == 1,
            resSteps = a[40],
            resMeanRatePpm = a[41],
            resMinRatePpm = a[42],
            resMaxRatePpm = a[43],
            resSilentWindows = a[44],
            resDropped = a[45],
            resSaturations = a[46],
            resOrderSeparated = a[47],
            resOrderPairs = a[48],
            resRhoPpm = a[49],
            resRhoVerifyPpm = a[50],
            resEiRatioQ8 = a[51],
            resDaleOk = a[52] == 1,
            resBufferIsolationOk = a[53] == 1,
            resStage1Intact = a[54] == 1,
            resTelemetryOk = a[55] == 1,
            resArenaBytes = a[56],
        )
    }
}

/** The event-driven memory network: what it holds, and what the last question cost. */
data class NetStats(
    val memories: Int,
    val memoryCap: Int,
    val synapses: Int,
    val synapseCap: Int,
    val inputs: Int,
    val inputCap: Int,
    /** Synapses that carried a spike for the last recall. */
    val lastEvents: Int,
    /** The match a cue needs right now to count as remembered. */
    val thresholdPpm: Int,
    /** Memories let go because the network was full. */
    val forgotten: Int,
)

/**
 * The one SNN/HDC engine of this process.
 *
 * The direct ByteBuffer is allocated here, handed to native once, and read
 * back field by field: no snapshot is ever copied into a Kotlin object. Writes
 * are guarded by an even/odd version counter (seqlock) so a read that raced a
 * step is retried instead of showing a torn value.
 *
 * **Which calls move the engine.** [teach], [reset], [resetTransient],
 * [reloadFromDisk], [restoreState], [runGate] and [overflowTest] change the state
 * a checkpoint would bring back; [step], [setStimulus] and the flag setters do
 * not. Outside a chat turn, every caller of a moving call announces it with
 * [EngineMutations.announce], so the teacher bridge refuses to restore an older
 * batch over it (HANDOFF §2h ⑥). `ChatScreen`, `BgLearningService`, `LabScreen`,
 * `BrainSection`, `SyncSection` and `AutoRunRunner` are the call sites; a new one
 * belongs on that list.
 */
class SynapseCore(private val store: StateStore? = null) : RecallProbe {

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

    // v0.6.8 — 64-bit counters. The int32 header offsets are saturated mirrors;
    // these read the appended int64 block inside the same seqlock window.
    fun timestep(): Long = consistent { buffer.getLong(BufferLayout.TIMESTEP64) }
    fun sequenceId(): Long = consistent { buffer.getLong(BufferLayout.SEQUENCE_ID64) }
    fun droppedEvents(): Int = consistent { buffer.getInt(BufferLayout.DROPPED_EVENTS) }
    fun seed(): Int = consistent { buffer.getInt(BufferLayout.SEED) }
    fun bufferBytes(): Int = consistent { buffer.getInt(BufferLayout.BUFFER_BYTES) }
    fun pdLtp(): Long = consistent { buffer.getLong(BufferLayout.LTP_COUNT64) }
    fun pdLtd(): Long = consistent { buffer.getLong(BufferLayout.LTD_COUNT64) }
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

    // ------------------------------------------ Stage 2: LSM reservoir (38352+)
    fun resNeurons(): Int = consistent { buffer.getInt(BufferLayout.RES_TEL_NEURONS) }
    fun resSynapses(): Int = consistent { buffer.getInt(BufferLayout.RES_TEL_SYNAPSES) }
    fun resActiveCount(): Int = consistent { buffer.getInt(BufferLayout.RES_TEL_ACTIVE) }
    fun resMeanRatePpm(): Int = consistent { buffer.getInt(BufferLayout.RES_TEL_MEAN_RATE_PPM) }
    fun resRhoPpm(): Int = consistent { buffer.getInt(BufferLayout.RES_TEL_RHO_PPM) }
    fun resEiRatioQ8(): Int = consistent { buffer.getInt(BufferLayout.RES_TEL_EI_RATIO_Q8) }
    fun resReadoutScorePpm(): Int = consistent { buffer.getInt(BufferLayout.RES_TEL_READOUT_PPM) }
    /** 0 = A→B, 1 = B→A, -1 = no sequence classified yet. */
    fun resLastOrderClass(): Int = consistent { buffer.getInt(BufferLayout.RES_TEL_ORDER_CLASS) }
    fun resArenaBytes(): Int = consistent { buffer.getInt(BufferLayout.RES_TEL_ARENA_BYTES) }
    fun resTotalSteps(): Int = consistent { buffer.getInt(BufferLayout.RES_TEL_TOTAL_STEPS) }
    fun resSaturations(): Int = consistent { buffer.getInt(BufferLayout.RES_TEL_SATURATIONS) }
    fun resStepUs(): Int = consistent { buffer.getInt(BufferLayout.RES_TEL_STEP_US) }
    /** True when this build's reservoir step runs the real NEON body. */
    fun resVectorPathNeon(): Boolean = SynapseNative.nativeVectorPathNeon() != 0

    /**
     * Stage A: the int8 dot body this build compiled — "neon-dotprod",
     * "neon-vmull" or "scalar-fallback". Same answer on every one of them
     * (accel_gate_test), so this says how, not what.
     */
    fun dotKernel(): String = SynapseNative.nativeDotKernel()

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

    fun netStats(): NetStats = SynapseNative.nativeNetStats().let {
        NetStats(it[0], it[1], it[2], it[3], it[4], it[5], it[6], it[7], it[8])
    }

    fun memoryLabel(slot: Int): String = SynapseNative.nativeMemoryLabel(slot)

    // --------------------------------------------------------------- actions
    fun step(steps: Int = 1) = SynapseNative.nativeStep(steps)
    fun setRunning(on: Boolean) = SynapseNative.nativeSetRunning(on)
    fun setLearningEnabled(on: Boolean) = SynapseNative.nativeSetLearningEnabled(on)
    fun setStimulus(text: String) = SynapseNative.nativeSetStimulus(text)
    fun clearStimulus() = SynapseNative.nativeClearStimulus()
    override fun teach(text: String): Int = SynapseNative.nativeTeach(text)
    override fun recall(text: String): Int = SynapseNative.nativeRecall(text)

    /** Strengthen memory [serial] for a question it missed; the number of synapses changed. */
    fun reinforce(serial: Int, cue: String): Int = SynapseNative.nativeReinforce(serial, cue)

    /** Let one memory go for good. */
    fun forget(serial: Int): Boolean = SynapseNative.nativeForget(serial)
    fun lastSnnPpm(): Int = SynapseNative.nativeLastSnnPpm()
    fun lastHdcPpm(): Int = SynapseNative.nativeLastHdcPpm()
    override fun lastSerial(): Int = SynapseNative.nativeLastRecallSerial()
    fun stateHash(): Long = SynapseNative.nativeStateHash()
    fun droppedEventsNow(): Int = SynapseNative.nativeDroppedEvents()
    fun overflowTest(events: Int): Int = SynapseNative.nativeDebugOverflow(events)
    fun runGate(): GateResult = GateResult.from(SynapseNative.nativeRunGate())

    /** Raw engine blob, used by Auto Run to leave the user's state untouched. */
    fun snapshotState(): ByteArray? = SynapseNative.nativeSerialize()
    fun restoreState(bytes: ByteArray): Boolean = SynapseNative.nativeDeserialize(bytes)
    fun version(): String = SynapseNative.nativeVersion()

    fun reset(seed: Int = SEED) {
        resetTransient(seed)
        save()
    }

    /** Reset without touching the saved file — Auto Run restores the state after. */
    fun resetTransient(seed: Int = SEED) {
        SynapseNative.nativeReset(seed)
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
        const val NO_LLM_BADGE = "Memory network v0.8 · offline"
    }
}
