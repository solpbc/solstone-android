// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.identity.file

import app.solstone.core.crypto.sha256
import app.solstone.core.pl.parseProductionRelayOrigin
import app.solstone.core.pl.supportedDirectDialEndpoint
import java.nio.ByteBuffer
import java.util.UUID

internal enum class Phase(val code: Int) {
    Vacant(0), Unconfirmed(1), Approved(2), Confirmed(3),
}

// Only public inputs to the shared certificate and mark check.
internal class PublicIdentity(
    val jid: String,
    val ca: ByteArray,
    val leaf: ByteArray,
    val spki: ByteArray,
    val cid: ByteArray,
)

// Ownership of secret arrays transfers to the recipient. No move secret is stored.
internal class KeyedMaterial(
    val identity: PublicIdentity,
    val handle: ByteArray,
    val privateKey: ByteArray,
    val device: ByteArray,
    val addresses: List<String>,
    val port: Int,
    val origin: String,
    val bundle: ByteArray,
) : AutoCloseable {
    override fun close() {
        privateKey.fill(0)
        device.fill(0)
        bundle.fill(0)
        handle.fill(0)
    }

    fun validate() {
        val id = UUID.fromString(identity.jid)
        require(id.version() == 8 && id.variant() == 2 && id.toString() == identity.jid)
        require(identity.cid.contentEquals(sha256(identity.leaf)))
        require(handle.size == 16 && device.size == 32)
        require(listOf(identity.ca, identity.leaf, identity.spki, privateKey).all { it.size in 1..65535 })
        require(addresses.size <= 4)
        if (addresses.isEmpty()) {
            require(port == 0 && origin.isNotEmpty())
        } else {
            require(origin.isEmpty() && bundle.isEmpty())
            require(port in 1..65535)
            require(addresses.all { supportedDirectDialEndpoint(it, port)?.host == it })
        }
        require(origin.isEmpty() == bundle.isEmpty())
        if (origin.isNotEmpty()) {
            require(origin.length <= 255 && parseProductionRelayOrigin(origin)?.httpsBase == origin)
            require(bundle.size <= 65535)
        }
    }
}

internal object KeyedRecord {
    private const val MAGIC = 0x53503201

    fun encode(phase: Phase, value: KeyedMaterial?): ByteArray {
        require((phase == Phase.Vacant) == (value == null))
        if (value == null) return ByteBuffer.allocate(5).putInt(MAGIC).put(0).array()
        value.validate()
        val fields = with(value) {
            listOf(identity.jid.encodeToByteArray(), identity.ca, identity.leaf, identity.spki, identity.cid,
                handle, privateKey, device, addresses.joinToString(",").encodeToByteArray(),
                origin.encodeToByteArray(), bundle)
        }
        val buf = ByteBuffer.allocate(7 + fields.sumOf { 2 + it.size })
        buf.putInt(MAGIC).put(phase.code.toByte()).putShort(value.port.toShort())
        for (field in fields) buf.putShort(field.size.toShort()).put(field)
        return buf.array()
    }

    fun decode(bytes: ByteArray): Pair<Phase, KeyedMaterial?> {
        val buf = ByteBuffer.wrap(bytes)
        require(buf.int == MAGIC)
        val code = buf.get().toInt()
        val phase = Phase.entries.single { it.code == code }
        if (phase == Phase.Vacant) {
            require(!buf.hasRemaining())
            return phase to null
        }
        val port = buf.short.toInt() and 0xffff
        val secrets = mutableListOf<ByteArray>()
        fun field(secret: Boolean = false): ByteArray {
            val size = buf.short.toInt() and 0xffff
            require(size <= buf.remaining())
            val result = ByteArray(size)
            if (secret) secrets.add(result)
            buf.get(result)
            return result
        }
        fun text() = field().decodeToString(throwOnInvalidSequence = true)
        try {
            val public = PublicIdentity(text(), field(), field(), field(), field())
            val result = KeyedMaterial(
                public, field(true), field(true), field(true),
                text().takeIf { it.isNotEmpty() }?.split(',').orEmpty(), port, text(), field(true),
            )
            require(!buf.hasRemaining())
            result.validate()
            secrets.clear()
            return phase to result
        } finally {
            secrets.forEach { it.fill(0) }
        }
    }
}
