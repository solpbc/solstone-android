// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import app.solstone.core.pl.parseJson
import app.solstone.core.pl.toJson
import java.math.BigDecimal

/** The journal's native export host contract (v2), as the app vendors it. */
internal data class ExportHostContract(
    val json: String,
    val capability: String,
    val start: String,
    val status: String,
    val pause: String,
    val resume: String,
    val cancel: String,
    val reveal: String,
    val deviceSpace: String,
    val event: String,
    val unsupported: String,
)

/** Parses the vendored export-host-contract.json, or null when unsupported. */
internal fun parseExportHostContract(bytes: ByteArray): ExportHostContract? {
    val text = bytes.toString(Charsets.UTF_8)
    val root = runCatching { parseJson(text) }.getOrNull() as? Map<*, *> ?: return null
    val version = root["version"] as? BigDecimal ?: return null
    if (version.compareTo(BigDecimal(2)) != 0) return null
    fun name(key: String) = (root[key] as? String)?.takeIf { it.isNotEmpty() }
    return ExportHostContract(
        json = text.trim(),
        capability = name("capability") ?: return null,
        start = name("start") ?: return null,
        status = name("status") ?: return null,
        pause = name("pause") ?: return null,
        resume = name("resume") ?: return null,
        cancel = name("cancel") ?: return null,
        reveal = name("reveal") ?: return null,
        deviceSpace = name("deviceSpace") ?: return null,
        event = name("event") ?: return null,
        unsupported = name("unsupported") ?: return null,
    )
}

/** Validated `export.start` request from `/app/export/`. */
internal data class JournalExportStartRequest(
    val exportId: String,
    val downloadPath: String,
    val filename: String,
    val sizeBytes: Long,
    val sha256: String,
    val etag: String,
    val mode: String?,
) {
    companion object {
        fun parse(message: Map<*, *>): JournalExportStartRequest? {
            val exportId = (message["export_id"] as? String)?.takeIf(::isSafeExportId) ?: return null
            val downloadPath = (message["download_path"] as? String)
                ?.takeIf { it == "/app/export/api/ready/$exportId/download" }
                ?: return null
            val rawFilename = message["filename"] as? String ?: return null
            val sizeNum = message["size_bytes"] as? BigDecimal ?: return null
            val sizeBytes = runCatching { sizeNum.longValueExact() }.getOrNull() ?: return null
            if (sizeBytes <= 0L) return null
            val sha256 = (message["sha256"] as? String)?.takeIf(::isValidSha256)?.lowercase() ?: return null
            val etag = (message["etag"] as? String)?.takeIf { it.isNotEmpty() && it.length <= 256 } ?: return null
            val mode = message["mode"] as? String
            return JournalExportStartRequest(
                exportId = exportId,
                downloadPath = downloadPath,
                filename = sanitizeFilename(rawFilename),
                sizeBytes = sizeBytes,
                sha256 = sha256,
                etag = etag,
                mode = mode,
            )
        }

        fun isSafeExportId(value: String): Boolean =
            value.length in 1..64 && value.all { ch ->
                ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '_' || ch == '-'
            }

        fun isValidSha256(value: String): Boolean =
            value.length == 64 && value.all { ch ->
                ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F'
            }

        fun sanitizeFilename(raw: String): String {
            val leaf = raw.substringAfterLast('/').substringAfterLast('\\').trim()
            val ok = leaf.isNotEmpty() &&
                !leaf.startsWith('.') &&
                leaf.length <= 200 &&
                !leaf.contains(':') &&
                leaf.none { it.code < 0x20 || it.code == 0x7f }
            return if (ok) leaf else "solstone-journal.zip"
        }
    }
}

