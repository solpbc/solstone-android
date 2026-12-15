// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.pl

import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MemoryLedgerHostTest {

    private class TestRoot(
        override val category: LedgerCategory,
        override val capacity: Long,
        private var retained: Long = capacity,
    ) : LiveRoot {
        override fun retainedBytes(): Long = retained
        fun setRetained(bytes: Long) { retained = bytes }
    }

    @BeforeTest
    fun setUp() {
        MemoryLedger.reset()
    }

    @Test
    fun leakPlateauAcrossRequestCycles() {
        val initialBytes = MemoryLedger.measureRetainedBytes()
        assertEquals(0L, initialBytes)

        for (cycle in 1..10) {
            val root = TestRoot(LedgerCategory.TLS, 64 * 1024L)
            MemoryLedger.registerRoot(root)
            assertEquals(64 * 1024L, MemoryLedger.measureRetainedBytes())
            MemoryLedger.unregisterRoot(root)
        }

        // Retained bytes must plateau back to 0 (no monotonic leak across cycles)
        val finalBytes = MemoryLedger.measureRetainedBytes()
        assertEquals(0L, finalBytes)
    }

    @Test
    fun plantedUnregisteredRootBreaksEqualityUntilRegistered() {
        val registeredRoot = TestRoot(LedgerCategory.MUX_HEADER_PAYLOAD, 1024 * 1024L)
        MemoryLedger.registerRoot(registeredRoot)

        val secondRoot = TestRoot(LedgerCategory.TLS, 64 * 1024L)
        MemoryLedger.registerRoot(secondRoot)

        val systemWalkWithBoth = registeredRoot.retainedBytes() + secondRoot.retainedBytes()
        assertEquals(systemWalkWithBoth, MemoryLedger.measureRetainedBytes())

        MemoryLedger.unregisterRoot(secondRoot)
        assertTrue(systemWalkWithBoth != MemoryLedger.measureRetainedBytes())

        MemoryLedger.registerRoot(secondRoot)
        assertEquals(systemWalkWithBoth, MemoryLedger.measureRetainedBytes())
    }

    @Test
    fun fourCarrierEightWaiterHighWaterWithinEnvelope() {
        val roots = listOf(
            TestRoot(LedgerCategory.TLS, 16 * 1024 * 1024L),
            TestRoot(LedgerCategory.MUX_HEADER_PAYLOAD, 16 * 1024 * 1024L),
            TestRoot(LedgerCategory.DOWNSTREAM_OUTPUT, 8 * 1024 * 1024L),
            TestRoot(LedgerCategory.HTTP_PARSER_HEADER_TRAILER, 4 * 1024 * 1024L),
            TestRoot(LedgerCategory.PER_FLOW_QUEUE, 4 * 1024 * 1024L),
            TestRoot(LedgerCategory.WS_QUEUED_CURRENT, 1 * 1024 * 1024L),
            TestRoot(LedgerCategory.CALLBACK, 1 * 1024 * 1024L),
        )

        roots.forEach { MemoryLedger.registerRoot(it) }

        assertEquals(50 * 1024 * 1024L, MemoryLedger.totalRegisteredCapacity())
        assertEquals(50 * 1024 * 1024L, MemoryLedger.measureRetainedBytes())
        assertTrue(MemoryLedger.isWithinEnvelope())
    }

    @Test
    fun exceedingEnvelopeBy64KiBFailsBoundCheck() {
        val envelopeRoot = TestRoot(LedgerCategory.DOWNSTREAM_OUTPUT, 52 * 1024 * 1024L)
        MemoryLedger.registerRoot(envelopeRoot)
        assertTrue(MemoryLedger.isWithinEnvelope())

        val excessRoot = TestRoot(LedgerCategory.PER_FLOW_QUEUE, 64 * 1024L)
        MemoryLedger.registerRoot(excessRoot)
        assertFalse(MemoryLedger.isWithinEnvelope())
    }
}
