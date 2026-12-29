// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.Manifest
import android.content.Context
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.webkit.WebView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import app.solstone.core.i18n.phoneText
import app.solstone.core.identity.PairingGeneration
import app.solstone.core.identity.PairingGraphSnapshot
import app.solstone.core.pl.browser.BrowserHttpResponse
import app.solstone.core.pl.browser.BrowserRequestBodySource
import app.solstone.core.pl.browser.BrowserResponseSink
import app.solstone.core.pl.browser.JournalBrowserIdentityException
import app.solstone.core.pl.browser.JournalBrowserOriginKeeper
import app.solstone.core.pl.browser.JournalBrowserUpstream
import app.solstone.platform.identity.file.KeyedSetup
import app.solstone.platform.work.syncStores
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import java.io.IOException
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * End-to-end Android runtime coverage for keyed journal connection drops, auto-reconnect,
 * sheet close, async offline retry, tablet out-of-reach recovery, and revocation handling.
 */
@RunWith(AndroidJUnit4::class)
class KeyedJournalDropRuntimeTest {
    @get:Rule
    val composeRule = createEmptyComposeRule()

    @get:Rule
    val permissions: GrantPermissionRule = GrantPermissionRule.grant(
        Manifest.permission.RECORD_AUDIO,
        Manifest.permission.CAMERA,
        Manifest.permission.ACCESS_COARSE_LOCATION,
        Manifest.permission.POST_NOTIFICATIONS,
    )

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val pairing = PairingGeneration("keyed-inst-1", "sha256:keyed-cert-1")
    private val stored = KeyedSetup.StoredPairing(pairing, "sha256:keyed-ca-1", isRelay = false)
    private val loadedUrls = CopyOnWriteArrayList<String>()
    private val keeper = JournalBrowserOriginKeeper(JournalSheetOriginRuntimeTest.MemoryOriginStore())
    private val upstreams = CopyOnWriteArrayList<FakeKeyedUpstream>()
    private lateinit var host: FakeKeyedBrowserHost
    private var originalWidthPx: Int? = null
    private var originalScreenWidthDp: Int? = null
    private var originalOrientation: Int? = null

    @Before
    fun setUp() {
        resetObserverRuntime()
        resetPersistence(context)
        syncStores(context).publisher.forget()
        PhoneJournalTestHooks.onLoadUrl = { loadedUrls.add(it) }
        PhoneJournalTestHooks.pairingSnapshotOverride = PairingGraphSnapshot.Absent(1L)
        PhoneJournalTestHooks.journalOnline = null
        host = FakeKeyedBrowserHost()
        PhoneJournalTestHooks.keyedBrowserHostOverride = host
    }

    @After
    fun tearDown() {
        val resetWidth = originalWidthPx
        val resetWidthDp = originalScreenWidthDp
        val resetOrientation = originalOrientation
        if (resetWidth != null && resetWidthDp != null && resetOrientation != null) {
            runShell("wm size reset")
            waitUntil("window size reset to ${resetWidth}px/${resetWidthDp}dp", 15_000) {
                val res = context.resources
                res.displayMetrics.widthPixels == resetWidth &&
                    res.configuration.screenWidthDp == resetWidthDp &&
                    res.configuration.orientation == resetOrientation
            }
            instrumentation.waitForIdleSync()
            originalWidthPx = null
            originalScreenWidthDp = null
            originalOrientation = null
        }
        upstreams.forEach { runCatching { it.close() } }
        upstreams.clear()
        runCatching { host.closeCurrent() }
        keeper.clear()
        PhoneJournalTestHooks.reset()
        resetObserverRuntime()
    }

