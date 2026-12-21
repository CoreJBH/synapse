package com.corejbh.synapse.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import com.corejbh.synapse.BuildConfig
import java.net.HttpURLConnection
import java.net.URL

/**
 * v0.7.1 — the phone half of the **`Synapse 학습방`** connection.
 * v0.7.2 — `bad response` diagnosed: pasted-key cleanup (quotes/newlines), explicit
 * Apps Script redirect following, and detailed key-safe failure reasons.
 * v0.7.3 — pasted-key cleanup also strips backticks, mixed quote nesting and a
 * leading `key=` / `?key=` / `&key=`; the UI state carries the cleaned key's
 * length only (`keyLength`), never the key or part of it.
 * v0.7.4 — unconditional auto sync (5-minute minimum, no idle/charging gate, plus
 * the 15-minute OS JobScheduler job in `bg/LearningRoomSyncJob.kt`) and the
 * best-effort `[SYNAPSE-REPORT]` POST after a sync that handled new items.
 * v0.7.5 — the report goes out as `who="Stein"` (Apps Script rejects an unknown
 * `who` with `HTTP 200 {"ok":false,"error":"bad who"}`), an `{"ok":false}` POST
 * body is a failure, and the report body is persisted in `pendingReport` until
 * the POST is confirmed and retried on the next sync when it failed.
 *
 * `LearningRoom.kt` is the pure protocol/filter/cursor/sync engine; this file
 * knows the phone: the app-private config (the server key lives ONLY in the
 * `synapse` prefs entered through Lab — never in source, never in the state
 * file, never in a log), the HTTP GET/POST, the `CoreWorker` engine section and
 * the single-flight manager the Lab button, `BgLearningService` and
 * `LearningRoomSyncJobService` share.
 */

/** Config keys in the app-private prefs (`PrefsKV`, MODE_PRIVATE). */
object LearningRoomConfigKeys {
    const val KEY_SERVER = "learning_room_server_key"
    const val KEY_ROOM = "learning_room_id"
}

/** HTTP GET of the Apps Script endpoint. The URL carries the key and is never logged. */
interface LearningRoomFetcher {
    fun fetch(url: String): String
}

/**
 * v0.7.4 — HTTP POST of one report JSON to the Apps Script endpoint. The JSON
 * body carries the server key (Apps Script requires it); it is never logged.
 */
interface LearningRoomPoster {
    fun post(url: String, json: String): String
}

class LearningRoomHttpException(val status: Int, val detail: String = "") :
    Exception(if (detail.isEmpty()) "http $status" else "http $status ($detail)")

/**
 * v0.7.2 — explicit redirect rules for the Apps Script GET.
 *
 * Apps Script answers `302` with a `Location` on `script.googleusercontent.com`.
 * Android's automatic follow can lose or mangle that body, so [HttpLearningRoomFetcher]
 * turns automatic following off and applies these rules itself:
 *  - only 301 / 302 / 303 / 307 / 308 are redirects;
 *  - at most [MAX_HOPS] (5) hops;
 *  - every redirect target must stay on **https** (a downgrade or any other
 *    scheme is refused); relative `Location`s are resolved against the current
 *    URL; a missing/malformed `Location` is refused.
 */
object LearningRoomRedirect {
    const val MAX_HOPS = 5

    private val CODES: Set<Int> = setOf(301, 302, 303, 307, 308)

    fun isRedirect(status: Int): Boolean = status in CODES

    /** Resolves [location] against [current]; null when missing, malformed or not https. */
    fun resolve(current: URL, location: String?): URL? {
        val text = location?.trim().orEmpty()
        if (text.isEmpty()) return null
        return try {
            val next = URL(current, text)
            if (next.protocol.equals("https", ignoreCase = true)) next else null
        } catch (t: Throwable) {
            null
        }
    }
}

