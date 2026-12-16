// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.pl.transport.conscrypt

import app.solstone.core.pl.HttpResponse
import app.solstone.core.pl.LedgerCategory
import app.solstone.core.pl.LiveRoot
import app.solstone.core.pl.MAX_BROWSER_RESPONSE_BYTES
import app.solstone.core.pl.MemoryLedger
import app.solstone.core.pl.PlHttpClient
import app.solstone.core.pl.SESSION_UNUSABLE
import app.solstone.core.pl.StreamingBody
import app.solstone.core.pl.browser.BrowserHttpResponse
import app.solstone.core.pl.browser.BrowserRequestBodySource
import app.solstone.core.pl.browser.BrowserResponseSink
import app.solstone.platform.identity.file.KeyedSetup
import java.io.Closeable
import java.io.IOException

class ConscryptPlHttpClient internal constructor(
    private val session: RustSplSession,
) : PlHttpClient, Closeable, LiveRoot {
    companion object {
        fun fromAdmission(connected: KeyedSetup.Connected): ConscryptPlHttpClient {
            val streams = connected.takeStreams()
            var delivered = false
            try {
                return ConscryptPlHttpClient(RustSplSession.admitted(streams)).also { delivered = true }
            } finally {
                if (!delivered) streams.close()
            }
        }
    }

    override val category: LedgerCategory = LedgerCategory.TLS
    override val capacity: Long = 64 * 1024L

    init {
        MemoryLedger.registerRoot(this)
    }

    override fun request(
        method: String,
        path: String,
        headers: Map<String, String>,
        body: ByteArray?,
        maxResponseBytes: Int,
    ): HttpResponse {
        return session.request(method, path, headers, body, maxResponseBytes)
    }

    fun requestBrowser(
        method: String,
        path: String,
        headers: Map<String, String>,
        body: ByteArray?,
        maxResponseBytes: Int = MAX_BROWSER_RESPONSE_BYTES,
    ): BrowserHttpResponse {
        return session.requestBrowser(method, path, headers, body, maxResponseBytes)
    }

    override fun requestStreaming(
        method: String,
        path: String,
        headers: Map<String, String>,
        body: StreamingBody,
        maxResponseBytes: Int,
    ): HttpResponse {
        val outbound = LinkedHashMap(headers)
        if (outbound.keys.none { it.equals("accept", ignoreCase = true) }) {
            outbound["accept"] = "application/json"
        }
        try {
            if (session.isPoisoned) throw IOException(SESSION_UNUSABLE)
            return session.requestStreaming(
                method = method,
                path = path,
                headers = outbound.map { it.key to it.value },
                contentLength = body.contentLength,
                readChunk = body::readChunk,
                maxResponseBytes = maxResponseBytes,
            )
        } finally {
            body.close()
        }
    }

    fun requestStreaming(
        method: String,
        path: String,
        headers: List<Pair<String, String>>,
        bodySource: BrowserRequestBodySource?,
        responseSink: BrowserResponseSink,
    ) {
        session.requestStreaming(method, path, headers, bodySource, responseSink)
    }

    val isPoisoned: Boolean
        get() = session.isPoisoned

    override fun close() {
        MemoryLedger.unregisterRoot(this)
        session.close()
    }
}
