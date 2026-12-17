package com.corejbh.synapse.core

import com.corejbh.synapse.teacher.DownloadConnection
import com.corejbh.synapse.teacher.DownloadErrorKind
import com.corejbh.synapse.teacher.DownloadState
import com.corejbh.synapse.teacher.DownloadTransport
import com.corejbh.synapse.teacher.LlamaRuntime
import com.corejbh.synapse.teacher.LlamaTeacher
import com.corejbh.synapse.teacher.ModelArtifact
import com.corejbh.synapse.teacher.QwenModel
import com.corejbh.synapse.teacher.Sha256
import com.corejbh.synapse.teacher.TeacherEngineState
import com.corejbh.synapse.teacher.TeacherHealth
import com.corejbh.synapse.teacher.TeacherModelDownloader
import com.corejbh.synapse.teacher.UrlTransport
import com.corejbh.synapse.teacher.describeBytes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * v0.6.1 — the in-app Qwen download, driven the way the phone drives it.
 *
 * Everything under test is production code: [TeacherModelDownloader] with its
 * `.part` file, its retries, its magic and SHA-256 checks, and [LlamaTeacher]'s
 * load policy. Only the far ends are fakes — a [FakeTransport] that can serve
 * bytes, end them early, reset the connection or answer a page instead, and a
 * [FakeRuntime] standing in for llama.cpp. One pair of tests does not fake the
 * HTTP layer at all: a real `com.sun.net.httpserver.HttpServer` on localhost
 * serves the bytes through [UrlTransport], so `HttpURLConnection`, the
 * `Content-Length` reading and the redirect-friendly settings are exercised too.
 *
 * The five questions the brief asks are each a test here:
 *
 *  * progress reaches the UI (monotone bytes, 100 % at the end);
 *  * a dropped network is retried and the retry succeeds;
 *  * a file without the `GGUF` magic is refused and never becomes a model;
 *  * a file whose SHA-256 is not the published one is refused, and the model the
 *    user already had is left alone;
 *  * a good download leaves `MODEL_READY` (through `preload()`, the call the Lab
 *    makes on IO right after the last byte).
 */
class TeacherModelDownloadTest {

    // ---------------------------------------------------------------- fixtures

    private val tempDirs = mutableListOf<File>()

    @After
    fun cleanUp() {
        tempDirs.forEach { dir -> dir.deleteRecursively() }
        tempDirs.clear()
    }

    private fun tempDir(): File =
        Files.createTempDirectory("synapse-download").toFile().also { tempDirs += it }

    private fun ggufBody(size: Int, seed: Int = 7): ByteArray {
        val bytes = ByteArray(size)
        bytes[0] = 'G'.code.toByte()
        bytes[1] = 'G'.code.toByte()
        bytes[2] = 'U'.code.toByte()
        bytes[3] = 'F'.code.toByte()
        for (i in 4 until size) bytes[i] = (seed + i * 31).toByte()
        return bytes
    }

    private fun artifactFor(bytes: ByteArray, name: String = "test-qwen.gguf"): ModelArtifact =
        ModelArtifact(
            fileName = name,
            url = "https://example.invalid/$name",
            sizeBytes = bytes.size.toLong(),
            sha256 = Sha256.of(bytes),
        )

    /**
     * One scripted response. [serveBytes] is how many bytes the body actually
     * carries (a short file), [failAfter] is where the socket is reset, and
     * [contentLength] is what `Content-Length` claims (which is the published
     * size unless a test lies about it).
     */
    private class FakeConnection(
        private val bytes: ByteArray,
        override val code: Int = 200,
        override val contentType: String = "application/octet-stream",
        override val contentLength: Long = bytes.size.toLong(),
        private val serveBytes: Int = bytes.size,
        private val failAfter: Int = -1,
    ) : DownloadConnection {

        var disconnected = false
            private set

        override fun stream(): InputStream = object : InputStream() {
            private var position = 0

            override fun read(): Int {
                val one = ByteArray(1)
                return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (failAfter in 0..position) throw IOException("connection reset at $position")
                if (position >= serveBytes) return -1
                val room = if (failAfter > position) minOf(length, failAfter - position) else length
                val count = minOf(room, serveBytes - position, buffer.size - offset)
                if (count <= 0) return -1
                System.arraycopy(bytes, position, buffer, offset, count)
                position += count
                return count
            }
        }

        override fun disconnect() {
            disconnected = true
        }
    }

