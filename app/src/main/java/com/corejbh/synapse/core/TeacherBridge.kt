package com.corejbh.synapse.core

import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference

/**
 * Stage B — on-device teacher bridge.
 *
 * A small local teacher (a quantised Qwen through `llama.cpp` later, or the
 * deterministic [RuleBasedTeacher] shipped today) may judge what Synapse just
 * predicted. It never gets to teach directly: every answer goes through
 *
 *   1. a **frozen `before` snapshot** — Synapse's prediction is recorded before
 *      the teacher is asked, so "what did the teacher improve?" can be answered
 *      later without asking the engine again;
 *   2. a **queue of genuine uncertainties** — novel or low-confidence cases, or
 *      the post-turn / idle-charging batch, never every simulation step;
 *   3. a **strict verdict** ([TeacherVerdictParser]) with exactly five fields;
 *   4. three safety gates — confidence `< 0.65` goes to [QuarantineStore] only,
 *      a `USER_EXPLICIT` fact can never be overwritten, and teacher text is
 *      always stored under [OriginTag.TEACHER_HINT] (never as a fact);
 *   5. a journal, so one batch can be rolled back — store and engine state both.
 *
 * Everything in this file is pure Kotlin: no Android, no native call, no clock
 * of its own. `TeacherBridgeTest` drives exactly the object the phone runs.
 */

/** Why a case was offered to the teacher. */
enum class OfferReason {
    /** Only a novel or uncertain prediction is worth a teacher's time. */
    AUTO,

    /** A chat turn just finished: judge it in the next batch. */
    POST_TURN,

    /** Idle / charging (Wake-Sleep): the whole queue is judged in one go. */
    IDLE_CHARGING,
}

/** A topic key: normalised, bounded, so two wordings of one fact meet. */
object TeacherKeys {
    fun of(text: String): String {
        val normalised = text.trim()
            .lowercase(Locale.ROOT)
            .replace(Regex("\\s+"), " ")
        return if (normalised.length <= 96) normalised else normalised.take(96)
    }
}

/**
 * Synapse's answer **before** the teacher was asked. Immutable on purpose: the
 * case carries a copy, so nothing the engine does later can rewrite history.
 */
data class BeforeSnapshot(
    val prompt: String,
    val topic: String,
    val prediction: String,
    val serial: Int,
    val scorePpm: Int,
    val tier: Int,
    val novel: Boolean,
    val uncertain: Boolean,
    val capturedAtMs: Long,
    /** v0.6.8 — the LifeHD WM/LTM label the recall matched, when the cosine cleared
     *  `kHdcMatchPpm`; Chat quotes it when the SNN recall did not match. */
    val hdcLabel: String = "",
    /** v0.6.8 — the LifeHD best cosine in ppm (gates `hdcLabel`: `query` reports a
     *  tier for any slot, even below the 0.30 match threshold). */
    val hdcMaxPpm: Int = 0,
)

/** One queued question for the teacher, snapshot already frozen. */
data class TeacherCase(
    val id: Long,
    val reason: OfferReason,
    val before: BeforeSnapshot,
    /** What the case is *about*, when the caller knows (background fact, replay). */
    val reference: String,
    val createdAtMs: Long,
)

/** What the bridge needs from the device. [SynapseCore] is adapted in `AndroidTeacher.kt`. */
interface TeacherCoreApi {
    fun captureSnapshot(prompt: String, topic: String): BeforeSnapshot

    /**
     * Promote a correction into the real memory (teach + HDC remember).
     * Returns the memory serial, or -1 when the engine refused (learning off).
     */
    fun applyCorrection(text: String): Int

    /** Whole-engine checkpoint before a batch, so a rollback can undo the teaching. */
    fun captureEngineState(): ByteArray? = null
    fun restoreEngineState(bytes: ByteArray): Boolean = false

    /** One durable checkpoint after a batch. */
    fun flush() {}
}

/** A teacher. Returns **raw JSON text**, so the parser is exercised in production too. */
interface TeacherEngine {
    val name: String
    fun judge(case: TeacherCase): String

    /**
     * What the engine knows about the answer it just gave, for calibration.
     *
     * null means "no signal" (the deterministic teacher, or a call that failed),
     * which [ConfidenceCalibrator] treats as absent rather than as confidence 0.
     * Only valid for the most recent [judge] on this engine — [TeacherBridge.drain]
     * reads it immediately, in the same call.
     */
    fun lastSignal(): TeacherSignal? = null
}

/**
 * The deterministic on-device fallback teacher.
 *
 * It has no world knowledge and cannot invent a fact: it can only restate the
 * `reference` it was handed, approve a confident match, or say UNCERTAIN. That
 * is enough to prove the bridge end-to-end on a phone today, and it is the bar a
 * small local LLM must not fall below when it is plugged in.
 */
class RuleBasedTeacher(
    private val passConfidencePpm: Int = 720_000,
    private val correctConfidencePpm: Int = 680_000,
    private val uncertainConfidencePpm: Int = 480_000,
) : TeacherEngine {

    override val name: String = "rule-based-device"

    override fun judge(case: TeacherCase): String {
        val b = case.before
        val reference = case.reference.trim()
        val verdict = when {
            reference.isEmpty() && (b.uncertain || b.novel) ->
                TeacherVerdict(TeacherVerdictKind.UNCERTAIN, "", 0, uncertainConfidencePpm, OriginTag.TEACHER_QUARANTINE)

            reference.isNotEmpty() && b.uncertain ->
                TeacherVerdict(TeacherVerdictKind.CORRECT, reference, 180_000, correctConfidencePpm, OriginTag.TEACHER_HINT)

            reference.isNotEmpty() && b.novel ->
                TeacherVerdict(TeacherVerdictKind.CORRECT, reference, 250_000, correctConfidencePpm, OriginTag.TEACHER_HINT)

            reference.isNotEmpty() && b.prediction.isNotBlank() &&
                TeacherKeys.of(reference) != TeacherKeys.of(b.prediction) ->
                TeacherVerdict(TeacherVerdictKind.CORRECT, reference, 150_000, correctConfidencePpm, OriginTag.TEACHER_HINT)

            b.prediction.isNotBlank() ->
                TeacherVerdict(TeacherVerdictKind.PASS, "", 120_000, passConfidencePpm, OriginTag.TEACHER_HINT)

            else ->
                TeacherVerdict(TeacherVerdictKind.UNCERTAIN, "", 0, uncertainConfidencePpm, OriginTag.TEACHER_QUARANTINE)
        }
        return TeacherVerdictJson.encode(verdict)
    }
}

/**
 * The batch queue. Bounded, deduplicated by topic, FIFO.
 *
 * A duplicate keeps the **earlier** case: its `before` snapshot is the oldest
 * honest record of what Synapse believed, which is the whole point of pinning.
 */
class TeacherQueue(val capacity: Int = 64) {

    private val items = ArrayDeque<TeacherCase>()
    var duplicates: Int = 0
        private set
    var droppedFull: Int = 0
        private set

    @Synchronized
    fun offer(case: TeacherCase): Boolean {
        if (items.any { it.before.topic == case.before.topic }) {
            duplicates++
            return false
        }
        if (items.size >= capacity) {
            // Drop the new case, not a queued one: the queued case already has a
            // frozen `before` and may be the only record of an early uncertainty.
            droppedFull++
            return false
        }
        items.addLast(case)
        return true
    }

