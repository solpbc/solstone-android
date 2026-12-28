// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.fgs

import app.solstone.core.model.ReasonCode
import app.solstone.core.model.SourceState

enum class CaptureForegroundType {
    MICROPHONE,
    LOCATION,
    CAMERA,
    MEDIA_PROJECTION;

    val token: String
        get() = when (this) {
            MEDIA_PROJECTION -> "mediaProjection"
            else -> name.lowercase()
        }
}

/**
 * Explicit wish-store read outcome for [ObserverForegroundService].
 *
 * Keeping [Unreadable] distinct from [Readable] with an empty set ensures unreadable switches
 * block foreground starts without calling `onIntakeStartedWithoutObserver()` or misreporting
 * `PERMISSION_REVOKED`.
 */
sealed interface CaptureWishRead {
    data class Readable(val types: Set<CaptureForegroundType>) : CaptureWishRead
    data object Unreadable : CaptureWishRead
}

enum class UnreadableStartForegroundMode {
    SHORT_SERVICE,
    UNTYPED,
}

/**
 * Selects the brief foreground-entry mode needed to satisfy Android 8+ `startForegroundService`
 * timeouts when refusing a start for unreadable switches, without claiming capture types.
 */
fun unreadableStartForegroundMode(sdkInt: Int): UnreadableStartForegroundMode =
    if (sdkInt >= 34) UnreadableStartForegroundMode.SHORT_SERVICE else UnreadableStartForegroundMode.UNTYPED

sealed interface MaskNarrowResult {
    data object Applied : MaskNarrowResult
    data object RequestFailed : MaskNarrowResult
    data object ApplyFailed : MaskNarrowResult
}

fun classifyMaskNarrow(serviceReachable: Boolean, apply: () -> Unit): MaskNarrowResult {
    if (!serviceReachable) return MaskNarrowResult.RequestFailed
    return try {
        apply()
        MaskNarrowResult.Applied
    } catch (_: Throwable) {
        MaskNarrowResult.ApplyFailed
    }
}

enum class StartForegroundAction {
    UPDATE_RUNNING_MASK,
    KEEP_RUNNING,
    ENTER_FRESH;

    /** Only already-live starts refresh notification 101; cold starts keep initial `TEXT_SETTING_UP`. */
    val refreshOngoing: Boolean get() = this != ENTER_FRESH
}

fun resolveStartForegroundAction(
    wishAware: Boolean,
    alreadyInForeground: Boolean,
): StartForegroundAction =
    when {
        !alreadyInForeground -> StartForegroundAction.ENTER_FRESH
        wishAware -> StartForegroundAction.UPDATE_RUNNING_MASK
        else -> StartForegroundAction.KEEP_RUNNING
    }

data class ObserverStartCommandPlan(
    val enterForeground: Boolean,
    val initialNeedsAttention: Boolean,
    val dispatchRehydrate: Boolean,
    val postAttentionOn102: Boolean,
    val stopSelf: Boolean,
) {
    /** Android brings a sticky service back. One that has just stopped itself has to stay stopped. */
    val restartSticky: Boolean get() = !stopSelf
}

fun onStartCommandPlan(
    hasIntent: Boolean,
    hasRehydrator: Boolean,
    subsetEmpty: Boolean = false,
): ObserverStartCommandPlan =
    if (subsetEmpty) {
        ObserverStartCommandPlan(
            enterForeground = false,
            initialNeedsAttention = true,
            dispatchRehydrate = false,
            postAttentionOn102 = true,
            stopSelf = true,
        )
    } else {
        ObserverStartCommandPlan(
            enterForeground = true,
            initialNeedsAttention = true,
            dispatchRehydrate = hasRehydrator,
            postAttentionOn102 = !hasIntent && !hasRehydrator,
            stopSelf = !hasIntent && !hasRehydrator,
        )
    }

fun satisfiableCaptureForegroundTypes(
    microphoneGranted: Boolean,
    cameraGranted: Boolean,
    locationGranted: Boolean,
    declared: Set<CaptureForegroundType>,
    mediaProjectionPromotable: Boolean = false,
): Set<CaptureForegroundType> {
    val result = linkedSetOf<CaptureForegroundType>()
    if (CaptureForegroundType.MICROPHONE in declared && microphoneGranted) {
        result += CaptureForegroundType.MICROPHONE
    }
    if (CaptureForegroundType.LOCATION in declared && locationGranted) {
        result += CaptureForegroundType.LOCATION
    }
    if (CaptureForegroundType.CAMERA in declared && cameraGranted) {
        result += CaptureForegroundType.CAMERA
    }
    if (CaptureForegroundType.MEDIA_PROJECTION in declared && mediaProjectionPromotable) {
        result += CaptureForegroundType.MEDIA_PROJECTION
    }
    return result
}

