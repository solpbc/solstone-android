// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.app.Service
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.IBinder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Owns the confirmed share's temporary read grants until the final provider stream closes. */
class ShareCopyService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val job = intent?.getStringExtra("submission")?.let { waiting.remove(it) }
        if (job == null) stopSelfResult(startId) else job { stopSelfResult(startId) }
        return START_NOT_STICKY
    }

    internal companion object {
        private val waiting = ConcurrentHashMap<String, (() -> Unit) -> Unit>()

        fun copy(context: Context, uris: List<Uri>, job: (() -> Unit) -> Unit) {
            if (uris.isEmpty()) { job {}; return }
            val id = UUID.randomUUID().toString()
            val service = Intent(context, ShareCopyService::class.java).apply {
                putExtra("submission", id)
                clipData = ClipData.newRawUri("", uris.first()).apply {
                    uris.drop(1).forEach { addItem(ClipData.Item(it)) }
                }
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            waiting[id] = job
            try {
                context.startService(service)
            } catch (_: RuntimeException) {
                // The original activity grant still covers the attempt; intake reports per-item read failures.
                waiting.remove(id)?.invoke({})
            }
        }
    }
}
