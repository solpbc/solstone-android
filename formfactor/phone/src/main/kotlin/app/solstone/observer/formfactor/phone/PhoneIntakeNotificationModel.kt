// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import app.solstone.core.i18n.phoneText

import app.solstone.core.model.ReasonCode
import app.solstone.core.model.SourceState
import app.solstone.observer.harness.SourceStatus
import app.solstone.observer.harness.SourceWish
import app.solstone.observer.harness.SourcesReadModel

val STATUS_UNAVAILABLE get() = phoneText("android.phone.status.unavailable")

data class PhoneIntakeNotificationModel(
    val stateWord: String,
    val route: PhoneRoute?,
    val openStatus: Boolean = false,
)

private val OFF_SURFACE_ATTENTION_REASONS = setOf(
    ReasonCode.AUDIO_CHOICE_NOT_SAVED,
    ReasonCode.AUDIO_CHOICE_NOT_SAVED_STOP_NOT_DURABLE,
    ReasonCode.AUDIO_CHOICE_SAVED_STOP_NOT_DURABLE,
    ReasonCode.INTAKE_STOPPED_UNEXPECTEDLY,
)

fun derivePhoneIntakeNotification(
    snapshot: SourcesReadModel?,
    fgsLive: Boolean,
    desiredOn: Boolean,
    notice: ReasonCode = ReasonCode.NONE,
    startOutcome: PhoneWidgetStartOutcome = PhoneWidgetStartOutcome.None,
): PhoneIntakeNotificationModel {
    if (snapshot == null) {
        if (notice in OFF_SURFACE_ATTENTION_REASONS || startOutcome is PhoneWidgetStartOutcome.Refused) {
            return PhoneIntakeNotificationModel(
                stateWord = phoneText("android.push.needs.attention"),
                route = PhoneRoute.SourceDetail("audio"),
            )
        }
        return PhoneIntakeNotificationModel(
            stateWord = STATUS_UNAVAILABLE,
            route = null,
        )
    }

    val switchesUnreadable = snapshot.unreadableSwitches != null ||
        snapshot.observer.reason == ReasonCode.WISH_STORE_UNREADABLE ||
        snapshot.sources.any { it.reason == ReasonCode.WISH_STORE_UNREADABLE }
    if (switchesUnreadable) {
        return PhoneIntakeNotificationModel(
            stateWord = phoneText("android.push.needs.attention"),
            route = null,
            openStatus = true,
        )
    }

    val offNoticeSources = snapshot.sources.filter {
        it.state == SourceState.NEEDS_ATTENTION && it.reason in OFF_SURFACE_ATTENTION_REASONS
    }
    if (offNoticeSources.isNotEmpty()) {
        return PhoneIntakeNotificationModel(
            stateWord = phoneText("android.push.needs.attention"),
            route = PhoneRoute.SourceDetail(offNoticeSources.minOf { it.sourceId }),
        )
    }
    if (snapshot.observer.state == SourceState.NEEDS_ATTENTION &&
        snapshot.observer.reason in OFF_SURFACE_ATTENTION_REASONS
    ) {
        return PhoneIntakeNotificationModel(
            stateWord = phoneText("android.push.needs.attention"),
            route = PhoneRoute.SourceDetail("audio"),
        )
    }

    if (notice in OFF_SURFACE_ATTENTION_REASONS || startOutcome is PhoneWidgetStartOutcome.Refused) {
        return PhoneIntakeNotificationModel(
            stateWord = phoneText("android.push.needs.attention"),
            route = PhoneRoute.SourceDetail("audio"),
        )
    }

    val enabledSources = snapshot.sources.filter { it.wish == SourceWish.On }
    if (!desiredOn || enabledSources.isEmpty()) {
        return PhoneIntakeNotificationModel(
            stateWord = phoneText("android.push.off"),
            route = null,
        )
    }

    val attentionSources = enabledSources.filter {
        it.state == SourceState.NEEDS_ATTENTION ||
            it.reason == ReasonCode.FOREGROUND_TYPE_NOT_HELD ||
            it.reason == ReasonCode.FOREGROUND_START_NOT_ALLOWED
    }

    if (attentionSources.isNotEmpty()) {
        val minSourceId = attentionSources.minOf { it.sourceId }
        return PhoneIntakeNotificationModel(
            stateWord = phoneText("android.push.needs.attention"),
            route = PhoneRoute.SourceDetail(minSourceId),
        )
    }

    if (snapshot.observer.reason in setOf(
            ReasonCode.SERVICE_KILLED,
            ReasonCode.REBOOTED,
            ReasonCode.FOREGROUND_START_NOT_ALLOWED,
        )) {
        return PhoneIntakeNotificationModel(phoneText("android.push.needs.attention"), null)
    }

    if (enabledSources.any { it.state == SourceState.SETTING_UP }) {
        return PhoneIntakeNotificationModel(
            stateWord = phoneText("android.push.setting.up"),
            route = null,
        )
    }

    if (enabledSources.any { it.state == SourceState.PAUSED }) {
        return PhoneIntakeNotificationModel(
            stateWord = phoneText("android.source.paused"),
            route = null,
        )
    }

    if (fgsLive && enabledSources.all { it.state == SourceState.ON }) {
        return PhoneIntakeNotificationModel(
            stateWord = phoneText("android.push.on"),
            route = null,
        )
    }

    return PhoneIntakeNotificationModel(
        stateWord = phoneText("android.push.setting.up"),
        route = null,
    )
}

fun derivePhoneIntakeNotificationCatching(
    supplier: () -> SourcesReadModel?,
    fgsLive: Boolean,
    desiredOn: Boolean,
    notice: ReasonCode = ReasonCode.NONE,
    startOutcome: PhoneWidgetStartOutcome = PhoneWidgetStartOutcome.None,
): PhoneIntakeNotificationModel =
    runCatching {
        derivePhoneIntakeNotification(
            snapshot = supplier(),
            fgsLive = fgsLive,
            desiredOn = desiredOn,
            notice = notice,
            startOutcome = startOutcome,
        )
    }.getOrElse {
        PhoneIntakeNotificationModel(
            stateWord = STATUS_UNAVAILABLE,
            route = null,
        )
    }
