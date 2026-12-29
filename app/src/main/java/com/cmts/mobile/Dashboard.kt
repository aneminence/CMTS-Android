package com.cmts.mobile

import com.cmts.mobile.remote.RemoteBridge
import android.content.Context
import android.os.SystemClock
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import java.util.Locale

internal fun cmtsVersionLabel(context: Context): String {
 val name = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull()
 return name?.takeIf { it.isNotBlank() } ?: "—"
}

internal fun dashboardValue(value: Double?, scale: Double = 1.0, digits: Int = 1): String =
    value?.takeIf { it.isFinite() }?.let { String.format(Locale.US, "%.${digits}f", it * scale).let { text -> if (text == "-0.0") "0.0" else text } } ?: "—"

internal fun isFresh(sample: Sample?, now: Long, live: Boolean): Boolean =
    live && sample != null && now >= sample.nanos && now - sample.nanos <= 3_000_000_000L

/**
 * Vehicle accel / gyro / attitude exactly as the Dashboard shows them: gravity-removed linear accel
 * (rotation vector, attitude fallback), and — when [zero] is enabled — the install-zero transform.
 * Shared by live Dashboard, replay Dashboard/attitude panes and ReplayCurves.
 */
internal fun displayVehicleAxes(zero: MountZero, samples: Map<String, Sample>): MountZeroAxes {
 val accel = samples["vehicle.accel"]?.values
 val gyro = samples["vehicle.gyro"]?.values
 val attitude = samples["vehicle.attitude"]?.values
 val rotation = samples["phone.rotation_vector"]?.values
 val linear = vehicleLinearAccel(accel, rotation, attitude)
 val zeroed = if (zero.enabled) applyEnabledMountZero(zero, accel, gyro, attitude, rotation) else null
 return MountZeroAxes(accel = zeroed?.accel ?: linear, gyro = zeroed?.gyro ?: gyro, attitude = zeroed?.attitude ?: attitude)
}

@Composable
internal fun Dashboard(replay: ReplayFrame? = null, landscape: Boolean = false, landscapeSource: (@Composable () -> Unit)? = null,
                       portraitActions: @Composable () -> Unit = {}) {
 if (landscape) {
  DashboardLandscape(replay, landscapeSource)
 } else {
  DashboardPortrait(replay, portraitActions)
  Spacer(Modifier.height(12.dp))
  EstimatePanel(replay)
 }
}

@Composable
private fun EstimatePanel(replay: ReplayFrame?) {
 var show by rememberSaveable { mutableStateOf(false) }
 Card(Modifier.fillMaxWidth(), shape = GlassShape, border = GlassRim, colors = CardDefaults.cardColors(containerColor = MeterFill)) {
   Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
     Column(Modifier.weight(1f)) {
      Text("车辆姿态估算", style = MaterialTheme.typography.titleSmall)
      Text("实验对照 · 独立于系统姿态", style = MaterialTheme.typography.bodySmall,
       color = MaterialTheme.colorScheme.onSurfaceVariant)
     }
     Switch(checked = show, onCheckedChange = { show = it })
    }
    if (show) EstimateDetails(replay)
   }
  }
}

