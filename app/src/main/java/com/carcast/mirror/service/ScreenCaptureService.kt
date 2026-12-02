package com.carcast.mirror.service

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import androidx.core.app.NotificationCompat
import com.carcast.mirror.CarCastApplication
import com.carcast.mirror.MainActivity
import com.carcast.mirror.engine.androidcast.AndroidCastServer
import com.carcast.mirror.engine.androidcast.CastProtocol
import com.carcast.mirror.model.AudioOutputRoute
import com.carcast.mirror.model.QualityProfile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import org.java_websocket.client.WebSocketClient
import org.java_websocket.handshake.ServerHandshake
import java.net.URI
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

enum class SenderStatus {
    IDLE,
    CONNECTING,
    CONNECTED,
    ENCODING,
    STREAMING,
    FAILED
}

data class SenderState(
    val status: SenderStatus = SenderStatus.IDLE,
    val targetIp: String = "",
    val targetPort: Int = 8080,
    val permissionGranted: Boolean = false,
    val encoderActive: Boolean = false,
    val resolution: String = "",
    val qualityProfileName: String = "Auto Quality",
    val fps: Int = 0,
    val captureFps: Int = 0,
    val bitrateKbps: Long = 0L,
    val encodeTimeMs: Float = 0f,
    val networkRttMs: Float = 0f,
    val senderQueueSize: Int = 0,
    val framesSent: Long = 0L,
    val droppedFrames: Long = 0L,
    val bytesSent: Long = 0L,
    val encoderName: String = "",
    val decoderName: String = "",
    val reverseTouchActive: Boolean = false,
    val audioCaptureActive: Boolean = false,
    val receiverAudioPaused: Boolean = false,
    val audioRoute: String = "Car LCD Only",
    val audioPacketsSent: Long = 0L,
    val audioBytesSent: Long = 0L,
    val errorMessage: String? = null
)

class ScreenCaptureService : Service() {

    companion object {
        private const val TAG = "CarCast_Sender"
        private const val NOTIFICATION_ID = 2002
        const val ACTION_START = "com.carcast.mirror.ACTION_START_CAPTURE"
        const val ACTION_STOP = "com.carcast.mirror.ACTION_STOP_CAPTURE"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"
        const val EXTRA_CAR_IP = "extra_car_ip"
        const val EXTRA_QUALITY_PROFILE = "extra_quality_profile"
        const val EXTRA_AUDIO_ROUTE = "extra_audio_route"

        private val _senderState = MutableStateFlow(SenderState())
        val senderState: StateFlow<SenderState> = _senderState.asStateFlow()

        val isStreaming: Boolean
            get() = _senderState.value.status == SenderStatus.STREAMING
    }

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var mediaCodec: MediaCodec? = null
    private var wsClient: WebSocketClient? = null
    private val isRunning = AtomicBoolean(false)
    private val isReconfiguring = AtomicBoolean(false)
    private var cachedSpsPps: ByteArray? = null

    // Audio capture & Phone Speaker Suppression
    private var audioRecord: AudioRecord? = null
    private var audioThread: Thread? = null
    private val isAudioActive = AtomicBoolean(false)
    @Volatile
    private var receiverAudioEnabled = true
    private var activeAudioRoute: AudioOutputRoute = AudioOutputRoute.CAR_LCD_ONLY
    private var savedStreamVolume: Int = -1
    private var isPhoneSpeakerMutedByUs: Boolean = false

    // Quality Profile & Adaptive scaling
    private var activeProfile: QualityProfile = QualityProfile.AUTO
    private var autoDowngraded = false
    private var currentTargetBitrate = 7_500_000
    private var activeTargetFps = 30
    private var activeEncoderName = "Hardware AVC"
    private var receiverCaps = CastProtocol.ReceiverCapabilities()

    // Decoupled async send queue & H.264 dependency tracking
    private data class QueuedVideoFrame(
        val data: ByteArray,
        val isKey: Boolean,
        val isConfig: Boolean,
        val capturedAtMs: Long
    )

    private val videoSendQueue = ArrayBlockingQueue<QueuedVideoFrame>(8)
    private val senderSessionId = AtomicLong(0L)
    @Volatile
    private var dropUntilNextKey = false
    private val lastKeyframeRequestMs = AtomicLong(0L)
    private val totalDroppedFrames = AtomicLong(0L)
    private val capturedFramesTotal = AtomicLong(0L)
    @Volatile
    private var avgEncodeTimeMs = 0f
    @Volatile
    private var networkRttMs = 0f

