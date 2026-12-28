// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.folders

import java.util.Locale

const val PHOTO_COLLECTION_CONTRACT_VERSION: Int = 1
const val DEFAULT_APPLE_LIBRARY_COLLECTION_ID: String = "photos_library"
const val APPLE_PHOTOKIT_PROVIDER: String = "apple_photokit"
const val FOLDER_PHOTOS_CAPABILITY: String = "folder_photos"
const val FOLDER_PHOTOS_V2_CAPABILITY: String = "folder_photos_v2"
val FOLDER_PHOTOS_CAPABILITIES: Set<String> = setOf(
    FOLDER_PHOTOS_CAPABILITY,
    FOLDER_PHOTOS_V2_CAPABILITY,
)
const val FOLDER_PHOTOS_VERSION_HEADER: String = "X-Solstone-Folder-Photos"
const val FOLDER_PHOTOS_PROTOCOL_VERSION: String = "2"
const val PHOTOS_INGEST_SOURCE: String = "photos"
const val ANDROID_DEVICE_KIND: String = "android"
const val PREVIEW_512_MAX_EDGE: Int = 512
const val PREVIEW_512_MAX_BYTES: Long = 2L * 1024L * 1024L
const val ORIGINAL_MAX_BYTES: Long = 64L * 1024L * 1024L
const val PREVIEW_SUBMITTED_FILENAME: String = "library_photo.jpg"
val ORIGINAL_ACCEPTED_EXTENSIONS: Set<String> = setOf("jpg", "jpeg", "png", "webp", "gif")
const val MAX_SCAN_BATCH_ITEMS: Int = 5_000
const val DEFAULT_CHANGES_CHUNK_ITEMS: Int = 1_000
const val MAX_COLLECTION_SLUG_BYTES: Int = 64
const val METADATA_ACK_KIND: String = "metadata_activity"
const val PIXEL_RECEIPT_ACK_KIND: String = "pixel_receipt"
const val META_PHOTO_VERSION: Int = 1

class PhotoContractException(message: String) : IllegalArgumentException(message)

fun isSha256Hex(value: String): Boolean =
    value.length == 64 && value.all { ch -> (ch in '0'..'9') || (ch in 'a'..'f') }

fun isValidCollectionSlug(slug: String): Boolean {
    if (slug.isEmpty() || slug.length > MAX_COLLECTION_SLUG_BYTES) return false
    val first = slug[0]
    if (first !in 'a'..'z' && first !in '0'..'9') return false
    return slug.all { ch -> ch in 'a'..'z' || ch in '0'..'9' || ch == '-' || ch == '_' }
}

fun isValidFolderId(folderId: String): Boolean = isValidCollectionSlug(folderId)

fun originalSubmittedFilename(ext: String): String? {
    val norm = ext.trim().trimStart('.').lowercase(Locale.ROOT)
    return if (norm in ORIGINAL_ACCEPTED_EXTENSIONS) "photo_original.$norm" else null
}

private fun requireNonEmpty(value: String, field: String) {
    if (value.trim().isEmpty()) throw PhotoContractException("$field must not be empty")
}

private fun requireSha256(value: String, field: String) {
    if (!isSha256Hex(value)) {
        throw PhotoContractException("$field must be 64 lowercase hexadecimal characters")
    }
}

internal fun asJsonMap(raw: Any?): Map<*, *>? = raw as? Map<*, *>
internal fun asJsonList(raw: Any?): List<*>? = raw as? List<*>
internal fun asJsonString(raw: Any?): String? = raw as? String
internal fun asJsonBoolean(raw: Any?): Boolean? = raw as? Boolean
internal fun asJsonLong(raw: Any?): Long? = (raw as? Number)?.let { num ->
    val d = num.toDouble()
    if (!d.isFinite() || d != Math.rint(d)) null else num.toLong()
}
internal fun asJsonInt(raw: Any?): Int? = asJsonLong(raw)?.let { l ->
    if (l < Int.MIN_VALUE || l > Int.MAX_VALUE) null else l.toInt()
}
internal fun asJsonDouble(raw: Any?): Double? = (raw as? Number)?.toDouble()?.takeIf(Double::isFinite)

enum class PhotoCollectionKind(val wire: String) {
    LIBRARY("library"),
    FOLDER("folder");

    companion object {
        fun fromWire(raw: String?): PhotoCollectionKind? = entries.firstOrNull { it.wire == raw }
    }
}

sealed class PhotoCollectionRef {
    abstract val kind: PhotoCollectionKind
    abstract fun validate()
    abstract fun toJsonMap(): Map<String, Any?>

    data class Library(
        val collectionId: String,
        val provider: String,
    ) : PhotoCollectionRef() {
        override val kind: PhotoCollectionKind get() = PhotoCollectionKind.LIBRARY

        override fun validate() {
            if (!isValidCollectionSlug(collectionId)) {
                throw PhotoContractException("invalid library collection_id: $collectionId")
            }
            if (!isValidCollectionSlug(provider)) {
                throw PhotoContractException("invalid library provider: $provider")
            }
        }

        override fun toJsonMap(): Map<String, Any?> = linkedMapOf(
            "kind" to kind.wire,
            "collection_id" to collectionId,
            "provider" to provider,
        )
    }

    data class Folder(
        val deviceCid: String,
        val folderId: String,
    ) : PhotoCollectionRef() {
        override val kind: PhotoCollectionKind get() = PhotoCollectionKind.FOLDER

        override fun validate() {
            requireNonEmpty(deviceCid, "device_cid")
            if (!isValidFolderId(folderId)) {
                throw PhotoContractException("invalid folder_id: $folderId")
            }
        }

        override fun toJsonMap(): Map<String, Any?> = linkedMapOf(
            "kind" to kind.wire,
            "device_cid" to deviceCid,
            "folder_id" to folderId,
        )
    }

    companion object {
        fun fromJson(raw: Any?): PhotoCollectionRef? {
            val map = asJsonMap(raw) ?: return null
            return when (asJsonString(map["kind"])) {
                "library" -> Library(
                    collectionId = asJsonString(map["collection_id"]) ?: return null,
                    provider = asJsonString(map["provider"]) ?: return null,
                )
                "folder" -> Folder(
                    deviceCid = asJsonString(map["device_cid"]) ?: return null,
                    folderId = asJsonString(map["folder_id"]) ?: return null,
                )
                else -> null
            }
        }
    }
}

enum class InventoryIsolation(val wire: String) {
    PER_DEVICE_SCAN_SHARED_COLLECTION("per_device_scan_shared_collection"),
    DEVICE_FOLDER_SCOPED("device_folder_scoped");

    companion object {
        fun fromWire(raw: String?): InventoryIsolation? = entries.firstOrNull { it.wire == raw }
    }
}

data class InventoryOwner(
    val collection: PhotoCollectionRef,
    val submitterCid: String,
    val isolation: InventoryIsolation,
    val displayName: String? = null,
) {
    fun validate() {
        collection.validate()
        requireNonEmpty(submitterCid, "submitter_cid")
        when (collection) {
            is PhotoCollectionRef.Library -> {
                if (isolation != InventoryIsolation.PER_DEVICE_SCAN_SHARED_COLLECTION) {
                    throw PhotoContractException(
                        "library inventory must use per_device_scan_shared_collection isolation",
                    )
                }
            }
            is PhotoCollectionRef.Folder -> {
                if (isolation != InventoryIsolation.DEVICE_FOLDER_SCOPED) {
                    throw PhotoContractException(
                        "folder inventory must use device_folder_scoped isolation",
                    )
                }
                if (submitterCid != collection.deviceCid) {
                    throw PhotoContractException(
                        "folder inventory submitter_cid must equal collection device_cid",
                    )
                }
            }
        }
    }

    fun toJsonMap(): Map<String, Any?> = linkedMapOf<String, Any?>(
        "collection" to collection.toJsonMap(),
        "submitter_cid" to submitterCid,
        "isolation" to isolation.wire,
    ).apply {
        displayName?.let { put("display_name", it) }
    }

    companion object {
        fun fromJson(raw: Any?): InventoryOwner? {
            val map = asJsonMap(raw) ?: return null
            return InventoryOwner(
                collection = PhotoCollectionRef.fromJson(map["collection"]) ?: return null,
                submitterCid = asJsonString(map["submitter_cid"]) ?: return null,
                isolation = InventoryIsolation.fromWire(asJsonString(map["isolation"])) ?: return null,
                displayName = asJsonString(map["display_name"]),
            )
        }
    }
}

sealed class SourceAlias {
    abstract fun validate()
    abstract fun toJsonMap(): Map<String, Any?>

    data class LibraryAsset(
        val collectionId: String,
        val submitterCid: String,
        val localId: String,
    ) : SourceAlias() {
        override fun validate() {
            if (!isValidCollectionSlug(collectionId)) {
                throw PhotoContractException("invalid library collection_id: $collectionId")
            }
            requireNonEmpty(submitterCid, "submitter_cid")
            requireNonEmpty(localId, "local_id")
        }

        override fun toJsonMap(): Map<String, Any?> = linkedMapOf(
            "kind" to "library_asset",
            "collection_id" to collectionId,
            "submitter_cid" to submitterCid,
            "local_id" to localId,
        )
    }

    data class AppleCloud(val cloudId: String) : SourceAlias() {
        override fun validate() {
            requireNonEmpty(cloudId, "cloud_id")
        }

