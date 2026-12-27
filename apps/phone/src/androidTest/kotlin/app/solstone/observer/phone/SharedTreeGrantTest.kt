// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.content.*
import android.content.pm.ProviderInfo
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import app.solstone.core.folders.*
import app.solstone.core.screenshots.*
import app.solstone.platform.folders.AndroidFolderFileSystem
import app.solstone.platform.folders.FoldersSession
import app.solstone.platform.foldersync.SafFolder
import app.solstone.platform.obsidian.ObsidianRuntimes
import app.solstone.platform.obsidian.ObsidianSession
import app.solstone.platform.persistence.room.SolstonePersistenceDatabase
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class SharedTreeGrantTest {
    private val app = ApplicationProvider.getApplicationContext<Context>()
    private val dir = Files.createTempDirectory(app.cacheDir.toPath(), "trees").toFile()
    private val context = object : ContextWrapper(app) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir() = dir
        override fun getNoBackupFilesDir() = dir
    }
    private val db = Room.inMemoryDatabaseBuilder(app, SolstonePersistenceDatabase::class.java).build()
    private val prior = ObsidianRuntimes.current
    private val ledger = dir.resolve("folders/ledger.json")
    private val book = dir.resolve("screenshots/book.txt")
    private val note = dir.resolve("new.md")
    private val grants = ConcurrentHashMap.newKeySet<Uri>()
    private val drops = mutableListOf<Uri>()
    private val a = tree("A")
    private val b = tree("B")
    private var on = false
    private var rejectEnable = false

    private fun tree(id: String) = DocumentsContract.buildTreeDocumentUri("com.android.externalstorage.documents", id)

    private fun saf(afterTake: () -> Unit = {}): SafFolder {
        val provider = Trees(note).apply {
            attachInfo(app, ProviderInfo().apply { authority = a.authority; applicationInfo = app.applicationInfo })
        }
        return SafFolder(ContentResolver.wrap(provider),
            takeGrant = {
                if (it == tree("denied")) throw SecurityException()
                grants.add(it)
                afterTake()
            },
            dropGrant = { drops.add(it); grants.remove(it) },
            hasGrant = grants::contains,
        )
    }

    private fun vault(folder: SafFolder = saf()) = ObsidianSession(context, db, dir.resolve("spool").toPath(),
        wishOn = { on }, setEnabled = { if (it && rejectEnable) false else { on = it; true } },
        ownerStopWitness = { null }, onSealed = {}, onChanged = {}, safFolder = folder, mayReleaseTree = context::mayReleaseTree)

    private fun chooseAndStop(uri: Uri) {
        val session = vault()
        try {
            session.choose(uri)
            assertTrue(session.runCheckBlocking { false })
            assertEquals(uri.toString(), session.ui.treeUri)
            assertTrue(session.ui.enabled)
            session.turnOff()
            assertTrue(session.runCheckBlocking { false })
            assertFalse(session.ui.enabled)
        } finally { session.close() }
    }

    private fun saveFolder(uri: Uri = a, mode: FolderMode = FolderMode.SETTING_UP) {
        grants.add(uri)
        assertTrue(FolderLedgerStore.save(ledger, listOf(FolderRecord("notes", uri.toString(), "Notes", "Notes", null, mode))))
    }

    private fun removeFolder() {
        val session = FoldersSession(context, wishOn = { false }, setEnabled = { true },
            ownerStopped = { false }, onQueued = {}, onChanged = {}, safFolder = saf(), mayReleaseTree = context::mayReleaseTree)
        try {
            session.remove("notes")
            assertTrue(session.runCheckBlocking { false })
            assertTrue(FolderLedgerStore.load(ledger).isEmpty())
        } finally { session.close() }
    }

    @After fun cleanUp() {
        prior?.let(ObsidianRuntimes::register)
        db.close()
        dir.deleteRecursively()
    }

    @Test fun switchingVaultPreservesOrdinaryWalkUntilLastRemoval() {
        chooseAndStop(a)
        saveFolder(mode = FolderMode.ON)
        chooseAndStop(b)
        val reopened = vault()
        try {
            assertTrue(reopened.runCheckBlocking { false })
            assertEquals(b.toString(), reopened.ui.treeUri)
        } finally { reopened.close() }

        val uri = FolderLedgerStore.load(ledger).single().treeUri
        note.writeText("after restart")
        val fs = AndroidFolderFileSystem(saf())
        val walk = fs.walk(uri)
        assertTrue("shared folder walk returned $walk", walk is WalkOutcome.Ok)
        val file = (walk as WalkOutcome.Ok).files.single()
        assertArrayEquals(note.readBytes(), fs.readBytes(uri, file.documentId, file.relPath, 256))
        removeFolder()
        assertEquals(WalkOutcome.PermissionLost, fs.walk(uri))
        assertEquals(setOf(b), grants)
    }

    @Test fun removalRespectsAnOffVaultWithoutItsRuntime() {
        chooseAndStop(a)
        saveFolder()
        removeFolder()
        assertTrue(a in grants)
        chooseAndStop(b)
        assertEquals(setOf(b), grants)
    }

    @Test fun aFoldersAccessGoesOnceItsRemovalIsSaved() {
        saveFolder()
        val blocker = File(ledger.path + ".tmp")
        assertTrue(File(blocker, "in the way").mkdirs())
        val session = FoldersSession(context, wishOn = { false }, setEnabled = { true },
            ownerStopped = { false }, onQueued = {}, onChanged = {}, safFolder = saf(), mayReleaseTree = context::mayReleaseTree)
        try {
            session.remove("notes")
            assertTrue(session.runCheckBlocking { false })
            assertEquals(1, FolderLedgerStore.load(ledger).size)
            assertTrue(a in grants)

            assertTrue(blocker.deleteRecursively())
            assertTrue(session.runCheckBlocking { false })
            assertTrue(FolderLedgerStore.load(ledger).isEmpty())
            assertFalse(a in grants)
        } finally { session.close() }
    }

    @Test fun onlyTheCurrentScreenshotTreeNeedsProviderAccess() {
        val shot = StagedShot("doc", "hash", "2026-11-03T14:35:05Z", "platform", "waiting", 2, a.toString())
        book.parentFile!!.mkdirs()
        book.writeText(encodeBook(ScreenshotBook(treeUri = b.toString(), staged = listOf(shot))))
        saveFolder(b)
        removeFolder()
        assertTrue(b in grants)
        saveFolder(a)
        removeFolder()
        assertEquals(setOf(b), grants)
        assertEquals(listOf(shot), decodeBook(book.readText()).staged)
    }

    @Test fun removalBetweenTakingAndSavingTheVaultGrantKeepsItReadable() {
        saveFolder()
        val session = vault(saf { removeFolder() })
        try {
            session.choose(a)
            assertTrue(session.runCheckBlocking { false })
            assertTrue(FolderLedgerStore.load(ledger).isEmpty())
            assertEquals(a.toString(), session.ui.treeUri)
            assertTrue(session.ui.enabled)
            assertTrue(a in grants)
        } finally { session.close() }
    }

    @Test fun failedChoicesReleaseOnlyNewUnpublishedAndUnusedGrants() {
        chooseAndStop(a)
        val session = vault()
        try {
            session.choose(Uri.parse("content://other/tree/A"))
            session.choose(tree("denied"))
            assertTrue(session.runCheckBlocking { false })
            assertTrue(drops.isEmpty())
            val invalid = tree("invalid")
            session.choose(invalid)
            assertTrue(session.runCheckBlocking { false })
            assertEquals(setOf(a), grants)
            assertEquals(listOf(invalid), drops)
            grants.add(invalid)
            session.choose(invalid)
            assertTrue(session.runCheckBlocking { false })
            assertTrue(invalid in grants)
            saveFolder(invalid)
            grants.remove(invalid)
            session.choose(invalid)
            assertTrue(session.runCheckBlocking { false })
            assertTrue(invalid in grants)
            rejectEnable = true
            session.choose(b)
            assertTrue(session.runCheckBlocking { false })
            assertEquals(b.toString(), session.ui.treeUri)
            assertFalse(session.ui.enabled)
            assertEquals(setOf(a, b, invalid), grants)
            assertEquals(listOf(invalid), drops)
        } finally { session.close() }
    }

    @Test fun removalDoesNotRecreateAnUnreadableVault() {
        val file = dir.resolve("obsidian.sqlite")
        file.writeText("invalid ledger")
        saveFolder()
        removeFolder()
        assertTrue(a in grants)
        assertEquals("invalid ledger", file.readText())
    }

    @Test fun damagedRecordsAreNotEvidenceOfAnUnusedGrant() {
        chooseAndStop(a)
        ledger.parentFile!!.mkdirs()
        ledger.writeText("{")
        chooseAndStop(b)
        assertTrue(a in grants)
        assertTrue(ledger.delete())
        book.parentFile!!.mkdirs()
        book.writeText("name\tScreenshots\n")
        val c = tree("C")
        chooseAndStop(c)
        assertTrue(b in grants)
        book.writeText(encodeBook(ScreenshotBook(treeUri = c.toString())) + "tree\n")
        chooseAndStop(tree("D"))
        assertTrue(c in grants)
    }

    private class Trees(val note: File) : ContentProvider() {
        override fun onCreate() = true
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                           args: Array<out String>?, sort: String?) = MatrixCursor(projection).apply {
            val id = DocumentsContract.getDocumentId(uri)
            val directory = DocumentsContract.Document.MIME_TYPE_DIR
            if (uri.lastPathSegment == "children") {
                if (id != "config" && id != "invalid") addRow(arrayOf("config", ".obsidian", directory, null, null, 0))
                if (id == "A" && note.exists()) addRow(arrayOf("new", note.name, "text/markdown", 1000L, note.length(), 0))
            } else if (id == "new") {
                addRow(arrayOf("new", note.name, "text/markdown", 1000L, note.length(), 0))
            } else addRow(arrayOf(id, id, directory, null, null, 0))
        }
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            check(mode == "r" && uri.lastPathSegment == "new")
            return ParcelFileDescriptor.open(note, ParcelFileDescriptor.MODE_READ_ONLY)
        }
        override fun getType(uri: Uri) = "text/markdown"
        override fun insert(uri: Uri, values: ContentValues?): Uri? = error("write")
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = error("write")
        override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = error("write")
    }
}
