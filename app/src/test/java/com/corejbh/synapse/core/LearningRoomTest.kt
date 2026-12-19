package com.corejbh.synapse.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * v0.7.1 — **`Synapse 학습방`** (`GRP·rmxtxmsjt34`) + **`학습방 프로토콜 v1`**.
 *
 * Kaya's QA gates are the groups below:
 *   ① room/kind whitelist (other rooms, DM, GRP·P, 읽음/입력 중/방정보 dropped);
 *   ② `[EVAL]` / `originTag=EVAL` / `[EVAL-RESULT]` dropped BEFORE speaker
 *      priority and before teach/probe/memory-slot entry;
 *   ③ untagged text is never learned; `[SYN-TEACH]` parsing (single-line and
 *      multi-line) and `id` deduplication across messages and syncs;
 *   ④ `USER_EXPLICIT` (전병헌) applies immediately vs `TEAM_TEACH` (the four
 *      team members) only at/above the 0.65 confidence gate (649 000 refused,
 *      650 000 applied);
 *   ⑤ atomic cursor — `lastSeenTime` + `sha256(time|who|kind|body)` recent hash
 *      set, same-second boundary, and NO cursor advance when the save fails so
 *      the next sync retries;
 *   ⑥ 15-minute minimum + idle/charging + exponential backoff;
 *   ⑦ no hardcoded server key anywhere in source, and the key never reaches the
 *      state file, the UI state or an error string.
 *
 * v0.7.2 adds the `bad response` diagnosis gates (group ⑧ below):
 *   a quoted/newline-pasted server key is cleaned on save and on read;
 *   redirects are followed explicitly (301/302/303/307/308, ≤ 5 hops, https only);
 *   and every response failure is named — `server: bad key`, `unexpected html`,
 *   `invalid json`, `missing messages` — without ever carrying the key or a URL.
 */
class LearningRoomTest {

    @Before
    fun setUp() = LearningRoomBoard.reset()

    @After
    fun tearDown() = LearningRoomBoard.reset()

    // ------------------------------------------------------------- fakes

    private class MapKV : KVStore {
        val map = HashMap<String, String>()
        override fun getString(key: String): String? = map[key]
        override fun putString(key: String, value: String) { map[key] = value }
    }

    private class FakeSession : LearningRoomEngineSession {
        val labels = mutableListOf<String>()
        var snapshotCalls = 0
        var restoreCalls = 0
        var teachCalls = 0
        var probeCalls = 0
        var saveCalls = 0
        var failSnapshot = false
        var failRestore = false
        var learningOff = false
        var nextScorePpm = 800_000
        var nextLabel: String? = null
        var nextSerial = 1
        var nextHdcTier = 0
        var nextHdcMaxPpm = 0
        val probes = mutableListOf<String>()

        override fun snapshot(): ByteArray? {
            snapshotCalls++
            if (failSnapshot) return null
            return labels.joinToString("\u0001").toByteArray(Charsets.UTF_8)
        }

        override fun restore(blob: ByteArray): Boolean {
            restoreCalls++
            if (failRestore) return false
            labels.clear()
            val s = String(blob, Charsets.UTF_8)
            if (s.isNotEmpty()) labels += s.split("\u0001")
            return true
        }

        override fun teach(text: String): Int {
            teachCalls++
            if (learningOff) return -1
            labels += text
            return labels.size
        }

        override fun probe(cue: String): RoomRecall {
            probeCalls++
            probes += cue
            val label = nextLabel ?: labels.lastOrNull().orEmpty()
            return RoomRecall(
                serial = nextSerial,
                scorePpm = nextScorePpm,
                label = label,
                hdcTier = nextHdcTier,
                hdcMaxPpm = nextHdcMaxPpm,
            )
        }

        override fun save() {
            saveCalls++
        }
    }

    private class FakeEngine : LearningRoomEngine {
        val session = FakeSession()
        var sections = 0
        var mutations = 0
        val recorded = mutableListOf<Pair<String, String>>()

        override fun <T> withEngine(block: LearningRoomEngineSession.() -> T): T {
            sections++
            return session.block()
        }

        override fun recordUserExplicit(topic: String, text: String) {
            recorded += topic to text
        }

        override fun markEngineMutation() {
            mutations++
        }
    }

    private fun tempDir(): File = Files.createTempDirectory("synapse-room-test").toFile()

    private fun store(dir: File) = LearningRoomStore(File(dir, "learning_room.json"))

    private fun roomMsg(
        time: String,
        who: String,
        body: String,
        kind: String = LearningRoomSchema.kindFor(LearningRoomSchema.DEFAULT_ROOM_ID),
    ) = LearningRoomMessage(time = time, who = who, kind = kind, body = body)

    private fun teachBody(
        id: String,
        by: String = "iris",
        q: String = "비트코인 블록 간격 목표는 몇 분인가?",
        a: String = "10분",
        check: String = "contains",
    ) = "[SYN-TEACH id=$id by=$by] Q: $q A: $a check: $check"

    private fun syncWith(
        engine: FakeEngine,
        dir: File = tempDir(),
        messages: List<LearningRoomMessage>,
        now: Long = 1_000_000L,
        roomId: String = LearningRoomSchema.DEFAULT_ROOM_ID,
    ): LearningRoomSyncResult {
        val syncer = LearningRoomSyncer(store(dir), engine) { now }
        return syncer.sync(messages, roomId, now)
    }

    // ------------------------------------------------- ① room/kind whitelist

    @Test
    fun onlyTheStudyRoomSpeechKindIsRead() {
        val kind = LearningRoomSchema.kindFor(LearningRoomSchema.DEFAULT_ROOM_ID)
        assertEquals("GRP·rmxtxmsjt34·발언", kind)

        val dropped = listOf(
            roomMsg("2026-12-19 14:00:00", "Iris", teachBody("a1"), kind = "발언"),
            roomMsg("2026-12-19 14:00:01", "Iris", teachBody("a2"), kind = "DM·S·발언"),
            roomMsg("2026-12-19 14:00:02", "Iris", teachBody("a3"), kind = "GRP·P·발언"),
            roomMsg("2026-12-19 14:00:03", "Iris", teachBody("a4"), kind = "GRP·rmxtxmsjt34·읽음"),
            roomMsg("2026-12-19 14:00:04", "Iris", teachBody("a5"), kind = "GRP·rmxtxmsjt34·입력 중"),
            roomMsg("2026-12-19 14:00:05", "Iris", teachBody("a6"), kind = "GRP·rmxtxmsjt34·방정보"),
            roomMsg("2026-12-19 14:00:06", "Iris", teachBody("a7"), kind = "GRP·otherroom1·발언"),
            roomMsg("2026-12-19 14:00:07", "Iris", teachBody("a8"), kind = "지시"),
        )
        for (m in dropped) {
            assertEquals(RoomDisposition.DROP_OTHER_KIND, LearningRoomFilter.classify(m))
        }
        val engine = FakeEngine()
        val result = syncWith(engine, messages = dropped)
        assertEquals(0, result.learned)
        assertEquals(dropped.size, result.skipped)
        assertEquals(0, engine.session.teachCalls)
        assertEquals(0, engine.sections)

        // The allow-listed kind passes the filter.
        assertEquals(RoomDisposition.TEAM, LearningRoomFilter.classify(roomMsg("t", "Iris", teachBody("ok"))))

        // A configurable room ID changes the allowed kind (default stays rmxtxmsjt34).
        val engine2 = FakeEngine()
        val other = syncWith(
            engine2,
            messages = listOf(roomMsg("2026-12-19 14:00:10", "Iris", teachBody("b1"))),
            roomId = "otheroom99",
        )
        assertEquals(0, other.learned)
        assertEquals(RoomDisposition.DROP_OTHER_KIND, LearningRoomFilter.classify(roomMsg("t", "Iris", teachBody("b1")), "otheroom99"))
        assertEquals("rmxtxmsjt34", LearningRoomSchema.DEFAULT_ROOM_ID)
        assertEquals(RoomDisposition.TEAM, LearningRoomFilter.classify(roomMsg("t", "Iris", teachBody("b1"), kind = "GRP·otheroom99·발언"), "otheroom99"))
    }

    // --------------------------------------- ② speaker whitelist & EVAL filter

    @Test
    fun nonWhitelistedSpeakerAndAppEchoAreDropped() {
        val outsiders = listOf("Dot", "dot", "Synapse", "스타인", "", "JBH")
        for (who in outsiders) {
            val m = roomMsg("2026-12-19 14:01:00", who, teachBody("x-$who"))
            assertEquals("speaker $who", RoomDisposition.DROP_SPEAKER, LearningRoomFilter.classify(m))
        }
        val echoes = listOf(
            roomMsg("2026-12-19 14:01:01", "Stein", "[SYNAPSE-REPORT] 지능점수 요약"),
            roomMsg("2026-12-19 14:01:02", "Stein", "[SYNAPSE-ECHO] " + teachBody("echo-1")),
            roomMsg("2026-12-19 14:01:03", "Iris", "[SYNAPSE-REPORT] " + teachBody("echo-2")),
        )
        for (m in echoes) assertEquals(RoomDisposition.DROP_ECHO, LearningRoomFilter.classify(m))

        val all = outsiders.map { who -> roomMsg("2026-12-19 14:01:10", who, teachBody("z-$who")) } + echoes
        val engine = FakeEngine()
        val result = syncWith(engine, messages = all)
        assertEquals(0, result.learned)
        assertEquals(all.size, result.skipped)
        assertEquals("no outsider or echo reaches teach", 0, engine.session.teachCalls)
        assertEquals(0, engine.recorded.size)
        assertEquals(0, engine.mutations)
    }

