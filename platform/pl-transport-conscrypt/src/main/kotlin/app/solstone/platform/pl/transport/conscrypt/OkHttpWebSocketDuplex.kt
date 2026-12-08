// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.pl.transport.conscrypt

import app.solstone.core.pl.ByteDuplex
import app.solstone.core.pl.LedgerCategory
import app.solstone.core.pl.LiveRoot
import app.solstone.core.pl.MemoryLedger
import app.solstone.core.pl.RelayTransportFailure
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString

internal interface BinaryWebSocket {
    fun send(bytes: ByteString): Boolean
    fun close(code: Int, reason: String?)
}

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

class OkHttpWebSocketDuplex internal constructor(
    socket: BinaryWebSocket,
    private val capacityBytes: Int = DEFAULT_BUFFER_BYTES,
    private val waitingTimeoutMillis: Long = 0L,
    private val readIdleTimeoutMillis: Long = 0L,
) : ByteDuplex, LiveRoot {
    override val category: LedgerCategory = LedgerCategory.WS_QUEUED_CURRENT
    override val capacity: Long
        get() = synchronized(lock) { bufferedBytes.toLong() + (current?.size?.toLong() ?: 0L) }
    override fun retainedBytes(): Long = capacity

    init {
        MemoryLedger.registerRoot(this)
    }
    private val lock = Object()
    private val queue = ArrayDeque<ByteArray>()
    private var bufferedBytes = 0
    private var current: ByteArray? = null
    private var currentOffset = 0
    private var failure: IOException? = null
    private var inboundClosed = false
    private var inboundEverReceived = false
    private var closed = false
    private var socket: BinaryWebSocket? = socket

    internal constructor(
        capacityBytes: Int = DEFAULT_BUFFER_BYTES,
        waitingTimeoutMillis: Long = 0L,
        readIdleTimeoutMillis: Long = 0L,
    ) : this(NoSocket, capacityBytes, waitingTimeoutMillis, readIdleTimeoutMillis) {
        socket = null
    }

    override val input: InputStream = WsInputStream()
    override val output: OutputStream = WsOutputStream()
    override val isClosedOrFailed: Boolean
        get() = synchronized(lock) { closed || inboundClosed || failure != null }

    internal fun attach(socket: BinaryWebSocket) {
        synchronized(lock) {
            this.socket = socket
            lock.notifyAll()
        }
    }

    internal fun receive(bytes: ByteString) {
        if (bytes.size == 0) return
        val data = bytes.toByteArray()
        synchronized(lock) {
            while (!closed && failure == null && bufferedBytes + data.size > capacityBytes) {
                lock.wait()
            }
            if (closed || failure != null) {
                return
            }
            inboundEverReceived = true
            queue.addLast(data)
            bufferedBytes += data.size
            lock.notifyAll()
        }
    }

    internal fun closeInbound() {
        synchronized(lock) {
            inboundClosed = true
            lock.notifyAll()
        }
    }

    internal fun closeFromWebSocket(code: Int, reason: String) {
        if (code == 1000) {
            closeInbound()
        } else {
            fail(RelayWebSocketClosedException(code, reason))
        }
    }

    internal fun fail(error: IOException) {
        synchronized(lock) {
            failure = error
            inboundClosed = true
            lock.notifyAll()
        }
    }

    /**
     * The relay's connection failed with [cause] (and the upgrade's HTTP [status], if it got one).
     * Whatever caused it, an alert on the relay's own TLS included, the failure is the relay's, so
     * it is raised as a [RelayTransportFailure] the alert classifier never reads into.
     */
    internal fun failFromWebSocket(cause: Throwable, status: Int?) {
        fail(
            if (status != null) {
                RelayPairWindowUnavailableException(status, cause)
            } else {
                RelayTransportFailedException("WebSocket failed", cause)
            },
        )
    }

    internal fun failureOrNull(): IOException? =
        synchronized(lock) {
            failure
        }

    override fun close() {
        MemoryLedger.unregisterRoot(this)
        val toClose: BinaryWebSocket?
        synchronized(lock) {
            if (closed) {
                return
            }
            closed = true
            inboundClosed = true
            toClose = socket
            lock.notifyAll()
        }
        toClose?.close(1000, "closed")
    }

    private fun socketOrThrow(): BinaryWebSocket {
        synchronized(lock) {
            while (socket == null && failure == null && !closed) {
                lock.wait()
            }
            failure?.let { throw it }
            if (closed) {
                throw IOException("WebSocket duplex is closed")
            }
            return socket ?: throw IOException("WebSocket was not opened")
        }
    }

    private inner class WsInputStream : InputStream() {
        override fun read(): Int {
            val one = ByteArray(1)
            val read = read(one, 0, 1)
            return if (read < 0) -1 else one[0].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) {
                return 0
            }
            synchronized(lock) {
                val waitingForFirstByte = !inboundEverReceived
                val timeoutMillis = if (waitingForFirstByte) waitingTimeoutMillis else readIdleTimeoutMillis
                val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
                while (current == null && queue.isEmpty() && failure == null && !inboundClosed) {
                    if (timeoutMillis == 0L) {
                        lock.wait()
                        continue
                    }
                    val remainingNanos = deadlineNanos - System.nanoTime()
                    if (remainingNanos <= 0L) {
                        if (waitingForFirstByte) throw RelayDialWaitingException(timeoutMillis)
                        throw RelayReadIdleTimeoutException(timeoutMillis)
                    }
                    TimeUnit.NANOSECONDS.timedWait(lock, remainingNanos)
                }
                failure?.let { throw it }
                if (current == null) {
                    current = if (queue.isEmpty()) null else queue.removeFirst()
                    currentOffset = 0
                }
                val source = current ?: return -1
                val count = minOf(len, source.size - currentOffset)
                source.copyInto(b, off, currentOffset, currentOffset + count)
                currentOffset += count
                if (currentOffset == source.size) {
                    bufferedBytes -= source.size
                    current = null
                    currentOffset = 0
                    lock.notifyAll()
                }
                return count
            }
        }
    }

    private inner class WsOutputStream : OutputStream() {
        override fun write(b: Int) {
            write(byteArrayOf(b.toByte()))
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            var offset = off
            var remaining = len
            while (remaining > 0) {
                val count = minOf(MAX_WS_CHUNK_BYTES, remaining)
                val sent = socketOrThrow().send(b.toByteString(offset, count))
                if (!sent) {
                    throw IOException("WebSocket send failed")
                }
                offset += count
                remaining -= count
            }
        }
    }

    private object NoSocket : BinaryWebSocket {
        override fun send(bytes: ByteString): Boolean = false
        override fun close(code: Int, reason: String?) = Unit
    }

    companion object {
        internal const val MAX_WS_CHUNK_BYTES = 64 * 1024
        private const val DEFAULT_BUFFER_BYTES = 256 * 1024
        private const val OPEN_TIMEOUT_SECONDS = 30L

        fun open(
            client: OkHttpClient,
            request: Request,
            waitingTimeoutMillis: Long = 0L,
            readIdleTimeoutMillis: Long = 0L,
        ): OkHttpWebSocketDuplex {
            val duplex = OkHttpWebSocketDuplex(
                waitingTimeoutMillis = waitingTimeoutMillis,
                readIdleTimeoutMillis = readIdleTimeoutMillis,
            )
            val opened = CountDownLatch(1)
            val webSocket = client.newWebSocket(
                request,
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        duplex.attach(OkHttpBinaryWebSocket(webSocket))
                        opened.countDown()
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        duplex.fail(IOException("WebSocket text frames not permitted in binary transport"))
                        webSocket.close(1002, "protocol error")
                    }

                    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                        if (bytes.size > MAX_WS_CHUNK_BYTES) {
                            duplex.fail(IOException("WebSocket binary frame exceeds 64 KiB maximum"))
                            webSocket.close(1009, "message too big")
                            return
                        }
                        duplex.receive(bytes)
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        duplex.closeFromWebSocket(code, reason)
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        duplex.closeFromWebSocket(code, reason)
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        duplex.failFromWebSocket(t, response?.code)
                        opened.countDown()
                    }
                },
            )
            if (!opened.await(OPEN_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                webSocket.close(1000, "open timeout")
                duplex.close()
                throw IOException("timed out opening WebSocket")
            }
            duplex.failureOrNull()?.let { throw it }
            return duplex
        }
    }
}

private class OkHttpBinaryWebSocket(private val webSocket: WebSocket) : BinaryWebSocket {
    override fun send(bytes: ByteString): Boolean = webSocket.send(bytes)

    override fun close(code: Int, reason: String?) {
        webSocket.close(code, reason)
    }
}
