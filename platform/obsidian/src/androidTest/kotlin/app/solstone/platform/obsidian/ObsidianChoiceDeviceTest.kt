// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc
package app.solstone.platform.obsidian

import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import app.solstone.core.pl.HttpResponse
import app.solstone.core.pl.PlHttpClient
import app.solstone.platform.foldersync.SafFolder
import app.solstone.platform.persistence.room.SolstonePersistenceDatabase
import java.io.File
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class ObsidianChoiceDeviceTest {
    private lateinit var files: File
    private lateinit var context: Context
    private lateinit var database: SolstonePersistenceDatabase
    private lateinit var provider: VaultProvider
    private lateinit var session: ObsidianSession
    @Volatile private var enabled = true
    @Volatile private var canSaveWish = true

    @Before fun setUp() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        files = Files.createTempDirectory(app.cacheDir.toPath(), "obsidian-choice-").toFile()
        context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = files
            override fun getNoBackupFilesDir(): File = files.resolve("no-backup").apply { mkdirs() }
        }
        database = Room.inMemoryDatabaseBuilder(app, SolstonePersistenceDatabase::class.java).build()
        provider = VaultProvider().apply {
            attachInfo(app, ProviderInfo().apply {
                authority = TREE.authority
                exported = false
                applicationInfo = app.applicationInfo
            })
        }
        repeat(20) { provider.notes["note-$it"] = files.resolve("note-$it.md").apply { writeText("note $it") } }
        SqliteObsidianLedger(context).use { ledger ->
            ledger.put(SqliteObsidianLedger.GLOBAL_ROOT, "settings", "root", "notes")
            ledger.put("notes", "meta", "uri", TREE.toString())
            ledger.put("notes", "meta", "vault", "Notes")
        }
        openSession()
    }

    @After fun tearDown() {
        session.close()
        database.close()
        files.deleteRecursively()
    }

    private fun openSession() {
        session = ObsidianSession(
            context = context,
            database = database,
            spoolDir = files.resolve("spool").toPath(),
            wishOn = { enabled },
            setEnabled = { if (canSaveWish) enabled = it; canSaveWish },
            ownerStopWitness = { null },
            onSealed = {},
            onChanged = {},
            safFolder = SafFolder(ContentResolver.wrap(provider)) { it == TREE },
        )
    }

    private fun reopenSession() {
        session.close()
        openSession()
        session.runCheckBlocking { false }
    }

    private fun waitUntil(label: String, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000L
        while (!predicate()) {
            assertTrue("timed out waiting for: $label", System.currentTimeMillis() < deadline)
            Thread.sleep(25)
        }
    }

    @Test fun offThatCantBeSavedCountsAndIsSavedAtALaterCheck() {
        canSaveWish = false
        session.turnOff()
        // The background check still comes, although nothing is on.
        assertTrue(session.runCheckBlocking { false })
        assertFalse(session.ui.enabled)
        assertTrue(session.ui.isChoiceUnsaved)
        assertTrue(provider.opened.isEmpty())

        canSaveWish = true
        assertTrue(session.runCheckBlocking { false })
        assertFalse(session.ui.isChoiceUnsaved)
        reopenSession()
        assertFalse(session.ui.enabled)
        assertTrue(provider.opened.isEmpty())
    }

    @Test fun aPauseThatCantBeSavedCountsAndIsSavedAtALaterCheck() {
        fun change(sql: String) = SqliteObsidianLedger(context).use { it.writableDatabase.execSQL(sql) }
        change(
            "CREATE TRIGGER in_the_way BEFORE INSERT ON records WHEN NEW.key = 'paused' " +
                "BEGIN SELECT RAISE(ABORT, 'in the way'); END",
        )
        session.pause()
        session.runCheckBlocking { false }
        assertTrue(session.ui.paused && session.ui.isChoiceUnsaved)

        change("DROP TRIGGER in_the_way")
        session.runCheckBlocking { false }
        assertFalse(session.ui.isChoiceUnsaved)
        reopenSession()
        assertTrue(session.ui.paused)
    }

    @Test fun aPauseDoesntWaitForTheRestOfALongLook() {
        provider.onOpen = {
            if (provider.opened.size == 1) {
                session.pause()
                session.onForeground(false)
            }
        }
        session.check()
        waitUntil("paused") { session.ui.paused }
        assertEquals(1, provider.opened.size)
        session.runCheckBlocking { false }
        assertEquals("the next look finds the rest", provider.notes.keys, provider.opened)
    }

    @Test fun whatAPauseKeepsIsHeldUntilItCanBeCounted() {
        fun counted() = database.segmentDao().pendingCount("obsidian")
        session.pause()
        session.runCheckBlocking { false }
        assertTrue(session.ui.paused)
        assertEquals(provider.notes.size, session.ui.pending)
        assertEquals("nothing is in the spool for status to count", 0, counted())
        assertTrue(session.ui.holdsBack)
        reopenSession()
        assertTrue("a restart keeps it", session.ui.holdsBack)

        session.resume()
        waitUntil("resumed") { !session.ui.paused }
        session.runCheckBlocking { false }
        assertEquals(1, counted())
        assertFalse("it is counted as waiting instead", session.ui.holdsBack)
    }

    @Test fun tooLargeSetsRefusedWhileUnavailableDoesNotAndPreScanHoldsBack() {
        // Freshly enabled vault with no last_scan yet holds back until scanned and spooled.
        waitUntil("initial refresh") { session.ui.configured && session.ui.enabled }
        assertTrue(session.ui.holdsBack)

        // Make one note oversized so scan records tooLarge = 1.
        provider.notes["huge"] = files.resolve("huge.md").apply {
            writeBytes(ByteArray(app.solstone.core.obsidian.OBSIDIAN_MAX_TEXT_BYTES + 16) { 'a'.code.toByte() })
        }
        assertTrue(session.runCheckBlocking { false })
        assertTrue(session.hasRefused())
        assertFalse(session.ui.holdsBack)

        // Restarting setup clears stale too_large and re-arms pre-scan holdsBack.
        assertTrue(session.restartFirstSetup())
        assertFalse(session.hasRefused())
        assertTrue(session.ui.holdsBack)

        // Turning off clears both holdsBack and hasRefused.
        session.turnOff()
        waitUntil("off") { !session.ui.enabled }
        assertFalse(session.ui.holdsBack)
        assertFalse(session.hasRefused())

        // Re-enable with only an Unavailable note (unreadable file) and no oversized note:
        // unavailable does NOT set hasRefused().
        provider.notes.remove("huge")
        provider.notes["unreadable"] = files.resolve("missing-target.md")
        session.turnOn()
        waitUntil("on") { session.ui.enabled }
        assertTrue(session.runCheckBlocking { false })
        assertEquals(1, session.ui.unavailable)
        assertEquals(0, session.ui.tooLarge)
        assertFalse(session.hasRefused())
    }

    @Test fun offDoesntWaitForAJournalThatDoesntAnswer() {
        val asked = CountDownLatch(1)
        val answer = CountDownLatch(1)
        val client = object : PlHttpClient {
            override fun request(
                method: String,
                path: String,
                headers: Map<String, String>,
                body: ByteArray?,
                maxResponseBytes: Int,
            ): HttpResponse {
                asked.countDown()
                answer.await(30, TimeUnit.SECONDS)
                return HttpResponse(200, emptyMap(), """{"capabilities":["obsidian"]}""".toByteArray())
            }
        }
        val maySend = AtomicReference<Boolean>()
        val sender = thread { maySend.set(session.prepareDelivery(client, pairingCurrent = { true })) }
        try {
            assertTrue(asked.await(5, TimeUnit.SECONDS))
            session.turnOff()
            waitUntil("off") { !enabled }
        } finally {
            answer.countDown()
            sender.join()
        }
        assertEquals(false, maySend.get())
    }

    private class VaultProvider : ContentProvider() {
        val notes = linkedMapOf<String, File>()
        val opened: MutableSet<String> = Collections.synchronizedSet(LinkedHashSet())
        @Volatile var onOpen: () -> Unit = {}

        override fun onCreate() = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor {
            val rows = MatrixCursor(projection)
            fun addFolder(id: String, name: String) =
                rows.addRow(arrayOf<Any?>(id, name, DocumentsContract.Document.MIME_TYPE_DIR, null, null, 0))
            fun addNote(id: String, file: File) =
                rows.addRow(arrayOf<Any?>(id, file.name, "text/markdown", 1_795_000_000_000L, file.length(), 0))
            val id = uri.lastPathSegment
            if (id == "children") {
                if (uri.pathSegments[uri.pathSegments.lastIndex - 1] == ROOT) {
                    addFolder("config", ".obsidian")
                    for ((noteId, file) in notes) addNote(noteId, file)
                }
            } else if (id == ROOT) {
                addFolder(ROOT, "Notes")
            } else {
                notes[id]?.let { addNote(id!!, it) }
            }
            return rows
        }

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
            val id = uri.lastPathSegment ?: return null
            val file = notes[id] ?: return null
            if (opened.add(id)) onOpen()
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        }

        override fun getType(uri: Uri): String = "text/markdown"
        override fun insert(uri: Uri, values: ContentValues?): Uri? = error("vault write")
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?): Int = error("vault write")
        override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int = error("vault write")
    }

    private companion object {
        const val ROOT = "primary:Notes"
        val TREE: Uri = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ANotes")
    }
}
