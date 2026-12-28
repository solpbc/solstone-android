// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.rule.GrantPermissionRule
import app.solstone.core.i18n.phoneText
import app.solstone.core.model.ReasonCode
import app.solstone.core.model.SourceState
import app.solstone.observer.formfactor.phone.EXTRA_PHONE_ROUTE
import app.solstone.observer.formfactor.phone.PhoneRoute
import app.solstone.observer.formfactor.phone.PhoneWidgetStartOutcome
import app.solstone.observer.formfactor.phone.encodePhoneRoute
import app.solstone.observer.harness.FileSourceWishStore
import app.solstone.observer.harness.SharedPreferencesDesiredObservingStore
import app.solstone.observer.harness.SourceWish
import app.solstone.observer.harness.WishStoreState
import app.solstone.observer.scaffold.ObserverActivity
import app.solstone.platform.fgs.CaptureForegroundType
import app.solstone.platform.fgs.ObserverBootReceiver
import app.solstone.platform.fgs.ObserverForegroundService
import app.solstone.platform.fgs.ObserverNotification
import app.solstone.testing.validDirectPairLink
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger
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

@RunWith(AndroidJUnit4::class)
class UnreadableSwitchesAndIntakeRuntimeTest {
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
    private val application: PhoneApplication
        get() = context.applicationContext as PhoneApplication
    private val wishesFile: File
        get() = context.filesDir.resolve("source-wishes")

    @Before
    fun setUp() {
        resetObserverRuntime()
        waitForForegroundServiceStopped()
        wishesFile.deleteRecursively()
        resetPersistence(context)
        context.getSystemService(NotificationManager::class.java).cancelAll()
    }

    @After
    fun tearDown() {
        wishesFile.deleteRecursively()
        resetObserverRuntime()
        waitForForegroundServiceStopped()
        resetPersistence(context)
        context.getSystemService(NotificationManager::class.java).cancelAll()
    }

    @Test
    fun widgetStartOutcomeStoreUsesApplicationContextAndSynchronousCommit() {
        val rawPrefsCalls = AtomicInteger(0)
        val appPrefsCalls = AtomicInteger(0)
        val commitCalls = AtomicInteger(0)
        val applyCalls = AtomicInteger(0)
        val stored = mutableMapOf<String, String?>()

        lateinit var fakeEditor: SharedPreferences.Editor
        fakeEditor = Proxy.newProxyInstance(
            SharedPreferences.Editor::class.java.classLoader,
            arrayOf(SharedPreferences.Editor::class.java),
        ) { _, method, args ->
            when (method.name) {
                "putString" -> {
                    stored[args!![0] as String] = args[1] as String?
                    fakeEditor
                }
                "remove" -> {
                    stored.remove(args!![0] as String)
                    fakeEditor
                }
                "commit" -> {
                    commitCalls.incrementAndGet()
                    true
                }
                "apply" -> {
                    applyCalls.incrementAndGet()
                    Unit
                }
                else -> fakeEditor
            }
        } as SharedPreferences.Editor

        val fakePrefs = Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader,
            arrayOf(SharedPreferences::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getString" -> stored[args!![0] as String] ?: (args[1] as String?)
                "edit" -> fakeEditor
                else -> null
            }
        } as SharedPreferences

