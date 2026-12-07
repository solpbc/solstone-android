// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.pl

/**
 * Whether the paired journal has tiles on, read from `GET /api/system/status`.
 *
 * Absent and `null` mean different things and stay distinct:
 * - no `tiles` capability, or no `tiles_pins_rev` field: [Off]. A journal built without tiles
 *   advertises neither, and the app shows no tile cards at all.
 * - `tiles_pins_rev: null`: [Unreadable]. Tiles are on but the journal could not read its
 *   registry, so the app keeps the last list it had.
 * - a revision string: [On].
 * - the journal could not be read at all: [Unknown]. The app keeps the last list, quieter.
 * - the tiles routes refused this device: [Unavailable]. Not now; the pairing is untouched.
 */
sealed interface TilesAvailability {
    data object Off : TilesAvailability
    data object Unreadable : TilesAvailability
    data class On(val revision: String) : TilesAvailability
    data object Unknown : TilesAvailability
    data object Unavailable : TilesAvailability
}

/** The tiles half of one status read. [dashboardLockRevision] is passed through untouched. */
data class TilesStatus(
    val availability: TilesAvailability,
    val dashboardLockRevision: String? = null,
)

object TilesApi {
    const val CAPABILITY = "tiles"
    const val STATUS_REVISION_FIELD = "tiles_pins_rev"
    const val STATUS_LOCK_REVISION_FIELD = "dashboard_lock_revision"
    const val PINS_PATH = "/app/tiles/api/pins"
    const val REGISTRY_CORRUPT = "registry_corrupt"

    /** The pin list carries metadata only; 256 KiB is far above 128 tiles' worth. */
    const val MAX_PINS_BYTES = 256 * 1024

    /** Icons above this are never fetched or drawn; the card falls back to a letter. */
    const val MAX_ICON_BYTES = 256 * 1024

    /** Icons wider or taller than this are never decoded. */
    const val MAX_ICON_PX = 1024

    private val TILE_ID = Regex("^tl_[0-9a-f]{24}$")
    private val CID = Regex("^b[a-z2-7]{20,120}$")

    fun isTileId(value: String?): Boolean = value != null && TILE_ID.matches(value)
    fun isCid(value: String?): Boolean = value != null && CID.matches(value)

    fun blobPath(cid: String): String {
        require(isCid(cid)) { "invalid cid" }
        return "/app/tiles/api/blobs/$cid"
    }

    fun pinPath(tileId: String): String {
        require(isTileId(tileId)) { "invalid tile id" }
        return "/app/tiles/api/tiles/$tileId/pin"
    }

    /** `PUT .../pin` body. */
    fun pinBody(pinned: Boolean): ByteArray = toJson(mapOf("pinned" to pinned)).encodeToByteArray()

    fun etag(revision: String): String = "\"$revision\""

    /**
     * The SHA-256 digest a raw-codec CIDv1 names (`b` + lowercase base32 of `01 55 12 20` and 32 digest
     * bytes), or null when [cid] is not one.
     */
    fun rawCidDigest(cid: String): ByteArray? {
        if (!cid.startsWith("b")) return null
        val out = java.io.ByteArrayOutputStream(cid.length * 5 / 8)
        var buffer = 0L
        var bits = 0
        for (ch in cid.substring(1)) {
            val value = when (ch) {
                in 'a'..'z' -> ch - 'a'
                in '2'..'7' -> ch - '2' + 26
                else -> return null
            }
            buffer = (buffer shl 5) or value.toLong()
            bits += 5
            if (bits >= 8) {
                bits -= 8
                out.write(((buffer shr bits) and 0xFF).toInt())
                buffer = buffer and ((1L shl bits) - 1)
            }
        }
        val raw = out.toByteArray()
        val prefix = byteArrayOf(0x01, 0x55, 0x12, 0x20)
        if (raw.size != prefix.size + 32 || !raw.copyOfRange(0, prefix.size).contentEquals(prefix)) return null
        return raw.copyOfRange(prefix.size, raw.size)
    }

    /** Whether [bytes] are the blob [cid] names. An icon that fails this is not stored or drawn. */
    fun iconMatchesCid(cid: String, bytes: ByteArray): Boolean {
        val digest = rawCidDigest(cid) ?: return false
        return java.security.MessageDigest.getInstance("SHA-256").digest(bytes).contentEquals(digest)
    }
}

/**
 * Decodes the tiles fields of a status reply. A failed or unparseable read is [TilesAvailability.Unknown];
 * a valid read that leaves tiles out is [TilesAvailability.Off].
 */
