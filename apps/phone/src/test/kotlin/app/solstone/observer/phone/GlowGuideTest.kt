// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GlowGuideTest {
    @Test
    fun settingsPreviewNeverAcknowledgesOrOpens() {
        GlowGuide.Preview.accept({ error("preview consumed first use") }) { error("preview opened capture") }
    }

    @Test
    fun acknowledgmentBelongsToOneConfirmedPairing() {
        var starts = 0
        var saved: String? = null
        assertFalse(guidedFor(null, saved))
        GlowGuide.FirstUse.accept({ saved = "a"; true }) { starts++ }
        assertTrue(guidedFor("a", saved))
        assertFalse(guidedFor("b", saved))
        assertFalse(guidedFor(null, saved))
        GlowGuide.FirstUse.accept({ false }) { starts++ }
        assertEquals(1, starts)
    }

    @Test
    fun visibilityGateAllowsReadOnlyPreviewWhenNotReady() {
        assertFalse(canShowGlowGuide(null, canOpen = true, canShowPreview = true))
        assertTrue(canShowGlowGuide(GlowGuide.FirstUse, canOpen = true, canShowPreview = true))
        assertFalse(canShowGlowGuide(GlowGuide.FirstUse, canOpen = false, canShowPreview = true))
        assertTrue(canShowGlowGuide(GlowGuide.Preview, canOpen = false, canShowPreview = true))
        assertFalse(canShowGlowGuide(GlowGuide.Preview, canOpen = true, canShowPreview = false))

        assertFalse(shouldClearGlowGuide(null, canOpen = false, canShowPreview = false))
        assertTrue(shouldClearGlowGuide(GlowGuide.FirstUse, canOpen = false, canShowPreview = true))
        assertFalse(shouldClearGlowGuide(GlowGuide.Preview, canOpen = false, canShowPreview = true))
        assertTrue(shouldClearGlowGuide(GlowGuide.Preview, canOpen = true, canShowPreview = false))
    }

    @Test
    fun tilesAndOrderMatchCameraModeAndDualCapability() {
        val dualFront = glowGuideTiles(GlowGuideCamera.FRONT, dual = true)
        assertEquals(
            listOf(
                GlowGuideScene.OPEN_ANDROID,
                GlowGuideScene.MODE_MOBILE,
                GlowGuideScene.CAM_SWITCH_DUAL,
                GlowGuideScene.CAM_MOVE,
                GlowGuideScene.CAM_PINCH,
                GlowGuideScene.CLOSE_ANDROID,
            ),
            dualFront.map { it.scene },
        )

        val singleRear = glowGuideTiles(GlowGuideCamera.REAR, dual = false)
        assertEquals(
            listOf(
                GlowGuideScene.OPEN_ANDROID,
                GlowGuideScene.MODE_MOBILE,
                GlowGuideScene.CAM_SWITCH_SINGLE,
                GlowGuideScene.CAM_MOVE,
                GlowGuideScene.CAM_PINCH,
                GlowGuideScene.CLOSE_ANDROID,
            ),
            singleRear.map { it.scene },
        )

        val dualBoth = glowGuideTiles(GlowGuideCamera.BOTH, dual = true)
        assertEquals(6, dualBoth.size)
        assertEquals(GlowGuideScene.CAM_SWITCH_DUAL, dualBoth[2].scene)

        val offDual = glowGuideTiles(GlowGuideCamera.OFF, dual = true)
        val offSingle = glowGuideTiles(GlowGuideCamera.OFF, dual = false)
        val expectedOff = listOf(
            GlowGuideScene.OPEN_ANDROID,
            GlowGuideScene.MODE_MOBILE,
            GlowGuideScene.CAM_OPEN_OFF,
            GlowGuideScene.CLOSE_ANDROID,
        )
        assertEquals(expectedOff, offDual.map { it.scene })
        assertEquals(expectedOff, offSingle.map { it.scene })

        assertEquals(GlowGuideCamera.FRONT, glowGuideCamera("front"))
        assertEquals(GlowGuideCamera.REAR, glowGuideCamera("rear"))
        assertEquals(GlowGuideCamera.BOTH, glowGuideCamera("both"))
        assertEquals(GlowGuideCamera.OFF, glowGuideCamera("off"))
        assertEquals(GlowGuideCamera.OFF, glowGuideCamera("unknown"))
    }

    @Test
    fun footerKeysIncludeCamerasOffOnlyWhenSettingOffAndCameraNotDenied() {
        assertEquals(2, glowGuideFooterKeys(GlowGuideCamera.FRONT, cameraDenied = false).size)
        assertEquals(2, glowGuideFooterKeys(GlowGuideCamera.REAR, cameraDenied = false).size)
        assertEquals(2, glowGuideFooterKeys(GlowGuideCamera.BOTH, cameraDenied = false).size)
        val offKeys = glowGuideFooterKeys(GlowGuideCamera.OFF, cameraDenied = false)
        assertEquals(3, offKeys.size)
        assertEquals("guide.footer.shortcuts.android", offKeys[0])
        assertEquals("guide.footer.cameras.off", offKeys[1])
        assertEquals("guide.footer.android", offKeys[2])

        val deniedOffKeys = glowGuideFooterKeys(GlowGuideCamera.OFF, cameraDenied = true)
        assertEquals(2, deniedOffKeys.size)
        assertEquals("guide.footer.shortcuts.android", deniedOffKeys[0])
        assertEquals("guide.footer.android", deniedOffKeys[1])
    }

    @Test
    fun modeSceneStateNeverLightsRefusedMicAndPreservesNormalVoiceCycle() {
        val samples = (0..100).map { it / 100f }

        // Refused mic: night sky and muted mic pip on static and every animated frame;
        // access notice appears on static and during the post-edge-tap window only.
        val deniedStatic = glowGuideModeSceneState(t = 0f, isStatic = true, microphoneDenied = true)
        assertEquals(GlowGuideSceneSky.NIGHT, deniedStatic.sky)
        assertEquals(GlowGuideMicPipState.MUTED, deniedStatic.micPip)
        assertTrue(deniedStatic.showsAccessNotice)

        var sawPreTapNoNotice = false
        var sawPostTapNotice = false
        for (t in samples) {
            val state = glowGuideModeSceneState(t = t, isStatic = false, microphoneDenied = true)
            assertEquals(GlowGuideSceneSky.NIGHT, state.sky, "refused mic must stay night at t=$t")
            assertEquals(GlowGuideMicPipState.MUTED, state.micPip, "refused mic pip must stay muted at t=$t")
            val expectedNotice = t >= 0.60f && t < 0.94f
            assertEquals(expectedNotice, state.showsAccessNotice, "notice state at t=$t")
            if (t < 0.60f && !state.showsAccessNotice) sawPreTapNoNotice = true
            if (state.showsAccessNotice) sawPostTapNotice = true
        }
        assertTrue(sawPreTapNoNotice)
        assertTrue(sawPostTapNotice)

        // Negative twin (mic allowed/askable): static shows active day state; animated toggles day/night
        // with active/muted pip and never shows the access notice.
        val normalStatic = glowGuideModeSceneState(t = 0f, isStatic = true, microphoneDenied = false)
        assertEquals(GlowGuideSceneSky.DAY, normalStatic.sky)
        assertEquals(GlowGuideMicPipState.ACTIVE, normalStatic.micPip)
        assertFalse(normalStatic.showsAccessNotice)

        var sawNormalDay = false
        var sawNormalNight = false
        for (t in samples) {
            val state = glowGuideModeSceneState(t = t, isStatic = false, microphoneDenied = false)
            assertFalse(state.showsAccessNotice, "normal mode must never show access notice at t=$t")
            val expectedNight = t >= 0.23f && t < 0.64f
            assertEquals(if (expectedNight) GlowGuideSceneSky.NIGHT else GlowGuideSceneSky.DAY, state.sky, "sky at t=$t")
            assertEquals(if (expectedNight) GlowGuideMicPipState.MUTED else GlowGuideMicPipState.ACTIVE, state.micPip, "pip at t=$t")
            if (expectedNight) sawNormalNight = true else sawNormalDay = true
        }
        assertTrue(sawNormalDay)
        assertTrue(sawNormalNight)
    }

    @Test
    fun camOffSceneStateStaysClosedOnCameraDenialAndOpensWhenSettingOff() {
        val samples = (0..100).map { it / 100f }

        // Refused camera (with mic allowed or refused): pill stays OFF, open ghost stays hidden,
        // access notice shows on static and during the post-tap window.
        for (micDenied in listOf(false, true)) {
            val access = GlowGuideAccess(microphoneDenied = micDenied, cameraDenied = true)
            val expectedSky = if (micDenied) GlowGuideSceneSky.NIGHT else GlowGuideSceneSky.DAY
            val staticState = glowGuideCamOffSceneState(t = 0f, isStatic = true, access = access)
            assertEquals(expectedSky, staticState.sky)
            assertEquals(GlowGuideCamera.OFF, staticState.pillMode)
            assertFalse(staticState.showsOpenGhost)
            assertTrue(staticState.showsAccessNotice)

            var sawPreTapNoNotice = false
            var sawPostTapNotice = false
            for (t in samples) {
                val state = glowGuideCamOffSceneState(t = t, isStatic = false, access = access)
                assertEquals(expectedSky, state.sky, "sky at t=$t micDenied=$micDenied")
                assertEquals(GlowGuideCamera.OFF, state.pillMode, "denied camera must stay OFF at t=$t")
                assertFalse(state.showsOpenGhost, "denied camera must not show open ghost at t=$t")
                val expectedNotice = t >= 0.28f && t < 0.88f
                assertEquals(expectedNotice, state.showsAccessNotice, "notice at t=$t")
                if (t < 0.28f && !state.showsAccessNotice) sawPreTapNoNotice = true
                if (state.showsAccessNotice) sawPostTapNotice = true
            }
            assertTrue(sawPreTapNoNotice)
            assertTrue(sawPostTapNotice)
        }

        // Negative twin (camera access allowed/askable, setting OFF): static shows open ghost,
        // animated reaches FRONT during the open window, access notice never shows.
        for (micDenied in listOf(false, true)) {
            val access = GlowGuideAccess(microphoneDenied = micDenied, cameraDenied = false)
            val expectedSky = if (micDenied) GlowGuideSceneSky.NIGHT else GlowGuideSceneSky.DAY
            val staticState = glowGuideCamOffSceneState(t = 0f, isStatic = true, access = access)
            assertEquals(expectedSky, staticState.sky)
            assertEquals(GlowGuideCamera.OFF, staticState.pillMode)
            assertTrue(staticState.showsOpenGhost)
            assertFalse(staticState.showsAccessNotice)

            var sawOpenedFront = false
            var sawClosedOff = false
            for (t in samples) {
                val state = glowGuideCamOffSceneState(t = t, isStatic = false, access = access)
                assertEquals(expectedSky, state.sky, "sky at t=$t micDenied=$micDenied")
                assertFalse(state.showsOpenGhost, "animated setting-off should not draw static ghost at t=$t")
                assertFalse(state.showsAccessNotice, "setting-off must never show access notice at t=$t")
                if (state.pillMode == GlowGuideCamera.FRONT) sawOpenedFront = true
                if (state.pillMode == GlowGuideCamera.OFF) sawClosedOff = true
            }
            assertTrue(sawOpenedFront)
            assertTrue(sawClosedOff)
        }
    }

    @Test
    fun nonModeScenesFollowNightSkyWhenMicrophoneDenied() {
        val nonModeScenes = GlowGuideScene.entries.filter { it != GlowGuideScene.MODE_MOBILE }
        for (scene in nonModeScenes) {
            for (camDenied in listOf(false, true)) {
                val micDeniedAccess = GlowGuideAccess(microphoneDenied = true, cameraDenied = camDenied)
                val micAllowedAccess = GlowGuideAccess(microphoneDenied = false, cameraDenied = camDenied)
                for (isStatic in listOf(true, false)) {
                    for (t in listOf(0f, 0.25f, 0.5f, 0.75f, 1f)) {
                        assertEquals(
                            GlowGuideSceneSky.NIGHT,
                            glowGuideSceneSky(scene, t, isStatic, micDeniedAccess),
                            "$scene must use NIGHT when mic denied (isStatic=$isStatic t=$t)",
                        )
                        assertEquals(
                            GlowGuideSceneSky.DAY,
                            glowGuideSceneSky(scene, t, isStatic, micAllowedAccess),
                            "$scene must use DAY when mic allowed (isStatic=$isStatic t=$t)",
                        )
                    }
                }
            }
        }
    }

    @Test
    fun allReferencedGuideKeysResolveInCatalog() {
        val accessStates = listOf(
            GlowGuideAccess(microphoneDenied = false, cameraDenied = false),
            GlowGuideAccess(microphoneDenied = false, cameraDenied = true),
            GlowGuideAccess(microphoneDenied = true, cameraDenied = false),
            GlowGuideAccess(microphoneDenied = true, cameraDenied = true),
        )
        val leadKeys = buildSet {
            for (camera in GlowGuideCamera.entries) {
                for (access in accessStates) {
                    addAll(glowGuideLeadKeys(camera, access))
                }
            }
        }
        val keys = buildSet {
            add(GLOW_GUIDE_TITLE_KEY)
            add(GLOW_GUIDE_CTA_KEY)
            add(GLOW_GUIDE_PAUSE_A11Y_KEY)
            add(GLOW_GUIDE_PLAY_A11Y_KEY)
            addAll(leadKeys)
            for (camera in GlowGuideCamera.entries) {
                for (cameraDenied in listOf(false, true)) {
                    addAll(glowGuideFooterKeys(camera, cameraDenied = cameraDenied))
                }
                for (dual in listOf(false, true)) {
                    for (tile in glowGuideTiles(camera, dual)) {
                        add(tile.titleKey)
                        add(tile.captionKey)
                    }
                }
            }
        }
        assertEquals(30, keys.size)
        for (key in keys) {
            assertTrue(glowText(key).isNotBlank(), "blank catalog entry for $key")
        }
        val distinctLeadTexts = leadKeys.map { glowText(it) }.toSet()
        assertEquals(leadKeys.size, distinctLeadTexts.size)
    }

    @Test
    fun permissionRefusalPredicateCoversAllSixteenStates() {
        for (granted in listOf(false, true)) {
            for (askedByGlow in listOf(false, true)) {
                for (askedOutsideGlow in listOf(false, true)) {
                    for (shouldShowRationale in listOf(false, true)) {
                        val expected = !granted && (askedByGlow || (askedOutsideGlow && !shouldShowRationale))
                        assertEquals(
                            expected,
                            isGlowGuidePermissionDenied(
                                granted = granted,
                                askedByGlow = askedByGlow,
                                askedOutsideGlow = askedOutsideGlow,
                                shouldShowRationale = shouldShowRationale,
                            ),
                            "granted=$granted askedByGlow=$askedByGlow askedOutsideGlow=$askedOutsideGlow rationale=$shouldShowRationale",
                        )
                    }
                }
            }
        }
        // Named behavioral cases:
        // Never asked -> not denied (Android will prompt on first open).
        assertFalse(isGlowGuidePermissionDenied(granted = false, askedByGlow = false, askedOutsideGlow = false, shouldShowRationale = false))
        // Refused once outside glow -> Android will still prompt, so not denied.
        assertFalse(isGlowGuidePermissionDenied(granted = false, askedByGlow = false, askedOutsideGlow = true, shouldShowRationale = true))
        // Refused for good outside glow -> Android will not prompt, so denied.
        assertTrue(isGlowGuidePermissionDenied(granted = false, askedByGlow = false, askedOutsideGlow = true, shouldShowRationale = false))
        // Refused once by glow -> glow asks only once, so denied even when rationale is true.
        assertTrue(isGlowGuidePermissionDenied(granted = false, askedByGlow = true, askedOutsideGlow = false, shouldShowRationale = true))
        // Refused for good by glow -> denied.
        assertTrue(isGlowGuidePermissionDenied(granted = false, askedByGlow = true, askedOutsideGlow = false, shouldShowRationale = false))
        // Granted always wins even with historical request flags.
        assertFalse(isGlowGuidePermissionDenied(granted = true, askedByGlow = true, askedOutsideGlow = true, shouldShowRationale = false))
    }

    @Test
    fun leadCopyEffectiveCameraTilesFooterAndDisclosureFollowAccessTable() {
        val layouts = mapOf(
            GlowGuideCamera.FRONT to "front",
            GlowGuideCamera.REAR to "rear",
            GlowGuideCamera.BOTH to "both",
            GlowGuideCamera.OFF to "off",
        )
        for ((setting, layout) in layouts) {
            for (dual in listOf(false, true)) {
                // Allowed or not asked for both: unchanged.
                val noneDenied = GlowGuideAccess(microphoneDenied = false, cameraDenied = false)
                assertEquals(setting, glowGuideEffectiveCamera(setting, noneDenied.cameraDenied))
                assertEquals(listOf(glowGuideLeadKey(setting)), glowGuideLeadKeys(setting, noneDenied))
                assertEquals(layout, glowGuideDisclosedCamera(layout, noneDenied.cameraDenied))

                // Camera denied only: cameras-off body + denied line, 4-tile cameras-off grid, 2-line footer (no cameras-off drag reminder), disclosed "off".
                val camDenied = GlowGuideAccess(microphoneDenied = false, cameraDenied = true)
                val camDeniedEffective = glowGuideEffectiveCamera(setting, camDenied.cameraDenied)
                assertEquals(GlowGuideCamera.OFF, camDeniedEffective)
                assertEquals(listOf("guide.mobile.body.cameras.off", "settings.cameras.denied"), glowGuideLeadKeys(setting, camDenied))
                assertEquals(4, glowGuideTiles(camDeniedEffective, dual).size)
                assertEquals(GlowGuideScene.CAM_OPEN_OFF, glowGuideTiles(camDeniedEffective, dual)[2].scene)
                assertEquals(2, glowGuideFooterKeys(camDeniedEffective, cameraDenied = camDenied.cameraDenied).size)
                assertFalse("guide.footer.cameras.off" in glowGuideFooterKeys(camDeniedEffective, cameraDenied = camDenied.cameraDenied))
                assertEquals("off", glowGuideDisclosedCamera(layout, camDenied.cameraDenied))

                // Mic denied only: camera setting drives both lead key and active-vs-off tiles.
                val micDenied = GlowGuideAccess(microphoneDenied = true, cameraDenied = false)
                val micDeniedEffective = glowGuideEffectiveCamera(setting, micDenied.cameraDenied)
                assertEquals(setting, micDeniedEffective)
                assertEquals(layout, glowGuideDisclosedCamera(layout, micDenied.cameraDenied))
                if (setting == GlowGuideCamera.OFF) {
                    assertEquals(listOf("guide.mobile.body.micdeniedcamerasoff"), glowGuideLeadKeys(setting, micDenied))
                    assertEquals(4, glowGuideTiles(micDeniedEffective, dual).size)
                    assertEquals(GlowGuideScene.CAM_OPEN_OFF, glowGuideTiles(micDeniedEffective, dual)[2].scene)
                    assertEquals(3, glowGuideFooterKeys(micDeniedEffective, cameraDenied = micDenied.cameraDenied).size)
                    assertTrue("guide.footer.cameras.off" in glowGuideFooterKeys(micDeniedEffective, cameraDenied = micDenied.cameraDenied))
                } else {
                    assertEquals(listOf("guide.mobile.body.micdenied"), glowGuideLeadKeys(setting, micDenied))
                    assertEquals(6, glowGuideTiles(micDeniedEffective, dual).size)
                    assertEquals(2, glowGuideFooterKeys(micDeniedEffective, cameraDenied = micDenied.cameraDenied).size)
                }

                // Both denied: typing-only body, 4-tile cameras-off grid, 2-line footer (no cameras-off drag reminder), disclosed "off".
                val bothDenied = GlowGuideAccess(microphoneDenied = true, cameraDenied = true)
                val bothDeniedEffective = glowGuideEffectiveCamera(setting, bothDenied.cameraDenied)
                assertEquals(GlowGuideCamera.OFF, bothDeniedEffective)
                assertEquals(listOf("guide.mobile.body.typingonly"), glowGuideLeadKeys(setting, bothDenied))
                assertEquals(4, glowGuideTiles(bothDeniedEffective, dual).size)
                assertEquals(GlowGuideScene.CAM_OPEN_OFF, glowGuideTiles(bothDeniedEffective, dual)[2].scene)
                assertEquals(2, glowGuideFooterKeys(bothDeniedEffective, cameraDenied = bothDenied.cameraDenied).size)
                assertFalse("guide.footer.cameras.off" in glowGuideFooterKeys(bothDeniedEffective, cameraDenied = bothDenied.cameraDenied))
                assertEquals("off", glowGuideDisclosedCamera(layout, bothDenied.cameraDenied))
            }
        }
    }

    @Test
    fun glowAskedHelpersHonorLegacyAndPerPermissionFlags() {
        assertFalse(glowAskedForPermission(bothRequested = false, permissionRequested = false))
        assertTrue(glowAskedForPermission(bothRequested = true, permissionRequested = false))
        assertTrue(glowAskedForPermission(bothRequested = false, permissionRequested = true))
        assertTrue(glowAskedForPermission(bothRequested = true, permissionRequested = true))

        assertFalse(glowAskedForSource("audio", bothRequested = false, micRequested = false, cameraRequested = true))
        assertTrue(glowAskedForSource("audio", bothRequested = false, micRequested = true, cameraRequested = false))
        assertTrue(glowAskedForSource("audio", bothRequested = true, micRequested = false, cameraRequested = false))

        assertFalse(glowAskedForSource("camera", bothRequested = false, micRequested = true, cameraRequested = false))
        assertTrue(glowAskedForSource("camera", bothRequested = false, micRequested = false, cameraRequested = true))
        assertTrue(glowAskedForSource("camera", bothRequested = true, micRequested = false, cameraRequested = false))

        assertFalse(glowAskedForSource("location", bothRequested = true, micRequested = true, cameraRequested = true))
    }

    @Test
    fun responsiveColumnsAndContainerSelection() {
        assertEquals(2, glowGuideColumns(widthDp = 390, tileCount = 6))
        assertEquals(2, glowGuideColumns(widthDp = 560, tileCount = 6))
        assertEquals(3, glowGuideColumns(widthDp = 561, tileCount = 6))
        assertEquals(3, glowGuideColumns(widthDp = 800, tileCount = 5))
        assertEquals(2, glowGuideColumns(widthDp = 800, tileCount = 4))
        assertEquals(1, glowGuideColumns(widthDp = 390, tileCount = 6, fontScale = 2f))
        assertEquals(2, glowGuideColumns(widthDp = 800, tileCount = 6, fontScale = 2f))

        assertTrue(glowGuideUseBottomSheet(GlowGuide.Preview, widthDp = 412))
        assertTrue(glowGuideUseBottomSheet(GlowGuide.Preview, widthDp = 560))
        assertFalse(glowGuideUseBottomSheet(GlowGuide.Preview, widthDp = 561))
        assertFalse(glowGuideUseBottomSheet(GlowGuide.FirstUse, widthDp = 412))
        assertFalse(glowGuideUseBottomSheet(GlowGuide.FirstUse, widthDp = 800))
    }

    @Test
    fun playbackInitialFocusPauseSelectAndAdvance() {
        val tiles = glowGuideTiles(GlowGuideCamera.FRONT, dual = true)
        val firstUse = GlowGuidePlayback.initial(GlowGuide.FirstUse, tiles, reducedMotion = false)
        assertEquals(1, firstUse.activeIndex)
        assertTrue(firstUse.shouldTick)
        assertEquals(tiles[1].scene.durationMs * 0.12f, firstUse.elapsedMs, 0.01f)
        assertTrue(firstUse.isTileActive(1))
        assertFalse(firstUse.isTileStatic(1))
        assertFalse(firstUse.isTileActive(0))
        assertTrue(firstUse.isTileStatic(0))
        assertEquals(GLOW_GUIDE_PAUSE_A11Y_KEY, firstUse.toggleA11yKey())

        val preview = GlowGuidePlayback.initial(GlowGuide.Preview, tiles, reducedMotion = false)
        assertEquals(0, preview.activeIndex)
        assertEquals(tiles[0].scene.durationMs * 0.12f, preview.elapsedMs, 0.01f)

        val single = GlowGuidePlayback.initial(GlowGuide.FirstUse, tiles.take(1), reducedMotion = false)
        assertEquals(0, single.activeIndex)
        val empty = GlowGuidePlayback.initial(GlowGuide.FirstUse, emptyList(), reducedMotion = false)
        assertEquals(0, empty.activeIndex)
        assertEquals(0f, empty.elapsedMs)
        assertEquals(empty, empty.select(0, 0))

        // Pause freezes ticking and flips a11y label.
        val paused = firstUse.togglePause()
        assertFalse(paused.shouldTick)
        assertEquals(GLOW_GUIDE_PLAY_A11Y_KEY, paused.toggleA11yKey())
        assertEquals(paused, paused.advance(16f, tiles[1].scene.durationMs))

        // Selecting another tile unpauses, resets elapsed to 0, increments restartToken.
        val selected = paused.select(3, tiles.size)
        assertEquals(3, selected.activeIndex)
        assertTrue(selected.shouldTick)
        assertEquals(0f, selected.elapsedMs)
        assertEquals(paused.restartToken + 1, selected.restartToken)

        // Advance clamps dt to 80 ms, ignores non-positive/non-finite deltas and non-positive duration, and wraps.
        val dur = tiles[3].scene.durationMs
        val clamped = selected.advance(500f, dur)
        assertEquals(80f, clamped.elapsedMs, 0.01f)
        assertEquals(clamped, clamped.advance(-10f, dur))
        assertEquals(clamped, clamped.advance(0f, dur))
        assertEquals(clamped, clamped.advance(Float.NaN, dur))
        assertEquals(clamped, clamped.advance(16f, 0f))
        assertEquals(clamped, clamped.advance(16f, -100f))
        val wrapped = clamped.copy(elapsedMs = dur - 10f).advance(25f, dur)
        assertEquals(15f, wrapped.elapsedMs, 0.01f)

        // Re-tapping the already-active tile resets elapsed to 0 and increments restartToken.
        val replayed = wrapped.select(3, tiles.size)
        assertEquals(3, replayed.activeIndex)
        assertEquals(0f, replayed.elapsedMs)
        assertEquals(wrapped.restartToken + 1, replayed.restartToken)

        // Out-of-bounds selection is a no-op.
        assertEquals(replayed, replayed.select(-1, tiles.size))
        assertEquals(replayed, replayed.select(tiles.size, tiles.size))
    }

    @Test
    fun reducedMotionForcesAllTilesStaticAndInactive() {
        val tiles = glowGuideTiles(GlowGuideCamera.FRONT, dual = true)
        val reduced = GlowGuidePlayback.initial(GlowGuide.FirstUse, tiles, reducedMotion = true)
        assertFalse(reduced.shouldTick)
        assertEquals(0f, reduced.elapsedMs)
        for (i in tiles.indices) {
            assertFalse(reduced.isTileActive(i))
            assertTrue(reduced.isTileStatic(i))
            assertEquals(0f, reduced.normalizedT(i, tiles[i].scene.durationMs))
        }
        assertEquals(reduced, reduced.togglePause())
        assertEquals(reduced, reduced.select(2, tiles.size))
        assertEquals(reduced, reduced.advance(16f, tiles[1].scene.durationMs))

        // Toggling reduced motion preserves userPaused.
        val paused = GlowGuidePlayback.initial(GlowGuide.FirstUse, tiles, reducedMotion = false).togglePause()
        val restored = paused.withReducedMotion(true).withReducedMotion(false)
        assertTrue(restored.userPaused)
        assertFalse(restored.shouldTick)

        assertTrue(isGlowAnimatorScaleReduced(0f))
        assertFalse(isGlowAnimatorScaleReduced(0.5f))
        assertFalse(isGlowAnimatorScaleReduced(1f))
    }

    @Test
    fun edgeBandsCoverAllFourEdgesAndPreserveCenter() {
        // 412 x 915 phone (density 1x for dp == px).
        val w = 412f
        val h = 915f
        val bands = computeGlowEdgeBands(w, h, minEdgePx = 52f, maxEdgePx = 116f, minCenterPx = 120f)
        val expected = 412f * 0.16f
        assertEquals(expected, bands.left, 0.01f)
        assertEquals(expected, bands.right, 0.01f)
        assertEquals(expected, bands.top, 0.01f)
        assertEquals(expected, bands.bottom, 0.01f)

        // 1 px inside each of the four bands triggers voice.
        assertTrue(isGlowEdgeTap(bands.left - 1f, h / 2f, w, h, bands))
        assertTrue(isGlowEdgeTap(w - bands.right + 1f, h / 2f, w, h, bands))
        assertTrue(isGlowEdgeTap(w / 2f, bands.top - 1f, w, h, bands))
        assertTrue(isGlowEdgeTap(w / 2f, h - bands.bottom + 1f, w, h, bands))

        // Exact boundaries and center stay typing.
        assertFalse(isGlowEdgeTap(bands.left, h / 2f, w, h, bands))
        assertFalse(isGlowEdgeTap(w - bands.right, h / 2f, w, h, bands))
        assertFalse(isGlowEdgeTap(w / 2f, bands.top, w, h, bands))
        assertFalse(isGlowEdgeTap(w / 2f, h - bands.bottom, w, h, bands))
        assertFalse(isGlowEdgeTap(w / 2f, h / 2f, w, h, bands))
    }

    @Test
    fun edgeBandsRespectInsetsImeAndClampForSmallAndLargeScreens() {
        // Phone with status bar (36) and IME (320): full edge band sits above IME and below status bar.
        val portrait = computeGlowEdgeBands(
            width = 412f,
            height = 915f,
            minEdgePx = 52f,
            maxEdgePx = 116f,
            minCenterPx = 120f,
            insetTop = 36f,
            insetBottom = 320f,
        )
        val base = 412f * 0.16f
        assertEquals(36f + base, portrait.top, 0.01f)
        assertEquals(320f + base, portrait.bottom, 0.01f)
        assertTrue(isGlowEdgeTap(206f, 915f - 320f - 10f, 412f, 915f, portrait))
        assertFalse(isGlowEdgeTap(206f, 915f - portrait.bottom, 412f, 915f, portrait))

        // Tight landscape phone with IME + asymmetric horizontal insets clamps symmetrically to keep 120 center.
        val landscape = computeGlowEdgeBands(
            width = 915f,
            height = 412f,
            minEdgePx = 52f,
            maxEdgePx = 116f,
            minCenterPx = 120f,
            insetLeft = 32f,
            insetTop = 24f,
            insetRight = 64f,
            insetBottom = 220f,
        )
        assertEquals(32f + base, landscape.left, 0.01f)
        assertEquals(64f + base, landscape.right, 0.01f)
        // Visible height = 412 - 24 - 220 = 168; (168 - 120) / 2 = 24 extra band on top and bottom.
        assertEquals(48f, landscape.top, 0.01f)
        assertEquals(244f, landscape.bottom, 0.01f)
        assertEquals(120f, 412f - landscape.top - landscape.bottom, 0.01f)

        // Ultra-tight visible height (< minCenter) drops extra vertical edge band to 0 so visible strip stays typing.
        val ultraTight = computeGlowEdgeBands(
            width = 412f,
            height = 412f,
            minEdgePx = 52f,
            maxEdgePx = 116f,
            minCenterPx = 120f,
            insetTop = 30f,
            insetBottom = 300f,
        )
        assertEquals(30f, ultraTight.top, 0.01f)
        assertEquals(300f, ultraTight.bottom, 0.01f)
        assertFalse(isGlowEdgeTap(206f, 70f, 412f, 412f, ultraTight))

        // Degenerate insets >= height never invert or swallow the whole view into vertical edge hits.
        val degenerate = computeGlowEdgeBands(
            width = 412f,
            height = 300f,
            minEdgePx = 52f,
            maxEdgePx = 116f,
            minCenterPx = 120f,
            insetTop = 150f,
            insetBottom = 200f,
        )
        assertEquals(150f, degenerate.top, 0.01f)
        assertEquals(200f, degenerate.bottom, 0.01f)
        assertFalse(isGlowEdgeTap(206f, 150f, 412f, 300f, degenerate))
        assertTrue(isGlowEdgeTap(10f, 150f, 412f, 300f, degenerate))

        // Small phone clamps up to minEdge (52); large tablet clamps down to maxEdge (116).
        val small = computeGlowEdgeBands(300f, 640f, minEdgePx = 52f, maxEdgePx = 116f, minCenterPx = 120f)
        assertEquals(52f, small.left, 0.01f)
        val tablet = computeGlowEdgeBands(900f, 1280f, minEdgePx = 52f, maxEdgePx = 116f, minCenterPx = 120f)
        assertEquals(116f, tablet.left, 0.01f)

        // Zero-sized view never matches.
        assertFalse(isGlowEdgeTap(0f, 0f, 0f, 0f, small))
    }
}
