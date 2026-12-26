package com.corejbh.synapse.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors

/**
 * The single worker every native SynapseCore call goes through.
 *
 * One dedicated thread plus a mutex, so Chat, Brain stepping, Lab, the one-touch
 * Auto Run and the background learning service can all ask the core for work at
 * the same time and still execute it one at a time, off the UI thread. The
 * native engine keeps one mutable state; this is the lock that makes that safe.
 */
class CoreWorker(val core: SynapseCore) {

    /**
     * v0.6.7 — the one thread `withCore` runs on. `SynapseTeacherCore` checks
     * [onCoreThread] so a call made from inside a `withCore` block (a rollback,
     * a chat turn's snapshot) takes the raw core — the mutex is already held on
     * this thread and the mutex is not re-entrant.
     */
    @Volatile
    private var coreThread: Thread? = null

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "synapse-core").apply {
            isDaemon = true
            coreThread = this
        }
    }
    private val dispatcher = executor.asCoroutineDispatcher()
    private val gate = Mutex()

    /** True on the thread currently inside a `withCore` block (the mutex is held). */
    val onCoreThread: Boolean get() = Thread.currentThread() === coreThread

    suspend fun <T> withCore(block: (SynapseCore) -> T): T =
        withContext(dispatcher) { gate.withLock { block(core) } }

    /** True while a native call is in flight (used by the UI to disable buttons). */
    val busy: Boolean get() = gate.isLocked

    fun shutdown() {
        executor.shutdown()
    }
}

/** One visible step of the one-touch Auto Run. */
data class AutoRunStep(
    val index: Int,
    val total: Int,
    val label: String,
    val state: State,
    val detail: String = "",
) {
    enum class State { PENDING, RUNNING, DONE, FAILED }
}

/**
 * The recall verdict, in exactly one place.
 *
 * Step 1's visible state and [AutoRunReport.recallOk] both read this, because they
 * disagreed once: the step checked `before / after / reload` and ignored the
 * unrelated cues, so a run whose overall verdict was `FAIL` could still paint step
 * 1 green.
 *
 * - [before]    false recalls before anything was taught — want ≤ 1
 * - [after]     cues that found a taught memory — want ≥ 9 of 10
 * - [reload]    the same cues after save → fresh engine → load — want ≥ 9 of 10
 * - [unrelated] taught memories claimed by cues that were never taught — want ≤ 1
 */
fun recallGate(before: Int, after: Int, reload: Int, unrelated: Int): Boolean =
    before <= 1 && after >= 9 && reload >= 9 && unrelated <= 1

/** Step 1 ("recall") is DONE exactly when [recallGate] passes — never otherwise. */
fun recallStepState(before: Int, after: Int, reload: Int, unrelated: Int): AutoRunStep.State =
    if (recallGate(before, after, reload, unrelated)) AutoRunStep.State.DONE
    else AutoRunStep.State.FAILED

/**
 * Step 1 ("teach") is DONE when every presentation was accepted and a memory is there.
 *
 * Not "one memory per presentation": since 0.8.0 the network recognises a sentence it
 * already holds and keeps one memory of it. The old rule wanted three serials, so a
 * working engine was reported as "no memory formed (1/3)".
 */
fun teachStepState(accepted: Int, memories: Int): AutoRunStep.State =
    if (accepted == AutoRunRecall.TEACH_REPEATS && memories >= 1) AutoRunStep.State.DONE
    else AutoRunStep.State.FAILED

/** What the Stage 2 reservoir reported while Auto Run was running. */
data class ReservoirSnapshot(
    val neurons: Int,
    val synapses: Int,
    val meanRatePpm: Int,
    val rhoPpm: Int,
    val eiRatioQ8: Int,
    val arenaBytes: Int,
    val totalSteps: Int,
    val stepUs: Int,
)

data class AutoRunBench(
    val p50Us: Long,
    val p95Us: Long,
    val ramPeakMb: Long,
    val thermalStart: ThermalSample,
    val thermalEnd: ThermalSample,
    val throttled: Boolean,
)

/**
 * Everything one tap produced. `formatAutoRunLog` turns it into `auto_run.log`;
 * `pass` is the single verdict the header line shows.
 */
