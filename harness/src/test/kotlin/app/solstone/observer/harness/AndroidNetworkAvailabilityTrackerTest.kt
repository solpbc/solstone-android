// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.harness

import kotlin.test.Test
import kotlin.test.assertEquals

class AndroidNetworkAvailabilityTrackerTest {
    @Test
    fun deduplicatesSameNetworkCapabilityChatterWhilePreservingValidationRecovery() {
        val tracker = NetworkAvailabilityTracker<String>()
        val token = Any()
        tracker.begin(token)

        // Initial LAN-only network (INTERNET=true, VALIDATED=false) fires usable once.
        assertEquals(
            NetworkTransition(fireLost = false, fireUsable = true),
            tracker.onCapabilities(token, "wifi", hasInternet = true, validated = false),
        )
        // Repeated unvalidated capability chatter is a no-op.
        repeat(5) {
            assertEquals(
                NetworkTransition(fireLost = false, fireUsable = false),
                tracker.onCapabilities(token, "wifi", hasInternet = true, validated = false),
            )
        }
        // Captive-portal login or WAN restore (VALIDATED false -> true) signals route recovery
        // (lost + usable) so OpportunisticSync resets its pending dedupe and import retry backoff.
        assertEquals(
            NetworkTransition(fireLost = true, fireUsable = true),
            tracker.onCapabilities(token, "wifi", hasInternet = true, validated = true),
        )
        // Subsequent RSSI / bandwidth updates on the same validated network are no-ops.
        repeat(10) {
            assertEquals(
                NetworkTransition(fireLost = false, fireUsable = false),
                tracker.onCapabilities(token, "wifi", hasInternet = true, validated = true),
            )
        }
    }

    @Test
    fun dualNetworkChatterDoesNotPingPongAndDroppingOneFailsOverCleanly() {
        val tracker = NetworkAvailabilityTracker<String>()
        val token = Any()
        tracker.begin(token)

        assertEquals(
            NetworkTransition(fireLost = false, fireUsable = true),
            tracker.onCapabilities(token, "wifi", hasInternet = true, validated = true),
        )
        // A second distinct usable network joining while wifi is up signals route recovery (lost + usable).
        assertEquals(
            NetworkTransition(fireLost = true, fireUsable = true),
            tracker.onCapabilities(token, "cell", hasInternet = true, validated = true),
        )

        // Alternating capability updates across both active networks must not ping-pong.
        repeat(10) {
            assertEquals(
                NetworkTransition(fireLost = false, fireUsable = false),
                tracker.onCapabilities(token, "wifi", hasInternet = true, validated = true),
            )
            assertEquals(
                NetworkTransition(fireLost = false, fireUsable = false),
                tracker.onCapabilities(token, "cell", hasInternet = true, validated = true),
            )
        }

        // Losing wifi while cell remains usable signals route switch (lost + usable) without stranding.
        assertEquals(
            NetworkTransition(fireLost = true, fireUsable = true),
            tracker.onLost(token, "wifi"),
        )
        // Losing an inactive network does not fire lost or clear cell.
        assertEquals(
            NetworkTransition(fireLost = false, fireUsable = false),
            tracker.onLost(token, "vpn-unused"),
        )
        assertEquals(
            NetworkTransition(fireLost = false, fireUsable = false),
            tracker.onCapabilities(token, "vpn-unused", hasInternet = false, validated = false),
        )

        // Losing the last usable network fires lost only, and regaining fires usable again.
        assertEquals(
            NetworkTransition(fireLost = true, fireUsable = false),
            tracker.onLost(token, "cell"),
        )
        assertEquals(
            NetworkTransition(fireLost = false, fireUsable = true),
            tracker.onCapabilities(token, "cell", hasInternet = true, validated = true),
        )
    }

