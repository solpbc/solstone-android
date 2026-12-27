// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import app.solstone.core.push.NoticePageSample
import app.solstone.core.push.noticeItemPath
import app.solstone.core.i18n.JOURNAL_LOCALE_HEADER
import app.solstone.core.i18n.journalLocaleHeaderValue
import app.solstone.platform.persistence.room.ImportHandoffStatus
import app.solstone.core.i18n.phoneText
import app.solstone.core.pl.browser.BrowserResponseSink
import app.solstone.platform.work.JournalBrowserUpstreamAdapter
import app.solstone.platform.work.syncStores

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Message
import android.os.Build
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.webkit.GeolocationPermissions
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.tappableElement
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.view.WindowInsetsCompat
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import app.solstone.core.diagnostics.DiagEvent
import app.solstone.core.pl.parseJson
import app.solstone.core.pl.toJson
import app.solstone.core.push.NOTICE_STATE_NOT_READY
import app.solstone.core.push.NoticeSelection
import app.solstone.core.push.noticeHostSnapshot
import app.solstone.core.push.noticeItemId
import app.solstone.core.identity.JournalMarkPresentation
import app.solstone.core.pl.browser.BrowserTerminalClass
import app.solstone.core.pl.browser.JournalBrowserLifecycle
import app.solstone.core.pl.browser.JournalBrowserLifecycleListener
import app.solstone.core.pl.browser.JournalBrowserSession
import app.solstone.core.pl.browser.JOURNAL_BROWSER_RESPONSE_HEADER
import app.solstone.observer.formfactor.phone.LocalPhoneJournalOverlay
import app.solstone.observer.formfactor.phone.PhoneJournalFullScreenTopBar
import app.solstone.observer.formfactor.phone.PhoneJournalOverlayController
import app.solstone.observer.formfactor.phone.PhoneJournalPlace
import app.solstone.observer.formfactor.phone.PhonePane
import app.solstone.observer.formfactor.phone.ShellMetrics
import app.solstone.observer.formfactor.phone.hideSoftKeyboard
import app.solstone.observer.formfactor.phone.isSoftKeyboardVisible
import app.solstone.observer.formfactor.phone.journalPullDown
import app.solstone.observer.formfactor.phone.shellHairline
import app.solstone.observer.formfactor.phone.shellSecondaryInk
import app.solstone.observer.formfactor.phone.shellSurface
import app.solstone.observer.formfactor.phone.spokenPaneTitle
import kotlin.math.ceil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

import app.solstone.core.pl.validInAppJournalOpenPath

private val INITIAL_FAILURE get() = phoneText("android.journal.couldn.t.reach.journal.keep")
private const val OUT_OF_REACH_AFTER_MS = 10_000L
private const val LAST_REQUESTS_MS = 5_000L
private val OUT_OF_REACH get() = phoneText("android.migration.can.t.reach.journal")
private val LOST_CONNECTION get() = phoneText("android.journal.lost.connection.journal.keep.solstone")
private val SAVE_FAILURE get() = phoneText("android.journal.couldn.t.save.that.try")
private val FILE_SELECTION_UNAVAILABLE get() = phoneText("android.journal.file.selection.isn.t.available")
private val LINK_UNAVAILABLE get() = phoneText("android.journal.that.link.isn.t.available")

internal sealed interface JournalSheetTarget {
    data class Normal(val heldSpaceRef: String? = null) : JournalSheetTarget {
        override fun toString(): String = if (heldSpaceRef != null) "Normal(held=<redacted>)" else "Normal"
    }

    data class Path(val path: String) : JournalSheetTarget {
        override fun toString(): String = "Path(<redacted>)"
    }

    data class SocialJoin(val spaceRef: String) : JournalSheetTarget {
        override fun toString(): String = "SocialJoin(<redacted>)"
    }

    /** A tile's record link or `manage in tiles`: checked by the tile-record rule, which admits `?` and `#`. */
    data class TileRecord(val path: String) : JournalSheetTarget {
        override fun toString(): String = "TileRecord(<redacted>)"
    }
}

internal enum class JoinHeldStatusLine {
    Checking,
    StillNeedsUpdate,
    StillNotReady,
    DiscardFailed,
    Unreachable,
}

internal enum class JoinHeldButtonRole {
    Primary,
    Secondary,
    Quiet,
}

internal val JoinHeldButtonRoleKey = SemanticsPropertyKey<JoinHeldButtonRole>(
    name = "JoinHeldButtonRole",
)

@Composable
internal fun JournalSheet(
    shown: Boolean = true,
    mayPrepare: Boolean = false,
    backCapable: Boolean = false,
    online: Boolean = true,
    wake: () -> Unit = {},
    deviceLock: DashboardDeviceLock? = null,
    presentation: JournalMarkPresentation,
    sessionFactory: () -> JournalSheetSession,
    onClose: () -> Unit,
    onPairingRepair: () -> Unit,
    target: JournalSheetTarget = JournalSheetTarget.Normal(),
    navigationSequence: Long = 0L,
    onVisitedUrl: (String) -> Unit = {},
    openAuthBrowser: ((authorizeUrl: String, callbackScheme: String) -> Boolean)? = null,
    probeSocialStatus: () -> SocialStatusProbeResult = { SocialStatusProbeResult.Unreachable },
    isCurrentInvite: (spaceRef: String) -> Boolean = { true },
    onSocialJoinHandedOff: (spaceRef: String, joinPath: String) -> HeldInviteClear = { _, _ -> HeldInviteClear.Cleared },
    onOpenedJournalRoot: () -> Unit = {},
    onDiscardHeldInvite: (spaceRef: String) -> HeldInviteClear = { HeldInviteClear.Cleared },
    noticeIntent: String? = null,
    noticePath: String? = null,
    noticeWatchEpoch: Int = 0,
    onNoticeReading: (Boolean, NoticeSelection?) -> Boolean = { _, _ -> false },
    onNoticePageFailed: () -> Unit = {},
    onNoticeRetired: (String) -> Unit = {},
    onNoticeDeparted: (String) -> Unit = {},
    onNoticeWatchTimedOut: () -> Unit = {},
    onNoticeInlineRetry: () -> Unit = {},
    noticeWatchRetry: Boolean = false,
    onNoticeRetry: () -> Unit = {},
    resting: PhoneJournalPlace.Resting? = null,
    placeToReturnTo: () -> JournalSheetTarget? = { null },
    onTileRecordLeft: () -> Unit = {},
) {
    val context = LocalContext.current.applicationContext
    val overlay = LocalPhoneJournalOverlay.current
    val peeking = resting == null && !shown && overlay?.isPeeking == true && !overlay.reducedMotion
    val closeLabel = if (resting == null && overlay?.returnsToHome != false && target !is JournalSheetTarget.TileRecord) {
        phoneText("android.home.show")
    } else {
        phoneText("android.journal.close")
    }
    val hold = remember { DashboardPreparation(context) }
    val port = deviceLock?.activePort?.continuity
    var retryGeneration by remember { mutableIntStateOf(0) }
    DisposableEffect(hold) {
        context.registerComponentCallbacks(hold)
        onDispose { context.unregisterComponentCallbacks(hold) }
    }
    // A memory warning from before the journal came to rest is over too.
    LaunchedEffect(shown, resting != null) {
        if (shown) hold.opened()
    }
    androidx.compose.runtime.SideEffect { hold.resting = shown && resting != null }
    val quiet = mayPrepare && deviceLock?.resumed == true && !shown && !hold.retained && !hold.pressure
    LaunchedEffect(quiet, peeking) {
        if (!quiet || peeking || DashboardPreparation.spent) return@LaunchedEffect
        kotlinx.coroutines.delay(3_000)
        if (!DashboardPreparation.spent && hold.eligible()) {
            DashboardPreparation.spent = true
            hold.start = System.currentTimeMillis()
        }
    }
    val started = hold.start
    val ready = port?.prepared == true
    val usable = started != null && ready && (System.currentTimeMillis() / 900_000 == started / 900_000) &&
        hold.eligible()
    LaunchedEffect(started, quiet, ready, port?.prepared, shown) {
        if (started == null) return@LaunchedEffect
        if (!shown && quiet && port?.prepared != false) {
            val limit = if (ready) 300_000L else 15_000L
            while (hold.eligible() && System.currentTimeMillis() - started in 0 until limit) {
                kotlinx.coroutines.delay(1_000)
            }
        }
        hold.start = null
    }
    if (shown) DashboardPreparation.spent = true
    if (!shown && (hold.pressure || (!hold.retained && started == null))) {
        if (peeking) JournalPeekSurface(deviceLock, presentation, closeLabel)
        return
    }
    val usePrepared = usable && target == JournalSheetTarget.Normal()
    if (shown && started != null && !usePrepared) {
        return
    }
    // Beside Home the journal is there all day, so it comes back by itself, where it was.
    var reload by remember(navigationSequence) { mutableStateOf<JournalSheetTarget?>(null) }
    var failed by remember { mutableStateOf(false) }
    var pendingOfflineRetry by remember(navigationSequence) { mutableStateOf(false) }
    val retry = {
        reload = if (resting != null) placeToReturnTo() else null
        if (!online) {
            pendingOfflineRetry = true
            wake()
        } else {
            pendingOfflineRetry = false
        }
        retryGeneration += 1
    }
    var misses by remember { mutableIntStateOf(0) }
    LaunchedEffect(failed, online, deviceLock?.resumeGeneration, resting != null, pendingOfflineRetry) {
        if (resting == null) {
            misses = 0
            if (online && failed && pendingOfflineRetry) {
                pendingOfflineRetry = false
                reload = null
                retryGeneration += 1
            }
        } else if (!online) {
            misses = 0
        } else if (failed) {
            pendingOfflineRetry = false
            // Nothing may ever say that it's back, so it's asked for again, less and less often.
            if (misses > 0) kotlinx.coroutines.delay((1_000L shl misses.coerceAtMost(5)).coerceAtMost(30_000L))
            misses += 1
            retry()
        } else {
            pendingOfflineRetry = false
            kotlinx.coroutines.delay(30_000)
            misses = 0
        }
    }
    key(retryGeneration) {
        JournalBrowserPane(
            frame = { body ->
                when {
                    shown -> JournalFrame(deviceLock, presentation, onClose, resting, closeLabel, body)
                    peeking -> JournalPeekSurface(deviceLock, presentation, closeLabel)
                }
            },
            resting = resting,
            onClose = onClose,
            onFailed = { failed = it },
            onLoaded = { pendingOfflineRetry = false },
            onTileRecordLeft = onTileRecordLeft,
            shown = shown,
            preparing = !shown && hold.start != null,
            backCapable = backCapable,
            online = online,
            wake = wake,
            onRetain = { hold.retained = it },
            deviceLock = deviceLock,
            sessionFactory = sessionFactory,
            target = reload ?: target,
            navigationSequence = navigationSequence,
            onRetry = {
                onNoticeInlineRetry()
                retry()
            },
            onPairingRepair = onPairingRepair,
            onVisitedUrl = onVisitedUrl,
            openAuthBrowser = openAuthBrowser,
            probeSocialStatus = probeSocialStatus,
            isCurrentInvite = isCurrentInvite,
            onSocialJoinHandedOff = onSocialJoinHandedOff,
            onOpenedJournalRoot = onOpenedJournalRoot,
            onDiscardHeldInvite = onDiscardHeldInvite,
            noticeIntent = noticeIntent,
            noticePath = noticePath,
            noticeWatchEpoch = noticeWatchEpoch,
            onNoticeReading = onNoticeReading,
            onNoticePageFailed = onNoticePageFailed,
            onNoticeReached = onNoticeInlineRetry,
            onNoticeRetired = onNoticeRetired,
            onNoticeDeparted = onNoticeDeparted,
            onNoticeWatchTimedOut = onNoticeWatchTimedOut,
            noticeWatchRetry = noticeWatchRetry,
            onNoticeRetry = onNoticeRetry,
        )
    }
}

