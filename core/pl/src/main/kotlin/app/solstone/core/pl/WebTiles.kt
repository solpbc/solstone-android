// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.pl

/**
 * The parts of opening a DASL Web Tile that are plain rules: the `solstone://tile/<id>` link, the
 * record paths a tile may hand back, the package descriptor, the relay of a tile's reads, and the
 * lock rules. The Android tile view and its owner-side session both build on these.
 */
object WebTileLink {
    private val LINK = Regex("^solstone://tile/(tl_[0-9a-f]{24})$")

    /** The tile id of an exact `solstone://tile/tl_<24 lowercase hex>` link, else null. Nothing else is accepted. */
    fun tileId(raw: String?): String? = raw?.let { LINK.matchEntire(it)?.groupValues?.get(1) }
}

object WebTileRecordPath {
    private val SHAPE = Regex(
        "^/app/[A-Za-z0-9/_.~-]*(\\?[A-Za-z0-9._~!$&'()*+,;=:@/%-]*)?(#[A-Za-z0-9._~!$&'()*+,;=:@/?%-]*)?$",
    )

    /**
     * A record path a tile's `host_action` may open (the shared tile rule): `/app/` and path
     * characters, then an optional query and fragment of URI characters; at most 512 characters, with
     * no `//`, `..`, `\` or control characters. Starting with `/` rules out a scheme. This is the one
     * validator that admits the journal's record links, which carry a query or fragment
     * (`/app/transcripts/{day}?stream=…#seg`); the sheet's in-app validator admits sources and import only.
     */
    fun valid(raw: String?): String? {
        if (raw == null || raw.length > 512) return null
        if (raw.contains("//") || raw.contains("..") || raw.contains('\\')) return null
        if (raw.any { it.code < 0x20 || it.code == 0x7F }) return null
        // A record is a page: never an API or download route, which the sheet would fetch or save.
        if ("api" in raw.substringBefore('?').substringBefore('#').split('/')) return null
        return raw.takeIf { SHAPE.matches(it) }
    }
}

data class WebTileResourceRef(
    val path: String,
    val cid: String,
    val size: Long,
    val contentType: String,
    val csp: String? = null,
)

