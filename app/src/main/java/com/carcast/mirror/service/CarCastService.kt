package com.carcast.mirror.service

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.util.Log
import android.view.Surface
import androidx.core.app.NotificationCompat
import com.carcast.mirror.CarCastApplication
import com.carcast.mirror.MainActivity
import com.carcast.mirror.R
import com.carcast.mirror.engine.NetworkInfoState
import com.carcast.mirror.engine.NetworkManager
import com.carcast.mirror.engine.airplay.AirPlayDebugLogger
import com.carcast.mirror.engine.airplay.AirPlayEngine
import com.carcast.mirror.engine.airplay.AirPlayStreamListener
import com.carcast.mirror.engine.discovery.CarCastDiscoveryAdvertiser
import com.carcast.mirror.engine.androidcast.AndroidCastListener
import com.carcast.mirror.engine.androidcast.AndroidCastServer
import com.carcast.mirror.engine.androidcast.CastProtocol
import com.carcast.mirror.engine.decoder.HardwareVideoDecoder
import com.carcast.mirror.engine.decoder.LowLatencyAudioTrack
import com.carcast.mirror.model.AspectRatioMode
import com.carcast.mirror.model.ConnectedClient
import com.carcast.mirror.model.ConnectionStatus
import com.carcast.mirror.model.DeviceType
import com.carcast.mirror.model.DisplayConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

data class AndroidReceiverDiagnostics(
    val senderConnected: Boolean = false,
    val senderIp: String = "",
    val framesReceived: Long = 0L,
    val framesRendered: Long = 0L,
    val fps: Int = 0,
    val captureFps: Int = 0,
    val encodedFps: Int = 0,
    val videoBitrateMbps: Float = 0f,
    val encodeTimeMs: Float = 0f,
    val decodeTimeMs: Float = 0f,
    val networkRttMs: Float = 0f,
    val senderQueueSize: Int = 0,
    val receiverQueueSize: Int = 0,
    val droppedFrames: Long = 0L,
    val senderDroppedFrames: Long = 0L,
    val receiverDroppedFrames: Long = 0L,
    val estimatedE2eLatencyMs: Float = 0f,
    val encoderName: String = "",
    val decoderName: String = "",
    val qualityProfileLabel: String = "",
    val decoderInitialized: Boolean = false,
    val renderingStarted: Boolean = false,
    val streamWidth: Int = 1280,
    val streamHeight: Int = 720,
    val audioPacketsReceived: Long = 0L,
    val audioBytesReceived: Long = 0L,
    val audioActive: Boolean = false,
    val lastError: String? = null
)

class CarCastService : Service(), AirPlayStreamListener, AndroidCastListener {

    companion object {
        private const val TAG = "CarCast_Service"
        private const val NOTIFICATION_ID = 1001
        const val ACTION_START_RECEIVER = "com.carcast.mirror.ACTION_START"
        const val ACTION_STOP_RECEIVER = "com.carcast.mirror.ACTION_STOP"

        var instance: CarCastService? = null
            private set
    }

    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    // Engines
    private lateinit var networkManager: NetworkManager
    private var airplayEngine: AirPlayEngine? = null
    private var androidCastServer: AndroidCastServer? = null
    private var discoveryAdvertiser: CarCastDiscoveryAdvertiser? = null
    val videoDecoder = HardwareVideoDecoder()
    val audioTrack by lazy { LowLatencyAudioTrack(this) }

    // Observables
    private val _connectionStatus = MutableStateFlow(ConnectionStatus.IDLE)
    val connectionStatus: StateFlow<ConnectionStatus> = _connectionStatus.asStateFlow()

    private val _connectedClient = MutableStateFlow<ConnectedClient?>(null)
    val connectedClient: StateFlow<ConnectedClient?> = _connectedClient.asStateFlow()

    private val _displayConfig = MutableStateFlow(DisplayConfig())
    val displayConfig: StateFlow<DisplayConfig> = _displayConfig.asStateFlow()

