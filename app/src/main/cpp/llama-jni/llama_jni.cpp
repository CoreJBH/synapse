// JNI bridge from Synapse's Kotlin teacher to llama.cpp.
//
// This is Coradian's engine (llama.cpp v1.1.1, CPU only, one shared library,
// ggml linked statically) with the agent's streaming chat loop replaced by the
// one call Synapse needs: **judge one case and come back with one verdict.**
// The policy lives in Kotlin (`LlamaTeacher`): which model, which threads, when
// to load and unload, what to do with the answer. This file does five things:
//
//   1. read a GGUF header, so a 400 MB file is rejected before it is loaded;
//   2. load a model / free it (CPU only, mmap, no GPU device ever registered);
//   3. build the teacher prompt (`teacher_prompt.cpp`, shared with the C++ gate);
//   4. run one generation **under the GBNF grammar**, so the sampler can only
//      emit the five-field object the Kotlin parser accepts;
//   5. report what the answer cost — tokens, mean token log-probability and
//      elapsed milliseconds — into a `float[]` the caller reads. That is the
//      calibration and latency telemetry; no text is logged here.
//
// Nothing below may throw across the JNI boundary: a C++ exception leaving a
// JNI method reaches std::terminate() and the app dies with SIGABRT before
// Kotlin can report anything. Every path out of every function is inside a
// catch, and a failure is 0 / "" with the reason kept for `nativeLastError()`.

#include <jni.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

#include <unistd.h>

#include "llama.h"
#include "teacher_logprob.h"
#include "teacher_prompt.h"
#include "utf8.h"

namespace {

using synapse::teacher::build_prompt;
using synapse::teacher::chat_turn;
using synapse::teacher::extract_verdict;
using synapse::teacher::kAnswerMaxChars;
using synapse::teacher::kGrammar;
using synapse::teacher::skip_thinking;
using synapse::teacher::thinks_first;

std::string to_string(JNIEnv * env, jstring value) {
    if (value == nullptr) return {};
    const jsize length = env->GetStringLength(value);
    if (length <= 0) return {};
    const jchar * units = env->GetStringChars(value, nullptr);
    if (units == nullptr) return {};
    std::string out = synapse::utf8::from_utf16(
        reinterpret_cast<const char16_t *>(units), static_cast<size_t>(length));
    env->ReleaseStringChars(value, units);
    return out;
}

jstring to_jstring(JNIEnv * env, const std::string & text) {
    const std::u16string units = synapse::utf8::to_utf16(text);
    if (units.empty()) {
        static const char16_t none = 0;
        return env->NewString(reinterpret_cast<const jchar *>(&none), 0);
    }
    return env->NewString(reinterpret_cast<const jchar *>(units.data()),
                          static_cast<jsize>(units.size()));
}

// ---------------------------------------------------------------- diagnostics

std::mutex g_problem_mutex;
std::string g_last_problem;

void note_problem(const std::string & text) {
    std::lock_guard<std::mutex> lock(g_problem_mutex);
    g_last_problem = text.size() > 400 ? text.substr(0, 400) : text;
}

void clear_problem() {
    std::lock_guard<std::mutex> lock(g_problem_mutex);
    g_last_problem.clear();
}

std::string take_problem() {
    std::lock_guard<std::mutex> lock(g_problem_mutex);
    return g_last_problem;
}

/** ggml's log callback: keep the last warning/error line, print nothing. */
void log_callback(ggml_log_level level, const char * text, void *) {
    if (text == nullptr) return;
    if (level != GGML_LOG_LEVEL_ERROR && level != GGML_LOG_LEVEL_WARN) return;
    std::string line(text);
    while (!line.empty() && (line.back() == '\n' || line.back() == '\r' || line.back() == ' ')) {
        line.pop_back();
    }
    if (line.empty()) return;
    note_problem(line);
}

void install_log_callback() { llama_log_set(log_callback, nullptr); }

/** Frees whatever a failed load allocated; never throws (it runs in a catch). */
void free_partial(llama_context * ctx, llama_model * model) {
    try {
        if (ctx != nullptr) llama_free(ctx);
    } catch (...) {
    }
    try {
        if (model != nullptr) llama_model_free(model);
    } catch (...) {
    }
}

// --------------------------------------------------------------- GGUF header
//
// Enough of the format to answer two questions without loading a gigabyte: is
// this a GGUF at all (the four magic bytes) and which architecture does it
// declare (`general.architecture`). A download that saved an HTML error page
// fails the first; an architecture this engine cannot load passes the first and
// is named by the second.
constexpr size_t HEADER_WINDOW = 1u << 18;  // 256 KiB

class HeaderReader {
public:
    HeaderReader(const uint8_t * data, size_t size) : data_(data), size_(size) {}

