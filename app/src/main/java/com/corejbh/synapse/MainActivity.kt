package com.corejbh.synapse

import android.Manifest
import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import com.corejbh.synapse.bg.BgLearningService
import com.corejbh.synapse.bg.BgLearningSwitch
import com.corejbh.synapse.bg.NotificationStatus
import com.corejbh.synapse.core.BgProgressBoard
import com.corejbh.synapse.core.ChatStore
import com.corejbh.synapse.core.NotificationAccess
import com.corejbh.synapse.core.NotificationGate
import com.corejbh.synapse.core.SynapseCore
import com.corejbh.synapse.ui.SplashHost
import com.corejbh.synapse.ui.SynapseApp
import com.corejbh.synapse.ui.SynapseBlack
import com.corejbh.synapse.ui.SynapseTheme
import com.corejbh.synapse.ui.setBackgroundLearning

class MainActivity : ComponentActivity() {

    private lateinit var core: SynapseCore
    private lateinit var chat: ChatStore

    /** True between launching the dialog and its result, so a second tap cannot stack dialogs. */
    private var permissionDialogUp = false

    /** Learning is started once per activity, so a user who says no is not asked in a loop. */
    private var triedLearning = false

    /** What to do once the user answers the dialog (`null` when no dialog is up). */
    private var pendingResult: ((Boolean) -> Unit)? = null

    /**
     * The real Android 13+ request, with its result.
     *
     * The old code asked once, from the background-learning switch, and threw the
     * answer away: the service was already posted while notifications were still
     * denied, so the card stayed hidden even if the user then tapped Allow. Now the
     * result is recorded, the `Lab` row is refreshed, and an already-running
     * learning service is told to post its card again.
     */
    private val requestNotifications = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        permissionDialogUp = false
        NotificationStatus.markAsked(this)
        NotificationStatus.refresh(this, this)
        if (granted) repostCard()
        val pending = pendingResult
        pendingResult = null
        // The caller starts the service / the run only now, on the real answer.
        pending?.invoke(granted)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // targetSdk 36: Android 15+ draws every app edge to edge and ignores
        // statusBarColor. Opt in explicitly on the older releases too, and keep
        // the bars black with light icons so they read as part of the surface.
        // The screens add their own WindowInsets padding on top of this.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.BLACK),
            navigationBarStyle = SystemBarStyle.dark(Color.BLACK),
        )
        super.onCreate(savedInstanceState)
        // One engine for the process: the activity and the background learning
        // service share it through the Application, and every native call goes
        // through the single CoreWorker inside it.
        val app = application as SynapseApplication
        core = app.core
        chat = app.chat
        // The notification state the Lab row reads, settled before the first frame.
        NotificationStatus.refresh(this, this)
        // The cold-start theme paints the approved splash art in the window
        // background (API < 31). From here Compose owns the surface: drop the
        // bitmap so it can never flash behind the app on a redraw.
        window.setBackgroundDrawableResource(R.color.synapse_black)
        // The shade card's Exit item opens this activity carrying ACTION_EXIT —
        // a service cannot `finishAndRemoveTask()`, so the whole sequence runs
        // here instead: cancel the run, checkpoint + sweep the card + stop the
        // service, then close the task. Nothing is composed for this launch.
        if (AppExit.isExit(intent)) {
            AppExit.run(this)
            return
        }
        setContent {
            SynapseTheme {
                Surface(modifier = Modifier.fillMaxSize(), color = SynapseBlack) {
                    SplashHost {
                        SynapseApp(
                            core = core,
                            chat = chat,
                            onRequestNotifications = ::askForNotifications,
                        )
                    }
                }
            }
        }
    }

    /**
     * An exit request while the activity is already up (the card was tapped with
     * Synapse in front of the user): same sequence, same place.
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (AppExit.isExit(intent)) AppExit.run(this)
    }

    override fun onResume() {
        super.onResume()
        // A grant made in system settings (the Lab row's Settings button) comes
        // back through onResume, not through a dialog result.
        val before = NotificationStatus.access.value
        NotificationStatus.refresh(this, this)
        if (before != NotificationAccess.GRANTED &&
            NotificationStatus.access.value == NotificationAccess.GRANTED
        ) {
            repostCard()
        }
    }

    /**
     * Opening the app is all it takes: learning starts by itself unless the user turned it
     * off. The first time, that means the notification dialog comes up once, because the
     * card that shows the service needs it. Blocked notifications are left alone here; the
     * Lab row says what to do.
     */
    override fun onStart() {
        super.onStart()
        if (triedLearning || AppExit.isExit(intent)) return
        triedLearning = true
        NotificationStatus.refresh(this, this)
        if (BgLearningSwitch.isAutomatic(this) &&
            NotificationStatus.access.value != NotificationAccess.BLOCKED &&
            !BgProgressBoard.state.value.learning
        ) {
            setBackgroundLearning(this, true, ::askForNotifications)
        }
    }

    override fun onPause() {
        super.onPause()
        // Learned weights and memories survive process death — but a run owns the
        // engine while it is in flight, and saving here would persist the bench
        // fixture it is halfway through. `AutoRunRunner` puts the user's own blob
        // back and saves that (step 6, or the stop/failure restore), so the save
        // below is skipped until the run is really over.
        val running = (application as SynapseApplication).autoRun.running.value
        if (::core.isInitialized && !running) core.save()
    }

    /**
     * Put the permission dialog up and report the answer, or answer without one
     * when the system would not show it.
     *
     * Nothing that needs a card starts before this returns `true`: a foreground
     * service posted while notifications are denied keeps a suppressed card for
     * the whole session, which is exactly the "toggle is on, shade is empty"
     * state this fix removes.
     */
    private fun askForNotifications(onResult: (Boolean) -> Unit) {
        if (Build.VERSION.SDK_INT < NotificationGate.RUNTIME_PERMISSION_API) {
            onResult(true)
            return
        }
        NotificationStatus.refresh(this, this)
        when (NotificationStatus.access.value) {
            NotificationAccess.GRANTED -> onResult(true)
            // A request here would be refused without a dialog: the Lab row already
            // says so and points at settings, so do not pretend to ask.
            NotificationAccess.BLOCKED -> onResult(false)
            NotificationAccess.ASK -> {
                if (permissionDialogUp) return
                permissionDialogUp = true
                pendingResult = onResult
                requestNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    /**
     * Re-post a card the system suppressed before a grant: either the Auto Run's
     * host card or the learning card, whichever this process should be showing.
     *
     * A run that was **refused** the host (its notifications were blocked when it
     * started) is not re-posted: its `AutoRunHost` lease never acquired a host, so
     * nothing would ever send `ACTION_RUN_END` for a card started here — the shade
     * would keep "Synapse · Auto Run" after the run had finished.
     */
    private fun repostCard() {
        val app = application as SynapseApplication
        val action = when {
            app.autoRun.running.value && app.autoRun.hosted.value -> BgLearningService.ACTION_RUN
            BgLearningSwitch.isEnabled(this) -> BgLearningService.ACTION_START
            else -> return
        }
        runCatching {
            ContextCompat.startForegroundService(this, BgLearningService.intent(this, action))
        }
    }
}