@Composable
private fun JournalFrame(
    deviceLock: DashboardDeviceLock?,
    presentation: JournalMarkPresentation,
    onClose: () -> Unit,
    resting: PhoneJournalPlace.Resting?,
    closeLabel: String,
    body: @Composable () -> Unit,
) {
    // One showing, whichever way it is drawn: moving between the two never locks it.
    DisposableEffect(deviceLock) {
        deviceLock?.setSheet(true)
        onDispose { deviceLock?.setSheet(false) }
    }
    val rests = resting != null
    DisposableEffect(deviceLock, rests) {
        deviceLock?.setResting(rests)
        onDispose { deviceLock?.setResting(false) }
    }
    val window = (LocalView.current.context as? android.app.Activity)?.window
    DisposableEffect(window) {
        // Before Android 11 a window hears about the keyboard only when it asks to be resized.
        // Shared across both resting and full screen so folding never races save/restore.
        val before = window?.attributes?.softInputMode
        if (Build.VERSION.SDK_INT < 30) {
            @Suppress("DEPRECATION")
            window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        onDispose { if (Build.VERSION.SDK_INT < 30 && before != null) window.setSoftInputMode(before) }
    }
    val covered = deviceLock?.covered == true
    // Only an admitted sheet keeps a locked tile: a covered one is the lock, not the dashboard. While
    // its own unlock prompt is up it still holds the tile (every hand-off lands covered); a cancel
    // leaves it covered with no prompt, and the tile closes.
    val phoneApp = LocalContext.current.applicationContext as? PhoneApplication
    val sheetTiles = phoneApp?.webTiles
    val journalVisibleHeld = remember(phoneApp) { AtomicBoolean(false) }
    DisposableEffect(phoneApp) {
        if (phoneApp != null && journalVisibleHeld.compareAndSet(false, true)) {
            phoneApp.tilePins.setJournalVisible(true)
        }
        onDispose {
            if (phoneApp != null && journalVisibleHeld.compareAndSet(true, false)) {
                phoneApp.tilePins.setJournalVisible(false)
            }
        }
    }
    val holdsTile = !covered || deviceLock?.prompting == true
    // Either lock's cover, the page's own included: a tile hidden behind it comes back only through the unlock.
    val sheetCovered = covered || deviceLock?.pageCovered != false || deviceLock.activePort?.continuity?.fenced == true
    DisposableEffect(sheetTiles, holdsTile, sheetCovered) {
        sheetTiles?.onSheetShown(holdsTile, sheetCovered)
        onDispose { sheetTiles?.onSheetShown(false, sheetCovered) }
    }
    // Prompt once per lock. A canceled prompt leaves the explicit unlock action available. Beside Home
    // only the owner going for the journal prompts, and a fold that brings it here locked doesn't.
    var asked by remember { mutableStateOf(false) }
    LaunchedEffect(covered, deviceLock?.resumed, deviceLock?.settingsOpen, rests, deviceLock?.unlockWanted) {
        val wanted = rests && deviceLock?.unlockWanted == true
        if (!rests) deviceLock?.unlockWanted = false
        if (!covered) {
            asked = false
            deviceLock?.unlockWanted = false
        } else if (rests && !wanted) {
            asked = true
        } else if ((!asked || wanted) && deviceLock?.resumed == true && deviceLock.available && !deviceLock.settingsOpen) {
            asked = true
            deviceLock.unlockWanted = false
            deviceLock.unlock()
        }
    }
    if (resting != null) {
        RestingJournal(presentation, rememberJournalInsetPolicy()) {
            CoverableJournal(deviceLock, covered, resting = resting, onClose = onClose, body = body)
        }
    } else {
        JournalFullScreen(presentation, closeLabel, onClose) {
            CoverableJournal(deviceLock, covered, resting = null, onClose = onClose, body = body)
        }
    }
}

/**
 * Static, non-interactive peek surface rendered while the owner drags up from Home's journal button
 * before commit. Never mounts [JournalFrame], never exposes a locked journal frame, and never
 * triggers a biometric prompt or shows stale lock error copy.
 */
@Composable
private fun JournalPeekSurface(
    deviceLock: DashboardDeviceLock?,
    presentation: JournalMarkPresentation,
    closeLabel: String,
) {
    val closeFocus = remember { FocusRequester() }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .testTag("journalPeekSurface"),
    ) {
        PhoneJournalFullScreenTopBar(
            presentation = presentation,
            closeLabel = closeLabel,
            closeFocus = closeFocus,
            onClose = {},
            interactive = false,
            modifier = Modifier.clearAndSetSemantics {},
        )
        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (deviceLock?.covered == true) {
                Surface(
                    Modifier
                        .fillMaxSize()
                        .testTag("journalPeekLocked")
                        .clearAndSetSemantics {},
                ) {
                    Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                        Text(phoneText("android.dashboard.locked"))
                    }
                }
            }
        }
    }
}

@Composable
private fun rememberJournalInsetPolicy() = remember {
    journalWebInsetPolicy(WebView.getCurrentWebViewPackage()?.versionName)
}

@Composable
internal fun RestingJournal(
    presentation: JournalMarkPresentation,
    insetPolicy: JournalWebInsetPolicy,
    content: @Composable () -> Unit,
) {
    // PhoneRightSide already consumes the keyboard and navigation buttons. Only the
    // gesture bar can remain, and older embedded WebViews cannot see it themselves.
    val bottom = if (insetPolicy.applyNativeSystemInsets) {
        Modifier.windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom))
    } else Modifier
    Box(
        Modifier
            .fillMaxSize()
            .then(bottom)
            .semantics { paneTitle = spokenPaneTitle(PhonePane.JOURNAL, presentation) }
            .testTag("journalResting"),
    ) { content() }
}

/** The journal, or its lock's cover. */
@Composable
private fun CoverableJournal(
    deviceLock: DashboardDeviceLock?,
    covered: Boolean,
    resting: PhoneJournalPlace.Resting?,
    onClose: () -> Unit,
    body: @Composable () -> Unit,
) {
    val overlay = LocalPhoneJournalOverlay.current
    // The document must remain visible to the WebView lifecycle to publish its lock
    // policy and finish a picker or sign-in. Only the native presentation is covered.
    val content = if (covered) Modifier.alpha(0f).clearAndSetSemantics {}.focusProperties {
        canFocus = false
    } else Modifier
    Box(content) {
        body()
    }
    if (covered && deviceLock != null) {
        Box(
            Modifier
                .fillMaxSize()
                .journalPullDown(enabled = resting == null, controller = overlay, onClose = onClose),
        ) {
            DashboardCover(deviceLock)
        }
    }
}

/** One side at a time: full-screen journal hosted in the activity window. */
@Composable
private fun JournalFullScreen(
    presentation: JournalMarkPresentation,
    closeLabel: String,
    onClose: () -> Unit,
    content: @Composable () -> Unit,
) {
    val closeFocus = remember { FocusRequester() }
    val overlay = LocalPhoneJournalOverlay.current
    val insetPolicy = rememberJournalInsetPolicy()
    val bodyInsets = if (insetPolicy.applyNativeSystemInsets) {
        WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)
            .union(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom))
            .union(WindowInsets.ime)
    } else {
        WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)
            .union(WindowInsets.tappableElement.only(WindowInsetsSides.Bottom))
            .union(WindowInsets.ime)
    }
    LaunchedEffect(Unit) {
        runCatching { closeFocus.requestFocus() }
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .semantics { paneTitle = spokenPaneTitle(PhonePane.JOURNAL, presentation) }
            .testTag("journalFullScreen"),
    ) {
        PhoneJournalFullScreenTopBar(
            presentation = presentation,
            closeLabel = closeLabel,
            closeFocus = closeFocus,
            onClose = onClose,
            overlay = overlay,
        )
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .windowInsetsPadding(bodyInsets),
        ) {
            content()
        }
    }
}

/**
 * Holds the page's web view. Always strips insets already consumed by Compose, forwarding only
 * the gesture-bar bottom inset when [forwardGestureBar] is true (WebView M144+). On one side,
 * intercepts eligible downward pulls at page top via [PagePullStateMachine] + [JournalPullPort].
 */