fun parseTilesStatus(status: Int, body: String): TilesStatus {
    if (status == 403) return TilesStatus(TilesAvailability.Unavailable)
    if (status != 200) return TilesStatus(TilesAvailability.Unknown)
    val root = runCatching { parseJson(body) as? Map<*, *> }.getOrNull()
        ?: return TilesStatus(TilesAvailability.Unknown)
    val lock = if (root.containsKey(TilesApi.STATUS_LOCK_REVISION_FIELD)) {
        when (val raw = root[TilesApi.STATUS_LOCK_REVISION_FIELD]) {
            is String -> raw
            is Number -> raw.toString()
            else -> null
        }
    } else {
        null
    }
    if (!root.containsKey("capabilities")) return TilesStatus(TilesAvailability.Off, lock)
    val caps = root["capabilities"] as? List<*> ?: return TilesStatus(TilesAvailability.Unknown, lock)
    if (TilesApi.CAPABILITY !in caps) return TilesStatus(TilesAvailability.Off, lock)
    if (!root.containsKey(TilesApi.STATUS_REVISION_FIELD)) return TilesStatus(TilesAvailability.Off, lock)
    val availability = when (val raw = root[TilesApi.STATUS_REVISION_FIELD]) {
        is String -> if (raw.isNotBlank()) TilesAvailability.On(raw) else TilesAvailability.Unreadable
        else -> TilesAvailability.Unreadable
    }
    return TilesStatus(availability, lock)
}

data class TilePinIcon(
    val cid: String,
    val contentType: String,
    val sizes: String? = null,
    val purpose: String? = null,
)

/** Where a pinned tile came from. Drives the card's origin line. */
sealed interface TilePinOrigin {
    data class Agent(val label: String) : TilePinOrigin
    data object OwnerFile : TilePinOrigin
    data class Record(val uri: String, val handleHint: String?) : TilePinOrigin
    data object Other : TilePinOrigin
}

/** One pinned tile: package metadata only, never journal content. */
data class TilePin(
    val tileId: String,
    val manifestCid: String,
    val name: String,
    val shortName: String? = null,
    val themeColor: String? = null,
    val backgroundColor: String? = null,
    val icons: List<TilePinIcon> = emptyList(),
    val origin: TilePinOrigin = TilePinOrigin.Other,
    val pinnedAtMs: Long = 0L,
) {
    /** `short_name`, else `name`. */
    val title: String get() = shortName?.trim()?.takeIf { it.isNotEmpty() } ?: name.trim()
}

data class TilePinsSnapshot(val revision: String, val items: List<TilePin>)

object TilePins {
    /**
     * Parses `GET /app/tiles/api/pins`. A malformed envelope throws [IllegalArgumentException];
     * a malformed item is skipped rather than failing the list. Items keep the journal's order
     * (`pinned_at_ms`, then id).
     */
    fun parse(body: String): TilePinsSnapshot {
        val root = parseJson(body) as? Map<*, *> ?: throw IllegalArgumentException("pins body")
        val revision = root["pins_rev"] as? String ?: throw IllegalArgumentException("pins_rev")
        require(revision.isNotBlank()) { "pins_rev" }
        val items = root["items"] as? List<*> ?: throw IllegalArgumentException("items")
        val pins = items.mapNotNull { parseItem(it as? Map<*, *>) }
            .distinctBy { it.tileId }
            .sortedWith(compareBy<TilePin>({ it.pinnedAtMs }, { it.tileId }))
        return TilePinsSnapshot(revision, pins)
    }

    private fun parseItem(item: Map<*, *>?): TilePin? {
        item ?: return null
        val tileId = item["tile_id"] as? String
        val manifestCid = item["manifest_cid"] as? String
        val name = (item["name"] as? String)?.trim()
        if (!TilesApi.isTileId(tileId) || !TilesApi.isCid(manifestCid) || name.isNullOrEmpty()) return null
        val icons = (item["icons"] as? List<*>).orEmpty().mapNotNull { raw ->
            val icon = raw as? Map<*, *> ?: return@mapNotNull null
            val cid = icon["cid"] as? String
            val type = icon["content_type"] as? String
            if (!TilesApi.isCid(cid) || type.isNullOrBlank()) return@mapNotNull null
            TilePinIcon(cid!!, type, icon["sizes"] as? String, icon["purpose"] as? String)
        }
        val origin = parseOrigin(item["origin"])
        return TilePin(
            tileId = tileId!!,
            manifestCid = manifestCid!!,
            name = name,
            shortName = item["short_name"] as? String,
            themeColor = item["theme_color"] as? String,
            backgroundColor = item["background_color"] as? String,
            icons = icons,
            origin = origin,
            pinnedAtMs = (item["pinned_at_ms"] as? Number)?.toLong() ?: 0L,
        )
    }

