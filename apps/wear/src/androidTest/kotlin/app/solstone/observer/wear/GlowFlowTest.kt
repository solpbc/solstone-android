// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc
package app.solstone.observer.wear

import app.solstone.observer.wear.service.WearCaptureForegroundService
import android.view.*
import android.widget.*
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test

class GlowFlowTest {
    @Test fun entryGuideCaptureTapAmbientAndClose() {
        val run = InstrumentationRegistry.getInstrumentation()
        val target = run.targetContext
        val key = java.util.UUID.randomUUID().toString()
        val cache = target.noBackupFilesDir.resolve("glow-words")
        cache.writeBytes(java.security.MessageDigest.getInstance("SHA-256").digest("phone".toByteArray()) + key.toByteArray())
        target.getSharedPreferences("glow-choices", 0).edit().clear().commit()
        run.uiAutomation.grantRuntimePermission(target.packageName, android.Manifest.permission.RECORD_AUDIO)
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            run.uiAutomation.grantRuntimePermission(target.packageName, android.Manifest.permission.POST_NOTIFICATIONS)
        }
        fun shell(command: String) =
            android.os.ParcelFileDescriptor.AutoCloseInputStream(run.uiAutomation.executeShellCommand(command)).use { it.readBytes() }
        // A freshly booted emulator reports AC power, and Wear SysUI raises its full-screen
        // charging screen once its trays finish initializing. That can land mid-flow and
        // stop the activity, which closes glow. Report unplugged for this flow only.
        shell("dumpsys battery unplug")
        try {
            ActivityScenario.launch(WearMainActivity::class.java).use { scenario ->
                lateinit var host: WearMainActivity
                scenario.onActivity { host = it }
                fun ui(body: (GlowCurtain) -> Unit) {
                    // ActivityScenario waits for an idle looper. A continuously
                    // drawing scene need not become idle until the OS hides it.
                    run.runOnMainSync {
                        body(host.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as GlowCurtain)
                    }
                }
                fun swipe(from: Float, to: Float) = ui { view ->
                    val t = android.os.SystemClock.uptimeMillis()
                    for ((action, y) in listOf(0 to from, 2 to to, 1 to to)) {
                        val event = MotionEvent.obtain(t, t, action, view.width / 2f, view.height * y, 0)
                        view.dispatchTouchEvent(event)
                        event.recycle()
                    }
                }
                fun click(message: WatchMessage) = ui { view ->
                    val found = ArrayList<View>()
                    view.findViewsWithText(found, AndroidWatchCopy.from(target).text(message), View.FIND_VIEWS_WITH_TEXT)
                    found.first { it.isClickable }.performClick()
                }
                run.waitForIdleSync()
                swipe(.25f, .38f)
                ui { assertEquals(1, it.childCount) }
                val ordinary = android.content.Intent(target, WearCaptureForegroundService::class.java)
                val audio = target.getSystemService(android.media.AudioManager::class.java)
                target.startForegroundService(ordinary.setAction(WearCaptureForegroundService.ACTION_START))
                try {
                    android.os.SystemClock.sleep(1000)
                    assertTrue(WearCaptureForegroundService.isRunning)
                    assertTrue(audio.activeRecordingConfigurations.isNotEmpty())
                    swipe(.2f, .8f)
                    android.os.SystemClock.sleep(500)
                    ui {
                        assertFalse(it.keepScreenOn)
                        assertTrue((it.getChildAt(0) as GlowScene).words.isNotEmpty())
                    }
                    assertTrue(audio.activeRecordingConfigurations.isEmpty())
                    val ongoing = target.getSystemService(android.app.NotificationManager::class.java)
                        .activeNotifications.single { it.id == 1001 }.notification
                    assertEquals(AndroidWatchCopy.from(target).text(WatchMessage.RUNNING),
                        ongoing.extras.getCharSequence(android.app.Notification.EXTRA_TEXT).toString())
                    ui {
                        it.wrist.motion(0f, 0f, 9.8f)
                        repeat(2) { _ -> it.wrist.motion(9.8f, 0f, 0f) }
                        assertEquals(1, it.childCount)
                    }
                    android.os.SystemClock.sleep(1000)
                    assertTrue(audio.activeRecordingConfigurations.isNotEmpty())
                } finally {
                    target.startService(ordinary.setAction(WearCaptureForegroundService.ACTION_STOP))
                }
                run.waitForIdleSync()
                swipe(.2f, .8f)
                android.os.SystemClock.sleep(400)
                ui { assertFalse(it.keepScreenOn) }
                click(WatchMessage.GLOW_OK)
                ui {
                    assertTrue(it.keepScreenOn)
                    it.ambient(true)
                    it.ambient(false)
                    assertTrue(it.keepScreenOn)
                    assertEquals(2, it.childCount)
                }
                android.os.SystemClock.sleep(1400)
                ui {
                    (it.getChildAt(0) as GlowScene).performClick()
                }
                click(WatchMessage.GLOW_NOTE_FEEL)
                click(WatchMessage.GLOW_NOTE_HAPPY)
                ui { view ->
                    val t = android.os.SystemClock.uptimeMillis()
                    for (action in listOf(0, 1)) {
                        val event = MotionEvent.obtain(t, t, action, view.width / 2f, view.height / 2f, 0)
                        view.dispatchTouchEvent(event)
                        event.recycle()
                    }
                }
                android.os.SystemClock.sleep(1300)
                ui { assertTrue(it.getChildAt(2) is GlowMenu) }
                swipe(.95f, .3f)
                ui {
                    it.permissionResult()
                    assertFalse(it.keepScreenOn)
                    assertEquals(1, it.childCount)
                }
                WatchSessions.seal.submit {}.get(10, java.util.concurrent.TimeUnit.SECONDS)
                val glow = app.solstone.core.observer.WatchGlow
                val saved = glow.windows(glow.root(target.noBackupFilesDir)).last()
                assertTrue(glow.members(saved).any { it.extension == "json" })
                assertTrue(glow.members(saved).any { it.extension == "pcm" && it.length() >= 32000L })

                // The last glow was left in the notes, so this one opens there and never listens.
                // It draws the scene the phone has picked since, and so does the one after it.
                GlowChoices(target).scenePicked("garden")
                swipe(.2f, .8f)
                android.os.SystemClock.sleep(1400)
                ui {
                    assertTrue(it.getChildAt(2) is GlowMenu)
                    assertEquals("garden", (it.getChildAt(0) as GlowScene).scene)
                }
                assertTrue(audio.activeRecordingConfigurations.isEmpty())
                click(WatchMessage.GLOW_VOICE)
                android.os.SystemClock.sleep(600)
                assertTrue(audio.activeRecordingConfigurations.isNotEmpty())
                swipe(.95f, .3f)
                assertFalse(GlowChoices(target).tapping)
                swipe(.2f, .8f)
                android.os.SystemClock.sleep(600)
                ui { assertEquals("garden", (it.getChildAt(0) as GlowScene).scene) }
                swipe(.95f, .3f)

                // If registration fails there must be no always-on mic to abandon.
                var tried = false
                scenario.onActivity { activity ->
                    activity.setContentView(GlowCurtain(activity, WatchFaceLayout(activity) {}, {
                        tried = true
                        false
                    }) { true })
                }
                run.waitForIdleSync()
                swipe(.2f, .8f)
                android.os.SystemClock.sleep(400)
                ui {
                    assertTrue(tried)
                    assertFalse(it.keepScreenOn)
                    assertEquals(1, it.childCount)
                }
            }
        } finally {
            cache.delete()
            target.getSharedPreferences("glow", 0).edit().clear().commit()
            target.getSharedPreferences("glow-choices", 0).edit().clear().commit()
            shell("dumpsys battery reset")
        }
    }


    @Test fun replacementInvalidatesOfflineSnapshotAndOutstandingChallenge() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val courier = app.solstone.observer.wear.worker.GlowCourier
        val sha = java.security.MessageDigest.getInstance("SHA-256")
        val bytes = java.util.UUID.randomUUID().toString().toByteArray()
        target.noBackupFilesDir.resolve("glow-words").writeBytes(sha.digest("one".toByteArray()) + bytes)
        target.getSharedPreferences("glow", 0).edit().putString("recent", "[]").commit()
        val old = courier.challengeFor(target, "one").copyOfRange(0, 16)
        assertArrayEquals(bytes, courier.cached(target))
        assertTrue(courier.matches("one", old))
        val current = courier.challengeFor(target, "two").copyOfRange(0, 16)
        assertFalse(courier.matches("one", old))
        assertNull(courier.cached(target))
        assertFalse(target.getSharedPreferences("glow", 0).contains("recent"))
        courier.clear(target, "one", old)
        assertTrue(courier.matches("two", current))
        courier.clear(target, "two", current)
    }

    @Test fun thePhonesSceneHoldsUntilThePhonePicksAnother() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        target.getSharedPreferences("glow-choices", 0).edit().clear().commit()
        try {
            assertFalse(GlowChoices(target).garden)
            GlowChoices(target).scenePicked("garden")
            repeat(2) { assertTrue(GlowChoices(target).garden) }
            GlowChoices(target).scenePicked("a scene from a newer phone")
            assertTrue(GlowChoices(target).garden)
            GlowChoices(target).scenePicked("stars")
            assertFalse(GlowChoices(target).garden)
        } finally {
            target.getSharedPreferences("glow-choices", 0).edit().clear().commit()
        }
    }

    @Test fun loweringRequiresTwoSamplesAndIdleNeverCloses() {
        val pose = WristPose()
        repeat(100) { assertFalse(pose.down(0f, 0f, 9.8f)) }
        assertFalse(pose.down(9.8f, 0f, 0f))
        assertTrue(pose.down(9.8f, 0f, 0f))
    }

    @Test fun nestedNotePreservesPathAndResets() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        ActivityScenario.launch(WearMainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val notes = mutableListOf<app.solstone.core.observer.WatchNote>()
                val menu = GlowMenu(activity, emptyList(), emptyList(), null) { notes.add(it) }
                fun click(key: WatchMessage) {
                    val matches = ArrayList<View>()
                    menu.findViewsWithText(matches, AndroidWatchCopy.from(target).text(key), View.FIND_VIEWS_WITH_TEXT)
                    matches.first { it.isClickable }.performClick()
                }
                click(categories.first().label)
                assertTrue(notes.isEmpty())
                click(categories.first().children.first().label)
                assertEquals(2, notes.single().parts.size)
                assertTrue(menu.back())
                assertFalse(menu.back())
            }
        }
    }
}
