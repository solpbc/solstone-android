// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import app.solstone.core.identity.PairingGeneration

/** The journal of tests that aren't about the pairing. */
internal val EXPORT_JOURNAL = PairingGeneration("home", "sha256:home")

/** Starts an export from [EXPORT_JOURNAL]. */
internal fun JournalExportTransferManager.start(
    request: JournalExportStartRequest,
    pickDestination: (suggestedFilename: String, onPicked: (ExportDestination?) -> Unit) -> Unit,
    onStarted: (JournalExportStatusSnapshot) -> Unit,
) = start(request, EXPORT_JOURNAL, pickDestination, onStarted)
