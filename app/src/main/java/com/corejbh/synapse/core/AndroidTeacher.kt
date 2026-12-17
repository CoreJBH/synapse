package com.corejbh.synapse.core

/**
 * The device half of the teacher bridge: [SynapseCore] adapted to [TeacherCoreApi].
 *
 * Kept out of `TeacherBridge.kt` on purpose — the bridge stays pure Kotlin so the
 * JVM test drives the same object, while this file is the only place that knows
 * what a "prediction" or a "correction" means to the native engine.
 */
class SynapseTeacherCore(
    private val core: SynapseCore,
    private val clock: () -> Long = { System.currentTimeMillis() },
) : TeacherCoreApi {

    override fun captureSnapshot(prompt: String, topic: String): BeforeSnapshot {
        // Read-only recall of the prompt: the cue is presented, nothing is taught.
        val serial = core.recall(prompt)
        val score = core.lastRecallScorePpm()
        val prediction = if (serial > 0) core.memoryLabel(serial - 1) else ""
        return BeforeSnapshot(
            prompt = prompt,
            topic = topic,
            prediction = prediction,
            serial = serial,
            scorePpm = score,
            tier = core.hdcLastTier(),
            novel = core.hdcNovelty(),
            // The same line the recall path uses (§4 of HANDOFF): below 0.42 is
            // "no confident memory", which for the teacher is an uncertainty.
            uncertain = serial <= 0 || score < RECALL_THRESHOLD_PPM,
            capturedAtMs = clock(),
        )
    }

    override fun applyCorrection(text: String): Int = core.teach(text)

    override fun captureEngineState(): ByteArray? = core.snapshotState()

    override fun restoreEngineState(bytes: ByteArray): Boolean = core.restoreState(bytes)

    override fun flush() {
        core.save()
    }

    companion object {
        /** The recall match threshold the core uses (HANDOFF §4). */
        const val RECALL_THRESHOLD_PPM = 420_000
    }
}
