package com.corejbh.synapse.core

import java.io.File

/**
 * Learning without anyone pressing anything (0.9.0).
 *
 * A memory that is only repeated to itself does not get better: replaying its own text
 * changed nothing on the bench. Being asked in other words, and strengthening only what
 * was missed, does (HANDOFF 5w). So while the phone rests, this asks a memory a question,
 * looks at what the network recalls, and relearns only a miss.
 *
 *   pick the memory that is due  →  a question about it  →  recall
 *     right               ask again later, each time later than the last
 *     missed or barely    strengthen the question's inputs toward the memory, check that
 *                         nothing else broke, ask again soon in other words
 *
 * Where the questions come from: a shipped fact brings its own. For what the user said,
 * and for shipped facts past those, the on-device model writes one and then has to say
 * itself that the memory answers it. It never adds a fact.
 *
 * Android-free: the engine, the model and the clock are interfaces, so `SelfQuizTest`
 * drives the same code the phone runs.
 */
interface QuizCore {
    fun learningEnabled(): Boolean

    /** Every memory: its serial and its sentence. */
    fun memories(): List<QuizMemory>

    /** Recall [cue] and say which memory answered (-1 = none) and how well. */
    fun ask(cue: String): QuizRecall
    fun teach(text: String): Int
    fun reinforce(serial: Int, cue: String): Int
    fun snapshot(): ByteArray?
    fun restore(bytes: ByteArray): Boolean
    fun save()
}

data class QuizMemory(val serial: Int, val text: String)

data class QuizRecall(val serial: Int, val scorePpm: Int, val thresholdPpm: Int)

/** The model, asked for one short text. Null or blank means it could not answer. */
fun interface QuizWriter {
    fun write(prompt: String, grammar: String, maxTokens: Int, temperature: Float): String?
}

/** What is known about one memory's training. */
data class QuizCard(
    val text: String,
    /** Right answers in a row; decides how long it is left alone. */
    val level: Int = 0,
    val dueAtMs: Long = 0L,
    val asked: Int = 0,
    /** The questions asked last, oldest first. A later relearning must not break them. */
    val questions: List<String> = emptyList(),
)

data class QuizStats(
    /** Questions asked since the start. */
    val asked: Long = 0L,
    /** Memories that were strengthened because a question missed them. */
    val relearned: Long = 0L,
    /** Relearnings taken back because another memory would have suffered. */
    val undone: Long = 0L,
    /** The last [RECENT] first answers, newest last: `1` right, `0` not. */
    val recent: String = "",
    /** Shipped facts taught, and the day (epoch day) and number of the newest ones. */
    val packDay: Long = 0L,
    val packToday: Int = 0,
    /** Questions of the model refused in a row. */
    val refused: Int = 0,
    /** No question is asked of the model before this time. */
    val modelRestUntilMs: Long = 0L,
) {
    /** Share of the recent questions answered right at the first try, or null with none. */
    val rightPercent: Int?
        get() = if (recent.isEmpty()) null else recent.count { it == '1' } * 100 / recent.length

    fun answered(right: Boolean): QuizStats =
        copy(asked = asked + 1, recent = (recent + if (right) '1' else '0').takeLast(RECENT))

    companion object {
        const val RECENT = 100
    }
}

data class QuizState(
    val cards: Map<String, QuizCard> = emptyMap(),
    val stats: QuizStats = QuizStats(),
)

/** What one [SelfQuiz.step] did. */
sealed interface QuizStep {
    /** A shipped fact is new in the memory. */
    data class Learned(val fact: String) : QuizStep

    /** The memory answered its question. */
    data class Right(val memory: String, val question: String) : QuizStep

    /** It did not, or barely; [kept] says whether the relearning stayed. */
    data class Relearned(val memory: String, val question: String, val kept: Boolean) : QuizStep

    /** A newer sentence about the same thing answered instead: nothing to correct. */
    data class Superseded(val memory: String) : QuizStep

    /** The model's question was no good, or there was no model. */
    data class NoQuestion(val memory: String) : QuizStep

    /** Nothing is due. */
    data class Idle(val nextDueAtMs: Long) : QuizStep
}

/** Pure decisions, one place each. */
object QuizRules {

