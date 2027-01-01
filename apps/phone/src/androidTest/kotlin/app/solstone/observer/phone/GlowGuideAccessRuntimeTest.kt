// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.Manifest
import android.app.Activity
import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.solstone.core.observer.GlowResult
import app.solstone.core.observer.glowCameraLayout
import app.solstone.core.pl.HttpResponse
import app.solstone.core.pl.PlHttpClient
import app.solstone.core.pl.toJson
import app.solstone.observer.formfactor.phone.PhoneGlowBinding
import app.solstone.platform.work.syncStores
import app.solstone.testing.JournalLoopbackStandIn
import java.util.Base64
import java.util.Collections
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Verifies the live `glowBinding` -> `GlowGuideHost` seam across microphone and camera access
 * states, disclosed camera intent extras, and `ON_RESUME` updates while the guide is open.
 */
@RunWith(AndroidJUnit4::class)
class GlowGuideAccessRuntimeTest {
    @get:Rule
    val ui = createAndroidComposeRule<ComponentActivity>()

    private val app get() = ApplicationProvider.getApplicationContext<PhoneApplication>()
    private val preferences get() = app.getSharedPreferences(GLOW_PREFERENCES, Context.MODE_PRIVATE)
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private var standIn: JournalLoopbackStandIn? = null
    private var priorAnimatorScale: String? = null
    private var changedAnimatorScale = false

