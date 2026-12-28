// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.persistence.room

import app.solstone.core.sources.WATCH_STREAM
import app.solstone.core.spool.ParsedManifest
import app.solstone.core.spool.parseManifest
import java.io.File
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.TRUNCATE_EXISTING
import java.nio.file.StandardOpenOption.WRITE
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

const val WATCH_RECEIPT_INTENTS_DIR = ".watch-receipts"

/**
 * Per-spool mutex serializing watch custody commits and watch spool-to-Room reconciliation so a
 * reconciler never observes a freshly sealed watch segment before its Room receipt transaction.
 */
object WatchSpoolCustodyLock {
    private val locks = ConcurrentHashMap<Path, ReentrantLock>()

    fun <T> withLock(spoolDir: Path, block: () -> T): T {
        val key = spoolDir.toAbsolutePath().normalize()
        val lock = locks.computeIfAbsent(key) { ReentrantLock() }
        return lock.withLock(block)
    }
}

data class WatchIntentFileDescriptor(
    val sourceId: String,
    val name: String,
    val sha256: String,
    val byteSize: Long,
    val mediaType: String,
)

data class WatchReceiptIntent(
    val bundleId: String,
    val sha256: String,
    val sealGeneration: Long,
    val day: String,
    val segment: String,
    val startEpochMs: Long,
    val endEpochMs: Long,
    val committedAt: Long,
    val zoneId: String,
    val utcOffsetSeconds: Int,
    val files: List<WatchIntentFileDescriptor>,
)

sealed interface IntentSegmentMatch {
    data object None : IntentSegmentMatch
    data class Verified(val segmentDir: Path, val segmentId: String, val parsed: ParsedManifest) : IntentSegmentMatch
    data class CorruptPayload(val segmentDir: Path, val segmentId: String) : IntentSegmentMatch
}

/**
 * Durable pre-seal receipt intents for watch bundles, stored under `<spoolDir>/.watch-receipts/`.
 * Written and fsynced before `FileSpoolWriter.seal()`, and deleted only after the Room receipt
 * transaction commits, closing the seal-to-Room crash window without modifying spool manifests.
 */
class WatchReceiptIntentStore(private val spoolDir: Path) {
    private val dir: Path = spoolDir.resolve(WATCH_RECEIPT_INTENTS_DIR)

    fun hasAnyFiles(): Boolean {
        if (!Files.isDirectory(dir)) return false
        return Files.newDirectoryStream(dir).use { stream ->
            stream.any { it.fileName.toString().endsWith(RECEIPT_SUFFIX) }
        }
    }

    fun write(intent: WatchReceiptIntent): Path {
        Files.createDirectories(dir)
        val target = pathFor(intent.bundleId)
        val temp = dir.resolve(".tmp-${UUID.randomUUID()}")
        try {
            val bytes = serialize(intent).toByteArray(Charsets.UTF_8)
            Files.newOutputStream(temp, CREATE, TRUNCATE_EXISTING, WRITE).use { out ->
                out.write(bytes)
                out.flush()
            }
            fsyncFile(temp)
            moveReplacing(temp, target)
            fsyncDirectoryBestEffort(dir)
            return target
        } catch (t: Throwable) {
            runCatching { Files.deleteIfExists(temp) }
            throw t
        }
    }

