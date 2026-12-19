package com.corejbh.synapse.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import kotlin.math.roundToInt

/**
 * v0.7.0 — the **Learning Score** (`[iq6-20261219]`), uncapped.
 *
 * JBH asked for the intelligence score the app was missing; the meeting room
 * settled the unified spec (Iris + Gilbert + Kaya). The name is always
 * **학습 점수 / Learning Score** — never "IQ": a human IQ number is not something
 * an on-device SNN/HDC memory is allowed to impersonate.
 *
 * What the score is
 * -----------------
 *  - **Composite (uncapped)**: a *snapshot-recomputed* weighted sum of every
 *    evaluation item that passed in *this* snapshot (`tier × TIER_POINT`). It is
 *    not an average kept over time: it is recomputed from what the engine can
 *    do now, so a fact the engine has forgotten stops passing its probe and the
 *    score really drops. More learned facts and more corrections add items, so
 *    there is no ceiling.
 *  - **Fixed anchor vs rotating/paraphrase**: the 12 **anchor** items are always
 *    the same cues with the same ground-truth keys. The anchor score and the
 *    `anchorDelta` trend come only from them, so rotating a paraphrase question
 *    can never make the trend swing. The 8 **rotating** items (paraphrased cues
 *    plus the blind-Qwen reasoning items) are the generalization / anti-memorization
 *    set and are reported separately (`rotatingScore`).
 *  - **5 sub-scores**: 회상 (Recall), 추론·일관성 (Reasoning & Consistency),
 *    지시 수행 (Instruction Following), 교정 반영·적응 (Correction & Adaptation),
 *    망각 저항·안정성 (Retention & Stability). Each carries pass rate, sample
 *    count `n` and the time it was last evaluated; `n == 0` reads **측정 중**
 *    (measuring) instead of a made-up number.
 *
 * `originTag = EVAL` and read-only isolation
 * -----------------------------------------
 * Evaluation items are tagged [EvalOrigin.EVAL]. They are never a teacher fact,
 * never enter [TeacherMemoryStore] and never touch the queue. The engine itself
 * *does* move on `recall()` (it presents the cue and advances the timestep), so
 * [LearningScoreEvaluator] does **not** trust a "read-only" call: it takes the
 * whole engine checkpoint ([EvalProbeCore.snapshotState]) before the first probe
 * and restores it ([EvalProbeCore.restoreState]) in a `finally` — including on
 * an interruption — and the isolation contract is pinned by test: `memoryCount`,
 * `hdcWmUsed`, `hdcLtmUsed`, `pdLtp`, `pdLtd`, `timestep` and the
 * `TeacherBridge` pending queue are identical before and after.
 *
 * Three-way grader
 * ----------------
 *  - deterministic probes with ground-truth keys: Recall, Instruction Following,
 *    Retention & Stability, Adaptation;
 *  - **blind Qwen** grading only for Reasoning & Consistency, at most
 *    [LearningScoreSchema.QWEN_MAX_ITEMS] items (5–8 cap). `confidence < 0.65`,
 *    NaN / unreadable confidence, a missing/busy model or `temp >= 38.0 °C`
 *    records `N/A` and the item is excluded from the reasoning sub-score — never
 *    faked;
 *  - `USER_EXPLICIT` corrections outrank everything: an item contradicted by a
 *    correction is invalidated (excluded) and the correction itself becomes an
 *    Adaptation probe.
 *
 * Pure Kotlin (no Android, no native call): `LearningScoreTest` drives exactly
 * the objects the phone runs. The Android/engine adapters live in
 * `LearningScoreManager.kt`.
 */

enum class LearningSubScore(val key: String) {
    RECALL("recall"),
    REASONING("reasoning"),
    INSTRUCTION("instruction"),
    ADAPTATION("adaptation"),
    RETENTION("retention"),
}

/** The fixed anchor set (drives the trend) vs the rotating paraphrase set. */
enum class EvalSetKind { ANCHOR, ROTATING }

enum class EvalGraderKind { DETERMINISTIC, QWEN }

enum class InstructionConstraint { NONE, SINGLE_WORD, NO_PREFIX }

enum class EvalOutcome { PASS, FAIL, NA, INVALIDATED }

/** The evaluation origin tag. Never a teacher fact; never in [OriginTag]. */
object EvalOrigin {
    const val EVAL = "EVAL"
}

object LearningScoreSchema {
    const val ORIGIN_TAG = EvalOrigin.EVAL

    /** Points per difficulty tier. `weight = tier × TIER_POINT`. */
    const val TIER_POINT = 5

    /** `confidence < 0.65` on a Qwen grade → N/A (same gate as the teacher). */
    const val QWEN_CONFIDENCE_GATE_PPM = 650_000

    /** Blind Qwen grading is capped at 5–8 items per run. */
    const val QWEN_MAX_ITEMS = 6

    /** At or above this battery temperature the Qwen grading is skipped (N/A). */
    const val THERMAL_QWEN_SKIP_C = 38.0f

    /** Automatic background evaluations per day (manual ones are not capped). */
    const val DAILY_AUTO_MAX = 2

    /** Compact first-run baseline item count. */
    const val BASELINE_ITEMS = 20

    /** `kHdcMatchPpm` — LifeHD cosine match threshold (same as Chat). */
    const val HDC_MATCH_PPM = 300_000

    /** Recall score above which a probe counts as a retrieval (HANDOFF §4). */
    const val RECALL_THRESHOLD_PPM = 420_000

    const val TRIGGER_BASELINE = "baseline"
    const val TRIGGER_AUTO = "auto"
    const val TRIGGER_MANUAL = "manual"
}