    @Test
    fun losingInternetCapabilityAndPostStopCallbacksBehaveDeterministically() {
        val tracker = NetworkAvailabilityTracker<String>()
        val token = Any()
        tracker.begin(token)

        // Unusable event before any network is active is a no-op.
        assertEquals(
            NetworkTransition(fireLost = false, fireUsable = false),
            tracker.onCapabilities(token, "wifi", hasInternet = false, validated = false),
        )

        assertEquals(
            NetworkTransition(fireLost = false, fireUsable = true),
            tracker.onCapabilities(token, "wifi", hasInternet = true, validated = true),
        )
        // Losing NET_CAPABILITY_INTERNET fires lost; regaining fires usable.
        assertEquals(
            NetworkTransition(fireLost = true, fireUsable = false),
            tracker.onCapabilities(token, "wifi", hasInternet = false, validated = false),
        )
        assertEquals(
            NetworkTransition(fireLost = false, fireUsable = true),
            tracker.onCapabilities(token, "wifi", hasInternet = true, validated = true),
        )

        // After stop(), stale callbacks for the old token are ignored completely.
        tracker.end()
        assertEquals(
            NetworkTransition(fireLost = false, fireUsable = false),
            tracker.onCapabilities(token, "wifi", hasInternet = true, validated = true),
        )
        assertEquals(
            NetworkTransition(fireLost = false, fireUsable = false),
            tracker.onLost(token, "wifi"),
        )
    }

    @Test
    fun opportunisticSyncReEnqueuesNonzeroPendingOnHandoverAndCaptivePortalValidation() {
        val tracker = NetworkAvailabilityTracker<String>()
        val token = Any()
        var pending = 3
        var enqueues = 0
        var recoveries = 0
        lateinit var onUsable: () -> Unit
        lateinit var onLost: () -> Unit
        val availability = object : NetworkAvailability {
            override fun start(onUsableNetwork: () -> Unit) = start(onUsableNetwork, {})
            override fun start(onUsableNetwork: () -> Unit, onNetworkLost: () -> Unit) {
                onUsable = onUsableNetwork
                onLost = onNetworkLost
                tracker.begin(token)
            }
            override fun stop() { tracker.end() }
            override fun isUsableNow(): Boolean = true
        }
        val sync = OpportunisticSync(
            evidenceReader = object : EvidenceReader {
                override fun listEvidence(): List<HarnessEvidenceSegment> = emptyList()
                override fun pendingCount(): Int = pending
                override fun syncState(): HarnessSyncState = HarnessSyncState(pending, null, null)
            },
            syncEnqueue = object : SyncEnqueue {
                override fun enqueueNow() { enqueues++ }
                override fun enqueuePeriodic() = Unit
            },
            networkAvailability = availability,
            onNetworkRecovery = { recoveries++ },
        )
        fun deliver(t: NetworkTransition) {
            if (t.fireLost) onLost()
            if (t.fireUsable) onUsable()
        }

        sync.start()
        // Initial unvalidated Wi-Fi (captive portal): enqueues once.
        deliver(tracker.onCapabilities(token, "wifi", hasInternet = true, validated = false))
        assertEquals(1, enqueues)
        assertEquals(0, recoveries)

        // Repeated unvalidated capability chatter does not re-enqueue.
        repeat(5) { deliver(tracker.onCapabilities(token, "wifi", hasInternet = true, validated = false)) }
        assertEquals(1, enqueues)

        // Captive-portal login completes (VALIDATED false -> true) with same pending count: MUST re-enqueue + recover.
        deliver(tracker.onCapabilities(token, "wifi", hasInternet = true, validated = true))
        assertEquals(2, enqueues)
        assertEquals(1, recoveries)

        // Steady-state RSSI chatter on validated Wi-Fi does not re-enqueue.
        repeat(5) { deliver(tracker.onCapabilities(token, "wifi", hasInternet = true, validated = true)) }
        assertEquals(2, enqueues)
        assertEquals(1, recoveries)

        // Walking onto cellular / second usable network with same pending count: MUST re-enqueue + recover.
        deliver(tracker.onCapabilities(token, "cell", hasInternet = true, validated = true))
        assertEquals(3, enqueues)
        assertEquals(2, recoveries)

        // Alternating dual-network RSSI chatter does not re-enqueue.
        repeat(5) {
            deliver(tracker.onCapabilities(token, "wifi", hasInternet = true, validated = true))
            deliver(tracker.onCapabilities(token, "cell", hasInternet = true, validated = true))
        }
        assertEquals(3, enqueues)
        assertEquals(2, recoveries)
    }
}
