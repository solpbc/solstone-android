// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc
package app.solstone.observer.wear.worker

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.util.Properties

internal class WatchPeerStatusStore(context: Context) {
    private val file = AtomicFile(File(context.noBackupFilesDir, "courier-peer.properties"))
    data class Peer(val contactAt: Long?, val version: Int?)
    fun read(): Peer = synchronized(lock) {
        val p = Properties()
        if (file.baseFile.exists()) file.openRead().use(p::load)
        Peer(p.getProperty("contact")?.toLongOrNull(), p.getProperty("version")?.toIntOrNull())
    }
    fun heard(version: Int) = synchronized(lock) {
        val p = Properties().apply {
            setProperty("contact", System.currentTimeMillis().toString())
            setProperty("version", version.toString())
        }
        val out = file.startWrite()
        try { p.store(out, null); file.finishWrite(out) } catch (e: Exception) { file.failWrite(out); throw e }
    }
    companion object { private val lock = Any() }
}
