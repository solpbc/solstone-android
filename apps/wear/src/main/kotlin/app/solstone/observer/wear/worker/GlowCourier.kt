// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc
package app.solstone.observer.wear.worker

import android.content.Context
import android.util.AtomicFile
import app.solstone.core.observer.WatchGlow
import app.solstone.platform.wearable.WearChannelDeadline
import app.solstone.platform.wearable.WearTaskPolicy
import com.google.android.gms.wearable.*
import java.io.DataInputStream
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

internal object GlowCourier {
    private fun cache(context: Context) = AtomicFile(context.noBackupFilesDir.resolve("glow-words"))
    private var challenge: Pair<String, ByteArray>? = null
    @Volatile private var generation: Long = 0L
    @Volatile var onChange: (() -> Unit)? = null

    fun currentGeneration(): Long = generation

    @Synchronized fun cached(context: Context): ByteArray? = runCatching {
        val bytes = cache(context).readFully()
        require(bytes.size >= 68)
        bytes.copyOfRange(32, bytes.size)
    }.getOrNull()

    @Synchronized fun cachedWithGeneration(context: Context): Pair<Long, ByteArray?> =
        generation to cached(context)

    @Synchronized internal fun challengeFor(context: Context, node: String): ByteArray {
        val prior = runCatching { cache(context).readFully() }.getOrNull()
        if (prior != null && (prior.size < 68 || !prior.copyOfRange(0, 32).contentEquals(hash(node.toByteArray())))) {
            clear(context, node, byteArrayOf())
        }
        val nonce = ByteArray(16).also { SecureRandom().nextBytes(it) }
        challenge = node to nonce
        return nonce + (cached(context)?.let(::hash) ?: ByteArray(32))
    }

    @Synchronized internal fun matches(node: String, nonce: ByteArray) =
        challenge?.first == node && nonce.contentEquals(challenge?.second)

    private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)

    fun request(context: Context, node: String) {
        val data = challengeFor(context, node)
        WearTaskPolicy.await(5) { Wearable.getMessageClient(context).sendMessage(node, WatchGlow.REQUEST, data) }
    }

    @Synchronized fun clear(context: Context, node: String, nonce: ByteArray) {
        if (nonce.isNotEmpty() && !matches(node, nonce)) return
        challenge = null
        cache(context).delete()
        context.getSharedPreferences("glow", Context.MODE_PRIVATE).edit().clear().apply()
        generation++
        onChange?.invoke()
    }

    fun receive(context: Context, channel: ChannelClient.Channel) {
        val client = Wearable.getChannelClient(context)
        WearChannelDeadline { WearTaskPolicy.createTask { client.close(channel) } }.use { deadline ->
            val input = DataInputStream(deadline.own(WearTaskPolicy.await { client.getInputStream(channel) }))
            val nonce = ByteArray(16).also { input.readFully(it) }
            val length = input.readInt()
            require(length in 36..WatchGlow.LIMIT + 36)
            val bytes = ByteArray(length).also { input.readFully(it) }
            val digest = hash(bytes)
            require(digest.contentEquals(ByteArray(32).also { input.readFully(it) }))
            val key = bytes.copyOfRange(0, 36).decodeToString()
            require(java.util.UUID.fromString(key).toString() == key)
            if (length > 36) WatchGlow.decode(bytes.copyOfRange(36, length))
            synchronized(this) {
                if (!matches(channel.nodeId, nonce)) return
                challenge = null
                val previous = cached(context)
                if (previous != null && !previous.contentEquals(bytes)) {
                    val preferences = context.getSharedPreferences("glow", Context.MODE_PRIVATE).edit()
                    if (!previous.copyOfRange(0, 36).contentEquals(bytes.copyOfRange(0, 36))) preferences.clear()
                    else preferences.remove("recent")
                    check(preferences.commit())
                }
                val file = cache(context)
                val output = file.startWrite()
                try {
                    output.write(hash(channel.nodeId.toByteArray()))
                    output.write(bytes)
                    file.finishWrite(output)
                } catch (error: Exception) {
                    file.failWrite(output)
                    throw error
                }
                generation++
                onChange?.invoke()
            }
            WearTaskPolicy.await { Wearable.getMessageClient(context).sendMessage(channel.nodeId, WatchGlow.ACK, digest) }
        }
    }

    fun send(context: Context, window: File, peer: String, active: AtomicReference<WearChannelDeadline?>): Boolean {
        for (member in WatchGlow.sendOrder(window)) {
            if (!sendMember(context, member, peer, active)) return false
        }
        return true
    }

    private fun sendMember(context: Context, member: File, peer: String, active: AtomicReference<WearChannelDeadline?>): Boolean {
        val client = Wearable.getChannelClient(context)
        val messages = Wearable.getMessageClient(context)
        val ack = AtomicReference<ByteArray>()
        val arrived = CountDownLatch(1)
        val listener = MessageClient.OnMessageReceivedListener {
            if (it.sourceNodeId == peer && it.path == WatchGlow.RECEIPT) {
                ack.set(it.data)
                arrived.countDown()
            }
        }
        val channel = if (member.extension == "json") null
            else WearTaskPolicy.await { client.openChannel(peer, WatchGlow.PATH) }
        val deadline = WearChannelDeadline {
            arrived.countDown()
            if (channel != null) WearTaskPolicy.createTask { client.close(channel) }
        }
        active.set(deadline)
        try {
            WearTaskPolicy.await(5) { messages.addListener(listener) }
            val expected = if (channel == null) {
                val buffer = java.io.ByteArrayOutputStream()
                val digest = WatchGlow.write(member, buffer)
                WearTaskPolicy.await { messages.sendMessage(peer, WatchGlow.TAP, buffer.toByteArray()) }
                digest
            } else {
                val stream = deadline.own(WearTaskPolicy.await { client.getOutputStream(channel) })
                stream.use { WatchGlow.write(member, it) }
            }
            if (!arrived.await(30, TimeUnit.SECONDS)) return false
            val receipt = ack.get() ?: return false
            return if (member.name == "manifest") WatchGlow.accept(member.parentFile!!, peer, expected, peer, receipt)
            else expected.contentEquals(receipt)
        } finally {
            active.compareAndSet(deadline, null)
            deadline.close()
            runCatching { WearTaskPolicy.await(5) { messages.removeListener(listener) } }
        }
    }
}