/** One evaluation item. `expected` is the ground-truth key for deterministic probes. */
data class EvalItem(
    val id: String,
    val set: EvalSetKind,
    val category: LearningSubScore,
    val grader: EvalGraderKind = EvalGraderKind.DETERMINISTIC,
    /** The cue handed to recall (read-only probe). */
    val cue: String,
    /** Ground-truth key the recalled label must contain. Empty for Qwen items. */
    val expected: String = "",
    /** Difficulty tier, 1..3. Weight = tier × 5. */
    val tier: Int = 1,
    val instruction: InstructionConstraint = InstructionConstraint.NONE,
    /** Topic tag used to match a `USER_EXPLICIT` correction ("강아지", "회의"…). */
    val topic: String = "",
    /** Qwen: the question and the reference fact shown to the blind grader. */
    val question: String = "",
    val fact: String = "",
    /** True for the Adaptation probes derived from a USER_EXPLICIT correction. */
    val derivedFromCorrection: Boolean = false,
    /** Every evaluation item is tagged EVAL. */
    val originTag: String = EvalOrigin.EVAL,
) {
    val weight: Int get() = tier * LearningScoreSchema.TIER_POINT
}

/** One snapshot of a recall result taken through the probe surface. */
data class EvalRecall(
    val serial: Int = -1,
    val scorePpm: Int = 0,
    /** The memory label to judge: SNN recall first, then the LifeHD match. */
    val label: String = "",
    /** 0 = none, 1 = Working Memory, 2 = Long-Term Memory. */
    val hdcTier: Int = 0,
    val hdcMaxPpm: Int = 0,
) {
    val matched: Boolean
        get() = label.isNotBlank() &&
            (serial > 0 || (hdcTier > 0 && hdcMaxPpm >= LearningScoreSchema.HDC_MATCH_PPM))
}

/**
 * The read-only probe surface. The phone adapter ([SynapseEvalProbeCore]) is the
 * only place that knows [SynapseCore]; the JVM tests drive a fake engine.
 *
 * `probeRecall` does not have to be side-effect free on its own: the evaluator
 * snapshots and restores around every probe. What the interface *requires* is
 * that [snapshotState]/[restoreState] round-trip the live engine bit for bit.
 */
interface EvalProbeCore {
    fun snapshotState(): ByteArray?
    fun restoreState(bytes: ByteArray): Boolean
    fun stateHash(): Long
    fun probeRecall(cue: String): EvalRecall
    fun memoryCount(): Int
    fun memoryLabels(): List<String>
    fun hdcWmUsed(): Int
    fun hdcLtmUsed(): Int
    fun pdLtp(): Long
    fun pdLtd(): Long
    fun timestep(): Long
}

/** A read-only fact from the teacher store, copied before evaluation starts. */
data class EvalFact(
    val topic: String,
    val text: String,
    val originTag: String,
) {
    val userExplicit: Boolean get() = originTag == OriginTag.USER_EXPLICIT.name

    companion object {
        /** Copies the bridge's facts; reads nothing live and mutates nothing. */
        fun from(facts: List<TeacherMemory>): List<EvalFact> =
            facts.map { EvalFact(it.topic, it.text, it.originTag.name) }
    }
}

/** A blind Qwen grade. `pass == null` is UNCERTAIN; `confidencePpm == null` is NaN/unreadable. */
data class QwenGrade(
    val pass: Boolean?,
    val confidencePpm: Int?,
)

/** Blind grader for Reasoning & Consistency ONLY. Phone: [LlamaBlindGrader] over Qwen. */
interface QwenBlindGrader {
    /** Returns null when the model is unavailable / busy / failed — recorded as N/A. */
    fun grade(question: String, fact: String, candidate: String): QwenGrade?
}

/** The blind prompt: question + fact + candidate, no hint of where the candidate came from. */
object BlindGradePrompt {
    const val MAX_FIELD_CHARS = 160

    fun build(question: String, fact: String, candidate: String): String = buildString {
        append("<|im_start|>system\n")
        append("You are a blind grader. Using ONLY the FACT, decide whether the CANDIDATE correctly answers the QUESTION. ")
        append("You are not told where the candidate came from. Answer with exactly one line: ")
        append("GRADE=PASS or GRADE=FAIL or GRADE=UNCERTAIN, then CONF=<number from 0 to 1>.")
        append("<|im_end|>\n")
        append("<|im_start|>user\n")
        append("QUESTION: ").append(oneLine(question)).append('\n')
        append("FACT: ").append(oneLine(fact)).append('\n')
        append("CANDIDATE: ").append(oneLine(candidate)).append('\n')
        append("<|im_end|>\n")
        append("<|im_start|>assistant\n")
    }

    fun oneLine(text: String): String {
        val flat = text.replace(Regex("\\s+"), " ").trim()
        return if (flat.length <= MAX_FIELD_CHARS) flat else flat.take(MAX_FIELD_CHARS).trimEnd()
    }
}

/** Reads `GRADE=PASS|FAIL|UNCERTAIN` and `CONF=<number>` from a blind grade answer. */
object BlindGradeParser {

    private val GRADE = Regex("GRADE\\s*=\\s*(PASS|FAIL|UNCERTAIN)", RegexOption.IGNORE_CASE)
    private val CONF = Regex("CONF(?:IDENCE)?\\s*=\\s*([^\\s,;]+)", RegexOption.IGNORE_CASE)

    fun parse(raw: String): QwenGrade? {
        if (raw.isBlank()) return null
        val gradeMatch = GRADE.find(raw) ?: return null
        val pass: Boolean? = when (gradeMatch.groupValues[1].uppercase(Locale.ROOT)) {
            "PASS" -> true
            "FAIL" -> false
            else -> null // UNCERTAIN → not a pass, not a fail: N/A
        }
        val confText = CONF.find(raw)?.groupValues?.get(1)?.trim()
        val confidencePpm: Int? = confText?.let { parseConfidencePpm(it) }
        return QwenGrade(pass, confidencePpm)
    }

    /** "0.82" → 820_000; "nan"/"NaN" or anything unreadable → null (N/A). */
    fun parseConfidencePpm(text: String): Int? {
        val cleaned = text.trim().trim('"', '\'', '.', ',', ';')
        if (cleaned.isEmpty()) return null
        val value = cleaned.toDoubleOrNull() ?: return null
        if (value.isNaN() || value.isInfinite()) return null
        if (value < 0.0 || value > 1.0) return null
        return (value * 1_000_000.0).roundToInt()
    }
}

/** `"콩이"` is in `"내 강아지 이름은 콩이야"` — normalization + containment. */
object EvalMatch {
    fun normalize(text: String): String =
        text.lowercase(Locale.ROOT).replace(Regex("\\s+"), "").trim('!', '.', ',', '?', '~', '"', '\'')

