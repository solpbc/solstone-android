// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import app.solstone.core.i18n.JOURNAL_LOCALE_HEADER
import app.solstone.core.identity.PairingGeneration
import app.solstone.core.pl.HttpResponse
import app.solstone.core.pl.PlHttpClient
import app.solstone.core.pl.SourcesCatalog
import app.solstone.core.push.validJournalOpenPath
import app.solstone.observer.formfactor.phone.PhoneCatalogStatus
import java.io.IOException
import java.util.concurrent.Executor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PhoneSourcesCatalogTest {
    private var pairing: PairingGeneration? = PairingGeneration("journal-a", "sha256:fp-a")
    private var localeTag: String? = "es-419"
    private var now = 1_000_000L
    private var status = 200
    private var body = VALID_CATALOG_JSON
    private var throwOnRequest: Exception? = null
    private var onRequest: () -> Unit = {}
    private val refusedPairings = mutableListOf<PairingGeneration>()
    private val recordedHeaders = mutableListOf<Map<String, String>>()
    private val recordedPaths = mutableListOf<String>()
    private val queue = ArrayDeque<Runnable>()

    private val fakeClient = object : PlHttpClient {
        override fun request(
            method: String,
            path: String,
            headers: Map<String, String>,
            body: ByteArray?,
            maxResponseBytes: Int,
        ): HttpResponse {
            assertEquals("GET", method)
            assertEquals(SourcesCatalog.MAX_RESPONSE_BYTES, maxResponseBytes)
            recordedPaths += path
            recordedHeaders += headers
            val responseStatus = status
            val responseBody = this@PhoneSourcesCatalogTest.body
            val responseThrow = throwOnRequest
            onRequest()
            responseThrow?.let { throw it }
            return HttpResponse(responseStatus, emptyMap(), responseBody.encodeToByteArray())
        }
    }

    private fun createCatalog(): PhoneSourcesCatalog = PhoneSourcesCatalog(
        authorized = { pairing },
        open = { fakeClient },
        refused = { refusedPairings += it; if (pairing == it) pairing = null },
        localeProvider = { localeTag },
        worker = Executor(queue::addLast),
        clock = { now },
        log = {},
    )

    private fun drain() {
        while (queue.isNotEmpty()) queue.removeFirst().run()
    }

    @Test
    fun sendsXSolstoneLocaleAndNeverAcceptLanguage() {
        val catalog = createCatalog()
        catalog.followPairing()
        drain()

        assertEquals(listOf(SourcesCatalog.API_PATH), recordedPaths)
        val headers = recordedHeaders.single()
        assertEquals("es-419", headers[JOURNAL_LOCALE_HEADER])
        assertTrue(headers.keys.none { it.equals("Accept-Language", ignoreCase = true) })
        assertEquals(PhoneCatalogStatus.LOADED, catalog.state.value.second.status)
        assertNotNull(catalog.state.value.second.catalog)
        assertFalse(catalog.state.value.second.stale)
    }

    @Test
    fun omitsLocaleHeaderInEnglishAndInvalidatesWhenLocaleChanges() {
        localeTag = null
        val catalog = createCatalog()
        catalog.followPairing()
        drain()

        assertFalse(recordedHeaders.single().containsKey(JOURNAL_LOCALE_HEADER))
        assertEquals(PhoneCatalogStatus.LOADED, catalog.state.value.second.status)

        // Within freshness window with same locale: non-forced refresh is a no-op.
        catalog.refresh(force = false)
        drain()
        assertEquals(1, recordedPaths.size)

        // Switching locale invalidates cached catalog and refetches with new header.
        localeTag = "de"
        catalog.refresh(force = false)
        assertEquals(PhoneCatalogStatus.LOADING, catalog.state.value.second.status)
        assertNull(catalog.state.value.second.catalog)
        drain()

        assertEquals(2, recordedPaths.size)
        assertEquals("de", recordedHeaders.last()[JOURNAL_LOCALE_HEADER])
        assertEquals(PhoneCatalogStatus.LOADED, catalog.state.value.second.status)
    }

    @Test
    fun handles404Unsupported4014005xxMalformedJsonAndOversizedFailuresWithoutHanging() {
        val catalog = createCatalog()

        // 404 -> Unsupported
        status = 404
        catalog.followPairing()
        drain()
        assertEquals(PhoneCatalogStatus.UNSUPPORTED, catalog.state.value.second.status)
        assertNull(catalog.state.value.second.catalog)

        // 401 -> Offline (exits Loading, clears cache)
        status = 401
        catalog.refresh(force = true)
        drain()
        assertEquals(PhoneCatalogStatus.OFFLINE, catalog.state.value.second.status)

        // 400 -> Offline
        status = 400
        catalog.refresh(force = true)
        drain()
        assertEquals(PhoneCatalogStatus.OFFLINE, catalog.state.value.second.status)

        // Malformed 200 -> Offline (never crashes or hangs in Loading)
        status = 200
        body = "not-json"
        catalog.refresh(force = true)
        drain()
        assertEquals(PhoneCatalogStatus.OFFLINE, catalog.state.value.second.status)

        // Transport/size exception -> Offline
        body = VALID_CATALOG_JSON
        throwOnRequest = IOException("response exceeded limit")
        catalog.refresh(force = true)
        drain()
        assertEquals(PhoneCatalogStatus.OFFLINE, catalog.state.value.second.status)

        // Recovery to 200 -> Loaded, then 503 preserves stale cache cleanly
        throwOnRequest = null
        status = 200
        catalog.refresh(force = true)
        drain()
        assertEquals(PhoneCatalogStatus.LOADED, catalog.state.value.second.status)
        assertFalse(catalog.state.value.second.stale)

        status = 503
        catalog.refresh(force = true)
        drain()
        assertEquals(PhoneCatalogStatus.LOADED, catalog.state.value.second.status)
        assertTrue(catalog.state.value.second.stale)
        assertNotNull(catalog.state.value.second.catalog)
    }

    @Test
    fun inFlightStaleResponsesCannotCorruptNewerPairingOrLocale() {
        val catalog = createCatalog()
        val pairingB = PairingGeneration("journal-b", "sha256:fp-b")

        // Stale 403 from pairing A arriving after switch to pairing B must NOT refuse pairing B.
        status = 403
        onRequest = {
            if (pairing?.clientCertFingerprint == "sha256:fp-a") {
                pairing = pairingB
                catalog.followPairing()
                status = 200
                onRequest = {}
            }
        }
        catalog.followPairing()
        drain()

        assertTrue(refusedPairings.isEmpty(), "stale 403 must not call refused on newer pairing")
        assertEquals("sha256:fp-b", catalog.state.value.first)
        assertEquals(PhoneCatalogStatus.LOADED, catalog.state.value.second.status)

        // Stale 200 for an earlier locale arriving after locale switch must not overwrite the newer locale.
        var sawFirstLocale = false
        status = 200
        body = """{"version":1,"waiting":{"repairs_count":9,"staged_reviews":[],"active_uploads_count":0},"syncs":[],"categories":[],"importers":[],"devices":[],"devices_unavailable":false,"device_sources":[]}"""
        onRequest = {
            if (!sawFirstLocale) {
                sawFirstLocale = true
                localeTag = "fr"
                catalog.refresh(force = false)
                body = VALID_CATALOG_JSON
                onRequest = {}
            }
        }
        catalog.refresh(force = true)
        drain()

        assertEquals(0, catalog.state.value.second.catalog?.waiting?.repairsCount)
        assertEquals("fr", recordedHeaders.last()[JOURNAL_LOCALE_HEADER])

        // Real 403 on current pairing B calls refused(pairingB) and wipes state.
        status = 403
        onRequest = {}
        catalog.refresh(force = true)
        drain()

        assertEquals(listOf(pairingB), refusedPairings)
        assertEquals(PhoneCatalogStatus.UNPAIRED, catalog.state.value.second.status)
        assertNull(catalog.state.value.second.catalog)
    }

    @Test
    fun connectivityRecoveryRefreshesOfflineOrStaleCatalog() {
        status = 503
        val catalog = createCatalog()
        catalog.followPairing()
        drain()
        assertEquals(PhoneCatalogStatus.OFFLINE, catalog.state.value.second.status)

        catalog.onConnectivityChanged(false)
        drain()
        assertEquals(1, recordedPaths.size)

        status = 200
        catalog.onConnectivityChanged(true)
        drain()
        assertEquals(2, recordedPaths.size)
        assertEquals(PhoneCatalogStatus.LOADED, catalog.state.value.second.status)
    }

    @Test
    fun repeatedOnlineNotificationsDoNotHammerOfflineOrStaleCatalog() {
        // Initial startup 200 LOADED: first online notification does not duplicate the fresh load.
        status = 200
        val catalog = createCatalog()
        catalog.followPairing()
        drain()
        assertEquals(1, recordedPaths.size)
        assertEquals(PhoneCatalogStatus.LOADED, catalog.state.value.second.status)

        catalog.onConnectivityChanged(true)
        drain()
        assertEquals(1, recordedPaths.size)

        // Explicit refresh fails 503 -> LOADED(stale = true); repeated online=true polls do NOT hammer.
        status = 503
        catalog.refresh(force = true)
        drain()
        assertEquals(2, recordedPaths.size)
        assertTrue(catalog.state.value.second.stale)

        repeat(5) {
            catalog.onConnectivityChanged(true)
            drain()
        }
        assertEquals(2, recordedPaths.size)

        // Real false -> true connectivity recovery retries once, then stops again if still failing.
        catalog.onConnectivityChanged(false)
        catalog.onConnectivityChanged(true)
        drain()
        assertEquals(3, recordedPaths.size)

        repeat(3) {
            catalog.onConnectivityChanged(true)
            drain()
        }
        assertEquals(3, recordedPaths.size)
    }

    @Test
    fun startupOfflineRetriesOnceOnFirstOnlineSignalThenStopsUntilReconnect() {
        status = 503
        val catalog = createCatalog()
        catalog.followPairing()
        drain()
        assertEquals(1, recordedPaths.size)
        assertEquals(PhoneCatalogStatus.OFFLINE, catalog.state.value.second.status)

        // First connectivity signal retries once when startup fetch failed.
        catalog.onConnectivityChanged(true)
        drain()
        assertEquals(2, recordedPaths.size)
        assertEquals(PhoneCatalogStatus.OFFLINE, catalog.state.value.second.status)

        // Subsequent repeated online=true signals must not keep hammering.
        repeat(5) {
            catalog.onConnectivityChanged(true)
            drain()
        }
        assertEquals(2, recordedPaths.size)
    }

    @Test
    fun onlineWhileUnconfirmedAndDirectRepairDoNotLatchLastOnline() {
        val pairingA = PairingGeneration("journal-a", "sha256:fp-a")
        pairing = pairingA
        status = 503
        val catalog = createCatalog()
        catalog.followPairing()
        drain()
        assertEquals(1, recordedPaths.size)
        assertEquals(PhoneCatalogStatus.OFFLINE, catalog.state.value.second.status)

        // First online=true retries once and latches lastOnline=true; repeated true is a no-op.
        catalog.onConnectivityChanged(true)
        drain()
        assertEquals(2, recordedPaths.size)
        catalog.onConnectivityChanged(true)
        drain()
        assertEquals(2, recordedPaths.size)

        // Transiently unauthorized (no followPairing() call): onConnectivityChanged clears lastOnline=null.
        pairing = null
        catalog.onConnectivityChanged(true)
        drain()
        assertEquals(2, recordedPaths.size)

        // Once authorized again with the same pairing (still no followPairing() call), the next
        // online=true must retry once because the unauthorized call cleared lastOnline.
        pairing = pairingA
        status = 200
        catalog.onConnectivityChanged(true)
        drain()
        assertEquals(3, recordedPaths.size)
        assertEquals(PhoneCatalogStatus.LOADED, catalog.state.value.second.status)

        // Direct re-pair Pairing A -> Pairing B (no intermediate null) resets lastOnline.
        status = 503
        pairing = PairingGeneration("journal-b", "sha256:fp-b")
        catalog.followPairing()
        drain()
        assertEquals(4, recordedPaths.size)
        assertEquals(PhoneCatalogStatus.OFFLINE, catalog.state.value.second.status)

        // First online=true on Pairing B retries once, then stops on repeated online=true.
        catalog.onConnectivityChanged(true)
        drain()
        assertEquals(5, recordedPaths.size)
        repeat(3) {
            catalog.onConnectivityChanged(true)
            drain()
        }
        assertEquals(5, recordedPaths.size)
    }

    @Test
    fun pushPathValidatorRemainsStrictAgainstQueriesAndFragments() {
        assertNull(validJournalOpenPath("/app/sources/#add"))
        assertNull(validJournalOpenPath("/app/sources/?add=calendar"))
        assertNull(validJournalOpenPath("/app/import/#guide/day_one"))
        assertNull(validJournalOpenPath("/app/import/?action=drop"))
    }

    companion object {
        private val VALID_CATALOG_JSON = """{"version":1,"waiting":{"repairs_count":0,"staged_reviews":[],"active_uploads_count":0},"syncs":[],"categories":[],"importers":[],"devices":[],"devices_unavailable":false,"device_sources":[]}"""
    }
}
