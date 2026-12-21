package com.corejbh.synapse.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Locale

/**
 * v0.7.1 — **`Synapse 학습방`** (`GRP·rmxtxmsjt34`) connection and the
 * **`학습방 프로토콜 v1`** (`[learnroom-20261219]`).
 *
 * The room is the Apps Script meeting room (`CoreJBH/ai-teams`). The app reads
 * it with a GET (`{ok, messages}` where each message is
 * `{time, who, kind, body}`). Since v0.7.4 it also posts ONE kind of message —
 * the app's own `[SYNAPSE-REPORT]` after a sync that handled new items, so the
 * room can refill what was skipped; the filter drops that marker before any
 * speaker priority, so a report is never re-learned. Since v0.7.5 the report is
 * posted as `who="Stein"` (Apps Script rejects an unknown `who` with
 * `{"ok":false,"error":"bad who"}`) and is kept in `pendingReport` until the
 * POST is confirmed. Since v0.7.6 each `skipped=[…]` entry carries the
 * measured confidence and the rejection reason (`<id>@<0.xx>:<gate|check|both|teach>`).
 * Since v0.7.7 BOTH lists carry the measured recall components: a kept item is
 * `<id>@<confidence>(<snn>/<hdc>)` (e.g. `id@0.82(0.75/0.88)`) and a rejected
 * one `<id>@<confidence>:<reason>(<snn>/<hdc>)` (e.g. `id@0.48:gate(0.00/0.87)`),
 * so the room can see whether the SNN assembly or the HDC cosine drove the
 * score without asking. Everything here
 * is pure Kotlin (no Android, no native call) so `LearningRoomTest` drives
 * exactly the object the phone runs; the phone adapters (HTTP GET/POST,
 * `CoreWorker` engine section, Lab/background/JobService wiring) live in
 * `LearningRoomManager.kt` and `bg/LearningRoomSyncJob.kt`.
 *
 * What is read — and what is thrown away
 * --------------------------------------
 *  ① **Room + kind whitelist**: only `kind == "GRP·<roomId>·발언"` (default
 *     `GRP·rmxtxmsjt34·발언`). The general room, DMs, `GRP·P`, `읽음`,
 *     `입력 중` and `방정보` are all dropped.
 *  ② **EVAL isolation BEFORE speaker priority**: a message whose body carries
 *     `[EVAL]`, `[EVAL-RESULT]` or `originTag=EVAL` is dropped even when the
 *     speaker is the owner (전병헌) — it never reaches `teach` / R-STDP / a
 *     memory slot. App echo/report markers (`[SYNAPSE-ECHO]`, `[SYNAPSE-REPORT]`)
 *     are dropped too.
 *  ③ **Strict 5-speaker whitelist**: `전병헌` → `USER_EXPLICIT`, and
 *     `Iris` / `Kaya` / `Gilbert` / `Stein` → `TEAM_TEACH`. Any other sender
 *     is dropped.
 *  ④ **Protocol v1**: untagged text is never learned. One item per message:
 *     `[SYN-TEACH id=<id> by=<author>] Q: … A: … check: exact|contains|probe`
 *     (single-line or multi-line). `id` is required and persisted, so the same
 *     item is never learned twice.
 *  ⑤ **Authority**: `전병헌` items (`USER_EXPLICIT`) apply immediately and are
 *     recorded in the teacher store, where the Learning Score picks them up as
 *     Adaptation probes and conflict invalidations. The four team members'
 *     items (`TEAM_TEACH`) are trial-taught, verified against their `check`,
 *     and kept only when the measured confidence clears the teacher's own
 *     **0.65 gate** (`650_000` ppm); below it the engine snapshot is restored
 *     and nothing is kept.
 *
 * The cursor
 * ----------
 * `learning_room.json` holds `lastSeenTime` plus a bounded set of
 * `sha256(time|who|kind|body)` hashes for the messages at that same second, so
 * a same-second boundary message is never lost and never re-processed. The
 * cursor is written with the same temp → fsync → rename as every other state
 * file and only after parsing + applying succeeded: a failed write leaves the
 * previous cursor in place so the next sync retries. The server key is NOT in
 * this file — it lives only in the app-private prefs, entered through Lab.
 */
object LearningRoomSchema {
    const val DEFAULT_ROOM_ID = "rmxtxmsjt34"

    /** The Apps Script web app (GET); the `key` query parameter is appended at call time. */
    const val ENDPOINT =
        "https://script.google.com/macros/s/AKfycbw3xuZM_NNg5O_oEKolBc2IX_8L0PL7Gl05pJjNDqw_s59I9dAXQao8_TNbK4441i9b/exec"

    const val OWNER = "전병헌"

    val TEAM: Set<String> = setOf("Iris", "Kaya", "Gilbert", "Stein")

    /** The teacher's own gate — a team item below this never stays in memory. */
    const val CONFIDENCE_GATE_PPM = TeacherVerdictSchema.CONFIDENCE_GATE_PPM

    /**
     * Background sync (v0.7.4): at most once per 5 minutes, screen on or off,
     * charging or not — the idle/charging gate was removed.
     */
    const val MIN_SYNC_INTERVAL_MS = 5 * 60 * 1000L

    /** Exponential backoff after a failed sync: 15 m, 30 m, 1 h, 2 h, 4 h (cap). */
    const val BACKOFF_BASE_MS = 15 * 60 * 1000L
    const val BACKOFF_MAX_MS = 4 * 60 * 60 * 1000L

    /** Same-second boundary hash set bound. */
    const val RECENT_HASH_MAX = 128

    /** `seenIds` / `learnedIds` bound (oldest dropped first). */
    const val ID_CAP = 512

    /** `kHdcMatchPpm` (hdc_memory.h) — the LifeHD match threshold. */
    const val HDC_MATCH_PPM = 300_000

    const val EVAL_TAG = "[EVAL]"
    const val EVAL_RESULT_TAG = "[EVAL-RESULT]"
    const val APP_ECHO_TAG = "[SYNAPSE-ECHO]"
    const val APP_REPORT_TAG = "[SYNAPSE-REPORT]"

    /**
     * v0.7.5 — the `who` of the app's own `[SYNAPSE-REPORT]` POST. Apps Script
     * only accepts a known speaker and answers `HTTP 200 {"ok":false,"error":"bad who"}`
     * for anything else, so the report goes out as `Stein` (one of the four team
     * speakers). `Stein` IS in [TEAM], so the report is kept out of learning by its
     * `[SYNAPSE-REPORT]` marker, which [LearningRoomFilter] checks (②/③) before the
     * speaker whitelist (④) → `DROP_ECHO`, never `TEAM`.
     */
    const val REPORT_WHO = "Stein"

    private val ORIGIN_EVAL = Regex("originTag\\s*=\\s*\"?EVAL\"?", RegexOption.IGNORE_CASE)

    fun kindFor(roomId: String): String = "GRP·$roomId·발언"

    /** `ENDPOINT?key=…` — call only; the URL carries the secret and is never logged. */
    fun buildUrl(serverKey: String): String =
        ENDPOINT + "?key=" + java.net.URLEncoder.encode(serverKey, "UTF-8")

