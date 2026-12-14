package com.corejbh.synapse.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

enum class Glyph { Drawer, Plus, Dots, Send, Attach, Mic, Dot, Back, Check, Cross, Bubble, Flask, ChevronDown, ChevronUp }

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
            Glyph.Bubble -> {
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(s * 0.16f, s * 0.22f),
                    size = androidx.compose.ui.geometry.Size(s * 0.68f, s * 0.5f),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(s * 0.14f),
                    style = stroke,
                )
                drawLine(tint, Offset(s * 0.34f, s * 0.72f), Offset(s * 0.30f, s * 0.84f), stroke.width)
                drawLine(tint, Offset(s * 0.30f, s * 0.84f), Offset(s * 0.46f, s * 0.72f), stroke.width)
            }
            Glyph.Flask -> {
                // neck, shoulder, body, base — a lab flask, no fill
                drawLine(tint, Offset(s * 0.42f, s * 0.2f), Offset(s * 0.42f, s * 0.4f), stroke.width)
                drawLine(tint, Offset(s * 0.58f, s * 0.2f), Offset(s * 0.58f, s * 0.4f), stroke.width)
                drawLine(tint, Offset(s * 0.36f, s * 0.2f), Offset(s * 0.64f, s * 0.2f), stroke.width)
                drawLine(tint, Offset(s * 0.42f, s * 0.4f), Offset(s * 0.24f, s * 0.76f), stroke.width)
                drawLine(tint, Offset(s * 0.58f, s * 0.4f), Offset(s * 0.76f, s * 0.76f), stroke.width)
                drawLine(tint, Offset(s * 0.24f, s * 0.76f), Offset(s * 0.76f, s * 0.76f), stroke.width)
            }
            Glyph.ChevronDown -> {
                drawLine(tint, Offset(s * 0.28f, s * 0.42f), Offset(s * 0.5f, s * 0.64f), stroke.width)
                drawLine(tint, Offset(s * 0.5f, s * 0.64f), Offset(s * 0.72f, s * 0.42f), stroke.width)
            }
            Glyph.ChevronUp -> {
                drawLine(tint, Offset(s * 0.28f, s * 0.58f), Offset(s * 0.5f, s * 0.36f), stroke.width)
                drawLine(tint, Offset(s * 0.5f, s * 0.36f), Offset(s * 0.72f, s * 0.58f), stroke.width)
            }
        }
    }
}

/**
 * The Synapse mark: a cyan chip die with dendrites on three sides and one axon
 * sweeping down-right into three terminals.
 *
 * Same drawing as the launcher icon (res/drawable/ic_launcher_foreground.xml),
 * authored in the 108-unit adaptive-icon space and scaled to the Canvas, so the
 * in-app mark and the app icon stay identical at 34 dp and 96 dp.
 */
