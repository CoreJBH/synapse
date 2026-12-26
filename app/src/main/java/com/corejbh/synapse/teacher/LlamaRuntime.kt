package com.corejbh.synapse.teacher

import com.corejbh.synapse.core.TeacherCase
import com.corejbh.synapse.core.TeacherEngine
import com.corejbh.synapse.core.TeacherHealthReporter
import com.corejbh.synapse.core.TeacherSignal
import com.corejbh.synapse.core.TeacherVerdictSchema
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * The llama.cpp engine as [LlamaTeacher] sees it.
 *
 * An interface for the same reason [TeacherEngine] is one: the JVM unit tests
 * drive the engine's policy (load once, fall back when the model is missing,
 * report a signal) with a fake that answers deterministically, while
 * [JniLlamaRuntime] is the only thing that knows a phone is involved.
 */
interface LlamaRuntime {
    val available: Boolean

    /** Architecture string, or a marker (`FILE_MISSING`, `NOT_GGUF`, `ENGINE_MISSING`). */
    fun inspect(path: String): String

    /** A session handle, or 0 with [lastError] set. */
    fun load(path: String, contextSize: Int, threads: Int, batch: Int): Long

    fun free(handle: Long)

    fun lastError(): String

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
    ): String

    /**
     * v0.6.8 — one short free-form reply for Chat. Returns "" when busy or out
     * of time. [grammar] is a GBNF, or "" for free text. A default keeps older test fakes source-compatible; the phone
     * overrides it with [NativeLlama.reply].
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
    ): String = ""
}

/** The phone's engine. */
object JniLlamaRuntime : LlamaRuntime {

    override val available: Boolean get() = NativeLlama.loaded

    override fun inspect(path: String): String = NativeLlama.inspectModel(path)

    override fun load(path: String, contextSize: Int, threads: Int, batch: Int): Long =
        NativeLlama.load(path, contextSize, threads, batch)

    override fun free(handle: Long) = NativeLlama.free(handle)

    override fun lastError(): String = NativeLlama.lastError()

    override fun judge(
        handle: Long,
        prompt: String,
        prediction: String,
        reference: String,
        maxTokens: Int,
        temperature: Float,
        topP: Float,
        grammar: String,
        stats: FloatArray,
    ): String = NativeLlama.judge(
        handle, prompt, prediction, reference, maxTokens, temperature, topP, grammar, stats,
    )

    override fun reply(
        handle: Long,
        prompt: String,
        maxTokens: Int,
        temperature: Float,
        topP: Float,
        timeoutMs: Int,
        grammar: String,
        stats: FloatArray,
    ): String = NativeLlama.reply(
        handle, prompt, maxTokens, temperature, topP, timeoutMs, grammar, stats,
    )
}

/** Why the teacher is (or is not) using a model right now. */
enum class TeacherEngineState {
    /** No `.gguf` on the phone: the rule-based teacher is the teacher. */
    MODEL_MISSING,

    /**
     * The file is on the phone and nothing has needed it yet, or it was unloaded to give
     * the memory back. Until 0.9.0 this was reported as [MODEL_MISSING], so a phone with
     * the model said "no model on the phone" after every start.
     */
    MODEL_IDLE,

    /** Being loaded right now. */
    MODEL_LOADING,

    /** A model exists but the engine refused it (bad GGUF, unknown architecture, OOM). */
    MODEL_ERROR,

    /** The model is loaded and answering; the rule-based teacher is a fallback only. */
    MODEL_READY,
}

/**
 * The teacher's health, as the Lab card and the log print it.
 *
 * One object per app process, written by [LlamaTeacher] and read from the UI
 * thread; the fields are volatile so a half-written state is never shown.
 */
class TeacherHealth : TeacherHealthReporter {

    private val _changes = MutableStateFlow(0)

    /** Moves whenever the state does, so a screen can follow it without asking each second. */
    val changes: StateFlow<Int> = _changes.asStateFlow()

    private fun changed() = _changes.update { it + 1 }

    @Volatile
    var state: TeacherEngineState = TeacherEngineState.MODEL_MISSING
        private set

    @Volatile
    override var detail: String = "no model file"
        private set

    @Volatile
    override var modelName: String = ""
        private set

    @Volatile
    var architecture: String = ""
        private set

    @Volatile
    override var modelBytes: Long = 0L
        private set

    /** Why the last answer came back empty (`DECODE_FAILED`, `GRAMMAR_INVALID`, …). */
    @Volatile
    var lastAnswer: String = ""
        private set

    fun noteAnswer(reason: String) {
        lastAnswer = reason
    }

    override val stateLabel: String get() = label()

    /** `qwen-0.5b · qwen2 · 397 MB`, or why there is none. */
    fun label(): String = when (state) {
        TeacherEngineState.MODEL_READY ->
            "${modelName.ifEmpty { "model" }} · ${architecture.ifEmpty { "gguf" }} · ${modelBytes / (1024 * 1024)} MB"
        TeacherEngineState.MODEL_ERROR -> "rule-based-device (model failed: ${detail.ifEmpty { "unknown" }})"
        TeacherEngineState.MODEL_IDLE -> "${modelName.ifEmpty { "model" }} · on the phone, loads when needed"
        TeacherEngineState.MODEL_LOADING -> "${modelName.ifEmpty { "model" }} · loading"
        TeacherEngineState.MODEL_MISSING -> "rule-based-device (no model on the phone)"
    }

    fun markMissing(detail: String = "no model file") {
        state = TeacherEngineState.MODEL_MISSING
        this.detail = detail
        architecture = ""
        modelBytes = 0L
        changed()
    }

    fun markIdle(file: File) = mark(TeacherEngineState.MODEL_IDLE, file)

    fun markLoading(file: File) = mark(TeacherEngineState.MODEL_LOADING, file)

    private fun mark(state: TeacherEngineState, file: File) {
        this.state = state
        detail = ""
        modelName = file.name
        modelBytes = file.length()
        changed()
    }

    fun markError(detail: String, file: File? = null) {
        state = TeacherEngineState.MODEL_ERROR
        this.detail = detail
        modelName = file?.name ?: ""
        architecture = ""
        modelBytes = file?.length() ?: 0L
        changed()
    }

    fun markReady(file: File, architecture: String) {
        state = TeacherEngineState.MODEL_READY
        detail = ""
        modelName = file.name
        this.architecture = architecture
        modelBytes = file.length()
        changed()
    }
}
