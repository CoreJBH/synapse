package com.corejbh.synapse.ui

import android.app.Activity
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import com.corejbh.synapse.SynapseApplication
import com.corejbh.synapse.bg.NotificationStatus
import com.corejbh.synapse.core.AutoRunGate
import com.corejbh.synapse.core.AutoRunHostMode
import com.corejbh.synapse.core.ChatStore
import com.corejbh.synapse.core.Conversation
import com.corejbh.synapse.core.CoreWorker
import com.corejbh.synapse.core.SynapseCore
import kotlinx.coroutines.launch

/**
 * Exactly two top-level destinations. Brain, Bench and Auto Run are not screens
 * of their own any more: they are the four cards inside [Screen.Lab].
 */
enum class Screen { Chat, Lab }

@Composable
fun SynapseApp(
    core: SynapseCore,
    chat: ChatStore,
    /**
     * Puts the real `POST_NOTIFICATIONS` dialog up (Android 13+) and reports the
     * answer, so a caller can act **after** the user decided.
     */
    onRequestNotifications: (onResult: (Boolean) -> Unit) -> Unit = { onResult -> onResult(false) },
) {
    var screen by remember { mutableStateOf(Screen.Chat) }
    var conversationId by remember {
        mutableStateOf(chat.conversations().firstOrNull()?.id ?: chat.newConversation().id)
    }
    var modeSnn by remember { mutableStateOf(true) }
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val comingSoon = stringResource(R.string.coming_soon)
    val app = context.applicationContext as SynapseApplication
    val worker: CoreWorker = app.worker
    // The run lives on the application (and the foreground service), not on this
    // composition: swiping the app away during a run must not cancel it.
    val autoRun = app.autoRun
    // v0.6.9: Chat sends also live on the application, so Chat → Lab → Chat
    // (which unmounts ChatScreen) cannot cancel an in-flight turn.
    val chatSends = app.chatSends

    fun unavailable() {
        Toast.makeText(context, comingSoon, Toast.LENGTH_SHORT).show()
    }

    // One tap: ask for the notification permission if it is still askable, then
    // teach → recall → native gates → bench under the foreground card. The ask
    // comes first on purpose, and the **answer is used**: a run only borrows the
    // foreground service when the result is a grant and [NotificationGate] sees a
    // card-capable app / channel. A denied or blocked phone runs unhosted and the
    // panel says so, instead of posting a card the system suppresses and calling
    // itself hosted.
    fun startAutoRun() {
        onRequestNotifications { granted ->
            val access = NotificationStatus.read(context, context as? Activity)
            val mode = AutoRunGate.hostMode(granted, access)
            // The panel line alone can be missed on a fast run, so the tap says it
            // once as well: no card, and what that costs.
            if (mode == AutoRunHostMode.UNHOSTED_NO_CARD) {
                Toast.makeText(context, R.string.bg_run_unhosted_warning, Toast.LENGTH_LONG).show()
            }
            autoRun.start(mode)
        }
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
                    currentConversation = conversationId,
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
        Column(Modifier.fillMaxSize().background(SynapseBlack)) {
            Box(Modifier.weight(1f).fillMaxWidth()) {
                when (screen) {
                    Screen.Chat -> ChatScreen(
                        core = core,
                        chat = chat,
                        coordinator = chatSends,
                        conversationId = conversationId,
                        modeSnn = modeSnn,
                        onModeChange = { modeSnn = it },
                        onOpenDrawer = { scope.launch { drawerState.open() } },
                        onNewConversation = {
                            conversationId = chat.newConversation().id
                        },
                        onUnavailable = ::unavailable,
                    )
                    Screen.Lab -> LabScreen(
                        core = core,
                        worker = worker,
                        autoRun = autoRun,
                        teacher = app.teacher,
                        learningScore = app.learningScore,
                        learningRoom = app.learningRoom,
                        deviceId = app.deviceId,
                        onAutoRun = { startAutoRun() },
                        onOpenDrawer = { scope.launch { drawerState.open() } },
                        onRequestNotifications = onRequestNotifications,
                    )
                }
            }
            BottomTabBar(
                tabs = listOf(
                    Glyph.Bubble to stringResource(R.string.tab_chat),
                    Glyph.Flask to stringResource(R.string.tab_lab),
                ),
                selected = if (screen == Screen.Chat) 0 else 1,
                onSelect = { index -> screen = if (index == 0) Screen.Chat else Screen.Lab },
            )
        }
    }
}

/**
 * The drawer is conversation history only — the two destinations live in the
 * bottom bar, so nothing here navigates to Brain, Bench or Auto Run.
 */
@Composable
private fun DrawerBody(
    core: SynapseCore,
    chat: ChatStore,
    currentConversation: String,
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
            Spacer(Modifier.weight(1f))
        } else {
            LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                items(conversations, key = { it.id }) { conv ->
                    ConversationRow(
                        conv = conv,
                        selected = conv.id == currentConversation,
                        onClick = { onOpenConversation(conv.id) },
                        onDelete = { onDeleteConversation(conv.id) },
                    )
                }
            }
        }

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
