// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import app.solstone.core.model.ReasonCode
import app.solstone.core.model.SourceState
import app.solstone.observer.harness.ObserverStatus
import app.solstone.observer.harness.SourceWish
import app.solstone.observer.harness.SourcesReadModel

import app.solstone.observer.harness.reasonDiagnosis

sealed interface PhoneWidgetStartOutcome {
    data object None : PhoneWidgetStartOutcome
    data class Refused(val reason: ReasonCode) : PhoneWidgetStartOutcome
}

/**
 * The widget's colour roles. [ACTIVE] and [ATTENTION] are the ones a model selects between: no fault
 * or a fault. [ACTIVE] draws the switch when on, in the shell's switch accent; [ATTENTION] inks the
 * header when something needs the owner. [INACTIVE] is the switch when off, ink with no accent.
 */
enum class PhoneObserverWidgetColorRole {
    SURFACE,
    CONTENT,
    ACTIVE,
    INACTIVE,
    ATTENTION,
}

data class PhoneObserverWidgetModel(
    val audioChecked: Boolean,
    val audioWishOn: Boolean,
    val stateWord: String,
    val needsAttention: Boolean,
    val reason: ReasonCode,
    val awaitingMarkConfirmation: Boolean,
    val diagnosis: String? = null,
    val pendingCount: Int,
    /** Null when the widget has nothing it can stand behind: see [renderPhoneObserverWidget]. */
    val syncText: String?,
    val syncDetail: String? = null,
    val colors: Set<PhoneObserverWidgetColorRole>,
    /**
     * Whether a tap turns audio off. ⚠ Not [audioChecked]: a live microphone can sit behind a switch
     * that shows off, and the owner must always be able to stop it. With nothing live, a switch that
     * shows off turns audio on, whatever was saved.
     */
    val tapTurnsAudioOff: Boolean = false,
)

private val FGS_CAPTURE_SOURCE_IDS = setOf("audio", "camera", "location", "screen")

private val AUDIO_CHOICE_NOTICE_REASONS = setOf(
    ReasonCode.AUDIO_CHOICE_NOT_SAVED,
    ReasonCode.AUDIO_CHOICE_NOT_SAVED_STOP_NOT_DURABLE,
    ReasonCode.AUDIO_CHOICE_SAVED_STOP_NOT_DURABLE,
)

fun presentAudioOffNotice(
    model: SourcesReadModel?,
    notice: ReasonCode,
): SourcesReadModel? {
    if (model == null || notice == ReasonCode.NONE) return model
    if (model.unreadableSwitches != null || model.observer.reason == ReasonCode.WISH_STORE_UNREADABLE) {
        return model
    }
    val updatedObserver = model.observer.copy(
        state = SourceState.NEEDS_ATTENTION,
        reason = notice,
    )
    val updatedSources = model.sources.map { source ->
        val shouldRewrite = when (notice) {
            in AUDIO_CHOICE_NOTICE_REASONS -> source.sourceId == "audio"
            ReasonCode.INTAKE_STOPPED_UNEXPECTEDLY ->
                source.sourceId in FGS_CAPTURE_SOURCE_IDS &&
                    source.state in setOf(SourceState.ON, SourceState.SETTING_UP, SourceState.PAUSED)
            else -> source.sourceId == "audio"
        }
        if (shouldRewrite) {
            source.copy(
                state = SourceState.NEEDS_ATTENTION,
                reason = notice,
            )
        } else {
            source
        }
    }
    return model.copy(
        observer = updatedObserver,
        sources = updatedSources,
    )
}

/**
 * [keptCurrent] is whether a foreground service holds the app's process, the one thing that keeps
 * redrawing the widget while the owner is looking at it. Without one Android freezes or kills the
 * process, and whatever was drawn last stays up with nothing to correct it. A word about the link
 * can't stay honest there, so the widget doesn't say one, on any redraw in that state, app window
 * included: a widget is seen when the app is closed, so the line never appears just to vanish.
 */
