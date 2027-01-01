// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.folders

import app.solstone.core.pl.PlHttpClient
import app.solstone.core.pl.StreamingBody
import app.solstone.core.pl.parseJournalCapability
import app.solstone.core.pl.parseJson
import app.solstone.core.pl.readSystemStatus
import app.solstone.core.pl.toJson
import app.solstone.core.sources.FOLDER_WIRE_SOURCE
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URLEncoder
import java.util.Locale

private val PHOTO_PROTOCOL_HEADERS = mapOf("X-Solstone-Protocol-Version" to FOLDER_PROTOCOL_VERSION)
private val FOLDER_PHOTOS_ROUTE_HEADERS = PHOTO_PROTOCOL_HEADERS + (
    FOLDER_PHOTOS_VERSION_HEADER to FOLDER_PHOTOS_PROTOCOL_VERSION
)
private val FOLDER_PHOTOS_JSON_HEADERS = FOLDER_PHOTOS_ROUTE_HEADERS + ("Content-Type" to "application/json")

/** Combined capability snapshot parsed from one `GET /api/system/status` response. */
data class FolderCapabilities(
    val folder: Boolean?,
    val folderPhotos: Boolean?,
)

/** Shared client-family predicate: accepts either `folder_photos` or `folder_photos_v2`. */
fun hasFolderPhotosCapability(capabilities: Iterable<String>): Boolean =
    capabilities.any { it in FOLDER_PHOTOS_CAPABILITIES }

/**
 * Parses folder-photo support from one `GET /api/system/status` response using the shared
 * [hasFolderPhotosCapability] predicate. Preserves `null` on non-200 or malformed payloads.
 */
fun parseFolderPhotosCapability(status: Int, body: String): Boolean? {
    if (status != 200) return null
    val root = runCatching { parseJson(body) as? Map<*, *> }.getOrNull() ?: return null
    if (!root.containsKey("capabilities")) return false
    val caps = root["capabilities"] as? List<*> ?: return null
    val strings = ArrayList<String>(caps.size)
    for (entry in caps) {
        if (entry !is String) return null
        strings.add(entry)
    }
    return hasFolderPhotosCapability(strings)
}

fun fetchFolderCapabilities(client: PlHttpClient, fingerprint: String = ""): FolderCapabilities {
    val status = readSystemStatus(client, fingerprint)
    val body = status.bodyText()
    return FolderCapabilities(
        folder = parseJournalCapability(status.status, body, FOLDER_WIRE_SOURCE),
        folderPhotos = parseFolderPhotosCapability(status.status, body),
    )
}

/** Structured outcome of a folder-photo control route call. */
sealed class PhotoRouteOutcome<out T> {
    data class Ok<T>(val value: T) : PhotoRouteOutcome<T>()
    data object Disabled : PhotoRouteOutcome<Nothing>()
    data object ScanRestart : PhotoRouteOutcome<Nothing>()
    data object ScanBusy : PhotoRouteOutcome<Nothing>()
    data class Rejected(val status: Int, val reasonCode: String?) : PhotoRouteOutcome<Nothing>()
    data object AuthStop : PhotoRouteOutcome<Nothing>()
    data object Transient : PhotoRouteOutcome<Nothing>()
}

/** Structured outcome of `POST /app/devices/ingest` (`source = "photos"`). */
sealed class PhotoUploadOutcome {
    data class Receipt(val ack: PixelReceiptAck) : PhotoUploadOutcome() {
        /** A receipt that names no place in the journal settles a photo the journal left out. */
        val tookIn: Boolean get() = ack.coordinate != null
    }

    data class NotWanted(val reasonCode: String?) : PhotoUploadOutcome()
    data class Hold(val statusCode: Int?, val reasonCode: String?) : PhotoUploadOutcome()
    data class Attention(val statusCode: Int?, val reasonCode: String?) : PhotoUploadOutcome()
    data object AuthStop : PhotoUploadOutcome()
}

