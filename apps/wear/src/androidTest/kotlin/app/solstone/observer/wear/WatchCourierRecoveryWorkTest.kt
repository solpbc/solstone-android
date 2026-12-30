// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.wear

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkInfo
import androidx.work.WorkManager
import app.solstone.core.observer.WatchGlow
import app.solstone.core.observer.WatchNote
import app.solstone.core.watch.courier.CourierBundleHeader
import app.solstone.core.watch.courier.CourierFilePayload
import app.solstone.core.watch.courier.WatchCourierCodec
import app.solstone.observer.wear.spool.WatchSpoolStore
import app.solstone.observer.wear.worker.WatchTransferWorker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Instant
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(AndroidJUnit4::class)
class WatchCourierRecoveryWorkTest {
    @Test
    fun armRecoverySchedulesDelayedPeriodicWorkAndCancelRecoveryFailsClosedOnEveryGuard() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val wm = WorkManager.getInstance(target)
        val root = File(target.cacheDir, "courier-recovery-test-${System.nanoTime()}").apply { mkdirs() }
        val spoolDir = File(root, "spool").apply { mkdirs() }
        val glowRoot = File(root, "glow").apply { mkdirs() }
        val openedGlows = mutableListOf<app.solstone.core.observer.GlowCapture>()

        fun activeRecoveryInfos(): List<WorkInfo> = wm
            .getWorkInfosForUniqueWork(WatchTransferWorker.RECOVERY_WORK_NAME)
            .get(10, TimeUnit.SECONDS)
            .filter { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.RUNNING }

        fun awaitRecoveryEmpty() {
            val deadline = System.currentTimeMillis() + 10_000L
            while (System.currentTimeMillis() < deadline) {
                if (activeRecoveryInfos().isEmpty()) return
                Thread.sleep(50)
            }
        }

        fun encodedBundle(id: String, version: Int = 1): ByteArray {
            val audio = byteArrayOf(1, 2, 3, 4)
            val start = Instant.parse("2026-11-09T10:00:00Z").toEpochMilli()
            val raw = ByteArrayOutputStream().also {
                WatchCourierCodec.encodeBundle(
                    CourierBundleHeader(1, id, "20261109", "100000_300", start, start + 300_000L, "UTC", 0, 1L),
                    listOf(CourierFilePayload("audio.m4a", "audio/mp4", WatchCourierCodec.sha256Hex(audio), audio.size.toLong(), audio)),
                    it,
                )
            }.toByteArray()
            if (version != 1) raw[7] = version.toByte()
            return raw
        }