    fun hasEvalMarker(body: String): Boolean =
        body.contains(EVAL_TAG) || body.contains(EVAL_RESULT_TAG) || ORIGIN_EVAL.containsMatchIn(body)

    fun hasAppEchoMarker(body: String): Boolean =
        body.contains(APP_ECHO_TAG) || body.contains(APP_REPORT_TAG)

    /** Room IDs are short opaque tokens; anything else falls back to the default. */
    private val ROOM_ID = Regex("^[A-Za-z0-9_-]{4,32}$")

    fun validRoomId(text: String): String? = text.trim().takeIf { ROOM_ID.matches(it) }
}

/** One message of the Apps Script GET response. */
data class LearningRoomMessage(
    val time: String,
    val who: String,
    val kind: String,
    val body: String,
)

/** What the room filter makes of one message. Only [OWNER] and [TEAM] survive. */
enum class RoomDisposition {
    /** `전병헌` — `USER_EXPLICIT`, applied immediately. */
    OWNER,

    /** `Iris`/`Kaya`/`Gilbert`/`Stein` — `TEAM_TEACH`, 0.65 confidence gate. */
    TEAM,

    /** Not this room's `발언` (general room, DM, GRP·P, 읽음, 입력 중, 방정보). */
    DROP_OTHER_KIND,

    /** Carries `[EVAL]` / `[EVAL-RESULT]` / `originTag=EVAL` — never learned. */
    DROP_EVAL,

    /** The app's own echo / report message — never re-learned. */
    DROP_ECHO,

    /** Not one of the five whitelisted speakers. */
    DROP_SPEAKER,
}

object LearningRoomFilter {

    fun classify(msg: LearningRoomMessage, roomId: String = LearningRoomSchema.DEFAULT_ROOM_ID): RoomDisposition {
        // ① the room + kind whitelist
        if (msg.kind.trim() != LearningRoomSchema.kindFor(roomId)) return RoomDisposition.DROP_OTHER_KIND
        // ② EVAL isolation BEFORE speaker priority (Kaya): even the owner's [EVAL] is dropped.
        if (LearningRoomSchema.hasEvalMarker(msg.body)) return RoomDisposition.DROP_EVAL
        // ③ the app's own echo/report is never re-learned, whoever posted it.
        if (LearningRoomSchema.hasAppEchoMarker(msg.body)) return RoomDisposition.DROP_ECHO
        // ④ strict 5-speaker whitelist
        return when (msg.who.trim()) {
            LearningRoomSchema.OWNER -> RoomDisposition.OWNER
            in LearningRoomSchema.TEAM -> RoomDisposition.TEAM
            else -> RoomDisposition.DROP_SPEAKER
        }
    }
}

// ------------------------------------------------------------ protocol v1

enum class TeachCheck { EXACT, CONTAINS, PROBE }

/**
 * One `[SYN-TEACH id=<id> by=<author>] Q: … A: … check: …` item.
 * `who` of the message decides the authority — `by=` is only the author's claim.
 */
data class SynTeach(
    val id: String,
    val by: String,
    val question: String,
    val answer: String,
    val check: TeachCheck,
) {
    /** The sentence taught into the engine and, for USER_EXPLICIT, stored as the fact. */
    val factText: String get() = "$question $answer"
}

sealed class TeachParse {
    data class Parsed(val item: SynTeach) : TeachParse()

    /** No `[SYN-TEACH …]` tag: "태그 없는 글은 학습 안 함" (rule 1). */
    object Untagged : TeachParse()

    data class Malformed(val reason: String) : TeachParse()
}

object LearningRoomProtocol {

    /** `[SYN-TEACH id=seed-001 by=iris]` at the head of the message. */
    private val HEADER = Regex(
        "^\\s*\\[SYN-TEACH\\s+id=([A-Za-z0-9._-]{1,64})\\s+by=([^\\s\\]]{1,32})\\s*\\]",
        RegexOption.DOT_MATCHES_ALL,
    )

    private val TAG_START = Regex("^\\s*\\[SYN-TEACH\\b")

    private val MARK_Q = Regex("(?:^|\\s)Q\\s*:")
    private val MARK_A = Regex("(?:^|\\s)A\\s*:")
    private val MARK_CHECK = Regex("(?:^|\\s)check\\s*:", RegexOption.IGNORE_CASE)

    private val CHECK_WORD = Regex("^(exact|contains|probe)$", RegexOption.IGNORE_CASE)

    fun parse(body: String): TeachParse {
        val text = body.trim()
        if (!TAG_START.containsMatchIn(text)) return TeachParse.Untagged
        val header = HEADER.find(text) ?: return TeachParse.Malformed("header")
        val id = header.groupValues[1]
        val by = header.groupValues[2]
        val rest = text.substring(header.range.last + 1).trim()

        val qMark = MARK_Q.find(rest) ?: return TeachParse.Malformed("q")
        val qStart = qMark.range.last + 1
        val aMark = MARK_A.find(rest, qStart) ?: return TeachParse.Malformed("a")
        val question = rest.substring(qStart, aMark.range.first).trim()
        val aStart = aMark.range.last + 1
        val cMark = MARK_CHECK.find(rest, aStart) ?: return TeachParse.Malformed("check")
        val answer = rest.substring(aStart, cMark.range.first).trim()
        val checkText = rest.substring(cMark.range.last + 1).trim()
            .split(Regex("\\s+")).firstOrNull().orEmpty()
        val check = when {
            CHECK_WORD.matches(checkText) -> when (checkText.lowercase(Locale.ROOT)) {
                "exact" -> TeachCheck.EXACT
                "contains" -> TeachCheck.CONTAINS
                else -> TeachCheck.PROBE
            }
            else -> return TeachParse.Malformed("check")
        }
        if (question.isEmpty()) return TeachParse.Malformed("q")
        if (answer.isEmpty()) return TeachParse.Malformed("a")
        return TeachParse.Parsed(SynTeach(id = id, by = by, question = question, answer = answer, check = check))
    }
}

// ------------------------------------------------------- the GET response

/**
 * v0.7.2 — the detailed outcome of [LearningRoomResponse.parseDetailed].
 * `Failed.reason` is a short, key-safe diagnostic (never the body, the key or
 * the URL) that can be stored in `learning_room.json` and shown on the Lab card.
 */
sealed class LearningRoomParse {
    data class Ok(val messages: List<LearningRoomMessage>) : LearningRoomParse()
    data class Failed(val reason: String) : LearningRoomParse()
}

object LearningRoomResponse {

    /**
     * `{"ok":true,"messages":[{"time","who","kind","body"},…]}` → messages.
     * Returns null when the body is not that schema (an error page, `bad key`,
     * a truncated body): nothing is parsed and the cursor never moves.
     * Kept for compatibility; [parseDetailed] gives the reason in words.
     */
    fun parse(raw: String): List<LearningRoomMessage>? =
        (parseDetailed(raw) as? LearningRoomParse.Ok)?.messages

