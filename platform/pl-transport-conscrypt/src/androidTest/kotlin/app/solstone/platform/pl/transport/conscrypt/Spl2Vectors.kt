package app.solstone.platform.pl.transport.conscrypt

import androidx.test.platform.app.InstrumentationRegistry
import app.solstone.core.crypto.jidFromSpkiDer
import app.solstone.core.pl.journalMarkFromJid
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import org.conscrypt.Conscrypt
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

internal typealias Keys = Map<String, ByteArray>

internal fun text(s: String) = s.toByteArray(Charsets.US_ASCII)

internal fun String.bytes() = chunked(2).map { it.toInt(16).toByte() }.toByteArray()

internal fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

internal fun JSONObject.b(k: String) = getString(k).bytes()

internal fun field(vararg args: ByteArray): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    for (a in args) {
        require(a.size <= 65535)
        out.write(a.size ushr 8)
        out.write(a.size and 255)
        out.write(a)
    }
    return out.toByteArray()
}

private val provider = Conscrypt.newProvider()

internal fun hash(b: ByteArray) = MessageDigest.getInstance("SHA-256", provider).digest(b)

internal fun mac(k: ByteArray, b: ByteArray) =
    Mac.getInstance("HmacSHA256", provider).run {
        init(SecretKeySpec(k, "HmacSHA256"))
        doFinal(b)
    }

internal fun expand(k: ByteArray, info: ByteArray) = mac(k, info + byteArrayOf(1))

internal fun gen(root: ByteArray, j: ByteArray, id: ByteArray, cid: ByteArray): Keys {
    val k = mutableMapOf<String, ByteArray>()
    for (n in listOf("kdev", "kmig")) k[n] =
        expand(root, field(text("solstone/spl/$n/v2"), j, id, cid))
    for ((n, parent, path) in
        listOf(
            Triple("d2h", "kdev", "d2h"),
            Triple("h2d", "kdev", "h2d"),
            Triple("md2h", "kmig", "move/d2h"),
            Triple("mh2d", "kmig", "move/h2d"),
            Triple("rt", "kdev", "revoked/traffic"),
            Triple("rm", "kmig", "revoked/move"),
        )) {
        k[n] = expand(k.getValue(parent), field(text("solstone/spl/$path/v2")))
    }
    return k
}

internal fun cert(der: ByteArray): X509Certificate =
    CertificateFactory.getInstance("X.509", provider).generateCertificate(der.inputStream())
        as X509Certificate

internal fun jid(f: JSONObject) = jidFromSpkiDer(f.b("spki")).replace("-", "").bytes()

internal fun verify(spki: ByteArray, signed: ByteArray, sig: ByteArray): Boolean {
    val key = KeyFactory.getInstance("EC", provider).generatePublic(X509EncodedKeySpec(spki))
    return Signature.getInstance("SHA256withECDSA", provider).run {
        initVerify(key)
        update(signed)
        verify(sig)
    }
}

private fun pair(f: JSONObject, ver: Int, bundle: ByteArray): Pair<Keys, Keys> {
    val cb = f.b("cb")
    val w = f.b("w")
    val id = f.b("handle")
    val secret = f.b("psec")
    val ca = f.b("ca")
    val sig = f.b("signature")
    val identity = cert(ca)
    identity.verify(identity.publicKey, provider)
    cert(f.b("leaf")).verify(identity.publicKey, provider)
    check(verify(identity.publicKey.encoded, field(text("solstone/spl/pair/ident/v2"), cb, w), sig))
    val j = jid(f)
    val cid = hash(f.b("leaf"))
    val root = mac(text("solstone/spl/pair/v2"), secret)
    val kc = expand(root, field(text("device")))
    val kh = expand(root, field(text("home")))
    val tc = mac(kc, field(text("solstone/spl/pair/device/v2"), byteArrayOf(ver.toByte()), cb))
    val body = id + field(ca, sig, bundle)
    val th = mac(kh, field(text("solstone/spl/pair/home/v2"), cb, tc, hash(body)))
    val ctx = hash(field(tc, hash(body), f.b("csr")))
    val prk = mac(f.b("ekdf"), secret)
    val k = gen(prk, j, id, cid)
    return (mapOf(
        "pair_prk" to root,
        "kc" to kc,
        "kh" to kh,
        "tag_c" to tc,
        "body" to body,
        "tag_h" to th,
        "ctx" to ctx,
        "prk" to prk,
        "jid" to j,
        "cid" to cid,
        "hello" to byteArrayOf(17) + w + tc,
        "home" to byteArrayOf(18) + field(body) + th,
        "commit" to
            byteArrayOf(19) + mac(k.getValue("d2h"), field(text("solstone/spl/commit/v2"), cb)),
    ) + k) to k
}

internal fun td(k: Keys, cb: ByteArray, id: ByteArray, kind: Byte) =
    mac(
        k.getValue(if (kind == 0.toByte()) "d2h" else "md2h"),
        field(text("solstone/spl/device/v2"), cb, id, byteArrayOf(kind)),
    )