private fun <T> decodePhotoRouteResponse(
    status: Int,
    bodyText: String,
    parser: (Any?) -> T?,
): PhotoRouteOutcome<T> {
    if (status == 401 || status == 403) return PhotoRouteOutcome.AuthStop
    val json = runCatching { parseJson(bodyText) }.getOrNull()
    if (status == 200) {
        val parsed = parser(json) ?: return PhotoRouteOutcome.Transient
        return PhotoRouteOutcome.Ok(parsed)
    }
    val reasonCode = (json as? Map<*, *>)?.get("reason_code") as? String
    if (status == 404) return PhotoRouteOutcome.Disabled
    if (status == 409 && reasonCode == "photos_scan_restart") return PhotoRouteOutcome.ScanRestart
    if (status == 423) return PhotoRouteOutcome.ScanBusy
    if (status in 400..499) return PhotoRouteOutcome.Rejected(status, reasonCode)
    return PhotoRouteOutcome.Transient
}

private fun <T> sendFolderPhotosRoute(
    client: PlHttpClient,
    method: String,
    path: String,
    bodyMap: Map<String, Any?>?,
    parser: (Any?) -> T?,
): PhotoRouteOutcome<T> {
    val headers = if (bodyMap != null) FOLDER_PHOTOS_JSON_HEADERS else FOLDER_PHOTOS_ROUTE_HEADERS
    val bodyBytes = bodyMap?.let { toJson(it).toByteArray(Charsets.UTF_8) }
    val resp = client.request(method, path, headers, bodyBytes)
    return decodePhotoRouteResponse(resp.status, resp.bodyText(), parser)
}

fun photoScanStart(
    client: PlHttpClient,
    request: FolderPhotoScanStartRequest,
): PhotoRouteOutcome<FolderPhotoScanStartResponse> = sendFolderPhotosRoute(
    client = client,
    method = "POST",
    path = "/app/devices/ingest/folder/photos/scan/start",
    bodyMap = request.toJsonMap(),
    parser = FolderPhotoScanStartResponse::fromJson,
)

fun photoScanBatch(
    client: PlHttpClient,
    request: FolderPhotoScanBatchRequest,
): PhotoRouteOutcome<FolderPhotoScanBatchResponse> = sendFolderPhotosRoute(
    client = client,
    method = "POST",
    path = "/app/devices/ingest/folder/photos/scan/batch",
    bodyMap = request.toJsonMap(),
    parser = FolderPhotoScanBatchResponse::fromJson,
)

fun photoScanFinish(
    client: PlHttpClient,
    request: FolderPhotoScanFinishRequest,
): PhotoRouteOutcome<FolderPhotoScanFinishResponse> = sendFolderPhotosRoute(
    client = client,
    method = "POST",
    path = "/app/devices/ingest/folder/photos/scan/finish",
    bodyMap = request.toJsonMap(),
    parser = FolderPhotoScanFinishResponse::fromJson,
)

fun photoScanChanges(
    client: PlHttpClient,
    request: FolderPhotoScanChangesRequest,
): PhotoRouteOutcome<FolderPhotoScanChangesResponse> = sendFolderPhotosRoute(
    client = client,
    method = "POST",
    path = "/app/devices/ingest/folder/photos/scan/changes",
    bodyMap = request.toJsonMap(),
    parser = FolderPhotoScanChangesResponse::fromJson,
)

fun photoStatus(
    client: PlHttpClient,
    request: FolderPhotoStatusRequest,
): PhotoRouteOutcome<FolderPhotoStatusResponse> = sendFolderPhotosRoute(
    client = client,
    method = "POST",
    path = "/app/devices/ingest/folder/photos/status",
    bodyMap = request.toJsonMap(),
    parser = FolderPhotoStatusResponse::fromJson,
)

fun photoStatusProbe(
    client: PlHttpClient,
    request: FolderPhotoStatusProbeRequest,
): PhotoRouteOutcome<FolderPhotoStatusResponse> = sendFolderPhotosRoute(
    client = client,
    method = "POST",
    path = "/app/devices/ingest/folder/photos/status",
    bodyMap = request.toJsonMap(),
    parser = FolderPhotoStatusResponse::fromJson,
)

