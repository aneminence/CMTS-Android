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
    private var writer: SessionCsvWriter? = null
    private var folder: File? = null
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
            clearPositionSamples()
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
    private val usbListener = object : UsbByteListener {
        override fun onBytes(port: Int, data: ByteArray) {
            handler.post {
                if (usbStarted && Live.gnssSource == GnssSource.EXTERNAL) handleUsbBytes(port, data)
            }
        }
        override fun onCounts(counts: LongArray) = Unit
        override fun onStatus(message: String) {
            handler.post { handleUsbStatus(message) }
        }
    }
    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            @Suppress("DEPRECATION")
            val device = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
            when (intent.action) {
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    if (device != null && device.deviceName == UsbSerialHub.deviceName()) {
                        handler.post {
                            usbStarted = false
                            main.post {
                                if (Live.gnssSource == GnssSource.EXTERNAL) {
                                    Live.gnssStatus = "外接模块已拔出，未改回手机 GNSS。请重新连接或改选「手机 GNSS」。"
                                }
                            }
                        }
                    }
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    if (Live.gnssSource == GnssSource.EXTERNAL && externalGnssHold) {
                        handler.post {
                            usbStarted = false
                            startUsbGnss()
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
                if (!recordHold) RecordingStateMachine.tryTransition(RecordingState.INITIALIZING)
            }
            CLIENT_EXTERNAL_GNSS -> {
                externalGnssHold = true
            }
            else -> {
                if (recordHold) return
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
            if (!recordHold && (remoteHold || perfHold || previewVisible || externalGnssHold)) {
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
        var discarded = false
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
                applyLocationSource()
            }
            else -> {
                if (recordHold) discarded = stopRecordingSession()
                recordHold = false
                if (RecordingStateMachine.snapshot() == RecordingState.ERROR) return
            }
        }
        main.post { Live.status = if (discarded) "轨迹过短，未记录" else statusText() }
        if (!recordHold && !perfHold && !remoteHold && !externalGnssHold) {
            wake?.let { if (it.isHeld) it.release() }
            wake = null
            if (!previewVisible) {
                tearDownListeners()
                RecordingStateMachine.tryTransition(RecordingState.IDLE)
            } else {
                RecordingStateMachine.tryTransition(RecordingState.READY)
            }
            if (!previewVisible) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            } else {
                // Keep process for preview bind; drop FGS if nothing held
                stopForeground(STOP_FOREGROUND_REMOVE)
            }
        } else {
            if (!recordHold) RecordingStateMachine.tryTransition(RecordingState.READY)
            ensureForeground()
        }
    }

    private fun statusText(): String = buildString {
        when {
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
            clearPositionSamples()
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

    private fun clearPositionSamples() {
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
                    stopA576Gnss()
                    clearPositionSamples()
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
        UsbSerialHub.addListener(usbListener)
        val ok = UsbSerialHub.acquire(
            application,
            UsbHubOwner.GNSS,
            device,
            baud = 115200,
            assertDtr = false,
            saveDir = null,
        )
        if (!ok) {
            UsbSerialHub.removeListener(usbListener)
            return
        }
        usbStarted = true
        main.post { Live.gnssStatus = GnssSourceSettings.connectedWaitingNmea() }
        handler.removeCallbacks(nmeaWait)
        handler.postDelayed(nmeaWait, 8_000L)
    }

    private fun stopUsbGnss() {
        handler.removeCallbacks(nmeaWait)
        if (chosenNmeaPort != null) handler.removeCallbacks(nmeaFlush)
        UsbSerialHub.removeListener(usbListener)
        UsbSerialHub.release(UsbHubOwner.GNSS)
        usbStarted = false
        chosenNmeaPort = null
        nmeaPorts.clear()
        nmeaBuffers.clear()
        nmeaAssemblers.clear()
    }

    private fun handleUsbBytes(port: Int, data: ByteArray) {
        val lines = nmeaBuffers.getOrPut(port) { NmeaLineBuffer() }.append(data)
        for (line in lines) {
            if (NmeaParser.looksLikeNmea(line)) {
                nmeaPorts.add(port)
                val chosen = NmeaPortSelector.choose(nmeaPorts)
                if (chosen != null && chosen != chosenNmeaPort) {
                    handler.removeCallbacks(nmeaFlush)
                    nmeaAssemblers.clear()
                    chosenNmeaPort = chosen
                }
            }
            val usePort = chosenNmeaPort ?: continue
            if (port != usePort) continue
            val assembler = nmeaAssemblers.getOrPut(port) { NmeaFixAssembler { SystemClock.elapsedRealtimeNanos() } }
            handleNmeaLine(GnssSource.EXTERNAL, port, assembler, line)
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

    private fun handleNmeaLine(source: GnssSource, port: Int, assembler: NmeaFixAssembler, line: String) {
        if (source != Live.gnssSource) return
        handleNmeaUpdates(source, port, assembler.onLine(line, waitForHpr = true))
        handler.removeCallbacks(nmeaFlush)
        assembler.pendingDelayMs?.let { handler.postDelayed(nmeaFlush, it) }
    }

    private fun handleNmeaUpdates(source: GnssSource, port: Int, updates: List<NmeaUpdate>) {
        for (update in updates) {
            if (recordHold && !recordingPaused) nmeaEvidence.observe(update)
            when (update) {
                is NmeaUpdate.Fix -> onExternalFix(update.fix, port, source)
                is NmeaUpdate.NoFix -> {
                    if (recordHold && !recordingPaused) trip.onFix(SystemClock.elapsedRealtimeNanos(), null)
                    clearPositionSamples()
                    setGnssStatus(source,
                        if (source == GnssSource.A576_UART) "A576 UART2 · 已收到 NMEA，等待定位" else GnssSourceSettings.noFixStatus())
                }
                NmeaUpdate.Ignored -> Unit
            }
        }
    }

    private fun handleUsbStatus(message: String) {
        if (!message.startsWith("接收已结束")) return
        usbStarted = false
        if (Live.gnssSource == GnssSource.EXTERNAL) {
            val unplugged = message.contains("USB 已断开") || message.contains("拔出")
            main.post {
                Live.gnssStatus = if (unplugged) {
                    "外接模块已拔出，未改回手机 GNSS。请重新连接或改选「手机 GNSS」。"
                } else {
                    message
                }
            }
        }
    }

    private fun onExternalFix(fix: NmeaFix, port: Int, source: GnssSource = GnssSource.EXTERNAL) {
        if (Live.gnssSource != source) return
        val received = SystemClock.elapsedRealtimeNanos()
        val board = source == GnssSource.A576_UART
        val gps = fix.gpsSample(fix.receivedNanos, board)
        val simulated = Live.emulator || gps.quality.isSimulatedGnss()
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
        accept(gps)
        val used = fix.satsUsed?.toDouble()
        val visible = (fix.satsVisible ?: fix.satsUsed)?.toDouble()
        if (used != null || visible != null) {
            val reference = if (board) "a576_uart2_nmea" else "um982_nmea"
            accept(Sample("phone.satellites", received, null, listOf(visible, used), reference))
        }
        setGnssStatus(source, when {
            simulated -> if (board) "A576 UART2 · 模拟定位" else "外接 GNSS · 模拟定位"
            gps.quality.missingNmeaQuality() -> gps.quality.gnssSummary()
            board -> "A576 UART2 · 已定位"
            else -> GnssSourceSettings.locatedStatus(port)
        })
    }

    private fun tearDownListeners() {
        LaunchCalibration.cancel()
        if (!listenersUp) return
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
        if (Live.running) {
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
        Live.startedNanos = SystemClock.elapsedRealtimeNanos()
        trip.reset()
        nmeaEvidence = NmeaRecordingEvidence(Live.gnssSource != GnssSource.PHONE)
        sequence = 0L
        rates.clear()
        folder = File(filesDir, "sessions/${java.util.UUID.randomUUID()}").also {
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

    private fun stopRecordingSession(): Boolean {
        flushSelectedNmea()
        if (RecordingStateMachine.snapshot() == RecordingState.ERROR) return false
        recordingPaused = false
        LaunchCalibration.cancel()
        RecordingStateMachine.tryTransition(RecordingState.STOPPING)
        RecordingStateMachine.tryTransition(RecordingState.SAVING)
        val zeroSnapshot = Live.mountZero
        var discarded = false
        try {
            writer?.close()
            writer = null
            folder?.let { dir ->
                val recNs = (SystemClock.elapsedRealtimeNanos() - Live.startedNanos).coerceAtLeast(0L)
                val tripSnap = trip.snapshot(recNs)
                if (nmeaEvidence.canDiscard(tripSnap.distanceMeters)) {
                    val sessionsRoot = File(filesDir, "sessions").canonicalFile
                    if (dir.canonicalFile.parentFile == sessionsRoot) dir.deleteRecursively()
                    discarded = true
                } else {
                    val metaFile = File(dir, "metadata.json")
                    if (metaFile.exists()) {
                        val meta = JSONObject(metaFile.readText())
                        meta.put("mountZeroEnabled", zeroSnapshot.enabled)
                        if (zeroSnapshot.enabled) {
                            zeroSnapshot.basis?.let { b ->
                                fun vector(v: V3) = org.json.JSONArray(listOf(v.x,v.y,v.z))
                                meta.put("finalMountBasis", org.json.JSONArray(listOf(vector(b.forward),vector(b.left),vector(b.up))))
                            }
                            meta.put("mountZeroAccel", org.json.JSONArray(zeroSnapshot.accel))
                            meta.put("mountZeroGyro", org.json.JSONArray(zeroSnapshot.gyro))
                            meta.put("mountZeroAttitude", org.json.JSONArray(zeroSnapshot.attitude))
                            meta.put("mountZeroAtElapsedNanos", zeroSnapshot.zeroedAtElapsedNanos)
                            meta.put(
                                "mountZeroNote",
                                "mountZero rotates live display into calibrated vehicle axes; Dashboard accel uses gravity removal from rotation vector/attitude. samples.csv phone.* and vehicle.* remain raw (accel includes gravity).",
                            )
                        }
                        meta.put("gnssSource", Live.gnssSource.recordingSource)
                        val endedUtc = System.currentTimeMillis()
                        meta.put("endedUtcMs", endedUtc)
                        val startedUtc = meta.optLong("startedUtcMs", endedUtc)
                        meta.put("recordingDurationNs", tripSnap.recordingDurationNs)
                        meta.put("movingDurationNs", tripSnap.movingDurationNs)
                        meta.put("distanceMeters", tripSnap.distanceMeters)
                        meta.put("tripMetricsVersion", TripMetrics.VERSION)
                        if (nmeaEvidence.incomplete) meta.put("nmeaMotionIncomplete", true)
                        meta.put("movingSpeedThresholdKmh", TripMetrics.MOVING_SPEED_THRESHOLD_KMH)
                        if (meta.optString("displayName").isBlank()) {
                            val label = java.text.SimpleDateFormat("yyyy-MM-dd  HH:mm:ss", java.util.Locale.getDefault())
                                .format(java.util.Date(startedUtc))
                            meta.put("displayName", label)
                        }
                        meta.put("status", "closed")
                        metaFile.writeText(meta.toString(2))
                    }
                    // Publish completion only after every row and metadata have been saved.
                    File(dir, "closed.marker").writeText("${System.currentTimeMillis()}")
                }
            }
        } catch (e: Exception) {
            fail(e)
            return false
        }
        run {
            Live.activeSession = null
            folder = null
            RecordingStateMachine.markSession(null, null)
            val next = if (perfHold || remoteHold || previewVisible || externalGnssHold) RecordingState.READY else RecordingState.IDLE
            RecordingStateMachine.tryTransition(next)
            main.post {
                Live.running = false
                Live.recordingPaused = false
                Live.tripMovingNs = 0L
                Live.tripDistanceM = 0.0
                if (discarded) Live.status = "轨迹过短，未记录"
            }
            if (!perfHold) PerformanceController.bindCaptureSession(null)
        }
        return discarded
    }

    private fun fail(e: Exception) {
        RecordingStateMachine.force(RecordingState.ERROR, "${e.javaClass.simpleName}: ${e.message}")
        val failedWriter = writer
        val failedFolder = folder
        writer = null
        folder = null
        recordHold = false
        // Also clean up while the preview Activity remains bound to this service.
        runCatching { failedWriter?.close() }
        failedFolder?.let { dir -> runCatching {
            File(dir, "closed.marker").delete()
            val metaFile = File(dir, "metadata.json")
            val meta = if (metaFile.exists()) JSONObject(metaFile.readText()) else JSONObject()
            meta.put("status", "incomplete").put("error", "${e.javaClass.simpleName}: ${e.message}")
            metaFile.writeText(meta.toString(2))
        } }
        Live.activeSession = null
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

    private val attitudePipeline = AttitudePipeline()
    private fun accept(sample: Sample) {
        if (!sample.source.startsWith("estimate.")) {
            if (sample.source == "phone.accel" || sample.source == "phone.gyro" || sample.source == "phone.gps") {
                accept(Sample("estimate.context", sample.nanos, null,
                    listOf(Live.attitudeCalibrationRequest.toDouble(), if (Live.gnssSource == GnssSource.PHONE) 1.0 else 0.0),
                    "${VehicleAttitudeEstimator.VERSION};${sample.source};fixed_FLU"))
            }
            attitudePipeline.observe(sample, Live.attitudeCalibrationRequest, Live.gnssSource == GnssSource.PHONE).forEach { accept(it) }
        }
        try {
            val labeled = if (Live.emulator) sample.copy(quality = "SIMULATED_${sample.quality}") else sample
            if (recordHold && !recordingPaused) {
                writer?.append(labeled, ++sequence, SystemClock.elapsedRealtimeNanos())
            }
            val rate = rates.getOrPut(sample.source) { Rate() }.update(sample.nanos)
            latestSamples[sample.source] = labeled
            if (remoteHold) {
                // Drive WS off IMU callbacks; GNSS only refreshes fields / map.
                if (sample.source == "vehicle.accel" ||
                    sample.source == "phone.accel" ||
                    sample.source == "vehicle.gyro" ||
                    sample.source == "phone.gyro"
                ) {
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
                if (recordHold && !recordingPaused) {
                    trip.onFix(sample.nanos, sample.values.getOrNull(3))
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
        main.post { Live.status = statusText() + "；GNSS 已关闭" }
    }

    override fun onProviderEnabled(provider: String) {
        main.post { Live.status = statusText() + "；GNSS 已开启" }
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(usbReceiver) }
        handler.post {
            if (recordHold) stopRecordingSession()
            externalGnssHold = false
            tearDownListeners()
            a576Reader.close()
            thread.quitSafely()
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





