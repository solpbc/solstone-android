// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc
package app.solstone.core.obsidian

import app.solstone.core.pl.parseJson
import app.solstone.core.pl.toJson
import java.time.OffsetDateTime
import java.time.ZoneId
import kotlin.test.*

class ObsidianEngineTest {
    private val zone = ZoneId.of("America/Denver")
    private val t = OffsetDateTime.parse("2026-11-08T09:42:33-07:00").toInstant().toEpochMilli()
    private fun entry(path: String, at: Long = t - 1000, text: String = "first") = ObsidianEntry(path, at, text.toByteArray().size.toLong(), path)
    private fun lines(s: MemoryLedger): List<ObsidianChange> = s.batches().flatMap { batch ->
        requireNotNull(s.batchBytes(batch.root, batch.name)).toString(Charsets.UTF_8).lineSequence()
            .filter { it.isNotEmpty() }.map(::decodeObsidianChange).toList()
    }
    @Test fun aWaitingWindowKeepsItsIanaZoneAcrossProcessAndZoneChanges() {
        val s = MemoryLedger()
        ObsidianEngine(s, zone).scan("a", "Notes", listOf(entry("a.md")), t,
            { ObsidianRead.Stable("first") })
        ObsidianEngine(s, ZoneId.of("Asia/Tokyo")).closeDueWindows(t + 300_000)
        val keys = s.batches().single().keys
        assertEquals("America/Denver", keys.zoneId)
        assertEquals(-7 * 3600, keys.utcOffsetSeconds)
        assertEquals("094000_300", keys.segment)
    }
    @Test fun goldenWireBytes() {
        val bytes = requireNotNull(javaClass.getResourceAsStream("/obsidian-notes-v1.jsonl")).readBytes()
        val encoded = bytes.toString(Charsets.UTF_8).lineSequence().filter { it.isNotEmpty() }
            .joinToString("\n", postfix = "\n") { decodeObsidianChange(it).encode() }.toByteArray()
        assertContentEquals(bytes, encoded)
        assertEquals("3e100d06fb18b4f45302cb3cf2cad1881e7183360649f0543ce4acf565b9f81e", obsidianHash(encoded))
        val window = obsidianWindow(decodeObsidianChange(bytes.toString(Charsets.UTF_8).lineSequence().first()).changedAt)
        assertEquals("20261108", window.day); assertEquals("094000_300", window.segment)
    }
    @Test fun reportablePathsAndUnicodeOrdering() {
        assertTrue(reportableObsidianPath("daily/A.MD"))
        for (p in listOf("a.txt", "../a.md", "a//b.md", "/a.md", ".obsidian/a.md", "Templates/a.md", "x\\a.md", "a\u0000.md")) {
            assertFalse(reportableObsidianPath(p), p)
        }
        assertTrue(compareObsidianText("\ue000.md", "\ud83d\ude00.md") < 0)
    }
    @Test fun firstSyncCoalescesAndBaselinesCounter() {
        val s = MemoryLedger(); val e = ObsidianEngine(s, zone)
        e.scan("a", "Notes", listOf(entry("a.md")), t, { ObsidianRead.Stable("first") })
        e.scan("a", "Notes", listOf(entry("a.md", t + 1000, "edited")), t + 2000, { ObsidianRead.Stable("edited") })
        assertNull(s.get("a", "meta", "notes_total"))
        e.closeDueWindows(t + 300_000)
        assertEquals(listOf("edited"), lines(s).map { it.text })
        assertEquals(1, s.batches().single().initialNotes)
        e.scan("a", "Notes", listOf(entry("a.md", t + 1000, "edited"), entry("new.md", t + 400_000)), t + 400_000,
            { ObsidianRead.Stable("first") })
        assertEquals("1", s.get("a", "meta", "notes_total"))
    }
    @Test fun renameContinuesIdentityAndDeleteWaitsAnotherScan() {
        val s = MemoryLedger(); val e = ObsidianEngine(s, zone)
        e.scan("a", "Notes", listOf(entry("old.md")), t, { ObsidianRead.Stable("first", "inode") })
        e.closeDueWindows(t + 300_000)
        e.scan("a", "Notes", listOf(entry("new.md", t + 400_000, "second")), t + 400_000,
            { ObsidianRead.Stable("second", "inode") })
        e.closeDueWindows(t + 900_000)
        assertEquals("renamed", lines(s).last().change)
        assertEquals("old.md", lines(s).last().previousPath)
        assertNull(s.get("a", "meta", "notes_total"))
        e.scan("a", "Notes", emptyList(), t + 1_000_000, { error("no read") })
        e.closeDueWindows(t + 1_500_000)
        assertEquals(2, lines(s).size)
        e.scan("a", "Notes", emptyList(), t + 1_600_000, { error("no read") })
        e.closeDueWindows(t + 2_000_000)
        assertEquals("removed", lines(s).last().change)
    }
    @Test fun sameWindowFirstSightThenRemovalDropsWithoutStuckProgress() {
        val s = MemoryLedger(); val e = ObsidianEngine(s, zone)
        e.scan("a", "Notes", listOf(entry("a.md")), t, { ObsidianRead.Stable("first") })
        e.scan("a", "Notes", emptyList(), t + 1000, { error("no read") })
        e.scan("a", "Notes", emptyList(), t + 2000, { error("no read") })
        e.closeDueWindows(t + 300_000)
        assertTrue(s.batches().isEmpty()); assertEquals("0", s.get("a", "meta", "initial_total"))
    }
    @Test fun unreadableAndTooLargeStayPresentThenRecover() {
        val s = MemoryLedger(); val e = ObsidianEngine(s, zone)
        e.scan("a", "Notes", listOf(entry("a.md")), t, { ObsidianRead.Stable("first") })
        e.closeDueWindows(t + 300_000)
        val before = s.get("a", "rows", "a.md")
        val changed = entry("a.md", t + 400_000, "changed")
        assertEquals(1, e.scan("a", "Notes", listOf(changed), t + 400_000, { ObsidianRead.Unavailable }).unavailable)
        assertEquals(before, s.get("a", "rows", "a.md"))
        assertEquals(1, e.scan("a", "Notes", listOf(changed), t + 500_000, { ObsidianRead.TooLarge }).tooLarge)
        assertEquals(before, s.get("a", "rows", "a.md"))
        e.scan("a", "Notes", listOf(changed), t + 600_000, { ObsidianRead.Stable("changed") })
        e.closeDueWindows(t + 1_000_000)
        assertEquals(listOf("changed", "changed"), lines(s).map { it.change })
        assertEquals("changed", lines(s).last().text)
    }
    @Test fun oldMetadataChangedContentUsesObservedAndAlreadySealedWindowDefers() {
        val s = MemoryLedger(); val e = ObsidianEngine(s, zone)
        val first = entry("a.md").copy(modifiedMs = null, size = null)
        e.scan("a", "Notes", listOf(first), t, { ObsidianRead.Stable("first") })
        e.closeDueWindows(t + 300_000)
        val before = s.get("a", "rows", "a.md")
        e.scan("a", "Notes", listOf(first), t + 1000, { ObsidianRead.Stable("changed") })
        assertEquals(before, s.get("a", "rows", "a.md"))
        e.scan("a", "Notes", listOf(first), t + 400_000, { ObsidianRead.Stable("changed") })
        e.closeDueWindows(t + 1_000_000)
        assertEquals(2, lines(s).size)
        assertEquals(obsidianStamp(t + 400_000, zone), lines(s).last().changedAt)
    }
    @Test fun oversizedNewcomerCannotTurnARenameIntoADeletion() {
        val s = MemoryLedger(); val e = ObsidianEngine(s, zone)
        e.scan("a", "Notes", listOf(entry("old.md")), t, { ObsidianRead.Stable("first", "inode") })
        e.closeDueWindows(t + 300_000)
        val huge = ObsidianEntry("new.md", t + 400_000, OBSIDIAN_MAX_TEXT_BYTES.toLong() + 1, "new")
        e.scan("a", "Notes", listOf(huge), t + 400_000, { error("oversized must not be read") })
        e.scan("a", "Notes", listOf(huge), t + 500_000, { error("oversized must not be read") })
        e.closeDueWindows(t + 1_000_000)
        assertEquals(listOf("changed"), lines(s).map { it.change })
    }
    @Test fun presentButUnreadableResetsTheMissingHold() {
        val s = MemoryLedger(); val e = ObsidianEngine(s, zone)
        e.scan("a", "Notes", listOf(entry("a.md")), t, { ObsidianRead.Stable("first") })
        e.closeDueWindows(t + 300_000)
        e.scan("a", "Notes", emptyList(), t + 400_000, { error("empty") })
        e.scan("a", "Notes", listOf(ObsidianEntry("a.md", null, null, "a")), t + 500_000, { ObsidianRead.Unavailable })
        e.scan("a", "Notes", emptyList(), t + 600_000, { error("empty") })
        e.closeDueWindows(t + 1_000_000)
        assertEquals(listOf("changed"), lines(s).map { it.change })
        e.scan("a", "Notes", emptyList(), t + 1_100_000, { error("empty") })
        e.closeDueWindows(t + 1_500_000)
        assertEquals(listOf("changed", "removed"), lines(s).map { it.change })
    }
    @Test fun independentVaultInventoriesPreserveWaitingMaterial() {
        val s = MemoryLedger(); val e = ObsidianEngine(s, zone)
        e.scan("a", "A", listOf(entry("a.md")), t, { ObsidianRead.Stable("first") })
        e.scan("b", "B", listOf(entry("b.md")), t, { ObsidianRead.Stable("first") })
        e.closeDueWindows(t + 300_000)
        assertEquals(setOf("A", "B"), lines(s).map { it.vault }.toSet())
        e.scan("a", "A", listOf(entry("a.md")), t + 400_000, { error("unchanged note must not be read") })
        assertEquals(2, lines(s).size)
    }
    @Test fun aChangeFromAnyVaultIsKeptHereUntilItIsSpooled() {
        val s = MemoryLedger(); val e = ObsidianEngine(s, zone)
        assertFalse(s.holdsUnspooledChanges())
        e.scan("earlier", "A", listOf(entry("a.md")), t, { ObsidianRead.Stable("first") })
        e.scan("current", "B", emptyList(), t, { error("no read") })
        assertTrue(s.batches().isEmpty())
        assertTrue(s.holdsUnspooledChanges(), "its window is still open, or the source is paused")
        e.closeDueWindows(t + 300_000)
        assertTrue(s.keys("earlier", "pending").isEmpty())
        assertTrue(s.holdsUnspooledChanges(), "the window is closed and not in the spool yet")
        s.batches().forEach { s.markSpooled(it.root, it.name) }
        assertFalse(s.holdsUnspooledChanges(), "what is in the spool is counted there")
    }
    @Test fun aNewPairingSendsTheVaultAgainAsAFirstSendAndAsksAboutTheNameAgain() {
        val s = MemoryLedger(); val e = ObsidianEngine(s, zone); val settings = "@settings"
        val notes = listOf(entry("a.md"), entry("b.md"))
        e.scan("a", "Notes", notes, t, { ObsidianRead.Stable("first") })
        e.closeDueWindows(t + 300_000)
        e.scan("a", "Notes", notes + entry("c.md", t + 399_000), t + 400_000, { ObsidianRead.Stable("first") })
        s.put(settings, OBSIDIAN_APPROVALS, obsidianApprovalKey("Notes"), "1")
        val held = s.batches().single()
        val waiting = s.keys("a", "pending")
        val counters = s.keys("a", "counter_ops")
        assertEquals(1, waiting.size)

        e.firstSetupAgain(settings)
        assertTrue(s.keys(settings, OBSIDIAN_APPROVALS).isEmpty(), "the same-name check runs before the next send")
        assertEquals(listOf(held), s.batches(), "a frozen batch still goes to the journal paired now")
        assertEquals(waiting, s.keys("a", "pending"))

        var reads = 0
        e.scan("a", "Notes", notes + entry("c.md", t + 399_000), t + 1_000_000, { reads++; ObsidianRead.Stable("first") })
        e.closeDueWindows(t + 1_500_000)
        assertEquals(3, reads, "every note is read again")
        val again = s.batches().filter { it.name != held.name }
        val sent = again.flatMap { b ->
            requireNotNull(s.batchBytes(b.root, b.name)).toString(Charsets.UTF_8).lineSequence()
                .filter { it.isNotEmpty() }.map(::decodeObsidianChange).toList()
        }
        assertEquals(listOf("a.md", "b.md", "c.md"), sent.map { it.path }.sorted())
        assertEquals(obsidianStamp(t - 1000, zone), sent.first { it.path == "a.md" }.changedAt, "stamped when the note changed")
        assertEquals("3", s.get("a", "meta", "initial_total"))
        assertEquals(3, again.sumOf { it.initialNotes }, "progress counts this journal's first send")
        assertEquals(counters, s.keys("a", "counter_ops"), "notes taken in are not counted twice")
    }

