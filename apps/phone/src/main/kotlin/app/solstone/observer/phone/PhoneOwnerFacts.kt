// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import app.solstone.core.i18n.phoneText

import app.solstone.core.identity.PairingGraphSnapshot
import app.solstone.core.pl.displayAddress
import app.solstone.core.pl.parseProductionRelayOrigin
import app.solstone.observer.formfactor.phone.PhoneJournalFacts
import app.solstone.observer.formfactor.phone.PhoneStatusModel
import app.solstone.observer.formfactor.phone.STATUS_CONNECTING
import app.solstone.observer.formfactor.phone.STATUS_REFUSED_LEAD
import app.solstone.observer.formfactor.phone.journalVersionDisplayText
import app.solstone.observer.harness.WishStoreState

private val DEFAULT_RELAY_HTTPS_BASE: String? =
    parseProductionRelayOrigin("https://link.solstone.app")?.httpsBase

private fun isDefaultRelayOrigin(relayOrigin: String?): Boolean =
    relayOrigin?.let(::parseProductionRelayOrigin)?.httpsBase == DEFAULT_RELAY_HTTPS_BASE

internal fun keyedRouteKey(isRelay: Boolean, relayOrigin: String?): String = when {
    !isRelay -> "direct"
    isDefaultRelayOrigin(relayOrigin) -> "relay-sol"
    else -> "relay-other"
}


/**
 * The facts `settings > your journal` and `technical details` show, including the journal's identity `label`.
 *
 * ⚠ [intakeRunning] is whether intake is actually running — the foreground service live and
 * holding capture types — never the owner's standing wish. `desiredOn` is true from the first
 * launch whether or not a single source is on, so reading it here showed `intake: running` over a
 * screen where every source said `ready to set up`.
 */
internal fun phoneJournalFacts(
    pairing: PairingGraphSnapshot,
    status: PhoneStatusModel?,
    intakeRunning: Boolean,
    check: String? = null,
): PhoneJournalFacts {
    val committed = pairing as? PairingGraphSnapshot.Committed
    val defaultRelay = isDefaultRelayOrigin(committed?.home?.relayOrigin)
    return PhoneJournalFacts(
        version = journalVersionDisplayText(status?.journalVersion),
        // `direct` and `relay` are how the transport is named in code, not how a route is named
        // to the person taking it.
        location = when {
            committed == null -> phoneText("android.ownerfacts.line")
            // ⚠ Both routes live is the case the app knows MOST about, and it was the one case
            // the row went blank on — a dash reads as "we could not determine this".
            committed.isDirectEligible && committed.isRelayEligible ->
                phoneText("android.phone.source.route.fixed", "route" to if (defaultRelay) "both-sol" else "both-other")
            committed.isDirectEligible -> phoneText("android.phone.source.route.fixed", "route" to "direct")
            committed.isRelayEligible -> phoneText("android.phone.source.route.fixed", "route" to if (defaultRelay) "relay-sol" else "relay-other")
            else -> phoneText("android.ownerfacts.line")
        },
        connection = when {
            committed == null -> phoneText("android.source.not.paired")
            status?.paired != true -> phoneText("android.ownerfacts.line")
            status.refused -> STATUS_REFUSED_LEAD
            status.online -> phoneText("android.source.connected")
            status.connecting -> STATUS_CONNECTING
            else -> phoneText("android.source.offline")
        },
        // This is the journal trust anchor, not this phone's client-certificate fingerprint.
        fingerprint = committed?.home?.caChainFingerprint ?: phoneText("android.ownerfacts.line"),
        // ⚠ The same two words the ongoing notification uses. `running` here against `on` in the
        // shade gave one state word two vocabularies on one device.
        intake = if (intakeRunning) phoneText("android.push.on") else phoneText("android.push.off"),
        address = committed?.directEndpoints?.takeIf { it.isNotEmpty() }?.joinToString("\n") { displayAddress(it.host, it.port) } ?: phoneText("android.ownerfacts.line"),
        check = check,
    )
}

internal fun shouldShowWelcome(
    wishes: WishStoreState,
    pairing: PairingGraphSnapshot,
): Boolean = wishes is WishStoreState.Absent && pairing is PairingGraphSnapshot.Absent
