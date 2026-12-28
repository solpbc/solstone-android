// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.watch.courier

import java.time.Instant
import java.time.ZoneId

data class TimestampedAudioFrame(
    val timestampEpochMs: Long,
    val data: ByteArray,
    val durationMs: Long,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is TimestampedAudioFrame) return false
        return timestampEpochMs == other.timestampEpochMs &&
            durationMs == other.durationMs &&
            data.contentEquals(other.data)
    }

    override fun hashCode(): Int {
        var result = timestampEpochMs.hashCode()
        result = 31 * result + durationMs.hashCode()
        result = 31 * result + data.contentHashCode()
        return result
    }
}

data class CompletedWatchWindow(
    val startEpochMs: Long,
    val endEpochMs: Long,
    val frameCount: Int,
    val zoneId: String = ZoneId.systemDefault().id,
    val utcOffsetSeconds: Int = ZoneId.systemDefault().rules.getOffset(Instant.ofEpochMilli(startEpochMs)).totalSeconds,
)

class WatchWindowPump(
    private val windowMs: Long = WatchCourierProtocol.WINDOW_MS,
    private val onWindowComplete: (CompletedWatchWindow) -> Unit,
) {
    var receiving: Boolean = false
        private set

    private var currentWindowStartEpochMs: Long? = null
    private var currentZoneId: ZoneId? = null
    private var currentFrameCount: Int = 0
    private var currentDurationMs: Long = 0L
    private var lastFrameStartEpochMs: Long? = null
    private var lastFrameEndEpochMs: Long? = null

    @Synchronized
    fun start() {
        receiving = true
        currentWindowStartEpochMs = null
        currentZoneId = null
        currentFrameCount = 0
        currentDurationMs = 0L
        lastFrameStartEpochMs = null
        lastFrameEndEpochMs = null
    }

    @Synchronized
    fun opensNewWindow(frameStartEpochMs: Long): Boolean {
        return receiving && startsNewWindow(frameStartEpochMs)
    }

    /** A full window ends, and so does one whose clock was set back, so no window's clock runs backwards. */
    private fun startsNewWindow(frameStartEpochMs: Long): Boolean {
        val windowStart = currentWindowStartEpochMs ?: return false
        val lastStart = lastFrameStartEpochMs
        return frameStartEpochMs >= windowStart + windowMs ||
            lastStart != null && frameStartEpochMs < lastStart - CLOCK_STEP_MS
    }

    @Synchronized
    fun feed(frameStartEpochMs: Long, durationMs: Long): Boolean {
        if (!receiving) return false

        if (currentWindowStartEpochMs == null) {
            currentWindowStartEpochMs = frameStartEpochMs
            currentZoneId = ZoneId.systemDefault()
        }
        if (startsNewWindow(frameStartEpochMs)) {
            rotate(frameStartEpochMs)
        }

        currentFrameCount++
        currentDurationMs += durationMs
        lastFrameStartEpochMs = frameStartEpochMs
        lastFrameEndEpochMs = frameStartEpochMs + durationMs
        return true
    }

    @Synchronized
    fun stop() {
        if (!receiving) return
        receiving = false
        val completed = makeCompletedWindow()
        if (completed != null) {
            onWindowComplete(completed)
        }
    }

    private fun rotate(nextFrameEpochMs: Long) {
        val completed = makeCompletedWindow()
        currentWindowStartEpochMs = nextFrameEpochMs
        currentZoneId = ZoneId.systemDefault()
        if (completed != null) {
            onWindowComplete(completed)
        }
    }

    private fun makeCompletedWindow(): CompletedWatchWindow? {
        val start = currentWindowStartEpochMs ?: return null
        if (currentFrameCount == 0) {
            return null
        }
        // A small step back can leave the last frame ending before the window began.
        val end = lastFrameEndEpochMs?.let { if (it > start) it else start + currentDurationMs }
            ?: (start + windowMs)
        val zone = currentZoneId ?: ZoneId.systemDefault()
        val offset = zone.rules.getOffset(Instant.ofEpochMilli(start)).totalSeconds
        val completed = CompletedWatchWindow(
            startEpochMs = start,
            endEpochMs = end,
            frameCount = currentFrameCount,
            zoneId = zone.id,
            utcOffsetSeconds = offset,
        )
        currentFrameCount = 0
        currentDurationMs = 0L
        lastFrameStartEpochMs = null
        lastFrameEndEpochMs = null
        currentWindowStartEpochMs = null
        currentZoneId = null
        return completed
    }

    private companion object {
        /** Frames read in a burst share a clock reading; only a clock that was changed goes back this far. */
        const val CLOCK_STEP_MS = 1_000L
    }
}
