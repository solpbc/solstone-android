// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.pl.transport.conscrypt

import app.solstone.core.crypto.jidFromCaPem
import app.solstone.core.identity.ClientCredential
import app.solstone.core.identity.ClientCredentialStore
import app.solstone.core.identity.IdentityStore
import app.solstone.core.identity.PairingGeneration
import app.solstone.core.model.PairedHome
import app.solstone.core.pl.DirectEndpoint
import app.solstone.core.pl.EndpointStore
import app.solstone.core.pl.StreamingBody
import app.solstone.core.pl.browser.BrowserHttpResponse
import app.solstone.core.pl.browser.BrowserRequestBodySource
import app.solstone.core.pl.browser.BrowserResponseSink
import app.solstone.core.pl.browser.JournalBrowserSession
import app.solstone.core.pl.browser.JournalBrowserUpstream
import app.solstone.core.pl.journalMarkFromCaPem
import app.solstone.core.pl.journalMarkFromJid
import app.solstone.core.pl.toJson
import app.solstone.core.rust.PhoneRust
import app.solstone.testing.FLAG_CLOSE
import app.solstone.testing.FLAG_DATA
import app.solstone.testing.FLAG_OPEN
import app.solstone.testing.FLAG_PING
import app.solstone.testing.FLAG_PONG
import app.solstone.testing.FLAG_WINDOW
import app.solstone.testing.INITIAL_SEND_WINDOW
import app.solstone.testing.JournalLoopbackStandIn
import app.solstone.testing.decodeWindowCredit
import app.solstone.testing.encodeFrame
import app.solstone.testing.encodeWindowCredit
import app.solstone.testing.indexOf
import app.solstone.testing.readNextStreamFrame
import app.solstone.testing.readRawMuxFrame
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.net.Socket
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLSocket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * R1-R4 regression checks exercising the real Rust SPL library over JNI across direct mTLS,
 * >1 MiB upload + read-back, Journal Browser headers (Date/Age/103/no default Accept), pure
 * crypto/mark helpers, and direct pair/reconnect lifecycle.
 */
