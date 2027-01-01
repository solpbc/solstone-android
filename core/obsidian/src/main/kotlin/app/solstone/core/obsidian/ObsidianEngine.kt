// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc
package app.solstone.core.obsidian

import app.solstone.core.model.WireKeys
import app.solstone.core.pl.parseJson
import app.solstone.core.pl.toJson
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.CancellationException

/** Keys are scoped by a selected tree, never by a journal or its pairing. */
interface ObsidianLedger {
    fun <T> transaction(action: () -> T): T
    fun get(root: String, bucket: String, key: String): String?
    fun put(root: String, bucket: String, key: String, value: String)
    fun remove(root: String, bucket: String, key: String)
    fun keys(root: String, bucket: String): List<String>
    fun roots(): List<String>
    fun prepare(batch: PreparedObsidianBatch, bytes: ByteArray)
    fun batches(): List<PreparedObsidianBatch>
    fun batchBytes(root: String, name: String): ByteArray?
    fun markSpooled(root: String, name: String)
    fun retireBatch(root: String, name: String)
}

data class PreparedObsidianBatch(
    val root: String, val vault: String, val name: String, val keys: WireKeys,
    val lines: Int, val initialNotes: Int, val spooled: Boolean = false,
)

/** True while a note change from any vault is kept here and isn't in the spool, where status counts it. */
fun ObsidianLedger.holdsUnspooledChanges(): Boolean =
    batches().any { !it.spooled } || roots().any { keys(it, "pending").isNotEmpty() }

data class ObsidianEntry(val path: String, val modifiedMs: Long?, val size: Long?, val documentId: String)
sealed interface ObsidianRead {
    data class Stable(val text: String, val fileId: String? = null, val observedMs: Long? = null) : ObsidianRead
    data object Unavailable : ObsidianRead
    data object TooLarge : ObsidianRead
}

data class ObsidianScanResult(val found: Int, val changed: Int, val tooLarge: Int, val unavailable: Int)

private data class NoteRow(
    val modifiedMs: Long?, val size: Long?, val fileId: String?, val hash: String?,
    val lastReportedMs: Long?, val missingMs: Long? = null, val removed: Boolean = false,
    val priorSentWindow: String? = null,
    val incarnation: String? = null,
    val sealedPath: String? = null,
    val displacedSealedPaths: List<String> = emptyList(),
    val pendingKeys: List<String> = emptyList(),
) {
    fun encode(): String {
        val m = linkedMapOf<String, Any?>(
            "mtime" to modifiedMs, "size" to size, "id" to fileId,
            "hash" to hash, "reported" to lastReportedMs, "missing" to missingMs, "removed" to removed,
            "sent" to priorSentWindow,
        )
        if (incarnation != null) m["inc"] = incarnation
        if (sealedPath != null) m["sp"] = sealedPath
        if (displacedSealedPaths.isNotEmpty()) m["dsp"] = displacedSealedPaths
        if (pendingKeys.isNotEmpty()) m["pk"] = pendingKeys
        return toJson(m)
    }
}

private fun stringList(value: Any?): List<String> =
    (value as? List<*>)?.map { it as String } ?: emptyList()

private fun rowFrom(text: String): NoteRow {
    val m = parseJson(text) as Map<*, *>
    fun number(k: String) = (m[k] as? Number)?.toLong()
    return NoteRow(
        number("mtime"), number("size"), m["id"] as String?, m["hash"] as String?,
        number("reported"), number("missing"), m["removed"] as Boolean, m["sent"] as String?,
        m["inc"] as? String, m["sp"] as? String, stringList(m["dsp"]), stringList(m["pk"]),
    )
}

private data class Pending(
    val line: ObsidianChange, val first: Boolean, val initial: Boolean, val zoneId: String? = null,
    val incarnation: String? = null, val replacesSentWindow: String? = null,
) {
    fun encode(): String {
        val m = linkedMapOf<String, Any?>(
            "line" to line.encode(), "first" to first, "initial" to initial, "zone" to zoneId,
        )
        if (incarnation != null) m["inc"] = incarnation
        if (replacesSentWindow != null) m["sw"] = replacesSentWindow
        return toJson(m)
    }
}
private fun pendingFrom(text: String): Pending {
    val m = parseJson(text) as Map<*, *>
    return Pending(
        decodeObsidianChange(m["line"] as String), m["first"] as Boolean, m["initial"] as Boolean,
        m["zone"] as? String, m["inc"] as? String, m["sw"] as? String,
    )
}
private fun pendingKey(window: String, path: String) = "$window/$path"
private fun pendingWindow(key: String): String {
    val first = key.indexOf('/')
    val second = if (first >= 0) key.indexOf('/', first + 1) else -1
    return if (second >= 0) key.substring(0, second) else key.substring(0, 19)
}
private fun pendingPath(key: String): String {
    val first = key.indexOf('/')
    val second = if (first >= 0) key.indexOf('/', first + 1) else -1
    return if (second >= 0) key.substring(second + 1) else key.substring(20)
}
private fun stampMs(stamp: String): Long = OffsetDateTime.parse(stamp).toInstant().toEpochMilli()
private fun maxWindow(a: String?, b: String?): String? = listOfNotNull(a, b).maxOrNull()
private fun sortedDistinctPaths(paths: Iterable<String>): List<String> = paths.distinct().sortedWith(::compareObsidianText)
private fun addPendingKey(keys: List<String>, key: String): List<String> = if (key in keys) keys else keys + key
private fun removePendingKey(keys: List<String>, key: String): List<String> = if (key in keys) keys.filter { it != key } else keys
private fun isIncarnationActive(incarnation: String?, rows: Map<String, NoteRow>): Boolean =
    incarnation != null && rows.values.any { !it.removed && it.incarnation == incarnation }
