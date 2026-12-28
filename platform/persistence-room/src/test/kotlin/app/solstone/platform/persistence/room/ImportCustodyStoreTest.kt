// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.persistence.room

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ImportCustodyStoreTest {

    private class InMemoryImportDao : ImportDao {
        val rows = ConcurrentHashMap<String, ImportItemRow>()
        var throwOnInsert: Boolean = false
        var throwOnUpdate: Boolean = false
        var throwOnDelete: Boolean = false

        override fun insert(row: ImportItemRow) {
            if (throwOnInsert) throw RuntimeException("injected insert error")
            rows[row.id] = row
        }

        override fun update(row: ImportItemRow): Int {
            if (throwOnUpdate) throw RuntimeException("injected update error")
            return if (rows.containsKey(row.id)) {
                rows[row.id] = row
                1
            } else {
                0
            }
        }

        override fun delete(id: String): Int {
            if (throwOnDelete) throw RuntimeException("injected delete error")
            return if (rows.remove(id) != null) 1 else 0
        }

        override fun byId(id: String): ImportItemRow? = rows[id]

        var failInventory = false
        override fun all(): List<ImportItemRow> {
            if (failInventory) throw IllegalStateException("inventory unavailable")
            return rows.values.sortedWith(compareBy<ImportItemRow> { it.createdAt }.thenBy { it.id })
        }

        var delivery: ImportDeliveryRow? = null
        val intake = mutableMapOf<String, SourceIntakeRow>()
        val recent = ConcurrentHashMap<String, ImportRecentReceiptRow>()
        var throwOnRecentPut: Boolean = false

        override fun putDelivery(row: ImportDeliveryRow) {
            delivery = row
        }

        override fun delivery(): ImportDeliveryRow? = delivery

        override fun putRecentReceipt(row: ImportRecentReceiptRow) {
            if (throwOnRecentPut) throw RuntimeException("injected recent receipt error")
            recent[row.id] = row
        }

        override fun recentReceipts(instanceId: String, cutoff: Long, limit: Int): List<ImportRecentReceiptRow> =
            recent.values
                .filter { it.instanceId == instanceId && it.deliveredAt >= cutoff }
                .sortedWith(compareByDescending<ImportRecentReceiptRow> { it.deliveredAt }.thenByDescending { it.id })
                .take(limit)

        override fun pruneExpiredReceipts(cutoff: Long): Int {
            val expired = recent.values.filter { it.deliveredAt < cutoff }.map { it.id }
            expired.forEach { recent.remove(it) }
            return expired.size
        }

        override fun trimRecentReceipts(instanceId: String, keep: Int): Int {
            val keepIds = recent.values
                .filter { it.instanceId == instanceId }
                .sortedWith(compareByDescending<ImportRecentReceiptRow> { it.deliveredAt }.thenByDescending { it.id })
                .take(keep)
                .map { it.id }
                .toSet()
            val drop = recent.values.filter { it.instanceId == instanceId && it.id !in keepIds }.map { it.id }
            drop.forEach { recent.remove(it) }
            return drop.size
        }

        override fun intakeBySource(sourceId: String): SourceIntakeRow? = intake[sourceId]

        override fun upsertIntake(row: SourceIntakeRow) {
            intake[row.sourceId] = row
        }
    }

    private fun withTempDir(block: (Path) -> Unit) {
        val root = Files.createTempDirectory("import-custody-test")
        try {
            block(root)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    private fun writePayload(root: Path, id: String, content: ByteArray = "hello-payload".toByteArray()): Long {
        val payload = root.resolve(".staging").resolve(id).resolve("payload")
        Files.write(payload, content)
        return content.size.toLong()
    }

    @Test
    fun publishFailuresEachReturnFalseAndEligibleIsEmpty() = withTempDir { root ->
        val dao = InMemoryImportDao()

        // 1. fsync throws on the payload path
        var failPayloadFsync = true
        val store1 = ImportCustodyStore(
            root = root,
            dao = dao,
            fsync = { path ->
                if (failPayloadFsync && path.fileName.toString() == "payload") {
                    throw IOException("injected payload fsync error")
                }
            },
        )
        val id1 = store1.begin("file")!!
        val size1 = writePayload(root, id1)
        assertFalse(store1.publish(id1, "name1", "text/plain", size1))
        assertTrue(store1.eligible("inst", "v1", 1000L, 10).isEmpty())
        failPayloadFsync = false

        // 2. fsync throws on the staging directory
        var failStagingFsync = true
        val store2 = ImportCustodyStore(
            root = root,
            dao = dao,
            fsync = { path ->
                if (failStagingFsync && path.parent?.fileName?.toString() == ".staging") {
                    throw IOException("injected staging dir fsync error")
                }
            },
        )
        val id2 = store2.begin("file")!!
        val size2 = writePayload(root, id2)
        assertFalse(store2.publish(id2, "name2", "text/plain", size2))
        assertTrue(store2.eligible("inst", "v1", 1000L, 10).isEmpty())
        failStagingFsync = false

        // 3. move throws
        val store3 = ImportCustodyStore(
            root = root,
            dao = dao,
            move = { _, _ -> throw IOException("injected move error") },
        )
        val id3 = store3.begin("file")!!
        val size3 = writePayload(root, id3)
        assertFalse(store3.publish(id3, "name3", "text/plain", size3))
        assertTrue(store3.eligible("inst", "v1", 1000L, 10).isEmpty())

        // 4. fsync throws on a destination path after the move
        var failDestFsync = true
        val store4 = ImportCustodyStore(
            root = root,
            dao = dao,
            fsync = { path ->
                if (failDestFsync && path.parent == root) {
                    throw IOException("injected destination fsync error")
                }
            },
        )
        val id4 = store4.begin("file")!!
        val size4 = writePayload(root, id4)
        assertFalse(store4.publish(id4, "name4", "text/plain", size4))
        assertTrue(store4.eligible("inst", "v1", 1000L, 10).isEmpty())
        failDestFsync = false

        // 5. insert throws
        dao.throwOnInsert = true
        val store5 = ImportCustodyStore(root = root, dao = dao)
        val id5 = store5.begin("file")!!
        val size5 = writePayload(root, id5)
        assertFalse(store5.publish(id5, "name5", "text/plain", size5))
        assertTrue(store5.eligible("inst", "v1", 1000L, 10).isEmpty())
        dao.throwOnInsert = false
    }

    @Test
    fun publishEdgeCasesRejectAndLeaveNoRow() = withTempDir { root ->
        val dao = InMemoryImportDao()
        val store = ImportCustodyStore(root = root, dao = dao)

        // Size mismatch leaves staging dir and inserts no row
        val idSizeMismatch = store.begin("text")!!
        writePayload(root, idSizeMismatch, "correct-bytes".toByteArray())
        assertFalse(store.publish(idSizeMismatch, "name", "text/plain", 9999L))
        assertTrue(Files.exists(root.resolve(".staging").resolve(idSizeMismatch).resolve("payload")))
        assertNull(dao.byId(idSizeMismatch))

        // Symlink payload returns false with no row
        val idSymlink = store.begin("file")!!
        val stagingDir = root.resolve(".staging").resolve(idSymlink)
        val outsideFile = root.resolve("outside-target.txt")
        Files.write(outsideFile, "outside".toByteArray())
        Files.createSymbolicLink(stagingDir.resolve("payload"), outsideFile)
        assertFalse(store.publish(idSymlink, "name", "text/plain", Files.size(outsideFile)))
        assertNull(dao.byId(idSymlink))

        // Unsafe id in publish
        assertFalse(store.publish("../x", "name", "text/plain", 10L))
        assertFalse(store.publish("a/b", "name", "text/plain", 10L))
        assertFalse(store.publish("a\\b", "name", "text/plain", 10L))
        assertFalse(store.publish(".hidden", "name", "text/plain", 10L))
        assertFalse(Files.exists(root.resolve("../x")))
        assertFalse(Files.exists(root.resolve("a/b")))
    }

    @Test
    fun twoStoreObjectsOnOneRootCoordinateThroughLock() = withTempDir { root ->
        val dao = InMemoryImportDao()
        val inHook = CountDownLatch(1)
        val releaseHook = CountDownLatch(1)
        val recoverDone = AtomicBoolean(false)

        val orphanDir = root.resolve("orphan-folder")
        Files.createDirectories(orphanDir)

        val storeA = ImportCustodyStore(
            root = root,
            dao = dao,
            afterMove = {
                inHook.countDown()
                releaseHook.await(5, TimeUnit.SECONDS)
            },
        )
        val storeB = ImportCustodyStore(root = root, dao = dao)

        val id = storeA.begin("file")!!
        val size = writePayload(root, id, "payload-content".toByteArray())

        val threadA = thread(name = "test-storeA") {
            val res = storeA.publish(id, "display", "text/plain", size)
            assertTrue(res)
        }

        assertTrue(inHook.await(5, TimeUnit.SECONDS))

        val threadB = thread(name = "test-storeB") {
            storeB.recover()
            recoverDone.set(true)
        }

        val lock = ImportRootLock.lockFor(root)
        val waitStart = System.currentTimeMillis()
        while (!lock.hasQueuedThread(threadB)) {
            assertFalse(recoverDone.get(), "recover must not finish while publish holds the lock")
            if (System.currentTimeMillis() - waitStart > 5000L) {
                error("Timed out waiting for recover thread to queue on lock")
            }
            Thread.yield()
        }

        assertTrue(Files.exists(orphanDir))
        assertNull(dao.byId(id))

        releaseHook.countDown()
        threadA.join(5000)
        threadB.join(5000)

        assertTrue(Files.exists(root.resolve(id).resolve("payload")))
        val row = dao.byId(id)
        assertNotNull(row)
        assertEquals("pending", row.state)
        assertFalse(Files.exists(orphanDir))
    }

    @Test
    fun stagingExpirationAndMissingDirectoryRecovery() = withTempDir { root ->
        val dao = InMemoryImportDao()
        var testTime = 10_000_000L
        val store = ImportCustodyStore(root = root, dao = dao, clock = { testTime })

        val idExact = store.begin("file")!!
        val idYoung = store.begin("file")!!
        val idOld = store.begin("file")!!

        val staging = root.resolve(".staging")
        val dirExact = staging.resolve(idExact)
        val dirYoung = staging.resolve(idYoung)
        val dirOld = staging.resolve(idOld)

        val baseMtime = 5_000_000L
        Files.setLastModifiedTime(dirExact, FileTime.fromMillis(baseMtime))
        Files.setLastModifiedTime(dirYoung, FileTime.fromMillis(baseMtime + 500_000L))
        Files.setLastModifiedTime(dirOld, FileTime.fromMillis(baseMtime - 500_000L))

        val mtimeExact = Files.getLastModifiedTime(dirExact).toMillis()
        testTime = mtimeExact + 3_600_000L // age == 3_600_000 for exact, younger for young, older for old

        // Also place a regular file directly in the import root
        val rootFile = root.resolve("regular-file-in-root.txt")
        Files.write(rootFile, "file-content".toByteArray())

        // Also publish a pending row whose directory is deleted
        val idPending = store.begin("text")!!
        val sizePending = writePayload(root, idPending)
        assertTrue(store.publish(idPending, "pending-doc", "text/plain", sizePending))
        root.resolve(idPending).toFile().deleteRecursively()

        store.recover()

        assertTrue(Files.exists(rootFile), "regular file directly in import root must still be there after recover")
        assertEquals("file-content", Files.readAllBytes(rootFile).decodeToString())
        assertTrue(Files.exists(staging), ".staging itself must survive")
        assertTrue(Files.exists(dirExact), "age == 3_600_000 must stay")
        assertTrue(Files.exists(dirYoung), "age < 3_600_000 must stay")
        assertFalse(Files.exists(dirOld), "age > 3_600_000 must be removed")

        val localAttentionRow = dao.byId(idPending)
        assertNotNull(localAttentionRow)
        assertEquals("attention", localAttentionRow.state)
        assertEquals("missing_copy", localAttentionRow.attentionKind)
        assertNull(localAttentionRow.attentionInstanceId)
        assertNull(localAttentionRow.attentionJournalVersion)
        assertNull(localAttentionRow.attentionError)
        assertNull(localAttentionRow.attentionReasonCode)
        assertNull(localAttentionRow.progressPath)
        assertNull(localAttentionRow.backoffInstanceId)

        // Eligible at A and B, versions 2.0.52 and 2.0.53, does not return local attention
        assertTrue(store.eligible("A", "2.0.52", testTime, 10).isEmpty())
        assertTrue(store.eligible("B", "2.0.52", testTime, 10).isEmpty())
        assertTrue(store.eligible("A", "2.0.53", testTime, 10).isEmpty())
        assertTrue(store.eligible("B", "2.0.53", testTime, 10).isEmpty())

        // A second recover leaves that row as it is
        store.recover()
        assertEquals(localAttentionRow, dao.byId(idPending))
    }

    @Test
    fun eligibilityRulesAndBackoffTransitions() = withTempDir { root ->
        val dao = InMemoryImportDao()
        var now = 1_000_000L
        val store = ImportCustodyStore(root = root, dao = dao, clock = { now })

        // 1. Journal attention at A is eligible at B; attention at A on 2.0.52 is not eligible at A/2.0.52 but eligible at A/2.0.53
        val idAtt = store.begin("file")!!
        val sizeAtt = writePayload(root, idAtt)
        assertTrue(store.publish(idAtt, "att-file", "text/plain", sizeAtt))
        assertTrue(store.markAttention(idAtt, "some error", "code", "warn", "A", "2.0.52"))

        assertEquals(listOf(idAtt), store.eligible("B", "2.0.52", now, 10).map { it.id })
        assertTrue(store.eligible("A", "2.0.52", now, 10).isEmpty())
        assertEquals(listOf(idAtt), store.eligible("A", "2.0.53", now, 10).map { it.id })

        // 2. markRetry at A holds while now < next_attempt_at and is due when now == next_attempt_at
        val idRetry = store.begin("file")!!
        val sizeRetry = writePayload(root, idRetry)
        assertTrue(store.publish(idRetry, "retry-file", "text/plain", sizeRetry))
        assertTrue(store.markRetry(idRetry, "A", now))

        val heldA = store.held("A").first { it.id == idRetry }
        val nextAttemptAt = heldA.backoff!!.nextAttemptAt
        assertEquals(1, heldA.backoff.attemptCount)
        assertEquals(now + 15_000L, nextAttemptAt)

        // While now < next_attempt_at, ineligible at A, eligible at B
        assertTrue(store.eligible("A", "2.0.52", nextAttemptAt - 1, 10).map { it.id }.none { it == idRetry })
        assertTrue(store.eligible("B", "2.0.52", nextAttemptAt - 1, 10).map { it.id }.contains(idRetry))

        // When now == next_attempt_at, eligible at A
        assertTrue(store.eligible("A", "2.0.52", nextAttemptAt, 10).map { it.id }.contains(idRetry))

        // Second retry at A uses 30s; B's first markRetry resets to attemptCount == 1 and 15s delay
        assertTrue(store.markRetry(idRetry, "A", nextAttemptAt))
        val secondHeldA = store.held("A").first { it.id == idRetry }
        assertEquals(2, secondHeldA.backoff!!.attemptCount)
        assertEquals(nextAttemptAt + 30_000L, secondHeldA.backoff.nextAttemptAt)

        now = nextAttemptAt + 30_000L
        assertTrue(store.markRetry(idRetry, "B", now))
        val heldB = store.held("B").first { it.id == idRetry }
        assertEquals(1, heldB.backoff!!.attemptCount)
        assertEquals(now + 15_000L, heldB.backoff.nextAttemptAt)

        // 3. markSaved at A is reported by eligible and held at A, absent at B
        val idSaved = store.begin("file")!!
        val sizeSaved = writePayload(root, idSaved)
        assertTrue(store.publish(idSaved, "saved-file", "text/plain", sizeSaved))
        assertTrue(store.markSaved(idSaved, "/progress/path", "20261019_101500", "A"))

        val candA = store.eligible("A", "2.0.52", now, 10).first { it.id == idSaved }
        assertNotNull(candA.progress)
        assertEquals("/progress/path", candA.progress.path)
        assertEquals("20261019_101500", candA.progress.timestamp)

        val candB = store.eligible("B", "2.0.52", now, 10).first { it.id == idSaved }
        assertNull(candB.progress)

        val heldItemA = store.held("A").first { it.id == idSaved }
        assertNotNull(heldItemA.progress)
        val heldItemB = store.held("B").first { it.id == idSaved }
        assertNull(heldItemB.progress)

        // 4. markSaved then markRetry: progress is still reported
        assertTrue(store.markRetry(idSaved, "A", now))
        val candAfterRetry = store.held("A").first { it.id == idSaved }
        assertNotNull(candAfterRetry.progress)
        assertEquals("/progress/path", candAfterRetry.progress.path)
    }

    @Test
    fun orderingAndLimit() = withTempDir { root ->
        val dao = InMemoryImportDao()
        val store = ImportCustodyStore(root = root, dao = dao)

        dao.insert(createRow("item-1", createdAt = 100L))
        dao.insert(createRow("item-2", createdAt = 200L))
        dao.insert(createRow("item-3", createdAt = 300L))

        val candidates = store.eligible("inst", "v1", 1000L, limit = 2)
        assertEquals(listOf("item-1", "item-2"), candidates.map { it.id })

        // Tie breaking by id
        dao.delete("item-1")
        dao.delete("item-2")
        dao.delete("item-3")
        dao.insert(createRow("item-z", createdAt = 100L))
        dao.insert(createRow("item-a", createdAt = 100L))
        val tieCandidates = store.eligible("inst", "v1", 1000L, limit = 2)
        assertEquals(listOf("item-a", "item-z"), tieCandidates.map { it.id })
    }

    @Test
    fun resetAttentionTransitions() = withTempDir { root ->
        val dao = InMemoryImportDao()
        val store = ImportCustodyStore(root = root, dao = dao)

        val idJournal = store.begin("file")!!
        val sizeJ = writePayload(root, idJournal)
        assertTrue(store.publish(idJournal, "journal-att", "text/plain", sizeJ))
        assertTrue(store.markSaved(idJournal, "/tmp/p", "20261019_101500", "A"))
        assertTrue(store.markRetry(idJournal, "A", 1000L))
        assertTrue(store.markAttention(idJournal, "err", "reason", "warn", "A", "2.0.52"))

        // resetAttention on journal attention succeeds
        assertTrue(store.resetAttention(idJournal))
        val after = dao.byId(idJournal)!!
        assertEquals("pending", after.state)
        assertNull(after.progressPath)
        assertNull(after.backoffInstanceId)
        assertNull(after.attentionInstanceId)
        assertEquals(0, after.attemptCount)
        assertTrue(store.eligible("A", "2.0.52", 1000L, 10).map { it.id }.contains(idJournal))

        // resetAttention on local attention returns false and row is unchanged
        val idLocal = store.begin("file")!!
        val sizeL = writePayload(root, idLocal)
        assertTrue(store.publish(idLocal, "local-att", "text/plain", sizeL))
        root.resolve(idLocal).toFile().deleteRecursively()
        store.recover() // becomes local attention
        val localBefore = dao.byId(idLocal)!!
        assertEquals("missing_copy", localBefore.attentionKind)
        assertFalse(store.resetAttention(idLocal))
        assertEquals(localBefore, dao.byId(idLocal))
    }

    @Test
    fun illegalTransitionsReturnFalseAndLeaveRowUnchanged() = withTempDir { root ->
        val dao = InMemoryImportDao()
        val store = ImportCustodyStore(root = root, dao = dao)

        // 1. markRetry on journal attention
        val idJ = store.begin("file")!!
        writePayload(root, idJ)
        store.publish(idJ, "j", "text/plain", 13L)
        store.markAttention(idJ, "e", "r", "k", "A", "2.0.52")
        val rowJ = dao.byId(idJ)!!
        assertFalse(store.markRetry(idJ, "A", 1000L))
        assertEquals(rowJ, dao.byId(idJ))

        // 2. markDelivered on local attention
        val idL = store.begin("file")!!
        writePayload(root, idL)
        store.publish(idL, "l", "text/plain", 13L)
        root.resolve(idL).toFile().deleteRecursively()
        store.recover()
        val rowL = dao.byId(idL)!!
        assertFalse(store.markDelivered(idL))
        assertEquals(rowL, dao.byId(idL))

        // 3. resetAttention on pending
        val idP = store.begin("file")!!
        writePayload(root, idP)
        store.publish(idP, "p", "text/plain", 13L)
        val rowP = dao.byId(idP)!!
        assertFalse(store.resetAttention(idP))
        assertEquals(rowP, dao.byId(idP))

        // 4. markAttention with null instance
        assertFalse(store.markAttention(idP, "e", "r", "k", null, "2.0.52"))
        assertFalse(store.markAttention(idP, "e", "r", "k", "A", null))
        assertEquals(rowP, dao.byId(idP))

        // 5. markSaved on delivered
        assertTrue(store.markDelivered(idP))
        val rowD = dao.byId(idP)!!
        assertEquals("delivered", rowD.state)
        assertFalse(store.markSaved(idP, "/p", "20261019_101500", "A"))
        assertEquals(rowD, dao.byId(idP))
    }

    @Test
    fun finishAndRecoverLifecycle() = withTempDir { root ->
        val dao = InMemoryImportDao()
        val store = ImportCustodyStore(root = root, dao = dao)

        // markDelivered then finish removes directory and row
        val id1 = store.begin("file")!!
        val size1 = writePayload(root, id1)
        store.publish(id1, "doc1", "text/plain", size1)
        assertTrue(store.markDelivered(id1))
        store.finish()
        assertFalse(Files.exists(root.resolve(id1)))
        assertNull(dao.byId(id1))

        // DAO throws on markDelivered: false, bytes remain, state not delivered
        val id2 = store.begin("file")!!
        val size2 = writePayload(root, id2)
        store.publish(id2, "doc2", "text/plain", size2)
        dao.throwOnUpdate = true
        assertFalse(store.markDelivered(id2))
        dao.throwOnUpdate = false
        assertTrue(Files.exists(root.resolve(id2).resolve("payload")))
        assertEquals("pending", dao.byId(id2)!!.state)

        // Remover returns false for one delivered id and succeeds for another
        val idFail = store.begin("file")!!
        val sizeFail = writePayload(root, idFail)
        store.publish(idFail, "fail-doc", "text/plain", sizeFail)
        store.markDelivered(idFail)

        val idOk = store.begin("file")!!
        val sizeOk = writePayload(root, idOk)
        store.publish(idOk, "ok-doc", "text/plain", sizeOk)
        store.markDelivered(idOk)

        val delegateRemover = NioImportDirectoryRemover()
        val partialStore = ImportCustodyStore(
            root = root,
            dao = dao,
            remover = { dir ->
                if (dir.fileName.toString() == idFail) {
                    false
                } else {
                    delegateRemover.remove(dir)
                }
            },
        )
        partialStore.finish()
        assertEquals("delivered", dao.byId(idFail)?.state)
        assertTrue(Files.exists(root.resolve(idFail)))
        assertNull(dao.byId(idOk))
        assertFalse(Files.exists(root.resolve(idOk)))

        // Remover succeeds and delete throws: directory gone, row stays delivered, status attention count is 0
        dao.throwOnDelete = true
        val fullStore = ImportCustodyStore(root = root, dao = dao)
        fullStore.finish()
        assertFalse(Files.exists(root.resolve(idFail)))
        assertEquals("delivered", dao.byId(idFail)?.state)
        assertEquals(0, fullStore.status().attentionCount)

        // Clearing failure and calling recover() deletes the row and does not write local attention
        dao.throwOnDelete = false
        fullStore.recover()
        assertNull(dao.byId(idFail))
    }

    @Test
    fun deliveredDirectoryWithSymlinkRemovesLinkOnlyAndDoesNotTouchTarget() = withTempDir { root ->
        val dao = InMemoryImportDao()
        val store = ImportCustodyStore(root = root, dao = dao)

        val outside = root.resolve("outside-file.txt")
        Files.write(outside, "outside-content".toByteArray())

        val idDelivered = store.begin("file")!!
        val sizeD = writePayload(root, idDelivered)
        store.publish(idDelivered, "del-doc", "text/plain", sizeD)
        store.markDelivered(idDelivered)

        // Create symlink inside delivered directory
        Files.createSymbolicLink(root.resolve(idDelivered).resolve("link-to-outside"), outside)

        // Neighbor pending item
        val idPending = store.begin("file")!!
        val sizeP = writePayload(root, idPending, "neighbor-content".toByteArray())
        store.publish(idPending, "pending-doc", "text/plain", sizeP)

        store.finish()

        assertFalse(Files.exists(root.resolve(idDelivered)))
        assertTrue(Files.exists(outside))
        assertEquals("outside-content", Files.readAllBytes(outside).decodeToString())
        assertTrue(Files.exists(root.resolve(idPending).resolve("payload")))
        assertEquals("neighbor-content", Files.readAllBytes(root.resolve(idPending).resolve("payload")).decodeToString())
    }

    @Test
    fun statusModelCountsAndAttentionFacts() = withTempDir { root ->
        val dao = InMemoryImportDao()
        val store = ImportCustodyStore(root = root, dao = dao)

        val idP = store.begin("file")!!
        writePayload(root, idP)
        store.publish(idP, "pending-item", "text/plain", 13L)

        val idA = store.begin("file")!!
        writePayload(root, idA)
        store.publish(idA, "attention-item", "text/plain", 13L)
        store.markAttention(idA, "some error", "code", "kind-warn", "inst", "v1")

        val idD = store.begin("file")!!
        writePayload(root, idD)
        store.publish(idD, "delivered-item", "text/plain", 13L)
        store.markDelivered(idD)

        val status = store.status()
        assertEquals(1, status.pendingCount)
        assertEquals(1, status.attentionCount)
        assertEquals(1, status.attention.size)
        assertEquals("attention-item", status.attention[0].displayName)
        assertEquals("some error", status.attention[0].error)
        assertEquals("kind-warn", status.attention[0].kind)
    }

    @Test
    fun differentRootsDoNotShareALock() = withTempDir { base ->
        val rootA = base.resolve("rootA")
        val rootB = base.resolve("rootB")
        Files.createDirectories(rootA)
        Files.createDirectories(rootB)

        val daoA = InMemoryImportDao()
        val daoB = InMemoryImportDao()

        val inHookA = CountDownLatch(1)
        val releaseHookA = CountDownLatch(1)

        val storeA = ImportCustodyStore(
            root = rootA,
            dao = daoA,
            afterMove = {
                inHookA.countDown()
                releaseHookA.await(5, TimeUnit.SECONDS)
            },
        )
        val storeB = ImportCustodyStore(root = rootB, dao = daoB)

        val idA = storeA.begin("file")!!
        val sizeA = writePayload(rootA, idA)
        val threadA = thread(name = "test-storeA-root") {
            storeA.publish(idA, "docA", "text/plain", sizeA)
        }

        assertTrue(inHookA.await(5, TimeUnit.SECONDS))

        // While A is inside hook, B's publish on rootB completes without waiting on A's lock
        val idB = storeB.begin("file")!!
        val sizeB = writePayload(rootB, idB)
        val bPublished = storeB.publish(idB, "docB", "text/plain", sizeB)
        assertTrue(bPublished)
        assertNotNull(daoB.byId(idB))

        releaseHookA.countDown()
        threadA.join(5000)
        assertNotNull(daoA.byId(idA))
    }

    private fun published(store: ImportCustodyStore, root: Path): String {
        val id = store.begin("file")!!
        assertTrue(store.publish(id, "doc-$id", "application/pdf", writePayload(root, id)))
        return id
    }

    @Test
    fun anItemInAnExchangeCannotBeRemovedOrRetriedUntilTheExchangeEnds() = withTempDir { root ->
        val store = ImportCustodyStore(root = root, dao = InMemoryImportDao())
        val id = published(store, root)
        assertEquals(ImportChange.DONE, store.beginExchange(id, "A", "2.0.52"))
        assertTrue(store.isInFlight(id))
        assertEquals(ImportChange.IN_FLIGHT, store.beginExchange(id, "A", "2.0.52"))
        assertEquals(ImportChange.IN_FLIGHT, store.remove(id))
        assertEquals(ImportChange.IN_FLIGHT, store.retry(id))
        assertTrue(Files.exists(root.resolve(id).resolve("payload")))
        store.endExchange(id)
        assertFalse(store.isInFlight(id))
        assertEquals(ImportChange.DONE, store.remove(id))
        assertFalse(Files.exists(root.resolve(id)))
        assertEquals(ImportChange.GONE, store.remove(id))
    }

    @Test
    fun retiringWhileTakingAReceiptRetainsTheImportForTheNextAdmission() = withTempDir { root ->
        val dao = InMemoryImportDao()
        var retired = false
        var retireAtReceipt = false
        val store = ImportCustodyStore(root, dao, clock = {
            if (retireAtReceipt) retired = true
            5_000L
        })
        val id = published(store, root)
        val old = store.forDelivery { !retired }
        assertEquals(ImportChange.DONE, old.beginExchange(id, "A", "2.0.111"))
        assertEquals(ImportChange.DONE, old.recordSaved(id, "/imports/x/doc.pdf", "20261019_101500", "A"))
        retireAtReceipt = true
        assertEquals(ImportChange.REFUSED, old.recordDelivered(id, "A"))
        store.finish()
        assertNull(store.lastDelivery())
        assertTrue(Files.exists(root.resolve(id).resolve("payload")))
        val next = store.forDelivery { true }
        assertEquals(ImportChange.DONE, next.beginExchange(id, "A", "2.0.111"))
        assertEquals(ImportChange.DONE, next.recordDelivered(id, "A"))
        store.finish()
        assertFalse(Files.exists(root.resolve(id)))
    }

    @Test
    fun deliveryEndsTheExchangeAndRecordsWhichJournalHasIt() = withTempDir { root ->
        val dao = InMemoryImportDao()
        val store = ImportCustodyStore(root = root, dao = dao, clock = { 5_000L })
        val id = published(store, root)
        assertNull(store.lastDelivery())
        assertEquals(ImportChange.DONE, store.beginExchange(id, "A", "2.0.52"))
        assertEquals(ImportChange.DONE, store.recordSaved(id, "/imports/x/doc.pdf", "20261019_101500", "A"))
        assertTrue(store.isInFlight(id), "saving keeps the exchange open for its start")
        assertEquals(ImportChange.DONE, store.recordDelivered(id, "A"))
        assertFalse(store.isInFlight(id))
        assertEquals(ImportLastDelivery(5_000L, "A"), store.lastDelivery())
        assertEquals(ImportChange.DELIVERED, store.remove(id))
        assertEquals(ImportChange.DELIVERED, store.retry(id))
        store.finish()
        assertEquals(ImportChange.GONE, store.remove(id))
    }

    @Test
    fun aHandedOverItemReportsEachStepAndItsJournalRowAfterItLeavesTheDevice() = withTempDir { root ->
        val dao = InMemoryImportDao()
        val store = ImportCustodyStore(root = root, dao = dao)
        val id = published(store, root)
        assertEquals(ImportHandoffStatus("waiting", deviceNoun = "phone", sizeBytes = 13L), store.handoffStatus(id, "A"))
        assertEquals(ImportChange.DONE, store.beginExchange(id, "A", "2.0.86"))
        assertEquals(ImportHandoffStatus("uploading", deviceNoun = "phone", sizeBytes = 13L), store.handoffStatus(id, "A"))
        assertEquals(ImportChange.DONE, store.recordSaved(id, "/imports/x/doc.pdf", "20261120_190749", "A"))
        assertEquals(ImportChange.DONE, store.recordDelivered(id, "A", "20261120_190750"))
        store.finish()
        assertNull(dao.byId(id), "a delivered item leaves the device")
        assertEquals(ImportHandoffStatus("delivered", importId = "20261120_190750"), store.handoffStatus(id, "A"))
        assertEquals(ImportHandoffStatus("gone"), store.handoffStatus("no-such-item", "A"))
    }

    @Test
    fun aResendTheJournalAlreadyHadNamesTheRowItsSaveGave() = withTempDir { root ->
        val store = ImportCustodyStore(root = root, dao = InMemoryImportDao())
        val id = published(store, root)
        assertEquals(ImportChange.DONE, store.beginExchange(id, "A", "2.0.86"))
        assertEquals(ImportChange.DONE, store.recordSaved(id, "/p", "20261120_190811", "A"))
        assertEquals(ImportChange.DONE, store.recordDelivered(id, "A"))
        assertEquals(ImportHandoffStatus("delivered", importId = "20261120_190811"), store.handoffStatus(id, "A"))
    }

    @Test
    fun aVanishedItemIsGoneForEveryRecordAndNothingIsCreated() = withTempDir { root ->
        val dao = InMemoryImportDao()
        val store = ImportCustodyStore(root = root, dao = dao)
        val id = published(store, root)
        assertEquals(ImportChange.DONE, store.beginExchange(id, "A", "2.0.52"))
        dao.rows.remove(id)
        assertEquals(ImportChange.GONE, store.recordSaved(id, "/p", "20261019_101500", "A"))
        assertEquals(ImportChange.GONE, store.recordDelivered(id, "A"))
        assertEquals(ImportChange.GONE, store.recordAttention(id, "refused", "import_conflict", null, "A", "2.0.52"))
        assertEquals(ImportChange.GONE, store.beginExchange(id, "A", "2.0.52"))
        assertFalse(store.markRetry(id, "A", 1L))
        assertNull(dao.byId(id))
        assertFalse(store.isInFlight(id))
    }

    @Test
    fun attentionFromAnotherJournalOrVersionGoesAgainButNotFromThisOne() = withTempDir { root ->
        val dao = InMemoryImportDao()
        val store = ImportCustodyStore(root = root, dao = dao)
        val id = published(store, root)
        assertEquals(ImportChange.DONE, store.beginExchange(id, "A", "2.0.52"))
        assertEquals(ImportChange.DONE, store.recordAttention(id, "too large", "multipart_part_too_large", null, "A", "2.0.52"))
        assertEquals(ImportAttentionScope.HERE, store.items("A", "2.0.52").single().scope)
        assertEquals(ImportChange.REFUSED, store.beginExchange(id, "A", "2.0.52"))
        assertEquals(ImportAttentionScope.ELSEWHERE, store.items("A", "2.0.53").single().scope)
        assertEquals(ImportAttentionScope.ELSEWHERE, store.items("B", "2.0.52").single().scope)
        assertEquals(ImportChange.DONE, store.beginExchange(id, "B", "2.0.52"))
        assertEquals("pending", dao.byId(id)!!.state)
        assertTrue(store.items("B", "2.0.52").single().inFlight)
    }

    @Test
    fun aMissingCopyIsLocalAndCanOnlyBeRemoved() = withTempDir { root ->
        val dao = InMemoryImportDao()
        val store = ImportCustodyStore(root = root, dao = dao)
        val id = published(store, root)
        root.resolve(id).toFile().deleteRecursively()
        store.recover()
        val item = store.items("A", "2.0.52").single()
        assertEquals(ImportAttentionScope.LOCAL, item.scope)
        assertEquals(ImportChange.REFUSED, store.retry(id))
        assertEquals(ImportChange.REFUSED, store.beginExchange(id, "A", "2.0.52"))
        assertEquals(ImportChange.DONE, store.remove(id))
    }

    @Test
    fun anInterruptedRemovalLeavesOnlyBytesWhichRecoveryReaps() = withTempDir { root ->
        val dao = InMemoryImportDao()
        var failRemove = true
        val real = NioImportDirectoryRemover()
        val store = ImportCustodyStore(root = root, dao = dao, remover = { dir -> if (failRemove) false else real.remove(dir) })
        val id = published(store, root)
        assertEquals(ImportChange.DONE, store.remove(id))
        assertNull(dao.byId(id))
        assertTrue(Files.exists(root.resolve(id)))
        failRemove = false
        store.recover()
        assertFalse(Files.exists(root.resolve(id)))
        assertTrue(store.items("A", "2.0.52").isEmpty(), "no missing-copy item appears for a removed one")
    }

    @Test
    fun savedProgressIsReported() = withTempDir { root ->
        val store = ImportCustodyStore(root = root, dao = InMemoryImportDao())
        val id = published(store, root)
        assertFalse(store.items("A", "2.0.52").single().hasSavedProgress)
        assertEquals(ImportChange.DONE, store.beginExchange(id, "A", "2.0.52"))
        assertEquals(ImportChange.DONE, store.recordSaved(id, "/p", "20261019_101500", "A"))
        store.endExchange(id)
        assertTrue(store.items("A", "2.0.52").single().hasSavedProgress)
    }

    @Test
    fun finishingADeliveredItemDoesNotShrinkTheIntakeTotal() = withTempDir { root ->
        val dao = InMemoryImportDao()
        val store = ImportCustodyStore(root = root, dao = dao, clock = { 1_700_000_000_000L })
        val id = published(store, root)
        assertEquals(1L, dao.intake[INTAKE_IMPORT]?.total)
        assertEquals(1_700_000_000_000L, dao.intake[INTAKE_IMPORT]?.startedAt)
        store.markDelivered(id)
        store.finish()
        assertNull(dao.byId(id))
        assertEquals(1L, dao.intake[INTAKE_IMPORT]?.total)
        val again = published(store, root)
        assertEquals(2L, dao.intake[INTAKE_IMPORT]?.total)
        assertTrue(store.publish(again, "again", "application/pdf", 1L).not())
    }

    @Test
    fun reviewRequiredKeepsBytesExcludesFromEligibleAndReportsBridgeFields() = withTempDir { root ->
        val dao = InMemoryImportDao()
        val store = ImportCustodyStore(root = root, dao = dao, clock = { 10_000L })
        val id = published(store, root)
        assertEquals(ImportChange.DONE, store.beginExchange(id, "A", "2.0.99"))
        assertEquals(
            ImportChange.REFUSED,
            store.recordReviewRequired(id, "not-a-timestamp", "import_preview_required", "body_confirmation_required", null, "A"),
        )
        assertEquals(ImportChange.DONE, store.beginExchange(id, "A", "2.0.99"))
        assertEquals(
            ImportChange.DONE,
            store.recordReviewRequired(id, "20261122_120000", "import_preview_required", "body_confirmation_required", "confirm", "A"),
        )
        assertFalse(store.isInFlight(id))
        assertTrue(Files.exists(root.resolve(id).resolve("payload")), "local bytes stay on device while awaiting review")
        assertTrue(store.eligible("A", "2.0.99", 10_000L, 10).isEmpty())
        assertTrue(store.eligible("A", "2.0.100", 10_000L, 10).isEmpty())
        assertEquals(listOf(ImportReviewCandidate(id, "20261122_120000", "A")), store.reviewCandidates("A"))
        assertTrue(store.reviewCandidates("B").isEmpty())

        val handoff = store.handoffStatus(id, "A")
        assertEquals("attention", handoff.state)
        assertEquals("20261122_120000", handoff.importId)
        assertEquals(true, handoff.reviewRequired)
        assertEquals(false, handoff.reviewExpired)
        assertEquals("import_preview_required", handoff.reasonCode)
        assertEquals("body_confirmation_required", handoff.kind)
        assertEquals(false, handoff.retryable)
    }

    @Test
    fun nonConfirmationPreviewRequiredDoesNotAutoRetryOnVersionBump() = withTempDir { root ->
        val dao = InMemoryImportDao()
        val store = ImportCustodyStore(root = root, dao = dao, clock = { 10_000L })
        val id = published(store, root)
        assertEquals(ImportChange.DONE, store.beginExchange(id, "A", "2.0.99"))
        assertEquals(
            ImportChange.DONE,
            store.recordAttention(id, "could not read archive", "import_preview_required", "plan_failed", "A", "2.0.99"),
        )
        assertTrue(store.eligible("A", "2.0.99", 10_000L, 10).isEmpty())
        assertTrue(store.eligible("A", "2.0.100", 10_000L, 10).isEmpty())
        assertEquals(ImportChange.REFUSED, store.beginExchange(id, "A", "2.0.100"))
        assertEquals(ImportAttentionScope.HERE, store.items("A", "2.0.100").single().scope)
        val handoff = store.handoffStatus(id, "A")
        assertEquals("attention", handoff.state)
        assertEquals(false, handoff.reviewRequired)
        assertEquals(false, handoff.retryable)
        assertEquals("plan_failed", handoff.kind)
    }

    @Test
    fun reconcileConfirmedPersistsReceiptBeforeDeletingBytesAndRejectsStaleReplies() = withTempDir { root ->
        val dao = InMemoryImportDao()
        var now = 100_000L
        val store = ImportCustodyStore(root = root, dao = dao, clock = { now })
        val id = published(store, root)
        assertEquals(ImportChange.DONE, store.beginExchange(id, "A", "2.0.99"))
        assertEquals(
            ImportChange.DONE,
            store.recordReviewRequired(id, "20261122_120500", "import_preview_required", "body_confirmation_required", null, "A"),
        )

        val previous = requireNotNull(dao.byId(id))
        val bytes = Files.readAllBytes(root.resolve(id).resolve("payload"))
        for (conflict in listOf(
            previous.copy(progressPath = "/imports/20261122_120501/other", progressTimestamp = "20261122_120500"),
            previous.copy(progressTimestamp = "20261122_120501"),
            previous.copy(progressInstanceId = "B"),
        )) {
            dao.update(conflict)
            assertTrue(store.reviewCandidates("A").isEmpty())
            assertEquals(ImportChange.REFUSED, store.reconcileConfirmed(id, "20261122_120500", "A"))
            assertEquals(ImportChange.REFUSED, store.reconcileExpired(id, "20261122_120500", "A"))
            assertTrue(store.recentReceipts("A").isEmpty())
            assertTrue(bytes.contentEquals(Files.readAllBytes(root.resolve(id).resolve("payload"))))
        }
        dao.update(previous)
        assertEquals(id, store.reviewCandidates("A").single().id)

        // Wrong import_id or instance_id is rejected without touching bytes or row.
        assertEquals(ImportChange.REFUSED, store.reconcileConfirmed(id, "20261122_999999", "A"))
        assertEquals(ImportChange.REFUSED, store.reconcileConfirmed(id, "20261122_120500", "B"))
        assertTrue(Files.exists(root.resolve(id).resolve("payload")))

        // If persisting the recent receipt fails, bytes and row stay intact!
        dao.throwOnRecentPut = true
        assertEquals(ImportChange.REFUSED, store.reconcileConfirmed(id, "20261122_120500", "A"))
        dao.throwOnRecentPut = false
        assertEquals(IMPORT_STATE_READY_TO_REVIEW, dao.byId(id)?.state)
        assertTrue(Files.exists(root.resolve(id).resolve("payload")))

        // Succeeding persists receipt, deletes local bytes, and keeps high-cap handoff lookup intact.
        assertEquals(ImportChange.DONE, store.reconcileConfirmed(id, "20261122_120500", "A"))
        assertNull(dao.byId(id))
        assertFalse(Files.exists(root.resolve(id)))
        assertEquals(ImportHandoffStatus("delivered", importId = "20261122_120500"), store.handoffStatus(id, "A"))
        val recent = store.recentReceipts("A")
        assertEquals(1, recent.size)
        assertEquals("20261122_120500", recent.single().importId)
        assertEquals("A", recent.single().instanceId)
        assertTrue(store.recentReceipts("B").isEmpty())
    }

    @Test
    fun reconcileExpiredSendAgainAndInstanceChangePreserveIntakeCount() = withTempDir { root ->
        val dao = InMemoryImportDao()
        val store = ImportCustodyStore(root = root, dao = dao, clock = { 50_000L })
        val id = published(store, root)
        assertEquals(1L, dao.intake[INTAKE_IMPORT]?.total)
        assertEquals(ImportChange.DONE, store.beginExchange(id, "A", "2.0.99"))
        assertEquals(
            ImportChange.DONE,
            store.recordReviewRequired(id, "20261122_121000", "import_preview_required", "body_confirmation_required", null, "A"),
        )
        assertEquals(ImportChange.DONE, store.reconcileExpired(id, "20261122_121000", "A"))
        assertTrue(Files.exists(root.resolve(id).resolve("payload")), "expired review keeps local bytes")
        val expiredHandoff = store.handoffStatus(id, "A")
        assertEquals("attention", expiredHandoff.state)
        assertEquals(false, expiredHandoff.reviewRequired)
        assertEquals(true, expiredHandoff.reviewExpired)
        assertEquals(true, expiredHandoff.retryable)

        // sendAgain clears review/staging fields without double-counting source_intake.
        assertEquals(ImportChange.DONE, store.sendAgain(id))
        val row = dao.byId(id)!!
        assertEquals(IMPORT_STATE_PENDING, row.state)
        assertNull(row.reviewImportId)
        assertNull(row.progressPath)
        assertFalse(row.reviewExpired)
        assertEquals(1L, dao.intake[INTAKE_IMPORT]?.total, "sendAgain never double-counts intake")

        // Stale confirm after sendAgain is discarded cleanly.
        assertEquals(ImportChange.REFUSED, store.reconcileConfirmed(id, "20261122_121000", "A"))
        assertTrue(Files.exists(root.resolve(id).resolve("payload")))

        // Re-pair to a different instance resets ready_to_review and review_expired items back to pending.
        assertEquals(ImportChange.DONE, store.beginExchange(id, "A", "2.0.99"))
        assertEquals(
            ImportChange.DONE,
            store.recordReviewRequired(id, "20261122_121500", "import_preview_required", "confirmation_required", null, "A"),
        )
        assertEquals(0, store.resetReviewItemsForInstanceChange("A"))
        assertEquals(IMPORT_STATE_READY_TO_REVIEW, dao.byId(id)?.state)
        assertEquals(1, store.resetReviewItemsForInstanceChange("B"))
        assertEquals(IMPORT_STATE_PENDING, dao.byId(id)?.state)
        assertNull(dao.byId(id)?.reviewInstanceId)
    }

    @Test
    fun failedInventoryPreservesBothPublishedBytesAndOrphanUntilRecovery() = withTempDir { root ->
        val dao = InMemoryImportDao()
        val store = ImportCustodyStore(root, dao)
        val id = published(store, root)
        val payload = root.resolve(id).resolve("payload")
        val expected = Files.readAllBytes(payload)
        val orphan = Files.createDirectory(root.resolve("orphan"))
        dao.failInventory = true
        store.recover()
        assertTrue(Files.exists(orphan))
        assertTrue(expected.contentEquals(Files.readAllBytes(payload)))
        dao.failInventory = false
        store.recover()
        assertFalse(Files.exists(orphan))
        assertTrue(expected.contentEquals(Files.readAllBytes(payload)))
        assertEquals(IMPORT_STATE_PENDING, dao.byId(id)?.state)
    }

    @Test
    fun receiptFailureKeepsBytesAndSuccessfulRetrySurvivesRestartOnlyAtItsJournal() = withTempDir { root ->
        val dao = InMemoryImportDao()
        val store = ImportCustodyStore(root, dao)
        val id = published(store, root)
        val receipt = "20261202_141200"
        dao.throwOnRecentPut = true
        assertEquals(ImportChange.REFUSED, store.recordDelivered(id, "A", receipt))
        store.finish()
        assertTrue(Files.exists(root.resolve(id).resolve("payload")))
        dao.throwOnRecentPut = false
        assertEquals(ImportChange.DONE, store.recordDelivered(id, "A", receipt))
        store.finish()
        val restarted = ImportCustodyStore(root, dao)
        assertEquals(ImportHandoffStatus("delivered", importId = receipt), restarted.handoffStatus(id, "A"))
        assertEquals("gone", restarted.handoffStatus(id, "B").state)
    }

    @Test
    fun recentReceiptsPruneAfter24HoursCapAtFiveAndKeep256EntryHandoffLookup() = withTempDir { root ->
        val dao = InMemoryImportDao()
        var now = 1_000_000L
        val store = ImportCustodyStore(root = root, dao = dao, clock = { now })
        val deliveredIds = mutableListOf<String>()
        for (i in 1..7) {
            now = 1_000_000L + i * 1_000L
            val id = published(store, root)
            deliveredIds += id
            assertEquals(ImportChange.DONE, store.beginExchange(id, "A", "2.0.99"))
            val ts = if (i == 7) null else "20261122_12000$i"
            assertEquals(ImportChange.DONE, store.recordDelivered(id, "A", ts))
            store.finish()
        }

        // UI recentReceipts caps at 5 newest; item 7 with null importId still renders calmly.
        val recent = store.recentReceipts("A")
        assertEquals(5, recent.size)
        assertEquals(deliveredIds.reversed().take(5), recent.map { it.id })
        assertNull(recent.first().importId)

        // All 7 items remain in high-cap in-memory handoff lookup!
        deliveredIds.forEach { id ->
            assertEquals("delivered", store.handoffStatus(id, "A").state)
        }

        // Advance past 24 hours: pruned on read.
        now = 1_000_000L + 7_000L + RECENT_RECEIPT_WINDOW_MS + 1L
        assertTrue(store.recentReceipts("A").isEmpty())
    }

    @Test
    fun countWaitingImportsCountsPendingAndAutoRetryingAttentionOnly() {
        val pending = createRow("p1", state = IMPORT_STATE_PENDING)
        val backedOffPending = createRow("p2", state = IMPORT_STATE_PENDING).copy(
            backoffInstanceId = "A",
            attemptCount = 2,
            nextAttemptAt = 9_999_999L,
        )
        val elsewhereAttention = createRow("att-other-journal", state = IMPORT_STATE_ATTENTION).copy(
            attentionInstanceId = "B",
            attentionJournalVersion = "2.0.52",
            attentionReasonCode = "import_metadata_failed",
        )
        val olderVersionAttention = createRow("att-old-version", state = IMPORT_STATE_ATTENTION).copy(
            attentionInstanceId = "A",
            attentionJournalVersion = "2.0.51",
            attentionReasonCode = "import_metadata_failed",
        )
        val hereAttention = createRow("att-here", state = IMPORT_STATE_ATTENTION).copy(
            attentionInstanceId = "A",
            attentionJournalVersion = "2.0.52",
            attentionReasonCode = "import_metadata_failed",
        )
        val herePreviewAttention = createRow("att-preview", state = IMPORT_STATE_ATTENTION).copy(
            attentionInstanceId = "A",
            attentionJournalVersion = "2.0.51",
            attentionReasonCode = "import_preview_required",
        )
        val localAttention = createRow("att-local", state = IMPORT_STATE_ATTENTION)
        val readyToReview = createRow("review", state = IMPORT_STATE_READY_TO_REVIEW)
        val reviewExpired = createRow("expired", state = IMPORT_STATE_REVIEW_EXPIRED)
        val delivered = createRow("done", state = IMPORT_STATE_DELIVERED)

        val all = listOf(
            pending,
            backedOffPending,
            elsewhereAttention,
            olderVersionAttention,
            hereAttention,
            herePreviewAttention,
            localAttention,
            readyToReview,
            reviewExpired,
            delivered,
        )

        assertEquals(4, countWaitingImports(all, instance = "A", journalVersion = "2.0.52"))
        assertEquals(0, countWaitingImports(listOf(hereAttention, herePreviewAttention, localAttention, readyToReview, reviewExpired, delivered), instance = "A", journalVersion = "2.0.52"))
    }

    @Test
    fun clearRetryScheduleClearsNextAttemptAtWhilePreservingAttemptCountAndSkippingInFlight() = withTempDir { root ->
        val dao = InMemoryImportDao()
        val now = 1_000_000L
        val store = ImportCustodyStore(root = root, dao = dao, clock = { now })

        val idWaiting = store.begin("file")!!
        val sizeWaiting = writePayload(root, idWaiting)
        assertTrue(store.publish(idWaiting, "wait.txt", "text/plain", sizeWaiting))
        assertTrue(store.markRetry(idWaiting, "A", now))
        assertTrue(store.markRetry(idWaiting, "A", now + 1))

        val idInFlight = store.begin("file")!!
        val sizeInFlight = writePayload(root, idInFlight)
        assertTrue(store.publish(idInFlight, "flight.txt", "text/plain", sizeInFlight))
        assertTrue(store.markRetry(idInFlight, "A", now))
        assertEquals(ImportChange.DONE, store.beginExchange(idInFlight, "A", "2.0.52"))

        assertTrue(store.eligible("A", "2.0.52", now + 2, 10).isEmpty())

        assertEquals(1, store.clearRetrySchedule())

        val waitingRow = dao.byId(idWaiting)!!
        assertNull(waitingRow.nextAttemptAt)
        assertEquals(2, waitingRow.attemptCount)
        assertEquals("A", waitingRow.backoffInstanceId)
        assertEquals(listOf(idWaiting), store.eligible("A", "2.0.52", now + 2, 10).map { it.id })

        val inFlightRow = dao.byId(idInFlight)!!
        assertNotNull(inFlightRow.nextAttemptAt)
        store.endExchange(idInFlight)

        // A subsequent failure continues the backoff ladder from attemptCount = 2 -> 3.
        assertTrue(store.markRetry(idWaiting, "A", now + 2))
        assertEquals(3, dao.byId(idWaiting)!!.attemptCount)
    }

    @Test
    fun earliestBackoffAtPicksSoonestFutureDeliverableRowForInstance() = withTempDir { root ->
        val dao = InMemoryImportDao()
        val now = 1_000_000L
        val store = ImportCustodyStore(root = root, dao = dao, clock = { now })

        val idLong = store.begin("file")!!
        val sizeLong = writePayload(root, idLong)
        assertTrue(store.publish(idLong, "long.txt", "text/plain", sizeLong))
        assertTrue(store.markRetry(idLong, "A", now))
        assertTrue(store.markRetry(idLong, "A", now)) // attempt 2 -> now + 30_000L

        val idShort = store.begin("file")!!
        val sizeShort = writePayload(root, idShort)
        assertTrue(store.publish(idShort, "short.txt", "text/plain", sizeShort))
        assertTrue(store.markRetry(idShort, "A", now + 1_000L)) // attempt 1 -> now + 16_000L

        val idCaptioned = store.begin("file")!!
        val sizeCap = writePayload(root, idCaptioned)
        Files.write(root.resolve(".staging").resolve(idCaptioned).resolve("caption.txt"), "note".toByteArray())
        assertTrue(store.publish(idCaptioned, "cap.jpg", "image/jpeg", sizeCap))
        assertTrue(store.markRetry(idCaptioned, "A", now - 5_000L)) // attempt 1 -> now + 10_000L

        assertEquals(now + 10_000L, store.earliestBackoffAt("A", now))
        assertEquals(
            now + 16_000L,
            store.earliestBackoffAt("A", now) { hasCaption, hasSavedProgress -> hasSavedProgress || !hasCaption },
        )
        assertNull(store.earliestBackoffAt("B", now))
        assertNull(store.earliestBackoffAt("A", now + 30_000L))
    }

    @Test
    fun resumableUploadProgressPersistsConfirmedOffsetResetsBackoffAndEmitsHandoffStatus() = withTempDir { root ->
        val dao = InMemoryImportDao()
        val now = 2_000_000L
        val store = ImportCustodyStore(root = root, dao = dao, clock = { now })
        val events = mutableListOf<ImportUploadProgressEvent>()
        val listener: (ImportUploadProgressEvent) -> Unit = { events.add(it) }
        ImportCustodyStore.addProgressListener(listener)
        try {
            val id = store.begin("file")!!
            val payload = ByteArray(1024) { it.toByte() }
            val size = writePayload(root, id, payload)
            assertTrue(store.publish(id, "archive.zip", "application/zip", size))
            assertTrue(store.recordPayloadSha256(id, "a".repeat(64)))

            // Non-resumable retry keeps 15s backoff.
            assertTrue(store.markRetry(id, "inst-a", now))
            assertEquals(now + 15_000L, dao.byId(id)!!.nextAttemptAt)

            assertEquals(ImportChange.DONE, store.beginExchange(id, "inst-a", "2.1.0"))
            assertTrue(store.recordUploadProgress(id, "upl_01", "inst-a", 256L, phase = "sending", resuming = true))

            val desc = store.item(id)!!
            assertEquals("a".repeat(64), desc.payloadSha256)
            assertEquals("upl_01", desc.uploadId)
            assertEquals("inst-a", desc.uploadInstanceId)
            assertEquals(256L, desc.uploadOffset)
            assertTrue(desc.uploadResumable)

            // Confirmed progress resets retry backoff.
            assertEquals(0, dao.byId(id)!!.attemptCount)
            assertNull(dao.byId(id)!!.nextAttemptAt)

            val activeListItem = store.items("inst-a", "2.1.0").single()
            assertEquals("sending", activeListItem.uploadPhase)
            assertEquals(256L, activeListItem.uploadOffset)
            assertTrue(activeListItem.uploadResumable)
            assertTrue(activeListItem.resuming)

            val sendingStatus = store.handoffStatus(id, "A")
            assertEquals("uploading", sendingStatus.state)
            assertEquals("phone", sendingStatus.deviceNoun)
            assertEquals(256L, sendingStatus.bytesSent)
            assertEquals(1024L, sendingStatus.bytesTotal)
            assertEquals(true, sendingStatus.resumable)
            assertEquals("sending", sendingStatus.phase)

            store.recordUploadPhase(id, "checking")
            assertEquals("checking", store.handoffStatus(id, "A").phase)
            assertEquals("checking", store.items("inst-a", "2.1.0").single().uploadPhase)

            // Pause exchange: resumable retry uses 1s chunk retry ladder (deterministic midpoint jitter = 0.5).
            assertTrue(store.markRetry(id, "inst-a", now, jitterUnit = 0.5))
            assertEquals(now + 1_000L, dao.byId(id)!!.nextAttemptAt)
            store.endExchange(id)

            val pausedItem = store.items("inst-a", "2.1.0").single()
            assertFalse(pausedItem.inFlight)
            assertEquals("paused", pausedItem.uploadPhase)
            assertEquals(256L, pausedItem.uploadOffset)

            val pausedStatus = store.handoffStatus(id, "A")
            assertEquals("waiting", pausedStatus.state)
            assertEquals(256L, pausedStatus.bytesSent)
            assertEquals(1024L, pausedStatus.bytesTotal)
            assertEquals(true, pausedStatus.resumable)
            assertEquals("paused", pausedStatus.phase)

            assertTrue(events.any { it.itemId == id && it.bytesSent == 256L && it.phase == "sending" })
            assertTrue(events.any { it.itemId == id && it.phase == "checking" })
            assertTrue(events.any { it.itemId == id && it.phase == "paused" })
        } finally {
            ImportCustodyStore.removeProgressListener(listener)
        }
    }

    @Test
    fun pairingSwitchDiscardsUploadSessionAndRetainsLocalFileAndSha256() = withTempDir { root ->
        val dao = InMemoryImportDao()
        val store = ImportCustodyStore(root = root, dao = dao, clock = { 1_000L })

        val idA = store.begin("file")!!
        val sizeA = writePayload(root, idA, ByteArray(512) { 7 })
        assertTrue(store.publish(idA, "big-a.zip", "application/zip", sizeA))
        assertTrue(store.recordPayloadSha256(idA, "b".repeat(64)))
        assertTrue(store.recordUploadProgress(idA, "upl_a", "inst-a", 128L))
        assertTrue(store.markRetry(idA, "inst-a", 1_000L, jitterUnit = 0.5))

        val idB = store.begin("file")!!
        val sizeB = writePayload(root, idB, ByteArray(512) { 9 })
        assertTrue(store.publish(idB, "big-b.zip", "application/zip", sizeB))
        assertTrue(store.recordUploadProgress(idB, "upl_b", "inst-b", 64L))

        assertEquals(1, store.resetUploadSessionsForInstanceChange("inst-b"))

        val resetA = store.item(idA)!!
        assertNull(resetA.uploadId)
        assertNull(resetA.uploadInstanceId)
        assertEquals(0L, resetA.uploadOffset)
        assertFalse(resetA.uploadResumable)
        assertEquals("b".repeat(64), resetA.payloadSha256)
        assertTrue(Files.exists(resetA.payloadPath))
        assertNull(dao.byId(idA)!!.nextAttemptAt)

        val keptB = store.item(idB)!!
        assertEquals("upl_b", keptB.uploadId)
        assertEquals("inst-b", keptB.uploadInstanceId)
        assertEquals(64L, keptB.uploadOffset)
        assertTrue(keptB.uploadResumable)

        // Defense in depth: beginExchange on another instance also clears any foreign upload session.
        assertEquals(ImportChange.DONE, store.beginExchange(idB, "inst-c", "2.1.0"))
        val clearedOnBegin = store.item(idB)!!
        assertNull(clearedOnBegin.uploadId)
        assertEquals(0L, clearedOnBegin.uploadOffset)
        assertFalse(clearedOnBegin.uploadResumable)
        store.endExchange(idB)
    }

    @Test
    fun journalFullPreservesUploadSessionWhileExpiredAndIntegrityClearIt() = withTempDir { root ->
        val dao = InMemoryImportDao()
        val store = ImportCustodyStore(root = root, dao = dao, clock = { 1_000L })

        val idFull = store.begin("file")!!
        val sizeFull = writePayload(root, idFull, ByteArray(256) { 1 })
        assertTrue(store.publish(idFull, "full.zip", "application/zip", sizeFull))
        assertEquals(ImportChange.DONE, store.beginExchange(idFull, "inst-a", "2.1.0"))
        assertTrue(store.recordUploadProgress(idFull, "upl_full", "inst-a", 128L))
        assertEquals(
            ImportChange.DONE,
            store.recordAttention(idFull, "journal storage full", "insufficient_journal_space", null, "inst-a", "2.1.0"),
        )
        assertEquals("upl_full", store.item(idFull)!!.uploadId)
        assertEquals(128L, store.item(idFull)!!.uploadOffset)
        assertTrue(store.handoffStatus(idFull, "inst-a").retryable == true)

        // Retrying after freeing journal space preserves the upload session so it can resume.
        assertEquals(ImportChange.DONE, store.retry(idFull))
        assertEquals("upl_full", store.item(idFull)!!.uploadId)
        assertEquals(128L, store.item(idFull)!!.uploadOffset)

        // Integrity mismatch and expired upload clear the upload session while remaining retryable.
        val idMismatch = store.begin("file")!!
        val sizeMismatch = writePayload(root, idMismatch, ByteArray(256) { 2 })
        assertTrue(store.publish(idMismatch, "bad.zip", "application/zip", sizeMismatch))
        assertEquals(ImportChange.DONE, store.beginExchange(idMismatch, "inst-a", "2.1.0"))
        assertTrue(store.recordUploadProgress(idMismatch, "upl_bad", "inst-a", 256L))
        assertEquals(
            ImportChange.DONE,
            store.recordAttention(idMismatch, "checksum mismatch", "whole_file_checksum_mismatch", null, "inst-a", "2.1.0"),
        )
        assertNull(store.item(idMismatch)!!.uploadId)
        assertEquals(0L, store.item(idMismatch)!!.uploadOffset)
        assertTrue(store.handoffStatus(idMismatch, "inst-a").retryable == true)
        assertTrue(Files.exists(store.item(idMismatch)!!.payloadPath))
    }

    @Test
    fun cancelInFlightSignalsAndCompletesWhilePausedCancelRemovesImmediately() = withTempDir { root ->
        val dao = InMemoryImportDao()
        val store = ImportCustodyStore(root = root, dao = dao, clock = { 1_000L })

        val idActive = store.begin("file")!!
        val sizeActive = writePayload(root, idActive, ByteArray(128) { 3 })
        assertTrue(store.publish(idActive, "active.zip", "application/zip", sizeActive))
        assertEquals(ImportChange.DONE, store.beginExchange(idActive, "inst-a", "2.1.0"))
        assertTrue(store.recordUploadProgress(idActive, "upl_active", "inst-a", 64L))

        val inFlightCancel = store.requestCancel(idActive)
        assertEquals(ImportCancelResult.SignalledInFlight("upl_active", "inst-a"), inFlightCancel)
        assertTrue(store.isCancelRequested(idActive))
        assertNotNull(dao.byId(idActive))

        assertEquals(ImportChange.DONE, store.completeCancelled(idActive))
        assertNull(dao.byId(idActive))
        assertFalse(Files.exists(root.resolve(idActive)))
        assertFalse(store.isInFlight(idActive))
        assertFalse(store.isCancelRequested(idActive))

        val idPaused = store.begin("file")!!
        val sizePaused = writePayload(root, idPaused, ByteArray(128) { 4 })
        assertTrue(store.publish(idPaused, "paused.zip", "application/zip", sizePaused))
        assertTrue(store.recordUploadProgress(idPaused, "upl_paused", "inst-a", 64L))

        val pausedCancel = store.requestCancel(idPaused)
        assertEquals(ImportCancelResult.RemovedLocally("upl_paused", "inst-a", sizePaused), pausedCancel)
        assertNull(dao.byId(idPaused))
        assertFalse(Files.exists(root.resolve(idPaused)))
    }

    @Test
    fun markLocalUnreadableTransitionsToLocalAttentionAndClearsUploadSession() = withTempDir { root ->
        val dao = InMemoryImportDao()
        val store = ImportCustodyStore(root = root, dao = dao, clock = { 1_000L })

        val id = store.begin("file")!!
        val size = writePayload(root, id, ByteArray(128) { 5 })
        assertTrue(store.publish(id, "vanished.zip", "application/zip", size))
        assertEquals(ImportChange.DONE, store.beginExchange(id, "inst-a", "2.1.0"))
        assertTrue(store.recordUploadProgress(id, "upl_gone", "inst-a", 64L))

        assertEquals(ImportChange.DONE, store.markLocalUnreadable(id, "local copy unreadable"))
        assertFalse(store.isInFlight(id))
        val row = dao.byId(id)!!
        assertEquals(IMPORT_STATE_ATTENTION, row.state)
        assertEquals("missing_copy", row.attentionKind)
        assertNull(row.attentionInstanceId)
        assertNull(row.uploadId)
        assertEquals(0L, row.uploadOffset)
        assertFalse(row.uploadResumable)
        assertTrue(store.eligible("inst-a", "2.1.0", 2_000L, 10).isEmpty())
        assertEquals(ImportAttentionScope.LOCAL, store.items("inst-a", "2.1.0").single().scope)
        assertEquals(false, store.handoffStatus(id, "A").retryable)
    }

    @Test
    fun eligibleExcludesInFlightItemsHeldByAnotherDeliveryLane() = withTempDir { root ->
        val dao = InMemoryImportDao()
        val uidtStore = ImportCustodyStore(root = root, dao = dao, clock = { 1_000L })
        val workerStore = ImportCustodyStore(root = root, dao = dao, clock = { 1_000L })

        val id = uidtStore.begin("file")!!
        val size = writePayload(root, id, ByteArray(128) { 9 })
        assertTrue(uidtStore.publish(id, "large.zip", "application/zip", size))
        assertEquals(listOf(id), workerStore.eligible("inst-a", "2.1.0", 1_000L, 10).map { it.id })

        assertEquals(ImportChange.DONE, uidtStore.beginExchange(id, "inst-a", "2.1.0"))
        assertTrue(
            workerStore.eligible("inst-a", "2.1.0", 1_000L, 10).isEmpty(),
            "in-flight UIDT item must not appear deliverable to concurrent SyncWorker runs",
        )

        uidtStore.endExchange(id)
        assertEquals(listOf(id), workerStore.eligible("inst-a", "2.1.0", 1_000L, 10).map { it.id })
    }

    @Test
    fun recentReceiptOutcomesPersistClearOnRedeliveryAndFailClosedOnCorruption() = withTempDir { root ->
        val dao = InMemoryImportDao()
        var now = 1_000_000L
        val store = ImportCustodyStore(root = root, dao = dao, clock = { now })

        val id = published(store, root)
        assertEquals(ImportChange.DONE, store.beginExchange(id, "A", "2.0.99"))
        assertEquals(ImportChange.DONE, store.recordDelivered(id, "A", "20261213_100000"))
        store.finish()

        // Default is ARRIVED.
        assertEquals(ImportRecentReceiptOutcome.ARRIVED, store.recentReceipts("A").single().outcome)
        assertEquals(listOf("20261213_100000"), store.recentReceiptCandidates("A").map { it.importId })

        // Persist COMPLETED, verify idempotency, verify cross-instance isolation.
        assertTrue(store.updateRecentReceiptOutcome(id, "20261213_100000", "A", ImportRecentReceiptOutcome.COMPLETED))
        assertFalse(store.updateRecentReceiptOutcome(id, "20261213_100000", "A", ImportRecentReceiptOutcome.COMPLETED))
        assertFalse(store.updateRecentReceiptOutcome(id, "20261213_100000", "B", ImportRecentReceiptOutcome.FAILED))
        assertEquals(ImportRecentReceiptOutcome.COMPLETED, store.recentReceipts("A").single().outcome)

        // Clear back to ARRIVED (e.g. 404).
        assertTrue(store.updateRecentReceiptOutcome(id, "20261213_100000", "A", ImportRecentReceiptOutcome.ARRIVED))
        assertEquals(ImportRecentReceiptOutcome.ARRIVED, store.recentReceipts("A").single().outcome)

        // Persist FAILED, then corrupt sidecar -> fails closed to ARRIVED without breaking recentReceipts().
        assertTrue(store.updateRecentReceiptOutcome(id, "20261213_100000", "A", ImportRecentReceiptOutcome.FAILED))
        assertEquals(ImportRecentReceiptOutcome.FAILED, store.recentReceipts("A").single().outcome)
        java.nio.file.Files.write(root.resolve("recent-receipt-outcomes.v1"), "corrupt-line\n".toByteArray())
        assertEquals(ImportRecentReceiptOutcome.ARRIVED, store.recentReceipts("A").single().outcome)

        // Re-delivering the same receipt ID resets any prior outcome back to ARRIVED.
        assertTrue(store.updateRecentReceiptOutcome(id, "20261213_100000", "A", ImportRecentReceiptOutcome.COMPLETED))
        assertEquals(ImportRecentReceiptOutcome.COMPLETED, store.recentReceipts("A").single().outcome)
        dao.insert(createRow(id, state = IMPORT_STATE_PENDING))
        now += 1_000L
        assertEquals(ImportChange.DONE, store.beginExchange(id, "A", "2.0.99"))
        assertEquals(ImportChange.DONE, store.recordDelivered(id, "A", "20261213_100001"))
        store.finish()
        assertEquals(ImportRecentReceiptOutcome.ARRIVED, store.recentReceipts("A").single().outcome)
    }

    private fun createRow(
        id: String,
        state: String = "pending",
        createdAt: Long = 1000L,
    ): ImportItemRow =
        ImportItemRow(
            id = id,
            payloadKind = "file",
            displayName = "name-$id",
            mime = "text/plain",
            byteSize = 10L,
            state = state,
            createdAt = createdAt,
            progressPath = null,
            progressTimestamp = null,
            progressInstanceId = null,
            backoffInstanceId = null,
            attemptCount = 0,
            nextAttemptAt = null,
            attentionError = null,
            attentionReasonCode = null,
            attentionKind = null,
            attentionInstanceId = null,
            attentionJournalVersion = null,
        )

    @Test
    fun anUploadUnderWayHoldsTheRestOnlyForAnotherJournal() {
        val root = Files.createTempDirectory("import-same-journal")
        try {
            val dao = InMemoryImportDao()
            val store = ImportCustodyStore(root, dao)
            val id = publishFile(store, root, 1024)
            assertEquals(ImportChange.DONE, store.beginExchange(id, "here", "2.1.0"))
            try {
                // Sent whole, it has no saved upload to say which journal it is with.
                assertTrue(store.prepareForJournal("here"))
                assertFalse(store.prepareForJournal("elsewhere"))
                assertTrue(store.recordUploadProgress(id, "upl", "here", 256L))
                assertTrue(store.prepareForJournal("here"))
                assertFalse(store.prepareForJournal("elsewhere"))
                assertEquals("upl", dao.byId(id)!!.uploadId)
                assertEquals(256L, dao.byId(id)!!.uploadOffset)
            } finally {
                store.endExchange(id)
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun recordingARetryNeverPutsBackAnOlderUploadOffset() {
        val root = Files.createTempDirectory("import-retry-race")
        try {
            val rows = InMemoryImportDao()
            val betweenReadAndWrite = java.util.concurrent.atomic.AtomicReference<(() -> Unit)?>(null)
            val dao = object : ImportDao by rows {
                override fun byId(id: String): ImportItemRow? =
                    rows.byId(id).also { betweenReadAndWrite.getAndSet(null)?.invoke() }
            }
            val store = ImportCustodyStore(root, dao)
            val id = publishFile(store, root, 1024)
            assertTrue(store.recordUploadProgress(id, "upl", "here", 256L))

            lateinit var upload: Thread
            betweenReadAndWrite.set {
                upload = thread { store.recordUploadProgress(id, "upl", "here", 512L) }
                // Time enough for the offset to land here if nothing holds it back.
                upload.join(500)
            }
            assertTrue(store.markRetry(id, "here", 10_000L))
            upload.join(5_000)

            assertEquals(512L, rows.byId(id)!!.uploadOffset)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    private fun publishFile(store: ImportCustodyStore, root: Path, size: Int): String {
        val id = store.begin("file")!!
        Files.write(root.resolve(".staging").resolve(id).resolve("payload"), ByteArray(size))
        assertTrue(store.publish(id, "file.bin", "application/octet-stream", size.toLong()))
        return id
    }
}
