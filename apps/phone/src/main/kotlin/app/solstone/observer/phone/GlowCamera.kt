// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.*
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
internal class GlowCamera(
    private val activity: Activity,
    private val runtime: PhoneGlow,
    private val capture: GlowCapture,
    private val clock: () -> Long,
    private val live: () -> Boolean,
    private val notice: (String) -> Unit,
) : LinearLayout(activity) {
    private val lenses = GlowLenses(activity)
    private val main = Handler(Looper.getMainLooper())
    private val prefs = runtime.preferences
    private val density = resources.displayMetrics.density
    private var layout = prefs.getString("camera", "rear") ?: "rear"
    private val running = mutableListOf<Lens>()
    private var last = prefs.getString("lastLens", "rear") ?: "rear"
    private var widthDp = 0f
    private var initialX = 0f
    private var initialY = 0f
    private var startX = 0f
    private var startY = 0f
    private var moved = false
    private var canSplit = lenses.dual
    private var generation = 0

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
        show(if (activity.granted(Manifest.permission.CAMERA)) layout else "off", false)
    }

    private fun resize() {
        val area = parent as? View ?: return
        val cap = minOf(.86f * area.width, .82f * area.height / 1.48f) / density
        widthDp = widthDp.coerceIn(104f, maxOf(104f, cap))
        val w = ((if (layout == "off") 56f else widthDp) * density).roundToInt()
        layoutParams = FrameLayout.LayoutParams(w, (w * 1.48f).roundToInt())
    }

    private fun bound() {
        val area = parent as? View ?: return
        x = x.coerceIn(0f, (area.width - width).coerceAtLeast(0).toFloat())
        y = y.coerceIn(0f, (area.height - height).coerceAtLeast(0).toFloat())
    }

    fun close() {
        generation++
        running.forEach { it.stop() }
        running.clear()
        removeAllViews()
    }

    private fun show(wanted: String, remember: Boolean = true) {
        close()
        layout = when {
            wanted == "both" && canSplit -> "both"
            wanted == "off" -> "off"
            wanted in lenses.ids -> wanted
            else -> lenses.ids.keys.firstOrNull() ?: "off"
        }
        if (layout in lenses.ids) last = layout
        if (remember) prefs.edit().putString("camera", layout).putString("lastLens", last).apply()
        contentDescription = glowText(when {
            layout == "off" -> "camera.reopen.a11y"
            layout != "both" && canSplit -> "camera.split.a11y"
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
            layout == "off" -> { widthDp = 104f; show(last) }
            layout == "both" -> show(if (at < height / 2) last else other(last))
            canSplit -> show("both")
            else -> show(other(layout))
        }
    }

    private val scale = ScaleGestureDetector(activity, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            moved = true
            if (layout == "off") return true
            widthDp *= detector.scaleFactor
            if (widthDp < 104f * .79f) off() else if (widthDp >= 104f) resize()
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
        var camera: CameraDevice? = null
        var session: CameraCaptureSession? = null
        var target: Surface? = null
        var bin = -1L
        var stopped = false
        private fun active() = token == generation && !stopped && live()

        fun stop() {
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
                surface.setDefaultBufferSize(size.width, size.height)
                val output = Surface(surface)
                target = output
                lenses.manager.openCamera(id, object : CameraDevice.StateCallback() {
                    override fun onOpened(device: CameraDevice) {
                        if (!active()) { device.close(); return }
                        camera = device
                        runCatching {
                            val request = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply { addTarget(output) }.build()
                            device.createCaptureSession(listOf(output), object : CameraCaptureSession.StateCallback() {
                                override fun onConfigured(value: CameraCaptureSession) {
                                    if (!active()) { value.close(); return }
                                    session = value
                                    runCatching { value.setRepeatingRequest(request, null, main) }.onFailure { failed() }
                                }
                                override fun onConfigureFailed(value: CameraCaptureSession) { value.close(); failed() }
                            }, main)
                        }.onFailure { failed() }
                    }
                    override fun onDisconnected(device: CameraDevice) { device.close(); failed() }
                    override fun onError(device: CameraDevice, error: Int) {
                        device.close()
                        failed(error == ERROR_CAMERA_IN_USE || error == ERROR_MAX_CAMERAS_IN_USE)
                    }
                }, main)
            }.onFailure { failed() }
        }

        override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, w: Int, h: Int) = Unit
        override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean { stop(); return true }
        override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
            if (!active() || !texture.isShown || !texture.isAvailable) return
            val at = clock()
            if (at / 1000 <= bin) return
            val image = texture.getBitmap(432, if (layout == "both") 320 else 640) ?: return
            bin = at / 1000
            runtime.io.execute {
                try {
                    val bytes = ByteArrayOutputStream()
                    check(image.compress(Bitmap.CompressFormat.JPEG, 85, bytes))
                    capture.frame(name == "front", at, bytes.toByteArray())
                } catch (_: Exception) {
                    runtime.failed.value = true
                } finally { image.recycle() }
            }
        }
    }
}
