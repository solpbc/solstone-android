// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import app.solstone.core.i18n.phoneText
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.safeGestures
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.tappableElement
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.adaptive.Posture
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.traversalIndex
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.round
import androidx.core.view.ViewCompat
import app.solstone.core.identity.JournalMarkPresentation
import kotlinx.coroutines.delay

/**
 * Where the journal is drawn. The caller composes it at one place in the tree whatever this says,
 * so the page it holds survives the window going from one side to two and back.
 */
sealed interface PhoneJournalPlace {
    /** One side at a time: over Home. ⚠ The one place a phone's own way of showing it belongs. */
    data object OverHome : PhoneJournalPlace

    /**
     * On the right. [behind]: a page is open on top of it. [onCanGoBack] tells the screen whether
     * the page itself takes the next Back, [onTouched] that a screen reader is reading it, and
     * [onBackFallback] handles Back when the page declines or fails to answer in time.
     */
    data class Resting(
        val behind: Boolean,
        val onCanGoBack: (Boolean) -> Unit = {},
        val onTouched: () -> Unit = {},
        val onBackFallback: () -> Unit = {},
    ) : PhoneJournalPlace

    /** Going to one side with something else in front. */
    data object Away : PhoneJournalPlace
}

/** The fold that runs top to bottom, if there is one. One that runs side to side moves nothing. */
internal fun Posture.crease(density: Density): PhoneCrease? =
    hingeList.firstOrNull { it.isVertical }?.let { hinge ->
        with(density) {
            PhoneCrease(hinge.bounds.left.toDp().value, hinge.bounds.right.toDp().value, halfOpen = !hinge.isFlat)
        }
    }

/**
 * Home, the journal's side and what is on top of it. All three stay composed at the same place in
 * the tree: on one side Home fills the window and the other two draw nothing here, and with Home
 * tucked away it is kept but not placed.
 */
