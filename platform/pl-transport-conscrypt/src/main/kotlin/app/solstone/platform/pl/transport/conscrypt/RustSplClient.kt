// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.pl.transport.conscrypt

import app.solstone.core.crypto.jidFromCaPem
import app.solstone.core.crypto.pemToDer
import app.solstone.core.crypto.sha256
import app.solstone.core.identity.ClientCredential
import app.solstone.core.pl.DirectDialObserver
import app.solstone.core.pl.DirectEndpoint
import app.solstone.core.pl.HandshakeFailure
import app.solstone.core.pl.HttpResponse
import app.solstone.core.pl.JournalRefusalException
import app.solstone.core.pl.JournalVerdictListener
import app.solstone.core.pl.MAX_BROWSER_RESPONSE_BYTES
import app.solstone.core.pl.PlStreamObserver
import app.solstone.core.pl.RelayDialObserver
import app.solstone.core.pl.RelayTransportFailure
import app.solstone.core.pl.SESSION_UNUSABLE
import app.solstone.core.pl.SOCKET_TIMEOUT_MS
import app.solstone.core.pl.UnknownJournalException
import app.solstone.core.pl.browser.BrowserHttpResponse
import app.solstone.core.pl.browser.BrowserRequestBodySource
import app.solstone.core.pl.browser.BrowserResponseSink
import app.solstone.core.pl.displayAddress
import app.solstone.core.pl.parseJson
import app.solstone.core.pl.parseProductionRelayOrigin
import app.solstone.core.pl.toJson
import app.solstone.core.rust.PhoneRust
import app.solstone.platform.identity.file.KeyedSetup
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLException

internal const val DEFAULT_DIRECT_VERDICT_TIMEOUT_MS = 10_000L
internal const val DEFAULT_RELAY_VERDICT_TIMEOUT_MS = 30_000L

private val FORBIDDEN_TRAILER_NAMES = setOf(
    "transfer-encoding",
    "content-length",
    "host",
    "connection",
    "keep-alive",
    "upgrade",
    "te",
    "trailer",
    "authorization",
    "cookie",
    "set-cookie",
)

class RelayWebSocketClosedException(val code: Int, val reason: String) :
    IOException("relay websocket closed: $code $reason"), RelayTransportFailure

/** The relay's own connection failed: the outer WebSocket, or the TLS it runs on. Never a verdict. */
class RelayTransportFailedException(message: String, cause: Throwable? = null) :
    IOException(message, cause), RelayTransportFailure

class RelayDialWaitingException(waitingTimeoutMillis: Long) :
    IOException("relay dial waiting: home offline (no inner data within ${waitingTimeoutMillis}ms)")

internal class RelayReadIdleTimeoutException(timeoutMillis: Long) :
    IOException("relay read idle for ${timeoutMillis}ms after inner data"), RelayTransportFailure

class RelayPairWindowUnavailableException(val statusCode: Int, cause: Throwable? = null) :
    IOException("relay pairing window unavailable (HTTP $statusCode)", cause), RelayTransportFailure

internal data class SplCandidateOutcome(
    val ordinal: Int,
    val host: String,
    val port: Int,
    val succeeded: Boolean,
    val errorCode: String?,
    val alertCode: Int?,
    val unknownJournalJid: String?,
)

internal data class SplAbiError(
    val code: String,
    val message: String,
    val httpStatus: Int? = null,
    val alertCode: Int? = null,
    val windowClosed: Boolean? = null,
    val relayError: String? = null,
    val relayWsClose: Int? = null,
    val relayUpgradeStatus: Int? = null,
    val failure: String? = null,
    val unknownJournalAddress: String? = null,
    val unknownJournalJid: String? = null,
    val peerResetReason: String? = null,
    val peerResetCode: Int? = null,
    val timedOut: Boolean? = null,
    val outcomes: List<SplCandidateOutcome> = emptyList(),
)

internal sealed class SplEnvelope {
    data class Ok(val value: Map<*, *>) : SplEnvelope()
    data class Err(val error: SplAbiError) : SplEnvelope()
}

internal fun parseSplEnvelopeBytes(raw: ByteArray): SplEnvelope {
    val root = try {
        parseJson(String(raw, StandardCharsets.UTF_8)) as? Map<*, *>
    } catch (_: Exception) {
        null
    } ?: return SplEnvelope.Err(SplAbiError(code = "decode", message = "malformed SPL response envelope"))
    val ok = root["ok"] == true
    if (ok) {
        val value = root["value"] as? Map<*, *> ?: emptyMap<String, Any?>()
        return SplEnvelope.Ok(value)
    }
    val errObj = root["error"] as? Map<*, *>
        ?: return SplEnvelope.Err(SplAbiError(code = "decode", message = "missing SPL error object"))
    return SplEnvelope.Err(parseSplAbiError(errObj))
}