    @Test
    fun evalIsolationRunsBeforeSpeakerPriorityAndBeforeTeach() {
        // The owner is the highest priority — and even the owner's [EVAL] is dropped.
        val ownerEval = roomMsg("2026-12-19 14:02:00", "전병헌", teachBody("e1", by = "전병헌") + " [EVAL]")
        val ownerOrigin = roomMsg("2026-12-19 14:02:01", "전병헌", teachBody("e2", by = "전병헌") + " originTag=EVAL")
        val ownerSpaced = roomMsg("2026-12-19 14:02:02", "전병헌", teachBody("e3", by = "전병헌") + " originTag = EVAL")
        val teamResult = roomMsg("2026-12-19 14:02:03", "Iris", "[EVAL-RESULT] 지능점수 165 " + teachBody("e4"))
        val evalFirst = roomMsg("2026-12-19 14:02:04", "Iris", "[EVAL] [SYN-TEACH id=e5 by=iris] Q: x A: y check: exact")

        for (m in listOf(ownerEval, ownerOrigin, ownerSpaced, teamResult, evalFirst)) {
            assertEquals("body=${m.body.take(40)}", RoomDisposition.DROP_EVAL, LearningRoomFilter.classify(m))
        }
        // Control: the same owner message without an EVAL marker is OWNER.
        assertEquals(
            RoomDisposition.OWNER,
            LearningRoomFilter.classify(roomMsg("t", "전병헌", teachBody("ok", by = "전병헌"))),
        )

        val engine = FakeEngine()
        val result = syncWith(engine, messages = listOf(ownerEval, ownerOrigin, ownerSpaced, teamResult, evalFirst))
        assertEquals(0, result.learned)
        assertEquals(5, result.skipped)
        assertEquals("EVAL never reaches teach", 0, engine.session.teachCalls)
        assertEquals("EVAL never reaches probe/R-STDP", 0, engine.session.probeCalls)
        assertEquals("EVAL never enters the memory slot", 0, engine.session.labels.size)
        assertEquals("EVAL never becomes a USER_EXPLICIT fact", 0, engine.recorded.size)
        assertEquals(0, engine.mutations)
    }

    // -------------------------------------------- ③ protocol v1 & id dedupe

    @Test
    fun untaggedMessagesAreNeverLearned() {
        val msgs = listOf(
            roomMsg("2026-12-19 14:03:00", "전병헌", "마"),
            roomMsg("2026-12-19 14:03:01", "Iris", "확인했어. 설계안 승인할게."),
            roomMsg("2026-12-19 14:03:02", "Kaya", "학습방 프로토콜 v1 공지"),
            roomMsg("2026-12-19 14:03:03", "Stein", "태그 없는 내 보고"),
        )
        for (m in msgs) assertEquals(TeachParse.Untagged, LearningRoomProtocol.parse(m.body))
        val engine = FakeEngine()
        val result = syncWith(engine, messages = msgs)
        assertEquals(0, result.learned)
        assertEquals(4, result.skipped)
        assertEquals(0, engine.session.teachCalls)
        assertEquals(0, engine.sections)
    }

    @Test
    fun protocolV1ParsesSingleLineAndMultilineItems() {
        val s1 = LearningRoomProtocol.parse(
            "[SYN-TEACH id=seed-001 by=iris] Q: 비트코인 블록 간격 목표는 몇 분인가? A: 10분 check: contains"
        ) as TeachParse.Parsed
        assertEquals("seed-001", s1.item.id)
        assertEquals("iris", s1.item.by)
        assertEquals("비트코인 블록 간격 목표는 몇 분인가?", s1.item.question)
        assertEquals("10분", s1.item.answer)
        assertEquals(TeachCheck.CONTAINS, s1.item.check)

        val s2 = LearningRoomProtocol.parse(
            "[SYN-TEACH id=seed-002 by=iris] Q: 사과 3개, 배 5개에서 과일은 총 몇 개인가? 숫자만 답하라. A: 8 check: exact"
        ) as TeachParse.Parsed
        assertEquals("8", s2.item.answer)
        assertEquals(TeachCheck.EXACT, s2.item.check)

        val s3 = LearningRoomProtocol.parse(
            "[SYN-TEACH id=seed-004 by=iris] Q: SHRINCS는 어떤 종류의 서명 방식인가? A: 해시 기반 서명 check: contains"
        ) as TeachParse.Parsed
        assertEquals("해시 기반 서명", s3.item.answer)
        assertEquals("비트코인 블록 간격 목표는 몇 분인가? 10분", s1.item.factText)

        // Multi-line: Q:, A:, check: on their own lines (and an upper-case check word).
        val multi = LearningRoomProtocol.parse(
            """
            [SYN-TEACH id=multi-1 by=kaya]
            Q: 사과 3개, 배 5개에서 과일은 총 몇 개인가?
            A: 8개
            check: EXACT
            """.trimIndent()
        ) as TeachParse.Parsed
        assertEquals("multi-1", multi.item.id)
        assertEquals("kaya", multi.item.by)
        assertEquals("사과 3개, 배 5개에서 과일은 총 몇 개인가?", multi.item.question)
        assertEquals("8개", multi.item.answer)
        assertEquals(TeachCheck.EXACT, multi.item.check)

        val probe = LearningRoomProtocol.parse(
            "[SYN-TEACH id=p1 by=gilbert] Q: 오늘 날씨는? A: 모름 check: probe"
        ) as TeachParse.Parsed
        assertEquals(TeachCheck.PROBE, probe.item.check)

        // Malformed shapes are refused, not half-learned.
        val bad = listOf(
            "[SYN-TEACH id=bad1 by=iris] Q: 질문 A: 답",                  // no check
            "[SYN-TEACH id=bad2 by=iris] Q: 질문 A: 답 check: fuzzy",    // unknown check
            "[SYN-TEACH by=iris] Q: 질문 A: 답 check: exact",            // no id
            "[SYN-TEACH id=bad4 by=iris] Q: 질문 check: exact",          // no answer
            "[SYN-TEACH id=bad5 by=iris] A: 답 check: exact",            // no question
            "[SYN-TEACH",                                                // broken header
        )
        for (b in bad) {
            assertTrue("expected Malformed for: $b", LearningRoomProtocol.parse(b) is TeachParse.Malformed)
        }
        assertTrue(LearningRoomProtocol.parse("plain text without the tag") is TeachParse.Untagged)
    }

    @Test
    fun sameIdIsLearnedOnlyOnceAcrossMessagesAndSyncs() {
        val dir = tempDir()
        val engine = FakeEngine()
        val msgs = listOf(
            roomMsg("2026-12-19 13:56:47", "Iris", teachBody("seed-001")),
            // Same id re-posted later (different wording / time): never learned twice.
            roomMsg("2026-12-19 13:57:00", "Iris", teachBody("seed-001", a = "10분입니다")),
            roomMsg("2026-12-19 13:57:01", "Kaya", teachBody("seed-002", by = "kaya", q = "2 + 2?", a = "4", check = "exact")),
        )
        val r1 = syncWith(engine, dir, msgs, now = 1_000L)
        assertTrue(r1.ok)
        assertEquals(2, r1.learned)
        assertEquals(1, r1.skipped) // the duplicate id
        assertEquals(2, engine.session.teachCalls)

        // Same response again: nothing is fresh, nothing is taught.
        val r2 = syncWith(engine, dir, msgs, now = 2_000L)
        assertTrue(r2.ok)
        assertEquals(0, r2.learned)
        assertEquals(2, engine.session.teachCalls)
        assertEquals(2, engine.session.labels.size)

        // A new message repeating an already-learned id is skipped by the id ledger.
        val r3 = syncWith(
            engine, dir,
            msgs + roomMsg("2026-12-19 14:00:00", "Iris", teachBody("seed-002", q = "다른 질문?")),
            now = 3_000L,
        )
        assertEquals(0, r3.learned)
        assertEquals(1, r3.skipped)
        assertEquals(2, engine.session.teachCalls)

        // The ledger is persisted in learning_room.json.
        val raw = File(dir, "learning_room.json").readText()
        assertTrue(raw.contains("seed-001"))
        assertTrue(raw.contains("seed-002"))
    }

    // ------------------------------- ④ USER_EXPLICIT vs TEAM_TEACH 0.65 gate

