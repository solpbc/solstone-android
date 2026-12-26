// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.Manifest
import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.rule.GrantPermissionRule
import androidx.test.platform.app.InstrumentationRegistry
import app.solstone.core.identity.GraphRevisions
import app.solstone.core.identity.PairingGeneration
import app.solstone.core.identity.PairingGraphSnapshot
import app.solstone.core.model.IdentityState
import app.solstone.core.model.PairedHome
import app.solstone.core.pl.browser.BrowserHttpResponse
import app.solstone.core.pl.browser.BrowserRequestBodySource
import app.solstone.core.pl.browser.BrowserResponseSink
import app.solstone.core.pl.browser.BrowserTerminalClass
import app.solstone.core.pl.browser.BrowserTerminalReason
import app.solstone.core.pl.browser.JournalBrowserOriginKeeper
import app.solstone.core.pl.browser.JournalBrowserOriginRecord
import app.solstone.core.pl.browser.JournalBrowserOriginStore
import app.solstone.core.pl.browser.JournalBrowserSession
import app.solstone.core.pl.browser.JournalBrowserUpstream
import app.solstone.platform.work.syncStores
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The journal's origin lasts the pairing, and its listener outlives the page in the real sheet.
 *
 * The page opens `EventSource('/sse/events')` as the journal does, and reconnects by itself. When
 * the sheet closes, or the session ends under it, another app spinning on the port must never be
 * handed one of its requests.
 */
@RunWith(AndroidJUnit4::class)
class JournalSheetOriginRuntimeTest {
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
    private val loadedUrls = CopyOnWriteArrayList<String>()
    private val sessions = CopyOnWriteArrayList<JournalBrowserSession>()
    private val latestSession = AtomicReference<JournalBrowserSession?>()
    private val streamsOpened = AtomicInteger(0)
    private val keeper = JournalBrowserOriginKeeper(MemoryOriginStore())
    private var upstreamFactory: () -> JournalBrowserUpstream = { LiveChannelUpstream(streamsOpened) }

    internal class MemoryOriginStore : JournalBrowserOriginStore {
        @Volatile var record: JournalBrowserOriginRecord? = null
        override fun read() = record
        override fun write(record: JournalBrowserOriginRecord) { this.record = record }
        override fun clear() { record = null }
    }

    @Before
    fun setUp() {
        resetObserverRuntime()
        resetPersistence(context)
        syncStores(context).journalConfirmationStore.confirm("client-fp")
        PhoneJournalTestHooks.onLoadUrl = { loadedUrls.add(it) }
        PhoneJournalTestHooks.pairingSnapshotOverride = committedSnapshot()
        PhoneJournalTestHooks.sessionOverride = {
            val session = JournalBrowserSession(
                pairing = { PairingGeneration("inst1", "sha256:cert") },
                accessStillCurrent = { true },
                upstreamFactory = { upstreamFactory() },
                diag = {},
                originKeeper = keeper,
            )
            sessions.add(session)
            latestSession.set(session)
            LiveJournalSheetSession(session)
        }
    }

    @After
    fun tearDown() {
        resetObserverRuntime()
        PhoneJournalTestHooks.reset()
        sessions.forEach { runCatching { it.stop() } }
        keeper.clear()
    }

