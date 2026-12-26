package com.corejbh.synapse.core

import com.corejbh.synapse.teacher.BonsaiModel
import com.corejbh.synapse.teacher.DownloadConnection
import com.corejbh.synapse.teacher.DownloadErrorKind
import com.corejbh.synapse.teacher.DownloadState
import com.corejbh.synapse.teacher.DownloadTransport
import com.corejbh.synapse.teacher.LlamaRuntime
import com.corejbh.synapse.teacher.LlamaTeacher
import com.corejbh.synapse.teacher.LoadAttempts
import com.corejbh.synapse.teacher.ModelArtifact
import com.corejbh.synapse.teacher.ModelFetch
import com.corejbh.synapse.teacher.ModelStatus
import com.corejbh.synapse.teacher.Sha256
import com.corejbh.synapse.teacher.TeacherEngineState
import com.corejbh.synapse.teacher.TeacherHealth
import com.corejbh.synapse.teacher.TeacherModelDownloader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files

/**
 * "No model on the phone" with the model on the phone (0.9.0, first run on a phone).
 *
 * What the screen says about the model, from the file and the engine, and a download that
 * no screen can end by going away.
 */
class ModelStatusTest {

    private val dir = Files.createTempDirectory("model").toFile().apply { deleteOnExit() }
    private val file = File(dir, BonsaiModel.FILE_NAME)

    private class Runtime(var loads: Long = 7L, var arch: String = "qwen35", var error: String = "") : LlamaRuntime {
        var asked = 0
        override val available = true
        override fun inspect(path: String) = arch
        override fun load(path: String, contextSize: Int, threads: Int, batch: Int): Long {
            asked++
            return loads
        }
        override fun free(handle: Long) {}
        override fun lastError() = error
        override fun judge(
            handle: Long, prompt: String, prediction: String, reference: String, maxTokens: Int,
            temperature: Float, topP: Float, grammar: String, stats: FloatArray,
        ) = ""
        override fun reply(
            handle: Long, prompt: String, maxTokens: Int, temperature: Float, topP: Float, timeoutMs: Int,
            grammar: String, stats: FloatArray,
        ) = "질문이야?"
    }

    private fun teacher(runtime: Runtime, health: TeacherHealth, attempts: LoadAttempts? = null) =
        LlamaTeacher(runtime, { file.takeIf { it.isFile } }, health, attempts = attempts)

    private fun status(health: TeacherHealth, download: DownloadState = DownloadState.Idle) =
        ModelStatus.of(download, file.takeIf { it.isFile }, health)

    @Test
    fun aModelThatIsOnThePhoneIsNeverCalledMissing() {
        val health = TeacherHealth()
        val llama = teacher(Runtime(), health)
        llama.refreshHealth()
        assertEquals("really none", ModelStatus.Missing, status(health))

        file.writeText("GGUF")
        // A fresh start of the app: nothing was loaded yet.
        llama.refreshHealth()
        assertEquals(TeacherEngineState.MODEL_IDLE, health.state)
        assertFalse(health.label(), health.label().contains("no model"))
        assertEquals(ModelStatus.Resting, status(health))
        assertTrue(llama.usable)

        assertEquals("질문이야?", llama.write("q", "", 8, 0.7f))
        assertEquals(ModelStatus.InUse, status(health))
        // Unloaded to give the memory back.
        llama.close()
        assertEquals(ModelStatus.Resting, status(health))

        file.delete()
        llama.refreshHealth()
        // A file that went away while nothing was loaded shows as missing by the file itself.
        assertEquals(ModelStatus.Missing, status(health))
    }

