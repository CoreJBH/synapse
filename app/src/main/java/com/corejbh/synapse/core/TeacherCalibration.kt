package com.corejbh.synapse.core

import kotlin.math.exp

/**
 * Stage B follow-up — confidence calibration for the on-device teacher.
 *
 * A small language model's self-report is not a probability. Ask Qwen 0.5B for a
 * verdict and it will happily write `"confidence":0.9` for a correction it made
 * up, because the number is text, not a measurement. Two signals exist that the
 * model cannot talk its way out of:
 *
 *  - **its own tokens**: the mean log-probability the sampler produced, over the
 *    `correction` value only and after the grammar's mask (v0.6.4 — see
 *    `teacher_logprob.h`). `exp` of that mean is the probability of the answer it
 *    actually wrote: a peaked, well-supported answer scores near 1.0, a guess
 *    scores far below even when the sentence says 0.9.
 *  - **its anchoring**: an answer that matches something the app already knows —
 *    the reference the caller supplied, the fact the store holds, or Synapse's
 *    own prediction — is checkable; one that matches nothing is a claim with
 *    nothing behind it.
 *
 * The calibrated value is the weighted mean of the three, and then **it may only
 * go down**: `calibrated = min(raw, blend)`. That asymmetry is deliberate. The
 * `0.65` gate asks "was the teacher sure enough to change a fact?", and
 * calibration must never turn a teacher that was not sure into one that was. A
 * model whose tokens and anchors agree keeps the confidence it claimed; a model
 * whose words and log-probabilities disagree loses it, and the answer lands in
 * quarantine where it can be inspected instead of taught.
 *
 * **v0.6.4 — the PASS hole.** Until this version a `PASS` was anchored at 1.0
 * ("there is no text to check"), which arithmetically meant
 *
 *     blend = 0.5·claim + 0.3·tokens + 0.2   ⇒   0.5·claim ≥ 0.45  ⇒  claim ≥ 0.90
 *
 * passed the gate at *any* token probability, including none at all: a teacher
 * that wrote `"confidence":0.9` about a prediction nothing supported reinforced
 * a stored fact without a single measured token behind it. Two things now close
 * that: a `PASS` is anchored to the fact it would reinforce (agreement 1.0,
 * contradiction 0.5, nothing to check 0.6), and the anchor is a **ceiling** for a
 * PASS — an approval cannot be more confident than the support for it, however
 * loudly the model claims otherwise.
 *
 * **v0.6.5 — the NaN hole.** For a `CORRECT`, a NaN token mean (or a reported
 * signal whose mean is missing) used to be treated as "no signal": the token
 * weight was dropped and `claim + anchor` alone could clear `0.65`. A `CORRECT`
 * with an invalid token signal now calibrates to 0 and is quarantined; an absent
 * signal (`signal == null`, the rule-based path) is unchanged.
 *
 * Everything here is pure Kotlin and integer/`Float` math over an answer the
 * engine already produced, so the JVM test can drive exact boundaries.
 */

/** What the engine knows about its own answer, beyond the answer's text. */
data class TeacherSignal(
    /**
     * Mean log-probability of the `correction`'s tokens (content only), measured
     * after the grammar's mask. null when the engine has no logits (rule-based)
     * or the answer carried no content token at all (a PASS).
     */
    val meanLogprob: Float? = null,
    val tokens: Int = 0,
    val latencyMs: Long = 0,
    /** How many tokens the content mean was taken over (0 when there were none). */
    val contentTokens: Int = 0,
    /** Mean log-probability of the schema's forced tokens; logs only, never the gate. */
    val structuralLogprob: Float? = null,
)

/**
 * The fact the store holds for a case's topic, as the calibrator sees it.
 *
 * [originTag] matters: a `SYNAPSE_MEMORY` item was written from the very
 * prediction a PASS is approving, so agreeing with it proves nothing — the
 * circularity v0.6.4 removes. Only a fact the user stated or an earlier teacher
 * answer taught can stand as independent support.
 */
data class TeacherStoredFact(val text: String, val originTag: OriginTag) {
    /** True when this fact is evidence *about* the prediction rather than a copy of it. */
    val independent: Boolean get() = originTag != OriginTag.SYNAPSE_MEMORY
}

/** Turns a teacher's claim into the number the gate compares with 0.65. */
interface TeacherCalibrator {
    fun calibrate(
        verdict: TeacherVerdict,
        case: TeacherCase,
        signal: TeacherSignal?,
        stored: TeacherStoredFact? = null,
    ): Int

