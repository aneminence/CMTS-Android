package com.cmts.mobile
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.progressSemantics
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.contentDescription
import kotlin.math.roundToInt
import androidx.compose.ui.draw.clipToBounds

import android.Manifest
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.provider.OpenableColumns
import android.hardware.usb.UsbManager
import android.os.Build
import android.widget.Toast
import android.content.res.Configuration
import android.os.Bundle
import android.os.SystemClock
import android.view.Surface
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.clickable
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.gestures.animateTo
import androidx.compose.foundation.gestures.anchoredDraggable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.DraggableAnchors
import androidx.compose.foundation.gestures.AnchoredDraggableState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.VerticalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.animation.core.exponentialDecay
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.layout.layout
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.*
import java.io.File
import com.cmts.mobile.performance.PerformanceController
import com.cmts.mobile.performance.PerformancePane
import com.cmts.mobile.remote.RemoteBridge
import com.cmts.mobile.remote.RemoteIdentityStore
import com.cmts.mobile.remote.LocalIpv4
class MainActivity : ComponentActivity() {
 private var previewBound = false
 private var previewBinder: CaptureService.PreviewBinder? = null
 private val previewPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
  previewBinder?.refresh()
 }
 private val previewConnection = object : android.content.ServiceConnection {
  override fun onServiceConnected(name: android.content.ComponentName, service: android.os.IBinder) {
   previewBinder = service as CaptureService.PreviewBinder
   previewBinder?.refresh()
  }
  override fun onServiceDisconnected(name: android.content.ComponentName) { previewBinder = null }
 }
 override fun onStart() {
  super.onStart()
  previewBound = bindService(Intent(this, CaptureService::class.java), previewConnection, BIND_AUTO_CREATE)
  val prefs = getSharedPreferences("preview", MODE_PRIVATE)
  if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED && !prefs.getBoolean("requested", false)) {
   prefs.edit().putBoolean("requested", true).apply()
   previewPermissions.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
  }
  if (Live.gnssSource != GnssSource.PHONE) startExternalGnss()
 }
 override fun onStop() {
  if (previewBound) unbindService(previewConnection)
  previewBound = false
  previewBinder = null
  super.onStop()
 }
 private var filesVisible by mutableStateOf(false)
 private var pendingPerfCapture by mutableStateOf(false)
 private var pendingExternalGnss = false
 private val usbPermissionAction get() = "$packageName.USB_GNSS_PERMISSION"
 private val usbPermissionReceiver = object : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent) {
   if (intent.action != usbPermissionAction) return
   if (GnssSourceSettings.load(this@MainActivity) != GnssSource.EXTERNAL) return
   val usb = getSystemService(UsbManager::class.java)
   val device = usb.deviceList[intent.getStringExtra("requestedDeviceName")]
   val granted = device != null && usb.hasPermission(device)
   if (granted) startExternalGnss()
   else Live.gnssStatus = "USB 授权被拒绝，未改用外接定位"
  }
 }
 private var fileStatus by mutableStateOf("")
 private var busy by mutableStateOf(false)
 private var importedVbo by mutableStateOf<VboData?>(null)
 private var importedKml by mutableStateOf<KmlData?>(null)
 private var replay by mutableStateOf<ReplayData?>(null)
 private var replayIndex by mutableIntStateOf(0)
 private var replaySpeed by mutableDoubleStateOf(1.0)
 private var playing by mutableStateOf(false)
 private fun openReplay(session: File) = job {
  fileStatus = "正在读取历史记录…"
  replay = withContext(Dispatchers.IO) { Replay.read(session, cacheDir) { percent -> runOnUiThread { fileStatus = "正在读取历史记录：$percent%" } } }; replayIndex = 0; playing = false; filesVisible = false
  "已打开历史记录"
 }
 private var csvSession: File? = null
 private val exportCsv = registerForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
  val session = csvSession
  if(uri != null && session != null) job { withContext(Dispatchers.IO) {
   require(File(session,"closed.marker").exists()) { "请先停止并保存记录" }
   requireNotNull(contentResolver.openOutputStream(uri)).use { out -> SessionCatalog.copyRawCsv(session, out) }
   "CSV 已导出（完整原始采样）"
  } }
 }
 private var preparedVbo: File? = null
 private fun job(block: suspend () -> String) {
  busy = true
  lifecycleScope.launch {
   fileStatus = try { block() } catch(e: Exception) { "操作失败：${e.message}" }
   busy = false
  }
 }
 private val exportVbo = registerForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
  val prepared = preparedVbo
  if(uri != null && prepared != null) job { withContext(Dispatchers.IO) {
   requireNotNull(contentResolver.openOutputStream(uri)).use { out -> prepared.inputStream().use { it.copyTo(out) } }
   "VBO 已导出"
  } }
 }
 private val exportKml = registerForActivityResult(ActivityResultContracts.CreateDocument("application/vnd.google-earth.kml+xml")) { uri ->
  val prepared = File(cacheDir, "export.kml")
  if(uri != null) job { withContext(Dispatchers.IO) {
   require(prepared.exists()) { "导出临时文件已丢失，请重新生成 KML" }
   requireNotNull(contentResolver.openOutputStream(uri)).use { out -> prepared.inputStream().use { it.copyTo(out) } }
   "KML 已导出"
  } }
 }
 private fun prepareKml(session: File) = job {
  val count = withContext(Dispatchers.IO) {
   File(cacheDir, "export.kml").bufferedWriter().use { Kml.export(session, it) }
  }
  exportKml.launch("${SessionCatalog.exportBaseName(session)}.kml")
  "KML 已生成（$count 个真实 GNSS 点），请选择保存位置"
 }
 private val openRecordingFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
  if(uri != null) job {
   withContext(Dispatchers.IO) {
    val name = uriDisplayName(uri)
    val text = requireNotNull(contentResolver.openInputStream(uri)).bufferedReader().use { it.readText() }
    if (looksLikeKml(name, text)) {
     importedKml = Kml.read(text.reader())
     importedVbo = null
     "已打开 KML「${importedKml!!.name}」，${importedKml!!.track.size} 个轨迹点；离线文件"
    } else {
     importedVbo = Vbo.read(text.reader())
     importedKml = null
     "已打开 ${importedVbo!!.rows.size} 行、${importedVbo!!.columns.size} 个通道；离线文件"
    }
   }
  }
 }
 private fun uriDisplayName(uri: android.net.Uri): String {
  contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
   val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
   if (index >= 0 && cursor.moveToFirst()) return cursor.getString(index).orEmpty()
  }
  return uri.lastPathSegment.orEmpty()
 }
 private fun looksLikeKml(name: String, text: String): Boolean {
  val lower = name.lowercase()
  if (lower.endsWith(".kml")) return true
  if (lower.endsWith(".vbo")) return false
  val head = text.trimStart().removePrefix("\uFEFF").take(256).lowercase()
  return head.contains("<kml") || (head.startsWith("<?xml") && "kml" in head)
 }
 private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
  if(result[Manifest.permission.ACCESS_FINE_LOCATION] == true) {
   if (pendingExternalGnss) { pendingExternalGnss = false; startExternalGnss() }
   else if (pendingPerfCapture) { pendingPerfCapture = false; beginPerformanceCapture() }
   else beginRecording()
  } else {
   pendingPerfCapture = false
   if (pendingExternalGnss) {
    pendingExternalGnss = false
    Live.gnssStatus = "需要定位权限才能在后台使用外接定位"
   } else {
    Live.status = "需要精确定位授权；未开始采集"
   }
  }
 }
 private fun beginRecording() {
  RecordingCommands.start(this)
 }
 private fun beginPerformanceCapture() {
  startForegroundService(CaptureService.acquireIntent(this, CaptureService.CLIENT_PERF))
 }
 /** Default-on continuous scoring; only when location is already granted (no prompt on launch). */
 private fun autoArmPerformance() {
  if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return
  PerformanceController.autoArmIfEnabled(filesDir) { beginPerformanceCapture() }
 }
 private fun releasePerformanceCaptureIfIdle() {
  if (!PerformanceController.holdCapture) {
   startService(CaptureService.releaseIntent(this, CaptureService.CLIENT_PERF))
  }
 }
 private fun prepareVbo(session: File) = job {
  val prepared = withContext(Dispatchers.IO) {
   File(cacheDir, "export.vbo").also { file -> file.bufferedWriter().use { Vbo.export(session, it) } }
  }
  preparedVbo = prepared; exportVbo.launch("${SessionCatalog.exportBaseName(session)}.vbo")
  "VBO 已生成，请选择保存位置"
 }
 private fun toggleRecording() {
  if (Live.running || RecordingStateMachine.snapshot() == RecordingState.RECORDING) {
   startService(Intent(this, CaptureService::class.java).putExtra(CaptureService.EXTRA_ACTION, "toggle_pause"))
  } else if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
   beginRecording()
  } else {
   permissions.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
  }
 }

 override fun onDestroy() {
  runCatching { unregisterReceiver(usbPermissionReceiver) }
  super.onDestroy()
 }

 private fun selectGnssSource(source: GnssSource) {
  val previous = Live.gnssSource
  GnssSourceSettings.save(this, source)
  if (source == GnssSource.PHONE || (source != previous && previous != GnssSource.PHONE)) {
   startService(CaptureService.releaseIntent(this, CaptureService.CLIENT_EXTERNAL_GNSS))
  }
  if (source == GnssSource.PHONE) {
   Live.gnssStatus = ""
  } else {
   startExternalGnss()
  }
 }

 private fun startExternalGnss() {
  val source = Live.gnssSource
  if (source == GnssSource.PHONE) return
  if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
   pendingExternalGnss = true
   Live.gnssStatus = "外接定位后台运行需要定位权限"
   permissions.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
   return
  }
  if (source == GnssSource.A576_UART) {
   startForegroundService(CaptureService.acquireIntent(this, CaptureService.CLIENT_EXTERNAL_GNSS))
   return
  }
  val usb = getSystemService(UsbManager::class.java)
  val device = GnssSourceSettings.findUsbGnss(usb)
  if (device == null) {
   Live.gnssStatus = "未检测到外接 GNSS"
   startForegroundService(CaptureService.acquireIntent(this, CaptureService.CLIENT_EXTERNAL_GNSS))
   return
  }
  if (!usb.hasPermission(device)) {
   Live.gnssStatus = "正在申请 USB 权限…"
   try {
    usb.requestPermission(
     device,
     PendingIntent.getBroadcast(
      this,
      device.deviceId,
      Intent(usbPermissionAction).setPackage(packageName)
       .putExtra("requestedDeviceName", device.deviceName),
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
     ),
    )
   } catch (e: Exception) {
    Live.gnssStatus = "USB 权限申请失败：${e.message}"
   }
   return
  }
  startForegroundService(CaptureService.acquireIntent(this, CaptureService.CLIENT_EXTERNAL_GNSS))
 }

 @OptIn(ExperimentalMaterial3Api::class)
 override fun onCreate(savedInstanceState: Bundle?) {
  super.onCreate(savedInstanceState); enableEdgeToEdge()
  Live.gnssSource = GnssSourceSettings.load(this)
  val filter = IntentFilter(usbPermissionAction)
  if (Build.VERSION.SDK_INT >= 33) registerReceiver(usbPermissionReceiver, filter, RECEIVER_NOT_EXPORTED)
  else registerReceiver(usbPermissionReceiver, filter)
  RemoteBridge.start(this)
  setContent {
   CmtsTheme {
    Surface(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)
     .safeDrawingPadding().clipToBounds()) {
     if(filesVisible) {
      RecordsScreen(filesDir, busy, fileStatus, importedVbo, importedKml,
       onBack = { filesVisible = false }, onOpen = { openRecordingFile.launch(arrayOf("*/*", "application/vnd.google-earth.kml+xml", "application/xml", "text/xml", "application/octet-stream")) },
       onDelete = { session -> job {
        withContext(Dispatchers.IO) {
         require(session.canonicalFile.parentFile == File(filesDir, "sessions").canonicalFile && session != Live.activeSession) { "无法删除当前记录" }
         check(session.deleteRecursively()) { "记录删除失败，请刷新后重试" }
        }
        if (replay?.session == session) { playing = false; replay = null; replayIndex = 0 }
        if (csvSession == session) csvSession = null
        "已删除记录"
       } },
       onCsv = { csvSession = it; exportCsv.launch("${SessionCatalog.exportBaseName(it)}.csv") }, onReplay = { openReplay(it) }, onVbo = { prepareVbo(it) }, onKml = { prepareKml(it) },
       onRename = { session, name -> job { withContext(Dispatchers.IO) { SessionCatalog.rename(session, name) }; "已重命名" } },
       onCloseFile = { importedVbo = null; importedKml = null })
     } else {
      MainCaptureScreen(
       history = replay,
       replayIndex = replayIndex,
       replaySpeed = replaySpeed,
       playing = playing,
       onReplayIndex = { replayIndex = it },
       onReplaySpeed = { replaySpeed = it },
       onPlaying = { playing = it },
       onExitReplay = { playing = false; replay = null },
       onToggleRecording = { toggleRecording() },
       onStopRecording = { RecordingCommands.stop(this) },
       onOpenFiles = { filesVisible = true },
       onUsbDebug = { startActivity(Intent(this@MainActivity, UsbDebugActivity::class.java)) },
       onSelectGnssSource = { selectGnssSource(it) },
       filesDir = filesDir,
       onEnsurePerformanceCapture = {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) beginPerformanceCapture()
        else { pendingPerfCapture = true; permissions.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)) }
       },
       onReleasePerformanceCaptureIfIdle = { releasePerformanceCaptureIfIdle() },
       onAutoArmPerformance = { autoArmPerformance() },
      )
     }
    }
   }
  }
 }
}