    @Test
    fun aModelThatDoesNotLoadSaysWhyAndIsLeftAlone() {
        file.writeText("GGUF")
        val health = TeacherHealth()
        val runtime = Runtime(loads = 0L, error = "unknown tensor type")
        val llama = teacher(runtime, health)
        llama.refreshHealth()
        assertNull(llama.write("q", "", 8, 0.7f))
        assertEquals(ModelStatus.LoadFailed("unknown tensor type"), status(health))
        assertFalse("the quiz does not ask it again", llama.usable)
        llama.refreshHealth()
        assertEquals("a look does not hide it", ModelStatus.LoadFailed("unknown tensor type"), status(health))

        runtime.loads = 7L
        llama.forgetFailure()
        llama.preload()
        assertEquals("the user asked again", ModelStatus.InUse, status(health))
    }

    @Test
    fun aLoadThatTookTheAppDownTwiceIsNotTriedAThirdTime() {
        file.writeText("GGUF")
        val mark = File(dir, "mark")
        // What a dead process leaves behind: begun, never cleared.
        repeat(2) { LoadAttempts(mark).begin(file) }
        val health = TeacherHealth()
        val runtime = Runtime()
        val llama = teacher(runtime, health, LoadAttempts(mark))
        llama.refreshHealth()
        assertEquals(ModelStatus.LoadFailed(LlamaTeacher.LOAD_CRASHED), status(health))
        llama.preload()
        assertEquals(0, runtime.asked)

        llama.forgetFailure()
        llama.preload()
        assertEquals(1, runtime.asked)
        assertEquals(ModelStatus.InUse, status(health))
        assertFalse("a load that came back leaves nothing", mark.exists())

        LoadAttempts(mark).begin(file)
        assertFalse("once can be the battery", LoadAttempts(mark).givenUp(file))
        file.writeText("GGUF another file")
        LoadAttempts(mark).begin(file)
        assertFalse("another file starts over", LoadAttempts(mark).givenUp(file))
    }

    @Test
    fun onlyAFileThatCanWriteQuestionsCounts() {
        val old = File(dir, "qwen2.5-0.5b.gguf").apply { writeText("GGUF") }
        assertEquals(ModelStatus.Missing, ModelStatus.of(DownloadState.Idle, old, TeacherHealth()))
        assertEquals(
            ModelStatus.WaitingForWifi,
            ModelStatus.of(DownloadState.WaitingForWifi, old, TeacherHealth()),
        )
    }

    // ---------------------------------------------------------------- the download

    private class Kv : KVStore {
        val map = HashMap<String, String>()
        override fun getString(key: String) = map[key]
        override fun putString(key: String, value: String) { map[key] = value }
    }

    private val body = "GGUF".toByteArray() + ByteArray(4_000) { it.toByte() }
    private val artifact = ModelArtifact("m-bonsai.gguf", "https://example.invalid/m", body.size.toLong(), Sha256.of(body), "r")

    private inner class Net : DownloadTransport {
        var opened = 0
        var broken = false
        override fun open(url: String): DownloadConnection {
            opened++
            if (broken) throw IOException("gone")
            return object : DownloadConnection {
                override val code = 200
                override val contentLength = body.size.toLong()
                override val contentType = "application/octet-stream"
                override fun stream() = ByteArrayInputStream(body)
                override fun disconnect() {}
            }
        }
    }

    private fun fetch(net: Net, kv: Kv, scope: CoroutineScope, ready: MutableList<File>, wifi: () -> Boolean) = ModelFetch(
        scope = scope,
        downloader = TeacherModelDownloader({ dir }, net, sleep = {}, availableSpace = { Long.MAX_VALUE }),
        onWifiNow = wifi,
        kv = kv,
        artifact = artifact,
        onReady = { ready += it },
    )

    private fun ModelFetch.settle() {
        val until = System.nanoTime() + 5_000_000_000L
        while (active && System.nanoTime() < until) Thread.sleep(5)
        assertFalse("still running", active)
    }

    @Test
    fun withoutWifiItWaitsAndStartsByItselfAlsoAfterARestart() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val net = Net()
        val kv = Kv()
        val ready = mutableListOf<File>()
        var wifi = false
        val first = fetch(net, kv, scope, ready) { wifi }
        first.onWifi()
        assertEquals("nobody asked for it", 0, net.opened)