        val fakeAppContext = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences {
                appPrefsCalls.incrementAndGet()
                return fakePrefs
            }
        }
        val activityLikeContext = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = fakeAppContext
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences {
                rawPrefsCalls.incrementAndGet()
                return super.getSharedPreferences(name, mode)
            }
        }

        val store = PhoneWidgetStartOutcomeStore(activityLikeContext)
        assertEquals(0, rawPrefsCalls.get())
        assertEquals(1, appPrefsCalls.get())
        assertEquals(PhoneWidgetStartOutcome.None, store.read())

        assertTrue(store.recordRefusal(ReasonCode.AUDIO_START_FAILED))
        assertEquals(1, commitCalls.get())
        assertEquals(0, applyCalls.get())
        assertEquals(PhoneWidgetStartOutcome.Refused(ReasonCode.AUDIO_START_FAILED), store.read())

        assertTrue(store.clear())
        assertEquals(2, commitCalls.get())
        assertEquals(0, applyCalls.get())
        assertEquals(PhoneWidgetStartOutcome.None, store.read())
    }

    @Test
    fun failedWidgetAudioSaveWhileStoppedKeepsOwnerStoppedAndStopsServiceWithAttention() {
        FileSourceWishStore(wishesFile).saveAll(
            mapOf(
                PHONE_WIDGET_AUDIO_SOURCE_ID to SourceWish.Off,
                "location" to SourceWish.On,
            ),
        )
        assertTrue(OwnerStoppedStore(context).recordStopped())
        SharedPreferencesDesiredObservingStore(context).commitDesiredOff()

        ActivityScenario.launch(ObserverActivity::class.java).use {
            val container = obtainObserverContainer()
            assertTrue(waitForRecovery(container))
            assertTrue(container.awaitBackgroundIdle())
            assertTrue(OwnerStoppedStore(context).ownerStopped())
            assertFalse(container.controller.desiredOn)

            replaceWishesWithUnwritableDirectory()
            context.startForegroundService(
                ObserverForegroundService.widgetStartIntent(context, PHONE_WIDGET_AUDIO_SOURCE_ID),
            )

            waitUntil("audio start refusal recorded") {
                PhoneWidgetStartOutcomeStore(context).read() ==
                    PhoneWidgetStartOutcome.Refused(ReasonCode.AUDIO_START_FAILED)
            }
            waitForForegroundServiceStopped()
            assertTrue(OwnerStoppedStore(context).ownerStopped())
            assertFalse(container.controller.desiredOn)
            assertEquals(
                SourceWish.Off,
                container.sources.snapshot().sources.single { it.sourceId == PHONE_WIDGET_AUDIO_SOURCE_ID }.wish,
            )
            waitUntil("attention notification 102 posted") {
                notificationText(ObserverNotification.BOOT_NOTIFICATION_ID) ==
                    ObserverNotification.TEXT_NEEDS_ATTENTION
            }
        }
    }

    @Test
    fun failedWidgetAudioSaveWhileLocationIsLiveNarrowsMaskAndPreservesRefusal() {
        FileSourceWishStore(wishesFile).saveAll(
            mapOf(
                PHONE_WIDGET_AUDIO_SOURCE_ID to SourceWish.Off,
                "location" to SourceWish.On,
            ),
        )
        ActivityScenario.launch(ObserverActivity::class.java).use {
            val container = obtainObserverContainer()
            assertTrue(waitForRecovery(container))
            assertTrue(container.controller.start())
            waitUntil("location live alone") {
                ObserverForegroundService.heldCaptureForegroundTypes == setOf(CaptureForegroundType.LOCATION)
            }

            replaceWishesWithUnwritableDirectory()
            context.startForegroundService(
                ObserverForegroundService.widgetStartIntent(context, PHONE_WIDGET_AUDIO_SOURCE_ID),
            )

            waitUntil("refusal recorded and mask narrowed back to location") {
                PhoneWidgetStartOutcomeStore(context).read() ==
                    PhoneWidgetStartOutcome.Refused(ReasonCode.AUDIO_START_FAILED) &&
                    ObserverForegroundService.heldCaptureForegroundTypes == setOf(CaptureForegroundType.LOCATION) &&
                    application.widgetModel().reason == ReasonCode.AUDIO_START_FAILED
            }
            assertTrue(container.controller.desiredOn)
            assertTrue(application.widgetModel().needsAttention)
            assertEquals(
                SourceWish.Off,
                container.sources.snapshot().sources.single { it.sourceId == PHONE_WIDGET_AUDIO_SOURCE_ID }.wish,
            )
            assertEquals(
                SourceState.ON,
                container.sources.snapshot().sources.single { it.sourceId == "location" }.state,
            )
        }
    }

    @Test
    fun failedAudioOffSavePostsAttentionNotificationWhenServiceStops() {
        FileSourceWishStore(wishesFile).saveAll(
            mapOf(
                PHONE_WIDGET_AUDIO_SOURCE_ID to SourceWish.On,
                "location" to SourceWish.Off,
            ),
        )
        ActivityScenario.launch(ObserverActivity::class.java).use {
            val container = obtainObserverContainer()
            assertTrue(waitForRecovery(container))
            assertTrue(container.controller.start())
            waitUntil("audio live alone") {
                ObserverForegroundService.heldCaptureForegroundTypes == setOf(CaptureForegroundType.MICROPHONE)
            }
            context.getSystemService(NotificationManager::class.java)
                .cancel(ObserverNotification.BOOT_NOTIFICATION_ID)

            replaceWishesWithUnwritableDirectory()
            application.turnAudioOffFromWidget()

            waitForForegroundServiceStopped()
            waitUntil("attention notification 102 posted after failed audio-off save") {
                notificationText(ObserverNotification.BOOT_NOTIFICATION_ID) ==
                    ObserverNotification.TEXT_NEEDS_ATTENTION
            }
            assertTrue(application.widgetModel().needsAttention)
        }
    }

    @Test
    fun coldWidgetModelReadsStoredRefusalAndUnreadableSwitches() {
        assertNull(application.runtime.containerIfInitialized)
        PhoneWidgetStartOutcomeStore(context).recordRefusal(ReasonCode.AUDIO_START_FAILED)

        val refused = application.widgetModel()
        assertTrue(refused.needsAttention)
        assertEquals(ReasonCode.AUDIO_START_FAILED, refused.reason)
        assertFalse(refused.audioChecked)

        PhoneWidgetStartOutcomeStore(context).clear()
        wishesFile.writeBytes(byteArrayOf(0xFF.toByte(), 0xFE.toByte()))

        val unreadable = application.widgetModel()
        assertTrue(unreadable.needsAttention)
        assertEquals(ReasonCode.WISH_STORE_UNREADABLE, unreadable.reason)
        assertFalse(unreadable.audioChecked)
        assertFalse(unreadable.audioWishOn)
        assertNotEquals(phoneText("android.status.switches.unreadable.pill"), unreadable.syncText)
    }

    @Test
    fun coldForegroundServiceRefusesUnreadableStartWithoutOverwritingStore() {
        val rawCorrupt = "not-a-valid-line\n"
        for (makeIntent in listOf(
            { ObserverForegroundService.widgetStartIntent(context, PHONE_WIDGET_AUDIO_SOURCE_ID) },
            { ObserverForegroundService.intakeStartIntent(context) },
        )) {
            resetObserverRuntime()
            waitForForegroundServiceStopped()
            wishesFile.deleteRecursively()
            resetPersistence(context)
            context.getSystemService(NotificationManager::class.java).cancelAll()
            wishesFile.writeText(rawCorrupt)
            assertTrue(OwnerStoppedStore(context).recordStopped())
            assertNull(application.runtime.containerIfInitialized)

            context.startForegroundService(makeIntent())

            waitUntil("unreadable refusal notification 102") {
                notificationText(ObserverNotification.BOOT_NOTIFICATION_ID) ==
                    ObserverNotification.TEXT_NEEDS_ATTENTION
            }
            assertNull(ObserverForegroundService.heldCaptureForegroundTypes)
            assertTrue(OwnerStoppedStore(context).ownerStopped())
            assertEquals(rawCorrupt, wishesFile.readText())
            assertTrue(application.intakeModel().openStatus)
        }
    }

    @Test
    fun bootReceiverRespectsStartClosedAndAgeGateCommitsDesiredOff() {
        val desired = SharedPreferencesDesiredObservingStore(context)
        desired.setDesiredOn(true)
        assertTrue(desired.isDesiredOn())

        application.onAgeGateClosed()
        assertFalse(desired.isDesiredOn())

        desired.setDesiredOn(true)
        context.getSystemService(NotificationManager::class.java).cancelAll()
        val previousStartClosed = ObserverForegroundService.startClosed
        ObserverForegroundService.startClosed = { true }
        try {
            ObserverBootReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
            assertNull(notificationText(ObserverNotification.BOOT_NOTIFICATION_ID))
        } finally {
            ObserverForegroundService.startClosed = previousStartClosed
        }
    }

    @Test
    fun unpairedUnreadableSwitchesSurfacesStatusPaneTechnicalDetailsAndConfirmedReset() {
        wishesFile.writeText("broken-line-without-tab\n")

        ActivityScenario.launch(PhoneShellActivity::class.java).use {
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodesWithTag("deck").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("welcomeStart").assertDoesNotExist()
            composeRule.onNodeWithTag("statusPill").assertIsDisplayed().performClick()

            composeRule.waitUntil(10_000) {
                composeRule.onAllNodesWithTag("statusPane").fetchSemanticsNodes().isNotEmpty() &&
                    composeRule.onAllNodesWithTag("switchesUnreadableBlock").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("switchesUnreadableTechnicalDetailsBody").assertDoesNotExist()
            composeRule.onNodeWithTag("switchesUnreadableTechnicalDetailsToggle").performScrollTo().performClick()
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodesWithTag("switchesUnreadableTechnicalDetailsBody").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("switchesUnreadableCopyDetail").performScrollTo().assertIsDisplayed()

            composeRule.onNodeWithTag("switchesUnreadableReset").performScrollTo().performClick()
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodesWithTag("switchesUnreadableResetConfirm").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("switchesUnreadableResetConfirm").performClick()

            composeRule.waitUntil(10_000) {
                composeRule.onAllNodesWithTag("switchesUnreadableBlock").fetchSemanticsNodes().isEmpty()
            }
            composeRule.onNodeWithTag("welcomeStart").assertDoesNotExist()
            val loaded = FileSourceWishStore(wishesFile).read() as WishStoreState.Loaded
            assertEquals(SourceWish.Off, loaded.wishes["audio"])
            assertEquals(SourceWish.Off, loaded.wishes["location"])
        }
    }

    @Test
    fun unpairedTechnicalDetailsAndPassivePanesRenderSwitchesUnreadableBlock() {
        wishesFile.writeText("broken-line-without-tab\n")

        val techIntent = Intent(context, PhoneShellActivity::class.java)
            .putExtra(EXTRA_PHONE_ROUTE, encodePhoneRoute(PhoneRoute.TechnicalDetails))
        ActivityScenario.launch<PhoneShellActivity>(techIntent).use {
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodesWithTag("technicalSwitchesUnreadableCard").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("technicalSwitchesUnreadableDetail").assertIsDisplayed()
        }

        for (route in listOf(
            PhoneRoute.CalendarSetup,
            PhoneRoute.SourceDetail("screenshots"),
            PhoneRoute.SourceDetail("folders"),
        )) {
            val routeIntent = Intent(context, PhoneShellActivity::class.java)
                .putExtra(EXTRA_PHONE_ROUTE, encodePhoneRoute(route))
            ActivityScenario.launch<PhoneShellActivity>(routeIntent).use {
                composeRule.waitUntil(10_000) {
                    composeRule.onAllNodesWithTag("switchesUnreadableBlock").fetchSemanticsNodes().isNotEmpty()
                }
                composeRule.onNodeWithTag("switchesUnreadableBlock").assertIsDisplayed()
            }
        }
    }

    @Test
    fun extraOpenStatusOpensStatusPaneOnCompactAndWidePairedLayouts() {
        val container = obtainObserverContainer()
        assertTrue(waitForRecovery(container))
        assertNotNull(container.controller.onScannedPairLink(validDirectPairLink()))

        val compactIntent = Intent(context, PhoneShellActivity::class.java)
            .putExtra(PhoneShellActivity.EXTRA_OPEN_STATUS, true)
        ActivityScenario.launch<PhoneShellActivity>(compactIntent).use {
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodesWithTag("statusPane").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("statusPane").assertIsDisplayed()
        }

        wishesFile.writeText("broken-line-without-tab\n")
        resetObserverRuntime()
        val wideIntent = Intent(context, PhoneShellActivity::class.java)
            .putExtra(PhoneShellActivity.EXTRA_OPEN_STATUS, true)
            .putExtra("solstone.design.window-width", "wide")
        ActivityScenario.launch<PhoneShellActivity>(wideIntent).use {
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodesWithTag("phoneDefaultDetail").fetchSemanticsNodes().isNotEmpty() &&
                    composeRule.onAllNodesWithTag("switchesUnreadableBlock").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("phoneDefaultDetail").assertIsDisplayed()
            composeRule.onNodeWithTag("switchesUnreadableBlock").assertIsDisplayed()
        }
    }

    private fun replaceWishesWithUnwritableDirectory() {
        wishesFile.deleteRecursively()
        assertTrue(wishesFile.mkdir())
        wishesFile.resolve("block-rename").writeText("keep")
    }

    private fun notificationText(id: Int): String? =
        context.getSystemService(NotificationManager::class.java)
            .activeNotifications
            .firstOrNull { it.id == id }
            ?.notification
            ?.extras
            ?.getCharSequence(Notification.EXTRA_TEXT)
            ?.toString()
}
