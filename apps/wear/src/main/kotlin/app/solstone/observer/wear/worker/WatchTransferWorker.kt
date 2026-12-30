// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.wear.worker

import android.content.Context
import android.os.SystemClock
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.solstone.core.observer.WatchGlow
import app.solstone.core.watch.courier.CodecResult
import app.solstone.core.watch.courier.DiscoveredCourierPeer
import app.solstone.core.watch.courier.WatchBundleReceipt
import app.solstone.core.watch.courier.WatchBundleReceiptRule
import app.solstone.core.watch.courier.WatchCourierCodec
import app.solstone.core.watch.courier.WatchCourierHello
import app.solstone.core.watch.courier.WatchCourierProtocol
import app.solstone.core.watch.courier.WatchTransferPlanner
import app.solstone.observer.wear.WatchSessions
import app.solstone.observer.wear.service.WearCaptureForegroundService
import app.solstone.observer.wear.spool.WatchSpoolStore
import app.solstone.platform.wearable.WearChannelDeadline
import app.solstone.platform.wearable.WearTaskPolicy
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Node
import com.google.android.gms.wearable.Wearable
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal enum class TransferDisposition {
    SUCCESS,
    RETRY,
}

/**
 * Throttles repeated reconnect check-ins for an unchanged peer set while allowing immediate
 * refresh when the peer set changes, no phone contact exists yet, or a prior attempt failed.
 */
internal class ReconnectCheckInGate(
    private val cooldownMs: Long,
    private val clockMs: () -> Long,
) {
    private val lock = Any()
    private var lastNodeIds: Set<String>? = null
    private var lastSuccessMs: Long? = null

    fun shouldAttempt(nodeIds: Set<String>, hasPeerContact: Boolean): Boolean {
        if (nodeIds.isEmpty()) return false
        synchronized(lock) {
            if (!hasPeerContact) return true
            val priorNodes = lastNodeIds
            val lastAt = lastSuccessMs
            if (priorNodes == null || lastAt == null || priorNodes != nodeIds) return true
            val elapsed = clockMs() - lastAt
            return elapsed !in 0L until cooldownMs
        }
    }

    fun recordSuccess(nodeIds: Set<String>) {
        synchronized(lock) {
            lastNodeIds = nodeIds.toSet()
            lastSuccessMs = clockMs()
        }
    }
}

class WatchTransferWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    companion object {
        private const val WORK_NAME = "WatchTransferWorker"
        internal const val RECOVERY_WORK_NAME = "WatchCourierRecovery"
        internal const val GLOW_RECOVERY_WORK_NAME = "WatchGlowRecovery"
        private const val CAPABILITY_REREAD_MS = 1_000L
        internal const val RECONNECT_CHECKIN_COOLDOWN_MS = 60_000L
        private const val CHECKIN_OWED_MARKER = "courier-checkin-owed"

        private val transferMutex = Mutex()
        private val activeTransfers = AtomicInteger(0)
        private val checkInOwedInMemory = AtomicBoolean(false)
        private val recoveryLock = Any()
        private val recoveryArmGeneration = AtomicLong(0L)
        private val reconnectCheckInGate = ReconnectCheckInGate(
            cooldownMs = RECONNECT_CHECKIN_COOLDOWN_MS,
            clockMs = { SystemClock.elapsedRealtime() },
        )

        /** The phone shows one number for everything the watch still holds, glows included. */
        private fun heldGlows(context: Context) = WatchGlow.windows(WatchGlow.root(context.noBackupFilesDir)).size

        internal fun heldItemCount(spoolStore: WatchSpoolStore, glowRoot: File): Int =
            spoolStore.heldSummary().bundles + WatchGlow.windows(glowRoot).size

        /** A bundle kept for another version of the app stays on the watch without asking for another run. */
        internal fun needsAnotherRun(pendingGlow: Boolean, held: WatchSpoolStore.Outgoing): Boolean =
            pendingGlow || held.retry || held.ready.isNotEmpty()

        internal fun hasActionableWork(
            captureRunning: Boolean,
            hasOpenOrUnrecoveredSessions: Boolean,
            hasActiveOrPendingGlow: Boolean,
            outgoing: WatchSpoolStore.Outgoing,
            checkInOwed: Boolean = false,
        ): Boolean =
            captureRunning ||
                hasOpenOrUnrecoveredSessions ||
                hasActiveOrPendingGlow ||
                outgoing.ready.isNotEmpty() ||
                outgoing.retry ||
                checkInOwed