private fun adoptSealedSlot(
    row: NoteRow,
    origin: String,
    sentWindow: String?,
    asDisplaced: Boolean = false,
    advanceSentWindow: Boolean = !asDisplaced,
): NoteRow {
    if (asDisplaced) {
        val nextSent = if (advanceSentWindow) maxWindow(row.priorSentWindow, sentWindow) else row.priorSentWindow
        val nextDisplaced = if (row.sealedPath == origin || origin in row.displacedSealedPaths) {
            row.displacedSealedPaths
        } else {
            sortedDistinctPaths(row.displacedSealedPaths + origin)
        }
        if (nextSent == row.priorSentWindow && nextDisplaced === row.displacedSealedPaths) return row
        return row.copy(priorSentWindow = nextSent, displacedSealedPaths = nextDisplaced)
    }
    val nextSent = maxWindow(row.priorSentWindow, sentWindow)
    return if (row.sealedPath == null || row.sealedPath == origin) {
        row.copy(
            priorSentWindow = nextSent,
            sealedPath = origin,
            displacedSealedPaths = row.displacedSealedPaths.filter { it != origin },
        )
    } else {
        row.copy(
            priorSentWindow = nextSent,
            displacedSealedPaths = sortedDistinctPaths(row.displacedSealedPaths + origin),
        )
    }
}
private fun recordClosedNonRemoved(row: NoteRow, key: String, windowId: String, line: ObsidianChange): NoteRow {
    val path = line.path
    val previousPath = line.previousPath
    val displaced = row.displacedSealedPaths.filterTo(mutableListOf()) { it != path && it != previousPath }
    val oldSealed = row.sealedPath
    val nextPriorSent: String
    val nextSealed: String
    if (row.priorSentWindow == null || windowId >= row.priorSentWindow) {
        nextPriorSent = windowId
        if (oldSealed != null && oldSealed != path && oldSealed != previousPath && oldSealed !in displaced) {
            displaced += oldSealed
        }
        nextSealed = path
    } else {
        nextPriorSent = row.priorSentWindow
        if (oldSealed == null || oldSealed == previousPath) {
            nextSealed = path
        } else if (oldSealed != path) {
            if (path !in displaced) displaced += path
            nextSealed = oldSealed
        } else {
            nextSealed = oldSealed
        }
    }
    return row.copy(
        priorSentWindow = nextPriorSent,
        sealedPath = nextSealed,
        displacedSealedPaths = sortedDistinctPaths(displaced),
        pendingKeys = removePendingKey(row.pendingKeys, key),
    )
}

private data class AdoptedSealed(val path: String, val sentWindow: String?)
private data class EmitResult(
    val placed: Boolean,
    val countedInitial: Boolean = false,
    val initialDecrement: Int = 0,
    val adoptedSealed: AdoptedSealed? = null,
    val changedAtMs: Long = 0L,
    val pendingKey: String? = null,
    val removedPendingKeys: List<String> = emptyList(),
    val removedDisplacedPath: String? = null,
)
private data class DisplacedRemoval(val key: String, val pending: Pending)
private data class CollectedPending(
    val entries: List<Pair<String, Pending>>,
    val missingPendingKey: Boolean,
    val hitFirst: Boolean,
)
private data class PlannedRemoval(val key: String, val pending: Pending, val stampMs: Long)
private data class PlannedRestamp(val oldKey: String, val newKey: String, val pending: Pending)
private data class DueWindow(val key: String, val keys: List<String>, val vault: String, val window: WireKeys)

/** All mutation is serialized by the platform session and each scan is a single ledger transaction. */
class ObsidianEngine(private val ledger: ObsidianLedger, private val zone: ZoneId) {
    /** Only content work is resumable. Presence and reported state remain a complete-scan transaction. */
    fun entriesNeedingRead(root: String, entries: List<ObsidianEntry>): List<ObsidianEntry> = entries.filter { entry ->
        reportableObsidianPath(entry.path) && (entry.size == null || entry.size <= OBSIDIAN_MAX_TEXT_BYTES) &&
            !unchanged(ledger.get(root, "rows", entry.path)?.let(::rowFrom), entry)
    }
    private fun unchanged(old: NoteRow?, entry: ObsidianEntry): Boolean =
        old != null && !old.removed && old.hash != null && entry.modifiedMs != null && entry.modifiedMs > 0 &&
            entry.size != null && old.modifiedMs == entry.modifiedMs && old.size == entry.size

