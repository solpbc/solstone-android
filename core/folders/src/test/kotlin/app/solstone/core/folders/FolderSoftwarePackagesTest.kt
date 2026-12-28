// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.folders

import app.solstone.core.pl.parseJson
import app.solstone.core.rust.PhoneRust
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val SW_TREE =
    "content://com.android.externalstorage.documents/tree/primary%3AProj"

private class SwTestClock(private var nowMs: Long, private val offsetS: Int = 0) : FolderClock {
    override fun nowMs(): Long = nowMs
    override fun offsetSecondsAt(epochMs: Long): Int = offsetS
    fun advanceMs(delta: Long) {
        nowMs += delta
    }
}

private class SwTestFs(
    private val classifier: SoftwarePackageClassifier = NativeSoftwarePackageClassifier,
) : FolderFileSystem {
    data class Entry(
        val relPath: String,
        val documentId: String?,
        val bytes: ByteArray,
        val modifiedMs: Long,
        val isScreenshot: Boolean = false,
    )

    val trees = LinkedHashMap<String, MutableMap<String, Entry>>()
    val emptyDirs = LinkedHashMap<String, MutableSet<String>>()
    var walkOverride: WalkOutcome? = null
    var walkComplete: Boolean = true
    var unreachablePrefixes: Set<String> = emptySet()
    var unreadPhotoPaths: List<String> = emptyList()
    var photoPlaceholderPaths: Set<String> = emptySet()
    var screenshotProbePaths = ArrayList<String>()
    var onReadBytes: ((String) -> Unit)? = null

    fun put(
        treeUri: String,
        relPath: String,
        bytes: ByteArray,
        modifiedMs: Long,
        docId: String? = "doc:$relPath",
        isScreenshot: Boolean = false,
    ) {
        trees.getOrPut(treeUri) { LinkedHashMap() }[relPath] =
            Entry(relPath, docId, bytes, modifiedMs, isScreenshot)
    }

    fun putText(treeUri: String, relPath: String, text: String, modifiedMs: Long) {
        put(treeUri, relPath, text.toByteArray(Charsets.UTF_8), modifiedMs)
    }

    fun putEmptyDir(treeUri: String, relPath: String) {
        emptyDirs.getOrPut(treeUri) { LinkedHashSet() }.add(relPath)
    }

    fun remove(treeUri: String, relPath: String) {
        trees[treeUri]?.remove(relPath)
    }

    fun removePrefix(treeUri: String, prefix: String) {
        trees[treeUri]?.keys?.removeAll { SoftwarePackages.pathInPrefix(it, prefix) }
        emptyDirs[treeUri]?.removeAll { SoftwarePackages.pathInPrefix(it, prefix) }
    }

    override fun walk(treeUri: String): WalkOutcome = walk(treeUri, { false }, false)

    override fun walk(treeUri: String, shouldStop: () -> Boolean): WalkOutcome =
        walk(treeUri, shouldStop, false)

    override fun walk(
        treeUri: String,
        shouldStop: () -> Boolean,
        includeSoftwarePackages: Boolean,
    ): WalkOutcome {
        walkOverride?.let { return it }
        val entries = trees[treeUri]?.values.orEmpty()
        val empties = emptyDirs[treeUri]?.toList().orEmpty()
        var excluded = emptyList<String>()
        var silent = emptyList<String>()
        var retire = emptyList<String>()

        val keptEntries = if (!includeSoftwarePackages) {
            val hits = try {
                classifier.detectTreePackages(entries.map { it.relPath }, empties)
            } catch (_: SoftwarePackageDetectorException) {
                return WalkOutcome.DetectorError
            }
            val shown = ArrayList<String>()
            val silentHits = ArrayList<String>()
            for (hit in hits) {
                if (SoftwarePackages.prefixOverlapsBlockedCi(hit.relPath, unreachablePrefixes)) continue
                if (hit.silent || hit.empty) silentHits.add(hit.relPath) else shown.add(hit.relPath)
            }
            excluded = SoftwarePackages.mergePrefixesCi(shown)
            val filteredSilent = silentHits.filterNot { SoftwarePackages.pathUnderPrefixesCi(it, excluded) }
            silent = SoftwarePackages.mergePrefixesCi(filteredSilent)
            retire = SoftwarePackages.mergePrefixesCi(excluded + silent)
            entries.filterNot { SoftwarePackages.pathUnderPrefixesCi(it.relPath, retire) }
        } else {
            entries.toList()
        }

        val placeholderEntries = keptEntries.filter { it.relPath in photoPlaceholderPaths }
        val nonPlaceholderEntries = keptEntries.filterNot { it.relPath in photoPlaceholderPaths }
        val walked = nonPlaceholderEntries.map { e ->
            WalkedFile(
                relPath = e.relPath,
                documentId = e.documentId,
                sizeBytes = e.bytes.size.toLong(),
                modifiedMs = e.modifiedMs,
                metadata = PlatformMetadata(
                    sizeBytes = e.bytes.size.toLong(),
                    modifiedMs = e.modifiedMs,
                    extension = extensionLower(e.relPath),
                ),
                resident = true,
            )
        }
        val placeholders = placeholderEntries.map { e ->
            WalkedFile(
                relPath = e.relPath,
                documentId = e.documentId,
                sizeBytes = e.bytes.size.toLong(),
                modifiedMs = e.modifiedMs,
                metadata = PlatformMetadata(
                    sizeBytes = e.bytes.size.toLong(),
                    modifiedMs = e.modifiedMs,
                    extension = extensionLower(e.relPath),
                ),
                resident = false,
            )
        }
        val unreadPhotos = unreadPhotoPaths
            .filterNot { !includeSoftwarePackages && SoftwarePackages.pathUnderPrefixesCi(it, retire) }
            .map { PreOptInEntry(relPath = it) }
        val unreadTimes = unreadPhotos.associate { it.relPath to null }
        return WalkOutcome.Ok(
            files = walked,
            unreadable = unreadTimes.size.toLong(),
            deferredPartials = 0L,
            complete = walkComplete && unreachablePrefixes.isEmpty() && unreadTimes.isEmpty(),
            photoPlaceholders = placeholders,
            unreadTimes = unreadTimes,
            listedUnreadPhotos = unreadPhotos,
            excludedPackages = excluded,
            silentExcludedPackages = silent,
            retirePackages = retire,
            unreachablePrefixes = unreachablePrefixes,
        )
    }

    override fun isScreenshot(
        treeUri: String,
        documentId: String?,
        relPath: String,
        sizeBytes: Long,
        modifiedMs: Long,
    ): Boolean {
        screenshotProbePaths.add(relPath)
        return trees[treeUri]?.get(relPath)?.isScreenshot ?: false
    }

    override fun flushScreenshotCache() = Unit

    override fun readBytes(treeUri: String, documentId: String?, relPath: String, maxBytes: Long): ByteArray? {
        onReadBytes?.invoke(relPath)
        val e = trees[treeUri]?.get(relPath) ?: return null
        return if (e.bytes.size.toLong() <= maxBytes) e.bytes else null
    }

    override fun sha256Hex(treeUri: String, documentId: String?, relPath: String, maxBytes: Long): String? {
        val e = trees[treeUri]?.get(relPath) ?: return null
        return if (e.bytes.size.toLong() <= maxBytes) sha256Hex(e.bytes) else null
    }

    override fun isReadRefused(treeUri: String, documentId: String?, relPath: String): Boolean = false

    override fun stat(treeUri: String, documentId: String?, relPath: String): PlatformMetadata? {
        val e = trees[treeUri]?.get(relPath) ?: return null
        return PlatformMetadata(
            sizeBytes = e.bytes.size.toLong(),
            modifiedMs = e.modifiedMs,
            extension = extensionLower(e.relPath),
        )
    }

    override fun checkExists(treeUri: String, documentId: String?, relPath: String): FileExistence =
        if (trees[treeUri]?.containsKey(relPath) == true) FileExistence.Present else FileExistence.Missing
}

private fun swTempLedger(): File {
    val dir = Files.createTempDirectory("sw-folder-test-").toFile().apply { deleteOnExit() }
    return File(dir, "ledger.json")
}

@Suppress("UNCHECKED_CAST")
private fun inventorySkipped(ledgerFile: File): List<String> {
    val root = parseJson(ledgerFile.readText()) as Map<String, Any?>
    val folders = root["folders"] as List<Map<String, Any?>>
    val inv = folders.single()["inventory"] as Map<String, Any?>
    return (inv["skipped"] as List<*>).filterIsInstance<String>()
}

@Suppress("UNCHECKED_CAST")
private fun softwareSpanPrefixesJson(ledgerFile: File): List<String> {
    val root = parseJson(ledgerFile.readText()) as Map<String, Any?>
    val folders = root["folders"] as List<Map<String, Any?>>
    return (folders.single()["software_span_prefixes"] as? List<*>).orEmpty().filterIsInstance<String>()
}

private fun drainDeliveries(engine: FolderEngine): List<SegmentDelivery> {
    val out = ArrayList<SegmentDelivery>()
    while (true) {
        val d = engine.nextDelivery(appPaused = false) ?: break
        engine.recordOutcome(d, DeliveryOutcome.Delivered)
        out.add(d)
    }
    return out
}

