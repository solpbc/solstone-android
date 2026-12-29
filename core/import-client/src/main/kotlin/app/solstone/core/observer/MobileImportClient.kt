// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.observer

import app.solstone.core.model.matchesStagedPath
import app.solstone.core.rust.ImportId
import app.solstone.core.rust.ImportProof
import app.solstone.core.rust.ImportRules
import app.solstone.core.rust.ImportStep
import app.solstone.core.i18n.JOURNAL_LOCALE_HEADER
import app.solstone.core.i18n.journalLocaleHeaderValue
import app.solstone.core.i18n.phoneText

import app.solstone.core.pl.PlHttpClient
import app.solstone.core.pl.StreamingBody
import app.solstone.core.pl.parseJson
import app.solstone.core.pl.toJson
import java.io.IOException
import java.security.SecureRandom

sealed interface MobileImportItem {
    val clientItemId: String
}

class MobileImportFile(
    override val clientItemId: String,
    val filename: String,
    val mediaType: String,
    val length: Long,
    val source: MobileImportSource,
    val caption: String? = null,
    /** The journal import page's card the owner picked this for, when the page handed it over. */
    val area: String? = null,
    /** The page's choices for it, as the JSON object text the page sent. */
    val context: String? = null,
    val capturedAt: String? = null,
) : MobileImportItem

data class MobileImportText(
    override val clientItemId: String,
    val text: String,
) : MobileImportItem

interface MobileImportSource {
    fun read(target: ByteArray, offset: Int, length: Int): Int
    fun close()
}

sealed interface MobileImportOutcome {
    data class Saved(val path: String, val timestamp: String) : MobileImportOutcome
    /** The journal has it, as row [importId] when its answer named one. */
    data class Delivered(val importId: String? = null) : MobileImportOutcome
    data object AuthStop : MobileImportOutcome
    /**
     * Try again later. [cause] says why, as the owner's event log writes it: `io-<exception
     * class>`, `http-<status>`, `unreadable-answer`, or `answer-<the journal's status word>`
     * (`answer-incomplete` when the word was right and a field was missing).
     */
    data class Retry(val cause: String) : MobileImportOutcome
    data class NeedsAttention(val error: String, val reasonCode: String?, val kind: String?) : MobileImportOutcome
    /** Staged on the journal and waiting for the owner to preview and confirm before starting. */
    data class ReviewRequired(
        val error: String,
        val reasonCode: String,
        val kind: String,
        val importId: String,
    ) : MobileImportOutcome
}

sealed interface MobileImportInspectOutcome {
    /** Confirmed, running, or finished on the journal; local bytes can be retired after persisting a receipt. */
    data object Confirmed : MobileImportInspectOutcome
    /** Still staged and waiting for owner review on the journal; preserve local bytes. */
    data object StillWaiting : MobileImportInspectOutcome
    /** Waiting copy expired or was discarded on the journal (`404`); preserve local bytes for resend. */
    data object Expired : MobileImportInspectOutcome
    /** Pairing refused (`401`/`403`); halt reconciliation and record refusal without deleting bytes. */
    data object AuthStop : MobileImportInspectOutcome
    /** Transient/non-decisive answer (`400`/`429`/`5xx`/malformed JSON/IO); leave item unchanged. */
    data class Transient(val cause: String) : MobileImportInspectOutcome
}

sealed interface MobileImportRecentOutcome {
    /** Journal confirmed the import finished cleanly (`status == "success"` with null or `"saved"` `body_state`). */
    data object Completed : MobileImportRecentOutcome
    /** Journal confirmed the import failed (`body_state == "failed"`, or null `body_state` with `status == "failed"`). */
    data object Failed : MobileImportRecentOutcome
    /** Journal reports pending, running, unconfirmed, noted, unavailable, or non-saved/non-failed body state. */
    data object Arrived : MobileImportRecentOutcome
    /** Journal returned `404`; import no longer exists on the journal, so reset any cached outcome to arrived. */
    data object Cleared : MobileImportRecentOutcome
    /** Pairing refused (`401`/`403`); halt batch and record refusal without mutating remaining receipts. */
    data object AuthStop : MobileImportRecentOutcome
    /** Connection/transport I/O failure; caller may try another direct candidate or relay fallback. */
    data class TransportFailed(val cause: String) : MobileImportRecentOutcome
    /** Per-item non-decisive HTTP/JSON answer; leave this receipt unchanged without failing over a healthy link. */
    data class ItemTransient(val cause: String) : MobileImportRecentOutcome
}

