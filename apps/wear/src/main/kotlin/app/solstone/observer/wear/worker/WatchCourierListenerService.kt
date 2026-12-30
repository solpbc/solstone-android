// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc
package app.solstone.observer.wear.worker

import app.solstone.core.watch.courier.WatchCourierHello
import com.google.android.gms.wearable.ChannelClient
import app.solstone.core.observer.WatchGlow
import app.solstone.core.watch.courier.WatchCourierProtocol
import app.solstone.observer.wear.GlowChoices
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.CapabilityInfo
import com.google.android.gms.wearable.WearableListenerService

/** Reconnects schedule delivery; incoming messages cannot start capture. */
class WatchCourierListenerService : WearableListenerService() {
    override fun onCapabilityChanged(capability: CapabilityInfo) {
        if (capability.name == WatchCourierProtocol.CAPABILITY_COURIER && capability.nodes.isNotEmpty()) {
            if (WatchTransferWorker.hasDeliverableWork(applicationContext)) {
                WatchTransferWorker.enqueue(applicationContext, urgent = true)
            } else {
                // Run synchronously while GMS holds this service binding so reconnect refreshes
                // complete without launching WorkManager or re-arming periodic recovery.
                WatchTransferWorker.checkInOnReconnect(applicationContext, capability.nodes)
            }
        }
    }
    override fun onChannelOpened(channel: ChannelClient.Channel) {
        if (channel.path == WatchGlow.WORDS) runCatching { GlowCourier.receive(this, channel) }
        else super.onChannelOpened(channel)
    }

    override fun onMessageReceived(event: MessageEvent) {
        if (event.path == WatchGlow.CLEAR) {
            if (event.data.size == 16) GlowCourier.clear(this, event.sourceNodeId, event.data)
            return
        }
        if (event.path == WatchGlow.SCENE) {
            GlowChoices(this).scenePicked(event.data.decodeToString())
            return
        }
        if (event.path == WatchGlow.REFRESH) {
            WatchTransferWorker.checkIn(applicationContext)
            return
        }
        if (event.path != WatchCourierProtocol.MESSAGE_PATH_STATUS) return
        val reply = WatchCourierHello.decode(event.data, WatchCourierProtocol.KIND_STATUS) ?: return
        WatchPeerStatusStore(this).heard(reply.version)
    }
}
