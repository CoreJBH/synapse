package com.corejbh.synapse.ui

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import com.corejbh.synapse.core.BufferLayout
import com.corejbh.synapse.core.CoreWorker
import com.corejbh.synapse.core.FileStateStore
import com.corejbh.synapse.core.GateResult
import com.corejbh.synapse.core.SynapseCore
import kotlinx.coroutines.launch
import java.io.File

@Composable
fun LabScreen(
    core: SynapseCore,
    worker: CoreWorker,
    autoRun: AutoRunUi,
    deviceId: String,
    onAutoRun: () -> Unit,
    onOpenDrawer: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var gate by remember { mutableStateOf<GateResult?>(null) }
    var learning by remember { mutableStateOf(core.learningEnabled()) }
    var note by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val store = remember { FileStateStore(context) }

    fun runGate() {
        if (busy) return
        busy = true
        scope.launch {
            val g = worker.withCore { it.runGate() }
            worker.withCore { it.setLearningEnabled(learning) }
            gate = g
            note = context.getString(R.string.lab_gate_done)
            busy = false
        }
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
            onMenu = { runGate() },
        )

        Column(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                // The scrolling viewport stops above the navigation bar.
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 14.dp),
        ) {
            SectionLabel(stringResource(R.string.auto_run_title).uppercase())
            AutoRunPanel(ui = autoRun, onRun = onAutoRun)

            SectionLabel(stringResource(R.string.sync_title).uppercase())
            SyncSection(core = core, worker = worker, deviceId = deviceId, fileStore = store)
            Spacer(Modifier.height(14.dp))

            SectionLabel(stringResource(R.string.lab_title))
            Text(
                stringResource(R.string.lab_subtitle),
                color = SynapseMuted,
                fontSize = 11.sp,
                modifier = Modifier.padding(bottom = 8.dp),
            )

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                LabButton(stringResource(R.string.lab_run_gate)) { runGate() }
                LabButton(stringResource(R.string.lab_restart)) {
                    if (!busy) {
                        busy = true
                        scope.launch {
                            worker.withCore { it.save() }
                            worker.withCore { it.reloadFromDisk() }
                            note = context.getString(R.string.lab_reloaded, store.read()?.size ?: 0)
                            gate = null
                            busy = false
                        }
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                LabButton(stringResource(R.string.lab_teach)) {
                    if (!busy) {
                        busy = true
                        scope.launch {
                            val fixture = context.getString(R.string.lab_fixture)
                            val result = worker.withCore { c ->
                                val serial = c.teach(fixture)
                                c.save()
                                var hits = 0
                                for (i in 0 until 10) {
                                    c.recall(fixtureCues(i))
                                    if (c.lastSerial() > 0 && c.lastSerial() == serial) hits++
                                }
                                serial to hits
                            }
                            note = context.getString(R.string.lab_teach_result, result.first, result.second)
                            busy = false
                        }
                    }
                }
                LabButton(stringResource(R.string.lab_reset)) {
                    if (!busy) {
                        busy = true
                        scope.launch {
                            worker.withCore { it.reset() }
                            gate = null
                            note = context.getString(R.string.lab_reset_done)
                            busy = false
                        }
                    }
                }
            }

            if (note.isNotEmpty()) {
                Text(
                    note,
                    color = SynapseCyan,
                    fontSize = 11.sp,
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
                    if (g.resParityOk) (if (g.resVectorPathNeon) "NEON = scalar" else "vector = scalar") else "kernel mismatch",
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
                    GlyphIcon(if (g.pass) Glyph.Check else Glyph.Cross, tint = if (g.pass) SynapseGood else SynapseBad)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        if (g.pass) stringResource(R.string.lab_pass) else stringResource(R.string.lab_fail),
                        color = if (g.pass) SynapseGood else SynapseBad,
                        fontSize = 14.sp,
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
                    fontSize = 11.sp,
                    modifier = Modifier.padding(top = 10.dp),
                )
            }

            SectionLabel(stringResource(R.string.lab_state))
            KeyValueRow(
                stringResource(R.string.lab_state_file),
                "${store.read()?.size ?: 0} B",
            )
            KeyValueRow(stringResource(R.string.lab_memories), "${core.memoryCount()} / 8")
            KeyValueRow("WM", "${core.hdcWmUsed()} / ${core.hdcWmCap()}")
            KeyValueRow("LTM", "${core.hdcLtmUsed()} / ${core.hdcLtmCap()}")
            KeyValueRow(stringResource(R.string.lab_hdc_ram), "${core.hdcRamBytes()} B")
            KeyValueRow(stringResource(R.string.brain_res_arena), "${core.resArenaBytes()} B")
            KeyValueRow("seed", "${core.seed()}")
            Spacer(Modifier.height(24.dp))
        }
    }
}

