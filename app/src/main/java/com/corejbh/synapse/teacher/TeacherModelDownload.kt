package com.corejbh.synapse.teacher

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/**
 * The model the Lab's download button fetches, published by the model's own
 * repository.
 *
 * Exactly one file is fetched, and it is the one the engine was built against:
 * Qwen2.5-0.5B-Instruct, Q4_K_M quantisation, from Hugging Face's official
 * `Qwen` organisation. Nothing is searched, ranked or chosen at runtime — a
 * download that could fetch any repository would be a way to put arbitrary
 * weights on the phone, and the Lab's job is to put *this* model there without a
 * browser.
 *
 * The three numbers are not guesses. On 2026-12-18 they were read from the
 * repository itself and then re-measured from the bytes:
 *
 *  * `sizeBytes` — `siblings[].size` in
 *    `https://huggingface.co/api/models/Qwen/Qwen2.5-0.5B-Instruct-GGUF?blobs=true`
 *    and the `x-linked-size` header of the `resolve` URL: **491,400,032**.
 *  * `sha256` — the `x-linked-etag` header of the same URL (Hugging Face serves
 *    an LFS file's SHA-256 there), and the digest of the whole file downloaded
 *    once and hashed locally: **74a4da8c…d7a9db**. The two agree.
 *  * `revision` — `x-repo-commit` at the same moment, pinned into [url] so the
 *    bytes behind this checksum cannot change under it (a `main` URL would move
 *    when the repository is updated, and then the SHA-256 would refuse a file
 *    that is in fact the model's current one).
 *
 * `TeacherModelDownloadTest` asserts the shape of these constants, so a typo in
 * a 64-character digest is a test failure rather than a phone that downloads
 * 491 MB and discards it.
 */
data class ModelArtifact(
    /** Name the file takes in `files/models` — the name Coradian's shop uses too. */
    val fileName: String,
    /** The exact `resolve` URL, pinned to [revision]. */
    val url: String,
    /** Published size in bytes; the download must be exactly this long. */
    val sizeBytes: Long,
    /** Lower-case hex SHA-256 of the published file. */
    val sha256: String,
    /** Repository commit the URL is pinned to, for the log line. */
    val revision: String = "",
) {
    /** `<name>.part` — the temporary file the bytes land in first. */
    val partName: String get() = "$fileName.part"

    /** `469 MB`, for a button label. */
    val sizeLabel: String get() = describeBytes(sizeBytes)
}

/** The one published model the Lab can fetch. */
object QwenModel {

    const val REPO = "Qwen/Qwen2.5-0.5B-Instruct-GGUF"
    const val REVISION = "9217f5db79a29953eb74d5343926648285ec7e67"
    const val FILE_NAME = "qwen2.5-0.5b-instruct-q4_k_m.gguf"

    /**
     * Measured on 2026-12-18 — see [ModelArtifact]'s note. Pinned to [REVISION],
     * so a re-upload on `main` cannot silently change what this checksum
     * describes.
     */
    val artifact: ModelArtifact = ModelArtifact(
        fileName = FILE_NAME,
        url = "https://huggingface.co/$REPO/resolve/$REVISION/$FILE_NAME",
        sizeBytes = 491_400_032L,
        sha256 = "74a4da8c9fdbcd15bd1f6d01d621410d31c6fc00986f5eb687824e7b93d7a9db",
        revision = REVISION,
    )
}

/** `491_400_032` → `469 MB`; whole megabytes for a bar, a tenth for gigabytes. */
fun describeBytes(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return "${kb.toLong()} KB"
    val mb = kb / 1024.0
    if (mb < 1024.0) return "${Math.round(mb)} MB"
    val tenths = Math.round(mb / 1024.0 * 10.0)
    return "${tenths / 10}.${tenths % 10} GB"
}

// ------------------------------------------------------------------ transport

/**
 * The HTTP side of the download, behind an interface for the same reason
 * [LlamaRuntime] is: [TeacherModelDownloadTest] drives the whole download — the
 * `.part` file, the retries, the magic check, the SHA-256 — with a fake that can
 * drop the connection at byte 12, while [UrlTransport] is the only class that
 * opens a socket.
 */
