// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.diagnostics

import app.solstone.core.model.IdentityState
import app.solstone.core.model.ReasonCode
import app.solstone.core.model.SilencedFact
import app.solstone.core.model.SourceState

/**
 * What this device's pairing can do right now.
 *
 * ⚠ [UNPAIRED] and [INCOMPLETE] are both "not paired" to anything that only asks whether it can
 * send, and every such check compares against [PAIRED]. They differ for the reducer: a device that
 * was never paired is not at fault (what it takes in waits on it until a journal is connected), but
 * one whose identity says paired while the credential or every route to the journal is missing is
 * broken, and must not read as healthy.
 */
enum class PairingFact { UNPAIRED, INCOMPLETE, PAIRED, REVOKED }

fun pairingFactOf(
    credentialPresent: Boolean,
    endpointPresent: Boolean,
    relayOriginPresent: Boolean,
    identityState: IdentityState?,
): PairingFact =
    when {
        identityState == IdentityState.REVOKED -> PairingFact.REVOKED
        identityState == IdentityState.PAIRED && credentialPresent && (endpointPresent || relayOriginPresent) -> PairingFact.PAIRED
        identityState == IdentityState.PAIRED -> PairingFact.INCOMPLETE
        else -> PairingFact.UNPAIRED
    }

data class SourceFacts(
  val desiredOn: Boolean,
  val engineRunning: Boolean,
  val permissionGranted: Boolean,
  val fgsHeartbeatFresh: Boolean,
  val providerEmitting: Boolean,
  val storageOk: Boolean,
  val pairing: PairingFact,
  val silenced: SilencedFact,
  val engineStartIssued: Boolean = true,
  val conditionNeedsAttention: Boolean = false,
  val paused: Boolean = false,
  val foregroundTypeHeld: Boolean = true,
  val startRefused: Boolean = false,
  val identityPersistenceOk: Boolean = true,
  // ⚠ Whether intake has ever been started, so a stale heartbeat can be told apart from one
  // that never beat. `fgsHeartbeatFresh = false` has TWO causes and only one is a fault: the
  // service beat and went silent, or it was never asked to start at all. `providerEmitting`
  // carries the same conflation and [engineStartIssued] already separates it. Defaults true so a
  // caller that only models the failure keeps its existing meaning.
  val fgsStartEvidence: Boolean = true,
  // ⚠ Whether the OWNER has expressed a wish for this source, which is not the same as the wish
  // having a value — a defaulted wish is not an expressed one. Defaults true so a caller that
  // models only the failure keeps its meaning.
  val wishExpressed: Boolean = true,
  // ⚠ Whether a runtime permission request for THIS source is on screen right now. A missing
  // permission has two meanings and only one is a fault: the owner declined it, or the system is
  // asking them this instant. Defaults false so a caller that models only the settled state keeps
  // its meaning.
  val permissionRequestInFlight: Boolean = false,
  val forcedReason: ReasonCode? = null,
  // ⚠ Whether a stopped engine with `engineStartIssued && !engineRunning` reflects a real device
  // reboot (default true, preserving existing reboot callers) rather than an in-process worker exit.
  val deviceRebooted: Boolean = true,
  // ⚠ Whether the saved switch store exists on disk but could not be read. Takes precedence over
  // `!wishExpressed` so an unreadable switch store never reads as never-set-up or owner-chosen off.
  val switchesUnreadable: Boolean = false,
)

