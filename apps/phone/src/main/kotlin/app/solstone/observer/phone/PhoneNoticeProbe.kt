// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.os.Bundle
import app.solstone.core.identity.JournalConfirmationPolicy
import app.solstone.core.identity.PairingGeneration
import app.solstone.core.identity.PairingGraphSnapshot
import app.solstone.core.identity.PairingLease
import app.solstone.core.identity.PairingPublisher
import app.solstone.core.identity.confirmedFor
import app.solstone.core.model.IdentityState
import app.solstone.core.pl.PlHttpClient
import app.solstone.core.pl.openPairingClient
import app.solstone.core.push.NOTICE_TEST_PAIRED_BODY
import app.solstone.core.push.NOTICE_TEST_PATH
import app.solstone.core.push.NoticeFetch
import app.solstone.core.push.NoticePending
import app.solstone.core.push.NoticeProbe
import app.solstone.core.push.isNoticeNonce
import app.solstone.core.push.noticePendingForSave
import app.solstone.core.push.parsePairedNoticeTestResponse
import app.solstone.core.push.probeNoticePair
import app.solstone.platform.pl.transport.conscrypt.openAuthenticatedLeaseClient
import app.solstone.platform.work.KeyedJournal
import app.solstone.platform.work.SyncStores
import app.solstone.platform.work.acquireKeyed
import app.solstone.platform.work.authorizedPairing
import app.solstone.platform.work.openAuthorizedClient
import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.security.SecureRandom
import kotlinx.coroutines.CancellationException

internal const val NOTICE_LIST_PATH = "/api/notifications?limit=1"
internal const val NOTICE_READY_PATH = "/app/notifications/ready.json"
internal const val NOTICE_PROBE_MAX_BYTES = 64 * 1024
internal const val NOTICE_FEED_MAX_BYTES = 512 * 1024

internal const val STATE_NOTICE_NONCE = "notice_nonce"
internal const val STATE_NOTICE_SCOPE = "notice_scope"
internal const val STATE_NOTICE_PATH = "notice_path"
internal const val STATE_NOTICE_NAVIGATED = "notice_navigated"
internal const val STATE_NOTICE_STATE_ID = "notice_state_id"
internal const val STATE_NOTICE_HOLD_FOR_RETRY = "notice_hold_for_retry"

internal fun freshNoticeNonce(random: SecureRandom = SecureRandom()): String {
    val bytes = ByteArray(16)
    random.nextBytes(bytes)
    return bytes.joinToString("") { "%02x".format(it) }
}

internal fun decodeNoticeBodyUtf8(bytes: ByteArray): Pair<String?, Boolean> = try {
    val decoder = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
    decoder.decode(ByteBuffer.wrap(bytes)).toString() to false
} catch (_: CharacterCodingException) {
    null to true
}

internal fun requestNoticeDocument(
    client: PlHttpClient,
    path: String,
    maxResponseBytes: Int = NOTICE_PROBE_MAX_BYTES,
): NoticeFetch {
    val response = client.request(
        method = "GET",
        path = path,
        headers = mapOf(
            "Cache-Control" to "no-store",
            "Accept" to "application/json",
        ),
        body = null,
        maxResponseBytes = maxResponseBytes,
    )
    val (body, truncated) = decodeNoticeBodyUtf8(response.body)
    return NoticeFetch(status = response.status, body = body, bodyTruncated = truncated)
}

internal fun fetchNoticeDocument(client: PlHttpClient, path: String): NoticeFetch = try {
    requestNoticeDocument(client, path, NOTICE_PROBE_MAX_BYTES)
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    NoticeFetch(null, null)
}

internal fun probeNoticeDocuments(fetch: (String) -> NoticeFetch): NoticeProbe = probeNoticePair(
    fetchList = { fetch(NOTICE_LIST_PATH) },
    fetchReady = { fetch(NOTICE_READY_PATH) },
)

