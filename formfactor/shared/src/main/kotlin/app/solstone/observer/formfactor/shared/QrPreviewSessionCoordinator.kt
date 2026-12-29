// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.shared

import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import com.google.zxing.BarcodeFormat
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import java.util.Collections
import java.util.EnumMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal fun newQrCodeReader(): MultiFormatReader = MultiFormatReader().apply {
    val hints = EnumMap<DecodeHintType, Any>(DecodeHintType::class.java)
    hints[DecodeHintType.POSSIBLE_FORMATS] = Collections.singletonList(BarcodeFormat.QR_CODE)
    hints[DecodeHintType.TRY_HARDER] = true
    setHints(hints)
}

internal class QrHandlerWorker(
    val thread: HandlerThread,
    val handler: Handler,
) {
    fun isCurrentThread(): Boolean = Looper.myLooper() == handler.looper

    fun quitSafely() {
        thread.quitSafely()
    }

    companion object {
        fun start(threadName: String): QrHandlerWorker {
            val thread = HandlerThread(threadName).apply {
                isDaemon = true
                start()
            }
            return QrHandlerWorker(thread, Handler(thread.looper))
        }
    }
}

internal class QrPreviewSession<W : Any, R : Any>(
    val generation: Long,
    val scanToken: Long,
    val worker: W,
    val resources: R,
    internal val priorReleases: List<QrPreviewSession<W, R>>,
) {
    private val closedFlag = AtomicBoolean(false)
    private val releasedFlag = AtomicBoolean(false)
    private val openInFlightFlag = AtomicBoolean(false)
    private val openWatchdogArmed = AtomicBoolean(false)
    val decoding = AtomicBoolean(false)
    private val releaseDone = CountDownLatch(1)

    fun isClosed(): Boolean = closedFlag.get()

    fun isReleased(): Boolean = releasedFlag.get()

    internal fun markClosed() {
        closedFlag.set(true)
    }

    internal fun claimFinalRelease(): Boolean = releasedFlag.compareAndSet(false, true)

    internal fun beginOpen() {
        openInFlightFlag.set(true)
    }

    internal fun endOpen() {
        openInFlightFlag.set(false)
    }

    internal fun isOpenInFlight(): Boolean = openInFlightFlag.get()

    internal fun armOpenWatchdog(): Boolean = openWatchdogArmed.compareAndSet(false, true)

    internal fun markReleaseDone() {
        releaseDone.countDown()
    }

    internal fun awaitReleaseNanos(timeoutNs: Long): Boolean =
        releaseDone.await(timeoutNs.coerceAtLeast(0L), TimeUnit.NANOSECONDS)
}

/**
 * Thread-safe, generation-scoped lifecycle coordinator shared by [Camera2QrPreviewView]
 * and [LegacyQrPreviewView].
 *
 * Every surface attach creates an isolated [QrPreviewSession] with its own worker thread,
 * hardware resource box, and decode gate. The coordinator owns the active camera-lock scan token
 * across all overlapping unreleased sessions, releasing it strictly once after the last
 * unreleased session finishes hardware teardown and no open is in progress. Each new session
 * awaits every previously unreleased session before opening camera hardware, and an async camera
 * open in flight defers final worker/token release until [completeOpen] or a bounded watchdog.
 */
