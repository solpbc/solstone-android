// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.Manifest
import android.content.Context
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.Choreographer
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.webkit.WebView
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
import app.solstone.platform.work.syncStores
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Two-sides (tablet / open fold) Back tests for the `dashboard_back` contract.
 * Uses real `wm size` resizing without a Compose rule (matching [JournalFoldRuntimeTest]).
 */
@RunWith(AndroidJUnit4::class)
class JournalBackTwoSidesRuntimeTest {
    @get:Rule
    val permissions: GrantPermissionRule = GrantPermissionRule.grant(
        Manifest.permission.RECORD_AUDIO,
        Manifest.permission.CAMERA,
        Manifest.permission.ACCESS_COARSE_LOCATION,
        Manifest.permission.POST_NOTIFICATIONS,
    )

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val sessions = CopyOnWriteArrayList<JournalBrowserSession>()
    private lateinit var shell: PhoneShellActivity

    @Before
    fun setUp() {
        resetObserverRuntime()
        resetPersistence(context)
        syncStores(context).journalConfirmationStore.confirm("client-fp")
        sessions.clear()
        PhoneJournalTestHooks.pairingSnapshotOverride = committedSnapshot()
        PhoneJournalTestHooks.journalOnline = true
        PhoneJournalTestHooks.dashboardBackCapableOverride = true
        PhoneJournalTestHooks.sessionOverride = {
            val session = JournalBrowserSession(
                pairing = { PairingGeneration("inst1", "sha256:cert") },
                accessStillCurrent = { true },
                upstreamFactory = { SinglePageUpstream(TWO_SIDES_BACK_HTML) },
                diag = {},
            )
            sessions.add(session)
            LiveJournalSheetSession(session)
        }
    }

    @After
    fun tearDown() {
        run("wm size reset")
        resetObserverRuntime()
        PhoneJournalTestHooks.reset()
        sessions.forEach { runCatching { it.stop() } }
        sessions.clear()
    }

    @Test
    fun twoSidesBackUndoesLayerAndLinkThenShowsHomeWhenHidden() {
        inWindow(UNFOLDED) { scenario ->
            val web = awaitRestingPage()
            // Tuck Home away.
            val hideLabel = phoneText("android.home.hide")
            val showLabel = phoneText("android.home.show")
            waitUntil("hide home button", 10_000) { click(hideLabel) }
            waitUntil("show home button", 10_000) { find(showLabel) != null }

            // Push browser history via menu, then open a link and a layer.
            evaluate(web, "window.__menuSwitch(); window.__followLink(); window.__openLayer();")
            waitForBackState(JournalBackState.LAYER)

            // Back #1: closes layer alone; Home stays hidden.
            pressSystemBackWhenFocused(shell, dialog = false)
            waitForBackState(JournalBackState.LINK)
            assertTrue("Home should still be hidden after closing layer", find(showLabel) != null)

            // Back #2: undoes link; Home stays hidden.
            pressSystemBackWhenFocused(shell, dialog = false)
            waitForBackState(JournalBackState.NONE)
            assertTrue("Home should still be hidden after undoing link", find(showLabel) != null)

            // Back #3: state is none -> brings Home back (even though browser history has entries).
            pressSystemBackWhenFocused(shell, dialog = false)
            waitUntil("Home returned", 10_000) { find(hideLabel) != null }
            assertEquals(Lifecycle.State.RESUMED, scenario.state)
        }
    }

    @Test
    fun twoSidesBackWithHomeVisibleUndoesLinkThenLeavesApp() {
        inWindow(UNFOLDED) { scenario ->
            val web = awaitRestingPage()
            evaluate(web, "window.__menuSwitch(); window.__followLink();")
            waitForBackState(JournalBackState.LINK)

            // Back #1: undoes link; activity stays alive.
            pressSystemBackWhenFocused(shell, dialog = false)
            waitForBackState(JournalBackState.NONE)
            assertFalse(onMain { shell.isFinishing })
            assertEquals(Lifecycle.State.RESUMED, scenario.state)

            // Back #2: state is none with Home visible -> leaves the app (system Back moves task to background on API 31+).
            pressSystemBackWhenFocused(shell, dialog = false)
            waitUntil("activity leaves foreground on Back with Home visible", 10_000) {
                !scenario.state.isAtLeast(Lifecycle.State.STARTED) || onMain { shell.isFinishing }
            }
        }
    }