internal class JournalHolder(context: android.content.Context, insetPolicy: JournalWebInsetPolicy) :
    android.widget.FrameLayout(context) {
    var onRead: (() -> Unit)? = null
    private val forwardGestureBar = !insetPolicy.applyNativeSystemInsets
    var pullEnabled: Boolean = false
        set(value) {
            if (field && !value && pullMachine.intercepting) {
                cancelActivePull()
            }
            field = value
        }
    var pullPort: JournalPullPort? = null
        set(value) {
            if (field !== value) {
                field?.onVerdict = null
                field?.onNavigationStarted = null
                field = value
                value?.onVerdict = { id, allow -> pullMachine.onProbeVerdict(id, allow) }
                value?.onNavigationStarted = { pullMachine.onDocumentStarted() }
            }
        }
    var pullOverlay: PhoneJournalOverlayController? = null
    var onPullClose: (() -> Unit)? = null

    internal val pullMachine = PagePullStateMachine()
    private val touchSlopPx = ViewConfiguration.get(context).scaledTouchSlop.toFloat()

    internal fun cancelActivePull() {
        val wasIntercepting = pullMachine.intercepting
        pullMachine.resetAfterTouch()
        if (wasIntercepting) {
            pullOverlay?.finishDragDown(commit = false) { onPullClose?.invoke() }
        }
    }

    override fun onDetachedFromWindow() {
        cancelActivePull()
        super.onDetachedFromWindow()
    }

    fun shield(on: Boolean) {
        importantForAccessibility = if (on) IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS else IMPORTANT_FOR_ACCESSIBILITY_AUTO
        descendantFocusability = if (on) FOCUS_BLOCK_DESCENDANTS else FOCUS_AFTER_DESCENDANTS
        if (on && hasFocus()) {
            focusedChild?.clearFocus()
            context.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                ?.hideSoftInputFromWindow(windowToken, 0)
        }
    }

    override fun dispatchApplyWindowInsets(insets: android.view.WindowInsets): android.view.WindowInsets {
        val all = WindowInsetsCompat.toWindowInsetsCompat(insets)
        val bottom = JournalInsetFilter.filteredBottomNavInset(
            forwardGestureBar = forwardGestureBar,
            imeVisible = all.isVisible(WindowInsetsCompat.Type.ime()),
            tappableBottom = all.getInsets(WindowInsetsCompat.Type.tappableElement()).bottom,
            navBottom = all.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom,
        )
        val heard = checkNotNull(
            WindowInsetsCompat.Builder()
                .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, bottom))
                .build()
                .toWindowInsets(),
        )
        super.dispatchApplyWindowInsets(heard)
        for (i in 0 until childCount) getChildAt(i).onApplyWindowInsets(heard)
        return insets
    }

    override fun onViewAdded(child: android.view.View) {
        super.onViewAdded(child)
        requestApplyInsets()
    }

    override fun onViewRemoved(child: android.view.View) {
        super.onViewRemoved(child)
        if (forwardGestureBar) {
            child.onApplyWindowInsets(checkNotNull(WindowInsetsCompat.Builder().build().toWindowInsets()))
        }
    }

    private fun childWebView(): WebView? {
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child is WebView) return child
        }
        return null
    }

    private fun scrollTolerancePx(): Int = ceil(resources.displayMetrics.density.toDouble()).toInt().coerceAtLeast(1)

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        val web = childWebView()
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val port = pullPort
                val ready = port != null && port.isReady && web != null && web.alpha > 0f
                val token = pullMachine.onDown(
                    pullEnabled = pullEnabled,
                    probeReady = ready,
                    pointerCount = ev.pointerCount,
                    webViewScrollY = web?.scrollY ?: 0,
                    scrollTolerancePx = scrollTolerancePx(),
                    rawX = ev.rawX,
                    rawY = ev.rawY,
                    eventTimeMs = ev.eventTime,
                )
                if (token != null && web != null && port != null) {
                    val xPx = (ev.x - web.left - web.paddingLeft).coerceAtLeast(0f)
                    val yPx = (ev.y - web.top - web.paddingTop).coerceAtLeast(0f)
                    if (!port.probe(token, xPx, yPx)) {
                        pullMachine.onProbeVerdict(token, allow = false)
                    }
                }
                return false
            }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_MOVE -> {
                return when (
                    val action = pullMachine.onMove(
                        pointerCount = ev.pointerCount,
                        rawX = ev.rawX,
                        rawY = ev.rawY,
                        eventTimeMs = ev.eventTime,
                        webViewScrollY = web?.scrollY ?: 0,
                        scrollTolerancePx = scrollTolerancePx(),
                        touchSlopPx = touchSlopPx,
                        longPressTimeoutMs = ViewConfiguration.getLongPressTimeout().toLong(),
                        imeVisible = isSoftKeyboardVisible(this),
                    )
                ) {
                    PagePullStateMachine.MoveAction.Ignore -> false
                    PagePullStateMachine.MoveAction.DismissIme -> {
                        hideSoftKeyboard(this)
                        true
                    }
                    PagePullStateMachine.MoveAction.ConsumeKeyboard -> true
                    is PagePullStateMachine.MoveAction.Drag -> {
                        pullOverlay?.beginDragDown()
                        pullOverlay?.updateDragDown(action.downwardPx)
                        true
                    }
                    PagePullStateMachine.MoveAction.CancelDrag -> {
                        pullOverlay?.finishDragDown(commit = false) { onPullClose?.invoke() }
                        false
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                pullMachine.resetAfterTouch()
                return false
            }
            else -> return false
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(ev: MotionEvent): Boolean {
        val web = childWebView()
        when (ev.actionMasked) {
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_MOVE -> {
                when (
                    val action = pullMachine.onMove(
                        pointerCount = ev.pointerCount,
                        rawX = ev.rawX,
                        rawY = ev.rawY,
                        eventTimeMs = ev.eventTime,
                        webViewScrollY = web?.scrollY ?: 0,
                        scrollTolerancePx = scrollTolerancePx(),
                        touchSlopPx = touchSlopPx,
                        longPressTimeoutMs = ViewConfiguration.getLongPressTimeout().toLong(),
                        imeVisible = isSoftKeyboardVisible(this),
                    )
                ) {
                    PagePullStateMachine.MoveAction.Ignore -> Unit
                    PagePullStateMachine.MoveAction.DismissIme -> hideSoftKeyboard(this)
                    PagePullStateMachine.MoveAction.ConsumeKeyboard -> Unit
                    is PagePullStateMachine.MoveAction.Drag -> pullOverlay?.updateDragDown(action.downwardPx)
                    PagePullStateMachine.MoveAction.CancelDrag ->
                        pullOverlay?.finishDragDown(commit = false) { onPullClose?.invoke() }
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val end = pullMachine.onUpOrCancel(
                    canceled = ev.actionMasked == MotionEvent.ACTION_CANCEL,
                    rawY = ev.rawY,
                    eventTimeMs = ev.eventTime,
                    containerHeightPx = pullOverlay?.containerHeightPx?.takeIf { it > 0f } ?: height.toFloat(),
                    density = resources.displayMetrics.density,
                )
                when (end) {
                    PagePullStateMachine.EndAction.CommitClose ->
                        pullOverlay?.finishDragDown(commit = true) { onPullClose?.invoke() }
                    PagePullStateMachine.EndAction.SpringBack ->
                        pullOverlay?.finishDragDown(commit = false) { onPullClose?.invoke() }
                    PagePullStateMachine.EndAction.None -> Unit
                }
                return true
            }
            else -> return super.onTouchEvent(ev)
        }
    }

    override fun onRequestSendAccessibilityEvent(
        child: android.view.View,
        event: android.view.accessibility.AccessibilityEvent,
    ): Boolean {
        if (event.eventType == android.view.accessibility.AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED) onRead?.invoke()
        return super.onRequestSendAccessibilityEvent(child, event)
    }
}

private sealed interface BrowserPaneState {
    data object Loading : BrowserPaneState
    data class Showing(val origin: String, val loadTarget: String) : BrowserPaneState
    data class Failed(val message: String) : BrowserPaneState
    data class JoinHeld(
        val reason: JoinHeldReason,
        val spaceRef: String,
        val rechecking: Boolean = false,
        val statusLine: JoinHeldStatusLine? = null,
    ) : BrowserPaneState {
        override fun toString(): String = "JoinHeld(reason=$reason, rechecking=$rechecking, statusLine=$statusLine)"
    }
}

private fun journalTargetUrl(origin: String, path: String?): String =
    if (path != null) origin + path.removePrefix("/") else origin

internal data class ExplicitNoticeNavigation(
    val targetUrl: String,
    val armedNoticeIntent: String?,
    val replaceWebView: Boolean,
)

internal fun explicitNoticeNavigation(
    origin: String,
    validatedPath: String?,
    noticePath: String?,
    noticeIntent: String?,
    continuityFenced: Boolean,
): ExplicitNoticeNavigation {
    val nextTarget = journalTargetUrl(origin, validatedPath)
    val isNoticeTarget = noticeIntent != null && noticePath != null &&
        journalTargetUrl(origin, noticePath) == nextTarget
    return ExplicitNoticeNavigation(
        targetUrl = nextTarget,
        armedNoticeIntent = if (isNoticeTarget) noticeIntent else null,
        replaceWebView = continuityFenced || isNoticeTarget,
    )
}

internal fun journalLoadHeaders(localeTag: String? = journalLocaleHeaderValue()): Map<String, String> =
    if (localeTag.isNullOrBlank()) emptyMap() else mapOf(JOURNAL_LOCALE_HEADER to localeTag)

private fun WebView.loadJournalUrl(url: String, localeTag: String?) {
    val headers = journalLoadHeaders(localeTag)
    if (headers.isEmpty()) {
        loadUrl(url)
    } else {
        loadUrl(url, headers)
    }
}

private class ActiveSessionHolder {
    var session: JournalSheetSession? = null
    var listener: JournalBrowserLifecycleListener? = null

    fun stop() {
        val current = session ?: return
        session = null
        val currentListener = listener
        listener = null
        if (currentListener != null) {
            runCatching { current.removeLifecycleListener(currentListener) }
        }
        runCatching { current.stop() }
    }
}

@Composable
private fun JournalBrowserPane(
    frame: @Composable (@Composable () -> Unit) -> Unit,
    resting: PhoneJournalPlace.Resting? = null,
    onClose: () -> Unit = {},
    onFailed: (Boolean) -> Unit = {},
    onLoaded: () -> Unit = {},
    onTileRecordLeft: () -> Unit = {},
    shown: Boolean,
    preparing: Boolean,
    backCapable: Boolean = false,
    online: Boolean,
    wake: () -> Unit,
    onRetain: (Boolean) -> Unit,
    deviceLock: DashboardDeviceLock?,
    sessionFactory: () -> JournalSheetSession,
    target: JournalSheetTarget = JournalSheetTarget.Normal(),
    navigationSequence: Long = 0L,
    onRetry: () -> Unit,
    onPairingRepair: () -> Unit,
    onVisitedUrl: (String) -> Unit,
    openAuthBrowser: ((authorizeUrl: String, callbackScheme: String) -> Boolean)? = null,
    probeSocialStatus: () -> SocialStatusProbeResult = { SocialStatusProbeResult.Unreachable },
    isCurrentInvite: (spaceRef: String) -> Boolean = { true },
    onSocialJoinHandedOff: (spaceRef: String, joinPath: String) -> HeldInviteClear = { _, _ -> HeldInviteClear.Cleared },
    onOpenedJournalRoot: () -> Unit = {},
    onDiscardHeldInvite: (spaceRef: String) -> HeldInviteClear = { HeldInviteClear.Cleared },
    noticeIntent: String? = null,
    noticePath: String? = null,
    noticeWatchEpoch: Int = 0,
    onNoticeReading: (Boolean, NoticeSelection?) -> Boolean = { _, _ -> false },
    onNoticeReached: () -> Unit = {},
    onNoticePageFailed: () -> Unit = {},
    onNoticeRetired: (String) -> Unit = {},
    onNoticeDeparted: (String) -> Unit = {},
    onNoticeWatchTimedOut: () -> Unit = {},
    noticeWatchRetry: Boolean = false,
    onNoticeRetry: () -> Unit = {},
) {
    val hostView = LocalView.current
    val context = LocalContext.current
    val density = LocalDensity.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val paneScope = rememberCoroutineScope()
    var state by remember { mutableStateOf<BrowserPaneState>(BrowserPaneState.Loading) }
    var committed by remember { mutableStateOf(false) }
    var visitedUrl by remember { mutableStateOf<String?>(null) }
    var reachedNoticeIntent by remember { mutableStateOf<String?>(null) }
    var armedNoticeIntent by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var liveWebView by remember { mutableStateOf<WebView?>(null) }
    val textZoom = (density.fontScale * 100).roundToInt().coerceIn(50, 300)
    androidx.compose.runtime.SideEffect {
        liveWebView?.settings?.let { settings ->
            if (settings.textZoom != textZoom) settings.textZoom = textZoom
        }
    }
    var liveNoticePort by remember { mutableStateOf<NoticeDocumentPort?>(null) }
    val noticePorts = remember { IdentityHashMap<WebView, NoticeDocumentPort>() }
    val pullPorts = remember { IdentityHashMap<WebView, JournalPullPort>() }
    val importHosts = remember { IdentityHashMap<WebView, JournalImportHost<Uri>>() }
    val overlay = LocalPhoneJournalOverlay.current
    val insetPolicy = rememberJournalInsetPolicy()
    var observedCanGoBack by remember { mutableStateOf(false) }
    // Where the page stood when a tile's record link took it over, beside Home.
    var beforeTileRecord by remember { mutableStateOf<Int?>(null) }
    var onTileRecord by remember { mutableStateOf(false) }
    androidx.compose.runtime.SideEffect { onFailed(state is BrowserPaneState.Failed) }
    var probeGeneration by remember { mutableIntStateOf(0) }
    var webViewRecoveryKey by remember { mutableIntStateOf(0) }
    var pendingRenderRecoveryUrl by remember { mutableStateOf<String?>(null) }
    var isForegroundStarted by remember(lifecycleOwner) {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
    }
    val noticeIntentNow = rememberUpdatedState(noticeIntent)
    val noticePathNow = rememberUpdatedState(noticePath)
    val onNoticeReadingNow = rememberUpdatedState(onNoticeReading)
    val onNoticePageFailedNow = rememberUpdatedState(onNoticePageFailed)
    val onNoticeReachedNow = rememberUpdatedState(onNoticeReached)
    val onNoticeRetiredNow = rememberUpdatedState(onNoticeRetired)
    val onNoticeDepartedNow = rememberUpdatedState(onNoticeDeparted)
    val onNoticeWatchTimedOutNow = rememberUpdatedState(onNoticeWatchTimedOut)
    val onLoadedNow = rememberUpdatedState(onLoaded)
    fun detachNoticePort(view: WebView) {
        val removed = noticePorts.remove(view)
        removed?.detach()
        if (liveNoticePort === removed) {
            liveNoticePort = null
        }
    }
    fun detachPullPort(view: WebView) {
        pullPorts.remove(view)?.let {
            it.onVerdict = null
            it.onNavigationStarted = null
        }
    }
    val continuity = deviceLock?.activePort?.continuity
    val dashboardBack = deviceLock?.activePort?.back
    val backProtocolActive = dashboardBack != null && (backCapable || dashboardBack.documentSpoke)
    val foreground = shown && isForegroundStarted && deviceLock?.resumed != false
    // Behind an open page the journal stays shown and unlocked. It just can't be read.
    val behind = resting?.behind == true
    val restingNow = rememberUpdatedState(resting)
    val onCloseNow = rememberUpdatedState(onClose)
    val onTileRecordLeftNow = rememberUpdatedState(onTileRecordLeft)
    val coveredForNotice = !foreground || behind || continuity?.fenced == true || deviceLock?.covered == true || deviceLock?.pageCovered != false
    val showingForNotice = state as? BrowserPaneState.Showing
    val activeNoticeUrl = visitedUrl ?: showingForNotice?.loadTarget
    val shownPath = showingForNotice?.let { showing ->
        noticePath?.takeIf { journalTargetUrl(showing.origin, it) == activeNoticeUrl }
    }
    val host = noticeHostSnapshot(
        sheetForeground = foreground,
        covered = coveredForNotice,
        pendingNonce = noticeIntent,
        pendingPath = noticePath,
        shownPath = shownPath,
    )
    val hostNow = rememberUpdatedState(host)
    // Register one non-blocking active-page visible-id reader only while uncovered and live.
    DisposableEffect(liveNoticePort, host.visible) {
        val port = liveNoticePort
        if (host.visible && port != null) {
            port.setVisible(true)
            val reader: () -> String? = { port.readVisibleId() }
            val refresher: () -> Unit = { port.requestVisibleSync() }
            NoticePageSample.reader = reader
            NoticePageSample.refresher = refresher
            onDispose {
                port.setVisible(false)
                if (NoticePageSample.reader === reader) NoticePageSample.reader = null
                if (NoticePageSample.refresher === refresher) NoticePageSample.refresher = null
            }
        } else {
            port?.setVisible(false)
            onDispose { }
        }
    }
    LaunchedEffect(liveNoticePort, host.visible, host.intent, host.id, noticeWatchEpoch) {
        val port = liveNoticePort ?: return@LaunchedEffect
        port.pushHost(
            visible = host.visible,
            intent = host.intent,
            id = host.id,
            onReading = onNoticeReading,
            onTimeout = onNoticeWatchTimedOut,
        )
    }
    val renderRecovery = remember {
        JournalRenderRecoveryState { origin, candidate -> JournalWebPolicy(origin).allows(candidate) }
    }
    val sessionHolder = remember { ActiveSessionHolder() }
    val alive = remember { AtomicBoolean(true) }
    val shownNow = rememberUpdatedState(shown)
    val awake = rememberUpdatedState(wake)
    val retain = !preparing && (continuity?.participating == true || pendingRenderRecoveryUrl != null)
    androidx.compose.runtime.SideEffect { onRetain(retain) }
    // Beside Home a page with no connection is up all day, so it can't go on looking live. A short drop
    // passes before this does. The app may only have missed one answer, so it asks before and after.
    var outOfReach by remember { mutableStateOf(false) }
    val silent = resting != null && !online && foreground
    LaunchedEffect(silent) {
        if (!silent) {
            outOfReach = false
            return@LaunchedEffect
        }
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            kotlinx.coroutines.delay(OUT_OF_REACH_AFTER_MS / 2)
            awake.value()
            kotlinx.coroutines.delay(OUT_OF_REACH_AFTER_MS / 2)
            outOfReach = true
            var wait = OUT_OF_REACH_AFTER_MS
            while (true) {
                kotlinx.coroutines.delay(wait)
                awake.value()
                wait = (wait * 2).coerceAtMost(30_000L)
            }
        }
    }
    LaunchedEffect(continuity, foreground, preparing, online, deviceLock?.covered, outOfReach, continuity?.fenced,
        deviceLock?.resumeGeneration) {
        if (!preparing) {
            sessionHolder.session?.preparing(false)
            if (foreground) {
                liveWebView?.settings?.cacheMode = android.webkit.WebSettings.LOAD_DEFAULT
                val covered = deviceLock?.covered == true || outOfReach
                continuity?.present(online, covered) ?: liveWebView?.let { shieldDashboard(it, covered) }
            } else continuity?.hide()
        }
    }
    val backInteractive = liveWebView != null && foreground && !behind && continuity?.fenced != true &&
        !outOfReach && deviceLock?.covered != true
    LaunchedEffect(dashboardBack, backInteractive) {
        if (backInteractive) {
            dashboardBack?.refreshState()
        } else {
            dashboardBack?.cancelInFlight()
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, _ ->
            isForegroundStarted = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        isForegroundStarted = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // The journal's import page hands file picking to the app. One pick is open at a time; the
    // system picker's answer goes to whichever pick asked for it.
    val pickAnswer = remember { arrayOfNulls<(List<Uri>?) -> Unit>(1) }
    val answerPick = { uris: List<Uri>? ->
        val answer = pickAnswer[0]
        pickAnswer[0] = null
        answer?.invoke(uris)
    }
    val pickMany = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { answerPick(it) }
    val pickOne = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { answerPick(listOfNotNull(it)) }
    val openPicker = { multiple: Boolean, onPicked: (List<Uri>?) -> Unit ->
        pickAnswer[0] = onPicked
        // Every file stays choosable: the page's filters name extensions, and the system picker
        // filters only by type, which providers often leave out (a .zip export reads as no type).
        try {
            if (multiple) pickMany.launch(arrayOf("*/*")) else pickOne.launch(arrayOf("*/*"))
        } catch (e: RuntimeException) {
            pickAnswer[0] = null
            throw e
        }
    }
    // Native export save picks the destination document FIRST via Android SAF ACTION_CREATE_DOCUMENT.
    val exportPickAnswer = remember { arrayOfNulls<Pair<String, (ExportDestination?) -> Unit>>(1) }
    val createExportDoc = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        val pending = exportPickAnswer[0]
        exportPickAnswer[0] = null
        if (pending != null) {
            val dest = uri?.let { pickedUri ->
                val app = context.applicationContext
                val rwFlags = android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                runCatching {
                    app.contentResolver.takePersistableUriPermission(pickedUri, rwFlags)
                }.onFailure {
                    runCatching {
                        app.contentResolver.takePersistableUriPermission(
                            pickedUri,
                            android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                        )
                    }
                }
                val display = SafExportDestination.queryDisplayName(app, pickedUri, pending.first)
                SafExportDestination(app, pickedUri, display)
            }
            pending.second(dest)
        }
    }
    val pickExportDestination = { suggestedFilename: String, onPicked: (ExportDestination?) -> Unit ->
        exportPickAnswer[0] = suggestedFilename to onPicked
        try {
            createExportDoc.launch(suggestedFilename)
        } catch (_: RuntimeException) {
            exportPickAnswer[0] = null
            onPicked(null)
        }
    }
    // Same-origin WebView downloads (media/attachments with Content-Disposition: attachment) save via SAF.
    val webDownloadPending = remember { arrayOfNulls<Pair<String, String>>(1) }
    val createDownloadDoc = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val pending = webDownloadPending[0]
        webDownloadPending[0] = null
        if (pending != null && uri != null) {
            val (requestPath, _) = pending
            val app = context.applicationContext
            importHostReads.execute {
                val ok = streamSameOriginDownloadToSaf(app, requestPath, uri)
                if (!ok) {
                    runCatching { android.provider.DocumentsContract.deleteDocument(app.contentResolver, uri) }
                    hostView.post {
                        if (alive.get()) notice = SAVE_FAILURE
                    }
                }
            }
        }
    }
    val onSameOriginDownload: (String, String?, String?) -> Unit = { downloadUrl, contentDisposition, mimeType ->
        val parsed = runCatching { java.net.URI(downloadUrl) }.getOrNull()
        val rawPath = parsed?.rawPath
        if (rawPath.isNullOrBlank()) {
            if (alive.get()) notice = SAVE_FAILURE
        } else {
            val fullPath = if (parsed.rawQuery != null) "$rawPath?${parsed.rawQuery}" else rawPath
            val suggested = android.webkit.URLUtil.guessFileName(downloadUrl, contentDisposition, mimeType)
            webDownloadPending[0] = fullPath to suggested
            try {
                createDownloadDoc.launch(suggested)
            } catch (_: RuntimeException) {
                webDownloadPending[0] = null
                if (alive.get()) notice = SAVE_FAILURE
            }
        }
    }

    fun detachImportHost(view: WebView) {
        importHosts.remove(view)?.let { host ->
            host.authHost?.let(JournalAuthCallbackBus::unregister)
            host.tearDown()
        }
    }

    fun endSession() {
        val ports = noticePorts.values.toList()
        noticePorts.clear()
        ports.forEach(NoticeDocumentPort::detach)
        val pulls = pullPorts.values.toList()
        pullPorts.clear()
        pulls.forEach {
            it.onVerdict = null
            it.onNavigationStarted = null
        }
        liveNoticePort = null
        NoticePageSample.reader = null
        NoticePageSample.refresher = null
        sessionHolder.stop()
    }

    fun stopActiveSession() {
        liveWebView = null
        observedCanGoBack = false
        beforeTileRecord = null
        onTileRecord = false
        committed = false
        visitedUrl = null
        reachedNoticeIntent = null
        armedNoticeIntent = null
        pendingRenderRecoveryUrl = null
        renderRecovery.resetForSessionStop()
        val remaining = importHosts.values.toList()
        importHosts.clear()
        remaining.forEach { host ->
            host.authHost?.let(JournalAuthCallbackBus::unregister)
            host.tearDown()
        }
        endSession()
    }

    fun openSessionAndShow(validatedPath: String?): Boolean {
        val current = state
        if (current is BrowserPaneState.Showing && sessionHolder.session != null) {
            val nav = explicitNoticeNavigation(
                origin = current.origin,
                validatedPath = validatedPath,
                noticePath = noticePathNow.value,
                noticeIntent = noticeIntentNow.value,
                continuityFenced = deviceLock?.activePort?.continuity?.fenced == true,
            )
            val nextTarget = nav.targetUrl
            notice = null
            visitedUrl = null
            reachedNoticeIntent = null
            armedNoticeIntent = nav.armedNoticeIntent
            renderRecovery.onExplicitNavigation()
            val hadDeferredRecovery = pendingRenderRecoveryUrl != null
            pendingRenderRecoveryUrl = null
            state = current.copy(loadTarget = nextTarget)
            val webView = liveWebView
            // A new destination may be served by an older journal or an error page.
            // Never make it inherit the old document's outstanding lock challenge.
            // A tapped notice also gets a fresh WebView on the same live session so a
            // prior page's late paint or history callback can never retire or mask retry.
            if (webView != null && !hadDeferredRecovery && !nav.replaceWebView) {
                PhoneJournalTestHooks.onLoadUrl?.invoke(nextTarget)
                webView.loadJournalUrl(nextTarget, journalLocaleHeaderValue())
            } else if (hadDeferredRecovery || nav.replaceWebView) {
                webView?.let(::detachNoticePort)
                liveWebView = null
                beforeTileRecord = null
                onTileRecord = false
                committed = false
                observedCanGoBack = false
                webViewRecoveryKey += 1
            }
            return true
        }
        stopActiveSession()
        val session = try {
            sessionFactory()
        } catch (_: Throwable) {
            return false
        }
        val listener = JournalBrowserLifecycleListener { lifecycle ->
            if (!alive.get() || lifecycle !is JournalBrowserLifecycle.Terminal) return@JournalBrowserLifecycleListener
            if (lifecycle.reason.classification == BrowserTerminalClass.EXPLICIT_STOP) {
                return@JournalBrowserLifecycleListener
            }
            hostView.post {
                if (!alive.get() || sessionHolder.session !== session) return@post
                when (lifecycle.reason.classification) {
                    BrowserTerminalClass.UNPAIRED_FORGOTTEN,
                    BrowserTerminalClass.PAIRING_REPLACED,
                    BrowserTerminalClass.PAIRING_UNCERTAIN,
                    BrowserTerminalClass.TRUST_REFUSAL,
                    BrowserTerminalClass.IDENTITY_AUTH_REFUSAL,
                    -> {
                        stopActiveSession()
                        state = BrowserPaneState.Failed(INITIAL_FAILURE)
                        onPairingRepair()
                    }
                    BrowserTerminalClass.SESSION_CARRIER_LOSS -> {
                        val showing = state as? BrowserPaneState.Showing
                        if (deviceLock?.activePort?.continuity?.participating == true &&
                            showing != null && runCatching { session.start().url }.getOrNull() == showing.origin
                        ) {
                            if (shownNow.value) awake.value()
                        } else {
                            stopActiveSession()
                            state = BrowserPaneState.Failed(LOST_CONNECTION)
                        }
                    }
                    else -> {
                        val wasCommitted = committed
                        stopActiveSession()
                        state = BrowserPaneState.Failed(
                            if (wasCommitted) LOST_CONNECTION else INITIAL_FAILURE,
                        )
                    }
                }
            }
        }
        sessionHolder.session = session
        sessionHolder.listener = listener
        session.addLifecycleListener(listener)
        return try {
            session.preparing(preparing)
            val origin = session.start().url
            val nav = explicitNoticeNavigation(
                origin = origin,
                validatedPath = validatedPath,
                noticePath = noticePathNow.value,
                noticeIntent = noticeIntentNow.value,
                continuityFenced = false,
            )
            notice = null
            armedNoticeIntent = nav.armedNoticeIntent
            state = BrowserPaneState.Showing(origin, nav.targetUrl)
            true
        } catch (_: Throwable) {
            stopActiveSession()
            false
        }
    }

    fun probeStillCurrent(generation: Int, spaceRef: String): Boolean {
        PhoneJournalTestHooks.onSocialProbeResumed?.invoke()
        return alive.get() && generation == probeGeneration && isCurrentInvite(spaceRef)
    }

    fun finishHandoff(spaceRef: String, joinPath: String) {
        if (onSocialJoinHandedOff(spaceRef, joinPath) == HeldInviteClear.Failed) {
            notice = phoneText("android.journal.join.held.cleanup.failed")
        }
    }

    DisposableEffect(Unit) {
        alive.set(true)
        onDispose {
            alive.set(false)
            probeGeneration += 1
            stopActiveSession()
        }
    }

    LaunchedEffect(foreground, deviceLock?.covered, pendingRenderRecoveryUrl) {
        val current = state as? BrowserPaneState.Showing ?: return@LaunchedEffect
        if (!foreground) return@LaunchedEffect
        val recoveryUrl = renderRecovery.consumeDeferredIfReady(
            isForegroundStarted = isForegroundStarted,
            isDeviceLocked = deviceLock?.covered == true,
            hasLiveSession = sessionHolder.session != null,
            origin = current.origin,
        ) ?: return@LaunchedEffect
        pendingRenderRecoveryUrl = null
        committed = false
        observedCanGoBack = false
        state = current.copy(loadTarget = recoveryUrl)
        webViewRecoveryKey += 1
    }

    // Resolve the current target whenever the pane opens, retries, or receives a new navigation
    // sequence. Explicit non-social paths navigate an open WebView in place without recreating it.
    LaunchedEffect(navigationSequence) {
        if (preparing) {
            if (!openSessionAndShow(null)) state = BrowserPaneState.Failed(INITIAL_FAILURE)
            return@LaunchedEffect
        }
        if (!shown) return@LaunchedEffect
        when (val currentTarget = target) {
            is JournalSheetTarget.Path -> {
                probeGeneration += 1
                val validated = validInAppJournalOpenPath(currentTarget.path) ?: validSocialJoinPath(currentTarget.path)
                if (validated == null || !openSessionAndShow(validated)) {
                    state = BrowserPaneState.Failed(INITIAL_FAILURE)
                }
            }
            is JournalSheetTarget.TileRecord -> {
                probeGeneration += 1
                val validated = app.solstone.core.pl.WebTileRecordPath.valid(currentTarget.path)
                beforeTileRecord = liveWebView?.takeIf { resting != null }?.copyBackForwardList()?.currentIndex
                onTileRecord = false
                if (validated == null || !openSessionAndShow(validated)) {
                    state = BrowserPaneState.Failed(INITIAL_FAILURE)
                }
            }
            is JournalSheetTarget.Normal -> {
                val heldRef = currentTarget.heldSpaceRef?.takeIf(::isValidSpaceRef)
                val joinPath = heldRef?.let(::socialJoinPathForSpaceRef)
                if (heldRef == null || joinPath == null) {
                    probeGeneration += 1
                    if (state is BrowserPaneState.Showing && sessionHolder.session != null) {
                        visitedUrl?.let(onVisitedUrl)
                        return@LaunchedEffect
                    }
                    if (!openSessionAndShow(null)) {
                        state = BrowserPaneState.Failed(INITIAL_FAILURE)
                    }
                } else {
                    val gen = ++probeGeneration
                    stopActiveSession()
                    notice = null
                    state = BrowserPaneState.Loading
                    val result = withContext(Dispatchers.IO) { probeSocialStatus() }
                    if (!probeStillCurrent(gen, heldRef)) return@LaunchedEffect
                    when (result) {
                        SocialStatusProbeResult.Supported -> {
                            if (openSessionAndShow(joinPath)) {
                                finishHandoff(heldRef, joinPath)
                            } else {
                                state = BrowserPaneState.Failed(INITIAL_FAILURE)
                            }
                        }
                        is SocialStatusProbeResult.Held -> {
                            // Never block normal journal use: keep the held invite on disk and open `/`.
                            onOpenedJournalRoot()
                            if (!openSessionAndShow(null)) {
                                state = BrowserPaneState.Failed(INITIAL_FAILURE)
                            }
                        }
                        SocialStatusProbeResult.Unreachable -> {
                            state = BrowserPaneState.Failed(INITIAL_FAILURE)
                        }
                        SocialStatusProbeResult.PairingStopped -> {
                            onPairingRepair()
                        }
                    }
                }
            }
            is JournalSheetTarget.SocialJoin -> {
                val spaceRef = currentTarget.spaceRef.takeIf(::isValidSpaceRef)
                val joinPath = spaceRef?.let(::socialJoinPathForSpaceRef)
                if (spaceRef == null || joinPath == null) {
                    probeGeneration += 1
                    stopActiveSession()
                    state = BrowserPaneState.Failed(INITIAL_FAILURE)
                    return@LaunchedEffect
                }
                val gen = ++probeGeneration
                stopActiveSession()
                notice = null
                state = BrowserPaneState.Loading
                val result = withContext(Dispatchers.IO) { probeSocialStatus() }
                if (!probeStillCurrent(gen, spaceRef)) return@LaunchedEffect
                when (result) {
                    SocialStatusProbeResult.Supported -> {
                        if (openSessionAndShow(joinPath)) {
                            finishHandoff(spaceRef, joinPath)
                        } else {
                            state = BrowserPaneState.Failed(INITIAL_FAILURE)
                        }
                    }
                    is SocialStatusProbeResult.Held -> {
                        state = BrowserPaneState.JoinHeld(
                            reason = result.reason,
                            spaceRef = spaceRef,
                        )
                    }
                    SocialStatusProbeResult.Unreachable -> {
                        state = BrowserPaneState.Failed(INITIAL_FAILURE)
                    }
                    SocialStatusProbeResult.PairingStopped -> {
                        onPairingRepair()
                    }
                }
            }
        }
    }

    // The activity owns the document. Only its parent view belongs to the dialog.
    val current = state as? BrowserPaneState.Showing
    if (current != null && pendingRenderRecoveryUrl == null) {
        DisposableEffect(webViewRecoveryKey, current.origin) {
            // A stopped activity may not recompose. Retire on the main queue independently.
            var dispose: (() -> Unit)? = null
            val port = sessionHolder.session?.holdPage(current.origin) {
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    dispose?.let { destroy ->
                        destroy()
                        stopActiveSession()
                        state = BrowserPaneState.Failed(LOST_CONNECTION)
                    }
                }
            }
            if (port == null) {
                state = BrowserPaneState.Failed(LOST_CONNECTION)
                return@DisposableEffect onDispose {}
            }
            val webView = createJournalWebView(
                preparing = preparing,
                wake = { if (shownNow.value) awake.value() },
                deviceLock = deviceLock,
                context = context,
                origin = current.origin,
                loadTarget = current.loadTarget,
                textZoom = textZoom,
                onLiveView = { view -> liveWebView = view },
                onNoticePortForView = { view, port ->
                    detachNoticePort(view)
                    if (port != null) {
                        noticePorts[view] = port
                        if (view === liveWebView) liveNoticePort = port
                    }
                },
                onPullPortForView = { view, pullPort ->
                    detachPullPort(view)
                    if (pullPort != null) {
                        pullPorts[view] = pullPort
                    }
                },
                onPageStartedForView = { view, url ->
                    if (alive.get() && view === liveWebView) {
                        val showing = state as? BrowserPaneState.Showing
                        val intent = noticeIntentNow.value
                        val path = noticePathNow.value
                        if (showing != null && intent != null && path != null &&
                            url == journalTargetUrl(showing.origin, path)
                        ) {
                            armedNoticeIntent = intent
                        }
                    }
                },
                onVisitedHistory = { view, url, currentCanGoBack ->
                    // alive stays true on the failure screen, so a late history callback is
                    // accepted only for the current live view, which is cleared before destroy.
                    if (view === liveWebView) {
                        observedCanGoBack = currentCanGoBack
                        // Left by the page's own way back, the record is over.
                        val historyIndex = view.copyBackForwardList().currentIndex
                        beforeTileRecord = beforeTileRecord?.takeIf { historyIndex > it }
                        onTileRecord = beforeTileRecord?.let { historyIndex == it + 1 } == true
                        renderRecovery.onVisitedUrl(current.origin, url)
                        val showing = state as? BrowserPaneState.Showing
                        if (showing != null && JournalWebPolicy(showing.origin).allows(url)) {
                            visitedUrl = url
                            val intent = noticeIntentNow.value
                            val path = noticePathNow.value
                            if (intent != null && path != null) {
                                val expected = journalTargetUrl(showing.origin, path)
                                if (url == expected) {
                                    reachedNoticeIntent = intent
                                } else if (showing.loadTarget == expected && reachedNoticeIntent == intent) {
                                    onNoticeDepartedNow.value(intent)
                                }
                            }
                            noticePorts[view]?.requestVisibleSync()
                        }
                        onVisitedUrl(url)
                        PhoneJournalTestHooks.onVisitedHistory?.invoke(url, currentCanGoBack)
                    }
                },
                onPageCommitted = {},
                onPageCommittedForView = { view, committedUrl ->
                    if (alive.get() && view === liveWebView) {
                        committed = true
                        renderRecovery.onPageCommitted()
                        val showing = state as? BrowserPaneState.Showing
                        val activeUrl = committedUrl
                            .takeIf { showing != null && JournalWebPolicy(showing.origin).allows(it) }
                            ?: view.url?.takeIf { showing != null && JournalWebPolicy(showing.origin).allows(it) }
                            ?: visitedUrl
                            ?: showing?.loadTarget
                        if (showing != null && activeUrl != null && JournalWebPolicy(showing.origin).allows(activeUrl)) {
                            visitedUrl = activeUrl
                        }
                        val intent = noticeIntentNow.value
                        val path = noticePathNow.value
                        val expectedUrl = if (showing != null && path != null) {
                            journalTargetUrl(showing.origin, path)
                        } else {
                            null
                        }
                        val reached = intent != null && expectedUrl != null && activeUrl == expectedUrl
                        if (reached) reachedNoticeIntent = intent
                        val departed = intent != null && path != null &&
                            showing != null && expectedUrl != null &&
                            showing.loadTarget == expectedUrl &&
                            (reachedNoticeIntent == intent || armedNoticeIntent == intent) &&
                            activeUrl != null && activeUrl != expectedUrl
                        // It may have been tried again without the owner asking. The journal can answer from
                        // another address, and that is its page too.
                        if (reached || departed) onNoticeReachedNow.value()
                        if (departed) {
                            onNoticeDepartedNow.value(intent!!)
                        }
                        val port = noticePorts[view]
                        if (path != null && expectedUrl != null && activeUrl == expectedUrl) {
                            if (noticeItemId(path) == null) {
                                onNoticeRetiredNow.value(path)
                            } else if (port == null && intent != null) {
                                // WebViews lacking WebMessageListener/document-start support
                                // retire cleanly on commit instead of showing an unwinnable retry banner.
                                onNoticeDepartedNow.value(intent)
                            }
                        }
                        val matchesPending = !departed && expectedUrl != null && activeUrl == expectedUrl
                        val activeIntent = if (matchesPending && noticeItemPath(path)) intent else null
                        val activeId = if (activeIntent != null) noticeItemId(path) else null
                        port?.pushHost(
                            visible = hostNow.value.visible,
                            intent = activeIntent,
                            id = activeId,
                            onReading = onNoticeReadingNow.value,
                            onTimeout = onNoticeWatchTimedOutNow.value,
                        )
                        port?.requestVisibleSync()
                    }
                },
                onPageLoadedForView = { view ->
                    if (alive.get() && view === liveWebView) {
                        onLoadedNow.value()
                    }
                },
                onRetryableFailure = {},
                onRetryableFailureForView = { view ->
                    if (alive.get() && view === liveWebView) {
                        val path = noticePathNow.value
                        val showing = state as? BrowserPaneState.Showing
                        val activeUrl = visitedUrl ?: showing?.loadTarget
                        if (path != null && showing != null &&
                            activeUrl == journalTargetUrl(showing.origin, path)
                        ) {
                            onNoticePageFailedNow.value()
                        }
                        val wasCommitted = committed
                        stopActiveSession()
                        state = BrowserPaneState.Failed(
                            if (wasCommitted) LOST_CONNECTION else INITIAL_FAILURE,
                        )
                    }
                },
                onRenderProcessGone = { view, _ ->
                    if (alive.get() && view === liveWebView) {
                        detachNoticePort(view)
                        detachPullPort(view)
                        detachImportHost(view)
                        val showing = state as? BrowserPaneState.Showing
                        val foregroundStarted = shownNow.value && deviceLock?.resumed != false && lifecycleOwner.lifecycle.currentState
                            .isAtLeast(Lifecycle.State.STARTED)
                        when (
                            val decision = renderRecovery.onRenderProcessGone(
                                hasLiveSession = sessionHolder.session != null,
                                origin = showing?.origin,
                                fallbackLoadTarget = showing?.loadTarget,
                                isForegroundStarted = foregroundStarted,
                                isDeviceLocked = deviceLock?.covered == true,
                            )
                        ) {
                            is RenderEvictionDecision.RecoverNow -> {
                                liveWebView = null
                                observedCanGoBack = false
                                beforeTileRecord = null
                                onTileRecord = false
                                committed = false
                                visitedUrl = null
                                reachedNoticeIntent = null
                                armedNoticeIntent = null
                                pendingRenderRecoveryUrl = null
                                state = showing!!.copy(loadTarget = decision.targetUrl)
                                webViewRecoveryKey += 1
                            }
                            is RenderEvictionDecision.DeferUntilForegroundUnlocked -> {
                                liveWebView = null
                                observedCanGoBack = false
                                beforeTileRecord = null
                                onTileRecord = false
                                committed = false
                                visitedUrl = null
                                reachedNoticeIntent = null
                                armedNoticeIntent = null
                                pendingRenderRecoveryUrl = decision.targetUrl
                            }
                            RenderEvictionDecision.Fail -> {
                                val wasCommitted = committed
                                stopActiveSession()
                                state = BrowserPaneState.Failed(
                                    if (wasCommitted) LOST_CONNECTION else INITIAL_FAILURE,
                                )
                            }
                        }
                    }
                },
                onUnsupportedTransfer = {
                    if (alive.get()) notice = SAVE_FAILURE
                },
                onUnsupportedFileSelection = {
                    if (alive.get()) notice = FILE_SELECTION_UNAVAILABLE
                },
                onUnsupportedNavigation = {
                    if (alive.get()) notice = LINK_UNAVAILABLE
                },
                openPicker = openPicker,
                pickExportDestination = pickExportDestination,
                onSameOriginDownload = onSameOriginDownload,
                openAuthBrowser = openAuthBrowser,
                onImportHostForView = { view, host ->
                    detachImportHost(view)
                    if (host != null) {
                        importHosts[view] = host
                        host.authHost?.let(JournalAuthCallbackBus::register)
                    }
                },
            )
            dispose = {
                dispose = null
                detachNoticePort(webView)
                detachPullPort(webView)
                deviceLock?.releaseView(webView)
                if (liveWebView === webView) {
                    liveWebView = null
                    observedCanGoBack = false
                    beforeTileRecord = null
                    onTileRecord = false
                }
                detachImportHost(webView)
                (webView.parent as? ViewGroup)?.removeView(webView)
                webView.destroy()
                // destroy() returns with the page's last requests still on their way, and another app can
                // have the port the moment we let it go.
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ port.close() }, LAST_REQUESTS_MS)
            }
            onDispose { dispose?.invoke() }
        }
    }
    frame {
        val fenced = continuity?.fenced == true
        val canStepBack = if (backProtocolActive) {
            (dashboardBack != null && dashboardBack.state != JournalBackState.NONE) || onTileRecord
        } else {
            observedCanGoBack
        }
        val journalCanGoBack = foreground && !behind && !fenced && !outOfReach && deviceLock?.covered != true &&
            liveWebView != null && canStepBack
        BackHandler(enabled = journalCanGoBack) {
            val web = liveWebView ?: return@BackHandler
            // Back from a tile's record is back to the tile.
            val fromRecord = beforeTileRecord?.let { web.copyBackForwardList().currentIndex == it + 1 } == true
            val runHostBackFallback = {
                val currentResting = restingNow.value
                if (currentResting != null) {
                    currentResting.onBackFallback()
                } else if (overlay != null) {
                    overlay.commitClose(onCloseNow.value)
                } else {
                    onCloseNow.value()
                }
            }
            if (backProtocolActive) {
                val back = dashboardBack
                if (back != null && back.state != JournalBackState.NONE) {
                    back.requestBack {
                        val currentWeb = liveWebView
                        val stillFromRecord = beforeTileRecord?.let {
                            currentWeb === web && web.copyBackForwardList().currentIndex == it + 1
                        } == true
                        if (stillFromRecord) {
                            web.goBack()
                            beforeTileRecord = null
                            onTileRecord = false
                            onTileRecordLeftNow.value()
                        } else {
                            runHostBackFallback()
                        }
                    }
                } else if (fromRecord) {
                    web.goBack()
                    beforeTileRecord = null
                    onTileRecord = false
                    onTileRecordLeft()
                } else {
                    runHostBackFallback()
                }
            } else {
                web.goBack()
                if (fromRecord) {
                    beforeTileRecord = null
                    onTileRecord = false
                    onTileRecordLeft()
                }
            }
        }
        val report = resting?.onCanGoBack
        DisposableEffect(report, overlay, journalCanGoBack) {
            report?.invoke(journalCanGoBack)
            overlay?.canGoBack = journalCanGoBack
            onDispose {
                report?.invoke(false)
                overlay?.canGoBack = false
            }
        }

        when (val current = state) {
            BrowserPaneState.Loading -> Box(
                modifier = Modifier
                    .fillMaxSize()
                    .journalPullDown(enabled = resting == null, controller = overlay, onClose = onClose)
                    .testTag("journalSheetLoading"),
                contentAlignment = Alignment.Center,
            ) { CircularProgressIndicator() }
            is BrowserPaneState.Failed -> Column(
                modifier = Modifier
                    .fillMaxSize()
                    .journalPullDown(enabled = resting == null, controller = overlay, onClose = onClose)
                    .padding(24.dp)
                    .testTag("journalSheetFailed"),
                verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(current.message)
                Button(
                    onClick = onRetry,
                    modifier = Modifier.testTag("journalSheetFailedRetry"),
                ) { Text(phoneText("android.migration.try.again")) }
            }
            is BrowserPaneState.JoinHeld -> JournalJoinHeldPane(
                reason = current.reason,
                rechecking = current.rechecking,
                statusLine = current.statusLine,
                onTryAgain = {
                    val held = state as? BrowserPaneState.JoinHeld ?: return@JournalJoinHeldPane
                    if (held.rechecking) return@JournalJoinHeldPane
                    val joinPath = socialJoinPathForSpaceRef(held.spaceRef) ?: return@JournalJoinHeldPane
                    val gen = ++probeGeneration
                    state = held.copy(
                        rechecking = true,
                        statusLine = JoinHeldStatusLine.Checking,
                    )
                    paneScope.launch {
                        val result = withContext(Dispatchers.IO) { probeSocialStatus() }
                        if (!probeStillCurrent(gen, held.spaceRef)) return@launch
                        when (result) {
                            SocialStatusProbeResult.Supported -> {
                                if (openSessionAndShow(joinPath)) {
                                    finishHandoff(held.spaceRef, joinPath)
                                } else {
                                    state = held.copy(
                                        rechecking = false,
                                        statusLine = JoinHeldStatusLine.Unreachable,
                                    )
                                }
                            }
                            is SocialStatusProbeResult.Held -> {
                                val nextStatus = when (result.reason) {
                                    JoinHeldReason.NeedsUpdate -> JoinHeldStatusLine.StillNeedsUpdate
                                    JoinHeldReason.NotReady -> JoinHeldStatusLine.StillNotReady
                                }
                                state = held.copy(
                                    reason = result.reason,
                                    rechecking = false,
                                    statusLine = nextStatus,
                                )
                            }
                            SocialStatusProbeResult.Unreachable -> {
                                state = held.copy(
                                    rechecking = false,
                                    statusLine = JoinHeldStatusLine.Unreachable,
                                )
                            }
                            SocialStatusProbeResult.PairingStopped -> {
                                onPairingRepair()
                            }
                        }
                    }
                },
                onOpenJournal = {
                    if (state !is BrowserPaneState.JoinHeld) return@JournalJoinHeldPane
                    probeGeneration += 1
                    onOpenedJournalRoot()
                    if (!openSessionAndShow(null)) {
                        state = BrowserPaneState.Failed(INITIAL_FAILURE)
                    }
                },
                onDiscardInvite = {
                    val held = state as? BrowserPaneState.JoinHeld ?: return@JournalJoinHeldPane
                    probeGeneration += 1
                    when (onDiscardHeldInvite(held.spaceRef)) {
                        HeldInviteClear.Cleared -> Unit
                        HeldInviteClear.Mismatch -> state = held.copy(rechecking = false, statusLine = null)
                        HeldInviteClear.Failed -> state = held.copy(
                            rechecking = false,
                            statusLine = JoinHeldStatusLine.DiscardFailed,
                        )
                    }
                },
            )
            is BrowserPaneState.Showing -> Box(Modifier.fillMaxSize()) {
                val pullAllowed = resting == null && foreground && !behind && !fenced && !outOfReach &&
                    committed && deviceLock?.covered != true
                liveWebView?.let { web ->
                    key(web) {
                        AndroidView(
                            modifier = Modifier.fillMaxSize().then(
                                if (fenced || outOfReach || !foreground) Modifier.clearAndSetSemantics {} else Modifier,
                            ),
                            factory = { JournalHolder(it, insetPolicy) },
                            update = { parent ->
                                parent.onRead = resting?.onTouched
                                parent.pullEnabled = pullAllowed
                                parent.pullPort = pullPorts[web]
                                parent.pullOverlay = overlay
                                parent.onPullClose = onClose
                                parent.shield(behind)
                                if (web.parent !== parent) {
                                    (web.parent as? ViewGroup)?.removeView(web)
                                    parent.addView(web)
                                }
                                val hidden = !foreground || deviceLock?.covered == true || outOfReach ||
                                    continuity?.fenced == true
                                shieldDashboard(web, hidden)
                            },
                            onRelease = {
                                it.cancelActivePull()
                                it.pullPort = null
                                it.pullOverlay = null
                                it.onPullClose = null
                                it.removeAllViews()
                            },
                        )
                    }
                }
                var waiting by remember(continuity, foreground, fenced) { mutableStateOf(false) }
                if (foreground && fenced) {
                    LaunchedEffect(continuity) {
                        kotlinx.coroutines.delay(5_000)
                        waiting = true
                    }
                }
                if (outOfReach) {
                    Box(
                        Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.background)
                            .journalPullDown(enabled = resting == null, controller = overlay, onClose = onClose),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(
                            Modifier.padding(24.dp).testTag("journalOutOfReach"),
                            verticalArrangement = Arrangement.spacedBy(16.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Text(OUT_OF_REACH)
                            Button(onClick = {
                                if (continuity?.participating == true) continuity.retry() else wake()
                            }) { Text(phoneText("android.migration.try.again")) }
                        }
                    }
                } else if (waiting) {
                    Box(
                        Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.background)
                            .journalPullDown(enabled = resting == null, controller = overlay, onClose = onClose),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(
                            Modifier.padding(24.dp),
                            verticalArrangement = Arrangement.spacedBy(16.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Text(LOST_CONNECTION)
                            Button(onClick = {
                                if (continuity?.participating == true) continuity.retry() else onRetry()
                            }) { Text(phoneText("android.migration.try.again")) }
                        }
                    }
                } else if (!committed || fenced) {
                    var showSpinner by remember(committed, fenced) { mutableStateOf(false) }
                    LaunchedEffect(committed, fenced) {
                        kotlinx.coroutines.delay(500)
                        showSpinner = true
                    }
                    Box(
                        Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.background)
                            .journalPullDown(enabled = resting == null, controller = overlay, onClose = onClose),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (showSpinner) CircularProgressIndicator()
                    }
                }
                notice?.let { message ->
                    JournalSheetNoticeBanner(
                        message = message,
                        onDismiss = { notice = null },
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .windowInsetsPadding(WindowInsets.navigationBars)
                            .padding(16.dp),
                    )
                }
                if (noticeWatchRetry) {
                    NoticeWatchRetryBanner(
                        onRetry = onNoticeRetry,
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .windowInsetsPadding(WindowInsets.navigationBars)
                            .padding(16.dp),
                    )
                }
            }
        }
    }
}

