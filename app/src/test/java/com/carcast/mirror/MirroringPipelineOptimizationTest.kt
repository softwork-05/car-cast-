package com.carcast.mirror

import com.carcast.mirror.engine.androidcast.CastProtocol
import com.carcast.mirror.model.DisplayConfig
import com.carcast.mirror.model.QualityProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MirroringPipelineOptimizationTest {

    @Test
    fun `never upscales a 720p native phone and preserves aspect ratio`() {
        val (w, h) = CastProtocol.calculateEncodingDimensions(720, 1600, targetShortDim = 1080)
        assertEquals(720, w)
        assertEquals(1600, h)
        assertTrue(w % 16 == 0 && h % 16 == 0)
    }

    @Test
    fun `encodes 1080x2400 portrait phone at crisp 864x1920 Full HD without distortion`() {
        val (w, h) = CastProtocol.calculateEncodingDimensions(1080, 2400, targetShortDim = 1080)
        assertEquals(864, w)
        assertEquals(1920, h)
        val srcAspect = 1080f / 2400f
        val encAspect = w.toFloat() / h.toFloat()
        assertEquals(srcAspect, encAspect, 0.01f)
    }

    @Test
    fun `encodes landscape 2400x1080 cleanly within Full HD bounds`() {
        val (w, h) = CastProtocol.calculateEncodingDimensions(2400, 1080, targetShortDim = 1080)
        assertEquals(1920, w)
        assertEquals(864, h)
    }

    @Test
    fun `round trips stream meta, capabilities, ping pong, and perf stats via pure Kotlin helpers`() {
        val metaJson = CastProtocol.buildMetaJson(864, 1920, 30, "OMX.Exynos.AVC.Encoder", 7500L)
        val parsedMeta = CastProtocol.parseMeta(metaJson)
        assertNotNull(parsedMeta)
        assertEquals(864, parsedMeta!!.width)
        assertEquals(1920, parsedMeta.height)
        assertEquals(30, parsedMeta.fps)
        assertEquals("OMX.Exynos.AVC.Encoder", parsedMeta.encoderName)
        assertEquals(7500L, parsedMeta.bitrateKbps)

        val caps = CastProtocol.ReceiverCapabilities(
            maxWidth = 1920,
            maxHeight = 1088,
            maxFps = 60,
            maxMacroblocks = 8192,
            supportsLowLatency = true,
            decoderName = "OMX.Exynos.avc.dec"
        )
        val parsedCaps = CastProtocol.parseCapabilities(CastProtocol.buildCapabilitiesJson(caps))
        assertNotNull(parsedCaps)
        assertEquals("OMX.Exynos.avc.dec", parsedCaps!!.decoderName)
        assertEquals(true, parsedCaps.supportsLowLatency)
        assertEquals(60, parsedCaps.maxFps)

        val pingJson = CastProtocol.buildPingJson(123456789L)
        assertEquals(123456789L, CastProtocol.parsePingTs(pingJson))
        val pongJson = CastProtocol.buildPongJson(123456789L)
        assertEquals(123456789L, CastProtocol.parsePongTs(pongJson))

        val stats = CastProtocol.SenderPerfStats(
            captureFps = 30,
            encodedFps = 29,
            encWidth = 720,
            encHeight = 1600,
            bitrateKbps = 6850L,
            encodeTimeMs = 7.4f,
            networkRttMs = 4.2f,
            senderQueueSize = 1,
            droppedFrames = 2L,
            encoderName = "OMX.Exynos.AVC.Encoder",
            profileLabel = "Auto Quality"
        )
        val parsedStats = CastProtocol.parsePerfStats(CastProtocol.buildPerfStatsJson(stats))
        assertNotNull(parsedStats)
        assertEquals(30, parsedStats!!.captureFps)
        assertEquals(29, parsedStats.encodedFps)
        assertEquals(720, parsedStats.encWidth)
        assertEquals(1600, parsedStats.encHeight)
        assertEquals(6850L, parsedStats.bitrateKbps)
        assertEquals(1, parsedStats.senderQueueSize)
        assertEquals(2L, parsedStats.droppedFrames)
    }

    @Test
    fun `correctly distinguishes H264 IDR and SPS frames from dependent P frames`() {
        val idrFourByte = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x65, 0x88.toByte(), 0x10)
        val spsFourByte = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x67, 0x64, 0x00, 0x28)
        val idrThreeByte = byteArrayOf(0x00, 0x00, 0x01, 0x25, 0x11, 0x22)
        val pFrameFourByte = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x41, 0x9A.toByte(), 0x22)

        assertTrue(CastProtocol.containsIdrOrSps(idrFourByte))
        assertTrue(CastProtocol.containsIdrOrSps(spsFourByte))
        assertTrue(CastProtocol.containsIdrOrSps(idrThreeByte))
        assertFalse(CastProtocol.containsIdrOrSps(pFrameFourByte))
    }

    @Test
    fun `reverse touch coordinate remapping accurately handles 0 90 180 and 270 degree rotations`() {
        val (x0, y0) = CastProtocol.mapTouchCoordinates(0.25f, 0.75f, 0)
        assertEquals(0.25f, x0, 0.001f)
        assertEquals(0.75f, y0, 0.001f)

        val (x90, y90) = CastProtocol.mapTouchCoordinates(0.2f, 0.8f, 90)
        assertEquals(0.8f, x90, 0.001f)
        assertEquals(0.8f, y90, 0.001f)

        val (x180, y180) = CastProtocol.mapTouchCoordinates(0.25f, 0.75f, 180)
        assertEquals(0.75f, x180, 0.001f)
        assertEquals(0.25f, y180, 0.001f)

        val (x270, y270) = CastProtocol.mapTouchCoordinates(0.2f, 0.8f, 270)
        assertEquals(0.2f, x270, 0.001f)
        assertEquals(0.2f, y270, 0.001f)
    }

    @Test
    fun `display config preserves default muted mirroring audio and smooth initial 30fps auto preset`() {
        val cfg = DisplayConfig()
        assertTrue(cfg.isAudioMuted)
        assertFalse(cfg.isMirroringAudioEnabled)
        assertFalse(cfg.autoHideQrOnInteraction)
        assertFalse(cfg.showPerformanceMonitor)
        assertEquals(QualityProfile.AUTO, cfg.qualityProfile)
        assertEquals(30, QualityProfile.AUTO.targetFps)
        assertEquals(7_500_000, QualityProfile.AUTO.defaultBitrate)
    }
}
