package com.carcast.mirror

import com.carcast.mirror.engine.androidcast.AndroidCastServer
import com.carcast.mirror.engine.decoder.LowLatencyAudioTrack
import com.carcast.mirror.model.AspectRatioMode
import com.carcast.mirror.model.DisplayConfig
import com.carcast.mirror.model.QualityProfile
import com.carcast.mirror.model.StreamResolution
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReceiverAudioControlTest {

    @Test
    fun testDefaultConfigPrioritizesBackgroundMusicMode() {
        val defaultConfig = DisplayConfig()
        assertTrue("First install must default to isAudioMuted=true (Audio OFF)", defaultConfig.isAudioMuted)
        assertFalse("Mirroring Audio must default OFF to keep LCD background music uninterrupted", defaultConfig.isMirroringAudioEnabled)
    }

    @Test
    fun testAudioToggleIsIndependentOfVideoQualityAndResolution() {
        val initial = DisplayConfig(
            aspectRatioMode = AspectRatioMode.FILL,
            resolution = StreamResolution.RES_1080P,
            qualityProfile = QualityProfile.FULL_HD,
            isAudioMuted = true,
            audioVolume = 0.8f
        )

        val audioEnabled = initial.copy(isAudioMuted = false)
        assertTrue(audioEnabled.isMirroringAudioEnabled)
        assertEquals(AspectRatioMode.FILL, audioEnabled.aspectRatioMode)
        assertEquals(StreamResolution.RES_1080P, audioEnabled.resolution)
        assertEquals(QualityProfile.FULL_HD, audioEnabled.qualityProfile)
        assertEquals(0.8f, audioEnabled.audioVolume, 0.001f)

        val qualityChanged = audioEnabled.copy(
            resolution = StreamResolution.RES_720P,
            qualityProfile = QualityProfile.SMOOTH
        )
        assertTrue("Changing video resolution/profile must preserve Mirroring Audio state", qualityChanged.isMirroringAudioEnabled)
        assertEquals(StreamResolution.RES_720P, qualityChanged.resolution)
        assertEquals(QualityProfile.SMOOTH, qualityChanged.qualityProfile)
    }

    @Test
    fun testLowLatencyAudioTrackDoesNotInitOrAcquireFocusWhenMuted() {
        // Without Android Context, test pure state guards on LowLatencyAudioTrack
        val track = LowLatencyAudioTrack(context = null)
        assertTrue("Track must start muted by default", track.isMuted)
        assertFalse("Track must be inactive initially", track.isAudioActive)
        assertFalse("Track must never hold AudioFocus initially", track.hasAudioFocus)

        // Calling init() while muted must remain inactive and hold no focus
        track.init()
        assertFalse("init() while muted must not activate AudioTrack", track.isAudioActive)
        assertFalse("init() while muted must not acquire AudioFocus", track.hasAudioFocus)

        // Feeding PCM data while muted must drop packets cleanly without counting/queueing
        val samplePcm = ByteArray(1024) { 0x11 }
        track.playAudio(samplePcm, 0, samplePcm.size)
        assertEquals(0L, track.packetsReceived.get())
        assertEquals(0L, track.bytesReceived.get())
    }

    @Test
    fun testLowLatencyAudioTrackMuteUnmuteGuards() {
        val track = LowLatencyAudioTrack(context = null)

        // Switching to unmuted updates mute state without creating AudioTrack while idle
        track.setMuted(false)
        assertFalse(track.isMuted)
        assertFalse("No AudioTrack should exist before init/incoming audio", track.isAudioActive)

        // Switching back to muted cleans up and preserves zero focus
        track.setMuted(true)
        assertTrue(track.isMuted)
        assertFalse(track.isAudioActive)
        assertFalse(track.hasAudioFocus)
    }

    @Test
    fun testAudioControlJsonProtocolPayload() {
        val offJson = AndroidCastServer.buildAudioControlJson(false)
        val onJson = AndroidCastServer.buildAudioControlJson(true)

        assertEquals("""{"type":"audio_control","enabled":false}""", offJson)
        assertEquals("""{"type":"audio_control","enabled":true}""", onJson)

        assertEquals(false, AndroidCastServer.parseAudioControlEnabled(offJson))
        assertEquals(true, AndroidCastServer.parseAudioControlEnabled(onJson))
        assertEquals(false, AndroidCastServer.parseAudioControlEnabled("""{ "type": "audio_control", "enabled" : FALSE }"""))
        assertNull(AndroidCastServer.parseAudioControlEnabled("""{"type":"meta","width":1080,"height":1920}"""))
    }

    @Test
    fun testAudioPacketIdentification() {
        val validAudio = byteArrayOf('A'.code.toByte(), 'U'.code.toByte(), 0x01, 0x02)
        val h264Frame = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x65)

        assertTrue(AndroidCastServer.isAudioPacket(validAudio))
        assertFalse(AndroidCastServer.isAudioPacket(h264Frame))
    }
}
