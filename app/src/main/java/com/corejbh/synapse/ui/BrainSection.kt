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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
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
import com.corejbh.synapse.core.EngineMutations
import com.corejbh.synapse.core.SpikeEvent
import com.corejbh.synapse.core.SynapseCore
import com.corejbh.synapse.core.TeacherBridge
import com.corejbh.synapse.core.logicalStep
import com.corejbh.synapse.core.orderClassLabel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * Lab card ② — Brain state summary.
 *
 * The face of the card is the handful of numbers that say whether the engine is
 * healthy (tiers, reservoir, logicalStep, which kernel the reservoir ran). The
 * raw registers, the spike stream and the weight grid sit behind the expand
 * row, so they are available without being the first thing on screen.
 */
@Composable
fun BrainSection(
    core: SynapseCore,
    worker: CoreWorker,
    teacher: TeacherBridge?,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    pulse: Int,
) {
    // `pulse` is the Lab screen's one-second tick: it arrives as a changed
    // parameter, which is what makes this card re-read the core. The engine is
    // stepped by whatever runs it — this card never advances it on its own.

    var selected by remember { mutableStateOf(BufferLayout.L0) }
    var running by remember { mutableStateOf(core.running()) }
    var events by remember { mutableStateOf<List<SpikeEvent>>(emptyList()) }
    var deltas by remember { mutableStateOf<List<DwDelta>>(emptyList()) }
    var grid by remember { mutableStateOf(ShortArray(0)) }
    var incoming by remember { mutableStateOf(emptyList<Pair<Int, Int>>()) }
    val trace = remember { mutableStateListOf<Int>() }
    val scope = rememberCoroutineScope()

    fun refresh() {
        events = core.ringEntries(48)
        deltas = core.dwDeltas(24)
        grid = core.weightGrid()
        trace.add(core.vmem(selected))
        if (trace.size > 180) trace.removeAt(0)
    }

    LaunchedEffect(running, expanded) {
        while (running && expanded && isActive) {
            // The single core worker: the background learner can never step the
            // engine at the same moment as this loop.
            worker.withCore { it.step(4) }
            refresh()
            delay(60)
        }
    }

    LaunchedEffect(selected, expanded) {
        trace.clear()
        repeat(60) { trace.add(core.vmem(selected)) }
        if (expanded) incoming = worker.withCore { it.topIncoming(selected) }
    }

    // ---- the summary: tiers, reservoir, and the kernel that ran ----------
    KeyValueRow(
        stringResource(R.string.lab_kernel),
        stringResource(if (core.resVectorPathNeon()) R.string.lab_kernel_neon else R.string.lab_kernel_scalar),
        warn = !core.resVectorPathNeon(),
    )
    KeyValueRow(stringResource(R.string.lab_logical_step), groupDigits(core.logicalStep()))
    val net = core.netStats()
    KeyValueRow(stringResource(R.string.lab_memories), "${net.memories} / ${net.memoryCap}")
    KeyValueRow(
        stringResource(R.string.brain_net_synapses),
        "${groupDigits(net.synapses)} / ${groupDigits(net.synapseCap)}",
    )
    KeyValueRow(stringResource(R.string.brain_net_events), groupDigits(net.lastEvents))
    KeyValueRow(
        stringResource(R.string.brain_hdc_wm),
        "${core.hdcWmUsed()} / ${core.hdcWmCap()}",
    )
    KeyValueRow(
        stringResource(R.string.brain_hdc_ltm),
        "${core.hdcLtmUsed()} / ${core.hdcLtmCap()}",
    )
    SectionLabel(stringResource(R.string.brain_res_title))
    KeyValueRow(
        stringResource(R.string.brain_res_neurons),
        "${core.resNeurons()} n · ${groupDigits(core.resSynapses())} syn",
    )
    KeyValueRow(stringResource(R.string.brain_res_arena), "${groupDigits(core.resArenaBytes())} B")
    KeyValueRow(stringResource(R.string.brain_res_rate), "${groupDigits(core.resMeanRatePpm())} ppm")
    KeyValueRow(stringResource(R.string.brain_res_rho), "${groupDigits(core.resRhoPpm())} ppm")
    KeyValueRow(stringResource(R.string.brain_res_ei), "${core.resEiRatioQ8()}/256")
    KeyValueRow(
        stringResource(R.string.brain_res_order),
        orderClassLabel(core.resLastOrderClass()),
    )
    KeyValueRow(stringResource(R.string.brain_res_score), "${groupDigits(core.resReadoutScorePpm())} ppm")
    KeyValueRow(
        stringResource(R.string.brain_res_steps),
        groupDigits(core.resTotalSteps()),
    )
    KeyValueRow(stringResource(R.string.brain_res_step_us), "${core.resStepUs()} µs")

    ExpandRow(
        stringResource(if (expanded) R.string.lab_brain_collapse else R.string.lab_brain_expand),
        expanded,
        onToggleExpanded,
    )

    if (!expanded) return

    // ---- raw registers --------------------------------------------------
    SectionLabel(stringResource(R.string.brain_hdc_title))
    KeyValueRow(
        stringResource(R.string.brain_hdc_novelty),
        "${if (core.hdcNovelty()) 1 else 0} · ${stringResource(R.string.brain_hdc_sim)} ${groupDigits(core.hdcLastMaxPpm())}",
    )
    KeyValueRow(
        stringResource(R.string.brain_hdc_last_tier),
        "${core.hdcLastTier()} · tag ${core.hdcLastTag()}",
    )
    KeyValueRow(
        stringResource(R.string.brain_hdc_promotions),
        "${core.hdcPromotions()} · ${stringResource(R.string.brain_hdc_evictions)} ${core.hdcEvictions()}",
    )
    KeyValueRow(stringResource(R.string.brain_hdc_dim), "int8 · ${core.hdcDim()} · 1216 B/slot")
    KeyValueRow(stringResource(R.string.brain_hdc_ram), "${groupDigits(core.hdcRamBytes())} B")

    SectionLabel(stringResource(R.string.brain_registers))
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Telemetry(stringResource(R.string.brain_timestep), "${core.timestep()}")
        Telemetry(stringResource(R.string.brain_sequence), "${core.sequenceId()}")
        Telemetry(stringResource(R.string.brain_dropped), "${core.droppedEvents()}", core.droppedEvents() > 0)
        Telemetry(stringResource(R.string.brain_seed), "${core.seed()}")
        Telemetry(stringResource(R.string.brain_bytes), "${core.bufferBytes()}")
        Telemetry(stringResource(R.string.brain_ring_wraps), groupDigits(core.ringWraps()))
        Telemetry(stringResource(R.string.brain_saturation), "${core.saturations()}", core.saturations() > 0)
        Telemetry(stringResource(R.string.brain_res_active), "${core.resActiveCount()}")
        Telemetry(stringResource(R.string.brain_res_sat), "${core.resSaturations()}")
    }

    // ---- oscilloscope / tap / spikes / plasticity -----------------------
    SectionLabel(stringResource(R.string.brain_trace, selected, microVoltsToMv(core.theta(selected))))
    Scope(trace = trace, thetaUv = core.theta(selected), modifier = Modifier.fillMaxWidth().height(120.dp))

    SectionLabel(stringResource(R.string.brain_tap))
    NeuronHeatmap(
        grid = grid,
        selected = selected,
        modifier = Modifier.fillMaxWidth().height(120.dp),
        onSelect = { neuron ->
            selected = neuron
            scope.launch { worker.withCore { it.setStimulus("neuron $neuron") } }
        },
    )
    Text(
        stringResource(R.string.brain_tap_hint, selected, microVoltsToMv(core.vmem(selected))),
        color = SynapseMuted,
        fontSize = 10.sp,
        fontFamily = FontFamily.Monospace,
    )
    incoming.take(3).forEach { (pre, w) ->
        KeyValueRow("L0.$pre -> N$selected", if (w < 0) "-$w" else "+$w")
    }

    SectionLabel(stringResource(R.string.brain_spikes))
    if (events.isEmpty()) {
        Text(stringResource(R.string.brain_no_spikes), color = SynapseMuted, fontSize = 10.sp)
    } else {
        events.take(8).forEach { e ->
            Text(
                "t=${e.timestep} | L${e.layer} | N#${e.neuronId} | seq ${e.seq}",
                color = if (e.neuronId == selected) SynapseCyan else SynapseMuted,
                fontSize = 10.sp,
                fontFamily = FontFamily.Monospace,
            )
        }
    }

    SectionLabel(stringResource(R.string.brain_dw, groupDigits(core.pdLtp()), groupDigits(core.pdLtd())))
    if (deltas.isEmpty()) {
        Text(stringResource(R.string.brain_no_dw), color = SynapseMuted, fontSize = 10.sp)
    } else {
        deltas.take(6).forEach { d ->
            val mark = if (d.ltp) "+" else "-"
            Text(
                "L0.${d.pre} -> L1.${d.post} : $mark${abs(d.delta)}  ${if (d.ltp) "LTP" else "LTD"}",
                color = if (d.ltp) SynapseGood else SynapseWarn,
                fontSize = 10.sp,
                fontFamily = FontFamily.Monospace,
            )
        }
    }

    SectionLabel(stringResource(R.string.brain_grid))
    WeightGridCanvas(grid = grid, modifier = Modifier.fillMaxWidth().height(140.dp))

    // ---- Stage 1 / Stage 2 run controls ---------------------------------
    Row(
        Modifier.fillMaxWidth().padding(top = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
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
            scope.launch {
                worker.withCore { it.setRunning(false) }
                worker.withCore { it.step(1) }
                refresh()
            }
        }
        ControlButton(stringResource(R.string.brain_reset)) {
            running = false
            scope.launch {
                // Reset wipes the learned state: the teacher bridge must hear
                // about it, so no older batch restores a checkpoint over it.
                worker.withCore { c ->
                    EngineMutations.announce(teacher) { c.reset(c.seed()) }
                }
                trace.clear()
                refresh()
            }
        }
    }
    KeyValueRow(
        stringResource(R.string.lab_state),
        if (running) stringResource(R.string.brain_running) else stringResource(R.string.brain_paused),
    )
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
internal fun ControlButton(label: String, onClick: () -> Unit) {
    Box(
        Modifier
            .background(SynapsePanel, RoundedCornerShape(10.dp))
            .padding(horizontal = 12.dp, vertical = 9.dp)
            .pointerInput(Unit) { detectTapGestures { onClick() } },
    ) {
        Text(label, color = SynapseCyan, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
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
