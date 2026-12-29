// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.tilehost

interface TileSessionClient {
    fun isAuthorized(): Boolean
    fun read(requestJson: String): Result<String>
    fun prefGet(key: String): Result<String?>
    fun prefPut(key: String, value: String): Result<Unit>
    fun notifyReady()
    fun registerPushCallback(cb: (String) -> Unit)
    fun close()
}