        override fun toJsonMap(): Map<String, Any?> = linkedMapOf(
            "kind" to "apple_cloud",
            "cloud_id" to cloudId,
        )
    }

    data class FolderItem(
        val deviceCid: String,
        val folderId: String,
        val itemId: String,
    ) : SourceAlias() {
        override fun validate() {
            requireNonEmpty(deviceCid, "device_cid")
            if (!isValidFolderId(folderId)) {
                throw PhotoContractException("invalid folder_id: $folderId")
            }
            requireNonEmpty(itemId, "item_id")
        }

        override fun toJsonMap(): Map<String, Any?> = linkedMapOf(
            "kind" to "folder_item",
            "device_cid" to deviceCid,
            "folder_id" to folderId,
            "item_id" to itemId,
        )
    }

    data class ImportRecord(
        val importId: String,
        val memberPath: String,
    ) : SourceAlias() {
        override fun validate() {
            requireNonEmpty(importId, "import_id")
            requireNonEmpty(memberPath, "member_path")
        }

        override fun toJsonMap(): Map<String, Any?> = linkedMapOf(
            "kind" to "import_record",
            "import_id" to importId,
            "member_path" to memberPath,
        )
    }

    companion object {
        fun fromJson(raw: Any?): SourceAlias? {
            val map = asJsonMap(raw) ?: return null
            return when (asJsonString(map["kind"])) {
                "library_asset" -> LibraryAsset(
                    collectionId = asJsonString(map["collection_id"]) ?: return null,
                    submitterCid = asJsonString(map["submitter_cid"]) ?: return null,
                    localId = asJsonString(map["local_id"]) ?: return null,
                )
                "apple_cloud" -> AppleCloud(
                    cloudId = asJsonString(map["cloud_id"]) ?: return null,
                )
                "folder_item" -> FolderItem(
                    deviceCid = asJsonString(map["device_cid"]) ?: return null,
                    folderId = asJsonString(map["folder_id"]) ?: return null,
                    itemId = asJsonString(map["item_id"]) ?: return null,
                )
                "import_record" -> ImportRecord(
                    importId = asJsonString(map["import_id"]) ?: return null,
                    memberPath = asJsonString(map["member_path"]) ?: return null,
                )
                else -> null
            }
        }
    }
}

enum class RenditionKind(val wire: String) {
    ORIGINAL("original"),
    EDITED("edited"),
    PROVIDER_TRANSFORMED("provider_transformed"),
    PREVIEW("preview");

    companion object {
        fun fromWire(raw: String?): RenditionKind? = entries.firstOrNull { it.wire == raw }
    }
}

data class RenditionIdentity(
    val renditionKind: RenditionKind,
    val revision: String? = null,
    val editId: String? = null,
    val parentOriginalSha256: String? = null,
    val transformReason: String? = null,
) {
    fun validate() {
        parentOriginalSha256?.let { requireSha256(it, "parent_original_sha256") }
        transformReason?.let { requireNonEmpty(it, "transform_reason") }
    }

    fun toJsonMap(): Map<String, Any?> = linkedMapOf<String, Any?>(
        "rendition_kind" to renditionKind.wire,
    ).apply {
        revision?.let { put("revision", it) }
        editId?.let { put("edit_id", it) }
        parentOriginalSha256?.let { put("parent_original_sha256", it) }
        transformReason?.let { put("transform_reason", it) }
    }

    companion object {
        fun fromJson(raw: Any?): RenditionIdentity? {
            val map = asJsonMap(raw) ?: return null
            return RenditionIdentity(
                renditionKind = RenditionKind.fromWire(asJsonString(map["rendition_kind"])) ?: return null,
                revision = asJsonString(map["revision"]),
                editId = asJsonString(map["edit_id"]),
                parentOriginalSha256 = asJsonString(map["parent_original_sha256"]),
                transformReason = asJsonString(map["transform_reason"]),
            )
        }
    }
}

enum class DigestTrust(val wire: String) {
    JOURNAL_VERIFIED_ORIGINAL("journal_verified_original"),
    SENDER_REPORTED_ORIGINAL("sender_reported_original"),
    JOURNAL_VERIFIED_RENDITION("journal_verified_rendition"),
    JOURNAL_VERIFIED_TRANSFORMED_PAYLOAD("journal_verified_transformed_payload"),
    JOURNAL_VERIFIED_PREVIEW("journal_verified_preview");

    fun mayExtendCrossSourceSuppression(): Boolean = this == JOURNAL_VERIFIED_ORIGINAL

    companion object {
        fun fromWire(raw: String?): DigestTrust? = entries.firstOrNull { it.wire == raw }
    }
}

enum class OriginalDigestTrust(val wire: String) {
    JOURNAL_VERIFIED_ORIGINAL("journal_verified_original"),
    SENDER_REPORTED_ORIGINAL("sender_reported_original");

    fun toDigestTrust(): DigestTrust = when (this) {
        JOURNAL_VERIFIED_ORIGINAL -> DigestTrust.JOURNAL_VERIFIED_ORIGINAL
        SENDER_REPORTED_ORIGINAL -> DigestTrust.SENDER_REPORTED_ORIGINAL
    }

    fun mayExtendCrossSourceSuppression(): Boolean = this == JOURNAL_VERIFIED_ORIGINAL

    companion object {
        fun fromWire(raw: String?): OriginalDigestTrust? = entries.firstOrNull { it.wire == raw }
    }
}

data class OriginalDigest(
    val sha256: String,
    val bytes: Long? = null,
    val trust: OriginalDigestTrust,
) {
    fun validate() {
        requireSha256(sha256, "original.sha256")
    }

    fun toJsonMap(): Map<String, Any?> = linkedMapOf<String, Any?>(
        "sha256" to sha256,
        "trust" to trust.wire,
    ).apply {
        bytes?.let { put("bytes", it) }
    }

    companion object {
        fun fromJson(raw: Any?): OriginalDigest? {
            val map = asJsonMap(raw) ?: return null
            return OriginalDigest(
                sha256 = asJsonString(map["sha256"]) ?: return null,
                bytes = if (map.containsKey("bytes") && map["bytes"] != null) {
                    asJsonLong(map["bytes"]) ?: return null
                } else {
                    null
                },
                trust = OriginalDigestTrust.fromWire(asJsonString(map["trust"])) ?: return null,
            )
        }
    }
}

data class TypedDigest(
    val sha256: String,
    val bytes: Long? = null,
    val trust: DigestTrust,
) {
    fun validate(field: String) {
        requireSha256(sha256, field)
    }

    fun toJsonMap(): Map<String, Any?> = linkedMapOf<String, Any?>(
        "sha256" to sha256,
        "trust" to trust.wire,
    ).apply {
        bytes?.let { put("bytes", it) }
    }

    companion object {
        fun fromJson(raw: Any?): TypedDigest? {
            val map = asJsonMap(raw) ?: return null
            return TypedDigest(
                sha256 = asJsonString(map["sha256"]) ?: return null,
                bytes = if (map.containsKey("bytes") && map["bytes"] != null) {
                    asJsonLong(map["bytes"]) ?: return null
                } else {
                    null
                },
                trust = DigestTrust.fromWire(asJsonString(map["trust"])) ?: return null,
            )
        }
    }
}

enum class IdentityResolutionState(val wire: String) {
    RESOLVED_BY_ORIGINAL("resolved_by_original"),
    RESOLVED_BY_SOURCE_ALIAS("resolved_by_source_alias"),
    UNRESOLVED_PREVIEW_ONLY("unresolved_preview_only"),
    UNRESOLVED_TRANSFORMED_PAYLOAD("unresolved_transformed_payload");

    companion object {
        fun fromWire(raw: String?): IdentityResolutionState? = entries.firstOrNull { it.wire == raw }
    }
}

