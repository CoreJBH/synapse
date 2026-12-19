package com.corejbh.synapse.core

import android.content.Context
import com.corejbh.synapse.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * v0.6.8 — [SynapseCore] adapted to the pure [ChatEngineProbe] the Chat turn
 * flow and its JVM tests drive. Only the serial → slot index mapping lives here
 * (the engine's SNN memory serial is `slot + 1`).
 */
fun SynapseCore.chatProbe(): ChatEngineProbe = object : ChatEngineProbe {
    override fun learningEnabled(): Boolean = this@chatProbe.learningEnabled()
    override fun recall(text: String): Int = this@chatProbe.recall(text)
    override fun lastSerial(): Int = this@chatProbe.lastSerial()
    override fun lastRecallScorePpm(): Int = this@chatProbe.lastRecallScorePpm()
    override fun hdcLastTier(): Int = this@chatProbe.hdcLastTier()
    override fun hdcLastMaxPpm(): Int = this@chatProbe.hdcLastMaxPpm()
    override fun hdcMatchLabel(): String = this@chatProbe.hdcMatchLabel()
    override fun hdcWmUsed(): Int = this@chatProbe.hdcWmUsed()
    override fun hdcLtmUsed(): Int = this@chatProbe.hdcLtmUsed()
    override fun memoryCount(): Int = this@chatProbe.memoryCount()
    override fun memoryLabelForSerial(serial: Int): String =
        if (serial > 0) memoryLabel(serial - 1) else ""

    override fun teach(text: String): Int = this@chatProbe.teach(text)
    override fun save() = this@chatProbe.save()
    override fun setStimulus(text: String) = this@chatProbe.setStimulus(text)
    override fun step(steps: Int) = this@chatProbe.step(steps)
    override fun pdLtp(): Long = this@chatProbe.pdLtp()
    override fun pdLtd(): Long = this@chatProbe.pdLtd()
    override fun timestep(): Long = this@chatProbe.timestep()
}

/**
 * v0.6.9 — the localized sentences the reply policy quotes, moved out of
 * `ChatScreen` so [ChatTurnRunner] can run without a composition.
 */
fun chatReplyStrings(context: Context): ChatReplyStrings = object : ChatReplyStrings {
    override fun memoryReply(label: String): String =
        context.getString(R.string.chat_reply_memory, label)

    override fun learnedReply(fact: String): String =
        context.getString(R.string.chat_reply_learned, fact)

    override fun unknownNoMemory(): String = context.getString(R.string.chat_reply_unknown_empty)
    override fun unknown(): String = context.getString(R.string.chat_reply_unknown)
    override fun learningOff(): String = context.getString(R.string.chat_reply_learning_off)
}

/** v0.6.9 — Echo's reply and the clean fallback body the coordinator appends on a failure. */
fun chatSendStrings(context: Context): ChatSendStrings = object : ChatSendStrings {
    override fun echo(text: String): String = context.getString(R.string.chat_echo, text)
    override fun turnFailed(): String = context.getString(R.string.chat_reply_error)
}

/**
 * v0.6.9 — the production [ChatTurnRunner]: exactly the v0.6.8 two-half turn.
 *
 *  1. Engine half on [CoreWorker] inside [TeacherTurnFlow.chatTurn], so the
 *     teacher's `before` snapshot is pinned before this turn teaches and the
 *     reply is drafted from that recall;
 *  2. optional Qwen sentence outside `CoreWorker` (never waiting on a drain).
 *
 * The reply body is [ChatReply.text]; the engine ledger stays in
 * [ChatTurnFlow.PreparedTurn.detail] → [ChatTurnReply.meta].
 */
fun chatTurnRunner(
    core: SynapseCore,
    worker: CoreWorker,
    teacher: TeacherBridge?,
    replyModel: ChatReplyModel?,
    sentences: ChatReplyStrings,
): ChatTurnRunner = ChatTurnRunner { text ->
    val prepared = worker.withCore { coreNow ->
        TeacherTurnFlow.chatTurn(teacher, text) { before ->
            ChatTurnFlow.prepare(coreNow.chatProbe(), text, before, sentences)
        }
    }
    val reply = withContext(Dispatchers.IO) {
        ChatTurnFlow.finish(prepared, replyModel)
    }
    ChatTurnReply(
        text = reply.text,
        scorePpm = prepared.recall.scorePpm.coerceAtLeast(0),
        serial = prepared.recall.serial.coerceAtLeast(0),
        meta = prepared.detail,
    )
}
