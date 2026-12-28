// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.Manifest
import android.content.Intent
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.w3c.dom.Element

class PhoneShortcutsTest {
    @Test
    fun parseShortcutDispatchRejectsHistoryNullAndUnknownActions() {
        assertEquals(
            ShortcutDispatch.Ignore,
            parseShortcutDispatch(
                action = ACTION_SHORTCUT_TOGGLE_AUDIO,
                flags = Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY,
                rawTriggerSource = TRIGGER_SOURCE_SHORTCUT,
                startTyping = false,
            ),
        )
        assertEquals(
            ShortcutDispatch.Ignore,
            parseShortcutDispatch(null, 0, TRIGGER_SOURCE_SHORTCUT, false),
        )
        assertEquals(
            ShortcutDispatch.Ignore,
            parseShortcutDispatch("android.intent.action.VIEW", 0, TRIGGER_SOURCE_SHORTCUT, false),
        )
    }

    @Test
    fun parseShortcutDispatchAllowlistsTriggerSource() {
        assertEquals(
            ShortcutDispatch.ToggleAudio(TRIGGER_SOURCE_TILE),
            parseShortcutDispatch(ACTION_SHORTCUT_TOGGLE_AUDIO, 0, TRIGGER_SOURCE_TILE, false),
        )
        assertEquals(
            ShortcutDispatch.OpenGlow(startTyping = true, source = TRIGGER_SOURCE_SHORTCUT),
            parseShortcutDispatch(ACTION_SHORTCUT_OPEN_GLOW, 0, TRIGGER_SOURCE_SHORTCUT, true),
        )
        assertEquals(
            ShortcutDispatch.OpenJournal(source = null),
            parseShortcutDispatch(ACTION_SHORTCUT_OPEN_JOURNAL, 0, "spoofed_caller", false),
        )
        assertEquals(
            ShortcutDispatch.StartAudioFromWidget,
            parseShortcutDispatch(ACTION_WIDGET_START_AUDIO, 0, null, false),
        )
    }

    @Test
    fun decideAudioToggleCoversAllBranches() {
        assertEquals(
            AudioToggleAction.OPEN_SHELL,
            decideAudioToggle(
                ageClosed = true,
                fgsLive = false,
                micHeld = false,
                audioWishOn = false,
                micGranted = true,
                isKeyguardLocked = false,
            ),
        )
        assertEquals(
            AudioToggleAction.STOP,
            decideAudioToggle(
                ageClosed = false,
                fgsLive = true,
                micHeld = true,
                audioWishOn = false,
                micGranted = false,
                isKeyguardLocked = true,
            ),
        )
        assertEquals(
            AudioToggleAction.STOP,
            decideAudioToggle(
                ageClosed = false,
                fgsLive = true,
                micHeld = false,
                audioWishOn = true,
                micGranted = true,
                isKeyguardLocked = false,
            ),
        )
        assertEquals(
            AudioToggleAction.NO_OP,
            decideAudioToggle(
                ageClosed = false,
                fgsLive = false,
                micHeld = false,
                audioWishOn = true,
                micGranted = true,
                isKeyguardLocked = true,
            ),
        )
        assertEquals(
            AudioToggleAction.OPEN_AUDIO_SOURCE,
            decideAudioToggle(
                ageClosed = false,
                fgsLive = false,
                micHeld = false,
                audioWishOn = false,
                micGranted = false,
                isKeyguardLocked = false,
            ),
        )
        assertEquals(
            AudioToggleAction.START,
            decideAudioToggle(
                ageClosed = false,
                fgsLive = false,
                micHeld = false,
                audioWishOn = true,
                micGranted = true,
                isKeyguardLocked = false,
            ),
        )
    }

