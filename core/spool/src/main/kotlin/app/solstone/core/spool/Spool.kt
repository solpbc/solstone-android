// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.spool

import app.solstone.core.model.BundleFile
import app.solstone.core.model.BundleManifest
import app.solstone.core.model.GapEvent
import app.solstone.core.model.SegmentKey
import app.solstone.core.segment.SealedSegment
import app.solstone.core.segment.SegmentPayload
import java.io.InputStream
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest

enum class SealState { DRAFT, WRITING_PAYLOADS, WRITING_MANIFEST, SEALED, FAILED }

interface PayloadBytesProvider {
    fun open(payload: SegmentPayload): InputStream

    fun release(payload: SegmentPayload) {}

    fun discardUncommitted(payload: SegmentPayload): Boolean {
        release(payload)
        return true
    }
}

data class SealResult(val manifest: BundleManifest, val directory: Path?, val state: SealState)

data class ParsedManifest(
    val manifest: BundleManifest,
    val startEpochMs: Long,
    val endEpochMs: Long,
    val zoneId: String,
    val utcOffsetSeconds: Int,
)

interface SpoolWriter {
    fun seal(segment: SealedSegment, payloadBytes: PayloadBytesProvider): SealResult
}

fun confirmDurableSpoolCustody(
    baseDir: Path,
    segmentDir: Path,
    fsync: (Path) -> Unit = ::forcePath,
): Boolean = try {
    require(segmentDir.normalize().startsWith(baseDir.normalize()))
    val parsed = parseFinalManifest(segmentDir) ?: error("missing spool manifest")
    parsed.manifest.files.forEach { file ->
        val payload = segmentDir.resolve(file.name)
        require(payload.normalize().parent == segmentDir.normalize())
        require(Files.isRegularFile(payload) && Files.size(payload) == file.byteSize)
        require(app.solstone.core.segment.sha256(payload) == file.sha256)
        fsync(payload)
    }
    fsync(segmentDir.resolve("manifest"))
    var directory: Path? = segmentDir
    while (directory != null) {
        fsync(directory)
        if (directory == baseDir.parent) break
        directory = directory.parent
    }
    true
} catch (_: Exception) {
    false
}

