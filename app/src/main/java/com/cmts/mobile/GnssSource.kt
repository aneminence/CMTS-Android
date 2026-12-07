package com.cmts.mobile

import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager

enum class GnssSource(val setting: String, val label: String, val recordingSource: String) {
    PHONE("phone", "手机 GNSS", "phone.gps"),
    EXTERNAL("external", "外接 GNSS", "um982_usb"),
    A576_UART("a576_uart2", "A576 板载 UART2", "a576_uart2"),
}

object GnssSourceSettings {
    const val PREFS = "gnss_source"
    const val KEY = "source"
    const val CH344Q_VID = 0x1A86
    const val CH344Q_PID = 0x55D5

    fun load(context: Context): GnssSource {
        val saved = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null)
        return GnssSource.entries.firstOrNull { it.setting == saved } ?: GnssSource.PHONE
    }

    fun save(context: Context, source: GnssSource) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, source.setting).apply()
        Live.gnssSource = source
    }

    fun findUsbGnss(usb: UsbManager): UsbDevice? =
        usb.deviceList.values
            .filter { UsbSerialPorts.isGnssBridge(it.vendorId, it.productId) }
            .sortedWith(compareByDescending<UsbDevice> { it.deviceName == UsbSerialHub.deviceName() }
                .thenByDescending { it.productId == CH344Q_PID }.thenBy { it.deviceName })
            .firstOrNull()

    fun noFixStatus(): String = "外接模块已连接，尚无定位（可能未接天线或未锁定）"

    fun locatedStatus(port: Int): String = "外接 UM982 · ${UsbSerialPorts.portLabel(port)} · 已定位"

    fun connectedWaitingNmea(): String = "外接模块已连接，正在查找 NMEA 数据口…"
}
