package com.cmts.mobile

import android.app.*
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.*
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.location.*
import android.os.*
import android.util.Log
import androidx.compose.runtime.*
import com.cmts.mobile.performance.PerformanceController
import com.cmts.mobile.remote.RemoteBridge
import java.io.File
import java.util.concurrent.Executors
import org.json.JSONObject

internal data class MountZero(
    val basis: MountBasis? = null,
    val enabled: Boolean = false,
    val accel: List<Double> = emptyList(),
    val gyro: List<Double> = emptyList(),
    val attitude: List<Double> = emptyList(),
    val zeroedAtElapsedNanos: Long? = null,
)

object Live {
    @Volatile internal var attitudeCalibrationRequest = 0
    val emulator = Build.FINGERPRINT.startsWith("generic") || Build.FINGERPRINT.contains("emulator") ||
        Build.MODEL.contains("sdk_gphone") || Build.HARDWARE in listOf("goldfish", "ranchu")
    /** True while a normal recording session is writing samples.csv. */
    var activeSession by mutableStateOf<File?>(null)
    var running by mutableStateOf(false)
    var recordingPaused by mutableStateOf(false)
    var status by mutableStateOf("未采集")
    var samples by mutableStateOf(mapOf<String, Sample>())
    /**
     * Sensor-rate snapshot for remote WS (not Compose-throttled).
     * Updated on the capture thread; readers should treat as immutable map swap.
     */
    @Volatile var remoteSamples: Map<String, Sample> = emptyMap()
    var rates by mutableStateOf(mapOf<String, Double?>())
    var track by mutableStateOf(listOf<TrackPoint>())
    var startedNanos by mutableStateOf(0L)
    /** Moving time (excludes stops) of the active recording; 0 when not recording. */
    var tripMovingNs by mutableStateOf(0L)
    /** Speed-integrated distance (m) of the active recording; 0 when not recording. */
    var tripDistanceM by mutableStateOf(0.0)
    internal var mountZero by mutableStateOf(MountZero())
    /** Service process is alive for recording and/or performance. */
    var serviceAlive by mutableStateOf(false)
    /** Positioning source used for live map / recording / dashboard. Default is phone GNSS. */
    var gnssSource by mutableStateOf(GnssSource.PHONE)
    /** Short status for the source switch; empty when using phone GNSS with nothing to say. */
    var gnssStatus by mutableStateOf("")
}

/**
 * Foreground capture. Supports concurrent holds:
 * - recording: writes session CSV + metadata
 * - performance: feeds raw GNSS speed into PerformanceController (may run without recording)
 * - external GNSS: keeps the selected USB or board UART reader alive in the background
 * Last release stops the service.
 */
class CaptureService : Service(), SensorEventListener, LocationListener {
    private lateinit var sensors: SensorManager
    private lateinit var locations: LocationManager
    private val thread = HandlerThread("cmts-recording")
    private lateinit var handler: Handler
    private val main = Handler(Looper.getMainLooper())
    private val finalizationExecutor = Executors.newSingleThreadExecutor { task -> Thread(task, "cmts-recording-finalization") }
    private val sessionsRoot: File get() = File(filesDir, "sessions")
    private var writer: SessionCsvWriter? = null
    private var folder: File? = null
    private var recordingSegmentStartedNs = 0L
    private var savingRecording = false
    @Volatile private var destroyed = false
    private var sequence = 0L
    private val rates = mutableMapOf<String, Rate>()
    private val latestSamples = mutableMapOf<String, Sample>()
    private val latestRates = mutableMapOf<String, Double?>()
    private var lastUiPostNanos = 0L
    private val trip = TripMetrics.Accumulator()
    private var nmeaEvidence = NmeaRecordingEvidence()
    private var listenersUp = false
    private var recordHold = false
    private var recordingPaused = false
    private var perfHold = false
    private var remoteHold = false
    /** True after PerformanceController.holdCapture observed while CLIENT_PERF held. */
    private var perfSawHold = false
    private var wake: PowerManager.WakeLock? = null
    private val perfHoldWatch = object : Runnable {
        override fun run() {
            if (!perfHold) return
            if (PerformanceController.holdCapture) {
                perfSawHold = true
            } else if (perfSawHold) {
                // Hold ended (finish/cancel) while page may already be disposed — release here.
                releaseClient(CLIENT_PERF)
                return
            }
            handler.postDelayed(this, 250L)
        }
    }
    private val satelliteCallback = object : GnssStatus.Callback() {
        override fun onSatelliteStatusChanged(status: GnssStatus) {
            accept(
                Sample(
                    "phone.satellites",
                    SystemClock.elapsedRealtimeNanos(),
                    null,
                    listOf(
                        status.satelliteCount.toDouble(),
                        (0 until status.satelliteCount).count { status.usedInFix(it) }.toDouble(),
                    ),
                    "visible_used",
                )
            )
        }
        override fun onStopped() {
            main.post { Live.samples = Live.samples - "phone.satellites" }
        }
    }

    private var previewVisible = false
    private var gpsUp = false
    private var externalGnssHold = false
    private var usbStarted = false
    @Volatile private var usbListener: GnssUsbListener? = null
    private var lastUsbFixNs: Long? = null
    private var hasExternalFix = false
    private val usbIdle = Runnable { expireUsbIfNeeded() }

    private fun expireUsbIfNeeded() {
        val last = lastUsbFixNs ?: return
        if (!usbStarted || Live.gnssSource != GnssSource.EXTERNAL) return
        val remaining = GnssValidity.USB_NS - (SystemClock.elapsedRealtimeNanos() - last)
        if (remaining > 0L) {
            handler.removeCallbacks(usbIdle)
            handler.postDelayed(usbIdle, (remaining + 999_999L) / 1_000_000L)
            return
        }
        nmeaBuffers.clear() // No sentence may straddle a silent link.
        clearPositionSamples("timeout")
        setGnssStatus(GnssSource.EXTERNAL, "外接 GNSS · 定位已超时，等待新定位")
    }
    private var appliedGnssSource = GnssSource.PHONE
    private val a576Reader = A576UartReader()
    private class A576Session {
        val lines = NmeaLineBuffer()
        val fixes = NmeaFixAssembler { SystemClock.elapsedRealtimeNanos() }
        var receivedFix = false
    }

