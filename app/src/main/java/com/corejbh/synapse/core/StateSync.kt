package com.corejbh.synapse.core

import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Two-phone state sync — the `SYNSYNC1` envelope.
 *
 * The engine's own checkpoint (magic `SYN1`, version 3) is portable already;
 * what was missing was a way to move it between two phones and to say, before
 * anything is overwritten, *what* the file is and whether it may be applied.
 *
 * Envelope layout (all integers big-endian, so a file dumped on one phone reads
 * the same on the other regardless of the CPU):
 *
 * ```
 *   offset  size  field
 *   0       8     magic  "SYNSYNC1"
 *   8       4     container version (1)
 *   12      4     header length N
 *   16      N     header, UTF-8 text, one `key=value` per LF-terminated line:
 *                   schemaVersion, deviceId, exportedAt, logicalStep,
 *                   wmUsed, ltmUsed, resTotalSteps, payloadLen, payloadSha256
 *   16+N    P     payload: the raw SYN1 v3 state blob the engine wrote
 *   16+N+P  8     trailer magic "SYNEND01"
 *   24+N+P  32    sha256 over every byte before it (integrity of the envelope)
 * ```
 *
 * `logicalStep` is the ONE name for the engine's `timestep` register in every
 * sync surface: the file, the preview, the log and this class. (The raw Brain
 * screen still labels the register `timestep` because it prints the buffer field
 * itself; [SynapseCore.logicalStep] is its sync alias.) Kaya's requirement.
 *
 * Nothing here touches Android, the network or the native core: it is plain
 * Kotlin over `ByteArray`, so the JVM tests in `StateSyncTest` are the same
 * experiment the phone runs.
 */

/** The highest `schemaVersion` this build writes and accepts. */
const val CURRENT_SYNC_SCHEMA_VERSION = 1

/** One importable file: the metadata the preview shows plus the engine blob. */
class SyncEnvelope(
    val schemaVersion: Int,
    val deviceId: String,
    /** Epoch milliseconds UTC, written when the user exported. */
    val exportedAt: Long,
    /** The engine's `timestep` at export — the unified name for it. */
    val logicalStep: Long,
    val wmUsed: Int,
    val ltmUsed: Int,
    val resTotalSteps: Int,
    val payload: ByteArray,
) {
    val payloadBytes: Int get() = payload.size

    fun payloadSha256(): String = SyncFormat.sha256Hex(payload)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SyncEnvelope) return false
        return schemaVersion == other.schemaVersion &&
            deviceId == other.deviceId &&
            exportedAt == other.exportedAt &&
            logicalStep == other.logicalStep &&
            wmUsed == other.wmUsed &&
            ltmUsed == other.ltmUsed &&
            resTotalSteps == other.resTotalSteps &&
            payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int {
        var h = schemaVersion
        h = 31 * h + deviceId.hashCode()
        h = 31 * h + exportedAt.hashCode()
        h = 31 * h + logicalStep.hashCode()
        h = 31 * h + wmUsed
        h = 31 * h + ltmUsed
        h = 31 * h + resTotalSteps
        h = 31 * h + payload.contentHashCode()
        return h
    }

    override fun toString(): String =
        "SyncEnvelope(v$schemaVersion, device=$deviceId, logicalStep=$logicalStep, " +
            "wm=$wmUsed, ltm=$ltmUsed, resSteps=$resTotalSteps, ${payload.size} B)"
}

/** Why a file was refused at preview time. Every one of these is a hard block. */
enum class SyncBlockReason(val code: String) {
    INVALID_MAGIC("magic"),
    UNSUPPORTED_CONTAINER("container"),
    TRUNCATED("truncated"),
    BAD_HEADER("header"),
    CHECKSUM("checksum"),
    PAYLOAD_MAGIC("payload"),
    SCHEMA_TOO_NEW("schema-too-new"),
    SCHEMA_INVALID("schema-invalid"),
}

/** Result of reading a `.synapse` file. */
sealed class SyncParse {
    class Ok(val envelope: SyncEnvelope) : SyncParse()

