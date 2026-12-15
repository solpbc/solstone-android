// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.folders

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PhotoFolderStateIndexingTest {
    private fun walked(
        relPath: String,
        docId: String?,
        size: Long = 1000L,
        mtime: Long = 10_000L,
    ): WalkedPhotoFile = WalkedPhotoFile(
        relPath = relPath,
        documentId = docId,
        sizeBytes = size,
        mtimeMs = mtime,
        resident = true,
        isPlaceholder = false,
        isScreenshot = false,
        extension = "jpg",
    )

    private fun extractedProbe(req: PhotoMetadataProbeRequest): PhotoMetadataProbeResult =
        PhotoMetadataProbeResult(
            request = req,
            outcome = PhotoEdgeMetadataResult.Extracted(
                metadata = ExtractedPhotoMetadata(
                    format = StillFormat.JPEG,
                    width = 1000,
                    height = 800,
                ),
                mediaLocationAccessHeld = true,
            ),
        )

    @Test
    fun intraLoopRenamePlusPathReuseAndChainedRenamesPreserveEveryTrackedItem() {
        val state = PhotoFolderState()
        val initialFiles = listOf(
            walked("A.jpg", "doc1", size = 1001L, mtime = 1001L),
            walked("B.jpg", "doc2", size = 1002L, mtime = 1002L),
        )
        val initialProbes = state.planMetadataProbes(initialFiles, initialFiles, allowRemote = false).map(::extractedProbe)
        assertTrue(state.applyWalkAndProbes("tree://1", null, initialFiles, initialFiles, initialProbes, completeListing = true, allowRemote = false))
        assertEquals(2, state.items.size)
        val cid1 = state.items.values.first { it.documentId == "doc1" }.candidateId
        val cid2 = state.items.values.first { it.documentId == "doc2" }.candidateId

        // Chained rename B(doc2) -> C(doc2), A(doc1) -> B(doc1), plus brand-new A(doc3), ordered [C, B, A].
        val nextFiles = listOf(
            walked("C.jpg", "doc2", size = 1002L, mtime = 1002L),
            walked("B.jpg", "doc1", size = 1001L, mtime = 1001L),
            walked("A.jpg", "doc3", size = 1003L, mtime = 1003L),
        )
        val nextProbes = state.planMetadataProbes(nextFiles, nextFiles, allowRemote = false).map(::extractedProbe)
        assertTrue("A.jpg" in nextProbes.map { it.request.relPath })
        assertTrue(state.applyWalkAndProbes("tree://1", null, nextFiles, nextFiles, nextProbes, completeListing = true, allowRemote = false))

        assertEquals(3, state.items.size)
        assertEquals("C.jpg", state.items[cid2]!!.relPath)
        assertEquals("doc2", state.items[cid2]!!.documentId)
        assertEquals("B.jpg", state.items[cid1]!!.relPath)
        assertEquals("doc1", state.items[cid1]!!.documentId)
        val newItem = state.items.values.first { it.documentId == "doc3" }
        assertEquals("A.jpg", newItem.relPath)
        assertTrue(state.pendingRemovedIds.isEmpty())
    }

    @Test
    fun intraLoopRemovalsUnindexItemsAndRecordPendingRemovalWhenSynced() {
        val state = PhotoFolderState()
        val initial = listOf(
            walked("excl.jpg", "docE", size = 1000L, mtime = 1000L),
            walked("bad.jpg", "docB", size = 2000L, mtime = 2000L),
        )
        val initProbes = state.planMetadataProbes(initial, initial, allowRemote = false).map(::extractedProbe)
        state.applyWalkAndProbes("tree://1", null, initial, initial, initProbes, completeListing = true, allowRemote = false)
        val badItem = state.items.values.first { it.relPath == "bad.jpg" }
        badItem.syncedRevision = badItem.revision

        val changedFiles = listOf(
            walked("excl.jpg", "docE", size = 1005L, mtime = 1005L),
            walked("bad.jpg", "docB", size = 2005L, mtime = 2005L),
        )
        val reqs = state.planMetadataProbes(changedFiles, changedFiles, allowRemote = false)
        val outcomes = reqs.map { req ->
            PhotoMetadataProbeResult(
                request = req,
                outcome = if (req.relPath == "excl.jpg") PhotoEdgeMetadataResult.Excluded else PhotoEdgeMetadataResult.NotSupportedStill,
            )
        }
        assertTrue(state.applyWalkAndProbes("tree://1", null, changedFiles, changedFiles, outcomes, completeListing = true, allowRemote = false))
        assertTrue(state.items.isEmpty())
        assertTrue(badItem.candidateId in state.pendingRemovedIds)
    }

    @Test
    fun preOptInDocumentIdRenameAndLargeScaleWalkPreserveExactParity() {
        val n = 4_000
        val state = PhotoFolderState()
        // Half absent pre-opt-in entries (to exercise reconcilePreOptInRenames Pass 1) and half live.
        for (i in 0 until n) {
            state.preOptInExcluded.add(
                PreOptInEntry(
                    relPath = if (i % 2 == 0) "old_$i.jpg" else "absent_$i.jpg",
                    documentId = "pre_doc_$i",
                    sizeBytes = 5000L + i,
                    modifiedMs = 50_000L + i,
                ),
            )
        }
        val files = ArrayList<WalkedPhotoFile>(n * 2)
        for (i in 0 until n) {
            files.add(walked("tracked_$i.jpg", "trk_doc_$i", size = 10_000L + i, mtime = 10_000L + i))
            if (i % 2 == 0) {
                files.add(walked("old_$i.jpg", "pre_doc_$i", size = 5000L + i, mtime = 50_000L + i))
            }
        }
        // Add one renamed pre-opt-in file matching an absent entry's documentId.
        files.add(walked("renamed_pre_1.jpg", "pre_doc_1", size = 5001L, mtime = 50_001L))

        val initProbes = state.planMetadataProbes(files, files, allowRemote = false).map(::extractedProbe)
        assertEquals(n, initProbes.size)
        assertTrue(state.applyWalkAndProbes("tree://scale", null, files, files, initProbes, completeListing = true, allowRemote = false))
        assertEquals(n, state.items.size)
        assertTrue(state.isPreOptInExcluded("renamed_pre_1.jpg"))
        assertFalse(state.items.values.any { it.relPath == "renamed_pre_1.jpg" })

        val steadyProbes = state.planMetadataProbes(files, files, allowRemote = false)
        assertTrue(steadyProbes.isEmpty())
        assertFalse(state.applyWalkAndProbes("tree://scale", null, files, files, emptyList(), completeListing = true, allowRemote = false))
    }
}
