package com.corejbh.synapse.core

import java.util.Locale

/**
 * The engine surface one Chat turn needs, as an interface so the JVM tests can
 * drive the exact production flow ([ChatTurnFlow]) with a fake core.
 */
interface ChatEngineProbe {
    fun learningEnabled(): Boolean
    fun recall(text: String): Int
    fun lastSerial(): Int
    fun lastRecallScorePpm(): Int
    fun hdcLastTier(): Int
    fun hdcLastMaxPpm(): Int
    fun hdcMatchLabel(): String
    fun hdcWmUsed(): Int
    fun hdcLtmUsed(): Int
    fun memoryCount(): Int
    fun memoryLabelForSerial(serial: Int): String
    fun teach(text: String): Int
    fun save()
    fun setStimulus(text: String)
    fun step(steps: Int)
    fun pdLtp(): Long
    fun pdLtd(): Long
    fun timestep(): Long
}

/**
 * One SNN Chat turn, in two halves around `CoreWorker`:
 *
 *  1. [prepare] runs **inside** `worker.withCore` (and inside
 *     [TeacherTurnFlow.chatTurn] so the teacher's `before` snapshot is pinned
 *     before the turn teaches): use the recalled snapshot for the reply,
 *     teach the turn in the background, and build the recall-based sentence.
 *  2. [finish] runs **outside** the worker: if a Qwen model is loaded and idle
 *     it may rephrase the sentence with a short timeout; any failure, timeout
 *     or contention with a teacher drain returns the recall sentence at once.
 *
 * Why the split: the model call is the only slow thing in a Chat turn and must
 * neither hold `CoreWorker` (the learning loop and a drain's engine touches use
 * it) nor wait for a drain's judge (the model's `tryReply` is non-blocking).
 * The learning itself (`teach` + `save`) stays inside the turn, exactly as
 * before, and is never tied to the teacher queue.
 */
object ChatTurnFlow {

    /** The engine's own SNN recall threshold (HANDOFF §4): below it, serial is −1. */
    const val RECALL_THRESHOLD_PPM = 420_000

    /** `kHdcMatchPpm` (hdc_memory.h): the cosine a LifeHD WM/LTM slot must clear. */
    const val HDC_MATCH_PPM = 300_000

    /** A chat turn steps the core this many times before teaching (as before). */
    const val CUE_STEPS = 24

    /** Auxiliary Qwen generation bounds: short, so Chat never waits on the model. */
    const val MODEL_MAX_TOKENS = 48
    const val MODEL_TIMEOUT_MS = 1_200

    /**
     * What [prepare] hands to [finish]: the recall draft, the optional model
     * prompt, and the debug ledger kept for message metadata — never shown as
     * the reply body.
     */
    data class PreparedTurn(
        val kind: ChatReplyKind,
        val draftText: String,
        val modelPrompt: String,
        val recall: ChatRecall,
        val learnedSerial: Int,
        val intent: ChatIntent,
        /** `learned=#4 · match=#1 · score=0.832 · …` — message detail only. */
        val detail: String,
    )

    fun recallFrom(before: BeforeSnapshot): ChatRecall = ChatRecall(
        serial = before.serial,
        snnLabel = if (before.serial > 0) before.prediction else "",
        scorePpm = before.scorePpm,
        hdcTier = before.tier,
        hdcMaxPpm = before.hdcMaxPpm,
        hdcLabel = before.hdcLabel,
    )