    /**
     * v0.7.2 — instead of collapsing every failure into one `bad response`, say
     * what actually came back, without ever echoing the body, the key or a URL:
     *
     *  - body starts with `<` (HTML error/login page, after BOM/whitespace)
     *      → `unexpected html (<len> B)`
     *  - JSON parse failure or the root is not an object
     *      → `invalid json (<len> B)`
     *  - `ok != true` (e.g. the server's `{"ok":false,"error":"bad key"}`)
     *      → `server: <sanitized error>` (max 48 chars, `[A-Za-z0-9 _-]` only,
     *        key-like / long tokens and URLs redacted)
     *  - `messages` missing or not a list
     *      → `missing messages (<len> B)`
     *
     * `<len>` is the UTF-8 byte length of the response body.
     */
    @Suppress("UNCHECKED_CAST")
    fun parseDetailed(raw: String): LearningRoomParse {
        val bytes = raw.toByteArray(Charsets.UTF_8).size
        val head = raw.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        if (head.startsWith("<")) {
            return LearningRoomParse.Failed("unexpected html ($bytes B)")
        }
        val root = RoomJson.parse(raw) as? Map<String, Any?>
            ?: return LearningRoomParse.Failed("invalid json ($bytes B)")
        if (root["ok"] != true) {
            val error = sanitizeServerError((root["error"] as? String).orEmpty())
            return LearningRoomParse.Failed("server: " + error.ifEmpty { "error" })
        }
        val list = root["messages"] as? List<Any?>
            ?: return LearningRoomParse.Failed("missing messages ($bytes B)")
        val out = ArrayList<LearningRoomMessage>(list.size)
        for (entry in list) {
            val m = entry as? Map<String, Any?> ?: continue
            out += LearningRoomMessage(
                time = str(m["time"]),
                who = str(m["who"]),
                kind = str(m["kind"]),
                body = str(m["body"]),
            )
        }
        return LearningRoomParse.Ok(out)
    }

    private fun str(v: Any?): String = when (v) {
        is String -> v
        is Number -> v.toString()
        else -> ""
    }

    /** The server's `error` text is untrusted: keep at most this many characters. */
    const val SERVER_ERROR_MAX_CHARS = 48

    private val URL_LIKE = Regex("(?i)\\b(?:https?|ftp)://\\S+|\\bwww\\.\\S+")
    private val NON_ERROR_CHARS = Regex("[^A-Za-z0-9 _-]")
    private val KEY_LIKE = Regex("(?i)\\bct[-_][A-Za-z0-9_-]+")
    private val LONG_TOKEN = Regex("[A-Za-z0-9_-]{20,}")
    private val SPACES = Regex("\\s+")

    /**
     * v0.7.2 — the server's `error` field is shown in the Lab status row and
     * written to `learning_room.json`, so it is scrubbed first: URLs are cut,
     * anything that is not `[A-Za-z0-9 _-]` becomes a space, key-shaped
     * (`ct-…`) and long (≥ 20) tokens are redacted, whitespace is collapsed and
     * the result is capped at [SERVER_ERROR_MAX_CHARS] characters. This is why
     * neither the server key nor a URL can appear in `lastError`.
     */
    internal fun sanitizeServerError(raw: String): String {
        var s = raw.replace(URL_LIKE, " ")
        s = s.replace(NON_ERROR_CHARS, " ")
        s = s.replace(KEY_LIKE, "redacted")
        s = s.replace(LONG_TOKEN, "redacted")
        s = s.replace(SPACES, " ").trim()
        return s.take(SERVER_ERROR_MAX_CHARS).trim()
    }
}

// ------------------------------------------------------------ the cursor

object LearningRoomCursor {

    /** `sha256(time|who|kind|body)` — kind included so same-second repeats still hash apart. */
    fun hash(msg: LearningRoomMessage): String {
        val raw = "${msg.time}|${msg.who}|${msg.kind}|${msg.body}"
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            val v = b.toInt() and 0xFF
            sb.append(HEX[v ushr 4]).append(HEX[v and 0x0F])
        }
        return sb.toString()
    }

    private const val HEX = "0123456789abcdef"

    /**
     * Messages the cursor has not seen: anything newer than `lastSeenTime`, and
     * at `lastSeenTime` exactly those whose hash is not in `recentHashes`
     * (a same-second boundary message that arrived after the previous sync).
     */
    fun fresh(messages: List<LearningRoomMessage>, state: LearningRoomState): List<LearningRoomMessage> {
        val seen = state.recentHashes.toHashSet()
        val last = state.lastSeenTime
        return messages.filter { m ->
            when {
                m.time.isEmpty() -> false
                last.isEmpty() -> true
                m.time > last -> true
                m.time == last -> hash(m) !in seen
                else -> false
            }
        }
    }

    /**
     * The cursor after processing [messages]: `lastSeenTime` moves to the newest
     * time seen, and `recentHashes` keeps the hashes at that exact second (the
     * previous set is carried only when the second did not change).
     */
    fun advance(state: LearningRoomState, messages: List<LearningRoomMessage>): LearningRoomState {
        val times = messages.map { it.time }.filter { it.isNotEmpty() }
        if (times.isEmpty()) return state
        val newest = times.max()
        if (state.lastSeenTime.isNotEmpty() && newest < state.lastSeenTime) return state
        val atNewest = messages.filter { it.time == newest }.map { hash(it) }
        val carried = if (newest == state.lastSeenTime) state.recentHashes else emptyList()
        val merged = (carried + atNewest).distinct().takeLast(LearningRoomSchema.RECENT_HASH_MAX)
        return state.copy(lastSeenTime = newest, recentHashes = merged)
    }
}

// ------------------------------------------------------------- the state

data class LearningRoomState(
    val lastSeenTime: String = "",
    val recentHashes: List<String> = emptyList(),
    val seenIds: List<String> = emptyList(),
    val learnedIds: List<String> = emptyList(),
    val lastAttemptAtMs: Long = 0L,
    val lastSuccessAtMs: Long = 0L,
    val lastLearned: Int = 0,
    val lastSkipped: Int = 0,
    val lastError: String = "",
    val consecutiveFailures: Int = 0,
    val totalLearned: Int = 0,
    /**
     * v0.7.5 — the `[SYNAPSE-REPORT]` body waiting to be posted (empty = nothing
     * pending). Written into `learning_room.json` before the POST is attempted and
     * cleared only when the POST was accepted, so a failed post is retried on the
     * next sync instead of being dropped. Never carries the server key.
     */
    val pendingReport: String = "",
    /** v0.7.5 — when a report was last accepted (0 = no report has ever succeeded). */
    val lastReportAtMs: Long = 0L,
    /** v0.7.5 — sanitized reason of the last failed report POST (cleared on success). */
    val lastReportError: String = "",
)

/**
 * `learning_room.json` — cursor, id ledger and the last-sync summary in one
 * atomic file (temp → fsync → rename). A corrupt or missing file loads as a
 * fresh state.
 */
class LearningRoomStore(private val file: File) {

    private val tmp = File(file.parentFile, file.name + ".tmp")

    fun load(): LearningRoomState {
        val text = try {
            if (file.isFile) file.readText(Charsets.UTF_8) else return LearningRoomState()
        } catch (t: Throwable) {
            return LearningRoomState()
        }
        return runCatching { LearningRoomJson.decode(text) }.getOrNull() ?: LearningRoomState()
    }

