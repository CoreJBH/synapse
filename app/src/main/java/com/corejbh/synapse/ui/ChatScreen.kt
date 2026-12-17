package com.corejbh.synapse.ui

import androidx.compose.foundation.background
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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.corejbh.synapse.R
import com.corejbh.synapse.core.ChatMessage
import com.corejbh.synapse.core.ChatStore
import com.corejbh.synapse.core.CoreWorker
import com.corejbh.synapse.core.SynapseCore
import com.corejbh.synapse.core.TeacherBridge
import com.corejbh.synapse.core.TeacherTurnFlow
import kotlinx.coroutines.launch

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
) {
    val context = LocalContext.current
    var input by remember { mutableStateOf("") }
    var messages by remember(conversationId) {
        mutableStateOf(chat.conversation(conversationId)?.messages ?: emptyList())
    }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    var sending by remember { mutableStateOf(false) }

    // Kept as a local function of the composable so the strings and the mode
    // stay exactly where the screen already reads them.
    fun replyFor(core: SynapseCore, text: String, now: Long): ChatMessage {
        core.setStimulus(text)
        core.step(24)
        return when {
            !modeSnn -> ChatMessage(
                now + 1, "core", context.getString(R.string.chat_echo, text)
            )
            !core.learningEnabled() -> ChatMessage(
                now + 1, "core", context.getString(R.string.chat_learning_off)
            )
            else -> {
                val serial = core.teach(text)
                core.save()
                // `matched`/`score` are from the recall `TeacherTurnFlow` pinned
                // immediately before this teach — what the engine matched for this
                // cue *before* learning it. (Read after `teach`, they used to be
                // whatever some earlier recall had left behind.)
                val matched = core.lastSerial()
                val score = core.lastRecallScorePpm()
                val builder = StringBuilder()
                if (serial > 0) {
                    builder.append(
                        context.getString(R.string.chat_learn, serial, core.pdLtp(), core.pdLtd())
                    )
                } else {
                    builder.append(context.getString(R.string.chat_learning_off))
                }
                builder.append('\n')
                if (matched > 0) {
                    builder.append(
                        context.getString(
                            R.string.chat_match, matched, core.memoryLabel(matched - 1)
                        )
                    )
                } else {
                    builder.append(context.getString(R.string.chat_no_match))
                }
                builder.append('\n').append(
                    context.getString(
                        R.string.chat_score,
                        ppmToString(score),
                        ppmToString(core.lastSnnPpm()),
                        ppmToString(core.lastHdcPpm()),
                    )
                )
                // Stage 1: what the LifeHD 2-tier store did with this text.
                val tier = core.hdcLastTier()
                builder.append('\n')
                if (tier > 0) {
                    builder.append(
                        context.getString(
                            R.string.chat_hdc_match,
                            if (tier == 2) "LTM" else "WM",
                            signedPpmToString(core.hdcLastMaxPpm()),
                            core.hdcMatchLabel(),
                        )
                    )
                } else {
                    builder.append(context.getString(R.string.chat_hdc_none))
                }
                ChatMessage(now + 1, "core", builder.toString(), score, matched)
            }
        }
    }

    fun send() {
        if (sending) return
        val text = input.trim()
        if (text.isEmpty()) return
        val now = System.currentTimeMillis()
        chat.append(conversationId, ChatMessage(now, "user", text, timeMs = now))
        input = ""
        sending = true
        scope.launch {
            // One worker for the whole turn: the native engine is stepped and
            // taught here, never on the UI thread and never beside the
            // background learner.
            //
            // Stage B (fix pass): the teacher bridge is driven by
            // [TeacherTurnFlow], which pins the `before` snapshot *before* this
            // turn teaches and only then queues the case. Taking the snapshot
            // after `core.teach` recorded the answer the turn itself had just
            // taught, which made every `before` a copy of the fact (Kaya's
            // finding ①). The same call classifies the turn, so a question no
            // longer becomes a `USER_EXPLICIT` fact and a plain statement still
            // gives the teacher a reference to judge (finding ②).
            val reply: ChatMessage = worker.withCore { core ->
                TeacherTurnFlow.chatTurn(teacher.takeIf { modeSnn }, text) {
                    replyFor(core, text, now)
                }
            }
            chat.append(conversationId, reply)
            messages = chat.conversation(conversationId)?.messages ?: messages
            sending = false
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
            Text(
                message.text,
                color = if (isUser) SynapseText else SynapseCyan,
                fontSize = if (isUser) 14.sp else 12.sp,
                fontFamily = if (isUser) FontFamily.Default else FontFamily.Monospace,
                textAlign = if (isUser) TextAlign.Start else TextAlign.Start,
            )
        }
    }
}