interface DownloadTransport {
    fun open(url: String): DownloadConnection
}

/** One open response. The caller closes it with [disconnect]. */
interface DownloadConnection {
    /** 200 or 206 expected; anything else is a failure with this number. */
    val code: Int

    /** `Content-Length`, or -1 when the server did not say. */
    val contentLength: Long

    /** `Content-Type`, or "" when the server did not say. */
    val contentType: String

    fun stream(): InputStream

    fun disconnect()
}

/** `HttpURLConnection`, with the two settings Hugging Face's CDN needs. */
class UrlTransport(
    private val connectTimeoutMs: Int = 20_000,
    private val readTimeoutMs: Int = 60_000,
    private val userAgent: String = "Synapse/0.6.1 (on-device model download)",
) : DownloadTransport {

    override fun open(url: String): DownloadConnection {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            // The `resolve` URL answers 302 to the CDN; following it inside the
            // same connection keeps the body a stream instead of a browser page.
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", userAgent)
            // Ask for the weights, not the viewer: without this a browser-ish
            // Accept can land on the repository page.
            setRequestProperty("Accept", "application/octet-stream")
        }
        val code = try {
            connection.responseCode
        } catch (error: IOException) {
            connection.disconnect()
            throw error
        }
        return object : DownloadConnection {
            override val code: Int get() = code
            override val contentLength: Long get() = connection.contentLengthLong
            override val contentType: String get() = connection.contentType.orEmpty()
            override fun stream(): InputStream = connection.inputStream
            override fun disconnect() = connection.disconnect()
        }
    }
}

// --------------------------------------------------------------------- digest

/** SHA-256, read out of a file in fixed-size chunks (never the whole file in heap). */
object Sha256 {

    fun of(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(CHUNK)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return hex(digest.digest())
    }

    fun of(bytes: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private fun hex(bytes: ByteArray): String {
        val out = StringBuilder(bytes.size * 2)
        for (byte in bytes) {
            val value = byte.toInt() and 0xFF
            out.append(HEX[value ushr 4]).append(HEX[value and 0x0F])
        }
        return out.toString()
    }

    private const val CHUNK = 1 shl 20
    private const val HEX = "0123456789abcdef"
}

// ---------------------------------------------------------------------- state

/** Why a download stopped. The UI turns [kind] into one sentence per locale. */
enum class DownloadErrorKind {
    /** The server answered something other than 200/206, or with a page, not bytes. */
    HTTP,

    /** The connection broke (connect, read, or the socket died mid-file). */
    NETWORK,

    /** Fewer bytes arrived than the model is known to be. */
    SHORT,

    /** The bytes are not a GGUF file — an error page, a redirect body, a different format. */
    NOT_GGUF,

    /** The bytes are a GGUF file, but not *this* file: the SHA-256 disagrees. */
    SHA_MISMATCH,

    /** The server's own length disagrees with the published size. */
    SIZE_MISMATCH,

    /** The phone has no room for the file. */
    DISK,

    /** A download (or an import) was already running. */
    BUSY,
}

/**
 * @param retryable true when re-sending the request may help on its own — a
 *   dropped socket or a 5xx. A wrong checksum or a page instead of a model is
 *   not retried automatically: the next attempt would fetch the same thing.
 */
data class DownloadError(
    val kind: DownloadErrorKind,
    val detail: String = "",
    val retryable: Boolean = false,
    /** HTTP status, when [kind] is [DownloadErrorKind.HTTP]. */
    val code: Int = 0,
    /** Expected / actual byte counts, when the numbers are what failed. */
    val expected: Long = 0L,
    val actual: Long = 0L,
)

/** Everything the Lab needs to draw one download. */
sealed interface DownloadState {

    data object Idle : DownloadState

    data class Running(
        val fileName: String,
        val bytes: Long,
        val total: Long,
        val attempt: Int,
        val attempts: Int,
    ) : DownloadState {
        val fraction: Float
            get() = if (total <= 0L) 0f else (bytes.toDouble() / total).toFloat().coerceIn(0f, 1f)

        val percent: Int get() = (fraction * 100f).toInt().coerceIn(0, 100)

        val bytesLabel: String get() = describeBytes(bytes)

        val totalLabel: String get() = describeBytes(total)
    }

