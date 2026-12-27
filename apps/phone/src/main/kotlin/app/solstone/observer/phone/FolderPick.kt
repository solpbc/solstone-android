// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

/**
 * Hands on what the folder picker returned: [picked] is for the folder that asked for access again, or
 * is a new one. A cancelled picker returns nothing, and then nothing changes.
 */
internal fun <T : Any> onFolderPicked(
    picked: T?,
    regrantFolderId: String?,
    add: (T) -> Unit,
    regrant: (String, T) -> Unit,
) {
    when {
        picked == null -> Unit
        regrantFolderId != null -> regrant(regrantFolderId, picked)
        else -> add(picked)
    }
}