private fun verdict(k: Keys, cb: ByteArray, id: ByteArray, a: ByteArray, s: Byte): ByteArray {
    val move = a[2] != 0.toByte()
    val key =
        when (s.toInt()) {
            1 -> if (move) "rm" else "rt"
            else -> if (move) "mh2d" else "h2d"
        }
    return byteArrayOf(2, s) +
        mac(
            k.getValue(key),
            field(
                text("solstone/spl/home/v2"),
                cb,
                id,
                byteArrayOf(a[2]),
                byteArrayOf(s),
                a.copyOfRange(19, 51),
            ),
        )
}

private fun invalid(k: Keys, cb: ByteArray, id: ByteArray, a: ByteArray): String? {
    if (a.size != 51 || a[0] != 1.toByte() || a[1] != 2.toByte() || a[2].toInt() !in 0..1)
        return "close"
    if (
        !a.copyOfRange(3, 19).contentEquals(id) ||
            !MessageDigest.isEqual(a.copyOfRange(19, 51), td(k, cb, id, a[2]))
    )
        return "unknown"
    return null
}

internal fun decision(k: Keys, cb: ByteArray, id: ByteArray, a: ByteArray, v: ByteArray): String {
    invalid(k, cb, id, a)?.let {
        return it
    }
    if (
        v.size != 34 ||
            v[0] != 2.toByte() ||
            v[1].toInt() !in 0..1 ||
            !MessageDigest.isEqual(verdict(k, cb, id, a, v[1]), v)
    )
        return "retry"
    return if (v[1] == 1.toByte()) "discard" else if (a[2] == 1.toByte()) "move-only" else "admit"
}

private fun parse(w: ByteArray): Map<String, Any> {
    val reject = mapOf("route" to "reject")
    if (w.size >= 5 && w[0] == 7.toByte() && w[1] == 1.toByte() && w[2].toInt() in 1..4) {
        val end = 5 + 4 * w[2].toInt()
        val port = (w[3].toInt() and 255) * 256 + (w[4].toInt() and 255)
        if (w.size != end + 48 || port == 0) return reject
        val ips = mutableListOf<String>()
        for (p in 5 until end step 4) {
            if ((w[p].toInt() and 255) !in 1..223) return reject
            ips += w.copyOfRange(p, p + 4).joinToString(".") { (it.toInt() and 255).toString() }
        }
        return mapOf(
            "route" to "direct",
            "candidates" to ips,
            "port" to port,
            "w" to w.copyOfRange(end, end + 16).hex(),
            "psec" to w.copyOfRange(end + 16, w.size).hex(),
        )
    }
    if (w.size >= 50 && w[0] == 8.toByte() && w.size == 50 + (w[49].toInt() and 255)) {
        val origin =
            if (w.size == 50) "https://link.solstone.app"
            else
                runCatching {
                        Charsets.UTF_8.newDecoder()
                            .decode(ByteBuffer.wrap(w, 50, w.size - 50))
                            .toString()
                    }
                    .getOrNull() ?: return reject
        if (!canonicalOrigin(origin)) return reject
        return mapOf(
            "route" to "relay",
            "origin" to origin,
            "w" to w.copyOfRange(1, 17).hex(),
            "psec" to w.copyOfRange(17, 49).hex(),
        )
    }
    return reject
}

private fun unpack(o: Any): Any =
    when (o) {
        is JSONObject -> o.keys().asSequence().associateWith { unpack(o.get(it)) }
        is JSONArray -> (0 until o.length()).map { unpack(o.get(it)) }
        else -> o
    }

