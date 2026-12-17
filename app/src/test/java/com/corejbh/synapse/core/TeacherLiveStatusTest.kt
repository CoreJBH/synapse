package com.corejbh.synapse.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v0.6.2 — the Lab's teacher rows must move while the user watches.
 *
 * JBH's report: "모델 준비 완료, 백그라운드 ON, 알림 카드 표시 중인데 실행 중만 뜨고
 * 안 돌아감. 대기 0, 추론 시간 0. 원인 확인해." One cause was the reading itself:
 * `TeacherBlock` did `remember { mutableStateOf(teacher.status()) }`, i.e. it read
 * the bridge **once**, at composition, and never again — so the foreground service
 * could rehearse (`TeacherTurnFlow.rehearsal`) and drain (`WakeSleep.drain`) all
 * night while the card kept printing zeros.
 *
 * [TeacherLiveStatus] is that reading, made refreshable, and the screen now calls
 * it on the 1 s Lab tick. The test drives it exactly the way the tick does: one
 * `refresh()` per simulated second, with a background cycle moving the numbers in
 * between.
 */
class TeacherLiveStatusTest {

    private fun status(
        pending: Int = 0,
        applied: Int = 0,
        quarantined: Int = 0,
        calls: Int = 0,
        p50: Long = 0,
        p95: Long = 0,
        engineState: String = "rule-based-device (no model on the phone)",
    ) = TeacherStatus(
        enabled = true,
        pending = pending,
        quarantine = quarantined,
        applied = applied,
        blockedUser = 0,
        rejected = 0,
        quarantined = quarantined,
        reinforced = 0,
        rolledBack = 0,
        offered = pending + applied + quarantined,
        skipped = 0,
        facts = applied,
        engine = "rule-based-device",
        lastBatchId = if (applied + quarantined == 0) 0L else 1L,
        engineState = engineState,
        telemetry = TeacherTelemetrySummary(
            calls = calls,
            p50Ms = p50,
            p95Ms = p95,
            maxMs = p95,
            batches = if (calls == 0) 0 else 1,
        ),
    )

    @Test
    fun theFirstValueIsWhatTheBridgeSaysAtComposition() {
        val live = TeacherLiveStatus { status(pending = 2) }
        assertEquals(2, live.current.pending)
        assertEquals("one read so far", 1, live.readCount)
    }

    @Test
    fun aBackgroundCycleShowsUpOnTheNextTickNotBefore() {
        // The bridge as it really behaves: the service's own thread moves it.
        var pending = 0
        var applied = 0
        var calls = 0
        var p50 = 0L
        var p95 = 0L
        val live = TeacherLiveStatus {
            status(pending = pending, applied = applied, calls = calls, p50 = p50, p95 = p95)
        }
        assertEquals("the screen opens on zeros", 0, live.current.pending)

        // A background cycle: rehearsal queues a case, Wake-Sleep judges it.
        pending = 1
        assertEquals("no tick, no change — the value is not read by magic", 0, live.current.pending)

        // Tick 1 (the 1 s pulse): the queued case is visible.
        live.refresh()
        assertEquals(1, live.current.pending)

        // The drain applies it and records one call's latency.
        pending = 0
        applied = 1
        calls = 1
        p50 = 41
        p95 = 47

        // Tick 2: 대기 / 적용 / 추론 시간 all move, which is the whole finding.
        live.refresh()
        assertEquals(0, live.current.pending)
        assertEquals(1, live.current.applied)
        assertEquals("추론 시간 p50", 41L, live.current.telemetry.p50Ms)
        assertEquals("추론 시간 p95", 47L, live.current.telemetry.p95Ms)
        assertEquals("one judged call", 1, live.current.telemetry.calls)
        assertEquals("one initial read + two ticks", 3, live.readCount)
    }

    @Test
    fun oneReadPerTickNoMatterHowManyRecompositionsHappen() {
        val live = TeacherLiveStatus { status(pending = 3) }
        repeat(10) { live.refresh() }
        // 10 ticks → 11 reads: the initial one plus one per tick. A recomposition
        // of the card (which happens on every state write) reads nothing.
        assertEquals(11, live.readCount)
        assertTrue(live.current.pending == 3)
    }

    @Test
    fun theEngineLabelIsRefreshedWithTheNumbers() {
        var state = "rule-based-device (no model on the phone)"
        val live = TeacherLiveStatus { status(engineState = state) }
        assertEquals("rule-based-device (no model on the phone)", live.current.engineState)

        // The download finished and the engine loaded between ticks.
        state = "qwen2.5-0.5b-instruct-q4_k_m.gguf · qwen2 · 469 MB"
        assertEquals("still the old label before a tick", "rule-based-device (no model on the phone)", live.current.engineState)

        live.refresh()
        assertNotEquals("rule-based-device (no model on the phone)", live.current.engineState)
        assertEquals(state, live.current.engineState)
    }
}
