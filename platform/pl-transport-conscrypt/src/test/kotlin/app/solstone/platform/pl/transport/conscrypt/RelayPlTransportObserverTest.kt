// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.pl.transport.conscrypt

import app.solstone.core.pl.HandshakeFailure
import app.solstone.core.pl.RelayDialObserver
import app.solstone.core.pl.handshakeFailureOf
import app.solstone.core.pl.journalRefusalIn
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RelayPlTransportObserverTest {
    @Test
    fun dialObserverFiresBeforeRelaySessionDial() {
        val fixture = EphemeralTlsFixture.generate()
        val closedPort = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val events = mutableListOf<String>()

        val failure = assertFailsWith<IOException> {
            openRelaySyncClient(
                relayOrigin = "https://127.0.0.1:$closedPort",
                instanceId = "inst-1",
                deviceToken = "tok-1",
                credential = fixture.credential,
                dialObserver = RelayDialObserver { attempt, host, port ->
                    events += "dial:$attempt:$host:$port"
                },
            )
        }

        assertEquals(HandshakeFailure.UNREACHABLE, handshakeFailureOf(failure))
        assertNull(journalRefusalIn(failure))
        assertEquals(listOf("dial:1:127.0.0.1:$closedPort"), events)
    }

    @Test
    fun nonHttpsRelayOriginRefusesPreDialWithoutFiringObserver() {
        val fixture = EphemeralTlsFixture.generate()
        val events = mutableListOf<String>()

        assertFailsWith<IllegalStateException> {
            openRelaySyncClient(
                relayOrigin = "http://127.0.0.1:8080",
                instanceId = "inst-1",
                deviceToken = "tok-1",
                credential = fixture.credential,
                dialObserver = RelayDialObserver { attempt, host, port ->
                    events += "dial:$attempt:$host:$port"
                },
            )
        }

        assertTrue(events.isEmpty())
    }

    @Test
    fun observerExceptionNeverAltersProductionRelayFailure() {
        val fixture = EphemeralTlsFixture.generate()
        val closedPort = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }

        assertFailsWith<IOException> {
            openRelaySyncClient(
                relayOrigin = "https://127.0.0.1:$closedPort",
                instanceId = "inst-1",
                deviceToken = "tok-1",
                credential = fixture.credential,
                dialObserver = RelayDialObserver { _, _, _ -> error("telemetry boom") },
            )
        }
    }
}
