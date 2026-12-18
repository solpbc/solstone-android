// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.app.ActivityManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import app.solstone.core.identity.PairingGraphSnapshot
import app.solstone.core.model.IdentityState
import app.solstone.core.observer.GlowCapture
import app.solstone.core.observer.GlowDelivery
import app.solstone.core.observer.GlowResult
import app.solstone.core.pl.PlHttpClient
import app.solstone.core.screenshots.PrivateScreens
import app.solstone.platform.work.SyncScheduler
import app.solstone.platform.work.KeyedJournal
import app.solstone.platform.work.authorizedPairing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import app.solstone.platform.work.syncStores
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.MutableStateFlow

internal fun guidedFor(pair: String?, acknowledged: String?): Boolean =
    !pair.isNullOrEmpty() && pair == acknowledged

internal fun shouldInvalidateKeyedGlowOnStart(
    readOk: Boolean,
    wasInitialized: Boolean,
    isEmpty: Boolean,
    peekedPairingPresent: Boolean,
    hadLegacyPairing: Boolean,
): Boolean = readOk && !wasInitialized && isEmpty && !peekedPairingPresent && !hadLegacyPairing

internal class PhoneGlow(private val app: PhoneApplication) {
    val root = app.noBackupFilesDir.resolve("glow")
    val screens = PrivateScreens(root.resolve("visibility"))
    val io = Executors.newSingleThreadExecutor()
    private val stores by lazy { syncStores(app) }
    val ready = MutableStateFlow(false)
    val supported = MutableStateFlow(false)
    val settled = MutableStateFlow(false)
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
        ready.value = deliveryReady()
        supported.value = deliverySupported()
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

    private fun authorized(): String? =
        stores.authorizedPairing { !AgeSignalGate.closed() }?.pairing?.clientCertFingerprint

    private val links = Any()
    private var hadLegacyPairing = false

    private fun reconcile(snapshot: PairingGraphSnapshot? = null, keyedInvalidated: Boolean = false): String? = synchronized(links) {
        // An unlink may have been followed by another confirmation before its
        // observer runs. Honor the invalidation, then use the latest authority.
        val isLegacyPaired = snapshot is PairingGraphSnapshot.Committed && snapshot.home.state == IdentityState.PAIRED
        if (isLegacyPaired) hadLegacyPairing = true
        val legacyLost = snapshot != null && !isLegacyPaired && (!app.keyedSyncEnabled || hadLegacyPairing)
        if (legacyLost) hadLegacyPairing = false
        if (legacyLost || keyedInvalidated) {
            preferences.edit().remove("guidedPeer").apply()
            peer.value = null
            delivery.pair(null)
        }
        authorized().also { next ->
            if (peer.value != next) peer.value = null
            delivery.pair(next)
            peer.value = next
        }
    }

    fun follow() {
        var previous: String? = null
        synchronized(links) {
            hadLegacyPairing = (stores.publisher.currentSnapshot() as? PairingGraphSnapshot.Committed)
                ?.home?.state == IdentityState.PAIRED
        }
        fun update(snapshot: PairingGraphSnapshot? = null, keyedInvalidated: Boolean = false) {
            val enqueue = synchronized(links) {
                val hadLegacyBefore = hadLegacyPairing
                val peer = runCatching { reconcile(snapshot, keyedInvalidated) }.getOrElse {
                    ready.value = false
                    main.post { revoke?.invoke() }
                    failed.value = true
                    null
                }
                val old = previous
                previous = peer
                peer != null && (peer != old || keyedInvalidated || (snapshot != null && snapshot !is PairingGraphSnapshot.Committed && (!app.keyedSyncEnabled || hadLegacyBefore)))
            }
            if (enqueue) SyncScheduler.enqueueFollowUp(app, phoneSpec.stream)
        }
        if (app.keyedSyncEnabled) {
            val keyed = stores.keyedJournal()
            var lastCleared = keyed.cleared.value
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                val readOk = try {
                    keyed.confirmedPairing()
                    true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    PhoneDiagLog.appendRaw("kind=glow action=confirmed_pairing_read_failed error=${e.javaClass.simpleName}")
                    false
                }
                var initialized = false
                try {
                    keyed.observed.combine(keyed.cleared) { state, cleared -> state to cleared }.collect { (state, cleared) ->
                        val wasInit = initialized
                        initialized = true
                        val invalidated = state is KeyedJournal.Removed || cleared != lastCleared ||
                            shouldInvalidateKeyedGlowOnStart(
                                readOk = readOk,
                                wasInitialized = wasInit,
                                isEmpty = state === KeyedJournal.Empty,
                                peekedPairingPresent = keyed.peekConfirmedPairing() != null,
                                hadLegacyPairing = synchronized(links) { hadLegacyPairing },
                            )
                        lastCleared = cleared
                        update(keyedInvalidated = invalidated)
                        settled.value = true
                    }
                } finally {
                    settled.value = true
                }
            }
        }
        stores.publisher.subscribe { update(it) }
        stores.journalConfirmationStore.addListener { update() }
        stores.pairingRefusalStore?.addListener { update() }
        update()
        if (!app.keyedSyncEnabled) settled.value = true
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