    bool u32(uint32_t & out) {
        if (pos_ + 4 > size_) return false;
        std::memcpy(&out, data_ + pos_, 4);
        pos_ += 4;
        return true;
    }

    bool u64(uint64_t & out) {
        if (pos_ + 8 > size_) return false;
        std::memcpy(&out, data_ + pos_, 8);
        pos_ += 8;
        return true;
    }

    bool str(std::string & out) {
        uint64_t len = 0;
        if (!u64(len)) return false;
        if (len > size_ || pos_ + len > size_) return false;
        out.assign(reinterpret_cast<const char *>(data_ + pos_), static_cast<size_t>(len));
        pos_ += static_cast<size_t>(len);
        return true;
    }

    bool skip(uint32_t type) {
        uint64_t len = 0;
        uint32_t inner = 0;
        switch (type) {
            case 0: case 1: case 7: return advance(1);
            case 2: case 3: return advance(2);
            case 4: case 5: case 6: return advance(4);
            case 10: case 11: case 12: return advance(8);
            case 8: {
                std::string ignored;
                return str(ignored);
            }
            case 9: {
                if (!u32(inner)) return false;
                if (!u64(len)) return false;
                for (uint64_t i = 0; i < len; ++i) if (!skip(inner)) return false;
                return true;
            }
            default: return false;
        }
    }

    bool magic() {
        if (size_ < 4) return false;
        return std::memcmp(data_, "GGUF", 4) == 0;
    }

    bool version(uint32_t & out) {
        pos_ = 4;
        return u32(out);
    }

private:
    bool advance(size_t count) {
        if (pos_ + count > size_) return false;
        pos_ += count;
        return true;
    }

    const uint8_t * data_;
    size_t size_;
    size_t pos_ = 0;
};

struct Header {
    bool gguf = false;
    std::string architecture;
    std::string error;
};

Header read_header(const std::string & path) {
    Header header;
    FILE * file = std::fopen(path.c_str(), "rb");
    if (file == nullptr) {
        header.error = "FILE_MISSING";
        return header;
    }
    std::vector<uint8_t> window(HEADER_WINDOW);
    const size_t read = std::fread(window.data(), 1, window.size(), file);
    std::fclose(file);
    if (read < 8) {
        header.error = "FILE_EMPTY";
        return header;
    }
    HeaderReader reader(window.data(), read);
    if (!reader.magic()) {
        header.error = "NOT_GGUF";
        return header;
    }
    header.gguf = true;
    uint32_t version = 0;
    if (!reader.version(version) || version < 2 || version > 3) {
        header.error = "UNSUPPORTED_VERSION";
        return header;
    }
    uint64_t tensor_count = 0;
    uint64_t kv_count = 0;
    if (!reader.u64(tensor_count) || !reader.u64(kv_count)) {
        header.error = "TRUNCATED";
        return header;
    }
    for (uint64_t i = 0; i < kv_count; ++i) {
        std::string key;
        if (!reader.str(key)) {
            header.error = "TRUNCATED";
            return header;
        }
        uint32_t type = 0;
        if (!reader.u32(type)) {
            header.error = "TRUNCATED";
            return header;
        }
        if (key == "general.architecture" && type == 8) {
            std::string arch;
            if (reader.str(arch)) header.architecture = arch;
            return header;
        }
        if (!reader.skip(type)) {
            header.error = "TRUNCATED";
            return header;
        }
    }
    return header;
}

// ------------------------------------------------------------------- session

struct Session {
    llama_model * model = nullptr;
    llama_context * ctx = nullptr;
    const llama_vocab * vocab = nullptr;
    std::atomic<bool> busy{false};
    int32_t n_ctx = 0;
    /** The model writes a thought first unless its answer is opened for it. */
    bool thinks = false;
    /** Last generation's mean token log-probability; NaN when nothing was generated. */
    float last_mean_logprob = std::nanf("");
    float last_tokens = 0.f;
    float last_ms = 0.f;
};

Session * as_session(jlong handle) {
    return reinterpret_cast<Session *>(static_cast<intptr_t>(handle));
}

bool tokenize(const llama_vocab * vocab, const std::string & text, std::vector<llama_token> & out) {
    int32_t needed = llama_tokenize(vocab, text.c_str(), static_cast<int32_t>(text.size()),
                                    nullptr, 0, true, true);
    if (needed == INT32_MIN) return false;
    if (needed < 0) needed = -needed;
    if (needed <= 0) return true;
    out.resize(static_cast<size_t>(needed) + 8);
    const int32_t written = llama_tokenize(vocab, text.c_str(), static_cast<int32_t>(text.size()),
                                           out.data(), static_cast<int32_t>(out.size()), true, true);
    if (written < 0) return false;
    out.resize(static_cast<size_t>(written));
    return true;
}

const char * piece_of(const llama_vocab * vocab, llama_token token, std::string & scratch) {
    scratch.resize(64);
    int32_t written = llama_token_to_piece(vocab, token, scratch.data(),
                                           static_cast<int32_t>(scratch.size()), 0, false);
    if (written < 0) {
        scratch.resize(static_cast<size_t>(-written) + 8);
        written = llama_token_to_piece(vocab, token, scratch.data(),
                                       static_cast<int32_t>(scratch.size()), 0, false);
        if (written < 0) {
            scratch.clear();
            return nullptr;
        }
    }
    scratch.resize(static_cast<size_t>(written));
    return scratch.data();
}

}  // namespace

