// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.rule.GrantPermissionRule
import app.solstone.observer.formfactor.phone.EXTRA_PHONE_ROUTE
import app.solstone.observer.formfactor.phone.PhoneRoute
import app.solstone.observer.formfactor.phone.decodePhoneRoute
import app.solstone.observer.formfactor.phone.PhoneStatusModel
import app.solstone.observer.formfactor.phone.STATUS_UNAVAILABLE
import app.solstone.observer.formfactor.phone.statusPillText
import app.solstone.observer.harness.FileSourceWishStore
import app.solstone.observer.harness.HarnessBacklogStatus
import app.solstone.observer.harness.HarnessPlStatus
import app.solstone.observer.harness.PresentedConnection
import app.solstone.observer.harness.SourceWish
import app.solstone.platform.fgs.ObserverForegroundService
import app.solstone.platform.fgs.ObserverNotification
import app.solstone.testing.validDirectPairLink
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
class PhoneObserverNotificationRuntimeTest {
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

    @Before
    fun setUp() {
        resetObserverRuntime()
        resetPersistence(context)
    }

    @After
    fun tearDown() {
        resetObserverRuntime()
    }

    @Test
    fun stopActionOfferedOnLiveForegroundServiceAndExcludedFromStopped() {
        val liveNotification = ObserverNotification.ongoing(context, decorate = true)
        val liveActions = liveNotification.actions.orEmpty()
        assertTrue(liveActions.any(::isStopAction))

        val stoppedNotification = ObserverNotification.ongoing(context, stopped = true)
        val stoppedActions = stoppedNotification.actions.orEmpty()
        assertFalse(stoppedActions.any(::isStopAction))

        val undecoratedNotification = ObserverNotification.ongoing(context, decorate = false)
        val undecoratedActions = undecoratedNotification.actions.orEmpty()
        assertFalse(undecoratedActions.any(::isStopAction))

        // Start availability is tested separately against known enabled-source wishes.
    }

    @Test
    fun stopActionBroadcastStopsObserverAndRemovesForegroundServiceNotification() {
        // A visible start requires a visible capture owner. Without an Activity in the
        // foreground startReadiness blocks and the service never enters the foreground, so the
        // wait below times out before this test reaches the behaviour it is about.
        ActivityScenario.launch(app.solstone.observer.scaffold.ObserverActivity::class.java).use {
        val container = obtainObserverContainer()
        assertTrue(waitForRecovery(container))
        assertTrue(container.controller.onScannedPairLink(validDirectPairLink()) != null)

        container.controller.start()
        waitUntil("service notification visible") {
            serviceNotification() != null
        }

        // Seed a non-audio source's wish on, so an implementation that only turns audio off
        // leaves it on and fails here. Uses location rather than camera: the mock flavor this
        // gate runs registers audio and location only, and has no camera source at all.
        container.sources.setWish("location", SourceWish.On)

        // A consent result waiting for service delivery must not undo this later owner Stop.
        ObserverForegroundService.offerScreenConsent(
            app.solstone.platform.fgs.ScreenConsentToken(android.app.Activity.RESULT_OK, Intent(), 42L),
        )
        val stopIntent = Intent(context, PhoneObserverStopReceiver::class.java)
        context.sendBroadcast(stopIntent)

        waitUntil("controller desiredOn false") { !container.controller.desiredOn }
        // ⚠ Drain the background thread before asserting the notification is gone. This suite shares
        // one process-wide container and ONE single-threaded executor, so work queued by whatever
        // test ran before this one sits ahead of anything the stop path needs — and the symptom is a
        // timeout here rather than anywhere near the cause. ⛔ Not a longer timeout: that hides the
        // queue instead of draining it.
        assertTrue(container.awaitBackgroundIdle())
        // The service notification is posted on the main looper. The barrier
        // above drains the container's executor and does not drain that queue.
        assertTrue(awaitMainLooper())
        waitUntil("service notification removed") { serviceNotification() == null }

        assertFalse(container.controller.desiredOn)
        assertNull(ObserverForegroundService.screenConsentToken)
        assertTrue(OwnerStoppedStore(context).ownerStopped())
        val locationStatus = container.sources.snapshot().sources.singleOrNull { it.sourceId == "location" }
        assertEquals(SourceWish.On, locationStatus?.wish)
        }
    }

