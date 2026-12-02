package com.carcast.mirror.engine.androidcast

/**
 * Shared protocol message builders, parsers, H.264 NAL inspection helpers, and
 * resolution/bitrate adaptation logic used across Android Sender, Android Receiver,
 * and unit tests without duplicating string parsing.
 */
object CastProtocol {

    data class StreamMeta(
        val width: Int,
        val height: Int,
        val fps: Int,
        val encoderName: String = "",
        val bitrateKbps: Long = 0L
    )

    data class ReceiverCapabilities(
        val maxWidth: Int = 1920,
        val maxHeight: Int = 1088,
        val maxFps: Int = 60,
        val maxMacroblocks: Int = 8192,
        val supportsLowLatency: Boolean = false,
        val decoderName: String = "Hardware AVC"
    )

    data class SenderPerfStats(
        val captureFps: Int = 0,
        val encodedFps: Int = 0,
        val encWidth: Int = 0,
        val encHeight: Int = 0,
        val bitrateKbps: Long = 0L,
        val encodeTimeMs: Float = 0f,
        val networkRttMs: Float = 0f,
        val senderQueueSize: Int = 0,
        val droppedFrames: Long = 0L,
        val encoderName: String = "",
        val profileLabel: String = ""
    )

    fun buildMetaJson(
        width: Int,
        height: Int,
        fps: Int,
        encoderName: String = "",
        bitrateKbps: Long = 0L
    ): String {
        val safeEncoder = encoderName.replace("\"", "")
        return """{"type":"meta","width":$width,"height":$height,"fps":$fps,"encoder":"$safeEncoder","bitrateKbps":$bitrateKbps}"""
    }

    fun parseMeta(message: String): StreamMeta? {
        if (!message.contains("\"meta\"")) return null
        val w = extractInt(message, "width") ?: return null
        val h = extractInt(message, "height") ?: return null
        if (w <= 0 || h <= 0) return null
        val fps = extractInt(message, "fps") ?: 30
        val encoder = extractString(message, "encoder") ?: ""
        val bitrate = extractLong(message, "bitrateKbps") ?: 0L
        return StreamMeta(w, h, fps, encoder, bitrate)
    }

    fun buildCapabilitiesJson(caps: ReceiverCapabilities): String {
        val safeDec = caps.decoderName.replace("\"", "")
        return """{"type":"capabilities","maxWidth":${caps.maxWidth},"maxHeight":${caps.maxHeight},"maxFps":${caps.maxFps},"maxMacroblocks":${caps.maxMacroblocks},"supportsLowLatency":${caps.supportsLowLatency},"decoder":"$safeDec"}"""
    }

    fun parseCapabilities(message: String): ReceiverCapabilities? {
        if (!message.contains("\"capabilities\"")) return null
        return ReceiverCapabilities(
            maxWidth = extractInt(message, "maxWidth") ?: 1920,
            maxHeight = extractInt(message, "maxHeight") ?: 1088,
            maxFps = extractInt(message, "maxFps") ?: 60,
            maxMacroblocks = extractInt(message, "maxMacroblocks") ?: 8192,
            supportsLowLatency = extractBoolean(message, "supportsLowLatency") ?: false,
            decoderName = extractString(message, "decoder") ?: "Hardware AVC"
        )
    }

    fun buildPingJson(tsMs: Long): String = """{"type":"ping","ts":$tsMs}"""
    fun buildPongJson(tsMs: Long): String = """{"type":"pong","ts":$tsMs}"""

    fun parsePingTs(message: String): Long? {
        if (!message.contains("\"ping\"")) return null
        return extractLong(message, "ts")
    }

    fun parsePongTs(message: String): Long? {
        if (!message.contains("\"pong\"")) return null
        return extractLong(message, "ts")
    }

    fun buildPerfStatsJson(stats: SenderPerfStats): String {
        val safeEnc = stats.encoderName.replace("\"", "")
        val safeProfile = stats.profileLabel.replace("\"", "")
        val encMs = ((stats.encodeTimeMs * 10f).toInt()) / 10f
        val rttMs = ((stats.networkRttMs * 10f).toInt()) / 10f
        return """{"type":"perf_stats","captureFps":${stats.captureFps},"encodedFps":${stats.encodedFps},"encWidth":${stats.encWidth},"encHeight":${stats.encHeight},"bitrateKbps":${stats.bitrateKbps},"encodeTimeMs":$encMs,"rttMs":$rttMs,"senderQueue":${stats.senderQueueSize},"dropped":${stats.droppedFrames},"encoder":"$safeEnc","profile":"$safeProfile"}"""
    }

