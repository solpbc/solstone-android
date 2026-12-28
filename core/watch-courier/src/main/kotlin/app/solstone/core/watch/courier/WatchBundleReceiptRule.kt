// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.watch.courier

data class StagedWatchBundle(
    val bundleId: String,
    val sha256: String,
    val sealGeneration: Long,
)

object WatchBundleReceiptRule {
    fun mayDelete(
        bundle: StagedWatchBundle,
        receipt: WatchBundleReceipt?,
    ): Boolean {
        if (receipt == null) return false
        if (receipt.bundleId != bundle.bundleId) return false
        if (!receipt.sha256.equals(bundle.sha256, ignoreCase = true)) return false
        if (receipt.protocolVersion != WatchCourierProtocol.PROTOCOL_VERSION) return false
        if (receipt.sealGeneration != bundle.sealGeneration) return false
        return true
    }
}
