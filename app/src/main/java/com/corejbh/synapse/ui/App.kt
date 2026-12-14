package com.corejbh.synapse.ui

import android.os.Build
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
import com.corejbh.synapse.BuildConfig
import com.corejbh.synapse.R
import com.corejbh.synapse.SynapseApplication
import com.corejbh.synapse.core.AutoRunMeta
import com.corejbh.synapse.core.AutoRunRunner
import com.corejbh.synapse.core.ChatStore
import com.corejbh.synapse.core.CoreWorker
import com.corejbh.synapse.core.Fixtures
import com.corejbh.synapse.core.formatAutoRunLog
import com.corejbh.synapse.core.Conversation
import com.corejbh.synapse.core.SynapseCore
import kotlinx.coroutines.launch
import java.io.File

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
    val app = context.applicationContext as SynapseApplication
    val worker: CoreWorker = app.worker
    val autoRun = remember { AutoRunUi() }

    fun unavailable() {
        Toast.makeText(context, comingSoon, Toast.LENGTH_SHORT).show()
    }

    // One tap: teach → recall → native gates (Stage 0/1/2) → order separation →
    // bench, then two log files. Runs on the single core worker, so the UI and
    // the background loop stay responsive and cannot race it.
    fun startAutoRun() {
        if (autoRun.running) return
        autoRun.running = true
        autoRun.copied = false
        autoRun.log = ""
        autoRun.logPath = ""
        autoRun.report = null
        autoRun.steps = emptyList()
        scope.launch {
            val meta = AutoRunMeta(
                appId = context.packageName,
                versionName = BuildConfig.VERSION_NAME,
                versionCode = BuildConfig.VERSION_CODE.toLong(),
                device = "${Build.MANUFACTURER} ${Build.MODEL}",
                sdk = Build.VERSION.SDK_INT,
                stateFileBytes = { File(context.filesDir, "snn_state.bin").length().toInt() },
            )
            val runner = AutoRunRunner(
                worker = worker,
                meta = meta,
                thermalSample = { SynapseApplication.sampleThermal(context) },
            )
            val fixture = context.getString(R.string.lab_fixture)
            val report = try {
                runner.run(
                    onStep = { step ->
                        autoRun.steps = (autoRun.steps.filterNot { it.index == step.index } + step)
                            .sortedBy { it.index }
                    },
                    fixture = fixture,
                    cues = Fixtures.cues,
                )
            } catch (t: Throwable) {
                null
            }
            if (report != null) {
                val text = formatAutoRunLog(report)
                val logFile = File(context.filesDir, "auto_run.log")
                runCatching { logFile.writeText(text) }
                runCatching {
                    File(context.filesDir, "bench.log").writeText(
                        text.substringAfter("[4] BENCH").substringBefore("[5]")
                    )
                }
                autoRun.report = report
                autoRun.log = text
                autoRun.logPath = context.getString(R.string.auto_run_saved, logFile.absolutePath)
            }
            autoRun.running = false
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
                    onAutoRun = {
                        screen = Screen.Lab
                        scope.launch { drawerState.close() }
                        startAutoRun()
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
                    worker = worker,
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
                    worker = worker,
                    onOpenDrawer = { scope.launch { drawerState.open() } },
                )
                Screen.Lab -> LabScreen(
                    core = core,
                    worker = worker,
                    autoRun = autoRun,
                    deviceId = app.deviceId,
                    onAutoRun = { startAutoRun() },
                    onOpenDrawer = { scope.launch { drawerState.open() } },
                )
                Screen.Bench -> BenchScreen(
                    core = core,
                    worker = worker,
                    autoRun = autoRun,
                    onAutoRun = {
                        screen = Screen.Lab
                        startAutoRun()
                    },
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
    onAutoRun: () -> Unit,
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
        // One tap from anywhere: starts the run and lands on Lab where the
        // progress, the log and the Copy button are.
        DrawerItem(stringResource(R.string.drawer_auto_run), selected = false) {
            onAutoRun()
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
