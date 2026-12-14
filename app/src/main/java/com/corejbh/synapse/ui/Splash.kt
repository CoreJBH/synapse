package com.corejbh.synapse.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import com.corejbh.synapse.R
import kotlinx.coroutines.delay

/**
 * The approved splash artwork, drawn over the first frames and faded out.
 *
 * The system splash (Android 12+) can only show an icon in its masked icon area,
 * so the `SYNAPSE` wordmark would be cropped there. This shows the approved
 * image whole — 1:1, `ContentScale.Fit`, centred on the same #000000 — for a
 * beat after the first frame, then fades away while the app stays live
 * underneath (nothing is blocked: the screen behind is already composed).
 */
@Composable
fun SplashHost(content: @Composable () -> Unit) {
    var visible by remember { mutableStateOf(true) }

    LaunchedEffect(Unit) {
        delay(SPLASH_HOLD_MS)
        visible = false
    }

    Box(Modifier.fillMaxSize().background(SynapseBlack)) {
        content()
        AnimatedVisibility(
            visible = visible,
            enter = EnterTransition.None,
            exit = fadeOut(animationSpec = tween(durationMillis = SPLASH_FADE_MS)),
        ) {
            SplashArt()
        }
    }
}

@Composable
private fun SplashArt() {
    Box(
        Modifier.fillMaxSize().background(SynapseBlack),
        contentAlignment = Alignment.Center,
    ) {
        // 62 % of the width, locked to the artwork's own 1:1 aspect: no stretch,
        // no crop, and on a tall phone it never reaches the system bars.
        Image(
            painter = painterResource(R.drawable.synapse_splash),
            contentDescription = stringResource(R.string.app_name),
            modifier = Modifier.fillMaxWidth(0.62f).aspectRatio(1f),
            contentScale = ContentScale.Fit,
        )
    }
}

/** Long enough to read the wordmark, short enough not to be in the way. */
private const val SPLASH_HOLD_MS = 650L
private const val SPLASH_FADE_MS = 280