fun photoConfigure(
    client: PlHttpClient,
    request: FolderPhotoConfigureRequest,
): PhotoRouteOutcome<PhotoCollectionStatus> = sendFolderPhotosRoute(
    client = client,
    method = "POST",
    path = "/app/devices/ingest/folder/photos/configure",
    bodyMap = request.toJsonMap(),
    parser = PhotoCollectionStatus::fromJson,
)

fun photoWanted(
    client: PlHttpClient,
    folderId: String,
    limit: Int = 20,
): PhotoRouteOutcome<FolderPhotoWantedResponse> {
    val clamped = limit.coerceIn(1, 200)
    val encodedId = URLEncoder.encode(folderId, "UTF-8")
    return sendFolderPhotosRoute(
        client = client,
        method = "GET",
        path = "/app/devices/ingest/folder/photos/wanted?folder_id=$encodedId&limit=$clamped",
        bodyMap = null,
        parser = FolderPhotoWantedResponse::fromJson,
    )
}

fun photoNonCopy(
    client: PlHttpClient,
    report: WantedNonCopyReport,
): PhotoRouteOutcome<FolderPhotoNonCopyResponse> = sendFolderPhotosRoute(
    client = client,
    method = "POST",
    path = "/app/devices/ingest/folder/photos/non-copy",
    bodyMap = report.toJsonMap(),
    parser = FolderPhotoNonCopyResponse::fromJson,
)

/**
 * Computes capture-day `(day, segment)` envelope coordinates (`YYYYMMDD`, `HHMMSS_1`) from a
 * leased photo's RFC 3339 `captured_at`, falling back to `nowMs` UTC when undated.
 */
fun photoEnvelopeWindow(capturedAtRfc3339: String?, nowMs: Long): Pair<String, String> {
    if (capturedAtRfc3339 != null) {
        parseRfc3339Window(capturedAtRfc3339)?.let { return it }
    }
    return parseRfc3339Window(formatEpochMsRfc3339(nowMs)) ?: ("19700101" to "000000_1")
}

private fun parseRfc3339Window(raw: String): Pair<String, String>? {
    if (raw.length < 19) return null
    fun digits(start: Int, end: Int): Boolean {
        for (i in start until end) {
            if (raw[i] !in '0'..'9') return false
        }
        return true
    }
    if (!digits(0, 4) || raw[4] != '-' ||
        !digits(5, 7) || raw[7] != '-' ||
        !digits(8, 10) || (raw[10] != 'T' && raw[10] != 't') ||
        !digits(11, 13) || raw[13] != ':' ||
        !digits(14, 16) || raw[16] != ':' ||
        !digits(17, 19)
    ) {
        return null
    }
    val month = raw.substring(5, 7).toIntOrNull() ?: return null
    val day = raw.substring(8, 10).toIntOrNull() ?: return null
    val hour = raw.substring(11, 13).toIntOrNull() ?: return null
    val minute = raw.substring(14, 16).toIntOrNull() ?: return null
    val second = raw.substring(17, 19).toIntOrNull() ?: return null
    if (month !in 1..12 || day !in 1..31 || hour !in 0..23 || minute !in 0..59 || second !in 0..59) {
        return null
    }
    val dayStr = raw.substring(0, 4) + raw.substring(5, 7) + raw.substring(8, 10)
    val segStr = raw.substring(11, 13) + raw.substring(14, 16) + raw.substring(17, 19) + "_1"
    return dayStr to segStr
}