    fun scan(root: String, vault: String, entries: List<ObsidianEntry>, now: Long,
        read: (ObsidianEntry) -> ObsidianRead, cancelled: () -> Boolean = { false },
        progress: (Int, Int) -> Unit = { _, _ -> }, readStageToken: String? = null,
    ): ObsidianScanResult = ledger.transaction {
        if (readStageToken != null && ledger.get(root, "meta", "read_stage_applied") == readStageToken) {
            return@transaction ObsidianScanResult(ledger.get(root, "meta", "found")?.toInt() ?: 0, 0,
                ledger.get(root, "meta", "too_large")?.toInt() ?: 0, ledger.get(root, "meta", "unavailable")?.toInt() ?: 0)
        }
        require(vault.toByteArray(Charsets.UTF_8).size in 1..128 && vault.none { Character.isISOControl(it) })
        val notes = entries.filter { reportableObsidianPath(it.path) }.sortedWith { a, b -> compareObsidianText(a.path, b.path) }
        require(notes.map { it.path }.toSet().size == notes.size) { "duplicate vault path" }
        val rows = ledger.keys(root, "rows").associateWith { rowFrom(requireNotNull(ledger.get(root, "rows", it))) }.toMutableMap()
        val present = notes.map { it.path }.toSet()
        val missing = rows.filter { (path, row) -> path !in present && !row.removed }.toMutableMap()
        val baseline = ledger.get(root, "meta", "baseline") == null
        val lastScan = ledger.get(root, "meta", "last_scan")?.toLong() ?: Long.MIN_VALUE
        val earliest = notes.mapNotNull { it.modifiedMs }.filter { it > lastScan && it <= now }.minOrNull() ?: now
        var changes = 0; var tooLarge = 0; var unavailable = 0; var uncertainNewcomer = false
        ledger.put(root, "meta", "vault", vault)
        for ((index, entry) in notes.withIndex()) {
            if (cancelled()) throw CancellationException("vault scan cancelled")
            var old = rows[entry.path]
            // Presence alone resets the missing hold, even when its contents cannot be read.
            if (old?.missingMs != null) {
                old = old.copy(missingMs = null)
                rows[entry.path] = old; save(root, entry.path, old)
            }
            if (unchanged(old, entry)) { progress(index + 1, notes.size); continue }
            if (baseline) known(root, entry.path, "baseline", 0)
            val content = if (entry.size != null && entry.size > OBSIDIAN_MAX_TEXT_BYTES) ObsidianRead.TooLarge else read(entry)
            when (content) {
                ObsidianRead.Unavailable -> { unavailable++; if (old == null || old.removed) uncertainNewcomer = true }
                ObsidianRead.TooLarge -> { tooLarge++; if (old == null || old.removed) uncertainNewcomer = true }
                is ObsidianRead.Stable -> {
                    val bytes = content.text.toByteArray(Charsets.UTF_8)
                    if (bytes.size > OBSIDIAN_MAX_TEXT_BYTES) {
                        tooLarge++
                    } else {
                        val observed = content.observedMs ?: now
                        val hash = obsidianHash(bytes)
                        if (old != null && !old.removed && old.hash == hash) {
                            val unchanged = old.copy(modifiedMs = entry.modifiedMs, size = entry.size,
                                fileId = content.fileId, missingMs = null)
                            rows[entry.path] = unchanged; save(root, entry.path, unchanged)
                        } else {
                            // Provider document IDs are opaque and may change on rename. Only a platform
                            // adapter's measured filesystem identity, or matching text, is a rename witness.
                            val sameId = content.fileId?.let { id -> missing.entries.firstOrNull { it.value.fileId == id } }
                            val partner = if (old == null || old.removed) sameId ?: missing.entries.firstOrNull { it.value.hash == hash } else null
                            val prior = partner?.value ?: old
                            val activePrior = partner?.value ?: old?.takeIf { !it.removed }
                            val previous = partner?.key
                            if (previous != null) missing.remove(previous)
                            val pureRename = previous != null && prior?.hash == hash
                            val modified = if (pureRename) minOf(earliest, observed) else entry.modifiedMs?.takeIf {
                                it > 0 && it <= observed && (prior?.lastReportedMs == null || it > prior.lastReportedMs)
                            } ?: observed
                            val sentFloor = listOfNotNull(
                                activePrior?.priorSentWindow,
                                ledger.get(root, "sent", entry.path),
                                previous?.let { ledger.get(root, "sent", it) },
                            ).maxOrNull()
                            var stamp = obsidianStamp(modified, zone)
                            if (sentFloor != null && obsidianWindowId(stamp) <= sentFloor) stamp = obsidianStamp(observed, zone)
                            if (sentFloor != null && obsidianWindowId(stamp) <= sentFloor) {
                                // Do not acknowledge content that cannot yet occupy a fresh window.
                                progress(index + 1, notes.size); continue
                            }
                            val line = ObsidianChange(if (previous == null) "changed" else "renamed", stamp, hash,
                                obsidianStamp(observed, zone), entry.path, previous, content.text, vault)
                            if (line.encode().toByteArray(Charsets.UTF_8).size + 1 > OBSIDIAN_MAX_FILE_BYTES) {
                                tooLarge++; progress(index + 1, notes.size); continue
                            }
                            val first = activePrior?.lastReportedMs == null
                            val incarnation = if (activePrior == null) UUID.randomUUID().toString() else activePrior.incarnation
                            val rowWasSealed = activePrior != null && (
                                activePrior.priorSentWindow != null ||
                                    activePrior.sealedPath != null ||
                                    activePrior.displacedSealedPaths.isNotEmpty()
                                )
                            val result = emit(
                                root,
                                Pending(line, first, baseline && first, zone.id, incarnation = incarnation),
                                activePrior,
                                rowWasSealed,
                                baseline,
                                sentFloor,
                                observed,
                                rows,
                            )
                            if (!result.placed) {
                                progress(index + 1, notes.size); continue
                            }
                            val nextPendingKeys = if (incarnation != null) {
                                var pendingKeys = activePrior?.pendingKeys ?: emptyList()
                                for (removedKey in result.removedPendingKeys) {
                                    pendingKeys = removePendingKey(pendingKeys, removedKey)
                                }
                                if (result.pendingKey != null) {
                                    pendingKeys = addPendingKey(pendingKeys, result.pendingKey)
                                }
                                pendingKeys
                            } else {
                                emptyList()
                            }
                            var nextDisplaced = activePrior?.displacedSealedPaths ?: emptyList()
                            if (result.removedDisplacedPath != null) {
                                nextDisplaced = nextDisplaced.filter { it != result.removedDisplacedPath }
                            }
                            var updated = NoteRow(
                                entry.modifiedMs, entry.size, content.fileId, hash,
                                result.changedAtMs,
                                priorSentWindow = activePrior?.priorSentWindow,
                                incarnation = incarnation,
                                sealedPath = activePrior?.sealedPath,
                                displacedSealedPaths = nextDisplaced,
                                pendingKeys = nextPendingKeys,
                            )
                            if (result.adoptedSealed != null) {
                                val adopted = result.adoptedSealed
                                updated = adoptSealedSlot(updated, adopted.path, adopted.sentWindow)
                                if (adopted.sentWindow != null) {
                                    val existingSent = ledger.get(root, "sent", adopted.path)
                                    if (existingSent == null || adopted.sentWindow > existingSent) {
                                        ledger.put(root, "sent", adopted.path, adopted.sentWindow)
                                    }
                                }
                            }
                            if (previous != null) {
                                ledger.remove(root, "rows", previous); rows.remove(previous); missing.remove(previous)
                                moveKnown(root, previous, entry.path, observed)
                            }
                            rows[entry.path] = updated; save(root, entry.path, updated)
                            if (!baseline && !isKnown(root, entry.path)) {
                                known(root, entry.path, "new", observed)
                                increment(root, "notes_total", 1)
                            }
                            ledger.put(root, "meta", "last_taken", now.toString())
                            if (result.countedInitial) increment(root, "initial_total", 1)
                            if (result.initialDecrement > 0) decrementInitialTotal(root, result.initialDecrement)
                            changes++
                        }
                    }
                }
            }
            progress(index + 1, notes.size)
        }
        // An unreadable or oversized newcomer might be a renamed missing note. Hold uncertain deletes.
        if (!uncertainNewcomer) for (path in missing.keys.sortedWith(::compareObsidianText)) {
            if (cancelled()) throw CancellationException("vault scan cancelled")
            val row = rows[path] ?: continue
            if (row.removed) continue
            if (row.missingMs == null) {
                val held = row.copy(missingMs = now)
                rows[path] = held; save(root, path, held)
                continue
            }
            if (row.lastReportedMs == null) continue
            val collected = collectPending(root, path, row)
            val wasSealed = if (row.incarnation != null) {
                row.priorSentWindow != null || row.sealedPath != null || collected.missingPendingKey
            } else {
                row.priorSentWindow != null || row.sealedPath != null || !collected.hitFirst
            }
            val droppedSorted = collected.entries.sortedWith(
                compareBy<Pair<String, Pending>>({ stampMs(it.second.line.changedAt) }, { it.first }),
            )
            val droppedKeys = collected.entries.mapTo(linkedSetOf()) { it.first }
            val targetList = mutableListOf<String>()
            if (wasSealed) {
                val origin = row.sealedPath ?: droppedSorted.firstNotNullOfOrNull { it.second.line.previousPath } ?: path
                targetList += origin
            }
            targetList += row.displacedSealedPaths
            val targets = sortedDistinctPaths(targetList)

            val removals = mutableListOf<PlannedRemoval>()
            val restamps = mutableListOf<PlannedRestamp>()
            val occupantUpdates = linkedMapOf<String, NoteRow>()
            val sentFloorUpdates = linkedMapOf<String, String>()
            var deferred = false
            for (origin in targets) {
                val occupant = if (origin != path) {
                    rows[origin]?.takeIf { !it.removed && it.lastReportedMs != null }
                } else {
                    null
                }
                if (occupant != null) {
                    val occupantCollected = collectPending(root, origin, occupant)
                    val oWasSealed = if (occupant.incarnation != null) {
                        occupant.priorSentWindow != null || occupant.sealedPath != null || occupantCollected.missingPendingKey
                    } else {
                        occupant.priorSentWindow != null || occupant.sealedPath != null || !occupantCollected.hitFirst
                    }
                    val occupantPending = occupantCollected.entries.filter { it.first !in droppedKeys }
                    val hasCrossPathOrRename = occupantPending.any {
                        it.second.line.change != "removed" &&
                            (it.second.line.path != origin || it.second.line.change == "renamed")
                    }
                    val asDisplaced = occupant.sealedPath == null && hasCrossPathOrRename
                    val sw = maxWindow(row.priorSentWindow, ledger.get(root, "sent", origin))
                    var nextOccupant = adoptSealedSlot(
                        occupant,
                        origin,
                        sw,
                        asDisplaced = asDisplaced,
                        advanceSentWindow = !asDisplaced || oWasSealed,
                    )
                    if (asDisplaced && !oWasSealed && sw != null) {
                        sentFloorUpdates[origin] = maxWindow(sentFloorUpdates[origin], sw)!!
                    }
                    if (sw != null) {
                        val occPendingAtOrigin = collectOccupantPendingAtPath(root, origin, occupant, droppedKeys)
                        val hasNewerPending = occPendingAtOrigin.any { obsidianWindowId(it.second.line.changedAt) > sw }
                        if (!hasNewerPending) {
                            val highestOld = occPendingAtOrigin
                                .filter { obsidianWindowId(it.second.line.changedAt) <= sw }
                                .maxWithOrNull(
                                    compareBy<Pair<String, Pending>>(
                                        { obsidianWindowId(it.second.line.changedAt) },
                                        { stampMs(it.second.line.changedAt) },
                                    ),
                                )
                            if (highestOld != null) {
                                val nowStamp = obsidianStamp(now, zone)
                                val nowWindow = obsidianWindowId(nowStamp)
                                val newKey = pendingKey(nowWindow, origin)
                                val collision = newKey != highestOld.first &&
                                    newKey !in droppedKeys &&
                                    ledger.get(root, "pending", newKey) != null
                                if (nowWindow <= sw || collision) {
                                    deferred = true
                                    break
                                }
                                val restamped = highestOld.second.copy(
                                    line = highestOld.second.line.copy(changedAt = nowStamp),
                                    zoneId = zone.id,
                                )
                                val nextStampMs = stampMs(nowStamp)
                                restamps += PlannedRestamp(highestOld.first, newKey, restamped)
                                nextOccupant = nextOccupant.copy(
                                    pendingKeys = if (occupant.incarnation != null) {
                                        addPendingKey(removePendingKey(nextOccupant.pendingKeys, highestOld.first), newKey)
                                    } else {
                                        nextOccupant.pendingKeys
                                    },
                                    lastReportedMs = maxOf(nextOccupant.lastReportedMs ?: Long.MIN_VALUE, nextStampMs),
                                )
                            } else if (occupant.priorSentWindow != null && occupant.priorSentWindow <= sw) {
                                nextOccupant = nextOccupant.copy(modifiedMs = Long.MIN_VALUE, hash = null)
                            }
                        }
                    }
                    occupantUpdates[origin] = nextOccupant
                } else {
                    val targetFloor = maxWindow(row.priorSentWindow, ledger.get(root, "sent", origin))
                    var stamp = obsidianStamp(row.missingMs, zone)
                    if (targetFloor != null && obsidianWindowId(stamp) <= targetFloor) stamp = obsidianStamp(now, zone)
                    var win = obsidianWindowId(stamp)
                    var key = pendingKey(win, origin)
                    var existing = if (key in droppedKeys) null else ledger.get(root, "pending", key)?.let(::pendingFrom)
                    if (existing != null && existing.line.change != "removed") {
                        stamp = obsidianStamp(now, zone)
                        win = obsidianWindowId(stamp)
                        key = pendingKey(win, origin)
                        existing = if (key in droppedKeys) null else ledger.get(root, "pending", key)?.let(::pendingFrom)
                    }
                    if ((targetFloor != null && win == targetFloor) || (existing != null && existing.line.change != "removed")) {
                        deferred = true
                        break
                    }
                    val mergedFloor = maxWindow(targetFloor, existing?.replacesSentWindow)
                    val removalPending = Pending(
                        ObsidianChange("removed", stamp, null, obsidianStamp(row.missingMs, zone), origin, null, null, vault),
                        first = false,
                        initial = false,
                        zoneId = zone.id,
                        incarnation = null,
                        replacesSentWindow = mergedFloor,
                    )
                    removals += PlannedRemoval(key, removalPending, stampMs(stamp))
                }
            }
            if (deferred) continue

            for (key in droppedKeys) ledger.remove(root, "pending", key)
            decrementInitialTotal(root, collected.entries.count { it.second.initial })
            for (removal in removals) {
                ledger.remove(root, "pending", removal.key)
                ledger.put(root, "pending", removal.key, removal.pending.encode())
            }
            for (restamp in restamps) {
                ledger.remove(root, "pending", restamp.oldKey)
                ledger.put(root, "pending", restamp.newKey, restamp.pending.encode())
            }
            for ((origin, nextOccupant) in occupantUpdates) {
                rows[origin] = nextOccupant
                save(root, origin, nextOccupant)
            }
            for ((originPath, floor) in sentFloorUpdates) {
                val existing = ledger.get(root, "sent", originPath)
                if (existing == null || floor > existing) {
                    ledger.put(root, "sent", originPath, floor)
                }
            }
            if (!wasSealed && row.displacedSealedPaths.isEmpty()) {
                ledger.remove(root, "rows", path)
                rows.remove(path)
            } else {
                val tombstoneMs = removals.map { it.stampMs }.maxOrNull() ?: row.missingMs
                val tombstone = row.copy(
                    removed = true,
                    lastReportedMs = tombstoneMs,
                    missingMs = null,
                    priorSentWindow = null,
                    incarnation = null,
                    sealedPath = null,
                    displacedSealedPaths = emptyList(),
                    pendingKeys = emptyList(),
                )
                rows[path] = tombstone
                save(root, path, tombstone)
            }
            ledger.put(root, "meta", "last_taken", now.toString())
            changes++
        }
        ledger.put(root, "meta", "baseline", "1")
        ledger.put(root, "meta", "last_scan", now.toString())
        ledger.put(root, "meta", "found", notes.size.toString())
        ledger.put(root, "meta", "too_large", tooLarge.toString())
        ledger.put(root, "meta", "unavailable", unavailable.toString())
        if (readStageToken != null) ledger.put(root, "meta", "read_stage_applied", readStageToken)
        ObsidianScanResult(notes.size, changes, tooLarge, unavailable)
    }