data class AutoRunReport(
    val appId: String,
    val versionName: String,
    val versionCode: Long,
    val device: String,
    val sdk: Int,
    val seed: Int,
    val startedAtMs: Long,
    val durationMs: Long,
    val teachSerial: Int,
    val wmUsed: Int,
    val ltmUsed: Int,
    val recallBefore: Int,
    val recallAfter: Int,
    val recallReload: Int,
    val recallUnrelated: Int,
    val orderSeparated: Int,
    val orderPairs: Int,
    val orderClass: Int,
    val orderScorePpm: Int,
    val gates: GateResult,
    val bench: AutoRunBench,
    val stateFileBytes: Int,
    val reservoir: ReservoirSnapshot,
    /** Presentations of the fixture the engine accepted, of [AutoRunRecall.TEACH_REPEATS]. */
    val teachAccepted: Int = AutoRunRecall.TEACH_REPEATS,
    /** Memories the network held after the fixture was taught. */
    val memories: Int = 1,
    /** Labels of the steps that showed a red cross. */
    val failedSteps: List<String> = emptyList(),
) {
    val teachOk: Boolean get() = teachStepState(teachAccepted, memories) == AutoRunStep.State.DONE

    /**
     * `recallBefore` counts the cues the core *falsely* recalled before anything
     * was taught, so it belongs on the "must stay near zero" side — the same way
     * the C++ gate scores it.
     */
    val recallOk: Boolean
        get() = recallGate(recallBefore, recallAfter, recallReload, recallUnrelated)

    val orderOk: Boolean get() = orderSeparated >= 9

    val benchOk: Boolean get() = bench.p95Us in 1..500_000L

    /**
     * A run may only claim PASS when every stage agrees and no step shows a cross. Until
     * 0.9.0 step 1 was left out of this, so a red "teach" stood above a green PASS.
     */
    val pass: Boolean
        get() = failedSteps.isEmpty() && teachOk &&
            gates.pass && gates.hdcPass && gates.resPass && recallOk && orderOk && benchOk
}

private fun yes(b: Boolean) = if (b) "PASS" else "FAIL"

/** The structured `auto_run.log`: one section per step, every number labelled. */
fun formatAutoRunLog(r: AutoRunReport): String {
    val g = r.gates
    val sb = StringBuilder()
    sb.appendLine("SYNAPSE AUTO RUN")
    sb.appendLine("app       ${r.appId} ${r.versionName} (code ${r.versionCode})")
    sb.appendLine("device    ${r.device} · sdk ${r.sdk}")
    sb.appendLine("started   ${isoUtc(r.startedAtMs)}")
    sb.appendLine("duration  ${r.durationMs} ms")
    sb.appendLine("seed      ${r.seed}")
    sb.appendLine("state     ${r.stateFileBytes} B saved engine blob")
    sb.appendLine()
    sb.appendLine("[1] TEACH + RECALL")
    sb.appendLine("teach            ×${AutoRunRecall.TEACH_REPEATS} serial #${r.teachSerial} · accepted ${r.teachAccepted}/${AutoRunRecall.TEACH_REPEATS}")
    sb.appendLine("memories         ${r.memories}/${BufferLayout.NET_MEMORIES}   the network that answers")
    sb.appendLine("hdc yardstick    WM ${r.wmUsed}/${BufferLayout.HDC_WM_SLOTS} · LTM ${r.ltmUsed}/${BufferLayout.HDC_LTM_SLOTS}   for comparison, never answers")
    sb.appendLine("recall before    ${r.recallBefore}/10   false recalls, want ≤1")
    sb.appendLine("recall after     ${r.recallAfter}/10   any taught memory, want ≥9")
    sb.appendLine("recall reload    ${r.recallReload}/10   after save + reload, want ≥9")
    sb.appendLine("recall unrelated ${r.recallUnrelated}/10   want ≤1")
    sb.appendLine("verdict          ${yes(r.teachOk && r.recallOk)}")
    sb.appendLine()
    sb.appendLine("[2] STAGE 2 ORDER SEPARATION")
    sb.appendLine("pairs separated  ${r.orderSeparated}/${r.orderPairs} (A→B vs B→A)")
    sb.appendLine("readout          class ${orderClassLabel(r.orderClass)} · score ${r.orderScorePpm} ppm")
    sb.appendLine("verdict          ${yes(r.orderOk)}")
    sb.appendLine()
    sb.appendLine("[3] NATIVE QA GATES (Stage 0 + Stage 1 + Stage 2)")
    sb.appendLine("stage 0          repro ${g.reproIdentical + 1}/${g.reproRuns} · ${g.steps} steps · gap ${g.gaps} · drop ${g.drops}")
    sb.appendLine("                 recall ${g.recallAfter}/10 · reload ${g.recallAfterReload}/10 · unrelated ${g.recallUnrelated}/10")
    sb.appendLine("stage 1          hdc pass=${g.hdcPass} · WM ${g.hdcWmUsed} · LTM ${g.hdcLtmUsed} · promotions ${g.hdcPromotions} · dot ${g.hdcDotParityOk}")
    sb.appendLine("stage 2          reservoir pass=${g.resPass} · ${g.resSteps} steps · rate ${g.resMeanRatePpm} ppm")
    sb.appendLine("                 rho ${g.resRhoPpm} ppm (verify ${g.resRhoVerifyPpm}) · E/I ${g.resEiRatioQ8}/256 · order ${g.resOrderSeparated}/${g.resOrderPairs}")
    sb.appendLine("                 buffer isolation ${g.resBufferIsolationOk} · Stage 1 intact ${g.resStage1Intact} · telemetry 1:1 ${g.resTelemetryOk}")
    sb.appendLine("verdict          ${yes(g.pass)}")
    sb.appendLine()
    sb.appendLine("[4] BENCH")
    sb.appendLine("step(100)×100    p50 ${r.bench.p50Us} µs · p95 ${r.bench.p95Us} µs")
    sb.appendLine("ram peak         ${r.bench.ramPeakMb} MB")
    sb.appendLine("thermal          start ${r.bench.thermalStart.thermalName} → end ${r.bench.thermalEnd.thermalName} · throttled=${r.bench.throttled}")
    sb.appendLine("battery          start ${formatTempC(r.bench.thermalStart.batteryTempC)} °C → end ${formatTempC(r.bench.thermalEnd.batteryTempC)} °C")
    sb.appendLine()
    sb.appendLine("[5] RESERVOIR (Stage 2, live)")
    sb.appendLine("neurons          ${r.reservoir.neurons} · synapses ${r.reservoir.synapses} · arena ${r.reservoir.arenaBytes} B")
    sb.appendLine("rate             ${r.reservoir.meanRatePpm} ppm · rho ${r.reservoir.rhoPpm} ppm · E/I ${r.reservoir.eiRatioQ8}/256")
    sb.appendLine("steps            ${r.reservoir.totalSteps} · step cost ${r.reservoir.stepUs} µs")
    sb.appendLine()
    if (r.failedSteps.isNotEmpty()) sb.appendLine("failed           ${r.failedSteps.joinToString(", ")}")
    sb.appendLine("RESULT: ${if (r.pass) "PASS" else "FAIL"}")
    return sb.toString()
}

