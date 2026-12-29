package com.cmts.mobile

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

@Composable
fun GnssSourceSwitch(onSelect: (GnssSource) -> Unit, modifier: Modifier = Modifier, compact: Boolean = false) {
    val source = Live.gnssSource
    val status = Live.gnssStatus
    val hasA576Uart = remember { A576UartReader.isAvailable() }
    var expanded by remember { mutableStateOf(false) }
    val error = status.contains("拔出") || status.contains("拒绝") || status.contains("未检测") ||
        status.contains("失败") || status.contains("没有 USB") || status.contains("未发现")
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Box {
            Surface(
                onClick = { expanded = true },
                modifier = Modifier.fillMaxWidth().height(54.dp)
                    .semantics { contentDescription = "选择定位源，${source.label}，$status" },
                shape = GlassShape, border = GlassRim,
                color = MeterFill,
            ) {
                // Keep the rate truthful even when sample notifications stop.
                var tick by remember { mutableLongStateOf(0L) }
                LaunchedEffect(source) {
                    while (true) { tick = android.os.SystemClock.elapsedRealtimeNanos(); kotlinx.coroutines.delay(1000) }
                }
                val gps = Live.samples["phone.gps"]
                val fresh = isFresh(gps, maxOf(tick, android.os.SystemClock.elapsedRealtimeNanos()), Live.running || Live.serviceAlive)
                val hz = if (fresh) Live.rates["phone.gps"] else null
                val sub = when {
                    error -> "异常"
                    hz != null && hz.isFinite() && hz > 0 -> dashboardValue(hz).removeSuffix(".0") + " Hz"
                    fresh -> "更新中"
                    else -> "等待定位"
                }
                val tint = when { error -> MaterialTheme.colorScheme.error; fresh -> CmtsColors.Success; else -> MaterialTheme.colorScheme.onSurfaceVariant }
                Column(Modifier.padding(horizontal = 5.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(if (source == GnssSource.A576_UART) "A576 UART2" else source.label,
                            style = MaterialTheme.typography.labelMedium, maxLines = 1)
                        CmtsIcon(Glyph.Down, 13.dp, CmtsColors.Gold)
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(sub, style = MaterialTheme.typography.labelSmall, color = tint, maxLines = 1)
                        if (fresh && !error) CmtsIcon(Glyph.Signal, 14.dp, tint)
                    }
                }
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                if (status.isNotBlank()) {
                    Text(status, Modifier.widthIn(max = 280.dp).padding(12.dp), style = MaterialTheme.typography.bodySmall,
                        color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                    HorizontalDivider()
                }
                GnssSource.entries.filter { it != GnssSource.A576_UART || hasA576Uart || source == it }.forEach { choice ->
                    DropdownMenuItem(
                        text = { Text(choice.label) },
                        leadingIcon = { RadioButton(selected = source == choice, onClick = null) },
                        onClick = { expanded = false; onSelect(choice) },
                    )
                }
            }
        }
        if (!compact && status.isNotBlank()) {
            Text(
                status,
                color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}
