package com.corejbh.synapse.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * v0.6.7 — `[device-20261219-0727]`: "학습 멈춤 · 마지막 52초 전 · run 100 / rest
 * 1000 · #12 · 열 NONE · 35.9 °C · 22 %".
 *
 * Cycle 12 is a NORMAL Wake-Sleep cadence drain. The drain sat inside the
 * `worker.withCore` block, so a 52 s Qwen judge held `CoreWorker` and the cycle
 * counter stayed on `#12`. These tests drive [BgTeacherDrain] — the object
 * `BgLearningService` now runs — with a slow [TeacherEngine] (blocked by a
 * latch, the way Qwen blocks in llama.cpp) and prove:
 *
 *   ① the learning cycles keep being offered while the judge is blocked, and
 *      only the cadence cycle starts the one drain;
 *   ② a second drain never overlaps the first (single-flight across cycles, and
 *      across the tail of a cancelled drain);
 *   ③ `draining` is published when the job starts, cleared when it ends, cleared
 *      immediately on cancel (Pause / Stop / Auto Run), and the bridge's own
 *      `TeacherStatus.draining` agrees;
 *   ④ a cancelled drain puts its case back untouched, and a batch whose judge
 *      overlapped a newer teach is not rollbackable over that newer fact.
 */
class TeacherDrainTest {

    @Before
    fun setUp() = BgProgressBoard.reset()

    @After
    fun tearDown() = BgProgressBoard.reset()

    // --------------------------------------------------------------- fakes

    private class MapKV : KVStore {
        val map = HashMap<String, String>()
        override fun getString(key: String): String? = map[key]
        override fun putString(key: String, value: String) { map[key] = value }
    }

    private class FakeCore : TeacherCoreApi {
        var prediction = "나비"
        var serial = 2
        var scorePpm = 800_000
        var novel = true
        val taught: MutableList<String> = Collections.synchronizedList(mutableListOf())
        var state = byteArrayOf(1)
        @Volatile var restores = 0
        @Volatile var flushes = 0

        override fun captureSnapshot(prompt: String, topic: String): BeforeSnapshot =
            BeforeSnapshot(
                prompt = prompt,
                topic = topic,
                prediction = prediction,
                serial = serial,
                scorePpm = scorePpm,
                tier = 2,
                novel = novel,
                uncertain = serial <= 0 || scorePpm < 420_000,
                capturedAtMs = 0L,
            )

        override fun applyCorrection(text: String): Int {
            taught += text
            state = state + byteArrayOf(text.length.toByte())
            return taught.size
        }

        override fun captureEngineState(): ByteArray? = state.copyOf()

        override fun restoreEngineState(bytes: ByteArray): Boolean {
            state = bytes.copyOf()
            restores++
            return true
        }

        override fun flush() { flushes++ }
    }

    /**
     * The slow teacher: `judge` blocks on [release] the way a Qwen 0.5B inference
     * blocks the drain thread. Tracks how many judges ran at once, so an overlap
     * is a number in the failure message, not a guess.
     */
    private class GatedTeacher(
        private val entered: CountDownLatch,
        private val release: CountDownLatch,
        private val answer: String,
    ) : TeacherEngine {
        override val name: String = "slow-qwen"
        val calls = AtomicInteger(0)
        val active = AtomicInteger(0)
        val maxActive = AtomicInteger(0)

        override fun judge(case: TeacherCase): String {
            calls.incrementAndGet()
            val now = active.incrementAndGet()
            maxActive.accumulateAndGet(now) { a, b -> maxOf(a, b) }
            entered.countDown()
            try {
                release.await(5, TimeUnit.SECONDS)
            } finally {
                active.decrementAndGet()
            }
            return answer
        }
    }

    private var tick = 0L

    private fun bridge(core: TeacherCoreApi, engine: TeacherEngine): TeacherBridge =
        TeacherBridge(
            store = TeacherMemoryStore(MapKV()),
            quarantine = QuarantineStore(MapKV()),
            engine = engine,
            core = core,
            clock = { 10_000L + (tick++) },
        ).also { it.teacherEnabled = true }

    private fun verdict(
        kind: TeacherVerdictKind,
        correction: String = "",
        rewardPpm: Int = 200_000,
        confidencePpm: Int = 900_000,
        origin: OriginTag = OriginTag.TEACHER_HINT,
    ): String = TeacherVerdictJson.encode(
        TeacherVerdict(kind, correction, rewardPpm, confidencePpm, origin)
    )

