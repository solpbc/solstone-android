// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.glasses

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.WorkInfo
import androidx.work.WorkManager
import app.solstone.core.model.IdentityState
import app.solstone.core.observer.INGEST_PATH
import app.solstone.core.observer.SEGMENTS_PATH
import app.solstone.core.pl.HttpResponse
import app.solstone.core.pl.PlHttpClient
import app.solstone.core.pl.RelayPairLink
import app.solstone.core.sources.GLASSES_STREAM
import app.solstone.core.sources.MAIN_STREAM
import app.solstone.observer.harness.RealPairProbe
import app.solstone.observer.harness.RealRelayPairProbe
import app.solstone.platform.persistence.room.SolstonePersistenceDatabase
import app.solstone.platform.persistence.room.openSolstonePersistenceDatabase
import app.solstone.platform.pl.transport.conscrypt.HttpsPoster
import app.solstone.platform.pl.transport.conscrypt.RelayDialSession
import app.solstone.platform.pl.transport.conscrypt.RelayPairDialer
import app.solstone.platform.work.SyncScheduler
import app.solstone.platform.work.plStoreDir
import app.solstone.platform.work.syncStores
import app.solstone.testing.FLAG_CLOSE
import app.solstone.testing.FLAG_DATA
import app.solstone.testing.FLAG_OPEN
import app.solstone.testing.JournalLoopbackStandIn
import app.solstone.testing.encodeFrame
import app.solstone.testing.indexOf
import app.solstone.testing.readRawMuxFrame
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.net.URL
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

