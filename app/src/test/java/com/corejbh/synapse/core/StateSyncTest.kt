package com.corejbh.synapse.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

/**
 * Kaya's six sync gates, on the JVM with no phone attached.
 *
 * `craft()` builds the container from the layout documented in `StateSync.kt`
 * instead of calling the production encoder, so a format change that the
 * encoder and decoder would happily agree on still fails here.
 */
class StateSyncTest {

    // ------------------------------------------------------------------ fixtures

    /**
     * A stand-in for a `SYN1` state blob: magic, version 3, the logicalStep the
     * engine would report after loading it, then deterministic filler.
     */
    private fun state(seed: Int, step: Int, size: Int = 512): ByteArray {
        val b = ByteArray(size)
        "SYN1".toByteArray(Charsets.US_ASCII).copyInto(b, 0)
        b[4] = 0; b[5] = 0; b[6] = 0; b[7] = 3
        b[8] = (step ushr 24).toByte(); b[9] = (step ushr 16).toByte()
        b[10] = (step ushr 8).toByte(); b[11] = step.toByte()
        for (i in 12 until size) b[i] = ((i * 31 + seed * 7) and 0xff).toByte()
        return b
    }

    private fun stepOf(b: ByteArray): Long =
        (((b[8].toInt() and 0xff) shl 24) or ((b[9].toInt() and 0xff) shl 16) or
            ((b[10].toInt() and 0xff) shl 8) or (b[11].toInt() and 0xff)).toLong()

