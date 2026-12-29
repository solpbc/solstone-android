// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.content.Context
import android.util.Log
import app.solstone.core.identity.PairingGeneration
import app.solstone.core.identity.atomicWriteOwnerOnly
import app.solstone.core.pl.PlHttpClient
import app.solstone.core.pl.TilePin
import app.solstone.core.pl.TilePins
import app.solstone.core.pl.TilePinsSnapshot
import app.solstone.core.pl.TilesApi
import app.solstone.core.pl.TilesAvailability
import app.solstone.core.pl.TilesStatus
import app.solstone.core.pl.parseJson
import app.solstone.core.pl.parseTilesStatus
import app.solstone.core.pl.readSystemStatus
import app.solstone.core.pl.toJson
import app.solstone.observer.formfactor.phone.PhoneTilesUiState
import app.solstone.observer.formfactor.phone.TILE_CHIP_DP
import app.solstone.platform.work.SyncStores
import app.solstone.platform.work.KeyedJournal
import app.solstone.platform.work.acquireKeyed
import app.solstone.platform.work.observeAuthorizedPairing
import app.solstone.platform.work.openAuthorizedClient
import app.solstone.platform.work.pairingIdentity
import app.solstone.platform.work.syncStores
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import java.io.IOException
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * One status read this process actually made: a 200, or a 403 refusal. [seq] grows with every read,
 * so a reader can tell a later read from the one it already used. A failed read never lands here.
 */
data class TilesFresh(val seq: Long, val status: TilesStatus, val pairing: PairingGeneration)

/** The answer to an unpin. A refusal never touches the pairing. */
enum class TileUnpinResult { UNPINNED, NOT_FOUND, UNAVAILABLE, FAILED }

/**
 * The tiles client: whether the paired journal has tiles on, the pinned list, and unpin.
 *
 * - **Availability** comes from the status read the app already shares ([readSystemStatus]
 *   coalesces concurrent reads for one credential), so this adds no second status request.
 * - **When it checks:** every [POLL_MS] while the journal is connected, the app is in front, and
 *   either `home` is on screen or a tile is open; and at once on connect, on foreground, when
 *   `home` comes on screen, and after this device pins or unpins.
 * - **The pin list** is fetched only when the status revision moved, with `If-None-Match`.
 * - **A refusal (403) never unpairs.** The tiles routes refuse a peer that may not use them; that
 *   means "not now", so availability goes to unavailable and the pairing is left alone.
 * - **What the device keeps:** the last pin list and the icon bytes, by CID, in private no-backup
 *   storage under [dir], tied to the pairing. Re-pair, unpair and the first status that says tiles
 *   are off all clear it, so a journal that turns tiles off leaves no cards behind.
 *
 * The tile view reads [fresh] (tiles on, `dashboard_lock_revision`) and calls [unpin] and
 * [checkNow]; it runs no poller of its own and tells this client while a tile is on screen
 * ([setTileOpen]), which keeps the poll running with `home` covered.
 *
 * [state] may be restored from disk before any read; [fresh] is only what this process has read.
 */
