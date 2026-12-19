package com.corejbh.synapse.ui

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.corejbh.synapse.AutoRunHost
import com.corejbh.synapse.R
import com.corejbh.synapse.SynapseApplication
import com.corejbh.synapse.core.BufferLayout
import com.corejbh.synapse.core.CoreWorker
import com.corejbh.synapse.core.EngineMutations
import com.corejbh.synapse.core.FileStateStore
import com.corejbh.synapse.core.Fixtures
import com.corejbh.synapse.core.GateResult
import com.corejbh.synapse.core.LearningRoomBoard
import com.corejbh.synapse.core.LearningRoomManager
import com.corejbh.synapse.core.LearningScoreBoard
import com.corejbh.synapse.core.LearningScoreFormat
import com.corejbh.synapse.core.LearningScoreManager
import com.corejbh.synapse.core.LearningScoreSchema
import com.corejbh.synapse.core.LearningSubScore
import com.corejbh.synapse.core.SynapseCore
import com.corejbh.synapse.core.TeacherBridge
import com.corejbh.synapse.core.TeacherLiveStatus
import com.corejbh.synapse.core.formatTempC
import com.corejbh.synapse.teacher.DownloadErrorKind
import com.corejbh.synapse.teacher.DownloadState
import com.corejbh.synapse.teacher.QwenModel
import com.corejbh.synapse.teacher.TeacherEngineState
import com.corejbh.synapse.teacher.describeBytes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** Bench card state (kept out of composition so the numbers survive a tab). */
private class BenchUi {
    var p50 by mutableStateOf(0L)
    var p95 by mutableStateOf(0L)
    var heapMb by mutableStateOf(0L)
    var hashes by mutableStateOf("")
    var running by mutableStateOf(false)
    var thermalStart by mutableStateOf(-1)
    var thermalEnd by mutableStateOf(-1)
    var batteryStart by mutableStateOf(Float.NaN)
    var batteryEnd by mutableStateOf(Float.NaN)
    var throttled by mutableStateOf(false)
    var note by mutableStateOf("")
}

/**
 * The one Lab screen: four numbered cards on a single scroll.
 *
 *  ① Auto Run & background learning
 *  ② Brain state summary (raw registers behind the expand row)
 *  ③ Bench & gates (the old Bench tab and the old Lab tab merged — one of each
 *     control, no duplicates)
 *  ④ Two-phone sync (SYNSYNC1)
 *
 * Brain, Bench and Auto Run are no longer destinations of their own.
 */