internal class QrPreviewSessionCoordinator<W : Any, R : Any>(
    private val beginScanToken: (replacingToken: Long?) -> Long?,
    private val endScanToken: (Long) -> Unit,
    private val isOnWorkerThread: (W) -> Boolean,
    private val postToWorker: (W, Runnable) -> Boolean,
    private val postDelayedToWorker: (W, Long, Runnable) -> Boolean,
    private val releaseResources: (R) -> Unit,
    private val quitWorker: (W) -> Unit,
    private val priorReleaseTimeoutMs: Long = DEFAULT_PRIOR_RELEASE_TIMEOUT_MS,
    private val openWatchdogTimeoutMs: Long = DEFAULT_OPEN_WATCHDOG_TIMEOUT_MS,
) {
    private val lock = Any()
    private var nextGeneration = 0L
    private var activeScanToken: Long? = null
    private var openingInProgress = 0
    private var current: QrPreviewSession<W, R>? = null
    private val unreleased = LinkedHashSet<QrPreviewSession<W, R>>()

    fun currentOrNull(): QrPreviewSession<W, R>? = synchronized(lock) { current }

    fun isCurrent(session: QrPreviewSession<W, R>): Boolean = synchronized(lock) { current === session }

    fun openSurfaceSession(
        createWorker: () -> W,
        createResources: (W) -> R,
    ): QrPreviewSession<W, R>? {
        val detachedPrevious: QrPreviewSession<W, R>?
        val priorToAwait: List<QrPreviewSession<W, R>>
        val token: Long?
        synchronized(lock) {
            detachedPrevious = current?.also { prev ->
                prev.markClosed()
                current = null
            }
            priorToAwait = unreleased.toList()
            val acquired = beginScanToken(activeScanToken)
            if (acquired != null) {
                activeScanToken = acquired
                openingInProgress += 1
            }
            token = acquired
        }
        if (detachedPrevious != null) {
            scheduleRelease(detachedPrevious)
        }
        if (token == null) return null

        var worker: W? = null
        val resources: R
        try {
            worker = createWorker()
            resources = createResources(worker)
        } catch (t: Throwable) {
            worker?.let { runCatching { quitWorker(it) } }
            synchronized(lock) {
                openingInProgress -= 1
                releaseScanTokenIfIdleLocked()
            }
            throw t
        }

        return synchronized(lock) {
            val created = QrPreviewSession(
                generation = ++nextGeneration,
                scanToken = token,
                worker = worker,
                resources = resources,
                priorReleases = priorToAwait,
            )
            unreleased += created
            current = created
            openingInProgress -= 1
            created
        }
    }

    fun beginOpen(session: QrPreviewSession<W, R>) {
        session.beginOpen()
    }

    fun completeOpen(session: QrPreviewSession<W, R>) {
        session.endOpen()
        if (session.isClosed()) {
            scheduleRelease(session)
        }
    }

    fun awaitPriorReleaseAndRun(
        session: QrPreviewSession<W, R>,
        timeoutMs: Long = priorReleaseTimeoutMs,
        openAction: () -> Unit,
    ): Boolean {
        if (session.isClosed()) return false
        val priors = session.priorReleases
        if (priors.isNotEmpty()) {
            val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(0L))
            for (prior in priors) {
                if (session.isClosed()) return false
                val remainingNs = deadlineNs - System.nanoTime()
                val settled = try {
                    prior.awaitReleaseNanos(remainingNs)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
                if (!settled || session.isClosed()) return false
            }
        }
        if (session.isClosed()) return false
        openAction()
        return true
    }

    fun closeCurrentSession() {
        val session = synchronized(lock) {
            current?.also { active ->
                active.markClosed()
                current = null
            }
        } ?: return
        scheduleRelease(session)
    }

    fun closeSession(session: QrPreviewSession<W, R>) {
        val shouldSchedule = synchronized(lock) {
            session.markClosed()
            if (current === session) {
                current = null
            }
            !session.isReleased() && session in unreleased
        }
        if (shouldSchedule) {
            scheduleRelease(session)
        }
    }

    fun tryDispatchDecode(
        session: QrPreviewSession<W, R>,
        task: () -> Unit,
    ): Boolean {
        if (session.isClosed()) return false
        if (!session.decoding.compareAndSet(false, true)) return false
        val posted = postToWorker(
            session.worker,
            Runnable {
                try {
                    if (!session.isClosed()) task()
                } finally {
                    session.decoding.set(false)
                }
            },
        )
        if (!posted) {
            session.decoding.set(false)
        }
        return posted
    }

    fun canDispatchLegacyFrame(
        session: QrPreviewSession<W, R>,
        cameraMatches: Boolean,
        bufferWidth: Int,
        bufferHeight: Int,
    ): Boolean = !session.isClosed() && cameraMatches && bufferWidth > 0 && bufferHeight > 0

    fun <T> guardOpenedResource(
        session: QrPreviewSession<W, R>,
        resource: T,
        closeResource: (T) -> Unit,
        attachResource: (T) -> Unit,
    ): Boolean {
        if (session.isClosed()) {
            runCatching { closeResource(resource) }
            return false
        }
        attachResource(resource)
        return true
    }

    fun shouldDeliverStatus(
        session: QrPreviewSession<W, R>?,
        isLookingMessage: Boolean,
    ): Boolean {
        if (session == null) return true
        if (isLookingMessage) {
            return !session.isClosed() && isCurrent(session)
        }
        val active = currentOrNull()
        return active == null || active === session
    }

    private fun scheduleRelease(session: QrPreviewSession<W, R>) {
        if (isOnWorkerThread(session.worker)) {
            runReleaseOnWorker(session, fromWatchdog = false)
        } else if (!postToWorker(session.worker, Runnable { runReleaseOnWorker(session, fromWatchdog = false) })) {
            finishReleaseNow(session)
        }
    }

    private fun runReleaseOnWorker(session: QrPreviewSession<W, R>, fromWatchdog: Boolean) {
        if (session.isReleased()) return
        if (!fromWatchdog && session.isOpenInFlight()) {
            if (session.armOpenWatchdog()) {
                runCatching { releaseResources(session.resources) }
                val armed = postDelayedToWorker(
                    session.worker,
                    openWatchdogTimeoutMs,
                    Runnable { runReleaseOnWorker(session, fromWatchdog = true) },
                )
                if (!armed) {
                    finishReleaseNow(session)
                }
            }
            return
        }
        finishReleaseNow(session)
    }

    private fun finishReleaseNow(session: QrPreviewSession<W, R>) {
        if (!session.claimFinalRelease()) return
        try {
            runCatching { releaseResources(session.resources) }
            runCatching { quitWorker(session.worker) }
        } finally {
            synchronized(lock) {
                unreleased.remove(session)
                releaseScanTokenIfIdleLocked()
            }
            session.markReleaseDone()
        }
    }

    private fun releaseScanTokenIfIdleLocked() {
        if (unreleased.isNotEmpty() || openingInProgress > 0) return
        val tokenToRelease = activeScanToken ?: return
        activeScanToken = null
        runCatching { endScanToken(tokenToRelease) }
    }

    companion object {
        const val DEFAULT_PRIOR_RELEASE_TIMEOUT_MS = 2_000L
        const val DEFAULT_OPEN_WATCHDOG_TIMEOUT_MS = 2_000L
    }
}