    /** Atomic write. False when nothing landed — the previous file stays intact. */
    fun save(state: LearningRoomState): Boolean {
        return try {
            val bytes = LearningRoomJson.encode(state).toByteArray(Charsets.UTF_8)
            FileOutputStream(tmp).use { out ->
                out.write(bytes)
                out.flush()
                out.fd.sync()
            }
            if (!tmp.renameTo(file)) {
                file.delete()
                if (!tmp.renameTo(file)) {
                    runCatching { tmp.delete() }
                    return false
                }
                true
            } else {
                true
            }
        } catch (t: Throwable) {
            runCatching { tmp.delete() }
            false
        }
    }

    /**
     * A failed sync: record the attempt (for the 5-minute / backoff schedule)
     * and the error, and leave the cursor exactly where it was so the next
     * sync receives the same messages again.
     */
    fun recordFailure(nowMs: Long, error: String): Boolean {
        val cur = load()
        return save(cur.copy(
            lastAttemptAtMs = nowMs,
            lastError = error,
            consecutiveFailures = cur.consecutiveFailures + 1,
        ))
    }

    fun readRaw(): String? = try {
        if (file.isFile) file.readText(Charsets.UTF_8) else null
    } catch (t: Throwable) {
        null
    }

    val path: String get() = file.absolutePath
    val tempPath: String get() = tmp.absolutePath
}

/** Hand-written JSON for `learning_room.json` (no Android `org.json` in JVM tests). */
object LearningRoomJson {

    /**
     * v2 (0.7.4-teacher): a v1 file is migrated once on load — `seenIds` is reset
     * to `learnedIds` and the time cursor is rewound so rejected items are
     * re-evaluated (see [migrateFromV1]).
     */
    const val VERSION = 2

    fun encode(state: LearningRoomState): String = buildString {
        append("{\"v\":").append(VERSION)
        append(",\"lastSeenTime\":").append(RoomJson.quote(state.lastSeenTime))
        append(",\"recentHashes\":").append(list(state.recentHashes))
        append(",\"seenIds\":").append(list(state.seenIds))
        append(",\"learnedIds\":").append(list(state.learnedIds))
        append(",\"lastAttemptAtMs\":").append(state.lastAttemptAtMs)
        append(",\"lastSuccessAtMs\":").append(state.lastSuccessAtMs)
        append(",\"lastLearned\":").append(state.lastLearned)
        append(",\"lastSkipped\":").append(state.lastSkipped)
        append(",\"lastError\":").append(RoomJson.quote(state.lastError))
        append(",\"consecutiveFailures\":").append(state.consecutiveFailures)
        append(",\"totalLearned\":").append(state.totalLearned)
        append(",\"pendingReport\":").append(RoomJson.quote(state.pendingReport))
        append(",\"lastReportAtMs\":").append(state.lastReportAtMs)
        append(",\"lastReportError\":").append(RoomJson.quote(state.lastReportError))
        append("}\n")
    }

    private fun list(items: List<String>): String {
        val sb = StringBuilder()
        sb.append('[')
        items.forEachIndexed { index, s ->
            if (index > 0) sb.append(',')
            sb.append(RoomJson.quote(s))
        }
        sb.append(']')
        return sb.toString()
    }

    @Suppress("UNCHECKED_CAST")
    fun decode(text: String): LearningRoomState? {
        val root = RoomJson.parse(text) as? Map<String, Any?> ?: return null
        val state = LearningRoomState(
            lastSeenTime = (root["lastSeenTime"] as? String) ?: "",
            recentHashes = strings(root["recentHashes"]),
            // v0.7.7 — ledgers are plain ids; strip any `@…` diagnostic suffix if
            // a formatted report entry ever reached these fields.
            seenIds = strings(root["seenIds"]).map(LearningRoomIds::plain),
            learnedIds = strings(root["learnedIds"]).map(LearningRoomIds::plain),
            lastAttemptAtMs = longOf(root["lastAttemptAtMs"]),
            lastSuccessAtMs = longOf(root["lastSuccessAtMs"]),
            lastLearned = intOf(root["lastLearned"]),
            lastSkipped = intOf(root["lastSkipped"]),
            lastError = (root["lastError"] as? String) ?: "",
            consecutiveFailures = intOf(root["consecutiveFailures"]),
            totalLearned = intOf(root["totalLearned"]),
            // v0.7.5 — a 0.7.4 file has none of these: they load as "no pending
            // report, never reported", which is what triggers the first-report
            // catch-up for learning done before the upgrade.
            pendingReport = (root["pendingReport"] as? String) ?: "",
            lastReportAtMs = longOf(root["lastReportAtMs"]),
            lastReportError = (root["lastReportError"] as? String) ?: "",
        )
        return if (intOf(root["v"]) < VERSION) migrateFromV1(state) else state
    }

    /**
     * v1 → v2 (0.7.4-teacher) — the one-time retry of items 0.7.3 rejected.
     *
     * 0.7.3 recorded every parsed item's id in `seenIds`, kept or not, and the
     * time cursor moved past it. So a `check: exact` item that failed on the old
     * comparison (`day1-001/002/004`, `gen-…`) could never be tried again. On the
     * first load of a v1 file:
     *  - `seenIds` is reset to `learnedIds`, so only items that were already
     *    learned stay blocked (they are never taught or recorded twice);
     *  - the time cursor (`lastSeenTime` / `recentHashes`) is rewound so the next
     *    sync reads the room back once and re-evaluates the rejected items; the
     *    ids are added to `seenIds` again as they are handled, so each item is
     *    retried exactly once.
     * The file is written back as v2 by the next save, so the migration runs once.
     */
    internal fun migrateFromV1(state: LearningRoomState): LearningRoomState =
        state.copy(
            seenIds = state.learnedIds.distinct(),
            lastSeenTime = "",
            recentHashes = emptyList(),
        )

    private fun strings(v: Any?): List<String> =
        (v as? List<Any?>)?.mapNotNull { it as? String } ?: emptyList()

    private fun intOf(v: Any?): Int = when (v) {
        is Number -> v.toInt()
        is String -> v.toIntOrNull() ?: 0
        else -> 0
    }

    private fun longOf(v: Any?): Long = when (v) {
        is Number -> v.toLong()
        is String -> v.toLongOrNull() ?: 0L
        else -> 0L
    }
}

// ------------------------------------------------------------- scheduler

data class LearningRoomSyncDecision(val run: Boolean, val reason: String, val waitMs: Long = 0L)

/**
 * When the background sync is allowed (pure, pinned by test):
 *  - only with a stored server key;
 *  - never more often than every [LearningRoomSchema.MIN_SYNC_INTERVAL_MS] (5 minutes);
 *  - after failures, an exponential backoff 15 m → 30 m → 1 h → 2 h → 4 h.
 *
 * v0.7.4: the idle/charging gate is gone — with a key the sync runs whatever the
 * screen or charger state is. `charging` / `idle` stay in the signature so the
 * callers (BgLearningService, the JobService) and the schedule tests keep one
 * entry point; the decision ignores them. The manual Lab button ignores the
 * schedule as before.
 */
