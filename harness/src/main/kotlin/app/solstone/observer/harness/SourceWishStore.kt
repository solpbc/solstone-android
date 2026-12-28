// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.harness

import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.WRITE

enum class WishStoreReadFailureKind {
    /** An OS or I/O failure prevented reading the file; retrying the read may succeed. */
    IO_ERROR,

    /** File bytes were read, but the encoding or every non-blank line was malformed. */
    DAMAGED_CONTENT,
}

/**
 * What a read of the wish store found.
 *
 * 🔴 **[Absent] and [Unreadable] are NOT the same answer, and collapsing them is a data-loss bug
 * waiting on a feature.** A missing file means no switch has ever been expressed on this install.
 * An unreadable existing file fails closed for every source without overwriting the file and
 * carries a sanitized diagnostic detail so the owner can inspect the actual failure and recover.
 */
sealed interface WishStoreState {
    /** The store was read. May legitimately be empty if it was written empty. */
    data class Loaded(val wishes: Map<String, SourceWish>) : WishStoreState

    /** No store yet — a genuine "no wish has ever been expressed on this install". */
    data object Absent : WishStoreState

    /** A store exists and could not be read. ⛔ Never treat this as [Absent]. */
    data class Unreadable(
        val kind: WishStoreReadFailureKind = WishStoreReadFailureKind.IO_ERROR,
        val detail: String = "",
    ) : WishStoreState
}

sealed interface WishSaveOutcome {
    data object Committed : WishSaveOutcome
    data class OriginalIntact(val detail: String? = null) : WishSaveOutcome
    data class Uncertain(val detail: String? = null) : WishSaveOutcome
}

interface SourceWishStore {
    fun read(): WishStoreState
    fun saveAll(wishes: Map<String, SourceWish>): WishSaveOutcome
}

class InMemorySourceWishStore(
    initial: Map<String, SourceWish> = emptyMap(),
) : SourceWishStore {
    private val wishes = LinkedHashMap<String, SourceWish>(initial)

    override fun read(): WishStoreState =
        if (absent) WishStoreState.Absent else WishStoreState.Loaded(LinkedHashMap(wishes))

    private var absent: Boolean = initial.isEmpty()

    override fun saveAll(wishes: Map<String, SourceWish>): WishSaveOutcome {
        this.wishes.clear()
        this.wishes.putAll(wishes)
        absent = false
        return WishSaveOutcome.Committed
    }
}

private data class DamagedWishLine(
    val lineNumber: Int,
    val sourceId: String?,
    val faultKind: String,
)

private const val MAX_SANITIZED_ERROR_LENGTH = 240
private val UNIX_ABS_PATH_REGEX = Regex("""(?<![A-Za-z0-9_])/(?:[^\s:,)'"`]+/)+[^\s:,)'"`]*""")
private val WINDOWS_ABS_PATH_REGEX = Regex("""[A-Za-z]:\\[^\s:,)'"`]+""")
private val URI_REGEX = Regex("""(?i)\b(?:file|content|https?)://\S+""")
private val LABELED_SECRET_REGEX = Regex("""(?i)\b(token|key|password|secret|auth|authorization)\s*([=:])\s*\S+""")
private val IPV4_PORT_REGEX = Regex("""\b\d{1,3}(?:\.\d{1,3}){3}(?::\d+)?\b""")
private val HIGH_ENTROPY_TOKEN_REGEX = Regex("""\b(?=[A-Za-z0-9+/=_-]*\d)[A-Za-z0-9+/=_-]{24,}\b""")
private val CONTROL_CHARS_REGEX = Regex("""[\u0000-\u001F\u007F-\u009F]""")
private val MULTI_SPACE_REGEX = Regex("""\s+""")

/**
 * Formats a caught exception for owner-facing technical details without leaking local filesystem
 * paths, URIs, network addresses, or credential-like tokens.
 *
 * The exception class name prefix is preserved verbatim and never subjected to token redaction.
 */