    @Test fun firstSetupAgainClearsStaleTooLargeAndUnavailableMeta() {
        val s = MemoryLedger()
        val e = ObsidianEngine(s, zone)
        val settings = "@settings"
        e.scan(
            "a",
            "Notes",
            listOf(entry("big.md"), entry("unavail.md")),
            t,
            { if (it.path == "big.md") ObsidianRead.TooLarge else ObsidianRead.Unavailable },
        )
        assertEquals("1", s.get("a", "meta", "too_large"))
        assertEquals("1", s.get("a", "meta", "unavailable"))

        e.firstSetupAgain(settings)
        assertNull(s.get("a", "meta", "too_large"))
        assertNull(s.get("a", "meta", "unavailable"))
        assertNull(s.get("a", "meta", "last_scan"))
    }
    @Test fun cancelledScanRollsBackMetadataAndPendingTogether() {
        val s = MemoryLedger(); val e = ObsidianEngine(s, zone); var stop = false
        assertFails { e.scan("a", "Notes", listOf(entry("a.md"), entry("b.md")), t,
            { ObsidianRead.Stable("first") }, cancelled = { stop }, progress = { _, _ -> stop = true }) }
        assertTrue(s.keys("a", "rows").isEmpty()); assertTrue(s.keys("a", "pending").isEmpty())
        e.scan("a", "Notes", listOf(entry("a.md")), t, { ObsidianRead.Stable("") })
        e.closeDueWindows(t + 300_000)
        assertEquals("", lines(s).single().text)
    }

    // Pre-fix falsification tests: use only pre-existing ObsidianEngine / MemoryLedger APIs.
    @Test fun crossWindowFirstGraceIsDropped() {
        val s = MemoryLedger(); val e = ObsidianEngine(s, zone)
        val w1 = OffsetDateTime.parse("2026-11-08T09:45:20-07:00").toInstant().toEpochMilli()
        e.scan("a", "Notes", listOf(entry("a.md", t - 1000, "first")), t, { ObsidianRead.Stable("first") })
        e.scan("a", "Notes", emptyList(), w1, { error("no read") })
        e.scan("a", "Notes", emptyList(), w1 + 10_000, { error("no read") })
        e.closeDueWindows(w1 + 600_000)
        assertTrue(s.batches().isEmpty())
        assertEquals("0", s.get("a", "meta", "initial_total"))
        assertNull(s.get("a", "rows", "a.md"))
    }
    @Test fun crossWindowPendingGraceEmitsOnlyRemoved() {
        val s = MemoryLedger(); val e = ObsidianEngine(s, zone)
        e.scan("a", "Notes", listOf(entry("a.md", t - 1000, "v1")), t, { ObsidianRead.Stable("v1") })
        e.closeDueWindows(t + 300_000)
        val baseline = s.batches().single()
        val w1 = OffsetDateTime.parse("2026-11-08T09:48:00-07:00").toInstant().toEpochMilli()
        val w2 = OffsetDateTime.parse("2026-11-08T09:50:20-07:00").toInstant().toEpochMilli()
        e.scan("a", "Notes", listOf(entry("a.md", w1 - 1000, "v2")), w1, { ObsidianRead.Stable("v2") })
        e.scan("a", "Notes", emptyList(), w2, { error("no read") })
        e.scan("a", "Notes", emptyList(), w2 + 10_000, { error("no read") })
        e.closeDueWindows(w2 + 600_000)
        val added = s.batches().filter { it.name != baseline.name }.flatMap { batch ->
            requireNotNull(s.batchBytes(batch.root, batch.name)).toString(Charsets.UTF_8).lineSequence()
                .filter { it.isNotEmpty() }.map(::decodeObsidianChange).toList()
        }
        val removed = added.single()
        assertEquals("removed", removed.change)
        assertEquals("a.md", removed.path)
        assertNull(removed.previousPath)
        assertNull(removed.text)
        assertNull(removed.contentHash)
        assertEquals(obsidianStamp(w2, zone), removed.changedAt)
    }

    private fun ms(iso: String): Long = OffsetDateTime.parse(iso).toInstant().toEpochMilli()
    private fun batchLines(s: MemoryLedger, batches: List<PreparedObsidianBatch>): List<ObsidianChange> = batches.flatMap { batch ->
        requireNotNull(s.batchBytes(batch.root, batch.name)).toString(Charsets.UTF_8).lineSequence()
            .filter { it.isNotEmpty() }.map(::decodeObsidianChange).toList()
    }
    private fun bucketMap(s: MemoryLedger, root: String, bucket: String): Map<String, String?> =
        s.keys(root, bucket).sorted().associateWith { s.get(root, bucket, it) }

    @Test fun crossWindowNeverSealedBaselineEditDropsAllAndClearsRow() {
        val s = MemoryLedger(); val e = ObsidianEngine(s, zone)
        val w1 = ms("2026-11-08T09:46:00-07:00")
        val w2 = ms("2026-11-08T09:51:00-07:00")
        val w3 = ms("2026-11-08T09:56:00-07:00")
        val w4 = ms("2026-11-08T10:01:00-07:00")
        val keep = entry("keep.md", w1, "stay")
        e.scan("a", "Notes", listOf(entry("a.md", w1, "v1"), keep), w1,
            { ObsidianRead.Stable(if (it.path == "a.md") "v1" else "stay") })
        e.scan("a", "Notes", listOf(entry("a.md", w2, "v2"), keep), w2, { ObsidianRead.Stable("v2") })
        assertEquals("2", s.get("a", "meta", "initial_total"))
        e.scan("a", "Notes", listOf(keep), w3, { error("no read") })
        e.scan("a", "Notes", listOf(keep), w3 + 10_000, { error("no read") })
        e.closeDueWindows(w3 + 600_000)
        val base = s.batches().single()
        assertEquals(1, base.initialNotes)
        assertEquals(listOf("changed" to "keep.md"), lines(s).map { it.change to it.path })
        assertTrue(s.keys("a", "pending").isEmpty())
        assertEquals("1", s.get("a", "meta", "initial_total"))
        assertNull(s.get("a", "rows", "a.md"))
        // Recreating and renaming in W4 behaves as a brand-new note (changed b.md, not renamed).
        e.scan("a", "Notes", listOf(entry("a.md", w4, "v3"), keep), w4, { ObsidianRead.Stable("v3", "idNew") })
        e.scan("a", "Notes", listOf(entry("b.md", w4 + 10_000, "v3"), keep), w4 + 10_000, { ObsidianRead.Stable("v3", "idNew") })
        e.closeDueWindows(w4 + 600_000)
        val emitted = batchLines(s, s.batches().filter { it.name != base.name }).single()
        assertEquals("changed", emitted.change)
        assertEquals("b.md", emitted.path)
        assertNull(emitted.previousPath)
        // Deleting a fresh never-sealed recreation produces zero batches.
        val s2 = MemoryLedger(); val e2 = ObsidianEngine(s2, zone)
        e2.scan("a", "Notes", listOf(entry("a.md", w1, "v1")), w1, { ObsidianRead.Stable("v1") })
        e2.scan("a", "Notes", emptyList(), w2, { error("no read") })
        e2.scan("a", "Notes", emptyList(), w2 + 10_000, { error("no read") })
        e2.scan("a", "Notes", listOf(entry("a.md", w4, "v2")), w4, { ObsidianRead.Stable("v2") })
        e2.scan("a", "Notes", emptyList(), w4 + 10_000, { error("no read") })
        e2.scan("a", "Notes", emptyList(), w4 + 20_000, { error("no read") })
        e2.closeDueWindows(w4 + 600_000)
        assertTrue(s2.batches().isEmpty())
    }

    @Test fun sameAndCrossWindowPreviouslySealedDropsEditsAndEmitsSingleRemoved() {
        val w0 = ms("2026-11-08T09:41:00-07:00")
        val w1 = ms("2026-11-08T09:47:00-07:00")
        val w2 = ms("2026-11-08T09:51:00-07:00")
        val w3 = ms("2026-11-08T09:56:00-07:00")
        // Multi-window W1 + W2 deleted in W3.
        val s = MemoryLedger(); val e = ObsidianEngine(s, zone)
        e.scan("a", "Notes", listOf(entry("a.md", w0, "v0")), w0, { ObsidianRead.Stable("v0") })
        e.closeDueWindows(w1)
        val base = s.batches().single()
        e.scan("a", "Notes", listOf(entry("a.md", w1, "v1")), w1, { ObsidianRead.Stable("v1") })
        e.scan("a", "Notes", listOf(entry("a.md", w2, "v2")), w2, { ObsidianRead.Stable("v2") })
        e.scan("a", "Notes", emptyList(), w3, { error("no read") })
        e.scan("a", "Notes", emptyList(), w3 + 10_000, { error("no read") })
        e.closeDueWindows(w3 + 600_000)
        val added = batchLines(s, s.batches().filter { it.name != base.name })
        val removed = added.single()
        assertEquals("removed", removed.change)
        assertEquals("a.md", removed.path)
        assertNull(removed.previousPath)
        assertNull(removed.text)
        assertNull(removed.contentHash)
        assertEquals(obsidianStamp(w3, zone), removed.changedAt)
        // Same-window W1 edit deleted in W1.
        val s2 = MemoryLedger(); val e2 = ObsidianEngine(s2, zone)
        e2.scan("a", "Notes", listOf(entry("a.md", w0, "v0")), w0, { ObsidianRead.Stable("v0") })
        e2.closeDueWindows(w1)
        val base2 = s2.batches().single()
        e2.scan("a", "Notes", listOf(entry("a.md", w1, "v1")), w1, { ObsidianRead.Stable("v1") })
        e2.scan("a", "Notes", emptyList(), w1 + 10_000, { error("no read") })
        e2.scan("a", "Notes", emptyList(), w1 + 20_000, { error("no read") })
        e2.closeDueWindows(w1 + 600_000)
        val added2 = batchLines(s2, s2.batches().filter { it.name != base2.name }).single()
        assertEquals("removed", added2.change)
        assertEquals("a.md", added2.path)
        assertEquals(obsidianStamp(w1 + 10_000, zone), added2.changedAt)
    }