    @Test
    fun ownerItemAppliesImmediatelyAsUserExplicit() {
        val dir = tempDir()
        val engine = FakeEngine()
        // A low recall score would fail the team gate — the owner's item ignores it.
        engine.session.nextScorePpm = 100_000
        val body = teachBody("jbh-1", by = "전병헌", q = "강아지 이름은 뭐야?", a = "나비", check = "exact")
        val result = syncWith(engine, dir, listOf(roomMsg("2026-12-19 14:04:00", "전병헌", body)), now = 5_000L)

        assertTrue(result.ok)
        assertEquals(1, result.learned)
        assertEquals(0, result.skipped)
        assertEquals(1, engine.session.teachCalls)
        assertEquals("USER_EXPLICIT applies without the TEAM probe", 0, engine.session.probeCalls)
        assertEquals(0, engine.session.restoreCalls)
        assertEquals("the kept item is checkpointed", 1, engine.session.saveCalls)
        assertEquals(listOf("강아지 이름은 뭐야? 나비"), engine.session.labels)
        assertEquals(1, engine.mutations)

        // Recorded in the teacher store as USER_EXPLICIT — Learning Score picks it up
        // as an Adaptation probe and invalidates contradicted items.
        assertEquals(1, engine.recorded.size)
        val (topic, text) = engine.recorded[0]
        assertEquals("강아지 이름은 뭐야?", topic)
        assertEquals("강아지 이름은 뭐야? 나비", text)

        // And it really lands in the teacher bridge store as USER_EXPLICIT.
        val bridge = TeacherBridge(
            store = TeacherMemoryStore(MapKV()),
            quarantine = QuarantineStore(MapKV()),
            engine = object : TeacherEngine {
                override val name = "scripted"
                override fun judge(case: TeacherCase) = ""
            },
            core = object : TeacherCoreApi {
                override fun captureSnapshot(prompt: String, topic: String) =
                    BeforeSnapshot(prompt, topic, "", -1, 0, 0, true, true, 0L)
                override fun applyCorrection(text: String): Int = 1
            },
        )
        val realEngine = object : LearningRoomEngine {
            val inner = FakeSession()
            override fun <T> withEngine(block: LearningRoomEngineSession.() -> T): T = inner.block()
            override fun recordUserExplicit(topic: String, text: String) { bridge.recordUserFact(topic, text) }
            override fun markEngineMutation() { bridge.markEngineMutation() }
        }
        val dir2 = tempDir()
        val r2 = LearningRoomSyncer(store(dir2), realEngine) { 6_000L }
            .sync(listOf(roomMsg("2026-12-19 14:04:01", "전병헌", body)), LearningRoomSchema.DEFAULT_ROOM_ID, 6_000L)
        assertEquals(1, r2.learned)
        val fact = bridge.facts().single()
        assertEquals(OriginTag.USER_EXPLICIT, fact.originTag)
        assertEquals("강아지 이름은 뭐야? 나비", fact.text)
        // Learning Score sees it as an Adaptation correction (EvalFact.from).
        val evalFact = EvalFact.from(bridge.facts()).single()
        assertTrue(evalFact.userExplicit)
        assertEquals(1L, bridge.generation())
    }

    @Test
    fun ownerCorrectionFromTheRoomDrivesLearningScoreAdaptationAndInvalidation() {
        val kv = MapKV()
        val bridge = TeacherBridge(
            store = TeacherMemoryStore(kv),
            quarantine = QuarantineStore(kv),
            engine = object : TeacherEngine {
                override val name = "scripted"
                override fun judge(case: TeacherCase) = ""
            },
            core = object : TeacherCoreApi {
                override fun captureSnapshot(prompt: String, topic: String) =
                    BeforeSnapshot(prompt, topic, "", -1, 0, 0, true, true, 0L)
                override fun applyCorrection(text: String): Int = 1
            },
        )
        val engine = object : LearningRoomEngine {
            val inner = FakeSession()
            override fun <T> withEngine(block: LearningRoomEngineSession.() -> T): T = inner.block()
            override fun recordUserExplicit(topic: String, text: String) { bridge.recordUserFact(topic, text) }
            override fun markEngineMutation() { bridge.markEngineMutation() }
        }
        val factText = "강아지 이름은 뭐야? 나비"
        val sync = LearningRoomSyncer(store(tempDir()), engine) { 1_000L }.sync(
            listOf(
                roomMsg(
                    "2026-12-19 14:10:00", "전병헌",
                    teachBody("jbh-2", by = "전병헌", q = "강아지 이름은 뭐야?", a = "나비", check = "exact"),
                ),
            ),
            LearningRoomSchema.DEFAULT_ROOM_ID,
            1_000L,
        )
        assertEquals(1, sync.learned)
        val facts = EvalFact.from(bridge.facts())
        assertEquals(1, facts.size)
        assertTrue(facts.single().userExplicit)
        assertEquals(factText, facts.single().text)

        // Learning Score reads the room-fed USER_EXPLICIT fact: the old 강아지 anchor
        // items are contradicted (invalidated) and the correction becomes an Adaptation probe.
        val corpus = listOf(
            "내 강아지 이름은 콩이야", "우리 집 고양이는 나비야", "오늘 회의는 세 시에 시작해",
            "비트코인은 21백만 개까지만 발행돼", "서울 지하철 2호선은 순환선이야",
        )
        val evaluator = LearningScoreEvaluator(object : EvalProbeCore {
            override fun snapshotState(): ByteArray? = ByteArray(1)
            override fun restoreState(bytes: ByteArray): Boolean = true
            override fun stateHash(): Long = 1L
            override fun probeRecall(cue: String): EvalRecall {
                val label = when {
                    cue.contains("나비") -> factText
                    cue.contains("강아지") -> "내 강아지 이름은 콩이야"
                    cue.contains("고양이") -> "우리 집 고양이는 나비야"
                    cue.contains("회의") || cue.contains("시작") -> "오늘 회의는 세 시에 시작해"
                    cue.contains("비트코인") || cue.contains("발행량") -> "비트코인은 21백만 개까지만 발행돼"
                    cue.contains("지하철") || cue.contains("2호선") -> "서울 지하철 2호선은 순환선이야"
                    else -> ""
                }
                return if (label.isEmpty()) EvalRecall(-1, 0, "", 1, 0)
                else EvalRecall(1, 800_000, label, 2, 500_000)
            }
            override fun memoryCount(): Int = corpus.size
            override fun memoryLabels(): List<String> = corpus
            override fun hdcWmUsed(): Int = 1
            override fun hdcLtmUsed(): Int = 1
            override fun pdLtp(): Long = 0
            override fun pdLtd(): Long = 0
            override fun timestep(): Long = 0
        }) { 2_000L }
        val probe = evaluator.probe(LearningScoreBank.items(0), facts)!!
        val record = evaluator.complete(probe, null, 40f, previous = null, trigger = LearningScoreSchema.TRIGGER_MANUAL)!!
        assertTrue("the owner's correction invalidates contradicted 강아지 items", record.invalidated > 0)
        val adaptation = record.sub(LearningSubScore.ADAPTATION)
        assertFalse(adaptation.measuring)
        assertEquals(1, adaptation.graded)
        assertEquals(1, adaptation.passed)
    }

    @Test
    fun teamItemNeedsThe065ConfidenceGate() {
        val dir = tempDir()
        val engine = FakeEngine()

        // 0.649 — below the gate: trial teach, probe, snapshot restored, nothing kept.
        engine.session.nextScorePpm = 649_000
        val below = syncWith(
            engine, dir,
            listOf(roomMsg("2026-12-19 14:05:00", "Iris", teachBody("t-below", q = "질문 하나?", a = "답 하나"))),
            now = 10_000L,
        )
        assertTrue(below.ok)
        assertEquals(0, below.learned)
        assertEquals(1, below.skipped)
        assertEquals(1, engine.session.teachCalls)
        assertEquals("the trial teach was rolled back", 1, engine.session.restoreCalls)
        assertEquals("nothing below the gate is ever checkpointed", 0, engine.session.saveCalls)
        assertTrue("nothing kept in the memory slot", engine.session.labels.isEmpty())
        assertEquals(0, engine.mutations)
        assertEquals(0, engine.recorded.size)

        // 0.650 — exactly at the gate with the check passing: kept.
        engine.session.nextScorePpm = 650_000
        engine.session.restoreCalls = 0
        val at = LearningRoomSyncer(store(dir), engine) { 11_000L }
            .sync(
                listOf(
                    roomMsg("2026-12-19 14:05:00", "Iris", teachBody("t-below", q = "질문 하나?", a = "답 하나")),
                    roomMsg("2026-12-19 14:05:01", "Iris", teachBody("t-at", q = "질문 둘?", a = "답 둘")),
                ),
                LearningRoomSchema.DEFAULT_ROOM_ID,
                11_000L,
            )
        assertEquals(1, at.learned)
        assertEquals(2, engine.session.teachCalls)
        assertEquals("kept item is not rolled back", 0, engine.session.restoreCalls)
        assertEquals("and it is checkpointed once", 1, engine.session.saveCalls)
        assertEquals(listOf("질문 둘? 답 둘"), engine.session.labels)
        assertEquals(1, engine.mutations)

        // High confidence but the check fails → not applied, restored.
        engine.session.nextScorePpm = 900_000
        engine.session.nextLabel = "전혀 다른 기억"
        engine.session.restoreCalls = 0
        val wrong = LearningRoomSyncer(store(dir), engine) { 12_000L }
            .sync(
                listOf(roomMsg("2026-12-19 14:05:02", "Kaya", teachBody("t-wrong", q = "질문 셋?", a = "답 셋", check = "exact"))),
                LearningRoomSchema.DEFAULT_ROOM_ID,
                12_000L,
            )
        assertEquals(0, wrong.learned)
        assertEquals(1, engine.session.restoreCalls)
        assertEquals(listOf("질문 둘? 답 둘"), engine.session.labels)

        // Snapshot unavailable → never taught at all.
        engine.session.nextLabel = null
        engine.session.failSnapshot = true
        val noSnap = LearningRoomSyncer(store(dir), engine) { 13_000L }
            .sync(
                listOf(roomMsg("2026-12-19 14:05:03", "Gilbert", teachBody("t-nosnap", by = "gilbert"))),
                LearningRoomSchema.DEFAULT_ROOM_ID,
                13_000L,
            )
        assertEquals(0, noSnap.learned)
        assertEquals(1, noSnap.skipped)
        assertTrue(engine.session.labels == listOf("질문 둘? 답 둘"))
        engine.session.failSnapshot = false

        // Learning OFF: teach returns −1 → restored, not learned.
        engine.session.learningOff = true
        val off = LearningRoomSyncer(store(dir), engine) { 14_000L }
            .sync(
                listOf(roomMsg("2026-12-19 14:05:04", "Stein", teachBody("t-off", by = "stein"))),
                LearningRoomSchema.DEFAULT_ROOM_ID,
                14_000L,
            )
        assertEquals(0, off.learned)
        assertTrue(engine.session.labels == listOf("질문 둘? 답 둘"))
    }

