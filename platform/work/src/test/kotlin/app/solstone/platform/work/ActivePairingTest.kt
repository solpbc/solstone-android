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

    @Test fun pushControlsAreWithheldForEveryLiveKeyedState() {
        var removed = false
        val keyed = KeyedJournal.forTest()
        val pub = StaticPublisher(PairingGraphSnapshot.Absent(0L))
        val s = stores(publisher = pub, keyedEnabled = true, keyedOverride = keyed)
        fun withheld() {
            for (shown in listOf(PairingGraphSnapshot.Absent(0L), legacySnapshot())) {
                pub.snap = shown
                assertFalse(s.journalPushControls(shown) { true }())
            }
        }
        val admission = keyed.state.adopt(
            keyedPairing, "sha256:keyed-ca", fakeClient(), fakeBrowser(), { removed }, { false },
        ) as KeyedJournal.Admission
        withheld()
        removed = true
        admission.close()
        assertTrue(keyed.observed.value is KeyedJournal.Removed)
        withheld()

        // The moment between an admission starting and settling.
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
        assertTrue(keyed.acknowledge(keyed.observed.value as KeyedJournal.Removed))
        val worker = Thread {
            keyed.state.adopt(keyedPairing, "sha256:keyed-ca", fakeClient(), racing, { false }, { false })
        }.apply { start() }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertSame(KeyedJournal.Unavailable, keyed.observed.value)
            withheld()
        } finally {
            release.countDown()
            worker.join(5_000)
        }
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
}