    @Test fun crossWindowRenameDeleteAndSentBucketIsolation() {
        val w1 = ms("2026-11-08T09:41:00-07:00")
        val w2 = ms("2026-11-08T09:46:00-07:00")
        val w3 = ms("2026-11-08T09:51:00-07:00")
        val w4 = ms("2026-11-08T09:56:00-07:00")
        // Never-sealed A -> B across windows, delete B -> nothing.
        val s1 = MemoryLedger(); val e1 = ObsidianEngine(s1, zone)
        e1.scan("a", "Notes", listOf(entry("a.md", w1, "v1")), w1, { ObsidianRead.Stable("v1", "id1") })
        e1.scan("a", "Notes", listOf(entry("b.md", w2, "v1")), w2, { ObsidianRead.Stable("v1", "id1") })
        e1.scan("a", "Notes", emptyList(), w3, { error("no read") })
        e1.scan("a", "Notes", emptyList(), w3 + 10_000, { error("no read") })
        e1.closeDueWindows(w3 + 600_000)
        assertTrue(s1.batches().isEmpty())
        assertEquals("0", s1.get("a", "meta", "initial_total"))

        // W1 seals A while A -> B is pending in W2; A2 created at A in W2 and deleted in W3 emits zero removed;
        // B stays alive and emits removed A when later deleted in W4.
        val s2 = MemoryLedger(); val e2 = ObsidianEngine(s2, zone)
        e2.scan("a", "Notes", listOf(entry("a.md", w1, "v1")), w1, { ObsidianRead.Stable("v1", "id1") })
        e2.scan("a", "Notes", listOf(entry("b.md", w2, "v1")), w2, { ObsidianRead.Stable("v1", "id1") })
        // 09:47:00 closes W1 (due 09:46:30) while W2 (due 09:51:30) stays open.
        e2.closeDueWindows(w2 + 60_000)
        val w1Batch = s2.batches().single()
        assertEquals("20261108/094000_300", s2.get("a", "sent", "a.md"))
        e2.scan("a", "Notes", listOf(entry("b.md", w2, "v1"), entry("a.md", w2 + 70_000, "v2")), w2 + 70_000,
            { ObsidianRead.Stable("v2", "id2") })
        e2.scan("a", "Notes", listOf(entry("b.md", w2, "v1")), w3, { error("no read") })
        e2.scan("a", "Notes", listOf(entry("b.md", w2, "v1")), w3 + 10_000, { error("no read") })
        assertNull(s2.get("a", "pending", "20261108/094500_300/a.md"))
        assertNull(s2.get("a", "rows", "a.md"))
        assertTrue(s2.keys("a", "pending").all { it.endsWith("/b.md") })
        // Now delete B in W4 -> emits removed a.md.
        e2.scan("a", "Notes", emptyList(), w4, { error("no read") })
        e2.scan("a", "Notes", emptyList(), w4 + 10_000, { error("no read") })
        e2.closeDueWindows(w4 + 600_000)
        val added = batchLines(s2, s2.batches().filter { it.name != w1Batch.name })
        assertEquals(listOf("removed" to "a.md"), added.map { it.change to it.path })
    }

    @Test fun slotAdoptionKeepsOccupantAndHandlesBothLexicalOrders() {
        val w0 = ms("2026-11-08T09:41:00-07:00")
        val w1 = ms("2026-11-08T09:47:00-07:00")
        val w2 = ms("2026-11-08T09:52:00-07:00")

        fun setup(origin: String, moved: String): Triple<MemoryLedger, ObsidianEngine, PreparedObsidianBatch> {
            val s = MemoryLedger(); val e = ObsidianEngine(s, zone)
            e.scan("a", "Notes", listOf(entry(origin, w0, "v1")), w0, { ObsidianRead.Stable("v1", "id1") })
            e.closeDueWindows(w1)
            val base = s.batches().single()
            e.scan("a", "Notes", listOf(entry(moved, w1 + 10_000, "v1")), w1 + 10_000, { ObsidianRead.Stable("v1", "id1") })
            e.scan("a", "Notes", listOf(entry(moved, w1 + 10_000, "v1"), entry(origin, w1 + 20_000, "v2")),
                w1 + 20_000, { ObsidianRead.Stable("v2", "id2") })
            return Triple(s, e, base)
        }

        // Sequential: delete moved first keeps occupant with no removed; deleting occupant emits removed origin.
        run {
            val (s, e, base) = setup("a.md", "b.md")
            e.scan("a", "Notes", listOf(entry("a.md", w1 + 20_000, "v2")), w1 + 30_000, { error("no read") })
            e.scan("a", "Notes", listOf(entry("a.md", w1 + 20_000, "v2")), w1 + 40_000, { error("no read") })
            assertEquals(listOf("20261108/094500_300/a.md"), s.keys("a", "pending"))
            e.scan("a", "Notes", emptyList(), w2, { error("no read") })
            e.scan("a", "Notes", emptyList(), w2 + 10_000, { error("no read") })
            e.closeDueWindows(w2 + 600_000)
            assertEquals(listOf("removed" to "a.md"),
                batchLines(s, s.batches().filter { it.name != base.name }).map { it.change to it.path })
        }

        // Same-scan 2-miss of both in both lexical orders.
        for ((origin, moved) in listOf("a.md" to "b.md", "z.md" to "a.md")) {
            val (s, e, base) = setup(origin, moved)
            e.scan("a", "Notes", emptyList(), w1 + 30_000, { error("no read") })
            e.scan("a", "Notes", emptyList(), w1 + 40_000, { error("no read") })
            e.closeDueWindows(w1 + 600_000)
            assertEquals(listOf("removed" to origin),
                batchLines(s, s.batches().filter { it.name != base.name }).map { it.change to it.path }, "$origin -> $moved")
        }

        // Same-scan 2-miss moved + 1-miss occupant in both lexical orders.
        for ((origin, moved) in listOf("a.md" to "b.md", "z.md" to "a.md")) {
            val (s, e, base) = setup(origin, moved)
            e.scan("a", "Notes", listOf(entry(origin, w1 + 20_000, "v2")), w1 + 30_000, { error("no read") })
            e.scan("a", "Notes", emptyList(), w1 + 40_000, { error("no read") })
            // moved deleted (transferred slot to origin), origin held at 1st miss with missingMs set.
            assertEquals(listOf("20261108/094500_300/$origin"), s.keys("a", "pending"), "$origin -> $moved")
            e.scan("a", "Notes", emptyList(), w1 + 50_000, { error("no read") })
            e.closeDueWindows(w1 + 600_000)
            assertEquals(listOf("removed" to origin),
                batchLines(s, s.batches().filter { it.name != base.name }).map { it.change to it.path }, "$origin -> $moved")
        }
    }

    @Test fun slotTransferredOccupantSameWindowRenameEmitsRenamed() {
        val w0 = ms("2026-11-08T09:41:00-07:00")
        val w1 = ms("2026-11-08T09:47:00-07:00")
        val s = MemoryLedger(); val e = ObsidianEngine(s, zone)
        e.scan("a", "Notes", listOf(entry("a.md", w0, "v1")), w0, { ObsidianRead.Stable("v1", "id1") })
        e.closeDueWindows(w1)
        val base = s.batches().single()
        e.scan("a", "Notes", listOf(entry("b.md", w1 + 10_000, "v1")), w1 + 10_000, { ObsidianRead.Stable("v1", "id1") })
        e.scan("a", "Notes", listOf(entry("b.md", w1 + 10_000, "v1"), entry("a.md", w1 + 20_000, "v2")),
            w1 + 20_000, { ObsidianRead.Stable("v2", "id2") })
        e.scan("a", "Notes", listOf(entry("a.md", w1 + 20_000, "v2")), w1 + 30_000, { error("no read") })
        e.scan("a", "Notes", listOf(entry("a.md", w1 + 20_000, "v2")), w1 + 40_000, { error("no read") })
        e.scan("a", "Notes", listOf(entry("d.md", w1 + 50_000, "v2")), w1 + 50_000, { ObsidianRead.Stable("v2", "id2") })
        e.closeDueWindows(w1 + 600_000)
        val added = batchLines(s, s.batches().filter { it.name != base.name }).single()
        assertEquals("renamed", added.change)
        assertEquals("a.md", added.previousPath)
        assertEquals("d.md", added.path)
    }

    @Test fun slotTransferredPendingRestampPastPriorSentWindow() {
        // DST fall-back in America/Denver (2026-11-01): 01:10-07:00 has an earlier window ID than 01:50-06:00
        // while closing later in epoch time, leaving W_old/a.md pending when W0 closes.
        val s = MemoryLedger(); val e = ObsidianEngine(s, zone)
        val e0 = ms("2026-11-01T01:50:30-06:00")
        val e1 = ms("2026-11-01T01:05:30-07:00")
        val eOld = ms("2026-11-01T01:10:30-07:00")
        val eClose = ms("2026-11-01T01:11:00-07:00")
        val eMiss1 = ms("2026-11-01T01:12:00-07:00")
        val eMiss2Defer = ms("2026-11-01T01:12:30-07:00")
        val eMiss2Ok = ms("2026-11-01T02:00:30-07:00")

        e.scan("a", "Notes", listOf(entry("a.md", e0, "v1")), e0 + 10_000, { ObsidianRead.Stable("v1", "idA") })
        e.scan("a", "Notes", listOf(entry("b.md", e1, "v1")), e1, { ObsidianRead.Stable("v1", "idA") })
        e.scan("a", "Notes", listOf(entry("b.md", e1, "v1"), entry("a.md", eOld, "v2")), eOld,
            { ObsidianRead.Stable("v2", "idA2") })
        e.closeDueWindows(eClose)
        val oldPendingKey = "20261101/011000_300/a.md"
        assertNotNull(s.get("a", "pending", oldPendingKey), "pending W_old/a.md must still exist before deleting b.md")

        e.scan("a", "Notes", listOf(entry("a.md", eOld, "v2")), eMiss1, { error("no read") })
        e.scan("a", "Notes", listOf(entry("a.md", eOld, "v2")), eMiss2Defer, { error("no read") })
        assertNotNull(s.get("a", "pending", oldPendingKey), "deletion must defer while nowWindow <= sw")
        assertNotNull(s.get("a", "pending", "20261101/010500_300/b.md"))

        e.scan("a", "Notes", listOf(entry("a.md", eOld, "v2")), eMiss2Ok, { error("no read") })
        assertNull(s.get("a", "pending", oldPendingKey))
        assertNull(s.get("a", "pending", "20261101/010500_300/b.md"))
        assertNotNull(s.get("a", "pending", "20261101/020000_300/a.md"))
        e.closeDueWindows(eMiss2Ok + 600_000)
        val all = lines(s)
        assertTrue(all.none { it.change == "removed" })
        val restamped = all.last()
        assertEquals("changed", restamped.change)
        assertEquals("a.md", restamped.path)
        assertEquals("v2", restamped.text)
        assertEquals(obsidianStamp(eMiss2Ok, zone), restamped.changedAt)
    }

    @Test fun slotTransferredOlderSealedOccupantIsMarkedForReReport() {
        val s = MemoryLedger(); val e = ObsidianEngine(s, zone)
        val wOld = ms("2026-11-08T09:36:00-07:00")
        val w0 = ms("2026-11-08T09:41:00-07:00")
        val w1a = ms("2026-11-08T09:46:00-07:00")
        val w1b = ms("2026-11-08T09:46:30-07:00")
        val closeAt = ms("2026-11-08T09:47:00-07:00")
        val miss1 = ms("2026-11-08T09:48:00-07:00")
        val miss2 = ms("2026-11-08T09:50:10-07:00")
        val rescan = ms("2026-11-08T09:50:20-07:00")
        val a2 = entry("a.md", wOld, "v2")

        e.scan("a", "Notes", listOf(entry("a.md", w0, "v1")), w0 + 1000, { ObsidianRead.Stable("v1", "idA") })
        e.scan("a", "Notes", listOf(entry("b.md", w1a, "v1")), w1a, { ObsidianRead.Stable("v1", "idA") })
        e.scan("a", "Notes", listOf(entry("b.md", w1a, "v1"), a2), w1b, { ObsidianRead.Stable("v2", "idA2") })
        e.closeDueWindows(closeAt)
        val priorBatches = s.batches().map { it.name }.toSet()
        assertEquals(2, priorBatches.size)
        assertNotNull(s.get("a", "pending", "20261108/094500_300/b.md"))

        e.scan("a", "Notes", listOf(a2), miss1, { error("no read") })
        e.scan("a", "Notes", listOf(a2), miss2, { error("no read") })
        assertNull(s.get("a", "pending", "20261108/094500_300/b.md"))
        assertEquals(listOf("a.md"), e.entriesNeedingRead("a", listOf(a2)).map { it.path })

        e.scan("a", "Notes", listOf(a2), rescan, { ObsidianRead.Stable("v2", "idA2") })
        e.closeDueWindows(rescan + 600_000)
        val added = batchLines(s, s.batches().filter { it.name !in priorBatches }).single()
        assertEquals("changed", added.change)
        assertEquals("a.md", added.path)
        assertEquals("v2", added.text)
        assertEquals("20261108/095000_300", obsidianWindowId(added.changedAt))
        assertTrue(lines(s).none { it.change == "removed" })
    }