internal fun joinHeldTitleKey(reason: JoinHeldReason): String = when (reason) {
    JoinHeldReason.NeedsUpdate -> "android.journal.join.held.needs.update.title"
    JoinHeldReason.NotReady -> "android.journal.join.held.not.ready.title"
}

internal fun joinHeldBodyKey(reason: JoinHeldReason): String = when (reason) {
    JoinHeldReason.NeedsUpdate -> "android.journal.join.held.needs.update.body"
    JoinHeldReason.NotReady -> "android.journal.join.held.not.ready.body"
}

internal fun joinHeldStatusKey(statusLine: JoinHeldStatusLine): String = when (statusLine) {
    JoinHeldStatusLine.DiscardFailed -> "android.journal.join.held.discard.failed"
    JoinHeldStatusLine.Checking -> "android.journal.join.held.checking"
    JoinHeldStatusLine.StillNeedsUpdate -> "android.journal.join.held.still.needs.update"
    JoinHeldStatusLine.StillNotReady -> "android.journal.join.held.still.not.ready"
    JoinHeldStatusLine.Unreachable -> "android.journal.join.held.unreachable"
}

@Composable
internal fun JournalJoinHeldPane(
    reason: JoinHeldReason,
    rechecking: Boolean,
    statusLine: JoinHeldStatusLine?,
    onTryAgain: () -> Unit,
    onOpenJournal: () -> Unit,
    onDiscardInvite: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tryAgainLabel = if (rechecking) {
        phoneText("android.journal.join.held.checking")
    } else {
        phoneText("android.journal.join.held.try.again")
    }
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = ShellMetrics.screenMargin, vertical = 24.dp)
            .testTag("journalJoinHeldPane"),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Surface(
            modifier = Modifier
                .widthIn(max = 520.dp)
                .fillMaxWidth()
                .testTag("journalJoinHeldCard"),
            shape = ShellMetrics.cardShape,
            color = shellSurface,
            contentColor = MaterialTheme.colorScheme.onSurface,
            border = BorderStroke(ShellMetrics.hairline, shellHairline),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(ShellMetrics.surfacePadding),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = phoneText(joinHeldTitleKey(reason)),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier
                        .testTag("journalJoinHeldTitle")
                        .semantics { heading() },
                )
                Text(
                    text = phoneText(joinHeldBodyKey(reason)),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.testTag("journalJoinHeldBody"),
                )
                if (statusLine != null) {
                    Text(
                        text = phoneText(joinHeldStatusKey(statusLine)),
                        style = MaterialTheme.typography.bodySmall,
                        color = shellSecondaryInk,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("journalJoinHeldStatus")
                            .semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    when (reason) {
                        JoinHeldReason.NeedsUpdate -> {
                            Button(
                                onClick = onTryAgain,
                                enabled = !rechecking,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .testTag("journalJoinHeldTryAgain")
                                    .semantics { this[JoinHeldButtonRoleKey] = JoinHeldButtonRole.Primary },
                            ) {
                                Text(tryAgainLabel)
                            }
                            OutlinedButton(
                                onClick = onOpenJournal,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .testTag("journalJoinHeldOpenJournal")
                                    .semantics { this[JoinHeldButtonRoleKey] = JoinHeldButtonRole.Secondary },
                            ) {
                                Text(phoneText("android.journal.join.held.open.journal"))
                            }
                        }
                        JoinHeldReason.NotReady -> {
                            Button(
                                onClick = onOpenJournal,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .testTag("journalJoinHeldOpenJournal")
                                    .semantics { this[JoinHeldButtonRoleKey] = JoinHeldButtonRole.Primary },
                            ) {
                                Text(phoneText("android.journal.join.held.open.journal"))
                            }
                            OutlinedButton(
                                onClick = onTryAgain,
                                enabled = !rechecking,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .testTag("journalJoinHeldTryAgain")
                                    .semantics { this[JoinHeldButtonRoleKey] = JoinHeldButtonRole.Secondary },
                            ) {
                                Text(tryAgainLabel)
                            }
                        }
                    }
                    TextButton(
                        onClick = onDiscardInvite,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .testTag("journalJoinHeldDiscard")
                            .semantics { this[JoinHeldButtonRoleKey] = JoinHeldButtonRole.Quiet },
                    ) {
                        Text(phoneText("android.journal.join.held.discard"))
                    }
                }
            }
        }
    }
}

