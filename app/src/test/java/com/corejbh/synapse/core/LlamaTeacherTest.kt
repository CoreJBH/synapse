package com.corejbh.synapse.core

import com.corejbh.synapse.teacher.FallbackTeacher
import com.corejbh.synapse.teacher.CpuProfile
import com.corejbh.synapse.teacher.LlamaRuntime
import com.corejbh.synapse.teacher.LlamaTeacher
import com.corejbh.synapse.teacher.TeacherEngineState
import com.corejbh.synapse.teacher.TeacherHealth
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Stage B follow-up — the 0.5B teacher connected to the real bridge.
 *
 * The phone's llama.cpp is replaced by a [FakeLlama] that answers exactly what
 * the test says, but **everything above it is production code**: the same
 * [LlamaTeacher] load policy, the same [FallbackTeacher], the same
 * [TeacherBridge] gates, the same [ConfidenceCalibrator] and
 * [TeacherTelemetry]. So these tests answer the questions the brief asks:
 *
 *   * does a missing model leave a working teacher behind (rule-based) without a
 *     crash, and is that visible as `MODEL_MISSING`?
 *   * does a model that emits garbage count as malformed instead of passing?
 *   * does a confident-sounding answer with poor token support land in
 *     quarantine at 0.65?
 *   * are latency, tokens and thermal/memory actually measured, per batch?
 */
class LlamaTeacherTest {

    // ---------------------------------------------------------------- fakes

    private class MapKV : KVStore {
        val map = HashMap<String, String>()
        override fun getString(key: String): String? = map[key]
        override fun putString(key: String, value: String) { map[key] = value }
    }

    private class FakeCore : TeacherCoreApi {
        var prediction = ""
        var serial = -1
        var scorePpm = 0
        var novel = true
        var refuseTeach = false
        val taught = mutableListOf<String>()
        var state = byteArrayOf(1)

        override fun captureSnapshot(prompt: String, topic: String): BeforeSnapshot = BeforeSnapshot(
            prompt = prompt,
            topic = topic,
            prediction = prediction,
            serial = serial,
            scorePpm = scorePpm,
            tier = 0,
            novel = novel,
            uncertain = serial <= 0 || scorePpm < SynapseTeacherCore.RECALL_THRESHOLD_PPM,
            capturedAtMs = 0L,
        )

        override fun applyCorrection(text: String): Int {
            if (refuseTeach) return -1
            taught += text
            state = state + byteArrayOf(text.length.toByte())
            return taught.size
        }

        override fun captureEngineState(): ByteArray? = state.copyOf()
        override fun restoreEngineState(bytes: ByteArray): Boolean { state = bytes.copyOf(); return true }
        override fun flush() {}
    }

    /** llama.cpp, as far as the engine class is concerned. */
    private class FakeLlama(
        var inspectAnswer: String = "qwen2",
        var loadResult: Long = 42L,
        var error: String = "",
        var answer: String = "",
        var replyAnswer: String = "",
        var stats: FloatArray = floatArrayOf(40f, -0.1f, 800f),
        var onJudge: ((String) -> Unit)? = null,
    ) : LlamaRuntime {
        /**
         * The engine's presence — counted. On the phone a read of this property
         * is what loads `libsynapse_llama.so`, so the ordering test below watches
         * the count instead of the value.
         */
        var availableValue = true
        var availableReads = 0
        override var available: Boolean
            get() {
                availableReads++
                return availableValue
            }
            set(value) {
                availableValue = value
            }
        var loads = 0
        var frees = 0
        var inspects = 0
        var lastContextSize = -1
        var lastThreads = -1
        var lastMaxTokens = -1
        val prompts = mutableListOf<Triple<String, String, String>>()
        val grammars = mutableListOf<String>()

        // v0.6.8 — the auxiliary Chat reply path.
        var replyCalls: Int = 0
        var lastReplyPrompt: String = ""
        var lastReplyMaxTokens: Int = -1
        var lastReplyTimeoutMs: Int = -1
        var onReply: (() -> Unit)? = null

        override fun inspect(path: String): String { inspects++; return inspectAnswer }

        override fun load(path: String, contextSize: Int, threads: Int, batch: Int): Long {
            loads++
            lastContextSize = contextSize
            lastThreads = threads
            return loadResult
        }

        override fun free(handle: Long) { frees++ }

        override fun lastError(): String = error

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
        ): String {
            prompts += Triple(prompt, prediction, reference)
            grammars += grammar
            lastMaxTokens = maxTokens
            onJudge?.invoke(prompt)
            for (i in stats.indices) stats[i] = this.stats.getOrElse(i) { Float.NaN }
            return answer
        }