    @Synchronized
    fun take(limit: Int): List<TeacherCase> {
        val out = ArrayList<TeacherCase>(minOf(limit, items.size))
        while (out.size < limit && items.isNotEmpty()) out.add(items.removeFirst())
        return out
    }

    @Synchronized
    fun peek(): List<TeacherCase> = items.toList()

    /**
     * v0.6.7 — put a taken batch back when a drain is cancelled mid-judge
     * (a user Pause/Stop or an Auto Run taking the card). Cases go back to the
     * front in their original order; a topic that already waits again keeps the
     * newer case, exactly as [offer] keeps the earlier one.
     */
    @Synchronized
    fun requeue(cases: List<TeacherCase>) {
        for (case in cases.asReversed()) {
            if (items.any { it.before.topic == case.before.topic }) continue
            if (items.size >= capacity) {
                droppedFull++
                continue
            }
            items.addFirst(case)
        }
    }

    @Synchronized
    fun clear() = items.clear()

    @Synchronized
    fun size(): Int = items.size
}

/** One fact, as the bridge currently believes it. Exactly one origin per topic. */
data class TeacherMemory(
    val topic: String,
    val text: String,
    val originTag: OriginTag,
    val confidencePpm: Int,
    val rewardPpm: Int,
    val updatedAtMs: Long,
    val serial: Int = -1,
)

/** Teacher output that never became a fact. Kept for inspection, never recalled. */
data class TeacherQuarantineEntry(
    val topic: String,
    val text: String,
    val reason: String,
    val confidencePpm: Int,
    val rewardPpm: Int,
    val atMs: Long,
    val raw: String,
)

/** One applied store mutation, with what the topic looked like before it. */
data class TeacherJournalEntry(
    val batchId: Long,
    val topic: String,
    val before: TeacherMemory?,
    val after: TeacherMemory,
)

/** What the bridge has done, cumulative since the first answer. */
class TeacherCounters {
    var offered: Int = 0
    var enqueued: Int = 0
    var skipped: Int = 0
    var judged: Int = 0
    var applied: Int = 0
    var quarantined: Int = 0
    var blockedUser: Int = 0
    var rejected: Int = 0
    var reinforced: Int = 0
    var rolledBack: Int = 0
    var parseFailures: Int = 0
}

/** `put` answer: was it stored, and what was there before. */
data class PutResult(val stored: Boolean, val previous: TeacherMemory?)

/**
 * The fact store the bridge owns.
 *
 * **One origin per topic.** [OriginTag.USER_EXPLICIT] is absolute: nothing but
 * another user statement replaces it (the refusal is inside [put], so a bug in
 * the bridge cannot overwrite it either). Teacher text always lands as
 * [OriginTag.TEACHER_HINT]; a superseded fact survives in the journal.
 *
 * Persisted through [KVStore] so a restart keeps every fact, its tag, the
 * enabled switch and the counters.
 */
class TeacherMemoryStore(private val kv: KVStore? = null) {

    private val items = LinkedHashMap<String, TeacherMemory>()
    private val journal = ArrayDeque<TeacherJournalEntry>()
    val counters = TeacherCounters()

    var enabled: Boolean = false
        private set

    init {
        load()
    }

    @Synchronized
    fun put(item: TeacherMemory): PutResult {
        val previous = items[item.topic]
        if (previous != null &&
            previous.originTag == OriginTag.USER_EXPLICIT &&
            item.originTag != OriginTag.USER_EXPLICIT
        ) {
            return PutResult(stored = false, previous = previous)
        }
        items[item.topic] = item
        trim(keep = item.topic)
        return PutResult(stored = true, previous = previous)
    }

    /** A user statement may replace a user fact; it never meets [put]'s refusal. */
    @Synchronized
    fun putUserExplicit(topic: String, text: String, atMs: Long, confidencePpm: Int = 1_000_000): PutResult {
        val previous = items[topic]
        items[topic] = TeacherMemory(
            topic = topic,
            text = text,
            originTag = OriginTag.USER_EXPLICIT,
            confidencePpm = confidencePpm,
            rewardPpm = previous?.rewardPpm ?: 0,
            updatedAtMs = atMs,
        )
        trim(keep = topic)
        return PutResult(stored = true, previous = previous)
    }

    @Synchronized
    fun putSynapseMemory(topic: String, text: String, atMs: Long, confidencePpm: Int, serial: Int): PutResult {
        val previous = items[topic]
        if (previous?.originTag == OriginTag.USER_EXPLICIT) return PutResult(stored = false, previous = previous)
        items[topic] = TeacherMemory(
            topic = topic,
            text = text,
            originTag = OriginTag.SYNAPSE_MEMORY,
            confidencePpm = confidencePpm,
            rewardPpm = previous?.rewardPpm ?: 0,
            updatedAtMs = atMs,
            serial = serial,
        )
        trim(keep = topic)
        return PutResult(stored = true, previous = previous)
    }

    /**
     * Keep the store bounded. A chat turn registers one user fact, so an
     * unbounded map would grow with every conversation: past [MAX_ITEMS] the
     * oldest non-user item goes first (a teacher hint is the cheapest to lose),
     * and only if the store is all user facts does the oldest user fact go — it
     * is re-registered the next time the user says it.
     */
    private fun trim(keep: String) {
        if (items.size <= MAX_ITEMS) return
        var overflow = items.size - MAX_ITEMS
        val droppable = items.values
            .filter { it.originTag != OriginTag.USER_EXPLICIT && it.topic != keep }
            .sortedBy { it.updatedAtMs }
        for (m in droppable) {
            if (overflow <= 0) break
            items.remove(m.topic)
            overflow--
        }
        if (overflow > 0) {
            items.values
                .filter { it.topic != keep }
                .sortedBy { it.updatedAtMs }
                .take(overflow)
                .forEach { items.remove(it.topic) }
        }
    }

    @Synchronized
    fun remove(topic: String): TeacherMemory? = items.remove(topic)

    @Synchronized
    fun get(topic: String): TeacherMemory? = items[topic]

    @Synchronized
    fun all(): List<TeacherMemory> = items.values.toList()

    @Synchronized
    fun size(): Int = items.size

    @Synchronized
    fun setEnabled(value: Boolean) {
        enabled = value
    }

    @Synchronized
    fun addJournal(entry: TeacherJournalEntry) {
        journal.addLast(entry)
        while (journal.size > JOURNAL_CAP) journal.removeFirst()
    }

    @Synchronized
    fun journalFor(batchId: Long): List<TeacherJournalEntry> = journal.filter { it.batchId == batchId }

    // ------------------------------------------------------------ persistence
    @Synchronized
    fun save() {
        val target = kv ?: return
        val sb = StringBuilder("v1\n")
        sb.append("E\t").append(if (enabled) 1 else 0).append('\n')
        sb.append("C\t")
            .append(counters.offered).append('\t')
            .append(counters.enqueued).append('\t')
            .append(counters.skipped).append('\t')
            .append(counters.judged).append('\t')
            .append(counters.applied).append('\t')
            .append(counters.quarantined).append('\t')
            .append(counters.blockedUser).append('\t')
            .append(counters.rejected).append('\t')
            .append(counters.reinforced).append('\t')
            .append(counters.rolledBack).append('\t')
            .append(counters.parseFailures).append('\n')
        for (m in items.values) {
            sb.append("M\t").append(escape(m.topic)).append('\t')
                .append(m.originTag.name).append('\t')
                .append(m.confidencePpm).append('\t')
                .append(m.rewardPpm).append('\t')
                .append(m.updatedAtMs).append('\t')
                .append(m.serial).append('\t')
                .append(escape(m.text)).append('\n')
        }
        target.putString(KEY, sb.toString())
    }

