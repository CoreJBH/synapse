package com.corejbh.synapse.ui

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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.corejbh.synapse.R
import com.corejbh.synapse.core.BufferLayout
import com.corejbh.synapse.core.ChatMessage
import com.corejbh.synapse.core.ChatSendCoordinator
import com.corejbh.synapse.core.ChatStore
import com.corejbh.synapse.core.SynapseCore

/**
 * v0.6.9 — Chat is only the view of [ChatStore] + [ChatSendCoordinator].
 *
 * It no longer runs the send coroutine itself: the coordinator lives on
 * `SynapseApplication`, appends the user bubble synchronously (bumping
 * `revision`, which refreshes [messages] at once), and finishes the turn on the
 * application scope. Leaving Chat (`Chat → Lab → Chat`) unmounts this
 * composable, but the reply still lands in the store and is read back the
 * moment Chat returns; `sending` comes from the same coordinator, so it stays
 * accurate across the remount.
 */
@Composable
fun ChatScreen(
    core: SynapseCore,
    chat: ChatStore,
    coordinator: ChatSendCoordinator,
    conversationId: String,
    modeSnn: Boolean,
    onModeChange: (Boolean) -> Unit,
    onOpenDrawer: () -> Unit,
    onNewConversation: () -> Unit,
    onUnavailable: () -> Unit,
) {
    var input by remember { mutableStateOf("") }
    val revision by coordinator.revision.collectAsState()
    val sendingIds by coordinator.sending.collectAsState()
    val sending = conversationId in sendingIds
    val messages = remember(conversationId, revision) {
        chat.conversation(conversationId)?.messages ?: emptyList()
    }
    val listState = rememberLazyListState()

    fun send() {
        if (sending) return
        val text = input.trim()
        if (text.isEmpty()) return
        // The user bubble is appended to ChatStore (and revision bumped) before
        // this returns, so the bubble shows immediately; the turn runs on the
        // coordinator's application scope.
        if (coordinator.send(conversationId, text, modeSnn)) {
            input = ""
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

        // The first screen says it when the phone's AI is missing, on its way or broken.
        ModelPanel(Modifier.padding(horizontal = 14.dp, vertical = 6.dp), onlyWhenNeeded = true)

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
                    "${core.version()} · t=${core.timestep()} · mem ${core.memoryCount()}/${BufferLayout.NET_MEMORIES} · " +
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