    @Test
    fun decoratedNotificationExtrasDeriveFromCaptureAndExcludeSyncText() {
        val container = obtainObserverContainer()
        assertTrue(waitForRecovery(container))
        assertTrue(container.controller.onScannedPairLink(validDirectPairLink()) != null)

        val distinctiveStatusModel = PhoneStatusModel(
            paired = true,
            online = true,
            pendingCount = 42,
            hasContentPending = true,
            awaitingMarkConfirmation = false,
            recoveryCompleted = true,
            audioAwaitingCustody = false,
        )
        val syncText = statusPillText(distinctiveStatusModel)
        PhoneStatusSupplier.override = {
            HarnessBacklogStatus(
                plStatus = HarnessPlStatus.Reachable(200),
                pendingCount = 42,
                pendingSourceIds = listOf("audio"),
            )
        }

        try {
            application.refreshWidgetModel(container)
            val model = application.intakeModel()
            val notification = ObserverNotification.ongoing(context, decorate = true)

            val title = notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
            val text = notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()

            assertEquals(model.stateWord, text)
            assertFalse(text.contains(syncText))
            assertFalse(title.contains(syncText))
        } finally {
            PhoneStatusSupplier.override = null
        }
    }

    @Test
    fun widgetSaysConnectedOnlyWhileTheForegroundServiceRuns() {
        // A visible start requires a visible capture owner, as in the stop test above.
        ActivityScenario.launch(app.solstone.observer.scaffold.ObserverActivity::class.java).use {
            val container = obtainObserverContainer()
            assertTrue(waitForRecovery(container))
            assertTrue(container.controller.onScannedPairLink(validDirectPairLink()) != null)
            PhoneStatusSupplier.override = {
                HarnessBacklogStatus(
                    plStatus = HarnessPlStatus.Reachable(200),
                    pendingCount = 0,
                    pendingSourceIds = emptyList(),
                    connection = PresentedConnection.CONNECTED,
                )
            }
            try {
                assertNull(ObserverForegroundService.heldCaptureForegroundTypes)
                application.refreshWidgetModel(container)
                assertNull(application.widgetModel().syncText)

                container.controller.start()
                waitUntil("service held") { ObserverForegroundService.heldCaptureForegroundTypes != null }
                waitUntil("widget says connected") { application.widgetModel().syncText == "connected" }

                context.sendBroadcast(Intent(context, PhoneObserverStopReceiver::class.java))
                waitUntil("widget stops saying connected") { application.widgetModel().syncText == null }
            } finally {
                PhoneStatusSupplier.override = null
            }
        }
    }

    @Test
    fun startActionTargetsForegroundServiceWithIntakeStartAndNoSourceId() {
        val container = obtainObserverContainer()
        assertTrue(waitForRecovery(container))
        container.sources.setWish("audio", SourceWish.On)
        application.refreshWidgetModel(container)

        val notification = ObserverNotification.ongoing(context, decorate = true)
        val startAction = notification.actions.orEmpty().firstOrNull(::isStartAction)
        assertNotNull(startAction)
        val intent = actionIntent(startAction!!)
        if (intent != null) {
            assertTrue(intent.getBooleanExtra(ObserverForegroundService.EXTRA_INTAKE_START, false))
            assertFalse(intent.hasExtra(ObserverForegroundService.EXTRA_WIDGET_SOURCE_ID))
        }
    }

    private fun startFromNotification() {
        context.startForegroundService(ObserverForegroundService.intakeStartIntent(context))
    }

    private fun audioState() = application.runtime.containerIfInitialized?.sources?.snapshot()?.sources
        ?.single { it.sourceId == "audio" }?.state

