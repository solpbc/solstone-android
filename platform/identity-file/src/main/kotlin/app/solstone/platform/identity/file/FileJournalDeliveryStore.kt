// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.identity.file

import app.solstone.core.identity.atomicWriteOwnerOnly
import app.solstone.core.pl.parseJson
import app.solstone.core.pl.toJson
import java.io.File

/** The journal [instanceId] took something in from this device [at] this time. */
data class JournalDelivery(val instanceId: String, val at: Long)

/**
 * The journal that last took something in from this device. One slot, so another journal replaces
 * it. Status reads it to decide whether it may say that everything is in the journal. A record
 * that is missing or can't be read says nothing, and status then doesn't say it either.
 */
class FileJournalDeliveryStore(
    private val file: File,
    private val write: (File, ByteArray) -> Unit = ::atomicWriteOwnerOnly,
) {
    private val lock = Any()

    fun last(): JournalDelivery? = synchronized(lock) { read() }

    /**
     * Called once a delivery is already durable, so this never throws: false means it wasn't
     * written. The name of another journal doesn't outlive a failed write.
     */
    fun record(instanceId: String, at: Long): Boolean = synchronized(lock) {
        if (instanceId.isBlank()) return false
        val written = runCatching {
            write(file, toJson(mapOf("instance_id" to instanceId, "at" to at)).toByteArray(Charsets.UTF_8))
        }.isSuccess
        if (!written && read()?.instanceId != instanceId) runCatching { file.delete() }
        written
    }

    private fun read(): JournalDelivery? = runCatching {
        if (!file.isFile) return null
        val root = parseJson(file.readText(Charsets.UTF_8)) as? Map<*, *> ?: return null
        val instanceId = (root["instance_id"] as? String)?.takeIf(String::isNotBlank) ?: return null
        val at = (root["at"] as? Number)?.toLong() ?: return null
        JournalDelivery(instanceId, at)
    }.getOrNull()
}