object LearningRoomScheduler {

    fun requiredGapMs(consecutiveFailures: Int): Long {
        if (consecutiveFailures <= 0) return LearningRoomSchema.MIN_SYNC_INTERVAL_MS
        val steps = minOf(consecutiveFailures - 1, 8)
        val backoff = LearningRoomSchema.BACKOFF_BASE_MS * (1L shl steps)
        return maxOf(LearningRoomSchema.MIN_SYNC_INTERVAL_MS, minOf(backoff, LearningRoomSchema.BACKOFF_MAX_MS))
    }

    @Suppress("UNUSED_PARAMETER")
    fun decision(
        state: LearningRoomState,
        nowMs: Long,
        charging: Boolean,
        idle: Boolean,
        hasKey: Boolean,
    ): LearningRoomSyncDecision {
        if (!hasKey) return LearningRoomSyncDecision(false, "no-key")
        val gap = requiredGapMs(state.consecutiveFailures)
        val elapsed = if (state.lastAttemptAtMs <= 0L) Long.MAX_VALUE else nowMs - state.lastAttemptAtMs
        if (elapsed < gap) {
            val reason = if (state.consecutiveFailures > 0) "backoff" else "too-soon"
            return LearningRoomSyncDecision(false, reason, gap - elapsed)
        }
        return LearningRoomSyncDecision(true, if (state.consecutiveFailures > 0) "backoff-ok" else "ok")
    }
}

// ----------------------------------------------------------- the engine

/**
 * v0.7.7 — `[SYNAPSE-REPORT]` entries carry a diagnostic suffix
 * (`<id>@0.82(0.75/0.88)`, `<id>@0.48:gate(0.00/0.87)`); every ledger and dedup
 * check compares only the plain id. Anything parsed back into an id is
 * stripped with [plain], so a formatted entry can never become a second id.
 */
object LearningRoomIds {
    fun plain(entry: String): String = entry.substringBefore('@')
}

/** One read-only recall probe of the engine. */
data class RoomRecall(
    val serial: Int = -1,
    val scorePpm: Int = 0,
    val label: String = "",
    val hdcTier: Int = 0,
    val hdcMaxPpm: Int = 0,
    /** v0.7.7 — the two score components: SNN assembly cosine and HDC cosine (ppm). */
    val snnPpm: Int = 0,
    val hdcPpm: Int = 0,
) {
    val matched: Boolean
        get() = label.isNotBlank() &&
            (serial > 0 || (hdcTier > 0 && hdcMaxPpm >= LearningRoomSchema.HDC_MATCH_PPM))

    /**
     * The measured confidence of this item: the recall score of the match, 0 when unmatched.
     *
     * v0.7.7 — when the SNN term is zero (no assembly evidence: degenerate cue or
     * stored profile, or a miss) the confidence is the HDC value, not 0.55*hdc.
     * That removes the inversion around 0.55*hdc == 0.42 where a stronger HDC
     * match produced a *lower* confidence than a weaker one.
     */
    val confidencePpm: Int
        get() = when {
            !matched -> 0
            serial > 0 -> if (snnPpm == 0) {
                val hdcMatch = if (hdcTier > 0 && hdcMaxPpm >= LearningRoomSchema.HDC_MATCH_PPM) hdcMaxPpm else 0
                maxOf(scorePpm, hdcPpm, hdcMatch)
            } else {
                scorePpm
            }
            else -> hdcMaxPpm
        }
}

/**
 * The engine inside one locked section (the phone: one `worker.withCore`
 * block). Snapshot → trial teach → probe → keep-or-restore all happen inside
 * it, so a TEAM_TEACH rollback can never undo a concurrent learning cycle.
 */
interface LearningRoomEngineSession {
    fun snapshot(): ByteArray?
    fun restore(blob: ByteArray): Boolean
    fun teach(text: String): Int
    fun probe(cue: String): RoomRecall

    /** Persist the engine state (checkpoint) — only after an item was kept. */
    fun save()
}

/** What the room sync needs from the phone. */
interface LearningRoomEngine {
    fun <T> withEngine(block: LearningRoomEngineSession.() -> T): T

    /** Store a USER_EXPLICIT fact in the teacher store (Learning Score Adaptation + invalidation). */
    fun recordUserExplicit(topic: String, text: String)

    /** Tell the teacher bridge the engine moved, so an older batch cannot roll it back. */
    fun markEngineMutation()
}

/** How a `check:` verifies the recalled label against the item's answer. */
object LearningRoomCheck {

    /** Matches `A:` in any case; the LAST match is the answer marker of a `"Q: … A: …"` label. */
    private val ANSWER_MARK = Regex("(?i)A:")

    private fun flat(text: String): String =
        text.lowercase(Locale.ROOT)
            .replace(Regex("\\s+"), " ")
            .trim()
            .trim('!', '.', ',', '?', '~', '"', '\'')

    /**
     * v0.7.4 — the answer part of a recalled `"Q: <question> A: <answer>"` label:
     * everything after the LAST `A:` (case-insensitive), trimmed; null when the
     * label has no `A:` marker at all (then the pre-0.7.4 comparison applies).
     */
    internal fun answerAfterLastA(label: String): String? {
        val last = ANSWER_MARK.findAll(label).lastOrNull() ?: return null
        return label.substring(last.range.last + 1).trim()
    }

    fun passed(check: TeachCheck, answer: String, recall: RoomRecall): Boolean {
        val a = flat(answer)
        if (a.isEmpty()) return false
        val label = flat(recall.label)
        return when (check) {
            // The recalled sentence contains the answer.
            TeachCheck.CONTAINS -> recall.matched && label.contains(a)
            // v0.7.4: `teach(factText)` stores the whole `Q: … A: …` label, so an
            // exact check used to compare the whole recall against just the answer
            // and fail every time. When the label is `Q: … A: <answer>`, only the
            // text after the last `A:` is compared (trimmed, case-insensitive)
            // with the item's answer. A label without `A:` keeps the old rule:
            // the label is the answer itself, or `"<question> <answer>"` ends in it.
            TeachCheck.EXACT -> {
                if (!recall.matched) {
                    false
                } else {
                    val extracted = answerAfterLastA(recall.label)
                    if (extracted != null) extracted.equals(answer.trim(), ignoreCase = true)
                    else label == a || label.endsWith(" $a")
                }
            }
            // Any confident recall of the taught item.
            TeachCheck.PROBE -> recall.matched
        }
    }
}

// -------------------------------------------------------------- the sync

