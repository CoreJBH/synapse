package com.corejbh.synapse.core

/**
 * Thermal / battery guard for the background learning loop.
 *
 * Pure Kotlin on purpose: the decision table and the NORMAL → THROTTLE → PAUSE →
 * RESUME state machine are unit-tested on the JVM without an Android runtime or
 * the native library. The service only feeds samples in and obeys the answer.
 *
 *   NONE / LIGHT (<= 37 °C)                 normal    100 ms run / 1000 ms rest
 *   MODERATE (38..40 °C)                    throttle   20 ms run / 800 ms rest
 *   SEVERE+ or >= 41 °C or battery < 20 %   pause      checkpoint, then resume
 *
 * NORMAL used to be 100 / 200 ms, which woke the CPU 3.3 times a second all day
 * on a phone sitting in a pocket. 100 / 1000 ms keeps ~9 % duty (same 100 ms
 * learning burst, then one second of sleep) so a workday no longer costs the
 * battery while the thermal / battery thresholds above stay untouched.
 */
enum class GuardMode { NORMAL, THROTTLE, PAUSE }

/** One reading of the phone's thermal and power state. */
data class ThermalSample(
    /** PowerManager.THERMAL_STATUS_* (0 NONE … 6 SHUTDOWN), -1 when unknown (< API 29). */
    val thermalStatus: Int,
    val batteryTempC: Float,
    val batteryLevelPct: Int,
) {
    val thermalName: String
        get() = when (thermalStatus) {
            0 -> "NONE"
            1 -> "LIGHT"
            2 -> "MODERATE"
            3 -> "SEVERE"
            4 -> "CRITICAL"
            5 -> "EMERGENCY"
            6 -> "SHUTDOWN"
            else -> "UNKNOWN"
        }
}

data class GuardDecision(
    val mode: GuardMode,
    val runMs: Long,
    val restMs: Long,
    val reason: String,
) {
    val paused: Boolean get() = mode == GuardMode.PAUSE
}

object ThermalGuard {
    const val NORMAL_RUN_MS = 100L
    const val NORMAL_REST_MS = 1000L
    const val THROTTLE_RUN_MS = 20L
    const val THROTTLE_REST_MS = 800L
    const val THROTTLE_TEMP_C = 38f
    const val PAUSE_TEMP_C = 41f
    const val PAUSE_BATTERY_PCT = 20
    const val THERMAL_MODERATE = 2
    const val THERMAL_SEVERE = 3

    fun decide(s: ThermalSample): GuardDecision {
        // Battery first: it is unambiguous and cheap.
        if (s.batteryLevelPct in 0..PAUSE_BATTERY_PCT - 1) {
            return GuardDecision(GuardMode.PAUSE, 0, 0, "battery ${s.batteryLevelPct}%")
        }
        if (s.thermalStatus >= THERMAL_SEVERE || s.batteryTempC >= PAUSE_TEMP_C) {
            val why = if (s.thermalStatus >= THERMAL_SEVERE) "thermal ${s.thermalName}" else "batteryTempC ${s.batteryTempC}"
            return GuardDecision(GuardMode.PAUSE, 0, 0, why)
        }
        if (s.thermalStatus == THERMAL_MODERATE || s.batteryTempC >= THROTTLE_TEMP_C) {
            val why = if (s.thermalStatus == THERMAL_MODERATE) "thermal MODERATE" else "batteryTempC ${s.batteryTempC}"
            return GuardDecision(GuardMode.THROTTLE, THROTTLE_RUN_MS, THROTTLE_REST_MS, why)
        }
        return GuardDecision(GuardMode.NORMAL, NORMAL_RUN_MS, NORMAL_REST_MS, "normal")
    }
}

/**
 * The guard as a state machine, so the UI and the log can say what happened and
 * when: which cycle time is in force, why it paused, and when it resumed.
 */
class GuardStateMachine(private val clock: () -> Long = { System.currentTimeMillis() }) {

    var mode: GuardMode = GuardMode.NORMAL
        private set
    var pauseReason: String = ""
        private set
    var pausedAtMs: Long = 0
        private set
    var resumedAtMs: Long = 0
        private set
    var transitions: Int = 0
        private set
    var last: GuardDecision = GuardDecision(GuardMode.NORMAL, ThermalGuard.NORMAL_RUN_MS, ThermalGuard.NORMAL_REST_MS, "start")
        private set

