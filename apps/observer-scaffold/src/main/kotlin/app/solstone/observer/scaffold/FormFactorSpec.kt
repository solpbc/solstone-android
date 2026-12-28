// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.scaffold

import android.content.Context
import android.widget.Button
import android.widget.TextView
import android.view.View
import app.solstone.observer.formfactor.shared.QrBackend

data class FormFactorSpec(
    val stream: String,
    val deviceLabel: String,
    val handlesPairLinks: Boolean,
    val qrBackend: QrBackend,
    val previewHeightPx: Int,
    val declaredCaptureForegroundTypes: Set<String>,
    val permissions: (sdkInt: Int) -> Array<String>,
    /** The accessory must call [onConfirmed] before the pairing screen offers its exit. */
    val pairingAccessoryFactory: ((context: Context, onConfirmed: () -> Unit) -> View)? = null,
    /** How owner-facing harness controls and text are dressed; null keeps the platform default. */
    val ownerButtonStyle: ((Button) -> Unit)? = null,
    val ownerTextStyle: ((TextView) -> Unit)? = null,
    val matchForegroundTypesToWishes: Boolean = false,
    val registerScreenSource: Boolean = false,
    val registerCalendarSource: Boolean = false,
    val registerObsidianSource: Boolean = false,
    val registerScreenshotsSource: Boolean = false,
    val registerFoldersSource: Boolean = false,
    val currentDeviceLabel: () -> String = { deviceLabel },
    /** Whether something other than the source itself asked for this source's capture permission. */
    val permissionAskedElsewhere: (context: Context, sourceId: String) -> Boolean = { _, _ -> false },
)