    private class FakeTransport(private val script: (call: Int) -> DownloadConnection) : DownloadTransport {
        val opens = AtomicInteger()
        val urls = mutableListOf<String>()

        override fun open(url: String): DownloadConnection {
            urls += url
            return script(opens.incrementAndGet())
        }
    }

    private fun downloader(
        dir: File,
        transport: DownloadTransport,
        attempts: Int = 3,
        space: Long = Long.MAX_VALUE,
        clock: () -> Long = System::currentTimeMillis,
    ): TeacherModelDownloader = TeacherModelDownloader(
        directory = { dir },
        transport = transport,
        attempts = attempts,
        sleep = { },
        availableSpace = { space },
        now = clock,
    )

    private fun partOf(dir: File, name: String = "test-qwen.gguf") = File(dir, "$name.part")

    // ------------------------------------------------------- ① a clean download

    @Test
    fun aVerifiedDownloadLandsAsTheModel() {
        val bytes = ggufBody(64 * 1024)
        val dir = tempDir()
        val transport = FakeTransport { FakeConnection(bytes) }
        val states = mutableListOf<DownloadState>()

        val outcome = runBlocking {
            downloader(dir, transport).download(artifactFor(bytes)) { states += it }
        }

        val ready = outcome as? DownloadState.Ready
        assertNotNull("a verified download must end Ready", ready)
        assertNotNull(ready)
        assertFalse("nothing was downloaded before this test", ready!!.reused)
        assertEquals(bytes.size.toLong(), ready.file.length())
        assertArrayEquals(bytes, ready.file.readBytes())
        assertFalse("the .part file must not survive the rename", partOf(dir).exists())
        assertEquals("one request is enough", 1, transport.opens.get())

        // The states the Lab draws: a bar while bytes move, a verify line, then Ready.
        assertTrue(states.first() is DownloadState.Running)
        assertTrue(states.any { it is DownloadState.Verifying })
        assertTrue(states.last() is DownloadState.Ready)

        val running = states.filterIsInstance<DownloadState.Running>()
        assertTrue("progress must be reported at least at start and end", running.size >= 2)
        running.zipWithNext().forEach { (before, after) ->
            assertTrue("bytes must never go backwards", after.bytes >= before.bytes)
            assertTrue("the fraction must be within the bar", after.fraction in 0f..1f)
        }
        assertEquals(1f, running.last().fraction, 0.0001f)
        assertEquals(100, running.last().percent)
        assertEquals(bytes.size.toLong(), running.last().bytes)
    }

    @Test
    fun aFileAlreadyOnThePhoneIsAdoptedWithoutANetworkRequest() {
        val bytes = ggufBody(48 * 1024)
        val dir = tempDir()
        File(dir, "test-qwen.gguf").writeBytes(bytes)
        val transport = FakeTransport { error("no request may be made") }

        val outcome = runBlocking { downloader(dir, transport).download(artifactFor(bytes)) }

        val ready = outcome as? DownloadState.Ready
        assertNotNull(ready)
        assertTrue("an intact copy is reused, not fetched again", ready!!.reused)
        assertEquals(0, transport.opens.get())
        assertArrayEquals(bytes, File(dir, "test-qwen.gguf").readBytes())
    }

