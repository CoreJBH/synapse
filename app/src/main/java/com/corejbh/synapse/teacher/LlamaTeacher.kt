package com.corejbh.synapse.teacher

import com.corejbh.synapse.core.ChatReplyModel
import com.corejbh.synapse.core.RuleBasedTeacher
import com.corejbh.synapse.core.TeacherCase
import com.corejbh.synapse.core.TeacherEngine
import com.corejbh.synapse.core.TeacherSignal
import com.corejbh.synapse.core.TeacherVerdictSchema
import java.io.File
import java.util.concurrent.locks.ReentrantLock

/**
 * The on-device model (a `.gguf` on the phone: Ternary Bonsai 2 2B since 0.9.0) run
 * through llama.cpp, under the five-field GBNF grammar.
 *
 * Three properties matter more than the model:
 *
 *  ① **one load per model.** Loading ~400 MB takes seconds and maps the weights;
 *     it happens the first time the engine is asked and never again for the same
 *     file. Changing the file (or losing it) frees the old session first — one
 *     model resident at a time, which is what keeps a 4 GB phone alive.
 *  ② **a missing model is a state, not a crash.** No file, an engine that is not
 *     in this APK's ABI, a GGUF header that is really an HTML error page, a load
 *     that fails on memory — each becomes a [TeacherHealth] state and an empty
 *     answer, and [FallbackTeacher] hands the case to [RuleBasedTeacher] so the
 *     bridge, the queue and the gates keep working with something honest.
 *  ③ **the answer is shaped before it is trusted.** The grammar is passed to the
 *     sampler (so the object cannot be malformed) and the engine returns only the
 *     first complete object. What the model claims about its confidence is
 *     returned untouched — [com.corejbh.synapse.core.ConfidenceCalibrator] is the
 *     one that decides what the claim is worth.
 *
 * All Android-free: [modelFile] is a lambda, [LlamaRuntime] is an interface.
 */
