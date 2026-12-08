// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc
package app.solstone.platform.pl.transport.conscrypt

import app.solstone.core.crypto.jidFromSpkiDer
import app.solstone.core.pl.parseRelayAccessJwtV2
import java.io.DataInputStream
import java.net.URI
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.interfaces.ECPublicKey
import java.util.Base64
import java.util.UUID
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.bouncycastle.asn1.ASN1Encoding
import org.bouncycastle.asn1.ASN1Integer
import org.bouncycastle.asn1.ASN1Primitive
import org.bouncycastle.asn1.ASN1Sequence
import org.bouncycastle.asn1.sec.SECObjectIdentifiers
import org.bouncycastle.asn1.x509.Certificate
import org.bouncycastle.asn1.x9.X9ObjectIdentifiers
import org.bouncycastle.pkcs.PKCS10CertificationRequest
import org.json.JSONObject

internal fun DataInputStream.exact(n: Int) = ByteArray(n).also { readFully(it) }

internal fun DataInputStream.variable() = exact(readUnsignedShort())

internal fun canonicalOrigin(origin: String): Boolean {
    if (!origin.startsWith("https://") || !origin.all { it.code in 33..126 }) return false
    val uri = runCatching { URI(origin) }.getOrNull() ?: return false
    if (
        uri.rawPath.isNotEmpty() || uri.rawQuery != null || uri.rawFragment != null || '%' in origin
    )
        return false
    val url = origin.toHttpUrlOrNull() ?: return false
    val host = url.host
    if (
        uri.host.isNullOrEmpty() ||
            host.endsWith(".") ||
            uri.rawUserInfo != null ||
            url.toString() != "$origin/" ||
            url.port !in 1..65535
    )
        return false
    if (host.contains(':')) return true // HttpUrl serializes an IPv6 literal canonically.
    if (host.all { it == '.' || it.isDigit() }) {
        val octets = host.split('.')
        return octets.size == 4 &&
            octets.all { it.toIntOrNull() in 0..255 && it == it.toInt().toString() }
    }
    return host.length <= 253 &&
        host.split('.').all { it.matches(Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")) }
}

internal fun verifiedMoveIdentity(
    frame: ByteArray,
    cb: ByteArray,
    id: ByteArray,
    spki: ByteArray,
): Boolean =
    runCatching {
            val input = DataInputStream(frame.inputStream())
            require(input.readUnsignedByte() == 0x33)
            val signature = input.variable()
            require(input.available() == 0)
            val der = ASN1Sequence.getInstance(ASN1Primitive.fromByteArray(signature))
            require(der.size() == 2 && der.getEncoded(ASN1Encoding.DER).contentEquals(signature))
            require((0..1).all { ASN1Integer.getInstance(der.getObjectAt(it)).value.signum() > 0 })
            jidFromSpkiDer(spki)
            verify(spki, field(text("solstone/spl/move/ident/v2"), cb, id), signature)
        }
        .getOrDefault(false)

private fun strictCertificate(der: ByteArray): Certificate {
    val parsed = Certificate.getInstance(ASN1Primitive.fromByteArray(der))
    require(parsed.getEncoded(ASN1Encoding.DER).contentEquals(der))
    return parsed
}

internal fun rawCertKey(der: ByteArray): ByteArray =
    strictCertificate(der).subjectPublicKeyInfo.getEncoded(ASN1Encoding.DER)

internal fun checkedMoved(
    response: ByteArray,
    op: ByteArray,
    csr: ByteArray,
    ca: ByteArray,
): Triple<ByteArray, ByteArray, ByteArray> {
    val input = DataInputStream(response.inputStream())
    require(input.readUnsignedByte() == 0x32 && input.exact(16).contentEquals(op))
    val handle = input.exact(16)
    val nonce = input.exact(32)
    val leaf = input.variable()
    require(input.available() == 0)
    val anchor = cert(ca)
    val issued = cert(leaf)
    require(issued.issuerX500Principal == anchor.subjectX500Principal)
    issued.verify(anchor.publicKey)
    val requested =
        PKCS10CertificationRequest(csr).subjectPublicKeyInfo.getEncoded(ASN1Encoding.DER)
    jidFromSpkiDer(requested)
    jidFromSpkiDer(rawCertKey(leaf))
    val requestedPoint =
        java.security.KeyFactory.getInstance("EC")
            .generatePublic(java.security.spec.X509EncodedKeySpec(requested)) as ECPublicKey
    require((issued.publicKey as ECPublicKey).w == requestedPoint.w)
    return Triple(handle, nonce, hash(leaf))
}

internal fun usableRelay(bundle: ByteArray, origin: String, jid: String, now: Long): Boolean =
    runCatching {
            val input = DataInputStream(bundle.inputStream())
            require(input.readUnsignedByte() == 2 && canonicalOrigin(origin))
            require(input.variable().contentEquals(text(origin)))
            val rawToken = input.variable()
            require(rawToken.all { it.toInt() in 33..126 })
            val token = String(rawToken, Charsets.US_ASCII)
            val header =
                JSONObject(
                    String(
                        Base64.getUrlDecoder().decode(token.substringBefore('.')),
                        Charsets.UTF_8,
                    )
                )
            require(
                header.getString("alg") == "EdDSA" &&
                    header.getString("typ") == "JWT" &&
                    UUID.fromString(header.getString("kid")).version() == 7
            )
            val claims = requireNotNull(parseRelayAccessJwtV2(token, jid))
            val expiry = input.readLong()
            require(input.available() == 0)
            claims.iss == origin.toHttpUrlOrNull()?.host &&
                claims.exp == expiry &&
                expiry > now &&
                runCatching { UUID.fromString(claims.jti).version() == 7 }.getOrDefault(false)
        }
        .getOrDefault(false)

internal fun transportLeafChecks(bytes: ByteArray) {
    val leaf = cert(bytes)
    require(leaf.issuerX500Principal == leaf.subjectX500Principal)
    val algorithm = strictCertificate(bytes).subjectPublicKeyInfo.algorithm
    require(
        algorithm.algorithm == X9ObjectIdentifiers.id_ecPublicKey &&
            algorithm.parameters == SECObjectIdentifiers.secp384r1
    )
    leaf.verify(leaf.publicKey)
}

private fun JSONObject.strings(key: String): List<String> =
    getJSONArray(key).let { values -> List(values.length()) { values.getString(it) } }

internal fun reviewedVector(op: String, i: JSONObject): Map<String, Any> {
    return when (op) {
        "move_identity" ->
            mapOf(
                "send_move" to
                    verifiedMoveIdentity(i.b("wire"), i.b("cb"), i.b("handle"), i.b("spki"))
            )
        "move_eligibility" ->
            mapOf("open_move" to (i.getString("kdev") == "absent" && i.getBoolean("kmig")))
        "approval" ->
            mapOf(
                "approved" to
                    (i.getBoolean("verified_peer") &&
                        i.b("ipc_jid").contentEquals(i.b("local_jid")))
            )
        "relay_access" ->
            mapOf(
                "usable" to
                    usableRelay(
                        i.b("bundle"),
                        i.getString("origin"),
                        ByteBuffer.wrap(i.b("jid")).let { UUID(it.long, it.long).toString() },
                        i.getLong("now"),
                    )
            )
        "pair_body" ->
            mapOf(
                "valid" to
                    runCatching {
                            val body = i.b("body")
                            val tag =
                                mac(
                                    i.b("kh"),
                                    field(
                                        text("solstone/spl/pair/home/v2"),
                                        i.b("cb"),
                                        i.b("tag_c"),
                                        hash(body),
                                    ),
                                )
                            require(MessageDigest.isEqual(tag, i.b("tag_h")))
                            val input = DataInputStream(body.inputStream())
                            input.exact(16)
                            require(input.variable().isNotEmpty() && input.variable().isNotEmpty())
                            input.variable()
                            input.available() == 0
                        }
                        .getOrDefault(false)
            )
        "migration_echo" ->
            mapOf(
                "valid" to
                    runCatching {
                            val input = DataInputStream(i.b("response").inputStream())
                            require(
                                input.readUnsignedByte() == 0x22 &&
                                    input.exact(16).contentEquals(i.b("jid"))
                            )
                            input.exact(16)
                            require(input.exact(32).contentEquals(i.b("cid")))
                            input.exact(32)
                            input.exact(32).contentEquals(i.b("nd")) && input.available() == 0
                        }
                        .getOrDefault(false)
            )
        "moved_check" ->
            mapOf(
                "valid" to
                    runCatching {
                            checkedMoved(
                                i.b("response"),
                                i.b("operation_id"),
                                i.b("csr"),
                                i.b("ca"),
                            )
                        }
                        .isSuccess
            )
        "restore_floor" -> {
            val match = i.getString("match")
            val reason = i.getString("reason")
            val blocked =
                (match in setOf("exact", "cid") && reason in setOf("revoked", "replaced")) ||
                    (match == "ancestor" && reason == "revoked") ||
                    (match != "none" && i.getBoolean("legacy_only") && i.getBoolean("enforced"))
            mapOf("admit" to !blocked)
        }
        "transport_leaf" ->
            mapOf(
                "accept" to
                    runCatching {
                            val chain = i.strings("chain")
                            transportLeafChecks(chain.single().bytes())
                        }
                        .isSuccess
            )
        "backup_projection" -> {
            val local =
                if (i.getBoolean("successor_verified")) emptyList()
                else i.strings("stored").sorted()
            val backupEligible = setOf("mig", "handle", "jid", "ca", "dial")
            mapOf("backup" to local.filter { it in backupEligible }, "local" to local)
        }
        "window_retry" -> {
            val mayRetry =
                !i.getBoolean("committed") &&
                    i.getBoolean("closed") &&
                    i.getInt("age_seconds") < 300
            mapOf(
                "reregister" to (mayRetry && i.getBoolean("broker_consumed")),
                "next_hello" to mayRetry,
            )
        }
        "legacy_enforce" -> {
            val enforce = i.getString("source") != "migration" || i.getString("event") == "promote"
            val target = i.getString("target")
            listOf("legacy_cids", "carriers", "issuances").associateWith { key ->
                i.strings(key).filterNot { enforce && it == target }
            }
        }
        "lifecycle" -> lifecycle(i)
        else -> error("unknown operation $op")
    }
}

private fun lifecycle(i: JSONObject): Map<String, Any> {
    val start = i.getString("start")
    val events = i.getJSONArray("events")
    var pending = ""
    var active = ""
    val revoked = mutableSetOf<String>()
    var lineage = false
    var predecessor = start == "move"
    var legacy = start == "migration"
    for (n in 0 until events.length()) {
        when (val event = events.getString(n)) {
            "issue-a",
            "issue-b" -> pending = event.substringAfter('-')
            "expire" -> pending = ""
            "promote" -> {
                require(pending.isNotEmpty())
                active = pending
                pending = ""
                if (predecessor) lineage = true
                predecessor = false
                legacy = false
            }
            "revoke" -> {
                revoked.addAll(listOf(pending, active).filter { it.isNotEmpty() })
                pending = ""
                active = ""
                predecessor = false
                legacy = false
                lineage = true
            }
            "age91" -> revoked.clear()
            else -> error("unknown lifecycle event $event")
        }
    }
    return mapOf(
        "pending" to pending,
        "predecessor" to predecessor,
        "cache" to (start == "move" && pending.isNotEmpty()),
        "legacy" to legacy,
        "old_auth" to
            when {
                "a" in revoked -> "revoked"
                active == "a" -> "ok"
                else -> "unknown"
            },
        "lineage" to lineage,
    )
}
