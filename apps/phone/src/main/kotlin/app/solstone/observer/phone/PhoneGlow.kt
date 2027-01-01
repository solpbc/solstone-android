// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import app.solstone.core.identity.PairingGraphSnapshot
import app.solstone.core.model.IdentityState
import app.solstone.core.observer.GlowCapture
import app.solstone.observer.phone.wear.wearUpdate
import app.solstone.core.observer.GlowDelivery
import app.solstone.core.observer.GlowResult
import app.solstone.core.observer.WatchGlow
import app.solstone.core.pl.PlHttpClient
import app.solstone.core.rust.GarminGlowInbox
import app.solstone.core.screenshots.PrivateScreens
import app.solstone.platform.work.SyncScheduler
import app.solstone.platform.work.KeyedJournal
import app.solstone.platform.work.authorizedPairing
import app.solstone.platform.work.displayPairing
import app.solstone.platform.work.pairingIdentity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import app.solstone.platform.work.syncStores
import app.solstone.observer.formfactor.phone.HeldFailedSegmentUi
import app.solstone.observer.phone.garmin.GarminGlowOffer
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow

internal fun guidedFor(pair: String?, acknowledged: String?): Boolean =
    !pair.isNullOrEmpty() && pair == acknowledged

// A missing summary may also mean the encrypted slot could not be read.
internal fun keyedGlowResolved(confirmed: Boolean, vacant: () -> Boolean) = confirmed || vacant()

internal fun shouldInvalidateKeyedGlowOnStart(
    readOk: Boolean,
    wasInitialized: Boolean,
    isEmpty: Boolean,
    peekedPairingPresent: Boolean,
    hadLegacyPairing: Boolean,
): Boolean = readOk && !wasInitialized && isEmpty && !peekedPairingPresent && !hadLegacyPairing

// A directory sync can fail after the last conflict has left the list.
internal fun glowDiscardFailure(failures: List<Throwable>): String? =
    failures.takeIf { it.isNotEmpty() }?.map { error ->
        val reason = (error as? java.nio.file.FileSystemException)?.reason ?: error.message
        listOfNotNull(error.javaClass.simpleName, reason).joinToString(": ")
    }?.distinct()?.joinToString("\n")

/**
 * Null says nothing to the watch, and it keeps what it has. An empty mark has it forget the owner's
 * words, so it is sent only when there is no journal at all.
 */
internal fun garminOffer(
    known: Boolean, key: String?, paired: () -> Boolean,
    glow: Boolean, voice: Boolean, scene: String, words: Pair<String, List<WatchGlow.Word>>?,
): GarminGlowOffer? {
    if (!known || key == null && paired()) return null
    if (key == null) return GarminGlowOffer(false, false, scene, "", "", emptyList())
    val mark = MessageDigest.getInstance("SHA-256").digest("garmin glow $key".toByteArray())
        .take(8).joinToString("") { "%02x".format(it) }
    return GarminGlowOffer(glow, voice, scene, mark, words?.first.orEmpty().take(16), words?.second.orEmpty())
}

private const val DAMAGED_GLOW = "damaged-glow/"

/** Pieces of a Garmin's glows that no journal could take, for technical details. */
internal fun damagedGlows(inbox: GarminGlowInbox): List<HeldFailedSegmentUi> = inbox.aside().map {
    HeldFailedSegmentUi(DAMAGED_GLOW + it.name, "glow", it.lastModified(), reasonCode = null, attemptCount = 0, removable = true)
}

/** Null when [id] isn't one of [damagedGlows]. */
internal fun discardDamagedGlow(inbox: GarminGlowInbox, id: String): Boolean? =
    if (id.startsWith(DAMAGED_GLOW)) inbox.discard(id.removePrefix(DAMAGED_GLOW)) else null

internal fun garminInbox(context: Context) = GarminGlowInbox(WatchGlow.root(context.noBackupFilesDir)) { at, error ->
    PhoneDiagLog.appendRaw("kind=glow action=garmin_${at}_failed error=${error.replace(' ', '_')}")
}