    @Test fun doubleSealedDisplacementSealDeleteAndSameWindowCollapse() {
        val w0 = ms("2026-11-08T09:41:00-07:00")
        val w1 = ms("2026-11-08T09:47:00-07:00")
        val w2 = ms("2026-11-08T09:52:00-07:00")

        fun setup(): Triple<MemoryLedger, ObsidianEngine, PreparedObsidianBatch> {
            val s = MemoryLedger(); val e = ObsidianEngine(s, zone)
            e.scan("a", "Notes", listOf(entry("a.md", w0, "A"), entry("c.md", w0, "C")), w0,
                { ObsidianRead.Stable(if (it.path == "a.md") "A" else "C", "id-${it.path}") })
            e.closeDueWindows(w1)
            val base = s.batches().single()
            e.scan("a", "Notes", listOf(entry("b.md", w1 + 10_000, "A"), entry("c.md", w0, "C")), w1 + 10_000,
                { ObsidianRead.Stable("A", "id-a.md") })
            e.scan("a", "Notes", listOf(entry("b.md", w1 + 10_000, "A"), entry("a.md", w1 + 20_000, "C")), w1 + 20_000,
                { ObsidianRead.Stable("C", "id-c.md") })
            e.scan("a", "Notes", listOf(entry("a.md", w1 + 20_000, "C")), w1 + 30_000, { error("no read") })
            e.scan("a", "Notes", listOf(entry("a.md", w1 + 20_000, "C")), w1 + 40_000, { error("no read") })
            assertEquals(listOf("20261108/094500_300/a.md"), s.keys("a", "pending"))
            return Triple(s, e, base)
        }

        // C seals at A first, then deleting A emits only removed a.md.
        run {
            val (s, e, _) = setup()
            e.closeDueWindows(w2)
            val sealed = s.batches().map { it.name }.toSet()
            e.scan("a", "Notes", emptyList(), w2 + 10_000, { error("no read") })
            e.scan("a", "Notes", emptyList(), w2 + 20_000, { error("no read") })
            e.closeDueWindows(w2 + 600_000)
            assertEquals(listOf("removed" to "a.md"),
                batchLines(s, s.batches().filter { it.name !in sealed }).map { it.change to it.path })
        }

        // C deleted before W1 packs emits both removed a.md and removed c.md.
        run {
            val (s, e, base) = setup()
            e.scan("a", "Notes", emptyList(), w1 + 50_000, { error("no read") })
            e.scan("a", "Notes", emptyList(), w1 + 60_000, { error("no read") })
            e.closeDueWindows(w1 + 600_000)
            val added = batchLines(s, s.batches().filter { it.name != base.name }).sortedBy { it.path }
            assertEquals(listOf("removed" to "a.md", "removed" to "c.md"), added.map { it.change to it.path })
        }

        // Same-window C -> A -> D emits removed a.md and renamed c.md -> d.md.
        run {
            val (s, e, base) = setup()
            e.scan("a", "Notes", listOf(entry("d.md", w1 + 50_000, "C")), w1 + 50_000,
                { ObsidianRead.Stable("C", "id-c.md") })
            e.closeDueWindows(w1 + 600_000)
            val added = batchLines(s, s.batches().filter { it.name != base.name }).sortedBy { it.path }
            assertEquals(2, added.size)
            assertEquals("removed", added[0].change); assertEquals("a.md", added[0].path)
            assertEquals("renamed", added[1].change); assertEquals("c.md", added[1].previousPath); assertEquals("d.md", added[1].path)
        }

        // Same-window away-and-back C -> A -> C emits removed a.md and changed c.md.
        run {
            val (s, e, base) = setup()
            e.scan("a", "Notes", listOf(entry("c.md", w1 + 50_000, "C")), w1 + 50_000,
                { ObsidianRead.Stable("C", "id-c.md") })
            e.closeDueWindows(w1 + 600_000)
            val added = batchLines(s, s.batches().filter { it.name != base.name }).sortedBy { it.path }
            assertEquals(2, added.size)
            assertEquals("removed", added[0].change); assertEquals("a.md", added[0].path)
            assertEquals("changed", added[1].change); assertEquals("c.md", added[1].path); assertNull(added[1].previousPath)
        }
    }

    @Test fun deleteRecreateAndRenameOverRemoved() {
        val w0 = ms("2026-11-08T09:41:00-07:00")
        val w1 = ms("2026-11-08T09:47:00-07:00")
        val w2 = ms("2026-11-08T09:52:00-07:00")
        val w3 = ms("2026-11-08T09:56:00-07:00")

        // Sealed W0 -> deleted W1 (both pending and closed W1) -> A2 in W2 -> deleted W3 emits zero removed in W3.
        for (closeW1 in listOf(false, true)) {
            val s = MemoryLedger(); val e = ObsidianEngine(s, zone)
            e.scan("a", "Notes", listOf(entry("a.md", w0, "v0")), w0, { ObsidianRead.Stable("v0") })
            e.closeDueWindows(w1)
            val base = s.batches().single()
            e.scan("a", "Notes", emptyList(), w1 + 10_000, { error("no read") })
            e.scan("a", "Notes", emptyList(), w1 + 20_000, { error("no read") })
            if (closeW1) e.closeDueWindows(w2)
            e.scan("a", "Notes", listOf(entry("a.md", w2 + 10_000, "v2")), w2 + 10_000, { ObsidianRead.Stable("v2") })
            e.scan("a", "Notes", emptyList(), w3, { error("no read") })
            e.scan("a", "Notes", emptyList(), w3 + 10_000, { error("no read") })
            e.closeDueWindows(w3 + 600_000)
            val added = batchLines(s, s.batches().filter { it.name != base.name })
            assertEquals(listOf("removed" to "20261108/094500_300"),
                added.map { it.change to obsidianWindowId(it.changedAt) }, "closeW1=$closeW1")
        }

        // Same-window recreate over pending removed W1 -> deleting in W1 or W2 emits removed a.md.
        for (deleteAt in listOf(w1 + 40_000, w2)) {
            val s = MemoryLedger(); val e = ObsidianEngine(s, zone)
            e.scan("a", "Notes", listOf(entry("a.md", w0, "v0")), w0, { ObsidianRead.Stable("v0") })
            e.closeDueWindows(w1)
            val base = s.batches().single()
            e.scan("a", "Notes", emptyList(), w1 + 10_000, { error("no read") })
            e.scan("a", "Notes", emptyList(), w1 + 20_000, { error("no read") })
            e.scan("a", "Notes", listOf(entry("a.md", w1 + 30_000, "v1")), w1 + 30_000, { ObsidianRead.Stable("v1") })
            e.scan("a", "Notes", emptyList(), deleteAt, { error("no read") })
            e.scan("a", "Notes", emptyList(), deleteAt + 10_000, { error("no read") })
            e.closeDueWindows(deleteAt + 600_000)
            val added = batchLines(s, s.batches().filter { it.name != base.name })
            assertEquals(listOf("removed" to "a.md"), added.map { it.change to it.path })
        }

        // Same-window unsealed C -> A onto pending removed A emits changed A and adopts slot.
        run {
            val s = MemoryLedger(); val e = ObsidianEngine(s, zone)
            e.scan("a", "Notes", listOf(entry("a.md", w0, "v0")), w0, { ObsidianRead.Stable("v0", "idA") })
            e.closeDueWindows(w1)
            val base = s.batches().single()
            e.scan("a", "Notes", listOf(entry("c.md", w1 + 10_000, "vc")), w1 + 10_000, { ObsidianRead.Stable("vc", "idC") })
            e.scan("a", "Notes", listOf(entry("c.md", w1 + 10_000, "vc")), w1 + 20_000, { error("no read") })
            e.scan("a", "Notes", listOf(entry("a.md", w1 + 30_000, "vc")), w1 + 30_000, { ObsidianRead.Stable("vc", "idC") })
            assertEquals(listOf("20261108/094500_300/a.md"), s.keys("a", "pending"))
            val collapsed = parseJson(requireNotNull(s.get("a", "pending", "20261108/094500_300/a.md"))) as Map<*, *>
            assertEquals("changed", decodeObsidianChange(collapsed["line"] as String).change)
            e.scan("a", "Notes", emptyList(), w2, { error("no read") })
            e.scan("a", "Notes", emptyList(), w2 + 10_000, { error("no read") })
            e.closeDueWindows(w2 + 600_000)
            assertEquals(listOf("removed" to "a.md"),
                batchLines(s, s.batches().filter { it.name != base.name }).map { it.change to it.path })
        }

        // Cross-window unsealed C (W0/c.md) -> A onto pending removed W1/a.md defers in W1 without mutations, succeeds in W2.
        run {
            val s = MemoryLedger(); val e = ObsidianEngine(s, zone)
            e.scan("a", "Notes", listOf(entry("a.md", w0, "v0")), w0, { ObsidianRead.Stable("v0", "idA") })
            e.closeDueWindows(w1)
            e.scan("a", "Notes", listOf(entry("a.md", w0, "v0"), entry("c.md", w0 + 60_000, "vc")), w1 + 10_000,
                { ObsidianRead.Stable("vc", "idC") })
            e.scan("a", "Notes", listOf(entry("c.md", w0 + 60_000, "vc")), w1 + 20_000, { error("no read") })
            e.scan("a", "Notes", listOf(entry("c.md", w0 + 60_000, "vc")), w1 + 30_000, { error("no read") })
            val rowC = s.get("a", "rows", "c.md")
            val pendA = s.get("a", "pending", "20261108/094500_300/a.md")
            val pendC = s.get("a", "pending", "20261108/094000_300/c.md")
            val known = s.keys("a", "known").sorted()
            val notesTotal = s.get("a", "meta", "notes_total")
            val initialTotal = s.get("a", "meta", "initial_total")
            val lastTaken = s.get("a", "meta", "last_taken")

            val deferred = e.scan("a", "Notes", listOf(entry("a.md", w1 + 40_000, "vc")), w1 + 40_000,
                { ObsidianRead.Stable("vc", "idC") })
            assertEquals(0, deferred.changed)
            assertEquals(rowC, s.get("a", "rows", "c.md"))
            assertEquals(pendA, s.get("a", "pending", "20261108/094500_300/a.md"))
            assertEquals(pendC, s.get("a", "pending", "20261108/094000_300/c.md"))
            assertEquals(known, s.keys("a", "known").sorted())
            assertEquals(notesTotal, s.get("a", "meta", "notes_total"))
            assertEquals(initialTotal, s.get("a", "meta", "initial_total"))
            assertEquals(lastTaken, s.get("a", "meta", "last_taken"))

            // With mtime in W1 and observed in W2, bumps to W2 and succeeds.
            val placed = e.scan("a", "Notes", listOf(entry("a.md", w1 + 45_000, "vc")), w2,
                { ObsidianRead.Stable("vc", "idC") })
            assertEquals(1, placed.changed)
            assertNull(s.get("a", "rows", "c.md"))
            assertEquals(pendA, s.get("a", "pending", "20261108/094500_300/a.md"))
            assertNotNull(s.get("a", "pending", "20261108/095000_300/a.md"))
        }

        // Sealed C (W0) -> A onto pending removed W1/a.md defers in W1, succeeds in W2.
        run {
            val s = MemoryLedger(); val e = ObsidianEngine(s, zone)
            e.scan("a", "Notes", listOf(entry("a.md", w0, "v0"), entry("c.md", w0, "vc")), w0,
                { ObsidianRead.Stable(if (it.path == "a.md") "v0" else "vc", "id-${it.path}") })
            e.closeDueWindows(w1)
            e.scan("a", "Notes", listOf(entry("c.md", w0, "vc")), w1 + 10_000, { error("no read") })
            e.scan("a", "Notes", listOf(entry("c.md", w0, "vc")), w1 + 20_000, { error("no read") })
            val rowC = s.get("a", "rows", "c.md")
            val pendA = s.get("a", "pending", "20261108/094500_300/a.md")
            val deferred = e.scan("a", "Notes", listOf(entry("a.md", w1 + 30_000, "vc")), w1 + 30_000,
                { ObsidianRead.Stable("vc", "id-c.md") })
            assertEquals(0, deferred.changed)
            assertEquals(rowC, s.get("a", "rows", "c.md"))
            assertEquals(pendA, s.get("a", "pending", "20261108/094500_300/a.md"))
            val placed = e.scan("a", "Notes", listOf(entry("a.md", w1 + 35_000, "vc")), w2,
                { ObsidianRead.Stable("vc", "id-c.md") })
            assertEquals(1, placed.changed)
            assertNotNull(s.get("a", "pending", "20261108/095000_300/a.md"))
        }
    }

