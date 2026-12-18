// Synapse — how sure the teacher's own tokens were (v0.6.4).
//
// Pure C++17, no llama.cpp and no JNI: the same functions are compiled into the
// APK's `synapse_llama` library and into
// `native-tests/teacher_logprob_gate_test.cpp`, so the number the gate reads is
// the number the gate test checks, not a second implementation that looks alike.
//
// Why this file exists. `meanLogprob` used to be the mean over *every* generated
// token of the raw, pre-mask softmax, and both halves of that were wrong:
//
//  1. **The boilerplate.** The GBNF grammar forces almost the whole answer:
//     `{"verdict":"PASS","correction":"`, `","reward":`, `,"confidence":`, the
//     verdict and origin literals, the closing braces. Those tokens are not the
//     model saying anything — the sampler had no choice — yet they were averaged
//     in with the words of the correction, so the mean mostly measured how well
//     the model copied a schema it could not deviate from.
//     [VerdictStreamClassifier] watches the JSON as it is emitted and tells a
//     *content* token (a byte of the `correction` value) from a *structural*
//     one; [LogprobTally] averages only the content mean, and keeps the
//     structural mean beside it for the log.
//
//  2. **The denominator.** `log p` was taken over all ~151k vocabulary entries,
//     with the grammar's mask not applied. Almost all of that mass sits on
//     tokens the grammar forbids, so a perfectly constrained answer scored as if
//     the model had been guessing, while a token the grammar left free scored
//     against a vocabulary that was never in play. [masked_logprob] is the
//     log-probability of the chosen token **over the candidates the sampler
//     actually kept** (grammar mask, top-k/top-p truncation, temperature) — the
//     distribution the model was really choosing from.
//
// The 0.65 gate consumes `exp(content_mean)`; a verdict whose correction has no
// content token at all returns NaN, which Kotlin reads as "no measurement" (a
// PASS has an empty correction, for instance) rather than as confidence 1.0.
#ifndef SYNAPSE_TEACHER_LOGPROB_H
#define SYNAPSE_TEACHER_LOGPROB_H

#include <cmath>
#include <cstddef>
#include <string>

namespace synapse {
namespace teacher {

/** Where a token's bytes sat in the verdict JSON. */
enum class TokenRole {
    /** Schema the grammar forced: keys, punctuation, literals, numbers. */
    Structure,

    /** A byte of the `correction` value — the model's own choice of words. */
    Content,
};

/**
 * Follows the JSON verdict as the sampler emits it and says, token by token,
 * whether the token carried any of the `correction` value.
 *
 * The stream is only ever this one flat object (the grammar guarantees it), but
 * the classifier is written as a small JSON string scanner so a token that
 * straddles a boundary (`":"`, `콩이","reward`) is attributed to the side its
 * bytes are actually on, and so an escaped quote inside the correction
 * (`\"`) does not end the value early.
 */
class VerdictStreamClassifier {
public:
    /** Feed one token's raw bytes; returns the role it is counted under. */
    TokenRole observe(const char * bytes, std::size_t n);

    /** True once a `correction` value string has been opened. */
    bool correction_seen() const { return correction_seen_; }

private:
    enum class Where {
        Outside,  // between tokens of the object
        InKey,    // inside a key string
        InValue,  // inside a string value
    };

    /** True when this byte belonged to the correction value. */
    bool consume(unsigned char c);

    Where where_ = Where::Outside;
    bool expecting_key_ = false;
    bool escaped_ = false;
    bool in_content_ = false;
    bool correction_seen_ = false;
    std::string key_;
    std::string last_key_;
};

/**
 * The per-role sums behind the two means.
 *
 * A NaN or infinite log-probability (a token the chain masked out, an engine
 * that did not measure) is *not* a zero: it is dropped, so it can never make an
 * unmeasured answer look confident or certain.
 */
class LogprobTally {
public:
    void add(float logprob, TokenRole role);

    int content_tokens() const { return content_count_; }
    int structural_tokens() const { return structure_count_; }

    /** Mean log-probability of the correction's tokens; NaN when there are none. */
    float content_mean() const;

    /** Mean log-probability of the schema's tokens, kept for the log only. */
    float structural_mean() const;

private:
    double content_sum_ = 0.0;
    double structure_sum_ = 0.0;
    int content_count_ = 0;
    int structure_count_ = 0;
};

/**
 * `log p` of `chosen` over the kept candidates — the post-mask distribution.
 *
 * `logits` is the candidate array **after** the sampler chain has applied the
 * grammar mask and its truncation (llama.cpp leaves a masked-out token at
 * -infinity), so the denominator is the mass the model was allowed to choose
 * from. Returns NaN when the array is empty, `chosen` is out of range, the
 * chosen token itself was masked out, or no candidate carries a finite logit —
 * "nothing was measured", never "the model was sure".
 */
float masked_logprob(const float * logits, std::size_t n, std::size_t chosen);

}  // namespace teacher
}  // namespace synapse

#endif  // SYNAPSE_TEACHER_LOGPROB_H
