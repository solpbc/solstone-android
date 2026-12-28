// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import app.solstone.core.model.SilencedFact
import app.solstone.core.model.ReasonCode
import app.solstone.core.model.SourceState
import app.solstone.observer.harness.SourceWish
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PhoneObserverWidgetModelTest {
    @Test
    fun realHarnessAndRegistryFixtureConstructsAndSnapshots() {
        val snapshot = PhoneObserverWidgetHarnessFixture().snapshot(
            providerFresh = true,
            silenced = SilencedFact.NOT_SILENCED,
        )

        assertEquals(SourceState.ON, snapshot.observer.state)
        assertEquals(SourceState.ON, snapshot.sources.single { it.sourceId == "audio" }.state)
    }

    @Test
    fun globalFreshnessAndSilencingMatrixFlowsThroughSourceRegistry() {
        val fixture = PhoneObserverWidgetHarnessFixture()

        val freshNotSilenced = render(fixture, providerFresh = true, silenced = SilencedFact.NOT_SILENCED)
        assertEquals("on", freshNotSilenced.stateWord)
        assertTrue(freshNotSilenced.audioChecked)

        val freshSilenced = render(fixture, providerFresh = true, silenced = SilencedFact.SILENCED)
        assertEquals("paused", freshSilenced.stateWord)
        assertFalse(freshSilenced.audioChecked)
        assertFalse(freshSilenced.needsAttention, "a silenced microphone is not a fault")

        val staleNotSilenced = render(fixture, providerFresh = false, silenced = SilencedFact.NOT_SILENCED)
        assertEquals("needs attention", staleNotSilenced.stateWord)
        assertFalse(staleNotSilenced.audioChecked)

        val staleSilenced = render(fixture, providerFresh = false, silenced = SilencedFact.SILENCED)
        assertEquals("needs attention", staleSilenced.stateWord)
        assertFalse(staleSilenced.audioChecked)
    }

    @Test
    fun silencedAudioUnderAnOnObserverRendersPausedAndUnchecked() {
        val fixture = PhoneObserverWidgetHarnessFixture()
        val snapshot = fixture.snapshot(
            providerFresh = true,
            silenced = SilencedFact.NOT_SILENCED,
            audioSilenced = SilencedFact.SILENCED,
        )

        assertEquals(SourceState.ON, snapshot.observer.state)
        assertEquals(SourceState.PAUSED, snapshot.sources.single { it.sourceId == "audio" }.state)
        assertEquals(SourceState.ON, snapshot.sources.single { it.sourceId == "location" }.state)

        val model = renderPhoneObserverWidget(
            readModel = snapshot,
            statusModel = status(),
            startOutcome = PhoneWidgetStartOutcome.None,
        )

        assertFalse(model.audioChecked)
        assertEquals("paused", model.stateWord)
    }

    @Test
    fun offWishIsUncheckedAndUsesTheOffStateWord() {
        val fixture = PhoneObserverWidgetHarnessFixture()
        fixture.setAudioWish(SourceWish.Off)

        val model = render(fixture, providerFresh = true, silenced = SilencedFact.NOT_SILENCED)

        assertFalse(model.audioChecked)
        assertFalse(model.audioWishOn)
        assertEquals("off", renderPhoneObserverWidget(
            readModel = fixture.snapshot(providerFresh = true, silenced = SilencedFact.NOT_SILENCED),
            statusModel = status(),
            startOutcome = PhoneWidgetStartOutcome.None,
        ).stateWord)
    }

    @Test
    fun rejectedWidgetStartIsOffWithAttentionWithoutLatchingWish() {
        val fixture = PhoneObserverWidgetHarnessFixture()

        val model = renderPhoneObserverWidget(
            readModel = fixture.snapshot(providerFresh = true, silenced = SilencedFact.NOT_SILENCED),
            statusModel = status(),
            startOutcome = PhoneWidgetStartOutcome.Refused(ReasonCode.FOREGROUND_START_NOT_ALLOWED),
        )

        assertFalse(model.audioChecked)
        assertTrue(model.audioWishOn)
        assertTrue(model.needsAttention)
        assertEquals("off", model.stateWord)
        assertEquals(ReasonCode.FOREGROUND_START_NOT_ALLOWED, model.reason)
    }

    /** A switch can show off over a saved On, and over a live microphone. The tap has to fit what is live. */
    @Test
    fun aTapTurnsAudioOffOnlyWhileTheObserverIsLive() {
        fun tapStops(
            live: Boolean,
            mic: Boolean,
            wish: SourceWish = SourceWish.On,
            outcome: PhoneWidgetStartOutcome = PhoneWidgetStartOutcome.None,
            notice: ReasonCode = ReasonCode.NONE,
        ): Boolean {
            val fixture = PhoneObserverWidgetHarnessFixture()
            fixture.setAudioWish(wish)
            return renderPhoneObserverWidget(
                readModel = fixture.snapshot(providerFresh = true, silenced = SilencedFact.NOT_SILENCED),
                statusModel = status(),
                startOutcome = outcome,
                notice = notice,
                keptCurrent = live,
                micHeld = mic,
            ).tapTurnsAudioOff
        }
        val refused = PhoneWidgetStartOutcome.Refused(ReasonCode.FOREGROUND_START_NOT_ALLOWED)
        assertFalse(tapStops(live = false, mic = false), "paused with audio saved on")
        assertFalse(tapStops(live = false, mic = false, outcome = refused), "a refused start")
        assertFalse(tapStops(live = false, mic = false, notice = ReasonCode.AUDIO_CHOICE_NOT_SAVED), "a choice that wasn't saved")
        assertTrue(tapStops(live = true, mic = true))
        assertTrue(tapStops(live = true, mic = true, notice = ReasonCode.AUDIO_CHOICE_NOT_SAVED), "live behind a switch that shows off")
        assertTrue(tapStops(live = true, mic = true, wish = SourceWish.Off), "live though it is off")
        assertFalse(tapStops(live = true, mic = false, wish = SourceWish.Off), "live for another source")
    }

    @Test
    fun notificationPresentationUsesApprovedStateWordAndStatusPillText() {
        val calm = renderPhoneObserverWidget(
            readModel = PhoneObserverWidgetHarnessFixture().snapshot(true, SilencedFact.NOT_SILENCED),
            statusModel = status(pendingCount = 3),
            startOutcome = PhoneWidgetStartOutcome.None,
        )
        assertEquals("on", calm.stateWord)
        assertEquals("3 waiting", calm.syncText)

        val active = renderPhoneObserverWidget(
            readModel = PhoneObserverWidgetHarnessFixture().snapshot(true, SilencedFact.NOT_SILENCED),
            statusModel = status(pendingCount = 3).copy(activelyTransferring = true),
            startOutcome = PhoneWidgetStartOutcome.None,
        )
        assertEquals("on", active.stateWord)
        assertEquals("3 syncing", active.syncText)
    }

    @Test
    fun pendingCountIsCopiedWithoutInventingProgressCopy() {
        val model = renderPhoneObserverWidget(
            readModel = PhoneObserverWidgetHarnessFixture().snapshot(true, SilencedFact.NOT_SILENCED),
            statusModel = status(pendingCount = 7),
            startOutcome = PhoneWidgetStartOutcome.None,
        )

        assertEquals(7, model.pendingCount)
        assertEquals("7 waiting", model.syncText)
    }

    @Test
    fun aWidgetNothingKeepsCurrentSaysNothingAboutTheLink() {
        val linkWords = mapOf(
            "connected" to status(),
            "2 waiting" to status(pendingCount = 2),
            "2 syncing" to status(pendingCount = 2).copy(activelyTransferring = true),
            STATUS_CONNECTING to status().copy(online = false, connecting = true),
            "offline · 2 waiting" to status(pendingCount = 2).copy(online = false),
        )
        linkWords.forEach { (word, status) ->
            val kept = render(status, keptCurrent = true)
            assertEquals(word, kept.syncText)

            val unattended = render(status, keptCurrent = false)
            assertEquals(null, unattended.syncText, "$word left on a widget nothing redraws")
            assertEquals(
                listOf(PhoneWidgetLineKind.HEADER),
                phoneWidgetCandidateLines(unattended, "audio").map { it.kind },
                "$word left a line behind",
            )
        }
    }

    @Test
    fun aWidgetNothingKeepsCurrentStillSaysWhatThePhoneItselfHolds() {
        val held = mapOf(
            "on this device" to status().copy(paired = false),
            "pair again" to status(pendingCount = 3).copy(refused = true),
            "confirm the mark" to status(awaitingMarkConfirmation = true, pendingCount = 3),
            "waiting to sync" to status(audioAwaitingCustody = true),
        )
        held.forEach { (line, status) ->
            assertEquals(line, render(status, keptCurrent = false).syncText)
        }
    }

    private fun render(status: PhoneStatusModel, keptCurrent: Boolean) =
        renderPhoneObserverWidget(
            readModel = PhoneObserverWidgetHarnessFixture().snapshot(true, SilencedFact.NOT_SILENCED),
            statusModel = status,
            startOutcome = PhoneWidgetStartOutcome.None,
            keptCurrent = keptCurrent,
        )

    @Test
    fun lightAndDarkPaletteUseOnlyNamedSolstoneRoles() {
        val normal = renderPhoneObserverWidget(
            readModel = PhoneObserverWidgetHarnessFixture().snapshot(true, SilencedFact.NOT_SILENCED),
            statusModel = status(),
            startOutcome = PhoneWidgetStartOutcome.None,
        )
        val attention = renderPhoneObserverWidget(
            readModel = null,
            statusModel = status(),
            startOutcome = PhoneWidgetStartOutcome.None,
        )

        assertEquals(
            setOf(
                PhoneObserverWidgetColorRole.SURFACE,
                PhoneObserverWidgetColorRole.CONTENT,
                PhoneObserverWidgetColorRole.ACTIVE,
            ),
            normal.colors,
        )
        assertEquals(
            setOf(
                PhoneObserverWidgetColorRole.SURFACE,
                PhoneObserverWidgetColorRole.CONTENT,
                PhoneObserverWidgetColorRole.ATTENTION,
            ),
            attention.colors,
        )
    }

    @Test
    fun audioOffNoticeColdRendersAttentionAndDiagnosis() {
        val notice = ReasonCode.AUDIO_CHOICE_NOT_SAVED
        val model = renderPhoneObserverWidget(
            readModel = null,
            statusModel = status(),
            startOutcome = PhoneWidgetStartOutcome.None,
            notice = notice,
        )

        assertEquals("needs attention", model.stateWord)
        assertEquals("connected", model.syncText)
        assertEquals(app.solstone.observer.harness.reasonDiagnosis(notice), model.diagnosis)
        assertTrue(model.needsAttention)
        assertFalse(model.audioChecked)
        assertTrue(model.audioWishOn)
        assertEquals(notice, model.reason)
    }

    @Test
    fun audioOffNoticePostInitClearsOnStatesAndRendersDiagnosis() {
        val fixture = PhoneObserverWidgetHarnessFixture()
        val snapshot = fixture.snapshot(providerFresh = true, silenced = SilencedFact.NOT_SILENCED)
        val notice = ReasonCode.INTAKE_STOPPED_UNEXPECTEDLY

        val presented = presentAudioOffNotice(snapshot, notice)
        kotlin.test.assertNotNull(presented)
        assertTrue(presented.sources.none { it.state == SourceState.ON }, "No source should remain in ON state")

        val model = renderPhoneObserverWidget(
            readModel = presented,
            statusModel = status(),
            startOutcome = PhoneWidgetStartOutcome.None,
            notice = notice,
        )

        assertEquals("needs attention", model.stateWord)
        assertEquals("connected", model.syncText)
        assertEquals(app.solstone.observer.harness.reasonDiagnosis(notice), model.diagnosis)
        assertEquals(ReasonCode.INTAKE_STOPPED_UNEXPECTEDLY, model.reason)
        assertTrue(model.needsAttention)
    }

    @Test
    fun presentAudioOffNoticeScopesBlastRadiusByNoticeKind() {
        val model = app.solstone.observer.harness.SourcesReadModel(
            observer = app.solstone.observer.harness.ObserverStatus(SourceState.ON, ReasonCode.NONE),
            sources = listOf(
                app.solstone.observer.harness.SourceStatus("audio", SourceWish.On, SourceState.ON, ReasonCode.NONE),
                app.solstone.observer.harness.SourceStatus("location", SourceWish.On, SourceState.ON, ReasonCode.NONE),
                app.solstone.observer.harness.SourceStatus("obsidian", SourceWish.On, SourceState.ON, ReasonCode.NONE),
                app.solstone.observer.harness.SourceStatus("calendar", SourceWish.On, SourceState.ON, ReasonCode.NONE),
                app.solstone.observer.harness.SourceStatus("camera", SourceWish.Off, SourceState.OFF, ReasonCode.NONE),
            ),
        )

        // AUDIO_CHOICE_* rewrites audio only — never location, obsidian, calendar, or off camera.
        for (choiceNotice in listOf(
            ReasonCode.AUDIO_CHOICE_NOT_SAVED,
            ReasonCode.AUDIO_CHOICE_NOT_SAVED_STOP_NOT_DURABLE,
            ReasonCode.AUDIO_CHOICE_SAVED_STOP_NOT_DURABLE,
        )) {
            val out = presentAudioOffNotice(model, choiceNotice)!!
            val byId = out.sources.associateBy { it.sourceId }
            assertEquals(SourceState.NEEDS_ATTENTION, byId.getValue("audio").state)
            assertEquals(choiceNotice, byId.getValue("audio").reason)
            assertEquals(SourceState.ON, byId.getValue("location").state)
            assertEquals(SourceState.ON, byId.getValue("obsidian").state)
            assertEquals(SourceState.ON, byId.getValue("calendar").state)
            assertEquals(SourceState.OFF, byId.getValue("camera").state)
        }

        // INTAKE_STOPPED_UNEXPECTEDLY rewrites active FGS sources only, sparing passive sources and OFF FGS.
        val stopped = presentAudioOffNotice(model, ReasonCode.INTAKE_STOPPED_UNEXPECTEDLY)!!
        val stoppedById = stopped.sources.associateBy { it.sourceId }
        assertEquals(SourceState.NEEDS_ATTENTION, stoppedById.getValue("audio").state)
        assertEquals(SourceState.NEEDS_ATTENTION, stoppedById.getValue("location").state)
        assertEquals(SourceState.ON, stoppedById.getValue("obsidian").state)
        assertEquals(SourceState.ON, stoppedById.getValue("calendar").state)
        assertEquals(SourceState.OFF, stoppedById.getValue("camera").state)
    }

    @Test
    fun aPairingMissingItsCredentialNeedsAttentionOnTheWidgetWhileANeverPairedPhoneDoesNot() {
        val halfPaired = renderPhoneObserverWidget(
            readModel = PhoneObserverWidgetHarnessFixture(credentialPresent = false)
                .snapshot(true, SilencedFact.NOT_SILENCED),
            statusModel = status(),
            startOutcome = PhoneWidgetStartOutcome.None,
        )
        assertTrue(halfPaired.needsAttention)
        assertEquals(ReasonCode.UNPAIRED, halfPaired.reason)
        assertFalse(halfPaired.audioChecked)

        val neverPaired = renderPhoneObserverWidget(
            readModel = PhoneObserverWidgetHarnessFixture(credentialPresent = false, identityState = null)
                .snapshot(true, SilencedFact.NOT_SILENCED),
            statusModel = status(),
            startOutcome = PhoneWidgetStartOutcome.None,
        )
        assertFalse(neverPaired.needsAttention)
        assertEquals(ReasonCode.NONE, neverPaired.reason)
        assertTrue(neverPaired.audioChecked)
    }

    @Test
    fun awaitingMarkConfirmationPresentsInWidget() {
        val trueStatus = status(awaitingMarkConfirmation = true)
        val falseStatus = status(awaitingMarkConfirmation = false)

        val trueRendered = renderPhoneObserverWidget(
            readModel = PhoneObserverWidgetHarnessFixture().snapshot(true, SilencedFact.NOT_SILENCED),
            statusModel = trueStatus,
            startOutcome = PhoneWidgetStartOutcome.None,
        )
        val falseRendered = renderPhoneObserverWidget(
            readModel = PhoneObserverWidgetHarnessFixture().snapshot(true, SilencedFact.NOT_SILENCED),
            statusModel = falseStatus,
            startOutcome = PhoneWidgetStartOutcome.None,
        )

        assertEquals(StatusPillKind.AWAITING_MARK_CONFIRMATION, statusPillKind(trueStatus))
        assertEquals(statusPillText(trueStatus), trueRendered.syncText)
        assertTrue(trueRendered.awaitingMarkConfirmation)
        assertFalse(falseRendered.awaitingMarkConfirmation)
        assertEquals(falseRendered.needsAttention, trueRendered.needsAttention)
        assertEquals(falseRendered.colors, trueRendered.colors)
    }

    private fun render(
        fixture: PhoneObserverWidgetHarnessFixture,
        providerFresh: Boolean,
        silenced: SilencedFact,
    ): PhoneObserverWidgetModel =
        renderPhoneObserverWidget(
            readModel = fixture.snapshot(providerFresh, silenced),
            statusModel = status(),
            startOutcome = PhoneWidgetStartOutcome.None,
        )

    @Test
    fun widgetSyncDetailSurfacesTheGapAndCustody() {
        val now = System.currentTimeMillis()
        val gap = status(losses = listOf(PhoneGapLoss("loss", now, now, false)), gateOpen = true)
        val interrupted = renderPhoneObserverWidget(
            readModel = PhoneObserverWidgetHarnessFixture().snapshot(true, SilencedFact.NOT_SILENCED),
            statusModel = gap,
            startOutcome = PhoneWidgetStartOutcome.None,
        )
        assertEquals(app.solstone.core.spool.GAP_HEADLINE, interrupted.syncText)
        assertEquals(app.solstone.core.spool.GAP_TODAY, interrupted.syncDetail)

        val custody = renderPhoneObserverWidget(
            readModel = PhoneObserverWidgetHarnessFixture().snapshot(true, SilencedFact.NOT_SILENCED),
            statusModel = status(audioAwaitingCustody = true),
            startOutcome = PhoneWidgetStartOutcome.None,
        )
        assertEquals("on this device", custody.syncDetail)

        val both = renderPhoneObserverWidget(
            readModel = PhoneObserverWidgetHarnessFixture().snapshot(true, SilencedFact.NOT_SILENCED),
            statusModel = gap.copy(audioAwaitingCustody = true),
            startOutcome = PhoneWidgetStartOutcome.None,
        )
        assertEquals("waiting to sync", both.syncText)
        assertEquals(
            "there's a gap in your journal\nsome of what you shared today didn't reach it.\non this device",
            both.syncDetail,
        )

        val connected = renderPhoneObserverWidget(
            readModel = PhoneObserverWidgetHarnessFixture().snapshot(true, SilencedFact.NOT_SILENCED),
            statusModel = status(),
            startOutcome = PhoneWidgetStartOutcome.None,
        )
        assertEquals(null, connected.syncDetail)
        assertEquals("connected", connected.syncText)
    }

    @Test
    fun widgetSyncTextIsIsolatedFromImportReviewAndAttentionStates() {
        val reviewStatus = status().copy(importReviewCount = 2)
        assertEquals("2 ready to review", statusPillText(reviewStatus))
        val renderedReview = renderPhoneObserverWidget(
            readModel = PhoneObserverWidgetHarnessFixture().snapshot(true, SilencedFact.NOT_SILENCED),
            statusModel = reviewStatus,
            startOutcome = PhoneWidgetStartOutcome.None,
        )
        assertEquals("connected", renderedReview.syncText)
        assertFalse(renderedReview.needsAttention)

        val attentionStatus = status().copy(importsNeedAttention = true)
        assertEquals(StatusPillKind.IMPORT_ATTENTION, statusPillKind(attentionStatus))
        val renderedAttention = renderPhoneObserverWidget(
            readModel = PhoneObserverWidgetHarnessFixture().snapshot(true, SilencedFact.NOT_SILENCED),
            statusModel = attentionStatus,
            startOutcome = PhoneWidgetStartOutcome.None,
        )
        assertEquals("connected", renderedAttention.syncText)
        assertFalse(renderedAttention.needsAttention)
    }

    private fun status(
        pendingCount: Int = 0,
        awaitingMarkConfirmation: Boolean = false,
        recoveryCompleted: Boolean = true,
        audioAwaitingCustody: Boolean = false,
        losses: List<PhoneGapLoss> = emptyList(),
        gateOpen: Boolean = false,
    ): PhoneStatusModel =
        PhoneStatusModel(
            paired = true,
            online = true,
            pendingCount = pendingCount,
            hasContentPending = pendingCount > 0,
            awaitingMarkConfirmation = awaitingMarkConfirmation,
            recoveryCompleted = recoveryCompleted,
            audioAwaitingCustody = audioAwaitingCustody,
            gapLosses = losses,
            gateOpen = gateOpen,
        )
}