/** Label the order class the way the UI does: 0 = A→B, 1 = B→A, -1 = none. */
fun orderClassLabel(c: Int): String = when (c) {
    0 -> "A→B"
    1 -> "B→A"
    else -> "none"
}

/** Identity of this build, injected so the runner stays free of Android imports. */
data class AutoRunMeta(
    val appId: String,
    val versionName: String,
    val versionCode: Long,
    val device: String,
    val sdk: Int,
    val stateFileBytes: () -> Int = { 0 },
)

/**
 * The three engine calls the recall stage needs, as an interface so the
 * counting policy below can be proven on the JVM. [SynapseCore] implements it;
 * the unit test drives a fake.
 */
interface RecallProbe {
    fun teach(text: String): Int
    fun recall(text: String): Int
    fun lastSerial(): Int
}

/**
 * How Auto Run counts recalls — the one place the "before / after / reload"
 * numbers come from.
 *
 * Two rules matter, and both were wrong in the first on-device run
 * (`before 10/10, after 0/10, reload 0/10`):
 *
 *  1. BEFORE teaching, a *hit is a false recall*: the core answered a cue with a
 *     memory it never formed. Counting the misses instead printed 10/10 and then
 *     failed the `recallBefore <= 1` verdict of a perfectly clean engine.
 *  2. AFTER teaching, the fixture is presented [TEACH_REPEATS] times because the
 *     3rd presentation is what promotes the HDC working-memory slot into
 *     long-term memory. Until 0.7.7 the network kept one memory per presentation
 *     and a cue could match any of them; since 0.8.0 all three land in one. A hit
 *     is "the core matched a memory this fixture created", i.e. any serial in
 *     [teachFixture]'s result, which holds for both.
 */
object AutoRunRecall {

    /** 3rd presentation of the same text promotes WM -> LTM (kHdcConsolidateHits). */
    const val TEACH_REPEATS = 3