    private fun assertRunsAsTheOwnerAsked() {
        waitUntil("the owner's stop cleared") { !OwnerStoppedStore(context).ownerStopped() }
        waitUntil("audio on") { audioState() == app.solstone.core.model.SourceState.ON }
        assertTrue(requireNotNull(application.runtime.containerIfInitialized).controller.desiredOn)
    }

    @Test
    fun startingFromTheNotificationUndoesTheOwnersStop() {
        ActivityScenario.launch(app.solstone.observer.scaffold.ObserverActivity::class.java).use {
            val container = obtainObserverContainer()
            assertTrue(waitForRecovery(container))
            container.sources.setWish("audio", SourceWish.On)
            assertTrue(container.controller.start())
            waitForForegroundServiceEntered()
            context.sendBroadcast(Intent(context, PhoneObserverStopReceiver::class.java))
            waitUntil("the owner's stop") { OwnerStoppedStore(context).ownerStopped() && !container.controller.desiredOn }
            waitForForegroundServiceStopped()
            assertEquals(app.solstone.core.model.SourceState.PAUSED, audioState())

            startFromNotification()
            assertRunsAsTheOwnerAsked()
        }
    }

    @Test
    fun startingFromTheNotificationWorksBeforeAnythingElseHasOpened() {
        // With no choice saved, location's permission turns it on while the app sets up, after the service has
        // started for the microphone alone. That mustn't keep audio from starting.
        for (saved in listOf(mapOf("audio" to SourceWish.On, "location" to SourceWish.Off), mapOf("audio" to SourceWish.On))) {
            resetObserverRuntime()
            waitForForegroundServiceStopped()
            resetPersistence(context)
            FileSourceWishStore(context.filesDir.resolve("source-wishes")).saveAll(saved)
            assertTrue(OwnerStoppedStore(context).recordStopped())
            assertNull(application.runtime.containerIfInitialized)

            startFromNotification()
            assertRunsAsTheOwnerAsked()
        }
    }

    /** Obsidian runs without the observer, so there is nothing to start, but the owner has still asked. */
    @Test
    fun startingFromTheNotificationUndoesTheStopWhenNothingNeedsTheObserver() {
        FileSourceWishStore(context.filesDir.resolve("source-wishes"))
            .saveAll(mapOf("audio" to SourceWish.Off, "location" to SourceWish.Off, "obsidian" to SourceWish.On))
        assertTrue(OwnerStoppedStore(context).recordStopped())
        // As when the app has been closed since: nothing is set up yet, and only this start can do it.
        assertNull(application.runtime.containerIfInitialized)
        PhoneWidgetStartOutcomeStore(context).recordRefusal(app.solstone.core.model.ReasonCode.PERMISSION_REVOKED)
        ObserverNotification.startAction = null

        startFromNotification()
        waitUntil("the owner's stop cleared") { !OwnerStoppedStore(context).ownerStopped() }
        waitUntil("the app set up") { application.runtime.containerIfInitialized != null }
        waitUntil("the sources read") { ObserverNotification.startAction != null }
        assertNotEquals(STATUS_UNAVAILABLE, application.intakeModel().stateWord)
        waitForForegroundServiceStopped()
        val controller = requireNotNull(application.runtime.containerIfInitialized).controller
        assertFalse(controller.desiredOn)
        assertFalse(controller.lastStartRefused)
    }

    @Test
    fun aRefusedNotificationStartShowsOnTheWidget() {
        val container = obtainObserverContainer()
        assertTrue(waitForRecovery(container))
        container.sources.setWish("audio", SourceWish.On)
        ObserverForegroundService.dispatchStartRefused(null, true, app.solstone.core.model.ReasonCode.FOREGROUND_START_NOT_ALLOWED)
        assertTrue(container.controller.lastStartRefused)
        assertFalse(container.controller.desiredOn)
        // The widget keeps its own copy, for when the app isn't running to say why.
        assertEquals(
            app.solstone.observer.formfactor.phone.PhoneWidgetStartOutcome.Refused(app.solstone.core.model.ReasonCode.FOREGROUND_START_NOT_ALLOWED),
            PhoneWidgetStartOutcomeStore(context).read(),
        )
        waitUntil("the widget says why") {
            application.widgetModel().reason == app.solstone.core.model.ReasonCode.FOREGROUND_START_NOT_ALLOWED
        }
    }