@Composable
internal fun PhoneSidesLayout(
    sides: PhoneSides,
    homeHidden: Boolean,
    onTouched: (right: Boolean) -> Unit,
    rightFocus: FocusRequester,
    behind: Boolean,
    covered: Boolean,
    onRightPlaced: (IntRect?) -> Unit,
    home: @Composable () -> Unit,
    right: @Composable () -> Unit,
    onTop: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    journalOverlay: PhoneJournalOverlayController? = null,
    journalOverHome: Boolean = false,
) {
    val two = sides as? PhoneSides.Two
    val besideHome = two != null && !homeHidden
    val oneSideOverlayVisible = two == null && journalOverlay?.isOverlayVisible == true
    val oneSideCoversHome = two == null && (journalOverHome || oneSideOverlayVisible)
    // Each side pads for its own window edge only, and a keyboard raised by the journal leaves
    // Home where it is.
    val edges = WindowInsets.safeDrawing.union(WindowInsets.safeGestures)
    val homeInsets = if (two != null) edges.only(WindowInsetsSides.Right).union(WindowInsets.ime) else WindowInsets(0)
    val rightInsets = if (besideHome) edges.only(WindowInsetsSides.Left) else WindowInsets(0)
    val touched by rememberUpdatedState(onTouched)
    val density = LocalDensity.current.density
    val scrimColor = MaterialTheme.colorScheme.scrim
    val rightPlaced by rememberUpdatedState(onRightPlaced)
    DisposableEffect(two != null) {
        if (two == null) rightPlaced(null)
        onDispose { rightPlaced(null) }
    }
    if (two != null) {
        val rightAt = if (homeHidden) 0 else with(LocalDensity.current) { (two.home + two.gap).dp.roundToPx() }
        ScreenReaderSide(rightAt) { touched(it) }
    }
    Layout(
        contents = listOf(
            {
                Box(
                    Modifier
                        .then(
                            if (two == null) Modifier else Modifier
                                .touches { touched(false) }
                                .semantics { isTraversalGroup = true; traversalIndex = 0f },
                        )
                        .then(if (two == null && journalOverHome) Modifier.clearAndSetSemantics { } else Modifier)
                        .focusProperties {
                            if ((two != null && homeHidden) || (two == null && journalOverHome)) {
                                canFocus = false
                                onEnter = { cancelFocusChange() }
                            }
                        }
                        .focusGroup()
                        .consumeWindowInsets(homeInsets)
                        .clipToBounds()
                        .testTag("phoneHomeSide"),
                    propagateMinConstraints = true,
                ) { home() }
            },
            {
                Box(
                    Modifier
                        .then(
                            if (two == null) Modifier else Modifier
                                .touches { touched(true) }
                                .semantics { isTraversalGroup = true; traversalIndex = 1f },
                        )
                        .then(if (two != null && (behind || covered)) Modifier.clearAndSetSemantics { } else Modifier)
                        .onGloballyPositioned {
                            if (two != null) rightPlaced(IntRect(it.positionInWindow().round(), it.size))
                        }
                        .focusRequester(rightFocus)
                        .focusProperties { if (two != null && (behind || covered)) onEnter = { cancelFocusChange() } }
                        .focusGroup()
                        .consumeWindowInsets(rightInsets)
                        .then(
                            if (two == null && journalOverlay != null) {
                                Modifier.graphicsLayer {
                                    if (journalOverlay.reducedMotion) {
                                        alpha = 1f
                                        scaleX = 1f
                                        scaleY = 1f
                                        translationX = 0f
                                        translationY = 0f
                                        clip = false
                                    } else if (journalOverlay.predictiveBackProgress > 0f) {
                                        val d = journalOverlay.deceleratedBackProgress()
                                        val scale = 1f - 0.10f * d
                                        val edgeDir = if (journalOverlay.predictiveBackSwipeEdge == 0) 1f else -1f
                                        alpha = 1f
                                        scaleX = scale
                                        scaleY = scale
                                        translationX = edgeDir * 24.dp.toPx() * d
                                        translationY = 0f
                                        shape = RoundedCornerShape(PhoneJournalGestureMath.RAISE_CORNER_DP.dp)
                                        clip = true
                                    } else if (journalOverlay.phase == PhoneJournalOverlayPhase.CLOSED && journalOverHome) {
                                        // Frame 0 before syncExternalOpen(true) starts the slide: keep offscreen so tap never flashes.
                                        alpha = 1f
                                        scaleX = 1f
                                        scaleY = 1f
                                        translationX = 0f
                                        translationY = size.height
                                        clip = false
                                    } else {
                                        val radius = journalOverlay.cornerRadiusDp(density)
                                        alpha = 1f
                                        scaleX = 1f
                                        scaleY = 1f
                                        translationX = 0f
                                        translationY = journalOverlay.offsetPx
                                        shape = RoundedCornerShape(topStart = radius.dp, topEnd = radius.dp)
                                        clip = radius > 0f
                                    }
                                }
                            } else {
                                Modifier
                            },
                        )
                        .clipToBounds()
                        .testTag("phoneRightSide"),
                    propagateMinConstraints = true,
                ) { right() }
            },
            {
                Box(
                    Modifier
                        .then(
                            // ⚠ Empty, it must not listen: it lies over the journal and would take its touches.
                            if (two == null || !behind) Modifier else Modifier
                                .touches { touched(true) }
                                .semantics { isTraversalGroup = true; traversalIndex = 1f },
                        )
                        .then(if (covered) Modifier.clearAndSetSemantics { } else Modifier)
                        .consumeWindowInsets(rightInsets)
                        .clipToBounds(),
                    propagateMinConstraints = true,
                ) { onTop() }
            },
            {
                if (oneSideOverlayVisible) {
                    val scrimAlpha = journalOverlay!!.currentScrimAlpha()
                    Box(
                        Modifier
                            .background(scrimColor.copy(alpha = scrimAlpha))
                            .testTag("phoneJournalScrim")
                            .clearAndSetSemantics {}
                            .pointerInput(Unit) {
                                awaitPointerEventScope {
                                    while (true) {
                                        awaitPointerEvent().changes.forEach { it.consume() }
                                    }
                                }
                            },
                    )
                }
            },
        ),
        modifier = modifier
            .onSizeChanged { journalOverlay?.containerHeightPx = it.height.toFloat() }
            .then(if (two != null) Modifier.testTag("phoneTwoSides") else Modifier)
            .then(if (besideHome && two.gap == 0f) Modifier.edgeAt(two.home.dp) else Modifier),
    ) { (homeParts, rightParts, topParts, scrimParts), constraints ->
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        val homeWidth = two?.home?.dp?.roundToPx() ?: width
        val rightAt = if (two == null || homeHidden) 0 else (two.home + two.gap).dp.roundToPx()
        val homePlaced = homeParts.map { it.measure(Constraints.fixed(homeWidth, height)) }
        val onRight = Constraints.fixed(width - rightAt, height)
        val rightPlaced = rightParts.map { it.measure(onRight) }
        val topPlaced = topParts.map { it.measure(onRight) }
        val scrimPlaced = scrimParts.map { it.measure(Constraints.fixed(width, height)) }
        layout(width, height) {
            if (two == null || !homeHidden) homePlaced.forEach { it.place(0, 0) }
            if (two != null) {
                rightPlaced.forEach { it.place(rightAt, 0) }
                topPlaced.forEach { it.place(rightAt, 0) }
            } else if (oneSideCoversHome) {
                scrimPlaced.forEach { it.place(0, 0) }
                rightPlaced.forEach { it.place(0, 0) }
            }
        }
    }
}