    private var a576Session: A576Session? = null
    private val a576Idle = Runnable {
        if (a576Session != null && Live.gnssSource == GnssSource.A576_UART) {
            clearPositionSamples("timeout")
            setGnssStatus(GnssSource.A576_UART, "A576 UART2 · 等待有效 NMEA 定位")
        }
    }
    private var chosenNmeaPort: Int? = null
    private val nmeaPorts = mutableSetOf<Int>()
    private val nmeaBuffers = mutableMapOf<Int, NmeaLineBuffer>()
    private val nmeaAssemblers = mutableMapOf<Int, NmeaFixAssembler>()
    private val nmeaWait = Runnable {
        if (!externalGnssHold || Live.gnssSource != GnssSource.EXTERNAL) return@Runnable
        if (chosenNmeaPort == null) {
            main.post { Live.gnssStatus = "已连接紫板，但未发现 NMEA 数据口" }
        }
    }
    // Hub generation protects the reader, but work may already be queued on our handler.
    private inner class GnssUsbListener(val deviceName: String) : UsbByteListener {
        override fun onBytes(port: Int, data: ByteArray) {
            val arrival = SystemClock.elapsedRealtimeNanos()
            handler.post {
                if (usbListener === this && usbStarted && Live.gnssSource == GnssSource.EXTERNAL)
                    handleUsbBytes(port, data, arrival)
            }
        }
        override fun onCounts(counts: LongArray) = Unit
        override fun onStatus(message: String) {
            handler.post { if (usbListener === this) handleUsbStatus(message) }
        }
    }
    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            @Suppress("DEPRECATION")
            val device = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
            when (intent.action) {
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    val listener = usbListener ?: return
                    if (device?.deviceName == listener.deviceName) handler.post {
                        if (usbListener === listener) handleUsbStatus("接收已结束：USB 已断开")
                    }
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    if (device != null && UsbSerialPorts.isGnssBridge(device.vendorId, device.productId)) {
                        handler.post {
                            if (Live.gnssSource == GnssSource.EXTERNAL && externalGnssHold) startUsbGnss()
                        }
                    }
                }
            }
        }
    }

    inner class PreviewBinder : Binder() {
        fun refresh() { handler.post {
            previewVisible = true
            try { ensureListeners() } catch (e: Exception) {
                main.post { Live.status = "预览不可用：${e.message}" }
            }
        } }
    }

    override fun onBind(intent: Intent?): IBinder = PreviewBinder()

    override fun onUnbind(intent: Intent?): Boolean {
        handler.post {
            previewVisible = false
            if (!recordHold && !perfHold && !remoteHold && !externalGnssHold) tearDownListeners()
        }
        return false
    }

    override fun onCreate() {
        super.onCreate()
        thread.start()
        handler = Handler(thread.looper)
        sensors = getSystemService(SENSOR_SERVICE) as SensorManager
        locations = getSystemService(LOCATION_SERVICE) as LocationManager
        Live.serviceAlive = true
        val filter = IntentFilter(UsbManager.ACTION_USB_DEVICE_ATTACHED).apply {
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(usbReceiver, filter, RECEIVER_NOT_EXPORTED)
        else registerReceiver(usbReceiver, filter)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.getStringExtra(EXTRA_ACTION) ?: ACTION_ACQUIRE
        val client = intent?.getStringExtra(EXTRA_CLIENT) ?: CLIENT_RECORD
        when (action) {
            "toggle_pause" -> handler.post {
                if (recordHold) {
                    // Flush to the side of the boundary where the first sentence arrived.
                    flushSelectedNmea()
                    if (!recordHold) return@post
                    recordingPaused = !recordingPaused
                    val paused = recordingPaused
                    if (paused) {
                        trip.markDistanceIncomplete()
                        // Only the recording pauses. Live remote streaming and performance continue.
                        if (recordHold) recordGap(gnssGap(SystemClock.elapsedRealtimeNanos(), appliedGnssSource, "pause"))
                    }
                    else recordingSegmentStartedNs = SystemClock.elapsedRealtimeNanos()
                    main.post { Live.recordingPaused = paused; Live.status = if (paused) "记录已暂停" else "记录中" }
                }
            }
            ACTION_RELEASE -> handler.post { releaseClient(client) }
            else -> handler.post { acquireClient(client) }
        }
        return START_STICKY
    }

    private fun ensureForeground() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel("capture", "CMTS 采集", NotificationManager.IMPORTANCE_LOW))
        val title = when {
            recordHold && (perfHold || remoteHold || externalGnssHold) -> "CMTS 记录 + 远程/性能/外接定位"
            recordHold -> "CMTS 正在记录真实传感器"
            externalGnssHold && (perfHold || remoteHold) -> "CMTS 外接定位 + 远程/性能"
            externalGnssHold -> "CMTS ${Live.gnssSource.label} 定位"
            perfHold && remoteHold -> "CMTS 性能 + 远程流"
            perfHold -> "CMTS 性能测试采集"
            remoteHold -> "CMTS 远程实时流"
            savingRecording -> "CMTS 正在保存记录"
            else -> "CMTS 正在记录真实传感器"
        }
        startForeground(
            1,
            Notification.Builder(this, "capture")
                .setContentTitle(title)
                .setSmallIcon(android.R.drawable.ic_menu_mylocation)
                .setContentText(if (Live.emulator) "模拟器数据 · 非硬件验收" else "设备回调 · 待硬件验证")
                .build(),
        )
    }

    private fun acquireClient(client: String) {
        if (destroyed) return
        when (client) {
            CLIENT_PERF -> {
                if (perfHold) return
                perfHold = true
                perfSawHold = PerformanceController.holdCapture
                handler.removeCallbacks(perfHoldWatch)
                handler.post(perfHoldWatch)
            }
            CLIENT_REMOTE -> {
                if (remoteHold) return
                remoteHold = true
                if (!recordHold && !savingRecording) RecordingStateMachine.tryTransition(RecordingState.INITIALIZING)
            }
            CLIENT_EXTERNAL_GNSS -> {
                externalGnssHold = true
            }
            else -> {
                if (recordHold || savingRecording) return
                flushSelectedNmea()
                recordHold = true
                RecordingStateMachine.tryTransition(RecordingState.INITIALIZING)
            }
        }
        try {
            ensureForeground()
            ensureListeners()
            if (client == CLIENT_RECORD) startRecordingSession()
            // Remote / preview / performance / external GNSS can run without recording.
            if (!recordHold && !savingRecording && (remoteHold || perfHold || previewVisible || externalGnssHold)) {
                RecordingStateMachine.tryTransition(RecordingState.READY)
            }
            main.post {
                Live.status = statusText()
            }
        } catch (e: Exception) {
            fail(e)
        }
    }

    private fun releaseClient(client: String) {
        when (client) {
            CLIENT_PERF -> {
                handler.removeCallbacks(perfHoldWatch)
                perfHold = false
                perfSawHold = false
            }
            CLIENT_REMOTE -> {
                remoteHold = false
            }
            CLIENT_EXTERNAL_GNSS -> {
                externalGnssHold = false
                if (appliedGnssSource != GnssSource.PHONE && appliedGnssSource == Live.gnssSource)
                    retireExternal("release")
                applyLocationSource()
                if (recordHold && Live.gnssSource != GnssSource.PHONE) trip.markDistanceIncomplete()
            }
            else -> {
                if (recordHold) {
                    stopRecordingSession()
                    return
                }
                if (RecordingStateMachine.snapshot() == RecordingState.ERROR) return
            }
        }
        settleReleasedClients()
    }

    private fun settleReleasedClients(outcome: RecordingFinalization.Outcome = RecordingFinalization.Outcome.NO_SESSION) {
        if (savingRecording || destroyed) return
        val foregroundHeld = recordHold || perfHold || remoteHold || externalGnssHold
        if (!recordHold) {
            val next = if (foregroundHeld || previewVisible) RecordingState.READY else RecordingState.IDLE
            RecordingStateMachine.tryTransition(next)
        }
        val status = when (outcome) {
            RecordingFinalization.Outcome.DISCARDED_STATIONARY -> "轨迹过短，未记录"
            RecordingFinalization.Outcome.SAVED_INSUFFICIENT -> "里程依据不足，原始记录已保存"
            else -> statusText()
        }
        main.post { Live.status = status }
        if (!foregroundHeld) {
            wake?.let { if (it.isHeld) it.release() }
            wake = null
            if (!previewVisible) tearDownListeners()
            stopForeground(STOP_FOREGROUND_REMOVE)
            if (!previewVisible) stopSelf()
        } else {
            ensureForeground()
        }
    }

    private fun statusText(): String = buildString {
        when {
            savingRecording -> append("正在保存记录")
            recordHold && (perfHold || remoteHold || externalGnssHold) -> append("记录中 + 远程/性能/外接定位")
            recordHold -> append("记录中")
            externalGnssHold && (perfHold || remoteHold) -> append("外接定位 + 远程/性能")
            externalGnssHold -> append(Live.gnssSource.label).append(" 定位")
            perfHold && remoteHold -> append("性能测试 + 远程流")
            perfHold -> append("性能测试采集中")
            remoteHold -> append("远程实时流")
            previewVisible -> append("实时预览 · 未记录")
            else -> append("未采集")
        }
        append(" · ").append(RecordingStateMachine.snapshot().name)
    }

    private fun ensureListeners() {
        val permitted = checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        if (!permitted && (recordHold || perfHold || remoteHold)) throw SecurityException("需要精确定位权限")
        if ((recordHold || perfHold || remoteHold || externalGnssHold) && wake == null) {
            wake = (getSystemService(POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CMTS:capture").apply { acquire() }
        }
        val missing = mutableListOf<String>()
        if (!listenersUp) for (type in listOf(
            Sensor.TYPE_ACCELEROMETER,
            Sensor.TYPE_GYROSCOPE,
            Sensor.TYPE_ROTATION_VECTOR,
            Sensor.TYPE_PRESSURE,
        )) {
            val sensor = sensors.getDefaultSensor(type, true) ?: sensors.getDefaultSensor(type)
            if (sensor == null ||
                !sensors.registerListener(this, sensor, if (type == Sensor.TYPE_PRESSURE) 200_000 else 10_000, handler)
            ) {
                missing.add("sensor:$type")
            }
        }
        listenersUp = true
        applyLocationSource()
        val wait = "等待 ${Live.gnssSource.label}"
        main.post {
            Live.status = statusText() + "；缺失=${missing.joinToString().ifEmpty { "无" }}；$wait"
        }
    }

    private fun applyLocationSource() {
        val source = Live.gnssSource
        if (recordHold && source != GnssSource.PHONE) nmeaEvidence.usedExternal = true
        if (appliedGnssSource != source) {
            if (appliedGnssSource != GnssSource.PHONE) retireExternal("source_change")
            else clearPositionSamples("source_change")
            appliedGnssSource = source
        }
        if (source != GnssSource.PHONE) stopPhoneGnss()
        if (source != GnssSource.EXTERNAL || !externalGnssHold) stopUsbGnss()
        if (source != GnssSource.A576_UART || !externalGnssHold) stopA576Gnss()
        when (source) {
            GnssSource.PHONE -> if (listenersUp) startPhoneGnss()
            GnssSource.EXTERNAL -> if (externalGnssHold) startUsbGnss()
            GnssSource.A576_UART -> if (externalGnssHold) startA576Gnss()
        }
    }

    private fun recordGap(gap: Sample) {
        try {
            recordSample(gap)
        } catch (error: Exception) {
            fail(error)
        }
    }

    private fun retireExternal(reason: String) {
        // Save the last observation only to its recording, never to live UI or the next connection.
        if (recordHold && !recordingPaused) {
            try {
                if (recordPendingNmea(appliedGnssSource)) hasExternalFix = true
            } catch (error: Exception) { fail(error) }
        }
        clearPositionSamples(reason)
    }

    private fun clearPositionSamples(reason: String, observationNs: Long = SystemClock.elapsedRealtimeNanos()) {
        val now = SystemClock.elapsedRealtimeNanos()
        val hadPosition = latestSamples.containsKey("phone.gps") || hasExternalFix
        hasExternalFix = false
        handler.removeCallbacks(usbIdle)
        lastUsbFixNs = null
        if (recordHold) trip.markDistanceIncomplete()
        handler.removeCallbacks(gnssFallback)
        fallbackScheduled = false
        val keys = listOf("phone.gps", "phone.satellites")
        keys.forEach { key ->
            latestSamples.remove(key)
            latestRates.remove(key)
            rates.remove(key)
        }
        Live.remoteSamples = latestSamples.toMap()
        main.post {
            Live.samples = Live.samples - keys
            Live.rates = Live.rates - keys
        }
        if (hadPosition) {
            if (remoteHold) RemoteBridge.onGnssLoss(now)
            if (perfHold || PerformanceController.holdCapture) {
                PerformanceController.onRawGnss(now, now, null, null, null, false, false, GNSS_GAP)
            }
            if (recordHold && !recordingPaused) {
                if (appliedGnssSource != GnssSource.PHONE) nmeaEvidence.observe(NmeaUpdate.NoFix(reason))
                recordGap(gnssGap(observationNs, appliedGnssSource, reason))
            }
        }
    }

    private fun setGnssStatus(source: GnssSource, status: String) {
        main.post { if (Live.gnssSource == source) Live.gnssStatus = status }
    }

    private fun startA576Gnss() {
        if (a576Session != null) return
        val source = GnssSource.A576_UART
        val session = A576Session()
        a576Session = session
        setGnssStatus(source, "正在打开 A576 UART2…")
        a576Reader.start(
            opened = { handler.post {
                if (a576Session === session) {
                    setGnssStatus(source, "A576 UART2 已打开 · 等待 NMEA")
                    handler.postDelayed(a576Idle, 3000L)
                }
            } },
            received = { data -> handler.post {
                if (a576Session === session && Live.gnssSource == source) {
                    for (line in session.lines.append(data)) handleNmeaLine(source, 2, session.fixes, line)
                }
            } },
            failed = { error -> handler.post {
                if (a576Session === session) {
                    retireExternal("read_error")
                    stopA576Gnss()
                    Log.w(A576UartReader.TAG, "UART2 capture failed", error)
                    setGnssStatus(source, "A576 UART2 读取失败：${error.message}")
                }
            } },
        )
    }

    private fun stopA576Gnss() {
        if (a576Session == null) return
        handler.removeCallbacks(nmeaFlush)
        a576Session = null
        handler.removeCallbacks(a576Idle)
        a576Reader.stop()
    }

    private fun startPhoneGnss() {
        val permitted = checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        if (!permitted || gpsUp) return
        if (LocationManager.GPS_PROVIDER !in locations.allProviders) {
            setGnssStatus(GnssSource.PHONE, "未检测到设备的手机 GNSS 提供程序")
            return
        }
        try {
            check(locations.registerGnssStatusCallback(satelliteCallback, handler)) { "无法注册卫星状态回调" }
            locations.requestLocationUpdates(LocationManager.GPS_PROVIDER, 0L, 0f, this, thread.looper)
            gpsUp = true
            setGnssStatus(GnssSource.PHONE, "")
        } catch (error: Exception) {
            runCatching { locations.unregisterGnssStatusCallback(satelliteCallback) }
            runCatching { locations.removeUpdates(this) }
            Log.w("CMTS-Capture", "Phone GNSS start failed", error)
            setGnssStatus(GnssSource.PHONE, "手机 GNSS 启动失败")
        }
    }

    private fun stopPhoneGnss() {
        if (!gpsUp) return
        runCatching { locations.unregisterGnssStatusCallback(satelliteCallback) }
        runCatching { locations.removeUpdates(this) }
        gpsUp = false
        latestSamples.remove("phone.gps")
        latestSamples.remove("phone.satellites")
        main.post { Live.samples = Live.samples - "phone.gps" - "phone.satellites" }
    }

    private fun startUsbGnss() {
        if (usbStarted) return
        val usb = getSystemService(UsbManager::class.java)
        val device = GnssSourceSettings.findUsbGnss(usb)
        if (device == null) {
            main.post { Live.gnssStatus = "未检测到外接 GNSS" }
            return
        }
        if (!usb.hasPermission(device)) {
            main.post { Live.gnssStatus = "没有 USB 权限，请在主界面重新选择外接 UM982" }
            return
        }
        nmeaPorts.clear()
        nmeaBuffers.clear()
        nmeaAssemblers.clear()
        chosenNmeaPort = null
        val listener = GnssUsbListener(device.deviceName)
        usbListener = listener
        UsbSerialHub.addListener(listener)
        val ok = UsbSerialHub.acquire(
            application,
            UsbHubOwner.GNSS,
            device,
            baud = 115200,
            assertDtr = false,
            saveDir = null,
        )
        if (!ok) {
            UsbSerialHub.removeListener(listener)
            usbListener = null
            return
        }
        usbStarted = true
        main.post { Live.gnssStatus = GnssSourceSettings.connectedWaitingNmea() }
        handler.removeCallbacks(nmeaWait)
        handler.postDelayed(nmeaWait, 8_000L)
    }

    private fun stopUsbGnss() {
        handler.removeCallbacks(nmeaWait)
        handler.removeCallbacks(usbIdle)
        lastUsbFixNs = null
        if (chosenNmeaPort != null) handler.removeCallbacks(nmeaFlush)
        usbListener?.let(UsbSerialHub::removeListener)
        usbListener = null
        UsbSerialHub.release(UsbHubOwner.GNSS)
        usbStarted = false
        chosenNmeaPort = null
        nmeaPorts.clear()
        nmeaBuffers.clear()
        nmeaAssemblers.clear()
    }

    private fun handleUsbBytes(port: Int, data: ByteArray, arrival: Long) {
        expireUsbIfNeeded()
        val lines = nmeaBuffers.getOrPut(port) { NmeaLineBuffer() }.append(data)
        for (line in lines) {
            if (NmeaParser.looksLikeNmea(line)) {
                nmeaPorts.add(port)
                val chosen = NmeaPortSelector.choose(nmeaPorts)
                if (chosen != null && chosen != chosenNmeaPort) {
                    if (chosenNmeaPort != null) {
                        retireExternal("port_change")
                    }
                    handler.removeCallbacks(nmeaFlush)
                    nmeaAssemblers.clear()
                    chosenNmeaPort = chosen
                }
            }
            val usePort = chosenNmeaPort ?: continue
            if (port != usePort) continue
            val assembler = nmeaAssemblers.getOrPut(port) { NmeaFixAssembler { SystemClock.elapsedRealtimeNanos() } }
            handleNmeaLine(GnssSource.EXTERNAL, port, assembler, line, arrival)
        }
    }

    private val nmeaFlush = Runnable { flushSelectedNmea() }

    private fun flushSelectedNmea() {
        handler.removeCallbacks(nmeaFlush)
        val source = Live.gnssSource
        val port = when (source) {
            GnssSource.A576_UART -> 2
            GnssSource.EXTERNAL -> {
                if (!usbStarted) return
                chosenNmeaPort ?: return
            }
            GnssSource.PHONE -> return
        }
        val assembler = if (source == GnssSource.A576_UART) a576Session?.fixes else nmeaAssemblers[port]
        if (assembler != null) handleNmeaUpdates(source, port, assembler.flush())
    }

    private fun handleNmeaLine(source: GnssSource, port: Int, assembler: NmeaFixAssembler, line: String, arrival: Long = SystemClock.elapsedRealtimeNanos()) {
        if (source != Live.gnssSource) return
        val updates = assembler.onLine(line, waitForHpr = true, receivedNanos = arrival)
        handleNmeaUpdates(source, port, updates, assembler.pendingSince ?: arrival)
        handler.removeCallbacks(nmeaFlush)
        assembler.pendingDelayMs?.let { handler.postDelayed(nmeaFlush, it) }
    }

    private fun handleNmeaUpdates(source: GnssSource, port: Int, updates: List<NmeaUpdate>, observationNs: Long = SystemClock.elapsedRealtimeNanos()) {
        for (update in updates) {
            if (recordHold && !recordingPaused) nmeaEvidence.observe(update)
            when (update) {
                is NmeaUpdate.Fix -> onExternalFix(update, port, source)
                is NmeaUpdate.NoFix -> {
                    clearPositionSamples("no_fix", observationNs)
                    setGnssStatus(source,
                        if (source == GnssSource.A576_UART) "A576 UART2 · 已收到 NMEA，等待定位" else GnssSourceSettings.noFixStatus())
                }
                NmeaUpdate.Ignored -> Unit
            }
        }
    }

    private fun handleUsbStatus(message: String) {
        if (!usbStarted || !message.startsWith("接收已结束")) return
        if (appliedGnssSource == GnssSource.EXTERNAL) retireExternal("disconnect")
        stopUsbGnss()
        val unplugged = message.contains("USB 已断开") || message.contains("拔出")
        setGnssStatus(GnssSource.EXTERNAL, if (unplugged)
            "外接模块已拔出，未改回手机 GNSS。请重新连接或改选「手机 GNSS」。" else message)
    }

    private var fallbackScheduled = false
    private val gnssFallback = object : Runnable {
        override fun run() {
            fallbackScheduled = false
            if (!remoteHold || destroyed || appliedGnssSource != Live.gnssSource) return
            val gps = latestSamples["phone.gps"] ?: return
            if (GnssValidity.expired(gps, SystemClock.elapsedRealtimeNanos())) return
            val delay = RemoteBridge.publishGnssIfIdle(gps) ?: return
            fallbackScheduled = true
            handler.postDelayed(this, delay)
        }
    }

    private fun onExternalFix(update: NmeaUpdate.Fix, port: Int, source: GnssSource) {
        if (Live.gnssSource != source) return
        val fix = update.fix
        val received = SystemClock.elapsedRealtimeNanos()
        val board = source == GnssSource.A576_UART
        val gps = fix.gpsSample(fix.receivedNanos, board)
        val simulated = Live.emulator || gps.quality.isSimulatedGnss()
        if (!board) {
            expireUsbIfNeeded()
            if (GnssValidity.expired(gps, received)) {
                // A stalled handler must not turn buffered bytes into a fresh observation.
                if (recordHold && !recordingPaused) {
                    try {
                        recordSample(withEnvironment(gps))
                        recordGap(gnssGap(gps.nanos, source, "stale_buffer"))
                    } catch (error: Exception) { fail(error) }
                    trip.markDistanceIncomplete()
                }
                return
            }
            lastUsbFixNs = gps.nanos
            expireUsbIfNeeded()
        }
        if (board) {
            handler.removeCallbacks(a576Idle)
            handler.postDelayed(a576Idle, 3000L)
            a576Session?.let { session ->
                if (!session.receivedFix) {
                    session.receivedFix = true
                    Log.i(A576UartReader.TAG, "First valid NMEA fix on UART2 (simulated=$simulated)")
                }
            }
        }
        if (perfHold || PerformanceController.holdCapture) {
            PerformanceController.onRawGnss(
                sampleTimeNanos = gps.nanos,
                receivedTimeNanos = received,
                utcMillis = fix.utcMillis,
                speedMps = fix.speedMps,
                speedAccuracyMps = null,
                hasSpeed = fix.speedMps != null && !gps.quality.missingNmeaQuality(),
                mock = simulated,
                rawReference = if (board) source.recordingSource else "um982:${UsbSerialPorts.portLabel(port)}",
            )
        }
        hasExternalFix = true
        accept(gps)
        if (remoteHold && !fallbackScheduled) {
            // Let an active IMU send at its usual cadence. A slow or absent IMU
            // cannot indefinitely suppress a new GNSS measurement.
            fallbackScheduled = true
            handler.postDelayed(gnssFallback, 100L)
        }
        update.satelliteSample(source)?.let(::accept)
        setGnssStatus(source, when {
            simulated -> if (board) "A576 UART2 · 模拟定位" else "外接 GNSS · 模拟定位"
            gps.quality.missingNmeaQuality() -> gps.quality.gnssSummary()
            board -> "A576 UART2 · 已定位"
            else -> GnssSourceSettings.locatedStatus(port)
        })
    }

    private fun NmeaUpdate.Fix.satelliteSample(source: GnssSource): Sample? {
        val used = fix.satsUsed?.toDouble()
        val visible = (fix.satsVisible ?: fix.satsUsed)?.toDouble() ?: return null
        val reference = if (source == GnssSource.A576_UART) "a576_uart2_nmea" else "um982_nmea"
        return Sample("phone.satellites", receivedNanos, null, listOf(visible, used), reference)
    }

    private fun recordPendingNmea(source: GnssSource): Boolean {
        if (source != appliedGnssSource) {
            trip.markDistanceIncomplete()
            return false
        }
        val assembler = when (source) {
            GnssSource.PHONE -> return false
            GnssSource.EXTERNAL -> chosenNmeaPort?.let(nmeaAssemblers::get)
            GnssSource.A576_UART -> a576Session?.fixes
        }
        val pending = assembler?.pendingFix() ?: return false
        if (pending.receivedNanos < recordingSegmentStartedNs) return false
        nmeaEvidence.observe(pending)
        val position = pending.fix.gpsSample(pending.receivedNanos, source == GnssSource.A576_UART)
        recordSample(withEnvironment(attitudeContext(position, phoneGnss = false)))
        recordSample(withEnvironment(position))
        pending.satelliteSample(source)?.let { recordSample(withEnvironment(it)) }
        return true
    }

    private fun tearDownListeners() {
        LaunchCalibration.cancel()
        if (!listenersUp) return
        if (appliedGnssSource != GnssSource.PHONE) clearPositionSamples("release")
        stopUsbGnss()
        stopA576Gnss()
        runCatching { locations.unregisterGnssStatusCallback(satelliteCallback) }
        runCatching { sensors.unregisterListener(this) }
        runCatching { locations.removeUpdates(this) }
        listenersUp = false
        gpsUp = false
        wake?.let { if (it.isHeld) it.release() }
        wake = null
    }

    private fun startRecordingSession() {
        if (writer != null) {
            RecordingStateMachine.tryTransition(RecordingState.RECORDING)
            return
        }
        RecordingStateMachine.tryTransition(RecordingState.INITIALIZING)
        Live.samples = emptyMap()
        Live.rates = emptyMap()
        latestSamples.clear()
        Live.remoteSamples = emptyMap()
        latestRates.clear()
        lastUiPostNanos = 0L
        Live.track = emptyList()
        recordingSegmentStartedNs = SystemClock.elapsedRealtimeNanos()
        Live.startedNanos = recordingSegmentStartedNs
        trip.reset()
        nmeaEvidence = NmeaRecordingEvidence(Live.gnssSource != GnssSource.PHONE)
        sequence = 0L
        rates.clear()
        folder = File(sessionsRoot, java.util.UUID.randomUUID().toString()).also {
            Live.activeSession = it
            check(it.mkdirs()) { "无法创建记录目录" }
        }
        PerformanceController.bindCaptureSession(folder!!.name)
        File(folder, "metadata.json").writeText(
            JSONObject()
                .put("schema", 1)
                .put("vehicleEstimator", JSONObject()
                    .put("version", VehicleAttitudeEstimator.VERSION)
                    .put("frame", "fixed FLU=deviceY,-deviceX,deviceZ; wxyz vehicle-to-local-level; arbitrary yaw; ZYX Euler degrees")
                    .put("parameters", JSONObject()
                        .put("gravityMps2",9.80665).put("gainPerSecond",1.0)
                        .put("normRejectMps2",0.3).put("innovationRejectDegrees",3.0)
                        .put("jerkRejectMps3",5.0).put("rejectHoldSeconds",1.0)
                        .put("weightRecoverySeconds",1.0).put("maxGyroGapSeconds",0.2)
                        .put("maxAccelAgeSeconds",0.1).put("gyroSaturationRadS",30.0)
                        .put("maxGnssAgeSeconds",1.5).put("gnssMotionMps2",0.15)
                        .put("courseMinSpeedMps",2.0).put("courseMaxAccuracyDegrees",10.0)
                        .put("speedMaxAccuracyMps",0.3).put("parkMaxSpeedMps",0.2)
                        .put("parkSeconds",3.0).put("parkMinSamples",100)
                        .put("turnRiskRadS",0.03))
                    .put("quantitativeCompensation",false)
                    .put("antennaLeverArmMeters",JSONObject.NULL)
                    .put("recompute", "requires complete raw history including parked calibration and estimate.context; source code version fixes parameters"))
                .put("sessionId", folder!!.name)
                .put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
                .put("startedUtcMs", System.currentTimeMillis())
                .put("requestedImuPeriodUs", 10000)
                .put("pressureUnit", "mbar (hPa)")
                .put("requestedPressurePeriodUs", 200000)
                .put("attitude", "phone.attitude: pitch X, roll Y, azimuth -Z, heading accuracy; degrees; Android getOrientation natural device axes; magnetic north; derived TYPE_ROTATION_VECTOR")
                .put("rotationVector", "phone.rotation_vector: x*sin(theta/2), y*sin(theta/2), z*sin(theta/2), cos(theta/2), heading accuracy radians (negative unavailable); raw Android values")
                .put("vehicleFrame", "X=device Y (top/forward), Y=-device X (left), Z=device Z (screen outward/up); CSV/phone.* raw with gravity; Dashboard accel shows gravity-removed linear via rotation vector; mountZero rotates live display into calibrated vehicle axes")
                .put("vehicleAttitude", "vehicle.attitude: roll X, pitch Y, yaw Z degrees; right-handed; roll positive left side up, pitch positive nose down, yaw positive left from magnetic north; Euler singularity at pitch +/-90 deg")
                .put("nmeaQuality", "v5=RMC course over ground; quality has UTC time-of-day ns, position and motion sources, HPR baseline deg/QF/age ns (exact epoch, max age 250 ms); - means unavailable")
                .put("gpsValues", "v1 lat, v2 lon, v3 alt, v4 speed m/s, v5 bearing, v6 horiz accuracy m, v7 vertical accuracy m, v8 speed accuracy m/s (API26+ when hasSpeedAccuracy)")
                .put("status", "incomplete")
                .put("gnssSource", Live.gnssSource.recordingSource)
                .put("environment", if (Live.emulator) "emulator_simulated" else "device_unverified")
                .put("imuFrame", "Android device XYZ; acceleration includes gravity")
                .toString(2),
        )
        val recordingFolder = folder!!
        writer = SessionCsvWriter(
            File(recordingFolder, "samples.csv").bufferedWriter(),
            availableSpace = { filesDir.usableSpace },
            onFailure = { error -> handler.post { if (folder == recordingFolder) fail(error) } },
        )
        check(RecordingStateMachine.recordingOpened(folder!!.name, System.currentTimeMillis())) {
            "无法进入录制状态：${RecordingStateMachine.snapshot()}"
        }
        recordingPaused = false
        main.post { Live.running = true; Live.recordingPaused = false; Live.tripMovingNs = 0L; Live.tripDistanceM = 0.0 }
    }

    private fun stopRecordingSession() {
        val stoppedNs = SystemClock.elapsedRealtimeNanos()
        val endedUtc = System.currentTimeMillis()
        LaunchCalibration.cancel()
        if (!destroyed) {
            RecordingStateMachine.tryTransition(RecordingState.STOPPING)
            RecordingStateMachine.tryTransition(RecordingState.SAVING)
        }
        val dir = folder
        if (dir == null) {
            recordHold = false
            recordingPaused = false
            if (!destroyed) finishRecording(Result.success(RecordingFinalization.Outcome.NO_SESSION))
            return
        }
        val zeroSnapshot = Live.mountZero
        val source = Live.gnssSource
        try {
            val activeWriter = checkNotNull(writer) { "未找到记录写入器，已保留记录目录" }
            if (!recordingPaused) recordPendingNmea(source)
            val startedNs = Live.startedNanos
            val tripSnapshot = nmeaEvidence.protectRecording(trip.snapshot(stoppedNs - startedNs, startedNs))
            val motionIncomplete = nmeaEvidence.incomplete
            savingRecording = true
            RecordingFinalization.closeAsync(
                executor = finalizationExecutor,
                sessionsRoot = sessionsRoot,
                session = dir,
                writer = activeWriter,
                trip = tripSnapshot,
                endedUtcMs = endedUtc,
                recordedRows = sequence,
                updateMetadata = { meta ->
                    if (motionIncomplete) meta.put("nmeaMotionIncomplete", true)
                    meta.put("mountZeroEnabled", zeroSnapshot.enabled)
                    if (zeroSnapshot.enabled) {
                        zeroSnapshot.basis?.let { b ->
                            fun vector(v: V3) = org.json.JSONArray(listOf(v.x, v.y, v.z))
                            meta.put("finalMountBasis", org.json.JSONArray(listOf(vector(b.forward), vector(b.left), vector(b.up))))
                        }
                        meta.put("mountZeroAccel", org.json.JSONArray(zeroSnapshot.accel))
                        meta.put("mountZeroGyro", org.json.JSONArray(zeroSnapshot.gyro))
                        meta.put("mountZeroAttitude", org.json.JSONArray(zeroSnapshot.attitude))
                        meta.put("mountZeroAtElapsedNanos", zeroSnapshot.zeroedAtElapsedNanos)
                        meta.put(
                            "mountZeroNote",
                            "mountZero rotates live display into calibrated vehicle axes. samples.csv phone.* and vehicle.* remain raw (accel includes gravity).",
                        )
                    }
                    meta.put("gnssSource", source.recordingSource)
                    val startedUtc = meta.optLong("startedUtcMs", endedUtc)
                    if (meta.optString("displayName").isBlank()) {
                        val label = java.text.SimpleDateFormat("yyyy-MM-dd  HH:mm:ss", java.util.Locale.getDefault())
                            .format(java.util.Date(startedUtc))
                        meta.put("displayName", label)
                    }
                },
            ) { result ->
                clearActiveSession(dir)
                if (!destroyed) handler.post { if (!destroyed) finishRecording(result) }
            }
            writer = null
            folder = null
            recordHold = false
            recordingPaused = false
            main.post {
                if (!destroyed) {
                    Live.recordingPaused = false
                    Live.status = "正在保存记录"
                }
            }
        } catch (e: Exception) {
            savingRecording = false
            fail(e)
        }
    }

    private fun finishRecording(result: Result<RecordingFinalization.Outcome>) {
        savingRecording = false
        val outcome = result.getOrElse {
            fail(it)
            return
        }
        RecordingStateMachine.markSession(null, null)
        main.post {
            Live.running = false
            Live.recordingPaused = false
            Live.tripMovingNs = 0L
            Live.tripDistanceM = 0.0
        }
        if (!perfHold) PerformanceController.bindCaptureSession(null)
        settleReleasedClients(outcome)
    }

    private fun fail(e: Throwable) {
        if (!destroyed) RecordingStateMachine.force(RecordingState.ERROR, "${e.javaClass.simpleName}: ${e.message}")
        val failedWriter = writer
        val failedFolder = folder
        writer = null
        folder = null
        recordHold = false
        // Also clean up while the preview Activity remains bound to this service.
        runCatching { failedWriter?.close() }
        failedFolder?.let {
            RecordingFinalization.markIncomplete(sessionsRoot, it, e)
            clearActiveSession(it)
        }
        if (destroyed) return
        if (!savingRecording) Live.activeSession = null
        RecordingStateMachine.markSession(null, null)
        main.post {
            Live.running = false; Live.recordingPaused = false
            Live.status = "采集失败：${e.javaClass.simpleName}: ${e.message}"
        }
        perfHold = false
        remoteHold = false
        externalGnssHold = false
        tearDownListeners()
        stopSelf()
    }

    private fun clearActiveSession(session: File) {
        main.post { if (Live.activeSession == session) Live.activeSession = null }
    }

    private val attitudePipeline = AttitudePipeline()

    private fun attitudeContext(sample: Sample, phoneGnss: Boolean): Sample = Sample(
        "estimate.context", sample.nanos, null,
        listOf(Live.attitudeCalibrationRequest.toDouble(), if (phoneGnss) 1.0 else 0.0),
        "${VehicleAttitudeEstimator.VERSION};${sample.source};fixed_FLU",
    )

    private fun withEnvironment(sample: Sample): Sample =
        if (Live.emulator) sample.copy(quality = "SIMULATED_${sample.quality}") else sample

    private fun recordSample(sample: Sample) {
        if (sample.nanos < recordingSegmentStartedNs) return
        val activeWriter = writer ?: return
        activeWriter.append(sample, ++sequence, SystemClock.elapsedRealtimeNanos())
        if (sample.source == "phone.gps") {
            val lat = sample.values.getOrNull(0)
            val lon = sample.values.getOrNull(1)
            trip.onFix(sample.nanos, sample.values.getOrNull(3),
                positionValid = lat != null && lat in -90.0..90.0 && lon != null && lon in -180.0..180.0)
        }
    }

    private fun accept(sample: Sample) {
        if (!sample.source.startsWith("estimate.")) {
            val phoneGnss = Live.gnssSource == GnssSource.PHONE
            if (sample.source == "phone.accel" || sample.source == "phone.gyro" || sample.source == "phone.gps") {
                accept(attitudeContext(sample, phoneGnss))
            }
            attitudePipeline.observe(sample, Live.attitudeCalibrationRequest, phoneGnss).forEach { accept(it) }
        }
        try {
            val labeled = withEnvironment(sample)
            if (recordHold && !recordingPaused) recordSample(labeled)
            val rate = rates.getOrPut(sample.source) { Rate() }.update(sample.nanos)
            latestSamples[sample.source] = labeled
            if (remoteHold) {
                // Drive WS off IMU callbacks; GNSS only refreshes fields / map.
                if (sample.source == "vehicle.accel" ||
                    sample.source == "phone.accel" ||
                    sample.source == "vehicle.gyro" ||
                    sample.source == "phone.gyro"
                ) {
                    if (lastUsbFixNs?.let { SystemClock.elapsedRealtimeNanos() - it >= GnssValidity.USB_NS } == true)
                        expireUsbIfNeeded()
                    RemoteBridge.onImuSample(latestSamples)
                }
            }
            if (recordHold || previewVisible) LaunchCalibration.observe(sample,latestSamples)
            if (sample.source == "phone.gps") {
                val lat = sample.values.getOrNull(0)
                val lon = sample.values.getOrNull(1)
                if (lat != null && lon != null) {
                    val point = TrackPoint(lat, lon, sample.nanos)
                    main.post { Live.track = (Live.track + point).takeLast(10000) }
                }
            }
            latestRates[sample.source] = rate
            // Publish every GNSS fix; other sensors refresh at up to 20 Hz.
            val now = SystemClock.elapsedRealtimeNanos()
            if (sample.source == "phone.gps" || now - lastUiPostNanos >= 50_000_000L) {
                lastUiPostNanos = now
                val sampleSnapshot = latestSamples.toMap()
                if (remoteHold) Live.remoteSamples = sampleSnapshot
                val rateSnapshot = latestRates.toMap()
                val tripSnap = trip.snapshot(0L)
                main.post {
                    Live.samples = sampleSnapshot
                    Live.rates = rateSnapshot
                    if (recordHold) {
                        Live.tripMovingNs = tripSnap.movingDurationNs
                        Live.tripDistanceM = tripSnap.distanceMeters
                    }
                }
            }
        } catch (e: Exception) {
            fail(e)
        }
    }

    override fun onSensorChanged(e: SensorEvent) {
        if (e.sensor.type == Sensor.TYPE_PRESSURE) {
            val pressure = e.values.firstOrNull()?.toDouble()
            if (pressure != null && pressure.isFinite() && pressure > 0) {
                accept(Sample("phone.pressure", e.timestamp, null, listOf(pressure), "mbar_accuracy_${e.accuracy}"))
            }
            return
        }
        if (e.sensor.type == Sensor.TYPE_ROTATION_VECTOR) {
            accept(Sample("phone.rotation_vector", e.timestamp, null, e.values.take(5).map { it.toDouble() }, "accuracy_${e.accuracy}"))
            val matrix = FloatArray(9)
            val angles = FloatArray(3)
            SensorManager.getRotationMatrixFromVector(matrix, e.values)
            SensorManager.getOrientation(matrix, angles)
            accept(Sample("vehicle.attitude", e.timestamp, null, vehicleAttitude(matrix), "derived_rotation_vector_magnetic_north_accuracy_${e.accuracy}"))
            accept(
                Sample(
                    "phone.attitude",
                    e.timestamp,
                    null,
                    attitudeDegrees(angles[0].toDouble(), angles[1].toDouble(), angles[2].toDouble()) +
                        listOf(e.values.getOrNull(4)?.takeIf { it >= 0f }?.let { Math.toDegrees(it.toDouble()) }),
                    "derived_rotation_vector_magnetic_north_accuracy_${e.accuracy}",
                ),
            )
        } else {
            val source = when (e.sensor.type) {
                Sensor.TYPE_ACCELEROMETER -> "phone.accel"
                Sensor.TYPE_GYROSCOPE -> "phone.gyro"
                else -> return
            }
            accept(Sample(source, e.timestamp, null, e.values.take(3).map { it.toDouble() }, "accuracy_${e.accuracy}"))
            accept(
                Sample(
                    source.replace("phone.", "vehicle."),
                    e.timestamp,
                    null,
                    vehicleAxes(e.values.take(3).map { it.toDouble() }),
                    "transformed_device_axes_accuracy_${e.accuracy}",
                ),
            )
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    override fun onLocationChanged(l: Location) {
        if (Live.gnssSource != GnssSource.PHONE) return
        val received = SystemClock.elapsedRealtimeNanos()
        val speedAccuracy = if (Build.VERSION.SDK_INT >= 26 && l.hasSpeedAccuracy()) {
            l.speedAccuracyMetersPerSecond.toDouble()
        } else null
        val hasSpeed = l.hasSpeed()
        val speed = if (hasSpeed) l.speed.toDouble() else null
        // Feed performance engine BEFORE UI throttle — raw GNSS path.
        if (perfHold || PerformanceController.holdCapture) {
            PerformanceController.onRawGnss(
                sampleTimeNanos = l.elapsedRealtimeNanos,
                receivedTimeNanos = received,
                utcMillis = l.time,
                speedMps = speed,
                speedAccuracyMps = speedAccuracy,
                hasSpeed = hasSpeed,
                mock = l.isFromMockProvider,
                rawReference = "provider=${l.provider}",
            )
        }
        accept(
            Sample(
                "phone.gps",
                l.elapsedRealtimeNanos,
                l.time,
                listOf(
                    l.latitude,
                    l.longitude,
                    if (l.hasAltitude()) l.altitude else null,
                    speed,
                    if (l.hasBearing()) l.bearing.toDouble() else null,
                    if (l.hasAccuracy()) l.accuracy.toDouble() else null,
                    if (l.hasVerticalAccuracy()) l.verticalAccuracyMeters.toDouble() else null,
                    speedAccuracy,
                    if (l.hasBearingAccuracy()) l.bearingAccuracyDegrees.toDouble() else null,
                ),
                if (l.isFromMockProvider) "MOCK" else "provider_reported",
            ),
        )
    }

    override fun onProviderDisabled(provider: String) {
        if (recordHold && Live.gnssSource == GnssSource.PHONE) trip.markDistanceIncomplete()
        main.post { Live.status = statusText() + "；GNSS 已关闭" }
    }

    override fun onProviderEnabled(provider: String) {
        main.post { Live.status = statusText() + "；GNSS 已开启" }
    }

    override fun onDestroy() {
        destroyed = true
        runCatching { unregisterReceiver(usbReceiver) }
        handler.post {
            try {
                if (recordHold) stopRecordingSession()
                externalGnssHold = false
                tearDownListeners()
                a576Reader.close()
            } finally {
                finalizationExecutor.shutdown()
                thread.quitSafely()
            }
        }
        Live.running = false; Live.recordingPaused = false
        Live.serviceAlive = false
        RecordingStateMachine.force(RecordingState.IDLE)
        super.onDestroy()
    }

    companion object {
        const val EXTRA_ACTION = "cmts.capture.action"
        const val EXTRA_CLIENT = "cmts.capture.client"
        const val ACTION_ACQUIRE = "acquire"
        const val ACTION_RELEASE = "release"
        const val CLIENT_RECORD = "record"
        const val CLIENT_PERF = "perf"
        /** Remote WS subscriber hold: sensors on, no session CSV. */
        const val CLIENT_REMOTE = "remote"
        /** Keeps the external GNSS reader alive without a recording session. */
        const val CLIENT_EXTERNAL_GNSS = "usb_gnss"

        fun acquireIntent(context: android.content.Context, client: String): Intent =
            Intent(context, CaptureService::class.java)
                .putExtra(EXTRA_ACTION, ACTION_ACQUIRE)
                .putExtra(EXTRA_CLIENT, client)

        fun releaseIntent(context: android.content.Context, client: String): Intent =
            Intent(context, CaptureService::class.java)
                .putExtra(EXTRA_ACTION, ACTION_RELEASE)
                .putExtra(EXTRA_CLIENT, client)
    }
}