data class DigestEvidence(
    val original: OriginalDigest? = null,
    val rendition: TypedDigest? = null,
    val preview: TypedDigest? = null,
    val resolutionState: IdentityResolutionState,
) {
    fun validate() {
        original?.validate()
        rendition?.let { r ->
            r.validate("rendition.sha256")
            if (r.trust != DigestTrust.JOURNAL_VERIFIED_RENDITION &&
                r.trust != DigestTrust.JOURNAL_VERIFIED_TRANSFORMED_PAYLOAD
            ) {
                throw PhotoContractException(
                    "rendition digest trust must be journal_verified_rendition or journal_verified_transformed_payload",
                )
            }
        }
        preview?.let { p ->
            p.validate("preview.sha256")
            if (p.trust != DigestTrust.JOURNAL_VERIFIED_PREVIEW) {
                throw PhotoContractException("preview digest trust must be journal_verified_preview")
            }
        }
        val hasVerifiedOriginal = original?.trust == OriginalDigestTrust.JOURNAL_VERIFIED_ORIGINAL
        when (resolutionState) {
            IdentityResolutionState.RESOLVED_BY_ORIGINAL -> {
                if (!hasVerifiedOriginal) {
                    throw PhotoContractException("resolved_by_original requires a journal_verified_original digest")
                }
            }
            IdentityResolutionState.RESOLVED_BY_SOURCE_ALIAS -> Unit
            IdentityResolutionState.UNRESOLVED_PREVIEW_ONLY -> {
                if (preview == null) {
                    throw PhotoContractException("unresolved_preview_only requires a preview digest")
                }
                if (hasVerifiedOriginal) {
                    throw PhotoContractException(
                        "unresolved_preview_only cannot carry a journal_verified_original digest",
                    )
                }
            }
            IdentityResolutionState.UNRESOLVED_TRANSFORMED_PAYLOAD -> {
                val hasTransformed = rendition?.trust == DigestTrust.JOURNAL_VERIFIED_TRANSFORMED_PAYLOAD
                if (!hasTransformed) {
                    throw PhotoContractException(
                        "unresolved_transformed_payload requires a journal_verified_transformed_payload rendition digest",
                    )
                }
                if (hasVerifiedOriginal) {
                    throw PhotoContractException(
                        "unresolved_transformed_payload cannot carry a journal_verified_original digest",
                    )
                }
            }
        }
    }

    fun verifiedOriginalSha256(): String? =
        original?.takeIf {
            it.trust == OriginalDigestTrust.JOURNAL_VERIFIED_ORIGINAL && isSha256Hex(it.sha256)
        }?.sha256

    fun toJsonMap(): Map<String, Any?> = linkedMapOf<String, Any?>().apply {
        original?.let { put("original", it.toJsonMap()) }
        rendition?.let { put("rendition", it.toJsonMap()) }
        preview?.let { put("preview", it.toJsonMap()) }
        put("resolution_state", resolutionState.wire)
    }

    companion object {
        fun fromJson(raw: Any?): DigestEvidence? {
            val map = asJsonMap(raw) ?: return null
            val original = if (map.containsKey("original") && map["original"] != null) {
                OriginalDigest.fromJson(map["original"]) ?: return null
            } else {
                null
            }
            val rendition = if (map.containsKey("rendition") && map["rendition"] != null) {
                TypedDigest.fromJson(map["rendition"]) ?: return null
            } else {
                null
            }
            val preview = if (map.containsKey("preview") && map["preview"] != null) {
                TypedDigest.fromJson(map["preview"]) ?: return null
            } else {
                null
            }
            val resState = IdentityResolutionState.fromWire(asJsonString(map["resolution_state"])) ?: return null
            return DigestEvidence(original, rendition, preview, resState)
        }
    }
}

enum class FolderInterpretation(val wire: String) {
    PERSONAL_PHOTO_COLLECTION("personal_photo_collection"),
    MIXED("mixed");

    companion object {
        fun fromWire(raw: String?): FolderInterpretation? = entries.firstOrNull { it.wire == raw }
    }
}

enum class FolderOriginSignal(val wire: String) {
    NONE("none"),
    TRUSTED_CAMERA_FOLDER("trusted_camera_folder");

    companion object {
        fun fromWire(raw: String?): FolderOriginSignal? = entries.firstOrNull { it.wire == raw }
    }
}

enum class CaptureTimePrecision(val wire: String) {
    SECOND("second"),
    MINUTE("minute"),
    DAY("day");

    companion object {
        fun fromWire(raw: String?): CaptureTimePrecision? = entries.firstOrNull { it.wire == raw }
    }
}

enum class CaptureTimeProvenance(val wire: String) {
    EMBEDDED_EXIF("embedded_exif"),
    EMBEDDED_XMP("embedded_xmp"),
    SIDECAR("sidecar"),
    CONTAINER_METADATA("container_metadata"),
    LIBRARY_CATALOG("library_catalog");

    companion object {
        fun fromWire(raw: String?): CaptureTimeProvenance? = entries.firstOrNull { it.wire == raw }
    }
}

sealed class CaptureTimeEvidence {
    abstract fun toJsonMap(): Map<String, Any?>

    data class ExactInstant(
        val instant: String,
        val recordedOffsetSeconds: Int? = null,
        val precision: CaptureTimePrecision = CaptureTimePrecision.SECOND,
        val provenance: CaptureTimeProvenance,
    ) : CaptureTimeEvidence() {
        override fun toJsonMap(): Map<String, Any?> = linkedMapOf<String, Any?>(
            "kind" to "exact_instant",
            "instant" to instant,
            "precision" to precision.wire,
            "provenance" to provenance.wire,
        ).apply {
            recordedOffsetSeconds?.let { put("recorded_offset_seconds", it) }
        }
    }

    data class LocalWallTime(
        val local: String,
        val precision: CaptureTimePrecision = CaptureTimePrecision.SECOND,
        val provenance: CaptureTimeProvenance,
    ) : CaptureTimeEvidence() {
        override fun toJsonMap(): Map<String, Any?> = linkedMapOf(
            "kind" to "local_wall_time",
            "local" to local,
            "precision" to precision.wire,
            "provenance" to provenance.wire,
        )
    }

    data object Missing : CaptureTimeEvidence() {
        override fun toJsonMap(): Map<String, Any?> = linkedMapOf("kind" to "missing")
    }

    companion object {
        fun fromJson(raw: Any?): CaptureTimeEvidence? {
            if (raw == null) return Missing
            val map = asJsonMap(raw) ?: return null
            return when (asJsonString(map["kind"])) {
                "exact_instant" -> ExactInstant(
                    instant = asJsonString(map["instant"]) ?: return null,
                    recordedOffsetSeconds = if (map.containsKey("recorded_offset_seconds") && map["recorded_offset_seconds"] != null) {
                        asJsonInt(map["recorded_offset_seconds"]) ?: return null
                    } else {
                        null
                    },
                    precision = map["precision"]?.let { CaptureTimePrecision.fromWire(asJsonString(it)) ?: return null }
                        ?: CaptureTimePrecision.SECOND,
                    provenance = CaptureTimeProvenance.fromWire(asJsonString(map["provenance"])) ?: return null,
                )
                "local_wall_time" -> LocalWallTime(
                    local = asJsonString(map["local"]) ?: return null,
                    precision = map["precision"]?.let { CaptureTimePrecision.fromWire(asJsonString(it)) ?: return null }
                        ?: CaptureTimePrecision.SECOND,
                    provenance = CaptureTimeProvenance.fromWire(asJsonString(map["provenance"])) ?: return null,
                )
                "missing" -> Missing
                else -> null
            }
        }
    }
}

enum class MetadataProvenance(val wire: String) {
    EMBEDDED_EXIF("embedded_exif"),
    EMBEDDED_XMP("embedded_xmp"),
    SIDECAR_XMP("sidecar_xmp"),
    FILESYSTEM_METADATA("filesystem_metadata"),
    LIBRARY_CATALOG("library_catalog");

    companion object {
        fun fromWire(raw: String?): MetadataProvenance? = entries.firstOrNull { it.wire == raw }
    }
}

data class TextFieldWithProvenance(
    val value: String,
    val provenance: MetadataProvenance,
) {
    fun toJsonMap(): Map<String, Any?> = linkedMapOf(
        "value" to value,
        "provenance" to provenance.wire,
    )

    companion object {
        fun fromJson(raw: Any?): TextFieldWithProvenance? {
            val map = asJsonMap(raw) ?: return null
            return TextFieldWithProvenance(
                value = asJsonString(map["value"]) ?: return null,
                provenance = MetadataProvenance.fromWire(asJsonString(map["provenance"])) ?: return null,
            )
        }
    }
}

data class RatedValue(
    val value: Double,
    val provenance: MetadataProvenance,
) {
    fun toJsonMap(): Map<String, Any?> = linkedMapOf(
        "value" to value,
        "provenance" to provenance.wire,
    )

    companion object {
        fun fromJson(raw: Any?): RatedValue? {
            val map = asJsonMap(raw) ?: return null
            return RatedValue(
                value = asJsonDouble(map["value"]) ?: return null,
                provenance = MetadataProvenance.fromWire(asJsonString(map["provenance"])) ?: return null,
            )
        }
    }
}

enum class XmpRatingClass {
    POSITIVE,
    UNRATED,
    REJECTED,
    INVALID,
}

fun classifyXmpRating(value: Double?): XmpRatingClass = when {
    value == null -> XmpRatingClass.UNRATED
    !value.isFinite() -> XmpRatingClass.INVALID
    value > 0.0 -> XmpRatingClass.POSITIVE
    value < 0.0 -> XmpRatingClass.REJECTED
    else -> XmpRatingClass.UNRATED
}

enum class SidecarPairingState(val wire: String) {
    NONE("none"),
    UNIQUE("unique"),
    AMBIGUOUS("ambiguous");

    companion object {
        fun fromWire(raw: String?): SidecarPairingState? = entries.firstOrNull { it.wire == raw }
    }
}

enum class CloudAvailability(val wire: String) {
    LOCAL_AVAILABLE("local_available"),
    CLOUD_ONLY("cloud_only"),
    OFFLINE_REFERENCED("offline_referenced"),
    UNAVAILABLE("unavailable");

    companion object {
        fun fromWire(raw: String?): CloudAvailability? = entries.firstOrNull { it.wire == raw }
    }
}

data class CandidateLocation(
    val latitude: Double,
    val longitude: Double,
    val altitude: Double? = null,
    val horizontalAccuracyM: Double? = null,
) {
    fun toJsonMap(): Map<String, Any?> = linkedMapOf<String, Any?>(
        "latitude" to latitude,
        "longitude" to longitude,
    ).apply {
        altitude?.let { put("altitude", it) }
        horizontalAccuracyM?.let { put("horizontal_accuracy_m", it) }
    }

    companion object {
        fun fromJson(raw: Any?): CandidateLocation? {
            val map = asJsonMap(raw) ?: return null
            return CandidateLocation(
                latitude = asJsonDouble(map["latitude"]) ?: return null,
                longitude = asJsonDouble(map["longitude"]) ?: return null,
                altitude = if (map.containsKey("altitude") && map["altitude"] != null) {
                    asJsonDouble(map["altitude"]) ?: return null
                } else {
                    null
                },
                horizontalAccuracyM = if (map.containsKey("horizontal_accuracy_m") && map["horizontal_accuracy_m"] != null) {
                    asJsonDouble(map["horizontal_accuracy_m"]) ?: return null
                } else {
                    null
                },
            )
        }
    }
}