@Composable
private fun EstimateDetails(replay: ReplayFrame?) {
 var tick by remember { mutableIntStateOf(0) }
 LaunchedEffect(Unit) { while (true) { delay(1000); tick++ } }
 val samples = replay?.samples ?: Live.samples
 val s = samples["estimate.attitude"]
 val status = samples["estimate.status"]
 val fresh = isFresh(s, replay?.nanos ?: tick.let { SystemClock.elapsedRealtimeNanos() }, replay != null || Live.serviceAlive)
 Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
  Text("Roll ${dashboardValue(if (fresh) s?.values?.getOrNull(0) else null)}° / Pitch ${dashboardValue(if (fresh) s?.values?.getOrNull(1) else null)}°",
   style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"))
  Surface(color = MaterialTheme.colorScheme.secondaryContainer, shape = MaterialTheme.shapes.small) {
   Text(if (!fresh && s != null) "降级：姿态数据已过期" else status?.quality ?: "初始化：等待停车校准",
    Modifier.padding(horizontal = 12.dp, vertical = 8.dp), style = MaterialTheme.typography.bodySmall,
    color = MaterialTheme.colorScheme.onSecondaryContainer)
  }
  Text("加计年龄 ${dashboardValue(status?.values?.getOrNull(1))}s；GNSS年龄 ${dashboardValue(status?.values?.getOrNull(3))}s",
   style = MaterialTheme.typography.bodySmall)
  Text("加速度权重 ${dashboardValue(status?.values?.getOrNull(0), digits = 2)}；距可信校正 ${dashboardValue(status?.values?.getOrNull(2))}s",
   style = MaterialTheme.typography.bodySmall)
  Text("固定安装：屏幕朝上、顶部朝车头。Yaw无长期绝对参考。保留原系统姿态；原归零不改变本估算。",
   style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
  if (replay == null) OutlinedButton(enabled = Live.serviceAlive, onClick = { Live.attitudeCalibrationRequest++ }, modifier = Modifier.fillMaxWidth()) {
   Text("确认已停车：校准陀螺零偏与初始化")
  }
 }
}

@Composable
private fun DashboardPortrait(replay: ReplayFrame?, actions: @Composable () -> Unit) {
 val d = rememberDashboardModel(replay)
 Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
  SpeedModule(d, Modifier.fillMaxWidth())
  Column(Modifier.fillMaxWidth().meterGlass()) {
   if (replay == null) {
    TripSummaryLine(d, false)
    MeterRule()
   }
   MeterRow {
    TripValue("高度", d.alt, "m")
    TripValue("气压", d.pressure, "mbar")
    TripValue("可见/定位", d.satellites, "颗")
   }
  }
  actions()
  Text(d.gpsStatus, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
  AxisGroup("线加速度", "车辆坐标 · 已去重力", listOf("X · 向前", "Y · 向左", "Z · 向上"), d.accel, "m/s²")
  AxisGroup("角速度", if (d.zeroEnabled) "车辆坐标 · 已归零" else "车辆坐标", listOf("X 轴", "Y 轴", "Z 轴"), d.gyro, "°/s")
  AxisGroup("系统姿态", if (d.zeroEnabled) "相对安装 · 已归零" else "车辆坐标 · 未归零",
   listOf("横滚 X", "俯仰 Y", "偏航 Z"), d.attitude, "°")
  DashboardTools(replay, d, showConnection = false)
  if (replay != null) {
   Text(d.axisHint, style = MaterialTheme.typography.bodySmall)
   Text(d.attitudeHint, style = MaterialTheme.typography.bodySmall)
  }
 }
}

@Composable
private fun SpeedModule(d: DashboardModel, modifier: Modifier) {
 Row(modifier.heightIn(min = 112.dp).meterGlass().padding(horizontal = 12.dp, vertical = 9.dp),
  verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
  ReadoutSpeed(d.speed, Modifier.weight(1.15f))
  VerticalDivider(Modifier.height(74.dp), color = RowRule)
  Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
   MeterPair("水平精度", d.hAcc, "m")
   MeterPair("垂直精度", d.vAcc, "m")
  }
 }
}

@Composable
private fun RowScope.TripValue(title: String, value: String, unit: String = "", wide: Boolean = false) {
 val caption: @Composable () -> Unit = {
  Text(title, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
 }
 val reading: @Composable () -> Unit = {
  Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
   Text(value, Modifier.weight(1f, fill = false), maxLines = 1,
    style = MaterialTheme.typography.titleMedium.copy(fontSize = if (wide) 14.sp else 18.sp, fontFeatureSettings = "tnum"))
   if (unit.isNotEmpty()) Text(unit, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
  }
 }
 if (wide) Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally)) {
  caption()
  reading()
 } else Column(Modifier.weight(1f).heightIn(min = 56.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
  caption()
  reading()
 }
}

@Composable
private fun MeterRow(wide: Boolean = false, content: @Composable RowScope.() -> Unit) {
 Row(Modifier.fillMaxWidth().drawBehind {
  val gap = 8.dp.toPx()
  for (i in 1..2) {
   val x = (size.width + gap) * i / 3f - gap / 2
   drawLine(RowRule, Offset(x, size.height * .22f), Offset(x, size.height * .78f), 1.dp.toPx())
  }
 }.heightIn(min = if (wide) 34.dp else 56.dp), verticalAlignment = Alignment.CenterVertically,
  horizontalArrangement = Arrangement.spacedBy(8.dp), content = content)
}

