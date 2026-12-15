// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.pl.transport.conscrypt

import app.solstone.core.pl.ALERT_CERTIFICATE_REQUIRED
import app.solstone.core.pl.DialOutcome
import app.solstone.core.pl.DirectEndpoint
import app.solstone.core.pl.journalRefusalIn
import javax.net.ssl.SSLException
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull

/**
 * Direct pairing against a journal with no open pairing window (`proto/session.md` § 7), running
 * through shared Rust SPL (`rustls` + `aws-lc-rs`) over JNI. The same cases run on Android in
 * [RustSplRefusalInstrumentedTest].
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
}
