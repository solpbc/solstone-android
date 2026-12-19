// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import app.solstone.core.push.PushEventSerial
import app.solstone.core.push.noticeScope
import app.solstone.core.push.PushMessageHandler
import app.solstone.core.push.parsePushCatalog
import app.solstone.platform.work.pushPairingGeneration
import app.solstone.platform.work.syncStores
import org.unifiedpush.android.connector.FailedReason
import org.unifiedpush.android.connector.INSTANCE_DEFAULT
import org.unifiedpush.android.connector.PushService
import org.unifiedpush.android.connector.data.PushEndpoint
import org.unifiedpush.android.connector.data.PushMessage

class PhonePushService : PushService() {

    private val serial: PushEventSerial? by lazy {
        val stores = syncStores(applicationContext)
        val coordinator = stores.pushRegistration ?: return@lazy null
        startNoticeLive(applicationContext)
        val presentFn: (String, String, Any?) -> Pair<String, String> = try {
            val irJson = applicationContext.assets.open("ir.json").bufferedReader().use { it.readText() }
            val catalog = parsePushCatalog(irJson)
            val renderer = PushPresentationRenderer(applicationContext, catalog)
            renderer::renderPresentation
        } catch (_: Throwable) {
            PhoneDiagLog.appendRaw("kind=push reason=presentation_unavailable")
            val fallbackPresent: (String, String, Any?) -> Pair<String, String> = { title, body, _ -> title to body }
            fallbackPresent
        }
        val handler = PushMessageHandler(
            pushKeys = stores.pushKeys,
            pairingNow = { stores.pushPairingGeneration(allowBlocking = true) },
            notifier = coordinator.guardNotifier(JournalPushPoster(applicationContext) {
                val generation = stores.pushPairingGeneration(allowBlocking = true)
                noticeScope(generation?.instanceId, generation?.clientCertFingerprint)
            }),
            log = { PhoneDiagLog.appendRaw(it) },
            present = presentFn,
            onSealedItem = { title, body, open ->
                NoticeLiveBridge.onSealed?.invoke(title, body, open) == true
            },
        )
        PushEventSerial(coordinator, handler)
    }

    override fun onNewEndpoint(endpoint: PushEndpoint, instance: String) {
        if (instance != INSTANCE_DEFAULT) return
        val coordinator = syncStores(applicationContext).pushRegistration ?: return
        if (!coordinator.enabled) return
        serial?.onNewEndpoint(
            url = endpoint.url,
            p256dh = endpoint.pubKeySet?.pubKey ?: "",
            auth = endpoint.pubKeySet?.auth ?: "",
        )
    }

    override fun onUnregistered(instance: String) {
        if (instance != INSTANCE_DEFAULT) return
        val coordinator = syncStores(applicationContext).pushRegistration ?: return
        if (!coordinator.ownerOn) return
        serial?.onUnregistered()
    }

    override fun onRegistrationFailed(reason: FailedReason, instance: String) {
        if (instance != INSTANCE_DEFAULT) return
        val coordinator = syncStores(applicationContext).pushRegistration ?: return
        if (!coordinator.ownerOn) return
        serial?.onRegistrationFailed(reason.name)
    }

    override fun onMessage(message: PushMessage, instance: String) {
        if (instance != INSTANCE_DEFAULT) return
        val coordinator = syncStores(applicationContext).pushRegistration ?: return
        if (!coordinator.enabled) return
        if (!coordinator.ownerOn) {
            // Off on this phone: nothing is shown, and the delivery app is let go.
            coordinator.releaseStray("message")
            return
        }
        serial?.onMessage(message.content, message.decrypted)
    }
}
