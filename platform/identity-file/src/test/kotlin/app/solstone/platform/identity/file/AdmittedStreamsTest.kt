// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.identity.file

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class AdmittedStreamsTest {
    private fun connected(owner: Owner) = KeyedSetup.Connected(
        owner, Any(), app.solstone.core.identity.PairingGeneration("journal", "device"),
        "ca", java.util.concurrent.atomic.AtomicBoolean(),
    )

    private class Owner : Admitted {
        val closes = AtomicInteger()
        var valid = true
        var unreadable = false
        override val handle: Long get() = error("unexpected native call")
        override fun current(): Boolean = if (unreadable) throw SlotUnavailable() else valid
        override fun isIntact(): Boolean = valid && !unreadable
        override fun close() { closes.incrementAndGet() }
    }

    @Test fun onlyOneTransferAndStaleReuseRetiresTheLease() {
        val owner = Owner()
        val result = connected(owner)
        val streams = result.handoff { it }
        result.close()
        assertFailsWith<IOException> { result.handoff { it } }
        assertEquals(0, owner.closes.get())
        owner.valid = false
        assertFailsWith<IOException> { streams.open(byteArrayOf()) }
        owner.valid = true
        assertFailsWith<IOException> { streams.status() }
        streams.close()
        assertEquals(1, owner.closes.get())
    }

    @Test fun unreadableHandoffClosesOnceAndCannotBeRetried() {
        val owner = Owner()
        val result = connected(owner)
        owner.unreadable = true
        assertFailsWith<IOException> { result.handoff { it } }
        owner.unreadable = false
        assertFailsWith<IOException> { result.handoff { it } }
        result.close()
        assertEquals(1, owner.closes.get())
    }

    @Test fun closingAndTakingRaceForOneLease() {
        val pool = Executors.newFixedThreadPool(2)
        try {
            repeat(32) {
                val owner = Owner()
                val result = connected(owner)
                val start = CountDownLatch(1)
                val closing = pool.submit { start.await(); result.close() }
                val taking = pool.submit<KeyedSetup.Streams?> {
                    start.await()
                    try { result.handoff { it } } catch (_: IOException) { null }
                }
                start.countDown()
                closing.get(5, TimeUnit.SECONDS)
                val streams = taking.get(5, TimeUnit.SECONDS)
                assertEquals(if (streams == null) 1 else 0, owner.closes.get())
                streams?.close()
                result.close()
                assertEquals(1, owner.closes.get())
            }
        } finally {
            pool.shutdownNow()
        }
    }
}