    @Test
    fun decideAudioTilePresentationHonorsHonestStateAndAttention() {
        assertEquals(
            AudioTilePresentation(AudioTileVisualState.UNAVAILABLE, null),
            decideAudioTilePresentation(
                ageClosed = true,
                fgsLive = true,
                audioChecked = true,
                needsAttention = false,
                stateWord = "s_on",
                needsAttentionWord = "s_attn",
            ),
        )
        assertEquals(
            AudioTilePresentation(AudioTileVisualState.ACTIVE, "s_on"),
            decideAudioTilePresentation(
                ageClosed = false,
                fgsLive = true,
                audioChecked = true,
                needsAttention = false,
                stateWord = "s_on",
                needsAttentionWord = "s_attn",
            ),
        )
        assertEquals(
            AudioTilePresentation(AudioTileVisualState.INACTIVE, "s_attn"),
            decideAudioTilePresentation(
                ageClosed = false,
                fgsLive = true,
                audioChecked = true,
                needsAttention = true,
                stateWord = "s_on",
                needsAttentionWord = "s_attn",
            ),
        )
        assertEquals(
            AudioTilePresentation(AudioTileVisualState.INACTIVE, "s_paused"),
            decideAudioTilePresentation(
                ageClosed = false,
                fgsLive = true,
                audioChecked = false,
                needsAttention = false,
                stateWord = "s_paused",
                needsAttentionWord = "s_attn",
            ),
        )
        assertEquals(
            AudioTilePresentation(AudioTileVisualState.INACTIVE, "s_attn"),
            decideAudioTilePresentation(
                ageClosed = false,
                fgsLive = false,
                audioChecked = false,
                needsAttention = true,
                stateWord = "s_off",
                needsAttentionWord = "s_attn",
            ),
        )
    }

    @Test
    fun decideGlowShortcutSetBranchesOnBuildSdkWebViewAndAge() {
        assertEquals(
            GlowShortcutState.Disabled("android.shortcut.glow.unavailable"),
            decideGlowShortcutSet(buildEnabled = false, sdkInt = 36, platformAdmits = true, ageClosed = false),
        )
        assertEquals(
            GlowShortcutState.Disabled("android.shortcut.glow.unavailable"),
            decideGlowShortcutSet(buildEnabled = true, sdkInt = 36, platformAdmits = true, ageClosed = true),
        )
        assertEquals(
            GlowShortcutState.Disabled("android.glow.state.android.os.floor"),
            decideGlowShortcutSet(buildEnabled = true, sdkInt = 29, platformAdmits = false, ageClosed = false),
        )
        assertEquals(
            GlowShortcutState.Disabled("android.glow.state.android.webview.floor"),
            decideGlowShortcutSet(buildEnabled = true, sdkInt = 30, platformAdmits = false, ageClosed = false),
        )
        assertEquals(
            GlowShortcutState.Enabled,
            decideGlowShortcutSet(buildEnabled = true, sdkInt = 30, platformAdmits = true, ageClosed = false),
        )
    }

