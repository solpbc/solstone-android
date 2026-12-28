// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.wear.worker

import android.content.Context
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
import app.solstone.observer.wear.spool.WatchSpoolStore
import app.solstone.platform.wearable.WearChannelDeadline
import app.solstone.platform.wearable.WearTaskPolicy
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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

class WatchTransferWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    companion object {
        private const val WORK_NAME = "WatchTransferWorker"
        internal const val GLOW_RECOVERY_WORK_NAME = "WatchGlowRecovery"
        private const val CAPABILITY_REREAD_MS = 1_000L

        private val transferMutex = Mutex()

        /** The phone shows one number for everything the watch still holds, glows included. */
        private fun heldGlows(context: Context) = WatchGlow.windows(WatchGlow.root(context.noBackupFilesDir)).size

        internal fun heldItemCount(spoolStore: WatchSpoolStore, glowRoot: File): Int =
            spoolStore.heldSummary().bundles + WatchGlow.windows(glowRoot).size

        /** A bundle kept for another version of the app stays on the watch without asking for another run. */
        internal fun needsAnotherRun(pendingGlow: Boolean, held: WatchSpoolStore.Outgoing): Boolean =
            pendingGlow || held.retry || held.ready.isNotEmpty()

        private fun sendCheckIn(context: Context, node: String, held: Int) {
            runCatching {
                val hello = WatchCourierHello(WatchCourierProtocol.KIND_HEARTBEAT, WatchCourierProtocol.PROTOCOL_VERSION, held).encode()
                WearTaskPolicy.await(5) { Wearable.getMessageClient(context).sendMessage(node, WatchCourierProtocol.MESSAGE_PATH_HEARTBEAT, hello) }
            }
        }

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

        fun enqueue(context: Context, urgent: Boolean = false) {
            // A persisted fallback also recovers an unfinished recording after process loss/reboot.
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                "WatchCourierRecovery", ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<WatchTransferWorker>(15, TimeUnit.MINUTES).build(),
            )
            val req = OneTimeWorkRequestBuilder<WatchTransferWorker>().build()
            WorkManager.getInstance(context).enqueueUniqueWork(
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
        try {
            val store = WatchSpoolStore(applicationContext)
            store.recoverAbandonedSessions()
            val outgoing = store.outgoing()
            val root = WatchGlow.root(applicationContext.noBackupFilesDir)

            val connected = try {
                WearTaskPolicy.await(5) { Wearable.getNodeClient(applicationContext).connectedNodes }
                    .map { DiscoveredCourierPeer(it.id, it.isNearby) }
            } catch (_: Exception) {
                emptyList()
            }
            val connectedNodes = connected.map { it.nodeId }.toSet()

            // The check-in goes first: it can wake a phone that hasn't yet said it takes watch recordings.
            val checkedIn = WatchTransferPlanner.peer(connected, connectedNodes)
            if (checkedIn != null) sendCheckIn(applicationContext, checkedIn, heldItemCount(store, root))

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
            if (peer != null && peer != checkedIn) sendCheckIn(applicationContext, peer, heldItemCount(store, root))
            val recovered = app.solstone.observer.wear.WatchSessions.recover(root)
            if (peer != null) {
                runCatching { GlowCourier.request(applicationContext, peer) }
                val before = heldGlows(applicationContext)
                for (window in WatchGlow.windows(root).take(2)) {
                    ensureActive()
                    if (!runCatching { GlowCourier.send(applicationContext, window, peer, activeChannel) }.getOrDefault(false)) break
                }
                // The first check-in counted these; say what is left so the phone doesn't show them as still here.
                if (heldGlows(applicationContext) != before) sendCheckIn(applicationContext, peer, heldItemCount(store, root))
            }
            val pendingGlow = !recovered || WatchGlow.windows(root).isNotEmpty()
            val plan = WatchTransferPlanner.plan(
                stagedBundles = outgoing.ready.map { it.second },
                reachableCapabilityNodes = if (peer != null) setOf(peer) else capableNodes,
                connectedNodes = if (peer != null) emptySet() else connectedNodes,
                batchCap = WatchCourierProtocol.DEFAULT_BUNDLE_BATCH_CAP,
                nearbyNodeIds = connected.filter { it.isNearby }.map { it.nodeId }.toSet(),
            )

            val destinationNode = plan.destinationNodeId
                ?: return@withContext if (needsAnotherRun(pendingGlow, outgoing)) Result.retry() else Result.success()

            val fileMap = outgoing.ready.associate { it.second.bundleId to it.first }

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

            if (needsAnotherRun(pendingGlow, store.outgoing())) Result.retry() else Result.success()
        } catch (_: IOException) {
            Result.retry()
        } finally {
            activeChannel.getAndSet(null)?.close()
            cancellationCloser.cancelAndJoin()
        }
    }
}