    /** [detail] is a short technical line (e.g. `payloadLen 10 != 8`), never user prose. */
    class Blocked(val reason: SyncBlockReason, val detail: String = "") : SyncParse()
}

/** What the preview warns about — each needs an explicit user confirmation. */
enum class SyncWarning(val code: String) {
    OLDER_LOGICAL_STEP("older-step"),
    OLDER_EXPORT("older-export"),
}

/** The comparable facts about one side of a sync. */
data class SyncNode(
    val deviceId: String,
    val schemaVersion: Int,
    val logicalStep: Long,
    val wmUsed: Int,
    val ltmUsed: Int,
    val exportedAt: Long,
)

/**
 * The Conflict & Compatibility Preview.
 *
 * `envelope == null` means the file never parsed; [block] then says why. A file
 * that parses still blocks on a schema newer than this build.
 */
data class SyncPreview(
    val local: SyncNode,
    val envelope: SyncEnvelope?,
    val block: SyncBlockReason? = null,
    val blockDetail: String = "",
    val warnings: List<SyncWarning> = emptyList(),
    /** Bytes of the file itself, so the dialog can show what it weighed. */
    val fileBytes: Int = 0,
) {
    val incoming: SyncNode? get() = envelope?.node()

    /** The Import button's only source of truth. */
    val importable: Boolean get() = envelope != null && block == null

    /** An older checkpoint is importable, but never silently. */
    val needsConfirm: Boolean get() = importable && warnings.isNotEmpty()

    val olderLogicalStep: Boolean get() = SyncWarning.OLDER_LOGICAL_STEP in warnings
    val olderExport: Boolean get() = SyncWarning.OLDER_EXPORT in warnings
    val sameDevice: Boolean get() = envelope != null && envelope.deviceId == local.deviceId
}

fun SyncEnvelope.node(): SyncNode = SyncNode(
    deviceId = deviceId,
    schemaVersion = schemaVersion,
    logicalStep = logicalStep,
    wmUsed = wmUsed,
    ltmUsed = ltmUsed,
    exportedAt = exportedAt,
)

/** `SYNSYNC1` encode/decode/validate. Pure: no Android, no I/O beyond ByteArray. */
object SyncFormat {

    val MAGIC = "SYNSYNC1".toByteArray(Charsets.US_ASCII)   // 8
    val TRAILER = "SYNEND01".toByteArray(Charsets.US_ASCII) // 8
    const val CONTAINER_VERSION = 1

    /** 12-byte prefix, 8-byte trailer magic, 32-byte digest. */
    const val OVERHEAD = 12 + 8 + 32

    /** A header this large is not one of ours. */
    const val HEADER_MAX = 4096

    private val HEADER_KEYS = listOf(
        "schemaVersion", "deviceId", "exportedAt", "logicalStep",
        "wmUsed", "ltmUsed", "resTotalSteps", "payloadLen", "payloadSha256",
    )

    /** The engine's own blob magic; a payload without it is not a state file. */
    private val PAYLOAD_MAGIC = "SYN1".toByteArray(Charsets.US_ASCII)

    // ------------------------------------------------------------------ encode

    fun encode(e: SyncEnvelope): ByteArray {
        val header = buildString {
            append("schemaVersion=").append(e.schemaVersion).append('\n')
            append("deviceId=").append(e.deviceId).append('\n')
            append("exportedAt=").append(e.exportedAt).append('\n')
            append("logicalStep=").append(e.logicalStep).append('\n')
            append("wmUsed=").append(e.wmUsed).append('\n')
            append("ltmUsed=").append(e.ltmUsed).append('\n')
            append("resTotalSteps=").append(e.resTotalSteps).append('\n')
            append("payloadLen=").append(e.payload.size).append('\n')
            append("payloadSha256=").append(e.payloadSha256()).append('\n')
        }.toByteArray(Charsets.UTF_8)

        val out = ByteArrayOutputStream(OVERHEAD + header.size + e.payload.size)
        out.write(MAGIC)
        writeInt(out, CONTAINER_VERSION)
        writeInt(out, header.size)
        out.write(header)
        out.write(e.payload)
        out.write(TRAILER)
        // The digest covers everything above, trailer magic included.
        out.write(sha256(out.toByteArray()))
        return out.toByteArray()
    }

