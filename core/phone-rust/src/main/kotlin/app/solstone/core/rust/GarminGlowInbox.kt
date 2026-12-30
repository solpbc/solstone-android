// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.rust

import app.solstone.core.pl.parseJson
import java.io.File
import java.nio.ByteBuffer

/**
 * A Garmin watch's glow messages, kept in one folder until a glow is whole. Every call may write to
 * that folder and wait for the disk. A glow that is ready waits in `sealed`, and what can't be used
 * is kept in `aside`. [report] is told of all that failed and left something waiting, here or on the watch.
 */
class GarminGlowInbox(
    private val root: File,
    private val shared: (ByteArray) -> ByteArray = PhoneRust::garminGlow,
    private val report: (at: String, error: String) -> Unit = { _, _ -> },
) {
    enum class Kind { VOICE, NOTE, END, HELLO, WORDS }

    /** What a message brought: nothing new and whole, a safe item, or a glow ready to send as well. */
    enum class Took { NOTHING, ITEM, GLOW }

    /** [part] is the piece of the words that is wanted, for [Kind.WORDS]. */
    class Heard(val kind: Kind, val reply: Boolean, val background: Boolean, val part: Int, val item: String, val took: Took)
    class Standing(val item: String, val next: Int, val done: Boolean)

    /** Null when the message isn't one to answer. */
    fun receive(message: ByteArray, now: Long): Heard? = ask(0, now, message)?.let {
        Heard(
            Kind.valueOf((it["kind"] as String).uppercase()), it["reply"] == true, it["background"] == true,
            (it["part"] as Number).toInt(), it["item"] as String, Took.valueOf((it["took"] as String).uppercase()),
        )
    }

    /** Ask right before the watch is told: it deletes its only copy of an item that is done. */
    fun standing(message: ByteArray): Standing? = ask(1, 0, message.copyOf(HEADER))?.let {
        Standing(it["item"] as String, (it["next"] as Number).toInt(), it["done"] == true)
    }

    /**
     * Finishes what was stopped halfway, and makes a glow of every window that is ready. False when
     * a glow is stuck on its way there, and it is worth another try.
     */
    fun leave(now: Long): Boolean {
        if (!root.resolve("garmin").isDirectory) return true
        val problems = ask(2, now, ByteArray(0))?.get("problems") as List<*>?
        return problems != null && problems.none { (it as Map<*, *>)["at"] == "leave" }
    }

    /** What can't be used, a folder for each item. It stays until the owner deletes it. */
    fun aside(): List<File> = root.resolve("aside").listFiles().orEmpty().toList()

    /** True when nothing is left of it. */
    fun discard(item: String): Boolean = aside().filter { it.name == item }.all { it.deleteRecursively() }
        .also { if (!it) report("discard", "kept") }

    /** Null for what isn't ours, and also when the shared code gave up: then nothing is told to the watch, and it asks again. */
    private fun ask(what: Int, now: Long, message: ByteArray): Map<*, *>? = try {
        val path = root.absolutePath.toByteArray()
        val answer = shared(
            ByteBuffer.allocate(11 + path.size + message.size)
                .put(what.toByte()).putLong(now).putShort(path.size.toShort()).put(path).put(message).array(),
        )
        if (answer.isEmpty()) null else (parseJson(answer.decodeToString()) as Map<*, *>).also { fields ->
            for (problem in (fields["problems"] as List<*>?).orEmpty()) {
                (problem as Map<*, *>).let { report(it["at"] as String, it["error"] as String) }
            }
        }
    } catch (error: Throwable) {
        report("call", error.javaClass.simpleName)
        null
    }

    companion object {
        /** Every message is at least this long, and the start of one is enough to ask where its item stands. */
        const val HEADER = 82

        fun isGlow(message: ByteArray): Boolean = message.size >= HEADER && message.copyOf(4).contentEquals("SLG1".toByteArray())
    }
}