        try {
            // Drain WearApp.onCreate() startup task before touching WorkManager state.
            WatchSessions.seal.submit {}.get(10, TimeUnit.SECONDS)
            wm.cancelUniqueWork(WatchTransferWorker.RECOVERY_WORK_NAME).result.get(10, TimeUnit.SECONDS)
            awaitRecoveryEmpty()

            // Arming schedules 1 periodic ENQUEUED job with a 15-minute initial delay (stays ENQUEUED, not immediately run).
            WatchTransferWorker.armRecovery(target)
            val armed = activeRecoveryInfos()
            assertEquals(1, armed.size)
            assertEquals(WorkInfo.State.ENQUEUED, armed.single().state)
            assertTrue(
                "Expected 15-minute initial delay on WatchCourierRecovery",
                armed.single().nextScheduleTimeMillis >= System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(10),
            )

            val store = WatchSpoolStore(spoolDir, processGeneration = "test-recovery")

            // Guard 1a (isolated): live_session present -> hasOpenOrUnrecoveredSessions() short-circuits BEFORE readOutgoing().
            val liveFile = File(spoolDir, "live_session").apply { writeText("session-live") }
            val outgoingCalled = AtomicBoolean(false)
            assertFalse(
                WatchTransferWorker.cancelRecoveryIfIdle(
                    context = target,
                    spoolStore = store,
                    glowRoot = glowRoot,
                    isCaptureRunning = { false },
                    readOutgoing = {
                        outgoingCalled.set(true)
                        it.outgoing()
                    },
                    readCheckInOwed = { false },
                    isTransferInFlight = { false },
                ),
            )
            assertFalse("hasOpenOrUnrecoveredSessions() must short-circuit before readOutgoing()", outgoingCalled.get())
            assertEquals(1, activeRecoveryInfos().size)
            assertTrue(liveFile.delete())

            // Guard 1b (isolated): non-dot sessions/<id> directory present -> stays ENQUEUED, skips readOutgoing().
            val unrecoveredSession = File(spoolDir, "sessions/abandoned-1").apply { mkdirs() }
            assertFalse(
                WatchTransferWorker.cancelRecoveryIfIdle(
                    context = target,
                    spoolStore = store,
                    glowRoot = glowRoot,
                    isCaptureRunning = { false },
                    readOutgoing = {
                        outgoingCalled.set(true)
                        it.outgoing()
                    },
                    readCheckInOwed = { false },
                    isTransferInFlight = { false },
                ),
            )
            assertFalse(outgoingCalled.get())
            assertEquals(1, activeRecoveryInfos().size)
            assertTrue(unrecoveredSession.deleteRecursively())

            // Guard 2 (isolated): staged ready bundle -> stays ENQUEUED.
            val stagedFile = store.storeBundle("ready-1", encodedBundle("ready-1"))
            assertFalse(
                WatchTransferWorker.cancelRecoveryIfIdle(
                    context = target,
                    spoolStore = store,
                    glowRoot = glowRoot,
                    isCaptureRunning = { false },
                    readCheckInOwed = { false },
                    isTransferInFlight = { false },
                ),
            )
            assertEquals(1, activeRecoveryInfos().size)
            assertTrue(stagedFile.delete())

            // Guard 3 (isolated): unreadable bundle (outgoing.retry == true, ready empty) -> stays ENQUEUED.
            assertFalse(
                WatchTransferWorker.cancelRecoveryIfIdle(
                    context = target,
                    spoolStore = store,
                    glowRoot = glowRoot,
                    isCaptureRunning = { false },
                    readOutgoing = { WatchSpoolStore.Outgoing(emptyList(), retry = true) },
                    readCheckInOwed = { false },
                    isTransferInFlight = { false },
                ),
            )
            assertEquals(1, activeRecoveryInfos().size)

            // Guard 4a (isolated): live Glow session -> stays ENQUEUED.
            val liveGlow = WatchSessions.open(glowRoot).also { openedGlows += it }
            assertFalse(
                WatchTransferWorker.cancelRecoveryIfIdle(
                    context = target,
                    spoolStore = store,
                    glowRoot = glowRoot,
                    isCaptureRunning = { false },
                    readCheckInOwed = { false },
                    isTransferInFlight = { false },
                ),
            )
            assertEquals(1, activeRecoveryInfos().size)
            liveGlow.typing(20)
            liveGlow.tap(WatchNote("good walk", listOf("body", "moving"), "place", "park"), 50)
            liveGlow.finish(100)
            liveGlow.seal()
            WatchSessions.release(liveGlow)
            openedGlows.remove(liveGlow)
            assertTrue("Expected sealed Glow window after non-empty seal()", WatchGlow.windows(glowRoot).isNotEmpty())

            // Guard 4b (isolated): sealed Glow window -> stays ENQUEUED.
            assertFalse(
                WatchTransferWorker.cancelRecoveryIfIdle(
                    context = target,
                    spoolStore = store,
                    glowRoot = glowRoot,
                    isCaptureRunning = { false },
                    readCheckInOwed = { false },
                    isTransferInFlight = { false },
                ),
            )
            assertEquals(1, activeRecoveryInfos().size)
            assertTrue(glowRoot.resolve("sealed").deleteRecursively())

            // Guard 4c (isolated): unsealed glow/active/<id> containing an opened file -> stays ENQUEUED.
            val activeGlow = glowRoot.resolve("active/unsealed-1").apply { mkdirs() }
            activeGlow.resolve("opened").writeText("1\n")
            assertFalse(
                WatchTransferWorker.cancelRecoveryIfIdle(
                    context = target,
                    spoolStore = store,
                    glowRoot = glowRoot,
                    isCaptureRunning = { false },
                    readCheckInOwed = { false },
                    isTransferInFlight = { false },
                ),
            )
            assertEquals(1, activeRecoveryInfos().size)
            assertTrue(activeGlow.deleteRecursively())

            // Guard 5 (isolated): capture running -> stays ENQUEUED.
            assertFalse(
                WatchTransferWorker.cancelRecoveryIfIdle(
                    context = target,
                    spoolStore = store,
                    glowRoot = glowRoot,
                    isCaptureRunning = { true },
                    readCheckInOwed = { false },
                    isTransferInFlight = { false },
                ),
            )
            assertEquals(1, activeRecoveryInfos().size)

            // Guard 6 (isolated): checkInOwed == true -> stays ENQUEUED.
            assertFalse(
                WatchTransferWorker.cancelRecoveryIfIdle(
                    context = target,
                    spoolStore = store,
                    glowRoot = glowRoot,
                    isCaptureRunning = { false },
                    readCheckInOwed = { true },
                    isTransferInFlight = { false },
                ),
            )
            assertEquals(1, activeRecoveryInfos().size)

            // Guard 7 (isolated): concurrent armRecovery() during unlocked readOutgoing() must neither deadlock nor cancel.
            val guard7Ran = AtomicBoolean(false)
            assertFalse(
                WatchTransferWorker.cancelRecoveryIfIdle(
                    context = target,
                    spoolStore = store,
                    glowRoot = glowRoot,
                    isCaptureRunning = { false },
                    readOutgoing = {
                        guard7Ran.set(true)
                        WatchTransferWorker.armRecovery(target)
                        WatchSpoolStore.Outgoing(emptyList(), retry = false)
                    },
                    readCheckInOwed = { false },
                    isTransferInFlight = { false },
                ),
            )
            assertTrue("Guard 7 must execute readOutgoing() to exercise generation-counter abort", guard7Ran.get())
            assertEquals(1, activeRecoveryInfos().size)

            // Guard 8 (isolated): external cancelRecoveryIfIdle() must abort while a transfer is in flight.
            assertFalse(
                WatchTransferWorker.cancelRecoveryIfIdle(
                    context = target,
                    spoolStore = store,
                    glowRoot = glowRoot,
                    isCaptureRunning = { false },
                    readCheckInOwed = { false },
                    isTransferInFlight = { true },
                ),
            )
            assertEquals(1, activeRecoveryInfos().size)

            // Guard 9 (isolated): post-drain check-in failure recorded mid-inspection bumps recovery generation
            // and aborts cancellation even when readCheckInOwed had already sampled false.
            val owedMarker = File(root, "test-checkin-owed")
            val guard9Ran = AtomicBoolean(false)
            assertFalse(
                WatchTransferWorker.cancelRecoveryIfIdle(
                    context = target,
                    spoolStore = store,
                    glowRoot = glowRoot,
                    isCaptureRunning = { false },
                    readOutgoing = {
                        guard9Ran.set(true)
                        assertTrue(
                            WatchTransferWorker.updateCheckInOwedState(
                                marker = owedMarker,
                                peerReached = false,
                                postDrainAttempted = true,
                                postDrainSucceeded = false,
                            ),
                        )
                        WatchSpoolStore.Outgoing(emptyList(), retry = false)
                    },
                    readCheckInOwed = { false },
                    isTransferInFlight = { false },
                ),
            )
            assertTrue("Guard 9 must execute readOutgoing() to exercise post-drain generation abort", guard9Ran.get())
            assertEquals(1, activeRecoveryInfos().size)
            WatchTransferWorker.clearCheckInOwed(owedMarker)

            // Non-actionable leftovers alone (OtherVersion bundle, .creating_* orphan, active Glow dir without opened)
            // must NOT wedge idle detection: both hasPendingWork() == false and cancelRecoveryIfIdle() cancels cleanly.
            store.storeBundle("future-ver", encodedBundle("future-ver", version = 2))
            File(spoolDir, "sessions/.creating_orphan").mkdirs()
            glowRoot.resolve("active/orphan-without-opened").mkdirs()

            assertFalse(
                WatchTransferWorker.hasPendingWork(
                    context = target,
                    spoolStore = store,
                    glowRoot = glowRoot,
                    isCaptureRunning = { false },
                    readCheckInOwed = { false },
                ),
            )
            assertTrue(
                WatchTransferWorker.cancelRecoveryIfIdle(
                    context = target,
                    spoolStore = store,
                    glowRoot = glowRoot,
                    isCaptureRunning = { false },
                    readCheckInOwed = { false },
                    isTransferInFlight = { false },
                ),
            )
            awaitRecoveryEmpty()
            assertTrue("Expected WatchCourierRecovery to cancel when truly idle", activeRecoveryInfos().isEmpty())
        } finally {
            for (s in openedGlows) {
                runCatching { WatchSessions.release(s) }
            }
            runCatching {
                wm.cancelUniqueWork(WatchTransferWorker.RECOVERY_WORK_NAME).result.get(10, TimeUnit.SECONDS)
            }
            root.deleteRecursively()
        }
    }
}
