package com.corejbh.synapse.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * One finished SNN Chat turn as the screen shows it: the reply body plus the
 * collapsed ledger.
 */
data class ChatTurnReply(
    /** Bubble body — natural language only, never the engine ledger. */
    val text: String,
    val scorePpm: Int = 0,
    val serial: Int = 0,
    /** Collapsed message detail (`learned=#4 · score=0.832 · …`), never the bubble body. */
    val meta: String = "",
)

/**
 * The asynchronous half of a Chat send: one SNN turn (core prepare + optional
 * Qwen finish). A suspend SAM so the JVM tests can hold it open on a
 * `CompletableDeferred` and make it throw.
 */
fun interface ChatTurnRunner {
    suspend fun run(text: String): ChatTurnReply
}

/** The two sentences the coordinator itself needs: Echo's reply and the failure fallback. */
interface ChatSendStrings {
    fun echo(text: String): String

    /** Clean fallback body when a turn fails unexpectedly — never a stacktrace. */
    fun turnFailed(): String
}

/**
 * v0.6.9 — owns Chat sends **outside** the composition.
 *
 * In `0.6.8-teacher` the send coroutine ran in `ChatScreen`'s
 * `rememberCoroutineScope()`, and `App.kt` unmounts `ChatScreen` whenever the
 * tab switches (`when (screen)`), so a `Chat → Lab → Chat` switch cancelled the
 * in-flight turn before `chat.append(core)` could run — the user bubble stayed
 * and no reply ever came. The `try … finally` had no `catch`, so any failure
 * vanished the same way.
 *
 * This coordinator is created once on `SynapseApplication` and keeps its own
 * [scope] alive across tab switches (and activity recreation):
 *
 *  1. [send] appends the user bubble to [ChatStore] **synchronously** and bumps
 *     [revision], so the screen shows it at once, before the turn runs;
 *  2. the turn is launched on [scope], not on a composable, so leaving Chat
 *     cannot cancel it; the reply lands in [ChatStore] and [revision] bumps
 *     again — a remounted Chat screen reads it straight from the store;
 *  3. [sending] is the set of conversation ids with a turn in flight, so the
 *     screen's sending state is per conversation and survives remounting;
 *  4. any non-cancellation [Throwable] is caught: a friendly fallback bubble
 *     ([ChatSendStrings.turnFailed]) is appended with the error class/message
 *     only in `meta`, and [sending] is always cleared.
 */
class ChatSendCoordinator(
    private val chat: ChatStore,
    private val scope: CoroutineScope,
    private val strings: ChatSendStrings,
    private val runner: ChatTurnRunner,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()

    private val _sending = MutableStateFlow<Set<String>>(emptySet())

    /** Conversation ids whose send is in flight (user message appended, reply not yet). */
    val sending: StateFlow<Set<String>> = _sending.asStateFlow()

    private val _revision = MutableStateFlow(0L)

    /**
     * Bumped after every [ChatStore] write this coordinator makes (user bubble,
     * core reply, fallback, sending cleared). A Chat screen keys its messages on
     * this so it refreshes immediately, whether or not it stayed mounted.
     */
    val revision: StateFlow<Long> = _revision.asStateFlow()

    fun isSending(conversationId: String): Boolean = conversationId in _sending.value

    /**
     * Append [rawText] as the user message and run one turn for [conversationId].
     *
     * Returns `false` without touching anything when the text is blank, the
     * conversation does not exist, or a send is already in flight for it.
     */
    fun send(conversationId: String, rawText: String, modeSnn: Boolean = true): Boolean {
        val text = rawText.trim()
        if (text.isEmpty()) return false
        val now: Long
        synchronized(lock) {
            if (conversationId in _sending.value) return false
            val conv = chat.conversation(conversationId) ?: return false
            // Strictly increasing ids: LazyColumn keys on them, and the old
            // `maxOf(now, now + 1)` could repeat an id on a fast second turn.
            val lastId = conv.messages.maxOfOrNull { it.id } ?: 0L
            now = maxOf(clock(), lastId + 1)
            chat.append(conversationId, ChatMessage(now, "user", text, timeMs = now))
            _sending.value = _sending.value + conversationId
            _revision.value = _revision.value + 1
        }
        scope.launch {
            try {
                val reply = if (modeSnn) {
                    runner.run(text)
                } else {
                    // Echo mode: no core step, no learning — the line says so.
                    ChatTurnReply(text = strings.echo(text))
                }
                val at = maxOf(clock(), now + 1)
                chat.append(
                    conversationId,
                    ChatMessage(
                        id = at,
                        role = "core",
                        text = reply.text,
                        scorePpm = reply.scorePpm,
                        serial = reply.serial,
                        timeMs = at,
                        meta = reply.meta,
                    ),
                )
            } catch (cancelled: CancellationException) {
                // The app scope is not cancelled by navigation; only a real
                // shutdown cancels this job. Not a turn failure — no fallback.
                throw cancelled
            } catch (t: Throwable) {
                val at = maxOf(clock(), now + 1)
                chat.append(
                    conversationId,
                    ChatMessage(
                        id = at,
                        role = "core",
                        // Bubble body is a clean sentence; the error detail is
                        // metadata only (collapsed behind Details).
                        text = strings.turnFailed(),
                        timeMs = at,
                        meta = errorMeta(t),
                    ),
                )
            } finally {
                synchronized(lock) {
                    _sending.value = _sending.value - conversationId
                    _revision.value = _revision.value + 1
                }
            }
        }
        return true
    }

    /** `error=IllegalStateException: <one line, clipped>` — never a stacktrace. */
    private fun errorMeta(t: Throwable): String {
        val flat = buildString(t.message.orEmpty().length) {
            var lastSpace = false
            for (c in t.message.orEmpty()) {
                val ws = c == '\n' || c == '\r' || c == '\t' || c == ' '
                if (ws) {
                    if (!lastSpace) append(' ')
                    lastSpace = true
                } else if (c.code >= 0x20 && c.code != 0x7F) {
                    append(c)
                    lastSpace = false
                }
            }
        }.trim().let { if (it.length > MAX_ERROR_META_CHARS) it.take(MAX_ERROR_META_CHARS) + "…" else it }
        return if (flat.isEmpty()) {
            "error=${t.javaClass.simpleName}"
        } else {
            "error=${t.javaClass.simpleName}: $flat"
        }
    }

    companion object {
        const val MAX_ERROR_META_CHARS = 120
    }
}
