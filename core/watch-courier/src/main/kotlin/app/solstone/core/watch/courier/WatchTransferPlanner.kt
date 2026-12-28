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
        batchCap: Int = WatchCourierProtocol.DEFAULT_BUNDLE_BATCH_CAP,
        nearbyNodeIds: Set<String> = emptySet(),
    ): WatchTransferPlan {
        if (stagedBundles.isEmpty()) {
            return WatchTransferPlan(null, emptyList(), reschedule = false, reason = TransferPlanReason.NO_WORK)
        }

        // Peer set is the union of reachable capability nodes and connected nodes
        val activePeers = reachableCapabilityNodes union connectedNodes
        val destination = peer(
            connected = activePeers.map { DiscoveredCourierPeer(it, isNearby = it in nearbyNodeIds) },
            capable = activePeers,
        ) ?: return WatchTransferPlan(null, emptyList(), reschedule = false, reason = TransferPlanReason.UNREACHABLE)

        val takeCount = minOf(stagedBundles.size, batchCap)
        val selected = stagedBundles.take(takeCount)
        val remaining = stagedBundles.size > takeCount

        return WatchTransferPlan(
            destinationNodeId = destination,
            bundlesToSend = selected,
            reschedule = remaining,
            reason = TransferPlanReason.READY,
        )
    }
}
