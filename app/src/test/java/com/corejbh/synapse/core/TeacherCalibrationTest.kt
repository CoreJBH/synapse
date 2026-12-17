package com.corejbh.synapse.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Stage B follow-up — the calibration arithmetic and, more importantly, the
 * boundary the gate lives on.
 *
 * The rule this file exists to pin is asymmetric on purpose: **calibration can
 * only lower a teacher's claim.** A model that wrote `0.70` while its own tokens
 * averaged `p = 0.40` must not reach the 0.65 gate, and a model that wrote
 * `0.64` must not reach it however well its answer is anchored — otherwise the
 * gate would be measuring the calibrator instead of the teacher.
 */
class TeacherCalibrationTest {

    private val calibrator = ConfidenceCalibrator()

    private fun verdict(
        kind: TeacherVerdictKind,
        correction: String = "",
        confidencePpm: Int,
    ) = TeacherVerdict(
        kind = kind,
        correction = correction,
        rewardPpm = 0,
        confidencePpm = confidencePpm,
        originTag = OriginTag.TEACHER_HINT,
    )

    private fun case(
        prompt: String = "강아지 이름",
        prediction: String = "보리",
        reference: String = "콩이",
    ) = TeacherCase(
        id = 1,
        reason = OfferReason.POST_TURN,
        before = BeforeSnapshot(
            prompt = prompt,
            topic = TeacherKeys.of(prompt),
            prediction = prediction,
            serial = 1,
            scorePpm = 500_000,
            tier = 1,
            novel = false,
            uncertain = true,
            capturedAtMs = 0,
        ),
        reference = reference,
        createdAtMs = 0,
    )

    // ------------------------------------------------------------ token signal

    @Test
    fun tokenConfidenceIsTheGeometricMeanProbability() {
        // exp(0) = 1.0; exp(-0.693) ≈ 0.5; exp(-2.303) ≈ 0.1
        assertEquals(1_000_000, calibrator.tokenConfidencePpm(0f))
        assertNear(500_000, calibrator.tokenConfidencePpm(-0.6931f)!!, 200)
        assertNear(100_000, calibrator.tokenConfidencePpm(-2.3026f)!!, 200)
        // A wildly unlikely answer is a small number, not a negative one.
        assertNear(0, calibrator.tokenConfidencePpm(-30f)!!, 10)
    }

    private fun assertNear(expected: Int, actual: Int, tolerance: Int) {
        assertTrue("expected $expected ± $tolerance but was $actual", kotlin.math.abs(expected - actual) <= tolerance)
    }

    @Test
    fun noLogitsIsNoSignal() {
        assertEquals(null, calibrator.tokenConfidencePpm(null))
        assertEquals(null, calibrator.tokenConfidencePpm(Float.NaN))
        assertEquals(null, calibrator.tokenConfidencePpm(Float.POSITIVE_INFINITY))
    }

    // ------------------------------------------------------------- anchoring

    @Test
    fun aCorrectionThatRepeatsTheReferenceIsAnchored() {
        val v = verdict(TeacherVerdictKind.CORRECT, "콩이", 800_000)
        assertEquals(ConfidenceCalibrator.ANCHOR_MATCH_PPM, calibrator.anchorPpm(v, case()))
    }

    @Test
    fun aCorrectionThatMatchesThePredictionIsAlsoAnchored() {
        val v = verdict(TeacherVerdictKind.CORRECT, "보리", 800_000)
        assertEquals(ConfidenceCalibrator.ANCHOR_MATCH_PPM, calibrator.anchorPpm(v, case()))
    }

    @Test
    fun aCorrectionThatMatchesNothingIsDiscounted() {
        val v = verdict(TeacherVerdictKind.CORRECT, "나비", 800_000)
        assertEquals(ConfidenceCalibrator.ANCHOR_MISS_PPM, calibrator.anchorPpm(v, case()))
    }

    @Test
    fun aCaseWithNothingToCompareIsNeitherRewardedNorRefused() {
        val v = verdict(TeacherVerdictKind.CORRECT, "나비", 800_000)
        assertEquals(
            ConfidenceCalibrator.ANCHOR_NONE_PPM,
            calibrator.anchorPpm(v, case(prediction = "", reference = "")),
        )
    }

