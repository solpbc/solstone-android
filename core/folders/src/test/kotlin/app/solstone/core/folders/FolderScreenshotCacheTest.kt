// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.folders

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FolderScreenshotCacheTest {
    private fun tempFile(): File = File.createTempFile("folder-shots-", ".tsv").apply {
        delete()
        deleteOnExit()
    }

    @Test
    fun verdictsPersistAcrossReloadAndInvalidateOnSizeOrModifiedTimeChange() {
        val file = tempFile()
        val tree = "content://com.android.externalstorage.documents/tree/primary%3APictures%2FMy%20Album"
        val cache = FolderScreenshotCache(file)
        cache.put(tree, "primary:Pictures/My Album/shot 100%.png", 42_000L, 1_700_000_000L, true)
        cache.put(tree, "primary:Pictures/My Album/cam\tphoto.jpg", 2_500_000L, 1_700_000_100L, false)
        assertTrue(cache.flush())

        val raw = file.readText(Charsets.UTF_8)
        assertFalse(raw.contains("instance_id"))
        assertFalse(raw.contains("fingerprint"))

        val reloaded = FolderScreenshotCache(file)
        assertEquals(true, reloaded.lookup(tree, "primary:Pictures/My Album/shot 100%.png", 42_000L, 1_700_000_000L))
        assertEquals(false, reloaded.lookup(tree, "primary:Pictures/My Album/cam\tphoto.jpg", 2_500_000L, 1_700_000_100L))
        assertNull(reloaded.lookup(tree, "primary:Pictures/My Album/shot 100%.png", 42_001L, 1_700_000_000L))
        assertNull(reloaded.lookup(tree, "primary:Pictures/My Album/shot 100%.png", 42_000L, 1_700_000_001L))
        assertNull(reloaded.lookup("content://other/tree/root", "primary:Pictures/My Album/shot 100%.png", 42_000L, 1_700_000_000L))
    }

    @Test
    fun retainForTreeAndForgetTreePruneOnlyTargetTreeAndCleanFlushDoesNotRewriteFile() {
        val file = tempFile()
        val treeA = "content://provider.a/tree/root"
        val treeB = "content://provider.b/tree/root"
        val cache = FolderScreenshotCache(file)
        cache.put(treeA, "doc1", 100L, 10L, true)
        cache.put(treeA, "doc2", 200L, 20L, false)
        cache.put(treeB, "doc1", 100L, 10L, false)
        assertTrue(cache.flush())

        // Writing the identical entry does not dirty or rewrite the file.
        val beforeBytes = file.readBytes()
        assertTrue(file.setLastModified(1_700_000_000_000L))
        cache.put(treeA, "doc1", 100L, 10L, true)
        assertFalse(cache.retainForTree(treeA, setOf("doc1", "doc2")))
        assertTrue(cache.flush())
        assertEquals(1_700_000_000_000L, file.lastModified())
        assertTrue(beforeBytes.contentEquals(file.readBytes()))

        // Deleting doc2 from treeA prunes only treeA/doc2, leaving treeB/doc1 intact.
        assertTrue(cache.retainForTree(treeA, setOf("doc1")))
        assertTrue(cache.flush())
        val reloaded = FolderScreenshotCache(file)
        assertEquals(true, reloaded.lookup(treeA, "doc1", 100L, 10L))
        assertNull(reloaded.lookup(treeA, "doc2", 200L, 20L))
        assertEquals(false, reloaded.lookup(treeB, "doc1", 100L, 10L))

        assertTrue(reloaded.forgetTree(treeB))
        assertTrue(reloaded.flush())
        val finalReload = FolderScreenshotCache(file)
        assertEquals(1, finalReload.size())
        assertNull(finalReload.lookup(treeB, "doc1", 100L, 10L))
    }

    @Test
    fun batchFlushCheckpointsProgressAndCorruptOrUnknownVersionFilesFallBackCleanly() {
        val file = tempFile()
        val tree = "content://provider.a/tree/root"
        val cache = FolderScreenshotCache(file, flushBatchSize = 3)
        cache.put(tree, "d1", 10L, 1L, true)
        cache.put(tree, "d2", 20L, 2L, false)
        assertFalse(file.exists())
        cache.put(tree, "d3", 30L, 3L, true)
        assertTrue(file.exists())
        assertEquals(3, FolderScreenshotCache(file).size())

        file.writeText("v99\nfoo\tbar\t1\t2\t1\n", Charsets.UTF_8)
        assertEquals(0, FolderScreenshotCache(file).size())

        file.writeText("v1\ngarbage-line\n$tree\tbadsize\tnotanumber\t1\t1\n$tree\tgood\t10\t20\t1\n", Charsets.UTF_8)
        val recovered = FolderScreenshotCache(file)
        assertEquals(1, recovered.size())
        assertEquals(true, recovered.lookup(tree, "good", 10L, 20L))
    }

    @Test
    fun failedFlushCleansTempFileAndRetriesWithoutThrashingSubsequentPuts() {
        val blockerDir = File.createTempFile("folder-shots-dir-", "").apply {
            delete()
            mkdirs()
            deleteOnExit()
        }
        val childInsideDir = File(blockerDir, "non-empty").apply {
            writeText("keep dir non-empty so delete fails")
            deleteOnExit()
        }
        val tmpBeside = File(blockerDir.parentFile, "${blockerDir.name}.tmp")
        val tree = "content://provider.a/tree/root"
        val cache = FolderScreenshotCache(blockerDir, flushBatchSize = 2)

        cache.put(tree, "d1", 10L, 1L, true)
        cache.put(tree, "d2", 20L, 2L, false) // triggers batch flush -> fails cleanly
        assertFalse(tmpBeside.exists())
        // Subsequent single put must not re-attempt flush on every put (still fails cleanly on explicit flush).
        cache.put(tree, "d3", 30L, 3L, true)
        assertFalse(cache.flush())
        assertFalse(tmpBeside.exists())

        // Once the path becomes writable as a file, dirty state is still set so flush persists all 3 entries.
        assertTrue(childInsideDir.delete())
        assertTrue(blockerDir.delete())
        assertTrue(cache.flush())
        val reloaded = FolderScreenshotCache(blockerDir)
        assertEquals(3, reloaded.size())
        assertEquals(true, reloaded.lookup(tree, "d3", 30L, 3L))
    }
}
