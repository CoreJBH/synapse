package com.corejbh.synapse

import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import com.corejbh.synapse.core.ChatStore
import com.corejbh.synapse.core.SynapseCore
import com.corejbh.synapse.ui.SplashHost
import com.corejbh.synapse.ui.SynapseApp
import com.corejbh.synapse.ui.SynapseBlack
import com.corejbh.synapse.ui.SynapseTheme

class MainActivity : ComponentActivity() {

    private lateinit var core: SynapseCore
    private lateinit var chat: ChatStore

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
        // The cold-start theme paints the approved splash art in the window
        // background (API < 31). From here Compose owns the surface: drop the
        // bitmap so it can never flash behind the app on a redraw.
        window.setBackgroundDrawableResource(R.color.synapse_black)
        setContent {
            SynapseTheme {
                Surface(modifier = Modifier.fillMaxSize(), color = SynapseBlack) {
                    SplashHost {
                        SynapseApp(core = core, chat = chat)
                    }
                }
            }
        }
    }

    override fun onPause() {
        super.onPause()
        // Learned weights and memories survive process death.
        if (::core.isInitialized) core.save()
    }
}