class FileSpoolWriter(
    private val baseDir: Path,
    private val fsync: (Path) -> Unit = ::forcePath,
    private val occupiedLeaves: (day: String, stream: String) -> Set<String> = { _, _ -> emptySet() },
    private val gaps: GapNoticeStore? = null,
) : SpoolWriter {
    override fun seal(segment: SealedSegment, payloadBytes: PayloadBytesProvider): SealResult {
        val leaf = when (val selection = selectDirLeaf(segment, payloadBytes)) {
            is DirSelection.Existing -> {
                selection.manifest.files.forEach { fsync(selection.finalDir.resolve(it.name)) }
                fsync(selection.finalDir.resolve("manifest"))
                syncFinalPublication(selection.finalDir)
                return SealResult(selection.manifest, selection.finalDir, SealState.SEALED)
            }
            is DirSelection.Leaf -> selection.leaf
        }
        val draftDir = baseDir.resolve(".draft").resolve(segment.key.day).resolve(segment.stream).resolve(leaf)
        val finalDir = baseDir.resolve(segment.key.day).resolve(segment.stream).resolve(leaf)
        requireSingleLeaf(draftDir, baseDir.resolve(".draft").resolve(segment.key.day).resolve(segment.stream), leaf)
        requireSingleLeaf(finalDir, baseDir.resolve(segment.key.day).resolve(segment.stream), leaf)
        createDraftDirectories(draftDir.parent)
        if (Files.exists(draftDir) && !retireExistingDraft(draftDir, segment, leaf)) {
            throw java.io.IOException("existing draft kept")
        }
        createDraftDirectories(draftDir)

        val files = segment.payloads.map { payload ->
            val target = draftDir.resolve(payload.ref.name)
            require(target.normalize().parent == draftDir.normalize()) { "payload name must not contain path separators: ${payload.ref.name}" }
            val checksum = MessageDigest.getInstance("SHA-256")
            var byteSize = 0L
            payloadBytes.open(payload).use { input ->
                Files.newOutputStream(target).use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        checksum.update(buffer, 0, read)
                        byteSize += read.toLong()
                    }
                }
            }
            fsync(target)
            BundleFile(
                sourceId = payload.sourceId,
                name = payload.ref.name,
                sha256 = checksum.digest().joinToString("") { "%02x".format(it) },
                byteSize = byteSize,
                mediaType = payload.ref.mediaType,
                captureStartEpochMs = payload.captureStartEpochMs,
                captureEndEpochMs = payload.captureEndEpochMs,
            )
        }.sortedWith(bundleFileComparator)

        val manifest = BundleManifest(
            key = segment.key,
            files = files,
            gaps = segment.gaps.sortedWith(gapComparator),
            screenshotCapturedAt = segment.metadata["screenshotCapturedAt"],
            screenshotTakenFrom = segment.metadata["screenshotTakenFrom"],
        )
        val manifestPath = draftDir.resolve("manifest")
        Files.write(manifestPath, serializeManifest(segment, manifest).toByteArray(StandardCharsets.UTF_8))
        fsync(manifestPath)
        Files.createDirectories(finalDir.parent)
        try {
            Files.move(draftDir, finalDir, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(draftDir, finalDir)
        }
        syncFinalPublication(finalDir)
        cleanupEmptyDraftParents(draftDir)
        return SealResult(manifest = manifest, directory = finalDir, state = SealState.SEALED)
    }

    /**
     * A draft whose payload names are the incoming seal's is that seal's own interrupted attempt.
     * The new bytes replace it and no gap event is written.
     * Any other draft is recorded, then removed. When the store cannot record it, the old draft
     * moves outside the draft tree and the new material still seals.
     */
    private fun retireExistingDraft(
        draftDir: Path,
        segment: SealedSegment,
        leaf: String,
    ): Boolean {
        val incoming = segment.payloads.map { it.ref.name }.toSet()
        val onDisk = draftPayloadNames(draftDir)
        if (onDisk != null && onDisk == incoming && incoming.isNotEmpty()) {
            draftDir.deleteRecursively()
            return !Files.exists(draftDir)
        }
        val material = gapDraftMaterial(segment.key.day, segment.stream, leaf)
        val recorded = if (directoryHasPayloadBytes(draftDir)) {
            gaps?.recordLoss("spool", "undeliverable", material, segment.wireKeys.startEpochMs) == true
        } else {
            gaps?.recordDiagnostic("spool", "empty draft", material, null) == true
        }
        if (recorded) {
            draftDir.deleteRecursively()
            return !Files.exists(draftDir)
        }
        return parkDraft(draftDir)
    }

    private fun draftPayloadNames(draftDir: Path): Set<String>? = runCatching {
        Files.list(draftDir).use { stream ->
            buildList {
                stream.filter { Files.isRegularFile(it) && it.fileName.toString() != "manifest" }
                    .forEach { add(it.fileName.toString()) }
            }
        }.toSet()
    }.getOrNull()

    /** Keeps a draft the store could not record, outside the tree recovery finalizes. */
    private fun parkDraft(draftDir: Path): Boolean {
        val streamDir = draftDir.parent ?: return false
        val dayDir = streamDir.parent ?: return false
        val leaf = draftDir.fileName.toString()
        val parkedParent = baseDir.resolve(".parked").resolve(dayDir.fileName).resolve(streamDir.fileName)
        for (index in 1..999) {
            val parked = parkedParent.resolve("$leaf.kept-$index")
            if (Files.exists(parked)) continue
            val moved = runCatching {
                Files.createDirectories(parkedParent)
                try {
                    Files.move(draftDir, parked, StandardCopyOption.ATOMIC_MOVE)
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(draftDir, parked)
                }
            }.isSuccess
            if (moved && !Files.exists(draftDir)) return true
        }
        return false
    }

    private fun syncFinalPublication(finalDir: Path) {
        var current: Path? = finalDir
        while (current != null) {
            fsync(current)
            if (current == baseDir.parent) break
            current = current.parent
        }
    }

    private fun selectDirLeaf(segment: SealedSegment, payloadBytes: PayloadBytesProvider): DirSelection {
        val s = segment.key.segment
        val escapedS = Regex.escape(s)
        val secondPattern = Regex("^${escapedS}__ws[0-9]+$")
        val thirdPattern = Regex("^${escapedS}__([1-9][0-9]*)$")
        fun matchesGrammar(name: String): Boolean = name == s || secondPattern.matches(name) || thirdPattern.matches(name)

        val roomLeaves = occupiedLeaves(segment.key.day, segment.stream)
        val streamDir = baseDir.resolve(segment.key.day).resolve(segment.stream)
        val diskLeaves = if (Files.isDirectory(streamDir)) {
            Files.newDirectoryStream(streamDir).use { stream ->
                stream.filter { Files.isDirectory(it) }
                    .map { it.fileName.toString() }
                    .filter { matchesGrammar(it) }
                    .toList()
            }
        } else {
            emptyList()
        }

        val occupied = mutableSetOf<String>()
        occupied.addAll(roomLeaves.filter { matchesGrammar(it) })
        occupied.addAll(diskLeaves)

        val sortedDiskLeaves = diskLeaves.sorted()
        for (leafName in sortedDiskLeaves) {
            val dir = streamDir.resolve(leafName)
            val parsed = parseFinalManifest(dir) ?: continue
            if (parsed.identityMatches(segment) && parsed.descriptorMatches(segment) &&
                parsed.manifest.files.all { file ->
                    val target = dir.resolve(file.name)
                    target.normalize().parent == dir.normalize() &&
                        Files.isRegularFile(target) && Files.size(target) == file.byteSize &&
                        app.solstone.core.segment.sha256(target) == file.sha256 &&
                        segment.payloads.firstOrNull { it.ref.name == file.name && it.sourceId == file.sourceId }
                            ?.let { payload ->
                                payloadBytes.open(payload).use { input ->
                                    val digest = MessageDigest.getInstance("SHA-256")
                                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                                    while (true) {
                                        val size = input.read(buffer)
                                        if (size < 0) break
                                        digest.update(buffer, 0, size)
                                    }
                                    digest.digest().joinToString("") { "%02x".format(it) } == file.sha256
                                }
                            } == true
                }
            ) {
                return DirSelection.Existing(parsed.manifest, dir)
            }
        }

        val bareLeaf = s
        val collisionLeaf = "${s}__ws${segment.wireKeys.startEpochMs}"
        if (bareLeaf !in occupied) {
            return DirSelection.Leaf(bareLeaf)
        }
        if (collisionLeaf !in occupied) {
            return DirSelection.Leaf(collisionLeaf)
        }

        val thirdIndices = occupied.mapNotNull { name ->
            thirdPattern.matchEntire(name)?.groupValues?.get(1)?.toLongOrNull()
        }
        val nextIndex = if (thirdIndices.isNotEmpty()) thirdIndices.maxOrNull()!! + 1 else 2L
        return DirSelection.Leaf("${s}__$nextIndex")
    }

    /** Another recording's cleanup can take an empty folder away while this one is being made inside it. */
    private fun createDraftDirectories(dir: Path) {
        repeat(DRAFT_DIRECTORY_TRIES) {
            try {
                Files.createDirectories(dir)
                return
            } catch (_: NoSuchFileException) {
            } catch (_: FileAlreadyExistsException) {
                // It was there, and was taken away before it could be seen to be a folder.
            }
        }
        Files.createDirectories(dir)
    }

    private companion object {
        const val DRAFT_DIRECTORY_TRIES = 20
    }

    private sealed interface DirSelection {
        data class Existing(val manifest: BundleManifest, val finalDir: Path) : DirSelection
        data class Leaf(val leaf: String) : DirSelection
    }
}

