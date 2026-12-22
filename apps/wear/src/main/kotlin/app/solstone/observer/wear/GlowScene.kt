// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc
package app.solstone.observer.wear

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.os.SystemClock
import android.view.View
import org.solpbc.smile.Player
import org.solpbc.smile.Player.Property
import kotlin.math.max

internal class GlowScene(context: Context, garden: Boolean) : View(context) {
    private val scene = if (garden) "garden" else "stars"
    private val player = Player(context.assets.open("glow/$scene.svg").use { it.readBytes() })
    private val epoch = SystemClock.uptimeMillis()
    private val animateScene = ValueAnimator.areAnimatorsEnabled()
    private val grounds = listOf("paper", "night").map { name ->
        context.assets.open("glow/$scene-to-$name.txt").bufferedReader().useLines { lines ->
            lines.filter { it.startsWith("0 ") }.map { line ->
                val parts = line.split(' ')
                Triple(parts[1], Property.values()[parts[2].toInt()], parts[3].toFloat())
            }.toList()
        }
    }
    private var switched = true
    private var night = true
    private var voiceSlot = 0
    private var tapSlot = 0
    private var lastPulse = -1000L
    private var lastWord = -8000L
    private var brightness = 0f
    private var lastFrame = 0L
    private var peak = 0f
    private var rising = true
    private var closed = false
    private val frame = Runnable { if (!closed) invalidate() }
    var ambient = false
        set(value) { field = value; invalidate() }
    var words = emptyList<String>()
    private var wordIndex = 0
    private var tap: Pair<Float, Float>? = null
    private var note: String? = null

    fun ground(tapping: Boolean) {
        night = tapping
        switched = true
        peak = 0f
        invalidate()
    }

    fun level(value: Float) { peak = max(peak, value) }
    fun ripple(x: Float, y: Float) {
        if (animateScene && width > 0 && height > 0) {
            val scale = 200f / max(width, height)
            tap = 100 + (x - width / 2f) * scale to 100 + (y - height / 2f) * scale
            invalidate()
        }
    }
    fun landed(text: String) { note = text; invalidate() }

    // The voice action remains available to TalkBack. A finger in the middle
    // during note confirmation must not restart the microphone.
    override fun onTouchEvent(event: android.view.MotionEvent): Boolean =
        night || super.onTouchEvent(event)

    override fun onDraw(canvas: Canvas) {
        if (closed) return
        val now = if (animateScene) SystemClock.uptimeMillis() - epoch else 0L
        fun input(id: String, kind: Property, value: Float = 0f) = player.input(now, id, kind, value)
        if (switched) {
            grounds[if (night) 1 else 0].forEach { (key, kind, value) -> input(key, kind, value) }
            if (night) player.setText("word", " ")
            switched = false
        }
        tap?.let { (x, y) ->
            val slot = "ABC"[tapSlot++ % 3]
            input("t$slot", Property.X, x)
            input("t$slot", Property.Y, y)
            input("tap$slot", Property.BEGIN)
            tap = null
        }
        val sample = peak
        peak = 0f
        val rate = (now - lastFrame) / if (sample > brightness) 120f else 400f
        brightness += (sample - brightness) * rate.coerceIn(0f, 1f)
        lastFrame = now
        input("voice", Property.OPACITY, if (night || !animateScene) .22f else .22f + brightness * .7f)
        if (sample < .06f) rising = true
        if (animateScene && !night && sample > .1f && now - lastPulse >= (if (rising) 360 else 560)) {
            val slot = "ABCDE"[voiceSlot++ % 5]
            input("v$slot", Property.X, 100f)
            input("v$slot", Property.Y, 100f)
            input("v${slot}g", Property.OPACITY, .45f + sample * .55f)
            input("voice$slot", Property.BEGIN)
            rising = false
            lastPulse = now
        }
        if (!night && words.isNotEmpty() && now - lastWord >= 9000) {
            player.setText("word", words[wordIndex++ % words.size])
            input("word", Property.Y, if (scene == "garden") 135f else 105f)
            input("wordIn", Property.BEGIN)
            lastWord = now
        }
        note?.let {
            if (animateScene && it.length <= 24) {
                player.setText("note", it)
                input("noteIn", Property.BEGIN)
            }
            note = null
        }
        val side = max(width, height).toFloat()
        canvas.save()
        canvas.translate((width - side) / 2f, (height - side) / 2f)
        player.draw(canvas, now, side, side)
        canvas.restore()
        if (animateScene) {
            removeCallbacks(frame)
            postDelayed(frame, if (ambient) 1000L else 28L)
        }
    }

    override fun onDetachedFromWindow() {
        closed = true
        removeCallbacks(frame)
        player.close()
        super.onDetachedFromWindow()
    }
}
