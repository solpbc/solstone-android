// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import app.solstone.core.identity.GraphRevisions
import app.solstone.core.identity.PairingGraphSnapshot
import app.solstone.core.model.IdentityState
import app.solstone.core.model.PairedHome
import app.solstone.observer.formfactor.phone.PhoneStatusModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class PhoneConnectivityAndLocaleHygieneTest {
    @Test
    fun applyWidgetStatusOverlayEnforcesGuardsAndDelegatesToSharedOverlay() {
        val unpaired = PhoneStatusModel(
            paired = false,
            online = false,
            pendingCount = 0,
            hasContentPending = false,
            awaitingMarkConfirmation = false,
            recoveryCompleted = true,
            audioAwaitingCustody = false,
        )
        // Guarded when keyed sync is disabled, age gate is closed, or status is already legacy-paired.
        assertSame(
            unpaired,
            applyWidgetStatusOverlay(
                status = unpaired,
                keyedSyncEnabled = false,
                ageGateClosed = false,
                admissionAlive = true,
                savedOfflinePairing = false,
            ),
        )
        assertSame(
            unpaired,
            applyWidgetStatusOverlay(
                status = unpaired,
                keyedSyncEnabled = true,
                ageGateClosed = true,
                admissionAlive = true,
                savedOfflinePairing = false,
            ),
        )
        val legacyPaired = unpaired.copy(paired = true, online = false)
        assertSame(
            legacyPaired,
            applyWidgetStatusOverlay(
                status = legacyPaired,
                keyedSyncEnabled = true,
                ageGateClosed = false,
                admissionAlive = true,
                savedOfflinePairing = false,
            ),
        )

        // Delegates through applyStatusOverlay when unlocked and unpaired.
        val active = applyWidgetStatusOverlay(
            status = unpaired,
            keyedSyncEnabled = true,
            ageGateClosed = false,
            admissionAlive = true,
            savedOfflinePairing = false,
        )
        assertTrue(active.paired && active.online && active.connectivityKnown)

        val offline = applyWidgetStatusOverlay(
            status = unpaired,
            keyedSyncEnabled = true,
            ageGateClosed = false,
            admissionAlive = false,
            savedOfflinePairing = true,
        )
        assertTrue(offline.paired && !offline.online && !offline.connecting)
    }

    @Test
    fun activeLegacyPairingFingerprintFiltersAbsentRevokedAndRefused() {
        assertNull(activeLegacyPairingFingerprint(null) { false })
        assertNull(activeLegacyPairingFingerprint(PairingGraphSnapshot.Absent(1)) { false })

        val pairedSnapshot = committedSnapshot(state = IdentityState.PAIRED, fingerprint = "fp-a")
        assertEquals("fp-a", activeLegacyPairingFingerprint(pairedSnapshot) { false })
        assertNull(activeLegacyPairingFingerprint(pairedSnapshot) { true })

        val revokedSnapshot = committedSnapshot(state = IdentityState.REVOKED, fingerprint = "fp-a")
        assertNull(activeLegacyPairingFingerprint(revokedSnapshot) { false })
    }

    @Test
    fun isJournalConnectivityOnlineMatrix() {
        // Age gate closed always fails closed regardless of legacy or keyed status.
        assertFalse(isJournalConnectivityOnline(statusOnline = true, keyedSyncEnabled = true, ageGateClosed = true, keyedAdmissionAlive = true))
        assertFalse(isJournalConnectivityOnline(statusOnline = true, keyedSyncEnabled = false, ageGateClosed = true, keyedAdmissionAlive = false))

        // Age gate open: legacy online OR (keyedSyncEnabled && keyedAdmissionAlive).
        assertTrue(isJournalConnectivityOnline(statusOnline = true, keyedSyncEnabled = false, ageGateClosed = false, keyedAdmissionAlive = false))
        assertTrue(isJournalConnectivityOnline(statusOnline = false, keyedSyncEnabled = true, ageGateClosed = false, keyedAdmissionAlive = true))
        assertFalse(isJournalConnectivityOnline(statusOnline = false, keyedSyncEnabled = false, ageGateClosed = false, keyedAdmissionAlive = true))
        assertFalse(isJournalConnectivityOnline(statusOnline = false, keyedSyncEnabled = true, ageGateClosed = false, keyedAdmissionAlive = false))
    }

    @Test
    fun journalConnectivityTrackerResetsStaleLegacyOnlineAndNeverSynthesizesColdOffline() {
        val tracker = JournalConnectivityTracker()

        // Cold start with an active legacy pairing before any backlog read returns null (unknown),
        // never a synthetic false that would clobber restored state or force a reconnect fetch.
        assertNull(
            tracker.update(
                currentLegacyPairingFingerprint = "fp-a",
                legacyStatusOnline = null,
                keyedSyncEnabled = true,
                ageGateClosed = false,
                keyedAdmissionAlive = false,
            ),
        )

        // Legacy pairing A reports online.
        assertEquals(
            true,
            tracker.update(
                currentLegacyPairingFingerprint = "fp-a",
                legacyStatusOnline = true,
                keyedSyncEnabled = true,
                ageGateClosed = false,
                keyedAdmissionAlive = false,
            ),
        )

        // Closing the age gate immediately drives connectivity offline even with cached legacy online.
        assertEquals(
            false,
            tracker.update(
                currentLegacyPairingFingerprint = "fp-a",
                legacyStatusOnline = null,
                keyedSyncEnabled = true,
                ageGateClosed = true,
                keyedAdmissionAlive = true,
            ),
        )

        // Switching to keyed-only or unpairing/refusing legacy clears cached legacy online immediately
        // so a keyed drop is never masked by stale legacy status.
        assertEquals(
            false,
            tracker.update(
                currentLegacyPairingFingerprint = null,
                legacyStatusOnline = null,
                keyedSyncEnabled = true,
                ageGateClosed = false,
                keyedAdmissionAlive = false,
            ),
        )

        // Live keyed admission reports true immediately even when no legacy pairing exists.
        assertEquals(
            true,
            tracker.update(
                currentLegacyPairingFingerprint = null,
                legacyStatusOnline = null,
                keyedSyncEnabled = true,
                ageGateClosed = false,
                keyedAdmissionAlive = true,
            ),
        )

        // Re-pair legacy A -> legacy B clears cached legacy online to unknown (null) until a fresh read for B arrives.
        assertEquals(
            true,
            tracker.update(
                currentLegacyPairingFingerprint = "fp-a",
                legacyStatusOnline = true,
                keyedSyncEnabled = false,
                ageGateClosed = false,
                keyedAdmissionAlive = false,
            ),
        )
        assertNull(
            tracker.update(
                currentLegacyPairingFingerprint = "fp-b",
                legacyStatusOnline = null,
                keyedSyncEnabled = false,
                ageGateClosed = false,
                keyedAdmissionAlive = false,
            ),
        )
        assertEquals(
            true,
            tracker.update(
                currentLegacyPairingFingerprint = "fp-b",
                legacyStatusOnline = true,
                keyedSyncEnabled = false,
                ageGateClosed = false,
                keyedAdmissionAlive = false,
            ),
        )
    }

    @Test
    fun localeRefreshTrackerDeduplicatesColdAndWarmBroadcastsWithoutDroppingNewLocales() {
        val tracker = LocaleRefreshTracker()

        // Cold process start: onCreate refreshes "en-US", so immediate ACTION_LOCALE_CHANGED skips.
        tracker.markRefreshed("en-US")
        assertFalse(tracker.shouldRefreshForBroadcast("en-US"))

        // Warm config change refreshes "es-419", so following broadcast for "es-419" skips.
        tracker.markRefreshed("es-419")
        assertFalse(tracker.shouldRefreshForBroadcast("es-419"))

        // Broadcast arriving for a genuinely new locale runs once, then deduplicates repeats.
        assertTrue(tracker.shouldRefreshForBroadcast("ja-JP"))
        assertFalse(tracker.shouldRefreshForBroadcast("ja-JP"))

        // Reset allows the same locale to refresh again.
        tracker.reset()
        assertTrue(tracker.shouldRefreshForBroadcast("ja-JP"))
    }

    private fun committedSnapshot(state: IdentityState, fingerprint: String): PairingGraphSnapshot.Committed =
        PairingGraphSnapshot.Committed(
            sequenceNumber = 1,
            revisions = GraphRevisions(1, 1, 1),
            home = PairedHome(
                instanceId = "journal",
                homeLabel = "journal",
                relayOrigin = null,
                caChainFingerprint = "journal-ca",
                clientCertFingerprint = fingerprint,
                observerHandle = null,
                deviceToken = null,
                expiresAt = null,
                state = state,
            ),
            hasDirectEndpoint = true,
            directAssociated = true,
            relayLiveEligible = false,
            directEndpoint = null,
        )
}
