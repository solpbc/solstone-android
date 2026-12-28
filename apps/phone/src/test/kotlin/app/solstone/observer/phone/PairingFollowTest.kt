// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import app.solstone.core.identity.ClientCredential
import app.solstone.core.identity.GraphMutationResult
import app.solstone.core.identity.GraphRevisions
import app.solstone.core.identity.PairingGeneration
import app.solstone.core.identity.PairingGraphSnapshot
import app.solstone.core.identity.PairingLease
import app.solstone.core.identity.PairingProvenance
import app.solstone.core.identity.PairingPublisher
import app.solstone.core.identity.SubscriptionHandle
import app.solstone.core.model.DirectEndpoint
import app.solstone.core.model.IdentityState
import app.solstone.core.model.PairedHome
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals

class PairingFollowTest {
    @Test
    fun followPairingResetsImportsOnKeyedSwitchPreservesLegacySightingsAndHonorsStopGeneration() {
        val absentSnapshot = PairingGraphSnapshot.Absent(0L)
        var currentLegacy: PairingGraphSnapshot = absentSnapshot
        val legacyListeners = mutableListOf<(PairingGraphSnapshot) -> Unit>()
        var authorizedListener: (() -> Unit)? = null
        var authorizedCancelled = false
        var activeInstance: String? = null

        val publisher = object : PairingPublisher {
            override fun currentSnapshot(): PairingGraphSnapshot = currentLegacy
            override fun subscribe(observer: (PairingGraphSnapshot) -> Unit): SubscriptionHandle {
                legacyListeners += observer
                return SubscriptionHandle { legacyListeners -= observer }
            }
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
            ): GraphMutationResult = error("unused")
            override fun replaceDirectEndpoints(
                expected: PairingGraphSnapshot.Committed,
                endpoints: List<DirectEndpoint>,
            ): GraphMutationResult = error("unused")
            override fun updateRelayAccess(
                expectedPairing: PairingGeneration,
                relayOrigin: String,
                deviceToken: String,
                expiresAt: String?,
            ): GraphMutationResult = error("unused")
            override fun revokeRelayAccess(expectedPairing: PairingGeneration): GraphMutationResult = error("unused")
            override fun forget(): GraphMutationResult = error("unused")
            override fun associateDirectIfProven(
                expectedPairing: PairingGeneration,
                endpoint: DirectEndpoint,
                proof: () -> Boolean,
            ): Boolean = false
        }

        val sightingsSeen = mutableListOf<PairingGraphSnapshot>()
        val importResets = mutableListOf<String>()
        val queued = mutableListOf<Runnable>()
        val generation = AtomicLong(1L)
        val gen = generation.get()

        val handle = installPairingFollower(
            publisher = publisher,
            observeAuthorized = { onChange ->
                authorizedListener = onChange
                SubscriptionHandle { authorizedCancelled = true }
            },
            activeInstanceId = { activeInstance },
            onLegacySnapshot = { sightingsSeen += it },
            dispatch = { queued += it },
            isGenerationCurrent = { generation.get() == gen },
            resetImportsForInstance = { importResets += it },
        )

        // Initial unpaired dispatch short-circuits without touching import intake.
        assertEquals(listOf<PairingGraphSnapshot>(absentSnapshot), sightingsSeen)
        assertEquals(1, queued.size)
        queued.removeAt(0).run()
        assertEquals(emptyList(), importResets)

        // Keyed journal switch triggers import reset even when legacy snapshot stays Absent.
        activeInstance = "keyed-journal-1"
        authorizedListener!!.invoke()
        assertEquals(1, queued.size)
        queued.removeAt(0).run()
        assertEquals(listOf("keyed-journal-1"), importResets)

        // Switching to a second keyed journal resets for the new instance.
        activeInstance = "keyed-journal-2"
        authorizedListener!!.invoke()
        queued.removeAt(0).run()
        assertEquals(listOf("keyed-journal-1", "keyed-journal-2"), importResets)

        // Legacy snapshots still feed sightings.
        val legacyCommitted = PairingGraphSnapshot.Committed(
            sequenceNumber = 1L,
            revisions = GraphRevisions(1L, 0L, 0L),
            home = PairedHome(
                instanceId = "legacy-journal",
                homeLabel = "home",
                relayOrigin = null,
                caChainFingerprint = "sha256:ca",
                clientCertFingerprint = "sha256:client",
                observerHandle = "phone",
                deviceToken = null,
                expiresAt = null,
                state = IdentityState.PAIRED,
            ),
            hasDirectEndpoint = false,
            directAssociated = false,
            relayLiveEligible = false,
        )
        currentLegacy = legacyCommitted
        legacyListeners.toList().forEach { it(legacyCommitted) }
        assertEquals(2, sightingsSeen.size)
        assertEquals(legacyCommitted, sightingsSeen.last())

        // A task queued before stop is blocked once generation advances.
        activeInstance = "keyed-journal-3"
        authorizedListener!!.invoke()
        assertEquals(1, queued.size)
        generation.incrementAndGet()
        handle.cancel()
        queued.removeAt(0).run()
        assertEquals(listOf("keyed-journal-1", "keyed-journal-2"), importResets)
        assertEquals(true, authorizedCancelled)
        assertEquals(0, legacyListeners.size)
    }
}