class LlamaTeacher(
    private val runtime: LlamaRuntime = JniLlamaRuntime,
    private val modelFile: () -> File?,
    private val health: TeacherHealth = TeacherHealth(),
    private val contextSize: Int = DEFAULT_CONTEXT_SIZE,
    private val threads: Int = CpuProfile.threads,
    private val maxTokens: Int = DEFAULT_MAX_TOKENS,
    private val temperature: Float = 0.3f,
    private val topP: Float = 0.95f,
    private val attempts: LoadAttempts? = null,
) : TeacherEngine, ChatReplyModel {

    override val name: String = "on-device-model"

    /**
     * v0.6.8 — two locks, so a Chat reply can never wait on a teacher judge:
     *
     *  - [stateLock] guards the session handle, the loaded path and load/free;
     *  - [generationGate] admits one generation at a time (a judge or a reply).
     *    `judge` waits for a short reply to finish (`lock()`), while `tryReply`
     *    only `tryLock()`s: a drain judge holding the model makes Chat fall back
     *    to its recall reply at once, never block for the tens-of-seconds judge.
     *
     * Before v0.6.8 `judge` was `@Synchronized` on the whole object, so any
     * reply attempt would have queued behind a running inference.
     */
    private val stateLock = Any()
    private val generationGate = ReentrantLock()
    @Volatile
    private var handle: Long = 0L
    @Volatile
    private var loadedPath: String = ""
    @Volatile
    private var signal: TeacherSignal? = null

    /** Mean token log-probability of the last answer, for calibration. */
    override fun lastSignal(): TeacherSignal? = signal

    /** The context window the loaded model was opened with (0 when not loaded). */
    fun contextSize(): Int = if (handle != 0L) contextSize else 0

    override fun judge(case: TeacherCase): String {
        generationGate.lock()
        try {
            signal = null
            // The model file is asked for first, on purpose: a phone without a model
            // is the common case, and reading `runtime.available` would load
            // `libsynapse_llama.so` (~10 MB of native code and its init) just to
            // discover there is nothing to judge with. No file → MODEL_MISSING and
            // the rule-based teacher answers, with the engine never touched.
            val file = modelFile()
            if (file == null || !file.isFile) {
                health.markMissing()
                return ""
            }
            if (!runtime.available) {
                health.markError("libsynapse_llama is not in this build")
                return ""
            }

            val session = synchronized(stateLock) { ensureLoadedLocked(file) } ?: return ""

            val stats = FloatArray(5)
            val startedNs = System.nanoTime()
            val raw = runCatching {
                runtime.judge(
                    handle = session,
                    prompt = case.before.prompt,
                    prediction = case.before.prediction,
                    reference = case.reference,
                    maxTokens = maxTokens,
                    temperature = temperature,
                    topP = topP,
                    grammar = TeacherVerdictSchema.GBNF,
                    stats = stats,
                )
            }.getOrElse { t ->
                health.markError("judge failed: ${t.javaClass.simpleName}", file)
                synchronized(stateLock) { closeLocked() }
                ""
            }
            val measuredMs = (System.nanoTime() - startedNs) / 1_000_000
            // The engine reports its own wall time; it is the honest one for a batch
            // that includes tokenising and decoding the prompt. Fall back to the
            // stopwatch when the engine did not fill the stats array.
            val latency = if (stats[2].isNaN() || stats[2] <= 0f) measuredMs else stats[2].toLong()
            // v0.6.4: index 1 is the mean over the `correction`'s tokens only, taken
            // after the grammar's mask; index 3 is the schema's own mean (log only) and
            // index 4 counts the tokens the first mean was taken over. A PASS has no
            // content token at all, so its mean is NaN — "nothing measured", which the
            // calibrator must not read as confidence 1.0.
            val meanLogprob = stats[1].takeIf { !it.isNaN() && !it.isInfinite() }
            val structuralLogprob = stats[3].takeIf { !it.isNaN() && !it.isInfinite() }
            signal = TeacherSignal(
                meanLogprob = meanLogprob,
                tokens = if (stats[0].isNaN()) 0 else stats[0].toInt(),
                latencyMs = latency,
                contentTokens = if (stats[4].isNaN() || stats[4] <= 0f) 0 else stats[4].toInt(),
                structuralLogprob = structuralLogprob,
            )
            if (raw.isBlank()) {
                // A blank answer is a malformed one from the bridge's point of view;
                // the reason is kept where the Lab can show it (empty answer, decode
                // failure, context full, invalid grammar…).
                health.noteAnswer(runtime.lastError().ifEmpty { "empty answer" })
                return ""
            }
            return raw
        } finally {
            generationGate.unlock()
        }
    }

    /**
     * v0.6.8 — true only while a loaded model is idle: a file is on disk, the
     * session is loaded, and neither a judge nor a load holds the generation
     * gate. Never starts a load by itself.
     */
    override val ready: Boolean
        get() {
            if (handle == 0L || generationGate.isLocked) return false
            val file = modelFile() ?: return false
            return file.isFile && loadedPath == file.absolutePath
        }

    /**
     * v0.6.8 — one short natural-language reply from the already-loaded model.
     *
     * Non-blocking: if a judge owns the gate this returns "" immediately, and
     * the native call itself is bounded by [timeoutMs]. It never starts a model
     * load (loading hundreds of megabytes is several seconds; the recall reply
     * is shown instead while the model is not resident).
     */
    override fun tryReply(prompt: String, maxTokens: Int, timeoutMs: Int): String {
        if (prompt.isBlank()) return ""
        if (!generationGate.tryLock()) return ""
        try {
            val session = synchronized(stateLock) {
                val file = modelFile()
                if (file == null || !file.isFile) null
                else if (handle == 0L || loadedPath != file.absolutePath) null
                else handle
            } ?: return ""
            val stats = FloatArray(5)
            return runCatching {
                runtime.reply(
                    handle = session,
                    prompt = prompt,
                    maxTokens = maxTokens,
                    temperature = temperature,
                    topP = topP,
                    timeoutMs = timeoutMs,
                    grammar = "",
                    stats = stats,
                )
            }.getOrElse { t ->
                // A failed reply never breaks the recall sentence or the teacher's
                // health state; the next judge still sees the same session.
                health.noteAnswer("reply failed: ${t.javaClass.simpleName}")
                ""
            }
        } finally {
            generationGate.unlock()
        }
    }

    /**
     * One short text for the self-quiz, or null when the model could not write it.
     *
     * Unlike [tryReply] this loads the model when it has to and waits its turn, because
     * nobody is waiting for the answer. Worker threads only.
     */
    fun write(prompt: String, grammar: String, maxTokens: Int, temperature: Float): String? {
        generationGate.lock()
        try {
            val file = modelFile() ?: return null
            if (!file.isFile || !runtime.available) return null
            val session = synchronized(stateLock) { ensureLoadedLocked(file) } ?: return null
            val text = runCatching {
                runtime.reply(session, prompt, maxTokens, temperature, 0.8f, WRITE_TIMEOUT_MS, grammar, FloatArray(5))
            }.getOrElse { t -> "".also { health.noteAnswer("write failed: ${t.javaClass.simpleName}") } }
            if (text.isBlank()) {
                health.noteAnswer(runtime.lastError().ifEmpty { "empty answer" })
                return null
            }
            health.noteAnswer("")
            return text
        } finally {
            generationGate.unlock()
        }
    }

    /**
     * Loads [modelFile] now, without answering a case.
     *
     * The engine normally loads on the first queued case, which is the right
     * moment for a phone that happens to have a model. It is the wrong moment
     * after a download: the user just spent minutes watching a progress bar and
     * the Lab's `engine state` row would still say "no model on the phone" until
     * some case happened to arrive. This is the same [ensureLoaded] the first
     * case would run, so the state it leaves is the state a case would leave:
     * `MODEL_READY` with the architecture and size, or `MODEL_ERROR` with the
     * reason the file cannot be loaded.
     *
     * Blocks for the length of a load (seconds, and ~469 MB of mmap), so it is a
     * worker-thread call — the Lab runs it on `Dispatchers.IO`.
     */
    fun preload(): TeacherEngineState {
        generationGate.lock()
        try {
            val file = modelFile()
            if (file == null || !file.isFile) {
                health.markMissing()
                return health.state
            }
            if (!runtime.available) {
                health.markError("libsynapse_llama is not in this build", file)
                return health.state
            }
            synchronized(stateLock) { ensureLoadedLocked(file) }
            return health.state
        } finally {
            generationGate.unlock()
        }
    }

    /**
     * Say what is true before anything was loaded: a file that is on the phone is on the
     * phone. Reads the folder only, never the engine.
     */
    fun refreshHealth() {
        // A load holds the lock for seconds and has already said that it is loading.
        if (health.state == TeacherEngineState.MODEL_LOADING) return
        synchronized(stateLock) {
            if (handle != 0L) return
            val file = modelFile()
            when {
                file == null || !file.isFile -> health.markMissing()
                attempts?.givenUp(file) == true -> health.markError(LOAD_CRASHED, file)
                health.state == TeacherEngineState.MODEL_MISSING -> health.markIdle(file)
            }
        }
    }

    /** Free the model and forget an earlier failure, so the next use tries the file again. */
    fun forgetFailure() {
        close()
        attempts?.clear()
        health.markMissing()
        refreshHealth()
    }

    /** False after a load failed: asking again would fail the same way. */
    val usable: Boolean
        get() = health.state != TeacherEngineState.MODEL_ERROR && health.state != TeacherEngineState.MODEL_MISSING

    fun close() {
        generationGate.lock()
        try {
            synchronized(stateLock) {
                val was = loadedPath
                closeLocked()
                // Unloaded is not gone.
                if (was.isNotEmpty() && health.state == TeacherEngineState.MODEL_READY) {
                    val file = File(was)
                    if (file.isFile) health.markIdle(file) else health.markMissing()
                }
            }
        } finally {
            generationGate.unlock()
        }
    }

    private fun closeLocked() {
        if (handle != 0L) {
            val old = handle
            handle = 0L
            loadedPath = ""
            runCatching { runtime.free(old) }
        }
    }

    /**
     * The session for [file], loading it when it is not the file already loaded.
     * Caller holds [stateLock].
     *
     * `inspect` runs first: it reads 256 KB of the header and reports the
     * architecture, so a truncated download or a saved HTML page fails here with
     * a name (`NOT_GGUF`, `TRUNCATED`) instead of inside `llama_model_load`.
     */
    private fun ensureLoadedLocked(file: File): Long? {
        val path = file.absolutePath
        if (handle != 0L && loadedPath == path) return handle
        closeLocked()

        val architecture = runtime.inspect(path)
        if (architecture in MARKERS) {
            health.markError(architecture, file)
            return null
        }

        // A load that takes the whole app down leaves its mark behind, so the next start
        // can say so instead of trying for ever.
        if (attempts?.givenUp(file) == true) {
            health.markError(LOAD_CRASHED, file)
            return null
        }
        health.markLoading(file)
        attempts?.begin(file)
        val loaded = try {
            runtime.load(path, contextSize, threads, DEFAULT_BATCH)
        } finally {
            attempts?.clear()
        }
        if (loaded == 0L) {
            health.markError(runtime.lastError().ifEmpty { "MODEL_LOAD_FAILED" }, file)
            return null
        }
        handle = loaded
        loadedPath = path
        health.markReady(file, architecture)
        return handle
    }

    companion object {
        /**
         * v0.6.6 — 512 tokens of context, was 2048.
         *
         * The teacher prompt is a short instruction plus three lines clipped to
         * 300 bytes (`teacher_prompt.h`) and a five-field verdict of under 96
         * tokens; 2048 only bought a larger KV cache and more attention work per
         * token on the phone. A prompt that does not fit is refused as
         * `PROMPT_TOO_LONG` (blank → rule-based fallback), never truncated.
         */
        const val DEFAULT_CONTEXT_SIZE = 512

        /**
         * v0.6.6 — 96 tokens (was 128). The grammar closes the object before
         * that, and `llama-jni/llama_jni.cpp` now stops the moment it does; this is only
         * the runaway bound.
         */
        const val DEFAULT_MAX_TOKENS = 96

        const val DEFAULT_BATCH = 256

        /** A phone that needs longer than this for one question is too slow or too busy. */
        const val WRITE_TIMEOUT_MS = 60_000

        /** The app died while it was loading this file, more than once. */
        const val LOAD_CRASHED = "LOAD_CRASHED"

        /** Marker strings [LlamaRuntime.inspect] returns instead of an architecture. */
        val MARKERS = setOf(
            "ENGINE_MISSING",
            "FILE_MISSING",
            "FILE_EMPTY",
            "NOT_GGUF",
            "UNSUPPORTED_VERSION",
            "TRUNCATED",
        )
    }
}

