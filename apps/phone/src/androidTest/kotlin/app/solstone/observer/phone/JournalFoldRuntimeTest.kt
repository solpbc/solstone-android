// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.ActivityManager
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.Choreographer
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.webkit.WebView
import android.widget.EditText
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import app.solstone.core.i18n.phoneText
import app.solstone.core.identity.PairingGeneration
import app.solstone.core.pl.HttpResponse
import app.solstone.core.pl.PlHttpClient
import app.solstone.core.pl.TilesApi
import app.solstone.core.pl.browser.BrowserRequestBodySource
import app.solstone.core.pl.browser.BrowserResponseSink
import app.solstone.core.pl.browser.JournalBrowserOriginKeeper
import app.solstone.core.pl.browser.JournalBrowserSession
import app.solstone.core.pl.browser.JournalBrowserUpstream
import app.solstone.core.push.NoticeProbe
import app.solstone.core.push.noticeScope
import app.solstone.observer.formfactor.phone.EXTRA_PHONE_ROUTE
import app.solstone.observer.formfactor.phone.PhoneRoute
import app.solstone.observer.formfactor.phone.encodePhoneRoute
import app.solstone.platform.tilehost.SolstoneTileHost
import app.solstone.platform.tilehost.TilePackage
import app.solstone.platform.work.syncStores
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The journal through a real change of window size, as folding and unfolding make it.
 *
 * ⚠ No Compose rule here. It measures the app from the test's own thread, and a real resize measures it
 * from the main one at the same moment, which ends the process. This drives the app through the system.
 */
@RunWith(AndroidJUnit4::class)
class JournalFoldRuntimeTest {
    @get:Rule
    val permissions: GrantPermissionRule = GrantPermissionRule.grant(
        Manifest.permission.RECORD_AUDIO,
        Manifest.permission.CAMERA,
        Manifest.permission.ACCESS_COARSE_LOCATION,
        Manifest.permission.POST_NOTIFICATIONS,
    )

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val loadedUrls = CopyOnWriteArrayList<String>()
    private val sessions = CopyOnWriteArrayList<JournalBrowserSession>()
    private val streamsOpened = AtomicInteger(0)
    private val keeper = JournalBrowserOriginKeeper(JournalSheetOriginRuntimeTest.MemoryOriginStore())
    private var upstreamFactory: () -> JournalBrowserUpstream =
        { JournalSheetOriginRuntimeTest.LiveChannelUpstream(streamsOpened) }
    private lateinit var shell: PhoneShellActivity
    @Volatile private var connected = true

    @Before
    fun setUp() {
        resetObserverRuntime()
        resetPersistence(context)
        syncStores(context).journalConfirmationStore.confirm("client-fp")
        PhoneJournalTestHooks.onLoadUrl = { loadedUrls.add(it) }
        PhoneJournalTestHooks.journalOnline = true
        PhoneJournalTestHooks.pairingSnapshotOverride = JournalSheetOriginRuntimeTest.committedSnapshot()
        PhoneJournalTestHooks.sessionOverride = {
            val session = JournalBrowserSession(
                pairing = { PairingGeneration("inst1", "sha256:cert") },
                accessStillCurrent = { connected },
                upstreamFactory = { upstreamFactory() },
                diag = {},
                originKeeper = keeper,
            )
            sessions.add(session)
            LiveJournalSheetSession(session)
        }
    }

    @After
    fun tearDown() {
        run("wm size reset")
        resetObserverRuntime()
        val madeUpTiles = PhoneJournalTestHooks.tilesPairing != null
        PhoneJournalTestHooks.reset()
        if (madeUpTiles) app.tilePins.followPairing()
        sessions.forEach { runCatching { it.stop() } }
        keeper.clear()
    }

    @Test
    fun aFoldKeepsTheSamePageAndItsWords() = unfolded {
        awaitLivePage()
        val web = checkNotNull(page())
        evaluate(web, "document.body.innerHTML = '<input value=\"draft\">'")
        tap(web)
        resize(FOLDED)
        awaitPage("over Home") { !atRest(it) }
        assertSame(web, page())
        resize(UNFOLDED)
        awaitPage("back beside Home") { atRest(it) }
        assertSame(web, page())
        assertEquals("\"draft\"", evaluate(web, "document.querySelector('input').value"))
        assertEquals("the page was asked for again", 1, loadedUrls.size)
    }

    @Test
    fun changingTextSizeKeepsTheEditBesideHome() {
        assumeTrue(Build.HARDWARE == "ranchu")
        val previous = start("settings get system font_scale").bufferedReader().use { it.readText().trim() }
        fun scale(percent: Int) {
            run("settings put system font_scale " + percent / 100f)
            waitUntil("font scale $percent", 15_000) {
                context.resources.configuration.fontScale == percent / 100f
            }
        }
        try {
            scale(100)
            unfolded {
                awaitLivePage()
                val web = checkNotNull(page())
                tap(web)
                evaluate(
                    web,
                    """
                    history.pushState(null, '', '#edit');
                    document.body.innerHTML = '<input>';
                    const field = document.querySelector('input');
                    field.value = 'garden plan';
                    field.focus();
                    field.setSelectionRange(7, 11);
                    """.trimIndent(),
                )
                for (percent in listOf(115, 100)) {
                    scale(percent)
                    awaitPage("beside Home at $percent%") { atRest(it) && it.settings.textZoom == percent }
                    assertSame(web, page())
                    assertEquals(1, loadedUrls.size)
                    assertEquals(
                        "\"#edit:garden plan:7:11\"",
                        evaluate(
                            web,
                            """
                            (f => [location.hash, f.value, f.selectionStart, f.selectionEnd].join(':'))(document.activeElement)
                            """.trimIndent(),
                        ),
                    )
                }
            }
        } finally {
            if (previous == "null") {
                run("settings delete system font_scale")
            } else {
                run("settings put system font_scale " + previous.toFloat())
            }
        }
    }

    /** A wider page is shorter, so going there and back would otherwise end above where the owner was. */
    @Test
    fun aWidthThatReturnsBringsItsPlaceBackUnlessSomethingScrolled() = withALongPage { web, fold, unfold ->
        val before = places(web)
        unfold()
        assertFalse("the page didn't change with its width, so this shows nothing", near(before, places(web)))
        fold()
        assertBackAt(before, web)

        unfold()
        val at = IntArray(2)
        onMain { web.getLocationOnScreen(at) }
        val x = at[0] + web.width / 2
        run("input swipe $x 700 $x 1500 300")
        SystemClock.sleep(1_500)
        fold()
        assertFalse("the owner's own scrolling was undone", near(before, places(web)))
    }

