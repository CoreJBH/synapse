package com.corejbh.synapse.ui

import android.widget.Toast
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
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.Text
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.corejbh.synapse.R
import com.corejbh.synapse.core.ChatStore
import com.corejbh.synapse.core.Conversation
import com.corejbh.synapse.core.SynapseCore
import kotlinx.coroutines.launch

enum class Screen { Chat, Brain, Lab, Bench }

@Composable
fun SynapseApp(core: SynapseCore, chat: ChatStore) {
    var screen by remember { mutableStateOf(Screen.Chat) }
    var conversationId by remember {
        mutableStateOf(chat.conversations().firstOrNull()?.id ?: chat.newConversation().id)
    }
    var modeSnn by remember { mutableStateOf(true) }
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val comingSoon = stringResource(R.string.coming_soon)

    fun unavailable() {
        Toast.makeText(context, comingSoon, Toast.LENGTH_SHORT).show()
    }

    ModalNavigationDrawer(
        drawerState = drawerState,
        drawerContent = {
            ModalDrawerSheet(
                modifier = Modifier.width(302.dp),
                drawerContainerColor = SynapseBlack,
                drawerContentColor = SynapseText,
                // The sheet owns its own insets: status bar + cutout on top,
                // navigation bar at the bottom, so the drawer body never runs
                // under either one.
                windowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Vertical),
            ) {
                DrawerBody(
                    core = core,
                    chat = chat,
                    currentScreen = screen,
                    currentConversation = conversationId,
                    onNavigate = { target ->
                        screen = target
                        scope.launch { drawerState.close() }
                    },
                    onOpenConversation = { id ->
                        conversationId = id
                        screen = Screen.Chat
                        scope.launch { drawerState.close() }
                    },
                    onNewConversation = {
                        conversationId = chat.newConversation().id
                        screen = Screen.Chat
                        scope.launch { drawerState.close() }
                    },
                    onDeleteConversation = { id ->
                        chat.delete(id)
                        if (conversationId == id) {
                            conversationId =
                                chat.conversations().firstOrNull()?.id ?: chat.newConversation().id
                        }
                    },
                )
            }
        },
    ) {
        Box(Modifier.fillMaxSize().background(SynapseBlack)) {
            when (screen) {
                Screen.Chat -> ChatScreen(
                    core = core,
                    chat = chat,
                    conversationId = conversationId,
                    modeSnn = modeSnn,
                    onModeChange = { modeSnn = it },
                    onOpenDrawer = { scope.launch { drawerState.open() } },
                    onNewConversation = {
                        conversationId = chat.newConversation().id
                    },
                    onUnavailable = ::unavailable,
                    onMenu = {
                        conversationId = chat.newConversation().id
                    },
                )
                Screen.Brain -> BrainScreen(
                    core = core,
                    onOpenDrawer = { scope.launch { drawerState.open() } },
                )
                Screen.Lab -> LabScreen(
                    core = core,
                    onOpenDrawer = { scope.launch { drawerState.open() } },
                )
                Screen.Bench -> BenchScreen(
                    core = core,
                    onOpenDrawer = { scope.launch { drawerState.open() } },
                )
            }
        }
    }
}

@Composable
private fun DrawerBody(
    core: SynapseCore,
    chat: ChatStore,
    currentScreen: Screen,
    currentConversation: String,
    onNavigate: (Screen) -> Unit,
    onOpenConversation: (String) -> Unit,
    onNewConversation: () -> Unit,
    onDeleteConversation: (String) -> Unit,
) {
    Column(Modifier.fillMaxSize().padding(horizontal = 14.dp, vertical = 18.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            NeuronMark(size = 34)
            Spacer(Modifier.width(10.dp))
            Column {
                Text("SYNAPSE", color = SynapseCyan, fontSize = 16.sp, fontFamily = FontFamily.Monospace)
                Text(
                    stringResource(R.string.badge_no_llm),
                    color = SynapseMuted,
                    fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }

        Spacer(Modifier.height(18.dp))
        DrawerItem(stringResource(R.string.drawer_chat), currentScreen == Screen.Chat) {
            onNavigate(Screen.Chat)
        }
        DrawerItem(stringResource(R.string.drawer_brain), currentScreen == Screen.Brain) {
            onNavigate(Screen.Brain)
        }
        DrawerItem(stringResource(R.string.drawer_lab), currentScreen == Screen.Lab) {
            onNavigate(Screen.Lab)
        }
        DrawerItem(stringResource(R.string.drawer_bench), currentScreen == Screen.Bench) {
            onNavigate(Screen.Bench)
        }

        HorizontalDivider(Modifier.padding(vertical = 12.dp), color = SynapseCyanDim)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(R.string.drawer_history),
                color = SynapseMuted,
                fontSize = 10.sp,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier.weight(1f),
            )
            Box(Modifier.size(28.dp).clickable(onClick = onNewConversation), Alignment.Center) {
                GlyphIcon(Glyph.Plus, tint = SynapseCyan, size = 16)
            }
        }

        val conversations = chat.conversations()
        if (conversations.isEmpty()) {
            Text(
                stringResource(R.string.drawer_empty_history),
                color = SynapseMuted,
                fontSize = 12.sp,
                modifier = Modifier.padding(vertical = 10.dp),
            )
        } else {
            LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                items(conversations, key = { it.id }) { conv ->
                    ConversationRow(
                        conv = conv,
                        selected = conv.id == currentConversation && currentScreen == Screen.Chat,
                        onClick = { onOpenConversation(conv.id) },
                        onDelete = { onDeleteConversation(conv.id) },
                    )
                }
            }
        }

        if (conversations.isEmpty()) Spacer(Modifier.weight(1f))

        HorizontalDivider(Modifier.padding(vertical = 10.dp), color = SynapseCyanDim)
        Text(
            stringResource(R.string.drawer_footer),
            color = SynapseMuted,
            fontSize = 9.sp,
            fontFamily = FontFamily.Monospace,
        )
        Text(
            "seed ${core.seed()} · t=${core.timestep()} · ${core.bufferBytes()} B",
            color = SynapseMuted,
            fontSize = 9.sp,
            fontFamily = FontFamily.Monospace,
        )
    }
}

@Composable
private fun DrawerItem(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 3.dp)
            .background(if (selected) SynapseCyanDim.copy(alpha = 0.30f) else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        GlyphIcon(Glyph.Dot, tint = if (selected) SynapseCyan else SynapseMuted, size = 10)
        Text(
            label,
            color = if (selected) SynapseText else SynapseMuted,
            fontSize = 14.sp,
        )
    }
}

@Composable
private fun ConversationRow(
    conv: Conversation,
    selected: Boolean,
    onClick: () -> Unit,
    onDelete: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp)
            .background(if (selected) SynapseCyanDim.copy(alpha = 0.22f) else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(start = 8.dp, end = 2.dp, top = 9.dp, bottom = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                conv.title.ifBlank { stringResource(R.string.new_chat_title) },
                color = if (selected) SynapseText else SynapseMuted,
                fontSize = 13.sp,
                maxLines = 1,
            )
            Text(
                "${conv.messages.size} · t=${conv.updatedAt % 100000}",
                color = SynapseMuted,
                fontSize = 9.sp,
                fontFamily = FontFamily.Monospace,
            )
        }
        Box(Modifier.size(28.dp).clickable(onClick = onDelete), Alignment.Center) {
            GlyphIcon(Glyph.Cross, tint = SynapseMuted, size = 12)
        }
    }
}
