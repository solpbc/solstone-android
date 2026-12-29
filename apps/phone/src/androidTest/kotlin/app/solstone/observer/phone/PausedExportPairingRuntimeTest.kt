// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.solstone.core.crypto.sha256Hex
import app.solstone.core.pl.HttpResponse
import app.solstone.platform.work.syncStores
import app.solstone.testing.JournalLoopbackStandIn
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * A paused export after the process ended, resumed from its notification through the app's own stores,
 * pairing and connection.
 */
@RunWith(AndroidJUnit4::class)
class PausedExportPairingRuntimeTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val payload = "abcdefgh".encodeToByteArray()
    private val etag = "\"paused-tag\""
    private val path = "/app/export/api/ready/$EXPORT/download"
    private val state = File(context.filesDir, "export-download/active.json")
    private val first = JournalLoopbackStandIn()
    private val second = JournalLoopbackStandIn()
    private var previous: JournalExportTransferManager? = null

    @Before
    fun setUp() {
        resetObserverRuntime()
        resetPersistence(context)
        reset()
        previous = JournalExportTransferManager.setSingletonForTests(null)
        for (journal in listOf(first, second)) {
            journal.serve = { request ->
                val from = request.headers["range"]?.removePrefix("bytes=")?.removeSuffix("-")?.toInt()
                when {
                    request.path != path -> null
                    from == null -> HttpResponse(200, mapOf("ETag" to etag), payload)
                    else -> HttpResponse(
                        206,
                        mapOf("ETag" to etag, "Content-Range" to "bytes $from-${payload.lastIndex}/${payload.size}"),
                        payload.copyOfRange(from, payload.size),
                    )
                }
            }
        }
    }

    @After
    fun tearDown() {
        JournalExportTransferManager.setSingletonForTests(previous)
        first.close()
        second.close()
        resetObserverRuntime()
        runCatching { syncStores(context).publisher.forget() }
        reset()
    }

    private fun reset() {
        ExportDownloadScheduler.cancelJob(context)
        ExportDownloadNotification.cancelStandalone(context)
        provider("reset")
        state.delete()
    }

    private fun provider(method: String, document: String? = null) =
        context.contentResolver.call(TestExportDocumentsProvider.authorityUri(), method, document, null)

    private fun JournalLoopbackStandIn.exportRequests() =
        recordedRequests.filter { it.path.startsWith("/app/export/") }

    @Test
    fun resumeFromTheNotificationReachesOnlyTheJournalTheExportCameFrom() {
        // Replaced first, so no manager from the other case is left holding this pairing.
        for (replaced in listOf(true, false)) {
            val document = "seekable/paused-$replaced.zip"
            val uri = TestExportDocumentsProvider.documentUri(document)
            val pairing = installTestPairing(context, first)
            if (replaced) installTestPairing(context, second)
            context.contentResolver.openOutputStream(uri, "wt")!!.use { it.write(payload, 0, 3) }
            ExportStateStore(state).save(
                PersistedExportState(
                    exportId = EXPORT,
                    downloadPath = path,
                    filename = "paused.zip",
                    sizeBytes = payload.size.toLong(),
                    sha256 = sha256Hex(payload),
                    etag = etag,
                    mode = "full",
                    uriString = uri.toString(),
                    displayName = "paused.zip",
                    initialTransport = "local",
                    bytesWritten = 3L,
                    pauseReason = "paused",
                    ownsCreatedDocument = true,
                    written = WrittenPrefix(3L, sha256Hex(payload.copyOf(3))),
                    journal = pairing,
                ),
            )
            JournalExportTransferManager.setSingletonForTests(null)

            context.sendBroadcast(
                Intent(context, ExportDownloadActionReceiver::class.java)
                    .setAction(ExportDownloadActionReceiver.ACTION_RESUME_EXPORT)
                    .putExtra(ExportDownloadActionReceiver.EXTRA_EXPORT_ID, EXPORT),
            )
            if (replaced) {
                waitUntil("the first journal's partial is removed", 20_000) {
                    provider("wasDeleted", document)!!.getBoolean("deleted")
                }
                val manager = JournalExportTransferManager.get(context)
                assertEquals(JournalExportStatusSnapshot.IDLE, manager.currentSnapshot())
                assertFalse(state.exists())
                assertEquals(0, first.exportRequests().size)
            } else {
                waitUntil("the export is saved", 20_000) {
                    JournalExportTransferManager.get(context).currentSnapshot().phase == "saved"
                }
                val request = first.exportRequests().single()
                assertEquals(path, request.path)
                assertEquals("bytes=3-" to etag, request.headers["range"] to request.headers["if-range"])
                val saved = context.contentResolver.openInputStream(uri)!!.use { it.readBytes() }
                assertArrayEquals(payload, saved)
            }
            assertEquals("replaced=$replaced", 0, second.exportRequests().size)
        }
    }

    private companion object {
        const val EXPORT = "exp_paused"
    }
}
