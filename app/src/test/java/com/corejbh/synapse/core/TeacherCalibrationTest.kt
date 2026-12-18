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
 *
 * **v0.6.4 — the PASS hole these tests now close.** A `PASS` used to be anchored
 * at a hard-coded 1.0 ("there is no text to check"), which made
 * `blend = 0.5·claim + 0.3·tokens + 0.2`, so any claim ≥ 0.90 cleared 0.65 at
 * *any* token probability — including none. A teacher that approved a prediction
 * nothing supported reinforced a stored fact on its own word. A PASS is now
 * anchored to the fact it would reinforce, and that anchor is also a ceiling:
 * an approval cannot be surer than its support.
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

    private fun stored(text: String, tag: OriginTag = OriginTag.USER_EXPLICIT) =
        TeacherStoredFact(text, tag)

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
        assertEquals(ConfidenceCalibrator.ANCHOR_MATCH_PPM, calibrator.anchorPpm(v, case(), null))
    }

    @Test
    fun aCorrectionThatMatchesThePredictionIsAlsoAnchored() {
        val v = verdict(TeacherVerdictKind.CORRECT, "보리", 800_000)
        assertEquals(ConfidenceCalibrator.ANCHOR_MATCH_PPM, calibrator.anchorPpm(v, case(), null))
    }

    @Test
    fun aCorrectionThatMatchesNothingIsDiscounted() {
        val v = verdict(TeacherVerdictKind.CORRECT, "나비", 800_000)
        assertEquals(ConfidenceCalibrator.ANCHOR_MISS_PPM, calibrator.anchorPpm(v, case(), null))
    }

    @Test
    fun aCaseWithNothingToCompareIsNeitherRewardedNorRefused() {
        val v = verdict(TeacherVerdictKind.CORRECT, "나비", 800_000)
        assertEquals(
            ConfidenceCalibrator.ANCHOR_NONE_PPM,
            calibrator.anchorPpm(v, case(prediction = "", reference = ""), null),
        )
    }

    @Test
    fun aPassIsAnchoredToTheFactItWouldReinforce() {
        // The prediction agrees with the stored fact → real support.
        val agrees = verdict(TeacherVerdictKind.PASS, "", 900_000)
        assertEquals(
            ConfidenceCalibrator.ANCHOR_MATCH_PPM,
            calibrator.anchorPpm(agrees, case(prediction = "보리"), stored("보리")),
        )
        // The stored fact says something else → a contradiction, not a match.
        assertEquals(
            ConfidenceCalibrator.ANCHOR_MISS_PPM,
            calibrator.anchorPpm(agrees, case(prediction = "보리"), stored("콩이")),
        )
        // Nothing stored → the caller's reference is the only thing to check.
        assertEquals(
            ConfidenceCalibrator.ANCHOR_MISS_PPM,
            calibrator.anchorPpm(agrees, case(prediction = "보리", reference = "콩이"), null),
        )
        assertEquals(
            ConfidenceCalibrator.ANCHOR_MATCH_PPM,
            calibrator.anchorPpm(agrees, case(prediction = "보리", reference = "보리"), null),
        )
        // Nothing at all → the unverified value, the one that used to be a free 1.0.
        assertEquals(
            ConfidenceCalibrator.PASS_ANCHOR_NONE_PPM,
            calibrator.anchorPpm(agrees, case(prediction = "보리", reference = ""), null),
        )
        assertEquals(
            ConfidenceCalibrator.PASS_ANCHOR_NONE_PPM,
            calibrator.anchorPpm(verdict(TeacherVerdictKind.PASS, "", 900_000), case(prediction = ""), null),
        )
    }

    @Test
    fun theUnverifiedPassAnchorCannotReachTheGateByItself() {
        // The arithmetic the constant exists for: with the claim weight at 500 and
        // the anchor at 200, `0.5·1.0 + 0.2·anchor < 0.65` requires anchor < 0.75.
        val v = verdict(TeacherVerdictKind.PASS, "", 1_000_000)
        val calibrated = calibrator.calibrate(
            v, case(prediction = "보리", reference = ""), TeacherSignal(meanLogprob = -30f), null,
        )
        assertTrue("the anchor alone must not clear the gate", calibrated < TeacherVerdictSchema.CONFIDENCE_GATE_PPM)
        assertEquals(ConfidenceCalibrator.PASS_ANCHOR_NONE_PPM, calibrated)
    }

    @Test
    fun aSynapseMemoryFactIsNotEvidenceForItsOwnPass() {
        // `observe()` writes the prediction into the store as SYNAPSE_MEMORY, so a
        // PASS would always "agree" with it. That is the same hole one level down:
        // the fact is skipped, and the PASS is left unverified.
        val v = verdict(TeacherVerdictKind.PASS, "", 950_000)
        assertEquals(
            ConfidenceCalibrator.PASS_ANCHOR_NONE_PPM,
            calibrator.anchorPpm(v, case(prediction = "보리", reference = ""), stored("보리", OriginTag.SYNAPSE_MEMORY)),
        )
        // A teacher hint or a user statement *is* independent evidence.
        assertEquals(
            ConfidenceCalibrator.ANCHOR_MATCH_PPM,
            calibrator.anchorPpm(v, case(prediction = "보리", reference = ""), stored("보리", OriginTag.TEACHER_HINT)),
        )
    }

    @Test
    fun onlyUncertainAndRejectStayNeutral() {
        val unsure = verdict(TeacherVerdictKind.UNCERTAIN, "", 500_000)
        assertEquals(1_000_000, calibrator.anchorPpm(unsure, case(), null))
        val reject = verdict(TeacherVerdictKind.REJECT, "", 500_000)
        assertEquals(1_000_000, calibrator.anchorPpm(reject, case(), null))
    }

    // ---------------------------------------------------------------- the gate

    @Test
    fun aClaimedNineWithAHalfProbabilityAnswerFallsBelowTheGate() {
        // 0.9 claim, tokens average p = 0.1, correction matches nothing:
        // (500*0.9 + 300*0.1 + 200*0.5) / 1000 ≈ 0.58 → below the 0.65 gate.
        // The model sounded sure; its own tokens say it was guessing.
        val v = verdict(TeacherVerdictKind.CORRECT, "나비", 900_000)
        val calibrated = calibrator.calibrate(v, case(), TeacherSignal(meanLogprob = -2.3026f), null)
        // (500*900000 + 300*100000 + 200*500000) / 1000 = 580,000
        assertNear(580_000, calibrated, 50)
        assertTrue(calibrated < TeacherVerdictSchema.CONFIDENCE_GATE_PPM)
    }

    @Test
    fun aConfidentWellSupportedAnswerKeepsItsClaim() {
        val v = verdict(TeacherVerdictKind.CORRECT, "콩이", 800_000)
        val calibrated = calibrator.calibrate(v, case(), TeacherSignal(meanLogprob = -0.05f), null)
        // blend > raw, so the answer keeps exactly what it claimed.
        assertEquals(800_000, calibrated)
    }

    @Test
    fun anUnanchoredAnswerIsDiscountedEvenWithoutLogits() {
        // Rule-based-like engine (no logits): raw 0.70, matches nothing, and the
        // token weight is absent so the mean is over 500 + 200:
        // (500*0.70 + 200*0.50) / 700 ≈ 0.643 → quarantined.
        val v = verdict(TeacherVerdictKind.CORRECT, "나비", 700_000)
        val calibrated = calibrator.calibrate(v, case(), null, null)
        assertNear(642_857, calibrated, 2)
        assertTrue(calibrated < TeacherVerdictSchema.CONFIDENCE_GATE_PPM)
    }

    @Test
    fun anAnchoredAnswerWithoutLogitsKeepsItsClaim() {
        val v = verdict(TeacherVerdictKind.CORRECT, "콩이", 700_000)
        val calibrated = calibrator.calibrate(v, case(), null, null)
        assertEquals(700_000, calibrated)
    }

    @Test
    fun calibrationNeverLiftsAClaimOverTheGate() {
        // The worst case for a "helpful" calibrator: a low claim with perfect
        // support from every signal. 0.64 must stay 0.64.
        for (raw in listOf(0, 300_000, 640_000, 649_999)) {
            val v = verdict(TeacherVerdictKind.CORRECT, "콩이", raw)
            val calibrated = calibrator.calibrate(v, case(), TeacherSignal(meanLogprob = 0f, tokens = 40), null)
            assertTrue("raw $raw was lifted to $calibrated", calibrated <= raw)
            assertTrue(calibrated < TeacherVerdictSchema.CONFIDENCE_GATE_PPM)
        }
    }

    @Test
    fun exactlyTheGateStaysAtTheGate() {
        // A correction that repeats the reference at the boundary value: nothing
        // lowers it, and it is not below the gate.
        val v = verdict(TeacherVerdictKind.CORRECT, "콩이", 650_000)
        assertEquals(650_000, calibrator.calibrate(v, case(), null, null))
        assertFalse(650_000 < TeacherVerdictSchema.CONFIDENCE_GATE_PPM)
    }

    @Test
    fun theIdentityCalibratorChangesNothing() {
        val v = verdict(TeacherVerdictKind.CORRECT, "나비", 900_000)
        assertEquals(900_000, TeacherCalibrator.None.calibrate(v, case(), TeacherSignal(-3f), null))
    }

    @Test
    fun outOfRangeClaimsAreClampedFirst() {
        val high = verdict(TeacherVerdictKind.CORRECT, "콩이", 5_000_000)
        assertEquals(1_000_000, calibrator.calibrate(high, case(), null, null))
    }

    // ------------------------------------------------- v0.6.4 regression tests
    //
    // Each of these failed before the fix: `claim = 0.95` (or 1.0) on a PASS
    // cleared the 0.65 gate whatever the tokens said, because the anchor was a
    // hard-coded 1.0.

    @Test
    fun aPassWithNothingBehindItCannotReachTheGateHoweverSureItSays() {
        // claim 1.0, no content log-probability at all (t ≈ 0), nothing stored and
        // nothing to compare against: the exact answer the old formula promoted.
        for (meanLogprob in listOf(-30f, -8f, 0f, null)) {
            val v = verdict(TeacherVerdictKind.PASS, "", 1_000_000)
            val signal = meanLogprob?.let { TeacherSignal(meanLogprob = it) }
            val calibrated = calibrator.calibrate(v, case(prediction = "보리", reference = ""), signal, null)
            assertTrue(
                "PASS at claim 1.0 with meanLogprob=$meanLogprob became $calibrated",
                calibrated < TeacherVerdictSchema.CONFIDENCE_GATE_PPM,
            )
        }
    }

    @Test
    fun aPassAtNinetyFiveCannotReachTheGateWithoutSupport() {
        for (storedFact in listOf(null, stored("콩이"), stored("보리", OriginTag.SYNAPSE_MEMORY))) {
            val v = verdict(TeacherVerdictKind.PASS, "", 950_000)
            // A well-measured PASS that nothing supports: the tokens cannot carry it
            // alone, and a contradiction or a copy of itself is not support.
            val calibrated = calibrator.calibrate(
                v, case(prediction = "보리", reference = ""), TeacherSignal(meanLogprob = -0.05f), storedFact,
            )
            assertTrue(
                "PASS 0.95 with stored=$storedFact became $calibrated",
                calibrated < TeacherVerdictSchema.CONFIDENCE_GATE_PPM,
            )
        }
    }

    @Test
    fun aPassThatOnlyTheModelItselfWroteCannotBePromoted() {
        // The engine reported no logits (a build without them, or a PASS whose
        // correction is empty) *and* nothing stored: the renormalised blend would be
        // 0.857 from the claim alone, which is exactly what must not happen.
        val v = verdict(TeacherVerdictKind.PASS, "", 950_000)
        val calibrated = calibrator.calibrate(v, case(prediction = "보리", reference = ""), null, null)
        assertEquals(ConfidenceCalibrator.PASS_ANCHOR_NONE_PPM, calibrated)
        assertTrue(calibrated < TeacherVerdictSchema.CONFIDENCE_GATE_PPM)
    }

    @Test
    fun aPassThatContradictsTheStoredFactIsQuarantined() {
        // The claim and the tokens both say "sure", but the fact on the other side
        // of the comparison says the prediction is wrong.
        val v = verdict(TeacherVerdictKind.PASS, "", 1_000_000)
        val calibrated = calibrator.calibrate(
            v, case(prediction = "보리", reference = ""), TeacherSignal(meanLogprob = 0f), stored("콩이"),
        )
        assertEquals(ConfidenceCalibrator.ANCHOR_MISS_PPM, calibrated)
        assertTrue(calibrated < TeacherVerdictSchema.CONFIDENCE_GATE_PPM)
    }

    @Test
    fun aSupportedPassStillReinforces() {
        // The fix must not deafen the good path: a PASS whose prediction agrees with
        // the stored fact, and whose tokens were measured well, keeps its claim.
        val v = verdict(TeacherVerdictKind.PASS, "", 900_000)
        val calibrated = calibrator.calibrate(
            v, case(prediction = "보리", reference = ""), TeacherSignal(meanLogprob = -0.05f), stored("보리"),
        )
        assertEquals(900_000, calibrated)
        assertFalse(calibrated < TeacherVerdictSchema.CONFIDENCE_GATE_PPM)
    }

    @Test
    fun aSupportedPassWithBadTokensIsStillDiscounted() {
        // Anchored, but the model's own tokens were a guess: the blend brings it
        // down even though the anchor would allow more.
        // (500*0.9 + 300*0.05 + 200*1.0) / 1000 = 0.665 ≥ gate → it may reinforce…
        val v = verdict(TeacherVerdictKind.PASS, "", 900_000)
        val calibrated = calibrator.calibrate(
            v, case(prediction = "보리", reference = ""), TeacherSignal(meanLogprob = -3f), stored("보리"),
        )
        // …but a claim of 0.7 with the same support cannot.
        val lower = verdict(TeacherVerdictKind.PASS, "", 700_000)
        val lowerCalibrated = calibrator.calibrate(
            lower, case(prediction = "보리", reference = ""), TeacherSignal(meanLogprob = -3f), stored("보리"),
        )
        assertNear(664_936, calibrated, 200)  // p = 0.0498 pulls 0.9 down to the gate's edge
        assertTrue("0.7 with the same tokens is quarantined", lowerCalibrated < TeacherVerdictSchema.CONFIDENCE_GATE_PPM)
        assertTrue(lowerCalibrated < calibrated)
    }

    // ------------------------------------------------- v0.6.5 regression tests
    //
    // A CORRECT whose token log-probability signal is NaN must not pass on
    // claim + anchor alone. Before the fix `tokenConfidencePpm` returned null for
    // NaN, the token weight vanished, and a claim of 1.0 anchored to the reference
    // blended to (500·1.0 + 200·1.0) / 700 = 1.0 — a promotion with no measured
    // token behind it. A reported signal with no usable mean (LlamaTeacher maps
    // NaN to null) is the same hole on the real engine path.

    @Test
    fun aCorrectWithAnInvalidTokenSignalCannotPassOnClaimAndAnchorAlone() {
        val v = verdict(TeacherVerdictKind.CORRECT, "콩이", 1_000_000)
        val invalidSignals = listOf(
            TeacherSignal(meanLogprob = Float.NaN, tokens = 30, contentTokens = 4),
            TeacherSignal(meanLogprob = Float.POSITIVE_INFINITY, tokens = 30, contentTokens = 4),
            TeacherSignal(meanLogprob = Float.NEGATIVE_INFINITY, tokens = 30, contentTokens = 4),
            TeacherSignal(meanLogprob = null, tokens = 30, contentTokens = 0),
        )
        for (signal in invalidSignals) {
            val calibrated = calibrator.calibrate(v, case(), signal, null)
            assertTrue(
                "CORRECT claim 1.0 + anchor 1.0 with $signal became $calibrated",
                calibrated < TeacherVerdictSchema.CONFIDENCE_GATE_PPM,
            )
            assertEquals(0, calibrated)
        }
    }

    @Test
    fun anAbsentSignalStillLeavesTheRuleBasedPathOpen() {
        // A rule-based teacher reports no signal at all (`signal == null`) and its
        // numbers are exact by construction: the existing claim + anchor path stays.
        val v = verdict(TeacherVerdictKind.CORRECT, "콩이", 700_000)
        assertEquals(700_000, calibrator.calibrate(v, case(), null, null))
        assertFalse(ConfidenceCalibrator.hasInvalidTokenSignal(v, null))
        assertTrue(
            ConfidenceCalibrator.hasInvalidTokenSignal(v, TeacherSignal(meanLogprob = Float.NaN)),
        )
        // A PASS has no content token, so a NaN mean there is expected — the
        // anchor ceiling handles it, not this guard.
        val pass = verdict(TeacherVerdictKind.PASS, "", 900_000)
        assertFalse(
            ConfidenceCalibrator.hasInvalidTokenSignal(pass, TeacherSignal(meanLogprob = Float.NaN)),
        )
    }
}
