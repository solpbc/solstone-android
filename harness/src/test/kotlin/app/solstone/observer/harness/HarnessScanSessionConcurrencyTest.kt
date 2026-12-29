// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.harness

import app.solstone.platform.work.SyncDrainGate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HarnessScanSessionConcurrencyTest {
    @Test
    fun staleEndScanSessionAfterReattachHandoffDoesNotReleaseCameraLock() {
        val f = fixture()
        val token1 = assertNotNull(f.controller.beginScanSessionToken())
        val token2 = assertNotNull(f.controller.beginScanSessionToken(replacingToken = token1))
        assertNotEquals(token1, token2)
        assertEquals(listOf("acquire"), f.cameraLock.events)
        assertTrue(f.cameraLock.held)

        // Stale close from the detached preview must not release token2's camera lock.
        f.controller.endScanSession(token1)
        f.controller.endScanSession(token1)
        assertEquals(listOf("acquire"), f.cameraLock.events)
        assertTrue(f.cameraLock.held)

        // Ending token2 releases once; duplicate release is an idempotent no-op.
        f.controller.endScanSession(token2)
        f.controller.endScanSession(token2)
        assertEquals(listOf("acquire", "release"), f.cameraLock.events)
        assertFalse(f.cameraLock.held)
    }

    @Test
    fun concurrentLiveScannerWithoutMatchingReplacingTokenReturnsNull() {
        val f = fixture()
        val token1 = assertNotNull(f.controller.beginScanSessionToken())

        assertNull(f.controller.beginScanSessionToken())
        assertNull(f.controller.beginScanSessionToken(replacingToken = token1 + 1L))
        assertEquals(listOf("acquire"), f.cameraLock.events)

        f.controller.endScanSession(token1)
        assertEquals(listOf("acquire", "release"), f.cameraLock.events)

        val token2 = assertNotNull(f.controller.beginScanSessionToken())
        f.controller.endScanSession(token2)
        assertEquals(listOf("acquire", "release", "acquire", "release"), f.cameraLock.events)
    }

    @Test
    fun endScanSessionDuringContendedWithPairLockDoesNotBlockAndReleasesAfterPairExits() {
        val probeEntered = CountDownLatch(1)
        val allowProbeExit = CountDownLatch(1)
        val probeDone = CountDownLatch(1)
        val pairResult = AtomicReference<HarnessPairProbeResult?>()
        val pairError = AtomicReference<Throwable?>()
        val f = fixture(
            pairProbe = PairProbe { _, _ ->
                probeEntered.countDown()
                assertTrue(allowProbeExit.await(5, TimeUnit.SECONDS))
                HarnessPairProbeResult(true, 200, 200, "ok", "home", "10.0.0.2", 7657)
            },
        )
        val token1 = assertNotNull(f.controller.beginScanSessionToken())

        val pairThread = Thread {
            try {
                pairResult.set(f.controller.onScannedPairLink(validPairLink()))
            } catch (t: Throwable) {
                pairError.set(t)
            } finally {
                probeDone.countDown()
            }
        }
        pairThread.start()
        assertTrue(probeEntered.await(5, TimeUnit.SECONDS))

        val startedNs = System.nanoTime()
        f.controller.endScanSession(token1)
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs)

        assertTrue(elapsedMs < 1_000L, "endScanSession must not block on in-flight pair probe (took ${elapsedMs}ms)")
        assertTrue(f.cameraLock.held, "cameraLock must stay held while pairProbe is running")
        assertEquals(listOf("acquire"), f.cameraLock.events)
        assertNull(f.controller.beginScanSessionToken(), "new scan session must not start while pairLock is held")

        allowProbeExit.countDown()
        assertTrue(probeDone.await(5, TimeUnit.SECONDS))
        pairThread.join(5_000L)
        assertNull(pairError.get())
        assertNotNull(pairResult.get())
        assertFalse(f.cameraLock.held)
        assertEquals(listOf("acquire", "release"), f.cameraLock.events)
    }

    @Test
    fun beginScanSessionTokenReturnsNullWhenExternalHolderOrPairLockOwnsCameraLock() {
        val externalLock = RecordingCameraLock().also { it.held = true }
        val externalFixture = fixture(cameraLock = externalLock)
        assertNull(externalFixture.controller.beginScanSessionToken())
        assertFalse(externalFixture.controller.beginScanSession())

        val probeEntered = CountDownLatch(1)
        val allowProbeExit = CountDownLatch(1)
        val probeDone = CountDownLatch(1)
        val pairFixture = fixture(
            pairProbe = PairProbe { _, _ ->
                probeEntered.countDown()
                assertTrue(allowProbeExit.await(5, TimeUnit.SECONDS))
                HarnessPairProbeResult(true, 200, 200, "ok", "home", "10.0.0.2", 7657)
            },
        )
        val worker = Thread {
            try {
                pairFixture.controller.onScannedPairLink(validPairLink())
            } finally {
                probeDone.countDown()
            }
        }
        worker.start()
        assertTrue(probeEntered.await(5, TimeUnit.SECONDS))

        assertNull(pairFixture.controller.beginScanSessionToken())
        assertFalse(pairFixture.controller.beginScanSession())

        allowProbeExit.countDown()
        assertTrue(probeDone.await(5, TimeUnit.SECONDS))
        worker.join(5_000L)
        assertEquals(listOf("acquire", "release"), pairFixture.cameraLock.events)
        assertFalse(pairFixture.cameraLock.held)
    }

    @Test
    fun legacyScanSessionIsIdempotentAndIsolatedFromTokenSessions() {
        val f = fixture()
        assertTrue(f.controller.beginScanSession())
        assertTrue(f.controller.beginScanSession())
        assertEquals(listOf("acquire"), f.cameraLock.events)

        f.controller.endScanSession()
        f.controller.endScanSession()
        assertEquals(listOf("acquire", "release"), f.cameraLock.events)
        assertFalse(f.cameraLock.held)

        val token = assertNotNull(f.controller.beginScanSessionToken())
        assertFalse(f.controller.beginScanSession())
        // Parameterless endScanSession must never clobber a token-owned scan session.
        f.controller.endScanSession()
        assertTrue(f.cameraLock.held)
        assertEquals(listOf("acquire", "release", "acquire"), f.cameraLock.events)

        f.controller.endScanSession(token)
        assertFalse(f.cameraLock.held)
        assertEquals(listOf("acquire", "release", "acquire", "release"), f.cameraLock.events)

        assertFailsWith<IllegalStateException> {
            f.controller.withScanSession { error("boom") }
        }
        assertFalse(f.cameraLock.held)
        assertEquals(
            listOf("acquire", "release", "acquire", "release", "acquire", "release"),
            f.cameraLock.events,
        )
    }

    @Test
    fun syncDrainGateRefusalPreservesCameraLockOwnershipOutsideAndInsideScanSession() {
        val outside = fixture()
        assertTrue(SyncDrainGate.tryAcquire())
        try {
            assertNull(outside.controller.onScannedPairLink(validPairLink()))
            assertEquals(listOf("acquire", "release"), outside.cameraLock.events)
            assertFalse(outside.cameraLock.held)
        } finally {
            SyncDrainGate.release()
        }

        val inside = fixture()
        val token = assertNotNull(inside.controller.beginScanSessionToken())
        assertTrue(SyncDrainGate.tryAcquire())
        try {
            assertNull(inside.controller.onScannedPairLink(validPairLink()))
            assertEquals(listOf("acquire"), inside.cameraLock.events)
            assertTrue(inside.cameraLock.held)
        } finally {
            SyncDrainGate.release()
        }
        inside.controller.endScanSession(token)
        assertEquals(listOf("acquire", "release"), inside.cameraLock.events)
        assertFalse(inside.cameraLock.held)
    }

    @Test
    fun malformedRelayOriginThrowsOnUnclassifiedAndReturnsOtherFailureOnClassified() {
        val malformed = malformedRelayPairLink("not a URL")
        val f = fixture()

        assertFailsWith<IllegalArgumentException> {
            f.controller.onScannedPairLink(malformed)
        }
        assertEquals(
            PairAttemptOutcome.OtherFailure("PairLinkRefusedException", null),
            f.controller.onScannedPairLinkClassified(malformed),
        )
        assertTrue(f.cameraLock.events.isEmpty())
    }

    private fun malformedRelayPairLink(origin: String): String {
        val originBytes = origin.toByteArray(Charsets.UTF_8)
        val bytes = ByteArray(27 + originBytes.size)
        bytes[0] = 0x06
        for (i in 1..8) bytes[i] = i.toByte()
        bytes[9] = 0x01
        for (i in 10..25) bytes[i] = i.toByte()
        bytes[26] = originBytes.size.toByte()
        originBytes.copyInto(bytes, 27)
        val alphabet = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
        val out = StringBuilder()
        var buffer = 0
        var bits = 0
        bytes.forEach { raw ->
            buffer = (buffer shl 8) or (raw.toInt() and 0xff)
            bits += 8
            while (bits >= 5) {
                bits -= 5
                out.append(alphabet[(buffer shr bits) and 31])
                buffer = buffer and ((1 shl bits) - 1)
            }
        }
        if (bits > 0) {
            out.append(alphabet[(buffer shl (5 - bits)) and 31])
        }
        return "https://go.solstone.app/p#$out"
    }
}
