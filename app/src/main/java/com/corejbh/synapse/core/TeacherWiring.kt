package com.corejbh.synapse.core

/**
 * Stage B fix pass — the wiring between the app and the teacher bridge, kept in
 * pure Kotlin so the JVM tests drive exactly what the phone runs.
 *
 * Three things were wrong when Kaya reviewed the real paths (not the bridge on
 * its own):
 *
 *  ① **`before` was captured after `teach`.** `ChatScreen` and `BgLearningService`
 *     called `core.teach()` first and `teacher.observe()` second, and `observe()`
 *     recalls the prompt to snapshot the prediction — so the "before" already
 *     contained the memory the same turn had just taught. [TeacherTurnFlow]
 *     makes the order explicit: **freeze → teach → queue**.
 *  ② **every chat turn became a `USER_EXPLICIT` fact.** `observe(text)` with its
 *     default `userStated = true` locked the whole prompt, so a teacher `PASS` /
 *     `CORRECT` was always blocked and `reference` was empty. [ChatTurnPolicy]
 *     classifies the turn (question / declaration / context) so only a real
 *     declaration is absolute, and so the teacher gets a reference.
 *  ③ **nothing ever drained the queue.** The background learner queued
 *     `IDLE_CHARGING` cases and Wake-Sleep never happened. [WakeSleep] decides
 *     when the calm loop may hand its queue to the teacher.
 */

// ---------------------------------------------------------------- ② chat policy

/**
 * What one chat turn is, as far as the bridge is concerned.
 *
 * The three answers are deliberately about **authority**, not grammar: the bridge
 * only cares whether the user asserted a fact (nothing may overwrite it), asked
 * something (nothing may be stored), or said something in passing (a teacher may
 * use it as a hint, which ranks below the user's own words).
 */
enum class ChatIntent {
    /** Interrogative: the user asks. Nothing is asserted, so nothing is locked. */
    QUESTION,

    /** An explicit declaration or correction: `USER_EXPLICIT`, absolute. */
    DECLARATION,

    /** Anything else: context, not authority — a teacher may correct toward it. */
    UTTERANCE,
}

/**
 * How one chat turn reaches the bridge.
 *
 * @param userStated true only for [ChatIntent.DECLARATION].
 * @param topic the normalised topic the store item and the queued case share.
 * @param fact the turn's text with an explicit correction prefix removed.
 * @param reference what the teacher may correct toward; empty when the turn
 *   asserts nothing (a question cannot become a fact by way of the teacher).
 */
data class ChatTurnPlan(
    val intent: ChatIntent,
    val userStated: Boolean,
    val topic: String,
    val fact: String,
    val reference: String,
) {
    /** A chat turn is always a post-turn batch: judge it after the reply. */
    val reason: OfferReason get() = OfferReason.POST_TURN
}

/**
 * The chat-turn classifier.
 *
 * Kaya's finding: `Chat` registered *every* prompt as a `USER_EXPLICIT` fact on
 * the same topic, which both made the store grow with small talk and made the
 * teacher's `CONFIDENCE`-passing `CORRECT` structurally unreachable (its own
 * topic was always user-locked). The classifier separates the two cases the
 * bridge cares about:
 *
 * | turn | example | intent | user fact | teacher reference |
 * | --- | --- | --- | --- | --- |
 * | question | `강아지 이름이 뭐야?` | `QUESTION` | — | — |
 * | declaration / correction | `내 강아지 이름은 콩이야`, `정정: 나비야` | `DECLARATION` | ✔ `USER_EXPLICIT` | the fact (blocked anyway) |
 * | anything else | `오늘 회의는 네 시에 시작해` | `UTTERANCE` | — | the turn itself |
 *
 * The split is intentionally conservative, and both mistakes lean the same way:
 * an unrecognised question is treated as `QUESTION` (never locked), and a
 * statement the classifier cannot read as a declaration is treated as
 * `UTTERANCE` (still usable by the teacher, still replaceable by the user). Only
 * a copula-shaped statement (`…은/는 …이야`) or an explicit correction marker
 * (정정 / 아니 / 틀렸 / 고쳐 / 기억해 …) earns `USER_EXPLICIT`.
 */
object ChatTurnPolicy {

    /** Interrogatives. No `?` is needed for Korean: `몇 시야`, `뭐야`, `알려줘`. */
    private val QUESTION_WORDS = listOf(
        "뭐", "무엇", "몇", "언제", "어디", "누구", "어떻게", "알려줘", "가르쳐",
        "인가", "일까", "맞아", "맞지", "인지",
    )