    @Test fun deletionCollisionDefersAtomicallyClockRollbackDoesNotStallAndRemovedCoalesces() {
        val w0 = ms("2026-11-08T09:41:00-07:00")
        val w1 = ms("2026-11-08T09:47:00-07:00")
        val w2 = ms("2026-11-08T09:50:10-07:00")
        val w2Close = ms("2026-11-08T09:52:00-07:00")

        // Multi-target deferral including legacy null-vs-null collision on target 2 (c.md) while target 1 (a.md) is free.
        run {
            val s = MemoryLedger(); val e = ObsidianEngine(s, zone)
            val stampW1 = obsidianStamp(w1, zone)
            val blocker = toJson(linkedMapOf(
                "line" to ObsidianChange("changed", stampW1, obsidianHash("keep".toByteArray()), stampW1,
                    "c.md", null, "keep", "Notes").encode(),
                "first" to false, "initial" to false, "zone" to zone.id,
            ))
            val pendingB = toJson(linkedMapOf(
                "line" to ObsidianChange("changed", stampW1, obsidianHash("b".toByteArray()), stampW1,
                    "b.md", null, "b", "Notes").encode(),
                "first" to false, "initial" to true, "zone" to zone.id,
            ))
            s.put("a", "meta", "baseline", "1")
            s.put("a", "meta", "initial_total", "3")
            s.put("a", "rows", "b.md", toJson(linkedMapOf(
                "mtime" to w1, "size" to 1, "id" to "idB", "hash" to obsidianHash("b".toByteArray()),
                "reported" to w1, "missing" to w1 + 10_000, "removed" to false, "sent" to "20261108/094000_300",
                "sp" to "a.md", "dsp" to listOf("c.md"),
            )))
            s.put("a", "pending", "20261108/094500_300/c.md", blocker)
            s.put("a", "pending", "20261108/094500_300/b.md", pendingB)
            val rowsBefore = bucketMap(s, "a", "rows")
            val pendingBefore = bucketMap(s, "a", "pending")

            val res = e.scan("a", "Notes", emptyList(), w1 + 20_000, { error("no read") })
            assertEquals(0, res.changed)
            assertEquals(rowsBefore, bucketMap(s, "a", "rows"))
            assertEquals(pendingBefore, bucketMap(s, "a", "pending"))
            assertEquals("3", s.get("a", "meta", "initial_total"))

            val res2 = e.scan("a", "Notes", emptyList(), w2, { error("no read") })
            assertEquals(1, res2.changed)
            assertNull(s.get("a", "pending", "20261108/094500_300/b.md"))
            assertEquals(blocker, s.get("a", "pending", "20261108/094500_300/c.md"))
            assertNotNull(s.get("a", "pending", "20261108/094500_300/a.md"))
            assertNotNull(s.get("a", "pending", "20261108/095000_300/c.md"))
            assertEquals("2", s.get("a", "meta", "initial_total"))
        }

        // Clock rollback (now < targetFloor) does not stall and does not downgrade sent.
        run {
            val s = MemoryLedger(); val e = ObsidianEngine(s, zone)
            e.scan("a", "Notes", listOf(entry("a.md", w1, "v1")), w1, { ObsidianRead.Stable("v1") })
            e.closeDueWindows(w2Close)
            assertEquals("20261108/094500_300", s.get("a", "sent", "a.md"))
            e.scan("a", "Notes", emptyList(), w0, { error("no read") })
            val res = e.scan("a", "Notes", emptyList(), w0 + 10_000, { error("no read") })
            assertEquals(1, res.changed)
            assertNotNull(s.get("a", "pending", "20261108/094000_300/a.md"))
            e.closeDueWindows(w2Close + 600_000)
            assertEquals("20261108/094500_300", s.get("a", "sent", "a.md"))
            assertTrue(lines(s).any { it.change == "removed" && it.path == "a.md" })
        }

        // Colliding with non-dropped removed coalesces, keeping max(replacesSentWindow).
        run {
            val s = MemoryLedger(); val e = ObsidianEngine(s, zone)
            e.scan("a", "Notes", listOf(entry("a.md", w0, "v0")), w0, { ObsidianRead.Stable("v0") })
            e.closeDueWindows(w1)
            e.scan("a", "Notes", emptyList(), w1 + 10_000, { error("no read") })
            val stamp = obsidianStamp(w1 + 5_000, zone)
            s.put("a", "pending", "20261108/094500_300/a.md", toJson(linkedMapOf(
                "line" to ObsidianChange("removed", stamp, null, stamp, "a.md", null, null, "Notes").encode(),
                "first" to false, "initial" to false, "zone" to zone.id, "sw" to "20261108/095500_300",
            )))
            val res = e.scan("a", "Notes", emptyList(), w1 + 20_000, { error("no read") })
            assertEquals(1, res.changed)
            val parsed = parseJson(requireNotNull(s.get("a", "pending", "20261108/094500_300/a.md"))) as Map<*, *>
            assertEquals("20261108/095500_300", parsed["sw"])
        }

        // Steady-state new A2 with mtime in W0 cannot overwrite live B's pending W0/a.md.
        run {
            val s = MemoryLedger(); val e = ObsidianEngine(s, zone)
            e.scan("a", "Notes", listOf(entry("a.md", w0, "v1")), w0, { ObsidianRead.Stable("v1", "idA") })
            val origW0 = s.get("a", "pending", "20261108/094000_300/a.md")
            e.scan("a", "Notes", listOf(entry("b.md", w1, "v1")), w1, { ObsidianRead.Stable("v1", "idA") })
            val def = e.scan("a", "Notes", listOf(entry("b.md", w1, "v1"), entry("a.md", w0 + 10_000, "v2")),
                w1 + 5_000, { ObsidianRead.Stable("v2", "idA2", observedMs = w0 + 20_000) })
            assertEquals(0, def.changed)
            assertEquals(origW0, s.get("a", "pending", "20261108/094000_300/a.md"))
            assertNull(s.get("a", "rows", "a.md"))
            val ok = e.scan("a", "Notes", listOf(entry("b.md", w1, "v1"), entry("a.md", w0 + 10_000, "v2")),
                w1 + 10_000, { ObsidianRead.Stable("v2", "idA2") })
            assertEquals(1, ok.changed)
            assertEquals(origW0, s.get("a", "pending", "20261108/094000_300/a.md"))
            assertNotNull(s.get("a", "pending", "20261108/094500_300/a.md"))
        }
    }

    @Test fun firstSetupAgainWithPendingRemovedOrChangedKeepsInitialTotalExact() {
        val w0 = ms("2026-11-08T09:41:00-07:00")
        val w1 = ms("2026-11-08T09:47:00-07:00")
        val w2 = ms("2026-11-08T09:52:00-07:00")

        // Pending removed a.md in W1 at firstSetupAgain.
        run {
            val s = MemoryLedger(); val e = ObsidianEngine(s, zone)
            e.scan("a", "Notes", listOf(entry("a.md", w0, "v0")), w0, { ObsidianRead.Stable("v0") })
            e.closeDueWindows(w1)
            val held = s.batches().single()
            e.scan("a", "Notes", emptyList(), w1 + 10_000, { error("no read") })
            e.scan("a", "Notes", emptyList(), w1 + 20_000, { error("no read") })
            e.firstSetupAgain("@settings")
            e.scan("a", "Notes", listOf(entry("a.md", w1 + 30_000, "v1"), entry("b.md", w1 + 30_000, "b1")),
                w1 + 30_000, { ObsidianRead.Stable(if (it.path == "a.md") "v1" else "b1") })
            assertEquals("1", s.get("a", "meta", "initial_total"))
            val replaced = parseJson(requireNotNull(s.get("a", "pending", "20261108/094500_300/a.md"))) as Map<*, *>
            assertEquals(false, replaced["first"])
            assertEquals(false, replaced["initial"])
            // Deleting a.md before W1 packs still emits removed a.md because it adopted the displaced slot.
            e.scan("a", "Notes", listOf(entry("b.md", w1 + 30_000, "b1")), w1 + 40_000, { error("no read") })
            e.scan("a", "Notes", listOf(entry("b.md", w1 + 30_000, "b1")), w1 + 50_000, { error("no read") })
            assertEquals("1", s.get("a", "meta", "initial_total"))
            e.closeDueWindows(w2 + 600_000)
            val again = s.batches().filter { it.name != held.name }
            assertEquals(1, again.sumOf { it.initialNotes })
            assertEquals(listOf("removed" to "a.md", "changed" to "b.md"),
                batchLines(s, again).sortedBy { it.path }.map { it.change to it.path })
        }

        // Pending changed a.md (initial = true from prior baseline) in W1 at firstSetupAgain.
        run {
            val s = MemoryLedger(); val e = ObsidianEngine(s, zone)
            e.scan("a", "Notes", listOf(entry("a.md", w1 + 10_000, "v1")), w1 + 10_000, { ObsidianRead.Stable("v1") })
            e.firstSetupAgain("@settings")
            e.scan("a", "Notes", listOf(entry("a.md", w1 + 10_000, "v1")), w1 + 20_000, { ObsidianRead.Stable("v1") })
            assertEquals("1", s.get("a", "meta", "initial_total"))
            e.closeDueWindows(w1 + 600_000)
            assertEquals(1, s.batches().sumOf { it.initialNotes })
        }
    }

    @Test fun singleMissAndUncertainNewcomerPreserveCrossWindowPending() {
        val w0 = ms("2026-11-08T09:41:00-07:00")
        val w1 = ms("2026-11-08T09:46:00-07:00")
        val s = MemoryLedger(); val e = ObsidianEngine(s, zone)
        e.scan("a", "Notes", listOf(entry("a.md", w0, "v1")), w0, { ObsidianRead.Stable("v1") })
        val key = "20261108/094000_300/a.md"
        e.scan("a", "Notes", emptyList(), w1, { error("no read") })
        assertNotNull(s.get("a", "pending", key))
        e.scan("a", "Notes", listOf(entry("x.md", w1 + 10_000, "x")), w1 + 10_000, { ObsidianRead.Unavailable })
        assertNotNull(s.get("a", "pending", key))
        e.scan("a", "Notes", listOf(ObsidianEntry("y.md", w1 + 20_000, OBSIDIAN_MAX_TEXT_BYTES.toLong() + 1, "y")),
            w1 + 20_000, { error("oversized must not be read") })
        assertEquals(listOf(key), s.keys("a", "pending"))
    }

    @Test fun crossWindowDeleteLeavesSiblingNotesIntactAndByteValid() {
        val w0 = ms("2026-11-08T09:41:00-07:00")
        val w1 = ms("2026-11-08T09:46:00-07:00")
        val s = MemoryLedger(); val e = ObsidianEngine(s, zone)
        e.scan("a", "Notes", listOf(entry("a.md", w0, "drop"), entry("keep.md", w0, "stay")), w0,
            { ObsidianRead.Stable(if (it.path == "a.md") "drop" else "stay") })
        e.scan("a", "Notes", listOf(entry("keep.md", w0, "stay")), w1, { error("no read") })
        e.scan("a", "Notes", listOf(entry("keep.md", w0, "stay")), w1 + 10_000, { error("no read") })
        e.closeDueWindows(w1 + 600_000)
        val batch = s.batches().single()
        val raw = requireNotNull(s.batchBytes(batch.root, batch.name)).toString(Charsets.UTF_8)
        assertTrue(raw.endsWith("\n"))
        val line = raw.removeSuffix("\n")
        assertEquals(decodeObsidianChange(line).encode(), line)
        assertEquals("keep.md", decodeObsidianChange(line).path)
        assertEquals("stay", decodeObsidianChange(line).text)
    }