data class EffectiveCapturePlan(
    val types: Set<CaptureForegroundType>,
    val endSession: Boolean,
    val postReplacementNotification: Boolean,
    val missingFromHeld: Set<CaptureForegroundType>,
)

fun effectiveCapturePlan(
    microphoneGranted: Boolean,
    cameraGranted: Boolean,
    locationGranted: Boolean,
    declared: Set<CaptureForegroundType>,
    wishedOn: Set<CaptureForegroundType>? = null,
    liveHeld: Set<CaptureForegroundType>? = null,
    mediaProjectionPromotable: Boolean = false,
): EffectiveCapturePlan {
    if (wishedOn == null) {
        val satisfiable = satisfiableCaptureForegroundTypes(
            microphoneGranted = microphoneGranted,
            cameraGranted = cameraGranted,
            locationGranted = locationGranted,
            declared = declared,
            mediaProjectionPromotable = mediaProjectionPromotable,
        )
        return EffectiveCapturePlan(
            types = satisfiable,
            endSession = false,
            postReplacementNotification = false,
            missingFromHeld = emptySet(),
        )
    }
    val satisfiable = satisfiableCaptureForegroundTypes(
        microphoneGranted = microphoneGranted,
        cameraGranted = cameraGranted,
        locationGranted = locationGranted,
        declared = declared,
        mediaProjectionPromotable = mediaProjectionPromotable,
    )
    val types = linkedSetOf<CaptureForegroundType>()
    if (CaptureForegroundType.MICROPHONE in satisfiable && CaptureForegroundType.MICROPHONE in wishedOn) {
        types += CaptureForegroundType.MICROPHONE
    }
    if (CaptureForegroundType.LOCATION in satisfiable && CaptureForegroundType.LOCATION in wishedOn) {
        types += CaptureForegroundType.LOCATION
    }
    if (CaptureForegroundType.CAMERA in satisfiable && CaptureForegroundType.CAMERA in wishedOn) {
        types += CaptureForegroundType.CAMERA
    }
    if (CaptureForegroundType.MEDIA_PROJECTION in satisfiable && CaptureForegroundType.MEDIA_PROJECTION in wishedOn) {
        types += CaptureForegroundType.MEDIA_PROJECTION
    }
    val endSession = types.isEmpty()
    val missingFromHeld = if (liveHeld != null && !endSession) {
        types - liveHeld
    } else {
        emptySet()
    }
    return EffectiveCapturePlan(
        types = types,
        endSession = endSession,
        postReplacementNotification = false,
        missingFromHeld = missingFromHeld,
    )
}

/**
 * Contract for stopping a `startForegroundService` start whose effective capture plan is empty.
 * When `liveHeld == null`, Android still requires a brief `startForeground` before `stopSelf` and
 * `START_NOT_STICKY` so the system neither throws `ForegroundServiceDidNotStartInTimeException`
 * nor restarts an idle service.
 */
data class EmptyPlanStopAction(
    val briefForegroundBeforeStop: Boolean,
    val restartSticky: Boolean,
)

fun emptyPlanStopAction(liveHeld: Set<CaptureForegroundType>?): EmptyPlanStopAction =
    EmptyPlanStopAction(
        briefForegroundBeforeStop = liveHeld == null,
        restartSticky = false,
    )

/**
 * Whether the service can carry on when the screen session didn't start. It has to hold something else, and has to have
 * given up the screen's foreground type.
 */
fun carriesOnWithoutScreen(
    types: Set<CaptureForegroundType>,
    narrow: (Set<CaptureForegroundType>) -> MaskNarrowResult,
): Boolean {
    val remaining = types - CaptureForegroundType.MEDIA_PROJECTION
    return remaining.isNotEmpty() && narrow(remaining) is MaskNarrowResult.Applied
}

fun captureForegroundTypeForSourceId(sourceId: String): CaptureForegroundType? =
    when (sourceId.trim().lowercase()) {
        "audio", "microphone" -> CaptureForegroundType.MICROPHONE
        "location" -> CaptureForegroundType.LOCATION
        "camera" -> CaptureForegroundType.CAMERA
        "screen" -> CaptureForegroundType.MEDIA_PROJECTION
        else -> null
    }