class Spl2Vectors {
    @Test
    fun draftCorpus() {
        val ctx = InstrumentationRegistry.getInstrumentation().context
        val bytes = ctx.assets.open("spl2.json").use { it.readBytes() }
        InstrumentationRegistry.getInstrumentation()
            .sendStatus(
                2,
                android.os.Bundle().apply { putString("corpus_sha256", hash(bytes).hex()) },
            )
        val corpus = JSONObject(String(bytes, Charsets.UTF_8))
        val f = corpus.getJSONObject("fixture")
        val id = f.b("handle")
        val keys = pair(f, 7, byteArrayOf()).second
        val cases = corpus.getJSONArray("vectors")
        val seen = mutableSetOf<String>()
        for (index in 0 until cases.length()) {
            val v = cases.getJSONObject(index)
            val name = v.getString("id")
            check(seen.add(name))
            val i = v.getJSONObject("inputs")
            val result: Map<String, Any> =
                when (val op = v.getString("operation")) {
                    "field" -> {
                        val a = i.getJSONArray("parts")
                        mapOf(
                            "wire" to
                                field(
                                        *(0 until a.length())
                                            .map { a.getString(it).bytes() }
                                            .toTypedArray()
                                    )
                                    .hex()
                        )
                    }
                    "parse_link" -> parse(i.b("wire"))
                    "pair" ->
                        pair(f, i.getInt("version"), i.b("relay_bundle")).first.mapValues {
                            it.value.hex()
                        }
                    "migration",
                    "move" -> {
                        val nd = f.b("nd")
                        val nh = f.b("nh")
                        val j = jid(f)
                        val handle: ByteArray
                        val cid: ByteArray
                        val base: ByteArray
                        val out: Keys
                        if (op == "migration") {
                            cid = hash(f.b("leaf"))
                            handle = id
                            val prk = mac(f.b("ekdf_mig"), nh + nd)
                            base =
                                expand(prk, field(text("solstone/spl/migrate/v2"), j, handle, cid))
                            out =
                                mapOf(
                                    "context" to hash(field(j, handle, cid, nh, nd)),
                                    "prk" to prk,
                                    "request" to byteArrayOf(33) + nd,
                                    "response" to byteArrayOf(34) + j + handle + cid + nh + nd,
                                )
                        } else {
                            val operation = f.b("op")
                            handle = f.b("new_handle")
                            val leaf = f.b("new_leaf")
                            cid = hash(leaf)
                            val prk = mac(nd + nh, i.b("parent_mig"))
                            base =
                                expand(prk, field(text("solstone/spl/rekey/v2"), operation, handle))
                            out =
                                mapOf(
                                    "prk" to prk,
                                    "new_cid" to cid,
                                    "request" to
                                        byteArrayOf(49) + operation + nd + field(f.b("new_csr")),
                                    "response" to
                                        byteArrayOf(50) + operation + handle + nh + field(leaf),
                                )
                        }
                        (out + ("base" to base) + gen(base, j, handle, cid)).mapValues {
                            it.value.hex()
                        }
                    }
                    "identity" ->
                        runCatching {
                                val spki = i.b("spki")
                                val j = jidFromSpkiDer(spki)
                                check(
                                    verify(
                                        spki,
                                        field(
                                            text("solstone/spl/pair/ident/v2"),
                                            i.b("cb"),
                                            f.b("w"),
                                        ),
                                        f.b("signature"),
                                    )
                                )
                                mapOf("result" to "verified", "jid" to j.replace("-", ""))
                            }
                            .getOrElse { mapOf("result" to "reject") }
                    "mark" -> {
                        val j = jidFromSpkiDer(f.b("spki"))
                        check(j.replace("-", "") == i.getString("jid"))
                        val m = journalMarkFromJid(j)
                        mapOf(
                            "words" to m.words,
                            "colors" to listOf(m.icon1.colorName, m.icon2.colorName),
                            "glyphs" to listOf(m.icon1.name, m.icon2.name),
                            "rotations" to listOf(m.icon1.rot, m.icon2.rot),
                        )
                    }
                    "proof" -> {
                        val cb = i.b("cb")
                        val kind = i.getInt("kind").toByte()
                        val a = byteArrayOf(1, 2, kind) + id + td(keys, cb, id, kind)
                        val r = verdict(keys, cb, id, a, i.getInt("status").toByte())
                        mapOf(
                            "action" to decision(keys, cb, id, a, r),
                            "auth" to a.hex(),
                            "verdict" to r.hex(),
                        )
                    }
                    "check_proof" -> {
                        val a = decision(keys, i.b("cb"), id, i.b("auth"), i.b("verdict"))
                        mapOf("action" to a, "keep" to (a != "discard"))
                    }
                    "home_state" -> {
                        val ks = i.getJSONObject("keys")
                        val k = ks.keys().asSequence().associateWith { ks.b(it) }
                        val a = i.b("auth")
                        val cb = i.b("cb")
                        val row = i.getString("row")
                        val age = i.getInt("age")
                        if (
                            invalid(k, cb, id, a) != null ||
                                (row == "absent") ||
                                (row in setOf("provisional", "pending_move") && age >= 900) ||
                                (row in setOf("provisional", "pending_move", "pending_migration") &&
                                    a[2] != 0.toByte()) ||
                                (row == "revoked" && age >= 7776000)
                        ) {
                            mapOf("action" to "unknown")
                        } else {
                            val act =
                                when (row) {
                                    "revoked" -> "revoke"
                                    "provisional",
                                    "pending_move",
                                    "pending_migration" -> "promote"
                                    else -> if (a[2] == 1.toByte()) "move-only" else "admit"
                                }
                            mapOf(
                                "action" to act,
                                "verdict" to
                                    verdict(k, cb, id, a, if (row == "revoked") 1 else 0).hex(),
                            )
                        }
                    }
                    "move_retry" -> {
                        val original = i.b("original")
                        val retry = i.b("retry")
                        val pending =
                            mapOf(original.copyOfRange(1, 17).hex() to (original to i.b("cached")))
                        val entry = pending[retry.copyOfRange(1, 17).hex()]
                        if (entry != null && entry.first.contentEquals(retry))
                            mapOf("result" to "replay", "response" to entry.second.hex())
                        else mapOf("result" to "reject", "response" to "")
                    }
                    else -> reviewedVector(op, i)
                }
            assertEquals(name, unpack(v.getJSONObject("expected")), result)
            InstrumentationRegistry.getInstrumentation()
                .sendStatus(2, android.os.Bundle().apply { putString("spl2", name) })
        }
    }
}
