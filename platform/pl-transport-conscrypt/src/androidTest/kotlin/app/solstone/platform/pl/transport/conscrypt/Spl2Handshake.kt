// Synthetic SPL/2 client. The instrumentation runner supplies the rustls peer's
// loopback endpoint and its ephemeral certificate fingerprint for this run.
package app.solstone.platform.pl.transport.conscrypt

import android.os.Bundle
import android.util.Base64
import androidx.test.platform.app.InstrumentationRegistry
import app.solstone.core.pl.ByteDuplex
import java.io.DataInputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.MessageDigest
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSocket
import org.conscrypt.Conscrypt
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test

private typealias Export = (String, ByteArray?) -> ByteArray

private const val ALPN = "solstone-spl/2"

private fun DataInputStream.takeBytes(n: Int) = ByteArray(n).also { readFully(it) }

private fun pem(label: String, bytes: ByteArray) =
    "-----BEGIN $label-----\n" +
        Base64.encodeToString(bytes, Base64.NO_WRAP) +
        "\n-----END $label-----"

private class Channel(val input: DataInputStream, val output: OutputStream, val export: Export) {
    val cb = export("EXPORTER-Channel-Binding", null)

    fun send(data: ByteArray) {
        output.write(data)
        output.flush()
    }

    fun post(
        id: Int,
        path: String,
        contentType: String,
        body: ByteArray,
        status: String,
    ): ByteArray {
        val message =
            text(
                "POST $path HTTP/1.1\r\nContent-Type: $contentType\r\nContent-Length: ${body.size}\r\n\r\n"
            ) + body
        require(message.size <= 65535)
        send(
            byteArrayOf(
                0,
                0,
                0,
                id.toByte(),
                7,
                0,
                (message.size ushr 8).toByte(),
                message.size.toByte(),
            ) + message
        )
        check(
            input.readInt() == id && input.readUnsignedByte() == 6 && input.readUnsignedByte() == 0
        )
        val response = String(input.takeBytes(input.readUnsignedShort()), Charsets.UTF_8)
        check(response.startsWith("HTTP/1.1 $status\r\n") && response.contains("\r\n\r\n"))
        return response.substringAfter("\r\n\r\n").toByteArray()
    }
}

class Spl2Handshake {
    private val args = InstrumentationRegistry.getArguments()

    private fun connect(relay: Boolean, run: (Channel) -> Unit) {
        val host = args.getString("host")!!
        val port = args.getString("port")!!.toInt()
        fun checkPeer(session: SSLSession, selected: String?) {
            check(session.protocol == "TLSv1.3" && selected == ALPN)
            check(
                session.peerCertificates.size == 1 &&
                    hash(session.peerCertificates.single().encoded).hex() == args.getString("pin")
            )
        }
        if (relay) {
            val engine = certlessEngine(host, port)
            check(Conscrypt.isConscrypt(engine))
            Conscrypt.setApplicationProtocols(engine, arrayOf(ALPN))
            Socket(host, port).use { carrier ->
                carrier.soTimeout = 15000
                val raw =
                    object : ByteDuplex {
                        override val input = carrier.getInputStream()
                        override val output = carrier.getOutputStream()

                        override fun close() = carrier.close()
                    }
                TlsEngineDuplex(engine, raw).use { inner ->
                    checkPeer(engine.session, Conscrypt.getApplicationProtocol(engine))
                    run(
                        Channel(DataInputStream(inner.input), inner.output) { label, context ->
                            requireNotNull(
                                Conscrypt.exportKeyingMaterial(engine, label, context, 32)
                            )
                        }
                    )
                }
            }
        } else {
            (certlessFactory().createSocket() as SSLSocket).use { socket ->
                check(Conscrypt.isConscrypt(socket))
                socket.enabledProtocols = arrayOf("TLSv1.3")
                Conscrypt.setApplicationProtocols(socket, arrayOf(ALPN))
                socket.soTimeout = 15000
                socket.connect(InetSocketAddress(host, port), 15000)
                socket.startHandshake()
                checkPeer(socket.session, Conscrypt.getApplicationProtocol(socket))
                run(
                    Channel(DataInputStream(socket.inputStream), socket.outputStream) {
                        label,
                        context ->
                        requireNotNull(Conscrypt.exportKeyingMaterial(socket, label, context, 32))
                    }
                )
            }
        }
    }