/** `GET /app/tiles/api/tiles/{id}/package`, the parts the tile view uses. */
data class WebTileDescriptor(
    val tileId: String,
    val manifestCid: String,
    val name: String,
    val origin: TilePinOrigin,
    val resources: List<WebTileResourceRef>,
) {
    /** Every CID this package names: the manifest and each resource. */
    val cids: Set<String> get() = resources.mapTo(linkedSetOf(manifestCid)) { it.cid }

    /** The same shape the journal sends, so one parser reads both. */
    fun toMap(): Map<String, Any?> = linkedMapOf(
        "tile_id" to tileId,
        "manifest_cid" to manifestCid,
        "name" to name,
        "origin" to originMap(origin),
        "resources" to resources.map { r ->
            linkedMapOf<String, Any?>(
                "path" to r.path,
                "cid" to r.cid,
                "size" to r.size,
                "content_type" to r.contentType,
            ).apply { if (r.csp != null) put("headers", mapOf("content-security-policy" to r.csp)) }
        },
    )

    companion object {
        const val MAX_RESOURCES = 256
        const val MAX_RESOURCE_BYTES = 8L * 1024 * 1024
        const val MAX_TOTAL_BYTES = 32L * 1024 * 1024
        const val MAX_DESCRIPTOR_BYTES = 512 * 1024
        const val MAX_MANIFEST_BYTES = 1024 * 1024

        fun parse(body: String): WebTileDescriptor? =
            runCatching { parse(parseJson(body) as? Map<*, *>) }.getOrNull()

        fun parse(root: Map<*, *>?): WebTileDescriptor? {
            root ?: return null
            val tileId = root["tile_id"] as? String
            val manifestCid = root["manifest_cid"] as? String
            val name = (root["name"] as? String)?.trim()
            if (!TilesApi.isTileId(tileId) || !TilesApi.isCid(manifestCid)) return null
            if (name.isNullOrEmpty() || name.length > 256) return null
            val raw = root["resources"] as? List<*> ?: return null
            if (raw.isEmpty() || raw.size > MAX_RESOURCES) return null
            var total = 0L
            val seen = HashSet<String>()
            val resources = raw.map { item ->
                val r = item as? Map<*, *> ?: return null
                val path = r["path"] as? String ?: return null
                val cid = r["cid"] as? String
                val size = (r["size"] as? Number)?.toLong() ?: return null
                val type = (r["content_type"] as? String)?.trim()
                if (!validPath(path) || !seen.add(path) || !TilesApi.isCid(cid)) return null
                if (size < 0 || size > MAX_RESOURCE_BYTES || type.isNullOrEmpty() || type.length > 160) return null
                total += size
                if (total > MAX_TOTAL_BYTES) return null
                val headers = r["headers"] as? Map<*, *>
                val csp = headers?.entries
                    ?.firstOrNull { (it.key as? String)?.equals("content-security-policy", ignoreCase = true) == true }
                    ?.value as? String
                WebTileResourceRef(path, cid!!, size, type, csp)
            }
            return WebTileDescriptor(tileId!!, manifestCid!!, name, TilePins.parseOrigin(root["origin"]), resources)
        }

        private fun validPath(path: String): Boolean =
            path.startsWith("/") && path.length <= 512 &&
                path.none { it.code <= 0x1F || it.code == 0x7F || it == '\\' || it == '?' || it == '#' }

        private fun originMap(origin: TilePinOrigin): Map<String, Any?>? = when (origin) {
            is TilePinOrigin.Agent -> mapOf("kind" to "agent", "label" to origin.label)
            TilePinOrigin.OwnerFile -> mapOf("kind" to "owner_file")
            is TilePinOrigin.Record -> linkedMapOf<String, Any?>("kind" to "atproto_record", "uri" to origin.uri)
                .apply { if (origin.handleHint != null) put("handle_hint", origin.handleHint) }
            TilePinOrigin.Other -> null
        }
    }
}

/** What the tile view needs to open: the descriptor, the journal's `ready`, and whether the lock protects it. */
data class WebTileOpenPayload(
    val descriptor: WebTileDescriptor,
    val readyJson: String,
    val protect: Boolean,
) {
    fun encode(): String = toJson(
        linkedMapOf(
            "descriptor" to descriptor.toMap(),
            "ready" to parseJson(readyJson),
            "protect" to protect,
        ),
    )

    companion object {
        fun decode(text: String): WebTileOpenPayload? = runCatching {
            val root = parseJson(text) as Map<*, *>
            val descriptor = WebTileDescriptor.parse(root["descriptor"] as? Map<*, *>) ?: return null
            val protect = root["protect"] as? Boolean ?: return null
            require(root.containsKey("ready"))
            WebTileOpenPayload(descriptor, toJson(root["ready"]), protect)
        }.getOrNull()
    }
}

/** How the tile view's open came out, reported back to the owner. */
sealed interface WebTileViewStatus {
    data object Mounted : WebTileViewStatus
    /** `:tile`'s own gate refused: [part] is `android`, `webview` or `other`. */
    data class Refused(val part: String) : WebTileViewStatus
    data class Failed(val reason: String) : WebTileViewStatus

    companion object {
        private val PART = setOf("android", "webview", "other")
        private val REASON = Regex("^[a-z_]{1,32}$")

        fun encode(status: WebTileViewStatus): String = when (status) {
            Mounted -> "mounted"
            is Refused -> "refused:${status.part}"
            is Failed -> "failed:${status.reason}"
        }

        fun decode(text: String?): WebTileViewStatus? = when {
            text == "mounted" -> Mounted
            text != null && text.startsWith("refused:") -> text.removePrefix("refused:").takeIf { it in PART }?.let(::Refused)
            text != null && text.startsWith("failed:") -> text.removePrefix("failed:").takeIf { REASON.matches(it) }?.let(::Failed)
            else -> null
        }
    }
}