    fun update(sample: ThermalSample): GuardDecision {
        val d = ThermalGuard.decide(sample)
        if (d.mode != mode) {
            transitions++
            if (d.mode == GuardMode.PAUSE) {
                pausedAtMs = clock()
                pauseReason = d.reason
            } else if (mode == GuardMode.PAUSE) {
                resumedAtMs = clock()
                pauseReason = ""
            }
        }
        mode = d.mode
        last = d
        return d
    }

    fun reset() {
        mode = GuardMode.NORMAL
        pauseReason = ""
        pausedAtMs = 0
        resumedAtMs = 0
        transitions = 0
        last = GuardDecision(GuardMode.NORMAL, ThermalGuard.NORMAL_RUN_MS, ThermalGuard.NORMAL_REST_MS, "reset")
    }
}

/** One learning cycle the service ran, for the log line. */
data class BgCycle(
    val teachSerial: Int,
    val recallHits: Int,
    val recallTotal: Int,
) {
    val recallText: String get() = "$recallHits/$recallTotal"
    val teachText: String get() = if (teachSerial > 0) "#$teachSerial" else "none"
}

/**
 * One line of `bg_learn.log`. Structured, one record per line, greppable:
 *
 *   2026-12-14T18:30:01Z app=0.2.0-mvp(3) seed=42 mode=NORMAL thermal=NONE
 *   battTempC=31.4 level=88 run=100 rest=1000 cycle=1 teach=#7 recall=10/10
 *
 * A transition also records `event=pause reason=…` or `event=resume`.
 */
fun formatBgLearnLine(
    atMs: Long,
    appVersion: String,
    seed: Int,
    sample: ThermalSample,
    decision: GuardDecision,
    cycleIndex: Int,
    cycle: BgCycle?,
    event: String = "",
    resumedAtMs: Long = 0,
): String {
    val sb = StringBuilder()
    sb.append(isoUtc(atMs))
    sb.append(" app=").append(appVersion)
    sb.append(" seed=").append(seed)
    sb.append(" mode=").append(decision.mode.name)
    sb.append(" thermal=").append(sample.thermalName)
    sb.append(" battTempC=").append(formatTempC(sample.batteryTempC))
    sb.append(" level=").append(sample.batteryLevelPct)
    sb.append(" run=").append(decision.runMs)
    sb.append(" rest=").append(decision.restMs)
    sb.append(" cycle=").append(cycleIndex)
    if (event.isNotEmpty()) sb.append(" event=").append(event)
    if (decision.mode == GuardMode.PAUSE) sb.append(" reason=").append(decision.reason)
    if (resumedAtMs > 0) sb.append(" resumedAt=").append(isoUtc(resumedAtMs))
    if (cycle != null) {
        sb.append(" teach=").append(cycle.teachText)
        sb.append(" recall=").append(cycle.recallText)
    }
    return sb.toString()
}

/** 31.4 -> "31.4" (one decimal, no locale surprises). */
fun formatTempC(c: Float): String {
    if (c.isNaN()) return "nan"
    val tenths = kotlin.math.round(c * 10f).toInt()
    val sign = if (tenths < 0) "-" else ""
    val a = kotlin.math.abs(tenths)
    return "$sign${a / 10}.${a % 10}"
}

/** UTC ISO-8601 with a 'Z', second resolution — stable in tests on any locale. */
fun isoUtc(ms: Long): String {
    val totalSeconds = Math.floorDiv(ms, 1000L)
    val days = Math.floorDiv(totalSeconds, 86400L)
    val secsOfDay = (totalSeconds - days * 86400L).toInt()
    val (y, m, d) = civilFromDays(days)
    val hh = secsOfDay / 3600
    val mm = (secsOfDay % 3600) / 60
    val ss = secsOfDay % 60
    fun p2(v: Int) = if (v < 10) "0$v" else "$v"
    return "$y-${p2(m)}-${p2(d)}T${p2(hh)}:${p2(mm)}:${p2(ss)}Z"
}

/** Howard Hinnant's civil_from_days, so no java.time dependency in unit tests. */
private fun civilFromDays(z0: Long): Triple<Int, Int, Int> {
    var z = z0 + 719468L
    val era = (if (z >= 0) z else z - 146096L) / 146097L
    val doe = z - era * 146097L
    val yoe = (doe - doe / 1460L + doe / 36524L - doe / 146096L) / 365L
    val y = yoe + era * 400L
    val doy = doe - (365L * yoe + yoe / 4L - yoe / 100L)
    val mp = (5L * doy + 2L) / 153L
    val d = doy - (153L * mp + 2L) / 5L + 1L
    val m = if (mp < 10L) mp + 3L else mp - 9L
    return Triple((y + if (m <= 2L) 1L else 0L).toInt(), m.toInt(), d.toInt())
}
