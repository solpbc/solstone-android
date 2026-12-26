// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.Manifest
import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.SystemClock
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import app.solstone.core.diagnostics.DiagnosticLogRead
import app.solstone.core.identity.GraphRevisions
import app.solstone.core.identity.ObtainResult
import app.solstone.core.identity.PairingGeneration
import app.solstone.core.identity.PairingGraphSnapshot
import app.solstone.core.identity.PushKeyAccess
import app.solstone.core.model.IdentityState
import app.solstone.core.model.PairedHome
import app.solstone.core.pl.browser.BrowserHttpResponse
import app.solstone.core.pl.browser.JournalBrowserLifecycleListener
import app.solstone.core.pl.browser.JournalBrowserOrigin
import app.solstone.core.pl.browser.JournalBrowserOriginKeeper
import app.solstone.core.pl.browser.JournalBrowserSession
import app.solstone.core.pl.browser.JournalBrowserUpstream
import app.solstone.core.i18n.phoneText
import app.solstone.core.push.NOTICE_NOTIFICATION_ID
import app.solstone.core.push.NOTICE_REQUEST_CODE
import app.solstone.core.push.NoticePageSample
import app.solstone.core.push.NoticeProbe
import app.solstone.core.push.PushDeliveryState
import app.solstone.core.push.PushEventSerial
import app.solstone.core.push.PushMessageHandler
import app.solstone.core.push.PushRegistrationCoordinator
import app.solstone.core.push.noticeDeviceIsTablet
import app.solstone.core.push.noticeLaunch
import app.solstone.core.push.noticeScope
import app.solstone.core.push.noticeVisibleId
import app.solstone.platform.work.syncStores
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class JournalOpenRuntimeTest {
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

    @Before
    fun setUp() {
        resetObserverRuntime()
        resetPersistence(context)
        syncStores(context).journalConfirmationStore.confirm("client-fp")
        syncStores(context).pairingRefusalStore?.markAuthorized(PairingGeneration("test-instance", "client-fp"))
        loadedUrls.clear()
        PhoneJournalTestHooks.onLoadUrl = { loadedUrls.add(it) }
    }

    @After
    fun tearDown() {
        syncStores(context).setJournalPushOn(false)
        syncStores(context).pairingRefusalStore?.markAuthorized(PairingGeneration("test-instance", "client-fp"))
        resetObserverRuntime()
        loadedUrls.clear()
    }

    @Test
    fun queuedJournalPushDoesNotPostAfterTurnOff() {
        val manager = context.getSystemService(NotificationManager::class.java)
        val notificationId = 410
        val postedTag = noticeLaunch("", null, fallbackId = notificationId).tag
        fun pendingIntent(): PendingIntent? = PendingIntent.getActivity(
            context, NOTICE_REQUEST_CODE, JournalPushPoster.buildLaunchIntent(context, null, fallbackId = notificationId),
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
        )
        fun posted(): Boolean = manager.activeNotifications.any { it.id == notificationId && it.tag == postedTag }
        val directory = context.cacheDir.resolve("push-consent-post-fixture")
        val keys = object : PushKeyAccess {
            override fun readPushKey(generation: PairingGeneration): ByteArray? = null
            override fun obtainPushKey(generation: PairingGeneration): ObtainResult = error("unused")
        }
        val coordinator = PushRegistrationCoordinator(
            directory, null, true, keys, { null }, log = {}, enqueue = {},
        )
        val executor = Executors.newSingleThreadExecutor()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val handler = PushMessageHandler(
            keys, { null }, coordinator.guardNotifier(JournalPushPoster(context)),
            log = {}, drawId = { notificationId },
        )
        val serial = PushEventSerial(coordinator, handler, executor)
        try {
            manager.cancel(postedTag, notificationId)
            pendingIntent()?.cancel()
            coordinator.setOwnerOn(true)
            // Positive control: this permission/channel and real Android adapter can post.
            handler.onMessage(byteArrayOf(), false)
            waitUntil("fixture notification posted") { posted() }
            assertNotNull(pendingIntent())
            manager.cancel(postedTag, notificationId)
            pendingIntent()?.cancel()
            waitUntil("fixture notification removed") { !posted() }

            val blocker = executor.submit { entered.countDown(); assertTrue(release.await(5, TimeUnit.SECONDS)) }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            serial.onMessage(byteArrayOf(), false)
            coordinator.setOwnerOn(false)
            release.countDown()
            blocker.get(5, TimeUnit.SECONDS)
            executor.submit {}.get(5, TimeUnit.SECONDS)
            assertFalse(coordinator.ownerOn)
            // Intent creation is synchronous; OS notification visibility can lag a post.
            assertNull(pendingIntent())
            assertTrue(!posted())

            coordinator.setOwnerOn(true)
            serial.onMessage(byteArrayOf(), false)
            executor.submit {}.get(5, TimeUnit.SECONDS)
            waitUntil("fixture notification after enabling") { posted() }
        } finally {
            release.countDown()
            serial.close()
            executor.awaitTermination(5, TimeUnit.SECONDS)
            coordinator.close()
            manager.cancel(postedTag, notificationId)
            pendingIntent()?.cancel()
            directory.deleteRecursively()
        }
    }

    @Test
    fun posterBuildLaunchIntent_setsFlagsAndValidExtra() {
        val validIntent = JournalPushPoster.buildLaunchIntent(context, "/app/today")
        val expectedFlags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        assertEquals(expectedFlags, validIntent.flags)
        assertEquals("/app/today", validIntent.getStringExtra(JournalPushPoster.EXTRA_JOURNAL_OPEN))

        val nullIntent = JournalPushPoster.buildLaunchIntent(context, null)
        assertEquals(expectedFlags, nullIntent.flags)
        assertNull(nullIntent.getStringExtra(JournalPushPoster.EXTRA_JOURNAL_OPEN))

        val traversalIntent = JournalPushPoster.buildLaunchIntent(context, "/app/../secret")
        assertEquals(expectedFlags, traversalIntent.flags)
        assertNull(traversalIntent.getStringExtra(JournalPushPoster.EXTRA_JOURNAL_OPEN))
        assertTrue(traversalIntent.getBooleanExtra(JournalPushPoster.EXTRA_NOTICE_OPEN_REJECTED, false))
    }

    @Test
    fun posterNotifications_distinctRequestCodesAndExclusions() {
        val poster = JournalPushPoster(context)
        val manager = context.getSystemService(NotificationManager::class.java)
        val health = "/app/health"
        val today = "/app/today"
        fun probe(open: String?): PendingIntent? = PendingIntent.getActivity(
            context,
            NOTICE_REQUEST_CODE,
            JournalPushPoster.buildLaunchIntent(context, open),
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
        )
        fun bare(code: Int): PendingIntent? = PendingIntent.getActivity(
            context,
            code,
            Intent(context, PhoneShellActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
        )
        try {
            poster.post(410, "Title 410", "Body 410", health)
            poster.post(411, "Title 411", "Body 411", today)
            val piHealth = probe(health)
            val piToday = probe(today)
            assertNotNull(piHealth)
            assertNotNull(piToday)
            assertNotEquals(piHealth, piToday)
            assertNull(probe("/app/week"))
            assertNull(bare(201))
            assertNull(bare(202))
            // 203 is the app notification route and may already exist in this shared test process.
            assertNotEquals(piHealth, bare(203))
            assertNotEquals(piToday, bare(203))
            val healthIntent = JournalPushPoster.buildLaunchIntent(context, health)
            val todayIntent = JournalPushPoster.buildLaunchIntent(context, today)
            assertFalse(healthIntent.filterEquals(todayIntent))
            assertNull(healthIntent.data)
            assertNull(todayIntent.data)
            assertEquals(health, healthIntent.getStringExtra(JournalPushPoster.EXTRA_JOURNAL_OPEN))
            assertEquals(today, todayIntent.getStringExtra(JournalPushPoster.EXTRA_JOURNAL_OPEN))
            assertNull(JournalPushPoster.buildLaunchIntent(context, null, fallbackId = 412).getStringExtra(JournalPushPoster.EXTRA_JOURNAL_OPEN))
            assertNull(JournalPushPoster.buildLaunchIntent(context, "/app/../x", fallbackId = 412).getStringExtra(JournalPushPoster.EXTRA_JOURNAL_OPEN))
            assertTrue(
                JournalPushPoster.buildLaunchIntent(context, "/app/../x", fallbackId = 412)
                    .getBooleanExtra(JournalPushPoster.EXTRA_NOTICE_OPEN_REJECTED, false),
            )
            // Two 2.0.109 pathless pushes stay simultaneously active and never collide with rejected-open pushes.
            poster.post(412, "Pathless 1", "Body 1", null)
            poster.post(413, "Pathless 2", "Body 2", null)
            poster.post(412, "Rejected", "Bad open", "/app/../x")
            val tag412 = noticeLaunch("", null, fallbackId = 412).tag
            val tag413 = noticeLaunch("", null, fallbackId = 413).tag
            val tagRej = noticeLaunch("", "/app/../x", fallbackId = 412).tag
            waitUntil("distinct pathless and rejected pushes active") {
                val active = manager.activeNotifications
                active.any { it.id == 412 && it.tag == tag412 } &&
                    active.any { it.id == 413 && it.tag == tag413 } &&
                    active.any { it.id == 412 && it.tag == tagRej }
            }
            val piPathless = PendingIntent.getActivity(
                context, NOTICE_REQUEST_CODE,
                JournalPushPoster.buildLaunchIntent(context, null, fallbackId = 412),
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
            )
            val piRejected = PendingIntent.getActivity(
                context, NOTICE_REQUEST_CODE,
                JournalPushPoster.buildLaunchIntent(context, "/app/../x", fallbackId = 412),
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
            )
            assertNotNull(piPathless)
            assertNotNull(piRejected)
            assertNotEquals(piPathless, piRejected)
            piPathless?.cancel()
            piRejected?.cancel()
        } finally {
            manager.cancel(noticeLaunch("", health).tag, NOTICE_NOTIFICATION_ID)
            manager.cancel(noticeLaunch("", today).tag, NOTICE_NOTIFICATION_ID)
            manager.cancel(noticeLaunch("", null, fallbackId = 412).tag, 412)
            manager.cancel(noticeLaunch("", null, fallbackId = 413).tag, 413)
            manager.cancel(noticeLaunch("", "/app/../x", fallbackId = 412).tag, 412)
            probe(health)?.cancel()
            probe(today)?.cancel()
        }
    }

    @Test
    fun deletedJournalChannelStillPosts() {
        val poster = JournalPushPoster(context)
        val manager = context.getSystemService(NotificationManager::class.java)
        val id = 414
        val tag = noticeLaunch("", null, fallbackId = id).tag
        manager.cancel(tag, id)
        try {
            // Delete first. Android restores a deleted channel's last importance, so this
            // only proves a missing channel is recreated. Opt-out and importance none are
            // decided in noticeChannelAllowsPost, without writing that importance here.
            manager.deleteNotificationChannel(JournalPushPoster.CHANNEL_ID)
            poster.post(id, "missing", "missing", null)
            waitUntil("missing channel still posts") {
                manager.activeNotifications.any { it.id == id && it.tag == tag }
            }
        } finally {
            manager.cancel(tag, id)
        }
    }

    @Test
    fun noticePendingIsAbsentFromABundleSavedOutsideConfigurationChange() {
        val pending = app.solstone.core.push.NoticePending("ab".repeat(16), "scope", "/app/health", false)
        val kept = Bundle()
        writeNoticeUiState(kept, changingConfigurations = true, pending = pending, stateId = "notice-offline", holdForRetry = true)
        assertEquals(pending.nonce, readNoticePending(kept)?.nonce)
        assertEquals("notice-offline", kept.getString(STATE_NOTICE_STATE_ID))
        assertTrue(kept.getBoolean(STATE_NOTICE_HOLD_FOR_RETRY))

        // stateId restores across config change even when pendingNotice is null (e.g. unsupported).
        val unsupportedOnly = Bundle()
        writeNoticeUiState(unsupportedOnly, changingConfigurations = true, pending = null, stateId = "notice-unsupported", holdForRetry = false)
        assertNull(readNoticePending(unsupportedOnly))
        assertEquals("notice-unsupported", unsupportedOnly.getString(STATE_NOTICE_STATE_ID))

        val dropped = Bundle()
        writeNoticeUiState(dropped, changingConfigurations = false, pending = pending, stateId = "notice-offline", holdForRetry = true)
        assertNull(readNoticePending(dropped))
        assertFalse(dropped.containsKey(STATE_NOTICE_NONCE))
        assertFalse(dropped.containsKey(STATE_NOTICE_STATE_ID))
    }

    @Test
    fun launchWithValidPath_opensJournalSheetAndLoadsTarget() {
        val snapshot = committedSnapshot()
        PhoneJournalTestHooks.pairingSnapshotOverride = snapshot
        PhoneJournalTestHooks.sessionOverride = { FakeJournalSheetSession("http://127.0.0.1:8080/") }

        val launchIntent = scopedOpenIntent(snapshot, "/app/health")

        ActivityScenario.launch<PhoneShellActivity>(launchIntent).use { scenario ->
            assertEquals(Lifecycle.State.RESUMED, scenario.state)
            composeRule.waitUntil(10_000) { loadedUrls.isNotEmpty() }
            assertEquals(listOf("http://127.0.0.1:8080/app/health"), loadedUrls)

            val log = PhoneDiagLog.installedSink()?.readResult()
            val logContent = when (log) {
                is DiagnosticLogRead.Complete -> log.content
                is DiagnosticLogRead.Partial -> log.content
                else -> ""
            }
            assertTrue("Diag log must record kind=journal_open", logContent.contains("kind=journal_open"))
            assertFalse("fixture path leaked in diag log", logContent.contains("/app/health"))
        }
    }

    @Test
    fun recreatingTheActivity_keepsTheJournalOpen() {
        val snapshot = committedSnapshot()
        PhoneJournalTestHooks.pairingSnapshotOverride = snapshot
        PhoneJournalTestHooks.sessionOverride = { FakeJournalSheetSession("http://127.0.0.1:8080/") }

        val launchIntent = scopedOpenIntent(snapshot, "/app/health")

        ActivityScenario.launch<PhoneShellActivity>(launchIntent).use { scenario ->
            composeRule.waitUntil(10_000) { loadedUrls.size == 1 }
            scenario.recreate()
            composeRule.waitUntil(10_000) { loadedUrls.size == 2 }
        }
    }

    /**
     * Turning the phone, unfolding it or resizing its window keeps the screen that holds the
     * journal. Rebuilding it would reload the page and, with dashboard lock on, ask for device
     * unlock again. The twin above shows what a real rebuild does: a second load.
     */
    @Test
    fun turningOrResizingTheScreen_keepsTheSameJournalOpen() {
        val snapshot = committedSnapshot()
        PhoneJournalTestHooks.pairingSnapshotOverride = snapshot
        PhoneJournalTestHooks.sessionOverride = { FakeJournalSheetSession("http://127.0.0.1:8080/") }

        val launchIntent = scopedOpenIntent(snapshot, "/app/health")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val application = context.applicationContext as Application
        val created = CopyOnWriteArrayList<PhoneShellActivity>()
        val callbacks = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, state: Bundle?) {
                if (activity is PhoneShellActivity) created.add(activity)
            }
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        }
        // Read from whichever screen exists now, so a rebuild fails on the count, not a timeout.
        fun configuration(): android.content.res.Configuration {
            lateinit var current: android.content.res.Configuration
            instrumentation.runOnMainSync {
                current = android.content.res.Configuration(created.last().resources.configuration)
            }
            return current
        }
        fun rotation(): Int = context.getSystemService(android.hardware.display.DisplayManager::class.java)
            .getDisplay(android.view.Display.DEFAULT_DISPLAY).rotation
        fun orient(requested: Int) {
            instrumentation.runOnMainSync { created.last().requestedOrientation = requested }
        }
        fun assertKept(shell: PhoneShellActivity, after: String) {
            instrumentation.waitForIdleSync()
            composeRule.waitForIdle()
            assertEquals("the screen was rebuilt after $after", listOf(shell), created.toList())
            assertFalse("the screen was destroyed after $after", shell.isDestroyed)
            assertEquals("the journal reloaded after $after", 1, loadedUrls.size)
            assertEquals(1, composeRule.onAllNodesWithTag("journalSheetClose").fetchSemanticsNodes().size)
        }

        application.registerActivityLifecycleCallbacks(callbacks)
        var failure: Throwable? = null
        try {
            ActivityScenario.launch<PhoneShellActivity>(launchIntent).use {
                composeRule.waitUntil(10_000) { loadedUrls.size == 1 }
                val shell = created.single()
                val portraitRotation = rotation()
                val portraitWidth = configuration().screenWidthDp
                try {
                    orient(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE)
                    waitUntil("landscape", 15_000) {
                        configuration().orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
                    }
                    assertNotEquals("the display did not turn", portraitRotation, rotation())
                    assertKept(shell, "turning to landscape")

                    orient(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT)
                    waitUntil("portrait", 15_000) {
                        configuration().orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT
                    }
                    assertKept(shell, "turning back")

                    // An unfold: a wider, squarer screen at the same density.
                    shellCommand("wm size 1600x1800")
                    waitUntil("the unfolded size", 15_000) { configuration().screenWidthDp > portraitWidth }
                    assertKept(shell, "unfolding")
                } catch (thrown: Throwable) {
                    failure = thrown
                    throw thrown
                } finally {
                    try {
                        shellCommand("wm size reset")
                        orient(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT)
                        waitUntil("the screen restored", 15_000) {
                            configuration().screenWidthDp == portraitWidth &&
                                configuration().orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT
                        }
                        orient(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED)
                    } catch (cleanup: Throwable) {
                        failure?.addSuppressed(cleanup) ?: throw cleanup
                    }
                }
            }
        } finally {
            application.unregisterActivityLifecycleCallbacks(callbacks)
        }
    }

    private fun shellCommand(command: String) {
        android.os.ParcelFileDescriptor.AutoCloseInputStream(
            InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command),
        ).use { it.readBytes() }
    }

    @Test
    fun journalWebViewContext_followsTheSystemAppearance() {
        fun isLight(nightMode: Int): Boolean {
            val configuration = android.content.res.Configuration(context.resources.configuration)
            configuration.uiMode = nightMode or
                (configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK.inv())
            val typed = android.util.TypedValue()
            journalWebViewContext(context.createConfigurationContext(configuration))
                .theme.resolveAttribute(android.R.attr.isLightTheme, typed, true)
            return typed.data != 0
        }
        assertTrue(isLight(android.content.res.Configuration.UI_MODE_NIGHT_NO))
        assertFalse(isLight(android.content.res.Configuration.UI_MODE_NIGHT_YES))
    }

    @Test
    fun launchWithInvalidPath_doesNotOpenSheetOrLoadTarget() {
        val snapshot = committedSnapshot()
        PhoneJournalTestHooks.pairingSnapshotOverride = snapshot
        PhoneJournalTestHooks.sessionOverride = { FakeJournalSheetSession("http://127.0.0.1:8080/") }

        val launchIntent = scopedOpenIntent(snapshot, "/app/../x")

        ActivityScenario.launch<PhoneShellActivity>(launchIntent).use { scenario ->
            assertEquals(Lifecycle.State.RESUMED, scenario.state)
            composeRule.waitForIdle()
            Thread.sleep(500)
            assertTrue("Invalid open path must not trigger web load", loadedUrls.isEmpty())
            composeRule.onNodeWithTag("journalSheetClose").assertDoesNotExist()
        }
    }

    @Test
    fun exportedExtraJournalOpenRejectsMissingOrMismatchedScope() {
        PhoneJournalTestHooks.pairingSnapshotOverride = committedSnapshot()
        PhoneJournalTestHooks.sessionOverride = { FakeJournalSheetSession("http://127.0.0.1:8080/") }

        for (scope in listOf(null, "wrong-instance\nwrong-fp")) {
            val intent = Intent(context, PhoneShellActivity::class.java).apply {
                putExtra(JournalPushPoster.EXTRA_JOURNAL_OPEN, "/app/health")
                if (scope != null) putExtra(JournalPushPoster.EXTRA_NOTICE_SCOPE, scope)
            }
            ActivityScenario.launch<PhoneShellActivity>(intent).use { scenario ->
                assertEquals(Lifecycle.State.RESUMED, scenario.state)
                composeRule.waitForIdle()
                Thread.sleep(300)
                assertTrue("Scope-less or wrong-scope EXTRA_JOURNAL_OPEN must be rejected", loadedUrls.isEmpty())
                composeRule.onNodeWithTag("journalSheetClose").assertDoesNotExist()
            }
        }
    }

    @Test
    fun pushWhileResumed_reusesShellAndReloadsEachDelivery() {
        val snapshot = committedSnapshot()
        val scope = noticeScope(snapshot.home.instanceId, snapshot.home.clientCertFingerprint)
        PhoneJournalTestHooks.pairingSnapshotOverride = snapshot
        PhoneJournalTestHooks.sessionOverride = { FakeJournalSheetSession("http://127.0.0.1:8080/") }
        PhoneJournalTestHooks.noticeProbeOverride = { NoticeProbe.PageReady }

        val launchIntent = scopedOpenIntent(snapshot, "/app/health")

        val scenario = ActivityScenario.launch<PhoneShellActivity>(launchIntent)
        var originalActivity: PhoneShellActivity? = null
        scenario.onActivity { originalActivity = it }

        try {
            assertEquals(Lifecycle.State.RESUMED, scenario.state)
            composeRule.waitUntil(10_000) {
                loadedUrls.contains("http://127.0.0.1:8080/app/health")
            }

            JournalPushPoster(context) { scope }.post(420, "Title 420", "Body 420", "/app/today")

            val pendingIntent = PendingIntent.getActivity(
                context,
                NOTICE_REQUEST_CODE,
                JournalPushPoster.buildLaunchIntent(context, "/app/today", scope),
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
            )
            assertNotNull(pendingIntent)

            pendingIntent.send()

            composeRule.waitUntil(10_000) {
                loadedUrls.count { it == "http://127.0.0.1:8080/app/today" } == 1
            }
            scenario.onActivity { assertTrue("Warm push must reuse the shell", originalActivity === it) }
            pendingIntent.send()
            composeRule.waitUntil(10_000) {
                loadedUrls.count { it == "http://127.0.0.1:8080/app/today" } == 2
            }
        } finally {
            runCatching { scenario.close() }
        }
    }

    @Test
    fun recreateActivity_doesNotReopenOrReload() {
        val snapshot = committedSnapshot()
        PhoneJournalTestHooks.pairingSnapshotOverride = snapshot
        PhoneJournalTestHooks.sessionOverride = { FakeJournalSheetSession("http://127.0.0.1:8080/") }

        val launchIntent = scopedOpenIntent(snapshot, "/app/health")

        ActivityScenario.launch<PhoneShellActivity>(launchIntent).use { scenario ->
            assertEquals(Lifecycle.State.RESUMED, scenario.state)
            composeRule.waitUntil(10_000) { loadedUrls.isNotEmpty() }
            assertEquals(1, loadedUrls.size)

            composeRule.onNodeWithTag("journalSheetClose").performClick()
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodesWithTag("journalSheetClose").fetchSemanticsNodes().isEmpty()
            }
            composeRule.waitForIdle()
            loadedUrls.clear()
            scenario.recreate()
            assertEquals(Lifecycle.State.RESUMED, scenario.state)
            composeRule.waitForIdle()
            Thread.sleep(500)
            assertTrue("Recreating activity must not re-open journal path", loadedUrls.isEmpty())
        }
    }

    @Test
    fun journalOpen_diagAndLogcatPrivacy() {
        val fixturePath = "/app/privacycheckdistincttarget"
        Runtime.getRuntime().exec(arrayOf("logcat", "-c")).waitFor()

        val snapshot = committedSnapshot()
        PhoneJournalTestHooks.pairingSnapshotOverride = snapshot
        PhoneJournalTestHooks.sessionOverride = { FakeJournalSheetSession("http://127.0.0.1:8080/") }

        val launchIntent = scopedOpenIntent(snapshot, fixturePath)

        ActivityScenario.launch<PhoneShellActivity>(launchIntent).use { scenario ->
            assertEquals(Lifecycle.State.RESUMED, scenario.state)
            composeRule.waitUntil(10_000) {
                val log = PhoneDiagLog.installedSink()?.readResult()
                val content = when (log) {
                    is DiagnosticLogRead.Complete -> log.content
                    is DiagnosticLogRead.Partial -> log.content
                    else -> ""
                }
                content.contains("kind=journal_open")
            }

            val log = PhoneDiagLog.installedSink()?.readResult()
            val logContent = when (log) {
                is DiagnosticLogRead.Complete -> log.content
                is DiagnosticLogRead.Partial -> log.content
                else -> ""
            }
            assertTrue("Diag log must record kind=journal_open", logContent.contains("kind=journal_open"))
            assertFalse("fixture path leaked in diag log", logContent.contains(fixturePath))

            val logcatContent = Runtime.getRuntime().exec(arrayOf("logcat", "-d")).inputStream.bufferedReader().use { it.readText() }
            assertFalse("fixture path leaked in logcat", logcatContent.contains(fixturePath))
        }
    }

    @Test
    fun journalLinksOpenColdAndWarmWithNotificationsOffAndRepeatExactly() {
        PhoneJournalTestHooks.pairingSnapshotOverride = committedSnapshot()
        PhoneJournalTestHooks.sessionOverride = { FakeJournalSheetSession("http://127.0.0.1:8080/") }
        syncStores(context).setJournalPushOn(false)
        val first = "journal_link_cold_0123456789~123456"
        val second = "journal_link_warm_9876543210"
        val launch = journalLinkIntent(first)
        JournalLinkActivity(launch).use { scenario ->
            composeRule.waitUntil(10_000) { loadedUrls.size == 1 }
            assertEquals("http://127.0.0.1:8080/app/open/$first", loadedUrls.last())
            scenario.onActivity { activity ->
                assertFalse(activity.isFinishing)
                assertNull(activity.intent.data)
                activity.startActivity(journalLinkIntent(second))
            }
            composeRule.waitUntil(10_000) { loadedUrls.size == 2 }
            assertEquals("http://127.0.0.1:8080/app/open/$second", loadedUrls.last())
            scenario.onActivity { it.startActivity(journalLinkIntent(second)) }
            composeRule.waitUntil(10_000) { loadedUrls.size == 3 }
            assertEquals("http://127.0.0.1:8080/app/open/$second", loadedUrls.last())
            val log = PhoneDiagLog.installedSink()?.readAll().orEmpty()
            assertTrue(log.contains("kind=journal_link outcome=accepted"))
            assertFalse(log.contains(first))
            assertFalse(log.contains(second))
        }
    }

    @Test
    fun malformedLinkShowsNoticeWithoutOpeningTheJournalOrPairing() {
        PhoneJournalTestHooks.pairingSnapshotOverride = committedSnapshot()
        PhoneJournalTestHooks.sessionOverride = { error("invalid link started a journal session") }
        JournalLinkActivity(journalLinkIntent("invalid=token")).use { scenario ->
            composeRule.onNode(isDialog()).assertExists()
            composeRule.onNodeWithText("connect").assertDoesNotExist()
            assertTrue(loadedUrls.isEmpty())
            scenario.onActivity { assertFalse(it.isFinishing) }
        }
    }

    @Test
    fun retryAfterFailedLoadAndRecreationKeepsOriginalLink() {
        PhoneJournalTestHooks.pairingSnapshotOverride = committedSnapshot()
        var fail = true
        PhoneJournalTestHooks.sessionOverride = {
            if (fail) object : JournalSheetSession {
                override fun addLifecycleListener(listener: JournalBrowserLifecycleListener) {}
                override fun removeLifecycleListener(listener: JournalBrowserLifecycleListener) {}
                override fun start(): JournalBrowserOrigin = error("fixture unreachable")
                override fun stop() {}
            } else FakeJournalSheetSession("http://127.0.0.1:8080/")
        }
        val token = "journal_link_retry_0123456789~012345"
        JournalLinkActivity(journalLinkIntent(token)).use { scenario ->
            composeRule.onNodeWithText("try again").assertExists()
            scenario.recreate()
            composeRule.onNodeWithText("try again").assertExists()
            fail = false
            composeRule.onNodeWithText("try again").performClick()
            composeRule.waitUntil(10_000) { loadedUrls.isNotEmpty() }
            assertEquals(listOf("http://127.0.0.1:8080/app/open/$token"), loadedUrls)
        }
    }

    @Test
    fun latestLinkWaitsForMarkConfirmationAndSurvivesRecreation() {
        seedUnconfirmedLinkPairing()
        PhoneJournalTestHooks.sessionOverride = { FakeJournalSheetSession("http://127.0.0.1:8080/") }
        val latest = "journal_link_latest_0123456789~112233"
        val pairingLaunch = Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://go.solstone.app/p#fixture"))
            .setClass(context, PhoneShellActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        JournalLinkActivity(pairingLaunch).use { scenario ->
            composeRule.waitForIdle()
            assertTrue(loadedUrls.isEmpty())
            scenario.onActivity { it.startActivity(journalLinkIntent("journal_link_earlier")) }
            composeRule.waitForIdle()
            scenario.onActivity { it.startActivity(journalLinkIntent(latest)) }
            composeRule.waitForIdle()
            scenario.recreate()
            composeRule.waitForIdle()
            assertTrue(loadedUrls.isEmpty())
            composeRule.onNodeWithText("yes, this is my journal").performScrollTo().performClick()
            composeRule.waitUntil(10_000) { loadedUrls.isNotEmpty() }
            assertEquals(listOf("http://127.0.0.1:8080/app/open/$latest"), loadedUrls)
        }
    }

    @Test
    fun unpairedLinkWaitsForSetupAndConfirmationWithoutLosingTheLatestTarget() {
        assertTrue(syncStores(context).publisher.forget() is app.solstone.core.identity.GraphMutationResult.Cleared)
        assertTrue(syncStores(context).publisher.currentSnapshot() is PairingGraphSnapshot.Absent)
        PhoneJournalTestHooks.sessionOverride = { FakeJournalSheetSession("http://127.0.0.1:8080/") }
        val latest = "journal_link_setup_latest_0123456789"
        JournalLinkActivity(journalLinkIntent("journal_link_before_setup")).use { scenario ->
            composeRule.waitForIdle()
            assertTrue(loadedUrls.isEmpty())
            scenario.onActivity { it.startActivity(journalLinkIntent(latest)) }
            composeRule.waitForIdle()
            scenario.recreate()
            composeRule.waitForIdle()
            assertTrue(loadedUrls.isEmpty())
            // A valid external request opens setup. Leave the setup pane as a returning
            // owner would, then exercise the mark pill with the latest request still pending.
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodesWithTag("journalSetupNewDoor").fetchSemanticsNodes().isNotEmpty()
            }
            scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
            composeRule.waitForIdle()
            seedUnconfirmedLinkPairing()
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodesWithTag("journalMarkPill").fetchSemanticsNodes().isNotEmpty()
            }
            assertTrue(loadedUrls.isEmpty())
            composeRule.onNodeWithTag("journalMarkPill").performClick()
            composeRule.onNodeWithText("yes, this is my journal").performScrollTo().performClick()
            composeRule.waitUntil(10_000) { loadedUrls.isNotEmpty() }
            assertEquals(listOf("http://127.0.0.1:8080/app/open/$latest"), loadedUrls)
        }
    }

    private fun seedUnconfirmedLinkPairing() {
        val container = obtainObserverContainer()
        assertTrue(waitForRecovery(container))
        val stores = syncStores(context)
        stores.publisher.forget()
        stores.journalConfirmationStore.confirm("not-this-journal")
        val credential = app.solstone.core.identity.ClientCredential(
            privateKeyPem = "-----BEGIN PRIVATE KEY-----\nkey\n-----END PRIVATE KEY-----\n",
            clientCertPem = "-----BEGIN CERTIFICATE-----\ncert\n-----END CERTIFICATE-----\n",
            caChainPem = listOf("-----BEGIN CERTIFICATE-----\nca\n-----END CERTIFICATE-----\n"),
        )
        assertTrue(stores.publisher.installOrReplace(committedSnapshot().home, credential, null, false)
            is app.solstone.core.identity.GraphMutationResult.Applied)
        val pairing = (stores.publisher.currentSnapshot() as PairingGraphSnapshot.Committed).pairing
        val mark = app.solstone.core.identity.JournalMark(
            app.solstone.core.identity.JournalMarkIcon("piano", "<path d=\"M18.5 3H5.5\"/>", "blue", "#3b82f6", 45),
            app.solstone.core.identity.JournalMarkIcon("key", "<circle cx=\"7.5\" cy=\"15.5\" r=\"5.5\"/>", "purple", "#a855f7", 0),
            listOf("liquefy", "smock"),
        )
        stores.journalMarkStore.save(app.solstone.core.identity.JournalMarkRecord(pairing.instanceId, mark, pairing, derived = true))
        stores.journalIdentityCoordinator.onPairingChanged()
        stores.journalConfirmationStore.confirm("not-this-journal")
        PhoneShellActivity.promptedConfirmationThisProcess = false
    }

    // ActivityScenario matches lifecycle events by the original data URI. Link intake
    // consumes that URI, so observe the activity itself and own its teardown instead.
    // The age-signal check recreates the first activity in a process before a notice
    // intent is read. Notice launches tolerate that one relaunch. Link launches still
    // require exactly one created activity, so a task replacement stays visible.
    private inner class JournalLinkActivity(
        launch: Intent,
        private val allowRelaunch: Boolean = false,
    ) : AutoCloseable {
        private val instrumentation = InstrumentationRegistry.getInstrumentation()
        private val application = context.applicationContext as Application
        private val activities = CopyOnWriteArrayList<PhoneShellActivity>()
        @Volatile private var current: PhoneShellActivity? = null
        @Volatile private var resumed = false
        private var expectedActivityCount = 1
        private val callbacks = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, state: Bundle?) {
                if (activity is PhoneShellActivity) {
                    activities.add(activity)
                    current = activity
                }
            }
            override fun onActivityResumed(activity: Activity) {
                if (activity === current) resumed = true
            }
            override fun onActivityPaused(activity: Activity) {
                if (activity === current) resumed = false
            }
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        }
        init {
            application.registerActivityLifecycleCallbacks(callbacks)
            try {
                context.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
                composeRule.waitUntil(15_000) { resumed && current != null }
            } catch (failure: Throwable) {
                try { close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
                throw failure
            }
        }
        fun onActivity(block: (PhoneShellActivity) -> Unit) {
            if (allowRelaunch) {
                val shell = awaitOneLive()
                instrumentation.runOnMainSync { block(shell) }
                return
            }
            instrumentation.runOnMainSync {
                assertEquals("unexpected task replacement", expectedActivityCount, activities.size)
                block(checkNotNull(current))
            }
        }
        fun recreate() {
            if (allowRelaunch) {
                var before: PhoneShellActivity? = null
                onActivity {
                    before = it
                    it.recreate()
                }
                awaitOneLive(differentFrom = checkNotNull(before))
                return
            }
            val before = current
            onActivity { expectedActivityCount++; it.recreate() }
            composeRule.waitUntil(15_000) { current !== before && resumed }
            assertEquals("unexpected activity after recreation", expectedActivityCount, activities.size)
        }
        private fun awaitOneLive(differentFrom: PhoneShellActivity? = null): PhoneShellActivity {
            val deadline = SystemClock.uptimeMillis() + 15_000
            while (true) {
                var found: PhoneShellActivity? = null
                instrumentation.runOnMainSync {
                    val candidate = activities.filterNot { it.isDestroyed }.singleOrNull()
                    if (
                        candidate != null &&
                        (differentFrom == null || candidate !== differentFrom) &&
                        resumed &&
                        current === candidate
                    ) {
                        found = candidate
                    }
                }
                val match = found
                if (match != null) return match
                if (SystemClock.uptimeMillis() > deadline) {
                    throw AssertionError("expected one resumed shell")
                }
                SystemClock.sleep(50)
            }
        }
        override fun close() {
            try {
                instrumentation.runOnMainSync { activities.filterNot { it.isDestroyed }.forEach { it.finish() } }
                composeRule.waitUntil(15_000) { activities.all { it.isDestroyed } }
                if (!allowRelaunch) {
                    assertEquals("unexpected task replacement", expectedActivityCount, activities.size)
                }
            } finally {
                application.unregisterActivityLifecycleCallbacks(callbacks)
            }
        }
    }

    @Test
    fun inPlaceNavigationReusesSingleWebViewAcrossImportRoutes() {
        PhoneJournalTestHooks.pairingSnapshotOverride = committedSnapshot()
        val sessions = CopyOnWriteArrayList<app.solstone.core.pl.browser.JournalBrowserSession>()
        val upstream = object : app.solstone.core.pl.browser.JournalBrowserUpstream {
            override val isPoisoned: Boolean get() = false
            override fun close() {}
            override fun request(
                method: String,
                path: String,
                headers: Map<String, String>,
                body: ByteArray?,
            ): app.solstone.core.pl.browser.BrowserHttpResponse = app.solstone.core.pl.browser.BrowserHttpResponse(
                status = 200,
                headers = listOf("Content-Type" to "text/html; charset=utf-8"),
                body = "<!DOCTYPE html><html><body><p>$path</p></body></html>".encodeToByteArray(),
            )
        }
        PhoneJournalTestHooks.sessionOverride = {
            val session = app.solstone.core.pl.browser.JournalBrowserSession(
                pairing = { PairingGeneration("test-instance", "client-fp") },
                accessStillCurrent = { true },
                upstreamFactory = { upstream },
                diag = {},
            )
            sessions.add(session)
            LiveJournalSheetSession(session)
        }
        val createdViews = CopyOnWriteArrayList<android.webkit.WebView>()
        val visited = CopyOnWriteArrayList<Pair<String, Boolean>>()
        PhoneJournalTestHooks.onWebViewCreated = { createdViews.add(it) }
        PhoneJournalTestHooks.onVisitedHistory = { url, canGoBack -> visited.add(url to canGoBack) }

        val launchIntent = scopedOpenIntent(committedSnapshot(), "/app/import/")

        ActivityScenario.launch<PhoneShellActivity>(launchIntent).use { scenario ->
            composeRule.waitUntil(10_000) { visited.any { it.first.endsWith("/app/import/") } }
            assertEquals(1, createdViews.size)
            assertEquals(1, sessions.size)

            scenario.onActivity { activity ->
                assertTrue(activity.openJournalAt("/app/import/20261122_120000"))
            }
            composeRule.waitUntil(10_000) { visited.any { it.first.endsWith("/app/import/20261122_120000") } }
            assertEquals("In-place navigation must reuse the existing WebView without recreating the sheet", 1, createdViews.size)
            assertEquals("In-place navigation must reuse the existing JournalBrowserSession", 1, sessions.size)
            assertTrue(
                "In-place navigation preserves WebView back stack",
                visited.last { it.first.endsWith("/app/import/20261122_120000") }.second,
            )
        }
    }

    @Test
    fun openJournalAtRefusesUnpairedUnconfirmedAndRefusedWithoutStickingJournalOpen() {
        val session = FakeJournalSheetSession("http://127.0.0.1:8080/")
        PhoneJournalTestHooks.sessionOverride = { session }

        // 1. Unpaired: refused, journalOpen stays false.
        PhoneJournalTestHooks.pairingSnapshotOverride = app.solstone.core.identity.PairingGraphSnapshot.Absent(1L)
        ActivityScenario.launch(PhoneShellActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                assertFalse(activity.openJournalAt("/app/import/20261122_120000"))
                assertFalse(activity.isJournalOpenForTest())
            }
            composeRule.waitForIdle()
            assertTrue(loadedUrls.isEmpty())

            // 2. Paired but mark unconfirmed: refused, journalOpen stays false.
            syncStores(context).journalConfirmationStore.holdToAskAgain("client-fp")
            PhoneJournalTestHooks.pairingSnapshotOverride = committedSnapshot()
            scenario.onActivity { activity ->
                assertFalse(activity.openJournalAt("/app/import/20261122_120000"))
                assertFalse(activity.isJournalOpenForTest())
            }
            composeRule.waitForIdle()
            assertTrue(loadedUrls.isEmpty())

            // 3. Confirmed, then pairing refused: refused, journalOpen stays false.
            syncStores(context).journalConfirmationStore.confirm("client-fp")
            try {
                syncStores(context).pairingRefusalStore?.markRefused(PairingGeneration("test-instance", "client-fp"))
                scenario.onActivity { activity ->
                    assertFalse(activity.openJournalAt("/app/import/20261122_120000"))
                    assertFalse(activity.isJournalOpenForTest())
                }
                composeRule.waitForIdle()
                assertTrue(loadedUrls.isEmpty())
            } finally {
                syncStores(context).pairingRefusalStore?.markAuthorized(PairingGeneration("test-instance", "client-fp"))
            }
        }
    }

    @Test
    fun openJournalAtPreservesHashFragmentsAcrossColdWarmAndNonEnglishLocale() {
        PhoneJournalTestHooks.pairingSnapshotOverride = committedSnapshot()
        PhoneJournalTestHooks.sessionOverride = { FakeJournalSheetSession("http://127.0.0.1:8080/") }
        val originalLocale = app.solstone.core.i18n.PhoneText.locale
        try {
            ActivityScenario.launch(PhoneShellActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    assertTrue(activity.openJournalAt("/app/sources/#add"))
                }
                composeRule.waitUntil(10_000) {
                    loadedUrls.contains("http://127.0.0.1:8080/app/sources/#add")
                }

                scenario.onActivity { activity ->
                    assertTrue(activity.openJournalAt("/app/import/#guide/day_one"))
                }
                composeRule.waitUntil(10_000) {
                    loadedUrls.contains("http://127.0.0.1:8080/app/import/#guide/day_one")
                }

                // Non-English locale adds X-Solstone-Locale header on loadUrl(url, headers).
                app.solstone.core.i18n.PhoneText.locale = { java.util.Locale.GERMAN }
                scenario.onActivity { activity ->
                    assertTrue(activity.openJournalAt("/app/import/#guide/old_blogs"))
                }
                composeRule.waitUntil(10_000) {
                    loadedUrls.contains("http://127.0.0.1:8080/app/import/#guide/old_blogs")
                }
            }
        } finally {
            app.solstone.core.i18n.PhoneText.locale = originalLocale
        }
    }

    @Test
    fun noticeTapOpensTheProbedPageOnce() {
        NoticePageServer().use { server ->
            val snapshot = committedSnapshot()
            PhoneJournalTestHooks.pairingSnapshotOverride = snapshot
            PhoneJournalTestHooks.sessionOverride = { FakeJournalSheetSession(server.origin) }
            PhoneJournalTestHooks.noticeProbeOverride = { NoticeProbe.PageReady }
            val intent = noticeIntent(snapshot, "/app/health")
            // The shell clears the notice action in onCreate. ActivityScenario then
            // ignores the lifecycle, so this launch watches the activity directly.
            JournalLinkActivity(intent, allowRelaunch = true).use { activity ->
                composeRule.waitUntil(15_000) { loadedUrls.any { it.endsWith("/app/health") } }
                composeRule.waitUntil(15_000) {
                    noticePageTitle() == "notice:/app/health" && noticeNonce(activity) == null
                }
                activity.recreate()
                composeRule.waitUntil(15_000) { loadedUrls.count { it.endsWith("/app/health") } >= 2 }
                activity.onActivity { assertNull(it.noticeNonceForTest()) }
                assertTrue(loadedUrls.all { it.endsWith("/app/health") })
            }
        }
    }

    @Test
    fun laterNoticeTapWinsAndHistoryDoesNotReplaceIt() {
        NoticePageServer().use { server ->
            val snapshot = committedSnapshot()
            PhoneJournalTestHooks.pairingSnapshotOverride = snapshot
            PhoneJournalTestHooks.sessionOverride = { FakeJournalSheetSession(server.origin) }
            PhoneJournalTestHooks.noticeProbeOverride = { NoticeProbe.PageReady }
            val first = "/app/notifications/" + "aa".repeat(16)
            val second = "/app/notifications/" + "bb".repeat(16)
            JournalLinkActivity(noticeIntent(snapshot, first), allowRelaunch = true).use { activity ->
                composeRule.waitUntil(15_000) { loadedUrls.any { it.endsWith(first) } }
                composeRule.waitUntil(15_000) { noticePageTitle() == "notice:$first" }
                activity.onActivity { shell ->
                    assertFalse(shell.noticeNonceForTest().isNullOrBlank())
                    shell.deliverIntentForTest(noticeIntent(snapshot, second))
                }
                composeRule.waitUntil(15_000) { loadedUrls.any { it.endsWith(second) } }
                composeRule.waitUntil(15_000) { noticePageTitle() == "notice:$second" }
                val nonce = noticeNonce(activity)
                assertFalse(nonce.isNullOrBlank())
                val history = noticeIntent(snapshot, "/app/week").apply {
                    addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)
                }
                activity.onActivity { it.deliverIntentForTest(history) }
                composeRule.waitForIdle()
                activity.onActivity { assertEquals(nonce, it.noticeNonceForTest()) }
                activity.recreate()
                composeRule.waitUntil(15_000) { noticePageTitle() == "notice:$second" }
                activity.onActivity { assertEquals(nonce, it.noticeNonceForTest()) }
                assertFalse(loadedUrls.any { it.endsWith("/app/week") })
            }
        }
    }

    @Test
    fun apiWithoutPageShowsUnsupportedAndDoesNotOpenTheNewPaths() {
        val snapshot = committedSnapshot()
        PhoneJournalTestHooks.pairingSnapshotOverride = snapshot
        PhoneJournalTestHooks.sessionOverride = { FakeJournalSheetSession("http://127.0.0.1:8080/") }
        val item = "/app/notifications/" + "ab".repeat(16)
        PhoneJournalTestHooks.noticeProbeOverride = { NoticeProbe.ApiWithoutPage }
        JournalLinkActivity(noticeIntent(snapshot, item), allowRelaunch = true).use {
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodesWithTag("notice-unsupported").fetchSemanticsNodes().isNotEmpty()
            }
            assertTrue(loadedUrls.none { it.contains("/app/notifications") })
        }
    }

    @Test
    fun offlineKeepsTheTapUntilALaterProbeIsReady() {
        val snapshot = committedSnapshot()
        PhoneJournalTestHooks.pairingSnapshotOverride = snapshot
        PhoneJournalTestHooks.sessionOverride = { FakeJournalSheetSession("http://127.0.0.1:8080/") }
        var ready = false
        PhoneJournalTestHooks.noticeProbeOverride = { if (ready) NoticeProbe.PageReady else NoticeProbe.Offline }
        JournalLinkActivity(noticeIntent(snapshot, "/app/health"), allowRelaunch = true).use { activity ->
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodesWithTag("notice-offline").fetchSemanticsNodes().isNotEmpty()
            }
            assertTrue(loadedUrls.isEmpty())
            activity.recreate()
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodesWithTag("notice-offline").fetchSemanticsNodes().isNotEmpty()
            }
            assertTrue(loadedUrls.isEmpty())
            ready = true
            composeRule.onNodeWithTag("notificationsNoticeRetry").performScrollTo().performClick()
            composeRule.waitUntil(10_000) { loadedUrls.any { it.endsWith("/app/health") } }
            assertEquals(1, loadedUrls.count { it.endsWith("/app/health") })
        }
    }

    @Test
    fun unconfirmedMarkKeepsTheTapUntilTheMarkIsConfirmed() {
        val snapshot = committedSnapshot(fingerprint = "notice-fp")
        PhoneJournalTestHooks.pairingSnapshotOverride = snapshot
        PhoneJournalTestHooks.sessionOverride = { FakeJournalSheetSession("http://127.0.0.1:8080/") }
        PhoneJournalTestHooks.noticeProbeOverride = { NoticeProbe.PageReady }
        JournalLinkActivity(noticeIntent(snapshot, "/app/health"), allowRelaunch = true).use { activity ->
            composeRule.waitUntil(10_000) {
                !noticeNonce(activity).isNullOrBlank()
            }
            assertTrue(loadedUrls.isEmpty())
            val nonce = noticeNonce(activity).orEmpty()
            activity.recreate()
            activity.onActivity { assertEquals(nonce, it.noticeNonceForTest()) }
            assertTrue(loadedUrls.isEmpty())
            syncStores(context).journalConfirmationStore.confirm("notice-fp")
            activity.onActivity { it.dismissPairingForTest() }
            composeRule.waitUntil(10_000) { loadedUrls.any { it.endsWith("/app/health") } }
            assertEquals(1, loadedUrls.count { it.endsWith("/app/health") })
        }
    }

    @Test
    fun slowTapConsumesAfterFiveSecondsAndBackDoesNotRetryOrReplay() {
        val idA = "aa".repeat(16)
        val itemPath = "/app/notifications/$idA"
        NoticePageServer { path ->
            if (path == itemPath) {
                """
                <!doctype html><html><head><title>notice:$path</title></head><body>
                <script>
                var armed = false;
                function arm() {
                  var h = window.__solstoneNoticeHost;
                  if (armed || !h || !h.visible || !h.intent) return;
                  armed = true;
                  var intent = h.intent;
                  setTimeout(function() {
                    window.__solstoneNoticeSelection = {v: 1, intent: intent, id: '$idA'};
                  }, 5500);
                }
                window.addEventListener('solstone:notice-host', arm);
                arm();
                </script>
                </body></html>
                """.trimIndent()
            } else {
                "<!doctype html><html><head><title>notice:$path</title></head><body>list</body></html>"
            }
        }.use { server ->
            val snapshot = committedSnapshot()
            PhoneJournalTestHooks.pairingSnapshotOverride = snapshot
            PhoneJournalTestHooks.sessionOverride = { FakeJournalSheetSession(server.origin) }
            PhoneJournalTestHooks.noticeProbeOverride = { NoticeProbe.PageReady }
            JournalLinkActivity(noticeIntent(snapshot, itemPath), allowRelaunch = true).use { activity ->
                composeRule.waitUntil(15_000) { noticePageTitle() == "notice:$itemPath" }
                activity.onActivity { it.dashboardLock.pageCover(false) }
                val started = SystemClock.uptimeMillis()
                composeRule.waitUntil(15_000) { noticeNonce(activity) == null }
                val elapsed = SystemClock.uptimeMillis() - started
                assertTrue("Expected delayed consumption past old 4.8s budget, elapsed=$elapsed", elapsed >= 4_900L)
                assertTrue(composeRule.onAllNodesWithTag("notice-not-ready").fetchSemanticsNodes().isEmpty())

                evalInAttachedWebView("window.location.href = '/app/notifications/';")
                composeRule.waitUntil(10_000) { noticePageTitle() == "notice:/app/notifications/" }
                activity.onActivity { it.dashboardLock.pageCover(false) }
                SystemClock.sleep(1_200)
                assertNull(noticeNonce(activity))
                assertTrue(composeRule.onAllNodesWithTag("notice-not-ready").fetchSemanticsNodes().isEmpty())
                assertEquals(1, loadedUrls.count { it.endsWith(itemPath) })
            }
        }
    }

    @Test
    fun inPageDepartureDuringSlowTapRetiresPendingNoticeWithoutTimeoutOrReplay() {
        val idA = "aa".repeat(16)
        val idB = "bb".repeat(16)
        val itemPathA = "/app/notifications/$idA"
        val itemPathB = "/app/notifications/$idB"
        NoticePageServer().use { server ->
            val snapshot = committedSnapshot()
            PhoneJournalTestHooks.pairingSnapshotOverride = snapshot
            PhoneJournalTestHooks.sessionOverride = { FakeJournalSheetSession(server.origin) }
            PhoneJournalTestHooks.noticeProbeOverride = { NoticeProbe.PageReady }
            JournalLinkActivity(noticeIntent(snapshot, itemPathA), allowRelaunch = true).use { activity ->
                composeRule.waitUntil(15_000) { noticePageTitle() == "notice:$itemPathA" }
                activity.onActivity { it.dashboardLock.pageCover(false) }
                assertFalse(noticeNonce(activity).isNullOrBlank())

                // SPA departure retires pendingNotice cleanly with no timeout or replay.
                evalInAttachedWebView("history.pushState({}, '', '/app/notifications/');")
                composeRule.waitUntil(10_000) { noticeNonce(activity) == null }
                assertTrue(composeRule.onAllNodesWithTag("notice-not-ready").fetchSemanticsNodes().isEmpty())
                evalInAttachedWebView("history.pushState({}, '', '$itemPathA');")
                composeRule.waitForIdle()
                assertNull(noticeNonce(activity))
                activity.recreate()
                composeRule.waitForIdle()
                assertNull(noticeNonce(activity))

                // Full-document departure retires pendingNotice and does not pass abandoned intent to the new page.
                activity.onActivity { it.deliverIntentForTest(noticeIntent(snapshot, itemPathB)) }
                composeRule.waitUntil(15_000) { noticePageTitle() == "notice:$itemPathB" && !noticeNonce(activity).isNullOrBlank() }
                activity.onActivity { it.dashboardLock.pageCover(false) }
                evalInAttachedWebView("window.location.href = '/app/notifications/';")
                composeRule.waitUntil(15_000) { noticePageTitle() == "notice:/app/notifications/" && noticeNonce(activity) == null }
                val hostIntent = evalInAttachedWebView(
                    "(function(){ var h = window.__solstoneNoticeHost; return h ? String(h.intent) : 'missing'; })()",
                )
                assertEquals("\"null\"", hostIntent)
                assertTrue(composeRule.onAllNodesWithTag("notice-not-ready").fetchSemanticsNodes().isEmpty())
            }
        }
    }

    @Test
    fun visibleNoticeIdSamplerReadsAttachedPageAndNeverBlocksMainThread() {
        val idA = "aa".repeat(16)
        val idB = "bb".repeat(16)
        val failedPath = "/app/notifications/$idA"
        val renderedPath = "/app/notifications/$idB"
        val listPath = "/app/notifications/"
        NoticePageServer { path ->
            when (path) {
                failedPath -> "<!doctype html><html><head><title>notice:$path</title></head><body>loading</body></html>"
                renderedPath -> """
                    <!doctype html><html><head><title>notice:$path</title></head><body>
                    <script>window.__solstoneVisibleNoticeId = function() { return '$idB'; };</script>
                    </body></html>
                """.trimIndent()
                else -> """
                    <!doctype html><html><head><title>notice:$path</title></head><body>
                    <script>window.__solstoneVisibleNoticeId = function() { return null; };</script>
                    </body></html>
                """.trimIndent()
            }
        }.use { server ->
            val snapshot = committedSnapshot()
            PhoneJournalTestHooks.pairingSnapshotOverride = snapshot
            PhoneJournalTestHooks.sessionOverride = { FakeJournalSheetSession(server.origin) }
            val launch = scopedOpenIntent(snapshot, failedPath)
            fun sampleOffMain(): String? {
                val out = AtomicReference<String?>(null)
                val done = CountDownLatch(1)
                Thread {
                    out.set(NoticePageSample.read())
                    done.countDown()
                }.start()
                assertTrue(done.await(5, TimeUnit.SECONDS))
                return out.get()
            }
            ActivityScenario.launch<PhoneShellActivity>(launch).use { scenario ->
                composeRule.waitUntil(15_000) { noticePageTitle() == "notice:$failedPath" }
                // Covered page registers no sampler.
                assertNull(NoticePageSample.reader)
                scenario.onActivity { it.dashboardLock.pageCover(false) }
                composeRule.waitUntil(10_000) { NoticePageSample.reader != null }
                // Failed/missing getter at A's URL returns unknown so A posts.
                assertNull(noticeVisibleId(sampleOffMain()))

                // Rendered B without a tap returns B's id so B is suppressed and another id still posts.
                scenario.onActivity { assertTrue(it.openJournalAt(renderedPath)) }
                composeRule.waitUntil(15_000) { noticePageTitle() == "notice:$renderedPath" }
                scenario.onActivity { it.dashboardLock.pageCover(false) }
                composeRule.waitUntil(10_000) { NoticePageSample.reader != null }
                composeRule.waitUntil(10_000) { noticeVisibleId(sampleOffMain()) == idB }
                assertEquals(idB, noticeVisibleId(sampleOffMain()))

                // Non-blocking volatile read returns immediately on main thread too (no CountDownLatch).
                var mainRaw: String? = null
                var mainElapsedMs = -1L
                InstrumentationRegistry.getInstrumentation().runOnMainSync {
                    val start = SystemClock.uptimeMillis()
                    mainRaw = NoticePageSample.read()
                    mainElapsedMs = SystemClock.uptimeMillis() - start
                }
                assertEquals(idB, noticeVisibleId(mainRaw))
                assertTrue("Main-thread read blocked for ${mainElapsedMs}ms", mainElapsedMs < 50L)

                // Back to list returns null so the next eligible arrival posts.
                evalInAttachedWebView("window.location.href = '$listPath';")
                composeRule.waitUntil(15_000) { noticePageTitle() == "notice:$listPath" }
                scenario.onActivity { it.dashboardLock.pageCover(false) }
                composeRule.waitUntil(10_000) { NoticePageSample.reader != null }
                composeRule.waitUntil(10_000) { noticeVisibleId(sampleOffMain()) == null }
                assertNull(noticeVisibleId(sampleOffMain()))

                // Re-covering the page unregisters the sampler; closing the sheet keeps it unregistered.
                scenario.onActivity { it.dashboardLock.pageCover(true) }
                composeRule.waitUntil(10_000) { NoticePageSample.reader == null }
                scenario.onActivity { it.dashboardLock.pageCover(false) }
                composeRule.waitUntil(10_000) { NoticePageSample.reader != null }
                composeRule.onNodeWithTag("journalSheetClose").performClick()
                composeRule.waitUntil(10_000) { NoticePageSample.reader == null }
            }
        }
    }

    @Test
    fun pairedTestButtonGuardsOverlapAppliesResultAndDiscardsOnSwitchBounce() {
        PhoneJournalTestHooks.pairingSnapshotOverride = committedSnapshot()
        PhoneJournalTestHooks.journalPushStateOverride = { PushDeliveryState.Ready }
        PhoneJournalTestHooks.noticeProbeOverride = { NoticeProbe.PageReady }
        syncStores(context).setJournalPushOn(true)
        try {
        val firstEntered = CountDownLatch(1)
        val firstRelease = CountDownLatch(1)
        val calls = AtomicInteger(0)
        val localCalls = AtomicInteger(0)
        var mode = 0
        val bounceEntered = CountDownLatch(1)
        val bounceRelease = CountDownLatch(1)
        PhoneJournalTestHooks.localNoticeTestOverride = {
            localCalls.incrementAndGet()
            true
        }
        PhoneJournalTestHooks.pairedNoticeTestOverride = {
            calls.incrementAndGet()
            when (mode) {
                0 -> {
                    firstEntered.countDown()
                    assertTrue(firstRelease.await(5, TimeUnit.SECONDS))
                    true
                }
                1 -> false
                2 -> {
                    bounceEntered.countDown()
                    assertTrue(bounceRelease.await(5, TimeUnit.SECONDS))
                    true
                }
                else -> true
            }
        }

        val launch = Intent(context, PhoneShellActivity::class.java).apply {
            putExtra(PhoneShellActivity.EXTRA_CAPTURE_ROUTE, "notifications")
        }
        ActivityScenario.launch<PhoneShellActivity>(launch).use { scenario ->
            var tablet = false
            scenario.onActivity { tablet = noticeDeviceIsTablet(it.resources.configuration.smallestScreenWidthDp) }
            val alertsOnText = phoneText(if (tablet) "android.phone.notice.local.on.tablet" else "android.phone.notice.local.on.phone")
            val sentText = phoneText(if (tablet) "android.phone.notice.test.sent.tablet" else "android.phone.notice.test.sent.phone")
            val failedText = phoneText("android.phone.notice.test.failed")
            val localFailedText = phoneText("android.shelf.couldn.t.send.test.notification")

            // Settings entry auto-populates noticeSupportedScope so the toggle ON subline appears immediately.
            composeRule.waitUntil(10_000) {
                runCatching {
                    composeRule.onNodeWithText(alertsOnText).assertIsDisplayed()
                    true
                }.getOrDefault(false)
            }

            composeRule.waitUntil(10_000) {
                composeRule.onAllNodesWithTag("notificationsSendTest").fetchSemanticsNodes().isNotEmpty()
            }
            // Overlapping clicks while in flight execute only one request.
            composeRule.onNodeWithTag("notificationsSendTest").performScrollTo().performClick()
            assertTrue(firstEntered.await(5, TimeUnit.SECONDS))
            composeRule.onNodeWithTag("notificationsSendTest").performClick()
            assertEquals(1, calls.get())
            firstRelease.countDown()
            composeRule.waitUntil(10_000) {
                runCatching { composeRule.onNodeWithText(sentText).assertIsDisplayed(); true }.getOrDefault(false)
            }
            assertEquals(1, calls.get())

            // Failure shows journal-mode sentence, never local settings sentence, and never falls back to local test.
            mode = 1
            composeRule.onNodeWithTag("notificationsSendTest").performScrollTo().performClick()
            composeRule.waitUntil(10_000) {
                runCatching { composeRule.onNodeWithText(failedText).assertIsDisplayed(); true }.getOrDefault(false)
            }
            composeRule.onNodeWithText(localFailedText).assertDoesNotExist()
            composeRule.onNodeWithText(sentText).assertDoesNotExist()
            assertEquals(0, localCalls.get())

            // OFF -> ON switch bounce while in flight immediately unlocks next click even before old IO finishes.
            mode = 2
            composeRule.onNodeWithTag("notificationsSendTest").performScrollTo().performClick()
            assertTrue(bounceEntered.await(5, TimeUnit.SECONDS))
            composeRule.onNodeWithTag("notificationsJournalSwitch").performScrollTo().performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("notificationsJournalSwitch").performScrollTo().performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithText(sentText).assertDoesNotExist()
            composeRule.onNodeWithText(failedText).assertDoesNotExist()

            // Next click after bounce succeeds immediately while the superseded call is still blocked.
            mode = 3
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodesWithTag("notificationsSendTest").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("notificationsSendTest").performScrollTo().performClick()
            composeRule.waitUntil(10_000) {
                runCatching { composeRule.onNodeWithText(sentText).assertIsDisplayed(); true }.getOrDefault(false)
            }
            bounceRelease.countDown()
        }
        } finally {
            syncStores(context).setJournalPushOn(false)
        }
    }

    @Test
    fun olderJournalUsesLegacyLocalTestAndPathlessSealedTapLandsNeutrally() {
        val snapshot = committedSnapshot()
        PhoneJournalTestHooks.pairingSnapshotOverride = snapshot
        PhoneJournalTestHooks.sessionOverride = { FakeJournalSheetSession("http://127.0.0.1:8080/") }
        PhoneJournalTestHooks.journalPushStateOverride = { PushDeliveryState.Ready }
        val probeCalls = AtomicInteger(0)
        var probeResult = NoticeProbe.Unsupported
        PhoneJournalTestHooks.noticeProbeOverride = {
            probeCalls.incrementAndGet()
            probeResult
        }
        syncStores(context).setJournalPushOn(true)
        try {
            val pairedCalls = AtomicInteger(0)
            val localCalls = AtomicInteger(0)
            var localResult = true
            PhoneJournalTestHooks.pairedNoticeTestOverride = {
                pairedCalls.incrementAndGet()
                true
            }
            PhoneJournalTestHooks.localNoticeTestOverride = {
                localCalls.incrementAndGet()
                localResult
            }
            // Pathless sealed push against an older journal lands neutrally and retires the pending tap once.
            JournalLinkActivity(noticeIntent(snapshot, null), allowRelaunch = true).use { activity ->
                composeRule.waitUntil(10_000) { probeCalls.get() >= 1 && noticeNonce(activity) == null }
                assertEquals(1, probeCalls.get())
                assertTrue(loadedUrls.isEmpty())
                assertTrue(composeRule.onAllNodesWithTag("notice-unsupported").fetchSemanticsNodes().isEmpty())
                activity.onActivity { assertFalse(it.isJournalOpenForTest()) }
                // Recreating does not re-probe or replay the retired neutral tap.
                activity.recreate()
                activity.onActivity {
                    assertNull(it.noticeNonceForTest())
                    assertFalse(it.isJournalOpenForTest())
                }
                composeRule.waitForIdle()
                assertEquals(1, probeCalls.get())
                assertTrue(loadedUrls.isEmpty())
                assertTrue(composeRule.onAllNodesWithTag("notice-unsupported").fetchSemanticsNodes().isEmpty())
            }

            // Explicit Settings > Notifications on an older or API-only journal omits speculative toggle sublines,
            // routes explicit Send Test to legacy local test (never paired POST), and shows upgrade guidance on history.
            val settingsLaunch = Intent(context, PhoneShellActivity::class.java).apply {
                putExtra(PhoneShellActivity.EXTRA_CAPTURE_ROUTE, "notifications")
            }
            ActivityScenario.launch<PhoneShellActivity>(settingsLaunch).use { scenario ->
                var tablet = false
                scenario.onActivity { tablet = noticeDeviceIsTablet(it.resources.configuration.smallestScreenWidthDp) }
                val alertsOnText = phoneText(if (tablet) "android.phone.notice.local.on.tablet" else "android.phone.notice.local.on.phone")
                val sentText = phoneText(if (tablet) "android.phone.notice.test.sent.tablet" else "android.phone.notice.test.sent.phone")
                val failedText = phoneText("android.phone.notice.test.failed")
                composeRule.waitUntil(10_000) {
                    composeRule.onAllNodesWithTag("notificationsSendTest").fetchSemanticsNodes().isNotEmpty()
                }
                composeRule.onNodeWithText(alertsOnText).assertDoesNotExist()
                composeRule.onNodeWithText(phoneText("android.phone.notice.local.off")).assertDoesNotExist()

                composeRule.onNodeWithTag("notificationsSendTest").performScrollTo().performClick()
                composeRule.waitUntil(10_000) { localCalls.get() == 1 }
                composeRule.waitForIdle()
                assertEquals(0, pairedCalls.get())
                composeRule.onNodeWithText(sentText).assertDoesNotExist()
                composeRule.onNodeWithText(failedText).assertDoesNotExist()

                // ApiWithoutPage also keeps local test and leaves the generic journal-mode failure sentence on failure.
                probeResult = NoticeProbe.ApiWithoutPage
                localResult = false
                composeRule.onNodeWithTag("notificationsSendTest").performScrollTo().performClick()
                composeRule.waitUntil(10_000) {
                    localCalls.get() == 2 &&
                        runCatching { composeRule.onNodeWithText(failedText).assertIsDisplayed(); true }.getOrDefault(false)
                }
                assertEquals(0, pairedCalls.get())
                composeRule.onNodeWithText(alertsOnText).assertDoesNotExist()

                probeResult = NoticeProbe.Unsupported
                composeRule.onNodeWithTag("notificationsHistory").performScrollTo().performClick()
                composeRule.waitUntil(10_000) {
                    composeRule.onAllNodesWithTag("notice-unsupported").fetchSemanticsNodes().isNotEmpty()
                }
            }
        } finally {
            syncStores(context).setJournalPushOn(false)
        }
    }

    @Test
    fun http302RedirectAndSheetCloseRetirePendingNotice() {
        val idA = "aa".repeat(16)
        val idB = "bb".repeat(16)
        val redirectedItem = "/app/notifications/$idA"
        val redirectedLegacy = "/app/health"
        val livePath = "/app/notifications/$idB"
        NoticePageServer(
            redirectForPath = { path ->
                when (path) {
                    redirectedItem -> "/app/notifications/"
                    redirectedLegacy -> "/app/today"
                    else -> null
                }
            },
        ).use { server ->
            val snapshot = committedSnapshot()
            PhoneJournalTestHooks.pairingSnapshotOverride = snapshot
            PhoneJournalTestHooks.sessionOverride = { FakeJournalSheetSession(server.origin) }
            PhoneJournalTestHooks.noticeProbeOverride = { NoticeProbe.PageReady }
            JournalLinkActivity(noticeIntent(snapshot, redirectedItem), allowRelaunch = true).use { activity ->
                // Item HTTP 302 redirect retires pendingNotice immediately.
                composeRule.waitUntil(15_000) {
                    noticePageTitle() == "notice:/app/notifications/" && noticeNonce(activity) == null
                }
                assertNull(noticeNonce(activity))

                // Non-item HTTP 302 redirect also retires pendingNotice immediately.
                activity.onActivity { it.deliverIntentForTest(noticeIntent(snapshot, redirectedLegacy)) }
                composeRule.waitUntil(15_000) {
                    noticePageTitle() == "notice:/app/today" && noticeNonce(activity) == null
                }
                assertNull(noticeNonce(activity))

                // Failed -> inline retry restores navigated state so closing retires pendingNotice.
                activity.onActivity { it.deliverIntentForTest(noticeIntent(snapshot, livePath)) }
                composeRule.waitUntil(15_000) { noticePageTitle() == "notice:$livePath" && !noticeNonce(activity).isNullOrBlank() }
                activity.onActivity {
                    it.onNoticePageFailed()
                    it.onNoticeInlineRetry()
                }
                composeRule.onNodeWithTag("journalSheetClose").performClick()
                composeRule.waitUntil(10_000) { noticeNonce(activity) == null }
                assertNull(noticeNonce(activity))
            }
        }
    }

    @Test
    fun noticeTapWhilePriorPageIsHeldKeepsNonceHostIntentAndSameLiveSession() {
        val pathA = "/app/notifications/${"aa".repeat(16)}"
        val pathB = "/app/notifications/${"bb".repeat(16)}"
        val hold = AtomicBoolean(false)
        val heldBack = CountDownLatch(1)
        val letGo = CountDownLatch(1)
        val lastVisited = AtomicReference<String?>(null)
        val keeper = JournalBrowserOriginKeeper(JournalSheetOriginRuntimeTest.MemoryOriginStore())
        val sessions = CopyOnWriteArrayList<JournalBrowserSession>()
        val createdViews = CopyOnWriteArrayList<WebView>()
        val snapshot = committedSnapshot()
        PhoneJournalTestHooks.pairingSnapshotOverride = snapshot
        PhoneJournalTestHooks.noticeProbeOverride = { NoticeProbe.PageReady }
        PhoneJournalTestHooks.onWebViewCreated = { createdViews.add(it) }
        PhoneJournalTestHooks.onVisitedHistory = { url, _ -> lastVisited.set(url) }
        PhoneJournalTestHooks.sessionOverride = {
            val session = JournalBrowserSession(
                pairing = { PairingGeneration("test-instance", "client-fp") },
                accessStillCurrent = { true },
                upstreamFactory = {
                    val upstreamClosed = AtomicBoolean(false)
                    object : JournalBrowserUpstream {
                        override val isPoisoned: Boolean get() = upstreamClosed.get()
                        override fun close() { upstreamClosed.set(true) }
                        override fun request(
                            method: String,
                            path: String,
                            headers: Map<String, String>,
                            body: ByteArray?,
                        ): BrowserHttpResponse {
                            val cleanPath = path.substringBefore('?')
                            if (cleanPath == "/held.css") {
                                if (upstreamClosed.get() || Thread.currentThread().isInterrupted) {
                                    throw IOException("closed")
                                }
                                heldBack.countDown()
                                try {
                                    letGo.await(40, TimeUnit.SECONDS)
                                } catch (_: InterruptedException) {
                                    Thread.currentThread().interrupt()
                                    throw IOException("interrupted")
                                }
                                return BrowserHttpResponse(
                                    status = 200,
                                    headers = listOf("Content-Type" to "text/css"),
                                    body = "p { margin: 1px }".encodeToByteArray(),
                                )
                            }
                            val stylesheet = if (hold.get() && cleanPath == pathA) {
                                "<link rel=\"stylesheet\" href=\"/held.css\">"
                            } else {
                                ""
                            }
                            return BrowserHttpResponse(
                                status = 200,
                                headers = listOf("Content-Type" to "text/html; charset=utf-8"),
                                body = "<!doctype html><html><head><title>notice:$cleanPath</title>$stylesheet</head><body><p>ok</p></body></html>"
                                    .encodeToByteArray(),
                            )
                        }
                    }
                },
                diag = {},
                originKeeper = keeper,
            )
            sessions.add(session)
            LiveJournalSheetSession(session)
        }
        try {
            JournalLinkActivity(noticeIntent(snapshot, pathA), allowRelaunch = true).use { activity ->
                composeRule.waitUntil(15_000) { noticePageTitle() == "notice:$pathA" }
                activity.onActivity { it.dashboardLock.pageCover(false) }
                evalInAttachedWebView("history.pushState({}, '', '/app/notifications/');")
                composeRule.waitUntil(10_000) { noticeNonce(activity) == null }
                evalInAttachedWebView("history.pushState({}, '', '$pathA');")
                composeRule.waitUntil(10_000) { lastVisited.get()?.endsWith(pathA) == true }

                hold.set(true)
                activity.recreate()
                composeRule.waitUntil(15_000) { heldBack.count == 0L }
                assertNull(noticeNonce(activity))

                val sessionsAfterRecreate = sessions.size
                val viewsBeforeNotice = createdViews.size
                val originBeforeNotice = java.net.URI(loadedUrls.last()).let { "${it.scheme}://${it.authority}/" }

                activity.onActivity { it.deliverIntentForTest(noticeIntent(snapshot, pathB)) }
                composeRule.waitUntil(15_000) {
                    noticePageTitle() == "notice:$pathB" &&
                        !noticeNonce(activity).isNullOrBlank() &&
                        composeRule.onAllNodes(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate))
                            .fetchSemanticsNodes().isEmpty()
                }
                awaitAttachedWebViewDrawn()
                SystemClock.sleep(1_500)

                val nonce = noticeNonce(activity)
                assertFalse("notice nonce was dropped after held prior page", nonce.isNullOrBlank())
                assertEquals("notice tap should reuse the live JournalBrowserSession", sessionsAfterRecreate, sessions.size)
                assertEquals("notice tap should isolate in a fresh WebView", viewsBeforeNotice + 1, createdViews.size)
                val originAfterNotice = java.net.URI(loadedUrls.last()).let { "${it.scheme}://${it.authority}/" }
                assertEquals("origin must stay identical across notice WebView replacement", originBeforeNotice, originAfterNotice)

                activity.onActivity { it.dashboardLock.pageCover(false) }
                composeRule.waitUntil(10_000) {
                    evalInAttachedWebView(
                        "(function(){ var h = window.__solstoneNoticeHost; return h ? String(h.intent) : 'missing'; })()",
                    ) == "\"$nonce\""
                }

                // Subsequent SPA departure from pathB retires pendingNotice cleanly.
                evalInAttachedWebView("history.pushState({}, '', '/app/notifications/');")
                composeRule.waitUntil(10_000) { noticeNonce(activity) == null }
            }
        } finally {
            letGo.countDown()
            sessions.forEach { runCatching { it.stop() } }
            keeper.clear()
        }
    }

    @Test
    fun noticeTapFailingWithBridgeErrorWhilePriorPageIsHeldKeepsRetryOffer() {
        val pathA = "/app/notifications/${"cc".repeat(16)}"
        val pathB = "/app/notifications/${"dd".repeat(16)}"
        val hold = AtomicBoolean(false)
        val failPathB = AtomicBoolean(true)
        val delayFirstFailure = AtomicBoolean(true)
        val heldBack = CountDownLatch(1)
        val letGo = CountDownLatch(1)
        val lastVisited = AtomicReference<String?>(null)
        val keeper = JournalBrowserOriginKeeper(JournalSheetOriginRuntimeTest.MemoryOriginStore())
        val sessions = CopyOnWriteArrayList<JournalBrowserSession>()
        val snapshot = committedSnapshot()
        PhoneJournalTestHooks.pairingSnapshotOverride = snapshot
        PhoneJournalTestHooks.noticeProbeOverride = { NoticeProbe.PageReady }
        PhoneJournalTestHooks.onVisitedHistory = { url, _ -> lastVisited.set(url) }
        PhoneJournalTestHooks.sessionOverride = {
            val session = JournalBrowserSession(
                pairing = { PairingGeneration("test-instance", "client-fp") },
                accessStillCurrent = { true },
                upstreamFactory = {
                    val upstreamClosed = AtomicBoolean(false)
                    object : JournalBrowserUpstream {
                        override val isPoisoned: Boolean get() = upstreamClosed.get()
                        override fun close() { upstreamClosed.set(true) }
                        override fun request(
                            method: String,
                            path: String,
                            headers: Map<String, String>,
                            body: ByteArray?,
                        ): BrowserHttpResponse {
                            val cleanPath = path.substringBefore('?')
                            if (cleanPath == "/held.css") {
                                if (upstreamClosed.get() || Thread.currentThread().isInterrupted) {
                                    throw IOException("closed")
                                }
                                heldBack.countDown()
                                try {
                                    letGo.await(40, TimeUnit.SECONDS)
                                } catch (_: InterruptedException) {
                                    Thread.currentThread().interrupt()
                                    throw IOException("interrupted")
                                }
                                return BrowserHttpResponse(
                                    status = 200,
                                    headers = listOf("Content-Type" to "text/css"),
                                    body = "p { margin: 1px }".encodeToByteArray(),
                                )
                            }
                            if (cleanPath == pathB && failPathB.get()) {
                                if (delayFirstFailure.compareAndSet(true, false)) {
                                    SystemClock.sleep(500)
                                }
                                throw IOException("simulated bridge failure")
                            }
                            val stylesheet = if (hold.get() && cleanPath == pathA) {
                                "<link rel=\"stylesheet\" href=\"/held.css\">"
                            } else {
                                ""
                            }
                            return BrowserHttpResponse(
                                status = 200,
                                headers = listOf("Content-Type" to "text/html; charset=utf-8"),
                                body = "<!doctype html><html><head><title>notice:$cleanPath</title>$stylesheet</head><body><p>ok</p></body></html>"
                                    .encodeToByteArray(),
                            )
                        }
                    }
                },
                diag = {},
                originKeeper = keeper,
            )
            sessions.add(session)
            LiveJournalSheetSession(session)
        }
        try {
            JournalLinkActivity(noticeIntent(snapshot, pathA), allowRelaunch = true).use { activity ->
                composeRule.waitUntil(15_000) { noticePageTitle() == "notice:$pathA" }
                activity.onActivity { it.dashboardLock.pageCover(false) }
                evalInAttachedWebView("history.pushState({}, '', '/app/notifications/');")
                composeRule.waitUntil(10_000) { noticeNonce(activity) == null }
                evalInAttachedWebView("history.pushState({}, '', '$pathA');")
                composeRule.waitUntil(10_000) { lastVisited.get()?.endsWith(pathA) == true }

                hold.set(true)
                activity.recreate()
                composeRule.waitUntil(15_000) { heldBack.count == 0L }

                activity.onActivity { it.deliverIntentForTest(noticeIntent(snapshot, pathB)) }
                composeRule.waitUntil(15_000) {
                    composeRule.onAllNodesWithTag("journalSheetFailed").fetchSemanticsNodes().isNotEmpty()
                }
                assertFalse("pending notice should survive bridge failure for retry", noticeNonce(activity).isNullOrBlank())

                composeRule.onNodeWithTag("journalSheetClose").performClick()
                composeRule.waitUntil(10_000) {
                    composeRule.onAllNodesWithTag("notice-not-ready").fetchSemanticsNodes().isNotEmpty() &&
                        composeRule.onAllNodesWithTag("notificationsNoticeRetry").fetchSemanticsNodes().isNotEmpty()
                }
                assertFalse("pending notice must remain armed on Notifications retry screen", noticeNonce(activity).isNullOrBlank())

                failPathB.set(false)
                composeRule.onNodeWithTag("notificationsNoticeRetry").performScrollTo().performClick()
                composeRule.waitUntil(15_000) { noticePageTitle() == "notice:$pathB" }
                assertFalse(noticeNonce(activity).isNullOrBlank())
            }
        } finally {
            letGo.countDown()
            sessions.forEach { runCatching { it.stop() } }
            keeper.clear()
        }
    }

    @Test
    fun noticeTap302RedirectWhilePriorPageIsHeldAndPrePaintReplaceStateRetireNotice() {
        val pathA = "/app/notifications/${"ee".repeat(16)}"
        val pathB = "/app/notifications/${"ff".repeat(16)}"
        val pathC = "/app/notifications/"
        val pathD = "/app/notifications/${"11".repeat(16)}"
        val pathReplaceState = "/app/notifications/${"22".repeat(16)}"
        val hold = AtomicBoolean(false)
        val heldBack = CountDownLatch(1)
        val letGo = CountDownLatch(1)
        val lastVisited = AtomicReference<String?>(null)
        val keeper = JournalBrowserOriginKeeper(JournalSheetOriginRuntimeTest.MemoryOriginStore())
        val sessions = CopyOnWriteArrayList<JournalBrowserSession>()
        val snapshot = committedSnapshot()
        PhoneJournalTestHooks.pairingSnapshotOverride = snapshot
        PhoneJournalTestHooks.noticeProbeOverride = { NoticeProbe.PageReady }
        PhoneJournalTestHooks.onVisitedHistory = { url, _ -> lastVisited.set(url) }
        PhoneJournalTestHooks.sessionOverride = {
            val session = JournalBrowserSession(
                pairing = { PairingGeneration("test-instance", "client-fp") },
                accessStillCurrent = { true },
                upstreamFactory = {
                    val upstreamClosed = AtomicBoolean(false)
                    object : JournalBrowserUpstream {
                        override val isPoisoned: Boolean get() = upstreamClosed.get()
                        override fun close() { upstreamClosed.set(true) }
                        override fun request(
                            method: String,
                            path: String,
                            headers: Map<String, String>,
                            body: ByteArray?,
                        ): BrowserHttpResponse {
                            val cleanPath = path.substringBefore('?')
                            if (cleanPath == "/held.css") {
                                if (upstreamClosed.get() || Thread.currentThread().isInterrupted) {
                                    throw IOException("closed")
                                }
                                heldBack.countDown()
                                try {
                                    letGo.await(40, TimeUnit.SECONDS)
                                } catch (_: InterruptedException) {
                                    Thread.currentThread().interrupt()
                                    throw IOException("interrupted")
                                }
                                return BrowserHttpResponse(
                                    status = 200,
                                    headers = listOf("Content-Type" to "text/css"),
                                    body = "p { margin: 1px }".encodeToByteArray(),
                                )
                            }
                            return when (cleanPath) {
                                pathB -> BrowserHttpResponse(
                                    status = 302,
                                    headers = listOf("Location" to pathC),
                                    body = ByteArray(0),
                                )
                                pathD -> BrowserHttpResponse(
                                    status = 302,
                                    headers = listOf("Location" to pathA),
                                    body = ByteArray(0),
                                )
                                pathReplaceState -> BrowserHttpResponse(
                                    status = 302,
                                    headers = listOf("Location" to "/"),
                                    body = ByteArray(0),
                                )
                                "/" -> BrowserHttpResponse(
                                    status = 200,
                                    headers = listOf("Content-Type" to "text/html; charset=utf-8"),
                                    body = "<!doctype html><html><head><title>notice:/app/home/</title><script>history.replaceState({}, '', '/app/home/');</script></head><body><p>home</p></body></html>"
                                        .encodeToByteArray(),
                                )
                                else -> {
                                    val stylesheet = if (hold.get() && cleanPath == pathA) {
                                        "<link rel=\"stylesheet\" href=\"/held.css\">"
                                    } else {
                                        ""
                                    }
                                    BrowserHttpResponse(
                                        status = 200,
                                        headers = listOf("Content-Type" to "text/html; charset=utf-8"),
                                        body = "<!doctype html><html><head><title>notice:$cleanPath</title>$stylesheet</head><body><p>ok</p></body></html>"
                                            .encodeToByteArray(),
                                    )
                                }
                            }
                        }
                    }
                },
                diag = {},
                originKeeper = keeper,
            )
            sessions.add(session)
            LiveJournalSheetSession(session)
        }
        try {
            JournalLinkActivity(noticeIntent(snapshot, pathA), allowRelaunch = true).use { activity ->
                composeRule.waitUntil(15_000) { noticePageTitle() == "notice:$pathA" }
                activity.onActivity { it.dashboardLock.pageCover(false) }
                evalInAttachedWebView("history.pushState({}, '', '/app/notifications/');")
                composeRule.waitUntil(10_000) { noticeNonce(activity) == null }
                evalInAttachedWebView("history.pushState({}, '', '$pathA');")
                composeRule.waitUntil(10_000) { lastVisited.get()?.endsWith(pathA) == true }

                // Case C1: prior page uncommitted (held by stylesheet), notice 302-redirects to pathC.
                hold.set(true)
                activity.recreate()
                composeRule.waitUntil(15_000) { heldBack.count == 0L }
                activity.onActivity { it.deliverIntentForTest(noticeIntent(snapshot, pathB)) }
                composeRule.waitUntil(15_000) {
                    noticePageTitle() == "notice:$pathC" && noticeNonce(activity) == null
                }
                assertNull(noticeNonce(activity))

                // Case C2: notice 302-redirects back to pathA (now unheld).
                hold.set(false)
                activity.onActivity { it.deliverIntentForTest(noticeIntent(snapshot, pathD)) }
                composeRule.waitUntil(15_000) {
                    noticePageTitle() == "notice:$pathA" && noticeNonce(activity) == null
                }
                assertNull(noticeNonce(activity))

                // Case D: notice 302-redirects to / which runs synchronous pre-paint history.replaceState('/app/home/').
                activity.onActivity { it.deliverIntentForTest(noticeIntent(snapshot, pathReplaceState)) }
                composeRule.waitUntil(15_000) {
                    noticePageTitle() == "notice:/app/home/" &&
                        noticeNonce(activity) == null &&
                        composeRule.onAllNodes(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate))
                            .fetchSemanticsNodes().isEmpty()
                }
                assertEquals("\"/app/home/\"", evalInAttachedWebView("location.pathname"))
            }
        } finally {
            letGo.countDown()
            sessions.forEach { runCatching { it.stop() } }
            keeper.clear()
        }
    }

    private fun awaitAttachedWebViewDrawn() {
        val drawn = CountDownLatch(1)
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            checkNotNull(attachedWebView()).postVisualStateCallback(
                0,
                object : WebView.VisualStateCallback() {
                    override fun onComplete(requestId: Long) = drawn.countDown()
                },
            )
        }
        composeRule.waitUntil(15_000) { drawn.count == 0L }
    }

    private fun scopedOpenIntent(snapshot: PairingGraphSnapshot.Committed, path: String): Intent =
        Intent(context, PhoneShellActivity::class.java).apply {
            putExtra(JournalPushPoster.EXTRA_JOURNAL_OPEN, path)
            putExtra(
                JournalPushPoster.EXTRA_NOTICE_SCOPE,
                noticeScope(snapshot.home.instanceId, snapshot.home.clientCertFingerprint),
            )
        }

    private fun noticeNonce(activity: JournalLinkActivity): String? {
        var nonce: String? = null
        activity.onActivity { nonce = it.noticeNonceForTest() }
        return nonce
    }

    private fun noticePageTitle(): String {
        var title = ""
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            title = attachedWebViewTitle().orEmpty()
        }
        return title
    }

    private fun attachedWebView(): WebView? {
        val global = Class.forName("android.view.WindowManagerGlobal").getMethod("getInstance").invoke(null)
        val viewsField = global.javaClass.getDeclaredField("mViews").apply { isAccessible = true }
        val roots = when (val raw = viewsField.get(global)) {
            is List<*> -> raw.filterIsInstance<View>()
            is Array<*> -> raw.filterIsInstance<View>()
            else -> emptyList()
        }
        fun find(view: View): WebView? {
            if (view is WebView && view.isAttachedToWindow) return view
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) find(view.getChildAt(i))?.let { return it }
            }
            return null
        }
        for (root in roots) find(root)?.let { return it }
        return null
    }

    private fun evalInAttachedWebView(script: String): String? {
        val latch = CountDownLatch(1)
        val out = AtomicReference<String?>(null)
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val view = checkNotNull(attachedWebView()) { "expected attached WebView" }
            view.evaluateJavascript(script) {
                out.set(it)
                latch.countDown()
            }
        }
        assertTrue("eval timed out", latch.await(5, TimeUnit.SECONDS))
        return out.get()
    }

    private fun attachedWebViewTitle(): String? = attachedWebView()?.title?.takeIf { it.isNotBlank() }

    private fun noticeIntent(snapshot: PairingGraphSnapshot.Committed, open: String?): Intent =
        JournalPushPoster.buildLaunchIntent(
            context,
            open,
            noticeScope(snapshot.home.instanceId, snapshot.home.clientCertFingerprint),
        )

    private fun journalLinkIntent(token: String): Intent = Intent.parseUri(
        "intent://go.solstone.app/j#$token#Intent;scheme=https;package=app.solstone.observer.phone;end",
        Intent.URI_INTENT_SCHEME,
    ).setClass(context, PhoneShellActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    private fun committedSnapshot(fingerprint: String = "client-fp"): PairingGraphSnapshot.Committed {
        val home = PairedHome(
            instanceId = "test-instance",
            homeLabel = "Test Journal",
            relayOrigin = null,
            caChainFingerprint = "ca-fp",
            clientCertFingerprint = fingerprint,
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

    private class FakeJournalSheetSession(
        private val originUrl: String = "http://127.0.0.1:8080/",
    ) : JournalSheetSession {
        override fun addLifecycleListener(listener: JournalBrowserLifecycleListener) {}
        override fun removeLifecycleListener(listener: JournalBrowserLifecycleListener) {}
        override fun start(): JournalBrowserOrigin = JournalBrowserOrigin(originUrl)
        override fun stop() {}
    }

    /** Serves the journal page on `*.localhost`, which is the cleartext host the phone allows. */
    private class NoticePageServer(
        private val redirectForPath: (String) -> String? = { null },
        private val bodyForPath: (String) -> String = { path ->
            "<!doctype html><html><head><title>notice:$path</title></head><body>ok</body></html>"
        },
    ) : AutoCloseable {
        private val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val origin = "http://notice.localhost:${server.localPort}/"
        private val running = AtomicBoolean(true)
        private val thread = Thread({
            while (running.get()) {
                try {
                    server.soTimeout = 200
                    val socket = server.accept()
                    socket.use { client ->
                        client.soTimeout = 2_000
                        val header = ByteArray(4096)
                        var count = 0
                        val input = client.getInputStream()
                        while (count < header.size) {
                            val next = input.read()
                            if (next < 0) break
                            header[count++] = next.toByte()
                            if (count >= 4 &&
                                header[count - 4] == '\r'.code.toByte() &&
                                header[count - 3] == '\n'.code.toByte() &&
                                header[count - 2] == '\r'.code.toByte() &&
                                header[count - 1] == '\n'.code.toByte()
                            ) {
                                break
                            }
                        }
                        val request = String(header, 0, count, Charsets.US_ASCII)
                        val path = request.lineSequence().firstOrNull()?.split(' ')?.getOrNull(1) ?: "/"
                        val redirect = redirectForPath(path)
                        val output = client.getOutputStream()
                        if (redirect != null) {
                            val response = "HTTP/1.1 302 Found\r\nLocation: $redirect\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                            output.write(response.toByteArray(Charsets.US_ASCII))
                        } else {
                            val body = bodyForPath(path)
                            val bytes = body.toByteArray(Charsets.UTF_8)
                            val response = "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                            output.write(response.toByteArray(Charsets.US_ASCII))
                            output.write(bytes)
                        }
                        output.flush()
                    }
                } catch (_: SocketTimeoutException) {
                } catch (_: IOException) {
                    if (!running.get()) return@Thread
                }
            }
        }, "notice-page").apply { isDaemon = true; start() }

        override fun close() {
            running.set(false)
            runCatching { server.close() }
            thread.join(1_000)
        }
    }
}