/** Streams one selected photo upload (`source = "photos"`) using Protocol v3 multipart. */
fun uploadCollectionPhoto(
    client: PlHttpClient,
    submittedFilename: String,
    payload: PreparedPhotoPayload,
    metaPhoto: MetaPhotoUpload,
    capturedAt: String?,
    nowMs: Long,
    boundary: String = "solstonePhoto${System.nanoTime()}",
): PhotoUploadOutcome {
    if (submittedFilename.isEmpty() ||
        '/' in submittedFilename ||
        '\\' in submittedFilename ||
        submittedFilename == "." ||
        submittedFilename == ".." ||
        submittedFilename.any { Character.isISOControl(it) }
    ) {
        return PhotoUploadOutcome.Attention(400, "invalid_submitted_filename")
    }
    if (payload.byteLength <= 0L || payload.byteLength > ORIGINAL_MAX_BYTES) {
        return PhotoUploadOutcome.Attention(413, "multipart_part_too_large")
    }
    if (runCatching { metaPhoto.validate() }.isFailure) {
        return PhotoUploadOutcome.Attention(400, "invalid_meta_photo")
    }

    val (day, segment) = photoEnvelopeWindow(capturedAt, nowMs)
    val envelope = linkedMapOf<String, Any?>(
        "day" to day,
        "segment" to segment,
        "source" to PHOTOS_INGEST_SOURCE,
        "files" to listOf(linkedMapOf("submitted" to submittedFilename)),
        "meta" to linkedMapOf("photo" to metaPhoto.toJsonMap()),
    )
    val envelopeJson = toJson(envelope)
    val body = buildPhotoMultipartBody(
        envelopeJson = envelopeJson,
        submittedFilename = submittedFilename,
        mediaType = photoMediaTypeForFilename(submittedFilename),
        payload = payload,
        boundary = boundary,
    )
    val headers = PHOTO_PROTOCOL_HEADERS + (
        "Content-Type" to "multipart/form-data; boundary=$boundary"
    )
    val resp = client.requestStreaming("POST", "/app/devices/ingest", headers, body)
    return classifyPhotoUploadResponse(resp.status, resp.bodyText(), metaPhoto)
}

/**
 * Classifies `POST /app/devices/ingest` (`source = "photos"`).
 * A `200 OK` without a valid `pixel_receipt_ack` (`client_class == "delivered"`) — including a
 * response carrying only `metadata_ack` — ALWAYS classifies as [PhotoUploadOutcome.Hold].
 */
fun classifyPhotoUploadResponse(status: Int, bodyText: String, expected: MetaPhotoUpload? = null): PhotoUploadOutcome {
    if (status == 401 || status == 403) return PhotoUploadOutcome.AuthStop
    val parsed = runCatching { parseJson(bodyText) as? Map<*, *> }.getOrNull()
    val reasonCode = parsed?.get("reason_code") as? String
    fun matchesAck(kind: PixelReceiptClientClass): Boolean {
        val ack = PixelReceiptAck.fromJson(parsed?.get("pixel_receipt_ack")) ?: return false
        return expected != null && ack.clientClass == kind && ack.collection == expected.collection &&
            ack.candidateId == expected.assetId && ack.wantedRevision == expected.wantedRevision
    }
    return when (status) {
        200 -> {
            if (parsed == null) {
                return PhotoUploadOutcome.Hold(200, "malformed_json")
            }
            when ((parsed["status"] as? String)?.lowercase(Locale.ROOT)) {
                "ok", "collision", "duplicate" -> {
                    val rawAck = parsed["pixel_receipt_ack"]
                        ?: return PhotoUploadOutcome.Hold(200, "missing_pixel_receipt_ack")
                    val ack = PixelReceiptAck.fromJson(rawAck)
                    if (ack != null && ack.clientClass == PixelReceiptClientClass.DELIVERED) {
                        PhotoUploadOutcome.Receipt(ack)
                    } else {
                        PhotoUploadOutcome.Hold(200, "invalid_pixel_receipt_ack")
                    }
                }
                else -> PhotoUploadOutcome.Hold(200, reasonCode)
            }
        }
        409 -> if (reasonCode == "photo_not_wanted" &&
            (parsed?.containsKey("pixel_receipt_ack") != true || matchesAck(PixelReceiptClientClass.NOT_WANTED))
        ) {
            PhotoUploadOutcome.NotWanted(reasonCode)
        } else {
            PhotoUploadOutcome.Hold(409, reasonCode)
        }
        400, 413, 422 -> {
            val refused = if (parsed?.containsKey("pixel_receipt_ack") == true) {
                status == 400 && matchesAck(PixelReceiptClientClass.ATTENTION)
            } else {
                // Interrupted multipart bodies also get a 400. Only the photo itself can be set aside.
                when (reasonCode) {
                    "envelope_invalid", "file_metadata_invalid", "file_name_invalid",
                    "multipart_part_too_large", "multipart_filename_too_long" -> true
                    else -> false
                }
            }
            if (refused) PhotoUploadOutcome.Attention(status, reasonCode) else PhotoUploadOutcome.Hold(status, reasonCode)
        }
        else -> PhotoUploadOutcome.Hold(status, reasonCode)
    }
}