    // ------------------------------------------------------------------ decode

    /**
     * Reads and fully validates a file. Order matters: structure first (so a
     * torn file is reported as truncated, not as a checksum mismatch), then the
     * envelope digest, then the header, then the payload digest.
     */
    fun decode(bytes: ByteArray): SyncParse {
        if (bytes.size < OVERHEAD + 1 || !startsWith(bytes, 0, MAGIC)) {
            return SyncParse.Blocked(
                if (bytes.size >= MAGIC.size && !startsWith(bytes, 0, MAGIC)) {
                    SyncBlockReason.INVALID_MAGIC
                } else {
                    SyncBlockReason.TRUNCATED
                },
                "magic=${ascii(bytes, 0, minOf(MAGIC.size, bytes.size))}",
            )
        }
        val container = readInt(bytes, 8)
        if (container != CONTAINER_VERSION) {
            return SyncParse.Blocked(SyncBlockReason.UNSUPPORTED_CONTAINER, "container=$container")
        }
        val headerLen = readInt(bytes, 12)
        if (headerLen <= 0 || headerLen > HEADER_MAX) {
            return SyncParse.Blocked(SyncBlockReason.BAD_HEADER, "headerLen=$headerLen")
        }
        val payloadStart = 16 + headerLen
        val payloadLen = bytes.size - payloadStart - 8 - 32
        if (payloadLen < 1) {
            return SyncParse.Blocked(SyncBlockReason.TRUNCATED, "payloadLen=$payloadLen")
        }
        if (!startsWith(bytes, bytes.size - 40, TRAILER)) {
            return SyncParse.Blocked(SyncBlockReason.TRUNCATED, "no SYNEND01 trailer")
        }
        val body = bytes.copyOfRange(0, bytes.size - 32)
        val digest = bytes.copyOfRange(bytes.size - 32, bytes.size)
        if (!MessageDigest.isEqual(sha256(body), digest)) {
            return SyncParse.Blocked(SyncBlockReason.CHECKSUM, "envelope sha256")
        }

        val headerText = String(bytes, 16, headerLen, Charsets.UTF_8)
        val fields = LinkedHashMap<String, String>()
        for (line in headerText.split('\n')) {
            if (line.isEmpty()) continue
            val eq = line.indexOf('=')
            if (eq <= 0) return SyncParse.Blocked(SyncBlockReason.BAD_HEADER, "line=$line")
            val key = line.substring(0, eq)
            if (key !in HEADER_KEYS) {
                return SyncParse.Blocked(SyncBlockReason.BAD_HEADER, "unknown key=$key")
            }
            if (fields.containsKey(key)) {
                return SyncParse.Blocked(SyncBlockReason.BAD_HEADER, "duplicate key=$key")
            }
            fields[key] = line.substring(eq + 1)
        }
        if (fields.keys != HEADER_KEYS.toSet()) {
            val missing = HEADER_KEYS.filterNot { fields.containsKey(it) }
            return SyncParse.Blocked(SyncBlockReason.BAD_HEADER, "missing=$missing")
        }

        fun int(key: String): Int? = fields[key]?.toIntOrNull()
        fun long(key: String): Long? = fields[key]?.toLongOrNull()

        val schemaVersion = int("schemaVersion")
            ?: return SyncParse.Blocked(SyncBlockReason.BAD_HEADER, "schemaVersion")
        val exportedAt = long("exportedAt")
            ?: return SyncParse.Blocked(SyncBlockReason.BAD_HEADER, "exportedAt")
        val logicalStep = long("logicalStep")
            ?: return SyncParse.Blocked(SyncBlockReason.BAD_HEADER, "logicalStep")
        val wmUsed = int("wmUsed")
            ?: return SyncParse.Blocked(SyncBlockReason.BAD_HEADER, "wmUsed")
        val ltmUsed = int("ltmUsed")
            ?: return SyncParse.Blocked(SyncBlockReason.BAD_HEADER, "ltmUsed")
        val resTotalSteps = int("resTotalSteps")
            ?: return SyncParse.Blocked(SyncBlockReason.BAD_HEADER, "resTotalSteps")
        val headerPayloadLen = int("payloadLen")
            ?: return SyncParse.Blocked(SyncBlockReason.BAD_HEADER, "payloadLen")
        val deviceId = fields.getValue("deviceId")
        if (!validDeviceId(deviceId)) {
            return SyncParse.Blocked(SyncBlockReason.BAD_HEADER, "deviceId=$deviceId")
        }
        if (headerPayloadLen != payloadLen) {
            return SyncParse.Blocked(
                SyncBlockReason.TRUNCATED,
                "payloadLen $headerPayloadLen != $payloadLen",
            )
        }
        if (logicalStep < 0 || wmUsed < 0 || ltmUsed < 0 || resTotalSteps < 0) {
            return SyncParse.Blocked(SyncBlockReason.BAD_HEADER, "negative count")
        }

        val payload = bytes.copyOfRange(payloadStart, payloadStart + payloadLen)
        if (!startsWith(payload, 0, PAYLOAD_MAGIC)) {
            return SyncParse.Blocked(SyncBlockReason.PAYLOAD_MAGIC, "not a SYN1 blob")
        }
        if (!MessageDigest.isEqual(sha256(payload), hexToBytes(fields.getValue("payloadSha256")))) {
            return SyncParse.Blocked(SyncBlockReason.CHECKSUM, "payload sha256")
        }
        if (schemaVersion <= 0) {
            return SyncParse.Blocked(SyncBlockReason.SCHEMA_INVALID, "schemaVersion=$schemaVersion")
        }
        if (schemaVersion > CURRENT_SYNC_SCHEMA_VERSION) {
            return SyncParse.Blocked(
                SyncBlockReason.SCHEMA_TOO_NEW,
                "schemaVersion $schemaVersion > $CURRENT_SYNC_SCHEMA_VERSION",
            )
        }

        return SyncParse.Ok(
            SyncEnvelope(
                schemaVersion = schemaVersion,
                deviceId = deviceId,
                exportedAt = exportedAt,
                logicalStep = logicalStep,
                wmUsed = wmUsed,
                ltmUsed = ltmUsed,
                resTotalSteps = resTotalSteps,
                payload = payload,
            )
        )
    }