data class LearningRoomSyncResult(
    val ok: Boolean,
    val learned: Int = 0,
    val skipped: Int = 0,
    val error: String = "",
    val state: LearningRoomState = LearningRoomState(),
    /** v0.7.4 — ids kept in THIS pass, plain `item.id` (the ledger form; never carries a suffix). */
    val learnedIds: List<String> = emptyList(),
    /**
     * v0.7.7 — kept items formatted for the `[SYNAPSE-REPORT]` `learned=[…]` list:
     * `<id>@<confidence 0.xx>(<snn 0.xx>/<hdc 0.xx>)`, e.g. `id@0.82(0.75/0.88)`.
     * `seenIds` / `learnedIds` keep the plain ids only.
     */
    val learnedEntries: List<String> = emptyList(),
    /**
     * v0.7.4 — ids evaluated and rejected in THIS pass (for the `[SYNAPSE-REPORT]` skipped=[…]).
     * v0.7.6 — each entry is `<id>@<confidence 0.xx>:<reason>` (see [LearningRoomSkip]), e.g.
     * `sup20261220-001@0.61:gate`, `g20261220-003@0.72:check`.
     * v0.7.7 — it also carries the SNN/HDC components: `<id>@<conf>:<reason>(<snn>/<hdc>)`,
     * e.g. `id@0.48:gate(0.00/0.87)`. `seenIds` / `learnedIds` always keep the plain
     * `item.id` — the diagnostic suffix never enters the ledger.
     */
    val skippedIds: List<String> = emptyList(),
)

/**
 * v0.7.7 — the `[SYNAPSE-REPORT]` entry shapes, with every ppm value written as
 * two decimals (Locale.US, so no comma locale slips in):
 *
 *  - kept:    `<id>@<confidence>(<snn>/<hdc>)`          e.g. `id@0.82(0.75/0.88)`
 *  - skipped: `<id>@<confidence>:<reason>(<snn>/<hdc>)` e.g. `id@0.48:gate(0.00/0.87)`
 */
object LearningRoomEntry {
    private fun two(ppm: Int): String = String.format(Locale.US, "%.2f", ppm / 1_000_000.0)

    fun learned(itemId: String, confidencePpm: Int, snnPpm: Int, hdcPpm: Int): String =
        "$itemId@${two(confidencePpm)}(${two(snnPpm)}/${two(hdcPpm)})"

    fun skipped(
        itemId: String,
        confidencePpm: Int,
        reason: String,
        snnPpm: Int = 0,
        hdcPpm: Int = 0,
    ): String = "$itemId@${two(confidencePpm)}:$reason(${two(snnPpm)}/${two(hdcPpm)})"
}

/**
 * v0.7.6 — why an evaluated item was not kept, and the `[SYNAPSE-REPORT]`
 * `skipped=[…]` entry format: `<id>@<confidence 0.xx>:<reason>(<snn>/<hdc>)`
 * (v0.7.7 adds the SNN/HDC components; see [LearningRoomEntry]).
 *
 *  - [REASON_TEACH] — the engine did not accept the teach (`serial <= 0`, or no
 *    snapshot to roll back to): `confidence = 0.00`.
 *  - [REASON_GATE] — confidence below the 0.65 gate (`check` may have passed).
 *  - [REASON_CHECK] — confidence cleared the gate but the item's `check:` failed.
 *  - [REASON_BOTH] — both the gate and the check failed.
 */
object LearningRoomSkip {
    const val REASON_TEACH = "teach"
    const val REASON_GATE = "gate"
    const val REASON_CHECK = "check"
    const val REASON_BOTH = "both"

    /**
     * `sup20261220-001@0.61:gate(0.00/0.87)` — confidence, reason and the
     * measured SNN/HDC components as `0.00` (Locale.US).
     */
    fun format(
        itemId: String,
        confidencePpm: Int,
        reason: String,
        snnPpm: Int = 0,
        hdcPpm: Int = 0,
    ): String = LearningRoomEntry.skipped(itemId, confidencePpm, reason, snnPpm, hdcPpm)
}

/** v0.7.6 — one apply attempt's outcome: kept, or the measured confidence and [LearningRoomSkip] reason. */
data class LearningRoomApply(
    val applied: Boolean,
    val confidencePpm: Int = 0,
    val reason: String = "",
    /** v0.7.7 — the recall score components of this attempt (0 for a refused teach). */
    val snnPpm: Int = 0,
    val hdcPpm: Int = 0,
)

/**
 * v0.7.4 — the closed-loop report the app posts to the study room after a sync
 * that handled new items, so Kaya can see what stuck (`learned=[…]`), what did
 * not (`skipped=[…]`) and the cumulative `total` without asking the owner.
 *
 * Format (one line, the marker first):
 * `[SYNAPSE-REPORT] device=<DeviceIds.shortId> v=<versionName> total=<total> learned=[id1@0.82(0.75/0.88)] skipped=[id3@0.48:gate(0.00/0.87)]`
 *
 * v0.7.6: each `skipped=[…]` entry is `<id>@<confidence 0.xx>:<reason>`
 * ([LearningRoomSkip]; `gate` / `check` / `both` / `teach`).
 * v0.7.7: both lists carry the measured recall components `(<snn>/<hdc>)`
 * ([LearningRoomEntry]); a pre-0.7.7 ledger id without a measurement stays a
 * plain id in the first catch-up report.
 *
 * v0.7.5: posted as `who="Stein"` ([LearningRoomSchema.REPORT_WHO] — Apps Script
 * answers `{"ok":false,"error":"bad who"}` for `Synapse`) to
 * `kind="GRP·<roomId>·발언"`. `Stein` is a whitelisted speaker, so the room filter
 * keeps the report out of learning by its `[SYNAPSE-REPORT]` marker first
 * (`DROP_ECHO` before the speaker whitelist) — a report can never be re-learned.
 * The payload JSON carries the server key for Apps Script — it must never be
 * logged or copied into state.
 */
object LearningRoomReport {

    /** The `who` of the app's own report (v0.7.5: `Stein`, see [LearningRoomSchema.REPORT_WHO]). */
    const val WHO = LearningRoomSchema.REPORT_WHO

    fun body(
        deviceShortId: String,
        versionName: String,
        total: Int,
        learnedIds: List<String>,
        skippedIds: List<String>,
    ): String = buildString {
        append(LearningRoomSchema.APP_REPORT_TAG)
        append(" device=").append(deviceShortId)
        append(" v=").append(versionName)
        append(" total=").append(total)
        append(" learned=[").append(learnedIds.joinToString(",")).append(']')
        append(" skipped=[").append(skippedIds.joinToString(",")).append(']')
    }

    /** `{"key":…,"who":"Synapse","kind":"GRP·<roomId>·발언","body":"[SYNAPSE-REPORT] …"}`. */
    fun payload(serverKey: String, roomId: String, body: String): String = buildString {
        append("{\"key\":").append(RoomJson.quote(serverKey))
        append(",\"who\":").append(RoomJson.quote(WHO))
        append(",\"kind\":").append(RoomJson.quote(LearningRoomSchema.kindFor(roomId)))
        append(",\"body\":").append(RoomJson.quote(body))
        append('}')
    }

