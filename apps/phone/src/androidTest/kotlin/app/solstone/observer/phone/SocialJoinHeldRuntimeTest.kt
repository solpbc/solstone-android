// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import app.solstone.core.i18n.phoneText
import app.solstone.core.identity.ClientCredential
import app.solstone.core.identity.GraphMutationResult
import app.solstone.core.identity.GraphRevisions
import app.solstone.core.identity.JournalMark
import app.solstone.core.identity.JournalMarkIcon
import app.solstone.core.identity.JournalMarkRecord
import app.solstone.core.identity.PairingGeneration
import app.solstone.core.identity.PairingGraphSnapshot
import app.solstone.core.model.IdentityState
import app.solstone.core.model.PairedHome
import app.solstone.core.pl.browser.JournalBrowserLifecycleListener
import app.solstone.core.pl.browser.BrowserHttpResponse
import app.solstone.core.pl.browser.JournalBrowserSession
import app.solstone.core.pl.browser.JournalBrowserUpstream
import app.solstone.core.pl.browser.JournalBrowserOrigin
import app.solstone.core.push.noticeScope
import app.solstone.platform.work.syncStores
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
class SocialJoinHeldRuntimeTest {
    // These tests revoke a live pairing, which publishes off main. The rule's default dispatcher is
    // unconfined, so a frame can then run on the publishing thread if main advances the test clock
    // at that moment. This one runs every frame on the thread that advances the clock, which is main.
    private val composeDispatcher = StandardTestDispatcher()

    @get:Rule
    val composeRule = createEmptyComposeRule(effectContext = composeDispatcher)

    @get:Rule
    val permissions: GrantPermissionRule = GrantPermissionRule.grant(
        Manifest.permission.RECORD_AUDIO,
        Manifest.permission.CAMERA,
        Manifest.permission.ACCESS_COARSE_LOCATION,
        Manifest.permission.POST_NOTIFICATIONS,
    )

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val loadedUrls = CopyOnWriteArrayList<String>()
    private val plcDid = "did:plc:ewvi7nxzyoun6zhxrhs64oiz"
    private val plcRef = "at:space/$plcDid/app.solstone.memory.shared/3lbq2zvzm6c2a"
    private val webRef = "at:space/did:web:spaces.example.test/app.solstone.memory.shared/3lbq2zvzm6c2a"

    @Before
    fun setUp() {
        resetObserverRuntime()
        resetPersistence(context)
        syncStores(context).journalConfirmationStore.confirm("client-fp")
        syncStores(context).pairingRefusalStore?.markAuthorized(PairingGeneration("test-instance", "client-fp"))
        loadedUrls.clear()
        PhoneJournalTestHooks.onLoadUrl = { loadedUrls.add(it) }
    }

    @After
    fun tearDown() {
        syncStores(context).pairingRefusalStore?.markAuthorized(PairingGeneration("test-instance", "client-fp"))
        runCatching { syncStores(context).publisher.forget() }
        resetPersistence(context)
        resetObserverRuntime()
        loadedUrls.clear()
    }

    @Test
    fun socialJoinNeedsUpdate_holdsOnDiskWithoutOpeningSessionOrLoggingSpaceRef() {
        Runtime.getRuntime().exec(arrayOf("logcat", "-c")).waitFor()
        PhoneJournalTestHooks.pairingSnapshotOverride = committedSnapshot()
        PhoneJournalTestHooks.sessionOverride = { error("browser session must not start when join is held") }
        PhoneJournalTestHooks.socialStatusProbeOverride = {
            SocialStatusProbeResult.Held(JoinHeldReason.NeedsUpdate)
        }

        val encoded = encodeComponent(plcRef)
        SocialLinkActivity(socialJoinIntent(plcRef)).use {
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodesWithTag("journalJoinHeldPane").fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals(
                JoinHeldButtonRole.Primary,
                composeRule.onNodeWithTag("journalJoinHeldTryAgain").fetchSemanticsNode().config.getOrNull(JoinHeldButtonRoleKey),
            )
            assertTrue(loadedUrls.isEmpty())
            assertEquals(plcRef, PhoneHeldSocialJoinStore(context).read())

            val paneText = collectText(composeRule.onNodeWithTag("journalJoinHeldPane").fetchSemanticsNode())
            assertFalse(paneText.contains(plcRef))
            assertFalse(paneText.contains(plcDid))
            assertFalse(paneText.contains("404"))
            assertFalse(paneText.contains("501"))

            val diag = PhoneDiagLog.installedSink()?.readAll().orEmpty()
            assertFalse(diag.contains(plcRef))
            assertFalse(diag.contains(plcDid))
            assertFalse(diag.contains(encoded))

            val logcat = Runtime.getRuntime().exec(arrayOf("logcat", "-d")).inputStream.bufferedReader().use { it.readText() }
            assertFalse(logcat.contains(plcRef))
            assertFalse(logcat.contains(plcDid))
            assertFalse(logcat.contains(encoded))
        }
    }

    @Test
    fun socialJoinNotReady_showsOpenJournalPrimary_andOpeningJournalKeepsInviteOnDisk() {
        PhoneJournalTestHooks.pairingSnapshotOverride = committedSnapshot()
        PhoneJournalTestHooks.sessionOverride = { FakeJournalSheetSession("http://127.0.0.1:8080/") }
        PhoneJournalTestHooks.socialStatusProbeOverride = {
            SocialStatusProbeResult.Held(JoinHeldReason.NotReady)
        }

        SocialLinkActivity(socialJoinIntent(webRef)).use {
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodesWithTag("journalJoinHeldPane").fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals(
                JoinHeldButtonRole.Primary,
                composeRule.onNodeWithTag("journalJoinHeldOpenJournal").fetchSemanticsNode().config.getOrNull(JoinHeldButtonRoleKey),
            )
            assertTrue(loadedUrls.isEmpty())
            assertEquals(webRef, PhoneHeldSocialJoinStore(context).read())

            composeRule.onNodeWithTag("journalJoinHeldOpenJournal").performScrollTo().performClick()
            composeRule.waitUntil(10_000) { loadedUrls.contains("http://127.0.0.1:8080/") }
            assertEquals(webRef, PhoneHeldSocialJoinStore(context).read())
        }
    }