    @Test
    fun checkSemanticsVerifyTheRecalledAnswer() {
        fun recall(label: String, serial: Int = 1, score: Int = 800_000) =
            RoomRecall(serial = serial, scorePpm = score, label = label)

        // contains: the recalled sentence carries the answer.
        assertTrue(LearningRoomCheck.passed(TeachCheck.CONTAINS, "10분", recall("비트코인 블록 간격 목표는 몇 분인가? 10분")))
        assertTrue(LearningRoomCheck.passed(TeachCheck.CONTAINS, "10분", recall("블록 간격은 10분입니다")))
        assertFalse(LearningRoomCheck.passed(TeachCheck.CONTAINS, "10분", recall("비트코인은 21백만 개")))

        // exact: the answer itself, or the taught "<question> <answer>" ending in it — 18 is not 8.
        assertTrue(LearningRoomCheck.passed(TeachCheck.EXACT, "8", recall("8")))
        assertTrue(LearningRoomCheck.passed(TeachCheck.EXACT, "8", recall("사과 3개, 배 5개에서 과일은 총 몇 개인가? 8")))
        assertFalse(LearningRoomCheck.passed(TeachCheck.EXACT, "8", recall("총 18")))
        assertFalse(LearningRoomCheck.passed(TeachCheck.EXACT, "8", recall("8개")))

        // probe: any confident recall counts; an unmatched recall never does.
        assertTrue(LearningRoomCheck.passed(TeachCheck.PROBE, "확인", recall("확인")))
        assertFalse(LearningRoomCheck.passed(TeachCheck.PROBE, "확인", RoomRecall(serial = -1, label = "")))

        // RoomRecall.confidencePpm: SNN score when matched, LifeHD cosine fallback, 0 when unmatched.
        assertEquals(700_000, recall("x", score = 700_000).confidencePpm)
        val hdcOnly = RoomRecall(serial = -1, scorePpm = 0, label = "x", hdcTier = 2, hdcMaxPpm = 660_000)
        assertTrue(hdcOnly.matched)
        assertEquals(660_000, hdcOnly.confidencePpm)
        assertEquals(0, RoomRecall(serial = -1, label = "x", hdcTier = 2, hdcMaxPpm = 100_000).confidencePpm)
        assertEquals(0, RoomRecall(serial = 3, scorePpm = 900_000, label = "").confidencePpm)
    }

    // ---------------------------------------------------- ⑤ atomic cursor

    @Test
    fun cursorKeepsSameSecondBoundaryHashesAndAdvancesInOrder() {
        val m1 = roomMsg("2026-12-19 14:06:00", "Iris", "첫째")
        val m2 = roomMsg("2026-12-19 14:06:00", "Kaya", "둘째")
        val m3 = roomMsg("2026-12-19 14:06:00", "Gilbert", "셋째")

        // sha256 hex, kind included in the hash input.
        val h = LearningRoomCursor.hash(m1)
        assertEquals(64, h.length)
        assertTrue(h.all { it in "0123456789abcdef" })
        assertNotEquals(h, LearningRoomCursor.hash(m1.copy(kind = "발언")))
        assertNotEquals(h, LearningRoomCursor.hash(m2))

        val empty = LearningRoomState()
        val first = LearningRoomCursor.fresh(listOf(m1, m2), empty)
        assertEquals(listOf(m1, m2), first)
        val afterFirst = LearningRoomCursor.advance(empty, first)
        assertEquals("2026-12-19 14:06:00", afterFirst.lastSeenTime)
        assertEquals(listOf(LearningRoomCursor.hash(m1), LearningRoomCursor.hash(m2)), afterFirst.recentHashes)

        // Same response again → nothing fresh.
        assertTrue(LearningRoomCursor.fresh(listOf(m1, m2), afterFirst).isEmpty())

        // A boundary message arriving later at the same second is still picked up.
        val fresh3 = LearningRoomCursor.fresh(listOf(m1, m2, m3), afterFirst)
        assertEquals(listOf(m3), fresh3)
        val afterThird = LearningRoomCursor.advance(afterFirst, fresh3)
        assertEquals(3, afterThird.recentHashes.size)
        assertEquals("2026-12-19 14:06:00", afterThird.lastSeenTime)

        // Older messages are never fresh; a newer second replaces the hash set.
        val older = roomMsg("2026-12-19 14:05:59", "Iris", "옛날")
        assertTrue(LearningRoomCursor.fresh(listOf(older), afterThird).isEmpty())
        val later = roomMsg("2026-12-19 14:06:01", "Iris", "다음 초")
        val afterLater = LearningRoomCursor.advance(afterThird, listOf(later))
        assertEquals("2026-12-19 14:06:01", afterLater.lastSeenTime)
        assertEquals(listOf(LearningRoomCursor.hash(later)), afterLater.recentHashes)

        // End-to-end through the syncer: the boundary message is learned on the next sync.
        val dir = tempDir()
        val engine = FakeEngine()
        val e1 = roomMsg("2026-12-19 14:06:10", "Iris", teachBody("cs-1"))
        val e2 = roomMsg("2026-12-19 14:06:10", "Iris", teachBody("cs-2"))
        assertEquals(1, syncWith(engine, dir, listOf(e1), now = 100L).learned)
        assertEquals(0, syncWith(engine, dir, listOf(e1), now = 200L).learned)
        assertEquals(1, syncWith(engine, dir, listOf(e1, e2), now = 300L).learned)
        assertEquals(2, engine.session.teachCalls)
    }

    @Test
    fun failedSaveLeavesCursorInPlaceSoTheNextSyncRetries() {
        val dir = tempDir()
        val engine = FakeEngine()
        val st = store(dir)
        val m1 = roomMsg("2026-12-19 14:07:00", "Iris", teachBody("save-1"))

        // Make the temp path unwritable by putting a directory there.
        assertTrue(File(st.tempPath).mkdirs())
        val failed = LearningRoomSyncer(st, engine) { 100L }.sync(listOf(m1), LearningRoomSchema.DEFAULT_ROOM_ID, 100L)
        assertFalse(failed.ok)
        assertEquals("save failed", failed.error)
        assertFalse("no state file landed", File(dir, "learning_room.json").exists())
        assertEquals("cursor did not advance", "", st.load().lastSeenTime)
        assertTrue(st.load().learnedIds.isEmpty())

        // The retry succeeds and processes the same message.
        File(st.tempPath).delete()
        val ok = LearningRoomSyncer(st, engine) { 200L }.sync(listOf(m1), LearningRoomSchema.DEFAULT_ROOM_ID, 200L)
        assertTrue(ok.ok)
        assertEquals(1, ok.learned)
        assertEquals("2026-12-19 14:07:00", st.load().lastSeenTime)

        // A later failure leaves the previous committed file byte-for-byte identical.
        val rawBefore = File(dir, "learning_room.json").readText()
        val m2 = roomMsg("2026-12-19 14:08:00", "Iris", teachBody("save-2"))
        assertTrue(File(st.tempPath).mkdirs())
        val failed2 = LearningRoomSyncer(st, engine) { 300L }.sync(listOf(m1, m2), LearningRoomSchema.DEFAULT_ROOM_ID, 300L)
        assertFalse(failed2.ok)
        assertEquals(rawBefore, File(dir, "learning_room.json").readText())
        assertEquals("2026-12-19 14:07:00", st.load().lastSeenTime)
        // The retry after the fault is fixed receives m2 again.
        File(st.tempPath).delete()
        val retry = LearningRoomSyncer(st, engine) { 400L }.sync(listOf(m1, m2), LearningRoomSchema.DEFAULT_ROOM_ID, 400L)
        assertTrue(retry.ok)
        assertEquals(1, retry.learned)
        assertEquals("2026-12-19 14:08:00", st.load().lastSeenTime)
    }

    @Test
    fun failedFetchOrBadResponseRecordsTheFailureWithoutMovingTheCursor() {
        val dir = tempDir()
        val st = store(dir)
        // First a good state with a cursor.
        val engine = FakeEngine()
        val m1 = roomMsg("2026-12-19 14:09:00", "Iris", teachBody("good-1"))
        assertTrue(LearningRoomSyncer(st, engine) { 100L }.sync(listOf(m1), LearningRoomSchema.DEFAULT_ROOM_ID, 100L).ok)
        val rawGood = File(dir, "learning_room.json").readText()

        // recordFailure keeps the cursor and counts the failure for backoff.
        assertTrue(st.recordFailure(5_000L, "http 500"))
        val after = st.load()
        assertEquals("2026-12-19 14:09:00", after.lastSeenTime)
        assertEquals(rawGood.substringBefore("\"lastAttemptAtMs\""), File(dir, "learning_room.json").readText().substringBefore("\"lastAttemptAtMs\""))
        assertEquals(5_000L, after.lastAttemptAtMs)
        assertEquals("http 500", after.lastError)
        assertEquals(1, after.consecutiveFailures)
        assertEquals("2026-12-19 14:09:00", after.lastSeenTime)
        // The old cursor still resolves the same message as not fresh.
        assertTrue(LearningRoomCursor.fresh(listOf(m1), after).isEmpty())
    }