    /** Sentence endings that only appear in a question without a `?`. */
    private val QUESTION_ENDINGS = listOf("까", "니", "나요", "죠", "가요")

    /**
     * An explicit correction: the user is telling Synapse that it is wrong, or
     * asking it to remember. This is the strongest claim a chat turn can make.
     */
    private val CORRECTION_MARKERS = listOf(
        "정정", "아니야", "아니", "아냐", "틀렸", "고쳐", "다시 알려", "말 바꿀",
        "잘못 알았", "기억해", "명심해", "외워", "저장해",
    )

    /**
     * The prefix that carries the correction, and nothing else: stripping it
     * leaves the fact itself (`정정: 강아지 이름은 나비야` → `강아지 이름은 나비야`),
     * which is what the store and the case are keyed on.
     */
    private val CORRECTION_PREFIX = Regex(
        "^(정정(하면|해|할게|할래|:)?|아니야|아니|아냐|틀렸어|틀렸|고쳐서|고쳐" +
            "|다시 알려줄게|말 바꿀게|잘못 알았어|기억해[,\\s]*)" +
            "\\s*[,:：·\\-]?\\s*"
    )

    /**
     * A copula-shaped statement, i.e. the canonical way a fact is declared:
     * a topic marker followed by something that ends in `이야 / 야 / 이다 / …`.
     * (`내 강아지 이름은 콩이야`, `회의실은 3층이에요`.)
     */
    private val COPULA_DECLARATION = Regex(
        "(은|는|이|가)\\s*\\S.*(이야|야|이다|입니다|이에요|예요|이지|이네|이라고|라고)$"
    )

    fun plan(text: String): ChatTurnPlan {
        val prompt = text.trim()
        val key = TeacherKeys.of(prompt)
        if (prompt.isEmpty()) {
            return ChatTurnPlan(ChatIntent.UTTERANCE, userStated = false, topic = key, fact = "", reference = "")
        }
        if (isQuestion(prompt)) {
            // A question is not a fact and not a reference: the teacher can only
            // PASS the prediction it was shown, or answer UNCERTAIN.
            return ChatTurnPlan(ChatIntent.QUESTION, userStated = false, topic = key, fact = prompt, reference = "")
        }
        if (isDeclaration(prompt)) {
            val fact = stripCorrectionPrefix(prompt)
            // The fact *is* the user's authority, so the topic follows the fact
            // (not the whole sentence with its "정정:" prefix). The teacher is
            // still offered the case — and is refused by the user-fact gate,
            // which is the behaviour Kaya asked to keep.
            return ChatTurnPlan(
                ChatIntent.DECLARATION,
                userStated = true,
                topic = TeacherKeys.of(fact),
                fact = fact,
                reference = fact,
            )
        }
        // Context. Not authority: the user said it, but did not claim a fact about
        // a topic, so the teacher may correct a wrong prediction toward it as a
        // TEACHER_HINT — which the user's next declaration still outranks.
        return ChatTurnPlan(ChatIntent.UTTERANCE, userStated = false, topic = key, fact = prompt, reference = prompt)
    }

    fun isQuestion(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return false
        if (t.contains("?")) return true
        if (QUESTION_ENDINGS.any { t.endsWith(it) } && !isReason(t)) return true
        return QUESTION_WORDS.any { t.contains(it) }
    }

    /**
     * `나는 채식하니까` gives a reason and `채식합니까` asks. Only the asking form has a
     * ㅂ under the syllable before `니까`. It matters since 0.8.0: a question is not
     * stored, so a statement taken for one would be lost.
     */
    private fun isReason(t: String): Boolean {
        if (!t.endsWith("니까")) return false
        val before = t.getOrNull(t.length - 3) ?: return false
        return before !in '가'..'힣' || (before - '가') % 28 != FINAL_BIEUP
    }

    /** ㅂ among the 28 final-consonant positions of a Hangul syllable. */
    private const val FINAL_BIEUP = 17

    fun isDeclaration(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return false
        if (CORRECTION_MARKERS.any { t.contains(it) }) return true
        return COPULA_DECLARATION.containsMatchIn(t)
    }

    /** `정정: 강아지 이름은 나비야` → `강아지 이름은 나비야` (never empty). */
    fun stripCorrectionPrefix(text: String): String {
        val stripped = text.trim().replaceFirst(CORRECTION_PREFIX, "").trim()
        return if (stripped.isEmpty()) text.trim() else stripped
    }
}

// ------------------------------------------------------- ① the freeze-first flow

