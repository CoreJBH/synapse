// C++17 gate for the teacher's prompt and answer shaping (Stage B follow-up).
//
// Run by `tools/run_cpp_tests.sh` with plain g++/clang++/zig c++. No Android, no
// llama.cpp: `teacher_prompt.cpp` is deliberately free of both, so the exact
// function the phone calls is the one this gate exercises.
//
// What it pins:
//   ① the grammar handed to llama.cpp is exactly the grammar Kotlin's
//      `TeacherVerdictSchema.GBNF` names (the Kotlin test compares the other
//      side of the same string — a grammar that drifts from the parser turns
//      every answer into a malformed one);
//   ② the prompt carries the case and clips an oversized field without breaking
//      a UTF-8 codepoint or the 1.8 KB budget;
//   ③ the answer extractor returns exactly one object, ignores braces inside
//      strings, and returns nothing (not half an object) for a truncated answer.
#include <cstdio>
#include <cstring>
#include <string>

#include "teacher_prompt.h"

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

bool contains(const std::string & haystack, const std::string & needle) {
    return haystack.find(needle) != std::string::npos;
}

// Each grammar line exactly as it appears in the Kotlin raw string. Kept here as
// a second copy on purpose: this file is the independent check that the C++
// copy and the Kotlin copy agree, and `TeacherGrammarParityTest` reads this
// literal to compare it with the Kotlin constant.
const char * const kExpectedGrammar =
    "root ::= \"{\" ws \"\\\"verdict\\\"\" ws \":\" ws verdict ws \",\" ws \"\\\"correction\\\"\" ws \":\" ws string ws \",\" ws \"\\\"reward\\\"\" ws \":\" ws number ws \",\" ws \"\\\"confidence\\\"\" ws \":\" ws number ws \",\" ws \"\\\"originTag\\\"\" ws \":\" ws origin ws \"}\"\n"
    "verdict ::= \"\\\"PASS\\\"\" | \"\\\"CORRECT\\\"\" | \"\\\"UNCERTAIN\\\"\" | \"\\\"REJECT\\\"\"\n"
    "origin ::= \"\\\"USER_EXPLICIT\\\"\" | \"\\\"SYNAPSE_MEMORY\\\"\" | \"\\\"TEACHER_HINT\\\"\" | \"\\\"TEACHER_QUARANTINE\\\"\"\n"
    "string ::= \"\\\"\" ( [^\"\\\\] | \"\\\\\" . )* \"\\\"\"\n"
    "number ::= \"-\"? ( \"0\" | [1-9] [0-9]* ) ( \".\" [0-9]{1,6} )?\n"
    "ws ::= [ \\t\\n\\r]*";

void grammar_is_the_parser_schema() {
    std::printf("grammar\n");
    check("the grammar is not empty", std::strlen(synapse::teacher::kGrammar) > 200);
    check("the grammar equals the parser's schema, byte for byte",
          std::string(synapse::teacher::kGrammar) == std::string(kExpectedGrammar));
    check("root symbol is `root`", contains(synapse::teacher::kGrammar, "root ::="));
    check("all five fields are in the grammar",
          contains(synapse::teacher::kGrammar, "verdict") &&
              contains(synapse::teacher::kGrammar, "correction") &&
              contains(synapse::teacher::kGrammar, "reward") &&
              contains(synapse::teacher::kGrammar, "confidence") &&
              contains(synapse::teacher::kGrammar, "originTag"));
    check("the four verdicts are the only literals",
          contains(synapse::teacher::kGrammar, "PASS") &&
              contains(synapse::teacher::kGrammar, "CORRECT") &&
              contains(synapse::teacher::kGrammar, "UNCERTAIN") &&
              contains(synapse::teacher::kGrammar, "REJECT"));
    check("ppm is the most a decimal may carry", contains(synapse::teacher::kGrammar, "{1,6}"));
}

void prompt_shape() {
    std::printf("prompt\n");
    const std::string prompt = synapse::teacher::build_prompt(
        "내 강아지 이름은 콩이야", "강아지 이름은 보리야", "강아지 이름은 콩이야");
    check("the fact is present", contains(prompt, "FACT: 내 강아지 이름은 콩이야"));
    check("the prediction is present", contains(prompt, "PREDICTION: 강아지 이름은 보리야"));
    check("the reference is present", contains(prompt, "REFERENCE: 강아지 이름은 콩이야"));
    check("it ends with the JSON cue", prompt.size() > 5 && prompt.rfind("JSON:") == prompt.size() - 5);
    check("it stays inside the 1.8 KB prompt budget",
          prompt.size() <= synapse::teacher::kPromptMaxChars);

    const std::string bare = synapse::teacher::build_prompt("무엇을 기억해?", "", "");
    check("an empty prediction line is omitted", !contains(bare, "PREDICTION:"));
    check("an empty reference line is omitted", !contains(bare, "REFERENCE:"));
    check("a bare case still names the fact", contains(bare, "FACT: 무엇을 기억해?"));

    const std::string longField(4000, 'a');
    const std::string clipped = synapse::teacher::build_prompt(longField, "", "");
    check("an oversized field is clipped", clipped.size() <= synapse::teacher::kPromptMaxChars);
    check("the clipped field is capped at 300 bytes",
          contains(clipped, "FACT: " + longField.substr(0, synapse::teacher::kFieldMaxChars)));

    std::string korean;
    for (int i = 0; i < 400; ++i) korean += "가";  // 1200 bytes, 400 codepoints
    std::string expectedKorean;
    for (int i = 0; i < 100; ++i) expectedKorean += "가";  // 300 bytes exactly
    const std::string clippedKorean = synapse::teacher::build_prompt(korean, "", "");
    check("a clipped Korean field ends on a codepoint boundary",
          contains(clippedKorean, "FACT: " + expectedKorean + "\n") &&
              !contains(clippedKorean, "\xEF\xBF\xBD"));

    const std::string multiline = synapse::teacher::build_prompt("줄\n바꿈\t탭", "", "");
    check("newlines and tabs become one line", !contains(multiline, "줄\n바꿈"));
    check("the field is still readable", contains(multiline, "FACT: 줄 바꿈 탭"));
}

