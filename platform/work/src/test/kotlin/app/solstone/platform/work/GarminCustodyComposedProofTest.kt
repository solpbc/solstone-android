// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.work

import app.solstone.core.model.QueueState
import app.solstone.core.observer.ObserverIngestClient
import app.solstone.core.observer.SegmentReconciler
import app.solstone.core.pl.HttpResponse
import app.solstone.core.sources.WATCH_STREAM
import app.solstone.core.watch.courier.CourierBundleHeader
import app.solstone.core.watch.courier.CourierFilePayload
import app.solstone.core.watch.courier.DecodedBundle
import app.solstone.core.watch.courier.GarminSlabSpool
import app.solstone.core.watch.courier.GarminSlv3Protocol
import app.solstone.core.watch.courier.WatchCourierProtocol
import app.solstone.platform.persistence.room.ConfirmedCopyFinisher
import app.solstone.platform.persistence.room.EventRow
import app.solstone.platform.persistence.room.SegmentDaoWithoutIntake
import app.solstone.platform.persistence.room.SegmentFileRow
import app.solstone.platform.persistence.room.SegmentRow
import app.solstone.platform.persistence.room.SyncStateRow
import app.solstone.platform.persistence.room.WatchBundleReceiptRow
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * End-to-end JVM custody proof for Garmin SLV3 slabs -> GarminSlabSpool -> WatchCustodyPublisher:
 * verifies watch-audio source identity, audio.ogg/audio/ogg spooling, midnight watch-clock keys,
 * oldest-first drain ordering, pairing-agnostic custody (homeInstanceId = null), and crash recovery.
 */
class GarminCustodyComposedProofTest {

    private class InMemorySegmentDao : SegmentDaoWithoutIntake() {
        val segments = mutableMapOf<String, SegmentRow>()
        val files = mutableMapOf<String, MutableList<SegmentFileRow>>()
        val receipts = mutableMapOf<String, WatchBundleReceiptRow>()

        override fun insertReceipt(receipt: WatchBundleReceiptRow) {
            receipts[receipt.bundleId] = receipt
        }

        override fun receiptByBundleId(bundleId: String): WatchBundleReceiptRow? = receipts[bundleId]

        override fun insertSegment(segment: SegmentRow) {
            segments[segment.id] = segment
        }

        override fun insertFiles(files: List<SegmentFileRow>) {
            files.forEach { f -> this.files.getOrPut(f.segmentId) { mutableListOf() }.add(f) }
        }

        override fun insertEvents(events: List<EventRow>) = Unit

        override fun segmentsByState(state: QueueState): List<SegmentRow> =
            segments.values.filter { it.state == state }

        override fun segmentsForDrain(stream: String): List<SegmentRow> =
            segments.values.filter {
                it.stream == stream &&
                    (it.state == QueueState.SEALED || it.state == QueueState.UPLOADING || it.state == QueueState.FAILED)
            }.sortedWith(compareBy({ it.sealedAt }, { it.id }))

        override fun segmentsByDay(day: String): List<SegmentRow> =
            segments.values.filter { it.day == day }

        override fun segmentById(id: String): SegmentRow? = segments[id]
        override fun duplicateBySha256(sha256: String): List<SegmentFileRow> = emptyList()
        override fun filesBySegmentId(segmentId: String): List<SegmentFileRow> = files[segmentId].orEmpty()
        override fun recordAttempt(id: String, attempts: Int, at: Long, homeInstanceId: String?): Int = 1
        override fun recordUploaded(id: String): Int = 1
        override fun recordFailure(id: String, code: Int?, error: String?): Int = 1
        override fun upsertSyncState(row: SyncStateRow) = Unit
        override fun syncState(): SyncStateRow? = null
        override fun pendingCount(stream: String, homeInstanceId: String?): Int =
            segments.values.count {
                it.stream == stream &&
                    (it.state == QueueState.SEALED || it.state == QueueState.UPLOADING || it.state == QueueState.FAILED)
            }
        override fun pendingSourceIds(stream: String, homeInstanceId: String?): List<String> = emptyList()
        override fun segmentState(id: String): QueueState? = segments[id]?.state
        override fun updateState(id: String, state: QueueState): Int {
            val cur = segments[id] ?: return 0
            segments[id] = cur.copy(state = state)
            return 1
        }
        override fun deleteFilesBySegmentId(segmentId: String): Int {
            files.remove(segmentId)
            return 1
        }
        override fun deleteFilesBySegmentIds(segmentIds: List<String>): Int {
            segmentIds.forEach { files.remove(it) }
            return 1
        }
    }