@Composable
fun NeuronMark(size: Int = 92, tint: Color = SynapseCyan) {
    Canvas(Modifier.size(size.dp)) {
        // Geometry lives in 108-unit space (the adaptive-icon viewport), so the
        // in-app mark and the launcher icon are the same drawing at any size.
        val u = this.size.width / 108f
        val floorPx = 1.dp.toPx()   // keeps hairlines readable at 34 dp
        fun sw(v: Float) = (v * u).coerceAtLeast(floorPx)

        fun node(x: Float, y: Float, r: Float, w: Float) {
            drawCircle(tint, r * u, Offset(x * u, y * u), style = Stroke(sw(w)))
        }

        // chip die + inner die
        drawRoundRect(
            color = tint,
            topLeft = Offset(43.15f * u, 40.45f * u),
            size = Size(21.7f * u, 21.7f * u),
            cornerRadius = CornerRadius(3f * u),
            style = Stroke(sw(2.3f)),
        )
        drawRoundRect(
            color = tint,
            topLeft = Offset(49.5f * u, 46.8f * u),
            size = Size(9f * u, 9f * u),
            cornerRadius = CornerRadius(1.4f * u),
            style = Stroke(sw(1.5f)),
        )

        // pins between the dendrites (top, left, right)
        val pins = listOf(
            floatArrayOf(50.4f, 38.3f, 50.4f, 35.9f),
            floatArrayOf(41f, 47.7f, 38.6f, 47.7f),
            floatArrayOf(67f, 47.7f, 69.4f, 47.7f),
            floatArrayOf(57.6f, 38.3f, 57.6f, 35.9f),
            floatArrayOf(41f, 54.9f, 38.6f, 54.9f),
            floatArrayOf(67f, 54.9f, 69.4f, 54.9f),
        )
        for (p in pins) {
            drawLine(tint, Offset(p[0] * u, p[1] * u), Offset(p[2] * u, p[3] * u), sw(1.3f), StrokeCap.Round)
        }

        // dendrites: top / left / right; each trace ends in a hollow node
        // (polyline points, then the node: x, y, radius)
        val dendrites = listOf(
            floatArrayOf(54f, 38.3f, 54f, 32.1f) to floatArrayOf(54f, 29.3f, 2.1f),
            floatArrayOf(47.8f, 38.3f, 47.8f, 36.1f, 44.71f, 32.11f) to floatArrayOf(43f, 29.9f, 2.1f),
            floatArrayOf(60.2f, 38.3f, 60.2f, 36.1f, 63.29f, 32.11f) to floatArrayOf(65f, 29.9f, 2.1f),
            floatArrayOf(41f, 51.3f, 34.2f, 51.3f) to floatArrayOf(31.4f, 51.3f, 2.1f),
            floatArrayOf(41f, 45.3f, 37.6f, 45.3f, 33.68f, 42.52f) to floatArrayOf(31.4f, 40.9f, 2.1f),
            floatArrayOf(41f, 57.3f, 37.6f, 57.3f, 33.68f, 60.08f) to floatArrayOf(31.4f, 61.7f, 2.1f),
            floatArrayOf(67f, 51.3f, 73.8f, 51.3f) to floatArrayOf(76.6f, 51.3f, 2.1f),
            floatArrayOf(67f, 45.3f, 70.4f, 45.3f, 74.32f, 42.52f) to floatArrayOf(76.6f, 40.9f, 2.1f),
            floatArrayOf(67f, 57.3f, 70.4f, 57.3f, 74.32f, 60.08f) to floatArrayOf(76.6f, 61.7f, 2.1f),
        )
        for ((pts, nodeAt) in dendrites) {
            val path = Path().apply {
                moveTo(pts[0] * u, pts[1] * u)
                var i = 2
                while (i < pts.size) {
                    lineTo(pts[i] * u, pts[i + 1] * u)
                    i += 2
                }
            }
            drawPath(path, tint, style = Stroke(sw(1.9f), cap = StrokeCap.Round, join = StrokeJoin.Round))
            node(nodeAt[0], nodeAt[1], nodeAt[2], 1.4f)
        }

        // axon: down out of the die, then right, into three terminals
        val axon = Path().apply {
            moveTo(54f * u, 64.3f * u)
            lineTo(54f * u, 68.9f * u)
            cubicTo(54f * u, 72.9f * u, 56.2f * u, 74.6f * u, 58.6f * u, 74.6f * u)
        }
        drawPath(axon, tint, style = Stroke(sw(2.2f), cap = StrokeCap.Round, join = StrokeJoin.Round))

        // terminal branches (control 1, control 2, tip) and their nodes
        val terminals = listOf(
            floatArrayOf(62.4f, 73.6f, 65.6f, 71.6f, 67.6f, 69.4f) to floatArrayOf(67.6f, 69.4f, 1f),
            floatArrayOf(62.6f, 74.8f, 66.6f, 74.7f, 70.4f, 74.4f) to floatArrayOf(70.4f, 74.4f, 1f),
            floatArrayOf(60.8f, 75.4f, 63f, 78f, 65.2f, 79.4f) to floatArrayOf(65.2f, 79.4f, 1f),
        )
        for ((curve, tip) in terminals) {
            val path = Path().apply {
                moveTo(58.6f * u, 74.6f * u)
                cubicTo(curve[0] * u, curve[1] * u, curve[2] * u, curve[3] * u, curve[4] * u, curve[5] * u)
            }
            drawPath(path, tint, style = Stroke(sw(1.6f), cap = StrokeCap.Round, join = StrokeJoin.Round))
            node(tip[0], tip[1], tip[2], 1.1f)
        }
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
    onMenu: (() -> Unit)?,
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
        if (onMenu != null) {
            Box(
                Modifier.size(42.dp).clickable(onClick = onMenu),
                contentAlignment = Alignment.Center,
            ) { GlyphIcon(Glyph.Dots, tint = SynapseMuted) }
        }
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

/**
 * A numbered Lab card. The Lab screen is one scroll of four of these, so a
 * section is always visibly its own block instead of a run of loose rows.
 */
@Composable
fun LabCard(
    index: String,
    title: String,
    subtitle: String? = null,
    trailing: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val shape = RoundedCornerShape(14.dp)
    Column(
        Modifier
            .fillMaxWidth()
            .padding(top = 10.dp)
            .border(1.dp, SynapseCyanDim.copy(alpha = 0.55f), shape)
            .background(SynapsePanel, shape)
            .padding(horizontal = 12.dp, vertical = 12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                index,
                color = SynapseCyan,
                fontSize = 10.sp,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier
                    .border(1.dp, SynapseCyanDim, RoundedCornerShape(6.dp))
                    .padding(horizontal = 5.dp, vertical = 2.dp),
            )
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f)) {
                Text(title, color = SynapseText, fontSize = 13.sp, fontFamily = FontFamily.Monospace)
                if (subtitle != null) {
                    Text(subtitle, color = SynapseMuted, fontSize = 9.sp)
                }
            }
            trailing?.invoke()
        }
        Spacer(Modifier.height(10.dp))
        content()
    }
}

/** A row that opens a block of raw registers in place. */
@Composable
fun ExpandRow(label: String, expanded: Boolean, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            color = SynapseCyan,
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier.weight(1f),
        )
        GlyphIcon(
            if (expanded) Glyph.ChevronUp else Glyph.ChevronDown,
            tint = SynapseMuted,
            size = 16,
        )
    }
}

/**
 * The two top-level destinations, always both visible at the bottom.
 * There is no third entry and no developer menu: everything else lives inside
 * the Lab screen's four cards.
 */
@Composable
fun BottomTabBar(tabs: List<Pair<Glyph, String>>, selected: Int, onSelect: (Int) -> Unit) {
    Column(Modifier.fillMaxWidth().background(SynapseBlack)) {
        HorizontalDivider(color = SynapseCyanDim.copy(alpha = 0.6f))
        Row(
            Modifier.fillMaxWidth().navigationBarsPadding().padding(vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            tabs.forEachIndexed { i, (glyph, label) ->
                val on = i == selected
                Row(
                    Modifier
                        .weight(1f)
                        .clickable { onSelect(i) }
                        .background(
                            if (on) SynapseCyanDim.copy(alpha = 0.22f) else Color.Transparent,
                            RoundedCornerShape(10.dp),
                        )
                        .padding(vertical = 8.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    GlyphIcon(glyph, tint = if (on) SynapseCyan else SynapseMuted, size = 16)
                    Spacer(Modifier.width(7.dp))
                    Text(
                        label,
                        color = if (on) SynapseCyan else SynapseMuted,
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            }
        }
    }
}
