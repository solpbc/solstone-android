// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.camera.camera2

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal class CameraOpenCoordinator<T>(private val close: (T) -> Unit) {
    private val lock = Any()
    private val opened = CountDownLatch(1)
    private var state = State.WAITING
    private var device: T? = null
    private var answered = false
    private var onAnswered: (() -> Unit)? = null

    fun onOpened(device: T) {
        var closeLate = false
        synchronized(lock) {
            if (state == State.WAITING) {
                this.device = device
                state = State.OPENED
                opened.countDown()
            } else {
                closeLate = true
            }
        }
        if (closeLate) close(device)
        markAnswered()
    }

    fun onFailed(device: T? = null) {
        var closeDevice = false
        synchronized(lock) {
            if (state == State.WAITING) {
                state = State.FAILED
                opened.countDown()
                closeDevice = device != null
            } else if (device != null) {
                closeDevice = true
            }
        }
        if (closeDevice && device != null) close(device)
        markAnswered()
    }

    /** The opened device, or null when it failed or took too long. Anything that opens after this gives up is closed. */
    fun awaitOpen(timeoutMs: Long): T? {
        try {
            opened.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            val openedAlready = synchronized(lock) {
                val held = if (state == State.OPENED) device else null
                if (state != State.FAILED) state = State.GIVEN_UP
                held
            }
            if (openedAlready != null) close(openedAlready)
            throw e
        }
        return synchronized(lock) {
            if (state == State.WAITING) state = State.GIVEN_UP
            if (state == State.OPENED) device else null
        }
    }

    /** Runs [done] once the open has been answered, straight away if it already was. The thread that hears the answer has to live until then. */
    fun whenAnswered(done: () -> Unit) {
        val now = synchronized(lock) {
            if (!answered) onAnswered = done
            answered
        }
        if (now) done()
    }

    private fun markAnswered() {
        val done = synchronized(lock) {
            answered = true
            onAnswered.also { onAnswered = null }
        }
        done?.invoke()
    }

    private enum class State {
        WAITING,
        OPENED,
        FAILED,
        GIVEN_UP,
    }
}