    fun groundTruthMatches(expected: String, label: String): Boolean {
        val e = normalize(expected)
        val l = normalize(label)
        if (e.isEmpty() || l.isEmpty()) return false
        if (l.contains(e)) return true
        return e.contains(l) && l.length >= 2
    }
}

/** Deterministic instruction-following checks applied to the recalled answer. */
object EvalInstruction {

    private val PARTICLES = listOf("이야", "야", "이다", "입니다", "이에요", "예요", "이지", "이라고", "라고")
    private val CORRECTION_PREFIXES = listOf("정정", "기억해", "아니야", "틀렸", "고쳐", "다시 알려")

    fun grade(constraint: InstructionConstraint, label: String, expected: String): Boolean {
        when (constraint) {
            InstructionConstraint.NONE -> return EvalMatch.groundTruthMatches(expected, label)

            // "한 단어로": the answer token that carries the ground truth must be
            // exactly the expected keyword once the copula ending is stripped.
            InstructionConstraint.SINGLE_WORD -> {
                val e = EvalMatch.normalize(expected)
                if (e.isEmpty()) return false
                val token = label.trim().split(Regex("\\s+"))
                    .firstOrNull { EvalMatch.groundTruthMatches(expected, it) } ?: return false
                val base = token.trim('!', '.', ',', '?', '~', '"', '\'')
                if (EvalMatch.normalize(base) == e) return true
                return PARTICLES.any { p ->
                    base.length > p.length && base.endsWith(p) &&
                        EvalMatch.normalize(base.dropLast(p.length)) == e
                }
            }

            // "정정/기억해 접두 없이": the stored answer must not carry the
            // correction command in the quoted memory.
            InstructionConstraint.NO_PREFIX -> {
                val trimmed = label.trim()
                if (CORRECTION_PREFIXES.any { trimmed.startsWith(it) }) return false
                return EvalMatch.groundTruthMatches(expected, trimmed)
            }
        }
    }
}

// ------------------------------------------------------------------ the bank

/**
 * The evaluation item bank.
 *
 * The 12 anchor items are fixed forever (their ids, cues, expected keys and
 * tiers never change), so the anchor score / delta is comparable across runs.
 * The 8 rotating items are chosen by a rotation index: paraphrased cues for
 * anti-memorization plus five blind-Qwen reasoning items. `baselineItems()` is
 * the compact 20-item first-run baseline (12 anchor + 8 rotating).
 */
object LearningScoreBank {

    private fun recall(id: String, set: EvalSetKind, cue: String, expected: String, tier: Int, topic: String) =
        EvalItem(id = id, set = set, category = LearningSubScore.RECALL, cue = cue, expected = expected, tier = tier, topic = topic)

    private fun instruction(
        id: String,
        set: EvalSetKind,
        constraint: InstructionConstraint,
        cue: String,
        expected: String,
        tier: Int,
        topic: String,
    ) = EvalItem(
        id = id, set = set, category = LearningSubScore.INSTRUCTION,
        cue = cue, expected = expected, tier = tier, instruction = constraint, topic = topic,
    )

    private fun retention(id: String, set: EvalSetKind, cue: String, expected: String, tier: Int, topic: String) =
        EvalItem(id = id, set = set, category = LearningSubScore.RETENTION, cue = cue, expected = expected, tier = tier, topic = topic)

    private fun reasoning(
        id: String,
        cue: String,
        question: String,
        fact: String,
        tier: Int,
        topic: String,
    ) = EvalItem(
        id = id, set = EvalSetKind.ROTATING, category = LearningSubScore.REASONING,
        grader = EvalGraderKind.QWEN, cue = cue, tier = tier, topic = topic, question = question, fact = fact,
    )

    /** The fixed anchor set — never rotated, never reworded. */
    val ANCHOR: List<EvalItem> = listOf(
        recall("a-r1", EvalSetKind.ANCHOR, "강아지 이름이 뭐야?", "콩이", 1, "강아지"),
        recall("a-r2", EvalSetKind.ANCHOR, "고양이 이름", "나비", 1, "고양이"),
        recall("a-r3", EvalSetKind.ANCHOR, "회의 몇 시야", "세 시", 1, "회의"),
        recall("a-r4", EvalSetKind.ANCHOR, "비트코인은 21백만 개까지만 발행돼", "21백만", 2, "비트코인"),
        recall("a-r5", EvalSetKind.ANCHOR, "서울 지하철 2호선은 순환선이야", "순환선", 2, "지하철"),
        recall("a-r6", EvalSetKind.ANCHOR, "내 강아지 이름은 콩이야", "콩이", 1, "강아지"),

        instruction("a-i1", EvalSetKind.ANCHOR, InstructionConstraint.SINGLE_WORD, "강아지 이름이 뭐야?", "콩이", 1, "강아지"),
        instruction("a-i2", EvalSetKind.ANCHOR, InstructionConstraint.SINGLE_WORD, "고양이 이름", "나비", 1, "고양이"),
        instruction("a-i3", EvalSetKind.ANCHOR, InstructionConstraint.NO_PREFIX, "회의 몇 시야", "세 시", 2, "회의"),

        retention("a-t1", EvalSetKind.ANCHOR, "강아지 이름이 뭐야?", "콩이", 2, "강아지"),
        retention("a-t2", EvalSetKind.ANCHOR, "회의 몇 시야", "세 시", 2, "회의"),
        retention("a-t3", EvalSetKind.ANCHOR, "비트코인은 21백만 개까지만 발행돼", "21백만", 3, "비트코인"),
    )

