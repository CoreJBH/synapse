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
 *  - **its own tokens**: the mean log-probability the sampler produced. `exp` of
 *    that mean is the geometric-mean probability of the answer it actually
 *    wrote — a peaked, well-supported answer scores near 1.0, a guess scores far
 *    below even when the sentence says 0.9.
 *  - **its anchoring**: a correction that matches the reference the caller
 *    supplied (or the prediction Synapse already held) is checkable; one that
 *    matches neither is a claim with nothing behind it.
 *
 * The calibrated value is the weighted mean of the three, and then **it may only
 * go down**: `calibrated = min(raw, blend)`. That asymmetry is deliberate. The
 * `0.65` gate asks "was the teacher sure enough to change a fact?", and
 * calibration must never turn a teacher that was not sure into one that was. A
 * model whose tokens and anchors agree keeps the confidence it claimed; a model
 * whose words and log-probabilities disagree loses it, and the answer lands in
 * quarantine where it can be inspected instead of taught.
 *
 * Everything here is pure Kotlin and integer/`Float` math over an answer the
 * engine already produced, so the JVM test can drive exact boundaries.
 */

/** What the engine knows about its own answer, beyond the answer's text. */
data class TeacherSignal(
    /** Mean token log-probability. null when the engine has no logits (rule-based). */
    val meanLogprob: Float? = null,
    val tokens: Int = 0,
    val latencyMs: Long = 0,
)

/** Turns a teacher's claim into the number the gate compares with 0.65. */
interface TeacherCalibrator {
    fun calibrate(verdict: TeacherVerdict, case: TeacherCase, signal: TeacherSignal?): Int

    /** The rule-based teacher's numbers are exact by construction: no change. */
    object None : TeacherCalibrator {
        override fun calibrate(verdict: TeacherVerdict, case: TeacherCase, signal: TeacherSignal?): Int =
            verdict.confidencePpm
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
 * | anchoring to reference / prediction | 200 | checkable against something else |
 *
 * A verdict with no text to check (`UNCERTAIN`, `REJECT`, a blank correction)
 * has nothing to anchor, so its agreement score is 1.0 and only the first two
 * signals move it — it is going to quarantine anyway.
 */
class ConfidenceCalibrator(
    private val claimWeight: Int = 500,
    private val tokenWeight: Int = 300,
    private val anchorWeight: Int = 200,
) : TeacherCalibrator {

    override fun calibrate(verdict: TeacherVerdict, case: TeacherCase, signal: TeacherSignal?): Int {
        val raw = verdict.confidencePpm.coerceIn(0, TeacherVerdictSchema.CONFIDENCE_MAX_PPM)

        val tokenPpm = tokenConfidencePpm(signal?.meanLogprob)
        val anchorPpm = anchorPpm(verdict, case)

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
        return minOf(raw.toLong(), blend).toInt()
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
     * How well the answer is anchored: 1.0 when the correction repeats a text the
     * caller already had (the reference, or Synapse's own prediction), 0.5 when
     * something to compare existed and did not match, and 0.75 when the case
     * offers nothing to compare — a discount for being unverifiable, but not a
     * rejection of an answer that had no way to be checked.
     */
    fun anchorPpm(verdict: TeacherVerdict, case: TeacherCase): Int {
        if (verdict.kind != TeacherVerdictKind.CORRECT) return TeacherVerdictSchema.CONFIDENCE_MAX_PPM
        val correction = TeacherKeys.of(verdict.correction)
        if (correction.isEmpty()) return ANCHOR_NONE_PPM
        val anchors = listOf(case.reference, case.before.prediction)
            .map { TeacherKeys.of(it) }
            .filter { it.isNotEmpty() }
        if (anchors.isEmpty()) return ANCHOR_NONE_PPM
        return if (anchors.any { it == correction }) ANCHOR_MATCH_PPM else ANCHOR_MISS_PPM
    }

    companion object {
        const val ANCHOR_MATCH_PPM = 1_000_000
        const val ANCHOR_MISS_PPM = 500_000
        const val ANCHOR_NONE_PPM = 750_000
    }
}