    private fun load() {
        val raw = kv?.getString(KEY) ?: return
        if (!raw.startsWith("v1\n")) return
        try {
            for (line in raw.substring(3).split('\n')) {
                if (line.isEmpty()) continue
                val p = line.split('\t')
                when (p[0]) {
                    "E" -> enabled = p.getOrNull(1) == "1"
                    "C" -> if (p.size >= 12) {
                        counters.offered = p[1].toIntOrNull() ?: 0
                        counters.enqueued = p[2].toIntOrNull() ?: 0
                        counters.skipped = p[3].toIntOrNull() ?: 0
                        counters.judged = p[4].toIntOrNull() ?: 0
                        counters.applied = p[5].toIntOrNull() ?: 0
                        counters.quarantined = p[6].toIntOrNull() ?: 0
                        counters.blockedUser = p[7].toIntOrNull() ?: 0
                        counters.rejected = p[8].toIntOrNull() ?: 0
                        counters.reinforced = p[9].toIntOrNull() ?: 0
                        counters.rolledBack = p[10].toIntOrNull() ?: 0
                        counters.parseFailures = p[11].toIntOrNull() ?: 0
                    }
                    "M" -> if (p.size >= 8) {
                        val tag = runCatching { OriginTag.valueOf(p[2]) }.getOrNull() ?: continue
                        val m = TeacherMemory(
                            topic = unescape(p[1]),
                            text = unescape(p[7]),
                            originTag = tag,
                            confidencePpm = p[3].toIntOrNull() ?: 0,
                            rewardPpm = p[4].toIntOrNull() ?: 0,
                            updatedAtMs = p[5].toLongOrNull() ?: 0L,
                            serial = p[6].toIntOrNull() ?: -1,
                        )
                        items[m.topic] = m
                    }
                }
            }
        } catch (t: Throwable) {
            // A torn store must not take the app down: keep what parsed.
        }
    }

    private fun escape(text: String): String =
        text.replace("\\", "\\\\").replace("\n", "\\n").replace("\t", "\\t").replace("\r", "\\r")

    private fun unescape(text: String): String {
        val sb = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c == '\\' && i + 1 < text.length) {
                when (text[i + 1]) {
                    'n' -> { sb.append('\n'); i += 2 }
                    't' -> { sb.append('\t'); i += 2 }
                    'r' -> { sb.append('\r'); i += 2 }
                    '\\' -> { sb.append('\\'); i += 2 }
                    else -> { sb.append(c); i++ }
                }
            } else {
                sb.append(c)
                i++
            }
        }
        return sb.toString()
    }

    companion object {
        private const val KEY = "synapse.teacher.v1"
        private const val JOURNAL_CAP = 256
        private const val MAX_ITEMS = 512
    }
}

/**
 * The quarantine buffer: teacher output that was **not** promoted — low
 * confidence, UNCERTAIN, REJECT, schema failure, or a blocked attempt on a user
 * fact. Nothing here is ever recalled as a fact; it exists to be inspected.
 */
class QuarantineStore(private val kv: KVStore? = null, val capacity: Int = 32) {

    private val entries = ArrayDeque<TeacherQuarantineEntry>()

    init {
        load()
    }

    @Synchronized
    fun add(entry: TeacherQuarantineEntry) {
        entries.removeAll { it.topic == entry.topic && it.reason == entry.reason }
        entries.addLast(entry)
        while (entries.size > capacity) entries.removeFirst()
        save()
    }

    @Synchronized
    fun all(): List<TeacherQuarantineEntry> = entries.toList()

    @Synchronized
    fun size(): Int = entries.size

    @Synchronized
    fun clear() {
        entries.clear()
        save()
    }

    // ------------------------------------------------------------ persistence
    private fun save() {
        val target = kv ?: return
        val sb = StringBuilder("v1\n")
        for (e in entries) {
            sb.append("Q\t").append(escape(e.topic)).append('\t')
                .append(escape(e.reason)).append('\t')
                .append(e.confidencePpm).append('\t')
                .append(e.rewardPpm).append('\t')
                .append(e.atMs).append('\t')
                .append(escape(e.text)).append('\t')
                .append(escape(e.raw)).append('\n')
        }
        target.putString(KEY, sb.toString())
    }

    private fun load() {
        val raw = kv?.getString(KEY) ?: return
        if (!raw.startsWith("v1\n")) return
        for (line in raw.substring(3).split('\n')) {
            if (line.isEmpty()) continue
            val p = line.split('\t')
            if (p[0] != "Q" || p.size < 8) continue
            entries.addLast(
                TeacherQuarantineEntry(
                    topic = unescape(p[1]),
                    reason = unescape(p[2]),
                    confidencePpm = p[3].toIntOrNull() ?: 0,
                    rewardPpm = p[4].toIntOrNull() ?: 0,
                    atMs = p[5].toLongOrNull() ?: 0L,
                    text = unescape(p[6]),
                    raw = unescape(p[7]),
                )
            )
        }
    }

    private fun escape(text: String): String =
        text.replace("\\", "\\\\").replace("\n", "\\n").replace("\t", "\\t").replace("\r", "\\r")

    private fun unescape(text: String): String {
        val sb = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c == '\\' && i + 1 < text.length) {
                when (text[i + 1]) {
                    'n' -> { sb.append('\n'); i += 2 }
                    't' -> { sb.append('\t'); i += 2 }
                    'r' -> { sb.append('\r'); i += 2 }
                    '\\' -> { sb.append('\\'); i += 2 }
                    else -> { sb.append(c); i++ }
                }
            } else {
                sb.append(c)
                i++
            }
        }
        return sb.toString()
    }

    companion object {
        private const val KEY = "synapse.teacher.quarantine.v1"
    }
}

/** What the Lab card shows. */
data class TeacherStatus(
    val enabled: Boolean,
    val pending: Int,
    val quarantine: Int,
    val applied: Int,
    val blockedUser: Int,
    val rejected: Int,
    val quarantined: Int,
    val reinforced: Int,
    val rolledBack: Int,
    val offered: Int,
    val skipped: Int,
    val facts: Int,
    val engine: String,
    val lastBatchId: Long,
    /** Which engine is answering right now — the model, or the rule-based fallback and why. */
    val engineState: String = "",
    /** v0.6.6 — why Wake-Sleep is holding the queue (`"THROTTLE"` / `"PAUSE"`), `""` when not held. */
    val drainPaused: String = "",
    /**
     * v0.6.7 — a teacher drain is judging right now (the Qwen inference is
     * running outside the learning cycle). Shown on the Lab teacher block and
     * the Auto Run panel so a tens-of-seconds judge is visible instead of looking
     * like a stalled queue.
     */
    val draining: Boolean = false,
    /** Calibration · malformed · latency · thermal · memory, as [TeacherTelemetrySummary]. */
    val telemetry: TeacherTelemetrySummary = TeacherTelemetrySummary(),
) {
    /** One line the Lab card can print without reading anything else. */
    fun line(): String =
        "pending $pending · quarantine $quarantine · applied $applied · blocked $blockedUser"
}

data class TeacherBatchResult(
    val batchId: Long,
    val disabled: Boolean,
    val judged: Int,
    val applied: Int,
    val quarantined: Int,
    val blockedUser: Int,
    val rejected: Int,
    val reinforced: Int,
    val parseFailures: Int,
)