    // ---------------------------------------------- ⑥ schedule & backoff

    @Test
    fun backgroundScheduleNeedsIdleOrChargingFifteenMinutesAndBacksOff() {
        val now = 10_000_000L
        val base = LearningRoomState()

        // No key → never.
        assertEquals("no-key", LearningRoomScheduler.decision(base, now, charging = true, idle = true, hasKey = false).reason)
        // Awake and not charging → not now.
        assertEquals("not-idle-charging", LearningRoomScheduler.decision(base, now, charging = false, idle = false, hasKey = true).reason)
        // Either idle (!screenOn) or charging is enough.
        assertTrue(LearningRoomScheduler.decision(base, now, charging = false, idle = true, hasKey = true).run)
        assertTrue(LearningRoomScheduler.decision(base, now, charging = true, idle = false, hasKey = true).run)
        // First attempt (no previous attempt) runs.
        assertTrue(LearningRoomScheduler.decision(base, now, charging = false, idle = true, hasKey = true).run)

        // 15-minute minimum interval.
        val recent = base.copy(lastAttemptAtMs = now - 14 * 60_000L - 59_000L)
        val tooSoon = LearningRoomScheduler.decision(recent, now, charging = true, idle = true, hasKey = true)
        assertFalse(tooSoon.run)
        assertEquals("too-soon", tooSoon.reason)
        assertEquals(1_000L, tooSoon.waitMs)
        assertTrue(LearningRoomScheduler.decision(recent.copy(lastAttemptAtMs = now - 15 * 60_000L), now, true, true, true).run)

        // Exponential backoff after failures: 15 m → 30 m → 1 h → 2 h → 4 h (cap).
        assertEquals(15 * 60_000L, LearningRoomScheduler.requiredGapMs(0))
        assertEquals(15 * 60_000L, LearningRoomScheduler.requiredGapMs(1))
        assertEquals(30 * 60_000L, LearningRoomScheduler.requiredGapMs(2))
        assertEquals(60 * 60_000L, LearningRoomScheduler.requiredGapMs(3))
        assertEquals(120 * 60_000L, LearningRoomScheduler.requiredGapMs(4))
        assertEquals(240 * 60_000L, LearningRoomScheduler.requiredGapMs(5))
        assertEquals(240 * 60_000L, LearningRoomScheduler.requiredGapMs(9))

        val failed = base.copy(lastAttemptAtMs = now - 20 * 60_000L, consecutiveFailures = 2)
        val backoff = LearningRoomScheduler.decision(failed, now, charging = true, idle = true, hasKey = true)
        assertFalse(backoff.run)
        assertEquals("backoff", backoff.reason)
        assertEquals(10 * 60_000L, backoff.waitMs)
        val afterBackoff = LearningRoomScheduler.decision(failed.copy(lastAttemptAtMs = now - 30 * 60_000L), now, true, true, true)
        assertTrue(afterBackoff.run)
        assertEquals("backoff-ok", afterBackoff.reason)
        // Even a long time later, idle/charging is still required.
        assertEquals("not-idle-charging", LearningRoomScheduler.decision(failed.copy(lastAttemptAtMs = 0L), now, charging = false, idle = false, hasKey = true).reason)
    }

    // ------------------------------------------------- JSON response/store

    @Test
    fun responseJsonParsesOkAndMessagesAndRejectsBadSchemas() {
        val raw = """
            {"ok":true,"messages":[
              {"time":"2026-12-19 13:43:58","who":"전병헌","kind":"GRP·rmxtxmsjt34·방정보","body":"{\"name\":\"Synapse 학습방\",\"members\":[\"전병헌\",\"Iris\"]}"},
              {"time":"2026-12-19 13:56:47","who":"Iris","kind":"GRP·rmxtxmsjt34·발언","body":"[SYN-TEACH id=seed-001 by=iris] Q: 비트코인 블록 간격 목표는 몇 분인가? A: 10분 check: contains"},
              {"time":"2026-12-19 13:56:53","who":"Iris","kind":"GRP·rmxtxmsjt34·발언","body":"[SYN-TEACH id=seed-002 by=iris] Q: \"사과\" \u0026 \"배\"\nA: 8 check: exact"}
            ]}
        """.trimIndent()
        val messages = LearningRoomResponse.parse(raw)
        assertNotNull(messages)
        assertEquals(3, messages!!.size)
        assertEquals("2026-12-19 13:56:47", messages[1].time)
        assertEquals("Iris", messages[1].who)
        assertEquals("GRP·rmxtxmsjt34·발언", messages[1].kind)
        assertTrue(messages[1].body.contains("seed-001"))
        assertTrue(messages[2].body.contains("\"사과\" & \"배\""))
        assertTrue(messages[2].body.contains("\n"))

        // Not the schema → null (never a half-parsed list, never a cursor move).
        assertNull(LearningRoomResponse.parse("bad key"))
        assertNull(LearningRoomResponse.parse("{\"ok\":false,\"error\":\"bad key\"}"))
        assertNull(LearningRoomResponse.parse("{\"ok\":true}"))
        assertNull(LearningRoomResponse.parse("{\"ok\":true,\"messages\":\"no\"}"))
        assertNull(LearningRoomResponse.parse("{\"ok\":true,\"messages\":[{\"time\":\"t\""))
        assertNull(LearningRoomResponse.parse(""))
        assertNull(LearningRoomResponse.parse("<html>Sign in</html>"))
        // A message with a missing field still becomes a message with an empty field (dropped later).
        val sparse = LearningRoomResponse.parse("{\"ok\":true,\"messages\":[{\"time\":\"2026-12-19 14:00:00\"}]}")!!
        assertEquals("", sparse.single().who)
        assertEquals(RoomDisposition.DROP_OTHER_KIND, LearningRoomFilter.classify(sparse.single()))
    }

    // ------------------------------------------- ⑧ v0.7.2 bad response diagnosis

    @Test
    fun responseDiagnosticsNameTheActualFailureWithoutTheKeyOrUrl() {
        // Server said no: {"ok":false,"error":"bad key"} → "server: bad key".
        assertEquals(
            LearningRoomParse.Failed("server: bad key"),
            LearningRoomResponse.parseDetailed("{\"ok\":false,\"error\":\"bad key\"}"),
        )
        // The legacy parse() entry point still returns null for every failure shape.
        assertNull(LearningRoomResponse.parse("{\"ok\":false,\"error\":\"bad key\"}"))

        // HTML login/error page (also after BOM or whitespace) → unexpected html (<n> B).
        val html = "<html><body>Sign in</body></html>"
        assertEquals(
            LearningRoomParse.Failed("unexpected html (${html.length} B)"),
            LearningRoomResponse.parseDetailed(html),
        )
        val htmlWs = "\n  <!DOCTYPE html><html>error</html>"
        assertEquals(
            LearningRoomParse.Failed("unexpected html (${htmlWs.toByteArray(Charsets.UTF_8).size} B)"),
            LearningRoomResponse.parseDetailed(htmlWs),
        )
        val bomHtml = LearningRoomResponse.parseDetailed("\uFEFF<html>login</html>") as LearningRoomParse.Failed
        assertTrue(bomHtml.reason.startsWith("unexpected html ("))
        assertTrue(bomHtml.reason.endsWith(" B)"))

        // Not JSON, or the root is not an object → invalid json (<n> B).
        assertEquals(LearningRoomParse.Failed("invalid json (7 B)"), LearningRoomResponse.parseDetailed("bad key"))
        assertEquals(LearningRoomParse.Failed("invalid json (1 B)"), LearningRoomResponse.parseDetailed("["))
        assertEquals(LearningRoomParse.Failed("invalid json (2 B)"), LearningRoomResponse.parseDetailed("[]"))
        assertEquals(LearningRoomParse.Failed("invalid json (4 B)"), LearningRoomResponse.parseDetailed("null"))
        assertEquals(LearningRoomParse.Failed("invalid json (0 B)"), LearningRoomResponse.parseDetailed(""))

        // ok:true but messages missing / not a list → missing messages (<n> B).
        val noMessages = "{\"ok\":true}"
        assertEquals(
            LearningRoomParse.Failed("missing messages (${noMessages.length} B)"),
            LearningRoomResponse.parseDetailed(noMessages),
        )
        val badMessages = "{\"ok\":true,\"messages\":\"no\"}"
        assertEquals(
            LearningRoomParse.Failed("missing messages (${badMessages.length} B)"),
            LearningRoomResponse.parseDetailed(badMessages),
        )
        assertNull(LearningRoomResponse.parse(noMessages))
        assertNull(LearningRoomResponse.parse(badMessages))

        // The server's error text is sanitized: key-shaped and long tokens are
        // redacted, URLs are cut, non [A-Za-z0-9 _-] characters become spaces, cap 48.
        val fakeKey = "ct-" + "FAKE".repeat(6) + "0000"
        val echo = LearningRoomResponse.parseDetailed(
            "{\"ok\":false,\"error\":\"bad key $fakeKey https://example.com/?key=$fakeKey\"}",
        ) as LearningRoomParse.Failed
        assertEquals("server: bad key redacted", echo.reason)
        assertFalse("the key must never appear", echo.reason.contains(fakeKey))
        assertFalse("a URL must never appear", echo.reason.contains("http"))
        assertFalse(echo.reason.contains("example"))
        assertTrue(echo.reason.length <= "server: ".length + LearningRoomResponse.SERVER_ERROR_MAX_CHARS)
        assertTrue(Regex("^server: [A-Za-z0-9 _-]+$").matches(echo.reason))

        // Without a URL the key-shaped token is still redacted, and a long error is capped at 48.
        val echoOnly = LearningRoomResponse.parseDetailed(
            "{\"ok\":false,\"error\":\"invalid key $fakeKey\"}",
        ) as LearningRoomParse.Failed
        assertEquals("server: invalid key redacted", echoOnly.reason)
        val longError = "{\"ok\":false,\"error\":\"" + "abcdefghij ".repeat(10) + "\"}"
        val capped = (LearningRoomResponse.parseDetailed(longError) as LearningRoomParse.Failed).reason
        assertEquals("server: ".length + LearningRoomResponse.SERVER_ERROR_MAX_CHARS, capped.length)
        assertFalse(capped.contains("bad response"))

        // Nothing usable left in the error field → "server: error".
        assertEquals(
            LearningRoomParse.Failed("server: error"),
            LearningRoomResponse.parseDetailed("{\"ok\":false,\"error\":\"###\"}"),
        )
        assertEquals(
            LearningRoomParse.Failed("server: error"),
            LearningRoomResponse.parseDetailed("{\"ok\":false}"),
        )

        // The good response is unchanged through both entry points.
        val good = "{\"ok\":true,\"messages\":[{\"time\":\"t\",\"who\":\"Iris\",\"kind\":\"k\",\"body\":\"b\"}]}"
        val ok = LearningRoomResponse.parseDetailed(good) as LearningRoomParse.Ok
        assertEquals(listOf(LearningRoomMessage("t", "Iris", "k", "b")), ok.messages)
        assertEquals(ok.messages, LearningRoomResponse.parse(good))

        // The old blank "bad response" string is gone from the room sources.
        val managerSrc = File("src/main/java/com/corejbh/synapse/core/LearningRoomManager.kt").readText()
        val coreSrc = File("src/main/java/com/corejbh/synapse/core/LearningRoom.kt").readText()
        assertFalse(managerSrc.contains("\"bad response\""))
        assertTrue(managerSrc.contains("LearningRoomResponse.parseDetailed(raw)"))
        assertTrue(coreSrc.contains("fun parseDetailed(raw: String)"))
        assertTrue(coreSrc.contains("sanitizeServerError"))
    }

