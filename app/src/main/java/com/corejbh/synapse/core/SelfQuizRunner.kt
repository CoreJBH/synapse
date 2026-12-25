package com.corejbh.synapse.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.coroutines.CoroutineContext

/** What the screen and the card show about learning by itself. */
data class SelfQuizUi(
    val stats: QuizStats = QuizStats(),
    val running: Boolean = false,
    val last: QuizStep? = null,
)

/** One record for the service that writes it and the screen that reads it. */
object SelfQuizBoard {
    private val _state = MutableStateFlow(SelfQuizUi())
    val state: StateFlow<SelfQuizUi> = _state.asStateFlow()

    fun stats(stats: QuizStats) = update { it.copy(stats = stats) }
    fun running(on: Boolean) = update { it.copy(running = on) }
    fun step(step: QuizStep) = update { it.copy(last = step) }

    private fun update(change: (SelfQuizUi) -> SelfQuizUi) {
        synchronized(this) { _state.value = change(_state.value) }
    }
}

/**
 * Runs [SelfQuiz] on its own job while the background loop goes on, one run at a time.
 *
 * [QuizSchedule] says when a run may start; [guard] is asked again before every
 * question, so a phone that gets warm or is picked up stops the run, not only the next
 * one. The model is unloaded at the end of a run that will not be followed by another
 * soon.
 */
class SelfQuizRunner(
    private val scope: CoroutineScope,
    private val quiz: SelfQuiz,
    /** The model, or null while there is none on the phone. Asked before every question. */
    private val writer: () -> QuizWriter?,
    private val unload: () -> Unit,
    /** The guard's mode right now, and whether the phone is charging. */
    private val guard: () -> Pair<GuardMode, Boolean>,
    private val clock: () -> Long = System::currentTimeMillis,
    private val dispatch: CoroutineContext = Dispatchers.IO,
    private val onRunEnd: (questions: Int) -> Unit = {},
) {
    private val lock = Any()
    private var job: Job? = null

    @Volatile
    private var inFlight = false
    private var lastRunAtMs = 0L
    private var lastWasIdle = false

    /** True until the job body has really ended, also after [cancel]. */
    val active: Boolean get() = inFlight

    fun afterCycle(mode: GuardMode, charging: Boolean, abort: () -> Boolean = { false }): Boolean = synchronized(lock) {
        if (inFlight || abort()) return false
        if (!QuizSchedule.mayStart(mode, charging, clock(), lastRunAtMs, lastWasIdle)) return false
        inFlight = true
        SelfQuizBoard.running(true)
        job = scope.launch(dispatch) {
            var done = 0
            var idle = false
            try {
                while (isActive && !abort()) {
                    val (now, plugged) = guard()
                    if (!QuizSchedule.mayGoOn(now) || done >= QuizSchedule.batch(plugged)) break
                    val step = quiz.step(writer())
                    SelfQuizBoard.step(step)
                    idle = step is QuizStep.Idle
                    if (idle) break
                    done++
                }
            } finally {
                synchronized(lock) {
                    lastRunAtMs = clock()
                    lastWasIdle = idle
                    inFlight = false
                }
                SelfQuizBoard.running(false)
                if (idle || !charging) runCatching { unload() }
                runCatching { onRunEnd(done) }
            }
        }
        true
    }

    /** Stop after the question that is being asked. A native answer cannot be cut short. */
    fun cancel() = synchronized(lock) {
        job?.cancel()
        SelfQuizBoard.running(false)
    }
}