@Composable
private fun TripSummaryLine(d: DashboardModel, wide: Boolean) {
 MeterRow(wide) {
  TripValue("录制时间", d.recordTime, wide = wide)
  TripValue("行驶时间", d.moveTime, wide = wide)
  TripValue("行驶里程", d.tripDistance, "km", wide)
 }
}

@Composable
private fun MeterRule() = HorizontalDivider(Modifier.padding(horizontal = 9.dp), color = RowRule)

@Composable
private fun AxisGroup(title: String, subtitle: String, labels: List<String>, values: List<String>, unit: String) {
 Column(Modifier.fillMaxWidth().meterGlass()) {
  Row(Modifier.fillMaxWidth().padding(horizontal = 11.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
   Text(title, color = CmtsColors.Gold, style = MaterialTheme.typography.labelLarge)
   Spacer(Modifier.weight(1f))
   Text(subtitle, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
  }
  MeterRule()
  MeterRow { values.indices.forEach { i -> TripValue(labels[i], values[i], unit) } }
 }
}

@Composable
private fun LandscapeValue(title: String, value: String, unit: String, modifier: Modifier, speed: Boolean = false) {
 Column(modifier.fillMaxWidth().padding(horizontal = 9.dp), verticalArrangement = Arrangement.Center) {
  Text(title, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
  Row(Modifier.fillMaxWidth()) {
   Text(value, Modifier.weight(1f).alignByBaseline(), maxLines = 1,
    style = MaterialTheme.typography.titleMedium.copy(fontSize = if (value.length > 6) 15.sp else 19.sp, lineHeight = 22.sp),
    color = if (speed) CmtsColors.Gold else MaterialTheme.colorScheme.onSurface)
   Text(unit, Modifier.alignByBaseline(), color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 11.sp, maxLines = 1)
  }
 }
}

@Composable
private fun DashboardLandscape(replay: ReplayFrame?, source: (@Composable () -> Unit)?) {
 val d = rememberDashboardModel(replay)
 Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(5.dp)) {
  if (replay == null) Box(Modifier.fillMaxWidth().meterGlass()) { TripSummaryLine(d, true) }
  BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
   // Keep the four group widths identical. Only very narrow hosts need to pan.
   val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
   val columnWidth = maxOf((maxWidth - 21.dp) / 4, 106.dp * scale)
   val height = maxOf(maxHeight, 216.dp * scale)
   Row(Modifier.fillMaxSize().horizontalScroll(rememberScrollState()).verticalScroll(rememberScrollState()),
       horizontalArrangement = Arrangement.spacedBy(7.dp)) {
    @Composable
    fun group(title: String, labels: List<String>, values: List<String>, units: List<String>, top: @Composable () -> Unit) {
     Column(Modifier.width(columnWidth).height(height), verticalArrangement = Arrangement.spacedBy(6.dp)) {
      Box(Modifier.fillMaxWidth().height(54.dp), contentAlignment = Alignment.Center) { top() }
      Column(Modifier.weight(1f).fillMaxWidth().meterGlass()) {
       Text(title, Modifier.padding(horizontal = 9.dp, vertical = 4.dp), style = MaterialTheme.typography.labelMedium,
        color = CmtsColors.Gold, maxLines = 1)
       labels.forEachIndexed { i, label ->
        MeterRule()
        LandscapeValue(label, values[i], units[i], Modifier.weight(1f), speed = title == "GNSS" && i == 0)
       }
      }
     }
    }
    group("GNSS", listOf("速度", "高度", "可见/定位"), listOf(d.speed, d.alt, d.satellites), listOf("km/h", "m", "颗")) {
     if (source != null) source() else Box(Modifier.fillMaxSize().meterGlass(), contentAlignment = Alignment.Center) {
      Text("历史仪表", style = MaterialTheme.typography.labelLarge)
     }
    }
    group("线加速度", listOf("X · 向前", "Y · 向左", "Z · 向上"), d.accel, List(3) { "m/s²" }) {
     LandscapeValue("气压", d.pressure, "mbar", Modifier.fillMaxSize().meterGlass())
    }
    group(if (d.zeroEnabled) "角速度 · 已归零" else "角速度", listOf("X 轴", "Y 轴", "Z 轴"), d.gyro, List(3) { "°/s" }) {
     LandscapeValue("水平精度", d.hAcc, "m", Modifier.fillMaxSize().meterGlass())
    }
    group(if (d.zeroEnabled) "系统姿态 · 已归零" else "系统姿态", listOf("横滚 X", "俯仰 Y", "偏航 Z"), d.attitude, List(3) { "°" }) {
     LandscapeValue("垂直精度", d.vAcc, "m", Modifier.fillMaxSize().meterGlass())
    }
   }
  }
  DashboardTools(replay, d, showConnection = true)
 }
}

@Composable
private fun DashboardTools(replay: ReplayFrame?, d: DashboardModel, showConnection: Boolean) {
 var detail by rememberSaveable { mutableStateOf<String?>(null) }
 Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
  horizontalArrangement = if (showConnection) Arrangement.SpaceBetween else Arrangement.spacedBy(5.dp),
  verticalAlignment = Alignment.CenterVertically) {
  if (replay == null) ToolAction("安装校准", Glyph.Tune, { detail = "安装校准" })
  ToolAction("GNSS 详情", Glyph.Locate, { detail = "GNSS 详情" })
  if (showConnection) {
   ToolAction("姿态估算", Glyph.Attitude, { detail = "姿态估算" })
   RemoteEndpointRow(compact = true)
  }
 }
 val selected = detail ?: return
 AlertDialog(onDismissRequest = { detail = null }, title = { Text(selected) }, text = {
  Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
   when (selected) {
    "安装校准" -> {
     ZeroButtons(d)
     Text(d.zeroHint)
     Text("顶部朝车头、屏幕朝上。X 向前，Y 向左，Z 向上。")
     Text(d.axisHint)
     Text(d.attitudeHint)
    }
    "GNSS 详情" -> { Text(d.gpsStatus); GnssCard(d) }
    else -> EstimateDetails(replay)
   }
  }
 }, confirmButton = { TextButton(onClick = { detail = null }) { Text("关闭") } })
}