@Composable
private fun NoticeWatchRetryBanner(
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.semantics { liveRegion = LiveRegionMode.Polite },
        shape = ShellMetrics.cardShape,
        color = shellSurface,
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = BorderStroke(ShellMetrics.hairline, shellHairline),
        shadowElevation = 6.dp,
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)) {
            Text(
                text = phoneText("android.phone.notice.history.item"),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.testTag(NOTICE_STATE_NOT_READY),
            )
            TextButton(
                onClick = onRetry,
                modifier = Modifier.testTag("notificationsNoticeRetry"),
            ) {
                Text(phoneText("android.migration.try.again"))
            }
        }
    }
}

@Composable
internal fun JournalSheetNoticeBanner(
    message: String,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier
            .testTag("journalSheetNotice")
            .semantics { liveRegion = LiveRegionMode.Polite },
        shape = ShellMetrics.cardShape,
        color = shellSurface,
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = BorderStroke(ShellMetrics.hairline, shellHairline),
        shadowElevation = 6.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("journalSheetNotice-dismiss"),
            ) {
                Text(phoneText("android.journal.dismiss"))
            }
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
internal fun createJournalWebView(
    context: android.content.Context,
    origin: String,
    loadTarget: String = origin,
    textZoom: Int,
    onLiveView: (WebView) -> Unit,
    onVisitedHistory: (WebView, String, Boolean) -> Unit,
    onPageCommitted: () -> Unit,
    onRetryableFailure: () -> Unit,
    onUnsupportedTransfer: () -> Unit,
    onUnsupportedFileSelection: () -> Unit,
    onUnsupportedNavigation: () -> Unit,
    openPicker: ((Boolean, (List<Uri>?) -> Unit) -> Unit)? = null,
    pickExportDestination: ((String, (ExportDestination?) -> Unit) -> Unit)? = null,
    onSameOriginDownload: ((url: String, contentDisposition: String?, mimeType: String?) -> Unit)? = null,
    openAuthBrowser: ((authorizeUrl: String, callbackScheme: String) -> Boolean)? = null,
    onImportHost: ((JournalImportHost<Uri>?) -> Unit)? = null,
    onImportHostForView: ((WebView, JournalImportHost<Uri>?) -> Unit)? = null,
    onNoticePortForView: ((WebView, NoticeDocumentPort?) -> Unit)? = null,
    onPullPortForView: ((WebView, JournalPullPort?) -> Unit)? = null,
    onPageStartedForView: ((WebView, String) -> Unit)? = null,
    onPageCommittedForView: ((WebView, String) -> Unit)? = null,
    onPageLoadedForView: ((WebView) -> Unit)? = null,
    onRetryableFailureForView: ((WebView) -> Unit)? = null,
    onRenderProcessGone: ((WebView, RenderProcessGoneDetail) -> Unit)? = null,
    deviceLock: DashboardDeviceLock? = null,
    preparing: Boolean = false,
    wake: () -> Unit = {},
    localeTagProvider: () -> String? = { journalLocaleHeaderValue() },
    tilePinsOverride: PhoneTilePins? = null,
    tileOpenOverride: ((tileId: String, result: (WebTileOpenResult) -> Unit) -> Unit)? = null,
): WebView {
    val activeTilePins = tilePinsOverride ?: (context.applicationContext as? PhoneApplication)?.tilePins
    val policy = JournalWebPolicy(origin)
    val insetPolicy = journalWebInsetPolicy(WebView.getCurrentWebViewPackage()?.versionName)
    val blocked = {
        WebResourceResponse(
            "text/plain",
            "UTF-8",
            403,
            "Forbidden",
            emptyMap(),
            ByteArrayInputStream(ByteArray(0)),
        )
    }
    var dashboardPort: DashboardDocumentPort? = null
    var importHost: JournalImportHost<Uri>? = null
    var noticePort: NoticeDocumentPort? = null
    var pullPort: JournalPullPort? = null
    return object : WebView(journalWebViewContext(context)) {
        override fun dispatchTouchEvent(event: android.view.MotionEvent): Boolean =
            alpha == 0f || super.dispatchTouchEvent(event)
    }.apply {
        onLiveView(this)
        noticePort = installNoticeDocumentPort(this, origin)
        onNoticePortForView?.invoke(this, noticePort)
        pullPort = installJournalPullPort(this, origin)
        onPullPortForView?.invoke(this, pullPort)
        PhoneJournalTestHooks.onWebViewCreated?.invoke(this)
        layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        )
        setOnApplyWindowInsetsListener { view, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val system = insets.getInsets(android.view.WindowInsets.Type.systemBars())
                val cutout = insets.getInsets(android.view.WindowInsets.Type.displayCutout())
                val ime = insets.getInsets(android.view.WindowInsets.Type.ime())
                view.setPadding(
                    maxOf(
                        if (insetPolicy.applyNativeSystemInsets) maxOf(system.left, cutout.left) else 0,
                        if (insetPolicy.applyNativeImeInsets) ime.left else 0,
                    ),
                    maxOf(
                        if (insetPolicy.applyNativeSystemInsets) maxOf(system.top, cutout.top) else 0,
                        if (insetPolicy.applyNativeImeInsets) ime.top else 0,
                    ),
                    maxOf(
                        if (insetPolicy.applyNativeSystemInsets) maxOf(system.right, cutout.right) else 0,
                        if (insetPolicy.applyNativeImeInsets) ime.right else 0,
                    ),
                    // No bottom system inset here on any WebView build: the sheet already
                    // holds the journal above the navigation bar, and adding it twice
                    // leaves a dead band of sheet colour under the tab bar.
                    if (insetPolicy.applyNativeImeInsets) ime.bottom else 0,
                )
            } else {
                @Suppress("DEPRECATION")
                view.setPadding(
                    if (insetPolicy.applyNativeSystemInsets) insets.systemWindowInsetLeft else 0,
                    if (insetPolicy.applyNativeSystemInsets) insets.systemWindowInsetTop else 0,
                    if (insetPolicy.applyNativeSystemInsets) insets.systemWindowInsetRight else 0,
                    0,
                )
            }
            insets
        }
        settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            allowFileAccessFromFileURLs = false
            allowUniversalAccessFromFileURLs = false
            mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
            setGeolocationEnabled(false)
            mediaPlaybackRequiresUserGesture = true
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            saveFormData = false
            safeBrowsingEnabled = false
            @Suppress("DEPRECATION")
            savePassword = false
            this.textZoom = textZoom
        }
        android.webkit.CookieManager.getInstance().setAcceptCookie(true)
        android.webkit.CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
        WebView.setWebContentsDebuggingEnabled(
            (context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0,
        )
        webViewClient = object : WebViewClient() {
            private var mainFrameFailed = false

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url.toString()
                val decision = policy.decide(url, request.isForMainFrame)
                if (!decision.consume &&
                    request.isForMainFrame &&
                    request.method.equals("GET", ignoreCase = true)
                ) {
                    val localeTag = localeTagProvider()
                    val alreadyTagged = localeTag != null && request.requestHeaders?.entries?.any {
                        it.key.equals(JOURNAL_LOCALE_HEADER, ignoreCase = true) && it.value == localeTag
                    } == true
                    if (!localeTag.isNullOrBlank() && !alreadyTagged) {
                        view.loadJournalUrl(url, localeTag)
                        return true
                    }
                }
                return applyJournalWebNavigation(
                    decision,
                    request.hasGesture(),
                    open = { destination -> deliverJournalExternalView(context, destination) },
                    notify = onUnsupportedNavigation,
                )
            }

            @Suppress("DEPRECATION")
            override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean =
                !policy.allows(url)

            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest,
            ): WebResourceResponse? = if (policy.allows(request.url.toString())) null else blocked()

            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                mainFrameFailed = false
                dashboardPort?.documentStarted()
                importHost?.documentStarted()
                noticePort?.documentStarted()
                pullPort?.documentStarted()
                if (!policy.allows(url)) {
                    view.stopLoading()
                } else {
                    onPageStartedForView?.invoke(view, url)
                }
            }

            override fun onPageCommitVisible(view: WebView, url: String) {
                if (policy.allows(url)) {
                    if (onPageCommittedForView != null) onPageCommittedForView(view, url) else onPageCommitted()
                }
            }

            override fun onPageFinished(view: WebView, url: String) {
                if (policy.allows(url) && !mainFrameFailed) {
                    onPageLoadedForView?.invoke(view)
                }
            }

            override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
                if (policy.allows(url)) {
                    val visitedPath = runCatching { java.net.URI(url).rawPath }.getOrNull()
                    if (visitedPath == "/app/tiles" || visitedPath?.startsWith("/app/tiles/") == true) {
                        if (activeTilePins?.needsTilesRecheck() == true) {
                            activeTilePins.refreshForJournal()
                        }
                    }
                }
                onVisitedHistory(view, url, view.canGoBack())
            }

            override fun onReceivedError(
                view: WebView,
                request: WebResourceRequest,
                error: WebResourceError,
            ) {
                if (request.isForMainFrame) {
                    mainFrameFailed = true
                    if (onRetryableFailureForView != null) onRetryableFailureForView(view) else onRetryableFailure()
                }
            }

            override fun onReceivedHttpError(
                view: WebView,
                request: WebResourceRequest,
                errorResponse: WebResourceResponse,
            ) {
                // The journal owns its response page, including honest 5xx link errors.
                // Only a bridge-generated failure belongs to the app's retry view.
                val fromJournal = errorResponse.responseHeaders?.any { (name, value) ->
                    name.equals(JOURNAL_BROWSER_RESPONSE_HEADER, ignoreCase = true) && value == "1"
                } == true
                if (request.isForMainFrame && errorResponse.statusCode >= 500 && !fromJournal) {
                    mainFrameFailed = true
                    if (onRetryableFailureForView != null) onRetryableFailureForView(view) else onRetryableFailure()
                }
            }

            override fun onReceivedSslError(
                view: WebView,
                handler: SslErrorHandler,
                error: android.net.http.SslError,
            ) {
                handler.cancel()
                mainFrameFailed = true
                if (onRetryableFailureForView != null) onRetryableFailureForView(view) else onRetryableFailure()
            }

            override fun onRenderProcessGone(
                view: WebView,
                detail: RenderProcessGoneDetail,
            ): Boolean {
                if (onRenderProcessGone != null) {
                    onRenderProcessGone(view, detail)
                } else {
                    importHost?.tearDown()
                    onRetryableFailure()
                }
                return true
            }
        }
        webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                webView: WebView,
                filePathCallback: ValueCallback<Array<Uri>>,
                fileChooserParams: FileChooserParams,
            ): Boolean {
                filePathCallback.onReceiveValue(null)
                onUnsupportedFileSelection()
                return true
            }

            override fun onPermissionRequest(request: PermissionRequest) = request.deny()

            override fun onGeolocationPermissionsShowPrompt(
                origin: String,
                callback: GeolocationPermissions.Callback,
            ) = callback.invoke(origin, false, false)

            override fun onCreateWindow(
                view: WebView,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message,
            ): Boolean = false
        }
        setDownloadListener { downloadUrl, _, contentDisposition, mimeType, _ ->
            if (onSameOriginDownload != null && policy.allows(downloadUrl)) {
                onSameOriginDownload(downloadUrl, contentDisposition, mimeType)
            } else {
                onUnsupportedTransfer()
            }
        }
        val backContract = runCatching {
            context.assets.open("journal-web-host/back-host-contract.json").use { parseBackHostContract(it.readBytes()) }
        }.getOrNull()
        deviceLock?.activeView = this
        dashboardPort = deviceLock?.let { installDashboardPort(this, origin, it, backContract) }
        keepPagePlace(this, origin)
        dashboardPort?.continuity = DashboardContinuity(this, preparing, wake)
        if (preparing) settings.cacheMode = android.webkit.WebSettings.LOAD_NO_CACHE
        applyJournalWebHostUserAgent(context, settings)
        importHost = openPicker?.let {
            installJournalImportHost(
                context = context,
                view = this,
                url = origin,
                continuity = dashboardPort?.continuity,
                backContract = backContract,
                openPicker = it,
                pickExportDestination = pickExportDestination,
                openAuthBrowser = openAuthBrowser,
                tilePinsOverride = activeTilePins,
                tileOpenOverride = tileOpenOverride,
            )
        }
        if (onImportHostForView != null) onImportHostForView(this, importHost) else onImportHost?.invoke(importHost)
        if (preparing && (dashboardPort?.continuity == null || importHost == null)) return@apply
        PhoneJournalTestHooks.onLoadUrl?.invoke(loadTarget)
        loadJournalUrl(loadTarget, localeTagProvider())
    }
}