    /** The bytes are all here; the file is being hashed before it is renamed. */
    data class Verifying(val fileName: String, val bytes: Long) : DownloadState

    /** The attempt failed in a way a fresh request may fix; it is about to retry. */
    data class Retrying(val error: DownloadError, val attempt: Int, val attempts: Int) : DownloadState

    data class Ready(val file: File, val bytes: Long, val reused: Boolean) : DownloadState

    data class Failed(val error: DownloadError) : DownloadState

    data object Cancelled : DownloadState
}

// ------------------------------------------------------------------ downloader

/**
 * Downloads [QwenModel.artifact] into the app's model folder, the way Coradian's
 * shop does — with the one thing the shop left out: the checksum.
 *
 * The order is the point of the class, and every step is a test:
 *
 *  1. **Already there?** A file with the model's name, its exact length *and* its
 *     SHA-256 is adopted without a request (`reused = true`), so pressing the
 *     button twice does not fetch 469 MB again.
 *  2. **Room on the phone?** [availableSpace] is asked before the first byte; a
 *     download that cannot fit is refused with [DownloadErrorKind.DISK] instead
 *     of filling the phone.
 *  3. **Write to `.part`.** Bytes go to `<name>.part`, never to the model's name,
 *     so nothing the engine can load exists until the file is complete. Progress
 *     is reported at most every [PROGRESS_MS] and once at the end.
 *  4. **Check the length.** Fewer bytes than published is [DownloadErrorKind.SHORT]
 *     (a dropped connection), and it is retried.
 *  5. **Check the magic.** `GGUF` in the first four bytes, read in Kotlin, so an
 *     HTML error page or a redirect body fails here by name.
 *  6. **Check the SHA-256** of the file on disk against the published digest.
 *     A mismatch deletes the bytes and leaves any model that was already there.
 *  7. **Rename atomically.** `Files.move(ATOMIC_MOVE)` on the same filesystem, so
 *     the engine either sees no file or the whole file.
 *  8. **Retry** a dropped connection or a 5xx up to [attempts] times, with the
 *     [backoffMs] pauses in between; the state says which attempt it is on, and
 *     cancelling the coroutine deletes the partial file.
 *
 * All of it runs on [Dispatchers.IO]. Nothing here touches Android, so the JVM
 * tests run the production code path with a fake transport and, in one test, a
 * real `HttpServer` on localhost.
 */
class TeacherModelDownloader(
    private val directory: () -> File,
    private val transport: DownloadTransport = UrlTransport(),
    private val attempts: Int = 3,
    private val backoffMs: List<Long> = listOf(700L, 2_000L),
    private val sleep: suspend (Long) -> Unit = { delay(it) },
    private val hash: (File) -> String = { Sha256.of(it) },
    private val availableSpace: (File) -> Long = { it.usableSpace },
    private val now: () -> Long = System::currentTimeMillis,
) {

    private val lock = Any()
    private var active = false

    /** True while a download is writing, verifying or retrying. */
    val running: Boolean get() = synchronized(lock) { active }

    @Suppress("TooGenericExceptionCaught")
    suspend fun download(
        artifact: ModelArtifact = QwenModel.artifact,
        onState: (DownloadState) -> Unit = {},
    ): DownloadState = withContext(Dispatchers.IO) {
        synchronized(lock) {
            if (active) {
                val busy = DownloadState.Failed(
                    DownloadError(DownloadErrorKind.BUSY, "a download is already running")
                )
                onState(busy)
                return@withContext busy
            }
            active = true
        }
        try {
            downloadLocked(artifact, onState)
        } finally {
            synchronized(lock) { active = false }
        }
    }

    private suspend fun downloadLocked(
        artifact: ModelArtifact,
        onState: (DownloadState) -> Unit,
    ): DownloadState {
        val dir = directory().apply { if (!exists()) mkdirs() }
        val target = File(dir, artifact.fileName)

        // ① already installed and intact: no request at all.
        if (target.isFile && target.length() == artifact.sizeBytes &&
            hash(target).equals(artifact.sha256, ignoreCase = true)
        ) {
            val ready = DownloadState.Ready(target, target.length(), reused = true)
            onState(ready)
            return ready
        }

        // ② room for it, before anything is written.
        val free = runCatching { availableSpace(dir) }.getOrDefault(Long.MAX_VALUE)
        if (free in 0 until artifact.sizeBytes) {
            val failed = DownloadState.Failed(
                DownloadError(
                    DownloadErrorKind.DISK,
                    "needs ${describeBytes(artifact.sizeBytes)}, ${describeBytes(free)} free",
                    expected = artifact.sizeBytes,
                    actual = free,
                )
            )
            onState(failed)
            return failed
        }

        // ③–⑧ fetch, verify, retry.
        var last: DownloadError? = null
        for (attempt in 1..attempts) {
            currentCoroutineContext().ensureActive()
            try {
                return fetchOnce(artifact, target, attempt, onState)
            } catch (cancelled: CancellationException) {
                onState(DownloadState.Cancelled)
                throw cancelled
            } catch (failure: DownloadFailure) {
                last = failure.error
                val mayRetry = failure.error.retryable && attempt < attempts
                if (!mayRetry) break
                onState(DownloadState.Retrying(failure.error, attempt + 1, attempts))
                sleep(backoffMs.getOrElse(attempt - 1) { backoffMs.lastOrNull() ?: 0L })
            }
        }
        val failed = DownloadState.Failed(
            last ?: DownloadError(DownloadErrorKind.NETWORK, "the download stopped")
        )
        onState(failed)
        return failed
    }

    /** One HTTP attempt. Every failure leaves no `.part` behind. */
    private suspend fun fetchOnce(
        artifact: ModelArtifact,
        target: File,
        attempt: Int,
        onState: (DownloadState) -> Unit,
    ): DownloadState {
        val part = File(target.parentFile, artifact.partName)
        if (part.exists()) part.delete()
        var connection: DownloadConnection? = null
        try {
            connection = try {
                transport.open(artifact.url)
            } catch (error: IOException) {
                throw DownloadFailure(
                    DownloadError(
                        DownloadErrorKind.NETWORK,
                        error.message ?: error.javaClass.simpleName,
                        retryable = true,
                    )
                )
            }

            val code = connection.code
            if (code != 200 && code != 206) {
                throw DownloadFailure(
                    DownloadError(
                        DownloadErrorKind.HTTP,
                        "HTTP $code",
                        // A 5xx or a rate limit may pass on its own; a 403/404 will not.
                        retryable = code >= 500 || code == 408 || code == 429,
                        code = code,
                    )
                )
            }
            val contentType = connection.contentType
            if (contentType.startsWith("text/html", true) ||
                contentType.startsWith("application/json", true) ||
                contentType.startsWith("application/xml", true)
            ) {
                throw DownloadFailure(
                    DownloadError(DownloadErrorKind.HTTP, contentType, retryable = false, code = code)
                )
            }

            val declared = connection.contentLength
            if (declared > 0 && declared != artifact.sizeBytes) {
                throw DownloadFailure(
                    DownloadError(
                        DownloadErrorKind.SIZE_MISMATCH,
                        "server says ${describeBytes(declared)}",
                        expected = artifact.sizeBytes,
                        actual = declared,
                    )
                )
            }
            val total = if (declared > 0) declared else artifact.sizeBytes
            onState(DownloadState.Running(artifact.fileName, 0L, total, attempt, attempts))

            val input = try {
                connection.stream()
            } catch (error: IOException) {
                throw DownloadFailure(
                    DownloadError(DownloadErrorKind.NETWORK, error.message ?: "no body", retryable = true)
                )
            }
            var written = 0L
            var lastReport = 0L
            input.use { source ->
                FileOutputStream(part).use { output ->
                    val buffer = ByteArray(BUFFER)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        // A reset mid-body is the common failure on a phone that
                        // changed network; it is an attempt, not an error.
                        val read = try {
                            source.read(buffer)
                        } catch (error: IOException) {
                            throw DownloadFailure(
                                DownloadError(
                                    DownloadErrorKind.NETWORK,
                                    error.message ?: "the connection was reset",
                                    retryable = true,
                                    actual = written,
                                )
                            )
                        }
                        if (read < 0) break
                        try {
                            output.write(buffer, 0, read)
                        } catch (error: IOException) {
                            throw DownloadFailure(
                                DownloadError(
                                    DownloadErrorKind.DISK,
                                    "write failed: ${error.message ?: error.javaClass.simpleName}",
                                )
                            )
                        }
                        written += read
                        val stamp = now()
                        if (stamp - lastReport >= PROGRESS_MS) {
                            lastReport = stamp
                            onState(DownloadState.Running(artifact.fileName, written, total, attempt, attempts))
                        }
                    }
                    // The bytes must be on the filesystem before they are hashed:
                    // a hash of a page cache entry would verify a file that is not
                    // there yet, and the rename makes it the model.
                    try {
                        output.fd.sync()
                    } catch (error: IOException) {
                        throw DownloadFailure(
                            DownloadError(DownloadErrorKind.DISK, "flush failed: ${error.message ?: "sync"}")
                        )
                    }
                }
            }
            onState(DownloadState.Running(artifact.fileName, written, total, attempt, attempts))

            // ④ length
            if (written != artifact.sizeBytes) {
                throw DownloadFailure(
                    DownloadError(
                        DownloadErrorKind.SHORT,
                        "$written of ${artifact.sizeBytes}",
                        // A dropped connection is the usual cause, and the usual fix.
                        retryable = true,
                        expected = artifact.sizeBytes,
                        actual = written,
                    )
                )
            }

            // ⑤ magic, then ⑥ digest — both on the file that would be renamed.
            // A cancel that landed while the last bytes were still being written
            // must not install a model: the button said stop, and the rename is
            // the one step that cannot be taken back.
            currentCoroutineContext().ensureActive()
            onState(DownloadState.Verifying(artifact.fileName, written))
            if (!hasGgufMagic(part)) {
                throw DownloadFailure(DownloadError(DownloadErrorKind.NOT_GGUF, "no GGUF magic"))
            }
            val digest = hash(part)
            if (!digest.equals(artifact.sha256, ignoreCase = true)) {
                throw DownloadFailure(
                    DownloadError(
                        DownloadErrorKind.SHA_MISMATCH,
                        "sha256 $digest",
                        // The same URL will serve the same wrong bytes: a retry is
                        // the user's decision (the button), not the loop's.
                        retryable = false,
                    )
                )
            }

            // ⑦ the only step that creates a file the engine can load.
            currentCoroutineContext().ensureActive()
            if (!moveAtomically(part, target)) {
                throw DownloadFailure(DownloadError(DownloadErrorKind.DISK, "cannot store the model"))
            }
            val ready = DownloadState.Ready(target, target.length(), reused = false)
            onState(ready)
            return ready
        } finally {
            connection?.disconnect()
            // Any path that did not end in the rename leaves the partial bytes
            // here; a `.part` is never a model, but it is still 469 MB.
            if (part.exists()) part.delete()
        }
    }

