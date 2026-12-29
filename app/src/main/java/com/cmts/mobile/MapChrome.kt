package com.cmts.mobile

import android.os.Build
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.*
import kotlin.math.*

/** Physical pixels obscured by the draggable sheet, independent of the provider's full canvas. */
data class MapCover(val left: Int = 0, val right: Int = 0, val bottom: Int = 0) {
    fun centerX(width: Int) = (width + left - right) * .5f
    fun centerY(height: Int) = (height - bottom) * .5f
    fun usable(width: Int, height: Int) = width - left - right > 1 && height - bottom > 1
}

@Composable
internal fun Modifier.visibleMap(cover: MapCover): Modifier = with(LocalDensity.current) {
    absolutePadding(left = cover.left.toDp(), right = cover.right.toDp(), bottom = cover.bottom.toDp())
}

internal val BottomGlassRadius = 22.dp
internal val SideGlassRadius = 16.dp

/**
 * Both the satellite Canvas and AMap's texture are in the same GPU render tree.
 * Keep the original map live. A small second layer samples only the covered region
 * and its blur margin. Never capture the window or blur the controls above the map.
 */
@Composable
internal fun Modifier.blurCoveredMap(cover: MapCover): Modifier {
    if (Build.VERSION.SDK_INT < 31 || cover == MapCover()) return this
    val source = rememberGraphicsLayer()
    val frost = rememberGraphicsLayer()
    return drawWithCache {
        val w = size.width.toInt()
        val h = size.height.toInt()
        if (!cover.usable(w, h)) return@drawWithCache onDrawWithContent { drawContent() }
        val x0 = if (cover.right > 0) w - cover.right else 0
        val x1 = if (cover.left > 0) cover.left else w
        val y0 = if (cover.bottom > 0) h - cover.bottom else 0
        val bottom = cover.bottom > 0
        val radius = CornerRadius((if (bottom) BottomGlassRadius else SideGlassRadius).toPx())
        val lower = if (bottom) CornerRadius.Zero else radius
        val mask = Path().apply {
            addRoundRect(RoundRect(x0.toFloat(), y0.toFloat(), x1.toFloat(), size.height,
                radius, radius, lower, lower))
        }
        // Include pixels either side of the glass edge so a road crosses it continuously.
        val blurPx = 18.dp.toPx()
        val margin = ceil(blurPx * 1.5f).toInt()
        val startX = (x0 - margin).coerceAtLeast(0)
        val startY = (y0 - margin).coerceAtLeast(0)
        val endX = (x1 + margin).coerceAtMost(w)
        val sampleSize = IntSize((endX - startX + 3) / 4, (h - startY + 3) / 4)
        // Fill fractional edge pixels too, otherwise a clear seam survives at the edge.
        val sx = sampleSize.width.toFloat() / (endX - startX)
        val sy = sampleSize.height.toFloat() / (h - startY)
        frost.renderEffect = BlurEffect(blurPx * sx, blurPx * sy, TileMode.Clamp)
        onDrawWithContent {
            source.record { this@onDrawWithContent.drawContent() }
            drawLayer(source)
            frost.record(size = sampleSize) {
                withTransform({
                    scale(sx, sy, Offset.Zero)
                    translate(-startX.toFloat(), -startY.toFloat())
                }) { drawLayer(source) }
            }
            clipPath(mask) {
                withTransform({
                    translate(startX.toFloat(), startY.toFloat())
                    scale(1f / sx, 1f / sy, Offset.Zero)
                }) { drawLayer(frost) }
            }
        }
    }
}

@Composable
internal fun MapKey(label: String, glyph: Glyph, tint: Color = Color.White, onClick: () -> Unit) {
    IconButton(onClick, Modifier.size(48.dp).semantics { contentDescription = label }) {
        CmtsIcon(glyph, 21.dp, tint)
    }
}

