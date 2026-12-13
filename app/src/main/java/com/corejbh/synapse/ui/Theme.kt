package com.corejbh.synapse.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.sp

/** Coradian palette: pure black, a single cyan accent, nothing else decorative. */
val SynapseBlack = Color(0xFF000000)
val SynapsePanel = Color(0xFF07090A)
val SynapseCyan = Color(0xFF00E5FF)
val SynapseCyanDim = Color(0xFF0B3A42)
val SynapseText = Color(0xFFE6F7FA)
val SynapseMuted = Color(0xFF6C8189)
val SynapseWarn = Color(0xFFFFB300)
val SynapseBad = Color(0xFFFF5252)
val SynapseGood = Color(0xFF00E676)

private val Mono = FontFamily.Monospace

val SynapseTypography = Typography(
    bodyLarge = TextStyle(fontFamily = FontFamily.Default, fontSize = 15.sp, color = SynapseText),
    bodyMedium = TextStyle(fontFamily = FontFamily.Default, fontSize = 13.sp, color = SynapseText),
    bodySmall = TextStyle(fontFamily = FontFamily.Default, fontSize = 11.sp, color = SynapseMuted),
    labelSmall = TextStyle(fontFamily = Mono, fontSize = 10.sp, color = SynapseMuted),
    titleLarge = TextStyle(fontFamily = FontFamily.Default, fontSize = 18.sp, color = SynapseText),
)

@Composable
fun SynapseTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            background = SynapseBlack,
            surface = SynapseBlack,
            onBackground = SynapseText,
            onSurface = SynapseText,
            primary = SynapseCyan,
            onPrimary = SynapseBlack,
            secondary = SynapseCyanDim,
            error = SynapseBad,
        ),
        typography = SynapseTypography,
        content = content,
    )
}