/**
 * The context the journal's WebView is built on. WebView takes `prefers-color-scheme` from its
 * context's theme, and the bottom sheet's own context carries a dark dialog theme.
 */
internal fun journalWebViewContext(context: android.content.Context): android.content.Context =
    android.view.ContextThemeWrapper(context, R.style.JournalWebViewTheme)

internal fun journalExternalViewIntent(url: String): Intent =
    Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url))

internal fun deliverJournalExternalView(context: android.content.Context, url: String) {
    val intent = journalExternalViewIntent(url)
    val starter = PhoneJournalTestHooks.externalViewStarter
    if (starter != null) starter(intent) else context.startActivity(intent)
}

private fun applyJournalWebHostUserAgent(
    context: android.content.Context,
    settings: android.webkit.WebSettings,
) {
    val result = runCatching {
        context.assets.open("journal-web-host/host-contract.json").use { input ->
            parseJournalWebHostContract(input.readBytes())
        }
    }.getOrElse { JournalWebHostContractParse.Refused }

    when (result) {
        is JournalWebHostContractParse.Product -> {
            runCatching {
                val defaultAgent = settings.userAgentString
                settings.userAgentString = journalUserAgent(defaultAgent, result.value)
            }.onFailure { emitInvalidJournalWebHostContract() }
        }
        JournalWebHostContractParse.Refused -> emitInvalidJournalWebHostContract()
    }
}