fun captureForegroundTypesFromTokens(tokens: Set<String>): Set<CaptureForegroundType> =
    tokens.mapNotNull { token ->
        when (token.trim().lowercase()) {
            "microphone" -> CaptureForegroundType.MICROPHONE
            "location" -> CaptureForegroundType.LOCATION
            "camera" -> CaptureForegroundType.CAMERA
            "mediaprojection" -> CaptureForegroundType.MEDIA_PROJECTION
            else -> null
        }
    }.toSet()

fun typesDiagLine(
    granted: Set<CaptureForegroundType>,
    declared: Set<CaptureForegroundType>,
    subset: Set<CaptureForegroundType>,
): String {
    fun formatTokens(types: Set<CaptureForegroundType>): String =
        CaptureForegroundType.entries
            .filter { it in types }
            .joinToString(",") { it.token }

    return "fgs phase=types granted=${formatTokens(granted)} declared=${formatTokens(declared)} subset=${formatTokens(subset)}"
}

fun widgetRefusalReasonForStartException(className: String): ReasonCode =
    when (className) {
        "SecurityException",
        "java.lang.SecurityException",
        "MissingForegroundServiceTypeException",
        "android.app.MissingForegroundServiceTypeException",
        "InvalidForegroundServiceTypeException",
        "android.app.InvalidForegroundServiceTypeException",
        "IllegalArgumentException",
        "java.lang.IllegalArgumentException",
        "EmptyCaptureForegroundSubset",
        -> ReasonCode.PERMISSION_REVOKED
        else -> ReasonCode.FOREGROUND_START_NOT_ALLOWED
    }

/**
 * Whether a state is a fault the owner should be told about.
 *
 * ⚠ **`state != ON` is not the same predicate**, and the difference only became visible when
 * `READY_TO_SET_UP` joined the vocabulary: a source the owner has never asked for is not on and is
 * not broken. Today's only caller passes the observer-level state, which cannot be
 * `READY_TO_SET_UP` — `wishExpressed` is per-source and defaults true — so this excludes it against
 * a future caller rather than a current bug. ⛔ Do not re-collapse it to an inequality; the name of
 * this function is about a state, so it owes a correct answer for every state.
 */
fun needsAttentionForState(state: SourceState): Boolean =
    when (state) {
        SourceState.ON, SourceState.READY_TO_SET_UP -> false
        SourceState.OFF,
        SourceState.SETTING_UP,
        SourceState.PAUSED,
        SourceState.NEEDS_ATTENTION,
        -> true
    }

/**
 * Whether this is the moment to ask for the notification permission.
 *
 * 🔴 **On a fresh install the dialog was the owner's FIRST FRAME.** `onResume` posted a runnable
 * that called `ensureObserving()` and then asked, so the prompt arrived before the app had drawn
 * anything the owner could recognise — and, since a never-set-up source is not actuated, before
 * anything was being taken in at all. It was asking to be allowed to post an ongoing notification
 * about intake that had not started and that the owner had not requested.
 *
 * ✅ The gate is [anySourceWishedOn], because that is what *"the owner has asked for intake"*
 * means now. ⛔ Not the observer's own state word: on a fresh install the observer reduces to
 * `setting up` (desired-on with nothing started), so keying on it would fire the dialog anyway.
 *
 * ⚠ Denial is never re-asked and never blocks: capture runs, the system privacy indicator still
 * shows, and what is lost is the shade surface. The `notifications` shelf row is the route back.
 * ⛔ **[alreadyAsked] has to come from something that outlives the process, and the caller owes
 * that.** This function cannot tell an in-memory flag from a persisted one, and with an in-memory
 * one *"never re-asked"* is only true until the app is killed — which is a sentence this comment
 * carried while being false.
 */
fun shouldAskForNotifications(
    sdkInt: Int,
    anySourceWishedOn: Boolean,
    alreadyAsked: Boolean,
    alreadyGranted: Boolean,
): Boolean {
    if (sdkInt < 33) return false
    if (alreadyAsked) return false
    if (alreadyGranted) return false
    return anySourceWishedOn
}

fun shouldOfferStartAction(isRunning: Boolean, hasEnabledSources: Boolean = true): Boolean =
    !isRunning && hasEnabledSources

fun shouldOfferStopAction(isLiveForegroundService: Boolean): Boolean = isLiveForegroundService

fun startFailureDiagLine(exceptionClassName: String): String =
    "fgs start-failure exception=$exceptionClassName"

