// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.app.ActivityManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import app.solstone.core.identity.JournalConfirmationPolicy
import app.solstone.core.identity.PairingGraphSnapshot
import app.solstone.core.identity.confirmedFor
import app.solstone.core.model.IdentityState
import app.solstone.core.observer.GlowCapture
import app.solstone.core.observer.GlowDelivery
import app.solstone.core.observer.GlowResult
import app.solstone.core.pl.PlHttpClient
import app.solstone.core.screenshots.PrivateScreens
import app.solstone.platform.work.SyncScheduler
import app.solstone.platform.work.KeyedJournal
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import app.solstone.platform.work.syncStores
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.MutableStateFlow

internal fun guidedFor(pair: String?, acknowledged: String?): Boolean =
    !pair.isNullOrEmpty() && pair == acknowledged

internal class PhoneGlow(private val app: PhoneApplication) {
    val root = app.noBackupFilesDir.resolve("glow")
    val screens = PrivateScreens(root.resolve("visibility"))
    val io = Executors.newSingleThreadExecutor()
    private val stores by lazy { syncStores(app) }
    val ready = MutableStateFlow(false)
    val supported = MutableStateFlow(false)
    val preferences = app.getSharedPreferences("glow", 0)
    val peer = MutableStateFlow<String?>(null)

    fun guided(pair: String?): Boolean = guidedFor(pair, preferences.getString("guidedPeer", null))

    fun acknowledge(pair: String?): Boolean = synchronized(links) {
        if (pair == null || pair != peer.value || pair != authorized()) return false
        preferences.edit().putString("guidedPeer", pair).apply()
        true
    }
    val openFailed = MutableStateFlow(false)
    val failed = MutableStateFlow(false)
    private val main = Handler(Looper.getMainLooper())
    var revoke: (() -> Unit)? = null
    val delivery: GlowDelivery = GlowDelivery(root) {
        supported.value = deliverySupported()
        ready.value = deliveryReady()
        main.post { revoke?.invoke() }
    }

    private fun deliverySupported() = delivery.supported()
    private fun deliveryReady(): Boolean = delivery.available()

    fun recover() {
        PrivateScreens.current = screens
        val now = System.currentTimeMillis()
        val boot = now - SystemClock.elapsedRealtime()
        runCatching {
            screens.recover { pid, start ->
                val exit = if (Build.VERSION.SDK_INT >= 30) {
                    runCatching {
                        app.getSystemService(ActivityManager::class.java)
                            .getHistoricalProcessExitReasons(app.packageName, pid, 0)
                            .filter { it.processName == app.packageName && it.timestamp >= start }
                            .minOfOrNull { it.timestamp }
                    }.getOrNull()
                } else null
                minOf(now, exit ?: now, if (boot > start) boot else now)
            }
        }.onFailure { failed.value = true }
        io.execute {
            if (!GlowCapture.recover(root)) failed.value = true
            root.resolve("retired").listFiles()?.forEach { it.deleteRecursively() }
            if (!AgeSignalGate.closed()) reconnected()
        }
    }

    private fun authorized(): String? {
        if (app.keyedSyncEnabled) {
            when (val state = stores.keyedJournal().observed.value) {
                is KeyedJournal.Admission -> return state.pairing.clientCertFingerprint.takeUnless { AgeSignalGate.closed() }
                KeyedJournal.Empty -> Unit
                else -> return null
            }
        }
        val snapshot = stores.publisher.currentSnapshot() as? PairingGraphSnapshot.Committed ?: return null
        val pairing = snapshot.pairing
        return pairing.clientCertFingerprint.takeIf {
            snapshot.home.state == IdentityState.PAIRED &&
                confirmedFor(JournalConfirmationPolicy.consults, stores.journalConfirmationStore, it) &&
                stores.pairingRefusalStore?.refusedFor(pairing) != true
        }
    }

    private val links = Any()

    private fun reconcile(snapshot: PairingGraphSnapshot? = null): String? = synchronized(links) {
        // An unlink may have been followed by another confirmation before its
        // observer runs. Honor the invalidation, then use the latest authority.
        if (snapshot != null && (snapshot !is PairingGraphSnapshot.Committed ||
                snapshot.home.state != IdentityState.PAIRED)) {
            preferences.edit().remove("guidedPeer").apply()
            peer.value = null
            delivery.pair(null)
        }
        authorized().also {
            peer.value = it
            delivery.pair(it)
        }
    }

    fun follow() {
        var previous: String? = null
        fun update(snapshot: PairingGraphSnapshot? = null) {
            val enqueue = synchronized(links) {
                val peer = runCatching { reconcile(snapshot) }.getOrElse {
                    ready.value = false
                    main.post { revoke?.invoke() }
                    failed.value = true
                    null
                }
                val old = previous
                previous = peer
                peer != null && (peer != old || snapshot != null && snapshot !is PairingGraphSnapshot.Committed)
            }
            if (enqueue) SyncScheduler.enqueueFollowUp(app, phoneSpec.stream)
        }
        if (app.keyedSyncEnabled) {
            CoroutineScope(Dispatchers.IO).launch {
                stores.keyedJournal().observed.collect { update() }
            }
        }
        stores.publisher.subscribe { update(it) }
        stores.journalConfirmationStore.addListener { update() }
        stores.pairingRefusalStore?.addListener { update() }
        update()
    }

    fun reconnected() {
        if (delivery.pending() > 0 || (supported.value && !ready.value)) SyncScheduler.enqueueFollowUp(app, phoneSpec.stream)
    }

    fun deliver(client: PlHttpClient, fingerprint: String, current: () -> Boolean): GlowResult {
        if (reconcile() != fingerprint) return GlowResult.CHANGED
        val outcome = delivery.sync(client, fingerprint) { current() && authorized() == fingerprint }
        return outcome
    }
}
