// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.work

import android.content.Context
import android.content.ContextWrapper
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import app.solstone.core.folders.FolderLedgerStore
import app.solstone.core.folders.FolderMode
import app.solstone.core.folders.FolderRecord
import app.solstone.core.identity.PairingGeneration
import app.solstone.platform.folders.FoldersSession
import app.solstone.platform.folders.folderLedgerFile
import app.solstone.platform.persistence.room.SolstonePersistenceDatabase
import app.solstone.platform.screenshots.ScreenshotSession
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files

/** A new pairing's sources count as started again only once each of them has saved that. */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class KeyedSourcesRuntimeTest {
    private val app = ApplicationProvider.getApplicationContext<Context>()
    private val dir = Files.createTempDirectory(app.cacheDir.toPath(), "sources-").toFile()
    private val context = object : ContextWrapper(app) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir() = dir
        override fun getNoBackupFilesDir() = dir
    }
    private val mark = File(dir, "journal-sources")

    @After fun cleanUp() {
        dir.deleteRecursively()
    }

    /** With a folder in place of its temporary file, [saved] can be read and not saved. */
    private fun assertMarkedOnceSaved(saved: File, reset: () -> Boolean) {
        val pairing = PairingGeneration("home", "sha256:device")
        val blocker = File(saved.path + ".tmp")
        assertTrue(File(blocker, "in the way").mkdirs())
        assertFalse(preparePhoneSources(context, pairing, reset))
        assertFalse(mark.exists())

        assertTrue(blocker.deleteRecursively())
        assertTrue(preparePhoneSources(context, pairing, reset))
        assertTrue(mark.exists())
    }

    @Test fun foldersAreMarkedOnlyOnceTheirResetIsSaved() {
        val ledger = folderLedgerFile(context)
        val folder = FolderRecord("notes", "content://example/tree/notes", "Notes", "Notes", null, FolderMode.ON)
        assertTrue(FolderLedgerStore.save(ledger, listOf(folder)))
        val session = FoldersSession(
            context, wishOn = { true }, setEnabled = { true }, ownerStopped = { false }, onQueued = {}, onChanged = {},
        )
        try {
            assertMarkedOnceSaved(ledger, session::restartFirstSetup)
            assertEquals(FolderMode.SETTING_UP, FolderLedgerStore.load(ledger).single().mode)
        } finally {
            session.close()
        }
    }

    @Test fun screenshotsAreMarkedOnlyOnceTheirResetIsSaved() {
        val book = File(dir, "screenshots/book.txt")
        assertTrue(book.parentFile!!.mkdirs())
        book.writeText("confirmed\t1\n")
        val database = Room.inMemoryDatabaseBuilder(app, SolstonePersistenceDatabase::class.java).build()
        var isOn = true
        val session = ScreenshotSession(
            context, database, File(dir, "spool").toPath(),
            wishOn = { isOn }, setEnabled = { isOn = it; true }, ownerStopped = { false }, onSealed = {}, onChanged = {},
        )
        try {
            assertMarkedOnceSaved(book, session::restartFirstSetup)
            assertTrue("confirmed\t0\n" in book.readText())
            assertFalse(isOn)
        } finally {
            session.close()
            database.close()
        }
    }
}