    /** How long a memory is left alone after `level` right answers in a row. */
    private val WAIT_MS = longArrayOf(
        0L,
        DAY_MS,
        3 * DAY_MS,
        7 * DAY_MS,
        21 * DAY_MS,
        60 * DAY_MS,
    )

    fun waitAfterRight(level: Int): Long = WAIT_MS[level.coerceIn(1, WAIT_MS.lastIndex)]

    /** Relearned just now: ask again soon, but not in the same breath. */
    const val WAIT_AFTER_MISS_MS = 60 * 60_000L

    /** The model had no usable question for this memory. */
    const val WAIT_NO_QUESTION_MS = 6 * 60 * 60_000L

    /** Refused questions in a row before the model is left alone for [WAIT_NO_QUESTION_MS]. */
    const val MAX_REFUSED = 12

    /** Questions kept per memory. */
    const val KEEP_QUESTIONS = 3

    /** Shipped facts per day, so the user's own memories are never flooded. */
    const val PACK_PER_DAY = 30

    /** Shipped facts stop here; the rest of the 1,024 places are the user's. */
    const val PACK_UNTIL_MEMORIES = 700

    /** Found, but this close to not being found counts as a miss. */
    fun barely(r: QuizRecall): Boolean = r.scorePpm < r.thresholdPpm.toLong() * 5 / 4

    /**
     * Is this sentence worth a question? Small talk ("안녕", "고마워") is stored by chat
     * but says nothing that could be asked.
     */
    fun askable(text: String): Boolean {
        val t = text.trim()
        return t.count { it.isLetterOrDigit() } >= 5 && t.any { it == ' ' } && !ChatTurnPolicy.isQuestion(t)
    }

    /** "회의실은 3층이야" and "회의실은 5층이야" are about the same thing. */
    fun sameSubject(a: String, b: String): Boolean {
        val subject = SUBJECT.find(a)?.value ?: return false
        return b.startsWith(subject)
    }

    private val SUBJECT = Regex("^.+?(은|는|이|가) ")

    /**
     * The question inside a model's answer, or null when it is not one that may teach.
     *
     * A bad question would tie its words to the wrong memory, so this is strict: one
     * line, really a question, not the sentence itself, about something the sentence
     * mentions, and in the sentence's own script.
     */
    fun usableQuestion(raw: String?, memory: String, asked: List<String>): String? {
        val line = raw.orEmpty().lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: return null
        val q = line.removePrefix("질문:").removePrefix("Q:").trim().trim('"', '\'', '“', '”', '*').trim()
        if (q.length !in 4..60 || '<' in q || '\uFFFD' in q) return null
        if (!q.endsWith("?") && !ChatTurnPolicy.isQuestion(q)) return null
        if (q in asked || q.trimEnd('?').trim() == memory.trim()) return null
        if (memory.length >= 8 && q.contains(memory.trim().trimEnd('.'))) return null
        if (q.any(::isHan) && memory.none(::isHan)) return null
        if (memory.any(::isHangul) && q.none(::isHangul)) return null
        val known = pairs(memory)
        return q.takeIf { pairs(q).any { it in known } }
    }

    private fun pairs(s: String): Set<String> =
        s.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).flatMap { it.windowed(2) }.toSet()

    private fun isHan(c: Char) = c in '\u4E00'..'\u9FFF'
    private fun isHangul(c: Char) = c in '가'..'힣'

    fun questionPrompt(memory: String, asked: List<String>): String = turn(
        buildString {
            append("다음 사실을 떠올리게 하는 짧은 질문을 한 문장으로 하나만 써. ")
            append("친구에게 묻듯이, 사실에 있는 말과 조금 다르게 물어. 답은 쓰지 마.\n\n")
            append("사실: ").append(ChatReplyPrompt.oneLine(memory, 200))
            if (asked.isNotEmpty()) {
                append("\n이미 물은 질문: ").append(ChatReplyPrompt.oneLine(asked.joinToString(" / "), 200))
            }
        },
    )

    fun checkPrompt(memory: String, question: String): String = turn(
        "사실: ${ChatReplyPrompt.oneLine(memory, 200)}\n" +
            "질문: ${ChatReplyPrompt.oneLine(question, 100)}\n\n" +
            "이 질문의 답이 위 사실 안에 들어 있어? \"예\" 또는 \"아니오\"로만 답해.",
    )

    const val YES_NO = "root ::= \"예\" | \"아니오\""

    private fun turn(user: String) = "<|im_start|>user\n$user<|im_end|>\n<|im_start|>assistant\n"

    private const val DAY_MS = 24 * 60 * 60_000L
}