    @Test
    fun tryAgainTransitionsThroughCheckingStillHeldUnreachableAndSupported() {
        PhoneJournalTestHooks.pairingSnapshotOverride = committedSnapshot()
        PhoneJournalTestHooks.sessionOverride = { FakeJournalSheetSession("http://127.0.0.1:8080/") }

        val probeEntered = CountDownLatch(1)
        val probeRelease = CountDownLatch(1)
        val callIndex = AtomicInteger(0)
        PhoneJournalTestHooks.socialStatusProbeOverride = {
            when (callIndex.getAndIncrement()) {
                0 -> SocialStatusProbeResult.Held(JoinHeldReason.NeedsUpdate)
                1 -> {
                    probeEntered.countDown()
                    probeRelease.await(5, TimeUnit.SECONDS)
                    SocialStatusProbeResult.Held(JoinHeldReason.NeedsUpdate)
                }
                2 -> SocialStatusProbeResult.Unreachable
                else -> SocialStatusProbeResult.Supported
            }
        }

        SocialLinkActivity(socialJoinIntent(plcRef)).use {
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodesWithTag("journalJoinHeldPane").fetchSemanticsNodes().isNotEmpty()
            }

            // 1. Tap try again: disabled + polite status while in flight, then still held.
            composeRule.onNodeWithTag("journalJoinHeldTryAgain").performScrollTo().performClick()
            assertTrue(probeEntered.await(5, TimeUnit.SECONDS))
            composeRule.waitUntil(5_000) {
                composeRule.onAllNodesWithTag("journalJoinHeldStatus").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("journalJoinHeldTryAgain").assertIsNotEnabled()
            assertEquals(
                LiveRegionMode.Polite,
                composeRule.onNodeWithTag("journalJoinHeldStatus").fetchSemanticsNode().config.getOrNull(SemanticsProperties.LiveRegion),
            )
            probeRelease.countDown()

            composeRule.waitUntil(10_000) {
                val nodes = composeRule.onAllNodesWithTag("journalJoinHeldTryAgain").fetchSemanticsNodes()
                nodes.isNotEmpty() && !nodes.first().config.contains(SemanticsProperties.Disabled)
            }
            composeRule.onNodeWithTag("journalJoinHeldStatus").assertIsDisplayed()
            assertEquals(plcRef, PhoneHeldSocialJoinStore(context).read())
            assertTrue(loadedUrls.isEmpty())

            // 2. Tap try again -> Unreachable: stays on JoinHeld with polite status and keeps invite on disk.
            composeRule.onNodeWithTag("journalJoinHeldTryAgain").performScrollTo().performClick()
            composeRule.waitUntil(10_000) {
                callIndex.get() >= 3 &&
                    composeRule.onAllNodesWithTag("journalJoinHeldTryAgain").fetchSemanticsNodes()
                        .firstOrNull()?.config?.contains(SemanticsProperties.Disabled) == false
            }
            composeRule.onNodeWithTag("journalJoinHeldPane").assertIsDisplayed()
            assertEquals(
                LiveRegionMode.Polite,
                composeRule.onNodeWithTag("journalJoinHeldStatus").fetchSemanticsNode().config.getOrNull(SemanticsProperties.LiveRegion),
            )
            assertEquals(plcRef, PhoneHeldSocialJoinStore(context).read())
            assertTrue(loadedUrls.isEmpty())

            // 3. Tap try again -> Supported: loads join path and clears held invite on disk.
            composeRule.onNodeWithTag("journalJoinHeldTryAgain").performScrollTo().performClick()
            val expectedUrl = "http://127.0.0.1:8080/app/experiences/?join=" + encodeComponent(plcRef)
            composeRule.waitUntil(10_000) { loadedUrls.contains(expectedUrl) }
            assertNull(PhoneHeldSocialJoinStore(context).read())
        }
    }

