// C++17 gate for the teacher's token measurement (v0.6.4).
//
// Run by `tools/run_cpp_tests.sh` with plain g++/clang++/zig c++. No llama.cpp,
// no Android: `teacher_logprob.cpp` is deliberately free of both, so the exact
// functions the phone's JNI entry point calls are the ones this gate exercises.
//
// What it pins — the two halves of Gilbert's review finding on `meanLogprob`:
//
//   ① **structural tokens are not evidence.** The GBNF forces the object's keys,
//      punctuation and literals, so averaging them into the mean measures the
//      schema. Only the bytes of the `correction` value are the model's choice;
//      a token that straddles the boundary is attributed to the side its bytes
//      are on, and an escaped quote inside the correction does not end it.
//   ② **the probability is post-mask.** A token the grammar masked out carries
//      no mass, so an answer the schema left exactly one option for is not
//      "unsure". The same test computes what the old raw-vocabulary softmax would
//      have said about the same content token, so the regression is visible as a
//      number and not only as a claim.
#include <cmath>
#include <cstdio>
#include <limits>
#include <string>
#include <vector>

#include "teacher_logprob.h"

namespace {

int g_failures = 0;

void check(const char * what, bool ok) {
    if (ok) {
        std::printf("  ok   %s\n", what);
        return;
    }
    ++g_failures;
    std::printf("  FAIL %s\n", what);
}

bool near(float a, float b, float tolerance) {
    if (std::isnan(a) || std::isnan(b)) return false;
    return std::fabs(a - b) <= tolerance;
}

constexpr float kMasked = -std::numeric_limits<float>::infinity();

using synapse::teacher::TokenRole;
using synapse::teacher::VerdictStreamClassifier;

// The JSON the grammar produces, split the way a BPE tokenizer splits it: the
// schema, the value of each field, the schema again. Written out as pieces
// (rather than as one string cut at byte offsets) so the boundary cases below are
// decisions about tokens, not about my arithmetic.

// {"verdict":"PASS","correction":"","reward":0.9,"confidence":0.9,"originTag":"TEACHER_HINT"}
const std::vector<std::string> kPassTokens = {
    "{", "\"verdict", "\":\"", "PASS", "\",\"", "correction", "\":\"", "\",\"",
    "reward", "\":\"", "0", ".", "9", ",", "\"confidence", "\":\"", "0", ".", "9",
    ",", "\"originTag", "\":\"", "TEACHER", "_HINT", "\"", "}",
};

// {"verdict":"CORRECT","correction":"내 강아지 이름은 콩이야","reward":0.2,...}
const std::vector<std::string> kCorrectTokens = {
    "{", "\"verdict", "\":\"", "CORR", "ECT", "\",\"", "correction", "\":\"",
    "내 강아지", " 이름은", " 콩이", "야", "\",\"", "reward", "\":\"", "0", ".", "2",
    ",", "\"confidence", "\":\"", "0", ".", "9", ",", "\"originTag", "\":\"",
    "TEACHER", "_HINT", "\"", "}",
};

std::vector<TokenRole> classify(const std::vector<std::string> & pieces) {
    VerdictStreamClassifier classifier;
    std::vector<TokenRole> roles;
    roles.reserve(pieces.size());
    for (const auto & p : pieces) roles.push_back(classifier.observe(p.data(), p.size()));
    return roles;
}

/** Feed one whole string, as one token. */
TokenRole feed(VerdictStreamClassifier & classifier, const std::string & piece) {
    return classifier.observe(piece.data(), piece.size());
}

// ------------------------------------------------------------------ ① roles

void aPassHasNoContentTokenAtAll() {
    std::printf("structure vs content\n");
    VerdictStreamClassifier classifier;
    int content = 0;
    for (const auto & piece : kPassTokens) {
        if (classifier.observe(piece.data(), piece.size()) == TokenRole::Content) {
            ++content;
            std::printf("       content token: %s\n", piece.c_str());
        }
    }
    check("the correction field was seen (so the classifier was in the object)", 
          classifier.correction_seen());
    check("a PASS has an empty correction, so it contributes no content token", content == 0);
}

void onlyTheCorrectionValueIsContent() {
    const auto roles = classify(kCorrectTokens);
    check("the correction's own tokens are content",
          roles[8] == TokenRole::Content && roles[9] == TokenRole::Content &&
              roles[10] == TokenRole::Content && roles[11] == TokenRole::Content);
    check("the token that opens the value (`\":`) is structure, not content",
          roles[7] == TokenRole::Structure);
    check("the token that closes the value and the comma are structure",
          roles[12] == TokenRole::Structure);
    check("the verdict literal is structure (the grammar chose it)",
          roles[3] == TokenRole::Structure && roles[4] == TokenRole::Structure);
    check("the correction key is structure", roles[6] == TokenRole::Structure);
    check("the reward number is structure",
          roles[15] == TokenRole::Structure && roles[16] == TokenRole::Structure &&
              roles[17] == TokenRole::Structure);
    check("the confidence number is structure",
          roles[21] == TokenRole::Structure && roles[23] == TokenRole::Structure);
    check("the originTag literal is structure",
          roles[27] == TokenRole::Structure && roles[28] == TokenRole::Structure);
    int content = 0;
    for (const auto role : roles) content += role == TokenRole::Content ? 1 : 0;
    check("exactly the correction's four tokens are content", content == 4);
}

void aTokenThatStraddlesTheBoundaryCountsAsContent() {
    // A tokenizer that merges the value's last byte with the next key: the token
    // carries real evidence, so it is content — dropping it would throw away the
    // model's own words because of where a BPE merge fell.
    VerdictStreamClassifier classifier;
    const std::string prefix = "{\"verdict\":\"CORRECT\",\"correction\":\"";
    feed(classifier, prefix);
    check("a token carrying correction bytes and schema bytes is content",
          feed(classifier, "콩이\",\"reward") == TokenRole::Content);
    check("the next token is structure again",
          feed(classifier, "\":0") == TokenRole::Structure);
}

void anEscapedQuoteDoesNotEndTheCorrection() {
    VerdictStreamClassifier classifier;
    feed(classifier, "{\"verdict\":\"CORRECT\",\"correction\":\"");
    // The model wrote: 그가 \"hi\" 라고 — one value, with escaped quotes in it.
    check("the escape and the escaped quote stay content",
          feed(classifier, "그가 \\\"") == TokenRole::Content);
    check("what follows the escaped quote stays content",
          feed(classifier, "hi\\\"") == TokenRole::Content);
    check("and so does the rest of the sentence",
          feed(classifier, " 라고") == TokenRole::Content);
    check("the real closing quote ends it",
          feed(classifier, "\",\"reward\":0}") == TokenRole::Structure);
}

void anUnknownKeyIsNotTheCorrection() {
    // `correctionHint` is not `correction`: a classifier that matched on a prefix
    // would call the model's draft a correction and average the wrong tokens.
    const std::vector<std::string> pieces = {
        "{", "\"correctionHint", "\":\"", "콩이", "\",\"", "correction", "\":\"", "나비", "\"}",
    };
    const auto roles = classify(pieces);
    check("a value under another key is not content", roles[3] == TokenRole::Structure);
    check("the correction value after it is content", roles[7] == TokenRole::Content);
}

// ---------------------------------------------------------------- ② the mean

void theMeanIsOverContentTokensOnly() {
    synapse::teacher::LogprobTally tally;
    // Schema tokens were near-certain (the grammar forced them); the words were
    // not. The old mean was dragged up by the boilerplate.
    for (int i = 0; i < 20; ++i) tally.add(-0.001f, TokenRole::Structure);
    tally.add(-1.5f, TokenRole::Content);
    tally.add(-0.5f, TokenRole::Content);

    check("two content tokens were counted", tally.content_tokens() == 2);
    check("twenty structural tokens were counted separately", tally.structural_tokens() == 20);
    check("the content mean is the words' mean, not the boilerplate's",
          near(tally.content_mean(), -1.0f, 1e-6f));
    check("the structural mean is kept for the log",
          near(tally.structural_mean(), -0.001f, 1e-6f));
}

void noContentTokenIsNoSignalNotOne() {
    synapse::teacher::LogprobTally empty;
    check("an empty tally has no content mean", std::isnan(empty.content_mean()));
    empty.add(-0.01f, TokenRole::Structure);
    check("a PASS (structure only) still has no content mean",
          std::isnan(empty.content_mean()));
    check("but it does have a structural mean", near(empty.structural_mean(), -0.01f, 1e-6f));
}

void anUnmeasuredTokenIsDroppedNotCountedAsZero() {
    synapse::teacher::LogprobTally tally;
    tally.add(std::nanf(""), TokenRole::Content);
    tally.add(kMasked, TokenRole::Content);
    check("NaN / -inf tokens are not counted", tally.content_tokens() == 0);
    check("so they cannot lift the mean to 0", std::isnan(tally.content_mean()));
    tally.add(-2.0f, TokenRole::Content);
    check("the one real token sets the mean", near(tally.content_mean(), -2.0f, 1e-6f));
}

// ------------------------------------------------------------- ③ post-mask

void aMaskedTokenCarriesNoMass() {
    // The grammar left two options: the value the model wrote (logit 3.0) and one
    // other (0.0). Everything else is masked out.
    const std::vector<float> kept = {3.0f, 0.0f};
    // p = e^3 / (e^3 + 1) = 0.9526 → log p = -0.0486
    check("the chosen token is measured against the two kept candidates",
          near(synapse::teacher::masked_logprob(kept.data(), kept.size(), 0), -0.0486f, 1e-3f));
    check("the other option is measured against the same denominator",
          near(synapse::teacher::masked_logprob(kept.data(), kept.size(), 1), -3.0486f, 1e-3f));
}

void aForcedTokenIsIt() {
    // Exactly one candidate survived the grammar: the token was not a choice at
    // all, and its own log-probability says so (0) — which is why structural
    // tokens are excluded from the mean instead of being trusted as certainty.
    const std::vector<float> only = {0.7f};
    check("a single candidate scores log p = 0",
          near(synapse::teacher::masked_logprob(only.data(), only.size(), 0), 0.f, 1e-6f));
}

void theRawVocabularyWouldHaveSaidSomethingElse() {
    // The same content token, measured the pre-0.6.4 way: a softmax over a
    // stand-in vocabulary that still holds the ~150k tokens the grammar forbade.
    // Masked, the answer was one of two options (log p = -0.05). Unmasked, the
    // forbidden tokens take most of the mass, and the same answer scores ~-3:
    // the old code called a well-supported answer "unsure" because of tokens the
    // model could never have emitted.
    const std::vector<float> kept = {3.0f, 0.0f};
    std::vector<float> raw = {3.0f, 0.0f};
    for (int i = 0; i < 2000; ++i) raw.push_back(-1.0f);  // forbidden stand-ins
    const float masked = synapse::teacher::masked_logprob(kept.data(), kept.size(), 0);
    const float unmasked = synapse::teacher::masked_logprob(raw.data(), raw.size(), 0);
    check("masking raises the measured probability of a good answer", masked > unmasked);
    check("and the gap is the mass the grammar had already excluded",
          unmasked < masked - 2.0f);
}

void anImpossibleMeasurementIsNaN() {
    const std::vector<float> all_masked = {kMasked, kMasked};
    check("an all-masked array is no measurement",
          std::isnan(synapse::teacher::masked_logprob(all_masked.data(), all_masked.size(), 0)));
    const std::vector<float> single = {1.0f};
    check("an out-of-range choice is no measurement",
          std::isnan(synapse::teacher::masked_logprob(single.data(), single.size(), 3)));
    check("an empty array is no measurement",
          std::isnan(synapse::teacher::masked_logprob(single.data(), 0, 0)));
    const std::vector<float> masked_choice = {2.0f, kMasked};
    check("a chosen token that was masked out is no measurement",
          std::isnan(synapse::teacher::masked_logprob(masked_choice.data(), 2, 1)));
    check("a null array is no measurement",
          std::isnan(synapse::teacher::masked_logprob(nullptr, 2, 0)));
}

// --------------------------------------------------------------- the number
//
// What the calibration gate finally consumes: exp(content_mean) in ppm.

void aGuessedCorrectionScoresLowEvenIfTheSchemaWasCertain() {
    const auto roles = classify(kCorrectTokens);
    synapse::teacher::LogprobTally tally;
    // Schema: certain (the grammar forced it). The correction's four tokens: the
    // model was guessing — log p ≈ -3 each (p ≈ 0.05).
    for (size_t i = 0; i < roles.size(); ++i) {
        tally.add(roles[i] == TokenRole::Content ? -3.0f : -0.0001f, roles[i]);
    }
    const float t = std::exp(tally.content_mean());
    check("the content mean is the guess, not the schema",
          near(tally.content_mean(), -3.0f, 1e-6f));
    check("exp(content mean) is far below the gate's 0.65", t < 0.10f);
}

void aForcedSchemaAloneCannotLookConfident() {
    // A PASS: not one content token. `exp(NaN)` is NaN by construction, and the
    // Kotlin calibrator reads NaN as "no measurement" — the old code, with the
    // boilerplate averaged in, produced a mean near 0 (t ≈ 1.0) and a PASS that
    // passed the gate on its own claim.
    const auto roles = classify(kPassTokens);
    synapse::teacher::LogprobTally tally;
    for (size_t i = 0; i < roles.size(); ++i) tally.add(-0.0001f, roles[i]);
    check("a PASS has no content mean to be confident with", std::isnan(tally.content_mean()));
    check("its structural mean says what it is: a forced schema",
          near(tally.structural_mean(), -0.0001f, 1e-6f));
}

}  // namespace

int main() {
    std::printf("teacher logprob gate (v0.6.4)\n\n");
    aPassHasNoContentTokenAtAll();
    onlyTheCorrectionValueIsContent();
    aTokenThatStraddlesTheBoundaryCountsAsContent();
    anEscapedQuoteDoesNotEndTheCorrection();
    anUnknownKeyIsNotTheCorrection();
    theMeanIsOverContentTokensOnly();
    noContentTokenIsNoSignalNotOne();
    anUnmeasuredTokenIsDroppedNotCountedAsZero();
    aMaskedTokenCarriesNoMass();
    aForcedTokenIsIt();
    theRawVocabularyWouldHaveSaidSomethingElse();
    anImpossibleMeasurementIsNaN();
    aGuessedCorrectionScoresLowEvenIfTheSchemaWasCertain();
    aForcedSchemaAloneCannotLookConfident();

    std::printf("\n");
    if (g_failures == 0) {
        std::printf("teacher logprob gate PASSED\n");
        return 0;
    }
    std::printf("teacher logprob gate FAILED: %d check(s)\n", g_failures);
    return 1;
}
