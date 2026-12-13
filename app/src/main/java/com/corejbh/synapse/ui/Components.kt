package com.corejbh.synapse.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

enum class Glyph { Drawer, Plus, Dots, Send, Attach, Mic, Dot, Back, Check, Cross }

/** All iconography is drawn: no icon dependency, and every stroke is the accent. */
@Composable
fun GlyphIcon(
    glyph: Glyph,
    tint: Color = SynapseCyan,
    size: Int = 22,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier.size(size.dp)) {
        val w = this.size.width
        val h = this.size.height
        val s = minOf(w, h)
        val stroke = Stroke(width = s * 0.09f, cap = StrokeCap.Round)
        when (glyph) {
            Glyph.Drawer -> {
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(s * 0.12f, s * 0.25f),
                    size = androidx.compose.ui.geometry.Size(s * 0.76f, s * 0.5f),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(s * 0.08f),
                    style = stroke,
                )
                drawLine(tint, Offset(s * 0.38f, s * 0.25f), Offset(s * 0.38f, s * 0.75f), stroke.width)
            }
            Glyph.Plus -> {
                drawLine(tint, Offset(s * 0.5f, s * 0.22f), Offset(s * 0.5f, s * 0.78f), stroke.width)
                drawLine(tint, Offset(s * 0.22f, s * 0.5f), Offset(s * 0.78f, s * 0.5f), stroke.width)
            }
            Glyph.Dots -> {
                for (i in 0..2) {
                    drawCircle(tint, s * 0.07f, Offset(s * 0.5f, s * (0.28f + 0.22f * i)))
                }
            }
            Glyph.Send -> {
                drawLine(tint, Offset(s * 0.5f, s * 0.78f), Offset(s * 0.5f, s * 0.24f), stroke.width)
                drawLine(tint, Offset(s * 0.28f, s * 0.46f), Offset(s * 0.5f, s * 0.22f), stroke.width)
                drawLine(tint, Offset(s * 0.72f, s * 0.46f), Offset(s * 0.5f, s * 0.22f), stroke.width)
            }
            Glyph.Attach -> {
                drawArc(
                    color = tint,
                    startAngle = 200f,
                    sweepAngle = 220f,
                    useCenter = false,
                    topLeft = Offset(s * 0.2f, s * 0.2f),
                    size = androidx.compose.ui.geometry.Size(s * 0.6f, s * 0.6f),
                    style = stroke,
                )
                drawLine(tint, Offset(s * 0.5f, s * 0.3f), Offset(s * 0.5f, s * 0.7f), stroke.width)
            }
            Glyph.Mic -> {
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(s * 0.36f, s * 0.18f),
                    size = androidx.compose.ui.geometry.Size(s * 0.28f, s * 0.42f),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(s * 0.14f),
                    style = stroke,
                )
                drawArc(
                    color = tint,
                    startAngle = 0f,
                    sweepAngle = 180f,
                    useCenter = false,
                    topLeft = Offset(s * 0.26f, s * 0.4f),
                    size = androidx.compose.ui.geometry.Size(s * 0.48f, s * 0.34f),
                    style = stroke,
                )
            }
            Glyph.Dot -> drawCircle(tint, s * 0.16f, Offset(s * 0.5f, s * 0.5f))
            Glyph.Back -> {
                drawLine(tint, Offset(s * 0.7f, s * 0.5f), Offset(s * 0.3f, s * 0.5f), stroke.width)
                drawLine(tint, Offset(s * 0.45f, s * 0.3f), Offset(s * 0.3f, s * 0.5f), stroke.width)
                drawLine(tint, Offset(s * 0.45f, s * 0.7f), Offset(s * 0.3f, s * 0.5f), stroke.width)
            }
            Glyph.Check -> {
                drawLine(tint, Offset(s * 0.25f, s * 0.52f), Offset(s * 0.45f, s * 0.72f), stroke.width)
                drawLine(tint, Offset(s * 0.45f, s * 0.72f), Offset(s * 0.78f, s * 0.3f), stroke.width)
            }
            Glyph.Cross -> {
                drawLine(tint, Offset(s * 0.28f, s * 0.28f), Offset(s * 0.72f, s * 0.72f), stroke.width)
                drawLine(tint, Offset(s * 0.72f, s * 0.28f), Offset(s * 0.28f, s * 0.72f), stroke.width)
            }
        }
    }
}