/**
 * @param section runs a block where the engine may be touched (`CoreWorker` on the phone).
 *   The model is only ever called outside it, so a slow answer never blocks Chat.
 */
class SelfQuiz(
    private val store: QuizStore,
    private val pack: List<PackFact>,
    private val section: suspend (block: (QuizCore) -> Unit) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
    private val onStats: (QuizStats) -> Unit = {},
) {

    private var state: QuizState = store.load()

    init {
        onStats(state.stats)
    }

    val stats: QuizStats get() = state.stats

    /**
     * Do one thing: one question, or one new fact. [writer] is null while there is no
     * model; shipped questions still work then.
     */
    suspend fun step(writer: QuizWriter?): QuizStep {
        val now = clock()
        var memories = emptyList<QuizMemory>()
        section { core -> if (core.learningEnabled()) memories = core.memories() }
        forgetLost(memories)

        val model = writer.takeIf { now >= state.stats.modelRestUntilMs }
        val shipped = pack.associateBy { it.text }
        val due = memories
            .filter { QuizRules.askable(it.text) }
            .map { it to (state.cards[it.text] ?: QuizCard(it.text)) }
            // Without a model only a shipped fact with an unused question can be asked.
            .filter { (m, card) -> model != null || shippedQuestion(shipped[m.text], card) != null }
        val next = due.filter { it.second.dueAtMs <= now }
            .minWithOrNull(compareBy({ it.second.asked }, { it.second.dueAtMs }))

        val step = if (next != null) {
            quiz(next.first, next.second, shipped[next.first.text], model, now)
        } else {
            learnShipped(memories, now) ?: QuizStep.Idle(due.minOfOrNull { it.second.dueAtMs } ?: Long.MAX_VALUE)
        }
        if (step !is QuizStep.Idle) store.save(state)
        onStats(state.stats)
        return step
    }

    /** The user said something new about it, or it was pushed out: its card goes too. */
    private fun forgetLost(memories: List<QuizMemory>) {
        val alive = memories.mapTo(HashSet()) { it.text }
        if (alive.isEmpty() || state.cards.keys.all { it in alive }) return
        state = state.copy(cards = state.cards.filterKeys { it in alive })
    }

    private suspend fun learnShipped(memories: List<QuizMemory>, now: Long): QuizStep? {
        if (memories.size >= QuizRules.PACK_UNTIL_MEMORIES) return null
        val day = Math.floorDiv(now, 24 * 60 * 60_000L)
        val today = if (state.stats.packDay == day) state.stats.packToday else 0
        if (today >= QuizRules.PACK_PER_DAY) return null
        val known = memories.mapTo(HashSet()) { it.text }
        // The newer sentence about a thing wins a recall, so a shipped one is never taught
        // over what is already there: "수도는 …" said by the user stays the answer.
        val fact = pack.firstOrNull { f ->
            f.text !in known && known.none { QuizRules.sameSubject(it, f.text) }
        } ?: return null
        var serial = -1
        section { core ->
            if (core.learningEnabled()) serial = core.teach(fact.text)
            if (serial > 0) core.save()
        }
        if (serial <= 0) return null
        state = state.copy(stats = state.stats.copy(packDay = day, packToday = today + 1))
        return QuizStep.Learned(fact.text)
    }

    private fun shippedQuestion(fact: PackFact?, card: QuizCard): String? =
        fact?.questions?.firstOrNull { it !in card.questions }
            // All asked: start over with the one asked longest ago.
            ?: fact?.let { card.questions.firstOrNull { q -> q in it.questions } }

    private suspend fun quiz(
        memory: QuizMemory,
        card: QuizCard,
        fact: PackFact?,
        model: QuizWriter?,
        now: Long,
    ): QuizStep {
        val fresh = fact?.questions?.firstOrNull { it !in card.questions }
        val question = fresh
            ?: model?.let { ask(it, memory.text, card.questions) }
            ?: shippedQuestion(fact, card)
        if (question == null) {
            put(card.copy(asked = card.asked + 1, dueAtMs = now + QuizRules.WAIT_NO_QUESTION_MS))
            return QuizStep.NoQuestion(memory.text)
        }

        var step: QuizStep = QuizStep.NoQuestion(memory.text)
        section { core -> step = answer(core, memory, card, question) }
        val asked = card.copy(
            asked = card.asked + 1,
            questions = (card.questions - question + question).takeLast(QuizRules.KEEP_QUESTIONS),
        )
        when (val done = step) {
            is QuizStep.Right -> {
                put(asked.copy(level = card.level + 1, dueAtMs = now + QuizRules.waitAfterRight(card.level + 1)))
                state = state.copy(stats = state.stats.answered(right = true))
            }
            is QuizStep.Relearned -> {
                put(asked.copy(level = 0, dueAtMs = now + QuizRules.WAIT_AFTER_MISS_MS))
                val s = state.stats.answered(right = false)
                state = state.copy(
                    stats = if (done.kept) s.copy(relearned = s.relearned + 1) else s.copy(undone = s.undone + 1),
                )
            }
            // The older sentence keeps its place but is left alone.
            else -> put(asked.copy(dueAtMs = now + QuizRules.waitAfterRight(Int.MAX_VALUE)))
        }
        return step
    }

    /** A question the model wrote and then agreed is about this memory, or null. */
    private fun ask(model: QuizWriter, memory: String, asked: List<String>): String? {
        val raw = model.write(QuizRules.questionPrompt(memory, asked), "", MAX_QUESTION_TOKENS, 0.7f)
        val question = QuizRules.usableQuestion(raw, memory, asked)
        val agreed = question != null &&
            model.write(QuizRules.checkPrompt(memory, question), QuizRules.YES_NO, 4, 0.1f)?.trim() == "예"
        val s = state.stats
        state = state.copy(
            stats = when {
                agreed -> s.copy(refused = 0)
                s.refused + 1 >= QuizRules.MAX_REFUSED ->
                    s.copy(refused = 0, modelRestUntilMs = clock() + QuizRules.WAIT_NO_QUESTION_MS)
                else -> s.copy(refused = s.refused + 1)
            },
        )
        return question.takeIf { agreed }
    }

    private fun answer(core: QuizCore, memory: QuizMemory, card: QuizCard, question: String): QuizStep {
        // The model took its time: the memory may have moved or gone meanwhile.
        val all = core.memories()
        val serial = all.firstOrNull { it.text == memory.text }?.serial
        if (serial == null || !core.learningEnabled()) return QuizStep.Superseded(memory.text)

        val got = core.ask(question)
        if (got.serial == serial && !QuizRules.barely(got)) return QuizStep.Right(memory.text, question)
        val other = all.firstOrNull { it.serial == got.serial }?.text
        if (other != null && got.serial != serial && QuizRules.sameSubject(memory.text, other)) {
            return QuizStep.Superseded(memory.text)
        }

        val before = core.snapshot() ?: return QuizStep.Superseded(memory.text)
        // What has to keep working: this memory's earlier questions, and the sentence
        // and questions of the memory that answered in its place.
        val mustHold = buildList {
            for (q in card.questions) if (core.ask(q).serial == serial) add(q to serial)
            if (other != null && got.serial != serial) {
                for (q in state.cards[other]?.questions.orEmpty() + other) {
                    if (core.ask(q).serial == got.serial) add(q to got.serial)
                }
            }
        }
        core.reinforce(serial, question)
        val kept = mustHold.all { (q, owner) -> core.ask(q).serial == owner }
        if (!kept) core.restore(before)
        core.save()
        return QuizStep.Relearned(memory.text, question, kept)
    }

    private fun put(card: QuizCard) {
        state = state.copy(cards = state.cards + (card.text to card))
    }

    companion object {
        const val MAX_QUESTION_TOKENS = 48
    }
}