@Composable
private fun PageDots(pagerState: PagerState, modifier: Modifier = Modifier, vertical: Boolean = false) {
 val scope = rememberCoroutineScope()
 val labels = listOf("仪表", "性能", "姿态", "曲线")
 val item: @Composable (Int, Modifier) -> Unit = { index, itemModifier ->
   val label = labels.getOrElse(index) { "页面 ${index + 1}" }
   val selected = pagerState.currentPage == index
   Surface(
    selected = selected,
    onClick = { scope.launch { pagerState.animateScrollToPage(index) } },
    shape = RoundedCornerShape(14.dp),
    color = if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
    contentColor = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
    modifier = itemModifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
     .semantics { contentDescription = "${label}页"; stateDescription = if (selected) "当前页" else "未选中" },
   ) {
    Box(Modifier.padding(horizontal = 12.dp), contentAlignment = Alignment.Center) {
     Text(label, style = MaterialTheme.typography.labelLarge, maxLines = 1)
    }
   }
 }
 if (vertical) Column(modifier.fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically), horizontalAlignment = Alignment.CenterHorizontally) {
  repeat(pagerState.pageCount) { index -> item(index, Modifier) }
 }
 else Row(modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
  repeat(pagerState.pageCount) { index -> item(index, Modifier.weight(1f)) }
 }
}

