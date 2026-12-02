package com.carcast.mirror.engine.decoder

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import android.view.Surface
import com.carcast.mirror.engine.androidcast.CastProtocol
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class HardwareVideoDecoder {

    companion object {
        private const val TAG = "CarCast_VideoDecoder"
        private const val MIME_TYPE = MediaFormat.MIMETYPE_VIDEO_AVC // H.264
        private const val TIMEOUT_US = 10_000L
    }

    private var mediaCodec: MediaCodec? = null
    private val isConfigured = AtomicBoolean(false)
    private val isRunning = AtomicBoolean(false)
    private var attachedSurface: Surface? = null
    private val sessionSeq = AtomicLong(0L)

    var currentWidth = 1280; private set
    var currentHeight = 720; private set
    var decoderName: String = "Hardware AVC"; private set

    var framesDecoded: Long = 0L; private set
    var framesRendered: Long = 0L; private set
    var droppedFrames: Long = 0L; private set
    var fps: Int = 0; private set
    var avgDecodeTimeMs: Float = 0f; private set
    var lastError: String? = null; private set

    private data class EncodedPacket(
        val data: ByteArray,
        val ptsUs: Long,
        val arrivalMs: Long,
        val isConfig: Boolean,
        val isIdrOrSps: Boolean
    )

    private val frameQueue = ArrayBlockingQueue<EncodedPacket>(10)
    private val submitTimeByPts = ConcurrentHashMap<Long, Long>()
    @Volatile
    private var dropUntilNextKey = false
    private val lastKeyframeRequestMs = AtomicLong(0L)

    val queueDepth: Int
        get() = frameQueue.size

    private var lastFpsTimestamp = 0L
    private var framesSinceLastFps = 0

    var onResolutionChanged: ((Int, Int) -> Unit)? = null
    var onRequestKeyframe: (() -> Unit)? = null
    private var cachedSpsPps: ByteArray? = null

    val isReady: Boolean
        get() = isRunning.get() && mediaCodec != null

    fun queryCapabilities(): CastProtocol.ReceiverCapabilities {
        return try {
            val infos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            val hw = infos.firstOrNull { info ->
                !info.isEncoder &&
                    info.supportedTypes.any { it.equals(MIME_TYPE, ignoreCase = true) } &&
                    !info.name.startsWith("c2.android.", ignoreCase = true) &&
                    !info.name.startsWith("OMX.google.", ignoreCase = true)
            }
            val caps = hw?.getCapabilitiesForType(MIME_TYPE)
            val vc = caps?.videoCapabilities
            val maxW = vc?.supportedWidths?.upper?.coerceIn(720, 3840) ?: 1920
            val maxH = vc?.supportedHeights?.upper?.coerceIn(720, 2160) ?: 1088
            val maxFps = if (vc?.areSizeAndRateSupported(1280, 720, 60.0) == true) 60 else 30
            val lowLat = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && try {
                caps?.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency) == true
            } catch (_: Exception) { false }
            CastProtocol.ReceiverCapabilities(
                maxWidth = maxW,
                maxHeight = maxH,
                maxFps = maxFps,
                maxMacroblocks = ((maxW / 16) * (maxH / 16)).coerceAtLeast(3600),
                supportsLowLatency = lowLat,
                decoderName = hw?.name ?: "Hardware AVC"
            )
        } catch (_: Exception) {
            CastProtocol.ReceiverCapabilities()
        }
    }

    private fun findHardwareAvcDecoderInfo(): MediaCodecInfo? {
        return try {
            val infos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            infos.firstOrNull { info ->
                !info.isEncoder &&
                    info.supportedTypes.any { it.equals(MIME_TYPE, ignoreCase = true) } &&
                    !info.name.startsWith("c2.android.", ignoreCase = true) &&
                    !info.name.startsWith("OMX.google.", ignoreCase = true)
            }
        } catch (_: Exception) {
            null
        }
    }

    fun init(surface: Surface, width: Int = 1280, height: Int = 720) {
        if (!surface.isValid) {
            Log.w(TAG, "Cannot init decoder: provided Surface is not valid")
            return
        }
        // Avoid tearing down an already healthy decoder configured for the exact same surface and dimensions
        if (isReady && attachedSurface === surface && currentWidth == width && currentHeight == height) {
            return
        }

        currentWidth = width
        currentHeight = height
        attachedSurface = surface
        try {
            stop()
            val hwInfo = findHardwareAvcDecoderInfo()
            val codec = if (hwInfo != null) {
                MediaCodec.createByCodecName(hwInfo.name)
            } else {
                MediaCodec.createDecoderByType(MIME_TYPE)
            }
            decoderName = try { codec.name } catch (_: Exception) { "Hardware AVC" }
            val caps = try { codec.codecInfo.getCapabilitiesForType(MIME_TYPE) } catch (_: Exception) { null }
            val supportsLowLatency = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && try {
                caps?.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency) == true
            } catch (_: Exception) { false }

            val format = MediaFormat.createVideoFormat(MIME_TYPE, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_FRAME_RATE, 60)
                setInteger(MediaFormat.KEY_PRIORITY, 0)
                setInteger(MediaFormat.KEY_OPERATING_RATE, 60)
                if (supportsLowLatency && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                }
            }

            try {
                codec.configure(format, surface, null, 0)
            } catch (e: Exception) {
                Log.w(TAG, "Decoder low-latency config failed: ${e.message}, retrying standard config...")
                val safeFormat = MediaFormat.createVideoFormat(MIME_TYPE, width, height).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_FRAME_RATE, 60)
                }
                codec.configure(safeFormat, surface, null, 0)
            }
            codec.start()

            mediaCodec = codec
            isConfigured.set(true)
            isRunning.set(true)
            framesDecoded = 0L
            framesRendered = 0L
            droppedFrames = 0L
            avgDecodeTimeMs = 0f
            dropUntilNextKey = false
            submitTimeByPts.clear()
            Log.i(TAG, "Hardware H.264 MediaCodec decoder $decoderName started (${width}x${height}, lowLat=$supportsLowLatency)")

            // If we cached SPS/PPS from previous frames before surface was attached, feed it first!
            cachedSpsPps?.let { sps ->
                frameQueue.offer(EncodedPacket(sps, 0L, System.currentTimeMillis(), isConfig = true, isIdrOrSps = true))
            }

            startDecoderWorker()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to initialize MediaCodec decoder", e)
            lastError = "Init failed: ${e.message}"
            isConfigured.set(false)
        }
    }

    private fun startDecoderWorker() {
        val mySession = sessionSeq.incrementAndGet()
        Thread({
            while (isRunning.get() && sessionSeq.get() == mySession) {
                val codec = mediaCodec ?: break
                val packet = try {
                    frameQueue.poll(12, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    break
                }

                if (packet != null) {
                    if (!packet.isConfig && !packet.isIdrOrSps && dropUntilNextKey) {
                        droppedFrames++
                    } else {
                        try {
                            val inputIndex = codec.dequeueInputBuffer(TIMEOUT_US)
                            if (inputIndex >= 0) {
                                val inputBuffer: ByteBuffer? = codec.getInputBuffer(inputIndex)
                                inputBuffer?.clear()
                                inputBuffer?.put(packet.data)
                                val flags = if (packet.isConfig) MediaCodec.BUFFER_FLAG_CODEC_CONFIG else 0
                                val effectivePts = if (packet.ptsUs > 0L) packet.ptsUs else System.nanoTime() / 1000L
                                if (!packet.isConfig) {
                                    submitTimeByPts[effectivePts] = System.currentTimeMillis()
                                    if (submitTimeByPts.size > 32) {
                                        val oldestKey = submitTimeByPts.keys.minOrNull()
                                        if (oldestKey != null) submitTimeByPts.remove(oldestKey)
                                    }
                                    framesDecoded++
                                }
                                codec.queueInputBuffer(inputIndex, 0, packet.data.size, effectivePts, flags)
                                if (packet.isIdrOrSps) dropUntilNextKey = false
                            } else if (!packet.isConfig && !packet.isIdrOrSps) {
                                dropUntilNextKey = true
                                droppedFrames++
                                triggerKeyframeRecovery()
                            }
                        } catch (e: Exception) {
                            Log.e(TAG, "Error submitting frame to MediaCodec: ${e.message}")
                            lastError = "Decode error: ${e.message}"
                        }
                    }
                }

                drainOutput()
            }
        }, "CarCast_DecoderWorker").start()
    }

    private fun triggerKeyframeRecovery() {
        val now = System.currentTimeMillis()
        val prev = lastKeyframeRequestMs.get()
        if (now - prev >= 350L && lastKeyframeRequestMs.compareAndSet(prev, now)) {
            onRequestKeyframe?.invoke()
        }
    }

    fun decodeFrame(data: ByteArray, offset: Int, length: Int, ptsUs: Long) {
        enqueueFrame(data, offset, length, ptsUs)
    }

    /**
     * Enqueues incoming H.264 NAL payload without blocking the network selector thread.
     * Preserves SPS/PPS & IDR dependencies so frame shedding never smears P-frame macroblocks.
     */
    fun enqueueFrame(data: ByteArray, offset: Int, length: Int, ptsUs: Long) {
        if (length <= 0 || offset + length > data.size) return
        val copy = ByteArray(length)
        System.arraycopy(data, offset, copy, 0, length)

        val isConfig = isConfigData(copy, 0, copy.size)
        if (isConfig) {
            cachedSpsPps = copy.clone()
        }

        if (!isRunning.get() || mediaCodec == null) {
            return
        }

        val isIdrOrSps = isConfig || CastProtocol.containsIdrOrSps(copy, 0, copy.size)
        val packet = EncodedPacket(
            data = copy,
            ptsUs = ptsUs,
            arrivalMs = System.currentTimeMillis(),
            isConfig = isConfig,
            isIdrOrSps = isIdrOrSps
        )

        if (isConfig) {
            while (!frameQueue.offer(packet)) {
                val evicted = frameQueue.poll() ?: break
                if (!evicted.isConfig) droppedFrames++
            }
        } else if (isIdrOrSps) {
            // Fresh keyframe: flush stale queued P-frames so LCD snaps immediately to live state
            if (frameQueue.size >= 2) {
                val preserved = ArrayList<EncodedPacket>()
                val drained = ArrayList<EncodedPacket>(10)
                frameQueue.drainTo(drained)
                for (item in drained) {
                    if (item.isConfig) preserved.add(item) else droppedFrames++
                }
                preserved.forEach { frameQueue.offer(it) }
            }
            dropUntilNextKey = false
            if (!frameQueue.offer(packet)) {
                frameQueue.poll()
                frameQueue.offer(packet)
            }
        } else {
            if (dropUntilNextKey) {
                droppedFrames++
            } else if (!frameQueue.offer(packet)) {
                dropUntilNextKey = true
                droppedFrames++
                triggerKeyframeRecovery()
            }
        }
    }

    private fun drainOutput() {
        val codec = mediaCodec ?: return
        val bufferInfo = MediaCodec.BufferInfo()

        try {
            var outputIndex = codec.dequeueOutputBuffer(bufferInfo, 0)
            while (outputIndex >= 0 || outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                if (outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val newFormat = codec.outputFormat
                    val rawW = if (newFormat.containsKey(MediaFormat.KEY_WIDTH)) newFormat.getInteger(MediaFormat.KEY_WIDTH) else currentWidth
                    val rawH = if (newFormat.containsKey(MediaFormat.KEY_HEIGHT)) newFormat.getInteger(MediaFormat.KEY_HEIGHT) else currentHeight
                    val cropLeft = if (newFormat.containsKey("crop-left")) newFormat.getInteger("crop-left") else 0
                    val cropRight = if (newFormat.containsKey("crop-right")) newFormat.getInteger("crop-right") else (rawW - 1)
                    val cropTop = if (newFormat.containsKey("crop-top")) newFormat.getInteger("crop-top") else 0
                    val cropBottom = if (newFormat.containsKey("crop-bottom")) newFormat.getInteger("crop-bottom") else (rawH - 1)
                    val w = (cropRight - cropLeft + 1).coerceAtLeast(16)
                    val h = (cropBottom - cropTop + 1).coerceAtLeast(16)
                    Log.i(TAG, "Decoder output format changed: ${w}x${h}")
                    currentWidth = w
                    currentHeight = h
                    onResolutionChanged?.invoke(w, h)
                } else if (outputIndex >= 0) {
                    val submittedMs = submitTimeByPts.remove(bufferInfo.presentationTimeUs)
                    if (submittedMs != null) {
                        val decMs = (System.currentTimeMillis() - submittedMs).toFloat().coerceIn(0.2f, 200f)
                        avgDecodeTimeMs = if (avgDecodeTimeMs <= 0f) decMs else (avgDecodeTimeMs * 0.85f + decMs * 0.15f)
                    }
                    // Render directly to surface (render = true)
                    codec.releaseOutputBuffer(outputIndex, true)
                    framesRendered++
                    framesSinceLastFps++
                    val now = System.currentTimeMillis()
                    if (now - lastFpsTimestamp >= 1000) {
                        fps = framesSinceLastFps
                        framesSinceLastFps = 0
                        lastFpsTimestamp = now
                    }
                }
                outputIndex = codec.dequeueOutputBuffer(bufferInfo, 0)
            }
        } catch (e: Exception) {
            Log.w(TAG, "drainOutput exception: ${e.message}")
        }
    }

    private fun isConfigData(data: ByteArray, offset: Int, length: Int): Boolean {
        if (length > 4 && data[offset] == 0.toByte() && data[offset + 1] == 0.toByte() &&
            data[offset + 2] == 0.toByte() && data[offset + 3] == 1.toByte()) {
            val nalType = (data[offset + 4].toInt() and 0x1F)
            return nalType == 7 || nalType == 8
        }
        return false
    }

    fun stop() {
        isRunning.set(false)
        sessionSeq.incrementAndGet()
        frameQueue.clear()
        submitTimeByPts.clear()
        try {
            mediaCodec?.stop()
            mediaCodec?.release()
        } catch (e: Exception) {
            Log.w(TAG, "Error stopping MediaCodec", e)
        } finally {
            mediaCodec = null
            isConfigured.set(false)
        }
    }
}