    @Test
    fun aRefusedStartIsForgottenOnceTheObserverRuns() {
        ActivityScenario.launch(app.solstone.observer.scaffold.ObserverActivity::class.java).use {
            val container = obtainObserverContainer()
            assertTrue(waitForRecovery(container))
            // Not audio, whose own start forgets it too.
            container.sources.setWish("audio", SourceWish.Off)
            container.sources.setWish("location", SourceWish.On)
            val outcomes = PhoneWidgetStartOutcomeStore(context)
            outcomes.recordRefusal(app.solstone.core.model.ReasonCode.PERMISSION_REVOKED)

            assertTrue(container.controller.start())
            waitUntil("the refusal forgotten") {
                outcomes.read() == app.solstone.observer.formfactor.phone.PhoneWidgetStartOutcome.None
            }
            assertEquals(setOf(app.solstone.platform.fgs.CaptureForegroundType.LOCATION), ObserverForegroundService.heldCaptureForegroundTypes)
        }
    }

    @Test
    fun aRefusedNotificationStartSaysWhyBeforeAnythingElseHasOpened() {
        FileSourceWishStore(context.filesDir.resolve("source-wishes")).saveAll(mapOf("audio" to SourceWish.On))
        assertNull(application.runtime.containerIfInitialized)
        ObserverNotification.startAction = null

        ObserverForegroundService.dispatchStartRefused(null, true, app.solstone.core.model.ReasonCode.PERMISSION_REVOKED)
        waitUntil("the sources read") { ObserverNotification.startAction != null }
        assertTrue(requireNotNull(application.runtime.containerIfInitialized).controller.lastStartRefused)
        assertNotEquals(STATUS_UNAVAILABLE, application.intakeModel().stateWord)
    }

    @Test
    fun startActionOmittedWhenNoSourcesWishOn() {
        val container = obtainObserverContainer()
        assertTrue(waitForRecovery(container))
        container.sources.snapshot().sources.forEach {
            container.sources.setWish(it.sourceId, SourceWish.Off)
        }
        application.refreshWidgetModel(container)
        val notification = ObserverNotification.ongoing(context, decorate = true)
        val actions = notification.actions.orEmpty()
        assertFalse(actions.any(::isStartAction))
    }

    @Test
    fun notification101NotPostedWhenFgsDownEvenWithDesiredOn() {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.cancel(ObserverNotification.SERVICE_NOTIFICATION_ID)
        ObserverForegroundService.heldCaptureForegroundTypes = null

        ObserverForegroundService.refreshOngoingNotification(context, needsAttention = false)
        val serviceNotif = manager.activeNotifications.firstOrNull { it.id == ObserverNotification.SERVICE_NOTIFICATION_ID }
        assertNull(serviceNotif)
    }