    // ------------------------------------------------------------------- utils

    fun sha256Hex(bytes: ByteArray): String = toHex(sha256(bytes))

    fun sha256(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes)

    fun toHex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xff
            sb.append(HEX[v ushr 4]).append(HEX[v and 0x0f])
        }
        return sb.toString()
    }

    fun hexToBytes(hex: String): ByteArray {
        if (hex.length % 2 != 0) return ByteArray(0)
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            val hi = Character.digit(hex[i * 2], 16)
            val lo = Character.digit(hex[i * 2 + 1], 16)
            if (hi < 0 || lo < 0) return ByteArray(0)
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    /** `SYN-` + 6 uppercase hex: short enough to read off two screens. */
    fun validDeviceId(id: String): Boolean =
        id.length in 4..32 && id.all { it.isLetterOrDigit() || it == '-' || it == '_' }

    private const val HEX = "0123456789abcdef"

    private fun startsWith(bytes: ByteArray, at: Int, prefix: ByteArray): Boolean {
        if (at < 0 || at + prefix.size > bytes.size) return false
        for (i in prefix.indices) if (bytes[at + i] != prefix[i]) return false
        return true
    }

    private fun ascii(bytes: ByteArray, at: Int, len: Int): String {
        if (at + len > bytes.size) return "?"
        return String(bytes, at, len, Charsets.US_ASCII).filter { it in ' '..'~' }
    }

    private fun writeInt(out: ByteArrayOutputStream, v: Int) {
        out.write((v ushr 24) and 0xff)
        out.write((v ushr 16) and 0xff)
        out.write((v ushr 8) and 0xff)
        out.write(v and 0xff)
    }

    private fun readInt(bytes: ByteArray, at: Int): Int =
        ((bytes[at].toInt() and 0xff) shl 24) or
            ((bytes[at + 1].toInt() and 0xff) shl 16) or
            ((bytes[at + 2].toInt() and 0xff) shl 8) or
            (bytes[at + 3].toInt() and 0xff)
}

