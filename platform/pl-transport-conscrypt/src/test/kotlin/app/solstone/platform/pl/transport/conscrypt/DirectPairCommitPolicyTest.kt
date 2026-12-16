// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.pl.transport.conscrypt

import app.solstone.core.crypto.certificateFromPem
import app.solstone.core.crypto.sha256
import app.solstone.core.identity.PairingGeneration
import app.solstone.core.identity.PairingPublisher
import app.solstone.core.pl.DialOutcome
import java.io.Closeable
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.atomic.AtomicReference
import app.solstone.core.pl.DirectEndpoint
import app.solstone.testing.FLAG_CLOSE
import app.solstone.testing.FLAG_DATA
import app.solstone.testing.encodeFrame
import app.solstone.testing.readNextStreamFrame
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DirectPairCommitPolicyTest {
    private val publisher = FakePairingPublisher(NoOpIdentityStore, NoOpCredentialStore)

    @Test fun directReservationRefusesBeforeOpAllocation() {
        val blocked = object : PairingPublisher by publisher {
            override fun reserveLegacy(expected: PairingGeneration?): Closeable = throw IOException("busy")
        }
        val failure = assertFailsWith<IOException> {
            pairAndProbeInternal(
                v04PairLink(byteArrayOf(10, 0, 0, 1)), "phone", NoOpCredentialStore, NoOpIdentityStore,
                NoOpEndpointStore, publisher = blocked, onPairOpAllocated = { error("unexpected operation") },
            )
        }
        assertEquals("busy", failure.message)
    }

    @Test fun interruptedCallerLeavesTheNativeWorkerReservedUntilItExits() {
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val held = AtomicInteger()
        val paused = object : PairingPublisher by publisher {
            override fun reserveLegacy(expected: PairingGeneration?): Closeable {
                if (held.incrementAndGet() == 2) {
                    entered.countDown()
                    check(resume.await(15, TimeUnit.SECONDS))
                }
                return Closeable { if (held.decrementAndGet() == 0) closed.countDown() }
            }
        }
        val failure = AtomicReference<Throwable>()
        val caller = Thread {
            try {
                pairAndProbeInternal(
                    v04PairLink(byteArrayOf(10, 0, 0, 1)), "phone", NoOpCredentialStore,
                    NoOpIdentityStore, NoOpEndpointStore, publisher = paused,
                )
            } catch (t: Throwable) {
                failure.set(t)
            }
        }
        caller.start()
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            caller.interrupt()
            caller.join(6000)
            assertFalse(caller.isAlive)
            assertTrue(failure.get() is InterruptedIOException)
            assertEquals(1, held.get())
        } finally {
            resume.countDown()
        }
        assertTrue(closed.await(5, TimeUnit.SECONDS))
        assertEquals(0, held.get())
    }

    @Test
    fun mixedV05RefusalRejectsBeforeAnyDial() {
        val outcomes = mutableListOf<Pair<DirectEndpoint, DialOutcome>>()
        val link = pairLink(
            listOf(
                byteArrayOf(10, 0, 0, 2),
                byteArrayOf(224.toByte(), 0, 0, 1),
            ),
        )

        val failure = assertFailsWith<IllegalArgumentException> {
            pairAndProbeInternal(
                pairLink = link,
                deviceLabel = "test phone",
                credentialStore = NoOpCredentialStore,
                identityStore = NoOpIdentityStore,
                endpointStore = NoOpEndpointStore,
                onDialOutcome = { ep, o -> outcomes += ep to o },
            )
        }

        assertEquals("pair link candidate is outside the allowed IPv4 range", failure.message)
        assertTrue(outcomes.isEmpty())
    }

    @Test
    fun multicastV04RefusalRejectsBeforeAnyDial() {
        val outcomes = mutableListOf<Pair<DirectEndpoint, DialOutcome>>()
        val failure = assertFailsWith<IllegalArgumentException> {
            pairAndProbeInternal(
                pairLink = v04PairLink(byteArrayOf(224.toByte(), 0, 0, 1)),
                deviceLabel = "test phone",
                credentialStore = NoOpCredentialStore,
                identityStore = NoOpIdentityStore,
                endpointStore = NoOpEndpointStore,
                onDialOutcome = { ep, o -> outcomes += ep to o },
            )
        }

        assertEquals("pair link candidate is outside the allowed IPv4 range", failure.message)
        assertTrue(outcomes.isEmpty())
    }

    @Test
    fun invalidV05CountsRejectBeforeAnyDial() {
        listOf(0, 5, 8).forEach { count ->
            val outcomes = mutableListOf<Pair<DirectEndpoint, DialOutcome>>()
            val link = pairLink((1..count).map { byteArrayOf(10, 0, 0, it.toByte()) })

            val failure = assertFailsWith<IllegalArgumentException> {
                pairAndProbeInternal(
                    pairLink = link,
                    deviceLabel = "test phone",
                    credentialStore = NoOpCredentialStore,
                    identityStore = NoOpIdentityStore,
                    endpointStore = NoOpEndpointStore,
                    onDialOutcome = { ep, o -> outcomes += ep to o },
                )
            }

            assertEquals("unsupported pair link payload", failure.message)
            assertTrue(outcomes.isEmpty())
        }
    }

    @Test
    fun singleCandidateFailureUsesEndpointFailureNotExhaustionMessage() {
        val closedPort = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val failure = assertFailsWith<DirectPairEndpointException> {
            pairAndProbeInternal(
                pairLink = pairLink(listOf(byteArrayOf(127, 0, 0, 1)), port = closedPort),
                deviceLabel = "test phone",
                credentialStore = NoOpCredentialStore,
                identityStore = NoOpIdentityStore,
                endpointStore = NoOpEndpointStore,
            )
        }

        assertEquals("127.0.0.1", failure.endpointHost)
        assertEquals(closedPort, failure.endpointPort)
        assertTrue(failure.message != "all pair candidates exhausted")
    }

    @Test
    fun http410ThrowsDirectPairCodeExpiredAndStopsRemainingCandidates() {
        val fixture = EphemeralTlsFixture.generate()
        val serverSocket = fixture.createServerSslServerSocket(0, needClientAuth = false).apply { soTimeout = 10_000 }
        val port = serverSocket.localPort
        val requests = AtomicInteger(0)
        val serverDone = CountDownLatch(1)
        Thread {
            try {
                (serverSocket.accept() as SSLSocket).use { sock ->
                    sock.soTimeout = 10_000
                    sock.startHandshake()
                    val input = BufferedInputStream(sock.getInputStream())
                    val output = BufferedOutputStream(sock.getOutputStream())
                    val req = readNextStreamFrame(input, output)!!
                    requests.incrementAndGet()
                    val resp = "HTTP/1.1 410 Gone\r\nContent-Length: 0\r\n\r\n".toByteArray(Charsets.US_ASCII)
                    output.write(encodeFrame(req.streamId, FLAG_DATA or FLAG_CLOSE, resp))
                    output.flush()
                    Thread.sleep(50)
                }
            } catch (_: Exception) {
            } finally {
                runCatching { serverSocket.close() }
                serverDone.countDown()
            }
        }.apply { isDaemon = true; start() }

        val link = directPairLinkForTest(
            port = port,
            caDer = certificateFromPem(fixture.caCertPem).encoded,
            ips = listOf(byteArrayOf(127, 0, 0, 1), byteArrayOf(127, 0, 0, 2)),
        )
        val failure = assertFailsWith<DirectPairCodeExpiredException> {
            pairAndProbeInternal(
                pairLink = link,
                deviceLabel = "test phone",
                credentialStore = NoOpCredentialStore,
                identityStore = NoOpIdentityStore,
                endpointStore = NoOpEndpointStore,
                localInterfaces = emptyList(),
            )
        }
        assertTrue(serverDone.await(5, TimeUnit.SECONDS))
        assertEquals("127.0.0.1", failure.endpointHost)
        assertEquals(port, failure.endpointPort)
        assertEquals(1, requests.get())
    }

    @Test
    fun nonSuccessHttp503RedactsReflectedSecretsAndDoesNotOpenLaterCandidate() {
        val fixture = EphemeralTlsFixture.generate()
        val serverSocket = fixture.createServerSslServerSocket(0, needClientAuth = false).apply { soTimeout = 10_000 }
        val port = serverSocket.localPort
        val link = directPairLinkForTest(
            port = port,
            caDer = certificateFromPem(fixture.caCertPem).encoded,
            ips = listOf(byteArrayOf(127, 0, 0, 1), byteArrayOf(127, 0, 0, 2)),
        )
        val reflectedSecrets = "$link BEGIN PRIVATE KEY BEGIN CERTIFICATE REQUEST"
        val serverDone = CountDownLatch(1)
        Thread {
            try {
                (serverSocket.accept() as SSLSocket).use { sock ->
                    sock.soTimeout = 10_000
                    sock.startHandshake()
                    val input = BufferedInputStream(sock.getInputStream())
                    val output = BufferedOutputStream(sock.getOutputStream())
                    val req = readNextStreamFrame(input, output)!!
                    val body = reflectedSecrets.toByteArray(Charsets.UTF_8)
                    val head = "HTTP/1.1 503 Service Unavailable\r\nContent-Length: ${body.size}\r\n\r\n".toByteArray(Charsets.US_ASCII)
                    output.write(encodeFrame(req.streamId, FLAG_DATA or FLAG_CLOSE, head + body))
                    output.flush()
                    Thread.sleep(50)
                }
            } catch (_: Exception) {
            } finally {
                runCatching { serverSocket.close() }
                serverDone.countDown()
            }
        }.apply { isDaemon = true; start() }

        val failure = assertFailsWith<DirectPairEndpointException> {
            pairAndProbeInternal(
                pairLink = link,
                deviceLabel = "test phone",
                credentialStore = NoOpCredentialStore,
                identityStore = NoOpIdentityStore,
                endpointStore = NoOpEndpointStore,
                localInterfaces = emptyList(),
            )
        }
        assertTrue(serverDone.await(5, TimeUnit.SECONDS))
        assertEquals("pair failed HTTP 503", failure.cause?.message)
        val msg = failure.cause?.message.orEmpty()
        assertFalse(msg.contains(link))
        assertFalse(msg.contains("PRIVATE KEY"))
        assertFalse(msg.contains("CERTIFICATE REQUEST"))
    }

    @Test
    fun malformedSuccessResponseThrowsSslExceptionAndDoesNotOpenLaterCandidate() {
        val fixture = EphemeralTlsFixture.generate()
        val serverSocket = fixture.createServerSslServerSocket(0, needClientAuth = false).apply { soTimeout = 10_000 }
        val port = serverSocket.localPort
        val serverDone = CountDownLatch(1)
        Thread {
            try {
                (serverSocket.accept() as SSLSocket).use { sock ->
                    sock.soTimeout = 10_000
                    sock.startHandshake()
                    val input = BufferedInputStream(sock.getInputStream())
                    val output = BufferedOutputStream(sock.getOutputStream())
                    val req = readNextStreamFrame(input, output)!!
                    val resp = "HTTP/1.1 200 OK\r\nContent-Length: 1\r\n\r\n{".toByteArray(Charsets.US_ASCII)
                    output.write(encodeFrame(req.streamId, FLAG_DATA or FLAG_CLOSE, resp))
                    output.flush()
                    Thread.sleep(50)
                }
            } catch (_: Exception) {
            } finally {
                runCatching { serverSocket.close() }
                serverDone.countDown()
            }
        }.apply { isDaemon = true; start() }

        val link = directPairLinkForTest(
            port = port,
            caDer = certificateFromPem(fixture.caCertPem).encoded,
            ips = listOf(byteArrayOf(127, 0, 0, 1), byteArrayOf(127, 0, 0, 2)),
        )
        assertFailsWith<SSLException> {
            pairAndProbeInternal(
                pairLink = link,
                deviceLabel = "test phone",
                credentialStore = NoOpCredentialStore,
                identityStore = NoOpIdentityStore,
                endpointStore = NoOpEndpointStore,
                localInterfaces = emptyList(),
            )
        }
        assertTrue(serverDone.await(5, TimeUnit.SECONDS))
    }

    private fun pairLink(ips: List<ByteArray>, port: Int = 7657): String {
        val bytes = ByteArray(37 + 4 * ips.size)
        bytes[0] = 0x05
        bytes[1] = 0x01
        bytes[2] = ips.size.toByte()
        bytes[3] = ((port shr 8) and 0xff).toByte()
        bytes[4] = (port and 0xff).toByte()
        ips.forEachIndexed { index, ip -> ip.copyInto(bytes, 5 + 4 * index) }
        ByteArray(16) { 0x11 }.copyInto(bytes, 5 + 4 * ips.size)
        sha256(byteArrayOf(1, 2, 3)).copyInto(bytes, 5 + 4 * ips.size + 16, 0, 16)
        return "https://go.solstone.app/p#${encodeCrockford(bytes)}"
    }

    private fun v04PairLink(ip: ByteArray, port: Int = 7657): String {
        val bytes = ByteArray(40)
        bytes[0] = 0x04
        bytes[1] = 0x01
        ip.copyInto(bytes, 2)
        bytes[6] = ((port shr 8) and 0xff).toByte()
        bytes[7] = (port and 0xff).toByte()
        ByteArray(16) { 0x11 }.copyInto(bytes, 8)
        sha256(byteArrayOf(1, 2, 3)).copyInto(bytes, 24, 0, 16)
        return "https://go.solstone.app/p#${encodeCrockford(bytes)}"
    }

    private fun encodeCrockford(bytes: ByteArray): String {
        val alphabet = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
        val output = StringBuilder()
        var buffer = 0
        var bits = 0
        bytes.forEach { raw ->
            buffer = (buffer shl 8) or (raw.toInt() and 0xff)
            bits += 8
            while (bits >= 5) {
                bits -= 5
                output.append(alphabet[(buffer shr bits) and 31])
                buffer = buffer and ((1 shl bits) - 1)
            }
        }
        if (bits > 0) output.append(alphabet[(buffer shl (5 - bits)) and 31])
        return output.toString()
    }
}