void answer_extraction() {
    std::printf("answer\n");
    const std::string clean =
        "{\"verdict\":\"PASS\",\"correction\":\"\",\"reward\":0.1,\"confidence\":0.8,\"originTag\":\"TEACHER_HINT\"}";
    check("a clean object comes back unchanged", synapse::teacher::extract_verdict(clean) == clean);

    const std::string chatty = "Sure! " + clean + "\nLet me know if you need more.";
    check("leading chatter is dropped", synapse::teacher::extract_verdict(chatty) == clean);

    const std::string trailing = clean + "{}";
    check("a second object is ignored", synapse::teacher::extract_verdict(trailing) == clean);

    const std::string bracesInString =
        "{\"verdict\":\"CORRECT\",\"correction\":\"a } b { c\",\"reward\":0.2,\"confidence\":0.7,"
        "\"originTag\":\"TEACHER_HINT\"}";
    check("braces inside a string do not end the object",
          synapse::teacher::extract_verdict(bracesInString) == bracesInString);

    const std::string escapedQuote =
        "{\"verdict\":\"CORRECT\",\"correction\":\"say \\\"hi\\\"\",\"reward\":0.2,"
        "\"confidence\":0.7,\"originTag\":\"TEACHER_HINT\"}";
    check("an escaped quote does not end the string",
          synapse::teacher::extract_verdict(escapedQuote) == escapedQuote);

    check("a truncated object is not an answer",
          synapse::teacher::extract_verdict("{\"verdict\":\"PASS\",\"correction\":\"") == "");
    check("plain text is not an answer", synapse::teacher::extract_verdict("I do not know.") == "");
    check("an empty answer is not an answer", synapse::teacher::extract_verdict("") == "");
    check("a bare empty object is returned as-is (the parser refuses it)",
          synapse::teacher::extract_verdict("{}") == "{}");

    // v0.6.6 — the judge stops the moment the first complete object closes; the
    // predicate it checks after every token is this one. Empty until the closing
    // brace arrives, then the whole object, then stable whatever follows.
    std::string streamed;
    bool closed_early = false;
    for (std::size_t i = 0; i < clean.size(); ++i) {
        streamed.push_back(clean[i]);
        if (i + 1 < clean.size() && !synapse::teacher::extract_verdict(streamed).empty()) {
            closed_early = true;
        }
    }
    check("an object is not complete before its closing brace", !closed_early);
    check("an object is complete the moment its closing brace arrives",
          synapse::teacher::extract_verdict(streamed) == clean);
    check("a closed object stays complete with tokens still to come",
          synapse::teacher::extract_verdict(clean + "\n{}") == clean);
}

void answers_without_thinking() {
    using namespace synapse::teacher;
    check("the families that think first", thinks_first("qwen35") && thinks_first("qwen3"));
    check("and the ones that do not", !thinks_first("qwen2") && !thinks_first("llama") && !thinks_first(""));
    const std::string turn = chat_turn("안녕");
    check("a chat turn carries the text and opens the answer",
          turn == "<|im_start|>user\n안녕<|im_end|>\n<|im_start|>assistant\n");
    check("a thinking model gets its empty thought", skip_thinking(turn, true) == turn + "<think>\n\n</think>\n\n");
    check("another model gets the turn as it is", skip_thinking(turn, false) == turn);
    check("a prompt that is not a chat is left alone", skip_thinking("plain", true) == "plain");
    const std::string once = skip_thinking(turn, true);
    check("never twice", skip_thinking(once, true) == once);
}

}  // namespace

int main(int argc, char ** argv) {
    const bool verbose = argc > 1 && std::strcmp(argv[1], "-v") == 0;
    (void) verbose;
    std::printf("teacher prompt gate\n");
    grammar_is_the_parser_schema();
    prompt_shape();
    answer_extraction();
    answers_without_thinking();
    std::printf("\n");
    if (g_failures == 0) {
        std::printf("teacher prompt gate PASSED\n");
        return 0;
    }
    std::printf("teacher prompt gate FAILED: %d check(s)\n", g_failures);
    return 1;
}