internal fun eligibleNoticePairing(
    snapshot: PairingGraphSnapshot,
    confirmed: (String) -> Boolean,
    refused: (PairingGeneration) -> Boolean,
    handshakeStopped: (PairingGeneration) -> Boolean,
): PairingGeneration? {
    val committed = snapshot as? PairingGraphSnapshot.Committed ?: return null
    val pairing = committed.pairing
    if (committed.home.state != IdentityState.PAIRED ||
        !confirmed(pairing.clientCertFingerprint) ||
        refused(pairing) ||
        handshakeStopped(pairing)
    ) {
        return null
    }
    return pairing
}

internal fun eligibleNoticePairing(stores: SyncStores): PairingGeneration? {
    if (stores.keyedEnabled && stores.publisher.currentSnapshot() !is PairingGraphSnapshot.Committed) {
        return stores.authorizedPairing { !AgeSignalGate.closed() }?.takeIf { it.keyed }?.pairing
    }
    return eligibleNoticePairing(
        snapshot = stores.publisher.currentSnapshot(),
        confirmed = { fingerprint ->
            confirmedFor(
                JournalConfirmationPolicy.consults,
                stores.journalConfirmationStore,
                fingerprint,
            )
        },
        refused = { pairing -> stores.pairingRefusalStore?.refusedFor(pairing) == true },
        handshakeStopped = { pairing -> stores.handshakeGuard?.stopped(pairing) == true },
    )
}

internal fun <T> withKeyedNoticeClient(
    activeKeyed: () -> PairingGeneration?,
    acquireKeyed: () -> PairingGeneration?,
    openClient: (PairingGeneration) -> PlHttpClient,
    block: (PlHttpClient) -> T,
): T? {
    val pairing = activeKeyed() ?: acquireKeyed() ?: return null
    val client = try {
        openClient(pairing)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        return null
    }
    return try {
        block(client)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    } finally {
        try {
            (client as? Closeable)?.close()
        } catch (_: Throwable) {
        }
    }
}

private fun <T> withKeyedNoticeClient(stores: SyncStores, block: (PlHttpClient) -> T): T? {
    if (AgeSignalGate.closed()) return null
    return withKeyedNoticeClient(
        activeKeyed = { stores.authorizedPairing { !AgeSignalGate.closed() }?.takeIf { it.keyed }?.pairing },
        acquireKeyed = {
            if (!AgeSignalGate.closed() && stores.publisher.currentSnapshot() is PairingGraphSnapshot.Absent) {
                (stores.acquireKeyed(stop = { AgeSignalGate.closed() }) as? KeyedJournal.Admission)
                    ?.takeIf { it.isAlive() }
                    ?.pairing
            } else {
                null
            }
        },
        openClient = { pairing ->
            stores.openAuthorizedClient(
                expected = pairing,
                cancelled = { AgeSignalGate.closed() },
                allowed = { !AgeSignalGate.closed() },
            )
        },
        block = block,
    )
}

internal fun <T> probePairedNoticeWithGate(
    publisher: PairingPublisher,
    confirmed: (String) -> Boolean,
    refused: (PairingGeneration) -> Boolean,
    handshakeStopped: (PairingGeneration) -> Boolean,
    openLeaseClient: (PairingLease) -> T,
): NoticeProbe where T : PlHttpClient, T : Closeable {
    val pairing = eligibleNoticePairing(
        snapshot = publisher.currentSnapshot(),
        confirmed = confirmed,
        refused = refused,
        handshakeStopped = handshakeStopped,
    ) ?: return NoticeProbe.Offline
    return try {
        val client = openPairingClient(
            publisher = publisher,
        ) { lease ->
            if (lease.snapshot.pairing != pairing) throw IOException("pairing changed")
            openLeaseClient(lease)
        }
        client.use { probeNoticeDocuments { path -> fetchNoticeDocument(it, path) } }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        NoticeProbe.Offline
    }
}

internal fun probePairedNotice(stores: SyncStores): NoticeProbe {
    if (stores.keyedEnabled && stores.publisher.currentSnapshot() !is PairingGraphSnapshot.Committed) {
        return withKeyedNoticeClient(stores) { client ->
            probeNoticeDocuments { path -> fetchNoticeDocument(client, path) }
        } ?: NoticeProbe.Offline
    }
    return probePairedNoticeWithGate(
        publisher = stores.publisher,
        confirmed = { fingerprint ->
            confirmedFor(
                JournalConfirmationPolicy.consults,
                stores.journalConfirmationStore,
                fingerprint,
            )
        },
        refused = { pairing -> stores.pairingRefusalStore?.refusedFor(pairing) == true },
        handshakeStopped = { pairing -> stores.handshakeGuard?.stopped(pairing) == true },
        openLeaseClient = ::openAuthenticatedLeaseClient,
    )
}