    // Display & Orientation tracking
    private var displayListener: DisplayManager.DisplayListener? = null
    private var currentScreenW = 1080
    private var currentScreenH = 1920
    private var currentEncWidth = 720
    private var currentEncHeight = 1280
    private var currentDpi = DisplayMetrics.DENSITY_DEFAULT

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> stopStreaming()
            ACTION_START -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                val resultData = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)
                }
                val rawIp = intent.getStringExtra(EXTRA_CAR_IP) ?: "192.168.43.1"
                val profileName = intent.getStringExtra(EXTRA_QUALITY_PROFILE)
                activeProfile = if (profileName != null) {
                    try { QualityProfile.valueOf(profileName) } catch (_: Exception) { QualityProfile.AUTO }
                } else {
                    val prefs = getSharedPreferences("carcast_prefs", Context.MODE_PRIVATE)
                    val saved = prefs.getString("quality_profile", QualityProfile.AUTO.name)
                    try { QualityProfile.valueOf(saved ?: QualityProfile.AUTO.name) } catch (_: Exception) { QualityProfile.AUTO }
                }
                val audioRouteName = intent.getStringExtra(EXTRA_AUDIO_ROUTE)
                activeAudioRoute = if (audioRouteName != null) {
                    try { AudioOutputRoute.valueOf(audioRouteName) } catch (_: Exception) { AudioOutputRoute.CAR_LCD_ONLY }
                } else {
                    val prefs = getSharedPreferences("carcast_prefs", Context.MODE_PRIVATE)
                    val saved = prefs.getString("sender_audio_route", AudioOutputRoute.CAR_LCD_ONLY.name)
                    try { AudioOutputRoute.valueOf(saved ?: AudioOutputRoute.CAR_LCD_ONLY.name) } catch (_: Exception) { AudioOutputRoute.CAR_LCD_ONLY }
                }
                autoDowngraded = false

                if (resultCode != 0 && resultData != null) {
                    startForegroundNotification()
                    startStreaming(resultCode, resultData, rawIp)
                } else {
                    _senderState.value = _senderState.value.copy(
                        status = SenderStatus.FAILED,
                        errorMessage = "Screen capture permission was denied"
                    )
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun parseHostAndPort(rawInput: String): Pair<String, Int> {
        var clean = rawInput.trim()
            .removePrefix("ws://")
            .removePrefix("wss://")
            .removePrefix("http://")
            .removePrefix("https://")
            .trimEnd('/')

        var port = 8080
        if (clean.contains(":")) {
            val parts = clean.split(":")
            clean = parts[0].trim()
            port = parts.getOrNull(1)?.toIntOrNull() ?: 8080
        }
        return Pair(clean, port)
    }

    private fun startStreaming(resultCode: Int, resultData: Intent, rawIp: String) {
        val (cleanHost, targetPort) = parseHostAndPort(rawIp)
        if (cleanHost.isBlank()) {
            _senderState.value = _senderState.value.copy(
                status = SenderStatus.FAILED,
                errorMessage = "Invalid IP address. Please enter a valid Car LCD IP."
            )
            return
        }

        _senderState.value = SenderState(
            status = SenderStatus.CONNECTING,
            targetIp = cleanHost,
            targetPort = targetPort,
            permissionGranted = true,
            qualityProfileName = activeProfile.displayName,
            audioRoute = activeAudioRoute.displayName,
            reverseTouchActive = CarCastAccessibilityService.isRunning
        )

        try {
            val projMgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            mediaProjection = projMgr.getMediaProjection(resultCode, resultData)?.apply {
                registerCallback(object : MediaProjection.Callback() {
                    override fun onStop() {
                        Log.i(TAG, "MediaProjection stopped by system")
                        stopStreaming()
                    }
                }, null)
            }

            if (mediaProjection == null) {
                _senderState.value = _senderState.value.copy(
                    status = SenderStatus.FAILED,
                    errorMessage = "Failed to obtain MediaProjection token"
                )
                stopStreaming()
                return
            }

            // Connect WebSocket to Car LCD
            val wsUri = URI("ws://$cleanHost:$targetPort")
            Log.i(TAG, "Connecting WebSocket to Car LCD at $wsUri...")

            wsClient = object : WebSocketClient(wsUri) {
                override fun onOpen(handshakedata: ServerHandshake?) {
                    Log.i(TAG, "Connected to Car LCD WebSocket: $wsUri")
                    receiverAudioEnabled = true
                    Handler(Looper.getMainLooper()).post {
                        _senderState.value = _senderState.value.copy(
                            status = SenderStatus.CONNECTED,
                            errorMessage = null,
                            receiverAudioPaused = false,
                            reverseTouchActive = CarCastAccessibilityService.isRunning
                        )
                        initCodecAndCapture()
                        startAudioCapture()
                        registerDisplayListener()
                    }
                }

                override fun onMessage(message: String?) {
                    if (message == null) return
                    val pongTs = CastProtocol.parsePongTs(message)
                    if (pongTs != null) {
                        val sampleRtt = (System.currentTimeMillis() - pongTs).toFloat().coerceIn(0f, 5000f)
                        networkRttMs = if (networkRttMs <= 0f) sampleRtt else (networkRttMs * 0.7f + sampleRtt * 0.3f)
                        return
                    }
                    val caps = CastProtocol.parseCapabilities(message)
                    if (caps != null) {
                        receiverCaps = caps
                        _senderState.value = _senderState.value.copy(decoderName = caps.decoderName)
                        Log.i(TAG, "[CAPS] Receiver caps: max=${caps.maxWidth}x${caps.maxHeight}@${caps.maxFps}, dec=${caps.decoderName}, lowLat=${caps.supportsLowLatency}")
                        return
                    }
                    if (message.contains("request_keyframe")) {
                        requestKeyframeFromCodec()
                    } else if (message.contains("audio_control")) {
                        handleIncomingAudioControl(message)
                    } else if (message.contains("\"type\":\"key\"") || message.contains("type_text") || message.contains("\"action\":\"back\"") || message.contains("\"action\":\"home\"")) {
                        handleIncomingKeyEvent(message)
                    } else if (message.contains("touch")) {
                        handleIncomingTouchEvent(message)
                    }
                }

                override fun onClose(code: Int, reason: String?, remote: Boolean) {
                    Log.i(TAG, "Car LCD WebSocket closed: code=$code, reason=$reason, remote=$remote")
                    if (isRunning.get()) {
                        _senderState.value = _senderState.value.copy(
                            status = SenderStatus.FAILED,
                            errorMessage = if (remote) "Car LCD closed connection: $reason" else "Disconnected from Car LCD"
                        )
                    }
                    stopStreaming()
                }

                override fun onError(ex: Exception?) {
                    val errMsg = ex?.message ?: "Cannot connect to Car LCD on $cleanHost:$targetPort"
                    Log.e(TAG, "Car LCD WebSocket error: $errMsg", ex)
                    _senderState.value = _senderState.value.copy(
                        status = SenderStatus.FAILED,
                        errorMessage = "Connection error: $errMsg. Ensure CarCast is open on Car LCD."
                    )
                    stopStreaming()
                }
            }.apply {
                isTcpNoDelay = true
                connectionLostTimeout = 10
                connect()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error starting screen capture stream", e)
            _senderState.value = _senderState.value.copy(
                status = SenderStatus.FAILED,
                errorMessage = "Startup error: ${e.message}"
            )
            stopStreaming()
        }
    }

    private fun startAudioCapture() {
        if (activeAudioRoute == AudioOutputRoute.PHONE_ONLY) {
            Log.i(TAG, "Audio output set to PHONE_ONLY. Skipping internal audio capture.")
            _senderState.value = _senderState.value.copy(
                audioCaptureActive = false,
                audioRoute = activeAudioRoute.displayName
            )
            return
        }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            Log.i(TAG, "Internal AudioPlaybackCapture requires Android 10+ (API 29+)")
            return
        }

        val projection = mediaProjection ?: return
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "RECORD_AUDIO permission not granted; internal audio capture skipped")
            return
        }

        // When CAR_LCD_ONLY is selected, suppress local phone speaker playback
        if (activeAudioRoute == AudioOutputRoute.CAR_LCD_ONLY) {
            val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            if (am != null) {
                try {
                    savedStreamVolume = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                    am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0)
                    if (am.getStreamVolume(AudioManager.STREAM_MUSIC) > 0) {
                        am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
                    }
                    isPhoneSpeakerMutedByUs = true
                    Log.i(TAG, "Suppressed phone speaker audio (saved original volume: $savedStreamVolume)")
                } catch (e: Exception) {
                    Log.w(TAG, "Could not adjust phone speaker volume: ${e.message}")
                }
            }
        }

        try {
            val audioConfig = AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()

            val sampleRate = 44100
            val channelConfig = AudioFormat.CHANNEL_IN_STEREO
            val audioFormat = AudioFormat.ENCODING_PCM_16BIT
            val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelConfig, audioFormat)
            val bufferSize = maxOf(minBuf * 2, 4096)

            val format = AudioFormat.Builder()
                .setEncoding(audioFormat)
                .setSampleRate(sampleRate)
                .setChannelMask(channelConfig)
                .build()

            val record = AudioRecord.Builder()
                .setAudioPlaybackCaptureConfig(audioConfig)
                .setAudioFormat(format)
                .setBufferSizeInBytes(bufferSize)
                .build()

            if (record.state != AudioRecord.STATE_INITIALIZED) {
                Log.w(TAG, "AudioRecord failed to initialize")
                record.release()
                return
            }

            audioRecord = record
            record.startRecording()
            isAudioActive.set(true)
            _senderState.value = _senderState.value.copy(
                audioCaptureActive = receiverAudioEnabled,
                receiverAudioPaused = !receiverAudioEnabled,
                audioRoute = activeAudioRoute.displayName
            )
            Log.i(TAG, "Internal AudioPlaybackCapture active (44.1kHz Stereo 16-bit PCM, route=${activeAudioRoute.displayName}, receiverAudioEnabled=$receiverAudioEnabled)")

            audioThread = Thread({
                val chunk = ByteArray(2048) // ~23ms chunks for low latency
                var packetsSent = 0L
                var bytesSent = 0L
                var lastDiag = System.currentTimeMillis()

                while (isRunning.get() && !isReconfiguring.get() && isAudioActive.get()) {
                    val read = try {
                        record.read(chunk, 0, chunk.size)
                    } catch (e: Exception) {
                        break
                    }
                    if (read > 0 && receiverAudioEnabled) {
                        val ws = wsClient
                        if (ws != null && ws.isOpen) {
                            // Tag with "AU" prefix (2 bytes) + audio PCM payload
                            val packet = ByteArray(2 + read)
                            packet[0] = 'A'.code.toByte()
                            packet[1] = 'U'.code.toByte()
                            System.arraycopy(chunk, 0, packet, 2, read)
                            try {
                                ws.send(packet)
                                packetsSent++
                                bytesSent += packet.size
                            } catch (e: Exception) {
                                break
                            }
                        }
                    }

                    val now = System.currentTimeMillis()
                    if (now - lastDiag >= 1000) {
                        lastDiag = now
                        _senderState.value = _senderState.value.copy(
                            audioPacketsSent = packetsSent,
                            audioBytesSent = bytesSent,
                            audioCaptureActive = receiverAudioEnabled,
                            receiverAudioPaused = !receiverAudioEnabled
                        )
                    }
                }
            }, "CarCast_AudioCapture").apply { start() }
        } catch (e: Exception) {
            Log.w(TAG, "Could not start AudioPlaybackCapture: ${e.message}")
            _senderState.value = _senderState.value.copy(audioCaptureActive = false)
        }
    }

    private fun stopAudioCapture() {
        isAudioActive.set(false)
        try {
            audioRecord?.stop()
            audioRecord?.release()
        } catch (_: Exception) {}
        audioRecord = null
        audioThread = null

        // Restore phone speaker volume if we muted it
        if (isPhoneSpeakerMutedByUs && savedStreamVolume >= 0) {
            val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            if (am != null) {
                try {
                    am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0)
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, savedStreamVolume, 0)
                    Log.i(TAG, "Restored phone speaker volume to $savedStreamVolume")
                } catch (e: Exception) {
                    Log.w(TAG, "Could not restore phone speaker volume: ${e.message}")
                }
            }
            isPhoneSpeakerMutedByUs = false
            savedStreamVolume = -1
        }

        _senderState.value = _senderState.value.copy(
            audioCaptureActive = false,
            receiverAudioPaused = false
        )
    }

    private fun handleIncomingAudioControl(message: String) {
        val enabled = AndroidCastServer.parseAudioControlEnabled(message) ?: return
        receiverAudioEnabled = enabled
        Log.i(TAG, "[AUDIO:CTRL] Receiver Mirroring Audio toggled ${if (enabled) "ON" else "OFF"}")
        _senderState.value = _senderState.value.copy(
            receiverAudioPaused = !enabled,
            audioCaptureActive = isAudioActive.get() && enabled
        )
    }

    private fun handleIncomingTouchEvent(message: String) {
        try {
            val json = JSONObject(message)
            val action = json.optString("action", "")
            val xRatio = json.optDouble("x", -1.0).toFloat()
            val yRatio = json.optDouble("y", -1.0).toFloat()

            if (action.isEmpty() || xRatio < 0f || yRatio < 0f) return

            val a11y = CarCastAccessibilityService.instance
            if (a11y != null) {
                a11y.performTouchGesture(action, xRatio, yRatio, currentScreenW, currentScreenH)
                Log.d(TAG, "[TOUCH:RECV] Dispatched action=$action x=$xRatio y=$yRatio to AccessibilityService")
            } else {
                Log.w(TAG, "[TOUCH:RECV] Touch received ($action at $xRatio, $yRatio) but CarCastAccessibilityService is not running / enabled in Android settings")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to parse incoming touch JSON: ${e.message}")
        }
    }

    private fun handleIncomingKeyEvent(message: String) {
        try {
            val json = JSONObject(message)
            val action = json.optString("action", "")
            val text = json.optString("text", "")
            if (action.isEmpty()) return

            val a11y = CarCastAccessibilityService.instance
            if (a11y != null) {
                a11y.performKeyAction(action, text, currentScreenW, currentScreenH)
                Log.d(TAG, "[KEY:RECV] Handled key action=$action text='$text'")
            } else {
                Log.w(TAG, "[KEY:RECV] Key action received but CarCastAccessibilityService is not enabled in Android settings")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to parse incoming key JSON: ${e.message}")
        }
    }

    private fun requestKeyframeFromCodec() {
        try {
            val params = Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            }
            mediaCodec?.setParameters(params)
            Log.i(TAG, "Requested instantaneous sync keyframe from hardware encoder")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to request sync keyframe: ${e.message}")
        }
    }

    private fun requestKeyframeFromCodecThrottled() {
        val now = System.currentTimeMillis()
        val prev = lastKeyframeRequestMs.get()
        if (now - prev >= 350L && lastKeyframeRequestMs.compareAndSet(prev, now)) {
            requestKeyframeFromCodec()
        }
    }

    private fun adjustEncoderBitrate(newBitrate: Int) {
        val clamped = newBitrate.coerceIn(2_000_000, 10_000_000)
        if (clamped == currentTargetBitrate) return
        try {
            val params = Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, clamped)
            }
            mediaCodec?.setParameters(params)
            currentTargetBitrate = clamped
            Log.i(TAG, "[AUTO:BITRATE] Adjusted encoder bitrate -> ${clamped / 1000} kbps")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to adjust live encoder bitrate: ${e.message}")
        }
    }

    private fun selectEffectiveBaseDim(requestedProfile: QualityProfile, screenW: Int, screenH: Int): Pair<Int, Int> {
        val minScreenDim = minOf(screenW, screenH)
        val capFps = receiverCaps.maxFps.coerceIn(30, 60)
        val capShort = minOf(receiverCaps.maxWidth, receiverCaps.maxHeight).let {
            if (it >= 1080) 1080 else 720
        }
        return when (requestedProfile) {
            QualityProfile.HD -> Pair(720, 30)
            QualityProfile.FULL_HD -> Pair(minOf(1080, capShort), 30)
            QualityProfile.SMOOTH -> {
                val smoothFps = if (capFps >= 60 && isHardwareHighFpsSupported(720, 1280, 60)) 60 else 30
                Pair(720, smoothFps)
            }
            QualityProfile.AUTO -> {
                val targetBase = if (autoDowngraded || minScreenDim < 720) 720 else minOf(1080, capShort)
                // Always start at rock-solid 30 FPS for lowest latency and thermal headroom
                Pair(targetBase, 30)
            }
        }
    }

    private fun findHardwareAvcEncoderInfo(): MediaCodecInfo? {
        return try {
            val infos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            infos.firstOrNull { info ->
                info.isEncoder &&
                    info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true) } &&
                    !info.name.startsWith("c2.android.", ignoreCase = true) &&
                    !info.name.startsWith("OMX.google.", ignoreCase = true)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun isHardwareHighFpsSupported(w: Int, h: Int, fps: Int): Boolean {
        return try {
            val info = findHardwareAvcEncoderInfo() ?: return false
            val caps = info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
            caps.videoCapabilities?.areSizeAndRateSupported(w, h, fps.toDouble()) ?: false
        } catch (_: Exception) {
            false
        }
    }

    private fun calculateEncodingDimensions(screenW: Int, screenH: Int, baseDim: Int): Pair<Int, Int> {
        val maxLongCap = maxOf(receiverCaps.maxWidth, receiverCaps.maxHeight).coerceAtLeast(1280)
        val desiredMaxLong = minOf(if (baseDim >= 1080) 1920 else 1280, maxLongCap)
        return CastProtocol.calculateEncodingDimensions(screenW, screenH, baseDim, desiredMaxLong)
    }

    private fun createAndConfigureEncoder(encWidth: Int, encHeight: Int, targetFps: Int, targetBitrate: Int): Pair<MediaCodec, android.view.Surface> {
        val mime = MediaFormat.MIMETYPE_VIDEO_AVC
        val hwInfo = findHardwareAvcEncoderInfo()
        val codec = if (hwInfo != null) {
            MediaCodec.createByCodecName(hwInfo.name)
        } else {
            MediaCodec.createEncoderByType(mime)
        }
        activeEncoderName = try { codec.name } catch (_: Exception) { "Hardware AVC" }

        val caps = try { codec.codecInfo.getCapabilitiesForType(mime) } catch (_: Exception) { null }
        val supportsHigh = caps?.profileLevels?.any { it.profile == MediaCodecInfo.CodecProfileLevel.AVCProfileHigh } == true
        val supportsMain = caps?.profileLevels?.any { it.profile == MediaCodecInfo.CodecProfileLevel.AVCProfileMain } == true
        val supportsVbr = try {
            caps?.encoderCapabilities?.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR) == true
        } catch (_: Exception) { false }
        val supportsLowLatency = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && try {
            caps?.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency) == true
        } catch (_: Exception) { false }

        fun baseFormat(bitrate: Int, fps: Int, iInterval: Int) = MediaFormat.createVideoFormat(mime, encWidth, encHeight).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, iInterval)
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
        }

        val configs = listOf(
            // Tier 1: Hardware tuned low-latency High/Main Profile, zero B-frames, VBR sharpness
            {
                baseFormat(targetBitrate, targetFps, 1).apply {
                    if (supportsHigh) {
                        setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh)
                        setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel41)
                    } else if (supportsMain) {
                        setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileMain)
                        setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel41)
                    }
                    if (supportsVbr) {
                        setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N_MR1) {
                        setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        setInteger(MediaFormat.KEY_PRIORITY, 0) // Realtime priority
                        setInteger(MediaFormat.KEY_OPERATING_RATE, targetFps)
                    }
                    if (supportsLowLatency && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                    }
                }
            },
            // Tier 2: Preserve target resolution/bitrate/FPS without profile/operating-rate extras (zero B-frames)
            {
                baseFormat(targetBitrate, targetFps, 1).apply {
                    if (supportsVbr) {
                        setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N_MR1) {
                        setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                    }
                }
            },
            // Tier 3: Safe baseline fallback keeping readable bitrate
            {
                MediaFormat.createVideoFormat(mime, encWidth, encHeight).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, minOf(targetBitrate, 3_500_000))
                    setInteger(MediaFormat.KEY_FRAME_RATE, 30)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                }
            }
        )

        var lastException: Exception? = null
        for ((idx, formatBuilder) in configs.withIndex()) {
            try {
                val format = formatBuilder()
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                val inputSurface = codec.createInputSurface()
                codec.start()
                Log.i(TAG, "Hardware encoder $activeEncoderName started using Tier ${idx + 1} (${encWidth}x${encHeight} @ $targetFps FPS, ${targetBitrate / 1000} kbps, high=$supportsHigh, zeroB=true, lowLat=$supportsLowLatency)")
                return Pair(codec, inputSurface)
            } catch (e: Exception) {
                Log.w(TAG, "Encoder config Tier ${idx + 1} failed: ${e.message}, trying fallback...", e)
                lastException = e
                try { codec.reset() } catch (_: Exception) {}
            }
        }
        codec.release()
        throw lastException ?: IllegalStateException("Failed to configure MediaCodec encoder on all tiers")
    }

    private fun initCodecAndCapture() {
        val dm = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        val defaultDisplay = dm?.getDisplay(Display.DEFAULT_DISPLAY)
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        if (defaultDisplay != null) {
            defaultDisplay.getRealMetrics(metrics)
        } else {
            metrics.setTo(resources.displayMetrics)
        }

        currentScreenW = if (metrics.widthPixels > 0) metrics.widthPixels else 1080
        currentScreenH = if (metrics.heightPixels > 0) metrics.heightPixels else 1920
        currentDpi = if (metrics.densityDpi > 0) metrics.densityDpi else DisplayMetrics.DENSITY_DEFAULT

        val (baseDim, targetFps) = selectEffectiveBaseDim(activeProfile, currentScreenW, currentScreenH)
        val targetBitrate = when (activeProfile) {
            QualityProfile.FULL_HD -> 8_500_000
            QualityProfile.HD -> 4_500_000
            QualityProfile.SMOOTH -> 6_000_000
            QualityProfile.AUTO -> if (baseDim >= 1080 && !autoDowngraded) 7_500_000 else 4_500_000
        }
        currentTargetBitrate = targetBitrate
        activeTargetFps = targetFps
        videoSendQueue.clear()
        dropUntilNextKey = false

        val (encWidth, encHeight) = calculateEncodingDimensions(currentScreenW, currentScreenH, baseDim)
        currentEncWidth = encWidth
        currentEncHeight = encHeight

        val resStr = "${encWidth}x${encHeight}"
        Log.i(TAG, "Initializing screen capture encoder: profile=${activeProfile.displayName}, physical=${currentScreenW}x${currentScreenH}, encoding=$resStr @ $targetFps FPS, dpi=$currentDpi")

        try {
            val (codec, inputSurface) = createAndConfigureEncoder(encWidth, encHeight, targetFps, targetBitrate)
            mediaCodec = codec

            val mainHandler = Handler(Looper.getMainLooper())
            virtualDisplay = mediaProjection?.createVirtualDisplay(
                "CarCast_MirrorDisplay",
                encWidth,
                encHeight,
                currentDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                inputSurface,
                null,
                mainHandler
            )

            isRunning.set(true)
            isReconfiguring.set(false)
            _senderState.value = _senderState.value.copy(
                status = SenderStatus.ENCODING,
                encoderActive = true,
                resolution = resStr,
                encoderName = activeEncoderName,
                decoderName = receiverCaps.decoderName,
                qualityProfileName = if (autoDowngraded) "Auto (720p Fallback)" else activeProfile.displayName,
                reverseTouchActive = CarCastAccessibilityService.isRunning
            )

            // Send metadata packet to receiver
            val metaJson = CastProtocol.buildMetaJson(encWidth, encHeight, targetFps, activeEncoderName, targetBitrate / 1000L)
            try {
                wsClient?.send(metaJson)
                Log.i(TAG, "Sent stream metadata to Car LCD: $metaJson")
            } catch (e: Exception) {
                Log.w(TAG, "Failed to send meta json: ${e.message}")
            }

            startEncoderDrainLoop()
            requestKeyframeFromCodec()
            Log.i(TAG, "Hardware Screen Capture encoder active ($resStr @ $targetFps FPS, enc=$activeEncoderName)")
        } catch (e: Exception) {
            val err = e.message ?: e.javaClass.simpleName
            Log.e(TAG, "Failed to start MediaCodec encoder: $err\n${e.stackTraceToString()}", e)
            _senderState.value = _senderState.value.copy(
                status = SenderStatus.FAILED,
                errorMessage = "Encoder initialization error: $err"
            )
            stopStreaming()
        }
    }

    private fun registerDisplayListener() {
        val dm = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: return
        displayListener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) {}
            override fun onDisplayRemoved(displayId: Int) {}
            override fun onDisplayChanged(displayId: Int) {
                if (displayId == Display.DEFAULT_DISPLAY) {
                    checkAndHandleDisplayOrientationChange()
                }
            }
        }
        dm.registerDisplayListener(displayListener, Handler(Looper.getMainLooper()))
    }

    private fun unregisterDisplayListener() {
        displayListener?.let {
            val dm = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
            dm?.unregisterDisplayListener(it)
        }
        displayListener = null
    }

    private fun checkAndHandleDisplayOrientationChange(force: Boolean = false) {
        if (!isRunning.get() || isReconfiguring.get()) return

        val dm = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: return
        val defaultDisplay = dm.getDisplay(Display.DEFAULT_DISPLAY) ?: return
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        defaultDisplay.getRealMetrics(metrics)

        val newScreenW = if (metrics.widthPixels > 0) metrics.widthPixels else return
        val newScreenH = if (metrics.heightPixels > 0) metrics.heightPixels else return
        val newDpi = if (metrics.densityDpi > 0) metrics.densityDpi else DisplayMetrics.DENSITY_DEFAULT

        val (baseDim, targetFps) = selectEffectiveBaseDim(activeProfile, newScreenW, newScreenH)
        val targetBitrate = when (activeProfile) {
            QualityProfile.FULL_HD -> 8_500_000
            QualityProfile.HD -> 4_500_000
            QualityProfile.SMOOTH -> 6_000_000
            QualityProfile.AUTO -> if (baseDim >= 1080 && !autoDowngraded) 7_500_000 else 4_500_000
        }
        val (newEncW, newEncH) = calculateEncodingDimensions(newScreenW, newScreenH, baseDim)

        if (force || newEncW != currentEncWidth || newEncH != currentEncHeight) {
            Log.i(TAG, "[ROTATION/RESCALE] Screen ${currentScreenW}x${currentScreenH} -> ${newScreenW}x${newScreenH}, encoding ${currentEncWidth}x${currentEncHeight} -> ${newEncW}x${newEncH}")
            reconfigureEncoderForNewDimensions(newScreenW, newScreenH, newEncW, newEncH, newDpi, targetFps, targetBitrate)
        }
    }

    private fun reconfigureEncoderForNewDimensions(
        newScreenW: Int,
        newScreenH: Int,
        newEncW: Int,
        newEncH: Int,
        newDpi: Int,
        targetFps: Int,
        targetBitrate: Int
    ) {
        if (isReconfiguring.getAndSet(true)) return
        senderSessionId.incrementAndGet()
        videoSendQueue.clear()
        dropUntilNextKey = false

        Log.i(TAG, "[RECONFIGURE] Reconfiguring encoder for ${newEncW}x${newEncH} @ $targetFps FPS...")
        try {
            // 1. Stop and release old codec
            try {
                mediaCodec?.stop()
                mediaCodec?.release()
            } catch (e: Exception) {
                Log.w(TAG, "Error stopping old encoder during reconfiguration: ${e.message}")
            }
            mediaCodec = null

            // 2. Configure and start new codec
            currentTargetBitrate = targetBitrate
            activeTargetFps = targetFps
            val (newCodec, newInputSurface) = createAndConfigureEncoder(newEncW, newEncH, targetFps, targetBitrate)
            mediaCodec = newCodec

            // 3. Resize VirtualDisplay and set new surface
            val vd = virtualDisplay
            val mainHandler = Handler(Looper.getMainLooper())
            if (vd != null) {
                try {
                    vd.resize(newEncW, newEncH, newDpi)
                    vd.surface = newInputSurface
                } catch (e: Exception) {
                    Log.w(TAG, "VirtualDisplay resize failed, recreating: ${e.message}")
                    try { vd.release() } catch (_: Exception) {}
                    virtualDisplay = mediaProjection?.createVirtualDisplay(
                        "CarCast_MirrorDisplay",
                        newEncW,
                        newEncH,
                        newDpi,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                        newInputSurface,
                        null,
                        mainHandler
                    )
                }
            } else {
                virtualDisplay = mediaProjection?.createVirtualDisplay(
                    "CarCast_MirrorDisplay",
                    newEncW,
                    newEncH,
                    newDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    newInputSurface,
                    null,
                    mainHandler
                )
            }

            // 4. Update dimension state and reset cached SPS/PPS
            currentScreenW = newScreenW
            currentScreenH = newScreenH
            currentEncWidth = newEncW
            currentEncHeight = newEncH
            currentDpi = newDpi
            cachedSpsPps = null

            val resStr = "${newEncW}x${newEncH}"
            _senderState.value = _senderState.value.copy(
                resolution = resStr,
                encoderName = activeEncoderName,
                qualityProfileName = if (autoDowngraded) "Auto (720p Fallback)" else activeProfile.displayName,
                reverseTouchActive = CarCastAccessibilityService.isRunning
            )

            // 5. Send updated metadata to Car LCD
            val metaJson = CastProtocol.buildMetaJson(newEncW, newEncH, targetFps, activeEncoderName, targetBitrate / 1000L)
            try {
                wsClient?.send(metaJson)
                Log.i(TAG, "[RECONFIGURE] Transmitted updated metadata to Car LCD: $metaJson")
            } catch (e: Exception) {
                Log.w(TAG, "Failed to send reconfiguration meta json: ${e.message}")
            }

            // 6. Resume drain loop and request immediate IDR keyframe
            isReconfiguring.set(false)
            startEncoderDrainLoop()
            requestKeyframeFromCodec()
            Log.i(TAG, "[RECONFIGURE] Reconfiguration completed successfully to $resStr")
        } catch (e: Exception) {
            isReconfiguring.set(false)
            Log.e(TAG, "[RECONFIGURE] Failed to reconfigure encoder", e)
        }
    }

    private fun startEncoderDrainLoop() {
        val mySessionId = senderSessionId.incrementAndGet()
        videoSendQueue.clear()
        dropUntilNextKey = false

        Thread({
            val codec = mediaCodec ?: return@Thread
            val bufferInfo = MediaCodec.BufferInfo()
            var lastKeyDropDrainMs = 0L

            while (isRunning.get() && !isReconfiguring.get() && senderSessionId.get() == mySessionId) {
                val dequeStartNs = System.nanoTime()
                val outputIndex = try {
                    codec.dequeueOutputBuffer(bufferInfo, 10_000)
                } catch (_: Exception) {
                    break
                }

                if (outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    try {
                        val fmt = codec.outputFormat
                        val fmtW = if (fmt.containsKey(MediaFormat.KEY_WIDTH)) fmt.getInteger(MediaFormat.KEY_WIDTH) else currentEncWidth
                        val fmtH = if (fmt.containsKey(MediaFormat.KEY_HEIGHT)) fmt.getInteger(MediaFormat.KEY_HEIGHT) else currentEncHeight
                        val cropLeft = if (fmt.containsKey("crop-left")) fmt.getInteger("crop-left") else 0
                        val cropRight = if (fmt.containsKey("crop-right")) fmt.getInteger("crop-right") else (fmtW - 1)
                        val cropTop = if (fmt.containsKey("crop-top")) fmt.getInteger("crop-top") else 0
                        val cropBottom = if (fmt.containsKey("crop-bottom")) fmt.getInteger("crop-bottom") else (fmtH - 1)
                        val realW = (cropRight - cropLeft + 1).coerceAtLeast(16)
                        val realH = (cropBottom - cropTop + 1).coerceAtLeast(16)
                        if (realW != currentEncWidth || realH != currentEncHeight) {
                            currentEncWidth = realW
                            currentEncHeight = realH
                            val realRes = "${realW}x${realH}"
                            _senderState.value = _senderState.value.copy(resolution = realRes)
                            wsClient?.takeIf { it.isOpen }?.send(
                                CastProtocol.buildMetaJson(realW, realH, activeTargetFps, activeEncoderName, currentTargetBitrate / 1000L)
                            )
                            Log.i(TAG, "[FORMAT] Actual hardware output size: $realRes")
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "Failed inspecting output format: ${e.message}")
                    }
                    continue
                }

                if (outputIndex >= 0) {
                    val outputBuffer = codec.getOutputBuffer(outputIndex)
                    val nowMs = System.currentTimeMillis()
                    if (outputBuffer != null && bufferInfo.size > 0) {
                        outputBuffer.position(bufferInfo.offset)
                        outputBuffer.limit(bufferInfo.offset + bufferInfo.size)

                        val chunk = ByteArray(bufferInfo.size)
                        outputBuffer.get(chunk)

                        val isConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        val isKey = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0

                        if (isConfig) {
                            cachedSpsPps = chunk.clone()
                            Log.d(TAG, "Cached SPS/PPS config bytes (${chunk.size} bytes)")
                        } else {
                            capturedFramesTotal.incrementAndGet()
                            val encDeltaUs = (System.nanoTime() / 1000L) - bufferInfo.presentationTimeUs
                            val sampleMs = if (encDeltaUs in 200L..250_000L) {
                                encDeltaUs / 1000f
                            } else {
                                ((System.nanoTime() - dequeStartNs) / 1_000_000f).coerceIn(0.2f, 50f)
                            }
                            avgEncodeTimeMs = if (avgEncodeTimeMs <= 0f) sampleMs else (avgEncodeTimeMs * 0.85f + sampleMs * 0.15f)
                        }

                        val payload = if (isKey && cachedSpsPps != null && !isConfigData(chunk, 0, chunk.size)) {
                            val combined = ByteArray(cachedSpsPps!!.size + chunk.size)
                            System.arraycopy(cachedSpsPps!!, 0, combined, 0, cachedSpsPps!!.size)
                            System.arraycopy(chunk, 0, combined, cachedSpsPps!!.size, chunk.size)
                            combined
                        } else {
                            chunk
                        }

                        if (isConfig) {
                            while (!videoSendQueue.offer(QueuedVideoFrame(payload, false, true, nowMs))) {
                                val evicted = videoSendQueue.poll() ?: break
                                if (!evicted.isConfig) totalDroppedFrames.incrementAndGet()
                            }
                        } else if (isKey) {
                            // An IDR keyframe starts a brand-new reference chain; evict stale P-frames if backed up
                            val ws = wsClient
                            if (videoSendQueue.size >= 2 || (ws != null && ws.hasBufferedData() && nowMs - lastKeyDropDrainMs > 250L)) {
                                val preservedConfigs = ArrayList<QueuedVideoFrame>()
                                val drained = ArrayList<QueuedVideoFrame>(8)
                                videoSendQueue.drainTo(drained)
                                for (item in drained) {
                                    if (item.isConfig) preservedConfigs.add(item) else totalDroppedFrames.incrementAndGet()
                                }
                                preservedConfigs.forEach { videoSendQueue.offer(it) }
                                lastKeyDropDrainMs = nowMs
                            }
                            dropUntilNextKey = false
                            if (!videoSendQueue.offer(QueuedVideoFrame(payload, true, false, nowMs))) {
                                videoSendQueue.poll()
                                videoSendQueue.offer(QueuedVideoFrame(payload, true, false, nowMs))
                            }
                        } else {
                            // P-frame: never break the reference chain by dropping a lone P-frame and letting later P-frames through
                            if (dropUntilNextKey) {
                                totalDroppedFrames.incrementAndGet()
                            } else if (!videoSendQueue.offer(QueuedVideoFrame(payload, false, false, nowMs))) {
                                dropUntilNextKey = true
                                totalDroppedFrames.incrementAndGet()
                                requestKeyframeFromCodecThrottled()
                            }
                        }
                    }
                    try {
                        codec.releaseOutputBuffer(outputIndex, false)
                    } catch (_: Exception) {}
                }
            }
        }, "CarCast_EncoderDrain").start()

        Thread({
            var framesCount = _senderState.value.framesSent
            var bytesCount = _senderState.value.bytesSent
            var lastFramesCount = framesCount
            var lastCapturedCount = capturedFramesTotal.get()
            var lastBytesCount = bytesCount
            var lastDroppedCount = totalDroppedFrames.get()
            var lastStateUpdate = System.currentTimeMillis()
            var lastPingMs = 0L
            var cleanSecondsStreak = 0
            var severeCongestionStreak = 0
            var latestCapturedFps = 0
            var latestSentFps = 0
            var latestBitrateKbps = 0L

            while (isRunning.get() && !isReconfiguring.get() && senderSessionId.get() == mySessionId) {
                val frame = try {
                    videoSendQueue.poll(50, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    break
                }

                val ws = wsClient
                if (frame != null && ws != null && ws.isOpen) {
                    val now = System.currentTimeMillis()
                    if (frame.isConfig || frame.isKey) {
                        if (frame.isKey) dropUntilNextKey = false
                        try {
                            ws.send(frame.data)
                            if (!frame.isConfig) {
                                framesCount++
                                bytesCount += frame.data.size
                            }
                        } catch (_: Exception) {}
                    } else {
                        val ageMs = now - frame.capturedAtMs
                        val congested = (videoSendQueue.size >= 5 && ws.hasBufferedData()) || ageMs > 220L
                        if (dropUntilNextKey || congested) {
                            dropUntilNextKey = true
                            totalDroppedFrames.incrementAndGet()
                            requestKeyframeFromCodecThrottled()
                        } else {
                            try {
                                ws.send(frame.data)
                                framesCount++
                                bytesCount += frame.data.size
                            } catch (_: Exception) {}
                        }
                    }
                }

                val now = System.currentTimeMillis()
                if (ws != null && ws.isOpen && now - lastPingMs >= 500L) {
                    lastPingMs = now
                    try {
                        ws.send(CastProtocol.buildPingJson(now))
                        ws.send(
                            CastProtocol.buildPerfStatsJson(
                                CastProtocol.SenderPerfStats(
                                    captureFps = latestCapturedFps,
                                    encodedFps = latestSentFps,
                                    encWidth = currentEncWidth,
                                    encHeight = currentEncHeight,
                                    bitrateKbps = latestBitrateKbps,
                                    encodeTimeMs = avgEncodeTimeMs,
                                    networkRttMs = networkRttMs,
                                    senderQueueSize = videoSendQueue.size,
                                    droppedFrames = totalDroppedFrames.get(),
                                    encoderName = activeEncoderName,
                                    profileLabel = if (autoDowngraded) "Auto (720p Fallback)" else activeProfile.displayName
                                )
                            )
                        )
                    } catch (_: Exception) {}
                }

                if (now - lastStateUpdate >= 1000L) {
                    val elapsedSec = ((now - lastStateUpdate) / 1000f).coerceAtLeast(0.1f)
                    val curCaptured = capturedFramesTotal.get()
                    val curDropped = totalDroppedFrames.get()
                    latestSentFps = ((framesCount - lastFramesCount) / elapsedSec).roundToInt().coerceAtLeast(0)
                    latestCapturedFps = ((curCaptured - lastCapturedCount) / elapsedSec).roundToInt().coerceAtLeast(latestSentFps)
                    latestBitrateKbps = (((bytesCount - lastBytesCount) * 8) / (elapsedSec * 1000f)).toLong().coerceAtLeast(0)
                    val recentDrops = curDropped - lastDroppedCount

                    lastFramesCount = framesCount
                    lastCapturedCount = curCaptured
                    lastBytesCount = bytesCount
                    lastDroppedCount = curDropped
                    lastStateUpdate = now

                    // Two-stage adaptive control in AUTO mode: adapt bitrate cleanly first, resolution last (with recovery)
                    if (activeProfile == QualityProfile.AUTO) {
                        if (recentDrops > 3L || (networkRttMs > 45f && currentTargetBitrate > 3_500_000)) {
                            cleanSecondsStreak = 0
                            val steppedDown = when {
                                currentTargetBitrate > 6_000_000 -> 5_500_000
                                currentTargetBitrate > 4_200_000 -> 4_000_000
                                else -> 3_000_000
                            }
                            if (steppedDown < currentTargetBitrate) {
                                adjustEncoderBitrate(steppedDown)
                            }
                            if (currentTargetBitrate <= 3_500_000 && recentDrops > 18L) {
                                severeCongestionStreak++
                                if (severeCongestionStreak >= 3 && !autoDowngraded && currentEncWidth > 720) {
                                    Log.w(TAG, "[AUTO:QUALITY] Sustained severe congestion ($recentDrops drops/s). Stepping down to 720p HD...")
                                    autoDowngraded = true
                                    severeCongestionStreak = 0
                                    Handler(Looper.getMainLooper()).post {
                                        checkAndHandleDisplayOrientationChange(force = true)
                                    }
                                }
                            } else {
                                severeCongestionStreak = 0
                            }
                        } else if (recentDrops == 0L && networkRttMs < 25f) {
                            severeCongestionStreak = 0
                            cleanSecondsStreak++
                            if (cleanSecondsStreak >= 4 && currentTargetBitrate < 7_500_000 && !autoDowngraded) {
                                val steppedUp = minOf(7_500_000, currentTargetBitrate + 1_000_000)
                                adjustEncoderBitrate(steppedUp)
                                cleanSecondsStreak = 0
                            } else if (autoDowngraded && cleanSecondsStreak >= 12) {
                                Log.i(TAG, "[AUTO:QUALITY] Network stabilized. Recovering back to full native resolution...")
                                autoDowngraded = false
                                cleanSecondsStreak = 0
                                Handler(Looper.getMainLooper()).post {
                                    checkAndHandleDisplayOrientationChange(force = true)
                                }
                            }
                        }
                    }

                    _senderState.value = _senderState.value.copy(
                        status = SenderStatus.STREAMING,
                        framesSent = framesCount,
                        bytesSent = bytesCount,
                        droppedFrames = curDropped,
                        fps = latestSentFps,
                        captureFps = latestCapturedFps,
                        bitrateKbps = latestBitrateKbps,
                        encodeTimeMs = avgEncodeTimeMs,
                        networkRttMs = networkRttMs,
                        senderQueueSize = videoSendQueue.size,
                        encoderName = activeEncoderName,
                        decoderName = receiverCaps.decoderName,
                        qualityProfileName = if (autoDowngraded) "Auto (720p Fallback)" else activeProfile.displayName,
                        reverseTouchActive = CarCastAccessibilityService.isRunning,
                        audioCaptureActive = isAudioActive.get() && receiverAudioEnabled,
                        receiverAudioPaused = !receiverAudioEnabled
                    )
                }
            }
        }, "CarCast_NetSender").start()
    }

    private fun isConfigData(data: ByteArray, offset: Int, length: Int): Boolean {
        if (length > 4 && data[offset] == 0.toByte() && data[offset + 1] == 0.toByte() &&
            data[offset + 2] == 0.toByte() && data[offset + 3] == 1.toByte()) {
            val nalType = (data[offset + 4].toInt() and 0x1F)
            return nalType == 7 || nalType == 8
        }
        return false
    }

    private fun startForegroundNotification() {
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification: Notification = NotificationCompat.Builder(this, CarCastApplication.NOTIFICATION_CHANNEL_ID)
            .setContentTitle("CarCast Screen Mirroring")
            .setContentText("Streaming screen & audio to Car LCD...")
            .setSmallIcon(android.R.drawable.ic_menu_slideshow)
            .setOngoing(true)
            .setContentIntent(pendingIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun stopStreaming() {
        val wasRunning = isRunning.getAndSet(false)
        senderSessionId.incrementAndGet()
        videoSendQueue.clear()
        unregisterDisplayListener()
        stopAudioCapture()
        try { virtualDisplay?.release() } catch (ignored: Exception) {}
        try { mediaCodec?.stop(); mediaCodec?.release() } catch (ignored: Exception) {}
        try { mediaProjection?.stop() } catch (ignored: Exception) {}
        try { wsClient?.close() } catch (ignored: Exception) {}
        virtualDisplay = null
        mediaCodec = null
        mediaProjection = null
        wsClient = null

        if (wasRunning) {
            _senderState.value = _senderState.value.copy(
                status = SenderStatus.IDLE,
                encoderActive = false,
                fps = 0,
                captureFps = 0,
                bitrateKbps = 0L,
                senderQueueSize = 0,
                audioCaptureActive = false
            )
        }

        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        super.onDestroy()
        stopStreaming()
    }
}
