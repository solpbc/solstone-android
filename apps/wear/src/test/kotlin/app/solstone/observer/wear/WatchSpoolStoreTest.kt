// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.wear

import app.solstone.core.watch.courier.CodecResult
import app.solstone.core.watch.courier.CourierBundleHeader
import app.solstone.core.watch.courier.CourierFilePayload
import app.solstone.core.watch.courier.TimestampedAudioFrame
import app.solstone.core.watch.courier.WatchBundleReceipt
import app.solstone.core.watch.courier.WatchCourierCodec
import app.solstone.core.watch.courier.WatchCourierProtocol
import app.solstone.observer.wear.spool.WatchSpoolStore
import app.solstone.observer.wear.spool.scanAdtsFrames
import app.solstone.platform.audio.AacAdtsRemuxer
import app.solstone.platform.audio.AacRemux
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.time.ZoneId
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class WatchSpoolStoreTest {
    @Test
    fun storeAndRetrieveAndVerifyReceiptDeletion() {
        val tempDir = Files.createTempDirectory("watch-spool-test").toFile()
        val store = WatchSpoolStore(tempDir)

        val bundleId = "test-bundle-1"
        val audioBytes = byteArrayOf(1, 2, 3, 4)
        val header = CourierBundleHeader(
            protocolVersion = WatchCourierProtocol.PROTOCOL_VERSION,
            bundleId = bundleId,
            day = "20261109",
            segment = "100000_300",
            startEpochMs = Instant.parse("2026-11-09T17:00:00Z").toEpochMilli(),
            endEpochMs = Instant.parse("2026-11-09T17:05:00Z").toEpochMilli(),
            zoneId = "America/Denver",
            utcOffsetSeconds = -25200,
            sealGeneration = 1L,
        )
        val files = listOf(
            CourierFilePayload(
                name = WatchCourierProtocol.FILE_NAME_AUDIO,
                mediaType = WatchCourierProtocol.MEDIA_TYPE_AUDIO,
                sha256 = WatchCourierCodec.sha256Hex(audioBytes),
                byteSize = audioBytes.size.toLong(),
                bytes = audioBytes,
            ),
        )
        val baos = ByteArrayOutputStream()
        WatchCourierCodec.encodeBundle(header, files, baos)
        val bundleBytes = baos.toByteArray()

        val storedFile = store.storeBundle(bundleId, bundleBytes)
        assertTrue(storedFile.exists())
        assertEquals(1, store.listPendingFiles().size)

        val staged = store.getStagedBundle(storedFile)
        assertNotNull(staged)
        assertEquals(bundleId, staged.bundleId)
        assertEquals(1L, staged.sealGeneration)

        // Invalid receipt (different bundleId) must not delete
        val invalidReceipt = WatchBundleReceipt(
            protocolVersion = WatchCourierProtocol.PROTOCOL_VERSION,
            bundleId = "wrong-bundle",
            sha256 = staged.sha256,
            sealGeneration = 1L,
            segmentId = "seg-1",
            committedAt = 1000L,
        )
        assertFalse(store.deleteBundle(storedFile, invalidReceipt))
        assertTrue(storedFile.exists())

        // Valid receipt deletes the bundle
        val validReceipt = WatchBundleReceipt(
            protocolVersion = WatchCourierProtocol.PROTOCOL_VERSION,
            bundleId = bundleId,
            sha256 = staged.sha256,
            sealGeneration = 1L,
            segmentId = "seg-1",
            committedAt = 1000L,
        )
        assertTrue(store.deleteBundle(storedFile, validReceipt))
        assertFalse(storedFile.exists())
        assertEquals(0, store.listPendingFiles().size)
    }

    @Test
    fun uncleanSessionWithValidFramesRecoversPartialWithRealLength() {
        val tempDir = Files.createTempDirectory("watch-spool-recover-test").toFile()
        val store1 = WatchSpoolStore(tempDir, processGeneration = "p1")

        val sessionId = store1.startOpenSession(ZoneId.of("UTC"))
        val startZdt = java.time.ZonedDateTime.of(2026, 11, 9, 10, 0, 0, 0, ZoneId.of("UTC"))
        val startEpoch = startZdt.toInstant().toEpochMilli()

        // Append 47 valid frames (47 * 64ms = 3008 ms ~ 3 seconds)
        for (i in 0 until 47) {
            val frameBytes = createValidAdtsFrame(payloadSize = 50)
            store1.appendOpenFrame(
                TimestampedAudioFrame(
                    timestampEpochMs = startEpoch + (i * 64L),
                    data = frameBytes,
                    durationMs = 64L,
                ),
                ZoneId.of("UTC"),
            )
        }

        // Append truncated trailing bytes (less than 7 bytes) to verify truncated frame is discarded
        val framesFile = File(tempDir, "sessions/$sessionId/raw_frames.adts")
        FileOutputStream(framesFile, true).use { fos ->
            fos.write(byteArrayOf(0xFF.toByte(), 0xF1.toByte(), 0x60.toByte()))
            fos.fd.sync()
        }

        // Simulate crash without clean shutdown. A second store with a different process generation recovers abandoned sessions.
        val fakeRemuxer = AacAdtsRemuxer { adts, m4a ->
            m4a.writeBytes(adts.readBytes())
            AacRemux(sampleDurationMs = 3008L, outputBytes = adts.length())
        }
        val store2 = WatchSpoolStore(tempDir, remuxer = fakeRemuxer, processGeneration = "p2")
        store2.recoverAbandonedSessions()

        assertTrue(store2.processLossDetected, "Must record process loss on unclean recovery")
        val staged = store2.listStagedBundles()
        assertEquals(1, staged.size, "Must recover partial bundle from valid frames")

        val bundleFile = staged.first().first
        val decoded = WatchCourierCodec.decodeBundle(bundleFile.readBytes().inputStream())
        assertTrue(decoded is CodecResult.Success)
        val header = decoded.value.header
        // Real length is 3 seconds (3008 ms), segment must be 100000_3, not _300
        assertEquals("100000_3", header.segment)
        assertEquals("20261109", header.day)
        assertEquals(startEpoch, header.startEpochMs)
    }

    @Test
    fun framesAfterTheFirstLeaveTheSessionMetadataUntouchedAndRecoveryStillMeasuresTheAudio() {
        val tempDir = Files.createTempDirectory("watch-spool-meta-once-test").toFile()
        val store1 = WatchSpoolStore(tempDir, processGeneration = "p1")
        val sessionId = store1.startOpenSession(ZoneId.of("UTC"))
        val startEpoch = Instant.parse("2026-11-09T10:00:00Z").toEpochMilli()
        fun append(i: Int) = store1.appendOpenFrame(
            TimestampedAudioFrame(startEpoch + i * 64L, createValidAdtsFrame(payloadSize = 50), 64L),
            ZoneId.of("UTC"),
        )

        append(0)
        val metaFile = File(tempDir, "sessions/$sessionId/session_meta.json")
        val metaAfterFirst = metaFile.readText()
        val fileKeyAfterFirst = Files.readAttributes(metaFile.toPath(), BasicFileAttributes::class.java).fileKey()
        for (i in 1 until 101) append(i)

        assertEquals(metaAfterFirst, metaFile.readText(), "later frames rewrote the session metadata")
        assertEquals(
            fileKeyAfterFirst,
            Files.readAttributes(metaFile.toPath(), BasicFileAttributes::class.java).fileKey(),
            "later frames replaced the session metadata file",
        )
        assertEquals(sessionId, WatchSpoolStore(tempDir, processGeneration = "p1").readLiveSessionId())

        val copyRemuxer = AacAdtsRemuxer { adts, m4a ->
            m4a.writeBytes(adts.readBytes())
            AacRemux(sampleDurationMs = 101 * 64L, outputBytes = adts.length())
        }
        val store2 = WatchSpoolStore(tempDir, remuxer = copyRemuxer, processGeneration = "p2")
        store2.recoverAbandonedSessions()
        val decoded = WatchCourierCodec.decodeBundle(store2.listStagedBundles().single().first.readBytes().inputStream())
        assertTrue(decoded is CodecResult.Success)
        assertEquals(startEpoch, decoded.value.header.startEpochMs)
        assertEquals(startEpoch + 101 * 64L, decoded.value.header.endEpochMs)
        assertEquals(0, decoded.value.header.utcOffsetSeconds)
    }

    @Test
    fun uncleanSessionWithUnusableBytesMarksLostAndRecordsProcessLoss() {
        val tempDir = Files.createTempDirectory("watch-spool-unusable-test").toFile()
        val store1 = WatchSpoolStore(tempDir, processGeneration = "p1")

        val sessionId = store1.startOpenSession(ZoneId.of("UTC"))
        // Write only corrupt/unusable bytes
        val framesFile = File(tempDir, "sessions/$sessionId/raw_frames.adts")
        FileOutputStream(framesFile, true).use { fos ->
            fos.write(byteArrayOf(1, 2, 3, 4))
            fos.fd.sync()
        }

        // Simulate crash without clean shutdown. A second store with a different process generation recovers abandoned sessions.
        val store2 = WatchSpoolStore(tempDir, processGeneration = "p2")
        store2.recoverAbandonedSessions()

        assertTrue(store2.processLossDetected, "Must record process loss when bytes unusable")
        assertTrue(store2.hasLostMarker(), "Must write lost marker when bytes unusable")
        assertEquals(1, store2.listLostMarkers().size)
        assertTrue(store2.listPendingFiles().isEmpty(), "Must not recover bundle from unusable bytes")
        assertFalse(store2.hasOpenOrUnrecoveredSessions(), "Unusable 0-valid-frame session must be retired after recording loss")
        assertFalse(File(tempDir, "sessions/recovering_$sessionId").exists(), "Retired recovering directory must be removed")
    }

    @Test
    fun sameProcessStoreDoesNotRecoverLiveSession() {
        val tempDir = Files.createTempDirectory("watch-spool-same-process-test").toFile()
        val gen = "p1"
        val storeA = WatchSpoolStore(tempDir, processGeneration = gen)
        val sessionId = storeA.startOpenSession(ZoneId.of("UTC"))

        val frameBytes = createValidAdtsFrame(payloadSize = 50)
        storeA.appendOpenFrame(
            TimestampedAudioFrame(
                timestampEpochMs = 1762682400000L,
                data = frameBytes,
                durationMs = 64L,
            ),
            ZoneId.of("UTC"),
        )

        val storeB = WatchSpoolStore(tempDir, processGeneration = gen)
        storeB.recoverAbandonedSessions()

        assertTrue(storeB.listPendingFiles().isEmpty(), "No bundle was created")
        assertTrue(storeB.listStagedBundles().isEmpty(), "No staged bundles")
        assertFalse(storeB.processLossDetected, "processLossDetected is false on B")

        val sessionFrames = File(tempDir, "sessions/$sessionId/raw_frames.adts")
        assertTrue(sessionFrames.exists(), "Live frames are still in A's session dir")
        assertTrue(sessionFrames.length() > 0, "Live frames are preserved")
    }

    @Test
    fun rotateRetireLeavesNextWindowBytes() {
        val tempDir = Files.createTempDirectory("watch-spool-rotate-retire-test").toFile()
        val store = WatchSpoolStore(tempDir)

        val w1Id = store.startOpenSession(ZoneId.of("UTC"))
        val frame1 = createValidAdtsFrame(payloadSize = 30)
        store.appendOpenFrame(
            TimestampedAudioFrame(
                timestampEpochMs = 1762682400000L,
                data = frame1,
                durationMs = 64L,
            ),
            ZoneId.of("UTC"),
        )

        val rotatedId = store.rotateOpenSession(ZoneId.of("UTC"))
        assertEquals(w1Id, rotatedId)
        val w2Id = store.readLiveSessionId()!!

        val frame2 = createValidAdtsFrame(payloadSize = 40)
        store.appendOpenFrame(
            TimestampedAudioFrame(
                timestampEpochMs = 1762682400000L + 64L,
                data = frame2,
                durationMs = 64L,
            ),
            ZoneId.of("UTC"),
        )

        val retired = store.retireSession(w1Id)
        assertTrue(retired, "retireSession(w1Id) must succeed")

        val w1Dir = File(tempDir, "sessions/$w1Id")
        assertFalse(w1Dir.exists(), "Window-1 directory is gone")

        val w2Dir = File(tempDir, "sessions/$w2Id")
        assertTrue(w2Dir.exists(), "Window-2 directory remains")
        val w2Frames = File(w2Dir, "raw_frames.adts")
        assertTrue(w2Frames.exists() && w2Frames.length() > 0, "Window-2 bytes remain")

        assertTrue(store.listPendingFiles().isEmpty(), "listPendingFiles() is empty (retire is not a seal)")
    }

    @Test
    fun failedRecoveryPublicationKeepsRawBytesForTheNextAttempt() {
        val dir = Files.createTempDirectory("watch-recovery-publish-failure").toFile()
        val original = WatchSpoolStore(dir, processGeneration = "before")
        val id = original.startOpenSession(ZoneId.of("UTC"))
        val frame = createValidAdtsFrame(50)
        original.appendOpenFrame(TimestampedAudioFrame(Instant.parse("2026-11-09T10:00:00Z").toEpochMilli(), frame, 64), ZoneId.of("UTC"))
        val blocker = File(dir, "bundle_$id.bin")
        assertTrue(blocker.mkdir())
        val remuxer = AacAdtsRemuxer { input, output ->
            output.writeBytes(input.readBytes())
            AacRemux(64, output.length())
        }
        val recovering = WatchSpoolStore(dir, remuxer, "after")
        recovering.recoverAbandonedSessions()
        val raw = File(dir, "sessions/recovering_$id/raw_frames.adts")
        assertTrue(raw.readBytes().contentEquals(frame), "failed publication discarded the raw recording")
        assertTrue(recovering.hasLostMarker())
        assertTrue(recovering.hasOpenOrUnrecoveredSessions(), "Recoverable session must stay unrecovered until publication succeeds")
        assertTrue(blocker.delete())
        recovering.recoverAbandonedSessions()
        assertEquals(id, recovering.listStagedBundles().single().second.bundleId)
        assertFalse(raw.exists())
        assertFalse(recovering.hasOpenOrUnrecoveredSessions())
    }

    @Test
    fun recoveryDoesNotBlockOrRetireANewLiveSessionAndCannotBeClaimedTwice() {
        val dir = Files.createTempDirectory("watch-concurrent-recovery").toFile()
        val before = WatchSpoolStore(dir, processGeneration = "before")
        val oldId = before.startOpenSession(ZoneId.of("UTC"))
        val epoch = Instant.parse("2026-11-09T10:00:00Z").toEpochMilli()
        before.appendOpenFrame(TimestampedAudioFrame(epoch, createValidAdtsFrame(50), 64), ZoneId.of("UTC"))
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        val failure = AtomicReference<Throwable?>()
        val remuxer = AacAdtsRemuxer { input, output ->
            calls.incrementAndGet()
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            output.writeBytes(input.readBytes())
            AacRemux(64, output.length())
        }
        val recovering = WatchSpoolStore(dir, remuxer, "after")
        val thread = Thread {
            try { recovering.recoverAbandonedSessions() } catch (error: Throwable) { failure.set(error) }
        }.apply { isDaemon = true; start() }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val other = WatchSpoolStore(dir, remuxer, "after")
            other.recoverAbandonedSessions()
            assertEquals(1, calls.get(), "the same raw session was recovered twice")
            val liveId = other.startOpenSession(ZoneId.of("UTC"))
            val liveFrame = createValidAdtsFrame(60)
            other.appendOpenFrame(TimestampedAudioFrame(epoch + 1000, liveFrame, 64), ZoneId.of("UTC"))
            release.countDown()
            thread.join(5000)
            assertFalse(thread.isAlive)
            assertEquals(null, failure.get())
            assertEquals(oldId, other.listStagedBundles().single().second.bundleId)
            assertEquals(liveId, other.readLiveSessionId())
            assertTrue(File(dir, "sessions/$liveId/raw_frames.adts").readBytes().contentEquals(liveFrame))
        } finally {
            release.countDown()
            thread.join(5000)
        }
    }

    @Test
    fun theHeldSummaryCountsSealedBundlesAndLossesFromTheListingAlone() {
        val dir = Files.createTempDirectory("watch-held-summary").toFile()
        val store = WatchSpoolStore(dir)
        assertEquals(WatchSpoolStore.HeldSummary(0, false), store.heldSummary())
        repeat(3) { store.storeBundle("b$it", byteArrayOf(1, 2, 3)) }
        assertTrue(File(dir, "bundle_dir.bin").mkdir())
        assertEquals(WatchSpoolStore.HeldSummary(3, false), store.heldSummary())
        store.recordFailure("gone", "process_loss")
        assertEquals(WatchSpoolStore.HeldSummary(3, true), store.heldSummary())
        assertEquals(store.listPendingFiles().size, store.heldSummary().bundles)
    }

    @Test
    fun deliveryOrderUsesTheRecordingClockInsteadOfPublicationTime() {
        val dir = Files.createTempDirectory("watch-recording-order").toFile()
        val store = WatchSpoolStore(dir)
        fun publish(id: String, clock: String, epoch: Long): File {
            val bytes = byteArrayOf(1, 2, 3)
            val payload = CourierFilePayload("audio.m4a", "audio/mp4", WatchCourierCodec.sha256Hex(bytes), 3, bytes)
            val header = CourierBundleHeader(1, id, "20261109", clock, epoch, epoch + 300_000, "UTC", 0, 1)
            val encoded = ByteArrayOutputStream().also { WatchCourierCodec.encodeBundle(header, listOf(payload), it) }.toByteArray()
            return store.storeBundle(id, encoded)
        }
        val later = publish("later", "110000_300", Instant.parse("2026-11-09T11:00:00Z").toEpochMilli())
        val earlier = publish("earlier", "100000_300", Instant.parse("2026-11-09T10:00:00Z").toEpochMilli())
        assertTrue(later.setLastModified(1))
        assertTrue(earlier.setLastModified(10000))
        assertEquals(listOf("earlier", "later"), store.listStagedBundles().map { it.second.bundleId })
    }

    @Test
    fun openFrameStreamReusesSingleFdWithBatchedSyncAndBoundarySyncsOnTransitions() {
        val dir = Files.createTempDirectory("watch-open-fd-reuse").toFile()
        val opens = AtomicInteger(0)
        val syncs = AtomicInteger(0)
        val openedFds = mutableListOf<java.io.FileDescriptor>()
        val store = WatchSpoolStore(
            spoolDir = dir,
            processGeneration = "p-reuse",
            openFrameStream = { file ->
                opens.incrementAndGet()
                FileOutputStream(file, true).also { openedFds += it.fd }
            },
            syncOpenFrameStream = { fos ->
                syncs.incrementAndGet()
                fos.fd.sync()
            },
            elapsedClock = { 0L },
        )
        val startEpoch = Instant.parse("2026-11-09T10:00:00Z").toEpochMilli()
        val firstSession = store.startOpenSession(ZoneId.of("UTC"))
        val expectedBytes = ByteArrayOutputStream()
        for (i in 0 until 50) {
            val frame = createValidAdtsFrame(payloadSize = 40 + (i % 10))
            expectedBytes.write(frame)
            store.appendOpenFrame(
                TimestampedAudioFrame(startEpoch + i * 64L, frame, 64L),
                ZoneId.of("UTC"),
            )
            assertTrue(File(dir, "sessions/$firstSession/raw_frames.adts").length() == expectedBytes.size().toLong())
        }
        assertEquals(1, opens.get(), "Active session must open raw_frames.adts once across 50 frames")
        // Frame 0 (immediate) + frames 16, 32, 48 (each 1,024 ms >= 1,000 ms); frame 49 stays dirty until boundary.
        assertEquals(4, syncs.get(), "50x64 ms frames at default 1,000 ms batching must issue 4 syncs during append")
        assertEquals(1, openedFds.size)
        assertTrue(openedFds[0].valid(), "Active session FD must remain valid across appends")

        // Rotating syncs the dirty frame 49 once, then closes the old session FD and starts a new session.
        val rotatedOut = store.rotateOpenSession(ZoneId.of("UTC"))
        assertEquals(firstSession, rotatedOut)
        assertEquals(5, syncs.get(), "rotateOpenSession must issue 1 explicit boundary sync for dirty stream")
        assertFalse(openedFds[0].valid(), "rotateOpenSession must close prior open stream FD")

        // Appending 1 frame syncs immediately (clean stream); rotating a clean stream issues 0 redundant syncs.
        val secondSession = store.readLiveSessionId()!!
        store.appendOpenFrame(
            TimestampedAudioFrame(startEpoch + 50 * 64L, createValidAdtsFrame(payloadSize = 40), 64L),
            ZoneId.of("UTC"),
        )
        assertEquals(2, opens.get())
        assertEquals(6, syncs.get(), "First frame of new session must sync immediately")
        assertTrue(openedFds[1].valid())

        // Retiring or sealing an older session must NOT close the newer live session's active FD.
        val payloadBytes = byteArrayOf(1, 2, 3, 4)
        val oldHeader = CourierBundleHeader(1, rotatedOut, "20261109", "100000_3", startEpoch, startEpoch + 50 * 64L, "UTC", 0, 1L)
        val oldBundle = ByteArrayOutputStream().also {
            WatchCourierCodec.encodeBundle(
                oldHeader,
                listOf(CourierFilePayload("audio.m4a", "audio/mp4", WatchCourierCodec.sha256Hex(payloadBytes), 4, payloadBytes)),
                it,
            )
        }.toByteArray()
        store.sealSessionBundle(rotatedOut, oldBundle)
        assertTrue(openedFds[1].valid(), "Sealing/retiring an older session must keep the newer live FD open")
        assertTrue(store.retireSession("nonexistent-session"))
        assertTrue(openedFds[1].valid())

        // Rotating a clean stream issues 0 redundant boundary syncs.
        val cleanRotated = store.rotateOpenSession(ZoneId.of("UTC"))
        assertEquals(secondSession, cleanRotated)
        assertEquals(6, syncs.get(), "Rotating an already-clean stream must not issue a redundant sync")
        assertFalse(openedFds[1].valid())

        // Append 2 frames (frame 0 synced, frame 1 dirty), then startOpenSession() must sync dirty stream before closing.
        store.appendOpenFrame(
            TimestampedAudioFrame(startEpoch + 51 * 64L, createValidAdtsFrame(payloadSize = 40), 64L),
            ZoneId.of("UTC"),
        )
        store.appendOpenFrame(
            TimestampedAudioFrame(startEpoch + 52 * 64L, createValidAdtsFrame(payloadSize = 40), 64L),
            ZoneId.of("UTC"),
        )
        assertEquals(7, syncs.get())
        assertTrue(openedFds[2].valid())
        val thirdSession = store.startOpenSession(ZoneId.of("UTC"))
        assertEquals(8, syncs.get(), "startOpenSession over a dirty stream must sync before closing")
        assertFalse(openedFds[2].valid(), "startOpenSession must close prior open stream FD")

        // Append 1 frame (clean) -> closeLiveSession() issues 0 redundant syncs.
        store.appendOpenFrame(
            TimestampedAudioFrame(startEpoch + 53 * 64L, createValidAdtsFrame(payloadSize = 40), 64L),
            ZoneId.of("UTC"),
        )
        assertEquals(9, syncs.get())
        assertTrue(openedFds[3].valid())
        store.closeLiveSession()
        assertEquals(9, syncs.get(), "closeLiveSession on a clean stream must not issue a redundant sync")
        assertFalse(openedFds[3].valid(), "closeLiveSession must close open stream FD")

        // Append 2 frames (dirty) -> closeLiveSession() syncs dirty stream before closing.
        store.startOpenSession(ZoneId.of("UTC"))
        store.appendOpenFrame(
            TimestampedAudioFrame(startEpoch + 54 * 64L, createValidAdtsFrame(payloadSize = 40), 64L),
            ZoneId.of("UTC"),
        )
        store.appendOpenFrame(
            TimestampedAudioFrame(startEpoch + 55 * 64L, createValidAdtsFrame(payloadSize = 40), 64L),
            ZoneId.of("UTC"),
        )
        assertEquals(10, syncs.get())
        store.closeLiveSession()
        assertEquals(11, syncs.get(), "closeLiveSession over a dirty stream must sync before closing")
        assertFalse(openedFds[4].valid())

        // recoverAbandonedSessions() syncs a dirty open stream via the recoverer's sync hook before closing FD.
        val recDir = Files.createTempDirectory("watch-open-fd-recover").toFile()
        val recFds = mutableListOf<java.io.FileDescriptor>()
        val recStore = WatchSpoolStore(
            spoolDir = recDir,
            processGeneration = "p-orig",
            openFrameStream = { file -> FileOutputStream(file, true).also { recFds += it.fd } },
            elapsedClock = { 0L },
        )
        recStore.startOpenSession(ZoneId.of("UTC"))
        for (i in 0 until 50) {
            recStore.appendOpenFrame(
                TimestampedAudioFrame(startEpoch + i * 64L, createValidAdtsFrame(payloadSize = 50), 64L),
                ZoneId.of("UTC"),
            )
        }
        assertTrue(recFds.single().valid())
        val copyRemuxer = AacAdtsRemuxer { adts, m4a ->
            m4a.writeBytes(adts.readBytes())
            AacRemux(sampleDurationMs = 50 * 64L, outputBytes = adts.length())
        }
        val recovererSyncs = AtomicInteger(0)
        val recoverer = WatchSpoolStore(
            spoolDir = recDir,
            remuxer = copyRemuxer,
            processGeneration = "p-next",
            syncOpenFrameStream = { fos ->
                recovererSyncs.incrementAndGet()
                fos.fd.sync()
            },
        )
        recoverer.recoverAbandonedSessions()
        assertEquals(1, recovererSyncs.get(), "recoverAbandonedSessions must sync dirty open stream before closing FD")
        assertFalse(recFds.single().valid(), "recoverAbandonedSessions must close active FD before claiming session")
        val recovered = recoverer.listStagedBundles().single()
        val decoded = WatchCourierCodec.decodeBundle(recovered.first.readBytes().inputStream())
        assertTrue(decoded is CodecResult.Success)
        assertEquals(startEpoch, decoded.value.header.startEpochMs)
        assertEquals(startEpoch + 50 * 64L, decoded.value.header.endEpochMs)
        assertEquals("100000_3", decoded.value.header.segment)
        assertFalse(thirdSession == secondSession)
    }

    @Test
    fun batchedSyncHonorsElapsedClockBoundaryErrorsReopenPrecedenceAndOrphanSweep() {
        val startEpoch = Instant.parse("2026-11-09T10:00:00Z").toEpochMilli()

        // 1. Sparse-frame elapsed-clock trigger: 999 ms does NOT sync, 1_000 ms DOES sync.
        val sparseDir = Files.createTempDirectory("watch-sparse-sync").toFile()
        var nowElapsed = 0L
        val sparseSyncs = AtomicInteger(0)
        val sparseStore = WatchSpoolStore(
            spoolDir = sparseDir,
            processGeneration = "p-sparse",
            syncOpenFrameStream = { fos ->
                sparseSyncs.incrementAndGet()
                fos.fd.sync()
            },
            elapsedClock = { nowElapsed },
        )
        sparseStore.startOpenSession(ZoneId.of("UTC"))
        sparseStore.appendOpenFrame(TimestampedAudioFrame(startEpoch, createValidAdtsFrame(40), 64L), ZoneId.of("UTC"))
        assertEquals(1, sparseSyncs.get(), "Frame 0 must sync immediately")
        nowElapsed = 999L
        sparseStore.appendOpenFrame(TimestampedAudioFrame(startEpoch + 999L, createValidAdtsFrame(40), 64L), ZoneId.of("UTC"))
        assertEquals(1, sparseSyncs.get(), "999 ms elapsed with < 1,000 ms unsynced audio must not sync")
        nowElapsed = 1_000L
        sparseStore.appendOpenFrame(TimestampedAudioFrame(startEpoch + 1_000L, createValidAdtsFrame(40), 64L), ZoneId.of("UTC"))
        assertEquals(2, sparseSyncs.get(), "1,000 ms elapsed must trigger sync even with < 1,000 ms audio")
        sparseStore.closeLiveSession()

        // 2. Sync IOException during closeLiveSession closes FD and removes live_session without throwing;
        //    sync IOException during rotateOpenSession closes FD, propagates, and creates no new session.
        val errDir = Files.createTempDirectory("watch-boundary-sync-err").toFile()
        val errFds = mutableListOf<java.io.FileDescriptor>()
        var failBoundarySync = false
        val errStore = WatchSpoolStore(
            spoolDir = errDir,
            processGeneration = "p-err",
            openFrameStream = { file -> FileOutputStream(file, true).also { errFds += it.fd } },
            syncOpenFrameStream = { fos ->
                if (failBoundarySync) {
                    failBoundarySync = false
                    throw IOException("injected boundary sync failure")
                }
                fos.fd.sync()
            },
            elapsedClock = { 0L },
        )
        val closeErrSession = errStore.startOpenSession(ZoneId.of("UTC"))
        errStore.appendOpenFrame(TimestampedAudioFrame(startEpoch, createValidAdtsFrame(40), 64L), ZoneId.of("UTC"))
        errStore.appendOpenFrame(TimestampedAudioFrame(startEpoch + 64L, createValidAdtsFrame(40), 64L), ZoneId.of("UTC"))
        failBoundarySync = true
        errStore.closeLiveSession()
        assertFalse(errFds[0].valid(), "closeLiveSession must close FD even when boundary sync throws")
        assertEquals(null, errStore.readLiveSessionId(), "closeLiveSession must delete live_session even on sync IOException")
        assertFalse(File(errDir, "live_session").exists())
        errStore.retireSession(closeErrSession)

        val rotateErrSession = errStore.startOpenSession(ZoneId.of("UTC"))
        errStore.appendOpenFrame(TimestampedAudioFrame(startEpoch, createValidAdtsFrame(40), 64L), ZoneId.of("UTC"))
        errStore.appendOpenFrame(TimestampedAudioFrame(startEpoch + 64L, createValidAdtsFrame(40), 64L), ZoneId.of("UTC"))
        val sessionDirsBefore = File(errDir, "sessions").listFiles().orEmpty().map { it.name }.toSet()
        failBoundarySync = true
        assertFailsWith<IOException> {
            errStore.rotateOpenSession(ZoneId.of("UTC"))
        }
        assertFalse(errFds[1].valid(), "rotateOpenSession must close FD on boundary sync failure")
        assertEquals(rotateErrSession, errStore.readLiveSessionId(), "rotateOpenSession failure must not create a new live session")
        assertEquals(
            sessionDirsBefore,
            File(errDir, "sessions").listFiles().orEmpty().map { it.name }.toSet(),
            "rotateOpenSession failure must not create an empty next session dir",
        )
        errStore.closeLiveSession()

        // 3. Reopen precedence: switching from dirty sessionA to newly published sessionB (without raw_frames.adts)
        //    must sync sessionA before closing its FD.
        val switchDir = Files.createTempDirectory("watch-reopen-switch").toFile()
        val syncedFds = mutableListOf<java.io.FileDescriptor>()
        val switchFds = mutableListOf<java.io.FileDescriptor>()
        val switchStore = WatchSpoolStore(
            spoolDir = switchDir,
            processGeneration = "p-switch",
            openFrameStream = { file -> FileOutputStream(file, true).also { switchFds += it.fd } },
            syncOpenFrameStream = { fos ->
                syncedFds += fos.fd
                fos.fd.sync()
            },
            elapsedClock = { 0L },
        )
        switchStore.startOpenSession(ZoneId.of("UTC"))
        switchStore.appendOpenFrame(TimestampedAudioFrame(startEpoch, createValidAdtsFrame(40), 64L), ZoneId.of("UTC"))
        switchStore.appendOpenFrame(TimestampedAudioFrame(startEpoch + 64L, createValidAdtsFrame(40), 64L), ZoneId.of("UTC"))
        assertEquals(1, syncedFds.size)
        val fdA = switchFds[0]
        assertTrue(fdA.valid())

        val sessionB = "session-b-no-frames-yet"
        assertTrue(File(switchDir, "sessions/$sessionB").mkdirs())
        assertFalse(File(switchDir, "sessions/$sessionB/raw_frames.adts").exists())
        switchStore.publishLiveSession(sessionB)

        switchStore.appendOpenFrame(TimestampedAudioFrame(startEpoch + 128L, createValidAdtsFrame(40), 64L), ZoneId.of("UTC"))
        assertFalse(fdA.valid(), "Old session FD must be closed on session switch")
        assertEquals(3, syncedFds.size, "Expected sessionA frame 0, sessionA boundary sync, and sessionB frame 0 sync")
        assertTrue(syncedFds[1] === fdA, "Switching to sessionB without raw_frames.adts must sync dirty sessionA first")
        assertTrue(syncedFds[2] === switchFds[1], "New sessionB frame 0 must sync immediately")
        switchStore.closeLiveSession()

        // 4. Dead .creating_* orphan is ignored by hasOpenOrUnrecoveredSessions() and swept by recoverAbandonedSessions();
        //    a real non-dot sessions/<id> returns true; hasAbandonedSessions() excludes live same-process sessions.
        val orphanDir = Files.createTempDirectory("watch-creating-orphan").toFile()
        val orphanStore = WatchSpoolStore(orphanDir, processGeneration = "p-orphan")
        val deadCreating = File(orphanDir, "sessions/.creating_crashed-id").apply { mkdirs() }
        File(deadCreating, "unclean").writeText("unclean\n")
        assertFalse(orphanStore.hasOpenOrUnrecoveredSessions(), "Dead .creating_* dir must not count as open/unrecovered")
        assertFalse(orphanStore.hasAbandonedSessions(), "Dead .creating_* dir must not count as abandoned")
        val liveOwn = orphanStore.startOpenSession(ZoneId.of("UTC"))
        assertTrue(orphanStore.hasOpenOrUnrecoveredSessions(), "Live session must count as open/unrecovered")
        assertFalse(orphanStore.hasAbandonedSessions(), "Live same-process session must not count as abandoned")
        val nextProcessStore = WatchSpoolStore(orphanDir, processGeneration = "p-orphan-next")
        assertTrue(nextProcessStore.hasAbandonedSessions(), "Prior-process session must count as abandoned")
        orphanStore.closeLiveSession()
        orphanStore.retireSession(liveOwn)
        val realSession = File(orphanDir, "sessions/real-abandoned").apply { mkdirs() }
        assertTrue(orphanStore.hasOpenOrUnrecoveredSessions(), "Non-dot sessions/<id> must count as open/unrecovered")
        assertTrue(orphanStore.hasAbandonedSessions(), "Non-dot session without matching ownerGeneration must count as abandoned")
        assertTrue(realSession.deleteRecursively())
        assertFalse(orphanStore.hasOpenOrUnrecoveredSessions())
        assertFalse(orphanStore.hasAbandonedSessions())

        orphanStore.recoverAbandonedSessions()
        assertFalse(deadCreating.exists(), "recoverAbandonedSessions must sweep dead .creating_* orphans")
    }

    @Test
    fun recreatedSessionDirAndWriteErrorReopenCleanly() {
        val dir = Files.createTempDirectory("watch-open-fd-recreate").toFile()
        val openedFds = mutableListOf<java.io.FileDescriptor>()
        var failNextSync = false
        var nowElapsed = 0L
        val store = WatchSpoolStore(
            spoolDir = dir,
            processGeneration = "p-rec",
            openFrameStream = { file -> FileOutputStream(file, true).also { openedFds += it.fd } },
            syncOpenFrameStream = { fos ->
                if (failNextSync) {
                    failNextSync = false
                    throw java.io.IOException("injected sync failure")
                }
                fos.fd.sync()
            },
            elapsedClock = { nowElapsed },
        )
        val startEpoch = Instant.parse("2026-11-09T10:00:00Z").toEpochMilli()
        val sessionId = store.startOpenSession(ZoneId.of("UTC"))
        store.appendOpenFrame(TimestampedAudioFrame(startEpoch, createValidAdtsFrame(payloadSize = 40), 64L), ZoneId.of("UTC"))
        assertEquals(1, openedFds.size)
        assertTrue(openedFds[0].valid())

        // Delete and recreate sessions/<liveId> before the next append.
        val sessionDir = File(dir, "sessions/$sessionId")
        assertTrue(sessionDir.deleteRecursively())
        assertTrue(sessionDir.mkdirs())
        val frameAfterRecreate = createValidAdtsFrame(payloadSize = 48)
        store.appendOpenFrame(
            TimestampedAudioFrame(startEpoch + 64L, frameAfterRecreate, 64L),
            ZoneId.of("UTC"),
        )
        assertFalse(openedFds[0].valid(), "Stale FD must be closed after session dir recreation")
        assertEquals(2, openedFds.size)
        assertTrue(openedFds[1].valid())
        assertTrue(File(sessionDir, "raw_frames.adts").readBytes().contentEquals(frameAfterRecreate))
        assertTrue(File(sessionDir, "session_meta.json").isFile, "session_meta.json must be rewritten after recreation")

        // Advance elapsed clock past sync interval so the next append triggers sync and exercises IOException recovery.
        nowElapsed += WatchSpoolStore.OPEN_FRAME_SYNC_INTERVAL_MS
        failNextSync = true
        var threwIo = false
        try {
            store.appendOpenFrame(
                TimestampedAudioFrame(startEpoch + 128L, createValidAdtsFrame(payloadSize = 40), 64L),
                ZoneId.of("UTC"),
            )
        } catch (_: java.io.IOException) {
            threwIo = true
        }
        assertTrue(threwIo, "IOException during write/sync must propagate")
        assertFalse(openedFds[1].valid(), "Failed stream FD must be closed on IOException")

        store.appendOpenFrame(
            TimestampedAudioFrame(startEpoch + 192L, createValidAdtsFrame(payloadSize = 40), 64L),
            ZoneId.of("UTC"),
        )
        assertEquals(3, openedFds.size)
        assertTrue(openedFds[2].valid())

        // Recovering the recreated session succeeds cleanly.
        val copyRemuxer = AacAdtsRemuxer { adts, m4a ->
            m4a.writeBytes(adts.readBytes())
            AacRemux(sampleDurationMs = 192L, outputBytes = adts.length())
        }
        val recoverer = WatchSpoolStore(dir, remuxer = copyRemuxer, processGeneration = "p-rec-2")
        recoverer.recoverAbandonedSessions()
        assertEquals(1, recoverer.listStagedBundles().size)
    }

    @Test
    fun stagedBundleCacheReusesMetadataRunsUnlockedAndPreventsStaleReceiptDeletion() {
        val dir = Files.createTempDirectory("watch-bundle-cache").toFile()
        val decodes = AtomicInteger(0)
        val parkInDecode = AtomicReference<Pair<CountDownLatch, CountDownLatch>?>(null)
        val store = WatchSpoolStore(
            spoolDir = dir,
            processGeneration = "p-cache",
            decodeStagedBundle = { file ->
                decodes.incrementAndGet()
                val decoded = WatchSpoolStore.decodeStagedBundleFromDisk(file)
                parkInDecode.getAndSet(null)?.let { (entered, release) ->
                    entered.countDown()
                    assertTrue(release.await(10, TimeUnit.SECONDS))
                }
                decoded
            },
        )
        fun encode(id: String, clock: String, epoch: Long, payload: ByteArray, gen: Long = 1L): ByteArray {
            val header = CourierBundleHeader(1, id, "20261109", clock, epoch, epoch + 300_000L, "UTC", 0, gen)
            val filePayload = CourierFilePayload("audio.m4a", "audio/mp4", WatchCourierCodec.sha256Hex(payload), payload.size.toLong(), payload)
            return ByteArrayOutputStream().also { WatchCourierCodec.encodeBundle(header, listOf(filePayload), it) }.toByteArray()
        }

        val t0 = Instant.parse("2026-11-09T10:00:00Z").toEpochMilli()
        val bundleV1 = encode("b-cache", "100000_300", t0, byteArrayOf(1, 2, 3, 4))
        val file = store.storeBundle("b-cache", bundleV1)

        // 1. Repeated getStagedBundle() reuses cached metadata (1 decode).
        val staged1 = store.getStagedBundle(file)!!
        val staged2 = store.getStagedBundle(file)!!
        assertEquals(staged1, staged2)
        assertEquals(1, decodes.get())

        // 2. Cache miss decode in getStagedBundle() runs OUTSIDE shared.lock.
        val bundleOther = encode("b-unlocked", "100500_300", t0 + 300_000L, byteArrayOf(5, 6, 7, 8))
        val otherFile = store.storeBundle("b-unlocked", bundleOther)
        val liveSession = store.startOpenSession(ZoneId.of("UTC"))
        val enteredGet = CountDownLatch(1)
        val releaseGet = CountDownLatch(1)
        parkInDecode.set(enteredGet to releaseGet)
        val getFailure = AtomicReference<Throwable?>(null)
        val getThread = Thread {
            try {
                assertNotNull(store.getStagedBundle(otherFile))
            } catch (t: Throwable) {
                getFailure.set(t)
            }
        }.apply { start() }
        assertTrue(enteredGet.await(5, TimeUnit.SECONDS))
        // Must not block while getStagedBundle() is decoding.
        assertEquals(liveSession, store.readLiveSessionId())
        store.appendOpenFrame(TimestampedAudioFrame(t0, createValidAdtsFrame(payloadSize = 32), 64L), ZoneId.of("UTC"))
        releaseGet.countDown()
        getThread.join(5000)
        assertEquals(null, getFailure.get())

        // 3. Same-size atomic replacement via storeBundle() evicts/invalidates cache and rejects old receipt.
        val bundleV2 = encode("b-cache", "100000_300", t0, byteArrayOf(9, 9, 9, 9))
        assertEquals(bundleV1.size, bundleV2.size)
        store.storeBundle("b-cache", bundleV2)
        val oldReceipt = WatchBundleReceipt(1, "b-cache", staged1.sha256, 1L, "seg-old", 1000L)
        assertFalse(store.deleteBundle(file, oldReceipt), "Old receipt must be rejected after same-size replacement")
        assertTrue(file.exists(), "Replacement bundle must survive stale receipt")

        // 3b. Out-of-band same-size atomic rename with preserved nanosecond FileTime invalidates cache via fileKey alone.
        val cachedV2 = store.getStagedBundle(file)!!
        val beforeAttrs = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
        val bundleV2b = encode("b-cache", "100000_300", t0, byteArrayOf(7, 7, 7, 7))
        assertEquals(bundleV2.size, bundleV2b.size)
        val oobTmp = File(dir, ".oob-replace.tmp").apply { writeBytes(bundleV2b) }
        Files.setLastModifiedTime(oobTmp.toPath(), beforeAttrs.lastModifiedTime())
        Files.move(oobTmp.toPath(), file.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        val afterAttrs = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
        assertEquals(beforeAttrs.size(), afterAttrs.size())
        assertEquals(beforeAttrs.lastModifiedTime(), afterAttrs.lastModifiedTime())
        assertFalse(beforeAttrs.fileKey() == afterAttrs.fileKey(), "Atomic rename must allocate a distinct fileKey")
        val staleV2Receipt = WatchBundleReceipt(1, "b-cache", cachedV2.sha256, 1L, "seg-v2-stale", 1000L)
        assertFalse(store.deleteBundle(file, staleV2Receipt), "Out-of-band same-size atomic rename must invalidate cache via fileKey")
        assertTrue(file.exists())

        // 4. Cold deleteBundle() runs decode OUTSIDE shared.lock AND rejects stale receipt if concurrently replaced mid-decode.
        val bundleV3a = encode("b-toctou", "101000_300", t0 + 600_000L, byteArrayOf(11, 12, 13, 14))
        val bundleV3b = encode("b-toctou", "101000_300", t0 + 600_000L, byteArrayOf(21, 22, 23, 24))
        assertEquals(bundleV3a.size, bundleV3b.size)
        val toctouFile = store.storeBundle("b-toctou", bundleV3a)
        val v3aSha = (WatchCourierCodec.decodeBundle(bundleV3a.inputStream()) as CodecResult.Success).value.bundleSha256
        val v3aReceipt = WatchBundleReceipt(1, "b-toctou", v3aSha, 1L, "seg-toctou", 1000L)

        val enteredDel = CountDownLatch(1)
        val releaseDel = CountDownLatch(1)
        parkInDecode.set(enteredDel to releaseDel)
        val delResult = AtomicReference<Boolean?>(null)
        val delThread = Thread {
            delResult.set(store.deleteBundle(toctouFile, v3aReceipt))
        }.apply { start() }
        assertTrue(enteredDel.await(5, TimeUnit.SECONDS))
        // Concurrent append AND concurrent storeBundle() replacement while deleteBundle is mid-decode.
        store.appendOpenFrame(TimestampedAudioFrame(t0 + 64L, createValidAdtsFrame(payloadSize = 32), 64L), ZoneId.of("UTC"))
        store.storeBundle("b-toctou", bundleV3b)
        releaseDel.countDown()
        delThread.join(5000)
        assertEquals(false, delResult.get(), "Concurrent replacement during cold deleteBundle must reject stale receipt")
        assertTrue(toctouFile.exists(), "Concurrently replaced bundle must remain on disk")

        // 5. Warm deleteBundle() rejects sealGeneration mismatch and reuses cached metadata (0 extra decodes) on match.
        val v2Staged = store.getStagedBundle(file)!!
        val decodesBeforeDelete = decodes.get()
        val wrongGenReceipt = WatchBundleReceipt(1, "b-cache", v2Staged.sha256, 2L, "seg-wrong-gen", 2000L)
        assertFalse(store.deleteBundle(file, wrongGenReceipt), "Receipt with mismatched sealGeneration must be rejected")
        assertTrue(file.exists())
        val v2Receipt = WatchBundleReceipt(1, "b-cache", v2Staged.sha256, 1L, "seg-v2", 2000L)
        assertTrue(store.deleteBundle(file, v2Receipt))
        assertEquals(decodesBeforeDelete, decodes.get(), "Warm deleteBundle must reuse cached staged bundle metadata")
        assertFalse(file.exists())

        // 6. Corrupt bundle tie-breaking in listPendingFiles() stays deterministic alongside valid bundles.
        val corruptA = store.storeBundle("corrupt-a", byteArrayOf(0, 1, 2, 3))
        val corruptB = store.storeBundle("corrupt-b", byteArrayOf(0, 1, 2, 3))
        val pendingNames = store.listPendingFiles().map { it.name }
        assertEquals(
            listOf(corruptA.name, corruptB.name, otherFile.name, toctouFile.name),
            pendingNames,
        )
        store.closeLiveSession()
    }

    private fun createValidAdtsFrame(payloadSize: Int = 100): ByteArray {
        val frameLength = 7 + payloadSize
        val packet = ByteArray(frameLength)
        packet[0] = 0xFF.toByte()
        packet[1] = 0xF1.toByte() // sync + protection absent
        packet[2] = 0x60.toByte() // 16000 Hz
        packet[3] = ((frameLength ushr 11) and 0x03).toByte()
        packet[4] = ((frameLength ushr 3) and 0xFF).toByte()
        packet[5] = (((frameLength and 0x07) shl 5) or 0x1F).toByte()
        packet[6] = 0xFC.toByte()
        for (i in 7 until frameLength) {
            packet[i] = (i % 256).toByte()
        }
        return packet
    }

    @Test
    fun aBundleThatCannotBeSentHoldsBackNothingElseAndLosesNothing() {
        val dir = Files.createTempDirectory("watch-outgoing").toFile()
        val failUnread = AtomicBoolean(true)
        val store = WatchSpoolStore(
            spoolDir = dir,
            openBundleStream = { file ->
                val base = BufferedInputStream(FileInputStream(file), 8192)
                if (file.name == "bundle_unread.bin" && failUnread.get()) {
                    object : InputStream() {
                        private var served = 0
                        override fun read(): Int {
                            if (served >= 4096) throw IOException("transient read failure")
                            val b = base.read()
                            if (b != -1) served++
                            return b
                        }

                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            if (served >= 4096) throw IOException("transient read failure")
                            val n = base.read(b, off, minOf(len, 4096 - served))
                            if (n > 0) served += n
                            return n
                        }

                        override fun close() = base.close()
                    }
                } else {
                    base
                }
            },
        )
        val good = encodedBundle("good")
        val otherVersion = good.copyOf().also { it[7] = 2 }
        val damaged = good.copyOf(good.size - 1)
        val unreadBytes = encodedBundle("unread", ByteArray(10_000) { (it and 0xFF).toByte() })
        store.storeBundle("good", good)
        store.storeBundle("later", otherVersion)
        store.storeBundle("hurt", damaged)
        val unread = store.storeBundle("unread", unreadBytes)

        val outgoing = store.outgoing()

        assertEquals(listOf("good"), outgoing.ready.map { it.second.bundleId })
        assertTrue(outgoing.retry, "A bundle that couldn't be read must be tried again")
        assertEquals(listOf("loss_hurt.marker"), store.listLostMarkers().map { it.name })
        assertTrue(File(dir, "damaged_hurt.bin").readBytes().contentEquals(damaged))
        assertFalse(File(dir, "bundle_hurt.bin").exists())
        assertFalse(File(dir, "damaged_unread.bin").exists())
        assertTrue(File(dir, "bundle_later.bin").readBytes().contentEquals(otherVersion))
        assertTrue(unread.readBytes().contentEquals(unreadBytes))
        assertEquals(3, store.heldSummary().bundles)

        // Once the transient I/O error clears, the untouched bundle is ready immediately (never negatively cached).
        failUnread.set(false)
        val recovered = store.outgoing()
        assertEquals(setOf("good", "unread"), recovered.ready.map { it.second.bundleId }.toSet())
        assertFalse(recovered.retry)

        assertTrue(unread.delete())
        assertTrue(File(dir, "bundle_good.bin").delete())
        assertEquals(WatchSpoolStore.Outgoing(emptyList(), retry = false), store.outgoing(), "Another version's bundle must not keep the watch retrying")
    }

    @Test
    fun scanAdtsFramesHandlesMultiBufferBoundariesMaxFrameAndTrailingJunk() {
        val dir = Files.createTempDirectory("watch-adts-scan").toFile()
        try {
            val frames = mutableListOf<ByteArray>()
            var totalBytes = 0
            // Fill up to offset 16_381 so the next 7-byte ADTS header straddles the 16 KiB buffer boundary.
            repeat(255) {
                val frame = createValidAdtsFrame(payloadSize = 57) // 64 bytes each -> 255 * 64 = 16_320
                frames += frame
                totalBytes += frame.size
            }
            val alignFrame = createValidAdtsFrame(payloadSize = 16_381 - totalBytes - 7) // ends at 16_381
            frames += alignFrame
            totalBytes += alignFrame.size
            assertEquals(16_381, totalBytes)

            // Header straddles byte 16_384 (bytes 16_381..16_387).
            val headerStraddle = createValidAdtsFrame(payloadSize = 93) // 100 bytes -> ends at 16_481
            frames += headerStraddle
            totalBytes += headerStraddle.size

            // Add an exact max-length 13-bit (8191-byte) ADTS frame.
            val maxFrame = createValidAdtsFrame(payloadSize = 8191 - 7)
            assertEquals(8191, maxFrame.size)
            frames += maxFrame
            totalBytes += maxFrame.size

            // Fill close to 32 KiB so a frame body straddles byte 32_768.
            while (totalBytes + 100 < 32_758) {
                val frame = createValidAdtsFrame(payloadSize = 93)
                frames += frame
                totalBytes += frame.size
            }
            val align2 = createValidAdtsFrame(payloadSize = 32_758 - totalBytes - 7) // ends at 32_758
            frames += align2
            totalBytes += align2.size
            val bodyStraddle = createValidAdtsFrame(payloadSize = 193) // header fits before 32_768, body straddles 32_768
            frames += bodyStraddle
            totalBytes += bodyStraddle.size
            assertTrue(totalBytes > 32_768)

            val expectedClean = ByteArrayOutputStream().also { out -> frames.forEach(out::write) }.toByteArray()
            val cleanFile = File(dir, "clean.adts").apply { writeBytes(expectedClean) }

            val cleanScan = scanAdtsFrames(cleanFile)
            assertEquals(frames.size, cleanScan.validFrameCount)
            assertEquals(expectedClean.size.toLong(), cleanScan.validByteCount)
            assertTrue(cleanScan.exactFileMatch)

            // Appending 3 non-ADTS trailing bytes must be flagged as non-exact and dropped when trimming.
            val trailingJunk = File(dir, "trailing_junk.adts").apply {
                writeBytes(expectedClean + byteArrayOf(0x01, 0x02, 0x03))
            }
            val junkScan = scanAdtsFrames(trailingJunk)
            assertEquals(frames.size, junkScan.validFrameCount)
            assertEquals(expectedClean.size.toLong(), junkScan.validByteCount)
            assertFalse(junkScan.exactFileMatch)

            val trimmedOut = ByteArrayOutputStream()
            val trimmedScan = scanAdtsFrames(trailingJunk, trimmedOut)
            assertEquals(frames.size, trimmedScan.validFrameCount)
            assertFalse(trimmedScan.exactFileMatch)
            assertTrue(expectedClean.contentEquals(trimmedOut.toByteArray()))

            // Sync-like < 7 trailing bytes must also be flagged and trimmed cleanly.
            val syncTrailing = File(dir, "sync_trailing.adts").apply {
                writeBytes(expectedClean + byteArrayOf(0xFF.toByte(), 0xF1.toByte(), 0x60.toByte()))
            }
            val syncTrimmed = ByteArrayOutputStream()
            val syncScan = scanAdtsFrames(syncTrailing, syncTrimmed)
            assertEquals(frames.size, syncScan.validFrameCount)
            assertFalse(syncScan.exactFileMatch)
            assertTrue(expectedClean.contentEquals(syncTrimmed.toByteArray()))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun remuxAndSealSessionPassesRawFileDirectlyWhenCleanAndTrimsIntoStagingWhenDirty() {
        val dir = Files.createTempDirectory("watch-direct-vs-trim-remux").toFile()
        val stagingDir = File(dir, "staging")
        try {
            val store = WatchSpoolStore(dir, processGeneration = "p-direct")
            val startEpoch = Instant.parse("2026-11-09T10:00:00Z").toEpochMilli()

            // 1. Clean session (> 16 KiB) remuxes directly from raw_frames.adts without creating a trimmed copy.
            val cleanId = store.startOpenSession(ZoneId.of("UTC"))
            val expectedCleanBytes = ByteArrayOutputStream()
            repeat(300) { i ->
                val frame = createValidAdtsFrame(payloadSize = 63) // 70 B * 300 = 21_000 B
                expectedCleanBytes.write(frame)
                store.appendOpenFrame(TimestampedAudioFrame(startEpoch + i * 64L, frame, 64L), ZoneId.of("UTC"))
            }
            store.closeLiveSession()
            val cleanRaw = store.rawFramesFile(cleanId)
            val cleanCaptured = AtomicReference<File?>()
            val cleanHeader = CourierBundleHeader(1, cleanId, "20261109", "100000_19", startEpoch, startEpoch + 300 * 64L, "UTC", 0, 1L)
            val cleanResult = store.remuxAndSealSession(
                sessionId = cleanId,
                rawFramesFile = cleanRaw,
                header = cleanHeader,
                remuxer = AacAdtsRemuxer { adts, m4a ->
                    cleanCaptured.set(adts.canonicalFile)
                    m4a.writeBytes(adts.readBytes())
                    AacRemux(300 * 64L, m4a.length())
                },
                stagingDir = stagingDir,
            )
            assertTrue(cleanResult is WatchSpoolStore.SealFromRawResult.Sealed)
            assertEquals(cleanRaw.canonicalFile, cleanCaptured.get(), "Clean closed session must remux directly from raw_frames.adts")
            val decodedClean = WatchCourierCodec.decodeBundle(
                (cleanResult as WatchSpoolStore.SealFromRawResult.Sealed).bundleFile.inputStream(),
            )
            assertTrue(decodedClean is CodecResult.Success)
            assertTrue(expectedCleanBytes.toByteArray().contentEquals(decodedClean.value.files.single().bytes))
            assertFalse(cleanRaw.exists(), "Raw session must be retired after seal")
            assertTrue(stagingDir.listFiles().orEmpty().isEmpty(), "Staging directory must have no leftover workdirs")

            // 2. Dirty session (valid frames + 3 trailing junk bytes) remuxes from trimmed staging file and leaves raw untouched until retire.
            val dirtyId = store.startOpenSession(ZoneId.of("UTC"))
            repeat(300) { i ->
                val frame = createValidAdtsFrame(payloadSize = 63)
                store.appendOpenFrame(TimestampedAudioFrame(startEpoch + i * 64L, frame, 64L), ZoneId.of("UTC"))
            }
            store.closeLiveSession()
            val dirtyRaw = store.rawFramesFile(dirtyId)
            FileOutputStream(dirtyRaw, true).use { it.write(byteArrayOf(0x01, 0x02, 0x03)); it.fd.sync() }
            val dirtyRawLenBefore = dirtyRaw.length()
            val dirtyCaptured = AtomicReference<File?>()
            val rawLenDuringRemux = AtomicInteger(-1)
            val dirtyHeader = CourierBundleHeader(1, dirtyId, "20261109", "100000_19", startEpoch, startEpoch + 300 * 64L, "UTC", 0, 1L)
            val dirtyResult = store.remuxAndSealSession(
                sessionId = dirtyId,
                rawFramesFile = dirtyRaw,
                header = dirtyHeader,
                remuxer = AacAdtsRemuxer { adts, m4a ->
                    dirtyCaptured.set(adts.canonicalFile)
                    rawLenDuringRemux.set(dirtyRaw.length().toInt())
                    m4a.writeBytes(adts.readBytes())
                    AacRemux(300 * 64L, m4a.length())
                },
                stagingDir = stagingDir,
            )
            assertTrue(dirtyResult is WatchSpoolStore.SealFromRawResult.Sealed)
            val capturedTrimmed = dirtyCaptured.get()!!
            assertFalse(capturedTrimmed == dirtyRaw.canonicalFile, "Dirty session must remux from a trimmed staging copy")
            assertEquals(stagingDir.canonicalFile, capturedTrimmed.parentFile?.parentFile?.canonicalFile)
            assertEquals(dirtyRawLenBefore.toInt(), rawLenDuringRemux.get(), "raw_frames.adts must remain untouched until seal succeeds")
            val decodedDirty = WatchCourierCodec.decodeBundle(
                (dirtyResult as WatchSpoolStore.SealFromRawResult.Sealed).bundleFile.inputStream(),
            )
            assertTrue(decodedDirty is CodecResult.Success)
            assertTrue(expectedCleanBytes.toByteArray().contentEquals(decodedDirty.value.files.single().bytes))
            assertTrue(stagingDir.listFiles().orEmpty().isEmpty(), "Staging directory must have no leftover workdirs")
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun streamingSealRunsUnlockedDuringWriteWhileCommitAndReadbackRemainAtomic() {
        val dir = Files.createTempDirectory("watch-streaming-seal-lock").toFile()
        try {
            val store = WatchSpoolStore(dir, processGeneration = "p-lock")
            val startEpoch = Instant.parse("2026-11-09T10:00:00Z").toEpochMilli()
            val firstId = store.startOpenSession(ZoneId.of("UTC"))
            store.appendOpenFrame(TimestampedAudioFrame(startEpoch, createValidAdtsFrame(40), 64L), ZoneId.of("UTC"))
            val closedId = store.rotateOpenSession(ZoneId.of("UTC"))
            assertEquals(firstId, closedId)
            val liveId = store.readLiveSessionId()!!

            val validBytes = encodedBundle(closedId)
            val enteredWrite = CountDownLatch(1)
            val releaseWrite = CountDownLatch(1)
            val sealError = AtomicReference<Throwable?>(null)
            val sealThread = Thread {
                try {
                    store.sealSessionBundle(closedId) { out ->
                        enteredWrite.countDown()
                        check(releaseWrite.await(5, TimeUnit.SECONDS))
                        out.write(validBytes)
                    }
                } catch (t: Throwable) {
                    sealError.set(t)
                }
            }.apply { isDaemon = true; start() }

            try {
                assertTrue(enteredWrite.await(5, TimeUnit.SECONDS))
                // appendOpenFrame must proceed without blocking while sealSessionBundle is streaming its temp file.
                val liveFrame = createValidAdtsFrame(48)
                store.appendOpenFrame(TimestampedAudioFrame(startEpoch + 64L, liveFrame, 64L), ZoneId.of("UTC"))
                assertTrue(store.listPendingFiles().isEmpty(), "Hidden staging temp file must never appear as a pending bundle")

                releaseWrite.countDown()
                sealThread.join(5000)
                assertFalse(sealThread.isAlive)
                assertEquals(null, sealError.get())
                assertEquals(listOf(closedId), store.listStagedBundles().map { it.second.bundleId })
                assertFalse(File(dir, "sessions/$closedId").exists())
                assertTrue(File(dir, "sessions/$liveId/raw_frames.adts").readBytes().contentEquals(liveFrame))
            } finally {
                releaseWrite.countDown()
                sealThread.join(5000)
            }

            // Streaming an unreadable bundle must throw UnreadableSealException, delete target, and keep raw session.
            val badSessionId = store.rotateOpenSession(ZoneId.of("UTC"))
            assertFailsWith<WatchSpoolStore.UnreadableSealException> {
                store.sealSessionBundle(badSessionId) { it.write(byteArrayOf(1, 2, 3, 4)) }
            }
            assertFalse(File(dir, "bundle_$badSessionId.bin").exists())
            assertTrue(File(dir, "sessions/$badSessionId/raw_frames.adts").exists())
            assertTrue(dir.listFiles { _, name -> name.endsWith(".tmp") }.orEmpty().isEmpty())
            store.closeLiveSession()
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun aDamagedBundleStaysPutUntilItsLossIsOnRecord() {
        val dir = Files.createTempDirectory("watch-outgoing-marker").toFile()
        val store = WatchSpoolStore(dir)
        store.storeBundle("good", encodedBundle("good"))
        val damaged = store.storeBundle("hurt", byteArrayOf(1, 2, 3, 4))
        val blocker = File(dir, "loss_hurt.marker")
        assertTrue(File(blocker, "in-the-way").mkdirs())

        val blocked = store.outgoing()
        assertEquals(listOf("good"), blocked.ready.map { it.second.bundleId })
        assertTrue(blocked.retry)
        assertTrue(damaged.exists())

        assertTrue(blocker.deleteRecursively())
        assertFalse(store.outgoing().retry)
        assertFalse(damaged.exists())
        assertTrue(store.hasLostMarker())
    }

    @Test
    fun recoverAbandonedSessionsSweepsOrphanedRecoveryStagingWithoutTouchingActiveRecovery() {
        val dir = Files.createTempDirectory("watch-recovery-staging-sweep").toFile()
        try {
            // Seed a crash-orphaned staging directory whose session was already retired.
            val orphanDir = File(dir, "recovery_staging/crashed-session_11111111-1111-1111-1111-111111111111")
            assertTrue(orphanDir.mkdirs())
            File(orphanDir, "remux.m4a").writeBytes(byteArrayOf(1, 2, 3, 4))

            // Start an abandoned session whose recovery will pause mid-remux inside recovery_staging/<oldId>_<uuid>/.
            val before = WatchSpoolStore(dir, processGeneration = "before")
            val oldId = before.startOpenSession(ZoneId.of("UTC"))
            val epoch = Instant.parse("2026-11-09T10:00:00Z").toEpochMilli()
            before.appendOpenFrame(TimestampedAudioFrame(epoch, createValidAdtsFrame(50), 64), ZoneId.of("UTC"))

            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val activeWorkDir = AtomicReference<File?>()
            val failure = AtomicReference<Throwable?>()
            val remuxer = AacAdtsRemuxer { input, output ->
                activeWorkDir.set(output.parentFile)
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                output.writeBytes(input.readBytes())
                AacRemux(64, output.length())
            }
            val recovering = WatchSpoolStore(dir, remuxer, "after")
            val thread = Thread {
                try {
                    recovering.recoverAbandonedSessions()
                } catch (t: Throwable) {
                    failure.set(t)
                }
            }.apply { isDaemon = true; start() }

            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                // Concurrent recovery sweeps the crashed orphan without deleting the active recovery's staging dir.
                val concurrent = WatchSpoolStore(dir, remuxer, "after")
                concurrent.recoverAbandonedSessions()

                assertFalse(orphanDir.exists(), "Crash-orphaned recovery_staging directory must be swept")
                val inFlightDir = activeWorkDir.get()!!
                assertTrue(inFlightDir.isDirectory, "Active recovery staging directory must not be swept")

                release.countDown()
                thread.join(5000)
                assertFalse(thread.isAlive)
                assertEquals(null, failure.get())
                assertEquals(oldId, concurrent.listStagedBundles().single().second.bundleId)
                assertFalse(inFlightDir.exists(), "Completed recovery staging directory must be removed in finally")
            } finally {
                release.countDown()
                thread.join(5000)
            }

            // Even with sessions/ removed, a stray crash orphan in recovery_staging is still swept.
            assertTrue(File(dir, "sessions").deleteRecursively())
            val lateOrphan = File(dir, "recovery_staging/retired-session_22222222-2222-2222-2222-222222222222")
            assertTrue(lateOrphan.mkdirs())
            File(lateOrphan, "remux.m4a").writeBytes(byteArrayOf(5, 6, 7, 8))
            WatchSpoolStore(dir, processGeneration = "after-2").recoverAbandonedSessions()
            assertFalse(lateOrphan.exists(), "Orphan in recovery_staging must be swept even when sessions/ is absent")
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun encodedBundle(id: String, audio: ByteArray = byteArrayOf(1, 2, 3, 4)): ByteArray {
        val start = Instant.parse("2026-11-09T10:00:00Z").toEpochMilli()
        return ByteArrayOutputStream().also {
            WatchCourierCodec.encodeBundle(
                CourierBundleHeader(1, id, "20261109", "100000_300", start, start + 300_000L, "UTC", 0, 1L),
                listOf(CourierFilePayload("audio.m4a", "audio/mp4", WatchCourierCodec.sha256Hex(audio), audio.size.toLong(), audio)),
                it,
            )
        }.toByteArray()
    }
}
