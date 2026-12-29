// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.app.NotificationManager
import android.content.Context
import android.os.Build
import app.solstone.core.diagnostics.DiagEvent
import app.solstone.core.identity.GraphRevisions
import app.solstone.core.identity.PairingGeneration
import app.solstone.core.identity.PairingGraphSnapshot
import app.solstone.core.identity.PairingLease
import app.solstone.core.identity.PairingPublisher
import app.solstone.core.pl.PlHttpClient
import app.solstone.core.pl.isPairingTrustRefusal
import app.solstone.core.pl.openPairingClient
import app.solstone.core.push.NOTICE_NOTIFICATION_ID
import app.solstone.core.push.NOTICE_PARK_MS
import app.solstone.core.push.NoticeBanner
import app.solstone.core.push.NoticeFetch
import app.solstone.core.push.NoticeLane
import app.solstone.core.push.NoticePageSample
import app.solstone.core.push.NoticePoster
import app.solstone.core.push.NoticeSignals
import app.solstone.core.push.NoticeStore
import app.solstone.core.push.NoticeTransport
import app.solstone.core.push.noticeAwait
import app.solstone.core.push.noticeScope
import app.solstone.platform.pl.transport.conscrypt.openAuthenticatedLeaseClient
import app.solstone.platform.work.authorizedPairing
import app.solstone.platform.work.observeAuthorizedPairing
import app.solstone.platform.work.openAuthorizedClient
import app.solstone.platform.work.pushPairingGeneration
import app.solstone.platform.work.syncStores
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException

internal object NoticeLiveBridge {
    @Volatile
    var onSealed: ((String, String, String) -> Boolean)? = null

    @Volatile
    var onResume: (() -> Unit)? = null

    @Volatile
    var onForeground: ((Boolean) -> Unit)? = null

    @Volatile
    internal var foreground: Boolean = false

    fun setForeground(inForeground: Boolean) {
        foreground = inForeground
        onForeground?.invoke(inForeground)
    }
}

private val noticeLiveLock = Any()
private var noticeLiveStarted = false

private val noticeCloseExecutor: Executor by lazy {
    Executors.newSingleThreadExecutor { task ->
        Thread(task, "solstone-notice-close").apply { isDaemon = true }
    }
}

internal fun startNoticeLive(context: Context) {
    synchronized(noticeLiveLock) {
        if (noticeLiveStarted) return
        val app = context.applicationContext
        val poster = JournalPushPoster(app) { currentNoticeScope(app) }
        val noticePoster = object : NoticePoster {
            override fun post(tag: String, title: String, body: String, openPath: String?, mark: String): Boolean =
                poster.postTagged(tag, title, body, openPath, mark)

            override fun cancel(tag: String) {
                poster.cancelTagged(tag)
            }
        }
        val stores = syncStores(app)
        val legacyTransport = PairingNoticeTransport(
            publisher = stores.publisher,
            eligiblePairing = { eligibleNoticePairing(syncStores(app)) },
            openLeaseClient = ::openAuthenticatedLeaseClient,
            closeExecutor = noticeCloseExecutor,
        )
        val transport = KeyedOrLegacyNoticeTransport(app = app, legacy = legacyTransport)
        val lane = NoticeLane(
            scope = { currentNoticeScope(app) },
            transport = transport,
            poster = noticePoster,
            store = NoticeStore(File(app.filesDir, "notice-live.json")) { failure ->
                PhoneDiagLog.emit(DiagEvent.CaughtException(site = "notice-save", type = failure.javaClass.simpleName))
            },
            permission = { noticeChannelAllowsNow(app) },
            preference = { syncStores(app).pushRegistration?.ownerOn == true },
            visibleRaw = { NoticePageSample.read() },
            activeBanners = { activeNoticeBanners(app) },
            requestVisibleRefresh = { NoticePageSample.requestRefresh() },
        )
        val pace = Object()
        val kicked = AtomicBoolean(false)
        fun kick() {
            synchronized(pace) {
                kicked.set(true)
                pace.notifyAll()
            }
        }
        NoticeLiveBridge.onSealed = { title, body, open -> lane.onSealed(title, body, open) }
        NoticeLiveBridge.onResume = {
            // Never perform disk/JNI consent withdrawal on the UI thread; the background worker handles it on wake.
            if (!noticeConsent(app)) {
                transport.cancel()
            } else {
                lane.resume()
            }
            kick()
        }
        NoticeLiveBridge.onForeground = { inForeground ->
            NoticeLiveBridge.foreground = inForeground
            if (!inForeground) {
                // Close any open socket off the main thread without cancelling active OS banners.
                transport.cancel()
            } else {
                lane.resume()
            }
            kick()
        }
        NoticeSignals.listen {
            if (!noticeConsent(app)) lane.withdrawConsent()
            kick()
        }
        val seen = AtomicReference<String?>(
            if (stores.keyedEnabled && stores.publisher.currentSnapshot() is PairingGraphSnapshot.Absent) {
                null
            } else {
                currentNoticeScope(app, allowBlocking = false)
            },
        )
        val subscription = stores.observeAuthorizedPairing {
            handleNoticeScopeChange(
                seen = seen,
                nowScope = currentNoticeScope(app, allowBlocking = false),
                onChanged = lane::pairingChanged,
                onKick = ::kick,
            )
        }
        Thread({
            while (true) {
                val delay = try {
                    stepNoticeLiveCycle(
                        activeScope = currentNoticeScope(app),
                        consent = noticeConsent(app),
                        foreground = NoticeLiveBridge.foreground,
                        onUnpaired = lane::pairingChanged,
                        onNoConsent = lane::withdrawConsent,
                        onBackground = transport::cancel,
                        onActiveStep = lane::step,
                    )
                } catch (_: Throwable) {
                    lane.backoffDelayMs()
                }
                noticeAwait(pace, kicked, delay)
            }
        }, "solstone-notice-live").apply { isDaemon = true }.start()
        // The subscription lives as long as this process.
        subscription.hashCode()
        noticeLiveStarted = true
    }
}

