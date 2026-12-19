package com.corejbh.synapse.core

import com.corejbh.synapse.teacher.LlamaTeacher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.coroutines.CoroutineContext

/**
 * v0.7.0 — the phone half of the **Learning Score** (`[iq6-20261219]`).
 *
 * `LearningScore.kt` is pure Kotlin (the evaluator, the bank, the schedule, the
 * JSON store). This file is the only place that knows the live engine and the
 * Qwen model:
 *
 *  - [SynapseEvalProbeCore] adapts [SynapseCore] to [EvalProbeCore]. `recall()`
 *    on the raw engine steps the timestep, so the evaluator's snapshot →
 *    probes → restore is what keeps the live state bit-for-bit identical
 *    (originTag = EVAL, read-only isolation);
 *  - [LlamaBlindGrader] is the blind Qwen grader for Reasoning & Consistency
 *    ONLY. It uses [LlamaTeacher.tryReply] — non-blocking: a model that is not
 *    loaded, or is busy with a teacher drain, returns "" and the item becomes
 *    `N/A` instead of faking a score;
 *  - [LearningScoreManager] runs the two phases around `CoreWorker`:
 *    [LearningScoreEvaluator.probe] inside the engine section (milliseconds)
 *    and [LearningScoreEvaluator.complete] — including the tens-of-seconds Qwen
 *    grading — outside it. A run is committed **only when complete**: a cancel
 *    or interruption leaves the previous `learning_score.json` untouched.
 */
class SynapseEvalProbeCore(private val core: SynapseCore) : EvalProbeCore {

    override fun snapshotState(): ByteArray? = core.snapshotState()
    override fun restoreState(bytes: ByteArray): Boolean = core.restoreState(bytes)
    override fun stateHash(): Long = core.stateHash()

    override fun probeRecall(cue: String): EvalRecall {
        val score = core.recall(cue)
        val serial = core.lastSerial()
        val snnLabel = if (serial > 0) core.memoryLabel(serial - 1) else ""
        val tier = core.hdcLastTier()
        val maxPpm = core.hdcLastMaxPpm()
        val hdcLabel = if (tier > 0 && maxPpm >= LearningScoreSchema.HDC_MATCH_PPM) core.hdcMatchLabel() else ""
        val label = snnLabel.ifBlank { hdcLabel }
        return EvalRecall(
            serial = serial,
            scorePpm = score,
            label = label,
            hdcTier = tier,
            hdcMaxPpm = maxPpm,
        )
    }

    override fun memoryCount(): Int = core.memoryCount()
    override fun memoryLabels(): List<String> {
        val n = core.memoryCount()
        val out = ArrayList<String>(n)
        for (i in 0 until n) out += core.memoryLabel(i)
        return out
    }

    override fun hdcWmUsed(): Int = core.hdcWmUsed()
    override fun hdcLtmUsed(): Int = core.hdcLtmUsed()
    override fun pdLtp(): Long = core.pdLtp()
    override fun pdLtd(): Long = core.pdLtd()
    override fun timestep(): Long = core.timestep()
}

/** Blind Qwen grading over the on-device model: non-blocking, never loads a model. */
class LlamaBlindGrader(
    private val model: LlamaTeacher,
    private val maxTokens: Int = BLIND_MAX_TOKENS,
    private val timeoutMs: Int = BLIND_TIMEOUT_MS,
) : QwenBlindGrader {

    override fun grade(question: String, fact: String, candidate: String): QwenGrade? {
        val prompt = BlindGradePrompt.build(question, fact, candidate)
        val raw = runCatching { model.tryReply(prompt, maxTokens, timeoutMs) }.getOrNull()
        if (raw.isNullOrBlank()) return null
        return BlindGradeParser.parse(raw)
    }

    companion object {
        /** One line (`GRADE=PASS CONF=0.82`) is well under this. */
        const val BLIND_MAX_TOKENS = 24

        /** A blind grade is one short line; a busy model answers "" first. */
        const val BLIND_TIMEOUT_MS = 3_000
    }
}

/**
 * Orchestrates the Learning Score for the app: baseline on first run, the
 * background auto-eval at the end of a Wake-Sleep cycle, the Lab `지금 평가`
 * button, single-flight gating and the atomic commit.
 */
