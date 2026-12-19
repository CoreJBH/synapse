package com.corejbh.synapse.ui

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.corejbh.synapse.R
import com.corejbh.synapse.core.ChatMessage
import com.corejbh.synapse.core.ChatReplyModel
import com.corejbh.synapse.core.ChatReplyStrings
import com.corejbh.synapse.core.ChatStore
import com.corejbh.synapse.core.ChatTurnFlow
import com.corejbh.synapse.core.CoreWorker
import com.corejbh.synapse.core.SynapseCore
import com.corejbh.synapse.core.TeacherBridge
import com.corejbh.synapse.core.TeacherTurnFlow
import com.corejbh.synapse.core.chatProbe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The localized sentences the reply policy quotes; nothing here is a counter. */
private fun replyStrings(context: Context): ChatReplyStrings = object : ChatReplyStrings {
    override fun memoryReply(label: String): String =
        context.getString(R.string.chat_reply_memory, label)

    override fun learnedReply(fact: String): String =
        context.getString(R.string.chat_reply_learned, fact)

    override fun unknownNoMemory(): String = context.getString(R.string.chat_reply_unknown_empty)
    override fun unknown(): String = context.getString(R.string.chat_reply_unknown)
    override fun learningOff(): String = context.getString(R.string.chat_reply_learning_off)
}

@Composable
fun ChatScreen(
    core: SynapseCore,
    worker: CoreWorker,
    chat: ChatStore,
    teacher: TeacherBridge?,
    conversationId: String,
    modeSnn: Boolean,
    onModeChange: (Boolean) -> Unit,
    onOpenDrawer: () -> Unit,
    onNewConversation: () -> Unit,
    onUnavailable: () -> Unit,
    /** v0.6.8 — the optional on-device Qwen, tried briefly after the recall draft. */
    replyModel: ChatReplyModel? = null,
) {
    val context = LocalContext.current
    var input by remember { mutableStateOf("") }
    var messages by remember(conversationId) {
        mutableStateOf(chat.conversation(conversationId)?.messages ?: emptyList())
    }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    var sending by remember { mutableStateOf(false) }
    val sentences = remember(context) { replyStrings(context) }

    fun send() {
        if (sending) return
        val text = input.trim()
        if (text.isEmpty()) return
        val now = System.currentTimeMillis()
        chat.append(conversationId, ChatMessage(now, "user", text, timeMs = now))
        input = ""
        sending = true
        scope.launch {
            try {
                if (!modeSnn) {
                    // Echo mode: no core step, no learning — the line says so.
                    val at = maxOf(System.currentTimeMillis(), now + 1)
                    chat.append(
                        conversationId,
                        ChatMessage(at, "core", context.getString(R.string.chat_echo, text), timeMs = at),
                    )
                } else {
                    // 1) Engine half on CoreWorker: the teacher's `before` snapshot is
                    // pinned before this turn teaches (TeacherTurnFlow), the reply is
                    // drafted from that recall, and `teach` + `save` still happen —
                    // learning continues in the background, tied to no teacher queue.
                    val prepared = worker.withCore { coreNow ->
                        TeacherTurnFlow.chatTurn(teacher, text) { before ->
                            ChatTurnFlow.prepare(coreNow.chatProbe(), text, before, sentences)
                        }
                    }
                    // 2) Optional Qwen sentence, outside CoreWorker and never waiting on
                    // a teacher drain: LlamaTeacher.tryReply is tryLock + a 1.2 s native
                    // timeout, so a busy/loaded-elsewhere model falls back at once.
                    val reply = withContext(Dispatchers.IO) {
                        ChatTurnFlow.finish(prepared, replyModel)
                    }
                    val at = maxOf(System.currentTimeMillis(), now + 1)
                    chat.append(
                        conversationId,
                        ChatMessage(
                            id = at,
                            role = "core",
                            // The bubble body is natural language only. The engine
                            // ledger lives in `meta`, shown only when expanded.
                            text = reply.text,
                            scorePpm = prepared.recall.scorePpm.coerceAtLeast(0),
                            serial = prepared.recall.serial.coerceAtLeast(0),
                            timeMs = at,
                            meta = prepared.detail,
                        ),
                    )
                }
                messages = chat.conversation(conversationId)?.messages ?: messages
            } finally {
                sending = false
            }
        }
    }

    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) listState.animateScrollToItem(messages.size - 1)
    }

    Column(
        Modifier
            .fillMaxSize()
            // Edge to edge: the top bar clears the status bar and any cutout.
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top)),
    ) {
        TopBar(
            onDrawer = onOpenDrawer,
            chipLabel = if (modeSnn) stringResource(R.string.mode_snn) else stringResource(R.string.mode_echo),
            chipActive = modeSnn,
            onChip = { onModeChange(!modeSnn) },
            onNew = onNewConversation,
            onMenu = null,
        )

        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (messages.isEmpty()) {
                Column(
                    Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    NeuronMark(size = 96)
                    Spacer(Modifier.height(22.dp))
                    Text(
                        stringResource(R.string.status_empty),
                        color = SynapseCyan,
                        fontSize = 13.sp,
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "${core.version()} · offline",
                        color = SynapseMuted,
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize().padding(horizontal = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    item { Spacer(Modifier.height(6.dp)) }
                    items(messages, key = { it.id }) { message ->
                        MessageBubble(message)
                    }
                    item { Spacer(Modifier.height(10.dp)) }
                }
            }
        }

        // Status line + input sit above the tab bar and rise with the IME when
        // the keyboard opens. The bottom bar below owns the navigation-bar
        // inset, so this column only has to clear the keyboard.
        Column(
            Modifier
                .fillMaxWidth()
                .imePadding(),
        ) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 18.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "${core.version()} · t=${core.timestep()} · mem ${core.memoryCount()}/8 · " +
                        "WM ${core.hdcWmUsed()}/${core.hdcWmCap()} · " +
                        "LTM ${core.hdcLtmUsed()}/${core.hdcLtmCap()} · " +
                        "LTP ${groupDigits(core.pdLtp())} / LTD ${groupDigits(core.pdLtd())}",
                    color = SynapseMuted,
                    fontSize = 9.sp,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.weight(1f),
                )
            }

            PillInput(
                value = input,
                hint = stringResource(R.string.hint_input),
                onValueChange = { input = it },
                onSend = { send() },
                onUnavailable = onUnavailable,
            )
        }
    }
}

