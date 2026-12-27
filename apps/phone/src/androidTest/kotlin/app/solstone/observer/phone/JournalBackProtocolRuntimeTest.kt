// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.Manifest
import android.content.Context
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.webkit.WebView
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import app.solstone.core.identity.GraphRevisions
import app.solstone.core.identity.PairingGeneration
import app.solstone.core.identity.PairingGraphSnapshot
import app.solstone.core.model.IdentityState
import app.solstone.core.model.PairedHome
import app.solstone.core.pl.browser.BrowserHttpResponse
import app.solstone.core.pl.browser.JournalBrowserSession
import app.solstone.core.pl.browser.JournalBrowserUpstream
import app.solstone.platform.work.syncStores
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class JournalBackProtocolRuntimeTest {
    @get:Rule
    val composeRule = createEmptyComposeRule()

    @get:Rule
    val permissions: GrantPermissionRule = GrantPermissionRule.grant(
        Manifest.permission.RECORD_AUDIO,
        Manifest.permission.CAMERA,
        Manifest.permission.ACCESS_COARSE_LOCATION,
        Manifest.permission.POST_NOTIFICATIONS,
    )

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val history = CopyOnWriteArrayList<Pair<String, Boolean>>()
    private val sessions = CopyOnWriteArrayList<JournalBrowserSession>()
    private val createdWebViews = CopyOnWriteArrayList<WebView>()
    private val pages = AtomicReference<Map<String, String>>(emptyMap())

    @Before
    fun setUp() {
        resetObserverRuntime()
        resetPersistence(context)
        syncStores(context).journalConfirmationStore.confirm("client-fp")
        history.clear()
        sessions.clear()
        createdWebViews.clear()
        PhoneJournalTestHooks.pairingSnapshotOverride = committedSnapshot()
        PhoneJournalTestHooks.journalOnline = true
        PhoneJournalTestHooks.dashboardBackCapableOverride = true
        PhoneJournalTestHooks.onVisitedHistory = { url, canGoBack -> history.add(url to canGoBack) }
        PhoneJournalTestHooks.onWebViewCreated = { createdWebViews.add(it) }
        PhoneJournalTestHooks.sessionOverride = {
            val session = JournalBrowserSession(
                pairing = { PairingGeneration("inst1", "sha256:cert") },
                accessStillCurrent = { true },
                upstreamFactory = { MapUpstream(pages) },
                diag = {},
            )
            sessions.add(session)
            LiveJournalSheetSession(session)
        }
    }

    @After
    fun tearDown() {
        resetObserverRuntime()
        PhoneJournalTestHooks.reset()
        sessions.forEach { runCatching { it.stop() } }
        sessions.clear()
        history.clear()
        createdWebViews.clear()
    }

    @Test
    fun backUndoesLayerThenLinkThenGoesHomeAndMenuLeavesNoExtraStep() {
        pages.set(mapOf("/a" to BACK_PROTOCOL_PAGE_HTML))
        ActivityScenario.launch(PhoneShellActivity::class.java).use { scenario ->
            val web = openJournalAndWaitReady(scenario, expectProtocol = true)
            assertEquals("true", evalJs(web, "window.solstoneJournalHost.types.includes('back.state')"))

            // Menu switch pushes browser history (canGoBack becomes true) and reports move -> none.
            evalJs(web, "window.__menuSwitch()")
            waitForBackState(scenario, JournalBackState.NONE)
            assertEquals("true", evalJs(web, "window.history.length > 1"))

            // Follow a link, then open a glance layer over it.
            evalJs(web, "window.__followLink(); window.__openLayer();")
            waitForBackState(scenario, JournalBackState.LAYER)

            // Back #1 closes glance alone; journal stays open, state becomes link.
            pressBack(scenario)
            waitForBackState(scenario, JournalBackState.LINK)
            composeRule.onNodeWithTag("journalSheetClose").assertExists()
            assertEquals("[\"layer\"]", evalJs(web, "window.__undone"))

            // Back #2 undoes followed link once; journal stays open, state becomes none.
            pressBack(scenario)
            waitForBackState(scenario, JournalBackState.NONE)
            composeRule.onNodeWithTag("journalSheetClose").assertExists()
            assertEquals("[\"layer\",\"link\"]", evalJs(web, "window.__undone"))

            // Back #3 goes Home even though WebView history still has entries from the menu switch.
            pressBack(scenario)
            assertJournalClosed()
            assertEquals(Lifecycle.State.RESUMED, scenario.state)

            // Reopen, verify same WebView kept, open & explicitly close glance, switch by menu -> Back goes straight Home.
            composeRule.onNodeWithTag("journalMarkPill").performClick()
            waitForJournalOpenAndReady(scenario)
            val sameWeb = latestWebView()
            assertSame("journal WebView must survive close/reopen", web, sameWeb)
            evalJs(sameWeb, "window.__openLayer();")
            waitForBackState(scenario, JournalBackState.LAYER)
            evalJs(sameWeb, "window.__closeLayerExplicitly(); window.__menuSwitch();")
            waitForBackState(scenario, JournalBackState.NONE)

            pressBack(scenario)
            assertJournalClosed()
            assertEquals(Lifecycle.State.RESUMED, scenario.state)
        }
    }

    @Test
    fun backCancelsInFlightMoveBeforeGoingHome() {
        pages.set(mapOf("/a" to BACK_PROTOCOL_PAGE_HTML))
        ActivityScenario.launch(PhoneShellActivity::class.java).use { scenario ->
            val web = openJournalAndWaitReady(scenario, expectProtocol = true)

            evalJs(web, "window.__startMove()")
            waitForBackState(scenario, JournalBackState.MOVE)

            // Back #1 cancels the slow move; journal stays open.
            pressBack(scenario)
            waitForBackState(scenario, JournalBackState.NONE)
            composeRule.onNodeWithTag("journalSheetClose").assertExists()
            assertEquals("[\"move\"]", evalJs(web, "window.__undone"))

            // Back #2 goes Home.
            pressBack(scenario)
            assertJournalClosed()
            assertEquals(Lifecycle.State.RESUMED, scenario.state)
        }
    }

    @Test
    fun pageBehindPinWithoutBackFunctionsCountsAsNoneAndGoesHome() {
        pages.set(mapOf("/a" to PIN_NO_BACK_PAGE_HTML))
        ActivityScenario.launch(PhoneShellActivity::class.java).use { scenario ->
            val web = openJournalAndWaitReady(scenario, expectProtocol = false)
            // Even with real user-initiated browser history on a PIN screen, missing back functions count as none.
            tapWebViewCenter(web)
            composeRule.waitUntil(10_000) {
                history.lastOrNull()?.let { (u, back) -> u.endsWith("#pin-or-legacy") && back } == true
            }
            composeRule.waitForIdle()

            pressBack(scenario)
            assertJournalClosed()
            assertEquals(Lifecycle.State.RESUMED, scenario.state)
        }
    }

    @Test
    fun navigationResetsBackStateAndIgnoresPreviousDocument() {
        pages.set(
            mapOf(
                "/a" to BACK_PROTOCOL_PAGE_HTML,
                "/b" to PIN_NO_BACK_PAGE_HTML,
            ),
        )
        ActivityScenario.launch(PhoneShellActivity::class.java).use { scenario ->
            val web = openJournalAndWaitReady(scenario, expectProtocol = true)
            evalJs(web, "window.__followLink()")
            waitForBackState(scenario, JournalBackState.LINK)

            // Full-page load to /b via a real user tap starts at none even though WebView canGoBack is true.
            tapWebViewCenter(web)
            composeRule.waitUntil(10_000) {
                val atB = history.lastOrNull()?.let { (u, back) -> u.endsWith("/b") && back } == true
                var ready = false
                if (atB) {
                    instrumentation.runOnMainSync {
                        ready = web.url?.endsWith("/b") == true && web.progress == 100 && web.contentHeight > 0 && web.canGoBack()
                    }
                }
                ready
            }
            waitForBackState(scenario, JournalBackState.NONE)

            pressBack(scenario)
            assertJournalClosed()
            assertEquals(Lifecycle.State.RESUMED, scenario.state)
        }
    }

    @Test
    fun persistedPageshowForgetsPriorStateThenAcceptsRestoredDocumentState() {
        pages.set(mapOf("/a" to BACK_PROTOCOL_PAGE_HTML))
        ActivityScenario.launch(PhoneShellActivity::class.java).use { scenario ->
            val web = openJournalAndWaitReady(scenario, expectProtocol = true)
            evalJs(web, "window.__followLink()")
            waitForBackState(scenario, JournalBackState.LINK)

            // Simulated persisted BFCache restore: import-host.js sends back.persisted, forgetting prior state.
            evalJs(web, "window.dispatchEvent(new PageTransitionEvent('pageshow', { persisted: true }))")
            waitForBackState(scenario, JournalBackState.NONE)

            // Restored document announces its live state again and is accepted.
            evalJs(web, "window.__openLayer()")
            waitForBackState(scenario, JournalBackState.LAYER)

            pressBack(scenario)
            waitForBackState(scenario, JournalBackState.LINK)
            composeRule.onNodeWithTag("journalSheetClose").assertExists()
        }
    }

    @Test
    fun declinedAndTimedOutBackCallsFallBackToHome() {
        pages.set(mapOf("/a" to BACK_PROTOCOL_PAGE_HTML))
        ActivityScenario.launch(PhoneShellActivity::class.java).use { scenario ->
            // Case 1: page reported layer, then solstoneJournalBack() answers false -> falls back to Home.
            val web = openJournalAndWaitReady(scenario, expectProtocol = true)
            evalJs(web, "window.__openLayer(); window.__declineNextBack = true;")
            waitForBackState(scenario, JournalBackState.LAYER)

            pressBack(scenario)
            assertJournalClosed()

            // Case 2: page reported link, then solstoneJournalBack() stalls past timeout -> falls back to Home.
            PhoneJournalTestHooks.dashboardBackTimeoutMs = 100L
            composeRule.onNodeWithTag("journalMarkPill").performClick()
            waitForJournalOpenAndReady(scenario)
            val web2 = latestWebView()
            evalJs(web2, "window.__closeLayerExplicitly(); window.__followLink(); window.__stallBackMs = 450;")
            waitForBackState(scenario, JournalBackState.LINK)

            pressBack(scenario)
            assertJournalClosed()
            assertEquals(Lifecycle.State.RESUMED, scenario.state)
        }
    }

    @Test
    fun olderJournalWithoutDashboardBackKeepsWebViewHistoryBack() {
        PhoneJournalTestHooks.dashboardBackCapableOverride = false
        pages.set(mapOf("/a" to PIN_NO_BACK_PAGE_HTML))
        ActivityScenario.launch(PhoneShellActivity::class.java).use { scenario ->
            val web = openJournalAndWaitReady(scenario, expectProtocol = false)
            tapWebViewCenter(web)
            composeRule.waitUntil(10_000) {
                history.lastOrNull()?.let { (u, back) -> u.endsWith("#pin-or-legacy") && back } == true
            }
            composeRule.waitForIdle()

            // Older journal: Back steps WebView history first instead of closing.
            pressBack(scenario)
            composeRule.waitUntil(10_000) {
                history.lastOrNull()?.let { (u, back) -> u.endsWith("/a") && !back } == true
            }
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("journalSheetClose").assertExists()

            // Next Back closes to Home.
            pressBack(scenario)
            assertJournalClosed()
            assertEquals(Lifecycle.State.RESUMED, scenario.state)
        }
    }

    private fun openJournalAndWaitReady(
        scenario: ActivityScenario<PhoneShellActivity>,
        expectProtocol: Boolean,
    ): WebView {
        composeRule.onNodeWithTag("journalMarkPill").performClick()
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithTag("journalSheetClose").fetchSemanticsNodes().isNotEmpty() &&
                createdWebViews.isNotEmpty()
        }
        val web = latestWebView()
        composeRule.waitUntil(10_000) {
            var ready = false
            instrumentation.runOnMainSync {
                ready = web.progress == 100 && web.contentHeight > 0 && web.url?.endsWith("/a") == true
            }
            if (!ready || !expectProtocol) {
                ready
            } else {
                var protocolReady = false
                scenario.onActivity { activity ->
                    val port = activity.dashboardLock.activePort
                    protocolReady = port?.back?.documentSpoke == true && port.continuity?.participating == true
                }
                protocolReady
            }
        }
        composeRule.waitForIdle()
        assertNotNull(web)
        return web
    }

    private fun tapWebViewCenter(web: WebView) {
        instrumentation.runOnMainSync {
            web.requestFocus()
            val x = web.width * 0.5f
            val y = web.height * 0.5f
            val downTime = SystemClock.uptimeMillis()
            val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x, y, 0).apply {
                source = InputDevice.SOURCE_TOUCHSCREEN
            }
            val up = MotionEvent.obtain(downTime, downTime + 50, MotionEvent.ACTION_UP, x, y, 0).apply {
                source = InputDevice.SOURCE_TOUCHSCREEN
            }
            web.dispatchTouchEvent(down)
            web.dispatchTouchEvent(up)
            down.recycle()
            up.recycle()
        }
    }

    private fun latestWebView(): WebView = checkNotNull(createdWebViews.lastOrNull())

    private fun waitForJournalOpenAndReady(scenario: ActivityScenario<PhoneShellActivity>) {
        composeRule.waitUntil(10_000) {
            var unfenced = false
            scenario.onActivity { activity ->
                unfenced = activity.dashboardLock.activePort?.continuity?.fenced != true
            }
            composeRule.onAllNodesWithTag("journalSheetClose").fetchSemanticsNodes().isNotEmpty() && unfenced
        }
        composeRule.waitForIdle()
    }

    private fun waitForBackState(scenario: ActivityScenario<PhoneShellActivity>, expected: JournalBackState) {
        composeRule.waitUntil(10_000) {
            var actual: JournalBackState? = null
            scenario.onActivity { activity ->
                actual = activity.dashboardLock.activePort?.back?.state
            }
            actual == expected
        }
        composeRule.waitForIdle()
    }

    private fun pressBack(scenario: ActivityScenario<PhoneShellActivity>) {
        composeRule.waitForIdle()
        lateinit var activity: PhoneShellActivity
        scenario.onActivity { activity = it }
        pressSystemBackWhenFocused(activity, dialog = false)
        composeRule.waitForIdle()
    }

    private fun assertJournalClosed() {
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithTag("journalSheetClose").fetchSemanticsNodes().isEmpty()
        }
        composeRule.onNodeWithTag("journalSheetClose").assertDoesNotExist()
    }

    private fun evalJs(web: WebView, script: String): String? {
        val out = AtomicReference<String?>()
        val latch = CountDownLatch(1)
        instrumentation.runOnMainSync {
            web.evaluateJavascript(script) { result ->
                out.set(result)
                latch.countDown()
            }
        }
        assertTrue("JS evaluation timed out", latch.await(10, TimeUnit.SECONDS))
        return out.get()
    }

    private fun committedSnapshot(): PairingGraphSnapshot.Committed {
        val home = PairedHome(
            instanceId = "test-instance",
            homeLabel = "Test Journal",
            relayOrigin = null,
            caChainFingerprint = "ca-fp",
            clientCertFingerprint = "client-fp",
            observerHandle = "obs-1",
            deviceToken = null,
            expiresAt = null,
            state = IdentityState.PAIRED,
        )
        return PairingGraphSnapshot.Committed(
            sequenceNumber = 1L,
            revisions = GraphRevisions(1L, 1L, 1L),
            home = home,
            hasDirectEndpoint = false,
            directAssociated = false,
            relayLiveEligible = false,
        )
    }

    private class MapUpstream(
        private val pages: AtomicReference<Map<String, String>>,
    ) : JournalBrowserUpstream {
        override val isPoisoned: Boolean get() = false
        override fun close() {}

        override fun request(
            method: String,
            path: String,
            headers: Map<String, String>,
            body: ByteArray?,
        ): BrowserHttpResponse {
            val cleanPath = path.substringBefore('?')
            if (cleanPath == "/") {
                return BrowserHttpResponse(302, listOf("Location" to "/a"), ByteArray(0))
            }
            val html = pages.get()[cleanPath]
                ?: return BrowserHttpResponse(404, listOf("Content-Type" to "text/plain"), "Not Found".encodeToByteArray())
            return BrowserHttpResponse(
                200,
                listOf("Content-Type" to "text/html; charset=utf-8"),
                html.encodeToByteArray(),
            )
        }
    }

    private companion object {
        private val PIN_NO_BACK_PAGE_HTML = """
            <!DOCTYPE html>
            <html><body style="margin:0;padding:0;">
            <button type="button" onclick="history.pushState({step:1}, '', '#pin-or-legacy')" style="position:absolute;left:0;top:0;width:100%;height:100%;">PIN gate</button>
            </body></html>
        """.trimIndent()

        private val BACK_PROTOCOL_PAGE_HTML = """
            <!DOCTYPE html>
            <html>
            <body style="margin:0;padding:0;">
            <a id="toB" href="/b" style="position:absolute;left:0;top:0;width:100%;height:100%;">Journal</a>
            <script>
            (function() {
              const host = window.solstoneJournalHost;
              let seq = 0;
              const continuity = host && host.continuity;
              if (host && continuity) {
                host.send({ type: 'continuity.ready', id: 'c:' + (++seq), version: 1, session: continuity.session, sequence: seq });
                window.addEventListener('solstone-journal-continuity', (e) => {
                  const d = e.detail;
                  if (d && d.visibility === 'visible') {
                    host.send({ type: 'continuity.settled', id: 'c:' + (++seq), version: 1, session: d.session, sequence: ++seq, answers: d.sequence, state: 'content' });
                  }
                });
              }
              let layer = false;
              let moving = false;
              let links = 0;
              let backSeq = 0;
              window.__undone = [];
              window.__declineNextBack = false;
              window.__stallBackMs = 0;

              function stateNow() {
                if (layer) return 'layer';
                if (moving) return 'move';
                if (links > 0) return 'link';
                return 'none';
              }
              function emit() {
                if (host && Array.isArray(host.types) && host.types.includes('back.state')) {
                  host.send({ type: 'back.state', id: 'back:' + (++backSeq), version: 1, state: stateNow() });
                }
              }
              window.solstoneJournalBackState = stateNow;
              window.solstoneJournalBack = function() {
                if (window.__stallBackMs > 0) {
                  const end = Date.now() + window.__stallBackMs;
                  window.__stallBackMs = 0;
                  while (Date.now() < end) {}
                  // Return true after stalling so the test closes ONLY if the host timeout fired.
                  return true;
                }
                if (window.__declineNextBack) {
                  window.__declineNextBack = false;
                  return false;
                }
                const s = stateNow();
                if (s === 'none') return false;
                if (s === 'layer') {
                  layer = false;
                  window.__undone.push('layer');
                } else if (s === 'move') {
                  moving = false;
                  window.__undone.push('move');
                } else if (s === 'link') {
                  links -= 1;
                  window.__undone.push('link');
                }
                requestAnimationFrame(emit);
                return true;
              };
              window.__menuSwitch = function() {
                moving = true;
                emit();
                history.pushState({ menu: ++backSeq }, '', '#menu-' + backSeq);
                links = 0;
                moving = false;
                emit();
              };
              window.__followLink = function() {
                links += 1;
                history.pushState({ link: links }, '', '#link-' + links);
                emit();
              };
              window.__openLayer = function() {
                layer = true;
                emit();
              };
              window.__closeLayerExplicitly = function() {
                layer = false;
                emit();
              };
              window.__startMove = function() {
                moving = true;
                emit();
              };
              emit();
            })();
            </script>
            </body>
            </html>
        """.trimIndent()
    }
}