    private fun sha256(b: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(b)

    private fun hex(b: ByteArray): String = b.joinToString("") { String.format("%02x", it) }

    private fun headerLines(
        schemaVersion: Int = 1,
        deviceId: String = "SYN-0A1B2C",
        exportedAt: Long = 1_765_000_000_000L,
        logicalStep: Long = 12_045L,
        wmUsed: Int = 3,
        ltmUsed: Int = 1,
        resTotalSteps: Int = 372,
        payload: ByteArray,
        payloadSha: String = hex(sha256(payload)),
        payloadLen: Int = payload.size,
    ): MutableList<String> = mutableListOf(
        "schemaVersion=$schemaVersion",
        "deviceId=$deviceId",
        "exportedAt=$exportedAt",
        "logicalStep=$logicalStep",
        "wmUsed=$wmUsed",
        "ltmUsed=$ltmUsed",
        "resTotalSteps=$resTotalSteps",
        "payloadLen=$payloadLen",
        "payloadSha256=$payloadSha",
    )

    /** The `SYNSYNC1` container, written from the spec and not by the product. */
    private fun craft(lines: List<String>, payload: ByteArray): ByteArray {
        val header = lines.joinToString("") { it + "\n" }.toByteArray(Charsets.UTF_8)
        val out = ByteArrayOutputStream()
        out.write("SYNSYNC1".toByteArray(Charsets.US_ASCII))
        fun int32(v: Int) {
            out.write((v ushr 24) and 0xff)
            out.write((v ushr 16) and 0xff)
            out.write((v ushr 8) and 0xff)
            out.write(v and 0xff)
        }
        int32(1)
        int32(header.size)
        out.write(header)
        out.write(payload)
        out.write("SYNEND01".toByteArray(Charsets.US_ASCII))
        out.write(sha256(out.toByteArray()))
        return out.toByteArray()
    }

    private fun envelope(
        payload: ByteArray = state(1, 12_045),
        deviceId: String = "SYN-0A1B2C",
        exportedAt: Long = 1_765_000_000_000L,
        logicalStep: Long = stepOf(payload),
        wmUsed: Int = 3,
        ltmUsed: Int = 1,
        resTotalSteps: Int = 372,
        schemaVersion: Int = CURRENT_SYNC_SCHEMA_VERSION,
    ) = SyncEnvelope(
        schemaVersion = schemaVersion,
        deviceId = deviceId,
        exportedAt = exportedAt,
        logicalStep = logicalStep,
        wmUsed = wmUsed,
        ltmUsed = ltmUsed,
        resTotalSteps = resTotalSteps,
        payload = payload,
    )

    private fun local(
        deviceId: String = "SYN-FFFFFF",
        logicalStep: Long = 1_000L,
        lastSavedAt: Long = 1_700_000_000_000L,
        wmUsed: Int = 2,
        ltmUsed: Int = 0,
    ) = SyncNode(
        deviceId = deviceId,
        schemaVersion = CURRENT_SYNC_SCHEMA_VERSION,
        logicalStep = logicalStep,
        wmUsed = wmUsed,
        ltmUsed = ltmUsed,
        exportedAt = lastSavedAt,
    )

    private fun blockOf(bytes: ByteArray): SyncBlockReason? =
        when (val p = SyncFormat.decode(bytes)) {
            is SyncParse.Ok -> null
            is SyncParse.Blocked -> p.reason
        }

    private fun headerLen(bytes: ByteArray): Int =
        ((bytes[12].toInt() and 0xff) shl 24) or ((bytes[13].toInt() and 0xff) shl 16) or
            ((bytes[14].toInt() and 0xff) shl 8) or (bytes[15].toInt() and 0xff)

    // ---------------------------------------------------------------- 1) round trip

    @Test
    fun roundTripPreservesPayloadAndMetadata() {
        val e = envelope(state(7, 12_045))
        val bytes = SyncFormat.encode(e)

        // The layout the spec fixes: magic, container 1, headerLen, trailer magic.
        assertEquals("SYNSYNC1", String(bytes, 0, 8, Charsets.US_ASCII))
        assertEquals(1, ((bytes[8].toInt() and 0xff) shl 24) or ((bytes[9].toInt() and 0xff) shl 16) or
            ((bytes[10].toInt() and 0xff) shl 8) or (bytes[11].toInt() and 0xff))
        assertEquals("SYNEND01", String(bytes, bytes.size - 40, 8, Charsets.US_ASCII))

        val parsed = SyncFormat.decode(bytes)
        assertTrue(parsed is SyncParse.Ok)
        val back = (parsed as SyncParse.Ok).envelope
        assertEquals(e.schemaVersion, back.schemaVersion)
        assertEquals(e.deviceId, back.deviceId)
        assertEquals(e.exportedAt, back.exportedAt)
        assertEquals(e.logicalStep, back.logicalStep)
        assertEquals(e.wmUsed, back.wmUsed)
        assertEquals(e.ltmUsed, back.ltmUsed)
        assertEquals(e.resTotalSteps, back.resTotalSteps)
        assertArrayEquals(e.payload, back.payload)
        assertEquals(e, back)

        // A newer file from the other phone: importable, no question asked.
        val preview = previewSync(local(logicalStep = 900, lastSavedAt = 1_600_000_000_000L), parsed, bytes.size)
        assertTrue(preview.importable)
        assertFalse(preview.needsConfirm)
        assertFalse(preview.sameDevice)
        assertTrue(preview.warnings.isEmpty())
        assertEquals(bytes.size, preview.fileBytes)
        assertEquals(12_045L, preview.incoming?.logicalStep)
    }

    @Test
    fun handWrittenContainerIsAccepted() {
        // Proves the decoder follows the documented layout, not just the encoder.
        val p = state(3, 12_045)
        val parsed = SyncFormat.decode(craft(headerLines(payload = p), p))
        assertTrue(parsed is SyncParse.Ok)
        assertEquals(12_045L, (parsed as SyncParse.Ok).envelope.logicalStep)
        assertArrayEquals(p, parsed.envelope.payload)
    }

    // ------------------------------------------ 2) checksum / corruption: hard block

    @Test
    fun checksumMismatchIsHardBlocked() {
        val good = SyncFormat.encode(envelope(state(7, 12_045)))

        // A flipped envelope digest.
        val digestFlipped = good.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 0xff).toByte() }
        assertEquals(SyncBlockReason.CHECKSUM, blockOf(digestFlipped))

        // A flipped payload byte: the envelope digest catches it first.
        val payloadStart = 16 + headerLen(good)
        val payloadFlipped = good.copyOf()
            .also { it[payloadStart + 3] = (it[payloadStart + 3].toInt() xor 0x40).toByte() }
        assertEquals(SyncBlockReason.CHECKSUM, blockOf(payloadFlipped))

