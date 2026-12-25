package com.corejbh.synapse.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Learning by being asked: what is asked, what is relearned, and what must never change. */
class SelfQuizTest {

    /** A memory that finds a sentence only by the exact cues it was taught. */
    private class FakeCore : QuizCore {
        val texts = mutableListOf<String>()
        val cues = HashMap<String, Pair<Int, Int>>()
        var learning = true
        var reinforced = 0
        var saves = 0

        /** What a relearning breaks, if anything. */
        var breaks: String? = null

        override fun learningEnabled() = learning
        override fun memories() = texts.mapIndexed { i, t -> QuizMemory(i + 1, t) }
        override fun ask(cue: String): QuizRecall {
            val (serial, score) = cues[cue] ?: (-1 to 100_000)
            return QuizRecall(serial, score, THRESHOLD)
        }

        override fun teach(text: String): Int {
            texts += text
            cues[text] = texts.size to 900_000
            return texts.size
        }

        override fun reinforce(serial: Int, cue: String): Int {
            reinforced++
            cues[cue] = serial to 800_000
            breaks?.let(cues::remove)
            return 5
        }

        private var saved: Map<String, Pair<Int, Int>> = emptyMap()
        override fun snapshot(): ByteArray { saved = HashMap(cues); return ByteArray(1) }
        override fun restore(bytes: ByteArray): Boolean { cues.clear(); cues.putAll(saved); return true }
        override fun save() { saves++ }
    }

    private val file = File.createTempFile("quiz", ".tsv").apply { delete(); deleteOnExit() }
    private var now = 1_000L * DAY
    private val core = FakeCore()

    private fun quiz(pack: List<PackFact> = emptyList()) =
        SelfQuiz(QuizStore(file), pack, section = { it(core) }, clock = { now })

    /** Writes [question] and then says yes or no to it. */
    private class Writer(var question: String?, var agrees: String = "예") : QuizWriter {
        var calls = 0
        override fun write(prompt: String, grammar: String, maxTokens: Int, temperature: Float): String? {
            calls++
            return if (grammar == QuizRules.YES_NO) agrees else question
        }
    }

    private val room = "회의실은 본관 3층이야"
    private val capital = PackFact("c1", "wf", "스위스의 수도는 베른이야", listOf("스위스 수도가 어디야?", "베른은 어느 나라 수도야?"))

    @Test
    fun aMissIsRelearnedAndARightAnswerIsLeftAlone() = runBlocking {
        core.teach(room)
        val q = quiz()
        val writer = Writer("회의실이 몇 층이야?")
        val first = q.step(writer) as QuizStep.Relearned
        assertTrue(first.kept)
        assertEquals(1, core.reinforced)
        assertEquals(0, q.stats.rightPercent)

        // Not in the same breath.
        assertTrue(q.step(writer) is QuizStep.Idle)
        now += QuizRules.WAIT_AFTER_MISS_MS
        writer.question = "본관 회의실은 어디야?"
        core.cues["본관 회의실은 어디야?"] = 1 to 800_000
        assertTrue(q.step(writer) is QuizStep.Right)
        assertEquals("a right answer changes nothing", 1, core.reinforced)
        assertEquals(50, q.stats.rightPercent)
        // Right means a day of rest.
        now += DAY - 1
        assertTrue(q.step(writer) is QuizStep.Idle)
    }

    @Test
    fun barelyFoundCountsAsAMiss() = runBlocking {
        core.teach(room)
        core.cues["회의실이 몇 층이야?"] = 1 to THRESHOLD + 10_000
        assertTrue(quiz().step(Writer("회의실이 몇 층이야?")) is QuizStep.Relearned)
    }

    @Test
    fun aRelearningThatBreaksAnotherMemoryIsTakenBack() = runBlocking {
        core.teach(room)
        core.teach("주차장은 별관 뒤에 있어")
        core.cues["회의실이 몇 층이야?"] = 2 to 800_000
        core.breaks = "주차장은 별관 뒤에 있어"
        val q = quiz()
        val step = q.step(Writer("회의실이 몇 층이야?")) as QuizStep.Relearned
        assertFalse(step.kept)
        assertEquals("the other memory is still found", 2, core.ask("주차장은 별관 뒤에 있어").serial)
        assertEquals(1, q.stats.undone)
        assertEquals(0, q.stats.relearned)
    }