    /** A pin's or a package descriptor's `origin` object; anything unrecognised is [TilePinOrigin.Other]. */
    fun parseOrigin(raw: Any?): TilePinOrigin {
        val o = raw as? Map<*, *> ?: return TilePinOrigin.Other
        return when (o["kind"]) {
            "agent" -> (o["label"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
                ?.let { TilePinOrigin.Agent(it) } ?: TilePinOrigin.Other
            "owner_file" -> TilePinOrigin.OwnerFile
            "atproto_record" -> TilePinOrigin.Record(
                uri = o["uri"] as? String ?: "",
                handleHint = (o["handle_hint"] as? String)?.trim()?.removePrefix("@")?.takeIf { it.isNotEmpty() },
            )
            else -> TilePinOrigin.Other
        }
    }

    private val RASTER_TYPES = setOf("image/png", "image/jpeg", "image/webp")

    /**
     * The icon a card draws: PNG, JPEG or WebP, `purpose` absent or `any`, preferring the smallest
     * at least twice the chip and never one declared over [TilesApi.MAX_ICON_PX]. Null means the
     * card draws a letter chip.
     */
    fun chooseIcon(icons: List<TilePinIcon>, chipPx: Int): TilePinIcon? {
        val eligible = icons.filter { icon ->
            icon.contentType.substringBefore(';').trim().lowercase() in RASTER_TYPES &&
                icon.purpose.let { p -> p.isNullOrBlank() || p.split(' ').any { it.equals("any", ignoreCase = true) } }
        }
        if (eligible.isEmpty()) return null
        val sized = eligible.mapNotNull { icon -> declaredSize(icon.sizes)?.let { icon to it } }
            .filter { it.second <= TilesApi.MAX_ICON_PX }
        val target = chipPx * 2
        sized.filter { it.second >= target }.minByOrNull { it.second }?.let { return it.first }
        sized.maxByOrNull { it.second }?.let { return it.first }
        return eligible.firstOrNull { declaredSize(it.sizes) == null }
    }

    /** Largest `WxH` dimension in a `sizes` value, or null when none is declared. */
    internal fun declaredSize(sizes: String?): Int? =
        sizes?.split(' ')?.mapNotNull { token ->
            val parts = token.lowercase().split('x')
            if (parts.size != 2) return@mapNotNull null
            val w = parts[0].toIntOrNull() ?: return@mapNotNull null
            val h = parts[1].toIntOrNull() ?: return@mapNotNull null
            maxOf(w, h).takeIf { it > 0 }
        }?.maxOrNull()

    /** The letter chip's letter: the first letter or digit of the title, as written. */
    fun chipLetter(pin: TilePin): String {
        val title = pin.title
        var i = 0
        while (i < title.length) {
            val cp = title.codePointAt(i)
            if (Character.isLetterOrDigit(cp)) return String(Character.toChars(cp))
            i += Character.charCount(cp)
        }
        return title.take(1)
    }

    /** `#RGB` / `#RRGGBB` to opaque ARGB, or null. */
    fun parseColor(value: String?): Int? {
        val hex = value?.trim()?.removePrefix("#") ?: return null
        if (!value.trim().startsWith("#")) return null
        val full = when (hex.length) {
            3 -> hex.map { "$it$it" }.joinToString("")
            6 -> hex
            else -> return null
        }
        val rgb = full.toIntOrNull(16) ?: return null
        return (0xFF shl 24) or rgb
    }

    /** WCAG contrast ratio between two opaque colours. */
    fun contrastRatio(a: Int, b: Int): Double {
        val la = luminance(a)
        val lb = luminance(b)
        return (maxOf(la, lb) + 0.05) / (minOf(la, lb) + 0.05)
    }

    private fun luminance(argb: Int): Double {
        fun channel(shift: Int): Double {
            val c = ((argb shr shift) and 0xFF) / 255.0
            return if (c <= 0.03928) c / 12.92 else Math.pow((c + 0.055) / 1.055, 2.4)
        }
        return 0.2126 * channel(16) + 0.7152 * channel(8) + 0.0722 * channel(0)
    }

    /**
     * The letter chip's `(ground, ink)`: `background_color` under `theme_color`, only when both
     * parse and reach 4.5:1. Null means the neutral chip.
     */
    fun letterChipColors(pin: TilePin): Pair<Int, Int>? {
        val ground = parseColor(pin.backgroundColor) ?: return null
        val ink = parseColor(pin.themeColor) ?: return null
        return if (contrastRatio(ground, ink) >= 4.5) ground to ink else null
    }
}
