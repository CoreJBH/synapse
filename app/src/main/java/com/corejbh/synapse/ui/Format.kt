package com.corejbh.synapse.ui

/** Number formatting shared by every screen. Pure Kotlin, no Compose imports,
 *  so the JVM unit tests can check it without an Android runtime. */

/** "1234567" -> "1,234,567" without a formatter per frame. */
fun groupDigits(value: Int): String = groupDigits(value.toLong())

/** v0.6.8 — the int64 counters (timestep, LTP/LTD) are formatted as Long. */
fun groupDigits(value: Long): String {
    if (value == Long.MIN_VALUE) return "-9,223,372,036,854,775,808"
    val negative = value < 0
    var v = if (negative) -value else value
    val sb = StringBuilder()
    while (v >= 1000L) {
        val part = (v % 1000L).toInt()
        sb.insert(0, part.toString().padStart(3, '0'))
        sb.insert(0, ',')
        v /= 1000L
    }
    sb.insert(0, v.toString())
    if (negative) sb.insert(0, '-')
    return sb.toString()
}

/** -73000 uV -> "-73.000" (mV) */
fun microVoltsToMv(uv: Int): String {
    val sign = if (uv < 0) "-" else ""
    val abs = kotlin.math.abs(uv.toLong())
    val whole = abs / 1000
    val frac = (abs % 1000).toString().padStart(3, '0')
    return "$sign$whole.$frac"
}

/** 0..1000000 ppm -> "0.000" */
fun ppmToString(ppm: Int): String {
    val clamped = ppm.coerceIn(0, 1_000_000)
    val whole = clamped / 1_000_000
    val frac = ((clamped % 1_000_000) / 1000).toString().padStart(3, '0')
    return "$whole.$frac"
}

/** -9765 ppm -> "-0.009"; cosine similarities can be negative, so do not clamp to 0. */
fun signedPpmToString(ppm: Int): String {
    val clamped = ppm.coerceIn(-1_000_000, 1_000_000)
    val sign = if (clamped < 0) "-" else ""
    val abs = kotlin.math.abs(clamped.toLong())
    val whole = abs / 1_000_000
    val frac = ((abs % 1_000_000) / 1000).toString().padStart(3, '0')
    return "$sign$whole.$frac"
}
