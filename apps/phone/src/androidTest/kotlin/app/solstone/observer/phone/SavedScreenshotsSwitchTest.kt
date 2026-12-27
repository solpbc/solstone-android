// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.solstone.core.screenshots.ScreenshotBook
import app.solstone.core.screenshots.decodeBook
import app.solstone.core.screenshots.encodeBook
import app.solstone.observer.harness.SourceWish
import app.solstone.platform.screenshots.ScreenshotSession
import app.solstone.platform.screenshots.ScreenshotsRuntimes
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** The app starts with screenshots set up, and its saved switches say so, say otherwise or can't be read. */
@RunWith(AndroidJUnit4::class)
class SavedScreenshotsSwitchTest {
    private val app = ApplicationProvider.getApplicationContext<PhoneApplication>()
    private val switches = app.filesDir.resolve("source-wishes")
    private val book = app.filesDir.resolve("screenshots/book.txt")

    @Before fun setUp() = reset()
    @After fun tearDown() = reset()

    private fun reset() {
        resetObserverRuntime()
        switches.deleteRecursively()
        resetPersistence(app)
    }

    private fun startApp(prepareSwitches: () -> Unit): ScreenshotSession {
        reset()
        seededObserverContainer {
            prepareSwitches()
            book.parentFile!!.mkdirs()
            book.writeText(encodeBook(ScreenshotBook(treeUri = "content://app.solstone.test.folder/tree/root", confirmed = true)))
        }
        return requireNotNull(ScreenshotsRuntimes.current).also { it.runCheckBlocking() }
    }

    @Test fun aSavedOnStaysOn() {
        val ui = startApp { switches.writeText("screenshots\tOn\n") }.ui
        assertTrue(ui.enabled && ui.confirmed)
        assertFalse(ui.isUnread)
    }

    /** No row is also what a first setup leaves when it stops before its switch is saved. */
    @Test fun aSavedOffOrNoRowAsksHowFarBackAgain() {
        for (saved in listOf("screenshots\tOff\n", "audio\tOff\n", null)) {
            val ui = startApp { if (saved != null) switches.writeText(saved) }.ui
            assertFalse("$saved", ui.enabled || ui.confirmed || ui.isUnread)
            assertTrue("$saved", ui.reconfirm)
            assertFalse("$saved", decodeBook(book.readText()).confirmed)
        }
    }

    @Test fun switchesThatCantBeReadChangeNothingAndOnComesBackWithThem() {
        for (changesAnother in listOf(false, true)) {
            val session = startApp { assertTrue(switches.resolve("in the way").mkdirs()) }
            assertTrue(session.ui.isUnread && session.ui.confirmed)
            assertFalse(session.ui.enabled)
            assertTrue(decodeBook(book.readText()).confirmed)

            assertTrue(switches.deleteRecursively())
            switches.writeText("audio\tOff\nscreenshots\tOn\n")
            if (changesAnother) obtainObserverContainer().sources.setWish("location", SourceWish.Off)
            session.runCheckBlocking()
            assertTrue(session.ui.enabled && session.ui.confirmed)
            assertFalse(session.ui.isUnread)
            assertTrue("screenshots\tOn\n" in switches.readText())
        }
    }
}
