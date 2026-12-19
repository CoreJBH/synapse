package com.corejbh.synapse.core

/**
 * v0.6.8 — Chat replies are natural language, not a debug telemetry dump.
 *
 * `[chat-20261219-0934]` / `[chat2-20261219]`: every reply was the four-line
 * engine ledger (`Learned memory #N · LTP/LTD`, `score ... SNN ... HDC ...`,
 * `WM/LTM ...`). The user asked the app a question and got a counter readout.
 *
 * The reply is now decided here, in pure Kotlin, from what the engine recalled:
 *
 *   - a **matched memory** (the SNN recall serial, or the LifeHD WM/LTM slot at
 *     or above `kHdcMatchPpm`) → a natural sentence quoting that memory;
 *   - a **declaration the turn just taught** → an acknowledgement of the fact;
 *   - **no match** → an honest "I don't know" (never an invented answer).
 *
 * The debug ledger is still available to the app, but as [ChatTurnFlow.PreparedTurn.detail]
 * — message metadata, never the reply body. The optional Qwen model may refine
 * the sentence ([ChatReplyModel]) when it is loaded and idle; any failure, a
 * timeout, or a drain holding it falls back to the recall sentence at once.
 */

/** What produced the reply the user sees. */
enum class ChatReplyKind {
    /** Quoted from a memory the engine recalled. */
    MEMORY,
    /** Acknowledged a declaration the turn just stored. */
    LEARNED,
    /** Nothing learned yet — the honest empty answer. */
    UNKNOWN_NO_MEMORY,
    /** Memories exist, but none matched this turn — the honest unknown answer. */
    UNKNOWN,
    /** STDP is off and nothing matched — say so. */
    LEARNING_OFF,
    /** The on-device Qwen model wrote the sentence (auxiliary). */
    MODEL,
}

/** The sentence Chat shows. [text] is the bubble body — natural language only. */
data class ChatReply(
    val kind: ChatReplyKind,
    val text: String,
    val usedModel: Boolean = false,
)

/**
 * The user-visible sentences, from Android string resources on the phone and
 * from a fake in the JVM tests. Keeping the policy on this interface is what
 * proves the body is prose: nothing here formats a counter.
 */
interface ChatReplyStrings {
    fun memoryReply(label: String): String
    fun learnedReply(fact: String): String
    fun unknownNoMemory(): String
    fun unknown(): String
    fun learningOff(): String
}

/**
 * The optional on-device model, as a **non-blocking, short-timeout** reply
 * helper. `LlamaTeacher` implements it: a drain judge holds the model for tens
 * of seconds, and this must return "" at once rather than wait for it.
 */
interface ChatReplyModel {
    /** True only when a loaded model is idle right now (no load is started here). */
    val ready: Boolean

    /**
     * One short free-form generation. Returns "" when the model is missing, not
     * loaded, busy with a judge, times out, or fails — never blocks a drain.
     */
    fun tryReply(prompt: String, maxTokens: Int, timeoutMs: Int): String
}

/**
 * What the engine recalled for this turn **before** the turn's own teach.
 *
 * `snnMatched` follows the engine's own 0.42 recall threshold (a serial is only
 * returned above it). The HDC tier is only a match when its similarity clears
 * `kHdcMatchPpm` — `query()` sets the tier even for a weak best slot, so the ppm
 * is the gate.
 */
data class ChatRecall(
    val serial: Int = -1,
    val snnLabel: String = "",
    val scorePpm: Int = 0,
    val hdcTier: Int = 0,
    val hdcMaxPpm: Int = 0,
    val hdcLabel: String = "",
) {
    val snnMatched: Boolean get() = serial > 0 && snnLabel.isNotBlank()
    val hdcMatched: Boolean
        get() = hdcTier > 0 && hdcMaxPpm >= ChatTurnFlow.HDC_MATCH_PPM && hdcLabel.isNotBlank()

    /** The memory to quote, if any: SNN recall first, then LifeHD WM/LTM. */
    val matchedLabel: String
        get() = when {
            snnMatched -> snnLabel
            hdcMatched -> hdcLabel
            else -> ""
        }
}

/** Everything one Chat turn hands to the reply policy. */
data class ChatTurnInput(
    val text: String,
    val intent: ChatIntent,
    val fact: String,
    val learnedSerial: Int,
    val recall: ChatRecall,
    val memoryCount: Int,
    val hdcWmUsed: Int,
    val hdcLtmUsed: Int,
    val learningEnabled: Boolean,
)

/** The recall-based sentence plus whether the model may try to phrase it. */
data class ChatDraft(
    val kind: ChatReplyKind,
    val text: String,
    /** What the model is grounded on (a memory label or a declared fact). */
    val modelContext: String,
    val modelAllowed: Boolean,
)

