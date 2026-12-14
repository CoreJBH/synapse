package com.corejbh.synapse.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.corejbh.synapse.R
import com.corejbh.synapse.core.BufferLayout
import com.corejbh.synapse.core.CoreWorker
import com.corejbh.synapse.core.DwDelta
import com.corejbh.synapse.core.SpikeEvent
import com.corejbh.synapse.core.SynapseCore
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive
import kotlin.math.abs

@Composable
fun BrainScreen(core: SynapseCore, worker: CoreWorker, onOpenDrawer: () -> Unit) {
    var running by remember { mutableStateOf(core.running()) }
    var timestep by remember { mutableStateOf(core.timestep()) }
    var selected by remember { mutableStateOf(BufferLayout.L0) }
    var events by remember { mutableStateOf<List<SpikeEvent>>(emptyList()) }
    var deltas by remember { mutableStateOf<List<DwDelta>>(emptyList()) }
    var grid by remember { mutableStateOf(ShortArray(0)) }
    var incoming by remember { mutableStateOf(emptyList<Pair<Int, Int>>()) }
    val trace = remember { mutableStateListOf<Int>() }
    val scope = rememberCoroutineScope()

    fun refresh() {
        timestep = core.timestep()
        events = core.ringEntries(48)
        deltas = core.dwDeltas(24)
        grid = core.weightGrid()
        trace.add(core.vmem(selected))
        if (trace.size > 180) trace.removeAt(0)
    }

    LaunchedEffect(running) {
        while (running && isActive) {
            // The single core worker: the background learner can never step the
            // engine at the same moment as this loop.
            worker.withCore { it.step(4) }
            refresh()
            delay(60)
        }
    }

    LaunchedEffect(selected) {
        trace.clear()
        repeat(60) { trace.add(core.vmem(selected)) }
    }

    // The Neuron Tap readout is a native call, so it goes through the worker
    // too; it only refreshes when the selected neuron or the timestep moves.
    LaunchedEffect(selected, timestep) {
        incoming = worker.withCore { it.topIncoming(selected) }
    }

    Column(
        Modifier
            .fillMaxSize()
            // Edge to edge: the top bar clears the status bar and any cutout.
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top)),
    ) {
        TopBar(
            onDrawer = onOpenDrawer,
            chipLabel = if (running) stringResource(R.string.brain_running) else stringResource(R.string.brain_paused),
            chipActive = running,
            onChip = {
                running = !running
                val on = running
                scope.launch { worker.withCore { it.setRunning(on) } }
            },
            onNew = null,
            onMenu = { refresh() },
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
            // ---- telemetry bar (raw header fields)
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Telemetry(stringResource(R.string.brain_timestep), "$timestep")
                Telemetry(stringResource(R.string.brain_sequence), "${core.sequenceId()}")
                Telemetry(stringResource(R.string.brain_dropped), "${core.droppedEvents()}", core.droppedEvents() > 0)
                Telemetry(stringResource(R.string.brain_seed), "${core.seed()}")
                Telemetry(stringResource(R.string.brain_bytes), "${core.bufferBytes()}")
                Telemetry(stringResource(R.string.brain_ring_wraps), "${core.ringWraps()}")
                Telemetry(stringResource(R.string.brain_saturation), "${core.saturations()}", core.saturations() > 0)
                Telemetry(
                    stringResource(R.string.brain_hdc_wm),
                    "${core.hdcWmUsed()}/${core.hdcWmCap()}",
                )
                Telemetry(
                    stringResource(R.string.brain_hdc_ltm),
                    "${core.hdcLtmUsed()}/${core.hdcLtmCap()}",
                )
                Telemetry(stringResource(R.string.brain_hdc_novelty), "${if (core.hdcNovelty()) 1 else 0}")
                Telemetry(stringResource(R.string.brain_hdc_sim), "${core.hdcLastMaxPpm()}")
            }

            // ---- Stage 1: LifeHD 2-tier HDC memory (raw values)
            SectionLabel(stringResource(R.string.brain_hdc_title))
            KeyValueRow(
                "WM ${core.hdcWmUsed()}/${core.hdcWmCap()}",
                stringResource(R.string.brain_hdc_novelty) + " ${if (core.hdcNovelty()) 1 else 0}",
            )
            KeyValueRow(
                "LTM ${core.hdcLtmUsed()}/${core.hdcLtmCap()}",
                stringResource(R.string.brain_hdc_last_tier) + " ${core.hdcLastTier()} · " +
                    "tag ${core.hdcLastTag()}",
            )
            KeyValueRow(
                stringResource(R.string.brain_hdc_sim),
                "${core.hdcLastMaxPpm()}",
            )
            KeyValueRow(
                stringResource(R.string.brain_hdc_promotions),
                "${core.hdcPromotions()}",
            )
            KeyValueRow(
                stringResource(R.string.brain_hdc_evictions),
                "${core.hdcEvictions()}",
            )
            KeyValueRow(
                stringResource(R.string.brain_hdc_dim),
                "int8 · ${core.hdcDim()} · 1216 B/slot",
            )
            KeyValueRow(stringResource(R.string.brain_hdc_ram), "${core.hdcRamBytes()} B")

            // ---- oscilloscope
            SectionLabel(stringResource(R.string.brain_trace, selected, microVoltsToMv(core.theta(selected))))
            Scope(trace = trace, thetaUv = core.theta(selected), modifier = Modifier.fillMaxWidth().height(120.dp))

            // ---- neuron tap heatmap
            SectionLabel(stringResource(R.string.brain_tap))
            NeuronHeatmap(
                grid = grid,
                selected = selected,
                modifier = Modifier.fillMaxWidth().height(120.dp),
                onSelect = {
                    selected = it
                    val n = it
                    scope.launch { worker.withCore { it.setStimulus("neuron $n") } }
                },
            )
            Text(
                stringResource(R.string.brain_tap_hint, selected, microVoltsToMv(core.vmem(selected))),
                color = SynapseMuted,
                fontSize = 10.sp,
                fontFamily = FontFamily.Monospace,
            )
            Spacer(Modifier.height(4.dp))
            incoming.take(4).forEach { (pre, w) ->
                KeyValueRow("L0.$pre -> N$selected", if (w < 0) "-$w" else "+$w")
            }

            // ---- raw spike stream
            SectionLabel(stringResource(R.string.brain_spikes))
            if (events.isEmpty()) {
                Text(stringResource(R.string.brain_no_spikes), color = SynapseMuted, fontSize = 10.sp)
            } else {
                Column {
                    events.take(14).forEach { e ->
                        Text(
                            "t=${e.timestep} | L${e.layer} | N#${e.neuronId} | seq ${e.seq}",
                            color = if (e.neuronId == selected) SynapseCyan else SynapseMuted,
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                }
            }

            // ---- dW table
            SectionLabel(stringResource(R.string.brain_dw, groupDigits(core.pdLtp()), groupDigits(core.pdLtd())))
            if (deltas.isEmpty()) {
                Text(stringResource(R.string.brain_no_dw), color = SynapseMuted, fontSize = 10.sp)
            } else {
                Column {
                    deltas.take(10).forEach { d ->
                        val mark = if (d.ltp) "+" else "-"
                        Text(
                            "L0.${d.pre} -> L1.${d.post} : $mark${abs(d.delta)}  ${if (d.ltp) "LTP" else "LTD"}",
                            color = if (d.ltp) SynapseGood else SynapseWarn,
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                }
            }

            SectionLabel(stringResource(R.string.brain_grid))
            WeightGridCanvas(grid = grid, modifier = Modifier.fillMaxWidth().height(150.dp))

            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ControlButton(stringResource(R.string.brain_run)) {
                    running = true
                    scope.launch { worker.withCore { it.setRunning(true) } }
                }
                ControlButton(stringResource(R.string.brain_pause)) {
                    running = false
                    scope.launch { worker.withCore { it.setRunning(false) } }
                }
                ControlButton(stringResource(R.string.brain_step)) {
                    running = false
                    scope.launch { worker.withCore { it.setRunning(false) } }
                    scope.launch {
                        worker.withCore { it.step(1) }
                        refresh()
                    }
                }
                ControlButton(stringResource(R.string.brain_reset)) {
                    running = false
                    scope.launch {
                        worker.withCore { it.reset(it.seed()) }
                        trace.clear()
                        refresh()
                    }
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun Telemetry(label: String, value: String, warn: Boolean = false) {
    Column {
        Text(label, color = SynapseMuted, fontSize = 9.sp, fontFamily = FontFamily.Monospace)
        Text(
            value,
            color = if (warn) SynapseBad else SynapseText,
            fontSize = 13.sp,
            fontFamily = FontFamily.Monospace,
        )
    }
}

@Composable
private fun ControlButton(label: String, onClick: () -> Unit) {
    Box(
        Modifier
            .background(SynapsePanel, RoundedCornerShape(10.dp))
            .padding(horizontal = 14.dp, vertical = 10.dp)
            .pointerInput(Unit) { detectTapGestures { onClick() } },
    ) {
        Text(label, color = SynapseCyan, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
    }
}

@Composable
private fun Scope(trace: List<Int>, thetaUv: Int, modifier: Modifier) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val minUv = -100_000f
        val maxUv = 0f
        fun y(uv: Float) = h - ((uv - minUv) / (maxUv - minUv)) * h

        // grid: -50 mV / -70 mV reference lines
        drawLine(Color(0xFF10262B), Offset(0f, y(-50_000f)), Offset(w, y(-50_000f)), 1f)
        drawLine(Color(0xFF10262B), Offset(0f, y(-70_000f)), Offset(w, y(-70_000f)), 1f)

        // theta
        drawLine(
            SynapseWarn.copy(alpha = 0.6f),
            Offset(0f, y(thetaUv.toFloat())),
            Offset(w, y(thetaUv.toFloat())),
            1.4f,
        )

        if (trace.size > 1) {
            val path = Path()
            val stepX = w / (trace.size - 1)
            trace.forEachIndexed { i, uv ->
                val px = i * stepX
                val py = y(uv.toFloat().coerceIn(minUv, maxUv))
                if (i == 0) path.moveTo(px, py) else path.lineTo(px, py)
            }
            drawPath(path, SynapseCyan, style = Stroke(width = 2.2f, cap = StrokeCap.Round))
        }
    }
}

@Composable
private fun NeuronHeatmap(
    grid: ShortArray,
    selected: Int,
    modifier: Modifier,
    onSelect: (Int) -> Unit,
) {
    Canvas(modifier.pointerInput(Unit) {
        detectTapGestures { offset ->
            val cell = size.width / 16f
            val col = (offset.x / cell).toInt().coerceIn(0, 15)
            val row = (offset.y / (size.height / 16f)).toInt().coerceIn(0, 15)
            onSelect((row * 16 + col).coerceIn(0, BufferLayout.NEURONS - 1))
        }
    }) {
        val cols = 16
        val rows = 16
        val cw = size.width / cols
        val ch = size.height / rows
        for (i in 0 until cols * rows) {
            val n = i
            val x = (i % cols) * cw
            val y = (i / cols) * ch
            val isL1 = n >= BufferLayout.L0
            val active = if (isL1) {
                grid.isNotEmpty() && abs(grid[(n - BufferLayout.L0) % (64 * 64)].toInt()) > 0
            } else false
            val color = when {
                n == selected -> SynapseWarn
                isL1 -> SynapseCyan.copy(alpha = if (active) 0.55f else 0.22f)
                else -> SynapseCyan.copy(alpha = 0.10f)
            }
            drawRect(color, Offset(x + 1f, y + 1f), androidx.compose.ui.geometry.Size(cw - 2f, ch - 2f))
        }
    }
}

@Composable
private fun WeightGridCanvas(grid: ShortArray, modifier: Modifier) {
    Canvas(modifier) {
        if (grid.isEmpty()) return@Canvas
        val n = BufferLayout.GRID_N
        val cw = size.width / n
        val ch = size.height / n
        for (i in 0 until n * n) {
            val v = grid[i].toInt()
            val norm = (v / 512f).coerceIn(-1f, 1f)
            val color = if (norm >= 0f) {
                Color(0f, 0.9f * norm + 0.05f, 1f * norm + 0.05f, 1f)
            } else {
                Color(-norm * 0.9f, 0.06f, 0.08f, 1f)
            }
            drawRect(
                color,
                Offset((i % n) * cw, (i / n) * ch),
                androidx.compose.ui.geometry.Size(cw - 0.5f, ch - 0.5f),
            )
        }
    }
}
