// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.content.Intent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.solstone.core.identity.PairingGraphSnapshot
import app.solstone.core.pl.browser.JournalBrowserLifecycleListener
import app.solstone.core.push.NoticeProbe
import app.solstone.core.push.PushDeliveryState
import app.solstone.core.pl.browser.JournalBrowserOrigin
import app.solstone.core.pl.browser.JournalBrowserSession

internal interface JournalSheetSession {
    fun addLifecycleListener(listener: JournalBrowserLifecycleListener)
    fun removeLifecycleListener(listener: JournalBrowserLifecycleListener)
    fun holdPage(origin: String, onRetire: () -> Unit): AutoCloseable? = AutoCloseable {}
    fun preparing(value: Boolean) {}
    fun start(): JournalBrowserOrigin
    fun stop()
}

internal class LiveJournalSheetSession(
    private val session: JournalBrowserSession,
) : JournalSheetSession {
    override fun addLifecycleListener(listener: JournalBrowserLifecycleListener) = session.addLifecycleListener(listener)
    override fun removeLifecycleListener(listener: JournalBrowserLifecycleListener) = session.removeLifecycleListener(listener)
    override fun holdPage(origin: String, onRetire: () -> Unit) = session.holdPage(origin, onRetire)
    override fun preparing(value: Boolean) { session.preparingDashboard = value }
    override fun start(): JournalBrowserOrigin = session.start()
    override fun stop() = session.stop()
}

internal object PhoneJournalTestHooks {
    @Volatile var pairingSnapshotOverride: PairingGraphSnapshot? = null
    @Volatile var sessionOverride: (() -> JournalSheetSession)? = null
    @Volatile var keyedBrowserHostOverride: KeyedJournalBrowserHost? = null
    /** Where a web tile comes from, instead of the paired journal. */
    @Volatile var tilesConnect: (() -> app.solstone.core.pl.PlHttpClient)? = null
    /** Whose tiles those are, for Home's cards. */
    @Volatile var tilesPairing: app.solstone.core.identity.PairingGeneration? = null
    var journalOnline by mutableStateOf<Boolean?>(null)
    @Volatile var onJournalLookedFor: (() -> Unit)? = null
    @Volatile var heldInviteStoreOverride: PhoneHeldSocialJoinStore? = null
    @Volatile var socialStatusProbeOverride: (() -> SocialStatusProbeResult)? = null
    @Volatile var onSocialProbeResumed: (() -> Unit)? = null
    @Volatile var onLoadUrl: ((String) -> Unit)? = null
    @Volatile var onVisitedHistory: ((url: String, canGoBack: Boolean) -> Unit)? = null
    @Volatile var externalViewStarter: ((Intent) -> Unit)? = null
    @Volatile var onWebViewCreated: ((android.webkit.WebView) -> Unit)? = null
    @Volatile var noticeProbeOverride: (() -> NoticeProbe)? = null
    @Volatile var pairedNoticeTestOverride: (() -> Boolean)? = null
    @Volatile var localNoticeTestOverride: (() -> Boolean)? = null
    @Volatile var journalPushStateOverride: (() -> PushDeliveryState)? = null
    @Volatile var dashboardBackCapableOverride: Boolean? = null
    @Volatile var dashboardBackTimeoutMs: Long? = null

    fun reset() {
        pairingSnapshotOverride = null
        sessionOverride = null
        keyedBrowserHostOverride = null
        tilesConnect = null
        tilesPairing = null
        journalOnline = null
        onJournalLookedFor = null
        heldInviteStoreOverride = null
        socialStatusProbeOverride = null
        onSocialProbeResumed = null
        onLoadUrl = null
        onVisitedHistory = null
        externalViewStarter = null
        onWebViewCreated = null
        noticeProbeOverride = null
        pairedNoticeTestOverride = null
        localNoticeTestOverride = null
        journalPushStateOverride = null
        dashboardBackCapableOverride = null
        dashboardBackTimeoutMs = null
    }
}