/**
 * Remembers a load that never came back.
 *
 * A native load that fails returns an error. One that runs out of memory or crashes takes
 * the process with it, and nothing in memory survives to say so. A small file does: it is
 * written before the load and deleted after it, and holds how often that went wrong.
 */
class LoadAttempts(private val mark: File) {

    fun begin(file: File) {
        runCatching { mark.writeText("${deaths(file) + 1}\t${file.name}\t${file.length()}") }
    }

    fun clear() {
        mark.delete()
    }

    /** Two starts in a row that did not survive the load: wait for the user to ask again. */
    fun givenUp(file: File): Boolean = deaths(file) >= MAX_DEATHS

    private fun deaths(file: File): Int = runCatching {
        val (count, name, bytes) = mark.readText().split('\t')
        if (name == file.name && bytes.toLong() == file.length()) count.toInt() else 0
    }.getOrDefault(0)

    private companion object {
        const val MAX_DEATHS = 2
    }
}

/**
 * The engine the bridge actually holds: the model when it can answer, the
 * deterministic teacher when it cannot.
 *
 * The fallback is never silent. [fallbacks] is counted (and reaches the
 * telemetry), and [lastUsedPrimary] is what decides whether the calibration
 * signal belongs to the answer the bridge is about to parse — a rule-based
 * answer has no log-probability, and pretending it does would calibrate nothing
 * while looking like it did.
 */
