package com.carcast.mirror.engine.decoder

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.util.Log
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Low-latency PCM receiver audio player for CarCast Android mirroring.
 *
 * Audio isolation guarantees:
 * - Never initializes AudioTrack or requests AudioFocus while [isMuted] is true
 *   (Background Music Mode), ensuring Car LCD background music/radio/Spotify plays uninterrupted.
 * - Immediately stops/releases AudioTrack, clears queued frames, and abandons AudioFocus when muted.
 * - Never modifies global device media volume or dispatches media pause keys to other apps.
 */
class LowLatencyAudioTrack(private val context: Context? = null) {

    companion object {
        private const val TAG = "CarCast_AudioTrack"
        const val SAMPLE_RATE = 44100
        const val CHANNEL_CONFIG = AudioFormat.CHANNEL_OUT_STEREO
        const val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT
        private const val MAX_QUEUE_CAPACITY = 16 // ~180ms max buffer to eliminate lag
        private const val TARGET_JITTER_DEPTH = 6 // ~70ms target jitter buffer
    }

    private val stateLock = Any()
    private var audioTrack: AudioTrack? = null
    private val isPlaying = AtomicBoolean(false)

    // Default to muted (Audio OFF — Background Music Mode) until explicitly enabled by user config
    @Volatile
    var isMuted: Boolean = true
        private set

    @Volatile
    private var currentVolume = 1.0f

    // Audio Focus
    private var audioFocusRequest: Any? = null // AudioFocusRequest on API 26+

    // Queue & Playback Thread
    private val audioQueue = ArrayBlockingQueue<ByteArray>(MAX_QUEUE_CAPACITY)
    private var playbackThread: Thread? = null

    // Statistics
    val packetsReceived = AtomicLong(0L)
    val bytesReceived = AtomicLong(0L)
    val packetsPlayed = AtomicLong(0L)

    val isAudioActive: Boolean
        get() = isPlaying.get() && audioTrack != null && !isMuted

    val hasAudioFocus: Boolean
        get() = audioFocusRequest != null