    @Test
    fun theNewerSentenceAboutTheSameThingStaysTheAnswer() = runBlocking {
        core.teach(room)
        core.teach("회의실은 별관 5층이야")
        core.cues["회의실이 몇 층이야?"] = 2 to 800_000
        assertTrue(quiz().step(Writer("회의실이 몇 층이야?")) is QuizStep.Superseded)
        assertEquals(0, core.reinforced)
    }

    @Test
    fun theModelsQuestionsAreCheckedBeforeTheyTeach() = runBlocking {
        core.teach(room)
        val q = quiz()
        assertTrue(q.step(Writer("회의실이 몇 층이야?", agrees = "아니오")) is QuizStep.NoQuestion)
        assertEquals(0, core.reinforced)
        assertEquals("a refused question is not an answer", 0L, q.stats.asked)

        fun ok(s: String?) = QuizRules.usableQuestion(s, room, listOf("회의실 어디야?"))
        assertEquals("회의실은 몇 층이야?", ok("질문: \"회의실은 몇 층이야?\"\n답: 3층"))
        assertNull("asked before", ok("회의실 어디야?"))
        assertNull("no question", ok("회의실은 좋은 곳이다."))
        assertNull("about something else", ok("점심 뭐 먹을까?"))
        assertNull("the sentence itself", ok("$room?"))
        assertNull("another script", ok("会议室在几楼?"))
        assertNull("another language", ok("Where is it?"))
        assertNull(ok(null))
        assertNull(ok("<think>회의실</think>?"))
    }

    @Test
    fun aModelThatKeepsFailingIsLeftAloneForAWhile() = runBlocking {
        repeat(QuizRules.MAX_REFUSED + 3) { core.teach("물건 번호 $it 창고에 있어") }
        val q = quiz()
        val writer = Writer(null)
        repeat(QuizRules.MAX_REFUSED) { q.step(writer) }
        assertEquals(QuizRules.MAX_REFUSED, writer.calls)
        assertTrue(q.step(writer) is QuizStep.Idle)
        assertEquals("not asked while it rests", QuizRules.MAX_REFUSED, writer.calls)
    }

    @Test
    fun withoutAModelShippedFactsAreLearnedAndAskedAndTheRestIsLeftAlone() = runBlocking {
        core.teach(room)
        val q = quiz(listOf(capital))
        assertEquals(QuizStep.Learned(capital.text), q.step(null))
        val asked = q.step(null) as QuizStep.Relearned
        assertEquals(capital.questions[0], asked.question)
        assertTrue(q.step(null) is QuizStep.Idle)
        now += QuizRules.WAIT_AFTER_MISS_MS
        assertEquals("another wording the next time", capital.questions[1], (q.step(null) as QuizStep.Relearned).question)
    }

    @Test
    fun aShippedFactIsNeverTaughtOverWhatTheUserSaid() = runBlocking {
        core.teach("스위스의 수도는 취리히라고 해 둬")
        assertTrue(quiz(listOf(capital)).step(null) is QuizStep.Idle)
        assertEquals(1, core.texts.size)
    }

    @Test
    fun shippedFactsComeAFewADay() = runBlocking {
        val pack = List(QuizRules.PACK_PER_DAY + 5) { PackFact("f$it", "x", "행성${it}의 이름은 별$it", emptyList()) }
        val q = quiz(pack)
        repeat(QuizRules.PACK_PER_DAY + 10) { q.step(null) }
        assertEquals(QuizRules.PACK_PER_DAY, core.texts.size)
        now += DAY
        repeat(10) { q.step(null) }
        assertEquals(pack.size, core.texts.size)
    }

