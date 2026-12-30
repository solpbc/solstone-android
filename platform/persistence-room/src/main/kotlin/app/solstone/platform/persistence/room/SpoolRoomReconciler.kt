// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.persistence.room

import app.solstone.core.model.QueueState
import app.solstone.core.sources.WATCH_STREAM
import app.solstone.core.sources.CALENDAR_STREAM
import app.solstone.core.spool.ParsedManifest
import app.solstone.core.spool.parseManifest
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

class SpoolRoomReconciler(
    private val baseDir: Path,
    private val dao: SegmentDao,
    private val clock: () -> Long = System::currentTimeMillis,
    private val pruneUnmatchedWatchIntents: Boolean = false,
    private val log: (String) -> Unit = {},
) {
    private val baseDirFile = File(baseDir.toString())

    /** A seal can have reached disk before its queue insert. Refuse an incomplete inventory. */
    fun recoverCalendarDay(day: String) {
        val dayDir = baseDir.resolve(day)
        val stream = dayDir.resolve(CALENDAR_STREAM)
        if (Files.notExists(stream)) return
        Files.newDirectoryStream(stream).use { dirs ->
            for (dir in dirs) {
                val id = segmentRowId(day, CALENDAR_STREAM, dir.fileName.toString())
                if (dao.segmentById(id) != null) continue
                check(insertNonWatchManifest(dir.resolve("manifest").toFile(), dayDir.toFile(), stream.toFile(), dir.toFile()) ||
                    dao.segmentById(id) != null) { "calendar seal unreadable" }
            }
        }
    }

    fun reconcile(): Int {
        if (!baseDirFile.exists()) return 0
        var inserted = 0
        var sawWatchDir = false
        baseDirFile.walkTopDown()
            .onEnter { dir ->
                if (dir == baseDirFile) return@onEnter true
                if (dir.name in IGNORED_DIRS) return@onEnter false
                if (dir.name == WATCH_STREAM && dir.parentFile?.parentFile == baseDirFile) {
                    sawWatchDir = true
                    return@onEnter false
                }
                true
            }
            .filter { file -> file.isFile && file.name == "manifest" }
            .forEach { manifestFile ->
                val segmentDir = manifestFile.parentFile ?: return@forEach
                val streamDir = segmentDir.parentFile ?: return@forEach
                val dayDir = streamDir.parentFile ?: return@forEach
                if (dayDir.parentFile != baseDirFile) return@forEach
                if (insertNonWatchManifest(manifestFile, dayDir, streamDir, segmentDir)) {
                    inserted += 1
                }
            }

        val intentStore = WatchReceiptIntentStore(baseDir)
        if (sawWatchDir || intentStore.hasAnyFiles()) {
            inserted += WatchSpoolCustodyLock.withLock(baseDir) {
                reconcileWatch(intentStore)
            }
        }
        return inserted
    }

    private fun insertNonWatchManifest(
        manifestFile: File,
        dayDir: File,
        streamDir: File,
        segmentDir: File,
    ): Boolean {
        val stream = streamDir.name
        val dirSegment = segmentDir.name
        val candidateId = segmentRowId(dayDir.name, stream, dirSegment)
        if (dao.segmentById(candidateId) != null) return false
        val parsed = parseValidatedManifest(manifestFile, dayDir, streamDir, segmentDir) ?: return false
        val segmentId = segmentRowId(parsed.manifest.key.day, stream, dirSegment)
        if (segmentId != candidateId && dao.segmentById(segmentId) != null) return false
        val locationFixes = readLocationFixes(segmentDir)
        dao.insertSegmentWithFiles(
            SegmentRow(
                id = segmentId,
                day = parsed.manifest.key.day,
                stream = stream,
                segment = parsed.manifest.key.segment,
                dirSegment = dirSegment,
                state = QueueState.SEALED,
                byteSize = parsed.manifest.files.sumOf { it.byteSize },
                sealedAt = parsed.endEpochMs,
                homeInstanceId = null,
                observerHandle = null,
            ),
            parsed.manifest.files.toSegmentFileRows(segmentId),
            locationFixes,
            clock(),
        )
        return true
    }

    private fun reconcileWatch(
        intentStore: WatchReceiptIntentStore,
    ): Int {
        var inserted = 0
        val watchManifests = collectWatchManifestsUnderLock()
        val pendingIntents = mutableListOf<WatchReceiptIntent>()
        for (intent in intentStore.listAll()) {
            if (dao.receiptByBundleId(intent.bundleId) != null) {
                intentStore.delete(intent.bundleId)
            } else {
                pendingIntents += intent
            }
        }
        val corruptIntentBundleIds = mutableSetOf<String>()

        for (manifestFile in watchManifests) {
            val segmentDir = manifestFile.parentFile ?: continue
            val streamDir = segmentDir.parentFile ?: continue
            val dayDir = streamDir.parentFile ?: continue
            val dirSegment = segmentDir.name
            val candidateId = segmentRowId(dayDir.name, WATCH_STREAM, dirSegment)
            if (pendingIntents.isEmpty() && dao.segmentById(candidateId) != null) continue
            val parsed = parseValidatedManifest(manifestFile, dayDir, streamDir, segmentDir) ?: continue
            val segmentId = segmentRowId(parsed.manifest.key.day, WATCH_STREAM, dirSegment)
            val existingReceipt = dao.receiptBySegmentId(segmentId)
            val matchedIndex = if (existingReceipt == null) {
                pendingIntents.indexOfFirst { intent ->
                    WatchReceiptIntentStore.matchesManifest(intent, dayDir.name, parsed)
                }
            } else {
                -1
            }

            if (matchedIndex >= 0) {
                val intent = pendingIntents[matchedIndex]
                if (!WatchReceiptIntentStore.verifyPayloadBytes(segmentDir.toPath(), intent)) {
                    log("spool reconcile skipped corrupt watch payload day=${dayDir.name} leaf=$dirSegment bundle=${intent.bundleId}")
                    corruptIntentBundleIds += intent.bundleId
                    continue
                }
                val segmentRow = SegmentRow(
                    id = segmentId,
                    day = parsed.manifest.key.day,
                    stream = WATCH_STREAM,
                    segment = parsed.manifest.key.segment,
                    dirSegment = dirSegment,
                    state = QueueState.SEALED,
                    byteSize = parsed.manifest.files.sumOf { it.byteSize },
                    sealedAt = parsed.startEpochMs,
                    homeInstanceId = null,
                    observerHandle = null,
                )
                val receiptRow = WatchBundleReceiptRow(
                    bundleId = intent.bundleId,
                    sha256 = intent.sha256,
                    sealGeneration = intent.sealGeneration,
                    segmentId = segmentId,
                    committedAt = intent.committedAt,
                )
                val txResult = dao.insertWatchBundleReceiptTransaction(
                    receiptRow,
                    segmentRow,
                    parsed.manifest.files.toSegmentFileRows(segmentId),
                )
                intentStore.delete(intent.bundleId)
                pendingIntents.removeAt(matchedIndex)
                if (txResult == SegmentDao.WatchBundleCustodyResult.INSERTED) {
                    inserted += 1
                }
                continue
            }

            if (dao.segmentById(segmentId) != null) continue
            dao.insertSegmentWithFiles(
                SegmentRow(
                    id = segmentId,
                    day = parsed.manifest.key.day,
                    stream = WATCH_STREAM,
                    segment = parsed.manifest.key.segment,
                    dirSegment = dirSegment,
                    state = QueueState.SEALED,
                    byteSize = parsed.manifest.files.sumOf { it.byteSize },
                    sealedAt = parsed.startEpochMs,
                    homeInstanceId = null,
                    observerHandle = null,
                ),
                parsed.manifest.files.toSegmentFileRows(segmentId),
                emptyList(),
                clock(),
            )
            inserted += 1
        }

        if (pruneUnmatchedWatchIntents) {
            for (intent in pendingIntents) {
                if (intent.bundleId in corruptIntentBundleIds) continue
                val draftWatchDir = baseDir.resolve(".draft").resolve(intent.day).resolve(WATCH_STREAM)
                if (!Files.exists(draftWatchDir)) {
                    intentStore.delete(intent.bundleId)
                }
            }
        }
        return inserted
    }

    private fun collectWatchManifestsUnderLock(): List<File> {
        val dayDirs = baseDirFile.listFiles()
            ?.filter { it.isDirectory && it.name !in IGNORED_DIRS }
            ?.sortedBy { it.name }
            ?: return emptyList()
        val manifests = mutableListOf<File>()
        for (dayDir in dayDirs) {
            val watchDir = File(dayDir, WATCH_STREAM)
            if (!watchDir.isDirectory) continue
            val segmentDirs = watchDir.listFiles()
                ?.filter { it.isDirectory }
                ?.sortedBy { it.name }
                ?: continue
            for (segmentDir in segmentDirs) {
                val manifest = File(segmentDir, "manifest")
                if (manifest.isFile) manifests += manifest
            }
        }
        return manifests
    }

    private fun parseValidatedManifest(
        manifestFile: File,
        dayDir: File,
        streamDir: File,
        segmentDir: File,
    ): ParsedManifest? {
        val parsed = try {
            parseManifest(manifestFile.readText(Charsets.UTF_8))
        } catch (_: Exception) {
            log("spool reconcile skipped unreadable manifest day=${dayDir.name} stream=${streamDir.name} leaf=${segmentDir.name}")
            return null
        }
        if (dayDir.name != parsed.manifest.key.day) {
            log(
                "spool reconcile skipped mismatched day dir=${dayDir.name} manifest=${parsed.manifest.key.day} " +
                    "stream=${streamDir.name} leaf=${segmentDir.name}",
            )
            return null
        }
        return parsed
    }

    private fun List<app.solstone.core.model.BundleFile>.toSegmentFileRows(segmentId: String): List<SegmentFileRow> =
        map { file ->
            SegmentFileRow(
                segmentId = segmentId,
                sourceId = file.sourceId,
                name = file.name,
                sha256 = file.sha256,
                byteSize = file.byteSize,
                mediaType = file.mediaType,
                captureStartEpochMs = file.captureStartEpochMs,
                captureEndEpochMs = file.captureEndEpochMs,
            )
        }

    private companion object {
        val IGNORED_DIRS = setOf(".draft", ".parked", WATCH_RECEIPT_INTENTS_DIR)
    }
}
