// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.pl.transport.conscrypt

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.solstone.core.crypto.jidFromSpkiDer
import app.solstone.core.identity.ClientCredential
import app.solstone.core.pl.ALERT_CERTIFICATE_REQUIRED
import app.solstone.core.pl.DirectEndpoint
import app.solstone.core.pl.HandshakeFailure
import app.solstone.core.pl.JournalRefusalException
import app.solstone.core.pl.journalRefusalIn
import app.solstone.core.pl.unknownJournalIn
import app.solstone.platform.identity.file.AndroidKeyStoreProtector
import app.solstone.platform.identity.file.FileClientCredentialStore
import java.io.File
import java.security.cert.CertificateFactory
import javax.net.ssl.SSLException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The refusal rule, unknown-journal attribution, direct-pair window-closed behavior, and
 * pre-migration Keystore credential loading on the real Android JNI `libsolstone_mobile.so`
 * (`rustls` + `aws-lc-rs`) stack against an in-process TLS 1.3 server.
 */
@RunWith(AndroidJUnit4::class)
class RustSplRefusalInstrumentedTest {
    private lateinit var pki: TestJournalPki
    private val servers = mutableListOf<ChosenAlertTlsServer>()

    @Before
    fun setUp() {
        pki = TestJournalPki.generate()
    }

    @After
    fun tearDown() {
        servers.forEach { it.close() }
    }

    private fun run(ending: ChosenAlertTlsServer.Ending): Pair<DialResult, RecordingVerdicts> {
        val server = ChosenAlertTlsServer(listOf(pki.serverDer, pki.caDer), pki.serverKeys).also { servers += it }
        val heard = RecordingVerdicts()
        val done = server.serveOnce(ending)
        val result = dialDirect(server.port, pki.credential, heard)
        ChosenAlertTlsServer.await(done) { "client saw ${result.error?.stackTraceToString()}" }
        return result to heard
    }

    @Test
    fun alertsAfterTheClientFinishedClassifyOnRustSpl() {
        val expected = listOf(
            49 to HandshakeFailure.TLS_ACCESS_DENIED,
            46 to HandshakeFailure.TLS_CERTIFICATE_UNKNOWN,
            80 to HandshakeFailure.TLS_REFUSED,
            200 to HandshakeFailure.TLS_REFUSED,
        )
        for ((code, failure) in expected) {
            val (result, heard) = run(ChosenAlertTlsServer.Ending.AlertAfterClientFinished(code))
            val context = "direct alert $code: ${result.error}"
            assertEquals(context, failure, result.failure)
            assertTrue(context, result.error is JournalRefusalException)
            assertEquals(context, listOf("refused $failure ${result.alertCode}"), heard.heard)
            assertEquals(context, code, result.alertCode)
        }
    }

    @Test
    fun anAccessDeniedBeforeTheClientFinishedIsUnreachableOnRustSpl() {
        val (result, heard) = run(ChosenAlertTlsServer.Ending.AlertBeforeClientFinished(49))
        assertEquals("${result.error}", HandshakeFailure.UNREACHABLE, result.failure)
        assertTrue(heard.heard.isEmpty())
    }

    @Test
    fun aResetOrACloseNotifyBeforeAnyAnswerIsUnreachableOnRustSpl() {
        for (ending in listOf(
            ChosenAlertTlsServer.Ending.ResetAfterHandshake,
            ChosenAlertTlsServer.Ending.CloseNotifyAfterHandshake,
        )) {
            val (result, heard) = run(ending)
            assertEquals("$ending: ${result.error}", HandshakeFailure.UNREACHABLE, result.failure)
            assertTrue("$ending", heard.heard.isEmpty())
        }
    }

    @Test
    fun wrongCaIsUnknownJournalWithClaimAndExpiredChainIsUnreachableOnRustSpl() {
        val other = TestJournalPki.generate()
        val wrongCaServer = ChosenAlertTlsServer(listOf(other.serverDer, other.caDer), other.serverKeys)
            .also { servers += it }
        val done1 = wrongCaServer.serveOnce(ChosenAlertTlsServer.Ending.CloseNotifyAfterHandshake)
        val heard1 = RecordingVerdicts()
        val res1 = dialDirect(wrongCaServer.port, pki.credential, heard1)
        ChosenAlertTlsServer.await(done1)
        assertEquals(HandshakeFailure.UNKNOWN_JOURNAL, res1.failure)
        val unknown = unknownJournalIn(res1.error!!)
        assertNotNull(unknown)
        assertEquals("127.0.0.1:${wrongCaServer.port}", unknown!!.address)
        val cert = CertificateFactory.getInstance("X.509")
            .generateCertificate(other.caDer.inputStream()) as java.security.cert.X509Certificate
        assertEquals(jidFromSpkiDer(cert.publicKey.encoded), unknown.claimedJournalId)
        assertTrue(heard1.heard.isEmpty())

        val (expiredKeys, expiredDer) = pki.expiredServer()
        val expiredServer = ChosenAlertTlsServer(listOf(expiredDer, pki.caDer), expiredKeys)
            .also { servers += it }
        val done2 = expiredServer.serveOnce(ChosenAlertTlsServer.Ending.CloseNotifyAfterHandshake)
        val res2 = dialDirect(expiredServer.port, pki.credential, null)
        ChosenAlertTlsServer.await(done2)
        assertEquals(HandshakeFailure.UNREACHABLE, res2.failure)
        assertNull(unknownJournalIn(res2.error!!))
    }