    @Test
    fun aDamagedCopyOnThePhoneIsReplacedByTheVerifiedOne() {
        val bytes = ggufBody(32 * 1024, seed = 3)
        val dir = tempDir()
        // Same name, same length, different content: only the checksum can tell.
        val damaged = bytes.copyOf()
        damaged[damaged.size - 1] = (damaged[damaged.size - 1] + 1).toByte()
        File(dir, "test-qwen.gguf").writeBytes(damaged)
        val transport = FakeTransport { FakeConnection(bytes) }

        val outcome = runBlocking { downloader(dir, transport).download(artifactFor(bytes)) }

        val ready = outcome as? DownloadState.Ready
        assertNotNull(ready)
        assertFalse(ready!!.reused)
        assertEquals(1, transport.opens.get())
        assertArrayEquals(bytes, File(dir, "test-qwen.gguf").readBytes())
    }

    // ------------------------------------------------------ ② network + retries

    @Test
    fun aDroppedConnectionIsRetriedAndTheSecondAttemptSucceeds() {
        val bytes = ggufBody(64 * 1024)
        val dir = tempDir()
        val transport = FakeTransport { call ->
            if (call == 1) FakeConnection(bytes, failAfter = 4_096) else FakeConnection(bytes)
        }
        val states = mutableListOf<DownloadState>()

        val outcome = runBlocking {
            downloader(dir, transport).download(artifactFor(bytes)) { states += it }
        }

        assertTrue(outcome is DownloadState.Ready)
        assertEquals("the reset is an attempt, not a failure", 2, transport.opens.get())
        assertTrue(states.any { it is DownloadState.Retrying })
        assertFalse(partOf(dir).exists())
        assertArrayEquals(bytes, File(dir, "test-qwen.gguf").readBytes())
    }

    @Test
    fun aConnectionThatAlwaysResetsIsReportedAfterEveryAttempt() {
        val bytes = ggufBody(32 * 1024)
        val dir = tempDir()
        val transport = FakeTransport { FakeConnection(bytes, failAfter = 1_024) }

        val outcome = runBlocking { downloader(dir, transport, attempts = 3).download(artifactFor(bytes)) }

        val failed = outcome as? DownloadState.Failed
        assertNotNull(failed)
        assertEquals(DownloadErrorKind.NETWORK, failed!!.error.kind)
        assertEquals("three attempts, then stop", 3, transport.opens.get())
        assertFalse(partOf(dir).exists())
        assertFalse(File(dir, "test-qwen.gguf").exists())
    }

    @Test
    fun aFileThatEndsEarlyIsRetriedAndThenReportedAsShort() {
        val bytes = ggufBody(32 * 1024)
        val dir = tempDir()
        // The server keeps its Content-Length but the body stops at 1000 bytes,
        // which is what a dropped connection looks like to the reader.
        val transport = FakeTransport { FakeConnection(bytes, serveBytes = 1_000) }

        val outcome = runBlocking { downloader(dir, transport, attempts = 3).download(artifactFor(bytes)) }

        val failed = outcome as? DownloadState.Failed
        assertNotNull(failed)
        assertEquals(DownloadErrorKind.SHORT, failed!!.error.kind)
        assertEquals(bytes.size.toLong(), failed.error.expected)
        assertEquals(1_000L, failed.error.actual)
        assertEquals(3, transport.opens.get())
        assertFalse(partOf(dir).exists())
        assertFalse(File(dir, "test-qwen.gguf").exists())
    }

    @Test
    fun aServerErrorIsRetriedButAClientErrorIsNot() {
        val bytes = ggufBody(1_024)
        val dir = tempDir()
        val server = FakeTransport { FakeConnection(bytes, code = 500) }
        val serverOutcome = runBlocking { downloader(dir, server).download(artifactFor(bytes)) }
        assertTrue(serverOutcome is DownloadState.Failed)
        assertEquals(DownloadErrorKind.HTTP, (serverOutcome as DownloadState.Failed).error.kind)
        assertEquals(500, serverOutcome.error.code)
        assertEquals("a 5xx may pass on its own", 3, server.opens.get())

        val dir2 = tempDir()
        val notFound = FakeTransport { FakeConnection(bytes, code = 404) }
        val notFoundOutcome = runBlocking { downloader(dir2, notFound).download(artifactFor(bytes)) }
        assertTrue(notFoundOutcome is DownloadState.Failed)
        assertEquals(404, (notFoundOutcome as DownloadState.Failed).error.code)
        assertEquals("a 404 will not fix itself", 1, notFound.opens.get())
        assertFalse(partOf(dir2).exists())
    }

