// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.work

import android.content.Context
import android.util.AtomicFile
import app.solstone.core.identity.PairingGeneration
import java.io.DataInputStream
import java.io.File
import java.security.MessageDigest

internal fun preparePhoneSources(context: Context, pairing: PairingGeneration, reset: () -> Boolean): Boolean {
    val file = AtomicFile(File(context.noBackupFilesDir, "journal-sources"))
    return prepareSources(pairing, reset, read = {
        DataInputStream(file.openRead()).use { input ->
            ByteArray(32).also { input.readFully(it); check(input.read() == -1) }
        }
    }, write = { bytes ->
        val out = file.startWrite()
        try {
            out.write(bytes)
            out.fd.sync()
            file.finishWrite(out)
        } catch (error: Throwable) {
            file.failWrite(out)
            throw error
        }
    })
}

// Serialized by the pairing graph. This local receipt never grants access.
// A new device id at the same home also requires a fresh source setup.
internal fun prepareSources(
    pairing: PairingGeneration,
    reset: () -> Boolean,
    read: () -> ByteArray,
    write: (ByteArray) -> Unit,
): Boolean {
    val expected = MessageDigest.getInstance("SHA-256").digest(
        "phone-sources-v1\u0000${pairing.instanceId}\u0000${pairing.clientCertFingerprint}".encodeToByteArray(),
    )
    fun matches() = try { expected.contentEquals(read()) } catch (_: Exception) { false }
    if (matches()) return true
    if (!reset()) return false
    write(expected)
    return matches()
}
