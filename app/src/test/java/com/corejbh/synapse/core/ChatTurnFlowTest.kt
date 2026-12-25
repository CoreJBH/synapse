package com.corejbh.synapse.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v0.6.8 — one Chat turn, end to end over the pure [ChatTurnFlow].
 *
 * [ChatEngineProbe] stands in for `SynapseCore`, exactly as the phone's
 * `chatProbe()` adapter does, so these tests drive the production order:
 * pinned `before` snapshot → teach + save in the background → recall-based
 * sentence → optional non-blocking model sentence.
 */
class ChatTurnFlowTest {

    private class Strings : ChatReplyStrings {
        override fun memoryReply(label: String) = "기억하고 있어요: $label"
        override fun learnedReply(fact: String) = "기억할게요: $fact"
        override fun unknownNoMemory() = "아직 배운 기억이 없어서 모르겠어요."
        override fun unknown() = "그건 잘 모르겠어요. 아직 그런 기억은 없어요."
        override fun learningOff() = "지금은 학습이 꺼져 있어서 새로 기억하지 못해요."
    }

    private class FakeProbe : ChatEngineProbe {
        val events = mutableListOf<String>()
        var learningOn = true
        var teachSerial = 1
        var saveCalls = 0
        var recallCalls = 0
        var teachCalls = 0

        var memoryCountValue = 3
        var wmValue = 0
        var ltmValue = 1
        var hdcTierValue = 0
        var hdcMaxPpmValue = 0
        var hdcLabelValue = ""
        var lastSerialValue = -1
        var lastScoreValue = 0

        var ltpValue = 2_656_187_318L
        var ltdValue = 3_756_663_338L
        var timestepValue = 1_586_237_816L

        override fun learningEnabled() = learningOn
        override fun recall(text: String): Int {
            recallCalls++
            events += "recall"
            return lastScoreValue
        }
        override fun lastSerial() = lastSerialValue
        override fun lastRecallScorePpm() = lastScoreValue
        override fun hdcLastTier() = hdcTierValue
        override fun hdcLastMaxPpm() = hdcMaxPpmValue
        override fun hdcMatchLabel() = hdcLabelValue
        override fun hdcWmUsed() = wmValue
        override fun hdcLtmUsed() = ltmValue
        override fun memoryCount() = memoryCountValue
        override fun memoryLabelForSerial(serial: Int): String =
            if (serial == 2) "고양이 이름은 나비야" else ""
        override fun teach(text: String): Int {
            teachCalls++
            events += "teach"
            return if (learningOn) teachSerial else -1
        }
        override fun save() {
            saveCalls++
            events += "save"
        }
        override fun pdLtp() = ltpValue
        override fun pdLtd() = ltdValue
        override fun timestep() = timestepValue
    }

    private val strings = Strings()

    private fun before(
        prompt: String = "강아지 이름이 뭐야?",
        prediction: String = "내 강아지 이름은 콩이야",
        serial: Int = 3,
        scorePpm: Int = 832_000,
        tier: Int = 2,
        hdcLabel: String = "",
        hdcMaxPpm: Int = 0,
    ) = BeforeSnapshot(
        prompt = prompt,
        topic = prompt.lowercase(),
        prediction = prediction,
        serial = serial,
        scorePpm = scorePpm,
        tier = tier,
        novel = false,
        uncertain = false,
        capturedAtMs = 0L,
        hdcLabel = hdcLabel,
        hdcMaxPpm = hdcMaxPpm,
    )

    @Test
    fun prepareUsesThePinnedBeforeSnapshotAndDoesNotStoreTheQuestion() {
        val probe = FakeProbe()
        val prepared = ChatTurnFlow.prepare(
            probe, "강아지 이름이 뭐야?", before(), strings,
        )
        assertEquals(ChatReplyKind.MEMORY, prepared.kind)
        assertEquals("기억하고 있어요: 내 강아지 이름은 콩이야", prepared.draftText)
        // The teacher's pinned snapshot is the pre-teach recall: no second recall.
        assertEquals(0, probe.recallCalls)
        // A stored question would answer itself the next time it is asked.
        assertEquals(emptyList<String>(), probe.events)
        assertEquals(-1, prepared.learnedSerial)
        assertTrue(prepared.modelPrompt.contains("내 강아지 이름은 콩이야"))
    }

    @Test
    fun aStatementIsTaughtAndSaved() {
        val probe = FakeProbe()
        val prepared = ChatTurnFlow.prepare(
            probe, "내 고양이 이름은 나비야",
            before(prompt = "내 고양이 이름은 나비야", prediction = "", serial = -1, scorePpm = 0, tier = 0),
            strings,
        )
        assertEquals(listOf("teach", "save"), probe.events)
        assertEquals(probe.teachSerial, prepared.learnedSerial)
    }

