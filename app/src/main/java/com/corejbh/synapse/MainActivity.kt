package com.corejbh.synapse

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import com.corejbh.synapse.core.ChatStore
import com.corejbh.synapse.core.FileStateStore
import com.corejbh.synapse.core.PrefsKV
import com.corejbh.synapse.core.SynapseCore
import com.corejbh.synapse.ui.SynapseApp
import com.corejbh.synapse.ui.SynapseBlack
import com.corejbh.synapse.ui.SynapseTheme

class MainActivity : ComponentActivity() {

    private lateinit var core: SynapseCore
    private lateinit var chat: ChatStore

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        core = SynapseCore(FileStateStore(this))
        chat = ChatStore(PrefsKV(this))
        setContent {
            SynapseTheme {
                Surface(modifier = Modifier.fillMaxSize(), color = SynapseBlack) {
                    SynapseApp(core = core, chat = chat)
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