    @Test
    fun compatibleJournalOpensNativeLockSettingsWithoutAPin() {
        ActivityScenario.launch(PhoneShellActivity::class.java).use { scenario ->
            openAndAwaitLiveChannel()
            val web = requireNotNull(findDialogWebView())
            scenario.onActivity {
                web.evaluateJavascript(
                    """window.solDashboardLock = {deviceState(state) {
                        if (state.supported && !state.enabled && !state.unlocked) {
                            window.solstoneJournalHost.send({type:'dashboardLock.openSettings', id:'settings', version:1});
                        }
                    }};
                    window.solstoneJournalHost.send({type:'dashboardLock.policy', id:'policy', version:1,
                        pinEnabled:false, timeoutSeconds:300});""", null,
                )
            }
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodesWithText("dashboard lock").fetchSemanticsNodes().isNotEmpty()
            }
            // A trip to the native setting retains the original page and its live request.
            // The settings dialog and the retained journal sheet each have a close button.
            composeRule.onNode(hasText("close") and !hasTestTag("journalSheetClose")).performClick()
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodesWithText("dashboard lock").fetchSemanticsNodes().isEmpty()
            }
            assertEquals(web, findDialogWebView())
            assertEquals(1, streamsOpened.get())
            closeSheet()
        }
    }

    /**
     * An open tile follows the sheet's page lock: the page's host script reports its cover and the owner's
     * real input, counted as the page counts it (trusted events on an uncovered page), not the shell's.
     */
    @Test
    fun theSheetPageReportsItsCoverAndTheOwnersRealInput() {
        ActivityScenario.launch(PhoneShellActivity::class.java).use { scenario ->
            openAndAwaitLiveChannel()
            val web = requireNotNull(findDialogWebView())
            val inputs = AtomicInteger(0)
            lateinit var lock: DashboardDeviceLock
            scenario.onActivity {
                lock = it.dashboardLock
                lock.onPageInput = { inputs.incrementAndGet() }
            }
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            fun covered(): Boolean {
                var value = true
                instrumentation.runOnMainSync { value = lock.pageCovered }
                return value
            }
            fun js(script: String) = scenario.onActivity { web.evaluateJavascript(script, null) }
            fun tap() = instrumentation.runOnMainSync {
                val t = android.os.SystemClock.uptimeMillis()
                val x = web.width / 2f
                val y = web.height / 2f
                for (action in listOf(android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_UP)) {
                    val event = android.view.MotionEvent.obtain(t, t, action, x, y, 0)
                    web.dispatchTouchEvent(event)
                    event.recycle()
                }
            }
            composeRule.waitUntil(10_000) { !covered() }
            // The sheet's tile.open reaches the shell through the dialog's wrapped context.
            scenario.onActivity { assertSame(it, web.context.phoneShell()) }
            js("document.documentElement.setAttribute('data-dashboard-covered', '')")
            composeRule.waitUntil(10_000) { covered() }
            tap()
            Thread.sleep(1_500)
            assertEquals("a covered page counts no input", 0, inputs.get())
            js("document.documentElement.removeAttribute('data-dashboard-covered')")
            composeRule.waitUntil(10_000) { !covered() }
            tap()
            composeRule.waitUntil(10_000) { inputs.get() > 0 }
            val counted = inputs.get()
            Thread.sleep(1_100)
            js("window.dispatchEvent(new PointerEvent('pointerdown')); window.dispatchEvent(new KeyboardEvent('keydown'))")
            Thread.sleep(1_500)
            assertEquals("a script's own events are not the owner's", counted, inputs.get())
            // The page's real lock, which the page itself dispatches, closes an open tile.
            val locks = AtomicInteger(0)
            scenario.onActivity { lock.onLock = { locks.incrementAndGet() } }
            js("window.dispatchEvent(new Event('sol-dashboard-lock-engaged'))")
            composeRule.waitUntil(10_000) { locks.get() == 1 }
            js("window.dispatchEvent(new Event('sol-dashboard-locked'))") // a cover alone is not a lock
            Thread.sleep(1_500)
            assertEquals("a cover is not a lock", 1, locks.get())
            closeSheet()
        }
    }

    /** Interactive proof on an isolated emulator with a screen lock. Confirm the three system prompts. */
    @Test
    fun systemConfirmationEnablesRelocksAndDisablesTheSameLiveView() {
        org.junit.Assume.assumeTrue(
            InstrumentationRegistry.getArguments().getString("interactiveDashboardLock") == "1" &&
                context.getSystemService(android.app.KeyguardManager::class.java).isDeviceSecure,
        )
        val prefs = context.getSharedPreferences("dashboard-lock", Context.MODE_PRIVATE)
        org.junit.Assume.assumeFalse(prefs.getBoolean("enabled", false))
        ActivityScenario.launch(PhoneShellActivity::class.java).use { scenario ->
            openAndAwaitLiveChannel()
            val web = requireNotNull(findDialogWebView())
            fun js(script: String) = scenario.onActivity { web.evaluateJavascript(script, null) }
            fun state(expected: String) = composeRule.waitUntil(60_000) {
                var title: String? = null
                InstrumentationRegistry.getInstrumentation().runOnMainSync { title = web.title }
                title == expected
            }
            fun openSetting() {
                js("window.solstoneJournalHost.send({type:'dashboardLock.openSettings', id:'settings', version:1})")
                composeRule.waitUntil(10_000) {
                    composeRule.onAllNodesWithText("dashboard lock").fetchSemanticsNodes().isNotEmpty()
                }
                composeRule.onNodeWithContentDescription("use device unlock").performClick()
            }
            js("""window.solDashboardLock = {deviceState(s) {
                    document.title = [s.supported,s.enabled,s.unlocked].join('/');
                }};
                window.solstoneJournalHost.send({type:'dashboardLock.policy', id:'policy', version:1,
                    pinEnabled:true, timeoutSeconds:60});""")
            state("true/false/false")
            openSetting()
            state("true/true/true")
            js("window.solstoneJournalHost.send({type:'dashboardLock.lock', id:'manual', version:1})")
            state("true/true/false")
            state("true/true/true")
            openSetting()
            state("true/false/false")
            assertEquals(web, findDialogWebView())
            assertFalse(prefs.getBoolean("enabled", false))
        }
    }

    @Test
    fun deviceOnlyLockPausesForALegacyJournalAfterCredentialRemoval() {
        org.junit.Assume.assumeFalse(context.getSystemService(android.app.KeyguardManager::class.java).isDeviceSecure)
        val prefs = context.getSharedPreferences("dashboard-lock", Context.MODE_PRIVATE)
        prefs.edit().putBoolean("enabled", true).commit()
        try {
            ActivityScenario.launch(PhoneShellActivity::class.java).use {
                openAndAwaitLiveChannel()
                composeRule.onNodeWithText("your journal dashboard is locked").assertDoesNotExist()
                val web = requireNotNull(findDialogWebView())
                assertFalse(web.importantForAccessibility == View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS)
                closeSheet()
            }
        } finally {
            prefs.edit().remove("enabled").commit()
        }
    }

    @Test
    fun keepsTheSameDocumentAcrossSheetDismissal() {
        ActivityScenario.launch(PhoneShellActivity::class.java).use { scenario ->
            openAndAwaitLiveChannel()
            val web = requireNotNull(findDialogWebView())
            val script = """(() => {
                const h = window.solstoneJournalHost;
                let n = 0;
                const send = (type, s) => h.send({type, id:String(++n), version:1,
                    sequence:n, session:s?.session, answers:s?.sequence, state:'content'});
                function settle(s) {
                    if (s?.visibility === 'hidden') window.hiddenOnce = true;
                    if (s?.visibility === 'visible') {
                        if (window.hiddenOnce) {
                            window.prove = () => send('continuity.settled',h.continuity);
                            send('continuity.settled',{...s, sequence:s.sequence - 1});
                            document.title = 'fenced';
                            return;
                        }
                        send('continuity.settled',s);
                    }
                    document.title = s?.visibility || 'unsupported';
                }
                window.addEventListener('solstone-journal-continuity',e => settle(e.detail));
                send('continuity.ready',h.continuity).then(settle);
                document.body.innerHTML = '<details open><summary>A</summary><input value="draft"></details><div style="height:3000px"></div>';
                scrollTo(0,200);
            })()"""
            scenario.onActivity { web.evaluateJavascript(script, null) }
            composeRule.waitUntil(10_000) {
                var ready = false
                scenario.onActivity { ready = web.title in listOf("visible", "unsupported") }
                ready
            }
            closeSheet()
            composeRule.onNodeWithTag("journalMarkPill").performClick()
            composeRule.waitUntil(10_000) { findDialogWebView() != null }
            assertEquals(web, findDialogWebView())
            assertEquals(1, loadedUrls.size)
            composeRule.waitUntil(10_000) {
                var waiting = false
                scenario.onActivity { waiting = web.title == "fenced" }
                waiting
            }
            scenario.onActivity {
                assertEquals(0f, web.alpha)
                assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS, web.importantForAccessibility)
                web.evaluateJavascript("window.prove()", null)
            }
            val intact = java.util.concurrent.atomic.AtomicBoolean()
            composeRule.waitUntil(10_000) {
                scenario.onActivity {
                    web.evaluateJavascript(
                        "document.querySelector('details').open && " +
                            "document.querySelector('input').value === 'draft' && scrollY > 0",
                    ) { intact.set(it == "true" && web.alpha == 1f) }
                }
                intact.get()
            }
            scenario.onActivity {
                assertTrue(it.dashboardLock.canRevealTile)
                it.dashboardLock.onScreenOff(interactive = true)
                assertTrue(it.dashboardLock.resumed)
                assertFalse(it.dashboardLock.canRevealTile)
            }
            composeRule.waitUntil(10_000) {
                var checking = false
                scenario.onActivity {
                    web.evaluateJavascript("window.prove()", null)
                    checking = it.dashboardLock.canRevealTile && web.alpha == 1f
                }
                checking
            }
            closeSheet()
            // A link wins over the retained document, even if the target has no continuity script.
            scenario.onActivity { assertTrue(it.openJournalAt("/app/sources/#add")) }
            composeRule.waitUntil(10_000) {
                val next = findDialogWebView() ?: return@waitUntil false
                var opened = false
                scenario.onActivity {
                    opened = next !== web && next.alpha == 1f && next.url?.endsWith("/app/sources/#add") == true
                }
                opened
            }
            closeSheet()
        }
    }

    @Test
    fun pauseShieldsTheViewEvenWithoutADocumentPort() {
        ActivityScenario.launch(PhoneShellActivity::class.java).use { scenario ->
            openAndAwaitLiveChannel()
            val web = requireNotNull(findDialogWebView())
            scenario.onActivity {
                val lock = it.dashboardLock
                lock.activePort = null
                lock.onPause()
                assertEquals(0f, web.alpha)
                assertFalse(web.isFocusable)
                assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS, web.importantForAccessibility)
                lock.onResume()
            }
            closeSheet()
        }
    }

    @Test
    fun joiningWhilePausedNeedsProofOnResume() {
        ActivityScenario.launch(PhoneShellActivity::class.java).use { scenario ->
            openAndAwaitLiveChannel()
            val web = requireNotNull(findDialogWebView())
            scenario.onActivity {
                it.dashboardLock.onPause()
                web.evaluateJavascript("""(() => {
                    const h = window.solstoneJournalHost;
                    let n = 0;
                    const send = (type, state) => h.send({type, id:String(++n), version:1,
                        sequence:n, session:h.continuity.session, answers:h.continuity.sequence, state});
                    window.addEventListener('solstone-journal-continuity',e => {
                        if (e.detail.visibility === 'visible') send('continuity.settled','unverified');
                        document.title = e.detail.visibility;
                    });
                    window.prove = () => send('continuity.settled','locked');
                    send('continuity.ready');
                })()""", null)
            }
            fun awaitTitle(title: String) = composeRule.waitUntil(10_000) {
                var found = false
                scenario.onActivity { found = web.title == title }
                found
            }
            awaitTitle("hidden")
            scenario.onActivity { it.dashboardLock.onResume() }
            awaitTitle("visible")
            scenario.onActivity {
                assertEquals(0f, web.alpha)
                assertFalse(web.isFocusable)
                web.evaluateJavascript("window.prove()", null)
            }
            composeRule.waitUntil(10_000) {
                var revealed = false
                scenario.onActivity { revealed = web.alpha == 1f }
                revealed
            }
            closeSheet()
        }
    }

    @Test
    fun theOriginIsKeptWhenTheSheetClosesAndOpensAgain() {
        ActivityScenario.launch(PhoneShellActivity::class.java).use {
            val first = openAndAwaitLiveChannel()
            closeSheet()
            val second = openAndAwaitLiveChannel()
            assertEquals(first, second)
            closeSheet()
        }
    }

    @Test
    fun closingTheSheetUnderALiveChannelHandsNothingToAnotherApp() {
        ActivityScenario.launch(PhoneShellActivity::class.java).use {
            val origin = openAndAwaitLiveChannel()
            Squatter(origin.port).use { squatter ->
                closeSheet()
                Thread.sleep(2_000)
                assertFalse("the port stays ours while the origin is in use", squatter.bound.get())
                assertEquals("handed: ${squatter.heads}", 0, squatter.received.get())

                // The next open is served from the port the process kept.
                assertEquals(origin, openAndAwaitLiveChannel())
                closeSheet()
                assertEquals("handed: ${squatter.heads}", 0, squatter.received.get())
            }
        }
    }

    @Test
    fun aSessionEndedUnderALiveChannelHandsNothingToAnotherApp() {
        ActivityScenario.launch(PhoneShellActivity::class.java).use {
            val origin = openAndAwaitLiveChannel()
            Squatter(origin.port).use { squatter ->
                latestSession.get()!!.triggerTerminal(
                    BrowserTerminalReason(BrowserTerminalClass.SESSION_CARRIER_LOSS),
                )
                // The pane swaps to its failure card, which destroys the web view.
                composeRule.waitUntil(10_000) {
                    composeRule.onAllNodesWithText("try again").fetchSemanticsNodes().isNotEmpty()
                }
                Thread.sleep(2_000)
                assertFalse("the port stays ours while the origin is in use", squatter.bound.get())
                assertEquals("handed: ${squatter.heads}", 0, squatter.received.get())
            }
            closeSheet()
        }
    }

    /** The page is still asking as its connection ends. None of that may reach whoever takes the port next. */
    @Test
    fun aBusyPageReachesNobodyOnceItsConnectionEnds() {
        ActivityScenario.launch(PhoneShellActivity::class.java).use {
            val origin = openAndAwaitLiveChannel()
            val web = checkNotNull(findDialogWebView())
            // Several at a time, so that some are always on their way.
            val ask = "setInterval(() => { for (let i = 0; i < 4; i++) fetch('/x').catch(() => {}); }, 20)"
            it.onActivity { web.evaluateJavascript(ask, null) }
            Thread.sleep(1_000)
            Squatter(origin.port).use { squatter ->
                InstrumentationRegistry.getInstrumentation().runOnMainSync { keeper.retire() }
                composeRule.waitUntil(15_000) { squatter.bound.get() }
                Thread.sleep(3_000)
                assertEquals("handed: ${squatter.heads}", 0, squatter.received.get())
            }
        }
    }

    @Test
    fun retiringAdmissionKeepsThePortUntilThePageIsDisposed() {
        ActivityScenario.launch(PhoneShellActivity::class.java).use {
            val origin = openAndAwaitLiveChannel()
            // Hold disposal back until the listener has been checked. The release must
            // then happen without a sheet dismissal or another frame from Compose.
            Squatter(origin.port).use { squatter ->
                InstrumentationRegistry.getInstrumentation().runOnMainSync {
                    keeper.retire()
                    Thread.sleep(500)
                    assertFalse("there is still a page on this port", squatter.bound.get())
                }
                composeRule.waitUntil(15_000) { squatter.bound.get() }
                Thread.sleep(2_000)
                assertEquals("handed: ${squatter.heads}", 0, squatter.received.get())
            }
        }
    }

    @Test
    fun journalErrorPagesRemainVisibleWhateverTheirHttpStatus() {
        for (status in listOf(404, 500, 502, 504)) {
            launchErrorPage(status).use {
                composeRule.waitUntil(10_000) {
                    val view = findDialogWebView() ?: return@waitUntil false
                    var rendered = false
                    InstrumentationRegistry.getInstrumentation().runOnMainSync {
                        rendered = view.progress == 100 && view.title == "journal-response-$status"
                    }
                    rendered
                }
                assertEquals(0, composeRule.onAllNodesWithText("try again").fetchSemanticsNodes().size)
                closeSheet()
            }
        }
    }

    @Test
    fun transportFailureStillShowsTheAppsRetryAction() {
        launchErrorPage(null).use {
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodesWithText("try again").fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals(null, findDialogWebView())
            closeSheet()
        }
    }

    private fun launchErrorPage(status: Int?): ActivityScenario<PhoneShellActivity> {
        upstreamFactory = {
            object : JournalBrowserUpstream {
                override val isPoisoned: Boolean get() = false
                override fun request(
                    method: String,
                    path: String,
                    headers: Map<String, String>,
                    body: ByteArray?,
                ): BrowserHttpResponse {
                    val isLink = path.startsWith("/app/open/")
                    if (isLink && status == null) throw IOException("fixture transport failure")
                    val code = if (isLink) requireNotNull(status) else 200
                    return BrowserHttpResponse(
                        status = code,
                        headers = listOf("Content-Type" to "text/html; charset=utf-8"),
                        body = "<!doctype html><title>journal-response-$code</title><p>fixture page</p>".encodeToByteArray(),
                    )
                }
                override fun close() {}
            }
        }
        val scenario = ActivityScenario.launch(PhoneShellActivity::class.java)
        try {
            val urlsBefore = loadedUrls.size
            composeRule.onNodeWithTag("journalMarkPill").performClick()
            composeRule.waitUntil(10_000) {
                if (loadedUrls.size <= urlsBefore) return@waitUntil false
                val view = findDialogWebView() ?: return@waitUntil false
                var ready = false
                InstrumentationRegistry.getInstrumentation().runOnMainSync {
                    ready = view.progress == 100 && view.title == "journal-response-200"
                }
                ready
            }
            val webView = requireNotNull(findDialogWebView())
            scenario.onActivity {
                webView.evaluateJavascript("location.assign('/app/open/fixture')", null)
            }
            return scenario
        } catch (failure: Throwable) {
            scenario.close()
            throw failure
        }
    }

    private fun findDialogWebView(): WebView? {
        var target: WebView? = null
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val global = Class.forName("android.view.WindowManagerGlobal").getMethod("getInstance").invoke(null)
            val viewsField = global.javaClass.getDeclaredField("mViews").apply { isAccessible = true }
            val roots = when (val raw = viewsField.get(global)) {
                is List<*> -> raw.filterIsInstance<View>()
                is Array<*> -> raw.filterIsInstance<View>()
                else -> emptyList()
            }
            fun find(view: View): WebView? {
                if (view is WebView && view.isAttachedToWindow && view.width > 0 && view.height > 0) return view
                if (view is ViewGroup) {
                    for (i in 0 until view.childCount) find(view.getChildAt(i))?.let { return it }
                }
                return null
            }
            for (root in roots) find(root)?.let { target = it }
        }
        return target
    }

    private fun openAndAwaitLiveChannel(): URI {
        val urlsBefore = loadedUrls.size
        val streamsBefore = streamsOpened.get()
        composeRule.onNodeWithTag("journalMarkPill").performClick()
        composeRule.waitUntil(15_000) { loadedUrls.size > urlsBefore && streamsOpened.get() > streamsBefore }
        return URI(loadedUrls.last())
    }

    private fun closeSheet() {
        composeRule.onNodeWithTag("journalSheetClose").performClick()
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithTag("journalSheetClose").fetchSemanticsNodes().isEmpty()
        }
    }

    /** A page holding the journal's live channel open, and the channel itself. */
    internal class LiveChannelUpstream(private val streamsOpened: AtomicInteger) : JournalBrowserUpstream {
        private val closed = CountDownLatch(1)
        override val isPoisoned: Boolean get() = false

        override fun request(
            method: String,
            path: String,
            headers: Map<String, String>,
            body: ByteArray?,
        ): BrowserHttpResponse = BrowserHttpResponse(
            status = 200,
            headers = listOf("Content-Type" to "text/html; charset=utf-8"),
            body = PAGE.encodeToByteArray(),
        )

        override fun requestStreaming(
            method: String,
            path: String,
            headers: List<Pair<String, String>>,
            bodySource: BrowserRequestBodySource?,
            responseSink: BrowserResponseSink,
        ) {
            if (path.substringBefore('?') != "/sse/events") {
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
            val event = "retry: 20\n\ndata: hello\n\n".encodeToByteArray()
            responseSink.onBodyChunk(event, 0, event.size)
            closed.await(60, TimeUnit.SECONDS)
            throw IOException("carrier closed")
        }

        override fun close() {
            closed.countDown()
        }

        private companion object {
            const val PAGE = """<!DOCTYPE html><html><body><p>journal</p>
<script>new EventSource('/sse/events');</script></body></html>"""
        }
    }

    /** Another app spinning on `bind()` for the port, counting every connection it is handed. */
    internal class Squatter(private val port: Int) : AutoCloseable {
        val received = AtomicInteger(0)
        val heads = CopyOnWriteArrayList<String>()
        val bound = AtomicBoolean(false)
        private val running = AtomicBoolean(true)
        private val thread = Thread({ run() }, "squatter").apply {
            isDaemon = true
            start()
        }

        private fun run() {
            var server: ServerSocket? = null
            while (running.get() && server == null) {
                val tried = ServerSocket()
                server = try {
                    tried.reuseAddress = true
                    tried.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port))
                    tried
                } catch (_: IOException) {
                    // Thousands of tries a second, left open, use up every file handle the app has.
                    tried.close()
                    null
                }
            }
            server ?: return
            server.use { ss ->
                bound.set(true)
                ss.soTimeout = 50
                while (running.get()) {
                    try {
                        ss.accept().use { client ->
                            received.incrementAndGet()
                            client.soTimeout = 2_000
                            val head = try {
                                val buf = ByteArray(256)
                                val n = client.getInputStream().read(buf)
                                if (n <= 0) "no bytes (eof)" else String(buf, 0, n).substringBefore("\r\n")
                            } catch (_: SocketTimeoutException) {
                                "no bytes (timeout)"
                            }
                            heads.add(head)
                        }
                    } catch (_: SocketTimeoutException) {
                    }
                }
            }
        }

        override fun close() {
            running.set(false)
            thread.join(5_000)
        }
    }

    internal companion object {
        fun committedSnapshot(): PairingGraphSnapshot.Committed {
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
    }
}