    private val _streamAspectRatio = MutableStateFlow(16f / 9f)
    val streamAspectRatio: StateFlow<Float> = _streamAspectRatio.asStateFlow()

    private val _androidDiagnostics = MutableStateFlow(AndroidReceiverDiagnostics())
    val androidDiagnostics: StateFlow<AndroidReceiverDiagnostics> = _androidDiagnostics.asStateFlow()

    private var lastDiagUpdate = 0L
    private val framesReceivedCounter = AtomicLong(0L)
    private var disconnectResetJob: Job? = null
    @Volatile
    private var latestSenderPerf = CastProtocol.SenderPerfStats()

    fun getNetworkState(): StateFlow<NetworkInfoState> = networkManager.networkState

    var activeSurface: Surface? = null
        set(value) {
            val old = field
            field = value
            val clientType = _connectedClient.value?.deviceType
            if (value != null) {
                if (clientType != DeviceType.ANDROID_CAST) {
                    airplayEngine?.setSurface(value)
                }
                if (clientType == DeviceType.ANDROID_CAST) {
                    val diag = _androidDiagnostics.value
                    videoDecoder.init(value, diag.streamWidth, diag.streamHeight)
                    _androidDiagnostics.value = _androidDiagnostics.value.copy(
                        decoderInitialized = videoDecoder.isReady
                    )
                    androidCastServer?.requestKeyframe()
                }
            } else {
                if (clientType != DeviceType.ANDROID_CAST) {
                    airplayEngine?.clearSurface(old)
                }
                if (clientType == DeviceType.ANDROID_CAST) {
                    videoDecoder.stop()
                    _androidDiagnostics.value = _androidDiagnostics.value.copy(
                        decoderInitialized = false,
                        renderingStarted = false
                    )
                }
            }
        }

    fun setAspectRatioMode(isFit: Boolean) {
        airplayEngine?.setAspectRatioMode(isFit)
    }

    fun onSurfaceSizeChanged(w: Int, h: Int) {
        airplayEngine?.updateSurfaceSize(w, h)
    }