class HttpLearningRoomFetcher(
    private val connectTimeoutMs: Int = 15_000,
    private val readTimeoutMs: Int = 30_000,
) : LearningRoomFetcher {

    override fun fetch(url: String): String {
        var current = URL(url)
        var hops = 0
        while (true) {
            val connection = (current.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = connectTimeoutMs
                readTimeout = readTimeoutMs
                // v0.7.2 — follow redirects explicitly (see LearningRoomRedirect).
                instanceFollowRedirects = false
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Accept-Encoding", "identity")
                setRequestProperty("User-Agent", "PickleMeetingCheck/1.0")
            }
            try {
                val status = connection.responseCode
                if (LearningRoomRedirect.isRedirect(status)) {
                    val location = connection.getHeaderField("Location")
                    if (location.isNullOrBlank()) {
                        throw LearningRoomHttpException(status, "missing location")
                    }
                    if (hops >= LearningRoomRedirect.MAX_HOPS) {
                        throw LearningRoomHttpException(status, "redirect limit")
                    }
                    val next = LearningRoomRedirect.resolve(current, location)
                        ?: throw LearningRoomHttpException(status, "insecure redirect")
                    hops++
                    current = next
                    continue
                }
                if (status != HttpURLConnection.HTTP_OK) throw LearningRoomHttpException(status)
                val bytes = connection.inputStream.use { it.readBytes() }
                if (bytes.size > MAX_RESPONSE_BYTES) throw LearningRoomHttpException(413)
                return String(bytes, Charsets.UTF_8)
            } finally {
                runCatching { connection.disconnect() }
            }
        }
    }

    companion object {
        /** The room grows; 2,400 messages is ~600 KB today. Refuse a runaway body. */
        const val MAX_RESPONSE_BYTES = 8 * 1024 * 1024
    }
}

/**
 * v0.7.4 — posts the `[SYNAPSE-REPORT]` JSON to the Apps Script web app.
 *
 * The endpoint takes the report as JSON text in the POST body (`text/plain`,
 * `{key, who, kind, body}`) — no `?key=` query. Apps Script answers a POST with
 * a 302 to `script.googleusercontent.com` once the message is stored, and
 * `HttpURLConnection` must not follow that hop, so 2xx and 3xx both mean
 * "accepted" — **unless** the body is Apps Script's JSON error, which comes back
 * with **HTTP 200**: `{"ok":false,"error":"bad who"}`. v0.7.5 checks the body
 * with [LearningRoomReport.parsePostResponse] and throws
 * [LearningRoomHttpException] (status, sanitized server error) for `"ok":false`,
 * so a rejected post is a failure and stays in `pendingReport`. An empty body or
 * an HTML redirect page stays a success. Neither the key nor the body is ever
 * logged.
 */
class HttpLearningRoomPoster(
    private val connectTimeoutMs: Int = 15_000,
    private val readTimeoutMs: Int = 30_000,
) : LearningRoomPoster {

    override fun post(url: String, json: String): String {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            instanceFollowRedirects = false
            setRequestProperty("Content-Type", "text/plain; charset=utf-8")
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", "PickleMeetingCheck/1.0")
        }
        try {
            val bytes = json.toByteArray(Charsets.UTF_8)
            connection.outputStream.use { out ->
                out.write(bytes)
                out.flush()
            }
            val status = connection.responseCode
            if (status !in 200..399) throw LearningRoomHttpException(status)
            val stream = connection.inputStreamOrNull()
            val response = stream?.use { it.readBytes() } ?: ByteArray(0)
            if (response.size > MAX_RESPONSE_BYTES) throw LearningRoomHttpException(413)
            val body = String(response, Charsets.UTF_8)
            // v0.7.5 — Apps Script answers a rejected post with HTTP 200
            // {"ok":false,"error":"bad who"}; the sanitized server error is the
            // detail (never the key, the URL or the request body).
            val parsed = LearningRoomReport.parsePostResponse(body)
            if (parsed is LearningRoomPostParse.Rejected) {
                throw LearningRoomHttpException(status, parsed.error)
            }
            return body
        } finally {
            runCatching { connection.disconnect() }
        }
    }

    private fun HttpURLConnection.inputStreamOrNull(): java.io.InputStream? =
        runCatching { inputStream }.getOrNull() ?: runCatching { errorStream }.getOrNull()

    companion object {
        const val MAX_RESPONSE_BYTES = 8 * 1024 * 1024
    }
}

/**
 * v0.7.2 — a pasted server key can arrive wrapped in quotes or with newlines,
 * spaces or a BOM (copied from a chat bubble, a JSON string, a multi-line note).
 * v0.7.3 — backticks (code spans), mixed quote nesting and a leading `key=`,
 * `?key=` or `&key=` (a pasted URL or query fragment) are cleaned too.
 *
 * The Apps Script key never contains whitespace, quotes or backticks, so all
 * whitespace (including `\r` / `\n`) is removed, matching surrounding pairs of
 * `"…"`, `'…'` or `` `…` `` are unwrapped repeatedly (mixed nesting included),
 * a leading `key=` / `?key=` / `&key=` is stripped case-insensitively, and the
 * quote unwrap runs again until nothing changes. Applied both when saving and
 * when reading, so a key stored by an older version with stray wrappers is
 * fixed without re-entering it.
 */