        // A payload edited after the fact, with its own digest line left as it was.
        val p = state(9, 12_045)
        val edited = p.copyOf().also { it[20] = (it[20].toInt() xor 0x01).toByte() }
        assertEquals(SyncBlockReason.CHECKSUM, blockOf(craft(headerLines(payload = p), edited)))

        for (blob in listOf(digestFlipped, payloadFlipped)) {
            val preview = previewSync(local(), SyncFormat.decode(blob), blob.size)
            assertFalse(preview.importable)
            assertNotNull(preview.block)
            assertNull(preview.incoming)
        }
    }

    @Test
    fun truncatedFileIsHardBlocked() {
        val good = SyncFormat.encode(envelope(state(7, 12_045)))
        // Losing the tail removes the trailer magic and the digest.
        assertEquals(SyncBlockReason.TRUNCATED, blockOf(good.copyOf(good.size - 20)))
        // Cutting only payload bytes keeps the digest but breaks payloadLen.
        assertEquals(SyncBlockReason.TRUNCATED, blockOf(good.copyOf(good.size - 64)))
        // A header that claims more than the file holds.
        val p = state(2, 12_045)
        assertEquals(
            SyncBlockReason.TRUNCATED,
            blockOf(craft(headerLines(payload = p, payloadLen = p.size + 100), p)),
        )
        // Empty and short files are refused, never treated as "no state".
        assertEquals(SyncBlockReason.TRUNCATED, blockOf(ByteArray(0)))
        assertEquals(SyncBlockReason.TRUNCATED, blockOf(ByteArray(4)))   // shorter than the magic
        assertEquals(SyncBlockReason.INVALID_MAGIC, blockOf(ByteArray(10))) // wrong magic
    }

    @Test
    fun invalidMagicAndForeignPayloadAreHardBlocked() {
        val good = SyncFormat.encode(envelope(state(7, 12_045)))
        assertEquals(SyncBlockReason.INVALID_MAGIC, blockOf(good.copyOf().also { it[0] = 'X'.code.toByte() }))

        val notState = state(4, 12_045).also { it[0] = 'Z'.code.toByte() }
        assertEquals(SyncBlockReason.PAYLOAD_MAGIC, blockOf(craft(headerLines(payload = notState), notState)))

        // Container version 2 is not this build's container.
        assertEquals(SyncBlockReason.UNSUPPORTED_CONTAINER, blockOf(good.copyOf().also { it[11] = 2 }))
    }

    @Test
    fun malformedHeaderIsHardBlocked() {
        val p = state(5, 12_045)
        // An extra key: strict, so a future field can never be ignored silently.
        assertEquals(
            SyncBlockReason.BAD_HEADER,
            blockOf(craft(headerLines(payload = p) + "futureField=1", p)),
        )
        // A missing key.
        assertEquals(
            SyncBlockReason.BAD_HEADER,
            blockOf(craft(headerLines(payload = p).filterNot { it.startsWith("wmUsed=") }, p)),
        )
        // A non-numeric field.
        assertEquals(
            SyncBlockReason.BAD_HEADER,
            blockOf(
                craft(
                    headerLines(payload = p).map {
                        if (it.startsWith("logicalStep=")) "logicalStep=abc" else it
                    },
                    p,
                )
            ),
        )
        // A deviceId with a space is not one of ours.
        assertEquals(
            SyncBlockReason.BAD_HEADER,
            blockOf(craft(headerLines(payload = p, deviceId = "SYN 12"), p)),
        )
    }

    // ------------------------------------------------- 3) newer schema: hard block

    @Test
    fun higherSchemaVersionIsHardBlocked() {
        val newer = SyncFormat.encode(
            envelope(state(6, 12_045), schemaVersion = CURRENT_SYNC_SCHEMA_VERSION + 1)
        )
        assertEquals(SyncBlockReason.SCHEMA_TOO_NEW, blockOf(newer))
        val preview = previewSync(local(), SyncFormat.decode(newer), newer.size)
        assertFalse(preview.importable)
        assertEquals(SyncBlockReason.SCHEMA_TOO_NEW, preview.block)

        // The hand-written path agrees with the encoder.
        val p = state(6, 12_045)
        assertEquals(SyncBlockReason.SCHEMA_TOO_NEW, blockOf(craft(headerLines(payload = p, schemaVersion = 2), p)))
        assertEquals(SyncBlockReason.SCHEMA_INVALID, blockOf(craft(headerLines(payload = p, schemaVersion = 0), p)))
    }

    // ------------------------------- 4) older checkpoint: warning, never silent

    @Test
    fun olderLogicalStepWarnsInsteadOfOverwritingSilently() {
        val older = SyncFormat.encode(envelope(state(8, 11_000), exportedAt = 1_765_000_000_000L))
        val preview = previewSync(
            local(logicalStep = 12_000, lastSavedAt = 1_700_000_000_000L),
            SyncFormat.decode(older),
        )
        assertTrue(preview.importable)
        assertTrue(preview.needsConfirm)
        assertTrue(preview.olderLogicalStep)
        assertFalse(preview.olderExport)
        assertEquals(listOf(SyncWarning.OLDER_LOGICAL_STEP), preview.warnings)
    }

    @Test
    fun olderExportWarnsInsteadOfOverwritingSilently() {
        val stale = SyncFormat.encode(envelope(state(8, 99_000), exportedAt = 1_600_000_000_000L))
        val preview = previewSync(
            local(logicalStep = 12_000, lastSavedAt = 1_700_000_000_000L),
            SyncFormat.decode(stale),
        )
        assertTrue(preview.importable)
        assertTrue(preview.needsConfirm)
        assertFalse(preview.olderLogicalStep)
        assertTrue(preview.olderExport)

        // Both older: two warnings, still importable, still the user's call.
        val both = SyncFormat.encode(envelope(state(8, 1), exportedAt = 1))
        val bothPreview = previewSync(local(), SyncFormat.decode(both))
        assertEquals(2, bothPreview.warnings.size)
        assertTrue(bothPreview.needsConfirm)
    }

    @Test
    fun ownBackupIsRecognisedAsSameDevice() {
        val backup = SyncFormat.encode(envelope(state(1, 12_045), deviceId = "SYN-ABCDEF"))
        val preview = previewSync(
            local(deviceId = "SYN-ABCDEF", logicalStep = 10, lastSavedAt = 1L),
            SyncFormat.decode(backup),
        )
        assertTrue(preview.sameDevice)
        assertTrue(preview.importable)
    }

    // -------------------------------------------------- 5) failure ⇒ rollback

    @Test
    fun failedDeserializeRollsBackStateAndFile() {
        val before = state(1, 120)
        val incoming = envelope(state(2, 150))
        val engine = FakeEngine(before)
        val file = FakeFile(before.copyOf())
        // Worst case: the engine mutates before it reports failure.
        engine.poison = incoming.payload

        val result = SyncApplier(engine, file).apply(incoming)

        assertTrue(result is SyncApplyResult.Failed)
        result as SyncApplyResult.Failed
        assertEquals(SyncFailReason.DESERIALIZE, result.reason)
        assertTrue(result.rolledBack)
        assertTrue(result.stateIntact)
        assertArrayEquals(before, engine.state)
        assertEquals(120L, engine.logicalStep())
        assertTrue("recall must survive a failed import", engine.recallOk)
        assertArrayEquals(before, file.bytes)
    }

    @Test
    fun failedFileWriteLeavesTheEngineUntouched() {
        val before = state(1, 120)
        val engine = FakeEngine(before)
        val file = FakeFile(before.copyOf())
        file.failWrites = 1

        val result = SyncApplier(engine, file).apply(envelope(state(2, 150)))

        assertTrue(result is SyncApplyResult.Failed)
        result as SyncApplyResult.Failed
        assertEquals(SyncFailReason.FILE_WRITE, result.reason)
        assertTrue(result.stateIntact)
        assertTrue(result.rolledBack)
        assertArrayEquals(before, engine.state)
        assertEquals(120L, engine.logicalStep())
        assertArrayEquals(before, file.bytes)
    }

    @Test
    fun stepMismatchAfterApplyRollsBack() {
        val before = state(1, 120)
        val engine = FakeEngine(before)
        val file = FakeFile(before.copyOf())
        engine.stepOverride = 999          // accepted, but not the state the file describes

        val result = SyncApplier(engine, file).apply(envelope(state(2, 150)))

        assertTrue(result is SyncApplyResult.Failed)
        result as SyncApplyResult.Failed
        assertEquals(SyncFailReason.VERIFY_MISMATCH, result.reason)
        assertTrue(result.rolledBack)
        assertArrayEquals(before, engine.state)
        assertEquals(120L, engine.logicalStep())
        assertArrayEquals(before, file.bytes)
    }

    @Test
    fun rollbackThatDoesNotCompleteIsReported() {
        val before = state(1, 120)
        val engine = FakeEngine(before)
        val file = FakeFile(before.copyOf())
        engine.poison = state(2, 150)
        engine.breakRestore = true

        val result = SyncApplier(engine, file).apply(envelope(state(2, 150)))

        assertTrue(result is SyncApplyResult.Failed)
        result as SyncApplyResult.Failed
        assertFalse("must not claim a rollback it did not perform", result.rolledBack)
        assertFalse(result.stateIntact)
    }

    @Test
    fun importWithoutAPriorStateFileSucceeds() {
        val engine = FakeEngine(ByteArray(0))
        val file = FakeFile(null)
        val incoming = envelope(state(5, 42))

        val result = SyncApplier(engine, file).apply(incoming)

        assertTrue(result is SyncApplyResult.Applied)
        result as SyncApplyResult.Applied
        assertEquals(42L, result.logicalStep)
        assertEquals(incoming.payload.size, result.payloadBytes)
        assertArrayEquals(incoming.payload, engine.state)
        assertArrayEquals(incoming.payload, file.bytes)
    }

    // --------------------------------- 6) A → B → A keeps step and state bytes

    @Test
    fun alternatingPhonesPreserveLogicalStepAndStateBytes() {
        // Phone A has state at logicalStep 120.
        val payloadA = state(11, 120)
        val phoneA = FakeEngine(payloadA)
        val fileA = FakeFile(payloadA.copyOf())

        val exportA = exportEnvelope(phoneA, "SYN-AAAAAA", 1_765_000_100_000L)!!
        assertEquals(120L, exportA.logicalStep)
        val fileABytes = SyncFormat.encode(exportA)

        // Phone B is empty; it imports A's file through the same preview + apply.
        val phoneB = FakeEngine(ByteArray(0))
        val fileB = FakeFile(null)
        val parsedOnB = SyncFormat.decode(fileABytes)
        val previewOnB = previewSync(localNode(phoneB, "SYN-BBBBBB", 0L), parsedOnB, fileABytes.size)
        assertTrue(previewOnB.importable)
        assertArrayEquals(payloadA, previewOnB.envelope!!.payload)

        val appliedOnB = SyncApplier(phoneB, fileB).apply(previewOnB.envelope!!)
        assertTrue(appliedOnB is SyncApplyResult.Applied)
        assertEquals(120L, phoneB.logicalStep())
        assertArrayEquals(payloadA, phoneB.state)
        assertArrayEquals(payloadA, fileB.bytes)

        // Phone B learns: its state becomes payloadB at logicalStep 140.
        val payloadB = state(12, 140)
        phoneB.state = payloadB.copyOf()
        phoneB.setStep(140)
        val exportB = exportEnvelope(phoneB, "SYN-BBBBBB", 1_765_000_200_000L)!!
        assertEquals(140L, exportB.logicalStep)
        val fileBBytes = SyncFormat.encode(exportB)

        // Back to A: preview against A's live state, then apply.
        val parsedOnA = SyncFormat.decode(fileBBytes)
        val previewOnA = previewSync(
            localNode(phoneA, "SYN-AAAAAA", 1_765_000_100_000L),
            parsedOnA,
            fileBBytes.size,
        )
        assertTrue(previewOnA.importable)
        assertFalse(previewOnA.sameDevice)
        val appliedOnA = SyncApplier(phoneA, fileA).apply(previewOnA.envelope!!)
        assertTrue(appliedOnA is SyncApplyResult.Applied)
        assertEquals(140L, phoneA.logicalStep())
        assertArrayEquals(payloadB, phoneA.state)
        assertArrayEquals(payloadB, fileA.bytes)

        // A's next export carries B's engine state byte for byte.
        val exportAAgain = exportEnvelope(phoneA, "SYN-AAAAAA", 1_765_000_300_000L)!!
        assertArrayEquals(exportB.payload, exportAAgain.payload)
        assertEquals(140L, exportAAgain.logicalStep)
        assertEquals(exportB.wmUsed, exportAAgain.wmUsed)
        assertEquals(exportB.ltmUsed, exportAAgain.ltmUsed)
        assertEquals(exportB.resTotalSteps, exportAAgain.resTotalSteps)
    }

    @Test
    fun alternatingPhonesRoundTripThroughTheFormatDoesNotDrift() {
        val p = state(21, 120)
        val e = envelope(p)
        var bytes = SyncFormat.encode(e)
        repeat(3) {
            val parsed = SyncFormat.decode(bytes)
            assertTrue(parsed is SyncParse.Ok)
            val back = (parsed as SyncParse.Ok).envelope
            assertArrayEquals(p, back.payload)
            assertEquals(120L, back.logicalStep)
            bytes = SyncFormat.encode(back)
        }
        assertEquals(SyncFormat.sha256Hex(SyncFormat.encode(e)), SyncFormat.sha256Hex(bytes))
    }

    // ------------------------------------------------------------- device id

    @Test
    fun deviceIdIsGeneratedOnceAndReadable() {
        val kv = MemoryKV()
        val ids = DeviceIds(kv)
        val first = ids.deviceId()
        assertTrue(SyncFormat.validDeviceId(first))
        assertEquals(10, first.length)                 // "SYN-" + 6 hex
        assertTrue(first.startsWith("SYN-"))
        assertEquals(first, DeviceIds(kv).deviceId())   // a new instance keeps it
        assertEquals(first, ids.deviceId())
    }

    // ------------------------------------------------------------------ fakes

    private class FakeEngine(initial: ByteArray) : SyncEnginePort {
        var state: ByteArray = initial.copyOf()
        private var stepValue: Long = stepOf(initial)
        var recallOk: Boolean = true

        /** When the payload equals this, mutate first and then report failure. */
        var poison: ByteArray? = null

        /** Report this logicalStep once after an accepted apply (wrong on purpose). */
        var stepOverride: Long? = null

        /** Every applyState fails, including the rollback's restore. */
        var breakRestore: Boolean = false

        override fun snapshot(): ByteArray? = state.copyOf()

        override fun applyState(bytes: ByteArray): Boolean {
            if (breakRestore) return false
            if (poison != null && bytes.contentEquals(poison)) {
                state = bytes.copyOf()          // worst case: half-applied
                stepValue = -1
                return false
            }
            state = bytes.copyOf()
            val override = stepOverride
            stepOverride = null
            stepValue = override ?: stepOf(bytes)
            return true
        }

        override fun logicalStep(): Long = stepValue

        override fun wmUsed(): Int = 3
        override fun ltmUsed(): Int = 1
        override fun resTotalSteps(): Int = 372

        fun setStep(step: Long) {
            stepValue = step
        }

        private fun stepOf(b: ByteArray): Long =
            if (b.size < 12) 0L
            else (((b[8].toInt() and 0xff) shl 24) or ((b[9].toInt() and 0xff) shl 16) or
                ((b[10].toInt() and 0xff) shl 8) or (b[11].toInt() and 0xff)).toLong()
    }

    private class FakeFile(var bytes: ByteArray?) : SyncFilePort {
        var failWrites: Int = 0
        var writes: Int = 0

        override fun read(): ByteArray? = bytes?.copyOf()

        override fun write(bytes: ByteArray): Boolean {
            if (failWrites > 0) {
                failWrites--
                return false
            }
            this.bytes = bytes.copyOf()
            writes++
            return true
        }

        override fun delete(): Boolean {
            bytes = null
            return true
        }
    }

    private class MemoryKV : KVStore {
        private val map = HashMap<String, String>()
        override fun getString(key: String): String? = map[key]
        override fun putString(key: String, value: String) {
            map[key] = value
        }
    }
}