internal class PhoneTilePins(
    private val dir: File,
    private val authorized: () -> PairingGeneration?,
    private val open: (PairingGeneration) -> PlHttpClient,
    private val chipPx: Int,
    private val worker: Executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "solstone-tile-pins").apply { isDaemon = true }
    },
    private val log: (String) -> Unit = { Log.d("TilePins", it) },
) {
    val state = MutableStateFlow(PhoneTilesUiState())
    val continuityPairing = MutableStateFlow<PairingGeneration?>(null)
    val backPairing = MutableStateFlow<PairingGeneration?>(null)
    val fresh = MutableStateFlow<TilesFresh?>(null)
    /** Called on every change to [fresh], in order and unconflated: `null` is a pairing change. */
    @Volatile var freshListener: ((TilesFresh?) -> Unit)? = null
    private var freshSeq = 0L

    private var pairing: PairingGeneration? = null
    private var epoch = 0L
    private var revision: String? = null
    private val iconMisses = HashSet<String>()
    private var online = false
    // Counts, not flags. When the shell hands over to a new activity (a pairing link's cold
    // start does), the new one starts and shows `home` before the old one stops and leaves it,
    // so a flag would end false with `home` on screen and the poll would never run.
    private var foregrounds = 0
    private var homeViews = 0
    private var journalViews = 0
    private var tileOpen = false
    private var queued = false
    private var forceQueued = false
    private var running = false

    private val pinsFile get() = File(dir, "pins.json")
    /** The last good read for this pairing said tiles are on: the pins file is this pairing's. Survives a failed read. */
    @Volatile var seenOn = false
        private set
    private val iconsDir get() = File(dir, "icons")

    fun followPairing() {
        synchronized(this) {
            val current = authorized()
            if (pairing == current && epoch != 0L) return
            val first = epoch == 0L
            epoch++
            pairing = current
            revision = null
            iconMisses.clear()
            continuityPairing.value = null
            backPairing.value = null
            fresh.value = null
            freshListener?.invoke(null)
            if (current == null) {
                queued = false
                forceQueued = false
                wipe()
                state.value = PhoneTilesUiState()
                return
            }
            // Only process start may restore the stored list, and only for the same pairing.
            // Every later pairing change is a re-pair, and re-pair clears.
            if (!(first && restore(current))) {
                wipe()
                state.value = PhoneTilesUiState(pairing = current.clientCertFingerprint)
            }
            schedule()
        }
    }

    fun onConnectivityChanged(connected: Boolean) {
        synchronized(this) {
            val reconnect = connected && !online
            online = connected
            if (!online) continuityPairing.value = null
            if (!connected) {
                val ui = state.value
                if (ui.pairing != null && ui.availability != TilesAvailability.Off) {
                    state.value = ui.copy(availability = TilesAvailability.Unknown)
                }
                return
            }
            if (reconnect) schedule()
        }
    }

    /** Paired per activity: each `true` (onStart) is matched by one `false` (onStop). */
    fun setForeground(inFront: Boolean) = synchronized(this) {
        val was = foregrounds > 0
        foregrounds = (foregrounds + if (inFront) 1 else -1).coerceAtLeast(0)
        if (!was && foregrounds > 0) schedule()
    }

    /** Paired per `home` on screen: each `true` is matched by one `false` when it goes. */
    fun setHomeVisible(visible: Boolean) = synchronized(this) {
        val was = homeViews > 0
        homeViews = (homeViews + if (visible) 1 else -1).coerceAtLeast(0)
        if (!was && homeViews > 0) schedule()
    }

    /** Paired per open journal sheet: each `true` is matched by one `false` when it closes. */
    fun setJournalVisible(visible: Boolean) = synchronized(this) {
        val was = journalViews > 0
        journalViews = (journalViews + if (visible) 1 else -1).coerceAtLeast(0)
        if (!was && journalViews > 0) refreshForJournalLocked()
    }

    /**
     * Status refresh driven by the journal sheet itself. Uses [schedule] when observer
     * connectivity is already online, or falls back to a direct [checkNow] while the sheet's
     * own tunnel is live ahead of the observer's online flag.
     */
    fun refreshForJournal() = synchronized(this) {
        refreshForJournalLocked()
    }

    private fun refreshForJournalLocked() {
        if (online) {
            schedule()
        } else if (pairing != null) {
            forceQueued = true
            if (!running) {
                running = true
                worker.execute(::drain)
            }
        }
    }

    /**
     * Whether the journal sheet should advertise `tile.open`. Uses [state] (which reflects both
     * `/api/system/status` and `/app/tiles/api/pins` 404/403 replies) and [seenOn] across
     * transient offline states so offline/403 opens surface the right placeholder instead of
     * claiming tiles are unsupported.
     */
    fun tilesAvailable(): Boolean = when (state.value.availability) {
        is TilesAvailability.On,
        TilesAvailability.Unreadable,
        TilesAvailability.Unavailable,
        -> true
        TilesAvailability.Unknown -> seenOn
        TilesAvailability.Off -> false
    }

    /** True when visiting `/app/tiles/` should request a fresh status read. */
    fun needsTilesRecheck(): Boolean = when (state.value.availability) {
        TilesAvailability.Off,
        TilesAvailability.Unknown,
        -> true
        is TilesAvailability.On,
        TilesAvailability.Unreadable,
        TilesAvailability.Unavailable,
        -> false
    }

    /**
     * The tile view says a tile is on screen (its activity started), so the poll keeps running while
     * it covers `home` and the shell is stopped. An open tile that is itself stopped doesn't count.
     */
    fun setTileOpen(open: Boolean) = synchronized(this) {
        tileOpen = open
    }

    /** The periodic check: runs only while it is worth running. */
    fun tick() = synchronized(this) {
        if (online && ((foregrounds > 0 && (homeViews > 0 || journalViews > 0)) || tileOpen)) schedule()
    }

    /**
     * One status read now, for an open. It updates [state] and [fresh] like a poll; [done] gets this
     * call's own answer, or null when its read failed: an earlier poll's [fresh] never stands in. Not a poller.
     */
    fun checkNow(done: (TilesFresh?) -> Unit) {
        val work = synchronized(this) { pairing?.let { Work(it, epoch) } } ?: run {
            done(null)
            return
        }
        worker.execute {
            val before = synchronized(this) { freshSeq }
            try {
                sync(work)
            } catch (e: Exception) {
                accept(work) { state.value = state.value.copy(availability = TilesAvailability.Unknown) }
                log("tiles check deferred (${e.javaClass.simpleName})")
            }
            done(if (current(work)) fresh.value?.takeIf { it.seq > before } else null)
        }
    }

    fun refresh() = synchronized(this) { schedule() }

    /** `PUT .../pin` with `false`. The card menu and the tile view both use it. */
    fun unpin(tileId: String, done: (TileUnpinResult) -> Unit = {}) {
        if (!TilesApi.isTileId(tileId)) {
            done(TileUnpinResult.NOT_FOUND)
            return
        }
        val target = synchronized(this) { pairing } ?: run {
            done(TileUnpinResult.UNAVAILABLE)
            return
        }
        worker.execute {
            val result = try {
                val client = open(target)
                try {
                    val reply = client.request(
                        "PUT",
                        TilesApi.pinPath(tileId),
                        mapOf("Content-Type" to "application/json"),
                        TilesApi.pinBody(false),
                    )
                    when (reply.status) {
                        in 200..299 -> TileUnpinResult.UNPINNED
                        404 -> TileUnpinResult.NOT_FOUND
                        403 -> TileUnpinResult.UNAVAILABLE
                        else -> TileUnpinResult.FAILED
                    }
                } finally {
                    (client as? java.io.Closeable)?.close()
                }
            } catch (e: Exception) {
                log("unpin deferred (${e.javaClass.simpleName})")
                TileUnpinResult.FAILED
            }
            if (result == TileUnpinResult.UNPINNED) {
                synchronized(this) {
                    val ui = state.value
                    if (pairing == target && ui.pairing == target.clientCertFingerprint) {
                        state.value = ui.copy(pins = ui.pins.filterNot { it.tileId == tileId })
                    }
                    schedule()
                }
            }
            done(result)
        }
    }

    private fun schedule() {
        if (!online || pairing == null) return
        queued = true
        if (running) return
        running = true
        worker.execute(::drain)
    }

    private data class Work(val pairing: PairingGeneration, val epoch: Long)

    private fun drain() {
        while (true) {
            val work = synchronized(this) {
                val id = pairing
                val shouldRun = (queued && online) || forceQueued
                if (!shouldRun || id == null) {
                    running = false
                    return
                }
                queued = false
                forceQueued = false
                Work(id, epoch)
            }
            try {
                sync(work)
            } catch (e: Exception) {
                accept(work) { state.value = state.value.copy(availability = TilesAvailability.Unknown) }
                log("tiles check deferred (${e.javaClass.simpleName})")
            }
        }
    }

    private fun current(work: Work): Boolean =
        authorized() == work.pairing && synchronized(this) { epoch == work.epoch }

    private fun accept(work: Work, action: () -> Unit) {
        if (!current(work)) return
        synchronized(this) { if (epoch == work.epoch) action() }
    }

    private fun sync(work: Work) {
        if (!current(work)) return
        val client = open(work.pairing)
        try {
            if (!current(work)) return
            val reply = readSystemStatus(client, work.pairing.clientCertFingerprint)
            val status = parseTilesStatus(reply.status, reply.bodyText())
            if (reply.status == 200 || reply.status == 403) accept(work) {
                continuityPairing.value = work.pairing.takeIf {
                    online && app.solstone.core.pl.parseJournalCapability(
                        reply.status, reply.bodyText(), "dashboard_continuity",
                    ) == true
                }
                val hasBack = app.solstone.core.pl.parseJournalCapability(
                    reply.status, reply.bodyText(), "dashboard_back",
                )
                if (hasBack != null) {
                    backPairing.value = work.pairing.takeIf { hasBack }
                }
                val next = TilesFresh(++freshSeq, status, work.pairing)
                fresh.value = next
                freshListener?.invoke(next)
            }
            when (val availability = status.availability) {
                TilesAvailability.Off -> accept(work) { turnOff(work.pairing, status) }
                is TilesAvailability.On -> {
                    val known = synchronized(this) { revision }
                    if (known != availability.revision) {
                        fetchPins(client, work, known, status)
                    } else {
                        accept(work) {
                            state.value = state.value.copy(availability = availability, dashboardLockRevision = status.dashboardLockRevision)
                        }
                    }
                    fetchIcons(client, work)
                }
                else -> accept(work) {
                    state.value = state.value.copy(availability = availability, dashboardLockRevision = status.dashboardLockRevision)
                }
            }
        } finally {
            (client as? java.io.Closeable)?.close()
        }
    }

    private fun fetchPins(client: PlHttpClient, work: Work, known: String?, status: TilesStatus) {
        val headers = buildMap {
            put("Cache-Control", "no-cache")
            if (known != null) put("If-None-Match", TilesApi.etag(known))
        }
        val reply = client.request("GET", TilesApi.PINS_PATH, headers, null, TilesApi.MAX_PINS_BYTES)
        fun keep(availability: TilesAvailability) = accept(work) {
            state.value = state.value.copy(availability = availability, dashboardLockRevision = status.dashboardLockRevision)
        }
        when (reply.status) {
            200 -> {
                val raw = reply.bodyText()
                val snapshot = try {
                    TilePins.parse(raw)
                } catch (e: IllegalArgumentException) {
                    log("pins parse failed (${e.javaClass.simpleName})")
                    keep(TilesAvailability.Unreadable)
                    return
                }
                accept(work) { store(work.pairing, snapshot, raw, status) }
            }
            304 -> accept(work) {
                state.value = state.value.copy(
                    availability = TilesAvailability.On(known ?: return@accept),
                    dashboardLockRevision = status.dashboardLockRevision,
                )
            }
            404 -> accept(work) { turnOff(work.pairing, status) }
            403 -> keep(TilesAvailability.Unavailable)
            503 -> keep(if (reasonCode(reply.bodyText()) == TilesApi.REGISTRY_CORRUPT) TilesAvailability.Unreadable else TilesAvailability.Unknown)
            else -> keep(TilesAvailability.Unknown)
        }
    }

    private fun fetchIcons(client: PlHttpClient, work: Work) {
        val wanted = synchronized(this) {
            val ui = state.value
            ui.pins.mapNotNull { TilePins.chooseIcon(it.icons, chipPx)?.cid }
                .distinct()
                .filter { it !in ui.icons && it !in iconMisses }
        }
        for (cid in wanted) {
            if (!current(work)) return
            val bytes = try {
                val reply = client.request("GET", TilesApi.blobPath(cid), emptyMap(), null, TilesApi.MAX_ICON_BYTES)
                reply.body.takeIf {
                    reply.status == 200 && it.isNotEmpty() && it.size <= TilesApi.MAX_ICON_BYTES &&
                        TilesApi.iconMatchesCid(cid, it)
                }.also { if (it == null && reply.status == 200) log("icon $cid refused") }
            } catch (e: Exception) {
                log("icon fetch deferred (${e.javaClass.simpleName})")
                return
            }
            accept(work) {
                if (bytes == null) {
                    iconMisses += cid
                } else {
                    runCatching { atomicWriteOwnerOnly(File(iconsDir, cid), bytes) }
                    state.value = state.value.copy(icons = state.value.icons + (cid to bytes))
                }
            }
        }
    }

    private fun store(current: PairingGeneration, snapshot: TilePinsSnapshot, raw: String, status: TilesStatus) {
        revision = snapshot.revision
        seenOn = true
        runCatching {
            atomicWriteOwnerOnly(
                pinsFile,
                toJson(mapOf("pairing" to current.clientCertFingerprint, "pins" to raw)).encodeToByteArray(),
            )
        }
        val kept = keepIcons(snapshot.items, state.value.icons)
        state.value = PhoneTilesUiState(
            pairing = current.clientCertFingerprint,
            availability = TilesAvailability.On(snapshot.revision),
            dashboardLockRevision = status.dashboardLockRevision,
            pins = snapshot.items,
            icons = kept,
        )
    }

    /** Keeps only the icons a current pin draws, on disk and in memory. */
    private fun keepIcons(pins: List<TilePin>, icons: Map<String, ByteArray>): Map<String, ByteArray> {
        val wanted = pins.mapNotNull { TilePins.chooseIcon(it.icons, chipPx)?.cid }.toSet()
        iconsDir.listFiles()?.filter { it.name !in wanted }?.forEach { it.delete() }
        return icons.filterKeys { it in wanted }
    }

    private fun turnOff(current: PairingGeneration, status: TilesStatus) {
        wipe()
        revision = null
        state.value = PhoneTilesUiState(
            pairing = current.clientCertFingerprint,
            availability = TilesAvailability.Off,
            dashboardLockRevision = status.dashboardLockRevision,
        )
    }

    private fun restore(current: PairingGeneration): Boolean = runCatching {
        if (!pinsFile.exists()) return false
        val record = parseJson(pinsFile.readText()) as Map<*, *>
        require(record["pairing"] == current.clientCertFingerprint)
        val snapshot = TilePins.parse(record["pins"] as String)
        val wanted = snapshot.items.mapNotNull { TilePins.chooseIcon(it.icons, chipPx)?.cid }.toSet()
        val icons = wanted.mapNotNull { cid ->
            File(iconsDir, cid).takeIf { it.isFile && it.length() in 1..TilesApi.MAX_ICON_BYTES.toLong() }
                ?.readBytes()
                ?.takeIf { TilesApi.iconMatchesCid(cid, it) }
                ?.let { cid to it }
        }.toMap()
        revision = snapshot.revision
        seenOn = true
        state.value = PhoneTilesUiState(
            pairing = current.clientCertFingerprint,
            // Shown as on until the first check says otherwise; offline makes the cards quieter.
            availability = TilesAvailability.On(snapshot.revision),
            pins = snapshot.items,
            icons = icons,
        )
        true
    }.getOrElse { false }

    private fun wipe() {
        seenOn = false
        pinsFile.delete()
        iconsDir.deleteRecursively()
    }

    private fun reasonCode(body: String): String? =
        runCatching { (parseJson(body) as? Map<*, *>)?.get("reason_code") as? String }.getOrNull()

    companion object {
        const val POLL_MS = 30_000L
    }
}