data class FolderPhotoCandidate(
    val candidateId: String,
    val itemId: String,
    val relativePath: String,
    val mediaType: String = "photo",
    val originSignal: FolderOriginSignal = FolderOriginSignal.NONE,
    val hidden: Boolean = false,
    val screenshot: Boolean = false,
    val edited: Boolean = false,
    val favorite: Boolean = false,
    val burstIdentifier: String? = null,
    val representsBurst: Boolean = false,
    val burstSelection: Long? = null,
    val captureTime: CaptureTimeEvidence = CaptureTimeEvidence.Missing,
    val fileModifiedAt: String? = null,
    val location: CandidateLocation? = null,
    val rating: RatedValue? = null,
    val caption: TextFieldWithProvenance? = null,
    val keywords: List<TextFieldWithProvenance> = emptyList(),
    val label: TextFieldWithProvenance? = null,
    val cameraMake: String? = null,
    val cameraModel: String? = null,
    val albumIds: List<String> = emptyList(),
    val sidecar: SidecarPairingState = SidecarPairingState.NONE,
    val availability: CloudAvailability = CloudAvailability.LOCAL_AVAILABLE,
    val fileBytes: Long? = null,
    val width: Int? = null,
    val height: Int? = null,
    val revision: String? = null,
    val senderOriginalSha256: String? = null,
) {
    fun validate() {
        requireNonEmpty(candidateId, "candidate_id")
        requireNonEmpty(itemId, "item_id")
        requireNonEmpty(relativePath, "relative_path")
        requireNonEmpty(mediaType, "media_type")
        rating?.let { r ->
            if (!r.value.isFinite()) throw PhotoContractException("rating.value must be finite")
        }
        location?.let { loc ->
            if (!loc.latitude.isFinite() || !loc.longitude.isFinite() ||
                loc.latitude < -90.0 || loc.latitude > 90.0 ||
                loc.longitude < -180.0 || loc.longitude > 180.0
            ) {
                throw PhotoContractException("location coordinates must be finite and within WGS84 bounds")
            }
        }
        senderOriginalSha256?.let { requireSha256(it, "sender_original_sha256") }
    }

    fun toJsonMap(): Map<String, Any?> = linkedMapOf<String, Any?>(
        "candidate_id" to candidateId,
        "item_id" to itemId,
        "relative_path" to relativePath,
        "media_type" to mediaType,
        "origin_signal" to originSignal.wire,
        "hidden" to hidden,
        "screenshot" to screenshot,
        "edited" to edited,
        "favorite" to favorite,
        "represents_burst" to representsBurst,
        "capture_time" to captureTime.toJsonMap(),
        "sidecar" to sidecar.wire,
        "availability" to availability.wire,
    ).apply {
        burstIdentifier?.let { put("burst_identifier", it) }
        burstSelection?.let { put("burst_selection", it) }
        fileModifiedAt?.let { put("file_modified_at", it) }
        location?.let { put("location", it.toJsonMap()) }
        rating?.let { put("rating", it.toJsonMap()) }
        caption?.let { put("caption", it.toJsonMap()) }
        if (keywords.isNotEmpty()) put("keywords", keywords.map { it.toJsonMap() })
        label?.let { put("label", it.toJsonMap()) }
        cameraMake?.let { put("camera_make", it) }
        cameraModel?.let { put("camera_model", it) }
        if (albumIds.isNotEmpty()) put("album_ids", albumIds)
        fileBytes?.let { put("file_bytes", it) }
        width?.let { put("width", it) }
        height?.let { put("height", it) }
        revision?.let { put("revision", it) }
        senderOriginalSha256?.let { put("sender_original_sha256", it) }
    }

    companion object {
        fun fromJson(raw: Any?): FolderPhotoCandidate? {
            val map = asJsonMap(raw) ?: return null
            val keywords = (asJsonList(map["keywords"]) ?: emptyList<Any?>()).map { entry ->
                TextFieldWithProvenance.fromJson(entry) ?: return null
            }
            val albumIds = (asJsonList(map["album_ids"]) ?: emptyList<Any?>()).map { entry ->
                asJsonString(entry) ?: return null
            }
            return FolderPhotoCandidate(
                candidateId = asJsonString(map["candidate_id"]) ?: return null,
                itemId = asJsonString(map["item_id"]) ?: return null,
                relativePath = asJsonString(map["relative_path"]) ?: return null,
                mediaType = asJsonString(map["media_type"]) ?: "photo",
                originSignal = map["origin_signal"]?.let { FolderOriginSignal.fromWire(asJsonString(it)) ?: return null }
                    ?: FolderOriginSignal.NONE,
                hidden = asJsonBoolean(map["hidden"]) ?: false,
                screenshot = asJsonBoolean(map["screenshot"]) ?: false,
                edited = asJsonBoolean(map["edited"]) ?: false,
                favorite = asJsonBoolean(map["favorite"]) ?: false,
                burstIdentifier = asJsonString(map["burst_identifier"]),
                representsBurst = asJsonBoolean(map["represents_burst"]) ?: false,
                burstSelection = map["burst_selection"]?.let { asJsonLong(it) ?: return null },
                captureTime = if (map.containsKey("capture_time")) {
                    CaptureTimeEvidence.fromJson(map["capture_time"]) ?: return null
                } else {
                    CaptureTimeEvidence.Missing
                },
                fileModifiedAt = asJsonString(map["file_modified_at"]),
                location = map["location"]?.let { CandidateLocation.fromJson(it) ?: return null },
                rating = map["rating"]?.let { RatedValue.fromJson(it) ?: return null },
                caption = map["caption"]?.let { TextFieldWithProvenance.fromJson(it) ?: return null },
                keywords = keywords,
                label = map["label"]?.let { TextFieldWithProvenance.fromJson(it) ?: return null },
                cameraMake = asJsonString(map["camera_make"]),
                cameraModel = asJsonString(map["camera_model"]),
                albumIds = albumIds,
                sidecar = map["sidecar"]?.let { SidecarPairingState.fromWire(asJsonString(it)) ?: return null }
                    ?: SidecarPairingState.NONE,
                availability = map["availability"]?.let { CloudAvailability.fromWire(asJsonString(it)) ?: return null }
                    ?: CloudAvailability.LOCAL_AVAILABLE,
                fileBytes = map["file_bytes"]?.let { asJsonLong(it) ?: return null },
                width = map["width"]?.let { asJsonInt(it) ?: return null },
                height = map["height"]?.let { asJsonInt(it) ?: return null },
                revision = asJsonString(map["revision"]),
                senderOriginalSha256 = asJsonString(map["sender_original_sha256"]),
            )
        }
    }
}

enum class PhotoDeliveryMode(val wire: String) {
    PREVIEW_512("preview_512"),
    ORIGINAL("original");

    companion object {
        fun fromWire(raw: String?): PhotoDeliveryMode? = entries.firstOrNull { it.wire == raw }
    }
}

data class CollectionWantedItem(
    val candidateId: String,
    val submitterLocalId: String? = null,
    val cloudId: String? = null,
    val relativePath: String? = null,
    val wantedRevision: String,
    val selectionRevision: String,
    val deliveryMode: PhotoDeliveryMode,
    val maxEdge: Int? = null,
    val maxBytes: Long,
    val capturedAt: String? = null,
    val reasonKind: String,
    val canReportGone: Boolean = false,
    val leaseExpiresAt: String? = null,
) {
    fun validate() {
        requireNonEmpty(candidateId, "candidate_id")
        requireNonEmpty(wantedRevision, "wanted_revision")
        requireNonEmpty(selectionRevision, "selection_revision")
        if (reasonKind != "keep" && reasonKind != "others_face_check") {
            throw PhotoContractException("invalid reason_kind: $reasonKind")
        }
        when (deliveryMode) {
            PhotoDeliveryMode.PREVIEW_512 -> {
                if (maxBytes <= 0L || maxBytes > PREVIEW_512_MAX_BYTES) {
                    throw PhotoContractException("preview_512 max_bytes exceeds 2 MiB limit")
                }
            }
            PhotoDeliveryMode.ORIGINAL -> {
                if (maxBytes <= 0L || maxBytes > ORIGINAL_MAX_BYTES) {
                    throw PhotoContractException("original max_bytes exceeds 64 MiB limit")
                }
            }
        }
    }

    fun toJsonMap(): Map<String, Any?> = linkedMapOf<String, Any?>(
        "candidate_id" to candidateId,
        "wanted_revision" to wantedRevision,
        "selection_revision" to selectionRevision,
        "delivery_mode" to deliveryMode.wire,
        "max_bytes" to maxBytes,
        "reason_kind" to reasonKind,
        "can_report_gone" to canReportGone,
    ).apply {
        submitterLocalId?.let { put("submitter_local_id", it) }
        cloudId?.let { put("cloud_id", it) }
        relativePath?.let { put("relative_path", it) }
        maxEdge?.let { put("max_edge", it) }
        capturedAt?.let { put("captured_at", it) }
        leaseExpiresAt?.let { put("lease_expires_at", it) }
    }

    companion object {
        fun fromJson(raw: Any?): CollectionWantedItem? {
            val map = asJsonMap(raw) ?: return null
            return CollectionWantedItem(
                candidateId = asJsonString(map["candidate_id"]) ?: return null,
                submitterLocalId = asJsonString(map["submitter_local_id"]),
                cloudId = asJsonString(map["cloud_id"]),
                relativePath = asJsonString(map["relative_path"]),
                wantedRevision = asJsonString(map["wanted_revision"]) ?: return null,
                selectionRevision = asJsonString(map["selection_revision"]) ?: return null,
                deliveryMode = PhotoDeliveryMode.fromWire(asJsonString(map["delivery_mode"])) ?: return null,
                maxEdge = map["max_edge"]?.let { asJsonInt(it) ?: return null },
                maxBytes = asJsonLong(map["max_bytes"]) ?: return null,
                capturedAt = asJsonString(map["captured_at"]),
                reasonKind = asJsonString(map["reason_kind"]) ?: return null,
                canReportGone = asJsonBoolean(map["can_report_gone"]) ?: false,
                leaseExpiresAt = asJsonString(map["lease_expires_at"]),
            )
        }
    }
}