internal fun sanitizeServerKey(raw: String): String {
    var s = raw.replace("\uFEFF", "").filterNot { it.isWhitespace() }
    while (true) {
        val before = s
        while (s.length >= 2 && s.first() == s.last() && isKeyQuote(s.first())) {
            s = s.substring(1, s.length - 1)
        }
        s = stripKeyPrefix(s)
        if (s == before) return s
    }
}

private fun isKeyQuote(c: Char): Boolean = c == '"' || c == '\'' || c == '`'

private fun stripKeyPrefix(s: String): String {
    for (prefix in KEY_PREFIXES) {
        if (s.regionMatches(0, prefix, 0, prefix.length, ignoreCase = true)) {
            return s.substring(prefix.length)
        }
    }
    return s
}

private val KEY_PREFIXES = listOf("?key=", "&key=", "key=")

/**
 * `CoreWorker` adapter: one locked engine section per applied item so a
 * TEAM_TEACH trial rollback can never undo a concurrent learning cycle.
 */
class SynapseLearningRoomEngine(
    private val worker: CoreWorker,
    private val teacher: TeacherBridge,
) : LearningRoomEngine {

    private fun <T> onWorker(block: (SynapseCore) -> T): T =
        if (worker.onCoreThread) block(worker.core)
        else runBlocking { worker.withCore(block) }

    private inner class Session(private val core: SynapseCore) : LearningRoomEngineSession {
        override fun snapshot(): ByteArray? = core.snapshotState()
        override fun restore(blob: ByteArray): Boolean = core.restoreState(blob)

        override fun teach(text: String): Int = core.teach(text)

        override fun save() {
            core.save()
        }

        override fun probe(cue: String): RoomRecall {
            val score = core.recall(cue)
            val serial = core.lastSerial()
            val snnLabel = if (serial > 0) core.memoryLabel(serial - 1) else ""
            val tier = core.hdcLastTier()
            val maxPpm = core.hdcLastMaxPpm()
            val hdcMatch = tier > 0 && maxPpm >= LearningRoomSchema.HDC_MATCH_PPM
            val hdcLabel = if (hdcMatch) core.hdcMatchLabel() else ""
            val snn = core.lastSnnPpm()
            val hdc = core.lastHdcPpm()
            // v0.7.7 — the logged SNN/HDC components must agree with the
            // confidence rule: when the SNN term is 0 (no assembly evidence)
            // the effective HDC value is the stronger of the recall score and
            // the 2-tier HDC match, never 0.55*hdc, so a higher-HDC item can
            // never be scored below a lower-HDC one.
            val snnPpm: Int
            val hdcPpm: Int
            when {
                serial > 0 -> {
                    snnPpm = snn
                    hdcPpm = if (snn == 0) maxOf(score, if (hdcMatch) maxPpm else 0) else hdc
                }
                else -> {
                    snnPpm = 0
                    hdcPpm = if (hdcMatch) maxPpm else hdc
                }
            }
            return RoomRecall(
                serial = serial,
                scorePpm = score,
                label = snnLabel.ifBlank { hdcLabel },
                hdcTier = tier,
                hdcMaxPpm = maxPpm,
                snnPpm = snnPpm,
                hdcPpm = hdcPpm,
            )
        }
    }

    override fun <T> withEngine(block: LearningRoomEngineSession.() -> T): T =
        onWorker { core -> Session(core).block() }

    override fun recordUserExplicit(topic: String, text: String) {
        runCatching { teacher.recordUserFact(topic, text) }
    }

    override fun markEngineMutation() {
        runCatching { teacher.markEngineMutation() }
    }
}

/**
 * The `Synapse 학습방` manager: config, single-flight sync, manual + background.
 *
 * `syncNow()` is the Lab `학습방 동기화` button (manual — ignores the schedule).
 * `maybeBackgroundSync(charging, idle)` is offered by `BgLearningService` at the
 * end of a Wake-Sleep cycle, by `LearningRoomSyncJobService` (OS 15-minute job)
 * and once in `SynapseApplication.onCreate()`: since v0.7.4 the decision only
 * needs a stored key and the 5-minute minimum (plus the exponential backoff
 * after a failure) — screen state and charging no longer gate it.
 */