data class TeacherRollbackResult(
    val batchId: Long,
    val entries: Int,
    val engineRestored: Boolean,
    val found: Boolean,
    /** Empty when the undo happened; otherwise the reason it was refused. */
    val refused: String = "",
) {
    /** True only when something was actually undone. */
    val ok: Boolean get() = found && refused.isEmpty()

    companion object {
        /**
         * A teach happened after this batch (a chat turn, a background cycle or a
         * later batch), so restoring the engine checkpoint would delete it. The
         * store is left untouched as well: a half-undone batch would be exactly
         * the store/engine mismatch this refusal exists to prevent.
         */
        const val REFUSED_NEWER_TEACH = "newer-teach"
    }
}

/** What the Lab card reads about the engine, without depending on the Android engine class. */
interface TeacherHealthReporter {
    val stateLabel: String
    val detail: String
    val modelName: String
    val modelBytes: Long
}

/**
 * The bridge itself.
 *
 * Call order is the contract: a turn that teaches first calls [captureBefore]
 * (freeze the prediction), then teaches, then calls [observe] with that frozen
 * record; a turn that only observes calls [observe] and gets the record captured
 * there. [drain] calls the teacher, parses, gates and applies — in that order,
 * never more than [limit] cases at a time, and never at all while the teacher is
 * off.
 */
