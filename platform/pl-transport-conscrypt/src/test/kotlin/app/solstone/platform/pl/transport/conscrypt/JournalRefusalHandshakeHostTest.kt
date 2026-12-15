// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.pl.transport.conscrypt

import app.solstone.core.crypto.jidFromSpkiDer
import app.solstone.core.pl.HandshakeFailure
import app.solstone.core.pl.HandshakeRefusalTracker
import app.solstone.core.pl.HandshakeStop
import app.solstone.core.pl.JournalRefusalException
import app.solstone.core.pl.JournalVerdictListener
import app.solstone.core.pl.REFUSAL_LIMIT
import app.solstone.core.pl.REFUSAL_SPACING_MILLIS
import app.solstone.core.pl.RefusalRecord
import app.solstone.core.pl.RefusalRecordRead
import app.solstone.core.pl.RefusalRecordStore
import app.solstone.core.pl.unknownJournalIn
import java.security.cert.CertificateFactory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The refusal rule against a real TLS 1.3 server on the host JVM, running through the shared
 * Rust SPL transport (`rustls` + `aws-lc-rs`) over JNI. The same cases run on Android in
 * [RustSplRefusalInstrumentedTest].
 */
class JournalRefusalHandshakeHostTest {
    private val pki = TestJournalPki.generate()
    private val servers = mutableListOf<ChosenAlertTlsServer>()

    @AfterTest
    fun tearDown() {
        servers.forEach { it.close() }
    }

    private fun journal(finishAfterEnding: Boolean = false) =
        ChosenAlertTlsServer(listOf(pki.serverDer, pki.caDer), pki.serverKeys, finishAfterEnding).also { servers += it }

    @Test
    fun anAlertAfterTheClientFinishedIsTheJournalsVerdict() {
        val expected = mapOf(
            49 to HandshakeFailure.TLS_ACCESS_DENIED,
            46 to HandshakeFailure.TLS_CERTIFICATE_UNKNOWN,
            80 to HandshakeFailure.TLS_REFUSED,
            200 to HandshakeFailure.TLS_REFUSED,
        )
        for ((code, failure) in expected) {
            val server = journal()
            val heard = RecordingVerdicts()
            val done = server.serveOnce(ChosenAlertTlsServer.Ending.AlertAfterClientFinished(code))
            val result = dialDirect(server.port, pki.credential, heard)
            ChosenAlertTlsServer.await(done)
            assertEquals(failure, result.failure, "direct alert $code: ${result.error}")
            assertIs<JournalRefusalException>(result.error, "direct alert $code")
            assertEquals(listOf("refused $failure ${result.alertCode}"), heard.heard, "direct alert $code")
            assertEquals(code, result.alertCode, "direct alert $code")
        }
    }

    @Test
    fun anAccessDeniedBeforeTheClientFinishedIsNotAVerdict() {
        val server = journal()
        val heard = RecordingVerdicts()
        val done = server.serveOnce(ChosenAlertTlsServer.Ending.AlertBeforeClientFinished(49))
        val result = dialDirect(server.port, pki.credential, heard)
        ChosenAlertTlsServer.await(done)
        assertEquals(HandshakeFailure.UNREACHABLE, result.failure, "${result.error}")
        assertTrue(heard.heard.isEmpty())
    }

    @Test
    fun aCloseNotifyOrAResetBeforeAnyAnswerIsUnreachable() {
        for (ending in listOf(
            ChosenAlertTlsServer.Ending.CloseNotifyAfterHandshake,
            ChosenAlertTlsServer.Ending.ResetAfterHandshake,
        )) {
            val server = journal()
            val heard = RecordingVerdicts()
            val done = server.serveOnce(ending)
            val result = dialDirect(server.port, pki.credential, heard)
            ChosenAlertTlsServer.await(done)
            assertEquals(HandshakeFailure.UNREACHABLE, result.failure, "$ending: ${result.error}")
            assertTrue(heard.heard.isEmpty(), "$ending")
        }
    }

    @Test
    fun sevenRefusalsOf80AtTheSpacingStop() {
        var now = 1_000_000_000L
        val tracker = HandshakeRefusalTracker(MemoryRecords(), wallMillis = { now }, monotonicMillis = { now })
        val credential = "sha256:client"
        var stop: HandshakeStop? = null
        repeat(REFUSAL_LIMIT) { index ->
            val server = journal()
            val done = server.serveOnce(ChosenAlertTlsServer.Ending.AlertAfterClientFinished(80))
            val listener = object : JournalVerdictListener {
                override fun onAccepted() = tracker.accepted(credential)
                override fun onRefused(refusal: JournalRefusalException) {
                    stop = tracker.failed(credential, refusal.failure)
                }
            }
            val result = dialDirect(server.port, pki.credential, listener)
            ChosenAlertTlsServer.await(done)
            assertEquals(HandshakeFailure.TLS_REFUSED, result.failure)
            if (index < REFUSAL_LIMIT - 1) assertNull(stop, "stopped after ${index + 1}")
            now += REFUSAL_SPACING_MILLIS
        }
        assertEquals(HandshakeStop.REFUSALS_EXHAUSTED, stop)
        assertEquals(REFUSAL_LIMIT, tracker.current(credential)?.refusals)
    }