private const val SAVE_PATH = "/app/import/api/save"
private const val START_PATH = "/app/import/api/start"
private const val INSPECT_PATH_PREFIX = "/app/import/api/"
/** The door every import from this app names, so the journal's history says it came from the solstone app for android. */
const val MOBILE_IMPORTED_VIA = "android"
internal val GENERIC_REFUSAL get() = phoneText("android.import.journal.couldn.t.accept")
private const val HEX_DIGITS = "0123456789abcdef"

fun isValidImportId(raw: String?): Boolean = app.solstone.core.model.isValidImportId(raw)

internal fun isImportAuthStop(httpStatus: Int): Boolean = httpStatus == 401 || httpStatus == 403

internal fun isImportTransientHttpStatus(httpStatus: Int): Boolean =
    httpStatus == 408 || httpStatus == 429 || httpStatus in 500..599

internal fun isJournalBusyConflict(httpStatus: Int, reasonCode: String?): Boolean =
    httpStatus == 409 && reasonCode == "journal_busy"

internal data class ImportErrorFields(
    val error: String?,
    val reasonCode: String?,
    val kind: String?,
)

internal fun Map<*, *>?.importErrorFields(): ImportErrorFields = ImportErrorFields(
    error = (this?.get("error") as? String)?.takeIf { it.isNotBlank() },
    reasonCode = this?.get("reason_code") as? String,
    kind = this?.get("kind") as? String,
)

internal fun parseJsonObject(body: ByteArray): Map<*, *>? =
    if (body.isEmpty()) {
        null
    } else {
        try {
            parseJson(body.toString(Charsets.UTF_8)) as? Map<*, *>
        } catch (_: IllegalArgumentException) {
            null
        }
    }

internal fun importMetadataFields(
    area: String?,
    capturedAt: String?,
    context: String?,
    caption: String?,
    parseContextJson: Boolean,
): Map<String, Any> = linkedMapOf<String, Any>().apply {
    area?.let { value ->
        put("area", value)
        // A card names its source; a quick pick or a recording leaves it to detection.
        if (value != "quick" && value != "recording") {
            put("source_hint", value)
        }
    }
    capturedAt?.let { put("captured_at", it) }
    context?.let { ctx ->
        put(
            "context",
            if (parseContextJson) {
                runCatching { parseJson(ctx) as? Map<*, *> }.getOrNull() ?: ctx
            } else {
                ctx
            },
        )
    }
    caption?.trim()?.takeIf { it.isNotEmpty() }?.let { put("caption", it) }
}

