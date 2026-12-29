// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.fgs

import app.solstone.core.model.SourceState
import app.solstone.core.model.ReasonCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class FgsLogicTest {
    @Test
    fun theNotificationPromptWaitsForTheOwnerToAskForIntake() {
        // 🔴 The defect: on a fresh install this dialog was the owner's FIRST FRAME, before the app
        // had drawn anything and before anything was being taken in.
        assertFalse(
            shouldAskForNotifications(
                sdkInt = 34,
                anySourceWishedOn = false,
                alreadyAsked = false,
                alreadyGranted = false,
            ),
        )
        // ✅ And the moment it IS right: the owner has turned a source on.
        assertTrue(
            shouldAskForNotifications(
                sdkInt = 34,
                anySourceWishedOn = true,
                alreadyAsked = false,
                alreadyGranted = false,
            ),
        )
        // Never twice, never when it is already granted, never below the runtime permission.
        assertFalse(shouldAskForNotifications(34, anySourceWishedOn = true, alreadyAsked = true, alreadyGranted = false))
        assertFalse(shouldAskForNotifications(34, anySourceWishedOn = true, alreadyAsked = false, alreadyGranted = true))
        assertFalse(shouldAskForNotifications(32, anySourceWishedOn = true, alreadyAsked = false, alreadyGranted = false))
    }

    @Test
    fun readyToSetUpIsNotAFault() {
        // ⛔ `state != ON` answered true here. A source the owner has never asked for is not a
        // fault, and the notification this drives would have said so.
        assertFalse(needsAttentionForState(SourceState.READY_TO_SET_UP))
        assertFalse(needsAttentionForState(SourceState.ON))
        // ✅ Positive control: every other word still is one, so this is an exclusion rather than a
        // predicate that stopped answering.
        listOf(
            SourceState.OFF,
            SourceState.SETTING_UP,
            SourceState.PAUSED,
            SourceState.NEEDS_ATTENTION,
        ).forEach { assertTrue(needsAttentionForState(it), it.name) }
    }

    @Test
    fun heartbeatRequiresExistingRecentBeat() {
        assertFalse(
            HeartbeatMonitor.isFresh(
                nowNanos = 10,
                lastBeatNanos = null,
                lastStartRequestedNanos = null,
                staleAfterNanos = 5,
                startGraceNanos = 3,
            ),
        )
        assertTrue(
            HeartbeatMonitor.isFresh(
                nowNanos = 10,
                lastBeatNanos = 5,
                lastStartRequestedNanos = null,
                staleAfterNanos = 5,
                startGraceNanos = 3,
            ),
        )
        assertFalse(
            HeartbeatMonitor.isFresh(
                nowNanos = 11,
                lastBeatNanos = 5,
                lastStartRequestedNanos = null,
                staleAfterNanos = 5,
                startGraceNanos = 3,
            ),
        )
    }

    @Test
    fun startRequestOptimisticallyRefreshesHeartbeat() {
        ObserverForegroundService.markStartRequested(nowNanos = 10)

        assertTrue(ObserverForegroundService.isHeartbeatFresh(nowNanos = 12, staleAfterNanos = 15, startGraceNanos = 5))
        assertFalse(ObserverForegroundService.isHeartbeatFresh(nowNanos = 16, staleAfterNanos = 15, startGraceNanos = 5))
        assertTrue(
            HeartbeatMonitor.isFresh(
                nowNanos = 30,
                lastBeatNanos = 20,
                lastStartRequestedNanos = 10,
                staleAfterNanos = 15,
                startGraceNanos = 5,
            ),
        )
    }

    @Test
    fun startCommandPlanCoversFreshStartAndStickyRestart() {
        assertEquals(
            ObserverStartCommandPlan(
                enterForeground = true,
                initialNeedsAttention = true,
                dispatchRehydrate = true,
                postAttentionOn102 = false,
                stopSelf = false,
            ),
            onStartCommandPlan(hasIntent = true, hasRehydrator = true, subsetEmpty = false),
        )
        assertEquals(
            ObserverStartCommandPlan(
                enterForeground = true,
                initialNeedsAttention = true,
                dispatchRehydrate = false,
                postAttentionOn102 = false,
                stopSelf = false,
            ),
            onStartCommandPlan(hasIntent = true, hasRehydrator = false, subsetEmpty = false),
        )
        assertEquals(
            ObserverStartCommandPlan(
                enterForeground = true,
                initialNeedsAttention = true,
                dispatchRehydrate = false,
                postAttentionOn102 = true,
                stopSelf = true,
            ),
            onStartCommandPlan(hasIntent = false, hasRehydrator = false, subsetEmpty = false),
        )
        assertEquals(
            ObserverStartCommandPlan(
                enterForeground = false,
                initialNeedsAttention = true,
                dispatchRehydrate = false,
                postAttentionOn102 = true,
                stopSelf = true,
            ),
            onStartCommandPlan(hasIntent = true, hasRehydrator = true, subsetEmpty = true),
        )
        assertEquals(
            ObserverStartCommandPlan(
                enterForeground = false,
                initialNeedsAttention = true,
                dispatchRehydrate = false,
                postAttentionOn102 = true,
                stopSelf = true,
            ),
            onStartCommandPlan(hasIntent = false, hasRehydrator = false, subsetEmpty = true),
        )
    }

    @Test
    fun satisfiableSubsetMatchesDeclaredAndGranted() {
        val allDeclared = setOf(CaptureForegroundType.MICROPHONE, CaptureForegroundType.LOCATION, CaptureForegroundType.CAMERA)
        assertEquals(
            allDeclared,
            satisfiableCaptureForegroundTypes(
                microphoneGranted = true,
                cameraGranted = true,
                locationGranted = true,
                declared = allDeclared,
            ),
        )
        assertEquals(
            emptySet(),
            satisfiableCaptureForegroundTypes(
                microphoneGranted = false,
                cameraGranted = false,
                locationGranted = false,
                declared = allDeclared,
            ),
        )
        assertEquals(
            setOf(CaptureForegroundType.MICROPHONE),
            satisfiableCaptureForegroundTypes(
                microphoneGranted = true,
                cameraGranted = false,
                locationGranted = false,
                declared = allDeclared,
            ),
        )
        assertEquals(
            setOf(CaptureForegroundType.LOCATION),
            satisfiableCaptureForegroundTypes(
                microphoneGranted = false,
                cameraGranted = false,
                locationGranted = true,
                declared = allDeclared,
            ),
        )
        assertEquals(
            setOf(CaptureForegroundType.CAMERA),
            satisfiableCaptureForegroundTypes(
                microphoneGranted = false,
                cameraGranted = true,
                locationGranted = false,
                declared = allDeclared,
            ),
        )
        val glassesDeclared = setOf(CaptureForegroundType.MICROPHONE, CaptureForegroundType.CAMERA)
        assertEquals(
            setOf(CaptureForegroundType.MICROPHONE),
            satisfiableCaptureForegroundTypes(
                microphoneGranted = true,
                cameraGranted = false,
                locationGranted = true,
                declared = glassesDeclared,
            ),
        )
    }

    @Test
    fun notificationsDoNotAffectSatisfiableSubset() {
        val declared = setOf(CaptureForegroundType.MICROPHONE)
        val withNotif = satisfiableCaptureForegroundTypes(
            microphoneGranted = true,
            cameraGranted = false,
            locationGranted = false,
            declared = declared,
        )
        assertEquals(setOf(CaptureForegroundType.MICROPHONE), withNotif)
    }

    @Test
    fun captureForegroundTokensConversion() {
        assertEquals(
            setOf(CaptureForegroundType.MICROPHONE, CaptureForegroundType.LOCATION, CaptureForegroundType.CAMERA),
            captureForegroundTypesFromTokens(setOf("microphone", "location", "camera")),
        )
        assertEquals(
            setOf(CaptureForegroundType.MICROPHONE, CaptureForegroundType.CAMERA),
            captureForegroundTypesFromTokens(setOf("microphone", "camera")),
        )
    }

    @Test
    fun typesDiagLineFormatsCorrectly() {
        val line = typesDiagLine(
            granted = setOf(CaptureForegroundType.MICROPHONE, CaptureForegroundType.LOCATION),
            declared = setOf(CaptureForegroundType.MICROPHONE, CaptureForegroundType.CAMERA),
            subset = setOf(CaptureForegroundType.MICROPHONE),
        )
        assertEquals("fgs phase=types granted=microphone,location declared=microphone,camera subset=microphone", line)
    }

    @Test
    fun startForegroundActionPreservesFreshEntryAndLegacyKeepRunning() {
        val freshWishAware = resolveStartForegroundAction(wishAware = true, alreadyInForeground = false)
        assertEquals(StartForegroundAction.ENTER_FRESH, freshWishAware)
        assertFalse(freshWishAware.refreshOngoing)

        val freshLegacy = resolveStartForegroundAction(wishAware = false, alreadyInForeground = false)
        assertEquals(StartForegroundAction.ENTER_FRESH, freshLegacy)
        assertFalse(freshLegacy.refreshOngoing)

        val runningWishAware = resolveStartForegroundAction(wishAware = true, alreadyInForeground = true)
        assertEquals(StartForegroundAction.UPDATE_RUNNING_MASK, runningWishAware)
        assertTrue(runningWishAware.refreshOngoing)

        val runningLegacy = resolveStartForegroundAction(wishAware = false, alreadyInForeground = true)
        assertEquals(StartForegroundAction.KEEP_RUNNING, runningLegacy)
        assertTrue(runningLegacy.refreshOngoing)
    }

    @Test
    fun widgetRefusalReasonsMatchStartExceptions() {
        assertEquals(ReasonCode.PERMISSION_REVOKED, widgetRefusalReasonForStartException("SecurityException"))
        assertEquals(ReasonCode.PERMISSION_REVOKED, widgetRefusalReasonForStartException("java.lang.SecurityException"))
        assertEquals(ReasonCode.PERMISSION_REVOKED, widgetRefusalReasonForStartException("IllegalArgumentException"))
        assertEquals(ReasonCode.PERMISSION_REVOKED, widgetRefusalReasonForStartException("MissingForegroundServiceTypeException"))
        assertEquals(ReasonCode.PERMISSION_REVOKED, widgetRefusalReasonForStartException("InvalidForegroundServiceTypeException"))
        assertEquals(ReasonCode.PERMISSION_REVOKED, widgetRefusalReasonForStartException("EmptyCaptureForegroundSubset"))

        assertEquals(ReasonCode.FOREGROUND_START_NOT_ALLOWED, widgetRefusalReasonForStartException("ForegroundServiceStartNotAllowedException"))
        assertEquals(ReasonCode.FOREGROUND_START_NOT_ALLOWED, widgetRefusalReasonForStartException("android.app.ForegroundServiceStartNotAllowedException"))
        assertEquals(ReasonCode.FOREGROUND_START_NOT_ALLOWED, widgetRefusalReasonForStartException("IllegalStateException"))
    }

    @Test
    fun nullRehydratorIsNoOp() {
        ObserverForegroundService.dispatchRehydrate(null)
    }

    @Test
    fun nonNullRehydratorInvokedOnce() {
        var calls = 0

        ObserverForegroundService.dispatchRehydrate(
            ObserverForegroundService.ObserverServiceRehydrator { calls += 1 },
        )

        assertTrue(calls == 1)
    }

    @Test
    fun lifecycleDiagHookReceivesRawLine() {
        val lines = mutableListOf<String>()
        ObserverForegroundService.lifecycleDiag = { lines += it }
        try {
            ObserverForegroundService.dispatchLifecycle("fgs phase=start startId=7 flags=0")
        } finally {
            ObserverForegroundService.lifecycleDiag = null
        }

        assertTrue(lines == listOf("fgs phase=start startId=7 flags=0"))
    }

    @Test
    fun nullNotificationDecorationIsNoOp() {
        ObserverNotification.dispatchDecoration(null)
    }

    @Test
    fun notificationDecorationInvokedOnce() {
        var calls = 0

        ObserverNotification.dispatchDecoration { calls += 1 }

        assertTrue(calls == 1)
    }

    @Test
    fun widgetStartCallbacksPreserveAcceptanceAndRefusalReasons() {
        val accepted = mutableListOf<String>()
        val refused = mutableListOf<Pair<String, ReasonCode>>()
        ObserverForegroundService.widgetStartHandler = object : ObserverForegroundService.ObserverWidgetStartHandler {
            override fun onForegroundServiceStarted(sourceId: String) {
                accepted += sourceId
            }

            override fun onForegroundServiceStartRefused(sourceId: String, reason: ReasonCode) {
                refused += sourceId to reason
            }
        }
        try {
            ObserverForegroundService.dispatchWidgetStartAccepted("audio")
            ObserverForegroundService.dispatchWidgetStartRefused("audio", ReasonCode.PERMISSION_REVOKED)
            ObserverForegroundService.dispatchWidgetStartRefused(
                "audio",
                ReasonCode.FOREGROUND_START_NOT_ALLOWED,
            )
        } finally {
            ObserverForegroundService.widgetStartHandler = null
        }

        assertEquals(listOf("audio"), accepted)
        assertEquals(
            listOf(
                "audio" to ReasonCode.PERMISSION_REVOKED,
                "audio" to ReasonCode.FOREGROUND_START_NOT_ALLOWED,
            ),
            refused,
        )
    }

    @Test
    fun eachStartReportsToTheSurfaceItCameFrom() {
        val heard = mutableListOf<String>()
        ObserverForegroundService.widgetStartHandler = object : ObserverForegroundService.ObserverWidgetStartHandler {
            override fun onForegroundServiceStarted(sourceId: String) { heard += "widget started $sourceId" }
            override fun onForegroundServiceStartRefused(sourceId: String, reason: ReasonCode) { heard += "widget refused $reason" }
        }
        ObserverForegroundService.intakeStartHandler = object : ObserverForegroundService.ObserverIntakeStartHandler {
            override fun onIntakeStarted() { heard += "intake started" }
            override fun onIntakeStartedWithoutObserver() { heard += "intake started without the observer" }
            override fun onIntakeStartRefused(reason: ReasonCode) { heard += "intake refused $reason" }
        }
        try {
            for ((widget, intake) in listOf("audio" to false, null to true, null to false)) {
                ObserverForegroundService.dispatchStartAccepted(widget, intake)
                ObserverForegroundService.dispatchStartRefused(widget, intake, ReasonCode.PERMISSION_REVOKED)
            }
        } finally {
            ObserverForegroundService.widgetStartHandler = null
            ObserverForegroundService.intakeStartHandler = null
        }
        assertEquals(
            listOf(
                "widget started audio",
                "widget refused PERMISSION_REVOKED",
                "intake started",
                "intake refused PERMISSION_REVOKED",
            ),
            heard,
        )
    }

    @Test
    fun widgetStartRefusalHasNoReportingChannelOtherThanTheInstalledHandler() {
        ObserverForegroundService.widgetStartHandler = null
        ObserverForegroundService.dispatchWidgetStartRefused("audio", ReasonCode.FOREGROUND_START_NOT_ALLOWED)

        val refused = mutableListOf<Pair<String, ReasonCode>>()
        ObserverForegroundService.widgetStartHandler = object : ObserverForegroundService.ObserverWidgetStartHandler {
            override fun onForegroundServiceStarted(sourceId: String) {}

            override fun onForegroundServiceStartRefused(sourceId: String, reason: ReasonCode) {
                refused += sourceId to reason
            }
        }
        try {
            ObserverForegroundService.dispatchWidgetStartRefused("audio", ReasonCode.FOREGROUND_START_NOT_ALLOWED)
        } finally {
            ObserverForegroundService.widgetStartHandler = null
        }

        assertEquals(listOf("audio" to ReasonCode.FOREGROUND_START_NOT_ALLOWED), refused)
    }

    @Test
    fun bootActionDoesNotStartForegroundServiceOrCapture() {
        val action = observerBootAction(persistedDesiredOn = true)

        assertTrue(action.postNotification)
        assertFalse(action.startForegroundService)
        assertFalse(action.startCapture)
    }

    @Test
    fun bootActionIsGatedByPersistedDesiredOn() {
        assertFalse(observerBootAction(persistedDesiredOn = false).postNotification)
        assertTrue(observerBootAction(persistedDesiredOn = true).postNotification)
    }

    @Test
    fun shouldOfferStartActionGatedByRunningAndEnabledSources() {
        assertTrue(shouldOfferStartAction(isRunning = false, hasEnabledSources = true))
        assertFalse(shouldOfferStartAction(isRunning = true, hasEnabledSources = true))
        assertFalse(shouldOfferStartAction(isRunning = false, hasEnabledSources = false))
        assertFalse(shouldOfferStartAction(isRunning = true, hasEnabledSources = false))
    }

    @Test
    fun shouldOfferStopActionGatedByLiveForegroundService() {
        assertTrue(shouldOfferStopAction(isLiveForegroundService = true))
        assertFalse(shouldOfferStopAction(isLiveForegroundService = false))
    }

    @Test
    fun ongoingContentTextDerivesFromCaptureConstants() {
        assertEquals(ObserverNotification.TEXT_OFF, ObserverNotification.ongoingContentText(needsAttention = false, stopped = true))
        assertEquals(ObserverNotification.TEXT_OFF, ObserverNotification.ongoingContentText(needsAttention = true, stopped = true))
        assertEquals(ObserverNotification.TEXT_NEEDS_ATTENTION, ObserverNotification.ongoingContentText(needsAttention = true, stopped = false))
        assertEquals(ObserverNotification.TEXT_ON, ObserverNotification.ongoingContentText(needsAttention = false, stopped = false))
    }

    @Test
    fun notificationCopyDoesNotContainRetiredStandaloneName() {
        val userVisibleNotificationCopy = listOf(
            ObserverNotification.TITLE,
            ObserverNotification.CHANNEL_NAME,
            ObserverNotification.TEXT_ON,
            ObserverNotification.TEXT_OFF,
            ObserverNotification.TEXT_NEEDS_ATTENTION,
            ObserverNotification.TEXT_STOP,
            ObserverNotification.TEXT_START_INTAKE,
        ).joinToString(" ")

        assertFalse(Regex("\\bsol\\b").containsMatchIn(userVisibleNotificationCopy))
    }

    @Test
    fun effectiveCapturePlanMatchesWishesGrantedAndDeclared() {
        val declared = setOf(CaptureForegroundType.MICROPHONE, CaptureForegroundType.LOCATION, CaptureForegroundType.CAMERA)
        val allWished = setOf(CaptureForegroundType.MICROPHONE, CaptureForegroundType.LOCATION, CaptureForegroundType.CAMERA)
        val planAll = effectiveCapturePlan(
            microphoneGranted = true,
            cameraGranted = true,
            locationGranted = true,
            declared = declared,
            wishedOn = allWished,
            liveHeld = null,
        )
        assertEquals(declared, planAll.types)
        assertFalse(planAll.endSession)
        assertFalse(planAll.postReplacementNotification)
        assertEquals(emptySet(), planAll.missingFromHeld)

        // One not wished
        val twoWished = setOf(CaptureForegroundType.MICROPHONE, CaptureForegroundType.LOCATION)
        val planTwo = effectiveCapturePlan(
            microphoneGranted = true,
            cameraGranted = true,
            locationGranted = true,
            declared = declared,
            wishedOn = twoWished,
            liveHeld = null,
        )
        assertEquals(setOf(CaptureForegroundType.MICROPHONE, CaptureForegroundType.LOCATION), planTwo.types)
        assertFalse(planTwo.endSession)

        // Last wished off / permission denied -> empty, endSession
        val planEmpty = effectiveCapturePlan(
            microphoneGranted = true,
            cameraGranted = true,
            locationGranted = true,
            declared = declared,
            wishedOn = emptySet(),
            liveHeld = null,
        )
        assertEquals(emptySet(), planEmpty.types)
        assertTrue(planEmpty.endSession)
        assertFalse(planEmpty.postReplacementNotification)

        val planPermissionDenied = effectiveCapturePlan(
            microphoneGranted = false,
            cameraGranted = false,
            locationGranted = false,
            declared = declared,
            wishedOn = setOf(CaptureForegroundType.MICROPHONE),
            liveHeld = null,
        )
        assertEquals(emptySet(), planPermissionDenied.types)
        assertTrue(planPermissionDenied.endSession)
        assertFalse(planPermissionDenied.postReplacementNotification)

        // Missing from held
        val planMissing = effectiveCapturePlan(
            microphoneGranted = true,
            cameraGranted = true,
            locationGranted = true,
            declared = declared,
            wishedOn = setOf(CaptureForegroundType.MICROPHONE, CaptureForegroundType.LOCATION),
            liveHeld = setOf(CaptureForegroundType.MICROPHONE),
        )
        assertEquals(setOf(CaptureForegroundType.LOCATION), planMissing.missingFromHeld)
        assertFalse(planMissing.endSession)

        // Null wishedOn -> satisfiableCaptureForegroundTypes
        val planNullWishes = effectiveCapturePlan(
            microphoneGranted = true,
            cameraGranted = false,
            locationGranted = true,
            declared = declared,
            wishedOn = null,
            liveHeld = null,
        )
        assertEquals(setOf(CaptureForegroundType.MICROPHONE, CaptureForegroundType.LOCATION), planNullWishes.types)
        assertFalse(planNullWishes.endSession)
        assertEquals(emptySet(), planNullWishes.missingFromHeld)
    }

    @Test
    fun classifyMaskNarrowOutcomes() {
        assertEquals(MaskNarrowResult.RequestFailed, classifyMaskNarrow(serviceReachable = false) { })
        assertEquals(MaskNarrowResult.Applied, classifyMaskNarrow(serviceReachable = true) { })
        assertEquals(MaskNarrowResult.ApplyFailed, classifyMaskNarrow(serviceReachable = true) { throw RuntimeException("fail") })
    }

    @Test
    fun screenOnlyEffectiveCapturePlanWithPromotableTrueDoesNotEndSession() {
        val declared = setOf(
            CaptureForegroundType.MICROPHONE,
            CaptureForegroundType.LOCATION,
            CaptureForegroundType.CAMERA,
            CaptureForegroundType.MEDIA_PROJECTION,
        )
        val planPromotable = effectiveCapturePlan(
            microphoneGranted = false,
            cameraGranted = false,
            locationGranted = false,
            declared = declared,
            wishedOn = setOf(CaptureForegroundType.MEDIA_PROJECTION),
            liveHeld = null,
            mediaProjectionPromotable = true,
        )
        assertEquals(setOf(CaptureForegroundType.MEDIA_PROJECTION), planPromotable.types)
        assertFalse(planPromotable.endSession)

        val planNotPromotable = effectiveCapturePlan(
            microphoneGranted = false,
            cameraGranted = false,
            locationGranted = false,
            declared = declared,
            wishedOn = setOf(CaptureForegroundType.MEDIA_PROJECTION),
            liveHeld = null,
            mediaProjectionPromotable = false,
        )
        assertEquals(emptySet(), planNotPromotable.types)
        assertTrue(planNotPromotable.endSession)
    }

    @Test
    fun emptyEffectivePlanSatisfiesForegroundEntryWhenNotYetHeldAndIsNotSticky() {
        val coldStart = emptyPlanStopAction(liveHeld = null)
        assertTrue(coldStart.briefForegroundBeforeStop)
        assertFalse(coldStart.restartSticky)

        val runningStop = emptyPlanStopAction(liveHeld = setOf(CaptureForegroundType.MICROPHONE))
        assertFalse(runningStop.briefForegroundBeforeStop)
        assertFalse(runningStop.restartSticky)
    }

    private fun granted(): PermissionStatus =
        PermissionStatus(
            microphoneGranted = true,
            cameraGranted = true,
            locationGranted = true,
            notificationsGranted = true,
        )

    @Test
    fun whenTheScreenDoesNotStartTheServiceStaysOnlyWithSomethingElseToHold() {
        val microphone = setOf(CaptureForegroundType.MICROPHONE)
        val both = microphone + CaptureForegroundType.MEDIA_PROJECTION
        val asked = mutableListOf<Set<CaptureForegroundType>>()
        assertTrue(carriesOnWithoutScreen(both) { asked += it; MaskNarrowResult.Applied })
        assertEquals(listOf(microphone), asked)
        assertFalse(carriesOnWithoutScreen(both) { MaskNarrowResult.ApplyFailed })
        assertFalse(carriesOnWithoutScreen(both) { MaskNarrowResult.RequestFailed })
        assertFalse(carriesOnWithoutScreen(setOf(CaptureForegroundType.MEDIA_PROJECTION)) { MaskNarrowResult.Applied })
    }

    @Test
    fun aServiceThatStopsItselfIsNotBroughtBack() {
        assertTrue(onStartCommandPlan(hasIntent = true, hasRehydrator = true).restartSticky)
        assertFalse(onStartCommandPlan(hasIntent = false, hasRehydrator = false).restartSticky)
        assertFalse(onStartCommandPlan(hasIntent = true, hasRehydrator = true, subsetEmpty = true).restartSticky)
    }

    @Test
    fun aLiveScreenSessionStaysWhenAnotherSourceIsTurnedOnOrOff() {
        val screen = CaptureForegroundType.MEDIA_PROJECTION
        val microphone = CaptureForegroundType.MICROPHONE
        fun planned(wished: Set<CaptureForegroundType>, held: Set<CaptureForegroundType>) = effectiveCapturePlan(
            microphoneGranted = true,
            cameraGranted = true,
            locationGranted = true,
            declared = CaptureForegroundType.entries.toSet(),
            wishedOn = wished,
            liveHeld = held,
            mediaProjectionPromotable = true,
        ).types
        assertEquals(setOf(microphone, screen), planned(setOf(microphone, screen), held = setOf(screen)))
        assertEquals(setOf(screen), planned(setOf(screen), held = setOf(microphone, screen)))
    }

    @Test
    fun dispatchConfigurationChangedRunsDefaultUnlessHandlerInstalled() {
        val previous = ObserverForegroundService.onConfigurationChangedHandler
        try {
            ObserverForegroundService.onConfigurationChangedHandler = null
            var defaultRuns = 0
            ObserverForegroundService.dispatchConfigurationChanged { defaultRuns++ }
            assertEquals(1, defaultRuns)

            var customRuns = 0
            ObserverForegroundService.onConfigurationChangedHandler = { customRuns++ }
            ObserverForegroundService.dispatchConfigurationChanged { defaultRuns++ }
            assertEquals(1, customRuns)
            assertEquals(1, defaultRuns)
        } finally {
            ObserverForegroundService.onConfigurationChangedHandler = previous
        }
    }
}
