package com.corejbh.synapse.core

import java.nio.ByteBuffer

/** Thin JNI surface. Every function writes the shared snapshot buffer. */
object SynapseNative {
    init {
        System.loadLibrary("synapse")
    }

    external fun nativeInit(buffer: ByteBuffer, seed: Int)
    external fun nativeReset(seed: Int)
    external fun nativeStep(steps: Int)
    external fun nativeSetRunning(on: Boolean)
    external fun nativeSetLearningEnabled(on: Boolean)
    external fun nativeSetStimulus(text: String)
    external fun nativeClearStimulus()
    external fun nativeTeach(text: String): Int
    external fun nativeRecall(text: String): Int
    external fun nativeMemoryLabel(index: Int): String
    external fun nativeLastRecallSerial(): Int
    external fun nativeLastSnnPpm(): Int
    external fun nativeLastHdcPpm(): Int
    external fun nativeWeight(pre: Int, post: Int): Int
    external fun nativeDroppedEvents(): Int
    external fun nativeDebugOverflow(events: Int): Int
    external fun nativeStateHash(): Long
    external fun nativeVersion(): String
    external fun nativeHdcMatchLabel(): String

    /** Memory network: memories, cap, synapses, cap, inputs, cap, events of the last recall, threshold ppm, forgotten. */
    external fun nativeNetStats(): IntArray

    /** Strengthens memory [serial] for a question it missed; synapses changed, 0 = nothing to do. */
    external fun nativeReinforce(serial: Int, cue: String): Int

    /** Lets one memory go for good. */
    external fun nativeForget(serial: Int): Boolean
    external fun nativeVectorPathNeon(): Int
    external fun nativeDotKernel(): String
    external fun nativeSerialize(): ByteArray?
    external fun nativeDeserialize(data: ByteArray): Boolean
    external fun nativeRunGate(): IntArray
    external fun nativeTopIncoming(neuronId: Int, outPre: IntArray, outW: IntArray): Int
}
