// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import app.solstone.core.model.ReasonCode
import app.solstone.core.sources.SOURCES_WITHOUT_OBSERVER
import app.solstone.observer.harness.FileSourceWishStore
import app.solstone.observer.harness.SourceWish
import app.solstone.observer.harness.WishSaveOutcome
import app.solstone.observer.harness.WishStoreState
import app.solstone.platform.fgs.CaptureForegroundType
import app.solstone.platform.fgs.MaskNarrowResult
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AudioOffTurnTest {
    @Test
    fun audioOffKeepsCalendarIntakeIndependentInWarmAndColdPathsButSaveFailureStillStops() {
        for (warm in listOf(false, true)) for (committed in listOf(false, true)) {
            val before = mapOf("audio" to SourceWish.On, "calendar" to SourceWish.On)
            val after = before + ("audio" to SourceWish.Off)
            val outcome = if (committed) WishSaveOutcome.Committed else WishSaveOutcome.OriginalIntact()
            var globalStops = 0
            var observerStops = 0
            var stoppedSession: Boolean? = null
            var saved: Map<String, SourceWish>? = null
            val registryCommit: (() -> AudioOffCommit)? = if (warm) {
                { AudioOffCommit(outcome, if (committed) after else before) }
            } else null
            performAudioOff(
                registrationIds = listOf("audio"),
                readStore = { WishStoreState.Loaded(before) },
                saveResolved = { saved = it; outcome },
                commitThroughRegistry = registryCommit,
                microphoneGranted = true, cameraGranted = false, locationGranted = false,
                declared = setOf(CaptureForegroundType.MICROPHONE), serviceHeld = true,
                narrowRunningMask = { error("no observer capture type remains") },
                stop = { stoppedSession = it },
                recordOwnerStopped = { globalStops++; true },
                commitDesiredOff = { observerStops++; true },
                publishNotice = { assertFalse(committed) }, clearNotice = { assertTrue(committed) },
            )
            assertEquals(true, stoppedSession)
            assertEquals(1, observerStops)
            assertEquals(if (committed) 0 else 1, globalStops)
            if (!warm) assertEquals(after, saved)
        }
    }

    @Test
    fun audioOffLeavesScreenshotsTakingThingsInRatherThanPausingThem() {
        val before = mapOf("audio" to SourceWish.On, "screenshots" to SourceWish.On)
        var stoppedSession: Boolean? = null
        performAudioOff(
            registrationIds = listOf("audio"),
            readStore = { WishStoreState.Loaded(before) },
            saveResolved = { WishSaveOutcome.Committed },
            commitThroughRegistry = null,
            microphoneGranted = true, cameraGranted = false, locationGranted = false,
            declared = setOf(CaptureForegroundType.MICROPHONE), serviceHeld = true,
            narrowRunningMask = { error("no observer capture type remains") },
            stop = { stoppedSession = it },
            recordOwnerStopped = { error("turning audio off is not the owner pausing screenshots") },
            commitDesiredOff = { true },
            publishNotice = { error("unexpected notice: $it") }, clearNotice = {},
        )
        assertEquals(true, stoppedSession)
    }

    @Test
    fun audioOffPausesNothingThatRunsWithoutTheObserver() {
        for (other in SOURCES_WITHOUT_OBSERVER.map { mapOf(it to SourceWish.On) } + listOf(emptyMap())) {
            var ownerStops = 0
            performAudioOff(
                registrationIds = listOf("audio"),
                readStore = { WishStoreState.Loaded(other + ("audio" to SourceWish.On)) },
                saveResolved = { WishSaveOutcome.Committed },
                commitThroughRegistry = null,
                microphoneGranted = true, cameraGranted = false, locationGranted = false,
                declared = setOf(CaptureForegroundType.MICROPHONE), serviceHeld = true,
                narrowRunningMask = { error("no observer capture type remains") },
                stop = {}, recordOwnerStopped = { ownerStops++; true }, commitDesiredOff = { true },
                publishNotice = { error("unexpected notice: $it") }, clearNotice = {},
            )
            assertEquals(if (other.isEmpty()) 1 else 0, ownerStops, "on: ${other.keys}")
        }
    }

    @Test
    fun audioOffWithNoLiveServicePreservesTheRemainingLocationWish() {
        var saved: Map<String, SourceWish>? = null
        var cleared = false
        performAudioOff(
            registrationIds = listOf("audio", "location"),
            readStore = { WishStoreState.Loaded(mapOf("audio" to SourceWish.On, "location" to SourceWish.On)) },
            saveResolved = { saved = it; WishSaveOutcome.Committed },
            commitThroughRegistry = null,
            microphoneGranted = true, cameraGranted = false, locationGranted = true,
            declared = setOf(CaptureForegroundType.MICROPHONE, CaptureForegroundType.LOCATION),
            serviceHeld = false,
            narrowRunningMask = { error("there is no live mask to narrow") },
            stop = { error("location is still wished on") },
            recordOwnerStopped = { error("audio off does not stop location") },
            commitDesiredOff = { error("audio off does not stop location") },
            publishNotice = { error("unexpected notice: $it") },
            clearNotice = { cleared = true },
        )
        assertEquals(mapOf("audio" to SourceWish.Off, "location" to SourceWish.On), saved)
        assertTrue(cleared)
    }

    @Test
    fun audioOffKeepsLiveScreenProjectionInTheServiceMask() {
        var mask: Set<CaptureForegroundType>? = null
        var stopped = false
        performAudioOff(
            registrationIds = listOf("audio", "screen"),
            readStore = { WishStoreState.Loaded(mapOf("audio" to SourceWish.On, "screen" to SourceWish.On)) },
            saveResolved = { WishSaveOutcome.Committed },
            commitThroughRegistry = null,
            microphoneGranted = true, cameraGranted = false, locationGranted = false,
            declared = setOf(CaptureForegroundType.MICROPHONE, CaptureForegroundType.MEDIA_PROJECTION),
            serviceHeld = true,
            narrowRunningMask = { mask = it; MaskNarrowResult.Applied },
            stop = { stopped = true }, recordOwnerStopped = { error("screen is still live") },
            commitDesiredOff = { error("screen is still live") },
            publishNotice = { error("unexpected notice: $it") }, clearNotice = {},
            mediaProjectionPromotable = true,
        )
        assertFalse(stopped)
        assertEquals(setOf(CaptureForegroundType.MEDIA_PROJECTION), mask)
    }

    @Test
    fun coldUnreadableFailsClosedWithoutOverwritingDisk() {
        val dir = Files.createTempDirectory("cold-audio-off-unreadable").toFile()
        val file = dir.resolve("source-wishes")
        val originalDamaged = "corrupted line\n"
        file.writeText(originalDamaged)
        val store = FileSourceWishStore(file)

        assertEquals(null, audioOffWishes(WishStoreState.Unreadable(), listOf("audio", "location")))

        var saveCalls = 0
        var narrowCalls = 0
        var stoppedSession: Boolean? = null
        var recordedStopped = false
        var committedDesiredOff = false
        var publishedNotice: ReasonCode? = null
        var noticeCleared = false

        performAudioOff(
            registrationIds = listOf("audio", "location", "camera"),
            readStore = { store.read() },
            saveResolved = {
                saveCalls += 1
                store.saveAll(it)
            },
            commitThroughRegistry = null,
            microphoneGranted = true,
            cameraGranted = true,
            locationGranted = true,
            declared = setOf(
                CaptureForegroundType.MICROPHONE,
                CaptureForegroundType.LOCATION,
                CaptureForegroundType.CAMERA,
            ),
            serviceHeld = true,
            narrowRunningMask = {
                narrowCalls += 1
                MaskNarrowResult.Applied
            },
            stop = { endSession -> stoppedSession = endSession },
            recordOwnerStopped = {
                recordedStopped = true
                true
            },
            commitDesiredOff = {
                committedDesiredOff = true
                true
            },
            publishNotice = { publishedNotice = it },
            clearNotice = { noticeCleared = true },
        )

        assertEquals(0, saveCalls, "unreadable switch file must never be overwritten on cold audio-off")
        assertEquals(originalDamaged, file.readText(), "disk bytes must remain untouched")
        assertEquals(0, narrowCalls)
        assertEquals(true, stoppedSession)
        assertTrue(committedDesiredOff)
        assertFalse(recordedStopped, "must not record owner stop when switches are unreadable")
        assertEquals(null, publishedNotice, "must not mask unreadable switches with audio-off notice")
        assertFalse(noticeCleared)
    }

    @Test
    fun warmUnreadableCommitStopsWithoutPublishingAudioChoiceNotSaved() {
        var saveCalls = 0
        var narrowCalls = 0
        var stoppedSession: Boolean? = null
        var recordedStopped = false
        var committedDesiredOff = false
        var publishedNotice: ReasonCode? = null

        performAudioOff(
            registrationIds = listOf("audio", "location"),
            readStore = { WishStoreState.Unreadable() },
            saveResolved = {
                saveCalls += 1
                WishSaveOutcome.Committed
            },
            commitThroughRegistry = {
                AudioOffCommit(
                    outcome = WishSaveOutcome.OriginalIntact("parse error: 1 unreadable line"),
                    wishesNow = mapOf("audio" to SourceWish.Off, "location" to SourceWish.Off),
                    storeUnreadable = true,
                )
            },
            microphoneGranted = true,
            cameraGranted = false,
            locationGranted = true,
            declared = setOf(CaptureForegroundType.MICROPHONE, CaptureForegroundType.LOCATION),
            serviceHeld = true,
            narrowRunningMask = {
                narrowCalls += 1
                MaskNarrowResult.Applied
            },
            stop = { endSession -> stoppedSession = endSession },
            recordOwnerStopped = {
                recordedStopped = true
                true
            },
            commitDesiredOff = {
                committedDesiredOff = true
                true
            },
            publishNotice = { publishedNotice = it },
            clearNotice = {},
        )

        assertEquals(0, saveCalls)
        assertEquals(0, narrowCalls)
        assertEquals(true, stoppedSession)
        assertTrue(committedDesiredOff)
        assertFalse(recordedStopped)
        assertEquals(null, publishedNotice)
    }

    @Test
    fun commitThroughRegistryOriginalIntactLeavesSaveResolvedUncalled() {
        var saveResolvedCalls = 0
        var narrowCalls = 0
        var stoppedSession: Boolean? = null
        var publishedNotice: ReasonCode? = null

        performAudioOff(
            registrationIds = listOf("audio", "location"),
            readStore = { WishStoreState.Loaded(mapOf("audio" to SourceWish.On, "location" to SourceWish.On)) },
            saveResolved = {
                saveResolvedCalls += 1
                WishSaveOutcome.Committed
            },
            commitThroughRegistry = {
                AudioOffCommit(
                    outcome = WishSaveOutcome.OriginalIntact(),
                    wishesNow = mapOf("audio" to SourceWish.On, "location" to SourceWish.On),
                )
            },
            microphoneGranted = true,
            cameraGranted = false,
            locationGranted = true,
            declared = setOf(CaptureForegroundType.MICROPHONE, CaptureForegroundType.LOCATION),
            serviceHeld = true,
            narrowRunningMask = {
                narrowCalls += 1
                MaskNarrowResult.Applied
            },
            stop = { endSession -> stoppedSession = endSession },
            recordOwnerStopped = { true },
            commitDesiredOff = { true },
            publishNotice = { publishedNotice = it },
            clearNotice = {},
        )

        assertEquals(0, saveResolvedCalls, "saveResolved must not be called when commitThroughRegistry is provided")
        assertEquals(0, narrowCalls, "narrowRunningMask must not be called on failure")
        assertEquals(true, stoppedSession)
        assertEquals(ReasonCode.AUDIO_CHOICE_NOT_SAVED, publishedNotice)
    }

    @Test
    fun saveCommitsLocationGrantedNarrowApplyFailed() {
        var stoppedSession: Boolean? = null
        var recordedStopped = false
        var committedDesiredOff = false
        var publishedNotice: ReasonCode? = null

        performAudioOff(
            registrationIds = listOf("audio", "location"),
            readStore = { WishStoreState.Loaded(mapOf("audio" to SourceWish.On, "location" to SourceWish.On)) },
            saveResolved = { WishSaveOutcome.Committed },
            commitThroughRegistry = null,
            microphoneGranted = true,
            cameraGranted = false,
            locationGranted = true,
            declared = setOf(CaptureForegroundType.MICROPHONE, CaptureForegroundType.LOCATION),
            serviceHeld = true,
            narrowRunningMask = { MaskNarrowResult.ApplyFailed },
            stop = { endSession -> stoppedSession = endSession },
            recordOwnerStopped = {
                recordedStopped = true
                true
            },
            commitDesiredOff = {
                committedDesiredOff = true
                true
            },
            publishNotice = { publishedNotice = it },
            clearNotice = {},
        )

        assertEquals(false, stoppedSession, "stop(false) must be called when narrow fails")
        assertFalse(recordedStopped, "owner stopped must not be recorded when narrow fails")
        assertFalse(committedDesiredOff, "desired off must not be committed when narrow fails")
        assertEquals(ReasonCode.INTAKE_STOPPED_UNEXPECTEDLY, publishedNotice)
    }

    @Test
    fun saveFailurePublishesAudioChoiceNotSavedAndStopsService() {
        var stoppedSession: Boolean? = null
        var publishedNotice: ReasonCode? = null

        performAudioOff(
            registrationIds = listOf("audio"),
            readStore = { WishStoreState.Loaded(mapOf("audio" to SourceWish.On)) },
            saveResolved = { WishSaveOutcome.OriginalIntact() },
            commitThroughRegistry = null,
            microphoneGranted = true,
            cameraGranted = false,
            locationGranted = false,
            declared = setOf(CaptureForegroundType.MICROPHONE),
            serviceHeld = true,
            narrowRunningMask = { MaskNarrowResult.Applied },
            stop = { endSession -> stoppedSession = endSession },
            recordOwnerStopped = { true },
            commitDesiredOff = { true },
            publishNotice = { publishedNotice = it },
            clearNotice = {},
        )

        assertEquals(ReasonCode.AUDIO_CHOICE_NOT_SAVED, publishedNotice)
        assertEquals(true, stoppedSession)
    }

    @Test
    fun markerCommitFailurePublishesStopNotDurable() {
        var publishedNotice: ReasonCode? = null

        performAudioOff(
            registrationIds = listOf("audio"),
            readStore = { WishStoreState.Loaded(mapOf("audio" to SourceWish.On)) },
            saveResolved = { WishSaveOutcome.Committed },
            commitThroughRegistry = null,
            microphoneGranted = true,
            cameraGranted = false,
            locationGranted = false,
            declared = setOf(CaptureForegroundType.MICROPHONE),
            serviceHeld = true,
            narrowRunningMask = { MaskNarrowResult.Applied },
            stop = { },
            recordOwnerStopped = { false }, // Marker failed
            commitDesiredOff = { true },
            publishNotice = { publishedNotice = it },
            clearNotice = {},
        )

        assertEquals(ReasonCode.AUDIO_CHOICE_SAVED_STOP_NOT_DURABLE, publishedNotice)
    }

    @Test
    fun bothSaveAndMarkerFailurePublishesNotSavedStopNotDurable() {
        var publishedNotice: ReasonCode? = null

        performAudioOff(
            registrationIds = listOf("audio"),
            readStore = { WishStoreState.Loaded(mapOf("audio" to SourceWish.On)) },
            saveResolved = { WishSaveOutcome.OriginalIntact() },
            commitThroughRegistry = null,
            microphoneGranted = true,
            cameraGranted = false,
            locationGranted = false,
            declared = setOf(CaptureForegroundType.MICROPHONE),
            serviceHeld = true,
            narrowRunningMask = { MaskNarrowResult.Applied },
            stop = { },
            recordOwnerStopped = { false },
            commitDesiredOff = { false },
            publishNotice = { publishedNotice = it },
            clearNotice = {},
        )

        assertEquals(ReasonCode.AUDIO_CHOICE_NOT_SAVED_STOP_NOT_DURABLE, publishedNotice)
    }

    @Test
    fun narrowRequestFailurePublishesIntakeStoppedUnexpectedly() {
        var stoppedSession: Boolean? = null
        var publishedNotice: ReasonCode? = null

        performAudioOff(
            registrationIds = listOf("audio", "location"),
            readStore = { WishStoreState.Loaded(mapOf("audio" to SourceWish.On, "location" to SourceWish.On)) },
            saveResolved = { WishSaveOutcome.Committed },
            commitThroughRegistry = null,
            microphoneGranted = true,
            cameraGranted = false,
            locationGranted = true,
            declared = setOf(CaptureForegroundType.MICROPHONE, CaptureForegroundType.LOCATION),
            serviceHeld = true,
            narrowRunningMask = { MaskNarrowResult.RequestFailed },
            stop = { endSession -> stoppedSession = endSession },
            recordOwnerStopped = { true },
            commitDesiredOff = { true },
            publishNotice = { publishedNotice = it },
            clearNotice = {},
        )

        assertEquals(ReasonCode.INTAKE_STOPPED_UNEXPECTEDLY, publishedNotice)
        assertEquals(false, stoppedSession)
    }
}