/** A tap in the tile view's bar that the owner process carries out. */
enum class WebTileAction(val wire: String) {
    UNPIN("unpin"),
    MANAGE("manage");

    companion object {
        fun decode(text: String?): WebTileAction? = entries.firstOrNull { it.wire == text }
    }
}

/** Why the owner closed a tile, as the tile view shows it. */
enum class WebTileClose(val wire: String) {
    /** The lock, a newer open, or the tile closing itself: no notice. */
    SILENT("silent"),
    /** The journal ended the session and it wasn't an idle expiry: "this tile closed…". */
    ENDED("ended"),
    /** The open failed after the view started: "this tile didn't open…". */
    FAILED("failed"),
    /** The journal couldn't be reached while opening: "your journal isn't reachable…". */
    OFFLINE("offline"),
    /** The journal's tile-session limit refused the open: "too many tiles are open…". */
    BUSY("busy"),
    /** A newer open replaced this session: its view waits for the new token and never finishes on this. */
    SUPERSEDED("superseded");

    companion object {
        fun decode(text: String?): WebTileClose = entries.firstOrNull { it.wire == text } ?: SILENT
    }
}

/** The reason a dashboard `tile.result` or a card's result carries. */
enum class WebTileOpenFailure(val reason: String) {
    PLATFORM_GATE("platform_gate"),
    NOT_AVAILABLE("not_available"),
    BUSY("busy"),
    /** The journal's tile-session limit (`429 session_limit`). Reported as `busy`; its notice names the cause. */
    SESSION_LIMIT("busy"),
    JOURNAL_OFFLINE("journal_offline");

    companion object {
        /** An HTTP refusal from the tiles routes while opening. Transport failures are [JOURNAL_OFFLINE], not this. */
        fun fromHttp(status: Int, body: String): WebTileOpenFailure {
            val reason = WebTileRelay.reasonCode(body)
            return when {
                status == 403 -> NOT_AVAILABLE
                reason == "invalid_state" || reason == "tile_not_found" -> NOT_AVAILABLE
                reason == "session_limit" -> SESSION_LIMIT
                status == 404 -> NOT_AVAILABLE
                else -> BUSY
            }
        }
    }
}

/** One relayed read, as the tile view gets it. */
sealed interface WebTileRelayOutcome {
    /** [tileReply] goes to the tile; [recordPath], already validated, opens the journal. */
    data class Reply(val tileReply: String, val recordPath: String? = null) : WebTileRelayOutcome
    /** `404 session_not_found`: the owner runs the idle-reopen check. */
    data object SessionGone : WebTileRelayOutcome
}

object WebTileRelay {
    const val PROTO = "solstone.journal.tile"
    const val MAX_IN_BYTES = 65_536
    const val MAX_OUT_BYTES = 80 * 1024

    fun dataPath(sessionId: String): String {
        require(SESSION_ID.matches(sessionId)) { "invalid session id" }
        return "/app/tiles/api/sessions/$sessionId/data"
    }

    fun closePath(sessionId: String): String {
        require(SESSION_ID.matches(sessionId)) { "invalid session id" }
        return "/app/tiles/api/sessions/$sessionId/close"
    }

    fun isSessionId(value: String?): Boolean = value != null && SESSION_ID.matches(value)

    private val SESSION_ID = Regex("^[A-Za-z0-9_-]{1,128}$")

    /** Too large to send at all: the tile gets `invalid` without a round trip. */
    fun tooLarge(envelope: String): Boolean = envelope.toByteArray(Charsets.UTF_8).size > MAX_IN_BYTES

    /** The relay of one `POST …/data` reply. Only `tile_reply` reaches the tile; `host_action` is stripped. */
    fun outcome(status: Int, body: String, envelope: String): WebTileRelayOutcome {
        if (status == 404 && reasonCode(body) == "session_not_found") return WebTileRelayOutcome.SessionGone
        if (status != 200) return WebTileRelayOutcome.Reply(errorReply(envelope, codeFor(status)))
        val root = runCatching { parseJson(body) as? Map<*, *> }.getOrNull()
        if (root == null || !root.containsKey("tile_reply") || root["tile_reply"] !is Map<*, *>) {
            return WebTileRelayOutcome.Reply(errorReply(envelope, "temporary_failure"))
        }
        val action = root["host_action"] as? Map<*, *>
        val path = if (action != null && action["kind"] == "open_record" && action["target_kind"] is String) {
            WebTileRecordPath.valid(action["dashboard_path"] as? String)
        } else {
            null
        }
        return WebTileRelayOutcome.Reply(toJson(root["tile_reply"]), path)
    }

