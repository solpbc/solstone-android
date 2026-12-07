// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import app.solstone.core.identity.atomicWriteOwnerOnly
import app.solstone.core.pl.parseJson
import app.solstone.core.pl.toJson
import java.io.File

/**
 * This device's ranking of `home` cards, one list per pairing. A local preference, kept beside the
 * app's other private files; a list saved under another pairing reads as empty.
 */
internal class PhoneHomeOrderStore(private val file: File) {
    fun read(pairing: String?): List<String> = runCatching {
        val record = parseJson(file.readText()) as Map<*, *>
        if (record["pairing"] != (pairing ?: "")) return emptyList()
        (record["keys"] as List<*>).filterIsInstance<String>()
    }.getOrElse { emptyList() }

    fun write(pairing: String?, keys: List<String>) {
        runCatching {
            atomicWriteOwnerOnly(file, toJson(mapOf("pairing" to (pairing ?: ""), "keys" to keys.distinct())).encodeToByteArray())
        }
    }
}