class TeacherBridge(
    private val store: TeacherMemoryStore,
    private val quarantine: QuarantineStore,
    private val engine: TeacherEngine,
    private val core: TeacherCoreApi,
    private val queue: TeacherQueue = TeacherQueue(),
    private val clock: () -> Long = { System.currentTimeMillis() },
    /** Calibration · malformed rate · latency · thermal · memory (Stage B follow-up). */
    private val telemetry: TeacherTelemetry = TeacherTelemetry(),
    /** What a teacher's own confidence claim is worth. Identity for the rule-based teacher. */
    private val calibrator: TeacherCalibrator = TeacherCalibrator.None,
    /** The phone's thermal/battery reading, or null on a host test. */
    private val thermal: () -> ThermalSample? = { null },
    /** Heap + native footprint in bytes, or 0 when it cannot be read. */
    private val memory: () -> Long = { 0L },
    /** Which engine is answering right now (model / fallback / why), when the engine knows. */
    private val health: TeacherHealthReporter? = null,
    /** One line per judged batch, for `teacher.log`. */
    private val logLine: ((String) -> Unit)? = null,
) {

    private class BatchRecord(
        val batchId: Long,
        val engineState: ByteArray?,
        val entries: List<TeacherJournalEntry>,
        /** Engine generation before this batch taught anything. */
        val generationBefore: Long,
        /** Engine generation once this batch had taught; a restore is safe only at this value. */
        val generationAfter: Long,
    )

    private val batches = ArrayDeque<BatchRecord>()
    private var nextCaseId = 1L
    private var lastBatchId = 0L

    /**
     * v0.6.3 ANR fix: `status()` is read from the Lab UI thread every second.
     * It used to be `@Synchronized`, so it waited on the bridge monitor that
     * [drain] held for the whole of `engine.judge(...)` (a Qwen 0.5B inference:
     * seconds to tens of seconds) — the main thread blocked and Android raised
     * an ANR. The numbers now live in this atomic snapshot: [status] is a plain
     * lock-free read, and [refreshStatus] publishes a new snapshot after every
     * state change.
     */
    private val statusSnapshot = AtomicReference<TeacherStatus>()

    /**
     * Serializes drains **with each other** only. The bridge monitor (`this`)
     * guards short state mutations; this gate is held across `engine.judge(...)`
     * so two drains cannot judge the same queue at once, while status(),
     * observe(), pendingCount() and rollbackLast() stay free.
     */
    private val drainGate = Any()

    /** Per-batch tallies collected by [settleCase] under the bridge monitor. */
    private class BatchTally {
        var applied = 0
        var quarantined = 0
        var blocked = 0
        var rejected = 0
        var reinforced = 0
        var parseFailures = 0
        var mutated = false

        /** v0.6.6 — one `teacher.log` note per judged case: outcome, reason, confidence. */
        val notes = ArrayList<String>()
    }

    /**
     * v0.6.6 — why Wake-Sleep is holding the teacher queue: `"THROTTLE"` /
     * `"PAUSE"` while the phone is hot with cases waiting, `""` otherwise. Set by
     * [noteDrainPaused] from `BgLearningService`; read by [buildStatus].
     */
    private var drainPaused: String = ""

    /**
     * v0.6.7 — true while [drain] is judging. Set by [drain] itself, and cleared
     * by [noteDraining] on a user Pause/Stop so the Lab row never keeps saying
     * "running" over a service the user turned off.
     */
    private var draining: Boolean = false

    init {
        statusSnapshot.set(buildStatus())
    }

    /**
     * How many times the engine was changed by a `teach` since the process
     * started, counting every path: a drain's CORRECT, a chat turn's own teach and
     * a background rehearsal (both announced by [markEngineMutation]).
     *
     * A whole-engine checkpoint may only be restored at the generation it was
     * taken at; anything newer means the checkpoint would delete a fact the user
     * has since taught (Kaya's fifth finding).
     */
    private var engineGeneration = 0L

    var teacherEnabled: Boolean
        get() = store.enabled
        set(value) {
            store.setEnabled(value)
            store.save()
            refreshStatus()
        }

    /**
     * Pin Synapse's answer **before** the caller teaches anything.
     *
     * This is the half Kaya's first finding was about: `observe()` recalls the
     * prompt to snapshot the prediction, so calling it after `core.teach()`
     * recorded the memory the same turn had just formed. A turn that teaches now
     * calls this first and hands the record back to [observe] through `before`.
     */
    fun captureBefore(prompt: String, topic: String? = null): BeforeSnapshot {
        val key = TeacherKeys.of(topic ?: prompt)
        // v0.6.7 — the engine call is made outside the bridge monitor so the
        // lock order is never "bridge monitor → CoreWorker": a drain on
        // Dispatchers.IO calls core.applyCorrection under the worker without the
        // bridge monitor, and the loop holds the worker while calling here.
        val captured = core.captureSnapshot(prompt, key)
        return synchronized(this) { captured.copy(topic = key, capturedAtMs = clock()) }
    }

    /**
     * Record Synapse's prediction, then decide whether the teacher is worth
     * asking.
     *
     * @param userStated the text came from the user, so it is `USER_EXPLICIT`
     *   and no teacher answer may replace it.
     * @param reason [OfferReason.AUTO] queues only a novel/uncertain case;
     *   the two batch reasons queue the case either way.
     * @param reference what the case is about, for the rule-based teacher.
     * @param before a snapshot already pinned by [captureBefore] when the caller
     *   had to teach first; null captures it now.
     * @return the queued case, or null when it was not worth queueing.
     */
    fun observe(
        prompt: String,
        userStated: Boolean = true,
        reason: OfferReason = OfferReason.AUTO,
        topic: String? = null,
        reference: String = "",
        before: BeforeSnapshot? = null,
    ): TeacherCase? {
        val key = TeacherKeys.of(topic ?: prompt)
        // ① BEFORE: captured before the teacher exists in this flow, and never
        // recaptured at drain time. This record is what makes the teacher's
        // contribution measurable afterwards.
        // v0.6.7 — captured outside the bridge monitor (lock order; see captureBefore).
        val captured = before ?: core.captureSnapshot(prompt, key)
        return synchronized(this) {
            val now = clock()
            val pinned = if (captured.topic == key) captured else captured.copy(topic = key)
            val beforeRecord = pinned.copy(capturedAtMs = if (pinned.capturedAtMs > 0) pinned.capturedAtMs else now)

            store.counters.offered++

            // ② the authority record: the user's own words, or what Synapse recalled.
            if (userStated) {
                store.putUserExplicit(key, prompt, now)
            } else if (beforeRecord.serial > 0 && !beforeRecord.uncertain) {
                store.putSynapseMemory(key, beforeRecord.prediction, now, beforeRecord.scorePpm, beforeRecord.serial)
            }

            val worthAsking = when (reason) {
                OfferReason.AUTO -> beforeRecord.novel || beforeRecord.uncertain
                OfferReason.POST_TURN, OfferReason.IDLE_CHARGING -> true
            }
            if (!worthAsking || !teacherEnabled) {
                store.counters.skipped++
                store.save()
                refreshStatus()
                return@synchronized null
            }

            val case = TeacherCase(
                id = nextCaseId++,
                reason = reason,
                before = beforeRecord,
                reference = reference,
                createdAtMs = now,
            )
            val accepted = queue.offer(case)
            if (accepted) store.counters.enqueued++ else store.counters.skipped++
            store.save()
            refreshStatus()
            if (accepted) case else null
        }
    }

    /** The user corrected/declared a fact outside a chat turn. */
    @Synchronized
    fun recordUserFact(topic: String, text: String) {
        store.putUserExplicit(TeacherKeys.of(topic), text, clock())
        store.save()
        refreshStatus()
    }

    /**
     * Announce that the engine learned something outside a drain — a chat turn's
     * `teach`, a background rehearsal, an Auto Run that kept its state.
     *
     * Every such call moves the generation forward, which is what makes an older
     * batch refuse to restore its checkpoint over the newer fact.
     */
    @Synchronized
    fun markEngineMutation() {
        engineGeneration++
    }

    /** Engine generation: the number of `teach` events this bridge knows about. */
    @Synchronized
    fun generation(): Long = engineGeneration

    /**
     * Cases waiting for the teacher, without building a whole [TeacherStatus].
     *
     * v0.6.7: not `@Synchronized` on the bridge — [TeacherQueue] has its own lock,
     * so the learning loop's Wake-Sleep check never waits on a settle that is
     * briefly waiting for `CoreWorker` (the worker's mutex is no longer held
     * across the judge, and is not held across a bridge lock either).
     */
    fun pendingCount(): Int = queue.size()

    /** What the bridge believes about a topic, whatever the teacher switch says. */
    @Synchronized
    fun memory(topic: String): TeacherMemory? = store.get(TeacherKeys.of(topic))

    @Synchronized
    fun facts(): List<TeacherMemory> = store.all()

    @Synchronized
    fun journalFor(batchId: Long): List<TeacherJournalEntry> = store.journalFor(batchId)

    /**
     * What the bridge believes right now, **without taking any lock**.
     *
     * v0.6.3 (ANR fix): this used to be `@Synchronized` — and therefore waited
     * on [drain]'s `engine.judge(...)`, blocking the Lab UI thread for seconds to
     * tens of seconds. It is now a plain read of the atomic snapshot that
     * [refreshStatus] keeps current; only the engine label is overlaid live (the
     * health fields are volatile) so a model load or reload shows on the next tick.
     */
    fun status(): TeacherStatus {
        val snap = statusSnapshot.get()
        val currentEngine = health?.stateLabel ?: engine.name
        return if (snap.engineState == currentEngine) snap else snap.copy(engineState = currentEngine)
    }

    /** Recompute and publish the lock-free [status] snapshot. Call after any state change. */
    @Synchronized
    fun refreshStatus(): TeacherStatus {
        val next = buildStatus()
        statusSnapshot.set(next)
        return next
    }

    /**
     * v0.6.6 — Wake-Sleep is holding the teacher queue for [reason]
     * (`"THROTTLE"` / `"PAUSE"`), or `""` when the hold has ended. Called from
     * `BgLearningService` at the transition only; the Lab teacher block reads it
     * through [status] so the row says why the queue is not draining.
     */
    @Synchronized
    fun noteDrainPaused(reason: String) {
        if (drainPaused == reason) return
        drainPaused = reason
        refreshStatus()
    }

    /**
     * v0.6.7 — publish whether a teacher drain is judging right now. [drain] sets
     * it for its own run; `BgLearningService` clears it on Pause/Stop (and sets it
     * when its background drain job starts, before the bridge has taken the gate).
     */
    @Synchronized
    fun noteDraining(active: Boolean) {
        if (draining == active) return
        draining = active
        refreshStatus()
    }

    /** Called with the bridge monitor held (or at construction). */
    private fun buildStatus(): TeacherStatus = TeacherStatus(
        enabled = teacherEnabled,
        pending = queue.size(),
        quarantine = quarantine.size(),
        applied = store.counters.applied,
        blockedUser = store.counters.blockedUser,
        rejected = store.counters.rejected,
        quarantined = store.counters.quarantined,
        reinforced = store.counters.reinforced,
        rolledBack = store.counters.rolledBack,
        offered = store.counters.offered,
        skipped = store.counters.skipped,
        facts = store.size(),
        engine = engine.name,
        lastBatchId = lastBatchId,
        engineState = health?.stateLabel ?: engine.name,
        drainPaused = drainPaused,
        draining = draining,
        telemetry = telemetry.summary(),
    )

    @Synchronized
    fun pending(): List<TeacherCase> = queue.peek()

    /** Teacher output that never became a fact, newest last. */
    @Synchronized
    fun quarantined(): List<TeacherQuarantineEntry> = quarantine.all()

    /**
     * Judge up to [limit] queued cases as one batch.
     *
     * With the teacher off this is a no-op that leaves the queue untouched — the
     * queue is the teacher's work list, not the engine's.
     *
     * v0.6.3 ANR fix: this is no longer `@Synchronized`. `engine.judge(...)` — a
     * Qwen 0.5B inference that takes seconds to tens of seconds — runs with
     * **no TeacherBridge monitor held**; only the short bookkeeping around it
     * takes the monitor ([settleCase], the batch close) and [drainGate] keeps two
     * drains from overlapping. So status(), observe(), pendingCount() and
     * rollbackLast() from other threads never wait for an inference.
     */
    fun drain(limit: Int = 8, abort: () -> Boolean = { false }): TeacherBatchResult {
        if (limit <= 0) return TeacherBatchResult(0, !teacherEnabled, 0, 0, 0, 0, 0, 0, 0)
        synchronized(drainGate) {
            if (!teacherEnabled) return TeacherBatchResult(0, true, 0, 0, 0, 0, 0, 0, 0)

            // Short monitor section: take the batch, number it and remember the
            // engine generation the checkpoint is being taken at (v0.6.7).
            val taken = takeBatch(limit)
            if (taken == null) {
                refreshStatus()
                return TeacherBatchResult(0, false, 0, 0, 0, 0, 0, 0, 0)
            }
            val cases = taken.first
            val batchId = taken.second
            val startGeneration = taken.third

            // v0.6.7 — the drain is visible from the moment it owns the gate,
            // before the judge starts; cleared in `finally` on every exit.
            noteDraining(true)
            try {
                if (abort()) {
                    // Cancelled before the judge: put the batch back untouched.
                    synchronized(this) { queue.requeue(cases) }
                    refreshStatus()
                    return TeacherBatchResult(0, false, 0, 0, 0, 0, 0, 0, 0)
                }

                // ③ thermal & memory: the phone's state the teacher starts this batch from.
                telemetry.onBatchStart(thermal(), memory())
                val engineState = core.captureEngineState()
                val entries = ArrayList<TeacherJournalEntry>()
                val tally = BatchTally()
                refreshStatus()

                var judged = 0
                var leftover: List<TeacherCase> = emptyList()
                for ((index, case) in cases.withIndex()) {
                    // v0.6.7 — a Pause/Stop/Auto Run that landed between cases
                    // stops the drain before another inference starts.
                    if (abort()) {
                        leftover = cases.subList(index, cases.size)
                        break
                    }
                    val startedNs = System.nanoTime()
                    // NO bridge monitor here: this is the seconds-long llama.cpp call
                    // that used to freeze the Lab UI thread through status().
                    val raw = runCatching { engine.judge(case) }.getOrElse { "" }
                    val latencyMs = (System.nanoTime() - startedNs) / 1_000_000
                    val signal = runCatching { engine.lastSignal() }.getOrNull()
                    val rawForAudit = if (raw.length <= RAW_CAP) raw else raw.take(RAW_CAP)

                    // v0.6.7 — cancelled mid-judge: the case goes back to the
                    // queue instead of being settled into the engine while an
                    // Auto Run owns it or the user has stopped learning.
                    if (abort()) {
                        leftover = cases.subList(index, cases.size)
                        break
                    }

                    settleCase(case, raw, rawForAudit, latencyMs, signal, batchId, entries, tally)
                    judged++
                    refreshStatus()
                }

                if (leftover.isNotEmpty()) {
                    synchronized(this) { queue.requeue(leftover) }
                }
                if (judged == 0) {
                    refreshStatus()
                    return TeacherBatchResult(batchId, false, 0, 0, 0, 0, 0, 0, 0)
                }

                if (tally.mutated) core.flush()

                // Every applied CORRECT called `applyCorrection` (= a teach), so the
                // engine moved by exactly one generation this batch. A batch that taught
                // nothing leaves the generation where it was.
                //
                // v0.6.7 — the judge now runs while the learning loop keeps
                // teaching (the drain is off CoreWorker). If the engine generation
                // moved between `startGeneration` and this close, a rehearsal, chat
                // turn or Auto Run taught something the `engineState` checkpoint
                // predates: restoring it would erase that newer fact, so this batch
                // is recorded as not rollbackable ([NO_ROLLBACK_GENERATION]) — the
                // same refusal rollback() already gives a batch overtaken by a
                // later teach.
                val result = synchronized(this) {
                    val concurrentTeach = engineGeneration != startGeneration
                    if (!concurrentTeach && tally.applied > 0) engineGeneration++
                    val generationAfter = if (concurrentTeach) NO_ROLLBACK_GENERATION else engineGeneration

                    store.counters.applied += tally.applied
                    store.counters.quarantined += tally.quarantined
                    store.counters.blockedUser += tally.blocked
                    store.counters.rejected += tally.rejected
                    store.counters.reinforced += tally.reinforced
                    store.counters.parseFailures += tally.parseFailures
                    store.save()

                    batches.addLast(
                        BatchRecord(
                            batchId,
                            if (concurrentTeach) null else engineState,
                            entries,
                            startGeneration,
                            generationAfter,
                        )
                    )
                    while (batches.size > BATCH_MEMORY) batches.removeFirst()

                    TeacherBatchResult(
                        batchId = batchId,
                        disabled = false,
                        judged = judged,
                        applied = tally.applied,
                        quarantined = tally.quarantined,
                        blockedUser = tally.blocked,
                        rejected = tally.rejected,
                        reinforced = tally.reinforced,
                        parseFailures = tally.parseFailures,
                    )
                }

                // ③ what the batch cost the phone: thermal after, footprint after.
                telemetry.onBatchEnd(thermal(), memory())
                refreshStatus()
                logLine?.invoke(
                    "engine=${engine.name} state=${health?.stateLabel ?: "-"} batch=$batchId " +
                        "judged=$judged applied=${result.applied} quarantined=${result.quarantined} " +
                        "rejected=${result.rejected} parse=${result.parseFailures} " + telemetry.report()
                )
                // v0.6.6 — one line per judged case, right after the batch summary.
                // The batch totals said `quarantined=1` but never *why*; a case-level
                // line carries the verdict, the outcome, the gate reason and the
                // calibrated confidence (e.g. a rehearsal with no reference:
                // `verdict=UNCERTAIN outcome=quarantined reason=uncertain ... ref=0
                // claim=0.48 calibrated=0.48`).
                for (note in tally.notes) logLine?.invoke("batch=$batchId $note")
                return result
            } finally {
                noteDraining(false)
            }
        }
    }

    /**
     * One `teacher.log` line for a settled case (v0.6.6).
     *
     * `offer` names where the case came from (`POST_TURN` / `IDLE_CHARGING`),
     * `ref` / `pred` say whether the case had a reference or a prediction to
     * compare against, and `claim` → `calibrated` is the gate's arithmetic.
     * The topic is clipped to keep one line one record.
     */
    private fun caseNote(
        case: TeacherCase,
        verdictKind: String,
        claimPpm: Int,
        calibratedPpm: Int,
        outcome: String,
        reason: String,
        signal: TeacherSignal?,
        latencyMs: Long,
    ): String {
        val latency = signal?.latencyMs?.takeIf { it > 0 } ?: latencyMs
        val topic = case.before.topic.replace(Regex("\\s+"), " ").take(48)
        return "case=${case.id} offer=${case.reason} verdict=$verdictKind outcome=$outcome" +
            " reason=$reason claim=${ppmFixed(claimPpm)} calibrated=${ppmFixed(calibratedPpm)}" +
            " tokens=${signal?.tokens ?: 0} content=${signal?.contentTokens ?: 0}" +
            " ref=${if (case.reference.isBlank()) 0 else 1}" +
            " pred=${if (case.before.prediction.isBlank()) 0 else 1}" +
            " lat=${latency}ms topic=$topic"
    }

    /** 480_000 → "0.48" — the same two-decimal form the Lab prints. */
    private fun ppmFixed(ppm: Int): String = String.format(Locale.ROOT, "%.2f", ppm / 1_000_000.0)

    /**
     * Take up to [limit] cases, give the batch its id and note the engine
     * generation the batch's checkpoint belongs to, under the bridge monitor.
     */
    @Synchronized
    private fun takeBatch(limit: Int): Triple<List<TeacherCase>, Long, Long>? {
        val cases = queue.take(limit)
        if (cases.isEmpty()) return null
        val id = maxOf(clock(), lastBatchId + 1)
        lastBatchId = id
        return Triple(cases, id, engineGeneration)
    }

    /**
     * A `CORRECT` that passed every gate and still needs its engine `teach`.
     * v0.6.7: the teach is made outside the bridge monitor (see [settleCase]).
     */
    private class TeachRequest(
        val verdict: TeacherVerdict,
        val claimPpm: Int,
        val calibratedPpm: Int,
        val signal: TeacherSignal?,
        val latencyMs: Long,
        val rawForAudit: String,
    )

    /**
     * Settle one judged case: parse, calibrate, gate, store, journal, tally.
     * Never calls `engine.judge`; the caller has already done that with the
     * monitor clear.
     *
     * v0.6.7 — **the bridge monitor is never held across a `CoreWorker` call.**
     * The drain runs on `Dispatchers.IO` while the learning loop keeps holding
     * `CoreWorker` and calling the bridge (`captureBefore` / `observe`), so the
     * lock order is `CoreWorker → bridge monitor`. `applyCorrection` therefore
     * goes through the worker in its own phase between two short monitor
     * sections: holding the monitor while waiting for the worker would deadlock
     * against the loop (the reverse lock order).
     */
    private fun settleCase(
        case: TeacherCase,
        raw: String,
        rawForAudit: String,
        latencyMs: Long,
        signal: TeacherSignal?,
        batchId: Long,
        entries: MutableList<TeacherJournalEntry>,
        tally: BatchTally,
    ) {
        // Phase 1: parse, calibrate, gate and every store-only outcome, under the
        // bridge monitor (milliseconds; no engine call).
        var teach: TeachRequest? = null
        synchronized(this) {
            store.counters.judged++
            val parsed = TeacherVerdictParser.parse(raw)
            if (parsed is TeacherParse.Rejected) {
                tally.parseFailures++
                tally.rejected++
                telemetry.onCall(
                    TeacherCallRecord(
                        engine = engine.name,
                        latencyMs = signal?.latencyMs?.takeIf { it > 0 } ?: latencyMs,
                        generatedTokens = signal?.tokens ?: 0,
                        meanLogprob = signal?.meanLogprob,
                        rawPpm = 0,
                        calibratedPpm = 0,
                        kind = null,
                        malformed = true,
                    )
                )
                quarantine.add(
                    TeacherQuarantineEntry(
                        topic = case.before.topic,
                        text = "",
                        reason = parsed.reason,
                        confidencePpm = 0,
                        rewardPpm = 0,
                        atMs = clock(),
                        raw = rawForAudit,
                    )
                )
                tally.notes += caseNote(case, "MALFORMED", 0, 0, "quarantined", parsed.reason, signal, latencyMs)
                return
            }

            val parsedVerdict = (parsed as TeacherParse.Accepted).verdict
            // ① confidence calibration: what the teacher claimed vs what the gate
            // will see. The gate itself keeps comparing with 0.65 ppm.
            //
            // v0.6.4: the calibration also sees the fact the store holds for this
            // topic, because a PASS is an approval of *that* fact — with nothing
            // stored there is nothing to approve, and a claim alone must not clear
            // the gate (see `ConfidenceCalibrator`). One read, reused by the store
            // branches below, so the calibration and the write cannot disagree.
            val current = store.get(case.before.topic)
            val storedFact = current?.let { TeacherStoredFact(it.text, it.originTag) }
            val confidencePpm = calibrator.calibrate(parsedVerdict, case, signal, storedFact)
            val verdict = parsedVerdict.copy(confidencePpm = confidencePpm)
            fun keep(reason: String) = quarantine.add(
                TeacherQuarantineEntry(
                    topic = case.before.topic,
                    text = verdict.correction,
                    reason = reason,
                    confidencePpm = verdict.confidencePpm,
                    rewardPpm = verdict.rewardPpm,
                    atMs = clock(),
                    raw = rawForAudit,
                )
            )
            // v0.6.6 — one `teacher.log` line per case, next to the batch summary:
            // whether it was applied / reinforced / blocked / quarantined and the
            // exact reason (e.g. a rehearsal with no reference → `verdict=UNCERTAIN
            // outcome=quarantined reason=uncertain` at 0.48, a PASS below the gate →
            // `verdict=PASS outcome=quarantined reason=confidence-below-gate`, a
            // supported PASS → `verdict=PASS outcome=reinforced reason=pass-reinforced`).
            fun note(outcome: String, reason: String) {
                tally.notes += caseNote(
                    case, verdict.kind.name, parsedVerdict.confidencePpm, confidencePpm,
                    outcome, reason, signal, latencyMs,
                )
            }

            telemetry.onCall(
                TeacherCallRecord(
                    engine = engine.name,
                    latencyMs = signal?.latencyMs?.takeIf { it > 0 } ?: latencyMs,
                    generatedTokens = signal?.tokens ?: 0,
                    meanLogprob = signal?.meanLogprob,
                    rawPpm = parsedVerdict.confidencePpm,
                    calibratedPpm = confidencePpm,
                    kind = verdict.kind,
                    malformed = false,
                )
            )

            // A teacher may never hand itself an authority it does not have. Both
            // USER_EXPLICIT and SYNAPSE_MEMORY are claims about *facts*; the
            // teacher's only legitimate tag for its own text is TEACHER_HINT.
            if (verdict.originTag !in TeacherVerdictSchema.APPLICABLE_TAGS) {
                tally.rejected++
                keep("claimed-authority")
                note("rejected", "claimed-authority")
                return
            }

            when (verdict.kind) {
                TeacherVerdictKind.REJECT -> {
                    tally.rejected++
                    keep("verdict-reject")
                    note("rejected", "verdict-reject")
                }

                TeacherVerdictKind.UNCERTAIN -> {
                    tally.quarantined++
                    keep("uncertain")
                    note("quarantined", "uncertain")
                }

                TeacherVerdictKind.PASS -> {
                    if (verdict.confidencePpm < TeacherVerdictSchema.CONFIDENCE_GATE_PPM) {
                        tally.quarantined++
                        keep("confidence-below-gate")
                        note("quarantined", "confidence-below-gate")
                    } else {
                        if (current != null && current.originTag == OriginTag.USER_EXPLICIT) {
                            tally.blocked++
                            keep("user-explicit")
                            note("blocked", "user-explicit")
                        } else if (current != null) {
                            val next = current.copy(
                                confidencePpm = maxOf(current.confidencePpm, verdict.confidencePpm),
                                rewardPpm = clampReward(current.rewardPpm, verdict.rewardPpm),
                                updatedAtMs = clock(),
                            )
                            store.put(next)
                            val entry = TeacherJournalEntry(batchId, next.topic, current, next)
                            store.addJournal(entry)
                            entries += entry
                            tally.reinforced++
                            tally.mutated = true
                            note("reinforced", "pass-reinforced")
                        } else {
                            // Nothing stored to reward: the PASS is honest but inert.
                            tally.reinforced++
                            note("reinforced", "pass-no-fact")
                        }
                    }
                }

                TeacherVerdictKind.CORRECT -> {
                    when {
                        // v0.6.5: a CORRECT whose reported token measurement is NaN /
                        // unusable may not pass on claim + anchor alone. The calibrator
                        // already returns 0 for it; this explicit branch keeps the same
                        // guarantee when the calibrator is None and makes the reason
                        // visible in quarantine.
                        ConfidenceCalibrator.hasInvalidTokenSignal(verdict, signal) -> {
                            tally.quarantined++
                            keep("invalid-token-signal")
                            note("quarantined", "invalid-token-signal")
                        }

                        // Kaya's gate: < 0.65 is quarantined, promotions stay 0.
                        verdict.confidencePpm < TeacherVerdictSchema.CONFIDENCE_GATE_PPM -> {
                            tally.quarantined++
                            keep("confidence-below-gate")
                            note("quarantined", "confidence-below-gate")
                        }

                        verdict.correction.isBlank() -> {
                            tally.rejected++
                            keep("blank-correction")
                            note("rejected", "blank-correction")
                        }

                        current != null && current.originTag == OriginTag.USER_EXPLICIT -> {
                            tally.blocked++
                            keep("user-explicit")
                            note("blocked", "user-explicit")
                        }

                        else -> {
                            // The engine `teach` goes in phase 2, outside the monitor.
                            teach = TeachRequest(
                                verdict = verdict,
                                claimPpm = parsedVerdict.confidencePpm,
                                calibratedPpm = confidencePpm,
                                signal = signal,
                                latencyMs = latencyMs,
                                rawForAudit = rawForAudit,
                            )
                        }
                    }
                }
            }
        }
        val request = teach ?: return

        // Phase 2: the engine teach, outside the bridge monitor (CoreWorker-
        // serialized on the device; on its own thread the worker is free).
        val serial = core.applyCorrection(request.verdict.correction)

        // Phase 3: record the outcome under the monitor again.
        synchronized(this) {
            fun keepOut(reason: String) = quarantine.add(
                TeacherQuarantineEntry(
                    topic = case.before.topic,
                    text = request.verdict.correction,
                    reason = reason,
                    confidencePpm = request.verdict.confidencePpm,
                    rewardPpm = request.verdict.rewardPpm,
                    atMs = clock(),
                    raw = request.rawForAudit,
                )
            )
            fun noteOutcome(outcome: String, reason: String) {
                tally.notes += caseNote(
                    case, request.verdict.kind.name, request.claimPpm, request.calibratedPpm,
                    outcome, reason, request.signal, request.latencyMs,
                )
            }
            if (serial < 0) {
                // The engine refused (learning off): nothing was promoted.
                tally.rejected++
                keepOut("engine-refused")
                noteOutcome("rejected", "engine-refused")
                return
            }
            // A user declaration may have landed while the teach waited for the
            // worker; the user's fact still outranks the teacher.
            val current = store.get(case.before.topic)
            if (current != null && current.originTag == OriginTag.USER_EXPLICIT) {
                tally.blocked++
                keepOut("user-explicit")
                noteOutcome("blocked", "user-explicit")
                return
            }
            val next = TeacherMemory(
                topic = case.before.topic,
                text = request.verdict.correction,
                originTag = OriginTag.TEACHER_HINT,
                confidencePpm = request.verdict.confidencePpm,
                rewardPpm = request.verdict.rewardPpm,
                updatedAtMs = clock(),
                serial = serial,
            )
            val put = store.put(next)
            if (put.stored) {
                val entry = TeacherJournalEntry(batchId, next.topic, put.previous, next)
                store.addJournal(entry)
                entries += entry
                tally.applied++
                tally.mutated = true
                noteOutcome("applied", "gate-passed")
            } else {
                tally.blocked++
                noteOutcome("blocked", "user-explicit")
            }
        }
    }

    /**
     * Undo one batch: the store goes back to the journal's `before` items and,
     * when the engine checkpoint was captured **at this generation**, the engine
     * state goes back too.
     *
     * Works with the teacher switched off — this is the escape hatch, not a
     * teacher feature. Two things it refuses, both to keep the store and the
     * engine in step:
     *
     *  - a topic that changed *after* the batch (its journal entry is skipped),
     *    so a rollback never undoes newer facts;
     *  - the whole batch, when a `teach` happened after it (a chat turn, a
     *    background cycle, or a later batch). Restoring that checkpoint would
     *    delete the newer fact from the engine while [TeacherMemoryStore] kept it
     *    — the mismatch Kaya's fifth finding described. Nothing is undone then,
     *    and the result says so ([TeacherRollbackResult.REFUSED_NEWER_TEACH]);
     *    undoing the newer batch first makes this one undoable again.
     */
    @Synchronized
    fun rollback(batchId: Long): TeacherRollbackResult {
        val batch = batches.firstOrNull { it.batchId == batchId }
            ?: return TeacherRollbackResult(batchId, 0, false, found = false)
        if (engineGeneration != batch.generationAfter) {
            // Deliberately kept in `batches`: once the batches taught after this
            // one are undone, this record becomes the newest again.
            return TeacherRollbackResult(
                batchId = batchId,
                entries = 0,
                engineRestored = false,
                found = true,
                refused = TeacherRollbackResult.REFUSED_NEWER_TEACH,
            )
        }
        batches.remove(batch)
        var restoredEntries = 0
        for (entry in batch.entries.asReversed()) {
            val current = store.get(entry.topic)
            if (current == null ||
                current.originTag != entry.after.originTag ||
                current.text != entry.after.text
            ) {
                continue // changed since this batch: not ours to undo
            }
            if (entry.before == null) {
                store.remove(entry.topic)
            } else {
                store.put(entry.before)
            }
            restoredEntries++
        }
        val engineRestored = batch.engineState?.let { core.restoreEngineState(it) } ?: false
        if (engineRestored) {
            core.flush()
            // The engine is back at the state this batch started from, so that is
            // the generation again — which is what lets the previous batch be
            // undone next.
            engineGeneration = batch.generationBefore
        }
        // When the checkpoint could not be applied, the engine still holds this
        // batch's teaching, so the generation stays where it is and says so.
        store.counters.rolledBack++
        store.save()
        refreshStatus()
        return TeacherRollbackResult(batchId, restoredEntries, engineRestored, found = true)
    }

    /**
     * Undo the newest batch that can still be undone at the current engine
     * generation — never an older one whose checkpoint would erase a newer teach.
     *
     * When every batch has been overtaken by an engine move (a teach, a reset, a
     * reload, an import — see [EngineMutations]), this answers with the refusal
     * reason instead of "nothing to roll back", so the Lab card can say *why* the
     * button did nothing.
     */
    @Synchronized
    fun rollbackLast(): TeacherRollbackResult {
        val last = batches.lastOrNull { it.generationAfter == engineGeneration }
        if (last == null) {
            // The batches are kept: undoing nothing is reversible by a restart of
            // the app, but silently dropping the record would not be.
            val stale = batches.lastOrNull()
                ?: return TeacherRollbackResult(0, 0, false, found = false)
            return TeacherRollbackResult(
                batchId = stale.batchId,
                entries = 0,
                engineRestored = false,
                found = true,
                refused = TeacherRollbackResult.REFUSED_NEWER_TEACH,
            )
        }
        return rollback(last.batchId)
    }

    private fun clampReward(currentPpm: Int, deltaPpm: Int): Int {
        val limit = TeacherVerdictSchema.REWARD_LIMIT_PPM
        val sum = currentPpm.toLong() + deltaPpm.toLong()
        return sum.coerceIn(-limit.toLong(), limit.toLong()).toInt()
    }

    companion object {
        private const val BATCH_MEMORY = 8
        private const val RAW_CAP = 1024

        /**
         * v0.6.7 — a batch whose judge overlapped another engine mutation (a
         * background rehearsal, chat, Auto Run) keeps its applied result but its
         * checkpoint predates that mutation; this sentinel never equals a real
         * generation, so rollback refuses it as overtaken.
         */
        const val NO_ROLLBACK_GENERATION = Long.MIN_VALUE

        /** What the phone builds: prefs-backed stores and the on-device teacher. */
        fun forDevice(
            kv: KVStore,
            core: TeacherCoreApi,
            engine: TeacherEngine = RuleBasedTeacher(),
            telemetry: TeacherTelemetry = TeacherTelemetry(kv),
            calibrator: TeacherCalibrator = TeacherCalibrator.None,
            thermal: () -> ThermalSample? = { null },
            memory: () -> Long = { 0L },
            health: TeacherHealthReporter? = null,
            logLine: ((String) -> Unit)? = null,
        ): TeacherBridge = TeacherBridge(
            store = TeacherMemoryStore(kv),
            quarantine = QuarantineStore(kv),
            engine = engine,
            core = core,
            telemetry = telemetry,
            calibrator = calibrator,
            thermal = thermal,
            memory = memory,
            health = health,
            logLine = logLine,
        )
    }
}