    private fun receipt(id: ByteArray, stage: String, cb: ByteArray, ekdf: ByteArray? = null) {
        val values =
            JSONObject()
                .put("id", id.hex())
                .put("stage", stage)
                .put("role", "android")
                .put("cb", hash(cb).hex())
        if (ekdf != null) values.put("ekdf", hash(ekdf).hex())
        InstrumentationRegistry.getInstrumentation()
            .sendStatus(2, Bundle().apply { putString("receipt", values.toString()) })
    }

    @Test
    fun pairThenProve() {
        assumeTrue(args.containsKey("host"))
        val fixture =
            InstrumentationRegistry.getInstrumentation()
                .context
                .assets
                .open("spl2.json")
                .bufferedReader()
                .use { JSONObject(it.readText()).getJSONObject("fixture") }
        for (relay in listOf(false, true)) {
            val version: Byte = if (relay) 8 else 7
            val w = fixture.b("w")
            if (relay) w[15] = (w[15].toInt() xor 1).toByte()
            lateinit var id: ByteArray
            lateinit var keys: Keys
            connect(relay) { c ->
                val root = mac(text("solstone/spl/pair/v2"), fixture.b("psec"))
                val tag =
                    mac(
                        expand(root, field(text("device"))),
                        field(text("solstone/spl/pair/device/v2"), byteArrayOf(version), c.cb),
                    )
                c.send(byteArrayOf(17) + w + tag)
                check(c.input.readUnsignedByte() == 18)
                val body = c.input.takeBytes(c.input.readUnsignedShort())
                val expected =
                    mac(
                        expand(root, field(text("home"))),
                        field(text("solstone/spl/pair/home/v2"), c.cb, tag, hash(body)),
                    )
                check(MessageDigest.isEqual(expected, c.input.takeBytes(32)))
                val parsed = DataInputStream(body.inputStream())
                id = parsed.takeBytes(16)
                val ca = parsed.takeBytes(parsed.readUnsignedShort())
                val sig = parsed.takeBytes(parsed.readUnsignedShort())
                val bundle = parsed.takeBytes(parsed.readUnsignedShort())
                check(
                    parsed.available() == 0 &&
                        bundle.isNotEmpty() == relay &&
                        ca.contentEquals(fixture.b("ca"))
                )
                val anchor = cert(ca)
                anchor.verify(anchor.publicKey)
                check(
                    verify(
                        anchor.publicKey.encoded,
                        field(text("solstone/spl/pair/ident/v2"), c.cb, w),
                        sig,
                    )
                )
                val csr = fixture.b("csr")
                val request =
                    JSONObject()
                        .put("device_label", "synthetic")
                        .put("csr", pem("CERTIFICATE REQUEST", csr))
                val issued =
                    JSONObject(
                        String(
                            c.post(
                                1,
                                "/app/network/pair",
                                "application/json",
                                request.toString().toByteArray(),
                                "200 OK",
                            )
                        )
                    )
                val leaf = fixture.b("leaf")
                check(issued.getString("client_cert") == pem("CERTIFICATE", leaf))
                cert(leaf).verify(anchor.publicKey)
                val cid = hash(leaf)
                check(issued.getString("cid") == "sha256:" + cid.hex())
                val ek =
                    c.export("EXPERIMENTAL-solstone-spl-kdf-v2", hash(field(tag, hash(body), csr)))
                keys = gen(mac(ek, fixture.b("psec")), jid(fixture), id, cid)
                val commit =
                    byteArrayOf(19) +
                        mac(keys.getValue("d2h"), field(text("solstone/spl/commit/v2"), c.cb))
                check(
                    c.post(
                            3,
                            "/app/network/pair/commit",
                            "application/octet-stream",
                            commit,
                            "204 No Content",
                        )
                        .isEmpty()
                )
                receipt(id, "pair", c.cb, ek)
            }
            connect(relay) { c ->
                val a = byteArrayOf(1, 2, 0) + id + td(keys, c.cb, id, 0)
                c.send(a)
                check(decision(keys, c.cb, id, a, c.input.takeBytes(34)) == "admit")
                receipt(id, "auth", c.cb)
            }
        }
    }
}