class LearningScoreManager(
    private val probe: EvalProbeCore,
    private val store: LearningScoreStore,
    /** Copies the teacher store's facts (USER_EXPLICIT corrections). Read-only. */
    private val facts: () -> List<EvalFact>,
    private val grader: QwenBlindGrader?,
    /** Battery temperature in °C (NaN when unreadable). */
    private val thermalTempC: () -> Float,
    /**
     * Runs [block] with the engine held (the phone: `worker.withCore { block() }`).
     * Only the deterministic probe phase runs inside it; the Qwen grading runs
     * outside so a slow model never holds `CoreWorker`.
     */
    private val engineSection: suspend (block: () -> Unit) -> Unit,
    private val scope: CoroutineScope,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val dayKey: (Long) -> String = LearningScoreScheduler::defaultDayKey,
    private val dispatch: CoroutineContext = Dispatchers.IO,
) {

    private val evaluator = LearningScoreEvaluator(probe, clock)
    private val lock = Any()

    @Volatile
    private var state: LearningScoreState = store.load()

    @Volatile
    private var evaluating: Boolean = false

    init {
        LearningScoreBoard.publish(state)
    }

    val current: LearningScoreState get() = state
    val active: Boolean get() = evaluating

    /** Re-read `learning_score.json` (tests / after an import). */
    fun reload() {
        val loaded = store.load()
        state = loaded
        LearningScoreBoard.publish(loaded)
    }

    /** First run: no score recorded yet → one compact 20-item baseline. */
    fun maybeRunBaseline(aborted: () -> Boolean = { false }): Job? {
        if (!LearningScoreScheduler.shouldRunBaseline(state)) return null
        return start(LearningScoreSchema.TRIGGER_BASELINE, aborted)
    }

    /** The Lab `지금 평가` button: manual, never counted against the daily auto cap. */
    fun evaluateNow(aborted: () -> Boolean = { false }): Job? =
        start(LearningScoreSchema.TRIGGER_MANUAL, aborted)

    /**
     * Offered at the end of a Wake-Sleep cycle. Runs only while charging + idle,
     * only when the engine state hash changed since the last committed
     * evaluation, and at most twice per day (manual runs are not capped).
     * A phone with no score yet runs the baseline instead.
     */
    fun afterWakeSleepCycle(
        mode: GuardMode,
        charging: Boolean,
        idle: Boolean,
        stateHash: Long,
    ): Job? {
        val st = state
        if (LearningScoreScheduler.shouldRunBaseline(st)) return maybeRunBaseline()
        val decision = LearningScoreScheduler.autoDecision(
            state = st,
            nowMs = clock(),
            charging = charging,
            idle = idle,
            mode = mode,
            stateHash = stateHash,
            dayKey = dayKey,
        )
        if (!decision.run) return null
        return start(LearningScoreSchema.TRIGGER_AUTO)
    }

    /** Single-flight: one evaluation at a time (manual, auto and baseline share the gate). */
    fun start(trigger: String, aborted: () -> Boolean = { false }): Job? {
        synchronized(lock) {
            if (evaluating) return null
            evaluating = true
            LearningScoreBoard.publishEvaluating(true)
        }
        return scope.launch(dispatch) {
            try {
                runCatching { runEvaluation(trigger, aborted) }
            } finally {
                synchronized(lock) { evaluating = false }
                LearningScoreBoard.publishEvaluating(false)
            }
        }
    }

    /**
     * One complete evaluation. Returns null when cancelled/interrupted or when
     * the commit could not be written — nothing partial is ever persisted.
     */
    suspend fun runEvaluation(
        trigger: String,
        aborted: () -> Boolean = { false },
    ): LearningScoreRecord? {
        val now = clock()
        val before = state
        // Baseline is the compact 20-item rotation 0; every later run rotates
        // the paraphrases by the evaluation count (anti-memorization).
        val rotation = if (trigger == LearningScoreSchema.TRIGGER_BASELINE) 0 else before.totalEvaluations
        val items = LearningScoreBank.items(rotation)
        val factsNow = runCatching { facts() }.getOrDefault(emptyList())

        var probed: ProbeResult? = null
        engineSection { probed = evaluator.probe(items, factsNow, aborted) }
        val probe = probed ?: return null
        if (aborted()) return null
        // v0.7.1 (Kaya's 0.7.0 condition): a probe whose snapshot could not be
        // restored (`restored == false`) is NOT a read-only evaluation — the
        // live engine was left mutated. Commit nothing: no record, no state,
        // no `learning_score.json` write.
        if (!probe.restored) return null

        val temp = runCatching { thermalTempC() }.getOrDefault(Float.NaN)
        val record = evaluator.complete(
            probe = probe,
            grader = grader,
            thermalTempC = temp,
            previous = before.latest,
            trigger = trigger,
            aborted = aborted,
        ) ?: return null
        if (aborted()) return null

        return commit(before, record, trigger, now)
    }

    private fun commit(
        before: LearningScoreState,
        record: LearningScoreRecord,
        trigger: String,
        nowMs: Long,
    ): LearningScoreRecord? {
        // v0.7.1 — the same guard at the commit itself: never persist a record
        // whose probe could not put the engine back bit-for-bit.
        if (!record.restored) return null
        val day = dayKey(nowMs)
        val next = when (trigger) {
            LearningScoreSchema.TRIGGER_AUTO -> {
                val countToday = if (before.dayKey == day) before.autoCount else 0
                before.copy(
                    latest = record,
                    baselineDone = true,
                    dayKey = day,
                    autoCount = countToday + 1,
                    lastEvaluatedStateHash = record.stateHash,
                    totalEvaluations = before.totalEvaluations + 1,
                )
            }

            else -> before.copy(
                latest = record,
                baselineDone = true,
                lastEvaluatedStateHash = record.stateHash,
                totalEvaluations = before.totalEvaluations + 1,
            )
        }
        // One atomic write of the whole state: a complete run or nothing.
        if (!store.save(next)) return null
        state = next
        LearningScoreBoard.publish(next)
        return record
    }
}
