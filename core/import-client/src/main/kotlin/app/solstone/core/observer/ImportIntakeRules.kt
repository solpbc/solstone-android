// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.observer

/** What intake does with one shared or picked item, decided from its resolved type. */
sealed interface IntakeDecision {
    /** Copy it as it is. */
    data class Accept(val mime: String) : IntakeDecision

    /** Convert it to JPEG first (HEIC/HEIF photos, which the journal can't read as images). */
    data object ConvertToJpeg : IntakeDecision

    /** Leave it on the device; [reason] says why, for the owner. */
    data class Refuse(val reason: IntakeRefusal) : IntakeDecision
}

enum class IntakeRefusal {
    /** A HEIC photo on a phone too old to convert it (before Android 9). */
    CANNOT_CONVERT,

    /** Not a content URI. */
    NOT_SHAREABLE,

    /** The stream couldn't be read, or the app's access to it ended. */
    UNREADABLE,

    /** Larger than the journal takes. */
    TOO_LARGE,

    /** Not enough room on this device to hold a copy. */
    NO_SPACE,
    FOLDER,
    INCOMPLETE_NOTE,
    UNAVAILABLE_RENDITION,
}

private val HEIC = setOf("image/heic", "image/heif", "image/heic-sequence", "image/heif-sequence")

/** The type sent for an item whose provider names none. */
const val INTAKE_UNKNOWN_MIME = "application/octet-stream"

/**
 * The type decision for one item. Any file the owner shares or picks is taken, because the journal
 * decides what a file is; HEIC/HEIF is converted to JPEG where the phone can ([canConvertHeic],
 * Android 9+), since the journal reads no HEIC. A missing type is sent as [INTAKE_UNKNOWN_MIME].
 */
fun intakeDecision(scheme: String?, resolvedMime: String?, canConvertHeic: Boolean): IntakeDecision {
    if (scheme != "content") return IntakeDecision.Refuse(IntakeRefusal.NOT_SHAREABLE)
    val mime = resolvedMime?.substringBefore(';')?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: INTAKE_UNKNOWN_MIME
    return when {
        mime in HEIC -> if (canConvertHeic) IntakeDecision.ConvertToJpeg else IntakeDecision.Refuse(IntakeRefusal.CANNOT_CONVERT)
        else -> IntakeDecision.Accept(mime)
    }
}

private val EXTENSION_FOR_MIME = mapOf(
    "application/pdf" to "pdf",
    "text/plain" to "txt",
    "image/png" to "png",
    "image/jpeg" to "jpg",
    "image/webp" to "webp",
    "image/gif" to "gif",
    "audio/mpeg" to "mp3",
    "audio/mp4" to "m4a",
    "audio/aac" to "aac",
    "audio/ogg" to "ogg",
    "audio/opus" to "opus",
    "audio/flac" to "flac",
    "audio/x-flac" to "flac",
    "audio/wav" to "wav",
    "audio/x-wav" to "wav",
    "audio/webm" to "webm",
    "audio/amr" to "amr",
    "audio/3gpp" to "3gp",
    "application/zip" to "zip",
    "application/json" to "json",
    "text/csv" to "csv",
    "text/calendar" to "ics",
    "application/vnd.openxmlformats-officedocument.wordprocessingml.document" to "docx",
    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" to "xlsx",
    "application/vnd.openxmlformats-officedocument.presentationml.presentation" to "pptx",
    "application/vnd.oasis.opendocument.text" to "odt",
    "application/vnd.oasis.opendocument.spreadsheet" to "ods",
    "application/vnd.oasis.opendocument.presentation" to "odp",
    "application/vnd.ms-word.document.macroenabled.12" to "docm",
    "application/vnd.ms-excel.sheet.macroenabled.12" to "xlsm",
    "application/vnd.ms-excel.sheet.binary.macroenabled.12" to "xlsb",
    "application/vnd.ms-powerpoint.presentation.macroenabled.12" to "pptm",
    "application/vnd.openxmlformats-officedocument.presentationml.slideshow" to "ppsx",
    "application/vnd.ms-powerpoint.slideshow.macroenabled.12" to "ppsm",
    "text/tab-separated-values" to "tsv",
    "text/x-markdown" to "md",
    "text/rtf" to "rtf",
    "application/msword" to "doc",
    "application/vnd.ms-excel" to "xls",
    "application/vnd.ms-powerpoint" to "ppt",
    "application/epub+zip" to "epub",
    "message/rfc822" to "eml",
    "application/rtf" to "rtf",
    "text/markdown" to "md",
    "text/html" to "html",
    "text/vtt" to "vtt",
    "application/x-subrip" to "srt",
    "video/mp4" to "mp4",
    "video/quicktime" to "mov",
    "video/x-matroska" to "mkv",
    "video/webm" to "webm",
    "image/heic" to "heic",
    "image/heif" to "heif",
    "image/tiff" to "tiff",
    INTAKE_UNKNOWN_MIME to "bin",
)

/** Pick a file the journal can read from the renditions a virtual document actually offers. */
fun importRendition(offered: Array<String>): String? =
    offered.firstOrNull { it == "application/pdf" } ?: offered.firstOrNull {
        it in EXTENSION_FOR_MIME && it != INTAKE_UNKNOWN_MIME
    }