    fun read(bundleId: String): WatchReceiptIntent? {
        val path = pathFor(bundleId)
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) return null
        return parseFile(path)
    }

    fun listAll(): List<WatchReceiptIntent> {
        if (!Files.isDirectory(dir)) return emptyList()
        val files = Files.newDirectoryStream(dir).use { stream ->
            stream.filter { Files.isRegularFile(it, NOFOLLOW_LINKS) && it.fileName.toString().endsWith(RECEIPT_SUFFIX) }
                .sortedBy { it.fileName.toString() }
        }
        return files.mapNotNull(::parseFile)
    }

    fun delete(bundleId: String) {
        runCatching { Files.deleteIfExists(pathFor(bundleId)) }
    }

    fun pathFor(bundleId: String): Path = dir.resolve("${sha256StringHex(bundleId)}$RECEIPT_SUFFIX")

    companion object {
        private const val HEADER = "solstone-watch-receipt-intent-v1"
        private const val RECEIPT_SUFFIX = ".receipt"

        private val fileOrder = compareBy<WatchIntentFileDescriptor>({ it.sourceId }, { it.name })

        fun matchesManifest(
            intent: WatchReceiptIntent,
            dayDirName: String,
            parsed: ParsedManifest,
        ): Boolean {
            if (dayDirName != intent.day || parsed.manifest.key.day != intent.day) return false
            if (parsed.manifest.key.segment != intent.segment) return false
            if (parsed.startEpochMs != intent.startEpochMs || parsed.endEpochMs != intent.endEpochMs) return false
            if (parsed.zoneId != intent.zoneId || parsed.utcOffsetSeconds != intent.utcOffsetSeconds) return false
            val expected = intent.files.sortedWith(fileOrder)
            val actual = parsed.manifest.files.map { file ->
                WatchIntentFileDescriptor(
                    sourceId = file.sourceId,
                    name = file.name,
                    sha256 = file.sha256,
                    byteSize = file.byteSize,
                    mediaType = file.mediaType,
                )
            }.sortedWith(fileOrder)
            return expected == actual
        }

        fun verifyPayloadBytes(segmentDir: Path, intent: WatchReceiptIntent): Boolean {
            val normalizedDir = segmentDir.normalize()
            return intent.files.all { file ->
                if (file.name.isEmpty() || file.name.contains('/') || file.name.contains('\\')) return@all false
                val target = segmentDir.resolve(file.name)
                if (target.normalize().parent != normalizedDir) return@all false
                if (!Files.isRegularFile(target, NOFOLLOW_LINKS)) return@all false
                val size = runCatching { Files.size(target) }.getOrNull() ?: return@all false
                if (size != file.byteSize) return@all false
                val actualSha = runCatching { sha256FileHex(target) }.getOrNull() ?: return@all false
                actualSha.equals(file.sha256, ignoreCase = true)
            }
        }

        fun findMatchingUnclaimedSegmentDir(
            spoolDir: Path,
            intent: WatchReceiptIntent,
            dao: SegmentDao,
        ): IntentSegmentMatch {
            val streamDir = spoolDir.resolve(intent.day).resolve(WATCH_STREAM)
            if (!Files.isDirectory(streamDir)) return IntentSegmentMatch.None
            val candidates = Files.newDirectoryStream(streamDir).use { stream ->
                stream.filter { Files.isDirectory(it) }
                    .sortedBy { it.fileName.toString() }
            }
            var corrupt: IntentSegmentMatch.CorruptPayload? = null
            for (segmentDir in candidates) {
                val manifestPath = segmentDir.resolve("manifest")
                if (!Files.isRegularFile(manifestPath, NOFOLLOW_LINKS)) continue
                val dirSegment = segmentDir.fileName.toString()
                val segmentId = segmentRowId(intent.day, WATCH_STREAM, dirSegment)
                val existingReceipt = dao.receiptBySegmentId(segmentId)
                if (existingReceipt != null && existingReceipt.bundleId != intent.bundleId) continue
                val parsed = runCatching {
                    parseManifest(File(manifestPath.toString()).readText(Charsets.UTF_8))
                }.getOrNull() ?: continue
                if (!matchesManifest(intent, intent.day, parsed)) continue
                if (verifyPayloadBytes(segmentDir, intent)) {
                    return IntentSegmentMatch.Verified(segmentDir, segmentId, parsed)
                }
                if (corrupt == null) {
                    corrupt = IntentSegmentMatch.CorruptPayload(segmentDir, segmentId)
                }
            }
            return corrupt ?: IntentSegmentMatch.None
        }

        internal fun serialize(intent: WatchReceiptIntent): String = buildString {
            appendLine(HEADER)
            appendLine("bundle_id=${escape(intent.bundleId)}")
            appendLine("sha256=${escape(intent.sha256)}")
            appendLine("seal_generation=${intent.sealGeneration}")
            appendLine("day=${escape(intent.day)}")
            appendLine("segment=${escape(intent.segment)}")
            appendLine("start_epoch_ms=${intent.startEpochMs}")
            appendLine("end_epoch_ms=${intent.endEpochMs}")
            appendLine("committed_at=${intent.committedAt}")
            appendLine("zone_id=${escape(intent.zoneId)}")
            appendLine("utc_offset_seconds=${intent.utcOffsetSeconds}")
            appendLine("[files]")
            intent.files.sortedWith(fileOrder).forEach { file ->
                append(escape(file.sourceId)).append('\t')
                append(escape(file.name)).append('\t')
                append(escape(file.sha256)).append('\t')
                append(file.byteSize).append('\t')
                appendLine(escape(file.mediaType))
            }
        }

        internal fun parse(text: String): WatchReceiptIntent {
            val lines = text.lineSequence().filter { it.isNotEmpty() }.toList()
            require(lines.firstOrNull() == HEADER) { "missing watch receipt intent header" }
            val filesIndex = lines.indexOf("[files]")
            require(filesIndex > 0) { "missing [files] section" }
            val headers = lines.subList(1, filesIndex).associate { line ->
                val sep = line.indexOf('=')
                require(sep > 0) { "malformed header line: $line" }
                line.substring(0, sep) to unescape(line.substring(sep + 1))
            }
            fun req(name: String): String =
                headers[name] ?: throw IllegalArgumentException("missing header $name")
            val files = lines.subList(filesIndex + 1, lines.size).map { line ->
                val parts = line.split('\t').map(::unescape)
                require(parts.size == 5) { "malformed file row" }
                WatchIntentFileDescriptor(
                    sourceId = parts[0],
                    name = parts[1],
                    sha256 = parts[2],
                    byteSize = parts[3].toLong(),
                    mediaType = parts[4],
                )
            }
            require(files.isNotEmpty()) { "watch receipt intent has no files" }
            return WatchReceiptIntent(
                bundleId = req("bundle_id"),
                sha256 = req("sha256"),
                sealGeneration = req("seal_generation").toLong(),
                day = req("day"),
                segment = req("segment"),
                startEpochMs = req("start_epoch_ms").toLong(),
                endEpochMs = req("end_epoch_ms").toLong(),
                committedAt = req("committed_at").toLong(),
                zoneId = req("zone_id"),
                utcOffsetSeconds = req("utc_offset_seconds").toInt(),
                files = files,
            )
        }

        private fun parseFile(path: Path): WatchReceiptIntent? =
            runCatching { parse(File(path.toString()).readText(Charsets.UTF_8)) }.getOrNull()

        private fun escape(value: String): String = URLEncoder.encode(value, "UTF-8").replace("+", "%20")

        private fun unescape(value: String): String = URLDecoder.decode(value, "UTF-8")

        private fun moveReplacing(source: Path, target: Path) {
            try {
                Files.move(source, target, ATOMIC_MOVE, REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(source, target, REPLACE_EXISTING)
            }
        }

        private fun fsyncFile(path: Path) {
            FileChannel.open(path, WRITE).use { it.force(true) }
        }

        private fun fsyncDirectoryBestEffort(path: Path) {
            runCatching {
                FileChannel.open(path, READ).use { it.force(true) }
            }
        }

        private fun sha256StringHex(value: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }
        }

        private fun sha256FileHex(path: Path): String {
            val digest = MessageDigest.getInstance("SHA-256")
            Files.newInputStream(path).use { input ->
                val buffer = ByteArray(8192)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
