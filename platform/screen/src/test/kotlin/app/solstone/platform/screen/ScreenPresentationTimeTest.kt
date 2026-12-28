// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.screen

import kotlin.test.Test
import kotlin.test.assertEquals

class ScreenPresentationTimeTest {
    @Test
    fun resolutionCalculationClampsAndRoundsToEven() {
        val res1 = ScreenConstants.calculateResolution(1080, 1920)
        assertEquals(720 to 1280, res1)

        val res2 = ScreenConstants.calculateResolution(1920, 1080)
        assertEquals(1280 to 720, res2)

        val res3 = ScreenConstants.calculateResolution(721, 1281)
        assertEquals(720 to 1280, res3)

        val resZero = ScreenConstants.calculateResolution(0, 100)
        assertEquals(null, resZero)
    }

    private val second = 1_000_000L

    @Test
    fun aFramesAgeIsRightOnEitherClockAfterALongSleep() {
        val sinceBoot = 900_000L * second
        val awake = sinceBoot - 8L * 3_600L * second
        assertEquals(40_000L, screenFrameAgeUs(awake - 40_000L, awake, sinceBoot))
        assertEquals(40_000L, screenFrameAgeUs(sinceBoot - 40_000L, awake, sinceBoot))
        // Stamped for a moment that hasn't come yet.
        assertEquals(0L, screenFrameAgeUs(awake + 20_000L, awake, sinceBoot))
        assertEquals(0L, screenFrameAgeUs(sinceBoot + 20_000L, awake, sinceBoot))
        assertEquals(10L * second, screenFrameAgeUs(awake - 60L * second, awake, sinceBoot))
    }

    private fun recording(firstFrame: Long?, cutoff: Long? = 60_000L) = ScreenRecordInfo(
        id = "rec-1", captureStartEpochMs = 10_000L, zoneId = "UTC", utcOffsetSeconds = 0,
        windowStartEpochMs = 0L, windowEndEpochMs = 300_000L, width = 720, height = 1280,
        openEndEpochMs = cutoff, firstFrameEpochMs = firstFrame,
    )

    @Test
    fun aRecordingWithFramesAlwaysRunsForwardInsideItsOwnTime() {
        assertEquals(12_000L to 17_000L, recording(12_000L).captureBounds(5_000L))
        assertEquals(12_000L to 60_000L, recording(12_000L).captureBounds(90_000L))
        // The first frame reads as arriving at the cut-off, after it, or before the recording began.
        assertEquals(60_000L to 60_100L, recording(60_000L).captureBounds(100L))
        assertEquals(64_000L to 64_100L, recording(64_000L).captureBounds(100L))
        assertEquals(10_000L to 15_000L, recording(4_000L).captureBounds(5_000L))
        assertEquals(299_999L to 300_000L, recording(300_000L, cutoff = null).captureBounds(5_000L))
        // The clock was set back while it recorded.
        assertEquals(10_500L to 130_500L, recording(10_500L, cutoff = 9_000L).captureBounds(120_000L))
        assertEquals(10_500L to 300_000L, recording(10_500L, cutoff = 9_000L).captureBounds(600_000L))
    }

    @Test
    fun framesAreCutOnlyWhereTheCutOffCanSayWhere() {
        val samples = (0..9).map { ScreenSample(ptsUs = 7L * second + it * second, size = 1, offset = it.toLong(), isKeyFrame = it == 0) }
        fun kept(firstFrame: Long?, cutoff: Long?) =
            keptFrames(samples, recording(firstFrame, cutoff)).let { (frames, durationUs) -> frames.size to durationUs }
        assertEquals(10 to 10L * second, kept(12_000L, 60_000L))
        assertEquals(3 to 2_500_000L, kept(12_000L, 14_500L))
        // At the cut-off, just after it, and with the clock set back while it recorded.
        assertEquals(10 to 10L * second, kept(60_000L, 60_000L))
        assertEquals(10 to 10L * second, kept(60_040L, 60_000L))
        assertEquals(10 to 10L * second, kept(12_000L, 9_000L))
        // A time from before the recording began can't stretch what is kept.
        assertEquals(5 to 5L * second, kept(4_000L, 15_000L))
    }
}