        override fun reply(
            handle: Long,
            prompt: String,
            maxTokens: Int,
            temperature: Float,
            topP: Float,
            timeoutMs: Int,
            grammar: String,
            stats: FloatArray,
        ): String {
            replyCalls++
            lastReplyPrompt = prompt
            lastReplyMaxTokens = maxTokens
            lastReplyTimeoutMs = timeoutMs
            onReply?.invoke()
            for (i in stats.indices) stats[i] = Float.NaN
            return replyAnswer
        }
    }

    private fun json(
        verdict: String = "CORRECT",
        correction: String = "콩이",
        reward: String = "0.3",
        confidence: String = "0.9",
        origin: String = "TEACHER_HINT",
    ): String = "{\"verdict\":\"$verdict\",\"correction\":\"$correction\",\"reward\":$reward," +
        "\"confidence\":$confidence,\"originTag\":\"$origin\"}"

    private fun modelFile(bytes: Int = 4096): File {
        val file = File.createTempFile("teacher", ".gguf")
        file.deleteOnExit()
        file.writeBytes(ByteArray(bytes))
        return file
    }

    private class Rig(
        val runtime: FakeLlama,
        val health: TeacherHealth,
        val telemetry: TeacherTelemetry,
        val core: FakeCore,
        val bridge: TeacherBridge,
        val engine: FallbackTeacher,
    )

    private fun rig(
        runtime: FakeLlama = FakeLlama(),
        model: File? = null,
        thermalSamples: List<ThermalSample?> = emptyList(),
        memory: Long = 0,
    ): Rig {
        val health = TeacherHealth()
        val telemetry = TeacherTelemetry()
        val llama = LlamaTeacher(runtime = runtime, modelFile = { model }, health = health)
        val engine = FallbackTeacher(primary = llama, health = health) { telemetry.onFallback() }
        val core = FakeCore()
        val samples = ArrayDeque(thermalSamples)
        val bridge = TeacherBridge.forDevice(
            kv = MapKV(),
            core = core,
            engine = engine,
            telemetry = telemetry,
            calibrator = ConfidenceCalibrator(),
            thermal = { samples.removeFirstOrNull() },
            memory = { memory },
        )
        bridge.teacherEnabled = true
        return Rig(runtime, health, telemetry, core, bridge, engine)
    }

    private fun offer(bridge: TeacherBridge, prompt: String, reference: String = "콩이") {
        bridge.observe(prompt = prompt, userStated = false, reason = OfferReason.POST_TURN, reference = reference)
    }

    // ---------------------------------------------------- no model, no crash

    @Test
    fun aPhoneWithNoModelStillHasATeacher() {
        val r = rig(model = null)
        offer(r.bridge, "강아지 이름은 뭐야")
        val result = r.bridge.drain()

        assertEquals(1, result.judged)
        assertEquals(TeacherEngineState.MODEL_MISSING, r.health.state)
        assertEquals(0, r.runtime.loads)
        assertEquals(0, r.runtime.inspects)
        // The rule-based teacher answered, and the health line says why.
        assertEquals(1, r.engine.fallbacks)
        assertTrue(r.health.label().startsWith("rule-based-device"))
        // Rule-based CORRECT at 0.68 on a novel case is inside the gate: applied.
        assertEquals(1, result.applied)
        // No logits from the rule-based teacher: the calibration signal is absent,
        // and the telemetry counts the call anyway.
        assertEquals(1, r.telemetry.summary().calls)
        assertEquals(0, r.telemetry.summary().malformed)
        assertEquals(1, r.telemetry.summary().fallbacks)
    }

    @Test
    fun anEngineMissingFromTheApkFallsBackInsteadOfCrashing() {
        val runtime = FakeLlama().apply { available = false }
        val r = rig(runtime, model = modelFile())
        offer(r.bridge, "강아지 이름은 뭐야")
        val result = r.bridge.drain()
        assertEquals(1, result.judged)
        assertEquals(TeacherEngineState.MODEL_ERROR, r.health.state)
        assertTrue(r.health.detail.contains("libsynapse_llama"))
        assertEquals(1, r.engine.fallbacks)
        assertEquals(0, runtime.loads)
        // The file is there, so the engine is asked about — once per case at most.
        assertEquals(1, runtime.availableReads)
    }

    /**
     * 구멍 2 — the lazy-load order.
     *
     * A phone with no `.gguf` must decide `MODEL_MISSING` before it asks the
     * engine whether it exists: a read of `runtime.available` is what loads
     * `libsynapse_llama.so` on device, and loading 10 MB of native library to
     * discover that there is nothing to judge with is a cost the common case
     * should not pay.
     */
    @Test
    fun theTeacherAsksForASmallContextAndNinetySixTokens() {
        // v0.6.6 — [device-20261219-0220] measured a 96,138 ms judge on a phone
        // where cores-1 put 6–7 threads across big and little cores with a 2048
        // context and 128 tokens. The teacher loads small: a few fast cores (see
        // CpuProfileTest), 512 context, 96 tokens max (the grammar closes the object before that and
        // the JNI loop stops there).
        assertEquals(512, LlamaTeacher.DEFAULT_CONTEXT_SIZE)
        assertEquals(96, LlamaTeacher.DEFAULT_MAX_TOKENS)

        val runtime = FakeLlama(answer = json(confidence = "0.9"))
        val r = rig(runtime, model = modelFile())
        offer(r.bridge, "강아지 이름은 콩이야")
        val result = r.bridge.drain()

        assertEquals(1, result.judged)
        assertEquals(1, runtime.loads)
        assertEquals("context size handed to llama_load", 512, runtime.lastContextSize)
        assertEquals("thread count handed to llama_load", CpuProfile.threads, runtime.lastThreads)
        assertEquals("max tokens handed to the judge", 96, runtime.lastMaxTokens)
    }

    @Test
    fun aMissingModelIsDecidedBeforeTheEngineIsAsked() {
        val runtime = FakeLlama()
        val r = rig(runtime, model = null)
        offer(r.bridge, "강아지 이름은 뭐야")
        val result = r.bridge.drain()

        assertEquals(1, result.judged)
        assertEquals(TeacherEngineState.MODEL_MISSING, r.health.state)
        assertEquals("runtime.available is not read for a missing model", 0, runtime.availableReads)
        assertEquals(0, runtime.inspects)
        assertEquals(0, runtime.loads)
        // The rule-based teacher answered, and the health line says why.
        assertEquals(1, r.engine.fallbacks)
        assertTrue(r.health.label().startsWith("rule-based-device"))
    }

    /**
     * The same order when the model disappears mid-session: the second case
     * falls to the rule-based teacher without a fresh read of the engine.
     */
    @Test
    fun aModelDeletedMidSessionStopsTouchingTheEngine() {
        val runtime = FakeLlama(answer = json())
        var model: File? = modelFile()
        val health = TeacherHealth()
        val llama = LlamaTeacher(runtime = runtime, modelFile = { model }, health = health)
        offerAndDrain(llama, "첫 번째")
        assertEquals(1, runtime.loads)
        assertEquals(1, runtime.availableReads)

        model = null
        offerAndDrain(llama, "두 번째")
        assertEquals(TeacherEngineState.MODEL_MISSING, health.state)
        assertEquals("no model, no engine read", 1, runtime.availableReads)
        assertEquals(1, runtime.loads)
    }

    @Test
    fun aFileThatIsNotAGgufIsReportedBeforeTheEngineTriesToLoadIt() {
        val runtime = FakeLlama(inspectAnswer = "NOT_GGUF")
        val r = rig(runtime, model = modelFile())
        offer(r.bridge, "강아지 이름은 뭐야")
        r.bridge.drain()

        assertEquals(1, runtime.inspects)
        assertEquals(0, runtime.loads)
        assertEquals(TeacherEngineState.MODEL_ERROR, r.health.state)
        assertEquals("NOT_GGUF", r.health.detail)
        assertEquals(1, r.engine.fallbacks)
    }

    @Test
    fun aLoadFailureKeepsTheEnginesOwnReason() {
        val runtime = FakeLlama(loadResult = 0L, error = "failed to allocate KV cache")
        val r = rig(runtime, model = modelFile())
        offer(r.bridge, "강아지 이름은 뭐야")
        r.bridge.drain()

        assertEquals(TeacherEngineState.MODEL_ERROR, r.health.state)
        assertEquals("failed to allocate KV cache", r.health.detail)
        assertEquals(1, r.engine.fallbacks)
    }

    // -------------------------------------------------- a model that answers

    @Test
    fun theModelIsLoadedOnceAndJudgesUnderTheGrammar() {
        val runtime = FakeLlama(answer = json(confidence = "0.9"))
        val model = modelFile()
        val r = rig(runtime, model = model)

        offer(r.bridge, "강아지 이름은 콩이야")
        offer(r.bridge, "고양이 이름은 나비야")
        val result = r.bridge.drain()

        assertEquals(2, result.judged)
        assertEquals("one load for two cases", 1, runtime.loads)
        assertEquals(TeacherEngineState.MODEL_READY, r.health.state)
        assertEquals("qwen2", r.health.architecture)
        assertTrue(r.health.label().contains(model.name))
        assertEquals(2, runtime.grammars.size)
        assertTrue(
            "the sampler gets the parser's own grammar",
            runtime.grammars.all { it == TeacherVerdictSchema.GBNF },
        )
        // The case reached the engine whole.
        val (prompt, prediction, reference) = runtime.prompts.first()
        assertEquals("강아지 이름은 콩이야", prompt)
        assertEquals("콩이", reference)
        assertFalse(r.engine.let { it.fallbacks > 0 })
        assertEquals(0, r.telemetry.summary().fallbacks)
    }

    @Test
    fun theSignalTheModelReportsBecomesTheCalibrationAndLatency() {
        val runtime = FakeLlama(
            answer = json(confidence = "0.9"),
            stats = floatArrayOf(61f, -0.05f, 1234f),
        )
        val r = rig(runtime, model = modelFile())
        offer(r.bridge, "강아지 이름은 콩이야")
        r.bridge.drain()

        val s = r.telemetry.summary()
        assertEquals(1, s.calls)
        assertEquals(1234L, s.p50Ms)
        assertEquals(1234L, s.p95Ms)
        // 0.9 claim, token probability ≈ 0.95, correction matches the reference:
        // the blend is above the claim, and calibration never lifts it — the gate
        // saw 0.90.
        assertEquals(900_000, s.meanRawPpm)
        assertEquals(900_000, s.meanCalibratedPpm)
    }

    @Test
    fun aConfidentClaimWithWeakTokensIsQuarantinedAtTheGate() {
        // The model says 0.9, wrote low-probability tokens (p ≈ 0.1) and its
        // correction matches nothing it was given: calibrated ≈ 0.58.
        val runtime = FakeLlama(
            answer = json(correction = "나비", confidence = "0.9"),
            stats = floatArrayOf(70f, -2.3026f, 900f),
        )
        val r = rig(runtime, model = modelFile())
        offer(r.bridge, "강아지 이름은 뭐야", reference = "콩이")
        val result = r.bridge.drain()

        assertEquals(1, result.judged)
        assertEquals(0, result.applied)
        assertEquals(1, result.quarantined)
        assertEquals(1, r.telemetry.summary().gateChecked)
        assertEquals(1, r.telemetry.summary().gateQuarantined)
        val s = r.telemetry.summary()
        assertTrue("raw stays as claimed", s.meanRawPpm == 900_000)
        assertTrue("calibration lowered it: ${s.meanCalibratedPpm}", s.meanCalibratedPpm < 650_000)
        assertEquals(0, r.core.taught.size)
        assertNotNull(r.bridge.quarantined().firstOrNull { it.reason == "confidence-below-gate" })
    }

    @Test
    fun aNanContentMeanFromTheEngineIsQuarantinedNotTaught() {
        // v0.6.5 — the production shape of the NaN hole: the engine's content mean
        // is NaN, LlamaTeacher maps it to null in a reported signal, and a CORRECT
        // at claim 1.0 with a matching reference must not fall back to claim +
        // anchor alone. Content tokens were reported (4), so this is an invalid
        // measurement, not a rule-based engine without logits.
        val runtime = FakeLlama(
            answer = json(correction = "콩이", confidence = "1"),
            stats = floatArrayOf(30f, Float.NaN, 900f, -0.2f, 4f),
        )
        val r = rig(runtime, model = modelFile())
        offer(r.bridge, "강아지 이름은 뭐야", reference = "콩이")
        val result = r.bridge.drain()

        assertEquals(1, result.judged)
        assertEquals(0, result.applied)
        assertEquals(1, result.quarantined)
        assertEquals(0, r.core.taught.size)
        assertNotNull(r.bridge.quarantined().firstOrNull { it.reason == "invalid-token-signal" })
    }

    @Test
    fun garbageFromTheModelIsMalformedNotPassed() {
        // A model that ignores the sampler: prose, a truncated object, a wrong-shape
        // object. Every one of them must be a parse failure, and the rate counts it.
        val answers = listOf(
            "I think the dog is called Kong.",
            "{\"verdict\":\"PASS\",\"correction\":\"",
            "{\"verdict\":\"PASS\",\"confidence\":0.9}",
        )
        for (answer in answers) {
            val runtime = FakeLlama(answer = answer)
            val r = rig(runtime, model = modelFile())
            offer(r.bridge, "강아지 이름은 뭐야")
            val result = r.bridge.drain()

            assertEquals(0, result.applied)
            assertEquals(1, result.parseFailures)
            assertEquals(0, r.engine.fallbacks)  // the model answered; it was just wrong-shaped
            val s = r.telemetry.summary()
            assertEquals(1, s.calls)
            assertEquals(1, s.malformed)
            assertEquals(1_000_000, s.malformedPpm)
            assertNull("a malformed answer never reaches the gate", s.gateChecked.takeIf { it > 0 })
        }
    }

    @Test
    fun anEmptyAnswerFromTheEngineIsFallbackNotAMalformedVerdict() {
        val runtime = FakeLlama(answer = "", error = "DECODE_FAILED")
        val r = rig(runtime, model = modelFile())
        offer(r.bridge, "강아지 이름은 뭐야")
        val result = r.bridge.drain()

        assertEquals(1, r.engine.fallbacks)
        assertEquals("DECODE_FAILED", r.health.lastAnswer)
        // The rule-based answer was a real verdict, so nothing was malformed.
        assertEquals(0, result.parseFailures)
        assertEquals(1, r.telemetry.summary().fallbacks)
    }

    @Test
    fun theThermalAndMemorySamplesLandOnTheBatch() {
        val runtime = FakeLlama(answer = json())
        val r = rig(
            runtime,
            model = modelFile(),
            thermalSamples = listOf(
                ThermalSample(0, 32.0f, 70),
                ThermalSample(0, 35.5f, 69),
            ),
            memory = 40L * 1024 * 1024,
        )
        offer(r.bridge, "강아지 이름은 콩이야")
        r.bridge.drain()

        val s = r.telemetry.summary()
        assertEquals(1, s.batches)
        assertEquals("NONE", s.thermalBeforeName)
        assertEquals(32.0f, s.thermalBeforeC, 0.01f)
        assertEquals(35.5f, s.thermalAfterC, 0.01f)
        assertEquals(35.5f, s.thermalMaxC, 0.01f)
        assertEquals(40L * 1024 * 1024, s.memBeforeBytes)
        assertEquals(40L * 1024 * 1024, s.memAfterBytes)
        // The same numbers reach the Lab through the status object.
        val status = r.bridge.status()
        assertEquals(1, status.telemetry.batches)
        assertEquals(1, status.telemetry.calls)
        assertTrue(status.telemetry.line().contains("p50"))
        assertTrue(status.engineState.contains("on-device-model") || status.engineState.contains("rule-based"))
    }

    @Test
    fun aSecondFinalDifferentFileReloadsExactlyOnce() {
        val runtime = FakeLlama(answer = json())
        var current: File? = modelFile()
        val first = current!!
        val health = TeacherHealth()
        val llama = LlamaTeacher(runtime = runtime, modelFile = { current }, health = health)
        offerAndDrain(llama, "첫 번째")
        assertEquals(1, runtime.loads)

        current = modelFile()
        offerAndDrain(llama, "두 번째")
        assertEquals("a new file is loaded, not reused", 2, runtime.loads)
        assertEquals("the old session was freed first", 1, runtime.frees)

        offerAndDrain(llama, "세 번째")
        assertEquals(2, runtime.loads)
    }

    private fun offerAndDrain(engine: TeacherEngine, prompt: String) {
        val core = FakeCore()
        val bridge = TeacherBridge.forDevice(MapKV(), core, engine)
        bridge.teacherEnabled = true
        bridge.observe(prompt = prompt, userStated = false, reason = OfferReason.POST_TURN, reference = "콩이")
        bridge.drain()
    }

    // ------------------------------------------ v0.6.8 auxiliary Chat reply

    @Test
    fun aChatReplyRunsOnlyOnAnAlreadyLoadedIdleModel() {
        val runtime = FakeLlama(answer = json(), replyAnswer = "강아지 이름은 콩이에요!")
        val model = modelFile()
        val health = TeacherHealth()
        val llama = LlamaTeacher(runtime = runtime, modelFile = { model }, health = health)

        // Not loaded yet: ready is false, and a reply never starts a load.
        assertFalse(llama.ready)
        assertEquals("", llama.tryReply("prompt", 48, 1_200))
        assertEquals(0, runtime.replyCalls)
        assertEquals(0, runtime.loads)

        // A drain loads the model once; afterwards the reply path can use it.
        offerAndDrain(llama, "강아지 이름은 콩이야")
        assertEquals(1, runtime.loads)
        assertTrue(llama.ready)
        assertEquals("강아지 이름은 콩이에요!", llama.tryReply("<|im_start|>user\n...", 48, 1_200))
        assertEquals(1, runtime.replyCalls)
        assertEquals(48, runtime.lastReplyMaxTokens)
        assertEquals(1_200, runtime.lastReplyTimeoutMs)
        assertTrue(runtime.lastReplyPrompt.startsWith("<|im_start|>"))
    }

    @Test
    fun aChatReplyReturnsAtOnceWhileATeacherDrainIsJudging() {
        val runtime = FakeLlama(answer = json(), replyAnswer = "늦게 온 답")
        val model = modelFile()
        val health = TeacherHealth()
        val llama = LlamaTeacher(runtime = runtime, modelFile = { model }, health = health)
        offerAndDrain(llama, "첫 번째")  // loads the model (one judge, quick)
        assertEquals(1, runtime.loads)

        // Now a drain's judge blocks on a latch, the way Qwen inference blocks.
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        runtime.onJudge = {
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
        }
        val core = FakeCore()
        val bridge = TeacherBridge.forDevice(MapKV(), core, FallbackTeacher(llama, health = health))
        bridge.teacherEnabled = true
        offer(bridge, "강아지 이름은 뭐야")
        val drainThread = Thread { bridge.drain() }
        drainThread.start()
        assertTrue("the drain judge started", entered.await(5, TimeUnit.SECONDS))

        // A Chat reply while the judge holds the model: not ready, and tryReply
        // returns "" immediately without calling into the engine or waiting.
        assertFalse("a judging model is not ready", llama.ready)
        val started = System.nanoTime()
        val reply = llama.tryReply("prompt", 48, 1_200)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertEquals("", reply)
        assertTrue("tryReply waited ${elapsedMs}ms on the judge", elapsedMs < 200)
        assertEquals("the native reply is never called while a judge owns the model", 0, runtime.replyCalls)

        release.countDown()
        drainThread.join(5_000)
        // Once the judge is done the model is idle again and a reply works.
        assertTrue(llama.ready)
        assertEquals("늦게 온 답", llama.tryReply("prompt", 48, 1_200))
    }

    @Test
    fun aBusyOrTimedOutNativeReplyFallsBackWithAnEmptyString() {
        val runtime = FakeLlama(answer = json(), replyAnswer = "")
        val model = modelFile()
        val health = TeacherHealth()
        val llama = LlamaTeacher(runtime = runtime, modelFile = { model }, health = health)
        offerAndDrain(llama, "첫 번째")
        // The fake returns "" the way llama_jni does on ENGINE_BUSY / REPLY_TIMEOUT.
        assertEquals("", llama.tryReply("prompt", 48, 1_200))
        assertEquals(1, runtime.replyCalls)
        // A failed reply never changes the teacher's health state.
        assertEquals(TeacherEngineState.MODEL_READY, health.state)
    }

    @Test
    fun theQueueKeepsWorkingWhenTheModelDisappearsBetweenBatches() {
        val runtime = FakeLlama(answer = json())
        var model: File? = modelFile()
        val health = TeacherHealth()
        val llama = LlamaTeacher(runtime = runtime, modelFile = { model }, health = health)
        val engine = FallbackTeacher(llama, health = health)
        val core = FakeCore()
        val bridge = TeacherBridge.forDevice(MapKV(), core, engine)
        bridge.teacherEnabled = true

        bridge.observe(prompt = "강아지 이름은 콩이야", userStated = false, reason = OfferReason.POST_TURN)
        assertEquals(1, bridge.drain().judged)

        model = null  // the user deleted the model while the app was open
        bridge.observe(prompt = "고양이 이름은 나비야", userStated = false, reason = OfferReason.POST_TURN)
        val second = bridge.drain()
        assertEquals(1, second.judged)
        assertEquals(TeacherEngineState.MODEL_MISSING, health.state)
        assertEquals(1, engine.fallbacks)
        // A queued case is never lost because the model went away: it is judged.
        assertEquals(0, bridge.pendingCount())
    }
}