    /** Same-filesystem rename: the engine sees no file or the whole file. */
    private fun moveAtomically(part: File, target: File): Boolean = try {
        Files.move(
            part.toPath(),
            target.toPath(),
            StandardCopyOption.REPLACE_EXISTING,
            StandardCopyOption.ATOMIC_MOVE,
        )
        true
    } catch (_: Exception) {
        // A filesystem that refuses ATOMIC_MOVE still gets the rename; the file
        // was written and synced, so this is a rename, not a copy.
        part.renameTo(target)
    }

    /** `GGUF` in the first four bytes, read in Kotlin (no engine, no Android). */
    private fun hasGgufMagic(file: File): Boolean {
        if (file.length() < 8L) return false
        val head = ByteArray(4)
        file.inputStream().use { input -> if (input.read(head) != 4) return false }
        return head[0] == 'G'.code.toByte() && head[1] == 'G'.code.toByte() &&
            head[2] == 'U'.code.toByte() && head[3] == 'F'.code.toByte()
    }

    private class DownloadFailure(val error: DownloadError) : Exception(error.detail)

    companion object {
        /** 256 KB: a 469 MB file is 1874 reads, not 469 M. */
        const val BUFFER = 256 * 1024

        /** Progress at most ~5 times a second; a Compose write per 256 KB is waste. */
        const val PROGRESS_MS = 200L
    }
}
