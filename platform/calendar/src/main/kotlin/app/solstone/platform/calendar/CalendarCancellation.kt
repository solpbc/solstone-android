// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.calendar

import app.solstone.core.calendar.*
import app.solstone.core.segment.sha256
import app.solstone.core.sources.CALENDAR_STREAM
import app.solstone.platform.persistence.room.*
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import kotlin.concurrent.withLock

private typealias EventKey = Pair<String, String>

/** The original intents and sealed files remain authoritative until the replacement transaction. */
internal fun RoomCalendarLedger.cancelWaiting(
    db: SolstonePersistenceDatabase,
    spool: Path,
    payloads: CalendarPayloads,
    pending: List<CalendarCancellationRow>,
) = calendarDeliveryLock.withLock {
    val dao = db.calendarDao()
    val segments = db.segmentDao()
    val finisher = ConfirmedCopyFinisher(spool, segments)
    val off = pending.map { it.providerId }.toSet()
    val byKey = identities().associateBy { it.event to it.occurrence }
    val withdrawn = mutableSetOf<EventKey>()
    val additions = mutableSetOf<EventKey>()
    val replacements = mutableMapOf<String, CalendarIntentRow>()
    val replacedIds = mutableMapOf<String, String?>()
    val retired = mutableListOf<String>()

    fun remove(note: CalendarNote): Boolean {
        val key = note.event to occurrenceKey(note.occurrence)
        val identity = byKey[key]
        val holders = identity?.holders.orEmpty()
        // A later move may already have replaced the holder of this older version.
        val latest = identity?.pendingChangedAt ?: identity?.publishedChangedAt
        val current = identity != null && (latest == null || latest == note.changedAt)
        val cancel = if (holders.isNotEmpty() && current) holders.all { it in off }
        else pending.any { it.displayName == note.calendar &&
            (it.accountName == null || note.account == null || it.accountName?.trim() == note.account) }
        if (cancel && current) withdrawn += key
        if (cancel && note.change == CalendarChange.ADDED) additions += key
        return cancel
    }

    fun filter(id: String, bytes: ByteArray): Boolean {
        if (id in replacedIds) return true
        val notes = bytes.decodeToString(throwOnInvalidSequence = true).lineSequence()
            .filter { it.isNotEmpty() }.map(::decodeCalendarLine).toList()
        check(notes.isNotEmpty())
        val kept = notes.filterNot(::remove)
        if (kept.size == notes.size) return false
        val replacement = if (kept.isEmpty()) null else stageNotes(emptyList(), emptyList(), kept).intents.single()
        if (replacement != null) {
            replacements[replacement.id] = replacement.toRow(payloads.put(replacement.bytes))
        }
        replacedIds[id] = replacement?.id
        return true
    }

    val intents = dao.intents().filterNot { it.sealed }
    val recovery = SpoolRoomReconciler(spool, segments)
    for (day in intents.map { it.day }.distinct()) recovery.recoverCalendarDay(day)
    for (segment in segments.segmentsForDrain(CALENDAR_STREAM)) {
        if (segment.lastError == "removed_in_journal" || segment.lastError?.startsWith("local copy unproven:") == true) continue
        check(finisher.confirmationReady(segment)) { "calendar manifest unreadable" }
        val file = segments.filesBySegmentId(segment.id).single()
        check(file.name == "calendar_${file.sha256}.jsonl" && file.byteSize in 1L..CALENDAR_MAX_BYTES.toLong())
        val path = spool.resolve(segment.id).resolve(file.name)
        check(Files.isRegularFile(path, NOFOLLOW_LINKS) && Files.size(path) == file.byteSize)
        val bytes = Files.readAllBytes(path)
        check(sha256(bytes.inputStream()) == file.sha256) { "calendar file checksum" }
        if (filter(file.sha256, bytes)) retired += segment.id
    }
    for (intent in intents) {
        check(intent.id == intent.body) { "calendar intent checksum" }
        if (filter(intent.id, payloads.read(intent.body))) {
            // An interrupted seal can also leave a draft eligible for startup recovery.
            // Its synced intent still owns the full contents until the transaction below.
            val drafts = spool.resolve(".draft").resolve(intent.day).resolve(CALENDAR_STREAM)
            if (!Files.notExists(drafts)) Files.newDirectoryStream(drafts).use { dirs ->
                for (dir in dirs) {
                    val file = dir.resolve("calendar_${intent.id}.jsonl")
                    if (!Files.notExists(file)) {
                        Files.deleteIfExists(dir.resolve("manifest"))
                        Files.deleteIfExists(file)
                    }
                }
            }
        }
    }

    val remaining = off.fold(byKey.values.toList(), ::dropCalendar).mapNotNull { row ->
        val key = row.event to row.occurrence
        if (key !in withdrawn) return@mapNotNull row.copy(
            pendingIntentId = row.pendingIntentId?.let { replacedIds[it] ?: it })
        if (key in additions || row.publishedFingerprint == null) return@mapNotNull null
        // Keep the previous change time so a re-confirmed edit sorts after the journal's copy.
        row.copy(publishedFingerprint = "", pendingFingerprint = null, pendingChangedAt = null,
            pendingChangedAtEpochMs = null, pendingCanonical = null, pendingIntentId = null,
            missCount = 0, firstMissAt = null)
    }
    db.runInTransaction {
        for (batch in pendingImports()) {
            val span = checkNotNull(CountSpan.decode(batch.span))
            val cursor = checkNotNull(batch.importCursor)
            check(previewCount(batch.generation) == batch.count)
            val boundary = dao.previewKeys(batch.generation, cursor, 1).firstOrNull()
            dao.withdrawPreview(batch.generation, off.toList())
            val total = previewCount(batch.generation)
            val done = boundary?.let { dao.processedCount(batch.generation, it) } ?: total
            saveCount(batch.copy(count = total, importCursor = done.takeIf { it < total },
                perCalendar = encodePerCalendar(previewCounts(batch.generation)),
                span = span.copy(calendars = span.calendars - off).encode()))
            val settings = settings()
            if (batch.generation == settings.confirmedGeneration) saveSettings(settings.copy(
                importTotal = total, importCompleted = done, importDone = done == total))
        }
        saveIdentities(remaining)
        replacedIds.keys.forEach(dao::deleteIntent)
        if (replacements.isNotEmpty()) dao.upsertIntents(replacements.values.toList())
        retired.forEach { check(dao.discardCalendarSegment(it) == 1) }
        dao.clearCancellations()
    }
    retired.forEach(finisher::finishUploaded)
    prune()
}
