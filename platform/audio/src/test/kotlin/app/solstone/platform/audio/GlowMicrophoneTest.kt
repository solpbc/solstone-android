// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.audio

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GlowMicrophoneTest {
    @Test
    fun closeJoinsAndInterruptsReaderBeforeReleasingAndRemovesTickCallbacks() {
        val events = CopyOnWriteArrayList<String>()
        val started = CountDownLatch(1)
        val block = CountDownLatch(1)
        val threadRef = AtomicReference<Thread?>(null)
        val readerThread = Thread({
            started.countDown()
            try {
                block.await()
            } catch (_: InterruptedException) {
                events += "reader-exit"
            }
        }, "glow-audio-test")
        threadRef.set(readerThread)
        readerThread.start()
        assertTrue(started.await(3, TimeUnit.SECONDS))

        closeGlowMicrophone(
            fence = { events += "fence" },
            removePendingTick = { events += "removeTick" },
            takeRecord = { true },
            stopRecord = { events += "stop" },
            releaseRecord = {
                assertFalse(readerThread.isAlive, "reader must have stopped before release")
                events += "release"
            },
            reader = threadRef::get,
            clearReader = { threadRef.set(null) },
            saveFailed = { false },
            joinTimeoutMs = 10L,
            interruptJoinTimeoutMs = 5_000L,
        )

        assertNull(threadRef.get())
        assertEquals(listOf("fence", "removeTick", "stop", "reader-exit", "release"), events)
    }

    @Test
    fun closeReleasesAudioRecordBeforeThrowingOnSaveFailed() {
        val events = CopyOnWriteArrayList<String>()
        val readerThread = Thread({ events += "reader-exit" }, "glow-audio-save-fail").apply { start() }
        readerThread.join(5_000L)
        val threadRef = AtomicReference<Thread?>(readerThread)

        assertFailsWith<IllegalStateException> {
            closeGlowMicrophone(
                fence = { events += "fence" },
                removePendingTick = { events += "removeTick" },
                takeRecord = { true },
                stopRecord = { events += "stop" },
                releaseRecord = { events += "release" },
                reader = threadRef::get,
                clearReader = { threadRef.set(null) },
                saveFailed = { true },
            )
        }

        assertNull(threadRef.get())
        assertEquals(listOf("reader-exit", "fence", "removeTick", "stop", "release"), events)
    }

    @Test
    fun closeThrowsWithoutReleasingWhenReaderCannotExit() {
        val started = CountDownLatch(1)
        val releaseTest = AtomicBoolean(false)
        val releaseLatch = CountDownLatch(1)
        var released = false
        val wedged = Thread({
            started.countDown()
            while (!releaseTest.get()) {
                try {
                    releaseLatch.await()
                } catch (_: InterruptedException) {
                    // Simulate a native read that does not exit on interrupt.
                }
            }
        }, "glow-audio-wedged")
        val threadRef = AtomicReference<Thread?>(wedged)
        wedged.start()
        try {
            assertTrue(started.await(3, TimeUnit.SECONDS))
            assertFailsWith<IllegalStateException> {
                closeGlowMicrophone(
                    fence = {},
                    removePendingTick = {},
                    takeRecord = { true },
                    stopRecord = {},
                    releaseRecord = { released = true },
                    reader = threadRef::get,
                    clearReader = { threadRef.set(null) },
                    saveFailed = { false },
                    joinTimeoutMs = 10L,
                    interruptJoinTimeoutMs = 10L,
                )
            }
            assertFalse(released, "AudioRecord must not be released while reader is still alive")
        } finally {
            releaseTest.set(true)
            releaseLatch.countDown()
            wedged.join(5_000L)
        }
    }

    @Test
    fun closeWithoutRecordStillFencesAndRemovesTickWithoutStopOrRelease() {
        val events = mutableListOf<String>()
        closeGlowMicrophone(
            fence = { events += "fence" },
            removePendingTick = { events += "removeTick" },
            takeRecord = { false },
            stopRecord = { events += "stop" },
            releaseRecord = { events += "release" },
            reader = { null },
            clearReader = {},
            saveFailed = { false },
        )
        assertEquals(listOf("fence", "removeTick"), events)
    }
}