    /** Each return may be a pixel off. That mustn't add up. */
    @Test
    fun foldingAgainAndAgainDoesNotMoveThePlace() = withALongPage { web, fold, unfold ->
        val before = places(web)
        repeat(10) {
            unfold()
            fold()
        }
        assertBackAt(before, web)
    }

    /** What the owner opened in between is another page, though it can share the first one's path. */
    @Test
    fun aPlaceIsNotPutBackOnWhatWasOpenedSince() = withALongPage { web, fold, unfold ->
        unfold()
        evaluate(web, "history.pushState(null, '', '#one'); scrollTo(0, 0)")
        SystemClock.sleep(1_000)
        fold()
        assertEquals("0", evaluate(web, "Math.round(scrollY)"))
    }

    @Test
    fun thePageLockLiftingBringsThePlaceBackAndThenLeavesThePageAlone() = withALongPage { web, _, _ ->
        val before = places(web)
        fun lock() {
            evaluate(web, "document.documentElement.setAttribute('data-dashboard-covered', ''); document.body.hidden = true")
            SystemClock.sleep(1_000)
        }
        val lift = "document.body.hidden = false; document.documentElement.removeAttribute('data-dashboard-covered');"
        lock()
        assertFalse("the lock left the place alone, so this shows nothing", near(before, places(web)))
        evaluate(web, lift)
        SystemClock.sleep(1_000)
        assertBackAt(before, web)

        lock()
        evaluate(web, "$lift setTimeout(() => scrollTo(0, 50), 200)")
        SystemClock.sleep(1_000)
        assertEquals("the page's own scrolling was undone", "50", evaluate(web, "Math.round(scrollY)"))
        lock()
        evaluate(web, lift)
        SystemClock.sleep(1_000)
        assertEquals("the page's own scrolling was undone later", "50", evaluate(web, "Math.round(scrollY)"))
    }

    @Test
    fun aFoldDuringTheFirstLoadAsksForThePageOnce() {
        val answer = CountDownLatch(1)
        val asked = AtomicInteger(0)
        onEachRequest { path, _ ->
            if (path == "/") {
                asked.incrementAndGet()
                answer.await(30, TimeUnit.SECONDS)
            }
            false
        }
        try {
            unfolded {
                waitUntil("the first load", 15_000) { asked.get() == 1 && page() != null }
                tap(checkNotNull(page()))
                resize(FOLDED)
                awaitPage("over Home") { !atRest(it) }
                resize(UNFOLDED)
                awaitPage("back beside Home") { atRest(it) }
                answer.countDown()
                waitUntil("the page", 15_000) { streamsOpened.get() == 1 }
                assertEquals("\"journal\"", evaluate(checkNotNull(page()), "document.body.innerText.trim()"))
                assertEquals(1, asked.get())
                assertEquals(1, loadedUrls.size)
            }
        } finally {
            answer.countDown()
        }
    }

    @Test
    fun aPageWithNoConnectionIsCoveredAndIsTheSamePageAfter() = unfolded {
        awaitLivePage()
        val web = checkNotNull(page())
        evaluate(web, "window.mark = 'same'")
        onMain { PhoneJournalTestHooks.journalOnline = false }
        waitUntil("the page to be covered", 20_000) { onMain { web.alpha == 0f } }
        onMain { PhoneJournalTestHooks.journalOnline = true }
        waitUntil("the page to come back", 5_000) { onMain { web.alpha == 1f } }
        assertSame(web, page())
        assertEquals("\"same\"", evaluate(web, "mark"))
        assertEquals(1, loadedUrls.size)
    }

    /** A tablet lies there all night. With its screen off nothing recomposes, which doesn't stop a wait. */
    @Test
    fun nothingLooksForTheJournalWithTheScreenOff() = unfolded {
        assumeTrue("never put a real device to sleep for this", Build.HARDWARE == "ranchu")
        awaitLivePage()
        val looked = AtomicInteger(0)
        PhoneJournalTestHooks.onJournalLookedFor = { looked.incrementAndGet() }
        onMain { PhoneJournalTestHooks.journalOnline = false }
        waitUntil("it to be looked for again and again", 40_000) { looked.get() >= 2 }
        run("input keyevent KEYCODE_SLEEP")
        waitUntil("the app to leave the screen", 10_000) { !resumed() }
        val before = looked.get()
        // The waits between two looks grow to 30 seconds.
        SystemClock.sleep(90_000)
        assertEquals("looked for with the screen off", before, looked.get())
        wakeUp()
        waitUntil("it to be looked for again", 30_000) { looked.get() > before }
    }

    /**
     * When the pairing's origin is cleared, the open page is destroyed at once and its port is drained
     * before being released, so a squatter on the port is never handed a pending request.
     */
    @Test
    fun aRevokedOriginDestroysThePageAndHandsNothingToASquatter() {
        unfolded {
            awaitLivePage()
            val web = checkNotNull(page())
            awaitDrawn(web)
            JournalSheetOriginRuntimeTest.Squatter(URI(loadedUrls.last()).port).use { other ->
                evaluate(web, "setInterval(() => fetch('/x').catch(() => {}), 50)")
                connected = false
                onMain { keeper.clear() }
                waitUntil("the page to go", 5_000) { page() == null }
                waitUntil("the port to be let go", 15_000) { other.bound.get() }
                SystemClock.sleep(2_000)
                assertEquals("handed: ${other.heads}", 0, other.received.get())
            }
        }
    }

    @Test
    fun aPairingTheJournalNoLongerTakesIsNotTriedAgain() =
        withAccessEndingDuringTheFirstLoad { asked ->
            SystemClock.sleep(5_000)
            assertNull("the journal took its place again", page())
            assertEquals(1, asked())
        }

    @Test
    fun aPairingTheJournalNoLongerTakesIsRepairedOnOneSide() =
        withAccessEndingDuringTheFirstLoad(over = true) {
            waitUntil("the pairing to open", 10_000) { onMain { shell.isPairingOpenForTest() } }
            assertFalse("the journal is still open", onMain { shell.isJournalOpenForTest() })
        }