    fun init() {
        synchronized(stateLock) {
            if (isMuted) {
                Log.i(TAG, "[AUDIO:OFF] Skipping AudioTrack creation and AudioFocus request (Background Music Mode)")
                stopInternal()
                return
            }
            if (isPlaying.get() && audioTrack != null) {
                return
            }

            try {
                stopInternal()

                val minBufferSize = AudioTrack.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT)
                // Use 3x minBufferSize to prevent underruns on varied Android hardware
                val bufferSize = maxOf(minBufferSize * 3, 8192)

                val attributes = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()

                val format = AudioFormat.Builder()
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(CHANNEL_CONFIG)
                    .setEncoding(AUDIO_FORMAT)
                    .build()

                // Request AudioFocus ONLY when Mirroring Audio is explicitly ON and ready to play
                requestAudioFocus(attributes)

                val track = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    AudioTrack.Builder()
                        .setAudioAttributes(attributes)
                        .setAudioFormat(format)
                        .setBufferSizeInBytes(bufferSize)
                        .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .build()
                } else {
                    @Suppress("DEPRECATION")
                    AudioTrack(
                        AudioManager.STREAM_MUSIC,
                        SAMPLE_RATE,
                        CHANNEL_CONFIG,
                        AUDIO_FORMAT,
                        bufferSize,
                        AudioTrack.MODE_STREAM
                    )
                }

                audioTrack = track

                if (track.state != AudioTrack.STATE_INITIALIZED) {
                    Log.e(TAG, "AudioTrack failed to initialize (state=${track.state})")
                    stopInternal()
                    return
                }

                track.setVolume(currentVolume)
                track.play()
                isPlaying.set(true)

                // Start dedicated background playback thread with empty queue (zero stale backlog)
                startPlaybackThread()

                Log.i(TAG, "LowLatencyAudioTrack initialized and playing (44.1kHz Stereo PCM, bufferSize=$bufferSize)")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to initialize AudioTrack: ${e.message}", e)
                stopInternal()
            }
        }
    }

    private fun requestAudioFocus(attributes: AudioAttributes) {
        if (isMuted) return
        val audioManager = context?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val focusReq = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(attributes)
                    .setAcceptsDelayedFocusGain(true)
                    .setOnAudioFocusChangeListener { focusChange ->
                        Log.d(TAG, "AudioFocus changed: $focusChange")
                        when (focusChange) {
                            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                                try { audioTrack?.setVolume(currentVolume * 0.25f) } catch (_: Exception) {}
                            }
                            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
                            AudioManager.AUDIOFOCUS_LOSS -> {
                                try { audioTrack?.setVolume(0f) } catch (_: Exception) {}
                            }
                            AudioManager.AUDIOFOCUS_GAIN -> {
                                if (!isMuted) {
                                    try { audioTrack?.setVolume(currentVolume) } catch (_: Exception) {}
                                }
                            }
                        }
                    }
                    .build()
                audioManager.requestAudioFocus(focusReq)
                audioFocusRequest = focusReq
            } else {
                @Suppress("DEPRECATION")
                audioManager.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to acquire AudioFocus: ${e.message}")
        }
    }

    private fun abandonAudioFocus() {
        val audioManager = context?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: run {
            audioFocusRequest = null
            return
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                (audioFocusRequest as? AudioFocusRequest)?.let {
                    audioManager.abandonAudioFocusRequest(it)
                }
            } else {
                @Suppress("DEPRECATION")
                audioManager.abandonAudioFocus(null)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error abandoning AudioFocus: ${e.message}")
        }
        audioFocusRequest = null
    }

    private fun startPlaybackThread() {
        audioQueue.clear()
        playbackThread = Thread({
            Log.i(TAG, "Audio playback worker thread started")
            while (isPlaying.get() && !isMuted) {
                try {
                    val chunk = audioQueue.poll(50, TimeUnit.MILLISECONDS) ?: continue
                    val track = audioTrack ?: break

                    if (!isMuted && track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                        var offset = 0
                        var remaining = chunk.size
                        while (remaining > 0 && isPlaying.get() && !isMuted) {
                            val written = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                                track.write(chunk, offset, remaining, AudioTrack.WRITE_BLOCKING)
                            } else {
                                track.write(chunk, offset, remaining)
                            }
                            if (written > 0) {
                                offset += written
                                remaining -= written
                                bytesReceived.addAndGet(written.toLong())
                            } else {
                                break
                            }
                        }
                        packetsPlayed.incrementAndGet()
                    }
                } catch (e: InterruptedException) {
                    break
                } catch (e: Exception) {
                    Log.w(TAG, "Error writing audio chunk to AudioTrack: ${e.message}")
                }
            }
            Log.i(TAG, "Audio playback worker thread exited")
        }, "CarCast_AudioPlaybackWorker").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    fun playAudio(pcmData: ByteArray, offset: Int, length: Int) {
        if (isMuted || !isPlaying.get() || audioTrack == null || length <= 0) return

        packetsReceived.incrementAndGet()

        // Low latency jitter management:
        // If queue exceeds target depth, drop the oldest frame to prevent accumulation of audio lag
        while (audioQueue.size >= TARGET_JITTER_DEPTH) {
            audioQueue.poll()
        }

        val chunk = ByteArray(length)
        System.arraycopy(pcmData, offset, chunk, 0, length)
        audioQueue.offer(chunk)
    }

    fun setVolume(volume: Float) {
        synchronized(stateLock) {
            this.currentVolume = volume.coerceIn(0f, 1f)
            try {
                if (!isMuted) {
                    audioTrack?.setVolume(currentVolume)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Error setting volume: ${e.message}")
            }
            Unit
        }
    }

    fun setMuted(muted: Boolean) {
        synchronized(stateLock) {
            this.isMuted = muted
            if (muted) {
                // Stop AudioTrack completely and abandon AudioFocus so Car LCD music stays uninterrupted
                stopInternal()
                Log.i(TAG, "[AUDIO:OFF] Mirroring audio muted -> released AudioTrack & abandoned AudioFocus")
            } else {
                // Clear any stale buffered packets before playback resumes on next audio packet
                audioQueue.clear()
                try {
                    audioTrack?.setVolume(currentVolume)
                } catch (e: Exception) {
                    Log.w(TAG, "Error setting volume while unmuting: ${e.message}")
                }
                Log.i(TAG, "[AUDIO:ON] Mirroring audio enabled (volume=$currentVolume)")
            }
            Unit
        }
    }

    fun stop() {
        synchronized(stateLock) {
            stopInternal()
        }
    }

    private fun stopInternal() {
        isPlaying.set(false)
        playbackThread?.interrupt()

        // Pause/flush/stop before join so WRITE_BLOCKING unblocks immediately without stalling
        val track = audioTrack
        try {
            track?.pause()
            track?.flush()
            track?.stop()
        } catch (_: Exception) {}

        try {
            playbackThread?.join(300)
        } catch (_: Exception) {}
        playbackThread = null
        audioQueue.clear()

        try {
            track?.release()
        } catch (e: Exception) {
            Log.w(TAG, "Error releasing AudioTrack: ${e.message}")
        } finally {
            audioTrack = null
        }
        abandonAudioFocus()
    }
}