@RunWith(AndroidJUnit4::class)
class GlassesRealOptOutPairingSendTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var standIn: JournalLoopbackStandIn
    private lateinit var spoolDir: File
    private lateinit var db: SolstonePersistenceDatabase

    @Before
    fun setUp() {
        standIn = JournalLoopbackStandIn()
        val wm = WorkManager.getInstance(context)
        val workNames = listOf("solstone-sync-now", "solstone-sync-after-confirm", "solstone-sync-periodic")
        workNames.forEach { wm.cancelUniqueWork(it) }
        val deadline = System.currentTimeMillis() + 10_000L
        while (System.currentTimeMillis() < deadline) {
            val anyRunning = workNames.any { name ->
                wm.getWorkInfosForUniqueWork(name).get().any { it.state == WorkInfo.State.RUNNING }
            }
            if (!anyRunning) break
            Thread.sleep(50)
        }
        val stillRunning = workNames.filter { name ->
            wm.getWorkInfosForUniqueWork(name).get().any { it.state == WorkInfo.State.RUNNING }
        }
        assertTrue("WorkManager works still RUNNING after cancellation timeout: $stillRunning", stillRunning.isEmpty())

        spoolDir = File(context.filesDir, "spool").apply {
            deleteRecursively()
            mkdirs()
        }
        db = openSolstonePersistenceDatabase(context)
        db.clearAllTables()
        plStoreDir(context).deleteRecursively()
        plStoreDir(context).mkdirs()
    }

    @After
    fun tearDown() {
        standIn.close()
        db.close()
    }

    private fun buildStandInSslContext(caCert: X509Certificate): SSLContext {
        val trustStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setCertificateEntry("ca", caCert)
        }
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
            init(trustStore)
        }
        val trustManager = tmf.trustManagers.filterIsInstance<X509TrustManager>().first()
        return SSLContext.getInstance("TLS").apply {
            init(null, arrayOf(trustManager), SecureRandom())
        }
    }

    private fun standInHttpsPoster(sslContext: SSLContext): HttpsPoster = HttpsPoster { url, body, headers ->
        val conn = (URL(url).openConnection() as HttpsURLConnection).apply {
            sslSocketFactory = sslContext.socketFactory
            hostnameVerifier = HostnameVerifier { _, _ -> true }
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 5_000
            readTimeout = 5_000
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
        }
        try {
            conn.outputStream.use { it.write(body) }
            val status = conn.responseCode
            val stream = if (status in 200..399) conn.inputStream else conn.errorStream
            val respBytes = stream?.use { it.readBytes() } ?: ByteArray(0)
            HttpResponse(status, emptyMap(), respBytes)
        } finally {
            conn.disconnect()
        }
    }

    private fun standInRelayPairDialer(sslContext: SSLContext): RelayPairDialer = RelayPairDialer { host, port, _ ->
        val socket = (sslContext.socketFactory.createSocket() as SSLSocket).apply {
            enabledProtocols = arrayOf("TLSv1.3")
            soTimeout = 10_000
            connect(InetSocketAddress(host, port), 5_000)
            startHandshake()
        }
        val chain = socket.session.peerCertificates.map { it.encoded }
        val client = object : PlHttpClient {
            override fun request(
                method: String,
                path: String,
                headers: Map<String, String>,
                body: ByteArray?,
                maxResponseBytes: Int,
            ): HttpResponse {
                val payload = body ?: ByteArray(0)
                val reqHead = buildString {
                    append("$method $path HTTP/1.1\r\n")
                    append("Host: spl.local\r\n")
                    headers.forEach { (k, v) -> append("$k: $v\r\n") }
                    append("Content-Length: ${payload.size}\r\n\r\n")
                }.toByteArray(Charsets.US_ASCII)
                socket.outputStream.write(encodeFrame(1, FLAG_OPEN or FLAG_DATA or FLAG_CLOSE, reqHead + payload))
                socket.outputStream.flush()
                val assembled = ByteArrayOutputStream()
                while (true) {
                    val frame = readRawMuxFrame(socket.inputStream) ?: break
                    if (frame.streamId == 1) {
                        assembled.write(frame.payload)
                        if ((frame.flags and FLAG_CLOSE) != 0) break
                    }
                }
                val raw = assembled.toByteArray()
                val marker = "\r\n\r\n".toByteArray(Charsets.US_ASCII)
                val split = indexOf(raw, marker)
                val headStr = String(raw, 0, split, Charsets.ISO_8859_1)
                val status = headStr.substringBefore("\r\n").split(" ")[1].toInt()
                val respBody = raw.copyOfRange(split + marker.size, raw.size)
                return HttpResponse(status, emptyMap(), respBody)
            }
        }
        object : RelayDialSession {
            override val client: PlHttpClient = client
            override val peerLeafCertificateDer: ByteArray? = chain.firstOrNull()
            override val peerCertificateChainDer: List<ByteArray> = chain
            override fun close() = socket.close()
        }
    }

    @Test
    fun realDirectPairAndWorkManagerSyncSendsWithoutConfirmation() {
        seedGlassesSegments(db, spoolDir, MAIN_STREAM, standIn.instanceId)
        val stores = syncStores(context)
        val pairProbe = RealPairProbe(
            credentialStore = stores.credentialStore,
            identityStore = stores.identityStore,
            endpointStore = stores.endpointStore,
            journalVersionStore = stores.journalVersionStore,
            coordinator = stores.journalVersionCoordinator,
            mutator = stores.identityMutator,
            relayAccessCoordinator = stores.relayAccessCoordinator,
            journalMarkStore = stores.journalMarkStore,
            journalIdentityCoordinator = stores.journalIdentityCoordinator,
            publisher = stores.publisher,
            confirmation = stores.journalConfirmationStore,
        )

        val probeResult = pairProbe.pairAndProbe(standIn.pairLink(), "solstone glasses")
        assertEquals(200, probeResult.pairStatus)

        SyncScheduler.enqueueNow(context, GLASSES_STREAM)
        waitForGlassesSegmentsEvicted(db)

        assertTrue(standIn.recordedRequests.any { it.method == "GET" && it.path.startsWith(SEGMENTS_PATH) })
        assertTrue(standIn.recordedRequests.any { it.method == "POST" && it.path == INGEST_PATH })
    }

    @Test
    fun directStatusProbeThrowsAfterCommitPairingPersistsAndSyncSends() {
        standIn.dropStatusProbe = true
        seedGlassesSegments(db, spoolDir, MAIN_STREAM, standIn.instanceId)
        val stores = syncStores(context)
        val pairProbe = RealPairProbe(
            credentialStore = stores.credentialStore,
            identityStore = stores.identityStore,
            endpointStore = stores.endpointStore,
            journalVersionStore = stores.journalVersionStore,
            coordinator = stores.journalVersionCoordinator,
            mutator = stores.identityMutator,
            relayAccessCoordinator = stores.relayAccessCoordinator,
            journalMarkStore = stores.journalMarkStore,
            journalIdentityCoordinator = stores.journalIdentityCoordinator,
            publisher = stores.publisher,
            confirmation = stores.journalConfirmationStore,
        )

        try {
            pairProbe.pairAndProbe(standIn.pairLink(), "solstone glasses")
        } catch (_: Exception) {
        }

        assertEquals(IdentityState.PAIRED, stores.identityMutator.current()?.state)

        standIn.dropStatusProbe = false
        SyncScheduler.enqueueNow(context, GLASSES_STREAM)
        waitForGlassesSegmentsEvicted(db)

        assertTrue(standIn.recordedRequests.any { it.method == "GET" && it.path.startsWith(SEGMENTS_PATH) })
        assertTrue(standIn.recordedRequests.any { it.method == "POST" && it.path == INGEST_PATH })
    }

    @Test
    fun relayEnrollFailsPairingPersistsAndSyncSends() {
        standIn.relayEnrollStatus = 503
        seedGlassesSegments(db, spoolDir, MAIN_STREAM, standIn.instanceId)
        val stores = syncStores(context)
        val standInSsl = buildStandInSslContext(standIn.caCert)
        val relayPairProbe = RealRelayPairProbe(
            credentialStore = stores.credentialStore,
            identityStore = stores.identityStore,
            journalVersionStore = stores.journalVersionStore,
            coordinator = stores.journalVersionCoordinator,
            mutator = stores.identityMutator,
            relayAccessCoordinator = stores.relayAccessCoordinator,
            endpointStore = stores.endpointStore,
            journalMarkStore = stores.journalMarkStore,
            journalIdentityCoordinator = stores.journalIdentityCoordinator,
            publisher = stores.publisher,
            confirmation = stores.journalConfirmationStore,
            poster = standInHttpsPoster(standInSsl),
            dialer = standInRelayPairDialer(standInSsl),
        )

        val relayLink = RelayPairLink(
            s = ByteArray(8) { 1 },
            caFpSpki = standIn.caPinSpki,
            relayOrigin = "https://127.0.0.1:${standIn.port}",
        )
        try {
            relayPairProbe.pairOverRelay(relayLink, "solstone glasses")
        } catch (_: Exception) {
        }

        assertEquals(IdentityState.PAIRED, stores.identityMutator.current()?.state)

        SyncScheduler.enqueueNow(context, GLASSES_STREAM)
        waitForGlassesSegmentsEvicted(db)

        assertTrue(standIn.recordedRequests.any { it.method == "GET" && it.path.startsWith(SEGMENTS_PATH) })
        assertTrue(standIn.recordedRequests.any { it.method == "POST" && it.path == INGEST_PATH })
    }
}