private enum class SidePanelAnchor { Hidden, Peek, Half, Full }

@Composable
private fun LandscapePeekChrome(title: String, onStart: () -> Unit, onStop: () -> Unit, pullHint: String, frame: ReplayFrame? = null, onSelectGnssSource: (GnssSource) -> Unit = {}) {
 Column(
  Modifier.fillMaxSize().padding(horizontal = 8.dp, vertical = 6.dp),
  verticalArrangement = Arrangement.spacedBy(8.dp)
 ) {
  Text(title, style = MaterialTheme.typography.labelLarge, maxLines = 1)
  RecordingButton(onClick = onStart, modifier = Modifier.fillMaxWidth(), compact = true)
  if (frame == null) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
   StopRecordingButton(onStop, Modifier.weight(1f))
   GnssSourceSwitch(onSelect = onSelectGnssSource, modifier = Modifier.weight(1f), compact = true)
  }
  // Same now-source as the expanded Dashboard: read the clock on every recomposition (driven by
  // Live.samples, ~10 Hz UI post) so fresh samples are never older-than-now rejected. The 1 s
  // heartbeat only ages out stale readings when no new samples arrive.
  var heartbeat by remember { mutableIntStateOf(0) }
  LaunchedEffect(Unit) { while(true) { delay(1000); heartbeat++ } }
  val samples = frame?.samples ?: Live.samples
  val now = frame?.nanos ?: heartbeat.let { SystemClock.elapsedRealtimeNanos() }
  val gps = samples["phone.gps"]
  val sat = samples["phone.satellites"]
  val live = frame != null || Live.running || Live.serviceAlive
  val lastGood = remember { mutableStateMapOf<String, String>() }
  fun display(key: String, sample: Sample?, index: Int, scale: Double = 1.0, digits: Int = 1): String {
   val raw = dashboardValue(if (isFresh(sample, now, live)) sample?.values?.getOrNull(index) else null, scale, digits)
   if (key != "prs") return raw
   if (raw != "—") lastGood[key] = raw
   return lastGood[key] ?: raw
  }
  Column(Modifier.fillMaxWidth().weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
   PeekGauge("速度", display("spd", gps,3,3.6), "km/h", Modifier.fillMaxWidth().weight(1f))
   PeekGauge("高度", display("alt", gps,2), "m", Modifier.fillMaxWidth().weight(1f))
   PeekGauge("气压", display("prs", samples["phone.pressure"],0), "mbar", Modifier.fillMaxWidth().weight(1f))
   PeekGauge("可见/定位", "${display("sv", sat,0,digits=0)}/${display("su", sat,1,digits=0)}", "颗", Modifier.fillMaxWidth().weight(1f))
  }
  Text(pullHint, color = Color(0xFFD4AF37), style = MaterialTheme.typography.labelSmall, maxLines = 1)
  Text(if(frame != null) "历史回放" else Live.status, style = MaterialTheme.typography.labelSmall, maxLines = 1)
 }
}