class MobileImportClient(
    internal val http: PlHttpClient,
    private val localeHeader: () -> String? = { journalLocaleHeaderValue() },
) {
    internal fun withLocaleHeader(base: Map<String, String>): Map<String, String> {
        val tag = localeHeader()?.trim()?.takeIf {
            it.isNotEmpty() &&
                !it.equals("en-US", ignoreCase = true) &&
                !it.equals("en", ignoreCase = true) &&
                !it.contains('\r') &&
                !it.contains('\n')
        } ?: return base
        return base + (JOURNAL_LOCALE_HEADER to tag)
    }

    fun save(item: MobileImportItem): MobileImportOutcome {
        val boundary = generateBoundary()
        val body = buildStreamingBody(boundary, item)
        return try {
            val response = http.requestStreaming(
                method = "POST",
                path = SAVE_PATH,
                headers = withLocaleHeader(mapOf("Content-Type" to "multipart/form-data; boundary=$boundary")),
                body = body,
            )
            classifyMobileImportResponse(
                operation = MobileImportOperation.SAVE,
                httpStatus = response.status,
                body = response.body,
                expectedItem = item.clientItemId,
            )
        } catch (e: IOException) {
            MobileImportOutcome.Retry(ioCause(e))
        } finally {
            body.close()
        }
    }

    fun start(path: String, timestamp: String, item: String? = null): MobileImportOutcome {
        if (!matchesStagedPath(path, timestamp)) return MobileImportOutcome.Retry("answer-incomplete")
        val requestBody = toJson(linkedMapOf("path" to path, "timestamp" to timestamp))
            .toByteArray(Charsets.UTF_8)
        return try {
            val response = http.request(
                method = "POST",
                path = START_PATH,
                headers = withLocaleHeader(mapOf("Content-Type" to "application/json")),
                body = requestBody,
            )
            classifyMobileImportResponse(
                operation = MobileImportOperation.START,
                httpStatus = response.status,
                body = response.body,
                fallbackImportId = timestamp,
                expectedItem = item,
            )
        } catch (e: IOException) {
            MobileImportOutcome.Retry(ioCause(e))
        }
    }

    fun inspect(importId: String): MobileImportInspectOutcome {
        if (!isValidImportId(importId)) {
            return MobileImportInspectOutcome.Transient("invalid-import-id")
        }
        return try {
            val response = http.request(
                method = "GET",
                path = "$INSPECT_PATH_PREFIX$importId",
                headers = emptyMap(),
                body = null,
            )
            classifyMobileImportInspectResponse(response.status, response.body, importId)
        } catch (e: IOException) {
            MobileImportInspectOutcome.Transient(ioCause(e))
        }
    }

    fun inspectRecentOutcome(importId: String): MobileImportRecentOutcome {
        if (!isValidImportId(importId)) {
            return MobileImportRecentOutcome.ItemTransient("invalid-import-id")
        }
        return try {
            val response = http.request(
                method = "GET",
                path = "$INSPECT_PATH_PREFIX$importId",
                headers = emptyMap(),
                body = null,
            )
            classifyMobileImportRecentOutcome(response.status, response.body, importId)
        } catch (e: IOException) {
            MobileImportRecentOutcome.TransportFailed(ioCause(e))
        }
    }

    private fun generateBoundary(): String {
        val bytes = ByteArray(16)
        secureRandom.nextBytes(bytes)
        val chars = CharArray(32)
        for (i in 0 until 16) {
            val b = bytes[i].toInt() and 0xFF
            chars[i * 2] = HEX_DIGITS[b ushr 4]
            chars[i * 2 + 1] = HEX_DIGITS[b and 0x0F]
        }
        return String(chars)
    }

    private fun buildStreamingBody(boundary: String, item: MobileImportItem): StreamingBody {
        val prefix: ByteArray
        val payloadLength: Long
        val source: MobileImportSource

        when (item) {
            is MobileImportFile -> {
                val sanitizedFilename = sanitizeFilename(item.filename)
                val sanitizedMediaType = sanitizeMediaType(item.mediaType)
                prefix = buildString {
                    append("--").append(boundary).append("\r\n")
                    append("Content-Disposition: form-data; name=\"client_item_id\"\r\n\r\n")
                    append(item.clientItemId).append("\r\n")
                    append("--").append(boundary).append("\r\n")
                    append("Content-Disposition: form-data; name=\"imported_via\"\r\n\r\n")
                    append(MOBILE_IMPORTED_VIA).append("\r\n")
                    for ((name, value) in importMetadataFields(
                        area = item.area,
                        capturedAt = item.capturedAt,
                        context = item.context,
                        caption = item.caption,
                        parseContextJson = false,
                    )) {
                        appendField(boundary, name, value as String)
                    }
                    append("--").append(boundary).append("\r\n")
                    append("Content-Disposition: form-data; name=\"file\"; filename=\"").append(sanitizedFilename).append("\"\r\n")
                    if (sanitizedMediaType.isNotEmpty()) {
                        append("Content-Type: ").append(sanitizedMediaType).append("\r\n")
                    }
                    append("\r\n")
                }.toByteArray(Charsets.UTF_8)
                payloadLength = item.length
                source = item.source
            }
            is MobileImportText -> {
                prefix = buildString {
                    append("--").append(boundary).append("\r\n")
                    append("Content-Disposition: form-data; name=\"client_item_id\"\r\n\r\n")
                    append(item.clientItemId).append("\r\n")
                    append("--").append(boundary).append("\r\n")
                    append("Content-Disposition: form-data; name=\"imported_via\"\r\n\r\n")
                    append(MOBILE_IMPORTED_VIA).append("\r\n")
                    append("--").append(boundary).append("\r\n")
                    append("Content-Disposition: form-data; name=\"text\"\r\n\r\n")
                }.toByteArray(Charsets.UTF_8)
                val textBytes = item.text.toByteArray(Charsets.UTF_8)
                payloadLength = textBytes.size.toLong()
                source = ByteArraySource(textBytes)
            }
        }

        val suffix = "\r\n--$boundary--\r\n".toByteArray(Charsets.UTF_8)
        return MobileImportStreamingBody(prefix, payloadLength, source, suffix)
    }

    companion object {
        private val secureRandom = SecureRandom()
    }
}

private fun StringBuilder.appendField(boundary: String, name: String, value: String) {
    append("--").append(boundary).append("\r\n")
    append("Content-Disposition: form-data; name=\"").append(name).append("\"\r\n\r\n")
    append(value).append("\r\n")
}