namespace {

int32_t vocab_size_of(const llama_vocab * vocab) {
    return static_cast<int32_t>(llama_vocab_n_tokens(vocab));
}

/**
 * How many bytes of `text` end on a codepoint boundary.
 *
 * A piece can end mid-codepoint (Korean is three bytes, and llama.cpp splits on
 * tokens, not characters); those bytes wait in `pending` for the next piece
 * instead of being emitted as a replacement character.
 */
size_t complete_utf8_prefix(const std::string & text) {
    size_t cut = 0;
    size_t i = 0;
    while (i < text.size()) {
        const unsigned char c = static_cast<unsigned char>(text[i]);
        size_t need = 1;
        if ((c & 0x80) == 0x00) need = 1;
        else if ((c & 0xE0) == 0xC0) need = 2;
        else if ((c & 0xF0) == 0xE0) need = 3;
        else if ((c & 0xF8) == 0xF0) need = 4;
        else { i += 1; cut = i; continue; }  // an invalid lead byte is passed through
        if (i + need > text.size()) break;   // incomplete tail: keep it pending
        i += need;
        cut = i;
    }
    return cut;
}

}  // namespace

extern "C" {

JNIEXPORT void JNICALL
Java_com_corejbh_synapse_teacher_NativeLlama_nativeBackendInit(JNIEnv *, jobject) {
    install_log_callback();
    llama_backend_init();
}

JNIEXPORT jstring JNICALL
Java_com_corejbh_synapse_teacher_NativeLlama_nativeLastError(JNIEnv * env, jobject) {
    return to_jstring(env, take_problem());
}

/**
 * The GGUF's declared architecture (`qwen2`, `qwen3`, `llama`, …), or a short
 * reason (`FILE_MISSING`, `NOT_GGUF`, `UNSUPPORTED_VERSION`) when it is not a
 * usable GGUF. Kotlin shows this next to the engine state.
 */
JNIEXPORT jstring JNICALL
Java_com_corejbh_synapse_teacher_NativeLlama_nativeInspectModel(JNIEnv * env, jobject, jstring path) {
    const std::string model_path = to_string(env, path);
    if (model_path.empty()) return to_jstring(env, "FILE_MISSING");
    const Header header = read_header(model_path);
    if (!header.gguf) return to_jstring(env, header.error);
    if (header.architecture.empty()) return to_jstring(env, header.error.empty() ? "GGUF" : header.error);
    return to_jstring(env, header.architecture);
}

JNIEXPORT jlong JNICALL
Java_com_corejbh_synapse_teacher_NativeLlama_nativeLoad(JNIEnv * env, jobject, jstring path,
                                                       jint n_ctx, jint n_threads, jint n_batch) {
    const std::string model_path = to_string(env, path);
    if (model_path.empty()) return 0;

    llama_model * model = nullptr;
    llama_context * ctx = nullptr;
    try {
        install_log_callback();
        llama_backend_init();
        clear_problem();

        llama_model_params mparams = llama_model_default_params();
        // No weights leave the CPU, and an explicit empty device list keeps the
        // engine from choosing an accelerator for itself.
        static ggml_backend_dev_t cpu_only_devices[] = { nullptr };
        mparams.devices = cpu_only_devices;
        mparams.n_gpu_layers = 0;
        mparams.load_mode = LLAMA_LOAD_MODE_MMAP;
        mparams.check_tensors = false;

        model = llama_model_load_from_file(model_path.c_str(), mparams);
        if (model == nullptr) {
            if (take_problem().empty()) note_problem("MODEL_LOAD_FAILED");
            return 0;
        }

        llama_context_params cparams = llama_context_default_params();
        cparams.n_ctx = static_cast<uint32_t>(n_ctx > 0 ? n_ctx : 2048);
        cparams.n_batch = static_cast<uint32_t>(n_batch > 0 ? n_batch : 256);
        cparams.n_ubatch = static_cast<uint32_t>(n_batch > 0 ? n_batch : 256);
        cparams.n_threads = n_threads > 0 ? n_threads : 4;
        cparams.n_threads_batch = n_threads > 0 ? n_threads : 4;
        cparams.embeddings = false;
        cparams.offload_kqv = false;
        cparams.flash_attn_type = LLAMA_FLASH_ATTN_TYPE_DISABLED;
        cparams.no_perf = true;

        ctx = llama_init_from_model(model, cparams);
        if (ctx == nullptr) {
            note_problem("CONTEXT_INIT_FAILED");
            llama_model_free(model);
            return 0;
        }

        auto * session = new Session();
        session->model = model;
        session->ctx = ctx;
        session->vocab = llama_model_get_vocab(model);
        session->n_ctx = static_cast<int32_t>(llama_n_ctx(ctx));
        session->thinks = thinks_first(read_header(model_path).architecture);
        return static_cast<jlong>(reinterpret_cast<intptr_t>(session));
    } catch (const std::exception & e) {
        note_problem(std::string("native load failed: ") + e.what());
        free_partial(ctx, model);
        return 0;
    } catch (...) {
        note_problem("native load failed: unknown native error");
        free_partial(ctx, model);
        return 0;
    }
}

JNIEXPORT void JNICALL
Java_com_corejbh_synapse_teacher_NativeLlama_nativeFree(JNIEnv *, jobject, jlong handle) {
    Session * session = as_session(handle);
    if (session == nullptr) return;
    // A judge running on another thread owns the context; wait for it to end.
    for (int i = 0; i < 400 && session->busy.load(); ++i) {
        usleep(5000);
    }
    try {
        if (session->ctx != nullptr) llama_free(session->ctx);
        if (session->model != nullptr) llama_model_free(session->model);
    } catch (const std::exception & e) {
        note_problem(std::string("native free failed: ") + e.what());
    } catch (...) {
        note_problem("native free failed: unknown native error");
    }
    delete session;
}

/**
 * One judging turn.
 *
 * `prompt`, `prediction` and `reference` are the case; `grammar` is the GBNF
 * (empty means unconstrained, which the caller never does in production but a
 * test build can). The answer goes back as text — **the first complete JSON
 * object only**, so trailing chatter cannot reach the parser as if it were part
 * of the verdict.
 *
 * `stats` is `[generatedTokens, meanContentLogprob, elapsedMs, meanStructuralLogprob,
 * contentTokens]`, written before returning.
 *
 * `meanContentLogprob` is the mean log-probability of the tokens that carried the
 * `correction` value only (v0.6.4): the grammar forces the rest of the object, so
 * averaging those tokens in would measure the schema, not the answer. Each
 * token's number is taken over the candidates the sampler kept after the grammar
 * mask and its truncation, not over the raw vocabulary. NaN means "nothing was
 * measured", which the Kotlin side reads as "no calibration signal" rather than
 * as confidence 0.
 */
JNIEXPORT jstring JNICALL
Java_com_corejbh_synapse_teacher_NativeLlama_nativeJudge(JNIEnv * env, jobject, jlong handle,
                                                        jstring prompt, jstring prediction,
                                                        jstring reference, jint max_tokens,
                                                        jfloat temperature, jfloat top_p,
                                                        jstring grammar, jfloatArray stats) {
    auto write_stats = [&](float tokens, float content_logprob, float ms, float structural_logprob,
                           float content_tokens) {
        if (stats == nullptr) return;
        if (env->GetArrayLength(stats) < 5) return;
        jfloat values[5] = { tokens, content_logprob, ms, structural_logprob, content_tokens };
        env->SetFloatArrayRegion(stats, 0, 5, values);
    };

    write_stats(0.f, std::nanf(""), std::nanf(""), std::nanf(""), 0.f);

    Session * session = as_session(handle);
    if (session == nullptr) return to_jstring(env, "");

    bool expected = false;
    if (!session->busy.compare_exchange_strong(expected, true)) {
        note_problem("ENGINE_BUSY");
        return to_jstring(env, "");
    }
    struct BusyGuard {
        Session * session;
        ~BusyGuard() { session->busy.store(false); }
    } busy_guard{session};

    std::string output;
    try {
        const std::string text = skip_thinking(
            chat_turn(build_prompt(to_string(env, prompt), to_string(env, prediction),
                                   to_string(env, reference))),
            session->thinks);
        const std::string grammar_text = to_string(env, grammar);
        const int max_new = max_tokens > 0 ? max_tokens : 96;

        const auto started = std::chrono::steady_clock::now();
        auto elapsed_ms = [&]() {
            return static_cast<float>(std::chrono::duration_cast<std::chrono::microseconds>(
                                          std::chrono::steady_clock::now() - started)
                                          .count()) / 1000.f;
        };

        std::vector<llama_token> tokens;
        if (!tokenize(session->vocab, text, tokens)) {
            note_problem("TOKENIZE_FAILED");
            return to_jstring(env, "");
        }

        const int32_t room = session->n_ctx - 8;
        if (static_cast<int32_t>(tokens.size()) >= room) {
            note_problem("PROMPT_TOO_LONG");
            write_stats(0.f, std::nanf(""), elapsed_ms(), std::nanf(""), 0.f);
            return to_jstring(env, "");
        }

        llama_synchronize(session->ctx);
        llama_memory_clear(llama_get_memory(session->ctx), true);

        const int32_t n_batch = static_cast<int32_t>(llama_n_batch(session->ctx));
        for (size_t offset = 0; offset < tokens.size();) {
            const int32_t chunk = static_cast<int32_t>(
                std::min<size_t>(static_cast<size_t>(n_batch), tokens.size() - offset));
            llama_batch batch = llama_batch_get_one(tokens.data() + offset, chunk);
            if (llama_decode(session->ctx, batch) != 0) {
                note_problem("DECODE_FAILED");
                write_stats(0.f, std::nanf(""), elapsed_ms(), std::nanf(""), 0.f);
                return to_jstring(env, "");
            }
            offset += static_cast<size_t>(chunk);
        }

        llama_sampler_chain_params sparams = llama_sampler_chain_default_params();
        sparams.no_perf = true;
        llama_sampler * chain = llama_sampler_chain_init(sparams);
        llama_sampler * grammar = nullptr;
        struct SamplerGuard {
            llama_sampler * chain;
            llama_sampler * grammar;
            ~SamplerGuard() {
                if (chain != nullptr) llama_sampler_free(chain);
                if (grammar != nullptr) llama_sampler_free(grammar);
            }
        } sampler_guard{chain, nullptr};
        if (chain == nullptr) {
            note_problem("SAMPLER_INIT_FAILED");
            return to_jstring(env, "");
        }

        // v0.6.6 — the grammar sampler is applied on its own, before the rest of
        // the chain, and the tokens it masks (-infinity) are compacted out before
        // penalties / top_k / top_p see the array. The allowed set and the
        // post-mask distribution `masked_logprob` measures are the same ones
        // v0.6.4 defined; the difference is that the chain no longer walks
        // ~151k forbidden entries on every token (Qwen 0.5B's vocabulary is
        // 151,936 tokens) while the grammar is in one of its structured states
        // (keys, literals, punctuation), where only a handful of tokens are
        // actually allowed. A grammar that fails to parse is reported rather than
        // ignored — an unconstrained teacher would silently produce malformed
        // answers.
        if (!grammar_text.empty()) {
            grammar = llama_sampler_init_grammar(session->vocab,
                                                 grammar_text.c_str(), "root");
            if (grammar == nullptr) {
                note_problem("GRAMMAR_INVALID");
                return to_jstring(env, "");
            }
            sampler_guard.grammar = grammar;
        }
        llama_sampler_chain_add(chain, llama_sampler_init_penalties(
            llama_vocab_n_tokens(session->vocab), 64, 1.05f, 0.0f, 0.0f));
        llama_sampler_chain_add(chain, llama_sampler_init_top_k(40));
        llama_sampler_chain_add(chain, llama_sampler_init_top_p(top_p > 0.f ? top_p : 0.95f, 1));
        llama_sampler_chain_add(chain, llama_sampler_init_temp(temperature > 0.f ? temperature : 0.3f));
        llama_sampler_chain_add(chain, llama_sampler_init_dist(LLAMA_DEFAULT_SEED));

        std::string scratch;
        std::string pending;  // a split UTF-8 codepoint waits here for its rest
        int32_t generated_count = 0;

        // v0.6.4 — the measurement, not just the answer.
        //
        // `candidates` is filled with this position's logits on every token and
        // handed to the same sampler chain the choice goes through, so the mask
        // the grammar applies (a forbidden token comes back -infinity), the
        // top-k/top-p truncation and the temperature are all in it. The token is
        // then read out of that array, exactly as `llama_sampler_sample` does,
        // which is what makes `masked_logprob` the probability of the answer
        // *given what the model was allowed to say* — the old code took it over
        // the raw vocabulary, where ~151k forbidden tokens held almost all of the
        // mass.
        //
        // v0.6.6: both vectors live outside the loop and are reused on every
        // token — `candidates` is allocated once at `n_vocab` (the sampler chain
        // reorders it in place through `cur_p`, so the loop refills the id and
        // logit for each entry) and `kept_logits` is reserved before the first
        // token, so a token costs one fill + one copy of the kept (≤ top-k)
        // candidates and zero heap allocation.
        const int32_t n_vocab = vocab_size_of(session->vocab);
        std::vector<llama_token_data> candidates(static_cast<size_t>(n_vocab));
        std::vector<float> kept_logits;
        kept_logits.reserve(64);
        synapse::teacher::VerdictStreamClassifier classifier;
        synapse::teacher::LogprobTally tally;

        for (int32_t generated = 0; generated < max_new; ++generated) {
            const float * logits = llama_get_logits_ith(session->ctx, -1);
            if (logits == nullptr) {
                note_problem("LOGITS_MISSING");
                break;
            }
            for (int32_t i = 0; i < n_vocab; ++i) {
                candidates[static_cast<size_t>(i)] = llama_token_data{i, logits[i], 0.0f};
            }
            llama_token_data_array cur_p = {
                /* .data     = */ candidates.data(),
                /* .size     = */ candidates.size(),
                /* .selected = */ -1,
                /* .sorted   = */ false,
            };
            if (grammar != nullptr) {
                llama_sampler_apply(grammar, &cur_p);
                // Drop the -infinity entries the grammar just masked, in place.
                size_t allowed = 0;
                for (size_t i = 0; i < cur_p.size; ++i) {
                    if (std::isfinite(cur_p.data[i].logit)) {
                        cur_p.data[allowed++] = cur_p.data[i];
                    }
                }
                cur_p.size = allowed;
                cur_p.selected = -1;
                cur_p.sorted = false;
            }
            if (cur_p.size == 0) {
                note_problem("GRAMMAR_ALLOWED_NOTHING");
                break;
            }
            llama_sampler_apply(chain, &cur_p);
            if (cur_p.selected < 0 || static_cast<size_t>(cur_p.selected) >= cur_p.size) {
                note_problem("SAMPLER_SELECTED_NOTHING");
                break;
            }
            llama_token id = cur_p.data[cur_p.selected].id;
            kept_logits.resize(cur_p.size);
            for (size_t i = 0; i < cur_p.size; ++i) kept_logits[i] = cur_p.data[i].logit;
            const float lp = synapse::teacher::masked_logprob(
                kept_logits.data(), kept_logits.size(), static_cast<size_t>(cur_p.selected));

            llama_sampler_accept(chain, id);
            if (grammar != nullptr) llama_sampler_accept(grammar, id);
            if (llama_vocab_is_eog(session->vocab, id)) break;
            ++generated_count;

            const char * piece = piece_of(session->vocab, id, scratch);
            if (piece == nullptr) break;

            // The role is decided from the token's own bytes: what the grammar
            // forced is structure, what the `correction` value says is content.
            tally.add(lp, classifier.observe(piece, scratch.size()));

            pending.append(piece, scratch.size());
            // Emit only whole codepoints: a three-byte Korean syllable split over
            // two tokens must not become a replacement character.
            const size_t usable = complete_utf8_prefix(pending);
            output.append(pending, 0, usable);
            pending.erase(0, usable);
            if (output.size() > kAnswerMaxChars) break;
            // v0.6.6 — stop the moment the first complete JSON object closes.
            // The five-field verdict is one flat object: once its closing `}`
            // has been emitted the answer is whole, and every further token is
            // wasted decode time (the 96,138 ms judge in
            // `[device-20261219-0220]`). `extract_verdict` is the same predicate
            // the return below uses, so "stopped here" and "returned this"
            // cannot disagree; a `}` inside the correction string does not count.
            if (!extract_verdict(output).empty()) break;

            llama_batch batch = llama_batch_get_one(&id, 1);
            if (llama_decode(session->ctx, batch) != 0) {
                note_problem("DECODE_FAILED_AFTER_TOKEN");
                break;
            }
        }

        const float ms = elapsed_ms();
        session->last_tokens = static_cast<float>(generated_count);
        session->last_mean_logprob = tally.content_mean();
        session->last_ms = ms;
        write_stats(
            static_cast<float>(generated_count),
            tally.content_mean(),
            ms,
            tally.structural_mean(),
            static_cast<float>(tally.content_tokens()));

        return to_jstring(env, extract_verdict(output));
    } catch (const std::exception & e) {
        note_problem(std::string("native judge failed: ") + e.what());
        return to_jstring(env, "");
    } catch (...) {
        note_problem("native judge failed: unknown native error");
        return to_jstring(env, "");
    }
}

/**
 * v0.6.8 — one short natural-language reply, as auxiliary generation for Chat.
 *
 * The prompt is built by the Kotlin side (`ChatReplyPrompt`, chatml-shaped for
 * Qwen) so this function only does what llama.cpp has to do: tokenize, prefill,
 * sample, and stop. `grammar` is a GBNF, or empty for free text. It is **non-blocking by construction**:
 *
 *   - `session->busy` is a compare-and-swap; a judge already running returns
 *     "" at once (`ENGINE_BUSY`) instead of waiting for tens of seconds;
 *   - `timeout_ms` is checked before the prefill, after it, and before every
 *     token; a reply that would run long returns "" (`REPLY_TIMEOUT`) so the
 *     Kotlin side falls back to its recall-based reply immediately;
 *   - max_tokens bounds the decode and `kReplyMaxChars` bounds the text.
 *
 * `stats` receives `[generatedTokens, NaN, elapsedMs, NaN, 0]` — a reply is not
 * a calibrated verdict, so no token log-probability is reported.
 */
JNIEXPORT jstring JNICALL
Java_com_corejbh_synapse_teacher_NativeLlama_nativeReply(JNIEnv * env, jobject, jlong handle,
                                                       jstring prompt, jint max_tokens,
                                                       jfloat temperature, jfloat top_p,
                                                       jint timeout_ms, jstring grammar,
                                                       jfloatArray stats) {
    auto write_stats = [&](float tokens, float ms) {
        if (stats == nullptr) return;
        if (env->GetArrayLength(stats) < 5) return;
        jfloat values[5] = { tokens, std::nanf(""), ms, std::nanf(""), 0.f };
        env->SetFloatArrayRegion(stats, 0, 5, values);
    };
    write_stats(0.f, std::nanf(""));

    Session * session = as_session(handle);
    if (session == nullptr) return to_jstring(env, "");

    bool expected = false;
    if (!session->busy.compare_exchange_strong(expected, true)) {
        note_problem("ENGINE_BUSY");
        return to_jstring(env, "");
    }
    struct BusyGuard {
        Session * session;
        ~BusyGuard() { session->busy.store(false); }
    } busy_guard{session};

    try {
        const std::string text = skip_thinking(to_string(env, prompt), session->thinks);
        if (text.empty()) return to_jstring(env, "");
        const std::string grammar_text = to_string(env, grammar);
        const int max_new = max_tokens > 0 ? max_tokens : 48;
        const int64_t budget_ms = timeout_ms > 0 ? timeout_ms : 1200;
        constexpr std::size_t kReplyMaxChars = 512;

        const auto started = std::chrono::steady_clock::now();
        auto elapsed_ms = [&]() {
            return static_cast<float>(std::chrono::duration_cast<std::chrono::microseconds>(
                                          std::chrono::steady_clock::now() - started)
                                          .count()) / 1000.f;
        };

        std::vector<llama_token> tokens;
        if (!tokenize(session->vocab, text, tokens)) {
            note_problem("TOKENIZE_FAILED");
            return to_jstring(env, "");
        }
        const int32_t room = session->n_ctx - 8;
        if (static_cast<int32_t>(tokens.size()) >= room) {
            note_problem("PROMPT_TOO_LONG");
            write_stats(0.f, elapsed_ms());
            return to_jstring(env, "");
        }

        llama_synchronize(session->ctx);
        llama_memory_clear(llama_get_memory(session->ctx), true);

        const int32_t n_batch = static_cast<int32_t>(llama_n_batch(session->ctx));
        for (size_t offset = 0; offset < tokens.size();) {
            if (elapsed_ms() > static_cast<float>(budget_ms)) {
                note_problem("REPLY_TIMEOUT");
                write_stats(0.f, elapsed_ms());
                return to_jstring(env, "");
            }
            const int32_t chunk = static_cast<int32_t>(
                std::min<size_t>(static_cast<size_t>(n_batch), tokens.size() - offset));
            llama_batch batch = llama_batch_get_one(tokens.data() + offset, chunk);
            if (llama_decode(session->ctx, batch) != 0) {
                note_problem("DECODE_FAILED");
                write_stats(0.f, elapsed_ms());
                return to_jstring(env, "");
            }
            offset += static_cast<size_t>(chunk);
        }

        llama_sampler_chain_params sparams = llama_sampler_chain_default_params();
        sparams.no_perf = true;
        llama_sampler * chain = llama_sampler_chain_init(sparams);
        struct ChainGuard {
            llama_sampler * chain;
            llama_sampler * rules;
            ~ChainGuard() {
                if (chain != nullptr) llama_sampler_free(chain);
                if (rules != nullptr) llama_sampler_free(rules);
            }
        } chain_guard{chain, nullptr};
        if (chain == nullptr) {
            note_problem("SAMPLER_INIT_FAILED");
            return to_jstring(env, "");
        }
        if (!grammar_text.empty()) {
            chain_guard.rules =
                llama_sampler_init_grammar(session->vocab, grammar_text.c_str(), "root");
            if (chain_guard.rules == nullptr) {
                note_problem("GRAMMAR_INVALID");
                return to_jstring(env, "");
            }
        }
        llama_sampler * const rules = chain_guard.rules;
        llama_sampler_chain_add(chain, llama_sampler_init_penalties(
            llama_vocab_n_tokens(session->vocab), 64, 1.05f, 0.0f, 0.0f));
        llama_sampler_chain_add(chain, llama_sampler_init_top_k(40));
        llama_sampler_chain_add(chain, llama_sampler_init_top_p(top_p > 0.f ? top_p : 0.95f, 1));
        llama_sampler_chain_add(chain, llama_sampler_init_temp(temperature > 0.f ? temperature : 0.3f));
        llama_sampler_chain_add(chain, llama_sampler_init_dist(LLAMA_DEFAULT_SEED));

        std::string scratch;
        std::string pending;
        std::string output;
        int32_t generated_count = 0;
        bool timed_out = false;
        const int32_t n_vocab = vocab_size_of(session->vocab);
        std::vector<llama_token_data> candidates(static_cast<size_t>(n_vocab));

        for (int32_t generated = 0; generated < max_new; ++generated) {
            if (elapsed_ms() > static_cast<float>(budget_ms)) {
                timed_out = true;
                break;
            }
            const float * logits = llama_get_logits_ith(session->ctx, -1);
            if (logits == nullptr) {
                note_problem("LOGITS_MISSING");
                break;
            }
            for (int32_t i = 0; i < n_vocab; ++i) {
                candidates[static_cast<size_t>(i)] = llama_token_data{i, logits[i], 0.0f};
            }
            llama_token_data_array cur_p = {candidates.data(), candidates.size(), -1, false};
            if (rules != nullptr) {
                llama_sampler_apply(rules, &cur_p);
                size_t allowed = 0;
                for (size_t i = 0; i < cur_p.size; ++i) {
                    if (std::isfinite(cur_p.data[i].logit)) cur_p.data[allowed++] = cur_p.data[i];
                }
                cur_p.size = allowed;
                if (allowed == 0) {
                    note_problem("GRAMMAR_ALLOWED_NOTHING");
                    break;
                }
            }
            llama_sampler_apply(chain, &cur_p);
            if (cur_p.selected < 0 || static_cast<size_t>(cur_p.selected) >= cur_p.size) {
                note_problem("SAMPLER_SELECTED_NOTHING");
                break;
            }
            llama_token id = cur_p.data[cur_p.selected].id;
            llama_sampler_accept(chain, id);
            if (rules != nullptr) llama_sampler_accept(rules, id);
            if (llama_vocab_is_eog(session->vocab, id)) break;
            ++generated_count;

            const char * piece = piece_of(session->vocab, id, scratch);
            if (piece == nullptr) break;
            pending.append(piece, scratch.size());
            const size_t usable = complete_utf8_prefix(pending);
            output.append(pending, 0, usable);
            pending.erase(0, usable);
            if (output.find("<|im_end|>") != std::string::npos) break;
            if (output.size() > kReplyMaxChars) break;

            llama_batch batch = llama_batch_get_one(&id, 1);
            if (llama_decode(session->ctx, batch) != 0) {
                note_problem("DECODE_FAILED_AFTER_TOKEN");
                break;
            }
        }

        const float ms = elapsed_ms();
        write_stats(static_cast<float>(generated_count), ms);
        if (timed_out) {
            note_problem("REPLY_TIMEOUT");
            return to_jstring(env, "");
        }
        return to_jstring(env, output);
    } catch (const std::exception & e) {
        note_problem(std::string("native reply failed: ") + e.what());
        return to_jstring(env, "");
    } catch (...) {
        note_problem("native reply failed: unknown native error");
        return to_jstring(env, "");
    }
}

}  // extern "C"
