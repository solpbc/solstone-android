// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.pl.transport.conscrypt

import app.solstone.core.pl.ALERT_CERTIFICATE_REQUIRED
import app.solstone.core.pl.ByteDuplex
import app.solstone.core.pl.DialOutcome
import app.solstone.core.pl.DirectEndpoint
import app.solstone.core.pl.FLAG_PING
import app.solstone.core.pl.LocalIPv4Interface
import app.solstone.core.pl.MuxSession
import app.solstone.core.pl.VerdictWindowDuplex
import app.solstone.core.pl.encodeFrame
import app.solstone.core.pl.journalRefusalIn
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLProtocolException
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull

/**
 * Direct pairing against a journal with no open pairing window (`proto/session.md` § 7), on the
 * host JVM (JSSE). The same TLS 1.3 cases run on Conscrypt in [ConscryptRefusalInstrumentedTest].
 */
class DirectPairWindowClosedHostTest {
    private val pki = TestJournalPki.generate()
    private val servers = mutableListOf<ChosenAlertTlsServer>()

    @AfterTest
    fun tearDown() {
        servers.forEach { it.close() }
    }

    private fun journal() =
        ChosenAlertTlsServer(listOf(pki.serverDer, pki.caDer), pki.serverKeys).also { servers += it }

    // Falsified by leaving certificate_required (116) unclassified on direct pairing or by keeping
    // the candidate loop going after the journal answered with a closed window.
    @Test
    fun certificateRequiredAfterClientFinishedIsCodeExpiredAndShortCircuitsCandidates() {
        val server = journal()
        val done = server.serveOnce(ChosenAlertTlsServer.Ending.AlertAfterClientFinished(ALERT_CERTIFICATE_REQUIRED))
        val events = mutableListOf<Pair<DirectEndpoint, DialOutcome>>()
        val link = directPairLinkForTest(
            port = server.port,
            caDer = pki.caDer,
            ips = listOf(byteArrayOf(127, 0, 0, 1), byteArrayOf(127, 0, 0, 2)),
        )

        val failure = assertFailsWith<DirectPairCodeExpiredException> {
            pairAndProbe(
                pairLink = link,
                deviceLabel = "test phone",
                credentialStore = NoOpCredentialStore,
                identityStore = NoOpIdentityStore,
                endpointStore = NoOpEndpointStore,
                onDialOutcome = { ep, outcome -> events += ep to outcome },
            )
        }
        ChosenAlertTlsServer.await(done)

        assertEquals("127.0.0.1", failure.endpointHost)
        assertEquals(server.port, failure.endpointPort)
        assertEquals(ALERT_CERTIFICATE_REQUIRED, journalRefusalIn(failure)?.alertCode)
        assertEquals(listOf(DirectEndpoint("127.0.0.1", server.port) to DialOutcome.CONNECTED), events)
    }

    // Falsified by naming an alert received before this client confirmed the journal against the
    // pairing link's CA pin and sent Client Finished.
    @Test
    fun certificateRequiredBeforeClientFinishedIsOrdinaryFailure() {
        val server = journal()
        val done = server.serveOnce(ChosenAlertTlsServer.Ending.AlertBeforeClientFinished(ALERT_CERTIFICATE_REQUIRED))
        val link = directPairLinkForTest(port = server.port, caDer = pki.caDer)

        val failure = assertFailsWith<DirectPairEndpointException> {
            pairAndProbe(
                pairLink = link,
                deviceLabel = "test phone",
                credentialStore = NoOpCredentialStore,
                identityStore = NoOpIdentityStore,
                endpointStore = NoOpEndpointStore,
            )
        }
        ChosenAlertTlsServer.await(done)

        assertIs<SSLException>(failure.cause)
        assertNull(journalRefusalIn(failure))
    }

    // Falsified by checking the CA pin only after startHandshake(): a peer with a different CA
    // must fail inside the handshake before Client Finished is ever sent.
    @Test
    fun wrongCaPinPeerSendingCertificateRequiredIsNotVerified() {
        val other = TestJournalPki.generate()
        val server = ChosenAlertTlsServer(listOf(other.serverDer, other.caDer), other.serverKeys)
            .also { servers += it }
        val done = server.serveOnce(ChosenAlertTlsServer.Ending.AlertAfterClientFinished(ALERT_CERTIFICATE_REQUIRED))
        val link = directPairLinkForTest(port = server.port, caDer = pki.caDer)

        val failure = assertFailsWith<DirectPairNotVerifiedException> {
            pairAndProbe(
                pairLink = link,
                deviceLabel = "test phone",
                credentialStore = NoOpCredentialStore,
                identityStore = NoOpIdentityStore,
                endpointStore = NoOpEndpointStore,
            )
        }
        ChosenAlertTlsServer.await(done)

        assertEquals("127.0.0.1", failure.endpointHost)
        assertEquals(server.port, failure.endpointPort)
    }