internal fun sendPairedNoticeTest(client: PlHttpClient): Boolean {
    return try {
        val response = client.request(
            method = "POST",
            path = NOTICE_TEST_PATH,
            headers = mapOf(
                "Content-Type" to "application/json",
                "Accept" to "application/json",
                "Cache-Control" to "no-store",
            ),
            body = NOTICE_TEST_PAIRED_BODY.toByteArray(Charsets.UTF_8),
            maxResponseBytes = NOTICE_PROBE_MAX_BYTES,
        )
        parsePairedNoticeTestResponse(response.status, response.bodyText())
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }
}

internal fun <T> postPairedNoticeTestWithGate(
    publisher: PairingPublisher,
    confirmed: (String) -> Boolean,
    refused: (PairingGeneration) -> Boolean,
    handshakeStopped: (PairingGeneration) -> Boolean,
    openLeaseClient: (PairingLease) -> T,
): Boolean where T : PlHttpClient, T : Closeable {
    val pairing = eligibleNoticePairing(
        snapshot = publisher.currentSnapshot(),
        confirmed = confirmed,
        refused = refused,
        handshakeStopped = handshakeStopped,
    ) ?: return false
    return try {
        openPairingClient(
            publisher = publisher,
        ) { lease ->
            if (lease.snapshot.pairing != pairing) throw IOException("pairing changed")
            openLeaseClient(lease)
        }.use { client ->
            sendPairedNoticeTest(client)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }
}

internal fun postPairedNoticeTest(stores: SyncStores): Boolean {
    if (stores.keyedEnabled && stores.publisher.currentSnapshot() !is PairingGraphSnapshot.Committed) {
        return withKeyedNoticeClient(stores, ::sendPairedNoticeTest) ?: false
    }
    return postPairedNoticeTestWithGate(
        publisher = stores.publisher,
        confirmed = { fingerprint ->
            confirmedFor(
                JournalConfirmationPolicy.consults,
                stores.journalConfirmationStore,
                fingerprint,
            )
        },
        refused = { pairing -> stores.pairingRefusalStore?.refusedFor(pairing) == true },
        handshakeStopped = { pairing -> stores.handshakeGuard?.stopped(pairing) == true },
        openLeaseClient = ::openAuthenticatedLeaseClient,
    )
}

internal fun writeNoticePending(outState: Bundle, changingConfigurations: Boolean, pending: NoticePending?) {
    val kept = noticePendingForSave(changingConfigurations, pending) ?: return
    outState.putString(STATE_NOTICE_NONCE, kept.nonce)
    outState.putString(STATE_NOTICE_SCOPE, kept.scope)
    if (kept.openPath != null) outState.putString(STATE_NOTICE_PATH, kept.openPath)
    outState.putBoolean(STATE_NOTICE_NAVIGATED, kept.navigated)
}

internal fun readNoticePending(saved: Bundle): NoticePending? {
    val nonce = saved.getString(STATE_NOTICE_NONCE) ?: return null
    if (!isNoticeNonce(nonce)) return null
    val scope = saved.getString(STATE_NOTICE_SCOPE) ?: return null
    return NoticePending(
        nonce = nonce,
        scope = scope,
        openPath = saved.getString(STATE_NOTICE_PATH),
        navigated = saved.getBoolean(STATE_NOTICE_NAVIGATED),
    )
}

internal fun writeNoticeUiState(
    outState: Bundle,
    changingConfigurations: Boolean,
    pending: NoticePending?,
    stateId: String?,
    holdForRetry: Boolean,
) {
    if (!changingConfigurations) return
    writeNoticePending(outState, changingConfigurations = true, pending = pending)
    if (stateId != null) outState.putString(STATE_NOTICE_STATE_ID, stateId)
    outState.putBoolean(STATE_NOTICE_HOLD_FOR_RETRY, holdForRetry)
}
