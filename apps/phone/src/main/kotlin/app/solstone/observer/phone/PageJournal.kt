// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import app.solstone.core.identity.PairingGeneration
import app.solstone.core.identity.PairingGraphSnapshot
import app.solstone.core.model.IdentityState
import app.solstone.core.pl.browser.BrowserResponseSink
import app.solstone.core.pl.browser.JournalBrowserIdentityException
import app.solstone.core.pl.browser.JournalBrowserUpstream
import app.solstone.core.pl.browser.JournalBrowserUpstreamFactory
import app.solstone.core.pl.parseJson
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.io.OutputStream

/** The journal a page was opened on. It never answers for one paired later. */
internal class PageJournal(
    val pairing: PairingGeneration,
    val stillCurrent: () -> Boolean,
    val open: () -> JournalBrowserUpstream,
    private val awaitReconnect: (() -> Boolean)? = null,
) {
    // Files can return before the foreground reconnect finishes. Wait only on the save worker,
    // before sending a request. A failed request is never repeated.
    fun openDownload(): JournalBrowserUpstream = try {
        open()
    } catch (failure: IOException) {
        if (failure is JournalBrowserIdentityException || awaitReconnect == null ||
            !stillCurrent() || !awaitReconnect.invoke() || !stillCurrent()
        ) throw failure
        open()
    }
}

/** A page [host] admitted [viewer] to, for as long as that admission stands. */
internal fun keyedPageJournal(host: KeyedJournalBrowserHost, viewer: KeyedViewer): PageJournal {
    fun current() = !AgeSignalGate.closed() && host.pairingStillCurrent(viewer.pairing, viewer.sessionEpoch)
    return PageJournal(
        pairing = viewer.pairing,
        stillCurrent = ::current,
        open = { host.browserUpstream(viewer.pairing, viewer.sessionEpoch) },
        awaitReconnect = {
            runBlocking {
                withTimeoutOrNull(10_000L) {
                    host.viewerChanges.firstOrNull { it != null || !current() }
                } == viewer
            }
        },
    )
}

/** A page opened on [pairing], for as long as [current] holds it and the journal hasn't revoked it. */
internal fun committedPageJournal(
    pairing: PairingGeneration,
    current: () -> PairingGraphSnapshot,
    upstreams: JournalBrowserUpstreamFactory,
) = PageJournal(
    pairing = pairing,
    stillCurrent = {
        val held = current() as? PairingGraphSnapshot.Committed
        held != null && held.pairing == pairing && held.home.state == IdentityState.PAIRED
    },
    open = upstreams::open,
)

/**
 * Whether this page's journal made the export in [saved], which an earlier version saved without
 * naming its journal. The question carries nothing about it: the journal answers a phone only about
 * that phone's own export. Null when the answer settles nothing. Call off the main thread.
 */
internal fun PageJournal.madeExport(saved: PersistedExportState): Boolean? {
    if (!stillCurrent()) return null
    val upstream = open()
    val response = try {
        if (!stillCurrent()) return null
        upstream.request("GET", "/app/export/api/state", emptyMap(), null)
    } finally {
        runCatching { upstream.close() }
    }
    if (!stillCurrent() || response.status != 200) return null
    val state = parseJson(response.bodyText()) as? Map<*, *> ?: return null
    return when (state["status"]) {
        "ready" -> {
            val ready = (state["ready"] as? Map<*, *>)?.let { JournalExportStartRequest.parse(it) } ?: return null
            ready.exportId == saved.exportId && ready.downloadPath == saved.downloadPath &&
                ready.sizeBytes == saved.sizeBytes && ready.sha256 == saved.sha256 && ready.etag == saved.etag
        }
        // The journal keeps one export, and none is ready when it says any of these to the phone it made one for.
        "idle", "preparing", "expired", "failed", "cancelled", "erased_invalidated" -> false
        else -> null
    }
}

/**
 * Saves one file from a journal page into the document the owner picked. True only when the whole
 * file came from [journal] and the provider kept it. After a failure, a document that was empty when
 * picked is removed, as long as it holds nothing but what this save put there. One that held something
 * is untouched until the first byte that replaces it arrives.
 */
internal fun savePageDownload(journal: PageJournal, path: String, destination: ExportDestination): Boolean {
    val pickedEmpty = runCatching { destination.currentSizeBytes() }.getOrNull() == 0L
    val digest = sha256()
    var stored = 0L
    var unfinished = ByteArray(0)
    var writer: OutputStream? = null
    var accepted = false
    var complete = false
    fun requireCurrent() {
        if (!journal.stillCurrent()) throw IOException("The page's journal is no longer paired")
    }
    // Opening empties the document, so it waits for the first byte, or for the end of an empty file.
    fun startWriting(): OutputStream {
        requireCurrent()
        if (pickedEmpty) requireExportSize(destination.currentSizeBytes(), 0L)
        return destination.openWriterAt(0L, truncate = true).also { writer = it }
    }
    try {
        requireCurrent()
        val upstream = journal.openDownload()
        try {
            // Opening takes whichever pairing is stored by then. Another journal is not even told the path.
            requireCurrent()
            upstream.requestStreaming(
                method = "GET",
                path = path,
                headers = emptyList(),
                bodySource = null,
                responseSink = object : BrowserResponseSink {
                    override fun onStatusAndHeaders(status: Int, reason: String, headers: List<Pair<String, String>>) {
                        requireCurrent()
                        if (status !in 200..299) throw IOException("download returned HTTP $status")
                        accepted = true
                    }

                    override fun onBodyChunk(chunk: ByteArray, offset: Int, length: Int) {
                        if (!accepted || length <= 0) return
                        val out = writer ?: startWriting()
                        try {
                            out.write(chunk, offset, length)
                        } catch (e: Throwable) {
                            unfinished = chunk.copyOfRange(offset, offset + length)
                            throw e
                        }
                        digest.update(chunk, offset, length)
                        stored += length.toLong()
                    }

                    override fun onComplete() {
                        complete = true
                    }
                },
            )
        } finally {
            runCatching { upstream.close() }
        }
        if (!accepted || !complete) throw IOException("The download ended early")
        val out = writer ?: startWriting()
        writer = null
        out.finishWriting()
        val size = destination.currentSizeBytes()
        if (size != null && size != stored) throw IOException("The provider kept $size of $stored bytes")
        requireCurrent()
        return true
    } catch (_: Throwable) {
        runCatching { writer?.close() }
        if (pickedEmpty) {
            destination.proveOwned(WrittenPrefix(stored, digest.hex()), unfinished)
                ?.let(destination::deleteIfUnchanged)
        }
        return false
    }
}
