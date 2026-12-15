// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.content.Context
import android.webkit.WebView
import android.widget.FrameLayout
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.solstone.core.identity.PairingGeneration
import app.solstone.core.pl.HttpResponse
import app.solstone.core.pl.PlHttpClient
import app.solstone.core.pl.TilesApi
import app.solstone.core.pl.TilesAvailability
import org.json.JSONObject
import org.json.JSONTokener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Live WebView runtime proof for dynamic `window.solstoneJournalHost.types` driven by a real
 * [PhoneTilePins] store: cold start OFF -> live flip ON without reload -> reload/pageshow ->
 * SPA `/app/tiles/` recheck -> offline-after-restore admission -> flip OFF -> post-teardown no-op.
 */
@RunWith(AndroidJUnit4::class)
class JournalSheetTilesAvailabilityRuntimeTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val tileId = "tl_0123456789abcdef01234567"
    private lateinit var tempDir: File
    private lateinit var pageServer: LocalHtmlServer

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("tiles-runtime").toFile()
        pageServer = LocalHtmlServer().also { it.start() }
    }

    @After
    fun tearDown() {
        runCatching { pageServer.close() }
        tempDir.deleteRecursively()
    }

    @Test
    fun liveTileAvailabilityTracksRealPhoneTilePinsThroughReloadSpaAndOfflineRestore() {
        val pairing = PairingGeneration("journal-live", "fp-live")
        val statusMode = AtomicReference("off")
        val statusHits = AtomicInteger(0)
        val worker = Executors.newSingleThreadExecutor()
        val client = object : PlHttpClient {
            override fun request(
                method: String,
                path: String,
                headers: Map<String, String>,
                body: ByteArray?,
                maxResponseBytes: Int,
            ): HttpResponse {
                if (path == "/api/system/status") {
                    statusHits.incrementAndGet()
                    return when (statusMode.get()) {
                        "on" -> HttpResponse(
                            200,
                            emptyMap(),
                            """{"capabilities":["tiles"],"tiles_pins_rev":"rev1"}""".encodeToByteArray(),
                        )
                        "offline" -> throw IOException("journal offline")
                        else -> HttpResponse(200, emptyMap(), """{"capabilities":[]}""".encodeToByteArray())
                    }
                }
                if (path == TilesApi.PINS_PATH) {
                    return HttpResponse(
                        200,
                        mapOf("etag" to "\"rev1\""),
                        """{"pins_rev":"rev1","items":[]}""".encodeToByteArray(),
                    )
                }
                return HttpResponse(404, emptyMap(), ByteArray(0))
            }
        }
        val tilePins = PhoneTilePins(
            dir = tempDir,
            authorized = { pairing },
            open = { client },
            chipPx = 68,
            worker = worker,
            log = {},
        )
        tilePins.followPairing()
        tilePins.onConnectivityChanged(true)
        awaitUntil(5_000) { statusHits.get() >= 1 && tilePins.state.value.availability == TilesAvailability.Off }

        val openedTiles = CopyOnWriteArrayList<String>()
        val hostRef = AtomicReference<JournalImportHost<android.net.Uri>?>(null)
        val webViewRef = AtomicReference<WebView?>(null)
        val committed = AtomicBoolean(false)

        try {
            ActivityScenario.launch(PhoneShellActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    val container = FrameLayout(activity)
                    val webView = createJournalWebView(
                        context = activity,
                        origin = pageServer.origin,
                        loadTarget = pageServer.origin + "/",
                        textZoom = 100,
                        onLiveView = { webViewRef.set(it) },
                        onVisitedHistory = { _, _, _ -> },
                        onPageCommitted = { committed.set(true) },
                        onRetryableFailure = {},
                        onUnsupportedTransfer = {},
                        onUnsupportedFileSelection = {},
                        onUnsupportedNavigation = {},
                        openPicker = { _, done -> done(null) },
                        onImportHost = { hostRef.set(it) },
                        tilePinsOverride = tilePins,
                        tileOpenOverride = { id, result ->
                            openedTiles.add(id)
                            result(WebTileOpenResult.Opened)
                        },
                    )
                    container.addView(webView)
                    activity.setContentView(container)
                }

                awaitUntil(10_000) { committed.get() && evalString(webViewRef.get()!!, "typeof window.solstoneJournalHost") == "object" }
                val webView = requireNotNull(webViewRef.get())

                // 1. Starts OFF: types excludes tile.open, send(host.attach) is unsupported, direct bridge tile.open rejected.
                val initTypes = evalString(webView, "window.solstoneJournalHost.types.join(',')")
                assertFalse("initial types must exclude tile.open: $initTypes", initTypes.split(',').contains("tile.open"))
                val attachRes = evalAsyncJson(
                    webView,
                    "window.solstoneJournalHost.send({type:'host.attach', id:'h1'})",
                )
                assertEquals("unsupported", attachRes.getString("type"))
                val directDarkRes = evalAsyncJson(
                    webView,
                    """new Promise(resolve => {
                        const b = window.$JOURNAL_IMPORT_BRIDGE;
                        const prev = b.onmessage;
                        b.onmessage = e => {
                          const d = JSON.parse(e.data);
                          if (d.seq === 999) { b.onmessage = prev; resolve(d.body); return; }
                          prev(e);
                        };
                        b.postMessage(JSON.stringify({seq:999, message:{type:'tile.open', id:'d1', tileId:'$tileId'}, context:null}));
                    })""",
                )
                assertEquals("unsupported", directDarkRes.getString("type"))
                assertTrue(openedTiles.isEmpty())

                // 2. Flip ON through real PhoneTilePins: WITHOUT reload, types exposes tile.open and send() succeeds.
                val originBeforeFlip = evalString(webView, "String(performance.timeOrigin)")
                statusMode.set("on")
                tilePins.refreshForJournal()
                awaitUntil(8_000) {
                    evalString(webView, "window.solstoneJournalHost.types.join(',')").split(',').contains("tile.open")
                }
                assertEquals(originBeforeFlip, evalString(webView, "String(performance.timeOrigin)"))
                val openRes = evalAsyncJson(
                    webView,
                    "window.solstoneJournalHost.send({type:'tile.open', id:'o1', tileId:'$tileId'})",
                )
                assertEquals("tile.result", openRes.getString("type"))
                assertEquals("opened", openRes.getString("status"))
                assertEquals(listOf(tileId), openedTiles.toList())

                // 3. Reload + documentStarted/pageshow re-attach keeps the same document's reply proxy live.
                committed.set(false)
                InstrumentationRegistry.getInstrumentation().runOnMainSync { webView.reload() }
                awaitUntil(10_000) { committed.get() }
                awaitUntil(5_000) {
                    evalString(webView, "window.solstoneJournalHost.types.join(',')").split(',').contains("tile.open")
                }
                // Simulate a late onPageStarted (or BFCache detach) clearing activeReplyProxy, then
                // verify pageshow re-attaches the same JavaScriptReplyProxy and delivers live flips.
                InstrumentationRegistry.getInstrumentation().runOnMainSync {
                    hostRef.get()?.documentStarted()
                }
                statusMode.set("off")
                tilePins.refreshForJournal()
                awaitUntil(5_000) { tilePins.state.value.availability == TilesAvailability.Off }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                assertTrue(
                    "detached proxy must not receive push before pageshow re-attach",
                    evalString(webView, "window.solstoneJournalHost.types.join(',')").split(',').contains("tile.open"),
                )
                evalString(webView, "window.dispatchEvent(new Event('pageshow')); 'ok'")
                awaitUntil(5_000) {
                    !evalString(webView, "window.solstoneJournalHost.types.join(',')").split(',').contains("tile.open")
                }
                statusMode.set("on")
                tilePins.refreshForJournal()
                awaitUntil(5_000) {
                    evalString(webView, "window.solstoneJournalHost.types.join(',')").split(',').contains("tile.open")
                }

                // 4. Flip OFF -> tile.open disappears; then server turns ON and SPA pushState('/app/tiles/') triggers real recheck!
                statusMode.set("off")
                tilePins.refreshForJournal()
                awaitUntil(8_000) {
                    !evalString(webView, "window.solstoneJournalHost.types.join(',')").split(',').contains("tile.open")
                }
                statusMode.set("on")
                InstrumentationRegistry.getInstrumentation().runOnMainSync {
                    webView.evaluateJavascript("history.pushState(null, '', '/app/tiles/');", null)
                }
                awaitUntil(8_000) {
                    evalString(webView, "window.solstoneJournalHost.types.join(',')").split(',').contains("tile.open")
                }

                // 5. Post-teardown state emission is a safe no-op and does not mutate the torn-down view.
                InstrumentationRegistry.getInstrumentation().runOnMainSync {
                    hostRef.get()?.tearDown()
                }
                statusMode.set("off")
                tilePins.refreshForJournal()
                awaitUntil(5_000) { tilePins.state.value.availability == TilesAvailability.Off }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                assertTrue(
                    "torn-down bridge must not push post-teardown Off transition to WebView",
                    evalString(webView, "window.solstoneJournalHost.types.join(',')").split(',').contains("tile.open"),
                )

                // 6. Fresh PhoneTilePins restored offline from persisted pins.json admits tile.open in a live WebView.
                statusMode.set("on")
                tilePins.refreshForJournal()
                awaitUntil(5_000) { File(tempDir, "pins.json").exists() }
                statusMode.set("offline")
                val restoredPins = PhoneTilePins(
                    dir = tempDir,
                    authorized = { pairing },
                    open = { client },
                    chipPx = 68,
                    worker = worker,
                    log = {},
                )
                restoredPins.followPairing()
                restoredPins.onConnectivityChanged(false)
                assertEquals(TilesAvailability.Unknown, restoredPins.state.value.availability)
                assertTrue(restoredPins.tilesAvailable())

                val offlineCommitted = AtomicBoolean(false)
                val offlineWebRef = AtomicReference<WebView?>(null)
                val offlineHostRef = AtomicReference<JournalImportHost<android.net.Uri>?>(null)
                scenario.onActivity { activity ->
                    val container = FrameLayout(activity)
                    val offlineView = createJournalWebView(
                        context = activity,
                        origin = pageServer.origin,
                        loadTarget = pageServer.origin + "/",
                        textZoom = 100,
                        onLiveView = { offlineWebRef.set(it) },
                        onVisitedHistory = { _, _, _ -> },
                        onPageCommitted = { offlineCommitted.set(true) },
                        onRetryableFailure = {},
                        onUnsupportedTransfer = {},
                        onUnsupportedFileSelection = {},
                        onUnsupportedNavigation = {},
                        openPicker = { _, done -> done(null) },
                        onImportHost = { offlineHostRef.set(it) },
                        tilePinsOverride = restoredPins,
                        tileOpenOverride = { _, result ->
                            result(WebTileOpenResult.Unavailable("journal_offline"))
                        },
                    )
                    container.addView(offlineView)
                    activity.setContentView(container)
                }
                awaitUntil(10_000) { offlineCommitted.get() && evalString(offlineWebRef.get()!!, "typeof window.solstoneJournalHost") == "object" }
                val offlineTypes = evalString(offlineWebRef.get()!!, "window.solstoneJournalHost.types.join(',')")
                assertTrue("offline-after-restore must keep tile.open: $offlineTypes", offlineTypes.split(',').contains("tile.open"))
                val offlineReply = evalAsyncJson(
                    offlineWebRef.get()!!,
                    "window.solstoneJournalHost.send({type:'tile.open', id:'off1', tileId:'$tileId'})",
                )
                assertEquals("tile.result", offlineReply.getString("type"))
                assertEquals("unavailable", offlineReply.getString("status"))
                assertEquals("journal_offline", offlineReply.getString("reason"))
                InstrumentationRegistry.getInstrumentation().runOnMainSync {
                    offlineHostRef.get()?.tearDown()
                }
            }
        } finally {
            worker.shutdownNow()
        }
    }

    private fun evalString(webView: WebView, expr: String): String {
        val result = AtomicReference<String>("")
        val latch = CountDownLatch(1)
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            webView.evaluateJavascript(expr) { raw ->
                val decoded = runCatching { JSONTokener(raw ?: "null").nextValue() }.getOrNull()
                result.set(decoded?.toString() ?: "")
                latch.countDown()
            }
        }
        assertTrue("JS eval timed out: $expr", latch.await(5, TimeUnit.SECONDS))
        return result.get()
    }

    private fun evalAsyncJson(webView: WebView, promiseExpr: String): JSONObject {
        val slot = "__tileTestRes_${System.nanoTime()}"
        evalString(
            webView,
            """(async () => {
                window.$slot = null;
                try {
                  const value = await ($promiseExpr);
                  window.$slot = JSON.stringify(value);
                } catch (err) {
                  window.$slot = JSON.stringify({error: String(err)});
                }
            })(); 'started'""",
        )
        var text = ""
        awaitUntil(8_000) {
            text = evalString(webView, "window.$slot || ''")
            text.isNotEmpty()
        }
        return JSONObject(text)
    }

    private fun awaitUntil(timeoutMs: Long, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return
            Thread.sleep(50)
        }
        assertTrue("timed out waiting for condition", predicate())
    }

    private class LocalHtmlServer : AutoCloseable {
        private val socket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        private val running = AtomicBoolean(true)
        val origin: String get() = "http://localhost:${socket.localPort}"
        private val thread = Thread({ serve() }, "tiles-test-http").apply { isDaemon = true }

        fun start() = thread.start()

        private fun serve() {
            while (running.get()) {
                val conn = try { socket.accept() } catch (_: IOException) { break }
                try {
                    conn.use { s ->
                        val input = s.getInputStream().bufferedReader()
                        while (true) {
                            val line = input.readLine() ?: break
                            if (line.isEmpty()) break
                        }
                        val body = "<!doctype html><html><head><title>tiles-runtime</title></head><body>ok</body></html>"
                        val resp = "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\n" +
                            "Content-Length: ${body.toByteArray().size}\r\nConnection: close\r\n\r\n$body"
                        s.getOutputStream().write(resp.toByteArray())
                        s.getOutputStream().flush()
                    }
                } catch (_: IOException) {
                }
            }
        }

        override fun close() {
            running.set(false)
            runCatching { socket.close() }
        }
    }
}
