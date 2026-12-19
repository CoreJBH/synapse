package com.corejbh.synapse.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.net.HttpURLConnection
import java.net.URL

/**
 * v0.7.1 — the phone half of the **`Synapse 학습방`** connection.
 * v0.7.2 — `bad response` diagnosed: pasted-key cleanup (quotes/newlines), explicit
 * Apps Script redirect following, and detailed key-safe failure reasons.
 * v0.7.3 — pasted-key cleanup also strips backticks, mixed quote nesting and a
 * leading `key=` / `?key=` / `&key=`; the UI state carries the cleaned key's
 * length only (`keyLength`), never the key or part of it.
 *
 * `LearningRoom.kt` is the pure protocol/filter/cursor/sync engine; this file
 * knows the phone: the app-private config (the server key lives ONLY in the
 * `synapse` prefs entered through Lab — never in source, never in the state
 * file, never in a log), the HTTP GET, the `CoreWorker` engine section and the
 * single-flight manager the Lab button and `BgLearningService` share.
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
            val hdcLabel = if (tier > 0 && maxPpm >= LearningRoomSchema.HDC_MATCH_PPM) core.hdcMatchLabel() else ""
            return RoomRecall(
                serial = serial,
                scorePpm = score,
                label = snnLabel.ifBlank { hdcLabel },
                hdcTier = tier,
                hdcMaxPpm = maxPpm,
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
 * end of a Wake-Sleep cycle: unchanged 15-minute minimum, idle (`!screenOn`) or
 * charging, and the exponential backoff after a failure.
 */
class LearningRoomManager(
    private val kv: KVStore,
    private val store: LearningRoomStore,
    private val syncer: LearningRoomSyncer,
    private val fetcher: LearningRoomFetcher,
    private val scope: CoroutineScope,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {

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
        publish(syncing = false)
    }

    fun clearServerKey() {
        kv.putString(LearningRoomConfigKeys.KEY_SERVER, "")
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

    /** BgLearningService: idle or charging + 15-minute minimum + exponential backoff. */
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
        }
    }

    private fun describeError(t: Throwable): String = when (t) {
        is LearningRoomHttpException ->
            if (t.detail.isEmpty()) "http ${t.status}" else "http ${t.status} (${t.detail})"
        else -> "io: ${t.javaClass.simpleName}"
    }
}