    @Test fun alreadyPackedBatchesStayByteIdenticalOnDelete() {
        val w0 = ms("2026-11-08T09:41:00-07:00")
        val w1 = ms("2026-11-08T09:47:00-07:00")
        val w2 = ms("2026-11-08T09:52:00-07:00")
        val w3 = ms("2026-11-08T09:56:00-07:00")
        val s = MemoryLedger(); val e = ObsidianEngine(s, zone)
        e.scan("a", "Notes", listOf(entry("a.md", w0, "v0")), w0, { ObsidianRead.Stable("v0", "id1") })
        e.closeDueWindows(w1)
        val b0 = s.batches().single()
        s.markSpooled(b0.root, b0.name)
        val b0Bytes = requireNotNull(s.batchBytes(b0.root, b0.name)).copyOf()

        e.scan("a", "Notes", listOf(entry("b.md", w1 + 10_000, "v0")), w1 + 10_000, { ObsidianRead.Stable("v0", "id1") })
        e.closeDueWindows(w2)
        val b1 = s.batches().first { it.name != b0.name }
        val b1Bytes = requireNotNull(s.batchBytes(b1.root, b1.name)).copyOf()

        e.scan("a", "Notes", listOf(entry("b.md", w2 + 10_000, "v2")), w2 + 10_000, { ObsidianRead.Stable("v2", "id1") })
        e.scan("a", "Notes", emptyList(), w3, { error("no read") })
        e.scan("a", "Notes", emptyList(), w3 + 10_000, { error("no read") })
        e.closeDueWindows(w3 + 600_000)

        assertContentEquals(b0Bytes, s.batchBytes(b0.root, b0.name))
        assertContentEquals(b1Bytes, s.batchBytes(b1.root, b1.name))
        val added = batchLines(s, s.batches().filter { it.name != b0.name && it.name != b1.name }).single()
        assertEquals("removed", added.change)
        assertEquals("b.md", added.path)
    }

    @Test fun failedScanAndFailedCloseDueWindowsRollBackAtomically() {
        val w0 = ms("2026-11-08T09:41:00-07:00")
        val w1 = ms("2026-11-08T09:47:00-07:00")
        val s = MemoryLedger(); val e = ObsidianEngine(s, zone)
        e.scan("a", "Notes", listOf(entry("a.md", w0, "v0")), w0, { ObsidianRead.Stable("v0") })

        fun snapshot() = listOf(s.batches(), bucketMap(s, "a", "pending"), bucketMap(s, "a", "sent"), bucketMap(s, "a", "rows"))

        for (bucket in listOf("sent", "rows")) {
            val before = snapshot()
            s.refuseNextBucket = bucket
            assertFails { e.closeDueWindows(w1) }
            assertEquals(before, snapshot(), "closeDueWindows rollback for $bucket")
        }
        e.closeDueWindows(w1)
        assertEquals(1, s.batches().size)

        e.scan("a", "Notes", listOf(entry("a.md", w1 + 10_000, "v1")), w1 + 10_000, { ObsidianRead.Stable("v1") })
        e.scan("a", "Notes", emptyList(), w1 + 20_000, { error("no read") })
        val beforeDelete = snapshot()
        s.refuseNextBucket = "rows"
        assertFails { e.scan("a", "Notes", emptyList(), w1 + 30_000, { error("no read") }) }
        assertEquals(beforeDelete, snapshot())
    }

    @Test fun legacyJsonDecodesCleanlyAndFailsClosedOnSplitRename() {
        val w2 = ms("2026-11-08T09:52:00-07:00")
        val w3 = ms("2026-11-08T09:56:00-07:00")
        // Exact pre-change literal JSON (no inc/sp/dsp/pk/sw keys).
        val rowW0 = """{"mtime":1794156152000,"size":5,"id":"id1","hash":"a7937b64b8caa58f03721bb6bacf5c78cb235febe0e70b1b84cd99541461a08e","reported":1794156152000,"missing":null,"removed":false,"sent":null}"""
        val pendW0 = """{"line":"{\"change\":\"changed\",\"changed_at\":\"2026-11-08T09:42:32-07:00\",\"content_hash\":\"a7937b64b8caa58f03721bb6bacf5c78cb235febe0e70b1b84cd99541461a08e\",\"observed_at\":\"2026-11-08T09:42:33-07:00\",\"path\":\"a.md\",\"previous_path\":null,\"text\":\"first\",\"v\":1,\"vault\":\"Notes\"}","first":true,"initial":true,"zone":"America/Denver"}"""
        val lineW1 = ObsidianChange("changed", "2026-11-08T09:47:00-07:00",
            "16367aacb67a4a017c8da8ab95682ccb390863780f7114dda0a0e0c55644c7c4", "2026-11-08T09:47:00-07:00",
            "a.md", null, "second", "Notes").encode()
        val pendW1 = toJson(linkedMapOf("line" to lineW1, "first" to false, "initial" to false, "zone" to "America/Denver"))

        // Legacy never-sealed cross-window drops cleanly.
        run {
            val s = MemoryLedger(); val e = ObsidianEngine(s, zone)
            s.put("a", "meta", "baseline", "1")
            s.put("a", "meta", "initial_total", "1")
            s.put("a", "rows", "a.md", rowW0)
            s.put("a", "pending", "20261108/094000_300/a.md", pendW0)
            s.put("a", "pending", "20261108/094500_300/a.md", pendW1)
            e.scan("a", "Notes", emptyList(), w2, { error("no read") })
            e.scan("a", "Notes", emptyList(), w2 + 10_000, { error("no read") })
            e.closeDueWindows(w2 + 600_000)
            assertTrue(s.batches().isEmpty())
            assertEquals("0", s.get("a", "meta", "initial_total"))
            assertNull(s.get("a", "rows", "a.md"))
        }

        // Legacy split-rename with W1 sealed fails closed to removed a.md (both with sent=W1 and sent=null on row).
        for (rowSent in listOf("\"20261108/094500_300\"", "null")) {
            val s = MemoryLedger(); val e = ObsidianEngine(s, zone)
            val renameW2 = ObsidianChange("renamed", "2026-11-08T09:52:00-07:00",
                "a7937b64b8caa58f03721bb6bacf5c78cb235febe0e70b1b84cd99541461a08e", "2026-11-08T09:52:00-07:00",
                "b.md", "a.md", "first", "Notes").encode()
            s.put("a", "meta", "baseline", "1")
            s.put("a", "sent", "a.md", "20261108/094500_300")
            s.put("a", "rows", "b.md",
                """{"mtime":1794156720000,"size":5,"id":"id1","hash":"a7937b64b8caa58f03721bb6bacf5c78cb235febe0e70b1b84cd99541461a08e","reported":1794156720000,"missing":null,"removed":false,"sent":$rowSent}""")
            s.put("a", "pending", "20261108/095000_300/b.md",
                toJson(linkedMapOf("line" to renameW2, "first" to false, "initial" to false, "zone" to "America/Denver")))
            e.scan("a", "Notes", emptyList(), w3, { error("no read") })
            e.scan("a", "Notes", emptyList(), w3 + 10_000, { error("no read") })
            e.closeDueWindows(w3 + 600_000)
            assertEquals(listOf("removed" to "a.md"), lines(s).map { it.change to it.path }, "rowSent=$rowSent")
        }

        // Editing and renaming a legacy row (inc == null) keeps "pk" absent from the raw JSON row.
        run {
            val s = MemoryLedger(); val e = ObsidianEngine(s, zone)
            val w0Edit = ms("2026-11-08T09:42:40-07:00")
            val w1Edit = ms("2026-11-08T09:47:00-07:00")
            s.put("a", "meta", "baseline", "1")
            s.put("a", "rows", "a.md", rowW0)
            s.put("a", "pending", "20261108/094000_300/a.md", pendW0)
            e.scan("a", "Notes", listOf(entry("a.md", w0Edit, "edited")), w0Edit, { ObsidianRead.Stable("edited", "id1") })
            val rawEdited = requireNotNull(s.get("a", "rows", "a.md"))
            val editedRow = parseJson(rawEdited) as Map<*, *>
            assertNull(editedRow["inc"])
            assertNull(editedRow["pk"])
            assertFalse(rawEdited.contains("\"pk\""))
            e.scan("a", "Notes", listOf(entry("b.md", w1Edit, "edited")), w1Edit, { ObsidianRead.Stable("edited", "id1") })
            val rawRenamed = requireNotNull(s.get("a", "rows", "b.md"))
            val renamedRow = parseJson(rawRenamed) as Map<*, *>
            assertNull(renamedRow["inc"])
            assertNull(renamedRow["pk"])
            assertFalse(rawRenamed.contains("\"pk\""))
        }
    }

    @Test fun slotTransferOntoUnsealedCrossWindowOccupantPreservesDisplacedLifecycle() {
        val w0 = ms("2026-11-08T09:41:00-07:00")
        val w1 = ms("2026-11-08T09:47:00-07:00")
        val w2 = ms("2026-11-08T09:50:30-07:00")
        val closeW1Only = ms("2026-11-08T09:52:00-07:00")
        val closeW2Only = ms("2026-11-08T09:57:00-07:00")
        val w3 = ms("2026-11-08T09:58:00-07:00")

        fun setup(): Triple<MemoryLedger, ObsidianEngine, PreparedObsidianBatch> {
            val s = MemoryLedger(); val e = ObsidianEngine(s, zone)
            e.scan("a", "Notes", listOf(entry("a.md", w0, "A")), w0, { ObsidianRead.Stable("A", "idA") })
            e.closeDueWindows(w1)
            val base = s.batches().single()
            e.scan("a", "Notes", listOf(entry("b.md", w1 + 10_000, "A"), entry("c.md", w1 + 10_000, "C")), w1 + 10_000,
                { ObsidianRead.Stable(if (it.path == "b.md") "A" else "C", if (it.path == "b.md") "idA" else "idC") })
            e.scan("a", "Notes", listOf(entry("b.md", w1 + 10_000, "A"), entry("a.md", w2, "C")), w2,
                { ObsidianRead.Stable("C", "idC") })
            e.scan("a", "Notes", listOf(entry("a.md", w2, "C")), w2 + 10_000, { error("no read") })
            e.scan("a", "Notes", listOf(entry("a.md", w2, "C")), w2 + 20_000, { error("no read") })
            assertEquals(listOf("20261108/094500_300/c.md", "20261108/095000_300/a.md"), s.keys("a", "pending").sorted())
            val rowA = parseJson(requireNotNull(s.get("a", "rows", "a.md"))) as Map<*, *>
            assertNull(rowA["sent"])
            assertNull(rowA["sp"])
            assertEquals(listOf("a.md"), rowA["dsp"])
            return Triple(s, e, base)
        }

        // Deleting a.md before W1 closes emits only removed a.md (no removed c.md).
        run {
            val (s, e, base) = setup()
            e.scan("a", "Notes", emptyList(), w2 + 30_000, { error("no read") })
            e.scan("a", "Notes", emptyList(), w2 + 40_000, { error("no read") })
            e.closeDueWindows(w2 + 600_000)
            val added = batchLines(s, s.batches().filter { it.name != base.name })
            assertEquals(listOf("removed" to "a.md"), added.map { it.change to it.path })
        }

        // W1 closes changed c.md while W2 stays open; deleting a.md then emits both removed a.md and removed c.md.
        run {
            val (s, e, _) = setup()
            e.closeDueWindows(closeW1Only)
            assertEquals(listOf("20261108/095000_300/a.md"), s.keys("a", "pending"))
            val sealedBeforeDelete = s.batches().map { it.name }.toSet()
            assertEquals(2, sealedBeforeDelete.size)
            e.scan("a", "Notes", emptyList(), closeW1Only + 10_000, { error("no read") })
            e.scan("a", "Notes", emptyList(), closeW1Only + 20_000, { error("no read") })
            e.closeDueWindows(closeW1Only + 600_000)
            val added = batchLines(s, s.batches().filter { it.name !in sealedBeforeDelete }).sortedBy { it.path }
            assertEquals(listOf("removed" to "a.md", "removed" to "c.md"), added.map { it.change to it.path })
        }

        // W1 closes then W2 closes renamed c -> a, clearing displacedSealedPaths.
        run {
            val (s, e, _) = setup()
            e.closeDueWindows(closeW1Only)
            e.closeDueWindows(closeW2Only)
            assertTrue(s.keys("a", "pending").isEmpty())
            val rowAfterW2 = parseJson(requireNotNull(s.get("a", "rows", "a.md"))) as Map<*, *>
            assertEquals("20261108/095000_300", rowAfterW2["sent"])
            assertEquals("a.md", rowAfterW2["sp"])
            assertNull(rowAfterW2["dsp"])
            val sealedAfterW2 = s.batches().map { it.name }.toSet()
            e.scan("a", "Notes", emptyList(), w3, { error("no read") })
            e.scan("a", "Notes", emptyList(), w3 + 10_000, { error("no read") })
            e.closeDueWindows(w3 + 600_000)
            val added = batchLines(s, s.batches().filter { it.name !in sealedAfterW2 })
            assertEquals(listOf("removed" to "a.md"), added.map { it.change to it.path })
        }
    }