    @Test
    fun prepareWithoutASnapshotRecallsTheCueBeforeTeaching() {
        val probe = FakeProbe().apply {
            lastSerialValue = 2
            lastScoreValue = 900_000
            hdcTierValue = 1
            hdcMaxPpmValue = 100_000
            hdcLabelValue = "약한 후보"
        }
        val prepared = ChatTurnFlow.prepare(probe, "고양이 이름이 뭐야?", before = null, strings = strings)
        assertEquals(ChatReplyKind.MEMORY, prepared.kind)
        assertEquals("기억하고 있어요: 고양이 이름은 나비야", prepared.draftText)
        assertEquals(listOf("recall"), probe.events)

        // A statement is recalled first as well, then taught.
        probe.events.clear()
        ChatTurnFlow.prepare(probe, "우리 집은 구 층이야", before = null, strings = strings)
        assertEquals(listOf("recall", "teach", "save"), probe.events)
    }

    @Test
    fun aLifeHdOnlyMatchAnswersFromThePinnedSnapshot() {
        val probe = FakeProbe()
        val prepared = ChatTurnFlow.prepare(
            probe, "고양이 이름이 뭐야?",
            before(serial = -1, prediction = "", scorePpm = 0, tier = 2,
                hdcLabel = "고양이 이름은 나비야", hdcMaxPpm = 360_000),
            strings,
        )
        assertEquals(ChatReplyKind.MEMORY, prepared.kind)
        assertEquals("기억하고 있어요: 고양이 이름은 나비야", prepared.draftText)
        assertTrue(prepared.modelPrompt.contains("고양이 이름은 나비야"))
    }

    @Test
    fun anUnmatchedQuestionIsAnsweredHonestlyAndNotStored() {
        val probe = FakeProbe().apply {
            memoryCountValue = 1
            wmValue = 0
            ltmValue = 0
        }
        val prepared = ChatTurnFlow.prepare(
            probe, "오늘 날씨 어때?",
            before(prediction = "", serial = -1, scorePpm = 0, tier = 0),
            strings,
        )
        assertEquals(ChatReplyKind.UNKNOWN, prepared.kind)
        assertEquals("그건 잘 모르겠어요. 아직 그런 기억은 없어요.", prepared.draftText)
        assertEquals("", prepared.modelPrompt)
        assertEquals(0, probe.teachCalls)
        assertEquals(0, probe.saveCalls)
    }

    @Test
    fun aDeclarationIsAcknowledgedWithItsStrippedFact() {
        val probe = FakeProbe().apply { teachSerial = 4 }
        val prepared = ChatTurnFlow.prepare(
            probe, "정정: 내 강아지 이름은 나비야",
            before(prompt = "정정: 내 강아지 이름은 나비야", prediction = "", serial = -1,
                scorePpm = 0, tier = 0),
            strings,
        )
        assertEquals(ChatReplyKind.LEARNED, prepared.kind)
        assertEquals("기억할게요: 내 강아지 이름은 나비야", prepared.draftText)
        assertTrue(prepared.modelPrompt.contains("내 강아지 이름은 나비야"))
    }

    @Test
    fun learningOffWithNoMatchSaysSoAndDoesNotTeach() {
        val probe = FakeProbe().apply { learningOn = false; memoryCountValue = 0; ltmValue = 0 }
        val prepared = ChatTurnFlow.prepare(
            probe, "강아지 이름이 뭐야?",
            before(prediction = "", serial = -1, scorePpm = 0, tier = 0),
            strings,
        )
        assertEquals(ChatReplyKind.LEARNING_OFF, prepared.kind)
        assertEquals("지금은 학습이 꺼져 있어서 새로 기억하지 못해요.", prepared.draftText)
        assertEquals(0, probe.teachCalls)
        assertEquals(0, probe.saveCalls)
        assertEquals(-1, prepared.learnedSerial)
    }

    @Test
    fun theDebugLedgerLivesInDetailNotInTheReplyBody() {
        val probe = FakeProbe()
        val prepared = ChatTurnFlow.prepare(probe, "강아지 이름이 뭐야?", before(), strings)
        // The body is prose.
        for (marker in listOf("LTP", "LTD", "score=", "learned=", "hdcTier=", "mem=")) {
            assertFalse("reply body leaked telemetry: $marker", prepared.draftText.contains(marker))
        }
        // The detail keeps the numbers for the collapsed message metadata.
        assertTrue(prepared.detail.contains("learned=-"))
        assertTrue(prepared.detail.contains("match=#3"))
        assertTrue(prepared.detail.contains("score=0.832"))
        assertTrue(prepared.detail.contains("hdcTier=2"))
        assertTrue(prepared.detail.contains("LTP=2656187318"))
        assertTrue(prepared.detail.contains("LTD=3756663338"))
        assertTrue(prepared.detail.contains("t=1586237816"))
    }

