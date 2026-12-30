// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.wear

import android.content.ContextWrapper
import app.solstone.core.watch.courier.DiscoveredCourierPeer
import app.solstone.core.watch.courier.StagedWatchBundle
import app.solstone.core.watch.courier.TransferPlanReason
import app.solstone.core.watch.courier.WatchTransferPlanner
import app.solstone.observer.wear.spool.WatchSpoolStore
import app.solstone.observer.wear.worker.ReconnectCheckInGate
import app.solstone.observer.wear.worker.TransferDisposition
import app.solstone.observer.wear.worker.WatchTransferWorker
import java.io.File
import java.nio.file.Files
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WatchTransferWorkerTest {
    @Test
    fun plannerUsesFreshUnionAndNeverCachedNodeOnly() {
        val bundle1 = StagedWatchBundle("b1", "sha1", 1L)
        val bundle2 = StagedWatchBundle("b2", "sha2", 1L)
        val bundles = listOf(bundle1, bundle2)

        val reachableCapNodes = setOf("peerA")
        val connectedNodes = setOf("peerB")

        val plan = WatchTransferPlanner.plan(
            stagedBundles = bundles,
            reachableCapabilityNodes = reachableCapNodes,
            connectedNodes = connectedNodes,
            batchCap = 1,
        )

        assertEquals(TransferPlanReason.READY, plan.reason)
        assertTrue(plan.destinationNodeId in setOf("peerA", "peerB"))
        assertEquals(1, plan.bundlesToSend.size)
        assertEquals("b1", plan.bundlesToSend.first().bundleId)
        assertTrue(plan.reschedule, "Must reschedule because 1 bundle remains")
    }

    @Test
    fun plannerReportsUnreachableWhenPeerSetEmpty() {
        val bundle1 = StagedWatchBundle("b1", "sha1", 1L)
        val plan = WatchTransferPlanner.plan(
            stagedBundles = listOf(bundle1),
            reachableCapabilityNodes = emptySet(),
            connectedNodes = emptySet(),
        )

        assertEquals(TransferPlanReason.UNREACHABLE, plan.reason)
        assertEquals(null, plan.destinationNodeId)
        assertFalse(plan.reschedule)
    }

    @Test
    fun heldItemCountCountsCorruptBundleAndGlowWithoutHashing() {
        val dir = java.nio.file.Files.createTempDirectory("watch-held-count-test").toFile()
        try {
            val spoolDir = java.io.File(dir, "wear_spool")
            val glowRoot = java.io.File(dir, "glow")
            val store = app.solstone.observer.wear.spool.WatchSpoolStore(spoolDir)
            store.storeBundle("bad", byteArrayOf(0x01, 0x02, 0x03, 0x04))
            val glowWindow = java.io.File(glowRoot, "sealed/window-1")
            assertTrue(glowWindow.mkdirs())

            var listThrew = false
            try {
                store.listStagedBundles()
            } catch (_: java.io.IOException) {
                listThrew = true
            }
            assertTrue(listThrew, "Negative twin: listStagedBundles() must throw on corrupt bundle")
            assertEquals(
                2,
                app.solstone.observer.wear.worker.WatchTransferWorker.heldItemCount(store, glowRoot),
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun aPhoneThatSaysItTakesRecordingsLateIsStillFound() = kotlinx.coroutines.runBlocking {
        val connected = listOf(DiscoveredCourierPeer("phone"))
        var reads = 0
        var pauses = 0
        val late = WatchTransferPlanner.capableNodes(connected, pause = { pauses++ }) {
            if (++reads == 1) emptySet() else setOf("phone")
        }
        assertEquals("phone", WatchTransferPlanner.peer(connected, late))
        assertEquals(2, reads)
        assertEquals(1, pauses)

        reads = 0
        assertEquals(emptySet(), WatchTransferPlanner.capableNodes(connected, pause = {}) { reads++; emptySet() })
        assertEquals(1 + WatchTransferPlanner.CAPABILITY_REREADS, reads, "A phone without the app must not hold the run up for long")
    }

    @Test
    fun onlySomethingThatCouldStillBeSentAsksForAnotherRun() {
        val file = java.io.File("bundle_a.bin")
        val nothing = WatchSpoolStore.Outgoing(emptyList(), retry = false)
        assertFalse(WatchTransferWorker.needsAnotherRun(pendingGlow = false, nothing))
        assertTrue(WatchTransferWorker.needsAnotherRun(pendingGlow = true, nothing))
        assertTrue(WatchTransferWorker.needsAnotherRun(pendingGlow = false, nothing.copy(retry = true)))
        assertTrue(
            WatchTransferWorker.needsAnotherRun(pendingGlow = false, nothing.copy(ready = listOf(file to StagedWatchBundle("a", "sha", 1L)))),
        )
    }

    @Test
    fun shouldSkipIdleTransferRequiresEveryConditionToBeIdle() {
        val file = File("bundle_a.bin")
        val empty = WatchSpoolStore.Outgoing(emptyList(), retry = false)
        val staged = WatchSpoolStore.Outgoing(listOf(file to StagedWatchBundle("a", "sha", 1L)), retry = false)

        assertTrue(
            WatchTransferWorker.shouldSkipIdleTransfer(
                outgoing = empty,
                pendingGlow = false,
                hasPeerContact = true,
                checkInOwed = false,
            ),
        )
        assertFalse(WatchTransferWorker.shouldSkipIdleTransfer(staged, pendingGlow = false, hasPeerContact = true, checkInOwed = false))
        assertFalse(WatchTransferWorker.shouldSkipIdleTransfer(empty.copy(retry = true), pendingGlow = false, hasPeerContact = true, checkInOwed = false))
        assertFalse(WatchTransferWorker.shouldSkipIdleTransfer(empty, pendingGlow = true, hasPeerContact = true, checkInOwed = false))
        assertFalse(WatchTransferWorker.shouldSkipIdleTransfer(empty, pendingGlow = false, hasPeerContact = false, checkInOwed = false))
        assertFalse(WatchTransferWorker.shouldSkipIdleTransfer(empty, pendingGlow = false, hasPeerContact = true, checkInOwed = true))
    }

    @Test
    fun hasActionableWorkFiresOnEveryWorkSignalAndStaysFalseForOtherVersionOnly() {
        val file = File("bundle_a.bin")
        val empty = WatchSpoolStore.Outgoing(emptyList(), retry = false)
        val staged = WatchSpoolStore.Outgoing(listOf(file to StagedWatchBundle("a", "sha", 1L)), retry = false)

        assertFalse(WatchTransferWorker.hasActionableWork(false, false, false, empty, checkInOwed = false))
        assertTrue(WatchTransferWorker.hasActionableWork(true, false, false, empty, checkInOwed = false))
        assertTrue(WatchTransferWorker.hasActionableWork(false, true, false, empty, checkInOwed = false))
        assertTrue(WatchTransferWorker.hasActionableWork(false, false, true, empty, checkInOwed = false))
        assertTrue(WatchTransferWorker.hasActionableWork(false, false, false, staged, checkInOwed = false))
        assertTrue(WatchTransferWorker.hasActionableWork(false, false, false, empty.copy(retry = true), checkInOwed = false))
        assertTrue(WatchTransferWorker.hasActionableWork(false, false, false, empty, checkInOwed = true))
    }

    @Test
    fun finishTransferDispositionRetriesOnRemainingWorkOrFailedCheckInAndSucceedsWhenClear() {
        val file = File("bundle_a.bin")
        val empty = WatchSpoolStore.Outgoing(emptyList(), retry = false)
        val staged = WatchSpoolStore.Outgoing(listOf(file to StagedWatchBundle("a", "sha", 1L)), retry = false)

        // Glow-only drained (0 audio bundles) or OtherVersion-only spool (outgoing empty, retry=false) -> SUCCESS.
        assertEquals(
            TransferDisposition.SUCCESS,
            WatchTransferWorker.finishTransferDisposition(
                pendingGlow = false,
                outgoing = empty,
                postDrainCheckInFailed = false,
                checkInOwed = false,
            ),
        )
        assertEquals(
            TransferDisposition.RETRY,
            WatchTransferWorker.finishTransferDisposition(pendingGlow = true, outgoing = empty, postDrainCheckInFailed = false, checkInOwed = false),
        )
        assertEquals(
            TransferDisposition.RETRY,
            WatchTransferWorker.finishTransferDisposition(pendingGlow = false, outgoing = staged, postDrainCheckInFailed = false, checkInOwed = false),
        )
        assertEquals(
            TransferDisposition.RETRY,
            WatchTransferWorker.finishTransferDisposition(pendingGlow = false, outgoing = empty.copy(retry = true), postDrainCheckInFailed = false, checkInOwed = false),
        )
        assertEquals(
            TransferDisposition.RETRY,
            WatchTransferWorker.finishTransferDisposition(pendingGlow = false, outgoing = empty, postDrainCheckInFailed = true, checkInOwed = false),
        )
        assertEquals(
            TransferDisposition.RETRY,
            WatchTransferWorker.finishTransferDisposition(pendingGlow = false, outgoing = empty, postDrainCheckInFailed = false, checkInOwed = true),
        )
    }

    @Test
    fun updateCheckInOwedStateRequiresVerifiedPeerAndFailsClosedEvenWhenMarkerIsUnwritable() {
        val dir = Files.createTempDirectory("watch-checkin-owed").toFile()
        try {
            val marker = File(dir, "courier-checkin-owed")
            assertFalse(WatchTransferWorker.isCheckInOwed(marker))

            // Failed post-drain check-in writes owed marker and signals failure.
            val failed = WatchTransferWorker.updateCheckInOwedState(
                marker = marker,
                peerReached = false,
                postDrainAttempted = true,
                postDrainSucceeded = false,
            )
            assertTrue(failed)
            assertTrue(WatchTransferWorker.isCheckInOwed(marker))

            // Non-courier node check-in (peerReached = false) must NOT clear checkInOwed.
            val unverified = WatchTransferWorker.updateCheckInOwedState(
                marker = marker,
                peerReached = false,
                postDrainAttempted = false,
                postDrainSucceeded = false,
            )
            assertFalse(unverified)
            assertTrue(WatchTransferWorker.isCheckInOwed(marker), "Unverified check-in must not clear checkInOwed")

            // Verified courier peer check-in clears checkInOwed even with no bundles sent (e.g. OtherVersion held > 0).
            val verified = WatchTransferWorker.updateCheckInOwedState(
                marker = marker,
                peerReached = true,
                postDrainAttempted = false,
                postDrainSucceeded = false,
            )
            assertFalse(verified)
            assertFalse(WatchTransferWorker.isCheckInOwed(marker), "Verified courier peer check-in must clear checkInOwed")

            // Post-drain failure on an unwritable marker path (directory blocking marker file) still returns true (fail-closed).
            val blockedMarker = File(dir, "blocked-marker").apply { mkdirs() }
            File(blockedMarker, "child").writeText("block")
            assertFalse(WatchTransferWorker.markCheckInOwed(blockedMarker))
            val failClosed = WatchTransferWorker.updateCheckInOwedState(
                marker = blockedMarker,
                peerReached = false,
                postDrainAttempted = true,
                postDrainSucceeded = false,
            )
            assertTrue(failClosed, "Post-drain failure must stay fail-closed even when marker persistence fails")
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun reconnectCheckInGateThrottlesSameNodesOnSuccessAndBypassesOnFailureChangeOrNoContact() {
        var now = 1_000L
        val gate = ReconnectCheckInGate(cooldownMs = 60_000L, clockMs = { now })

        // Empty node set never attempts.
        assertFalse(gate.shouldAttempt(emptySet(), hasPeerContact = true))

        // First attempt allowed; if it fails (no recordSuccess), immediate retry is still allowed.
        assertTrue(gate.shouldAttempt(setOf("phone-1"), hasPeerContact = true))
        now += 5_000L
        assertTrue(gate.shouldAttempt(setOf("phone-1"), hasPeerContact = true), "Failed attempt must not stamp cooldown")

        // After success, same node set is suppressed within 60_000 ms when contact exists.
        gate.recordSuccess(setOf("phone-1"))
        now += 59_999L
        assertFalse(gate.shouldAttempt(setOf("phone-1"), hasPeerContact = true), "Duplicate same-node reconnect within 60 s must skip")

        // Missing peer contact bypasses cooldown immediately.
        assertTrue(gate.shouldAttempt(setOf("phone-1"), hasPeerContact = false), "Missing contact must bypass cooldown")

        // Node-set change bypasses cooldown immediately.
        assertTrue(gate.shouldAttempt(setOf("phone-2"), hasPeerContact = true), "Changed peer set must bypass cooldown")
        assertTrue(gate.shouldAttempt(setOf("phone-1", "phone-2"), hasPeerContact = true), "Expanded peer set must bypass cooldown")

        // At exactly 60_000 ms, cooldown expires for unchanged peer set.
        now += 1L
        assertTrue(gate.shouldAttempt(setOf("phone-1"), hasPeerContact = true), "Cooldown must expire at 60,000 ms")
    }

    @Test
    fun hasDeliverableWorkSkipsLiveOnlySessionsAndTriggersOnAbandonedOrStagedWork() {
        val dir = Files.createTempDirectory("watch-deliverable-work").toFile()
        val spoolDir = File(dir, "spool").apply { mkdirs() }
        val glowRoot = File(dir, "glow").apply { mkdirs() }
        val ctx = object : ContextWrapper(null) {
            override fun getApplicationContext() = this
            override fun getFilesDir(): File = File(dir, "files").apply { mkdirs() }
            override fun getNoBackupFilesDir(): File = File(dir, "nobackup").apply { mkdirs() }
        }
        val store = WatchSpoolStore(spoolDir, processGeneration = "proc-live")
        val liveGlow = WatchSessions.open(glowRoot)
        try {
            val liveSession = store.startOpenSession(ZoneId.of("UTC"))
            val empty = WatchSpoolStore.Outgoing(emptyList(), retry = false)
            val staged = WatchSpoolStore.Outgoing(listOf(File("bundle_a.bin") to StagedWatchBundle("a", "sha", 1L)), retry = false)

            // Live same-process audio + live Glow only: recovery must stay armed (hasPendingWork=true),
            // but reconnect/activity routing must NOT classify it as immediately deliverable.
            assertTrue(
                WatchTransferWorker.hasPendingWork(
                    context = ctx,
                    spoolStore = store,
                    glowRoot = glowRoot,
                    isCaptureRunning = { true },
                    readOutgoing = { empty },
                    readCheckInOwed = { false },
                ),
            )
            assertFalse(
                WatchTransferWorker.hasDeliverableWork(
                    context = ctx,
                    spoolStore = store,
                    glowRoot = glowRoot,
                    readOutgoing = { empty },
                    readCheckInOwed = { false },
                ),
            )

            // Staged bundle, retryable outgoing, owed check-in, abandoned audio, or recoverable/sealed Glow -> deliverable.
            assertTrue(
                WatchTransferWorker.hasDeliverableWork(
                    context = ctx,
                    spoolStore = store,
                    glowRoot = glowRoot,
                    readOutgoing = { staged },
                    readCheckInOwed = { false },
                ),
            )
            assertTrue(
                WatchTransferWorker.hasDeliverableWork(
                    context = ctx,
                    spoolStore = store,
                    glowRoot = glowRoot,
                    readOutgoing = { empty.copy(retry = true) },
                    readCheckInOwed = { false },
                ),
            )
            assertTrue(
                WatchTransferWorker.hasDeliverableWork(
                    context = ctx,
                    spoolStore = store,
                    glowRoot = glowRoot,
                    readOutgoing = { empty },
                    readCheckInOwed = { true },
                ),
            )

            val otherProcStore = WatchSpoolStore(spoolDir, processGeneration = "proc-after-crash")
            assertTrue(
                WatchTransferWorker.hasDeliverableWork(
                    context = ctx,
                    spoolStore = otherProcStore,
                    glowRoot = glowRoot,
                    readOutgoing = { empty },
                    readCheckInOwed = { false },
                ),
            )

            val abandonedGlow = File(glowRoot, "active/abandoned-glow").apply { mkdirs() }
            abandonedGlow.resolve("opened").writeText("2026-12-29T12:00:00Z")
            assertTrue(
                WatchTransferWorker.hasDeliverableWork(
                    context = ctx,
                    spoolStore = store,
                    glowRoot = glowRoot,
                    readOutgoing = { empty },
                    readCheckInOwed = { false },
                ),
            )
            assertTrue(abandonedGlow.deleteRecursively())

            store.closeLiveSession()
            store.retireSession(liveSession)
        } finally {
            WatchSessions.release(liveGlow)
            dir.deleteRecursively()
        }
    }
}