/**
 * The one order that keeps `before` honest:
 *
 *   1. `captureBefore` — recall the prompt and pin what Synapse answered **now**;
 *   2. `teach` — the turn's own learning, which is what used to pollute step 1;
 *   3. `markEngineMutation` + `observe(before = pinned)` — queue the frozen record.
 *
 * `TeacherBridgeTest` and `TeacherWiringTest` drive exactly this object with a
 * fake core that records its calls, so "snapshot before teach" is a test, not a
 * comment.
 */
object TeacherTurnFlow {

    /**
     * A chat turn. [teach] runs between the freeze and the queue, and may return
     * whatever the caller needs (the reply message). v0.6.8: it also receives the
     * pinned [BeforeSnapshot] (null when there is no bridge), so Chat replies
     * from the same pre-teach recall the teacher saw instead of recalling twice.
     */
    fun <T> chatTurn(teacher: TeacherBridge?, text: String, teach: (BeforeSnapshot?) -> T): T {
        if (teacher == null) return teach(null)
        val plan = ChatTurnPolicy.plan(text)
        return pinned(
            teacher = teacher,
            prompt = text,
            topic = plan.topic,
            stored = plan.fact,
            userStated = plan.userStated,
            reason = plan.reason,
            reference = plan.reference,
            teach = teach,
        )
    }

    /**
     * A background rehearsal cycle (Wake-Sleep). Same order, different authority:
     * the rehearsed fact is Synapse's own memory, never a user statement, so the
     * case is offered with `IDLE_CHARGING` and the fact as its reference.
     */
    fun <T> rehearsal(teacher: TeacherBridge?, fact: String, teach: (BeforeSnapshot?) -> T): T {
        if (teacher == null) return teach(null)
        return pinned(
            teacher = teacher,
            prompt = fact,
            topic = TeacherKeys.of(fact),
            stored = fact,
            userStated = false,
            reason = OfferReason.IDLE_CHARGING,
            reference = fact,
            teach = teach,
        )
    }

    private fun <T> pinned(
        teacher: TeacherBridge,
        prompt: String,
        topic: String,
        stored: String,
        userStated: Boolean,
        reason: OfferReason,
        reference: String,
        teach: (BeforeSnapshot?) -> T,
    ): T {
        // ①: a bridge failure may lose the case, never the turn.
        val before = runCatching { teacher.captureBefore(prompt, topic) }.getOrNull()
        val result = teach(before)
        // ⑤: the engine moved, so an old checkpoint must not be restored over it.
        runCatching { teacher.markEngineMutation() }
        if (before != null) {
            runCatching {
                teacher.observe(
                    prompt = stored,
                    userStated = userStated,
                    reason = reason,
                    topic = topic,
                    reference = reference,
                    before = before,
                )
            }
        }
        return result
    }
}

// ------------------------------------------------------------- ③ Wake-Sleep

/**
 * When the background learner may judge its queue — the missing half of
 * Wake-Sleep.
 *
 * The loop already only runs while the phone is calm, so "the phone is calm" is
 * not a new condition here; what this decides is **how often** the teacher gets
 * the queue:
 *
 * | guard mode | drain |
 * | --- | --- |
 * | `BURST` (charging or screen off, cool) | every cycle after the first that has work — this is the calmest the phone ever is |
 * | `NORMAL` (cool) | every [IDLE_EVERY]th cycle (cycle 6, 12, … — never cycle 0) |
 * | `THROTTLE` (38 °C+) | never — v0.6.6: a hot phone in the middle of a 96 s Qwen judge was the device report, so the drain waits for NORMAL/BURST; the learning cycle keeps running |
 * | `PAUSE` (hot, or battery < 20 %) | never — the phone asked for quiet |
 * | teacher OFF, or nothing queued | never |
 *
 * Draining is not free: it parses a verdict per case and may teach the engine.
 * Doing it on a cool, charging phone is the whole point of calling it sleep.
 *
 * v0.6.6, from `[device-20261219-0220]`:
 *
 *  - **cycle 0 never drains.** The first cycle taught and saved, and — because `0 % IDLE_EVERY == 0` and BURST was
 *    unconditional — also handed the queue to Qwen. On the phone the first
 *    completed cycle was therefore held behind a 96 s inference and the cycle
 *    counter stayed at `#0` all day. Every drain now needs `cycleIndex > 0`.
 *  - **THROTTLE never drains.** At 38–41 °C (the report's 39.3 °C) an
 *    inference there is the hottest and
 *    slowest thing the app can do and the phone is already struggling to shed
 *    heat. Only NORMAL and BURST drain.
 *  - **[BATCH] is 1.** One case per pass, so one slow judge delays the loop by
 *    one case instead of four before the next cycle can run.
 *
 * When the queue has work, the teacher is on, and the guard is the reason it is
 * not draining, [thermalHold] names that reason so the Lab row and `bg_learn.log`
 * can say `teacher-drain-paused reason=THROTTLE` instead of looking stuck.
 */
