// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import app.solstone.core.identity.PairingGeneration
import app.solstone.core.pl.HttpResponse
import app.solstone.core.pl.PlHttpClient
import app.solstone.core.pl.TilesApi
import app.solstone.core.pl.TilesAvailability
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.Executor
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PhoneTilePinsTest {
    private val dir: File = Files.createTempDirectory("tile-pins").toFile()
    private var pairing: PairingGeneration? = PairingGeneration("journal", "fp-a")
    private val queue = ArrayDeque<Runnable>()
    private val requests = mutableListOf<Triple<String, String, Map<String, String>>>()
    private var status: () -> HttpResponse = { ok(statusBody(REV_1)) }
    private var pins: () -> HttpResponse = { ok(PINS_1, mapOf("etag" to "\"$REV_1\"")) }
    private var blob: (String) -> HttpResponse = { HttpResponse(200, emptyMap(), PNG) }
    private var put: () -> HttpResponse = { ok("""{"pinned":false,"pins_rev":"$REV_2"}""") }
    private var down = false

    private val client = object : PlHttpClient {
        override fun request(method: String, path: String, headers: Map<String, String>, body: ByteArray?, maxResponseBytes: Int): HttpResponse {
            requests += Triple(method, path, headers)
            if (down) throw IOException("unreachable")
            return when {
                path == "/api/system/status" -> status()
                path == TilesApi.PINS_PATH -> pins()
                path.startsWith("/app/tiles/api/blobs/") -> blob(path.substringAfterLast('/'))
                method == "PUT" -> put()
                else -> HttpResponse(404, emptyMap(), ByteArray(0))
            }
        }
    }

    private fun create() = PhoneTilePins(
        dir = dir,
        authorized = { pairing },
        open = { client },
        chipPx = 68,
        worker = Executor(queue::addLast),
        log = {},
    )

    private fun drain() {
        while (queue.isNotEmpty()) queue.removeFirst().run()
    }

    private fun started(): PhoneTilePins = create().apply {
        followPairing()
        onConnectivityChanged(true)
        drain()
    }

    @AfterTest fun clean() { dir.deleteRecursively() }

    @Test
    fun statusWithoutTilesShowsNoCardsAndFetchesNothingElse() {
        status = { ok("""{"ok":true,"capabilities":["shared_sources"],"sources_rev":"s"}""") }
        val tiles = started()
        assertEquals(TilesAvailability.Off, tiles.state.value.availability)
        assertTrue(tiles.state.value.visiblePins.isEmpty())
        assertEquals(listOf("/api/system/status"), requests.map { it.second })
        assertFalse(File(dir, "pins.json").exists())
    }

    @Test
    fun onSyncsPinsAndIconsOnceAndStoresThem() {
        val tiles = started()
        val ui = tiles.state.value
        assertEquals(TilesAvailability.On(REV_1), ui.availability)
        assertEquals(listOf(TILE_A, TILE_B), ui.pins.map { it.tileId })
        assertEquals(setOf(CID_ICON), ui.icons.keys)
        assertTrue(File(dir, "pins.json").exists())
        assertTrue(File(dir, "icons/$CID_ICON").exists())
        // The first fetch has nothing to match against.
        assertNull(requests.first { it.second == TilesApi.PINS_PATH }.third["If-None-Match"])

        requests.clear()
        tiles.tick() // not foreground, no home: nothing
        drain()
        assertTrue(requests.isEmpty())

        tiles.setForeground(true)
        drain()
        // Same revision: status only, no pins and no icon again.
        assertEquals(listOf("/api/system/status"), requests.map { it.second })
    }

    @Test
    fun anIconWhoseBytesAreNotItsCidIsNeitherKeptNorStored() {
        blob = { HttpResponse(200, emptyMap(), OTHER_PNG) }
        val tiles = started()
        assertEquals(listOf(TILE_A, TILE_B), tiles.state.value.pins.map { it.tileId })
        assertTrue(tiles.state.value.icons.isEmpty())
        assertFalse(File(dir, "icons/$CID_ICON").exists())
    }

    @Test
    fun aStoredIconWhoseBytesAreNotItsCidIsNotRestored() {
        started()
        File(dir, "icons/$CID_ICON").writeBytes(OTHER_PNG)
        down = true
        val relaunched = create().apply { followPairing() }
        assertEquals(listOf(TILE_A, TILE_B), relaunched.state.value.pins.map { it.tileId })
        assertTrue(relaunched.state.value.icons.isEmpty())
    }

    @Test
    fun pollRunsOnlyWhileHomeIsVisibleOrATileIsOpen() {
        val tiles = started()
        tiles.setForeground(true)
        drain()
        requests.clear()
        tiles.tick()
        drain()
        assertTrue(requests.isEmpty())
        tiles.setHomeVisible(true)
        drain()
        assertEquals(1, requests.size)
        tiles.tick()
        drain()
        assertEquals(2, requests.size)
        tiles.setHomeVisible(false)
        tiles.setTileOpen(true)
        tiles.tick()
        drain()
        assertEquals(3, requests.size)
        tiles.onConnectivityChanged(false)
        tiles.tick()
        drain()
        assertEquals(3, requests.size)
    }

    @Test
    fun aNewActivityTakingOverKeepsThePollRunning() {
        // A pairing link's cold start replaces the shell: the new activity starts and shows
        // `home` before the old one stops and leaves it.
        val tiles = started()
        tiles.setForeground(true)
        tiles.setHomeVisible(true)
        tiles.setForeground(true)
        tiles.setHomeVisible(true)
        tiles.setHomeVisible(false)
        tiles.setForeground(false)
        drain()
        requests.clear()
        tiles.tick()
        drain()
        assertEquals(listOf("/api/system/status"), requests.map { it.second })

        tiles.setHomeVisible(false)
        tiles.setForeground(false)
        drain()
        requests.clear()
        tiles.tick()
        drain()
        assertTrue(requests.isEmpty())
    }

    @Test
    fun changedRevisionAsksWithIfNoneMatchAndA304ChangesNothing() {
        val tiles = started()
        status = { ok(statusBody(REV_2)) }
        pins = { HttpResponse(304, mapOf("etag" to "\"$REV_1\""), ByteArray(0)) }
        requests.clear()
        tiles.refresh()
        drain()
        val pinsRequest = requests.single { it.second == TilesApi.PINS_PATH }
        assertEquals("\"$REV_1\"", pinsRequest.third["If-None-Match"])
        assertEquals(listOf(TILE_A, TILE_B), tiles.state.value.pins.map { it.tileId })
        assertEquals(TilesAvailability.On(REV_1), tiles.state.value.availability)
    }

    @Test
    fun forbiddenNeverUnpairsAndKeepsTheList() {
        val tiles = started()
        status = { ok(statusBody(REV_2)) }
        pins = { HttpResponse(403, emptyMap(), """{"error":"forbidden","reason_code":"forbidden","detail":""}""".encodeToByteArray()) }
        tiles.refresh()
        drain()
        assertEquals(TilesAvailability.Unavailable, tiles.state.value.availability)
        assertEquals(listOf(TILE_A, TILE_B), tiles.state.value.pins.map { it.tileId })
        assertEquals(PairingGeneration("journal", "fp-a"), pairing)
        assertTrue(File(dir, "pins.json").exists())
        // A refused status read is the same: unavailable, nothing cleared, pairing untouched.
        status = { HttpResponse(403, emptyMap(), ByteArray(0)) }
        tiles.refresh()
        drain()
        assertEquals(TilesAvailability.Unavailable, tiles.state.value.availability)
        assertEquals(2, tiles.state.value.pins.size)
        // So is a refused unpin.
        put = { HttpResponse(403, emptyMap(), ByteArray(0)) }
        var result: TileUnpinResult? = null
        tiles.unpin(TILE_A) { result = it }
        drain()
        assertEquals(TileUnpinResult.UNAVAILABLE, result)
        assertEquals(2, tiles.state.value.pins.size)
        assertEquals(PairingGeneration("journal", "fp-a"), pairing)
    }

    @Test
    fun corruptRegistryKeepsTheLocalList() {
        val tiles = started()
        // status_corrupt_registry_200: tiles advertised, revision null.
        status = { ok("""{"capabilities":["tiles"],"tiles_pins_rev":null}""") }
        tiles.refresh()
        drain()
        assertEquals(TilesAvailability.Unreadable, tiles.state.value.availability)
        assertEquals(2, tiles.state.value.pins.size)
        // A 503 registry_corrupt on /pins keeps it too.
        status = { ok(statusBody(REV_2)) }
        pins = { HttpResponse(503, emptyMap(), """{"error":"x","reason_code":"registry_corrupt","detail":""}""".encodeToByteArray()) }
        tiles.refresh()
        drain()
        assertEquals(TilesAvailability.Unreadable, tiles.state.value.availability)
        assertEquals(2, tiles.state.value.pins.size)
    }

    @Test
    fun unreachableKeepsTheListAsUnknown() {
        val tiles = started()
        down = true
        tiles.refresh()
        drain()
        assertEquals(TilesAvailability.Unknown, tiles.state.value.availability)
        assertEquals(2, tiles.state.value.pins.size)
        tiles.onConnectivityChanged(false)
        assertEquals(TilesAvailability.Unknown, tiles.state.value.availability)
    }

    @Test
    fun theFirstOffClearsWhatTheDeviceKept() {
        val tiles = started()
        status = { ok("""{"capabilities":["shared_sources"]}""") }
        tiles.refresh()
        drain()
        assertEquals(TilesAvailability.Off, tiles.state.value.availability)
        assertTrue(tiles.state.value.pins.isEmpty())
        assertFalse(File(dir, "pins.json").exists())
        assertFalse(File(dir, "icons").exists())
        // And a 404 on /pins (tiles routes absent) is off too.
        status = { ok(statusBody(REV_1)) }
        tiles.refresh()
        drain()
        assertEquals(2, tiles.state.value.pins.size)
        status = { ok(statusBody(REV_2)) }
        pins = { HttpResponse(404, emptyMap(), ByteArray(0)) }
        tiles.refresh()
        drain()
        assertEquals(TilesAvailability.Off, tiles.state.value.availability)
        assertFalse(File(dir, "pins.json").exists())
    }

    @Test
    fun theListSurvivesAnOfflineRelaunchForTheSamePairingOnly() {
        started()
        // Relaunch with the journal unreachable: the stored cards come back, icons included.
        down = true
        val relaunched = create().apply { followPairing() }
        assertEquals(listOf(TILE_A, TILE_B), relaunched.state.value.pins.map { it.tileId })
        assertEquals(setOf(CID_ICON), relaunched.state.value.icons.keys)
        relaunched.onConnectivityChanged(false)
        assertTrue(relaunched.state.value.unreachable)
        assertEquals(2, relaunched.state.value.visiblePins.size)

        // A different pairing never sees them, and the stored list is gone.
        pairing = PairingGeneration("journal", "fp-b")
        val other = create().apply { followPairing() }
        assertTrue(other.state.value.pins.isEmpty())
        assertFalse(File(dir, "pins.json").exists())
    }

    @Test
    fun unpairAndRePairClear() {
        val tiles = started()
        pairing = null
        tiles.followPairing()
        assertTrue(tiles.state.value.pins.isEmpty())
        assertNull(tiles.state.value.pairing)
        assertFalse(File(dir, "pins.json").exists())

        pairing = PairingGeneration("journal", "fp-a")
        tiles.followPairing()
        drain()
        assertEquals(2, tiles.state.value.pins.size)
        pairing = PairingGeneration("journal", "fp-c")
        tiles.followPairing()
        assertTrue(tiles.state.value.pins.isEmpty())
        assertFalse(File(dir, "pins.json").exists())
    }

    @Test
    fun unpinPutsFalseAndDropsTheCardThenRechecks() {
        val tiles = started()
        status = { ok(statusBody(REV_2)) }
        pins = { ok(PINS_2, mapOf("etag" to "\"$REV_2\"")) }
        requests.clear()
        var result: TileUnpinResult? = null
        tiles.unpin(TILE_A) { result = it }
        drain()
        assertEquals(TileUnpinResult.UNPINNED, result)
        val putRequest = requests.first()
        assertEquals("PUT", putRequest.first)
        assertEquals("/app/tiles/api/tiles/$TILE_A/pin", putRequest.second)
        assertEquals(listOf(TILE_B), tiles.state.value.pins.map { it.tileId })
        assertTrue(requests.any { it.second == "/api/system/status" })
        assertFalse(File(dir, "icons/$CID_ICON").exists())
    }

    @Test
    fun checkNowAnswersOnlyItsOwnRead() {
        val tiles = started()
        val earlier = tiles.fresh.value
        assertTrue(earlier != null, "the first poll left an answer")
        val got = mutableListOf<TilesFresh?>()
        tiles.checkNow { got += it }
        drain()
        assertTrue(got.single()!!.seq > earlier!!.seq, "a fresh read for this open")
        status = { HttpResponse(503, emptyMap(), ByteArray(0)) }
        tiles.checkNow { got += it }
        drain()
        assertNull(got.last(), "a failed read never hands back the earlier poll")
        down = true
        tiles.checkNow { got += it }
        drain()
        assertNull(got.last(), "offline: no answer")
        pairing = null
        tiles.followPairing()
        val before = got.size
        tiles.checkNow { got += it }
        assertEquals(before + 1, got.size, "no pairing completes at once")
        assertNull(got.last())
    }

    @Test
    fun aPairingChangeClearsFreshThroughTheListener() {
        val tiles = started()
        val heard = mutableListOf<TilesFresh?>()
        tiles.freshListener = { heard += it }
        tiles.refresh()
        drain()
        assertTrue(heard.last() != null)
        pairing = PairingGeneration("journal", "fp-b")
        tiles.followPairing()
        assertNull(tiles.fresh.value)
        assertTrue(heard.contains(null), "a re-pair's null reaches the listener, unconflated")
    }

    @Test
    fun anOpenTileKeepsThePollRunningWithTheShellStopped() {
        val tiles = started()
        requests.clear()
        tiles.setTileOpen(true)
        tiles.tick()
        drain()
        assertTrue(requests.any { it.second == "/api/system/status" })
        requests.clear()
        tiles.setTileOpen(false)
        tiles.tick()
        drain()
        assertTrue(requests.isEmpty())
    }

    @Test
    fun dashboardLockRevisionPassesThrough() {
        status = { ok("""{"capabilities":["tiles"],"tiles_pins_rev":"$REV_1","dashboard_lock_revision":"lock-3"}""") }
        val tiles = started()
        assertEquals("lock-3", tiles.state.value.dashboardLockRevision)
    }

    @Test
    fun tilesAvailableTracksStateAndSeenOnAcross404403AndOfflineRestore() {
        // Fresh journal with no stored pins offline: unreachable status leaves Unknown + seenOn=false -> tilesAvailable=false.
        down = true
        val darkOffline = create().apply {
            followPairing()
            onConnectivityChanged(true)
            refreshForJournal()
        }
        drain()
        assertEquals(TilesAvailability.Unknown, darkOffline.state.value.availability)
        assertFalse(darkOffline.seenOn)
        assertFalse(darkOffline.tilesAvailable())
        assertTrue(darkOffline.needsTilesRecheck())

        // Status 200 On + pins 404 (Off) -> tilesAvailable is false (state overrides stale fresh).
        down = false
        status = { ok(statusBody(REV_1)) }
        pins = { HttpResponse(404, emptyMap(), ByteArray(0)) }
        val pins404 = started()
        assertEquals(TilesAvailability.Off, pins404.state.value.availability)
        assertFalse(pins404.tilesAvailable())
        assertTrue(pins404.needsTilesRecheck())

        // Status 200 On + pins 200 (persists pins.json), then pins 403 (Unavailable):
        // tilesAvailable stays true and seenOn stays true so 403 reaches unavailable, not unsupported.
        pins = { ok(PINS_1, mapOf("etag" to "\"$REV_1\"")) }
        val live = started()
        assertTrue(live.seenOn)
        assertTrue(live.tilesAvailable())
        assertFalse(live.needsTilesRecheck())

        status = { ok(statusBody(REV_2)) }
        pins = { HttpResponse(403, emptyMap(), ByteArray(0)) }
        live.refresh()
        drain()
        assertEquals(TilesAvailability.Unavailable, live.state.value.availability)
        assertTrue(live.seenOn)
        assertTrue(live.tilesAvailable())

        // Fresh restore from persisted pins.json while offline (fresh == null, state == Unknown, seenOn == true).
        down = true
        val restored = create().apply {
            followPairing()
            onConnectivityChanged(false)
        }
        assertNull(restored.fresh.value)
        assertEquals(TilesAvailability.Unknown, restored.state.value.availability)
        assertTrue(restored.seenOn)
        assertTrue(restored.tilesAvailable())
        assertTrue(restored.needsTilesRecheck())
    }

    @Test
    fun openJournalSheetPollsWithHomeHiddenAndRefreshesEvenWhenObserverOffline() {
        val tiles = started()
        tiles.setForeground(true)
        drain()
        requests.clear()

        // Home hidden & no tile open: tick skips until journal sheet is visible.
        tiles.tick()
        drain()
        assertTrue(requests.isEmpty())

        tiles.setJournalVisible(true)
        drain()
        assertEquals(listOf("/api/system/status"), requests.map { it.second })

        tiles.tick()
        drain()
        assertEquals(2, requests.size)

        // Closing the journal sheet stops periodic polling again.
        tiles.setJournalVisible(false)
        requests.clear()
        tiles.tick()
        drain()
        assertTrue(requests.isEmpty())

        // Even when observer connectivity flag is false, multiple refreshForJournal() calls coalesce
        // into a single status check through drain().
        tiles.onConnectivityChanged(false)
        requests.clear()
        tiles.refreshForJournal()
        tiles.refreshForJournal()
        tiles.setJournalVisible(true)
        drain()
        assertEquals(listOf("/api/system/status"), requests.map { it.second })
        tiles.setJournalVisible(false)
    }

    private fun ok(body: String, headers: Map<String, String> = emptyMap()) =
        HttpResponse(200, headers, body.encodeToByteArray())

    private fun statusBody(rev: String) = """{"ok":true,"capabilities":["shared_sources","tiles"],"sources_rev":"s","tiles_pins_rev":"$rev"}"""

    companion object {
        const val REV_1 = "1111111111111111111111111111111111111111111111111111111111111111"
        const val REV_2 = "2222222222222222222222222222222222222222222222222222222222222222"
        const val TILE_A = "tl_0000000000000000000000a1"
        const val TILE_B = "tl_0000000000000000000000b2"
        const val MANIFEST = "bafyreimanifestaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        val PNG = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3)
        val OTHER_PNG = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 4)
        val CID_ICON = rawCid(PNG)

        /** `b` + lowercase base32 of `01 55 12 20` and the SHA-256 of [bytes]. */
        fun rawCid(bytes: ByteArray): String {
            val raw = byteArrayOf(0x01, 0x55, 0x12, 0x20) +
                java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
            val alphabet = "abcdefghijklmnopqrstuvwxyz234567"
            val out = StringBuilder("b")
            var buffer = 0
            var bits = 0
            for (b in raw) {
                buffer = (buffer shl 8) or (b.toInt() and 0xFF)
                bits += 8
                while (bits >= 5) {
                    bits -= 5
                    out.append(alphabet[(buffer shr bits) and 31])
                }
                buffer = buffer and ((1 shl bits) - 1)
            }
            if (bits > 0) out.append(alphabet[(buffer shl (5 - bits)) and 31])
            return out.toString()
        }

        private val ITEM_A = """{"tile_id":"$TILE_A","manifest_cid":"$MANIFEST","name":"who i talked with this month",
            "icons":[{"src":"icon.png","cid":"$CID_ICON","content_type":"image/png","sizes":"192x192"}],
            "origin":{"kind":"agent","label":"Claude"},"pinned_at_ms":100,"has_pending_update":false,"has_wasm_asset":false}"""
        private val ITEM_B = """{"tile_id":"$TILE_B","manifest_cid":"$MANIFEST","name":"gib the cat",
            "origin":{"kind":"owner_file"},"pinned_at_ms":200,"has_pending_update":false,"has_wasm_asset":false}"""
        val PINS_1 = """{"pins_rev":"$REV_1","items":[$ITEM_A,$ITEM_B]}"""
        val PINS_2 = """{"pins_rev":"$REV_2","items":[$ITEM_B]}"""
    }
}
