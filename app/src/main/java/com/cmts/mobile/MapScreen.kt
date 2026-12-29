package com.cmts.mobile

import android.graphics.BitmapFactory
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import androidx.compose.ui.graphics.FilterQuality
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.*

// Provider-specific configuration stays outside sensor/storage code. WGS84 is never modified.
internal object SatelliteTiles {
 const val attribution = "© Google"
 /** Integer zoom Google satellite XYZ tiles commonly serve; 19 was too coarse for fine tracks. */
 const val MAX_ZOOM = 21
 fun url(z: Int, x: Int, y: Int) = "https://mt0.google.com/vt/lyrs=s&x=$x&y=$y&z=$z"
}

@Composable
fun GoogleTrackMap(modifier: Modifier = Modifier, offlineTrack: List<TrackPoint>? = null, controlsOnStart: Boolean = false, trackColor: Color = Color(0xFFD4AF37), cover: MapCover = MapCover()) {

 val context = LocalContext.current
 val userAgent = remember(context) {
  val version = cmtsVersionLabel(context).takeUnless { it == "—" }?.let { "/$it" }.orEmpty()
  "CMTS-Mobile$version (Android; ${context.packageName})"
 }
 var center by remember { mutableStateOf(project(39.086, 117.314)) }
 var zoom by remember { mutableDoubleStateOf(13.0) }
 var follow by remember { mutableStateOf(true) }
 var positioned by remember { mutableStateOf(false) }
 var dimensions by remember { mutableStateOf(IntSize.Zero) }
 var tiles by remember { mutableStateOf(mapOf<String, ImageBitmap>()) }
 val scope = rememberCoroutineScope()
 val downloads = remember { mutableMapOf<String, Job>() }
 val permits = remember { Semaphore(4) }
 val lru = remember { LinkedHashMap<String, ImageBitmap>(160, 0.75f, true) }
 var failed by remember { mutableStateOf(false) }
 var retry by remember { mutableIntStateOf(0) }
 val track = offlineTrack ?: Live.track
 val projectionCache = remember { TrackCoordinateCache { point -> project(point.latitude, point.longitude) } }
 val projected = remember(track) { projectionCache.get(track) }
 val latest = track.lastOrNull()
 LaunchedEffect(latest, follow) {
  if (latest != null && follow) {
   center = project(latest.latitude, latest.longitude)
   if (!positioned) { zoom = 16.0; positioned = true }
  }
 }
 val z = floor(zoom).toInt().coerceIn(1, SatelliteTiles.MAX_ZOOM)
 val count = 1 shl z
 val tileSize = 256.0 * 2.0.pow(zoom - z)
 val worldSize = tileSize * count
 val anchorX = cover.centerX(dimensions.width)
 val anchorY = cover.centerY(dimensions.height)
 val left = center.x * worldSize - anchorX
 val top = center.y * worldSize - anchorY
 val visible = remember(z, tileSize, center, dimensions, cover) {
  buildList {
   if (cover.usable(dimensions.width, dimensions.height)) {
    for (y in floor(top / tileSize).toInt()..floor((top + dimensions.height) / tileSize).toInt()) {
     if (y !in 0 until count) continue
     for (x in floor(left / tileSize).toInt()..floor((left + dimensions.width) / tileSize).toInt()) {
      add(Triple(x, y, "$z/${Math.floorMod(x, count)}/$y"))
     }
    }
   }
  }
 }
 val keys = visible.map { it.third }.toSet()
 val currentKeys by rememberUpdatedState(keys)
 LaunchedEffect(keys, retry) {
  failed = false
  keys.forEach { lru[it] } // Touch recently viewed tiles; bounded session-only memory cache.
  for (key in keys) {
   if (tiles.containsKey(key) || downloads.containsKey(key)) continue
   downloads[key] = scope.launch {
    try {
     permits.withPermit {
      if (key !in currentKeys) return@withPermit
      val bitmap = withContext(Dispatchers.IO) {
       try {
        val parts = key.split('/').map { it.toInt() }
        val connection = URL(SatelliteTiles.url(parts[0], parts[1], parts[2])).openConnection() as HttpURLConnection
        try {
         connection.setRequestProperty("User-Agent", userAgent)
         connection.connectTimeout = 5000; connection.readTimeout = 5000
         check(connection.responseCode == 200)
         connection.inputStream.use { BitmapFactory.decodeStream(it) }?.asImageBitmap()
        } finally { connection.disconnect() }
       } catch (e: CancellationException) { throw e }
       catch (e: Exception) { null }
      }
      if (bitmap != null) {
       lru[key] = bitmap
       while(lru.size > 160) {
        val victim = lru.keys.firstOrNull { it !in currentKeys } ?: lru.keys.first()
        lru.remove(victim)
       }
       tiles = lru.toMap()
      } else if(key in currentKeys) failed = true
     }
    } finally { downloads.remove(key) }
   }
  }
 }
 Box(modifier.clipToBounds().background(Color(0xFF171919))) {
  Canvas(Modifier.fillMaxSize().blurCoveredMap(cover).onSizeChanged { dimensions = it }.pointerInput(Unit) {
   detectTransformGestures { _, pan, scale, _ ->
    follow = false
    val size = 256 * 2.0.pow(zoom)
    center = WorldPoint(wrapX(center.x - pan.x / size), (center.y - pan.y / size).coerceIn(0.0, 1.0))
    zoom = (zoom + ln(scale.toDouble()) / ln(2.0)).coerceIn(1.0, SatelliteTiles.MAX_ZOOM.toDouble())
   }
  }) {
   // Draw cached levels first, spatially aligned, so zoom does not flash blank.
   for ((key, bitmap) in tiles.entries.sortedBy { it.key.substringBefore('/').toInt() }) {
    val parts = key.split('/').map { it.toInt() }
    if(parts[0] == z) continue
    val n = 1 shl parts[0]
    val edge = worldSize / n
    val dx = wrappedDelta((parts[1] + 0.5) / n - center.x) * worldSize + anchorX - edge / 2
    val dy = parts[2].toDouble() / n * worldSize - top
    if(dx + edge < 0 || dy + edge < 0 || dx > size.width || dy > size.height) continue
    drawImage(bitmap, dstOffset = IntOffset(dx.roundToInt(), dy.roundToInt()),
     dstSize = IntSize(ceil(edge).toInt().coerceAtLeast(1), ceil(edge).toInt().coerceAtLeast(1)), filterQuality = FilterQuality.Low)
   }
   for ((x, y, key) in visible) {
    val origin = IntOffset((x * tileSize - left).roundToInt(), (y * tileSize - top).roundToInt())
    tiles[key]?.let { drawImage(it, dstOffset = origin, dstSize = IntSize(ceil(tileSize).toInt() + 1, ceil(tileSize).toInt() + 1)) }
   }
    fun screen(index: Int): Offset {
     val w = projected[index]
    return Offset((wrappedDelta(w.x - center.x) * worldSize + anchorX).toFloat(), ((w.y - center.y) * worldSize + anchorY).toFloat())
   }
    for (i in 1 until track.size) {
     if (track[i].nanos - track[i-1].nanos in 1..10_000_000_000L) drawLine(trackColor, screen(i-1), screen(i), 5f)
   }
   latest?.let {
     val p = screen(track.lastIndex)
    val accuracy = if (offlineTrack == null) Live.samples["phone.gps"]?.values?.getOrNull(5) else null
    if (accuracy != null) {
     val radius = (accuracy * worldSize / (40075016.686 * cos(Math.toRadians(it.latitude)))).toFloat().coerceIn(0f, 2000f)
     drawCircle(Color(0x334EA5FF), radius, p)
     drawCircle(Color(0xFF4EA5FF), radius, p, style = Stroke(1f))
    }
    drawCircle(Color.White, 12f, p); drawCircle(Color(0xFFD4AF37), 8f, p)
   }
  }
  MapNavigation(controlsOnStart, cover, follow, { follow = !follow },
    { zoom = (zoom + 1).coerceAtMost(SatelliteTiles.MAX_ZOOM.toDouble()) },
    { zoom = (zoom - 1).coerceAtLeast(1.0) })
  BoxWithConstraints(Modifier.fillMaxSize().visibleMap(cover)) {
   val mode = when {
    offlineTrack != null -> "历史轨迹 · WGS84"
    Live.emulator -> "模拟器数据 · 非真机验收"
    else -> "WGS84"
   }
   // The zoom keys turn horizontal on short maps. Reserve their whole width beside the credit.
   val horizontalKeys = maxHeight < 244.dp && maxWidth > 185.dp
   val freeWidth = maxWidth - if (horizontalKeys) 168.dp else 66.dp
   if (freeWidth >= 64.dp && maxHeight > 80.dp) {
    val latitude = Math.toDegrees(atan(sinh(PI * (1 - 2 * center.y))))
    Box(Modifier.align(if (controlsOnStart) Alignment.BottomEnd else Alignment.BottomStart)) {
     SatelliteCredit(controlsOnStart, worldSize, latitude, if (freeWidth >= 264.dp) mode else "",
       horizontalKeys, showScale = freeWidth >= 152.dp)
    }
   }
   if ((latest == null || failed) && maxHeight >= 140.dp && maxWidth > 135.dp) {
    val narrow = maxWidth < 296.dp
    val warningWidth = if (narrow) 165.dp else maxWidth - 195.dp
    val warning = when {
     failed -> "底图加载失败，采集不受影响"
     narrow -> "等待定位"
     else -> "暂无 GNSS · 默认浏览天津东丽区"
    }
    Surface(modifier = Modifier.align(if (narrow) Alignment.TopCenter else if (controlsOnStart) Alignment.TopEnd else Alignment.TopStart)
      .padding(top = if (narrow) 68.dp else 12.dp, start = 10.dp, end = 10.dp)
      .widthIn(max = warningWidth), shape = GlassShape, color = OverlayFill, border = GlassRim) {
     Column(Modifier.padding(horizontal = 9.dp, vertical = 6.dp)) {
      Text(warning, color = if (failed) CmtsColors.Warning else Color.White, style = MaterialTheme.typography.labelSmall)
      if (failed) TextButton(onClick = { retry++ }) { Text("重试底图") }
     }
    }
   }
  }
 }
}




