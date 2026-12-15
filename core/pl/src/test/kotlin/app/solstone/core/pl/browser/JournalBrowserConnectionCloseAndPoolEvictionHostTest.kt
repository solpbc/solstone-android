// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.pl.browser

import app.solstone.core.identity.PairingGeneration
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.Socket
import java.net.URI
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JournalBrowserConnectionCloseAndPoolEvictionHostTest {
    private val pairingGen = PairingGeneration("inst1", "sha256:client")

    @Test
    fun finalResponsesEmitSingleConnectionCloseAndInterim103OmitsIt() {
        val session = JournalBrowserSession(
            pairing = { pairingGen },
            accessStillCurrent = { true },
            upstreamFactory = {
                object : JournalBrowserUpstream {
                    override val isPoisoned: Boolean get() = false
                    override fun close() {}
                    override fun request(
                        method: String,
                        path: String,
                        headers: Map<String, String>,
                        body: ByteArray?,
                    ): BrowserHttpResponse = error("Not used")

                    override fun requestStreaming(
                        method: String,
                        path: String,
                        headers: List<Pair<String, String>>,
                        bodySource: BrowserRequestBodySource?,
                        responseSink: BrowserResponseSink,
                    ) {
                        when (path) {
                            "/fixed-keepalive" -> {
                                val body = "fixed-ok".encodeToByteArray()
                                responseSink.onStatusAndHeaders(
                                    200,
                                    "OK",
                                    listOf(
                                        "Content-Type" to "text/plain",
                                        "Content-Length" to body.size.toString(),
                                        "Connection" to "keep-alive",
                                    ),
                                )
                                responseSink.onBodyChunk(body, 0, body.size)
                                responseSink.onComplete()
                            }
                            "/fixed-close" -> {
                                val body = "closed-ok".encodeToByteArray()
                                responseSink.onStatusAndHeaders(
                                    200,
                                    "OK",
                                    listOf(
                                        "Content-Type" to "text/plain",
                                        "Content-Length" to body.size.toString(),
                                        "Connection" to "close",
                                    ),
                                )
                                responseSink.onBodyChunk(body, 0, body.size)
                                responseSink.onComplete()
                            }
                            "/chunked" -> {
                                val body = "chunk-body".encodeToByteArray()
                                responseSink.onStatusAndHeaders(
                                    200,
                                    "OK",
                                    listOf(
                                        "Content-Type" to "text/plain",
                                        "Transfer-Encoding" to "chunked",
                                        "Connection" to "keep-alive",
                                    ),
                                )
                                responseSink.onBodyChunk(body, 0, body.size)
                                responseSink.onComplete()
                            }
                            "/not-modified" -> {
                                responseSink.onStatusAndHeaders(
                                    304,
                                    "Not Modified",
                                    listOf(
                                        "ETag" to "\"abc\"",
                                        "Cache-Control" to "no-cache",
                                        "Connection" to "keep-alive",
                                    ),
                                )
                                responseSink.onComplete()
                            }
                            "/early-hints" -> {
                                responseSink.onStatusAndHeaders(
                                    103,
                                    "Early Hints",
                                    listOf("Connection" to "keep-alive"),
                                )
                                val body = "after-hints".encodeToByteArray()
                                responseSink.onStatusAndHeaders(
                                    200,
                                    "OK",
                                    listOf(
                                        "Content-Type" to "text/plain",
                                        "Content-Length" to body.size.toString(),
                                        "Connection" to "keep-alive",
                                    ),
                                )
                                responseSink.onBodyChunk(body, 0, body.size)
                                responseSink.onComplete()
                            }
                            else -> error("unexpected path $path")
                        }
                    }
                }
            },
            diag = {},
        )

        try {
            val origin = session.start()
            val uri = URI(origin.url)
            val host = uri.host
            val port = uri.port

            fun rawGet(path: String): String {
                Socket("127.0.0.1", port).use { s ->
                    s.soTimeout = 5000
                    s.getOutputStream().write(
                        "GET $path HTTP/1.1\r\nHost: $host:$port\r\n\r\n".toByteArray(Charsets.US_ASCII),
                    )
                    s.getOutputStream().flush()
                    return s.getInputStream().readBytes().toString(Charsets.US_ASCII)
                }
            }

            fun parseHeaderBlocks(raw: String): List<Pair<String, List<Pair<String, String>>>> {
                val blocks = mutableListOf<Pair<String, List<Pair<String, String>>>>()
                var offset = 0
                while (offset < raw.length) {
                    val end = raw.indexOf("\r\n\r\n", offset)
                    if (end < 0) break
                    val lines = raw.substring(offset, end).split("\r\n")
                    val statusLine = lines.first()
                    val hdrs = lines.drop(1).map { line ->
                        val idx = line.indexOf(':')
                        line.substring(0, idx).trim() to line.substring(idx + 1).trim()
                    }
                    blocks.add(statusLine to hdrs)
                    offset = end + 4
                    if (!statusLine.startsWith("HTTP/1.1 1")) break
                }
                return blocks
            }

            for (path in listOf("/fixed-keepalive", "/fixed-close", "/chunked", "/not-modified")) {
                val blocks = parseHeaderBlocks(rawGet(path))
                assertEquals(1, blocks.size, "expected 1 header block for $path")
                val connHeaders = blocks[0].second.filter { it.first.equals("connection", ignoreCase = true) }
                assertEquals(
                    listOf("close"),
                    connHeaders.map { it.second.lowercase() },
                    "expected exactly one Connection: close for $path, got $connHeaders",
                )
            }

            val earlyBlocks = parseHeaderBlocks(rawGet("/early-hints"))
            assertEquals(2, earlyBlocks.size, "expected 103 + 200 blocks")
            assertTrue(earlyBlocks[0].first.startsWith("HTTP/1.1 103"))
            assertTrue(
                earlyBlocks[0].second.none { it.first.equals("connection", ignoreCase = true) },
                "interim 103 must omit Connection header: ${earlyBlocks[0].second}",
            )
            assertTrue(earlyBlocks[1].first.startsWith("HTTP/1.1 200"))
            val finalConn = earlyBlocks[1].second.filter { it.first.equals("connection", ignoreCase = true) }
            assertEquals(listOf("close"), finalConn.map { it.second.lowercase() })
        } finally {
            session.stop()
        }
    }

    @Test
    fun poolEvictsIdlePoisonedCarrierBeforeNonIdempotentPostAndReusesHealthyCarrier() {
        val opened = AtomicInteger(0)
        val firstDead = AtomicBoolean(false)
        val failAfterFirstRelease = AtomicBoolean(false)
        val closedCount = AtomicInteger(0)

        val session = JournalBrowserSession(
            pairing = { pairingGen },
            accessStillCurrent = { true },
            upstreamFactory = {
                val id = opened.incrementAndGet()
                object : JournalBrowserUpstream {
                    override val isPoisoned: Boolean
                        get() = (id == 1 && firstDead.get()) || (id == 2 && failAfterFirstRelease.get())

                    override fun request(
                        method: String,
                        path: String,
                        headers: Map<String, String>,
                        body: ByteArray?,
                    ): BrowserHttpResponse = error("Not used")

                    override fun requestStreaming(
                        method: String,
                        path: String,
                        headers: List<Pair<String, String>>,
                        bodySource: BrowserRequestBodySource?,
                        responseSink: BrowserResponseSink,
                    ) {
                        if (isPoisoned) {
                            throw IOException("dead carrier used")
                        }
                        if (id == 2 && path == "/poison-on-release") {
                            failAfterFirstRelease.set(true)
                        }
                        val payload = "carrier-$id".encodeToByteArray()
                        responseSink.onStatusAndHeaders(
                            200,
                            "OK",
                            listOf("Content-Type" to "text/plain", "Content-Length" to payload.size.toString()),
                        )
                        responseSink.onBodyChunk(payload, 0, payload.size)
                        responseSink.onComplete()
                    }

                    override fun close() {
                        closedCount.incrementAndGet()
                    }
                }
            },
            diag = {},
        )

        try {
            val origin = session.start()
            val uri = URI(origin.url)
            val host = uri.host
            val port = uri.port

            fun send(method: String, path: String, body: String = ""): String {
                Socket("127.0.0.1", port).use { s ->
                    s.soTimeout = 5000
                    val bytes = body.encodeToByteArray()
                    val req = buildString {
                        append("$method $path HTTP/1.1\r\n")
                        append("Host: $host:$port\r\n")
                        if (bytes.isNotEmpty()) {
                            append("Content-Length: ${bytes.size}\r\n")
                        }
                        append("\r\n")
                    }.toByteArray(Charsets.US_ASCII) + bytes
                    s.getOutputStream().write(req)
                    s.getOutputStream().flush()
                    return s.getInputStream().readBytes().toString(Charsets.US_ASCII)
                }
            }

            // 1. Negative twin: healthy idle carrier #1 IS reused across two consecutive requests.
            val r1 = send("GET", "/one")
            val r2 = send("GET", "/two")
            assertTrue(r1.startsWith("HTTP/1.1 200") && r1.endsWith("carrier-1"))
            assertTrue(r2.startsWith("HTTP/1.1 200") && r2.endsWith("carrier-1"))
            assertEquals(1, opened.get(), "healthy idle carrier must be reused")

            // 2. Carrier #1 fails asynchronously while idle -> non-idempotent POST evicts it and gets 200 on carrier #2 (NOT 502 AMBIGUOUS_DELIVERY).
            firstDead.set(true)
            val postResp = send("POST", "/submit", "{\"x\":1}")
            assertTrue(
                postResp.startsWith("HTTP/1.1 200") && postResp.endsWith("carrier-2"),
                "POST must evict poisoned idle carrier and succeed on fresh carrier: $postResp",
            )
            assertFalse(postResp.contains("AMBIGUOUS_DELIVERY"))
            assertEquals(2, opened.get())
            assertEquals(1, closedCount.get())

            // 3. Carrier #2 becomes poisoned before release() -> discarded on release, next request opens carrier #3.
            val r3 = send("GET", "/poison-on-release")
            assertTrue(r3.startsWith("HTTP/1.1 200") && r3.endsWith("carrier-2"))
            val r4 = send("POST", "/after-discard", "{}")
            assertTrue(r4.startsWith("HTTP/1.1 200") && r4.endsWith("carrier-3"))
            assertEquals(3, opened.get())
            assertEquals(2, closedCount.get())
        } finally {
            session.stop()
        }
    }
}
