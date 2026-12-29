// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import app.solstone.core.identity.PairingGeneration
import app.solstone.core.pl.HttpResponse
import app.solstone.core.pl.PlHttpClient
import app.solstone.core.pl.TilesAvailability
import app.solstone.core.pl.TilesStatus
import app.solstone.core.pl.WebTileAction
import app.solstone.core.pl.WebTileClose
import app.solstone.core.pl.WebTileOpenPayload
import app.solstone.core.pl.WebTileViewStatus
import app.solstone.core.pl.parseJson
import app.solstone.core.pl.toJson
import app.solstone.platform.tilehost.TilePackage
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.Executor
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WebTileSessionsTest {
    private val pairing = PairingGeneration("journal", "cert")
    private fun freshRead(seq: Long, status: TilesStatus) = TilesFresh(seq, status, pairing)
    private val tileId = "tl_0123456789abcdef01234567"
    private val dir: File = Files.createTempDirectory("web-tiles").toFile()
    private val queue = ArrayDeque<Runnable>()
    private var now = 1_000_000L

    private var html = "<!doctype html><title>t</title>".encodeToByteArray()
    private var js = ByteArray(3 * 1024 * 1024) { (it % 251).toByte() }
    private var manifest = "manifest-bytes".encodeToByteArray()
    private val htmlCid get() = TilePackage.computeCidV1(0x55, html)
    private val jsCid get() = TilePackage.computeCidV1(0x55, js)
    private val manifestCid get() = TilePackage.computeCidV1(0x71, manifest)

    // The fake journal.
    private val requests = mutableListOf<String>()
    private var down = false
    private var openCount = 0
    private val liveSessions = mutableSetOf<String>()
    private var sessionManifest: () -> String = { manifestCid }
    private var declaredJsSize: () -> Long = { js.size.toLong() }
    private var blobOverride: ((String) -> HttpResponse?) = { null }
    private var packageReply: () -> HttpResponse = { ok(descriptorJson()) }
    private var dataReply: (String, String) -> HttpResponse = { _, _ -> ok("""{"tile_reply":{"proto":"solstone.journal.tile","v":1,"id":"r1","ok":true,"result":{}}}""") }
    private var openReply: (() -> HttpResponse)? = null
    private var statusReply: () -> HttpResponse = { ok("""{"capabilities":["tiles"],"tiles_pins_rev":"p1","dashboard_lock_revision":"off"}""") }
    private val clientsClosed = mutableListOf<Int>()
    private var onClientClose: () -> Unit = {}
    private var clientSerial = 0
    private val attempts = mutableListOf<Pair<Int, String>>()
    private val read = """{"id":"next","op":"store.get"}"""

    private fun descriptorJson(aliasSize: Int? = null) = toJson(
        mapOf(
            "tile_id" to tileId,
            "manifest_cid" to manifestCid,
            "name" to "Weather",
            "origin" to mapOf("kind" to "owner_file"),
            "resources" to listOfNotNull(
                mapOf("path" to "/", "cid" to htmlCid, "size" to html.size, "content_type" to "text/html"),
                aliasSize?.let { mapOf("path" to "/alias.js", "cid" to jsCid, "size" to it, "content_type" to "text/javascript") },
                mapOf("path" to "/app.js", "cid" to jsCid, "size" to declaredJsSize(), "content_type" to "text/javascript"),
            ),
        ),
    )

    private inner class FakeClient : PlHttpClient, Closeable {
        val serial = ++clientSerial
        var closed = false
        private var dropped = false
        override fun request(method: String, path: String, headers: Map<String, String>, body: ByteArray?, maxResponseBytes: Int): HttpResponse {
            if (path.endsWith("/data")) attempts += serial to body!!.decodeToString()
            if (down) dropped = true
            if (dropped || closed) throw IOException("unreachable")
            requests += "$method $path"
            val reply = when {
                path == "/api/system/status" -> statusReply()
                path.endsWith("/package") -> packageReply()
                path.startsWith("/app/tiles/api/manifests/") -> HttpResponse(200, emptyMap(), manifest)
                path.startsWith("/app/tiles/api/blobs/") -> {
                    val cid = path.substringAfterLast('/')
                    blobOverride(cid) ?: HttpResponse(200, emptyMap(), if (cid == htmlCid) html else js)
                }
                path == WebTileSessions.OPEN_PATH && openReply != null -> openReply!!()
                path == WebTileSessions.OPEN_PATH -> {
                    val sid = "s${++openCount}"
                    liveSessions += sid
                    ok("""{"session_id":"$sid","tile_id":"$tileId","manifest_cid":"${sessionManifest()}","ready":{"op":"ready","n":$openCount}}""")
                }
                path.endsWith("/close") -> {
                    liveSessions -= path.removePrefix("/app/tiles/api/sessions/").removeSuffix("/close")
                    ok("{}")
                }
                path.endsWith("/data") -> dataReply(path.removePrefix("/app/tiles/api/sessions/").removeSuffix("/data"), body!!.decodeToString())
                else -> HttpResponse(404, emptyMap(), ByteArray(0))
            }
            if (reply.body.size > maxResponseBytes) throw IOException("over cap")
            return reply
        }

        override fun close() {
            closed = true
            clientsClosed += serial
            onClientClose()
        }
    }

    // The fake Android side.
    private val started = mutableListOf<String>()
    private val notices = mutableListOf<WebTileNotice>()
    private val journalOpens = mutableListOf<String>()
    private val visibleCalls = mutableListOf<Boolean>()
    private var refreshes = 0
    private val scheduled = mutableListOf<Pair<Long, () -> Unit>>()
    private var unpinResult = TileUnpinResult.UNPINNED
    private val unpins = mutableListOf<String>()
    private var shellTakes = true
    private val effects = object : WebTileEffects {
        override fun startView(token: String) { started += token }
        override fun showNotice(notice: WebTileNotice) { notices += notice }
        override fun startShellHandoff() { if (shellTakes) sessions.takeHandoff()?.let { journalOpens += it } }
        override fun unpin(tileId: String, done: (TileUnpinResult) -> Unit) { unpins += tileId; done(unpinResult) }
        override fun setTileVisible(visible: Boolean) { visibleCalls += visible }
        override fun refreshStatus() { refreshes++ }
        override fun ownerInput() { inputs++ }
        override fun schedule(delayMs: Long, task: () -> Unit): () -> Unit {
            val entry = delayMs to task
            scheduled += entry
            return { scheduled.remove(entry) }
        }
    }

    private var inputs = 0
    private var tokenSeq = 0
    private var authorized = pairing
    private val sessions: WebTileSessions = WebTileSessions(
        connect = { expected, _ ->
            if (expected != authorized) throw TileAccessRevoked()
            FakeClient()
        },
        cacheDir = dir,
        effects = effects,
        worker = Executor(queue::addLast),
        clock = { now },
        newToken = { "tok${++tokenSeq}" },
    )

    private fun drain() {
        while (queue.isNotEmpty()) queue.removeFirst().run()
    }

    private val results = mutableListOf<WebTileOpenResult>()
    private fun req(revision: String? = "off", seq: Long = 5, deviceLock: Boolean = false) =
        WebTileOpenRequest(tileId, revision, seq, deviceLock, sessions.lockEpoch, pairing)

    private fun opened(revision: String? = "off", seq: Long = 5, deviceLock: Boolean = false): WebTileSession {
        val s = sessions.open(req(revision, seq, deviceLock)) { results += it }
        drain()
        val attached = assertNotNull(sessions.attach(s.token))
        assertIs<WebTileOpenAnswer.Payload>(sessions.awaitOpen(attached))
        sessions.viewStatus(attached, WebTileViewStatus.Mounted)
        sessions.visible(attached, true)
        return attached
    }

    private fun revokes(s: WebTileSession): MutableList<WebTileClose> {
        val got = mutableListOf<WebTileClose>()
        sessions.setSink(s) { token, close -> if (token == s.token) got += close }
        return got
    }

    @AfterTest fun clean() { dir.deleteRecursively() }

    // ---- open ----

    @Test
    fun openStartsTheViewFirstThenReadyAnswersTxOpenWithThePayload() {
        val s = sessions.open(req()) { results += it }
        assertEquals(listOf("tok1"), started)
        assertTrue(results.isEmpty())
        drain()
        val answer = assertIs<WebTileOpenAnswer.Payload>(sessions.awaitOpen(assertNotNull(sessions.attach(s.token))))
        val payload = assertNotNull(WebTileOpenPayload.decode(answer.json))
        assertEquals(manifestCid, payload.descriptor.manifestCid)
        val ready = parseJson(payload.readyJson) as Map<*, *>
        assertEquals("ready", ready["op"])
        assertEquals(1, (ready["n"] as Number).toInt())
        assertTrue(File(dir, jsCid).isFile, "a 3 MiB blob is fetched under its own cap")
        sessions.viewStatus(s, WebTileViewStatus.Mounted)
        assertEquals(listOf<WebTileOpenResult>(WebTileOpenResult.Opened), results)
    }

    @Test
    fun cachedFilesAreReusedAndOnlyVerifiedBytesAreWritten() {
        opened()
        requests.clear()
        opened()
        assertTrue(requests.none { it.contains("/blobs/") || it.contains("/manifests/") }, "$requests")
        dir.listFiles()!!.forEach { it.delete() }
        blobOverride = { cid -> if (cid == jsCid) HttpResponse(200, emptyMap(), ByteArray(js.size)) else null }
        val s = sessions.open(req()) { results += it }
        drain()
        assertFalse(File(dir, jsCid).exists(), "a mismatched blob is never written")
        assertEquals(WebTileOpenAnswer.Closed(WebTileClose.FAILED), sessions.awaitOpen(s))
        assertEquals(WebTileOpenResult.Unavailable("busy"), results.last())
        assertNull(sessions.attach(s.token))
    }

    @Test
    fun theCacheKeepsOnlyThisPackageAndRechecksDeclaredBounds() {
        opened()
        val stale = jsCid
        val temp = File(dir, ".interrupted.tmp").apply { writeText("scratch") }
        js = "second".encodeToByteArray()
        requests.clear()
        opened()
        assertFalse(File(dir, stale).exists())
        assertFalse(temp.exists())
        assertEquals(setOf(htmlCid, jsCid, manifestCid), dir.list()!!.toSet())
        assertEquals(listOf("GET /app/tiles/api/blobs/$jsCid"), requests.filter { "/blobs/" in it })
        File(dir, jsCid).writeBytes(ByteArray(js.size))
        opened()
        assertTrue(File(dir, jsCid).readBytes().contentEquals(js))
        declaredJsSize = { 1 }
        val denied = sessions.open(req()) { results += it }
        drain()
        assertEquals(WebTileOpenAnswer.Closed(WebTileClose.FAILED), sessions.awaitOpen(denied))
        assertFalse(File(dir, jsCid).exists())
    }

    @Test
    fun theCacheEvictsAnEntirelyDifferentPackage() {
        opened()
        manifest = "another manifest".encodeToByteArray()
        js = "another script".encodeToByteArray()
        html = "<title>second</title>".encodeToByteArray()
        opened()
        assertEquals(setOf(htmlCid, jsCid, manifestCid), dir.list()!!.toSet())
    }

    @Test
    fun aRevokedRequestCannotDisplaceANewerViewAtInstallation() {
        val stale = req()
        sessions.onLock()
        val current = opened()
        val late = mutableListOf<WebTileOpenResult>()
        val rejected = sessions.open(stale) { late += it }
        drain()
        assertEquals(WebTileOpenAnswer.Closed(WebTileClose.SILENT), sessions.awaitOpen(rejected))
        assertEquals(WebTileOpenResult.Unavailable("not_available"), late.single())
        assertNull(current.closed)
    }

    @Test
    fun localCacheFailureDoesNotReportJournalOffline() {
        assertTrue(dir.delete())
        dir.writeText("no directory")
        val s = sessions.open(req()) { results += it }
        drain()
        assertEquals(WebTileOpenAnswer.Closed(WebTileClose.FAILED), sessions.awaitOpen(s))
        assertEquals(WebTileOpenResult.Unavailable("busy"), results.single())
        assertTrue(liveSessions.isEmpty())
    }

    @Test
    fun anUntakenHandoffEndsWithItsSessionEvenIfTheViewReturned() {
        shellTakes = false
        val previous = opened()
        sessions.action(previous, WebTileAction.MANAGE)
        sessions.visible(previous, true)
        sessions.onLock()
        assertNull(sessions.takeHandoff())
        val next = opened()
        sessions.action(next, WebTileAction.MANAGE)
        sessions.closeFromView(previous)
        assertEquals(WebTileSessions.MANAGE_PATH, sessions.takeHandoff())
        assertNull(sessions.takeHandoff())
    }

    @Test
    fun revocationAdvancesThePendingOpenEpochEvenWithNoActiveView() {
        val on = TilesStatus(TilesAvailability.On("p"), "r1")
        sessions.onFresh(freshRead(1, on))
        var seq = 1L
        for (next in listOf(on.copy(dashboardLockRevision = "r2"), on.copy(dashboardLockRevision = null),
            TilesStatus(TilesAvailability.Off), null)) {
            val before = sessions.lockEpoch
            sessions.onFresh(freshRead(++seq, on))
            assertEquals(before, sessions.lockEpoch)
            sessions.onFresh(next?.let { freshRead(++seq, it) })
            sessions.onFresh(freshRead(++seq, on))
            assertTrue(sessions.lockEpoch > before)
        }
    }

    @Test
    fun aDeclaredSizeOverEightMebibytesIsBusyNotOffline() {
        declaredJsSize = { 8L * 1024 * 1024 + 1 }
        val s = sessions.open(req()) { results += it }
        drain()
        assertEquals(WebTileOpenAnswer.Closed(WebTileClose.FAILED), sessions.awaitOpen(s))
        assertEquals(WebTileOpenResult.Unavailable("busy"), results.single())
        assertTrue(requests.none { it.contains("/blobs/") })
    }

    @Test
    fun sharedCidsRespectEveryPathSizeOnCacheHitsAndMisses() {
        js = "sample".encodeToByteArray()
        fun rejected() {
            packageReply = { ok(descriptorJson(aliasSize = 1)) }
            val s = sessions.open(req()) { results += it }
            drain()
            assertEquals(WebTileClose.FAILED, s.closed)
            assertFalse(File(dir, jsCid).exists())
        }
        rejected()
        requests.clear()
        packageReply = { ok(descriptorJson(aliasSize = js.size)) }
        opened()
        opened()
        assertEquals(1, requests.count { it.endsWith("/$jsCid") })
        assertTrue(File(dir, jsCid).exists())
        rejected()
    }

    @Test
    fun failuresMapToTheirResultAndNotice() {
        fun attempt(): Pair<WebTileOpenAnswer, WebTileOpenResult> {
            results.clear()
            val s = sessions.open(req()) { results += it }
            drain()
            return sessions.awaitOpen(s) to results.single()
        }
        packageReply = { HttpResponse(404, emptyMap(), """{"reason_code":"tile_not_found"}""".encodeToByteArray()) }
        assertEquals(WebTileOpenAnswer.Closed(WebTileClose.ENDED) to WebTileOpenResult.Unavailable("not_available"), attempt())
        packageReply = { HttpResponse(403, emptyMap(), ByteArray(0)) }
        assertEquals(WebTileOpenAnswer.Closed(WebTileClose.ENDED) to WebTileOpenResult.Unavailable("not_available"), attempt())
        packageReply = { ok(descriptorJson()) }
        sessionManifest = { "bafyreidifferentdifferentdifferentdifferentdifferent" }
        assertEquals(WebTileOpenAnswer.Closed(WebTileClose.FAILED) to WebTileOpenResult.Unavailable("busy"), attempt())
        assertTrue(liveSessions.isEmpty(), "both mismatched journal sessions are closed: $liveSessions")
        sessionManifest = { manifestCid }
        down = true
        assertEquals(WebTileOpenAnswer.Closed(WebTileClose.OFFLINE) to WebTileOpenResult.Unavailable("journal_offline"), attempt())
    }

    // ---- supersede and lock during open ----

    @Test
    fun aLockMidFetchAbandonsTheOpenAndLeavesNoJournalSession() {
        val s = sessions.open(req()) { results += it }
        sessions.onLock()
        drain()
        assertEquals(WebTileOpenAnswer.Closed(WebTileClose.SILENT), sessions.awaitOpen(s))
        assertTrue(liveSessions.isEmpty())
        assertTrue(requests.none { it.endsWith(WebTileSessions.OPEN_PATH) })
        assertEquals(WebTileOpenResult.Unavailable("not_available"), results.single())
    }

    @Test
    fun aLockAfterTheJournalSessionOpensClosesIt() {
        val s = sessions.open(req()) { results += it }
        // Run the fetch up to the journal's session open, then lock before ready is published.
        packageReply = { ok(descriptorJson()) }
        val realOpen = queue.removeFirst()
        sessionManifest = {
            sessions.onLock()
            manifestCid
        }
        realOpen.run()
        drain()
        assertEquals(WebTileOpenAnswer.Closed(WebTileClose.SILENT), sessions.awaitOpen(s))
        assertTrue(liveSessions.isEmpty(), "$liveSessions")
    }

    @Test
    fun twoRacingOpensLeaveExactlyOneJournalSession() {
        val first = sessions.open(req()) { results += it }
        val second = sessions.open(req()) { results += it }
        drain()
        assertNull(sessions.attach(first.token))
        assertIs<WebTileOpenAnswer.Payload>(sessions.awaitOpen(assertNotNull(sessions.attach(second.token))))
        assertEquals(1, liveSessions.size)
        assertEquals(listOf("tok1", "tok2"), started)
    }

    // ---- attach ----

    @Test
    fun anOpenSessionsTokenAttachesAgainAndAClosedOneNever() {
        val s = opened()
        assertNotNull(sessions.attach(s.token), "a recreated view re-attaches")
        assertIs<WebTileOpenAnswer.Payload>(sessions.awaitOpen(s))
        assertNull(sessions.attach("unknown"))
        sessions.closeFromView(s)
        assertNull(sessions.attach(s.token))
    }

    @Test
    fun aRevocationDuringSupersessionLeavesNeitherView() {
        val first = opened()
        val tokens = WebTileViewTokens().apply { receive(first.token) }
        val dismissed = mutableListOf<String>()
        sessions.setSink(first) { token, reason ->
            assertEquals(WebTileClose.SUPERSEDED, reason)
            if (tokens.shouldEnd(token)) dismissed += token
        }
        onClientClose = {
            onClientClose = {}
            sessions.onFresh(freshRead(6, TilesStatus(TilesAvailability.On("p"), "changed")))
        }
        val next = sessions.open(req()) { results += it }
        drain()
        assertEquals(listOf(first.token), dismissed)
        assertEquals(listOf(first.token), started)
        assertEquals(WebTileClose.SILENT, next.closed)
        assertEquals(WebTileOpenResult.Unavailable("not_available"), results.last())
        assertFalse(sessions.active())
        assertTrue(liveSessions.isEmpty())
    }

    @Test
    fun aSupersededSessionsRevokeNeverReachesTheNewOne() {
        val first = opened()
        val firstRevokes = revokes(first)
        val second = opened()
        val secondRevokes = revokes(second)
        assertEquals(listOf(WebTileClose.SUPERSEDED), firstRevokes)
        assertNotNull(sessions.relay(second, """{"id":"r1","op":"store.get"}"""))
        sessions.onLock()
        assertEquals(listOf(WebTileClose.SILENT), secondRevokes)
        assertEquals(listOf(WebTileClose.SUPERSEDED), firstRevokes)
    }

    // ---- lock, close half ----

    @Test
    fun screenOffAndTheAppLockClose() {
        val s = opened()
        val got = revokes(s)
        sessions.onLock()
        assertEquals(listOf(WebTileClose.SILENT), got)
        assertNull(sessions.attach(s.token))
        assertTrue(clientsClosed.isNotEmpty(), "closing the client cancels in-flight reads")
        drain()
        assertTrue(liveSessions.isEmpty())
    }

    @Test
    fun onlyALaterSuccessfulReadWithAMovedLockCloses() {
        val s = opened(revision = "r3", seq = 5)
        val got = revokes(s)
        val on = TilesAvailability.On("p1")
        sessions.onFresh(freshRead(5, TilesStatus(on, "r9")))
        sessions.onFresh(freshRead(6, TilesStatus(on, "r3")))
        sessions.onFresh(freshRead(7, TilesStatus(TilesAvailability.Unknown, null)))
        sessions.onFresh(freshRead(8, TilesStatus(TilesAvailability.Unavailable, null)))
        assertTrue(got.isEmpty())
        sessions.onFresh(freshRead(9, TilesStatus(on, null)))
        assertEquals(listOf(WebTileClose.SILENT), got)
    }

    @Test
    fun tilesTurningOffOrTheRevisionMovingCloses() {
        val a = opened(revision = "off")
        val gotA = revokes(a)
        sessions.onFresh(freshRead(6, TilesStatus(TilesAvailability.Off, null)))
        assertEquals(listOf(WebTileClose.SILENT), gotA)
        val b = opened(revision = "off")
        val gotB = revokes(b)
        sessions.onFresh(freshRead(7, TilesStatus(TilesAvailability.On("p"), "r1")))
        assertEquals(listOf(WebTileClose.SILENT), gotB)
    }

    private fun runScheduled() {
        val due = scheduled.toList()
        scheduled.clear()
        due.forEach { it.second() }
    }

    /** Only the away grace, not the mount watchdog. */
    private fun runAway() {
        val due = scheduled.filter { it.first == WebTileSessions.AWAY_GRACE_MS }
        scheduled.removeAll(due)
        due.forEach { it.second() }
    }

    /** The shell is started with the journal sheet open: the dashboard is in front. */
    private fun dashboardInFront() {
        sessions.onShellStarted()
        sessions.onSheetShown(true, false)
    }

    /** The tile stops with the shell stopped and the grace runs out. */
    private fun leaveApp(s: WebTileSession) {
        sessions.visible(s, false)
        runScheduled()
    }

    @Test
    fun eitherLockAloneMakesLeavingTheAppCloseAndNeitherDoesNot() {
        val unlocked = opened(revision = "off", deviceLock = false)
        assertFalse(unlocked.request.locked)
        val gotU = revokes(unlocked)
        leaveApp(unlocked)
        assertTrue(gotU.isEmpty())
        val pin = opened(revision = "r3", deviceLock = false)
        val gotP = revokes(pin)
        leaveApp(pin)
        assertEquals(listOf(WebTileClose.SILENT), gotP)
        val device = opened(revision = "off", deviceLock = true)
        assertTrue(device.request.locked, "the device lock alone covers the dashboard, so it locks the tile")
        assertTrue(device.request.protect)
        val gotD = revokes(device)
        leaveApp(device)
        assertEquals(listOf(WebTileClose.SILENT), gotD)
    }

    @Test
    fun awayIsLeavingTheDashboardInEitherReportingOrder() {
        // tile stop, then shell stop
        val a = opened(revision = "r3")
        val gotA = revokes(a)
        dashboardInFront()
        sessions.visible(a, false)
        runScheduled()
        assertTrue(gotA.isEmpty(), "the dashboard is in front")
        sessions.onShellStopped()
        runScheduled()
        assertEquals(listOf(WebTileClose.SILENT), gotA)
        // shell stop lands first, then the tile stop
        val b = opened(revision = "r3")
        val gotB = revokes(b)
        sessions.onShellStarted()
        sessions.onShellStopped()
        sessions.visible(b, false)
        runScheduled()
        assertEquals(listOf(WebTileClose.SILENT), gotB)
    }

    @Test
    fun theShellStartingOnHomeAfterTheTileStopsStillCloses() {
        val s = opened(revision = "r3")
        val got = revokes(s)
        sessions.visible(s, false) // Recents
        sessions.onShellStarted() // the app's card within the grace: home, no sheet
        runScheduled()
        assertEquals(listOf(WebTileClose.SILENT), got)
        val t = opened(revision = "r3")
        val gotT = revokes(t)
        sessions.visible(t, false)
        sessions.onShellStarted()
        sessions.onSheetShown(true, false) // twin: the sheet is in front
        runScheduled()
        assertTrue(gotT.isEmpty())
    }

    @Test
    fun everyChangeThatLeavesALockedTileAwayLeavesACheckPending() {
        fun pending() = scheduled.any { it.first == WebTileSessions.AWAY_GRACE_MS }
        val changes: List<Pair<String, (WebTileSession) -> Unit>> = listOf(
            "tile hidden" to { s -> sessions.visible(s, false) },
            "shell started, no sheet" to { s -> sessions.visible(s, false); sessions.onShellStarted() },
            "shell stopped" to { s -> sessions.visible(s, false); dashboardInFront(); scheduled.clear(); sessions.onShellStopped() },
            "sheet hidden" to { s -> sessions.visible(s, false); dashboardInFront(); scheduled.clear(); sessions.onSheetShown(false, false) },
        )
        for ((name, change) in changes) {
            sessions.onShellStopped()
            sessions.onSheetShown(false, false)
            val s = opened(revision = "r3")
            scheduled.clear()
            change(s)
            assertTrue(pending(), "$name: an away check is pending")
            runScheduled()
            assertTrue(s.closed != null, "$name: it closes")
        }
    }

    @Test
    fun withTheLockOnNoInputForTheIntervalClosesTheTile() {
        val s = opened(revision = "r3")
        val got = revokes(s)
        now += 30_000
        sessions.input(s)
        now += 30_000
        runScheduled()
        assertTrue(got.isEmpty(), "input 30 s ago: still open")
        now += 30_000
        runScheduled()
        assertEquals(listOf(WebTileClose.ENDED), got)
    }

    @Test
    fun theIdleIntervalIsTheLastPolicyElseSixtySecondsAndOnlyWithTheLockOn() {
        sessions.onFresh(freshRead(4, TilesStatus(TilesAvailability.On("p1"), "r3")))
        sessions.notePolicy(300)
        val a = opened(revision = "r3")
        val gotA = revokes(a)
        now += 60_000
        runScheduled()
        assertTrue(gotA.isEmpty())
        now += 240_000
        runScheduled()
        assertEquals(listOf(WebTileClose.ENDED), gotA)
        sessions.notePolicy(0) // timeout_seconds || 60
        val b = opened(revision = "r3")
        val gotB = revokes(b)
        now += 60_000
        runScheduled()
        assertEquals(listOf(WebTileClose.ENDED), gotB)
        val off = opened(revision = "off", deviceLock = false)
        val gotOff = revokes(off)
        now += 3_600_000
        runScheduled()
        assertTrue(gotOff.isEmpty(), "with both locks off there is no idle close")
        assertNull(off.idleMs)
    }

    @Test
    fun loadingIsNotIdleTheCloseArmsAtMount() {
        val s = sessions.open(req(revision = "r3")) { results += it }
        now += 600_000 // a slow package over a slow relay
        assertTrue(scheduled.none { it.first == 60_000L }, "nothing armed while opening")
        drain()
        val attached = assertNotNull(sessions.attach(s.token))
        assertNull(sessions.visible(attached, true))
        assertIs<WebTileOpenAnswer.Payload>(sessions.awaitOpen(attached))
        sessions.viewStatus(attached, WebTileViewStatus.Mounted)
        assertNull(attached.closed)
        val got = revokes(attached)
        now += 60_000
        runScheduled()
        assertEquals(listOf(WebTileClose.ENDED), got, "60 s after mount")
    }

    @Test
    fun workingInTheHandOffSheetKeepsTheTileFromIdlingOut() {
        val s = opened(revision = "r3")
        val got = revokes(s)
        sessions.action(s, WebTileAction.MANAGE)
        dashboardInFront()
        sessions.visible(s, false)
        now += 50_000
        sessions.sheetInput()
        now += 50_000
        runScheduled()
        assertTrue(got.isEmpty(), "sheet input 50 s ago")
        sessions.onSheetClosed(reveal = true)
        sessions.onSheetShown(false, false)
        assertNull(sessions.visible(s, true), "brought back")
        sessions.onShellStopped()
        now += 10_000
        runScheduled()
        assertEquals(listOf(WebTileClose.ENDED), got, "60 s after the last input anywhere in the journal view")
    }

    @Test
    fun sheetInputCountsOnlyWhileTheSheetHoldsAHiddenTile() {
        val s = opened(revision = "r3")
        sessions.onShellStarted() // home, no sheet
        val before = s.lastInput
        now += 5_000
        sessions.sheetInput()
        assertEquals(before, s.lastInput, "home")
        sessions.onSheetShown(true, false)
        sessions.sheetInput()
        assertEquals(before, s.lastInput, "the tile is still in front")
        sessions.visible(s, false)
        sessions.sheetInput()
        assertEquals(now, s.lastInput, "the sheet holds the hidden tile")
    }

    @Test
    fun aPolicySeenAtAnotherRevisionDoesNotSetTheInterval() {
        sessions.onFresh(freshRead(4, TilesStatus(TilesAvailability.On("p1"), "r3")))
        sessions.notePolicy(900)
        val s = opened(revision = "r4", seq = 6) // the timeout changed since: a new revision
        assertEquals(60_000L, s.idleMs)
        sessions.notePolicy(900) // seen at r4 now
        val t = opened(revision = "r4", seq = 7)
        assertEquals(900_000L, t.idleMs)
    }

    @Test
    fun theDeviceLockAloneIsAlwaysThreeHundredSeconds() {
        sessions.onFresh(freshRead(4, TilesStatus(TilesAvailability.On("p1"), "r3")))
        sessions.notePolicy(60) // a PIN policy seen earlier doesn't carry over
        val s = opened(revision = "off", deviceLock = true)
        assertEquals(300_000L, s.idleMs)
    }

    @Test
    fun theDeviceLockAloneArmsTheIdleClose() {
        val s = opened(revision = "off", deviceLock = true) // no policy seen: still 300 s
        val got = revokes(s)
        now += 299_000
        runScheduled()
        assertTrue(got.isEmpty())
        now += 1_000
        runScheduled()
        assertEquals(listOf(WebTileClose.ENDED), got)
    }

    @Test
    fun homeWithoutTheSheetDoesNotKeepALockedTile() {
        val s = opened(revision = "r3")
        val got = revokes(s)
        sessions.onShellStarted() // a swipe to home: the shell, no sheet
        sessions.visible(s, false)
        runScheduled()
        assertEquals(listOf(WebTileClose.SILENT), got, "home alone doesn't keep the dashboard admitted either")
    }

    @Test
    fun aChangeInsideTheGraceKeepsTheTile() {
        val s = opened(revision = "r3")
        val got = revokes(s)
        sessions.visible(s, false)
        dashboardInFront() // the hand-off's shell start reports after the tile stop
        runScheduled()
        assertTrue(got.isEmpty())
        sessions.onShellStopped()
        assertNull(sessions.visible(s, true), "brought back: the tile's start lands after the shell's stop")
        runScheduled()
        assertTrue(got.isEmpty())
        assertNotNull(sessions.attach(s.token))
    }

    @Test
    fun aNewSessionCountsAsVisibleUntilItsViewAttaches() {
        dashboardInFront()
        val s = sessions.open(req(revision = "r3")) { results += it }
        drain()
        val got = revokes(s)
        sessions.onShellStopped() // the tile covers the shell before :tile has attached
        runAway()
        assertTrue(got.isEmpty(), "a cold :tile start isn't away")
        assertNotNull(sessions.attach(s.token))
        assertNull(sessions.visible(s, true))
        sessions.visible(s, false)
        runAway()
        assertEquals(listOf(WebTileClose.SILENT), got)
    }

    @Test
    fun aViewThatAttachesStoppedReportsHiddenAndTheLockedTileCloses() {
        val s = sessions.open(req(revision = "r3")) { results += it }
        drain()
        val got = revokes(s)
        // The owner pressed Home during a cold start: the view attaches already stopped and says so.
        val attached = assertNotNull(sessions.attach(s.token))
        assertNull(sessions.visible(attached, false))
        runAway()
        assertEquals(listOf(WebTileClose.SILENT), got)
        assertEquals(WebTileClose.SILENT, sessions.visible(attached, true), "coming back through Recents reveals nothing")
    }

    @Test
    fun aMountedTileWhoseOnlyReportWasHiddenIsNotVisible() {
        val s = sessions.open(req(revision = "off")) { results += it }
        drain()
        val attached = assertNotNull(sessions.attach(s.token))
        assertNull(sessions.visible(attached, false))
        assertIs<WebTileOpenAnswer.Payload>(sessions.awaitOpen(attached))
        sessions.viewStatus(attached, WebTileViewStatus.Mounted)
        assertFalse(attached.visible)
        assertEquals(false, visibleCalls.last(), "the poll stays off")
        val locked = sessions.open(req(revision = "r3")) { results += it }
        drain()
        val got = revokes(locked)
        val l = assertNotNull(sessions.attach(locked.token))
        assertNull(sessions.visible(l, false))
        assertIs<WebTileOpenAnswer.Payload>(sessions.awaitOpen(l))
        sessions.viewStatus(l, WebTileViewStatus.Mounted)
        runAway()
        assertEquals(listOf(WebTileClose.SILENT), got, "lock item 5 applies to it")
    }

    @Test
    fun aCloseFromTheViewWhileOpeningAnswersTheCallbackOnce() {
        val mine = mutableListOf<WebTileOpenResult>()
        val s = sessions.open(req(revision = "off")) { mine += it }
        val attached = assertNotNull(sessions.attach(s.token))
        sessions.closeFromView(attached) // back while loading
        drain()
        sessions.closeFromView(attached)
        assertEquals(1, mine.size)
        assertIs<WebTileOpenAnswer.Closed>(sessions.awaitOpen(attached, timeoutMs = 0))
    }

    @Test
    fun aHandOffKeepsTheTileAndClosingTheSheetBringsItBack() {
        val s = opened(revision = "r3")
        val got = revokes(s)
        sessions.action(s, WebTileAction.MANAGE)
        assertEquals(listOf(WebTileSessions.MANAGE_PATH), journalOpens)
        dashboardInFront()
        sessions.visible(s, false)
        runScheduled()
        assertTrue(got.isEmpty(), "the sheet is in front")
        sessions.onSheetClosed(reveal = true)
        sessions.onSheetShown(false, false)
        assertEquals(s.token, started.last(), "closing the sheet brings the tile back")
        sessions.onShellStopped()
        runScheduled()
        assertEquals(listOf(WebTileClose.SILENT), got, "the bring-back never landed and the app left")
    }

    @Test
    fun aCoveredSheetClosedDoesNotBringTheTileBack() {
        val s = opened(revision = "r3")
        sessions.action(s, WebTileAction.MANAGE)
        dashboardInFront()
        sessions.visible(s, false)
        val before = started.size
        sessions.onSheetClosed(reveal = false) // the page's PIN cover is up
        sessions.onSheetShown(false, false)
        assertEquals(before, started.size)
        runAway()
        assertEquals(WebTileClose.SILENT, s.closed)
    }

    @Test
    fun aHandedOffTileThatClosedWithANoticeComesForwardToShowIt() {
        val s = opened(revision = "r3")
        sessions.action(s, WebTileAction.MANAGE)
        dashboardInFront()
        sessions.visible(s, false)
        now += 60_000
        runScheduled() // no input anywhere: the idle close, with its notice
        assertEquals(WebTileClose.ENDED, s.closed)
        val before = started.size
        sessions.onSheetClosed(reveal = false) // even under a cover: the view holds only the notice
        assertEquals(s.token, started.last())
        assertEquals(before + 1, started.size)
        val refused = assertIs<WebTileAttach.Refused>(sessions.attachOrWhy(s.token))
        assertEquals(WebTileClose.ENDED, refused.close)
    }

    @Test
    fun aHandedOffTileThatClosedSilentlyStaysClosed() {
        val s = opened(revision = "r3")
        sessions.action(s, WebTileAction.MANAGE)
        dashboardInFront()
        sessions.visible(s, false)
        sessions.onLock()
        val before = started.size
        sessions.onSheetClosed(reveal = true)
        assertEquals(before, started.size)
    }

    @Test
    fun aSheetNotFromAHandOffBringsNothing() {
        val s = opened(revision = "r3")
        dashboardInFront()
        sessions.visible(s, false) // the owner went to the sheet another way
        val before = started.size
        sessions.onSheetClosed(reveal = true)
        assertEquals(before, started.size)
    }

    @Test
    fun recentsDoesNotRevealATileHiddenBehindACoveredSheet() {
        val s = opened(revision = "r3")
        sessions.action(s, WebTileAction.MANAGE)
        dashboardInFront()
        sessions.visible(s, false)
        sessions.onSheetShown(true, true) // the page's lock now: still shown, now covered
        assertEquals(WebTileClose.SILENT, sessions.visible(s, true), "Recents to the tile")
        assertEquals(WebTileClose.SILENT, s.closed)
    }

    @Test
    fun recentsRevealsAnUnlockedTileWhateverTheSheetLastReported() {
        val s = opened() // no lock at all
        assertTrue(!s.request.locked)
        sessions.action(s, WebTileAction.MANAGE)
        dashboardInFront()
        sessions.onSheetShown(true, true) // a sheet that closed before its page reported reads covered
        sessions.visible(s, false)
        assertNull(sessions.visible(s, true), "Recents to an unlocked tile")
        assertNull(s.closed)
    }

    @Test
    fun tileInputWhileTheViewIsHiddenDoesNotCount() {
        val s = opened(revision = "r3")
        val got = revokes(s)
        sessions.visible(s, false)
        sessions.onSheetShown(true, false)
        dashboardInFront()
        now += 50_000
        sessions.input(s) // only a compromised tile process could send this while hidden
        assertEquals(0, inputs)
        now += 15_000
        runScheduled()
        assertEquals(listOf(WebTileClose.ENDED), got)
    }

    @Test
    fun recentsRevealsATileHiddenBehindAnUncoveredSheet() {
        val s = opened(revision = "r3")
        sessions.action(s, WebTileAction.MANAGE)
        dashboardInFront()
        sessions.visible(s, false)
        assertNull(sessions.visible(s, true))
        assertNull(s.closed)
    }

    @Test
    fun aTileThatHidesBehindAnAlreadyCoveredSheetComesBackOnlyThroughTheUnlock() {
        val s = opened(revision = "r3")
        sessions.action(s, WebTileAction.MANAGE)
        sessions.onShellStarted()
        sessions.onSheetShown(true, true) // the hand-off landed covered, its prompt up
        sessions.visible(s, false)
        assertEquals(WebTileClose.SILENT, sessions.visible(s, true))
        val t = opened(revision = "r3", seq = 6)
        t.handedOff = false
        sessions.onSheetShown(true, true)
        sessions.visible(t, false)
        sessions.onSheetShown(true, false) // unlocked
        assertNull(sessions.visible(t, true))
    }

    @Test
    fun closingACoveredSheetThenRecentsWithinTheGraceDoesNotReveal() {
        val s = opened(revision = "r3")
        sessions.action(s, WebTileAction.MANAGE)
        dashboardInFront()
        sessions.visible(s, false)
        sessions.onSheetShown(false, true) // closed under the cover
        assertEquals(WebTileClose.SILENT, sessions.visible(s, true))
    }

    @Test
    fun aNewTilesFirstAttachIsNeverRefusedByTheSheetsCover() {
        sessions.onShellStarted()
        sessions.onSheetShown(false, true) // a covered sheet in front, a link opens a tile
        val s = sessions.open(req(revision = "r3", deviceLock = true)) { results += it }
        drain()
        val attached = assertNotNull(sessions.attach(s.token))
        sessions.onSheetShown(false, true)
        assertNull(sessions.visible(attached, true))
    }

    @Test
    fun aRecordLinkFromAHiddenTileHandsNothingOff() {
        val s = opened(revision = "off")
        sessions.visible(s, false)
        dataReply = { _, _ ->
            ok("""{"tile_reply":{"id":"r","ok":true},"host_action":{"kind":"open_record","target_kind":"recording","dashboard_path":"/app/calendar/20261207"}}""")
        }
        assertNotNull(sessions.relay(s, """{"id":"r","op":"host.openRecord"}"""))
        assertTrue(journalOpens.isEmpty())
    }

    @Test
    fun refusalsCarryHowTheSessionClosed() {
        val first = opened()
        val second = sessions.open(req()) { results += it }
        assertEquals(WebTileAttach.Refused(WebTileClose.SUPERSEDED), sessions.attachOrWhy(first.token))
        assertEquals(WebTileClose.SUPERSEDED, sessions.visible(first, true))
        assertEquals(WebTileOpenAnswer.Closed(WebTileClose.SUPERSEDED), sessions.awaitOpen(first, timeoutMs = 0))
        drain()
        runScheduled() // the watchdog: no mount
        assertEquals(WebTileClose.FAILED, sessions.visible(second, true))
        assertEquals(WebTileAttach.Refused(WebTileClose.FAILED), sessions.attachOrWhy(second.token))
        assertEquals(WebTileAttach.Refused(WebTileClose.SILENT), sessions.attachOrWhy("unknown"))
        assertNull(WebTileNotice.of(WebTileClose.SUPERSEDED))
    }

    @Test
    fun theHandOffSlotIsTakenOnceAndGoesStale() {
        val s = opened(revision = "off")
        sessions.action(s, WebTileAction.MANAGE)
        assertEquals(listOf(WebTileSessions.MANAGE_PATH), journalOpens)
        assertNull(sessions.takeHandoff(), "taken once")
        shellTakes = false
        sessions.action(s, WebTileAction.MANAGE)
        now += WebTileSessions.HANDOFF_SLOT_MS + 1
        assertNull(sessions.takeHandoff(), "a slot the shell didn't take in time is dropped")
    }

    @Test
    fun theCallbackFiresExactlyOnceOnEveryPath() {
        fun settle(s: WebTileSession) {
            drain()
            sessions.viewStatus(s, WebTileViewStatus.Mounted)
            sessions.onLock()
            sessions.closeFromView(s)
            runScheduled()
            drain()
        }
        val paths = linkedMapOf<String, (WebTileSession) -> Unit>(
            "mounted" to { s -> drain(); sessions.viewStatus(s, WebTileViewStatus.Mounted) },
            "refused" to { s -> drain(); sessions.viewStatus(s, WebTileViewStatus.Refused("android")) },
            "failed" to { s -> drain(); sessions.viewStatus(s, WebTileViewStatus.Failed("verify")) },
            "watchdog" to { s -> drain(); runScheduled() },
            "lock" to { _ -> sessions.onLock() },
            "tile death" to { s -> sessions.closeFromView(s) },
            "pairing" to { _ -> sessions.onFresh(null) },
        )
        for ((name, path) in paths) {
            results.clear()
            scheduled.clear()
            val s = sessions.open(req()) { results += it }
            path(s)
            settle(s)
            assertEquals(1, results.size, name)
        }
        results.clear()
        val first = sessions.open(req()) { results += it }
        val second = sessions.open(req()) { results += it }
        assertEquals(listOf<WebTileOpenResult>(WebTileOpenResult.Unavailable("busy")), results, "a supersede")
        settle(first)
        settle(second)
        assertEquals(2, results.size)
    }

    @Test
    fun theSessionLimitShowsItsOwnBusyNotice() {
        openReply = { HttpResponse(429, emptyMap(), """{"reason_code":"session_limit"}""".encodeToByteArray()) }
        val s = sessions.open(req()) { results += it }
        drain()
        assertEquals(WebTileOpenResult.Unavailable("busy"), results.single())
        assertEquals(WebTileOpenAnswer.Closed(WebTileClose.BUSY), sessions.awaitOpen(s, timeoutMs = 0))
        assertEquals(WebTileNotice.BUSY, WebTileNotice.of(WebTileClose.BUSY))
        openReply = { HttpResponse(503, emptyMap(), """{"reason_code":"store_unavailable"}""".encodeToByteArray()) }
        val t = sessions.open(req()) { results += it }
        drain()
        assertEquals(WebTileOpenAnswer.Closed(WebTileClose.FAILED), sessions.awaitOpen(t, timeoutMs = 0), "other busy causes keep 'didn't open'")
    }

    @Test
    fun aClosedSessionAnswersNotVisible() {
        val s = opened()
        sessions.onLock()
        assertEquals(WebTileClose.SILENT, sessions.visible(s, true))
    }

    @Test
    fun aPairingChangeCloses() {
        val s = opened()
        val got = revokes(s)
        sessions.onFresh(null)
        assertEquals(listOf(WebTileClose.SILENT), got)
        drain()
        assertTrue(liveSessions.isEmpty())
    }

    @Test
    fun visibleDrivesThePollAndAsksForARead() {
        val s = opened()
        assertEquals(true, visibleCalls.last())
        assertEquals(1, refreshes)
        sessions.visible(s, false)
        assertEquals(false, visibleCalls.last())
    }

    // ---- relay ----

    @Test
    fun relayReturnsOnlyTileReplyAndHandsOffAValidRecordPath() {
        val s = opened()
        dataReply = { _, _ ->
            ok("""{"tile_reply":{"proto":"solstone.journal.tile","v":1,"id":"r2","ok":true,"result":{}},"host_action":{"kind":"open_record","target_kind":"recording","dashboard_path":"/app/transcripts/2026-12-07?stream=a#seg"}}""")
        }
        val reply = assertNotNull(sessions.relay(s, """{"proto":"solstone.journal.tile","v":1,"id":"r2","op":"host.openRecord","params":{}}"""))
        assertFalse(reply.contains("host_action"))
        assertEquals(listOf("/app/transcripts/2026-12-07?stream=a#seg"), journalOpens)
    }

    @Test
    fun queuedReportsCannotCloseOrHideANewerAttachment() {
        val s = sessions.open(req(deviceLock = true)) { results += it }
        drain()
        val first = sessions.setSink(s) { _, _ -> error("old attachment") }
        val delayed = { sessions.viewStatus(s, WebTileViewStatus.Failed("verify"), first) }
        val revoked = mutableListOf<WebTileClose>()
        val second = sessions.setSink(s) { _, reason -> revoked += reason }
        sessions.viewStatus(s, WebTileViewStatus.Mounted, first)
        assertTrue(results.isEmpty())
        sessions.visible(s, true, second)
        sessions.viewStatus(s, WebTileViewStatus.Mounted, second)
        delayed()
        sessions.viewStatus(s, WebTileViewStatus.Refused("android"), first)
        sessions.closeFromView(s, first)
        assertEquals(WebTileClose.SILENT, sessions.visible(s, false, first))
        assertTrue(s.visible)
        assertNull(sessions.resource(s, jsCid, first))
        assertIs<WebTileOpenAnswer.Closed>(sessions.awaitOpen(s, attachment = first))
        assertEquals(listOf<WebTileOpenResult>(WebTileOpenResult.Opened), results)
        val third = sessions.reload(s, second).generation
        sessions.viewStatus(s, WebTileViewStatus.Failed("renderer"), second)
        sessions.action(s, WebTileAction.MANAGE, second)
        sessions.action(s, WebTileAction.UNPIN, second)
        assertTrue(journalOpens.isEmpty() && unpins.isEmpty())
        val idle = s.lastInput
        now++
        sessions.input(s, second)
        assertEquals(idle, s.lastInput)
        assertEquals(0, inputs)
        sessions.input(s, third)
        assertEquals(now, s.lastInput)
        assertEquals(1, inputs)
        assertNotNull(sessions.relay(s, """{"id":"r1","op":"store.get"}""", third))
        sessions.onLock()
        assertEquals(listOf(WebTileClose.SILENT), revoked)
        assertNull(sessions.attach(s.token))
    }

    @Test
    fun queuedUiWorkCannotOvertakeBinderRevocationOrHostReplacement() {
        val state = WebTileRemoteState()
        assertFalse(state.allows(0))
        state.advance(WebTileReload(1))
        val old = { state.allows(1) }
        assertTrue(old())
        state.advance(WebTileReload(2))
        assertFalse(old())
        val queued = { state.allows(2) }
        assertTrue(queued())
        state.revoke(WebTileClose.SILENT) // UI thread still busy, no client cleanup yet
        assertFalse(queued())
        assertFalse(state.advance(WebTileReload(3)))
        assertFalse(state.allows(3))
        val replacement = WebTileRemoteState()
        assertTrue(replacement.advance(WebTileReload(1)))
        assertTrue(replacement.allows(1))
    }

    @Test
    fun aRejectedReloadCarriesTheLockReasonBeforeTheOneWayRevoke() {
        val s = opened()
        val remote = WebTileRemoteState()
        var pending: WebTileClose? = null
        val initial = sessions.setSink(s) { _, reason -> pending = reason }
        remote.advance(WebTileReload(initial))
        sessions.onLock()
        assertFalse(remote.advance(sessions.reload(s, initial)))
        assertEquals(WebTileClose.SILENT, remote.terminal)
        assertNull(WebTileNotice.of(remote.terminal!!))
        assertEquals(WebTileClose.SILENT, remote.revoke(assertNotNull(pending)))
        val next = opened()
        val live = WebTileRemoteState()
        val generation = sessions.setSink(next) { _, _ -> }
        assertTrue(live.advance(sessions.reload(next, generation)))
        assertNull(live.terminal)
        sessions.viewStatus(next, WebTileViewStatus.Failed("mount"), live.generation)
        assertEquals(WebTileClose.FAILED, next.closed)
    }

    @Test
    fun activityLifecycleReportsRemainValidAcrossMenuReload() {
        val s = opened()
        val activity = sessions.setSink(s) { _, _ -> }
        assertTrue(sessions.reload(s, activity).generation > activity)
        assertNull(sessions.visible(s, false, activity))
        assertFalse(s.visible)
        sessions.closeFromView(s, activity)
        assertNull(sessions.attach(s.token))
    }

    @Test
    fun reloadRetiresHeldAndQueuedRecordRequestsAndUntakenPaths() {
        val s = opened()
        val first = sessions.setSink(s) { _, _ -> }
        val request = """{"id":"r","op":"host.openRecord"}"""
        val response = ok("""{"tile_reply":{"id":"r","ok":true},"host_action":{"kind":"open_record","target_kind":"recording","dashboard_path":"/app/calendar/20261207"}}""")
        var second = 0L
        dataReply = { _, _ ->
            second = sessions.reload(s, first).generation // the response is still in flight
            response
        }
        assertNull(sessions.relay(s, request, first))
        assertTrue(second > first)
        val sent = requests.size
        assertNull(sessions.relay(s, request, first))
        assertEquals(sent, requests.size, "an old client's queued read never starts")
        assertTrue(journalOpens.isEmpty())
        assertNull(sessions.takeHandoff())
        shellTakes = false
        dataReply = { _, _ -> response }
        assertNotNull(sessions.relay(s, request, second))
        val third = sessions.reload(s, second).generation
        assertNull(sessions.takeHandoff())
        assertEquals(0L, sessions.reload(s, second).generation)
        val reply = assertNotNull(sessions.relay(s, request, third))
        assertFalse(reply.contains("host_action"))
        assertEquals("/app/calendar/20261207", sessions.takeHandoff())
        assertNull(sessions.takeHandoff())
    }

    @Test
    fun relayErrorsKeepTheTileOpen() {
        val s = opened()
        val got = revokes(s)
        dataReply = { _, _ -> HttpResponse(503, emptyMap(), """{"reason_code":"store_unavailable"}""".encodeToByteArray()) }
        val reply = parseJson(assertNotNull(sessions.relay(s, """{"id":"r5","op":"store.get"}"""))) as Map<*, *>
        assertEquals("temporary_failure", (reply["error"] as Map<*, *>)["code"])
        assertEquals("r5", reply["id"])
        down = true
        assertNotNull(sessions.relay(s, """{"id":"r6","op":"store.get"}"""))
        assertTrue(got.isEmpty())
        assertNotNull(sessions.attach(s.token))
    }

    private fun expectTemporary(s: WebTileSession, message: String) {
        val reply = parseJson(assertNotNull(sessions.relay(s, message))) as Map<*, *>
        assertEquals((parseJson(message) as Map<*, *>)["id"], reply["id"])
        assertEquals("temporary_failure", (reply["error"] as Map<*, *>)["code"])
        assertNotNull(sessions.attach(s.token))
    }

    private fun disconnected(): WebTileSession {
        val s = opened()
        down = true
        expectTemporary(s, """{"id":"lost","op":"store.get"}""")
        down = false
        requests.clear()
        return s
    }

    @Test
    fun aLostWriteReplyNeverReplaysAndANewReadUsesAFreshClient() {
        val s = opened()
        val write = """{"id":"write","op":"store.set","params":{"key":"k","value":1}}"""
        var accepted = 0
        dataReply = { _, _ ->
            accepted++
            down = true
            throw IOException("lost response")
        }
        expectTemporary(s, write)
        assertEquals(1, accepted)
        assertEquals(listOf(1 to write), attempts)
        expectTemporary(s, """{"id":"offline"}""")
        down = false
        requests.clear()
        dataReply = { sid, _ -> ok("""{"tile_reply":{"ok":true,"from":"$sid"}}""") }
        val reply = parseJson(assertNotNull(sessions.relay(s, read))) as Map<*, *>
        assertEquals("s1", reply["from"])
        assertEquals(listOf(write, read), attempts.map { it.second })
        assertTrue(attempts.last().first > 1)
        assertTrue(1 in clientsClosed)
        assertEquals(listOf("GET /api/system/status", "GET /app/tiles/api/tiles/$tileId/package",
            "POST /app/tiles/api/sessions/s1/data"), requests)
        assertEquals(1, openCount)
        assertEquals(listOf(s.token), started)
    }

    @Test
    fun uncertainRecoveryNeverLeavesAnUncheckedClient() {
        val s = disconnected()
        val goodStatus = statusReply
        val goodPackage = packageReply
        statusReply = { HttpResponse(503, emptyMap(), ByteArray(0)) }
        expectTemporary(s, read)
        statusReply = goodStatus
        packageReply = { ok("{}") }
        expectTemporary(s, read)
        assertEquals(1, attempts.size)
        packageReply = goodPackage
        assertNotNull(sessions.relay(s, read))
        assertEquals(3, requests.count { it == "GET /api/system/status" })
        assertEquals(2, attempts.size)
    }

    @Test
    fun appLockDuringRecoveryClosesSilentlyBeforeAnyData() {
        val s = disconnected()
        val got = revokes(s)
        val before = sessions.lockEpoch
        val good = packageReply
        packageReply = {
            sessions.onLock()
            good()
        }
        assertNull(sessions.relay(s, read))
        assertEquals(before + 1, sessions.lockEpoch)
        assertEquals(listOf(WebTileClose.SILENT), got)
        assertNull(sessions.attach(s.token))
        assertEquals(1, attempts.size)
        assertTrue(2 in clientsClosed)
        drain()
        assertTrue(liveSessions.isEmpty())
    }

    @Test
    fun recoveryAndCleanupCannotFollowAReplacementPairingBeforeNotification() {
        val s = disconnected()
        val got = revokes(s)
        authorized = pairing.copy(clientCertFingerprint = "another-cert")
        assertNull(sessions.relay(s, read))
        assertEquals(listOf(WebTileClose.SILENT), got)
        drain()
        assertEquals(1, clientSerial)
        assertEquals(1, attempts.size)
        assertTrue(requests.isEmpty())
    }

    @Test
    fun recoveryRejectsRemovalRefusalAndPackageSwap() {
        for (code in listOf(404, 403, 200)) {
            packageReply = { ok(descriptorJson()) }
            val s = disconnected()
            val got = revokes(s)
            val before = attempts.size
            packageReply = {
                if (code == 200) {
                    manifest = "replacement".encodeToByteArray()
                    ok(descriptorJson())
                } else HttpResponse(code, emptyMap(), """{"reason_code":"tile_not_found"}""".encodeToByteArray())
            }
            assertNull(sessions.relay(s, read))
            assertEquals(before, attempts.size)
            assertEquals(if (code == 403) WebTileClose.SILENT else WebTileClose.ENDED, got.single())
            assertNull(sessions.attach(s.token))
        }
    }

    @Test
    fun hidingOrReloadingDuringRecoveryWithholdsTheCall() {
        val s = disconnected()
        val good = packageReply
        packageReply = { sessions.visible(s, false); good() }
        expectTemporary(s, read)
        expectTemporary(s, read)
        sessions.visible(s, true)
        packageReply = { sessions.reload(s, s.hostGeneration); good() }
        assertNull(sessions.relay(s, read))
        assertEquals(1, attempts.size)
        packageReply = good
        assertNotNull(sessions.relay(s, read))
        assertEquals(2, attempts.size)
        assertTrue(journalOpens.isEmpty())
    }

    @Test
    fun hidingDuringTheFirstRecoveredPostDiscardsTheLoanBeforeAnotherCall() {
        val normal = dataReply
        val expired = HttpResponse(404, emptyMap(), """{"reason_code":"session_not_found"}""".encodeToByteArray())
        for (response in listOf(ok("""{"tile_reply":{"ok":true}}"""), expired)) {
            val s = disconnected()
            val before = attempts.size
            val opens = openCount
            dataReply = { _, _ -> sessions.visible(s, false); response }
            expectTemporary(s, read)
            assertTrue(attempts.last().first in clientsClosed)
            expectTemporary(s, read)
            assertEquals(before + 1, attempts.size)
            assertEquals(opens, openCount)
            assertTrue(journalOpens.isEmpty())
            sessions.visible(s, true)
            dataReply = normal
            assertNotNull(sessions.relay(s, read))
            assertEquals(before + 2, attempts.size)
        }
    }

    @Test
    fun aChangedLockDuringRecoveryRevokesAPendingUnlock() {
        val s = opened(revision = "A")
        down = true
        expectTemporary(s, read)
        down = false
        val pending = DeferredUnlock()
        pending.launch()
        assertTrue(pending.gate.mayPrompt(pending.attempt))
        statusReply = { ok("""{"capabilities":["tiles"],"tiles_pins_rev":"p","dashboard_lock_revision":"B"}""") }
        assertNull(sessions.relay(s, read))
        assertFalse(pending.gate.mayPrompt(pending.attempt))
        assertEquals(WebTileClose.SILENT, s.closed)
        assertEquals(1, attempts.size)
    }

    @Test
    fun idleExpiryReopensOnceAndQueuedReadsUseTheNewSession() {
        val s = opened()
        val got = revokes(s)
        dataReply = { sid, _ ->
            if (sid in liveSessions && sid != "s1") ok("""{"tile_reply":{"id":"x","ok":true,"from":"$sid"}}""")
            else HttpResponse(404, emptyMap(), """{"reason_code":"session_not_found"}""".encodeToByteArray())
        }
        liveSessions.remove("s1")
        val first = parseJson(assertNotNull(sessions.relay(s, """{"id":"a"}"""))) as Map<*, *>
        assertEquals("s2", first["from"])
        val second = parseJson(assertNotNull(sessions.relay(s, """{"id":"b"}"""))) as Map<*, *>
        assertEquals("s2", second["from"])
        assertEquals(2, openCount, "exactly one reopen")
        assertTrue(got.isEmpty())
    }

    private inner class DeferredUnlock : WebTileLaunchPort {
        val gate = WebTileUnlockGate()
        var attempt = 0L
        val answers = mutableListOf<WebTileOpenResult>()
        val opener = WebTileOpener(this)
        fun launch() = opener.open(WebTileEntry.LINK, tileId) { answers += it }
        override fun platformShortfall(): String? = null
        override fun checkNow(done: (TilesFresh?) -> Unit) {
            val fresh = freshRead(10L, TilesStatus(TilesAvailability.On("p"), "A"))
            sessions.onFresh(fresh)
            done(fresh)
        }
        override fun lockEpoch() = sessions.lockEpoch
        override fun epochAfterRead(start: Long, fresh: TilesFresh?) = sessions.epochAfterRead(start, fresh)
        override fun deviceLock() = true
        override fun confirmUnlock(valid: () -> Boolean, done: (Boolean) -> Unit) {
            attempt = gate.begin(done, valid)
        }
        override fun openPinPath() = error("unexpected PIN")
        override fun showNotice(notice: WebTileNotice) = error("unexpected notice")
        override fun begin(request: WebTileOpenRequest, result: (WebTileOpenResult) -> Unit) {
            sessions.open(request, result)
        }
        override fun dashboardAdmitted() = false
        override fun tilesSeenOn() = true
        override fun post(task: () -> Unit) = task()
        override fun postDelayed(delayMs: Long, task: () -> Unit) = Unit
    }

    @Test
    fun deferredChallengesCheckAuthorityBeforePromptAndCredentialFallback() {
        val pending = DeferredUnlock()
        fun refused(revoke: () -> Unit) {
            pending.launch()
            val id = pending.attempt
            val before = pending.answers.size
            revoke()
            assertFalse(pending.gate.mayPrompt(id))
            assertFalse(pending.gate.mayPrompt(id))
            pending.gate.complete(id, true)
            assertEquals(WebTileOpenResult.Unavailable("not_available"), pending.answers.drop(before).single())
            assertTrue(started.isEmpty())
        }
        refused { sessions.onLock() }
        refused { sessions.onFresh(freshRead(11L, TilesStatus(TilesAvailability.On("p"), "B"))) }
        refused {
            assertTrue(pending.gate.mayPrompt(pending.attempt))
            sessions.onFresh(null) // before the credential fallback
        }
        pending.launch()
        val stale = pending.attempt
        pending.launch()
        assertFalse(pending.gate.mayPrompt(stale))
        assertTrue(pending.gate.mayPrompt(pending.attempt))
        pending.gate.complete(pending.attempt, true)
        assertEquals(1, started.size)
    }

    @Test
    fun idleStatusRevokesAConcurrentUnlockBeforeFetchingAnyDescriptor() {
        val gone = HttpResponse(404, emptyMap(), """{"reason_code":"session_not_found"}""".encodeToByteArray())
        dataReply = { _, _ -> gone }
        for (reply in listOf(
            """{"capabilities":["tiles"],"tiles_pins_rev":"p","dashboard_lock_revision":"B"}""",
            """{"capabilities":["tiles"],"tiles_pins_rev":"p"}""",
            """{"capabilities":[],"dashboard_lock_revision":"A"}""",
        )) {
            val s = opened(revision = "A")
            val pending = DeferredUnlock()
            pending.launch()
            assertTrue(pending.gate.mayPrompt(pending.attempt))
            val before = started.size
            statusReply = { ok(reply) }
            val packages = requests.count { it.endsWith("/package") }
            assertNull(sessions.relay(s, """{"id":"a"}"""))
            assertEquals(packages, requests.count { it.endsWith("/package") })
            assertEquals(WebTileClose.SILENT, s.closed)
            pending.gate.complete(pending.attempt, true)
            assertEquals(WebTileOpenResult.Unavailable("not_available"), pending.answers.single())
            assertEquals(before, started.size)
        }
    }

    @Test
    fun unchangedOrSupersededIdleReadsLeaveTheNextOpeningAlone() {
        val gone = HttpResponse(404, emptyMap(), """{"reason_code":"session_not_found"}""".encodeToByteArray())
        dataReply = { _, _ -> gone }
        for (supersede in listOf(false, true)) {
            val s = opened(revision = "A")
            val pending = DeferredUnlock()
            statusReply = {
                if (supersede) {
                    opened(revision = "A")
                    pending.launch()
                    ok("""{"capabilities":[]}""")
                } else {
                    pending.launch()
                    ok("""{"capabilities":["tiles"],"tiles_pins_rev":"p","dashboard_lock_revision":"A"}""")
                }
            }
            assertNull(sessions.relay(s, """{"id":"a"}"""))
            val before = started.size
            assertTrue(pending.gate.mayPrompt(pending.attempt))
            pending.gate.complete(pending.attempt, true)
            assertEquals(before + 1, started.size)
        }
    }

    @Test
    fun idleCheckClosesWhenTheLockOrPackageMoved() {
        val gone = HttpResponse(404, emptyMap(), """{"reason_code":"session_not_found"}""".encodeToByteArray())
        dataReply = { sid, _ -> liveSessions -= sid; gone }

        val a = opened(revision = "off")
        val gotA = revokes(a)
        statusReply = { ok("""{"capabilities":["tiles"],"tiles_pins_rev":"p1","dashboard_lock_revision":"r2"}""") }
        assertNull(sessions.relay(a, """{"id":"1"}"""))
        assertEquals(listOf(WebTileClose.SILENT), gotA)

        statusReply = { ok("""{"capabilities":["tiles"],"tiles_pins_rev":"p1","dashboard_lock_revision":"off"}""") }
        val b = opened(revision = "off")
        val gotB = revokes(b)
        packageReply = { HttpResponse(404, emptyMap(), """{"reason_code":"tile_not_found"}""".encodeToByteArray()) }
        assertNull(sessions.relay(b, """{"id":"2"}"""))
        assertEquals(listOf(WebTileClose.ENDED), gotB)

        packageReply = { ok(descriptorJson()) }
        val c = opened(revision = "off")
        val gotC = revokes(c)
        statusReply = { HttpResponse(502, emptyMap(), ByteArray(0)) }
        assertNull(sessions.relay(c, """{"id":"3"}"""))
        assertEquals(listOf(WebTileClose.ENDED), gotC)

        statusReply = { ok("""{"capabilities":["tiles"],"tiles_pins_rev":"p1","dashboard_lock_revision":"off"}""") }
        val d = opened(revision = "off")
        val gotD = revokes(d)
        assertNull(sessions.relay(d, """{"id":"4"}"""), "the retried read gets session_not_found again")
        assertEquals(listOf(WebTileClose.ENDED), gotD)
        drain()
        assertTrue(liveSessions.isEmpty(), "$liveSessions")
    }

    @Test
    fun aLockDuringTheIdleReopenLeavesNoJournalSession() {
        val s = opened()
        dataReply = { _, _ -> HttpResponse(404, emptyMap(), """{"reason_code":"session_not_found"}""".encodeToByteArray()) }
        liveSessions.clear()
        statusReply = {
            sessions.onLock()
            ok("""{"capabilities":["tiles"],"tiles_pins_rev":"p1","dashboard_lock_revision":"off"}""")
        }
        assertNull(sessions.relay(s, """{"id":"z"}"""))
        drain()
        assertTrue(liveSessions.isEmpty(), "$liveSessions")
    }

    // ---- actions, resources, watchdog ----

    @Test
    fun unpinClosesOnSuccessAndKeepsTheTileOnFailure() {
        val s = opened()
        val got = revokes(s)
        unpinResult = TileUnpinResult.FAILED
        sessions.action(s, WebTileAction.UNPIN)
        assertTrue(got.isEmpty())
        unpinResult = TileUnpinResult.UNPINNED
        sessions.action(s, WebTileAction.UNPIN)
        assertEquals(listOf(WebTileClose.SILENT), got)
        assertEquals(listOf(tileId, tileId), unpins)
    }

    @Test
    fun resourcesAreOnlyThisSessionsCidsWhileOpen() {
        val s = opened()
        assertNotNull(sessions.resource(s, jsCid))
        assertNotNull(sessions.resource(s, manifestCid))
        File(dir, "bafkreiotherotherotherotherotherotherotherotherotherother").writeBytes(byteArrayOf(1))
        assertNull(sessions.resource(s, "bafkreiotherotherotherotherotherotherotherotherotherother"))
        sessions.closeFromView(s)
        assertNull(sessions.resource(s, jsCid))
    }

    @Test
    fun theWatchdogFailsAViewThatNeverMounts() {
        val s = sessions.open(req()) { results += it }
        drain()
        val got = revokes(s)
        val (delay, task) = scheduled.single()
        assertEquals(WebTileSessions.MOUNT_TIMEOUT_MS, delay)
        task()
        assertEquals(listOf(WebTileClose.FAILED), got)
        assertEquals(WebTileOpenResult.Unavailable("busy"), results.single())
    }

    @Test
    fun aLateWorkerCannotTakeTheReplacementViewsLockNotification() {
        val s = opened()
        val first = WebTileViewTokens().apply { receive(s.token) }
        val lateRegistration = { first.registerSink(s.token) { sessions.setSink(s) { _, _ -> error("old view") } } }
        first.clear() // destroyed before the Binder attach completed
        val replacement = WebTileViewTokens().apply { receive(s.token) }
        val revoked = mutableListOf<WebTileClose>()
        assertTrue(replacement.registerSink(s.token) {
            sessions.setSink(s) { _, close -> revoked += close }
        })
        sessions.viewStatus(s, WebTileViewStatus.Mounted)
        assertFalse(lateRegistration())
        sessions.onLock()
        assertEquals(listOf(WebTileClose.SILENT), revoked)
    }

    @Test
    fun theOpenUsesItsOwnPublishedStatusButNeverCrossesAnInterveningRevocation() {
        val notices = mutableListOf<WebTileNotice>()
        var pinCalls = 0
        var seq = 0L
        var status = TilesStatus(TilesAvailability.Off)
        var before: () -> Unit = {}
        var after: () -> Unit = {}
        val opener = WebTileOpener(object : WebTileLaunchPort {
            override fun platformShortfall(): String? = null
            override fun checkNow(done: (TilesFresh?) -> Unit) {
                before()
                val fresh = freshRead(++seq, status)
                sessions.onFresh(fresh)
                after()
                done(fresh)
            }
            override fun lockEpoch() = sessions.lockEpoch
            override fun epochAfterRead(start: Long, fresh: TilesFresh?) = sessions.epochAfterRead(start, fresh)
            override fun deviceLock() = false
            override fun confirmUnlock(valid: () -> Boolean, done: (Boolean) -> Unit) = error("unexpected prompt")
            override fun openPinPath(): Boolean { pinCalls++; return true }
            override fun showNotice(notice: WebTileNotice) { notices += notice }
            override fun begin(request: WebTileOpenRequest, result: (WebTileOpenResult) -> Unit) = error("unexpected open")
            override fun dashboardAdmitted() = false
            override fun tilesSeenOn() = true
            override fun post(task: () -> Unit) = task()
            override fun postDelayed(delayMs: Long, task: () -> Unit) = Unit
        })
        fun tap(entry: WebTileEntry) = opener.open(entry, tileId) { results += it }
        tap(WebTileEntry.CARD)
        tap(WebTileEntry.LINK)
        assertEquals(listOf(WebTileNotice.ENDED), notices)
        assertEquals(List<WebTileOpenResult>(2) { WebTileOpenResult.Unsupported("not_available") }, results)
        status = TilesStatus(TilesAvailability.On("p"), null)
        repeat(2) { tap(WebTileEntry.CARD) }
        assertEquals(2, pinCalls)
        before = { sessions.onLock() }
        tap(WebTileEntry.CARD)
        before = {}
        after = { sessions.onFresh(freshRead(++seq, status)) }
        tap(WebTileEntry.CARD)
        after = { sessions.onFresh(null) }
        tap(WebTileEntry.LINK)
        assertEquals(2, pinCalls)
        assertEquals(List<WebTileOpenResult>(5) { WebTileOpenResult.Unavailable("not_available") }, results.drop(2))
    }

    @Test
    fun failureAfterMountEndsTheSessionOnceAndBlocksFurtherReads() {
        val s = opened()
        val read = """{"id":"r1","op":"store.get"}"""
        assertNotNull(sessions.relay(s, read))
        val tokens = WebTileViewTokens().apply { receive(s.token) }
        val previous = Any()
        val mounted = Any()
        var failures = 0
        fun lose(host: Any) = tokens.rendererGone(host, mounted) {
            failures++
            sessions.viewStatus(s, WebTileViewStatus.Failed("renderer"))
        }
        lose(previous)
        assertEquals(0, failures)
        assertNotNull(sessions.relay(s, read))
        repeat(2) { lose(mounted) }
        assertEquals(1, failures)
        assertNull(sessions.attach(s.token))
        assertNull(sessions.relay(s, read))
        assertNull(sessions.resource(s, htmlCid))
        assertEquals(WebTileNotice.FAILED, WebTileNotice.of(assertNotNull(s.closed)))
        drain()
        assertEquals(1, requests.count { it.endsWith("/close") })
        assertEquals(WebTileOpenResult.Opened, results.single())
        assertNotNull(sessions.relay(opened(), read))
    }

    @Test
    fun aViewRefusalIsPlatformGateAndCloses() {
        val s = sessions.open(req()) { results += it }
        drain()
        sessions.viewStatus(s, WebTileViewStatus.Refused("webview"))
        assertEquals(WebTileOpenResult.Unsupported("platform_gate"), results.single())
        assertNull(sessions.attach(s.token))
        drain()
        assertTrue(liveSessions.isEmpty())
    }

    @Test
    fun txOpenAnswersPendingThenClosedOnTxClose() {
        val s = sessions.open(req()) { results += it }
        assertEquals(WebTileOpenAnswer.Pending, sessions.awaitOpen(s, timeoutMs = 0))
        assertTrue(results.isEmpty(), "pending leaves the session open")
        assertNotNull(sessions.attach(s.token))
        sessions.closeFromView(s)
        assertEquals(WebTileOpenAnswer.Closed(WebTileClose.SILENT), sessions.awaitOpen(s, timeoutMs = 0))
        assertEquals(1, results.size)
        drain()
        assertTrue(liveSessions.isEmpty())
    }

    @Test
    fun dashboardPreMountFailuresCloseSilentlyWithoutNativeNoticeWhileDeliveringResult() {
        // 1. HTTP 403 on /package -> dashboard gets Unavailable("not_available"), tile view closes SILENT.
        packageReply = { HttpResponse(403, emptyMap(), ByteArray(0)) }
        val first = sessions.open(req().copy(fromDashboard = true)) { results += it }
        drain()
        assertEquals(WebTileOpenResult.Unavailable("not_available"), results.last())
        assertEquals(WebTileClose.SILENT, first.closed)
        assertNull(WebTileNotice.of(assertNotNull(first.closed)))

        // 2. IOException during fetch -> dashboard gets Unavailable("journal_offline"), tile view closes SILENT.
        packageReply = { ok(descriptorJson()) }
        down = true
        val second = sessions.open(req().copy(fromDashboard = true)) { results += it }
        drain()
        assertEquals(WebTileOpenResult.Unavailable("journal_offline"), results.last())
        assertEquals(WebTileClose.SILENT, second.closed)
        assertNull(WebTileNotice.of(assertNotNull(second.closed)))

        // 3. Pre-mount viewStatus(Failed) closes SILENT for dashboard opens, FAILED for card opens.
        down = false
        val third = sessions.open(req().copy(fromDashboard = true)) { results += it }
        drain()
        sessions.viewStatus(third, WebTileViewStatus.Failed("verify"))
        assertEquals(WebTileClose.SILENT, third.closed)
        assertNull(WebTileNotice.of(assertNotNull(third.closed)))

        // 4. Pre-mount watchdog timeout closes SILENT for dashboard opens.
        val fourth = sessions.open(req().copy(fromDashboard = true)) { results += it }
        drain()
        scheduled.removeAt(scheduled.lastIndex).second()
        assertEquals(WebTileClose.SILENT, fourth.closed)
        assertNull(WebTileNotice.of(assertNotNull(fourth.closed)))

        // 5. Contrast: non-dashboard card open still closes with a visible notice.
        down = true
        val card = sessions.open(req().copy(fromDashboard = false)) { results += it }
        drain()
        assertEquals(WebTileClose.OFFLINE, card.closed)
        assertEquals(WebTileNotice.OFFLINE, WebTileNotice.of(assertNotNull(card.closed)))
    }

    @Test
    fun onFreshVerifiesOpenTilePackageAndRespectsStatusCodesAndUnreadable() {
        val otherCid = TilePackage.computeCidV1(0x71, "manifest-v2".encodeToByteArray())
        val updatedJson = toJson(mapOf("tile_id" to tileId, "manifest_cid" to otherCid, "name" to "Weather", "resources" to emptyList<Any>()))

        // Before s.ready is true, onFresh does not queue a /package verify.
        val sPending = sessions.open(req().copy(statusSeq = 1L)) { results += it }
        assertFalse(sPending.ready)
        val queueBeforePending = queue.size
        sessions.onFresh(freshRead(2L, TilesStatus(TilesAvailability.On("p1"), "off")))
        assertEquals(queueBeforePending, queue.size)
        sessions.closeFromView(sPending)
        drain()

        // Benign / non-closing responses leave the session open AND increment /package each time (verifying resets).
        val sKeep = sessions.open(req().copy(statusSeq = 5L)) { results += it }
        val keepRevokes = revokes(sKeep)
        drain()
        assertTrue(sKeep.ready)
        var expectedPkgCalls = requests.count { it.endsWith("/package") }

        // Stale seq (<= statusSeq) and Unreadable skip /package entirely.
        sessions.onFresh(freshRead(5L, TilesStatus(TilesAvailability.On("p1"), "off")))
        sessions.onFresh(freshRead(6L, TilesStatus(TilesAvailability.Unreadable, "off")))
        drain()
        assertEquals(expectedPkgCalls, requests.count { it.endsWith("/package") })
        assertNull(sKeep.closed)

        var seq = 7L
        for (reply in listOf(
            ok(descriptorJson()),
            HttpResponse(503, emptyMap(), ByteArray(0)),
            HttpResponse(429, emptyMap(), ByteArray(0)),
            HttpResponse(404, emptyMap(), "not json".encodeToByteArray()),
            HttpResponse(404, emptyMap(), "{}".encodeToByteArray()),
            HttpResponse(404, emptyMap(), """{"reason_code":"invalid_state"}""".encodeToByteArray()),
            HttpResponse(409, emptyMap(), """{"reason_code":"tile_not_found"}""".encodeToByteArray()),
            ok("not json"),
            ok("""{"tile_id":"$tileId","manifest_cid":""}"""),
            ok("""{"tile_id":"tl_ffffffffffffffffffffffff","manifest_cid":"$otherCid"}"""),
        )) {
            packageReply = { reply }
            sessions.onFresh(freshRead(seq++, TilesStatus(TilesAvailability.On("p1"), "off")))
            drain()
            expectedPkgCalls += 1
            assertEquals(expectedPkgCalls, requests.count { it.endsWith("/package") })
            assertNull(sKeep.closed, "expected open for status=${reply.status}")
        }
        // IOException leaves open and resets s.verifying (proved by clientSerial advance + subsequent 404 close).
        val serialBeforeDown = clientSerial
        down = true
        sessions.onFresh(freshRead(seq++, TilesStatus(TilesAvailability.On("p1"), "off")))
        drain()
        assertEquals(serialBeforeDown + 1, clientSerial)
        assertNull(sKeep.closed)
        down = false

        // Prove s.verifying reset on sKeep by closing it with 404 tile_not_found and asserting sink notification.
        packageReply = { HttpResponse(404, emptyMap(), """{"reason_code":"tile_not_found"}""".encodeToByteArray()) }
        sessions.onFresh(freshRead(seq++, TilesStatus(TilesAvailability.On("p1"), "off")))
        drain()
        assertEquals(WebTileClose.ENDED, sKeep.closed)
        assertEquals(listOf(WebTileClose.ENDED), keepRevokes)

        // 409 invalid_state and 200 mismatched manifest_cid close with ENDED and notify sink.
        for (reply in listOf(
            HttpResponse(409, emptyMap(), """{"reason_code":"invalid_state"}""".encodeToByteArray()),
            ok(updatedJson),
        )) {
            packageReply = { ok(descriptorJson()) }
            val s = sessions.open(req().copy(statusSeq = seq++)) { results += it }
            val got = revokes(s)
            drain()
            packageReply = { reply }
            sessions.onFresh(freshRead(seq++, TilesStatus(TilesAvailability.On("p1"), "off")))
            drain()
            assertEquals(WebTileClose.ENDED, s.closed, "expected ENDED for status=${reply.status}")
            assertEquals(listOf(WebTileClose.ENDED), got)
        }

        // 403 closes SILENT (not collapsed into NOT_AVAILABLE/ENDED) and notifies sink.
        packageReply = { ok(descriptorJson()) }
        val sRefused = sessions.open(req().copy(statusSeq = seq++)) { results += it }
        val refusedGot = revokes(sRefused)
        drain()
        packageReply = { HttpResponse(403, emptyMap(), ByteArray(0)) }
        sessions.onFresh(freshRead(seq++, TilesStatus(TilesAvailability.On("p1"), "off")))
        drain()
        assertEquals(WebTileClose.SILENT, sRefused.closed)
        assertEquals(listOf(WebTileClose.SILENT), refusedGot)

        // In-flight dedup (second onFresh fired inside packageReply queues nothing),
        // and onLock() cancels the active verifyClient.
        packageReply = { ok(descriptorJson()) }
        val sDedup = sessions.open(req().copy(statusSeq = seq++)) { results += it }
        drain()
        var verifyClientClosedOnLock = false
        var queuedDuringFlight = -1
        packageReply = {
            val before = queue.size
            sessions.onFresh(freshRead(seq++, TilesStatus(TilesAvailability.On("p1"), "off")))
            queuedDuringFlight = queue.size - before
            sessions.onLock()
            verifyClientClosedOnLock = clientsClosed.contains(clientSerial)
            throw IOException("closed")
        }
        sessions.onFresh(freshRead(seq++, TilesStatus(TilesAvailability.On("p1"), "off")))
        drain()
        assertEquals(0, queuedDuringFlight)
        assertTrue(verifyClientClosedOnLock)
        assertEquals(WebTileClose.SILENT, sDedup.closed)

        // Stale non-throwing 403 after superseding with s2 does not close s2.
        packageReply = { ok(descriptorJson()) }
        val s1 = sessions.open(req().copy(statusSeq = seq++)) { results += it }
        drain()
        lateinit var s2: WebTileSession
        var s1ClientClosed = false
        packageReply = {
            val c1 = clientSerial
            packageReply = { ok(descriptorJson()) }
            s2 = sessions.open(req().copy(statusSeq = seq++)) { results += it }
            s1ClientClosed = clientsClosed.contains(c1)
            HttpResponse(403, emptyMap(), ByteArray(0))
        }
        sessions.onFresh(freshRead(seq++, TilesStatus(TilesAvailability.On("p1"), "off")))
        drain()
        assertTrue(s1ClientClosed)
        assertEquals(WebTileClose.SUPERSEDED, s1.closed)
        assertNull(s2.closed)
        assertTrue(s2.ready)

        // Renewal-in-flight (idleCheck) suppresses verify and resets s.renewing after REOPEN.
        var queuedDuringRenew = -1
        var sawSessionGone = false
        dataReply = { _, _ ->
            if (!sawSessionGone) {
                sawSessionGone = true
                HttpResponse(404, emptyMap(), """{"reason_code":"session_not_found"}""".encodeToByteArray())
            } else {
                ok("""{"tile_reply":{"proto":"solstone.journal.tile","v":1,"id":"r1","ok":true,"result":{}}}""")
            }
        }
        statusReply = {
            val before = queue.size
            sessions.onFresh(freshRead(seq++, TilesStatus(TilesAvailability.On("p1"), "off")))
            queuedDuringRenew = queue.size - before
            ok("""{"capabilities":["tiles"],"tiles_pins_rev":"p1","dashboard_lock_revision":"off"}""")
        }
        assertNotNull(sessions.relay(s2, """{"proto":"solstone.journal.tile","v":1,"id":"r1"}"""))
        assertEquals(0, queuedDuringRenew)
        // After REOPEN, verify is active again.
        packageReply = { HttpResponse(404, emptyMap(), """{"reason_code":"tile_not_found"}""".encodeToByteArray()) }
        sessions.onFresh(freshRead(seq++, TilesStatus(TilesAvailability.On("p1"), "off")))
        drain()
        assertEquals(WebTileClose.ENDED, s2.closed)
    }

    private fun ok(body: String) = HttpResponse(200, emptyMap(), body.encodeToByteArray())
}
