package com.corejbh.synapse.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * v0.6.8 — Chat replies are natural language, not the engine ledger.
 *
 * [chat-20261219-0934]: after 1,000 learning cycles, Chat answered every prompt
 * with `Learned memory #N · LTP ... / LTD ...`, `score ... SNN ... HDC ...`,
 * `WM/LTM ...`. [ChatResponder] now picks a sentence from what the engine
 * recalled (or says honestly that it does not know); the ledger is message
 * metadata only. These tests drive the production policy with the same
 * sentences the three string files carry.
 */
class ChatReplyTest {

    /** The sentences of `res/values-ko/strings.xml`, mirrored for the JVM. */
    private class KoreanStrings : ChatReplyStrings {
        override fun memoryReply(label: String) = "기억하고 있어요: $label"
        override fun learnedReply(fact: String) = "기억할게요: $fact"
        override fun unknownNoMemory() = "아직 배운 기억이 없어서 모르겠어요."
        override fun unknown() = "그건 잘 모르겠어요. 아직 그런 기억은 없어요."
        override fun learningOff() = "지금은 학습이 꺼져 있어서 새로 기억하지 못해요."
    }

    private val strings = KoreanStrings()

    private val telemetryMarkers = listOf(
        "LTP", "LTD", "score", "점수", "SNN", "HDC", "WM", "LTM", "기억 #", "learned=",
        "match=", "mem ",
    )

    private fun input(
        text: String = "강아지 이름이 뭐야?",
        intent: ChatIntent = ChatIntent.QUESTION,
        fact: String = "",
        learnedSerial: Int = 1,
        recall: ChatRecall = ChatRecall(),
        memoryCount: Int = 1,
        wm: Int = 0,
        ltm: Int = 1,
        learningEnabled: Boolean = true,
    ) = ChatTurnInput(text, intent, fact, learnedSerial, recall, memoryCount, wm, ltm, learningEnabled)

    @Test
    fun aRecalledMemoryAnswersInNaturalLanguage() {
        val draft = ChatResponder.draft(
            input(
                recall = ChatRecall(
                    serial = 3,
                    snnLabel = "내 강아지 이름은 콩이야",
                    scorePpm = 832_000,
                ),
            ),
            strings,
        )
        assertEquals(ChatReplyKind.MEMORY, draft.kind)
        assertEquals("기억하고 있어요: 내 강아지 이름은 콩이야", draft.text)
        assertTrue(draft.modelAllowed)
        assertEquals("내 강아지 이름은 콩이야", draft.modelContext)
    }

    @Test
    fun aLifeHdMatchAnswersOnlyWhenItsCosineClearsTheThreshold() {
        val above = ChatResponder.draft(
            input(
                recall = ChatRecall(
                    serial = -1,
                    hdcTier = 2,
                    hdcMaxPpm = 350_000,
                    hdcLabel = "고양이 이름은 나비야",
                ),
            ),
            strings,
        )
        assertEquals(ChatReplyKind.MEMORY, above.kind)
        assertEquals("기억하고 있어요: 고양이 이름은 나비야", above.text)

        // query() reports a tier for any slot; below kHdcMatchPpm it is not a match.
        val below = ChatResponder.draft(
            input(
                recall = ChatRecall(
                    serial = -1,
                    hdcTier = 2,
                    hdcMaxPpm = 280_000,
                    hdcLabel = "고양이 이름은 나비야",
                ),
            ),
            strings,
        )
        assertEquals(ChatReplyKind.UNKNOWN, below.kind)
        assertFalse(below.text.contains("고양이"))
        assertFalse(below.modelAllowed)
    }

    @Test
    fun aDeclarationTheTurnTaughtIsAcknowledged() {
        val draft = ChatResponder.draft(
            input(
                text = "정정: 내 강아지 이름은 나비야",
                intent = ChatIntent.DECLARATION,
                fact = "내 강아지 이름은 나비야",
                learnedSerial = 4,
            ),
            strings,
        )
        assertEquals(ChatReplyKind.LEARNED, draft.kind)
        assertEquals("기억할게요: 내 강아지 이름은 나비야", draft.text)
        assertTrue(draft.modelAllowed)
        assertEquals("내 강아지 이름은 나비야", draft.modelContext)
    }

