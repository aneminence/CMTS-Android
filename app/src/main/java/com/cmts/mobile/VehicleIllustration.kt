package com.cmts.mobile

import androidx.compose.foundation.Canvas
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.imageResource
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics

/** Orthographic views: vehicle nose is LEFT in the left-side view. The drawing rotates around its centre. */
@Composable
internal fun VehicleIllustration(side: Boolean, reading: String, modifier: Modifier = Modifier) {
    val artwork = ImageBitmap.imageResource(if (side) R.drawable.cmts_pitch else R.drawable.cmts_roll)
    val color = MaterialTheme.colorScheme
    val angle = reading.toFloatOrNull()
    val view = if (side) "车辆左视图，车头朝左" else "车辆正后视图"
    val description = if (angle == null) "$view，暂无姿态数据" else "$view，${if (side) "俯仰" else "侧倾"} $reading 度"
    Canvas(modifier.semantics { contentDescription = description }) {
        // The dial fits its viewport; a change of angle never changes the vehicle's size.
        val unit = minOf(size.width, size.height) / 116f
        if (unit <= 0f) return@Canvas
        val guide = Color(0xB3818181)
        withTransform({
            translate(center.x, center.y)
            scale(unit, unit, Offset.Zero)
        }) {
            // Restore the original circular instrument and stationary horizontal reference.
            drawCircle(guide, 53f, Offset.Zero, style = Stroke(.7f))
            for (tick in -90..90 step 15) rotate(tick.toFloat(), Offset.Zero) {
                for (sign in listOf(-1, 1)) {
                    drawLine(guide, Offset(sign * 48f, 0f), Offset(sign * 53f, 0f), 1f)
                }
            }
            drawLine(guide, Offset(-55f, 0f), Offset(55f, 0f), 1f)
            for (sign in listOf(-1, 1)) {
                drawLine(color.primary, Offset(sign * 45f, 0f), Offset(sign * 54f, 0f), 1.4f)
            }
            if (angle != null) {
                // Constant scales keep each view's entire rotation envelope inside radius 48.
                // Art uses the same optical centre and scale as the approved orthographic views.
                val vehicleScale = if (side) .28f else .41f
                // Preserve the existing vehicle convention: +pitch = nose down, +roll = left up.
                withTransform({ scale(vehicleScale, vehicleScale, Offset.Zero) }) {
                    rotate(if (side) -angle else angle, Offset.Zero) {
                        val width = if (side) 320 else 196
                        val height = if (side) 110 else 132
                        drawImage(
                            artwork,
                            dstOffset = IntOffset(-width / 2, -height / 2),
                            dstSize = IntSize(width, height),
                            filterQuality = FilterQuality.High,
                        )
                    }
                }
            }
        }
    }
}
