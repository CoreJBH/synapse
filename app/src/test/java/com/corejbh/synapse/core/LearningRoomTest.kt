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
 *   ⑥ v0.7.4: 5-minute minimum, no idle/charging gate, exponential backoff 15 m→4 h;
 *   ⑦ no hardcoded server key anywhere in source, and the key never reaches the
 *      state file, the UI state or an error string.
 *
 * v0.7.2 adds the `bad response` diagnosis gates (group ⑧ below):
 *   a quoted/newline-pasted server key is cleaned on save and on read;
 *   redirects are followed explicitly (301/302/303/307/308, ≤ 5 hops, https only);
 *   and every response failure is named — `server: bad key`, `unexpected html`,
 *   `invalid json`, `missing messages` — without ever carrying the key or a URL.
 *
 * v0.7.4 adds (group ⑨ below):
 *   - `check: exact` extracts the answer after the LAST `A:` (case-insensitive)
 *     of a `Q: … A: <answer>` label and compares it trimmed/case-insensitively;
 *   - a v1 `learning_room.json` is migrated once (`v` 1 → 2): `seenIds` reset to
 *     `learnedIds` and the cursor rewound so rejected items (`day1`/`gen` exact)
 *     are re-evaluated once and learned ids are never taught twice;
 *   - the `[SYNAPSE-REPORT] device=… v=0.7.7-teacher total=… learned=[…] skipped=[…]`
 *     POST after new items, dropped by the filter;
 *   - the 15-minute OS JobScheduler job (`LearningRoomSyncJobService`) and the
 *     app-start background sync.
 *
 * v0.7.5 adds (group ⑩ below):
 *   - the report is posted as `who="Stein"` (`LearningRoomSchema.REPORT_WHO`) and a
 *     `[SYNAPSE-REPORT]` body from `Stein` is still `DROP_ECHO` (the filter checks
 *     the app marker before the speaker whitelist); a normal `Stein` item stays
 *     `TEAM`;
 *   - an Apps Script POST body `{"ok":false,"error":"bad who"}` (HTTP 200) is a
 *     failure, with the error sanitized (no key/URL/token); empty/HTML/ok:true
 *     bodies stay accepted;
 *   - `pendingReport` / `lastReportAtMs` / `lastReportError` persist in
 *     `learning_room.json`: built and saved before the POST, kept + error recorded
 *     on failure (sync error/backoff untouched), retried by the next sync even
 *     with no new messages, cleared once so it is never posted twice; a phone at
 *     `totalLearned > 0 && lastReportAtMs == 0` gets one initial catch-up report;
 *   - `LearningRoomUiState.hasPendingReport` / `lastReportAtMs` / `lastReportError`
 *     and the Lab `보고` row (`learning_room_report_label`).
 *
 * v0.7.6 adds (group ⑪ below):
 *   - every `[SYNAPSE-REPORT]` `skipped=[…]` entry is `<id>@<0.xx>:<reason>` with the
 *     measured confidence (`%.2f`, Locale.US) and the rejection reason — `gate`
 *     (below 0.65), `check` (gate passed, check failed), `both` (both failed) or
 *     `teach` (`serial <= 0` / no snapshot, confidence 0.00);
 *   - `learned=[…]` stays plain ids, and `seenIds` / `learnedIds` in
 *     `learning_room.json` always store the plain `item.id` (never `@…`);
 *   - `LearningRoomJson.VERSION` stays 2 (no cursor rewind / migration), and
 *     `pendingReport` keeps the formatted `skipped=[…]` string verbatim.
 *
 * v0.7.7 adds (group ⑫ below):
 *   - `RoomRecall` records the SNN and HDC components (`snnPpm` / `hdcPpm`) and
 *     BOTH report lists carry them: `learned=[id@0.82(0.75/0.88)]`,
 *     `skipped=[id@0.48:gate(0.00/0.87)]` (`LearningRoomEntry`);
 *   - `seenIds` / `learnedIds` stay plain ids (`LearningRoomIds.plain`; a loaded
 *     ledger with an `@…` suffix is stripped), `pendingReport` / v2 / `DROP_ECHO`
 *     unchanged, and `LearningRoomSyncResult.learnedIds` stays plain while
 *     `learnedEntries` carries the formatted report entries;
 *   - when `snnPpm == 0` the confidence is the HDC value (`max(score, hdcPpm,
 *     HDC match)`), never `0.55*hdcPpm`, so a stronger HDC match is never scored
 *     below a weaker one around the 0.42 recall threshold.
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
        // v0.7.7 — score components the fake probe reports (0.75 / 0.88 → 0.82 weighted).
        var nextSnnPpm = 750_000
        var nextHdcPpm = 880_000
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
                snnPpm = nextSnnPpm,
                hdcPpm = nextHdcPpm,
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
        // v0.7.7 — the probe after teach is DIAGNOSTIC ONLY (score 0.10 is far
        // below the team gate): the item still applies, is never rolled back.
        assertEquals(1, engine.session.probeCalls)
        assertEquals(listOf("강아지 이름은 뭐야?"), engine.session.probes)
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
    fun backgroundScheduleIgnoresIdleChargingRunsEveryFiveMinutesAndBacksOff() {
        val now = 10_000_000L
        val base = LearningRoomState()

        // v0.7.4 — 5-minute minimum, no idle/charging gate.
        assertEquals(5 * 60_000L, LearningRoomSchema.MIN_SYNC_INTERVAL_MS)

        // No key → never.
        assertEquals("no-key", LearningRoomScheduler.decision(base, now, charging = true, idle = true, hasKey = false).reason)
        assertEquals("no-key", LearningRoomScheduler.decision(base, now, charging = false, idle = false, hasKey = false).reason)

        // With a key the screen/charger state does not matter: awake and not charging runs too.
        assertTrue(LearningRoomScheduler.decision(base, now, charging = false, idle = false, hasKey = true).run)
        assertEquals("ok", LearningRoomScheduler.decision(base, now, charging = false, idle = false, hasKey = true).reason)
        assertTrue(LearningRoomScheduler.decision(base, now, charging = false, idle = true, hasKey = true).run)
        assertTrue(LearningRoomScheduler.decision(base, now, charging = true, idle = false, hasKey = true).run)
        assertTrue(LearningRoomScheduler.decision(base, now, charging = true, idle = true, hasKey = true).run)

        // 5-minute minimum interval (success path).
        val recent = base.copy(lastAttemptAtMs = now - 4 * 60_000L - 59_000L)
        val tooSoon = LearningRoomScheduler.decision(recent, now, charging = false, idle = false, hasKey = true)
        assertFalse(tooSoon.run)
        assertEquals("too-soon", tooSoon.reason)
        assertEquals(1_000L, tooSoon.waitMs)
        assertTrue(LearningRoomScheduler.decision(recent.copy(lastAttemptAtMs = now - 5 * 60_000L), now, false, false, true).run)
        assertTrue(LearningRoomScheduler.decision(recent.copy(lastAttemptAtMs = now - 10 * 60_000L), now, false, false, true).run)

        // Exponential backoff after failures stays 15 m → 30 m → 1 h → 2 h → 4 h (cap).
        assertEquals(5 * 60_000L, LearningRoomScheduler.requiredGapMs(0))
        assertEquals(15 * 60_000L, LearningRoomScheduler.requiredGapMs(1))
        assertEquals(30 * 60_000L, LearningRoomScheduler.requiredGapMs(2))
        assertEquals(60 * 60_000L, LearningRoomScheduler.requiredGapMs(3))
        assertEquals(120 * 60_000L, LearningRoomScheduler.requiredGapMs(4))
        assertEquals(240 * 60_000L, LearningRoomScheduler.requiredGapMs(5))
        assertEquals(240 * 60_000L, LearningRoomScheduler.requiredGapMs(9))

        val failed = base.copy(lastAttemptAtMs = now - 20 * 60_000L, consecutiveFailures = 2)
        val backoff = LearningRoomScheduler.decision(failed, now, charging = false, idle = false, hasKey = true)
        assertFalse(backoff.run)
        assertEquals("backoff", backoff.reason)
        assertEquals(10 * 60_000L, backoff.waitMs)
        val afterBackoff = LearningRoomScheduler.decision(failed.copy(lastAttemptAtMs = now - 30 * 60_000L), now, false, false, true)
        assertTrue(afterBackoff.run)
        assertEquals("backoff-ok", afterBackoff.reason)
        // Even a long time later the idle/charging state is irrelevant.
        assertTrue(LearningRoomScheduler.decision(failed.copy(lastAttemptAtMs = 0L), now, charging = false, idle = false, hasKey = true).run)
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
            // v0.7.5 — the pending report and its last outcome survive the round trip.
            pendingReport = "[SYNAPSE-REPORT] device=A1B2C3 v=0.7.7-teacher total=7 learned=[seed-001] skipped=[]",
            lastReportAtMs = 1_766_112_002_000L,
            lastReportError = "http 200 (bad who)",
        )
        assertTrue(st.save(state))
        assertEquals(state, st.load())
        assertFalse(File(st.tempPath).exists())
        val raw = st.readRaw()!!
        assertTrue(raw.startsWith("{\"v\":2"))
        assertTrue(raw.contains("\"lastSeenTime\":\"2026-12-19 14:07:40\""))
        assertTrue(raw.contains("\"pendingReport\":\"[SYNAPSE-REPORT]"))
        assertTrue(raw.contains("\"lastReportAtMs\":1766112002000"))
        assertTrue(raw.contains("\"lastReportError\":\"http 200 (bad who)\""))

        // A 0.7.4 file (v2 without the report fields) loads with report defaults.
        File(dir, "learning_room.json").writeText(
            "{\"v\":2,\"lastSeenTime\":\"t\",\"seenIds\":[\"a\"],\"learnedIds\":[\"a\"],\"totalLearned\":16}",
            Charsets.UTF_8,
        )
        val old = st.load()
        assertEquals("", old.pendingReport)
        assertEquals(0L, old.lastReportAtMs)
        assertEquals("", old.lastReportError)
        assertEquals(16, old.totalLearned)

        // Corrupt or missing file → fresh state, no crash.
        File(dir, "learning_room.json").writeText("{\"v\":2,\"lastSeenTime\":")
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

        // v0.7.4 — awake & not charging still runs: the idle/charging gate is gone.
        val first = manager.maybeBackgroundSync(charging = false, idle = false)
        assertNotNull(first)
        runBlocking { first?.join() }
        assertEquals(1, fetcher.urls.size)
        assertEquals(now, st.load().lastAttemptAtMs)

        // 4 minutes later → still inside the 5-minute minimum.
        now += 4 * 60_000L
        assertNull(manager.maybeBackgroundSync(charging = false, idle = false))
        assertEquals(1, fetcher.urls.size)

        // 5 minutes after the last attempt → allowed again, screen on and not charging.
        now += 1 * 60_000L
        val second = manager.maybeBackgroundSync(charging = false, idle = false)
        assertNotNull(second)
        runBlocking { second?.join() }
        assertEquals(2, fetcher.urls.size)

        // Failure 1 → the next gap is the 15-minute backoff base.
        fetcher.fn = { throw LearningRoomHttpException(500) }
        now += 5 * 60_000L
        val third = manager.maybeBackgroundSync(charging = false, idle = false)
        assertNotNull(third)
        runBlocking { third?.join() }
        assertEquals(1, st.load().consecutiveFailures)
        now += 5 * 60_000L
        assertNull(manager.maybeBackgroundSync(charging = false, idle = false))
        // Failure 2 → 30-minute backoff: 20 minutes after it is still refused.
        now += 10 * 60_000L
        val fourthFail = manager.maybeBackgroundSync(charging = false, idle = false)
        assertNotNull(fourthFail)
        runBlocking { fourthFail?.join() }
        assertEquals(2, st.load().consecutiveFailures)
        now += 20 * 60_000L
        assertNull(manager.maybeBackgroundSync(charging = false, idle = false))
        now += 10 * 60_000L
        fetcher.fn = { """{"ok":true,"messages":[]}""" }
        val fifth = manager.maybeBackgroundSync(charging = false, idle = false)
        assertNotNull(fifth)
        runBlocking { fifth?.join() }
        assertEquals(0, st.load().consecutiveFailures)
        scope.cancel()
    }

    // ------------------------------------------ ⑨ v0.7.4 exact·migration·report

    @Test
    fun exactCheckExtractsTheAnswerAfterTheLastA() {
        fun recall(label: String, serial: Int = 1, score: Int = 800_000) =
            RoomRecall(serial = serial, scorePpm = score, label = label)

        // v0.7.4 — a `Q: … A: <answer>` recalled label is compared by its answer
        // part only, after the LAST A: (case-insensitive), trimmed.
        val q = "256 나누기 16은 얼마인가? 숫자만 답하라."
        assertTrue(LearningRoomCheck.passed(TeachCheck.EXACT, "16", recall("Q: $q A: 16")))
        assertTrue(LearningRoomCheck.passed(TeachCheck.EXACT, "16", recall("Q: $q A:16")))
        assertTrue(LearningRoomCheck.passed(TeachCheck.EXACT, "16", recall("Q: $q A:   16   ")))
        assertTrue(LearningRoomCheck.passed(TeachCheck.EXACT, " 16 ", recall("Q: $q A:16")))
        assertFalse(LearningRoomCheck.passed(TeachCheck.EXACT, "16", recall("Q: $q A: 16개")))
        assertFalse(LearningRoomCheck.passed(TeachCheck.EXACT, "16", recall("Q: $q A: 17")))
        assertFalse(LearningRoomCheck.passed(TeachCheck.EXACT, "16", recall("Q: $q A: ")))

        // Case-insensitive on both sides of the A: comparison.
        assertTrue(LearningRoomCheck.passed(TeachCheck.EXACT, "Seoul", recall("Q: What is the capital? A: seoul")))
        assertTrue(LearningRoomCheck.passed(TeachCheck.EXACT, "seoul", recall("q: capital of korea? a: SEOUL")))
        assertFalse(LearningRoomCheck.passed(TeachCheck.EXACT, "Seoul", recall("Q: What is the capital? A: Busan")))

        // The LAST A: wins when the question itself contains an "A:".
        assertTrue(LearningRoomCheck.passed(TeachCheck.EXACT, "8", recall("Q: A: something? A: 8")))
        assertFalse(LearningRoomCheck.passed(TeachCheck.EXACT, "something", recall("Q: A: something? A: 8")))

        // No A: marker → the pre-0.7.4 rule is unchanged (answer itself, or the
        // taught "<question> <answer>" ends in it — 18 is not 8, 8개 is not 8).
        assertTrue(LearningRoomCheck.passed(TeachCheck.EXACT, "8", recall("8")))
        assertTrue(LearningRoomCheck.passed(TeachCheck.EXACT, "8", recall("사과 3개, 배 5개에서 과일은 총 몇 개인가? 8")))
        assertFalse(LearningRoomCheck.passed(TeachCheck.EXACT, "8", recall("총 18")))
        assertFalse(LearningRoomCheck.passed(TeachCheck.EXACT, "8", recall("8개")))

        // An unmatched recall never passes, even with a perfectly matching A: part.
        assertFalse(LearningRoomCheck.passed(TeachCheck.EXACT, "16", recall("Q: $q A: 16", serial = -1)))

        // The extraction helper, directly.
        assertEquals("16", LearningRoomCheck.answerAfterLastA("Q: x A: 16"))
        assertEquals("16", LearningRoomCheck.answerAfterLastA("Q: x a:16"))
        assertNull(LearningRoomCheck.answerAfterLastA("no marker here"))

        // End-to-end through the syncer: the old exact comparison would have
        // failed this item ("…? a:16" has no space before 16), the A: rule keeps it.
        val dir = tempDir()
        val engine = FakeEngine()
        engine.session.nextScorePpm = 800_000
        engine.session.nextLabel = "Q: $q A:16"
        val result = syncWith(
            engine, dir,
            listOf(roomMsg("2026-12-19 18:22:10", "Gilbert", teachBody("day1-004", by = "gilbert", q = q, a = "16", check = "exact"))),
            now = 50_000L,
        )
        assertTrue(result.ok)
        assertEquals(1, result.learned)
        assertEquals(0, result.skipped)
        assertEquals(listOf("day1-004"), result.learnedIds)
        assertEquals(1, engine.session.saveCalls)
        assertEquals(0, engine.session.restoreCalls)
        assertEquals(listOf("$q 16"), engine.session.labels)
    }

    @Test
    fun v1StateMigratesOnceAndRetriesRejectedItemsWithoutRelearning() {
        val dir = tempDir()
        // A 0.7.3 (v1) state: seed-001 was learned; seed-001.. + day1-004/gen-009/gen-fail
        // were seen; the cursor already moved past them.
        val v1 = """{"v":1,"lastSeenTime":"2026-12-19 18:32:40","recentHashes":["${"ab".repeat(32)}"],"seenIds":["seed-001","day1-004","gen-009","gen-fail"],"learnedIds":["seed-001"],"lastAttemptAtMs":1766136000000,"lastSuccessAtMs":1766136000000,"lastLearned":0,"lastSkipped":4,"lastError":"","consecutiveFailures":0,"totalLearned":1}"""
        val file = File(dir, "learning_room.json")
        file.writeText(v1, Charsets.UTF_8)
        val st = store(dir)

        // Loading a v1 file migrates once: seenIds -> learnedIds, cursor rewound.
        val migrated = st.load()
        assertEquals(listOf("seed-001"), migrated.seenIds)
        assertEquals(listOf("seed-001"), migrated.learnedIds)
        assertEquals("", migrated.lastSeenTime)
        assertTrue(migrated.recentHashes.isEmpty())
        assertEquals(1, migrated.totalLearned)
        assertEquals(0, migrated.consecutiveFailures)
        assertTrue(v1.contains("\"v\":1"))
        assertTrue(migrated.toString().contains("lastSeenTime="))

        // Engine whose label is the `Q: … A:<answer>` form (the 0.7.4 extraction).
        val taught = mutableListOf<String>()
        var current = ""
        val failCues = setOf("물은 몇 도에 끓는가?")
        val engine = object : LearningRoomEngine {
            val session = object : LearningRoomEngineSession {
                override fun snapshot(): ByteArray? = ByteArray(0)
                override fun restore(blob: ByteArray): Boolean = true
                override fun teach(text: String): Int {
                    taught += text
                    current = text
                    return taught.size
                }

                override fun probe(cue: String): RoomRecall {
                    val answer = current.removePrefix(cue).trim()
                    val label = if (cue in failCues) "전혀 다른 기억" else "Q: $cue A:$answer"
                    return RoomRecall(serial = 1, scorePpm = 800_000, label = label, snnPpm = 720_000, hdcPpm = 870_000)
                }

                override fun save() {}
            }

            override fun <T> withEngine(block: LearningRoomEngineSession.() -> T): T = session.block()
            override fun recordUserExplicit(topic: String, text: String) {}
            override fun markEngineMutation() {}
        }

        val messages = listOf(
            roomMsg("2026-12-19 13:56:47", "Iris", teachBody("seed-001")),
            roomMsg("2026-12-19 18:22:10", "Gilbert", teachBody("day1-004", by = "gilbert", q = "256 나누기 16은 얼마인가? 숫자만 답하라.", a = "16", check = "exact")),
            roomMsg("2026-12-19 18:32:31", "Kaya", teachBody("gen-009", by = "kaya", q = "하루는 몇 시간인가? 숫자만 답하라.", a = "24", check = "exact")),
            roomMsg("2026-12-19 18:32:35", "Kaya", teachBody("gen-fail", by = "kaya", q = "물은 몇 도에 끓는가?", a = "100", check = "contains")),
            roomMsg("2026-12-19 18:32:40", "Iris", "태그 없는 공지"),
        )

        // First 0.7.4 sync re-reads the room once: the exact items rejected in
        // 0.7.3 are re-evaluated and kept; the already-learned seed-001 is NOT
        // taught again; the one still failing stays skipped.
        val first = LearningRoomSyncer(st, engine) { 70_000L }.sync(messages, LearningRoomSchema.DEFAULT_ROOM_ID, 70_000L)
        assertTrue(first.ok)
        assertEquals(2, first.learned)
        assertEquals(listOf("day1-004", "gen-009"), first.learnedIds)
        assertEquals(listOf("day1-004@0.80(0.72/0.87)", "gen-009@0.80(0.72/0.87)"), first.learnedEntries)
        assertEquals(listOf("gen-fail@0.80:check(0.72/0.87)"), first.skippedIds)
        assertEquals(3, taught.size) // seed-001 was not re-taught
        assertTrue(taught.none { it.startsWith("비트코인 블록 간격") })
        assertEquals(3, first.skipped) // seed-001 duplicate + gen-fail + untagged
        assertEquals(3, st.load().totalLearned)
        assertEquals(listOf("seed-001", "day1-004", "gen-009", "gen-fail"), st.load().seenIds)
        assertEquals(listOf("seed-001", "day1-004", "gen-009"), st.load().learnedIds)
        assertEquals("2026-12-19 18:32:40", st.load().lastSeenTime)

        // The file is written as v2 now; loading it does not migrate again.
        val raw = file.readText(Charsets.UTF_8)
        assertTrue(raw.startsWith("{\"v\":2"))
        val reloaded = st.load()
        assertEquals(listOf("seed-001", "day1-004", "gen-009", "gen-fail"), reloaded.seenIds)
        assertEquals("2026-12-19 18:32:40", reloaded.lastSeenTime)

        // Same response again → nothing fresh, nothing re-taught, nothing retried.
        val second = LearningRoomSyncer(st, engine) { 71_000L }.sync(messages, LearningRoomSchema.DEFAULT_ROOM_ID, 71_000L)
        assertEquals(0, second.learned)
        assertEquals(3, taught.size)
        assertTrue(second.learnedIds.isEmpty() && second.skippedIds.isEmpty())

        // A later repost of the failed id is not retried a second time.
        val third = LearningRoomSyncer(st, engine) { 72_000L }.sync(
            messages + roomMsg("2026-12-19 18:40:00", "Kaya", teachBody("gen-fail", by = "kaya", q = "물은 몇 도에 끓는가?", a = "100", check = "contains")),
            LearningRoomSchema.DEFAULT_ROOM_ID,
            72_000L,
        )
        assertEquals(0, third.learned)
        assertEquals(3, taught.size)
        assertTrue(third.skippedIds.isEmpty())

        // A v2 file never has its seenIds reset, even for ids that were not learned.
        val v2 = """{"v":2,"lastSeenTime":"2026-12-19 18:50:00","recentHashes":[],"seenIds":["x","y"],"learnedIds":["x"],"lastAttemptAtMs":0,"lastSuccessAtMs":0,"lastLearned":0,"lastSkipped":0,"lastError":"","consecutiveFailures":0,"totalLearned":1}"""
        val dir2 = tempDir()
        File(dir2, "learning_room.json").writeText(v2, Charsets.UTF_8)
        val v2State = store(dir2).load()
        assertEquals(listOf("x", "y"), v2State.seenIds)
        assertEquals("2026-12-19 18:50:00", v2State.lastSeenTime)
        // And an unversioned (v=0) file is treated as v1 and migrated.
        val dir3 = tempDir()
        File(dir3, "learning_room.json").writeText("{\"lastSeenTime\":\"t\",\"seenIds\":[\"a\",\"b\"],\"learnedIds\":[\"a\"]}", Charsets.UTF_8)
        val legacy = store(dir3).load()
        assertEquals(listOf("a"), legacy.seenIds)
        assertEquals("", legacy.lastSeenTime)
    }

    @Test
    fun syncerReportsOnlyNewlyLearnedAndRejectedIds() {
        val dir = tempDir()
        val engine = FakeEngine()

        // Sync 1: id-1 is kept.
        val r1 = syncWith(
            engine, dir,
            listOf(roomMsg("2026-12-19 18:22:10", "Iris", teachBody("id-1"))),
            now = 100L,
        )
        assertEquals(listOf("id-1"), r1.learnedIds)
        assertEquals(listOf("id-1@0.80(0.75/0.88)"), r1.learnedEntries)
        assertTrue(r1.skippedIds.isEmpty())

        // Sync 2: id-2 fails the check, and id-1 is reposted under a new time.
        // The duplicate is NOT a skipped id — it was not re-evaluated.
        engine.session.nextScorePpm = 800_000
        engine.session.nextLabel = "전혀 다른 기억"
        val r2 = syncWith(
            engine, dir,
            listOf(
                roomMsg("2026-12-19 18:22:10", "Iris", teachBody("id-1")),
                roomMsg("2026-12-19 18:22:20", "Iris", teachBody("id-2", q = "다른 질문?", a = "답", check = "exact")),
                roomMsg("2026-12-19 18:22:30", "Kaya", teachBody("id-1", q = "다시 올린 질문?")),
            ),
            now = 200L,
        )
        assertEquals(0, r2.learned)
        assertTrue(r2.learnedIds.isEmpty())
        assertTrue(r2.learnedEntries.isEmpty())
        assertEquals(listOf("id-2@0.80:check(0.75/0.88)"), r2.skippedIds)
        assertEquals(2, r2.skipped) // the id-1 duplicate + the failed id-2

        // Sync 3: an untagged post has no id → no report ids at all.
        val r3 = syncWith(
            engine, dir,
            listOf(
                roomMsg("2026-12-19 18:22:10", "Iris", teachBody("id-1")),
                roomMsg("2026-12-19 18:22:20", "Iris", teachBody("id-2", q = "다른 질문?", a = "답", check = "exact")),
                roomMsg("2026-12-19 18:22:30", "Kaya", teachBody("id-1", q = "다시 올린 질문?")),
                roomMsg("2026-12-19 18:23:00", "Kaya", "그냥 잡담"),
            ),
            now = 200L,
        )
        assertTrue(r3.learnedIds.isEmpty() && r3.skippedIds.isEmpty())
        assertEquals(1, r3.skipped)
    }

    // ---------------------------- ⑪ v0.7.6 skipped diagnostics: id@0.xx:reason

    @Test
    fun skippedIdsCarryConfidenceAndRejectionReasonPerItem() {
        val dir = tempDir()
        val engine = FakeEngine()

        // The format helper: ppm as 0.xx (Locale.US, two decimals) + reason +
        // the v0.7.7 SNN/HDC components: `<id>@<conf>:<reason>(<snn>/<hdc>)`.
        assertEquals(
            "sup20261220-001@0.61:gate(0.00/0.00)",
            LearningRoomSkip.format("sup20261220-001", 610_000, LearningRoomSkip.REASON_GATE),
        )
        assertEquals(
            "g20261220-003@0.72:check(0.00/0.00)",
            LearningRoomSkip.format("g20261220-003", 720_000, LearningRoomSkip.REASON_CHECK),
        )
        assertEquals("id@0.00:teach(0.00/0.00)", LearningRoomSkip.format("id", 0, LearningRoomSkip.REASON_TEACH))
        assertEquals("id@0.40:both(0.00/0.00)", LearningRoomSkip.format("id", 400_000, LearningRoomSkip.REASON_BOTH))
        // v0.7.7 — the brief's exact shapes, with components.
        assertEquals(
            "sup20261220-001@0.48:gate(0.00/0.87)",
            LearningRoomSkip.format("sup20261220-001", 480_000, LearningRoomSkip.REASON_GATE, 0, 870_000),
        )
        assertEquals(
            "g20261220-003@0.82(0.75/0.88)",
            LearningRoomEntry.learned("g20261220-003", 820_000, 750_000, 880_000),
        )
        assertEquals("id", LearningRoomIds.plain("id@0.82(0.75/0.88)"))
        assertEquals("id", LearningRoomIds.plain("id@0.48:gate(0.00/0.87)"))
        assertEquals("id", LearningRoomIds.plain("id"))

        // 1) gate: confidence 0.62 is below the 0.65 gate while the check itself
        // passes (the recalled fact holds "10분") → gate, measured 0.62.
        engine.session.nextScorePpm = 620_000
        engine.session.nextLabel = null // the taught fact itself → contains "10분" passes
        val gate = syncWith(
            engine, dir,
            listOf(roomMsg("2026-12-20 09:00:00", "Iris", teachBody("s-gate"))),
            now = 1_000L,
        )
        assertEquals(0, gate.learned)
        assertEquals(1, gate.skipped)
        assertEquals(listOf("s-gate@0.62:gate(0.75/0.88)"), gate.skippedIds)
        assertEquals("the rejected item was rolled back", 1, engine.session.restoreCalls)

        // 2) check: confidence 0.80 clears the gate but the exact answer is wrong → check.
        engine.session.nextScorePpm = 800_000
        engine.session.nextLabel = "Q: 다른 질문? A: 다른 답"
        val check = syncWith(
            engine, dir,
            listOf(roomMsg("2026-12-20 09:00:01", "Kaya", teachBody("s-check", q = "질문?", a = "정답", check = "exact"))),
            now = 2_000L,
        )
        assertEquals(0, check.learned)
        assertEquals(listOf("s-check@0.80:check(0.75/0.88)"), check.skippedIds)

        // 3) both: confidence 0.40 is below the gate AND the exact check fails → both.
        engine.session.nextScorePpm = 400_000
        engine.session.nextLabel = "전혀 다른 기억"
        val both = syncWith(
            engine, dir,
            listOf(roomMsg("2026-12-20 09:00:02", "Gilbert", teachBody("s-both", q = "질문 둘?", a = "정답 둘", check = "exact"))),
            now = 3_000L,
        )
        assertEquals(0, both.learned)
        assertEquals(listOf("s-both@0.40:both(0.75/0.88)"), both.skippedIds)

        // 4) teach: the engine refuses the teach (serial <= 0) → teach, 0.00, no probe.
        val probesBefore = engine.session.probeCalls
        engine.session.learningOff = true
        val teach = syncWith(
            engine, dir,
            listOf(roomMsg("2026-12-20 09:00:03", "Stein", teachBody("s-teach", by = "stein"))),
            now = 4_000L,
        )
        assertEquals(0, teach.learned)
        assertEquals(listOf("s-teach@0.00:teach(0.00/0.00)"), teach.skippedIds)
        assertEquals("no recall probe after a refused teach", probesBefore, engine.session.probeCalls)

        // The owner's item refused by the engine gets the same `teach` 0.00 entry.
        val ownerTeach = syncWith(
            engine, dir,
            listOf(roomMsg("2026-12-20 09:00:04", "전병헌", teachBody("s-owner", by = "전병헌"))),
            now = 4_500L,
        )
        assertEquals(0, ownerTeach.learned)
        assertEquals(listOf("s-owner@0.00:teach(0.00/0.00)"), ownerTeach.skippedIds)
        engine.session.learningOff = false

        // The ledger keeps the PLAIN item.id — never the `@0.xx:reason` diagnostic.
        val state = store(dir).load()
        assertEquals(listOf("s-gate", "s-check", "s-both", "s-teach", "s-owner"), state.seenIds)
        assertTrue(state.learnedIds.isEmpty())
        assertTrue(state.seenIds.none { it.contains("@") || it.contains(":") })
        // Still v2 — no version bump, no cursor rewind / migration.
        assertTrue(File(dir, "learning_room.json").readText(Charsets.UTF_8).startsWith("{\"v\":2"))

        // 5) One pass with a kept item and a rejected item: learnedIds stays a
        // plain id, skippedIds carries the diagnostic, and neither suffix leaks
        // into seenIds / learnedIds.
        engine.session.nextScorePpm = 800_000
        engine.session.nextLabel = "질문 셋? 답 셋"
        val mixed = syncWith(
            engine, dir,
            listOf(
                roomMsg("2026-12-20 09:00:05", "Iris", teachBody("s-ok", q = "질문 셋?", a = "답 셋")),
                roomMsg("2026-12-20 09:00:06", "Kaya", teachBody("s-low", q = "질문 넷?", a = "답 넷", check = "exact")),
            ),
            now = 5_000L,
        )
        assertEquals(1, mixed.learned)
        assertEquals(listOf("s-ok"), mixed.learnedIds)
        assertEquals(listOf("s-ok@0.80(0.75/0.88)"), mixed.learnedEntries)
        assertEquals(listOf("s-low@0.80:check(0.75/0.88)"), mixed.skippedIds)
        val mixedState = store(dir).load()
        assertEquals(listOf("s-ok"), mixedState.learnedIds)
        assertEquals(
            listOf("s-gate", "s-check", "s-both", "s-teach", "s-owner", "s-ok", "s-low"),
            mixedState.seenIds,
        )

        // 6) pendingReport keeps the formatted skipped=[…] string verbatim, on
        // disk and in the POST attempt, when the report cannot land yet.
        val dir2 = tempDir()
        val kv = MapKV()
        kv.putString(LearningRoomConfigKeys.KEY_SERVER, "ct-TEST-ONLY-076")
        val st2 = store(dir2)
        val eng2 = FakeEngine()
        eng2.session.nextScorePpm = 610_000
        eng2.session.nextLabel = null
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val posted = mutableListOf<String>()
        val poster = object : LearningRoomPoster {
            override fun post(url: String, json: String): String {
                posted += (RoomJson.parse(json) as Map<*, *>)["body"] as String
                throw LearningRoomHttpException(200, "bad who")
            }
        }
        val manager = LearningRoomManager(
            kv = kv, store = st2,
            syncer = LearningRoomSyncer(st2, eng2),
            fetcher = ScriptedFetcher {
                roomJson(roomMsg("2026-12-20 09:10:00", "Iris", teachBody("sup20261220-001")))
            },
            scope = scope, clock = { 10_000L },
            poster = poster,
            deviceShortId = { "A1B2C3" },
        )
        runBlocking { manager.syncNow()?.join() }
        val expected =
            "[SYNAPSE-REPORT] device=A1B2C3 v=0.7.7-teacher total=0 learned=[] skipped=[sup20261220-001@0.61:gate(0.75/0.88)]"
        assertEquals(listOf(expected), posted)
        assertEquals(expected, st2.load().pendingReport)
        assertEquals(expected, LearningRoomStore(File(dir2, "learning_room.json")).load().pendingReport)
        assertTrue(LearningRoomBoard.state.value.hasPendingReport)
        assertTrue(st2.load().seenIds == listOf("sup20261220-001"))
        scope.cancel()
    }

    // ------------------- ⑫ v0.7.7 logging (score·snn·hdc) + no fallback inversion

    @Test
    fun learnedAndSkippedEntriesCarryScoreSnnHdcComponents() {
        val dir = tempDir()
        val engine = FakeEngine()
        engine.session.nextScorePpm = 820_000
        engine.session.nextSnnPpm = 750_000
        engine.session.nextHdcPpm = 880_000
        engine.session.nextLabel = null
        val kept = syncWith(
            engine, dir,
            listOf(roomMsg("2026-12-21 09:00:00", "Iris", teachBody("comp-ok"))),
            now = 1_000L,
        )
        assertEquals(1, kept.learned)
        assertEquals(listOf("comp-ok"), kept.learnedIds)                 // plain ledger id
        assertEquals(listOf("comp-ok@0.82(0.75/0.88)"), kept.learnedEntries)
        val state = store(dir).load()
        assertEquals(listOf("comp-ok"), state.learnedIds)                // plain on disk
        assertTrue(state.seenIds == listOf("comp-ok"))

        // A rejected item carries its reason AND its components: conf:reason(snn/hdc).
        engine.session.nextScorePpm = 480_000
        engine.session.nextSnnPpm = 0
        engine.session.nextHdcPpm = 500_000
        engine.session.nextSerial = 1
        engine.session.nextLabel = null
        val low = syncWith(
            engine, dir,
            listOf(roomMsg("2026-12-21 09:00:01", "Kaya", teachBody("comp-low"))),
            now = 2_000L,
        )
        assertEquals(0, low.learned)
        assertEquals(listOf("comp-low@0.50:gate(0.00/0.50)"), low.skippedIds)
        assertTrue(store(dir).load().seenIds == listOf("comp-ok", "comp-low"))
    }

    @Test
    fun snnZeroUsesHdcInsteadOf055HdcAndNeverInverts() {
        // Direct confidence rule: with snnPpm == 0 the confidence is the HDC
        // value (max of the recall score and the probe's hdcPpm), not 0.55*hdc.
        val weak = RoomRecall(serial = 1, scorePpm = 440_000, label = "x", snnPpm = 0, hdcPpm = 440_000)
        val strong = RoomRecall(
            serial = 1, scorePpm = 480_000, label = "x", hdcTier = 2, hdcMaxPpm = 870_000,
            snnPpm = 0, hdcPpm = 870_000,
        )
        val hdcOnly = RoomRecall(
            serial = -1, scorePpm = 0, label = "x", hdcTier = 2, hdcMaxPpm = 870_000,
            snnPpm = 0, hdcPpm = 870_000,
        )
        assertEquals(440_000, weak.confidencePpm)
        assertEquals(870_000, strong.confidencePpm)
        assertEquals(870_000, hdcOnly.confidencePpm)
        // The old failure: 0.55*0.87 = 0.48 skipped the 0.65 gate while a
        // 0.39 HDC item fell through to the HDC fallback and passed (~0.87).
        assertTrue(strong.confidencePpm >= weak.confidencePpm)
        assertTrue(strong.confidencePpm >= LearningRoomSchema.CONFIDENCE_GATE_PPM)
        // A real SNN score still uses the weighted recall score unchanged.
        val snnDriven = RoomRecall(serial = 1, scorePpm = 820_000, label = "x", snnPpm = 750_000, hdcPpm = 880_000)
        assertEquals(820_000, snnDriven.confidencePpm)

        // End-to-end: the probe reports snn=0, strong HDC 0.87 (score 0.48) —
        // the item is kept at 0.87 with (0.00/0.87), not gate-skipped at 0.48.
        val dir = tempDir()
        val engine = FakeEngine()
        engine.session.nextScorePpm = 480_000
        engine.session.nextSnnPpm = 0
        engine.session.nextHdcPpm = 870_000
        engine.session.nextHdcTier = 2
        engine.session.nextHdcMaxPpm = 870_000
        engine.session.nextLabel = null
        val kept = syncWith(
            engine, dir,
            listOf(roomMsg("2026-12-21 09:10:00", "Iris", teachBody("fb-strong"))),
            now = 3_000L,
        )
        assertEquals(1, kept.learned)
        assertEquals(0, engine.session.restoreCalls)
        assertEquals(listOf("fb-strong@0.87(0.00/0.87)"), kept.learnedEntries)

        // And a snn=0 item whose HDC is also weak stays below the gate with its
        // real numbers: weak (0.40) is never scored above strong (0.87).
        engine.session.nextScorePpm = 400_000
        engine.session.nextHdcTier = 0
        engine.session.nextHdcMaxPpm = 0
        engine.session.nextHdcPpm = 400_000
        val low = syncWith(
            engine, dir,
            listOf(roomMsg("2026-12-21 09:10:01", "Kaya", teachBody("fb-weak", by = "kaya"))),
            now = 4_000L,
        )
        assertEquals(0, low.learned)
        assertEquals(1, engine.session.restoreCalls)
        assertEquals(listOf("fb-weak@0.40:gate(0.00/0.40)"), low.skippedIds)
    }

    @Test
    fun ledgerStripsAtSuffixAndFormattedReportEchoesAreDropped() {
        // Defensive parse: a formatted entry that ever reaches seenIds/learnedIds
        // is stripped back to the plain id so dedup still works.
        val dir = tempDir()
        val raw = "{\"v\":2,\"lastSeenTime\":\"2026-12-21 09:00:00\",\"recentHashes\":[]," +
            "\"seenIds\":[\"a@0.82(0.75/0.88)\",\"b\"]," +
            "\"learnedIds\":[\"a@0.82(0.75/0.88)\"],\"totalLearned\":1}"
        File(dir, "learning_room.json").writeText(raw, Charsets.UTF_8)
        val st = store(dir).load()
        assertEquals(listOf("a", "b"), st.seenIds)
        assertEquals(listOf("a"), st.learnedIds)
        assertTrue(st.seenIds.none { it.contains("@") })

        // The v0.7.7 report body (with @conf(snn/hdc) entries) is still DROP_ECHO
        // for every speaker — never re-learned.
        val body = "[SYNAPSE-REPORT] device=A1B2C3 v=0.7.7-teacher total=2 " +
            "learned=[a@0.82(0.75/0.88)] skipped=[b@0.48:gate(0.00/0.87)]"
        assertEquals(RoomDisposition.DROP_ECHO, LearningRoomFilter.classify(roomMsg("t", "Stein", body)))
        assertEquals(RoomDisposition.DROP_ECHO, LearningRoomFilter.classify(roomMsg("t", "전병헌", body)))
    }

    @Test
    fun synapseReportFormatPayloadAndFilterDropArePinned() {
        val body = LearningRoomReport.body(
            "A1B2C3", "0.7.7-teacher", 7,
            listOf("id1@0.82(0.75/0.88)", "id2@0.75(0.72/0.78)"),
            listOf("id3@0.48:gate(0.00/0.87)", "id4@0.61:gate(0.55/0.66)"),
        )
        assertEquals(
            "[SYNAPSE-REPORT] device=A1B2C3 v=0.7.7-teacher total=7 learned=[id1@0.82(0.75/0.88),id2@0.75(0.72/0.78)] skipped=[id3@0.48:gate(0.00/0.87),id4@0.61:gate(0.55/0.66)]",
            body,
        )
        assertEquals(
            "[SYNAPSE-REPORT] device=A1B2C3 v=0.7.7-teacher total=0 learned=[] skipped=[]",
            LearningRoomReport.body("A1B2C3", "0.7.7-teacher", 0, emptyList(), emptyList()),
        )
        // v0.7.5 — the report is posted as Stein (Apps Script says `bad who` for Synapse).
        assertEquals("Stein", LearningRoomSchema.REPORT_WHO)
        assertEquals("Stein", LearningRoomReport.WHO)
        assertTrue(LearningRoomReport.WHO in LearningRoomSchema.TEAM)
        assertEquals("0.7.7-teacher", com.corejbh.synapse.BuildConfig.VERSION_NAME)

        // The POST JSON Apps Script expects: key, who=Stein, the room's speech
        // kind, and the report body.
        val json = LearningRoomReport.payload("ct-TEST-KEY", "rmxtxmsjt34", body)
        val root = RoomJson.parse(json) as Map<*, *>
        assertEquals("ct-TEST-KEY", root["key"])
        assertEquals("Stein", root["who"])
        assertEquals("GRP·rmxtxmsjt34·발언", root["kind"])
        assertEquals(body, root["body"])
        assertEquals("GRP·otheroom99·발언", (RoomJson.parse(LearningRoomReport.payload("k", "otheroom99", body)) as Map<*, *>)["kind"])

        // The filter drops the report by its [SYNAPSE-REPORT] marker BEFORE the
        // speaker whitelist — even though Stein IS a whitelisted speaker now, a
        // report body from Stein is DROP_ECHO (never TEAM, never re-learned).
        val report = roomMsg("2026-12-19 18:40:00", "Stein", body)
        assertEquals(RoomDisposition.DROP_ECHO, LearningRoomFilter.classify(report))
        assertEquals(RoomDisposition.DROP_ECHO, LearningRoomFilter.classify(report.copy(who = "Synapse")))
        assertEquals(RoomDisposition.DROP_ECHO, LearningRoomFilter.classify(report.copy(who = "Iris")))
        assertEquals(RoomDisposition.DROP_ECHO, LearningRoomFilter.classify(report.copy(who = "전병헌")))
        assertEquals(RoomDisposition.DROP_ECHO, LearningRoomFilter.classify(roomMsg("t", "Stein", body + " " + teachBody("x"))))
        // The marker is what blocks it: the same Stein WITHOUT the marker is a
        // normal TEAM speaker, and a [SYN-TEACH] item from Stein is TEAM_TEACH.
        assertEquals(RoomDisposition.TEAM, LearningRoomFilter.classify(roomMsg("t", "Stein", "그냥 잡담")))
        assertEquals(RoomDisposition.TEAM, LearningRoomFilter.classify(roomMsg("t", "Stein", teachBody("x", by = "stein"))))
        // A report body is never a teach item, and an unknown speaker is dropped.
        assertTrue(LearningRoomProtocol.parse(body) is TeachParse.Untagged)
        assertEquals(RoomDisposition.DROP_SPEAKER, LearningRoomFilter.classify(roomMsg("t", "Synapse", teachBody("x"))))
    }

    private class RecordingPoster(var fail: Boolean = false) : LearningRoomPoster {
        val posts = mutableListOf<Pair<String, String>>()
        var attempts = 0

        override fun post(url: String, json: String): String {
            attempts++
            if (fail) throw RuntimeException("post failed")
            posts += url to json
            return "{\"ok\":true}"
        }
    }

    private fun roomJson(vararg msgs: LearningRoomMessage): String = buildString {
        append("{\"ok\":true,\"messages\":[")
        msgs.forEachIndexed { i, m ->
            if (i > 0) append(',')
            append("{\"time\":").append(RoomJson.quote(m.time))
            append(",\"who\":").append(RoomJson.quote(m.who))
            append(",\"kind\":").append(RoomJson.quote(m.kind))
            append(",\"body\":").append(RoomJson.quote(m.body))
            append('}')
        }
        append("]}")
    }

    @Test
    fun managerPostsSynapseReportAfterNewItemsAndPostFailureNeverFailsSync() {
        val dir = tempDir()
        val kv = MapKV()
        val key = "ct-TEST-ONLY-074"
        kv.putString(LearningRoomConfigKeys.KEY_SERVER, key)
        val st = store(dir)
        val engine = FakeEngine()
        val poster = RecordingPoster()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        var now = 1_000L

        val m1 = roomMsg(
            "2026-12-19 18:22:10", "Gilbert",
            teachBody("day1-004", by = "gilbert", q = "256 나누기 16은 얼마인가? 숫자만 답하라.", a = "16", check = "exact"),
        )
        val fetcher = ScriptedFetcher { roomJson(m1) }
        val manager = LearningRoomManager(
            kv = kv, store = st,
            syncer = LearningRoomSyncer(st, engine),
            fetcher = fetcher, scope = scope, clock = { now },
            poster = poster,
            deviceShortId = { "A1B2C3" },
        )

        // 1) An exact item passes through the A: extraction → report learned=[day1-004].
        engine.session.nextScorePpm = 800_000
        engine.session.nextLabel = "Q: 256 나누기 16은 얼마인가? 숫자만 답하라. A:16"
        runBlocking { manager.syncNow()?.join() }
        assertEquals(1, st.load().totalLearned)
        assertEquals("", st.load().lastError)
        assertEquals(1, poster.posts.size)
        val (url1, json1) = poster.posts[0]
        assertEquals(LearningRoomSchema.ENDPOINT, url1)
        val root1 = RoomJson.parse(json1) as Map<*, *>
        assertEquals(key, root1["key"])
        assertEquals("Stein", root1["who"])
        assertEquals("GRP·rmxtxmsjt34·발언", root1["kind"])
        assertEquals(
            "[SYNAPSE-REPORT] device=A1B2C3 v=0.7.7-teacher total=1 learned=[day1-004@0.80(0.75/0.88)] skipped=[]",
            root1["body"],
        )
        // v0.7.5 — the accepted report is cleared and stamped; nothing left pending.
        assertEquals("", st.load().pendingReport)
        assertEquals(now, st.load().lastReportAtMs)
        assertEquals("", st.load().lastReportError)
        // The key never lands in the state file or the UI state.
        assertFalse(File(dir, "learning_room.json").readText(Charsets.UTF_8).contains(key))
        assertFalse(LearningRoomBoard.state.value.toString().contains(key))

        // 2) A team item below the gate → report skipped=[gen-fail], learned=[].
        now += 60_000L
        val m2 = roomMsg("2026-12-19 18:23:00", "Kaya", teachBody("gen-fail", by = "kaya", q = "물은 몇 도에 끓는가?", a = "100", check = "contains"))
        fetcher.fn = { roomJson(m1, m2) }
        engine.session.nextLabel = "전혀 다른 기억"
        runBlocking { manager.syncNow()?.join() }
        assertEquals(2, poster.posts.size)
        val body2 = (RoomJson.parse(poster.posts[1].second) as Map<*, *>)["body"]
        assertEquals("[SYNAPSE-REPORT] device=A1B2C3 v=0.7.7-teacher total=1 learned=[] skipped=[gen-fail@0.80:check(0.75/0.88)]", body2)
        assertEquals(1, st.load().totalLearned)
        assertEquals(now, st.load().lastReportAtMs)

        // 3) The POST fails → the sync itself still succeeds (no backoff, no
        // lastError), but the report stays PENDING with the sanitized error.
        now += 60_000L
        val m3 = roomMsg("2026-12-19 18:23:30", "Kaya", teachBody("gen-ok", by = "kaya", q = "하루는 몇 시간인가? 숫자만 답하라.", a = "24", check = "contains"))
        fetcher.fn = { roomJson(m1, m2, m3) }
        engine.session.nextLabel = null
        poster.fail = true
        runBlocking { manager.syncNow()?.join() }
        assertEquals(3, poster.attempts)
        assertEquals(2, st.load().totalLearned)
        assertEquals("", st.load().lastError)
        assertEquals(0, st.load().consecutiveFailures)
        assertEquals("2026-12-19 18:23:30", st.load().lastSeenTime)
        assertEquals("", LearningRoomBoard.state.value.lastError)
        val pendingAfterFail = st.load().pendingReport
        assertEquals(
            "[SYNAPSE-REPORT] device=A1B2C3 v=0.7.7-teacher total=2 learned=[gen-ok@0.80(0.75/0.88)] skipped=[]",
            pendingAfterFail,
        )
        assertEquals("io: RuntimeException", st.load().lastReportError)
        assertEquals(now - 60_000L, st.load().lastReportAtMs) // the last ACCEPTED report
        assertTrue(LearningRoomBoard.state.value.hasPendingReport)
        assertEquals("io: RuntimeException", LearningRoomBoard.state.value.lastReportError)
        poster.fail = false

        // 4) No new items, but the pending report is retried and now accepted →
        // posted once, then cleared (lastReportAtMs moves, the error goes away).
        now += 60_000L
        runBlocking { manager.syncNow()?.join() }
        assertEquals(4, poster.attempts)
        assertEquals(3, poster.posts.size)
        assertEquals(pendingAfterFail, (RoomJson.parse(poster.posts[2].second) as Map<*, *>)["body"])
        assertEquals("", st.load().pendingReport)
        assertEquals(now, st.load().lastReportAtMs)
        assertEquals("", st.load().lastReportError)
        assertFalse(LearningRoomBoard.state.value.hasPendingReport)
        assertEquals("", LearningRoomBoard.state.value.lastReportError)
        assertEquals(now, LearningRoomBoard.state.value.lastReportAtMs)

        // 5) Nothing pending and no new items → no further POST (no duplicate).
        now += 60_000L
        runBlocking { manager.syncNow()?.join() }
        assertEquals(4, poster.attempts)

        // 6) The room's own [SYNAPSE-REPORT] post (who Stein) comes back in the
        // next GET: the filter drops it (DROP_ECHO before the speaker whitelist),
        // it adds no ids, so it can never trigger another report.
        now += 60_000L
        val reportMsg = roomMsg(
            "2026-12-19 18:24:00", "Stein",
            "[SYNAPSE-REPORT] device=A1B2C3 v=0.7.7-teacher total=2 learned=[gen-ok@0.80(0.75/0.88)] skipped=[]",
        )
        fetcher.fn = { roomJson(m1, m2, m3, reportMsg) }
        runBlocking { manager.syncNow()?.join() }
        assertEquals(4, poster.attempts)
        assertEquals(2, st.load().totalLearned)
        assertEquals(1, st.load().lastSkipped) // the report message, dropped
        assertEquals("", st.load().lastError)
        assertEquals(0, st.load().consecutiveFailures)
        assertEquals("2026-12-19 18:24:00", st.load().lastSeenTime)
        scope.cancel()
    }

    // ------------------------------------------------- v0.7.5 report fixes

    @Test
    fun postResponseOkFalseIsADetectedFailureWithSanitizedError() {
        // Apps Script says `bad who` / `bad key` as HTTP 200 {"ok":false,"error":…}.
        assertEquals(
            LearningRoomPostParse.Rejected("bad who"),
            LearningRoomReport.parsePostResponse("{\"ok\":false,\"error\":\"bad who\"}"),
        )
        assertEquals(
            LearningRoomPostParse.Rejected("bad who"),
            LearningRoomReport.parsePostResponse("  \uFEFF{\"ok\":false,\"error\":\"bad who\"}\n"),
        )
        // No error text → still rejected, named `error`.
        assertEquals(
            LearningRoomPostParse.Rejected("error"),
            LearningRoomReport.parsePostResponse("{\"ok\":false}"),
        )
        // The key / URL / token inside the server's error never survives.
        val key = "ct-" + "SECRET".repeat(4) + "0000"
        val rejected = LearningRoomReport.parsePostResponse(
            "{\"ok\":false,\"error\":\"bad $key at https://script.google.com/macros/s/AKfy/exec\"}",
        )
        assertTrue(rejected is LearningRoomPostParse.Rejected)
        val err = (rejected as LearningRoomPostParse.Rejected).error
        assertFalse(err.contains(key))
        assertFalse(err.contains("https://"))
        assertFalse(err.contains("script.google.com"))
        assertTrue(err.length <= LearningRoomResponse.SERVER_ERROR_MAX_CHARS)
        assertTrue(err.contains("bad"))

        // Normal 2xx/3xx bodies stay accepted: 302 without a body, an HTML
        // hand-off page, ok:true, JSON without `ok`, and non-JSON text.
        assertEquals(LearningRoomPostParse.Accepted, LearningRoomReport.parsePostResponse(""))
        assertEquals(LearningRoomPostParse.Accepted, LearningRoomReport.parsePostResponse("  \n\t "))
        assertEquals(LearningRoomPostParse.Accepted, LearningRoomReport.parsePostResponse("<html><body>Moved</body></html>"))
        assertEquals(LearningRoomPostParse.Accepted, LearningRoomReport.parsePostResponse("{\"ok\":true}"))
        assertEquals(LearningRoomPostParse.Accepted, LearningRoomReport.parsePostResponse("{\"result\":\"ok\"}"))
        assertEquals(LearningRoomPostParse.Accepted, LearningRoomReport.parsePostResponse("OK"))

        // A rejected body becomes a LearningRoomHttpException(200, sanitized) when
        // thrown by HttpLearningRoomPoster, and the manager records it as the
        // report error, never as a sync failure.
        val posterSrc = File("src/main/java/com/corejbh/synapse/core/LearningRoomManager.kt").readText()
        assertTrue(posterSrc.contains("LearningRoomReport.parsePostResponse(body)"))
        assertTrue(posterSrc.contains("throw LearningRoomHttpException(status, parsed.error)"))
        val ex = LearningRoomHttpException(200, "bad who")
        assertEquals("http 200 (bad who)", ex.message)
    }

    /** A one-socket-at-a-time loopback HTTP server (java.net only — unit tests see android.jar). */
    private class TinyHttpServer(
        @Volatile var status: Int,
        @Volatile var body: String,
    ) : AutoCloseable {
        private val socket = java.net.ServerSocket(0, 4, java.net.InetAddress.getByName("127.0.0.1"))
        val port: Int get() = socket.localPort
        private val thread = Thread {
            while (!socket.isClosed) {
                try {
                    socket.accept().use { c ->
                        val input = c.getInputStream().buffered()
                        val header = StringBuilder()
                        while (!header.endsWith("\r\n\r\n")) {
                            val b = input.read()
                            if (b < 0) break
                            header.append(b.toChar())
                        }
                        val length = Regex("(?i)content-length:\\s*(\\d+)")
                            .find(header.toString())?.groupValues?.get(1)?.toIntOrNull() ?: 0
                        var read = 0
                        val buf = ByteArray(4096)
                        while (read < length) {
                            val n = input.read(buf, 0, minOf(buf.size, length - read))
                            if (n < 0) break
                            read += n
                        }
                        val bytes = body.toByteArray(Charsets.UTF_8)
                        val reason = if (status == 200) "OK" else "Found"
                        val head = "HTTP/1.1 $status $reason\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                        val out = c.getOutputStream()
                        out.write(head.toByteArray(Charsets.US_ASCII))
                        out.write(bytes)
                        out.flush()
                    }
                } catch (_: Throwable) {
                    if (socket.isClosed) return@Thread
                }
            }
        }.apply { isDaemon = true; start() }

        override fun close() {
            runCatching { socket.close() }
        }
    }

    @Test
    fun httpLearningRoomPosterTreatsAnOkFalseBodyAsFailureAndEmptyOrHtmlAsSuccess() {
        // A loopback HTTP server so the real HttpLearningRoomPoster runs: HTTP 200
        // with {"ok":false,"error":"bad who"} must throw, a 302 with no body and
        // an HTML page must be accepted.
        val server = TinyHttpServer(
            status = 200,
            body = "{\"ok\":false,\"error\":\"bad who\"}",
        )
        try {
            val url = "http://127.0.0.1:" + server.port + "/exec"
            val poster = HttpLearningRoomPoster(connectTimeoutMs = 5_000, readTimeoutMs = 5_000)
            val json = LearningRoomReport.payload("ct-TEST-KEY", "rmxtxmsjt34", "[SYNAPSE-REPORT] x")

            // HTTP 200 {"ok":false,"error":"bad who"} → failure with the sanitized error.
            val failed = runCatching { poster.post(url, json) }.exceptionOrNull()
            assertTrue("expected LearningRoomHttpException, got $failed", failed is LearningRoomHttpException)
            failed as LearningRoomHttpException
            assertEquals(200, failed.status)
            assertEquals("bad who", failed.detail)
            assertEquals("http 200 (bad who)", failed.message)
            assertFalse(failed.message!!.contains("ct-TEST-KEY"))

            // ok:false without an error → detail `error`.
            server.body = "{\"ok\":false}"
            val noError = runCatching { poster.post(url, json) }.exceptionOrNull() as? LearningRoomHttpException
            assertEquals("error", noError?.detail)

            // The server error echoes the key/URL → they are redacted before the detail.
            val echoKey = "ct-" + "TESTSECRET".repeat(3)
            server.body = "{\"ok\":false,\"error\":\"bad $echoKey https://x.test/exec\"}"
            val echoed = runCatching { poster.post(url, json) }.exceptionOrNull() as? LearningRoomHttpException
            assertNotNull(echoed)
            assertFalse(echoed!!.detail.contains("TESTSECRET"))
            assertFalse(echoed.detail.contains("https"))
            assertFalse(echoed.message!!.contains("TESTSECRET"))

            // 200 {"ok":true} → accepted.
            server.body = "{\"ok\":true}"
            assertEquals("{\"ok\":true}", poster.post(url, json))

            // 302 with no body (Apps Script's stored-then-redirect) → accepted.
            server.status = 302
            server.body = ""
            assertEquals("", poster.post(url, json))

            // 200 with an HTML page → still accepted (not a JSON ok:false error).
            server.status = 200
            server.body = "<html><body>OK</body></html>"
            assertTrue(poster.post(url, json).startsWith("<html>"))
        } finally {
            server.close()
        }
    }

    @Test
    fun pendingReportIsSavedBeforePostRetriedAfterFailureAndClearedOnce() {
        val dir = tempDir()
        val kv = MapKV()
        val key = "ct-TEST-ONLY-075"
        kv.putString(LearningRoomConfigKeys.KEY_SERVER, key)
        val st = store(dir)
        val engine = FakeEngine()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        var now = 10_000L

        // The poster sees what is on disk at the moment of the POST: the pending
        // report must already be persisted BEFORE the network call.
        val seen = mutableListOf<String>()
        val pendingAtPost = mutableListOf<String>()
        var fail = true
        var throwStatus = 0
        val poster = object : LearningRoomPoster {
            override fun post(url: String, json: String): String {
                val root = RoomJson.parse(json) as Map<*, *>
                seen += root["body"] as String
                pendingAtPost += st.load().pendingReport
                assertEquals("Stein", root["who"])
                if (fail) {
                    if (throwStatus > 0) throw LearningRoomHttpException(throwStatus, "bad who")
                    throw java.io.IOException("offline")
                }
                return "{\"ok\":true}"
            }
        }
        val fetcher = ScriptedFetcher { roomJson() }
        val manager = LearningRoomManager(
            kv = kv, store = st,
            syncer = LearningRoomSyncer(st, engine),
            fetcher = fetcher, scope = scope, clock = { now },
            poster = poster,
            deviceShortId = { "A1B2C3" },
        )
        val m1 = roomMsg("2026-12-19 19:00:00", "Gilbert", teachBody("p-1", by = "gilbert"))
        fetcher.fn = { roomJson(m1) }

        // 1) New item → pendingReport built and saved, then POST attempts: HTTP
        // 200 {"ok":false,"error":"bad who"} → failure. Pending stays, error noted,
        // the sync itself is clean (no lastError, no backoff count).
        engine.session.nextScorePpm = 800_000
        engine.session.nextLabel = null
        fail = true
        throwStatus = 200
        runBlocking { manager.syncNow()?.join() }
        val body1 = "[SYNAPSE-REPORT] device=A1B2C3 v=0.7.7-teacher total=1 learned=[p-1@0.80(0.75/0.88)] skipped=[]"
        assertEquals(listOf(body1), seen)
        assertEquals(listOf(body1), pendingAtPost) // saved before POST
        assertEquals(body1, st.load().pendingReport)
        assertEquals("http 200 (bad who)", st.load().lastReportError)
        assertEquals(0L, st.load().lastReportAtMs)
        assertEquals("", st.load().lastError)
        assertEquals(0, st.load().consecutiveFailures)
        // And it survives a fresh store instance (on disk, not in memory).
        assertEquals(body1, LearningRoomStore(File(dir, "learning_room.json")).load().pendingReport)
        // UI state exposes the pending report and its error.
        val ui1 = LearningRoomBoard.state.value
        assertTrue(ui1.hasPendingReport)
        assertEquals("http 200 (bad who)", ui1.lastReportError)
        assertEquals(0L, ui1.lastReportAtMs)
        assertEquals("", ui1.lastError)

        // 2) Next sync brings no new messages (fresh is empty) → the pending
        // report is still retried, this time accepted (empty-body 2xx).
        now += 300_000L
        fail = false
        runBlocking { manager.syncNow()?.join() }
        assertEquals(listOf(body1, body1), seen)
        assertEquals("", st.load().pendingReport)
        assertEquals(now, st.load().lastReportAtMs)
        assertEquals("", st.load().lastReportError)
        assertEquals("", st.load().lastError)
        val ui2 = LearningRoomBoard.state.value
        assertFalse(ui2.hasPendingReport)
        assertEquals(now, ui2.lastReportAtMs)
        assertEquals("", ui2.lastReportError)

        // 3) Nothing pending, no new items → no further POST (never posted twice).
        val sentAt = st.load().lastReportAtMs
        now += 300_000L
        runBlocking { manager.syncNow()?.join() }
        assertEquals(2, seen.size)
        assertEquals(sentAt, st.load().lastReportAtMs)
        scope.cancel()
    }

    @Test
    fun initialCatchUpReportForItemsLearnedBeforeTheUpgradeAndUiStateExposure() {
        val dir = tempDir()
        val kv = MapKV()
        val key = "ct-TEST-ONLY-075B"
        kv.putString(LearningRoomConfigKeys.KEY_SERVER, key)
        val st = store(dir)
        val engine = FakeEngine()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        var now = 50_000L

        // A 0.7.4 phone: 16 items learned, report never accepted (no report
        // fields in its v2 file), cursor already at the end of the room.
        val ids = (1..16).map { "day1-" + it.toString().padStart(3, '0') }
        val legacy = "{\"v\":2,\"lastSeenTime\":\"2026-12-19 18:30:00\",\"recentHashes\":[]," +
            "\"seenIds\":[\"${ids.joinToString("\",\"")}\"],\"learnedIds\":[\"${ids.joinToString("\",\"")}\"]," +
            "\"lastAttemptAtMs\":1,\"lastSuccessAtMs\":1,\"lastLearned\":16,\"lastSkipped\":0," +
            "\"lastError\":\"\",\"consecutiveFailures\":0,\"totalLearned\":16}"
        File(dir, "learning_room.json").writeText(legacy, Charsets.UTF_8)
        val loaded = st.load()
        assertEquals(16, loaded.totalLearned)
        assertEquals(0L, loaded.lastReportAtMs)
        assertEquals("", loaded.pendingReport)

        val bodies = mutableListOf<String>()
        var fail = true
        val poster = object : LearningRoomPoster {
            override fun post(url: String, json: String): String {
                bodies += (RoomJson.parse(json) as Map<*, *>)["body"] as String
                if (fail) throw LearningRoomHttpException(200, "bad who")
                return ""
            }
        }
        val manager = LearningRoomManager(
            kv = kv, store = st,
            syncer = LearningRoomSyncer(st, engine),
            fetcher = ScriptedFetcher { roomJson() }, scope = scope, clock = { now },
            poster = poster,
            deviceShortId = { "A1B2C3" },
        )
        val expected = "[SYNAPSE-REPORT] device=A1B2C3 v=0.7.7-teacher total=16 learned=[${ids.joinToString(",")}] skipped=[]"

        // 1) First 0.7.5 sync (no new messages) → one initial catch-up report for
        // the 16 already-learned items. The POST fails → pending + error shown on
        // the UI state, no sync failure, no backoff.
        fail = true
        runBlocking { manager.syncNow()?.join() }
        assertEquals(listOf(expected), bodies)
        assertEquals(expected, st.load().pendingReport)
        assertEquals("http 200 (bad who)", st.load().lastReportError)
        assertEquals(0, st.load().consecutiveFailures)
        assertEquals("", st.load().lastError)
        val uiPending = LearningRoomBoard.state.value
        assertTrue(uiPending.hasPendingReport)
        assertEquals("http 200 (bad who)", uiPending.lastReportError)
        assertEquals(0L, uiPending.lastReportAtMs)
        assertTrue(uiPending.totalLearned == 16)

        // 2) The next sync retries the very same catch-up body and accepts it.
        now += 300_000L
        fail = false
        runBlocking { manager.syncNow()?.join() }
        assertEquals(listOf(expected, expected), bodies)
        assertEquals("", st.load().pendingReport)
        assertEquals(now, st.load().lastReportAtMs)
        assertEquals("", st.load().lastReportError)
        val uiSent = LearningRoomBoard.state.value
        assertFalse(uiSent.hasPendingReport)
        assertEquals(now, uiSent.lastReportAtMs)
        assertEquals("", uiSent.lastReportError)

        // 3) Further quiet syncs never re-post (lastReportAtMs != 0 now).
        now += 300_000L
        runBlocking { manager.syncNow()?.join() }
        assertEquals(2, bodies.size)
        assertEquals(16, st.load().totalLearned)

        // The UiState itself carries the new fields (Lab report row source).
        val ui = LearningRoomUiState(hasPendingReport = true, lastReportAtMs = 123L, lastReportError = "x")
        assertTrue(ui.hasPendingReport)
        assertEquals(123L, ui.lastReportAtMs)
        assertEquals("x", ui.lastReportError)
        scope.cancel()
    }

    @Test
    fun saveServerKeyRegistersAndClearServerKeyCancelsTheJobCallback() {
        val dir = tempDir()
        val kv = MapKV()
        val st = store(dir)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val states = mutableListOf<Boolean>()
        val manager = LearningRoomManager(
            kv = kv, store = st,
            syncer = LearningRoomSyncer(st, FakeEngine()),
            fetcher = ScriptedFetcher { "{\"ok\":true,\"messages\":[]}" },
            scope = scope, clock = { 1_000L },
            onKeyStateChanged = { states += it },
        )
        manager.saveServerKey("ct-TEST-KEY-1234")
        manager.saveServerKey("")
        manager.saveServerKey("`ct-TEST-KEY-1234`")
        manager.clearServerKey()
        assertEquals(listOf(true, false, true, false), states)
        scope.cancel()
    }

    @Test
    fun deviceShortIdIsTheHexPartOfTheDeviceId() {
        val kv = MapKV()
        val ids = DeviceIds(kv)
        val full = ids.deviceId()
        assertTrue(full.startsWith("SYN-"))
        assertEquals(full.removePrefix("SYN-"), ids.shortId())
        assertEquals("A1B2C3", DeviceIds.shortId("SYN-A1B2C3"))
        assertEquals("A1B2C3", DeviceIds.shortId("A1B2C3"))
        assertEquals("A1B2C3", DeviceIds.shortId("  SYN-A1B2C3  "))
        assertEquals(ids.shortId(), DeviceIds(kv).shortId())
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
        // v0.7.5 — the Lab `보고` row shows the pending state, last error and sent time.
        assertTrue(lab.contains("R.string.learning_room_report_label"))
        assertTrue(lab.contains("R.string.learning_room_report_pending"))
        assertTrue(lab.contains("R.string.learning_room_report_sent"))
        assertTrue(lab.contains("ui.hasPendingReport"))
        assertTrue(lab.contains("ui.lastReportError"))
        assertTrue(lab.contains("ui.lastReportAtMs"))
        assertTrue(app.contains("learningRoom = app.learningRoom"))

        assertTrue(application.contains("\"learning_room.json\""))
        assertTrue(application.contains("LearningRoomManager("))
        assertTrue(application.contains("SynapseLearningRoomEngine(worker, teacher)"))
        assertTrue(application.contains("HttpLearningRoomFetcher()"))

        assertTrue(service.contains("learningRoom.maybeBackgroundSync("))
        assertTrue(service.contains("charging = sample.charging"))
        assertTrue(service.contains("idle = !sample.screenOn"))

        // v0.7.4 — unconditional auto sync: app start + OS 15-minute JobScheduler job.
        assertTrue(application.contains("HttpLearningRoomPoster()"))
        assertTrue(application.contains("DeviceIds.shortId(deviceIds.deviceId())"))
        assertTrue(application.contains("LearningRoomSyncJob.schedule(this)"))
        assertTrue(application.contains("LearningRoomSyncJob.cancel(this)"))
        assertTrue(application.contains("learningRoom.maybeBackgroundSync(charging = false, idle = false)"))
        val managerSrc = File("src/main/java/com/corejbh/synapse/core/LearningRoomManager.kt").readText()
        assertTrue(managerSrc.contains("onKeyStateChanged(hasKey)"))
        assertTrue(managerSrc.contains("onKeyStateChanged(false)"))
        assertTrue(managerSrc.contains("LearningRoomReport.body("))
        assertTrue(managerSrc.contains("LearningRoomReport.payload(key, roomId, body)"))
        assertTrue(managerSrc.contains("class HttpLearningRoomPoster("))
        // v0.7.5 — who=Stein, pendingReport persisted before POST, ok:false detection.
        val coreSrc = File("src/main/java/com/corejbh/synapse/core/LearningRoom.kt").readText()
        assertTrue(coreSrc.contains("const val REPORT_WHO = \"Stein\""))
        assertTrue(coreSrc.contains("fun parsePostResponse(raw: String)"))
        assertTrue(managerSrc.contains("pendingReportFor(result)"))
        assertTrue(managerSrc.contains("postPendingReport(key)"))
        assertTrue(managerSrc.contains("lastReportError"))
        val job = File("src/main/java/com/corejbh/synapse/bg/LearningRoomSyncJob.kt").readText()
        assertTrue(job.contains("class LearningRoomSyncJobService : JobService()"))
        assertTrue(job.contains("setPeriodic(PERIOD_MS)"))
        assertTrue(job.contains("const val PERIOD_MS = 15 * 60_000L"))
        assertTrue(job.contains("setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)"))
        assertTrue(job.contains("setPersisted(true)"))
        assertTrue(job.contains("manager.maybeBackgroundSync(charging = false, idle = false)"))
        val manifest = File("src/main/AndroidManifest.xml").readText()
        assertTrue(manifest.contains(".bg.LearningRoomSyncJobService"))
        assertTrue(manifest.contains("android.permission.BIND_JOB_SERVICE"))
        assertTrue(manifest.contains("android.permission.RECEIVE_BOOT_COMPLETED"))

        // Strings in all three locales.
        val keys = listOf(
            "learning_room_title", "learning_room_sub", "learning_room_key", "learning_room_key_hint",
            "learning_room_key_saved", "learning_room_key_saved_len", "learning_room_key_missing", "learning_room_key_state",
            "learning_room_room_id", "learning_room_room_hint", "learning_room_save",
            "learning_room_sync", "learning_room_syncing", "learning_room_last_sync",
            "learning_room_learned", "learning_room_skipped", "learning_room_status",
            "learning_room_never", "learning_room_ok", "learning_room_report_label",
            "learning_room_report_pending", "learning_room_report_sent",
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
        assertTrue(ko.contains(">보고<"))
        assertTrue(ko.contains(">대기 중<"))
        assertTrue(ko.contains(">전송됨 (%1\$s)<"))
        assertTrue(File("src/main/res/values/strings.xml").readText().contains(">saved (%1\$d) · ••••••••<"))
        assertTrue(File("src/main/res/values/strings.xml").readText().contains(">sent (%1\$s)<"))
        assertTrue(File("src/main/res/values-ja/strings.xml").readText().contains(">保存済み (%1\$d) · ••••••••<"))
        assertTrue(File("src/main/res/values-ja/strings.xml").readText().contains(">送信済み (%1\$s)<"))
    }
}