    @Test fun slotTransferBackdatedUnsealedOccupantAndDstFallBackCloseOrder() {
        val wOld = ms("2026-11-08T09:36:00-07:00")
        val w0 = ms("2026-11-08T09:41:00-07:00")
        val w1 = ms("2026-11-08T09:47:00-07:00")
        val w2 = ms("2026-11-08T09:50:30-07:00")
        val closeOldOnly = ms("2026-11-08T09:51:00-07:00")

        // Backdated c.md in W_old < W0 closes while W2 stays open; deleting a.md emits both removed a.md and removed c.md.
        run {
            val s = MemoryLedger(); val e = ObsidianEngine(s, zone)
            e.scan("a", "Notes", listOf(entry("a.md", w0, "A")), w0, { ObsidianRead.Stable("A", "idA") })
            e.closeDueWindows(w1)
            e.scan("a", "Notes", listOf(entry("b.md", w1 + 10_000, "A"), entry("c.md", wOld, "C")), w1 + 10_000,
                { ObsidianRead.Stable(if (it.path == "b.md") "A" else "C", if (it.path == "b.md") "idA" else "idC") })
            e.scan("a", "Notes", listOf(entry("b.md", w1 + 10_000, "A"), entry("a.md", w2, "C")), w2,
                { ObsidianRead.Stable("C", "idC") })
            e.scan("a", "Notes", listOf(entry("a.md", w2, "C")), w2 + 10_000, { error("no read") })
            e.scan("a", "Notes", listOf(entry("a.md", w2, "C")), w2 + 20_000, { error("no read") })
            e.closeDueWindows(closeOldOnly)
            assertEquals(listOf("20261108/095000_300/a.md"), s.keys("a", "pending"))
            val sealedBeforeDelete = s.batches().map { it.name }.toSet()
            assertEquals(2, sealedBeforeDelete.size)
            e.scan("a", "Notes", emptyList(), closeOldOnly + 10_000, { error("no read") })
            e.scan("a", "Notes", emptyList(), closeOldOnly + 20_000, { error("no read") })
            e.closeDueWindows(closeOldOnly + 600_000)
            val added = batchLines(s, s.batches().filter { it.name !in sealedBeforeDelete }).sortedBy { it.path }
            assertEquals(listOf("removed" to "a.md", "removed" to "c.md"), added.map { it.change to it.path })
        }

        // DST fall-back windows close in startEpochMs order so a rename into an earlier wall-clock key stays sealed at d.md.
        run {
            val s = MemoryLedger(); val e = ObsidianEngine(s, zone)
            val e0 = ms("2026-11-01T01:50:30-06:00")
            val e1 = ms("2026-11-01T01:10:30-07:00")
            val eClose = ms("2026-11-01T01:20:00-07:00")
            val eDel = ms("2026-11-01T02:00:30-07:00")
            e.scan("a", "Notes", listOf(entry("c.md", e0, "C")), e0, { ObsidianRead.Stable("C", "idC") })
            e.scan("a", "Notes", listOf(entry("d.md", e1, "C")), e1, { ObsidianRead.Stable("C", "idC") })
            e.closeDueWindows(eClose)
            val rowD = parseJson(requireNotNull(s.get("a", "rows", "d.md"))) as Map<*, *>
            assertEquals("20261101/015000_300", rowD["sent"])
            assertEquals("d.md", rowD["sp"])
            assertNull(rowD["dsp"])
            val sealed = s.batches().map { it.name }.toSet()
            e.scan("a", "Notes", emptyList(), eDel, { error("no read") })
            e.scan("a", "Notes", emptyList(), eDel + 10_000, { error("no read") })
            e.closeDueWindows(eDel + 600_000)
            val added = batchLines(s, s.batches().filter { it.name !in sealed })
            assertEquals(listOf("removed" to "d.md"), added.map { it.change to it.path })
        }
    }

    @Test fun slotTransferredUnsealedRenameAndNormalSealedBounceBack() {
        val w0 = ms("2026-11-08T09:41:00-07:00")
        val w1 = ms("2026-11-08T09:47:00-07:00")
        val w2 = ms("2026-11-08T09:50:30-07:00")

        fun setupTransferred(): Triple<MemoryLedger, ObsidianEngine, PreparedObsidianBatch> {
            val s = MemoryLedger(); val e = ObsidianEngine(s, zone)
            e.scan("a", "Notes", listOf(entry("a.md", w0, "A")), w0, { ObsidianRead.Stable("A", "idA") })
            e.closeDueWindows(w1)
            val base = s.batches().single()
            e.scan("a", "Notes", listOf(entry("b.md", w1 + 10_000, "A"), entry("c.md", w1 + 10_000, "C")), w1 + 10_000,
                { ObsidianRead.Stable(if (it.path == "b.md") "A" else "C", if (it.path == "b.md") "idA" else "idC") })
            e.scan("a", "Notes", listOf(entry("b.md", w1 + 10_000, "A"), entry("a.md", w2, "C")), w2,
                { ObsidianRead.Stable("C", "idC") })
            e.scan("a", "Notes", listOf(entry("a.md", w2, "C")), w2 + 10_000, { error("no read") })
            e.scan("a", "Notes", listOf(entry("a.md", w2, "C")), w2 + 20_000, { error("no read") })
            return Triple(s, e, base)
        }

        // Before W1 closes, a -> d and a -> c emit removed a.md; deleting the target emits no spurious removed c.md.
        for ((target, expectedChange, expectedPrev) in listOf(
            Triple("d.md", "renamed", "c.md"),
            Triple("c.md", "changed", null),
        )) {
            val (s, e, base) = setupTransferred()
            e.scan("a", "Notes", listOf(entry(target, w2 + 30_000, "C")), w2 + 30_000, { ObsidianRead.Stable("C", "idC") })
            val removedA = decodeObsidianChange(
                (parseJson(requireNotNull(s.get("a", "pending", "20261108/095000_300/a.md"))) as Map<*, *>)["line"] as String,
            )
            assertEquals("removed", removedA.change, target)
            val moved = decodeObsidianChange(
                (parseJson(requireNotNull(s.get("a", "pending", "20261108/095000_300/$target"))) as Map<*, *>)["line"] as String,
            )
            assertEquals(expectedChange, moved.change, target)
            assertEquals(expectedPrev, moved.previousPath, target)
            e.scan("a", "Notes", emptyList(), w2 + 40_000, { error("no read") })
            e.scan("a", "Notes", emptyList(), w2 + 50_000, { error("no read") })
            e.closeDueWindows(w2 + 600_000)
            val added = batchLines(s, s.batches().filter { it.name != base.name })
            assertEquals(listOf("removed" to "a.md"), added.map { it.change to it.path }, target)
        }

        // Normal sealed a -> b (W1) -> b -> a (W2) -> a -> d (W2) emits no spurious removed a.md; deleting d emits removed a.md.
        run {
            val s = MemoryLedger(); val e = ObsidianEngine(s, zone)
            e.scan("a", "Notes", listOf(entry("a.md", w0, "A")), w0, { ObsidianRead.Stable("A", "idA") })
            e.closeDueWindows(w1)
            val base = s.batches().single()
            e.scan("a", "Notes", listOf(entry("b.md", w1 + 10_000, "A")), w1 + 10_000, { ObsidianRead.Stable("A", "idA") })
            e.scan("a", "Notes", listOf(entry("a.md", w2, "A")), w2, { ObsidianRead.Stable("A", "idA") })
            e.scan("a", "Notes", listOf(entry("d.md", w2 + 10_000, "A")), w2 + 10_000, { ObsidianRead.Stable("A", "idA") })
            assertNull(s.get("a", "pending", "20261108/095000_300/a.md"))
            assertEquals(listOf("20261108/094500_300/b.md", "20261108/095000_300/d.md"), s.keys("a", "pending").sorted())
            val collapsed = decodeObsidianChange(
                (parseJson(requireNotNull(s.get("a", "pending", "20261108/095000_300/d.md"))) as Map<*, *>)["line"] as String,
            )
            assertEquals("renamed", collapsed.change)
            assertEquals("b.md", collapsed.previousPath)
            assertEquals("d.md", collapsed.path)
            e.scan("a", "Notes", emptyList(), w2 + 20_000, { error("no read") })
            e.scan("a", "Notes", emptyList(), w2 + 30_000, { error("no read") })
            e.closeDueWindows(w2 + 600_000)
            val added = batchLines(s, s.batches().filter { it.name != base.name })
            assertEquals(listOf("removed" to "a.md"), added.map { it.change to it.path })
        }
    }

    @Test fun sameIncarnationRenamedCollisionPreservesInitialAndTotal() {
        val e0 = ms("2026-11-01T01:10:30-06:00")
        val e1 = ms("2026-11-01T01:20:30-06:00")
        val eCollide = ms("2026-11-01T01:11:00-07:00")
        val eNext = ms("2026-11-01T01:16:00-07:00")
        val keep = entry("keep.md", e0, "stay")

        for (deleteAfterBump in listOf(false, true)) {
            val s = MemoryLedger(); val e = ObsidianEngine(s, zone)
            e.scan("a", "Notes", listOf(entry("a.md", e0, "v1"), keep), e0 + 1000,
                { ObsidianRead.Stable(if (it.path == "a.md") "v1" else "stay", if (it.path == "a.md") "idA" else "idK") })
            assertEquals("2", s.get("a", "meta", "initial_total"), "delete=$deleteAfterBump")
            val origA = requireNotNull(s.get("a", "pending", "20261101/011000_300/a.md"))
            e.scan("a", "Notes", listOf(entry("b.md", e1, "v1"), keep), e1, { ObsidianRead.Stable("v1", "idA") })

            val deferred = e.scan("a", "Notes", listOf(entry("a.md", eCollide, "v1"), keep), eCollide,
                { ObsidianRead.Stable("v1", "idA") })
            assertEquals(0, deferred.changed, "delete=$deleteAfterBump")
            assertEquals(origA, s.get("a", "pending", "20261101/011000_300/a.md"), "delete=$deleteAfterBump")
            assertNull(s.get("a", "rows", "a.md"), "delete=$deleteAfterBump")
            assertNotNull(s.get("a", "rows", "b.md"), "delete=$deleteAfterBump")
            assertEquals("2", s.get("a", "meta", "initial_total"), "delete=$deleteAfterBump")

            val bumped = e.scan("a", "Notes", listOf(entry("a.md", eCollide + 1000, "v1"), keep), eNext,
                { ObsidianRead.Stable("v1", "idA") })
            assertEquals(1, bumped.changed, "delete=$deleteAfterBump")
            assertEquals(origA, s.get("a", "pending", "20261101/011000_300/a.md"), "delete=$deleteAfterBump")
            assertNotNull(s.get("a", "pending", "20261101/011500_300/a.md"), "delete=$deleteAfterBump")

            if (deleteAfterBump) {
                e.scan("a", "Notes", listOf(keep), eNext + 10_000, { error("no read") })
                e.scan("a", "Notes", listOf(keep), eNext + 20_000, { error("no read") })
                assertEquals("1", s.get("a", "meta", "initial_total"))
                e.closeDueWindows(eNext + 600_000)
                assertEquals(1, s.batches().sumOf { it.initialNotes })
                assertEquals(listOf("changed" to "keep.md"), lines(s).map { it.change to it.path })
            } else {
                e.closeDueWindows(eNext + 600_000)
                assertEquals("2", s.get("a", "meta", "initial_total"))
                assertEquals(2, s.batches().sumOf { it.initialNotes })
            }
        }
    }