/**
 * Lets two sides run to the window's own edges. The app asks for that when it starts, but on
 * Android 15 an activity that restarts itself, as this one does after its launch check, gets its
 * window back laid out between the system bars, and asking again is ignored.
 * ⚠ Only with two sides. What a phone shows doesn't change here.
 */
internal fun View.reachWindowEdges() {
    val content = rootView.findViewById<View>(android.R.id.content) ?: return
    generateSequence(content.parent as? View) { it.parent as? View }
        .filter { it.fitsSystemWindows }
        .forEach {
            it.fitsSystemWindows = false
            it.setPadding(0, 0, 0, 0)
        }
    ViewCompat.requestApplyInsets(content)
}

/** The line between the sides, whatever each of them shows. On a crease the gap does this. */
@Composable
private fun Modifier.edgeAt(x: Dp): Modifier {
    val line = shellSideEdge
    return drawWithContent {
        drawContent()
        val width = 1.dp.toPx()
        drawRect(line, topLeft = Offset(x.roundToPx() - width, 0f), size = Size(width, size.height))
    }
}

/**
 * The side a screen reader is reading. It moves without a touch or a key, and Compose doesn't say
 * where it went, so this asks as each move passes. ⚠ The page in a web view isn't Compose's: the
 * journal reports its own.
 */
@Composable
private fun ScreenReaderSide(rightAt: Int, onSide: (right: Boolean) -> Unit) {
    val view = LocalView.current
    val edge by rememberUpdatedState(rightAt)
    val report by rememberUpdatedState(onSide)
    DisposableEffect(view) {
        val parent = view.parent as? ViewGroup
        fun tell() {
            val reading = view.accessibilityNodeProvider?.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY) ?: return
            val bounds = Rect().also(reading::getBoundsInScreen)
            val origin = IntArray(2).also(view::getLocationOnScreen)
            report(bounds.centerX() - origin[0] >= edge)
        }
        parent?.accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onRequestSendAccessibilityEvent(host: ViewGroup, child: View, event: AccessibilityEvent): Boolean {
                // Asked a moment later, once the system has taken focus from where it was.
                if (event.eventType == AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED) view.post(::tell)
                return super.onRequestSendAccessibilityEvent(host, child, event)
            }
        }
        onDispose { parent?.accessibilityDelegate = null }
    }
}

/**
 * The owner's own touch or key on this side. It never takes the event. ⚠ Focus isn't one: the
 * journal's PIN field takes focus by itself.
 */
private fun Modifier.touches(onTouched: () -> Unit): Modifier = this
    .pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) {
                if (awaitPointerEvent(PointerEventPass.Initial).type == PointerEventType.Press) onTouched()
            }
        }
    }
    .onPreviewKeyEvent {
        onTouched()
        false
    }

/**
 * What the right side stays clear of, besides the status bar. It runs to the bottom of the window
 * under a gesture bar, which lets touches through, and stops above buttons, which don't.
 */
@Composable
private fun sideInsets(): WindowInsets =
    WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)
        .union(WindowInsets.tappableElement.only(WindowInsetsSides.Bottom))
        .union(WindowInsets.ime)

/** The right side at rest: the journal, or what shows without one, under a bar when Home is tucked away. */
@Composable
internal fun PhoneRightSide(
    homeHidden: Boolean,
    journalMark: JournalMarkPresentation?,
    showHomeFocus: FocusRequester,
    onShowHome: () -> Unit,
    oneSide: Boolean = false,
    content: @Composable () -> Unit,
) {
    Column(
        Modifier
            .fillMaxSize()
            .then(
                if (oneSide) Modifier
                else Modifier.windowInsetsPadding(sideInsets().union(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))),
            ),
    ) {
        if (!oneSide && homeHidden) {
            // As tall as Home's own bar, so the X is where Home's menu was.
            Box(Modifier.fillMaxWidth().height(TopAppBarDefaults.TopAppBarExpandedHeight).testTag("phoneJournalBar")) {
                PhoneCloseButton(
                    spoken = phoneText("android.home.show"),
                    onClick = onShowHome,
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .padding(start = 4.dp)
                        .focusRequester(showHomeFocus)
                        .testTag("phoneShowHome"),
                )
                if (journalMark != null) {
                    PhoneJournalMarkPill(
                        onClick = null,
                        paired = true,
                        presentation = journalMark,
                        isHeading = true,
                        modifier = Modifier.align(Alignment.Center),
                    )
                }
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth()) { content() }
    }
}

