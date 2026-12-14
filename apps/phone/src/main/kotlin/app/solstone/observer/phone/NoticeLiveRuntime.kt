// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.app.NotificationManager
import android.content.Context
import android.os.Build
import app.solstone.core.identity.JournalConfirmationPolicy
import app.solstone.core.identity.PairingGraphSnapshot
import app.solstone.core.identity.confirmedFor
import app.solstone.core.model.IdentityState
import app.solstone.core.pl.openPairingClient
import app.solstone.core.push.NoticeFact
import app.solstone.core.push.NoticeFetch
import app.solstone.core.push.NoticeLane
import app.solstone.core.push.NoticePageSample
import app.solstone.core.push.NoticePoster
import app.solstone.core.push.NoticeSignals
import app.solstone.core.push.NoticeStore
import app.solstone.core.push.NoticeTransport
import app.solstone.core.push.noticeAwait
import app.solstone.core.push.noticeScope
import app.solstone.core.rust.PhoneRust
import app.solstone.platform.pl.transport.conscrypt.openAuthenticatedLeaseClient
import app.solstone.platform.work.syncStores
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException

internal object NoticeLiveBridge {
    @Volatile
    var onSealed: ((String, String, String) -> Boolean)? = null

    @Volatile
    var onResume: (() -> Unit)? = null
}

private val noticeLiveStarted = AtomicBoolean(false)

internal fun startNoticeLive(context: Context) {
    if (!noticeLiveStarted.compareAndSet(false, true)) return
    val app = context.applicationContext
    val poster = JournalPushPoster(app) { currentNoticeScope(app) }
    val noticePoster = object : NoticePoster {
        override fun post(tag: String, title: String, body: String, openPath: String?): Boolean =
            poster.postTagged(tag, title, body, openPath)

        override fun cancel(tag: String) {
            poster.cancelTagged(tag)
        }
    }
    val lane = NoticeLane(
        scope = { currentNoticeScope(app) },
        decide = { fact -> phoneNoticeDecide(fact) },
        transport = PairingNoticeTransport(app),
        poster = noticePoster,
        store = NoticeStore(File(app.filesDir, "notice-live.json")),
        permission = { noticeChannelAllowsNow(app) },
        preference = { syncStores(app).pushRegistration?.ownerOn == true },
        visibleRaw = { NoticePageSample.read() },
    )
    NoticeLiveBridge.onSealed = { title, body, open -> lane.onSealed(title, body, open) }
    val pace = Object()
    val kicked = AtomicBoolean(false)
    fun kick() {
        synchronized(pace) {
            kicked.set(true)
            pace.notifyAll()
        }
    }
    NoticeLiveBridge.onResume = {
        lane.resume()
        kick()
    }
    NoticeSignals.listen {
        if (!noticeConsent(app)) lane.withdrawConsent()
        kick()
    }
    var seen = currentNoticeScope(app)
    val subscription = syncStores(app).publisher.subscribe {
        val nowScope = currentNoticeScope(app)
        if (nowScope != seen) {
            seen = nowScope
            lane.pairingChanged()
            kick()
        }
    }
    Thread({
        while (true) {
            val delay = try {
                lane.step()
            } catch (_: Throwable) {
                2_000L
            }
            noticeAwait(pace, kicked, delay)
        }
    }, "solstone-notice-live").apply { isDaemon = true }.start()
    // The subscription lives as long as this process.
    subscription.hashCode()
}

private fun currentNoticeScope(context: Context): String {
    val generation = syncStores(context).identityMutator.currentPairingGeneration()
    return noticeScope(generation?.instanceId, generation?.clientCertFingerprint)
}

private fun noticeConsent(context: Context): Boolean =
    syncStores(context).pushRegistration?.ownerOn == true && noticeChannelAllowsNow(context)

private fun noticeChannelAllowsNow(context: Context): Boolean {
    val manager = context.getSystemService(NotificationManager::class.java) ?: return false
    val enabled = if (Build.VERSION.SDK_INT >= 24) manager.areNotificationsEnabled() else true
    val importance = if (Build.VERSION.SDK_INT >= 26) {
        manager.getNotificationChannel(JournalPushPoster.CHANNEL_ID)?.importance
    } else {
        null
    }
    return noticeChannelAllowsPost(enabled, importance)
}

private fun phoneNoticeDecide(fact: NoticeFact): Int = PhoneRust.decideNotice(
    fact.scopeChanged,
    fact.sameScope,
    fact.revision,
    fact.arrival,
    fact.disposition,
    fact.alert,
    fact.read,
    fact.explicitUnread,
    fact.settled,
    fact.outstanding,
    fact.permission,
    fact.preference,
    fact.foreground,
)

private class PairingNoticeTransport(private val context: Context) : NoticeTransport {
    private val lock = Any()
    private var current: Closeable? = null

    override fun get(path: String): NoticeFetch {
        val stores = syncStores(context)
        val snapshot = stores.publisher.currentSnapshot() as? PairingGraphSnapshot.Committed
            ?: return NoticeFetch(null, null)
        val pairing = snapshot.pairing
        val confirmed = confirmedFor(
            JournalConfirmationPolicy.consults,
            stores.journalConfirmationStore,
            pairing.clientCertFingerprint,
        )
        if (snapshot.home.state != IdentityState.PAIRED ||
            !confirmed ||
            stores.pairingRefusalStore?.refusedFor(pairing) == true ||
            stores.handshakeGuard?.stopped(pairing) == true
        ) {
            return NoticeFetch(null, null)
        }
        return try {
            val client = openPairingClient(
                publisher = stores.publisher,
                nextLegAfter = { true },
            ) { lease ->
                if (lease.snapshot.pairing != pairing) throw IOException("pairing changed")
                openAuthenticatedLeaseClient(lease)
            }
            synchronized(lock) { current = client }
            try {
                val (status, body) = fetchNoticeDocument(client, path)
                NoticeFetch(status, body)
            } finally {
                synchronized(lock) { if (current === client) current = null }
                client.close()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            NoticeFetch(null, null)
        }
    }

    override fun cancel() {
        val open = synchronized(lock) { current }
        runCatching { open?.close() }
    }
}