enum class WantedNonCopyStatus(val wire: String) {
    GONE("gone"),
    NOT_PRESENT("not_present"),
    CLOUD_WAITING("cloud_waiting"),
    ICLOUD_WAITING("icloud_waiting"),
    REVISION_CHANGED("revision_changed"),
    UNAVAILABLE("unavailable"),
    UNSUPPORTED_ORIGINAL("unsupported_original");

    fun canonical(): WantedNonCopyStatus =
        if (this == ICLOUD_WAITING) CLOUD_WAITING else this

    companion object {
        fun fromWire(raw: String?): WantedNonCopyStatus? = entries.firstOrNull { it.wire == raw }
    }
}

data class WantedNonCopyReport(
    val collection: PhotoCollectionRef,
    val candidateId: String,
    val submitterLocalId: String? = null,
    val wantedRevision: String,
    val status: WantedNonCopyStatus,
    val currentRevision: String? = null,
    val detail: String? = null,
) {
    fun validate() {
        collection.validate()
        requireNonEmpty(candidateId, "candidate_id")
        requireNonEmpty(wantedRevision, "wanted_revision")
    }

    fun toJsonMap(): Map<String, Any?> = linkedMapOf<String, Any?>(
        "collection" to collection.toJsonMap(),
        "candidate_id" to candidateId,
        "wanted_revision" to wantedRevision,
        "status" to status.wire,
    ).apply {
        submitterLocalId?.let { put("submitter_local_id", it) }
        currentRevision?.let { put("current_revision", it) }
        detail?.let { put("detail", it) }
    }

    companion object {
        fun fromJson(raw: Any?): WantedNonCopyReport? {
            val map = asJsonMap(raw) ?: return null
            return WantedNonCopyReport(
                collection = PhotoCollectionRef.fromJson(map["collection"]) ?: return null,
                candidateId = asJsonString(map["candidate_id"]) ?: return null,
                submitterLocalId = asJsonString(map["submitter_local_id"]),
                wantedRevision = asJsonString(map["wanted_revision"]) ?: return null,
                status = WantedNonCopyStatus.fromWire(asJsonString(map["status"])) ?: return null,
                currentRevision = asJsonString(map["current_revision"]),
                detail = asJsonString(map["detail"]),
            )
        }
    }
}

data class PhotoSegmentCoordinate(
    val day: String,
    val stream: String,
    val segment: String,
) {
    fun validate() {
        if (day.length != 8 || !day.all { it in '0'..'9' }) {
            throw PhotoContractException("day must be YYYYMMDD")
        }
        requireNonEmpty(stream, "stream")
        requireNonEmpty(segment, "segment")
    }

    fun toJsonMap(): Map<String, Any?> = linkedMapOf(
        "day" to day,
        "stream" to stream,
        "segment" to segment,
    )

    companion object {
        fun fromJson(raw: Any?): PhotoSegmentCoordinate? {
            val map = asJsonMap(raw) ?: return null
            return PhotoSegmentCoordinate(
                day = asJsonString(map["day"]) ?: return null,
                stream = asJsonString(map["stream"]) ?: return null,
                segment = asJsonString(map["segment"]) ?: return null,
            )
        }
    }
}

/**
 * Acknowledgment for a metadata-only activity upload.
 * Strictly enforces `ack_kind == "metadata_activity"` and `releases_pending_pixels == false`.
 */
data class MetadataAck(
    val ackKind: String = METADATA_ACK_KIND,
    val releasesPendingPixels: Boolean = false,
    val collection: PhotoCollectionRef,
    val segment: PhotoSegmentCoordinate,
    val eventsAccepted: Long,
    val pendingPixelsRemaining: Long,
) {
    fun validate() {
        if (ackKind != METADATA_ACK_KIND) {
            throw PhotoContractException("metadata ack_kind must be $METADATA_ACK_KIND, got $ackKind")
        }
        if (releasesPendingPixels) {
            throw PhotoContractException("metadata acknowledgment must never set releases_pending_pixels = true")
        }
        collection.validate()
        segment.validate()
    }

    fun toJsonMap(): Map<String, Any?> = linkedMapOf(
        "ack_kind" to ackKind,
        "releases_pending_pixels" to releasesPendingPixels,
        "collection" to collection.toJsonMap(),
        "segment" to segment.toJsonMap(),
        "events_accepted" to eventsAccepted,
        "pending_pixels_remaining" to pendingPixelsRemaining,
    )

    companion object {
        fun fromJson(raw: Any?): MetadataAck? {
            val map = asJsonMap(raw) ?: return null
            val kind = asJsonString(map["ack_kind"]) ?: return null
            val releases = asJsonBoolean(map["releases_pending_pixels"]) ?: return null
            if (kind != METADATA_ACK_KIND || releases) return null
            val ack = MetadataAck(
                ackKind = kind,
                releasesPendingPixels = false,
                collection = PhotoCollectionRef.fromJson(map["collection"]) ?: return null,
                segment = PhotoSegmentCoordinate.fromJson(map["segment"]) ?: return null,
                eventsAccepted = asJsonLong(map["events_accepted"]) ?: return null,
                pendingPixelsRemaining = asJsonLong(map["pending_pixels_remaining"]) ?: return null,
            )
            return runCatching { ack.validate(); ack }.getOrNull()
        }
    }
}

enum class PixelReceiptClientClass(val wire: String) {
    DELIVERED("delivered"),
    NOT_WANTED("not_wanted"),
    HOLD("hold"),
    ATTENTION("attention");

    companion object {
        fun fromWire(raw: String?): PixelReceiptClientClass? = entries.firstOrNull { it.wire == raw }
    }
}

/** Acknowledgment for a pixel copy upload, strictly distinct from [MetadataAck]. */
data class PixelReceiptAck(
    val ackKind: String = PIXEL_RECEIPT_ACK_KIND,
    val collection: PhotoCollectionRef,
    val candidateId: String,
    val wantedRevision: String,
    val rendition: RenditionIdentity,
    val receiptId: String? = null,
    val coordinate: PhotoSegmentCoordinate? = null,
    val digests: DigestEvidence? = null,
    val clientClass: PixelReceiptClientClass,
) {
    fun releasesPendingPixels(): Boolean =
        clientClass == PixelReceiptClientClass.DELIVERED || clientClass == PixelReceiptClientClass.NOT_WANTED

    fun validate() {
        if (ackKind != PIXEL_RECEIPT_ACK_KIND) {
            throw PhotoContractException("pixel receipt ack_kind must be $PIXEL_RECEIPT_ACK_KIND, got $ackKind")
        }
        collection.validate()
        requireNonEmpty(candidateId, "candidate_id")
        requireNonEmpty(wantedRevision, "wanted_revision")
        rendition.validate()
        coordinate?.validate()
        digests?.validate()
    }

    fun toJsonMap(): Map<String, Any?> = linkedMapOf<String, Any?>(
        "ack_kind" to ackKind,
        "collection" to collection.toJsonMap(),
        "candidate_id" to candidateId,
        "wanted_revision" to wantedRevision,
        "rendition" to rendition.toJsonMap(),
        "client_class" to clientClass.wire,
    ).apply {
        receiptId?.let { put("receipt_id", it) }
        coordinate?.let { put("coordinate", it.toJsonMap()) }
        digests?.let { put("digests", it.toJsonMap()) }
    }

    companion object {
        fun fromJson(raw: Any?): PixelReceiptAck? {
            val map = asJsonMap(raw) ?: return null
            val kind = asJsonString(map["ack_kind"]) ?: return null
            if (kind != PIXEL_RECEIPT_ACK_KIND) return null
            val ack = PixelReceiptAck(
                ackKind = kind,
                collection = PhotoCollectionRef.fromJson(map["collection"]) ?: return null,
                candidateId = asJsonString(map["candidate_id"]) ?: return null,
                wantedRevision = asJsonString(map["wanted_revision"]) ?: return null,
                rendition = RenditionIdentity.fromJson(map["rendition"]) ?: return null,
                receiptId = asJsonString(map["receipt_id"]),
                coordinate = map["coordinate"]?.let { PhotoSegmentCoordinate.fromJson(it) ?: return null },
                digests = map["digests"]?.let { DigestEvidence.fromJson(it) ?: return null },
                clientClass = PixelReceiptClientClass.fromWire(asJsonString(map["client_class"])) ?: return null,
            )
            return runCatching { ack.validate(); ack }.getOrNull()
        }
    }
}

