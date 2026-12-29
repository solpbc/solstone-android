// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.fgs

import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import androidx.core.app.ServiceCompat
import app.solstone.core.model.ReasonCode
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class ScreenConsentToken(val resultCode: Int, val data: Intent, val generation: Long)

class ObserverForegroundService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private val heartbeat = object : Runnable {
        override fun run() {
            refreshHeartbeat()
            handler.postDelayed(this, HEARTBEAT_INTERVAL_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        runningInstance = this
        dispatchLifecycle("fgs phase=create")
        refreshHeartbeat()
        handler.post(heartbeat)
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        dispatchConfigurationChanged {
            ObserverNotification.ensureChannel(this)
            refreshOngoingNotification(this, needsAttention = false)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (startClosed()) {
            refuseClosedStart()
            return START_NOT_STICKY
        }
        val hook = rehydrator
        val widgetSourceId = widgetSourceId(intent)
        val isIntakeStart = intent?.getBooleanExtra(EXTRA_INTAKE_START, false) == true
        val permissions = AndroidPermissionStatusReader(this).read()
        val declared = declaredCaptureForegroundTypes ?: emptySet()
        val granted = linkedSetOf<CaptureForegroundType>().apply {
            if (permissions.microphoneGranted) add(CaptureForegroundType.MICROPHONE)
            if (permissions.locationGranted) add(CaptureForegroundType.LOCATION)
            if (permissions.cameraGranted) add(CaptureForegroundType.CAMERA)
        }

        val consentGen = if (intent != null && intent.hasExtra(EXTRA_SCREEN_CONSENT)) {
            intent.getLongExtra(EXTRA_SCREEN_CONSENT, -1L)
        } else null
        val heldToken = screenConsentToken
        val isConsentHandoff = consentGen != null && heldToken != null && consentGen == heldToken.generation

        var screenPromotedThisStart = false
        var screenRunning = false
        if (isConsentHandoff) {
            val storageOk = screenStorageOkCheck?.invoke() ?: true
            if (!storageOk) {
                clearScreenConsent()
                sessionPromotable.set(false)
                onScreenStorageBlocked?.invoke()
            } else {
                screenPromotedThisStart = true
                sessionPromotable.set(true)
            }
        }
        val promotable = isSessionPromotable()

        val wishRead = resolveCaptureWishRead()
        val wishAware = wishRead != null || widgetSourceId != null || promotable
        try {
            val liveHeldTypes = heldCaptureForegroundTypes
            if (wishRead is CaptureWishRead.Unreadable) {
                if (liveHeldTypes != null) {
                    dispatchStartRefused(widgetSourceId, isIntakeStart, ReasonCode.WISH_STORE_UNREADABLE)
                    return leaveForegroundAndStop()
                }
                refuseUnreadableStart()
                dispatchStartRefused(widgetSourceId, isIntakeStart, ReasonCode.WISH_STORE_UNREADABLE)
                postAttentionNotification(this)
                return START_NOT_STICKY
            }
            val rawWished = (wishRead as? CaptureWishRead.Readable)?.types
            val baseWished = if (widgetSourceId != null && rawWished != null) {
                captureForegroundTypeForSourceId(widgetSourceId)?.let { rawWished + it } ?: rawWished
            } else {
                rawWished
            }
            val wished = if (promotable) {
                if (baseWished != null) baseWished + CaptureForegroundType.MEDIA_PROJECTION
                else setOf(CaptureForegroundType.MEDIA_PROJECTION)
            } else {
                baseWished
            }
            val targetTypes = if (wishAware) {
                val effectivePlan = effectiveCapturePlan(
                    microphoneGranted = permissions.microphoneGranted,
                    cameraGranted = permissions.cameraGranted,
                    locationGranted = permissions.locationGranted,
                    declared = declared,
                    wishedOn = wished,
                    liveHeld = liveHeldTypes,
                    mediaProjectionPromotable = promotable,
                )
                if (effectivePlan.types.isEmpty()) {
                    val stopAction = emptyPlanStopAction(liveHeldTypes)
                    if (stopAction.briefForegroundBeforeStop) {
                        refuseClosedStart()
                    } else {
                        removeForegroundNotification()
                        stopSelf()
                    }
                    // Only now, because these can set the whole app up, and Android waits for the entry above.
                    // With nothing wanted that needs this service, no one refused: the rest goes on without it.
                    if (isIntakeStart && wished?.isEmpty() == true) intakeStartHandler?.onIntakeStartedWithoutObserver()
                    else dispatchStartRefused(widgetSourceId, isIntakeStart, ReasonCode.PERMISSION_REVOKED)
                    return if (stopAction.restartSticky) START_STICKY else START_NOT_STICKY
                }
                effectivePlan.types
            } else {
                liveHeldTypes ?: satisfiableCaptureForegroundTypes(
                    microphoneGranted = permissions.microphoneGranted,
                    cameraGranted = permissions.cameraGranted,
                    locationGranted = permissions.locationGranted,
                    declared = declared,
                    mediaProjectionPromotable = promotable,
                )
            }

            val startAction = resolveStartForegroundAction(
                wishAware = wishAware,
                alreadyInForeground = liveHeldTypes != null,
            )
            val plan = when (startAction) {
                StartForegroundAction.UPDATE_RUNNING_MASK -> {
                    if (targetTypes != liveHeldTypes &&
                        narrowRunningMask(targetTypes) !is MaskNarrowResult.Applied
                    ) {
                        return leaveForegroundAndStop()
                    }
                    onStartCommandPlan(hasIntent = intent != null, hasRehydrator = hook != null, subsetEmpty = false)
                }
                StartForegroundAction.KEEP_RUNNING ->
                    onStartCommandPlan(hasIntent = intent != null, hasRehydrator = hook != null, subsetEmpty = false)
                StartForegroundAction.ENTER_FRESH -> {
                    dispatchLifecycle(typesDiagLine(granted = granted, declared = declared, subset = targetTypes))
                    val entryPlan = onStartCommandPlan(
                        hasIntent = intent != null,
                        hasRehydrator = hook != null,
                        subsetEmpty = targetTypes.isEmpty(),
                    )
                    if (!entryPlan.enterForeground) {
                        failForegroundStart("EmptyCaptureForegroundSubset", ReasonCode.PERMISSION_REVOKED, widgetSourceId, isIntakeStart)
                        return START_NOT_STICKY
                    }
                    if (!enterForeground(targetTypes, entryPlan.initialNeedsAttention, widgetSourceId, isIntakeStart)) {
                        return START_NOT_STICKY
                    }
                    entryPlan
                }
            }

            if (screenPromotedThisStart && heldToken != null) {
                screenRunning = startScreenSession(heldToken)
                if (!screenRunning) {
                    if (!carriesOnWithoutScreen(targetTypes, ::narrowRunningMask)) return leaveForegroundAndStop()
                } else {
                    onScreenSessionStarted?.invoke()
                }
            }

            if (startAction.refreshOngoing) {
                refreshOngoingNotification(this, needsAttention = plan.initialNeedsAttention)
            }
            return finishStartCommand(plan, hook, intent, flags, startId, widgetSourceId, isIntakeStart)
        } finally {
            if (isConsentHandoff) {
                clearScreenConsent()
            }
            // The owner's yes was for this start. If the screen isn't running at its end, no later start may use it.
            if (screenPromotedThisStart && !screenRunning) sessionPromotable.set(false)
        }
    }

    private fun enterForeground(
        subset: Set<CaptureForegroundType>,
        initialNeedsAttention: Boolean,
        widgetSourceId: String?,
        isIntakeStart: Boolean,
    ): Boolean = try {
        ServiceCompat.startForeground(
            this,
            ObserverNotification.SERVICE_NOTIFICATION_ID,
            ObserverNotification.ongoing(
                this,
                needsAttention = initialNeedsAttention,
                decorate = true,
                requestPromotion = true,
                initialForegroundEntry = true,
            ),
            captureForegroundTypeMask(subset),
        )
        heldCaptureForegroundTypes = subset
        dispatchForegroundChanged(true)
        true
    } catch (e: SecurityException) {
        failForegroundStart(e.javaClass.simpleName, ReasonCode.PERMISSION_REVOKED, widgetSourceId, isIntakeStart)
    } catch (e: IllegalArgumentException) {
        failForegroundStart(e.javaClass.simpleName, ReasonCode.PERMISSION_REVOKED, widgetSourceId, isIntakeStart)
    } catch (e: RuntimeException) {
        val name = e.javaClass.simpleName
        failForegroundStart(name, widgetRefusalReasonForStartException(name), widgetSourceId, isIntakeStart)
    }

    private fun failForegroundStart(
        exceptionName: String,
        reason: ReasonCode,
        widgetSourceId: String?,
        isIntakeStart: Boolean,
    ): Boolean {
        handleStartFailure(this, exceptionName)
        dispatchStartRefused(widgetSourceId, isIntakeStart, reason)
        stopSelf()
        return false
    }

    private fun finishStartCommand(
        plan: ObserverStartCommandPlan,
        hook: ObserverServiceRehydrator?,
        intent: Intent?,
        flags: Int,
        startId: Int,
        widgetSourceId: String?,
        isIntakeStart: Boolean,
    ): Int {
        if (!plan.stopSelf) {
            cancelAttentionNotification(this)
        }
        dispatchLifecycle("fgs phase=start startId=$startId flags=$flags intent=${intent != null}")
        refreshHeartbeat()
        if (plan.dispatchRehydrate) {
            dispatchRehydrate(hook)
        }
        dispatchStartAccepted(widgetSourceId, isIntakeStart)
        if (plan.postAttentionOn102) {
            postAttentionNotification(this)
        }
        if (plan.stopSelf) {
            removeForegroundNotification()
            stopSelf()
        }
        return if (plan.restartSticky) START_STICKY else START_NOT_STICKY
    }

    private fun startScreenSession(token: ScreenConsentToken): Boolean {
        val running = try {
            screenSessionStarter?.startSession(this, token) ?: false
        } catch (_: Throwable) {
            false
        }
        if (!running) {
            screenSessionStopper?.invoke()
            sessionPromotable.set(false)
        }
        return running
    }

    private fun leaveForegroundAndStop(): Int {
        removeForegroundNotification()
        stopSelf()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        dispatchLifecycle("fgs phase=destroy")
        runningInstance = null
        heldCaptureForegroundTypes = null
        sessionPromotable.set(false)
        screenSessionStopper?.invoke()
        clearScreenConsent()
        // ⚠ stopService is asynchronous. A refresh that ran on this thread between the stop and
        // now passed its check and posted 101; if that post reaches the system after it has
        // cancelled the foreground notification, 101 comes back unowned and says the observer is
        // on after it stopped. This cancel is ordered after any such post, and nothing can post
        // 101 once the field above is null.
        getSystemService(NotificationManager::class.java)?.cancel(ObserverNotification.SERVICE_NOTIFICATION_ID)
        handler.removeCallbacks(heartbeat)
        invalidateHeartbeat()
        dispatchForegroundChanged(false)
        onDestroyCallback?.invoke()
        super.onDestroy()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        dispatchLifecycle("fgs phase=task-removed")
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun refreshHeartbeat() {
        lastBeatNanos.set(System.nanoTime())
    }

    companion object {

        fun interface ScreenSessionStarter {
            fun startSession(service: ObserverForegroundService, token: ScreenConsentToken): Boolean
        }

        @Volatile var screenConsentToken: ScreenConsentToken? = null
        val sessionPromotable = AtomicBoolean(false)
        fun isSessionPromotable(): Boolean = sessionPromotable.get()
        @Volatile var isScreenSessionLive: () -> Boolean = { false }
        @Volatile var screenStorageOkCheck: (() -> Boolean)? = null
        @Volatile var onScreenStorageBlocked: (() -> Unit)? = null
        @Volatile var onScreenSessionStarted: (() -> Unit)? = null
        @Volatile var onScreenSessionEnded: (() -> Unit)? = null
        @Volatile var screenSessionStarter: ScreenSessionStarter? = null
        @Volatile var screenSessionStopper: (() -> Unit)? = null

        fun offerScreenConsent(token: ScreenConsentToken) {
            screenConsentToken = token
        }

        fun clearScreenConsent() {
            screenConsentToken = null
        }

        private const val HEARTBEAT_INTERVAL_MS = 5_000L
        private const val START_GRACE_NANOS = 5_000_000_000L
        private const val ATTENTION_CONTENT_REQUEST_CODE = 102
        private val lastBeatNanos = AtomicLong(0L)
        private val lastStartRequestedNanos = AtomicLong(0L)

        @Volatile internal var runningInstance: ObserverForegroundService? = null
        @Volatile var declaredCaptureForegroundTypes: Set<CaptureForegroundType>? = null
        // Every assignment follows a foreground entry that posted the notification itself, or the
        // end of one that cancelled it, so the next refresh posts whatever it has.
        @Volatile var heldCaptureForegroundTypes: Set<CaptureForegroundType>? = null
            set(value) {
                field = value
                shownNotifications.forget(ObserverNotification.SERVICE_NOTIFICATION_ID)
            }
        private val shownNotifications = NotificationPostGate()
        private val inactiveNotificationPresence = InactiveNotificationPresenceGate()

        internal fun noteBootNotificationPosted() {
            inactiveNotificationPresence.markPossiblyPresent()
        }
        @Volatile var captureWishRead: (() -> CaptureWishRead)? = null
        @Volatile var captureWishTypes: (() -> Set<CaptureForegroundType>?)? = null
        @Volatile var rehydrator: ObserverServiceRehydrator? = null
        @Volatile var widgetStartHandler: ObserverWidgetStartHandler? = null
        @Volatile var lifecycleDiag: ((String) -> Unit)? = null
        @Volatile var onDestroyCallback: (() -> Unit)? = null
        @Volatile var onForegroundChanged: ((Boolean) -> Unit)? = null
        @Volatile var onConfigurationChangedHandler: (() -> Unit)? = null

        internal fun dispatchConfigurationChanged(defaultRefresh: () -> Unit) {
            val handler = onConfigurationChangedHandler
            if (handler != null) {
                handler()
            } else {
                defaultRefresh()
            }
        }
        /** The app's hold on capture: while it reads true, every start is refused. */
        @Volatile var startClosed: () -> Boolean = { false }

        fun narrowRunningMask(types: Set<CaptureForegroundType>): MaskNarrowResult {
            val instance = runningInstance
            val result = classifyMaskNarrow(serviceReachable = instance != null) {
                val target = requireNotNull(instance)
                ServiceCompat.startForeground(
                    target,
                    ObserverNotification.SERVICE_NOTIFICATION_ID,
                    ObserverNotification.ongoing(
                        target,
                        needsAttention = false,
                        decorate = true,
                        requestPromotion = true,
                        initialForegroundEntry = false,
                    ),
                    captureForegroundTypeMask(types),
                )
            }
            if (result is MaskNarrowResult.Applied) {
                heldCaptureForegroundTypes = types
                dispatchForegroundChanged(true)
            }
            return result
        }

        const val EXTRA_SCREEN_CONSENT = "app.solstone.platform.fgs.extra.SCREEN_CONSENT"

        fun refreshRunningCaptureTypes(context: Context) {
            if (heldCaptureForegroundTypes == null) return
            context.startService(Intent(context, ObserverForegroundService::class.java))
        }

        fun dispatchRehydrate(hook: ObserverServiceRehydrator?) {
            hook?.onForegroundServiceStarted()
        }

        fun dispatchWidgetStartAccepted(sourceId: String) {
            widgetStartHandler?.onForegroundServiceStarted(sourceId)
        }

        fun dispatchWidgetStartRefused(sourceId: String, reason: ReasonCode) {
            widgetStartHandler?.onForegroundServiceStartRefused(sourceId, reason)
        }

        /** A widget start names its source. The notification's start names none and stands for all of them. */
        fun dispatchStartAccepted(widgetSourceId: String?, isIntakeStart: Boolean) {
            if (widgetSourceId != null) dispatchWidgetStartAccepted(widgetSourceId)
            else if (isIntakeStart) intakeStartHandler?.onIntakeStarted()
        }

        fun dispatchStartRefused(widgetSourceId: String?, isIntakeStart: Boolean, reason: ReasonCode) {
            if (widgetSourceId != null) dispatchWidgetStartRefused(widgetSourceId, reason)
            else if (isIntakeStart) intakeStartHandler?.onIntakeStartRefused(reason)
        }

        fun dispatchLifecycle(line: String) {
            lifecycleDiag?.invoke(line)
        }

        fun startFromVisibleContext(context: Context) {
            markStartRequested()
            val intent = Intent(context, ObserverForegroundService::class.java)
            try {
                if (Build.VERSION.SDK_INT >= 26) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (e: SecurityException) {
                handleStartFailure(context, e.javaClass.simpleName)
            } catch (e: IllegalArgumentException) {
                handleStartFailure(context, e.javaClass.simpleName)
            } catch (e: RuntimeException) {
                handleStartFailure(context, e.javaClass.simpleName)
            }
        }

        fun widgetStartIntent(context: Context, sourceId: String): Intent =
            Intent(context, ObserverForegroundService::class.java)
                .putExtra(EXTRA_WIDGET_SOURCE_ID, sourceId)

        fun stop(context: Context) {
            invalidateHeartbeat()
            context.stopService(Intent(context, ObserverForegroundService::class.java))
        }

        fun lastHeartbeatNanos(): Long? =
            lastBeatNanos.get().takeIf { it > 0L }

        /**
         * Whether intake has ever been started in this process — a start was requested, or a beat
         * was recorded.
         *
         * ⚠ [isHeartbeatFresh] is false both for a service that beat and went silent and for one
         * that was never asked to start, and only the first is a fault. Reading the two atomics
         * for presence rather than age is what tells them apart.
         */
        fun isStartObserved(): Boolean =
            lastBeatNanos.get() > 0L || lastStartRequestedNanos.get() > 0L

        fun isHeartbeatFresh(
            nowNanos: Long = System.nanoTime(),
            staleAfterNanos: Long = 15_000_000_000L,
            startGraceNanos: Long = START_GRACE_NANOS,
        ): Boolean =
            HeartbeatMonitor.isFresh(
                nowNanos,
                lastHeartbeatNanos(),
                lastStartRequestedNanos.get().takeIf { it > 0L },
                staleAfterNanos,
                startGraceNanos,
            )

        internal fun markStartRequested(nowNanos: Long = System.nanoTime()) {
            lastStartRequestedNanos.set(nowNanos)
        }

        private fun invalidateHeartbeat() {
            lastBeatNanos.set(0L)
        }

        private fun captureForegroundTypeMask(types: Set<CaptureForegroundType>): Int {
            var mask = 0
            if (CaptureForegroundType.MICROPHONE in types) {
                mask = mask or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
            if (CaptureForegroundType.LOCATION in types) {
                mask = mask or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            }
            if (CaptureForegroundType.CAMERA in types) {
                mask = mask or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            }
            if (CaptureForegroundType.MEDIA_PROJECTION in types) {
                if (Build.VERSION.SDK_INT >= 29) {
                    mask = mask or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                }
            }
            return mask
        }

        const val EXTRA_INTAKE_START = "app.solstone.platform.fgs.extra.INTAKE_START"

        fun intakeStartIntent(context: Context): Intent =
            Intent(context, ObserverForegroundService::class.java).putExtra(EXTRA_INTAKE_START, true)

        @Volatile
        var intakeStartHandler: ObserverIntakeStartHandler? = null

        private fun dispatchForegroundChanged(live: Boolean) {
            runCatching { onForegroundChanged?.invoke(live) }.onFailure {
                dispatchLifecycle("fgs notification refresh failed=${it.javaClass.simpleName}")
            }
        }

        private fun onNotificationThread(action: () -> Unit) {
            if (Looper.myLooper() == Looper.getMainLooper()) action()
            else Handler(Looper.getMainLooper()).post { action() }
        }

        fun refreshOngoingNotification(context: Context, needsAttention: Boolean) = onNotificationThread {
            // The check and notify share the service lifecycle's main thread. A queued
            // refresh cannot pass the check, race onDestroy, then resurrect notification 101.
            if (heldCaptureForegroundTypes == null || !ObserverNotification.notificationsPermitted(context)) {
                return@onNotificationThread
            }
            val manager = context.getSystemService(NotificationManager::class.java) ?: return@onNotificationThread
            val notification = ObserverNotification.ongoing(context, needsAttention = needsAttention, decorate = true, requestPromotion = true)
            val shown = ObserverNotification.shownContent(notification)
            val now = SystemClock.elapsedRealtime()
            if (!shownNotifications.shouldPost(ObserverNotification.SERVICE_NOTIFICATION_ID, shown, now)) return@onNotificationThread
            manager.notify(ObserverNotification.SERVICE_NOTIFICATION_ID, notification)
            shownNotifications.posted(ObserverNotification.SERVICE_NOTIFICATION_ID, shown, now)
            manager.cancel(ObserverNotification.BOOT_NOTIFICATION_ID)
            shownNotifications.forget(ObserverNotification.BOOT_NOTIFICATION_ID)
            inactiveNotificationPresence.markCancelled()
        }

        fun postAttentionNotification(context: Context) = postInactiveNotification(context, stopped = false)

        fun refreshInactiveNotification(context: Context, stopped: Boolean) =
            postInactiveNotification(context, stopped, onlyIfPresent = true, unlessShown = true)

        /** The attention or stopped notification as a status refresh: posts only what it doesn't already show. */
        fun refreshAttentionNotification(context: Context, stopped: Boolean) =
            postInactiveNotification(context, stopped, unlessShown = true)

        private fun postInactiveNotification(
            context: Context,
            stopped: Boolean,
            onlyIfPresent: Boolean = false,
            unlessShown: Boolean = false,
        ) {
            if (onlyIfPresent) {
                if (!inactiveNotificationPresence.shouldCheck()) return
            } else {
                inactiveNotificationPresence.markPossiblyPresent()
            }
            onNotificationThread {
                if (heldCaptureForegroundTypes != null || !ObserverNotification.notificationsPermitted(context)) {
                    return@onNotificationThread
                }
                val manager = context.getSystemService(NotificationManager::class.java) ?: return@onNotificationThread
                if (onlyIfPresent) {
                    val observedGen = inactiveNotificationPresence.snapshotGeneration()
                    if (manager.activeNotifications.none { it.id == ObserverNotification.BOOT_NOTIFICATION_ID }) {
                        inactiveNotificationPresence.markAbsent(observedGen)
                        return@onNotificationThread
                    }
                } else {
                    // Re-assert presence on the main notification thread in FIFO order so an
                    // earlier queued absence check or cancel cannot leave the gate stuck false
                    // after this post runs.
                    inactiveNotificationPresence.markPossiblyPresent()
                }
                val notification = ObserverNotification.ongoing(
                    context,
                    needsAttention = !stopped,
                    stopped = stopped,
                    decorate = true,
                    includeStopAction = false,
                    contentIntent = launchPendingIntent(context),
                )
                val shown = ObserverNotification.shownContent(notification)
                val now = SystemClock.elapsedRealtime()
                if (unlessShown && !shownNotifications.shouldPost(ObserverNotification.BOOT_NOTIFICATION_ID, shown, now)) {
                    return@onNotificationThread
                }
                manager.notify(ObserverNotification.BOOT_NOTIFICATION_ID, notification)
                shownNotifications.posted(ObserverNotification.BOOT_NOTIFICATION_ID, shown, now)
            }
        }

        fun cancelAttentionNotification(context: Context) = onNotificationThread {
            context.getSystemService(NotificationManager::class.java)?.cancel(ObserverNotification.BOOT_NOTIFICATION_ID)
            shownNotifications.forget(ObserverNotification.BOOT_NOTIFICATION_ID)
            inactiveNotificationPresence.markCancelled()
        }

        private fun handleStartFailure(context: Context, exceptionClassName: String) {
            dispatchLifecycle(startFailureDiagLine(exceptionClassName))
            postAttentionNotification(context)
        }

        private fun launchPendingIntent(context: Context): PendingIntent? {
            val launch = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return null
            return PendingIntent.getActivity(context, ATTENTION_CONTENT_REQUEST_CODE, launch, pendingIntentFlags())
        }

        private fun pendingIntentFlags(): Int =
            PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0

        private fun widgetSourceId(intent: Intent?): String? =
            intent?.getStringExtra(EXTRA_WIDGET_SOURCE_ID)?.takeIf(String::isNotBlank)

        const val EXTRA_WIDGET_SOURCE_ID = "app.solstone.platform.fgs.extra.WIDGET_SOURCE_ID"
    }

    private fun resolveCaptureWishRead(): CaptureWishRead? {
        captureWishRead?.let { return it.invoke() }
        val legacy = captureWishTypes ?: return null
        return legacy.invoke()?.let(CaptureWishRead::Readable)
    }

    /**
     * Refuses a cold start when saved switches are unreadable without claiming capture types.
     * Enters foreground briefly (shortService on API 34+, untyped mask 0 on API 26-33) so
     * `startForegroundService` callers never hit `ForegroundServiceDidNotStartInTimeException`.
     */
    private fun refuseUnreadableStart() {
        val entered = when (unreadableStartForegroundMode(Build.VERSION.SDK_INT)) {
            UnreadableStartForegroundMode.SHORT_SERVICE -> runCatching {
                ServiceCompat.startForeground(
                    this,
                    ObserverNotification.SERVICE_NOTIFICATION_ID,
                    ObserverNotification.ongoing(this, stopped = true),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE,
                )
            }.isSuccess
            UnreadableStartForegroundMode.UNTYPED -> runCatching {
                ServiceCompat.startForeground(
                    this,
                    ObserverNotification.SERVICE_NOTIFICATION_ID,
                    ObserverNotification.ongoing(this, stopped = true),
                    0,
                )
            }.isSuccess
        }
        if (!entered) {
            refuseClosedStart()
            return
        }
        removeForegroundNotification()
        stopSelf()
    }

    /**
     * The app holds all capture, so this start ends here and asks for no restart. ⚠ A start made
     * through `startForegroundService` (the widget, the notification) obliges the service to enter
     * the foreground once, or the system ends the process. It enters with the off notification and
     * leaves before returning: no source is started, and nothing is captured.
     */
    private fun refuseClosedStart() {
        if (heldCaptureForegroundTypes == null) {
            val permissions = AndroidPermissionStatusReader(this).read()
            val types = satisfiableCaptureForegroundTypes(
                microphoneGranted = permissions.microphoneGranted,
                cameraGranted = permissions.cameraGranted,
                locationGranted = permissions.locationGranted,
                declared = declaredCaptureForegroundTypes ?: emptySet(),
            )
            // With no permission held, Android 14 and later let in only a type that needs none.
            val mask = when {
                types.isNotEmpty() -> captureForegroundTypeMask(types)
                Build.VERSION.SDK_INT >= 34 -> ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE
                else -> 0
            }
            runCatching {
                ServiceCompat.startForeground(
                    this,
                    ObserverNotification.SERVICE_NOTIFICATION_ID,
                    ObserverNotification.ongoing(this, stopped = true),
                    mask,
                )
            }
        }
        removeForegroundNotification()
        stopSelf()
    }

    private fun removeForegroundNotification() {
        if (Build.VERSION.SDK_INT >= 24) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    fun interface ObserverServiceRehydrator {
        fun onForegroundServiceStarted()
    }

    interface ObserverIntakeStartHandler {
        fun onIntakeStarted()
        /** Nothing that is on needs the observer, so it isn't started. */
        fun onIntakeStartedWithoutObserver()
        fun onIntakeStartRefused(reason: ReasonCode)
    }

    interface ObserverWidgetStartHandler {
        fun onForegroundServiceStarted(sourceId: String)
        fun onForegroundServiceStartRefused(sourceId: String, reason: ReasonCode)
    }
}