private data class DashboardModel(
 val speed: String,
 val recordTime: String,
 val moveTime: String,
 val tripDistance: String,
 val heading: String,
 val baseline: String?,
 val hAcc: String,
 val lat: String,
 val lon: String,
 val alt: String,
 val vAcc: String,
 val pressure: String,
 val satellites: String,
 val gpsStatus: String,
 val accel: List<String>,
 val gyro: List<String>,
 val attitude: List<String>,
 val zeroEnabled: Boolean,
 val canZero: Boolean,
 val zeroHint: String,
 val axisHint: String,
 val attitudeHint: String,
 val rates: List<Triple<String, String, Boolean>>,
 val onZero: () -> Unit,
 val onReset: () -> Unit,
)

@Composable
private fun rememberDashboardModel(replay: ReplayFrame?): DashboardModel {
 val samples = replay?.samples ?: Live.samples
 val running = replay != null || Live.running || Live.serviceAlive
 var clockTick by remember { mutableIntStateOf(0) }
 LaunchedEffect(Unit) { while(true) { delay(1000); clockTick++ } }
 val now = replay?.nanos ?: clockTick.let { SystemClock.elapsedRealtimeNanos() }
 val gps = samples["phone.gps"]
 val accelRaw = samples["vehicle.accel"]
 val gyroRaw = samples["vehicle.gyro"]
 val attitudeRaw = samples["vehicle.attitude"]
 val rotationRaw = samples["phone.rotation_vector"]
 // Replay uses the session's saved install zero (metadata.json) so axes match what was shown live.
 val zero = replay?.mountZero ?: Live.mountZero
 val axes = displayVehicleAxes(zero, samples)
 val accelValues = axes.accel
 val gyroValues = axes.gyro
 val attitudeValues = axes.attitude
 val accelFresh = isFresh(accelRaw, now, running) && (
  isFresh(rotationRaw, now, running) || isFresh(attitudeRaw, now, running)
 )
 fun value(s: Sample?, values: List<Double?>?, index: Int, scale: Double = 1.0, digits: Int = 1) =
  dashboardValue(if (isFresh(s, now, running)) values?.getOrNull(index) else null, scale, digits)
 fun value(s: Sample?, index: Int, scale: Double = 1.0, digits: Int = 1) =
  value(s, s?.values, index, scale, digits)
 val canZero = replay == null && Live.serviceAlive && isFresh(gyroRaw, now, true) && isFresh(attitudeRaw, now, true)
 val zeroHint = when {
  replay != null -> ""
  !canZero -> "等待角速度与姿态有当前数据后再归零"
  zero.enabled -> "已归零：姿态/陀螺相对安装零点；加速度始终为去重力线加速度"
  else -> "未归零：姿态相对磁北；加速度为去重力线加速度（静止约 0）"
 }
 val axisHint = if (zero.enabled)
  "立装默认屏幕朝车尾，平放默认手机顶部朝前；可直线起步校准车头方向。"
 else
  "右手正向：横滚左侧抬起、俯仰车头向下、偏航向左；磁北为 0°，未归零。加速度已去重力。"
 val attitudeHint = if (!isFresh(attitudeRaw, now, running)) "姿态无当前数据 / 传感器未就绪"
 else "姿态精度状态：${attitudeRaw?.quality?.substringAfterLast("accuracy_")}（0 不可靠，1 低，2 中，3 高）；磁场干扰会影响偏航"
 val gpsStatus = if(!running) "未采集" else if(!isFresh(gps, now, true)) "等待定位 / 数据超过 3 秒未更新" else "定位更新中 · ${gps?.quality?.gnssSummary()}"
 val rates = listOf(
  "GNSS" to "phone.gps",
  "加计" to "vehicle.accel",
  "陀螺" to "vehicle.gyro",
  "姿态" to "vehicle.attitude",
 ).map { (label, key) ->
  val s = samples[key]
  val fresh = isFresh(s, now, running)
  val hz = dashboardValue(if (replay == null && fresh) Live.rates[key] else null, digits = 1)
  Triple("$label", "${hz}Hz", fresh)
 }
 val recording = replay == null && Live.running
 val recordTime = if (recording) elapsedLabel(Live.startedNanos, SystemClock.elapsedRealtimeNanos()) else "—"
 val moveTime = if (recording) elapsedLabel(0L, Live.tripMovingNs) else "—"
 val tripDistance = if (recording) "%.2f".format(java.util.Locale.US, Live.tripDistanceM / 1000.0) else "—"
 return DashboardModel(
  speed = value(gps, 3, 3.6),
  recordTime = recordTime,
  moveTime = moveTime,
  tripDistance = tripDistance,
  heading = value(gps, 4),
  baseline = gps?.takeIf { ";hpr_deg=" in it.quality }?.let {
   dashboardValue(if (running) it.freshBaseline(now) else null)
  },
  hAcc = value(gps, 5),
  lat = value(gps, 0, digits = 6),
  lon = value(gps, 1, digits = 6),
  alt = value(gps, 2),
  vAcc = value(gps, 6),
  pressure = value(samples["phone.pressure"], 0),
  satellites = "${value(samples["phone.satellites"], 0, digits = 0)}/${value(samples["phone.satellites"], 1, digits = 0)}",
  gpsStatus = gpsStatus,
  accel = List(3) { i -> dashboardValue(if (accelFresh) accelValues?.getOrNull(i) else null) },
  gyro = List(3) { i -> value(gyroRaw, gyroValues, i, 180.0 / Math.PI) },
  attitude = List(3) { i -> value(attitudeRaw, attitudeValues, i) },
  zeroEnabled = zero.enabled,
  canZero = canZero,
  zeroHint = zeroHint,
  axisHint = axisHint,
  attitudeHint = attitudeHint,
  rates = rates,
  onZero = {
   val snapped = captureMountZero(accelRaw, gyroRaw, attitudeRaw, SystemClock.elapsedRealtimeNanos())
   if (snapped != null) {
    LaunchCalibration.cancel()
    Live.mountZero = snapped
    RemoteBridge.notifyStreamReset(
     reason = "mount_zero",
     mountZeroEnabled = true,
     zeroedAtElapsedNanos = snapped.zeroedAtElapsedNanos,
    )
   }
  },
  onReset = {
   LaunchCalibration.cancel()
   Live.mountZero = MountZero()
   RemoteBridge.notifyStreamReset(
    reason = "mount_zero_clear",
    mountZeroEnabled = false,
    zeroedAtElapsedNanos = null,
   )
  },
 )
}

