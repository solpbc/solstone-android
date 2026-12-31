// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone.garmin

import android.content.Context
import android.os.Handler
import android.os.Looper
import app.solstone.core.rust.GarminGlowInbox
import app.solstone.core.rust.GarminRest
import app.solstone.core.sources.MAIN_STREAM
import app.solstone.core.watch.courier.DecodedBundle
import app.solstone.core.watch.courier.GarminSlabSpool
import app.solstone.core.watch.courier.GarminSlv3Protocol
import app.solstone.core.watch.courier.SunZonePointLookup
import app.solstone.observer.phone.AgeSignalGate
import app.solstone.observer.phone.BuildConfig
import app.solstone.observer.phone.PhoneApplication
import app.solstone.observer.phone.PhoneDiagLog
import app.solstone.observer.phone.garminInbox
import app.solstone.observer.phone.wear.PhoneWatchContactStore
import app.solstone.observer.scaffold.ObserverApplication
import app.solstone.platform.persistence.room.openSolstonePersistenceDatabase
import app.solstone.platform.work.PublishBundleResult
import app.solstone.platform.work.SyncScheduler
import app.solstone.platform.work.WatchCustodyPublisher
import com.garmin.android.connectiq.ConnectIQ
import com.garmin.android.connectiq.IQApp
import com.garmin.android.connectiq.IQDevice
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

enum class GarminDeviceStatus {
    CONNECTED,
    NOT_CONNECTED,
    NOT_PAIRED,
    UNKNOWN,
}

sealed interface GarminWatchAppStatus {
    data class Installed(val version: Int) : GarminWatchAppStatus
    data object NotInstalled : GarminWatchAppStatus
    data object Unknown : GarminWatchAppStatus
}

data class GarminStatusSnapshot(
    val connectAppStatus: GarminEnvironmentProbe.ConnectAppStatus,
    val deviceStatus: GarminDeviceStatus,
    val deviceName: String?,
    val watchAppStatus: GarminWatchAppStatus,
)

/**
 * Lazy-initialized Garmin Connect IQ companion courier for the solstone phone app.
 *
 * Invariants:
 * - Zero Garmin SDK calls ever occur on a phone until `PhoneWatchContactStore.isGarminActivated()` is true.
 * - All slab writes and Room custody commits run on a dedicated single-threaded IO executor, never
 *   blocking the main thread, and strictly before sending any half-duplex cumulative ACK.
 * - ACKs carry `"a"`, `"v"`, and optional `"z": [lat100, lon100]` from the phone's static tzdb lookup
 *   (zero location APIs) for the watch sun arc.
 * - Background-origin (`FLAG_BG_ORIGIN`) ACKs are delayed by 2.5 seconds so the watch background VM
 *   exits cleanly before the phone's wake doorbell arrives.
 */
object GarminCourierRuntime {
    private const val APP_INFO_REFRESH_MIN_MS = 15_000L
    private const val COLD_WAKE_HOLD_MAX_MS = 6_000L

