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

private val groups = arrayOf("X25519MLKEM768", "P-384")

private fun checkGroup(group: String?) {
    check(group == "X25519MLKEM768" || group == "P-384" || group == "secp384r1") {
        "Unexpected TLS group $group"
    }
}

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

    private fun connect(
        relay: Boolean,
        host: String = args.getString("host")!!,
        port: Int = args.getString("port")!!.toInt(),
        pin: String = args.getString("pin")!!,
        run: (Channel) -> Unit,
    ) {
        fun checkPeer(session: SSLSession, selected: String?) {
            check(session.protocol == "TLSv1.3" && selected == ALPN)
            check(session.localCertificates.isNullOrEmpty())
            check(
                session.peerCertificates.size == 1 &&
                    hash(session.peerCertificates.single().encoded).hex() == pin
            )
            transportLeafChecks(session.peerCertificates.single().encoded)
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
                    checkGroup(Conscrypt.getGroupName(engine))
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
                Conscrypt.setNamedGroups(socket, groups)
                Conscrypt.setApplicationProtocols(socket, arrayOf(ALPN))
                socket.soTimeout = 15000
                socket.connect(InetSocketAddress(host, port), 15000)
                socket.startHandshake()
                checkPeer(socket.session, Conscrypt.getApplicationProtocol(socket))
                checkGroup(Conscrypt.getGroupName(socket))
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

    private fun receipt(
        id: ByteArray,
        stage: String,
        cb: ByteArray,
        ekdf: ByteArray? = null,
        successor: ByteArray? = null,
        identity: ByteArray? = null,
    ) {
        val values =
            JSONObject()
                .put("id", id.hex())
                .put("stage", stage)
                .put("role", "android")
                .put("cb", hash(cb).hex())
        if (successor != null) values.put("successor", successor.hex())
        if (identity != null)
            values.put("identity", hash(identity).hex()).put("decision", "send_move")
        if (ekdf != null) values.put("ekdf", hash(ekdf).hex())
        InstrumentationRegistry.getInstrumentation()
            .sendStatus(2, Bundle().apply { putString("receipt", values.toString()) })
    }

    @Test
    fun optionalCertificateRequest() {
        val serverKeys =
            java.security.KeyPairGenerator.getInstance("EC")
                .apply { initialize(java.security.spec.ECGenParameterSpec("secp384r1")) }
                .generateKeyPair()
        val der = TestJournalPki.issue(serverKeys, "fixture", serverKeys, "fixture", false, true)
        val secret = CharArray(0)
        val store =
            java.security.KeyStore.getInstance(java.security.KeyStore.getDefaultType()).apply {
                load(null, secret)
                setKeyEntry("server", serverKeys.private, secret, arrayOf(cert(der)))
            }
        val managers =
            javax.net.ssl.KeyManagerFactory.getInstance(
                    javax.net.ssl.KeyManagerFactory.getDefaultAlgorithm()
                )
                .apply { init(store, secret) }
        val ctx = javax.net.ssl.SSLContext.getInstance("TLS", Conscrypt.newProvider())
        ctx.init(managers.keyManagers, null, null)
        val bind = java.net.InetAddress.getByName("127.0.0.1")
        for (relay in listOf(false, true)) {
            (ctx.serverSocketFactory.createServerSocket(0, 1, bind)
                    as javax.net.ssl.SSLServerSocket)
                .use { listener ->
                    listener.soTimeout = 15000
                    val observed =
                        java.util.concurrent.FutureTask {
                            (listener.accept() as SSLSocket).use { peer ->
                                peer.soTimeout = 15000
                                peer.enabledProtocols = arrayOf("TLSv1.3")
                                Conscrypt.setNamedGroups(peer, groups)
                                peer.wantClientAuth = true
                                Conscrypt.setApplicationProtocols(peer, arrayOf(ALPN))
                                check(peer.wantClientAuth)
                                peer.startHandshake()
                                val certificates =
                                    try {
                                        peer.session.peerCertificates.size
                                    } catch (_: javax.net.ssl.SSLPeerUnverifiedException) {
                                        0
                                    }
                                check(peer.inputStream.read() == 0x67)
                                peer.outputStream.write(certificates)
                                peer.outputStream.flush()
                                certificates
                            }
                        }
                    Thread(observed, "spl2-cert-control").start()
                    connect(relay, "127.0.0.1", listener.localPort, hash(der).hex()) { c ->
                        c.send(byteArrayOf(0x67))
                        check(c.input.readUnsignedByte() == 0)
                    }
                    check(observed.get(15, java.util.concurrent.TimeUnit.SECONDS) == 0)
                    InstrumentationRegistry.getInstrumentation()
                        .sendStatus(
                            2,
                            Bundle().apply {
                                putString(
                                    "certificate_request",
                                    if (relay) "engine:empty" else "socket:empty",
                                )
                            },
                        )
                }
        }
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
            lateinit var storedCa: ByteArray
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
                storedCa = ca
                val spki = rawCertKey(ca)
                val localJid = app.solstone.core.crypto.jidFromSpkiDer(spki)
                if (relay)
                    check(
                        usableRelay(
                            bundle,
                            "https://relay.example",
                            localJid,
                            System.currentTimeMillis() / 1000,
                        )
                    )
                val anchor = cert(ca)
                check(anchor.subjectX500Principal == anchor.issuerX500Principal)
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
            // Only backup-eligible keys enter the restored-device fixture.
            val restored = keys.filterKeys { it in setOf("kmig", "md2h", "mh2d", "rm") }
            lateinit var successor: ByteArray
            lateinit var successorKeys: Keys
            connect(relay) { c ->
                val auth = byteArrayOf(1, 2, 1) + id + td(restored, c.cb, id, 1)
                c.send(auth)
                check(decision(restored, c.cb, id, auth, c.input.takeBytes(34)) == "move-only")
                val type = c.input.readUnsignedByte()
                check(type == 0x33)
                val identity = byteArrayOf(type.toByte()) + field(c.input.variable())
                check(verifiedMoveIdentity(identity, c.cb, id, rawCertKey(storedCa)))
                val op = fixture.b("op")
                val nonce = fixture.b("nd")
                val csr = fixture.b("new_csr")
                c.send(byteArrayOf(0x31) + op + nonce + field(csr))
                val head = c.input.exact(65)
                val moved = head + field(c.input.variable())
                val (handle, homeNonce, cid) = checkedMoved(moved, op, csr, storedCa)
                val root = mac(nonce + homeNonce, restored.getValue("kmig"))
                val base = expand(root, field(text("solstone/spl/rekey/v2"), op, handle))
                successor = handle
                successorKeys = gen(base, jid(fixture), handle, cid)
                receipt(id, "move", c.cb, successor = successor, identity = identity)
            }
            connect(relay) { c ->
                val a = byteArrayOf(1, 2, 0) + successor + td(successorKeys, c.cb, successor, 0)
                c.send(a)
                check(decision(successorKeys, c.cb, successor, a, c.input.exact(34)) == "admit")
                receipt(id, "successor", c.cb, successor = successor)
            }
        }
    }
}
