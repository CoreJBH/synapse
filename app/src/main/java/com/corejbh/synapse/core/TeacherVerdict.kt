package com.corejbh.synapse.core

/**
 * Stage B — the one shape a teacher (a local small LLM, or the deterministic
 * rule-based fallback) is allowed to answer in.
 *
 * The teacher never speaks in free text to the rest of the app. It produces one
 * JSON object that must satisfy [TeacherVerdictSchema]:
 *
 *     {"verdict":"CORRECT","correction":"...","reward":0.25,
 *      "confidence":0.82,"originTag":"TEACHER_HINT"}
 *
 * [TeacherVerdictParser] is strict on purpose: a missing field, an unknown
 * field, a duplicate key, a wrong type, a value outside its range or trailing
 * garbage turns into [TeacherVerdictKind.REJECT] instead of a half-trusted
 * answer. A teacher that cannot follow the schema is a teacher whose answer is
 * not used.
 *
 * Money-like values are integers here even though the wire format is decimal:
 * confidence and reward are carried as **ppm** (1.0 == 1,000,000) so the gate
 * `confidence < 0.65` is an integer comparison (`649_000 < 650_000`) and a
 * decimal in the JSON is converted once, exactly, with no float in the decision.
 */

/** Where a stored memory came from. Rank decides who may overwrite whom. */
enum class OriginTag(val rank: Int) {
    /** The user said it. Nothing the teacher says may replace it. */
    USER_EXPLICIT(3),

    /** Synapse's own learned memory (SNN assembly + LifeHD slot). */
    SYNAPSE_MEMORY(2),

    /** Teacher-generated text that passed the confidence gate and was applied. */
    TEACHER_HINT(1),

    /** Teacher output kept for inspection only — never a fact, never recalled as one. */
    TEACHER_QUARANTINE(0);

    companion object {
        fun fromLiteral(text: String): OriginTag? = entries.firstOrNull { it.name == text }
    }
}

enum class TeacherVerdictKind {
    /** The teacher agrees with the `before` prediction; reward only. */
    PASS,

    /** The teacher offers a replacement text ([TeacherVerdict.correction]). */
    CORRECT,

    /** The teacher does not know; nothing may be promoted. */
    UNCERTAIN,

    /** Schema/authority refusal; nothing may be promoted. */
    REJECT,
}

/**
 * One validated teacher answer.
 *
 * @param rewardPpm -1,000,000..+1,000,000 (= -1.0..+1.0), what the answer is worth
 *   to the memory it judges.
 * @param confidencePpm 0..1,000,000; below [TeacherVerdictSchema.CONFIDENCE_GATE_PPM]
 *   the answer is quarantined instead of promoted.
 */
data class TeacherVerdict(
    val kind: TeacherVerdictKind,
    val correction: String,
    val rewardPpm: Int,
    val confidencePpm: Int,
    val originTag: OriginTag,
)

/** The fixed schema: field names, the GBNF grammar and every numeric bound. */
object TeacherVerdictSchema {

    /** `confidence < 0.65` is quarantined — Kaya's required gate. */
    const val CONFIDENCE_GATE_PPM = 650_000

    const val CONFIDENCE_MAX_PPM = 1_000_000
    const val REWARD_LIMIT_PPM = 1_000_000

    /**
     * Decimal places a teacher may write. Six is exactly ppm, so every digit the
     * wire format offers is a digit the gate can decide; a seventh digit would
     * have to be rounded away, and rounding is how `0.6499999` used to become
     * `0.650` (= 650,000 ppm) and pass the 0.65 gate. More digits than this are
     * refused instead of rounded down or up.
     */
    const val DECIMAL_DIGITS = 6

    /** A correction longer than this is refused rather than stored. */
    const val CORRECTION_MAX_CHARS = 512

    /** Field names, in the order the grammar emits them. */
    val REQUIRED_FIELDS = listOf("verdict", "correction", "reward", "confidence", "originTag")

    val VERDICT_LITERALS = TeacherVerdictKind.entries.map { it.name }
    val ORIGIN_LITERALS = OriginTag.entries.map { it.name }

    /** The GBNF handed to `llama.cpp` so a local model can only emit this object. */
    const val GBNF: String = TEACHER_VERDICT_GBNF