internal fun stepNoticeLiveCycle(
    activeScope: String,
    consent: Boolean,
    foreground: Boolean,
    onUnpaired: () -> Unit,
    onNoConsent: () -> Unit,
    onBackground: () -> Unit,
    onActiveStep: () -> Long?,
): Long? = when {
    activeScope.isEmpty() -> { onUnpaired(); NOTICE_PARK_MS }
    !consent -> { onNoConsent(); NOTICE_PARK_MS }
    !foreground -> { onBackground(); NOTICE_PARK_MS }
    else -> onActiveStep()
}

internal fun handleNoticeScopeChange(
    seen: AtomicReference<String?>,
    nowScope: String,
    onChanged: () -> Unit,
    onKick: () -> Unit,
) {
    val prev = seen.getAndSet(nowScope)
    if (prev != null && prev != nowScope) {
        onChanged()
    }
    onKick()
}

internal fun noticeMaxResponseBytes(path: String): Int =
    if (path == NOTICE_LIST_PATH || path == NOTICE_READY_PATH) {
        NOTICE_PROBE_MAX_BYTES
    } else {
        NOTICE_FEED_MAX_BYTES
    }

internal class KeyedOrLegacyNoticeTransport(
    private val activeKeyed: () -> PairingGeneration?,
    private val isKeyedOnly: () -> Boolean,
    private val openClient: (PairingGeneration, () -> Boolean) -> PlHttpClient,
    private val legacy: NoticeTransport,
) : NoticeTransport {
    constructor(app: Context, legacy: NoticeTransport) : this(
        activeKeyed = {
            syncStores(app).authorizedPairing { !AgeSignalGate.closed() }?.takeIf { it.keyed }?.pairing
        },
        isKeyedOnly = {
            val stores = syncStores(app)
            stores.keyedEnabled && stores.publisher.currentSnapshot() !is PairingGraphSnapshot.Committed
        },
        openClient = { pairing, cancelled ->
            syncStores(app).openAuthorizedClient(
                expected = pairing,
                cancelled = { cancelled() || AgeSignalGate.closed() },
                allowed = { !AgeSignalGate.closed() },
            )
        },
        legacy = legacy,
    )

    private val cancelEpoch = AtomicLong(0L)

    override fun get(path: String): NoticeFetch {
        val myEpoch = cancelEpoch.get()
        val pairing = activeKeyed()
        if (pairing != null) {
            val client = try {
                openClient(pairing) { cancelEpoch.get() != myEpoch }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return NoticeFetch(null, null)
            }
            return try {
                val fetch = requestNoticeDocument(client, path, noticeMaxResponseBytes(path))
                if (cancelEpoch.get() != myEpoch) NoticeFetch(null, null) else fetch
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                NoticeFetch(null, null)
            } finally {
                try {
                    (client as? Closeable)?.close()
                } catch (_: Throwable) {
                }
            }
        }
        if (isKeyedOnly()) return NoticeFetch(null, null)
        return legacy.get(path)
    }

    override fun cancel() {
        cancelEpoch.incrementAndGet()
        legacy.cancel()
    }
}