private fun photoMediaTypeForFilename(filename: String): String = when (extensionLower(filename)) {
    "jpg", "jpeg" -> "image/jpeg"
    "png" -> "image/png"
    "webp" -> "image/webp"
    "gif" -> "image/gif"
    else -> "application/octet-stream"
}

private data class PhotoMultipartSlice(val length: Long, val open: () -> InputStream)

fun buildPhotoMultipartBody(
    envelopeJson: String,
    submittedFilename: String,
    mediaType: String,
    payload: PreparedPhotoPayload,
    boundary: String,
): StreamingBody {
    val slices = ArrayList<PhotoMultipartSlice>(5)
    fun addFraming(block: ByteArrayOutputStream.() -> Unit) {
        val bytes = ByteArrayOutputStream().apply(block).toByteArray()
        slices.add(PhotoMultipartSlice(bytes.size.toLong()) { ByteArrayInputStream(bytes) })
    }
    addFraming {
        write("--$boundary\r\n".toByteArray(Charsets.US_ASCII))
        write("Content-Disposition: form-data; name=\"envelope\"\r\n".toByteArray(Charsets.US_ASCII))
        write("Content-Type: application/json\r\n\r\n".toByteArray(Charsets.US_ASCII))
        write(envelopeJson.toByteArray(Charsets.UTF_8))
        write("\r\n".toByteArray(Charsets.US_ASCII))
    }
    addFraming {
        write("--$boundary\r\n".toByteArray(Charsets.US_ASCII))
        write("Content-Disposition: form-data; name=\"files\"; filename=\"".toByteArray(Charsets.US_ASCII))
        write(escapeMultipartFilename(submittedFilename).toByteArray(Charsets.UTF_8))
        write("\"\r\nContent-Type: $mediaType\r\n\r\n".toByteArray(Charsets.US_ASCII))
    }
    slices.add(PhotoMultipartSlice(payload.byteLength) { payload.openStream() })
    addFraming {
        write("\r\n--$boundary--\r\n".toByteArray(Charsets.US_ASCII))
    }
    return PhotoMultipartStreamingBody(slices)
}

private fun escapeMultipartFilename(filename: String): String = buildString(filename.length) {
    for (ch in filename) {
        require(!Character.isISOControl(ch)) { "multipart filename contains a control character" }
        if (ch == '\\' || ch == '"') append('\\')
        append(ch)
    }
}

private class PhotoMultipartStreamingBody(
    private val slices: List<PhotoMultipartSlice>,
) : StreamingBody {
    override val contentLength: Long = slices.sumOf { it.length }
    private var index = 0
    private var current: InputStream? = null
    private var remaining = 0L
    private var closed = false

    override fun readChunk(target: ByteArray, offset: Int, length: Int): Int {
        if (closed) throw IOException("multipart body already closed")
        if (length == 0) return 0
        while (true) {
            if (current == null) {
                if (index >= slices.size) return -1
                val slice = slices[index]
                remaining = slice.length
                current = slice.open()
            }
            if (remaining == 0L) {
                val extra = current!!.read()
                if (extra != -1) {
                    closeCurrent()
                    throw IOException("part exceeded declared length")
                }
                closeCurrent()
                index++
                continue
            }
            val toRead = minOf(length.toLong(), remaining).toInt()
            val n = current!!.read(target, offset, toRead)
            if (n < 0) {
                closeCurrent()
                throw IOException("part shorter than declared length ($remaining bytes left)")
            }
            if (n > 0) {
                remaining -= n.toLong()
                if (remaining == 0L) {
                    val extra = current!!.read()
                    if (extra != -1) {
                        closeCurrent()
                        throw IOException("part exceeded declared length")
                    }
                    closeCurrent()
                    index++
                }
                return n
            }
        }
    }

    private fun closeCurrent() {
        val stream = current
        current = null
        if (stream != null) {
            runCatching { stream.close() }
        }
    }

    override fun close() {
        closed = true
        closeCurrent()
    }
}