/** `self_quiz.tsv`: one `stats` line, then one line per card. Written whole, then renamed. */
class QuizStore(private val file: File) {

    fun load(): QuizState = runCatching {
        if (!file.isFile) return QuizState()
        var stats = QuizStats()
        val cards = LinkedHashMap<String, QuizCard>()
        for (line in file.readLines()) {
            val c = line.split('\t')
            when (c[0]) {
                "stats1" -> stats = QuizStats(
                    asked = c[1].toLong(), relearned = c[2].toLong(), undone = c[3].toLong(), recent = c[4],
                    packDay = c[5].toLong(), packToday = c[6].toInt(), refused = c[7].toInt(),
                    modelRestUntilMs = c[8].toLong(),
                )
                "card" -> {
                    val text = unescape(c[1])
                    cards[text] = QuizCard(text, c[2].toInt(), c[3].toLong(), c[4].toInt(), c.drop(5).map(::unescape))
                }
            }
        }
        QuizState(cards, stats)
    }.getOrDefault(QuizState())

    fun save(state: QuizState) {
        val s = state.stats
        val text = buildString {
            append(
                listOf(
                    "stats1", s.asked, s.relearned, s.undone, s.recent, s.packDay, s.packToday, s.refused,
                    s.modelRestUntilMs,
                ).joinToString("\t"),
            ).append('\n')
            for (c in state.cards.values) {
                append((listOf("card", escape(c.text), c.level, c.dueAtMs, c.asked) + c.questions.map(::escape)).joinToString("\t"))
                append('\n')
            }
        }
        runCatching {
            val part = File(file.parentFile, "${file.name}.tmp")
            part.writeText(text)
            if (!part.renameTo(file)) {
                file.writeText(text)
                part.delete()
            }
        }
    }