    @Test
    fun decideGlowPendingResolutionRespectsPrecedenceAndTyping() {
        assertEquals(
            PendingGlowAction.OpenJournalSetup,
            decideGlowPendingResolution(
                settled = true, ageClosed = false, platformAdmits = true, supported = false,
                ready = false, paired = false, guided = false, typing = false,
                blockedByPairingOrMark = false, expired = false,
            ),
        )
        assertEquals(
            PendingGlowAction.Clear,
            decideGlowPendingResolution(
                settled = false,
                ageClosed = true,
                platformAdmits = true,
                supported = true,
                ready = true,
                paired = true,
                guided = true,
                typing = true,
                blockedByPairingOrMark = true,
                expired = false,
            ),
        )
        assertEquals(
            PendingGlowAction.Clear,
            decideGlowPendingResolution(
                settled = false,
                ageClosed = false,
                platformAdmits = true,
                supported = true,
                ready = true,
                paired = true,
                guided = true,
                typing = false,
                blockedByPairingOrMark = false,
                expired = true,
            ),
        )
        assertEquals(
            PendingGlowAction.Wait,
            decideGlowPendingResolution(
                settled = false,
                ageClosed = false,
                platformAdmits = true,
                supported = false,
                ready = false,
                paired = false,
                guided = false,
                typing = false,
                blockedByPairingOrMark = false,
                expired = false,
            ),
        )
        assertEquals(
            PendingGlowAction.Wait,
            decideGlowPendingResolution(
                settled = true,
                ageClosed = false,
                platformAdmits = true,
                supported = true,
                ready = true,
                paired = true,
                guided = true,
                typing = false,
                blockedByPairingOrMark = true,
                expired = false,
            ),
        )
        assertEquals(
            PendingGlowAction.Clear,
            decideGlowPendingResolution(
                settled = true,
                ageClosed = false,
                platformAdmits = false,
                supported = false,
                ready = false,
                paired = false,
                guided = false,
                typing = false,
                blockedByPairingOrMark = false,
                expired = false,
            ),
        )
        assertEquals(
            PendingGlowAction.OpenGlowSettings,
            decideGlowPendingResolution(
                settled = true,
                ageClosed = false,
                platformAdmits = false,
                supported = false,
                ready = false,
                paired = true,
                guided = false,
                typing = false,
                blockedByPairingOrMark = false,
                expired = false,
            ),
        )
        assertEquals(
            PendingGlowAction.Clear,
            decideGlowPendingResolution(
                settled = true,
                ageClosed = false,
                platformAdmits = true,
                supported = false,
                ready = false,
                paired = true,
                guided = false,
                typing = false,
                blockedByPairingOrMark = false,
                expired = false,
            ),
        )
        assertEquals(
            PendingGlowAction.OpenGlowSettings,
            decideGlowPendingResolution(
                settled = true,
                ageClosed = false,
                platformAdmits = true,
                supported = true,
                ready = false,
                paired = true,
                guided = false,
                typing = false,
                blockedByPairingOrMark = false,
                expired = false,
            ),
        )
        assertEquals(
            PendingGlowAction.ShowFirstUseGuide(typing = true),
            decideGlowPendingResolution(
                settled = true,
                ageClosed = false,
                platformAdmits = true,
                supported = true,
                ready = true,
                paired = true,
                guided = false,
                typing = true,
                blockedByPairingOrMark = false,
                expired = false,
            ),
        )
        assertEquals(
            PendingGlowAction.ShowFirstUseGuide(typing = false),
            decideGlowPendingResolution(
                settled = true,
                ageClosed = false,
                platformAdmits = true,
                supported = true,
                ready = true,
                paired = true,
                guided = false,
                typing = false,
                blockedByPairingOrMark = false,
                expired = false,
            ),
        )
        assertEquals(
            PendingGlowAction.LaunchGlow(typing = true),
            decideGlowPendingResolution(
                settled = true,
                ageClosed = false,
                platformAdmits = true,
                supported = true,
                ready = true,
                paired = true,
                guided = true,
                typing = true,
                blockedByPairingOrMark = false,
                expired = false,
            ),
        )
        assertEquals(
            PendingGlowAction.LaunchGlow(typing = false),
            decideGlowPendingResolution(
                settled = true,
                ageClosed = false,
                platformAdmits = true,
                supported = true,
                ready = true,
                paired = true,
                guided = true,
                typing = false,
                blockedByPairingOrMark = false,
                expired = false,
            ),
        )
    }

    @Test
    fun clearPendingGlowMatchesIdAndWildcard() {
        val current = PendingShortcutGlow(id = 42L, typing = true, armedAtElapsedMs = 100L)
        assertEquals(current, clearPendingGlow(current, matchingId = 99L))
        assertNull(clearPendingGlow(current, matchingId = 42L))
        assertNull(clearPendingGlow(current, matchingId = null))
        assertNull(clearPendingGlow(null, matchingId = 42L))
    }

    @Test
    fun glowInitialPermissionsSkipMicOnTypingAndWriteOnlyRequestedFlags() {
        val typingPerms = decideInitialGlowPermissions(
            initialTyping = true,
            micGranted = false,
            micRequested = false,
            cameraGranted = false,
            cameraRequested = false,
        )
        assertEquals(listOf(Manifest.permission.CAMERA), typingPerms)
        val typingFlags = glowPermissionFlagsToWrite(typingPerms)
        assertFalse(typingFlags.writeMicRequested)
        assertTrue(typingFlags.writeCameraRequested)

        val voicePerms = decideInitialGlowPermissions(
            initialTyping = false,
            micGranted = false,
            micRequested = false,
            cameraGranted = false,
            cameraRequested = true,
        )
        assertEquals(listOf(Manifest.permission.RECORD_AUDIO), voicePerms)
        val voiceFlags = glowPermissionFlagsToWrite(voicePerms)
        assertTrue(voiceFlags.writeMicRequested)
        assertFalse(voiceFlags.writeCameraRequested)

        assertTrue(
            decideInitialGlowPermissions(
                initialTyping = false,
                micGranted = false,
                micRequested = true,
                cameraGranted = false,
                cameraRequested = true,
            ).isEmpty(),
        )
    }

