package com.corejbh.synapse.core

import kotlinx.coroutines.runBlocking

/**
 * The device half of the teacher bridge: [SynapseCore] adapted to [TeacherCoreApi].
 *
 * Kept out of `TeacherBridge.kt` on purpose — the bridge stays pure Kotlin so the
 * JVM test drives the same object, while this file is the only place that knows
 * what a "prediction" or a "correction" means to the native engine.
 *
 * v0.6.7 — **the drain no longer runs inside `CoreWorker`.**
 *
 * Until v0.6.6 the background loop called `teacher.drain()` inside the
 * `worker.withCore` block, so a tens-of-seconds Qwen judge held the single
 * `CoreWorker` mutex and froze the cycle counter at `#12` (the NORMAL cadence
 * drain) for as long as the inference ran. The drain now runs on its own
 * `Dispatchers.IO` job *outside* `CoreWorker`, and the short engine touches it
 * makes are serialized through the worker one at a time:
 *
 *   - [captureEngineState] — one snapshot before a batch;
 *   - [applyCorrection] — one `teach` per applied `CORRECT`;
 *   - [restoreEngineState] — one restore on a rollback;
 *   - [flush] — one `save` after a batch that mutated.
 *
 * [captureSnapshot] is safe on either side: called from inside a `withCore`
 * block (Chat, the background rehearsal) it sees [CoreWorker.onCoreThread] and
 * takes the raw engine, because the single-thread mutex is already held and is
 * not re-entrant; called outside it goes through `worker.withCore` like the rest.
 *
 * Callers: **`drain()` is called outside `withCore`** (the background job on
 * `Dispatchers.IO`, the Lab button on `Dispatchers.IO`). `rollbackLast()` stays
 * inside `withCore`, its long-standing serialized path.
 */
class SynapseTeacherCore(
    private val worker: CoreWorker,
    private val clock: () -> Long = { System.currentTimeMillis() },
) : TeacherCoreApi {

    /**
     * Run [block] on the raw core with the worker's mutex held: directly when
     * this thread already is the worker thread inside `withCore`, otherwise by
     * briefly taking `worker.withCore`. The blocking wait happens on the drain's
     * `Dispatchers.IO` thread (never on the loop thread, never while holding the
     * `TeacherBridge` monitor).
     */
    private fun <T> onWorker(block: (SynapseCore) -> T): T =
        if (worker.onCoreThread) block(worker.core)
        else runBlocking { worker.withCore(block) }

    override fun captureSnapshot(prompt: String, topic: String): BeforeSnapshot = onWorker { core ->
        // Read-only recall of the prompt: the cue is presented, nothing is taught.
        val serial = core.recall(prompt)
        val score = core.lastRecallScorePpm()
        val prediction = if (serial > 0) core.memoryLabel(serial - 1) else ""
        val hdcTier = core.hdcLastTier()
        val hdcMaxPpm = core.hdcLastMaxPpm()
        BeforeSnapshot(
            prompt = prompt,
            topic = topic,
            prediction = prediction,
            serial = serial,
            scorePpm = score,
            tier = hdcTier,
            novel = core.hdcNovelty(),
            // The same line the recall path uses (§4 of HANDOFF): below 0.42 is
            // "no confident memory", which for the teacher is an uncertainty.
            uncertain = serial <= 0 || score < RECALL_THRESHOLD_PPM,
            capturedAtMs = clock(),
            // v0.6.8 — Chat quotes the LifeHD match when SNN did not match; the
            // label is only a match when the cosine cleared kHdcMatchPpm.
            hdcLabel = if (hdcTier > 0 && hdcMaxPpm >= HDC_MATCH_PPM) core.hdcMatchLabel() else "",
            hdcMaxPpm = hdcMaxPpm,
        )
    }

    override fun applyCorrection(text: String): Int = onWorker { core -> core.teach(text) }

    override fun captureEngineState(): ByteArray? = onWorker { core -> core.snapshotState() }

    override fun restoreEngineState(bytes: ByteArray): Boolean = onWorker { core -> core.restoreState(bytes) }

    override fun flush() {
        onWorker { core -> core.save() }
    }

    companion object {
        /** The recall match threshold the core uses (HANDOFF §4). */
        const val RECALL_THRESHOLD_PPM = 420_000

        /** `kHdcMatchPpm` (hdc_memory.h): the LifeHD cosine match threshold. */
        const val HDC_MATCH_PPM = 300_000
    }
}
