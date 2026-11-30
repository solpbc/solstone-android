// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.pl.transport.conscrypt

import app.solstone.core.crypto.certificateFromPem
import app.solstone.core.crypto.requireTls13
import app.solstone.core.identity.ClientCredential
import app.solstone.core.identity.CredentialCodec
import java.security.KeyStore
import java.security.SecureRandom
import java.security.Security
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import org.conscrypt.Conscrypt

private var conscryptInstalled = false

@Synchronized
fun installConscrypt() {
    if (conscryptInstalled) {
        return
    }
    try {
        if (Security.getProvider("Conscrypt") == null) {
            Security.insertProviderAt(Conscrypt.newProvider(), 1)
        }
    } catch (_: Throwable) {
        // Native Conscrypt library absent on host JVM; fallback to standard JDK TLS provider
    }
    conscryptInstalled = true
}

private fun newTlsContext(): SSLContext {
    installConscrypt()
    return try {
        SSLContext.getInstance("TLS", "Conscrypt")
    } catch (_: Throwable) {
        SSLContext.getInstance("TLS")
    }
}

fun certlessFactory(): SSLSocketFactory {
    return certlessContext().socketFactory
}

// A fresh context per dial: no session cache, so no resumed session can skip the CA-pin check
// inside the handshake, and [check] belongs to exactly one handshake.
internal fun directPairingFactory(check: DirectPairingPeerCheck): SSLSocketFactory {
    val context = newTlsContext()
    context.init(null, arrayOf<TrustManager>(check), SecureRandom())
    return context.socketFactory
}

fun authenticatedFactory(credential: ClientCredential): SSLSocketFactory {
    return authenticatedContext(credential, JournalPeerCheck(credential)).socketFactory
}

internal fun authenticatedFactory(credential: ClientCredential, check: JournalPeerCheck): SSLSocketFactory =
    authenticatedContext(credential, check).socketFactory

fun certlessEngine(host: String, port: Int): SSLEngine {
    val engine = certlessContext().createSSLEngine(host, port)
    configureClientEngine(engine)
    return engine
}

fun authenticatedEngine(credential: ClientCredential, host: String, port: Int): SSLEngine =
    authenticatedEngine(credential, JournalPeerCheck(credential), host, port)

internal fun authenticatedEngine(credential: ClientCredential, check: JournalPeerCheck, host: String, port: Int): SSLEngine {
    val engine = authenticatedContext(credential, check).createSSLEngine(host, port)
    configureClientEngine(engine)
    return engine
}

private fun certlessContext(): SSLContext {
    val context = newTlsContext()
    context.init(null, arrayOf<TrustManager>(TrustAllManager), SecureRandom())
    return context
}

// A fresh context per dial: no session cache, so no resumed session can skip the journal's check
// of this device's certificate, and the peer check below belongs to exactly one handshake.
private fun authenticatedContext(credential: ClientCredential, check: JournalPeerCheck): SSLContext {
    val context = newTlsContext()
    context.init(CredentialCodec.keyManagers(credential), arrayOf<TrustManager>(check), SecureRandom())
    return context
}

private fun configureClientEngine(engine: SSLEngine) {
    engine.useClientMode = true
    engine.enabledProtocols = requireTls13(engine.supportedProtocols)
}

internal fun trustManagersFor(credential: ClientCredential): Array<TrustManager> {
    val keys = KeyStore.getInstance(KeyStore.getDefaultType())
    keys.load(null, null)
    credential.caChainPem.forEachIndexed { index, pem ->
        keys.setCertificateEntry("ca-$index", certificateFromPem(pem))
    }
    val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
    factory.init(keys)
    return factory.trustManagers
}

private object TrustAllManager : X509TrustManager {
    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()

    @Throws(CertificateException::class)
    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit

    @Throws(CertificateException::class)
    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = Unit
}