@Composable
private fun ZeroButtons(d: DashboardModel) {
 Column {
 if(d.zeroEnabled && d.canZero) {
  OutlinedButton(onClick={ LaunchCalibration.arm(SystemClock.elapsedRealtimeNanos(), Live.samples["phone.gps"]) }) { Text("直线起步标定（可选）") }
  if(LaunchCalibration.status.isNotEmpty()) Text(LaunchCalibration.status)
 }

 Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
  Button(enabled = d.canZero, onClick = d.onZero, modifier = Modifier.weight(1f)) { Text("归零") }
  OutlinedButton(enabled = d.zeroEnabled, onClick = d.onReset, modifier = Modifier.weight(1f)) { Text("复位") }
 }
}

}
@Composable
private fun GnssCard(d: DashboardModel) {
 Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
  Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
   Text("GNSS / WGS84", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleSmall)
   Text("纬度  ${d.lat} °", style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"))
   Text("经度  ${d.lon} °", style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"))
   if (d.baseline != null) {
    Text("航迹角  ${d.heading} ° · 双天线基线  ${d.baseline} °", style = MaterialTheme.typography.bodySmall)
   } else Text("航向  ${d.heading} °", style = MaterialTheme.typography.bodySmall)
   HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
   for ((label, rate, fresh) in d.rates) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
     Text(label, style = MaterialTheme.typography.labelLarge, modifier = Modifier.width(38.dp))
     Text(if (fresh) "更新中" else "无当前数据", style = MaterialTheme.typography.bodySmall,
      color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
     Text(rate, style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"))
    }
   }
   Text("实际相邻样本频率；超过 3 秒无更新显示 —", style = MaterialTheme.typography.bodySmall,
    color = MaterialTheme.colorScheme.onSurfaceVariant)
  }
 }
}