    /**
     * The schema for a value that may be applied at all: the teacher's own text
     * can only be a hint. A verdict claiming [OriginTag.USER_EXPLICIT] or
     * [OriginTag.SYNAPSE_MEMORY] is a teacher trying to hand itself the user's
     * authority, and [TeacherBridge] refuses it.
     */
    val APPLICABLE_TAGS = setOf(OriginTag.TEACHER_HINT, OriginTag.TEACHER_QUARANTINE)
}

/**
 * GBNF for llama.cpp — the grammar, not a suggestion.
 *
 * It constrains **shape**: one flat object, the five fields in this order, the
 * four verdict literals, the four origin literals, a JSON string and a plain
 * decimal of at most six fraction digits (ppm). Range (`-1.0..+1.0`, `0.0..1.0`)
 * and cross-field rules cannot be expressed in GBNF, so [TeacherVerdictParser]
 * re-checks everything the grammar could not.
 */
const val TEACHER_VERDICT_GBNF = """root ::= "{" ws "\"verdict\"" ws ":" ws verdict ws "," ws "\"correction\"" ws ":" ws string ws "," ws "\"reward\"" ws ":" ws number ws "," ws "\"confidence\"" ws ":" ws number ws "," ws "\"originTag\"" ws ":" ws origin ws "}"
verdict ::= "\"PASS\"" | "\"CORRECT\"" | "\"UNCERTAIN\"" | "\"REJECT\""
origin ::= "\"USER_EXPLICIT\"" | "\"SYNAPSE_MEMORY\"" | "\"TEACHER_HINT\"" | "\"TEACHER_QUARANTINE\""
string ::= "\"" ( [^"\\] | "\\" . )* "\""
number ::= "-"? ( "0" | [1-9] [0-9]* ) ( "." [0-9]{1,6} )?
ws ::= [ \t\n\r]*"""

/** Encoder used by the rule-based teacher and by the tests — never hand-built JSON. */
object TeacherVerdictJson {

    fun encode(v: TeacherVerdict): String =
        "{" +
            "\"verdict\":\"${v.kind.name}\"," +
            "\"correction\":${quote(v.correction)}," +
            "\"reward\":${decimal(v.rewardPpm)}," +
            "\"confidence\":${decimal(v.confidencePpm)}," +
            "\"originTag\":\"${v.originTag.name}\"" +
            "}"

    fun quote(text: String): String {
        val sb = StringBuilder(text.length + 2)
        sb.append('"')
        for (c in text) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (c < ' ') sb.append("\\u").append(c.code.toString(16).padStart(4, '0'))
                else sb.append(c)
            }
        }
        sb.append('"')
        return sb.toString()
    }

    /** Exact ppm -> decimal text: 650_000 -> "0.65", -1_000_000 -> "-1", 0 -> "0". */
    fun decimal(ppm: Int): String {
        val negative = ppm < 0
        val mag = if (negative) -ppm.toLong() else ppm.toLong()
        val whole = mag / 1_000_000L
        val frac = (mag % 1_000_000L).toString().padStart(6, '0').trimEnd('0')
        val body = if (frac.isEmpty()) "$whole" else "$whole.$frac"
        return if (negative) "-$body" else body
    }
}

/** The result of reading one teacher answer — never a partially trusted verdict. */
sealed class TeacherParse {
    data class Accepted(val verdict: TeacherVerdict) : TeacherParse()

    /** [reason] is a stable machine word (`schema:missing-field:reward`, ...). */
    data class Rejected(val reason: String) : TeacherParse()
}

/**
 * A strict, dependency-free JSON reader for exactly one flat object.
 *
 * Deliberately narrower than JSON: no arrays, no nested objects, no booleans,
 * no `null`, no exponents, no duplicate keys, no unknown keys, no trailing
 * bytes. The teacher's answer has one shape; anything else is [TeacherParse.Rejected].
 */
object TeacherVerdictParser {