    @Test
    fun stateRoundTripsThroughTheAtomicJsonFile() {
        val dir = tempDir()
        val st = store(dir)
        val state = LearningRoomState(
            lastSeenTime = "2026-12-19 14:07:40",
            recentHashes = listOf("ab".repeat(32), "cd".repeat(32)),
            seenIds = listOf("seed-001", "seed-002"),
            learnedIds = listOf("seed-001"),
            lastAttemptAtMs = 1_766_112_000_000L,
            lastSuccessAtMs = 1_766_112_001_000L,
            lastLearned = 3,
            lastSkipped = 5,
            lastError = "io: SocketTimeoutException",
            consecutiveFailures = 2,
            totalLearned = 7,
        )
        assertTrue(st.save(state))
        assertEquals(state, st.load())
        assertFalse(File(st.tempPath).exists())
        val raw = st.readRaw()!!
        assertTrue(raw.startsWith("{\"v\":1"))
        assertTrue(raw.contains("\"lastSeenTime\":\"2026-12-19 14:07:40\""))

        // Corrupt or missing file → fresh state, no crash.
        File(dir, "learning_room.json").writeText("{\"v\":1,\"lastSeenTime\":")
        assertEquals(LearningRoomState(), st.load())
        assertEquals(LearningRoomState(), store(tempDir()).load())
    }

    // ------------------------------------------------- manager & secret

    private class ScriptedFetcher(var fn: (String) -> String) : LearningRoomFetcher {
        val urls = mutableListOf<String>()
        override fun fetch(url: String): String {
            urls += url
            return fn(url)
        }
    }

    @Test
    fun managerSyncsWithStoredConfigAndNeverExposesTheKey() {
        val dir = tempDir()
        val kv = MapKV()
        val engine = FakeEngine()
        val st = store(dir)
        val fakeKey = "ct-" + "FAKE".repeat(6) + "0000"
        val body = """
            {"ok":true,"messages":[
              {"time":"2026-12-19 13:56:47","who":"Iris","kind":"GRP·rmxtxmsjt34·발언","body":"${teachBody("seed-001").replace("\"", "\\\"")}"}
            ]}
        """.trimIndent()
        val fetcher = ScriptedFetcher { body }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val manager = LearningRoomManager(
            kv = kv,
            store = st,
            syncer = LearningRoomSyncer(st, engine),
            fetcher = fetcher,
            scope = scope,
            clock = { 1_766_112_000_000L },
        )

        // Default config: room ID rmxtxmsjt34, no key.
        assertEquals("rmxtxmsjt34", manager.roomId)
        assertFalse(manager.hasKey)
        // No key → the manual sync records a failure and never calls fetch.
        runBlocking { manager.syncNow()?.join() }
        assertTrue(fetcher.urls.isEmpty())
        assertEquals("server key not set", st.load().lastError)
        assertEquals("", st.load().lastSeenTime)

        // Store the key through the Lab path; it lives only in the prefs.
        kv.putString(LearningRoomConfigKeys.KEY_SERVER, "")
        manager.saveServerKey("  $fakeKey  ")
        assertTrue(manager.hasKey)
        assertEquals(fakeKey, kv.getString(LearningRoomConfigKeys.KEY_SERVER))
        manager.saveRoomId("bad id!")
        assertEquals("invalid room ID keeps the default", "rmxtxmsjt34", manager.roomId)
        manager.saveRoomId("rmxtxmsjt34")
        assertEquals("rmxtxmsjt34", manager.roomId)

        // Manual sync: GET ENDPOINT?key=…, parse, learn.
        runBlocking { manager.syncNow()?.join() }
        assertEquals(1, fetcher.urls.size)
        val url = fetcher.urls.single()
        assertTrue(url.startsWith(LearningRoomSchema.ENDPOINT + "?key="))
        assertTrue(url.contains(fakeKey))
        assertEquals(1, st.load().totalLearned)
        assertEquals(1, engine.session.teachCalls)

        // The key is NOT in the state file, the state JSON, or the UI state.
        val rawState = File(dir, "learning_room.json").readText()
        assertFalse(rawState.contains(fakeKey))
        assertFalse(st.load().lastError.contains(fakeKey))
        val ui = LearningRoomBoard.state.value
        assertTrue(ui.hasKey)
        assertEquals(1, ui.lastLearned)
        assertEquals(1, ui.totalLearned)
        assertEquals("", ui.lastError)
        assertFalse(ui.toString().contains(fakeKey))

        // A failing GET: the sanitized error is stored — never the exception message (key).
        fetcher.fn = { throw RuntimeException("boom $fakeKey") }
        runBlocking { manager.syncNow()?.join() }
        assertEquals("io: RuntimeException", st.load().lastError)
        assertFalse(File(dir, "learning_room.json").readText().contains(fakeKey))
        assertEquals(1, st.load().consecutiveFailures)

        // An HTTP status is reported as the code; a non-schema body names the actual failure.
        fetcher.fn = { throw LearningRoomHttpException(403) }
        runBlocking { manager.syncNow()?.join() }
        assertEquals("http 403", st.load().lastError)
        fetcher.fn = { "bad key" }
        runBlocking { manager.syncNow()?.join() }
        assertEquals("invalid json (7 B)", st.load().lastError)
        assertEquals("cursor untouched by failures", "2026-12-19 13:56:47", st.load().lastSeenTime)

        // Single-flight: one sync at a time.
        manager.saveServerKey("")
        assertNull(manager.maybeBackgroundSync(charging = true, idle = true))
        scope.cancel()
    }

    @Test
    fun saveServerKeyStripsQuotesWhitespaceAndNewlines() {
        val dir = tempDir()
        val kv = MapKV()
        val engine = FakeEngine()
        val st = store(dir)
        val key = "ct-TEST-KEY-1234"
        val fetcher = ScriptedFetcher { "{\"ok\":true,\"messages\":[]}" }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val manager = LearningRoomManager(
            kv = kv, store = st,
            syncer = LearningRoomSyncer(st, engine),
            fetcher = fetcher, scope = scope, clock = { 1_000L },
        )

        // Double quotes + CRLF + spaces around the key: all stripped on save.
        manager.saveServerKey("  \"$key\"  \r\n")
        assertEquals(key, kv.getString(LearningRoomConfigKeys.KEY_SERVER))
        assertEquals(key, manager.serverKey)
        assertTrue(manager.hasKey)

        // Single quotes and a trailing newline.
        manager.saveServerKey("'$key'\n")
        assertEquals(key, kv.getString(LearningRoomConfigKeys.KEY_SERVER))

        // BOM, quotes and a newline in the middle of the pasted text.
        manager.saveServerKey("\uFEFF  \"" + key.take(3) + "\r\n" + key.drop(3) + "\" \n")
        assertEquals(key, kv.getString(LearningRoomConfigKeys.KEY_SERVER))

        // Nested quotation marks are unwrapped too.
        manager.saveServerKey("\"'$key'\"")
        assertEquals(key, kv.getString(LearningRoomConfigKeys.KEY_SERVER))

        // A raw quoted value already in prefs (stored by 0.7.1) is cleaned on read,
        // and the fetch URL carries the clean key with no quotes or newlines.
        kv.putString(LearningRoomConfigKeys.KEY_SERVER, "\"$key\"\r\n")
        assertEquals(key, manager.serverKey)
        runBlocking { manager.syncNow()?.join() }
        assertEquals(1, fetcher.urls.size)
        val url = fetcher.urls.single()
        assertEquals(
            LearningRoomSchema.ENDPOINT + "?key=" + java.net.URLEncoder.encode(key, "UTF-8"),
            url,
        )
        assertFalse(url.contains("%22"))
        assertFalse(url.contains("%27"))
        assertFalse(url.contains("%0D"))
        assertFalse(url.contains("%0A"))
        assertFalse("the key never reaches the state file", File(dir, "learning_room.json").readText().contains(key))
        assertEquals("", st.load().lastError)

        // The pure sanitizer, directly.
        assertEquals(key, sanitizeServerKey(" \"$key\" \r\n"))
        assertEquals(key, sanitizeServerKey("'$key'"))
        assertEquals(key, sanitizeServerKey("\"'$key'\""))
        assertEquals(key, sanitizeServerKey("\uFEFF" + key.take(5) + "\t\n" + key.drop(5)))
        assertEquals("", sanitizeServerKey(" \r\n \"\" \n "))
        scope.cancel()
    }

