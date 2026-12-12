// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.Manifest
import app.solstone.core.observer.glowCameraLayout
import app.solstone.core.observer.glowReopenLens
import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.*
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.os.Handler
import android.os.Looper
import android.view.*
import android.widget.FrameLayout
import android.widget.LinearLayout
import app.solstone.core.observer.GlowCapture
import java.io.ByteArrayOutputStream
import kotlin.math.abs
import kotlin.math.roundToInt

/** The preview itself is the source. A replaced texture cannot publish, and
 * only a new frame in a visible elapsed-second bin produces a JPEG. */
@androidx.annotation.RequiresApi(30)
internal class GlowCamera(
    private val activity: Activity,
    private val runtime: PhoneGlow,
    private val capture: GlowCapture,
    private val clock: () -> Long,
    private val live: () -> Boolean,
    private val notice: (String) -> Unit,
    private val changed: () -> Unit,
) : LinearLayout(activity) {
    private val lenses = GlowLenses(activity)
    private val main = Handler(Looper.getMainLooper())
    private val prefs = runtime.preferences
    private val density = resources.displayMetrics.density
    private var layout = prefs.getString("camera", "front") ?: "front"
    private val running = mutableListOf<Lens>()
    private var last = prefs.getString("lastLens", "front") ?: "front"
    private var widthDp = 0f
    private var initialX = 0f
    private var initialY = 0f
    private var startX = 0f
    private var startY = 0f
    private var moved = false
    private var canSplit = lenses.dual
    @Volatile private var generation = 0

    init {
        orientation = VERTICAL
        background = GradientDrawable().apply { setColor(Color.BLACK); cornerRadius = 10000f }
        clipToOutline = true
        isClickable = true
        isFocusable = true
        setOnClickListener { toggle(0f) }
        addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> bound() }
    }

    fun start() {
        val parent = parent as View
        widthDp = (parent.width / density * .32f).coerceIn(136f, 220f)
        x = parent.width - (widthDp + 20) * density
        y = 64 * density
        show(if (activity.granted(Manifest.permission.CAMERA)) layout else "off", false,
            activity.intent.getStringExtra("disclosedCamera"))
    }

    private fun resize() {
        val area = parent as? View ?: return
        val cap = minOf(.86f * area.width, .82f * area.height / 1.48f) / density
        widthDp = widthDp.coerceIn(104f, maxOf(104f, cap))
        val w = ((if (layout == "off") 56f else widthDp) * density).roundToInt()
        layoutParams = FrameLayout.LayoutParams(w, if (layout == "off") w else (w * 1.48f).roundToInt())
        invalidate()
    }

    private val muted = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xaaffffff.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 1.6f * density
        strokeCap = Paint.Cap.ROUND
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        if (layout != "off") return
        val x = width * .5f
        val y = height * .5f
        val u = density
        canvas.drawRoundRect(x - 10*u, y - 6*u, x + 10*u, y + 7*u, 2*u, 2*u, muted)
        canvas.drawLine(x - 3*u, y - 9*u, x + 3*u, y - 9*u, muted)
        canvas.drawCircle(x, y, 3.5f*u, muted)
        canvas.drawLine(x - 10*u, y - 10*u, x + 10*u, y + 10*u, muted)
    }

    private fun bound() {
        val area = parent as? View ?: return
        x = x.coerceIn(0f, (area.width - width).coerceAtLeast(0).toFloat())
        y = y.coerceIn(0f, (area.height - height).coerceAtLeast(0).toFloat())
    }

    fun close() {
        generation++
        animate().cancel()
        rotationY = 0f
        running.forEach { it.stop() }
        running.clear()
        removeAllViews()
    }

    private fun show(wanted: String, remember: Boolean = true, disclosed: String? = null) {
        close()
        layout = glowCameraLayout(wanted, lenses.ids.keys, canSplit, disclosed)
        changed()
        if (layout != wanted) notice("state.camera.unavailable")
        if (layout in lenses.ids) last = layout
        if (remember && layout == wanted) prefs.edit().putString("camera", layout).putString("lastLens", last).apply()
        contentDescription = glowText(when {
            layout == "off" -> "camera.reopen.a11y"
            layout == "both" -> "camera.single.a11y"
            canSplit -> "camera.split.a11y"
            else -> "camera.switch.a11y"
        })
        resize()
        val names = when (layout) {
            "off" -> emptyList()
            "both" -> listOf(last, other(last))
            else -> listOf(layout)
        }
        for (name in names) {
            val lens = Lens(name, generation)
            running.add(lens)
            addView(lens.texture, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        }
    }

    fun off() = show("off")
    fun active() = layout != "off"
    private fun other(name: String) = if (name == "rear") "front" else "rear"
    fun toggle(at: Float) {
        if (!activity.granted(Manifest.permission.CAMERA)) {
            notice("state.camera.denied.sheet")
            return
        }
        when {
            layout == "off" -> {
                val target = glowReopenLens(last, lenses.ids.keys) ?: return notice("state.camera.unavailable")
                widthDp = 104f
                show(target)
            }
            layout == "both" -> show(if (at < height / 2) last else other(last))
            canSplit -> show("both")
            other(layout) !in lenses.ids -> notice("state.camera.unavailable")
            else -> {
                val next = other(layout)
                if (!android.animation.ValueAnimator.areAnimatorsEnabled()) {
                    show(next)
                } else {
                    val before = generation
                    animate().rotationY(90f).setDuration(90).withEndAction {
                        if (before == generation && live()) {
                            show(next)
                            rotationY = -90f
                            animate().rotationY(0f).setDuration(90).start()
                        }
                    }.start()
                }
            }
        }
    }

    private val scale = ScaleGestureDetector(activity, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleEnd(detector: ScaleGestureDetector) {
            if (layout != "off") resize()
        }
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            moved = true
            if (layout == "off") return true
            widthDp *= detector.scaleFactor
            if (widthDp < 104f * .79f) off() else {
                val desired = widthDp
                resize()
                if (desired < 104f) widthDp = desired
            }
            return true
        }
    })

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        scale.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                initialX = event.rawX; initialY = event.rawY
                startX = x; startY = y; moved = false
            }
            MotionEvent.ACTION_MOVE -> if (!scale.isInProgress && event.pointerCount == 1) {
                val dx = event.rawX - initialX
                val dy = event.rawY - initialY
                if (abs(dx) + abs(dy) > 8 * density) moved = true
                if (moved) { x = startX + dx; y = startY + dy; bound() }
            }
            MotionEvent.ACTION_UP -> if (!moved) toggle(event.y)
        }
        return true
    }

    private inner class Lens(val name: String, val token: Int) : TextureView.SurfaceTextureListener {
        val texture = TextureView(activity).apply {
            surfaceTextureListener = this@Lens
            contentDescription = glowText("camera.$name.a11y")
        }
        private var bufferWidth = 0f
        private var bufferHeight = 0f

        // TextureView applies sensor orientation, but stretches the resulting
        // buffer into the view. Undo that stretch, rotate for display and crop.
        private fun transform(w: Int, h: Int) {
            if (bufferWidth <= 0 || w <= 0 || h <= 0) return
            val rotation = texture.display?.rotation ?: Surface.ROTATION_0
            val scale = if (rotation % 2 == 0) maxOf(w / bufferWidth, h / bufferHeight)
                else maxOf(h / bufferWidth, w / bufferHeight)
            texture.setTransform(Matrix().apply {
                setScale(scale * bufferWidth / w, scale * bufferHeight / h, w * .5f, h * .5f)
                postRotate(-90f * rotation, w * .5f, h * .5f)
            })
        }
        var camera: CameraDevice? = null
        var session: CameraCaptureSession? = null
        var target: Surface? = null
        var bin = -1L
        @Volatile var stopped = false
        private lateinit var config: SessionConfiguration
        private fun active() = token == generation && !stopped && live()

        fun stop() {
            if (stopped) return
            stopped = true
            session?.close()
            camera?.close()
            target?.release()
        }

        private fun failed(busy: Boolean = false) {
            if (!active()) return
            if (layout == "both") canSplit = false
            val survivor = running.firstOrNull { it !== this && !it.stopped }
            show(survivor?.name ?: "off", false)
            notice(if (busy) "state.camera.busy" else "state.camera.unavailable")
        }

        @SuppressLint("MissingPermission")
        override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
            if (!active()) return
            runCatching {
                val id = lenses.ids.getValue(name)
                val info = lenses.manager.getCameraCharacteristics(id)
                val sizes = checkNotNull(info[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP])
                    .getOutputSizes(SurfaceTexture::class.java)
                val size = sizes.minBy { abs(it.width - 640) + abs(it.height - 480) }
                val swap = (info[CameraCharacteristics.SENSOR_ORIENTATION] ?: 0) % 180 != 0
                bufferWidth = (if (swap) size.height else size.width).toFloat()
                bufferHeight = (if (swap) size.width else size.height).toFloat()
                transform(width, height)
                surface.setDefaultBufferSize(size.width, size.height)
                val output = Surface(surface)
                target = output
                config = SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR, listOf(OutputConfiguration(output)), activity.mainExecutor,
                    object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(value: CameraCaptureSession) {
                            if (!active()) { value.close(); return }
                            session = value
                            runCatching {
                                val request = checkNotNull(camera).createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                                    .apply { addTarget(output) }.build()
                                value.setRepeatingRequest(request, null, main)
                            }.onFailure { failed() }
                        }
                        override fun onConfigureFailed(value: CameraCaptureSession) { value.close(); failed() }
                    },
                )
                if (running.any { it.target == null }) return
                if (layout == "both") {
                    val proposed = running.associate { lenses.ids.getValue(it.name) to it.config }
                    if (!lenses.manager.isConcurrentSessionConfigurationSupported(proposed)) {
                        canSplit = false
                        main.post {
                            if (active()) {
                                show(last, remember = false)
                                notice("state.camera.unavailable")
                            }
                        }
                        return
                    }
                }
                running.toList().forEach { it.open() }
            }.onFailure { main.post { failed() } }
        }

        @SuppressLint("MissingPermission")
        private fun open() {
            if (!active()) return
            runCatching {
                lenses.manager.openCamera(lenses.ids.getValue(name), object : CameraDevice.StateCallback() {
                    override fun onOpened(device: CameraDevice) {
                        if (!active()) { device.close(); return }
                        camera = device
                        if (running.any { it.camera == null }) return
                        for (lens in running.toList()) {
                            if (!lens.active()) return
                            runCatching { checkNotNull(lens.camera).createCaptureSession(lens.config) }
                                .onFailure { lens.failed() }
                        }
                    }
                    override fun onDisconnected(device: CameraDevice) { device.close(); failed() }
                    override fun onError(device: CameraDevice, error: Int) {
                        device.close()
                        failed(error == ERROR_CAMERA_IN_USE || error == ERROR_MAX_CAMERAS_IN_USE)
                    }
                }, main)
            }.onFailure { main.post { failed() } }
        }

        override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, w: Int, h: Int) = transform(w, h)
        override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean { stop(); return true }
        override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
            if (!active() || abs(rotationY) > 89f || !texture.isShown || !texture.isAvailable) return
            val at = clock()
            if (at / 1000 <= bin) return
            val image = texture.getBitmap(432, if (layout == "both") 320 else 640) ?: return
            bin = at / 1000
            runtime.io.execute {
                try {
                    val bytes = ByteArrayOutputStream()
                    check(image.compress(Bitmap.CompressFormat.JPEG, 85, bytes))
                    if (token == generation && !stopped) capture.frame(name == "front", at, bytes.toByteArray())
                } catch (_: Exception) {
                    runtime.failed.value = true
                } finally { image.recycle() }
            }
        }
    }
}