    inner class LocalBinder : Binder() {
        fun getService(): CarCastService = this@CarCastService
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        instance = this
        Log.i(TAG, "CarCastService created")
        AirPlayDebugLogger.log("[SERVICE:LIFECYCLE] CarCastService created")

        try {
            val prefs = getSharedPreferences(DisplayConfig.PREFS_NAME, Context.MODE_PRIVATE)
            val savedName = prefs.getString("broadcast_name", null)
            val audioEnabled = prefs.getBoolean(DisplayConfig.KEY_MIRRORING_AUDIO_ENABLED, false)
            val savedVolume = prefs.getFloat(DisplayConfig.KEY_RECEIVER_AUDIO_VOLUME, 1.0f).coerceIn(0f, 1f)
            val showPanels = prefs.getBoolean(DisplayConfig.KEY_SHOW_PAYMENT_SIDE_PANELS, _displayConfig.value.showPaymentSidePanels)
            val autoHideQr = prefs.getBoolean(DisplayConfig.KEY_AUTO_HIDE_QR_ON_INTERACTION, _displayConfig.value.autoHideQrOnInteraction)
            val showPerf = prefs.getBoolean(DisplayConfig.KEY_SHOW_PERFORMANCE_MONITOR, _displayConfig.value.showPerformanceMonitor)

            _displayConfig.value = _displayConfig.value.copy(
                broadcastName = if (!savedName.isNullOrBlank()) savedName else _displayConfig.value.broadcastName,
                isAudioMuted = !audioEnabled,
                audioVolume = savedVolume,
                showPaymentSidePanels = showPanels,
                autoHideQrOnInteraction = autoHideQr,
                showPerformanceMonitor = showPerf
            )

            networkManager = NetworkManager(this)
            // Keep AudioTrack & AudioFocus completely uninitialized while Mirroring Audio is OFF (or idle)
            audioTrack.setVolume(savedVolume)
            audioTrack.setMuted(!audioEnabled)

            val receiverCaps = videoDecoder.queryCapabilities()
            videoDecoder.onRequestKeyframe = {
                androidCastServer?.requestKeyframe()
            }

            // Wire decoder resolution change listener
            videoDecoder.onResolutionChanged = { w, h ->
                if (w > 0 && h > 0) {
                    val aspect = w.toFloat() / h.toFloat()
                    _streamAspectRatio.value = aspect
                    _androidDiagnostics.value = _androidDiagnostics.value.copy(
                        streamWidth = w,
                        streamHeight = h,
                        decoderName = videoDecoder.decoderName
                    )
                    AirPlayDebugLogger.log("[DECODER:FORMAT] Stream format detected: ${w}x${h} (aspect: $aspect, dec=${videoDecoder.decoderName})")
                }
            }

            updateNotification("Starting AirPlay receiver...")

            // 1. Start native AirPlay backend immediately on 0.0.0.0
            startAirPlayReceiver()

            // 2. Start Android Cast server immediately on 0.0.0.0:8080 (independent of Wi-Fi state)
            try {
                androidCastServer = AndroidCastServer(this, 8080, this).apply {
                    setReceiverAudioEnabled(!_displayConfig.value.isAudioMuted)
                    setReceiverCapabilities(receiverCaps)
                    start()
                }
                AirPlayDebugLogger.log("[SERVICE:ANDROID] Android Cast Server started on port 8080 (audioEnabled=${!_displayConfig.value.isAudioMuted}, dec=${receiverCaps.decoderName})")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start AndroidCastServer on port 8080", e)
                AirPlayDebugLogger.log("[SERVICE:ERROR] AndroidCastServer start error: ${e.message}")
            }

            // 2b. Start CarCast multi-platform discovery advertiser (Android LCD, Android TV, Windows PC)
            try {
                discoveryAdvertiser = CarCastDiscoveryAdvertiser(this).apply {
                    startAdvertising(_displayConfig.value.broadcastName)
                }
                AirPlayDebugLogger.log("[SERVICE:DISCOVERY] CarCast Discovery Advertiser started for '${_displayConfig.value.broadcastName}'")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start discovery advertiser", e)
                AirPlayDebugLogger.log("[SERVICE:ERROR] DiscoveryAdvertiser start error: ${e.message}")
            }

            // 3. Start network monitoring
            networkManager.startMonitoring()

            // 4. Monitor network state changes for logging & discovery
            serviceScope.launch {
                networkManager.networkState.collect { netState ->
                    Log.i(TAG, "Network state updated: IP=${netState.ipAddress}, isConnected=${netState.isConnected}")
                    AirPlayDebugLogger.log("[SERVICE:NET] IP=${netState.ipAddress}, SSID=${netState.ssid}, Hotspot=${netState.isHotspot}")

                    // If AirPlay engine hasn't started yet, attempt start
                    if (airplayEngine == null) {
                        startAirPlayReceiver()
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error in CarCastService onCreate", e)
            AirPlayDebugLogger.log("[SERVICE:ERROR] onCreate failed: ${e.message}")
            updateNotification("CarCast Service Error: ${e.message}")
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_RECEIVER -> {
                stopSelf()
            }
            else -> {
                networkManager.refreshNetworkStatus()
                if (airplayEngine == null) {
                    startAirPlayReceiver()
                }
            }
        }
        return START_STICKY
    }

    fun updateBroadcastName(newName: String) {
        val cleanName = newName.trim()
        if (cleanName.isBlank()) return

        getSharedPreferences("carcast_prefs", Context.MODE_PRIVATE)
            .edit()
            .putString("broadcast_name", cleanName)
            .apply()

        _displayConfig.value = _displayConfig.value.copy(broadcastName = cleanName)
        discoveryAdvertiser?.updateBroadcastName(cleanName)
        startAirPlayReceiver()
    }

    fun updateDisplayConfig(config: DisplayConfig) {
        _displayConfig.value = config
        val audioEnabled = !config.isAudioMuted

        getSharedPreferences(DisplayConfig.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(DisplayConfig.KEY_MIRRORING_AUDIO_ENABLED, audioEnabled)
            .putFloat(DisplayConfig.KEY_RECEIVER_AUDIO_VOLUME, config.audioVolume.coerceIn(0f, 1f))
            .putBoolean(DisplayConfig.KEY_SHOW_PAYMENT_SIDE_PANELS, config.showPaymentSidePanels)
            .putBoolean(DisplayConfig.KEY_AUTO_HIDE_QR_ON_INTERACTION, config.autoHideQrOnInteraction)
            .putBoolean(DisplayConfig.KEY_SHOW_PERFORMANCE_MONITOR, config.showPerformanceMonitor)
            .apply()

        audioTrack.setVolume(config.audioVolume)
        audioTrack.setMuted(config.isAudioMuted)
        airplayEngine?.setVolume(config.audioVolume)
        airplayEngine?.setMuted(config.isAudioMuted)
        airplayEngine?.setAspectRatioMode(config.aspectRatioMode == AspectRatioMode.FIT)
        androidCastServer?.setReceiverAudioEnabled(audioEnabled)

        if (!audioEnabled) {
            _androidDiagnostics.value = _androidDiagnostics.value.copy(audioActive = false)
        }
    }

    fun updateStreamAspectRatio(aspect: Float) {
        if (aspect > 0f) {
            _streamAspectRatio.value = aspect
        }
    }

    fun dispatchTouchEvent(action: String, xRatio: Float, yRatio: Float) {
        val logMsg = "[TOUCH:SEND] action=$action x=${"%.3f".format(xRatio)} y=${"%.3f".format(yRatio)}"
        AirPlayDebugLogger.log(logMsg)
        Log.d(TAG, logMsg)
        androidCastServer?.sendTouchEvent(action, xRatio, yRatio)
    }

    private fun startAirPlayReceiver() {
        val devName = _displayConfig.value.broadcastName
        Log.i(TAG, "Starting native AirPlay receiver as '$devName'")
        AirPlayDebugLogger.log("[SERVICE:AIRPLAY] Starting receiver '$devName'...")

        airplayEngine?.stop()
        val engine = AirPlayEngine(this, this)
        airplayEngine = engine
        val success = engine.start(devName, 7000)

        engine.setVolume(_displayConfig.value.audioVolume)
        engine.setMuted(_displayConfig.value.isAudioMuted)
        engine.setAspectRatioMode(_displayConfig.value.aspectRatioMode == AspectRatioMode.FIT)
        activeSurface?.let { engine.setSurface(it) }

        if (success) {
            val port = engine.boundPort
            updateNotification("Ready for connections • AirPlay Port $port")
        } else {
            val status = AirPlayDebugLogger.serverStatusText.value
            updateNotification("AirPlay Offline • $status")
        }
    }

    fun disconnectActiveStream() {
        videoDecoder.stop()
        audioTrack.stop()
        _connectionStatus.value = ConnectionStatus.IDLE
        _connectedClient.value = null
        _androidDiagnostics.value = _androidDiagnostics.value.copy(
            senderConnected = false,
            decoderInitialized = false,
            renderingStarted = false,
            audioActive = false,
            audioPacketsReceived = 0L,
            audioBytesReceived = 0L
        )

        // Ensure AirPlay engine is listening
        if (airplayEngine == null) {
            startAirPlayReceiver()
        } else {
            val port = airplayEngine?.boundPort ?: 7000
            updateNotification("Ready for connections • AirPlay Port $port")
        }
    }

    // --- Stream Callbacks (AirPlay & Android) ---

    override fun onClientConnected(client: ConnectedClient) {
        serviceScope.launch {
            disconnectResetJob?.cancel()
            _connectedClient.value = client
            _connectionStatus.value = ConnectionStatus.CONNECTING
            updateNotification("Connecting to ${client.deviceName}...")

            if (client.deviceType == DeviceType.ANDROID_CAST) {
                framesReceivedCounter.set(0L)
                latestSenderPerf = CastProtocol.SenderPerfStats()
                _androidDiagnostics.value = AndroidReceiverDiagnostics(
                    senderConnected = true,
                    senderIp = client.ipAddress,
                    decoderName = videoDecoder.decoderName
                )
                AirPlayDebugLogger.log("[ANDROID:CONNECT] Sender connected from ${client.ipAddress}")
            }
        }
    }

    override fun onStreamStarted(client: ConnectedClient) {
        serviceScope.launch {
            disconnectResetJob?.cancel()
            _connectedClient.value = client
            _connectionStatus.value = ConnectionStatus.STREAMING
            updateNotification("Mirroring active: ${client.deviceName}")

            activeSurface?.let { surface ->
                if (client.deviceType == DeviceType.ANDROID_CAST) {
                    val diag = _androidDiagnostics.value
                    if (!videoDecoder.isReady) {
                        videoDecoder.init(surface, diag.streamWidth, diag.streamHeight)
                    }
                    _androidDiagnostics.value = _androidDiagnostics.value.copy(
                        decoderInitialized = videoDecoder.isReady,
                        decoderName = videoDecoder.decoderName
                    )
                    // Notify sender of current receiver audio state; never init AudioTrack while muted
                    androidCastServer?.setReceiverAudioEnabled(!_displayConfig.value.isAudioMuted)
                    if (_displayConfig.value.isAudioMuted) {
                        audioTrack.stop()
                    }
                    androidCastServer?.requestKeyframe()
                } else {
                    airplayEngine?.setSurface(surface)
                }
            }
        }
    }

    override fun onStreamMeta(meta: CastProtocol.StreamMeta) {
        serviceScope.launch {
            if (meta.width > 0 && meta.height > 0) {
                val aspect = meta.width.toFloat() / meta.height.toFloat()
                _streamAspectRatio.value = aspect
                _androidDiagnostics.value = _androidDiagnostics.value.copy(
                    streamWidth = meta.width,
                    streamHeight = meta.height,
                    encoderName = meta.encoderName.ifBlank { _androidDiagnostics.value.encoderName },
                    videoBitrateMbps = if (meta.bitrateKbps > 0L) meta.bitrateKbps / 1000f else _androidDiagnostics.value.videoBitrateMbps
                )
                AirPlayDebugLogger.log("[ANDROID:META] Sender stream meta: ${meta.width}x${meta.height} @ ${meta.fps} FPS (enc=${meta.encoderName})")

                activeSurface?.let { surface ->
                    if (!videoDecoder.isReady || videoDecoder.currentWidth != meta.width || videoDecoder.currentHeight != meta.height) {
                        videoDecoder.init(surface, meta.width, meta.height)
                        _androidDiagnostics.value = _androidDiagnostics.value.copy(
                            decoderInitialized = videoDecoder.isReady,
                            decoderName = videoDecoder.decoderName
                        )
                        androidCastServer?.requestKeyframe()
                    }
                }
            }
        }
    }

    override fun onStreamMeta(width: Int, height: Int) {
        onStreamMeta(CastProtocol.StreamMeta(width = width, height = height, fps = 30))
    }

    override fun onSenderPerfStats(stats: CastProtocol.SenderPerfStats) {
        latestSenderPerf = stats
    }

    override fun onVideoDimensions(width: Int, height: Int) {
        if (width > 0 && height > 0) {
            _streamAspectRatio.value = width.toFloat() / height.toFloat()
            AirPlayDebugLogger.log("[AIRPLAY:DIMENSIONS] Video dimensions: ${width}x${height} (aspect: ${_streamAspectRatio.value})")
        }
    }

    override fun onVideoFrame(data: ByteArray, offset: Int, length: Int, ptsUs: Long) {
        videoDecoder.enqueueFrame(data, offset, length, ptsUs)
    }

    override fun onVideoData(data: ByteArray, offset: Int, length: Int, ptsUs: Long) {
        videoDecoder.enqueueFrame(data, offset, length, ptsUs)

        val count = framesReceivedCounter.incrementAndGet()
        val now = System.currentTimeMillis()
        if (now - lastDiagUpdate >= 400L || count == 1L) {
            lastDiagUpdate = now
            val perf = latestSenderPerf
            val isRendering = videoDecoder.framesRendered > 0
            val decQueue = videoDecoder.queueDepth
            val recDrops = videoDecoder.droppedFrames
            val sndDrops = perf.droppedFrames
            val e2eEstimate = perf.encodeTimeMs + (perf.networkRttMs * 0.5f) +
                videoDecoder.avgDecodeTimeMs + ((perf.senderQueueSize + decQueue) * 12f)

            _androidDiagnostics.value = _androidDiagnostics.value.copy(
                framesReceived = count,
                framesRendered = videoDecoder.framesRendered,
                fps = videoDecoder.fps,
                captureFps = if (perf.captureFps > 0) perf.captureFps else videoDecoder.fps,
                encodedFps = if (perf.encodedFps > 0) perf.encodedFps else videoDecoder.fps,
                streamWidth = if (perf.encWidth > 0) perf.encWidth else videoDecoder.currentWidth,
                streamHeight = if (perf.encHeight > 0) perf.encHeight else videoDecoder.currentHeight,
                videoBitrateMbps = if (perf.bitrateKbps > 0L) perf.bitrateKbps / 1000f else _androidDiagnostics.value.videoBitrateMbps,
                encodeTimeMs = perf.encodeTimeMs,
                decodeTimeMs = videoDecoder.avgDecodeTimeMs,
                networkRttMs = perf.networkRttMs,
                senderQueueSize = perf.senderQueueSize,
                receiverQueueSize = decQueue,
                droppedFrames = sndDrops + recDrops,
                senderDroppedFrames = sndDrops,
                receiverDroppedFrames = recDrops,
                estimatedE2eLatencyMs = e2eEstimate,
                encoderName = perf.encoderName.ifBlank { _androidDiagnostics.value.encoderName },
                decoderName = videoDecoder.decoderName,
                qualityProfileLabel = perf.profileLabel,
                decoderInitialized = videoDecoder.isReady,
                renderingStarted = isRendering,
                lastError = videoDecoder.lastError
            )
            if (count == 1L) {
                AirPlayDebugLogger.log("[ANDROID:STREAM] First video frame received ($length bytes). Async hardware decoder active!")
            }
        }
    }

    fun exportDiagnosticLogs(context: Context): File? {
        return try {
            val dir = File(context.cacheDir, "logs").apply { mkdirs() }
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val outFile = File(dir, "carcast_diagnostics_$stamp.txt")
            val diag = _androidDiagnostics.value
            val cfg = _displayConfig.value
            val summary = buildString {
                appendLine("=== CarCastMirror Performance & Diagnostic Report ===")
                appendLine("Timestamp: ${Date()}")
                appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE}, SDK ${Build.VERSION.SDK_INT})")
                appendLine("Stream Status: ${if (diag.senderConnected) "CONNECTED (${diag.senderIp})" else "IDLE"}")
                appendLine("Profile: ${diag.qualityProfileLabel.ifBlank { cfg.qualityProfile.displayName }}")
                appendLine("Actual Encoded Size: ${diag.streamWidth}x${diag.streamHeight}")
                appendLine("Capture FPS: ${diag.captureFps} | Encoded FPS: ${diag.encodedFps} | Displayed FPS: ${diag.fps}")
                appendLine("Bitrate: ${"%.2f".format(diag.videoBitrateMbps)} Mbps")
                appendLine("Latency Breakdown -> Encode: ${"%.1f".format(diag.encodeTimeMs)} ms | RTT: ${"%.1f".format(diag.networkRttMs)} ms | Decode: ${"%.1f".format(diag.decodeTimeMs)} ms | E2E Est: ${"%.1f".format(diag.estimatedE2eLatencyMs)} ms")
                appendLine("Queues -> Sender: ${diag.senderQueueSize}/8 | Receiver: ${diag.receiverQueueSize}/10")
                appendLine("Dropped Frames -> Total: ${diag.droppedFrames} (Sender: ${diag.senderDroppedFrames}, Receiver: ${diag.receiverDroppedFrames})")
                appendLine("Encoder: ${diag.encoderName.ifBlank { "N/A" }} | Decoder: ${diag.decoderName.ifBlank { "N/A" }}")
                appendLine("Audio: ${if (cfg.isAudioMuted) "OFF (Preserve LCD Music)" else "ON (${diag.audioPacketsReceived} pkts)"} | Layout QRs: ${if (cfg.showPaymentSidePanels) "Visible" else "Hidden"}")
                appendLine("Last Error: ${diag.lastError ?: "None"}")
                appendLine("\n=== Recent Engine & Connection Logs ===")
                AirPlayDebugLogger.logs.toList().forEach { line ->
                    appendLine(line)
                }
            }
            outFile.writeText(summary)
            outFile
        } catch (e: Exception) {
            Log.e(TAG, "Failed exporting diagnostic logs: ${e.message}")
            null
        }
    }

    override fun onAudioFrame(data: ByteArray, offset: Int, length: Int) {
        if (_displayConfig.value.isAudioMuted) return
        if (!audioTrack.isAudioActive) {
            audioTrack.init()
        }
        audioTrack.playAudio(data, offset, length)
    }

    override fun onAudioData(data: ByteArray, offset: Int, length: Int) {
        if (_displayConfig.value.isAudioMuted) {
            if (_androidDiagnostics.value.audioActive) {
                _androidDiagnostics.value = _androidDiagnostics.value.copy(audioActive = false)
            }
            return
        }
        if (!audioTrack.isAudioActive) {
            audioTrack.init()
        }
        audioTrack.playAudio(data, offset, length)

        val packets = audioTrack.packetsReceived.get()
        if (packets == 1L || packets % 50L == 0L || !_androidDiagnostics.value.audioActive) {
            _androidDiagnostics.value = _androidDiagnostics.value.copy(
                audioPacketsReceived = packets,
                audioBytesReceived = audioTrack.bytesReceived.get(),
                audioActive = audioTrack.isAudioActive
            )
        }
    }

    override fun onClientDisconnected() {
        serviceScope.launch {
            val wasActive = _connectedClient.value != null ||
                _connectionStatus.value == ConnectionStatus.CONNECTING ||
                _connectionStatus.value == ConnectionStatus.STREAMING
            videoDecoder.stop()
            audioTrack.stop()
            _connectedClient.value = null
            _connectionStatus.value = if (wasActive) ConnectionStatus.DISCONNECTED else ConnectionStatus.IDLE
            _androidDiagnostics.value = _androidDiagnostics.value.copy(
                senderConnected = false,
                decoderInitialized = false,
                renderingStarted = false,
                audioActive = false,
                audioPacketsReceived = 0L,
                audioBytesReceived = 0L
            )
            val port = airplayEngine?.boundPort ?: 7000
            updateNotification("Ready for connections • AirPlay Port $port")
            AirPlayDebugLogger.log("[STREAM:DISCONNECT] Client disconnected (wasActive=$wasActive)")

            disconnectResetJob?.cancel()
            if (wasActive) {
                disconnectResetJob = serviceScope.launch {
                    delay(5000)
                    if (_connectionStatus.value == ConnectionStatus.DISCONNECTED) {
                        _connectionStatus.value = ConnectionStatus.IDLE
                    }
                }
            }
        }
    }

    private fun updateNotification(contentText: String) {
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this, 0, launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification: Notification = NotificationCompat.Builder(this, CarCastApplication.NOTIFICATION_CHANNEL_ID)
            .setContentTitle("CarCast Receiver")
            .setContentText(contentText)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start foreground service", e)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        Log.i(TAG, "CarCastService destroying")
        AirPlayDebugLogger.log("[SERVICE:LIFECYCLE] CarCastService onDestroy")
        airplayEngine?.stop()
        airplayEngine = null
        discoveryAdvertiser?.stopAdvertising()
        discoveryAdvertiser = null
        androidCastServer?.stop()
        androidCastServer = null
        videoDecoder.stop()
        audioTrack.stop()
        networkManager.stopMonitoring()
        instance = null
    }
}