    /**
     * v0.7.5 — checks an Apps Script POST response body. Apps Script reports a
     * rejected post as **HTTP 200** with `{"ok":false,"error":"bad who"}`, so a
     * 2xx/3xx status alone is not success. The body decides:
     *
     *  - empty body (the 302 without a body), white-space only, or HTML (the
     *    redirect's sign-in/hand-off page) → [LearningRoomPostParse.Accepted];
     *  - not JSON at all → [LearningRoomPostParse.Accepted] (a normal 2xx/3xx
     *    that is not an Apps Script JSON error stays a success);
     *  - JSON whose `ok` is `false` → [LearningRoomPostParse.Rejected] with the
     *    server's `error` sanitized the same way as the GET diagnostics
     *    ([LearningRoomResponse.sanitizeServerError]: URLs cut, `ct-…`/long
     *    tokens redacted, `[A-Za-z0-9 _-]` only, max 48 chars) — so neither the
     *    key nor a URL can land in `lastReportError`;
     *  - any other JSON (`ok:true`, `ok` missing) → accepted.
     */
    fun parsePostResponse(raw: String): LearningRoomPostParse {
        val head = raw.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        if (head.isEmpty() || head.startsWith("<")) return LearningRoomPostParse.Accepted
        val root = RoomJson.parse(head) as? Map<String, Any?> ?: return LearningRoomPostParse.Accepted
        if (root["ok"] != false) return LearningRoomPostParse.Accepted
        val error = LearningRoomResponse.sanitizeServerError((root["error"] as? String).orEmpty())
        return LearningRoomPostParse.Rejected(error.ifEmpty { "error" })
    }
}

/** v0.7.5 — result of [LearningRoomReport.parsePostResponse]. */
sealed class LearningRoomPostParse {
    /** 2xx/3xx with an empty, HTML or non-error JSON body — the post was stored. */
    object Accepted : LearningRoomPostParse()

    /** HTTP 200 `{"ok":false,"error":"…"}` — the post failed. [error] is sanitized. */
    data class Rejected(val error: String) : LearningRoomPostParse()
}

/**
 * One sync pass over the response messages. Pure: the phone hands in the
 * engine adapter and the file-backed [LearningRoomStore].
 */
