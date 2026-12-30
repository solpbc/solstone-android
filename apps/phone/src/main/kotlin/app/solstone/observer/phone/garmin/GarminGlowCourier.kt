// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone.garmin

import app.solstone.core.observer.WatchGlow
import app.solstone.core.rust.GarminGlowInbox
import app.solstone.core.watch.courier.GarminSlv3Protocol

/**
 * What a Garmin watch may offer its owner. [mark] is the same for as long as the phone has the same
 * journal, and empty only when it has none.
 */
internal class GarminGlowOffer(
    val glow: Boolean, val voice: Boolean, val scene: String, val mark: String,
    val revision: String, val words: List<WatchGlow.Word>,
)

/**
 * Takes a Garmin's glow messages and answers them, apart from the ordinary recording queue.
 * One answer covers all a watch has sent since the last. Everything here runs on the courier's one thread.
 */
internal class GarminGlowCourier<Watch : Any>(
    private val inbox: GarminGlowInbox,
    /** Null while the phone doesn't know its pairing yet. The watch then keeps the last offer it had. */
    private val offer: () -> GarminGlowOffer?,
    /** A glow is ready to send. */
    private val made: () -> Unit,
    /** Runs something on this same thread after a while, and returns how to call it off. */
    private val after: (Long, () -> Unit) -> () -> Unit,
    /** False when nothing can be sent yet. [flush] is called once it can. */
    private val send: (Watch, Map<String, Any>, () -> Unit) -> Boolean,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private class Owed<Watch>(val watch: Watch) {
        /** The start of the last message of each item, to ask where it stands. */
        val items = LinkedHashMap<String, ByteArray>()
        val done = mutableListOf<() -> Unit>()
        var wanted = false
        var offer = false
        var piece: Int? = null
        var waits = 0
        var callOff: (() -> Unit)? = null
    }

    private val owed = LinkedHashMap<Long, Owed<Watch>>()

    /** True when [done] will be called once the answer is out. */
    fun receive(id: Long, watch: Watch, message: ByteArray, done: (() -> Unit)?): Boolean {
        val heard = inbox.receive(message, now()) ?: return false
        if (heard.took == GarminGlowInbox.Took.GLOW) made()
        val answer = owed.getOrPut(id) { Owed(watch) }
        when (heard.kind) {
            GarminGlowInbox.Kind.HELLO -> answer.offer = true
            GarminGlowInbox.Kind.WORDS -> answer.piece = heard.part
            else -> {
                answer.items.remove(heard.item)
                answer.items[heard.item] = message.copyOf(GarminGlowInbox.HEADER)
                if (answer.items.size > MOST) answer.items.remove(answer.items.keys.first())
            }
        }
        if (!heard.reply) return false
        answer.wanted = true
        done?.let(answer.done::add)
        // The watch's background part has to be gone before an answer can wake it.
        if (!heard.background) reply(id) else if (answer.callOff == null) {
            answer.callOff = after(GarminSlv3Protocol.BG_DOORBELL_DELAY_MS) { reply(id) }
        }
        return done != null
    }

    private fun reply(id: Long) {
        val answer = owed[id] ?: return
        answer.callOff?.invoke()
        answer.callOff = null
        val current = offer()
        if (current == null && (answer.offer || answer.piece != null) && answer.waits < WAITS) {
            // The watch's message may be what started the app. It waits longer than this for its answer.
            answer.waits++
            answer.callOff = after(WAIT_MS) { reply(id) }
            return
        }
        val body = linkedMapOf<String, Any>("v" to 1)
        if (answer.items.isNotEmpty()) body["g"] = answer.items.values.mapNotNull(inbox::standing)
            .map { listOf(it.item, it.next, if (it.done) 1 else 0) }
        if (current != null && (answer.items.isNotEmpty() || answer.offer)) {
            body["c"] = listOf(if (current.glow) 1 else 0, if (current.voice) 1 else 0, current.scene, current.mark, current.revision)
        }
        val piece = answer.piece
        if (current != null && piece != null) {
            val words = current.words
            body["w"] = listOf(current.revision, piece, (words.size + PIECE - 1) / PIECE,
                words.drop(piece * PIECE).take(PIECE).map { listOf(it.display, it.kind) })
        }
        if (send(answer.watch, body) { answer.done.forEach { it() } }) owed.remove(id)
    }

    /** Sends what couldn't be sent before. */
    fun flush() = owed.filterValues { it.callOff == null && it.wanted }.keys.toList().forEach(::reply)

    /** Nothing can be sent. The watch asks again. */
    fun release() {
        for (answer in owed.values) {
            answer.callOff?.invoke()
            answer.done.forEach { it() }
        }
        owed.clear()
    }

    private companion object {
        const val MOST = 8
        const val PIECE = 20
        /** With the wait for the watch's background part, all of it is done while Android keeps a woken app running. */
        const val WAITS = 3
        const val WAIT_MS = 1000L
    }
}