fun sanitizeWishStoreError(error: Throwable, file: File? = null): String {
    val className = error.javaClass.simpleName.ifBlank { "Error" }
    val rawMessage = error.message.orEmpty()
    val cleaned = sanitizeErrorMessageBody(rawMessage, file)
    if (cleaned.isEmpty()) return className
    val combined = "$className: $cleaned"
    return if (combined.length <= MAX_SANITIZED_ERROR_LENGTH) {
        combined
    } else {
        combined.take(MAX_SANITIZED_ERROR_LENGTH - 1).trimEnd() + "…"
    }
}

internal fun sanitizeErrorMessageBody(rawMessage: String, file: File? = null): String {
    if (rawMessage.isBlank()) return ""
    var body = rawMessage
    if (file != null) {
        listOfNotNull(file.absolutePath, file.path, file.parent)
            .filter(String::isNotBlank)
            .sortedByDescending(String::length)
            .forEach { sensitive -> body = body.replace(sensitive, "") }
    }
    body = URI_REGEX.replace(body, "[redacted]")
    body = UNIX_ABS_PATH_REGEX.replace(body, "")
    body = WINDOWS_ABS_PATH_REGEX.replace(body, "")
    body = LABELED_SECRET_REGEX.replace(body) { "${it.groupValues[1]}${it.groupValues[2]}[redacted]" }
    body = IPV4_PORT_REGEX.replace(body, "[redacted]")
    body = HIGH_ENTROPY_TOKEN_REGEX.replace(body, "[redacted]")
    body = CONTROL_CHARS_REGEX.replace(body, " ")
    body = MULTI_SPACE_REGEX.replace(body, " ").trim()
    while (body.startsWith(":") || body.startsWith("-") || body.startsWith(",")) {
        body = body.drop(1).trim()
    }
    body = body.replace(": :", ":").replace("  ", " ").trim()
    if (body == "()") return ""
    return body
}

private fun formatDamagedLinesDetail(damaged: List<DamagedWishLine>): String {
    if (damaged.size == 1) {
        val only = damaged.single()
        return "parse error: 1 unreadable line (line ${only.lineNumber}: ${only.faultKind})"
    }
    if (damaged.size <= 5) {
        val lines = damaged.joinToString(", ") { it.lineNumber.toString() }
        return "parse error: ${damaged.size} unreadable lines (lines $lines)"
    }
    return "parse error: ${damaged.size} unreadable lines (first at line ${damaged.first().lineNumber})"
}