/** Store reads for every journal window's import host, off the main thread. */
private val importHostReads by lazy {
    java.util.concurrent.Executors.newSingleThreadExecutor { Thread(it, "import-host").apply { isDaemon = true } }
}

/** The journal's origin (`scheme://host:port`) for a URL the bridge serves it at. */
internal fun journalOriginOf(url: String): String? {
    val uri = runCatching { java.net.URI(url) }.getOrNull() ?: return null
    val scheme = uri.scheme?.lowercase() ?: return null
    val host = uri.host ?: return null
    return if (uri.port >= 0) "$scheme://$host:${uri.port}" else "$scheme://$host"
}

/**
 * Give the journal's top document the import host, when this device's WebView can do it safely:
 * a message listener bound to the journal's exact origin, with the main frame checked on every
 * message, and a document-start script so the page finds the host before its own code runs.
 * Without either, the page sees no host and keeps its own file input, which the app refuses with
 * a pointer to the import tile and Share.
 */
private class JournalTilesBridge(
    private val main: android.os.Handler,
    private val tilesAvailable: () -> Boolean,
) {
    private var activeReplyProxy: JavaScriptReplyProxy? = null
    private var tornDown = false
    private var collectorJob: Job? = null

    private fun runOnMain(action: () -> Unit) {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            action()
        } else {
            main.post(action)
        }
    }

    fun startCollecting(tilePins: PhoneTilePins?) {
        if (tilePins == null) return
        collectorJob = CoroutineScope(Dispatchers.Main.immediate).launch {
            tilePins.state.collect {
                pushCurrentOnMain()
            }
        }
    }

    fun attachProxy(replyProxy: JavaScriptReplyProxy) {
        runOnMain {
            if (tornDown) return@runOnMain
            activeReplyProxy = replyProxy
            pushCurrentOnMain()
        }
    }

    fun documentStarted() {
        runOnMain {
            activeReplyProxy = null
        }
    }

    fun tearDown() {
        runOnMain {
            tornDown = true
            collectorJob?.cancel()
            collectorJob = null
            activeReplyProxy = null
        }
    }

    private fun pushCurrentOnMain() {
        if (tornDown) return
        val proxy = activeReplyProxy ?: return
        val payload = toJson(mapOf("control" to "tilesAvailability", "on" to tilesAvailable()))
        runCatching { proxy.postMessage(payload) }
    }
}