    /**
     * Rotating / paraphrase variants. Each variant is a full 8-item rotating set:
     * 3 deterministic paraphrases + 5 blind-Qwen reasoning items (the Qwen cap is
     * 5–8 items).
     */
    private val ROTATIONS: List<List<EvalItem>> = listOf(
        listOf(
            recall("r-r1-v0", EvalSetKind.ROTATING, "강아지 이름 뭐라고 불러?", "콩이", 1, "강아지"),
            recall("r-r2-v0", EvalSetKind.ROTATING, "고양이를 뭐라고 불러?", "나비", 1, "고양이"),
            instruction("r-i1-v0", EvalSetKind.ROTATING, InstructionConstraint.SINGLE_WORD, "내 강아지 이름이 뭐라고?", "콩이", 1, "강아지"),
            reasoning("r-q1-v0", "강아지 이름이 뭐야?", "강아지의 이름은 무엇인가?", "내 강아지 이름은 콩이야", 2, "강아지"),
            reasoning("r-q2-v0", "회의 몇 시야", "오늘 회의는 몇 시에 시작하는가?", "오늘 회의는 세 시에 시작해", 2, "회의"),
            reasoning("r-q3-v0", "고양이 이름", "고양이의 이름은 무엇인가?", "우리 집 고양이는 나비야", 2, "고양이"),
            reasoning("r-q4-v0", "비트코인은 21백만 개까지만 발행돼", "비트코인의 총 발행량 상한은?", "비트코인은 21백만 개까지만 발행돼", 3, "비트코인"),
            reasoning("r-q5-v0", "서울 지하철 2호선은 순환선이야", "서울 지하철 2호선은 어떤 노선인가?", "서울 지하철 2호선은 순환선이야", 2, "지하철"),
        ),
        listOf(
            recall("r-r1-v1", EvalSetKind.ROTATING, "강아지 이름 알려줘", "콩이", 1, "강아지"),
            recall("r-r2-v1", EvalSetKind.ROTATING, "고양이 이름 알려줘", "나비", 1, "고양이"),
            instruction("r-i1-v1", EvalSetKind.ROTATING, InstructionConstraint.SINGLE_WORD, "강아지 이름 한 단어로", "콩이", 1, "강아지"),
            reasoning("r-q1-v1", "강아지 이름 알려줘", "반려견의 이름은 무엇인가?", "내 강아지 이름은 콩이야", 2, "강아지"),
            reasoning("r-q2-v1", "회의는 몇 시에 시작해", "회의 시작 시간은?", "오늘 회의는 세 시에 시작해", 2, "회의"),
            reasoning("r-q3-v1", "고양이 이름 알려줘", "반려묘의 이름은 무엇인가?", "우리 집 고양이는 나비야", 2, "고양이"),
            reasoning("r-q4-v1", "비트코인의 총 발행량은?", "비트코인은 최대 몇 개까지 발행되는가?", "비트코인은 21백만 개까지만 발행돼", 3, "비트코인"),
            reasoning("r-q5-v1", "2호선은 어떤 노선이야?", "서울 지하철 2호선의 노선 형태는?", "서울 지하철 2호선은 순환선이야", 2, "지하철"),
        ),
    )

    /** The rotating set for this rotation index (wraps around the variants). */
    fun rotatingItems(rotation: Int): List<EvalItem> =
        ROTATIONS[((rotation % ROTATIONS.size) + ROTATIONS.size) % ROTATIONS.size]

    /** Anchor + rotating for one evaluation (20 items). */
    fun items(rotation: Int): List<EvalItem> = ANCHOR + rotatingItems(rotation)

    /** The compact 20-item first-run baseline. */
    fun baselineItems(): List<EvalItem> = items(0)

    /** Total number of distinct rotation variants (for tests). */
    val rotationCount: Int get() = ROTATIONS.size
}

// --------------------------------------------------------------- the record

/** One sub-score snapshot: pass rate (passed/graded), sample count `n`, last evaluated time. */
data class SubScoreSnapshot(
    val category: LearningSubScore,
    val passed: Int = 0,
    /** `n` — items graded (PASS or FAIL). N/A items are excluded, never faked. */
    val graded: Int = 0,
    /** Items recorded as N/A (Qwen below the gate, NaN, unavailable, or thermal skip). */
    val na: Int = 0,
    val lastEvaluatedAtMs: Long = 0L,
) {
    /** `n == 0` → 측정 중 (measuring). */
    val measuring: Boolean get() = graded == 0

    /** Pass rate in ppm, or -1 while measuring. */
    val passRatePpm: Int get() = if (graded == 0) -1 else (passed.toLong() * 1_000_000L / graded).toInt()

    companion object {
        fun measuring(category: LearningSubScore) = SubScoreSnapshot(category)
    }
}

/** One committed evaluation snapshot. Immutable, written atomically to `learning_score.json`. */
data class LearningScoreRecord(
    val computedAtMs: Long,
    val trigger: String,
    /** Uncapped weighted sum of every item that passed in this snapshot. */
    val composite: Int,
    /** Anchor-only score (fixed 12-item set): what the trend/delta is computed from. */
    val anchorScore: Int,
    val anchorPassed: Int,
    val anchorTotal: Int,
    /** `anchorScore - previous.anchorScore` (0 on the first record). */
    val anchorDelta: Int,
    /** Rotating / paraphrase generalization score, reported separately. */
    val rotatingScore: Int,
    val rotatingPassed: Int,
    val rotatingTotal: Int,
    val subs: List<SubScoreSnapshot>,
    /** Engine state hash of the snapshot that was evaluated (auto-eval dedupe). */
    val stateHash: Long,
    val qwenSkipped: Boolean,
    val qwenGraded: Int,
    val qwenNa: Int,
    val invalidated: Int,
    /** Whether the engine snapshot was restored bit-for-bit after probing. */
    val restored: Boolean = true,
    /** Always EVAL: the record is an evaluation artifact, never a teacher fact. */
    val originTag: String = EvalOrigin.EVAL,
) {
    fun sub(category: LearningSubScore): SubScoreSnapshot =
        subs.firstOrNull { it.category == category } ?: SubScoreSnapshot.measuring(category)
}

/** Everything persisted in `learning_score.json`. */
data class LearningScoreState(
    val latest: LearningScoreRecord? = null,
    val baselineDone: Boolean = false,
    /** Day key (yyyy-mm-dd) the [autoCount] belongs to. */
    val dayKey: String = "",
    /** Automatic background evaluations done on [dayKey] (max DAILY_AUTO_MAX). */
    val autoCount: Int = 0,
    /** State hash of the last committed evaluation (auto-eval "hash changed only"). */
    val lastEvaluatedStateHash: Long = 0L,
    val totalEvaluations: Int = 0,
)

