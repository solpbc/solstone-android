// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.work

import app.solstone.platform.persistence.room.SolstonePersistenceDatabase

/** Application-level host providing the process-shared persistence database to background workers. */
interface PersistenceDatabaseHost {
    fun persistenceDatabase(): SolstonePersistenceDatabase
}