    /** Beside Home, or [over] it in a window with one side, where the journal has to be opened first. */
    private fun withAccessEndingDuringTheFirstLoad(
        over: Boolean = false,
        then: (asked: () -> Int) -> Unit,
    ) {
        val asked = AtomicInteger(0)
        val answer = CountDownLatch(1)
        onEachRequest { path, _ ->
            if ((over || path == "/") && asked.incrementAndGet() == 1) answer.await(30, TimeUnit.SECONDS)
            false
        }
        try {
            inWindow(if (over) FOLDED else UNFOLDED) {
                if (over) waitUntil("the journal to open", 15_000) { onMain { shell.openJournalAt("/app/today") } }
                waitUntil("the first load", 15_000) { asked.get() >= 1 && page() != null }
                val waiting = page()
                onMain { PhoneJournalTestHooks.journalOnline = false }
                connected = false
                answer.countDown()
                waitUntil("the page to go", 10_000) { page() !== waiting }
                SystemClock.sleep(2_000)
                connected = true
                onMain { PhoneJournalTestHooks.journalOnline = true }
                then(asked::get)
            }
        } finally {
            answer.countDown()
        }
    }

    @Test
    fun anOfflinePageHidesAndLocksWhenTheDeviceLocks() = withDeviceUnlock { pin ->
        unlock(pin)
        val web = checkNotNull(page())
        awaitDrawn(web)
        onMain { PhoneJournalTestHooks.journalOnline = false }
        run("input keyevent KEYCODE_SLEEP")
        waitUntil("the app to leave the screen", 10_000) { !resumed() }
        wakeUp()
        SystemClock.sleep(1_000)
        assertTrue(covered())
    }

    /** Going between one side and two is not leaving the journal: not then, and not when the old place is gone. */
    @Test
    fun aFoldKeepsTheUnlock() = withDeviceUnlock { pin ->
        SystemClock.sleep(2_000)
        assertTrue(covered())
        assertFalse("a journal at rest asked for the unlock", prompting())
        unlock(pin)
        val locks = AtomicInteger(0)
        onMain { shell.dashboardLock.onLock = { locks.incrementAndGet() } }
        val web = checkNotNull(page())
        tap(web)
        for (size in listOf(FOLDED, UNFOLDED, FOLDED, UNFOLDED)) {
            resize(size)
            awaitPage(size) { atRest(it) == (size == UNFOLDED) }
            SystemClock.sleep(3_000)
            assertFalse("locked by going to $size", covered())
            assertFalse(prompting())
        }
        assertEquals("a fold counted as a lock", 0, locks.get())
        assertSame(web, page())
    }

    @Test
    fun aPageOnTopKeepsTheUnlock() = withDeviceUnlock { pin ->
        unlock(pin)
        val web = checkNotNull(page())
        openImport()
        waitUntil("a page on top", 10_000) { behind(web) }
        SystemClock.sleep(1_000)
        assertFalse(covered())
        run("input keyevent KEYCODE_BACK")
        waitUntil("the journal", 10_000) { !behind(web) }
        assertSame(web, page())
        assertFalse(covered())
        assertFalse(prompting())
    }

    /** On one side a canceled prompt leaves the unlock button, whatever brings the owner back to the journal. */
    @Test
    fun aCanceledPromptOverHomeIsNotAskedAgain() = withDeviceUnlock { pin ->
        unlock(pin)
        tap(checkNotNull(page()))
        resize(FOLDED)
        awaitPage("over Home") { !atRest(it) }
        onMain { shell.dashboardLock.lock() }
        waitUntil("the unlock prompt", 10_000) { prompting() }
        SystemClock.sleep(1_500)
        // Where the prompt has the on-screen keyboard up, the first back only closes that.
        for (attempt in 1..2) {
            run("input keyevent KEYCODE_BACK")
            val until = SystemClock.elapsedRealtime() + 5_000
            while (prompting() && SystemClock.elapsedRealtime() < until) SystemClock.sleep(100)
            if (!prompting()) break
        }
        assertFalse("the prompt did not go", prompting())
        val opened = shell.journalOpenSequenceForTest()
        deliver(notice("/app/today"))
        waitUntil("the journal to be asked for", 10_000) { shell.journalOpenSequenceForTest() > opened }
        SystemClock.sleep(2_000)
        assertTrue(covered())
        assertFalse("asked again", prompting())
    }

    /**
     * Beside Home a page that failed is tried again by itself. That mustn't keep covering what the owner has
     * open, and the notice is done once its page comes, also from the address the journal sends it on to.
     */
    @Test
    fun aNoticeThatKeepsFailingShowsItselfOnceAndIsDoneWhenItsPageComes() {
        val asked = AtomicInteger(0)
        val down = AtomicBoolean(true)
        onEachRequest { path, sink ->
            if (path != "/app/today") return@onEachRequest false
            asked.incrementAndGet()
            if (down.get()) throw IOException("no connection")
            sink.onStatusAndHeaders(302, "Found", listOf("Location" to "/app/today/", "Content-Length" to "0"))
            sink.onComplete()
            true
        }
        unfolded {
            awaitLivePage()
            deliver(notice("/app/today"))
            waitUntil("the notice on top", 15_000) { find("close") != null }
            run("input keyevent KEYCODE_BACK")
            waitUntil("nothing on top", 10_000) { find("close") == null }
            val before = asked.get()
            waitUntil("two more tries", 60_000) {
                assertNull("it opened itself again", find("close"))
                asked.get() >= before + 2
            }
            SystemClock.sleep(1_000)
            assertNull("it opened itself again", find("close"))
            assertNotNull("the notice was dropped", shell.noticeNonceForTest())

            down.set(false)
            waitUntil("the notice's page", 60_000) {
                page()?.let { evaluate(it, "location.pathname") } == "\"/app/today/\""
            }
            waitUntil("the notice to be done", 5_000) { shell.noticeNonceForTest() == null }
        }
    }

    @Test
    fun theDeviceLockingDuringAFoldEndsTheUnlock() = endsTheUnlock("KEYCODE_SLEEP")

    @Test
    fun leavingTheScreenDuringAFoldEndsTheUnlock() = endsTheUnlock("KEYCODE_HOME")

    @Test
    fun closingTheJournalRightAfterAFoldEndsTheUnlockAtOnce() = withDeviceUnlock { pin ->
        unlock(pin)
        tap(checkNotNull(page()))
        run("wm size $FOLDED")
        waitUntil("the full-screen journal's close button", 10_000) { click(phoneText("android.home.show")) }
        waitUntil("the journal to close", 2_000) { page() == null }
        assertTrue("closing left the journal unlocked", covered())
        SystemClock.sleep(2_000)
        assertTrue(covered())
        assertFalse(prompting())
    }