enum class PhotoCollectionState(val wire: String) {
    ON("on"),
    SETTING_UP("setting_up"),
    NEEDS_ATTENTION("needs_attention"),
    OFF("off"),
    PAUSED("paused"),
    UNAVAILABLE("unavailable"),
    READY_TO_SET_UP("ready_to_set_up");

    companion object {
        fun fromWire(raw: String?): PhotoCollectionState? = entries.firstOrNull { it.wire == raw }
    }
}

data class PhotoCollectionCounts(
    val scannedTotal: Long = 0L,
    val selected: Long = 0L,
    val received: Long = 0L,
    val pendingAnalysis: Long = 0L,
    val inJournal: Long = 0L,
    val waitingOnDevice: Long = 0L,
    val waitingOnPhone: Long? = null,
    val available: Long = 0L,
    val leftOut: Long = 0L,
    val leftOutReasons: Map<String, Long> = emptyMap(),
    val undated: Long = 0L,
    val unavailable: Long = 0L,
    val selectedOriginals: Long = 0L,
    val movedToTrashByOwner: Long = 0L,
) {
    fun toJsonMap(): Map<String, Any?> = linkedMapOf<String, Any?>(
        "scanned_total" to scannedTotal,
        "selected" to selected,
        "received" to received,
        "pending_analysis" to pendingAnalysis,
        "in_journal" to inJournal,
        "waiting_on_device" to waitingOnDevice,
        "available" to available,
        "left_out" to leftOut,
        "left_out_reasons" to leftOutReasons,
        "undated" to undated,
        "unavailable" to unavailable,
        "selected_originals" to selectedOriginals,
        "moved_to_trash_by_owner" to movedToTrashByOwner,
    ).apply {
        waitingOnPhone?.let { put("waiting_on_phone", it) }
    }

    companion object {
        fun fromJson(raw: Any?): PhotoCollectionCounts? {
            val map = asJsonMap(raw) ?: return null
            val reasonsMap = LinkedHashMap<String, Long>()
            asJsonMap(map["left_out_reasons"])?.forEach { (k, v) ->
                val ks = asJsonString(k) ?: return null
                val vl = asJsonLong(v) ?: return null
                reasonsMap[ks] = vl
            }
            return PhotoCollectionCounts(
                scannedTotal = asJsonLong(map["scanned_total"]) ?: return null,
                selected = asJsonLong(map["selected"]) ?: return null,
                received = asJsonLong(map["received"]) ?: return null,
                pendingAnalysis = asJsonLong(map["pending_analysis"]) ?: return null,
                inJournal = asJsonLong(map["in_journal"]) ?: return null,
                waitingOnDevice = asJsonLong(map["waiting_on_device"]) ?: return null,
                waitingOnPhone = map["waiting_on_phone"]?.let { asJsonLong(it) ?: return null },
                available = asJsonLong(map["available"]) ?: return null,
                leftOut = asJsonLong(map["left_out"]) ?: return null,
                leftOutReasons = reasonsMap,
                undated = asJsonLong(map["undated"]) ?: return null,
                unavailable = asJsonLong(map["unavailable"]) ?: return null,
                selectedOriginals = asJsonLong(map["selected_originals"]) ?: return null,
                movedToTrashByOwner = asJsonLong(map["moved_to_trash_by_owner"]) ?: return null,
            )
        }
    }
}

data class CollectionRangeEstimate(
    val photos: Long = 0L,
    val days: Long = 0L,
    val segments: Long = 0L,
    val thoughts: Long = 0L,
    val deltaPhotos: Long = 0L,
    val deltaDays: Long = 0L,
    val deltaSegments: Long = 0L,
    val deltaThoughts: Long = 0L,
    val covered: Boolean = false,
    val earliestDate: String? = null,
    val leftOut: Long = 0L,
    val leftOutReasons: Map<String, Long> = emptyMap(),
) {
    fun toJsonMap(): Map<String, Any?> = linkedMapOf<String, Any?>(
        "photos" to photos,
        "days" to days,
        "segments" to segments,
        "thoughts" to thoughts,
        "delta_photos" to deltaPhotos,
        "delta_days" to deltaDays,
        "delta_segments" to deltaSegments,
        "delta_thoughts" to deltaThoughts,
        "covered" to covered,
        "left_out" to leftOut,
        "left_out_reasons" to leftOutReasons,
    ).apply {
        earliestDate?.let { put("earliest_date", it) }
    }

    companion object {
        fun fromJson(raw: Any?): CollectionRangeEstimate? {
            val map = asJsonMap(raw) ?: return null
            val reasonsMap = LinkedHashMap<String, Long>()
            asJsonMap(map["left_out_reasons"])?.forEach { (k, v) ->
                val ks = asJsonString(k) ?: return null
                val vl = asJsonLong(v) ?: return null
                reasonsMap[ks] = vl
            }
            return CollectionRangeEstimate(
                photos = asJsonLong(map["photos"]) ?: return null,
                days = asJsonLong(map["days"]) ?: return null,
                segments = asJsonLong(map["segments"]) ?: return null,
                thoughts = asJsonLong(map["thoughts"]) ?: return null,
                deltaPhotos = asJsonLong(map["delta_photos"]) ?: return null,
                deltaDays = asJsonLong(map["delta_days"]) ?: return null,
                deltaSegments = asJsonLong(map["delta_segments"]) ?: return null,
                deltaThoughts = asJsonLong(map["delta_thoughts"]) ?: return null,
                covered = asJsonBoolean(map["covered"]) ?: return null,
                earliestDate = asJsonString(map["earliest_date"]),
                leftOut = asJsonLong(map["left_out"]) ?: return null,
                leftOutReasons = reasonsMap,
            )
        }
    }
}

data class CollectionAttention(
    val code: String,
    val detail: String? = null,
) {
    fun toJsonMap(): Map<String, Any?> = linkedMapOf<String, Any?>(
        "code" to code,
    ).apply {
        detail?.let { put("detail", it) }
    }

    companion object {
        fun fromJson(raw: Any?): CollectionAttention? {
            val map = asJsonMap(raw) ?: return null
            return CollectionAttention(
                code = asJsonString(map["code"]) ?: return null,
                detail = asJsonString(map["detail"]),
            )
        }
    }
}

data class PerDeviceAttention(
    val cid: String,
    val name: String,
    val deviceKind: String,
    val connected: Boolean,
    val accessState: String,
    val waitingOnDevice: Long,
    val attentionCode: String? = null,
) {
    fun toJsonMap(): Map<String, Any?> = linkedMapOf<String, Any?>(
        "cid" to cid,
        "name" to name,
        "device_kind" to deviceKind,
        "connected" to connected,
        "access_state" to accessState,
        "waiting_on_device" to waitingOnDevice,
    ).apply {
        attentionCode?.let { put("attention_code", it) }
    }

    companion object {
        fun fromJson(raw: Any?): PerDeviceAttention? {
            val map = asJsonMap(raw) ?: return null
            return PerDeviceAttention(
                cid = asJsonString(map["cid"]) ?: return null,
                name = asJsonString(map["name"]) ?: return null,
                deviceKind = asJsonString(map["device_kind"]) ?: return null,
                connected = asJsonBoolean(map["connected"]) ?: return null,
                accessState = asJsonString(map["access_state"]) ?: return null,
                waitingOnDevice = asJsonLong(map["waiting_on_device"]) ?: return null,
                attentionCode = asJsonString(map["attention_code"]),
            )
        }
    }
}

enum class FolderPhotoUpgradeState(val wire: String) {
    NOT_APPLICABLE("not_applicable"),
    LEGACY_INLINE_ONLY("legacy_inline_only"),
    PENDING_CHOICE("pending_choice"),
    SHARED_PHOTO_PATH_ACTIVE("shared_photo_path_active");

    companion object {
        fun fromWire(raw: String?): FolderPhotoUpgradeState? = entries.firstOrNull { it.wire == raw }
    }
}

data class RecognizedExportHint(
    val kind: String,
    val marker: String,
    val note: String,
) {
    fun toJsonMap(): Map<String, Any?> = linkedMapOf(
        "kind" to kind,
        "marker" to marker,
        "note" to note,
    )

    companion object {
        fun fromJson(raw: Any?): RecognizedExportHint? {
            val map = asJsonMap(raw) ?: return null
            return RecognizedExportHint(
                kind = asJsonString(map["kind"]) ?: return null,
                marker = asJsonString(map["marker"]) ?: return null,
                note = asJsonString(map["note"]) ?: return null,
            )
        }
    }
}