private class ByteArraySource(private val bytes: ByteArray) : MobileImportSource {
    private var offset = 0

    override fun read(target: ByteArray, offset: Int, length: Int): Int {
        if (this.offset >= bytes.size) return -1
        val toCopy = minOf(length, bytes.size - this.offset)
        System.arraycopy(bytes, this.offset, target, offset, toCopy)
        this.offset += toCopy
        return toCopy
    }

    override fun close() {}
}

private class MobileImportStreamingBody(
    private val prefix: ByteArray,
    private val payloadLength: Long,
    private val source: MobileImportSource,
    private val suffix: ByteArray,
) : StreamingBody {
    override val contentLength: Long = prefix.size.toLong() + payloadLength + suffix.size.toLong()

    private var prefixOffset = 0
    private var payloadRead = 0L
    private var suffixOffset = 0
    private var closed = false

    override fun readChunk(target: ByteArray, offset: Int, length: Int): Int {
        if (closed) throw IOException("StreamingBody is closed")
        if (length <= 0) return 0
        var written = 0
        var currentOffset = offset
        var remainingRoom = length

        if (prefixOffset < prefix.size) {
            val toCopy = minOf(remainingRoom, prefix.size - prefixOffset)
            System.arraycopy(prefix, prefixOffset, target, currentOffset, toCopy)
            prefixOffset += toCopy
            currentOffset += toCopy
            remainingRoom -= toCopy
            written += toCopy
            if (remainingRoom == 0) return written
        }

        if (payloadLength > 0 && payloadRead < payloadLength) {
            val payloadRemaining = payloadLength - payloadRead
            val want = if (payloadRemaining > remainingRoom.toLong()) remainingRoom else payloadRemaining.toInt()
            if (want > 0) {
                val n = source.read(target, currentOffset, want)
                if (n <= 0 || n > want) {
                    throw IOException("Source read unexpected count $n (want $want, remaining $payloadRemaining)")
                }
                payloadRead += n
                currentOffset += n
                remainingRoom -= n
                written += n
                if (n < want || remainingRoom == 0) {
                    return written
                }
            }
        }

        if (payloadRead == payloadLength && suffixOffset < suffix.size) {
            val toCopy = minOf(remainingRoom, suffix.size - suffixOffset)
            System.arraycopy(suffix, suffixOffset, target, currentOffset, toCopy)
            suffixOffset += toCopy
            currentOffset += toCopy
            remainingRoom -= toCopy
            written += toCopy
        }

        return if (written > 0) written else -1
    }

    override fun close() {
        if (!closed) {
            closed = true
            source.close()
        }
    }
}

internal fun sanitizeFilename(rawFilename: String): String {
    val lastComponent = rawFilename.split('/', '\\').last()
    val filtered = buildString(lastComponent.length) {
        for (ch in lastComponent) {
            if (ch != '"' && ch != '\\' && ch != '\r' && ch != '\n') {
                append(ch)
            }
        }
    }
    val dotIndex = filtered.lastIndexOf('.')
    val (initialStem, initialExt) = if (dotIndex >= 0) {
        filtered.substring(0, dotIndex) to filtered.substring(dotIndex)
    } else {
        filtered to ""
    }
    val stem = if (initialStem.isEmpty()) "file" else initialStem
    val ext = initialExt

    val stemBytes = stem.toByteArray(Charsets.UTF_8).size
    val extBytes = ext.toByteArray(Charsets.UTF_8).size

    if (stemBytes + extBytes <= 128) {
        return stem + ext
    }

    if (extBytes <= 128) {
        var offset = 0
        val codePointOffsets = mutableListOf<Int>()
        while (offset < stem.length) {
            codePointOffsets.add(offset)
            offset += Character.charCount(stem.codePointAt(offset))
        }
        codePointOffsets.add(stem.length)

        var count = codePointOffsets.size - 1
        while (count > 0) {
            count--
            val candidate = stem.substring(0, codePointOffsets[count])
            if (candidate.toByteArray(Charsets.UTF_8).size + extBytes <= 128) {
                return candidate + ext
            }
        }
        return ext
    }

    var maxValidLen = 0
    var offset = 0
    while (offset < ext.length) {
        val cp = ext.codePointAt(offset)
        val charCount = Character.charCount(cp)
        val candidate = ext.substring(0, offset + charCount)
        if (candidate.toByteArray(Charsets.UTF_8).size > 128) {
            break
        }
        maxValidLen = offset + charCount
        offset += charCount
    }
    return ext.substring(0, maxValidLen)
}

