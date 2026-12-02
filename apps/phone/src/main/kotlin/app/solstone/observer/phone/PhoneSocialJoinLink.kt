// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

// An invitation to a shared space. The app only hands it to the paired journal, which asks the
// owner before anything is joined. The space ref is opaque here, like a journal link's token:
// it never reaches a log or a diagnostic.

private const val SCHEME_PREFIX = "solstone://"
private const val SOCIAL_AUTHORITY = "social"
private const val JOIN_PATH = "/join"
private const val SPACE_PARAM = "space="
private const val JOIN_JOURNAL_PATH = "/app/experiences/?join="
private const val MAX_SPACE_REF_BYTES = 2048

// Only single character classes repeat here. A repeated group recurses once per character in
// java.util.regex, and a long enough ref would overflow the stack.
private val spaceRef = Regex(
    "at:space/did:(?:plc:[a-z2-7]{24}|web:([A-Za-z0-9.%-]+))" +
        "/app\\.solstone\\.memory\\.shared/([A-Za-z0-9._~:-]{1,512})",
)

/**
 * Classifies a `solstone://social/...` link. Returns null for anything else, so the journal
 * link and pairing handling see it unchanged.
 */
internal fun phoneSocialJoinLink(raw: String): PhoneJournalLink? {
    if (!raw.regionMatches(0, SCHEME_PREFIX, 0, SCHEME_PREFIX.length, ignoreCase = true)) return null
    val rest = raw.substring(SCHEME_PREFIX.length)
    val authorityEnd = rest.indexOfAny(charArrayOf('/', '?', '#')).let { if (it < 0) rest.length else it }
    val authority = rest.substring(0, authorityEnd)
    // A userinfo or a port still names the social authority, and is refused rather than passed on.
    val host = authority.substringAfterLast('@').substringBefore(':')
    if (!host.equals(SOCIAL_AUTHORITY, ignoreCase = true)) return null
    if (!authority.equals(SOCIAL_AUTHORITY, ignoreCase = true)) return PhoneJournalLink.Invalid
    val tail = rest.substring(authorityEnd)
    if ('#' in tail) return PhoneJournalLink.Invalid
    val queryStart = tail.indexOf('?')
    if (queryStart < 0 || tail.substring(0, queryStart) != JOIN_PATH) return PhoneJournalLink.Invalid
    val query = tail.substring(queryStart + 1)
    if ('&' in query || !query.startsWith(SPACE_PARAM)) return PhoneJournalLink.Invalid
    val ref = percentDecode(query.substring(SPACE_PARAM.length)) ?: return PhoneJournalLink.Invalid
    val path = socialJoinPathForSpaceRef(ref) ?: return PhoneJournalLink.Invalid
    return PhoneJournalLink.Open(path)
}

/**
 * The journal path a join link opens, or null. Accepts only the exact form [phoneSocialJoinLink]
 * produces: one space ref, encoded the one way.
 */
internal fun validSocialJoinPath(path: String?): String? =
    if (spaceRefFromSocialJoinPath(path) != null) path else null

/** Validates a canonical space reference (`at:space/did:...`). */
internal fun isValidSpaceRef(ref: String): Boolean {
    if (ref.toByteArray(Charsets.UTF_8).size > MAX_SPACE_REF_BYTES) return false
    val match = spaceRef.matchEntire(ref) ?: return false
    val webHost = match.groupValues[1]
    // The only escape a did:web host carries is the port separator.
    webHost.forEachIndexed { i, c -> if (c == '%' && !webHost.startsWith("%3A", i)) return false }
    val key = match.groupValues[2]
    return key != "." && key != ".."
}

/** Encodes a validated space ref into the journal's `/app/experiences/?join=...` path, or null. */
internal fun socialJoinPathForSpaceRef(ref: String): String? =
    if (isValidSpaceRef(ref)) JOIN_JOURNAL_PATH + encodeUriComponent(ref) else null

/** Extracts and strictly validates the space ref from a canonical join journal path, or null. */
internal fun spaceRefFromSocialJoinPath(path: String?): String? {
    if (path == null || !path.startsWith(JOIN_JOURNAL_PATH)) return null
    val encoded = path.substring(JOIN_JOURNAL_PATH.length)
    val ref = percentDecode(encoded) ?: return null
    if (!isValidSpaceRef(ref) || encodeUriComponent(ref) != encoded) return null
    return ref
}

/** Strict percent-decoding to UTF-8: a stray `%` or a malformed byte sequence is refused. */
private fun percentDecode(value: String): String? {
    if (value.length > MAX_SPACE_REF_BYTES * 3) return null
    val bytes = ByteArrayOutputStream(value.length)
    var i = 0
    while (i < value.length) {
        val c = value[i]
        if (c == '%') {
            if (i + 2 >= value.length) return null
            val hi = hexDigit(value[i + 1])
            val lo = hexDigit(value[i + 2])
            if (hi < 0 || lo < 0) return null
            bytes.write(hi * 16 + lo)
            i += 3
        } else {
            val code = value.codePointAt(i)
            bytes.write(String(Character.toChars(code)).toByteArray(Charsets.UTF_8))
            i += Character.charCount(code)
        }
    }
    return try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes.toByteArray()))
            .toString()
    } catch (_: java.nio.charset.CharacterCodingException) {
        null
    }
}

// ASCII only: Character.digit would also read other scripts' digits.
private fun hexDigit(c: Char): Int = when (c) {
    in '0'..'9' -> c - '0'
    in 'a'..'f' -> c - 'a' + 10
    in 'A'..'F' -> c - 'A' + 10
    else -> -1
}

/** `encodeURIComponent`: everything but `A-Z a-z 0-9 - _ . ! ~ * ' ( )` is percent-encoded. */
private fun encodeUriComponent(value: String): String = buildString {
    value.toByteArray(Charsets.UTF_8).forEach { byte ->
        val b = byte.toInt() and 0xff
        val c = b.toChar()
        if (c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c in "-_.!~*'()") {
            append(c)
        } else {
            append('%').append("0123456789ABCDEF"[b shr 4]).append("0123456789ABCDEF"[b and 0xf])
        }
    }
}
