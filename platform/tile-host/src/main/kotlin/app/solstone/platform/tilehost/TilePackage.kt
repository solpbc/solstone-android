// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc
//
// Verified in-memory DASL Web Tile package container for Android.
// Mirrors Apple SolstoneTileHost.swift and Linux solstone_tile_host.c:
//   - Verifies CIDv1 raw (0x55) and DRISL/DAG-CBOR (0x71) sha2-256 digests
//   - Enforces strict normalized paths and MIME validation
//   - Reserves /.well-known/web-tiles/* strictly for host-synthesized modules
//   - Rejects report-uri / report-to directives inside tile-supplied CSP

package app.solstone.platform.tilehost

import java.security.MessageDigest
import java.util.Locale

class TileHostException(val code: String, message: String) : Exception("$code: $message")

data class TileResource(
    val path: String,
    val contentType: String,
    val bytes: ByteArray,
    val cid: String,
    val extraCsp: String? = null,
) {
    override fun equals(other: Any?): Boolean =
        this === other || (other is TileResource && path == other.path && cid == other.cid)

    override fun hashCode(): Int = 31 * path.hashCode() + cid.hashCode()
}

data class TilePackageInput(
    val path: String,
    val contentType: String,
    val bytes: ByteArray,
    val expectedCid: String,
    val extraCsp: String? = null,
)

class TilePackage private constructor(
    val manifestCid: String,
    private val resources: Map<String, TileResource>,
) {
    fun get(path: String): TileResource? = resources[path]
    fun paths(): Set<String> = resources.keys

    companion object {
        const val MAX_RESOURCE_COUNT = 256
        const val MAX_RESOURCE_BYTES = 8 * 1024 * 1024
        const val MAX_TOTAL_BYTES = 32 * 1024 * 1024
        const val WELL_KNOWN_PREFIX = "/.well-known/web-tiles/"
        const val DATA_MODULE_PATH = "/.well-known/web-tiles/data.js"
        const val SOLSTONE_MODULE_PATH = "/.well-known/web-tiles/solstone.js"
        const val PIN_STORE_MODULE_PATH = "/.well-known/web-tiles/pin-store.js"

        private val BASE32_ALPHABET = "abcdefghijklmnopqrstuvwxyz234567"
        private val REPORTING_RE = Regex("""(^|[;\s,])report-(uri|to)([\s;:]|$)""", RegexOption.IGNORE_CASE)
        private val MIME_RE = Regex("""^[a-z0-9!#$&^_.+-]+/[a-z0-9!#$&^_.+-]+(\s*;\s*[a-z0-9_-]+\s*=\s*[^\r\n;]+)*$""", RegexOption.IGNORE_CASE)

        fun computeCidV1(codec: Int, data: ByteArray): String {
            require(codec == 0x55 || codec == 0x71) { "unsupported codec 0x${codec.toString(16)}" }
            val digest = MessageDigest.getInstance("SHA-256").digest(data)
            val raw = ByteArray(4 + digest.size)
            raw[0] = 0x01
            raw[1] = codec.toByte()
            raw[2] = 0x12
            raw[3] = 0x20
            System.arraycopy(digest, 0, raw, 4, digest.size)
            return "b" + base32LowerNoPad(raw)
        }

        fun verifyCidV1(expectedCid: String, data: ByteArray, allowDrisl: Boolean = false): Boolean {
            if (!expectedCid.startsWith("b") || expectedCid.length < 10) return false
            val rawOk = expectedCid == computeCidV1(0x55, data)
            if (rawOk) return true
            return allowDrisl && expectedCid == computeCidV1(0x71, data)
        }

        fun validateExtraCsp(csp: String?): String? {
            if (csp == null) return null
            if (csp.contains('\r') || csp.contains('\n') || csp.contains('\u0000')) {
                throw TileHostException("bad_csp", "control character in extra CSP")
            }
            if (REPORTING_RE.containsMatchIn(csp)) {
                throw TileHostException("forbidden_csp_reporting", "report-uri/report-to rejected")
            }
            val trimmed = csp.trim()
            return trimmed.ifEmpty { null }
        }

        fun validatePath(path: String) {
            if (!path.startsWith("/") || path.length > 512) {
                throw TileHostException("invalid_path", path)
            }
            if (path.contains('\u0000') || path.contains('\\') || path.contains('?') || path.contains('#')) {
                throw TileHostException("invalid_path", path)
            }
            if (path.contains("//") || path.split('/').any { it == ".." || it == "." }) {
                throw TileHostException("invalid_path", path)
            }
            if (path.lowercase(Locale.ROOT).startsWith(WELL_KNOWN_PREFIX)) {
                throw TileHostException("reserved_well_known", path)
            }
        }

        fun validateContentType(ct: String): String {
            val t = ct.trim()
            if (t.isEmpty() || t.length > 160 || t.contains('\r') || t.contains('\n') || !MIME_RE.matches(t)) {
                throw TileHostException("invalid_mime", ct)
            }
            return t
        }

        fun fromVerifiedInputs(
            manifestBytes: ByteArray,
            expectedManifestCid: String,
            inputs: List<TilePackageInput>,
        ): TilePackage {
            if (!verifyCidV1(expectedManifestCid, manifestBytes, allowDrisl = true)) {
                throw TileHostException("bad_manifest_cid", "manifest CID mismatch")
            }
            if (inputs.isEmpty() || inputs.size > MAX_RESOURCE_COUNT) {
                throw TileHostException("resource_limit", "count=${inputs.size}")
            }
            var total = 0L
            val out = LinkedHashMap<String, TileResource>(inputs.size)
            for (inp in inputs) {
                validatePath(inp.path)
                val ct = validateContentType(inp.contentType)
                val extra = validateExtraCsp(inp.extraCsp)
                if (inp.bytes.size > MAX_RESOURCE_BYTES) {
                    throw TileHostException("resource_too_large", inp.path)
                }
                total += inp.bytes.size
                if (total > MAX_TOTAL_BYTES) {
                    throw TileHostException("package_too_large", "total=$total")
                }
                if (!verifyCidV1(inp.expectedCid, inp.bytes, allowDrisl = false)) {
                    throw TileHostException("bad_blob_cid", inp.path)
                }
                if (out.containsKey(inp.path)) {
                    throw TileHostException("duplicate_path", inp.path)
                }
                out[inp.path] = TileResource(inp.path, ct, inp.bytes.copyOf(), inp.expectedCid, extra)
            }
            if (!out.containsKey("/")) {
                throw TileHostException("missing_root", "missing '/' resource")
            }
            return TilePackage(expectedManifestCid, out)
        }

        private fun base32LowerNoPad(bytes: ByteArray): String {
            val sb = StringBuilder((bytes.size * 8 + 4) / 5)
            var buffer = 0
            var bitsLeft = 0
            for (b in bytes) {
                buffer = (buffer shl 8) or (b.toInt() and 0xFF)
                bitsLeft += 8
                while (bitsLeft >= 5) {
                    bitsLeft -= 5
                    sb.append(BASE32_ALPHABET[(buffer ushr bitsLeft) and 0x1F])
                }
            }
            if (bitsLeft > 0) {
                sb.append(BASE32_ALPHABET[(buffer shl (5 - bitsLeft)) and 0x1F])
            }
            return sb.toString()
        }
    }
}