    @Test
    fun learningSwitchedOffMeansNothingMoves() = runBlocking {
        core.teach(room)
        core.learning = false
        assertTrue(quiz(listOf(capital)).step(Writer("회의실이 몇 층이야?")) is QuizStep.Idle)
        assertEquals(1, core.texts.size)
        assertEquals(0, core.reinforced)
    }

    @Test
    fun progressSurvivesARestart() = runBlocking {
        core.teach("탭\t과 \\ 줄도 \n 괜찮은 문장이야")
        core.teach(room)
        val q = quiz()
        q.step(Writer("탭이 있는 문장이야?"))
        q.step(Writer("회의실이 몇 층이야?"))
        val again = quiz()
        assertEquals(q.stats, again.stats)
        assertEquals(QuizStore(file).load().cards.keys, core.texts.toSet())
        assertTrue("nothing is due yet", again.step(Writer("회의실은 어디야?")) is QuizStep.Idle)
        file.writeText("stats1\tbroken")
        assertEquals("a damaged file starts over", QuizState(), QuizStore(file).load())
    }

    @Test
    fun itRunsOnlyWhenThePhoneRests() {
        fun may(mode: GuardMode, charging: Boolean, gap: Long, idle: Boolean = false) =
            QuizSchedule.mayStart(mode, charging, nowMs = 10 * DAY, lastRunAtMs = 10 * DAY - gap, lastWasIdle = idle)
        for (mode in GuardMode.entries) assertEquals(mode == GuardMode.BURST, may(mode, true, 2 * DAY))
        assertTrue("on the charger it goes on", may(GuardMode.BURST, true, 0))
        assertFalse("nothing was due a moment ago", may(GuardMode.BURST, true, 60_000, idle = true))
        assertFalse("on battery once an hour", may(GuardMode.BURST, false, 59 * 60_000))
        assertTrue(may(GuardMode.BURST, false, 60 * 60_000))
    }

    @Test
    fun aRunStopsWhenTheGuardChangesItsMind() {
        repeat(20) { core.teach("물건 번호 $it 창고에 있어") }
        val writer = Writer("물건 번호 어디 있어?")
        var looks = 0
        var unloaded = 0
        val ended = CountDownLatch(1)
        val runner = SelfQuizRunner(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            quiz = quiz(),
            writer = { writer },
            unload = { unloaded++ },
            // Warm after three questions.
            guard = { (if (looks++ < 3) GuardMode.BURST else GuardMode.THROTTLE) to false },
            onRunEnd = { ended.countDown() },
        )
        assertFalse(runner.afterCycle(GuardMode.NORMAL, charging = false))
        assertTrue(runner.afterCycle(GuardMode.BURST, charging = false))
        assertTrue(ended.await(10, TimeUnit.SECONDS))
        assertEquals("two calls for each of three questions", 6, writer.calls)
        assertEquals("the model does not stay in memory on battery", 1, unloaded)
        assertFalse(runner.active)
        assertFalse("not again within the hour", runner.afterCycle(GuardMode.BURST, charging = false))
    }

    @Test
    fun theShippedFactsAreWellFormed() {
        val pack = FactPack.parse(File("src/main/assets/${FactPack.ASSET}").readText())
        assertTrue(pack.size >= 100)
        assertEquals("ids", pack.size, pack.map { it.id }.toSet().size)
        assertEquals("sentences", pack.size, pack.map { it.text }.toSet().size)
        val questions = pack.flatMap { it.questions }
        assertEquals("no question belongs to two facts", questions.size, questions.toSet().size)
        for (f in pack) {
            assertTrue(f.text, f.source.isNotEmpty() && f.questions.size >= 2 && QuizRules.askable(f.text))
            assertTrue(f.text, f.questions.all { it.endsWith("?") || ChatTurnPolicy.isQuestion(it) })
            // Else a later fact would take the place of an earlier one.
            assertTrue(f.text, pack.none { it !== f && QuizRules.sameSubject(it.text, f.text) })
        }
    }

    private companion object {
        const val DAY = 24 * 60 * 60_000L
        const val THRESHOLD = 400_000
    }
}
