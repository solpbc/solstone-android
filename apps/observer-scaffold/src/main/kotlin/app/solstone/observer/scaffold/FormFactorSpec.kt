// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.scaffold

import android.content.Context
import android.widget.Button
import android.widget.TextView
import android.view.View
import app.solstone.observer.formfactor.shared.QrBackend

/**
 * Optional source wiring enabled beyond the base capture engines (audio, location, camera).
 * Defaults to all disabled for minimal form factors.
 */
data class ObserverSourceCapabilities(
    val matchForegroundTypesToWishes: Boolean = false,
    val screen: Boolean = false,
    val calendar: Boolean = false,
    val obsidian: Boolean = false,
    val screenshots: Boolean = false,
    val folders: Boolean = false,
) {
    companion object {
        val None = ObserverSourceCapabilities()
    }
}

data class FormFactorSpec(
    val stream: String,
    val deviceLabel: String,
    val handlesPairLinks: Boolean,
    val qrBackend: QrBackend,
    val previewHeightPx: Int = 0,
    val declaredCaptureForegroundTypes: Set<String>,
    val permissions: (sdkInt: Int) -> Array<String>,
    /** The accessory must call [onConfirmed] before the pairing screen offers its exit. */
    val pairingAccessoryFactory: ((context: Context, onConfirmed: () -> Unit) -> View)? = null,
    /** How owner-facing harness controls and text are dressed; null keeps the platform default. */
    val ownerButtonStyle: ((Button) -> Unit)? = null,
    val ownerTextStyle: ((TextView) -> Unit)? = null,
    val sourceCapabilities: ObserverSourceCapabilities = ObserverSourceCapabilities.None,
    val currentDeviceLabel: () -> String = { deviceLabel },
    /** Whether something other than the source itself asked for this source's capture permission. */
    val permissionAskedElsewhere: (context: Context, sourceId: String) -> Boolean = { _, _ -> false },
)