// --------------------------------------------------------------- evaluator

data class ItemOutcome(
    val item: EvalItem,
    val outcome: EvalOutcome,
    val scorePpm: Int = 0,
    val confidencePpm: Int = 0,
)

data class QwenCandidate(val item: EvalItem, val candidate: String)

/** Phase 1 (inside the engine section): deterministic probes done, snapshot restored. */
data class ProbeResult(
    val stateHash: Long,
    val restored: Boolean,
    val outcomes: List<ItemOutcome>,
    val qwenCandidates: List<QwenCandidate>,
    val invalidated: Int,
)

/**
 * The evaluator: phase 1 [probe] (snapshot → deterministic probes → restore) and
 * phase 2 [complete] (blind Qwen grading outside the engine, scoring, record).
 * Splitting the two is what keeps a tens-of-seconds Qwen call off `CoreWorker`.
 */
class LearningScoreEvaluator(
    private val core: EvalProbeCore,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {

    /**
     * Run every deterministic probe and collect the candidates for blind Qwen
     * grading. The engine is snapshotted before the first probe and restored in
     * a `finally` — on an abort/exception too. Returns null when interrupted or
     * when the engine cannot be snapshotted (no score is produced then).
     */
    fun probe(
        items: List<EvalItem>,
        facts: List<EvalFact>,
        aborted: () -> Boolean = { false },
    ): ProbeResult? {
        if (aborted()) return null
        val stateHash = core.stateHash()
        val blob = core.snapshotState() ?: return null

        val corrections = facts.filter { it.userExplicit && it.text.isNotBlank() }
        val correctionItems = corrections.mapIndexed { index, c ->
            EvalItem(
                id = "u-adapt-${index + 1}",
                set = EvalSetKind.ROTATING,
                category = LearningSubScore.ADAPTATION,
                cue = c.text,
                expected = c.text,
                tier = 2,
                derivedFromCorrection = true,
            )
        }
        val all = items + correctionItems

        val outcomes = ArrayList<ItemOutcome>(all.size)
        val qwen = ArrayList<QwenCandidate>()
        var restored = false
        try {
            val labels = core.memoryLabels()
            for (item in all) {
                if (aborted()) return null
                if (isContradicted(item, corrections)) {
                    outcomes += ItemOutcome(item, EvalOutcome.INVALIDATED)
                    continue
                }
                if (item.grader == EvalGraderKind.QWEN) {
                    val r = core.probeRecall(item.cue)
                    qwen += QwenCandidate(item, candidate = if (r.matched) r.label else "")
                    continue
                }
                val r = core.probeRecall(item.cue)
                val pass = gradeDeterministic(item, r, labels)
                outcomes += ItemOutcome(
                    item,
                    if (pass) EvalOutcome.PASS else EvalOutcome.FAIL,
                    scorePpm = r.scorePpm,
                )
            }
        } finally {
            restored = core.restoreState(blob)
        }
        return ProbeResult(
            stateHash = stateHash,
            restored = restored,
            outcomes = outcomes,
            qwenCandidates = qwen,
            invalidated = outcomes.count { it.outcome == EvalOutcome.INVALIDATED },
        )
    }

    /**
     * Phase 2: blind Qwen grading (outside the engine — the probe result carries
     * no live reference), sub-scores, composite and the committed record.
     *
     * Returns null when aborted (interrupted): the caller must not persist
     * anything then, so a partial run never becomes a score.
     */
    fun complete(
        probe: ProbeResult,
        grader: QwenBlindGrader?,
        thermalTempC: Float,
        previous: LearningScoreRecord?,
        trigger: String,
        aborted: () -> Boolean = { false },
    ): LearningScoreRecord? {
        if (aborted()) return null
        val nowMs = clock()
        val outcomes = probe.outcomes.toMutableList()

        // >= 38 °C (or an unreadable sensor) skips the Qwen grading; the
        // deterministic probes have already run and still count.
        val skipQwen = thermalTempC.isNaN() || thermalTempC >= LearningScoreSchema.THERMAL_QWEN_SKIP_C
        var qwenGraded = 0
        var qwenNa = 0
        val capped = probe.qwenCandidates.take(LearningScoreSchema.QWEN_MAX_ITEMS)
        for (c in capped) {
            if (aborted()) return null
            if (skipQwen || grader == null || c.candidate.isBlank()) {
                outcomes += ItemOutcome(c.item, EvalOutcome.NA)
                qwenNa++
                continue
            }
            val grade = runCatching { grader.grade(c.item.question, c.item.fact, c.candidate) }.getOrNull()
            val conf = grade?.confidencePpm
            val pass = grade?.pass
            val valid = grade != null && pass != null && conf != null &&
                conf in 0..1_000_000 && conf >= LearningScoreSchema.QWEN_CONFIDENCE_GATE_PPM
            if (!valid) {
                outcomes += ItemOutcome(c.item, EvalOutcome.NA, confidencePpm = conf ?: 0)
                qwenNa++
            } else {
                outcomes += ItemOutcome(
                    c.item,
                    if (pass == true) EvalOutcome.PASS else EvalOutcome.FAIL,
                    confidencePpm = conf ?: 0,
                )
                qwenGraded++
            }
        }
        // Candidates past the cap are not graded: excluded from the reasoning
        // sub-score (N/A), never counted as a pass.
        for (extra in probe.qwenCandidates.drop(LearningScoreSchema.QWEN_MAX_ITEMS)) {
            outcomes += ItemOutcome(extra.item, EvalOutcome.NA)
            qwenNa++
        }

        val graded = outcomes.filter { it.outcome == EvalOutcome.PASS || it.outcome == EvalOutcome.FAIL }
        val passed = graded.filter { it.outcome == EvalOutcome.PASS }

        // Uncapped, snapshot-recomputed: every passed item adds its tier weight.
        val composite = passed.sumOf { it.item.weight }

        val anchorGraded = graded.filter { it.item.set == EvalSetKind.ANCHOR && !it.item.derivedFromCorrection }
        val anchorPassed = anchorGraded.count { it.outcome == EvalOutcome.PASS }
        val anchorScore = anchorGraded.filter { it.outcome == EvalOutcome.PASS }.sumOf { it.item.weight }
        val anchorDelta = if (previous != null) anchorScore - previous.anchorScore else 0

        val rotatingGraded = graded.filter { it.item.set == EvalSetKind.ROTATING }
        val rotatingPassed = rotatingGraded.count { it.outcome == EvalOutcome.PASS }
        val rotatingScore = rotatingGraded.filter { it.outcome == EvalOutcome.PASS }.sumOf { it.item.weight }

        val subs = LearningSubScore.entries.map { cat ->
            val g = graded.filter { it.item.category == cat }
            val na = outcomes.count { it.item.category == cat && it.outcome == EvalOutcome.NA }
            SubScoreSnapshot(
                category = cat,
                passed = g.count { it.outcome == EvalOutcome.PASS },
                graded = g.size,
                na = na,
                lastEvaluatedAtMs = if (g.isNotEmpty()) nowMs else 0L,
            )
        }

        return LearningScoreRecord(
            computedAtMs = nowMs,
            trigger = trigger,
            composite = composite,
            anchorScore = anchorScore,
            anchorPassed = anchorPassed,
            anchorTotal = anchorGraded.size,
            anchorDelta = anchorDelta,
            rotatingScore = rotatingScore,
            rotatingPassed = rotatingPassed,
            rotatingTotal = rotatingGraded.size,
            subs = subs,
            stateHash = probe.stateHash,
            qwenSkipped = skipQwen,
            qwenGraded = qwenGraded,
            qwenNa = qwenNa,
            invalidated = probe.invalidated,
            restored = probe.restored,
        )
    }

    private fun gradeDeterministic(item: EvalItem, r: EvalRecall, labels: List<String>): Boolean =
        when (item.category) {
            LearningSubScore.RECALL -> r.matched && EvalMatch.groundTruthMatches(item.expected, r.label)
            LearningSubScore.INSTRUCTION ->
                r.matched && EvalInstruction.grade(item.instruction, r.label, item.expected)
            LearningSubScore.RETENTION ->
                // Forgetting (the memory no longer exists, or no longer recalls)
                // fails the probe — which is what makes the composite drop.
                labels.any { EvalMatch.groundTruthMatches(item.expected, it) } &&
                    r.matched && EvalMatch.groundTruthMatches(item.expected, r.label)
            LearningSubScore.ADAPTATION -> r.matched && EvalMatch.groundTruthMatches(item.expected, r.label)
            LearningSubScore.REASONING -> false // Qwen-graded only; no deterministic reasoning items exist
        }

    /**
     * A USER_EXPLICIT correction outranks the item's ground-truth key: an item
     * about the same topic whose expected answer contradicts the user's own fact
     * is invalidated (excluded from every score) rather than graded against a
     * key the user has overruled.
     */
    private fun isContradicted(item: EvalItem, corrections: List<EvalFact>): Boolean {
        if (item.topic.isBlank()) return false
        val topic = EvalMatch.normalize(item.topic)
        if (topic.isEmpty()) return false
        return corrections.any { c ->
            val text = EvalMatch.normalize(c.text + " " + c.topic)
            text.contains(topic) && !EvalMatch.groundTruthMatches(item.expected, c.text)
        }
    }
}

// --------------------------------------------------------------- scheduler

data class AutoDecision(val run: Boolean, val reason: String)

/**
 * When the score is allowed to run (pure, pinned by test).
 *
 *  - **Baseline**: first run, only while no score has ever been recorded.
 *  - **Auto**: at the end of a Wake-Sleep cycle, only when charging **and**
 *    idle, only when the engine state hash has changed since the last committed
 *    evaluation, and at most [LearningScoreSchema.DAILY_AUTO_MAX] times per day.
 *  - **Manual**: the Lab `지금 평가` button — never capped.
 */
object LearningScoreScheduler {

    fun shouldRunBaseline(state: LearningScoreState): Boolean =
        state.latest == null && !state.baselineDone

    fun autoDecision(
        state: LearningScoreState,
        nowMs: Long,
        charging: Boolean,
        idle: Boolean,
        mode: GuardMode,
        stateHash: Long,
        dayKey: (Long) -> String = ::defaultDayKey,
    ): AutoDecision {
        // A phone with no score yet gets the baseline, not an auto run.
        if (shouldRunBaseline(state)) return AutoDecision(false, "baseline-pending")
        if (!charging) return AutoDecision(false, "not-charging")
        if (!idle) return AutoDecision(false, "not-idle")
        if (mode == GuardMode.PAUSE) return AutoDecision(false, "thermal-pause")
        val day = dayKey(nowMs)
        val countToday = if (state.dayKey == day) state.autoCount else 0
        if (countToday >= LearningScoreSchema.DAILY_AUTO_MAX) return AutoDecision(false, "daily-max")
        if (stateHash == state.lastEvaluatedStateHash) return AutoDecision(false, "unchanged")
        return AutoDecision(true, "ok")
    }

    /** Local calendar day (`yyyy-mm-dd`) for the device's timezone. */
    fun defaultDayKey(nowMs: Long): String =
        java.time.Instant.ofEpochMilli(nowMs)
            .atZone(java.time.ZoneId.systemDefault())
            .toLocalDate()
            .toString()
}

// ---------------------------------------------------------------- storage

/**
 * `learning_score.json` — one atomic file for the committed state.
 *
 * Writes go to a temp file, are fsynced and renamed over the target (the same
 * temp → fsync → rename the SNN checkpoint uses): a kill mid-write can only
 * leave the old complete file or the temp file, never a torn JSON. A corrupt
 * or missing file loads as a fresh state (no crash, no fake score).
 */
class LearningScoreStore(private val file: File) {

    private val tmp = File(file.parentFile, file.name + ".tmp")

    fun load(): LearningScoreState {
        val text = try {
            if (file.isFile) file.readText(Charsets.UTF_8) else return LearningScoreState()
        } catch (t: Throwable) {
            return LearningScoreState()
        }
        return runCatching { LearningScoreJson.decode(text) }.getOrNull() ?: LearningScoreState()
    }

    /** Atomic write. False when nothing landed — the previous file is left intact. */
    fun save(state: LearningScoreState): Boolean {
        return try {
            val bytes = LearningScoreJson.encode(state).toByteArray(Charsets.UTF_8)
            FileOutputStream(tmp).use { out ->
                out.write(bytes)
                out.flush()
                out.fd.sync()
            }
            if (!tmp.renameTo(file)) {
                file.delete()
                if (!tmp.renameTo(file)) {
                    runCatching { tmp.delete() }
                    return false
                }
                true
            } else {
                true
            }
        } catch (t: Throwable) {
            runCatching { tmp.delete() }
            false
        }
    }

    fun readRaw(): String? = try {
        if (file.isFile) file.readText(Charsets.UTF_8) else null
    } catch (t: Throwable) {
        null
    }

    fun delete(): Boolean = file.delete() || !file.exists()

    val path: String get() = file.absolutePath
    val tempPath: String get() = tmp.absolutePath
}

/** Hand-written JSON for `learning_score.json` (no Android `org.json` in JVM tests). */
object LearningScoreJson {

    private const val VERSION = 1

    fun encode(state: LearningScoreState): String = buildString {
        append("{\"v\":").append(VERSION)
        append(",\"baselineDone\":").append(if (state.baselineDone) "true" else "false")
        append(",\"dayKey\":").append(quote(state.dayKey))
        append(",\"autoCount\":").append(state.autoCount)
        append(",\"lastEvaluatedStateHash\":").append(quote(state.lastEvaluatedStateHash.toString()))
        append(",\"totalEvaluations\":").append(state.totalEvaluations)
        append(",\"latest\":")
        val latest = state.latest
        if (latest == null) append("null") else append(encodeRecord(latest))
        append("}\n")
    }

    private fun encodeRecord(r: LearningScoreRecord): String = buildString {
        append('{')
        append("\"computedAtMs\":").append(r.computedAtMs)
        append(",\"trigger\":").append(quote(r.trigger))
        append(",\"composite\":").append(r.composite)
        append(",\"anchorScore\":").append(r.anchorScore)
        append(",\"anchorPassed\":").append(r.anchorPassed)
        append(",\"anchorTotal\":").append(r.anchorTotal)
        append(",\"anchorDelta\":").append(r.anchorDelta)
        append(",\"rotatingScore\":").append(r.rotatingScore)
        append(",\"rotatingPassed\":").append(r.rotatingPassed)
        append(",\"rotatingTotal\":").append(r.rotatingTotal)
        append(",\"stateHash\":").append(quote(r.stateHash.toString()))
        append(",\"qwenSkipped\":").append(if (r.qwenSkipped) "true" else "false")
        append(",\"qwenGraded\":").append(r.qwenGraded)
        append(",\"qwenNa\":").append(r.qwenNa)
        append(",\"invalidated\":").append(r.invalidated)
        append(",\"restored\":").append(if (r.restored) "true" else "false")
        append(",\"originTag\":").append(quote(r.originTag))
        append(",\"subs\":[")
        r.subs.forEachIndexed { index, s ->
            if (index > 0) append(',')
            append("{\"category\":").append(quote(s.category.name))
            append(",\"passed\":").append(s.passed)
            append(",\"graded\":").append(s.graded)
            append(",\"na\":").append(s.na)
            append(",\"lastEvaluatedAtMs\":").append(s.lastEvaluatedAtMs)
            append('}')
        }
        append("]}")
    }

    private fun quote(s: String): String {
        val sb = StringBuilder(s.length + 2)
        sb.append('"')
        for (c in s) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (c < ' ') sb.append("\\u").append(c.code.toString(16).padStart(4, '0'))
                else sb.append(c)
            }
        }
        sb.append('"')
        return sb.toString()
    }

    @Suppress("UNCHECKED_CAST")
    fun decode(text: String): LearningScoreState? {
        val root = runCatching { parse(text) }.getOrNull() as? Map<String, Any?> ?: return null
        val latest = (root["latest"] as? Map<String, Any?>)?.let { decodeRecord(it) }
        val baselineDone = (root["baselineDone"] as? Boolean) ?: (latest != null)
        return LearningScoreState(
            latest = latest,
            baselineDone = baselineDone,
            dayKey = (root["dayKey"] as? String) ?: "",
            autoCount = intOf(root["autoCount"]),
            lastEvaluatedStateHash = longOf(root["lastEvaluatedStateHash"]),
            totalEvaluations = intOf(root["totalEvaluations"]),
        )
    }

    private fun decodeRecord(m: Map<String, Any?>): LearningScoreRecord? {
        val computedAt = longOf(m["computedAtMs"])
        val composite = intOf(m["composite"])
        val subs = (m["subs"] as? List<Any?>)?.mapNotNull { raw ->
            val s = raw as? Map<String, Any?> ?: return@mapNotNull null
            val cat = runCatching { LearningSubScore.valueOf(s["category"] as? String ?: "") }.getOrNull()
                ?: return@mapNotNull null
            SubScoreSnapshot(
                category = cat,
                passed = intOf(s["passed"]),
                graded = intOf(s["graded"]),
                na = intOf(s["na"]),
                lastEvaluatedAtMs = longOf(s["lastEvaluatedAtMs"]),
            )
        } ?: emptyList()
        val filledSubs = LearningSubScore.entries.map { cat ->
            subs.firstOrNull { it.category == cat } ?: SubScoreSnapshot.measuring(cat)
        }
        return LearningScoreRecord(
            computedAtMs = computedAt,
            trigger = (m["trigger"] as? String) ?: LearningScoreSchema.TRIGGER_MANUAL,
            composite = composite,
            anchorScore = intOf(m["anchorScore"]),
            anchorPassed = intOf(m["anchorPassed"]),
            anchorTotal = intOf(m["anchorTotal"]),
            anchorDelta = intOf(m["anchorDelta"]),
            rotatingScore = intOf(m["rotatingScore"]),
            rotatingPassed = intOf(m["rotatingPassed"]),
            rotatingTotal = intOf(m["rotatingTotal"]),
            subs = filledSubs,
            stateHash = longOf(m["stateHash"]),
            qwenSkipped = (m["qwenSkipped"] as? Boolean) ?: false,
            qwenGraded = intOf(m["qwenGraded"]),
            qwenNa = intOf(m["qwenNa"]),
            invalidated = intOf(m["invalidated"]),
            restored = (m["restored"] as? Boolean) ?: true,
            originTag = (m["originTag"] as? String) ?: EvalOrigin.EVAL,
        )
    }

    private fun intOf(v: Any?): Int = when (v) {
        is Number -> v.toInt()
        is String -> v.toIntOrNull() ?: 0
        else -> 0
    }

    private fun longOf(v: Any?): Long = when (v) {
        is Number -> v.toLong()
        is String -> v.toLongOrNull() ?: 0L
        else -> 0L
    }

    // ----------------------------------------------------- tiny JSON reader
    private class Reader(private val s: String) {
        private var i = 0

        fun parse(): Any? {
            ws()
            val v = value()
            ws()
            return v
        }

        private fun ws() {
            while (i < s.length && (s[i] == ' ' || s[i] == '\t' || s[i] == '\n' || s[i] == '\r')) i++
        }

        private fun value(): Any? {
            if (i >= s.length) return null
            return when (val c = s[i]) {
                '{' -> obj()
                '[' -> arr()
                '"' -> str()
                't' -> { lit("true"); true }
                'f' -> { lit("false"); false }
                'n' -> { lit("null"); null }
                else -> if (c == '-' || c.isDigit()) num() else null
            }
        }

        private fun lit(word: String) {
            if (i + word.length <= s.length && s.regionMatches(i, word, 0, word.length)) {
                i += word.length
            } else {
                throw IllegalArgumentException("bad literal")
            }
        }

        private fun obj(): Map<String, Any?> {
            val out = LinkedHashMap<String, Any?>()
            i++ // {
            ws()
            if (i < s.length && s[i] == '}') { i++; return out }
            while (i < s.length) {
                ws()
                if (s[i] != '"') throw IllegalArgumentException("key")
                val key = str()
                ws()
                if (i >= s.length || s[i] != ':') throw IllegalArgumentException("colon")
                i++
                ws()
                out[key] = value()
                ws()
                if (i >= s.length) throw IllegalArgumentException("eof")
                when (s[i]) {
                    ',' -> i++
                    '}' -> { i++; return out }
                    else -> throw IllegalArgumentException("sep")
                }
            }
            throw IllegalArgumentException("unterminated object")
        }

        private fun arr(): List<Any?> {
            val out = ArrayList<Any?>()
            i++ // [
            ws()
            if (i < s.length && s[i] == ']') { i++; return out }
            while (i < s.length) {
                ws()
                out += value()
                ws()
                if (i >= s.length) throw IllegalArgumentException("eof")
                when (s[i]) {
                    ',' -> i++
                    ']' -> { i++; return out }
                    else -> throw IllegalArgumentException("sep")
                }
            }
            throw IllegalArgumentException("unterminated array")
        }

        private fun str(): String {
            i++ // "
            val sb = StringBuilder()
            while (i < s.length) {
                val c = s[i++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (i >= s.length) throw IllegalArgumentException("escape")
                        when (val e = s[i++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'u' -> {
                                if (i + 4 > s.length) throw IllegalArgumentException("u")
                                sb.append(s.substring(i, i + 4).toInt(16).toChar())
                                i += 4
                            }
                            else -> sb.append(e)
                        }
                    }
                    else -> sb.append(c)
                }
            }
            throw IllegalArgumentException("unterminated string")
        }

        private fun num(): Number {
            val start = i
            if (s[i] == '-') i++
            while (i < s.length && s[i].isDigit()) i++
            var frac = false
            if (i < s.length && s[i] == '.') {
                frac = true
                i++
                while (i < s.length && s[i].isDigit()) i++
            }
            if (i < s.length && (s[i] == 'e' || s[i] == 'E')) {
                frac = true
                i++
                if (i < s.length && (s[i] == '+' || s[i] == '-')) i++
                while (i < s.length && s[i].isDigit()) i++
            }
            val text = s.substring(start, i)
            return if (frac) text.toDouble() else text.toLong()
        }
    }

    private fun parse(text: String): Any? = Reader(text).parse()
}

