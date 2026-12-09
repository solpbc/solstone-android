// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import java.net.URI

internal sealed interface PhoneJournalLink {
    data object Other : PhoneJournalLink
    data object Invalid : PhoneJournalLink
    data object Journal : PhoneJournalLink
    class Open(val path: String) : PhoneJournalLink {
        override fun toString(): String = "Open(<redacted>)"
    }
}

private const val JOURNAL_SCHEME_PREFIX = "solstone://"
private const val JOURNAL_ROOT_URL = "solstone://journal"
private const val JOURNAL_ROOT_SLASH_URL = "solstone://journal/"
private const val JOURNAL_HOST = "journal"
private val journalLinkToken = Regex("[A-Za-z0-9_-]{1,512}(~[0-9]{6})?")

internal fun phoneJournalLink(raw: String?): PhoneJournalLink {
    if (raw == null) return PhoneJournalLink.Other
    phoneSocialJoinLink(raw)?.let { return it }
    phoneJournalRootLink(raw)?.let { return it }
    val uri = try {
        URI(raw)
    } catch (_: Exception) {
        return if (raw.startsWith("https://go.solstone.app/j")) PhoneJournalLink.Invalid else PhoneJournalLink.Other
    }
    if (uri.rawPath != "/j") return PhoneJournalLink.Other
    // A query carries nothing of ours (chat apps append their own), so it is ignored.
    if (uri.scheme != "https" || uri.rawAuthority != "go.solstone.app") return PhoneJournalLink.Invalid
    // Read the raw fragment. Decoding here would accept a different wire grammar.
    val token = uri.rawFragment ?: return PhoneJournalLink.Invalid
    if (!journalLinkToken.matches(token)) return PhoneJournalLink.Invalid
    return PhoneJournalLink.Open("/app/open/$token")
}

/**
 * Classifies `solstone://journal` (with optional single trailing `/`) using pure ASCII
 * case-folding. Any other input whose Unicode-trimmed form targets `solstone://` with host
 * `journal` is refused as [PhoneJournalLink.Invalid] so it never reaches pairing.
 */
internal fun phoneJournalRootLink(raw: String): PhoneJournalLink? {
    if (equalsAsciiIgnoreCase(raw, JOURNAL_ROOT_URL) || equalsAsciiIgnoreCase(raw, JOURNAL_ROOT_SLASH_URL)) {
        return PhoneJournalLink.Journal
    }
    val trimmed = raw.trim()
    if (!startsWithAsciiIgnoreCase(trimmed, JOURNAL_SCHEME_PREFIX)) return null
    val rest = trimmed.substring(JOURNAL_SCHEME_PREFIX.length)
    val authorityEnd = rest.indexOfAny(charArrayOf('/', '?', '#')).let { if (it < 0) rest.length else it }
    val authority = rest.substring(0, authorityEnd)
    val host = authority.substringAfterLast('@').substringBefore(':')
    return if (equalsAsciiIgnoreCase(host, JOURNAL_HOST)) PhoneJournalLink.Invalid else null
}

private fun asciiLower(c: Char): Char = if (c in 'A'..'Z') (c.code + 32).toChar() else c

private fun equalsAsciiIgnoreCase(a: String, b: String): Boolean {
    if (a.length != b.length) return false
    for (i in a.indices) {
        if (asciiLower(a[i]) != asciiLower(b[i])) return false
    }
    return true
}

private fun startsWithAsciiIgnoreCase(s: String, prefix: String): Boolean {
    if (s.length < prefix.length) return false
    for (i in prefix.indices) {
        if (asciiLower(s[i]) != asciiLower(prefix[i])) return false
    }
    return true
}

internal data class PhoneJournalLinkPendingState(
    val pendingJournalLinkPath: String? = null,
    val pendingSocialJoinOpen: Boolean = false,
    val pendingJournalRootOpen: Boolean = false,
    val invalidJournalLink: Boolean = false,
)

internal data class PhoneJournalIntentTransition(
    val state: PhoneJournalLinkPendingState,
    val openMark: Boolean = false,
    val saveSocialJoinSpaceRef: String? = null,
)

internal fun reducePhoneJournalLinkIntent(
    current: PhoneJournalLinkPendingState,
    link: PhoneJournalLink,
    pairingCommitted: Boolean,
    pairingRefused: Boolean,
    awaitingMarkConfirmation: Boolean,
): PhoneJournalIntentTransition = when (link) {
    PhoneJournalLink.Other -> PhoneJournalIntentTransition(
        state = current.copy(invalidJournalLink = false),
    )
    PhoneJournalLink.Invalid -> PhoneJournalIntentTransition(
        state = PhoneJournalLinkPendingState(invalidJournalLink = true),
    )
    PhoneJournalLink.Journal -> {
        val canOpen = pairingCommitted && !pairingRefused
        PhoneJournalIntentTransition(
            state = PhoneJournalLinkPendingState(
                pendingJournalRootOpen = canOpen,
                invalidJournalLink = false,
            ),
            openMark = canOpen && awaitingMarkConfirmation,
        )
    }
    is PhoneJournalLink.Open -> {
        val socialSpaceRef = spaceRefFromSocialJoinPath(link.path)
        PhoneJournalIntentTransition(
            state = if (socialSpaceRef != null) {
                PhoneJournalLinkPendingState(pendingSocialJoinOpen = true)
            } else {
                PhoneJournalLinkPendingState(pendingJournalLinkPath = link.path)
            },
            openMark = awaitingMarkConfirmation,
            saveSocialJoinSpaceRef = socialSpaceRef,
        )
    }
}

internal enum class PhoneJournalRootEffectAction {
    NONE,
    CLEAR_ONLY,
    OPEN_NORMAL,
}

internal fun decidePhoneJournalRootEffect(
    pendingJournalRootOpen: Boolean,
    pairingCommitted: Boolean,
    journalRefused: Boolean,
    pairingOpen: Boolean,
    journalConfirmed: Boolean,
    journalOpen: Boolean,
    showingSocialJoin: Boolean,
): PhoneJournalRootEffectAction {
    if (!pendingJournalRootOpen) return PhoneJournalRootEffectAction.NONE
    // Clear before checking pairingOpen so unpair or refusal never leaves a sticky root open.
    if (!pairingCommitted || journalRefused) return PhoneJournalRootEffectAction.CLEAR_ONLY
    if (pairingOpen || !journalConfirmed) return PhoneJournalRootEffectAction.NONE
    return if (journalOpen && !showingSocialJoin) {
        PhoneJournalRootEffectAction.CLEAR_ONLY
    } else {
        PhoneJournalRootEffectAction.OPEN_NORMAL
    }
}