    /** The memories a fixture landed in, and how many of its presentations were accepted. */
    data class Taught(val serials: Set<Int>, val accepted: Int)

    /** Present [text] [times] times. */
    fun teachFixture(probe: RecallProbe, text: String, times: Int = TEACH_REPEATS): Taught {
        val serials = LinkedHashSet<Int>(times)
        var accepted = 0
        repeat(times) {
            val serial = probe.teach(text)
            if (serial > 0) {
                serials += serial
                accepted++
            }
        }
        return Taught(serials, accepted)
    }

    /** Cues the core claimed to remember before anything was taught (want 0). */
    fun falseRecalls(probe: RecallProbe, cues: List<String>): Int {
        var hits = 0
        for (cue in cues) {
            probe.recall(cue)
            if (probe.lastSerial() >= 0) hits++
        }
        return hits
    }

    /** Cues that recalled one of the memories [teachFixture] created (want 10). */
    fun taughtRecalls(probe: RecallProbe, cues: List<String>, taught: Set<Int>): Int {
        if (taught.isEmpty()) return 0
        var hits = 0
        for (cue in cues) {
            probe.recall(cue)
            if (probe.lastSerial() in taught) hits++
        }
        return hits
    }
}

/**
 * A whole Auto Run's engine move, announced at **both** ends.
 *
 * [EngineMutations.announce] is enough for a Lab button: one locked `withCore`
 * call, one mark. A run is not that. It resets, teaches, gates, benches and
 * restores across a dozen separate `withCore` calls, and the worker's mutex is
 * free between any two of them — so the `Rollback last batch` button can be
 * pressed **while the run is in flight**. A batch taken before the run taught
 * anything was still `generationAfter` at that moment, so the rollback restored
 * its old checkpoint over the run's own teach: exactly the store/engine mismatch
 * §2h ⑤ exists to prevent.
 *
 *  - The opening [TeacherBridge.markEngineMutation] lands **before** the first
 *    `resetTransient`, so any rollback once the run has started is refused with
 *    [TeacherRollbackResult.REFUSED_NEWER_TEACH].
 *  - The closing one is in `finally`, so a run that threw halfway — or one that
 *    put the user's blob back at step 6 — still counts as a move. Conservative on
 *    purpose, the same rule as [EngineMutations]: refusing an undo that would have
 *    been safe costs one button press; restoring a checkpoint over a fact Synapse
 *    has since learned costs the fact.
 */
inline fun <T> announceAutoRun(teacher: TeacherBridge?, block: () -> T): T {
    teacher?.markEngineMutation()
    try {
        return block()
    } finally {
        teacher?.markEngineMutation()
    }
}

/**
 * The one-touch run: teach → recall → native gates → order separation → bench,
 * then leaves the engine exactly as it found it.
 *
 * Every native call goes through [CoreWorker], so the run can never race Chat or
 * the background loop. Progress is reported step by step so the UI can show what
 * is happening instead of a spinner.
 *
 * The whole run is one announced engine move ([announceAutoRun]), opened before
 * its first [CoreWorker.withCore] and closed however it ends.
 *
 * **Stopping a run is part of running it.** JBH asked for an exit that works
 * while the app is running, and the run's own step 6 (`restore engine state`) only
 * happens on a run that reaches it: a run cancelled at step 3 — or one that threw
 * in the gate suite — used to leave the engine holding the bench fixture and the
 * three teaches, unsaved. [run] therefore snapshots the user's blob *before* step 1
 * and puts it back from a `NonCancellable` block when the run ends any other way,
 * so "stop" means "you are where you were".
 */