    @Test
    fun garminSlv3SlabsCommitAtomicallyToWatchAudioCustodyAcrossMidnight() {
        val root = Files.createTempDirectory("garmin-custody-proof")
        try {
            val slabDir = root.resolve("garmin_slabs").toFile()
            val spoolDir = root.resolve("spool")
            val stagingDir = root.resolve("staging")
            val dao = InMemorySegmentDao()
            val publisher = WatchCustodyPublisher(spoolDir, stagingDir, dao)
            var followUpCount = 0

            val spool = GarminSlabSpool(slabDir) { bundle ->
                when (publisher.publishDecoded(bundle) { followUpCount++ }) {
                    is PublishBundleResult.Ack -> GarminSlabSpool.CommitOutcome.Committed
                    is PublishBundleResult.Conflict -> GarminSlabSpool.CommitOutcome.Conflict
                    is PublishBundleResult.VersionMismatch,
                    is PublishBundleResult.Rejected,
                    -> GarminSlabSpool.CommitOutcome.Failed("rejected")
                }
            }

            // Segment 1: 2026-11-27 23:58:00 -07:00 (2026-11-28T06:58:00Z), 300s full segment
            val seg1Epoch = 1795849080L
            val ogg1a = byteArrayOf(0x4F, 0x67, 0x67, 0x53, 0x00, 0x02) + ByteArray(64) { (it + 1).toByte() }
            val ogg1b = ByteArray(64) { (it + 65).toByte() }
            val s0 = GarminSlv3Protocol.encodeSlv3(GarminSlv3Protocol.FLAG_SEG_START, 1, 0L, seg1Epoch, -420, 0L, ogg1a)
            val s1 = GarminSlv3Protocol.encodeSlv3(
                GarminSlv3Protocol.FLAG_SEG_END or GarminSlv3Protocol.FLAG_ACK_REQ,
                1, 1L, seg1Epoch, -420, 300_000L, ogg1b,
            )

            // Segment 2: 2026-11-28 00:03:00 -07:00 (after midnight!), 90s partial stop
            val seg2Epoch = seg1Epoch + 300L
            val ogg2 = byteArrayOf(0x4F, 0x67, 0x67, 0x53, 0x00, 0x02) + ByteArray(48) { (it + 100).toByte() }
            val s2 = GarminSlv3Protocol.encodeSlv3(
                GarminSlv3Protocol.FLAG_SEG_START or GarminSlv3Protocol.FLAG_SEG_END or
                    GarminSlv3Protocol.FLAG_SEG_PARTIAL or GarminSlv3Protocol.FLAG_ACK_REQ,
                2, 2L, seg2Epoch, -420, 88_000L, ogg2,
            )

            assertEquals(0L, spool.onSlab(3646641882L, s0).ackSeq)
            val res1 = spool.onSlab(3646641882L, s1)
            assertEquals(1L, res1.ackSeq)
            assertEquals(1, res1.segmentsCommitted)

            val res2 = spool.onSlab(3646641882L, s2)
            assertEquals(2L, res2.ackSeq)
            assertEquals(1, res2.segmentsCommitted)
            assertEquals(2, followUpCount)

            // Verify oldest-first drain order across midnight boundary (strict YYYYMMDD)
            val drainOrder = dao.segmentsForDrain(WATCH_STREAM)
            assertEquals(2, drainOrder.size)
            assertEquals("20261127", drainOrder[0].day)
            assertEquals("235800_300", drainOrder[0].segment)
            assertEquals("20261128", drainOrder[1].day)
            assertEquals("000300_90", drainOrder[1].segment)

            // Held material is pairing-agnostic (homeInstanceId == null)
            assertNull(drainOrder[0].homeInstanceId)
            assertNull(drainOrder[1].homeInstanceId)

            // Verify watch-audio source + audio.ogg bytes on disk match watch payload byte-for-byte
            val files0 = dao.filesBySegmentId(drainOrder[0].id)
            assertEquals(1, files0.size)
            assertEquals(WatchCourierProtocol.SOURCE_ID_WATCH_AUDIO, files0[0].sourceId)
            assertEquals("audio.ogg", files0[0].name)
            assertEquals("audio/ogg", files0[0].mediaType)

            val spooledAudio0 = spoolDir.resolve("20261127").resolve(WATCH_STREAM).resolve("235800_300").resolve("audio.ogg")
            assertTrue(Files.isRegularFile(spooledAudio0))
            assertContentEquals(ogg1a + ogg1b, Files.readAllBytes(spooledAudio0))

            // Duplicate re-delivery of s1 produces zero duplicate rows
            val dupRes = spool.onSlab(3646641882L, s1)
            assertEquals(2L, dupRes.ackSeq)
            assertEquals(0, dupRes.segmentsCommitted)
            assertEquals(2, dao.segments.size)

            // Composed drain proof: SegmentReconciler + ObserverIngestClient must send strict YYYYMMDD
            // on both GET /app/devices/ingest/segments/{day} and POST /app/devices/ingest.
            val files1 = dao.filesBySegmentId(drainOrder[1].id)
            val emptySegments = HttpResponse(200, emptyMap(), """{"protocol_version":3,"total":0,"items":[]}""".toByteArray())
            val accept0 = HttpResponse(
                200,
                emptyMap(),
                """{"status":"ok","segment":"235800_300","file_descriptors":[{"submitted":"audio.ogg","written":"audio.ogg","size":${files0[0].byteSize},"sha256":"${files0[0].sha256}","disposition":"written"}]}""".toByteArray(),
            )
            val accept1 = HttpResponse(
                200,
                emptyMap(),
                """{"status":"ok","segment":"000300_90","file_descriptors":[{"submitted":"audio.ogg","written":"audio.ogg","size":${files1[0].byteSize},"sha256":"${files1[0].sha256}","disposition":"written"}]}""".toByteArray(),
            )
            val client = RecordingPlHttpClient(emptySegments, accept0, emptySegments, accept1)
            val report = drainSegments(
                store = RoomDrainStore(dao),
                reconcile = SegmentReconciler(client)::diff,
                ingest = { manifest, fileBytes ->
                    ObserverIngestClient(client) { "garmin-boundary" }.ingest(
                        manifest = manifest,
                        openFile = fileBytes,
                        host = "test-phone",
                        platform = "android",
                    )
                },
                openPayload = { segment, file -> openPayloadFor(spoolDir.toFile(), segment, file) },
                readStoredZone = { segment -> readStoredZoneFor(spoolDir.toFile(), segment) },
                now = { 2000L },
                log = { _, _ -> },
                finisher = ConfirmedCopyFinisher(spoolRoot = spoolDir, dao = dao),
            )
            assertEquals(SyncOutcome.SUCCESS, report.workOutcome)
            assertTrue(report.cleanDrain)

            val reconcilePaths = client.requests.filter { it.method == "GET" }.map { it.path }
            assertEquals(
                listOf(
                    "/app/devices/ingest/segments/20261127?source=watch-audio",
                    "/app/devices/ingest/segments/20261128?source=watch-audio",
                ),
                reconcilePaths,
            )

            val ingestBodies = client.requests.filter { it.method == "POST" }.map { it.body?.decodeToString().orEmpty() }
            assertEquals(2, ingestBodies.size)
            assertTrue(ingestBodies[0].contains("\"day\":\"20261127\""))
            assertTrue(ingestBodies[0].contains("\"segment\":\"235800_300\""))
            assertTrue(ingestBodies[0].contains("\"source\":\"watch-audio\""))
            assertTrue(ingestBodies[0].contains("\"submitted\":\"audio.ogg\""))
            assertTrue(ingestBodies[0].contains("Content-Type: audio/ogg"))
            assertTrue(ingestBodies[0].contains("\"utc_offset_seconds\":-25200"))
            assertTrue(ingestBodies[1].contains("\"day\":\"20261128\""))
            assertTrue(ingestBodies[1].contains("\"segment\":\"000300_90\""))

            // Guardrail: WatchCustodyPublisher.publishDecoded rejects hyphenated YYYY-MM-DD days
            val badBundle = DecodedBundle(
                header = CourierBundleHeader(
                    protocolVersion = WatchCourierProtocol.PROTOCOL_VERSION,
                    bundleId = "garmin-bad-day",
                    day = "2026-11-27",
                    segment = "235800_300",
                    startEpochMs = seg1Epoch * 1000L,
                    endEpochMs = (seg1Epoch + 300L) * 1000L,
                    zoneId = "Etc/GMT+7",
                    utcOffsetSeconds = -25_200,
                    sealGeneration = 3L,
                ),
                bundleSha256 = "0".repeat(64),
                files = listOf(
                    CourierFilePayload(
                        name = "audio.ogg",
                        mediaType = "audio/ogg",
                        sha256 = "0".repeat(64),
                        byteSize = 4L,
                        bytes = byteArrayOf(0x4F, 0x67, 0x67, 0x53),
                    ),
                ),
            )
            assertTrue(publisher.publishDecoded(badBundle) is PublishBundleResult.Rejected)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun garminSlv3LostReplyReplayAndReusedIdConflictsPreserveAllAudioInCustody() {
        fun syntheticPayload(seq: Int, size: Int): ByteArray =
            ByteArray(size) { i -> ((i * 23 + seq) and 0xFF).toByte() }
        fun makeSlab(seq: Int, flags: Int, size: Int = 8192, payload: ByteArray = syntheticPayload(seq, size)): ByteArray =
            GarminSlv3Protocol.encodeSlv3(
                flags = flags,
                segId = 1,
                seq = seq.toLong(),
                segEpochSec = 1_797_000_000L,
                tzOffsetMin = -420,
                relMs = (seq * 2400).toLong(),
                payload = payload,
            )
        fun flipUnsampledByte(data: ByteArray): ByteArray {
            val copy = data.copyOf()
            val idx = 7 // fastTag16 samples index 0 and 546 for 8192 bytes, leaving index 7 unsampled
            copy[idx] = (copy[idx].toInt() xor 0x5A).toByte()
            assertEquals(
                GarminSlv3Protocol.fastTag16(data, 0, data.size),
                GarminSlv3Protocol.fastTag16(copy, 0, copy.size),
            )
            return copy
        }

        // 1. freshRetry through real WatchCustodyPublisher + FileSpoolWriter
        val freshRoot = Files.createTempDirectory("garmin-custody-fresh-retry")
        try {
            val slabDir = freshRoot.resolve("garmin_slabs").toFile()
            val spoolDir = freshRoot.resolve("spool")
            val stagingDir = freshRoot.resolve("staging")
            val dao = InMemorySegmentDao()
            val publisher = WatchCustodyPublisher(spoolDir, stagingDir, dao)
            fun newSpool() = GarminSlabSpool(slabDir) { bundle ->
                when (publisher.publishDecoded(bundle)) {
                    is PublishBundleResult.Ack -> GarminSlabSpool.CommitOutcome.Committed
                    is PublishBundleResult.Conflict -> GarminSlabSpool.CommitOutcome.Conflict
                    is PublishBundleResult.VersionMismatch, is PublishBundleResult.Rejected -> GarminSlabSpool.CommitOutcome.Failed("rejected")
                }
            }
            val first = (0 until 8).map { i ->
                val f = if (i == 0) GarminSlv3Protocol.FLAG_SEG_START else if (i == 7) GarminSlv3Protocol.FLAG_ACK_REQ else 0
                makeSlab(i, f)
            }
            val s1 = newSpool()
            first.forEach { s1.onSlab(1L, it) }
            assertEquals(0, dao.segments.size)

            val s2 = newSpool()
            val replay = first.take(7) + makeSlab(7, GarminSlv3Protocol.FLAG_ACK_REQ or GarminSlv3Protocol.FLAG_MORE_PENDING)
            replay.forEachIndexed { i, slab ->
                val r = s2.onSlab(1L, slab)
                assertTrue(r.ackSeq <= i.toLong())
                assertEquals(0, r.segmentsCommitted)
            }
            val tail = makeSlab(8, GarminSlv3Protocol.FLAG_SEG_END or GarminSlv3Protocol.FLAG_SEG_PARTIAL or GarminSlv3Protocol.FLAG_ACK_REQ, size = 431)
            val end = s2.onSlab(1L, tail)
            assertEquals(8L, end.ackSeq)
            assertEquals(1, dao.segments.size)
            val row = dao.segments.values.single()
            val diskBytes = Files.readAllBytes(spoolDir.resolve(row.day).resolve(WATCH_STREAM).resolve(row.dirSegment).resolve("audio.ogg"))
            val expectedBytes = (0 until 8).fold(ByteArray(0)) { acc, i -> acc + syntheticPayload(i, 8192) } + syntheticPayload(8, 431)
            assertEquals(65_967, diskBytes.size)
            assertContentEquals(expectedBytes, diskBytes)
        } finally {
            freshRoot.toFile().deleteRecursively()
        }

        // 2. changed, changedBG, and split across wakes with restart — both payloads retained with distinct dirSegment leaves
        for (mode in listOf("changed", "changedBG", "splitRestart")) {
            val root = Files.createTempDirectory("garmin-custody-$mode")
            try {
                val slabDir = root.resolve("garmin_slabs").toFile()
                val spoolDir = root.resolve("spool")
                val stagingDir = root.resolve("staging")
                val dao = InMemorySegmentDao()
                val publisher = WatchCustodyPublisher(spoolDir, stagingDir, dao)
                fun newSpool() = GarminSlabSpool(slabDir) { bundle ->
                    when (publisher.publishDecoded(bundle)) {
                        is PublishBundleResult.Ack -> GarminSlabSpool.CommitOutcome.Committed
                        is PublishBundleResult.Conflict -> GarminSlabSpool.CommitOutcome.Conflict
                        is PublishBundleResult.VersionMismatch, is PublishBundleResult.Rejected -> GarminSlabSpool.CommitOutcome.Failed("rejected")
                    }
                }
                val origPayloads = (0 until 8).map { syntheticPayload(it, 8192) }
                val alt1Payload = flipUnsampledByte(origPayloads[1])
                val tailPayload = syntheticPayload(8, 431)

                val s1 = newSpool()
                for (i in 0 until 8) {
                    val f = if (i == 0) GarminSlv3Protocol.FLAG_SEG_START else if (i == 7) GarminSlv3Protocol.FLAG_ACK_REQ else 0
                    s1.onSlab(1L, makeSlab(i, f, payload = origPayloads[i]))
                }
                val bgBit = if (mode == "changedBG") GarminSlv3Protocol.FLAG_BG_ORIGIN else 0
                val s2 = newSpool()
                val r0 = s2.onSlab(1L, makeSlab(0, GarminSlv3Protocol.FLAG_SEG_START or bgBit, payload = origPayloads[0]))
                assertEquals(0L, r0.ackSeq)

                val s3 = if (mode == "splitRestart") newSpool() else s2
                val r1 = s3.onSlab(1L, makeSlab(1, bgBit, payload = alt1Payload))
                assertEquals(1L, r1.ackSeq)
                for (i in 2 until 8) {
                    val f = (if (i == 7) GarminSlv3Protocol.FLAG_ACK_REQ else 0) or bgBit
                    s3.onSlab(1L, makeSlab(i, f, payload = origPayloads[i]))
                }
                val tail = makeSlab(8, GarminSlv3Protocol.FLAG_SEG_END or GarminSlv3Protocol.FLAG_SEG_PARTIAL or GarminSlv3Protocol.FLAG_ACK_REQ or bgBit, payload = tailPayload)
                val end = s3.onSlab(1L, tail)
                assertEquals(8L, end.ackSeq)
                // Repeated ending deduplicates
                val dup = s3.onSlab(1L, tail)
                assertEquals(8L, dup.ackSeq)
                assertEquals(0, dup.segmentsCommitted)

                assertEquals(2, dao.segments.size, "mode=$mode should preserve both recordings")
                val rows = dao.segments.values.sortedBy { it.dirSegment }
                assertTrue(rows[0].dirSegment != rows[1].dirSegment, "mode=$mode distinct dirSegment leaves")
                val stored = rows.map { r ->
                    Files.readAllBytes(spoolDir.resolve(r.day).resolve(WATCH_STREAM).resolve(r.dirSegment).resolve("audio.ogg"))
                }
                val expectedOrig = origPayloads.fold(ByteArray(0)) { a, b -> a + b }
                val expectedAlt = origPayloads[0] + alt1Payload + origPayloads.drop(2).fold(ByteArray(0)) { a, b -> a + b } + tailPayload
                assertTrue(stored.any { it.contentEquals(expectedOrig) }, "mode=$mode kept original partial")
                assertTrue(stored.any { it.contentEquals(expectedAlt) }, "mode=$mode kept diverging full recording")
            } finally {
                root.toFile().deleteRecursively()
            }
        }

        // 3. Double conflict fails closed, withholds ACK, retains staged files
        val dblRoot = Files.createTempDirectory("garmin-custody-dbl-conflict")
        try {
            val slabDir = dblRoot.resolve("garmin_slabs").toFile()
            val spoolDir = dblRoot.resolve("spool")
            val stagingDir = dblRoot.resolve("staging")
            val dao = InMemorySegmentDao()
            val publisher = WatchCustodyPublisher(spoolDir, stagingDir, dao)
            val payloadB = ByteArray(100) { 0x22 }
            val shaB = GarminSlv3Protocol.sha256Hex(payloadB)
            val baseId = GarminSlv3Protocol.deterministicBundleId(1L, 1_797_000_000L, 1)
            val altId = GarminSlv3Protocol.deterministicBundleId(1L, 1_797_000_000L, 1, shaB)
            // Pre-insert conflicting receipts for both baseId and altId (simulating double conflict)
            dao.insertReceipt(WatchBundleReceiptRow(baseId, "0".repeat(64), 1L, "20261211/watch-audio/120000_2", 1_000L))
            dao.insertReceipt(WatchBundleReceiptRow(altId, "f".repeat(64), 1L, "20261211/watch-audio/120000_2__2", 1_000L))

            val spool = GarminSlabSpool(slabDir) { bundle ->
                when (publisher.publishDecoded(bundle)) {
                    is PublishBundleResult.Ack -> GarminSlabSpool.CommitOutcome.Committed
                    is PublishBundleResult.Conflict -> GarminSlabSpool.CommitOutcome.Conflict
                    is PublishBundleResult.VersionMismatch, is PublishBundleResult.Rejected -> GarminSlabSpool.CommitOutcome.Failed("rejected")
                }
            }
            val slabB = makeSlab(0, GarminSlv3Protocol.FLAG_SEG_START or GarminSlv3Protocol.FLAG_SEG_END or GarminSlv3Protocol.FLAG_ACK_REQ, payload = payloadB)
            val res = spool.onSlab(1L, slabB)
            assertEquals(-1L, res.ackSeq)
            assertTrue(!res.shouldAck)
            val staged = slabDir.resolve("dev_1").listFiles()!!.first { it.name.startsWith("seg_") }.resolve("slab_0000000000.bin")
            assertTrue(staged.isFile)
        } finally {
            dblRoot.toFile().deleteRecursively()
        }
    }
}