@Composable
internal fun MapNavigation(
    controlsOnStart: Boolean, cover: MapCover, follow: Boolean,
    toggle: () -> Unit, zoomIn: () -> Unit, zoomOut: () -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxSize().visibleMap(cover).padding(10.dp)) {
        if (maxHeight < 106.dp || maxWidth < 48.dp) return@BoxWithConstraints
        val edge = if (controlsOnStart) Alignment.BottomStart else Alignment.BottomEnd
        val lock: @Composable () -> Unit = {
            Surface(shape = CircleShape, border = if (follow) androidx.compose.foundation.BorderStroke(1.dp, CmtsColors.Gold) else GlassRim,
                color = OverlayFill) {
                MapKey(if (follow) "已锁定" else "锁定定位", Glyph.Locate, if (follow) CmtsColors.Gold else Color.White, toggle)
                if (follow) Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                    Canvas(Modifier.size(6.dp)) { drawCircle(CmtsColors.Gold) }
                }
            }
        }
        val zoom: @Composable (Boolean) -> Unit = { wide ->
            Surface(color = OverlayFill, shape = GlassShape, border = GlassRim) {
                if (wide) Row {
                    MapKey("放大", Glyph.Plus, onClick = zoomIn)
                    MapKey("缩小", Glyph.Minus, onClick = zoomOut)
                } else Column {
                    MapKey("放大", Glyph.Plus, onClick = zoomIn)
                    HorizontalDivider(Modifier.width(48.dp).padding(horizontal = 12.dp), color = RowRule)
                    MapKey("缩小", Glyph.Minus, onClick = zoomOut)
                }
            }
        }
        if (maxHeight < 224.dp && maxWidth > 165.dp) {
            Row(Modifier.align(edge), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                zoom(true)
                lock()
            }
        } else Column(Modifier.align(edge), verticalArrangement = Arrangement.spacedBy(9.dp)) {
            zoom(false)
            lock()
        }
    }
}

@Composable
internal fun SatelliteCredit(controlsOnStart: Boolean, worldPixels: Double, latitude: Double, mode: String,
                             horizontalKeys: Boolean, showScale: Boolean) {
    val density = LocalDensity.current
    val metersPerPx = 40075016.686 * cos(Math.toRadians(latitude)) / worldPixels
    val available = with(density) { 74.dp.toPx() } * metersPerPx
    val step = 10.0.pow(floor(log10(available)))
    val m = step * when {
        available >= step * 5 -> 5
        available >= step * 2 -> 2
        else -> 1
    }
    val width = with(density) { (m / metersPerPx).toFloat().toDp() }
    val small = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp, lineHeight = 13.sp,
        shadow = Shadow(Color.Black, Offset(0f, 1f), 4f), color = Color.White)
    val keys = if (horizontalKeys) 168.dp else 66.dp
    Row(Modifier.fillMaxWidth().padding(start = if (controlsOnStart) keys else 12.dp,
        end = if (controlsOnStart) 12.dp else keys, bottom = 13.dp),
        horizontalArrangement = Arrangement.spacedBy(7.dp, if (controlsOnStart) Alignment.End else Alignment.Start),
        verticalAlignment = Alignment.Bottom) {
        if (showScale) Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(if (m >= 1000) "${(m / 1000).toInt()} km" else "${m.toInt()} m", style = small)
            Canvas(Modifier.width(width).height(4.dp)) {
                fun rule(c: Color, stroke: Float) {
                    drawLine(c, Offset.Zero, Offset(0f, size.height), stroke)
                    drawLine(c, Offset(0f, size.height), Offset(size.width, size.height), stroke)
                    drawLine(c, Offset(size.width, 0f), Offset(size.width, size.height), stroke)
                }
                rule(Color(0x99000000), 2.dp.toPx())
                rule(Color.White, 1.dp.toPx())
            }
        }
        Text(SatelliteTiles.attribution, style = small, maxLines = 1)
        if (mode.isNotBlank()) Text(mode, style = small, maxLines = 1)
    }
}