        internal fun shouldSkipIdleTransfer(
            outgoing: WatchSpoolStore.Outgoing,
            pendingGlow: Boolean,
            hasPeerContact: Boolean,
            checkInOwed: Boolean,
        ): Boolean =
            outgoing.ready.isEmpty() && !outgoing.retry && !pendingGlow && hasPeerContact && !checkInOwed

        internal fun finishTransferDisposition(
            pendingGlow: Boolean,
            outgoing: WatchSpoolStore.Outgoing,
            postDrainCheckInFailed: Boolean,
            checkInOwed: Boolean,
        ): TransferDisposition =
            if (needsAnotherRun(pendingGlow, outgoing) || postDrainCheckInFailed || checkInOwed) {
                TransferDisposition.RETRY
            } else {
                TransferDisposition.SUCCESS
            }

        internal fun bumpRecoveryGeneration() {
            synchronized(recoveryLock) {
                recoveryArmGeneration.incrementAndGet()
            }
        }

        internal fun checkInOwedFile(context: Context): File =
            File(context.noBackupFilesDir, CHECKIN_OWED_MARKER)

        internal fun isCheckInOwed(marker: File): Boolean = marker.isFile

        private fun isCheckInOwedForContext(context: Context): Boolean =
            checkInOwedInMemory.get() || isCheckInOwed(checkInOwedFile(context.applicationContext))

        internal fun markCheckInOwed(marker: File): Boolean = runCatching {
            marker.parentFile?.mkdirs()
            marker.writeText("1\n")
            true
        }.getOrDefault(false)

        internal fun clearCheckInOwed(marker: File) {
            if (marker.exists()) runCatching { marker.delete() }
        }

        /**
         * Updates the persisted owed-check-in marker strictly from verified courier check-in results.
         * Returns true when a post-drain check-in failed so callers fail closed even if disk marker
         * persistence also fails (e.g. ENOSPC), and bumps the recovery generation so any racing
         * idle-cancellation inspection aborts.
         */
        internal fun updateCheckInOwedState(
            marker: File,
            peerReached: Boolean,
            postDrainAttempted: Boolean,
            postDrainSucceeded: Boolean,
            onOwedRecorded: () -> Unit = { bumpRecoveryGeneration() },
        ): Boolean {
            if (postDrainAttempted) {
                if (postDrainSucceeded) {
                    clearCheckInOwed(marker)
                    return false
                }
                markCheckInOwed(marker)
                onOwedRecorded()
                return true
            }
            if (peerReached) {
                clearCheckInOwed(marker)
            }
            return false
        }

        private fun sendCheckIn(context: Context, node: String, held: Int): Boolean =
            runCatching {
                val hello = WatchCourierHello(WatchCourierProtocol.KIND_HEARTBEAT, WatchCourierProtocol.PROTOCOL_VERSION, held).encode()
                WearTaskPolicy.await(5) { Wearable.getMessageClient(context).sendMessage(node, WatchCourierProtocol.MESSAGE_PATH_HEARTBEAT, hello) }
                true
            }.getOrDefault(false)

        /**
         * Asks the phone to check in now, without starting or replacing a transfer. The transfer
         * worker can sit in retry backoff for minutes; the face still wants a current answer.
         */
        fun checkIn(context: Context) {
            val app = context.applicationContext
            Thread {
                runCatching {
                    val held = heldItemCount(WatchSpoolStore(app), WatchGlow.root(app.noBackupFilesDir))
                    val connected = WearTaskPolicy.await(5) { Wearable.getNodeClient(app).connectedNodes }
                        .map { DiscoveredCourierPeer(it.id, it.isNearby) }
                    val connectedNodes = connected.mapTo(HashSet()) { it.nodeId }
                    // Uses connectedNodes (never gated on capableNodes) so the heartbeat wakes a phone that hasn't advertised yet.
                    val node = WatchTransferPlanner.peer(connected, connectedNodes) ?: return@runCatching
                    runCatching { GlowCourier.request(app, node) }
                    sendCheckIn(app, node, held)
                }
            }.apply { isDaemon = true; name = "solstone-check-in" }.start()
        }

