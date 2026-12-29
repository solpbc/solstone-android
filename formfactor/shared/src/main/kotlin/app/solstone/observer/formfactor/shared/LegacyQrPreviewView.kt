// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.shared

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.Camera
import android.util.Log
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import app.solstone.core.pl.looksLikePairLink
import app.solstone.observer.harness.HarnessController
import com.google.zxing.BinaryBitmap
import com.google.zxing.MultiFormatReader
import com.google.zxing.NotFoundException
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer

@Suppress("DEPRECATION")
class LegacyQrPreviewView(
    context: Context,
    private val controller: HarnessController,
    threadLabel: String,
    private val onPairingCommitted: () -> Unit = {},
    private val onDecoded: ((String) -> Unit)? = null,
    private val status: (String) -> Unit,
) : SurfaceView(context), SurfaceHolder.Callback {
    private val threadName = "solstone-$threadLabel-qr"
    private val testWorkerLock = Any()
    private var testWorker: QrHandlerWorker? = null
    private var viewWidth = 0
    private var viewHeight = 0

    private class LegacySessionResources(
        val reader: MultiFormatReader,
    ) {
        @Volatile var camera: Camera? = null
        @Volatile var bufferWidth: Int = 0
        @Volatile var bufferHeight: Int = 0

        fun release() {
            val activeCamera = camera
            camera = null
            bufferWidth = 0
            bufferHeight = 0
            runCatching { activeCamera?.setPreviewCallback(null) }
            runCatching { activeCamera?.stopPreview() }
            runCatching { activeCamera?.release() }
        }
    }

    private val coordinator = QrPreviewSessionCoordinator<QrHandlerWorker, LegacySessionResources>(
        beginScanToken = controller::beginScanSessionToken,
        endScanToken = controller::endScanSession,
        isOnWorkerThread = { it.isCurrentThread() },
        postToWorker = { worker, runnable -> worker.handler.post(runnable) },
        postDelayedToWorker = { worker, delayMs, runnable -> worker.handler.postDelayed(runnable, delayMs) },
        releaseResources = { it.release() },
        quitWorker = { it.quitSafely() },
    )

    init {
        holder.addCallback(this)
    }

    @SuppressLint("MissingPermission")
    override fun surfaceCreated(holder: SurfaceHolder) {
        val session = try {
            coordinator.openSurfaceSession(
                createWorker = { QrHandlerWorker.start(threadName) },
                createResources = { LegacySessionResources(newQrCodeReader()) },
            )
        } catch (e: Exception) {
            reportCameraFailure(null, e.toString())
            return
        }
        if (session == null) {
            status(CAMERA_IN_USE_BY_THIS_APP)
            return
        }
        val posted = session.worker.handler.post {
            val proceeded = coordinator.awaitPriorReleaseAndRun(session) {
                try {
                    val opened = Camera.open()
                    val attached = coordinator.guardOpenedResource(
                        session = session,
                        resource = opened,
                        closeResource = { it.release() },
                        attachResource = { session.resources.camera = it },
                    )
                    if (!attached) return@awaitPriorReleaseAndRun
                    opened.setPreviewDisplay(holder)
                    val params = opened.parameters
                    params.previewFormat = ImageFormat.NV21
                    val size = params.previewSize
                    session.resources.bufferWidth = size.width
                    session.resources.bufferHeight = size.height
                    schedulePreviewTransform(session)
                    opened.parameters = params
                    opened.setPreviewCallback { data, cam ->
                        val width = session.resources.bufferWidth
                        val height = session.resources.bufferHeight
                        if (!coordinator.canDispatchLegacyFrame(
                                session = session,
                                cameraMatches = session.resources.camera === cam,
                                bufferWidth = width,
                                bufferHeight = height,
                            )
                        ) {
                            return@setPreviewCallback
                        }
                        if (session.decoding.get()) return@setPreviewCallback
                        val frame = data.copyOf()
                        coordinator.tryDispatchDecode(session) {
                            val text = decode(session.resources.reader, frame, width, height)
                            if (text != null) handleDecodedText(text, session)
                        }
                    }
                    opened.startPreview()
                    if (!session.isClosed()) {
                        report(session, SCANNER_LOOKING)
                    }
                } catch (e: Exception) {
                    if (!session.isClosed()) {
                        reportCameraFailure(session, e.toString())
                        coordinator.closeSession(session)
                    }
                }
            }
            if (!proceeded && !session.isClosed()) {
                reportCameraFailure(session, "prior camera release timed out")
                coordinator.closeSession(session)
            }
        }
        if (!posted && !session.isClosed()) {
            reportCameraFailure(session, "camera thread unavailable")
            coordinator.closeSession(session)
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        viewWidth = width
        viewHeight = height
        coordinator.currentOrNull()?.let { schedulePreviewTransform(it) }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        coordinator.closeCurrentSession()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        quitTestWorker()
    }

    fun submitDecodedTextForTest(rawText: String) {
        val worker = ensureTestWorker()
        worker.handler.post { handleDecodedText(rawText, session = null) }
    }

    private fun handleDecodedText(
        text: String,
        session: QrPreviewSession<QrHandlerWorker, LegacySessionResources>?,
    ) {
        if (session != null && session.isClosed()) return
        if (onDecoded != null) {
            onDecoded.invoke(text)
            return
        }
        if (looksLikePairLink(text)) {
            val outcome = controller.onScannedPairLinkClassified(text)
            report(session, pairStatusText(outcome))
            if (outcome.isSuccessfulPair()) {
                if (session != null) {
                    coordinator.closeSession(session)
                } else {
                    coordinator.closeCurrentSession()
                }
                post { onPairingCommitted() }
            }
        }
    }

    private fun ensureTestWorker(): QrHandlerWorker = synchronized(testWorkerLock) {
        testWorker?.takeIf { it.thread.isAlive } ?: QrHandlerWorker.start("$threadName-test").also {
            testWorker = it
        }
    }

    private fun quitTestWorker() {
        val worker = synchronized(testWorkerLock) {
            testWorker.also { testWorker = null }
        }
        worker?.quitSafely()
    }

    private fun schedulePreviewTransform(
        session: QrPreviewSession<QrHandlerWorker, LegacySessionResources>,
    ) {
        post {
            if (session.isClosed() || !coordinator.isCurrent(session)) return@post
            val bufferWidth = session.resources.bufferWidth
            val bufferHeight = session.resources.bufferHeight
            if (viewWidth <= 0 || viewHeight <= 0 || bufferWidth <= 0 || bufferHeight <= 0) return@post
            val transform = qrPreviewTransform(
                viewWidth = viewWidth,
                viewHeight = viewHeight,
                bufferWidth = bufferWidth,
                bufferHeight = bufferHeight,
                rotationDegrees = displayRotationDegrees(),
            )
            pivotX = transform.pivotX
            pivotY = transform.pivotY
            scaleX = transform.scaleX
            scaleY = transform.scaleY
        }
    }

    private fun displayRotationDegrees(): Int =
        when (display?.rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }

    private fun decode(reader: MultiFormatReader, data: ByteArray, width: Int, height: Int): String? =
        try {
            val source = PlanarYUVLuminanceSource(data, width, height, 0, 0, width, height, false)
            val bitmap = BinaryBitmap(HybridBinarizer(source))
            reader.decodeWithState(bitmap).text
        } catch (_: NotFoundException) {
            null
        } finally {
            reader.reset()
        }

    private fun reportCameraFailure(
        session: QrPreviewSession<QrHandlerWorker, LegacySessionResources>?,
        detail: String,
    ) {
        Log.w(TAG, "scanner camera failed: $detail")
        report(session, CAMERA_COULD_NOT_START)
    }

    private fun report(
        session: QrPreviewSession<QrHandlerWorker, LegacySessionResources>?,
        message: String,
    ) {
        val isLooking = message == SCANNER_LOOKING
        post {
            if (coordinator.shouldDeliverStatus(session, isLooking)) {
                status(message)
            }
        }
    }

    private companion object {
        const val TAG = "SolstoneQrScan"
    }
}