internal class PhoneGlow(private val app: PhoneApplication) {
    val root = app.noBackupFilesDir.resolve("glow")
    val garmin = garminInbox(app)
    val screens = PrivateScreens(root.resolve("visibility"))
    val io = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "solstone-glow-io").apply { isDaemon = true }
    }
    private val stores by lazy { syncStores(app) }
    val ready = MutableStateFlow(false)
    val supported = MutableStateFlow(false)
    val settled = MutableStateFlow(false)
    val preferences = app.getSharedPreferences(GLOW_PREFERENCES, Context.MODE_PRIVATE)
    val peer = MutableStateFlow<String?>(null)

    fun guided(pair: String?): Boolean = guidedFor(pair, preferences.getString("guidedPeer", null))

    fun acknowledge(pair: String?): Boolean = synchronized(links) {
        if (pair == null || pair != peer.value || pair != cacheIdentity()) return false
        preferences.edit().putString("guidedPeer", pair).apply()
        true
    }
    val openFailed = MutableStateFlow(false)
    val failed = MutableStateFlow(false)
    val conflicts = MutableStateFlow<Set<String>>(emptySet())
    private val main = Handler(Looper.getMainLooper())
    var revoke: (() -> Unit)? = null
    private val watches = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "solstone-glow-watches").apply { isDaemon = true }
    }
    private val watchNotifyQueued = AtomicBoolean(false)
    private val watchNotifyGate = WatchSnapshotNotifyGate(
        readSnapshot = { delivery.watchSnapshot() },
        notifyWatch = { wearUpdate(app) },
        onReadError = { error ->
            PhoneDiagLog.appendRaw("kind=glow action=watch_snapshot_read_failed error=${error.javaClass.simpleName}")
        },
    )

    /** A new scene pick. The watch asks for what changed. */
    fun sceneChanged() {
        if (supported.value) watches.execute { wearUpdate(app) }
    }

    private fun notifyWatches() {
        if (watchNotifyQueued.compareAndSet(false, true)) {
            watches.execute {
                watchNotifyQueued.set(false)
                watchNotifyGate.check()
            }
        }
    }

    val delivery: GlowDelivery = GlowDelivery(root, leave = { garmin.leave(System.currentTimeMillis()) }) {
        ready.value = deliveryReady()
        conflicts.value = deliveryConflicts()
        val before = supported.value
        supported.value = deliverySupported()
        if (supported.value || before) notifyWatches()
        main.post { revoke?.invoke() }
    }

    private fun deliveryConflicts(): Set<String> = delivery.conflicts()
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
            // A glow the app was stopped with, halfway to the ones waiting.
            garmin.leave(System.currentTimeMillis())
            if (!AgeSignalGate.closed()) reconnected()
        }
    }

    fun discardConflicts(confirmed: Set<String>, completed: (String?) -> Unit) {
        io.execute {
            val failures = delivery.discardConflicts(confirmed)
            failures.forEach {
                PhoneDiagLog.appendRaw("kind=glow action=discard_failed error=${it.javaClass.simpleName}")
            }
            val detail = glowDiscardFailure(failures)
            main.post { completed(detail) }
        }
    }

    private fun authorized(): String? =
        stores.authorizedPairing { !AgeSignalGate.closed() }?.pairing?.clientCertFingerprint

    private fun cacheIdentity(): String? = stores.pairingIdentity(
        includeOfflineKeyed = true, allowBlocking = false,
    ) { !AgeSignalGate.closed() }?.pairing?.clientCertFingerprint

    private val links = Any()
    @Volatile private var warmed = !app.keyedSyncEnabled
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
        // An empty live graph cannot distinguish cold offline startup from
        // Forget before the keyed store has finished loading.
        if (!warmed && !legacyLost && !keyedInvalidated && authorized() == null) return null
        cacheIdentity().also { next ->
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
                    keyedGlowResolved(keyed.confirmedPairing() != null, keyed::vacant)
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
                        if (readOk || invalidated || state is KeyedJournal.Admission || authorized() != null) warmed = true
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

    // The phone service may be the first component to run after process death.
    // An unanswered challenge leaves the watch offline until its next check-in.
    fun awaitPairing(): Boolean {
        if (kotlinx.coroutines.runBlocking {
                kotlinx.coroutines.withTimeoutOrNull(5000) { settled.first { it } }
            } != true) return false
        if (!warmed) return false
        reconcile()
        return !AgeSignalGate.closed()
    }

    /** What a Garmin watch may offer. Reads the pairing store, so not on the main thread. */
    fun garminOffer(): GarminGlowOffer? {
        fun link() = synchronized(links) { (settled.value && warmed) to peer.value }
        val link = link()
        val (known, key) = link
        val offer = garminOffer(
            known, key,
            // A pairing the journal turned away, or one that can't be read, is still a pairing.
            paired = {
                stores.displayPairing(includeOfflineKeyed = true) != null ||
                    app.keyedSyncEnabled && !stores.keyedJournal().vacant()
            },
            glow = delivery.takesWatch(), voice = delivery.takesOpus(),
            scene = preferences.getString("scene", null) ?: "stars", words = delivery.typedWords(),
        )
        // The journal changed while this was put together, and it may be half one and half the other.
        return offer.takeIf { link() == link }
    }

    fun reconnected() {
        if (delivery.pending() > 0 || delivery.heldForJournal() || (supported.value && !ready.value)) SyncScheduler.enqueueFollowUp(app, phoneSpec.stream)
    }

    fun deliver(client: PlHttpClient, fingerprint: String, onTakenIn: () -> Unit, current: () -> Boolean): GlowResult {
        if (reconcile() != fingerprint) return GlowResult.CHANGED
        val outcome = delivery.sync(client, fingerprint, onTakenIn) { current() && authorized() == fingerprint }
        return outcome
    }
}

/**
 * Gates watch refresh notifications on actual changes to the watch Glow snapshot digest.
 * Runs off the caller/main thread; transient read failures are isolated without poisoning
 * prior digest state or emitting spurious notifications.
 */
internal class WatchSnapshotNotifyGate(
    private val readSnapshot: () -> ByteArray?,
    private val notifyWatch: () -> Unit,
    private val onReadError: (Exception) -> Unit = {},
) {
    private var notifiedOnce = false
    private var lastHash: ByteArray? = null

    fun check() {
        val snapshot = try {
            readSnapshot()
        } catch (error: Exception) {
            onReadError(error)
            return
        }
        val nextHash = snapshot?.let { MessageDigest.getInstance("SHA-256").digest(it) }
        val same = notifiedOnce && (
            (lastHash == null && nextHash == null) ||
                (lastHash != null && nextHash != null && lastHash.contentEquals(nextHash))
            )
        if (!same) {
            notifiedOnce = true
            lastHash = nextHash
            notifyWatch()
        }
    }
}