    @Test
    fun pastedBacktickKeyPrefixAndQuotesCleanAndExposeOnlyLength() {
        val dir = tempDir()
        val kv = MapKV()
        val engine = FakeEngine()
        val st = store(dir)
        val key = "ct-TEST-KEY-1234"
        val fetcher = ScriptedFetcher { "{\"ok\":true,\"messages\":[]}" }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val manager = LearningRoomManager(
            kv = kv, store = st,
            syncer = LearningRoomSyncer(st, engine),
            fetcher = fetcher, scope = scope, clock = { 2_000L },
        )

        // Pure sanitizer: backticks, mixed quote nesting, a key= / ?key= / &key=
        // prefix in any case, BOM, spaces, tabs and CRLF — all cleaned.
        assertEquals(key, sanitizeServerKey("`$key`"))
        assertEquals(key, sanitizeServerKey("  ``  `$key`  ``  "))
        assertEquals(key, sanitizeServerKey("`\"'$key'\"`"))
        assertEquals(key, sanitizeServerKey("key=$key"))
        assertEquals(key, sanitizeServerKey("?key=$key"))
        assertEquals(key, sanitizeServerKey("&key=$key"))
        assertEquals(key, sanitizeServerKey("KEY=$key"))
        assertEquals(key, sanitizeServerKey("?KeY=`$key`"))
        assertEquals(key, sanitizeServerKey("\"key=$key\"\r\n"))
        assertEquals(key, sanitizeServerKey("`?key=\"$key\"`\n"))
        assertEquals(key, sanitizeServerKey("key=" + key.take(4) + " \n\t " + key.drop(4)))
        assertEquals("", sanitizeServerKey("```   \n `?key=` ```"))
        assertEquals(key, sanitizeServerKey(key))

        // Manager save: every wrapper is gone before the prefs are written, and
        // the board carries the cleaned length only.
        manager.saveServerKey("  `?key=\"$key\"` \r\n")
        assertEquals(key, kv.getString(LearningRoomConfigKeys.KEY_SERVER))
        assertEquals(key, manager.serverKey)
        assertTrue(manager.hasKey)
        assertTrue(LearningRoomBoard.state.value.hasKey)
        assertEquals(key.length, LearningRoomBoard.state.value.keyLength)

        // A wrapped value already in prefs (BOM, mixed quotes, KEY=, backticks,
        // CRLF inside) is cleaned on read and the sync succeeds with the URL.
        kv.putString(
            LearningRoomConfigKeys.KEY_SERVER,
            "\uFEFF\"KEY=`" + key.take(5) + "\r\n" + key.drop(5) + "`\"",
        )
        assertEquals(key, manager.serverKey)
        runBlocking { manager.syncNow()?.join() }
        assertEquals(1, fetcher.urls.size)
        assertEquals(
            LearningRoomSchema.ENDPOINT + "?key=" + java.net.URLEncoder.encode(key, "UTF-8"),
            fetcher.urls.single(),
        )
        assertEquals("", st.load().lastError)

        // The board exposes only the cleaned key's length — never the key or any
        // part of it (head, tail or the whole string).
        val ui = LearningRoomBoard.state.value
        assertTrue(ui.hasKey)
        assertEquals(key.length, ui.keyLength)
        assertEquals("", ui.lastError)
        assertFalse(ui.toString().contains(key))
        assertFalse(ui.toString().contains(key.take(6)))
        assertFalse(ui.toString().contains(key.takeLast(4)))
        assertFalse(ui.toString().contains("ct-TEST"))
        assertFalse(File(dir, "learning_room.json").readText().contains(key))

        // A pasted wrapper in prefs is re-counted on publish from the getter.
        kv.putString(LearningRoomConfigKeys.KEY_SERVER, "`?key=$key`\n")
        manager.saveRoomId("rmxtxmsjt34")
        assertEquals(key.length, LearningRoomBoard.state.value.keyLength)

        // Clearing the key zeroes the length too.
        manager.clearServerKey()
        assertFalse(LearningRoomBoard.state.value.hasKey)
        assertEquals(0, LearningRoomBoard.state.value.keyLength)
        scope.cancel()
    }

    @Test
    fun managerReportsDetailedReasonsForBadResponses() {
        val dir = tempDir()
        val kv = MapKV()
        val engine = FakeEngine()
        val st = store(dir)
        val fullKey = "ct-" + "FAKE".repeat(6) + "0000"
        kv.putString(LearningRoomConfigKeys.KEY_SERVER, fullKey)
        val fetcher = ScriptedFetcher { "{\"ok\":false,\"error\":\"bad key\"}" }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val manager = LearningRoomManager(
            kv = kv, store = st,
            syncer = LearningRoomSyncer(st, engine),
            fetcher = fetcher, scope = scope, clock = { 5_000L },
        )

        // Server rejected the key: the reason names the server's error, never the key.
        runBlocking { manager.syncNow()?.join() }
        assertEquals("server: bad key", st.load().lastError)
        assertEquals("", st.load().lastSeenTime)
        assertFalse(File(dir, "learning_room.json").readText().contains(fullKey))
        assertFalse(LearningRoomBoard.state.value.lastError.contains(fullKey))
        assertEquals("server: bad key", LearningRoomBoard.state.value.lastError)

        // Server echoes the key in its error → redacted before it reaches state/UI.
        fetcher.fn = { "{\"ok\":false,\"error\":\"bad key $fullKey\"}" }
        runBlocking { manager.syncNow()?.join() }
        val echoed = st.load().lastError
        assertEquals("server: bad key redacted", echoed)
        assertFalse(echoed.contains(fullKey))
        assertFalse(File(dir, "learning_room.json").readText().contains(fullKey))

        // An HTML page (login page / proxy error) is named as HTML with its size.
        val html = "<html><body>Sign in</body></html>"
        fetcher.fn = { html }
        runBlocking { manager.syncNow()?.join() }
        assertEquals(
            "unexpected html (${html.toByteArray(Charsets.UTF_8).size} B)",
            st.load().lastError,
        )

        // A body that is not JSON at all.
        fetcher.fn = { "bad key" }
        runBlocking { manager.syncNow()?.join() }
        assertEquals("invalid json (7 B)", st.load().lastError)

        // ok:true without a messages list.
        fetcher.fn = { "{\"ok\":true}" }
        runBlocking { manager.syncNow()?.join() }
        assertEquals("missing messages (11 B)", st.load().lastError)

        // A redirect failure keeps its fixed detail (never a URL) and the status code.
        fetcher.fn = { throw LearningRoomHttpException(302, "redirect limit") }
        runBlocking { manager.syncNow()?.join() }
        assertEquals("http 302 (redirect limit)", st.load().lastError)
        fetcher.fn = { throw LearningRoomHttpException(302, "insecure redirect") }
        runBlocking { manager.syncNow()?.join() }
        assertEquals("http 302 (insecure redirect)", st.load().lastError)

        // The old blank "bad response" never appears; every failure counted for backoff.
        assertNotEquals("bad response", st.load().lastError)
        assertEquals(7, st.load().consecutiveFailures)
        assertFalse(File(dir, "learning_room.json").readText().contains(fullKey))
        scope.cancel()
    }