class RustSplRegressionHostTest {
    @Test
    fun r1DirectMtlsOverOneMegabyteUploadAndReadBackRoundTripsByteForByte() {
        val fixture = EphemeralTlsFixture.generate()
        val payloadSize = 1_200_000
        val uploadPayload = ByteArray(payloadSize) { ((it * 31) and 0xff).toByte() }
        val expectedDigest = sha256(uploadPayload)

        val serverSocket = fixture.createServerSslServerSocket(0, needClientAuth = true).apply { soTimeout = 15_000 }
        val serverDone = CountDownLatch(1)
        val serverErr = AtomicReference<Throwable?>(null)

        Thread {
            try {
                (serverSocket.accept() as SSLSocket).use { sock ->
                    sock.soTimeout = 15_000
                    sock.startHandshake()
                    val input = BufferedInputStream(sock.getInputStream())
                    val output = BufferedOutputStream(sock.getOutputStream())

                    // Stream 1: receive >1 MiB upload granting flow-control credit.
                    val open = readNextStreamFrame(input, output)!!
                    val received = ByteArrayOutputStream()
                    val headSplit = indexOf(open.payload, "\r\n\r\n".toByteArray(Charsets.US_ASCII))
                    if (headSplit >= 0 && headSplit + 4 < open.payload.size) {
                        received.write(open.payload, headSplit + 4, open.payload.size - (headSplit + 4))
                    }
                    output.write(encodeFrame(open.streamId, FLAG_WINDOW, encodeWindowCredit(payloadSize + 65_536)))
                    output.flush()
                    var closed = (open.flags and FLAG_CLOSE) != 0
                    while (!closed) {
                        val f = readNextStreamFrame(input, output)!!
                        if ((f.flags and FLAG_DATA) != 0) received.write(f.payload)
                        if ((f.flags and FLAG_CLOSE) != 0) closed = true
                    }
                    val stored = received.toByteArray()
                    assertEquals(payloadSize, stored.size)
                    assertTrue(uploadPayload.contentEquals(stored))
                    output.write(
                        encodeFrame(
                            open.streamId,
                            FLAG_DATA or FLAG_CLOSE,
                            "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nOK".toByteArray(Charsets.US_ASCII),
                        ),
                    )
                    output.flush()

                    // Stream 3: serve >1 MiB read-back honoring SPL/1 FLAG_WINDOW flow control.
                    val getReq = readNextStreamFrame(input, output)!!
                    val getHead = "HTTP/1.1 200 OK\r\nContent-Length: ${stored.size}\r\nContent-Type: application/octet-stream\r\n\r\n"
                        .toByteArray(Charsets.US_ASCII)
                    var sendWindow = INITIAL_SEND_WINDOW.toLong() - getHead.size.toLong()
                    output.write(encodeFrame(getReq.streamId, FLAG_DATA, getHead))
                    var pos = 0
                    while (pos < stored.size) {
                        while (sendWindow <= 0L) {
                            output.flush()
                            val f = readRawMuxFrame(input) ?: break
                            if (f.streamId == 0 && f.flags == FLAG_PING) {
                                output.write(encodeFrame(0, FLAG_PONG, f.payload))
                                output.flush()
                            } else if (f.streamId == getReq.streamId && f.flags == FLAG_WINDOW) {
                                sendWindow += decodeWindowCredit(f.payload)
                            }
                        }
                        val len = minOf(64 * 1024L, (stored.size - pos).toLong(), sendWindow).toInt()
                        if (len <= 0) break
                        val isLast = (pos + len) == stored.size
                        val flags = if (isLast) (FLAG_DATA or FLAG_CLOSE) else FLAG_DATA
                        output.write(encodeFrame(getReq.streamId, flags, stored.copyOfRange(pos, pos + len)))
                        sendWindow -= len.toLong()
                        pos += len
                    }
                    output.flush()
                    Thread.sleep(50)
                }
            } catch (t: Throwable) {
                serverErr.set(t)
            } finally {
                runCatching { serverSocket.close() }
                serverDone.countDown()
            }
        }.apply { isDaemon = true; start() }

        openAuthenticatedClient(DirectEndpoint("127.0.0.1", serverSocket.localPort), fixture.credential).use { client ->
            val body = object : StreamingBody {
                override val contentLength: Long = payloadSize.toLong()
                private var offset = 0
                override fun readChunk(target: ByteArray, offset: Int, length: Int): Int {
                    if (this.offset >= uploadPayload.size) return -1
                    val n = minOf(length, uploadPayload.size - this.offset)
                    System.arraycopy(uploadPayload, this.offset, target, offset, n)
                    this.offset += n
                    return n
                }
                override fun close() = Unit
            }
            val putResp = client.requestStreaming("POST", "/ingest/large", emptyMap(), body)
            assertEquals(200, putResp.status)
            assertEquals("OK", putResp.bodyText())

            val getResp = client.request("GET", "/ingest/large", emptyMap(), null, maxResponseBytes = payloadSize + 1024)
            assertEquals(200, getResp.status)
            assertEquals(payloadSize, getResp.body.size)
            assertTrue(expectedDigest.contentEquals(sha256(getResp.body)))
        }

        assertTrue(serverDone.await(15, TimeUnit.SECONDS))
        serverErr.get()?.let { throw it }
    }