data class PhotoCollectionStatus(
    val contractVersion: Int,
    val collection: PhotoCollectionRef,
    val displayName: String,
    val state: PhotoCollectionState,
    val substate: String,
    val interpretation: FolderInterpretation? = null,
    val keepOriginals: Boolean,
    val selectionRevision: String? = null,
    val attention: CollectionAttention? = null,
    val deviceAttention: List<PerDeviceAttention> = emptyList(),
    val counts: PhotoCollectionCounts,
    val historyEstimates: Map<String, CollectionRangeEstimate> = emptyMap(),
    val upgradeState: FolderPhotoUpgradeState = FolderPhotoUpgradeState.NOT_APPLICABLE,
    val recognizedExport: RecognizedExportHint? = null,
) {
    fun hasChosenRange(): Boolean {
        if (historyEstimates.values.any { it.covered }) return true
        if (substate == "choose" || substate == "never_set_up") return false
        return state == PhotoCollectionState.ON || state == PhotoCollectionState.PAUSED
    }

    /**
     * Whether the journal has opted into historical photo selection wider than `"none"`.
     * Matches `solstone-linux`'s canonical `is_photo_history_opted_in`:
     * - `"none".covered == true` -> `false` (including Day-31 when both `"none"` and `"30d"` are covered)
     * - any historical preset (`"30d"`, `"6m"`, `"1y"`, `"all"`) covered -> `true`
     * - narrow custom range (`SHARED_PHOTO_PATH_ACTIVE` and `"none".covered == false`) -> `true`
     */
    fun isPhotoHistoryOptedIn(): Boolean {
        if (historyEstimates["none"]?.covered == true) return false
        if (listOf("30d", "6m", "1y", "all").any { historyEstimates[it]?.covered == true }) return true
        return upgradeState == FolderPhotoUpgradeState.SHARED_PHOTO_PATH_ACTIVE &&
            historyEstimates["none"]?.covered == false
    }

    fun validate() {
        if (contractVersion != PHOTO_COLLECTION_CONTRACT_VERSION) {
            throw PhotoContractException("unsupported contract_version: $contractVersion")
        }
        collection.validate()
        requireNonEmpty(displayName, "display_name")
        requireNonEmpty(substate, "substate")
    }

    fun toJsonMap(): Map<String, Any?> = linkedMapOf<String, Any?>(
        "contract_version" to contractVersion,
        "collection" to collection.toJsonMap(),
        "display_name" to displayName,
        "state" to state.wire,
        "substate" to substate,
        "keep_originals" to keepOriginals,
        "device_attention" to deviceAttention.map { it.toJsonMap() },
        "counts" to counts.toJsonMap(),
        "history_estimates" to historyEstimates.mapValues { it.value.toJsonMap() },
        "upgrade_state" to upgradeState.wire,
    ).apply {
        interpretation?.let { put("interpretation", it.wire) }
        selectionRevision?.let { put("selection_revision", it) }
        attention?.let { put("attention", it.toJsonMap()) }
        recognizedExport?.let { put("recognized_export", it.toJsonMap()) }
    }

    companion object {
        fun fromJson(raw: Any?): PhotoCollectionStatus? {
            val map = asJsonMap(raw) ?: return null
            val devAtt = (asJsonList(map["device_attention"]) ?: emptyList<Any?>()).map { entry ->
                PerDeviceAttention.fromJson(entry) ?: return null
            }
            val hist = LinkedHashMap<String, CollectionRangeEstimate>()
            asJsonMap(map["history_estimates"])?.forEach { (k, v) ->
                val ks = asJsonString(k) ?: return null
                val est = CollectionRangeEstimate.fromJson(v) ?: return null
                hist[ks] = est
            }
            val status = PhotoCollectionStatus(
                contractVersion = asJsonInt(map["contract_version"]) ?: return null,
                collection = PhotoCollectionRef.fromJson(map["collection"]) ?: return null,
                displayName = asJsonString(map["display_name"]) ?: return null,
                state = PhotoCollectionState.fromWire(asJsonString(map["state"])) ?: return null,
                substate = asJsonString(map["substate"]) ?: return null,
                interpretation = map["interpretation"]?.let { FolderInterpretation.fromWire(asJsonString(it)) ?: return null },
                keepOriginals = asJsonBoolean(map["keep_originals"]) ?: return null,
                selectionRevision = asJsonString(map["selection_revision"]),
                attention = map["attention"]?.let { CollectionAttention.fromJson(it) ?: return null },
                deviceAttention = devAtt,
                counts = PhotoCollectionCounts.fromJson(map["counts"]) ?: return null,
                historyEstimates = hist,
                upgradeState = map["upgrade_state"]?.let { FolderPhotoUpgradeState.fromWire(asJsonString(it)) ?: return null }
                    ?: FolderPhotoUpgradeState.NOT_APPLICABLE,
                recognizedExport = map["recognized_export"]?.let { RecognizedExportHint.fromJson(it) ?: return null },
            )
            return runCatching { status.validate(); status }.getOrNull()
        }
    }
}

data class CompatibilityMatrixRow(
    val id: String,
    val clientVersion: String,
    val journalVersion: String,
    val collectionKind: PhotoCollectionKind,
    val advertisedCapabilities: List<String> = emptyList(),
    val expectedBehavior: String,
    val degradesSafely: Boolean,
) {
    fun toJsonMap(): Map<String, Any?> = linkedMapOf(
        "id" to id,
        "client_version" to clientVersion,
        "journal_version" to journalVersion,
        "collection_kind" to collectionKind.wire,
        "advertised_capabilities" to advertisedCapabilities,
        "expected_behavior" to expectedBehavior,
        "degrades_safely" to degradesSafely,
    )

    companion object {
        fun fromJson(raw: Any?): CompatibilityMatrixRow? {
            val map = asJsonMap(raw) ?: return null
            val caps = (asJsonList(map["advertised_capabilities"]) ?: emptyList<Any?>()).map { entry ->
                asJsonString(entry) ?: return null
            }
            return CompatibilityMatrixRow(
                id = asJsonString(map["id"]) ?: return null,
                clientVersion = asJsonString(map["client_version"]) ?: return null,
                journalVersion = asJsonString(map["journal_version"]) ?: return null,
                collectionKind = PhotoCollectionKind.fromWire(asJsonString(map["collection_kind"])) ?: return null,
                advertisedCapabilities = caps,
                expectedBehavior = asJsonString(map["expected_behavior"]) ?: return null,
                degradesSafely = asJsonBoolean(map["degrades_safely"]) ?: return null,
            )
        }
    }
}

sealed class RangeSpec {
    abstract fun toJsonValue(): Any

    data class Preset(val value: String) : RangeSpec() {
        override fun toJsonValue(): Any = value
    }

    data class Custom(val since: String, val until: String? = null) : RangeSpec() {
        override fun toJsonValue(): Any = linkedMapOf<String, Any?>("since" to since).apply {
            until?.let { put("until", it) }
        }
    }

    companion object {
        fun none(): RangeSpec = Preset("none")
        fun days30(): RangeSpec = Preset("30d")
        fun months6(): RangeSpec = Preset("6m")
        fun year1(): RangeSpec = Preset("1y")
        fun all(): RangeSpec = Preset("all")
        fun sinceDay(yyyyMmDd: String): RangeSpec = Custom(since = yyyyMmDd)

        fun fromJson(raw: Any?): RangeSpec? {
            return when (raw) {
                is String -> Preset(raw)
                is Map<*, *> -> Custom(
                    since = asJsonString(raw["since"]) ?: return null,
                    until = asJsonString(raw["until"]),
                )
                else -> null
            }
        }
    }
}

// ── Folder photo device route envelopes (/app/devices/ingest/folder/photos/*) ──

data class FolderPhotoScanStartRequest(
    val folderId: String,
    val scanId: String? = null,
    val activate: Boolean = true,
    val displayName: String? = null,
    val deviceName: String? = null,
    val deviceKind: String? = null,
    val accessState: String? = null,
    val totalItems: Long = 0L,
    val interpretation: FolderInterpretation? = null,
    val keepOriginals: Boolean? = null,
    val facet: String? = null,
    val recognizedExport: RecognizedExportHint? = null,
) {
    fun toJsonMap(): Map<String, Any?> = linkedMapOf<String, Any?>(
        "folder_id" to folderId,
        "activate" to activate,
        "total_items" to totalItems,
    ).apply {
        scanId?.let { put("scan_id", it) }
        displayName?.let { put("display_name", it) }
        deviceName?.let { put("device_name", it) }
        deviceKind?.let { put("device_kind", it) }
        accessState?.let { put("access_state", it) }
        interpretation?.let { put("interpretation", it.wire) }
        keepOriginals?.let { put("keep_originals", it) }
        facet?.let { put("facet", it) }
        recognizedExport?.let { put("recognized_export", it.toJsonMap()) }
    }
}

data class FolderPhotoScanStartResponse(
    val ok: Boolean,
    val collection: PhotoCollectionRef,
) {
    companion object {
        fun fromJson(raw: Any?): FolderPhotoScanStartResponse? {
            val map = asJsonMap(raw) ?: return null
            return FolderPhotoScanStartResponse(
                ok = asJsonBoolean(map["ok"]) ?: return null,
                collection = PhotoCollectionRef.fromJson(map["collection"]) ?: return null,
            )
        }
    }
}

data class FolderPhotoScanBatchRequest(
    val folderId: String,
    val scanId: String? = null,
    val batchIndex: Int,
    val candidates: List<FolderPhotoCandidate>,
    val itemsChecked: Long,
) {
    fun toJsonMap(): Map<String, Any?> = linkedMapOf<String, Any?>(
        "folder_id" to folderId,
        "batch_index" to batchIndex,
        "candidates" to candidates.map { it.toJsonMap() },
        "items_checked" to itemsChecked,
    ).apply {
        scanId?.let { put("scan_id", it) }
    }
}

data class FolderPhotoScanBatchResponse(
    val ok: Boolean,
    val accepted: Long,
) {
    companion object {
        fun fromJson(raw: Any?): FolderPhotoScanBatchResponse? {
            val map = asJsonMap(raw) ?: return null
            return FolderPhotoScanBatchResponse(
                ok = asJsonBoolean(map["ok"]) ?: return null,
                accepted = asJsonLong(map["accepted"]) ?: return null,
            )
        }
    }
}

