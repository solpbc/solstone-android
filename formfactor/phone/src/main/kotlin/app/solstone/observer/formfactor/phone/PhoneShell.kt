// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.safeGestures
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.DrawerState
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberDrawerState
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfo
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview

/**
 * Themed phone shell host.
 *
 * @param shellAttachment Slot for persistent navigation chrome shown alongside
 *        the destination content. Defaults to nothing. This module must not
 *        reference navigation types; those sit outside this module's boundary.
 * @param drawerState State for the shelf drawer. Defaults to a closed drawer.
 * @param shelfOpen Whether the shelf is open. It only suppresses the shell
 *        controls that remain visually behind the drawer.
 * @param drawerContent Content shown inside the shelf drawer. Defaults to
 *        nothing so existing shell hosts keep their current presentation.
 * @param content Destination content slot. Receives Scaffold paddingValues to
 *        use as lazy-grid contentPadding so tiles can scroll under the app bar.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PhoneShell(
    shellAttachment: @Composable () -> Unit = {},
    title: @Composable () -> Unit = {},
    statusAction: @Composable RowScope.() -> Unit = {},
    journalMark: @Composable () -> Unit = {},
    navigationIcon: @Composable () -> Unit = {},
    drawerState: DrawerState = rememberDrawerState(DrawerValue.Closed),
    shelfOpen: Boolean = false,
    showJournalPill: Boolean = true,
    besideJournal: Boolean = false,
    swipeUpEnabled: Boolean = false,
    onSwipeUpOpenJournal: () -> Unit = {},
    drawerContent: @Composable ColumnScope.() -> Unit = {},
    content: @Composable (PaddingValues) -> Unit = { PhoneShellDefaultContent() },
) {
    PhoneTheme {
        // Beside the journal nothing slides in from the edge, so Home keeps the drawer's gesture
        // margin for its tiles.
        val gestureInsets = if (besideJournal) {
            WindowInsets.safeGestures.only(WindowInsetsSides.Bottom)
        } else {
            WindowInsets.safeGestures
        }
        ModalNavigationDrawer(
            drawerContent = {
                PhoneShelfSheet(
                    drawerState = drawerState,
                    semanticsVisible = shelfOpen,
                    content = drawerContent,
                )
            },
            drawerState = drawerState,
            gesturesEnabled = !besideJournal,
        ) {
            Scaffold(
                modifier = Modifier.fillMaxSize(),
                containerColor = MaterialTheme.colorScheme.background,
                contentWindowInsets = WindowInsets.safeDrawing
                    .union(gestureInsets)
                    .only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom),
                topBar = {
                    TopAppBar(
                        title = title,
                        navigationIcon = navigationIcon,
                        actions = { statusAction() },
                        modifier = if (shelfOpen) {
                            Modifier.clearAndSetSemantics { }
                        } else {
                            Modifier.testTag("phoneAppBar")
                        },
                    )
                }
            ) { paddingValues ->
                // The pill floats over the content slot, so the Scaffold's own padding does not
                // account for it. Reserve its band here, once, rather than in each surface.
                // The band is the pill's measured height, never less than its usual slot: under
                // large text the pill grows, and a fixed band let it cover the deck's last row.
                val density = LocalDensity.current
                var pillHeight by remember { mutableStateOf(0.dp) }
                val contentPadding = remember(paddingValues, showJournalPill) {
                    if (showJournalPill) {
                        JournalPillBandPadding(paddingValues) { journalPillBand(pillHeight, ShellMetrics.journalPillSlot) }
                    } else {
                        paddingValues
                    }
                }
                val overlay = LocalPhoneJournalOverlay.current
                val hidesHomePill = if (overlay != null) {
                    overlay.hidesHomePill ||
                        (LocalPhoneJournalSheetOpen.current && overlay.phase == PhoneJournalOverlayPhase.CLOSED)
                } else {
                    LocalPhoneJournalSheetOpen.current
                }
                val safeBottomPx = WindowInsets.safeDrawing.union(WindowInsets.safeGestures).getBottom(density).toFloat()
                var boxCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }
                var pillCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }
                fun publishPillTop() {
                    val box = boxCoords
                    val pill = pillCoords
                    if (overlay != null && box != null && box.isAttached && pill != null && pill.isAttached) {
                        overlay.homePillTopPx = box.localBoundingBoxOf(pill).top.coerceAtLeast(0f)
                    }
                }
                Box(
                    Modifier
                        .fillMaxSize()
                        .onGloballyPositioned {
                            boxCoords = it
                            publishPillTop()
                        }
                        .journalSwipeUpFromPill(
                            enabled = swipeUpEnabled && showJournalPill,
                            pillRectInBox = {
                                val box = boxCoords
                                val pill = pillCoords
                                if (box != null && box.isAttached && pill != null && pill.isAttached) {
                                    box.localBoundingBoxOf(pill)
                                } else {
                                    null
                                }
                            },
                            safeBottomPx = { safeBottomPx },
                            controller = overlay,
                            onCommitOpen = onSwipeUpOpenJournal,
                        ),
                ) {
                    Row(Modifier.fillMaxSize()) {
                        shellAttachment()
                        Box(Modifier.weight(1f)) { content(contentPadding) }
                    }
                    if (showJournalPill) {
                        PhoneJournalPill(
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .windowInsetsPadding(gestureInsets)
                                .onSizeChanged { pillHeight = with(density) { it.height.toDp() } }
                                .onGloballyPositioned {
                                    pillCoords = it
                                    publishPillTop()
                                }
                                .graphicsLayer { alpha = if (hidesHomePill) 0f else 1f },
                            hideSemantics = shelfOpen || hidesHomePill,
                            mark = journalMark,
                        )
                    }
                }
            }
        }
    }
}

/**
 * The Scaffold's own padding with the floating journal pill's band added to the bottom.
 *
 * 🔴 A wrapper, ⛔ never a rebuilt [PaddingValues]. The Scaffold's value is computed from the
 * MEASURED top bar, so reading `calculateTopPadding()` during composition and freezing the result
 * captures it before the bar has been measured: the deck then started 64dp from the top instead
 * of 113dp and the first tile sat under the app bar. Only the instrumented gate could see it —
 * a JVM test has no layout pass to be early for. Delegating keeps every read at its original
 * call time.
 */
private class JournalPillBandPadding(
    private val base: PaddingValues,
    private val band: () -> Dp,
) : PaddingValues {
    override fun calculateLeftPadding(layoutDirection: LayoutDirection): Dp =
        base.calculateLeftPadding(layoutDirection)

    override fun calculateTopPadding(): Dp = base.calculateTopPadding()

    override fun calculateRightPadding(layoutDirection: LayoutDirection): Dp =
        base.calculateRightPadding(layoutDirection)

    override fun calculateBottomPadding(): Dp = base.calculateBottomPadding() + band()
}

/** The bottom band the floating journal pill needs: its measured height, never less than [slot]. */
internal fun journalPillBand(measured: Dp, slot: Dp): Dp = if (measured > slot) measured else slot

@Composable
internal fun PhoneShellDefaultContent() {
    val minWidthDp = currentWindowAdaptiveInfo(supportLargeAndXLargeWidth = true)
        .windowSizeClass
        .minWidthDp
    val widthClass = classifyWindowWidth(minWidthDp)
    Text(
        text = minWidthDp.toString(),
        modifier = Modifier
            .testTag("minWidthDp")
            .semantics { contentDescription = widthClass.name },
    )
}

@Preview(showBackground = true)
@Composable
private fun PhoneShellPreview() {
    PhoneShell()
}