private fun currentNoticeScope(context: Context, allowBlocking: Boolean = true): String {
    val generation = syncStores(context).pushPairingGeneration(allowBlocking)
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

internal fun activeNoticeBanners(context: Context): List<NoticeBanner>? {
    val manager = context.getSystemService(NotificationManager::class.java) ?: return null
    return try {
        manager.activeNotifications
            .filter { it.id == NOTICE_NOTIFICATION_ID }
            .mapNotNull { posted ->
                val tag = posted.tag ?: return@mapNotNull null
                NoticeBanner(tag, posted.notification.extras?.getString(JournalPushPoster.EXTRA_NOTICE_MARK))
            }
    } catch (_: Throwable) {
        null
    }
}

internal class PairingNoticeTransport<T>(
    private val publisher: PairingPublisher,
    private val eligiblePairing: () -> PairingGeneration?,
    private val openLeaseClient: (PairingLease) -> T,
    private val closeExecutor: Executor = noticeCloseExecutor,
) : NoticeTransport where T : PlHttpClient, T : Closeable {

    private class PooledClient<T>(
        val client: T,
        val pairing: PairingGeneration,
        val revisions: GraphRevisions,
    ) where T : PlHttpClient, T : Closeable

    private val lock = Any()
    private val cancelEpoch = AtomicLong(0L)
    private var session: PooledClient<T>? = null

    override fun get(path: String): NoticeFetch {
        val myEpoch = cancelEpoch.get()
        val pairing = eligiblePairing()
        if (pairing == null) {
            evictSession()
            return NoticeFetch(null, null)
        }
        val snapshot = publisher.currentSnapshot() as? PairingGraphSnapshot.Committed
        if (snapshot == null || snapshot.pairing != pairing) {
            evictSession()
            return NoticeFetch(null, null)
        }
        val maxBytes = noticeMaxResponseBytes(path)

        val existing = takeMatchingOrEvict(pairing, snapshot.revisions)
        if (existing != null) {
            try {
                return requestNoticeDocument(existing.client, path, maxBytes)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                evictIfSame(existing)
                if (cancelEpoch.get() != myEpoch) return NoticeFetch(null, null)
                // Reused keep-alive/SPL socket failed: fall through to one fresh dial.
            }
        }

        if (cancelEpoch.get() != myEpoch) return NoticeFetch(null, null)
        val fresh = openFreshClient(pairing, myEpoch) ?: return NoticeFetch(null, null)
        return try {
            requestNoticeDocument(fresh.client, path, maxBytes)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            evictIfSame(fresh)
            NoticeFetch(null, null)
        }
    }

    override fun cancel() {
        cancelEpoch.incrementAndGet()
        evictSession()
    }

    private fun takeMatchingOrEvict(pairing: PairingGeneration, revisions: GraphRevisions): PooledClient<T>? {
        val stale: PooledClient<T>?
        val match: PooledClient<T>?
        synchronized(lock) {
            val current = session
            if (current != null && current.pairing == pairing && current.revisions == revisions) {
                match = current
                stale = null
            } else {
                match = null
                stale = current
                session = null
            }
        }
        if (stale != null) closeAsync(stale.client)
        return match
    }

    private fun openFreshClient(pairing: PairingGeneration, myEpoch: Long): PooledClient<T>? {
        val client = try {
            openPairingClient(
                publisher = publisher,
                nextLegAfter = { err -> !isPairingTrustRefusal(err) && cancelEpoch.get() == myEpoch },
            ) { lease ->
                if (cancelEpoch.get() != myEpoch) throw IOException("cancelled")
                if (lease.snapshot.pairing != pairing) throw IOException("pairing changed")
                openLeaseClient(lease)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return null
        }

        val after = publisher.currentSnapshot() as? PairingGraphSnapshot.Committed
        if (cancelEpoch.get() != myEpoch || after == null || after.pairing != pairing || eligiblePairing() != pairing) {
            closeAsync(client)
            return null
        }

        val pooled = PooledClient(client, pairing, after.revisions)
        val replaced: PooledClient<T>?
        synchronized(lock) {
            if (cancelEpoch.get() != myEpoch) {
                replaced = pooled
            } else {
                replaced = session
                session = pooled
            }
        }
        if (replaced != null) closeAsync(replaced.client)
        return if (replaced === pooled) null else pooled
    }

    private fun evictSession() {
        val toClose = synchronized(lock) {
            val current = session
            session = null
            current
        }
        if (toClose != null) closeAsync(toClose.client)
    }

    private fun evictIfSame(target: PooledClient<T>) {
        val removed = synchronized(lock) {
            if (session === target) {
                session = null
                true
            } else {
                false
            }
        }
        if (removed) closeAsync(target.client)
    }

    private fun closeAsync(client: Closeable) {
        closeExecutor.execute { runCatching { client.close() } }
    }
}
