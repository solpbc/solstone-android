// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.screen

data class ScreenRecordInfo(
    val id: String,
    val captureStartEpochMs: Long,
    val zoneId: String,
    val utcOffsetSeconds: Int,
    val windowStartEpochMs: Long,
    val windowEndEpochMs: Long,
    val width: Int,
    val height: Int,
    val bitRate: Int = ScreenConstants.BIT_RATE,
    val frameRate: Int = ScreenConstants.FRAME_RATE,
    val encoder: String = "h264",
    val container: String = "mp4",
    val openEndEpochMs: Long? = null,
    val sampleDurationMs: Long? = null,
    val firstFrameEpochMs: Long? = null,
) {
    private val cutoffEpochMs get() = minOf(openEndEpochMs ?: windowEndEpochMs, windowEndEpochMs)

    /** Never before the recording began, whatever the frame's own time says. */
    private val firstEpochMs get() = maxOf(firstFrameEpochMs ?: captureStartEpochMs, captureStartEpochMs)

    /**
     * How much to keep from the first frame on, or null for all of it. A cut-off that reads as no later than the first
     * frame can't say where to cut: that frame came just after it, or the clock was set back while recording. Keeping
     * them all is safe: each frame is checked against the screen lock before it is written, and a stop sets the
     * cut-off and lets go of the display in one step.
     */
    fun keptSpanMs(): Long? = (cutoffEpochMs - firstEpochMs).takeIf { it > 0L }

    /** Where the recording sits in time. The first frame is always inside it, and its end is always after its start. */
    fun captureBounds(durationMs: Long): Pair<Long, Long> {
        val end = if (keptSpanMs() == null) windowEndEpochMs else cutoffEpochMs
        val first = minOf(firstEpochMs, end - 1L)
        return first to minOf(first + durationMs, end).coerceAtLeast(first + 1L)
    }

    fun serialize(): String = buildString {
        appendLine("id=$id")
        appendLine("captureStartEpochMs=$captureStartEpochMs")
        appendLine("zoneId=$zoneId")
        appendLine("utcOffsetSeconds=$utcOffsetSeconds")
        appendLine("windowStartEpochMs=$windowStartEpochMs")
        appendLine("windowEndEpochMs=$windowEndEpochMs")
        appendLine("width=$width")
        appendLine("height=$height")
        appendLine("bitRate=$bitRate")
        appendLine("frameRate=$frameRate")
        appendLine("encoder=$encoder")
        appendLine("container=$container")
        if (openEndEpochMs != null) {
            appendLine("openEndEpochMs=$openEndEpochMs")
        }
        if (sampleDurationMs != null && sampleDurationMs > 0L) {
            appendLine("sampleDurationMs=$sampleDurationMs")
        }
        if (firstFrameEpochMs != null) {
            appendLine("firstFrameEpochMs=$firstFrameEpochMs")
        }
    }

    companion object {
        fun parse(text: String): ScreenRecordInfo? {
            val map = text.lines()
                .filter { it.contains("=") }
                .associate { line ->
                    val idx = line.indexOf('=')
                    line.substring(0, idx).trim() to line.substring(idx + 1).trim()
                }
            val id = map["id"] ?: return null
            val captureStart = map["captureStartEpochMs"]?.toLongOrNull() ?: return null
            val zoneId = map["zoneId"] ?: return null
            val utcOffsetSeconds = map["utcOffsetSeconds"]?.toIntOrNull() ?: return null
            val windowStart = map["windowStartEpochMs"]?.toLongOrNull() ?: return null
            val windowEnd = map["windowEndEpochMs"]?.toLongOrNull() ?: return null
            val width = map["width"]?.toIntOrNull() ?: return null
            val height = map["height"]?.toIntOrNull() ?: return null
            val bitRate = map["bitRate"]?.toIntOrNull() ?: ScreenConstants.BIT_RATE
            val frameRate = map["frameRate"]?.toIntOrNull() ?: ScreenConstants.FRAME_RATE
            val encoder = map["encoder"] ?: "h264"
            val container = map["container"] ?: "mp4"
            val openEndEpochMs = map["openEndEpochMs"]?.toLongOrNull()
            val sampleDurationMs = map["sampleDurationMs"]?.toLongOrNull()
            val firstFrameEpochMs = map["firstFrameEpochMs"]?.toLongOrNull()
            return ScreenRecordInfo(
                id = id,
                captureStartEpochMs = captureStart,
                zoneId = zoneId,
                utcOffsetSeconds = utcOffsetSeconds,
                windowStartEpochMs = windowStart,
                windowEndEpochMs = windowEnd,
                width = width,
                height = height,
                bitRate = bitRate,
                frameRate = frameRate,
                encoder = encoder,
                container = container,
                openEndEpochMs = openEndEpochMs,
                sampleDurationMs = sampleDurationMs,
                firstFrameEpochMs = firstFrameEpochMs,
            )
        }
    }
}