object ChatResponder {

    /** Longest model sentence Chat will show before clipping it. */
    const val MAX_MODEL_REPLY_CHARS = 400

    /**
     * The deterministic reply. Order matters:
     *
     *  1. a **declaration** the turn just stored is acknowledged first — the user
     *     is correcting or telling a fact, and a character-overlap "match" to the
     *     old memory must not answer with the fact being corrected;
     *  2. a **memory match** answers (even while STDP is off: recall is read-only);
     *  3. only then does the lack of knowledge decide between the "nothing learned
     *     yet" and "don't know that" sentences.
     */
    fun draft(input: ChatTurnInput, strings: ChatReplyStrings): ChatDraft {
        val fact = input.fact.ifBlank { input.text.trim() }
        if (input.intent == ChatIntent.DECLARATION && input.learnedSerial > 0 && fact.isNotBlank()) {
            return ChatDraft(
                kind = ChatReplyKind.LEARNED,
                text = strings.learnedReply(fact),
                modelContext = fact,
                modelAllowed = true,
            )
        }
        val matched = input.recall.matchedLabel
        if (matched.isNotBlank()) {
            return ChatDraft(
                kind = ChatReplyKind.MEMORY,
                text = strings.memoryReply(matched),
                modelContext = matched,
                modelAllowed = true,
            )
        }
        if (!input.learningEnabled) {
            return ChatDraft(ChatReplyKind.LEARNING_OFF, strings.learningOff(), "", false)
        }
        val empty = input.memoryCount == 0 && input.hdcWmUsed == 0 && input.hdcLtmUsed == 0
        return if (empty) {
            ChatDraft(ChatReplyKind.UNKNOWN_NO_MEMORY, strings.unknownNoMemory(), "", false)
        } else {
            ChatDraft(ChatReplyKind.UNKNOWN, strings.unknown(), "", false)
        }
    }

    /**
     * Clean one model answer, or null when it is unusable and the recall draft
     * should be shown instead. A chat template's closing tag, a prompt echo, a
     * verdict object and a blank answer are all refused.
     */
    fun acceptModelReply(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        var text = raw
            .replace("<|im_end|>", " ")
            .replace("<|endoftext|>", " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .trim('"', '\'', '“', '”', '「', '」')
            .trim()
        if (text.isEmpty()) return null
        if (text.contains("MEMORY:") || text.contains("USER:")) return null
        if (text.startsWith("{") && text.contains("\"verdict\"")) return null
        if (text.none { it.isLetterOrDigit() }) return null
        if (text.length > MAX_MODEL_REPLY_CHARS) {
            var cut = MAX_MODEL_REPLY_CHARS
            if (cut > 0 && text[cut - 1].isHighSurrogate()) cut -= 1
            text = text.take(cut).trimEnd() + "…"
        }
        return text
    }
}

/**
 * The small prompt handed to the on-device Qwen for an auxiliary sentence.
 *
 * ChatML (Qwen2.5-Instruct's own template), short enough for the 512-token
 * context the teacher loads with, and grounded **only** on the recalled memory:
 * the instruction says to admit not knowing rather than invent. The model is
 * optional; the recall draft is the answer of record.
 */
object ChatReplyPrompt {

    /** One field clipped to this many characters before it enters the prompt. */
    const val MAX_FIELD_CHARS = 280

    fun build(userText: String, memory: String): String {
        val user = oneLine(userText, MAX_FIELD_CHARS)
        val mem = oneLine(memory, MAX_FIELD_CHARS)
        return buildString {
            append("<|im_start|>system\n")
            append("You are Synapse, a small offline memory assistant on a phone. ")
            append("Reply in the user's language in one or two short sentences. ")
            append("Use only the MEMORY below. If it does not answer the user, say you do not know. ")
            append("Never invent facts.")
            append("<|im_end|>\n")
            append("<|im_start|>user\n")
            append("MEMORY: ").append(mem).append('\n')
            append("USER: ").append(user).append('\n')
            append("<|im_end|>\n")
            append("<|im_start|>assistant\n")
        }
    }

    /** One line, control characters dropped, clipped without splitting a surrogate pair. */
    fun oneLine(text: String, max: Int): String {
        val flat = buildString(text.length) {
            var lastSpace = false
            for (c in text) {
                val ws = c == '\n' || c == '\r' || c == '\t' || c == ' '
                if (ws) {
                    if (!lastSpace) append(' ')
                    lastSpace = true
                } else if (c.code >= 0x20 && c.code != 0x7F) {
                    append(c)
                    lastSpace = false
                }
            }
        }.trim()
        if (flat.length <= max) return flat
        var cut = max
        if (cut > 0 && flat[cut - 1].isHighSurrogate()) cut -= 1
        return flat.take(cut).trimEnd()
    }
}
