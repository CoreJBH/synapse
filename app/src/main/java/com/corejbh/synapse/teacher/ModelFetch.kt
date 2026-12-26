package com.corejbh.synapse.teacher

import com.corejbh.synapse.core.KVStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File

/**
 * The one model download of the app, on the app's own scope (0.9.1).
 *
 * It used to belong to the Lab screen: opening Chat or folding the phone ended the
 * composition, the download was cancelled and its partial file deleted, without a word.
 * Now every screen only looks at [state].
 *
 * Wi-Fi is the rule. Without it the wish is remembered, across restarts too, and
 * [onWifi] starts it. Mobile data is used only when the user said so for this download.
 */
class ModelFetch(
    private val scope: CoroutineScope,
    private val downloader: TeacherModelDownloader,
    private val onWifiNow: () -> Boolean,
    private val kv: KVStore,
    private val artifact: ModelArtifact = BonsaiModel.artifact,
    /** Around the transfer: keep the processor awake, and let it go. */
    private val holdAwake: (Boolean) -> Unit = {},
    /** The checked file is in place: load it. Runs before the job ends. */
    private val onReady: (File) -> Unit = {},
) {
    private val lock = Any()
    private var job: Job? = null

    private val _state = MutableStateFlow<DownloadState>(
        if (wanted) DownloadState.WaitingForWifi else DownloadState.Idle,
    )
    val state: StateFlow<DownloadState> = _state.asStateFlow()

    private var wanted: Boolean
        get() = kv.getString(KEY_WANTED) == "1"
        set(value) = kv.putString(KEY_WANTED, if (value) "1" else "0")

    val active: Boolean get() = synchronized(lock) { job?.isActive == true }

    /** A file that is already here is checked and used, whatever the network is. */
    fun start(allowMobile: Boolean = false) = synchronized(lock) {
        if (job?.isActive == true) return@synchronized
        wanted = true
        job = scope.launch {
            var waiting = false
            holdAwake(true)
            try {
                val end = downloader.download(artifact, mayConnect = { allowMobile || onWifiNow() }) { step ->
                    if (step is DownloadState.Failed && step.error.kind == DownloadErrorKind.NO_WIFI) waiting = true
                    else _state.value = step
                }
                if (waiting) {
                    _state.value = DownloadState.WaitingForWifi
                } else {
                    // Done, or failed for a reason that another try alone will not fix.
                    wanted = false
                    if (end is DownloadState.Ready) onReady(end.file)
                }
            } finally {
                holdAwake(false)
            }
        }
    }

    /** The phone joined Wi-Fi. */
    fun onWifi() {
        if (wanted && !active) start()
    }

    fun cancel() = synchronized(lock) {
        wanted = false
        val running = job?.isActive == true
        job?.cancel()
        if (!running) _state.value = DownloadState.Idle
    }

    private companion object {
        const val KEY_WANTED = "synapse.model.wanted"
    }
}

/** The one answer to "is the phone's AI there?", for every screen that shows it. */
sealed interface ModelStatus {
    data object Missing : ModelStatus
    data object WaitingForWifi : ModelStatus
    data class Downloading(val percent: Int) : ModelStatus

    /** All bytes are here; the checksum is being compared. */
    data object Checking : ModelStatus
    data class DownloadFailed(val error: DownloadError) : ModelStatus
    data object Loading : ModelStatus

    /** On the phone and fine; loaded when a question needs it. */
    data object Resting : ModelStatus
    data object InUse : ModelStatus
    data class LoadFailed(val reason: String) : ModelStatus

    companion object {
        /** @param file the model file in use; one that cannot write questions counts as none. */
        fun of(download: DownloadState, file: File?, health: TeacherHealth): ModelStatus {
            when (download) {
                is DownloadState.Running -> return Downloading(download.percent)
                is DownloadState.Retrying -> return Downloading(0)
                is DownloadState.Verifying -> return Checking
                else -> Unit
            }
            if (!BonsaiModel.writes(file)) {
                return when (download) {
                    is DownloadState.WaitingForWifi -> WaitingForWifi
                    is DownloadState.Failed -> DownloadFailed(download.error)
                    else -> Missing
                }
            }
            return when (health.state) {
                TeacherEngineState.MODEL_READY -> InUse
                TeacherEngineState.MODEL_LOADING -> Loading
                TeacherEngineState.MODEL_ERROR -> LoadFailed(health.detail)
                TeacherEngineState.MODEL_IDLE, TeacherEngineState.MODEL_MISSING -> Resting
            }
        }
    }
}