class FileSourceWishStore(
    private val file: File,
    private val nio: NioOps = RealNioOps,
) : SourceWishStore {
    interface NioOps {
        fun createDirectories(dir: Path)
        fun createTempFile(dir: Path, prefix: String, suffix: String): Path
        fun write(path: Path, bytes: ByteArray)
        fun force(path: Path)
        fun moveAtomic(source: Path, target: Path)
        fun moveReplace(source: Path, target: Path)
    }

    object RealNioOps : NioOps {
        override fun createDirectories(dir: Path) { Files.createDirectories(dir) }
        override fun createTempFile(dir: Path, prefix: String, suffix: String): Path =
            Files.createTempFile(dir, prefix, suffix)
        override fun write(path: Path, bytes: ByteArray) { Files.write(path, bytes) }
        override fun force(path: Path) {
            FileChannel.open(path, WRITE).use { it.force(true) }
        }
        override fun moveAtomic(source: Path, target: Path) {
            Files.move(source, target, REPLACE_EXISTING, ATOMIC_MOVE)
        }
        override fun moveReplace(source: Path, target: Path) {
            Files.move(source, target, REPLACE_EXISTING)
        }
    }

    override fun read(): WishStoreState {
        // ⛔ These two returns were one line and the same value. A store that exists and will not
        // read is not a store with nothing in it.
        if (!file.exists()) return WishStoreState.Absent
        val text = try {
            val bytes = Files.readAllBytes(file.toPath())
            val decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (error: CharacterCodingException) {
            return WishStoreState.Unreadable(
                kind = WishStoreReadFailureKind.DAMAGED_CONTENT,
                detail = sanitizeWishStoreError(error, file),
            )
        } catch (error: Throwable) {
            return WishStoreState.Unreadable(
                kind = WishStoreReadFailureKind.IO_ERROR,
                detail = sanitizeWishStoreError(error, file),
            )
        }
        val loaded = LinkedHashMap<String, SourceWish>()
        val damaged = mutableListOf<DamagedWishLine>()
        var lineNumber = 0
        text.lineSequence().forEach { rawLine ->
            lineNumber++
            val line = rawLine.trim()
            if (line.isEmpty()) return@forEach
            val tabIndex = line.indexOf('\t')
            if (tabIndex < 0) {
                damaged += DamagedWishLine(lineNumber, sourceId = line.takeIf(String::isNotBlank), faultKind = "missing tab separator")
                return@forEach
            }
            val id = line.substring(0, tabIndex).trim()
            if (id.isEmpty()) {
                damaged += DamagedWishLine(lineNumber, sourceId = null, faultKind = "empty source id")
                return@forEach
            }
            when (line.substring(tabIndex + 1).trim()) {
                "On" -> loaded[id] = SourceWish.On
                "Off" -> loaded[id] = SourceWish.Off
                else -> damaged += DamagedWishLine(lineNumber, sourceId = id, faultKind = "unknown value")
            }
        }
        if (loaded.isEmpty() && damaged.isNotEmpty()) {
            return WishStoreState.Unreadable(
                kind = WishStoreReadFailureKind.DAMAGED_CONTENT,
                detail = formatDamagedLinesDetail(damaged),
            )
        }
        // A line that names a source and lost its value may have been an `Off`. Left out, a granted
        // permission would turn that source on.
        damaged.forEach { entry ->
            entry.sourceId?.let { loaded.putIfAbsent(it, SourceWish.Off) }
        }
        return WishStoreState.Loaded(loaded)
    }

    override fun saveAll(wishes: Map<String, SourceWish>): WishSaveOutcome {
        val body = buildString {
            wishes.forEach { (id, wish) ->
                append(id)
                append('\t')
                append(wish.name)
                append('\n')
            }
        }
        return atomicWrite(file, body.toByteArray(StandardCharsets.UTF_8), nio)
    }

    private companion object {
        fun atomicWrite(target: File, bytes: ByteArray, nio: NioOps): WishSaveOutcome {
            val parent = target.absoluteFile.parentFile ?: error("wish-store path has no parent")
            val targetPath = target.toPath()
            var temp: Path? = null
            try {
                nio.createDirectories(parent.toPath())
                val created = nio.createTempFile(parent.toPath(), "source-wishes", ".tmp")
                temp = created
                nio.write(created, bytes)
                nio.force(created)
            } catch (error: Throwable) {
                temp?.let { runCatching { Files.deleteIfExists(it) } }
                return WishSaveOutcome.OriginalIntact(detail = "write failed: ${sanitizeWishStoreError(error, target)}")
            }

            val targetExisted = target.exists()
            val targetSnapshot = if (targetExisted) {
                runCatching { Files.readAllBytes(targetPath) }.getOrNull()
            } else {
                null
            }

            try {
                try {
                    nio.moveAtomic(temp, targetPath)
                } catch (_: AtomicMoveNotSupportedException) {
                    nio.moveReplace(temp, targetPath)
                }
                temp = null
                return WishSaveOutcome.Committed
            } catch (error: Throwable) {
                temp?.let { runCatching { Files.deleteIfExists(it) } }
                val writeDetail = "write failed: ${sanitizeWishStoreError(error, target)}"
                if (!targetExisted) {
                    if (!target.exists()) return WishSaveOutcome.OriginalIntact(detail = writeDetail)
                } else {
                    val currentBytes = runCatching { Files.readAllBytes(targetPath) }.getOrNull()
                    if (currentBytes != null && currentBytes.contentEquals(targetSnapshot)) {
                        return WishSaveOutcome.OriginalIntact(detail = writeDetail)
                    }
                }
                val currentBytes = runCatching { Files.readAllBytes(targetPath) }.getOrNull()
                if (currentBytes != null && currentBytes.contentEquals(bytes)) {
                    return WishSaveOutcome.Committed
                }
                return WishSaveOutcome.Uncertain(detail = writeDetail)
            }
        }
    }
}
