// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import app.solstone.core.observer.IntakeRefusal
import app.solstone.core.pl.toJson
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.text.Normalizer
import java.util.Locale
import org.commonmark.node.*
import org.commonmark.parser.Parser

internal class IntakeFailure(val reason: IntakeRefusal) : IOException()
internal fun incomplete(): Nothing = throw IntakeFailure(IntakeRefusal.INCOMPLETE_NOTE)
internal const val NOTE_LIMIT = 128L * 1024 * 1024
internal const val BODY_LIMIT = 4L * 1024 * 1024
internal fun validNoteLeaf(name: String) = name.isNotEmpty() && !name.startsWith('.') &&
    name.none { it.isISOControl() || it in "/\\:?#%" } && name.toByteArray().size <= 1012

internal fun IntakeItem.Stream.readSource() = input ?: open?.invoke() ?: throw IntakeFailure(IntakeRefusal.UNREADABLE)

internal fun IntakeItem.Stream.copyBounded(target: File, limit: Long, reserve: (Long) -> Unit) {
    readSource().use { source ->
        target.outputStream().use { out ->
            val buffer = ByteArray(64 * 1024)
            var length = 0L
            while (true) {
                val n = source.read(buffer)
                if (n == -1) break
                length += n
                if (length > limit) throw IntakeFailure(IntakeRefusal.TOO_LARGE)
                reserve(n.toLong())
                out.write(buffer, 0, n)
            }
        }
    }
}

/** Resolve only Markdown references. No URI from the document is ever opened. */
internal fun possibleAttachment(text: String) = text.contains("Attachments/") || (text.contains('[') && text.contains("]("))

private data class NoteBody(val markdown: String, val refs: Set<String>)

private fun references(body: String, allowRootFiles: Boolean = false, flatFolder: Boolean = false): NoteBody {
    val root = Parser.builder().build().parse(body)
    val result = mutableSetOf<String>()
    var rewritten = false
    var count = 0
    var node: Node? = root
    while (node != null) {
        val dest = when (node) {
            is Image -> node.destination
            is Link -> node.destination
            is HtmlBlock, is HtmlInline -> incomplete()
            else -> null
        }
        if (dest != null) {
            if (++count > 8192 || node.parent is Link || node.parent is Image) incomplete()
            if (dest.startsWith("#") || listOf("https://", "http://", "mailto:").any(dest::startsWith)) {
                if (node is Image) incomplete()
            } else {
                val path = URLDecoder.decode(dest.replace("+", "%2B"), "UTF-8")
                val name = when {
                    path.startsWith("Attachments/") -> if (flatFolder) incomplete() else path.removePrefix("Attachments/")
                    allowRootFiles -> path.removePrefix("./")
                    else -> incomplete()
                }
                if (!validNoteLeaf(name)) incomplete()
                if (!path.startsWith("Attachments/")) {
                    val normalized = "Attachments/" + java.net.URLEncoder.encode(name, "UTF-8").replace("+", "%20")
                    if (node is Link) node.destination = normalized else (node as Image).destination = normalized
                    rewritten = true
                }
                result.add(name)
            }
        }
        if (node.firstChild != null) node = node.firstChild else {
            while (node != null && node.next == null) node = node.parent
            node = node?.next
        }
    }
    val markdown = if (rewritten) org.commonmark.renderer.markdown.MarkdownRenderer.builder().build().render(root) else body
    return NoteBody(markdown, result)
}

internal fun fileItem(file: File, name: String, mime: String) =
    IntakeItem.Stream(name, mime, "content", file.length(), open = { file.inputStream() })

