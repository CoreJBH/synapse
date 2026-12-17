package com.corejbh.synapse.core

/**
 * Stage B follow-up — the three numbers the teacher has to answer for.
 *
 * The bridge already decides *what* a teacher may change. This file measures
 * **what the teacher actually cost and how much of its output survived the
 * gates**, so "the 0.5B model is connected" is a measurement instead of a wire:
 *
 *  ① **confidence calibration** — the model's own claim (`rawPpm`) next to the
 *     calibrated value the gate actually saw (`calibratedPpm`, see
 *     [ConfidenceCalibrator]), and the rate at which calibrated answers fall
 *     below `0.65` and are quarantined. A model that says 0.9 every time and is
 *     wrong shows up here as a raw mean far above the calibrated mean.
 *  ② **malformed rate** — answers whose JSON did not satisfy the five-field
 *     schema (`schema:*` from [TeacherVerdictParser]), over all calls. This is
 *     the number the GBNF grammar exists to keep at zero; a heap of
 *     `schema:missing-field:reward` means the grammar is not reachable (no
 *     native library, wrong template, a model that ignores the sampler).
 *  ③ **thermal and latency** — `ThermalGuard`'s own [`ThermalSample`] before and
 *     after a batch, the hottest reading seen, and `p50`/`p95` inference time in
 *     milliseconds, plus the Java-heap + native-heap footprint before and after.
 *     Judging is the one thing Synapse does that heats a phone like a game, so
 *     a batch that ends at `SEVERE` has to be visible, not inferred.
 *
 * Pure Kotlin (no Android, no native): the JVM test drives exactly this object,
 * and the Lab card and `teacher.log` both print [TeacherTelemetrySummary.line].
 */

/** One judged call, as the telemetry saw it. */
data class TeacherCallRecord(
    val engine: String,
    /** Wall time of one `engine.judge()` call, in milliseconds. */
    val latencyMs: Long,
    /** Tokens the engine generated; 0 for a deterministic engine. */
    val generatedTokens: Int,
    /** Mean token log-probability: the engine's own certainty, before its claim. */
    val meanLogprob: Float?,
    /** What the teacher claimed in its answer; 0 when the answer did not parse. */
    val rawPpm: Int,
    /** What the gate saw after [ConfidenceCalibrator]. */
    val calibratedPpm: Int,
    /** null when the answer never became a verdict (malformed). */
    val kind: TeacherVerdictKind?,
    val malformed: Boolean,
)

/** The rolled-up numbers. Every field is a count, a rate in ppm, or a millisecond. */
data class TeacherTelemetrySummary(
    val calls: Int = 0,
    val malformed: Int = 0,
    val malformedPpm: Int = 0,
    /** Answers that reached the 0.65 comparison (PASS / CORRECT only). */
    val gateChecked: Int = 0,
    val gateQuarantined: Int = 0,
    val gateQuarantinePpm: Int = 0,
    /** Mean of the model's own claims, over parsed answers. */
    val meanRawPpm: Int = 0,
    /** Mean of the calibrated values the gate saw, over the same answers. */
    val meanCalibratedPpm: Int = 0,
    val p50Ms: Long = 0,
    val p95Ms: Long = 0,
    val maxMs: Long = 0,
    val batches: Int = 0,
    val thermalBeforeName: String = "—",
    val thermalBeforeC: Float = Float.NaN,
    val thermalAfterName: String = "—",
    val thermalAfterC: Float = Float.NaN,
    /** Hottest battery temperature seen across batches. */
    val thermalMaxC: Float = Float.NaN,
    val memBeforeBytes: Long = 0,
    val memAfterBytes: Long = 0,
    val fallbacks: Int = 0,
) {
    /** `0.71` — ppm as a two-decimal number, for a log line. */
    private fun dec(ppm: Int): String {
        val tenths = (ppm + 5_000) / 10_000  // hundredths
        return "${tenths / 100}.${(tenths % 100).toString().padStart(2, '0')}"
    }

    private fun pct(ppm: Int): String {
        val tenths = (ppm + 500) / 1_000  // tenths of a percent
        return "${tenths / 10}.${tenths % 10}%"
    }

    private fun mb(bytes: Long): String = "${bytes / (1024 * 1024)}"

    /** One line for the Lab card and `teacher.log`. Every number is present. */
    fun line(): String {
        if (calls == 0 && batches == 0) return "no teacher calls yet"
        return "calls $calls · malformed $malformed (${pct(malformedPpm)}) · " +
            "gate-q $gateQuarantined/$gateChecked (${pct(gateQuarantinePpm)}) · " +
            "conf ${dec(meanRawPpm)}→${dec(meanCalibratedPpm)} · " +
            "p50 ${p50Ms} ms · p95 ${p95Ms} ms · " +
            "thermal ${thermalBeforeName} ${formatTempC(thermalBeforeC)}→" +
            "${thermalAfterName} ${formatTempC(thermalAfterC)} °C · " +
            "mem ${mb(memBeforeBytes)}→${mb(memAfterBytes)} MB"
    }

    /**
     * The multi-line report `teacher.log` records after a batch: the same numbers
     * with the denominator spelled out, so a later reader does not have to guess
     * what `gate-q 2/9` counted.
     */
    fun report(): String = buildString {
        append("calls=").append(calls)
        append(" malformed=").append(malformed).append('/').append(calls)
        append(" gate=").append(gateQuarantined).append('/').append(gateChecked)
        append(" raw=").append(dec(meanRawPpm))
        append(" calibrated=").append(dec(meanCalibratedPpm))
        append(" p50=").append(p50Ms).append("ms")
        append(" p95=").append(p95Ms).append("ms")
        append(" max=").append(maxMs).append("ms")
        append(" batches=").append(batches)
        append(" thermal=").append(thermalBeforeName).append(' ')
            .append(formatTempC(thermalBeforeC)).append("->")
            .append(thermalAfterName).append(' ').append(formatTempC(thermalAfterC))
            .append(" max=").append(formatTempC(thermalMaxC)).append("C")
        append(" heap=").append(mb(memBeforeBytes)).append("->").append(mb(memAfterBytes)).append("MB")
        append(" fallbacks=").append(fallbacks)
    }
}