    /** Closing slides away before reporting close, and unfolding takes it down first. */
    @Test
    fun closingWithATapOutsideCountsEvenWhenUnfoldingCutsItShort() = withDeviceUnlock { pin ->
        unlock(pin)
        tap(checkNotNull(page()))
        resize(FOLDED)
        awaitPage("over Home") { !atRest(it) }
        run("settings put global animator_duration_scale 10")
        try {
            SystemClock.sleep(500)
            assertTrue("the journal's close button", click(phoneText("android.home.show")))
            SystemClock.sleep(200)
            assertTrue("the journal had already gone", page()?.let { onMain { !atRest(it) } } == true)
            resize(UNFOLDED)
            awaitPage("back beside Home") { atRest(it) }
            assertTrue("closed, but still unlocked", covered())
        } finally {
            run("settings put global animator_duration_scale 1")
        }
    }

    /** [key] reaches the system before, with and at several points after the change of size. */
    private fun endsTheUnlock(key: String) = withDeviceUnlock { pin ->
        unlock(pin)
        for (after in listOf(-60L, 0L, 60L, 150L, 300L)) {
            val web = checkNotNull(page())
            // Leaving counts at once, as an owner can ask it to. One plain color, so a recording of
            // the screen shows any frame the page is in.
            evaluate(web, """window.solstoneJournalHost.send({type:'dashboardLock.policy', id:'now', version:1,
                pinEnabled:true, timeoutSeconds:0});
                document.body.innerHTML = ''; document.documentElement.style.background = '#ff00ff'""")
            tap(web)
            val inOrder = listOf("wm size $FOLDED", "input keyevent $key").let { if (after < 0) it.reversed() else it }
            val first = start(inOrder[0])
            SystemClock.sleep(kotlin.math.abs(after))
            val second = start(inOrder[1])
            first.use { it.readBytes() }
            second.use { it.readBytes() }
            waitUntil("the app to leave the screen", 10_000) { !resumed() }

            val readable = AtomicInteger(0)
            val watching = AtomicBoolean(true)
            val frame = object : Choreographer.FrameCallback {
                override fun doFrame(time: Long) {
                    if (!shell.dashboardLock.covered || web.alpha > 0f) readable.incrementAndGet()
                    if (watching.get()) Choreographer.getInstance().postFrameCallback(this)
                }
            }
            onMain { Choreographer.getInstance().postFrameCallback(frame) }
            if (key == "KEYCODE_SLEEP") {
                wakeUp()
            } else {
                run(
                    "am start -a android.intent.action.MAIN -c android.intent.category.LAUNCHER " +
                        "-n ${context.packageName}/${PhoneShellActivity::class.java.name}",
                )
            }
            waitUntil("the app to come back", 15_000) { resumed() }
            SystemClock.sleep(1_000)
            watching.set(false)
            assertEquals("readable frames, $key ${after}ms after the fold", 0, readable.get())
            assertTrue(covered())
            // Before unfolding: Android 15 takes its system bars down if a window changes under a prompt.
            unlock(pin)
            resize(UNFOLDED)
            awaitPage("back beside Home") { atRest(it) }
        }
    }

    /** A tile beside Home covers the journal. The owner hasn't left it, however soon its lock counts leaving. */
    @Test
    fun aWebTileBesideHomeKeepsTheJournalOutOfReachAndUnlocked() = withDeviceUnlock { pin ->
        unlock(pin)
        val web = checkNotNull(page())
        lockAtOnce(web)
        evaluate(web, "document.body.innerHTML = '<p>secret words</p><button>secret button</button><input id=field value=was>'; field.focus()")
        waitUntil("the page's own words", 10_000) { anywhere("secret words") != null }
        openNoticeTile()
        SystemClock.sleep(1_500)
        assertNull("a screen reader reaches the page under the tile", anywhere("secret words"))
        assertNull(anywhere("secret button"))
        assertNotNull("Home is out of reach", anywhere("import"))
        run("input keyevent KEYCODE_TAB KEYCODE_TAB KEYCODE_TAB KEYCODE_TAB KEYCODE_DPAD_DOWN KEYCODE_DPAD_RIGHT")
        run("input text abc")
        SystemClock.sleep(500)
        assertEquals("typing reaches the page under the tile", "\"was\"", evaluate(web, "field.value"))
        assertFalse("the tile locked the journal", covered())
        run("input keyevent KEYCODE_BACK")
        waitUntil("the journal", 10_000) { !tileIsUp() && resumed() }
        waitUntil("the page's own words again", 10_000) { anywhere("secret words") != null }
        assertSame(web, page())
        assertFalse(covered())
        assertFalse(prompting())
    }

    @Test
    fun leavingTheAppWithAWebTileBesideHomeEndsTheUnlock() = withDeviceUnlock { pin ->
        for (key in listOf("KEYCODE_HOME", "KEYCODE_SLEEP")) {
            unlock(pin)
            lockAtOnce(checkNotNull(page()))
            openNoticeTile()
            run("input keyevent $key")
            waitUntil("$key to lock the journal", 10_000) { covered() }
            if (key == "KEYCODE_HOME") run(launch()) else wakeUp()
            if (tileIsUp()) run("input keyevent KEYCODE_BACK")
            waitUntil("the app without the tile", 10_000) { resumed() && !tileIsUp() }
            assertTrue(covered())
        }
    }