    @Test
    fun aCorrectionAcknowledgesTheNewFactEvenWhenTheOldMemoryMatches() {
        // "강아지 이름은 나비야" overlaps the old "강아지 이름은 콩이야" enough to
        // recall it; a correction must acknowledge the new fact, not quote the old.
        val draft = ChatResponder.draft(
            input(
                text = "정정: 내 강아지 이름은 나비야",
                intent = ChatIntent.DECLARATION,
                fact = "내 강아지 이름은 나비야",
                learnedSerial = 5,
                recall = ChatRecall(serial = 1, snnLabel = "내 강아지 이름은 콩이야", scorePpm = 640_000),
            ),
            strings,
        )
        assertEquals(ChatReplyKind.LEARNED, draft.kind)
        assertEquals("기억할게요: 내 강아지 이름은 나비야", draft.text)
        assertFalse(draft.text.contains("콩이"))
    }

    @Test
    fun noMatchAndNothingLearnedYetSaysSoHonestly() {
        val draft = ChatResponder.draft(
            input(
                text = "니 머하노",
                intent = ChatIntent.UTTERANCE,
                learnedSerial = 2,
                memoryCount = 1, // this turn's own teach
                wm = 0,
                ltm = 0,
                recall = ChatRecall(),
            ),
            strings,
        )
        // Wait — "니 머하노" is classified UTTERANCE and the turn taught it, so
        // there is no knowledge *before* the turn: the honest unknown is shown.
        assertEquals(ChatReplyKind.UNKNOWN, draft.kind)
        assertFalse(draft.modelAllowed)

        val empty = ChatResponder.draft(
            input(
                text = "오늘 날씨 어때?",
                intent = ChatIntent.QUESTION,
                learnedSerial = 1,
                memoryCount = 0,
                wm = 0,
                ltm = 0,
                recall = ChatRecall(),
            ),
            strings,
        )
        assertEquals(ChatReplyKind.UNKNOWN_NO_MEMORY, empty.kind)
        assertEquals("아직 배운 기억이 없어서 모르겠어요.", empty.text)
        assertFalse(empty.modelAllowed)
    }

    @Test
    fun learningOffWithNoMatchSaysLearningIsOff() {
        val draft = ChatResponder.draft(
            input(
                text = "강아지 이름이 뭐야?",
                intent = ChatIntent.QUESTION,
                learnedSerial = -1,
                memoryCount = 0,
                wm = 0,
                ltm = 0,
                learningEnabled = false,
                recall = ChatRecall(),
            ),
            strings,
        )
        assertEquals(ChatReplyKind.LEARNING_OFF, draft.kind)
        assertEquals("지금은 학습이 꺼져 있어서 새로 기억하지 못해요.", draft.text)
        assertFalse(draft.modelAllowed)
    }

    @Test
    fun aMemoryStillAnswersWhileLearningIsOff() {
        val draft = ChatResponder.draft(
            input(
                learnedSerial = -1,
                learningEnabled = false,
                recall = ChatRecall(serial = 1, snnLabel = "내 강아지 이름은 콩이야", scorePpm = 700_000),
            ),
            strings,
        )
        assertEquals(ChatReplyKind.MEMORY, draft.kind)
        assertEquals("기억하고 있어요: 내 강아지 이름은 콩이야", draft.text)
    }

    @Test
    fun theReplyBodyNeverCarriesDebugTelemetry() {
        val cases = listOf(
            input(recall = ChatRecall(serial = 1, snnLabel = "콩이", scorePpm = 900_000)),
            input(intent = ChatIntent.DECLARATION, fact = "콩이", learnedSerial = 2),
            input(recall = ChatRecall()),
            input(recall = ChatRecall(), memoryCount = 0, wm = 0, ltm = 0),
            input(learningEnabled = false, recall = ChatRecall()),
        )
        for (case in cases) {
            val draft = ChatResponder.draft(case, strings)
            for (marker in telemetryMarkers) {
                assertFalse(
                    "reply body '${draft.text}' must not look like telemetry ($marker)",
                    draft.text.contains(marker),
                )
            }
            assertFalse("the bubble body is one natural sentence", draft.text.contains("\n"))
        }
    }

