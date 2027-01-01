// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.folders

import app.solstone.core.pl.parseJson
import app.solstone.core.pl.toJson
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption
import java.util.TreeSet

data class LoadedLedger(
    val folders: MutableList<FolderRecord>,
    val pendingPhotoTurnOffs: MutableSet<String> = TreeSet(),
    /** Folders this version can't make out. They go back into the list as they were. */
    val unreadFolders: List<Any?> = emptyList(),
)

/** What opening the saved list gave. */
sealed interface LedgerRead {
    /** Nothing has been saved yet. */
    data object FirstRun : LedgerRead

    data class Loaded(val ledger: LoadedLedger) : LedgerRead

    /** There is a list, and it can't be read just now. */
    data object Unreadable : LedgerRead

    /** The list is damaged or from a newer version. */
    data object Unusable : LedgerRead
}

/** Replaces [file] in one step, so stopping part-way leaves the one before it. */
internal fun replaceFile(
    file: File,
    fsync: Boolean = true,
    onWrite: ((File, Boolean) -> Unit)? = null,
    text: () -> String,
): Boolean {
    onWrite?.invoke(file, fsync)
    val parent = file.parentFile ?: file.absoluteFile.parentFile ?: return false
    var tmp: File? = null
    return runCatching {
        if (!parent.exists() && !parent.mkdirs()) {
            error("failed to create ${parent.path}")
        }
        val tmpFile = File(parent, "${file.name}.tmp")
        val bytes = text().toByteArray(Charsets.UTF_8)
        FileOutputStream(tmpFile).use { out ->
            tmp = tmpFile
            out.write(bytes)
            if (fsync) out.fd.sync()
        }
        tmpFile.setReadable(false, false)
        tmpFile.setReadable(true, true)
        tmpFile.setWritable(false, false)
        tmpFile.setWritable(true, true)
        try {
            Files.move(
                tmpFile.toPath(),
                file.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(
                tmpFile.toPath(),
                file.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
        }
        tmp = null
        true
    }.getOrElse {
        tmp?.let { leftover -> if (leftover.isFile) runCatching { leftover.delete() } }
        false
    }
}

internal data class CheckedHeartbeat(
    val lastCheckedMs: Long?,
    val through: Long?,
)

/**
 * Durable atomic JSON persistence for watched folders.
 * Contains ZERO journal identity (no instance ID, URL, or certificate fingerprint).
 */
object FolderLedgerStore {
    private const val LEDGER_VERSION = 1
    private const val CHECKED_VERSION = 1

    internal fun checkedFile(ledgerFile: File): File = File(ledgerFile.path + ".checked.json")

    internal fun saveChecked(
        ledgerFile: File,
        folders: List<FolderRecord>,
        onWrite: ((File, Boolean) -> Unit)? = null,
    ): Boolean {
        val entries = LinkedHashMap<String, Any?>()
        for (f in folders) {
            if (f.mode != FolderMode.ON && f.mode != FolderMode.PAUSED) continue
            if (f.lastCheckedMs == null && f.inventory.through == null) continue
            val row = LinkedHashMap<String, Any?>()
            f.lastCheckedMs?.let { row["last_checked_ms"] = it }
            f.inventory.through?.let { row["through"] = it }
            entries[f.id] = row
        }
        if (entries.isEmpty()) return true
        val root = linkedMapOf<String, Any?>(
            "v" to CHECKED_VERSION,
            "folders" to entries,
        )
        return replaceFile(checkedFile(ledgerFile), fsync = false, onWrite = onWrite) { toJson(root) }
    }

    internal fun deleteChecked(ledgerFile: File) {
        runCatching { Files.deleteIfExists(checkedFile(ledgerFile).toPath()) }
    }

    internal fun readChecked(ledgerFile: File): Map<String, CheckedHeartbeat> {
        val bytes = try {
            Files.readAllBytes(checkedFile(ledgerFile).toPath())
        } catch (_: NoSuchFileException) {
            return emptyMap()
        } catch (_: IOException) {
            return emptyMap()
        }
        val root = runCatching { parseJson(bytes.toString(Charsets.UTF_8)) as? Map<*, *> }.getOrNull()
            ?: return emptyMap()
        if ((root["v"] as? Number)?.toDouble() != CHECKED_VERSION.toDouble()) return emptyMap()
        val rawFolders = root["folders"] as? Map<*, *> ?: return emptyMap()
        val out = LinkedHashMap<String, CheckedHeartbeat>(rawFolders.size)
        for ((k, v) in rawFolders) {
            val id = k as? String ?: continue
            val map = v as? Map<*, *> ?: continue
            val lastChecked = (map["last_checked_ms"] as? Number)?.toLong()
            val through = (map["through"] as? Number)?.toLong()
            if (lastChecked != null || through != null) {
                out[id] = CheckedHeartbeat(lastChecked, through)
            }
        }
        return out
    }

    // Cleanup needs proof of absence. Normal recovery can skip unreadable records.
    fun usesTree(file: File, treeUri: String): Boolean {
        if (java.nio.file.Files.notExists(file.toPath())) return false
        val root = parseJson(file.readText()) as Map<*, *>
        val folders = root["folders"] as List<*>
        return folders.any {
            // A row that names no folder can't need one.
            val saved = (it as? Map<*, *>)?.get("tree_uri") as? String ?: return@any false
            saved.isBlank() || saved == treeUri
        }
    }

    fun load(file: File): MutableList<FolderRecord> =
        (read(file) as? LedgerRead.Loaded)?.ledger?.folders ?: ArrayList()

    fun read(file: File): LedgerRead {
        val bytes = try {
            Files.readAllBytes(file.toPath())
        } catch (_: NoSuchFileException) {
            return LedgerRead.FirstRun
        } catch (_: IOException) {
            return LedgerRead.Unreadable
        }
        return parseLedger(bytes.toString(Charsets.UTF_8))?.let(LedgerRead::Loaded) ?: LedgerRead.Unusable
    }

    /** Saves the list. Returns `false`, with the one before it as it was, when it can't. */
    fun save(
        file: File,
        folders: List<FolderRecord>,
        pendingPhotoTurnOffs: Set<String> = emptySet(),
        unreadFolders: List<Any?> = emptyList(),
        onWrite: ((File, Boolean) -> Unit)? = null,
    ): Boolean {
        val saved = replaceFile(file, fsync = true, onWrite = onWrite) {
            serializeLedger(folders, pendingPhotoTurnOffs, unreadFolders)
        }
        if (saved) deleteChecked(file)
        return saved
    }

    internal fun serializeLedger(
        folders: List<FolderRecord>,
        pendingPhotoTurnOffs: Set<String> = emptySet(),
        unreadFolders: List<Any?> = emptyList(),
    ): String {
        val root = linkedMapOf<String, Any?>(
            "v" to LEDGER_VERSION,
            "folders" to folders.map(::serializeFolder) + unreadFolders,
        )
        if (pendingPhotoTurnOffs.isNotEmpty()) {
            root["pending_photo_turn_offs"] = pendingPhotoTurnOffs.sorted()
        }
        return toJson(root)
    }

    /** `null` for a list that is damaged or from a newer version. */
    internal fun parseLedger(text: String): LoadedLedger? {
        val root = runCatching { parseJson(text) as? Map<*, *> }.getOrNull() ?: return null
        if ((root["v"] as? Number)?.toDouble() != LEDGER_VERSION.toDouble()) return null
        val rawFolders = root["folders"] as? List<*> ?: return null
        val out = ArrayList<FolderRecord>(rawFolders.size)
        val unread = ArrayList<Any?>()
        for (entry in rawFolders) {
            val folder = (entry as? Map<*, *>)?.let(::parseFolder)
            if (folder != null) out.add(folder) else unread.add(entry)
        }
        val turnOffs = TreeSet<String>()
        (root["pending_photo_turn_offs"] as? List<*>)?.forEach { entry ->
            (entry as? String)?.takeIf(String::isNotBlank)?.let { turnOffs.add(it) }
        }
        return LoadedLedger(out, turnOffs, unread)
    }

    private fun serializeFolder(f: FolderRecord): Map<String, Any?> = linkedMapOf(
        "id" to f.id,
        "tree_uri" to f.treeUri,
        "name" to f.name,
        "label" to f.label,
        "canonical_path" to f.canonicalPath,
        "mode" to f.mode.wire,
        "returning" to f.returning,
        "pause_during_setup" to f.pauseDuringSetup,
        "kinds" to linkedMapOf(
            "notes" to f.kinds.notes,
            "documents" to f.kinds.documents,
            "transcripts" to f.kinds.transcripts,
            "screenshots" to f.kinds.screenshots,
            "photos" to f.kinds.photos,
            "other" to f.kinds.other,
        ),
        "facet" to f.facet?.let {
            linkedMapOf("name" to it.name, "title" to it.title, "color" to it.color)
        },
        "overlap" to f.overlap?.let(::serializeOverlap),
        "attention" to f.attention?.wire,
        "span_from_ms" to f.spanFromMs,
        "inventory" to linkedMapOf(
            "through" to f.inventory.through,
            "skipped" to f.inventory.skipped.sorted(),
            "settling" to f.inventory.settling.mapValues { (_, sight) ->
                linkedMapOf("there" to sight.alreadyThere, "at" to sight.atMs)
            },
        ),
        "selected_span" to f.selectedSpan.wire,
        "last_checked_ms" to f.lastCheckedMs,
        "last_taken_in_ms" to f.lastTakenInMs,
        "items_taken_in" to f.itemsTakenIn,
        "backfill_done" to f.backfillDone,
        "backfill_total" to f.backfillTotal,
        "cant_read" to f.cantRead,
        "fallback_to_details" to f.fallbackToDetails,
        "files" to f.files.values.map(::serializeTrackedFile) + f.unreadFiles,
        "pending" to f.pending.map(::serializePendingEvent) + f.unreadPending,
    ).apply {
        f.photoPathOptedIn?.let { put("photo_path_opted_in", it) }
        f.photoInterpretation?.let { put("photo_interpretation", it.wire) }
        f.keepOriginals?.let { put("keep_originals", it) }
        f.photoHistoryOptedIn?.let { put("photo_history_opted_in", it) }
        f.readRemoteContents?.let { put("read_remote_contents", it) }
        if (f.includeSoftwarePackages == true) put("include_software_packages", true)
        if (f.excludedPackages.isNotEmpty()) put("excluded_packages", f.excludedPackages)
        if (f.silentExcludedPackages.isNotEmpty()) put("silent_excluded_packages", f.silentExcludedPackages)
        if (f.softwareSpanPrefixes.isNotEmpty()) put("software_span_prefixes", f.softwareSpanPrefixes.sorted())
        if (f.refusedFiles.isNotEmpty()) put("refused_files", f.refusedFiles.sorted())
        if (f.unreadableStreak > 0) put("unreadable_streak", f.unreadableStreak)
        if (f.leftNames.isNotEmpty()) put("left_names", f.leftNames)
    }

    private fun serializeOverlap(overlap: OverlapTarget): Map<String, Any?> = when (overlap) {
        is OverlapTarget.Obsidian -> linkedMapOf("kind" to "obsidian", "name" to overlap.name)
        is OverlapTarget.Screenshots -> linkedMapOf("kind" to "screenshots", "name" to overlap.name)
        is OverlapTarget.Folder -> linkedMapOf("kind" to "folder", "id" to overlap.id, "name" to overlap.name)
    }

    private fun serializeTrackedFile(t: TrackedFile): Map<String, Any?> = linkedMapOf(
        "rel_path" to t.relPath,
        "document_id" to t.documentId,
        "size_bytes" to t.sizeBytes,
        "modified_ms" to t.modifiedMs,
        "content_hash" to t.contentHash,
        "kind" to t.kind.wireName,
        "delivery" to t.delivery.wire,
        "delivered_to_journal" to t.deliveredToJournal,
        "excluded_before_span" to t.excludedBeforeSpan,
        "last_sent_hash" to t.lastSentHash,
        "last_note_text" to t.lastNoteText,
        "last_note_ms" to t.lastNoteMs,
        "pending_revision_save_ms" to t.pendingRevisionSaveMs,
        "pending_revision_hash" to t.pendingRevisionHash,
    ).apply {
        if (t.excludedSoftwarePackage) put("excluded_software_package", true)
    }

    private fun serializePendingEvent(ev: PendingEvent): Map<String, Any?> = linkedMapOf(
        "id" to ev.id,
        "rel_path" to ev.relPath,
        "document_id" to ev.documentId,
        "previous_path" to ev.previousPath,
        "verb" to ev.verb.wire,
        "kind" to ev.kind.wireName,
        "delivery" to ev.delivery.wire,
        "event_ms" to ev.eventMs,
        "observed_ms" to ev.observedMs,
        "already_there" to ev.alreadyThere,
        "offset_s" to ev.offsetSeconds,
        "day" to ev.window.day,
        "segment" to ev.window.segment,
        "window_end_ms" to ev.windowEndMs,
        "metadata" to linkedMapOf(
            "size_bytes" to ev.metadata.sizeBytes,
            "modified_ms" to ev.metadata.modifiedMs,
            "created_ms" to ev.metadata.createdMs,
            "extension" to ev.metadata.extension,
            "mime_type" to ev.metadata.mimeType,
            "origin_url" to ev.metadata.originUrl,
            "referrer_url" to ev.metadata.referrerUrl,
            "downloaded_by" to ev.metadata.downloadedBy,
            "source_app" to ev.metadata.sourceApp,
        ),
        "content_hash" to ev.contentHash,
        "note_payload" to ev.notePayload,
        "is_revision" to ev.isRevision,
        "backfill" to ev.backfill,
        "retry_at_ms" to ev.retryAtMs,
        "tries" to ev.tries,
    )

    private fun parseFolder(map: Map<*, *>): FolderRecord? {
        val id = map["id"] as? String ?: return null
        val treeUri = map["tree_uri"] as? String ?: return null
        val name = map["name"] as? String ?: return null
        val label = map["label"] as? String ?: name
        val kindsMap = map["kinds"] as? Map<*, *>
        val kinds = FolderKinds(
            notes = kindsMap?.get("notes") as? Boolean ?: true,
            documents = kindsMap?.get("documents") as? Boolean ?: true,
            transcripts = kindsMap?.get("transcripts") as? Boolean ?: true,
            screenshots = kindsMap?.get("screenshots") as? Boolean ?: true,
            photos = kindsMap?.get("photos") as? Boolean ?: true,
            other = kindsMap?.get("other") as? Boolean ?: true,
        )
        val facetMap = map["facet"] as? Map<*, *>
        val facet = facetMap?.let { fm ->
            val fname = fm["name"] as? String ?: return@let null
            FacetOption(
                name = fname,
                title = (fm["title"] as? String) ?: fname,
                color = fm["color"] as? String,
            )
        }
        val overlapMap = map["overlap"] as? Map<*, *>
        val overlap = overlapMap?.let { om ->
            val oname = om["name"] as? String ?: return@let null
            when (om["kind"] as? String) {
                "obsidian" -> OverlapTarget.Obsidian(oname)
                "screenshots" -> OverlapTarget.Screenshots(oname)
                "folder" -> OverlapTarget.Folder(om["id"] as? String ?: "", oname)
                else -> null
            }
        }
        val filesMap = LinkedHashMap<String, TrackedFile>()
        val unreadFiles = ArrayList<Any?>()
        (map["files"] as? List<*>)?.forEach { entry ->
            val tf = (entry as? Map<*, *>)?.let(::parseTrackedFile)
            if (tf != null) filesMap[tf.relPath] = tf else unreadFiles.add(entry)
        }
        val pendingList = ArrayList<PendingEvent>()
        val unreadPending = ArrayList<Any?>()
        (map["pending"] as? List<*>)?.forEach { entry ->
            val ev = (entry as? Map<*, *>)?.let(::parsePendingEvent)
            if (ev != null) pendingList.add(ev) else unreadPending.add(entry)
        }
        val leftNames = LinkedHashMap<String, Long>()
        (map["left_names"] as? Map<*, *>)?.forEach { (path, ms) ->
            if (path is String && ms is Number) {
                leftNames[path] = ms.toLong()
            }
        }
        val inventory = map["inventory"] as? Map<*, *>
        val settling = mutableMapOf<String, FolderSight>()
        (inventory?.get("settling") as? Map<*, *>)?.forEach { (path, raw) ->
            val sight = raw as? Map<*, *> ?: return@forEach
            val at = sight["at"] as? Number ?: return@forEach
            if (path is String) settling[path] = FolderSight(sight["there"] as? Boolean, at.toLong())
        }
        return FolderRecord(
            id = id,
            inventory = FolderInventory(
                (inventory?.get("through") as? Number)?.toLong(),
                (inventory?.get("skipped") as? List<*>)?.filterIsInstance<String>()?.toSet().orEmpty(),
                settling,
            ),
            treeUri = treeUri,
            name = name,
            label = label,
            canonicalPath = map["canonical_path"] as? String,
            mode = FolderMode.fromWire(map["mode"] as? String),
            returning = map["returning"] as? Boolean ?: false,
            pauseDuringSetup = map["pause_during_setup"] as? Boolean ?: false,
            kinds = kinds,
            facet = facet,
            overlap = overlap,
            attention = FolderAttention.fromWire(map["attention"] as? String),
            unreadableStreak = (map["unreadable_streak"] as? Number)?.toInt()?.coerceAtLeast(0) ?: 0,
            spanFromMs = (map["span_from_ms"] as? Number)?.toLong(),
            selectedSpan = FolderSpan.fromWire(map["selected_span"] as? String),
            lastCheckedMs = (map["last_checked_ms"] as? Number)?.toLong(),
            lastTakenInMs = (map["last_taken_in_ms"] as? Number)?.toLong(),
            itemsTakenIn = (map["items_taken_in"] as? Number)?.toLong() ?: 0L,
            backfillDone = (map["backfill_done"] as? Number)?.toLong() ?: 0L,
            backfillTotal = (map["backfill_total"] as? Number)?.toLong() ?: 0L,
            cantRead = (map["cant_read"] as? Number)?.toLong() ?: 0L,
            fallbackToDetails = (map["fallback_to_details"] as? Number)?.toLong() ?: 0L,
            files = filesMap,
            pending = pendingList,
            leftNames = leftNames,
            photoPathOptedIn = map["photo_path_opted_in"] as? Boolean,
            photoInterpretation = (map["photo_interpretation"] as? String)?.let { FolderInterpretation.fromWire(it) },
            keepOriginals = map["keep_originals"] as? Boolean,
            photoHistoryOptedIn = map["photo_history_opted_in"] as? Boolean,
            readRemoteContents = map["read_remote_contents"] as? Boolean,
            includeSoftwarePackages = (map["include_software_packages"] as? Boolean)?.takeIf { it },
            excludedPackages = (map["excluded_packages"] as? List<*>)?.filterIsInstance<String>().orEmpty(),
            silentExcludedPackages = (map["silent_excluded_packages"] as? List<*>)?.filterIsInstance<String>().orEmpty(),
            softwareSpanPrefixes = (map["software_span_prefixes"] as? List<*>)?.filterIsInstance<String>()?.toSet().orEmpty(),
            refusedFiles = (map["refused_files"] as? List<*>)?.filterIsInstance<String>()?.toSet().orEmpty(),
            unreadFiles = unreadFiles,
            unreadPending = unreadPending,
        )
    }

    private fun parseTrackedFile(map: Map<*, *>): TrackedFile? {
        val relPath = map["rel_path"] as? String ?: return null
        val modifiedMs = (map["modified_ms"] as? Number)?.toLong() ?: 0L
        val kind = FileKind.fromWire(map["kind"] as? String)
        val delivered = map["delivered_to_journal"] as? Boolean ?: false
        return TrackedFile(
            relPath = relPath,
            documentId = map["document_id"] as? String,
            sizeBytes = (map["size_bytes"] as? Number)?.toLong() ?: 0L,
            modifiedMs = modifiedMs,
            contentHash = map["content_hash"] as? String,
            kind = kind,
            delivery = DeliveryMode.fromWire(map["delivery"] as? String),
            deliveredToJournal = delivered,
            excludedBeforeSpan = map["excluded_before_span"] as? Boolean ?: false,
            lastSentHash = map["last_sent_hash"] as? String,
            lastNoteText = map["last_note_text"] as? String,
            // Earlier versions saved only the file's own time.
            lastNoteMs = (map["last_note_ms"] as? Number)?.toLong()
                ?: modifiedMs.takeIf { delivered && kind == FileKind.NOTE },
            pendingRevisionSaveMs = (map["pending_revision_save_ms"] as? Number)?.toLong(),
            pendingRevisionHash = map["pending_revision_hash"] as? String,
            excludedSoftwarePackage = map["excluded_software_package"] as? Boolean ?: false,
        )
    }

    private fun parsePendingEvent(map: Map<*, *>): PendingEvent? {
        val id = map["id"] as? String ?: return null
        val relPath = map["rel_path"] as? String ?: return null
        val day = map["day"] as? String ?: return null
        val segment = map["segment"] as? String ?: return null
        val metaMap = map["metadata"] as? Map<*, *> ?: return null
        val metadata = PlatformMetadata(
            sizeBytes = (metaMap["size_bytes"] as? Number)?.toLong() ?: 0L,
            modifiedMs = (metaMap["modified_ms"] as? Number)?.toLong() ?: 0L,
            createdMs = (metaMap["created_ms"] as? Number)?.toLong(),
            extension = metaMap["extension"] as? String,
            mimeType = metaMap["mime_type"] as? String,
            originUrl = metaMap["origin_url"] as? String,
            referrerUrl = metaMap["referrer_url"] as? String,
            downloadedBy = metaMap["downloaded_by"] as? String,
            sourceApp = metaMap["source_app"] as? String,
        )
        return PendingEvent(
            id = id,
            relPath = relPath,
            documentId = map["document_id"] as? String,
            previousPath = map["previous_path"] as? String,
            verb = ActivityVerb.fromWire(map["verb"] as? String),
            kind = FileKind.fromWire(map["kind"] as? String),
            delivery = DeliveryMode.fromWire(map["delivery"] as? String),
            eventMs = (map["event_ms"] as? Number)?.toLong() ?: 0L,
            observedMs = (map["observed_ms"] as? Number)?.toLong() ?: 0L,
            alreadyThere = map["already_there"] as? Boolean,
            offsetSeconds = (map["offset_s"] as? Number)?.toInt() ?: 0,
            window = FolderWindow(day, segment),
            windowEndMs = (map["window_end_ms"] as? Number)?.toLong() ?: 0L,
            metadata = metadata,
            contentHash = map["content_hash"] as? String,
            notePayload = map["note_payload"] as? String,
            isRevision = map["is_revision"] as? Boolean ?: false,
            backfill = map["backfill"] as? Boolean ?: false,
            retryAtMs = (map["retry_at_ms"] as? Number)?.toLong(),
            tries = (map["tries"] as? Number)?.toInt() ?: 0,
        )
    }
}
