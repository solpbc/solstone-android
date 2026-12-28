// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.sources

import app.solstone.core.model.GapEvent
import app.solstone.core.model.SilencedFact
import app.solstone.core.model.SourceKind

data class SourceEmission(
  val sourceId: String,
  val stream: String,
  val sourceKind: SourceKind,
  val captureStartEpochMs: Long,
  val captureEndEpochMs: Long,
  val payloadRefs: List<PayloadRef>,
  val metadata: Map<String, String>,
  val gaps: List<GapEvent>,
  // Closed media seals immediately at its first-sample wire identity,
  // independently of shared source windows and their watermark.
  val independentTimeline: Boolean = false,
  // The recording in this emission stopped before its window ended, so nothing more of
  // it will join the window and its segment need not wait for the window to seal.
  val endsRecording: Boolean = false,
)

const val MAIN_STREAM = "observer"
const val PHONE_STREAM = "phone"
const val WATCH_STREAM = "watch"
const val GLASSES_STREAM = "glasses"
const val CALENDAR_STREAM = "calendar"

data class PayloadRef(val name: String, val mediaType: String, val byteSize: Long, val sha256: String?)

fun interface EmissionSink {
    fun emit(emission: SourceEmission)
}

interface ContinuousSourceEngine {
    fun start(sink: EmissionSink)
    fun stop()
    fun condition(): SourceCondition
}

interface SealWindowHold {
    fun hold(stream: String, windowStartEpochMs: Long)
    fun feed(emission: SourceEmission)
    fun releaseAfterFeed(emission: SourceEmission)
    fun release(stream: String, windowStartEpochMs: Long)
}

interface SealWindowHoldClient {
    fun bindSealWindowHold(hold: SealWindowHold)
}

data class SourceCondition(
    val desiredOn: Boolean,
    val running: Boolean,
    val available: Boolean,
    val needsAttention: Boolean,
    val paused: Boolean,
    val silenced: SilencedFact,
)

const val OBSIDIAN_STREAM = "obsidian"
const val SCREENSHOTS_STREAM = "screenshots"
const val FOLDERS_SOURCE_ID = "folders"
const val FOLDER_WIRE_SOURCE = "folder"

/**
 * The sources that take things in without the recording service. Turning recording off, or losing the
 * file that says what is on, says nothing about them.
 */
val SOURCES_WITHOUT_OBSERVER = setOf(CALENDAR_STREAM, OBSIDIAN_STREAM, SCREENSHOTS_STREAM, FOLDERS_SOURCE_ID)

val DELIVERY_STREAMS = listOf(MAIN_STREAM, CALENDAR_STREAM, OBSIDIAN_STREAM, SCREENSHOTS_STREAM, WATCH_STREAM)