    fun parsePerfStats(message: String): SenderPerfStats? {
        if (!message.contains("\"perf_stats\"")) return null
        return SenderPerfStats(
            captureFps = extractInt(message, "captureFps") ?: 0,
            encodedFps = extractInt(message, "encodedFps") ?: 0,
            encWidth = extractInt(message, "encWidth") ?: 0,
            encHeight = extractInt(message, "encHeight") ?: 0,
            bitrateKbps = extractLong(message, "bitrateKbps") ?: 0L,
            encodeTimeMs = extractFloat(message, "encodeTimeMs") ?: 0f,
            networkRttMs = extractFloat(message, "rttMs") ?: 0f,
            senderQueueSize = extractInt(message, "senderQueue") ?: 0,
            droppedFrames = extractLong(message, "dropped") ?: 0L,
            encoderName = extractString(message, "encoder") ?: "",
            profileLabel = extractString(message, "profile") ?: ""
        )
    }

    /**
     * Calculates hardware macroblock-aligned encoding dimensions preserving source aspect ratio.
     * Never upscales beyond the phone's native pixel dimensions and respects AVC Level caps.
     */
    fun calculateEncodingDimensions(
        screenW: Int,
        screenH: Int,
        targetShortDim: Int,
        maxLongDimOverride: Int? = null
    ): Pair<Int, Int> {
        val maxLongDim = maxLongDimOverride ?: if (targetShortDim >= 1080) 1920 else 1280
        val maxShortDim = targetShortDim

        val isPortrait = screenW <= screenH
        val longScreen = if (isPortrait) screenH else screenW
        val shortScreen = if (isPortrait) screenW else screenH

        val scale = minOf(
            maxLongDim.toDouble() / longScreen.coerceAtLeast(1),
            maxShortDim.toDouble() / shortScreen.coerceAtLeast(1),
            1.0 // Never upscale!
        )

        val scaledW = (screenW * scale)
        val scaledH = (screenH * scale)

        // Align to 16-pixel macroblock boundaries without exceeding screen pixel size unnecessarily
        val encWidth = (((scaledW + 15.0) / 16.0).toInt() * 16).coerceAtLeast(16)
        val encHeight = (((scaledH + 15.0) / 16.0).toInt() * 16).coerceAtLeast(16)
        return Pair(encWidth, encHeight)
    }

    /**
     * Scans Annex-B H.264 NAL headers within the first 128 bytes to determine if a packet
     * is an IDR Keyframe (NAL type 5) or SPS config (NAL type 7).
     */
    fun containsIdrOrSps(data: ByteArray, offset: Int = 0, length: Int = data.size): Boolean {
        val end = minOf(offset + length, data.size)
        val scanLimit = minOf(end - 4, offset + 128)
        var i = offset
        while (i < scanLimit) {
            if (data[i] == 0.toByte() && data[i + 1] == 0.toByte()) {
                val nalIndex = when {
                    data[i + 2] == 1.toByte() -> i + 3
                    i + 3 < end && data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte() -> i + 4
                    else -> -1
                }
                if (nalIndex in offset until end) {
                    val nalType = data[nalIndex].toInt() and 0x1F
                    if (nalType == 5 || nalType == 7 || nalType == 8) {
                        return true
                    }
                    i = nalIndex + 1
                    continue
                }
            }
            i++
        }
        return false
    }

    /**
     * Remaps normalized (xRatio, yRatio) touch coordinates relative to the video SurfaceView
     * accounting for explicit user display rotation (0, 90, 180, 270).
     */
    fun mapTouchCoordinates(xRatio: Float, yRatio: Float, rotationDegrees: Int): Pair<Float, Float> {
        val cx = xRatio.coerceIn(0f, 1f)
        val cy = yRatio.coerceIn(0f, 1f)
        return when (((rotationDegrees % 360) + 360) % 360) {
            90 -> Pair(cy, 1f - cx)
            180 -> Pair(1f - cx, 1f - cy)
            270 -> Pair(1f - cy, cx)
            else -> Pair(cx, cy)
        }
    }

    private fun extractInt(json: String, key: String): Int? =
        Regex(""""$key"\s*:\s*(-?\d+)""").find(json)?.groupValues?.getOrNull(1)?.toIntOrNull()

    private fun extractLong(json: String, key: String): Long? =
        Regex(""""$key"\s*:\s*(-?\d+)""").find(json)?.groupValues?.getOrNull(1)?.toLongOrNull()

    private fun extractFloat(json: String, key: String): Float? =
        Regex(""""$key"\s*:\s*(-?\d+(?:\.\d+)?)""").find(json)?.groupValues?.getOrNull(1)?.toFloatOrNull()

    private fun extractBoolean(json: String, key: String): Boolean? =
        Regex(""""$key"\s*:\s*(true|false)""", RegexOption.IGNORE_CASE)
            .find(json)?.groupValues?.getOrNull(1)?.equals("true", ignoreCase = true)

    private fun extractString(json: String, key: String): String? =
        Regex(""""$key"\s*:\s*"([^"]*)"""").find(json)?.groupValues?.getOrNull(1)
}