    @Test
    fun anHtmlPageInsteadOfAModelIsRefusedWithoutRetrying() {
        val bytes = "<html><body>sign in to the network</body></html>".toByteArray()
        val dir = tempDir()
        val transport = FakeTransport {
            FakeConnection(bytes, contentType = "text/html; charset=utf-8")
        }

        val outcome = runBlocking { downloader(dir, transport).download(artifactFor(bytes)) }

        val failed = outcome as? DownloadState.Failed
        assertNotNull(failed)
        assertEquals(DownloadErrorKind.HTTP, failed!!.error.kind)
        assertTrue(failed.error.detail.startsWith("text/html"))
        assertEquals("a captive portal is not retried", 1, transport.opens.get())
        assertFalse(File(dir, "test-qwen.gguf").exists())
    }

    // ------------------------------------------------------- ③ the magic header

    @Test
    fun aFileWithoutTheGgufMagicIsRefusedAndNeverBecomesAModel() {
        val bytes = ByteArray(8 * 1024) { (it * 7).toByte() } // right size, right hash, not a GGUF
        val dir = tempDir()
        val transport = FakeTransport { FakeConnection(bytes) }
        val states = mutableListOf<DownloadState>()

        val outcome = runBlocking {
            downloader(dir, transport).download(artifactFor(bytes)) { states += it }
        }

        val failed = outcome as? DownloadState.Failed
        assertNotNull(failed)
        assertEquals(DownloadErrorKind.NOT_GGUF, failed!!.error.kind)
        assertEquals("the magic is checked before the checksum", 1, transport.opens.get())
        assertTrue(states.any { it is DownloadState.Verifying })
        assertFalse("no model may exist at the target name", File(dir, "test-qwen.gguf").exists())
        assertFalse(partOf(dir).exists())
        assertTrue(dir.listFiles().orEmpty().isEmpty())
    }

    // ------------------------------------------------------------ ④ the digest

    @Test
    fun aWrongChecksumIsRefusedAndTheModelAlreadyOnThePhoneSurvives() {
        val old = ggufBody(16 * 1024, seed = 1)
        val fresh = ggufBody(32 * 1024, seed = 2)
        val dir = tempDir()
        File(dir, "test-qwen.gguf").writeBytes(old)
        val wrong = ModelArtifact(
            fileName = "test-qwen.gguf",
            url = "https://example.invalid/test-qwen.gguf",
            sizeBytes = fresh.size.toLong(),
            sha256 = "0".repeat(64),
        )
        val transport = FakeTransport { FakeConnection(fresh) }

        val outcome = runBlocking { downloader(dir, transport).download(wrong) }

        val failed = outcome as? DownloadState.Failed
        assertNotNull(failed)
        assertEquals(DownloadErrorKind.SHA_MISMATCH, failed!!.error.kind)
        assertEquals("the same URL would serve the same bytes", 1, transport.opens.get())
        assertArrayEquals("the user's model was not touched", old, File(dir, "test-qwen.gguf").readBytes())
        assertFalse("the verified-but-wrong bytes are gone", partOf(dir).exists())
    }

    @Test
    fun anAnnouncedSizeThatDisagreesWithThePublishedOneIsRefusedBeforeWriting() {
        val bytes = ggufBody(8 * 1024)
        val dir = tempDir()
        val transport = FakeTransport { FakeConnection(bytes) }
        val wrong = artifactFor(bytes).copy(sizeBytes = bytes.size + 4_096L)

        val outcome = runBlocking { downloader(dir, transport).download(wrong) }

        val failed = outcome as? DownloadState.Failed
        assertNotNull(failed)
        assertEquals(DownloadErrorKind.SIZE_MISMATCH, failed!!.error.kind)
        assertEquals(bytes.size.toLong(), failed!!.error.actual)
        assertTrue("nothing was written", dir.listFiles().orEmpty().isEmpty())
    }