@Composable
internal fun AttitudeZeroAction() {
 val model = rememberDashboardModel(null)
 TextButton(onClick = model.onZero, enabled = model.canZero, contentPadding = PaddingValues(5.dp)) { Text("归零") }
}

@Composable
internal fun AttitudePane(frame: ReplayFrame?, landscape: Boolean = false, history: ReplayData? = null) {
 val model = rememberDashboardModel(frame)
 val angles = model.attitude
 Column(Modifier.fillMaxSize()) {
  if (!landscape) {
   Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
    Text(if (frame != null) "历史姿态 · 车辆坐标" else "系统姿态 · 车辆坐标",
     style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
     modifier = Modifier.weight(1f), maxLines = 1)
    if (frame == null) TextButton(onClick = model.onZero, enabled = model.canZero) { Text("归零") }
   }
  }
  if (landscape) {
   Row(
    Modifier.weight(1f).padding(6.dp),
    horizontalArrangement = Arrangement.spacedBy(8.dp),
   ) {
    GgCard(frame, history, Modifier.weight(1f).fillMaxHeight())
    Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
     AttitudeCard(true, angles[1], Modifier.weight(1f).fillMaxWidth())
     AttitudeCard(false, angles[0], Modifier.weight(1f).fillMaxWidth())
    }
   }
  } else {
   Column(
    Modifier.weight(1f).padding(8.dp),
    verticalArrangement = Arrangement.spacedBy(8.dp),
   ) {
    GgCard(frame, history, Modifier.fillMaxWidth().weight(1.2f))
    Row(Modifier.fillMaxWidth().weight(1f), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
     AttitudeCard(true, angles[1], Modifier.weight(1f).fillMaxHeight())
     AttitudeCard(false, angles[0], Modifier.weight(1f).fillMaxHeight())
    }
   }
  }
 }
}

@Composable
private fun AttitudeCard(side: Boolean, reading: String, modifier: Modifier = Modifier) {
 val angle = reading.toFloatOrNull()
 Card(modifier, shape = GlassShape, border = GlassRim, colors = CardDefaults.cardColors(containerColor = MeterFill)) {
  Column(
   Modifier.fillMaxSize().padding(horizontal = 8.dp, vertical = 4.dp),
   horizontalAlignment = Alignment.CenterHorizontally,
  ) {
   Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
    Text(if (side) "俯仰" else "侧倾", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, maxLines = 1)
    Text(if (angle == null) "—" else "$reading°", color = MaterialTheme.colorScheme.primary,
     style = MaterialTheme.typography.titleLarge.copy(fontFeatureSettings = "tnum", fontWeight = FontWeight.Medium),
     maxLines = 1)
   }
   Text(if (side) "左视图 · 坡度 ${gradeLabel(reading)}" else "正后视图",
    modifier = Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.onSurfaceVariant,
    style = MaterialTheme.typography.labelSmall, maxLines = 1)
   Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
    AttitudeDial(side, reading, Modifier.fillMaxHeight().aspectRatio(1f))
   }
  }
 }
}