    @Test
    fun stoppedNotification102NotPostedWhenAudioStopsWhileAnotherSourceIsOn() {
        ActivityScenario.launch(app.solstone.observer.scaffold.ObserverActivity::class.java).use {
            val manager = context.getSystemService(NotificationManager::class.java)
            val container = obtainObserverContainer()
            assertTrue(waitForRecovery(container))
            container.sources.setWish("audio", SourceWish.On)
            container.sources.setWish("location", SourceWish.On)
            assertTrue(container.controller.start())
            waitUntil("live audio and location before audio off") {
                serviceNotification() != null && ObserverForegroundService.heldCaptureForegroundTypes == setOf(
                    app.solstone.platform.fgs.CaptureForegroundType.MICROPHONE,
                    app.solstone.platform.fgs.CaptureForegroundType.LOCATION,
                )
            }
            manager.cancel(ObserverNotification.BOOT_NOTIFICATION_ID)
            waitUntil("inactive notification absent before audio off") {
                manager.activeNotifications.none { it.id == ObserverNotification.BOOT_NOTIFICATION_ID }
            }

            application.turnAudioOffFromWidget()
            assertTrue(container.awaitBackgroundIdle())
            assertTrue(awaitMainLooper())
            waitUntil("only location remains in the foreground mask") {
                ObserverForegroundService.heldCaptureForegroundTypes == setOf(app.solstone.platform.fgs.CaptureForegroundType.LOCATION)
            }
            val sources = container.sources.snapshot().sources
            assertEquals(SourceWish.Off, sources.single { it.sourceId == "audio" }.wish)
            assertEquals(SourceWish.On, sources.single { it.sourceId == "location" }.wish)
            assertEquals(app.solstone.core.model.SourceState.ON, sources.single { it.sourceId == "location" }.state)
            assertTrue(container.controller.desiredOn)
            assertNotNull(serviceNotification())
            assertNull(manager.activeNotifications.firstOrNull { it.id == ObserverNotification.BOOT_NOTIFICATION_ID })
        }
    }

    @Test
    fun contentIntentCarriesExpectedRouteExtraForAttentionSource() {
        val container = obtainObserverContainer()
        assertTrue(waitForRecovery(container))
        container.sources.setWish("location", SourceWish.On)
        container.sources.setWish("audio", SourceWish.Off)
        container.controller.ensureObserving()
        assertTrue(container.controller.lastStartRefused)
        application.refreshWidgetModel(container)

        val notification = ObserverNotification.ongoing(context, decorate = true)
        val contentIntent = notification.contentIntent
        assertNotNull(contentIntent)
        val intent = runCatching {
            val method = contentIntent.javaClass.getDeclaredMethod("getIntent")
            method.isAccessible = true
            method.invoke(contentIntent) as? Intent
        }.getOrNull()
        if (intent != null) {
            val routeExtra = intent.getStringExtra(EXTRA_PHONE_ROUTE)
            assertNotNull(routeExtra)
            assertTrue(routeExtra!!.startsWith("sd/"))
            assertEquals(PhoneRoute.SourceDetail("location"), decodePhoneRoute(routeExtra))
        } else {
            assertEquals(PhoneRoute.SourceDetail("location"), application.intakeModel().route)
        }
    }

    private fun isStopAction(action: Notification.Action): Boolean {
        val intent = actionIntent(action)
        if (intent != null) {
            return intent.component?.className == PhoneObserverStopReceiver::class.java.name
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return action.actionIntent?.isBroadcast == true
        }
        return false
    }

    private fun isStartAction(action: Notification.Action): Boolean {
        val intent = actionIntent(action)
        if (intent != null) {
            return intent.component?.className == ObserverForegroundService::class.java.name
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return action.actionIntent?.isForegroundService == true
        }
        return false
    }

    private fun actionIntent(action: Notification.Action): Intent? {
        val pendingIntent = action.actionIntent ?: return null
        return runCatching {
            val method = pendingIntent.javaClass.getDeclaredMethod("getIntent")
            method.isAccessible = true
            method.invoke(pendingIntent) as? Intent
        }.getOrNull()
    }

    private fun awaitMainLooper(): Boolean {
        val done = java.util.concurrent.CountDownLatch(1)
        val queued = Handler(Looper.getMainLooper()).post { done.countDown() }
        if (!queued) return false
        return done.await(10_000L, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    private fun serviceNotification(): android.service.notification.StatusBarNotification? {
        val manager = context.getSystemService(NotificationManager::class.java)
        return manager.activeNotifications.firstOrNull { it.id == ObserverNotification.SERVICE_NOTIFICATION_ID }
    }
}
