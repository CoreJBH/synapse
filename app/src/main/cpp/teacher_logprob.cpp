#include "teacher_logprob.h"

#include <cctype>
#include <limits>

namespace synapse {
namespace teacher {

namespace {

/**
 * The one key whose value is the model's own text. Compared leniently (ASCII
 * lower-case, surrounding spaces trimmed) because the grammar forces the exact
 * spelling but a build without a grammar does not — and a classifier that only
 * recognised one spelling would silently call every token structure, which reads
 * downstream as "no measurement" instead of as a bug.
 */
bool is_correction_key(const std::string & key) {
    std::size_t first = 0;
    std::size_t last = key.size();
    while (first < last && std::isspace(static_cast<unsigned char>(key[first]))) ++first;
    while (last > first && std::isspace(static_cast<unsigned char>(key[last - 1]))) --last;
    if (last - first != 10) return false;  // "correction"
    const char * wanted = "correction";
    for (std::size_t i = 0; i < 10; ++i) {
        const unsigned char c = static_cast<unsigned char>(key[first + i]);
        if (static_cast<char>(std::tolower(c)) != wanted[i]) return false;
    }
    return true;
}

}  // namespace

TokenRole VerdictStreamClassifier::observe(const char * bytes, std::size_t n) {
    bool content = false;
    for (std::size_t i = 0; i < n; ++i) {
        if (consume(static_cast<unsigned char>(bytes[i]))) content = true;
    }
    return content ? TokenRole::Content : TokenRole::Structure;
}

bool VerdictStreamClassifier::consume(unsigned char c) {
    switch (where_) {
        case Where::Outside:
            if (c == '"') {
                // A key is the string that follows `{` or `,`; anything else is
                // a value. `:` and whitespace change nothing.
                if (expecting_key_) {
                    where_ = Where::InKey;
                    key_.clear();
                    expecting_key_ = false;
                } else {
                    where_ = Where::InValue;
                    in_content_ = is_correction_key(last_key_);
                    if (in_content_) correction_seen_ = true;
                }
                return false;
            }
            if (c == '{' || c == ',') expecting_key_ = true;
            return false;

        case Where::InKey:
            if (escaped_) {
                escaped_ = false;
                key_.push_back(static_cast<char>(c));
                return false;
            }
            if (c == '\\') {
                escaped_ = true;
                return false;
            }
            if (c == '"') {
                where_ = Where::Outside;
                last_key_ = key_;
                return false;
            }
            key_.push_back(static_cast<char>(c));
            return false;

        case Where::InValue:
            if (escaped_) {
                // The escaped character is part of the value (`\"` is a quote the
                // model wrote), so it counts with it.
                escaped_ = false;
                return in_content_;
            }
            if (c == '\\') {
                escaped_ = true;
                return in_content_;
            }
            if (c == '"') {
                where_ = Where::Outside;
                in_content_ = false;
                return false;
            }
            return in_content_;
    }
    return false;
}

void LogprobTally::add(float logprob, TokenRole role) {
    if (!std::isfinite(logprob)) return;
    if (role == TokenRole::Content) {
        content_sum_ += static_cast<double>(logprob);
        ++content_count_;
    } else {
        structure_sum_ += static_cast<double>(logprob);
        ++structure_count_;
    }
}

float LogprobTally::content_mean() const {
    if (content_count_ <= 0) return std::nanf("");
    return static_cast<float>(content_sum_ / static_cast<double>(content_count_));
}

float LogprobTally::structural_mean() const {
    if (structure_count_ <= 0) return std::nanf("");
    return static_cast<float>(structure_sum_ / static_cast<double>(structure_count_));
}

float masked_logprob(const float * logits, std::size_t n, std::size_t chosen) {
    if (logits == nullptr || n == 0 || chosen >= n) return std::nanf("");
    float max_logit = -std::numeric_limits<float>::infinity();
    for (std::size_t i = 0; i < n; ++i) {
        if (std::isnan(logits[i])) continue;
        if (logits[i] > max_logit) max_logit = logits[i];
    }
    if (!std::isfinite(max_logit)) return std::nanf("");      // every candidate masked
    if (!std::isfinite(logits[chosen])) return std::nanf("");  // the answer itself was masked
    double sum = 0.0;
    for (std::size_t i = 0; i < n; ++i) {
        if (!std::isfinite(logits[i])) continue;  // masked/NaN entries carry no mass
        sum += std::exp(static_cast<double>(logits[i]) - static_cast<double>(max_logit));
    }
    if (!(sum > 0.0)) return std::nanf("");
    return static_cast<float>((static_cast<double>(logits[chosen]) - static_cast<double>(max_logit)) -
                              std::log(sum));
}

}  // namespace teacher
}  // namespace synapse