private fun parseFinalManifest(finalDir: Path): ParsedManifest? {
    val manifestPath = finalDir.resolve("manifest")
    if (!Files.isRegularFile(manifestPath)) return null
    return runCatching {
        parseManifest(String(Files.readAllBytes(manifestPath), StandardCharsets.UTF_8))
    }.getOrNull()
}

private fun ParsedManifest.identityMatches(segment: SealedSegment): Boolean =
    startEpochMs == segment.wireKeys.startEpochMs &&
        endEpochMs == segment.wireKeys.endEpochMs &&
        zoneId == segment.wireKeys.zoneId &&
        utcOffsetSeconds == segment.wireKeys.utcOffsetSeconds

private data class PayloadDescriptor(
    val sourceId: String,
    val name: String,
    val captureStartEpochMs: Long,
    val captureEndEpochMs: Long,
    val byteSize: Long,
    val mediaType: String,
) : Comparable<PayloadDescriptor> {
    override fun compareTo(other: PayloadDescriptor): Int =
        compareBy<PayloadDescriptor> { it.sourceId }
            .thenBy { it.name }
            .thenBy { it.captureStartEpochMs }
            .thenBy { it.captureEndEpochMs }
            .thenBy { it.byteSize }
            .thenBy { it.mediaType }
            .compare(this, other)
}