// NONE is correct for off, on, paused, and setting up. Only a needs-attention row with NONE is a
// defect. DESIRED_OFF is deliberately not emitted on the shell path, so an off source reads OFF +
// NONE by design.
fun reduce(f: SourceFacts): Pair<SourceState, ReasonCode> =
    when {
        // 🔴 FIRST: an existing switch store that could not be read fails closed for every source.
        // Checking this before `!wishExpressed` keeps unreadable switches visibly in `needs attention`
        // instead of misreporting them as `ready to set up` or owner-chosen `off`.
        f.switchesUnreadable -> SourceState.NEEDS_ATTENTION to ReasonCode.WISH_STORE_UNREADABLE
        // 🔴 Before fault branches: a source the owner has never asked for has not FAILED — it has
        // not been set up, and reporting it as a fault manufactures an owner intent and then blames
        // them for it. Four branches below carry no `desiredOn` gate (`permissionGranted`,
        // `pairing == REVOKED`, `identityPersistenceOk`, `storageOk`), so anything short of this
        // position lets one of them claim a never-chosen source.
        !f.wishExpressed -> SourceState.READY_TO_SET_UP to ReasonCode.NONE
        // 🔴 Before the fault branch, and for the same reason `!wishExpressed` is before it: the
        // owner has just said yes and the system is asking them. Reporting `needs attention:
        // permissions needed` in that window is a fault word arriving as the direct result of
        // saying yes — caught on the Play demonstration video, rendered behind the dialog it was
        // reacting to.
        !f.permissionGranted && f.permissionRequestInFlight -> SourceState.SETTING_UP to ReasonCode.NONE
        !f.permissionGranted -> SourceState.NEEDS_ATTENTION to ReasonCode.PERMISSION_REVOKED
        f.desiredOn && !f.foregroundTypeHeld -> SourceState.NEEDS_ATTENTION to ReasonCode.FOREGROUND_TYPE_NOT_HELD
        f.desiredOn && f.startRefused -> SourceState.NEEDS_ATTENTION to ReasonCode.FOREGROUND_START_NOT_ALLOWED
        f.pairing == PairingFact.REVOKED -> SourceState.NEEDS_ATTENTION to ReasonCode.AUTH_REVOKED
        f.desiredOn && f.fgsStartEvidence && !f.fgsHeartbeatFresh ->
            SourceState.NEEDS_ATTENTION to ReasonCode.SERVICE_KILLED
        !f.identityPersistenceOk -> SourceState.NEEDS_ATTENTION to ReasonCode.PERSISTENCE_FAILED
        !f.storageOk -> SourceState.NEEDS_ATTENTION to ReasonCode.STORAGE_FULL
        // ⚠ INCOMPLETE only. A never-paired device is not at fault, so [PairingFact.UNPAIRED] falls
        // through and reads `on` while what it takes in waits for a journal.
        f.desiredOn && f.pairing == PairingFact.INCOMPLETE -> SourceState.NEEDS_ATTENTION to ReasonCode.UNPAIRED
        f.desiredOn && f.forcedReason != null -> SourceState.NEEDS_ATTENTION to f.forcedReason
        f.desiredOn && f.engineStartIssued && !f.providerEmitting ->
            SourceState.NEEDS_ATTENTION to ReasonCode.PROVIDER_SILENT
        f.desiredOn && f.conditionNeedsAttention -> SourceState.NEEDS_ATTENTION to ReasonCode.PROVIDER_SILENT
        // 🔴 **Above the two branches that read a stopped engine as a fault or as starting.** A
        // source the owner has paused is not running BY DESIGN, so `needs attention: this device
        // restarted` and `setting up / getting ready…` are both wrong about it — and the second one
        // is the live case: pressing `stop intake` leaves a wish-on source with no engine, which
        // read `getting ready…` forever while nothing was getting ready.
        f.desiredOn && f.paused -> SourceState.PAUSED to ReasonCode.NONE
        // ⚠ Paused by the SYSTEM, not the owner: Android hands the microphone to another app (a
        // screen recording with audio is the live case) or the owner's microphone switch is off, and
        // this recording gets silence until it is free. Under `NONE` it read `you paused this. resume
        // to start sending again.` with a resume control — a choice the owner never made, and a
        // control that cannot help. It resumes on its own.
        f.desiredOn && f.silenced == SilencedFact.SILENCED -> SourceState.PAUSED to ReasonCode.MICROPHONE_SILENCED
        f.desiredOn && f.engineStartIssued && !f.engineRunning ->
            SourceState.NEEDS_ATTENTION to if (f.deviceRebooted) ReasonCode.REBOOTED else ReasonCode.ENGINE_STOPPED
        f.desiredOn && !f.engineStartIssued && !f.engineRunning -> SourceState.SETTING_UP to ReasonCode.NONE
        f.forcedReason != null -> SourceState.NEEDS_ATTENTION to f.forcedReason
        !f.desiredOn -> SourceState.OFF to ReasonCode.NONE
        else -> SourceState.ON to ReasonCode.NONE
    }
