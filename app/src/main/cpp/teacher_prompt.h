// Synapse — prompt and output shaping for the on-device teacher (Stage B follow-up).
//
// Pure C++17, no llama.cpp and no JNI: the same functions are compiled into the
// APK's `synapse_llama` library and into `native-tests/teacher_prompt_test.cpp`,
// so the prompt a phone sends and the prompt the gate test checks are one piece
// of code, not two that look alike.
//
// Everything here is about **shape**:
//
//   * `build_prompt` turns one queued case into a short instruction. A 0.5B model
//     has no room for a long system prompt, and the answer's shape is not its
//     job anyway — `kGrammar` below is handed to llama.cpp as a GBNF grammar, so
//     the sampler physically cannot emit a field, a literal or a decimal place
//     that the Kotlin `TeacherVerdictParser` would reject.
//   * `extract_verdict` cuts the first complete `{...}` object out of what the
//     model actually produced. With the grammar in force there should be nothing
//     around it; this exists because a model that ignored the sampler (or a
//     build without grammar support) must still be measured, not trusted: a
//     missing or truncated object becomes an empty string, which the bridge
//     records as a malformed answer instead of a verdict.
#ifndef SYNAPSE_TEACHER_PROMPT_H
#define SYNAPSE_TEACHER_PROMPT_H

#include <cstddef>
#include <string>

namespace synapse {
namespace teacher {

/** Nothing above this reaches the model: a 2K context, a small prompt. */
constexpr std::size_t kPromptMaxChars = 1800;

/** One field of the prompt is clipped here before it is inlined. */
constexpr std::size_t kFieldMaxChars = 300;

/** A generated answer longer than this is cut off (the grammar needs ~120). */
constexpr std::size_t kAnswerMaxChars = 1024;

/**
 * The GBNF handed to llama.cpp, byte-for-byte the grammar Kotlin's
 * `TeacherVerdictSchema.GBNF` names — `TeacherGrammarParityTest` compares the
 * two, because a grammar that drifts from the parser is a malformed-answer
 * machine.
 *
 * Shape only: one flat object, five fields in this order, the four verdict
 * literals, the four origin literals, a JSON string, and a decimal of at most
 * six fraction digits (exactly ppm). Range and cross-field rules cannot be
 * expressed here; `TeacherVerdictParser` re-checks them.
 */
extern const char * const kGrammar;

/** One line, no control characters, at most [max] bytes (UTF-8 safe cut). */
std::string one_line(const std::string & text, std::size_t max);

/**
 * The prompt for one case. `prediction` is what Synapse answered before the
 * teacher was asked and `reference` is what the caller knows the case is about;
 * either may be empty, and an empty line is omitted rather than shown blank.
 */
std::string build_prompt(const std::string & prompt,
                         const std::string & prediction,
                         const std::string & reference);

/**
 * The first balanced `{...}` object in `raw`, or "" when there is none.
 *
 * Braces inside JSON strings do not count, and an escaped quote does not end a
 * string. A truncated object yields "" — half an answer is not an answer.
 */
std::string extract_verdict(const std::string & raw);

/**
 * True for the model families that think before they answer unless told not to
 * (`qwen3`, `qwen35`: Bonsai 2 is one). A thought would use up the whole answer.
 */
bool thinks_first(const std::string & architecture);

/** `text` as the user's turn of a chat, followed by the start of the answer. */
std::string chat_turn(const std::string & text);

/**
 * Tells a model that thinks first to answer at once: the empty thought its own chat
 * template writes when thinking is off. Anything that does not end at the start of an
 * answer is returned as it is.
 */
std::string skip_thinking(const std::string & prompt, bool thinks);

}  // namespace teacher
}  // namespace synapse

#endif  // SYNAPSE_TEACHER_PROMPT_H
