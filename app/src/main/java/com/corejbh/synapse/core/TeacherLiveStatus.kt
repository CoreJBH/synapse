package com.corejbh.synapse.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The teacher numbers the Lab card prints, kept **live** instead of photographed.
 *
 * The bug JBH hit on `v0.6.1-teacher`: `TeacherBlock` read
 * `remember { mutableStateOf(teacher.status()) }` — one read, at composition — and
 * never again. The foreground service went on rehearsing
 * ([TeacherTurnFlow.rehearsal]) and draining the queue ([WakeSleep.drain]) while
 * the card said `pending 0 · latency p50 0 · applied 0`, so a healthy background
 * teacher looked exactly like a dead one.
 *
 * One object now owns the reading, and the screen refreshes it on the Lab tick
 * (the same 1 s pulse that keeps the thermal badge moving). [refresh] is the only
 * way the value changes, so "read once and freeze" cannot come back without
 * deleting this class.
 *
 * Pure Kotlin: `TeacherLiveStatusTest` drives it with a provider that moves its
 * numbers the way a background cycle does.
 */
class TeacherLiveStatus(private val read: () -> TeacherStatus) {

    private val _status = MutableStateFlow(read())
    val status: StateFlow<TeacherStatus> = _status.asStateFlow()

    /** The last read value, for a click handler that must not wait for a frame. */
    val current: TeacherStatus get() = _status.value

    /** How many times the bridge has been asked — one per refresh, never per recomposition. */
    var readCount: Int = 1
        private set

    /** Re-read the bridge and publish it. Called once per Lab tick. */
    fun refresh(): TeacherStatus {
        val next = read()
        readCount++
        _status.value = next
        return next
    }
}
