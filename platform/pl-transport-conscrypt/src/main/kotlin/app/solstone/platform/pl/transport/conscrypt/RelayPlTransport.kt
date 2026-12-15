// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.pl.transport.conscrypt

import app.solstone.core.pl.RelayDialObserver
import java.io.Closeable

class RelayPlClient internal constructor(
    val client: ConscryptPlHttpClient,
    val peerLeafCertificateDer: ByteArray?,
    val peerCertificateChainDer: List<ByteArray>?,
) : Closeable {
    override fun close() {
        client.close()
    }
}

internal fun notifyRelayDialObserver(observer: RelayDialObserver?, host: String, port: Int) {
    try {
        observer?.onRelayDialAttempt(1, host, port)
    } catch (_: Throwable) {
        // Optional observation must never alter production dialing.
    }
}