private val MINIMAL_PNG = byteArrayOf(
    0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
    0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
    0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01,
    0x08, 0x06, 0x00, 0x00, 0x00, 0x1F, 0x15, 0xC4.toByte(),
    0x89.toByte(), 0x00, 0x00, 0x00, 0x0D, 0x49, 0x44, 0x41,
    0x54, 0x78, 0x9C.toByte(), 0x63, 0x60, 0xF8.toByte(), 0xCF.toByte(), 0xC0.toByte(),
    0xF0.toByte(), 0x1F, 0x00, 0x05, 0x00, 0x01, 0xFF.toByte(), 0x89.toByte(),
    0x99.toByte(), 0x3D, 0x1D, 0x00, 0x00, 0x00, 0x00, 0x49,
    0x45, 0x4E, 0x44, 0xAE.toByte(), 0x42, 0x60, 0x82.toByte(),
)

private fun populateSdk(fs: SwTestFs, treeUri: String, prefix: String, modifiedMs: Long) {
    for (i in 0 until 12) {
        fs.putText(treeUri, "$prefix/bin/tool$i", "bin", modifiedMs)
        fs.putText(treeUri, "$prefix/lib/lib$i.so", "lib", modifiedMs)
        fs.putText(treeUri, "$prefix/include/h$i.h", "#pragma once", modifiedMs)
    }
}

private fun populateBoardsPkg(fs: SwTestFs, treeUri: String, prefix: String, modifiedMs: Long) {
    fs.putText(treeUri, "$prefix/boards.txt", "b", modifiedMs)
    fs.putText(treeUri, "$prefix/platform.txt", "p", modifiedMs)
    fs.putText(treeUri, "$prefix/cores/a.c", "c", modifiedMs)
    fs.putText(treeUri, "$prefix/variants/b.h", "h", modifiedMs)
}

class FolderSoftwarePackagesTest {

    @Test
    fun nativeJniRoundTripEmptyDirsAndFailClosedErrorSentinels() {
        assertEquals(
            ImmediateDirClass.SILENT_CACHE,
            NativeSoftwarePackageClassifier.classifyImmediateDir("__pycache__", emptyList(), emptyList(), emptyList(), emptyList()),
        )
        assertEquals(
            ImmediateDirClass.EXCLUDE_PACKAGE,
            NativeSoftwarePackageClassifier.classifyImmediateDir("node_modules", emptyList(), listOf("a.js"), emptyList(), emptyList()),
        )
        assertEquals(
            ImmediateDirClass.EXCLUDE_EMPTY_PACKAGE,
            NativeSoftwarePackageClassifier.classifyImmediateDir("node_modules", emptyList(), emptyList(), emptyList(), emptyList()),
        )
        assertEquals(
            ImmediateDirClass.KEEP,
            NativeSoftwarePackageClassifier.classifyImmediateDir("notes", emptyList(), listOf("todo.md"), emptyList(), emptyList()),
        )

        val sdkPaths = ArrayList<String>()
        for (i in 0 until 12) {
            sdkPaths.add("sdk/bin/tool$i")
            sdkPaths.add("sdk/lib/lib$i.so")
            sdkPaths.add("sdk/include/h$i.h")
        }
        sdkPaths.add("notes/mine.md")
        val hits = NativeSoftwarePackageClassifier.detectTreePackages(
            filePaths = sdkPaths,
            emptyDirs = listOf("empty_app/node_modules"),
        )
        assertEquals(
            listOf(
                PackageHit("empty_app/node_modules", silent = false, empty = true),
                PackageHit("sdk", silent = false, empty = false),
            ),
            hits.sortedBy { it.relPath },
        )

        // Malformed binary payloads fail closed via JNI sentinel (-1 / null).
        assertEquals(-1, PhoneRust.classifyFolderDir(byteArrayOf(0xFF.toByte())))
        assertNull(PhoneRust.detectFolderPackages(byteArrayOf(0xFF.toByte())))

        // Prefix boundary & sibling-sort merge invariants ('-' sorts before '/').
        assertFalse(SoftwarePackages.pathInPrefix("anything", ""))
        assertFalse(SoftwarePackages.pathInPrefix("", ""))
        assertTrue(SoftwarePackages.pathInPrefix("Node_Modules/a.js", "node_modules"))
        assertFalse(SoftwarePackages.pathInPrefix("node_modules_notes/a.md", "node_modules"))
        assertEquals(
            listOf("sdk", "sdk-tools"),
            SoftwarePackages.mergePackagePrefixes(listOf("sdk", "sdk-tools", "sdk/node_modules", "SDK/sub")),
        )
    }

    @Test
    fun rawPreChangeUpgradeEmitsZeroRemovedSilentlyRetiresPhaseBTier2AndDropsPending() {
        val ledger = swTempLedger()
        val clock = SwTestClock(1_795_689_610_000L)
        val t0 = clock.nowMs() - 600_000L
        val fs = SwTestFs()

        fs.putText(SW_TREE, "owner.md", "# owner\n", t0)
        // deleted_owner.md is in the pre-change ledger as delivered, but absent from disk -> MUST emit 1 removed.
        populateBoardsPkg(fs, SW_TREE, "pkg", t0)
        populateSdk(fs, SW_TREE, "sdk", t0)

        // Raw pre-change ledger JSON with NO include_software_packages / excluded_packages /
        // software_span_prefixes / excluded_software_package keys, carrying delivered files in both
        // Phase-A pkg/ and Phase-B Tier-2 sdk/, an unsent pending backfill event in pkg/, and a
        // delivered owner file that was deleted on disk.
        val rawPreChangeLedger = """
            {
              "v": 1,
              "folders": [
                {
                  "id": "fld-legacy-1",
                  "tree_uri": "$SW_TREE",
                  "name": "Proj",
                  "label": "Proj",
                  "canonical_path": "primary:Proj",
                  "mode": "on",
                  "returning": false,
                  "pause_during_setup": false,
                  "kinds": {
                    "notes": true,
                    "documents": true,
                    "transcripts": true,
                    "screenshots": true,
                    "photos": true,
                    "other": true
                  },
                  "facet": null,
                  "overlap": null,
                  "attention": null,
                  "span_from_ms": null,
                  "inventory": {
                    "through": $t0,
                    "skipped": [],
                    "settling": {}
                  },
                  "selected_span": "all",
                  "last_checked_ms": $t0,
                  "last_taken_in_ms": $t0,
                  "items_taken_in": 4,
                  "backfill_done": 1,
                  "backfill_total": 2,
                  "cant_read": 0,
                  "fallback_to_details": 0,
                  "files": [
                    {
                      "rel_path": "owner.md",
                      "document_id": "doc:owner.md",
                      "size_bytes": 8,
                      "modified_ms": $t0,
                      "content_hash": "${sha256Hex("# owner\n".toByteArray())}",
                      "kind": "notes",
                      "delivery": "content",
                      "delivered_to_journal": true,
                      "excluded_before_span": false,
                      "last_sent_hash": "${sha256Hex("# owner\n".toByteArray())}",
                      "last_note_text": "# owner\n",
                      "last_note_ms": $t0,
                      "pending_revision_save_ms": null,
                      "pending_revision_hash": null
                    },
                    {
                      "rel_path": "deleted_owner.md",
                      "document_id": "doc:deleted_owner.md",
                      "size_bytes": 10,
                      "modified_ms": $t0,
                      "content_hash": "${sha256Hex("gone owner".toByteArray())}",
                      "kind": "notes",
                      "delivery": "content",
                      "delivered_to_journal": true,
                      "excluded_before_span": false,
                      "last_sent_hash": "${sha256Hex("gone owner".toByteArray())}",
                      "last_note_text": "gone owner",
                      "last_note_ms": $t0,
                      "pending_revision_save_ms": null,
                      "pending_revision_hash": null
                    },
                    {
                      "rel_path": "pkg/cores/a.c",
                      "document_id": "doc:pkg/cores/a.c",
                      "size_bytes": 1,
                      "modified_ms": $t0,
                      "content_hash": null,
                      "kind": "other",
                      "delivery": "metadata_only",
                      "delivered_to_journal": true,
                      "excluded_before_span": false,
                      "last_sent_hash": null,
                      "last_note_text": null,
                      "last_note_ms": null,
                      "pending_revision_save_ms": null,
                      "pending_revision_hash": null
                    },
                    {
                      "rel_path": "sdk/bin/tool0",
                      "document_id": "doc:sdk/bin/tool0",
                      "size_bytes": 3,
                      "modified_ms": $t0,
                      "content_hash": null,
                      "kind": "other",
                      "delivery": "metadata_only",
                      "delivered_to_journal": true,
                      "excluded_before_span": false,
                      "last_sent_hash": null,
                      "last_note_text": null,
                      "last_note_ms": null,
                      "pending_revision_save_ms": null,
                      "pending_revision_hash": null
                    }
                  ],
                  "pending": [
                    {
                      "id": "ev-pending-pkg-1",
                      "rel_path": "pkg/boards.txt",
                      "document_id": "doc:pkg/boards.txt",
                      "previous_path": null,
                      "verb": "added",
                      "kind": "other",
                      "delivery": "metadata_only",
                      "event_ms": $t0,
                      "observed_ms": $t0,
                      "already_there": true,
                      "offset_s": 0,
                      "day": "20261126",
                      "segment": "000000_300",
                      "window_end_ms": ${t0 + 300_000L},
                      "metadata": {
                        "size_bytes": 1,
                        "modified_ms": $t0,
                        "extension": "txt"
                      },
                      "content_hash": null,
                      "note_payload": null,
                      "is_revision": false,
                      "backfill": true,
                      "retry_at_ms": null,
                      "tries": 0
                    }
                  ]
                }
              ]
            }
        """.trimIndent()
        ledger.writeText(rawPreChangeLedger)

        val engine = FolderEngine(ledger, fs, clock)
        engine.scanAll()
        clock.advanceMs(600_000L)
        val afterUpgrade = drainDeliveries(engine).flatMap { it.events }

        // Negative twin: deleted owner file outside packages MUST emit 1 removed event.
        val removedEvents = afterUpgrade.filter { it.verb == ActivityVerb.REMOVED }
        assertEquals(listOf("deleted_owner.md"), removedEvents.map { it.relPath })
        // Zero removed or added events for Phase-A pkg/ or Phase-B Tier-2 sdk/; unsent pending dropped.
        assertTrue(afterUpgrade.none { it.relPath.startsWith("pkg/") || it.relPath.startsWith("sdk/") })

        val summary = engine.summaries(appPaused = false).single()
        assertFalse(summary.includeSoftwarePackages)
        assertEquals(listOf("pkg", "sdk"), summary.excludedPackages)
        assertEquals(0L, summary.backfillTotal, "retiring pending backfill must finish backfill counter cleanly")

        val ledgerJson = ledger.readText()
        assertFalse(ledgerJson.contains("\"include_software_packages\""), "default OFF must omit include_software_packages")
        assertFalse(ledgerJson.contains("\"software_span_prefixes\""), "empty software_span_prefixes must be omitted")
        assertTrue(ledgerJson.contains("\"excluded_software_package\":true"), "retired delivered files must persist excluded_software_package")

        // Deterministic DetectorError bypasses 2-strike unreadableStreak immediately and emits zero removed.
        fs.walkOverride = WalkOutcome.DetectorError
        engine.scanAll()
        val afterErr = engine.summaries(appPaused = false).single()
        assertEquals(FolderAttention.UNREADABLE, afterErr.attention)
        assertFalse(afterErr.softwarePackagesRechecking)
        assertTrue(drainDeliveries(engine).isEmpty())
    }