internal fun sanitizeMediaType(mediaType: String): String = buildString(mediaType.length) {
    for (ch in mediaType) {
        if (ch != '\r' && ch != '\n') {
            append(ch)
        }
    }
}

internal enum class MobileImportOperation { SAVE, START }

internal fun Map<*, *>.proof(step: ImportStep, http: Int, expected: String? = null, item: String? = null): ImportProof {
    // Only a staged hash match can carry an earlier item ID.
    if (!(step == ImportStep.SAVE && http == 200) && containsKey("client_item_id") &&
        (item == null || this["client_item_id"] != item)
    ) return ImportProof.OTHER
    val id = this["import_id"]
    val identity = when {
        !containsKey("import_id") -> ImportId.MISSING
        id == null -> ImportId.NULL
        id !is String || !isValidImportId(id) -> ImportId.INVALID
        id == expected -> ImportId.MATCHING
        else -> ImportId.OTHER
    }
    if (listOf("status", "reason_code", "kind").any { containsKey(it) && this[it] !is String }) {
        return ImportProof.OTHER
    }
    return ImportRules.answer(step, http, identity, this["status"], this["reason_code"], this["kind"])
}

// A hash match can reuse another item's summary. An explicit replay is keyed to this item.
internal fun Map<*, *>.staged(expectedItem: String?): MobileImportOutcome.Saved? {
    val path = this["path"] as? String ?: return null
    val time = this["timestamp"] as? String ?: return null
    val item = this["client_item_id"] as? String ?: return null
    val replay = this["replay"] as? Boolean ?: return null
    if (expectedItem == null || item.isBlank() || !matchesStagedPath(path, time) ||
        (replay && expectedItem != item) || this["recommended_action"] != "start" ||
        (containsKey("import_id") && this["import_id"] != time) ||
        proof(ImportStep.SAVE, 200) != ImportProof.STAGED
    ) return null
    return MobileImportOutcome.Saved(path, time)
}

internal fun classifyMobileImportResponse(
    operation: MobileImportOperation,
    httpStatus: Int,
    body: ByteArray,
    fallbackImportId: String? = null,
    expectedItem: String? = null,
): MobileImportOutcome {
    if (isImportAuthStop(httpStatus)) {
        return MobileImportOutcome.AuthStop
    }
    if (isImportTransientHttpStatus(httpStatus)) {
        return MobileImportOutcome.Retry("http-$httpStatus")
    }
    if (httpStatus == 200) {
        val root = parseJsonObject(body)
            ?: return MobileImportOutcome.Retry("unreadable-answer")

        return when (operation) {
            MobileImportOperation.SAVE -> {
                val status = root["status"] as? String
                root.staged(expectedItem) ?: MobileImportOutcome.Retry(unexpectedAnswer(status, "staged"))
            }
            MobileImportOperation.START -> {
                val status = root["status"] as? String
                val taskId = root["task_id"] as? String
                val importId = root["import_id"] as? String
                if (!taskId.isNullOrBlank() && root.proof(ImportStep.START, httpStatus, fallbackImportId, expectedItem) == ImportProof.STARTED) {
                    MobileImportOutcome.Delivered(importId)
                } else {
                    MobileImportOutcome.Retry(unexpectedAnswer(status, "ok"))
                }
            }
        }
    }
    if (httpStatus in 200..299) {
        return MobileImportOutcome.Retry("http-$httpStatus")
    }

    val root = parseJsonObject(body)
        ?: return MobileImportOutcome.NeedsAttention(GENERIC_REFUSAL, null, null)

    val step = if (operation == MobileImportOperation.START) ImportStep.START else ImportStep.SAVE
    val answer = root.proof(step, httpStatus, fallbackImportId, expectedItem)
    if (answer == ImportProof.DUPLICATE) {
        val original = (root["import_id"] as? String)?.takeIf(::isValidImportId)
        return MobileImportOutcome.Delivered(original)
    }

    val fields = root.importErrorFields()
    if (isJournalBusyConflict(httpStatus, fields.reasonCode)) {
        return MobileImportOutcome.Retry("journal-busy")
    }
    if (operation == MobileImportOperation.START &&
        httpStatus == 409 &&
        fields.reasonCode == "import_preview_required" &&
        answer == ImportProof.REVIEW
    ) {
        val importId = (root["import_id"] as? String)?.takeIf(::isValidImportId)
            ?: fallbackImportId?.takeIf(::isValidImportId)
        if (importId != null) {
            return MobileImportOutcome.ReviewRequired(
                error = fields.error ?: GENERIC_REFUSAL,
                reasonCode = fields.reasonCode,
                kind = fields.kind!!,
                importId = importId,
            )
        }
    }
    if (fields.error != null && fields.reasonCode != null) {
        return MobileImportOutcome.NeedsAttention(fields.error, fields.reasonCode, fields.kind)
    }

    return MobileImportOutcome.NeedsAttention(GENERIC_REFUSAL, null, null)
}

