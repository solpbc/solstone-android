// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import app.solstone.core.identity.ClientCredential
import app.solstone.core.identity.PairingGeneration
import app.solstone.core.identity.PairingGraphSnapshot
import app.solstone.core.model.DirectEndpoint
import app.solstone.core.model.IdentityState
import app.solstone.core.model.PairedHome
import app.solstone.platform.identity.file.FilePairingGraph
import app.solstone.platform.identity.file.SecretProtector
import java.io.File
import kotlin.test.assertEquals

/** The app's own store for an older pairing, in [dir]. */
internal fun pairingOnDisk(dir: File) = FilePairingGraph(
    identityFile = File(dir, "identity.tsv"),
    credentialFile = File(dir, "credential.pem"),
    endpointFile = File(dir, "endpoint.txt"),
    commitMarkerFile = File(dir, "pairing.commit"),
    protector = object : SecretProtector {
        override fun protect(plaintext: ByteArray) = plaintext
        override fun unprotect(wrapped: ByteArray) = wrapped
    },
)

internal fun pairingOf(instance: String) = PairingGeneration(instance, "sha256:$instance")

/** Pairs with [instance], which answers at `<instance>.invalid`. */
internal fun FilePairingGraph.pair(instance: String) {
    val certificate = "-----BEGIN CERTIFICATE-----\n$instance\n-----END CERTIFICATE-----\n"
    installOrReplace(
        PairedHome(
            instanceId = instance,
            homeLabel = "Home",
            relayOrigin = null,
            caChainFingerprint = "sha256:ca",
            clientCertFingerprint = pairingOf(instance).clientCertFingerprint,
            observerHandle = null,
            deviceToken = null,
            expiresAt = null,
            state = IdentityState.PAIRED,
        ),
        ClientCredential(
            privateKeyPem = "-----BEGIN PRIVATE KEY-----\nkey\n-----END PRIVATE KEY-----\n",
            clientCertPem = certificate,
            caChainPem = listOf(certificate),
        ),
        DirectEndpoint("$instance.invalid", 7657),
        true,
    )
    assertEquals(pairingOf(instance), (currentSnapshot() as PairingGraphSnapshot.Committed).pairing)
}