// --------------------------------------------------------------------- device

/**
 * A stable, short per-install id, generated once and kept in the app's prefs.
 *
 * It is not a hardware id and never leaves the exported file: its only job is to
 * let the preview say "this came from the other phone" or "this is this phone's
 * own backup".
 */
class DeviceIds(private val kv: KVStore, private val random: SecureRandom = SecureRandom()) {

    fun deviceId(): String {
        kv.getString(KEY)?.let { if (SyncFormat.validDeviceId(it)) return it }
        val id = generate()
        kv.putString(KEY, id)
        return id
    }

    fun generate(): String {
        val bytes = ByteArray(3)
        random.nextBytes(bytes)
        return "SYN-" + SyncFormat.toHex(bytes).uppercase()
    }

    /** v0.7.4 — the short form used in `[SYNAPSE-REPORT] device=…` (`SYN-A1B2C3` → `A1B2C3`). */
    fun shortId(): String = shortId(deviceId())

    companion object {
        const val KEY = "sync.deviceId"

        /**
         * v0.7.4 — short per-install id for the room report: the 3-byte hex part
         * of `SYN-XXXXXX`. Still not a hardware id and carries nothing about the user.
         */
        fun shortId(deviceId: String): String {
            val id = deviceId.trim()
            val bare = if (id.startsWith("SYN-", ignoreCase = true)) id.substring(4) else id
            return bare.take(16)
        }
    }
}

// ------------------------------------------------------------------- ports

/**
 * The slice of the engine a sync needs. `SynapseCore` implements it through the
 * JNI bridge; the JVM tests implement it with an in-memory fake, so the apply /
 * rollback logic is proven without a phone.
 */
interface SyncEnginePort {
    /** The engine's own checkpoint (`nativeSerialize`). */
    fun snapshot(): ByteArray?

    /** Load a checkpoint (`nativeDeserialize`); false on any failure. */
    fun applyState(bytes: ByteArray): Boolean

    /** The engine's `timestep`, under its one sync name. v0.6.8: 64-bit. */
    fun logicalStep(): Long

    fun wmUsed(): Int
    fun ltmUsed(): Int
    fun resTotalSteps(): Int
}

/** The state file, with the atomic write the app already uses. */
interface SyncFilePort {
    fun read(): ByteArray?

    /** temp → fsync → rename. False if the write did not land. */
    fun write(bytes: ByteArray): Boolean

    fun delete(): Boolean
}

// ------------------------------------------------------------ export / local

/** Reads everything the envelope needs in one pass over the engine. */
fun exportEnvelope(port: SyncEnginePort, deviceId: String, nowMs: Long): SyncEnvelope? {
    val payload = port.snapshot() ?: return null
    return SyncEnvelope(
        schemaVersion = CURRENT_SYNC_SCHEMA_VERSION,
        deviceId = deviceId,
        exportedAt = nowMs,
        logicalStep = port.logicalStep(),
        wmUsed = port.wmUsed(),
        ltmUsed = port.ltmUsed(),
        resTotalSteps = port.resTotalSteps(),
        payload = payload,
    )
}

/**
 * This phone's side of the preview. [lastSavedAt] is the state file's own
 * mtime: the newest moment this phone actually wrote a checkpoint.
 */
fun localNode(port: SyncEnginePort, deviceId: String, lastSavedAt: Long): SyncNode = SyncNode(
    deviceId = deviceId,
    schemaVersion = CURRENT_SYNC_SCHEMA_VERSION,
    logicalStep = port.logicalStep(),
    wmUsed = port.wmUsed(),
    ltmUsed = port.ltmUsed(),
    exportedAt = lastSavedAt,
)

/**
 * Kaya's rules, in one place:
 *   hard block  — the parse refused the file, or its schema is newer than this build;
 *   warning     — the incoming checkpoint is older (logicalStep or exportedAt),
 *                 which is importable but only after the user says so.
 */