    // Falsified by classifying any alert other than certificate_required (116) as a closed window,
    // or by leaking JournalRefusalException out of direct pairing.
    @Test
    fun otherAlertsAfterClientFinishedRemainOrdinaryFailures() {
        for (code in listOf(49, 46, 80, 200)) {
            val server = journal()
            val done = server.serveOnce(ChosenAlertTlsServer.Ending.AlertAfterClientFinished(code))
            val link = directPairLinkForTest(port = server.port, caDer = pki.caDer)

            val failure = assertFailsWith<DirectPairEndpointException>("alert $code") {
                pairAndProbe(
                    pairLink = link,
                    deviceLabel = "test phone",
                    credentialStore = NoOpCredentialStore,
                    identityStore = NoOpIdentityStore,
                    endpointStore = NoOpEndpointStore,
                )
            }
            ChosenAlertTlsServer.await(done)

            assertIs<SSLException>(failure.cause, "alert $code")
            assertNull(journalRefusalIn(failure), "alert $code")
        }
    }

    // Falsified by treating a clean close or TCP reset before any data as a closed pairing window.
    @Test
    fun closeNotifyAndResetAfterClientFinishedRemainOrdinaryFailures() {
        for (ending in listOf(
            ChosenAlertTlsServer.Ending.CloseNotifyAfterHandshake,
            ChosenAlertTlsServer.Ending.ResetAfterHandshake,
        )) {
            val server = journal()
            val done = server.serveOnce(ending)
            val link = directPairLinkForTest(port = server.port, caDer = pki.caDer)

            val failure = assertFailsWith<DirectPairEndpointException>("$ending") {
                pairAndProbe(
                    pairLink = link,
                    deviceLabel = "test phone",
                    credentialStore = NoOpCredentialStore,
                    identityStore = NoOpIdentityStore,
                    endpointStore = NoOpEndpointStore,
                )
            }
            ChosenAlertTlsServer.await(done)

            assertNull(journalRefusalIn(failure), "$ending")
        }
    }

    // Falsified by classifying certificate_required after the journal already sent application data.
    @Test
    fun certificateRequiredAfterFirstApplicationByteRemainsOrdinaryFailure() {
        val pingFrame = encodeFrame(0, FLAG_PING, ByteArray(8) { it.toByte() })
        var pingOffset = 0
        val duplex = object : ByteDuplex {
            override val input: InputStream = object : InputStream() {
                override fun read(): Int {
                    val b = ByteArray(1)
                    val n = read(b, 0, 1)
                    return if (n < 0) -1 else b[0].toInt() and 0xff
                }

                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (pingOffset < pingFrame.size) {
                        val n = minOf(len, pingFrame.size - pingOffset)
                        pingFrame.copyInto(b, off, pingOffset, pingOffset + n)
                        pingOffset += n
                        return n
                    }
                    throw SSLProtocolException("Received fatal alert: certificate_required")
                }
            }
            override val output: OutputStream = ByteArrayOutputStream()
            override fun close() = Unit
        }
        val link = directPairLinkForTest(port = 7657, caDer = pki.caDer)

        val failure = assertFailsWith<DirectPairEndpointException> {
            pairAndProbe(
                pairLink = link,
                deviceLabel = "test phone",
                credentialStore = NoOpCredentialStore,
                identityStore = NoOpIdentityStore,
                endpointStore = NoOpEndpointStore,
                sessionOpener = { _, _ ->
                    CertlessSession(MuxSession(VerdictWindowDuplex(duplex, listener = null)), true, pki.serverDer)
                },
                localInterfaces = listOf(LocalIPv4Interface("127.0.0.1", 8)),
            )
        }

        assertEquals(pingFrame.size, pingOffset)
        assertIs<SSLProtocolException>(failure.cause)
        assertNull(journalRefusalIn(failure))
    }

    // Falsified by losing the certificate_required alert when the client's request write races the
    // journal closing the connection after sending the alert.
    @Test
    fun certificateRequiredRacingWriteFailureStillThrowsCodeExpired() {
        val duplex = object : ByteDuplex {
            override val input: InputStream = object : InputStream() {
                override fun read(): Int =
                    throw SSLProtocolException("Received fatal alert: certificate_required")

                override fun read(b: ByteArray, off: Int, len: Int): Int =
                    throw SSLProtocolException("Received fatal alert: certificate_required")
            }
            override val output: OutputStream = object : OutputStream() {
                override fun write(b: Int) = throw SocketException("Broken pipe")
                override fun write(b: ByteArray, off: Int, len: Int) = throw SocketException("Broken pipe")
            }
            override fun close() = Unit
        }
        val link = directPairLinkForTest(port = 7657, caDer = pki.caDer)

        val failure = assertFailsWith<DirectPairCodeExpiredException> {
            pairAndProbe(
                pairLink = link,
                deviceLabel = "test phone",
                credentialStore = NoOpCredentialStore,
                identityStore = NoOpIdentityStore,
                endpointStore = NoOpEndpointStore,
                sessionOpener = { _, _ ->
                    CertlessSession(MuxSession(VerdictWindowDuplex(duplex, listener = null)), true, pki.serverDer)
                },
                localInterfaces = listOf(LocalIPv4Interface("127.0.0.1", 8)),
            )
        }

        assertEquals(ALERT_CERTIFICATE_REQUIRED, journalRefusalIn(failure)?.alertCode)
    }
}