    @Test
    fun setupPreviewToggleOmissionRecheckFailureGcAndOnOffOnRoundTripZeroDuplicates() {
        val ledger = swTempLedger()
        val clock = SwTestClock(1_795_689_610_000L)
        val t0 = clock.nowMs() - 600_000L
        val fs = SwTestFs()

        fs.putText(SW_TREE, "owner.md", "# owner\n", t0)
        populateBoardsPkg(fs, SW_TREE, "pkg", t0)
        fs.putText(SW_TREE, "pkg/readme.md", "line1\n", t0)
        fs.putText(SW_TREE, "pkg/guide.pdf", "%PDF-1.4 v1", t0)
        // Silent cache + empty package must be excluded from files AND omitted from excludedPackages UI list.
        fs.putText(SW_TREE, "app/__pycache__/m.cpython-312.pyc", "pyc", t0)
        fs.putEmptyDir(SW_TREE, "empty_app/node_modules")

        val engine = FolderEngine(ledger, fs, clock)
        val id = (engine.beginSetup(SW_TREE, "Proj", "Proj", "/storage/emulated/0/Proj") as BeginSetupResult.Started).folderId

        // Setup preview defaults OFF, lists pkg ONLY (omits __pycache__ and empty node_modules).
        val (prevOff, _) = engine.previewFolderWithItems(id, FolderSpan.ALL)!!
        assertEquals(listOf("pkg"), prevOff.excludedPackages)
        assertEquals(1L, prevOff.totalItems)

        // Toggle ON -> preview includes pkg and clears excludedPackages.
        assertTrue(engine.setIncludeSoftwarePackages(id, true))
        val (prevOn, _) = engine.previewFolderWithItems(id, FolderSpan.ALL)!!
        assertTrue(prevOn.excludedPackages.isEmpty())
        assertTrue(prevOn.totalItems > 1L)

        // Toggle OFF -> softwarePackagesRechecking clears even if setup preview fails (Unreadable).
        assertTrue(engine.setIncludeSoftwarePackages(id, false))
        assertTrue(engine.summaries(appPaused = false).single().softwarePackagesRechecking)
        fs.walkOverride = WalkOutcome.Unreadable
        val failedPreview = engine.previewFolderWithItems(id, FolderSpan.ALL)
        assertNotNull(failedPreview)
        assertTrue(failedPreview.first.failed)
        assertFalse(
            engine.summaries(appPaused = false).single().softwarePackagesRechecking,
            "failed setup preview must clear softwarePackagesRechecking",
        )
        fs.walkOverride = null

        // Successful setup preview repopulates excludedPackages.
        val (prevOff2, _) = engine.previewFolderWithItems(id, FolderSpan.ALL)!!
        assertEquals(listOf("pkg"), prevOff2.excludedPackages)

        // Confirm ON, deliver initial files, then edit details-only + arm 1h revision on guide.pdf.
        assertTrue(engine.setIncludeSoftwarePackages(id, true))
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(id, FolderSpan.ALL))
        clock.advanceMs(600_000L)
        drainDeliveries(engine)

        val t2 = clock.nowMs() - 10_000L
        fs.putText(SW_TREE, "pkg/cores/a.c", "v2-edited", t2)
        fs.putText(SW_TREE, "pkg/guide.pdf", "%PDF-1.4 v2-rev", t2)
        engine.scanAll()
        clock.advanceMs(600_000L)
        drainDeliveries(engine)

        // Turn OFF on active folder: previewFolderWithItems (e.g., bring-older) must NOT clear
        // softwarePackagesRechecking before scanAll populates excludedPackages.
        assertTrue(engine.setIncludeSoftwarePackages(id, false))
        assertTrue(engine.summaries(appPaused = false).single().softwarePackagesRechecking)
        engine.previewFolderWithItems(id, FolderSpan.LAST_30_DAYS)
        assertTrue(
            engine.summaries(appPaused = false).single().softwarePackagesRechecking,
            "preview on ON folder must not prematurely clear softwarePackagesRechecking",
        )
        engine.scanAll()
        assertFalse(engine.summaries(appPaused = false).single().softwarePackagesRechecking)
        assertTrue(drainDeliveries(engine).isEmpty())

        // Advance > 1 hour -> cancelled revision on guide.pdf must NOT fire.
        clock.advanceMs(5_400_000L)
        engine.scanAll()
        assertTrue(drainDeliveries(engine).isEmpty())

        // GC negative twin: retired file still inside excluded pkg/ stays in ledger (protected from deletion).
        assertTrue(ledger.readText().contains("\"pkg/cores/a.c\""))

        // Edit pkg/readme.md while OFF, leave pkg/cores/a.c unchanged, then turn ON ->
        // zero duplicate for pkg/cores/a.c, net EDITED for pkg/readme.md.
        fs.putText(SW_TREE, "pkg/readme.md", "line1\nline2\n", clock.nowMs() - 10_000L)
        engine.scanAll()
        assertTrue(drainDeliveries(engine).isEmpty())

        assertTrue(engine.setIncludeSoftwarePackages(id, true))
        engine.scanAll()
        clock.advanceMs(600_000L)
        val afterOn = drainDeliveries(engine).flatMap { it.events }
        assertTrue(afterOn.none { it.relPath == "pkg/cores/a.c" })
        val readmeEv = afterOn.firstOrNull { it.relPath == "pkg/readme.md" }
        assertNotNull(readmeEv)
        assertEquals(ActivityVerb.EDITED, readmeEv.verb)