    @Test
    fun twoSidesDeclinedBackFallbackShowsHomeWhenHiddenAndLeavesAppWhenHomeVisible() {
        inWindow(UNFOLDED) { scenario ->
            val web = awaitRestingPage()
            val hideLabel = phoneText("android.home.hide")
            val showLabel = phoneText("android.home.show")
            waitUntil("hide home button", 10_000) { click(hideLabel) }
            waitUntil("show home button", 10_000) { find(showLabel) != null }

            // Declined Back while Home is hidden -> fallback brings Home back.
            evaluate(web, "window.__openLayer(); window.__declineNextBack = true;")
            waitForBackState(JournalBackState.LAYER)
            pressSystemBackWhenFocused(shell, dialog = false)
            waitUntil("Home returned on declined Back fallback", 10_000) { find(hideLabel) != null }
            assertFalse(onMain { shell.isFinishing })

            // Declined Back while Home is visible -> fallback moves task to back so the page survives.
            evaluate(web, "window.__closeLayerExplicitly(); window.__followLink(); window.__declineNextBack = true;")
            waitForBackState(JournalBackState.LINK)
            pressSystemBackWhenFocused(shell, dialog = false)
            waitUntil("task moved to back on declined Back fallback with Home visible", 10_000) {
                !scenario.state.isAtLeast(Lifecycle.State.STARTED)
            }
            assertFalse("moveTaskToBack must keep the activity and page alive", onMain { shell.isFinishing })
        }
    }

    @Test
    fun foldKeepsBackStateAcrossTwoSidesAndOneSide() {
        inWindow(UNFOLDED) { scenario ->
            val web = awaitRestingPage()
            evaluate(web, "window.__followLink();")
            waitForBackState(JournalBackState.LINK)

            // Touch the resting journal so folding keeps the journal on top.
            val tap = onMain {
                val at = IntArray(2)
                web.getLocationOnScreen(at)
                (at[0] + web.width / 2) to (at[1] + web.height / 2)
            }
            run("input tap ${tap.first} ${tap.second}")
            SystemClock.sleep(200)

            resize(FOLDED)
            waitUntil("one-side full-screen journal after fold", 15_000) {
                page()?.let { onMain { it.isAttachedToWindow && !shell.dashboardLock.resting } } == true
            }
            waitForBackState(JournalBackState.LINK)

            // Back on one side undoes the link kept across the fold; journal stays open.
            pressSystemBackWhenFocused(shell, dialog = false)
            waitForBackState(JournalBackState.NONE)
            assertEquals("[\"link\"]", evaluate(web, "window.__undone"))
            assertEquals(Lifecycle.State.RESUMED, scenario.state)
        }
    }

    private fun inWindow(size: String, block: (ActivityScenario<PhoneShellActivity>) -> Unit) {
        resize(size)
        ActivityScenario.launch(PhoneShellActivity::class.java).use { scenario ->
            scenario.onActivity { shell = it }
            block(scenario)
        }
    }

    private fun awaitRestingPage(): WebView {
        lateinit var found: WebView
        waitUntil("resting journal WebView ready", 15_000) {
            val web = page() ?: return@waitUntil false
            val ready = onMain {
                web.isAttachedToWindow && shell.dashboardLock.resting &&
                    web.progress == 100 && web.url?.endsWith("/a") == true &&
                    shell.dashboardLock.activePort?.back?.documentSpoke == true
            }
            if (ready) found = web
            ready
        }
        return found
    }

    private fun waitForBackState(expected: JournalBackState) {
        waitUntil("back state == $expected", 10_000) {
            onMain { shell.dashboardLock.activePort?.back?.state == expected }
        }
        // Wait 3 Choreographer frames so both Compose steps settle before pressing Back:
        // (1) JournalSheet recomposes its BackHandler and runs DisposableEffect -> resting.onCanGoBack,
        // (2) PhoneObserverScreen recomposes PhoneBackLadder with the updated journalGoesBack.
        awaitComposeFrames(3)
    }

    private fun awaitComposeFrames(count: Int) {
        repeat(count) {
            val latch = CountDownLatch(1)
            onMain { Choreographer.getInstance().postFrameCallback { latch.countDown() } }
            assertTrue("Choreographer frame timed out", latch.await(5, TimeUnit.SECONDS))
        }
        instrumentation.waitForIdleSync()
    }