    private fun awaitUntil(timeoutMs: Long = 3_000, what: String = "condition", cond: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!cond()) {
            if (System.currentTimeMillis() > deadline) throw AssertionError("timed out: $what")
            Thread.sleep(5)
        }
    }

    private fun queue(b: TeacherBridge, text: String, reference: String = "콩이") {
        b.observe(
            prompt = text,
            userStated = false,
            reason = OfferReason.IDLE_CHARGING,
            reference = reference,
        )
    }

    private fun newScope(): CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.Default)

    // --------------------------------------------- ① slow judge does not block

    @Test
    fun aSlowJudgeDoesNotBlockTheLearningCycles() {
        val core = FakeCore()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val engine = GatedTeacher(entered, release, verdict(TeacherVerdictKind.CORRECT, "콩이"))
        val b = bridge(core, engine)
        // Two cases: the drain takes one (BATCH == 1) and one stays pending, so
        // `WakeSleep.shouldDrain` is still true on the next cadence cycle and only
        // single-flight can say no.
        queue(b, "강아지 이름이 콩이야", "콩이")
        queue(b, "우리 집 고양이는 나비야", "나비")
        assertEquals(2, b.pendingCount())

        val scope = newScope()
        val states: MutableList<Boolean> = Collections.synchronizedList(mutableListOf())
        val results = AtomicInteger(0)
        val scheduler = BgTeacherDrain(
            scope = scope,
            pending = { b.pendingCount() },
            teacherEnabled = { b.teacherEnabled },
            drain = { abort -> b.drain(WakeSleep.BATCH, abort) },
            onDraining = { on ->
                states += on
                BgProgressBoard.onDraining(on)
                b.noteDraining(on)
            },
            onResult = { _, _, _ -> results.incrementAndGet() },
        )
        try {
            val decision = GuardDecision(GuardMode.NORMAL, 100, 1_000, "")
            var started = 0
            val t0 = System.nanoTime()
            for (cycle in 0..12) {
                // The SNN/HDC cycle itself (outside CoreWorker) finishes first...
                // ...then Wake-Sleep is offered the cycle number.
                if (scheduler.afterCycle(decision, cycle) { false }) started++
            }
            val offeredMs = (System.nanoTime() - t0) / 1_000_000
            assertTrue("13 cycles offered in ${offeredMs}ms", offeredMs < 500)
            assertEquals("cadence cycle 6 started the one drain; cycle 12 saw it active", 1, started)
            assertTrue("the slow judge started", entered.await(2, TimeUnit.SECONDS))
            assertTrue("the drain is in flight", scheduler.active)
            assertTrue("the board says draining", BgProgressBoard.state.value.draining)
            assertTrue("the bridge says draining", b.status().draining)
            assertEquals("one case is with the judge", 1, b.pendingCount())

            // Hold the judge blocked for 600 ms — longer than the 500 ms bar in the
            // brief — and keep cycling through it. The loop does not wait.
            val blockStart = System.nanoTime()
            var secondStarted = 0
            for (cycle in 13..24) {
                if (scheduler.afterCycle(decision, cycle) { false }) secondStarted++
                BgProgressBoard.onCycle(decision.mode, decision.runMs, decision.restMs)
            }
            Thread.sleep(600)
            val blockedMs = (System.nanoTime() - blockStart) / 1_000_000
            assertTrue("held the judge blocked ${blockedMs}ms", blockedMs >= 600)
            assertTrue("the judge is still blocked", engine.active.get() == 1)
            assertEquals("cycle 18 had work queued but a drain was already running", 0, secondStarted)
            assertEquals("no second judge was started", 1, engine.calls.get())
            assertEquals("cycles kept being counted while the judge ran", 12, BgProgressBoard.state.value.cycles)

            release.countDown()
            awaitUntil(what = "the drain ends") { results.get() == 1 && !scheduler.active }
            awaitUntil(what = "draining clears") { !BgProgressBoard.state.value.draining }
            assertEquals("one case judged", 1, b.status().applied)
            assertEquals("the other case is still queued", 1, b.pendingCount())
            assertFalse("the board cleared draining", BgProgressBoard.state.value.draining)
            assertFalse("the bridge cleared draining", b.status().draining)
            assertEquals("true then false, once each", listOf(true, false), states.toList())
            assertEquals("never two judges at once", 1, engine.maxActive.get())
        } finally {
            release.countDown()
            scope.cancel()
        }
    }

    // ------------------------------------------- ② single-flight across cycles

    @Test
    fun twoDrainsNeverOverlap() {
        val core = FakeCore()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val engine = GatedTeacher(entered, release, verdict(TeacherVerdictKind.CORRECT, "콩이"))
        val b = bridge(core, engine)
        queue(b, "강아지 이름이 콩이야", "콩이")
        queue(b, "우리 집 고양이는 나비야", "나비")
        queue(b, "오늘 회의는 세 시에 시작해", "세 시")
        assertEquals(3, b.pendingCount())

        val scope = newScope()
        val states: MutableList<Boolean> = Collections.synchronizedList(mutableListOf())
        val results = AtomicInteger(0)
        val scheduler = BgTeacherDrain(
            scope = scope,
            pending = { b.pendingCount() },
            teacherEnabled = { b.teacherEnabled },
            drain = { abort -> b.drain(WakeSleep.BATCH, abort) },
            onDraining = { on -> states += on },
            onResult = { _, _, _ -> results.incrementAndGet() },
        )
        try {
            val burst = GuardDecision(GuardMode.BURST, 400, 100, "")
            // BURST drains on every cycle after cycle 0 while work waits.
            assertTrue(scheduler.afterCycle(burst, 1) { false })
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertFalse(scheduler.afterCycle(burst, 2) { false })
            assertFalse(scheduler.afterCycle(burst, 3) { false })
            assertFalse(scheduler.afterCycle(burst, 4) { false })
            assertEquals("still the first judge only", 1, engine.calls.get())

            release.countDown()
            awaitUntil(what = "first drain completes") { results.get() == 1 && !scheduler.active }
            assertEquals(2, b.pendingCount())

            // The next cycle may start the next drain — one at a time.
            assertTrue(scheduler.afterCycle(burst, 5) { false })
            awaitUntil(what = "second drain completes") { results.get() == 2 && !scheduler.active }
            assertEquals(1, b.pendingCount())

            assertTrue(scheduler.afterCycle(burst, 6) { false })
            awaitUntil(what = "third drain completes") { results.get() == 3 && !scheduler.active }
            assertEquals(0, b.pendingCount())

            assertEquals(3, engine.calls.get())
            assertEquals("never more than one judge at a time", 1, engine.maxActive.get())
            assertEquals(listOf(true, false, true, false, true, false), states.toList())
        } finally {
            release.countDown()
            scope.cancel()
        }
    }

    // ---------------------------- ③ draining flag: start / end / cancel / PAUSE

    @Test
    fun drainingIsSetAtStartClearedAtEndAndClearedImmediatelyOnCancel() {
        val core = FakeCore()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val engine = GatedTeacher(entered, release, verdict(TeacherVerdictKind.CORRECT, "콩이"))
        val b = bridge(core, engine)
        queue(b, "강아지 이름이 콩이야", "콩이")
        queue(b, "우리 집 고양이는 나비야", "나비")

        val scope = newScope()
        val states: MutableList<Boolean> = Collections.synchronizedList(mutableListOf())
        val results = AtomicInteger(0)
        val scheduler = BgTeacherDrain(
            scope = scope,
            pending = { b.pendingCount() },
            teacherEnabled = { b.teacherEnabled },
            drain = { abort -> b.drain(WakeSleep.BATCH, abort) },
            onDraining = { on ->
                states += on
                BgProgressBoard.onDraining(on)
                b.noteDraining(on)
            },
            onResult = { _, _, _ -> results.incrementAndGet() },
        )
        try {
            val normal = GuardDecision(GuardMode.NORMAL, 100, 1_000, "")
            assertFalse("cycle 0 never drains", scheduler.afterCycle(normal, 0) { false })
            assertTrue("cycle 12 starts the cadence drain", scheduler.afterCycle(normal, 12) { false })
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertTrue(scheduler.active)
            assertTrue(BgProgressBoard.state.value.draining)
            assertTrue(b.status().draining)
            assertEquals(listOf(true), states.toList())

            // The user pauses / stops: cancel now, indicator off at once, but the
            // judge in llama.cpp cannot be interrupted — the drain stays in flight
            // so no second one can overlap it while it unwinds.
            scheduler.cancel()
            assertFalse("board cleared immediately", BgProgressBoard.state.value.draining)
            assertFalse("bridge cleared immediately", b.status().draining)
            assertEquals(listOf(true, false), states.toList())
            assertTrue("the job is still unwinding inside the judge", scheduler.active)
            assertFalse(
                "a second drain is refused while the cancelled judge is unwinding",
                scheduler.afterCycle(normal, 18) { false },
            )

            release.countDown()
            awaitUntil(what = "the cancelled drain unwinds") { !scheduler.active }
            assertEquals("the aborted batch judged nothing", 0, results.get())
            assertEquals("its case went back to the queue", 2, b.pendingCount())
            assertTrue("nothing was taught", core.taught.isEmpty())
            assertEquals("nothing was applied", 0, b.status().applied)
            assertEquals("no checkpoint flush", 0, core.flushes)
            assertEquals("no duplicate false while unwinding", listOf(true, false), states.toList())

            // Now a real cycle may drain again.
            assertTrue(scheduler.afterCycle(normal, 18) { false })
            awaitUntil(what = "the next drain completes") { results.get() == 1 && !scheduler.active }
            assertEquals(1, b.status().applied)
            assertEquals(1, b.pendingCount())
            assertEquals(listOf(true, false, true, false), states.toList())
            assertFalse(BgProgressBoard.state.value.draining)
            assertFalse(b.status().draining)
            assertEquals("never two judges at once", 1, engine.maxActive.get())

            // PAUSE / STOP also resets the board through BgProgressBoard.onStop.
            BgProgressBoard.onDraining(true)
            BgProgressBoard.onStop()
            assertFalse("onStop clears draining", BgProgressBoard.state.value.draining)
        } finally {
            release.countDown()
            scope.cancel()
        }
    }

    // ------------------------- ④ aborted drain & stale checkpoint after a teach

    @Test
    fun anAbortedDrainPutsTheCaseBackWithoutTouchingTheEngine() {
        val core = FakeCore()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val engine = GatedTeacher(entered, release, verdict(TeacherVerdictKind.CORRECT, "콩이"))
        val b = bridge(core, engine)
        queue(b, "강아지 이름이 콩이야", "콩이")

        val abort = java.util.concurrent.atomic.AtomicBoolean(false)
        val pool = Executors.newSingleThreadExecutor()
        try {
            val future = pool.submit<TeacherBatchResult> { b.drain(WakeSleep.BATCH) { abort.get() } }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertTrue("draining is visible while the judge runs", b.status().draining)

            abort.set(true)
            release.countDown()
            val result = future.get(2, TimeUnit.SECONDS)

            assertEquals("the aborted batch judged nothing", 0, result.judged)
            assertEquals("the case is back in the queue", 1, b.pendingCount())
            assertTrue("nothing was taught", core.taught.isEmpty())
            assertEquals(0, core.flushes)
            assertFalse("draining cleared when the drain returned", b.status().draining)
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun aBatchOvertakenByANewerTeachCannotRestoreItsStaleCheckpoint() {
        // v0.6.7: the judge now runs while the learning loop keeps teaching. The
        // checkpoint captured before the judge predates a rehearsal that landed
        // during it, so restoring would erase that newer fact — the batch must be
        // refused as overtaken, not rolled back over it.
        val core = FakeCore()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val engine = GatedTeacher(entered, release, verdict(TeacherVerdictKind.CORRECT, "콩이"))
        val b = bridge(core, engine)
        queue(b, "강아지 이름이 콩이야", "콩이")

        val pool = Executors.newSingleThreadExecutor()
        try {
            val future = pool.submit<TeacherBatchResult> { b.drain(WakeSleep.BATCH) }
            assertTrue(entered.await(2, TimeUnit.SECONDS))

            // The background loop's rehearsal teaches while the judge is blocked.
            b.markEngineMutation()
            release.countDown()
            val result = future.get(2, TimeUnit.SECONDS)
            assertEquals("the correction still applied", 1, result.applied)
            assertEquals(1, b.status().applied)
            assertNotNull(b.memory("강아지 이름이 콩이야"))

            val rollback = b.rollbackLast()
            assertTrue("refused: a newer teach landed after this checkpoint", rollback.refused.isNotEmpty())
            assertEquals(TeacherRollbackResult.REFUSED_NEWER_TEACH, rollback.refused)
            assertEquals("the stale checkpoint was not restored", 0, core.restores)
            assertNotNull("the applied fact is kept", b.memory("강아지 이름이 콩이야"))
            assertTrue("no newer teach was undone", core.taught.isEmpty() || core.taught.size == 1)
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }
}
