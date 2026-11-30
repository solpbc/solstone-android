// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.pl.transport.conscrypt

import app.solstone.core.crypto.sha256
import app.solstone.core.identity.ClientCredential
import app.solstone.core.identity.ClientCredentialStore
import app.solstone.core.identity.IdentityStore
import app.solstone.core.model.PairedHome
import app.solstone.core.pl.ByteDuplex
import app.solstone.core.pl.DirectEndpoint
import app.solstone.core.pl.EndpointStore
import app.solstone.core.pl.HandshakeFailure
import app.solstone.core.pl.JournalRefusalException
import app.solstone.core.pl.JournalVerdictListener
import app.solstone.core.pl.handshakeFailureOf
import app.solstone.core.pl.journalRefusalIn
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList

/** What a verdict listener heard, in order. */
class RecordingVerdicts : JournalVerdictListener {
    val heard = CopyOnWriteArrayList<String>()

    override fun onAccepted() {
        heard += "accepted"
    }

    override fun onRefused(refusal: JournalRefusalException) {
        heard += "refused ${refusal.failure} ${refusal.alertCode}"
    }
}

/** How one dial and status request ended, as the refusal rule classifies it. */
/** [failure] is null when the request was answered. */
data class DialResult(val failure: HandshakeFailure?, val alertCode: Int?, val error: Throwable?)

/** A TCP connection as a [ByteDuplex], standing in for the relay's opaque byte pipe. */
class PlainSocketDuplex(private val socket: Socket) : ByteDuplex {
    override val input: InputStream = socket.getInputStream()
    override val output: OutputStream = socket.getOutputStream()
    override fun close() = socket.close()
}

/** Dial [port] directly with the production opener, then send the status request. */
fun dialDirect(port: Int, credential: ClientCredential, listener: JournalVerdictListener?): DialResult =
    classify {
        openAuthenticatedClient(DirectEndpoint("127.0.0.1", port), credential, verdictListener = listener).use { client ->
            client.request("GET", "/app/network/api/status", emptyMap(), ByteArray(0))
        }
    }

/** Dial [port] through the production engine path (the relay's inner TLS), then send the request. */
fun dialEngine(port: Int, credential: ClientCredential, listener: JournalVerdictListener?): DialResult =
    dialThrough({ PlainSocketDuplex(Socket(InetAddress.getByName("127.0.0.1"), port)) }, credential, listener)

fun dialThrough(open: () -> ByteDuplex, credential: ClientCredential, listener: JournalVerdictListener?): DialResult =
    classify {
        openRelayClient(
            host = "127.0.0.1",
            port = 443,
            tunnelOpener = TunnelOpener { open() },
            tlsMode = RelayTlsMode.Authenticated(credential),
            verdictListener = listener,
        ).use { relay -> relay.client.request("GET", "/app/network/api/status", emptyMap(), ByteArray(0)) }
    }

private fun classify(block: () -> Unit): DialResult =
    try {
        block()
        DialResult(null, null, null)
    } catch (e: Throwable) {
        DialResult(handshakeFailureOf(e), journalRefusalIn(e)?.alertCode, e)
    }

/** Build a v05 direct pair link pinned to [caDer] pointing at [ips] on [port]. */
fun directPairLinkForTest(
    port: Int,
    caDer: ByteArray,
    ips: List<ByteArray> = listOf(byteArrayOf(127, 0, 0, 1)),
): String {
    val bytes = ByteArray(37 + 4 * ips.size)
    bytes[0] = 0x05
    bytes[1] = 0x01
    bytes[2] = ips.size.toByte()
    bytes[3] = ((port shr 8) and 0xff).toByte()
    bytes[4] = (port and 0xff).toByte()
    ips.forEachIndexed { index, ip -> ip.copyInto(bytes, 5 + 4 * index) }
    val nonceOffset = 5 + 4 * ips.size
    for (i in 0 until 16) bytes[nonceOffset + i] = (0x20 + i).toByte()
    sha256(caDer).copyInto(bytes, nonceOffset + 16, 0, 16)
    return "https://go.solstone.app/p#${encodeTestCrockford(bytes)}"
}

private fun encodeTestCrockford(bytes: ByteArray): String {
    val alphabet = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
    val output = StringBuilder()
    var buffer = 0
    var bits = 0
    bytes.forEach { raw ->
        buffer = (buffer shl 8) or (raw.toInt() and 0xff)
        bits += 8
        while (bits >= 5) {
            bits -= 5
            output.append(alphabet[(buffer shr bits) and 31])
            buffer = buffer and ((1 shl bits) - 1)
        }
    }
    if (bits > 0) output.append(alphabet[(buffer shl (5 - bits)) and 31])
    return output.toString()
}

object NoOpCredentialStore : ClientCredentialStore {
    override fun save(credential: ClientCredential) = Unit
    override fun load(): ClientCredential? = null
    override fun clear() = Unit
}

object NoOpIdentityStore : IdentityStore {
    override fun save(home: PairedHome) = Unit
    override fun load(): PairedHome? = null
    override fun clear() = Unit
}

object NoOpEndpointStore : EndpointStore {
    override fun save(endpoint: DirectEndpoint) = Unit
    override fun load(): DirectEndpoint? = null
    override fun clear() = Unit
}