    @Test
    fun directPairingCertificateRequiredAfterClientFinishedIsCodeExpiredOnRustSpl() {
        repeat(10) { runIndex ->
            val server = ChosenAlertTlsServer(listOf(pki.serverDer, pki.caDer), pki.serverKeys).also { servers += it }
            val done = server.serveOnce(ChosenAlertTlsServer.Ending.AlertAfterClientFinished(ALERT_CERTIFICATE_REQUIRED))
            val link = directPairLinkForTest(
                port = server.port,
                caDer = pki.caDer,
                ips = listOf(byteArrayOf(127, 0, 0, 1), byteArrayOf(127, 0, 0, 2)),
            )
            var thrown: Throwable? = null
            try {
                pairAndProbe(
                    pairLink = link,
                    deviceLabel = "test phone",
                    credentialStore = NoOpCredentialStore,
                    identityStore = NoOpIdentityStore,
                    endpointStore = NoOpEndpointStore,
                )
                fail("run $runIndex: expected DirectPairCodeExpiredException")
            } catch (t: Throwable) {
                thrown = t
            } finally {
                ChosenAlertTlsServer.await(done) { "run $runIndex saw ${thrown?.stackTraceToString()}" }
            }
            assertTrue("run $runIndex saw $thrown", thrown is DirectPairCodeExpiredException)
            assertEquals("run $runIndex", ALERT_CERTIFICATE_REQUIRED, journalRefusalIn(thrown!!)?.alertCode)
        }
    }

    @Test
    fun directPairingNonWindowClosedEndingsDoNotClassifyAsCodeExpiredOnRustSpl() {
        val ordinaryEndings = listOf(
            ChosenAlertTlsServer.Ending.AlertBeforeClientFinished(ALERT_CERTIFICATE_REQUIRED),
            ChosenAlertTlsServer.Ending.AlertAfterClientFinished(49),
            ChosenAlertTlsServer.Ending.AlertAfterClientFinished(80),
            ChosenAlertTlsServer.Ending.CloseNotifyAfterHandshake,
            ChosenAlertTlsServer.Ending.ResetAfterHandshake,
        )
        for (ending in ordinaryEndings) {
            val server = ChosenAlertTlsServer(listOf(pki.serverDer, pki.caDer), pki.serverKeys).also { servers += it }
            val done = server.serveOnce(ending)
            val link = directPairLinkForTest(port = server.port, caDer = pki.caDer)
            var thrown: Throwable? = null
            try {
                pairAndProbe(
                    pairLink = link,
                    deviceLabel = "test phone",
                    credentialStore = NoOpCredentialStore,
                    identityStore = NoOpIdentityStore,
                    endpointStore = NoOpEndpointStore,
                )
                fail("$ending: expected failure")
            } catch (t: Throwable) {
                thrown = t
            } finally {
                ChosenAlertTlsServer.await(done) { "$ending saw ${thrown?.stackTraceToString()}" }
            }
            assertTrue("$ending saw $thrown", thrown is DirectPairEndpointException)
            assertNull("$ending leaked refusal: $thrown", journalRefusalIn(thrown!!))
            if (ending is ChosenAlertTlsServer.Ending.AlertAfterClientFinished) {
                assertTrue("$ending cause was ${thrown.cause}", thrown.cause is SSLException)
            }
        }

        val other = TestJournalPki.generate()
        val wrongCaServer = ChosenAlertTlsServer(listOf(other.serverDer, other.caDer), other.serverKeys)
            .also { servers += it }
        val wrongCaDone = wrongCaServer.serveOnce(
            ChosenAlertTlsServer.Ending.AlertAfterClientFinished(ALERT_CERTIFICATE_REQUIRED),
        )
        val wrongCaLink = directPairLinkForTest(port = wrongCaServer.port, caDer = pki.caDer)
        var wrongCaThrown: Throwable? = null
        try {
            pairAndProbe(
                pairLink = wrongCaLink,
                deviceLabel = "test phone",
                credentialStore = NoOpCredentialStore,
                identityStore = NoOpIdentityStore,
                endpointStore = NoOpEndpointStore,
            )
            fail("wrong CA peer: expected DirectPairNotVerifiedException")
        } catch (t: Throwable) {
            wrongCaThrown = t
        } finally {
            ChosenAlertTlsServer.await(wrongCaDone) { "wrong CA saw ${wrongCaThrown?.stackTraceToString()}" }
        }
        assertTrue("wrong CA saw $wrongCaThrown", wrongCaThrown is DirectPairNotVerifiedException)
    }

    @Test
    fun preMigrationKeystoreWrappedCredentialAuthenticatesOverRustSpl() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val dir = File(ctx.cacheDir, "pre-migration-cred-${System.nanoTime()}").apply { mkdirs() }
        val credFile = File(dir, "credential.pem")
        try {
            val store = FileClientCredentialStore(credFile, AndroidKeyStoreProtector())
            store.save(pki.credential)
            val loaded: ClientCredential = requireNotNull(store.load())
            assertEquals(pki.credential, loaded)

            // Verify the loaded Keystore-wrapped credential completes mTLS on Rust SPL.
            val server = ChosenAlertTlsServer(listOf(pki.serverDer, pki.caDer), pki.serverKeys)
                .also { servers += it }
            val done = server.serveOnce(ChosenAlertTlsServer.Ending.AlertAfterClientFinished(49))
            val result = dialDirect(server.port, loaded, RecordingVerdicts())
            ChosenAlertTlsServer.await(done)
            // Reaching post-Finished alert 49 proves Rust loaded the Keystore-persisted client
            // key & cert chain, verified the server against the pinned CA, and sent client mTLS.
            assertEquals(HandshakeFailure.TLS_ACCESS_DENIED, result.failure)
            assertEquals(49, result.alertCode)
        } finally {
            dir.deleteRecursively()
        }
    }
}