    /**
     * A new pairing: the next scan of every tree is a first send again, each note stamped at its own
     * change time as a first turn-on stamps it, and the same-name approvals kept under [settingsRoot]
     * are dropped so the check runs before that send. The tree, its grant, pending lines, frozen
     * batches and the lifetime counters stay: what is held goes to the journal paired now.
     */
    fun firstSetupAgain(settingsRoot: String) = ledger.transaction {
        for (root in ledger.roots().filter { it != settingsRoot }) {
            for (bucket in listOf("rows", "sent", "read_stage")) {
                for (key in ledger.keys(root, bucket)) ledger.remove(root, bucket, key)
            }
            for (key in listOf(
                "baseline", "last_scan", "initial_total", "initial_sent",
                "too_large", "unavailable",
                "read_stage_active", "read_stage_applied",
            )) {
                ledger.remove(root, "meta", key)
            }
        }
        for (key in ledger.keys(settingsRoot, OBSIDIAN_APPROVALS)) ledger.remove(settingsRoot, OBSIDIAN_APPROVALS, key)
    }

    private fun save(root: String, path: String, row: NoteRow) = ledger.put(root, "rows", path, row.encode())
    private fun known(root: String, path: String, kind: String, observed: Long) {
        val hash = obsidianHash(path.toByteArray(Charsets.UTF_8))
        if (ledger.get(root, "known", hash) != null) return
        ledger.put(root, "known", hash, "1")
        enqueueObsidianCounter(ledger, root, kind, hash, observedMs = observed)
    }
    private fun isKnown(root: String, path: String) = ledger.get(root, "known", obsidianHash(path.toByteArray(Charsets.UTF_8))) != null
    private fun moveKnown(root: String, from: String, to: String, observed: Long) {
        val oldHash = obsidianHash(from.toByteArray(Charsets.UTF_8))
        if (ledger.get(root, "known", oldHash) != null) {
            val newHash = obsidianHash(to.toByteArray(Charsets.UTF_8))
            ledger.remove(root, "known", oldHash); ledger.put(root, "known", newHash, "1")
            enqueueObsidianCounter(ledger, root, "rename", newHash, oldHash, observed)
        }
    }
    private fun increment(root: String, key: String, n: Int) {
        ledger.put(root, "meta", key, ((ledger.get(root, "meta", key)?.toLong() ?: 0) + n).toString())
    }
    private fun decrementInitialTotal(root: String, n: Int) {
        if (n <= 0) return
        val current = ledger.get(root, "meta", "initial_total")?.toLong() ?: 0L
        val floor = maxOf(0L, ledger.get(root, "meta", "initial_sent")?.toLong() ?: 0L)
        ledger.put(root, "meta", "initial_total", maxOf(floor, current - n).toString())
    }