/**
 * The telemetry store.
 *
 * Bounded on purpose: the latency list keeps the newest [capacity] samples (a
 * phone runs for weeks), and every counter is an `Int` that survives a restart
 * through [KVStore]. `reset()` exists for the Lab's "start measuring now"
 * button; it is never called on its own.
 */
class TeacherTelemetry(private val kv: KVStore? = null, private val capacity: Int = 128) {

    private var calls = 0
    private var malformed = 0
    private var gateChecked = 0
    private var gateQuarantined = 0
    private var rawSum = 0L
    private var rawCount = 0
    private var calibratedSum = 0L
    private var batches = 0
    private var fallbacks = 0
    private var thermalMaxC = Float.NaN
    private var thermalBefore = Sample()
    private var thermalAfter = Sample()
    private var memBefore = 0L
    private var memAfter = 0L
    private val latencies = ArrayDeque<Long>()

    init {
        load()
    }

    private class Sample {
        var name: String = "—"
        var tempC: Float = Float.NaN
    }

    /** One judged call. Called by [TeacherBridge.drain] for every case it asks about. */
    @Synchronized
    fun onCall(record: TeacherCallRecord) {
        calls++
        if (record.malformed) malformed++
        if (record.kind == TeacherVerdictKind.PASS || record.kind == TeacherVerdictKind.CORRECT) {
            gateChecked++
            if (record.calibratedPpm < TeacherVerdictSchema.CONFIDENCE_GATE_PPM) gateQuarantined++
        }
        if (record.kind != null) {
            rawSum += record.rawPpm.toLong()
            calibratedSum += record.calibratedPpm.toLong()
            rawCount++
        }
        if (record.latencyMs > 0) {
            latencies.addLast(record.latencyMs)
            while (latencies.size > capacity) latencies.removeFirst()
        }
        save()
    }

    /** Before the first case of a batch: the phone's state the teacher is starting from. */
    @Synchronized
    fun onBatchStart(sample: ThermalSample?, memoryBytes: Long) {
        batches++
        if (sample != null) {
            thermalBefore.name = sample.thermalName
            thermalBefore.tempC = sample.batteryTempC
            recordMax(sample.batteryTempC)
        }
        memBefore = memoryBytes
    }

    /** After the last case: what the batch cost the phone. */
    @Synchronized
    fun onBatchEnd(sample: ThermalSample?, memoryBytes: Long) {
        if (sample != null) {
            thermalAfter.name = sample.thermalName
            thermalAfter.tempC = sample.batteryTempC
            recordMax(sample.batteryTempC)
        }
        memAfter = memoryBytes
        save()
    }

    /** A case the real engine could not answer and the rule-based teacher judged instead. */
    @Synchronized
    fun onFallback() {
        fallbacks++
        save()
    }

    private fun recordMax(tempC: Float) {
        if (tempC.isNaN()) return
        if (thermalMaxC.isNaN() || tempC > thermalMaxC) thermalMaxC = tempC
    }

    @Synchronized
    fun reset() {
        calls = 0
        malformed = 0
        gateChecked = 0
        gateQuarantined = 0
        rawSum = 0
        rawCount = 0
        batches = 0
        fallbacks = 0
        thermalMaxC = Float.NaN
        thermalBefore = Sample()
        thermalAfter = Sample()
        memBefore = 0
        memAfter = 0
        latencies.clear()
        save()
    }