class AutoRunRunner(
    private val worker: CoreWorker,
    private val meta: AutoRunMeta,
    private val thermalSample: () -> ThermalSample,
    private val teacher: TeacherBridge? = null,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val cueCount: Int = 10,
) {

    suspend fun run(onStep: (AutoRunStep) -> Unit, fixture: String, cues: List<String>): AutoRunReport {
        // The user's engine, as it was when the button was pressed. Taken before
        // the first engine move of the run, because a stop can land anywhere.
        val savedBlob = worker.withCore { core -> core.snapshotState() }
        try {
            return announceAutoRun(teacher) { runBody(onStep, fixture, cues, savedBlob) }
        } catch (t: Throwable) {
            // Cancelled by the Stop button (CancellationException) or failed: the
            // fixture must not be left in the engine. `NonCancellable` because a
            // cancelled coroutine would throw at the next suspension point before
            // the restore ever ran — which is exactly how the engine used to be
            // abandoned mid-run.
            withContext(NonCancellable) {
                runCatching {
                    worker.withCore { core ->
                        if (savedBlob != null) core.restoreState(savedBlob)
                        core.save()
                    }
                }
                val stopped = t is CancellationException
                onStep(
                    AutoRunStep(
                        0, 6,
                        if (stopped) "stopped" else "failed",
                        AutoRunStep.State.FAILED,
                        if (stopped) "engine restored to your saved state" else BgCycleGuard.describe(t),
                    ),
                )
            }
            throw t
        }
    }

    private suspend fun runBody(
        onStep: (AutoRunStep) -> Unit,
        fixture: String,
        cues: List<String>,
        savedBlob: ByteArray?,
    ): AutoRunReport {
        val total = 6
        val failedSteps = mutableListOf<String>()
        fun emit(i: Int, label: String, state: AutoRunStep.State, detail: String = "") {
            // The verdict reads this list, so what the screen shows and what the last
            // line says can never disagree again.
            if (state == AutoRunStep.State.FAILED) failedSteps += "$i. $label"
            onStep(AutoRunStep(i, total, label, state, detail))
        }

        val started = clock()
        var teachSerial = -1
        var wm = 0
        var ltm = 0
        var before = 0
        var after = 0
        var reload = 0
        var unrelated = 0
        var accepted = 0
        var memories = 0

        // ---------------------------------------------------------- [1] teach
        emit(1, "teach", AutoRunStep.State.RUNNING)
        try {
            val r = worker.withCore { core ->
                // Start from a clean engine (a dirty, previously-taught state must
                // never leak a serial into the "before" count).
                core.resetTransient(core.seed())
                val b = AutoRunRecall.falseRecalls(core, cues)
                val fixtureResult = AutoRunRecall.teachFixture(core, fixture)
                val taught = fixtureResult.serials
                val held = core.netStats().memories
                val a = AutoRunRecall.taughtRecalls(core, cues, taught)
                val u = AutoRunRecall.taughtRecalls(core, unrelatedCues, taught)
                // Reload: the same questions after save -> fresh engine -> load.
                val blob = core.snapshotState()
                core.resetTransient(core.seed())
                val rl = if (blob != null && core.restoreState(blob)) {
                    AutoRunRecall.taughtRecalls(core, cues, taught)
                } else {
                    0
                }
                intArrayOf(
                    taught.lastOrNull() ?: -1, b, a, u, rl,
                    core.hdcWmUsed(), core.hdcLtmUsed(), fixtureResult.accepted, held,
                )
            }
            teachSerial = r[0]
            before = r[1]
            after = r[2]
            unrelated = r[3]
            reload = r[4]
            wm = r[5]
            ltm = r[6]
            accepted = r[7]
            memories = r[8]
            val state = teachStepState(accepted, memories)
            emit(
                1, "teach", state,
                if (state == AutoRunStep.State.DONE) {
                    "$accepted/${AutoRunRecall.TEACH_REPEATS} accepted · $memories memory (#$teachSerial)"
                } else {
                    "accepted $accepted/${AutoRunRecall.TEACH_REPEATS} · STDP off?"
                },
            )
        } catch (t: Throwable) {
            emit(1, "teach", AutoRunStep.State.FAILED, t.message ?: t.javaClass.simpleName)
        }
        emit(
            2, "recall",
            // Same rule as the report's `recallOk`: a green step on a FAIL run is
            // the inconsistency Kaya caught.
            recallStepState(before, after, reload, unrelated),
            "before $before/$cueCount · after $after/$cueCount · reload $reload/$cueCount · unrelated $unrelated/$cueCount",
        )

        // ---------------------------------------------------------- [3] gates
        emit(3, "native QA gates", AutoRunStep.State.RUNNING)
        val gates = worker.withCore { core -> core.runGate() }
        emit(
            3, "native QA gates",
            if (gates.pass) AutoRunStep.State.DONE else AutoRunStep.State.FAILED,
            "stage 0/1/2 · rate ${gates.resMeanRatePpm} ppm · rho ${gates.resRhoPpm} ppm",
        )

        // -------------------------------------------------- [4] order separation
        val orderClass = worker.withCore { core -> core.resLastOrderClass() }
        val orderScore = worker.withCore { core -> core.resReadoutScorePpm() }
        emit(
            4, "Stage 2 order separation",
            if (gates.resOrderSeparated >= 9) AutoRunStep.State.DONE else AutoRunStep.State.FAILED,
            "${gates.resOrderSeparated}/${gates.resOrderPairs} pairs",
        )

        // ---------------------------------------------------------- [5] bench
        emit(5, "bench", AutoRunStep.State.RUNNING)
        val thermalStart = thermalSample()
        val bench = worker.withCore { core ->
            core.setStimulus("benchmark input vector")
            val samples = LongArray(100)
            for (i in 0 until 100) {
                val t0 = System.nanoTime()
                core.step(100)
                samples[i] = System.nanoTime() - t0
            }
            samples.sort()
            val rt = Runtime.getRuntime()
            val ram = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024)
            AutoRunBench(
                p50Us = samples[49] / 1000,
                p95Us = samples[94] / 1000,
                ramPeakMb = ram,
                thermalStart = thermalStart,
                thermalEnd = thermalStart,   // filled below, outside the lock
                throttled = false,
            )
        }
        val thermalEnd = thermalSample()
        val benchFinal = bench.copy(
            thermalEnd = thermalEnd,
            throttled = isThrottled(thermalStart, thermalEnd),
        )
        emit(5, "bench", if (benchFinal.p95Us in 1..500_000L) AutoRunStep.State.DONE else AutoRunStep.State.FAILED, "p95 ${benchFinal.p95Us} µs · ${benchFinal.ramPeakMb} MB")

        // ------------------------------------------------------ [6] restore state
        emit(6, "restore engine state", AutoRunStep.State.RUNNING)
        val restored = worker.withCore { core ->
            // Never save the fixture over the user's state when theirs did not come back.
            val back = savedBlob != null && core.restoreState(savedBlob)
            if (back) core.save()
            back
        }
        if (restored) emit(6, "restore engine state", AutoRunStep.State.DONE, "user state untouched")
        else emit(6, "restore engine state", AutoRunStep.State.FAILED, "could not restore · restart the app")

        // One run reset the engine, taught the fixture three times, ran the
        // native gate suite and benched it — an engine move the teacher bridge
        // has to know about (HANDOFF §2h ⑥), even though step 6 put the user's
        // blob back. `announceAutoRun`'s `finally` is what records it now, and its
        // opening mark is what stopped an in-flight run from being rolled over.
        val reservoir = worker.withCore { core ->
            ReservoirSnapshot(
                neurons = core.resNeurons(),
                synapses = core.resSynapses(),
                meanRatePpm = core.resMeanRatePpm(),
                rhoPpm = core.resRhoPpm(),
                eiRatioQ8 = core.resEiRatioQ8(),
                arenaBytes = core.resArenaBytes(),
                totalSteps = core.resTotalSteps(),
                stepUs = core.resStepUs(),
            )
        }

        return AutoRunReport(
            appId = meta.appId,
            versionName = meta.versionName,
            versionCode = meta.versionCode,
            device = meta.device,
            sdk = meta.sdk,
            seed = worker.withCore { core -> core.seed() },
            startedAtMs = started,
            durationMs = clock() - started,
            teachSerial = teachSerial,
            wmUsed = wm,
            ltmUsed = ltm,
            recallBefore = before,
            recallAfter = after,
            recallReload = reload,
            recallUnrelated = unrelated,
            orderSeparated = gates.resOrderSeparated,
            orderPairs = gates.resOrderPairs,
            orderClass = orderClass,
            orderScorePpm = orderScore,
            gates = gates,
            bench = benchFinal,
            stateFileBytes = meta.stateFileBytes(),
            reservoir = reservoir,
            teachAccepted = accepted,
            memories = memories,
            failedSteps = failedSteps.toList(),
        )
    }

    private fun isThrottled(a: ThermalSample, b: ThermalSample): Boolean =
        b.thermalStatus > a.thermalStatus ||
            (!b.batteryTempC.isNaN() && !a.batteryTempC.isNaN() && b.batteryTempC - a.batteryTempC >= 2f)

    companion object {
        /** Ten unrelated cues, the same set the C++ fixture uses. */
        val unrelatedCues = listOf(
            "오늘 날씨 어때",
            "비트코인 시세 알려줘",
            "내일 회의 몇 시야",
            "고양이 사료 추천",
            "주식 시장 전망",
            "택배 언제 와",
            "파이썬 리스트 정렬",
            "서울 지하철 막차",
            "커피 원두 추천",
            "노래 추천해줘",
        )
    }
}