    private val ioExecutor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "solstone-garmin-courier").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())

    private val sdkInitialized = AtomicBoolean(false)
    private val sdkInitRequested = AtomicBoolean(false)
    private val ackGate = GarminAckGate<PendingDoorbell, PendingAck>()
    private val lastAppInfoProbeMs = AtomicLong(0L)

    @Volatile
    private var connectIQ: ConnectIQ? = null

    @Volatile
    private var appContextRef: Context? = null

    @Volatile
    private var cachedAppStatus: GarminWatchAppStatus = GarminWatchAppStatus.Unknown

    private class OnceCompletion(
        private val callback: () -> Unit,
    ) {
        private val done = AtomicBoolean(false)

        @Volatile
        private var timeoutTask: ScheduledFuture<*>? = null

        fun armTimeout(delayMs: Long) {
            timeoutTask = ioExecutor.schedule({ complete() }, delayMs, TimeUnit.MILLISECONDS)
        }

        fun complete() {
            if (done.compareAndSet(false, true)) {
                timeoutTask?.cancel(false)
                runCatching { callback() }
            }
        }
    }

    private data class PendingAck(
        val device: IQDevice,
        val app: IQApp,
        val ackSeq: Long,
        val isBgOrigin: Boolean,
        val completion: OnceCompletion?,
    )

    private data class PendingDoorbell(
        val future: ScheduledFuture<*>,
        val completion: OnceCompletion?,
    )

    /** Only touched on [ioExecutor]. */
    private var glowCourier: GarminGlowCourier<Pair<IQDevice, IQApp>>? = null

    private fun glow(appCtx: Context) = glowCourier ?: GarminGlowCourier<Pair<IQDevice, IQApp>>(
        inbox = garminInbox(appCtx),
        offer = {
            runCatching { (appCtx as? PhoneApplication)?.garminOffer() }.onFailure {
                PhoneDiagLog.appendRaw("kind=glow action=garmin_offer_failed error=${it.javaClass.simpleName}")
            }.getOrNull()
        },
        made = { SyncScheduler.enqueueFollowUp(appCtx, MAIN_STREAM) },
        after = { delayMs, run ->
            val future = ioExecutor.schedule(run, delayMs, TimeUnit.MILLISECONDS)
            ({ future.cancel(false) })
        },
        send = send@{ (device, app), payload, done ->
            val ciq = connectIQ
            if (ciq == null || !sdkInitialized.get()) {
                startSdkOnMain(appCtx)
                return@send false
            }
            val posted = mainHandler.post {
                try {
                    ciq.sendMessage(device, app, payload) { _, _, _ -> done() }
                } catch (_: Throwable) {
                    done()
                }
            }
            if (!posted) done()
            true
        },
    ).also { glowCourier = it }

    fun isSdkRegistered(): Boolean = sdkInitialized.get()

    /**
     * Startup hook called from `PhoneApplication.onCreate`.
     * Reads only local no-backup disk state and returns immediately with zero Garmin SDK calls
     * on every phone that has never activated or heard from a solstone Garmin watch.
     */
    fun ensureStartedIfActivated(context: Context) {
        val appCtx = context.applicationContext
        if (AgeSignalGate.closed()) return
        if (!PhoneWatchContactStore(appCtx).isGarminActivated()) return
        startSdkOnMain(appCtx)
    }

    /**
     * Explicit first-contact activation (invoked only on owner tap of `https://go.solstone.app/garmin`).
     */
    fun activateAndConnect(context: Context) {
        val appCtx = context.applicationContext
        if (AgeSignalGate.closed()) return
        PhoneWatchContactStore(appCtx).recordGarminActivated()
        startSdkOnMain(appCtx)
    }

    /**
     * Read-only Garmin status probe for the watch source page (dead-end detection).
     * Strictly gated on prior Garmin activation: returns `null` with zero PackageManager or Garmin SDK calls
     * on any phone that has never activated or heard from a solstone Garmin watch.
     */
    fun probeStatusIfActivated(context: Context): GarminStatusSnapshot? {
        val appCtx = context.applicationContext
        val contact = PhoneWatchContactStore(appCtx).read()
        if (contact == null || !contact.isGarmin) return null

        val gcmStatus = GarminEnvironmentProbe.garminConnectStatus(appCtx)
        if (gcmStatus != GarminEnvironmentProbe.ConnectAppStatus.READY) {
            return GarminStatusSnapshot(
                connectAppStatus = gcmStatus,
                deviceStatus = GarminDeviceStatus.NOT_PAIRED,
                deviceName = contact.deviceName,
                watchAppStatus = GarminWatchAppStatus.Unknown,
            )
        }

        if (!sdkInitialized.get()) {
            startSdkOnMain(appCtx)
            return GarminStatusSnapshot(
                connectAppStatus = gcmStatus,
                deviceStatus = GarminDeviceStatus.UNKNOWN,
                deviceName = contact.deviceName,
                watchAppStatus = cachedAppStatus,
            )
        }

        val ciq = connectIQ ?: return GarminStatusSnapshot(
            connectAppStatus = gcmStatus,
            deviceStatus = GarminDeviceStatus.UNKNOWN,
            deviceName = contact.deviceName,
            watchAppStatus = cachedAppStatus,
        )

        val known = runCatching { ciq.knownDevices.orEmpty() }.getOrElse { emptyList() }
        if (known.isEmpty()) {
            return GarminStatusSnapshot(
                connectAppStatus = gcmStatus,
                deviceStatus = GarminDeviceStatus.NOT_PAIRED,
                deviceName = contact.deviceName,
                watchAppStatus = GarminWatchAppStatus.Unknown,
            )
        }

        val connected = runCatching { ciq.connectedDevices.orEmpty() }.getOrElse { emptyList() }
        val preferred = connected.firstOrNull { it.deviceIdentifier == contact.deviceId }
            ?: connected.firstOrNull()
            ?: known.firstOrNull { it.deviceIdentifier == contact.deviceId }
            ?: known.first()

        val isConnected = connected.any { it.deviceIdentifier == preferred.deviceIdentifier }
        if (isConnected) {
            maybeRefreshWatchAppInfo(ciq, preferred)
        }

        return GarminStatusSnapshot(
            connectAppStatus = gcmStatus,
            deviceStatus = if (isConnected) GarminDeviceStatus.CONNECTED else GarminDeviceStatus.NOT_CONNECTED,
            deviceName = preferred.friendlyName?.takeIf { it.isNotBlank() } ?: contact.deviceName,
            watchAppStatus = cachedAppStatus,
        )
    }

    /**
     * Handles an incoming watch message decoded either by the live SDK callback or by
     * `GarminIncomingMessageReceiver` on a cold-started process wake.
     *
     * When [onComplete] is supplied (from `BroadcastReceiver.goAsync()`), it is held until any
     * required ACK has been handed off to Garmin Connect Mobile (or bounded by
     * [COLD_WAKE_HOLD_MAX_MS]) so Android's cached-app freezer cannot suspend the process mid-ACK.
     */
    fun handleIncomingMessage(
        context: Context,
        device: IQDevice,
        app: IQApp,
        messageData: List<Any?>?,
        onComplete: (() -> Unit)? = null,
    ) {
        val completion = onComplete?.let { cb ->
            OnceCompletion(cb).apply { armTimeout(COLD_WAKE_HOLD_MAX_MS) }
        }
        val appCtx = context.applicationContext
        if (AgeSignalGate.closed()) {
            completion?.complete()
            return
        }
        if (!GarminSlv3Protocol.matchesSolstoneAppId(app.applicationId)) {
            completion?.complete()
            return
        }
        val rawBytes = GarminSlv3Protocol.extractBinaryPayload(messageData)
        if (rawBytes == null) {
            completion?.complete()
            return
        }

        ioExecutor.execute {
            var handedOffToAck = false
            try {
                handedOffToAck = processPayloadOnIo(appCtx, device, app, rawBytes, completion)
            } catch (_: Throwable) {
                // Watch retains unacknowledged slabs and retries cleanly.
            } finally {
                if (!handedOffToAck) {
                    completion?.complete()
                }
            }
        }
    }

    private fun processPayloadOnIo(
        appCtx: Context,
        device: IQDevice,
        app: IQApp,
        rawBytes: ByteArray,
        completion: OnceCompletion?,
    ): Boolean {
        val nowMs = System.currentTimeMillis()
        val contactStore = PhoneWatchContactStore(appCtx)

        if (GarminSlv3Protocol.isSlvs(rawBytes)) {
            val status = GarminSlv3Protocol.parseSlvs(rawBytes) ?: return false
            contactStore.recordGarminContact(
                epochMs = nowMs,
                version = status.protoVer,
                waitingSlabs = status.pendingSlabs,
                deviceId = device.deviceIdentifier,
                deviceName = device.friendlyName,
                storageFull = status.storageFull,
                lastEndReason = status.lastEndReason,
            )
            // When the watch queue is empty (strict half-duplex idle channel), reply with a
            // version + sun-zone hello {"a": -1, "v": 1, "z": [lat100, lon100]} so opening the
            // watch app auto-links both sides silently without a manual link tap.
            if (status.pendingSlabs == 0) {
                dispatchAckOrQueue(appCtx, device, app, -1L, false, completion)
                return true
            }
            return false
        }

        if (BuildConfig.GLOW && GarminGlowInbox.isGlow(rawBytes)) {
            return glow(appCtx).receive(device.deviceIdentifier, device to app, rawBytes, completion?.let { it::complete })
        }

        if (!GarminSlv3Protocol.isSlv3(rawBytes)) return false

        val spoolDir = File(appCtx.noBackupFilesDir, "garmin_slabs")
        val spool = GarminSlabSpool(spoolDir, ::playableGarminRest, { PhoneDiagLog.appendRaw("kind=garmin action=set_aside") }) { bundle ->
            commitToWatchCustody(appCtx, bundle)
        }
        val action = spool.onSlab(device.deviceIdentifier, rawBytes)
        if (GarminAckGate.isAckCeilingAction(action)) {
            val cancelled = ackGate.applyAckCeiling(device.deviceIdentifier, action.ackSeq)
            cancelled.doorbell?.let { prev ->
                prev.future.cancel(false)
                prev.completion?.complete()
            }
            cancelled.coldAck?.completion?.complete()
        }
        if (action.rejectedReason == "version_mismatch" && action.watchProtoVer >= 0) {
            contactStore.recordGarminContact(
                epochMs = nowMs,
                version = action.watchProtoVer,
                deviceId = device.deviceIdentifier,
                deviceName = device.friendlyName,
            )
            return false
        }
        if (action.rejectedReason != null) return false
        if (action.heldWithoutStart) PhoneDiagLog.appendRaw("kind=garmin action=held_without_start")

        recordGarminRoutineSlabContact(
            contactStore = contactStore,
            epochMs = nowMs,
            action = action,
            deviceId = device.deviceIdentifier,
            deviceName = device.friendlyName,
        )

        if (action.shouldAck && action.ackSeq >= 0L) {
            dispatchAckOrQueue(appCtx, device, app, action.ackSeq, action.isBgOrigin, completion)
            return true
        }
        return false
    }

    private fun commitToWatchCustody(appCtx: Context, bundle: DecodedBundle): GarminSlabSpool.CommitOutcome {
        if (AgeSignalGate.closed()) {
            return GarminSlabSpool.CommitOutcome.Failed("age_gate_closed")
        }
        val spoolPath = appCtx.filesDir.toPath().resolve("spool")
        val sharedDb = (appCtx as? ObserverApplication)?.persistenceDatabase()
        val ownedDb = if (sharedDb == null) openSolstonePersistenceDatabase(appCtx) else null
        val database = sharedDb ?: ownedDb!!
        return try {
            val publisher = WatchCustodyPublisher(spoolPath, database.segmentDao())
            val res = publisher.publishDecoded(
                bundle,
                onFirstCommit = { SyncScheduler.enqueueFollowUp(appCtx, MAIN_STREAM) },
            )
            if (res is PublishBundleResult.Ack) {
                SyncScheduler.enqueueFollowUp(appCtx, MAIN_STREAM)
            }
            mapWatchPublishResult(res)
        } catch (t: Throwable) {
            GarminSlabSpool.CommitOutcome.Failed(t.javaClass.simpleName)
        } finally {
            ownedDb?.close()
        }
    }

    private fun dispatchAckOrQueue(
        appCtx: Context,
        device: IQDevice,
        app: IQApp,
        ackSeq: Long,
        isBgOrigin: Boolean,
        completion: OnceCompletion?,
    ) {
        if (!sdkInitialized.get() || connectIQ == null) {
            val released = ackGate.putColdAck(
                device.deviceIdentifier,
                ackSeq,
                PendingAck(device, app, ackSeq, isBgOrigin, completion),
            )
            released?.completion?.complete()
            startSdkOnMain(appCtx)
            return
        }
        if (isBgOrigin) {
            scheduleDoorbellAck(device, app, ackSeq, completion)
        } else {
            sendAckNow(device, app, ackSeq, completion)
        }
    }

    private fun scheduleDoorbellAck(
        device: IQDevice,
        app: IQApp,
        ackSeq: Long,
        completion: OnceCompletion?,
    ) {
        if (!ackGate.shouldSendAck(device.deviceIdentifier, ackSeq)) {
            completion?.complete()
            return
        }
        ackGate.removeDoorbell(device.deviceIdentifier)?.let { prev ->
            prev.future.cancel(false)
            prev.completion?.complete()
        }
        val entryRef = java.util.concurrent.atomic.AtomicReference<PendingDoorbell?>(null)
        val future = ioExecutor.schedule(
            {
                entryRef.get()?.let { ackGate.removeDoorbellIfSame(device.deviceIdentifier, it) }
                sendAckNow(device, app, ackSeq, completion)
            },
            GarminSlv3Protocol.BG_DOORBELL_DELAY_MS,
            TimeUnit.MILLISECONDS,
        )
        val entry = PendingDoorbell(future, completion)
        entryRef.set(entry)
        val displaced = ackGate.putDoorbell(device.deviceIdentifier, ackSeq, entry)
        if (displaced != null) {
            displaced.future.cancel(false)
            displaced.completion?.complete()
        }
    }

    private fun sendAckNow(
        device: IQDevice,
        app: IQApp,
        ackSeq: Long,
        completion: OnceCompletion?,
    ) {
        if (!ackGate.shouldSendAck(device.deviceIdentifier, ackSeq)) {
            completion?.complete()
            return
        }
        val ciq = connectIQ
        if (ciq == null || !sdkInitialized.get()) {
            completion?.complete()
            return
        }
        val tzPoint = SunZonePointLookup.systemDefaultLatLon100()
        val payload = GarminSlv3Protocol.buildAckPayload(ackSeq, tzPoint)
        val posted = mainHandler.post {
            if (!ackGate.shouldSendAck(device.deviceIdentifier, ackSeq)) {
                completion?.complete()
                return@post
            }
            try {
                ciq.sendMessage(device, app, payload) { _, _, _ ->
                    completion?.complete()
                }
            } catch (_: Throwable) {
                // Watch half-duplex timeout rewinds and retries if ACK fails.
                completion?.complete()
            }
        }
        if (!posted) {
            completion?.complete()
        }
    }

    private fun startSdkOnMain(appCtx: Context) {
        appContextRef = appCtx
        if (sdkInitialized.get()) {
            mainHandler.post {
                registerAllKnownDevices()
                flushPendingColdAcks()
            }
            return
        }
        if (!sdkInitRequested.compareAndSet(false, true)) return

        mainHandler.post {
            try {
                if (GarminEnvironmentProbe.garminConnectStatus(appCtx) != GarminEnvironmentProbe.ConnectAppStatus.READY) {
                    sdkInitRequested.set(false)
                    failPendingColdAcks()
                    return@post
                }
                val ciq = ConnectIQ.getInstance(appCtx, ConnectIQ.IQConnectType.WIRELESS)
                connectIQ = ciq
                ciq.initialize(
                    appCtx,
                    false, // Never show Garmin's intrusive install/upgrade dialog
                    object : ConnectIQ.ConnectIQListener {
                        override fun onSdkReady() {
                            sdkInitialized.set(true)
                            registerAllKnownDevices()
                            flushPendingColdAcks()
                        }

                        override fun onInitializeError(status: ConnectIQ.IQSdkErrorStatus?) {
                            sdkInitialized.set(false)
                            sdkInitRequested.set(false)
                            failPendingColdAcks()
                        }

                        override fun onSdkShutDown() {
                            sdkInitialized.set(false)
                            sdkInitRequested.set(false)
                            failPendingColdAcks()
                        }
                    },
                )
            } catch (_: Throwable) {
                sdkInitialized.set(false)
                sdkInitRequested.set(false)
                failPendingColdAcks()
            }
        }
    }

    private fun registerAllKnownDevices() {
        val ciq = connectIQ ?: return
        val appCtx = appContextRef ?: return
        if (!sdkInitialized.get()) return
        try {
            val watchApp = IQApp(GarminSlv3Protocol.SOLSTONE_GARMIN_APP_ID)
            val known = ciq.knownDevices ?: emptyList()
            for (dev in known) {
                ciq.registerForDeviceEvents(dev) { d, st ->
                    if (st == IQDevice.IQDeviceStatus.CONNECTED) {
                        bindWatchApp(ciq, appCtx, d, watchApp)
                        maybeRefreshWatchAppInfo(ciq, d, force = true)
                    }
                }
                bindWatchApp(ciq, appCtx, dev, watchApp)
                maybeRefreshWatchAppInfo(ciq, dev, force = false)
            }
        } catch (_: Throwable) {
        }
    }

    private fun maybeRefreshWatchAppInfo(ciq: ConnectIQ, device: IQDevice, force: Boolean = false) {
        val now = System.currentTimeMillis()
        val prev = lastAppInfoProbeMs.get()
        if (!force && now - prev < APP_INFO_REFRESH_MIN_MS) return
        if (!lastAppInfoProbeMs.compareAndSet(prev, now)) return
        mainHandler.post {
            try {
                ciq.getApplicationInfo(
                    GarminSlv3Protocol.SOLSTONE_GARMIN_APP_ID,
                    device,
                    object : ConnectIQ.IQApplicationInfoListener {
                        override fun onApplicationInfoReceived(app: IQApp?) {
                            cachedAppStatus = if (app != null && app.status == IQApp.IQAppStatus.INSTALLED) {
                                GarminWatchAppStatus.Installed(app.version())
                            } else {
                                GarminWatchAppStatus.NotInstalled
                            }
                        }

                        override fun onApplicationNotInstalled(applicationId: String?) {
                            cachedAppStatus = GarminWatchAppStatus.NotInstalled
                        }
                    },
                )
            } catch (_: Throwable) {
            }
        }
    }

    private fun bindWatchApp(ciq: ConnectIQ, appCtx: Context, device: IQDevice, watchApp: IQApp) {
        try {
            ciq.registerForAppEvents(device, watchApp) { d, a, messageData, status ->
                if (status == ConnectIQ.IQMessageStatus.SUCCESS && messageData != null) {
                    handleIncomingMessage(appCtx, d, a, messageData)
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun flushPendingColdAcks() {
        ioExecutor.execute {
            for ((_, tracked) in ackGate.takeAllColdAcks()) {
                val pending = tracked.payload
                if (pending.isBgOrigin) {
                    scheduleDoorbellAck(pending.device, pending.app, pending.ackSeq, pending.completion)
                } else {
                    sendAckNow(pending.device, pending.app, pending.ackSeq, pending.completion)
                }
            }
            glowCourier?.flush()
        }
    }

    private fun failPendingColdAcks() {
        ioExecutor.execute {
            glowCourier?.release()
            for ((_, tracked) in ackGate.takeAllColdAcks()) {
                tracked.payload.completion?.complete()
            }
        }
    }
}

internal const val GARMIN_SLAB_CONTACT_PERSIST_INTERVAL_MS = 30_000L

/** What the shared code can't make a clip of is kept, so giving up loses nothing. */
internal fun playableGarminRest(clip: ByteArray): GarminSlabSpool.Rest? = try {
    GarminRest.of(clip)?.let { GarminSlabSpool.Rest(it.skippedMs, it.lengthMs, it.leftOut, it.audio) }
} catch (e: Throwable) {
    PhoneDiagLog.appendRaw("kind=garmin action=rest_failed error=${e.javaClass.simpleName}")
    null
}

internal fun recordGarminRoutineSlabContact(
    contactStore: PhoneWatchContactStore,
    epochMs: Long,
    action: GarminSlabSpool.SlabAction,
    deviceId: Long,
    deviceName: String?,
) {
    contactStore.recordGarminContact(
        epochMs = epochMs,
        version = action.watchProtoVer,
        waitingSlabs = if (action.queueDrained) 0 else null,
        deviceId = deviceId,
        deviceName = deviceName,
        storageFull = if (action.queueDrained) false else null,
        minTimestampOnlyIntervalMs = GARMIN_SLAB_CONTACT_PERSIST_INTERVAL_MS,
    )
}
