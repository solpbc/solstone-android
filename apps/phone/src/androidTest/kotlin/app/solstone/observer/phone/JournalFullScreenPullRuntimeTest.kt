// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.Manifest
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.webkit.WebView
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.core.graphics.Insets
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import app.solstone.core.i18n.phoneText
import app.solstone.core.identity.GraphRevisions
import app.solstone.core.identity.PairingGeneration
import app.solstone.core.identity.PairingGraphSnapshot
import app.solstone.core.model.IdentityState
import app.solstone.core.model.PairedHome
import app.solstone.core.pl.browser.BrowserHttpResponse
import app.solstone.core.pl.browser.JournalBrowserSession
import app.solstone.core.pl.browser.JournalBrowserUpstream
import app.solstone.core.push.NoticeProbe
import app.solstone.core.push.noticeScope
import app.solstone.observer.formfactor.phone.EXTRA_PHONE_ROUTE
import app.solstone.observer.formfactor.phone.PhoneRoute
import app.solstone.observer.formfactor.phone.encodePhoneRoute
import app.solstone.platform.work.syncStores
import java.io.IOException
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class JournalFullScreenPullRuntimeTest {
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
    private val failTransport = AtomicBoolean(false)
    private val pageHtml = AtomicReference(DEFAULT_PULL_HTML)
    private val contentType = AtomicReference("text/html; charset=utf-8")

    @Before
    fun setUp() {
        resetObserverRuntime()
        resetPersistence(context)
        syncStores(context).journalConfirmationStore.confirm("client-fp")
        syncStores(context).pairingRefusalStore?.markAuthorized(PairingGeneration("test-instance", "client-fp"))
        PhoneHeldSocialJoinStore(context).clear()
        history.clear()
        sessions.clear()
        createdWebViews.clear()
        failTransport.set(false)
        pageHtml.set(DEFAULT_PULL_HTML)
        contentType.set("text/html; charset=utf-8")
        PhoneJournalTestHooks.onVisitedHistory = { url, canGoBack -> history.add(url to canGoBack) }
        PhoneJournalTestHooks.onWebViewCreated = { createdWebViews.add(it) }
        PhoneJournalTestHooks.pairingSnapshotOverride = committedSnapshot()
        PhoneJournalTestHooks.sessionOverride = {
            val session = JournalBrowserSession(
                pairing = { PairingGeneration("inst1", "sha256:cert") },
                accessStillCurrent = { true },
                upstreamFactory = { ScriptedUpstream(failTransport, pageHtml, contentType) },
                diag = {},
            )
            sessions.add(session)
            LiveJournalSheetSession(session)
        }
    }

    @After
    fun tearDown() {
        PhoneHeldSocialJoinStore(context).clear()
        resetObserverRuntime()
        PhoneJournalTestHooks.reset()
        sessions.forEach { runCatching { it.stop() } }
        sessions.clear()
        history.clear()
        createdWebViews.clear()
    }

    @Test
    fun topBarPullClosesAndShortPullSpringsBackWithMonotonicTravel() {
        withAnimationsEnabled {
            ActivityScenario.launch(PhoneShellActivity::class.java).use { scenario ->
                openJournalAndAwaitReady()
                val bar = composeRule.onNodeWithTag("phoneJournalFullBar").getBoundsInRoot()
                val density = composeRule.density.density
                val startX = ((bar.left + bar.right) / 2f).value * density
                val startY = ((bar.top + bar.bottom) / 2f).value * density
                val height = rootHeight(scenario).toFloat()

                // Short slow pull (< 22%) springs back and leaves journal open.
                dragOnScreen(startX, startY, startX, startY + height * 0.12f, steps = 10, holdBeforeUpMs = 130L)
                composeRule.waitForIdle()
                assertTrue("short pull must keep journal open", isJournalOpen())

                // Pull past 22% from bar closes cleanly.
                dragOnScreen(startX, startY, startX, startY + height * 0.35f, steps = 12, holdBeforeUpMs = 0L)
                awaitJournalClosed()
            }
        }
    }

    @Test
    fun pageAtTopPullClosesAndHardScrollToTopDoesNotCloseUntilFreshTouch() {
        withAnimationsEnabled {
            ActivityScenario.launch(PhoneShellActivity::class.java).use { scenario ->
                openJournalAndAwaitReady()
                val web = requireNotNull(findWebView())
                val loc = viewScreenCenter(web)
                val height = rootHeight(scenario).toFloat()

                // Scroll the document down first so it is not at its top.
                scrollUntil(web, 600) { page, view -> page > 10 && view > 10 }

                // Hard downward drag from mid-page reaches top but MUST NOT close the journal.
                val holder = requireNotNull(findJournalHolder(web))
                val seen = ArrayList<String>(10)
                dragOnScreen(
                    startX = loc.first,
                    startY = loc.second - 150f,
                    endX = loc.first,
                    endY = loc.second + height * 0.45f,
                    steps = 10,
                    holdBeforeUpMs = 0L,
                    onAfterStep = {
                        instrumentation.runOnMainSync { seen.add("${web.scrollY}/${holder.pullOverlay?.offsetPx}") }
                    },
                )
                SystemClock.sleep(300)
                assertTrue("scroll reaching top on same touch must never close (scroll/pull at each step: $seen)", isJournalOpen())

                // Ensure at top now, then lift and perform a fresh downward pull while sampling
                // overlay translationY at every step to prove monotonic travel (no rawY/y oscillation).
                scrollUntil(web, 0) { page, view -> page == 0 && view == 0 }
                val sampledOffsets = ArrayList<Float>(16)
                dragOnScreen(
                    startX = loc.first,
                    startY = loc.second - 150f,
                    endX = loc.first,
                    endY = loc.second + height * 0.40f,
                    steps = 12,
                    holdBeforeUpMs = 0L,
                    onAfterStep = {
                        instrumentation.runOnMainSync {
                            holder.pullOverlay?.offsetPx?.let { sampledOffsets.add(it) }
                        }
                    },
                )
                awaitJournalClosed()
                assertTrue("expected non-empty offset samples during page pull", sampledOffsets.size >= 6)
                for (i in 1 until sampledOffsets.size) {
                    assertTrue(
                        "offsetPx must stay monotonic during page pull (step $i: ${sampledOffsets[i - 1]} -> ${sampledOffsets[i]})",
                        sampledOffsets[i] >= sampledOffsets[i - 1] - 1f,
                    )
                }
                assertTrue(
                    "page pull under live animations must visibly translate sheet (max=${sampledOffsets.max()})",
                    sampledOffsets.max() > height * 0.15f,
                )
            }
        }
    }

    @Test
    fun domProbeMatrixHonorsBlockedControlsSidewaysStripsWrappersOverlaysAndPinScreen() {
        pageHtml.set(PROBE_MATRIX_HTML)
        ActivityScenario.launch(PhoneShellActivity::class.java).use { scenario ->
            openJournalAndAwaitReady()
            val web = requireNotNull(findWebView())
            val height = rootHeight(scenario).toFloat()

            fun assertElementDenied(id: String) {
                val pt = elementScreenPoint(web, id)
                dragOnScreen(pt.first, pt.second, pt.first, pt.second + height * 0.38f, steps = 10, holdBeforeUpMs = 0L)
                SystemClock.sleep(200)
                assertTrue("pull starting on #$id must be denied", isJournalOpen())
            }

            // Blocked interactive / touch-action / sideways-strip elements must keep their drags.
            assertElementDenied("map")
            assertElementDenied("pace")
            assertElementDenied("cvs")
            assertElementDenied("dragItem")
            assertElementDenied("sideStrip")
            assertElementDenied("innerScroll")
            assertElementDenied("area")
            assertElementDenied("slider")

            // Text selection active denies pull.
            evalJs(web, """
                const r = document.createRange();
                r.selectNodeContents(document.getElementById('plain'));
                const s = window.getSelection(); s.removeAllRanges(); s.addRange(r); 'ok'
            """.trimIndent())
            assertElementDenied("plain")
            evalJs(web, "window.getSelection().removeAllRanges(); 'ok'")

            // Visible dialog without aria-modal denies pull.
            evalJs(web, "document.getElementById('dlg').hidden = false; 'ok'")
            assertElementDenied("plain")
            evalJs(web, "document.getElementById('dlg').hidden = true; 'ok'")

            // Visible status pane & diagnostic console deny pull.
            evalJs(web, "document.getElementById('status-pane').hidden = false; 'ok'")
            assertElementDenied("plain")
            evalJs(web, "document.getElementById('status-pane').hidden = true; 'ok'")

            evalJs(web, "document.getElementById('diagnostic-console').classList.add('visible'); 'ok'")
            assertElementDenied("plain")
            evalJs(web, "document.getElementById('diagnostic-console').classList.remove('visible'); 'ok'")

            // Journal PIN lock screen: input is denied, backdrop is pullable even when
            // has-managed-dialog remained on body when auto-lock engaged.
            evalJs(web, """
                document.body.classList.add('has-managed-dialog');
                document.documentElement.setAttribute('data-dashboard-covered', '');
                document.getElementById('dashboard-lock-screen').hidden = false; 'ok'
            """.trimIndent())
            assertElementDenied("pinInput")

            val pinBackdrop = elementScreenPoint(web, "pinBackdrop")
            dragOnScreen(pinBackdrop.first, pinBackdrop.second, pinBackdrop.first, pinBackdrop.second + height * 0.38f, steps = 10, holdBeforeUpMs = 0L)
            awaitJournalClosed()

            // Reopen and verify whole-page wrapper (.entities-container with horizontal overflow) STILL pulls down!
            openJournalAndAwaitReady()
            val web2 = requireNotNull(findWebView())
            val wrapperPt = elementScreenPoint(web2, "entitiesWrapper")
            dragOnScreen(wrapperPt.first, wrapperPt.second, wrapperPt.first, wrapperPt.second + height * 0.38f, steps = 10, holdBeforeUpMs = 0L)
            awaitJournalClosed()
        }
    }

    @Test
    fun longPressBeforeSlopNeverBecomesAPullAndNonHtmlFailsClosed() {
        ActivityScenario.launch(PhoneShellActivity::class.java).use { scenario ->
            openJournalAndAwaitReady()
            val web = requireNotNull(findWebView())
            val center = viewScreenCenter(web)
            val height = rootHeight(scenario).toFloat()
            val holdMs = ViewConfiguration.getLongPressTimeout().toLong() + 120L

            // Hold longer than system long-press timeout before dragging down -> denied for good.
            dragOnScreen(
                startX = center.first,
                startY = center.second - 150f,
                endX = center.first,
                endY = center.second + height * 0.38f,
                steps = 10,
                holdAfterDownMs = holdMs,
                holdBeforeUpMs = 0L,
            )
            SystemClock.sleep(250)
            assertTrue("long press must never pull the journal closed", isJournalOpen())

            // Persisted pageshow BFCache restore keeps the pull port ready after documentStarted().
            val holder = findJournalHolder(web)
            assertNotNull(holder)
            instrumentation.runOnMainSync { holder!!.pullPort?.documentStarted() }
            assertFalse(holder!!.pullPort!!.isReady)
            evalJs(web, "window.dispatchEvent(new PageTransitionEvent('pageshow', { persisted: true })); 'ok'")
            composeRule.waitUntil(5_000) { holder.pullPort?.isReady == true }

            composeRule.onNodeWithTag("journalSheetClose").performClick()
            awaitJournalClosed()
        }

        // Non-HTML document fails closed on page pull (bar + X still work).
        contentType.set("text/plain; charset=utf-8")
        pageHtml.set("plain text response")
        ActivityScenario.launch(PhoneShellActivity::class.java).use { scenario ->
            openJournalAndAwaitReady()
            val web = requireNotNull(findWebView())
            val center = viewScreenCenter(web)
            val height = rootHeight(scenario).toFloat()
            dragOnScreen(center.first, center.second - 150f, center.first, center.second + height * 0.38f, steps = 10)
            SystemClock.sleep(250)
            assertTrue("non-HTML page must fail closed on page pull", isJournalOpen())
            composeRule.onNodeWithTag("journalSheetClose").performClick()
            awaitJournalClosed()
        }
    }

    @Test
    fun nativeFailedCoverPullsDownAndJoinHeldBodyRefusesWhileTopBarWorks() {
        failTransport.set(true)
        ActivityScenario.launch(PhoneShellActivity::class.java).use { scenario ->
            composeRule.onNodeWithTag("journalMarkPill").performClick()
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodesWithTag("journalSheetFailed").fetchSemanticsNodes().isNotEmpty()
            }
            val failed = composeRule.onNodeWithTag("journalSheetFailed").fetchSemanticsNode().boundsInWindow
            val x = failed.center.x
            val y = failed.top + failed.height * 0.25f
            val height = rootHeight(scenario).toFloat()
            dragOnScreen(x, y, x, y + height * 0.38f, steps = 10)
            awaitJournalClosed()
        }

        // JoinHeld negative twin: body pull must NOT close, top bar X closes cleanly.
        failTransport.set(false)
        PhoneJournalTestHooks.socialStatusProbeOverride = {
            SocialStatusProbeResult.Held(JoinHeldReason.NeedsUpdate)
        }
        val plcRef = "at:space/did:plc:ewvi7nxzyoun6zhxrhs64oiz/app.solstone.memory.shared/3lbq2zvzm6c2a"
        val encodedRef = plcRef.replace("%", "%25").replace(":", "%3A").replace("/", "%2F")
        val joinIntent = Intent(
            Intent.ACTION_VIEW,
            android.net.Uri.parse("solstone://social/join?space=$encodedRef"),
        ).setClass(context, PhoneShellActivity::class.java)
        ActivityScenario.launch(PhoneShellActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val before = activity.intent
                activity.deliverIntentForTest(joinIntent)
                activity.intent = before
            }
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodesWithTag("journalJoinHeldPane").fetchSemanticsNodes().isNotEmpty()
            }
            val pane = composeRule.onNodeWithTag("journalJoinHeldPane").fetchSemanticsNode().boundsInWindow
            val x = pane.center.x
            val y = pane.top + pane.height * 0.25f
            val height = rootHeight(scenario).toFloat()
            dragOnScreen(x, y, x, y + height * 0.40f, steps = 10)
            SystemClock.sleep(250)
            assertTrue("JoinHeld body pull must fail closed", isJournalOpen())

            composeRule.onNodeWithTag("journalSheetClose").performClick()
            awaitJournalClosed()
        }
    }

    @Test
    fun backWithWebViewHistoryOverDetailStackGoesBackInWebViewBeforeClosing() {
        pageHtml.set(TWO_PAGE_HTML)
        PhoneJournalTestHooks.noticeProbeOverride = { NoticeProbe.PageReady }
        val snapshot = committedSnapshot()
        val scope = noticeScope(snapshot.home.instanceId, snapshot.home.clientCertFingerprint)
        ActivityScenario.launch(PhoneShellActivity::class.java).use { scenario ->
            // PhoneShellActivity only routes EXTRA_PHONE_ROUTE on !cold (onNewIntent), matching JournalFoldRuntimeTest.
            scenario.onActivity { activity ->
                val before = activity.intent
                activity.deliverIntentForTest(
                    Intent().putExtra(EXTRA_PHONE_ROUTE, encodePhoneRoute(PhoneRoute.Import)),
                )
                activity.intent = before
            }
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodesWithTag("phoneUp").fetchSemanticsNodes().isNotEmpty()
            }
            scenario.onActivity { activity ->
                val before = activity.intent
                activity.deliverIntentForTest(JournalPushPoster.buildLaunchIntent(context, "/app/health", scope))
                activity.intent = before
            }
            composeRule.waitUntil(10_000) {
                val atHealth = history.lastOrNull()?.let { (u, _) -> URI(u).path == "/app/health" } == true
                val web = findWebView()
                var ready = false
                if (atHealth && web != null) {
                    instrumentation.runOnMainSync { ready = web.progress == 100 && web.contentHeight > 0 }
                }
                ready
            }
            // Over a non-Home detail screen, X is spoken "close", not "show home".
            composeRule.onNodeWithContentDescription(phoneText("android.journal.close")).assertExists()

            // Navigate via a real user tap after the page has finished loading (matching JournalSheetBackRuntimeTest),
            // so Chromium pushes a real history entry instead of replacing it.
            tapWebViewCenter()
            composeRule.waitUntil(10_000) {
                val atSecond = history.lastOrNull()?.let { (u, back) -> URI(u).path == "/second" && back } == true
                val web = findWebView()
                var ready = false
                if (atSecond && web != null) {
                    instrumentation.runOnMainSync { ready = web.progress == 100 }
                }
                ready
            }
            composeRule.waitForIdle()
            assertTrue("journal must be open before first Back", isJournalOpen())

            // First Back walks WebView history back to "/app/health" without popping the detail stack.
            lateinit var activity: PhoneShellActivity
            scenario.onActivity { activity = it }
            pressSystemBackWhenFocused(activity, dialog = false)
            composeRule.waitUntil(10_000) {
                history.lastOrNull()?.let { (u, back) -> URI(u).path == "/app/health" && !back } == true
            }
            composeRule.waitForIdle()
            assertTrue("journal stays open after walking WebView history", isJournalOpen())

            // Second Back closes the journal and returns to the detail page.
            pressSystemBackWhenFocused(activity, dialog = false)
            awaitJournalClosed()
            composeRule.onNodeWithTag("phoneUp").assertExists()
        }
    }

    @Test
    fun realActionCancelPastThresholdSettlesBackForSwipeUpBarAndPage() {
        withAnimationsEnabled {
            ActivityScenario.launch(PhoneShellActivity::class.java).use { scenario ->
                val height = rootHeight(scenario).toFloat()

                // 1. Swipe up from pill past 30% (> 18%), then real ACTION_CANCEL -> stays closed on Home.
                composeRule.waitUntil(10_000) {
                    composeRule.onAllNodesWithTag("journalMarkPill").fetchSemanticsNodes().isNotEmpty()
                }
                val pill = composeRule.onNodeWithTag("journalMarkPill").fetchSemanticsNode().boundsInWindow
                dragOnScreen(
                    startX = pill.center.x,
                    startY = pill.center.y,
                    endX = pill.center.x,
                    endY = (pill.center.y - height * 0.32f).coerceAtLeast(40f),
                    steps = 10,
                    endAction = MotionEvent.ACTION_CANCEL,
                )
                composeRule.waitForIdle()
                assertFalse("ACTION_CANCEL past 18% on swipe-up must settle closed", isJournalOpen())

                // 2. Open journal, pull down on top bar past 35% (> 22%), then real ACTION_CANCEL -> stays open.
                openJournalAndAwaitReady()
                val bar = composeRule.onNodeWithTag("phoneJournalFullBar").fetchSemanticsNode().boundsInWindow
                dragOnScreen(
                    startX = bar.center.x,
                    startY = bar.center.y,
                    endX = bar.center.x,
                    endY = bar.center.y + height * 0.35f,
                    steps = 10,
                    endAction = MotionEvent.ACTION_CANCEL,
                )
                composeRule.waitForIdle()
                assertTrue("ACTION_CANCEL past 22% on top bar must settle open", isJournalOpen())

                // 3. Pull down on live WebView page at top past 35%, then real ACTION_CANCEL -> stays open.
                val web = requireNotNull(findWebView())
                val center = viewScreenCenter(web)
                dragOnScreen(
                    startX = center.first,
                    startY = center.second - 150f,
                    endX = center.first,
                    endY = center.second + height * 0.38f,
                    steps = 10,
                    endAction = MotionEvent.ACTION_CANCEL,
                )
                composeRule.waitForIdle()
                assertTrue("ACTION_CANCEL past 22% on page pull must settle open", isJournalOpen())
            }
        }
    }

    @Test
    fun journalHolderInsetMatrixForwardsGestureBarOnlyWhenEnabledAndUnobstructed() {
        ActivityScenario.launch(PhoneShellActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val seenNavBottoms = mutableListOf<Int>()
                val child = object : WebView(activity) {
                    override fun onApplyWindowInsets(insets: android.view.WindowInsets): android.view.WindowInsets {
                        seenNavBottoms.add(
                            WindowInsetsCompat.toWindowInsetsCompat(insets)
                                .getInsets(WindowInsetsCompat.Type.navigationBars()).bottom,
                        )
                        return super.onApplyWindowInsets(insets)
                    }
                }
                var holder = JournalHolder(activity, journalWebInsetPolicy("143"))
                holder.addView(child)

                fun dispatch(navBottom: Int, tappableBottom: Int, imeBottom: Int): Int {
                    seenNavBottoms.clear()
                    val insets = checkNotNull(
                        WindowInsetsCompat.Builder()
                            .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, navBottom))
                            .setInsets(WindowInsetsCompat.Type.tappableElement(), Insets.of(0, 0, 0, tappableBottom))
                            .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, imeBottom))
                            .setVisible(WindowInsetsCompat.Type.ime(), imeBottom > 0)
                            .build()
                            .toWindowInsets(),
                    )
                    holder.dispatchApplyWindowInsets(insets)
                    assertTrue("child WebView must receive filtered insets", seenNavBottoms.isNotEmpty())
                    return seenNavBottoms.last()
                }

                // forwardGestureBar = false (pre-M144): always stripped.
                assertEquals(0, dispatch(navBottom = 72, tappableBottom = 0, imeBottom = 0))
                assertEquals(0, dispatch(navBottom = 144, tappableBottom = 144, imeBottom = 0))
                assertEquals(0, dispatch(navBottom = 72, tappableBottom = 0, imeBottom = 600))

                // forwardGestureBar = true (M144+): forwarded ONLY for gesture nav with IME hidden.
                holder.removeView(child)
                holder = JournalHolder(activity, journalWebInsetPolicy("144"))
                holder.addView(child)
                assertEquals(72, dispatch(navBottom = 72, tappableBottom = 0, imeBottom = 0))
                assertEquals(0, dispatch(navBottom = 144, tappableBottom = 144, imeBottom = 0))
                assertEquals(0, dispatch(navBottom = 72, tappableBottom = 0, imeBottom = 600))

                assertEquals(72, dispatch(navBottom = 72, tappableBottom = 0, imeBottom = 0))

                holder.removeAllViews()
                child.destroy()
            }
        }
    }

    @Test
    fun retainedWebViewSurvivesAbortedSwipeUp() {
        withAnimationsEnabled {
            ActivityScenario.launch(PhoneShellActivity::class.java).use { scenario ->
                openJournalAndAwaitReady()
                val originalWeb = requireNotNull(findWebView())
                // Enable continuity participation and wait until the app actually registers it.
                evalJs(originalWeb, """
                    (() => {
                        const h = window.solstoneJournalHost;
                        if (!h || !h.continuity) return 'no-host';
                        let seq = 1;
                        window.addEventListener('solstone-journal-continuity', (e) => {
                            const d = e.detail;
                            if (d && d.visibility === 'visible') {
                                h.send({
                                    type: 'continuity.settled',
                                    id: 's' + seq,
                                    version: 1,
                                    session: d.session,
                                    sequence: ++seq,
                                    answers: d.sequence,
                                    state: 'content',
                                });
                            }
                        });
                        h.send({
                            type: 'continuity.ready',
                            id: 'r1',
                            version: 1,
                            session: h.continuity.session,
                            sequence: seq,
                        });
                        return 'sent';
                    })()
                """.trimIndent())
                composeRule.waitUntil(5_000) {
                    var participating = false
                    scenario.onActivity {
                        participating = it.dashboardLock.activePort?.continuity?.participating == true
                    }
                    participating
                }

                composeRule.onNodeWithTag("journalSheetClose").performClick()
                awaitJournalClosed()
                composeRule.waitUntil(5_000) {
                    composeRule.onAllNodesWithTag("journalMarkPill").fetchSemanticsNodes().isNotEmpty()
                }

                // Perform a short aborted swipe-up from the pill.
                val pill = composeRule.onNodeWithTag("journalMarkPill").fetchSemanticsNode().boundsInWindow
                val height = rootHeight(scenario).toFloat()
                dragOnScreen(
                    pill.center.x,
                    pill.center.y,
                    pill.center.x,
                    pill.center.y - height * 0.10f,
                    steps = 8,
                    holdBeforeUpMs = 140L,
                )
                composeRule.waitForIdle()
                assertFalse("short swipe-up must drop back closed", isJournalOpen())

                // Reopen: MUST retain the exact same WebView instance unconditionally.
                composeRule.onNodeWithTag("journalMarkPill").performClick()
                composeRule.waitUntil(10_000) { isJournalOpen() && findWebView() != null }
                assertEquals("retained WebView must not be recreated", 1, createdWebViews.size)
                assertSame(originalWeb, findWebView())
                assertEquals(Lifecycle.State.RESUMED, scenario.state)
            }
        }
    }

    @Test
    fun lockedJournalAbortedSwipeUpShowsLockedCoverWithoutPromptingOrMountingFrame() {
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        val installedTemporaryPin = !keyguard.isDeviceSecure && Build.HARDWARE == "ranchu"
        if (installedTemporaryPin) {
            shell("locksettings set-pin 1234")
            composeRule.waitUntil(5_000) { keyguard.isDeviceSecure }
        }
        org.junit.Assume.assumeTrue("requires secure keyguard on emulator", keyguard.isDeviceSecure)
        val prefs = context.getSharedPreferences("dashboard-lock", Context.MODE_PRIVATE)
        prefs.edit().putBoolean("enabled", true).commit()
        try {
            withAnimationsEnabled {
                ActivityScenario.launch(PhoneShellActivity::class.java).use { scenario ->
                    composeRule.waitUntil(10_000) {
                        composeRule.onAllNodesWithTag("journalMarkPill").fetchSemanticsNodes().isNotEmpty()
                    }
                    scenario.onActivity {
                        assertTrue("dashboard lock must be covered", it.dashboardLock.covered)
                        assertFalse("not prompting on Home", it.dashboardLock.prompting)
                    }

                    // Drag up 10% from the pill and HOLD mid-drag to inspect the rising surface.
                    val pill = composeRule.onNodeWithTag("journalMarkPill").fetchSemanticsNode().boundsInWindow
                    val height = rootHeight(scenario).toFloat()
                    val ui = instrumentation.uiAutomation
                    val downTime = SystemClock.uptimeMillis()
                    fun send(action: Int, x: Float, y: Float) {
                        val ev = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, x, y, 0).apply {
                            source = InputDevice.SOURCE_TOUCHSCREEN
                        }
                        ui.injectInputEvent(ev, true)
                        ev.recycle()
                    }
                    val endY = pill.center.y - height * 0.10f
                    send(MotionEvent.ACTION_DOWN, pill.center.x, pill.center.y)
                    for (i in 1..8) {
                        SystemClock.sleep(16)
                        val f = i / 8f
                        send(MotionEvent.ACTION_MOVE, pill.center.x, pill.center.y + (endY - pill.center.y) * f)
                    }
                    try {
                        composeRule.waitUntil(3_000) {
                            composeRule.onAllNodesWithTag("journalPeekLocked").fetchSemanticsNodes().isNotEmpty()
                        }
                        assertTrue(
                            "JournalFrame must not mount during uncommitted drag",
                            composeRule.onAllNodesWithTag("journalFullScreen").fetchSemanticsNodes().isEmpty(),
                        )
                        assertTrue(
                            "uncommitted locked peek must not show an unlock button",
                            composeRule.onAllNodesWithText(phoneText("android.dashboard.unlock")).fetchSemanticsNodes().isEmpty(),
                        )
                        scenario.onActivity {
                            assertFalse("uncommitted locked drag must not prompt", it.dashboardLock.prompting)
                        }
                    } finally {
                        SystemClock.sleep(140)
                        send(MotionEvent.ACTION_UP, pill.center.x, endY)
                    }

                    composeRule.waitForIdle()
                    assertFalse("short locked drag must settle closed", isJournalOpen())
                    scenario.onActivity {
                        assertFalse("aborted locked drag must never prompt", it.dashboardLock.prompting)
                    }

                    // Falsification twin: real tap commits, mounts JournalFrame, and DOES prompt!
                    composeRule.onNodeWithTag("journalMarkPill").performClick()
                    composeRule.waitUntil(10_000) {
                        var promptingNow = false
                        scenario.onActivity { promptingNow = it.dashboardLock.prompting }
                        isJournalOpen() && promptingNow
                    }
                    scenario.onActivity { it.dashboardLock.lock() }
                    SystemClock.sleep(300)
                }
            }
        } finally {
            prefs.edit().remove("enabled").commit()
            if (installedTemporaryPin) {
                shell("locksettings clear --old 1234")
                composeRule.waitUntil(5_000) { !keyguard.isDeviceSecure }
            }
        }
    }

    private fun openJournalAndAwaitReady() {
        composeRule.onNodeWithTag("journalMarkPill").performClick()
        composeRule.waitUntil(10_000) {
            isJournalOpen() && findWebView()?.let { web ->
                var ready = false
                instrumentation.runOnMainSync {
                    val holder = findJournalHolder(web)
                    ready = web.progress == 100 && web.contentHeight > 0 && holder?.pullPort?.isReady == true
                }
                ready
            } == true
        }
    }

    private fun isJournalOpen(): Boolean =
        composeRule.onAllNodesWithTag("journalSheetClose").fetchSemanticsNodes().isNotEmpty()

    private fun awaitJournalClosed() {
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithTag("journalSheetClose").fetchSemanticsNodes().isEmpty()
        }
    }

    private fun rootHeight(scenario: ActivityScenario<PhoneShellActivity>): Int {
        var h = 0
        scenario.onActivity { h = it.window.decorView.height }
        return h
    }

    private fun findWebView(): WebView? {
        var found: WebView? = null
        instrumentation.runOnMainSync {
            val global = Class.forName("android.view.WindowManagerGlobal").getMethod("getInstance").invoke(null)
            val viewsField = global.javaClass.getDeclaredField("mViews").apply { isAccessible = true }
            val roots = when (val raw = viewsField.get(global)) {
                is List<*> -> raw.filterIsInstance<View>()
                is Array<*> -> raw.filterIsInstance<View>()
                else -> emptyList()
            }
            fun search(v: View): WebView? {
                if (v is WebView && v.isAttachedToWindow && v.width > 0 && v.height > 0) return v
                if (v is ViewGroup) {
                    for (i in 0 until v.childCount) search(v.getChildAt(i))?.let { return it }
                }
                return null
            }
            for (root in roots) search(root)?.let { found = it }
        }
        return found
    }

    private fun findJournalHolder(web: WebView): JournalHolder? {
        var p = web.parent
        while (p != null) {
            if (p is JournalHolder) return p
            p = p.parent
        }
        return null
    }

    private fun viewScreenCenter(view: View): Pair<Float, Float> {
        val loc = IntArray(2)
        instrumentation.runOnMainSync { view.getLocationOnScreen(loc) }
        return (loc[0] + view.width / 2f) to (loc[1] + view.height / 2f)
    }

    private fun elementScreenPoint(web: WebView, id: String): Pair<Float, Float> {
        val raw = evalJs(
            web,
            """(() => {
                const el = document.getElementById('$id');
                if (!el) return '';
                const r = el.getBoundingClientRect();
                const d = window.devicePixelRatio || 1;
                return Math.round((r.left + r.width / 2) * d) + ',' + Math.round((r.top + r.height / 2) * d);
            })()""".trimIndent(),
        ).trim('"')
        val parts = raw.split(',')
        require(parts.size == 2) { "element #$id not found or unmeasured: $raw" }
        val loc = IntArray(2)
        instrumentation.runOnMainSync { web.getLocationOnScreen(loc) }
        return (loc[0] + parts[0].toFloat()) to (loc[1] + parts[1].toFloat())
    }

    private fun tapWebViewCenter() {
        val web = requireNotNull(findWebView())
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

    /**
     * Scrolls until the page and the view that holds it both read as [settled], since the app asks both.
     * It asks again each time, because a view that doesn't know the page's length yet may put it back.
     */
    private fun scrollUntil(web: WebView, y: Int, settled: (page: Int, view: Int) -> Boolean) {
        var page = -1
        var view = -1
        runCatching {
            composeRule.waitUntil(5_000) {
                page = evalJs(web, "window.scrollTo(0, $y); String(Math.round(window.scrollY))").trim('"').toIntOrNull() ?: -1
                instrumentation.runOnMainSync { view = web.scrollY }
                settled(page, view)
            }
        }.getOrElse { throw AssertionError("scrolling to $y left page=$page view=$view", it) }
    }

    private fun evalJs(web: WebView, script: String): String {
        val ref = AtomicReference("")
        val latch = CountDownLatch(1)
        instrumentation.runOnMainSync {
            web.evaluateJavascript(script) {
                ref.set(it ?: "")
                latch.countDown()
            }
        }
        assertTrue("JS evaluation timed out", latch.await(5, TimeUnit.SECONDS))
        return ref.get()
    }

    private fun dragOnScreen(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        steps: Int = 10,
        holdAfterDownMs: Long = 0L,
        holdBeforeUpMs: Long = 0L,
        endAction: Int = MotionEvent.ACTION_UP,
        onAfterStep: ((step: Int) -> Unit)? = null,
    ) {
        val ui = instrumentation.uiAutomation
        val downTime = SystemClock.uptimeMillis()
        var eventTime = downTime
        fun send(action: Int, x: Float, y: Float) {
            val ev = MotionEvent.obtain(downTime, eventTime, action, x, y, 0).apply {
                source = InputDevice.SOURCE_TOUCHSCREEN
            }
            ui.injectInputEvent(ev, true)
            ev.recycle()
        }
        send(MotionEvent.ACTION_DOWN, startX, startY)
        if (holdAfterDownMs > 0L) {
            SystemClock.sleep(holdAfterDownMs)
            eventTime = SystemClock.uptimeMillis()
        }
        for (i in 1..steps) {
            SystemClock.sleep(16)
            eventTime = SystemClock.uptimeMillis()
            val f = i.toFloat() / steps.toFloat()
            send(MotionEvent.ACTION_MOVE, startX + (endX - startX) * f, startY + (endY - startY) * f)
            onAfterStep?.invoke(i)
        }
        if (holdBeforeUpMs > 0L) {
            SystemClock.sleep(holdBeforeUpMs)
            eventTime = SystemClock.uptimeMillis()
        }
        send(endAction, endX, endY)
    }

    private fun withAnimationsEnabled(block: () -> Unit) {
        val before = shell("settings get global animator_duration_scale").trim()
        shell("settings put global animator_duration_scale 1")
        try {
            block()
        } finally {
            val restore = if (before.isBlank() || before == "null") "0" else before
            shell("settings put global animator_duration_scale $restore")
        }
    }

    private fun shell(cmd: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(cmd))
            .bufferedReader().use { it.readText() }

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

    private class ScriptedUpstream(
        private val failTransport: AtomicBoolean,
        private val html: AtomicReference<String>,
        private val contentType: AtomicReference<String>,
    ) : JournalBrowserUpstream {
        override val isPoisoned: Boolean get() = false
        override fun close() {}

        override fun request(
            method: String,
            path: String,
            headers: Map<String, String>,
            body: ByteArray?,
        ): BrowserHttpResponse {
            if (failTransport.get()) throw IOException("fixture offline")
            return when (path.substringBefore('?')) {
                "/", "/app/health" -> BrowserHttpResponse(
                    status = 200,
                    headers = listOf("Content-Type" to contentType.get()),
                    body = html.get().encodeToByteArray(),
                )
                "/second" -> BrowserHttpResponse(
                    status = 200,
                    headers = listOf("Content-Type" to "text/html; charset=utf-8"),
                    body = "<!doctype html><html><body><p>second page</p></body></html>".encodeToByteArray(),
                )
                else -> BrowserHttpResponse(
                    status = 404,
                    headers = listOf("Content-Type" to "text/plain"),
                    body = "Not Found".encodeToByteArray(),
                )
            }
        }
    }

    private companion object {
        val DEFAULT_PULL_HTML = """
            <!doctype html>
            <html>
            <body style="margin:0;padding:0;min-height:2400px;background:#fff;">
              <div id="topArea" style="height:500px;">Journal top</div>
              <div style="height:2000px;">Long content</div>
            </body>
            </html>
        """.trimIndent()

        val TWO_PAGE_HTML = """
            <!doctype html>
            <html>
            <body style="margin:0;padding:0;">
              <a id="next" href="/second" style="display:block;width:100vw;height:100vh;">Next</a>
            </body>
            </html>
        """.trimIndent()

        val PROBE_MATRIX_HTML = """
            <!doctype html>
            <html>
            <head>
              <style>
                body { margin:0; padding:8px; font-family:sans-serif; }
                .row { height:44px; margin-bottom:6px; border:1px solid #ccc; box-sizing:border-box; }
                #sideStrip { overflow-x:auto; overflow-y:hidden; white-space:nowrap; width:260px; }
                #innerScroll { overflow-y:auto; height:44px; }
                #entitiesWrapper { overflow-x:auto; overflow-y:hidden; width:260px; }
                #diagnostic-console { display:none; position:fixed; inset:0; background:rgba(0,0,0,.4); }
                #diagnostic-console.visible { display:block; }
                #dashboard-lock-screen { position:fixed; inset:0; background:#eee; padding:24px; }
              </style>
            </head>
            <body>
              <div id="plain" class="row">Plain pullable text</div>
              <div id="map" class="row leaflet-container" style="touch-action:none;">Map</div>
              <div id="pace" class="row pace-chart">Pace</div>
              <canvas id="cvs" class="row" width="200" height="44"></canvas>
              <div id="dragItem" class="row" draggable="true">Draggable</div>
              <div id="sideStrip" class="row"><div style="width:900px;height:36px;">Wide sideways strip</div></div>
              <div id="innerScroll" class="row"><div style="height:400px;">Scrolled inner</div></div>
              <textarea id="area" class="row">Type here</textarea>
              <input id="slider" class="row" type="range" min="0" max="100" value="50" />
              <div id="entitiesWrapper" class="entities-container row"><div style="width:900px;height:36px;">Entities wrapper</div></div>
              <div id="errorModal" role="dialog" hidden>Hidden modal</div>
              <div id="dlg" role="dialog" hidden style="position:fixed;inset:40px;background:#fff;">Open dialog</div>
              <div id="status-pane" hidden style="position:fixed;inset:0;background:#fff;">Status pane</div>
              <div id="diagnostic-console">Diagnostic console</div>
              <div id="dashboard-lock-screen" role="dialog" aria-modal="true" hidden>
                <div id="pinBackdrop" style="height:180px;">Unlock your journal</div>
                <input id="pinInput" type="password" style="height:44px;width:200px;" />
              </div>
              <script>
                document.getElementById('innerScroll').scrollTop = 120;
              </script>
            </body>
            </html>
        """.trimIndent()
    }
}