    @Test
    fun glowRequestFlagsNameTheSourcesTheirPermissionsCaptureFor() {
        fun asked(both: Boolean = false, mic: Boolean = false, camera: Boolean = false) =
            listOf("audio", "camera", "location", "screen").filter { glowAskedForSource(it, both, mic, camera) }
        assertEquals(emptyList(), asked())
        assertEquals(listOf("audio"), asked(mic = true))
        assertEquals(listOf("camera"), asked(camera = true))
        assertEquals(listOf("audio", "camera"), asked(both = true))
    }

    @Test
    fun tickKeepsGlowAliveOnlyForPermissionDialogWhenNotTop() {
        assertTrue(
            shouldTickKeepGlowAlive(
                visible = true,
                hasCapture = true,
                ended = false,
                top = false,
                authorized = true,
                keyguardLocked = false,
                interrupted = false,
                permissionDialogInFlight = true,
            ),
        )
        assertFalse(
            shouldTickKeepGlowAlive(
                visible = true,
                hasCapture = true,
                ended = false,
                top = false,
                authorized = true,
                keyguardLocked = false,
                interrupted = false,
                permissionDialogInFlight = false,
            ),
        )
        assertFalse(
            shouldTickKeepGlowAlive(
                visible = true,
                hasCapture = true,
                ended = false,
                top = false,
                authorized = true,
                keyguardLocked = true,
                interrupted = false,
                permissionDialogInFlight = true,
            ),
        )
        assertFalse(
            shouldTickKeepGlowAlive(
                visible = true,
                hasCapture = true,
                ended = false,
                top = false,
                authorized = false,
                keyguardLocked = false,
                interrupted = false,
                permissionDialogInFlight = true,
            ),
        )
        assertFalse(
            shouldTickKeepGlowAlive(
                visible = true,
                hasCapture = true,
                ended = false,
                top = false,
                authorized = true,
                keyguardLocked = false,
                interrupted = true,
                permissionDialogInFlight = true,
            ),
        )
    }

    @Test
    fun permissionAbandonAndFocusWaitGuardsBehaveAsSpecified() {
        assertFalse(shouldClearAbandonedPermissionRequest(requesting = true, pausedWhileRequesting = false))
        assertFalse(shouldClearAbandonedPermissionRequest(requesting = false, pausedWhileRequesting = true))
        assertTrue(shouldClearAbandonedPermissionRequest(requesting = true, pausedWhileRequesting = true))

        assertFalse(isPermissionFocusWaitActive(awaitingUntilElapsedMs = 0L, nowElapsedMs = 100L))
        assertTrue(isPermissionFocusWaitActive(awaitingUntilElapsedMs = 1_500L, nowElapsedMs = 1_499L))
        assertFalse(isPermissionFocusWaitActive(awaitingUntilElapsedMs = 1_500L, nowElapsedMs = 1_500L))
        assertFalse(isPermissionFocusWaitActive(awaitingUntilElapsedMs = 1_500L, nowElapsedMs = 2_000L))
    }

    @Test
    fun externalAudioTriggerSourceExpiresToWidget() {
        assertEquals(
            TRIGGER_SOURCE_TILE,
            resolveExternalAudioTriggerSource(TRIGGER_SOURCE_TILE, pendingAtElapsedMs = 1_000L, nowElapsedMs = 3_000L),
        )
        assertEquals(
            TRIGGER_SOURCE_WIDGET,
            resolveExternalAudioTriggerSource(TRIGGER_SOURCE_SHORTCUT, pendingAtElapsedMs = 1_000L, nowElapsedMs = 7_000L),
        )
        assertEquals(
            TRIGGER_SOURCE_WIDGET,
            resolveExternalAudioTriggerSource(null, pendingAtElapsedMs = 0L, nowElapsedMs = 100L),
        )
    }

