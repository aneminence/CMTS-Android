package com.cmts.mobile

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.paint
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Neutral glass over a live map. Only standalone pages receive the brand texture. */
internal val GlassShape = RoundedCornerShape(11.dp)
internal val GlassRim = BorderStroke(1.dp, Color(0x32FFFFFF))
internal val MeterFill = Color(0x81070707)
internal val OverlayFill = Color(0xDE101010)
internal val RowRule = Color(0x23FFFFFF)

@Composable
internal fun Modifier.cmtsBackdrop() = this
    .background(Color(0xFF101010))
    .paint(painterResource(R.drawable.cmts_obsidian), sizeToIntrinsics = false, contentScale = ContentScale.Crop)
    .background(Color(0x80060606))

internal fun Modifier.meterGlass() = this.clip(GlassShape)
    .background(MeterFill).border(GlassRim, GlassShape)

internal fun Modifier.sheetGlass(shape: Shape) = this.clip(shape)
    .background(Color(0xA7060707))
    .background(Brush.linearGradient(listOf(Color(0x0DFFFFFF), Color.Transparent, Color(0x18000000))))
    .border(GlassRim, shape)

internal enum class Glyph(val path: String) {
    Dash("M2 17a10 10 0 1 1 20 0M12 16l5-9M5 13h1M8 8l1 1M12 6v1M18 13h1M10 17a2 2 0 1 0 4 0a2 2 0 1 0-4 0"),
    Timer("M10 2h4M12 2v3M18 7l2-2M12 9v5l3 2M4 14a8 8 0 1 0 16 0a8 8 0 1 0-16 0"),
    Attitude("M3 9a10 10 0 0 1 18 0M3 15a10 10 0 0 0 18 0M1 12h6l2-3 5 6 3-3h6"),
    Plot("M3 3v17h18M6 15l4-6 4 4 6-9"),
    Folder("M3 5h7l2 2h9v12H3ZM3 10h18"),
    Route("M6 16a2 2 0 1 0 0 4a2 2 0 1 0 0-4M8 18h8a3 3 0 0 0 0-6H8a3 3 0 1 1 0-6h8M18 4a2 2 0 1 0 0 4a2 2 0 1 0 0-4"),
    Layers("M2 8l10-6 10 6-10 6ZM2 12l10 6 10-6M2 16l10 6 10-6"),
    Map("M2 5l7-3 6 3 7-3v17l-7 3-6-3-7 3ZM9 2v17M15 5v17"),
    Locate("M4 12a8 8 0 1 0 16 0a8 8 0 1 0-16 0M12 1v5m0 12v5M1 12h5m12 0h5"),
    Plus("M4 12h16M12 4v16"), Minus("M4 12h16"),
    Down("M5 9l7 7 7-7"), Up("M5 15l7-7 7 7"),
    Right("M9 5l7 7-7 7"), Left("M15 5l-7 7 7 7"),
    Pause("M8 5v14M16 5v14"), Play("M6 4l13 8-13 8Z"), Stop("M6 6h12v12H6Z"),
    Signal("M4 19v-2M9 19v-6M14 19V9M19 19V5"),
    Computer("M2 4h20v13H2ZM12 17v3M8 20h8"),
    Tune("M3 7h4m4 0h10M3 17h10m4 0h4M7 5h4v4H7ZM13 15h4v4h-4Z"),
    Back("M20 12H4m7-7-7 7 7 7")
}

internal val pageIcons = listOf(Glyph.Dash, Glyph.Timer, Glyph.Attitude, Glyph.Plot)

@Composable
internal fun CmtsIcon(icon: Glyph, size: Dp = 19.dp, tint: Color = LocalContentColor.current) {
    val path = remember(icon) { PathParser().parsePathString(icon.path).toPath() }
    Canvas(Modifier.size(size)) {
        val ratio = this.size.minDimension / 24f
        withTransform({ scale(ratio, ratio, androidx.compose.ui.geometry.Offset.Zero) }) {
            if (icon == Glyph.Stop) drawPath(path, tint)
            else drawPath(path, tint, style = Stroke(if (icon == Glyph.Pause) 3f else 1.75f, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}

@Composable
internal fun ToolAction(label: String, glyph: Glyph, onClick: () -> Unit, accent: Boolean = false) {
    TextButton(
        onClick = onClick, contentPadding = PaddingValues(horizontal = 6.dp),
        colors = ButtonDefaults.textButtonColors(contentColor = if (accent) CmtsColors.Gold else MaterialTheme.colorScheme.onSurface),
    ) {
        CmtsIcon(glyph, 16.dp)
        Spacer(Modifier.width(4.dp))
        Text(label, fontSize = 13.sp, maxLines = 1)
    }
}

@Composable
internal fun ReadoutSpeed(speed: String, modifier: Modifier, small: Boolean = false) {
    Column(modifier, verticalArrangement = Arrangement.Center) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            CmtsIcon(Glyph.Dash, 16.dp, CmtsColors.Gold)
            Text("速度", style = MaterialTheme.typography.labelLarge)
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom) {
            val size = if (small || speed.length >= 5) 36 else 48
            Text(speed, Modifier.weight(1f, fill = false), color = CmtsColors.Gold, maxLines = 1,
                style = MaterialTheme.typography.displayMedium.copy(fontSize = size.sp, lineHeight = (size + 6).sp))
            Text("km/h", Modifier.padding(start = 4.dp, bottom = 6.dp), style = MaterialTheme.typography.labelSmall)
        }
        val value = speed.toFloatOrNull()
        if (value != null) {
            val progress = (value / 160f).coerceIn(0f, 1f)
            Canvas(Modifier.fillMaxWidth().padding(top = 4.dp).height(4.dp)) {
                val step = this.size.width / 40f
                repeat(40) { i ->
                    drawRect(if (i < progress * 40) CmtsColors.Gold else Color(0x35FFFFFF),
                        androidx.compose.ui.geometry.Offset(i * step, 0f),
                        androidx.compose.ui.geometry.Size(step * .67f, this.size.height))
                }
            }
        }
    }
}

@Composable
internal fun MeterPair(label: String, value: String, unit: String) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
        Text(value, style = MaterialTheme.typography.titleMedium, maxLines = 1)
        if (unit.isNotEmpty()) Text(unit, Modifier.padding(start = 3.dp), fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