    /** Something else is over the tile, but Android never stops the app for it. */
    @Test
    fun whatIsOverAWebTileCountsAsLeaving() = withDeviceUnlock { pin ->
        unlock(pin)
        lockAtOnce(checkNotNull(page()))
        openNoticeTile()
        // A fold or a resize is not that.
        resize("2100x2000")
        SystemClock.sleep(1_000)
        assertFalse("a resize locked the journal", covered())
        onMain {
            shell.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "made up"), null))
        }
        waitUntil("the sheet over the tile to lock the journal", 10_000) { covered() }
        assertEquals("the app was stopped, so this checks nothing", Lifecycle.State.STARTED, onMain { shell.lifecycle.currentState })
        waitUntil("the sheet to get the keys", 10_000) { withTheKeys()?.packageName.let { it != null && it != context.packageName } }
        run("input keyevent KEYCODE_BACK")
        waitUntil("the tile again", 10_000) { within(withTheKeys(), NOTICE) != null }
        run("input keyevent KEYCODE_BACK")
        waitUntil("the app without the tile", 10_000) { resumed() && !tileIsUp() }
        assertTrue(covered())
    }

    /** With no tile the page locks after a minute that nobody touches it. Under a tile the app does. */
    @Test
    fun aWebTileLeftAloneEndsTheUnlock() = withDeviceUnlock { pin ->
        unlock(pin)
        lockAtOnce(checkNotNull(page()))
        openNoticeTile()
        SystemClock.sleep(61_000)
        run("input keyevent KEYCODE_BACK")
        waitUntil("the app without the tile", 10_000) { resumed() && !tileIsUp() }
        assertTrue(covered())
    }

    /** All of these come to the app itself, which is under the tile. */
    @Test
    fun whatOpensNextTakesTheWebTilesPlace() = unfolded {
        awaitLivePage()
        seeEveryWindow()
        val web = checkNotNull(page())
        openNoticeTile()
        run(launch())
        waitUntil("the journal after the app's icon", 10_000) { !tileIsUp() && resumed() && !behind(web) }

        openNoticeTile()
        run("input keyevent KEYCODE_ESCAPE")
        waitUntil("the journal after Escape", 10_000) { !tileIsUp() && resumed() && !behind(web) }

        openNoticeTile()
        assertTrue(click("import"))
        waitUntil("a page Home opened", 10_000) { !tileIsUp() && resumed() && behind(web) }

        // And the other way round: a tile closes the page that was there.
        openNoticeTile()
        run("input keyevent KEYCODE_BACK")
        waitUntil("the journal after the tile", 10_000) { !tileIsUp() && resumed() && !behind(web) }
        assertSame(web, page())
    }

    /** Back from another app the way recents does it, not by the app's icon: the tile is still up, and still over the page. */
    @Test
    fun aWebTileIsStillThereAfterAnotherApp() = unfolded {
        awaitLivePage()
        seeEveryWindow()
        val web = checkNotNull(page())
        evaluate(web, "document.body.innerHTML = '<p>secret words</p>'")
        waitUntil("the page's own words", 10_000) { anywhere("secret words") != null }
        openNoticeTile()
        for (away in listOf(2_500L, 0L)) {
            run("input keyevent KEYCODE_HOME")
            waitUntil("the app to leave the screen", 10_000) { !tileIsUp() }
            SystemClock.sleep(away)
            onMain {
                context.getSystemService(ActivityManager::class.java).appTasks
                    .first { it.taskInfo.baseActivity?.className == PhoneShellActivity::class.java.name }
                    .moveToFront()
            }
            waitUntil("the tile again", 10_000) { tileIsUp() }
            SystemClock.sleep(1_500)
            assertTrue("the tile closed by itself", tileIsUp())
            assertNull("a screen reader reaches the page under the tile", anywhere("secret words"))
        }
        run("input keyevent KEYCODE_BACK")
        waitUntil("the journal", 10_000) { !tileIsUp() && resumed() && anywhere("secret words") != null }
        assertSame(web, page())
    }

    /** One opening of the tile through every change: the same page, with the words the owner had typed. */
    @Test
    fun aFoldKeepsTheWebTileAndItsWords() = withAMadeUpTile {
        openTile()
        val beside = bounds(checkNotNull(tileField()))
        assertTrue("the tile isn't on the right: $beside", beside.left > 400)
        run("input tap ${beside.centerX()} ${beside.centerY()}")
        run("input text half")
        waitUntil("the words", 5_000) { tileField()?.text?.toString() == "half" }
        for (size in listOf(FOLDED, UNFOLDED, FOLDED, UNFOLDED)) {
            resize(size)
            waitUntil("the tile in its place, $size", 10_000) {
                tileField()?.let { (bounds(it).left > 400) == (size == UNFOLDED) } == true
            }
            assertEquals("half", tileField()?.text?.toString())
            assertEquals("the tile was opened again", 1, tilesOpened.get())
        }
        assertTrue(click("close"))
        waitUntil("the journal", 10_000) { resumed() && page()?.let { atRest(it) && !behind(it) } == true }
    }

    /** The journal under the tile stays unlocked while the owner is busy in it, so the app has to hear of that. */
    @Test
    fun whatTheOwnerDoesInAWebTileCounts() = withAMadeUpTile {
        openTile()
        fun counts(what: String, act: () -> Unit) {
            SystemClock.sleep(1_500)
            val before = checkNotNull(onMain { shell.dashboardLock.tileTouchedAt })
            act()
            waitUntil(what, 5_000) { (onMain { shell.dashboardLock.tileTouchedAt } ?: 0L) > before }
        }
        val field = bounds(checkNotNull(tileField()))
        counts("a touch") { run("input tap ${field.centerX()} ${field.centerY()}") }
        counts("typing") { run("input text half") }
        SystemClock.sleep(1_500)
        val untouched = onMain { shell.dashboardLock.tileTouchedAt }
        SystemClock.sleep(3_000)
        assertEquals("nobody touched it", untouched, onMain { shell.dashboardLock.tileTouchedAt })
        assertTrue(click("close"))
        waitUntil("the journal", 10_000) { resumed() && tileField() == null }
        assertNull(onMain { shell.dashboardLock.tileTouchedAt })
    }

    /** On one side the tile fills the window. The owner closes it there and is on Home, not in the journal. */
    @Test
    fun closingAWebTileRightAfterAFoldLeavesHome() = withAMadeUpTile {
        openTile()
        run("wm size $FOLDED")
        waitUntil("the tile's own way back", 10_000) { click("back") }
        waitUntil("the tile to close", 10_000) { tileField() == null && resumed() }
        SystemClock.sleep(1_500)
        assertNull("the journal opened over Home", page())
        assertNotNull(anywhere("import"))
    }

    /** The keys are the tile's while it is open. Whatever its page does with them, they get the owner out, and back to its card. */
    @Test
    fun theKeysGetOutOfAWebTile() = withAMadeUpTile {
        theKeysGetOut(up = { tileField() != null }) {
            waitUntil("the keys to reach the field", 10_000) {
                run("input keyevent KEYCODE_TAB")
                SystemClock.sleep(300)
                focused()?.let(::field) != null
            }
            run("input text half")
            waitUntil("the words", 5_000) { tileField()?.text?.toString() == "half" }
        }
    }

    /** The same where the tile can't open and says why, which is all that a device with an older web view gets. */
    @Test
    fun theKeysGetOutOfAWebTileThatOnlySaysWhy() = unfolded {
        makeUpItsJournal()
        awaitLivePage()
        theKeysGetOut(up = { onMain { shell.dashboardLock.tileBeside } && anywhere("close") != null }) {}
    }

    private fun theKeysGetOut(up: () -> Boolean, intoThePage: () -> Unit) {
        val pins = CountDownLatch(1)
        app.tilePins.checkNow { pins.countDown() }
        assertTrue("the list of tiles", pins.await(10, TimeUnit.SECONDS))
        waitUntil("the tile's card", 10_000) { anywhere(MadeUpTile.NAME) != null }
        run("input keyevent KEYCODE_TAB")
        waitUntil("focus on the card", 10_000) {
            anywhere(MadeUpTile.NAME)?.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            onItsCard()
        }
        // Only the first time is the card given focus. After that it has to come back by itself.
        for (way in listOf("Escape", "Back", "the X")) {
            run("input keyevent KEYCODE_ENTER")
            waitUntil("the tile", 20_000) { up() }
            intoThePage()
            when (way) {
                "Escape" -> run("input keyevent KEYCODE_ESCAPE")
                "Back" -> run("input keyevent KEYCODE_BACK")
                else -> {
                    waitUntil("the keys to reach the X", 15_000) {
                        run("input keyevent KEYCODE_TAB")
                        SystemClock.sleep(300)
                        within(focused(), "close") != null
                    }
                    run("input keyevent KEYCODE_ENTER")
                }
            }
            waitUntil("$way to close the tile", 10_000) { resumed() && onMain { !shell.dashboardLock.tileBeside } }
            waitUntil("focus back on the card after $way", 5_000) { onItsCard() }
        }
        // Opened with a finger while the keys were elsewhere. Until a key moves or types something, Android
        // stays in touch mode, where nothing on Home can have focus. Escape alone doesn't end that.
        run("input keyevent KEYCODE_TAB")
        waitUntil("the keys to go on from the card", 5_000) { !onItsCard() }
        val card = Rect().also { checkNotNull(anywhere(MadeUpTile.NAME)).getBoundsInScreen(it) }
        run("input tap ${card.centerX()} ${card.centerY()}")
        waitUntil("the tapped tile", 20_000) { up() }
        run("input keyevent KEYCODE_TAB")
        intoThePage()
        run("input keyevent KEYCODE_ESCAPE")
        waitUntil("the tapped tile to close", 10_000) { resumed() && onMain { !shell.dashboardLock.tileBeside } }
        waitUntil("focus on the tapped card", 5_000) { onItsCard() }
    }

    private fun focused() = instrumentation.uiAutomation.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)

    private fun onItsCard() = anywhere(MadeUpTile.NAME)?.let { it.refresh() && it.isFocused } == true

    @Test
    fun managingAWebTileGoesToTheJournalBesideHome() = withAMadeUpTile {
        openTile()
        waitUntil("the tile's menu", 5_000) { click("more options") }
        waitUntil("its entry", 5_000) { click("manage in tiles") }
        waitUntil("the journal", 10_000) { tileField() == null && resumed() && page()?.let { atRest(it) && !behind(it) } == true }
        waitUntil("its tiles page", 10_000) { loadedUrls.any { URI(it).path == WebTileSessions.MANAGE_PATH } }
        SystemClock.sleep(2_000)
        assertNull("the tile came back", tileField())
    }

    /** The tile's own lock is the device's. Whatever the window does meanwhile, the tile is gone. */
    @Test
    fun theDeviceLockingDuringAFoldClosesALockedWebTile() = withDeviceUnlock { pin ->
        unlock(pin)
        makeUpATile()
        openTile(locked = true)
        for (after in listOf(0L, 150L)) {
            if (tileField() == null) openTile(locked = true)
            val fold = start("wm size $FOLDED")
            SystemClock.sleep(after)
            run("input keyevent KEYCODE_SLEEP")
            fold.use { it.readBytes() }
            wakeUp()
            SystemClock.sleep(1_500)
            assertNull("the tile is still there, ${after}ms", tileField())
            assertTrue(covered())
            resize(UNFOLDED)
            awaitPage("back beside Home") { atRest(it) }
            unlock(pin)
        }
    }

    private val app get() = context as PhoneApplication
    private val tilesOpened = AtomicInteger(0)

    /** The tile's own window without a tile in it. It says why there is none. */
    private fun openNoticeTile() {
        onMain { assertTrue("no room for a tile", shell.startTileBeside(Intent().putExtra(WebTileActivity.EXTRA_NOTICE, WebTileNotice.OFFLINE.wire))) }
        waitUntil("the tile beside Home", 15_000) { tileIsUp() }
    }

    private fun tileIsUp() = anywhere(NOTICE) != null

    private fun withAMadeUpTile(block: () -> Unit) = unfolded {
        makeUpATile()
        awaitLivePage()
        block()
    }

    /** ⚠ A tile needs a newer web view than most emulators have. Without one this checks nothing. */
    private fun makeUpATile() {
        val webView = androidx.webkit.WebViewCompat.getCurrentWebViewPackage(context)?.versionName
        assumeTrue("web view $webView opens no tiles", SolstoneTileHost.platformShortfall(Build.VERSION.SDK_INT, webView) == null)
        makeUpItsJournal()
    }

    private fun makeUpItsJournal() {
        seeEveryWindow()
        val home = JournalSheetOriginRuntimeTest.committedSnapshot().home
        PhoneJournalTestHooks.tilesConnect = { MadeUpTile(tilesOpened) }
        PhoneJournalTestHooks.tilesPairing = PairingGeneration(home.instanceId, home.clientCertFingerprint)
        app.tilePins.followPairing()
    }

    private fun openTile(locked: Boolean = false) {
        onMain {
            app.webTiles.open(WebTileOpenRequest(MadeUpTile.ID, "off", 0, pairing = checkNotNull(PhoneJournalTestHooks.tilesPairing), deviceLock = locked, lockEpoch = app.webTiles.lockEpoch)) {}
        }
        waitUntil("the made-up tile", 20_000) { tileField() != null }
    }

    private fun lockAtOnce(web: WebView) {
        seeEveryWindow()
        evaluate(web, """window.solstoneJournalHost.send({type:'dashboardLock.policy', id:'now', version:1,
            pinEnabled:true, timeoutSeconds:0})""")
    }

    private fun launch() = "am start -a android.intent.action.MAIN -c android.intent.category.LAUNCHER " +
        "-n ${context.packageName}/${PhoneShellActivity::class.java.name}"

    /** A tile beside Home has a window of its own, and only one window at a time is the active one. */
    private fun seeEveryWindow() {
        val automation = instrumentation.uiAutomation
        automation.serviceInfo = automation.serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
    }

    /** The window a key goes to. Another can already be drawn over it. */
    private fun withTheKeys() = instrumentation.uiAutomation.windows.firstOrNull { it.isFocused }?.root

    /**
     * WebView reports changes only to services Android lists as enabled, and the test's own automation isn't one.
     * Once WebView's tree is on for the process, a page read early would stay as it was then, so this reads afresh.
     */
    private fun anywhere(label: String): AccessibilityNodeInfo? {
        val automation = instrumentation.uiAutomation
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) automation.clearCache()
        return automation.windows.firstNotNullOfOrNull { within(it.root, label) }
    }

    /** The made-up page's only field, found by what it is: a web view may say a placeholder in more than one place. */
    private fun tileField(): AccessibilityNodeInfo? =
        instrumentation.uiAutomation.windows.firstNotNullOfOrNull { window -> window.root?.let(::field) }

    private fun field(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.className?.toString() == EditText::class.java.name) return node
        return (0 until node.childCount).firstNotNullOfOrNull { i -> node.getChild(i)?.let(::field) }
    }

    private fun bounds(node: AccessibilityNodeInfo) = Rect().also(node::getBoundsInScreen)

    /** Over Home, scrolled to its end, with a list inside that is too. */
    private fun withALongPage(block: (web: WebView, fold: () -> Unit, unfold: () -> Unit) -> Unit) = unfolded {
        awaitLivePage()
        val web = checkNotNull(page())
        tap(web)
        val fold = {
            resize(FOLDED)
            awaitPage("over Home") { !atRest(it) }
            SystemClock.sleep(1_500)
        }
        val unfold = {
            resize(UNFOLDED)
            awaitPage("beside Home") { atRest(it) }
            SystemClock.sleep(1_500)
        }
        fold()
        val row = "<i style=\"display:inline-block;width:150px;height:90px\">x</i>"
        evaluate(web, """document.body.style.margin = 0; document.body.innerHTML =
            '<div id="list" style="height:300px;overflow:auto">' + '$row'.repeat(400) + '</div>' + '$row'.repeat(400)""")
        evaluate(web, "list.scrollTop = list.scrollHeight; scrollTo(0, document.documentElement.scrollHeight)")
        SystemClock.sleep(1_000)
        block(web, fold, unfold)
    }

    /** How far the page and the list inside it are scrolled. */
    private fun places(web: WebView): List<Int> =
        checkNotNull(evaluate(web, "Math.round(scrollY) + ' ' + Math.round(document.getElementById('list').scrollTop)"))
            .trim('"').split(' ').map(String::toInt)

    /** The app counts a place within one pixel as reached, since a page can't always stop on the exact one. */
    private fun near(one: List<Int>, other: List<Int>) = one.zip(other).all { (a, b) -> abs(a - b) <= 1 }

    private fun assertBackAt(before: List<Int>, web: WebView) {
        val now = places(web)
        assertTrue("expected $before but was $now", near(before, now))
    }

    /** A page of ours is open on top of the journal. */
    private fun behind(web: WebView) = onMain {
        (web.parent as View).importantForAccessibility == View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    }

    /** The live journal, except where [answer] has answered by itself or thrown. */
    private fun onEachRequest(answer: (path: String, sink: BrowserResponseSink) -> Boolean) {
        upstreamFactory = {
            val live = JournalSheetOriginRuntimeTest.LiveChannelUpstream(streamsOpened)
            object : JournalBrowserUpstream by live {
                override fun requestStreaming(
                    method: String,
                    path: String,
                    headers: List<Pair<String, String>>,
                    bodySource: BrowserRequestBodySource?,
                    responseSink: BrowserResponseSink,
                ) {
                    if (!answer(path.substringBefore('?'), responseSink)) {
                        live.requestStreaming(method, path, headers, bodySource, responseSink)
                    }
                }
            }
        }
    }

    private fun notice(path: String): Intent {
        PhoneJournalTestHooks.noticeProbeOverride = { NoticeProbe.PageReady }
        val home = JournalSheetOriginRuntimeTest.committedSnapshot().home
        return JournalPushPoster.buildLaunchIntent(context, path, noticeScope(home.instanceId, home.clientCertFingerprint))
    }

    private fun openImport() =
        deliver(Intent().putExtra(EXTRA_PHONE_ROUTE, encodePhoneRoute(PhoneRoute.Import)))

    /** The scenario closes the activity by the intent it started with, so that one is put back. */
    private fun deliver(intent: Intent) = onMain {
        val before = shell.intent
        shell.deliverIntentForTest(intent)
        shell.intent = before
    }

    private fun unfolded(block: () -> Unit) = inWindow(UNFOLDED, block)

    private fun inWindow(size: String, block: () -> Unit) {
        resize(size)
        ActivityScenario.launch(PhoneShellActivity::class.java).use { scenario ->
            scenario.onActivity { shell = it }
            val launched = onMain { shell.intent }
            block()
            // Leaving a tile brings the app a new intent, and the scenario closes only the one it started with.
            onMain { shell.intent = launched }
        }
    }

    /**
     * Only on an isolated emulator whose screen lock is the PIN given as `screenPin`.
     * Never set a screen lock on a real device for this.
     */
    private fun withDeviceUnlock(block: (pin: String) -> Unit) {
        val pin = InstrumentationRegistry.getArguments().getString("screenPin").orEmpty()
        assumeTrue(
            pin.isNotEmpty() && Build.HARDWARE == "ranchu" &&
                context.getSystemService(KeyguardManager::class.java).isDeviceSecure,
        )
        val prefs = context.getSharedPreferences("dashboard-lock", Context.MODE_PRIVATE)
        prefs.edit().putBoolean("enabled", true).commit()
        try {
            unfolded {
                awaitLivePage()
                block(pin)
            }
        } finally {
            prefs.edit().remove("enabled").commit()
        }
    }

    private fun unlock(pin: String) {
        waitUntil("the lock", 10_000) { covered() }
        if (!prompting()) waitUntil("the unlock button", 10_000) { click("unlock") }
        waitUntil("the unlock prompt", 10_000) { prompting() }
        // A slow prompt can miss the first digits.
        for (attempt in 1..3) {
            enter(pin)
            val until = SystemClock.elapsedRealtime() + 5_000
            while (covered() && SystemClock.elapsedRealtime() < until) SystemClock.sleep(100)
            if (!covered()) break
        }
        assertFalse("the unlock", covered())
        // Android 15's own prompt takes the system bars down if the window changes while it closes.
        SystemClock.sleep(1_500)
    }

    private fun wakeUp() {
        run("input keyevent KEYCODE_WAKEUP")
        run("wm dismiss-keyguard")
        val locked = context.getSystemService(KeyguardManager::class.java).isDeviceSecure
        if (locked) enter(InstrumentationRegistry.getArguments().getString("screenPin").orEmpty())
        // An open tile is in front of the app, so with one the app itself stays paused.
        waitUntil("the app to come back", 15_000) { resumed() || tileIsUp() }
    }

    private fun enter(pin: String) {
        SystemClock.sleep(1_000)
        run("input text $pin")
        run("input keyevent KEYCODE_ENTER")
    }

    private fun <T> onMain(block: () -> T): T {
        val out = AtomicReference<T>()
        instrumentation.runOnMainSync { out.set(block()) }
        return out.get()
    }

    private fun covered() = onMain { shell.dashboardLock.covered }
    private fun prompting() = onMain { shell.dashboardLock.prompting }
    private fun resumed() = onMain { shell.dashboardLock.resumed }

    /** Beside Home the journal rests in two-side mode; over Home it fills one side. */
    private fun atRest(web: WebView) = web.isAttachedToWindow && shell.dashboardLock.resting

    private fun awaitLivePage() {
        waitUntil("the page beside Home", 15_000) { streamsOpened.get() == 1 }
        awaitPage("beside Home") { atRest(it) }
    }

    /**
     * Only a page that has been drawn stays up when its connection ends. Its script can run well before
     * that, most of all on a device that draws in software. WebView answers these in the order they were
     * asked, and the app's own word for a drawn page was asked for first.
     */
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
        awaitAnswer(web, drawn, "the page was not drawn")
    }

    /** A page that was taken down never answers, so that is said first. */
    private fun awaitAnswer(web: WebView, answered: CountDownLatch, otherwise: String) {
        if (answered.await(10, TimeUnit.SECONDS)) return
        fail(if (onMain { web.isAttachedToWindow }) otherwise else "the page was taken down")
    }

    private fun awaitPage(label: String, check: (WebView) -> Boolean) =
        waitUntil("the page $label", 15_000) { page()?.let { web -> onMain { check(web) } } == true }

    private fun page(): WebView? = onMain {
        val global = Class.forName("android.view.WindowManagerGlobal").getMethod("getInstance").invoke(null)
        val roots = global.javaClass.getDeclaredField("mViews").apply { isAccessible = true }.get(global) as List<*>
        fun find(view: View): WebView? {
            if (view is WebView && view.isAttachedToWindow && view.width > 0 && view.height > 0) return view
            if (view is ViewGroup) for (i in 0 until view.childCount) find(view.getChildAt(i))?.let { return it }
            return null
        }
        roots.filterIsInstance<View>().firstNotNullOfOrNull(::find)
    }

    /** What a fold does to the app: the same activity in a window of another size. */
    private fun resize(size: String) {
        run("wm size $size")
        val width = size.substringBefore('x').toInt()
        waitUntil("a window $size", 15_000) { context.resources.displayMetrics.widthPixels == width }
    }

    private fun start(command: String): InputStream =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))

    private fun run(command: String) {
        start(command).use { it.readBytes() }
    }

    /** The owner's own touch, through the system. */
    private fun tap(web: WebView) {
        val at = IntArray(2)
        onMain { web.getLocationOnScreen(at) }
        run("input tap ${at[0] + web.width / 2} ${at[1] + web.height / 2}")
        SystemClock.sleep(200)
    }

    /** Compose doesn't answer the system's own search by text, so this walks the tree. */
    private fun find(label: String): AccessibilityNodeInfo? = within(instrumentation.uiAutomation.rootInActiveWindow, label)

    private fun within(node: AccessibilityNodeInfo?, label: String): AccessibilityNodeInfo? {
        if (node == null || node.text?.toString() == label || node.contentDescription?.toString() == label ||
            node.hintText?.toString() == label
        ) return node
        for (i in 0 until node.childCount) within(node.getChild(i), label)?.let { return it }
        return null
    }

    private fun click(label: String): Boolean {
        var node = find(label) ?: anywhere(label)
        while (node != null && !node.isClickable) node = node.parent
        return node?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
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
        awaitAnswer(web, answered, "the page did not answer")
        return answer.get()
    }

    private companion object {
        const val UNFOLDED = "2200x2000"
        const val FOLDED = "1080x2000"
        const val NOTICE = "your journal isn't reachable right now. reconnect to open this tile."
    }

    /** One page with a field to type in, and no journal behind it. */
    private class MadeUpTile(private val opened: AtomicInteger) : PlHttpClient {
        override fun request(method: String, path: String, headers: Map<String, String>, body: ByteArray?, maxResponseBytes: Int): HttpResponse {
            fun json(text: String) = HttpResponse(200, emptyMap(), text.encodeToByteArray())
            return when {
                path == "/api/system/status" -> json("""{"capabilities":["tiles"],"tiles_pins_rev":"p1","dashboard_lock_revision":"off"}""")
                path == TilesApi.PINS_PATH ->
                    json("""{"pins_rev":"p1","items":[{"tile_id":"$ID","manifest_cid":"$MANIFEST_CID","name":"$NAME","pinned_at_ms":1}]}""")
                path.endsWith("/package") -> json(
                    """{"tile_id":"$ID","manifest_cid":"$MANIFEST_CID","name":"$NAME","origin":{"kind":"owner_file"},""" +
                        """"resources":[{"path":"/","cid":"$HTML_CID","size":${HTML.size},"content_type":"text/html; charset=utf-8"}]}""",
                )
                path.startsWith("/app/tiles/api/manifests/") -> HttpResponse(200, emptyMap(), MANIFEST)
                path.startsWith("/app/tiles/api/blobs/") -> HttpResponse(200, emptyMap(), HTML)
                path == WebTileSessions.OPEN_PATH ->
                    json("""{"session_id":"s${opened.incrementAndGet()}","tile_id":"$ID","manifest_cid":"$MANIFEST_CID","ready":{"op":"ready"}}""")
                path.endsWith("/close") -> json("{}")
                else -> HttpResponse(404, emptyMap(), ByteArray(0))
            }
        }

        companion object {
            const val ID = "tl_0123456789abcdef01234567"
            const val NAME = "garden"
            const val FIELD = "a word for the garden"
            private val HTML = ("<!doctype html><meta name=viewport content='width=device-width'><style>body{margin:0;background:#cfe8cf}" +
                "input{display:block;width:80%;height:160px;margin:40px auto;font-size:32px}</style><input placeholder='$FIELD'>" +
                // As a page may: it wants Escape for itself.
                "<script>addEventListener('keydown', e => { if (e.key == 'Escape') { e.preventDefault(); e.stopPropagation() } }, true)</script>").encodeToByteArray()
            private val MANIFEST = "made up".encodeToByteArray()
            private val HTML_CID = TilePackage.computeCidV1(0x55, HTML)
            private val MANIFEST_CID = TilePackage.computeCidV1(0x71, MANIFEST)
        }
    }
}