    private fun <T> onMain(block: () -> T): T {
        val out = AtomicReference<T>()
        instrumentation.runOnMainSync { out.set(block()) }
        return out.get()
    }

    private fun page(): WebView? = onMain {
        val global = Class.forName("android.view.WindowManagerGlobal").getMethod("getInstance").invoke(null)
        val raw = global.javaClass.getDeclaredField("mViews").apply { isAccessible = true }.get(global)
        val roots = when (raw) {
            is List<*> -> raw.filterIsInstance<View>()
            is Array<*> -> raw.filterIsInstance<View>()
            else -> emptyList()
        }
        fun findWeb(view: View): WebView? {
            if (view is WebView && view.isAttachedToWindow && view.width > 0 && view.height > 0) return view
            if (view is ViewGroup) for (i in 0 until view.childCount) findWeb(view.getChildAt(i))?.let { return it }
            return null
        }
        roots.firstNotNullOfOrNull(::findWeb)
    }

    private fun evaluate(web: WebView, script: String): String? {
        val out = AtomicReference<String?>()
        val latch = CountDownLatch(1)
        onMain {
            web.evaluateJavascript(script) {
                out.set(it)
                latch.countDown()
            }
        }
        assertTrue("JS evaluation timed out", latch.await(10, TimeUnit.SECONDS))
        return out.get()
    }

    private fun resize(size: String) {
        run("wm size $size")
        val width = size.substringBefore('x').toInt()
        waitUntil("window size $size", 15_000) { context.resources.displayMetrics.widthPixels == width }
    }

    private fun run(command: String) {
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
            .use { it.readBytes() }
    }

    private fun find(label: String): AccessibilityNodeInfo? =
        within(instrumentation.uiAutomation.rootInActiveWindow, label)

    private fun within(node: AccessibilityNodeInfo?, label: String): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.text?.toString() == label || node.contentDescription?.toString() == label) return node
        for (i in 0 until node.childCount) within(node.getChild(i), label)?.let { return it }
        return null
    }

    private fun click(label: String): Boolean {
        var node = find(label)
        while (node != null && !node.isClickable) node = node.parent
        return node?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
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

    private class SinglePageUpstream(private val html: String) : JournalBrowserUpstream {
        override val isPoisoned: Boolean get() = false
        override fun close() {}

        override fun request(
            method: String,
            path: String,
            headers: Map<String, String>,
            body: ByteArray?,
        ): BrowserHttpResponse {
            val clean = path.substringBefore('?')
            if (clean == "/") return BrowserHttpResponse(302, listOf("Location" to "/a"), ByteArray(0))
            if (clean == "/a") {
                return BrowserHttpResponse(200, listOf("Content-Type" to "text/html; charset=utf-8"), html.encodeToByteArray())
            }
            return BrowserHttpResponse(404, listOf("Content-Type" to "text/plain"), "Not Found".encodeToByteArray())
        }
    }

    private companion object {
        const val UNFOLDED = "2200x2000"
        const val FOLDED = "1080x2000"

        private val TWO_SIDES_BACK_HTML = """
            <!DOCTYPE html>
            <html>
            <body>
            <main id="app">Two-sides journal</main>
            <script>
            (function() {
              const host = window.solstoneJournalHost;
              let layer = false;
              let links = 0;
              let seq = 0;
              window.__undone = [];
              window.__declineNextBack = false;
              function stateNow() {
                if (layer) return 'layer';
                if (links > 0) return 'link';
                return 'none';
              }
              function emit() {
                if (host && Array.isArray(host.types) && host.types.includes('back.state')) {
                  host.send({ type: 'back.state', id: 'back:' + (++seq), version: 1, state: stateNow() });
                }
              }
              window.solstoneJournalBackState = stateNow;
              window.solstoneJournalBack = function() {
                if (window.__declineNextBack) {
                  window.__declineNextBack = false;
                  return false;
                }
                const s = stateNow();
                if (s === 'none') return false;
                if (s === 'layer') { layer = false; window.__undone.push('layer'); }
                else if (s === 'link') { links -= 1; window.__undone.push('link'); }
                requestAnimationFrame(emit);
                return true;
              };
              window.__menuSwitch = function() {
                history.pushState({ menu: ++seq }, '', '#menu-' + seq);
                links = 0;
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
              emit();
            })();
            </script>
            </body>
            </html>
        """.trimIndent()
    }
}