private fun ParsedManifest.descriptorMatches(segment: SealedSegment): Boolean {
    val incoming = segment.payloads.map {
        PayloadDescriptor(
            sourceId = it.sourceId,
            name = it.ref.name,
            captureStartEpochMs = it.captureStartEpochMs,
            captureEndEpochMs = it.captureEndEpochMs,
            byteSize = it.ref.byteSize,
            mediaType = it.ref.mediaType,
        )
    }.sorted()
    val fromManifest = manifest.files.map {
        PayloadDescriptor(
            sourceId = it.sourceId,
            name = it.name,
            captureStartEpochMs = it.captureStartEpochMs,
            captureEndEpochMs = it.captureEndEpochMs,
            byteSize = it.byteSize,
            mediaType = it.mediaType,
        )
    }.sorted()
    return incoming == fromManifest
}

private fun requireSingleLeaf(path: Path, parent: Path, leaf: String) {
    require(path.normalize().parent == parent.normalize() && path.fileName.toString() == leaf) {
        "segment directory leaf must not contain path separators: $leaf"
    }
}

private fun forcePath(path: Path) {
    FileChannel.open(path, if (Files.isDirectory(path)) StandardOpenOption.READ else StandardOpenOption.WRITE).use { channel ->
        channel.force(true)
    }
}

class CountingSpoolWriter : SpoolWriter {
    var sealedCount: Int = 0
        private set
    var bytesWritten: Long = 0
        private set
    val manifests: List<BundleManifest>
        get() = mutableManifests.toList()

    private val mutableManifests = mutableListOf<BundleManifest>()

    override fun seal(segment: SealedSegment, payloadBytes: PayloadBytesProvider): SealResult {
        val files = segment.payloads.map { payload ->
            val checksum = MessageDigest.getInstance("SHA-256")
            var byteSize = 0L
            payloadBytes.open(payload).use { input ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    checksum.update(buffer, 0, read)
                    byteSize += read.toLong()
                }
            }
            BundleFile(
                sourceId = payload.sourceId,
                name = payload.ref.name,
                sha256 = checksum.digest().joinToString("") { "%02x".format(it) },
                byteSize = byteSize,
                mediaType = payload.ref.mediaType,
                captureStartEpochMs = payload.captureStartEpochMs,
                captureEndEpochMs = payload.captureEndEpochMs,
            )
        }.sortedWith(bundleFileComparator)
        val manifest = BundleManifest(
            segment.key,
            files,
            segment.gaps.sortedWith(gapComparator),
            screenshotCapturedAt = segment.metadata["screenshotCapturedAt"],
            screenshotTakenFrom = segment.metadata["screenshotTakenFrom"],
        )
        sealedCount += 1
        bytesWritten += files.sumOf { it.byteSize }
        mutableManifests += manifest
        return SealResult(manifest = manifest, directory = null, state = SealState.SEALED)
    }
}

