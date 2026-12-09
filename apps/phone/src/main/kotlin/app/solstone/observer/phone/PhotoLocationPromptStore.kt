// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.content.Context

/**
 * Persists the one-time Android photo-locations permission prompt state for this install.
 *
 * Keeps two independent flags:
 * - [wasPrePromptHandled]: becomes `true` once the owner answers the one-time in-app explanation
 *   dialog (`continue` or `skip for now`). Controls whether the setup/opt-in modal may auto-open
 *   again (once per install).
 * - [wasSystemDialogRequested]: becomes `true` only after Android delivers a non-empty
 *   `onRequestPermissionsResult` for `ACCESS_MEDIA_LOCATION`, so skipping the pre-prompt or
 *   canceling Android's dialog with Back keeps `CAN_REQUEST` accurate instead of stranding the
 *   owner in app settings.
 *
 * Uses synchronous `commit()` so process death while a system permission dialog is on top never
 * loses the flag.
 */
class PhotoLocationPromptStore(context: Context) {
    private val preferences =
        context.applicationContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)

    fun wasPrePromptHandled(): Boolean = preferences.getBoolean(KEY_PRE_PROMPT_HANDLED, false)

    fun recordPrePromptHandled() {
        preferences.edit().putBoolean(KEY_PRE_PROMPT_HANDLED, true).commit()
    }

    fun wasSystemDialogRequested(): Boolean =
        preferences.getBoolean(KEY_SYSTEM_DIALOG_REQUESTED, false)

    fun recordSystemDialogRequested() {
        preferences.edit().putBoolean(KEY_SYSTEM_DIALOG_REQUESTED, true).commit()
    }

    private companion object {
        const val PREFERENCES_NAME = "phone_photo_location_prompt"
        const val KEY_PRE_PROMPT_HANDLED = "pre_prompt_handled"
        const val KEY_SYSTEM_DIALOG_REQUESTED = "system_dialog_requested"
    }
}
