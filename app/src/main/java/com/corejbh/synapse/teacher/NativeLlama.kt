package com.corejbh.synapse.teacher

/**
 * The one JNI class of `libsynapse_llama*.so`.
 *
 * Names match `app/src/main/cpp/llama-jni/llama_jni.cpp` exactly
 * (`Java_com_corejbh_synapse_teacher_NativeLlama_*`). The library is Synapse's
 * own copy of Coradian's llama.cpp v1.1.1 engine, built into its own `.so` so a
 * phone without a model never loads it.
 *
 * Loading is guarded: an APK running on an ABI the library was not built for
 * (or a build without the engine) must fall back to the rule-based teacher, not
 * crash at startup. [loaded] is the answer the rest of the app reads.
 */
object NativeLlama {

    /**
     * The build of the engine this phone runs, or null when none could be loaded. The
     * best one its processor supports is tried first, and exactly one is loaded: they
     * export the same names.
     */
    val engine: CpuProfile.Engine? = CpuProfile.engines.firstOrNull { build ->
        try {
            System.loadLibrary(build.library)
            true
        } catch (t: Throwable) {
            false
        }
    }

    val loaded: Boolean get() = engine != null

    fun backendInit() {
        if (loaded) nativeBackendInit()
    }

    /** `qwen2`, `qwen3`, `llama`, … or `FILE_MISSING` / `NOT_GGUF` / `TRUNCATED`. */
    fun inspectModel(path: String): String = if (loaded) nativeInspectModel(path) else "ENGINE_MISSING"

    fun load(path: String, contextSize: Int, threads: Int, batch: Int): Long =
        if (loaded) nativeLoad(path, contextSize, threads, batch) else 0L

    fun free(handle: Long) {
        if (loaded && handle != 0L) nativeFree(handle)
    }

    fun lastError(): String = if (loaded) nativeLastError() else ""

    /**
     * One judging turn. `stats` receives `[generatedTokens, meanContentLogprob,
     * elapsedMs, meanStructuralLogprob, contentTokens]` (five floats; v0.6.4 — it
     * was three, with the mean taken over every token and the raw vocabulary);
     * the answer comes back as the first complete JSON object only.
     */
    fun judge(
        handle: Long,
        prompt: String,
        prediction: String,
        reference: String,
        maxTokens: Int,
        temperature: Float,
        topP: Float,
        grammar: String,
        stats: FloatArray,
    ): String = if (loaded) {
        nativeJudge(handle, prompt, prediction, reference, maxTokens, temperature, topP, grammar, stats)
    } else {
        ""
    }

    /**
     * v0.6.8 — one short free-form reply for Chat (no grammar unless [grammar] holds one). `stats` receives
     * `[generatedTokens, NaN, elapsedMs, NaN, 0]`. Returns "" when the session is
     * busy with a judge (`ENGINE_BUSY`), times out (`REPLY_TIMEOUT`) or fails.
     */
    fun reply(
        handle: Long,
        prompt: String,
        maxTokens: Int,
        temperature: Float,
        topP: Float,
        timeoutMs: Int,
        grammar: String,
        stats: FloatArray,
    ): String = if (loaded) {
        nativeReply(handle, prompt, maxTokens, temperature, topP, timeoutMs, grammar, stats)
    } else {
        ""
    }

    private external fun nativeBackendInit()
    private external fun nativeInspectModel(path: String): String
    private external fun nativeLoad(path: String, contextSize: Int, threads: Int, batch: Int): Long
    private external fun nativeFree(handle: Long)
    private external fun nativeLastError(): String
    private external fun nativeJudge(
        handle: Long,
        prompt: String,
        prediction: String,
        reference: String,
        maxTokens: Int,
        temperature: Float,
        topP: Float,
        grammar: String,
        stats: FloatArray,
    ): String

    private external fun nativeReply(
        handle: Long,
        prompt: String,
        maxTokens: Int,
        temperature: Float,
        topP: Float,
        timeoutMs: Int,
        grammar: String,
        stats: FloatArray,
    ): String
}