/** Build exactly one declared document from a folder, or combine only referenced siblings from a share. */
internal fun prepareNote(items: List<IntakeItem>, scratch: File, folder: Boolean, reserve: (Long) -> Unit, flatFolder: Boolean = false): List<IntakeItem> {
    val bodyItem = items.filter { item ->
        when (item) {
            is IntakeItem.Stream -> item.label.endsWith(".md", true)
            is IntakeItem.Text -> possibleAttachment(item.text)
            else -> false
        }
    }.singleOrNull() ?: if (folder) throw IntakeFailure(IntakeRefusal.FOLDER) else return items
    if (!folder && items.size == 1 && bodyItem is IntakeItem.Stream) return items
    val title = when (bodyItem) {
        is IntakeItem.Text -> (bodyItem.title?.takeIf(::validNoteLeaf) ?: "note") + ".md"
        else -> bodyItem.label
    }
    val bodyFile = File.createTempFile("markdown-", ".tmp", scratch)
    val claimed = mutableSetOf<IntakeItem>(bodyItem)
    var fallback = bodyItem
    return try {
        when (bodyItem) {
            is IntakeItem.Stream -> bodyItem.copyBounded(bodyFile, BODY_LIMIT, reserve)
            is IntakeItem.Text -> {
                val bytes = bodyItem.text.toByteArray()
                if (bytes.size > BODY_LIMIT) throw IntakeFailure(IntakeRefusal.TOO_LARGE)
                reserve(bytes.size.toLong())
                bodyFile.writeBytes(bytes)
            }
            else -> incomplete()
        }
        if (bodyItem is IntakeItem.Stream) fallback = fileItem(bodyFile, title, "text/markdown").copy(handoff = bodyItem.handoff)
        val original = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bodyFile.readBytes())).toString()
        if (!folder && !possibleAttachment(original) && !original.contains("]:")) return items.map { if (it === bodyItem) fallback else it }
        val parsed = references(original, allowRootFiles = !folder || flatFolder, flatFolder = flatFolder)
        val refs = parsed.refs
        val markdown = parsed.markdown
        if (markdown != original) {
            val bytes = markdown.toByteArray()
            if (bytes.size > BODY_LIMIT) incomplete()
            reserve(bytes.size.toLong())
            bodyFile.writeBytes(bytes)
        }
        if (flatFolder && refs.isEmpty() && items.size > 1) throw IntakeFailure(IntakeRefusal.FOLDER)
        val assets = items.filterIsInstance<IntakeItem.Stream>().filter { it !== bodyItem && it.label in refs }
        claimed.addAll(assets)
        if (folder && claimed.size != items.size || refs.size != assets.size ||
            assets.map { it.label }.toSet() != refs || refs.size > 255 ||
            refs.map { Normalizer.normalize(it, Normalizer.Form.NFC).lowercase(Locale.ROOT) }.toSet().size != refs.size) incomplete()
        if (refs.isEmpty()) return items.map { if (it === bodyItem) fallback else it }
        if (!validNoteLeaf(title)) incomplete()
        val assetsByPath = mutableMapOf<String, File>()
        val renames = mutableMapOf<String, String>()
        val used = refs.map { it.lowercase(Locale.ROOT) }.toMutableSet()
        var total = bodyFile.length()
        val byteOrder = Comparator<String> { a, b ->
            val x = a.toByteArray()
            val y = b.toByteArray()
            var difference = 0
            for (i in 0 until minOf(x.size, y.size)) {
                difference = (x[i].toInt() and 255) - (y[i].toInt() and 255)
                if (difference != 0) break
            }
            if (difference == 0) x.size.compareTo(y.size) else difference
        }
        for (asset in assets.sortedWith(compareBy(byteOrder) { it.label })) {
            val staged = File.createTempFile("asset-", ".tmp", scratch)
            asset.copyBounded(staged, NOTE_LIMIT - total, reserve)
            if (staged.length() == 0L) incomplete()
            val converted = imageForNote(staged, asset.label, scratch, reserve)
            val name = if (converted == null) asset.label else jpegName(asset.label, used)
            if (name != asset.label) renames[asset.label] = name
            val stored = converted ?: staged
            if (converted != null) staged.delete()
            total += stored.length()
            assetsByPath["Attachments/" + name] = stored
        }
        if (renames.isNotEmpty()) {
            val doc = Parser.builder().build().parse(markdown)
            fun destination(url: String): String {
                val old = URLDecoder.decode(url.replace("+", "%2B"), "UTF-8")
                val new = if (old.startsWith("Attachments/")) renames[old.removePrefix("Attachments/")] else null
                return if (new == null) url else "Attachments/" + java.net.URLEncoder.encode(new, "UTF-8").replace("+", "%20")
            }
            doc.accept(object : AbstractVisitor() {
                override fun visit(image: Image) { image.destination = destination(image.destination); visitChildren(image) }
                override fun visit(link: Link) { link.destination = destination(link.destination); visitChildren(link) }
            })
            val rewritten = org.commonmark.renderer.markdown.MarkdownRenderer.builder().build().render(doc)
            val data = rewritten.toByteArray()
            if (data.size > BODY_LIMIT || references(rewritten).refs != assetsByPath.keys.map { it.removePrefix("Attachments/") }.toSet()) incomplete()
            total += data.size - bodyFile.length()
            reserve(data.size.toLong())
            bodyFile.writeBytes(data)
        }
        val files = linkedMapOf(title to bodyFile)
        assetsByPath.keys.sortedWith(byteOrder).forEach { files[it] = assetsByPath.getValue(it) }
        val manifest = toJson(mapOf("body" to title, "files" to files.map { (path, file) ->
            mapOf("path" to path, "size" to file.length())
        })).toByteArray()
        total += 12 + manifest.size
        if (manifest.size > 1024 * 1024 || total > NOTE_LIMIT) throw IntakeFailure(IntakeRefusal.TOO_LARGE)
        reserve(total)
        val packed = File.createTempFile("note-", ".solnote", scratch)
        DataOutputStream(packed.outputStream().buffered()).use { output ->
            output.writeBytes("SOLNOTE1")
            output.writeInt(manifest.size)
            output.write(manifest)
            files.values.forEach { file -> file.inputStream().use { it.copyTo(output) } }
        }
        val note = fileItem(packed, title.dropLast(3) + ".solnote", "application/octet-stream")
            .copy(handoff = (bodyItem as? IntakeItem.Stream)?.handoff)
        items.mapNotNull { if (it === bodyItem) note else it.takeUnless(claimed::contains) }
    } catch (e: Exception) {
        val failure = IntakeItem.Refused(title, (e as? IntakeFailure)?.reason ?: IntakeRefusal.INCOMPLETE_NOTE)
        if (folder) listOf(failure) else items.mapNotNull { if (it === bodyItem) failure else it.takeUnless(claimed::contains) }
    }
}