        // Returning setup with switch ON skips already-delivered files and clears retired flag.
        assertTrue(engine.setIncludeSoftwarePackages(id, false))
        engine.scanAll()
        assertTrue(engine.turnOffFolder(id))
        assertTrue(engine.turnOnFolder(id))
        assertTrue(engine.setIncludeSoftwarePackages(id, true))
        val (retPrev, _) = engine.previewFolderWithItems(id, FolderSpan.ALL)!!
        assertEquals(0L, retPrev.totalItems)
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(id, FolderSpan.ALL))
        clock.advanceMs(600_000L)
        assertTrue(drainDeliveries(engine).isEmpty())

        clock.advanceMs(20_000L)
        fs.putText(SW_TREE, "pkg/cores/a.c", "v3-after-return", clock.nowMs() - 5_000L)
        engine.scanAll()
        clock.advanceMs(600_000L)
        assertTrue(drainDeliveries(engine).flatMap { it.events }.any { it.relPath == "pkg/cores/a.c" })

        // GC negative twin: flip OFF -> scan (retires pkg/*) -> delete pkg/ on disk while pkg is in
        // unreachablePrefixes (walk.complete == false) -> retired entry MUST remain protected in ledger.
        assertTrue(engine.setIncludeSoftwarePackages(id, false))
        engine.scanAll()
        assertTrue(ledger.readText().contains("\"pkg/cores/a.c\""))
        fs.removePrefix(SW_TREE, "pkg")
        fs.unreachablePrefixes = setOf("pkg")
        engine.scanAll()
        assertTrue(ledger.readText().contains("\"pkg/cores/a.c\""), "incomplete/unreachable walk must preserve retired entry")
        fs.unreachablePrefixes = emptySet()

        // GC positive twin: complete walk with pkg/ gone reclaims stale retired entries with zero removed.
        engine.scanAll()
        clock.advanceMs(600_000L)
        assertTrue(drainDeliveries(engine).isEmpty(), "reclaiming disappeared retired package must emit zero removed")
        assertFalse(ledger.readText().contains("\"pkg/cores/a.c\""), "disappeared retired entry must be garbage-collected")
    }

    @Test
    fun offToOnSpanKindsArrivalUnsettledCalledAwayPausedRapidToggleAndLatePackage() {
        val ledger = swTempLedger()
        val clock = SwTestClock(1_795_689_610_000L)
        val oldMs = clock.nowMs() - 60L * DAY_MS
        val recentMs = clock.nowMs() - 5L * DAY_MS
        val fs = SwTestFs()

        fs.putText(SW_TREE, "owner.md", "# owner\n", recentMs)
        populateBoardsPkg(fs, SW_TREE, "pkg", recentMs)
        fs.putText(SW_TREE, "pkg/old.md", "# old\n", oldMs)
        fs.putText(SW_TREE, "pkg/recent.md", "# recent\n", recentMs)
        fs.putText(SW_TREE, "pkg/recent2.md", "# recent 2\n", recentMs)
        fs.putText(SW_TREE, "pkg/doc.pdf", "%PDF-1.4", recentMs)
        fs.putText(SW_TREE, "pkg/fresh.md", "# unsettled\n", clock.nowMs() - 500L)

        val engine = FolderEngine(ledger, fs, clock)
        val id = (engine.beginSetup(SW_TREE, "SpanProj", "SpanProj", "/storage/emulated/0/SpanProj") as BeginSetupResult.Started).folderId
        assertTrue(
            engine.setKinds(
                id,
                FolderKinds(notes = true, documents = false, transcripts = false, screenshots = false, photos = false, other = true),
            ),
        )
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(id, FolderSpan.LAST_30_DAYS))
        clock.advanceMs(600_000L)
        drainDeliveries(engine)

        // Rapid OFF -> ON -> OFF -> ON before OFF scan finishes must preserve software_span_prefixes!
        assertTrue(engine.setIncludeSoftwarePackages(id, true))
        assertTrue(engine.setIncludeSoftwarePackages(id, false))
        assertTrue(engine.summaries(appPaused = false).single().excludedPackages.isEmpty())
        assertTrue(engine.setIncludeSoftwarePackages(id, true))

        // Mid-scan yield INSIDE scanOne's remainingNew loop (walk.complete == true): trigger calledAway
        // only once readBytes is invoked on a pkg/ file so isCutShort retention in scanOne is truly exercised.
        var yieldArmed = false
        fs.onReadBytes = { relPath ->
            if (relPath.startsWith("pkg/")) {
                yieldArmed = true
            }
        }
        engine.calledAway = { CalledAway(choice = yieldArmed, stopping = false) }
        fs.putText(SW_TREE, "pkg/fresh.md", "# unsettled\n", clock.nowMs() - 500L)
        engine.scanAll()
        assertTrue(yieldArmed, "scanOne must have entered remainingNew and read a pkg/ file before yielding")
        assertEquals(listOf("pkg"), softwareSpanPrefixesJson(ledger), "mid-remainingNew yield must retain software_span_prefixes")
        assertTrue("pkg" in inventorySkipped(ledger), "mid-remainingNew yield must retain pkg in inventory.skipped")
        fs.onReadBytes = null
        engine.calledAway = { CalledAway() }

        // Unsettled retention under BOTH walk.complete == true (no unreachablePrefixes) AND walk.complete == false.
        fs.putText(SW_TREE, "pkg/fresh.md", "# unsettled\n", clock.nowMs() - 500L)
        fs.putText(SW_TREE, "copied_in.md", "# copied\n", oldMs)
        engine.scanAll()
        assertEquals(listOf("pkg"), softwareSpanPrefixesJson(ledger), "unsettled file under walk.complete==true must retain software_span_prefixes")
        assertTrue("pkg" in inventorySkipped(ledger), "unsettled file under walk.complete==true must retain pkg in inventory.skipped")

        // Also assert unsettled retention with an unrelated unreachable sibling (walk.complete == false).
        fs.unreachablePrefixes = setOf("sibling")
        fs.putText(SW_TREE, "pkg/fresh.md", "# unsettled\n", clock.nowMs() - 500L)
        engine.scanAll()
        assertEquals(listOf("pkg"), softwareSpanPrefixesJson(ledger))
        assertTrue("pkg" in inventorySkipped(ledger))

        clock.advanceMs(600_000L)
        val firstBatch = drainDeliveries(engine).flatMap { it.events }
        assertTrue(firstBatch.none { it.relPath == "pkg/old.md" })
        val docEv = firstBatch.firstOrNull { it.relPath == "pkg/doc.pdf" }
        assertNotNull(docEv)
        assertEquals(DeliveryMode.METADATA_ONLY, docEv.delivery)
        val recentEv = firstBatch.firstOrNull { it.relPath == "pkg/recent.md" }
        assertNotNull(recentEv)
        assertEquals(true, recentEv.alreadyThere)
        assertEquals(recentMs, recentEv.eventMs, "pre-existing package file must use modifiedMs")
        val outsideEv = firstBatch.firstOrNull { it.relPath == "copied_in.md" }
        assertNotNull(outsideEv)
        assertEquals(false, outsideEv.alreadyThere)
        assertEquals(outsideEv.observedMs, outsideEv.eventMs, "copied-in outside file must use observedMs")

        // Next scan settles pkg/fresh.md with alreadyThere == true, and pkg clears despite unreachable sibling.
        engine.scanAll()
        clock.advanceMs(600_000L)
        val secondBatch = drainDeliveries(engine).flatMap { it.events }
        val freshEv = secondBatch.firstOrNull { it.relPath == "pkg/fresh.md" }
        assertNotNull(freshEv)
        assertEquals(true, freshEv.alreadyThere)
        assertTrue(softwareSpanPrefixesJson(ledger).isEmpty())
        assertFalse("pkg" in inventorySkipped(ledger))
        fs.unreachablePrefixes = emptySet()

        // Paused parity: both ON->OFF and OFF->ON run local retirement/span-baseline with 0 uploads while paused,
        // and resuming confirms pre-span exclusion + recent alreadyThere == true delivery.
        assertTrue(engine.pauseFolder(id))
        assertTrue(engine.setIncludeSoftwarePackages(id, false))
        engine.scanAll()
        assertTrue(engine.summaries(appPaused = false).single().excludedPackages.contains("pkg"))
        assertNull(engine.nextDelivery(appPaused = false))

        fs.putText(SW_TREE, "pkg/old_while_paused.md", "# old\n", oldMs)
        fs.putText(SW_TREE, "pkg/recent_while_paused.md", "# recent\n", recentMs)
        assertTrue(engine.setIncludeSoftwarePackages(id, true))
        engine.scanAll()
        assertNull(engine.nextDelivery(appPaused = false), "paused OFF->ON must not upload while paused")
        assertTrue(softwareSpanPrefixesJson(ledger).isEmpty())

        assertTrue(engine.resumeFolder(id))
        clock.advanceMs(600_000L)
        val afterResume = drainDeliveries(engine).flatMap { it.events }
        assertTrue(afterResume.none { it.relPath == "pkg/old_while_paused.md" }, "paused OFF->ON must enforce spanFromMs")
        val pausedRecentEv = afterResume.firstOrNull { it.relPath == "pkg/recent_while_paused.md" }
        assertNotNull(pausedRecentEv)
        assertEquals(true, pausedRecentEv.alreadyThere)

        // Unreachable OFF scan preserves carried prefix across OFF->ON->OFF(unreachable)->ON.
        assertTrue(engine.setIncludeSoftwarePackages(id, false))
        engine.scanAll()
        fs.putText(SW_TREE, "pkg/old_after_unreach.md", "# old\n", oldMs)
        assertTrue(engine.setIncludeSoftwarePackages(id, true))
        assertTrue(engine.setIncludeSoftwarePackages(id, false))
        fs.unreachablePrefixes = setOf("pkg")
        engine.scanAll()
        fs.unreachablePrefixes = emptySet()
        assertTrue(engine.setIncludeSoftwarePackages(id, true))
        engine.scanAll()
        clock.advanceMs(600_000L)
        assertTrue(drainDeliveries(engine).flatMap { it.events }.none { it.relPath == "pkg/old_after_unreach.md" })

        // Late package landing while active & OFF is excluded silently with no attention badge.
        assertTrue(engine.setIncludeSoftwarePackages(id, false))
        engine.scanAll()
        fs.putText(SW_TREE, "late/node_modules/a.js", "export {};", clock.nowMs() - 5_000L)
        engine.scanAll()
        val lateSummary = engine.summaries(appPaused = false).single()
        assertTrue(lateSummary.excludedPackages.contains("late/node_modules"))
        assertNull(lateSummary.attention)
        clock.advanceMs(600_000L)
        assertTrue(drainDeliveries(engine).flatMap { it.events }.none { it.relPath.startsWith("late/node_modules/") })
    }

    @Test
    fun photoPathOffToOnNone30dOptInSettlingUnreadOfflineAndStaleEpoch() {
        val ledger = swTempLedger()
        val clock = SwTestClock(1_795_689_610_000L)
        val oldMs = clock.nowMs() - 10L * DAY_MS
        val fs = SwTestFs()

        populateBoardsPkg(fs, SW_TREE, "pkg", oldMs)
        fs.put(SW_TREE, "pkg/icon.png", MINIMAL_PNG, oldMs)
        fs.put(SW_TREE, "pkg/icon2.png", MINIMAL_PNG, oldMs)
        fs.put(SW_TREE, "outside.png", MINIMAL_PNG, oldMs)

        val engine = FolderEngine(ledger, fs, clock)
        engine.setJournalSupportsFolderPhotos(true)
        val id = (engine.beginSetup(SW_TREE, "PhotoProj", "PhotoProj", "/storage/emulated/0/PhotoProj") as BeginSetupResult.Started).folderId
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(id, FolderSpan.ALL))

        fun status(
            optedInHistory: Boolean,
            substate: String = "steady",
            includeNoneEstimate: Boolean = true,
        ) = PhotoCollectionStatus(
            contractVersion = 1,
            collection = PhotoCollectionRef.Folder("dev-android-1", id),
            displayName = "PhotoProj",
            state = PhotoCollectionState.ON,
            substate = substate,
            interpretation = FolderInterpretation.MIXED,
            keepOriginals = false,
            counts = PhotoCollectionCounts(scannedTotal = 1L, available = 1L),
            historyEstimates = buildMap {
                if (includeNoneEstimate) {
                    put("none", CollectionRangeEstimate(photos = 0L, covered = !optedInHistory))
                }
                put("30d", CollectionRangeEstimate(photos = 1L, covered = optedInHistory))
            },
            upgradeState = FolderPhotoUpgradeState.SHARED_PHOTO_PATH_ACTIVE,
        )

        // Direct seam checks matching solstone-journal + solstone-linux::is_photo_history_opted_in:
        // 1. Future-only "none".covered = true -> false.
        assertFalse(status(optedInHistory = false).isPhotoHistoryOptedIn())
        // 2. Day-31 ("none".covered = true AND "30d".covered = true) -> false!
        val day31None = PhotoCollectionStatus(
            contractVersion = 1,
            collection = PhotoCollectionRef.Folder("dev-android-1", id),
            displayName = "PhotoProj",
            state = PhotoCollectionState.ON,
            substate = "steady",
            interpretation = FolderInterpretation.MIXED,
            keepOriginals = false,
            counts = PhotoCollectionCounts(scannedTotal = 1L, available = 1L),
            historyEstimates = mapOf(
                "none" to CollectionRangeEstimate(photos = 0L, covered = true),
                "30d" to CollectionRangeEstimate(photos = 1L, covered = true),
            ),
            upgradeState = FolderPhotoUpgradeState.SHARED_PHOTO_PATH_ACTIVE,
        )
        assertFalse(day31None.isPhotoHistoryOptedIn(), "Day-31 none+30d covered must remain false")
        // 3. Narrow custom range (SHARED_PHOTO_PATH_ACTIVE, "none".covered = false, presets false) -> true!
        val narrowCustom = PhotoCollectionStatus(
            contractVersion = 1,
            collection = PhotoCollectionRef.Folder("dev-android-1", id),
            displayName = "PhotoProj",
            state = PhotoCollectionState.ON,
            substate = "steady",
            interpretation = FolderInterpretation.MIXED,
            keepOriginals = false,
            counts = PhotoCollectionCounts(scannedTotal = 1L, available = 1L),
            historyEstimates = mapOf(
                "none" to CollectionRangeEstimate(photos = 0L, covered = false),
                "30d" to CollectionRangeEstimate(photos = 1L, covered = false),
            ),
            upgradeState = FolderPhotoUpgradeState.SHARED_PHOTO_PATH_ACTIVE,
        )
        assertTrue(narrowCustom.isPhotoHistoryOptedIn(), "narrow custom range must be treated as history opted-in")

        // Complete initial walk & full scan (outside.png only).
        val (w0, reqs0) = engine.planPendingPhotoProbes(id)!!
        val res0 = reqs0.map { r ->
            PhotoMetadataProbeResult(r, PhotoEdgeMetadataResult.Extracted(ExtractedPhotoMetadata(format = StillFormat.PNG, width = 1, height = 1)))
        }
        assertTrue(engine.applyPendingPhotoProbesChunk(id, res0, finalChunk = true, walkId = w0.walkId))
        val initScan = engine.nextPhotoFullScanPlan(id, "android")
        assertNotNull(initScan)
        assertTrue(engine.markPhotoFullScanCompleted(id, status(false), plan = initScan))

        // Case 1: range == "none" -> flipping ON holds pkg PNGs AND unread pkg photo in preOptInExcluded
        // BEFORE probes -> 0 probes & 0 scan/changes!
        fs.unreadPhotoPaths = listOf("pkg/unread_none.png")
        assertTrue(engine.setIncludeSoftwarePackages(id, true))
        engine.scanAll()
        val (wNone, reqsNone) = engine.planPendingPhotoProbes(id)!!
        assertTrue(
            reqsNone.none { it.relPath.startsWith("pkg/") },
            "range=none must emit 0 EXIF/header probes for uncovered package PNGs",
        )
        engine.applyPendingPhotoProbesChunk(id, emptyList(), finalChunk = true, walkId = wNone.walkId)
        assertTrue(engine.photoState(id)!!.isPreOptInExcluded("pkg/icon.png"))
        assertTrue(engine.photoState(id)!!.isPreOptInExcluded("pkg/icon2.png"))
        assertTrue(engine.photoState(id)!!.isPreOptInExcluded("pkg/unread_none.png"))
        val changesNone = engine.nextPhotoChanges(id)
        assertTrue(changesNone.flatMap { it.addedOrUpdated }.none { it.relativePath.startsWith("pkg/") })
        fs.unreadPhotoPaths = emptyList()

        // Case 2: range == "30d" persisted across restart via markPhotoStatusReported (lastStatus == null after reload).
        assertTrue(engine.setIncludeSoftwarePackages(id, false))
        engine.scanAll()
        assertTrue(engine.markPhotoStatusReported(id, "authorized", null, status(true)))
        val engine2 = FolderEngine(ledger, fs, clock)
        engine2.setJournalSupportsFolderPhotos(true)
        assertNull(engine2.photoState(id)!!.lastStatus)
        assertTrue(engine2.photoState(id)!!.hasPhotoHistoryOptedIn())

        // Flip ON with partial probe failure + settling photo + unread photo ->
        // uncoveredSoftwarePrefixes stays non-empty AND nextPhotoFullScanPlanOutcome stays NoWork.
        fs.put(SW_TREE, "pkg/icon30a.png", MINIMAL_PNG, oldMs)
        fs.put(SW_TREE, "pkg/icon30b.png", MINIMAL_PNG, oldMs)
        fs.put(SW_TREE, "pkg/settling.png", MINIMAL_PNG, clock.nowMs() - 1_000L)
        fs.unreadPhotoPaths = listOf("pkg/unread_30d.png")
        assertTrue(engine2.setIncludeSoftwarePackages(id, true))
        engine2.scanAll()
        val (w30a, reqs30a) = engine2.planPendingPhotoProbes(id)!!
        val icon1Req = reqs30a.first { it.relPath == "pkg/icon30a.png" }
        val icon2Req = reqs30a.first { it.relPath == "pkg/icon30b.png" }
        val partialResults = listOf(
            PhotoMetadataProbeResult(icon1Req, PhotoEdgeMetadataResult.Extracted(ExtractedPhotoMetadata(format = StillFormat.PNG, width = 1, height = 1))),
            PhotoMetadataProbeResult(icon2Req, PhotoEdgeMetadataResult.Unavailable),
        )
        assertTrue(engine2.applyPendingPhotoProbesChunk(id, partialResults, finalChunk = true, walkId = w30a.walkId))
        assertTrue(engine2.photoState(id)!!.uncoveredSoftwarePrefixes.isNotEmpty())
        assertTrue(engine2.nextPhotoFullScanPlanOutcome(id, "android") is PhotoFullScanPlanOutcome.NoWork)
        assertTrue(engine2.nextPhotoChanges(id).flatMap { it.addedOrUpdated }.none { it.relativePath.startsWith("pkg/") })

        // Even after pkg/icon30b.png succeeds, settling + unread photos still hold uncoveredSoftwarePrefixes!
        engine2.scanAll()
        val (w30b, reqs30b) = engine2.planPendingPhotoProbes(id)!!
        val icon2ReqB = reqs30b.first { it.relPath == "pkg/icon30b.png" }
        assertTrue(
            engine2.applyPendingPhotoProbesChunk(
                id,
                listOf(PhotoMetadataProbeResult(icon2ReqB, PhotoEdgeMetadataResult.Extracted(ExtractedPhotoMetadata(format = StillFormat.PNG, width = 1, height = 1)))),
                finalChunk = true,
                walkId = w30b.walkId,
            ),
        )
        assertTrue(engine2.photoState(id)!!.uncoveredSoftwarePrefixes.isNotEmpty(), "settling/unread photo must hold uncoveredSoftwarePrefixes")
        assertTrue(engine2.nextPhotoFullScanPlanOutcome(id, "android") is PhotoFullScanPlanOutcome.NoWork)

        // Advance past photo settle delay & clear unread -> uncoveredSoftwarePrefixes clears & full scan includes all.
        clock.advanceMs(DEFAULT_PHOTO_SETTLE_MS + 5_000L)
        fs.unreadPhotoPaths = emptyList()
        engine2.scanAll()
        val (w30c, reqs30c) = engine2.planPendingPhotoProbes(id)!!
        val res30c = reqs30c.map { r ->
            PhotoMetadataProbeResult(r, PhotoEdgeMetadataResult.Extracted(ExtractedPhotoMetadata(format = StillFormat.PNG, width = 1, height = 1)))
        }
        assertTrue(engine2.applyPendingPhotoProbesChunk(id, res30c, finalChunk = true, walkId = w30c.walkId))
        assertTrue(engine2.photoState(id)!!.uncoveredSoftwarePrefixes.isEmpty())
        val ready = engine2.nextPhotoFullScanPlanOutcome(id, "android") as PhotoFullScanPlanOutcome.Ready
        val scannedPaths = ready.plan.batches.flatMap { it.candidates }.map { it.relativePath }.toSet()
        assertTrue("pkg/icon30a.png" in scannedPaths)
        assertTrue("pkg/icon30b.png" in scannedPaths)
        assertTrue("pkg/settling.png" in scannedPaths)

        // Stale off-lock photo probe epoch discarded after ON -> OFF flip, then OFF walk removes pkg/* items.
        fs.put(SW_TREE, "pkg/icon3.png", MINIMAL_PNG, clock.nowMs() - 60_000L)
        engine2.scanAll()
        val (staleWalk, staleReqs) = engine2.planPendingPhotoProbes(id)!!
        val icon3Req = staleReqs.first { it.relPath == "pkg/icon3.png" }
        assertTrue(engine2.setIncludeSoftwarePackages(id, false))
        val staleRes = listOf(
            PhotoMetadataProbeResult(icon3Req, PhotoEdgeMetadataResult.Extracted(ExtractedPhotoMetadata(format = StillFormat.PNG, width = 1, height = 1))),
        )
        assertFalse(
            engine2.applyPendingPhotoProbesChunk(
                folderId = id,
                probes = staleRes,
                finalChunk = true,
                walkId = staleWalk.walkId,
                expectedEpoch = staleWalk.authEpoch,
            ),
            "stale photo probe chunk from before ON->OFF must be discarded",
        )
        assertTrue(engine2.photoState(id)!!.items.values.none { it.relPath == "pkg/icon3.png" })

        engine2.scanAll()
        assertTrue(engine2.photoState(id)!!.items.values.none { it.relPath.startsWith("pkg/") })
        val (offWalk, _) = engine2.planPendingPhotoProbes(id)!!
        engine2.applyPendingPhotoProbesChunk(id, emptyList(), finalChunk = true, walkId = offWalk.walkId)
        assertTrue(engine2.photoState(id)!!.items.values.none { it.relPath.startsWith("pkg/") })

        // substate == "choose" persisted across restart via awaiting_initial_range treats uncovered package photos as history-eligible.
        assertTrue(engine2.markPhotoStatusReported(id, "authorized", null, status(optedInHistory = false, substate = "choose")))
        val engine3 = FolderEngine(ledger, fs, clock)
        engine3.setJournalSupportsFolderPhotos(true)
        assertNull(engine3.photoState(id)!!.lastStatus)
        assertTrue(engine3.photoState(id)!!.isAwaitingInitialRange())
        fs.put(SW_TREE, "pkg/choose_icon.png", MINIMAL_PNG, oldMs)
        assertTrue(engine3.setIncludeSoftwarePackages(id, true))
        engine3.scanAll()
        val (chooseWalk, chooseReqs) = engine3.planPendingPhotoProbes(id)!!
        assertTrue(chooseReqs.any { it.relPath == "pkg/choose_icon.png" }, "substate=choose must probe uncovered package photos")
        assertFalse(engine3.photoState(id)!!.isPreOptInExcluded("pkg/choose_icon.png"))
        engine3.applyPendingPhotoProbesChunk(
            id,
            chooseReqs.map { r -> PhotoMetadataProbeResult(r, PhotoEdgeMetadataResult.Extracted(ExtractedPhotoMetadata(format = StillFormat.PNG, width = 1, height = 1))) },
            finalChunk = true,
            walkId = chooseWalk.walkId,
        )

        // Photo lifecycle resets (setKinds off/on, scanOlderPhotos) clear stale uncoveredSoftwarePrefixes.
        assertTrue(engine3.setIncludeSoftwarePackages(id, false))
        engine3.scanAll()
        assertTrue(engine3.setIncludeSoftwarePackages(id, true))
        assertTrue(engine3.photoState(id)!!.uncoveredSoftwarePrefixes.isNotEmpty())
        assertTrue(engine3.setKinds(id, FolderKinds(photos = false)))
        assertTrue(engine3.photoState(id)!!.uncoveredSoftwarePrefixes.isEmpty())
        assertTrue(engine3.setKinds(id, FolderKinds(photos = true)))
        assertTrue(engine3.setIncludeSoftwarePackages(id, false))
        engine3.scanAll()
        assertTrue(engine3.setIncludeSoftwarePackages(id, true))
        assertTrue(engine3.photoState(id)!!.uncoveredSoftwarePrefixes.isNotEmpty())
        assertTrue(engine3.scanOlderPhotos(id))
        assertTrue(engine3.photoState(id)!!.uncoveredSoftwarePrefixes.isEmpty())
    }

    @Test
    fun offlineConfirmUnlockHistoryAndOptInWhileOffPhotoFlows() {
        val ledger = swTempLedger()
        val clock = SwTestClock(1_795_689_610_000L)
        val oldMs = clock.nowMs() - 10L * DAY_MS
        val fs = SwTestFs()

        populateBoardsPkg(fs, SW_TREE, "pkg", oldMs)
        fs.put(SW_TREE, "pkg/icon.png", MINIMAL_PNG, oldMs)
        fs.put(SW_TREE, "outside.png", MINIMAL_PNG, oldMs)

        // Case A: Offline confirmFolder -> flip ON before initial photo scan reaches journal ->
        // pkg/icon.png is probed (NOT trapped in preOptInExcluded).
        val engine = FolderEngine(ledger, fs, clock)
        engine.setJournalSupportsFolderPhotos(true)
        val id = (engine.beginSetup(SW_TREE, "OfflineProj", "OfflineProj", "/storage/emulated/0/OfflineProj") as BeginSetupResult.Started).folderId
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(id, FolderSpan.ALL))
        assertTrue(engine.setIncludeSoftwarePackages(id, true))
        engine.scanAll()
        val (wA, reqsA) = engine.planPendingPhotoProbes(id)!!
        assertTrue(reqsA.any { it.relPath == "pkg/icon.png" }, "offline confirmFolder -> flip ON must probe pkg/icon.png")
        assertFalse(engine.photoState(id)!!.isPreOptInExcluded("pkg/icon.png"))
        engine.applyPendingPhotoProbesChunk(
            id,
            reqsA.map { r -> PhotoMetadataProbeResult(r, PhotoEdgeMetadataResult.Extracted(ExtractedPhotoMetadata(format = StillFormat.PNG, width = 1, height = 1))) },
            finalChunk = true,
            walkId = wA.walkId,
        )

        // Case B: Existing folder opts into folder photos prospectively while OFF -> flip ON ->
        // pkg/icon.png is held out in preOptInExcluded with 0 probes!
        val ledgerB = swTempLedger()
        val engineB = FolderEngine(ledgerB, fs, clock)
        val idB = (engineB.beginSetup(SW_TREE, "OptInProj", "OptInProj", "/storage/emulated/0/OptInProj") as BeginSetupResult.Started).folderId
        assertEquals(ConfirmResult.Ok, engineB.confirmFolder(idB, FolderSpan.ALL))
        engineB.setJournalSupportsFolderPhotos(true)
        assertTrue(engineB.optInFolderPhotos(idB))
        assertTrue(engineB.setIncludeSoftwarePackages(idB, true))
        engineB.scanAll()
        val (wB, reqsB) = engineB.planPendingPhotoProbes(idB)!!
        assertTrue(reqsB.none { it.relPath.startsWith("pkg/") }, "prospective optInFolderPhotos while OFF -> flip ON must emit 0 probes for pkg/")
        engineB.applyPendingPhotoProbesChunk(idB, emptyList(), finalChunk = true, walkId = wB.walkId)
        assertTrue(engineB.photoState(idB)!!.isPreOptInExcluded("pkg/icon.png"))

        // Offline unlockPhotoHistory(30d) after flipping OFF -> flip ON -> probes pkg/icon.png!
        assertTrue(engineB.setIncludeSoftwarePackages(idB, false))
        engineB.scanAll()
        assertTrue(engineB.unlockPhotoHistory(idB, RangeSpec.days30()))
        assertTrue(engineB.setIncludeSoftwarePackages(idB, true))
        engineB.scanAll()
        val (wC, reqsC) = engineB.planPendingPhotoProbes(idB)!!
        assertTrue(reqsC.any { it.relPath == "pkg/icon.png" }, "offline unlockPhotoHistory(30d) -> flip ON must probe pkg/icon.png")
        assertFalse(engineB.photoState(idB)!!.isPreOptInExcluded("pkg/icon.png"))
        engineB.applyPendingPhotoProbesChunk(
            idB,
            reqsC.map { r -> PhotoMetadataProbeResult(r, PhotoEdgeMetadataResult.Extracted(ExtractedPhotoMetadata(format = StillFormat.PNG, width = 1, height = 1))) },
            finalChunk = true,
            walkId = wC.walkId,
        )
    }

    @Test
    fun preservedTier2PackageWithBlockedSubdirNeverLeaksFilesOrPhotos() {
        val ledger = swTempLedger()
        val clock = SwTestClock(1_795_689_610_000L)
        val t = clock.nowMs() - 600_000L
        val fs = SwTestFs()

        populateSdk(fs, SW_TREE, "sdk", t)
        fs.put(SW_TREE, "sdk/include/diagram.png", MINIMAL_PNG, t)
        fs.putText(SW_TREE, "owner.md", "# owner\n", t)

        val engine = FolderEngine(ledger, fs, clock)
        engine.setJournalSupportsFolderPhotos(true)
        val id = (engine.beginSetup(SW_TREE, "BlockedSdk", "BlockedSdk", "/storage/emulated/0/BlockedSdk") as BeginSetupResult.Started).folderId

        // Start ON so sdk/bin/tool0 is delivered, then flip OFF so sdk is retired & excluded.
        assertTrue(engine.setIncludeSoftwarePackages(id, true))
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(id, FolderSpan.ALL))
        clock.advanceMs(600_000L)
        drainDeliveries(engine)
        assertTrue(engine.setIncludeSoftwarePackages(id, false))
        engine.scanAll()
        assertEquals(listOf("sdk"), engine.summaries(appPaused = false).single().excludedPackages)

        // Add a brand-new readable file inside sdk/include/ and mark sdk/lib unreachable so Stage 2
        // drops "sdk" while scanOne preserves "sdk" from folder.excludedPackages.
        fs.putText(SW_TREE, "sdk/include/new_header.h", "// new\n", t + 10_000L)
        fs.unreachablePrefixes = setOf("sdk/lib")
        engine.scanAll()
        clock.advanceMs(600_000L)

        assertEquals(listOf("sdk"), engine.summaries(appPaused = false).single().excludedPackages)
        assertTrue(
            drainDeliveries(engine).flatMap { it.events }.none { it.relPath.startsWith("sdk/") },
            "readable sibling files under preserved sdk must never leak into deliveries",
        )
        val planned = engine.planPendingPhotoProbes(id)
        if (planned != null) {
            assertTrue(
                planned.second.none { it.relPath.startsWith("sdk/") },
                "readable images under preserved sdk must never leak into photo probes",
            )
        }
    }

    @Test
    fun activeConfirmHoldsPreSpanRegrantIgnoresRetiredAndMidUploadOffHaltsDelivery() {
        val ledger = swTempLedger()
        val clock = SwTestClock(1_795_689_610_000L)
        val veryOldMs = clock.nowMs() - 250L * DAY_MS
        val recentMs = clock.nowMs() - 5L * DAY_MS
        val fs = SwTestFs()

        fs.putText(SW_TREE, "owner.md", "# owner\n", recentMs)
        populateBoardsPkg(fs, SW_TREE, "pkg", recentMs)
        fs.putText(SW_TREE, "pkg/ancient.md", "# 250d old\n", veryOldMs)
        fs.putText(SW_TREE, "pkg/recent.md", "# recent\n", recentMs)

        val engine = FolderEngine(ledger, fs, clock)
        val id = (engine.beginSetup(SW_TREE, "ActiveSpan", "ActiveSpan", "/storage/emulated/0/ActiveSpan") as BeginSetupResult.Started).folderId
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(id, FolderSpan.LAST_30_DAYS))
        clock.advanceMs(600_000L)
        drainDeliveries(engine)

        // 1. Active-folder confirmFolder ("bring in older files" to LAST_6_MONTHS) while softwareSpanPrefixes
        // is non-empty MUST hold out pkg/ancient.md (250d old < 6m) so the next scanOne never ingests it.
        assertTrue(engine.setIncludeSoftwarePackages(id, true))
        assertEquals(listOf("pkg"), softwareSpanPrefixesJson(ledger))
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(id, FolderSpan.LAST_6_MONTHS))
        assertTrue(softwareSpanPrefixesJson(ledger).isEmpty())
        engine.scanAll()
        clock.advanceMs(600_000L)
        val afterWiden = drainDeliveries(engine).flatMap { it.events }
        assertTrue(afterWiden.none { it.relPath == "pkg/ancient.md" }, "active-folder confirmFolder must hold out pre-span uncovered package files")
        assertTrue(afterWiden.any { it.relPath == "pkg/recent.md" })

        // 2. Mid-upload OFF guard: queue a new pkg file, pull delivery while ON, then flip OFF before upload ->
        // isStillWaiting returns false and nextDelivery skips the rechecking folder.
        fs.putText(SW_TREE, "pkg/mid_upload.md", "# mid\n", clock.nowMs() - 10_000L)
        engine.scanAll()
        clock.advanceMs(600_000L)
        val inFlight = engine.nextDelivery(appPaused = false)
        assertNotNull(inFlight)
        assertTrue(engine.isStillWaiting(inFlight))
        assertTrue(engine.setIncludeSoftwarePackages(id, false))
        assertFalse(engine.isStillWaiting(inFlight), "turning OFF mid-upload must invalidate in-flight delivery")
        assertNull(engine.nextDelivery(appPaused = false), "rechecking folder must not serve further chunks before scan")
        engine.scanAll()
        assertNull(engine.nextDelivery(appPaused = false), "OFF scan must retire pending package events")

        // 3. hasMovedTo / regrantAccess: even when retired excludedSoftwarePackage entries outnumber owner
        // files (1 owner vs 5+ retired pkg files), regranting a moved tree succeeds while OFF!
        val movedTree = "content://com.android.externalstorage.documents/tree/primary%3AProjMoved"
        fs.putText(movedTree, "owner.md", "# owner\n", recentMs)
        populateBoardsPkg(fs, movedTree, "pkg", recentMs)
        assertTrue(
            engine.regrantAccess(id, movedTree, "ProjMoved", "ProjMoved", "primary:ProjMoved"),
            "hasMovedTo must ignore retired excludedSoftwarePackage entries while software packages are OFF",
        )
    }

    @Test
    fun confirmAndPreviewEarlyYieldPreserveRecheckingGuard() {
        val ledger = swTempLedger()
        val clock = SwTestClock(1_795_689_610_000L)
        val recentMs = clock.nowMs() - 5L * DAY_MS
        val fs = SwTestFs()

        fs.putText(SW_TREE, "a_owner.md", "# a\n", recentMs)
        fs.putText(SW_TREE, "b_owner.md", "# b\n", recentMs)
        fs.putText(SW_TREE, "c_old.md", "# c\n", clock.nowMs() - 60L * DAY_MS)
        fs.putText(SW_TREE, "d_old.md", "# d\n", clock.nowMs() - 60L * DAY_MS)
        populateBoardsPkg(fs, SW_TREE, "pkg", recentMs)
        fs.putText(SW_TREE, "pkg/extra.md", "# extra\n", recentMs)

        val engine = FolderEngine(ledger, fs, clock)
        val id = (engine.beginSetup(SW_TREE, "EarlyYield", "EarlyYield", "/storage/emulated/0/EarlyYield") as BeginSetupResult.Started).folderId

        // 1. SETTING_UP previewFolderWithItems early yield must keep softwarePackagesRechecking == true.
        assertTrue(engine.setIncludeSoftwarePackages(id, true))
        assertTrue(engine.setIncludeSoftwarePackages(id, false))
        assertTrue(engine.summaries(appPaused = false).single().softwarePackagesRechecking)
        var yieldPreview = false
        fs.onReadBytes = { yieldPreview = true }
        engine.calledAway = { CalledAway(choice = yieldPreview, stopping = yieldPreview) }
        assertNull(engine.previewFolderWithItems(id, FolderSpan.LAST_30_DAYS))
        assertTrue(yieldPreview, "previewFolderWithItems must have entered file loop before yielding")
        assertTrue(
            engine.summaries(appPaused = false).single().softwarePackagesRechecking,
            "mid-loop preview yield must keep softwarePackagesRechecking armed",
        )
        fs.onReadBytes = null
        engine.calledAway = { CalledAway() }
        val completedPreview = engine.previewFolderWithItems(id, FolderSpan.LAST_30_DAYS)
        assertNotNull(completedPreview)
        assertFalse(engine.summaries(appPaused = false).single().softwarePackagesRechecking)

        // 2. Active confirmFolder early yield after OFF toggle must keep softwarePackagesRechecking == true
        // so unretired package pending events cannot leak through nextDelivery before confirm commits.
        assertTrue(engine.setIncludeSoftwarePackages(id, true))
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(id, FolderSpan.LAST_30_DAYS))
        clock.advanceMs(600_000L)
        drainDeliveries(engine)

        fs.putText(SW_TREE, "pkg/pending_pkg.md", "# pending\n", clock.nowMs() - 10_000L)
        engine.scanAll()
        clock.advanceMs(600_000L)
        assertNotNull(engine.nextDelivery(appPaused = false))
        assertTrue(engine.setIncludeSoftwarePackages(id, false))
        assertNull(engine.nextDelivery(appPaused = false))

        var yieldConfirm = false
        fs.onReadBytes = { yieldConfirm = true }
        engine.calledAway = { CalledAway(choice = yieldConfirm, stopping = yieldConfirm) }
        assertEquals(ConfirmResult.Stopped, engine.confirmFolder(id, FolderSpan.LAST_6_MONTHS))
        assertTrue(yieldConfirm, "confirmFolder must have entered file loop before yielding")
        assertTrue(
            engine.summaries(appPaused = false).single().softwarePackagesRechecking,
            "mid-loop confirmFolder yield must keep softwarePackagesRechecking armed",
        )
        assertNull(
            engine.nextDelivery(appPaused = false),
            "mid-loop confirmFolder yield must keep delivery blocked while package pending events are unretired",
        )

        fs.onReadBytes = null
        engine.calledAway = { CalledAway() }
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(id, FolderSpan.LAST_6_MONTHS))
        assertFalse(engine.summaries(appPaused = false).single().softwarePackagesRechecking)
        assertEquals(listOf("pkg"), engine.summaries(appPaused = false).single().excludedPackages)
        val afterConfirm = drainDeliveries(engine).flatMap { it.events }
        assertTrue(afterConfirm.none { it.relPath.startsWith("pkg/") }, "OFF confirmFolder must retire pending package events")
        assertTrue(afterConfirm.any { it.relPath == "c_old.md" })
    }

    @Test
    fun photoRecheckingGatesCutShortOffRetirementAndConfirmPlaceholderProtection() {
        val ledger = swTempLedger()
        val clock = SwTestClock(1_795_689_610_000L)
        val recentMs = clock.nowMs() - 5L * DAY_MS
        val fs = SwTestFs()

        fs.putText(SW_TREE, "a_owner.md", "# a\n", recentMs)
        fs.putText(SW_TREE, "b_owner.md", "# b\n", recentMs)
        populateBoardsPkg(fs, SW_TREE, "pkg", recentMs)
        fs.put(SW_TREE, "pkg/icon.png", MINIMAL_PNG, recentMs)
        fs.put(SW_TREE, "owner.png", MINIMAL_PNG, recentMs)

        val engine = FolderEngine(ledger, fs, clock)
        engine.setJournalSupportsFolderPhotos(true)
        val id = (engine.beginSetup(SW_TREE, "PhotoGate", "PhotoGate", "/storage/emulated/0/PhotoGate") as BeginSetupResult.Started).folderId
        assertTrue(engine.setIncludeSoftwarePackages(id, true))
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(id, FolderSpan.LAST_30_DAYS))
        clock.advanceMs(600_000L)
        drainDeliveries(engine)
        engine.scanAll()

        // Probe & sync pkg/icon.png and owner.png on shared photo path + record a pendingWanted lease for pkg/icon.png.
        val (w1, reqs1) = engine.planPendingPhotoProbes(id)!!
        val res1 = reqs1.map { r ->
            PhotoMetadataProbeResult(
                r,
                PhotoEdgeMetadataResult.Extracted(ExtractedPhotoMetadata(format = StillFormat.PNG, width = 1, height = 1)),
            )
        }
        assertTrue(engine.applyPendingPhotoProbesChunk(id, res1, finalChunk = true, walkId = w1.walkId))
        val plan = engine.nextPhotoFullScanPlan(id, "Pixel", consumeActivation = true)
        assertNotNull(plan)
        val activeStatus = PhotoCollectionStatus(
            contractVersion = 1,
            collection = PhotoCollectionRef.Folder("dev-android-1", id),
            displayName = "PhotoGate",
            state = PhotoCollectionState.ON,
            substate = "steady",
            interpretation = FolderInterpretation.MIXED,
            keepOriginals = false,
            counts = PhotoCollectionCounts(scannedTotal = 2L, available = 2L),
            historyEstimates = mapOf(
                "none" to CollectionRangeEstimate(photos = 0L, covered = false),
                "30d" to CollectionRangeEstimate(photos = 2L, covered = true),
            ),
            upgradeState = FolderPhotoUpgradeState.SHARED_PHOTO_PATH_ACTIVE,
        )
        assertTrue(engine.markPhotoFullScanCompleted(id, activeStatus, plan = plan))
        val cfgPlan = engine.nextPhotoConfigurePlan(id, appPaused = false)
        if (cfgPlan != null) {
            assertTrue(engine.markPhotoConfigureApplied(id, activeStatus, plan = cfgPlan))
        }
        val iconItem = engine.photoState(id)!!.items.values.single { it.relPath == "pkg/icon.png" }
        val lease = CollectionWantedItem(
            candidateId = iconItem.candidateId,
            submitterLocalId = iconItem.candidateId,
            wantedRevision = "wrev-1",
            selectionRevision = "sel-1",
            deliveryMode = PhotoDeliveryMode.PREVIEW_512,
            maxBytes = 262_144L,
            reasonKind = "keep",
            canReportGone = true,
        )
        assertTrue(
            engine.recordPhotoWanted(
                folderId = id,
                collection = PhotoCollectionRef.Folder("dev-android-1", id),
                wanted = listOf(lease),
            ),
        )
        assertNotNull(engine.photoWantedPrepContext(id, appPaused = false))

        // 1. Flip OFF: while softwarePackagesRechecking is active, ALL ordinary + photo sync gates must block!
        fs.putText(SW_TREE, "pkg/pending_check.md", "# pending\n", clock.nowMs() - 60_000L)
        engine.scanAll()
        clock.advanceMs(600_000L)
        assertTrue(engine.hasReadyDelivery(appPaused = false))
        assertTrue(engine.setIncludeSoftwarePackages(id, false))
        val epochWhileRechecking = engine.photoAuthEpoch(id)
        assertFalse(engine.hasReadyDelivery(appPaused = false))
        assertFalse(engine.isPhotoPassAuthorized(id, epochWhileRechecking, appPaused = false, requireScanMetadata = true))
        assertFalse(engine.isPhotoPassAuthorized(id, epochWhileRechecking, appPaused = false, requirePixelDelivery = true))
        assertFalse(engine.canPollPhotoWanted(id, appPaused = false))
        assertNull(engine.photoWantedPrepContext(id, appPaused = false))
        assertTrue(engine.nextPhotoChanges(id, appPaused = false).isEmpty())
        assertEquals(PhotoFullScanPlanOutcome.NoWork, engine.nextPhotoFullScanPlanOutcome(id, "Pixel"))
        assertFalse(engine.hasPendingPhotoSyncWork(appPaused = false))

        // 1b. A single background (manual=false) WalkOutcome.Unreadable during OFF recheck MUST surface
        // FolderAttention.UNREADABLE immediately (not drop softwarePackagesRechecking with attention=null).
        fs.walkOverride = WalkOutcome.Unreadable
        engine.scanAll()
        fs.walkOverride = null
        val summaryAfterUnreadable = engine.summaries(appPaused = false).single()
        assertFalse(summaryAfterUnreadable.softwarePackagesRechecking)
        assertEquals(FolderAttention.UNREADABLE, summaryAfterUnreadable.attention)
        assertFalse(engine.hasReadyDelivery(appPaused = false))
        assertNull(engine.nextDelivery(appPaused = false))
        assertFalse(engine.canPollPhotoWanted(id, appPaused = false))
        val epochAfterUnreadable = engine.photoAuthEpoch(id)
        assertFalse(engine.isPhotoPassAuthorized(id, epochAfterUnreadable, appPaused = false, requireScanMetadata = true))
        assertFalse(engine.isPhotoPassAuthorized(id, epochAfterUnreadable, appPaused = false, requirePixelDelivery = true))
        assertFalse(engine.photoWantedPrepContext(id, appPaused = false)!!.folderHealthy)
        assertTrue(engine.nextPhotoChanges(id, appPaused = false).isEmpty())

        // 2. Cut-short OFF scanOne (yields inside remainingNew on new outside files) MUST still retire
        // pkg/icon.png from ps.items and ps.pendingWanted immediately even though recordPhotoWalk is skipped,
        // AND invalidate any pendingPhotoWalks snapshot containing a newly discovered package photo!
        fs.putText(SW_TREE, "c_new.md", "# c\n", clock.nowMs() - 60_000L)
        fs.putText(SW_TREE, "d_new.md", "# d\n", clock.nowMs() - 60_000L)
        var cutTriggered = false
        fs.onReadBytes = { cutTriggered = true }
        engine.calledAway = { CalledAway(choice = cutTriggered, stopping = false) }
        engine.scanAll()
        assertTrue(cutTriggered, "scanOne must have yielded mid-loop")
        fs.onReadBytes = null
        engine.calledAway = { CalledAway() }
        val snapAfterCutShort = engine.photoState(id)!!
        assertTrue(
            snapAfterCutShort.items.values.none { it.relPath.startsWith("pkg/") },
            "cut-short OFF scanOne must retire package photos immediately",
        )
        assertTrue(
            snapAfterCutShort.pendingWanted.isEmpty(),
            "cut-short OFF scanOne must retire package pendingWanted leases immediately",
        )

        // 2b. Newly unpacked package whose photo is sitting in pendingPhotoWalks (not yet in ps.items):
        // cut-short OFF scanOne must invalidate that pendingPhotoWalks snapshot so stale probes cannot commit!
        fs.putText(SW_TREE, "newpkg/boards.txt", "b", recentMs)
        fs.put(SW_TREE, "newpkg/unprobed.png", MINIMAL_PNG, recentMs)
        engine.scanAll()
        assertNotNull(engine.planPendingPhotoProbes(id))
        // Now finish unpacking newpkg into a real Tier-2 boards package and run a cut-short OFF scan.
        populateBoardsPkg(fs, SW_TREE, "newpkg", recentMs)
        fs.putText(SW_TREE, "e_new.md", "# e\n", clock.nowMs() - 60_000L)
        fs.putText(SW_TREE, "f_new.md", "# f\n", clock.nowMs() - 60_000L)
        var cut2 = false
        fs.onReadBytes = { cut2 = true }
        engine.calledAway = { CalledAway(choice = cut2, stopping = false) }
        engine.scanAll()
        assertTrue(cut2)
        fs.onReadBytes = null
        engine.calledAway = { CalledAway() }
        assertNull(
            engine.planPendingPhotoProbes(id),
            "cut-short OFF scanOne must invalidate pendingPhotoWalks holding newly excluded package photos",
        )

        // 3. Retired delivered file appearing as a cloud photoPlaceholder during confirmFolder(ON) with
        // walk.complete == true must NOT be deleted by staleRetired!
        fs.put(SW_TREE, "pkg/cloud_still.png", MINIMAL_PNG, recentMs)
        assertTrue(engine.setIncludeSoftwarePackages(id, true))
        engine.scanAll()
        clock.advanceMs(600_000L)
        drainDeliveries(engine)
        assertTrue(engine.setIncludeSoftwarePackages(id, false))
        engine.scanAll()
        // Move pkg/cloud_still.png into photoPlaceholders (walk.complete stays true!).
        fs.photoPlaceholderPaths = setOf("pkg/cloud_still.png")
        assertTrue(engine.setIncludeSoftwarePackages(id, true))
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(id, FolderSpan.LAST_6_MONTHS))
        val ledgerText = ledger.readText()
        assertTrue(
            ledgerText.contains("\"pkg/cloud_still.png\""),
            "confirmFolder staleRetired must not delete a retired delivered file sitting in photoPlaceholders",
        )
        fs.photoPlaceholderPaths = emptySet()
    }
}