fun previewSync(local: SyncNode, parsed: SyncParse, fileBytes: Int = 0): SyncPreview =
    when (parsed) {
        is SyncParse.Blocked -> SyncPreview(
            local = local,
            envelope = null,
            block = parsed.reason,
            blockDetail = parsed.detail,
            fileBytes = fileBytes,
        )
        is SyncParse.Ok -> {
            val e = parsed.envelope
            val warnings = ArrayList<SyncWarning>(2)
            if (e.logicalStep < local.logicalStep) warnings += SyncWarning.OLDER_LOGICAL_STEP
            if (e.exportedAt < local.exportedAt) warnings += SyncWarning.OLDER_EXPORT
            SyncPreview(
                local = local,
                envelope = e,
                block = null,
                warnings = warnings,
                fileBytes = fileBytes,
            )
        }
    }

// ------------------------------------------------------------------- apply

enum class SyncFailReason(val code: String) {
    SNAPSHOT("snapshot"),
    FILE_WRITE("file-write"),
    DESERIALIZE("deserialize"),
    VERIFY_MISMATCH("verify"),
}

sealed class SyncApplyResult {
    data class Applied(val logicalStep: Long, val payloadBytes: Int) : SyncApplyResult()

    /**
     * [rolledBack] means the engine and the state file are both back where they
     * were; [stateIntact] repeats that for the engine alone, so a caller can say
     * "your memories are still here" only when it is true.
     */
    data class Failed(
        val reason: SyncFailReason,
        val rolledBack: Boolean,
        val stateIntact: Boolean,
        val detail: String = "",
    ) : SyncApplyResult()
}

/**
 * Atomic import: snapshot → back up the file → write → deserialize → verify,
 * and on any failure put both the engine and the file back.
 *
 * Runs entirely inside ONE `CoreWorker.withCore { }` call, so the background
 * learning loop cannot step the engine between the backup and the rollback.
 */
class SyncApplier(
    private val engine: SyncEnginePort,
    private val file: SyncFilePort,
) {

    fun apply(envelope: SyncEnvelope): SyncApplyResult {
        val before = runCatching { engine.snapshot() }.getOrNull()
            ?: return SyncApplyResult.Failed(
                SyncFailReason.SNAPSHOT, rolledBack = false, stateIntact = true,
            )
        val beforeStep = engine.logicalStep()
        // Whatever the state file holds right now, keep a copy: the incoming
        // write replaces the only other copy on this phone.
        val backup = runCatching { file.read() }.getOrNull()

        if (!runCatching { file.write(envelope.payload) }.getOrDefault(false)) {
            val fileOk = restoreFile(backup)
            // The engine was never touched, so the state is intact by definition.
            return SyncApplyResult.Failed(
                SyncFailReason.FILE_WRITE, rolledBack = fileOk, stateIntact = true,
                detail = "state file write failed",
            )
        }

        val accepted = runCatching { engine.applyState(envelope.payload) }.getOrDefault(false)
        if (!accepted) {
            return rollback(before, backup, beforeStep, SyncFailReason.DESERIALIZE, "nativeDeserialize returned false")
        }

        val appliedStep = runCatching { engine.logicalStep() }.getOrDefault(-1L)
        if (appliedStep != envelope.logicalStep) {
            return rollback(
                before, backup, beforeStep, SyncFailReason.VERIFY_MISMATCH,
                "logicalStep $appliedStep != ${envelope.logicalStep}",
            )
        }
        return SyncApplyResult.Applied(appliedStep, envelope.payload.size)
    }

    private fun rollback(
        before: ByteArray,
        backup: ByteArray?,
        beforeStep: Long,
        reason: SyncFailReason,
        detail: String,
    ): SyncApplyResult {
        val memOk = runCatching { engine.applyState(before) }.getOrDefault(false) &&
            runCatching { engine.logicalStep() }.getOrDefault(-1L) == beforeStep
        val fileOk = restoreFile(backup)
        return SyncApplyResult.Failed(
            reason = reason,
            rolledBack = memOk && fileOk,
            stateIntact = memOk,
            detail = detail,
        )
    }

    private fun restoreFile(backup: ByteArray?): Boolean = runCatching {
        if (backup != null) file.write(backup) else file.delete()
    }.getOrDefault(false)
}