    @Test
    fun r2JournalBrowserSessionPreservesDateAge103AndOmitsDefaultAccept() {
        val fixture = EphemeralTlsFixture.generate()
        val serverSocket = fixture.createServerSslServerSocket(0, needClientAuth = true).apply { soTimeout = 10_000 }
        val capturedRequest = AtomicReference<String>("")
        val serverDone = CountDownLatch(1)

        Thread {
            try {
                (serverSocket.accept() as SSLSocket).use { sock ->
                    sock.soTimeout = 10_000
                    sock.startHandshake()
                    val input = BufferedInputStream(sock.getInputStream())
                    val output = BufferedOutputStream(sock.getOutputStream())

                    val reqBuf = ByteArrayOutputStream()
                    var sid = -1
                    while (true) {
                        val f = readNextStreamFrame(input, output)!!
                        if (sid < 0) sid = f.streamId
                        if ((f.flags and (FLAG_OPEN or FLAG_DATA)) != 0) reqBuf.write(f.payload)
                        if ((f.flags and FLAG_CLOSE) != 0) break
                    }
                    capturedRequest.set(reqBuf.toString(Charsets.US_ASCII.name()))

                    output.write(
                        encodeFrame(
                            sid,
                            FLAG_DATA,
                            "HTTP/1.1 103 Early Hints\r\nLink: </app.css>; rel=preload\r\n\r\n".toByteArray(Charsets.US_ASCII),
                        ),
                    )
                    output.flush()
                    val finalResp = (
                        "HTTP/1.1 200 OK\r\n" +
                            "Content-Type: text/html\r\n" +
                            "Date: Mon, 14 Dec 2026 00:00:00 GMT\r\n" +
                            "Age: 12\r\n" +
                            "Content-Length: 5\r\n\r\nhello"
                        ).toByteArray(Charsets.US_ASCII)
                    output.write(encodeFrame(sid, FLAG_DATA or FLAG_CLOSE, finalResp))
                    output.flush()
                    Thread.sleep(50)
                }
            } catch (_: Exception) {
            } finally {
                runCatching { serverSocket.close() }
                serverDone.countDown()
            }
        }.apply { isDaemon = true; start() }

        val client = openAuthenticatedClient(DirectEndpoint("127.0.0.1", serverSocket.localPort), fixture.credential)
        val session = JournalBrowserSession(
            pairing = { PairingGeneration("inst-r2", "sha256:client") },
            accessStillCurrent = { true },
            upstreamFactory = {
                object : JournalBrowserUpstream {
                    override val isPoisoned: Boolean get() = client.isPoisoned
                    override fun request(method: String, path: String, headers: Map<String, String>, body: ByteArray?) =
                        client.requestBrowser(method, path, headers, body)
                    override fun requestStreaming(
                        method: String,
                        path: String,
                        headers: List<Pair<String, String>>,
                        bodySource: BrowserRequestBodySource?,
                        responseSink: BrowserResponseSink,
                    ) {
                        client.requestStreaming(method, path, headers, bodySource, responseSink)
                    }
                    override fun close() = client.close()
                }
            },
            diag = {},
        )
        val origin = session.start()
        try {
            val uri = URI(origin.url)
            Socket("127.0.0.1", uri.port).use { sock ->
                sock.outputStream.write(
                    "GET /page HTTP/1.1\r\nHost: ${uri.host}:${uri.port}\r\n\r\n".toByteArray(Charsets.US_ASCII),
                )
                sock.outputStream.flush()
                val raw = String(sock.inputStream.readBytes(), Charsets.US_ASCII)
                assertTrue(raw.contains("HTTP/1.1 103 "), "missing 103 interim head: $raw")
                assertTrue(raw.contains("HTTP/1.1 200 OK"), "missing 200 head: $raw")
                assertTrue(raw.contains("Date: Mon, 14 Dec 2026 00:00:00 GMT"), "missing Date header: $raw")
                assertTrue(raw.contains("Age: 12"), "missing Age header: $raw")
                assertTrue(raw.endsWith("\r\n\r\nhello"), "missing body: $raw")
            }
        } finally {
            session.stop()
            client.close()
        }
        assertTrue(serverDone.await(5, TimeUnit.SECONDS))
        assertFalse(
            capturedRequest.get().contains("accept: application/json", ignoreCase = true),
            "browser streaming must not inject Accept: application/json: ${capturedRequest.get()}",
        )
    }

