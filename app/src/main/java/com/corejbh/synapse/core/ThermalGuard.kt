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
 *
 * Stage A adds BURST, and only where the phone is already paying for the power:
 *
 *   calm + charging or screen off, battTempC < 37 °C,
 *   battery >= 30 % (or charging), thermal NONE / LIGHT
 *                                           burst     400 ms run / 100 ms rest
 *
 * "Calm" is the point: a phone on a charger or with its screen off is not in a
 * hand and not in a pocket, so the extra heat has somewhere to go. Burst never
 * overrides the guard — THROTTLE and PAUSE are decided first and cancel it in
 * the same sample, which is what `BurstGuardTest` pins. The step size, the
 * teach/save cadence and the model itself are untouched: burst changes how long
 * one cycle runs, nothing else.
 */
enum class GuardMode { NORMAL, BURST, THROTTLE, PAUSE }

/** One reading of the phone's thermal and power state. */
data class ThermalSample(
    /** PowerManager.THERMAL_STATUS_* (0 NONE … 6 SHUTDOWN), -1 when unknown (< API 29). */
    val thermalStatus: Int,
    val batteryTempC: Float,
    val batteryLevelPct: Int,
    /** USB / AC / wireless power connected (BatteryManager EXTRA_PLUGGED / EXTRA_STATUS). */
    val charging: Boolean = false,
    /** PowerManager.isInteractive: true while the screen is on. */
    val screenOn: Boolean = true,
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
    const val THERMAL_LIGHT = 1
    const val THERMAL_SEVERE = 3

    // Burst: only while calm (charging or screen off) and comfortably cool.
    // 400 / 100 ms is 80 % duty against NORMAL's 9 %, so a charge-time hour does
    // about nine times the learning of an hour in a pocket. The guard is
    // re-sampled every 500 ms, so a warm phone falls to THROTTLE or PAUSE within
    // one burst cycle.
    const val BURST_RUN_MS = 400L
    const val BURST_REST_MS = 100L
    const val BURST_TEMP_C = 37f
    const val BURST_BATTERY_PCT = 30

    fun decide(s: ThermalSample): GuardDecision {
        // Guard first, burst last: a hot or hungry phone is never "bursty",
        // whatever the charger or the screen is doing.
        //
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
        if (burstAllowed(s)) {
            return GuardDecision(GuardMode.BURST, BURST_RUN_MS, BURST_REST_MS, burstReason(s))
        }
        return GuardDecision(GuardMode.NORMAL, NORMAL_RUN_MS, NORMAL_REST_MS, "normal")
    }

    /**
     * May this sample run the burst duty cycle?
     *
     * Every clause is conservative, and each one alone can say no:
     *  - the phone must be calm: charging, or the screen is off (out of a hand);
     *  - the battery temperature must be known and below 37 °C — an unreadable
     *    sensor counts as "not safe", because burst is the one mode that raises
     *    the phone's own heat;
     *  - the thermal service must be a **known** NONE / LIGHT — MODERATE already
     *    throttled, and an unknown status (`-1`: no thermal service, or below
     *    API 29) is treated as "not verified cool" because burst is exactly the
     *    mode that raises the phone's own heat;
     *  - at least 30 % battery unless it is charging (a long burst on a low
     *    battery is a phone that dies in a bag).
     */
    fun burstAllowed(s: ThermalSample): Boolean {
        if (!(s.charging || !s.screenOn)) return false
        if (s.batteryTempC.isNaN()) return false
        if (s.batteryTempC >= BURST_TEMP_C) return false
        if (s.thermalStatus !in 0..THERMAL_LIGHT) return false
        if (!s.charging && s.batteryLevelPct < BURST_BATTERY_PCT) return false
        return true
    }

    private fun burstReason(s: ThermalSample): String =
        if (s.charging) "burst: charging, ${formatTempC(s.batteryTempC)} °C"
        else "burst: screen off, ${formatTempC(s.batteryTempC)} °C"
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

/**
 * The per-cycle work every guard mode shares, in one place so no mode can
 * quietly change it (Stage A / Kaya criterion ②).
 *
 * Burst only raises how much wall-clock time one cycle gets; the native call
 * stays `core.step(STEP_CHUNK)` and the teach + save checkpoint stays every
 * [TEACH_EVERY]th cycle. `BurstGuardTest.sameStepsSameState` walks both modes
 * and requires exactly that.
 */
object BgDuty {
    /** Steps handed to one `SynapseCore.step()` call. Never mode-dependent. */
    const val STEP_CHUNK = 20

    /** Teach + checkpoint cadence, counted in cycles. Never mode-dependent. */
    const val TEACH_EVERY = 5

    /** True when this cycle also teaches (and therefore saves a checkpoint). */
    fun teachesOn(cycleIndex: Int): Boolean = cycleIndex % TEACH_EVERY == 0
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
 *   battTempC=31.4 level=88 charge=0 screen=1 run=100 rest=1000 cycle=1 teach=#7 recall=10/10
 *
 * A transition also records `event=pause reason=…`, `event=resume`,
 * `event=burst` (entered burst) or `event=burst-off` (left it for another mode).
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
    wakeHeld: Boolean = false,
): String {
    val sb = StringBuilder()
    sb.append(isoUtc(atMs))
    sb.append(" app=").append(appVersion)
    sb.append(" seed=").append(seed)
    sb.append(" mode=").append(decision.mode.name)
    sb.append(" thermal=").append(sample.thermalName)
    sb.append(" battTempC=").append(formatTempC(sample.batteryTempC))
    sb.append(" level=").append(sample.batteryLevelPct)
    // Why the duty cycle is what it is: burst needs charging or a dark screen.
    sb.append(" charge=").append(if (sample.charging) 1 else 0)
    sb.append(" screen=").append(if (sample.screenOn) 1 else 0)
    // v0.6.3: whether PARTIAL_WAKE_LOCK (Synapse:BgLearning) was held for this line —
    // Kaya's battery-guard QA reads `wake=0` on Cooldown and `wake=1` while learning.
    sb.append(" wake=").append(if (wakeHeld) 1 else 0)
    sb.append(" run=").append(decision.runMs)
    sb.append(" rest=").append(decision.restMs)
    sb.append(" cycle=").append(cycleIndex)
    if (event.isNotEmpty()) sb.append(" event=").append(event)
    // v0.6.6: a THROTTLE line carries no pause reason of its own, so the thermal
    // drain hold (`event=teacher-drain-paused reason=THROTTLE`) prints its reason
    // here as well — the word in the log is the word on the Lab row.
    if (decision.mode == GuardMode.PAUSE ||
        (event == "teacher-drain-paused" && decision.reason.isNotEmpty())
    ) {
        sb.append(" reason=").append(decision.reason)
    }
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