    // ------------------------------------------------------- ⑤ space and cancel

    @Test
    fun aPhoneWithoutRoomIsToldBeforeAnythingIsWritten() {
        val bytes = ggufBody(64 * 1024)
        val dir = tempDir()
        val transport = FakeTransport { error("no request may be made") }

        val outcome = runBlocking {
            downloader(dir, transport, space = 1_024).download(artifactFor(bytes))
        }

        val failed = outcome as? DownloadState.Failed
        assertNotNull(failed)
        assertEquals(DownloadErrorKind.DISK, failed!!.error.kind)
        assertEquals(bytes.size.toLong(), failed.error.expected)
        assertEquals(0, transport.opens.get())
        assertTrue(dir.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun cancellingMidDownloadLeavesNothingBehind() {
        val bytes = ggufBody(4 * 1024 * 1024)
        val dir = tempDir()
        var tick = 0L
        val transport = FakeTransport { FakeConnection(bytes) }
        // A clock that always advances makes every read report progress, so the
        // cancel below lands while bytes are still moving.
        val downloader = downloader(dir, transport, clock = { tick += 1_000; tick })
        val moved = CountDownLatch(1)

        runBlocking {
            val job = launch(Dispatchers.IO) {
                downloader.download(artifactFor(bytes)) { state ->
                    if (state is DownloadState.Running && state.bytes in 1 until state.total) moved.countDown()
                }
            }
            assertTrue("the download must start moving", moved.await(5, TimeUnit.SECONDS))
            job.cancel()
            job.join()
            assertTrue("the job must be cancelled, not completed", job.isCancelled)
        }

        assertFalse("no .part may survive a cancel", partOf(dir).exists())
        assertFalse("no model may appear from a cancelled download", File(dir, "test-qwen.gguf").exists())
        assertFalse(downloader.running)
    }

    @Test
    fun aSecondDownloadWhileOneIsRunningIsRefused() {
        val bytes = ggufBody(32 * 1024)
        val dir = tempDir()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val opens = AtomicInteger()
        val transport = object : DownloadTransport {
            override fun open(url: String): DownloadConnection {
                if (opens.incrementAndGet() == 1) {
                    started.countDown()
                    release.await(5, TimeUnit.SECONDS)
                }
                return FakeConnection(bytes)
            }
        }
        val downloader = downloader(dir, transport)

        runBlocking {
            val first = async(Dispatchers.IO) { downloader.download(artifactFor(bytes)) }
            assertTrue("the first download must be running", started.await(5, TimeUnit.SECONDS))
            assertTrue(downloader.running)
            val second = withContext(Dispatchers.IO) { downloader.download(artifactFor(bytes)) }
            val refused = second as? DownloadState.Failed
            assertNotNull(refused)
            assertEquals(DownloadErrorKind.BUSY, refused!!.error.kind)
            assertEquals("the second attempt never reached the network", 1, opens.get())

            release.countDown()
            assertTrue(first.await() is DownloadState.Ready)
            assertFalse(downloader.running)
        }
    }

    // ----------------------------------------------- ⑥ the published Qwen file

    @Test
    fun theQwenArtifactIsThePublishedFile() {
        val artifact = QwenModel.artifact
        assertEquals("qwen2.5-0.5b-instruct-q4_k_m.gguf", artifact.fileName)
        assertEquals("qwen2.5-0.5b-instruct-q4_k_m.gguf.part", artifact.partName)
        assertEquals(491_400_032L, artifact.sizeBytes)
        assertEquals(
            "74a4da8c9fdbcd15bd1f6d01d621410d31c6fc00986f5eb687824e7b93d7a9db",
            artifact.sha256,
        )
        assertEquals(64, artifact.sha256.length)
        assertTrue(artifact.sha256.all { it in "0123456789abcdef" })
        assertTrue(
            artifact.url.startsWith(
                "https://huggingface.co/Qwen/Qwen2.5-0.5B-Instruct-GGUF/resolve/"
            )
        )
        assertTrue("the URL is pinned to the commit the digest describes", artifact.url.contains(QwenModel.REVISION))
        assertTrue(artifact.url.endsWith("/qwen2.5-0.5b-instruct-q4_k_m.gguf"))
        assertEquals("469 MB", artifact.sizeLabel)
    }

    @Test
    fun sha256MatchesTheReferenceVector() {
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            Sha256.of("abc".toByteArray()),
        )
    }

    @Test
    fun byteLabelsReadAsSizes() {
        assertEquals("0 B", describeBytes(0))
        assertEquals("1 KB", describeBytes(1_024))
        assertEquals("469 MB", describeBytes(491_400_032L))
        assertEquals("1.0 GB", describeBytes(1_073_741_824L))
    }

    // ------------------------------------------------- ⑦ a real HTTP socket

    @Test
    fun aRealHttpServerDownloadVerifiesAndLands() {
        val bytes = ggufBody(128 * 1024)
        val dir = tempDir()
        LocalModelServer(bytes, status = 200).use { server ->
            val artifact = ModelArtifact(
                fileName = "real.gguf",
                url = "http://127.0.0.1:${server.port}/model.gguf",
                sizeBytes = bytes.size.toLong(),
                sha256 = Sha256.of(bytes),
            )
            val states = mutableListOf<DownloadState>()
            val outcome = runBlocking {
                TeacherModelDownloader(
                    directory = { dir },
                    transport = UrlTransport(connectTimeoutMs = 5_000, readTimeoutMs = 5_000),
                ).download(artifact) { states += it }
            }

            val ready = outcome as? DownloadState.Ready
            assertNotNull("HttpURLConnection must deliver the model", ready)
            assertArrayEquals(bytes, ready!!.file.readBytes())
            assertFalse(File(dir, "real.gguf.part").exists())
            assertTrue(states.any { it is DownloadState.Verifying })
            assertEquals(1f, states.filterIsInstance<DownloadState.Running>().last().fraction, 0.0001f)
        }
    }

    @Test
    fun aPartialContentResponseIsAccepted() {
        val bytes = ggufBody(64 * 1024, seed = 5)
        val dir = tempDir()
        LocalModelServer(bytes, status = 206).use { server ->
            val artifact = ModelArtifact(
                fileName = "partial.gguf",
                url = "http://127.0.0.1:${server.port}/model.gguf",
                sizeBytes = bytes.size.toLong(),
                sha256 = Sha256.of(bytes),
            )
            val outcome = runBlocking {
                TeacherModelDownloader(
                    directory = { dir },
                    transport = UrlTransport(connectTimeoutMs = 5_000, readTimeoutMs = 5_000),
                ).download(artifact)
            }
            assertTrue("206 with the whole body is a complete download", outcome is DownloadState.Ready)
            assertArrayEquals(bytes, File(dir, "partial.gguf").readBytes())
        }
    }

    /**
     * A one-shot HTTP/1.1 server on a real localhost socket.
     *
     * `com.sun.net.httpserver` is not on the Android unit-test classpath (the
     * module compiles against `android.jar`), so this speaks the protocol by hand:
     * read the request headers, answer with the status, a `Content-Length` and the
     * body, then close. That is enough for [UrlTransport] to be tested through
     * `HttpURLConnection` — the code that actually runs on the phone.
     */
    private class LocalModelServer(
        private val bytes: ByteArray,
        private val status: Int = 200,
    ) : Closeable {

        private val socket = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))