    /** A transport failure (connect, timeout, closed client) while relaying. */
    fun transportFailure(envelope: String): WebTileRelayOutcome.Reply =
        WebTileRelayOutcome.Reply(errorReply(envelope, "temporary_failure"))

    fun codeFor(status: Int): String = when (status) {
        400, 413 -> "invalid"
        403, 404 -> "not_available"
        else -> "temporary_failure"
    }

    /** The tile-protocol error the journal would send, echoing the request's `id` when it has a valid one. */
    fun errorReply(envelope: String, code: String): String = toJson(
        linkedMapOf(
            "proto" to PROTO,
            "v" to 1,
            "id" to requestId(envelope),
            "ok" to false,
            "error" to linkedMapOf("code" to code, "message" to code),
        ),
    )

    fun requestId(envelope: String): Any? {
        val id = runCatching { (parseJson(envelope) as? Map<*, *>)?.get("id") }.getOrNull()
        return when (id) {
            is String -> id.takeIf { it.isNotEmpty() && it.length <= 128 }
            is Long, is Int -> id
            is Number -> id.toDouble().takeIf { it % 1.0 == 0.0 && Math.abs(it) < 9.0e15 }?.toLong()
            else -> null
        }
    }

    fun reasonCode(body: String): String? =
        runCatching { (parseJson(body) as? Map<*, *>)?.get("reason_code") as? String }.getOrNull()
}

/** What `session_not_found` came to after one fresh status read and one fresh descriptor read. */
enum class WebTileIdleVerdict { REOPEN, CLOSE_SILENT, CLOSE_ENDED }

object WebTileLockRule {
    /** The journal's lock is on unless it says `"off"`; `null` and absent count as locked. */
    fun needsUnlock(dashboardLockRevision: String?): Boolean = dashboardLockRevision != "off"

    /**
     * Whether a later status read closes an open tile. Only a read that succeeded counts: a failed or
     * refused read says nothing about the lock. Tiles turning off closes it too.
     */
    fun revokes(revisionAtOpen: String?, read: TilesStatus): Boolean = when (read.availability) {
        is TilesAvailability.On, TilesAvailability.Unreadable ->
            read.dashboardLockRevision == null || read.dashboardLockRevision != revisionAtOpen
        TilesAvailability.Off -> true
        TilesAvailability.Unknown, TilesAvailability.Unavailable -> false
    }

    /**
     * The shared idle-expiry rule: tiles on, the same non-null lock revision and the same package
     * means the session only timed out, so reopen and retry once. A changed lock closes quietly; a
     * changed or missing package, or reads that failed, close with the notice.
     */
    fun idleVerdict(
        revisionAtOpen: String?,
        status: TilesStatus?,
        manifestCidAtOpen: String,
        descriptor: WebTileDescriptor?,
    ): WebTileIdleVerdict {
        if (status == null) return WebTileIdleVerdict.CLOSE_ENDED
        when (status.availability) {
            is TilesAvailability.On, TilesAvailability.Unreadable -> Unit
            TilesAvailability.Off -> return WebTileIdleVerdict.CLOSE_SILENT
            TilesAvailability.Unknown, TilesAvailability.Unavailable -> return WebTileIdleVerdict.CLOSE_ENDED
        }
        if (status.dashboardLockRevision == null || status.dashboardLockRevision != revisionAtOpen) {
            return WebTileIdleVerdict.CLOSE_SILENT
        }
        if (descriptor == null || descriptor.manifestCid != manifestCidAtOpen) return WebTileIdleVerdict.CLOSE_ENDED
        return WebTileIdleVerdict.REOPEN
    }
}