/** The Synapse mark: a cyan chip with a neuron tail. Also the launcher motif. */
@Composable
fun NeuronMark(size: Int = 92, tint: Color = SynapseCyan) {
    Canvas(Modifier.size(size.dp)) {
        val s = this.size.width
        val stroke = Stroke(width = s * 0.028f, join = androidx.compose.ui.graphics.StrokeJoin.Round)
        val left = s * 0.16f
        val top = s * 0.16f
        val side = s * 0.46f

        drawRoundRect(
            color = tint.copy(alpha = 0.85f),
            topLeft = Offset(left, top),
            size = androidx.compose.ui.geometry.Size(side, side),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(s * 0.06f),
            style = Stroke(width = s * 0.034f),
        )
        // inner die
        drawRoundRect(
            color = tint.copy(alpha = 0.45f),
            topLeft = Offset(left + side * 0.26f, top + side * 0.26f),
            size = androidx.compose.ui.geometry.Size(side * 0.48f, side * 0.48f),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(s * 0.02f),
            style = Stroke(width = s * 0.022f),
        )
        // pins
        for (i in 0..2) {
            val y = top + side * (0.22f + 0.28f * i)
            drawLine(tint.copy(alpha = 0.7f), Offset(left - s * 0.07f, y), Offset(left, y), s * 0.02f)
        }
        // neuron tail: axon leaving the chip and branching into synapses
        val start = Offset(left + side, top + side * 0.5f)
        val mid = Offset(s * 0.74f, s * 0.5f)
        drawLine(tint, start, mid, s * 0.028f)
        for (i in -1..1) {
            val end = Offset(s * 0.94f, s * 0.5f + i * s * 0.13f)
            drawLine(tint.copy(alpha = 0.8f), mid, end, s * 0.022f)
            drawCircle(tint, s * 0.024f, end)
        }
        drawCircle(tint, s * 0.03f, mid)
        // still empty inside: this is a diagram, not a mascot
        drawCircle(tint.copy(alpha = 0.9f), s * 0.012f, Offset(s * 0.5f, s * 0.5f))
    }
}

@Composable
fun ModeChip(label: String, active: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(50)
    Box(
        Modifier
            .height(30.dp)
            .border(1.dp, if (active) SynapseCyan else SynapseMuted, shape)
            .background(if (active) SynapseCyanDim.copy(alpha = 0.35f) else Color.Transparent, shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = if (active) SynapseCyan else SynapseMuted,
            fontSize = 12.sp,
            fontFamily = FontFamily.Monospace,
        )
    }
}

@Composable
fun TopBar(
    onDrawer: () -> Unit,
    chipLabel: String,
    chipActive: Boolean,
    onChip: () -> Unit,
    onNew: (() -> Unit)?,
    onMenu: () -> Unit,
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 6.dp, end = 6.dp, top = 6.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(42.dp).clickable(onClick = onDrawer),
            contentAlignment = Alignment.Center,
        ) { GlyphIcon(Glyph.Drawer) }

        Box(Modifier.padding(start = 2.dp)) { ModeChip(chipLabel, chipActive, onChip) }

        androidx.compose.foundation.layout.Spacer(Modifier.width(8.dp))
        trailing?.invoke()
        androidx.compose.foundation.layout.Spacer(Modifier.weight(1f))

        if (onNew != null) {
            Box(
                Modifier.size(42.dp).clickable(onClick = onNew),
                contentAlignment = Alignment.Center,
            ) { GlyphIcon(Glyph.Plus, tint = SynapseMuted) }
        }
        Box(
            Modifier.size(42.dp).clickable(onClick = onMenu),
            contentAlignment = Alignment.Center,
        ) { GlyphIcon(Glyph.Dots, tint = SynapseMuted) }
    }
}

@Composable
fun PillInput(
    value: String,
    hint: String,
    onValueChange: (String) -> Unit,
    onSend: () -> Unit,
    onUnavailable: () -> Unit,
) {
    val shape = RoundedCornerShape(28)
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 10.dp)
            .border(1.dp, SynapseCyanDim, shape)
            .background(SynapsePanel, shape)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(Modifier.weight(1f)) {
            if (value.isEmpty()) {
                Text(hint, color = SynapseMuted, fontSize = 13.sp)
            }
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                textStyle = TextStyle(color = SynapseText, fontSize = 14.sp),
                cursorBrush = SolidColor(SynapseCyan),
                modifier = Modifier.fillMaxWidth(),
                maxLines = 4,
            )
        }
        Box(Modifier.size(24.dp).clickable(onClick = onUnavailable), Alignment.Center) {
            GlyphIcon(Glyph.Attach, tint = SynapseMuted, size = 20)
        }
        Box(Modifier.size(24.dp).clickable(onClick = onUnavailable), Alignment.Center) {
            GlyphIcon(Glyph.Mic, tint = SynapseMuted, size = 20)
        }
        Box(
            Modifier
                .size(34.dp)
                .background(if (value.isBlank()) SynapseCyanDim else SynapseCyan, RoundedCornerShape(50))
                .clickable(enabled = value.isNotBlank(), onClick = onSend),
            contentAlignment = Alignment.Center,
        ) {
            GlyphIcon(Glyph.Send, tint = if (value.isBlank()) SynapseMuted else SynapseBlack, size = 18)
        }
    }
}

@Composable
fun SectionLabel(text: String) {
    Text(
        text = text.uppercase(),
        color = SynapseMuted,
        fontSize = 10.sp,
        fontFamily = FontFamily.Monospace,
        modifier = Modifier.padding(top = 12.dp, bottom = 4.dp),
    )
}

@Composable
fun KeyValueRow(key: String, value: String, warn: Boolean = false) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(key, color = SynapseMuted, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
        androidx.compose.foundation.layout.Spacer(Modifier.weight(1f))
        Text(
            value,
            color = if (warn) SynapseWarn else SynapseText,
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace,
        )
    }
}