        val port: Int get() = socket.localPort

        private val worker = Thread { serve() }.apply {
            isDaemon = true
            name = "local-model-server"
            start()
        }

        private fun serve() {
            try {
                socket.accept().use { client ->
                    val reader = client.getInputStream().bufferedReader()
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    val head = buildString {
                        append("HTTP/1.1 $status ").append(if (status == 206) "Partial Content" else "OK").append("\r\n")
                        append("Content-Type: application/octet-stream\r\n")
                        append("Content-Length: ").append(bytes.size).append("\r\n")
                        if (status == 206) {
                            append("Content-Range: bytes 0-")
                                .append(bytes.size - 1).append('/').append(bytes.size).append("\r\n")
                        }
                        append("Connection: close\r\n\r\n")
                    }
                    val out = client.getOutputStream()
                    out.write(head.toByteArray())
                    out.write(bytes)
                    out.flush()
                }
            } catch (_: IOException) {
                // The client closing first is not a test failure.
            }
        }

        override fun close() {
            runCatching { socket.close() }
            worker.join(2_000)
        }
    }

    // ------------------------------------------ ⑧ the transition to MODEL_READY

    @Test
    fun aFinishedDownloadTurnsTheEngineReadyThroughPreload() {
        val bytes = ggufBody(96 * 1024)
        val dir = tempDir()
        val artifact = artifactFor(bytes)
        val outcome = runBlocking {
            downloader(dir, FakeTransport { FakeConnection(bytes) }).download(artifact)
        }
        assertTrue(outcome is DownloadState.Ready)

        // What the Lab does after the last state: configure(path), then
        // reloadTeacherModel(warmUp = true) → LlamaTeacher.preload().
        val health = TeacherHealth()
        val runtime = FakeRuntime()
        val llama = LlamaTeacher(
            runtime = runtime,
            modelFile = { File(dir, artifact.fileName) },
            health = health,
        )

        assertEquals(TeacherEngineState.MODEL_READY, llama.preload())
        assertEquals(TeacherEngineState.MODEL_READY, health.state)
        assertTrue(health.label().contains(artifact.fileName))
        assertEquals(artifact.sizeBytes / (1024 * 1024), health.modelBytes / (1024 * 1024))
        assertEquals("the file is loaded once", 1, runtime.loads.get())

        // A second preload reuses the session; the Lab's Free model button is
        // what forces a new load.
        llama.preload()
        assertEquals(1, runtime.loads.get())
    }

    @Test
    fun aDownloadThatNeverFinishedLeavesTheEngineWithoutAModel() {
        val dir = tempDir()
        val bytes = ggufBody(8 * 1024)
        val outcome = runBlocking {
            downloader(dir, FakeTransport { FakeConnection(bytes, serveBytes = 100) })
                .download(artifactFor(bytes))
        }
        assertTrue(outcome is DownloadState.Failed)

        val health = TeacherHealth()
        val llama = LlamaTeacher(
            runtime = FakeRuntime(),
            modelFile = { File(dir, "test-qwen.gguf").takeIf { it.isFile } },
            health = health,
        )
        assertEquals(TeacherEngineState.MODEL_MISSING, llama.preload())
        assertEquals(TeacherEngineState.MODEL_MISSING, health.state)
    }

    /** llama.cpp as far as [LlamaTeacher] is concerned: a header, a handle, no prompt. */
    private class FakeRuntime(
        private val architecture: String = "qwen2",
        private val loadHandle: Long = 7L,
    ) : LlamaRuntime {
        val inspects = AtomicInteger()
        val loads = AtomicInteger()

        override val available: Boolean = true

        override fun inspect(path: String): String {
            inspects.incrementAndGet()
            return architecture
        }

        override fun load(path: String, contextSize: Int, threads: Int, batch: Int): Long {
            loads.incrementAndGet()
            return loadHandle
        }

        override fun free(handle: Long) = Unit

        override fun lastError(): String = ""

        override fun judge(
            handle: Long,
            prompt: String,
            prediction: String,
            reference: String,
            maxTokens: Int,
            temperature: Float,
            topP: Float,
            grammar: String,
            stats: FloatArray,
        ): String = ""
    }
}