    @Test
    fun aPeerWithAnotherCaIsAnUnknownJournalAtItsAddressWithItsClaim() {
        val otherCa = TestJournalPki.p256()
        val otherCaDer = TestJournalPki.issue(otherCa, "other CA", otherCa, "other CA", ca = true, serverAuth = false)
        val otherLeafKeys = TestJournalPki.p256()
        val otherLeaf = TestJournalPki.issue(otherCa, "other CA", otherLeafKeys, "journal", ca = false, serverAuth = true)
        val server = ChosenAlertTlsServer(listOf(otherLeaf, otherCaDer), otherLeafKeys).also { servers += it }
        val done = server.serveOnce(ChosenAlertTlsServer.Ending.CloseNotifyAfterHandshake)
        val heard = RecordingVerdicts()
        val result = dialDirect(server.port, pki.credential, heard)
        ChosenAlertTlsServer.await(done)

        assertEquals(HandshakeFailure.UNKNOWN_JOURNAL, result.failure)
        val unknown = assertNotNull(unknownJournalIn(assertNotNull(result.error)))
        assertEquals("127.0.0.1:${server.port}", unknown.address)
        assertEquals(jidFromSpkiDer(certificate(otherCaDer).publicKey.encoded), unknown.claimedJournalId)
        assertTrue(heard.heard.isEmpty())
    }

    @Test
    fun anExpiredChainToThePinnedCaIsNotAnUnknownJournal() {
        val (keys, expired) = pki.expiredServer()
        val server = ChosenAlertTlsServer(listOf(expired, pki.caDer), keys).also { servers += it }
        val done = server.serveOnce(ChosenAlertTlsServer.Ending.CloseNotifyAfterHandshake)
        val result = dialDirect(server.port, pki.credential, null)
        ChosenAlertTlsServer.await(done)

        assertEquals(HandshakeFailure.UNREACHABLE, result.failure, "${result.error}")
        assertNull(unknownJournalIn(assertNotNull(result.error)))
    }

    @Test
    fun thePairedCaWithoutALeafItSignedFailsClosedWithoutAClaim() {
        // Shared spl-transport rejects [paired_ca] presented as its own leaf via
        // live-peer-binding validation (UNREACHABLE, never counted as a refusal),
        // while [stranger, paired_ca] classifies as UNKNOWN_JOURNAL with no claim.
        val asItsOwnLeaf = ChosenAlertTlsServer(listOf(pki.caDer), pki.caKeys).also { servers += it }
        var done = asItsOwnLeaf.serveOnce(ChosenAlertTlsServer.Ending.CloseNotifyAfterHandshake)
        var result = dialDirect(asItsOwnLeaf.port, pki.credential, null)
        ChosenAlertTlsServer.await(done)
        assertEquals(HandshakeFailure.UNREACHABLE, result.failure, "${result.error}")
        assertNull(unknownJournalIn(assertNotNull(result.error)))

        val strangerKeys = TestJournalPki.p256()
        val stranger = TestJournalPki.issue(strangerKeys, "stranger", strangerKeys, "journal", ca = false, serverAuth = true)
        val beside = ChosenAlertTlsServer(listOf(stranger, pki.caDer), strangerKeys).also { servers += it }
        done = beside.serveOnce(ChosenAlertTlsServer.Ending.CloseNotifyAfterHandshake)
        result = dialDirect(beside.port, pki.credential, null)
        ChosenAlertTlsServer.await(done)
        assertEquals(HandshakeFailure.UNKNOWN_JOURNAL, result.failure, "${result.error}")
        assertNull(assertNotNull(unknownJournalIn(assertNotNull(result.error))).claimedJournalId)
    }

    private fun certificate(der: ByteArray) =
        CertificateFactory.getInstance("X.509").generateCertificate(der.inputStream()) as java.security.cert.X509Certificate

    private class MemoryRecords : RefusalRecordStore {
        private var record: RefusalRecord? = null
        override fun read(): RefusalRecordRead = record?.let { RefusalRecordRead.Present(it) } ?: RefusalRecordRead.Absent
        override fun write(record: RefusalRecord) {
            this.record = record
        }
    }
}