internal fun parseSplAbiError(errObj: Map<*, *>): SplAbiError {
    val unknownObj = errObj["unknown_journal"] as? Map<*, *>
    val outcomesList = (errObj["outcomes"] as? List<*>)?.mapNotNull { item ->
        val map = item as? Map<*, *> ?: return@mapNotNull null
        val host = map["host"] as? String ?: return@mapNotNull null
        val port = (map["port"] as? Number)?.toInt() ?: return@mapNotNull null
        SplCandidateOutcome(
            ordinal = (map["ordinal"] as? Number)?.toInt() ?: 0,
            host = host,
            port = port,
            succeeded = map["succeeded"] == true,
            errorCode = map["error_code"] as? String,
            alertCode = (map["alert_code"] as? Number)?.toInt(),
            unknownJournalJid = map["unknown_journal_jid"] as? String,
        )
    }.orEmpty()
    return SplAbiError(
        code = (errObj["code"] as? String) ?: "unknown",
        message = (errObj["message"] as? String) ?: "SPL operation failed",
        httpStatus = (errObj["http_status"] as? Number)?.toInt(),
        alertCode = (errObj["alert_code"] as? Number)?.toInt(),
        windowClosed = errObj["window_closed"] as? Boolean,
        relayError = errObj["relay_error"] as? String,
        relayWsClose = (errObj["relay_ws_close"] as? Number)?.toInt(),
        relayUpgradeStatus = (errObj["relay_upgrade_status"] as? Number)?.toInt(),
        failure = errObj["failure"] as? String,
        unknownJournalAddress = unknownObj?.get("address") as? String,
        unknownJournalJid = unknownObj?.get("jid") as? String,
        peerResetReason = errObj["peer_reset_reason"] as? String,
        peerResetCode = (errObj["peer_reset_code"] as? Number)?.toInt(),
        timedOut = errObj["timed_out"] as? Boolean,
        outcomes = outcomesList,
    )
}

internal fun invokeSpl(reqJson: String, call: (ByteArray) -> ByteArray): SplEnvelope =
    PhoneRust.withZeroedUtf8Bytes(reqJson) { reqBytes ->
        val respBytes = call(reqBytes)
        PhoneRust.withZeroedBytes(respBytes) { parseSplEnvelopeBytes(it) }
    }

internal fun invokeSplNoReq(call: () -> ByteArray): SplEnvelope {
    val respBytes = call()
    return PhoneRust.withZeroedBytes(respBytes) { parseSplEnvelopeBytes(it) }
}

internal fun mapRustIoException(message: String): IOException {
    val lower = message.lowercase(Locale.US)
    return when {
        lower.contains("failed to lookup address information") ||
            lower.contains("no addresses resolved") ||
            lower.contains("temporary failure in name resolution") ||
            lower.contains("name or service not known") ||
            lower.contains("nodename nor servname") ||
            lower.contains("no address associated with") ||
            lower.contains("dns error") -> UnknownHostException(message)
        lower.contains("no route to host") ||
            lower.contains("network is unreachable") ||
            lower.contains("host is unreachable") ||
            lower.contains("ehostunreach") ||
            lower.contains("enetunreach") -> NoRouteToHostException(message)
        lower.contains("connection refused") ||
            lower.contains("econnrefused") -> ConnectException(message)
        lower.contains("timed out") -> SocketTimeoutException(message)
        else -> SocketException(message)
    }
}

private fun isConnectivityIoMessage(message: String): Boolean {
    val lower = message.lowercase(Locale.US)
    return lower.contains("failed to lookup address information") ||
        lower.contains("no addresses resolved") ||
        lower.contains("temporary failure in name resolution") ||
        lower.contains("name or service not known") ||
        lower.contains("nodename nor servname") ||
        lower.contains("no address associated with") ||
        lower.contains("dns error") ||
        lower.contains("no route to host") ||
        lower.contains("network is unreachable") ||
        lower.contains("host is unreachable") ||
        lower.contains("connection refused") ||
        lower.contains("connection reset") ||
        lower.contains("broken pipe") ||
        lower.contains("timed out")
}

/**
 * Translate a structured Rust `spl-client` error envelope into the Android exception hierarchy.
 *
 * Outer relay failures (`relay_ws_close`, `relay_error`, `relay_upgrade_status`) take strict
 * precedence and NEVER invoke [verdictListener] — an outer relay close or TLS error is never
 * the journal's verdict.
 */
