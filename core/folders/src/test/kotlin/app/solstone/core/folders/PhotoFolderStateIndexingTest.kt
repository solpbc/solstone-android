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
        // Half the held-out photos are gone and half are still there.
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

    /**
     * Files by name and lasting id. With 0 the provider has none and uses the path. All have one size and
     * time, except a big one and a later one.
     */
    private fun look(vararg files: Pair<String, Int>): List<WalkedPhotoFile> = files.map { (name, id) ->
        walked(
            name,
            if (id == 0) "primary:Trip/$name" else "doc$id",
            size = if (name == "big.jpg") 60L else 20L,
            mtime = if (name == "later.jpg") 20_000L else 10_000L,
        ).copy(extension = extensionLower(name))
    }

    /** The same files, with another one saved at [name]. */
    private fun List<WalkedPhotoFile>.replaced(name: String): List<WalkedPhotoFile> =
        map { if (it.relPath == name) it.copy(mtimeMs = 20_000L) else it }

    private fun heldOut(vararg files: Pair<String, Int>) = PhotoFolderState().apply {
        optInExistingFolder(look(*files).map { PreOptInEntry(it.relPath, it.documentId, it.sizeBytes, it.mtimeMs) })
    }

    /** The photos a look finds new. */
    private fun PhotoFolderState.follow(walked: List<WalkedPhotoFile>, complete: Boolean): List<String> =
        planMetadataProbes(walked, walked, allowRemote = false, completeListing = complete).map { it.relPath }

    private fun PhotoFolderState.held() =
        preOptInExcluded.map { it.relPath }.distinct().filter { isPreOptInExcluded(it) }.sorted()

    @Test
    fun aHeldOutPhotoIsFollowedAndItsNameFreedOnlyWhenThatIsCertain() {
        // What a look finds after a.jpg with id 1 was held out, whether it saw everything, and what is
        // held out after it.
        val cases = listOf(
            Triple(look("a.jpg" to 1), true, listOf("a.jpg")),
            Triple(look("b.jpg" to 1), true, listOf("b.jpg")),
            Triple(look("b.jpg" to 1, "a.jpg" to 2), true, listOf("b.jpg")),
            // Edited, and saved as a new file beside a really new one.
            Triple(look("a.jpg" to 2, "later.jpg" to 3), true, listOf("a.jpg")),
            // The original kept beside its edit, under a name that isn't a photo's.
            Triple(look("a.jpg_original" to 1, "a.jpg" to 2), true, listOf("a.jpg", "a.jpg_original")),
            Triple(look("a.jpg" to 1, "b.jpg" to 1), true, listOf("a.jpg", "b.jpg")),
            // Nothing says which is which.
            Triple(look("b.jpg" to 1, "a.jpg" to 0), true, listOf("a.jpg", "b.jpg")),
            Triple(look("b.jpg" to 0, "a.jpg" to 2), true, listOf("a.jpg", "b.jpg")),
            Triple(look("b.jpg" to 0), true, listOf("b.jpg")),
            Triple(look("b.jpg" to 0), false, listOf("a.jpg", "b.jpg")),
            Triple(look(), false, listOf("a.jpg")),
            Triple(look(), true, emptyList<String>()),
            // An id doesn't always last through a rename.
            Triple(look("b.jpg" to 2), true, listOf("b.jpg")),
            Triple(look("later.jpg" to 2), true, emptyList<String>()),
        )
        for ((walked, complete, expected) in cases) {
            val state = heldOut("a.jpg" to 1)
            state.follow(walked, complete = false)
            state.follow(walked, complete)
            assertEquals(expected, state.held(), "${walked.map { it.relPath to it.documentId }} complete=$complete")
        }
    }

    @Test
    fun whereRenamingChangesTheIdBothFilesStayHeldOut() {
        // A new file of the same size at its old name.
        var state = heldOut("a.jpg" to 0)
        state.follow(look("a.jpg" to 0, "b.jpg" to 0).replaced("a.jpg"), complete = true)
        assertEquals(listOf("a.jpg", "b.jpg"), state.held())
        // Gone from its name, so it may be any new photo of its size. One saved after that is new.
        state.follow(look("c.jpg" to 0, "b.jpg" to 0), complete = false)
        assertTrue(state.isPreOptInExcluded("c.jpg"))
        assertTrue("big.jpg" in state.follow(look("c.jpg" to 0, "b.jpg" to 0, "big.jpg" to 0), complete = false))

        // Another size at its name means that it has moved.
        state = heldOut("a.jpg" to 0)
        val moved = look("a.jpg" to 0, "b.jpg" to 0, "big.jpg" to 0).map {
            if (it.relPath == "a.jpg") it.copy(sizeBytes = 30L) else it
        }
        assertEquals(listOf("big.jpg"), state.follow(moved, complete = true))
        assertEquals(listOf("a.jpg", "b.jpg"), state.held())

        // One known only by name never frees that name for another file.
        state = heldOut("a.jpg" to 0)
        state.follow(look("b.jpg" to 1, "a.jpg" to 2), complete = true)
        assertEquals(listOf("a.jpg", "b.jpg"), state.held())
    }

    @Test
    fun aHeldOutPhotoThatWasDeletedStaysOutWhenItIsRestored() {
        for (id in listOf(0, 1)) {
            fun afterDelete() = heldOut("a.jpg" to id).let {
                it.follow(look(), complete = true)
                assertFalse(it.hasHeldOutPhotoHistory())
                PhotoFolderState.fromJsonText(it.toJsonText())
            }
            var state = afterDelete()
            assertEquals(emptyList<String>(), state.follow(look("a.jpg" to id), complete = true))
            assertEquals(listOf("a.jpg"), state.held())

            // Its name is free for another photo, also when it is restored beside that one.
            state = afterDelete()
            assertEquals(listOf("a.jpg"), state.follow(look("a.jpg" to 2).replaced("a.jpg"), complete = true))
            val both = look("a.jpg" to 2, "a (1).jpg" to id).replaced("a.jpg")
            assertEquals(listOf("a.jpg"), state.follow(both, complete = true))
            assertEquals(listOf("a (1).jpg"), state.held())

            // Another photo took its name before any look, which may as well be an edit.
            state = heldOut("a.jpg" to id)
            val otherId = if (id == 0) 0 else 2
            state.follow(look("a.jpg" to otherId).replaced("a.jpg"), complete = true)
            val restored = look("a.jpg" to otherId, "a (1).jpg" to id).replaced("a.jpg")
            assertEquals(emptyList<String>(), state.follow(restored, complete = true))
            assertEquals(listOf("a (1).jpg", "a.jpg"), state.held())
        }
    }

    @Test
    fun aHeldOutPhotoSavedAgainAsANewFileIsStillFollowed() {
        var state = heldOut("a.jpg" to 1)
        state.follow(look("a.jpg" to 2), complete = true)
        state.follow(look("c.jpg" to 2), complete = true)
        assertEquals(listOf("c.jpg"), state.held())

        // A look that missed something doesn't settle which file is the old one.
        state = heldOut("a.jpg" to 1)
        state.follow(look("a.jpg" to 2), complete = false)
        state.follow(look("c.jpg" to 2), complete = false)
        assertEquals(listOf("a.jpg", "c.jpg"), state.held())
        state.follow(look("c.jpg" to 2, "e.jpg" to 1), complete = true)
        assertEquals(listOf("c.jpg", "e.jpg"), state.held())

        // An older photo that trades names with a new one is still the older one.
        state = heldOut("a.jpg" to 1)
        val both = look("a.jpg" to 1, "n.jpg" to 2)
        val probes = state.planMetadataProbes(both, both, allowRemote = false).map(::extractedProbe)
        state.applyWalkAndProbes("tree://1", null, both, both, probes, completeListing = true, allowRemote = false)
        assertEquals(listOf("n.jpg"), state.items.values.map { it.relPath })
        state.follow(look("n.jpg" to 1, "a.jpg" to 2), complete = true)
        assertEquals(listOf("n.jpg"), state.held())
    }

    @Test
    fun everythingSeenIsHeldOutUntilOneLookSeesItAll() {
        val saved = """{"schema":1,"next_seq":1,"items":{},"inventory_owed":true}"""
        var state = PhotoFolderState.fromJsonText(saved)
        assertEquals(emptyList<String>(), state.follow(look("a.jpg" to 1), complete = false))
        state = PhotoFolderState.fromJsonText(state.toJsonText())
        assertEquals(emptyList<String>(), state.follow(look("a.jpg" to 1, "b.jpg" to 2), complete = true))

        // Once settled the field is gone, as in a file from an earlier version, and owes nothing.
        assertFalse("inventory_owed" in state.toJsonText())
        state = PhotoFolderState.fromJsonText(state.toJsonText())
        assertEquals(listOf("c.jpg"), state.follow(look("a.jpg" to 1, "b.jpg" to 2, "c.jpg" to 3), complete = true))
        assertEquals(listOf("a.jpg", "b.jpg"), state.held())
    }
}
