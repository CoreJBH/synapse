package com.corejbh.synapse.core

import android.app.job.JobScheduler
import android.content.Context
import java.io.File

/** The engine as [SelfQuiz] sees it. Only inside a `CoreWorker` section. */
class SynapseQuizCore(private val core: SynapseCore, private val teacher: TeacherBridge?) : QuizCore {

    override fun learningEnabled(): Boolean = core.learningEnabled()

    override fun memories(): List<QuizMemory> =
        (0 until BufferLayout.NET_MEMORIES).mapNotNull { slot ->
            core.memoryLabel(slot).takeIf { it.isNotEmpty() }?.let { QuizMemory(slot + 1, it) }
        }

    override fun ask(cue: String): QuizRecall {
        core.recall(cue)
        return QuizRecall(core.lastSerial(), core.lastRecallScorePpm(), core.netStats().thresholdPpm)
    }

    // Everything that moves the engine is announced, so an older teacher batch can
    // never be rolled back over it.
    override fun teach(text: String): Int = EngineMutations.announce(teacher) { core.teach(text) }
    override fun reinforce(serial: Int, cue: String): Int =
        EngineMutations.announce(teacher) { core.reinforce(serial, cue) }

    override fun snapshot(): ByteArray? = core.snapshotState()
    override fun restore(bytes: ByteArray): Boolean = EngineMutations.announce(teacher) { core.restoreState(bytes) }
    override fun save() = core.save()
}

/** Things 0.8 and earlier left on the phone that 0.9 has no use for. */
object LeftBehind {

    private const val PREFS = "synapse"
    private const val EXAMPLES_GONE = "examples_removed"

    /** The study room's OS job (`LearningRoomSyncJob` until 0.8). */
    private const val ROOM_JOB_ID = 4105

    /**
     * The study room is gone: delete its server key, its room id and its ledger, and
     * cancel its job. What Synapse learned there stays.
     */
    fun removeStudyRoom(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove("learning_room_server_key")
            .remove("learning_room_id")
            .apply()
        for (name in listOf("learning_room.json", "learning_room.json.tmp")) File(context.filesDir, name).delete()
        runCatching {
            (context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler)?.cancel(ROOM_JOB_ID)
        }
    }

    /**
     * Until 0.8 the background loop taught five made-up sentences about the user, such as
     * "내 강아지 이름은 콩이야". Forget them once, except one the user really said.
     */
    fun forgetExamples(context: Context, core: SynapseCore, teacher: TeacherBridge) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(EXAMPLES_GONE, false)) return
        val said = teacher.facts().filter { it.originTag == OriginTag.USER_EXPLICIT }.map { it.text.trim() }.toSet()
        var gone = false
        for (slot in 0 until BufferLayout.NET_MEMORIES) {
            val label = core.memoryLabel(slot)
            if (label in EXAMPLES && label !in said) gone = core.forget(slot + 1) || gone
        }
        if (gone) {
            teacher.markEngineMutation()
            core.save()
        }
        prefs.edit().putBoolean(EXAMPLES_GONE, true).apply()
    }

    private val EXAMPLES = setOf(
        "내 강아지 이름은 콩이야",
        "우리 집 고양이는 나비야",
        "오늘 회의는 세 시에 시작해",
        "비트코인은 21백만 개까지만 발행돼",
        "서울 지하철 2호선은 순환선이야",
    )
}
