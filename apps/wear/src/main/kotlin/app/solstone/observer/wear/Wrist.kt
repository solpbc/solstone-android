// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc
package app.solstone.observer.wear

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.sqrt

internal class WristPose {
    private var start: FloatArray? = null
    private var lowered = 0

    fun down(x: Float, y: Float, z: Float): Boolean {
        val length = sqrt(x*x + y*y + z*z)
        if (length !in 6f..14f) return false
        val base = start ?: floatArrayOf(x / length, y / length, z / length).also { start = it }
        val cosine = (x * base[0] + y * base[1] + z * base[2]) / length
        // Android gravity points out of the glass when the face is up.
        if (z < -.25f * length || (cosine < .788f && z < .35f * length)) lowered++ else lowered = 0
        return lowered >= 2
    }
}

internal class Wrist(context: Context, private val close: () -> Unit) : SensorEventListener {
    private val manager = context.getSystemService(SensorManager::class.java)
    private val gravity = manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        ?: manager.getDefaultSensor(Sensor.TYPE_GRAVITY)
    private var pose: WristPose? = null

    val hasSensor: Boolean
        get() = gravity != null

    fun start(): Boolean {
        if (gravity == null || !manager.registerListener(this, gravity, 200_000)) return false
        pose = WristPose()
        return true
    }

    fun stop() {
        pose = null
        manager.unregisterListener(this)
    }
    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    override fun onSensorChanged(event: SensorEvent) {
        val (x, y, z) = event.values
        motion(x, y, z)
    }

    internal fun motion(x: Float, y: Float, z: Float) {
        if (pose?.down(x, y, z) == true) close()
    }
}