class LearningRoomSyncer(
    private val store: LearningRoomStore,
    private val engine: LearningRoomEngine,
    private val gatePpm: Int = LearningRoomSchema.CONFIDENCE_GATE_PPM,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {

    fun sync(
        messages: List<LearningRoomMessage>,
        roomId: String = LearningRoomSchema.DEFAULT_ROOM_ID,
        nowMs: Long = clock(),
    ): LearningRoomSyncResult {
        val before = store.load()
        val fresh = LearningRoomCursor.fresh(messages, before)

        if (fresh.isEmpty()) {
            val quiet = before.copy(
                lastAttemptAtMs = nowMs,
                lastSuccessAtMs = nowMs,
                lastLearned = 0,
                lastSkipped = 0,
                lastError = "",
                consecutiveFailures = 0,
            )
            return if (store.save(quiet)) LearningRoomSyncResult(true, 0, 0, "", quiet)
            else LearningRoomSyncResult(false, 0, 0, "save failed", before)
        }

        var learned = 0
        var skipped = 0
        val seen = LinkedHashSet(before.seenIds)
        val learnedIds = LinkedHashSet(before.learnedIds)
        val newlyLearned = ArrayList<String>()
        val newlyLearnedEntries = ArrayList<String>()
        val newlySkipped = ArrayList<String>()

        for (msg in fresh) {
            val disposition = LearningRoomFilter.classify(msg, roomId)
            if (disposition != RoomDisposition.OWNER && disposition != RoomDisposition.TEAM) {
                skipped++
                continue
            }
            val item = when (val parsed = LearningRoomProtocol.parse(msg.body)) {
                is TeachParse.Parsed -> parsed.item
                // Rule 1: untagged text is never learned.
                TeachParse.Untagged -> { skipped++; continue }
                is TeachParse.Malformed -> { skipped++; continue }
            }
            // Rule 2: one id, once — ever. v0.7.7: dedup on the PLAIN id
            // (`@…` diagnostic suffixes are never part of the ledger).
            val plainId = LearningRoomIds.plain(item.id)
            if (plainId in seen || plainId in learnedIds) {
                skipped++
                continue
            }
            val applied = when (disposition) {
                RoomDisposition.OWNER -> applyOwner(item)
                else -> applyTeam(item)
            }
            // v0.7.6/0.7.7: the ledger gets the plain item.id only — the
            // `@0.xx(...)` diagnostic suffix never enters seenIds / learnedIds.
            seen += plainId
            if (applied.applied) {
                learnedIds += plainId
                newlyLearned += plainId
                // v0.7.7 — the report entry carries confidence and the SNN/HDC components.
                newlyLearnedEntries += LearningRoomEntry.learned(
                    plainId, applied.confidencePpm, applied.snnPpm, applied.hdcPpm,
                )
                learned++
            } else {
                // v0.7.4: an item id that was evaluated and rejected in THIS pass.
                // Duplicates (already seen/learned) are not "skipped" ids: they
                // were not re-evaluated, so the report does not list them.
                // v0.7.6/0.7.7: each rejected id carries its measured confidence,
                // reason and SNN/HDC components.
                newlySkipped += LearningRoomSkip.format(
                    plainId, applied.confidencePpm, applied.reason, applied.snnPpm, applied.hdcPpm,
                )
                skipped++
            }
        }

        val withIds = before.copy(
            seenIds = capIds(seen),
            learnedIds = capIds(learnedIds),
        )
        val advanced = LearningRoomCursor.advance(withIds, fresh)
        val next = advanced.copy(
            lastAttemptAtMs = nowMs,
            lastSuccessAtMs = nowMs,
            lastLearned = learned,
            lastSkipped = skipped,
            lastError = "",
            consecutiveFailures = 0,
            totalLearned = before.totalLearned + learned,
        )
        // Advance the cursor ONLY when the write landed. On failure the previous
        // file stays and the next sync retries the same messages.
        if (!store.save(next)) {
            return LearningRoomSyncResult(false, learned, skipped, "save failed", before)
        }
        return LearningRoomSyncResult(
            ok = true,
            learned = learned,
            skipped = skipped,
            error = "",
            state = next,
            learnedIds = capList(newlyLearned),
            learnedEntries = capList(newlyLearnedEntries),
            skippedIds = capList(newlySkipped),
        )
    }

    /** 전병헌: `USER_EXPLICIT` — apply immediately, no confidence gate. */
    private fun applyOwner(item: SynTeach): LearningRoomApply {
        val outcome = engine.withEngine {
            val s = teach(item.factText)
            if (s <= 0) return@withEngine LearningRoomApply(false, 0, LearningRoomSkip.REASON_TEACH)
            // v0.7.7 — the recall probe is diagnostic only: the owner's item is
            // kept whatever it measures (never gated, never rolled back), and the
            // numbers go into `[SYNAPSE-REPORT] learned=[id@conf(snn/hdc)]`.
            val recall = probe(item.question)
            save()
            LearningRoomApply(true, recall.confidencePpm, "", recall.snnPpm, recall.hdcPpm)
        }
        if (!outcome.applied) return outcome
        engine.markEngineMutation()
        engine.recordUserExplicit(item.question, item.factText)
        return outcome
    }

    /**
     * Team member: `TEAM_TEACH` — trial teach inside one engine section, verify
     * against the item's `check`, and keep it only when the measured confidence
     * clears the 0.65 gate. Below the gate the snapshot is restored and nothing
     * is kept.
     */
    private fun applyTeam(item: SynTeach): LearningRoomApply {
        val outcome = engine.withEngine {
            // No snapshot to roll back to: the item is not taught at all (v0.7.6: reason `teach`, 0.00).
            val blob = snapshot() ?: return@withEngine LearningRoomApply(false, 0, LearningRoomSkip.REASON_TEACH)
            val serial = teach(item.factText)
            if (serial <= 0) {
                restore(blob)
                return@withEngine LearningRoomApply(false, 0, LearningRoomSkip.REASON_TEACH)
            }
            val recall = probe(item.question)
            // v0.7.6 — keep both halves of the gate decision separately so a
            // rejected item reports which one refused it and the measured confidence.
            val confidencePpm = recall.confidencePpm
            val snnPpm = recall.snnPpm
            val hdcPpm = recall.hdcPpm
            val gatePassed = confidencePpm >= gatePpm
            val checkPassed = LearningRoomCheck.passed(item.check, item.answer, recall)
            if (gatePassed && checkPassed) {
                save()
                LearningRoomApply(true, confidencePpm, "", snnPpm, hdcPpm)
            } else {
                // Below the gate or wrong check: put the engine back in memory —
                // nothing new is ever saved, so the ungated item cannot come back on restart.
                restore(blob)
                val reason = when {
                    !gatePassed && !checkPassed -> LearningRoomSkip.REASON_BOTH
                    !gatePassed -> LearningRoomSkip.REASON_GATE
                    else -> LearningRoomSkip.REASON_CHECK
                }
                LearningRoomApply(false, confidencePpm, reason, snnPpm, hdcPpm)
            }
        }
        if (outcome.applied) engine.markEngineMutation()
        return outcome
    }

    private fun capIds(ids: LinkedHashSet<String>): List<String> =
        if (ids.size <= LearningRoomSchema.ID_CAP) ids.toList()
        else ids.toList().takeLast(LearningRoomSchema.ID_CAP)

    private fun capList(ids: List<String>): List<String> =
        if (ids.size <= LearningRoomSchema.ID_CAP) ids else ids.takeLast(LearningRoomSchema.ID_CAP)
}

// ---------------------------------------------------------------- board

/**
 * What the Lab card shows. Never carries the server key or any part of it —
 * only whether one is stored and its cleaned length (`keyLength`, v0.7.3).
 */
data class LearningRoomUiState(
    val hasKey: Boolean = false,
    val keyLength: Int = 0,
    val roomId: String = LearningRoomSchema.DEFAULT_ROOM_ID,
    val syncing: Boolean = false,
    val lastAttemptAtMs: Long = 0L,
    val lastSuccessAtMs: Long = 0L,
    val lastLearned: Int = 0,
    val lastSkipped: Int = 0,
    val totalLearned: Int = 0,
    val lastError: String = "",
    val consecutiveFailures: Int = 0,
    /** v0.7.5 — a report is waiting for the next successful POST (`보고: 대기 중`). */
    val hasPendingReport: Boolean = false,
    /** v0.7.5 — when the last report was accepted (0 = none yet). */
    val lastReportAtMs: Long = 0L,
    /** v0.7.5 — sanitized reason of the last failed report POST. */
    val lastReportError: String = "",
)

object LearningRoomBoard {

    private val _state = MutableStateFlow(LearningRoomUiState())
    val state: StateFlow<LearningRoomUiState> = _state.asStateFlow()

    fun publish(state: LearningRoomUiState) {
        _state.value = state
    }

    fun reset() {
        _state.value = LearningRoomUiState()
    }
}

// ------------------------------------------------------ tiny JSON reader

/** Minimal JSON reader shared by the room response and `learning_room.json`. */
internal object RoomJson {

    fun parse(text: String): Any? = try {
        Parser(text).parse()
    } catch (t: Throwable) {
        null
    }

    fun quote(s: String): String {
        val sb = StringBuilder(s.length + 2)
        sb.append('"')
        for (c in s) {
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

    private class Parser(private val s: String) {
        private var i = 0

        fun parse(): Any? {
            ws()
            val v = value()
            ws()
            return v
        }

        private fun ws() {
            while (i < s.length && (s[i] == ' ' || s[i] == '\t' || s[i] == '\n' || s[i] == '\r')) i++
        }

        private fun value(): Any? {
            if (i >= s.length) throw IllegalArgumentException("eof")
            return when (val c = s[i]) {
                '{' -> obj()
                '[' -> arr()
                '"' -> str()
                't' -> { lit("true"); true }
                'f' -> { lit("false"); false }
                'n' -> { lit("null"); null }
                else -> if (c == '-' || c.isDigit()) num() else throw IllegalArgumentException("value")
            }
        }

        private fun lit(word: String) {
            if (i + word.length <= s.length && s.regionMatches(i, word, 0, word.length)) i += word.length
            else throw IllegalArgumentException("literal")
        }

        private fun obj(): Map<String, Any?> {
            val out = LinkedHashMap<String, Any?>()
            i++
            ws()
            if (i < s.length && s[i] == '}') { i++; return out }
            while (i < s.length) {
                ws()
                if (s[i] != '"') throw IllegalArgumentException("key")
                val key = str()
                ws()
                if (i >= s.length || s[i] != ':') throw IllegalArgumentException("colon")
                i++
                ws()
                out[key] = value()
                ws()
                if (i >= s.length) throw IllegalArgumentException("eof")
                when (s[i]) {
                    ',' -> i++
                    '}' -> { i++; return out }
                    else -> throw IllegalArgumentException("sep")
                }
            }
            throw IllegalArgumentException("object")
        }

        private fun arr(): List<Any?> {
            val out = ArrayList<Any?>()
            i++
            ws()
            if (i < s.length && s[i] == ']') { i++; return out }
            while (i < s.length) {
                ws()
                out += value()
                ws()
                if (i >= s.length) throw IllegalArgumentException("eof")
                when (s[i]) {
                    ',' -> i++
                    ']' -> { i++; return out }
                    else -> throw IllegalArgumentException("sep")
                }
            }
            throw IllegalArgumentException("array")
        }

        private fun str(): String {
            i++
            val sb = StringBuilder()
            while (i < s.length) {
                val c = s[i++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (i >= s.length) throw IllegalArgumentException("escape")
                        when (val e = s[i++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (i + 4 > s.length) throw IllegalArgumentException("u")
                                sb.append(s.substring(i, i + 4).toInt(16).toChar())
                                i += 4
                            }
                            else -> throw IllegalArgumentException("escape")
                        }
                    }
                    else -> sb.append(c)
                }
            }
            throw IllegalArgumentException("string")
        }

        private fun num(): Number {
            val start = i
            if (s[i] == '-') i++
            while (i < s.length && s[i].isDigit()) i++
            var real = false
            if (i < s.length && s[i] == '.') {
                real = true
                i++
                while (i < s.length && s[i].isDigit()) i++
            }
            if (i < s.length && (s[i] == 'e' || s[i] == 'E')) {
                real = true
                i++
                if (i < s.length && (s[i] == '+' || s[i] == '-')) i++
                while (i < s.length && s[i].isDigit()) i++
            }
            val text = s.substring(start, i)
            return if (real) text.toDouble() else text.toLong()
        }
    }
}
