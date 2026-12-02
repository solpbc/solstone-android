// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import app.solstone.core.observer.IntakeRefusal
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

private data class ExportEntry(val uri: Uri, val name: String, val type: String) {
    val directory get() = type == Document.MIME_TYPE_DIR
}

/** Only enumerate descendants of the single export selected or shared by its owner. */
internal fun ContentResolver.prepareExport(root: Uri, scratch: File, reserve: (Long) -> Unit): List<IntakeItem> {
    val tree = DocumentsContract.isTreeUri(root)
    fun children(parent: Uri, maximum: Int): List<ExportEntry> {
        val id = if (tree && parent.pathSegments.size == 2) DocumentsContract.getTreeDocumentId(parent)
            else DocumentsContract.getDocumentId(parent)
        val authority = parent.authority ?: incomplete()
        val listing = if (tree) DocumentsContract.buildChildDocumentsUriUsingTree(root, id)
            else DocumentsContract.buildChildDocumentsUri(authority, id)
        val cols = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE)
        return providerMetadata { signal ->
            query(listing, cols, null, null, null, signal)?.use { cursor ->
                buildList {
                    while (cursor.moveToNext()) {
                        if (size >= maximum) throw IntakeFailure(IntakeRefusal.FOLDER)
                        val childId = cursor.getString(0) ?: incomplete()
                        val name = cursor.getString(1) ?: incomplete()
                        if (!validNoteLeaf(name)) incomplete()
                        val child = if (tree) DocumentsContract.buildDocumentUriUsingTree(root, childId)
                            else DocumentsContract.buildDocumentUri(authority, childId)
                        add(ExportEntry(child, name, cursor.getString(2) ?: "application/octet-stream"))
                    }
                }
            } ?: throw IntakeFailure(IntakeRefusal.UNREADABLE)
        }
    }
    fun stream(entry: ExportEntry): IntakeItem.Stream {
        if (entry.directory) incomplete()
        return IntakeItem.Stream(entry.name, entry.type, "content", null, open = { openProviderImport(entry.uri) })
    }
    var entries = children(root, 256)
    entries.singleOrNull()?.takeIf { it.name == "AppleJournalEntries" && it.directory }?.let { entries = children(it.uri, 16) }
    val htmlDir = entries.singleOrNull { it.name == "Entries" && it.directory }
    if (htmlDir != null) {
        if (entries.any { it.name !in setOf("Entries", "Resources", "index.html") }) throw IntakeFailure(IntakeRefusal.FOLDER)
        val pages = children(htmlDir.uri, 8192)
        val html = pages.filter { !it.directory && it.name.endsWith(".html", true) }
        if (html.isEmpty() || html.size != pages.size) throw IntakeFailure(IntakeRefusal.FOLDER)
        val recognized = html.take(4).any { entry ->
            val sample = stream(entry).readSource().use { it.bufferedReader().readTextPrefix(64 * 1024) }
            (sample.contains("class=\"pageContainer\"") || sample.contains("class='pageContainer'")) &&
                listOf("pageHeader", "bodyText", "assetGrid", "reflectionPrompt").any(sample::contains)
        }
        if (!recognized) throw IntakeFailure(IntakeRefusal.FOLDER)
        val files = html.map { "Entries/" + it.name to it }.toMutableList()
        entries.singleOrNull { it.name == "Resources" && it.directory }?.let { dir ->
            children(dir.uri, 8192).forEach { files += "Resources/" + it.name to it }
        }
        entries.singleOrNull { it.name == "index.html" }?.let { files += it.name to it }
        val zip = File.createTempFile("journal-", ".zip", scratch)
        var remaining = app.solstone.core.observer.INTAKE_MAX_BYTES
        ZipOutputStream(zip.outputStream().buffered()).use { output ->
            for ((name, entry) in files) {
                output.putNextEntry(ZipEntry(name))
                stream(entry).readSource().use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        remaining -= n
                        if (remaining < 0) throw IntakeFailure(IntakeRefusal.TOO_LARGE)
                        reserve(n.toLong())
                        output.write(buffer, 0, n)
                    }
                }
                output.closeEntry()
            }
        }
        return listOf(fileItem(zip, "AppleJournalEntries.zip", "application/zip"))
    }
    val md = entries.singleOrNull { !it.directory && it.name.endsWith(".md", true) } ?: throw IntakeFailure(IntakeRefusal.FOLDER)
    val assets = entries.singleOrNull { it.directory && it.name == "Attachments" }
    if (assets != null && entries.size != 2 || entries.any { it.directory && it != assets }) throw IntakeFailure(IntakeRefusal.FOLDER)
    val siblings = if (assets != null) children(assets.uri, 255) else entries.filter { it != md }
    val files = listOf(stream(md)) + siblings.map(::stream)
    return prepareNote(files, scratch, true, reserve, flatFolder = assets == null)
}

private fun java.io.Reader.readTextPrefix(limit: Int): String {
    val chars = CharArray(limit)
    var offset = 0
    while (offset < limit) {
        val n = read(chars, offset, limit - offset)
        if (n < 0) break
        offset += n
    }
    return String(chars, 0, offset)
}