@Composable
private fun PeekGauge(title: String, value: String, unit: String, modifier: Modifier) {
 Card(modifier, shape = MaterialTheme.shapes.medium, colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
  @Composable fun Number(numberModifier: Modifier) {
   BoxWithConstraints(numberModifier, contentAlignment = Alignment.CenterEnd) {
    val measurer = androidx.compose.ui.text.rememberTextMeasurer()
    val style = MaterialTheme.typography.titleLarge.copy(fontFeatureSettings = "tnum", fontWeight = FontWeight.SemiBold, lineHeight = androidx.compose.ui.unit.TextUnit.Unspecified)
    val template = when (title) {
     "速度" -> "-188.8"
     "高度" -> "-8888.8"
     "气压" -> "1888.8"
     "可见/定位" -> "88/88"
     else -> value
    }
    val numberSize = remember(template, value, constraints, style, measurer) {
     var size = 28
     while (size > 1) {
      val sample = measurer.measure(template, style.copy(fontSize = size.sp), softWrap = false).size
      val actual = measurer.measure(value, style.copy(fontSize = size.sp), softWrap = false).size
      if (maxOf(sample.width, actual.width) <= constraints.maxWidth && maxOf(sample.height, actual.height) <= constraints.maxHeight) break
      size--
     }
     size.sp
    }
    Text(value, style = style.copy(fontSize = numberSize), maxLines = 1, textAlign = TextAlign.End, softWrap = false)
   }
  }
  BoxWithConstraints(Modifier.fillMaxSize().padding(horizontal = 8.dp, vertical = 5.dp)) {
   if (maxWidth >= 120.dp) {
    Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
     Column(Modifier.fillMaxHeight(), verticalArrangement = Arrangement.SpaceBetween) {
      Text(title, style = MaterialTheme.typography.labelSmall, maxLines = 1)
      Text(unit, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
     }
     Number(Modifier.weight(1f).fillMaxHeight())
    }
   } else {
    Column(Modifier.fillMaxSize()) {
     Text(title, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
     Number(Modifier.fillMaxWidth().weight(1f))
     Text(unit, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
    }
   }
  }
 }
}

@Composable
private fun RecordingButton(onClick: () -> Unit, modifier: Modifier = Modifier, compact: Boolean = false, prominent: Boolean = false) {
 Button(
  onClick = onClick,
  modifier = modifier.heightIn(min = if (prominent) 80.dp else if (compact) 52.dp else 48.dp),
  shape = MaterialTheme.shapes.medium,
  colors = if (Live.running && !Live.recordingPaused) ButtonDefaults.buttonColors(
   containerColor = Color(0xFF2E7D32), contentColor = Color.White,
  ) else ButtonDefaults.buttonColors(),
  contentPadding = PaddingValues(horizontal = 8.dp),
 ) {
  Text(if (Live.running) { if (Live.recordingPaused) "继续记录" else "暂停记录" } else "开始记录", maxLines = 1,
   style = if (prominent) MaterialTheme.typography.titleMedium else MaterialTheme.typography.titleLarge)

 }
}

@Composable
private fun StopRecordingButton(onClick: () -> Unit, modifier: Modifier = Modifier, prominent: Boolean = false) {
 val enabled = Live.running
 val stop by rememberUpdatedState(onClick)
 var progress by remember { mutableFloatStateOf(0f) }
 Surface(
  modifier = modifier.height(if (prominent) 80.dp else 52.dp)
   .semantics { contentDescription = "长按2秒停止记录"; stateDescription = if (enabled) "按住直到圆圈填满，松开取消" else "未录制" }
   .pointerInput(enabled) {
    if (enabled) detectTapGestures(onPress = {
     coroutineScope {
      val timer = launch {
       try {
        val start = SystemClock.elapsedRealtime()
        while (true) {
         progress = ((SystemClock.elapsedRealtime() - start) / 2000f).coerceIn(0f, 1f)
         if (progress >= 1f) { stop(); break }
         delay(16)
        }
       } finally { progress = 0f }
      }
      try { tryAwaitRelease() } finally { timer.cancelAndJoin() }
     }
    })
   },
  shape = MaterialTheme.shapes.medium,
  color = if (enabled) Color(0xFFC62828) else Color(0xFF742727),
  contentColor = if (enabled) Color.White else Color(0xFFDCBABA),
 ) {
  Box(contentAlignment = Alignment.Center) {
   if (progress > 0f) Canvas(Modifier.matchParentSize()) {
    // Circumscribed circle lets the rotating sector reach every corner of the button.
    val radius = kotlin.math.hypot(size.width, size.height) / 2f
    drawArc(
     Color.White.copy(alpha = 0.35f), -90f, 360f * progress, useCenter = true,
     topLeft = Offset(size.width / 2f - radius, size.height / 2f - radius),
     size = androidx.compose.ui.geometry.Size(radius * 2f, radius * 2f),
    )
   }
   Column(horizontalAlignment = Alignment.CenterHorizontally) {
    Text("停止", style = MaterialTheme.typography.titleMedium, maxLines = 1)
    Text("长按2秒", style = MaterialTheme.typography.labelSmall, maxLines = 1)
   }
  }
 }
}

/** Natural-portrait phone: ROTATION_90 puts the old bottom edge on the right; ROTATION_270 on the left. */
internal fun panelOnEndForRotation(rotation: Int): Boolean = when (rotation) {
 Surface.ROTATION_90 -> true
 Surface.ROTATION_270 -> false
 Surface.ROTATION_180 -> true
 else -> true
}
@Composable
internal fun currentDisplayRotation(): Int {
 val configuration = LocalConfiguration.current
 val context = LocalContext.current
 return remember(configuration) {
  if (android.os.Build.VERSION.SDK_INT >= 30) context.display?.rotation ?: Surface.ROTATION_0
  else @Suppress("DEPRECATION") (context.getSystemService(WindowManager::class.java)).defaultDisplay.rotation
 }
}
@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
private fun MainCaptureScreen(
 history: ReplayData?,
 replayIndex: Int,
 replaySpeed: Double,
 playing: Boolean,
 onReplayIndex: (Int) -> Unit,
 onReplaySpeed: (Double) -> Unit,
 onPlaying: (Boolean) -> Unit,
 onExitReplay: () -> Unit,
 onToggleRecording: () -> Unit,
 onStopRecording: () -> Unit,
 onOpenFiles: () -> Unit,
 onUsbDebug: () -> Unit,
 onSelectGnssSource: (GnssSource) -> Unit,
 filesDir: java.io.File,
 onEnsurePerformanceCapture: () -> Unit,
 onReleasePerformanceCaptureIfIdle: () -> Unit,
 onAutoArmPerformance: () -> Unit = {},
) {
 val frame = history?.frames?.getOrNull(replayIndex)
 // Continuous performance scoring is default-on: arm the selected segments once the live capture UI
 // is shown. Leaving the performance page / collapsing the sheet never cancels it; only 取消 does.
 val liveUi = history == null
 val stayArmed = PerformanceController.stayArmed
 LaunchedEffect(liveUi, stayArmed) { if (liveUi && stayArmed) onAutoArmPerformance() }
 LaunchedEffect(playing, history, replaySpeed) {
  val wallStart = SystemClock.elapsedRealtimeNanos()
  val dataStart = frame?.nanos ?: 0L
  var index = replayIndex
  while(playing && history != null && index < history.frames.lastIndex) {
   delay(33)
   val target = dataStart + ((SystemClock.elapsedRealtimeNanos() - wallStart) * replaySpeed).toLong()
   var next = index
   while(next < history.frames.lastIndex && history.frames[next+1].nanos <= target) next++
   if (next != index) { index = next; onReplayIndex(next) }
  }
  onPlaying(false)
 }
 val replayTrackCount = history?.track?.let { trackUpperBound(it, frame?.nanos ?: 0) } ?: 0
 val replayTrack = remember(history, replayTrackCount) { history?.track?.let { TrackPrefix(it, replayTrackCount) } }
 var now by remember { mutableLongStateOf(SystemClock.elapsedRealtimeNanos()) }
 LaunchedEffect(Live.running) { while(Live.running) { now = SystemClock.elapsedRealtimeNanos(); delay(1000) } }
 val configuration = LocalConfiguration.current
 val landscape = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
 val rotation = currentDisplayRotation()
 val panelOnEnd = panelOnEndForRotation(rotation)
 val controlsOnStart = landscape && panelOnEnd
 // Survives rotation via Activity configChanges + rememberSaveable.
 var panelAnchor by rememberSaveable { mutableStateOf(SidePanelAnchor.Peek) }
 val sheet = key(landscape) {
  val initial = when (panelAnchor) {
   SidePanelAnchor.Hidden -> SheetValue.Hidden
   SidePanelAnchor.Peek -> SheetValue.PartiallyExpanded
   SidePanelAnchor.Half, SidePanelAnchor.Full -> SheetValue.Expanded
  }
  rememberBottomSheetScaffoldState(bottomSheetState = rememberStandardBottomSheetState(initialValue = initial, skipHiddenState = false))
 }
 val scope = rememberCoroutineScope()
 val panelPager = rememberPagerState(pageCount = { if (history == null) 3 else 4 })
 if (!landscape) {
  val current = sheet.bottomSheetState.currentValue
  SideEffect {
   panelAnchor = when (current) {
    SheetValue.Hidden -> SidePanelAnchor.Hidden
    SheetValue.PartiallyExpanded -> SidePanelAnchor.Peek
    SheetValue.Expanded -> SidePanelAnchor.Full
   }
  }
 }
 val title = when {
  history != null -> "历史回放 · ${elapsedLabel(history.frames.first().nanos, frame!!.nanos)}"
  Live.running -> "记录中 · ${elapsedLabel(Live.startedNanos, now)}"
  else -> "准备记录"
 }
 val portraitPeekHeight = if (history == null) 304.dp else 336.dp
 @Composable
 fun PortraitPanelBody(fullscreenAction: () -> Unit, expandLabel: String, onToggleExpand: () -> Unit, sheetExpanded: Boolean) {
  // The pager remains available in both peek and expanded states; only its content changes.


  val dashScroll = rememberScrollState()
  @Composable
  fun SummaryGauges(includeMotion: Boolean = true) {
   // Same now-source as the expanded Dashboard (live clock per recomposition, 1 s heartbeat).
   var summaryHeartbeat by remember { mutableIntStateOf(0) }
   LaunchedEffect(Unit) { while(true) { delay(1000); summaryHeartbeat++ } }
   val summarySamples = frame?.samples ?: Live.samples
   val summaryNow = frame?.nanos ?: summaryHeartbeat.let { SystemClock.elapsedRealtimeNanos() }
   val live = frame != null || Live.running || Live.serviceAlive
   // Never retain GNSS numbers after the source has been invalidated.
   val lastGood = remember { mutableStateMapOf<String, String>() }
   fun summary(key: String, source: String, index: Int, scale: Double = 1.0, digits: Int = 1): String {
    val sample = summarySamples[source]
    val fresh = isFresh(sample, summaryNow, live)
    val raw = dashboardValue(if (fresh) sample?.values?.getOrNull(index) else null, scale, digits)
    if (key != "prs") return raw
    if (raw != "—") lastGood[key] = raw
    return lastGood[key] ?: raw
   }
   Row(Modifier.fillMaxWidth().height(76.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    if (includeMotion) {
     PeekGauge("速度", summary("spd", "phone.gps",3,3.6), "km/h", Modifier.weight(1f).fillMaxHeight())
     PeekGauge("高度", summary("alt", "phone.gps",2), "m", Modifier.weight(1f).fillMaxHeight())
    }
    PeekGauge("气压", summary("prs", "phone.pressure",0), "mbar", Modifier.weight(1f).fillMaxHeight())
    PeekGauge("可见/定位", "${summary("sv", "phone.satellites",0,digits=0)}/${summary("su", "phone.satellites",1,digits=0)}", "颗", Modifier.weight(1f).fillMaxHeight())
   }
  }

  @Composable
  fun PeekOrDashChrome(includeFullDash: Boolean) {
   if (includeFullDash || history != null) Text(title, style = MaterialTheme.typography.titleMedium)
   if(history != null) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
     TextButton(onClick = { if(replayIndex == history.frames.lastIndex) onReplayIndex(0); onPlaying(!playing) }) { Text(if(playing) "暂停" else "播放") }
     var speedMenu by remember { mutableStateOf(false) }
     Box {
      TextButton(onClick = { speedMenu = true }) { Text("${replaySpeed}× ▾") }
      DropdownMenu(expanded = speedMenu, onDismissRequest = { speedMenu = false }) {
       listOf(0.5,1.0,2.0,4.0,8.0).forEach { speed ->
        DropdownMenuItem(text = { Text("${speed}×") }, onClick = { onReplaySpeed(speed); speedMenu = false })
       }
      }
     }
     Spacer(Modifier.weight(1f))
     TextButton(onClick = onExitReplay) { Text("退出回放") }
    }
    ReplaySeekBar(history, replayIndex, { onPlaying(false) }, onReplayIndex)
   }
   if (history == null) {
    if (!includeFullDash) {
     Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
      RecordingButton(onClick = onToggleRecording, modifier = Modifier.weight(1f), compact = true, prominent = true)
      Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
       StopRecordingButton(onStopRecording, Modifier.weight(1f), prominent = true)
       GnssSourceSwitch(onSelect = onSelectGnssSource, modifier = Modifier.weight(1f), compact = true, prominent = true)
      }
     }
    } else {
     RecordingButton(onClick = onToggleRecording, modifier = Modifier.fillMaxWidth())
     Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      StopRecordingButton(onStopRecording, Modifier.weight(1f))
      GnssSourceSwitch(onSelect = onSelectGnssSource, modifier = Modifier.weight(1f), compact = true)
     }
    }
   }
   if (!includeFullDash) SummaryGauges()
   if (includeFullDash) {
    Text(if(history != null) "历史文件 · 非实时数据" else Live.status, style = MaterialTheme.typography.bodySmall)
    RemoteEndpointRow()
    Dashboard(frame, landscape = false)
    TextButton(onClick = onUsbDebug) { Text("USB 设备调试") }
    Text("版本 ${cmtsVersionLabel(LocalContext.current)}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    val context = LocalContext.current
    val power = context.getSystemService(android.os.PowerManager::class.java)
    if(power.isPowerSaveMode) {
     Text("省电模式已开启：三星手机可能在锁屏时暂停采样。长时间录制前请关闭省电模式。", color = MaterialTheme.colorScheme.error)
     TextButton(onClick = { context.startActivity(Intent(android.provider.Settings.ACTION_BATTERY_SAVER_SETTINGS)) }) { Text("打开省电设置") }
    }
    Spacer(Modifier.height(24.dp))
   }
  }

  Box(Modifier.fillMaxSize()) {
  Column(
   Modifier.fillMaxWidth()
    .then(if (sheetExpanded) Modifier.fillMaxHeight() else Modifier.height(portraitPeekHeight))
    .padding(horizontal = 16.dp),
   verticalArrangement = Arrangement.spacedBy(4.dp)
  ) {
   Box(Modifier.fillMaxWidth().height(12.dp), contentAlignment = Alignment.Center) {
    Box(Modifier.width(32.dp).height(4.dp).background(MaterialTheme.colorScheme.outlineVariant, CircleShape))
   }
   Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
    Column(Modifier.weight(1f)) {
     Text(listOf("实时仪表", "性能测试", "车辆姿态", "回放曲线")[panelPager.currentPage],
      color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleMedium)
     if (!sheetExpanded && history == null) Text(title, style = MaterialTheme.typography.labelSmall,
      color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
    }
    if (!sheetExpanded && history == null && panelPager.currentPage == 2) AttitudeZeroAction()
    TextButton(onClick = onToggleExpand) { Text(if (sheetExpanded) "收起 ↓" else "展开 ↑") }
    TextButton(onClick = fullscreenAction) { Text("全屏地图 ↓") }
   }
   val systemConfig = androidx.compose.ui.platform.LocalViewConfiguration.current
   val pagerConfig = remember(systemConfig) {
    object : androidx.compose.ui.platform.ViewConfiguration by systemConfig {
     override val touchSlop = systemConfig.touchSlop * 0.75f
    }
   }
   val pageArea = Modifier.weight(1f)
   CompositionLocalProvider(androidx.compose.ui.platform.LocalViewConfiguration provides pagerConfig) {
    HorizontalPager(panelPager, Modifier.fillMaxWidth().then(pageArea), key = { it }) { page ->
     CompositionLocalProvider(androidx.compose.ui.platform.LocalViewConfiguration provides systemConfig) {
     if (!sheetExpanded) when (page) {
      0 -> Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) { PeekOrDashChrome(false) }
      1 -> com.cmts.mobile.performance.CompactPerformanceResults(filesDir)
      2 -> CompactAttitude(frame, horizontal = true, history = history)
      3 -> history?.let { ReplayCurves(it, replayIndex) { index -> onPlaying(false); onReplayIndex(index) } }
     } else when (page) {
      0 -> Column(Modifier.fillMaxSize().verticalScroll(dashScroll), verticalArrangement = Arrangement.spacedBy(4.dp)) {
       PeekOrDashChrome(includeFullDash = true)
      }
      2 -> AttitudePane(frame, history = history)
      3 -> history?.let { ReplayCurves(it, replayIndex) { index -> onPlaying(false); onReplayIndex(index) } }
      else -> PerformancePane(
       filesDir = filesDir,
       onEnsureCapture = onEnsurePerformanceCapture,
       onReleaseCaptureIfIdle = onReleasePerformanceCaptureIfIdle,
       modifier = Modifier.fillMaxSize(),
       embedded = true,
      )
     }
    }
    }
   }
   PageDots(panelPager)
  }
  }
 }

 @Composable
 fun LandscapePanelBody(onCollapse: () -> Unit, isFull: Boolean = false) {
  val context = LocalContext.current
  val power = context.getSystemService(android.os.PowerManager::class.java)
  var speedMenu by remember { mutableStateOf(false) }
  Row(Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 8.dp)) {
   PageDots(panelPager, vertical = true)
   Column(
   Modifier.weight(1f).fillMaxHeight(),
   verticalArrangement = Arrangement.spacedBy(4.dp)
  ) {
   BoxWithConstraints(Modifier.fillMaxWidth()) {
    val inlineReplay = maxWidth >= 480.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)
    @Composable fun PlaybackActions() {
     if (history == null) return
     TextButton(onClick = { if (replayIndex == history.frames.lastIndex) onReplayIndex(0); onPlaying(!playing) }) { Text(if (playing) "暂停" else "播放") }
     Box {
      TextButton(onClick = { speedMenu = true }) { Text("${replaySpeed}× ▾") }
      DropdownMenu(expanded = speedMenu, onDismissRequest = { speedMenu = false }) {
       listOf(0.5, 1.0, 2.0, 4.0, 8.0).forEach { speed ->
        DropdownMenuItem(text = { Text("${speed}×") }, onClick = { onReplaySpeed(speed); speedMenu = false })
       }
      }
     }

     TextButton(onClick = onExitReplay) { Text("退出回放") }
    }
    Column {
     Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
      Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f), maxLines = 1)
      if (history == null && panelPager.currentPage == 2) AttitudeZeroAction()
      if (history == null) TextButton(onClick = onToggleRecording) { Text(if(Live.running) { if (Live.recordingPaused) "继续记录" else "暂停记录" } else "开始记录", style = MaterialTheme.typography.titleLarge) }
      if (inlineReplay) PlaybackActions()
      TextButton(onClick = onUsbDebug) { Text("USB") }
      Text("v${cmtsVersionLabel(LocalContext.current)}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
      TextButton(onClick = onCollapse) { Text(if (panelOnEnd) "收起 →" else "收起 ←") }
     }
     if (history != null && !inlineReplay) Row { PlaybackActions() }
    }
   }
   if (history != null) {
    ReplaySeekBar(history, replayIndex, { onPlaying(false) }, onReplayIndex)
   }

   // Vertical page switch; Dashboard keeps its own horizontalScroll; Performance scrolls vertically
   // via nested scroll (child consumes first). Side-panel drag stays on the edge handle only.
   VerticalPager(
    state = panelPager,
    modifier = Modifier.fillMaxSize(),
    beyondViewportPageCount = 0,
    key = { it },
   ) { page ->
    when (page) {
     0 -> Box(Modifier.fillMaxSize()) {
      Dashboard(frame, landscape = true, landscapeSource = if (history == null) {
       { GnssSourceSwitch(onSelect = onSelectGnssSource, compact = true) }
      } else null)
     }
     2 -> AttitudePane(frame, landscape = true, history = history)
      3 -> history?.let { ReplayCurves(it, replayIndex) { index -> onPlaying(false); onReplayIndex(index) } }
      else -> PerformancePane(
      filesDir = filesDir,
      onEnsureCapture = onEnsurePerformanceCapture,
      onReleaseCaptureIfIdle = onReleasePerformanceCaptureIfIdle,
      modifier = Modifier.fillMaxSize(),
      landscape = true,
      embedded = true,
     )
    }
   }
   }
  }
 }

 Box(Modifier.fillMaxSize()) {
  if (!landscape) {
   BottomSheetScaffold(
    modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface), scaffoldState = sheet,
    sheetDragHandle = null,
    sheetSwipeEnabled = true,
    containerColor = Color.Transparent,
    sheetShape = if (sheet.bottomSheetState.currentValue == SheetValue.Expanded) androidx.compose.ui.graphics.RectangleShape
     else RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
    sheetPeekHeight = portraitPeekHeight,
    sheetContainerColor = MaterialTheme.colorScheme.surface, sheetContentColor = MaterialTheme.colorScheme.onSurface,
    sheetContent = {
     PortraitPanelBody(
      fullscreenAction = { scope.launch { sheet.bottomSheetState.hide() } },
      expandLabel = if(sheet.bottomSheetState.currentValue == SheetValue.Expanded) "下拉返回地图 ↓" else "上拉全屏后可切换性能测试 ↑",
      onToggleExpand = {
       scope.launch {
        if(sheet.bottomSheetState.currentValue == SheetValue.Expanded) sheet.bottomSheetState.partialExpand() else sheet.bottomSheetState.expand()
       }
      },
      sheetExpanded = sheet.bottomSheetState.currentValue == SheetValue.Expanded,
     )
    }
   ) {
    // Keep map out of status bar (matches landscape safeDrawingPadding). Expanded sheet
    // stops under status insets; without this strip the map peeks as a top seam.
    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
     TrackMap(Modifier.layout { measurable, bounds ->
      val visibleHeight = runCatching { sheet.bottomSheetState.requireOffset().toInt() }
       .getOrDefault(bounds.maxHeight).coerceIn(1, bounds.maxHeight.coerceAtLeast(1))
      val map = measurable.measure(androidx.compose.ui.unit.Constraints.fixed(bounds.maxWidth, visibleHeight))
      layout(bounds.maxWidth, bounds.maxHeight) { map.placeRelative(0, 0) }
     }, replayTrack, controlsOnStart = false, hasReplayFix = frame?.samples?.containsKey("phone.gps") == true)
    }
   }
   if(sheet.bottomSheetState.currentValue != SheetValue.Expanded) {
    MapControl(onClick = onOpenFiles, modifier = Modifier.align(Alignment.TopEnd).safeDrawingPadding().padding(8.dp)) { Text("记录与文件") }
   }
   if(sheet.bottomSheetState.currentValue == SheetValue.Hidden) {
    Button(onClick = { scope.launch { sheet.bottomSheetState.partialExpand() } }, modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(12.dp)) {
     Text(if(Live.running) "记录中 · 打开仪表盘 ↑" else "开始记录 / 仪表盘 ↑")
    }
   }
  } else {
   // Safe area: map + panel both stay out of status/nav bars (no map under system UI).
   Box(Modifier.fillMaxSize().safeDrawingPadding()) {

    val density = LocalDensity.current
    val panelOnEndNow = panelOnEnd
    BoxWithConstraints(Modifier.fillMaxSize()) {
     val maxW = constraints.maxWidth.toFloat().coerceAtLeast(1f)
     // Keep peek < half < full on all densities (never coerceIn with min>max).
     val peekPx = minOf(with(density) { 212.dp.toPx() }, maxW * 0.32f).coerceAtLeast(minOf(56f, maxW))
     val halfPx = minOf(maxW * 0.72f, maxW).coerceAtLeast(minOf(peekPx + 1f, maxW))
     val fullPx = maxW
     val anchors = remember(maxW, peekPx, halfPx, fullPx) {
      DraggableAnchors {
       SidePanelAnchor.Hidden at 0f
       SidePanelAnchor.Peek at peekPx
       SidePanelAnchor.Half at halfPx
       SidePanelAnchor.Full at fullPx
      }
     }
     val dragState = remember {
      AnchoredDraggableState(
       initialValue = panelAnchor,
       positionalThreshold = { distance -> distance * 0.4f },
       velocityThreshold = { with(density) { 80.dp.toPx() } },
       snapAnimationSpec = tween(220),
       decayAnimationSpec = exponentialDecay(),
      )
     }
     // Must update anchors during composition/SideEffect — not only LaunchedEffect —
     // and never call requireOffset() during composition (crashes before layout).
     SideEffect { dragState.updateAnchors(anchors) }
     val settledAnchor = dragState.settledValue
     SideEffect { panelAnchor = settledAnchor }
     val atPeek = dragState.currentValue == SidePanelAnchor.Peek
     val hidden = dragState.settledValue == SidePanelAnchor.Hidden
     val panelAlign = if (panelOnEndNow) Alignment.CenterEnd else Alignment.CenterStart
     fun panelWidth(): Int {
      val fallback = when (dragState.currentValue) {
       SidePanelAnchor.Hidden -> 0f
       SidePanelAnchor.Peek -> peekPx
       SidePanelAnchor.Half -> halfPx
       SidePanelAnchor.Full -> fullPx
      }
      return runCatching { dragState.requireOffset() }.getOrDefault(fallback).toInt().coerceIn(0, maxW.toInt())
     }
     TrackMap(Modifier.layout { measurable, bounds ->
      val covered = panelWidth()
      val width = (bounds.maxWidth - covered).coerceAtLeast(1)
      val map = measurable.measure(androidx.compose.ui.unit.Constraints.fixed(width, bounds.maxHeight))
      layout(bounds.maxWidth, bounds.maxHeight) { map.placeRelative(if (panelOnEndNow) 0 else covered, 0) }
     }, replayTrack, controlsOnStart = controlsOnStart, hasReplayFix = frame?.samples?.containsKey("phone.gps") == true)
     Surface(
      color = MaterialTheme.colorScheme.surface,
      contentColor = MaterialTheme.colorScheme.onSurface,
      modifier = Modifier
       .align(panelAlign)
       .fillMaxHeight()
       .layout { measurable, constraints ->
        val w = panelWidth()
        val placeable = measurable.measure(
         constraints.copy(minWidth = w, maxWidth = w, minHeight = constraints.maxHeight, maxHeight = constraints.maxHeight)
        )
        layout(w, placeable.height) { placeable.placeRelative(0, 0) }
       }
     ) {
      if(!hidden) Row(Modifier.fillMaxSize()) {
       // Map-facing drag handle — primary way to peek / half / full
       if (panelOnEndNow) {
        Box(
         Modifier
          .fillMaxHeight()
          .width(22.dp)
          .background(MaterialTheme.colorScheme.surfaceContainerHigh)
          .semantics { contentDescription = "拖动展开或收起仪表面板" }
          .anchoredDraggable(dragState, reverseDirection = true, orientation = Orientation.Horizontal),
         contentAlignment = Alignment.Center
        ) {
         Text("‖", color = Color(0xFFD4AF37), style = MaterialTheme.typography.titleMedium)
        }
       }
       Box(Modifier.weight(1f).fillMaxHeight()) {
        if (atPeek) {
         VerticalPager(panelPager, Modifier.fillMaxSize()) { page ->
          when (page) {
           1 -> com.cmts.mobile.performance.CompactPerformanceResults(filesDir)
           2 -> CompactAttitude(frame)
           3 -> history?.let { ReplayCurves(it, replayIndex) { index -> onPlaying(false); onReplayIndex(index) } }
           else -> LandscapePeekChrome(
          title = title, frame = frame,
          onStart = onToggleRecording,
          onStop = onStopRecording,
          pullHint = if (panelOnEndNow) "上下翻页 · 侧拉展开 ←" else "上下翻页 · 侧拉展开 →",
          onSelectGnssSource = onSelectGnssSource,
         )
          }
         }
        } else {
         LandscapePanelBody(
          onCollapse = { scope.launch { dragState.animateTo(SidePanelAnchor.Peek) } },
          isFull = dragState.currentValue == SidePanelAnchor.Full,
         )
        }
       }
       if (!panelOnEndNow) {
        Box(
         Modifier
          .fillMaxHeight()
          .width(22.dp)
          .background(MaterialTheme.colorScheme.surfaceContainerHigh)
          .semantics { contentDescription = "拖动展开或收起仪表面板" }
          .anchoredDraggable(dragState, reverseDirection = false, orientation = Orientation.Horizontal),
         contentAlignment = Alignment.Center
        ) {
         Text("‖", color = Color(0xFFD4AF37), style = MaterialTheme.typography.titleMedium)
        }
       }
      }
     }
     if(hidden) {
      Box(Modifier.align(panelAlign).width(28.dp).height(80.dp)
       .background(MaterialTheme.colorScheme.surfaceContainerHigh)
       .anchoredDraggable(dragState, reverseDirection = panelOnEndNow, orientation = Orientation.Horizontal), contentAlignment = Alignment.Center) {
       Text(if(panelOnEndNow) "‹" else "›", color = Color(0xFFD4AF37))
      }
     }
     val filesAlign = if (controlsOnStart) Alignment.TopStart else Alignment.TopEnd
     if (dragState.currentValue != SidePanelAnchor.Full) {
      MapControl(
       onClick = onOpenFiles,
       modifier = Modifier.align(filesAlign).padding(8.dp)
      ) { Text("记录与文件") }
     }
    }
   }
  }
 }
}




















