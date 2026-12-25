#include "teacher_prompt.h"

#include <cctype>

namespace synapse {
namespace teacher {

const char * const kGrammar =
    "root ::= \"{\" ws \"\\\"verdict\\\"\" ws \":\" ws verdict ws \",\" ws \"\\\"correction\\\"\" ws \":\" ws string ws \",\" ws \"\\\"reward\\\"\" ws \":\" ws number ws \",\" ws \"\\\"confidence\\\"\" ws \":\" ws number ws \",\" ws \"\\\"originTag\\\"\" ws \":\" ws origin ws \"}\"\n"
    "verdict ::= \"\\\"PASS\\\"\" | \"\\\"CORRECT\\\"\" | \"\\\"UNCERTAIN\\\"\" | \"\\\"REJECT\\\"\"\n"
    "origin ::= \"\\\"USER_EXPLICIT\\\"\" | \"\\\"SYNAPSE_MEMORY\\\"\" | \"\\\"TEACHER_HINT\\\"\" | \"\\\"TEACHER_QUARANTINE\\\"\"\n"
    "string ::= \"\\\"\" ( [^\"\\\\] | \"\\\\\" . )* \"\\\"\"\n"
    "number ::= \"-\"? ( \"0\" | [1-9] [0-9]* ) ( \".\" [0-9]{1,6} )?\n"
    "ws ::= [ \\t\\n\\r]*";

namespace {

/**
 * A byte length a UTF-8 cut may end on: back off while the next byte is a
 * continuation byte (10xxxxxx). Korean is three bytes, so cutting a syllable in
 * half is the normal case here, not an edge case.
 */
std::size_t utf8_boundary(const std::string & text, std::size_t length) {
    if (length > text.size()) length = text.size();
    while (length > 0 && (static_cast<unsigned char>(text[length]) & 0xC0) == 0x80) {
        --length;
    }
    return length;
}

}  // namespace

std::string one_line(const std::string & text, std::size_t max) {
    std::string out;
    out.reserve(text.size() < max ? text.size() : max);
    bool last_space = false;
    for (const char c : text) {
        const unsigned char u = static_cast<unsigned char>(c);
        // Newlines and tabs become one space: the prompt is a flat transcript,
        // and a model that sees a line break starts a new field.
        if (c == '\n' || c == '\r' || c == '\t') {
            if (!last_space) out.push_back(' ');
            last_space = true;
            continue;
        }
        if (u < 0x20 || u == 0x7F) continue;  // other control bytes are dropped
        out.push_back(c);
        last_space = (c == ' ');
    }
    // Trim the ends so a clipped field never starts or ends with padding.
    std::size_t begin = 0;
    while (begin < out.size() && out[begin] == ' ') ++begin;
    std::size_t end = out.size();
    while (end > begin && out[end - 1] == ' ') --end;
    out = out.substr(begin, end - begin);
    if (out.size() > max) out.resize(utf8_boundary(out, max));
    return out;
}

std::string build_prompt(const std::string & prompt,
                         const std::string & prediction,
                         const std::string & reference) {
    // The instruction is deliberately tiny. The grammar enforces the shape, so
    // the words only have to say *what the fields mean*, and a 0.5B model that
    // has to re-read a long rule list runs slower and answers worse.
    std::string out;
    out.reserve(512);
    out += "Answer with one JSON object and nothing else.\n";
    out += "verdict PASS: the prediction is right. CORRECT: the correction is the right text. ";
    out += "UNCERTAIN: you do not know. REJECT: this is not a fact.\n";
    out += "reward -1.0..1.0, confidence 0.0..1.0, originTag is always TEACHER_HINT.\n";
    out += "Example: ";
    out += "{\"verdict\":\"CORRECT\",\"correction\":\"the cat is black\",\"reward\":0.3,";
    out += "\"confidence\":0.8,\"originTag\":\"TEACHER_HINT\"}\n";

    const std::string fact = one_line(prompt, kFieldMaxChars);
    const std::string predicted = one_line(prediction, kFieldMaxChars);
    const std::string known = one_line(reference, kFieldMaxChars);

    if (!fact.empty()) out += "FACT: " + fact + "\n";
    if (!predicted.empty()) out += "PREDICTION: " + predicted + "\n";
    if (!known.empty()) out += "REFERENCE: " + known + "\n";
    out += "JSON:";

    if (out.size() > kPromptMaxChars) out.resize(utf8_boundary(out, kPromptMaxChars));
    return out;
}

namespace {
const char * const kAnswerStart = "<|im_start|>assistant\n";
}  // namespace

bool thinks_first(const std::string & architecture) {
    return architecture.rfind("qwen3", 0) == 0;
}

std::string chat_turn(const std::string & text) {
    return "<|im_start|>user\n" + text + "<|im_end|>\n" + kAnswerStart;
}

std::string skip_thinking(const std::string & prompt, bool thinks) {
    const std::string start = kAnswerStart;
    if (!thinks || prompt.size() < start.size() ||
        prompt.compare(prompt.size() - start.size(), start.size(), start) != 0) {
        return prompt;
    }
    return prompt + "<think>\n\n</think>\n\n";
}

std::string extract_verdict(const std::string & raw) {
    const std::size_t start = raw.find('{');
    if (start == std::string::npos) return {};

    int depth = 0;
    bool in_string = false;
    bool escaped = false;
    for (std::size_t i = start; i < raw.size(); ++i) {
        const char c = raw[i];
        if (in_string) {
            if (escaped) {
                escaped = false;
            } else if (c == '\\') {
                escaped = true;
            } else if (c == '"') {
                in_string = false;
            }
            continue;
        }
        switch (c) {
            case '"': in_string = true; break;
            case '{': ++depth; break;
            case '}':
                --depth;
                if (depth == 0) return raw.substr(start, i - start + 1);
                break;
            default: break;
        }
    }
    // The object never closed: truncated output is a malformed answer.
    return {};
}

}  // namespace teacher
}  // namespace synapse