@Composable
private fun AttitudeDial(side: Boolean, reading: String, modifier: Modifier) {
 VehicleIllustration(side, reading, modifier)
}

@Composable
internal fun CompactAttitude(frame: ReplayFrame?, horizontal: Boolean = false, history: ReplayData? = null) {
 val model = rememberDashboardModel(frame)
 val angles = model.attitude
 Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
  // Portrait uses the existing outer panel header for zero, preserving space for the dials.
  if (!horizontal) Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
   Text(if (frame == null) "车辆姿态" else "历史姿态",
    modifier = Modifier.weight(1f), style = MaterialTheme.typography.labelLarge,
    color = MaterialTheme.colorScheme.primary, maxLines = 1)
   if (frame == null) TextButton(
    onClick = model.onZero,
    enabled = model.canZero,
    modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
   ) { Text("归零") }
  }
  if (horizontal) {
   Row(Modifier.fillMaxWidth().weight(1f), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
    val pitch = angles[1]
    val roll = angles[0]
    Card(Modifier.weight(1f).fillMaxHeight(), shape = GlassShape, border = GlassRim, colors = CardDefaults.cardColors(containerColor = MeterFill)) {
     Column(Modifier.fillMaxSize().padding(4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
      Text("俯仰 · 左视", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
      AttitudeDial(true, pitch, Modifier.weight(1f).fillMaxWidth())
      Text(if (pitch == "—") pitch else "$pitch°", style = MaterialTheme.typography.titleLarge.copy(fontFeatureSettings = "tnum"), color = MaterialTheme.colorScheme.primary)
      GradeReading(pitch)
     }
    }
    GgCard(frame, history, Modifier.weight(1f).fillMaxHeight(), compact = true)
    Card(Modifier.weight(1f).fillMaxHeight(), shape = GlassShape, border = GlassRim, colors = CardDefaults.cardColors(containerColor = MeterFill)) {
     Column(Modifier.fillMaxSize().padding(4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
      Text("侧倾 · 后视", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
      AttitudeDial(false, roll, Modifier.weight(1f).fillMaxWidth())
      Text(if (roll == "—") roll else "$roll°", style = MaterialTheme.typography.titleLarge.copy(fontFeatureSettings = "tnum"), color = MaterialTheme.colorScheme.primary)
      Spacer(Modifier.height(18.dp))
     }
    }
   }
  } else {
   Column(Modifier.fillMaxWidth().weight(1f).padding(horizontal = 6.dp, vertical = 2.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
    for (side in listOf(true, false)) {
     val angle = angles[if (side) 1 else 0]
     Card(Modifier.fillMaxWidth().weight(1f), shape = GlassShape, border = GlassRim, colors = CardDefaults.cardColors(containerColor = MeterFill)) {
       Row(Modifier.fillMaxSize().padding(6.dp), verticalAlignment = Alignment.CenterVertically) {
        AttitudeDial(side, angle, Modifier.fillMaxHeight().weight(1f))
        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.weight(.86f)) {
         Text(if (side) "俯仰 · 左视" else "侧倾 · 后视", style = MaterialTheme.typography.labelSmall, maxLines = 1)
         Text(if (angle == "—") angle else "$angle°", style = MaterialTheme.typography.titleLarge.copy(fontFeatureSettings = "tnum"), color = MaterialTheme.colorScheme.primary, maxLines = 1)
         if (side) GradeReading(angle)
        }
       }
     }
    }
   }
  }
 }
}

internal fun gradeLabel(pitch: String): String {
 val degrees = pitch.toDoubleOrNull()?.takeIf { kotlin.math.abs(it) < 90 } ?: return "—"
 val percent = -100.0 * kotlin.math.tan(Math.toRadians(degrees))
 return if (kotlin.math.abs(percent) < 0.05) "0.0%" else String.format(Locale.US, "%+.1f%%", percent)
}

@Composable
private fun GradeReading(pitch: String) {
 Text("坡度 ${gradeLabel(pitch)}", style = MaterialTheme.typography.labelMedium)
}