    @Synchronized
    fun summary(): TeacherTelemetrySummary {
        val sorted = latencies.sorted()
        val meanRaw = if (rawCount == 0) 0 else (rawSum / rawCount).toInt()
        val meanCal = if (rawCount == 0) 0 else (calibratedSum / rawCount).toInt()
        return TeacherTelemetrySummary(
            calls = calls,
            malformed = malformed,
            malformedPpm = ratePpm(malformed, calls),
            gateChecked = gateChecked,
            gateQuarantined = gateQuarantined,
            gateQuarantinePpm = ratePpm(gateQuarantined, gateChecked),
            meanRawPpm = meanRaw,
            meanCalibratedPpm = meanCal,
            p50Ms = percentile(sorted, 50),
            p95Ms = percentile(sorted, 95),
            maxMs = sorted.lastOrNull() ?: 0L,
            batches = batches,
            thermalBeforeName = thermalBefore.name,
            thermalBeforeC = thermalBefore.tempC,
            thermalAfterName = thermalAfter.name,
            thermalAfterC = thermalAfter.tempC,
            thermalMaxC = thermalMaxC,
            memBeforeBytes = memBefore,
            memAfterBytes = memAfter,
            fallbacks = fallbacks,
        )
    }

    fun line(): String = summary().line()

    fun report(): String = summary().report()

    // ------------------------------------------------------------ persistence
    private fun save() {
        val target = kv ?: return
        val sb = StringBuilder("v1\n")
        sb.append("C\t").append(calls).append('\t')
            .append(malformed).append('\t')
            .append(gateChecked).append('\t')
            .append(gateQuarantined).append('\t')
            .append(rawSum).append('\t')
            .append(calibratedSum).append('\t')
            .append(rawCount).append('\t')
            .append(batches).append('\t')
            .append(fallbacks).append('\n')
        sb.append("T\t").append(thermalBefore.name).append('\t')
            .append(thermalBefore.tempC).append('\t')
            .append(thermalAfter.name).append('\t')
            .append(thermalAfter.tempC).append('\t')
            .append(thermalMaxC).append('\n')
        sb.append("M\t").append(memBefore).append('\t').append(memAfter).append('\n')
        sb.append("L")
        for (ms in latencies) sb.append('\t').append(ms)
        sb.append('\n')
        target.putString(KEY, sb.toString())
    }

    private fun load() {
        val text = kv?.getString(KEY) ?: return
        if (!text.startsWith("v1\n")) return
        try {
            for (line in text.substring(3).split('\n')) {
                if (line.isEmpty()) continue
                val p = line.split('\t')
                when (p[0]) {
                    "C" -> if (p.size >= 10) {
                        calls = p[1].toIntOrNull() ?: 0
                        malformed = p[2].toIntOrNull() ?: 0
                        gateChecked = p[3].toIntOrNull() ?: 0
                        gateQuarantined = p[4].toIntOrNull() ?: 0
                        rawSum = p[5].toLongOrNull() ?: 0L
                        calibratedSum = p[6].toLongOrNull() ?: 0L
                        rawCount = p[7].toIntOrNull() ?: 0
                        batches = p[8].toIntOrNull() ?: 0
                        fallbacks = p[9].toIntOrNull() ?: 0
                    }
                    "T" -> if (p.size >= 6) {
                        thermalBefore.name = p[1]
                        thermalBefore.tempC = p[2].toFloatOrNull() ?: Float.NaN
                        thermalAfter.name = p[3]
                        thermalAfter.tempC = p[4].toFloatOrNull() ?: Float.NaN
                        thermalMaxC = p[5].toFloatOrNull() ?: Float.NaN
                    }
                    "M" -> if (p.size >= 3) {
                        memBefore = p[1].toLongOrNull() ?: 0L
                        memAfter = p[2].toLongOrNull() ?: 0L
                    }
                    "L" -> for (i in 1 until p.size) {
                        val ms = p[i].toLongOrNull() ?: continue
                        latencies.addLast(ms)
                        while (latencies.size > capacity) latencies.removeFirst()
                    }
                }
            }
        } catch (t: Throwable) {
            // A torn record must not take the app down: keep what parsed.
        }
    }

    companion object {
        private const val KEY = "synapse.teacher.telemetry.v1"

        fun ratePpm(part: Int, whole: Int): Int =
            if (whole <= 0) 0 else ((part.toLong() * 1_000_000L) / whole).toInt()

        /**
         * Nearest-rank percentile on an already sorted list: `p50` of 4 samples is
         * the 2nd, `p95` of 100 is the 95th. Integer math only, so the number the
         * test expects is the number the phone prints.
         */
        fun percentile(sorted: List<Long>, p: Int): Long {
            if (sorted.isEmpty()) return 0
            val rank = ((sorted.size.toLong() * p) + 99) / 100  // ceil(n*p/100)
            val index = rank.toInt().coerceIn(1, sorted.size) - 1
            return sorted[index]
        }
    }
}