        /**
         * Synchronous reconnect check-in for idle capability callbacks. Runs on the listener's
         * background callback thread so the service binding stays alive through the refresh.
         */
        fun checkInOnReconnect(context: Context, nodes: Collection<Node>) {
            val app = context.applicationContext
            val connected = nodes.map { DiscoveredCourierPeer(it.id, it.isNearby) }
            val nodeIds = connected.mapTo(HashSet()) { it.nodeId }
            if (nodeIds.isEmpty()) return
            val hasPeerContact = runCatching { WatchPeerStatusStore(app).read().contactAt != null }.getOrDefault(false)
            if (!reconnectCheckInGate.shouldAttempt(nodeIds, hasPeerContact)) return
            val target = WatchTransferPlanner.peer(connected, nodeIds) ?: return
            val held = heldItemCount(WatchSpoolStore(app), WatchGlow.root(app.noBackupFilesDir))
            val glowRequested = runCatching { GlowCourier.request(app, target) }.isSuccess
            val checkInSent = sendCheckIn(app, target, held)
            if (glowRequested && checkInSent) {
                reconnectCheckInGate.recordSuccess(nodeIds)
            }
        }

        fun recoverGlow(context: Context) {
            WorkManager.getInstance(context).enqueueUniqueWork(
                GLOW_RECOVERY_WORK_NAME,
                ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<WatchTransferWorker>().setInitialDelay(5, TimeUnit.MINUTES).build(),
            )
        }

        fun cancelGlowRecovery(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(GLOW_RECOVERY_WORK_NAME)
        }

        /**
         * Persists the 15-minute crash/reboot recovery fallback with a 15-minute initial delay so
         * active capture and pending transfers recover unattended without launching a duplicate t=0 run.
         */
        fun armRecovery(context: Context) {
            val app = context.applicationContext
            synchronized(recoveryLock) {
                recoveryArmGeneration.incrementAndGet()
                WorkManager.getInstance(app).enqueueUniquePeriodicWork(
                    RECOVERY_WORK_NAME,
                    ExistingPeriodicWorkPolicy.KEEP,
                    PeriodicWorkRequestBuilder<WatchTransferWorker>(15, TimeUnit.MINUTES)
                        .setInitialDelay(15, TimeUnit.MINUTES)
                        .build(),
                )
            }
        }

        /**
         * True only when transfer() has work it can immediately recover, deliver, or acknowledge.
         * Excludes live in-process audio/Glow capture so reconnects and activity opens do not launch
         * a no-op worker or bypass synchronous reconnect refreshes.
         */
        internal fun hasDeliverableWork(
            context: Context,
            spoolStore: WatchSpoolStore = WatchSpoolStore(context.applicationContext),
            glowRoot: File = WatchGlow.root(context.applicationContext.noBackupFilesDir),
            readOutgoing: (WatchSpoolStore) -> WatchSpoolStore.Outgoing = { it.outgoing() },
            readCheckInOwed: () -> Boolean = { isCheckInOwedForContext(context.applicationContext) },
        ): Boolean {
            if (spoolStore.hasAbandonedSessions()) return true
            val outgoing = readOutgoing(spoolStore)
            if (outgoing.ready.isNotEmpty() || outgoing.retry) return true
            if (WatchSessions.hasRecoverableOrSealed(glowRoot)) return true
            return readCheckInOwed()
        }

        internal fun hasPendingWork(
            context: Context,
            spoolStore: WatchSpoolStore = WatchSpoolStore(context.applicationContext),
            glowRoot: File = WatchGlow.root(context.applicationContext.noBackupFilesDir),
            isCaptureRunning: () -> Boolean = { WearCaptureForegroundService.isRunning },
            readOutgoing: (WatchSpoolStore) -> WatchSpoolStore.Outgoing = { it.outgoing() },
            readCheckInOwed: () -> Boolean = { isCheckInOwedForContext(context.applicationContext) },
        ): Boolean {
            if (isCaptureRunning()) return true
            // Check open/unrecovered sessions before outgoing() because sealSessionBundle writes
            // bundle_<id>.bin before retiring sessions/<id>.
            val hasSessions = spoolStore.hasOpenOrUnrecoveredSessions()
            if (hasSessions) return true
            val outgoing = readOutgoing(spoolStore)
            val hasGlow = WatchSessions.hasActiveOrPending(glowRoot)
            return hasActionableWork(
                captureRunning = false,
                hasOpenOrUnrecoveredSessions = false,
                hasActiveOrPendingGlow = hasGlow,
                outgoing = outgoing,
                checkInOwed = readCheckInOwed(),
            )
        }