    @Test fun legacySealedOccupantWithoutSealedPathKeepsBothOriginsOnSlotTransfer() {
        val wOld = ms("2026-11-08T09:36:00-07:00")
        val w0 = ms("2026-11-08T09:41:00-07:00")
        val w1 = ms("2026-11-08T09:47:00-07:00")
        val w2 = ms("2026-11-08T09:50:30-07:00")
        val wOldId = "20261108/093500_300"
        val w0Id = "20261108/094000_300"
        val hashC = obsidianHash("C".toByteArray(Charsets.UTF_8))

        fun setup(): Triple<MemoryLedger, ObsidianEngine, PreparedObsidianBatch> {
            val s = MemoryLedger(); val e = ObsidianEngine(s, zone)
            e.scan("a", "Notes", listOf(entry("a.md", w0, "A")), w0, { ObsidianRead.Stable("A", "idA") })
            e.closeDueWindows(w1)
            val base = s.batches().single()
            s.put("a", "sent", "c.md", wOldId)
            s.put("a", "rows", "c.md", toJson(linkedMapOf<String, Any?>(
                "mtime" to wOld, "size" to 1L, "id" to "idC", "hash" to hashC,
                "reported" to wOld, "missing" to null, "removed" to false, "sent" to wOldId,
            )))
            e.scan("a", "Notes", listOf(entry("b.md", w1 + 10_000, "A"), entry("c.md", wOld, "C")), w1 + 10_000,
                { ObsidianRead.Stable("A", "idA") })
            e.scan("a", "Notes", listOf(entry("a.md", w2, "C"), entry("b.md", w1 + 10_000, "A")), w2,
                { ObsidianRead.Stable("C", "idC") })
            e.scan("a", "Notes", listOf(entry("a.md", w2, "C")), w2 + 10_000, { error("no read") })
            e.scan("a", "Notes", listOf(entry("a.md", w2, "C")), w2 + 20_000, { error("no read") })
            val rawRowA = requireNotNull(s.get("a", "rows", "a.md"))
            val rowA = parseJson(rawRowA) as Map<*, *>
            assertEquals(w0Id, rowA["sent"])
            assertNull(rowA["sp"])
            assertNull(rowA["pk"])
            assertFalse(rawRowA.contains("\"pk\""))
            assertEquals(listOf("a.md"), rowA["dsp"])
            return Triple(s, e, base)
        }

        // Deleting a.md before W2 closes emits both removed a.md and removed c.md.
        run {
            val (s, e, base) = setup()
            e.scan("a", "Notes", emptyList(), w2 + 30_000, { error("no read") })
            e.scan("a", "Notes", emptyList(), w2 + 40_000, { error("no read") })
            e.closeDueWindows(w2 + 600_000)
            val added = batchLines(s, s.batches().filter { it.name != base.name }).sortedBy { it.path }
            assertEquals(listOf("removed" to "a.md", "removed" to "c.md"), added.map { it.change to it.path })
        }

        // Same-window a.md -> d.md emits removed a.md; deleting d.md before W2 closes emits removed c.md.
        run {
            val (s, e, base) = setup()
            e.scan("a", "Notes", listOf(entry("d.md", w2 + 30_000, "C")), w2 + 30_000,
                { ObsidianRead.Stable("C", "idC") })
            val removedA = decodeObsidianChange(
                (parseJson(requireNotNull(s.get("a", "pending", "20261108/095000_300/a.md"))) as Map<*, *>)["line"] as String,
            )
            assertEquals("removed", removedA.change)
            val moved = decodeObsidianChange(
                (parseJson(requireNotNull(s.get("a", "pending", "20261108/095000_300/d.md"))) as Map<*, *>)["line"] as String,
            )
            assertEquals("renamed", moved.change)
            assertEquals("c.md", moved.previousPath)
            e.scan("a", "Notes", emptyList(), w2 + 40_000, { error("no read") })
            e.scan("a", "Notes", emptyList(), w2 + 50_000, { error("no read") })
            e.closeDueWindows(w2 + 600_000)
            val added = batchLines(s, s.batches().filter { it.name != base.name }).sortedBy { it.path }
            assertEquals(listOf("removed" to "a.md", "removed" to "c.md"), added.map { it.change to it.path })
        }
    }

    @Test fun firstSetupAgainPreservesDisplacedSentFloorAcrossUnsealedTransfer() {
        val w0 = ms("2026-11-08T09:41:00-07:00")
        val w1 = ms("2026-11-08T09:47:00-07:00")
        val w2 = ms("2026-11-08T09:52:00-07:00")
        val w3 = ms("2026-11-08T09:57:00-07:00")
        val w4 = ms("2026-11-08T10:02:00-07:00")
        val w0Id = "20261108/094000_300"
        val w4Id = "20261108/100000_300"

        fun setupUntilSecondMiss(): Triple<MemoryLedger, ObsidianEngine, PreparedObsidianBatch> {
            val s = MemoryLedger(); val e = ObsidianEngine(s, zone)
            e.scan("a", "Notes", listOf(entry("a.md", w0, "A")), w0, { ObsidianRead.Stable("A", "idA") })
            e.closeDueWindows(w1)
            val base = s.batches().single()
            e.scan("a", "Notes", emptyList(), w1 + 10_000, { error("no read") })
            e.scan("a", "Notes", emptyList(), w1 + 20_000, { error("no read") })
            e.firstSetupAgain("@settings")
            assertNull(s.get("a", "sent", "a.md"))
            e.scan("a", "Notes", listOf(entry("a.md", w1 + 30_000, "A2")), w1 + 30_000,
                { ObsidianRead.Stable("A2", "idA2") })
            assertEquals(w0Id, s.get("a", "sent", "a.md"))
            e.scan("a", "Notes", listOf(entry("b.md", w2, "A2"), entry("c.md", w2, "C")), w2,
                { ObsidianRead.Stable(if (it.path == "b.md") "A2" else "C", if (it.path == "b.md") "idA2" else "idC") })
            e.scan("a", "Notes", listOf(entry("a.md", w3, "C")), w3, { ObsidianRead.Stable("C", "idC") })
            return Triple(s, e, base)
        }

        // End-to-end: displaced transfer onto unsealed C keeps C unsealed, preserves sent["a.md"] = W0,
        // and places backdated D (mtime in W0) in W4 after C moves a -> d and d is deleted.
        run {
            val (s, e, base) = setupUntilSecondMiss()
            e.scan("a", "Notes", listOf(entry("a.md", w3, "C")), w3 + 10_000, { error("no read") })
            val rowC = parseJson(requireNotNull(s.get("a", "rows", "a.md"))) as Map<*, *>
            assertNull(rowC["sent"])
            assertNull(rowC["sp"])
            assertEquals(listOf("a.md"), rowC["dsp"])
            assertEquals(w0Id, s.get("a", "sent", "a.md"))

            e.scan("a", "Notes", listOf(entry("d.md", w4, "C")), w4, { ObsidianRead.Stable("C", "idC") })
            e.scan("a", "Notes", listOf(entry("a.md", w0, "D"), entry("d.md", w4, "C")), w4 + 10_000,
                { ObsidianRead.Stable("D", "idD") })
            e.scan("a", "Notes", listOf(entry("a.md", w0, "D")), w4 + 20_000, { error("no read") })
            e.scan("a", "Notes", listOf(entry("a.md", w0, "D")), w4 + 30_000, { error("no read") })
            assertEquals(w0Id, s.get("a", "sent", "a.md"))
            assertNull(s.get("a", "pending", "$w0Id/a.md"))
            assertEquals(listOf("$w4Id/a.md"), s.keys("a", "pending"))
            val rowD = parseJson(requireNotNull(s.get("a", "rows", "a.md"))) as Map<*, *>
            assertEquals(w0Id, rowD["sent"])
            assertEquals("a.md", rowD["sp"])

            e.closeDueWindows(w4 + 600_000)
            val added = batchLines(s, s.batches().filter { it.name != base.name })
            assertEquals(listOf("changed" to "a.md"), added.map { it.change to it.path })
            assertEquals("D", added.single().text)
            assertEquals(w4Id, obsidianWindowId(added.single().changedAt))
        }

        // Displaced transfer onto unsealed C also restores sent["a.md"] if absent on a pre-existing adopted row.
        run {
            val (s, e, _) = setupUntilSecondMiss()
            s.remove("a", "sent", "a.md")
            e.scan("a", "Notes", listOf(entry("a.md", w3, "C")), w3 + 10_000, { error("no read") })
            assertEquals(w0Id, s.get("a", "sent", "a.md"))
            val rowC = parseJson(requireNotNull(s.get("a", "rows", "a.md"))) as Map<*, *>
            assertNull(rowC["sent"])
        }
    }

    @Test fun crossZoneRestampEmitsBatchWithRestampingEngineZone() {
        val s = MemoryLedger()
        val denver = ObsidianEngine(s, zone)
        val tokyoZone = ZoneId.of("Asia/Tokyo")
        val tokyo = ObsidianEngine(s, tokyoZone)
        val e0 = ms("2026-11-01T01:50:30-06:00")
        val e1 = ms("2026-11-01T01:05:30-07:00")
        val eOld = ms("2026-11-01T01:10:30-07:00")
        val eClose = ms("2026-11-01T01:11:00-07:00")
        val eMiss1 = ms("2026-11-01T01:12:00-07:00")
        val eMiss2 = ms("2026-11-01T02:00:30-07:00")

        denver.scan("a", "Notes", listOf(entry("a.md", e0, "v1")), e0 + 10_000, { ObsidianRead.Stable("v1", "idA") })
        denver.scan("a", "Notes", listOf(entry("b.md", e1, "v1")), e1, { ObsidianRead.Stable("v1", "idA") })
        denver.scan("a", "Notes", listOf(entry("b.md", e1, "v1"), entry("a.md", eOld, "v2")), eOld,
            { ObsidianRead.Stable("v2", "idA2") })
        denver.closeDueWindows(eClose)
        val base = s.batches().single()
        denver.scan("a", "Notes", listOf(entry("a.md", eOld, "v2")), eMiss1, { error("no read") })

        tokyo.scan("a", "Notes", listOf(entry("a.md", eOld, "v2")), eMiss2, { error("no read") })
        assertNull(s.get("a", "pending", "20261101/011000_300/a.md"))
        assertEquals(listOf("20261101/180000_300/a.md"), s.keys("a", "pending"))

        denver.closeDueWindows(eMiss2 + 600_000)
        val restampedBatch = s.batches().filter { it.name != base.name }.single()
        assertEquals("Asia/Tokyo", restampedBatch.keys.zoneId)
        assertEquals(9 * 3600, restampedBatch.keys.utcOffsetSeconds)
        val restampedLine = batchLines(s, listOf(restampedBatch)).single()
        assertEquals("a.md", restampedLine.path)
        assertEquals("v2", restampedLine.text)
        assertEquals(obsidianStamp(eMiss2, tokyoZone), restampedLine.changedAt)
    }
}

internal class MemoryLedger : ObsidianLedger {
    private var records = mutableMapOf<Triple<String, String, String>, String>()
    private var prepared = mutableMapOf<Pair<String, String>, Pair<PreparedObsidianBatch, ByteArray>>()
    override fun <T> transaction(action: () -> T): T {
        val old = records.toMutableMap(); val oldPrepared = prepared.toMutableMap()
        return try { action() } catch (e: Throwable) { records = old; prepared = oldPrepared; throw e }
    }
    override fun get(root: String, bucket: String, key: String) = records[Triple(root, bucket, key)]
    var refuseNextBucket: String? = null
    override fun put(root: String, bucket: String, key: String, value: String) {
        if (refuseNextBucket == bucket) { refuseNextBucket = null; error("injected storage failure") }
        records[Triple(root, bucket, key)] = value
    }
    override fun remove(root: String, bucket: String, key: String) { records.remove(Triple(root, bucket, key)) }
    override fun keys(root: String, bucket: String) = records.keys.filter { it.first == root && it.second == bucket }.map { it.third }
    override fun roots() = records.keys.map { it.first }.distinct()
    override fun prepare(batch: PreparedObsidianBatch, bytes: ByteArray) { prepared.putIfAbsent(batch.root to batch.name, batch to bytes.copyOf()) }
    override fun batches() = prepared.values.map { it.first }.sortedBy { it.keys.startEpochMs }
    override fun batchBytes(root: String, name: String) = prepared[root to name]?.second
    override fun markSpooled(root: String, name: String) { prepared[root to name]?.let { prepared[root to name] = it.first.copy(spooled = true) to it.second } }
    override fun retireBatch(root: String, name: String) { prepared.remove(root to name) }
}