@Composable
fun LabScreen(
    core: SynapseCore,
    worker: CoreWorker,
    autoRun: AutoRunHost,
    teacher: TeacherBridge,
    learningScore: LearningScoreManager,
    learningRoom: LearningRoomManager,
    deviceId: String,
    onAutoRun: () -> Unit,
    onOpenDrawer: () -> Unit,
    onRequestNotifications: (onResult: (Boolean) -> Unit) -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember { FileStateStore(context) }
    val bench = remember { BenchUi() }

    var learning by remember { mutableStateOf(core.learningEnabled()) }
    var busy by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf("") }
    var gate by remember { mutableStateOf<GateResult?>(null) }
    var brainExpanded by remember { mutableStateOf(false) }
    var pulse by remember { mutableStateOf(0) }
    var sample by remember { mutableStateOf(SynapseApplication.sampleThermal(context)) }
    // The saved blob is ~600 KB: read its size when something wrote it, never on
    // a recomposition.
    var stateBytes by remember { mutableStateOf(0) }
    fun refreshStateBytes() {
        stateBytes = store.read()?.size ?: 0
    }
    LaunchedEffect(Unit) { refreshStateBytes() }

    // One tick for the whole screen: the summary card and the thermal badge stay
    // live without any section stepping the engine on its own.
    LaunchedEffect(Unit) {
        while (true) {
            delay(1000)
            pulse += 1
            sample = SynapseApplication.sampleThermal(context)
        }
    }

    fun runGate() {
        if (busy) return
        busy = true
        scope.launch {
            // The native suite resets and teaches on its own: an engine move the
            // teacher bridge has to hear about (HANDOFF §2h ⑥), or an older batch
            // could restore its checkpoint over it.
            val g = worker.withCore { c -> EngineMutations.announce(teacher) { c.runGate() } }
            worker.withCore { it.setLearningEnabled(learning) }
            gate = g
            note = context.getString(R.string.lab_gate_done)
            busy = false
        }
    }

    fun measure() {
        if (bench.running) return
        bench.running = true
        bench.thermalStart = thermalLevel(context)
        bench.batteryStart = batteryTempC(context)
        scope.launch {
            val fixture = context.getString(R.string.lab_fixture)
            val result = worker.withCore { c ->
                // Bench resets the engine and teaches the fixture three times, so
                // the bridge is told once, around the whole measurement.
                EngineMutations.announce(teacher) {
                    c.setStimulus("benchmark input vector")
                    val samples = LongArray(100)
                    for (i in 0 until 100) {
                        val t0 = System.nanoTime()
                        c.step(100)
                        samples[i] = System.nanoTime() - t0
                    }
                    samples.sort()
                    val h = StringBuilder()
                    for (i in 0 until 3) {
                        c.reset()
                        c.teach(fixture)
                        c.step(500)
                        h.append(java.lang.Long.toHexString(c.stateHash()))
                            .append(if (i < 2) " · " else "")
                    }
                    Triple(samples[49] / 1000, samples[94] / 1000, h.toString())
                }
            }
            bench.p50 = result.first
            bench.p95 = result.second
            bench.hashes = result.third
            bench.thermalEnd = thermalLevel(context)
            bench.batteryEnd = batteryTempC(context)
            bench.throttled = (bench.thermalEnd >= 0 && bench.thermalEnd != bench.thermalStart &&
                bench.thermalEnd >= PowerManager.THERMAL_STATUS_MODERATE) ||
                (!bench.batteryEnd.isNaN() && !bench.batteryStart.isNaN() &&
                    bench.batteryEnd - bench.batteryStart >= 2f)
            val runtime = Runtime.getRuntime()
            bench.heapMb = (runtime.totalMemory() - runtime.freeMemory()) / (1024 * 1024)
            bench.running = false
        }
    }

    fun saveBenchLog() {
        val file = File(context.filesDir, "bench.log")
        val text = buildString {
            appendLine("Synapse SNN/HDC/LSM v0.4 bench")
            appendLine("device=${Build.MANUFACTURER} ${Build.MODEL} sdk=${Build.VERSION.SDK_INT}")
            appendLine("step100 p50=${bench.p50}us p95=${bench.p95}us")
            appendLine("heapUsed=${bench.heapMb}MB")
            appendLine("thermal start=${bench.thermalStart} end=${bench.thermalEnd} throttled=${bench.throttled}")
            appendLine("batteryTemp start=${formatTempC(bench.batteryStart)} end=${formatTempC(bench.batteryEnd)}")
            appendLine("hashes=${bench.hashes}")
            appendLine("timestep=${core.timestep()} dropped=${core.droppedEvents()} saturations=${core.saturations()}")
            appendLine("buffer=${core.bufferBytes()}B seed=${core.seed()}")
            appendLine(
                "hdc wm=${core.hdcWmUsed()}/${core.hdcWmCap()} " +
                    "ltm=${core.hdcLtmUsed()}/${core.hdcLtmCap()} " +
                    "prom=${core.hdcPromotions()} evict=${core.hdcEvictions()} " +
                    "ram=${core.hdcRamBytes()}B"
            )
            appendLine(
                "reservoir neurons=${core.resNeurons()} synapses=${core.resSynapses()} " +
                    "rate=${core.resMeanRatePpm()}ppm rho=${core.resRhoPpm()}ppm " +
                    "ei=${core.resEiRatioQ8()} arena=${core.resArenaBytes()}B " +
                    "steps=${core.resTotalSteps()} stepUs=${core.resStepUs()} " +
                    "vectorPathNeon=${core.resVectorPathNeon()} dotKernel=${core.dotKernel()}"
            )
        }
        runCatching { file.writeText(text) }
        bench.note = context.getString(R.string.bench_log_saved, file.absolutePath)
    }

    Column(
        Modifier
            .fillMaxSize()
            // Edge to edge: the top bar clears the status bar and any cutout.
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top)),
    ) {
        TopBar(
            onDrawer = onOpenDrawer,
            chipLabel = if (learning) stringResource(R.string.lab_learning_on)
            else stringResource(R.string.lab_learning_off),
            chipActive = learning,
            onChip = {
                learning = !learning
                scope.launch { worker.withCore { it.setLearningEnabled(learning) } }
            },
            onNew = null,
            onMenu = null,
        )

        Column(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                // The bottom tab bar below owns the navigation-bar inset.
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 12.dp),
        ) {
            // ------------------------------------- 00 Learning Score (v0.7.0)
            // The top card: the uncapped composite, the fixed-anchor trend, the
            // rotating generalization set and the five sub-scores (`%`, n, time /
            // 측정 중). `지금 평가` runs one evaluation read-only (originTag=EVAL).
            LabCard(
                index = "00",
                title = stringResource(R.string.learning_score_title),
                subtitle = stringResource(R.string.learning_score_sub),
            ) {
                LearningScoreCard(manager = learningScore)
            }

            // ---------------------------------------------- ① Auto Run + BGL
            LabCard(
                index = "01",
                title = stringResource(R.string.lab_card_auto_run),
                subtitle = stringResource(R.string.auto_run_subtitle),
            ) {
                AutoRunPanel(
                    host = autoRun,
                    onRun = onAutoRun,
                    environment = stringResource(
                        R.string.auto_run_env,
                        sample.thermalName,
                        "${formatTempC(sample.batteryTempC)} °C",
                        sample.batteryLevelPct,
                    ),
                    onRequestNotifications = onRequestNotifications,
                )
                Spacer(Modifier.height(14.dp))
                TeacherBlock(teacher = teacher, worker = worker, pulse = pulse)
            }

            // ------------------------------------------------- ② Brain state
            LabCard(
                index = "02",
                title = stringResource(R.string.lab_card_brain),
                subtitle = stringResource(R.string.lab_card_brain_sub),
            ) {
                BrainSection(
                    core = core,
                    worker = worker,
                    teacher = teacher,
                    expanded = brainExpanded,
                    onToggleExpanded = { brainExpanded = !brainExpanded },
                    pulse = pulse,
                )
            }

            // ---------------------------------------------- ③ Bench & gates
            LabCard(
                index = "03",
                title = stringResource(R.string.lab_card_bench),
                subtitle = stringResource(R.string.lab_card_bench_sub),
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    LabButton(stringResource(R.string.bench_run), !bench.running) { measure() }
                    LabButton(stringResource(R.string.bench_save)) { saveBenchLog() }
                }

                SectionLabel(stringResource(R.string.bench_latency))
                KeyValueRow(
                    "step(100) × 100",
                    if (bench.p50 == 0L) "—" else "p50 ${bench.p50} µs · p95 ${bench.p95} µs",
                )
                KeyValueRow(stringResource(R.string.bench_ram), "${bench.heapMb} MB")
                KeyValueRow(
                    stringResource(R.string.bench_thermal),
                    if (bench.thermalStart < 0) "—" else "start ${bench.thermalStart} → end ${bench.thermalEnd}",
                )
                KeyValueRow(
                    stringResource(R.string.bench_battery),
                    "${formatTempC(bench.batteryStart)} → ${formatTempC(bench.batteryEnd)}",
                )
                KeyValueRow(
                    stringResource(R.string.bench_throttle),
                    if (bench.throttled) "yes" else "no",
                    bench.throttled,
                )

                SectionLabel(stringResource(R.string.bench_repro))
                Text(
                    bench.hashes.ifEmpty { "—" },
                    color = SynapseText,
                    fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace,
                )

                SectionLabel(stringResource(R.string.bench_zero))
                KeyValueRow("timestep", groupDigits(core.timestep()))
                KeyValueRow("droppedEvents", "${core.droppedEvents()}", core.droppedEvents() > 0)
                KeyValueRow("ringWraps", groupDigits(core.ringWraps()))
                KeyValueRow("saturations", "${core.saturations()}", core.saturations() > 0)
                KeyValueRow("LTP / LTD", "${groupDigits(core.pdLtp())} / ${groupDigits(core.pdLtd())}")

                SectionLabel(stringResource(R.string.bench_overflow))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    LabButton(stringResource(R.string.bench_overflow_run)) {
                        scope.launch {
                            // The probe pushes past the event ring, so the engine
                            // counters moved even though nothing was learned.
                            val coreDropped = worker.withCore { c ->
                                EngineMutations.announce(teacher) { c.overflowTest(1024 + 777) }
                            }
                            val bufferDropped = core.droppedEvents()
                            bench.note = "core=$coreDropped buffer=$bufferDropped"
                        }
                    }
                }
                if (bench.note.isNotEmpty()) {
                    Text(
                        bench.note,
                        color = SynapseCyan,
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                }

                // ---- the gate suite (the old Lab tab, once, here) -----------
                SectionLabel(stringResource(R.string.lab_title))
                Text(
                    stringResource(R.string.lab_subtitle),
                    color = SynapseMuted,
                    fontSize = 10.sp,
                    modifier = Modifier.padding(bottom = 6.dp),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    LabButton(stringResource(R.string.lab_run_gate), !busy) { runGate() }
                    LabButton(stringResource(R.string.lab_restart), !busy) {
                        busy = true
                        scope.launch {
                            worker.withCore { it.save() }
                            // restart = reset + nativeDeserialize: an engine move.
                            worker.withCore { c ->
                                EngineMutations.announce(teacher) { c.reloadFromDisk() }
                            }
                            refreshStateBytes()
                            note = context.getString(R.string.lab_reloaded, stateBytes)
                            gate = null
                            busy = false
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    LabButton(stringResource(R.string.lab_teach), !busy) {
                        busy = true
                        scope.launch {
                            val fixture = context.getString(R.string.lab_fixture)
                            val result = worker.withCore { c ->
                                EngineMutations.announce(teacher) {
                                    val serial = c.teach(fixture)
                                    c.save()
                                    var hits = 0
                                    for (i in 0 until 10) {
                                        c.recall(Fixtures.cues[i])
                                        if (c.lastSerial() > 0 && c.lastSerial() == serial) hits++
                                    }
                                    serial to hits
                                }
                            }
                            refreshStateBytes()
                            note = context.getString(R.string.lab_teach_result, result.first, result.second)
                            busy = false
                        }
                    }
                    LabButton(stringResource(R.string.lab_reset), !busy) {
                        busy = true
                        scope.launch {
                            worker.withCore { c -> EngineMutations.announce(teacher) { c.reset() } }
                            gate = null
                            note = context.getString(R.string.lab_reset_done)
                            busy = false
                        }
                    }
                }

                if (note.isNotEmpty()) {
                    Text(
                        note,
                        color = SynapseCyan,
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }

                gate?.let { g ->
                    SectionLabel(stringResource(R.string.lab_gates))
                    GateRow(
                        stringResource(R.string.lab_repro),
                        "${g.reproIdentical + 1}/${g.reproRuns} · sat ${g.saturations} · err ${g.int32Errors}/${g.int16Errors}",
                        g.reproIdentical == g.reproRuns - 1 && g.saturations == 0 &&
                            g.int32Errors == 0 && g.int16Errors == 0,
                    )
                    GateRow(
                        stringResource(R.string.lab_zero),
                        "${groupDigits(g.steps)} · gap ${g.gaps} · drop ${g.drops}",
                        g.steps == 10000 && g.gaps == 0 && g.drops == 0,
                    )
                    GateRow(
                        stringResource(R.string.lab_overflow),
                        "${g.overflowDropped} / ${g.overflowBuffer}",
                        g.overflowDropped == g.overflowBuffer && g.overflowDropped > 0,
                    )
                    GateRow(stringResource(R.string.lab_before), "${g.recallBefore}/10", g.recallBefore <= 1)
                    GateRow(stringResource(R.string.lab_after), "${g.recallAfter}/10", g.recallAfter >= 9)
                    GateRow(stringResource(R.string.lab_reload), "${g.recallAfterReload}/10", g.recallAfterReload >= 9)
                    GateRow(stringResource(R.string.lab_unrelated), "${g.recallUnrelated}/10", g.recallUnrelated <= 1)
                    GateRow(stringResource(R.string.lab_ablation), "${g.recallAblation}/10", g.recallAblation <= 1)

                    SectionLabel(stringResource(R.string.lab_hdc_gates))
                    GateRow(
                        stringResource(R.string.lab_hdc_novelty),
                        "WM ${g.hdcWmUsed}/${BufferLayout.HDC_WM_SLOTS} · repro ${g.hdcReproIdentical + 1}/3",
                        g.hdcNoveltyOk && g.hdcReproIdentical == 2,
                    )
                    GateRow(
                        stringResource(R.string.lab_hdc_consolidation),
                        "×${BufferLayout.HDC_CONSOLIDATE_HITS} → LTM ${g.hdcLtmUsed}/${BufferLayout.HDC_LTM_SLOTS}",
                        g.hdcConsolidateOk,
                    )
                    GateRow(
                        stringResource(R.string.lab_hdc_evict),
                        "prom ${g.hdcPromotions} · evict ${g.hdcEvictions}",
                        g.hdcEvictOk,
                    )
                    GateRow(
                        stringResource(R.string.lab_hdc_persist),
                        if (g.hdcPersistOk) "same after reload" else "lost on reload",
                        g.hdcPersistOk,
                    )
                    GateRow(
                        stringResource(R.string.lab_hdc_ablation),
                        if (g.hdcAblationOk) "tiers frozen" else "tiers moved",
                        g.hdcAblationOk,
                    )
                    GateRow(
                        stringResource(R.string.lab_hdc_integration),
                        if (g.hdcIntegrationOk) "teach → WM/LTM → recall" else "integration failed",
                        g.hdcIntegrationOk,
                    )
                    GateRow(
                        stringResource(R.string.lab_hdc_boundary),
                        "300,781 ≥ · 298,828 <",
                        g.hdcBoundaryOk,
                    )
                    GateRow(
                        stringResource(R.string.lab_hdc_dot),
                        if (g.hdcDotParityOk) "NEON = scalar" else "dot mismatch",
                        g.hdcDotParityOk,
                    )
                    GateRow(
                        stringResource(R.string.lab_hdc_arena),
                        if (g.hdcArenaOk) "slots = counters" else "arena mismatch",
                        g.hdcArenaOk,
                    )
                    GateRow(
                        stringResource(R.string.lab_hdc_corrupt),
                        if (g.hdcCorruptOk) "magic/truncated/checksum rejected" else "corrupt blob accepted",
                        g.hdcCorruptOk,
                    )

                    SectionLabel(stringResource(R.string.lab_stage2_gates))
                    GateRow(
                        stringResource(R.string.lab_res_determinism),
                        "repro ${g.resReproIdentical + 1}/3 · ${g.resSteps} steps",
                        g.resReproIdentical == 2 && g.resSteps == 10000,
                    )
                    GateRow(
                        stringResource(R.string.lab_res_parity),
                        if (g.resParityOk) (if (g.resVectorPathNeon) "NEON = scalar" else "vector = scalar")
                        else "kernel mismatch",
                        g.resParityOk,
                    )
                    GateRow(
                        stringResource(R.string.lab_res_rate),
                        "${g.resMeanRatePpm} ppm · ${g.resMinRatePpm}..${g.resMaxRatePpm}",
                        g.resMeanRatePpm in 10_000..200_000 && g.resSilentWindows == 0 &&
                            g.resDropped == 0 && g.resSaturations == 0,
                    )
                    GateRow(
                        stringResource(R.string.lab_res_order),
                        "${g.resOrderSeparated}/${g.resOrderPairs} pairs",
                        g.resOrderSeparated >= 9,
                    )
                    GateRow(
                        stringResource(R.string.lab_res_rho),
                        "${g.resRhoPpm} / ${g.resRhoVerifyPpm} ppm",
                        g.resRhoPpm in 880_000..920_000 && g.resRhoVerifyPpm in 880_000..920_000,
                    )
                    GateRow(
                        stringResource(R.string.lab_res_ei),
                        "${g.resEiRatioQ8}/256 · ${if (g.resDaleOk) "Dale ok" else "Dale broken"}",
                        g.resEiRatioQ8 in 972..1075 && g.resDaleOk,
                    )
                    GateRow(
                        stringResource(R.string.lab_res_isolation),
                        if (g.resBufferIsolationOk) "only 38352..38400" else "buffer overlap",
                        g.resBufferIsolationOk && g.resStage1Intact,
                    )
                    GateRow(
                        stringResource(R.string.lab_res_telemetry),
                        if (g.resTelemetryOk) "12/12 fields" else "mismatch",
                        g.resTelemetryOk,
                    )
                    GateRow(
                        stringResource(R.string.lab_res_arena),
                        "${g.resArenaBytes} B",
                        g.resArenaBytes in 1..(256 * 1024),
                    )

                    Spacer(Modifier.height(10.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        GlyphIcon(
                            if (g.pass) Glyph.Check else Glyph.Cross,
                            tint = if (g.pass) SynapseGood else SynapseBad,
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            if (g.pass) stringResource(R.string.lab_pass) else stringResource(R.string.lab_fail),
                            color = if (g.pass) SynapseGood else SynapseBad,
                            fontSize = 13.sp,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                    Text(
                        "LTP ${groupDigits(g.ltp)} / LTD ${groupDigits(g.ltd)} · memories ${g.memoryCount}",
                        color = SynapseMuted,
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                    )
                }

                if (!learning) {
                    Text(
                        stringResource(R.string.lab_ablation_note),
                        color = SynapseWarn,
                        fontSize = 10.sp,
                        modifier = Modifier.padding(top = 10.dp),
                    )
                }

                SectionLabel(stringResource(R.string.lab_state))
                KeyValueRow(
                    stringResource(R.string.lab_state_file),
                    "$stateBytes B",
                )
                KeyValueRow("seed", "${core.seed()}")

                SectionLabel(stringResource(R.string.bench_device))
                Text(
                    stringResource(R.string.bench_device_note),
                    color = SynapseMuted,
                    fontSize = 10.sp,
                )
            }

            // ------------------------------------------------------ ④ Sync
            LabCard(
                index = "04",
                title = stringResource(R.string.sync_title),
                // The sync block prints the device id and its own one-line
                // explanation, so the card header keeps only the title.
                subtitle = null,
            ) {
                SyncSection(
                    core = core,
                    worker = worker,
                    teacher = teacher,
                    deviceId = deviceId,
                    fileStore = store,
                )
            }

            // ------------------------------------------------ ⑤ 학습방
            LabCard(
                index = "05",
                title = stringResource(R.string.learning_room_title),
                subtitle = stringResource(R.string.learning_room_sub),
            ) {
                LearningRoomCard(manager = learningRoom)
            }

            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun LearningScoreCard(manager: LearningScoreManager) {
    val scope = rememberCoroutineScope()
    val state by LearningScoreBoard.state.collectAsState()
    val evaluating by LearningScoreBoard.evaluating.collectAsState()
    val record = state.latest
    val measuring = stringResource(R.string.learning_score_measuring)
    val triggerLabel = when (record?.trigger) {
        LearningScoreSchema.TRIGGER_BASELINE -> stringResource(R.string.learning_score_trigger_baseline)
        LearningScoreSchema.TRIGGER_AUTO -> stringResource(R.string.learning_score_trigger_auto)
        else -> stringResource(R.string.learning_score_trigger_manual)
    }

    Row(verticalAlignment = Alignment.Bottom) {
        Column(Modifier.weight(1f)) {
            Text(
                stringResource(R.string.learning_score_composite),
                color = SynapseMuted,
                fontSize = 10.sp,
                fontFamily = FontFamily.Monospace,
            )
            Text(
                if (record == null) measuring else "${record.composite}",
                color = SynapseCyan,
                fontSize = 32.sp,
                fontFamily = FontFamily.Monospace,
            )
        }
        LabButton(
            if (evaluating) stringResource(R.string.learning_score_evaluating)
            else stringResource(R.string.learning_score_eval_now),
            enabled = !evaluating,
        ) {
            scope.launch { manager.evaluateNow() }
        }
    }

    if (record == null) {
        Text(
            stringResource(R.string.learning_score_none),
            color = SynapseMuted,
            fontSize = 10.sp,
            modifier = Modifier.padding(top = 6.dp),
        )
    } else {
        Spacer(Modifier.height(8.dp))
        KeyValueRow(
            stringResource(R.string.learning_score_anchor),
            "${record.anchorScore} (${record.anchorPassed}/${record.anchorTotal}) · " +
                LearningScoreFormat.deltaText(record.anchorDelta),
        )
        KeyValueRow(
            stringResource(R.string.learning_score_rotating),
            "${record.rotatingPassed}/${record.rotatingTotal} · ${record.rotatingScore}",
        )
        KeyValueRow(
            stringResource(R.string.learning_score_last),
            "${formatClock(record.computedAtMs)} · $triggerLabel",
        )
        // v0.7.0 — the reasoning sub-score may be N/A: say why instead of hiding it.
        if (record.qwenSkipped) {
            KeyValueRow(
                stringResource(R.string.learning_score_qwen),
                stringResource(R.string.learning_score_qwen_skipped),
            )
        } else if (record.qwenNa > 0) {
            KeyValueRow(
                stringResource(R.string.learning_score_qwen),
                stringResource(R.string.learning_score_qwen_na, record.qwenNa),
            )
        }
    }

    SectionLabel(stringResource(R.string.learning_score_subs))
    for (cat in LearningSubScore.entries) {
        val label = when (cat) {
            LearningSubScore.RECALL -> stringResource(R.string.learning_score_sub_recall)
            LearningSubScore.REASONING -> stringResource(R.string.learning_score_sub_reasoning)
            LearningSubScore.INSTRUCTION -> stringResource(R.string.learning_score_sub_instruction)
            LearningSubScore.ADAPTATION -> stringResource(R.string.learning_score_sub_adaptation)
            LearningSubScore.RETENTION -> stringResource(R.string.learning_score_sub_retention)
        }
        val sub = record?.sub(cat)
        val value = if (sub == null || sub.measuring) {
            measuring
        } else {
            val text = LearningScoreFormat.subScoreText(sub, formatClock(sub.lastEvaluatedAtMs)) ?: measuring
            if (sub.na > 0) "$text · N/A ${sub.na}" else text
        }
        KeyValueRow(label, value)
    }
}

@Composable
private fun LearningRoomCard(manager: LearningRoomManager) {
    val scope = rememberCoroutineScope()
    val ui by LearningRoomBoard.state.collectAsState()
    // The key field is write-only: it is never prefilled from the stored value,
    // masked while typed, and cleared after Save. Only `hasKey` is shown.
    var keyInput by remember { mutableStateOf("") }
    var roomInput by remember { mutableStateOf(ui.roomId) }
    LaunchedEffect(ui.roomId) {
        if (roomInput.isBlank()) roomInput = ui.roomId
    }

    SectionLabel(stringResource(R.string.learning_room_key))
    Box(
        Modifier
            .fillMaxWidth()
            .border(1.dp, SynapseCyanDim, RoundedCornerShape(8.dp))
            .padding(horizontal = 10.dp, vertical = 8.dp),
    ) {
        if (keyInput.isEmpty()) {
            Text(
                stringResource(R.string.learning_room_key_hint),
                color = SynapseMuted,
                fontSize = 11.sp,
            )
        }
        BasicTextField(
            value = keyInput,
            onValueChange = { keyInput = it },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            textStyle = TextStyle(color = SynapseText, fontSize = 12.sp, fontFamily = FontFamily.Monospace),
            cursorBrush = SolidColor(SynapseCyan),
            modifier = Modifier.fillMaxWidth(),
        )
    }
    KeyValueRow(
        stringResource(R.string.learning_room_key_state),
        if (ui.hasKey) stringResource(R.string.learning_room_key_saved_len, ui.keyLength)
        else stringResource(R.string.learning_room_key_missing),
        !ui.hasKey,
    )

    Spacer(Modifier.height(8.dp))
    SectionLabel(stringResource(R.string.learning_room_room_id))
    Box(
        Modifier
            .fillMaxWidth()
            .border(1.dp, SynapseCyanDim, RoundedCornerShape(8.dp))
            .padding(horizontal = 10.dp, vertical = 8.dp),
    ) {
        if (roomInput.isEmpty()) {
            Text(
                stringResource(R.string.learning_room_room_hint),
                color = SynapseMuted,
                fontSize = 11.sp,
            )
        }
        BasicTextField(
            value = roomInput,
            onValueChange = { roomInput = it },
            singleLine = true,
            textStyle = TextStyle(color = SynapseText, fontSize = 12.sp, fontFamily = FontFamily.Monospace),
            cursorBrush = SolidColor(SynapseCyan),
            modifier = Modifier.fillMaxWidth(),
        )
    }

    Spacer(Modifier.height(10.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        LabButton(stringResource(R.string.learning_room_save)) {
            if (keyInput.isNotBlank()) {
                manager.saveServerKey(keyInput)
                keyInput = ""
            }
            if (roomInput.isNotBlank()) manager.saveRoomId(roomInput)
        }
        LabButton(
            if (ui.syncing) stringResource(R.string.learning_room_syncing)
            else stringResource(R.string.learning_room_sync),
            enabled = !ui.syncing,
        ) {
            scope.launch { manager.syncNow() }
        }
    }

    Spacer(Modifier.height(8.dp))
    KeyValueRow(stringResource(R.string.learning_room_room_id), ui.roomId)
    KeyValueRow(
        stringResource(R.string.learning_room_last_sync),
        if (ui.lastAttemptAtMs <= 0L) stringResource(R.string.learning_room_never)
        else formatClock(ui.lastAttemptAtMs),
    )
    KeyValueRow(
        stringResource(R.string.learning_room_learned),
        "${ui.lastLearned} · total ${ui.totalLearned}",
    )
    KeyValueRow(stringResource(R.string.learning_room_skipped), "${ui.lastSkipped}")
    KeyValueRow(
        stringResource(R.string.learning_room_status),
        if (ui.lastError.isEmpty()) stringResource(R.string.learning_room_ok) else ui.lastError,
        ui.lastError.isNotEmpty(),
    )
    // v0.7.5 — the [SYNAPSE-REPORT] POST state: pending (+ last error), sent at
    // HH:mm, or the last error; the report body is persisted until the POST is
    // accepted so a failed one shows `대기 중 · <error>` and retries next sync.
    val reportValue = when {
        ui.hasPendingReport -> listOfNotNull(
            stringResource(R.string.learning_room_report_pending),
            ui.lastReportError.takeIf { it.isNotEmpty() },
        ).joinToString(" · ")
        ui.lastReportError.isNotEmpty() -> ui.lastReportError
        ui.lastReportAtMs > 0L -> stringResource(R.string.learning_room_report_sent, formatClock(ui.lastReportAtMs))
        else -> stringResource(R.string.learning_room_never)
    }
    KeyValueRow(
        stringResource(R.string.learning_room_report_label),
        reportValue,
        ui.hasPendingReport || ui.lastReportError.isNotEmpty(),
    )
}

/** Local HH:mm for a record timestamp (records are wall-clock ms). */
private fun formatClock(ms: Long): String {
    if (ms <= 0L) return "—"
    return runCatching {
        java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault()).format(java.util.Date(ms))
    }.getOrDefault("—")
}

// --------------------------------------------------------------- small pieces

/**
 * Stage B — the teacher bridge, one compact block under Auto Run.
 *
 * It shows only what the bridge decides: how many cases wait, how many are
 * quarantined (confidence < 0.65 or a refused schema), how many corrections were
 * applied, how many teacher attempts a user fact blocked, and which engine is
 * judging. The two buttons judge the queue now and undo the last batch; nothing
 * here adds a destination or a second copy of a control.
 */
@Composable
private fun TeacherBlock(teacher: TeacherBridge, worker: CoreWorker, pulse: Int) {
    val scope = rememberCoroutineScope()
    val app = LocalContext.current.applicationContext as SynapseApplication
    var enabled by remember { mutableStateOf(teacher.teacherEnabled) }
    // v0.6.2: one object owns the reading, and the Lab tick refreshes it. It used
    // to be `remember { mutableStateOf(teacher.status()) }` — read once at
    // composition — so a foreground service that rehearsed and drained all night
    // still showed `pending 0 · p50 0 · applied 0` (JBH: "실행 중만 뜨고 안 돌아감").
    val live = remember(teacher) { TeacherLiveStatus { teacher.status() } }
    val status by live.status.collectAsState()
    var busy by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf("") }
    var engineState by remember { mutableStateOf(app.teacherHealth.label()) }
    // The Lab tick (1 s, the same one that keeps the thermal badge moving) is
    // what makes these rows live: the background learner rehearses and drains on
    // the service's own thread, so nothing on this screen recomposes by itself.
    LaunchedEffect(pulse) {
        // v0.6.3 ANR fix: never read teacher state on the main thread. status() is
        // lock-free now (it reads an atomic snapshot), but the refresh also touches
        // the store/queue/telemetry locks for an instant — on Dispatchers.Default
        // the frame loop stays clear even while a Qwen judge runs in the background.
        val label = withContext(Dispatchers.Default) {
            live.refresh()
            app.teacherHealth.label()
        }
        engineState = label
    }
    val drainTemplate = stringResource(R.string.teacher_note_drain)
    val offNote = stringResource(R.string.teacher_note_off)
    val noneNote = stringResource(R.string.teacher_note_none)
    val rollbackTemplate = stringResource(R.string.teacher_note_rollback)
    val refusedNote = stringResource(R.string.teacher_note_refused)
    val importFailed = stringResource(R.string.teacher_note_import_failed)
    val importingNote = stringResource(R.string.teacher_note_importing)

    // v0.6.1: the model arrives from the app itself, once. The download state is
    // remembered here so the progress bar, the retry button and the sentence
    // under it all read one object, and `downloadJob` is kept so Cancel can
    // reach the coroutine that is writing the `.part` file.
    var download by remember { mutableStateOf<DownloadState>(DownloadState.Idle) }
    var downloadJob by remember { mutableStateOf<Job?>(null) }
    val downloadRunning = stringResource(R.string.teacher_download_running)
    val downloadRetrying = stringResource(R.string.teacher_download_retrying)
    val downloadVerifying = stringResource(R.string.teacher_download_verifying)
    val downloadDone = stringResource(R.string.teacher_download_done)
    val downloadAlready = stringResource(R.string.teacher_download_already)
    val downloadCancelled = stringResource(R.string.teacher_download_cancelled)
    val downloadHttp = stringResource(R.string.teacher_download_failed_http)
    val downloadPage = stringResource(R.string.teacher_download_failed_page)
    val downloadNetwork = stringResource(R.string.teacher_download_failed_network)
    val downloadShort = stringResource(R.string.teacher_download_failed_short)
    val downloadNotGguf = stringResource(R.string.teacher_download_failed_not_gguf)
    val downloadSha = stringResource(R.string.teacher_download_failed_sha)
    val downloadSize = stringResource(R.string.teacher_download_failed_size)
    val downloadDisk = stringResource(R.string.teacher_download_failed_disk)
    val downloadBusy = stringResource(R.string.teacher_download_busy)
    val loadFailedNote = stringResource(R.string.teacher_note_load_failed)

    /**
     * Kaya QA (v0.6.2): a model on the phone is not a teacher that *runs*.
     *
     * `TeacherMemoryStore.enabled` defaults to `false` (kept that way for the unit
     * tests), so a phone that downloaded 469 MB or imported a `.gguf` still queued
     * nothing: `pending 0`, no latency, no applied — which is exactly the frozen
     * picture JBH reported, only for a different reason. Reaching a model is the
     * user asking for it to be used, so the switch goes on here — in the one place
     * a model becomes usable — and the button above reads it.
     */
    fun enableTeacher() {
        teacher.teacherEnabled = true
        enabled = true
        live.refresh()
    }

    /**
     * The download, from the button to `MODEL_READY`.
     *
     * Three things are deliberate: `busy` is set for the whole run so Import and
     * the engine controls cannot start a second writer; the downloader reports
     * each state into `download` (it runs on `Dispatchers.IO`, and Compose state
     * accepts a write from that thread); and the engine load after a completed
     * download happens here, on IO, because it mmaps 469 MB — on the UI thread it
     * would be a frozen screen for seconds.
     */
    fun startDownload() {
        if (busy) return
        val current = download
        if (current is DownloadState.Running || current is DownloadState.Verifying ||
            current is DownloadState.Retrying
        ) {
            return
        }
        busy = true
        downloadJob = scope.launch {
            try {
                val outcome = app.teacherDownloads.download(QwenModel.artifact) { state ->
                    download = state
                }
                download = outcome
                if (outcome is DownloadState.Ready) {
                    val engine = withContext(Dispatchers.IO) {
                        app.teacherModels.configure(outcome.file.absolutePath)
                        app.reloadTeacherModel(warmUp = true)
                    }
                    engineState = app.teacherHealth.label()
                    // Kaya QA: the model arrived, so the teacher is switched on
                    // here instead of waiting for a second, separate tap.
                    enableTeacher()
                    // The sentence under the bar already says the model is ready;
                    // the note is only for the case where it is on disk but the
                    // engine refused it (a truncated file from a bug, not a user
                    // error), which the download line cannot say.
                    if (engine != TeacherEngineState.MODEL_READY) {
                        note = loadFailedNote.format(engineState)
                    }
                }
            } finally {
                // Cancellation lands here too: the button must come back.
                busy = false
            }
        }
    }

    // Stage B follow-up: the model comes from the phone, not from the APK. The
    // system picker is the only way in that needs no storage permission: the one
    // file the user chooses is copied into files/models, verified as GGUF, and
    // becomes the model the next case loads.
    // The copy itself is 400–500 MB of weights, so it runs on Dispatchers.IO:
    // on the main thread the write alone would stall the frame loop long enough
    // for an ANR. Only the result is handled back on the UI thread, where the
    // `busy` flag keeps the button disabled for the whole copy.
    val importPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        if (busy) return@rememberLauncherForActivityResult
        busy = true
        note = importingNote
        scope.launch {
            val imported = runCatching {
                withContext(Dispatchers.IO) {
                    val file = app.teacherModels.importFrom(uri)
                    app.teacherModels.configure(file.absolutePath)
                    file
                }
            }
            imported.fold(
                { file ->
                    app.reloadTeacherModel()
                    engineState = app.teacherHealth.label()
                    // Kaya QA: an imported `.gguf` is a teacher the user asked for.
                    enableTeacher()
                    note = "model imported: ${file.name} (${file.length() / (1024 * 1024)} MB)"
                },
                { t -> note = "$importFailed ${t.message ?: t.javaClass.simpleName}" },
            )
            busy = false
        }
    }

    val downloadText: String = when (val d = download) {
        is DownloadState.Idle -> ""
        is DownloadState.Running -> downloadRunning.format(
            d.percent, d.bytesLabel, d.totalLabel, d.attempt, d.attempts,
        )
        is DownloadState.Verifying -> downloadVerifying
        is DownloadState.Retrying ->
            downloadRetrying.format(d.error.detail.ifEmpty { d.error.kind.name }, d.attempt, d.attempts)
        is DownloadState.Ready ->
            (if (d.reused) downloadAlready else downloadDone).format(d.file.name, describeBytes(d.bytes))
        is DownloadState.Cancelled -> downloadCancelled
        is DownloadState.Failed -> when (d.error.kind) {
            DownloadErrorKind.HTTP -> if (d.error.detail.startsWith("text/") ||
                d.error.detail.startsWith("application/")
            ) downloadPage else downloadHttp.format(d.error.code)
            DownloadErrorKind.NETWORK -> downloadNetwork.format(d.error.detail.ifEmpty { "I/O" })
            DownloadErrorKind.SHORT ->
                downloadShort.format(describeBytes(d.error.actual), describeBytes(d.error.expected))
            DownloadErrorKind.NOT_GGUF -> downloadNotGguf
            DownloadErrorKind.SHA_MISMATCH -> downloadSha
            DownloadErrorKind.SIZE_MISMATCH ->
                downloadSize.format(describeBytes(d.error.actual), describeBytes(d.error.expected))
            DownloadErrorKind.DISK -> downloadDisk.format(describeBytes(d.error.expected))
            DownloadErrorKind.BUSY -> downloadBusy
        }
    }
    // The bar and the cancel button are live only while bytes are moving; the
    // retry button replaces the download button after a failure.
    val downloadActive = download is DownloadState.Running ||
        download is DownloadState.Verifying || download is DownloadState.Retrying
    val downloadFraction = (download as? DownloadState.Running)?.fraction
        ?: if (download is DownloadState.Verifying) 1f else null

    SectionLabel(stringResource(R.string.teacher_title))
    Text(
        stringResource(R.string.teacher_sub),
        color = SynapseMuted,
        fontSize = 10.sp,
        modifier = Modifier.padding(bottom = 8.dp),
    )

    // The model, in the app: one button, the published size on it, and the
    // checksum verified before the file is allowed to become a model. Import
    // stays as the manual way in for a .gguf that is already on the phone.
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        when {
            downloadActive -> LabButton(stringResource(R.string.teacher_download_cancel)) {
                downloadJob?.cancel()
            }
            download is DownloadState.Failed ->
                LabButton(stringResource(R.string.teacher_download_retry), !busy) { startDownload() }
            else -> LabButton(
                stringResource(R.string.teacher_download, QwenModel.artifact.sizeLabel),
                !busy,
            ) { startDownload() }
        }
    }
    if (downloadFraction != null) {
        Spacer(Modifier.height(8.dp))
        LinearProgressIndicator(
            progress = { downloadFraction },
            modifier = Modifier.fillMaxWidth().height(6.dp),
            color = SynapseCyan,
            trackColor = SynapsePanel,
        )
    }
    if (downloadText.isNotEmpty()) {
        Text(
            downloadText,
            color = if (download is DownloadState.Failed) SynapseBad else SynapseCyan,
            fontSize = 10.sp,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier.padding(top = 6.dp),
        )
    }

    Spacer(Modifier.height(8.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        LabButton(if (enabled) stringResource(R.string.teacher_on) else stringResource(R.string.teacher_off)) {
            enabled = !enabled
            teacher.teacherEnabled = enabled
            live.refresh()
            note = ""
        }
        LabButton(stringResource(R.string.teacher_judge), !busy) {
            busy = true
            scope.launch {
                // v0.6.7: the drain runs outside CoreWorker (the judge is a
                // tens-of-seconds inference); its short engine touches go through
                // the worker themselves. Never call drain() inside withCore.
                val r = withContext(Dispatchers.IO) { teacher.drain() }
                live.refresh()
                note = when {
                    r.disabled -> offNote
                    r.judged == 0 -> noneNote
                    else -> drainTemplate.format(r.judged, r.applied, r.quarantined, r.blockedUser)
                }
                busy = false
            }
        }
    }

    Spacer(Modifier.height(8.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        LabButton(stringResource(R.string.teacher_import), !busy) {
            importPicker.launch(arrayOf("application/octet-stream", "*/*"))
        }
        LabButton(stringResource(R.string.teacher_reload), !busy) {
            app.reloadTeacherModel()
            engineState = app.teacherHealth.label()
            note = ""
        }
        LabButton(stringResource(R.string.teacher_metrics_reset), !busy) {
            app.teacherTelemetry.reset()
            teacher.refreshStatus()
            live.refresh()
            note = ""
        }
    }

    Spacer(Modifier.height(8.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        LabButton(stringResource(R.string.teacher_rollback), !busy && status.lastBatchId != 0L) {
            busy = true
            scope.launch {
                // Rollback stays inside one withCore block (its restore + flush
                // see CoreWorker.onCoreThread and take the raw core — v0.6.7).
                val r = worker.withCore { teacher.rollbackLast() }
                live.refresh()
                note = when {
                    r.ok -> rollbackTemplate.format(r.entries, if (r.engineRestored) "✔" else "—")
                    // A newer fact was taught after the batch: restoring the
                    // checkpoint would delete it, so nothing was undone.
                    r.refused.isNotEmpty() -> refusedNote
                    else -> noneNote
                }
                busy = false
            }
        }
    }

    Spacer(Modifier.height(6.dp))
    KeyValueRow(stringResource(R.string.teacher_queue), "${status.pending}")
    KeyValueRow(stringResource(R.string.teacher_quarantine), "${status.quarantine}")
    KeyValueRow(stringResource(R.string.teacher_applied), "${status.applied}")
    KeyValueRow(stringResource(R.string.teacher_reinforced), "${status.reinforced}")
    KeyValueRow(stringResource(R.string.teacher_blocked), "${status.blockedUser}")
    KeyValueRow(stringResource(R.string.teacher_engine), status.engine)
    KeyValueRow(stringResource(R.string.teacher_engine_state), engineState)
    // v0.6.6 — why Wake-Sleep is holding the queue (`THROTTLE` / `PAUSE`) while the
    // background loop keeps learning. Shown only while a hold is in effect.
    if (status.drainPaused.isNotEmpty()) {
        KeyValueRow(stringResource(R.string.teacher_drain_paused), status.drainPaused)
    }
    // v0.6.7 — the judge is running right now on the background drain job. The
    // cycle counter keeps moving underneath it; this row says where the tens of
    // seconds are going instead of leaving the queue looking stalled.
    if (status.draining) {
        KeyValueRow(
            stringResource(R.string.teacher_draining),
            stringResource(R.string.teacher_draining_running),
        )
    }

    // The three measurements from the brief, each as a number: latency, the
    // malformed rate, and the 0.65 quarantine rate, then thermal and memory.
    val t = status.telemetry
    KeyValueRow(stringResource(R.string.teacher_latency), "p50 ${t.p50Ms} · p95 ${t.p95Ms} ms (max ${t.maxMs})")
    KeyValueRow(stringResource(R.string.teacher_malformed), "${t.malformed}/${t.calls} (${ppmPct(t.malformedPpm)})")
    KeyValueRow(stringResource(R.string.teacher_gate), "${t.gateQuarantined}/${t.gateChecked} (${ppmPct(t.gateQuarantinePpm)})")
    KeyValueRow(stringResource(R.string.teacher_confidence), "${ppm2(t.meanRawPpm)} → ${ppm2(t.meanCalibratedPpm)}")
    KeyValueRow(
        stringResource(R.string.teacher_thermal),
        "${t.thermalBeforeName} ${formatTempC(t.thermalBeforeC)} → ${t.thermalAfterName} ${formatTempC(t.thermalAfterC)} °C (max ${formatTempC(t.thermalMaxC)})",
    )
    KeyValueRow(
        stringResource(R.string.teacher_memory),
        "${t.memBeforeBytes / (1024 * 1024)} → ${t.memAfterBytes / (1024 * 1024)} MB",
    )

    if (note.isNotEmpty()) {
        Text(
            note,
            color = SynapseCyan,
            fontSize = 10.sp,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier.padding(top = 8.dp),
        )
    }
}

@Composable
private fun LabButton(label: String, enabled: Boolean = true, onClick: () -> Unit) {
    Box(
        Modifier
            .background(SynapsePanel, RoundedCornerShape(10.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Text(
            label,
            color = if (enabled) SynapseCyan else SynapseMuted,
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace,
        )
    }
}

@Composable
private fun GateRow(label: String, value: String, ok: Boolean) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        GlyphIcon(if (ok) Glyph.Check else Glyph.Cross, tint = if (ok) SynapseGood else SynapseBad, size = 12)
        Spacer(Modifier.width(8.dp))
        Text(label, color = SynapseText, fontSize = 11.sp, modifier = Modifier.weight(1f))
        Text(value, color = if (ok) SynapseMuted else SynapseBad, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
    }
}

private fun thermalLevel(context: Context): Int {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return -1
    val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return -1
    return pm.currentThermalStatus
}

private fun batteryTempC(context: Context): Float {
    val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    val tenths = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
        ?: Int.MIN_VALUE
    return if (tenths == Int.MIN_VALUE) Float.NaN else tenths / 10f
}

/** 640_000 ppm → "64.0%" for a Lab row. */
private fun ppmPct(ppm: Int): String {
    val tenths = (ppm + 500) / 1_000
    return "${tenths / 10}.${tenths % 10}%"
}

/** 705_000 ppm → "0.70" (two decimals, no locale). */
private fun ppm2(ppm: Int): String {
    val hundredths = (ppm + 5_000) / 10_000
    return "${hundredths / 100}.${(hundredths % 100).toString().padStart(2, '0')}"
}