        first.start()
        first.settle()
        assertEquals(DownloadState.WaitingForWifi, first.state.value)
        assertEquals("not a byte on mobile data", 0, net.opened)

        // The app is started again, then the phone joins Wi-Fi.
        val second = fetch(net, kv, scope, ready) { wifi }
        assertEquals(DownloadState.WaitingForWifi, second.state.value)
        wifi = true
        second.onWifi()
        second.settle()
        assertEquals(1, ready.size)
        assertTrue(second.state.value is DownloadState.Ready)
        second.onWifi()
        second.settle()
        assertEquals("once", 1, net.opened)

        // Pressed again with the file there: checked and used, not fetched, even off Wi-Fi.
        wifi = false
        second.start()
        second.settle()
        assertEquals(1, net.opened)
        assertEquals(2, ready.size)
        scope.cancel()
    }

    @Test
    fun aRetryNeverMovesToMobileDataByItself() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val net = Net().apply { broken = true }
        var asked = 0
        // On Wi-Fi for the first attempt only.
        val fetch = fetch(net, Kv(), scope, mutableListOf()) { asked++ == 0 }
        fetch.start()
        fetch.settle()
        assertEquals(1, net.opened)
        assertEquals(DownloadState.WaitingForWifi, fetch.state.value)

        // Unless that is what the user chose.
        val allowed = fetch(Net(), Kv(), scope, mutableListOf()) { false }
        allowed.start(allowMobile = true)
        allowed.settle()
        assertTrue(allowed.state.value is DownloadState.Ready)
        scope.cancel()
    }

    @Test
    fun aDownloadThatFailedForGoodSaysSo() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val net = Net().apply { broken = true }
        val fetch = fetch(net, Kv(), scope, mutableListOf()) { true }
        fetch.start()
        fetch.settle()
        val failed = fetch.state.value as DownloadState.Failed
        assertEquals(DownloadErrorKind.NETWORK, failed.error.kind)
        assertTrue(ModelStatus.of(failed, null, TeacherHealth()) is ModelStatus.DownloadFailed)
        scope.cancel()
    }

    // ------------------------------------------------------- what it is waiting for

    @Test
    fun theScreenSaysWhatTheQuizWaitsFor() {
        fun hold(status: Int, temp: Float, level: Int, charging: Boolean, screen: Boolean) =
            QuizSchedule.hold(ThermalSample(status, temp, level, charging, screen))
        // The phone in the first screenshot.
        assertEquals(QuizSchedule.Hold.HOT, hold(2, 40.7f, 58, charging = false, screen = true))
        assertEquals(QuizSchedule.Hold.IN_HAND, hold(0, 33f, 58, charging = false, screen = true))
        assertEquals(QuizSchedule.Hold.WARM, hold(0, 37.4f, 58, charging = true, screen = true))
        assertEquals(QuizSchedule.Hold.LOW_BATTERY, hold(0, 30f, 25, charging = false, screen = false))
        assertEquals(QuizSchedule.Hold.LOW_BATTERY, hold(0, 30f, 12, charging = true, screen = false))
        assertNull(hold(0, 33f, 58, charging = true, screen = true))
        assertNull(hold(0, 33f, 58, charging = false, screen = false))
    }

    @Test
    fun aModelNeverJudgesInTheHand() {
        assertTrue(WakeSleep.shouldDrain(GuardMode.NORMAL, WakeSleep.IDLE_EVERY, 1, true))
        assertFalse(WakeSleep.shouldDrain(GuardMode.NORMAL, WakeSleep.IDLE_EVERY, 1, true, usesModel = true))
        assertTrue(WakeSleep.shouldDrain(GuardMode.BURST, 1, 1, true, usesModel = true))
    }
}