    fun parse(raw: String): TeacherParse {
        if (raw.isBlank()) return TeacherParse.Rejected("schema:empty")

        val r = Reader(raw)
        r.ws()
        if (!r.expect('{')) return TeacherParse.Rejected("schema:not-an-object")
        r.ws()

        val values = LinkedHashMap<String, Any>()
        val numbers = HashSet<String>()

        if (r.peek() == '}') {
            r.advance()
            r.ws()
            if (!r.atEnd()) return TeacherParse.Rejected("schema:trailing-data")
            return TeacherParse.Rejected("schema:missing-field:verdict")
        }

        while (true) {
            r.ws()
            val key = r.readString() ?: return TeacherParse.Rejected("schema:key-not-a-string")
            if (values.containsKey(key)) return TeacherParse.Rejected("schema:duplicate-field:$key")
            r.ws()
            if (!r.expect(':')) return TeacherParse.Rejected("schema:missing-colon")
            r.ws()
            val first = r.peek() ?: return TeacherParse.Rejected("schema:truncated")
            val value: Any = when {
                first == '"' -> r.readString() ?: return TeacherParse.Rejected("schema:bad-string")
                first == '-' || first.isDigit() -> {
                    val text = r.readNumber() ?: return TeacherParse.Rejected("schema:bad-number")
                    numbers += key
                    text
                }
                first == '{' || first == '[' -> return TeacherParse.Rejected("schema:nested-value")
                else -> return TeacherParse.Rejected("schema:unsupported-value")
            }
            values[key] = value
            r.ws()
            when {
                r.expect(',') -> Unit
                r.expect('}') -> break
                else -> return TeacherParse.Rejected("schema:expected-comma-or-brace")
            }
        }

        r.ws()
        if (!r.atEnd()) return TeacherParse.Rejected("schema:trailing-data")

        for (field in TeacherVerdictSchema.REQUIRED_FIELDS) {
            if (!values.containsKey(field)) return TeacherParse.Rejected("schema:missing-field:$field")
        }
        for (field in values.keys) {
            if (field !in TeacherVerdictSchema.REQUIRED_FIELDS) {
                return TeacherParse.Rejected("schema:unknown-field:$field")
            }
        }

        val kindText = values["verdict"] as? String
            ?: return TeacherParse.Rejected("schema:verdict-not-a-string")
        val kind = TeacherVerdictKind.entries.firstOrNull { it.name == kindText }
            ?: return TeacherParse.Rejected("schema:verdict-not-allowed:$kindText")

        val correction = values["correction"] as? String
            ?: return TeacherParse.Rejected("schema:correction-not-a-string")
        if (correction.length > TeacherVerdictSchema.CORRECTION_MAX_CHARS) {
            return TeacherParse.Rejected("schema:correction-too-long")
        }

        if ("reward" !in numbers) return TeacherParse.Rejected("schema:reward-not-a-number")
        val rewardText = values["reward"] as String
        if (fractionDigits(rewardText) > TeacherVerdictSchema.DECIMAL_DIGITS) {
            // 0.6499999 must never be rounded up to the 0.65 gate.
            return TeacherParse.Rejected("schema:reward-precision")
        }
        val reward = numberToPpm(rewardText)
            ?: return TeacherParse.Rejected("schema:reward-format")
        if (reward < -TeacherVerdictSchema.REWARD_LIMIT_PPM || reward > TeacherVerdictSchema.REWARD_LIMIT_PPM) {
            return TeacherParse.Rejected("schema:reward-out-of-range")
        }

        if ("confidence" !in numbers) return TeacherParse.Rejected("schema:confidence-not-a-number")
        val confidenceText = values["confidence"] as String
        if (fractionDigits(confidenceText) > TeacherVerdictSchema.DECIMAL_DIGITS) {
            return TeacherParse.Rejected("schema:confidence-precision")
        }
        val confidence = numberToPpm(confidenceText)
            ?: return TeacherParse.Rejected("schema:confidence-format")
        if (confidence < 0 || confidence > TeacherVerdictSchema.CONFIDENCE_MAX_PPM) {
            return TeacherParse.Rejected("schema:confidence-out-of-range")
        }

        val originText = values["originTag"] as? String
            ?: return TeacherParse.Rejected("schema:origin-not-a-string")
        val origin = OriginTag.fromLiteral(originText)
            ?: return TeacherParse.Rejected("schema:origin-not-allowed:$originText")

        return TeacherParse.Accepted(
            TeacherVerdict(
                kind = kind,
                correction = correction,
                rewardPpm = reward,
                confidencePpm = confidence,
                originTag = origin,
            )
        )
    }

