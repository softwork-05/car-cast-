package com.carcast.mirror

import android.graphics.Color
import android.graphics.Paint
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import android.view.Surface
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.carcast.mirror.engine.androidcast.AndroidCastListener
import com.carcast.mirror.engine.androidcast.AndroidCastServer
import com.carcast.mirror.engine.androidcast.CastProtocol
import com.carcast.mirror.engine.decoder.HardwareVideoDecoder
import com.carcast.mirror.model.ConnectedClient
import org.java_websocket.client.WebSocketClient
import org.java_websocket.handshake.ServerHandshake
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

@RunWith(AndroidJUnit4::class)
class HardwarePipelineBenchmarkTest {

    companion object {
        private const val TAG = "CARCAST_HW_BENCH"
    }

    @Test
    fun benchmarkRealHardwareEncodeTransportDecodeLoopOnDevice() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val width = 720
        val height = 1600
        val targetFps = 30
        val targetBitrate = 7_500_000
        val totalFramesToSend = 90 // 3 seconds @ 30 FPS

        val outputTexture = SurfaceTexture(42).apply {
            setDefaultBufferSize(width, height)
        }
        val framesConsumedByTexture = AtomicInteger(0)
        outputTexture.setOnFrameAvailableListener {
            try {
                it.updateTexImage()
                framesConsumedByTexture.incrementAndGet()
            } catch (_: Exception) {}
        }
        val outputSurface = Surface(outputTexture)

        val decoder = HardwareVideoDecoder()
        val caps = decoder.queryCapabilities()
        Log.i(TAG, "Device=${Build.MODEL} Caps=$caps")

        val serverPort = 18080
        val connectLatch = CountDownLatch(1)
        val pongLatch = CountDownLatch(5)
        val rttSamplesMs = mutableListOf<Double>()
        val pongSentMs = AtomicLong(0L)

        var castServer: AndroidCastServer? = null
        val listener = object : AndroidCastListener {
            override fun onClientConnected(client: ConnectedClient) {
                Log.i(TAG, "Server connected client=${client.ipAddress}")
            }

            override fun onStreamStarted(client: ConnectedClient) {
                if (!decoder.isReady) {
                    decoder.init(outputSurface, width, height)
                }
            }

            override fun onStreamMeta(width: Int, height: Int) {
                if (!decoder.isReady || decoder.currentWidth != width || decoder.currentHeight != height) {
                    decoder.init(outputSurface, width, height)
                }
            }

            override fun onVideoData(data: ByteArray, offset: Int, length: Int, ptsUs: Long) {
                decoder.enqueueFrame(data, offset, length, ptsUs)
            }

            override fun onAudioData(data: ByteArray, offset: Int, length: Int) {}
            override fun onClientDisconnected() {}
        }

        castServer = AndroidCastServer(context, serverPort, listener).apply {
            setReceiverAudioEnabled(false) // Verify Mirroring Audio default OFF
            setReceiverCapabilities(caps)
            start()
        }

        val wsClient = object : WebSocketClient(URI("ws://127.0.0.1:$serverPort")) {
            override fun onOpen(handshakedata: ServerHandshake?) {
                connectLatch.countDown()
            }

            override fun onMessage(message: String?) {
                if (message == null) return
                val pong = CastProtocol.parsePongTs(message)
                if (pong != null) {
                    val sample = (System.nanoTime() - pongSentMs.get()) / 1_000_000.0
                    synchronized(rttSamplesMs) { rttSamplesMs.add(sample) }
                    pongLatch.countDown()
                }
            }

            override fun onClose(code: Int, reason: String?, remote: Boolean) {}
            override fun onError(ex: Exception?) {
                Log.e(TAG, "WS client error: ${ex?.message}")
            }
        }.apply {
            isTcpNoDelay = true
            connect()
        }

