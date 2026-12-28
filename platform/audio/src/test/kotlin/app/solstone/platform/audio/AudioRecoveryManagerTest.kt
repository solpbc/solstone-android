// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.audio

import app.solstone.core.segment.SealedSegment
import app.solstone.core.segment.sha256
import app.solstone.core.spool.GapNoticeStore
import app.solstone.core.spool.SealResult
import app.solstone.core.spool.GapRead
import app.solstone.core.spool.SealedSegmentSink
import app.solstone.core.spool.gapLossFactExists
import app.solstone.core.spool.legacyMaterial
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class AudioRecoveryManagerTest {
    @Test
    fun recoversCompleteAttemptDirAndSealsDirectly() {
        val root = tempDirectory()
        val spoolDir = tempDirectory().toPath()
        val audioDir = File(root, "audio-source")
        val cacheDir = File(root, "cache-source")
        audioDir.mkdirs()

        val attemptId = "rec-test-1"
        val attemptDir = File(audioDir, attemptId).apply { mkdirs() }
        val windowStart = 1700000000000L
        val windowEnd = windowStart + 300_000L
        val info = AudioRecordInfo(
            id = attemptId,
            captureStartEpochMs = windowStart + 1000L,
            zoneId = "UTC",
            utcOffsetSeconds = 0,
            windowStartEpochMs = windowStart,
            windowEndEpochMs = windowEnd,
            openEndEpochMs = windowEnd,
        )
        File(attemptDir, "record.txt").writeText(info.serialize())
        File(attemptDir, "capture.adts").writeBytes("fake-adts-data".encodeToByteArray())

        val sink = FakeSealedSegmentSink()
        val gaps = gapsOf(root)
        val remuxer = FakeRemuxer(durationMs = 299_000L)
        val lookup = AudioSpoolLookup { _, _, _, _, _, _, _, _ -> AudioCommitStatus.NotFound }

        val manager = AudioRecoveryManager(
            audioSourceDir = audioDir,
            cacheAudioDir = cacheDir,
            spoolDir = spoolDir,
            occupiedLeaves = { _, _ -> emptySet() },
            lookup = lookup,
            sealedSink = sink,
            gaps = gaps,
            remuxer = remuxer,
            isReadableM4aProbe = { true },
        )

        manager.recover()

        assertFalse(attemptDir.exists(), "recovered attempt dir should be deleted after seal")
        assertTrue(rows(gaps).none { it.kind == "loss" })
        assertTrue(rows(gaps).any { it.reason == "delivered" })
        assertEquals(1, sink.persisted.size)
        val sealed = sink.persisted.single()
        assertEquals(1, sealed.payloads.size)
        val payload = sealed.payloads.single()
        assertEquals("audio.m4a", payload.ref.name)
        assertEquals(windowStart + 1000L + 299_000L, payload.captureEndEpochMs)
    }

    @Test
    fun subSecondRecoveredRecordingKeysWithOneSecondLen() {
        val sealed = recoverSingle(WINDOW_START, WINDOW_START, WINDOW_END, WINDOW_END, durationMs = 400L)
        assertEquals(1L, segmentLen(sealed.key.segment))
        assertEquals(sealed.key.segment, sealed.wireKeys.segment)
        assertEquals(WINDOW_START + 400L, sealed.payloads.single().captureEndEpochMs)
    }

    @Test
    fun recoveredRecordingPastWindowEndKeysAtOneWindowLen() {
        val sealed = recoverSingle(WINDOW_START, WINDOW_START, WINDOW_END, WINDOW_END + 1_500L, durationMs = 301_500L)
        assertEquals(300L, segmentLen(sealed.key.segment))
        assertEquals(sealed.key.segment, sealed.wireKeys.segment)
        assertEquals(WINDOW_START + 301_500L, sealed.payloads.single().captureEndEpochMs)
    }

    @Test
    fun recoveredRecordingKeepsItsCapturedLen() {
        val sealed = recoverSingle(WINDOW_START + 1_000L, WINDOW_START, WINDOW_END, WINDOW_END, durationMs = 120_400L)
        assertEquals("221321_120", sealed.key.segment)
        assertEquals(WINDOW_START + 121_400L, sealed.payloads.single().captureEndEpochMs)
    }

    @Test
    fun storedSampleDurationWithExistingM4aSkipsRemux() {
        val root = tempDirectory()
        val spoolDir = tempDirectory().toPath()
        val audioDir = File(root, "audio-source")
        val cacheDir = File(root, "cache-source")
        audioDir.mkdirs()

        val attemptId = "rec-stored-duration"
        val attemptDir = File(audioDir, attemptId).apply { mkdirs() }
        val windowStart = 1700000000000L
        val windowEnd = windowStart + 300_000L
        val info = AudioRecordInfo(
            id = attemptId,
            captureStartEpochMs = windowStart + 1000L,
            zoneId = "UTC",
            utcOffsetSeconds = 0,
            windowStartEpochMs = windowStart,
            windowEndEpochMs = windowEnd,
            openEndEpochMs = windowEnd,
            sampleDurationMs = 250_000L,
        )
        File(attemptDir, "record.txt").writeText(info.serialize())
        File(attemptDir, "audio.m4a").writeBytes("existing-m4a-bytes".encodeToByteArray())

        val sink = FakeSealedSegmentSink()
        val gaps = gapsOf(root)
        var remuxCalled = false
        val remuxer = object : AacAdtsRemuxer {
            override fun remux(adts: File, m4a: File): AacRemux {
                remuxCalled = true
                error("remuxer should not be called")
            }
        }
        val lookup = AudioSpoolLookup { _, _, _, _, _, _, _, _ -> AudioCommitStatus.NotFound }

        val manager = AudioRecoveryManager(
            audioSourceDir = audioDir,
            cacheAudioDir = cacheDir,
            spoolDir = spoolDir,
            occupiedLeaves = { _, _ -> emptySet() },
            lookup = lookup,
            sealedSink = sink,
            gaps = gaps,
            remuxer = remuxer,
            isReadableM4aProbe = { true },
        )

        manager.recover()

        assertFalse(remuxCalled)
        assertFalse(attemptDir.exists())
        assertTrue(rows(gaps).none { it.kind == "loss" })
        assertTrue(rows(gaps).any { it.reason == "delivered" })
        assertEquals(1, sink.persisted.size)
        val sealed = sink.persisted.single()
        assertEquals(windowStart + 1000L + 250_000L, sealed.payloads.single().captureEndEpochMs)
    }

    @Test
    fun existingM4aWithoutStoredDurationCallsRemuxerWhenAdtsExists() {
        val root = tempDirectory()
        val spoolDir = tempDirectory().toPath()
        val audioDir = File(root, "audio-source")
        val cacheDir = File(root, "cache-source")
        audioDir.mkdirs()

        val attemptId = "rec-stale-m4a"
        val attemptDir = File(audioDir, attemptId).apply { mkdirs() }
        val windowStart = 1700000000000L
        val windowEnd = windowStart + 300_000L
        val info = AudioRecordInfo(
            id = attemptId,
            captureStartEpochMs = windowStart + 1000L,
            zoneId = "UTC",
            utcOffsetSeconds = 0,
            windowStartEpochMs = windowStart,
            windowEndEpochMs = windowEnd,
            openEndEpochMs = windowEnd,
            sampleDurationMs = null,
        )
        File(attemptDir, "record.txt").writeText(info.serialize())
        File(attemptDir, "audio.m4a").writeBytes("stale-m4a".encodeToByteArray())
        File(attemptDir, "capture.adts").writeBytes("adts-bytes".encodeToByteArray())

        val sink = FakeSealedSegmentSink()
        val gaps = gapsOf(root)
        var remuxCalled = false
        val remuxer = object : AacAdtsRemuxer {
            override fun remux(adts: File, m4a: File): AacRemux {
                remuxCalled = true
                m4a.writeBytes("new-m4a-bytes".encodeToByteArray())
                return AacRemux(sampleDurationMs = 280_000L, outputBytes = m4a.length())
            }
        }
        val lookup = AudioSpoolLookup { _, _, _, _, _, _, _, _ -> AudioCommitStatus.NotFound }

        val manager = AudioRecoveryManager(
            audioSourceDir = audioDir,
            cacheAudioDir = cacheDir,
            spoolDir = spoolDir,
            occupiedLeaves = { _, _ -> emptySet() },
            lookup = lookup,
            sealedSink = sink,
            gaps = gaps,
            remuxer = remuxer,
            isReadableM4aProbe = { true },
        )

        manager.recover()

        assertTrue(remuxCalled)
        assertFalse(attemptDir.exists())
        assertEquals(1, sink.persisted.size)
        assertEquals(windowStart + 1000L + 280_000L, sink.persisted.single().payloads.single().captureEndEpochMs)
    }

    @Test
    fun thrownRemuxKeepsRealAudioAndSaysOnceThatItMayBeLost() {
        val root = tempDirectory()
        val spoolDir = tempDirectory().toPath()
        val audioDir = File(root, "audio-source")
        val cacheDir = File(root, "cache-source")
        audioDir.mkdirs()

        val attemptId = "rec-thrown-remux"
        val attemptDir = File(audioDir, attemptId).apply { mkdirs() }
        val windowStart = 1700000000000L
        val windowEnd = windowStart + 300_000L
        val info = AudioRecordInfo(
            id = attemptId,
            captureStartEpochMs = windowStart,
            zoneId = "UTC",
            utcOffsetSeconds = 0,
            windowStartEpochMs = windowStart,
            windowEndEpochMs = windowEnd,
        )
        File(attemptDir, "record.txt").writeText(info.serialize())
        File(attemptDir, "capture.adts").writeBytes(adtsFrame(40))

        val sink = FakeSealedSegmentSink()
        val gaps = gapsOf(root)
        val remuxer = object : AacAdtsRemuxer {
            override fun remux(adts: File, m4a: File): AacRemux {
                throw RuntimeException("codec explosion")
            }
        }
        val lookup = AudioSpoolLookup { _, _, _, _, _, _, _, _ -> AudioCommitStatus.NotFound }

        val manager = AudioRecoveryManager(
            audioSourceDir = audioDir,
            cacheAudioDir = cacheDir,
            spoolDir = spoolDir,
            occupiedLeaves = { _, _ -> emptySet() },
            lookup = lookup,
            sealedSink = sink,
            gaps = gaps,
            remuxer = remuxer,
            isReadableM4aProbe = { true },
        )

        manager.recover()
        manager.recover()

        assertTrue(attemptDir.exists(), "directory should be kept on thrown remux")
        assertTrue(rows(gaps).any { it.kind == "diagnostic" && it.reason == "remux failed" })
        assertEquals(1, rows(gaps).count { it.kind == "loss" && it.material == attemptId })
        assertTrue(gapLossFactExists(attemptDir.toPath()))
        assertTrue(sink.persisted.isEmpty(), "segment should not be sealed on thrown remux")
    }

    @Test
    fun inFlightAttemptIsSkippedDuringRecovery() {
        val root = tempDirectory()
        val spoolDir = tempDirectory().toPath()
        val audioDir = File(root, "audio-source")
        audioDir.mkdirs()

        val attemptId = "rec-in-flight"
        val attemptDir = File(audioDir, attemptId).apply { mkdirs() }
        val windowStart = 1700000000000L
        val windowEnd = windowStart + 300_000L
        val info = AudioRecordInfo(
            id = attemptId,
            captureStartEpochMs = windowStart,
            zoneId = "UTC",
            utcOffsetSeconds = 0,
            windowStartEpochMs = windowStart,
            windowEndEpochMs = windowEnd,
        )
        File(attemptDir, "record.txt").writeText(info.serialize())
        File(attemptDir, "capture.adts").writeBytes("fake-adts-data".encodeToByteArray())

        val sink = FakeSealedSegmentSink()
        val gaps = gapsOf(root)
        val remuxer = FakeRemuxer(durationMs = 300_000L)
        val lookup = AudioSpoolLookup { _, _, _, _, _, _, _, _ -> AudioCommitStatus.NotFound }

        val manager = AudioRecoveryManager(
            audioSourceDir = audioDir,
            cacheAudioDir = File(root, "cache-source"),
            spoolDir = spoolDir,
            occupiedLeaves = { _, _ -> emptySet() },
            lookup = lookup,
            sealedSink = sink,
            gaps = gaps,
            remuxer = remuxer,
            isReadableM4aProbe = { true },
        )

        manager.recover(inFlightIds = setOf(attemptId))

        assertTrue(attemptDir.exists(), "in-flight attempt dir should be preserved")
        assertTrue(sink.persisted.isEmpty())
        assertTrue(rows(gaps).isEmpty())
    }

    @Test
    fun emptyOrFailedRemuxMarksInterruptionAndDeletesDir() {
        val root = tempDirectory()
        val spoolDir = tempDirectory().toPath()
        val audioDir = File(root, "audio-source")
        audioDir.mkdirs()

        val attemptId = "rec-corrupt"
        val attemptDir = File(audioDir, attemptId).apply { mkdirs() }
        val windowStart = 1700000000000L
        val windowEnd = windowStart + 300_000L
        val info = AudioRecordInfo(
            id = attemptId,
            captureStartEpochMs = windowStart,
            zoneId = "UTC",
            utcOffsetSeconds = 0,
            windowStartEpochMs = windowStart,
            windowEndEpochMs = windowEnd,
        )
        File(attemptDir, "record.txt").writeText(info.serialize())
        File(attemptDir, "capture.adts").writeBytes(ByteArray(0))

        val sink = FakeSealedSegmentSink()
        val gaps = gapsOf(root)
        val remuxer = FakeRemuxer(durationMs = 0L)
        val lookup = AudioSpoolLookup { _, _, _, _, _, _, _, _ -> AudioCommitStatus.NotFound }

        val manager = AudioRecoveryManager(
            audioSourceDir = audioDir,
            cacheAudioDir = File(root, "cache-source"),
            spoolDir = spoolDir,
            occupiedLeaves = { _, _ -> emptySet() },
            lookup = lookup,
            sealedSink = sink,
            gaps = gaps,
            remuxer = remuxer,
            isReadableM4aProbe = { true },
        )

        manager.recover()

        assertFalse(attemptDir.exists(), "failed attempt dir should be deleted")
        assertEquals(listOf("no bytes"), rows(gaps).map { it.reason })
        assertTrue(rows(gaps).none { it.kind == "loss" })
        assertTrue(sink.persisted.isEmpty())
    }

    @Test
    fun aFailedDiagnosticWriteStillDeletesAnEmptyRemux() {
        val root = tempDirectory()
        val audioDir = File(root, "audio-source").apply { mkdirs() }
        val dir = attempt(audioDir, "rec-zero", "bytes".encodeToByteArray())
        val gaps = GapNoticeStore(File(root, "gap").toPath(), beforeWrite = { path ->
            if (path.fileName.toString() == "events.v1") throw java.io.IOException("events")
        })
        manager(root, audioDir, gaps).recover()
        assertFalse(dir.exists())
        assertFalse(gapLossFactExists(dir.toPath()))
    }

    @Test
    fun twoUnreadableLegacyFilesEachKeepACopyAndAFact() {
        val root = tempDirectory()
        val audioDir = File(root, "audio-source").apply { mkdirs() }
        val cache = File(root, "cache/audio-source").apply { mkdirs() }
        val first = File(cache, "a.m4a").apply { writeBytes("one".encodeToByteArray()) }
        val second = File(cache, "b.m4a").apply { writeBytes("two".encodeToByteArray()) }
        val gaps = gapsOf(root)
        AudioRecoveryManager(
            audioDir, cache, tempDirectory().toPath(), { _, _ -> emptySet() },
            AudioSpoolLookup { _, _, _, _, _, _, _, _ -> AudioCommitStatus.NotFound },
            FakeSealedSegmentSink(), gaps, FakeRemuxer(0L),
            hashFile = { "" },
        ).recover()
        assertFalse(first.exists())
        assertFalse(second.exists())
        val losses = rows(gaps).filter { it.kind == "loss" }
        assertEquals(2, losses.size)
        assertEquals(2, losses.map { it.material }.toSet().size)
        val copies = File(audioDir, "legacy").listFiles()?.filter { it.isDirectory }.orEmpty()
        assertEquals(2, copies.size)
        assertTrue(copies.all { gapLossFactExists(it.toPath()) })
        val names = copies.flatMap { it.listFiles()?.map { file -> file.name }.orEmpty() }
        assertTrue(names.contains("a.m4a"))
        assertTrue(names.contains("b.m4a"))
    }

    @Test
    fun legacyCoordinatesMatchDeletesCacheFileWithoutMark() {
        val root = tempDirectory()
        val spoolDir = tempDirectory().toPath()
        val audioDir = File(root, "audio-source").apply { mkdirs() }
        val legacyDir = File(root, "cache/audio-source").apply { mkdirs() }
        val legacyFile = File(legacyDir, "audio-1700000000000.m4a").apply {
            writeBytes("matching-legacy-bytes".encodeToByteArray())
        }

        val gaps = gapsOf(root)
        val manager = AudioRecoveryManager(
            audioSourceDir = audioDir,
            cacheAudioDir = legacyDir,
            spoolDir = spoolDir,
            occupiedLeaves = { _, _ -> emptySet() },
            lookup = object : AudioSpoolLookup {
                override fun findStatus(
                    sha256: String,
                    captureStartEpochMs: Long,
                    captureEndEpochMs: Long,
                    sourceId: String,
                    name: String,
                    day: String,
                    stream: String,
                    segmentLeaf: String,
                ): AudioCommitStatus = AudioCommitStatus.NotFound

                override fun legacyManifestCoordinatesMatch(sha256: String): Boolean = true
            },
            sealedSink = FakeSealedSegmentSink(),
            gaps = gaps,
            remuxer = FakeRemuxer(0L),
            isReadableM4aProbe = { true },
        )

        manager.recover()

        assertFalse(legacyFile.exists(), "matching legacy file should be deleted")
        assertTrue(rows(gaps).isEmpty())
    }

    @Test
    fun legacyUncoordinatedFileMarksAndCopiesUnderLegacyShaDirectory() {
        val root = tempDirectory()
        val spoolDir = tempDirectory().toPath()
        val audioDir = File(root, "audio-source").apply { mkdirs() }
        val legacyDir = File(root, "cache/audio-source").apply { mkdirs() }
        val bytes = "legacy-m4a-bytes".encodeToByteArray()
        val legacyFile = File(legacyDir, "audio-1700000000000.m4a").apply {
            writeBytes(bytes)
        }
        val fileSha = sha256(legacyFile.toPath())

        val gaps = gapsOf(root)
        val manager = AudioRecoveryManager(
            audioSourceDir = audioDir,
            cacheAudioDir = legacyDir,
            spoolDir = spoolDir,
            occupiedLeaves = { _, _ -> emptySet() },
            lookup = object : AudioSpoolLookup {
                override fun findStatus(
                    sha256: String,
                    captureStartEpochMs: Long,
                    captureEndEpochMs: Long,
                    sourceId: String,
                    name: String,
                    day: String,
                    stream: String,
                    segmentLeaf: String,
                ): AudioCommitStatus = AudioCommitStatus.NotFound

                override fun legacyManifestCoordinatesMatch(sha256: String): Boolean = false
            },
            sealedSink = FakeSealedSegmentSink(),
            gaps = gaps,
            remuxer = FakeRemuxer(0L),
            isReadableM4aProbe = { true },
        )

        manager.recover()

        assertFalse(legacyFile.exists(), "legacy audio file should be removed from cache after copy")
        assertEquals(listOf("undeliverable"), rows(gaps).filter { it.kind == "loss" }.map { it.reason })
        assertEquals(legacyMaterial(fileSha), rows(gaps).single { it.kind == "loss" }.material)
        assertTrue(gapLossFactExists(File(audioDir, "legacy/$fileSha").toPath()))
        val preserved = File(audioDir, "legacy/$fileSha/audio-1700000000000.m4a")
        assertTrue(preserved.exists(), "file should be preserved under legacy/<sha>/")
        assertEquals(bytes.decodeToString(), preserved.readText())
    }

    @Test
    fun legacyFileStaysWhenTheLossSyncThrows() {
        val root = tempDirectory()
        val spoolDir = tempDirectory().toPath()
        val audioDir = File(root, "audio-source").apply { mkdirs() }
        val legacyDir = File(root, "cache/audio-source").apply { mkdirs() }
        val legacyFile = File(legacyDir, "audio-1700000000000.m4a").apply {
            writeBytes("legacy-m4a-bytes".encodeToByteArray())
        }

        val gaps = GapNoticeStore(File(root, "gap").toPath(), syncDirectory = { throw java.io.IOException("sync") })
        val manager = AudioRecoveryManager(
            audioSourceDir = audioDir,
            cacheAudioDir = legacyDir,
            spoolDir = spoolDir,
            occupiedLeaves = { _, _ -> emptySet() },
            lookup = object : AudioSpoolLookup {
                override fun findStatus(
                    sha256: String,
                    captureStartEpochMs: Long,
                    captureEndEpochMs: Long,
                    sourceId: String,
                    name: String,
                    day: String,
                    stream: String,
                    segmentLeaf: String,
                ): AudioCommitStatus = AudioCommitStatus.NotFound

                override fun legacyManifestCoordinatesMatch(sha256: String): Boolean = false
            },
            sealedSink = FakeSealedSegmentSink(),
            gaps = gaps,
            remuxer = FakeRemuxer(0L),
            isReadableM4aProbe = { true },
        )

        manager.recover()

        assertTrue(legacyFile.exists(), "legacy file should be kept if the loss write fails")
    }

    @Test
    fun legacyCopyFailureLeavesTheCacheAndWritesNoFactUntilTheCopyCanLand() {
        val root = tempDirectory()
        val audioDir = File(root, "audio-source").apply { mkdirs() }
        val cache = File(root, "cache/audio-source").apply { mkdirs() }
        val bytes = "legacy-m4a-bytes".encodeToByteArray()
        val legacyFile = File(cache, "audio-1700000000000.m4a").apply { writeBytes(bytes) }
        val fileSha = sha256(legacyFile.toPath())
        val blocker = File(audioDir, "legacy").apply { writeBytes(byteArrayOf(1)) }
        val gaps = gapsOf(root)
        val manager = manager(root, audioDir, gaps, cache)

        manager.recover()

        assertTrue(legacyFile.exists())
        assertTrue(blocker.isFile)
        assertTrue(audioDir.walk().none { it.name == "gap-loss" })

        assertTrue(blocker.delete())
        manager.recover()

        assertFalse(legacyFile.exists())
        assertEquals(1, rows(gaps).count { it.kind == "loss" && it.material == legacyMaterial(fileSha) })
        assertTrue(gapLossFactExists(File(audioDir, "legacy/$fileSha").toPath()))
        val preserved = File(audioDir, "legacy/$fileSha/audio-1700000000000.m4a")
        assertTrue(preserved.exists())
        assertEquals(bytes.decodeToString(), preserved.readText())
    }

    @Test
    fun classifyAudioAttemptMatrix() {
        val wireDay = "20261003"
        val wireStream = "main"
        val wireLeaf = "0000"
        val wireId = "$wireDay/$wireStream/$wireLeaf"
        val sha = "sha-test"
        val start = 1000L
        val end = 2000L

        // 1. Sha-only Room match with different capture bounds is NotFound
        val shaOnlyMatch = listOf(
            AudioSpoolFact(
                segmentId = "other-seg",
                sha256 = sha,
                captureStartEpochMs = 3000L,
                captureEndEpochMs = 4000L,
                sourceId = "audio",
                name = "audio.m4a",
                spoolPayloadExists = true,
                spoolPayloadShaMatches = true,
            ),
        )
        assertEquals(
            AudioCommitStatus.NotFound,
            classifyAudioAttempt(sha, start, end, "audio", "audio.m4a", wireDay, wireStream, wireLeaf, shaOnlyMatch),
        )

        // 2. sha + bounds + missing spool file (EVICTED) is a commit
        val evictedFact = listOf(
            AudioSpoolFact(
                segmentId = "other-seg",
                sha256 = sha,
                captureStartEpochMs = start,
                captureEndEpochMs = end,
                sourceId = "audio",
                name = "audio.m4a",
                spoolPayloadExists = false,
                spoolPayloadShaMatches = false,
                confirmedUploaded = true,
            ),
        )
        assertEquals(
            AudioCommitStatus.CommittedMatch,
            classifyAudioAttempt(sha, start, end, "audio", "audio.m4a", wireDay, wireStream, wireLeaf, evictedFact),
        )
        assertEquals(
            AudioCommitStatus.CustodyUnproven,
            classifyAudioAttempt(sha, start, end, "audio", "audio.m4a", wireDay, wireStream, wireLeaf,
                evictedFact.map { it.copy(confirmedUploaded = false) }),
        )
        assertEquals(AudioCommitStatus.CommittedMatch,
            classifyAudioAttempt(sha, start, end, "audio", "audio.m4a", wireDay, wireStream, wireLeaf,
                evictedFact.map { it.copy(spoolPayloadExists = true, spoolPayloadShaMatches = false) }))

        // A readable matching final still needs durable publication.
        val localMatch = evictedFact.single().copy(
            confirmedUploaded = false, spoolPayloadExists = true, spoolPayloadShaMatches = true,
        )
        assertEquals(AudioCommitStatus.CustodyUnproven,
            classifyAudioAttempt(sha, start, end, "audio", "audio.m4a", wireDay, wireStream, wireLeaf, listOf(localMatch)))
        assertEquals(AudioCommitStatus.CommittedMatch,
            classifyAudioAttempt(sha, start, end, "audio", "audio.m4a", wireDay, wireStream, wireLeaf,
                listOf(localMatch.copy(spoolCustodyDurable = true))))

        // 3. same bounds with a different sha is a collision
        val differentShaSameBounds = listOf(
            AudioSpoolFact(
                segmentId = "other-seg",
                sha256 = "different-sha",
                captureStartEpochMs = start,
                captureEndEpochMs = end,
                sourceId = "audio",
                name = "audio.m4a",
                spoolPayloadExists = true,
                spoolPayloadShaMatches = true,
            ),
        )
        assertEquals(
            AudioCommitStatus.IdentityCollisionDifferentBytes(boundsEqual = true),
            classifyAudioAttempt(sha, start, end, "audio", "audio.m4a", wireDay, wireStream, wireLeaf, differentShaSameBounds),
        )

        // 4. spool file present with a different hash is collision / not a commit
        val hashMismatchFact = listOf(
            AudioSpoolFact(
                segmentId = "other-seg",
                sha256 = sha,
                captureStartEpochMs = start,
                captureEndEpochMs = end,
                sourceId = "audio",
                name = "audio.m4a",
                spoolPayloadExists = true,
                spoolPayloadShaMatches = false,
            ),
        )
        assertEquals(
            AudioCommitStatus.IdentityCollisionDifferentBytes(boundsEqual = true),
            classifyAudioAttempt(sha, start, end, "audio", "audio.m4a", wireDay, wireStream, wireLeaf, hashMismatchFact),
        )

        val differentBoundsSameWire = listOf(
            AudioSpoolFact(
                segmentId = wireId,
                sha256 = "different-sha",
                captureStartEpochMs = 3_000L,
                captureEndEpochMs = 4_000L,
                sourceId = "audio",
                name = "audio.m4a",
                spoolPayloadExists = true,
                spoolPayloadShaMatches = true,
            ),
        )
        assertEquals(
            AudioCommitStatus.IdentityCollisionDifferentBytes(boundsEqual = false),
            classifyAudioAttempt(sha, start, end, "audio", "audio.m4a", wireDay, wireStream, wireLeaf, differentBoundsSameWire),
        )
    }

    @Test
    fun longHeaderlessAdtsDeletedIsALossAndAShortDeclaredFrameIsADiagnostic() {
        val root = tempDirectory()
        val audioDir = File(root, "audio-source").apply { mkdirs() }
        val longDir = attempt(audioDir, "rec-long", ByteArray(8192))
        val shortFrame = ByteArray(100)
        shortFrame[0] = 0xFF.toByte()
        shortFrame[1] = 0xF1.toByte()
        shortFrame[3] = 0
        shortFrame[4] = 25
        shortFrame[5] = 0
        val shortDir = attempt(audioDir, "rec-short", shortFrame)
        val gaps = gapsOf(root)
        AudioRecoveryManager(
            audioDir, File(root, "cache"), tempDirectory().toPath(), { _, _ -> emptySet() },
            AudioSpoolLookup { _, _, _, _, _, _, _, _ -> AudioCommitStatus.NotFound },
            FakeSealedSegmentSink(), gaps, object : AacAdtsRemuxer {
                override fun remux(adts: File, m4a: File) = AacRemux(0L, 0L)
            },
        ).recover()
        assertFalse(longDir.exists())
        assertTrue(rows(gaps).any { it.kind == "loss" && it.material == "rec-long" && it.reason == "undeliverable" })
        assertFalse(gapLossFactExists(longDir.toPath()))
        assertFalse(shortDir.exists())
        assertTrue(rows(gaps).any { it.kind == "diagnostic" && it.material == "rec-short" && it.reason == "empty recording" })
    }

    @Test
    fun nonEmptyM4aWithNoRecordIsALossAndAFactAndStaysOutAfterTheEventFileIsDeleted() {
        val root = tempDirectory()
        val audioDir = File(root, "audio-source").apply { mkdirs() }
        val dir = File(audioDir, "rec-m4a").apply { mkdirs() }
        File(dir, "audio.m4a").writeBytes("m4a-bytes".encodeToByteArray())
        val gaps = gapsOf(root)
        val manager = manager(root, audioDir, gaps)
        manager.recover()
        assertTrue(dir.exists())
        assertEquals(1, rows(gaps).count { it.kind == "loss" && it.material == "rec-m4a" })
        assertTrue(gapLossFactExists(dir.toPath()))
        File(root, "gap/events.v1").delete()
        manager.recover()
        assertTrue(dir.exists())
        assertTrue(rows(gaps).none { it.material == "rec-m4a" })
        assertTrue(gapLossFactExists(dir.toPath()))
    }

    @Test
    fun emptyRecordingFolderIsADiagnosticAndIsNotWaitingBytes() {
        val root = tempDirectory()
        val audioDir = File(root, "audio-source").apply { mkdirs() }
        val dir = File(audioDir, "rec-empty").apply { mkdirs() }
        val gaps = gapsOf(root)
        manager(root, audioDir, gaps).recover()
        assertTrue(dir.exists())
        assertEquals(listOf("no bytes"), rows(gaps).map { it.reason })
        assertFalse(gapLossFactExists(dir.toPath()))
    }

    @Test
    fun sameBoundsCollisionStaysWaitingAndDifferentBoundsIsALossWithAFact() {
        val sameRoot = tempDirectory()
        val sameDir = File(sameRoot, "audio-source").apply { mkdirs() }
        val same = prepared(sameDir, "rec-same")
        val sameGaps = gapsOf(sameRoot)
        collide(sameRoot, sameDir, sameGaps, boundsEqual = true)
        assertTrue(same.exists())
        assertTrue(rows(sameGaps).any { it.material == "rec-same" && it.reason == "same bounds" && it.kind == "diagnostic" })
        assertFalse(gapLossFactExists(same.toPath()))

        val diffRoot = tempDirectory()
        val diffDir = File(diffRoot, "audio-source").apply { mkdirs() }
        val different = prepared(diffDir, "rec-diff")
        val diffGaps = gapsOf(diffRoot)
        collide(diffRoot, diffDir, diffGaps, boundsEqual = false)
        assertTrue(different.exists())
        assertTrue(rows(diffGaps).any { it.material == "rec-diff" && it.kind == "loss" && it.reason == "undeliverable" })
        assertTrue(gapLossFactExists(different.toPath()))
    }

    @Test
    fun failedLossWriteLeavesNoFactAndTheNextPassRecordsTheLoss() {
        val root = tempDirectory()
        val audioDir = File(root, "audio-source").apply { mkdirs() }
        val dir = File(audioDir, "rec-retry").apply { mkdirs() }
        File(dir, "audio.m4a").writeBytes("bytes".encodeToByteArray())
        var fail = true
        val gaps = GapNoticeStore(File(root, "gap").toPath(), syncDirectory = { if (fail) throw java.io.IOException("sync") })
        val manager = manager(root, audioDir, gaps)
        manager.recover()
        assertTrue(dir.exists())
        assertFalse(gapLossFactExists(dir.toPath()))
        fail = false
        manager.recover()
        assertEquals(1, rows(gaps).count { it.kind == "loss" && it.material == "rec-retry" })
        assertTrue(gapLossFactExists(dir.toPath()))
    }

    @Test
    fun legacyZeroBytesMovesWithoutAFactAndAnExistingFactDeletesTheCache() {
        val root = tempDirectory()
        val audioDir = File(root, "audio-source").apply { mkdirs() }
        val cache = File(root, "cache/audio-source").apply { mkdirs() }
        val empty = File(cache, "empty.m4a").apply { writeBytes(ByteArray(0)) }
        val gaps = gapsOf(root)
        manager(root, audioDir, gaps, cache).recover()
        assertFalse(empty.exists())
        assertTrue(rows(gaps).any { it.reason == "no bytes" && it.material.startsWith("legacy-") })
        assertTrue(File(audioDir, "legacy").walk().none { it.name == "gap-loss" })

        val again = File(cache, "again.m4a").apply { writeBytes("again".encodeToByteArray()) }
        val sha = sha256(again.toPath())
        val factDir = File(audioDir, "legacy/$sha").apply { mkdirs() }
        File(factDir, "gap-loss").writeBytes(ByteArray(0))
        val before = rows(gaps).size
        manager(root, audioDir, gaps, cache).recover()
        assertFalse(again.exists())
        assertEquals(before, rows(gaps).size)
    }

    @Test
    fun legacyCacheAlreadyDeliveredMatrix() {
        val sha = "sha-legacy"
        val start = 1000L
        val end = 2000L

        // Valid delivered fact
        val validFact = AudioSpoolFact(
            segmentId = "seg-1",
            sha256 = sha,
            captureStartEpochMs = start,
            captureEndEpochMs = end,
            sourceId = "audio",
            name = "audio.m4a",
            spoolPayloadExists = true,
            spoolPayloadShaMatches = true,
            zoneId = "UTC",
            spoolCustodyDurable = true,
        )
        assertTrue(legacyCacheAlreadyDelivered(sha, listOf(validFact)))
        assertFalse(legacyCacheAlreadyDelivered(sha, listOf(validFact.copy(spoolCustodyDurable = false))))
        assertFalse(legacyCacheAlreadyDelivered(sha, listOf(validFact.copy(sourceId = "camera"))))

        // No zone / blank zone -> false
        assertFalse(legacyCacheAlreadyDelivered(sha, listOf(validFact.copy(zoneId = null))))
        assertFalse(legacyCacheAlreadyDelivered(sha, listOf(validFact.copy(zoneId = ""))))

        // Spool payload missing -> false
        assertFalse(legacyCacheAlreadyDelivered(sha, listOf(validFact.copy(spoolPayloadExists = false))))

        // Spool payload hash mismatch -> false
        assertFalse(legacyCacheAlreadyDelivered(sha, listOf(validFact.copy(spoolPayloadShaMatches = false))))

        // captureEnd <= captureStart -> false
        assertFalse(legacyCacheAlreadyDelivered(sha, listOf(validFact.copy(captureEndEpochMs = start))))

        // Different sha -> false
        assertFalse(legacyCacheAlreadyDelivered("other-sha", listOf(validFact)))
    }

    private fun recoverSingle(
        captureStartEpochMs: Long,
        windowStartEpochMs: Long,
        windowEndEpochMs: Long,
        openEndEpochMs: Long,
        durationMs: Long,
    ): SealedSegment {
        val root = tempDirectory()
        val audioDir = File(root, "audio-source")
        val attemptId = "rec-len-test"
        val attemptDir = File(audioDir, attemptId).apply { mkdirs() }
        val info = AudioRecordInfo(
            id = attemptId,
            captureStartEpochMs = captureStartEpochMs,
            zoneId = "UTC",
            utcOffsetSeconds = 0,
            windowStartEpochMs = windowStartEpochMs,
            windowEndEpochMs = windowEndEpochMs,
            openEndEpochMs = openEndEpochMs,
        )
        File(attemptDir, "record.txt").writeText(info.serialize())
        File(attemptDir, "capture.adts").writeBytes("fake-adts-data".encodeToByteArray())
        val sink = FakeSealedSegmentSink()
        val gaps = gapsOf(root)

        AudioRecoveryManager(
            audioSourceDir = audioDir,
            cacheAudioDir = File(root, "cache-source"),
            spoolDir = tempDirectory().toPath(),
            occupiedLeaves = { _, _ -> emptySet() },
            lookup = AudioSpoolLookup { _, _, _, _, _, _, _, _ -> AudioCommitStatus.NotFound },
            sealedSink = sink,
            gaps = gaps,
            remuxer = FakeRemuxer(durationMs = durationMs),
            isReadableM4aProbe = { true },
        ).recover()

        assertTrue(rows(gaps).none { it.kind == "loss" })
        assertTrue(rows(gaps).any { it.reason == "delivered" })
        assertFalse(attemptDir.exists())
        return sink.persisted.single()
    }

    private fun segmentLen(segment: String): Long = segment.substringAfter('_').toLong()

    private fun tempDirectory(): File = Files.createTempDirectory("recovery-test").toFile()

    private class FakeRemuxer(private val durationMs: Long) : AacAdtsRemuxer {
        override fun remux(adts: File, m4a: File): AacRemux {
            if (!adts.exists() || adts.length() == 0L || durationMs <= 0L) {
                return AacRemux(0L, 0L)
            }
            m4a.writeBytes(adts.readBytes())
            return AacRemux(sampleDurationMs = durationMs, outputBytes = m4a.length())
        }
    }

    private fun attempt(audioDir: File, id: String, adts: ByteArray): File {
        val dir = File(audioDir, id).apply { mkdirs() }
        File(dir, "record.txt").writeText(AudioRecordInfo(id, 1_700_000_000_000L, "UTC", 0, 1_700_000_000_000L, 1_700_000_300_000L).serialize())
        File(dir, "capture.adts").writeBytes(adts)
        return dir
    }

    private fun prepared(audioDir: File, id: String): File {
        val dir = attempt(audioDir, id, "fake-adts-data".encodeToByteArray())
        return dir
    }

    private fun collide(root: File, audioDir: File, gaps: GapNoticeStore, boundsEqual: Boolean) {
        AudioRecoveryManager(
            audioDir, File(root, "cache"), tempDirectory().toPath(), { _, _ -> emptySet() },
            AudioSpoolLookup { _, _, _, _, _, _, _, _ -> AudioCommitStatus.IdentityCollisionDifferentBytes(boundsEqual) },
            FakeSealedSegmentSink(), gaps, FakeRemuxer(1_000L), isReadableM4aProbe = { true },
        ).recover()
    }

    private fun manager(root: File, audioDir: File, gaps: GapNoticeStore, cache: File = File(root, "cache")) =
        AudioRecoveryManager(
            audioDir, cache, tempDirectory().toPath(), { _, _ -> emptySet() },
            AudioSpoolLookup { _, _, _, _, _, _, _, _ -> AudioCommitStatus.NotFound },
            FakeSealedSegmentSink(), gaps, FakeRemuxer(0L),
        )

    private fun gapsOf(root: File) = GapNoticeStore(File(root, "gap").toPath())

    private fun rows(store: GapNoticeStore) =
        assertIs<GapRead.Ready>(store.read(ZoneId.of("UTC"))).rows

    private class FakeSealedSegmentSink : SealedSegmentSink {
        val persisted = mutableListOf<SealedSegment>()
        override fun persistSealed(segment: SealedSegment, result: SealResult, sealedAtEpochMs: Long) {
            persisted += segment
        }
    }

    private companion object {
        const val WINDOW_START = 1_700_000_000_000L
        const val WINDOW_END = WINDOW_START + 300_000L
    }

    private fun recovering(
        root: File,
        audioDir: File,
        gaps: GapNoticeStore,
        sink: SealedSegmentSink = FakeSealedSegmentSink(),
        readRaw: (File) -> ByteArray = File::readBytes,
        remux: (File, File) -> AacRemux,
    ) = AudioRecoveryManager(
        audioDir, File(root, "cache"), tempDirectory().toPath(), { _, _ -> emptySet() },
        AudioSpoolLookup { _, _, _, _, _, _, _, _ -> AudioCommitStatus.NotFound },
        sink, gaps, object : AacAdtsRemuxer {
            override fun remux(adts: File, m4a: File) = remux(adts, m4a)
        },
        isReadableM4aProbe = { true },
        readRaw = readRaw,
    )

    @Test
    fun audioThatCameBackEmptyOnceIsDeliveredAtTheNextStart() {
        val root = tempDirectory()
        val audioDir = File(root, "audio-source").apply { mkdirs() }
        val dir = attempt(audioDir, "rec-later", adtsFrame(40))
        val gaps = gapsOf(root)
        val sink = FakeSealedSegmentSink()
        var ready = false
        val manager = recovering(root, audioDir, gaps, sink) { adts, m4a ->
            if (!ready) AacRemux(0L, 0L) else {
                m4a.writeBytes(adts.readBytes())
                AacRemux(sampleDurationMs = 5_000L, outputBytes = m4a.length())
            }
        }
        manager.recover()
        assertTrue(File(dir, "capture.adts").exists())
        assertTrue(sink.persisted.isEmpty())
        ready = true
        manager.recover()
        assertEquals(1, sink.persisted.size)
        assertFalse(dir.exists())
    }

    @Test
    fun aRecordingThatCannotBeReadIsKeptWithoutCallingItLost() {
        val root = tempDirectory()
        val audioDir = File(root, "audio-source").apply { mkdirs() }
        val dir = attempt(audioDir, "rec-unread", ByteArray(8192))
        val gaps = gapsOf(root)
        recovering(root, audioDir, gaps, readRaw = { throw java.io.IOException("read") }) { _, _ -> AacRemux(0L, 0L) }.recover()
        assertTrue(File(dir, "capture.adts").exists())
        assertTrue(rows(gaps).none { it.kind == "loss" })
    }

    @Test
    fun aThrownRemuxOverBytesWithNoFrameRetiresTheRecording() {
        val root = tempDirectory()
        val audioDir = File(root, "audio-source").apply { mkdirs() }
        val dir = attempt(audioDir, "rec-noise", ByteArray(8192))
        val gaps = gapsOf(root)
        recovering(root, audioDir, gaps) { _, _ -> throw IllegalStateException("no track") }.recover()
        assertFalse(dir.exists())
        assertEquals(1, rows(gaps).count { it.kind == "loss" && it.material == "rec-noise" })
    }

    @Test
    fun onlyACompleteFrameCountsAsAudio() {
        fun of(bytes: ByteArray) = rawAudio(File("unused")) { bytes }
        assertEquals(RawAudio.FRAMES, of(adtsFrame(40)))
        assertEquals(RawAudio.FRAMES, of(ByteArray(13) { 7 } + adtsFrame(40)))
        assertEquals(RawAudio.NONE, of(adtsFrame(40).copyOf(39)))
        assertEquals(RawAudio.NONE, of(adtsFrame(7)))
        assertEquals(RawAudio.NONE, of(ByteArray(4096)))
        assertEquals(RawAudio.NONE, of(ByteArray(0)))
        assertEquals(RawAudio.UNREAD, rawAudio(File("unused")) { throw java.io.IOException("read") })
    }
}
