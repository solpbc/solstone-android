// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.content.Context
import app.solstone.core.identity.atomicWriteOwnerOnly
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

/**
 * Durable app-private storage for one held social space invite (`space_ref`).
 *
 * Kept strictly separate from `/app/open/...` journal links so ordinary links never overwrite
 * or clear a held invite. Every write and read validates the space ref through
 * [isValidSpaceRef] and [validSocialJoinPath]; the ref is never logged or exposed in [toString].
 */
internal class PhoneHeldSocialJoinStore(
    private val file: File,
) {
    constructor(context: Context) : this(File(context.applicationContext.filesDir, FILE_NAME))

    private val lock = Any()

    fun save(spaceRef: String): Boolean {
        if (!isValidSpaceRef(spaceRef)) return false
        val path = socialJoinPathForSpaceRef(spaceRef) ?: return false
        if (validSocialJoinPath(path) == null) return false
        return synchronized(lock) {
            runCatching {
                atomicWriteOwnerOnly(file, spaceRef.toByteArray(Charsets.UTF_8))
                true
            }.getOrDefault(false)
        }
    }

    fun savePath(path: String?): Boolean {
        val ref = spaceRefFromSocialJoinPath(path) ?: return false
        return save(ref)
    }

    fun read(): String? = synchronized(lock) {
        if (!file.isFile) return null
        val len = file.length()
        if (len <= 0L || len > MAX_STORED_BYTES) return null
        val bytes = runCatching { file.readBytes() }.getOrNull() ?: return null
        if (bytes.isEmpty() || bytes.size > MAX_STORED_BYTES) return null
        val raw = runCatching {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        }.getOrNull() ?: return null
        if (!isValidSpaceRef(raw)) return null
        val path = socialJoinPathForSpaceRef(raw) ?: return null
        if (validSocialJoinPath(path) == null) return null
        raw
    }

    fun readPath(): String? = read()?.let(::socialJoinPathForSpaceRef)

    fun clear() {
        synchronized(lock) {
            runCatching { file.delete() }
        }
    }

    fun clearIfMatches(spaceRef: String): Boolean = synchronized(lock) {
        if (read() != spaceRef) return false
        runCatching { file.delete() }
        true
    }

    override fun toString(): String = "PhoneHeldSocialJoinStore"

    companion object {
        const val FILE_NAME = "held-social-join"
        private const val MAX_STORED_BYTES = 2048
    }
}
