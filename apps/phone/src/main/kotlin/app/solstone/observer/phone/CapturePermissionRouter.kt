// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import app.solstone.observer.harness.SourceToggleResult

enum class CapturePermissionRoute { AlreadyGranted, RequestDialog, OpenAppSettings }

fun capturePermissionRoute(
    granted: Boolean,
    previouslyRequested: Boolean,
    shouldShowRationale: Boolean,
): CapturePermissionRoute =
    when {
        granted -> CapturePermissionRoute.AlreadyGranted
        !previouslyRequested -> CapturePermissionRoute.RequestDialog
        shouldShowRationale -> CapturePermissionRoute.RequestDialog
        else -> CapturePermissionRoute.OpenAppSettings
    }

fun permissionResultOpensSettings(): Boolean = false

enum class PriorSourceWish { Unexpressed, Off, On }
enum class DenialWishWrite { RemoveEntry, KeepOff, KeepOn }

fun denialWishWrite(prior: PriorSourceWish): DenialWishWrite =
    when (prior) {
        PriorSourceWish.Unexpressed -> DenialWishWrite.RemoveEntry
        PriorSourceWish.Off -> DenialWishWrite.KeepOff
        PriorSourceWish.On -> DenialWishWrite.KeepOn
    }

/** What is left to do once turning a source on has tried to save the choice. */
enum class SourceOnStep { NOT_SAVED, ASK, BEGIN }

/**
 * ⛔ The owner's stop is cleared and intake started only at [SourceOnStep.BEGIN]. Before their answer
 * to the permission request there is nothing to start, and they may still say no.
 */
fun sourceOnStep(saved: SourceToggleResult, granted: Boolean): SourceOnStep = when {
    saved is SourceToggleResult.NotSaved -> SourceOnStep.NOT_SAVED
    !granted -> SourceOnStep.ASK
    else -> SourceOnStep.BEGIN
}