internal fun classifyMobileImportInspectResponse(
    httpStatus: Int,
    body: ByteArray,
    expected: String,
): MobileImportInspectOutcome {
    if (isImportAuthStop(httpStatus)) return MobileImportInspectOutcome.AuthStop
    if (httpStatus == 404) return MobileImportInspectOutcome.Expired
    if (httpStatus != 200) return MobileImportInspectOutcome.Transient("http-$httpStatus")

    val root = parseJsonObject(body)
        ?: return MobileImportInspectOutcome.Transient("unreadable-answer")

    val status = root["status"] as? String
    val savedStart = root["saved_start"] as? Map<*, *>
    val active = savedStart?.get("active")
    val savedStartState = savedStart?.get("state") as? String
    if (status == null || root["timestamp"] != expected ||
        (root.containsKey("import_id") && root["import_id"] != expected) ||
        (root.containsKey("saved_start") && savedStart == null) ||
        (savedStart?.containsKey("active") == true && active !is Boolean) ||
        (savedStart?.containsKey("state") == true && savedStartState == null)
    ) return MobileImportInspectOutcome.Transient("answer-incomplete")
    if (ImportRules.answer(ImportStep.INSPECT, httpStatus, ImportId.MATCHING, status,
            if (active == true) "true" else "", savedStartState) == ImportProof.STARTED
    ) {
        return MobileImportInspectOutcome.Confirmed
    }
    if (status == "pending" && (savedStartState == null || savedStartState == "eligible" || savedStartState == "unknown")) {
        return MobileImportInspectOutcome.StillWaiting
    }
    return MobileImportInspectOutcome.Transient("unexpected-status")
}

internal fun classifyMobileImportRecentOutcome(
    httpStatus: Int,
    body: ByteArray,
    expected: String,
): MobileImportRecentOutcome {
    if (isImportAuthStop(httpStatus)) return MobileImportRecentOutcome.AuthStop
    if (httpStatus == 404) return MobileImportRecentOutcome.Cleared
    if (httpStatus != 200) return MobileImportRecentOutcome.ItemTransient("http-$httpStatus")

    val root = parseJsonObject(body)
        ?: return MobileImportRecentOutcome.ItemTransient("unreadable-answer")

    val status = (root["status"] as? String)?.takeIf { it.isNotEmpty() }
    val timestamp = root["timestamp"] as? String
    val rawImportId = root["import_id"]
    val rawBodyState = root["body_state"]
    if (status == null || timestamp != expected ||
        (root.containsKey("import_id") && rawImportId != null && rawImportId != expected) ||
        (root.containsKey("body_state") && rawBodyState != null && rawBodyState !is String)
    ) {
        return MobileImportRecentOutcome.ItemTransient("answer-incomplete")
    }

    val bodyState = rawBodyState as? String
    if (bodyState != null) {
        return when (bodyState) {
            "saved" -> if (status == "success") MobileImportRecentOutcome.Completed else MobileImportRecentOutcome.Arrived
            "failed" -> MobileImportRecentOutcome.Failed
            else -> MobileImportRecentOutcome.Arrived
        }
    }
    return when (status) {
        "success" -> MobileImportRecentOutcome.Completed
        "failed" -> MobileImportRecentOutcome.Failed
        "pending", "running", "unconfirmed", "noted", "unavailable" -> MobileImportRecentOutcome.Arrived
        else -> MobileImportRecentOutcome.ItemTransient("unexpected-status")
    }
}

internal fun ioCause(e: IOException): String = "io-" + e.javaClass.simpleName.ifEmpty { "IOException" }

/** A 200 that isn't the answer this step needs. Only a plain-token status word is repeated. */
internal fun unexpectedAnswer(status: String?, expected: String): String = when {
    status == expected -> "answer-incomplete"
    status != null && status.length in 1..32 && status.all { it in 'a'..'z' || it in '0'..'9' || it == '_' || it == '-' } -> "answer-$status"
    else -> "answer-unknown"
}