fun serializeManifest(segment: SealedSegment, manifest: BundleManifest): String {
    val builder = StringBuilder()
    builder.appendLine("solstone-bundle-manifest-v1")
    builder.appendLine("day=${escape(manifest.key.day)}")
    builder.appendLine("segment=${escape(manifest.key.segment)}")
    builder.appendLine("startEpochMs=${segment.wireKeys.startEpochMs}")
    builder.appendLine("endEpochMs=${segment.wireKeys.endEpochMs}")
    builder.appendLine("zoneId=${escape(segment.wireKeys.zoneId)}")
    builder.appendLine("utcOffsetSeconds=${segment.wireKeys.utcOffsetSeconds}")
    manifest.screenshotCapturedAt?.let { builder.appendLine("screenshotCapturedAt=${escape(it)}") }
    manifest.screenshotTakenFrom?.let { builder.appendLine("screenshotTakenFrom=${escape(it)}") }
    builder.appendLine("[files]")
    manifest.files.sortedWith(bundleFileComparator).forEach { file ->
        builder.appendLine(
            listOf(
                file.sourceId,
                file.name,
                file.sha256,
                file.byteSize.toString(),
                file.mediaType,
                file.captureStartEpochMs.toString(),
                file.captureEndEpochMs.toString(),
            ).joinToString("\t") { escape(it) },
        )
    }
    builder.appendLine("[gaps]")
    manifest.gaps.sortedWith(gapComparator).forEach { gap ->
        builder.appendLine(
            listOf(
                gap.kind,
                gap.atEpochMs.toString(),
                gap.detail ?: "",
            ).joinToString("\t") { escape(it) },
        )
    }
    return builder.toString()
}

fun parseManifest(text: String): ParsedManifest {
    val lines = text.lineSequence().filter { it.isNotEmpty() }.toList()
    require(lines.firstOrNull() == "solstone-bundle-manifest-v1") { "missing solstone bundle manifest header" }

    val filesIndex = lines.indexOf("[files]")
    val gapsIndex = lines.indexOf("[gaps]")
    require(filesIndex > 0 && gapsIndex > filesIndex) { "manifest sections are malformed" }

    val headers = lines.subList(1, filesIndex).associate { line ->
        val separator = line.indexOf('=')
        require(separator > 0) { "manifest header is malformed: $line" }
        line.substring(0, separator) to unescape(line.substring(separator + 1))
    }

    fun header(name: String): String =
        headers[name] ?: throw IllegalArgumentException("manifest header missing: $name")

    val key = SegmentKey(
        day = header("day"),
        segment = header("segment"),
    )
    val files = lines.subList(filesIndex + 1, gapsIndex).map { line ->
        val fields = tabFields(line, expected = 7)
        require(fields.size == 7) { "manifest file row is malformed" }
        BundleFile(
            sourceId = fields[0],
            name = fields[1],
            sha256 = fields[2],
            byteSize = fields[3].toLong(),
            mediaType = fields[4],
            captureStartEpochMs = fields[5].toLong(),
            captureEndEpochMs = fields[6].toLong(),
        )
    }
    val gaps = lines.subList(gapsIndex + 1, lines.size).map { line ->
        val fields = tabFields(line, expected = 3)
        require(fields.size == 3) { "manifest gap row is malformed" }
        GapEvent(
            kind = fields[0],
            atEpochMs = fields[1].toLong(),
            detail = fields[2].ifEmpty { null },
        )
    }

    return ParsedManifest(
        manifest = BundleManifest(
            key = key,
            files = files,
            gaps = gaps,
            screenshotCapturedAt = headers["screenshotCapturedAt"],
            screenshotTakenFrom = headers["screenshotTakenFrom"],
        ),
        startEpochMs = header("startEpochMs").toLong(),
        endEpochMs = header("endEpochMs").toLong(),
        zoneId = header("zoneId"),
        utcOffsetSeconds = header("utcOffsetSeconds").toInt(),
    )
}

private val bundleFileComparator = compareBy<BundleFile> { it.sourceId }
    .thenBy { it.name }
    .thenBy { it.captureStartEpochMs }
    .thenBy { it.captureEndEpochMs }

private val gapComparator = compareBy<GapEvent> { it.atEpochMs }
    .thenBy { it.kind }
    .thenBy { it.detail ?: "" }

private fun escape(value: String): String = URLEncoder.encode(value, "UTF-8").replace("+", "%20")

private fun unescape(value: String): String = URLDecoder.decode(value, "UTF-8")

private fun tabFields(line: String, expected: Int): List<String> {
    val fields = line.split('\t').toMutableList()
    while (fields.size < expected && line.endsWith('\t')) fields += ""
    return fields.map(::unescape)
}

private fun Path.deleteRecursively() {
    Files.walk(this).use { paths ->
        paths.sorted(Comparator.reverseOrder()).forEach(Files::delete)
    }
}
