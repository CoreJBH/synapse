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

class LearningRoomHttpException(val status: Int) : Exception("http $status")

class HttpLearningRoomFetcher(
    private val connectTimeoutMs: Int = 15_000,
    private val readTimeoutMs: Int = 30_000,
) : LearningRoomFetcher {

    override fun fetch(url: String): String {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            instanceFollowRedirects = true
            setRequestProperty("Accept", "application/json")
            setRequestProperty("Accept-Encoding", "identity")
            setRequestProperty("User-Agent", "PickleMeetingCheck/1.0")
        }
        try {
            val status = connection.responseCode
            if (status != HttpURLConnection.HTTP_OK) throw LearningRoomHttpException(status)
            val bytes = connection.inputStream.use { it.readBytes() }
            if (bytes.size > MAX_RESPONSE_BYTES) throw LearningRoomHttpException(413)
            return String(bytes, Charsets.UTF_8)
        } finally {
            runCatching { connection.disconnect() }
        }
    }

    companion object {
        /** The room grows; 2,400 messages is ~600 KB today. Refuse a runaway body. */
        const val MAX_RESPONSE_BYTES = 8 * 1024 * 1024
    }
}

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
        get() = kv.getString(LearningRoomConfigKeys.KEY_SERVER)?.trim().orEmpty()

    val hasKey: Boolean get() = serverKey.isNotEmpty()

    val roomId: String
        get() = LearningRoomSchema.validRoomId(kv.getString(LearningRoomConfigKeys.KEY_ROOM).orEmpty())
            ?: LearningRoomSchema.DEFAULT_ROOM_ID

    init {
        publish(syncing = false)
    }

    /** Lab: write the key into the app-private prefs. Never logged, never echoed back. */
    fun saveServerKey(raw: String) {
        kv.putString(LearningRoomConfigKeys.KEY_SERVER, raw.trim())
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
        val messages = LearningRoomResponse.parse(raw)
        if (messages == null) {
            store.recordFailure(now, "bad response")
            return
        }
        val result = syncer.sync(messages, roomId, now)
        if (!result.ok) {
            // The syncer left the cursor where it was; count the failure for the backoff.
            store.recordFailure(now, result.error.ifEmpty { "sync failed" })
        }
    }

    private fun describeError(t: Throwable): String = when (t) {
        is LearningRoomHttpException -> "http ${t.status}"
        else -> "io: ${t.javaClass.simpleName}"
    }
}