private fun fixtureCues(index: Int): String = com.corejbh.synapse.core.Fixtures.cues[index]

@Composable
private fun LabButton(label: String, onClick: () -> Unit) {
    Box(
        Modifier
            .background(SynapsePanel, RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Text(label, color = SynapseCyan, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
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

@Composable
fun BenchScreen(
    core: SynapseCore,
    worker: CoreWorker,
    autoRun: AutoRunUi,
    onAutoRun: () -> Unit,
    onOpenDrawer: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var p50 by remember { mutableStateOf(0L) }
    var p95 by remember { mutableStateOf(0L) }
    var heapMb by remember { mutableStateOf(0L) }
    var hashes by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    var running by remember { mutableStateOf(false) }
    // Thermal context for the same run: an assistant that reports p95 without
    // saying whether the phone was throttling is hiding half the number.
    var thermalStart by remember { mutableStateOf(-1) }
    var thermalEnd by remember { mutableStateOf(-1) }
    var batteryStart by remember { mutableStateOf(Float.NaN) }
    var batteryEnd by remember { mutableStateOf(Float.NaN) }
    var throttled by remember { mutableStateOf(false) }

    fun thermalLevel(): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return -1
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return -1
        return pm.currentThermalStatus
    }

    fun batteryTempC(): Float {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val tenths = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
            ?: Int.MIN_VALUE
        return if (tenths == Int.MIN_VALUE) Float.NaN else tenths / 10f
    }

    fun formatTemp(c: Float): String =
        if (c.isNaN()) "—" else String.format(java.util.Locale.US, "%.1f °C", c)

    fun measure() {
        if (running) return
        running = true
        thermalStart = thermalLevel()
        batteryStart = batteryTempC()
        scope.launch {
            val fixture = context.getString(R.string.lab_fixture)
            val result = worker.withCore { c ->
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
                    h.append(java.lang.Long.toHexString(c.stateHash())).append(if (i < 2) " · " else "")
                }
                Triple(samples[49] / 1000, samples[94] / 1000, h.toString())
            }
            p50 = result.first
            p95 = result.second
            hashes = result.third
            thermalEnd = thermalLevel()
            batteryEnd = batteryTempC()
            throttled = (thermalEnd >= 0 && thermalEnd != thermalStart &&
                thermalEnd >= PowerManager.THERMAL_STATUS_MODERATE) ||
                (!batteryEnd.isNaN() && !batteryStart.isNaN() && batteryEnd - batteryStart >= 2f)
            val runtime = Runtime.getRuntime()
            heapMb = (runtime.totalMemory() - runtime.freeMemory()) / (1024 * 1024)
            running = false
        }
    }

    fun saveLog() {
        val file = File(context.filesDir, "bench.log")
        val text = buildString {
            appendLine("Synapse SNN/HDC/LSM v0.3 bench")
            appendLine("device=${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} sdk=${android.os.Build.VERSION.SDK_INT}")
            appendLine("step100 p50=${p50}us p95=${p95}us")
            appendLine("heapUsed=${heapMb}MB")
            appendLine("thermal start=$thermalStart end=$thermalEnd throttled=$throttled")
            appendLine("batteryTemp start=${formatTemp(batteryStart)} end=${formatTemp(batteryEnd)}")
            appendLine("hashes=$hashes")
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
                    "steps=${core.resTotalSteps()} stepUs=${core.resStepUs()}"
            )
        }
        file.writeText(text)
        note = context.getString(R.string.bench_log_saved, file.absolutePath)
    }

    Column(
        Modifier
            .fillMaxSize()
            // Edge to edge: the top bar clears the status bar and any cutout.
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top)),
    ) {
        TopBar(
            onDrawer = onOpenDrawer,
            chipLabel = stringResource(R.string.drawer_bench),
            chipActive = !running,
            onChip = { },
            onNew = null,
            onMenu = { saveLog() },
        )
        Column(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                // The scrolling viewport stops above the navigation bar.
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 14.dp),
        ) {
            SectionLabel(stringResource(R.string.auto_run_title).uppercase())
            AutoRunPanel(ui = autoRun, onRun = onAutoRun)

            SectionLabel(stringResource(R.string.bench_title))
            Text(
                stringResource(R.string.bench_subtitle),
                color = SynapseMuted,
                fontSize = 11.sp,
                modifier = Modifier.padding(bottom = 10.dp),
            )

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                LabButton(stringResource(R.string.bench_run)) { measure() }
                LabButton(stringResource(R.string.bench_save)) { saveLog() }
            }

            SectionLabel(stringResource(R.string.bench_latency))
            KeyValueRow("step(100) × 100", if (p50 == 0L) "—" else "p50 $p50 µs · p95 $p95 µs")
            KeyValueRow(stringResource(R.string.bench_ram), "$heapMb MB")
            KeyValueRow("bufferBytes", "${core.bufferBytes()} B")
            KeyValueRow(
                stringResource(R.string.bench_thermal),
                if (thermalStart < 0) "—" else "start $thermalStart → end $thermalEnd",
            )
            KeyValueRow(
                stringResource(R.string.bench_battery),
                "${formatTemp(batteryStart)} → ${formatTemp(batteryEnd)}",
            )
            KeyValueRow(
                stringResource(R.string.bench_throttle),
                if (throttled) "yes" else "no",
                throttled,
            )

            SectionLabel(stringResource(R.string.bench_repro))
            Text(
                hashes.ifEmpty { "—" },
                color = SynapseText,
                fontSize = 10.sp,
                fontFamily = FontFamily.Monospace,
            )

            SectionLabel(stringResource(R.string.brain_res_title))
            KeyValueRow(stringResource(R.string.brain_res_rate), "${core.resMeanRatePpm()} ppm")
            KeyValueRow(stringResource(R.string.brain_res_rho), "${core.resRhoPpm()} ppm")
            KeyValueRow(stringResource(R.string.brain_res_ei), "${core.resEiRatioQ8()}/256")
            KeyValueRow(stringResource(R.string.brain_res_step_us), "${core.resStepUs()} µs")

            SectionLabel(stringResource(R.string.bench_zero))
            KeyValueRow("timestep", groupDigits(core.timestep()))
            KeyValueRow("droppedEvents", "${core.droppedEvents()}", core.droppedEvents() > 0)
            KeyValueRow("ringWraps", groupDigits(core.ringWraps()))
            KeyValueRow("saturations", "${core.saturations()}", core.saturations() > 0)
            KeyValueRow("LTP / LTD", "${groupDigits(core.pdLtp())} / ${groupDigits(core.pdLtd())}")

            SectionLabel(stringResource(R.string.bench_overflow))
            LabButton(stringResource(R.string.bench_overflow_run)) {
                scope.launch {
                    val coreDropped = worker.withCore { c -> c.overflowTest(1024 + 777) }
                    val bufferDropped = core.droppedEvents()
                    note = "core=$coreDropped buffer=$bufferDropped"
                }
            }
            if (note.isNotEmpty()) {
                Text(
                    note,
                    color = SynapseCyan,
                    fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }

            SectionLabel(stringResource(R.string.bench_device))
            Text(
                stringResource(R.string.bench_device_note),
                color = SynapseMuted,
                fontSize = 10.sp,
            )
            Spacer(Modifier.height(24.dp))
        }
    }
}
