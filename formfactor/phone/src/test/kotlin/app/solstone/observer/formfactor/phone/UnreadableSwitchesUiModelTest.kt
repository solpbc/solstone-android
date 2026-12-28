// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import app.solstone.core.i18n.phoneText
import app.solstone.core.model.ReasonCode
import app.solstone.core.model.SourceState
import app.solstone.observer.harness.ObserverStatus
import app.solstone.observer.harness.SourceStatus
import app.solstone.observer.harness.SourceWish
import app.solstone.observer.harness.SourcesReadModel
import app.solstone.observer.harness.WishStoreReadFailureKind
import app.solstone.observer.harness.WishStoreState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class UnreadableSwitchesUiModelTest {
    private val ioFailure = WishStoreState.Unreadable(
        kind = WishStoreReadFailureKind.IO_ERROR,
        detail = "IOException: EACCES (Permission denied)",
    )

    private fun baseStatus(
        paired: Boolean = true,
        online: Boolean = true,
        refused: Boolean = false,
        pendingCount: Int = 0,
        unreadableSwitches: WishStoreState.Unreadable? = null,
    ) = PhoneStatusModel(
        paired = paired,
        online = online,
        pendingCount = pendingCount,
        hasContentPending = pendingCount > 0,
        awaitingMarkConfirmation = false,
        recoveryCompleted = true,
        audioAwaitingCustody = false,
        refused = refused,
        unreadableSwitches = unreadableSwitches,
    )

    @Test
    fun statusPillPrioritizesUnreadableSwitchesOnPairedAndUnpairedWhileKeepingSummaryUnderneath() {
        val pairedRefused = baseStatus(paired = true, online = false, refused = true, unreadableSwitches = ioFailure)
        assertEquals(StatusPillKind.SWITCHES_UNREADABLE, statusPillKind(pairedRefused))
        val refusedPane = statusPaneCopy(pairedRefused)
        assertNotNull(refusedPane)
        assertTrue(refusedPane.pairAgain, "pair again must remain visible under SwitchesUnreadableBlock")

        val unpaired = baseStatus(paired = false, online = false, unreadableSwitches = ioFailure)
        assertEquals(StatusPillKind.SWITCHES_UNREADABLE, statusPillKind(unpaired))
        assertEquals(statusPillText(unpaired), linkFreeStatusLine(unpaired))

        val cleanUnpaired = baseStatus(paired = false, online = false, unreadableSwitches = null)
        assertEquals(StatusPillKind.NOT_PAIRED, statusPillKind(cleanUnpaired))

        val pairedCaughtUp = baseStatus(paired = true, online = true, pendingCount = 0, unreadableSwitches = ioFailure)
        val caughtUpPane = statusPaneCopy(pairedCaughtUp)
        assertNotNull(caughtUpPane)
        assertEquals(phoneText("android.status.nothing.waiting.sync"), caughtUpPane.lead)
        assertFalse(
            caughtUpPane.lines.contains(phoneText("android.status.everything.journal")),
            "must not render celebratory caught-up sub-line when switches are unreadable",
        )
    }

    @Test
    fun supportStateReportsUnreadableSwitchesOnBothPairedAndUnpairedDevices() {
        val unpaired = PhoneDefaultDetailStatus.Unpaired(
            snapshot = PhoneStatusSnapshot(
                status = baseStatus(paired = false, online = false, unreadableSwitches = ioFailure),
                waiting = emptyList(),
            ),
        )
        val paired = PhoneDefaultDetailStatus.Paired(
            snapshot = PhoneStatusSnapshot(
                status = baseStatus(paired = true, online = true, unreadableSwitches = ioFailure),
                waiting = emptyList(),
            ),
        )
        assertTrue(supportState(unpaired).contains("IOException: EACCES (Permission denied)"))
        assertTrue(supportState(paired).contains("IOException: EACCES (Permission denied)"))
    }

    @Test
    fun deckPartitionShowsCoreAndConfiguredPassiveSourcesOnHomeWhileKeepingUnconfiguredInAddMore() {
        val allSources = listOf("audio", "location", "camera", "screen", "calendar", "obsidian", "screenshots", "folders").map { id ->
            SourceStatus(
                sourceId = id,
                wish = SourceWish.Off,
                state = SourceState.NEEDS_ATTENTION,
                reason = ReasonCode.WISH_STORE_UNREADABLE,
                wishExpressed = false,
            )
        }
        val partition = partitionDeckSources(
            sources = allSources,
            foldersEffectiveState = SourceState.ON,
            configuredPassiveSourceIds = setOf("obsidian", "folders"),
        )
        val onHome = partition.gridSources.map { it.sourceId }.toSet()
        assertEquals(setOf("audio", "location", "camera", "screen", "obsidian", "folders"), onHome)
        assertTrue(partition.quietSources.isEmpty())
    }

    @Test
    fun unreadableSwitchesOutranksStaleAudioOffNoticeAndWidgetRefusalAcrossPresenters() {
        val raw = SourcesReadModel(
            observer = ObserverStatus(SourceState.NEEDS_ATTENTION, ReasonCode.WISH_STORE_UNREADABLE, paired = true),
            sources = listOf(
                SourceStatus("audio", SourceWish.Off, SourceState.NEEDS_ATTENTION, ReasonCode.WISH_STORE_UNREADABLE, wishExpressed = false),
            ),
            unreadableSwitches = ioFailure,
        )
        val presented = presentAudioOffNotice(raw, ReasonCode.AUDIO_CHOICE_NOT_SAVED)
        assertNotNull(presented)
        assertEquals(ioFailure, presented.unreadableSwitches)
        assertEquals(ReasonCode.WISH_STORE_UNREADABLE, presented.observer.reason)
        assertEquals(ReasonCode.WISH_STORE_UNREADABLE, presented.sources.single().reason)

        val notif = derivePhoneIntakeNotification(presented, fgsLive = false, desiredOn = false)
        assertEquals(phoneText("android.push.needs.attention"), notif.stateWord)
        assertTrue(notif.openStatus)

        val status = baseStatus(paired = true, online = true, unreadableSwitches = ioFailure)
        val widget = renderPhoneObserverWidget(
            readModel = presented,
            statusModel = status,
            startOutcome = PhoneWidgetStartOutcome.Refused(ReasonCode.FOREGROUND_START_NOT_ALLOWED),
            notice = ReasonCode.AUDIO_CHOICE_NOT_SAVED,
            keptCurrent = false,
            micHeld = false,
        )
        assertTrue(widget.needsAttention)
        assertFalse(widget.audioChecked)
        assertFalse(widget.audioWishOn)
        assertEquals(ReasonCode.WISH_STORE_UNREADABLE, widget.reason)
        assertNotEquals(phoneText("android.status.switches.unreadable.pill"), widget.syncText)
    }

    @Test
    fun audioOffNoticeSurfacesOnIntakeNotificationEvenWhenDesiredOff() {
        val raw = SourcesReadModel(
            observer = ObserverStatus(SourceState.OFF, ReasonCode.NONE, paired = true),
            sources = listOf(
                SourceStatus("audio", SourceWish.Off, SourceState.OFF, ReasonCode.NONE, wishExpressed = true),
            ),
        )
        val decorated = presentAudioOffNotice(raw, ReasonCode.AUDIO_CHOICE_NOT_SAVED)
        val notif = derivePhoneIntakeNotification(decorated, fgsLive = false, desiredOn = false)
        assertEquals(phoneText("android.push.needs.attention"), notif.stateWord)
        assertEquals(PhoneRoute.SourceDetail("audio"), notif.route)
    }

    @Test
    fun widgetStartRefusalSurfacesOnIntakeNotificationEvenWhenDesiredOff() {
        val raw = SourcesReadModel(
            observer = ObserverStatus(SourceState.OFF, ReasonCode.NONE, paired = true),
            sources = listOf(
                SourceStatus("audio", SourceWish.Off, SourceState.OFF, ReasonCode.NONE, wishExpressed = true),
            ),
        )
        val notif = derivePhoneIntakeNotification(
            snapshot = raw,
            fgsLive = false,
            desiredOn = false,
            startOutcome = PhoneWidgetStartOutcome.Refused(ReasonCode.AUDIO_START_FAILED),
        )
        assertEquals(phoneText("android.push.needs.attention"), notif.stateWord)
        assertEquals(PhoneRoute.SourceDetail("audio"), notif.route)

        val coldNotice = derivePhoneIntakeNotification(
            snapshot = null,
            fgsLive = false,
            desiredOn = false,
            notice = ReasonCode.AUDIO_CHOICE_NOT_SAVED,
        )
        assertEquals(phoneText("android.push.needs.attention"), coldNotice.stateWord)
        assertEquals(PhoneRoute.SourceDetail("audio"), coldNotice.route)

        val refusedOffWidget = renderPhoneObserverWidget(
            readModel = raw,
            statusModel = baseStatus(paired = true, online = true),
            startOutcome = PhoneWidgetStartOutcome.Refused(ReasonCode.AUDIO_START_FAILED),
            keptCurrent = true,
            micHeld = false,
        )
        assertTrue(refusedOffWidget.needsAttention)
        assertEquals(ReasonCode.AUDIO_START_FAILED, refusedOffWidget.reason)
        assertEquals(phoneText("android.push.off"), refusedOffWidget.stateWord)
    }
}