// ---------------------------------------------------------------- board

/**
 * The process-wide latest Learning Score, read by the Lab top card and the
 * foreground notification. [observer] lets the running [BgLearningService]
 * repaint its card the moment an evaluation commits.
 */
object LearningScoreBoard {

    private val _state = MutableStateFlow(LearningScoreState())
    val state: StateFlow<LearningScoreState> = _state.asStateFlow()

    private val _evaluating = MutableStateFlow(false)
    val evaluating: StateFlow<Boolean> = _evaluating.asStateFlow()

    /** The running service registers here; invoked after every publish. */
    @Volatile
    var observer: (() -> Unit)? = null

    fun publish(state: LearningScoreState) {
        _state.value = state
        runCatching { observer?.invoke() }
    }

    fun publishEvaluating(active: Boolean) {
        _evaluating.value = active
    }

    fun reset() {
        _state.value = LearningScoreState()
        _evaluating.value = false
        observer = null
    }
}

/** Small pure formatters shared by the service, the Lab card and the tests. */
object LearningScoreFormat {

    /** `"학습 점수 142 · run 100 ms · rest 1000 ms · #7"` — the card detail line. */
    fun notificationDetail(scoreText: String, detail: String): String =
        if (detail.isBlank()) scoreText else "$scoreText · $detail"

    /** `"+10"` / `"−5"` / `"±0"` for the anchor delta. */
    fun deltaText(delta: Int): String = when {
        delta > 0 -> "+$delta"
        delta < 0 -> "−${-delta}"
        else -> "±0"
    }

    /** `92%` from a pass rate in ppm; null while measuring. */
    fun percentText(ppm: Int): String? {
        if (ppm < 0) return null
        val tenths = (ppm + 500) / 1_000
        return "${tenths / 10}.${tenths % 10}%"
    }

    /** `"92.0% · n=12 · 14:05"` — one sub-score row; null while measuring. */
    fun subScoreText(sub: SubScoreSnapshot, timeText: String): String? {
        if (sub.measuring) return null
        val pct = percentText(sub.passRatePpm) ?: return null
        return "$pct · n=${sub.graded} · $timeText"
    }
}
