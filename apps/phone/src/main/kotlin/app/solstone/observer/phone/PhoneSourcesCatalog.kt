// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.content.Context
import android.util.Log
import app.solstone.core.i18n.JOURNAL_LOCALE_HEADER
import app.solstone.core.i18n.journalLocaleHeaderValue
import app.solstone.core.identity.PairingGeneration
import app.solstone.core.identity.PairingGraphSnapshot
import app.solstone.core.pl.PlHttpClient
import app.solstone.core.pl.SourcesCatalog
import app.solstone.observer.formfactor.phone.PhoneCatalogStatus
import app.solstone.observer.formfactor.phone.PhoneCatalogUiState
import app.solstone.platform.work.observeAuthorizedPairing
import app.solstone.platform.work.openAuthorizedClient
import app.solstone.platform.work.pairingIdentity
import app.solstone.platform.work.syncStores
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.IOException
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/**
 * Pairing-bound authenticated client for `GET /app/sources/api/catalog`.
 *
 * Keeps an in-memory snapshot scoped strictly to the active `(pairing, localeTag)` pair, wipes
 * immediately on pairing transition, refusal, or locale change, and guards every in-flight
 * response with a monotonic epoch check so stale responses can never corrupt a newer pairing.
 */
internal class PhoneSourcesCatalog(
    private val authorized: () -> PairingGeneration?,
    private val open: (PairingGeneration) -> PlHttpClient,
    private val refused: (PairingGeneration) -> Unit,
    private val localeProvider: () -> String? = { journalLocaleHeaderValue() },
    private val worker: Executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "solstone-sources-catalog").apply { isDaemon = true }
    },
    private val clock: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = { Log.d("SourcesCatalog", it) },
) {
    val state = MutableStateFlow<Pair<String?, PhoneCatalogUiState>>(
        null to PhoneCatalogUiState(status = PhoneCatalogStatus.UNPAIRED),
    )

    private var pairing: PairingGeneration? = null
    private var activeLocaleTag: String? = null
    private var epoch = 0L
    private var fetchedAtMs = 0L
    private var lastOnline: Boolean? = null
    private var queued = false
    private var running = false

    fun followPairing() {
        synchronized(this) {
            val current = authorized()
            val locale = localeProvider()
            if (pairing == current && activeLocaleTag == locale && epoch != 0L) return
            val pairingChanged = pairing != current
            epoch++
            pairing = current
            activeLocaleTag = locale
            fetchedAtMs = 0L
            if (pairingChanged || current == null) {
                lastOnline = null
            }
            if (current == null) {
                state.value = null to PhoneCatalogUiState(status = PhoneCatalogStatus.UNPAIRED)
                return
            }
            state.value = current.clientCertFingerprint to PhoneCatalogUiState(status = PhoneCatalogStatus.LOADING)
            schedule()
        }
    }

    fun refresh(force: Boolean) {
        synchronized(this) {
            val current = authorized()
            val locale = localeProvider()
            if (current == null) {
                lastOnline = null
                if (pairing != null || state.value.second.status != PhoneCatalogStatus.UNPAIRED) {
                    epoch++
                    pairing = null
                    activeLocaleTag = locale
                    fetchedAtMs = 0L
                    state.value = null to PhoneCatalogUiState(status = PhoneCatalogStatus.UNPAIRED)
                }
                return
            }
            val pairingChanged = pairing != current
            val localeChanged = activeLocaleTag != locale
            if (pairingChanged || localeChanged) {
                epoch++
                pairing = current
                activeLocaleTag = locale
                fetchedAtMs = 0L
                if (pairingChanged) {
                    lastOnline = null
                }
                state.value = current.clientCertFingerprint to PhoneCatalogUiState(status = PhoneCatalogStatus.LOADING)
                schedule()
                return
            }
            val currentUi = state.value.second
            val fresh = currentUi.status == PhoneCatalogStatus.LOADED &&
                !currentUi.stale &&
                clock() - fetchedAtMs in 0L..FRESHNESS_WINDOW_MS
            if (!force && (fresh || currentUi.status == PhoneCatalogStatus.UNSUPPORTED)) {
                return
            }
            if (currentUi.catalog == null) {
                state.value = current.clientCertFingerprint to PhoneCatalogUiState(status = PhoneCatalogStatus.LOADING)
            }
            schedule()
        }
    }

    fun onConnectivityChanged(online: Boolean) {
        val shouldRefresh = synchronized(this) {
            if (authorized() == null) {
                lastOnline = null
                return
            }
            val prior = lastOnline
            lastOnline = online
            if (!online) return
            when (prior) {
                true -> false
                false -> true
                null -> {
                    val ui = state.value.second
                    ui.status == PhoneCatalogStatus.OFFLINE || ui.stale
                }
            }
        }
        if (shouldRefresh) {
            refresh(force = true)
        }
    }

    private fun schedule() {
        if (pairing == null) return
        queued = true
        if (running) return
        running = true
        worker.execute(::drain)
    }

    private data class Work(
        val pairing: PairingGeneration,
        val epoch: Long,
        val localeTag: String?,
    )

    private fun drain() {
        while (true) {
            val work = synchronized(this) {
                val id = pairing
                if (!queued || id == null) {
                    running = false
                    return
                }
                queued = false
                Work(id, epoch, activeLocaleTag)
            }
            try {
                fetchOnce(work)
            } catch (e: Exception) {
                handleTransientFailure(work)
                log("catalog fetch deferred (${e.javaClass.simpleName})")
            }
        }
    }

    private fun fetchOnce(work: Work) {
        fun pairingCurrent(): Boolean =
            authorized() == work.pairing && synchronized(this) { epoch == work.epoch }

        fun exactCurrent(): Boolean =
            authorized() == work.pairing &&
                synchronized(this) { epoch == work.epoch && activeLocaleTag == work.localeTag }

        if (!exactCurrent()) return
        val client = open(work.pairing)
        try {
            if (!exactCurrent()) return
            val headers = buildMap {
                put("Cache-Control", "no-cache")
                if (!work.localeTag.isNullOrBlank()) {
                    put(JOURNAL_LOCALE_HEADER, work.localeTag)
                }
            }
            val reply = client.request(
                method = "GET",
                path = SourcesCatalog.API_PATH,
                headers = headers,
                body = null,
                maxResponseBytes = SourcesCatalog.MAX_RESPONSE_BYTES,
            )
            when (reply.status) {
                in 200..299 -> {
                    val parsed = try {
                        SourcesCatalog.parse(reply.bodyText())
                    } catch (e: IllegalArgumentException) {
                        log("catalog parse failed (${e.javaClass.simpleName})")
                        handleTransientFailure(work)
                        return
                    }
                    synchronized(this) {
                        if (exactCurrent()) {
                            fetchedAtMs = clock()
                            state.value = work.pairing.clientCertFingerprint to PhoneCatalogUiState(
                                status = PhoneCatalogStatus.LOADED,
                                catalog = parsed,
                                stale = false,
                            )
                        }
                    }
                }
                403 -> {
                    if (pairingCurrent()) {
                        refused(work.pairing)
                        followPairing()
                    }
                }
                404, 405, 501 -> {
                    synchronized(this) {
                        if (exactCurrent()) {
                            fetchedAtMs = clock()
                            state.value = work.pairing.clientCertFingerprint to PhoneCatalogUiState(
                                status = PhoneCatalogStatus.UNSUPPORTED,
                                catalog = null,
                                stale = false,
                            )
                        }
                    }
                }
                401 -> {
                    synchronized(this) {
                        if (exactCurrent()) {
                            fetchedAtMs = 0L
                            state.value = work.pairing.clientCertFingerprint to PhoneCatalogUiState(
                                status = PhoneCatalogStatus.OFFLINE,
                                catalog = null,
                                stale = false,
                            )
                        }
                    }
                }
                else -> {
                    handleTransientFailure(work)
                }
            }
        } finally {
            (client as? java.io.Closeable)?.close()
        }
    }

    private fun handleTransientFailure(work: Work) {
        synchronized(this) {
            if (authorized() != work.pairing || epoch != work.epoch || activeLocaleTag != work.localeTag) return
            val existing = state.value
            val cached = existing.second.catalog.takeIf { existing.first == work.pairing.clientCertFingerprint }
            state.value = if (cached != null) {
                work.pairing.clientCertFingerprint to PhoneCatalogUiState(
                    status = PhoneCatalogStatus.LOADED,
                    catalog = cached,
                    stale = true,
                )
            } else {
                work.pairing.clientCertFingerprint to PhoneCatalogUiState(
                    status = PhoneCatalogStatus.OFFLINE,
                    catalog = null,
                    stale = false,
                )
            }
        }
    }

    companion object {
        internal const val FRESHNESS_WINDOW_MS = 60_000L
    }
}

internal fun phoneSourcesCatalog(context: Context): PhoneSourcesCatalog {
    val stores = syncStores(context)
    val allowed = { !AgeSignalGate.closed() }
    val catalog = PhoneSourcesCatalog(
        authorized = { stores.pairingIdentity(includeOfflineKeyed = true, allowBlocking = false)?.pairing },
        open = { expected -> stores.openAuthorizedClient(expected, allowed = allowed) },
        refused = { pairing ->
            if ((stores.publisher.currentSnapshot() as? PairingGraphSnapshot.Committed)?.pairing == pairing) {
                stores.pairingRefusalStore?.markRefused(pairing)
            }
        },
    )
    stores.observeAuthorizedPairing { catalog.followPairing() }
    if (!stores.keyedEnabled) catalog.followPairing()
    return catalog
}