object WakeSleep {

    /** Cycles between drains on NORMAL. */
    const val IDLE_EVERY = 6

    /**
     * Cases handed to one drain (v0.6.6: was 4). Bounded to one, so Wake-Sleep
     * never stalls the background loop behind more than a single inference.
     */
    const val BATCH = 1

    fun shouldDrain(
        mode: GuardMode,
        cycleIndex: Int,
        pending: Int,
        teacherEnabled: Boolean,
        /** A model would judge, not the rules: seconds of full load instead of nothing. */
        usesModel: Boolean = false,
    ): Boolean {
        if (!teacherEnabled) return false
        if (pending <= 0) return false
        // The first cycle must finish before any judge.
        if (cycleIndex <= 0) return false
        return when (mode) {
            GuardMode.PAUSE, GuardMode.THROTTLE -> false
            GuardMode.BURST -> true
            // NORMAL is a phone in a hand. The model waits for the charger or a dark screen,
            // like the self-quiz (0.9.1).
            GuardMode.NORMAL -> !usesModel && cycleIndex % IDLE_EVERY == 0
        }
    }

    /**
     * v0.6.6 — the thermal reason the queue is being held, or `""` when it is
     * not a thermal hold: `"THROTTLE"` at 38–41 °C, `"PAUSE"` when the guard
     * paused. Empty when the teacher is off, nothing is queued, or the phone is
     * cool (a NORMAL cycle between periodic drains is cadence, not a hold).
     */
    fun thermalHold(mode: GuardMode, pending: Int, teacherEnabled: Boolean): String {
        if (!teacherEnabled) return ""
        if (pending <= 0) return ""
        return when (mode) {
            GuardMode.THROTTLE -> "THROTTLE"
            GuardMode.PAUSE -> "PAUSE"
            GuardMode.NORMAL, GuardMode.BURST -> ""
        }
    }
}

// ------------------------------------- ⑥ every other engine move (Kaya, round two)

/**
 * The engine-mutating paths that are **not** a chat turn.
 *
 * [TeacherTurnFlow] covers Chat and the background learner, and
 * [TeacherBridge.drain] covers its own applied corrections. The engine also
 * moves from everywhere else, and none of those paths used to say so:
 *
 * | surface | what moves the engine |
 * | --- | --- |
 * | Lab ③ `Teach` | `teach(fixture)` (×1) |
 * | Lab ③ `Reset` | `reset()` |
 * | Lab ③ restart | `reloadFromDisk()` — reset + `nativeDeserialize` |
 * | Lab ③ `Bench run` | `reset()` + `teach()` ×3 + 500 steps |
 * | Lab ③ `Run gate` | `runGate()` — the native suite resets and teaches on its own |
 * | Lab ③ overflow probe | `overflowTest()` — pushes past the event queue |
 * | Lab ② Brain `Reset` | `reset()` |
 * | Lab ① `Auto Run` | `resetTransient`, 3× teach, the gates, a bench |
 * | Lab ④ `SYNSYNC1 import` | `restoreState()` — the file replaces the state |
 *
 * Each of them left the bridge's generation where it was, so a batch stayed
 * "restorable" while the engine under it had already changed, and
 * `Rollback last batch` would restore that checkpoint over the change — exactly
 * the store/engine mismatch §2h ⑤ exists to prevent. Every call site above now
 * runs its mutation through [EngineMutations.announce].
 *
 * The rule is deliberately conservative: the generation moves **even when the
 * mutation failed or was undone** (a refused import puts the old state back, Auto
 * Run restores the user's blob at the end). Refusing an undo that would have been
 * safe costs one button press; restoring a checkpoint over a fact Synapse has
 * since learned costs the fact.
 */
object EngineMutations {

    /**
     * Run one engine mutation and move the bridge's generation, so a checkpoint
     * taken before it can never be restored over it.
     *
     * The mark is in a `finally`: a bench that threw halfway through its resets,
     * or an import that failed after `nativeDeserialize`, has still moved the
     * engine — the caller must not be told "that batch is still undoable" just
     * because the block threw.
     */
    inline fun <T> announce(teacher: TeacherBridge?, block: () -> T): T {
        try {
            return block()
        } finally {
            teacher?.markEngineMutation()
        }
    }
}
