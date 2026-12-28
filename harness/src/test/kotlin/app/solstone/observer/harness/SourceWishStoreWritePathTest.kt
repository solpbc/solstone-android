// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.harness

import app.solstone.core.sources.EmissionSink
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import app.solstone.core.model.SourceState
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SourceWishStoreWritePathTest {
    @Test
    fun setWishWritesOnlyThatSourceAndTheRebuiltRegistryStartsNeither() {
        val dir = Files.createTempDirectory("source-wishes-write").toFile()
        val file = dir.resolve("source-wishes")
        val audio = FakeSourceEngine()
        val location = FakeSourceEngine()
        val first = sourceRegistry(
            registrations = listOf(
                SourceRegistration("audio", audio),
                SourceRegistration("location", location),
            ),
            wishStore = FileSourceWishStore(file),
        )
        assertIs<SourceToggleResult.Applied>(first.setWish("audio", SourceWish.Off))

        val rebuiltAudio = FakeSourceEngine()
        val rebuiltLocation = FakeSourceEngine()
        val rebuilt = sourceRegistry(
            registrations = listOf(
                SourceRegistration("audio", rebuiltAudio),
                SourceRegistration("location", rebuiltLocation),
            ),
            wishStore = FileSourceWishStore(file),
        )
        // 🔴 The file holds ONE line. This test asserted `location == On` and that its engine
        // started — both of which the old whole-map write satisfied by writing an entry for a source
        // the owner never touched. Asserting the persisted bytes is what makes the leak visible.
        assertEquals("audio\tOff\n", file.readText())

        val snapshot = rebuilt.snapshot()
        val audioRow = snapshot.sources.single { it.sourceId == "audio" }
        val locationRow = snapshot.sources.single { it.sourceId == "location" }
        assertEquals(SourceWish.Off, audioRow.wish)
        assertTrue(audioRow.wishExpressed, "the owner chose this one")
        assertEquals(SourceState.OFF, audioRow.state)
        // ⛔ Not `On`, and ⛔ not `off` either: location was never chosen, so it is neither running
        // nor a choice the owner made.
        assertEquals(SourceWish.Off, locationRow.wish)
        assertFalse(locationRow.wishExpressed, "the owner never touched location")
        assertEquals(SourceState.READY_TO_SET_UP, locationRow.state)
        rebuilt.engines.forEach { it.start(EmissionSink { }) }
        assertEquals(0, rebuiltAudio.startCalls)
        assertEquals(0, rebuiltLocation.startCalls)
    }

    @Test
    fun aFileWithNothingUsableInItCannotBeReadAndAnEmptyOneIsEmpty() {
        val file = Files.createTempDirectory("wish-read").toFile().resolve("source-wishes")
        fun read(text: String): WishStoreState {
            file.writeText(text)
            return FileSourceWishStore(file).read()
        }
        assertEquals(WishStoreState.Loaded(emptyMap()), read(""))
        assertEquals(WishStoreState.Loaded(emptyMap()), read("\n\n"))
        for (damaged in listOf("audio", "audio\tO", "\u0000\u0000\u0000", "audio On\ncamera Off", "\tOn")) {
            val state = read(damaged)
            assertIs<WishStoreState.Unreadable>(state, damaged)
            assertEquals(WishStoreReadFailureKind.DAMAGED_CONTENT, state.kind, damaged)
            assertTrue(state.detail.startsWith("parse error:"), "unexpected detail for $damaged: ${state.detail}")
            assertFalse(state.detail.contains("audio"), "detail must not leak raw line text: ${state.detail}")
            assertFalse(state.detail.contains("camera"), "detail must not leak raw line text: ${state.detail}")
        }
        assertEquals(
            WishStoreState.Loaded(mapOf("audio" to SourceWish.On, "later-source" to SourceWish.On, "camera" to SourceWish.Off)),
            read("audio\tOn\n\nlater-source\tOn\ncamera\t\naudio\t?\n"),
        )
    }

    @Test
    fun unreadableIoAndInvalidUtf8ClassifyKindAndSanitizeDetails() {
        val dir = Files.createTempDirectory("wish-io-sanitize").toFile()
        val asDir = dir.resolve("source-wishes-dir")
        assertTrue(asDir.mkdir())
        val dirState = FileSourceWishStore(asDir).read()
        assertIs<WishStoreState.Unreadable>(dirState)
        assertEquals(WishStoreReadFailureKind.IO_ERROR, dirState.kind)
        assertTrue(dirState.detail.isNotBlank())
        assertFalse(dirState.detail.contains(asDir.absolutePath), "must strip file path: ${dirState.detail}")

        val badUtf8 = dir.resolve("bad-utf8")
        badUtf8.writeBytes(byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x80.toByte()))
        val utf8State = FileSourceWishStore(badUtf8).read()
        assertIs<WishStoreState.Unreadable>(utf8State)
        assertEquals(WishStoreReadFailureKind.DAMAGED_CONTENT, utf8State.kind)
        assertTrue(utf8State.detail.contains("MalformedInputException") || utf8State.detail.contains("CharacterCodingException"), utf8State.detail)

        val codingDetail = sanitizeWishStoreError(java.nio.charset.MalformedInputException(1))
        assertTrue(codingDetail.startsWith("MalformedInputException"), codingDetail)

        val target = java.io.File("/data/user/0/app.solstone/files/source-wishes")
        val ioErr = java.io.IOException(
            "/data/user/0/app.solstone/files/source-wishes: open failed: EACCES (Permission denied) token=abc123456789012345678901234 https://journal.local/x 192.168.1.5:7657",
        )
        val sanitized = sanitizeWishStoreError(ioErr, target)
        assertTrue(sanitized.startsWith("IOException:"), sanitized)
        assertTrue(sanitized.contains("EACCES (Permission denied)"), sanitized)
        assertFalse(sanitized.contains("/data/user"), sanitized)
        assertFalse(sanitized.contains("abc123456789"), sanitized)
        assertFalse(sanitized.contains("journal.local"), sanitized)
        assertFalse(sanitized.contains("192.168.1.5"), sanitized)
    }

    @Test
    fun saveAllClassifiesByteOutcomesCorrectly() {
        val dir = Files.createTempDirectory("source-wishes-classify").toFile()
        val file = dir.resolve("source-wishes")
        file.writeText("audio\tOn\n")

        // 1. Success -> Committed
        val store = FileSourceWishStore(file)
        val res1 = store.saveAll(mapOf("audio" to SourceWish.Off))
        assertEquals(WishSaveOutcome.Committed, res1)
        assertEquals("audio\tOff\n", file.readText())

        // 2. Failure during write/force before move -> OriginalIntact, original file bytes unchanged
        val failingWriteStore = FileSourceWishStore(
            file = file,
            nio = object : FileSourceWishStore.NioOps by FileSourceWishStore.RealNioOps {
                override fun write(path: java.nio.file.Path, bytes: ByteArray) {
                    throw RuntimeException("write failed")
                }
            },
        )
        val res2 = failingWriteStore.saveAll(mapOf("audio" to SourceWish.On))
        assertIs<WishSaveOutcome.OriginalIntact>(res2)
        assertTrue(res2.detail?.startsWith("write failed:") == true)
        assertEquals("audio\tOff\n", file.readText())

        val failingForceStore = FileSourceWishStore(
            file = file,
            nio = object : FileSourceWishStore.NioOps by FileSourceWishStore.RealNioOps {
                override fun force(path: java.nio.file.Path) {
                    throw RuntimeException("force failed")
                }
            },
        )
        val res3 = failingForceStore.saveAll(mapOf("audio" to SourceWish.On))
        assertIs<WishSaveOutcome.OriginalIntact>(res3)
        assertEquals("audio\tOff\n", file.readText())

        // 3. moveAtomic throws AtomicMoveNotSupportedException, then moveReplace throws without changing target -> OriginalIntact
        val failingFallbackMoveStore = FileSourceWishStore(
            file = file,
            nio = object : FileSourceWishStore.NioOps by FileSourceWishStore.RealNioOps {
                override fun moveAtomic(source: java.nio.file.Path, target: java.nio.file.Path) {
                    throw java.nio.file.AtomicMoveNotSupportedException("source", "target", "atomic move unsupported")
                }
                override fun moveReplace(source: java.nio.file.Path, target: java.nio.file.Path) {
                    throw RuntimeException("replace move failed")
                }
            },
        )
        val res4 = failingFallbackMoveStore.saveAll(mapOf("audio" to SourceWish.On))
        assertIs<WishSaveOutcome.OriginalIntact>(res4)
        assertEquals("audio\tOff\n", file.readText())

        // 4. Failure during/after move where target file was altered -> Uncertain
        val uncertainStore = FileSourceWishStore(
            file = file,
            nio = object : FileSourceWishStore.NioOps by FileSourceWishStore.RealNioOps {
                override fun moveAtomic(source: java.nio.file.Path, target: java.nio.file.Path) {
                    Files.write(target, byteArrayOf(1, 2, 3))
                    throw RuntimeException("corrupted during move")
                }
                override fun moveReplace(source: java.nio.file.Path, target: java.nio.file.Path) {
                    Files.write(target, byteArrayOf(1, 2, 3))
                    throw RuntimeException("corrupted during move")
                }
            },
        )
        val res5 = uncertainStore.saveAll(mapOf("audio" to SourceWish.On))
        assertIs<WishSaveOutcome.Uncertain>(res5)
    }

    @Test
    fun deletedTargetIsUncertainAfterFailedMove() {
        val dir = Files.createTempDirectory("source-wishes-deleted-target").toFile()
        val file = dir.resolve("source-wishes")
        file.writeText("audio\tOn\n")

        val store = FileSourceWishStore(
            file = file,
            nio = object : FileSourceWishStore.NioOps by FileSourceWishStore.RealNioOps {
                override fun moveAtomic(source: java.nio.file.Path, target: java.nio.file.Path) {
                    Files.delete(target)
                    throw RuntimeException("target disappeared during move")
                }
            },
        )

        assertIs<WishSaveOutcome.Uncertain>(store.saveAll(mapOf("audio" to SourceWish.Off)))
        assertFalse(file.exists())
    }

    @Test
    fun failedSaveRollsBackInMemoryStateAndReturnsNotSaved() {
        val dir = Files.createTempDirectory("source-wishes-rollback").toFile()
        val file = dir.resolve("source-wishes")
        file.writeText("audio\tOn\n")

        val failingStore = FileSourceWishStore(
            file = file,
            nio = object : FileSourceWishStore.NioOps by FileSourceWishStore.RealNioOps {
                override fun moveAtomic(source: java.nio.file.Path, target: java.nio.file.Path) {
                    throw RuntimeException("simulated write failure")
                }
                override fun moveReplace(source: java.nio.file.Path, target: java.nio.file.Path) {
                    throw RuntimeException("simulated write failure")
                }
            },
        )

        val audio = FakeSourceEngine()
        val registry = sourceRegistry(
            registrations = listOf(SourceRegistration("audio", audio)),
            wishStore = failingStore,
        )

        val result = registry.setWish("audio", SourceWish.Off)
        assertIs<SourceToggleResult.NotSaved>(result)
        assertIs<WishSaveOutcome.OriginalIntact>(result.outcome)

        // Verify in-memory wish was rolled back to On
        val audioRow = registry.snapshot().sources.single { it.sourceId == "audio" }
        assertEquals(SourceWish.On, audioRow.wish)
    }
}