private fun isHostAttachMessage(data: String?): Boolean {
    if (data == null) return false
    val packet = runCatching { parseJson(data) }.getOrNull() as? Map<*, *> ?: return false
    val message = packet["message"] as? Map<*, *> ?: return false
    return message["type"] == "host.attach"
}

internal fun installJournalImportHost(
    context: android.content.Context,
    view: WebView,
    url: String,
    continuity: DashboardContinuity? = null,
    backContract: BackHostContract? = null,
    openPicker: (Boolean, (List<Uri>?) -> Unit) -> Unit,
    pickExportDestination: ((String, (ExportDestination?) -> Unit) -> Unit)? = null,
    openAuthBrowser: ((authorizeUrl: String, callbackScheme: String) -> Boolean)? = null,
    tilePinsOverride: PhoneTilePins? = null,
    tileOpenOverride: ((tileId: String, result: (WebTileOpenResult) -> Unit) -> Unit)? = null,
): JournalImportHost<Uri>? {
    if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER) ||
        !WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
    ) {
        PhoneDiagLog.emit(DiagEvent.JournalBrowser(eventClass = "import-host", outcome = "unsupported-webview"))
        return null
    }
    val origin = journalOriginOf(url)
    val contract = runCatching {
        context.assets.open("journal-web-host/import-host-contract.json").use { parseImportHostContract(it.readBytes()) }
    }.getOrNull()
    val authContract = runCatching {
        context.assets.open("journal-web-host/auth-host-contract.json").use { parseAuthHostContract(it.readBytes()) }
    }.getOrNull()?.takeIf { it.capability == contract?.capability }
    val exportContract = runCatching {
        context.assets.open("journal-web-host/export-host-contract.json").use { parseExportHostContract(it.readBytes()) }
    }.getOrNull()?.takeIf { it.capability == contract?.capability }
    val template = runCatching {
        context.assets.open("journal-web-host/import-host.js").use { String(it.readBytes(), Charsets.UTF_8) }
    }.getOrNull()
    if (origin == null || contract == null || template == null) {
        PhoneDiagLog.emit(DiagEvent.JournalBrowser(eventClass = "import-host", outcome = "invalid"))
        return null
    }
    val app = context.applicationContext
    val intake = ImportIntake.get(app)
    val main = android.os.Handler(android.os.Looper.getMainLooper())
    val fallbackBrowserOpener: (String, String) -> Boolean = { authorizeUrl, _ ->
        runCatching {
            deliverJournalExternalView(context, authorizeUrl)
            true
        }.getOrDefault(false)
    }
    val authHost = authContract?.let { auth ->
        JournalAuthHost(
            contract = auth,
            openBrowser = openAuthBrowser ?: fallbackBrowserOpener,
        )
    }
    val exportHost = if (exportContract != null && pickExportDestination != null) {
        JournalExportHost(
            contract = exportContract,
            manager = JournalExportTransferManager.get(app),
            pickDestination = pickExportDestination,
        )
    } else {
        null
    }
    val identityStore = syncStores(app).identityStore
    val documentJournal = identityStore.load()?.instanceId
    val tilePins = tilePinsOverride ?: (app as? PhoneApplication)?.tilePins
    val tilesAvailable = { tilePins?.tilesAvailable() == true }
    val resolvedBackContract = (backContract ?: runCatching {
        context.assets.open("journal-web-host/back-host-contract.json").use { parseBackHostContract(it.readBytes()) }
    }.getOrNull())?.takeIf { it.capability == contract.capability }
    val tileContract = runCatching {
        context.assets.open("journal-web-host/tile-host-contract.json").use { parseTileHostContract(it.readBytes()) }
    }.getOrNull()?.takeIf { it.capability == contract.capability }
    if (tilePins != null && tilePins.fresh.value == null) tilePins.refreshForJournal()
    val tileOpener: (tileId: String, result: (WebTileOpenResult) -> Unit) -> Unit = tileOpenOverride ?: { tileId, result ->
        main.post { WebTileLauncher.open(context, tileId, "", "", WebTileEntry.DASHBOARD, result) }
    }
    val tileHost = tileContract?.let { tc ->
        JournalTileHost(tc, tilesAvailable, tileOpener)
    }
    val tilesBridge = if (tileContract != null) JournalTilesBridge(main, tilesAvailable) else null
    val host = JournalImportHost(
        origin = origin,
        contract = contract,
        openPicker = openPicker,
        itemFor = { uri: Uri -> app.contentResolver.intakeItemFor(uri) },
        submit = { items, done -> intake.submit(items, onDone = done) },
        status = { id ->
            if (identityStore.load()?.instanceId == documentJournal) intake.store.handoffStatus(id, documentJournal)
            else ImportHandoffStatus("gone")
        },
        background = { work -> importHostReads.execute(work) },
        authHost = authHost,
        exportHost = exportHost,
        tileHost = tileHost,
        onDocumentStarted = { tilesBridge?.documentStarted() },
        onTearDown = { tilesBridge?.tearDown() },
    )
    return try {
        val rules = setOf(origin)
        WebViewCompat.addWebMessageListener(view, JOURNAL_IMPORT_BRIDGE, rules) { _, message, sourceOrigin, isMainFrame, replyProxy ->
            if (isMainFrame && sourceOrigin.toString().trimEnd('/') == origin) {
                exportHost?.attachEventSink { eventJson ->
                    main.post { runCatching { replyProxy.postMessage(eventJson) } }
                }
                if (tilesBridge != null && isHostAttachMessage(message.data)) {
                    tilesBridge.attachProxy(replyProxy)
                }
            }
            host.onMessage(message.data, sourceOrigin.toString(), isMainFrame) { text ->
                main.post { runCatching { replyProxy.postMessage(text) } }
            }
        }
        WebViewCompat.addDocumentStartJavaScript(
            view,
            journalImportHostScript(
                template = template,
                continuityContract = context.assets.open("journal-web-host/continuity-host-contract.json")
                    .bufferedReader().use { it.readText() },
                initialState = continuity?.initial(),
                contract = contract,
                origin = origin,
                authContract = authContract,
                exportContract = exportContract,
                tileContract = tileContract,
                tilesOn = tilesAvailable(),
                backContract = resolvedBackContract,
            ),
            rules,
        )
        tilesBridge?.startCollecting(tilePins)
        host
    } catch (_: RuntimeException) {
        tilesBridge?.tearDown()
        PhoneDiagLog.emit(DiagEvent.JournalBrowser(eventClass = "import-host", outcome = "refused"))
        null
    }
}

private fun streamSameOriginDownloadToSaf(
    appContext: android.content.Context,
    requestPath: String,
    destinationUri: Uri,
): Boolean {
    return runCatching {
        val stores = syncStores(appContext)
        val adapter = JournalBrowserUpstreamAdapter(
            publisher = stores.publisher,
            guard = stores.handshakeGuard,
        )
        val upstream = adapter.open()
        var writer: java.io.OutputStream? = null
        var okStatus = false
        try {
            upstream.requestStreaming(
                method = "GET",
                path = requestPath,
                headers = emptyList(),
                bodySource = null,
                responseSink = object : BrowserResponseSink {
                    override fun onStatusAndHeaders(status: Int, reason: String, headers: List<Pair<String, String>>) {
                        if (status !in 200..299) {
                            throw java.io.IOException("download returned HTTP $status")
                        }
                        okStatus = true
                        val pfd = appContext.contentResolver.openFileDescriptor(destinationUri, "wt")
                            ?: appContext.contentResolver.openFileDescriptor(destinationUri, "w")
                            ?: throw java.io.IOException("could not open SAF destination")
                        writer = android.os.ParcelFileDescriptor.AutoCloseOutputStream(pfd)
                    }

                    override fun onBodyChunk(chunk: ByteArray, offset: Int, length: Int) {
                        if (okStatus && length > 0) {
                            writer?.write(chunk, offset, length)
                        }
                    }

                    override fun onComplete() {
                        writer?.flush()
                    }
                },
            )
            okStatus
        } finally {
            runCatching { writer?.flush() }
            runCatching { writer?.close() }
            runCatching { upstream.close() }
        }
    }.getOrDefault(false)
}

private fun emitInvalidJournalWebHostContract() {
    PhoneDiagLog.emit(DiagEvent.JournalBrowser(eventClass = "host-contract", outcome = "invalid"))
}