    @Before
    fun setUp() {
        assumeTrue(BuildConfig.GLOW && Build.VERSION.SDK_INT >= 30)
        GLOW_PERMISSIONS.forEach { assertFalse("another test in this run allowed $it", app.granted(it)) }
        val before = Settings.Global.getString(app.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE)
        priorAnimatorScale = if (before.isNullOrBlank() || before == "null") "0" else before
        setAnimatorDurationScale("0")
        changedAnimatorScale = true
        waitUntil("reduced motion scale for deterministic Compose idle") {
            Settings.Global.getFloat(app.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
        }
        resetGlowState()
        resetObserverRuntime()
        resetPersistence(app)
        NotificationPromptStore(app).recordAsked()
        standIn = JournalLoopbackStandIn()
    }

    @After
    fun tearDown() {
        if (changedAnimatorScale) {
            setAnimatorDurationScale(priorAnimatorScale ?: "0")
            changedAnimatorScale = false
        }
        runCatching { syncStores(app).journalConfirmationStore.settle() }
        runCatching { syncStores(app).publisher.forget() }
        standIn?.close()
        standIn = null
        resetObserverRuntime()
        resetPersistence(app)
        resetGlowState()
    }

    @Test
    fun neverAskedShowsDefaultLeadActiveCameraTilesAndDisclosesLayout() {
        val expectedLayout = expectedDefaultCameraLayout()
        assertNotEquals("emulator needs at least one camera lens for active-camera check", "off", expectedLayout)

        val launched = Collections.synchronizedList(mutableListOf<Intent>())
        withGlowLaunchMonitor(launched) {
            mountAndOpenFirstUseGuide()
            val expectedLead = glowText(glowGuideLeadKey(glowGuideCamera(expectedLayout)))
            ui.onNodeWithText(expectedLead).assertIsDisplayed()
            ui.onNodeWithText(glowText("guide.tile.camera.switch.title")).performScrollTo().assertIsDisplayed()
            ui.onNodeWithText(glowText("guide.tile.camera.on.title")).assertDoesNotExist()

            ui.onNodeWithText(glowText(GLOW_GUIDE_CTA_KEY)).performClick()
            waitUntil("glow activity launch after accepting guide") { launched.isNotEmpty() }
            assertEquals(expectedLayout, launched.single().getStringExtra("disclosedCamera"))
        }
    }

    @Test
    fun cameraDeniedByGlowShowsCamerasOffLeadAndDisclosesOff() {
        assertNotEquals("off", expectedDefaultCameraLayout())
        assertTrue(preferences.edit().putBoolean(GLOW_PREF_REQUESTED_CAMERA, true).commit())

        val launched = Collections.synchronizedList(mutableListOf<Intent>())
        withGlowLaunchMonitor(launched) {
            mountAndOpenFirstUseGuide()
            val expectedLead = glowText("guide.mobile.body.cameras.off") + "\n" + glowText("settings.cameras.denied")
            ui.onNodeWithText(expectedLead).assertIsDisplayed()
            ui.onNodeWithText(glowText("guide.tile.camera.on.title")).performScrollTo().assertIsDisplayed()
            ui.onNodeWithText(glowText("guide.tile.camera.switch.title")).assertDoesNotExist()
            ui.onNodeWithText(glowText("guide.footer.cameras.off")).assertDoesNotExist()

            ui.onNodeWithText(glowText(GLOW_GUIDE_CTA_KEY)).performClick()
            waitUntil("glow activity launch after camera-denied guide") { launched.isNotEmpty() }
            assertEquals("off", launched.single().getStringExtra("disclosedCamera"))
        }
    }

    @Test
    fun microphoneDeniedWithCameraOnShowsMicDeniedLeadAndActiveCameraTiles() {
        val expectedLayout = expectedDefaultCameraLayout()
        assertNotEquals("off", expectedLayout)
        assertTrue(preferences.edit().putBoolean(GLOW_PREF_REQUESTED_MIC, true).commit())

        val launched = Collections.synchronizedList(mutableListOf<Intent>())
        withGlowLaunchMonitor(launched) {
            mountAndOpenFirstUseGuide()
            ui.onNodeWithText(glowText("guide.mobile.body.micdenied")).assertIsDisplayed()
            ui.onNodeWithText(glowText("guide.tile.camera.switch.title")).performScrollTo().assertIsDisplayed()
            ui.onNodeWithText(glowText("guide.tile.camera.on.title")).assertDoesNotExist()

            ui.onNodeWithText(glowText(GLOW_GUIDE_CTA_KEY)).performClick()
            waitUntil("glow activity launch after mic-denied guide") { launched.isNotEmpty() }
            assertEquals(expectedLayout, launched.single().getStringExtra("disclosedCamera"))
        }
    }

    @Test
    fun microphoneDeniedWithCameraSettingOffShowsMicDeniedCamerasOffLead() {
        assertTrue(
            preferences.edit()
                .putBoolean(GLOW_PREF_REQUESTED_MIC, true)
                .putString("camera", "off")
                .commit(),
        )

        mountAndOpenFirstUseGuide()
        ui.onNodeWithText(glowText("guide.mobile.body.micdeniedcamerasoff")).assertIsDisplayed()
        ui.onNodeWithText(glowText("guide.tile.camera.on.title")).performScrollTo().assertIsDisplayed()
        ui.onNodeWithText(glowText("guide.tile.camera.switch.title")).assertDoesNotExist()
        ui.onNodeWithText(glowText("guide.footer.cameras.off")).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun bothDeniedOutsideGlowShowsTypingOnlyLeadAndCamerasOffTiles() {
        assertNotEquals("off", expectedDefaultCameraLayout())
        val captureRequests = CapturePermissionRequestStore(app)
        captureRequests.recordRequested("audio")
        captureRequests.recordRequested("camera")

        val launched = Collections.synchronizedList(mutableListOf<Intent>())
        withGlowLaunchMonitor(launched) {
            mountAndOpenFirstUseGuide()
            ui.onNodeWithText(glowText("guide.mobile.body.typingonly")).assertIsDisplayed()
            ui.onNodeWithText(glowText("guide.tile.camera.on.title")).performScrollTo().assertIsDisplayed()
            ui.onNodeWithText(glowText("guide.tile.camera.switch.title")).assertDoesNotExist()
            ui.onNodeWithText(glowText("guide.footer.cameras.off")).assertDoesNotExist()

            ui.onNodeWithText(glowText(GLOW_GUIDE_CTA_KEY)).performClick()
            waitUntil("glow activity launch after typing-only guide") { launched.isNotEmpty() }
            assertEquals("off", launched.single().getStringExtra("disclosedCamera"))
        }
    }

    @Test
    fun resumeRefreshesGuideAccessAndTilesWhileGuideIsOpen() {
        val expectedLayout = expectedDefaultCameraLayout()
        assertNotEquals("off", expectedLayout)
        val defaultLead = glowText(glowGuideLeadKey(glowGuideCamera(expectedLayout)))
        val cameraDeniedLead = glowText("guide.mobile.body.cameras.off") + "\n" + glowText("settings.cameras.denied")

        mountAndOpenFirstUseGuide()
        ui.onNodeWithText(defaultLead).assertIsDisplayed()
        ui.onNodeWithText(glowText("guide.tile.camera.switch.title")).performScrollTo().assertIsDisplayed()

        // Pause -> flip camera denied -> resume: guide recomputes access and swaps to 4-tile cameras-off.
        ui.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        assertTrue(preferences.edit().putBoolean(GLOW_PREF_REQUESTED_CAMERA, true).commit())
        ui.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        ui.waitForIdle()

        ui.onNodeWithText(cameraDeniedLead).assertIsDisplayed()
        ui.onNodeWithText(glowText("guide.tile.camera.on.title")).performScrollTo().assertIsDisplayed()
        ui.onNodeWithText(glowText("guide.tile.camera.switch.title")).assertDoesNotExist()

        // Pause -> clear camera denied -> resume: guide returns to active-camera lead and 6-tile grid.
        ui.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        assertTrue(preferences.edit().remove(GLOW_PREF_REQUESTED_CAMERA).commit())
        ui.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        ui.waitForIdle()

        ui.onNodeWithText(defaultLead).assertIsDisplayed()
        ui.onNodeWithText(glowText("guide.tile.camera.switch.title")).performScrollTo().assertIsDisplayed()
        ui.onNodeWithText(glowText("guide.tile.camera.on.title")).assertDoesNotExist()
    }

    @Test
    fun resumeUpdatesCamerasOffFooterWhenSettingIsOffAndCameraDenialFlips() {
        assertTrue(preferences.edit().putString("camera", "off").commit())
        val settingOffLead = glowText("guide.mobile.body.cameras.off")
        val cameraDeniedLead = settingOffLead + "\n" + glowText("settings.cameras.denied")

        mountAndOpenFirstUseGuide()
        ui.onNodeWithText(settingOffLead).assertIsDisplayed()
        ui.onNodeWithText(glowText("guide.footer.cameras.off")).performScrollTo().assertIsDisplayed()

        // Flip cameraDenied true on ON_RESUME while effectiveCamera remains OFF: footer line disappears.
        ui.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        assertTrue(preferences.edit().putBoolean(GLOW_PREF_REQUESTED_CAMERA, true).commit())
        ui.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        ui.waitForIdle()

        ui.onNodeWithText(cameraDeniedLead).assertIsDisplayed()
        ui.onNodeWithText(glowText("guide.footer.cameras.off")).assertDoesNotExist()

        // Restore (clear denial) on ON_RESUME while setting stays OFF: footer line returns.
        ui.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        assertTrue(preferences.edit().remove(GLOW_PREF_REQUESTED_CAMERA).commit())
        ui.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        ui.waitForIdle()

        ui.onNodeWithText(settingOffLead).assertIsDisplayed()
        ui.onNodeWithText(glowText("guide.footer.cameras.off")).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun settingsChoicesAndReplayPreviewRefreshAcrossRevocationAndRestoration() {
        val expectedLayout = expectedDefaultCameraLayout()
        assertNotEquals("off", expectedLayout)
        val defaultLead = glowText(glowGuideLeadKey(glowGuideCamera(expectedLayout)))
        assertTrue(
            preferences.edit()
                .putBoolean(GLOW_PREF_REQUESTED_MIC, true)
                .putBoolean(GLOW_PREF_REQUESTED_CAMERA, true)
                .commit(),
        )
        var micGranted = false
        var cameraGranted = false
        val permissionProvider: (String) -> Boolean = { permission ->
            when (permission) {
                Manifest.permission.RECORD_AUDIO -> micGranted
                Manifest.permission.CAMERA -> cameraGranted
                else -> false
            }
        }

        val launched = Collections.synchronizedList(mutableListOf<Intent>())
        withGlowLaunchMonitor(launched) {
            val peer = mountBinding(permissionGranted = permissionProvider) { binding ->
                binding.settings()
            }

            // GlowChoices shows both denied rows before restoration.
            ui.onNodeWithText(glowText("settings.mic.denied")).performScrollTo().assertIsDisplayed()
            ui.onNodeWithText(glowText("settings.cameras.denied")).performScrollTo().assertIsDisplayed()

            // Restore both permissions across ON_RESUME: GlowChoices drops both denied rows.
            ui.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
            micGranted = true
            cameraGranted = true
            ui.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            ui.waitForIdle()

            ui.onNodeWithText(glowText("settings.mic.denied")).assertDoesNotExist()
            ui.onNodeWithText(glowText("settings.cameras.denied")).assertDoesNotExist()

            // Open Settings replay guide (Preview): starts with active lead and 6-tile grid.
            ui.onNodeWithText(glowText("settings.guide.button")).performScrollTo().performClick()
            ui.waitForIdle()
            ui.onNodeWithText(defaultLead).assertIsDisplayed()
            ui.onNodeWithText(glowText("guide.tile.camera.switch.title")).performScrollTo().assertIsDisplayed()

            // Revoke both across ON_RESUME while Preview is open: swaps to typing-only and 2-line footer.
            ui.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
            micGranted = false
            cameraGranted = false
            ui.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            ui.waitForIdle()

            ui.onNodeWithText(glowText("guide.mobile.body.typingonly")).assertIsDisplayed()
            ui.onNodeWithText(glowText("guide.tile.camera.on.title")).performScrollTo().assertIsDisplayed()
            ui.onNodeWithText(glowText("guide.footer.cameras.off")).assertDoesNotExist()

            // Tapping got it on Preview dismisses back to Settings without acknowledging first-use or launching GlowActivity.
            ui.onAllNodesWithText(glowText(GLOW_GUIDE_CTA_KEY)).onLast().performClick()
            ui.waitForIdle()
            ui.onNodeWithText(glowText("guide.mobile.body.typingonly")).assertDoesNotExist()
            assertFalse(app.glow.guided(peer))
            assertTrue(launched.isEmpty())
            ui.onNodeWithText(glowText("settings.mic.denied")).performScrollTo().assertIsDisplayed()
            ui.onNodeWithText(glowText("settings.cameras.denied")).performScrollTo().assertIsDisplayed()
        }
    }

    private val testLenses: Pair<Set<String>, Boolean> = setOf("front", "rear") to true

    private fun expectedDefaultCameraLayout(): String =
        glowCameraLayout(preferences.getString("camera", null), testLenses.first, testLenses.second)

    private fun mountAndOpenFirstUseGuide() {
        mountBinding { binding ->
            checkNotNull(binding.open) {
                "glowBinding did not expose open callback (peer=${app.glow.peer.value}, supported=${app.glow.supported.value}, ready=${app.glow.ready.value})"
            }.invoke()
        }
    }

    private fun mountBinding(
        permissionGranted: ((String) -> Boolean)? = null,
        onMounted: (PhoneGlowBinding) -> Unit,
    ): String {
        val pairing = installTestPairing(app, checkNotNull(standIn))
        syncStores(app).journalConfirmationStore.confirm(pairing.clientCertFingerprint)
        quiesceWorkAndSyncDrainGate(app)
        app.glow.io.submit {}.get(10, TimeUnit.SECONDS)
        syncGlowFixture(pairing.clientCertFingerprint)
        app.glow.peer.value = pairing.clientCertFingerprint
        app.glow.settled.value = true

        var binding: PhoneGlowBinding? = null
        ui.setContent {
            binding = glowBinding(
                activity = ui.activity,
                platformAdmits = { _, _ -> true },
                cameraLenses = { testLenses },
                permissionGranted = permissionGranted ?: ui.activity::granted,
            )
        }
        ui.waitForIdle()
        ui.runOnIdle {
            onMounted(
                checkNotNull(binding) {
                    "glowBinding returned null (peer=${app.glow.peer.value}, supported=${app.glow.supported.value}, ready=${app.glow.ready.value})"
                },
            )
        }
        ui.waitForIdle()
        return pairing.clientCertFingerprint
    }

    private fun syncGlowFixture(peer: String) {
        val assets = instrumentation.context.assets
        fun scene(name: String) = assets.open("$name.glow").use { Base64.getEncoder().encodeToString(it.readBytes()) }
        val bundle = toJson(mapOf("v" to 1, "stars" to scene("stars"), "garden" to scene("garden"), "words" to listOf("cedarproof")))
        val journal = object : PlHttpClient {
            override fun request(
                method: String,
                path: String,
                headers: Map<String, String>,
                body: ByteArray?,
                maxResponseBytes: Int,
            ): HttpResponse {
                val result = when (path) {
                    "/api/system/status" -> """{"capabilities":["glow"]}"""
                    "/app/devices/ingest/glow/bundle" -> bundle
                    else -> error("unexpected request $path")
                }
                return HttpResponse(200, emptyMap(), result.toByteArray())
            }
        }
        app.glow.delivery.pair(peer)
        assertEquals(GlowResult.CLEAN, app.glow.delivery.sync(journal, peer) { true })
        assertTrue(app.glow.supported.value)
        assertTrue(app.glow.ready.value)
    }

    private fun withGlowLaunchMonitor(
        launched: MutableList<Intent>,
        block: () -> Unit,
    ) {
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.component?.className == GlowActivity::class.java.name) {
                    launched.add(intent)
                    return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
                }
                return null
            }
        }
        instrumentation.addMonitor(monitor)
        try {
            block()
        } finally {
            instrumentation.removeMonitor(monitor)
        }
    }

    private fun setAnimatorDurationScale(value: String) {
        instrumentation.uiAutomation.executeShellCommand("settings put global animator_duration_scale $value").use { pfd ->
            java.io.FileInputStream(pfd.fileDescriptor).readBytes()
        }
    }

    private fun resetGlowState() {
        app.glow.delivery.pair(null)
        app.glow.peer.value = null
        app.glow.supported.value = false
        app.glow.ready.value = false
        app.glow.settled.value = false
        app.glow.openFailed.value = false
    }
}