    private fun collectPending(root: String, path: String, row: NoteRow): CollectedPending {
        val inc = row.incarnation
        if (inc != null) {
            val entries = mutableListOf<Pair<String, Pending>>()
            var missingKey = false
            for (key in row.pendingKeys.distinct()) {
                val raw = ledger.get(root, "pending", key)
                if (raw == null) {
                    missingKey = true
                    continue
                }
                val pending = pendingFrom(raw)
                if (pending.incarnation == inc && pending.line.change != "removed") {
                    entries += key to pending
                } else {
                    missingKey = true
                }
            }
            return CollectedPending(entries, missingKey, hitFirst = false)
        }
        val allKeys = ledger.keys(root, "pending").sortedWith(::compareObsidianText)
        val keySet = allKeys.toHashSet()
        val windows = allKeys.mapTo(linkedSetOf()) { pendingWindow(it) }.sortedDescending()
        val entries = mutableListOf<Pair<String, Pending>>()
        var currentPath = path
        var hitFirst = false
        for (win in windows) {
            if (row.priorSentWindow != null && win <= row.priorSentWindow) break
            val key = pendingKey(win, currentPath)
            if (key !in keySet) continue
            val raw = ledger.get(root, "pending", key) ?: continue
            val pending = pendingFrom(raw)
            if (pending.incarnation != null || pending.line.change == "removed") break
            entries += key to pending
            if (pending.first) {
                hitFirst = true
                break
            }
            if (pending.line.change == "renamed") {
                currentPath = requireNotNull(pending.line.previousPath)
            }
        }
        return CollectedPending(entries, missingPendingKey = false, hitFirst = hitFirst)
    }