class FallbackTeacher(
    private val primary: TeacherEngine?,
    private val fallback: TeacherEngine = RuleBasedTeacher(),
    private val health: TeacherHealth? = null,
    private val onFallback: (() -> Unit)? = null,
) : TeacherEngine {

    /**
     * What actually answered most recently: the model's name when its answer was
     * used, `on-device-model→rule-based-device` when it fell back. The Lab shows this
     * next to [TeacherHealth]'s state, so a reader never has to guess which engine
     * a number came from.
     */
    override val name: String
        get() {
            val engine = primary ?: return fallback.name
            // Before the first case nothing has fallen back.
            return if (lastUsedPrimary || fallbacks == 0) engine.name else "${engine.name}→${fallback.name}"
        }

    var fallbacks: Int = 0
        private set

    var lastUsedPrimary: Boolean = false
        private set

    override fun judge(case: TeacherCase): String {
        val engine = primary
        if (engine != null) {
            val raw = runCatching { engine.judge(case) }.getOrNull().orEmpty()
            if (raw.isNotBlank()) {
                lastUsedPrimary = true
                return raw
            }
        }
        lastUsedPrimary = false
        fallbacks++
        onFallback?.invoke()
        return fallback.judge(case)
    }

    override fun lastSignal(): TeacherSignal? =
        if (lastUsedPrimary) primary?.lastSignal() else null
}
