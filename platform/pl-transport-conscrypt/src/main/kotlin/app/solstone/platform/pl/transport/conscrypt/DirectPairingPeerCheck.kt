// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.pl.transport.conscrypt

import app.solstone.core.crypto.CaPinException
import app.solstone.core.crypto.assertDirectCaPin
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.X509TrustManager

/**
 * One direct-pairing dial's check of the peer against the pairing link's CA pin, inside the TLS
 * 1.3 handshake and before this client sends its Finished (`proto/session.md` § 7).
 *
 * Checking the pin inside the handshake means a peer that does not hold the pinned CA fails before
 * Client Finished is sent, so a `certificate_required` (116) alert received after Client Finished
 * can only come from the journal the pairing link names.
 *
 * Use one instance per handshake.
 */
internal class DirectPairingPeerCheck(
    private val caFingerprintPrefix: ByteArray,
) : X509TrustManager {
    /** Set when the peer's certificate chain did not match the pairing link's CA pin. */
    @Volatile
    var pinMismatch: CaPinException? = null
        private set

    /** The leaf certificate DER that passed the pin check inside this handshake. */
    @Volatile
    var peerLeafDer: ByteArray? = null
        private set

    /** Set once the peer's certificate chain was confirmed against the pairing link's CA pin. */
    @Volatile
    var verified: Boolean = false
        private set

    override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?) {
        val encoded = chain.orEmpty().map { it.encoded }
        try {
            assertDirectCaPin(encoded, caFingerprintPrefix)
        } catch (e: CaPinException) {
            pinMismatch = e
            throw CertificateException(PAIR_TLS_CA_PIN_MISMATCH, e)
        }
        peerLeafDer = encoded.first()
        verified = true
    }

    override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?) =
        throw CertificateException("client certificates are not accepted here")

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}