private fun tilesClient(stores: SyncStores, expected: PairingGeneration): PlHttpClient =
    stores.openAuthorizedClient(expected, allowed = { !AgeSignalGate.closed() })

internal class TileAccessRevoked : IOException()

/** Only a foreground recovery may rejoin. Verification and cleanup never wake a dropped connection. */
internal fun phoneTilesConnect(context: Context): (PairingGeneration, (() -> Boolean)?) -> PlHttpClient {
    val stores = syncStores(context)
    return connect@{ expected, cancelled ->
        PhoneJournalTestHooks.tilesConnect?.let { return@connect it() }
        if (cancelled != null) {
            val stop = { AgeSignalGate.closed() || cancelled() }
            if (stop()) throw IOException("tile unavailable")
            val identity = stores.pairingIdentity(includeOfflineKeyed = true, allowed = { !AgeSignalGate.closed() })
            if (identity?.pairing != expected) throw TileAccessRevoked()
            if (identity.keyed) {
                // A poisoned admission can still be published until current() retires it.
                val live = stores.keyedJournal().observed.value as? KeyedJournal.Admission
                if (live?.pairing != expected || !live.current()) {
                    if (stores.acquireKeyed(expected, stop) !is KeyedJournal.Admission) throw IOException("offline")
                }
            }
            if (stop()) throw IOException("tile unavailable")
        }
        tilesClient(stores, expected)
    }
}

internal fun phoneTilePins(context: Context): PhoneTilePins {
    val stores = syncStores(context)
    val chipPx = Math.round(TILE_CHIP_DP * context.resources.displayMetrics.density)
    val pins = PhoneTilePins(
        dir = context.noBackupFilesDir.resolve("tiles"),
        authorized = {
            PhoneJournalTestHooks.tilesPairing ?: stores.pairingIdentity(includeOfflineKeyed = true, allowBlocking = false)?.pairing
        },
        open = { expected -> PhoneJournalTestHooks.tilesConnect?.invoke() ?: tilesClient(stores, expected) },
        chipPx = chipPx,
    )
    stores.observeAuthorizedPairing { pins.followPairing() }
    if (!stores.keyedEnabled) pins.followPairing()
    Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "solstone-tile-pins-tick").apply { isDaemon = true }
    }.scheduleWithFixedDelay({ pins.tick() }, PhoneTilePins.POLL_MS, PhoneTilePins.POLL_MS, TimeUnit.MILLISECONDS)
    return pins
}