internal fun mapSplError(
    err: SplAbiError,
    isRelay: Boolean,
    directAddress: String?,
    verdictListener: JournalVerdictListener?,
    waitingTimeoutMillis: Long = DEFAULT_RELAY_VERDICT_TIMEOUT_MS,
    readIdleTimeoutMillis: Long = 0L,
    keyed: Boolean = false,
): IOException {
    if (keyed) return IOException(SESSION_UNUSABLE)
    // 1. Outer relay barrier — never a journal verdict.
    if (err.relayWsClose != null || err.relayError != null || err.relayUpgradeStatus != null) {
        err.relayWsClose?.let { closeCode ->
            return RelayWebSocketClosedException(closeCode, err.relayError ?: err.message)
        }
        return when (err.relayError) {
            "pair_window_closed" -> RelayPairWindowUnavailableException(err.relayUpgradeStatus ?: 401)
            "unauthorized" -> {
                if (err.relayUpgradeStatus == 401) {
                    RelayWebSocketClosedException(4401, "unauthorized")
                } else {
                    RelayTransportFailedException("relay error: unauthorized")
                }
            }
            "stalled" -> {
                if (readIdleTimeoutMillis > 0L) {
                    RelayReadIdleTimeoutException(readIdleTimeoutMillis)
                } else {
                    RelayDialWaitingException(waitingTimeoutMillis)
                }
            }
            "home_offline" -> RelayDialWaitingException(waitingTimeoutMillis)
            else -> {
                val cause = if (err.code == "io" || isConnectivityIoMessage(err.message)) {
                    mapRustIoException(err.message)
                } else {
                    null
                }
                RelayTransportFailedException("relay error: ${err.relayError ?: err.message}", cause)
            }
        }
    }

    // 2. Peer presented a certificate not chained to the pinned CA. Never a verdict.
    if (err.failure == "unknown_journal" ||
        err.code == "unknown_journal" ||
        err.unknownJournalAddress != null ||
        err.unknownJournalJid != null
    ) {
        val addr = if (isRelay) null else (err.unknownJournalAddress ?: directAddress)
        return UnknownJournalException(address = addr, claimedJournalId = err.unknownJournalJid)
    }

    // 3. Inner TLS post-Finished verdict alert from the verified journal.
    val refusalFailure = when (err.failure) {
        "tls_access_denied" -> HandshakeFailure.TLS_ACCESS_DENIED
        "tls_certificate_unknown" -> HandshakeFailure.TLS_CERTIFICATE_UNKNOWN
        "tls_refused" -> HandshakeFailure.TLS_REFUSED
        else -> null
    }
    if (refusalFailure != null) {
        val refusal = JournalRefusalException(refusalFailure, err.alertCode, SSLException(err.message))
        runCatching { verdictListener?.onRefused(refusal) }
        return refusal
    }

    // 4. Timeouts, cancellations, carrier drops, IO/DNS, and protocol/stream errors.
    if (err.timedOut == true || err.code == "timed_out") {
        if (isRelay) {
            return if (readIdleTimeoutMillis > 0L) {
                RelayReadIdleTimeoutException(readIdleTimeoutMillis)
            } else {
                RelayDialWaitingException(waitingTimeoutMillis)
            }
        }
        return SocketTimeoutException(err.message)
    }
    if (err.code == "cancelled") {
        return InterruptedIOException(err.message)
    }
    if (err.code == "carrier_closed") {
        return IOException(SESSION_UNUSABLE)
    }
    if (err.code == "peer_reset") {
        return IOException("stream reset: ${err.peerResetReason ?: err.message}")
    }
    if (err.code == "io" || isConnectivityIoMessage(err.message)) {
        val ioCause = mapRustIoException(err.message)
        return if (isRelay) {
            RelayTransportFailedException(err.message, ioCause)
        } else {
            ioCause
        }
    }
    return IOException(err.message)
}

internal fun credentialPayloadMap(
    credential: ClientCredential,
    instanceId: String,
    endpoints: List<Map<String, Any>>,
    relayOrigin: String?,
    deviceToken: String?,
): Map<String, Any?> {
    val caPem = credential.caChainPem.firstOrNull()
        ?: throw IOException("credential missing CA certificate")
    val caDer = pemToDer(caPem, "CERTIFICATE")
    val caPrefix = sha256(caDer).copyOf(16).map { it.toInt() and 0xff }
    return linkedMapOf<String, Any?>(
        "client_key_pem" to credential.privateKeyPem,
        "client_cert_pem" to credential.clientCertPem,
        "ca_chain_pem" to credential.caChainPem,
        "ca_fp_prefix" to caPrefix,
        "instance_id" to instanceId,
        "home_label" to "",
        "endpoints" to endpoints,
        "relay_origin" to relayOrigin,
        "device_token" to deviceToken,
    )
}

// Destruction can sweep the registry before a concurrent open registers its stream.
internal fun acceptStream(
    response: Map<*, *>,
    checkActive: () -> Unit,
    cancel: (Long) -> Unit,
): Pair<Long, Int> {
    val handle = (response["stream_handle"] as? Number)?.toLong()
        ?: throw IOException("spl_stream_open missing stream_handle")
    try {
        val id = (response["stream_id"] as? Number)?.toInt()
            ?: throw IOException("spl_stream_open missing stream_id")
        checkActive()
        return handle to id
    } catch (failure: Throwable) {
        runCatching { cancel(handle) }
        throw failure
    }
}