@Composable
private fun MessageBubble(message: ChatMessage) {
    val isUser = message.role == "user"
    var expanded by remember(message.id) { mutableStateOf(false) }
    Column(
        Modifier.fillMaxWidth(),
        horizontalAlignment = if (isUser) Alignment.End else Alignment.Start,
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start) {
            Box(
                Modifier
                    .widthIn(max = 320.dp)
                    .background(
                        if (isUser) SynapseCyanDim.copy(alpha = 0.30f) else SynapsePanel,
                        RoundedCornerShape(14.dp),
                    )
                    .padding(horizontal = 13.dp, vertical = 9.dp),
            ) {
                // v0.6.8: `message.text` is the natural-language reply only; the
                // engine ledger (`message.meta`) is a separate, collapsed detail.
                Text(
                    message.text,
                    color = if (isUser) SynapseText else SynapseCyan,
                    fontSize = if (isUser) 14.sp else 12.sp,
                    fontFamily = if (isUser) FontFamily.Default else FontFamily.Monospace,
                )
            }
        }
        if (!isUser && message.meta.isNotBlank()) {
            Row(
                Modifier
                    .padding(start = 4.dp, top = 2.dp)
                    .clickable { expanded = !expanded },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    (if (expanded) "▾ " else "▸ ") + stringResource(R.string.chat_details),
                    color = SynapseMuted,
                    fontSize = 9.sp,
                    fontFamily = FontFamily.Monospace,
                )
            }
            if (expanded) {
                Text(
                    message.meta,
                    color = SynapseMuted,
                    fontSize = 9.sp,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.padding(start = 4.dp, top = 2.dp, end = 8.dp, bottom = 2.dp),
                )
            }
        }
    }
}