    /**
     * The engine half of a turn. Must be called on the `CoreWorker` thread.
     *
     * [before] is the snapshot [TeacherTurnFlow] pinned with `core.recall` before
     * this lambda ran; null only when no teacher bridge was handed in (then this
     * recalls the cue itself, read-only, before teaching).
     */
    fun prepare(
        core: ChatEngineProbe,
        text: String,
        before: BeforeSnapshot?,
        strings: ChatReplyStrings,
    ): PreparedTurn {
        val prompt = text.trim()
        val plan = ChatTurnPolicy.plan(prompt)

        // Keep the cue's drive on the core for the turn (same as the old replyFor).
        if (prompt.isNotEmpty()) {
            core.setStimulus(prompt)
            core.step(CUE_STEPS)
        }

        val recall: ChatRecall = if (before != null) {
            recallFrom(before)
        } else {
            core.recall(prompt)
            val serial = core.lastSerial()
            ChatRecall(
                serial = serial,
                snnLabel = if (serial > 0) core.memoryLabelForSerial(serial) else "",
                scorePpm = core.lastRecallScorePpm(),
                hdcTier = core.hdcLastTier(),
                hdcMaxPpm = core.hdcLastMaxPpm(),
                hdcLabel = core.hdcMatchLabel(),
            )
        }

        val learningEnabled = core.learningEnabled()
        var learnedSerial = -1
        if (learningEnabled && prompt.isNotEmpty()) {
            learnedSerial = core.teach(prompt)
            if (learnedSerial > 0) core.save()
        }

        val memoryCount = core.memoryCount()
        val wm = core.hdcWmUsed()
        val ltm = core.hdcLtmUsed()
        val input = ChatTurnInput(
            text = prompt,
            intent = plan.intent,
            fact = plan.fact,
            learnedSerial = learnedSerial,
            recall = recall,
            memoryCount = memoryCount,
            hdcWmUsed = wm,
            hdcLtmUsed = ltm,
            learningEnabled = learningEnabled,
        )
        val draft = ChatResponder.draft(input, strings)
        val modelPrompt = if (draft.modelAllowed && draft.modelContext.isNotBlank()) {
            ChatReplyPrompt.build(prompt, draft.modelContext)
        } else {
            ""
        }
        val detail = buildDetail(
            input = input,
            learnedSerial = learnedSerial,
            ltp = core.pdLtp(),
            ltd = core.pdLtd(),
            timestep = core.timestep(),
        )
        return PreparedTurn(
            kind = draft.kind,
            draftText = draft.text,
            modelPrompt = modelPrompt,
            recall = recall,
            learnedSerial = learnedSerial,
            intent = plan.intent,
            detail = detail,
        )
    }

    /**
     * The optional model half. Returns the recall draft unless a loaded, idle
     * model produces a usable sentence within [MODEL_TIMEOUT_MS]. A model held
     * by a teacher drain reports `ready == false` (or returns "" at once) and
     * this returns the draft without waiting.
     */
    fun finish(prepared: PreparedTurn, model: ChatReplyModel?): ChatReply {
        val fallback = ChatReply(prepared.kind, prepared.draftText, usedModel = false)
        if (prepared.modelPrompt.isBlank() || model == null) return fallback
        if (!model.ready) return fallback
        val raw = runCatching {
            model.tryReply(prepared.modelPrompt, MODEL_MAX_TOKENS, MODEL_TIMEOUT_MS)
        }.getOrNull()
        val text = ChatResponder.acceptModelReply(raw) ?: return fallback
        return ChatReply(ChatReplyKind.MODEL, text, usedModel = true)
    }

    /**
     * The engine ledger, kept for message metadata / Lab — deliberately a
     * `key=value` record, and deliberately **not** passed through [ChatReply].
     */
    fun buildDetail(
        input: ChatTurnInput,
        learnedSerial: Int,
        ltp: Long,
        ltd: Long,
        timestep: Long,
    ): String {
        val r = input.recall
        return buildString {
            append("learned=").append(if (learnedSerial > 0) "#$learnedSerial" else "-")
            append(" match=").append(if (r.serial > 0) "#${r.serial}" else "-")
            append(" score=").append(ppm3(r.scorePpm))
            append(" hdcTier=").append(r.hdcTier)
            append(" hdcSim=").append(ppm3(r.hdcMaxPpm))
            append(" mem=").append(input.memoryCount)
            append(" WM=").append(input.hdcWmUsed)
            append(" LTM=").append(input.hdcLtmUsed)
            append(" LTP=").append(ltp)
            append(" LTD=").append(ltd)
            append(" t=").append(timestep)
        }
    }

    private fun ppm3(ppm: Int): String = String.format(Locale.ROOT, "%.3f", ppm / 1_000_000.0)
}