    @Test
    fun r3PureRustCsrKeyBindingCaJidFingerprintsAndMarkParity() {
        val csrEnv = invokeSpl(toJson(mapOf("device_label" to "android-r3"))) { PhoneRust.splGenerateCsr(it) }
        assertTrue(csrEnv is SplEnvelope.Ok)
        val keyPem = csrEnv.value["key_pem"] as String
        val csrPem = csrEnv.value["csr_pem"] as String
        assertTrue(keyPem.contains("BEGIN PRIVATE KEY"))
        assertTrue(csrPem.contains("BEGIN CERTIFICATE REQUEST"))

        val fixture = EphemeralTlsFixture.generate()
        val jidEnv = invokeSpl(toJson(mapOf("ca_pem" to fixture.caCertPem))) { PhoneRust.splExtractCaJid(it) }
        assertTrue(jidEnv is SplEnvelope.Ok)
        val rustJid = jidEnv.value["jid"] as String
        assertEquals(jidFromCaPem(fixture.caCertPem), rustJid)
        assertEquals(journalMarkFromCaPem(fixture.caCertPem), journalMarkFromJid(rustJid))

        val fpEnv = invokeSpl(toJson(mapOf("pem_chain" to listOf(fixture.caCertPem)))) { PhoneRust.splCertChainFingerprints(it) }
        assertTrue(fpEnv is SplEnvelope.Ok)
        val fps = fpEnv.value["fingerprints"] as List<*>
        assertEquals(1, fps.size)
        assertTrue((fps[0] as String).startsWith("sha256:"))

        val bindOk = invokeSpl(
            toJson(mapOf("cert_pem" to fixture.credential.clientCertPem, "key_pem" to fixture.credential.privateKeyPem)),
        ) { PhoneRust.splVerifyKeyBinding(it) }
        assertTrue(bindOk is SplEnvelope.Ok && bindOk.value["matches"] == true)

        val bindBad = invokeSpl(
            toJson(mapOf("cert_pem" to fixture.credential.clientCertPem, "key_pem" to keyPem)),
        ) { PhoneRust.splVerifyKeyBinding(it) }
        assertTrue(bindBad is SplEnvelope.Ok && bindBad.value["matches"] == false)
    }

    @Test
    fun r4DirectPairAndReconnectAgainstLoopbackJournal() {
        JournalLoopbackStandIn().use { standIn ->
            val credStore = object : ClientCredentialStore {
                var v: ClientCredential? = null
                override fun save(credential: ClientCredential) { v = credential }
                override fun load(): ClientCredential? = v
                override fun clear() { v = null }
            }
            val idStore = object : IdentityStore {
                var v: PairedHome? = null
                override fun save(home: PairedHome) { v = home }
                override fun load(): PairedHome? = v
                override fun clear() { v = null }
            }
            val epStore = object : EndpointStore {
                var v: DirectEndpoint? = null
                override fun save(endpoint: DirectEndpoint) { v = endpoint }
                override fun load(): DirectEndpoint? = v
                override fun clear() { v = null }
            }
            val publisher = FakePairingPublisher(idStore, credStore, epStore)

            val first = pairAndProbe(
                pairLink = standIn.pairLink(),
                deviceLabel = "android-r4",
                credentialStore = credStore,
                identityStore = idStore,
                endpointStore = epStore,
                publisher = publisher,
                confirmation = FakeJournalConfirmationStore(),
            )
            assertEquals(200, first.pairStatus)
            assertEquals(200, first.statusStatus)
            assertEquals(DirectPairConnectionMode.PAIRING, first.connectionMode)

            val second = pairAndProbe(
                pairLink = standIn.pairLink(),
                deviceLabel = "android-r4",
                credentialStore = credStore,
                identityStore = idStore,
                endpointStore = epStore,
                publisher = publisher,
                confirmation = FakeJournalConfirmationStore(),
            )
            assertEquals(200, second.pairStatus)
            assertEquals(DirectPairConnectionMode.RECONNECTING, second.connectionMode)
        }
    }