        /**
         * Cancels periodic WatchCourierRecovery only when the watch is completely idle.
         * Disk inspection runs outside recoveryLock; an active-transfer guard and a generation
         * counter abort cancellation if a transfer is in flight or armRecovery()/post-drain
         * check-in failure ran concurrently.
         */
        internal fun cancelRecoveryIfIdle(
            context: Context,
            spoolStore: WatchSpoolStore = WatchSpoolStore(context.applicationContext),
            glowRoot: File = WatchGlow.root(context.applicationContext.noBackupFilesDir),
            isCaptureRunning: () -> Boolean = { WearCaptureForegroundService.isRunning },
            readOutgoing: (WatchSpoolStore) -> WatchSpoolStore.Outgoing = { it.outgoing() },
            readCheckInOwed: () -> Boolean = { isCheckInOwedForContext(context.applicationContext) },
            isTransferInFlight: () -> Boolean = { activeTransfers.get() > 0 },
            allowDuringActiveTransfer: Boolean = false,
        ): Boolean {
            val app = context.applicationContext
            if (!allowDuringActiveTransfer && isTransferInFlight()) return false
            val genBefore = recoveryArmGeneration.get()
            if (
                hasPendingWork(
                    context = app,
                    spoolStore = spoolStore,
                    glowRoot = glowRoot,
                    isCaptureRunning = isCaptureRunning,
                    readOutgoing = readOutgoing,
                    readCheckInOwed = readCheckInOwed,
                )
            ) {
                return false
            }
            synchronized(recoveryLock) {
                if (!allowDuringActiveTransfer && isTransferInFlight()) return false
                if (recoveryArmGeneration.get() != genBefore) return false
                if (isCaptureRunning() || WatchSessions.hasLive()) return false
                WorkManager.getInstance(app).cancelUniqueWork(RECOVERY_WORK_NAME)
                return true
            }
        }

        fun enqueueIfPending(context: Context, urgent: Boolean = false): Boolean {
            val app = context.applicationContext
            return when {
                hasDeliverableWork(app) -> {
                    enqueue(app, urgent = urgent)
                    true
                }
                hasPendingWork(app) -> {
                    armRecovery(app)
                    false
                }
                else -> {
                    cancelRecoveryIfIdle(app)
                    false
                }
            }
        }

        fun enqueueIfPendingAsync(context: Context, urgent: Boolean = false) {
            val app = context.applicationContext
            Thread {
                runCatching { enqueueIfPending(app, urgent = urgent) }
            }.apply { isDaemon = true; name = "solstone-wear-pending-check" }.start()
        }