    private fun collectOccupantPendingAtPath(
        root: String,
        origin: String,
        occupant: NoteRow,
        droppedKeys: Set<String>,
    ): List<Pair<String, Pending>> {
        val result = mutableListOf<Pair<String, Pending>>()
        val inc = occupant.incarnation
        if (inc != null) {
            for (key in occupant.pendingKeys.distinct()) {
                if (pendingPath(key) != origin || key in droppedKeys) continue
                val pending = ledger.get(root, "pending", key)?.let(::pendingFrom) ?: continue
                if (pending.incarnation == inc && pending.line.change != "removed") {
                    result += key to pending
                }
            }
            return result
        }
        for (key in ledger.keys(root, "pending").sortedWith(::compareObsidianText).asReversed()) {
            if (pendingPath(key) != origin || key in droppedKeys) continue
            val pending = ledger.get(root, "pending", key)?.let(::pendingFrom) ?: continue
            if (pending.incarnation != null || pending.line.change == "removed") break
            if (occupant.priorSentWindow != null && obsidianWindowId(pending.line.changedAt) <= occupant.priorSentWindow) break
            result += key to pending
            if (pending.first) break
        }
        return result
    }

    private fun planDisplacedRemoval(
        root: String,
        oldPath: String,
        vacatedKey: String,
        baseStamp: String,
        observedStamp: String,
        vault: String,
        activePrior: NoteRow,
    ): DisplacedRemoval? {
        val targetFloor = maxWindow(activePrior.priorSentWindow, ledger.get(root, "sent", oldPath))
        var stamp = baseStamp
        if (targetFloor != null && obsidianWindowId(stamp) <= targetFloor) stamp = observedStamp
        var win = obsidianWindowId(stamp)
        var key = pendingKey(win, oldPath)
        var existing = if (key == vacatedKey) null else ledger.get(root, "pending", key)?.let(::pendingFrom)
        if (existing != null && existing.line.change != "removed") {
            stamp = observedStamp
            win = obsidianWindowId(stamp)
            key = pendingKey(win, oldPath)
            existing = if (key == vacatedKey) null else ledger.get(root, "pending", key)?.let(::pendingFrom)
        }
        if ((targetFloor != null && win == targetFloor) || (existing != null && existing.line.change != "removed")) {
            return null
        }
        val mergedFloor = maxWindow(targetFloor, existing?.replacesSentWindow)
        return DisplacedRemoval(
            key,
            Pending(
                ObsidianChange("removed", stamp, null, observedStamp, oldPath, null, null, vault),
                first = false,
                initial = false,
                zoneId = zone.id,
                incarnation = null,
                replacesSentWindow = mergedFloor,
            ),
        )
    }