    // --------------------------------------------------------------- numbers
    private val NUMBER = Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?")

    /**
     * Exact decimal -> ppm. No `Double` anywhere: the decision must not depend
     * on the platform's floating-point parser, and `0.649` must be exactly
     * 649,000 so the 0.65 gate is decided the same way on every phone.
     *
     * At most six fraction digits are accepted. More than that is refused
     * (`null`) rather than rounded: `0.6499999` is *below* the gate, and rounding
     * it to `0.650` used to promote a case the teacher was not confident about.
     */
    fun numberToPpm(text: String): Int? {
        if (!NUMBER.matches(text)) return null
        val negative = text.startsWith('-')
        val body = if (negative) text.substring(1) else text
        val dot = body.indexOf('.')
        val intText = if (dot < 0) body else body.substring(0, dot)
        val fracText = if (dot < 0) "" else body.substring(dot + 1)
        if (intText.length > 7) return null // can never be inside any field's range
        if (fracText.length > TeacherVerdictSchema.DECIMAL_DIGITS) return null // no rounding
        var ppm = intText.toLong() * 1_000_000L
        if (fracText.isNotEmpty()) {
            ppm += fracText.padEnd(TeacherVerdictSchema.DECIMAL_DIGITS, '0').toLong()
        }
        val signed = if (negative) -ppm else ppm
        if (signed > Int.MAX_VALUE || signed < Int.MIN_VALUE) return null
        return signed.toInt()
    }

    /** Digits after the decimal point, 0 when there is none. */
    fun fractionDigits(text: String): Int {
        val dot = text.indexOf('.')
        return if (dot < 0) 0 else text.length - dot - 1
    }

    // ---------------------------------------------------------------- reader
    private class Reader(private val s: String) {
        private var i = 0

        fun atEnd(): Boolean = i >= s.length
        fun peek(): Char? = if (i < s.length) s[i] else null
        fun advance() { i++ }
        fun expect(c: Char): Boolean {
            if (peek() == c) { i++; return true }
            return false
        }

        fun ws() {
            while (i < s.length && (s[i] == ' ' || s[i] == '\t' || s[i] == '\n' || s[i] == '\r')) i++
        }

        /** Reads a JSON string (assumes the cursor is on the opening quote). */
        fun readString(): String? {
            if (!expect('"')) return null
            val sb = StringBuilder()
            while (i < s.length) {
                val c = s[i]
                when {
                    c == '"' -> { i++; return sb.toString() }
                    c == '\\' -> {
                        if (i + 1 >= s.length) return null
                        when (val e = s[i + 1]) {
                            '"' -> { sb.append('"'); i += 2 }
                            '\\' -> { sb.append('\\'); i += 2 }
                            '/' -> { sb.append('/'); i += 2 }
                            'b' -> { sb.append('\b'); i += 2 }
                            'f' -> { sb.append('\u000C'); i += 2 }
                            'n' -> { sb.append('\n'); i += 2 }
                            'r' -> { sb.append('\r'); i += 2 }
                            't' -> { sb.append('\t'); i += 2 }
                            'u' -> {
                                if (i + 6 > s.length) return null
                                val hex = s.substring(i + 2, i + 6)
                                val code = hex.toIntOrNull(16) ?: return null
                                sb.append(code.toChar())
                                i += 6
                            }
                            else -> {
                                if (e < ' ') return null
                                // GBNF allows "\" . — keep the literal character.
                                sb.append(e)
                                i += 2
                            }
                        }
                    }
                    c < ' ' -> return null // a raw control character is not JSON
                    else -> { sb.append(c); i++ }
                }
            }
            return null // unterminated
        }

        fun readNumber(): String? {
            val start = i
            if (peek() == '-') i++
            val digitStart = i
            while (i < s.length && s[i].isDigit()) i++
            if (i == digitStart) return null
            if (peek() == '.') {
                i++
                val fracStart = i
                while (i < s.length && s[i].isDigit()) i++
                if (i == fracStart) return null
            }
            return s.substring(start, i)
        }
    }
}
