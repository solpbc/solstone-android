// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.os.Bundle
import app.solstone.core.identity.JournalConfirmationPolicy
import app.solstone.core.identity.PairingGraphSnapshot
import app.solstone.core.identity.confirmedFor
import app.solstone.core.model.IdentityState
import app.solstone.core.pl.PlHttpClient
import app.solstone.core.pl.openPairingClient
import app.solstone.core.push.NoticePending
import app.solstone.core.push.NoticeProbe
import app.solstone.core.push.NoticeResponse
import app.solstone.core.push.classifyNoticeProbe
import app.solstone.core.push.classifyNoticeResponse
import app.solstone.core.push.isNoticeNonce
import app.solstone.core.push.noticePendingForSave
import app.solstone.platform.pl.transport.conscrypt.openAuthenticatedLeaseClient
import app.solstone.platform.work.SyncStores
import java.io.IOException
import java.security.SecureRandom
import kotlinx.coroutines.CancellationException

internal const val NOTICE_LIST_PATH = "/api/notifications?limit=1"
internal const val NOTICE_READY_PATH = "/app/notifications/ready.json"
internal const val NOTICE_FETCH_MAX_BYTES = 64 * 1024

internal const val STATE_NOTICE_NONCE = "notice_nonce"
internal const val STATE_NOTICE_SCOPE = "notice_scope"
internal const val STATE_NOTICE_PATH = "notice_path"
internal const val STATE_NOTICE_NAVIGATED = "notice_navigated"

internal fun freshNoticeNonce(random: SecureRandom = SecureRandom()): String {
    val bytes = ByteArray(16)
    random.nextBytes(bytes)
    return bytes.joinToString("") { "%02x".format(it) }
}

internal fun fetchNoticeDocument(client: PlHttpClient, path: String): Pair<Int?, String?> {
    return try {
        val response = client.request(
            method = "GET",
            path = path,
            headers = mapOf(
                "Cache-Control" to "no-store",
                "Accept" to "application/json",
            ),
            body = null,
            maxResponseBytes = NOTICE_FETCH_MAX_BYTES,
        )
        response.status to response.bodyText()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null to null
    }
}

internal fun probeNoticeDocuments(fetch: (String) -> Pair<Int?, String?>): NoticeProbe {
    val (listStatus, listBody) = fetch(NOTICE_LIST_PATH)
    val list = classifyNoticeResponse(listStatus, listBody)
    val ready = if (list == NoticeResponse.Present) {
        val (readyStatus, readyBody) = fetch(NOTICE_READY_PATH)
        classifyNoticeResponse(readyStatus, readyBody)
    } else {
        null
    }
    return classifyNoticeProbe(list, ready)
}

internal fun probePairedNotice(stores: SyncStores): NoticeProbe {
    val snapshot = stores.publisher.currentSnapshot() as? PairingGraphSnapshot.Committed
        ?: return NoticeProbe.Offline
    val pairing = snapshot.pairing
    val confirmed = confirmedFor(
        JournalConfirmationPolicy.consults,
        stores.journalConfirmationStore,
        pairing.clientCertFingerprint,
    )
    if (snapshot.home.state != IdentityState.PAIRED ||
        !confirmed ||
        stores.pairingRefusalStore?.refusedFor(pairing) == true ||
        stores.handshakeGuard?.stopped(pairing) == true
    ) {
        return NoticeProbe.Offline
    }
    return try {
        val client = openPairingClient(
            publisher = stores.publisher,
            nextLegAfter = { true },
        ) { lease ->
            if (lease.snapshot.pairing != pairing) throw IOException("pairing changed")
            openAuthenticatedLeaseClient(lease)
        }
        client.use { probeNoticeDocuments { path -> fetchNoticeDocument(it, path) } }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        NoticeProbe.Offline
    }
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