class LearningRoomManager(
    private val kv: KVStore,
    private val store: LearningRoomStore,
    private val syncer: LearningRoomSyncer,
    private val fetcher: LearningRoomFetcher,
    private val scope: CoroutineScope,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val poster: LearningRoomPoster = NoopPoster,
    private val deviceShortId: () -> String = { "" },
    private val onKeyStateChanged: (Boolean) -> Unit = {},
) {

    /** Default for tests/older callers: no report is posted. */
    private object NoopPoster : LearningRoomPoster {
        override fun post(url: String, json: String): String = ""
    }

    private val gate = Any()
    private var running = false

    val serverKey: String
        get() = sanitizeServerKey(kv.getString(LearningRoomConfigKeys.KEY_SERVER).orEmpty())

    val hasKey: Boolean get() = serverKey.isNotEmpty()

    val roomId: String
        get() = LearningRoomSchema.validRoomId(kv.getString(LearningRoomConfigKeys.KEY_ROOM).orEmpty())
            ?: LearningRoomSchema.DEFAULT_ROOM_ID

    init {
        publish(syncing = false)
    }

    /** Lab: write the key into the app-private prefs. Never logged, never echoed back. */
    fun saveServerKey(raw: String) {
        kv.putString(LearningRoomConfigKeys.KEY_SERVER, sanitizeServerKey(raw))
        // v0.7.4: a stored key registers the 15-minute OS JobScheduler job (and
        // removing it cancels the job) — the job survives the app being closed.
        runCatching { onKeyStateChanged(hasKey) }
        publish(syncing = false)
    }

    fun clearServerKey() {
        kv.putString(LearningRoomConfigKeys.KEY_SERVER, "")
        runCatching { onKeyStateChanged(false) }
        publish(syncing = false)
    }

    /** Lab: room ID; anything that is not a short opaque token is refused (default stays). */
    fun saveRoomId(raw: String) {
        val id = LearningRoomSchema.validRoomId(raw) ?: return
        kv.putString(LearningRoomConfigKeys.KEY_ROOM, id)
        publish(syncing = false)
    }

    /** The Lab `학습방 동기화` button: manual, single-flight, ignores schedule/idle/backoff. */
    fun syncNow(): Job? = startSync()

    /** BgLearningService / JobService / app start: 5-minute minimum + backoff, key is the only gate. */
    fun maybeBackgroundSync(charging: Boolean, idle: Boolean): Job? {
        val decision = LearningRoomScheduler.decision(store.load(), clock(), charging, idle, hasKey)
        if (!decision.run) return null
        return startSync()
    }

    private fun publish(syncing: Boolean) {
        LearningRoomBoard.publish(uiOf(store.load(), syncing))
    }

    private fun uiOf(st: LearningRoomState, syncing: Boolean) = LearningRoomUiState(
        hasKey = hasKey,
        keyLength = serverKey.length,
        roomId = roomId,
        syncing = syncing,
        lastAttemptAtMs = st.lastAttemptAtMs,
        lastSuccessAtMs = st.lastSuccessAtMs,
        lastLearned = st.lastLearned,
        lastSkipped = st.lastSkipped,
        totalLearned = st.totalLearned,
        lastError = st.lastError,
        consecutiveFailures = st.consecutiveFailures,
        hasPendingReport = st.pendingReport.isNotEmpty(),
        lastReportAtMs = st.lastReportAtMs,
        lastReportError = st.lastReportError,
    )

    private fun startSync(): Job? {
        synchronized(gate) {
            if (running) return null
            running = true
        }
        publish(syncing = true)
        return scope.launch(Dispatchers.IO) {
            try {
                runCatching { syncOnce() }
            } finally {
                synchronized(gate) { running = false }
                publish(syncing = false)
            }
        }
    }

    /** One sync. Neither the key nor the URL ever reaches the state file or an error string. */
    private fun syncOnce() {
        val now = clock()
        val key = serverKey
        if (key.isEmpty()) {
            store.recordFailure(now, "server key not set")
            return
        }
        val raw = try {
            fetcher.fetch(LearningRoomSchema.buildUrl(key))
        } catch (t: Throwable) {
            // Sanitized on purpose: an exception message could carry the URL (and its key).
            store.recordFailure(now, describeError(t))
            return
        }
        val messages = when (val parsed = LearningRoomResponse.parseDetailed(raw)) {
            is LearningRoomParse.Ok -> parsed.messages
            is LearningRoomParse.Failed -> {
                store.recordFailure(now, parsed.reason)
                return
            }
        }
        val result = syncer.sync(messages, roomId, now)
        if (!result.ok) {
            // The syncer left the cursor where it was; count the failure for the backoff.
            store.recordFailure(now, result.error.ifEmpty { "sync failed" })
            return
        }
        // v0.7.5 — the report body is built and SAVED into `pendingReport` first
        // (to learning_room.json, before any network call), then posted. A failed
        // POST keeps it for the next sync; a confirmed POST clears it so it can
        // never be posted twice.
        val pending = pendingReportFor(result)
        if (pending != null) {
            store.save(result.state.copy(pendingReport = pending))
        }
        postPendingReport(key)
    }

    /**
     * v0.7.5 — what (if anything) becomes the new `pendingReport` after [result]:
     *  - new learned/skipped ids in this pass → a fresh report (on a phone that has
     *    never had a report accepted, `learned=[…]` lists all learned ids so the
     *    room sees everything the phone holds, not only the last batch; a new
     *    batch supersedes an older unsent body — its `total` is cumulative);
     *  - no new ids, but `totalLearned > 0 && lastReportAtMs == 0L && pendingReport.isEmpty()`
     *    (e.g. 0.7.4 learned 16 items and its report never landed, then the phone
     *    updated to 0.7.5) → one initial report with the current `totalLearned`
     *    and `learnedIds`;
     *  - otherwise null: an existing `pendingReport` is kept untouched for retry.
     */
    private fun pendingReportFor(result: LearningRoomSyncResult): String? {
        val st = result.state
        // v0.7.7 — learned entries are formatted `id@conf(snn/hdc)` in result.learnedEntries
        // while the ledger (`st.learnedIds`) stays plain.
        val hasNew = result.learnedEntries.isNotEmpty() || result.skippedIds.isNotEmpty()
        val neverReported = st.lastReportAtMs == 0L
        return when {
            hasNew -> {
                val learned = if (neverReported) {
                    // First accepted report on this phone: list every learned id; the
                    // ones kept in this pass carry their measured components, older
                    // ledger ids (no measurement) stay plain.
                    val byPlain = result.learnedEntries.associateBy { LearningRoomIds.plain(it) }
                    st.learnedIds.map { id -> byPlain[LearningRoomIds.plain(id)] ?: LearningRoomIds.plain(id) }
                } else {
                    result.learnedEntries
                }
                LearningRoomReport.body(
                    deviceShortId = deviceShortId(),
                    versionName = BuildConfig.VERSION_NAME,
                    total = st.totalLearned,
                    learnedIds = learned,
                    skippedIds = result.skippedIds,
                )
            }
            st.pendingReport.isEmpty() && neverReported && st.totalLearned > 0 ->
                LearningRoomReport.body(
                    deviceShortId = deviceShortId(),
                    versionName = BuildConfig.VERSION_NAME,
                    total = st.totalLearned,
                    learnedIds = st.learnedIds.map(LearningRoomIds::plain),
                    skippedIds = emptyList(),
                )
            else -> null
        }
    }

    /**
     * v0.7.5 — posts the stored `pendingReport` (retried on every sync while it is
     * non-empty, even when the sync brought no new messages). Accepted → the
     * report is cleared, `lastReportAtMs` set and `lastReportError` cleared.
     * Failed → the report stays pending and only `lastReportError` (sanitized) is
     * recorded: the sync itself succeeded, so `lastError`, `consecutiveFailures`
     * and the sync backoff are NOT touched. The key is never logged or stored.
     */
    private fun postPendingReport(key: String) {
        val st = store.load()
        val body = st.pendingReport
        if (body.isEmpty()) return
        try {
            poster.post(
                LearningRoomSchema.ENDPOINT,
                LearningRoomReport.payload(key, roomId, body),
            )
        } catch (t: Throwable) {
            store.save(st.copy(lastReportError = describeError(t)))
            return
        }
        val doneAt = clock()
        store.save(store.load().copy(pendingReport = "", lastReportAtMs = doneAt, lastReportError = ""))
    }

    private fun describeError(t: Throwable): String = when (t) {
        is LearningRoomHttpException ->
            if (t.detail.isEmpty()) "http ${t.status}" else "http ${t.status} (${t.detail})"
        else -> "io: ${t.javaClass.simpleName}"
    }
}