    @Test
    fun phoneDropAndAutoReconnectKeepsWebViewOriginWordsAndLockSession() {
        val admissionA = host.connect("admission-a")
        val reconnectCalls = AtomicInteger(0)
        val allowAutoReconnect = AtomicBoolean(false)
        val admissionBRef = AtomicReference<FakeKeyedUpstream?>()
        host.onReconnect = {
            reconnectCalls.incrementAndGet()
            if (allowAutoReconnect.get() && host.isOffline) {
                admissionBRef.set(host.connect("admission-b"))
            }
        }

        ActivityScenario.launch(PhoneShellActivity::class.java).use { scenario ->
            lateinit var shell: PhoneShellActivity
            scenario.onActivity { shell = it }

            // Let Home compose once while admitted so dashboardViewer == activeKeyedViewer before opening.
            composeRule.waitUntil(15_000) {
                composeRule.onAllNodesWithTag("journalMarkPill").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("journalMarkPill").performClick()
            composeRule.waitUntil(15_000) { admissionA.streamsOpened.get() >= 1 && page() != null }
            val web = requireNotNull(page())
            awaitDrawn(web)

            // Wire real DashboardDeviceLock policy + continuity so screenLocked delivery is observable
            // non-vacuously on sheet close without destroying the WebView.
            evaluate(
                web,
                """(() => {
                    window.__deviceStates = 0;
                    window.__screenLocked = 0;
                    window.solDashboardLock = {
                        deviceState(s) { window.__deviceStates++; },
                        deviceScreenLocked() { window.__screenLocked++; }
                    };
                    const h = window.solstoneJournalHost;
                    h.send({type:'dashboardLock.policy', id:'p1', version:1, pinEnabled:false, timeoutSeconds:300});
                    let n = 1;
                    const sendCont = (type, s) => h.send({type, id:'c'+(++n), version:1,
                        sequence:n, session:s?.session, answers:s?.sequence, state:'content'});
                    window.addEventListener('solstone-journal-continuity', e => {
                        if (e.detail?.visibility === 'visible') sendCont('continuity.settled', e.detail);
                    });
                    sendCont('continuity.ready', h.continuity).then(s => {
                        if (s?.visibility === 'visible') sendCont('continuity.settled', s);
                    });
                    document.body.innerHTML = '<input id="draft" value="">';
                    document.getElementById('draft').value = 'draft words';
                })()""",
            )
            composeRule.waitUntil(10_000) {
                evaluate(web, "window.__deviceStates")?.toIntOrNull()?.let { it >= 1 } == true
            }
            val initialPort = onMain { shell.dashboardLock.activePort }
            assertNotNull(initialPort)
            assertSame(web, onMain { shell.dashboardLock.activeView })
            assertEquals("0", evaluate(web, "window.__screenLocked"))
            val initialOrigin = URI(loadedUrls.single()).authority

            // Clean drop: sheet stays mounted, same WebView, same activePort, zero screenLocked, typed words intact.
            host.dropCurrent()
            composeRule.waitUntil(10_000) { host.collectedOffline }
            SystemClock.sleep(600)
            assertTrue(onMain { shell.isJournalOpenForTest() })
            assertSame(web, page())
            assertSame(web, onMain { shell.dashboardLock.activeView })
            assertSame(initialPort, onMain { shell.dashboardLock.activePort })
            assertEquals("0", evaluate(web, "window.__screenLocked"))
            assertEquals("\"draft words\"", evaluate(web, "document.getElementById('draft').value"))

            // Allow lookForTheJournalAgain to invoke reconnectIfConfirmed() automatically and adopt Admission B.
            allowAutoReconnect.set(true)
            composeRule.waitUntil(15_000) { admissionBRef.get() != null }
            val admissionB = requireNotNull(admissionBRef.get())

            // Next fetch succeeds 200 OK through Admission B on the exact same WebView and origin.
            evaluate(
                web,
                "window.__probeAnswer = null; fetch('/probe').then(r => r.text()).then(t => { window.__probeAnswer = t; }).catch(e => { window.__probeAnswer = 'err:' + e; })",
            )
            composeRule.waitUntil(10_000) {
                evaluate(web, "window.__probeAnswer") == "\"admission-b\""
            }
            assertTrue(admissionB.probeRequests.get() >= 1)
            assertSame(web, page())
            assertEquals(1, loadedUrls.size)
            assertEquals(initialOrigin, URI(loadedUrls.single()).authority)
            assertSame(initialPort, onMain { shell.dashboardLock.activePort })
            assertEquals("\"draft words\"", evaluate(web, "document.getElementById('draft').value"))
            assertEquals("0", evaluate(web, "window.__screenLocked"))

            // Negative twin: closing the sheet via journalSheetClose actually delivers screenLocked.
            composeRule.onNodeWithTag("journalSheetClose").performClick()
            composeRule.waitUntil(10_000) { !onMain { shell.isJournalOpenForTest() } }
            composeRule.waitUntil(10_000) {
                evaluate(web, "window.__screenLocked")?.toIntOrNull()?.let { it >= 1 } == true
            }
        }
    }

    @Test
    fun phoneCloseWhileDroppedWorksAfterHomeCompositionAndStopsLooking() {
        val admissionA = host.connect("admission-a")
        val reconnectCalls = AtomicInteger(0)
        host.onReconnect = { reconnectCalls.incrementAndGet() }

        ActivityScenario.launch(PhoneShellActivity::class.java).use { scenario ->
            lateinit var shell: PhoneShellActivity
            scenario.onActivity { shell = it }

            // Let Home compose once while admitted so onClose captured activeKeyedViewer before opening.
            composeRule.waitUntil(15_000) {
                composeRule.onAllNodesWithTag("journalMarkPill").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("journalMarkPill").performClick()
            composeRule.waitUntil(15_000) { admissionA.streamsOpened.get() >= 1 && page() != null }
            awaitDrawn(requireNotNull(page()))

            // Capture baseline count while online (must be 0 because reconnectIfConfirmed is a no-op online),
            // drop connection, verify looksForKeyed actively polls, then close while dropped.
            val beforeDrop = reconnectCalls.get()
            assertEquals(0, beforeDrop)
            host.dropCurrent()
            composeRule.waitUntil(10_000) { reconnectCalls.get() > beforeDrop }
            assertTrue(onMain { shell.isJournalOpenForTest() })

            composeRule.onNodeWithTag("journalSheetClose").performClick()
            composeRule.waitUntil(10_000) { !onMain { shell.isJournalOpenForTest() } && page() == null }

            // Wait longer than lookForTheJournalAgain's 2 s initial interval and verify looking stopped.
            val callsAfterClose = reconnectCalls.get()
            SystemClock.sleep(3_000)
            assertEquals("continued looking after close", callsAfterClose, reconnectCalls.get())

            // Reconnecting afterward keeps the sheet closed.
            host.connect("admission-b")
            composeRule.waitUntil(10_000) { !host.collectedOffline }
            SystemClock.sleep(1_000)
            assertFalse(onMain { shell.isJournalOpenForTest() })
            assertNull(page())
        }
    }

    @Test
    fun phoneOfflineRetryCallsWakeAndRecoversThroughAsyncReconnect() {
        val holdInitialLoad = CountDownLatch(1)
        val initialLoadEntered = CountDownLatch(1)
        val admissionA = host.connect("admission-a") { path, _ ->
            if (path == "/") {
                initialLoadEntered.countDown()
                holdInitialLoad.await(15, TimeUnit.SECONDS)
                throw IOException("dropped during first load")
            }
            false
        }
        val wakeLookCount = AtomicInteger(0)
        val asyncReconnectStarted = AtomicBoolean(false)
        val immediateRetryFailedOffline = CountDownLatch(1)
        val admissionBRef = AtomicReference<FakeKeyedUpstream?>()
        PhoneJournalTestHooks.onJournalLookedFor = { wakeLookCount.incrementAndGet() }
        host.onReconnect = {
            // Gate on wakeLookCount >= 1 so background lookForTheJournalAgain cannot satisfy this test,
            // and wait until the immediate offline retry has deterministically failed back to Failed
            // before reconnecting so pendingOfflineRetry is the only path that recovers the page.
            if (wakeLookCount.get() >= 1 && host.isOffline && asyncReconnectStarted.compareAndSet(false, true)) {
                Thread({
                    if (immediateRetryFailedOffline.await(15, TimeUnit.SECONDS) && host.isOffline) {
                        admissionBRef.set(host.connect("admission-b"))
                    }
                }, "async-keyed-reconnect").apply {
                    isDaemon = true
                    start()
                }
            }
        }

        try {
            ActivityScenario.launch(PhoneShellActivity::class.java).use { scenario ->
                lateinit var shell: PhoneShellActivity
                scenario.onActivity { shell = it }
                composeRule.waitUntil(15_000) {
                    onMain { shell.resources.configuration.screenWidthDp < 600 } &&
                        composeRule.onAllNodesWithTag("journalMarkPill").fetchSemanticsNodes().isNotEmpty()
                }
                composeRule.onNodeWithTag("journalMarkPill").performClick()
                // Pump Compose's test frame clock with waitUntil (not CountDownLatch.await) so
                // journalOpen -> JournalSheet -> WebView.loadUrl recomposes and enters GET /.
                try {
                    composeRule.waitUntil(15_000) { initialLoadEntered.count == 0L }
                } catch (e: Throwable) {
                    org.junit.Assert.fail(
                        "initial GET / did not reach intercept (journalOpen=${onMain { shell.isJournalOpenForTest() }}, " +
                            "loadedUrls=$loadedUrls, widthPx=${context.resources.displayMetrics.widthPixels}, " +
                            "screenWidthDp=${onMain { shell.resources.configuration.screenWidthDp }}, " +
                            "orientation=${onMain { shell.resources.configuration.orientation }}): ${e.message}",
                    )
                }

                // Drop connection while the initial load is still in flight so the sheet fails while offline.
                host.dropCurrent()
                composeRule.waitUntil(10_000) { host.collectedOffline }
                holdInitialLoad.countDown()
                composeRule.waitUntil(15_000) {
                    composeRule.onAllNodesWithTag("journalSheetFailedRetry").fetchSemanticsNodes().isNotEmpty()
                }
                assertEquals(0, wakeLookCount.get())

                // Tapping retry while offline invokes wake() -> async reconnectIfConfirmed().
                val urlsBeforeClick = loadedUrls.size
                composeRule.onNodeWithTag("journalSheetFailedRetry").performClick()
                composeRule.waitUntil(15_000) {
                    wakeLookCount.get() >= 1 &&
                        asyncReconnectStarted.get() &&
                        loadedUrls.size > urlsBeforeClick &&
                        composeRule.onAllNodesWithTag("journalSheetFailedRetry").fetchSemanticsNodes().isNotEmpty()
                }
                // Release async reconnect after the immediate offline attempt returned to Failed;
                // JournalSheet's pendingOfflineRetry must automatically reload once online becomes true.
                immediateRetryFailedOffline.countDown()
                composeRule.waitUntil(15_000) {
                    admissionBRef.get()?.let { it.streamsOpened.get() >= 1 } == true &&
                        page() != null
                }
                assertEquals(0, admissionA.streamsOpened.get())
            }
        } finally {
            holdInitialLoad.countDown()
            immediateRetryFailedOffline.countDown()
        }
    }

    @Test
    fun tabletDropAndReconnectAcrossOutOfReachKeepsWebViewAndWords() {
        resizeWindow(UNFOLDED)
        val admissionA = host.connect("admission-a")
        val allowAutoReconnect = AtomicBoolean(false)
        val admissionBRef = AtomicReference<FakeKeyedUpstream?>()
        host.onReconnect = {
            if (allowAutoReconnect.get() && host.isOffline) {
                admissionBRef.set(host.connect("admission-b"))
            }
        }

        ActivityScenario.launch(PhoneShellActivity::class.java).use {
            composeRule.waitUntil(15_000) { admissionA.streamsOpened.get() >= 1 && page() != null }
            val web = requireNotNull(page())
            awaitDrawn(web)
            evaluate(web, "document.body.innerHTML = '<input id=\"draft\" value=\"draft words\">'")

            // Drop cleanly: page stays mounted, covers with outOfReach after ~10 s, then reconnect uncovers it.
            host.dropCurrent()
            composeRule.waitUntil(20_000) {
                composeRule.onAllNodesWithTag("journalOutOfReach").fetchSemanticsNodes().isNotEmpty() &&
                    onMain { web.alpha == 0f }
            }
            assertSame(web, page())

            allowAutoReconnect.set(true)
            composeRule.waitUntil(15_000) {
                admissionBRef.get() != null &&
                    composeRule.onAllNodesWithTag("journalOutOfReach").fetchSemanticsNodes().isEmpty() &&
                    onMain { web.alpha == 1f }
            }
            assertSame(web, page())
            assertEquals(1, loadedUrls.size)
            assertEquals("\"draft words\"", evaluate(web, "document.getElementById('draft').value"))
        }
    }

    @Test
    fun revocationClosesKeyedSheetWithoutOpenScanAndOriginClearDrainsPort() {
        // Part (a): Throw JournalBrowserIdentityException from browserUpstream WITHOUT emitting a new
        // sessionEpoch on the StateFlow so Compose SideEffect cannot pre-close; onPairingRepair(keyed=true)
        // is the only path that closes the sheet and must not open legacy OpenScan.
        val admissionA = host.connect("admission-a")
        ActivityScenario.launch(PhoneShellActivity::class.java).use { scenario ->
            lateinit var shell: PhoneShellActivity
            scenario.onActivity { shell = it }

            composeRule.waitUntil(15_000) {
                composeRule.onAllNodesWithTag("journalMarkPill").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("journalMarkPill").performClick()
            composeRule.waitUntil(15_000) { admissionA.streamsOpened.get() >= 1 && page() != null }
            val web = requireNotNull(page())
            awaitDrawn(web)

            // Evict any idle pooled upstream on next acquire without mutating the snapshot StateFlow.
            host.upstreamOverride = { _, _ -> throw JournalBrowserIdentityException() }
            admissionA.poisonPool = true
            evaluate(web, "fetch('/probe').catch(() => {})")

            composeRule.waitUntil(15_000) { !onMain { shell.isJournalOpenForTest() } && page() == null }
            assertFalse("legacy pairing scan opened for keyed pairing", onMain { shell.isPairingOpenForTest() })

            // Part (b): Re-open on a fresh live admission, then call originKeeper.clear() while busy;
            // WebView destroys immediately and a Squatter on the port receives 0 requests.
            host.upstreamOverride = null
            val urlsBeforeReopen = loadedUrls.size
            val admissionB = host.connect("admission-b")
            composeRule.waitUntil(15_000) {
                composeRule.onAllNodesWithTag("journalMarkPill").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("journalMarkPill").performClick()
            composeRule.waitUntil(15_000) {
                admissionB.streamsOpened.get() >= 1 && loadedUrls.size > urlsBeforeReopen && page() != null
            }
            val busyWeb = requireNotNull(page())
            awaitDrawn(busyWeb)
            JournalSheetOriginRuntimeTest.Squatter(URI(loadedUrls.last()).port).use { squatter ->
                evaluate(busyWeb, "setInterval(() => fetch('/probe').catch(() => {}), 50)")
                onMain { keeper.clear() }
                composeRule.waitUntil(10_000) { page() == null }
                composeRule.waitUntil(15_000) { squatter.bound.get() }
                SystemClock.sleep(2_000)
                assertEquals("handed: ${squatter.heads}", 0, squatter.received.get())
            }
        }
    }

    @Test
    fun phoneDropFullScreenBarAndPagePullCloseAndMidSwipeDropFallsBack() {
        withAnimationsEnabled {
            val reconnectCalls = AtomicInteger(0)
            host.onReconnect = { reconnectCalls.incrementAndGet() }
            val admissionA = host.connect("admission-a")
            ActivityScenario.launch(PhoneShellActivity::class.java).use { scenario ->
                lateinit var shell: PhoneShellActivity
                scenario.onActivity { shell = it }

                // 1. Open full-screen keyed journal, drop connection -> wait for Compose to observe offline,
                // verify journal stays open, and prove top-bar pull still goes home.
                composeRule.waitUntil(15_000) {
                    composeRule.onAllNodesWithTag("journalMarkPill").fetchSemanticsNodes().isNotEmpty()
                }
                composeRule.onNodeWithTag("journalMarkPill").performClick()
                composeRule.waitUntil(15_000) { admissionA.streamsOpened.get() >= 1 && page() != null }
                val web1 = requireNotNull(page())
                awaitDrawn(web1)
                val height = onMain { shell.window.decorView.height }.toFloat()

                val beforeDrop1 = reconnectCalls.get()
                host.dropCurrent()
                composeRule.waitUntil(10_000) { host.collectedOffline && reconnectCalls.get() > beforeDrop1 }
                composeRule.waitForIdle()
                assertTrue(onMain { shell.isJournalOpenForTest() })
                assertSame(web1, page())

                val bar = composeRule.onNodeWithTag("phoneJournalFullBar").fetchSemanticsNode().boundsInWindow
                dragOnScreen(bar.center.x, bar.center.y, bar.center.x, bar.center.y + height * 0.35f)
                composeRule.waitUntil(10_000) { !onMain { shell.isJournalOpenForTest() } && page() == null }

                // 2. Reconnect, reopen, wait for pull probe, drop connection -> wait for Compose to observe
                // offline, verify journal stays open, and prove page pull at top goes home.
                val admissionB = host.connect("admission-b")
                composeRule.waitUntil(15_000) {
                    !host.collectedOffline &&
                        composeRule.onAllNodesWithTag("journalMarkPill").fetchSemanticsNodes().isNotEmpty()
                }
                composeRule.onNodeWithTag("journalMarkPill").performClick()
                composeRule.waitUntil(15_000) {
                    admissionB.streamsOpened.get() >= 1 && page()?.let { w ->
                        onMain { findJournalHolder(w)?.pullPort?.isReady == true }
                    } == true
                }
                val web2 = requireNotNull(page())
                awaitDrawn(web2)

                val beforeDrop2 = reconnectCalls.get()
                host.dropCurrent()
                composeRule.waitUntil(10_000) { host.collectedOffline && reconnectCalls.get() > beforeDrop2 }
                composeRule.waitForIdle()
                assertTrue(onMain { shell.isJournalOpenForTest() })
                assertSame(web2, page())

                val loc = IntArray(2)
                onMain { web2.getLocationOnScreen(loc) }
                val pageX = loc[0] + web2.width / 2f
                val pageY = loc[1] + 40f
                dragOnScreen(pageX, pageY, pageX, pageY + height * 0.40f)
                composeRule.waitUntil(10_000) { !onMain { shell.isJournalOpenForTest() } && page() == null }

                // 3. Swipe up started while already offline leaves no scrim or empty sheet.
                composeRule.waitUntil(10_000) {
                    host.collectedOffline &&
                        composeRule.onAllNodesWithTag("journalMarkPill").fetchSemanticsNodes().isNotEmpty()
                }
                val offlinePill = composeRule.onNodeWithTag("journalMarkPill").fetchSemanticsNode().boundsInWindow
                dragOnScreen(
                    offlinePill.center.x,
                    offlinePill.center.y,
                    offlinePill.center.x,
                    (offlinePill.center.y - height * 0.35f).coerceAtLeast(40f),
                )
                composeRule.waitForIdle()
                assertFalse("swipe-up while offline must not open empty sheet", onMain { shell.isJournalOpenForTest() })
                assertTrue(composeRule.onAllNodesWithTag("phoneJournalScrim").fetchSemanticsNodes().isEmpty())
                assertTrue(composeRule.onAllNodesWithTag("journalPeekSurface").fetchSemanticsNodes().isEmpty())

                // 4. Reconnect, begin swipe up, drop connection mid-drag before lift -> sheet falls back,
                // never stays up empty, and Home answers taps after reconnect.
                host.connect("admission-c")
                composeRule.waitUntil(15_000) {
                    !host.collectedOffline &&
                        composeRule.onAllNodesWithTag("journalMarkPill").fetchSemanticsNodes().isNotEmpty()
                }
                composeRule.waitForIdle()
                val pill = composeRule.onNodeWithTag("journalMarkPill").fetchSemanticsNode().boundsInWindow
                val ui = instrumentation.uiAutomation
                val downTime = SystemClock.uptimeMillis()
                fun send(action: Int, x: Float, y: Float) {
                    val ev = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, x, y, 0).apply {
                        source = InputDevice.SOURCE_TOUCHSCREEN
                    }
                    ui.injectInputEvent(ev, true)
                    ev.recycle()
                }
                val midY = (pill.center.y - height * 0.12f).coerceAtLeast(80f)
                val endY = (pill.center.y - height * 0.35f).coerceAtLeast(40f)
                send(MotionEvent.ACTION_DOWN, pill.center.x, pill.center.y)
                for (i in 1..6) {
                    SystemClock.sleep(16)
                    send(MotionEvent.ACTION_MOVE, pill.center.x, pill.center.y + (midY - pill.center.y) * (i / 6f))
                }
                try {
                    composeRule.waitUntil(3_000) {
                        composeRule.onAllNodesWithTag("journalPeekSurface").fetchSemanticsNodes().isNotEmpty()
                    }
                    host.dropCurrent()
                    composeRule.waitUntil(10_000) { host.collectedOffline }
                    for (i in 1..6) {
                        SystemClock.sleep(16)
                        send(MotionEvent.ACTION_MOVE, pill.center.x, midY + (endY - midY) * (i / 6f))
                    }
                } finally {
                    send(MotionEvent.ACTION_UP, pill.center.x, endY)
                }

                composeRule.waitUntil(10_000) {
                    !onMain { shell.isJournalOpenForTest() } &&
                        composeRule.onAllNodesWithTag("phoneJournalScrim").fetchSemanticsNodes().isEmpty() &&
                        composeRule.onAllNodesWithTag("journalPeekSurface").fetchSemanticsNodes().isEmpty()
                }
                assertFalse("sheet must not stay open after offline swipe-up", onMain { shell.isJournalOpenForTest() })

                val admissionD = host.connect("admission-d")
                composeRule.waitUntil(15_000) {
                    !host.collectedOffline &&
                        composeRule.onAllNodesWithTag("journalMarkPill").fetchSemanticsNodes().isNotEmpty()
                }
                composeRule.onNodeWithTag("journalMarkPill").performClick()
                composeRule.waitUntil(15_000) { admissionD.streamsOpened.get() >= 1 && onMain { shell.isJournalOpenForTest() } }
            }
        }
    }

    @Test
    fun changingLanguageKeepsTheKeyedPage() = changeLanguage()

    @Test
    fun changingLanguageWhileStoppedKeepsTheKeyedPage() = changeLanguage(stopped = true)

    @Test
    fun changingLanguageOfflineCanRetryTheSamePage() = changeLanguage(offline = true)

    private fun changeLanguage(offline: Boolean = false, stopped: Boolean = false) {
        assumeTrue(Build.VERSION.SDK_INT >= 33 && Build.HARDWARE == "ranchu")
        val app = context.applicationContext as PhoneApplication
        val manager = context.getSystemService(android.app.LocaleManager::class.java)
        val before = manager.applicationLocales
        val language = if (context.resources.configuration.locales[0].language == "fr") "de" else "fr"
        fun assertPage() {
            composeRule.waitUntil(15_000) {
                val web = page() ?: return@waitUntil false
                onMain { web.isShown && web.alpha > 0f && web.progress == 100 && web.url?.endsWith("/app/health") == true }
            }
            val web = checkNotNull(page())
            awaitDrawn(web)
            composeRule.onNodeWithTag("journalSheetClose").assertIsDisplayed()
            assertFalse(onMain { checkNotNull(app.homeForTiles).dashboardLock.covered })
            assertEquals("true", evaluate(web, "location.pathname === '/app/health' && document.body.innerText.includes('health report')"))
        }
        try {
            onJournalPage { web ->
                val original = checkNotNull(app.homeForTiles)
                evaluate(web, "location.href = '/app/health'")
                assertPage()
                if (offline) {
                    host.dropCurrent()
                    composeRule.waitUntil(15_000) { host.collectedOffline }
                }
                val taskId = onMain { original.taskId }
                if (stopped) {
                    runShellText("input keyevent KEYCODE_HOME")
                    waitUntil("the shell to stop") {
                        onMain { original.lifecycle.currentState == androidx.lifecycle.Lifecycle.State.CREATED }
                    }
                }
                manager.applicationLocales = android.os.LocaleList.forLanguageTags(language)
                if (stopped) {
                    onMain {
                        context.getSystemService(android.app.ActivityManager::class.java).appTasks
                            .first { it.taskInfo.taskId == taskId }
                            .moveToFront()
                    }
                }
                composeRule.waitUntil(15_000) {
                    onMain {
                        app.homeForTiles?.let {
                            it !== original && it.dashboardLock.resumed && it.resources.configuration.locales[0].language == language
                        } == true
                    }
                }
                if (offline) {
                    composeRule.waitUntil(15_000) {
                        composeRule.onAllNodesWithTag("journalSheetFailedRetry").fetchSemanticsNodes().isNotEmpty()
                    }
                    host.onReconnect = { host.connect("return") }
                    composeRule.onNodeWithTag("journalSheetFailedRetry").performClick()
                }
                assertPage()
                assertEquals("\"$language\"", evaluate(checkNotNull(page()), "document.documentElement.lang"))
                composeRule.onNodeWithTag("journalSheetClose").performClick()
                composeRule.waitUntil(10_000) { !onMain { checkNotNull(app.homeForTiles).isJournalOpenForTest() } }
            }
        } finally {
            manager.applicationLocales = before
            waitUntil("app language restored") { manager.applicationLocales == before }
        }
    }

    @Test
    fun aNewSessionCannotReopenThePreviousPage() = rebuildAfter { host.endSession() }

    @Test
    fun aRevokedPairingCannotReopenItsPage() = rebuildAfter { host.revoke() }

    @Test
    fun aReplacementCannotReceiveTheOldPage() = rebuildAfter { host.replacePairing() }

    @Test
    fun savedStateAloneCannotReopenAPage() = rebuildAfter { it.viewModelStore.clear() }

    private fun rebuildAfter(change: (PhoneShellActivity) -> Unit) {
        val app = context.applicationContext as PhoneApplication
        onJournalPage { web ->
            val original = checkNotNull(app.homeForTiles)
            evaluate(web, "location.href = '/app/health'")
            composeRule.waitUntil(15_000) { onMain { web.url?.endsWith("/app/health") == true && web.progress == 100 } }
            awaitDrawn(web)
            onMain {
                original.lifecycle.addObserver(object : androidx.lifecycle.DefaultLifecycleObserver {
                    override fun onDestroy(owner: androidx.lifecycle.LifecycleOwner) {
                        loadedUrls.clear()
                        change(original)
                    }
                })
                original.recreate()
            }
            composeRule.waitUntil(15_000) {
                onMain { app.homeForTiles?.let { it !== original && it.dashboardLock.resumed } == true }
            }
            composeRule.waitForIdle()
            assertFalse(onMain { checkNotNull(app.homeForTiles).isJournalOpenForTest() })
            assertTrue(loadedUrls.isEmpty())
            assertNull(page())
        }
    }

    /** Opens the journal, with [serve] answering for `/attachment`, and runs [block] on its page. */
    private fun onJournalPage(serve: (BrowserResponseSink) -> Unit = {}, block: (WebView) -> Unit) {
        val session = host.connect("page") { path, sink ->
            (path == "/attachment").also { if (it) serve(sink) }
        }
        ActivityScenario.launch(PhoneShellActivity::class.java).use {
            composeRule.waitUntil(15_000) {
                composeRule.onAllNodesWithTag("journalMarkPill").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("journalMarkPill").performClick()
            composeRule.waitUntil(15_000) { session.streamsOpened.get() >= 1 && page() != null }
            val web = checkNotNull(page())
            awaitDrawn(web)
            block(web)
        }
    }

    @Test
    fun anImportFromAKeyedPageEndsWithThisJournalsReceiptOnly() {
        assertNull(syncStores(context).identityStore.load())
        val receipt = "20260102_030405"
        onJournalPage { web ->
            assertEquals("delivered $receipt", importFromPage(pairing.instanceId, receipt) { evaluate(web, it) })
            assertEquals("gone undefined", importFromPage("another-journal", receipt) { evaluate(web, it) })
        }
    }

    @Test(timeout = 25_000L)
    fun aJournalThatStaysOfflineReleasesTheSaveWorker() {
        val page = keyedPageJournal(host, KeyedViewer(pairing, 0L))
        val start = SystemClock.elapsedRealtime()
        val failure = runCatching { page.openDownload().close() }.exceptionOrNull()
        assertTrue(failure is IOException && failure !is JournalBrowserIdentityException)
        assertEquals(0L, host.saveWaiting.count)
        assertTrue(SystemClock.elapsedRealtime() - start >= 9_000L)
    }

    @Test
    fun aKeyedAttachmentIsSavedWholeOrNotAtAll() {
        assumeTrue("drives the emulator's own Files app", Build.HARDWARE in setOf("ranchu", "goldfish"))
        assertNull(syncStores(context).identityStore.load())
        val bytes = ByteArray(300_000) { (it * 31 + it / 256).toByte() }
        val name = "page-file-${System.nanoTime()}.bin"
        val path = "/sdcard/Download/$name"
        val breaks = AtomicBoolean(false)
        val partSeen = AtomicBoolean(false)
        val serve = { sink: BrowserResponseSink ->
            sink.onStatusAndHeaders(
                200,
                "OK",
                listOf(
                    "Content-Type" to "application/octet-stream",
                    "Content-Disposition" to "attachment; filename=$name",
                    "Content-Length" to bytes.size.toString(),
                ),
            )
            sink.onBodyChunk(bytes, 0, 100_000)
            if (breaks.get()) {
                waitUntil("the first part on disk", 15_000) { runShellText("stat -c %s $path").trim() == "100000" }
                partSeen.set(true)
                throw IOException("fixture connection failed")
            }
            sink.onBodyChunk(bytes, 100_000, bytes.size - 100_000)
            sink.onComplete()
        }
        val failure = phoneText("android.journal.couldn.t.save.that.try")
        val failed = { composeRule.onAllNodesWithText(failure).fetchSemanticsNodes().isNotEmpty() }
        try {
            onJournalPage(serve) { web ->
                evaluate(web, "document.body.innerHTML = '<a id=\"save\" href=\"/attachment\">save</a>'; true")
                val ask = {
                    evaluate(web, "document.getElementById('save').click(); true")
                    waitUntil("the Files app", 15_000) { filesApp() != null }
                }
                val save = {
                    waitUntil("the Files app's save button", 15_000) { pressInFilesApp("Save") }
                    waitUntil("the Files app to close", 15_000) { filesApp() == null }
                }

                ask()
                for (press in 1..3) {
                    if (filesApp() == null) break
                    runShell("input keyevent KEYCODE_BACK")
                    val until = SystemClock.elapsedRealtime() + 3_000
                    while (filesApp() != null && SystemClock.elapsedRealtime() < until) SystemClock.sleep(100)
                }
                assertNull("the picker was not dismissed", filesApp())
                assertEquals("", runShellText("ls $path").trim())

                ask()
                breaks.set(true)
                save()
                waitUntil("the failure notice", 20_000) { failed() }
                assertTrue("the save broke before anything was written", partSeen.get())
                assertEquals("a broken save leaves no file", "", runShellText("ls $path").trim())
                breaks.set(false)

                ask()
                host.dropCurrent()
                save()
                assertTrue("save didn't wait for reconnect", host.saveWaiting.await(8, TimeUnit.SECONDS))
                host.connect("rejoined") { route, sink ->
                    (route == "/attachment").also { if (it) serve(sink) }
                }
                val whole = sha256().apply { update(bytes) }.hex()
                waitUntil("the whole file", 15_000) { runShellText("sha256sum $path").substringBefore(' ') == whole }
            }
        } finally {
            runShell("rm -f $path")
        }
    }

    private fun filesApp(): AccessibilityNodeInfo? = instrumentation.uiAutomation.rootInActiveWindow
        ?.takeIf { it.packageName?.contains("documentsui") == true }

    private fun pressInFilesApp(label: String): Boolean =
        filesApp()?.findAccessibilityNodeInfosByText(label).orEmpty().any { node ->
            (node.text ?: node.contentDescription)?.toString().equals(label, ignoreCase = true) &&
                node.isEnabled && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }

    private fun findJournalHolder(web: WebView): JournalHolder? {
        var p = web.parent
        while (p != null) {
            if (p is JournalHolder) return p
            p = p.parent
        }
        return null
    }

    private fun dragOnScreen(startX: Float, startY: Float, endX: Float, endY: Float, steps: Int = 10) {
        val ui = instrumentation.uiAutomation
        val downTime = SystemClock.uptimeMillis()
        fun send(action: Int, x: Float, y: Float) {
            val ev = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, x, y, 0).apply {
                source = InputDevice.SOURCE_TOUCHSCREEN
            }
            ui.injectInputEvent(ev, true)
            ev.recycle()
        }
        send(MotionEvent.ACTION_DOWN, startX, startY)
        for (i in 1..steps) {
            SystemClock.sleep(16)
            val f = i.toFloat() / steps.toFloat()
            send(MotionEvent.ACTION_MOVE, startX + (endX - startX) * f, startY + (endY - startY) * f)
        }
        send(MotionEvent.ACTION_UP, endX, endY)
    }

    private fun withAnimationsEnabled(block: () -> Unit) {
        val before = runShellText("settings get global animator_duration_scale").trim()
        runShell("settings put global animator_duration_scale 1")
        try {
            block()
        } finally {
            val restore = if (before.isBlank() || before == "null") "0" else before
            runShell("settings put global animator_duration_scale $restore")
        }
    }

    private fun runShellText(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand(command),
        ).bufferedReader().use { it.readText() }

    private inner class FakeKeyedBrowserHost : KeyedJournalBrowserHost {
        @Volatile var storedPairing: KeyedSetup.StoredPairing? = stored
        @Volatile var onReconnect: () -> Unit = {}
        @Volatile var upstreamOverride: ((PairingGeneration, Long) -> JournalBrowserUpstream)? = null
        @Volatile private var currentUpstream: FakeKeyedUpstream? = null
        @Volatile private var sessionEpoch: Long = 0L
        @Volatile private var cleared: Long = 0L
        @Volatile private var removed: Boolean = false
        @Volatile var collectedOffline: Boolean = false
        private val snapshotFlow = MutableStateFlow(buildSnapshot())

        val isOffline: Boolean
            get() = currentUpstream == null && !removed

        fun endSession() {
            sessionEpoch++
            publish()
        }

        fun revoke() {
            removed = true
            storedPairing = null
            publish()
        }

        fun replacePairing() {
            storedPairing = stored.copy(pairing = PairingGeneration("other", "sha256:other"))
            publish()
        }

        private fun buildSnapshot(): KeyedBrowserSnapshot {
            val active = currentUpstream
            val live = active != null && !removed && active.intact
            return KeyedBrowserSnapshot(
                admittedInfo = if (live) storedPairing else null,
                removed = removed,
                emptyOrUnavailable = !live && !removed,
                sessionEpoch = sessionEpoch,
                cleared = cleared,
                liveViewer = if (live) storedPairing?.let { KeyedViewer(it.pairing, sessionEpoch) } else null,
            )
        }

        private fun publish() {
            snapshotFlow.value = buildSnapshot()
        }

        fun connect(
            tag: String,
            intercept: (path: String, sink: BrowserResponseSink) -> Boolean = { _, _ -> false },
        ): FakeKeyedUpstream {
            currentUpstream?.close()
            removed = false
            val upstream = FakeKeyedUpstream(tag, intercept)
            upstreams.add(upstream)
            currentUpstream = upstream
            publish()
            return upstream
        }

        fun dropCurrent() {
            currentUpstream?.close()
            currentUpstream = null
            publish()
        }

        fun closeCurrent() {
            currentUpstream?.close()
            currentUpstream = null
            publish()
        }

        @Composable
        override fun collectSnapshot(): KeyedBrowserSnapshot {
            val snap = snapshotFlow.collectAsState().value
            androidx.compose.runtime.SideEffect {
                collectedOffline = snap.admittedInfo == null && !snap.removed
            }
            return snap
        }

        override val originKeeper: JournalBrowserOriginKeeper = keeper

        override fun confirmedPairing(): KeyedSetup.StoredPairing? = storedPairing

        override fun peekConfirmedPairing(): KeyedSetup.StoredPairing? = storedPairing

        override fun vacant(): Boolean = storedPairing == null

        override fun currentAdmittedViewer(): KeyedViewer? = snapshotFlow.value.liveViewer

        val saveWaiting = CountDownLatch(1)
        override val viewerChanges get() = snapshotFlow.map {
            if (it.liveViewer == null) saveWaiting.countDown()
            it.liveViewer
        }

        override fun pairingStillCurrent(expected: PairingGeneration, startEpoch: Long): Boolean {
            if (sessionEpoch != startEpoch || removed) return false
            val active = currentUpstream
            return if (active != null) {
                storedPairing?.pairing == expected && active.guardIntact
            } else {
                storedPairing?.pairing == expected
            }
        }

        override fun browserUpstream(expected: PairingGeneration, startEpoch: Long): JournalBrowserUpstream {
            upstreamOverride?.let { return it(expected, startEpoch) }
            if (!pairingStillCurrent(expected, startEpoch)) throw JournalBrowserIdentityException()
            val active = currentUpstream ?: throw IOException("session unusable")
            if (active.isPoisoned) throw IOException("session unusable")
            return active.loan()
        }

        override fun reconnectIfConfirmed() {
            // Mirrors PhoneApproval.reconnectIfConfirmed: no-op unless offline with a confirmed pairing.
            if (currentUpstream != null || removed || storedPairing == null) return
            onReconnect()
        }
    }

    private class FakeKeyedUpstream(
        private val tag: String,
        private val intercept: (path: String, sink: BrowserResponseSink) -> Boolean,
    ) : JournalBrowserUpstream {
        val streamsOpened = AtomicInteger(0)
        val probeRequests = AtomicInteger(0)
        @Volatile var intact = true
        @Volatile var guardIntact = true
        @Volatile var poisonPool = false
        private val closedLatch = CountDownLatch(1)

        override val isPoisoned: Boolean
            get() = poisonPool || closedLatch.count == 0L

        fun loan(): JournalBrowserUpstream = object : JournalBrowserUpstream {
            private val loanClosed = AtomicBoolean(false)
            override val isPoisoned: Boolean
                get() = loanClosed.get() || this@FakeKeyedUpstream.isPoisoned

            override fun close() {
                loanClosed.set(true)
            }

            override fun request(
                method: String,
                path: String,
                headers: Map<String, String>,
                body: ByteArray?,
            ): BrowserHttpResponse {
                if (isPoisoned) throw IOException("session unusable")
                return this@FakeKeyedUpstream.request(method, path, headers, body)
            }

            override fun requestStreaming(
                method: String,
                path: String,
                headers: List<Pair<String, String>>,
                bodySource: BrowserRequestBodySource?,
                responseSink: BrowserResponseSink,
            ) {
                if (isPoisoned) throw IOException("session unusable")
                this@FakeKeyedUpstream.requestStreaming(method, path, headers, bodySource, responseSink)
            }
        }

        override fun request(
            method: String,
            path: String,
            headers: Map<String, String>,
            body: ByteArray?,
        ): BrowserHttpResponse = when (path.substringBefore('?')) {
            "/app/health" -> {
                val language = headers.entries.firstOrNull { it.key.equals("X-Solstone-Locale", ignoreCase = true) }?.value
                BrowserHttpResponse(
                    status = 200,
                    headers = listOf("Content-Type" to "text/html; charset=utf-8"),
                    body = """<!DOCTYPE html><html lang="$language"><body>health report</body></html>""".encodeToByteArray(),
                )
            }
            "/probe" -> {
                probeRequests.incrementAndGet()
                BrowserHttpResponse(
                    status = 200,
                    headers = listOf("Content-Type" to "text/plain; charset=utf-8"),
                    body = tag.encodeToByteArray(),
                )
            }
            else -> BrowserHttpResponse(
                status = 200,
                headers = listOf("Content-Type" to "text/html; charset=utf-8"),
                body = PAGE_HTML.encodeToByteArray(),
            )
        }

        override fun requestStreaming(
            method: String,
            path: String,
            headers: List<Pair<String, String>>,
            bodySource: BrowserRequestBodySource?,
            responseSink: BrowserResponseSink,
        ) {
            val cleanPath = path.substringBefore('?')
            if (intercept(cleanPath, responseSink)) return
            if (cleanPath != "/sse/events") {
                super.requestStreaming(method, path, headers, bodySource, responseSink)
                return
            }
            streamsOpened.incrementAndGet()
            responseSink.onStatusAndHeaders(
                200,
                "OK",
                listOf(
                    "Content-Type" to "text/event-stream",
                    "Cache-Control" to "no-store",
                    "Transfer-Encoding" to "chunked",
                ),
            )
            val event = "retry: 50\n\ndata: hello\n\n".encodeToByteArray()
            responseSink.onBodyChunk(event, 0, event.size)
            closedLatch.await(60, TimeUnit.SECONDS)
            throw IOException("carrier closed")
        }

        override fun close() {
            intact = false
            closedLatch.countDown()
        }

        private companion object {
            const val PAGE_HTML = """<!DOCTYPE html><html><body><p>journal</p>
<script>new EventSource('/sse/events');</script></body></html>"""
        }
    }

    private fun resizeWindow(size: String) {
        if (originalWidthPx == null) {
            val res = context.resources
            originalWidthPx = res.displayMetrics.widthPixels
            originalScreenWidthDp = res.configuration.screenWidthDp
            originalOrientation = res.configuration.orientation
        }
        runShell("wm size $size")
        val width = size.substringBefore('x').toInt()
        waitUntil("window $size", 15_000) { context.resources.displayMetrics.widthPixels == width }
        instrumentation.waitForIdleSync()
    }

    private fun runShell(command: String) {
        ParcelFileDescriptor.AutoCloseInputStream(
            instrumentation.uiAutomation.executeShellCommand(command),
        ).use { it.readBytes() }
    }

    private fun <T> onMain(block: () -> T): T {
        val out = AtomicReference<T>()
        instrumentation.runOnMainSync { out.set(block()) }
        return out.get()
    }

    private fun page(): WebView? = onMain {
        val global = Class.forName("android.view.WindowManagerGlobal").getMethod("getInstance").invoke(null)
        val roots = global.javaClass.getDeclaredField("mViews").apply { isAccessible = true }.get(global) as List<*>
        fun find(view: View): WebView? {
            if (view is WebView && view.isAttachedToWindow && view.width > 0 && view.height > 0) return view
            if (view is ViewGroup) for (i in 0 until view.childCount) find(view.getChildAt(i))?.let { return it }
            return null
        }
        var target: WebView? = null
        roots.filterIsInstance<View>().forEach { find(it)?.let { found -> target = found } }
        target
    }

    private fun awaitDrawn(web: WebView) {
        evaluate(web, "1")
        val drawn = CountDownLatch(1)
        onMain {
            web.postVisualStateCallback(
                0,
                object : WebView.VisualStateCallback() {
                    override fun onComplete(requestId: Long) = drawn.countDown()
                },
            )
        }
        assertTrue("the page was not drawn", drawn.await(10, TimeUnit.SECONDS))
    }

    private fun evaluate(web: WebView, script: String): String? {
        val answer = AtomicReference<String?>()
        val answered = CountDownLatch(1)
        onMain {
            web.evaluateJavascript(script) {
                answer.set(it)
                answered.countDown()
            }
        }
        assertTrue("the page did not answer", answered.await(10, TimeUnit.SECONDS))
        return answer.get()
    }

    private companion object {
        const val UNFOLDED = "2200x2000"
    }
}