    private fun escape(s: String) = s.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n").replace("\r", "\\r")

    private fun unescape(s: String): String {
        if ('\\' !in s) return s
        val out = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i++]
            if (c != '\\' || i == s.length) out.append(c)
            else out.append(when (val e = s[i++]) { 't' -> '\t'; 'n' -> '\n'; 'r' -> '\r'; else -> e })
        }
        return out.toString()
    }
}

/**
 * When a quiz may run, and for how long.
 *
 * The network's own work is nothing; the model's is most of what this app can spend. So
 * it runs only in BURST (charging or screen off, cool, 30 % or charging). On the charger
 * it goes on while something is due. On battery it does a few questions once an hour and
 * unloads, because one short run costs less than keeping half a gigabyte ready.
 */
object QuizSchedule {
    const val BATTERY_BATCH = 6
    const val CHARGING_BATCH = 30
    const val BATTERY_EVERY_MS = 60 * 60_000L

    /** After a run that found nothing due, how soon to look again. */
    const val IDLE_EVERY_MS = 5 * 60_000L

    fun batch(charging: Boolean): Int = if (charging) CHARGING_BATCH else BATTERY_BATCH

    fun mayStart(mode: GuardMode, charging: Boolean, nowMs: Long, lastRunAtMs: Long, lastWasIdle: Boolean): Boolean {
        if (mode != GuardMode.BURST) return false
        val gap = when {
            !charging -> BATTERY_EVERY_MS
            lastWasIdle -> IDLE_EVERY_MS
            else -> 0L
        }
        return nowMs - lastRunAtMs >= gap || nowMs < lastRunAtMs
    }

    /** Why no question is being asked right now, for the screen; null when nothing holds it. */
    enum class Hold { HOT, LOW_BATTERY, IN_HAND, WARM }

    fun hold(s: ThermalSample): Hold? = when {
        ThermalGuard.decide(s).mode == GuardMode.BURST -> null
        s.batteryLevelPct in 0 until ThermalGuard.PAUSE_BATTERY_PCT -> Hold.LOW_BATTERY
        s.thermalStatus >= ThermalGuard.THERMAL_MODERATE || s.batteryTempC >= ThermalGuard.THROTTLE_TEMP_C -> Hold.HOT
        !s.charging && s.screenOn -> Hold.IN_HAND
        !s.charging && s.batteryLevelPct < ThermalGuard.BURST_BATTERY_PCT -> Hold.LOW_BATTERY
        // 37 °C and up, or a phone that does not say how warm it is.
        else -> Hold.WARM
    }

    /** Asked again before every question, so a warm or unplugged phone stops at once. */
    fun mayGoOn(mode: GuardMode): Boolean = mode == GuardMode.BURST
}
