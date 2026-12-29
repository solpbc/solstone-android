// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.shared

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.media.Image
import android.media.ImageReader
import android.util.Log
import android.util.Size
import android.view.Surface
import android.view.TextureView
import app.solstone.core.pl.looksLikePairLink
import app.solstone.observer.harness.HarnessController
import com.google.zxing.BinaryBitmap
import com.google.zxing.MultiFormatReader
import com.google.zxing.NotFoundException
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer

class Camera2QrPreviewView(
    context: Context,
    private val controller: HarnessController,
    threadLabel: String,
    private val onDecoded: ((String) -> Unit)? = null,
    private val status: (String) -> Unit,
) : TextureView(context), TextureView.SurfaceTextureListener {
    private val threadName = "solstone-$threadLabel-qr"
    private val testWorkerLock = Any()
    private var testWorker: QrHandlerWorker? = null

    private class Camera2SessionResources(
        val reader: MultiFormatReader,
    ) {
        @Volatile var camera: CameraDevice? = null
        @Volatile var captureSession: CameraCaptureSession? = null
        @Volatile var imageReader: ImageReader? = null
        @Volatile var previewSurface: Surface? = null
        @Volatile var bufferWidth: Int = 0
        @Volatile var bufferHeight: Int = 0

        fun release() {
            val activeSession = captureSession
            captureSession = null
            runCatching { activeSession?.stopRepeating() }
            runCatching { activeSession?.close() }
            val activeCamera = camera
            camera = null
            runCatching { activeCamera?.close() }
            val activeReader = imageReader
            imageReader = null
            runCatching { activeReader?.close() }
            bufferWidth = 0
            bufferHeight = 0
            val activeSurface = previewSurface
            previewSurface = null
            runCatching { activeSurface?.release() }
        }
    }

    private val coordinator = QrPreviewSessionCoordinator<QrHandlerWorker, Camera2SessionResources>(
        beginScanToken = controller::beginScanSessionToken,
        endScanToken = controller::endScanSession,
        isOnWorkerThread = { it.isCurrentThread() },
        postToWorker = { worker, runnable -> worker.handler.post(runnable) },
        postDelayedToWorker = { worker, delayMs, runnable -> worker.handler.postDelayed(runnable, delayMs) },
        releaseResources = { it.release() },
        quitWorker = { it.quitSafely() },
    )

    init {
        surfaceTextureListener = this
    }

    @SuppressLint("MissingPermission")
    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
        val session = try {
            coordinator.openSurfaceSession(
                createWorker = { QrHandlerWorker.start(threadName) },
                createResources = { Camera2SessionResources(newQrCodeReader()) },
            )
        } catch (e: Exception) {
            reportCameraFailure(null, e.toString())
            return
        }
        if (session == null) {
            status(CAMERA_IN_USE_BY_THIS_APP)
            return
        }
        try {
            val manager = context.getSystemService(CameraManager::class.java)
            val cameraId = manager?.let { chooseCameraId(it) }
            if (manager == null || cameraId == null) {
                reportCameraFailure(session, "unavailable")
                coordinator.closeSession(session)
                return
            }
            val size = chooseYuvSize(manager, cameraId) ?: Size(width.coerceAtLeast(1), height.coerceAtLeast(1))
            session.resources.bufferWidth = size.width
            session.resources.bufferHeight = size.height
            surface.setDefaultBufferSize(size.width, size.height)
            applyPreviewTransform(session, width, height)
            session.resources.previewSurface = Surface(surface)
            session.resources.imageReader = ImageReader.newInstance(
                size.width,
                size.height,
                ImageFormat.YUV_420_888,
                MAX_IMAGES,
            ).also { reader ->
                reader.setOnImageAvailableListener({ available -> onImageAvailable(session, available) }, session.worker.handler)
            }
            val stateCallback = object : CameraDevice.StateCallback() {
                override fun onOpened(opened: CameraDevice) {
                    val attached = coordinator.guardOpenedResource(
                        session = session,
                        resource = opened,
                        closeResource = { it.close() },
                        attachResource = { session.resources.camera = it },
                    )
                    coordinator.completeOpen(session)
                    if (!attached) return
                    createSession(session, opened)
                }

                override fun onDisconnected(disconnected: CameraDevice) {
                    runCatching { disconnected.close() }
                    if (session.resources.camera === disconnected) {
                        session.resources.camera = null
                    }
                    coordinator.completeOpen(session)
                    if (!session.isClosed()) {
                        reportCameraFailure(session, "disconnected")
                        coordinator.closeSession(session)
                    }
                }

                override fun onError(errorDevice: CameraDevice, error: Int) {
                    runCatching { errorDevice.close() }
                    if (session.resources.camera === errorDevice) {
                        session.resources.camera = null
                    }
                    coordinator.completeOpen(session)
                    if (!session.isClosed()) {
                        reportCameraFailure(session, "device error $error")
                        coordinator.closeSession(session)
                    }
                }
            }
            val posted = session.worker.handler.post {
                val proceeded = coordinator.awaitPriorReleaseAndRun(session) {
                    try {
                        coordinator.beginOpen(session)
                        manager.openCamera(cameraId, stateCallback, session.worker.handler)
                        if (!session.isClosed()) {
                            report(session, SCANNER_LOOKING)
                        }
                    } catch (e: Exception) {
                        coordinator.completeOpen(session)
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
        } catch (e: Exception) {
            if (!session.isClosed()) {
                reportCameraFailure(session, e.toString())
                coordinator.closeSession(session)
            }
        }
    }

    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
        coordinator.currentOrNull()?.let { session ->
            applyPreviewTransform(session, width, height)
        }
    }

    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        coordinator.closeCurrentSession()
        return true
    }

    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        quitTestWorker()
    }

    private fun applyPreviewTransform(
        session: QrPreviewSession<QrHandlerWorker, Camera2SessionResources>,
        viewWidth: Int,
        viewHeight: Int,
    ) {
        val transform = qrPreviewTransform(
            viewWidth = viewWidth,
            viewHeight = viewHeight,
            bufferWidth = session.resources.bufferWidth,
            bufferHeight = session.resources.bufferHeight,
            rotationDegrees = displayRotationDegrees(),
        )
        setTransform(
            Matrix().apply {
                setScale(transform.scaleX, transform.scaleY, transform.pivotX, transform.pivotY)
            },
        )
    }

    private fun displayRotationDegrees(): Int =
        when (display?.rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }

    @Suppress("DEPRECATION")
    private fun createSession(
        session: QrPreviewSession<QrHandlerWorker, Camera2SessionResources>,
        opened: CameraDevice,
    ) {
        if (session.isClosed()) return
        val preview = session.resources.previewSurface ?: return
        val analysis = session.resources.imageReader?.surface ?: return
        try {
            opened.createCaptureSession(
                listOf(preview, analysis),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(configured: CameraCaptureSession) {
                        val attached = coordinator.guardOpenedResource(
                            session = session,
                            resource = configured,
                            closeResource = { it.close() },
                            attachResource = { session.resources.captureSession = it },
                        )
                        if (!attached) return
                        try {
                            val request = opened.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                                .apply {
                                    addTarget(preview)
                                    addTarget(analysis)
                                }
                                .build()
                            configured.setRepeatingRequest(request, null, session.worker.handler)
                        } catch (e: Exception) {
                            if (!session.isClosed()) {
                                reportCameraFailure(session, e.toString())
                                coordinator.closeSession(session)
                            }
                        }
                    }

                    override fun onConfigureFailed(failedSession: CameraCaptureSession) {
                        runCatching { failedSession.close() }
                        if (!session.isClosed()) {
                            reportCameraFailure(session, "session configure failed")
                            coordinator.closeSession(session)
                        }
                    }
                },
                session.worker.handler,
            )
        } catch (e: Exception) {
            if (!session.isClosed()) {
                reportCameraFailure(session, e.toString())
                coordinator.closeSession(session)
            }
        }
    }

    private fun onImageAvailable(
        session: QrPreviewSession<QrHandlerWorker, Camera2SessionResources>,
        reader: ImageReader,
    ) {
        if (session.isClosed()) return
        val image = reader.acquireLatestImage() ?: return
        image.use { current ->
            if (!session.decoding.compareAndSet(false, true)) return
            try {
                if (session.isClosed()) return
                val text = decode(session.resources.reader, current)
                if (text != null) handleDecodedText(text, session)
            } finally {
                session.decoding.set(false)
            }
        }
    }

    fun submitDecodedTextForTest(rawText: String) {
        val worker = ensureTestWorker()
        worker.handler.post { handleDecodedText(rawText, session = null) }
    }

    private fun handleDecodedText(
        text: String,
        session: QrPreviewSession<QrHandlerWorker, Camera2SessionResources>?,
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

    private fun decode(reader: MultiFormatReader, image: Image): String? =
        try {
            val data = luminanceBytes(image)
            val source = PlanarYUVLuminanceSource(data, image.width, image.height, 0, 0, image.width, image.height, false)
            val bitmap = BinaryBitmap(HybridBinarizer(source))
            reader.decodeWithState(bitmap).text
        } catch (_: NotFoundException) {
            null
        } finally {
            reader.reset()
        }

    private fun luminanceBytes(image: Image): ByteArray {
        val plane = image.planes[0]
        val buffer = plane.buffer
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val width = image.width
        val height = image.height
        val data = ByteArray(width * height)
        var output = 0
        for (row in 0 until height) {
            val rowStart = row * rowStride
            for (col in 0 until width) {
                data[output++] = buffer.get(rowStart + col * pixelStride)
            }
        }
        return data
    }

    private fun chooseCameraId(manager: CameraManager): String? {
        val ids = manager.cameraIdList
        return ids.firstOrNull { id ->
            manager.getCameraCharacteristics(id)
                .get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        } ?: ids.firstOrNull()
    }

    private fun chooseYuvSize(manager: CameraManager, cameraId: String): Size? {
        val map = manager.getCameraCharacteristics(cameraId)
            .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?: return null
        val offered = map.getOutputSizes(ImageFormat.YUV_420_888)?.map { it.width to it.height } ?: return null
        return qrAnalysisSize(offered)?.let { (width, height) -> Size(width, height) }
    }

    private fun reportCameraFailure(
        session: QrPreviewSession<QrHandlerWorker, Camera2SessionResources>?,
        detail: String,
    ) {
        Log.w(TAG, "scanner camera failed: $detail")
        report(session, CAMERA_COULD_NOT_START)
    }

    private fun report(
        session: QrPreviewSession<QrHandlerWorker, Camera2SessionResources>?,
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
        const val MAX_IMAGES = 2
        const val TAG = "SolstoneQrScan"
    }
}