        fun enqueue(context: Context, urgent: Boolean = false) {
            val app = context.applicationContext
            armRecovery(app)
            val req = OneTimeWorkRequestBuilder<WatchTransferWorker>().build()
            WorkManager.getInstance(app).enqueueUniqueWork(
                WORK_NAME,
                if (urgent) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP,
                req,
            )
        }
    }

    override suspend fun doWork(): Result = transferMutex.withLock { transfer() }

    private suspend fun transfer(): Result = withContext(Dispatchers.IO) {
        val activeChannel = AtomicReference<WearChannelDeadline?>()
        val cancellationCloser = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                activeChannel.getAndSet(null)?.close()
            }
        }
        activeTransfers.incrementAndGet()
        try {
            val store = WatchSpoolStore(applicationContext)
            val root = WatchGlow.root(applicationContext.noBackupFilesDir)
            val owedMarker = checkInOwedFile(applicationContext)
            store.recoverAbandonedSessions()
            val recovered = WatchSessions.recover(root)
            val outgoing = store.outgoing()
            val initialPendingGlow = !recovered || WatchGlow.windows(root).isNotEmpty()
            val hasPeerContact = runCatching { WatchPeerStatusStore(applicationContext).read().contactAt != null }.getOrDefault(false)

            fun finishTransfer(postDrainCheckInFailed: Boolean): Result {
                val finalOutgoing = store.outgoing()
                val finalPendingGlow = !recovered || WatchGlow.windows(root).isNotEmpty()
                val disposition = finishTransferDisposition(
                    pendingGlow = finalPendingGlow,
                    outgoing = finalOutgoing,
                    postDrainCheckInFailed = postDrainCheckInFailed,
                    checkInOwed = isCheckInOwedForContext(applicationContext),
                )
                return when (disposition) {
                    TransferDisposition.RETRY -> Result.retry()
                    TransferDisposition.SUCCESS -> {
                        cancelRecoveryIfIdle(
                            context = applicationContext,
                            spoolStore = store,
                            glowRoot = root,
                            readCheckInOwed = { isCheckInOwedForContext(applicationContext) },
                            allowDuringActiveTransfer = true,
                        )
                        Result.success()
                    }
                }
            }

            if (
                shouldSkipIdleTransfer(
                    outgoing = outgoing,
                    pendingGlow = initialPendingGlow,
                    hasPeerContact = hasPeerContact,
                    checkInOwed = isCheckInOwedForContext(applicationContext),
                )
            ) {
                return@withContext finishTransfer(postDrainCheckInFailed = false)
            }

            val connected = try {
                WearTaskPolicy.await(5) { Wearable.getNodeClient(applicationContext).connectedNodes }
                    .map { DiscoveredCourierPeer(it.id, it.isNearby) }
            } catch (_: Exception) {
                emptyList()
            }
            val connectedNodes = connected.map { it.nodeId }.toSet()

            // The check-in goes first: it can wake a phone that hasn't yet said it takes watch recordings.
            val checkedIn = WatchTransferPlanner.peer(connected, connectedNodes)
            val checkedInOk = checkedIn != null && sendCheckIn(applicationContext, checkedIn, heldItemCount(store, root))

            val capableNodes = WatchTransferPlanner.capableNodes(connected, pause = { delay(CAPABILITY_REREAD_MS) }) {
                try {
                    WearTaskPolicy.await(5) {
                        Wearable.getCapabilityClient(applicationContext).getCapability(
                            WatchCourierProtocol.CAPABILITY_COURIER,
                            CapabilityClient.FILTER_REACHABLE,
                        )
                    }.nodes.map { it.id }.toSet()
                } catch (_: Exception) {
                    emptySet()
                }
            }
            val peer = WatchTransferPlanner.peer(connected, capableNodes)
            var peerCheckInOk = peer != null && (
                if (peer == checkedIn) checkedInOk
                else sendCheckIn(applicationContext, peer, heldItemCount(store, root))
                )

            var glowPostDrainAttempted = false
            var glowPostDrainSucceeded = false
            if (peer != null) {
                runCatching { GlowCourier.request(applicationContext, peer) }
                val before = heldGlows(applicationContext)
                for (window in WatchGlow.windows(root).take(2)) {
                    ensureActive()
                    if (!runCatching { GlowCourier.send(applicationContext, window, peer, activeChannel) }.getOrDefault(false)) break
                }
                // The first check-in counted these; say what is left so the phone doesn't show them as still here.
                if (heldGlows(applicationContext) != before) {
                    glowPostDrainAttempted = true
                    glowPostDrainSucceeded = sendCheckIn(applicationContext, peer, heldItemCount(store, root))
                    peerCheckInOk = glowPostDrainSucceeded
                }
            }
            val plan = WatchTransferPlanner.plan(
                stagedBundles = outgoing.ready.map { it.second },
                reachableCapabilityNodes = if (peer != null) setOf(peer) else capableNodes,
                connectedNodes = if (peer != null) emptySet() else connectedNodes,
                batchCap = WatchCourierProtocol.DEFAULT_BUNDLE_BATCH_CAP,
                nearbyNodeIds = connected.filter { it.isNearby }.map { it.nodeId }.toSet(),
            )

            val destinationNode = plan.destinationNodeId
            if (destinationNode == null) {
                val postDrainFailed = updateCheckInOwedState(
                    marker = owedMarker,
                    peerReached = peerCheckInOk,
                    postDrainAttempted = glowPostDrainAttempted,
                    postDrainSucceeded = glowPostDrainSucceeded,
                )
                if (postDrainFailed) {
                    checkInOwedInMemory.set(true)
                } else if (peerCheckInOk || (glowPostDrainAttempted && glowPostDrainSucceeded)) {
                    checkInOwedInMemory.set(false)
                }
                return@withContext finishTransfer(postDrainCheckInFailed = postDrainFailed)
            }

            val fileMap = outgoing.ready.associate { it.second.bundleId to it.first }
            var sentAnyBundles = false

            for (staged in plan.bundlesToSend) {
                ensureActive()
                val file = fileMap[staged.bundleId] ?: continue
                var transferSucceeded = false
                try {
                    val channel = WearTaskPolicy.await {
                        Wearable.getChannelClient(applicationContext).openChannel(destinationNode, WatchCourierProtocol.CHANNEL_PATH_BUNDLE)
                    }

                    val receiptLatch = CountDownLatch(1)
                    val deadline = WearChannelDeadline {
                        try {
                            WearTaskPolicy.createTask { Wearable.getChannelClient(applicationContext).close(channel) }
                        } finally {
                            receiptLatch.countDown()
                        }
                    }
                    activeChannel.set(deadline)
                    try {
                        ensureActive()
                        val receivedReceipt = AtomicReference<WatchBundleReceipt?>()
                        val messageListener = MessageClient.OnMessageReceivedListener { event: MessageEvent ->
                            if (event.path == WatchCourierProtocol.MESSAGE_PATH_RECEIPT &&
                                event.sourceNodeId == destinationNode
                            ) {
                                val decoded = WatchCourierCodec.decodeReceipt(event.data)
                                if (decoded is CodecResult.Success && WatchBundleReceiptRule.mayDelete(staged, decoded.value)) {
                                    receivedReceipt.set(decoded.value)
                                    receiptLatch.countDown()
                                }
                            }
                        }
                        try {
                            WearTaskPolicy.await(5) { Wearable.getMessageClient(applicationContext).addListener(messageListener) }
                            val outputStream: OutputStream = deadline.own(WearTaskPolicy.await {
                                Wearable.getChannelClient(applicationContext).getOutputStream(channel)
                            })
                            val maxBytesToCopy = file.length()
                            if (maxBytesToCopy <= 0 || maxBytesToCopy > WatchCourierProtocol.MAX_BUNDLE_BYTES) throw IOException("invalid staged bundle size")
                            outputStream.use { os ->
                                FileInputStream(file).use { fis ->
                                    val buffer = ByteArray(8192)
                                    var totalWritten = 0L
                                    while (totalWritten < maxBytesToCopy) {
                                        ensureActive()
                                        val toRead = minOf(buffer.size.toLong(), maxBytesToCopy - totalWritten).toInt()
                                        val r = fis.read(buffer, 0, toRead)
                                        if (r == -1) break
                                        os.write(buffer, 0, r)
                                        totalWritten += r
                                    }
                                    os.flush()
                                }
                            }

                            // Await matching custody receipt from phone
                            if (receiptLatch.await(15, TimeUnit.SECONDS)) {
                                val receipt = receivedReceipt.get()
                                if (receipt != null && store.deleteBundle(file, receipt)) {
                                    transferSucceeded = true
                                    sentAnyBundles = true
                                }
                            }
                        } finally {
                            try {
                                WearTaskPolicy.await(5) { Wearable.getMessageClient(applicationContext).removeListener(messageListener) }
                            } catch (_: Exception) {
                            }
                        }
                    } finally {
                        activeChannel.compareAndSet(deadline, null)
                        deadline.close()
                    }
                } catch (_: Exception) {
                }

                if (!transferSucceeded) {
                    // On failure, stop. Do not send younger bundles in that run.
                    break
                }
            }

            var audioPostDrainAttempted = false
            var audioPostDrainSucceeded = false
            if (sentAnyBundles) {
                audioPostDrainAttempted = true
                audioPostDrainSucceeded = sendCheckIn(applicationContext, destinationNode, heldItemCount(store, root))
            }
            val audioSupersedesGlow = audioPostDrainAttempted && audioPostDrainSucceeded && destinationNode == peer
            val postDrainAttempted = glowPostDrainAttempted || audioPostDrainAttempted
            val postDrainSucceeded =
                (audioSupersedesGlow || !glowPostDrainAttempted || glowPostDrainSucceeded) &&
                    (!audioPostDrainAttempted || audioPostDrainSucceeded)
            val audioVerified = audioPostDrainAttempted && audioPostDrainSucceeded
            val postDrainFailed = updateCheckInOwedState(
                marker = owedMarker,
                peerReached = peerCheckInOk || audioVerified,
                postDrainAttempted = postDrainAttempted,
                postDrainSucceeded = postDrainSucceeded,
            )
            if (postDrainFailed) {
                checkInOwedInMemory.set(true)
            } else if (peerCheckInOk || audioVerified || (postDrainAttempted && postDrainSucceeded)) {
                checkInOwedInMemory.set(false)
            }
            finishTransfer(postDrainCheckInFailed = postDrainFailed)
        } catch (_: IOException) {
            Result.retry()
        } finally {
            activeTransfers.decrementAndGet()
            activeChannel.getAndSet(null)?.close()
            cancellationCloser.cancelAndJoin()
        }
    }
}