/** Prefer a concrete per-item type, then a single-item sender hint, then the actual name. */
fun intakeMime(provider: String?, hint: String?, name: String?): String {
    val offered = listOfNotNull(provider, hint).map { it.substringBefore(';').trim().lowercase() }
    val concrete = offered.firstOrNull { '/' in it && '*' !in it && it != INTAKE_UNKNOWN_MIME }
    if (concrete != null) return concrete
    val ext = name?.substringAfterLast('.', "")?.lowercase()
    return EXTENSION_FOR_MIME.entries.firstOrNull { it.value == ext }?.key ?: INTAKE_UNKNOWN_MIME
}

/**
 * The name an item is sent under. The journal decides an item's kind from its extension, so a
 * name with none (or none at all, as photo pickers and some providers give) gets one from its
 * type. A converted HEIC photo is sent as `.jpg`.
 */
fun intakeName(displayName: String?, mime: String, convertedToJpeg: Boolean = false): String {
    val sendMime = if (convertedToJpeg) "image/jpeg" else mime.substringBefore(';').trim().lowercase()
    val wanted = EXTENSION_FOR_MIME[sendMime] ?: sendMime.substringAfter('/').filter { it.isLetterOrDigit() }.ifEmpty { "bin" }
    val base = displayName?.substringAfterLast('/')?.substringAfterLast('\\')?.trim().orEmpty()
    if (base.isEmpty()) return "file.$wanted"
    val dot = base.lastIndexOf('.')
    val hasExtension = dot in 1 until base.length - 1
    if (convertedToJpeg) return (if (hasExtension) base.substring(0, dot) else base) + ".jpg"
    return if (hasExtension) base else "$base.$wanted"
}

/**
 * What shared text is called, on this device and in the journal: its first words, so an owner can
 * tell one note from another. Text with no words is called `text`.
 */
fun intakeTextName(text: String, maxChars: Int = 40): String {
    val words = text.split(Regex("\\s+")).map { word -> word.filter { it.isLetterOrDigit() || it in "-'" } }.filter { it.isNotEmpty() }
    val name = StringBuilder()
    for (word in words) {
        val next = if (name.isEmpty()) word else " $word"
        if (name.length + next.length > maxChars) {
            if (name.isEmpty()) name.append(word.take(maxChars))
            break
        }
        name.append(next)
    }
    return name.toString().ifEmpty { "text" }
}

/** The most an import may be: the journal's limit for one file. */
const val INTAKE_MAX_BYTES: Long = 4L * 1024 * 1024 * 1024

/**
 * Space that must stay free on the device after a copy: capture's screen floor, so an import never
 * starves the owner's own capture of room.
 */
const val INTAKE_MIN_FREE_BYTES: Long = 256L * 1024 * 1024

/** Whether copying [nextChunk] more bytes, after [copiedSoFar], may go ahead. */
fun intakeMayCopy(copiedSoFar: Long, nextChunk: Long, usableSpace: Long, maxBytes: Long = INTAKE_MAX_BYTES, minFree: Long = INTAKE_MIN_FREE_BYTES): IntakeRefusal? =
    when {
        copiedSoFar + nextChunk > maxBytes -> IntakeRefusal.TOO_LARGE
        usableSpace - nextChunk < minFree -> IntakeRefusal.NO_SPACE
        else -> null
    }

/** Whether an item may start copying at all, given the size its source reports (if any). */
fun intakeMayStart(reportedSize: Long?, usableSpace: Long, maxBytes: Long = INTAKE_MAX_BYTES, minFree: Long = INTAKE_MIN_FREE_BYTES): IntakeRefusal? =
    when {
        reportedSize != null && reportedSize > maxBytes -> IntakeRefusal.TOO_LARGE
        reportedSize != null && usableSpace - reportedSize < minFree -> IntakeRefusal.NO_SPACE
        usableSpace < minFree -> IntakeRefusal.NO_SPACE
        else -> null
    }

/** Recognizable signatures for providers that report neither a useful type nor an extension. */
fun intakeHeaderMime(bytes: ByteArray): String? {
    fun tag(at: Int, value: String) = bytes.size >= at + value.length &&
        value.indices.all { (bytes[at + it].toInt() and 255) == value[it].code }
    return when {
        tag(0, "\u0089PNG\r\n\u001a\n") -> "image/png"
        tag(0, "\u00ff\u00d8\u00ff") -> "image/jpeg"
        tag(0, "%PDF-") -> "application/pdf"
        tag(0, "II*\u0000") || tag(0, "MM\u0000*") -> "image/tiff"
        tag(0, "GIF87a") || tag(0, "GIF89a") -> "image/gif"
        tag(0, "RIFF") && tag(8, "WAVE") -> "audio/wav"
        tag(0, "RIFF") && tag(8, "WEBP") -> "image/webp"
        tag(0, "fLaC") -> "audio/flac"
        tag(0, "ID3") -> "audio/mpeg"
        tag(0, "OggS") -> "audio/ogg"
        tag(4, "ftyp") && listOf("heic", "heix", "hevc", "hevx", "mif1", "msf1").any { tag(8, it) } -> "image/heif"
        tag(4, "ftyp") && tag(8, "M4A ") -> "audio/mp4"
        tag(4, "ftyp") && listOf("isom", "mp41", "mp42", "avc1", "M4V ").any { tag(8, it) } -> "video/mp4"
        tag(0, "PK\u0003\u0004") -> "application/zip"
        else -> null
    }
}