@Composable
private fun RemoteEndpointRow() {
 val context = LocalContext.current
 val store = remember { RemoteIdentityStore(context) }
 var showDetails by remember { mutableStateOf(false) }
 var running by remember { mutableStateOf(RemoteBridge.isRunning()) }
 var clients by remember { mutableStateOf(0) }
 var subscribers by remember { mutableStateOf(0) }
 var discovery by remember { mutableStateOf("") }
 var addresses by remember { mutableStateOf(emptyList<LocalIpv4.Candidate>()) }
 LaunchedEffect(Unit) {
  while (true) {
   running = RemoteBridge.isRunning()
   clients = RemoteBridge.connectedClients()
   subscribers = RemoteBridge.subscribers()
   discovery = RemoteBridge.discoveryStatus()
   kotlinx.coroutines.delay(1000)
  }
 }
 LaunchedEffect(showDetails) {
  if (showDetails) while (true) {
   addresses = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { LocalIpv4.enumerateCandidates() }
   kotlinx.coroutines.delay(1000)
  }
 }
 fun copyConnectionString() {
  val ip = LocalIpv4.resolvePreferred()
  if (ip == null) {
   Toast.makeText(context, "无可用局域网 IP，请先连 Wi-Fi", Toast.LENGTH_SHORT).show()
   return
  }
  val uri = "cmts://$ip:${RemoteIdentityStore.DEFAULT_PORT}${RemoteIdentityStore.WS_PATH}"
  val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
  cm.setPrimaryClip(ClipData.newPlainText("cmts-pairing-uri", uri))
  Toast.makeText(context, "已复制连接串", Toast.LENGTH_SHORT).show()
 }
 Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
  val connectionStatus = when {
   !running -> "通信已关闭"
   subscribers > 0 -> "已连接 · 已订阅数据"
   clients > 0 -> "已连接"
   else -> "未连接"
  }
  Text("电脑连接：$connectionStatus", modifier = Modifier.weight(1f), style = MaterialTheme.typography.labelSmall)
  TextButton(onClick = { showDetails = true }) { Text("连接详情") }
 }
 if (showDetails) AlertDialog(
  onDismissRequest = { showDetails = false },
  title = { Text("连接详情") },
  text = {
   Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
    Text("${store.deviceModel} · Windows 可自动发现，无需配对")
    Text("设备发现：$discovery · 已授权客户端 $clients · 订阅 $subscribers", style = MaterialTheme.typography.labelSmall)
    addresses.forEach { Text("${it.iface}: ${it.host}:${RemoteIdentityStore.DEFAULT_PORT}", style = MaterialTheme.typography.labelSmall) }
    if (addresses.isEmpty()) Text("暂无可用网络地址")
    com.cmts.mobile.remote.ConnectionQrButton(store)
    TextButton(onClick = { copyConnectionString() }) { Text("复制连接串") }
    TextButton(onClick = {
     store.remoteEnabled = !running
     if (running) RemoteBridge.stop() else RemoteBridge.start(context)
     running = RemoteBridge.isRunning()
    }) { Text(if (running) "停止通信服务" else "启动通信服务") }
   }
  },
  confirmButton = { TextButton(onClick = { showDetails = false }) { Text("关闭") } },
 )
}
@Composable
private fun ReplaySeekBar(history: ReplayData, index: Int, pause: () -> Unit, seek: (Int) -> Unit) {
 val end = history.frames.lastIndex
 var preview by remember(history.session) { mutableStateOf<Int?>(null) }
 val currentPause by rememberUpdatedState(pause)
 val currentSeek by rememberUpdatedState(seek)
 val shown = preview ?: index
 val fraction = shown.toFloat() / end.coerceAtLeast(1)
 Box(Modifier.fillMaxWidth().height(48.dp), contentAlignment = Alignment.Center) {
  Canvas(Modifier.fillMaxSize()
   .progressSemantics(fraction)
   .semantics {
    contentDescription = "回放进度"
    setProgress { value ->
     currentPause()
     currentSeek((value.coerceIn(0f, 1f) * end).roundToInt())
     true
    }
   }
   .pointerInput(history.session, end) {
    if (end <= 0) return@pointerInput
    val inset = 12.dp.toPx()
    fun target(x: Float) = (((x - inset) / (size.width - 2 * inset).coerceAtLeast(1f))
     .coerceIn(0f, 1f) * end).roundToInt()
    try {
     awaitEachGesture {
      val down = awaitFirstDown(pass = PointerEventPass.Initial)
      down.consume()
      currentPause()
      preview = target(down.position.x)
      do {
       val touch = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == down.id } ?: break
       val next = target(touch.position.x)
       touch.consume()
       preview = next
       if (!touch.pressed) { currentSeek(next); break }
      } while (true)
      preview = null
     }
    } finally { preview = null }
   }) {
   val inset = 12.dp.toPx()
   val y = size.height * 0.58f
   val start = Offset(inset, y)
   val finish = Offset((size.width - inset).coerceAtLeast(inset), y)
   val thumb = Offset(start.x + (finish.x - start.x) * fraction, y)
   val gold = Color(0xFFD4AF37)
   drawLine(Color(0xFF514959), start, finish, 5.dp.toPx())
   drawLine(gold, start, thumb, 5.dp.toPx())
   drawCircle(gold, 9.dp.toPx(), thumb)
  }
  if (preview != null) Text(elapsedLabel(history.frames.first().nanos, history.frames[shown].nanos),
   Modifier.align(Alignment.TopCenter), style = MaterialTheme.typography.labelSmall)
 }
}