    @Test
    fun finishUsesASanitizedModelSentenceOnlyWhenTheModelIsReadyAndAnswers() {
        val probe = FakeProbe()
        val prepared = ChatTurnFlow.prepare(probe, "강아지 이름이 뭐야?", before(), strings)
        assertTrue(prepared.modelPrompt.isNotBlank())

        val ready = object : ChatReplyModel {
            override val ready = true
            var calls = 0
            override fun tryReply(prompt: String, maxTokens: Int, timeoutMs: Int): String {
                calls++
                assertEquals(ChatTurnFlow.MODEL_MAX_TOKENS, maxTokens)
                assertEquals(ChatTurnFlow.MODEL_TIMEOUT_MS, timeoutMs)
                assertTrue(prompt.contains("내 강아지 이름은 콩이야"))
                return "강아지 이름은 콩이래요!<|im_end|>"
            }
        }
        val modelReply = ChatTurnFlow.finish(prepared, ready)
        assertEquals(ChatReplyKind.MODEL, modelReply.kind)
        assertEquals("강아지 이름은 콩이래요!", modelReply.text)
        assertTrue(modelReply.usedModel)
        assertEquals(1, ready.calls)

        // An empty answer falls back to the recall sentence.
        val empty = object : ChatReplyModel {
            override val ready = true
            override fun tryReply(prompt: String, maxTokens: Int, timeoutMs: Int) = ""
        }
        val fallback = ChatTurnFlow.finish(prepared, empty)
        assertEquals(ChatReplyKind.MEMORY, fallback.kind)
        assertEquals("기억하고 있어요: 내 강아지 이름은 콩이야", fallback.text)
        assertFalse(fallback.usedModel)

        // An echo of the prompt is not accepted either.
        val echo = object : ChatReplyModel {
            override val ready = true
            override fun tryReply(prompt: String, maxTokens: Int, timeoutMs: Int) =
                "MEMORY: 내 강아지 이름은 콩이야\nUSER: 강아지 이름이 뭐야?"
        }
        assertEquals(ChatReplyKind.MEMORY, ChatTurnFlow.finish(prepared, echo).kind)
    }

    @Test
    fun finishNeverCallsAModelThatIsNotReady() {
        val prepared = ChatTurnFlow.prepare(FakeProbe(), "강아지 이름이 뭐야?", before(), strings)
        val busy = object : ChatReplyModel {
            override val ready = false
            var calls = 0
            override fun tryReply(prompt: String, maxTokens: Int, timeoutMs: Int): String {
                calls++
                return "should not be used"
            }
        }
        val reply = ChatTurnFlow.finish(prepared, busy)
        assertEquals(ChatReplyKind.MEMORY, reply.kind)
        assertFalse(reply.usedModel)
        assertEquals("a model held by a teacher drain is not asked", 0, busy.calls)
    }

    @Test
    fun finishDoesNotAskTheModelWhenThereIsNothingToGroundItOn() {
        val probe = FakeProbe().apply { memoryCountValue = 2 }
        val prepared = ChatTurnFlow.prepare(
            probe, "오늘 날씨 어때?",
            before(prediction = "", serial = -1, scorePpm = 0, tier = 0),
            strings,
        )
        assertEquals(ChatReplyKind.UNKNOWN, prepared.kind)
        assertEquals("", prepared.modelPrompt)
        val model = object : ChatReplyModel {
            override val ready = true
            var calls = 0
            override fun tryReply(prompt: String, maxTokens: Int, timeoutMs: Int): String {
                calls++
                return "지어낸 날씨"
            }
        }
        val reply = ChatTurnFlow.finish(prepared, model)
        assertEquals(ChatReplyKind.UNKNOWN, reply.kind)
        assertEquals(0, model.calls)
        assertFalse(reply.text.contains("날씨가"))
    }

    @Test
    fun aTurnWithNoModelStillReturnsTheRecallReply() {
        val prepared = ChatTurnFlow.prepare(FakeProbe(), "강아지 이름이 뭐야?", before(), strings)
        val reply = ChatTurnFlow.finish(prepared, null)
        assertEquals(ChatReplyKind.MEMORY, reply.kind)
        assertEquals("기억하고 있어요: 내 강아지 이름은 콩이야", reply.text)
    }
}
