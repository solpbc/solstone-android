// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.Manifest
import android.app.Activity
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.assertIsEnabled
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import app.solstone.core.identity.ClientCredential
import app.solstone.core.identity.GraphMutationResult
import app.solstone.core.identity.JournalConfirmationPolicy
import app.solstone.core.identity.JournalMark
import app.solstone.core.identity.JournalMarkIcon
import app.solstone.core.identity.JournalMarkRecord
import app.solstone.core.identity.PairingGraphSnapshot
import app.solstone.platform.work.SyncStores
import app.solstone.core.model.IdentityState
import app.solstone.core.model.PairedHome
import app.solstone.core.pl.browser.JournalBrowserLifecycleListener
import app.solstone.core.pl.browser.JournalBrowserOrigin
import app.solstone.observer.scaffold.ObserverActivity
import app.solstone.platform.fgs.ObserverForegroundService
import app.solstone.platform.fgs.ObserverNotification
import app.solstone.platform.work.syncStores
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class PhoneConfirmationShellTest {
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

    private fun cleanupForegroundServiceAndNotifications() {
        ObserverForegroundService.stop(context)
        waitUntil("foreground service stopped", timeoutMs = 5000L) {
            ObserverForegroundService.heldCaptureForegroundTypes == null
        }
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        manager?.cancel(ObserverNotification.SERVICE_NOTIFICATION_ID)
        manager?.cancel(ObserverNotification.BOOT_NOTIFICATION_ID)
    }

    @Before
    fun setUp() {
        resetObserverRuntime()
        resetPersistence(context)
        cleanupForegroundServiceAndNotifications()
        PhoneShellActivity.promptedConfirmationThisProcess = false
        assertTrue(syncStores(context).publisher.forget() is GraphMutationResult.Cleared)
        syncStores(context).journalConfirmationStore.settle()
    }

    @After
    fun tearDown() {
        resetObserverRuntime()
        cleanupForegroundServiceAndNotifications()
        PhoneJournalTestHooks.reset()
        PhoneShellActivity.promptedConfirmationThisProcess = false
        assertTrue(syncStores(context).publisher.forget() is GraphMutationResult.Cleared)
        syncStores(context).journalConfirmationStore.settle()
    }

    @Test
    fun confirmationPolicyConsultsIsTrue() {
        assertTrue(JournalConfirmationPolicy.consults)
    }

    @Test
    fun unconfirmedPairingPromptsCurrentShellAndFlowCompletes() {
        val container = obtainObserverContainer()
        assertTrue(waitForRecovery(container))
        val stores = syncStores(context)
        val publisher = stores.publisher
        val confirmStore = stores.journalConfirmationStore

        publisher.forget()

        val home = PairedHome(
            instanceId = "home-held",
            homeLabel = "Home",
            relayOrigin = "https://127.0.0.1:1",
            caChainFingerprint = "sha256:ca-1",
            clientCertFingerprint = "sha256:held-shell",
            observerHandle = "obs",
            deviceToken = "token-1",
            expiresAt = "2030-01-01T00:00:00Z",
            state = IdentityState.PAIRED,
        )
        val cred = ClientCredential(
            privateKeyPem = "-----BEGIN PRIVATE KEY-----\nkey\n-----END PRIVATE KEY-----\n",
            clientCertPem = "-----BEGIN CERTIFICATE-----\ncert\n-----END CERTIFICATE-----\n",
            caChainPem = listOf("-----BEGIN CERTIFICATE-----\nca\n-----END CERTIFICATE-----\n"),
        )
        val installResult = publisher.installOrReplace(home, cred, null, false)
        assertTrue(installResult is GraphMutationResult.Applied)
        seedMark(stores)

        confirmStore.confirm("sha256:not-this")
        PhoneShellActivity.promptedConfirmationThisProcess = false

        val sessionCalls = AtomicInteger(0)
        PhoneJournalTestHooks.sessionOverride = {
            sessionCalls.incrementAndGet()
            FakeJournalSheetSession("http://127.0.0.1:8080/")
        }

        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val monitor = instrumentation.addMonitor(ObserverActivity::class.java.name, null, false)
        try {
            ActivityScenario.launch(PhoneShellActivity::class.java).use { scenario ->
                val observerActivity = instrumentation.waitForMonitorWithTimeout(monitor, 1000) as? ObserverActivity
                assertNull("ObserverActivity must not be started", observerActivity)
                assertEquals(0, monitor.hits)

                assertEquals(0, sessionCalls.get())
                composeRule.onNodeWithTag("journalSheetClose").assertDoesNotExist()

                scenario.onActivity { shell ->
                    val shellLabels = buttonLabels(shell)
                    MENU_ONLY_CONTROLS.forEach {
                        assertFalse("Shell must not show operator control $it; saw $shellLabels", shellLabels.contains(it))
                    }
                }

                val hitsBeforeRecreate = monitor.hits
                scenario.recreate()
                instrumentation.waitForIdleSync()
                assertEquals("Recreate must not start another ObserverActivity", hitsBeforeRecreate, monitor.hits)
            }
        } finally {
            instrumentation.removeMonitor(monitor)
        }

        // Close that scenario, set prompt flag false, launch shell again
        PhoneShellActivity.promptedConfirmationThisProcess = false
        val monitor2 = instrumentation.addMonitor(ObserverActivity::class.java.name, null, false)
        try {
            ActivityScenario.launch(PhoneShellActivity::class.java).use { scenario ->
                val observerActivity2 = instrumentation.waitForMonitorWithTimeout(monitor2, 1000) as? ObserverActivity
                assertNull("ObserverActivity must not be started on fresh launch", observerActivity2)
                assertEquals(0, monitor2.hits)

                composeRule.onNodeWithText("yes, this is my journal")
                    .performScrollTo().assertIsEnabled().performClick()
                composeRule.waitUntil(10_000) {
                    composeRule.onAllNodesWithTag("journalMarkPill").fetchSemanticsNodes().isNotEmpty()
                }

                val hitsBeforeRecreate = monitor2.hits
                scenario.recreate()
                instrumentation.waitForIdleSync()
                assertEquals("Recreate after confirm must not start another ObserverActivity", hitsBeforeRecreate, monitor2.hits)

                assertEquals(0, sessionCalls.get())
                composeRule.onNodeWithTag("journalSheetClose").assertDoesNotExist()

                val hitsBeforeClick = monitor2.hits
                composeRule.onNodeWithTag("journalMarkPill").performClick()
                composeRule.waitUntil(10_000) {
                    sessionCalls.get() > 0
                }
                composeRule.onNodeWithTag("journalSheetClose").assertExists()
                assertEquals("Pill click must not start another ObserverActivity", hitsBeforeClick, monitor2.hits)
            }
        } finally {
            instrumentation.removeMonitor(monitor2)
        }
    }

    @Test
    fun pillClickWhileHeldReopensCurrentConfirmationAndKeepsJournalSheetClosed() {
        val container = obtainObserverContainer()
        assertTrue(waitForRecovery(container))
        val stores = syncStores(context)
        val publisher = stores.publisher
        val confirmStore = stores.journalConfirmationStore

        publisher.forget()

        val home = PairedHome(
            instanceId = "home-held-pill",
            homeLabel = "Home",
            relayOrigin = "https://127.0.0.1:1",
            caChainFingerprint = "sha256:ca-1",
            clientCertFingerprint = "sha256:held-shell-pill",
            observerHandle = "obs",
            deviceToken = "token-1",
            expiresAt = "2030-01-01T00:00:00Z",
            state = IdentityState.PAIRED,
        )
        val cred = ClientCredential(
            privateKeyPem = "-----BEGIN PRIVATE KEY-----\nkey\n-----END PRIVATE KEY-----\n",
            clientCertPem = "-----BEGIN CERTIFICATE-----\ncert\n-----END CERTIFICATE-----\n",
            caChainPem = listOf("-----BEGIN CERTIFICATE-----\nca\n-----END CERTIFICATE-----\n"),
        )
        val installResult = publisher.installOrReplace(home, cred, null, false)
        assertTrue(installResult is GraphMutationResult.Applied)
        seedMark(stores)

        confirmStore.confirm("sha256:not-this")
        PhoneShellActivity.promptedConfirmationThisProcess = true

        val sessionCalls = AtomicInteger(0)
        PhoneJournalTestHooks.sessionOverride = {
            sessionCalls.incrementAndGet()
            FakeJournalSheetSession("http://127.0.0.1:8080/")
        }

        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val monitor = instrumentation.addMonitor(ObserverActivity::class.java.name, null, false)
        try {
            ActivityScenario.launch(PhoneShellActivity::class.java).use { scenario ->
                composeRule.onNodeWithText("yes, this is my journal").assertExists()
                scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
                composeRule.onNodeWithTag("journalMarkPill").performClick()
                composeRule.onNodeWithText("yes, this is my journal").assertExists()
                val startedActivity = instrumentation.waitForMonitorWithTimeout(monitor, 1000) as? ObserverActivity
                assertNull("ObserverActivity must not be started on pill click while held", startedActivity)
                assertEquals(0, monitor.hits)

                assertEquals(0, sessionCalls.get())
                composeRule.onNodeWithTag("journalSheetClose").assertDoesNotExist()
            }
        } finally {
            instrumentation.removeMonitor(monitor)
        }
    }

    private fun seedMark(stores: SyncStores) {
        val pairing = (stores.publisher.currentSnapshot() as PairingGraphSnapshot.Committed).pairing
        val mark = JournalMark(
            JournalMarkIcon("piano", "<path d=\"M18.5 3H5.5\"/>", "blue", "#3b82f6", 45),
            JournalMarkIcon("key", "<circle cx=\"7.5\" cy=\"15.5\" r=\"5.5\"/>", "purple", "#a855f7", 0),
            listOf("liquefy", "smock"),
        )
        stores.journalMarkStore.save(JournalMarkRecord(pairing.instanceId, mark, pairing, derived = true))
        stores.journalIdentityCoordinator.onPairingChanged()
    }

    private fun buttonLabels(activity: Activity): List<String> =
        buildList { collectButtons(activity.findViewById(android.R.id.content), this) }

    private fun collectButtons(view: View, into: MutableList<String>) {
        if (view is Button) into += view.text.toString()
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) collectButtons(view.getChildAt(i), into)
        }
    }

    private class FakeJournalSheetSession(
        private val originUrl: String = "http://127.0.0.1:8080/",
    ) : JournalSheetSession {
        override fun addLifecycleListener(listener: JournalBrowserLifecycleListener) {}
        override fun removeLifecycleListener(listener: JournalBrowserLifecycleListener) {}
        override fun start(): JournalBrowserOrigin = JournalBrowserOrigin(originUrl)
        override fun stop() {}
    }

    private companion object {
        val MENU_ONLY_CONTROLS = listOf(
            "Permissions",
            "PL status probe",
            "Start/stop intake",
            "Status + queue/sync",
            "Evidence + export",
        )
    }
}