/** A page on a wide right side stops here, so its rows stay readable. */
private val PAGE_MAX_WIDTH = 720.dp

/** Where the bar puts a title beside its X. */
private val BAR_TITLE_START = 56.dp

/** The narrowest a page's column gets by starting under the title: a phone's own. */
private val PAGE_COLUMN_MIN = 328.dp

/**
 * What a page adds to its own margin to start under its title. On a narrow side it adds nothing and
 * starts under the X.
 */
private fun pageIndent(side: Dp): Dp {
    val margin = ShellMetrics.screenMargin
    return if (side - BAR_TITLE_START - margin >= PAGE_COLUMN_MIN) BAR_TITLE_START - margin else 0.dp
}

/** Where a page's rows go on the right side, the same on top of it and at rest. */
@Composable
internal fun PhonePageColumn(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    BoxWithConstraints(modifier.fillMaxWidth()) {
        Column(
            Modifier.padding(start = pageIndent(maxWidth)).widthIn(max = PAGE_MAX_WIDTH).fillMaxHeight(),
            content = content,
        )
    }
}

/** A page open on top of the right side: its bar holds the X and, where the page has none, its title. */
@Composable
internal fun PhonePageOnTop(
    title: String?,
    closeFocus: FocusRequester,
    onClose: () -> Unit,
    upButton: (@Composable () -> Unit)?,
    content: @Composable ColumnScope.() -> Unit,
) {
    OnTopFrame({ if (title != null) WholeWordText(title, Modifier.semantics { heading() }) }, closeFocus, onClose, upButton) {
        PhonePageColumn(Modifier.weight(1f)) {
            CompositionLocalProvider(LocalTitleInBar provides (title != null)) { content() }
        }
    }
}

/** How long a tile may take before its loading sign shows. */
const val TILE_LOADING_MS = 500L

/** A web tile on top of the right side. Its page draws in a window of its own, which looks the same around it. */
@Composable
internal fun PhoneWebTileOnTop(tile: PhoneOpenTile, closeFocus: FocusRequester, onClose: () -> Unit) {
    var slow by remember(tile.number) { mutableStateOf(false) }
    LaunchedEffect(tile.number) {
        delay(TILE_LOADING_MS)
        slow = true
    }
    OnTopFrame(
        title = {
            Column {
                Text(
                    tile.title,
                    Modifier.semantics { heading() },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = LocalTextStyle.current.withRoomForMarks(tile.title),
                )
                if (tile.origin != null) {
                    Text(
                        tile.origin,
                        style = MaterialTheme.typography.bodySmall,
                        color = shellSecondaryInk,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        },
        closeFocus = closeFocus,
        onClose = onClose,
        upButton = null,
    ) {
        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            // The tile's window has a loading sign of its own, but its process starts with it, so it can be a
            // while in coming. ⚠ Window focus doesn't tell: it is gone from here as soon as the tile starts.
            if (slow && !tile.up) CircularProgressIndicator(Modifier.testTag("phoneTileLoading"))
        }
    }
}

/** What every page on top shares: the ground, the bar and its X. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun OnTopFrame(
    title: @Composable () -> Unit,
    closeFocus: FocusRequester,
    onClose: () -> Unit,
    upButton: (@Composable () -> Unit)?,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.background,
        modifier = Modifier
            .fillMaxSize()
            .testTag("phoneOnTop"),
    ) {
        Column(Modifier.windowInsetsPadding(sideInsets())) {
            TopAppBar(
                title = title,
                navigationIcon = {
                    // The X closes all of what is on top. The arrow, one page further in, goes back one.
                    Row {
                        PhoneCloseButton(
                            spoken = phoneText("android.journal.close"),
                            onClick = onClose,
                            modifier = Modifier.focusRequester(closeFocus).testTag("phoneCloseTop"),
                        )
                        upButton?.invoke()
                    }
                },
                windowInsets = WindowInsets.statusBars,
            )
            content()
        }
    }
}

/** The bar above already names this page, so the page doesn't say it again. */
internal val LocalTitleInBar = compositionLocalOf { false }

@Composable
private fun PhoneCloseButton(spoken: String, onClick: () -> Unit, modifier: Modifier) {
    IconButton(onClick = onClick, modifier = modifier) {
        Icon(painter = painterResource(R.drawable.phone_close), contentDescription = spoken)
    }
}