    private fun emit(
        root: String,
        incoming: Pending,
        activePrior: NoteRow?,
        rowWasSealed: Boolean,
        baseline: Boolean,
        sentFloor: String?,
        observedMs: Long,
        rows: Map<String, NoteRow>,
    ): EmitResult {
        tryEmitInWindow(root, incoming, activePrior, rowWasSealed, baseline, observedMs, rows)?.let { return it }
        val currentWindow = obsidianWindowId(incoming.line.changedAt)
        val observedStamp = obsidianStamp(observedMs, zone)
        val observedWindow = obsidianWindowId(observedStamp)
        if (observedWindow == currentWindow || (sentFloor != null && observedWindow == sentFloor)) {
            return EmitResult(placed = false)
        }
        val bumped = incoming.copy(line = incoming.line.copy(changedAt = observedStamp))
        if (bumped.line.encode().toByteArray(Charsets.UTF_8).size + 1 > OBSIDIAN_MAX_FILE_BYTES) {
            return EmitResult(placed = false)
        }
        return tryEmitInWindow(root, bumped, activePrior, rowWasSealed, baseline, observedMs, rows)
            ?: EmitResult(placed = false)
    }

    private fun tryEmitInWindow(
        root: String,
        incoming: Pending,
        activePrior: NoteRow?,
        rowWasSealed: Boolean,
        baseline: Boolean,
        observedMs: Long,
        rows: Map<String, NoteRow>,
    ): EmitResult? {
        var next = incoming
        val window = obsidianWindowId(next.line.changedAt)
        val here = pendingKey(window, next.line.path)
        val existing = ledger.get(root, "pending", here)?.let(::pendingFrom)
        val observedStamp = obsidianStamp(observedMs, zone)
        when (next.line.change) {
            "changed" -> {
                if (existing == null) {
                    ledger.put(root, "pending", here, next.encode())
                    return EmitResult(
                        placed = true,
                        countedInitial = next.initial,
                        changedAtMs = stampMs(next.line.changedAt),
                        pendingKey = here,
                    )
                }
                if (existing.line.change == "removed") {
                    next = next.copy(first = false, initial = false)
                    ledger.remove(root, "pending", here)
                    ledger.put(root, "pending", here, next.encode())
                    return EmitResult(
                        placed = true,
                        countedInitial = false,
                        adoptedSealed = AdoptedSealed(next.line.path, existing.replacesSentWindow),
                        changedAtMs = stampMs(next.line.changedAt),
                        pendingKey = here,
                    )
                }
                if (existing.incarnation == next.incarnation) {
                    next = next.copy(
                        first = existing.first || next.first,
                        initial = existing.initial || next.initial,
                        line = next.line.copy(
                            change = existing.line.change.takeIf { it == "renamed" } ?: "changed",
                            previousPath = existing.line.previousPath,
                        ),
                    )
                    ledger.remove(root, "pending", here)
                    ledger.put(root, "pending", here, next.encode())
                    return EmitResult(
                        placed = true,
                        countedInitial = !existing.initial && next.initial,
                        changedAtMs = stampMs(next.line.changedAt),
                        pendingKey = here,
                    )
                }
                val canCleanReplace = baseline ||
                    (existing.incarnation != null && !isIncarnationActive(existing.incarnation, rows))
                if (!canCleanReplace) return null
                // After a new pairing a waiting line can meet that pairing's first send of the same note:
                // it is then part of the first send, so the first-send count still closes.
                val keepRename = baseline && existing.line.change == "renamed"
                next = next.copy(
                    first = if (baseline) true else next.first,
                    initial = if (baseline) true else next.initial,
                    line = next.line.copy(
                        change = if (keepRename) "renamed" else "changed",
                        previousPath = if (keepRename) existing.line.previousPath else null,
                    ),
                )
                ledger.remove(root, "pending", here)
                ledger.put(root, "pending", here, next.encode())
                return EmitResult(
                    placed = true,
                    countedInitial = next.initial,
                    changedAtMs = stampMs(next.line.changedAt),
                    pendingKey = here,
                )
            }
            "renamed" -> {
                val oldPath = requireNotNull(next.line.previousPath)
                val from = pendingKey(window, oldPath)
                val previous = ledger.get(root, "pending", from)?.let(::pendingFrom)
                val canCollapsePrevious = previous != null &&
                    previous.line.change != "removed" &&
                    previous.incarnation == next.incarnation
                if (existing != null) {
                    if (existing.line.change == "removed") {
                        val sameWindowUnsealed = activePrior != null &&
                            activePrior.incarnation != null &&
                            !rowWasSealed &&
                            canCollapsePrevious &&
                            activePrior.pendingKeys.all { pendingWindow(it) == window }
                        if (!sameWindowUnsealed) return null
                        val prev = requireNotNull(previous)
                        next = next.copy(
                            line = next.line.copy(change = "changed", previousPath = null),
                            first = false,
                            initial = false,
                        )
                        ledger.remove(root, "pending", from)
                        ledger.remove(root, "pending", here)
                        ledger.put(root, "pending", here, next.encode())
                        return EmitResult(
                            placed = true,
                            countedInitial = false,
                            initialDecrement = if (prev.initial) 1 else 0,
                            adoptedSealed = AdoptedSealed(next.line.path, existing.replacesSentWindow),
                            changedAtMs = stampMs(next.line.changedAt),
                            pendingKey = here,
                            removedPendingKeys = listOf(from),
                        )
                    }
                    val canOverwrite = baseline ||
                        (existing.incarnation != null && !isIncarnationActive(existing.incarnation, rows))
                    if (!canOverwrite) return null
                }
                if (!canCollapsePrevious) {
                    ledger.remove(root, "pending", here)
                    ledger.put(root, "pending", here, next.encode())
                    return EmitResult(
                        placed = true,
                        countedInitial = false,
                        changedAtMs = stampMs(next.line.changedAt),
                        pendingKey = here,
                    )
                }
                val prev = requireNotNull(previous)
                var displacedRemoval: DisplacedRemoval? = null
                var removedDisplacedPath: String? = null
                next = when {
                    prev.first && !rowWasSealed -> next.copy(
                        line = next.line.copy(change = "changed", previousPath = null),
                        first = true,
                        initial = prev.initial,
                    )
                    prev.line.change == "renamed" && prev.line.previousPath == next.line.path -> {
                        if (activePrior != null && oldPath in activePrior.displacedSealedPaths) {
                            displacedRemoval = planDisplacedRemoval(
                                root, oldPath, from, next.line.changedAt, observedStamp, next.line.vault, activePrior,
                            ) ?: return null
                            removedDisplacedPath = oldPath
                        }
                        next.copy(
                            line = next.line.copy(change = "changed", previousPath = null),
                            initial = prev.initial,
                        )
                    }
                    prev.line.change == "renamed" -> {
                        if (activePrior != null && oldPath in activePrior.displacedSealedPaths) {
                            displacedRemoval = planDisplacedRemoval(
                                root, oldPath, from, next.line.changedAt, observedStamp, next.line.vault, activePrior,
                            ) ?: return null
                            removedDisplacedPath = oldPath
                        }
                        next.copy(
                            line = next.line.copy(previousPath = prev.line.previousPath),
                            initial = prev.initial,
                        )
                    }
                    else -> next.copy(first = false, initial = prev.initial)
                }
                ledger.remove(root, "pending", from)
                displacedRemoval?.let {
                    ledger.remove(root, "pending", it.key)
                    ledger.put(root, "pending", it.key, it.pending.encode())
                }
                ledger.remove(root, "pending", here)
                ledger.put(root, "pending", here, next.encode())
                return EmitResult(
                    placed = true,
                    countedInitial = false,
                    changedAtMs = stampMs(next.line.changedAt),
                    pendingKey = here,
                    removedPendingKeys = listOf(from),
                    removedDisplacedPath = removedDisplacedPath,
                )
            }
            else -> error("unexpected Obsidian change: ${next.line.change}")
        }
    }