fun renderPhoneObserverWidget(
    readModel: SourcesReadModel?,
    statusModel: PhoneStatusModel,
    startOutcome: PhoneWidgetStartOutcome,
    notice: ReasonCode = ReasonCode.NONE,
    keptCurrent: Boolean = true,
    micHeld: Boolean = false,
): PhoneObserverWidgetModel {
    val audio = readModel?.sources?.singleOrNull { it.sourceId == "audio" }
    val switchesUnreadable = statusModel.switchesUnreadable ||
        readModel?.unreadableSwitches != null ||
        readModel?.observer?.reason == ReasonCode.WISH_STORE_UNREADABLE ||
        audio?.reason == ReasonCode.WISH_STORE_UNREADABLE
    val audioWish = audio?.wish
    val observer = when {
        switchesUnreadable -> ObserverStatus(SourceState.NEEDS_ATTENTION, ReasonCode.WISH_STORE_UNREADABLE)
        startOutcome is PhoneWidgetStartOutcome.Refused -> ObserverStatus(SourceState.OFF, startOutcome.reason)
        else -> when {
            // ⚠ Ordered before the wish check: an unexpressed source resolves its wish to `Off`, so
            // keying on the wish alone would render it as an owner's choice to be off.
            audio?.wishExpressed == false ->
                ObserverStatus(SourceState.READY_TO_SET_UP, ReasonCode.NONE)
            audioWish == SourceWish.Off -> ObserverStatus(SourceState.OFF, ReasonCode.NONE)
            else -> readModel?.observer ?: ObserverStatus(SourceState.OFF, ReasonCode.NONE)
        }
    }
    val audioState = audio?.state ?: SourceState.OFF
    val presentation = when {
        switchesUnreadable -> ObserverStatus(SourceState.NEEDS_ATTENTION, ReasonCode.WISH_STORE_UNREADABLE)
        notice != ReasonCode.NONE -> ObserverStatus(SourceState.NEEDS_ATTENTION, notice)
        startOutcome is PhoneWidgetStartOutcome.Refused -> observer
        observer.state == SourceState.NEEDS_ATTENTION -> observer
        audioState != SourceState.ON -> ObserverStatus(audioState, audio?.reason ?: ReasonCode.NONE)
        else -> observer
    }
    val audioWishOn = when {
        switchesUnreadable -> false
        readModel == null && (notice == ReasonCode.AUDIO_CHOICE_NOT_SAVED || notice == ReasonCode.AUDIO_CHOICE_NOT_SAVED_STOP_NOT_DURABLE) -> true
        else -> audioWish == SourceWish.On
    }
    val audioChecked = if (switchesUnreadable || notice != ReasonCode.NONE) {
        false
    } else {
        observer.state == SourceState.ON && audioState == SourceState.ON
    }
    // 🔴 A FAULT, not merely "not running" — this was `!audioChecked`, which coloured the widget
    // for attention whenever audio was anything but on. A source the owner never set up would have
    // rendered `ready to set up` in attention colours; so would one they deliberately switched off,
    // and so would one transitionally setting up. ✅ A refusal is still a fault even though it
    // presents as `off`, which is why the reason is the second half of the test and not just the
    // state word.
    // ⚠ `readModel == null` first, and it is the same distinction the wish store draws between
    // Unreadable and Absent: we could not read the sources, which is not the same as reading them
    // and finding nothing wrong. ⛔ Rendering "fine" over an unknown is the confident wrongness the
    // honest-state rules exist to prevent.
    val needsAttention = if (switchesUnreadable || notice != ReasonCode.NONE) {
        true
    } else {
        readModel == null ||
            presentation.state == SourceState.NEEDS_ATTENTION ||
            // ⚠ A microphone the system silenced carries a reason so it can say why, and it is
            // not a fault: nothing is wrong with intake, and it picks up again on its own.
            presentation.reason !in setOf(ReasonCode.NONE, ReasonCode.MICROPHONE_SILENCED)
    }
    val diagnosis = reasonDiagnosis(presentation.reason)
    // Home-screen audio observer widgets are isolated from import review/attention pill changes,
    // and strip `unreadableSwitches` from the sync line so line 3 does not repeat the line-2 fault.
    val widgetStatus = statusModel.copy(
        importReviewCount = 0,
        importsNeedAttention = false,
        unreadableSwitches = null,
    )
    val syncText = if (keptCurrent) statusPillText(widgetStatus) else linkFreeStatusLine(widgetStatus)
    val custody = audioCustodyLines(statusModel)
    val remainingCustody = custody.filter { it != syncText }
    val syncDetail = if (remainingCustody.isNotEmpty()) remainingCustody.joinToString("\n") else null
    return PhoneObserverWidgetModel(
        audioChecked = audioChecked,
        audioWishOn = audioWishOn,
        stateWord = if (readModel == null && !switchesUnreadable && notice == ReasonCode.NONE && startOutcome !is PhoneWidgetStartOutcome.Refused) {
            STATUS_UNAVAILABLE
        } else {
            sourceStateCopy(presentation.state)
        },
        needsAttention = needsAttention,
        reason = presentation.reason,
        awaitingMarkConfirmation = statusModel.awaitingMarkConfirmation,
        diagnosis = diagnosis,
        pendingCount = statusModel.pendingCount,
        syncText = syncText,
        syncDetail = syncDetail,
        colors = buildSet {
            add(PhoneObserverWidgetColorRole.SURFACE)
            add(PhoneObserverWidgetColorRole.CONTENT)
            add(if (needsAttention) PhoneObserverWidgetColorRole.ATTENTION else PhoneObserverWidgetColorRole.ACTIVE)
        },
        tapTurnsAudioOff = keptCurrent && (micHeld || audioWishOn),
    )
}