/** Snapshot exposed to `/app/export/` via reply and `solstone-journal-export-status`. */
internal data class JournalExportStatusSnapshot(
    val exportId: String? = null,
    val phase: String = "idle",
    val platform: String = "android",
    val bytesWritten: Long = 0L,
    val totalBytes: Long = 0L,
    val rateBytesPerSec: Double? = null,
    val transport: String? = null,
    val destinationDisplay: String? = null,
    val canReveal: Boolean = false,
    val verified: Boolean = false,
    val pauseReason: String? = null,
    val errorCode: String? = null,
    val requiredBytes: Long? = null,
    val availableBytes: Long? = null,
    val mode: String? = null,
) {
    fun toMap(replyId: String? = null): Map<String, Any?> = buildMap {
        if (replyId != null) put("id", replyId)
        put("phase", phase)
        put("platform", platform)
        put("bytes_written", bytesWritten)
        put("total_bytes", totalBytes)
        put("can_reveal", canReveal)
        put("verified", verified)
        exportId?.let { put("export_id", it) }
        rateBytesPerSec?.takeIf { it.isFinite() && it >= 0.0 }?.let { put("rate_bytes_per_sec", it) }
        transport?.let { put("transport", it) }
        destinationDisplay?.let { put("destination_display", it) }
        pauseReason?.let { put("pause_reason", it) }
        errorCode?.let { put("error_code", it) }
        requiredBytes?.let { put("required_bytes", it) }
        availableBytes?.let { put("available_bytes", it) }
        mode?.let { put("mode", it) }
    }

    companion object {
        val IDLE = JournalExportStatusSnapshot(phase = "idle")
    }
}

/**
 * Per-WebView adapter bridging `window.solstoneJournalHost` v2 export messages to the
 * app-scoped [JournalExportTransferManager]. Detaching the WebView leaves any active
 * export transfer running. A page sees and controls only its own journal's export.
 */
internal class JournalExportHost(
    internal val contract: ExportHostContract,
    private val manager: JournalExportTransferManager,
    /** The journal the page was opened on, or null when it isn't paired with one. */
    private val page: PageJournal?,
    /** Opens Android SAF `ACTION_CREATE_DOCUMENT` with the suggested filename. */
    private val pickDestination: (suggestedFilename: String, onPicked: (ExportDestination?) -> Unit) -> Unit,
) {
    private var listenerHandle: (() -> Unit)? = null
    @Volatile private var pushEvent: ((String) -> Unit)? = null

    fun attachEventSink(sink: (String) -> Unit) {
        detachEventSink()
        pushEvent = sink
        listenerHandle = manager.addStatusListener { snapshot ->
            // Called as the status is set, so this page's own status is this one or not its to see.
            if (snapshot.phase != "idle" && status().phase == "idle") return@addStatusListener
            val payload = toJson(linkedMapOf("event" to contract.event, "detail" to snapshot.toMap()))
            pushEvent?.invoke(payload)
        }
    }

    fun detachEventSink() {
        listenerHandle?.invoke()
        listenerHandle = null
        pushEvent = null
    }

    private fun status(): JournalExportStatusSnapshot = manager.snapshotFor(page?.pairing)

    fun handles(type: Any?): Boolean = type is String && (
        type == contract.start ||
            type == contract.status ||
            type == contract.pause ||
            type == contract.resume ||
            type == contract.cancel ||
            type == contract.reveal ||
            type == contract.deviceSpace
        )

    fun handle(message: Map<*, *>, answer: (Map<String, Any?>) -> Unit) {
        val type = message["type"] as? String ?: return
        val id = message["id"] as? String
        if (id.isNullOrEmpty() || id.length > 128) {
            answer(mapOf("type" to contract.unsupported, "id" to id))
            return
        }
        when (type) {
            contract.deviceSpace -> {
                val space = manager.deviceSpaceSnapshot().toMutableMap()
                space["id"] = id
                answer(space)
            }
            contract.status -> {
                answer(status().toMap(replyId = id))
                page?.let(manager::claimOlderExport)
            }
            contract.start -> {
                val request = JournalExportStartRequest.parse(message)
                if (request == null) {
                    answer(mapOf("type" to contract.unsupported, "id" to id))
                    return
                }
                if (page == null || !page.stillCurrent()) {
                    answer(JournalExportStatusSnapshot.IDLE.toMap(replyId = id))
                    return
                }
                manager.start(request, page.pairing, pickDestination) {
                    answer(status().toMap(replyId = id))
                }
            }
            contract.pause -> {
                if (status().phase != "idle") manager.pause(message["export_id"] as? String)
                answer(status().toMap(replyId = id))
            }
            contract.resume -> {
                if (status().phase != "idle") manager.resume(message["export_id"] as? String)
                answer(status().toMap(replyId = id))
            }
            contract.cancel -> {
                if (status().phase != "idle") manager.cancel(message["export_id"] as? String)
                answer(status().toMap(replyId = id))
            }
            contract.reveal -> {
                answer(mapOf("id" to id, "revealed" to false))
            }
            else -> answer(mapOf("type" to contract.unsupported, "id" to id))
        }
    }
}