    @Test
    fun r2ShutdownUnderStalledUploadCreditExitsPromptlyWithoutHang() {
        val fixture = EphemeralTlsFixture.generate()
        val serverSocket = fixture.createServerSslServerSocket(0, needClientAuth = true).apply { soTimeout = 10_000 }
        val stalledReady = CountDownLatch(1)
        val serverDone = CountDownLatch(1)

        Thread {
            try {
                (serverSocket.accept() as SSLSocket).use { sock ->
                    sock.soTimeout = 10_000
                    sock.startHandshake()
                    val input = BufferedInputStream(sock.getInputStream())
                    val output = BufferedOutputStream(sock.getOutputStream())
                    // Consume initial 1 MiB window and grant zero further WINDOW credit so upload stalls.
                    val open = readNextStreamFrame(input, output)!!
                    var received = open.payload.size
                    while (received < INITIAL_SEND_WINDOW) {
                        val f = readNextStreamFrame(input, output) ?: break
                        received += f.payload.size
                    }
                    stalledReady.countDown()
                    // Keep socket open briefly until client shuts down and closes carrier.
                    runCatching {
                        while (readNextStreamFrame(input, output) != null) {
                            // drain until EOF/reset
                        }
                    }
                }
            } catch (_: Exception) {
            } finally {
                runCatching { serverSocket.close() }
                serverDone.countDown()
            }
        }.apply { isDaemon = true; start() }

        val client = openAuthenticatedClient(DirectEndpoint("127.0.0.1", serverSocket.localPort), fixture.credential)
        val uploadDone = CountDownLatch(1)
        val uploadErr = AtomicReference<Throwable?>(null)
        val totalBytes = INITIAL_SEND_WINDOW.toLong() + 2L * 1024L * 1024L

        val uploader = Thread {
            try {
                val body = object : StreamingBody {
                    override val contentLength: Long = totalBytes
                    private var sent = 0L
                    override fun readChunk(target: ByteArray, offset: Int, length: Int): Int {
                        val rem = totalBytes - sent
                        if (rem <= 0L) return -1
                        val n = minOf(length.toLong(), rem).toInt()
                        sent += n.toLong()
                        return n
                    }
                    override fun close() = Unit
                }
                client.requestStreaming("POST", "/stalled-upload", emptyMap(), body)
            } catch (t: Throwable) {
                uploadErr.set(t)
            } finally {
                uploadDone.countDown()
            }
        }.apply { isDaemon = true; start() }

        assertTrue(stalledReady.await(5, TimeUnit.SECONDS), "server never saw initial window exhausted")
        Thread.sleep(150) // Let client block on stalled upload credit
        val closeStartMs = System.currentTimeMillis()
        client.close()
        assertTrue(uploadDone.await(5, TimeUnit.SECONDS), "stalled upload did not exit promptly after client.close()")
        val elapsedMs = System.currentTimeMillis() - closeStartMs
        assertTrue(elapsedMs < 3_000L, "client.close() under stalled credit took ${elapsedMs}ms")
        assertTrue(uploadErr.get() is java.io.IOException, "expected IOException on closed stalled upload, got ${uploadErr.get()}")
        assertTrue(serverDone.await(5, TimeUnit.SECONDS))
        uploader.join(2000)
    }

    @Test
    fun r3BodylessStatusesRejectStrayBodyBytesFailClosed() {
        val cases = listOf(
            Triple("GET", "/bodyless-204", "HTTP/1.1 204 No Content\r\n\r\nSTRAY"),
            Triple("GET", "/bodyless-304", "HTTP/1.1 304 Not Modified\r\n\r\nSTRAY"),
            Triple("HEAD", "/head-stray", "HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\nSTRAY"),
        )
        for ((method, path, rawResp) in cases) {
            val fixture = EphemeralTlsFixture.generate()
            val serverSocket = fixture.createServerSslServerSocket(0, needClientAuth = true).apply { soTimeout = 10_000 }
            val serverDone = CountDownLatch(1)
            Thread {
                try {
                    (serverSocket.accept() as SSLSocket).use { sock ->
                        sock.soTimeout = 10_000
                        sock.startHandshake()
                        val input = BufferedInputStream(sock.getInputStream())
                        val output = BufferedOutputStream(sock.getOutputStream())
                        val req = readNextStreamFrame(input, output)!!
                        if ((req.flags and FLAG_CLOSE) == 0) {
                            while (true) {
                                val f = readNextStreamFrame(input, output) ?: break
                                if ((f.flags and FLAG_CLOSE) != 0) break
                            }
                        }
                        output.write(encodeFrame(req.streamId, FLAG_DATA or FLAG_CLOSE, rawResp.toByteArray(Charsets.US_ASCII)))
                        output.flush()
                        Thread.sleep(50)
                    }
                } catch (_: Exception) {
                } finally {
                    runCatching { serverSocket.close() }
                    serverDone.countDown()
                }
            }.apply { isDaemon = true; start() }

            openAuthenticatedClient(DirectEndpoint("127.0.0.1", serverSocket.localPort), fixture.credential).use { client ->
                val failed = runCatching {
                    client.request(method, path, emptyMap(), null)
                }
                assertTrue(
                    failed.isFailure && failed.exceptionOrNull() is java.io.IOException,
                    "expected fail-closed IOException for $method $path stray body bytes, got $failed",
                )
            }
            assertTrue(serverDone.await(5, TimeUnit.SECONDS))
        }
    }

    private fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)
}
