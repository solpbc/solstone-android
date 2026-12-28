// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import app.solstone.core.observer.GlowCapture
import app.solstone.core.observer.GlowMeter
import java.io.Closeable
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.sqrt

// A route ID alone can be reassigned to another input after unplugging.
fun android.media.AudioDeviceInfo.glowDeviceKey(): String =
    "$type/$id/$productName"

/** A generation owns its recorder until release. Stop joins the reader before
 * the native editor becomes writable. Meter gain never touches the samples. */
class GlowMicrophone(
    context: Context,
    private val capture: GlowCapture,
    private val nowNs: () -> Long,
    private val gain: Float,
    private val device: String,
    private val level: (Float) -> Unit,
    private val failed: () -> Unit,
    private val valid: () -> Boolean,
    private val lost: (String) -> Unit,
) : Closeable {
    private fun selected() = audio.getDevices(AudioManager.GET_DEVICES_INPUTS)
        .firstOrNull { it.glowDeviceKey() == device }

    private val audio = context.getSystemService(AudioManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val meter = GlowMeter()
    private val tick = object : Runnable {
        override fun run() {
            if (stopAt != Long.MAX_VALUE) return
            level(meter.take(gain))
            main.postDelayed(this, 40)
        }
    }
    private val record = AtomicReference<AudioRecord?>(null)
    private val reader = AtomicReference<Thread?>(null)
    @Volatile private var saveFailed = false
    @Volatile private var stopAt = Long.MAX_VALUE

    @SuppressLint("MissingPermission")
    fun start(): String? {
        if (audio.isMicrophoneMute) return "unavailable"
        val input = if (device.isEmpty()) null else selected() ?: return "selected.missing"
        return try {
            val minimum = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val mic = AudioRecord(MediaRecorder.AudioSource.MIC, 16000, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, maxOf(minimum, 32000))
            record.set(mic)
            if (input != null) check(mic.setPreferredDevice(input))
            mic.startRecording()
            check(mic.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            val start = nowNs()
            reader.set(Thread({ read(mic, start) }, "glow-audio").also { it.start() })
            main.post(tick)
            null
        } catch (_: Exception) {
            close()
            "unavailable"
        }
    }

    private fun read(mic: AudioRecord, start: Long) {
        val buffer = ByteArray(320)
        val chunk = ByteArray(16000)
        var used = 0
        var position = 0L
        fun commit() {
            val at = start / 1_000_000L + position / 32
            // Each complete sample is 62,500 ns. Clip before flooring the
            // wire timestamps, including a partial final millisecond.
            val boundary = minOf(stopAt, nowNs())
            val available = (boundary - start) / 62_500L * 2L - position
            val valid = available.coerceIn(0L, used.toLong()).toInt()
            if (valid > 0) try {
                capture.samples(at, chunk.copyOf(valid), restart = position == 0L)
            } catch (error: Exception) {
                saveFailed = true
                throw error
            }
            position += valid
            if (valid < used) chunk.copyInto(chunk, 0, valid, used)
            used -= valid
        }
        try {
            while (stopAt == Long.MAX_VALUE) {
                if (used == chunk.size) {
                    Thread.sleep(1)
                    commit()
                    continue
                }
                val n = mic.read(buffer, 0, minOf(chunk.size - used, buffer.size))
                if (!valid() || n <= 0 || audio.isMicrophoneMute ||
                    (device.isNotEmpty() && mic.routedDevice?.glowDeviceKey() != device) ||
                    (android.os.Build.VERSION.SDK_INT >= 29 && mic.activeRecordingConfiguration?.isClientSilenced == true)
                ) break
                buffer.copyInto(chunk, used, 0, n)
                used += n
                var sum = 0.0
                for (i in 0 until n - 1 step 2) {
                    val value = (buffer[i].toInt() and 255) or (buffer[i + 1].toInt() shl 8)
                    sum += value.toDouble() * value
                }
                meter.accept(sqrt(sum / (n / 2)) / 32768)
                if (used == chunk.size) commit()
            }
            if (used > 0) commit()
        } catch (_: Exception) {
            // No media or device identifiers in diagnostics.
        } finally {
            main.post {
                if (saveFailed) failed()
                else if (stopAt == Long.MAX_VALUE) lost(
                    if (device.isNotEmpty() && selected() == null) "lost" else "unavailable",
                )
            }
        }
    }

    fun fence() {
        if (stopAt == Long.MAX_VALUE) stopAt = nowNs()
    }

    override fun close() {
        var mic: AudioRecord? = null
        closeGlowMicrophone(
            fence = ::fence,
            removePendingTick = { main.removeCallbacks(tick) },
            takeRecord = {
                val current = record.getAndSet(null)
                mic = current
                current != null
            },
            stopRecord = { checkNotNull(mic).stop() },
            releaseRecord = { checkNotNull(mic).release() },
            reader = reader::get,
            clearReader = { reader.set(null) },
            saveFailed = { saveFailed },
        )
    }
}

internal fun closeGlowMicrophone(
    fence: () -> Unit,
    removePendingTick: () -> Unit,
    takeRecord: () -> Boolean,
    stopRecord: () -> Unit,
    releaseRecord: () -> Unit,
    reader: () -> Thread?,
    clearReader: () -> Unit,
    saveFailed: () -> Boolean,
    joinTimeoutMs: Long = 2_000L,
    interruptJoinTimeoutMs: Long = 500L,
) {
    fence()
    removePendingTick()
    if (!takeRecord()) return
    runCatching { stopRecord() }
    val thread = reader()
    if (thread != null) {
        thread.join(joinTimeoutMs)
        if (thread.isAlive) {
            thread.interrupt()
            thread.join(interruptJoinTimeoutMs)
        }
        check(!thread.isAlive)
        clearReader()
    }
    releaseRecord()
    check(!saveFailed())
}
