// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.work

import app.solstone.core.identity.ClientCredential
import app.solstone.core.identity.ClientCredentialStore
import app.solstone.core.identity.GraphMutationResult
import app.solstone.core.identity.GraphRevisions
import app.solstone.core.identity.IdentityStore
import app.solstone.core.identity.JournalConfirmation
import app.solstone.core.identity.JournalConfirmationStore
import app.solstone.core.identity.JournalMarkRecord
import app.solstone.core.identity.JournalMarkStore
import app.solstone.core.identity.JournalVersionRecord
import app.solstone.core.identity.JournalVersionStore
import app.solstone.core.identity.ObtainResult
import app.solstone.core.identity.PairingGeneration
import app.solstone.core.identity.PairingGraphSnapshot
import app.solstone.core.identity.PairingLease
import app.solstone.core.identity.PairingProvenance
import app.solstone.core.identity.PairingPublisher
import app.solstone.core.identity.PersistenceIssue
import app.solstone.core.identity.PushKeyAccess
import app.solstone.core.identity.StoreInspectResult
import app.solstone.core.identity.SubscriptionHandle
import app.solstone.core.model.DirectEndpoint
import app.solstone.core.model.IdentityState
import app.solstone.core.model.PairedHome
import app.solstone.core.pl.EndpointStore
import app.solstone.core.pl.HttpResponse
import app.solstone.core.pl.JournalIdentityRefreshCoordinator
import app.solstone.core.pl.JournalVersionRefreshCoordinator
import app.solstone.core.pl.PlHttpClient
import app.solstone.core.pl.RelayAccessRefreshCoordinator
import app.solstone.core.pl.browser.BrowserHttpResponse
import app.solstone.core.pl.browser.JournalBrowserUpstream
import app.solstone.core.pl.browser.JournalBrowserUpstreamFactory
import app.solstone.platform.identity.file.KeyedSetup
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ActivePairingTest {
    private val keyedPairing = PairingGeneration("keyed-home", "sha256:keyed-dev")
    private val legacyPairing = PairingGeneration("legacy-home", "sha256:legacy-dev")

    private class StaticPublisher(var snap: PairingGraphSnapshot) : PairingPublisher, PushKeyAccess {
        override fun currentSnapshot(): PairingGraphSnapshot = snap
        override fun subscribe(observer: (PairingGraphSnapshot) -> Unit): SubscriptionHandle = SubscriptionHandle {}
        override fun <T> withMutationBoundary(block: () -> T): T = block()
        override fun acquireDirectLease(): PairingLease.Direct? = null
        override fun acquireRelayLease(): PairingLease.Relay? = null
        override fun validateLease(lease: PairingLease): Boolean = false
        override fun installOrReplace(
            home: PairedHome,
            credential: ClientCredential,
            directEndpoint: DirectEndpoint?,
            isDirectAssociated: Boolean,
            provenance: PairingProvenance,
            directEndpoints: List<DirectEndpoint>,
        ): GraphMutationResult = GraphMutationResult.Conflict("unused")
        override fun replaceDirectEndpoints(
            expected: PairingGraphSnapshot.Committed,
            endpoints: List<DirectEndpoint>,
        ): GraphMutationResult = GraphMutationResult.Conflict("unused")
        override fun updateRelayAccess(
            expectedPairing: PairingGeneration,
            relayOrigin: String,
            deviceToken: String,
            expiresAt: String?,
        ): GraphMutationResult = GraphMutationResult.Conflict("unused")
        override fun revokeRelayAccess(expectedPairing: PairingGeneration): GraphMutationResult =
            GraphMutationResult.Conflict("unused")
        override fun forget(): GraphMutationResult = GraphMutationResult.Conflict("unused")
        override fun associateDirectIfProven(
            expectedPairing: PairingGeneration,
            endpoint: DirectEndpoint,
            proof: () -> Boolean,
        ): Boolean = false
        override fun readPushKey(generation: PairingGeneration): ByteArray? = null
        override fun obtainPushKey(generation: PairingGeneration): ObtainResult = ObtainResult.Obtained(ByteArray(0))
    }

    private fun legacySnapshot(state: IdentityState = IdentityState.PAIRED) = PairingGraphSnapshot.Committed(
        sequenceNumber = 1L,
        revisions = GraphRevisions(1, 1, 1),
        home = PairedHome(
            instanceId = legacyPairing.instanceId,
            homeLabel = "legacy",
            relayOrigin = null,
            caChainFingerprint = "sha256:legacy-ca",
            clientCertFingerprint = legacyPairing.clientCertFingerprint,
            observerHandle = "phone",
            deviceToken = null,
            expiresAt = null,
            state = state,
        ),
        hasDirectEndpoint = true,
        directAssociated = true,
        relayLiveEligible = false,
    )

    private fun stores(
        publisher: StaticPublisher = StaticPublisher(PairingGraphSnapshot.Absent(0L)),
        confirmed: Boolean = true,
        keyedEnabled: Boolean = false,
        keyedOverride: KeyedJournal? = null,
    ): SyncStores {
        val jv = object : JournalVersionStore {
            var r: JournalVersionRecord? = null
            override fun load() = r
            override fun save(record: JournalVersionRecord) { r = record }
            override fun clear() { r = null }
        }
        val jm = object : JournalMarkStore {
            var r: JournalMarkRecord? = null
            override fun load() = r
            override fun save(record: JournalMarkRecord) { r = record }
            override fun clear() { r = null }
        }
        val conf = object : JournalConfirmationStore {
            override fun inspect() = if (confirmed) {
                StoreInspectResult.Ready(JournalConfirmation(legacyPairing.clientCertFingerprint))
            } else {
                StoreInspectResult.Missing
            }
            override fun confirm(fingerprint: String) = Unit
            override fun settle() = Unit
            override fun addListener(listener: () -> Unit): () -> Unit = {}
        }
        val mut = PublisherIdentityMutatorAdapter(publisher)
        return SyncStores(
            publisher = publisher,
            pushKeys = publisher,
            endpointStore = object : EndpointStore {
                override fun load(): app.solstone.core.pl.DirectEndpoint? = null
                override fun save(endpoint: app.solstone.core.pl.DirectEndpoint) = Unit
                override fun clear() = Unit
            },
            credentialStore = object : ClientCredentialStore {
                override fun load(): ClientCredential? = null
                override fun save(credential: ClientCredential) = Unit
                override fun clear() = Unit
            },
            identityStore = object : IdentityStore {
                override fun load(): PairedHome? = null
                override fun save(home: PairedHome) = Unit
                override fun clear() = Unit
            },
            identityMutator = mut,
            journalVersionStore = jv,
            journalVersionCoordinator = JournalVersionRefreshCoordinator(jv),
            relayAccessCoordinator = RelayAccessRefreshCoordinator(mut),
            journalMarkStore = jm,
            journalIdentityCoordinator = JournalIdentityRefreshCoordinator(jm, publisher = publisher),
            journalConfirmationStore = conf,
            keyedEnabled = keyedEnabled,
            keyedJournalOverride = keyedOverride,
        )
    }

    private fun fakeClient(): PlHttpClient = object : PlHttpClient {
        override fun request(
            method: String,
            path: String,
            headers: Map<String, String>,
            body: ByteArray?,
            maxResponseBytes: Int,
        ): HttpResponse = HttpResponse(200, emptyMap(), ByteArray(0))
    }

    private fun fakeBrowser(): JournalBrowserUpstream = object : JournalBrowserUpstream {
        override val isPoisoned = false
        override fun close() = Unit
        override fun request(
            method: String,
            path: String,
            headers: Map<String, String>,
            body: ByteArray?,
        ): BrowserHttpResponse = error("unused")
    }

    @Test fun holdsPairingAnswersOnlyWhatIsKnown() {
        val other = PairingGeneration("other-home", "sha256:other-dev")
        val absent = PairingGraphSnapshot.Absent(0L)
        val uncertain = PairingGraphSnapshot.Uncertain(0L, PersistenceIssue.PERSISTENCE_FAILED)
        fun older(snapshot: PairingGraphSnapshot, keyed: KeyedJournal? = null) =
            stores(publisher = StaticPublisher(snapshot), keyedEnabled = keyed != null, keyedOverride = keyed)

        // Only an older pairing: newer ones are off, or their slot was read and is empty.
        for (keyed in listOf(null, KeyedJournal.forTest(vacant = { true }))) {
            assertEquals(true, older(legacySnapshot(), keyed).holdsPairing(legacyPairing))
            assertEquals(false, older(legacySnapshot(), keyed).holdsPairing(other))
            assertEquals(false, older(legacySnapshot(IdentityState.REVOKED), keyed).holdsPairing(legacyPairing))
            assertEquals(false, older(absent, keyed).holdsPairing(legacyPairing))
            assertNull(older(uncertain, keyed).holdsPairing(legacyPairing))
        }

        // Nothing stored, but the newer slot can't be read or is part way through setup.
        val unknown = KeyedJournal.forTest()
        assertEquals(true, older(legacySnapshot(), unknown).holdsPairing(legacyPairing))
        assertNull(older(legacySnapshot(), unknown).holdsPairing(keyedPairing))
        assertNull(older(absent, unknown).holdsPairing(keyedPairing))
        assertNull(older(uncertain, unknown).holdsPairing(keyedPairing))

        // A newer pairing is stored and the process has just started. It wins over the older one.
        var stored: KeyedSetup.StoredPairing? =
            KeyedSetup.StoredPairing(keyedPairing, "sha256:keyed-ca", isRelay = false)
        var intact = true
        var removed = false
        val keyed = KeyedJournal.forTest(confirmed = { stored })
        val s = older(legacySnapshot(), keyed)
        assertNull(s.holdsPairing(keyedPairing))
        assertEquals(false, s.holdsPairing(legacyPairing))
        assertEquals(false, s.holdsPairing(other))

        val admission = keyed.state.adopt(
            keyedPairing, "sha256:keyed-ca", fakeClient(), fakeBrowser(), { removed }, { false },
            intact = { intact }, onRemoved = keyed::noteCleared,
        ) as KeyedJournal.Admission
        assertEquals(true, s.holdsPairing(keyedPairing))
        assertEquals(false, s.holdsPairing(legacyPairing))

        // Still published, but its connection or its guard failed. Neither is a revocation.
        intact = false
        assertNull(s.holdsPairing(keyedPairing))
        assertEquals(false, s.holdsPairing(other))
        stored = null
        assertNull(s.holdsPairing(keyedPairing))
        assertNull(s.holdsPairing(other))

        removed = true
        admission.close()
        val receipt = keyed.observed.value as KeyedJournal.Removed
        assertEquals(false, s.holdsPairing(keyedPairing))
        stored = KeyedSetup.StoredPairing(keyedPairing, "sha256:keyed-ca", isRelay = false)
        keyed.state.acknowledge(receipt) {
            assertSame(KeyedJournal.Unavailable, keyed.observed.value)
            assertNull(s.holdsPairing(keyedPairing))
            assertEquals(false, s.holdsPairing(legacyPairing))
            stored = null
            assertNull(s.holdsPairing(other))
        }
    }

    @Test fun openPairedBrowserReachesOnlyThePairingAskedFor() {
        val older = mutableListOf<String>()
        fun SyncStores.open(expected: PairingGeneration, stop: Boolean = false, relay: Boolean = false) =
            openPairedBrowser(expected, stop = { stop }) { onLegOpened ->
                JournalBrowserUpstreamFactory {
                    older += "opened"
                    onLegOpened(relay)
                    fakeBrowser()
                }
            }
        val vacant = KeyedJournal.forTest(vacant = { true })
        val alone = stores(publisher = StaticPublisher(legacySnapshot()), keyedEnabled = true, keyedOverride = vacant)
        assertFalse(alone.open(legacyPairing).isRelay)
        assertTrue(alone.open(legacyPairing, relay = true).isRelay)
        assertEquals(2, older.size)
        older.clear()
        assertFailsWith<IOException> { alone.open(legacyPairing, stop = true) }
        assertFailsWith<IOException> { alone.open(keyedPairing) }
        for (snapshot in listOf(
            legacySnapshot(IdentityState.REVOKED),
            PairingGraphSnapshot.Absent(0L),
            PairingGraphSnapshot.Uncertain(0L, PersistenceIssue.PERSISTENCE_FAILED),
        )) {
            val unusable = stores(publisher = StaticPublisher(snapshot), keyedEnabled = true, keyedOverride = vacant)
            assertFailsWith<IOException> { unusable.open(legacyPairing) }
        }

        // A stored newer pairing that isn't connected is reconnected, and never replaced by the older one.
        var connects = false
        var made = 0
        var broken = 0
        lateinit var keyed: KeyedJournal
        fun connect() {
            made += 1
            val own = made
            keyed.state.adopt(
                keyedPairing, "sha256:keyed-ca", fakeClient(), fakeBrowser(), { false }, { false },
                intact = { own > broken }, isRelay = true,
            )
        }
        keyed = KeyedJournal.forTest(confirmed = {
            if (connects) connect()
            KeyedSetup.StoredPairing(keyedPairing, "sha256:keyed-ca", isRelay = true)
        })
        val both = stores(publisher = StaticPublisher(legacySnapshot()), keyedEnabled = true, keyedOverride = keyed)
        assertFailsWith<IOException> { both.open(keyedPairing) }
        assertFailsWith<IOException> { both.open(legacyPairing) }
        connects = true
        assertTrue(both.open(keyedPairing).isRelay)
        connects = false
        assertTrue(both.open(keyedPairing).isRelay, "a live one is used as it is")
        assertFailsWith<IOException> { both.open(legacyPairing) }
        assertFailsWith<IOException> { both.open(keyedPairing, stop = true) }
        broken = made
        connects = true
        assertTrue(both.open(keyedPairing).isRelay, "a dead one is replaced in the same call")
        assertEquals(2, made)
        connects = false
        broken = made
        assertFailsWith<IOException> { both.open(keyedPairing) }
        assertEquals(emptyList<String>(), older)
    }

    @Test fun disabledKeyedNeverTouchesKeyedJournalWithFakePublisher() {
        val pub = StaticPublisher(legacySnapshot())
        val s = stores(publisher = pub, keyedEnabled = false)
        assertNull(s.defaultAcquireKeyed())
        assertNull(s.acquireKeyed())
        val active = assertNotNull(s.authorizedPairing())
        assertFalse(active.keyed)
        assertEquals(legacyPairing, active.pairing)
        assertEquals(legacyPairing, s.pairingIdentity(includeOfflineKeyed = true)?.pairing)
        assertEquals(legacyPairing, s.displayPairing(includeOfflineKeyed = true)?.pairing)
    }

    @Test fun keyedFirstPrecedenceAndNoFallbackOnRemovedOrUnavailable() {
        val stored = KeyedSetup.StoredPairing(keyedPairing, "sha256:keyed-ca", isRelay = true)
        var intact = true
        var removed = false
        val keyed = KeyedJournal.forTest(confirmed = { stored })
        val pub = StaticPublisher(legacySnapshot())
        val s = stores(publisher = pub, keyedEnabled = true, keyedOverride = keyed)

        val admission = keyed.state.adopt(
            keyedPairing, "sha256:keyed-ca", fakeClient(), fakeBrowser(),
            { removed }, { false }, intact = { intact }, isRelay = true, onRemoved = keyed::noteCleared,
        ) as KeyedJournal.Admission

        // Live admission wins over legacy and respects allowed() gate.
        assertEquals(keyedPairing, s.authorizedPairing()?.pairing)
        assertTrue(s.authorizedPairing()!!.isRelay)
        assertNull(s.authorizedPairing(allowed = { false }))
        assertNotNull(s.openAuthorizedClient(keyedPairing))
        assertFailsWith<IOException> { s.openAuthorizedClient(legacyPairing) }
        assertFailsWith<IOException> { s.openAuthorizedClient(keyedPairing, allowed = { false }) }

        // Dead admission (intact = false) is not authorized, but offline identity/display falls back to stored.
        intact = false
        assertNull(s.authorizedPairing())
        assertEquals(keyedPairing, s.pairingIdentity(includeOfflineKeyed = true)?.pairing)
        assertEquals(keyedPairing, s.displayPairing(includeOfflineKeyed = true)?.pairing)
        assertNull(s.displayPairing(includeOfflineKeyed = false))

        // Removed fails closed across all three helpers without falling back to legacy.
        removed = true
        admission.close()
        assertTrue(keyed.observed.value is KeyedJournal.Removed)
        assertNull(s.authorizedPairing())
        assertNull(s.pairingIdentity(includeOfflineKeyed = true))
        assertNull(s.displayPairing(includeOfflineKeyed = true))
        assertFailsWith<IOException> { s.openAuthorizedClient(legacyPairing) }

        // After acknowledging Removed, Empty returns stored confirmed pairing until cleared/removed from disk.
        assertTrue(keyed.acknowledge(keyed.observed.value as KeyedJournal.Removed))
        assertEquals(keyedPairing, s.pairingIdentity(includeOfflineKeyed = true)?.pairing)
        assertEquals(keyedPairing, s.displayPairing(includeOfflineKeyed = true)?.pairing)

        // During Unavailable (adopt CAS window), live helpers refuse and offline identity retains stored without falling back to legacy.
        val unavailableEntered = CountDownLatch(1)
        val unavailableRelease = CountDownLatch(1)
        val racing = object : JournalBrowserUpstream {
            override val isPoisoned: Boolean
                get() {
                    unavailableEntered.countDown()
                    unavailableRelease.await(5, TimeUnit.SECONDS)
                    return true
                }
            override fun close() = Unit
            override fun request(method: String, path: String, headers: Map<String, String>, body: ByteArray?): BrowserHttpResponse = error("unused")
        }
        val worker = Thread {
            keyed.state.adopt(keyedPairing, "sha256:keyed-ca", fakeClient(), racing, { false }, { false })
        }.apply { start() }
        assertTrue(unavailableEntered.await(5, TimeUnit.SECONDS))
        assertSame(KeyedJournal.Unavailable, keyed.observed.value)
        assertNull(s.authorizedPairing())
        assertEquals(keyedPairing, s.pairingIdentity(includeOfflineKeyed = true)?.pairing)
        assertEquals(keyedPairing, s.displayPairing(includeOfflineKeyed = true)?.pairing)
        assertFailsWith<IOException> { s.openAuthorizedClient(legacyPairing) }
        unavailableRelease.countDown()
        worker.join(5_000)
    }

    private fun otherLegacySnapshot() =
        legacySnapshot().let { it.copy(home = it.home.copy(instanceId = "other-home", clientCertFingerprint = "sha256:other")) }

    @Test fun pushControlsApplyToAPhoneWithNoPairing() {
        val pub = StaticPublisher(PairingGraphSnapshot.Absent(0L))
        val s = stores(publisher = pub, keyedEnabled = true, keyedOverride = KeyedJournal.forTest())
        val guard = s.journalPushControls(pub.snap) { true }
        assertTrue(guard())
        // A later snapshot of the same unpaired phone is still unpaired.
        pub.snap = PairingGraphSnapshot.Absent(4L)
        assertTrue(guard())
    }

    @Test fun pushControlsWaitUntilNoKeyedPairingIsStoredOrUnderWay() {
        val absent = PairingGraphSnapshot.Absent(0L)
        var keyedEmpty = false
        val s = stores(keyedEnabled = true, keyedOverride = KeyedJournal.forTest())
        val guard = s.journalPushControls(absent) { keyedEmpty }
        assertFalse(guard())
        keyedEmpty = true
        assertTrue(guard())
        keyedEmpty = false
        assertFalse(guard())
    }

    @Test fun pushControlsAreWithheldWhileTheLegacyPairingIsUncertain() {
        val absent = PairingGraphSnapshot.Absent(0L)
        val uncertain = PairingGraphSnapshot.Uncertain(1L, PersistenceIssue.PERSISTENCE_FAILED)
        val s = stores(StaticPublisher(uncertain), keyedEnabled = true, keyedOverride = KeyedJournal.forTest())
        for (shown in listOf(absent, uncertain, legacySnapshot())) assertFalse(s.journalPushControls(shown) { true }())
    }

    @Test fun pushControlsFollowTheLegacyPairingWhateverTheKeyedSlotReads() {
        val pub = StaticPublisher(legacySnapshot())
        val s = stores(publisher = pub, keyedEnabled = true, keyedOverride = KeyedJournal.forTest())
        for (empty in listOf(true, false)) assertTrue(s.journalPushControls(pub.snap) { empty }())
    }

    @Test fun aDelayedPushActionStopsAfterTheOwnerChangesPairing() {
        val none = PairingGraphSnapshot.Absent(0L)
        val states = listOf(none, legacySnapshot(), otherLegacySnapshot())
        for (before in states) for (after in states - before) {
            val pub = StaticPublisher(before)
            val s = stores(publisher = pub, keyedEnabled = true, keyedOverride = KeyedJournal.forTest())
            // The screen's own snapshot moves with the publisher. The guard must not.
            var onScreen: PairingGraphSnapshot = pub.snap
            val guard = s.journalPushControls(onScreen) { true }
            assertTrue(guard())
            pub.snap = after
            onScreen = after
            assertFalse(guard())
            assertTrue(s.journalPushControls(onScreen) { true }())
        }
    }

    @Test fun pushControlsFollowConfirmedKeyedPairingAndStopOnChangeOrClear() {
        var removed = false
        var stored: KeyedSetup.StoredPairing? = KeyedSetup.StoredPairing(keyedPairing, "sha256:keyed-ca", isRelay = false)
        var loadCalls = 0
        val observedDuringClear = mutableListOf<KeyedJournal.Result>()
        lateinit var keyed: KeyedJournal
        keyed = KeyedJournal.forTest(
            confirmed = { loadCalls++; stored },
            onCleared = { observedDuringClear.add(keyed.observed.value) },
        )
        val absent = PairingGraphSnapshot.Absent(0L)
        val legacy = legacySnapshot()
        val pub = StaticPublisher(absent)
        val s = stores(publisher = pub, keyedEnabled = true, keyedOverride = keyed)

        fun assertLegacyAndUnshownWithheld() {
            val saved = pub.snap
            try {
                pub.snap = absent
                assertFalse(s.journalPushControls(absent, shownKeyed = null) { true }())
                assertFalse(s.journalPushControls(legacy, shownKeyed = null) { true }())
                pub.snap = legacy
                assertFalse(s.journalPushControls(legacy, shownKeyed = null) { true }())
            } finally {
                pub.snap = saved
            }
        }

        // Cold cache: allowBlocking=false returns null without calling confirmed(); allowBlocking=true warms it.
        assertNull(s.pushPairingGeneration(allowBlocking = false))
        assertEquals(0, loadCalls)
        assertEquals(keyedPairing, s.pushPairingGeneration(allowBlocking = true))
        assertEquals(1, loadCalls)

        // Offline confirmed keyed pairing allows push controls once cached; noteCleared flips it false on Empty.
        val offlineGuard = s.journalPushControls(absent, shownKeyed = keyedPairing) { false }
        assertTrue(offlineGuard())
        // While pairing-in-progress (shownKeyed=null, keyedEmpty=false), controls stay withheld.
        assertFalse(s.journalPushControls(absent, shownKeyed = null) { false }())

        // Live admission keeps the same pairing guard valid; legacy and unshown guards stay withheld.
        val admission = keyed.state.adopt(
            keyedPairing, "sha256:keyed-ca", fakeClient(), fakeBrowser(), { removed }, { false },
            onRemoved = keyed::noteCleared,
        ) as KeyedJournal.Admission
        val liveGuard = s.journalPushControls(absent, shownKeyed = keyedPairing) { false }
        assertTrue(liveGuard())
        assertTrue(offlineGuard())
        assertLegacyAndUnshownWithheld()
        assertEquals(keyedPairing, s.pushPairingGeneration(allowBlocking = false))

        // Different keyed pairing does not match a guard captured for keyedPairing.
        val otherKeyed = PairingGeneration("keyed-other", "sha256:keyed-other")
        assertFalse(s.journalPushControls(absent, shownKeyed = otherKeyed) { false }())

        // Revocation runs onCleared while observed is still Unavailable, then publishes Removed and clears guards.
        removed = true
        admission.close()
        assertTrue(keyed.observed.value is KeyedJournal.Removed)
        assertEquals(listOf<KeyedJournal.Result>(KeyedJournal.Unavailable), observedDuringClear)
        assertFalse(liveGuard())
        assertFalse(offlineGuard())
        assertLegacyAndUnshownWithheld()
        assertNull(s.pushPairingGeneration(allowBlocking = true))

        // Acknowledging Removed does not re-invoke onCleared (may run on the main thread).
        assertTrue(keyed.acknowledge(keyed.observed.value as KeyedJournal.Removed))
        assertEquals(1, observedDuringClear.size)

        // Re-warm cached confirmed pairing; Unavailable withholds controls while pushPairingGeneration still returns it.
        assertEquals(keyedPairing, s.pushPairingGeneration(allowBlocking = true))
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val racing = object : JournalBrowserUpstream by fakeBrowser() {
            override val isPoisoned: Boolean
                get() {
                    entered.countDown()
                    release.await(5, TimeUnit.SECONDS)
                    return true
                }
        }
        val worker = Thread {
            keyed.state.adopt(keyedPairing, "sha256:keyed-ca", fakeClient(), racing, { false }, { false })
        }.apply { start() }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertSame(KeyedJournal.Unavailable, keyed.observed.value)
            assertFalse(s.journalPushControls(absent, shownKeyed = keyedPairing) { false }())
            assertLegacyAndUnshownWithheld()
            assertEquals(keyedPairing, s.pushPairingGeneration(allowBlocking = false))
            assertEquals(keyedPairing, s.pushPairingGeneration(allowBlocking = true))
        } finally {
            release.countDown()
            worker.join(5_000)
        }

        // Back on Empty + absent: cached offline guard is true, then flips false immediately on noteCleared().
        assertSame(KeyedJournal.Empty, keyed.observed.value)
        val offlineAfterUnavailable = s.journalPushControls(absent, shownKeyed = keyedPairing) { false }
        assertTrue(offlineAfterUnavailable())
        stored = null
        keyed.noteCleared()
        assertFalse(offlineAfterUnavailable())
        assertNull(s.pushPairingGeneration(allowBlocking = false))
        assertEquals(2, observedDuringClear.size)

        // Legacy fallback applies once Committed with Empty keyed state and no confirmed keyed pairing.
        pub.snap = legacy
        assertEquals(legacy.pairing, s.pushPairingGeneration(allowBlocking = true))
        assertTrue(s.journalPushControls(legacy, shownKeyed = null) { true }())
    }

    @Test fun pushControlsAreUnconditionalWithoutKeyedPairing() {
        val s = stores(publisher = StaticPublisher(legacySnapshot()), keyedEnabled = false)
        assertTrue(s.journalPushControls(PairingGraphSnapshot.Absent(0L)) { false }())
    }

    @Test fun defaultAcquireKeyedHonorsStopOnFastPath() {
        val keyed = KeyedJournal.forTest()
        val admission = keyed.state.adopt(
            keyedPairing, "sha256:keyed-ca", fakeClient(), fakeBrowser(), { false }, { false },
        ) as KeyedJournal.Admission
        val s = stores(keyedEnabled = true, keyedOverride = keyed)
        assertSame(admission, s.acquireKeyed(stop = { false }))
        assertSame(KeyedJournal.Unavailable, s.acquireKeyed(stop = { true }))
        assertSame(KeyedJournal.Unavailable, s.defaultAcquireKeyed()!!.invoke { true })
        admission.close()
    }

    @Test fun observeAuthorizedPairingWarmsCacheFiresOnClearedAndCancels() {
        var stored: KeyedSetup.StoredPairing? = KeyedSetup.StoredPairing(keyedPairing, "sha256:keyed-ca", isRelay = false)
        val keyed = KeyedJournal.forTest(confirmed = { stored })
        val s = stores(keyedEnabled = true, keyedOverride = keyed)
        val firstSeen = CountDownLatch(1)
        val secondSeen = CountDownLatch(1)
        val calls = AtomicInteger(0)
        val observedWarm = java.util.concurrent.atomic.AtomicReference<PairingGeneration?>(null)
        val handle = s.observeAuthorizedPairing {
            val n = calls.incrementAndGet()
            if (n == 1) {
                observedWarm.set(s.pairingIdentity(includeOfflineKeyed = true, allowBlocking = false)?.pairing)
                firstSeen.countDown()
            } else if (stored == null) {
                secondSeen.countDown()
            }
        }
        assertTrue(firstSeen.await(5, TimeUnit.SECONDS))
        assertEquals(keyedPairing, observedWarm.get())

        stored = null
        keyed.noteCleared()
        assertTrue(secondSeen.await(5, TimeUnit.SECONDS))
        handle.cancel()
        val afterCancel = calls.get()
        keyed.noteCleared()
        Thread.sleep(100)
        assertEquals(afterCancel, calls.get())
    }

    @Test fun confirmedJournalIdFollowsSyncWorkerPrecedenceAndConfirmationRules() {
        val storedKeyed = KeyedSetup.StoredPairing(keyedPairing, "sha256:keyed-ca", isRelay = false)
        val keyed = KeyedJournal.forTest(confirmed = { storedKeyed })

        // 1. Legacy Committed + PAIRED + mark-confirmed -> legacy instance id (wins over keyed).
        val legacyConfirmed = stores(
            publisher = StaticPublisher(legacySnapshot(state = IdentityState.PAIRED)),
            confirmed = true,
            keyedEnabled = true,
            keyedOverride = keyed,
        )
        assertEquals(legacyPairing.instanceId, legacyConfirmed.confirmedJournalId())

        // 2. Legacy Committed + unconfirmed -> null (does not fall through to keyed).
        val legacyUnconfirmed = stores(
            publisher = StaticPublisher(legacySnapshot(state = IdentityState.PAIRED)),
            confirmed = false,
            keyedEnabled = true,
            keyedOverride = keyed,
        )
        assertNull(legacyUnconfirmed.confirmedJournalId())

        // 3. Legacy Committed + REVOKED -> null (does not stamp revoked pairing).
        val legacyRevoked = stores(
            publisher = StaticPublisher(legacySnapshot(state = IdentityState.REVOKED)),
            confirmed = true,
            keyedEnabled = true,
            keyedOverride = keyed,
        )
        assertNull(legacyRevoked.confirmedJournalId())

        // 4. Legacy Uncertain -> null (never falls through to keyed).
        val uncertain = stores(
            publisher = StaticPublisher(
                PairingGraphSnapshot.Uncertain(1L, PersistenceIssue.DURABILITY_UNCERTAIN),
            ),
            confirmed = true,
            keyedEnabled = true,
            keyedOverride = keyed,
        )
        assertNull(uncertain.confirmedJournalId())

        // 5. Legacy Absent + confirmed keyed (offline or live) -> keyed instance id.
        val absentKeyed = stores(
            publisher = StaticPublisher(PairingGraphSnapshot.Absent(0L)),
            confirmed = false,
            keyedEnabled = true,
            keyedOverride = keyed,
        )
        assertEquals(keyedPairing.instanceId, absentKeyed.confirmedJournalId())

        // 6. Legacy Absent + KeyedJournal.Removed -> null (never stamps revoked keyed pairing).
        var removed = false
        val admission = keyed.state.adopt(
            keyedPairing, "sha256:keyed-ca", fakeClient(), fakeBrowser(),
            { removed }, { false }, intact = { true }, isRelay = false, onRemoved = keyed::noteCleared,
        ) as KeyedJournal.Admission
        assertEquals(keyedPairing.instanceId, absentKeyed.confirmedJournalId())
        removed = true
        admission.close()
        assertTrue(keyed.observed.value is KeyedJournal.Removed)
        assertNull(absentKeyed.confirmedJournalId())
    }
}