internal class RustSplSession private constructor(
    private val sessionId: Long?,
    private val keyed: KeyedSetup.Streams? = null,
    private val isRelay: Boolean,
    private val directAddress: String?,
    private val streamObserver: PlStreamObserver?,
    private val verdictListener: JournalVerdictListener?,
    private val waitingTimeoutMillis: Long,
    private val readIdleTimeoutMillis: Long,
) : Closeable {
    private val closed = AtomicBoolean(false)
    private val verdictDecided = AtomicBoolean(false)

    // A legacy alert must never enter the refusal tracker for a keyed device.
    private fun streamFailure(error: SplAbiError): IOException =
        mapSplError(
            error, isRelay, directAddress, verdictListenerOnce(), waitingTimeoutMillis, readIdleTimeoutMillis,
            keyed = keyed != null,
        )

    private fun reportAcceptedOnce() {
        if (verdictDecided.compareAndSet(false, true)) {
            runCatching { verdictListener?.onAccepted() }
        }
    }

    private fun verdictListenerOnce(): JournalVerdictListener? {
        val delegate = verdictListener ?: return null
        return object : JournalVerdictListener {
            override fun onAccepted() {
                if (verdictDecided.compareAndSet(false, true)) {
                    delegate.onAccepted()
                }
            }

            override fun onRefused(refusal: JournalRefusalException) {
                if (verdictDecided.compareAndSet(false, true)) {
                    delegate.onRefused(refusal)
                }
            }
        }
    }

    val isPoisoned: Boolean
        get() {
            if (closed.get()) return true
            val status = if (keyed == null) {
                invokeSplNoReq { PhoneRust.splSessionStatus(checkNotNull(sessionId), System.currentTimeMillis()) }
            } else {
                try {
                    invokeSplNoReq { keyed.status() }
                } catch (_: Exception) {
                    return true
                }
            }
            return when (val env = status) {
                is SplEnvelope.Ok -> (env.value["is_poisoned"] == true) || (env.value["connected"] == false)
                is SplEnvelope.Err -> true
            }
        }

    fun request(
        method: String,
        path: String,
        headers: Map<String, String>,
        body: ByteArray?,
        maxResponseBytes: Int,
    ): HttpResponse {
        val outbound = withDefaultAcceptJson(headers.map { it.key to it.value })
        val payload = body ?: ByteArray(0)
        val result = executeBuffered(
            method = method,
            path = path,
            headers = outbound,
            contentLength = payload.size.toLong(),
            writeBody = { streamHandle ->
                if (payload.isNotEmpty()) {
                    writeChunkToStream(streamHandle, payload, 0, payload.size)
                }
            },
            maxResponseBytes = maxResponseBytes,
        )
        val headerMap = LinkedHashMap<String, String>()
        for ((k, v) in result.headers) {
            headerMap[k.lowercase(Locale.US)] = v
        }
        return HttpResponse(result.status, headerMap, result.body)
    }

    fun requestBrowser(
        method: String,
        path: String,
        headers: Map<String, String>,
        body: ByteArray?,
        maxResponseBytes: Int = MAX_BROWSER_RESPONSE_BYTES,
    ): BrowserHttpResponse {
        val payload = body ?: ByteArray(0)
        return executeBuffered(
            method = method,
            path = path,
            headers = headers.map { it.key to it.value },
            contentLength = payload.size.toLong(),
            writeBody = { streamHandle ->
                if (payload.isNotEmpty()) {
                    writeChunkToStream(streamHandle, payload, 0, payload.size)
                }
            },
            maxResponseBytes = maxResponseBytes,
        )
    }

    fun requestStreaming(
        method: String,
        path: String,
        headers: List<Pair<String, String>>,
        contentLength: Long,
        readChunk: (ByteArray, Int, Int) -> Int,
        maxResponseBytes: Int,
    ): HttpResponse {
        if (contentLength < 0L) throw IOException("negative contentLength: $contentLength")
        val result = executeBuffered(
            method = method,
            path = path,
            headers = headers,
            contentLength = contentLength,
            writeBody = { streamHandle ->
                streamBodyChunks(streamHandle, contentLength, readChunk)
            },
            maxResponseBytes = maxResponseBytes,
        )
        val headerMap = LinkedHashMap<String, String>()
        for ((k, v) in result.headers) {
            headerMap[k.lowercase(Locale.US)] = v
        }
        return HttpResponse(result.status, headerMap, result.body)
    }

    fun requestStreaming(
        method: String,
        path: String,
        headers: List<Pair<String, String>>,
        bodySource: BrowserRequestBodySource?,
        responseSink: BrowserResponseSink,
    ) {
        if (closed.get()) {
            val err = IOException(SESSION_UNUSABLE)
            runCatching { responseSink.onError(err) }
            throw err
        }

        var bufferedUnknownLength: ByteArray? = null
        val contentLength: Long = if (bodySource == null) {
            0L
        } else {
            bodySource.contentLength
                ?: headers.firstOrNull { it.first.equals("content-length", ignoreCase = true) }
                    ?.second?.trim()?.toLongOrNull()
                ?: run {
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(STREAM_BUFFER_BYTES)
                    try {
                        while (true) {
                            val n = bodySource.readChunk(buf, 0, buf.size)
                            if (n < 0) break
                            if (n > 0) out.write(buf, 0, n)
                        }
                        out.toByteArray().also { bufferedUnknownLength = it }.size.toLong()
                    } finally {
                        buf.fill(0)
                    }
                }
        }

        try {
            val (streamHandle, streamId) = openStream(method, path, headers, contentLength)
            var completed = false
            var sawFinalHead = false
            var cumulativeBytes = 0L
            val declaredTrailers = LinkedHashSet<String>()
            runCatching { streamObserver?.onStreamOpened(streamId) }
            try {
                runWriteAndRead(
                    streamHandle = streamHandle,
                    writeBody = { handle ->
                        val cached = bufferedUnknownLength
                        if (cached != null) {
                            if (cached.isNotEmpty()) {
                                writeChunkToStream(handle, cached, 0, cached.size)
                            }
                        } else if (bodySource != null && contentLength > 0L) {
                            streamBodyChunks(handle, contentLength, bodySource::readChunk)
                        }
                    },
                ) { event ->
                    when (event["kind"] as? String) {
                        "head" -> {
                            val status = (event["status"] as? Number)?.toInt()
                                ?: throw IOException("stream head missing status")
                            val reason = (event["reason"] as? String) ?: ""
                            var respHeaders = parseHeaderPairs(event["headers"])
                            if (status >= 200) {
                                sawFinalHead = true
                                declaredTrailers.clear()
                                respHeaders
                                    .filter { it.first.equals("trailer", ignoreCase = true) }
                                    .flatMap { it.second.split(',') }
                                    .map { it.trim().lowercase(Locale.US) }
                                    .filter { it.isNotEmpty() && it !in FORBIDDEN_TRAILER_NAMES }
                                    .forEach { declaredTrailers.add(it) }
                                if (status == 304) {
                                    respHeaders = respHeaders.filterNot {
                                        it.first.equals("transfer-encoding", ignoreCase = true)
                                    }
                                } else if (status == 205 && respHeaders.none { it.first.equals("content-length", ignoreCase = true) }) {
                                    respHeaders = respHeaders + ("content-length" to "0")
                                }
                            }
                            responseSink.onStatusAndHeaders(status, reason, respHeaders)
                            false
                        }
                        "chunk" -> {
                            val b64 = (event["data_b64"] as? String).orEmpty()
                            val chunk = if (b64.isEmpty()) ByteArray(0) else Base64.getDecoder().decode(b64)
                            if (chunk.isNotEmpty()) {
                                cumulativeBytes += chunk.size.toLong()
                                val cumInt = cumulativeBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                                runCatching {
                                    streamObserver?.onResponseDataConsumed(streamId, chunk.size, cumInt)
                                }
                                responseSink.onBodyChunk(chunk, 0, chunk.size)
                            }
                            false
                        }
                        "trailers" -> {
                            val trailers = parseHeaderPairs(event["trailers"]).filter { (k, _) ->
                                k.lowercase(Locale.US) in declaredTrailers
                            }
                            if (trailers.isNotEmpty()) {
                                responseSink.onTrailers(trailers)
                            }
                            false
                        }
                        "complete" -> {
                            if (!sawFinalHead) throw IOException("stream closed before response head")
                            completed = true
                            responseSink.onComplete()
                            true
                        }
                        else -> throw IOException("unexpected stream event kind")
                    }
                }
            } catch (t: Throwable) {
                runCatching { responseSink.onError(t) }
                throw t
            } finally {
                if (!completed) {
                    runCatching { invokeSplNoReq { PhoneRust.splStreamCancel(streamHandle) } }
                }
                runCatching { streamObserver?.onStreamTerminated(streamId, completed) }
            }
        } finally {
            bufferedUnknownLength?.fill(0)
        }
    }

    private class EarlyWriteStoppedException(val mapped: IOException) : IOException(mapped.message, mapped)

    private fun runWriteAndRead(
        streamHandle: Long,
        writeBody: (Long) -> Unit,
        onEvent: (Map<*, *>) -> Boolean,
    ) {
        var pendingWriteError: IOException? = null
        try {
            writeBody(streamHandle)
            finishStreamWrite(streamHandle)
        } catch (e: EarlyWriteStoppedException) {
            // Peer may have sent an EarlyFinal response (for example HTTP 413) while upload was in flight.
            pendingWriteError = e.mapped
        }
        while (true) {
            if (Thread.currentThread().isInterrupted) {
                throw InterruptedIOException("stream interrupted")
            }
            when (val env = invokeSplNoReq { PhoneRust.splStreamRead(streamHandle) }) {
                is SplEnvelope.Ok -> {
                    val kind = env.value["kind"] as? String
                    if (kind == "head") {
                        pendingWriteError = null
                    }
                    if (kind == "complete" && pendingWriteError != null) {
                        throw pendingWriteError
                    }
                    if (onEvent(env.value)) {
                        return
                    }
                }
                is SplEnvelope.Err -> {
                    if (pendingWriteError != null) throw pendingWriteError
                    throw streamFailure(env.error)
                }
            }
        }
    }
    private fun executeBuffered(
        method: String,
        path: String,
        headers: List<Pair<String, String>>,
        contentLength: Long,
        writeBody: (Long) -> Unit,
        maxResponseBytes: Int,
    ): BrowserHttpResponse {
        if (closed.get()) throw IOException(SESSION_UNUSABLE)
        val (streamHandle, streamId) = openStream(method, path, headers, contentLength)
        var completed = false
        var finalStatus = -1
        var finalHeaders: List<Pair<String, String>> = emptyList()
        val bodyOut = ByteArrayOutputStream()
        var totalBodyBytes = 0L
        runCatching { streamObserver?.onStreamOpened(streamId) }
        try {
            runWriteAndRead(streamHandle, writeBody) { event ->
                when (event["kind"] as? String) {
                    "head" -> {
                        val status = (event["status"] as? Number)?.toInt()
                            ?: throw IOException("stream head missing status")
                        if (status >= 200) {
                            finalStatus = status
                            finalHeaders = parseHeaderPairs(event["headers"])
                        }
                        false
                    }
                    "chunk" -> {
                        val b64 = (event["data_b64"] as? String).orEmpty()
                        val chunk = if (b64.isEmpty()) ByteArray(0) else Base64.getDecoder().decode(b64)
                        if (chunk.isNotEmpty()) {
                            val nextTotal = totalBodyBytes + chunk.size.toLong()
                            if (nextTotal > maxResponseBytes.toLong()) {
                                throw IOException("response body exceeds maximum size ($maxResponseBytes bytes)")
                            }
                            totalBodyBytes = nextTotal
                            bodyOut.write(chunk)
                            val cumInt = totalBodyBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                            runCatching {
                                streamObserver?.onResponseDataConsumed(streamId, chunk.size, cumInt)
                            }
                        }
                        false
                    }
                    "trailers" -> false
                    "complete" -> {
                        if (finalStatus < 0) throw IOException("stream closed before response head")
                        completed = true
                        true
                    }
                    else -> throw IOException("unexpected stream event kind")
                }
            }
            return BrowserHttpResponse(finalStatus, finalHeaders, bodyOut.toByteArray())
        } finally {
            if (!completed) {
                runCatching { invokeSplNoReq { PhoneRust.splStreamCancel(streamHandle) } }
            }
            runCatching { streamObserver?.onStreamTerminated(streamId, completed) }
        }
    }

    private fun openStream(
        method: String,
        path: String,
        headers: List<Pair<String, String>>,
        contentLength: Long,
    ): Pair<Long, Int> {
        val headerPairs = headers
            .filterNot { (k, _) ->
                k.equals("content-length", ignoreCase = true) || k.equals("host", ignoreCase = true)
            }
            .map { listOf(it.first, it.second) }
        val reqJson = toJson(
            mapOf(
                "method" to method,
                "path" to path,
                "headers" to headerPairs,
                "content_length" to contentLength,
                "omit_default_accept" to true,
            ),
        )
        val reply = invokeSpl(reqJson) {
            if (keyed != null) keyed.open(it) else PhoneRust.splStreamOpen(checkNotNull(sessionId), it)
        }
        return when (val env = reply) {
            is SplEnvelope.Ok -> acceptStream(env.value, {
                if (keyed != null) {
                    keyed.checkActive()
                    if (closed.get()) throw IOException(SESSION_UNUSABLE)
                }
            }) { handle -> invokeSplNoReq { PhoneRust.splStreamCancel(handle) } }
            is SplEnvelope.Err -> throw streamFailure(env.error)
        }
    }

    private fun streamBodyChunks(
        streamHandle: Long,
        contentLength: Long,
        readChunk: (ByteArray, Int, Int) -> Int,
    ) {
        val buffer = ByteArray(STREAM_BUFFER_BYTES)
        var pendingFinal: ByteArray? = null
        var pendingFinalLen = 0
        var written = 0L
        try {
            while (true) {
                if (Thread.currentThread().isInterrupted) {
                    throw InterruptedIOException("stream write interrupted")
                }
                val count = readChunk(buffer, 0, buffer.size)
                if (count < 0) {
                    val last = pendingFinal
                    if (last != null && pendingFinalLen > 0) {
                        writeChunkToStream(streamHandle, last, 0, pendingFinalLen)
                    }
                    break
                }
                if (count == 0) continue
                written += count.toLong()
                if (written > contentLength) {
                    throw IOException("streaming body exceeded declared contentLength $contentLength")
                }
                if (written == contentLength) {
                    // Hold the final chunk until readChunk confirms EOF so WindowedUpload
                    // cannot emit FLAG_CLOSE before an overlong source is detected.
                    pendingFinal = buffer.copyOf(count)
                    pendingFinalLen = count
                } else {
                    writeChunkToStream(streamHandle, buffer, 0, count)
                }
            }
        } finally {
            buffer.fill(0)
            pendingFinal?.fill(0)
        }
    }

    private fun writeChunkToStream(streamHandle: Long, bytes: ByteArray, offset: Int, length: Int) {
        var pos = offset
        var remaining = length
        while (remaining > 0) {
            if (Thread.currentThread().isInterrupted) {
                throw InterruptedIOException("stream write interrupted")
            }
            val chunkLen = minOf(remaining, STREAM_BUFFER_BYTES)
            when (val env = invokeSplNoReq { PhoneRust.splStreamWrite(streamHandle, bytes, pos, chunkLen) }) {
                is SplEnvelope.Ok -> {
                    pos += chunkLen
                    remaining -= chunkLen
                }
                is SplEnvelope.Err -> {
                    val mapped = streamFailure(env.error)
                    if (env.error.code == "carrier_closed") {
                        throw EarlyWriteStoppedException(mapped)
                    }
                    throw mapped
                }
            }
        }
    }

    private fun finishStreamWrite(streamHandle: Long) {
        when (val env = invokeSplNoReq { PhoneRust.splStreamFinishWrite(streamHandle) }) {
            is SplEnvelope.Ok -> Unit
            is SplEnvelope.Err -> throw streamFailure(env.error)
        }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            if (keyed != null) {
                keyed.close()
                return
            }
            val legacy = checkNotNull(sessionId)
            runCatching { invokeSplNoReq { PhoneRust.splSessionShutdown(legacy) } }
            runCatching { invokeSplNoReq { PhoneRust.splSessionDestroy(legacy) } }
        }
    }

    companion object {
        private const val STREAM_BUFFER_BYTES = 64 * 1024

        fun admitted(streams: KeyedSetup.Streams): RustSplSession = RustSplSession(
            sessionId = null, keyed = streams, isRelay = false, directAddress = null,
            streamObserver = null, verdictListener = null, waitingTimeoutMillis = 0, readIdleTimeoutMillis = 0,
        )

        fun openDirect(
            endpoint: DirectEndpoint,
            credential: ClientCredential,
            streamObserver: PlStreamObserver? = null,
            directDialObserver: DirectDialObserver? = null,
            verdictListener: JournalVerdictListener? = null,
        ): RustSplSession {
            try {
                directDialObserver?.onDirectDialAttempt(endpoint.host, endpoint.port)
            } catch (_: Throwable) {
                // Optional telemetry must never alter the production dial.
            }
            val caPem = credential.caChainPem.firstOrNull()
                ?: throw IOException("credential missing CA certificate")
            val instanceId = runCatching { jidFromCaPem(caPem) }.getOrDefault("")
            val createReq = toJson(
                mapOf(
                    "credential" to credentialPayloadMap(
                        credential = credential,
                        instanceId = instanceId,
                        endpoints = listOf(mapOf("host" to endpoint.host, "port" to endpoint.port)),
                        relayOrigin = null,
                        deviceToken = null,
                    ),
                    "mode" to "direct_only",
                    "max_direct_attempts" to 1,
                    "max_relay_attempts" to 0,
                    "auto_refresh" to false,
                    "strict_https_relay" to true,
                    "no_redial_on_drop" to true,
                    "direct_verdict_timeout_ms" to DEFAULT_DIRECT_VERDICT_TIMEOUT_MS,
                    "keepalive" to mapOf(
                        "interval_ms" to 15_000L,
                        "deadline_ms" to SOCKET_TIMEOUT_MS.toLong(),
                        "missed_limit" to 2,
                        "run_on_relay" to false,
                    ),
                ),
            )
            val addr = displayAddress(endpoint.host, endpoint.port)
            return createAndConnect(
                createReq = createReq,
                isRelay = false,
                directAddress = addr,
                streamObserver = streamObserver,
                verdictListener = verdictListener,
                waitingTimeoutMillis = DEFAULT_DIRECT_VERDICT_TIMEOUT_MS,
                readIdleTimeoutMillis = 0L,
            )
        }

        fun openRelay(
            relayOrigin: String,
            instanceId: String,
            deviceToken: String,
            credential: ClientCredential,
            streamObserver: PlStreamObserver? = null,
            dialObserver: RelayDialObserver? = null,
            verdictListener: JournalVerdictListener? = null,
            waitingTimeoutMillis: Long = DEFAULT_RELAY_VERDICT_TIMEOUT_MS,
            readIdleTimeoutMillis: Long = 0L,
        ): RustSplSession {
            val origin = parseProductionRelayOrigin(relayOrigin)
                ?: throw IllegalStateException("invalid relay origin: $relayOrigin")
            try {
                dialObserver?.onRelayDialAttempt(1, origin.host, origin.effectivePort)
            } catch (_: Throwable) {
                // Optional telemetry must never alter the production dial.
            }
            val keepalive = if (readIdleTimeoutMillis > 0L) {
                mapOf(
                    "interval_ms" to (readIdleTimeoutMillis / 2L).coerceAtLeast(1L),
                    "deadline_ms" to readIdleTimeoutMillis,
                    "missed_limit" to 1,
                    "run_on_relay" to true,
                )
            } else {
                mapOf(
                    "interval_ms" to 15_000L,
                    "deadline_ms" to 30_000L,
                    "missed_limit" to 2,
                    "run_on_relay" to false,
                )
            }
            val createReq = toJson(
                mapOf(
                    "credential" to credentialPayloadMap(
                        credential = credential,
                        instanceId = instanceId,
                        endpoints = emptyList(),
                        relayOrigin = origin.httpsBase,
                        deviceToken = deviceToken,
                    ),
                    "mode" to "relay_only",
                    "max_direct_attempts" to 0,
                    "max_relay_attempts" to 1,
                    "auto_refresh" to false,
                    "strict_https_relay" to true,
                    "no_redial_on_drop" to true,
                    "relay_verdict_timeout_ms" to waitingTimeoutMillis,
                    "keepalive" to keepalive,
                ),
            )
            return createAndConnect(
                createReq = createReq,
                isRelay = true,
                directAddress = null,
                streamObserver = streamObserver,
                verdictListener = verdictListener,
                waitingTimeoutMillis = waitingTimeoutMillis,
                readIdleTimeoutMillis = readIdleTimeoutMillis,
            )
        }

        private fun createAndConnect(
            createReq: String,
            isRelay: Boolean,
            directAddress: String?,
            streamObserver: PlStreamObserver?,
            verdictListener: JournalVerdictListener?,
            waitingTimeoutMillis: Long,
            readIdleTimeoutMillis: Long,
        ): RustSplSession {
            val sessionId = when (val env = invokeSpl(createReq) { PhoneRust.splSessionCreate(it) }) {
                is SplEnvelope.Ok -> (env.value["session_id"] as? Number)?.toLong()
                    ?: throw IOException("spl_session_create missing session_id")
                is SplEnvelope.Err -> throw mapSplError(
                    err = env.error,
                    isRelay = isRelay,
                    directAddress = directAddress,
                    verdictListener = verdictListener,
                    waitingTimeoutMillis = waitingTimeoutMillis,
                    readIdleTimeoutMillis = 0L,
                )
            }
            val session = RustSplSession(
                sessionId = sessionId,
                isRelay = isRelay,
                directAddress = directAddress,
                streamObserver = streamObserver,
                verdictListener = verdictListener,
                waitingTimeoutMillis = waitingTimeoutMillis,
                readIdleTimeoutMillis = readIdleTimeoutMillis,
            )
            try {
                when (val env = invokeSplNoReq { PhoneRust.splSessionConnect(sessionId, null) }) {
                    is SplEnvelope.Ok -> {
                        session.reportAcceptedOnce()
                        return session
                    }
                    is SplEnvelope.Err -> throw mapSplError(
                        err = env.error,
                        isRelay = isRelay,
                        directAddress = directAddress,
                        verdictListener = session.verdictListenerOnce(),
                        waitingTimeoutMillis = waitingTimeoutMillis,
                        readIdleTimeoutMillis = 0L,
                    )
                }
            } catch (t: Throwable) {
                runCatching { session.close() }
                throw t
            }
        }

        private fun withDefaultAcceptJson(headers: List<Pair<String, String>>): List<Pair<String, String>> {
            return if (headers.any { it.first.equals("accept", ignoreCase = true) }) {
                headers
            } else {
                headers + ("accept" to "application/json")
            }
        }

        private fun parseHeaderPairs(raw: Any?): List<Pair<String, String>> {
            val list = raw as? List<*> ?: return emptyList()
            val out = ArrayList<Pair<String, String>>(list.size)
            for (item in list) {
                val pair = item as? List<*> ?: continue
                if (pair.size >= 2) {
                    val name = pair[0] as? String ?: continue
                    val value = pair[1] as? String ?: ""
                    out.add(name to value)
                }
            }
            return out
        }
    }
}