    @Test
    fun theModelPromptIsGroundedOnTheMemoryAndClipped() {
        val prompt = ChatReplyPrompt.build(
            userText = "강아지 이름이 뭐야?\n추가 줄",
            memory = "내 강아지 이름은 콩이야",
        )
        assertTrue(prompt.startsWith("<|im_start|>system"))
        assertTrue(prompt.contains("MEMORY: 내 강아지 이름은 콩이야"))
        assertTrue(prompt.contains("USER: 강아지 이름이 뭐야? 추가 줄"))
        assertTrue(prompt.endsWith("<|im_start|>assistant\n"))
        assertTrue(prompt.contains("do not know"))
        // Bounded well under the 512-token teacher context.
        assertTrue(prompt.length < 1000)

        val long = "가".repeat(2_000)
        val clipped = ChatReplyPrompt.build(long, long)
        assertTrue(clipped.length < 1000)
        assertEquals(280, ChatReplyPrompt.oneLine(long, 280).length)
        assertEquals("a b", ChatReplyPrompt.oneLine("a\n\tb", 100))
    }

    @Test
    fun acceptModelReplyStripsTemplateTagsAndRefusesUnusableAnswers() {
        assertEquals("콩이라고 기억해요!", ChatResponder.acceptModelReply("  콩이라고 기억해요!<|im_end|> "))
        assertEquals("콩이", ChatResponder.acceptModelReply("“콩이”"))
        assertEquals("두 줄을 한 줄로", ChatResponder.acceptModelReply("두 줄을\n한 줄로"))
        assertNull(ChatResponder.acceptModelReply(null))
        assertNull(ChatResponder.acceptModelReply(""))
        assertNull(ChatResponder.acceptModelReply("   \n\t "))
        assertNull(ChatResponder.acceptModelReply("... !!!"))
        assertNull(ChatResponder.acceptModelReply("MEMORY: 콩이\nUSER: 뭐야"))
        assertNull(ChatResponder.acceptModelReply("{\"verdict\":\"PASS\"}"))
        val long = "가".repeat(1_000)
        val clipped = ChatResponder.acceptModelReply(long)!!
        assertTrue(clipped.length <= ChatResponder.MAX_MODEL_REPLY_CHARS + 1)
    }

    @Test
    fun theThreeStringFilesAndTheChatScreenUseOnlyTheNaturalReplyPath() {
        // Unit tests run with the app module as cwd (TeacherGrammarParityTest
        // reads src/main/cpp the same way).
        val newKeys = listOf(
            "chat_reply_memory", "chat_reply_learned", "chat_reply_unknown_empty",
            "chat_reply_unknown", "chat_reply_learning_off", "chat_details",
        )
        val oldKeys = listOf(
            "chat_learn", "chat_match", "chat_no_match", "chat_score",
            "chat_hdc_match", "chat_hdc_none", "chat_learning_off",
        )
        for (locale in listOf("values", "values-ko", "values-ja")) {
            val file = File("src/main/res/$locale/strings.xml")
            assertTrue("$locale strings.xml missing", file.isFile)
            val xml = file.readText()
            for (key in newKeys) {
                assertTrue("$locale is missing $key", xml.contains("name=\"$key\""))
            }
            for (key in oldKeys) {
                assertFalse("$locale still carries the debug reply string $key", xml.contains("name=\"$key\""))
            }
            // Reply sentences have a %1$s placeholder where a memory/fact goes.
            assertTrue(xml.contains("name=\"chat_reply_memory\">") && xml.contains("%1\$s"))
        }
        val screen = File("src/main/java/com/corejbh/synapse/ui/ChatScreen.kt")
        assertTrue("ChatScreen.kt not found at ${screen.absolutePath}", screen.isFile)
        val src = screen.readText()
        for (key in oldKeys) {
            assertFalse("ChatScreen still reads the debug reply string $key", src.contains("R.string.$key"))
        }
        // v0.6.9: the turn itself moved out of the Chat composable into the
        // application-owned coordinator's runner (core/AndroidChat.kt).
        val runner = File("src/main/java/com/corejbh/synapse/core/AndroidChat.kt")
        assertTrue("AndroidChat.kt not found at ${runner.absolutePath}", runner.isFile)
        val runnerSrc = runner.readText()
        assertTrue("the runner sends the reply through ChatTurnFlow", runnerSrc.contains("ChatTurnFlow.prepare"))
        assertTrue("the runner calls the optional model outside the worker", runnerSrc.contains("ChatTurnFlow.finish"))
        assertTrue("the bubble body is reply.text", runnerSrc.contains("text = reply.text"))
        assertTrue("the ledger is stored as message meta", runnerSrc.contains("meta = prepared.detail"))
    }
}