    @Test
    fun redirectRulesAreExplicitUpToFiveHopsOverHttpsOnly() {
        val current = java.net.URL("https://script.google.com/macros/s/AKfy/test/exec?key=abc")

        // 301/302/303/307/308 are followed; anything else is not a redirect.
        for (code in listOf(301, 302, 303, 307, 308)) {
            assertTrue("$code is a redirect", LearningRoomRedirect.isRedirect(code))
        }
        for (code in listOf(200, 204, 300, 304, 305, 306, 400, 403, 404, 500, 503)) {
            assertFalse("$code is not a redirect", LearningRoomRedirect.isRedirect(code))
        }
        assertEquals(5, LearningRoomRedirect.MAX_HOPS)

        // Apps Script's absolute 302 target (script.google.com → script.googleusercontent.com).
        val absolute = LearningRoomRedirect.resolve(
            current,
            "https://script.googleusercontent.com/macros/echo?user_content_key=abc123",
        )!!
        assertEquals("https", absolute.protocol)
        assertEquals("script.googleusercontent.com", absolute.host)
        assertEquals("/macros/echo", absolute.path)
        assertEquals("user_content_key=abc123", absolute.query)

        // A relative Location resolves against the current https URL.
        val relative = LearningRoomRedirect.resolve(current, "/macros/echo?x=1")!!
        assertEquals("script.google.com", relative.host)
        assertEquals("https", relative.protocol)

        // HTTPS only: an http downgrade or any other scheme is refused.
        assertNull(LearningRoomRedirect.resolve(current, "http://script.googleusercontent.com/macros/echo"))
        assertNull(LearningRoomRedirect.resolve(current, "javascript:alert(1)"))
        assertNull(LearningRoomRedirect.resolve(current, ""))
        assertNull(LearningRoomRedirect.resolve(current, "   "))
        assertNull(LearningRoomRedirect.resolve(current, null))

        // The fetcher turns automatic following off and applies these rules itself.
        val src = File("src/main/java/com/corejbh/synapse/core/LearningRoomManager.kt").readText()
        assertTrue(src.contains("instanceFollowRedirects = false"))
        assertFalse(src.contains("instanceFollowRedirects = true"))
        assertTrue(src.contains("LearningRoomRedirect.isRedirect(status)"))
        assertTrue(src.contains("LearningRoomRedirect.resolve(current, location)"))
        assertTrue(src.contains("LearningRoomHttpException(status, \"redirect limit\")"))
        assertTrue(src.contains("LearningRoomHttpException(status, \"insecure redirect\")"))
        assertTrue(src.contains("hops >= LearningRoomRedirect.MAX_HOPS"))
    }

    @Test
    fun managerBackgroundSyncObeysTheSchedule() {
        val dir = tempDir()
        val kv = MapKV()
        val engine = FakeEngine()
        val st = store(dir)
        kv.putString(LearningRoomConfigKeys.KEY_SERVER, "ct-TEST-ONLY")
        val fetcher = ScriptedFetcher { """{"ok":true,"messages":[]}""" }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        var now = 10_000_000L
        val manager = LearningRoomManager(
            kv = kv, store = st,
            syncer = LearningRoomSyncer(st, engine),
            fetcher = fetcher, scope = scope, clock = { now },
        )

        // Awake & not charging → no sync job.
        assertNull(manager.maybeBackgroundSync(charging = false, idle = false))
        assertTrue(fetcher.urls.isEmpty())

        // Idle → runs once.
        val first = manager.maybeBackgroundSync(charging = false, idle = true)
        assertNotNull(first)
        runBlocking { first?.join() }
        assertEquals(1, fetcher.urls.size)
        assertEquals(now, st.load().lastAttemptAtMs)

        // 5 minutes later → still inside the 15-minute minimum.
        now += 5 * 60_000L
        assertNull(manager.maybeBackgroundSync(charging = true, idle = true))
        assertEquals(1, fetcher.urls.size)

        // 15 minutes after the last attempt → allowed again.
        now += 10 * 60_000L
        val second = manager.maybeBackgroundSync(charging = true, idle = false)
        assertNotNull(second)
        runBlocking { second?.join() }
        assertEquals(2, fetcher.urls.size)

        // Failure 1 → the next gap is still the 15-minute minimum.
        fetcher.fn = { throw LearningRoomHttpException(500) }
        now += 15 * 60_000L
        val third = manager.maybeBackgroundSync(charging = true, idle = false)
        assertNotNull(third)
        runBlocking { third?.join() }
        assertEquals(1, st.load().consecutiveFailures)
        now += 5 * 60_000L
        assertNull(manager.maybeBackgroundSync(charging = true, idle = false))
        // Failure 2 → 30-minute backoff: 20 minutes after it is still refused.
        now += 10 * 60_000L
        val fourthFail = manager.maybeBackgroundSync(charging = true, idle = false)
        assertNotNull(fourthFail)
        runBlocking { fourthFail?.join() }
        assertEquals(2, st.load().consecutiveFailures)
        now += 20 * 60_000L
        assertNull(manager.maybeBackgroundSync(charging = true, idle = false))
        now += 10 * 60_000L
        fetcher.fn = { """{"ok":true,"messages":[]}""" }
        val fifth = manager.maybeBackgroundSync(charging = true, idle = false)
        assertNotNull(fifth)
        runBlocking { fifth?.join() }
        assertEquals(0, st.load().consecutiveFailures)
        scope.cancel()
    }

    @Test
    fun noHardcodedServerKeyAnywhereInSource() {
        val keyPattern = Regex("ct-[A-Za-z0-9]{24,}")
        val roots = listOf(
            File("src/main/java"),
            File("src/main/res"),
            File("src/test/java"),
        )
        var scanned = 0
        for (root in roots) {
            root.walkTopDown().filter { it.isFile }.forEach { file ->
                scanned++
                val text = file.readText()
                assertFalse(
                    "${file.path} contains a server key literal",
                    keyPattern.containsMatchIn(text),
                )
            }
        }
        assertTrue(scanned > 10)

        // The endpoint constant is the plain web app URL — no key in it.
        assertEquals(
            "https://script.google.com/macros/s/AKfycbw3xuZM_NNg5O_oEKolBc2IX_8L0PL7Gl05pJjNDqw_s59I9dAXQao8_TNbK4441i9b/exec",
            LearningRoomSchema.ENDPOINT,
        )
        assertFalse(LearningRoomSchema.ENDPOINT.contains("key="))

        // The key is only stored in the app-private prefs and never logged.
        val managerSrc = File("src/main/java/com/corejbh/synapse/core/LearningRoomManager.kt").readText()
        assertFalse(managerSrc.contains("Log."))
        assertFalse(managerSrc.contains("println"))
        assertTrue(managerSrc.contains("LearningRoomConfigKeys.KEY_SERVER"))
        val coreSrc = File("src/main/java/com/corejbh/synapse/core/LearningRoom.kt").readText()
        assertFalse(coreSrc.contains("println"))
        assertFalse(coreSrc.contains("server_key"))
        // The UI field is masked and write-only.
        val lab = File("src/main/java/com/corejbh/synapse/ui/LabScreen.kt").readText()
        assertTrue(lab.contains("PasswordVisualTransformation()"))
        assertFalse(lab.contains("manager.serverKey"))
        // v0.7.3: the key row shows only hasKey and the cleaned length.
        assertTrue(lab.contains("R.string.learning_room_key_saved_len, ui.keyLength"))
    }

    @Test
    fun labAndBackgroundServiceWiring() {
        val lab = File("src/main/java/com/corejbh/synapse/ui/LabScreen.kt").readText()
        val app = File("src/main/java/com/corejbh/synapse/ui/App.kt").readText()
        val application = File("src/main/java/com/corejbh/synapse/SynapseApplication.kt").readText()
        val service = File("src/main/java/com/corejbh/synapse/bg/BgLearningService.kt").readText()

        assertTrue(lab.contains("LearningRoomCard(manager = learningRoom)"))
        assertTrue(lab.contains("index = \"05\""))
        assertTrue(lab.contains("R.string.learning_room_title"))
        assertTrue(lab.contains("R.string.learning_room_sync"))
        assertTrue(lab.contains("R.string.learning_room_key_hint"))
        assertTrue(lab.contains("R.string.learning_room_last_sync"))
        assertTrue(lab.contains("R.string.learning_room_learned"))
        assertTrue(lab.contains("R.string.learning_room_skipped"))
        assertTrue(lab.contains("manager.saveServerKey("))
        assertTrue(lab.contains("manager.saveRoomId("))
        assertTrue(lab.contains("manager.syncNow()"))
        assertTrue(lab.contains("LearningRoomBoard.state.collectAsState()"))
        assertTrue(app.contains("learningRoom = app.learningRoom"))

        assertTrue(application.contains("\"learning_room.json\""))
        assertTrue(application.contains("LearningRoomManager("))
        assertTrue(application.contains("SynapseLearningRoomEngine(worker, teacher)"))
        assertTrue(application.contains("HttpLearningRoomFetcher()"))

        assertTrue(service.contains("learningRoom.maybeBackgroundSync("))
        assertTrue(service.contains("charging = sample.charging"))
        assertTrue(service.contains("idle = !sample.screenOn"))

        // Strings in all three locales.
        val keys = listOf(
            "learning_room_title", "learning_room_sub", "learning_room_key", "learning_room_key_hint",
            "learning_room_key_saved", "learning_room_key_saved_len", "learning_room_key_missing", "learning_room_key_state",
            "learning_room_room_id", "learning_room_room_hint", "learning_room_save",
            "learning_room_sync", "learning_room_syncing", "learning_room_last_sync",
            "learning_room_learned", "learning_room_skipped", "learning_room_status",
            "learning_room_never", "learning_room_ok",
        )
        for (locale in listOf("values", "values-ko", "values-ja")) {
            val text = File("src/main/res/$locale/strings.xml").readText()
            for (k in keys) {
                assertTrue("$locale is missing $k", text.contains("name=\"$k\""))
            }
        }
        val ko = File("src/main/res/values-ko/strings.xml").readText()
        assertTrue(ko.contains(">Synapse 학습방<"))
        assertTrue(ko.contains(">학습방 동기화<"))
        assertTrue(ko.contains(">서버 키<"))
        assertTrue(ko.contains(">저장됨 (%1\$d자) · ••••••••<"))
        assertTrue(File("src/main/res/values/strings.xml").readText().contains(">saved (%1\$d) · ••••••••<"))
        assertTrue(File("src/main/res/values-ja/strings.xml").readText().contains(">保存済み (%1\$d) · ••••••••<"))
    }
}