        try {
            assertTrue("WebSocket did not connect in time", connectLatch.await(5, TimeUnit.SECONDS))

            // 1. Measure WebSocket Ping-Pong RTT with TCP_NODELAY
            repeat(5) {
                pongSentMs.set(System.nanoTime())
                wsClient.send(CastProtocol.buildPingJson(System.currentTimeMillis()))
                Thread.sleep(40)
            }
            assertTrue("Did not receive all pong replies", pongLatch.await(3, TimeUnit.SECONDS))

            // 2. Initialize real hardware AVC encoder using tuned CarCast parameters
            val infos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            val hwEncInfo = infos.firstOrNull { info ->
                info.isEncoder &&
                    info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, true) } &&
                    !info.name.startsWith("c2.android.", true) &&
                    !info.name.startsWith("OMX.google.", true)
            }
            val encoder = if (hwEncInfo != null) {
                MediaCodec.createByCodecName(hwEncInfo.name)
            } else {
                MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            }
            val encName = encoder.name

            val encCaps = encoder.codecInfo.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
            val supportsHigh = encCaps.profileLevels.any { it.profile == MediaCodecInfo.CodecProfileLevel.AVCProfileHigh }
            val supportsVbr = encCaps.encoderCapabilities?.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR) == true
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, targetBitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, targetFps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                if (supportsHigh) {
                    setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh)
                    setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel41)
                }
                if (supportsVbr) {
                    setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N_MR1) {
                    setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                }
            }
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val inputSurface = encoder.createInputSurface()
            encoder.start()

            decoder.init(outputSurface, width, height)
            wsClient.send(CastProtocol.buildMetaJson(width, height, targetFps, encName, targetBitrate / 1000L))

            val totalBytesSent = AtomicLong(0L)
            val encodedFramesCount = AtomicInteger(0)
            val drainDone = CountDownLatch(1)
            val startWallMs = System.currentTimeMillis()
            var cachedConfig: ByteArray? = null

            val drainThread = Thread {
                val info = MediaCodec.BufferInfo()
                while (encodedFramesCount.get() < totalFramesToSend && System.currentTimeMillis() - startWallMs < 10_000L) {
                    val idx = encoder.dequeueOutputBuffer(info, 10_000)
                    if (idx >= 0) {
                        val buf = encoder.getOutputBuffer(idx)
                        if (buf != null && info.size > 0) {
                            buf.position(info.offset)
                            buf.limit(info.offset + info.size)
                            val bytes = ByteArray(info.size)
                            buf.get(bytes)
                            val isCfg = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                            val isKey = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                            if (isCfg) {
                                cachedConfig = bytes.clone()
                                wsClient.send(bytes)
                            } else {
                                val out = if (isKey && cachedConfig != null && !CastProtocol.containsIdrOrSps(bytes, 0, 16)) {
                                    cachedConfig!! + bytes
                                } else {
                                    bytes
                                }
                                wsClient.send(out)
                                totalBytesSent.addAndGet(out.size.toLong())
                                encodedFramesCount.incrementAndGet()
                            }
                        }
                        encoder.releaseOutputBuffer(idx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                    }
                }
                drainDone.countDown()
            }.apply { start() }

            val bgPaint = Paint().apply { color = Color.rgb(18, 22, 32) }
            val textPaint = Paint().apply {
                color = Color.WHITE
                textSize = 36f
                isAntiAlias = true
            }
            val subPaint = Paint().apply {
                color = Color.rgb(0, 229, 255)
                textSize = 24f
                isAntiAlias = true
            }

            // Render dynamic crisp UI + text frames @ ~30 FPS
            for (i in 0 until totalFramesToSend) {
                val canvas = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    inputSurface.lockHardwareCanvas()
                } else {
                    inputSurface.lockCanvas(null)
                }
                canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bgPaint)
                val scrollY = (i * 18) % 600
                canvas.drawText("CarCast 1080p Sharpness & Latency Benchmark #$i", 40f, 220f + scrollY, textPaint)
                canvas.drawText("Small readable text: RS 1,250 • Pick-up: Gulberg III", 40f, 270f + scrollY, subPaint)
                inputSurface.unlockCanvasAndPost(canvas)
                Thread.sleep(33)
            }
            try { encoder.signalEndOfInputStream() } catch (_: Exception) {}

            drainDone.await(5, TimeUnit.SECONDS)
            Thread.sleep(300) // Allow trailing frames to finish hardware decode

            val elapsedSec = ((System.currentTimeMillis() - startWallMs) / 1000.0).coerceAtLeast(0.1)
            val measuredBitrateMbps = (totalBytesSent.get() * 8.0) / (elapsedSec * 1_000_000.0)
            val avgRttMs = synchronized(rttSamplesMs) { rttSamplesMs.average() }

            Log.i(
                TAG,
                "BENCH_RESULT: device=${Build.MODEL} enc=$encName dec=${decoder.decoderName} " +
                    "actualRes=${decoder.currentWidth}x${decoder.currentHeight} " +
                    "encoded=${encodedFramesCount.get()} rendered=${decoder.framesRendered} " +
                    "dropped=${decoder.droppedFrames} bitrateMbps=${"%.2f".format(measuredBitrateMbps)} " +
                    "avgDecodeMs=${"%.2f".format(decoder.avgDecodeTimeMs)} avgWsRttMs=${"%.2f".format(avgRttMs)}"
            )

            assertEquals(width, decoder.currentWidth)
            assertEquals(height, decoder.currentHeight)
            assertTrue("Expected >= 60 encoded frames, got ${encodedFramesCount.get()}", encodedFramesCount.get() >= 60)
            assertTrue("Expected >= 50 rendered frames on hardware decoder, got ${decoder.framesRendered}", decoder.framesRendered >= 50)
            assertEquals("Expected zero dropped frames during clean 30 FPS benchmark", 0L, decoder.droppedFrames)

            try {
                encoder.stop()
                encoder.release()
                inputSurface.release()
            } catch (_: Exception) {}
        } finally {
            try { wsClient.close() } catch (_: Exception) {}
            try { decoder.stop() } catch (_: Exception) {}
            try { outputSurface.release() } catch (_: Exception) {}
            try { outputTexture.release() } catch (_: Exception) {}
            try { castServer.stop() } catch (_: Exception) {}
        }
    }
}