    /** Freeze immutable bytes before staging into the shared spool. A restart resumes these exact bytes. */
    fun closeDueWindows(now: Long, cancelled: () -> Boolean = { false }) {
        for (root in ledger.roots()) {
            val keys = ledger.keys(root, "pending").sortedWith(::compareObsidianText)
            val groups = keys.groupBy { pendingWindow(it) }
            var incToPath: Map<String, String>? = null
            fun findActiveRow(pending: Pending): Pair<String, NoteRow>? {
                val directPath = pending.line.path
                val direct = ledger.get(root, "rows", directPath)?.let(::rowFrom)?.takeIf { !it.removed }
                val inc = pending.incarnation
                if (inc != null) {
                    if (direct?.incarnation == inc) return directPath to direct
                    val map = incToPath ?: run {
                        val built = mutableMapOf<String, String>()
                        for (rowPath in ledger.keys(root, "rows")) {
                            val row = ledger.get(root, "rows", rowPath)?.let(::rowFrom) ?: continue
                            if (!row.removed && row.incarnation != null) built[row.incarnation] = rowPath
                        }
                        incToPath = built
                        built
                    }
                    val mappedPath = map[inc] ?: return null
                    val mapped = ledger.get(root, "rows", mappedPath)?.let(::rowFrom)
                        ?.takeIf { !it.removed && it.incarnation == inc }
                    return mapped?.let { mappedPath to it }
                }
                return if (direct != null && direct.incarnation == null) directPath to direct else null
            }
            val dueGroups = groups.entries.mapNotNull { (windowKey, windowKeys) ->
                val first = pendingFrom(requireNotNull(ledger.get(root, "pending", windowKeys.first())))
                val window = obsidianWindow(first.line.changedAt).copy(zoneId = first.zoneId ?: zone.id)
                if (window.endEpochMs + OBSIDIAN_CLOSE_GRACE_MS > now) {
                    null
                } else {
                    DueWindow(windowKey, windowKeys, first.line.vault, window)
                }
            }.sortedWith(compareBy<DueWindow>({ it.window.startEpochMs }, { it.key }))
            for (due in dueGroups) {
                val windowKeys = due.keys
                val window = due.window
                var builder = ObsidianFileBuilder(window)
                var taken = mutableListOf<Pair<String, Pending>>()
                fun flush() {
                    val file = builder.finish() ?: return
                    ledger.transaction {
                        ledger.prepare(PreparedObsidianBatch(root, due.vault, file.name, file.keys,
                            taken.size, taken.count { it.second.initial }), file.bytes)
                        for ((key, pending) in taken) {
                            val windowId = obsidianWindowId(pending.line.changedAt)
                            ledger.remove(root, "pending", key)
                            val existingSent = ledger.get(root, "sent", pending.line.path)
                            if (existingSent == null || windowId > existingSent) {
                                ledger.put(root, "sent", pending.line.path, windowId)
                            }
                            if (pending.line.change != "removed") {
                                findActiveRow(pending)?.let { (rowPath, row) ->
                                    save(root, rowPath, recordClosedNonRemoved(row, key, windowId, pending.line))
                                }
                            }
                        }
                    }
                    builder = ObsidianFileBuilder(window); taken = mutableListOf()
                }
                for (key in windowKeys) {
                    if (cancelled()) throw CancellationException("vault flush cancelled")
                    val pending = pendingFrom(requireNotNull(ledger.get(root, "pending", key)))
                    val line = (pending.line.encode() + "\n").toByteArray(Charsets.UTF_8)
                    if (!builder.fits(line)) flush()
                    builder.add(line); taken += key to pending
                }
                flush()
            }
        }
    }
}
