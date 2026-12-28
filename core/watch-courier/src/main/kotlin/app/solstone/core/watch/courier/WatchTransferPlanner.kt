// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.watch.courier

data class DiscoveredCourierPeer(
    val nodeId: String,
    val isNearby: Boolean = true,
)

data class WatchTransferPlan(
    val destinationNodeId: String?,
    val bundlesToSend: List<StagedWatchBundle>,
    val reschedule: Boolean,
    val reason: TransferPlanReason,
)

enum class TransferPlanReason {
    READY,
    UNREACHABLE,
    NO_WORK,
}

object WatchTransferPlanner {
    /** The phone a run talks to: nearest first, then lowest id, among connected nodes that take watch recordings. */
    fun peer(connected: List<DiscoveredCourierPeer>, capable: Set<String>): String? =
        connected.filter { it.nodeId in capable }
            .sortedWith(compareByDescending<DiscoveredCourierPeer> { it.isNearby }.thenBy { it.nodeId })
            .firstOrNull()?.nodeId

    /**
     * The nodes that take watch recordings, read again briefly while no connected node is among them:
     * a phone that has just connected can take a moment to say so.
     */
    suspend fun capableNodes(
        connected: List<DiscoveredCourierPeer>,
        pause: suspend () -> Unit,
        read: suspend () -> Set<String>,
    ): Set<String> {
        var capable = read()
        repeat(CAPABILITY_REREADS) {
            if (connected.isEmpty() || peer(connected, capable) != null) return capable
            pause()
            capable = read()
        }
        return capable
    }

    const val CAPABILITY_REREADS = 2

    fun plan(
        stagedBundles: List<StagedWatchBundle>,
        reachableCapabilityNodes: Set<String>,
        connectedNodes: Set<String>,
        cachedNodeId: String? = null,
        batchCap: Int = WatchCourierProtocol.DEFAULT_BUNDLE_BATCH_CAP,
        nearbyNodeIds: Set<String> = emptySet(),
    ): WatchTransferPlan {
        val eligibleBundles = stagedBundles.filter { WatchBundleReceiptRule.shouldRetainForRedelivery(it, null) }
        if (eligibleBundles.isEmpty()) {
            return WatchTransferPlan(null, emptyList(), reschedule = false, reason = TransferPlanReason.NO_WORK)
        }

        // Peer set is the union of reachable capability nodes and connected nodes
        val activePeers = reachableCapabilityNodes union connectedNodes
        if (activePeers.isEmpty()) {
            return WatchTransferPlan(null, emptyList(), reschedule = false, reason = TransferPlanReason.UNREACHABLE)
        }

        // A cached node id absent from the peer set is not a destination; choose a reachable node
        val destination = if (activePeers.any { it in nearbyNodeIds }) {
            activePeers.filter { it in nearbyNodeIds }.sorted().first()
        } else if (cachedNodeId != null && cachedNodeId in activePeers) {
            cachedNodeId
        } else {
            activePeers.sorted().first()
        }

        val takeCount = minOf(eligibleBundles.size, batchCap)
        val selected = eligibleBundles.take(takeCount)
        val remaining = eligibleBundles.size > takeCount

        return WatchTransferPlan(
            destinationNodeId = destination,
            bundlesToSend = selected,
            reschedule = remaining,
            reason = TransferPlanReason.READY,
        )
    }
}