    @Test
    fun discardInviteClearsDiskAndDismissesSheet() {
        PhoneJournalTestHooks.pairingSnapshotOverride = committedSnapshot()
        PhoneJournalTestHooks.sessionOverride = { error("browser session must not start on discard") }
        PhoneJournalTestHooks.socialStatusProbeOverride = {
            SocialStatusProbeResult.Held(JoinHeldReason.NeedsUpdate)
        }

        SocialLinkActivity(socialJoinIntent(plcRef)).use {
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodesWithTag("journalJoinHeldPane").fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals(plcRef, PhoneHeldSocialJoinStore(context).read())

            composeRule.onNodeWithTag("journalJoinHeldDiscard").performScrollTo().performClick()
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodesWithTag("journalJoinHeldPane").fetchSemanticsNodes().isEmpty()
            }
            assertNull(PhoneHeldSocialJoinStore(context).read())
            assertTrue(loadedUrls.isEmpty())
        }
    }

    @Test
    fun dismissWithBackKeepsHeldInviteOnDisk() {
        PhoneJournalTestHooks.pairingSnapshotOverride = committedSnapshot()
        PhoneJournalTestHooks.sessionOverride = { error("browser session must not start on dismiss") }
        PhoneJournalTestHooks.socialStatusProbeOverride = {
            SocialStatusProbeResult.Held(JoinHeldReason.NeedsUpdate)
        }

        SocialLinkActivity(socialJoinIntent(plcRef)).use { host ->
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodesWithTag("journalJoinHeldPane").fetchSemanticsNodes().isNotEmpty()
            }
            lateinit var activity: PhoneShellActivity
            host.onActivity { activity = it }
            pressSystemBackWhenFocused(activity, dialog = false)
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodesWithTag("journalJoinHeldPane").fetchSemanticsNodes().isEmpty()
            }
            assertEquals(plcRef, PhoneHeldSocialJoinStore(context).read())
        }
    }

    @Test
    fun ordinaryJournalLinkDoesNotProbeOrClearHeldSocialInvite() {
        val store = PhoneHeldSocialJoinStore(context)
        assertTrue(store.save(plcRef))

        PhoneJournalTestHooks.pairingSnapshotOverride = committedSnapshot()
        PhoneJournalTestHooks.sessionOverride = { FakeJournalSheetSession("http://127.0.0.1:8080/") }
        PhoneJournalTestHooks.socialStatusProbeOverride = { error("ordinary journal open link must not run social probe") }

        val token = "ordinary_open_token_012345"
        SocialLinkActivity(journalLinkIntent(token)).use {
            composeRule.waitUntil(10_000) {
                loadedUrls.contains("http://127.0.0.1:8080/app/open/$token")
            }
            assertEquals(plcRef, store.read())
        }
    }

    @Test
    fun normalJournalOpenPreservesHeldInviteOn404And302AndReplaysOn200() {
        val store = PhoneHeldSocialJoinStore(context)
        assertTrue(store.save(plcRef))

        PhoneJournalTestHooks.pairingSnapshotOverride = committedSnapshot()
        PhoneJournalTestHooks.sessionOverride = { FakeJournalSheetSession("http://127.0.0.1:8080/") }
        val nextResult = AtomicReference<SocialStatusProbeResult>(SocialStatusProbeResult.Held(JoinHeldReason.NeedsUpdate))
        PhoneJournalTestHooks.socialStatusProbeOverride = { nextResult.get() }

        ActivityScenario.launch(PhoneShellActivity::class.java).use {
            // 1. 404: opens `/` normally, does NOT show JoinHeld, keeps invite on disk.
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodesWithTag("journalMarkPill").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("journalMarkPill").performClick()
            composeRule.waitUntil(10_000) { loadedUrls.size == 1 }
            assertEquals("http://127.0.0.1:8080/", loadedUrls.last())
            composeRule.onNodeWithTag("journalJoinHeldPane").assertDoesNotExist()
            assertEquals(plcRef, store.read())

            composeRule.onNodeWithTag("journalSheetClose").performClick()
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodesWithTag("journalSheetClose").fetchSemanticsNodes().isEmpty()
            }

            // 2. 302: opens `/` normally, keeps invite on disk.
            nextResult.set(SocialStatusProbeResult.Held(JoinHeldReason.NotReady))
            composeRule.onNodeWithTag("journalMarkPill").performClick()
            composeRule.waitUntil(10_000) { loadedUrls.size == 2 }
            assertEquals("http://127.0.0.1:8080/", loadedUrls.last())
            composeRule.onNodeWithTag("journalJoinHeldPane").assertDoesNotExist()
            assertEquals(plcRef, store.read())

            composeRule.onNodeWithTag("journalSheetClose").performClick()
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodesWithTag("journalSheetClose").fetchSemanticsNodes().isEmpty()
            }

            // 3. Unreachable: keeps invite on disk and shows offline failure without loading WebView.
            nextResult.set(SocialStatusProbeResult.Unreachable)
            composeRule.onNodeWithTag("journalMarkPill").performClick()
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodesWithTag("journalSheetFailed").fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals(2, loadedUrls.size)
            assertEquals(plcRef, store.read())

            composeRule.onNodeWithTag("journalSheetClose").performClick()
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodesWithTag("journalSheetClose").fetchSemanticsNodes().isEmpty()
            }

            // 4. 200: opens `/app/experiences/?join=...` and clears held invite on disk.
            nextResult.set(SocialStatusProbeResult.Supported)
            composeRule.onNodeWithTag("journalMarkPill").performClick()
            val expectedJoinUrl = "http://127.0.0.1:8080/app/experiences/?join=" + encodeComponent(plcRef)
            composeRule.waitUntil(10_000) { loadedUrls.contains(expectedJoinUrl) }
            assertNull(store.read())
        }
    }

    @Test
    fun socialJoinInitialUnreachableShowsFailedKeepsInviteAndRetriesToSupported() {
        PhoneJournalTestHooks.pairingSnapshotOverride = committedSnapshot()
        PhoneJournalTestHooks.sessionOverride = { FakeJournalSheetSession("http://127.0.0.1:8080/") }
        val nextResult = AtomicReference<SocialStatusProbeResult>(SocialStatusProbeResult.Unreachable)
        PhoneJournalTestHooks.socialStatusProbeOverride = { nextResult.get() }

        SocialLinkActivity(socialJoinIntent(plcRef)).use {
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodesWithTag("journalSheetFailed").fetchSemanticsNodes().isNotEmpty()
            }
            assertTrue(loadedUrls.isEmpty())
            assertEquals(plcRef, PhoneHeldSocialJoinStore(context).read())

            nextResult.set(SocialStatusProbeResult.Supported)
            composeRule.onNodeWithTag("journalSheetFailedRetry").performClick()
            val expectedUrl = "http://127.0.0.1:8080/app/experiences/?join=" + encodeComponent(plcRef)
            composeRule.waitUntil(10_000) { loadedUrls.contains(expectedUrl) }
            assertNull(PhoneHeldSocialJoinStore(context).read())
        }
    }

    @Test
    fun socialJoinWhileUnconfirmedPersistsOnDiskAndProbesOnlyAfterConfirmation() {
        seedUnconfirmedLinkPairing()
        val probeCalls = AtomicInteger(0)
        PhoneJournalTestHooks.sessionOverride = { error("browser session must not start when join is held") }
        PhoneJournalTestHooks.socialStatusProbeOverride = {
            probeCalls.incrementAndGet()
            SocialStatusProbeResult.Held(JoinHeldReason.NeedsUpdate)
        }

        SocialLinkActivity(socialJoinIntent(plcRef)).use {
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodesWithTag("pairingYes").fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals(plcRef, PhoneHeldSocialJoinStore(context).read())
            assertEquals(0, probeCalls.get())
            assertTrue(loadedUrls.isEmpty())

            composeRule.onNodeWithTag("pairingYes").performScrollTo().performClick()
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodesWithTag("journalJoinHeldPane").fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals(1, probeCalls.get())
            assertEquals(plcRef, PhoneHeldSocialJoinStore(context).read())
        }
    }

    @Test
    fun recreateWhileJoinHeldPreservesHeldStateAndDiskInvite() {
        PhoneJournalTestHooks.pairingSnapshotOverride = committedSnapshot()
        PhoneJournalTestHooks.sessionOverride = { error("browser session must not start when join is held") }
        PhoneJournalTestHooks.socialStatusProbeOverride = {
            SocialStatusProbeResult.Held(JoinHeldReason.NeedsUpdate)
        }

        SocialLinkActivity(socialJoinIntent(plcRef)).use { host ->
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodesWithTag("journalJoinHeldPane").fetchSemanticsNodes().isNotEmpty()
            }
            host.recreate()
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodesWithTag("journalJoinHeldPane").fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals(plcRef, PhoneHeldSocialJoinStore(context).read())
            assertTrue(loadedUrls.isEmpty())
        }
    }

    private fun waitForTag(tag: String) {
        composeRule.waitUntil(10_000) { composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun dismissSaveFailure() {
        waitForTag("inviteSaveFailureClose")
        composeRule.onNodeWithText(phoneText("android.journal.join.held.save.failed")).assertIsDisplayed()
        composeRule.onNodeWithText(phoneText("android.shellactivity.copyfulllinkchat")).assertDoesNotExist()
        composeRule.onNodeWithTag("inviteSaveFailureClose").performClick()
        composeRule.waitForIdle()
    }

    private fun assertOnlyJoin(ref: String) {
        composeRule.waitUntil(10_000) { loadedUrls.isNotEmpty() }
        assertTrue(loadedUrls.singleOrNull() == "http://127.0.0.1:8080/app/experiences/?join=" + encodeComponent(ref))
    }

    private fun withInviteFile(block: (PhoneHeldSocialJoinStore, java.io.File) -> Unit) {
        val dir = Files.createTempDirectory(context.cacheDir.toPath(), "held").toFile()
        val store = PhoneHeldSocialJoinStore(dir.resolve(PhoneHeldSocialJoinStore.FILE_NAME))
        PhoneJournalTestHooks.heldInviteStoreOverride = store
        PhoneJournalTestHooks.pairingSnapshotOverride = committedSnapshot()
        PhoneJournalTestHooks.sessionOverride = { FakeJournalSheetSession() }
        try {
            block(store, dir)
        } finally {
            PhoneJournalTestHooks.heldInviteStoreOverride = null
            dir.setWritable(true)
            dir.deleteRecursively()
        }
    }

    @Test
    fun failedColdSaveWithoutPriorInviteDoesNotNavigate() = withInviteFile { store, dir ->
        PhoneJournalTestHooks.socialStatusProbeOverride = { error("no invite to probe") }
        assertTrue(dir.setWritable(false, false))
        SocialLinkActivity(socialJoinIntent(webRef)).use { host ->
            dismissSaveFailure()
            host.onActivity { assertEquals(0L, it.journalOpenSequenceForTest()) }
            assertTrue(store.read() == null && loadedUrls.isEmpty())
        }
    }

    @Test
    fun failedReplacementDoesNotReplayOldInviteUntilAnIndependentOpen() = withInviteFile { store, dir ->
        val probes = AtomicInteger()
        PhoneJournalTestHooks.socialStatusProbeOverride = {
            probes.incrementAndGet()
            SocialStatusProbeResult.Supported
        }
        assertTrue(store.save(plcRef))
        assertTrue(dir.setWritable(false, false))
        SocialLinkActivity(socialJoinIntent(webRef)).use { host ->
            waitForTag("inviteSaveFailureClose")
            host.recreate()
            dismissSaveFailure()
            host.onActivity { assertEquals(0L, it.journalOpenSequenceForTest()) }
            assertTrue(store.read() == plcRef && loadedUrls.isEmpty())
            assertEquals(0, probes.get())
        }
        assertTrue(dir.setWritable(true))
        ActivityScenario.launch(PhoneShellActivity::class.java).use {
            waitForTag("journalMarkPill")
            assertEquals(0, probes.get())
            composeRule.onNodeWithTag("journalMarkPill").performClick()
            assertOnlyJoin(plcRef)
            assertEquals(1, probes.get())
            assertTrue(store.read() == null)
        }
    }

    @Test
    fun failedReplacementLeavesVisibleInviteAloneAndRetryOpensOnlyNewInvite() = withInviteFile { store, dir ->
        val probes = AtomicInteger()
        PhoneJournalTestHooks.socialStatusProbeOverride = {
            if (probes.getAndIncrement() == 0) SocialStatusProbeResult.Held(JoinHeldReason.NeedsUpdate)
            else SocialStatusProbeResult.Supported
        }
        SocialLinkActivity(socialJoinIntent(plcRef)).use { host ->
            waitForTag("journalJoinHeldPane")
            assertTrue(dir.setWritable(false, false))
            host.deliver(webRef)
            dismissSaveFailure()
            composeRule.onNodeWithTag("journalJoinHeldPane").assertIsDisplayed()
            host.onActivity { assertEquals(1L, it.journalOpenSequenceForTest()) }
            assertEquals(1, probes.get())
            assertTrue(store.read() == plcRef && loadedUrls.isEmpty())
            assertTrue(dir.setWritable(true))
            host.deliver(webRef)
            assertOnlyJoin(webRef)
            assertTrue(store.read() == null)
            assertEquals(2, probes.get())
        }
    }

    @Test
    fun successfulReplacementWaitsForConfirmationAcrossRecreation() = withInviteFile { store, _ ->
        PhoneJournalTestHooks.pairingSnapshotOverride = null
        seedUnconfirmedLinkPairing()
        val probes = AtomicInteger()
        PhoneJournalTestHooks.socialStatusProbeOverride = {
            probes.incrementAndGet()
            SocialStatusProbeResult.Supported
        }
        SocialLinkActivity(socialJoinIntent(plcRef)).use { host ->
            waitForTag("pairingYes")
            host.deliver(webRef)
            host.recreate()
            waitForTag("pairingYes")
            assertTrue(store.read() == webRef && loadedUrls.isEmpty())
            assertEquals(0, probes.get())
            composeRule.onNodeWithTag("pairingYes").performScrollTo().performClick()
            assertOnlyJoin(webRef)
            assertEquals(1, probes.get())
            assertTrue(store.read() == null)
        }
    }

    @Test
    fun failedReplacementDisarmsRestoredInviteBeforeConfirmation() = waitingReplacement(social = true)

    @Test
    fun failedReplacementPreservesPendingJournalPathBeforeConfirmation() = waitingReplacement(social = false)

    private fun waitingReplacement(social: Boolean) = withInviteFile { store, dir ->
        PhoneJournalTestHooks.pairingSnapshotOverride = null
        seedUnconfirmedLinkPairing()
        PhoneJournalTestHooks.socialStatusProbeOverride = { error("superseded invite") }
        assertTrue(store.save(plcRef))
        val token = "ordinary_open_token_012345"
        SocialLinkActivity(if (social) socialJoinIntent(plcRef) else journalLinkIntent(token)).use { host ->
            waitForTag("pairingYes")
            host.recreate()
            waitForTag("pairingYes")
            assertTrue(dir.setWritable(false, false))
            host.deliver(webRef)
            dismissSaveFailure()
            host.recreate()
            waitForTag("pairingYes")
            composeRule.onNodeWithTag("pairingYes").performScrollTo().performClick()
            composeRule.waitUntil(10_000) { composeRule.onAllNodesWithTag("pairingYes").fetchSemanticsNodes().isEmpty() }
            if (social) {
                waitForTag("journalMarkPill")
                host.onActivity { assertEquals(0L, it.journalOpenSequenceForTest()) }
                assertTrue(loadedUrls.isEmpty())
            } else {
                composeRule.waitUntil(10_000) { loadedUrls.isNotEmpty() }
                assertTrue(loadedUrls.singleOrNull() == "http://127.0.0.1:8080/app/open/$token")
            }
            assertTrue(store.read() == plcRef)
        }
    }

    // Hold a real IO probe while the main thread accepts another intent or discards.
    private inner class DelayedSupport {
        private val entered = CountDownLatch(1)
        private val release = CountDownLatch(1)
        private val returned = CountDownLatch(1)

        fun probe(): SocialStatusProbeResult {
            entered.countDown()
            check(release.await(30, TimeUnit.SECONDS))
            returned.countDown()
            return SocialStatusProbeResult.Supported
        }

        fun awaitProbe() = composeRule.waitUntil(10_000) { entered.count == 0L }

        fun finish() {
            release.countDown()
            assertTrue(returned.await(10, TimeUnit.SECONDS))
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        }
    }

    @Test
    fun lateSupportForReplacedInviteCannotOpenOrClearTheNewInvite() = replaceDuringProbe(save = true)

    @Test
    fun failedReplacementDoesNotRestartOrCancelAnActiveProbe() = replaceDuringProbe(save = false)

    @Test
    fun replacementBeforeNextFrameMustNotStartOldBrowserSession() =
        replaceDuringProbe(save = true, beforeFrame = ProbeEntry.Explicit)

    @Test
    fun replacementBeforeNextFrameSupersedesAnOrdinaryHeldProbe() =
        replaceDuringProbe(save = true, beforeFrame = ProbeEntry.Normal)

    @Test
    fun replacementBeforeNextFrameSupersedesAHeldRecheck() =
        replaceDuringProbe(save = true, beforeFrame = ProbeEntry.Recheck)

    @Test
    fun failedThirdInviteCannotReviveSupersededProbe() =
        replaceDuringProbe(save = true, beforeFrame = ProbeEntry.ThirdFailed)

    /** Waits for [latch] while main runs the work already due. Time stands still, so no frame runs. */
    private fun awaitWithoutFrame(latch: CountDownLatch): Boolean {
        repeat(250) {
            InstrumentationRegistry.getInstrumentation().runOnMainSync { composeDispatcher.scheduler.runCurrent() }
            if (latch.await(20, TimeUnit.MILLISECONDS)) return true
        }
        return false
    }

    private enum class ProbeEntry { Explicit, Normal, Recheck, ThirdFailed }

    private fun replaceDuringProbe(save: Boolean, beforeFrame: ProbeEntry? = null) = withInviteFile { store, dir ->
        val starts = AtomicInteger()
        PhoneJournalTestHooks.sessionOverride = { FakeJournalSheetSession(starts = starts) }
        val initial = DelayedSupport()
        val probes = AtomicInteger(if (beforeFrame == ProbeEntry.Recheck) -1 else 0)
        PhoneJournalTestHooks.socialStatusProbeOverride = {
            when (probes.getAndIncrement()) {
                -1 -> SocialStatusProbeResult.Held(JoinHeldReason.NeedsUpdate)
                0 -> initial.probe()
                1 -> SocialStatusProbeResult.Held(JoinHeldReason.NotReady)
                else -> SocialStatusProbeResult.Supported
            }
        }
        val launch = if (beforeFrame == ProbeEntry.Normal) {
            assertTrue(store.save(plcRef))
            Intent(context, PhoneShellActivity::class.java)
        } else socialJoinIntent(plcRef)
        SocialLinkActivity(launch).use { host ->
            if (beforeFrame == ProbeEntry.Normal) {
                waitForTag("journalMarkPill")
                composeRule.onNodeWithTag("journalMarkPill").performClick()
            } else if (beforeFrame == ProbeEntry.Recheck) {
                waitForTag("journalJoinHeldPane")
                composeRule.onNodeWithTag("journalJoinHeldTryAgain").performScrollTo().performClick()
            }
            initial.awaitProbe()
            if (!save) assertTrue(dir.setWritable(false, false))
            if (beforeFrame != null) {
                // The new intent has saved B but Compose has not yet consumed its pending open.
                val resumed = CountDownLatch(1)
                PhoneJournalTestHooks.onSocialProbeResumed = { resumed.countDown() }
                composeRule.mainClock.autoAdvance = false
                try {
                    host.deliver(webRef)
                    assertTrue(store.read() == webRef)
                    if (beforeFrame == ProbeEntry.ThirdFailed) {
                        assertTrue(dir.setWritable(false, false))
                        host.deliver(webRef.replace("spaces.example.test", "third.example.test"))
                    }
                    initial.finish()
                    assertTrue("old probe must resume before advancing", awaitWithoutFrame(resumed))
                    // A main-thread barrier after the continuation, while the frame is still paused.
                    host.onActivity { assertEquals(1L, it.journalOpenSequenceForTest()) }
                    assertTrue(store.read() == webRef && loadedUrls.isEmpty())
                    assertEquals(0, starts.get())
                } finally {
                    PhoneJournalTestHooks.onSocialProbeResumed = null
                    composeRule.mainClock.autoAdvance = true
                }
            } else {
                host.deliver(webRef)
            }
            if (beforeFrame == ProbeEntry.ThirdFailed) {
                dismissSaveFailure()
                host.recreate()
                waitForTag("journalMarkPill")
                host.onActivity { assertFalse(it.isJournalOpenForTest()) }
                assertTrue(store.read() == webRef && loadedUrls.isEmpty())
                assertEquals(1, probes.get())
                assertTrue(dir.setWritable(true))
                PhoneJournalTestHooks.socialStatusProbeOverride = { SocialStatusProbeResult.Supported }
                composeRule.onNodeWithTag("journalMarkPill").performClick()
                assertOnlyJoin(webRef)
            } else if (save) {
                waitForTag("journalJoinHeldPane")
                if (beforeFrame == null) initial.finish()
                composeRule.waitForIdle()
                assertEquals(0, starts.get())
                assertTrue(loadedUrls.isEmpty() && store.read() == webRef)
                composeRule.onNodeWithTag("journalJoinHeldTryAgain").performScrollTo().performClick()
                assertOnlyJoin(webRef)
            } else {
                dismissSaveFailure()
                assertTrue(store.read() == plcRef && loadedUrls.isEmpty())
                host.onActivity { assertEquals(1L, it.journalOpenSequenceForTest()) }
                assertTrue(dir.setWritable(true))
                initial.finish()
                assertOnlyJoin(plcRef)
                assertEquals(1, probes.get())
            }
            assertEquals(1, starts.get())
            assertTrue(store.read() == null)
        }
    }

    @Test
    fun deniedDiscardResetsCheckingIgnoresLateSupportAndCanRetry() = discardDuringRecheck(deny = true)

    @Test
    fun successfulDiscardCannotReopenOnLateSupport() = discardDuringRecheck(deny = false)

    private fun discardDuringRecheck(deny: Boolean) = withInviteFile { store, dir ->
        val delayed = DelayedSupport()
        val probes = AtomicInteger()
        PhoneJournalTestHooks.socialStatusProbeOverride = {
            if (probes.getAndIncrement() == 0) SocialStatusProbeResult.Held(JoinHeldReason.NeedsUpdate)
            else delayed.probe()
        }
        SocialLinkActivity(socialJoinIntent(plcRef)).use { host ->
            waitForTag("journalJoinHeldPane")
            composeRule.onNodeWithTag("journalJoinHeldTryAgain").performScrollTo().performClick()
            delayed.awaitProbe()
            if (deny) assertTrue(dir.setWritable(false, false))
            composeRule.onNodeWithTag("journalJoinHeldDiscard").performScrollTo().performClick()
            if (deny) {
                composeRule.onNodeWithTag("journalJoinHeldTryAgain").assertIsEnabled()
                composeRule.onNodeWithTag("journalJoinHeldDiscard").assertIsEnabled()
                composeRule.onNodeWithText(phoneText("android.journal.join.held.discard.failed")).performScrollTo().assertIsDisplayed()
                assertTrue(store.read() == plcRef)
                assertTrue(dir.setWritable(true))
            }
            val resumed = CountDownLatch(1)
            if (deny) PhoneJournalTestHooks.onSocialProbeResumed = { resumed.countDown() }
            delayed.finish()
            if (deny) assertTrue(awaitWithoutFrame(resumed))
            composeRule.waitForIdle()
            if (deny) {
                assertTrue(store.read() == plcRef && loadedUrls.isEmpty())
                composeRule.onNodeWithTag("journalJoinHeldDiscard").performScrollTo().performClick()
            }
            composeRule.waitUntil(10_000) { composeRule.onAllNodesWithTag("journalSheetClose").fetchSemanticsNodes().isEmpty() }
            host.onActivity { assertFalse(it.isJournalOpenForTest()) }
            assertTrue(store.read() == null && loadedUrls.isEmpty())
        }
    }

    @Test
    fun deniedCleanupAfterHandoffKeepsDestinationAndWarnsWithoutRetrying() = withInviteFile { store, dir ->
        val delayed = DelayedSupport()
        PhoneJournalTestHooks.socialStatusProbeOverride = delayed::probe
        val expectedPath = "/app/experiences/?join=" + encodeComponent(webRef)
        val requested = CountDownLatch(1)
        val upstream = object : JournalBrowserUpstream {
            override val isPoisoned = false
            override fun request(
                method: String,
                path: String,
                headers: Map<String, String>,
                body: ByteArray?,
            ): BrowserHttpResponse {
                if (path == expectedPath) requested.countDown()
                return BrowserHttpResponse(
                    status = 200,
                    headers = listOf("Content-Type" to "text/html"),
                    body = "<!doctype html><title>fixture</title>".encodeToByteArray(),
                )
            }
            override fun close() {}
        }
        PhoneJournalTestHooks.sessionOverride = {
            LiveJournalSheetSession(
                JournalBrowserSession(
                    pairing = { PairingGeneration("test-instance", "client-fp") },
                    upstreamFactory = { upstream },
                    diag = {},
                ),
            )
        }
        SocialLinkActivity(socialJoinIntent(webRef)).use {
            delayed.awaitProbe()
            assertTrue(dir.setWritable(false, false))
            delayed.finish()
            waitForTag("journalSheetNotice")
            composeRule.onNodeWithText(phoneText("android.journal.join.held.cleanup.failed")).assertIsDisplayed()
            composeRule.onNodeWithTag("journalSheetNotice-dismiss").performClick()
            composeRule.onNodeWithTag("journalJoinHeldPane").assertDoesNotExist()
            composeRule.waitUntil(10_000) { requested.count == 0L }
            assertTrue(loadedUrls.singleOrNull()?.endsWith(expectedPath) == true)
            assertTrue(store.read() == webRef)
        }
    }

    @Test
    fun pairingStoppedFromSocialJoinNormalAndTryAgainOpensPairingRepairAndKeepsHeldInvite() {
        // 1. SocialJoin target returns PairingStopped -> opens pairing repair, closes sheet, keeps invite.
        withInviteFile { store, _ ->
            PhoneJournalTestHooks.socialStatusProbeOverride = { SocialStatusProbeResult.PairingStopped }
            SocialLinkActivity(socialJoinIntent(plcRef)).use { host ->
                waitForTag("pairingPaste")
                host.onActivity { assertFalse(it.isJournalOpenForTest()) }
                composeRule.onNodeWithTag("journalSheetFailed").assertDoesNotExist()
                assertEquals(plcRef, store.read())
                assertTrue(loadedUrls.isEmpty())
            }
        }

        // 2. Normal open with a held invite returns PairingStopped -> opens pairing repair, closes sheet, keeps invite.
        withInviteFile { store, _ ->
            assertTrue(store.save(plcRef))
            PhoneJournalTestHooks.socialStatusProbeOverride = { SocialStatusProbeResult.PairingStopped }
            SocialLinkActivity(Intent(context, PhoneShellActivity::class.java)).use { host ->
                waitForTag("journalMarkPill")
                composeRule.onNodeWithTag("journalMarkPill").performClick()
                waitForTag("pairingPaste")
                host.onActivity { assertFalse(it.isJournalOpenForTest()) }
                composeRule.onNodeWithTag("journalSheetFailed").assertDoesNotExist()
                assertEquals(plcRef, store.read())
                assertTrue(loadedUrls.isEmpty())
            }
        }

        // 3. JoinHeld "Try again" returns PairingStopped -> opens pairing repair, closes sheet, keeps invite.
        withInviteFile { store, _ ->
            val probes = AtomicInteger()
            PhoneJournalTestHooks.socialStatusProbeOverride = {
                if (probes.getAndIncrement() == 0) SocialStatusProbeResult.Held(JoinHeldReason.NeedsUpdate)
                else SocialStatusProbeResult.PairingStopped
            }
            SocialLinkActivity(socialJoinIntent(plcRef)).use { host ->
                waitForTag("journalJoinHeldPane")
                composeRule.onNodeWithTag("journalJoinHeldTryAgain").performScrollTo().performClick()
                waitForTag("pairingPaste")
                host.onActivity { assertFalse(it.isJournalOpenForTest()) }
                composeRule.onNodeWithTag("journalSheetFailed").assertDoesNotExist()
                assertEquals(plcRef, store.read())
                assertTrue(loadedUrls.isEmpty())
            }
        }
    }

    @Test
    fun liveRevokeDuringOpenSocialProbeOpensPairingRepairAndKeepsHeldInvite() = withInviteFile { store, _ ->
        PhoneJournalTestHooks.pairingSnapshotOverride = null
        val pairing = seedConfirmedLivePairing(IdentityState.PAIRED)
        val delayed = DelayedSupport()
        PhoneJournalTestHooks.socialStatusProbeOverride = delayed::probe
        SocialLinkActivity(socialJoinIntent(plcRef)).use { host ->
            delayed.awaitProbe()
            // Simulate HandshakeGuard.enforce revoking FilePairingGraph BEFORE the probe returns
            // and without pairingRefusalStore.refusedFor(pairing) set.
            val revokeResult = syncStores(context).publisher.revokePairing(pairing)
            assertTrue("revoke failed: $revokeResult", revokeResult is GraphMutationResult.Applied)
            assertFalse(syncStores(context).pairingRefusalStore?.refusedFor(pairing) == true)

            waitForTag("pairingPaste")
            host.onActivity { assertFalse(it.isJournalOpenForTest()) }
            composeRule.onNodeWithTag("journalSheetFailed").assertDoesNotExist()
            delayed.finish()
            composeRule.waitForIdle()
            host.onActivity { assertFalse(it.isJournalOpenForTest()) }
            assertEquals(plcRef, store.read())
            assertTrue(loadedUrls.isEmpty())
        }
    }

    @Test
    fun revokedPairingDoesNotLaunchPairingRepairWhenJournalClosedOrAlreadyInEntry() {
        // 1. Background revocation while journalOpen == false keeps pairing overlay closed.
        withInviteFile { _, _ ->
            PhoneJournalTestHooks.pairingSnapshotOverride = null
            val pairing = seedConfirmedLivePairing(IdentityState.PAIRED)
            SocialLinkActivity(Intent(context, PhoneShellActivity::class.java)).use { host ->
                waitForTag("journalMarkPill")
                host.onActivity { assertFalse(it.isJournalOpenForTest()) }
                assertTrue(syncStores(context).publisher.revokePairing(pairing) is GraphMutationResult.Applied)
                composeRule.waitForIdle()
                assertTrue(composeRule.onAllNodesWithTag("pairingPaste").fetchSemanticsNodes().isEmpty())
                assertTrue(composeRule.onAllNodesWithTag("pairingScanCode").fetchSemanticsNodes().isEmpty())
                assertTrue(composeRule.onAllNodesWithTag("pairingLinkField").fetchSemanticsNodes().isEmpty())
            }
        }

        // 2. Cold launch with REVOKED pairing keeps pairing overlay closed.
        withInviteFile { _, _ ->
            PhoneJournalTestHooks.pairingSnapshotOverride = null
            seedConfirmedLivePairing(IdentityState.REVOKED)
            SocialLinkActivity(Intent(context, PhoneShellActivity::class.java)).use { host ->
                waitForTag("journalMarkPill")
                host.onActivity { assertFalse(it.isJournalOpenForTest()) }
                assertTrue(composeRule.onAllNodesWithTag("pairingPaste").fetchSemanticsNodes().isEmpty())
                assertTrue(composeRule.onAllNodesWithTag("pairingScanCode").fetchSemanticsNodes().isEmpty())
                assertTrue(composeRule.onAllNodesWithTag("pairingLinkField").fetchSemanticsNodes().isEmpty())
            }
        }

        // 3. Revocation while journalOpen == true AND PhonePairingSession.Entry is already active
        // clears journalOpen without hijacking Entry into Scanning.
        withInviteFile { _, _ ->
            PhoneJournalTestHooks.pairingSnapshotOverride = null
            val pairing = seedConfirmedLivePairing(IdentityState.PAIRED)
            val delayed = DelayedSupport()
            PhoneJournalTestHooks.socialStatusProbeOverride = delayed::probe
            SocialLinkActivity(socialJoinIntent(plcRef)).use { host ->
                delayed.awaitProbe()
                host.onActivity { assertTrue(it.isJournalOpenForTest()) }
                val pairIntent = Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("https://go.solstone.app/p#0R0J6HB7H6NWVVR1VTPVXVYAZTXBW0938NKRKAYDXW00"),
                ).setClass(context, PhoneShellActivity::class.java)
                host.onActivity { activity ->
                    InstrumentationRegistry.getInstrumentation().callActivityOnNewIntent(activity, pairIntent)
                }
                waitForTag("pairingLinkField")
                assertTrue(syncStores(context).publisher.revokePairing(pairing) is GraphMutationResult.Applied)
                composeRule.waitUntil(10_000) {
                    var open = true
                    host.onActivity { open = it.isJournalOpenForTest() }
                    !open
                }
                composeRule.onNodeWithTag("pairingLinkField").assertIsDisplayed()
                assertTrue(composeRule.onAllNodesWithTag("pairingPaste").fetchSemanticsNodes().isEmpty())
                delayed.finish()
            }
        }
    }

    @Test
    fun revokedSnapshotRefusesAllJournalOpenEntryPointsWithoutRefusalStore() {
        val path = "/app/health"
        // Positive PAIRED control across all 4 entry points: openJournalAt, EXTRA_JOURNAL_OPEN,
        // solstone://journal intent, and journalMarkPill tap.
        for (state in listOf(IdentityState.PAIRED, IdentityState.REVOKED)) {
            val expectOpen = state == IdentityState.PAIRED
            val snapshot = committedSnapshot(state)

            // 1. openJournalAt
            loadedUrls.clear()
            PhoneJournalTestHooks.pairingSnapshotOverride = snapshot
            PhoneJournalTestHooks.sessionOverride = { FakeJournalSheetSession() }
            SocialLinkActivity(Intent(context, PhoneShellActivity::class.java)).use { host ->
                waitForTag("journalMarkPill")
                var accepted = false
                host.onActivity { accepted = it.openJournalAt(path) }
                assertEquals("openJournalAt state=$state", expectOpen, accepted)
                if (expectOpen) {
                    composeRule.waitUntil(10_000) { loadedUrls.any { it.endsWith(path) } }
                } else {
                    composeRule.waitForIdle()
                    host.onActivity { assertFalse(it.isJournalOpenForTest()) }
                    assertTrue(loadedUrls.isEmpty())
                }
            }

            // 2. Scoped EXTRA_JOURNAL_OPEN intent
            loadedUrls.clear()
            PhoneJournalTestHooks.pairingSnapshotOverride = snapshot
            PhoneJournalTestHooks.sessionOverride = { FakeJournalSheetSession() }
            val scopedOpen = Intent(context, PhoneShellActivity::class.java).apply {
                putExtra(JournalPushPoster.EXTRA_JOURNAL_OPEN, path)
                putExtra(
                    JournalPushPoster.EXTRA_NOTICE_SCOPE,
                    noticeScope(snapshot.home.instanceId, snapshot.home.clientCertFingerprint),
                )
            }
            SocialLinkActivity(scopedOpen).use { host ->
                if (expectOpen) {
                    composeRule.waitUntil(10_000) { loadedUrls.any { it.endsWith(path) } }
                    host.onActivity { assertTrue(it.isJournalOpenForTest()) }
                } else {
                    waitForTag("journalMarkPill")
                    composeRule.waitForIdle()
                    host.onActivity { assertFalse(it.isJournalOpenForTest()) }
                    assertTrue(loadedUrls.isEmpty())
                }
            }

            // 3. solstone://journal intent (site 3)
            loadedUrls.clear()
            PhoneJournalTestHooks.pairingSnapshotOverride = snapshot
            PhoneJournalTestHooks.sessionOverride = { FakeJournalSheetSession() }
            val rootIntent = Intent(Intent.ACTION_VIEW, Uri.parse("solstone://journal"))
                .setClass(context, PhoneShellActivity::class.java)
            SocialLinkActivity(rootIntent).use { host ->
                if (expectOpen) {
                    composeRule.waitUntil(10_000) { loadedUrls.isNotEmpty() }
                    host.onActivity { assertTrue(it.isJournalOpenForTest()) }
                } else {
                    waitForTag("journalMarkPill")
                    composeRule.waitForIdle()
                    host.onActivity { assertFalse(it.isJournalOpenForTest()) }
                    assertTrue(loadedUrls.isEmpty())
                }
            }

            // 4. journalMarkPill tap (site 5)
            loadedUrls.clear()
            PhoneJournalTestHooks.pairingSnapshotOverride = snapshot
            PhoneJournalTestHooks.sessionOverride = { FakeJournalSheetSession() }
            SocialLinkActivity(Intent(context, PhoneShellActivity::class.java)).use { host ->
                waitForTag("journalMarkPill")
                composeRule.onNodeWithTag("journalMarkPill").performClick()
                if (expectOpen) {
                    composeRule.waitUntil(10_000) { loadedUrls.isNotEmpty() }
                    host.onActivity { assertTrue(it.isJournalOpenForTest()) }
                } else {
                    composeRule.waitForIdle()
                    host.onActivity { assertFalse(it.isJournalOpenForTest()) }
                    assertTrue(loadedUrls.isEmpty())
                }
            }
        }
    }

    private fun collectText(node: SemanticsNode): String = buildString {
        node.config.getOrNull(SemanticsProperties.Text)?.forEach { append(it.text).append(' ') }
        node.children.forEach { append(collectText(it)) }
    }

    private fun encodeComponent(ref: String): String =
        ref.replace("%", "%25").replace(":", "%3A").replace("/", "%2F")

    private fun socialJoinIntent(ref: String): Intent =
        Intent(Intent.ACTION_VIEW, Uri.parse("solstone://social/join?space=" + encodeComponent(ref)))
            .setClass(context, PhoneShellActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    private fun journalLinkIntent(token: String): Intent = Intent.parseUri(
        "intent://go.solstone.app/j#$token#Intent;scheme=https;package=app.solstone.observer.phone;end",
        Intent.URI_INTENT_SCHEME,
    ).setClass(context, PhoneShellActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    private fun seedUnconfirmedLinkPairing() {
        val container = obtainObserverContainer()
        assertTrue(waitForRecovery(container))
        val stores = syncStores(context)
        stores.publisher.forget()
        stores.journalConfirmationStore.confirm("not-this-journal")
        val credential = ClientCredential(
            privateKeyPem = "-----BEGIN PRIVATE KEY-----\nkey\n-----END PRIVATE KEY-----\n",
            clientCertPem = "-----BEGIN CERTIFICATE-----\ncert\n-----END CERTIFICATE-----\n",
            caChainPem = listOf("-----BEGIN CERTIFICATE-----\nca\n-----END CERTIFICATE-----\n"),
        )
        assertTrue(
            stores.publisher.installOrReplace(committedSnapshot().home, credential, null, false)
                is GraphMutationResult.Applied,
        )
        val pairing = (stores.publisher.currentSnapshot() as PairingGraphSnapshot.Committed).pairing
        val mark = JournalMark(
            JournalMarkIcon("piano", "<path d=\"M18.5 3H5.5\"/>", "blue", "#3b82f6", 45),
            JournalMarkIcon("key", "<circle cx=\"7.5\" cy=\"15.5\" r=\"5.5\"/>", "purple", "#a855f7", 0),
            listOf("liquefy", "smock"),
        )
        stores.journalMarkStore.save(JournalMarkRecord(pairing.instanceId, mark, pairing, derived = true))
        stores.journalIdentityCoordinator.onPairingChanged()
        stores.journalConfirmationStore.confirm("not-this-journal")
        PhoneShellActivity.promptedConfirmationThisProcess = false
    }

    private fun seedConfirmedLivePairing(state: IdentityState = IdentityState.PAIRED): PairingGeneration {
        val container = obtainObserverContainer()
        assertTrue(waitForRecovery(container))
        val stores = syncStores(context)
        stores.publisher.forget()
        val credential = ClientCredential(
            privateKeyPem = "-----BEGIN PRIVATE KEY-----\nkey\n-----END PRIVATE KEY-----\n",
            clientCertPem = "-----BEGIN CERTIFICATE-----\ncert\n-----END CERTIFICATE-----\n",
            caChainPem = listOf("-----BEGIN CERTIFICATE-----\nca\n-----END CERTIFICATE-----\n"),
        )
        assertTrue(
            stores.publisher.installOrReplace(committedSnapshot(state).home, credential, null, false)
                is GraphMutationResult.Applied,
        )
        val pairing = (stores.publisher.currentSnapshot() as PairingGraphSnapshot.Committed).pairing
        val mark = JournalMark(
            JournalMarkIcon("piano", "<path d=\"M18.5 3H5.5\"/>", "blue", "#3b82f6", 45),
            JournalMarkIcon("key", "<circle cx=\"7.5\" cy=\"15.5\" r=\"5.5\"/>", "purple", "#a855f7", 0),
            listOf("liquefy", "smock"),
        )
        stores.journalMarkStore.save(JournalMarkRecord(pairing.instanceId, mark, pairing, derived = true))
        stores.journalIdentityCoordinator.onPairingChanged()
        stores.journalConfirmationStore.confirm(pairing.clientCertFingerprint)
        stores.pairingRefusalStore?.markAuthorized(pairing)
        PhoneShellActivity.promptedConfirmationThisProcess = true
        return pairing
    }

    private fun committedSnapshot(state: IdentityState = IdentityState.PAIRED): PairingGraphSnapshot.Committed {
        val home = PairedHome(
            instanceId = "test-instance",
            homeLabel = "Test Journal",
            relayOrigin = null,
            caChainFingerprint = "ca-fp",
            clientCertFingerprint = "client-fp",
            observerHandle = "obs-1",
            deviceToken = null,
            expiresAt = null,
            state = state,
        )
        return PairingGraphSnapshot.Committed(
            sequenceNumber = 1L,
            revisions = GraphRevisions(1L, 1L, 1L),
            home = home,
            hasDirectEndpoint = false,
            directAssociated = false,
            relayLiveEligible = false,
        )
    }

    private inner class SocialLinkActivity(launch: Intent) : AutoCloseable {
        private val instrumentation = InstrumentationRegistry.getInstrumentation()
        private val application = context.applicationContext as Application
        private val activities = CopyOnWriteArrayList<PhoneShellActivity>()
        @Volatile private var current: PhoneShellActivity? = null
        @Volatile private var resumed = false
        private var expectedActivityCount = 1
        private val callbacks = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, state: Bundle?) {
                if (activity is PhoneShellActivity) {
                    // A first process launch can recreate the gate-only instance before the shell.
                    if (activities.size == 1 && state?.getBoolean("age_held") == true) expectedActivityCount++
                    activities.add(activity)
                    current = activity
                }
            }
            override fun onActivityResumed(activity: Activity) {
                if (activity === current) resumed = true
            }
            override fun onActivityPaused(activity: Activity) {
                if (activity === current) resumed = false
            }
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        }

        init {
            application.registerActivityLifecycleCallbacks(callbacks)
            try {
                context.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
                composeRule.waitUntil(15_000) { resumed && current != null }
            } catch (failure: Throwable) {
                try { close() } catch (cleanup: Throwable) { failure.addSuppressed(cleanup) }
                throw failure
            }
        }

        fun onActivity(block: (PhoneShellActivity) -> Unit) {
            instrumentation.runOnMainSync {
                assertEquals("unexpected task replacement", expectedActivityCount, activities.size)
                block(checkNotNull(current))
            }
        }

        fun deliver(invite: String) {
            onActivity { activity ->
                val sequence = activity.journalOpenSequenceForTest()
                instrumentation.callActivityOnNewIntent(activity, socialJoinIntent(invite))
                assertTrue(activity.intent.data == null)
                assertEquals(sequence, activity.journalOpenSequenceForTest())
            }
        }

        fun recreate() {
            val before = current
            onActivity { expectedActivityCount++; it.recreate() }
            composeRule.waitUntil(15_000) { current !== before && resumed }
            assertEquals("unexpected activity after recreation", expectedActivityCount, activities.size)
        }

        override fun close() {
            try {
                instrumentation.runOnMainSync { activities.filterNot { it.isDestroyed }.forEach { it.finish() } }
                composeRule.waitUntil(15_000) { activities.all { it.isDestroyed } }
                assertEquals("unexpected task replacement", expectedActivityCount, activities.size)
            } finally {
                application.unregisterActivityLifecycleCallbacks(callbacks)
            }
        }
    }

    private class FakeJournalSheetSession(
        private val originUrl: String = "http://127.0.0.1:8080/",
        private val starts: AtomicInteger? = null,
    ) : JournalSheetSession {
        override fun addLifecycleListener(listener: JournalBrowserLifecycleListener) {}
        override fun removeLifecycleListener(listener: JournalBrowserLifecycleListener) {}
        override fun start(): JournalBrowserOrigin {
            starts?.incrementAndGet()
            return JournalBrowserOrigin(originUrl)
        }
        override fun stop() {}
    }
}
