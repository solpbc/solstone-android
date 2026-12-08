// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.Manifest
import android.content.Context
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebView
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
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
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class JournalSheetRenderRecoveryRuntimeTest {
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
    private val history = CopyOnWriteArrayList<Hist>()
    private val sessions = CopyOnWriteArrayList<JournalBrowserSession>()
    private val createdWebViews = CopyOnWriteArrayList<WebView>()

    private data class Hist(val url: String, val canGoBack: Boolean)

    @Before
    fun setUp() {
        resetObserverRuntime()
        resetPersistence(context)
        syncStores(context).journalConfirmationStore.confirm("client-fp")
        history.clear()
        sessions.clear()
        createdWebViews.clear()
        PhoneJournalTestHooks.onVisitedHistory = { url, canGoBack ->
            history.add(Hist(url, canGoBack))
        }
        PhoneJournalTestHooks.onWebViewCreated = { view ->
            createdWebViews.add(view)
        }
        PhoneJournalTestHooks.pairingSnapshotOverride = committedSnapshot()
        PhoneJournalTestHooks.sessionOverride = {
            val session = JournalBrowserSession(
                pairing = { PairingGeneration("inst1", "sha256:cert") },
                accessStillCurrent = { true },
                upstreamFactory = { ScriptedUpstream() },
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
    fun nonCrashRendererEvictionRecoversVisitedPageOnSameSessionAndKeepsNewAuthHost() {
        ActivityScenario.launch(PhoneShellActivity::class.java).use { scenario ->
            assertEquals(Lifecycle.State.RESUMED, scenario.state)
            composeRule.onNodeWithTag("journalMarkPill").performClick()

            composeRule.waitUntil(10_000) {
                val last = history.lastOrNull() ?: return@waitUntil false
                URI(last.url).path == "/a" && !last.canGoBack
            }

            // Navigate to /b so visited URL != / and canGoBack == true.
            tapWebView(0.5f, 0.5f)
            composeRule.waitUntil(10_000) {
                val last = history.lastOrNull() ?: return@waitUntil false
                URI(last.url).path == "/b" && last.canGoBack
            }

            assertEquals(1, sessions.size)
            assertEquals(1, createdWebViews.size)
            val firstWebView = createdWebViews[0]
            val firstOrigin = URI(history.last().url).let { "${it.scheme}://${it.host}:${it.port}" }
            val firstAuthHost = JournalAuthCallbackBus.activeHostForTesting()
            assertNotNull("first WebView should register its JournalAuthHost", firstAuthHost)

            val historyCountBeforeEviction = history.size
            // Simulate Android LMKD non-crash renderer eviction (didCrash == false).
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                firstWebView.webViewClient.onRenderProcessGone(
                    firstWebView,
                    fakeRenderProcessGoneDetail(didCrash = false),
                )
            }

            // A replacement WebView must mount directly at /b on the exact same session & origin.
            composeRule.waitUntil(10_000) {
                createdWebViews.size >= 2 &&
                    history.size > historyCountBeforeEviction &&
                    URI(history.last().url).path == "/b" &&
                    !history.last().canGoBack
            }
            assertEquals("session must stay alive across non-crash eviction", 1, sessions.size)
            val secondWebView = createdWebViews[1]
            assertNotSame(firstWebView, secondWebView)
            val secondOrigin = URI(history.last().url).let { "${it.scheme}://${it.host}:${it.port}" }
            assertEquals(firstOrigin, secondOrigin)
            assertEquals(
                "non-crash eviction must not display the failure retry screen",
                0,
                composeRule.onAllNodesWithTag("journalSheetFailed").fetchSemanticsNodes().size,
            )

            // Wait for idle so old WebView's AndroidView.onRelease has executed, then verify new authHost survived.
            composeRule.waitForIdle()
            val secondAuthHost = JournalAuthCallbackBus.activeHostForTesting()
            assertNotNull("replacement WebView's JournalAuthHost must survive old WebView onRelease", secondAuthHost)
            assertNotSame(firstAuthHost, secondAuthHost)

            // observedCanGoBack was reset to false: pressing Back dismisses the sheet cleanly.
            lateinit var activity: PhoneShellActivity
            scenario.onActivity { activity = it }
            pressSystemBackWhenFocused(activity, dialog = true)
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodesWithText("close").fetchSemanticsNodes().isEmpty()
            }
        }
    }

    @Test
    fun crashRendererEvictionShowsFailureRetryState() {
        ActivityScenario.launch(PhoneShellActivity::class.java).use { scenario ->
            assertEquals(Lifecycle.State.RESUMED, scenario.state)
            composeRule.onNodeWithTag("journalMarkPill").performClick()

            composeRule.waitUntil(10_000) {
                val last = history.lastOrNull() ?: return@waitUntil false
                URI(last.url).path == "/a"
            }

            val firstWebView = createdWebViews.last()
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                firstWebView.webViewClient.onRenderProcessGone(
                    firstWebView,
                    fakeRenderProcessGoneDetail(didCrash = true),
                )
            }

            composeRule.waitUntil(10_000) {
                composeRule.onAllNodesWithTag("journalSheetFailed").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("journalSheetFailed").assertExists()
            composeRule.onNodeWithTag("journalSheetFailedRetry").assertExists()
            composeRule.onNodeWithText("close").performClick()
        }
    }

    private fun fakeRenderProcessGoneDetail(didCrash: Boolean): RenderProcessGoneDetail =
        object : RenderProcessGoneDetail() {
            override fun didCrash(): Boolean = didCrash
            override fun rendererPriorityAtExit(): Int = WebView.RENDERER_PRIORITY_BOUND
        }

    private fun findDialogWebView(): WebView? {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        var target: WebView? = null
        instrumentation.runOnMainSync {
            val global = Class.forName("android.view.WindowManagerGlobal")
                .getMethod("getInstance")
                .invoke(null)
            val viewsField = global.javaClass.getDeclaredField("mViews").apply { isAccessible = true }
            val views = when (val raw = viewsField.get(global)) {
                is List<*> -> raw.filterIsInstance<View>()
                is Array<*> -> raw.filterIsInstance<View>()
                else -> emptyList()
            }
            for (root in views) {
                val found = findAttachedWebView(root)
                if (found != null && found.width > 0 && found.height > 0) {
                    target = found
                    break
                }
            }
        }
        return target
    }

    private fun findAttachedWebView(view: View): WebView? {
        if (view is WebView && view.isAttachedToWindow) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                val child = findAttachedWebView(view.getChildAt(i))
                if (child != null) return child
            }
        }
        return null
    }

    private fun tapWebView(xFraction: Float, yFraction: Float) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        composeRule.waitUntil(10_000) {
            val candidate = findDialogWebView() ?: return@waitUntil false
            var ready = false
            instrumentation.runOnMainSync {
                ready = candidate.progress == 100 && candidate.contentHeight > 0
            }
            ready
        }
        val webView = findDialogWebView() ?: error("WebView not found in dialog")
        instrumentation.runOnMainSync {
            webView.requestFocus()
            val x = webView.width.toFloat() * xFraction
            val y = webView.height.toFloat() * yFraction
            val downTime = SystemClock.uptimeMillis()
            val downEvent = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x, y, 0).apply {
                source = InputDevice.SOURCE_TOUCHSCREEN
            }
            val upEvent = MotionEvent.obtain(downTime, downTime + 50, MotionEvent.ACTION_UP, x, y, 0).apply {
                source = InputDevice.SOURCE_TOUCHSCREEN
            }
            webView.dispatchTouchEvent(downEvent)
            webView.dispatchTouchEvent(upEvent)
            downEvent.recycle()
            upEvent.recycle()
        }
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

    private class ScriptedUpstream : JournalBrowserUpstream {
        override val isPoisoned: Boolean get() = false
        override fun close() {}

        override fun request(
            method: String,
            path: String,
            headers: Map<String, String>,
            body: ByteArray?,
        ): BrowserHttpResponse {
            val cleanPath = path.substringBefore('?')
            return when (cleanPath) {
                "/" -> BrowserHttpResponse(
                    status = 302,
                    headers = listOf("Location" to "/a"),
                    body = ByteArray(0),
                )
                "/a" -> BrowserHttpResponse(
                    status = 200,
                    headers = listOf("Content-Type" to "text/html; charset=utf-8"),
                    body = """<!DOCTYPE html><html><body style="margin:0;padding:0;"><a href="/b" style="position:absolute;left:0;top:0;width:100%;height:100%">open b</a></body></html>""".encodeToByteArray(),
                )
                "/b" -> BrowserHttpResponse(
                    status = 200,
                    headers = listOf("Content-Type" to "text/html; charset=utf-8"),
                    body = """<!DOCTYPE html><html><body><p>Page B</p></body></html>""".encodeToByteArray(),
                )
                else -> BrowserHttpResponse(
                    status = 404,
                    headers = listOf("Content-Type" to "text/plain"),
                    body = "Not Found".encodeToByteArray(),
                )
            }
        }
    }
}