    @Test
    fun onlyCorrectionsAnchor() {
        val pass = verdict(TeacherVerdictKind.PASS, "", 500_000)
        assertEquals(1_000_000, calibrator.anchorPpm(pass, case()))
        val unsure = verdict(TeacherVerdictKind.UNCERTAIN, "", 500_000)
        assertEquals(1_000_000, calibrator.anchorPpm(unsure, case()))
    }

    // ---------------------------------------------------------------- the gate

    @Test
    fun aClaimedNineWithAHalfProbabilityAnswerFallsBelowTheGate() {
        // 0.9 claim, tokens average p = 0.1, correction matches nothing:
        // (500*0.9 + 300*0.1 + 200*0.5) / 1000 ≈ 0.58 → below the 0.65 gate.
        // The model sounded sure; its own tokens say it was guessing.
        val v = verdict(TeacherVerdictKind.CORRECT, "나비", 900_000)
        val calibrated = calibrator.calibrate(v, case(), TeacherSignal(meanLogprob = -2.3026f))
        // (500*900000 + 300*100000 + 200*500000) / 1000 = 580,000
        assertNear(580_000, calibrated, 50)
        assertTrue(calibrated < TeacherVerdictSchema.CONFIDENCE_GATE_PPM)
    }

    @Test
    fun aConfidentWellSupportedAnswerKeepsItsClaim() {
        val v = verdict(TeacherVerdictKind.CORRECT, "콩이", 800_000)
        val calibrated = calibrator.calibrate(v, case(), TeacherSignal(meanLogprob = -0.05f))
        // blend > raw, so the answer keeps exactly what it claimed.
        assertEquals(800_000, calibrated)
    }

    @Test
    fun anUnanchoredAnswerIsDiscountedEvenWithoutLogits() {
        // Rule-based-like engine (no logits): raw 0.70, matches nothing, and the
        // token weight is absent so the mean is over 500 + 200:
        // (500*0.70 + 200*0.50) / 700 ≈ 0.643 → quarantined.
        val v = verdict(TeacherVerdictKind.CORRECT, "나비", 700_000)
        val calibrated = calibrator.calibrate(v, case(), null)
        assertNear(642_857, calibrated, 2)
        assertTrue(calibrated < TeacherVerdictSchema.CONFIDENCE_GATE_PPM)
    }

    @Test
    fun anAnchoredAnswerWithoutLogitsKeepsItsClaim() {
        val v = verdict(TeacherVerdictKind.CORRECT, "콩이", 700_000)
        val calibrated = calibrator.calibrate(v, case(), null)
        assertEquals(700_000, calibrated)
    }

    @Test
    fun calibrationNeverLiftsAClaimOverTheGate() {
        // The worst case for a "helpful" calibrator: a low claim with perfect
        // support from every signal. 0.64 must stay 0.64.
        for (raw in listOf(0, 300_000, 640_000, 649_999)) {
            val v = verdict(TeacherVerdictKind.CORRECT, "콩이", raw)
            val calibrated = calibrator.calibrate(v, case(), TeacherSignal(meanLogprob = 0f, tokens = 40))
            assertTrue("raw $raw was lifted to $calibrated", calibrated <= raw)
            assertTrue(calibrated < TeacherVerdictSchema.CONFIDENCE_GATE_PPM)
        }
    }

    @Test
    fun exactlyTheGateStaysAtTheGate() {
        val v = verdict(TeacherVerdictKind.PASS, "", 650_000)
        assertEquals(650_000, calibrator.calibrate(v, case(), null))
        assertFalse(650_000 < TeacherVerdictSchema.CONFIDENCE_GATE_PPM)
    }

    @Test
    fun theIdentityCalibratorChangesNothing() {
        val v = verdict(TeacherVerdictKind.CORRECT, "나비", 900_000)
        assertEquals(900_000, TeacherCalibrator.None.calibrate(v, case(), TeacherSignal(-3f)))
    }

    @Test
    fun outOfRangeClaimsAreClampedFirst() {
        val high = verdict(TeacherVerdictKind.PASS, "", 5_000_000)
        assertEquals(1_000_000, calibrator.calibrate(high, case(), null))
    }
}