data class FolderPhotoScanFinishRequest(
    val folderId: String,
    val scanId: String? = null,
    val itemsChecked: Long,
    val earliestItemAt: String? = null,
    val accessState: String? = null,
    val waitingCount: Long = 0L,
    val recognizedExport: RecognizedExportHint? = null,
) {
    fun toJsonMap(): Map<String, Any?> = linkedMapOf<String, Any?>(
        "folder_id" to folderId,
        "items_checked" to itemsChecked,
        "waiting_count" to waitingCount,
    ).apply {
        scanId?.let { put("scan_id", it) }
        earliestItemAt?.let { put("earliest_item_at", it) }
        accessState?.let { put("access_state", it) }
        recognizedExport?.let { put("recognized_export", it.toJsonMap()) }
    }
}

data class FolderPhotoScanFinishResponse(
    val ok: Boolean,
    val selectionRevision: String,
    val status: PhotoCollectionStatus,
) {
    companion object {
        fun fromJson(raw: Any?): FolderPhotoScanFinishResponse? {
            val map = asJsonMap(raw) ?: return null
            return FolderPhotoScanFinishResponse(
                ok = asJsonBoolean(map["ok"]) ?: return null,
                selectionRevision = asJsonString(map["selection_revision"]) ?: return null,
                status = PhotoCollectionStatus.fromJson(map["status"]) ?: return null,
            )
        }
    }
}

data class FolderPhotoScanChangesRequest(
    val folderId: String,
    val addedOrUpdated: List<FolderPhotoCandidate> = emptyList(),
    val removedIds: List<String> = emptyList(),
    val completeListing: Boolean,
    val accessState: String? = null,
    val waitingCount: Long = 0L,
    val recognizedExport: RecognizedExportHint? = null,
) {
    fun toJsonMap(): Map<String, Any?> = linkedMapOf<String, Any?>(
        "folder_id" to folderId,
        "added_or_updated" to addedOrUpdated.map { it.toJsonMap() },
        "removed_ids" to removedIds,
        "complete_listing" to completeListing,
        "waiting_count" to waitingCount,
    ).apply {
        accessState?.let { put("access_state", it) }
        recognizedExport?.let { put("recognized_export", it.toJsonMap()) }
    }
}

data class FolderPhotoScanChangesResponse(
    val ok: Boolean,
    val selectionRevision: String,
    val status: PhotoCollectionStatus,
) {
    companion object {
        fun fromJson(raw: Any?): FolderPhotoScanChangesResponse? {
            val map = asJsonMap(raw) ?: return null
            return FolderPhotoScanChangesResponse(
                ok = asJsonBoolean(map["ok"]) ?: return null,
                selectionRevision = asJsonString(map["selection_revision"]) ?: return null,
                status = PhotoCollectionStatus.fromJson(map["status"]) ?: return null,
            )
        }
    }
}

data class FolderPhotoStatusRequest(
    val folderId: String,
    val displayName: String? = null,
    val deviceName: String? = null,
    val deviceKind: String? = null,
    val accessState: String,
    val attentionCode: String? = null,
    val attentionDetail: String? = null,
    val waitingCount: Long = 0L,
    val scanPaused: Boolean = false,
    val sourceEnabled: Boolean = true,
    val recognizedExport: RecognizedExportHint? = null,
) {
    fun toJsonMap(): Map<String, Any?> = linkedMapOf<String, Any?>(
        "folder_id" to folderId,
        "access_state" to accessState,
        "waiting_count" to waitingCount,
        "scan_paused" to scanPaused,
        "source_enabled" to sourceEnabled,
    ).apply {
        displayName?.let { put("display_name", it) }
        deviceName?.let { put("device_name", it) }
        deviceKind?.let { put("device_kind", it) }
        attentionCode?.let { put("attention_code", it) }
        attentionDetail?.let { put("attention_detail", it) }
        recognizedExport?.let { put("recognized_export", it.toJsonMap()) }
    }
}

/** Minimal read-only status probe (`source_enabled: false`) that never creates a collection or mutates settings. */
data class FolderPhotoStatusProbeRequest(
    val folderId: String,
) {
    fun toJsonMap(): Map<String, Any?> = linkedMapOf<String, Any?>(
        "folder_id" to folderId,
        "source_enabled" to false,
    )
}

data class FolderPhotoStatusResponse(
    val ok: Boolean,
    val status: PhotoCollectionStatus,
) {
    companion object {
        fun fromJson(raw: Any?): FolderPhotoStatusResponse? {
            val map = asJsonMap(raw) ?: return null
            return FolderPhotoStatusResponse(
                ok = asJsonBoolean(map["ok"]) ?: return null,
                status = PhotoCollectionStatus.fromJson(map["status"]) ?: return null,
            )
        }
    }
}

data class FolderPhotoConfigureRequest(
    val folderId: String,
    val displayName: String? = null,
    val interpretation: FolderInterpretation? = null,
    val keepOriginals: Boolean? = null,
    val initialRange: RangeSpec? = null,
    val range: RangeSpec? = null,
    val widenRange: RangeSpec? = null,
    val paused: Boolean? = null,
    val turnOff: Boolean = false,
    val keepCandidateIds: List<String> = emptyList(),
    val dropCandidateIds: List<String> = emptyList(),
    val facet: String? = null,
    val clearFacet: Boolean = false,
) {
    fun toJsonMap(): Map<String, Any?> = linkedMapOf<String, Any?>(
        "folder_id" to folderId,
    ).apply {
        displayName?.let { put("display_name", it) }
        interpretation?.let { put("interpretation", it.wire) }
        keepOriginals?.let { put("keep_originals", it) }
        initialRange?.let { put("initial_range", it.toJsonValue()) }
        range?.let { put("range", it.toJsonValue()) }
        widenRange?.let { put("widen_range", it.toJsonValue()) }
        paused?.let { put("paused", it) }
        if (turnOff) put("turn_off", true)
        if (keepCandidateIds.isNotEmpty()) put("keep_candidate_ids", keepCandidateIds)
        if (dropCandidateIds.isNotEmpty()) put("drop_candidate_ids", dropCandidateIds)
        if (facet != null) {
            put("facet", facet)
        } else if (clearFacet) {
            put("facet", null)
        }
    }
}

data class FolderPhotoWantedResponse(
    val collection: PhotoCollectionRef,
    val selectionRevision: String? = null,
    val backpressured: Boolean = false,
    val paused: Boolean = false,
    val range: RangeSpec? = null,
    val remaining: Long = 0L,
    val wanted: List<CollectionWantedItem> = emptyList(),
) {
    companion object {
        fun fromJson(raw: Any?): FolderPhotoWantedResponse? {
            val map = asJsonMap(raw) ?: return null
            val items = (asJsonList(map["wanted"]) ?: emptyList<Any?>()).map { entry ->
                CollectionWantedItem.fromJson(entry) ?: return null
            }
            return FolderPhotoWantedResponse(
                collection = PhotoCollectionRef.fromJson(map["collection"]) ?: return null,
                selectionRevision = asJsonString(map["selection_revision"]),
                backpressured = asJsonBoolean(map["backpressured"]) ?: false,
                paused = asJsonBoolean(map["paused"]) ?: false,
                range = map["range"]?.let { RangeSpec.fromJson(it) },
                remaining = asJsonLong(map["remaining"]) ?: 0L,
                wanted = items,
            )
        }
    }
}

data class FolderPhotoNonCopyResponse(
    val ok: Boolean,
    val status: String,
    val candidateId: String,
    val wantedRevision: String,
) {
    companion object {
        fun fromJson(raw: Any?): FolderPhotoNonCopyResponse? {
            val map = asJsonMap(raw) ?: return null
            return FolderPhotoNonCopyResponse(
                ok = asJsonBoolean(map["ok"]) ?: return null,
                status = asJsonString(map["status"]) ?: return null,
                candidateId = asJsonString(map["candidate_id"]) ?: return null,
                wantedRevision = asJsonString(map["wanted_revision"]) ?: return null,
            )
        }
    }
}

data class MetaPhotoUpload(
    val v: Int = META_PHOTO_VERSION,
    val assetId: String,
    val cloudId: String? = null,
    val collection: PhotoCollectionRef,
    val wantedRevision: String,
    val deliveryMode: PhotoDeliveryMode,
    val renditionKind: RenditionKind,
    val senderOriginalSha256: String? = null,
    val submitterLocalId: String? = null,
    val rendition: RenditionIdentity? = null,
) {
    fun validate() {
        if (v != META_PHOTO_VERSION) {
            throw PhotoContractException("meta.photo.v must be $META_PHOTO_VERSION, got $v")
        }
        requireNonEmpty(assetId, "asset_id")
        collection.validate()
        requireNonEmpty(wantedRevision, "wanted_revision")
        senderOriginalSha256?.let { requireSha256(it, "sender_original_sha256") }
        rendition?.validate()
    }

    fun toJsonMap(): Map<String, Any?> = linkedMapOf<String, Any?>(
        "v" to v,
        "asset_id" to assetId,
        "collection" to collection.toJsonMap(),
        "wanted_revision" to wantedRevision,
        "delivery_mode" to deliveryMode.wire,
        "rendition_kind" to renditionKind.wire,
    ).apply {
        cloudId?.let { put("cloud_id", it) }
        senderOriginalSha256?.let { put("sender_original_sha256", it) }
        submitterLocalId?.let { put("submitter_local_id", it) }
        rendition?.let { put("rendition", it.toJsonMap()) }
    }
}