    /** The rule-based teacher's numbers are exact by construction: no change. */
    object None : TeacherCalibrator {
        override fun calibrate(
            verdict: TeacherVerdict,
            case: TeacherCase,
            signal: TeacherSignal?,
            stored: TeacherStoredFact?,
        ): Int = verdict.confidencePpm
    }
}

/**
 * The calibration described above, with every weight and cap named so a report
 * can explain a number instead of asserting it.
 *
 * | signal | weight | why |
 * | --- | --- | --- |
 * | the model's own claim | 500 | what it said; never ignored, never trusted alone |
 * | mean token probability | 300 | measured, not claimed |
 * | anchoring to reference / prediction / stored fact | 200 | checkable against something else |
 */
class ConfidenceCalibrator(
    private val claimWeight: Int = 500,
    private val tokenWeight: Int = 300,
    private val anchorWeight: Int = 200,
) : TeacherCalibrator {

    override fun calibrate(
        verdict: TeacherVerdict,
        case: TeacherCase,
        signal: TeacherSignal?,
        stored: TeacherStoredFact?,
    ): Int {
        val raw = verdict.confidencePpm.coerceIn(0, TeacherVerdictSchema.CONFIDENCE_MAX_PPM)

        // v0.6.5 — a CORRECT may not fall back to claim + anchor when its token
        // measurement is unusable. `tokenConfidencePpm` treats NaN/±inf as "no
        // signal" (null), which is right for a PASS with no content token and for
        // an engine without logits, but for a CORRECT it silently dropped the
        // 300-weight token term: a claim of 0.95 anchored to the reference then
        // blended to (0.5·0.95 + 0.2·1.0) / 0.7 ≈ 0.96 and cleared the 0.65 gate.
        // A NaN is not "no logits": the engine answered through the measured
        // path and the measurement failed (or a reported signal has no content
        // mean — the same case, after LlamaTeacher maps NaN to null). That answer
        // is quarantined, never promoted.
        if (hasInvalidTokenSignal(verdict, signal)) return 0

        val tokenPpm = tokenConfidencePpm(signal?.meanLogprob)
        val anchorPpm = anchorPpm(verdict, case, stored)

        var weightSum = claimWeight.toLong() + anchorWeight.toLong()
        var weighted = raw.toLong() * claimWeight + anchorPpm.toLong() * anchorWeight
        if (tokenPpm != null) {
            weightSum += tokenWeight.toLong()
            weighted += tokenPpm.toLong() * tokenWeight
        }
        if (weightSum <= 0) return raw
        val blend = (weighted / weightSum).coerceIn(0L, TeacherVerdictSchema.CONFIDENCE_MAX_PPM.toLong())

        // Downward only: calibration can lower a claim, never turn a 0.64 into a
        // value that passes the 0.65 gate.
        var calibrated = minOf(raw.toLong(), blend)

        // v0.6.4 — a PASS approving a fact cannot be surer than its support. The
        // claim is capped by the anchor as well as blended with it, so a model
        // that writes 0.95 about a prediction nothing corroborates is quarantined
        // at the anchor's value instead of clearing the gate on its own word.
        if (verdict.kind == TeacherVerdictKind.PASS) {
            calibrated = minOf(calibrated, anchorPpm.toLong())
        }
        return calibrated.toInt()
    }

    /**
     * `exp(mean log p)` in ppm — the geometric-mean probability of the tokens the
     * answer was made of. NaN and impossible values are "no signal" (null), not
     * confidence 0: an engine that did not report logits has not said anything.
     */
    fun tokenConfidencePpm(meanLogprob: Float?): Int? {
        if (meanLogprob == null || meanLogprob.isNaN() || meanLogprob.isInfinite()) return null
        val p = exp(meanLogprob.toDouble())
        if (p <= 0.0) return 0
        if (p >= 1.0) return TeacherVerdictSchema.CONFIDENCE_MAX_PPM
        return (p * 1_000_000.0).toInt().coerceIn(0, TeacherVerdictSchema.CONFIDENCE_MAX_PPM)
    }

    /**
     * How well the answer is anchored.
     *
     *  - **A correction** is anchored to a text the caller already had: 1.0 when
     *    it repeats the reference or Synapse's own prediction, 0.5 when something
     *    to compare existed and did not match, and 0.75 when the case offers
     *    nothing to compare — a discount for being unverifiable, but not a
     *    rejection of an answer that had no way to be checked.
     *  - **A PASS** is not "nothing to check": it is the claim *"what is stored
     *    here is right"*. It is anchored to the fact the store holds (or, with
     *    nothing stored, to the reference): 1.0 when the prediction agrees, 0.5
     *    when it contradicts, and [PASS_ANCHOR_NONE_PPM] when there is nothing on
     *    which either could be checked. That last value is below the 0.65 gate on
     *    purpose — it is the one that used to be a free 1.0.
     */
    fun anchorPpm(
        verdict: TeacherVerdict,
        case: TeacherCase,
        stored: TeacherStoredFact? = null,
    ): Int = when (verdict.kind) {
        TeacherVerdictKind.PASS -> passAnchorPpm(case, stored)
        TeacherVerdictKind.CORRECT -> correctionAnchorPpm(verdict, case)
        // UNCERTAIN / REJECT promote nothing; their confidence is never the reason
        // anything is stored, so the anchor stays neutral (and their values stay
        // far below the gate either way).
        else -> TeacherVerdictSchema.CONFIDENCE_MAX_PPM
    }

    private fun correctionAnchorPpm(verdict: TeacherVerdict, case: TeacherCase): Int {
        val correction = TeacherKeys.of(verdict.correction)
        if (correction.isEmpty()) return ANCHOR_NONE_PPM
        val anchors = listOf(case.reference, case.before.prediction)
            .map { TeacherKeys.of(it) }
            .filter { it.isNotEmpty() }
        if (anchors.isEmpty()) return ANCHOR_NONE_PPM
        return if (anchors.any { it == correction }) ANCHOR_MATCH_PPM else ANCHOR_MISS_PPM
    }

    /**
     * The support for a PASS: does the prediction the teacher approves agree with
     * something that is not itself?
     *
     * The store's `SYNAPSE_MEMORY` entry is skipped — `observe()` writes it from
     * this very prediction, so it would agree with itself and hand every PASS a
     * free 1.0 (the same hole, one level down).
     */
    private fun passAnchorPpm(case: TeacherCase, stored: TeacherStoredFact?): Int {
        val prediction = TeacherKeys.of(case.before.prediction)
        if (prediction.isEmpty()) return PASS_ANCHOR_NONE_PPM
        val memory = stored?.takeIf { it.independent }?.let { TeacherKeys.of(it.text) }
        if (!memory.isNullOrEmpty()) {
            return if (memory == prediction) ANCHOR_MATCH_PPM else ANCHOR_MISS_PPM
        }
        val reference = TeacherKeys.of(case.reference)
        if (reference.isNotEmpty()) {
            return if (reference == prediction) ANCHOR_MATCH_PPM else ANCHOR_MISS_PPM
        }
        return PASS_ANCHOR_NONE_PPM
    }

    companion object {
        /**
         * A CORRECT whose reported token signal cannot support it.
         *
         * `signal == null` is "no signal at all" (rule-based teacher, or an engine
         * without logits) and keeps the existing claim + anchor arithmetic. A
         * non-null signal with `meanLogprob` NaN, ±inf, or null (LlamaTeacher maps
         * a NaN content mean to null) is an engine that was asked to measure and
         * did not produce a usable number: for a CORRECT that is an invalid
         * measurement, not a missing one, and must not pass on claim + anchor
         * alone. A PASS has no content token, so its null mean is expected and is
         * handled by the anchor ceiling instead.
         */
        fun hasInvalidTokenSignal(verdict: TeacherVerdict, signal: TeacherSignal?): Boolean {
            if (verdict.kind != TeacherVerdictKind.CORRECT || signal == null) return false
            val mean = signal.meanLogprob ?: return true
            return !mean.isFinite()
        }

        const val ANCHOR_MATCH_PPM = 1_000_000
        const val ANCHOR_MISS_PPM = 500_000
        const val ANCHOR_NONE_PPM = 750_000

        /**
         * A PASS with nothing to check it against.
         *
         * Under the weights above (`0.5·claim + 0.2·anchor` when no token was
         * measured), any anchor of 0.75 or more lets a claim of 1.0 alone clear
         * the 0.65 gate. 0.6 cannot: 0.5 + 0.2·0.6 = 0.62 < 0.65. It sits just
         * under the gate so the *number* is what refuses the promotion, not a
         * special case buried in the bridge.
         */
        const val PASS_ANCHOR_NONE_PPM = 600_000
    }
}