    @Test
    fun phoneManifestDeclaresUnexportedRelayShortcutsMetaAndTwoTiles() {
        val manifestFile = listOf(
            File("src/main/AndroidManifest.xml"),
            File("apps/phone/src/main/AndroidManifest.xml"),
        ).first(File::isFile)
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(manifestFile)
        doc.documentElement.normalize()

        fun elements(tag: String): List<Element> {
            val list = doc.getElementsByTagName(tag)
            return (0 until list.length).mapNotNull { list.item(it) as? Element }
        }

        val relay = elements("activity").single { it.getAttribute("android:name") == ".ShortcutDispatchActivity" }
        assertEquals("false", relay.getAttribute("android:exported"))
        assertEquals("true", relay.getAttribute("android:excludeFromRecents"))
        assertEquals("true", relay.getAttribute("android:noHistory"))

        val shell = elements("activity").single { it.getAttribute("android:name") == ".PhoneShellActivity" }
        val meta = (0 until shell.getElementsByTagName("meta-data").length)
            .map { shell.getElementsByTagName("meta-data").item(it) as Element }
        assertTrue(meta.any { it.getAttribute("android:name") == "android.app.shortcuts" && it.getAttribute("android:resource") == "@xml/phone_shortcuts" })

        for (tileName in listOf(".AudioQuickSettingsTileService", ".GlowQuickSettingsTileService")) {
            val service = elements("service").single { it.getAttribute("android:name") == tileName }
            assertEquals("true", service.getAttribute("android:exported"))
            assertEquals("android.permission.BIND_QUICK_SETTINGS_TILE", service.getAttribute("android:permission"))
            val actions = (0 until service.getElementsByTagName("action").length)
                .map { (service.getElementsByTagName("action").item(it) as Element).getAttribute("android:name") }
            assertTrue("android.service.quicksettings.action.QS_TILE" in actions, "$tileName missing QS_TILE filter")
            val tileMeta = (0 until service.getElementsByTagName("meta-data").length)
                .map { (service.getElementsByTagName("meta-data").item(it) as Element).getAttribute("android:name") }
            assertFalse("android.service.quicksettings.ACTIVE_TILE" in tileMeta, "$tileName must remain passive")
        }
    }

    @Test
    fun keyedGlowColdStartInvalidationRequiresSuccessfulRead() {
        assertTrue(keyedGlowResolved(true) { error("do not reread a confirmed slot") })
        assertTrue(keyedGlowResolved(false) { true })
        assertFalse(keyedGlowResolved(false) { false })
        assertTrue(
            shouldInvalidateKeyedGlowOnStart(
                readOk = true,
                wasInitialized = false,
                isEmpty = true,
                peekedPairingPresent = false,
                hadLegacyPairing = false,
            ),
        )
        assertFalse(
            shouldInvalidateKeyedGlowOnStart(
                readOk = false,
                wasInitialized = false,
                isEmpty = true,
                peekedPairingPresent = false,
                hadLegacyPairing = false,
            ),
        )
        assertFalse(
            shouldInvalidateKeyedGlowOnStart(
                readOk = true,
                wasInitialized = true,
                isEmpty = true,
                peekedPairingPresent = false,
                hadLegacyPairing = false,
            ),
        )
        assertFalse(
            shouldInvalidateKeyedGlowOnStart(
                readOk = true,
                wasInitialized = false,
                isEmpty = false,
                peekedPairingPresent = false,
                hadLegacyPairing = false,
            ),
        )
        assertFalse(
            shouldInvalidateKeyedGlowOnStart(
                readOk = true,
                wasInitialized = false,
                isEmpty = true,
                peekedPairingPresent = true,
                hadLegacyPairing = false,
            ),
        )
        assertFalse(
            shouldInvalidateKeyedGlowOnStart(
                readOk = true,
                wasInitialized = false,
                isEmpty = true,
                peekedPairingPresent = false,
                hadLegacyPairing = true,
            ),
        )
    }
}
