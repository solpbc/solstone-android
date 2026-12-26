// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import android.animation.ValueAnimator
import android.app.Activity
import android.content.ContextWrapper
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.inputmethod.InputMethodManager
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToDownIgnoreConsumed
import androidx.compose.ui.input.pointer.changedToUp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import app.solstone.core.identity.JournalMarkPresentation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/** Pure geometry, threshold, and velocity rules for the full-screen phone journal. */
object PhoneJournalGestureMath {
    const val OPEN_FRACTION: Float = 0.18f
    const val OPEN_VELOCITY_DP_PER_SEC: Float = 450f
    const val OPEN_FLICK_MIN_DP: Float = 20f

    const val CLOSE_FRACTION: Float = 0.22f
    const val CLOSE_VELOCITY_DP_PER_SEC: Float = 550f
    const val CLOSE_FLICK_MIN_DP: Float = 24f

    const val PAUSE_WINDOW_MS: Long = 90L
    const val VELOCITY_SAMPLE_WINDOW_MS: Long = 100L
    const val RAISE_CATCHUP_DP: Float = 50f
    const val RAISE_CORNER_DP: Float = 30f
    const val LOWER_MAX_CORNER_DP: Float = 34f
    const val MAX_SCRIM_ALPHA: Float = 0.20f
    const val PILL_HALO_DP: Float = 14f
    const val VERTICAL_CONE_RATIO: Float = 1.25f
    const val GLOW_QUIET_MS: Long = 700L

    data class DragSample(val yPx: Float, val timeMs: Long)

    fun isVerticalCone(primaryAbs: Float, crossAbs: Float): Boolean =
        primaryAbs > crossAbs * VERTICAL_CONE_RATIO

    fun shouldCommitOpen(
        upwardDp: Float,
        heightDp: Float,
        velocityUpDpPerSec: Float,
        pauseSinceMoveMs: Long,
    ): Boolean {
        if (heightDp <= 0f) return false
        if (upwardDp > heightDp * OPEN_FRACTION) return true
        return pauseSinceMoveMs <= PAUSE_WINDOW_MS &&
            upwardDp > OPEN_FLICK_MIN_DP &&
            velocityUpDpPerSec > OPEN_VELOCITY_DP_PER_SEC
    }

    fun shouldCommitClose(
        downwardDp: Float,
        heightDp: Float,
        velocityDownDpPerSec: Float,
        pauseSinceMoveMs: Long,
    ): Boolean {
        if (heightDp <= 0f) return false
        if (downwardDp > heightDp * CLOSE_FRACTION) return true
        return pauseSinceMoveMs <= PAUSE_WINDOW_MS &&
            downwardDp > CLOSE_FLICK_MIN_DP &&
            velocityDownDpPerSec > CLOSE_VELOCITY_DP_PER_SEC
    }

    /**
     * Top edge while raising from the journal button: catches up smoothly from the bottom edge
     * across [catchupPx], then tracks the finger 1:1 to the top of the screen.
     */
    fun raiseTopPx(
        containerHeightPx: Float,
        fingerStartYPx: Float,
        upwardPx: Float,
        catchupPx: Float,
    ): Float {
        val h = containerHeightPx.coerceAtLeast(0f)
        val up = upwardPx.coerceAtLeast(0f)
        val t = if (catchupPx > 0f) (up / catchupPx).coerceIn(0f, 1f) else 1f
        val startBand = (h - fingerStartYPx).coerceAtLeast(0f)
        return (h - startBand * t - up).coerceIn(0f, h)
    }

    fun dragCornerRadiusDp(isRaising: Boolean, isDragging: Boolean, travelDp: Float): Float {
        if (!isDragging) return 0f
        if (isRaising) return RAISE_CORNER_DP
        return (travelDp.coerceAtLeast(0f) / 2f).coerceIn(0f, LOWER_MAX_CORNER_DP)
    }

    fun scrimAlpha(topPx: Float, containerHeightPx: Float): Float {
        if (containerHeightPx <= 0f) return 0f
        return MAX_SCRIM_ALPHA * (1f - (topPx / containerHeightPx).coerceIn(0f, 1f))
    }

    /**
     * Expanded swipe-up start zone around the journal button, strictly clamped above the bottom
     * system gesture or navigation bar inset so it never competes with system edges.
     */
    fun swipeUpStartZone(
        pillRect: Rect,
        haloPx: Float,
        containerWidthPx: Float,
        containerHeightPx: Float,
        safeBottomPx: Float,
    ): Rect {
        val maxBottom = (containerHeightPx - safeBottomPx).coerceAtLeast(0f)
        val left = (pillRect.left - haloPx).coerceIn(0f, containerWidthPx)
        val right = (pillRect.right + haloPx).coerceIn(left, containerWidthPx)
        val top = (pillRect.top - haloPx).coerceIn(0f, maxBottom)
        val bottom = (pillRect.bottom + haloPx).coerceIn(top, maxBottom)
        return Rect(left, top, right, bottom)
    }

    /**
     * Computes release velocity in dp/s along the drag axis (`upward = true` returns positive speed
     * for upward motion; `upward = false` returns positive speed for downward motion). Returns `0f`
     * if the finger paused longer than [PAUSE_WINDOW_MS] before lifting.
     */
    fun releaseVelocityDpPerSec(
        samples: List<DragSample>,
        releaseTimeMs: Long,
        density: Float,
        upward: Boolean,
    ): Float {
        if (samples.size < 2 || density <= 0f) return 0f
        val last = samples.last()
        if (releaseTimeMs - last.timeMs > PAUSE_WINDOW_MS) return 0f
        val windowStart = last.timeMs - VELOCITY_SAMPLE_WINDOW_MS
        val first = samples.firstOrNull { it.timeMs >= windowStart } ?: samples[samples.size - 2]
        val dtMs = last.timeMs - first.timeMs
        if (dtMs <= 0L) return 0f
        val dyPx = if (upward) first.yPx - last.yPx else last.yPx - first.yPx
        val dp = dyPx / density
        return (dp * 1000f / dtMs.toFloat()).coerceAtLeast(0f)
    }
}

/** Lifecycle phases for the one-side full-screen journal overlay. */
enum class PhoneJournalOverlayPhase {
    CLOSED,
    PEEKING_UP,
    OPENING,
    OPEN,
    DRAGGING_DOWN,
    CLOSING,
}

private val SlideOutEasing = CubicBezierEasing(0.2f, 0.85f, 0.25f, 1f)
private val StandardDecelerateEasing = CubicBezierEasing(0f, 0f, 0f, 1f)

/**
 * Coordinates interactive raise, lower, predictive back, reduced motion, and commit semantics for
 * the one-side full-screen phone journal overlay.
 */
class PhoneJournalOverlayController(private val scope: CoroutineScope) {
    private var activeJob: Job? = null
    private var pendingOnClose: (() -> Unit)? = null

    var phase by mutableStateOf(PhoneJournalOverlayPhase.CLOSED)
        private set
    var offsetPx by mutableFloatStateOf(0f)
        private set
    var containerHeightPx by mutableFloatStateOf(0f)
    var homePillTopPx by mutableFloatStateOf(0f)
    var sheetMarkTopPx by mutableFloatStateOf(0f)
    var reducedMotion by mutableStateOf(false)
    var canGoBack by mutableStateOf(false)
    var returnsToHome by mutableStateOf(true)
    var glowQuiet by mutableStateOf(false)
        internal set
    var closeCommitEpoch by mutableIntStateOf(0)
        private set
    var closingCommitted by mutableStateOf(false)
        private set
    var droppingBack by mutableStateOf(false)
        private set
    var commitAwaitingOpen by mutableStateOf(false)
        private set
    var predictiveBackProgress by mutableFloatStateOf(0f)
        private set
    var predictiveBackSwipeEdge by mutableIntStateOf(0)
        private set

    val isPeeking: Boolean
        get() = phase == PhoneJournalOverlayPhase.PEEKING_UP || commitAwaitingOpen

    val isDragging: Boolean
        get() = (phase == PhoneJournalOverlayPhase.PEEKING_UP && !droppingBack) ||
            phase == PhoneJournalOverlayPhase.DRAGGING_DOWN

    val isRaising: Boolean
        get() = (phase == PhoneJournalOverlayPhase.PEEKING_UP && !droppingBack) ||
            phase == PhoneJournalOverlayPhase.OPENING

    val isFalling: Boolean
        get() = phase == PhoneJournalOverlayPhase.CLOSING ||
            (phase == PhoneJournalOverlayPhase.PEEKING_UP && droppingBack)

    /** Whether the overlay layer is placed over Home on one side. */
    val isOverlayVisible: Boolean
        get() = phase != PhoneJournalOverlayPhase.CLOSED &&
            !(phase == PhoneJournalOverlayPhase.PEEKING_UP && reducedMotion)

    /**
     * Home's floating pill hides from the first frame the journal is on screen and returns as soon
     * as the falling sheet's top edge clears it — while still ensuring two marks never show at
     * once. The falling sheet lies in front of Home and uncovers the pill cleanly as it passes.
     */
    val hidesHomePill: Boolean
        get() {
            if (!isOverlayVisible) return false
            if (isFalling && !reducedMotion && containerHeightPx > 0f && homePillTopPx > 0f) {
                val reachedPill = offsetPx >= homePillTopPx
                val markOffscreen = offsetPx + sheetMarkTopPx >= containerHeightPx
                if (reachedPill && markOffscreen) return false
            }
            return true
        }

    fun cornerRadiusDp(density: Float): Float {
        if (reducedMotion) return 0f
        if (predictiveBackProgress > 0f) return PhoneJournalGestureMath.RAISE_CORNER_DP
        val travelDp = if (density > 0f) offsetPx / density else 0f
        return when (phase) {
            PhoneJournalOverlayPhase.PEEKING_UP -> PhoneJournalGestureMath.RAISE_CORNER_DP
            PhoneJournalOverlayPhase.OPENING -> if (offsetPx > 1f) PhoneJournalGestureMath.RAISE_CORNER_DP else 0f
            PhoneJournalOverlayPhase.DRAGGING_DOWN, PhoneJournalOverlayPhase.CLOSING ->
                PhoneJournalGestureMath.dragCornerRadiusDp(isRaising = false, isDragging = true, travelDp = travelDp)
            PhoneJournalOverlayPhase.CLOSED, PhoneJournalOverlayPhase.OPEN -> 0f
        }
    }

    fun currentScrimAlpha(): Float {
        if (!isOverlayVisible) return 0f
        if (reducedMotion) return 0f
        if (predictiveBackProgress > 0f) {
            val d = StandardDecelerateEasing.transform(predictiveBackProgress.coerceIn(0f, 1f))
            return PhoneJournalGestureMath.MAX_SCRIM_ALPHA * (1f - d)
        }
        return PhoneJournalGestureMath.scrimAlpha(offsetPx, containerHeightPx)
    }

    fun deceleratedBackProgress(): Float =
        StandardDecelerateEasing.transform(predictiveBackProgress.coerceIn(0f, 1f))

    /** Syncs external open/close changes (tap, deep link, notice, shortcut, programmatic close). */
    fun syncExternalOpen(open: Boolean) {
        if (open) {
            commitAwaitingOpen = false
            droppingBack = false
            if (phase == PhoneJournalOverlayPhase.CLOSING || closingCommitted) {
                cancelClosingReentry()
                return
            }
            if (phase == PhoneJournalOverlayPhase.OPEN ||
                phase == PhoneJournalOverlayPhase.OPENING ||
                phase == PhoneJournalOverlayPhase.DRAGGING_DOWN
            ) {
                return
            }
            cancelActiveAnimation()
            predictiveBackProgress = 0f
            if (reducedMotion || containerHeightPx <= 0f) {
                phase = PhoneJournalOverlayPhase.OPEN
                snapOffsetImmediate(0f)
            } else {
                phase = PhoneJournalOverlayPhase.OPENING
                val startY = if (offsetPx in 1f..containerHeightPx) offsetPx else containerHeightPx
                offsetPx = startY
                activeJob = scope.launch {
                    Animatable(startY).animateTo(0f, tween(durationMillis = 320, easing = SlideOutEasing)) {
                        offsetPx = value
                    }
                    offsetPx = 0f
                    phase = PhoneJournalOverlayPhase.OPEN
                }
            }
        } else {
            if (closingCommitted) {
                // Already closing and external state cleared: finish cleanly without double-calling.
                cancelActiveAnimation()
                pendingOnClose = null
                closingCommitted = false
                droppingBack = false
                commitAwaitingOpen = false
                predictiveBackProgress = 0f
                phase = PhoneJournalOverlayPhase.CLOSED
                snapOffsetImmediate(0f)
            } else if (phase != PhoneJournalOverlayPhase.CLOSED && phase != PhoneJournalOverlayPhase.PEEKING_UP) {
                cancelAndReset()
            }
        }
    }

    /** Confirms that a committed swipe-up actually opened the journal host. */
    fun confirmExternalOpen() {
        commitAwaitingOpen = false
    }

    /**
     * Drops the sheet back down when a committed swipe-up's [onCommitOpen] declined to open the
     * journal (for example, pending approval handoff or a closed gate), so Home is never trapped
     * under an empty overlay and scrim.
     */
    fun abortUnopenedCommit() {
        if (!commitAwaitingOpen) return
        commitAwaitingOpen = false
        cancelActiveAnimation()
        predictiveBackProgress = 0f
        if (reducedMotion || containerHeightPx <= 0f) {
            droppingBack = false
            phase = PhoneJournalOverlayPhase.CLOSED
            snapOffsetImmediate(0f)
        } else {
            phase = PhoneJournalOverlayPhase.PEEKING_UP
            droppingBack = true
            animateDropBackToClosed(offsetPx, containerHeightPx)
        }
    }

    /** Called when a notice, link, or shortcut re-requests the journal while closing. */
    fun onJournalAsked() {
        if (phase == PhoneJournalOverlayPhase.CLOSING || closingCommitted) {
            cancelClosingReentry()
        }
    }

    private fun cancelClosingReentry() {
        cancelActiveAnimation()
        pendingOnClose = null
        closingCommitted = false
        droppingBack = false
        commitAwaitingOpen = false
        predictiveBackProgress = 0f
        if (reducedMotion || offsetPx <= 1f) {
            phase = PhoneJournalOverlayPhase.OPEN
            snapOffsetImmediate(0f)
        } else {
            phase = PhoneJournalOverlayPhase.OPENING
            val startY = offsetPx
            activeJob = scope.launch {
                Animatable(startY).animateTo(0f, tween(durationMillis = 240, easing = SlideOutEasing)) {
                    offsetPx = value
                }
                offsetPx = 0f
                phase = PhoneJournalOverlayPhase.OPEN
            }
        }
    }

    /** Opens immediately without sliding (used when folding from two sides with the journal touched last). */
    fun snapOpen() {
        cancelActiveAnimation()
        pendingOnClose = null
        closingCommitted = false
        droppingBack = false
        commitAwaitingOpen = false
        predictiveBackProgress = 0f
        phase = PhoneJournalOverlayPhase.OPEN
        snapOffsetImmediate(0f)
    }

    fun beginPeekUp(startYPx: Float, upwardPx: Float, catchupPx: Float) {
        if (phase != PhoneJournalOverlayPhase.CLOSED && phase != PhoneJournalOverlayPhase.PEEKING_UP) return
        cancelActiveAnimation()
        droppingBack = false
        commitAwaitingOpen = false
        predictiveBackProgress = 0f
        phase = PhoneJournalOverlayPhase.PEEKING_UP
        if (!reducedMotion) {
            val target = PhoneJournalGestureMath.raiseTopPx(containerHeightPx, startYPx, upwardPx, catchupPx)
            snapOffsetImmediate(target)
        } else {
            snapOffsetImmediate(0f)
        }
    }

    fun updatePeekUp(startYPx: Float, upwardPx: Float, catchupPx: Float) {
        if (phase != PhoneJournalOverlayPhase.PEEKING_UP || droppingBack) return
        if (!reducedMotion) {
            val target = PhoneJournalGestureMath.raiseTopPx(containerHeightPx, startYPx, upwardPx, catchupPx)
            snapOffsetImmediate(target)
        }
    }

    fun finishPeekUp(commit: Boolean, onCommitOpen: () -> Unit) {
        if (phase != PhoneJournalOverlayPhase.PEEKING_UP || droppingBack) return
        cancelActiveAnimation()
        if (commit) {
            // Invoke onCommitOpen immediately so lock shielding and recents protection engage on frame 0.
            droppingBack = false
            commitAwaitingOpen = true
            phase = if (reducedMotion || containerHeightPx <= 0f) {
                PhoneJournalOverlayPhase.OPEN
            } else {
                PhoneJournalOverlayPhase.OPENING
            }
            onCommitOpen()
            if (reducedMotion || containerHeightPx <= 0f) {
                snapOffsetImmediate(0f)
                phase = PhoneJournalOverlayPhase.OPEN
            } else {
                val startY = offsetPx
                activeJob = scope.launch {
                    Animatable(startY).animateTo(0f, tween(durationMillis = 260, easing = SlideOutEasing)) {
                        offsetPx = value
                    }
                    offsetPx = 0f
                    phase = PhoneJournalOverlayPhase.OPEN
                }
            }
        } else {
            commitAwaitingOpen = false
            if (reducedMotion || containerHeightPx <= 0f) {
                droppingBack = false
                phase = PhoneJournalOverlayPhase.CLOSED
                snapOffsetImmediate(0f)
            } else {
                droppingBack = true
                animateDropBackToClosed(offsetPx, containerHeightPx)
            }
        }
    }

    private fun animateDropBackToClosed(startY: Float, targetY: Float) {
        val fraction = if (targetY > 0f) ((targetY - startY) / targetY).coerceIn(0.4f, 1f) else 1f
        val durationMs = (180f * fraction).roundToInt().coerceAtLeast(72)
        activeJob = scope.launch {
            Animatable(startY).animateTo(
                targetY,
                tween(durationMillis = durationMs, easing = SlideOutEasing),
            ) {
                offsetPx = value
            }
            droppingBack = false
            phase = PhoneJournalOverlayPhase.CLOSED
            offsetPx = 0f
        }
    }

    fun beginDragDown() {
        if (phase != PhoneJournalOverlayPhase.OPEN && phase != PhoneJournalOverlayPhase.OPENING) return
        cancelActiveAnimation()
        predictiveBackProgress = 0f
        phase = PhoneJournalOverlayPhase.DRAGGING_DOWN
    }

    fun updateDragDown(downwardPx: Float) {
        if (phase != PhoneJournalOverlayPhase.DRAGGING_DOWN) return
        if (!reducedMotion) {
            snapOffsetImmediate(downwardPx.coerceAtLeast(0f))
        } else {
            snapOffsetImmediate(0f)
        }
    }

    fun finishDragDown(commit: Boolean, onCommitClose: () -> Unit) {
        if (phase != PhoneJournalOverlayPhase.DRAGGING_DOWN) return
        if (commit) {
            commitClose(onCommitClose)
        } else {
            cancelActiveAnimation()
            if (reducedMotion || offsetPx <= 1f) {
                phase = PhoneJournalOverlayPhase.OPEN
                snapOffsetImmediate(0f)
            } else {
                val startY = offsetPx
                activeJob = scope.launch {
                    Animatable(startY).animateTo(
                        0f,
                        spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMedium),
                    ) {
                        offsetPx = value
                    }
                    offsetPx = 0f
                    phase = PhoneJournalOverlayPhase.OPEN
                }
            }
        }
    }

    fun commitClose(onCommitClose: () -> Unit) {
        if (closingCommitted) return
        cancelActiveAnimation()
        closingCommitted = true
        predictiveBackProgress = 0f
        closeCommitEpoch += 1
        pendingOnClose = onCommitClose
        if (reducedMotion || containerHeightPx <= 0f) {
            finishPendingClose()
        } else {
            phase = PhoneJournalOverlayPhase.CLOSING
            val startY = offsetPx
            val targetY = containerHeightPx
            activeJob = scope.launch {
                Animatable(startY).animateTo(
                    targetY,
                    tween(durationMillis = 220, easing = SlideOutEasing),
                ) {
                    offsetPx = value
                }
                finishPendingClose()
            }
        }
    }

    fun updatePredictiveBack(progress: Float, swipeEdge: Int) {
        if (phase != PhoneJournalOverlayPhase.OPEN && phase != PhoneJournalOverlayPhase.OPENING) return
        predictiveBackProgress = progress.coerceIn(0f, 1f)
        predictiveBackSwipeEdge = swipeEdge
    }

    fun cancelPredictiveBack() {
        predictiveBackProgress = 0f
    }

    fun commitPredictiveBack(onCommitClose: () -> Unit) {
        predictiveBackProgress = 0f
        commitClose(onCommitClose)
    }

    /**
     * Handles activity pause/stop or window resize mid-gesture:
     * - If a close was already committed, completes `onClose` immediately so unlock ends.
     * - Otherwise settles any uncommitted drag back to where it started.
     */
    fun onLifecyclePauseOrStop() {
        if (closingCommitted) {
            cancelActiveAnimation()
            finishPendingClose()
            return
        }
        cancelActiveAnimation()
        droppingBack = false
        predictiveBackProgress = 0f
        if (commitAwaitingOpen) {
            commitAwaitingOpen = false
            phase = PhoneJournalOverlayPhase.CLOSED
            snapOffsetImmediate(0f)
            return
        }
        when (phase) {
            PhoneJournalOverlayPhase.PEEKING_UP -> {
                phase = PhoneJournalOverlayPhase.CLOSED
                snapOffsetImmediate(0f)
            }
            PhoneJournalOverlayPhase.DRAGGING_DOWN, PhoneJournalOverlayPhase.OPENING -> {
                phase = PhoneJournalOverlayPhase.OPEN
                snapOffsetImmediate(0f)
            }
            PhoneJournalOverlayPhase.CLOSED, PhoneJournalOverlayPhase.OPEN, PhoneJournalOverlayPhase.CLOSING -> Unit
        }
    }

    /**
     * Resets one-side state synchronously on fold to two sides and returns any pending committed
     * close callback so the caller can invoke it cleanly outside composition.
     */
    fun takePendingCloseOnFoldToTwoSides(): (() -> Unit)? {
        cancelActiveAnimation()
        val close = if (closingCommitted) pendingOnClose else null
        pendingOnClose = null
        closingCommitted = false
        droppingBack = false
        commitAwaitingOpen = false
        predictiveBackProgress = 0f
        phase = PhoneJournalOverlayPhase.CLOSED
        snapOffsetImmediate(0f)
        return close
    }

    /** Called when unfolding to two sides or when the one-side host disposes. */
    fun onFoldToTwoSidesOrDispose() {
        takePendingCloseOnFoldToTwoSides()?.invoke()
    }

    fun cancelAndReset() {
        cancelActiveAnimation()
        pendingOnClose = null
        closingCommitted = false
        droppingBack = false
        commitAwaitingOpen = false
        predictiveBackProgress = 0f
        phase = PhoneJournalOverlayPhase.CLOSED
        snapOffsetImmediate(0f)
    }

    private fun finishPendingClose() {
        val close = pendingOnClose
        pendingOnClose = null
        closingCommitted = false
        droppingBack = false
        commitAwaitingOpen = false
        predictiveBackProgress = 0f
        phase = PhoneJournalOverlayPhase.CLOSED
        snapOffsetImmediate(0f)
        close?.invoke()
    }

    private fun cancelActiveAnimation() {
        activeJob?.cancel()
        activeJob = null
    }

    private fun snapOffsetImmediate(value: Float) {
        offsetPx = value
    }
}

val LocalPhoneJournalOverlay = compositionLocalOf<PhoneJournalOverlayController?> { null }

/** Test hook allowing Compose instrumentation tests to override Android's animator scale cleanly. */
val LocalPhoneReducedMotionOverride = compositionLocalOf<Boolean?> { null }

@Composable
fun rememberPhoneJournalOverlayController(): PhoneJournalOverlayController {
    val scope = rememberCoroutineScope()
    return remember(scope) { PhoneJournalOverlayController(scope) }
}

@Composable
internal fun rememberReducedMotion(): Boolean {
    val override = LocalPhoneReducedMotionOverride.current
    if (override != null) return override
    val context = LocalContext.current
    fun readScaleDisabled(): Boolean {
        val scaleZero = runCatching {
            Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
        }.getOrDefault(false)
        return scaleZero || !ValueAnimator.areAnimatorsEnabled()
    }
    var reduced by remember { mutableStateOf(readScaleDisabled()) }
    DisposableEffect(context) {
        val resolver = context.contentResolver
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                reduced = readScaleDisabled()
            }
        }
        val uri = Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE)
        runCatching { resolver.registerContentObserver(uri, false, observer) }
        reduced = readScaleDisabled()
        onDispose { runCatching { resolver.unregisterContentObserver(observer) } }
    }
    return reduced
}

/** Commits predictive back for [PhoneBackLadder] without placing control flow in that file. */
internal fun finishJournalPredictiveBack(
    controller: PhoneJournalOverlayController?,
    onClose: () -> Unit,
) {
    if (controller != null) {
        controller.commitPredictiveBack(onClose)
    } else {
        onClose()
    }
}

/** Checks whether the soft keyboard (IME) is currently visible on [view]'s window. */
fun isSoftKeyboardVisible(view: View): Boolean =
    ViewCompat.getRootWindowInsets(view)?.isVisible(WindowInsetsCompat.Type.ime()) == true

/** Hides the soft keyboard (IME) on [view]'s window. */
fun hideSoftKeyboard(view: View) {
    val activity = view.context.findActivity()
    if (activity != null) {
        WindowInsetsControllerCompat(activity.window, view).hide(WindowInsetsCompat.Type.ime())
    }
    view.context.getSystemService(InputMethodManager::class.java)
        ?.hideSoftInputFromWindow(view.windowToken, 0)
}

private tailrec fun android.content.Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/**
 * Watches [PointerEventPass.Initial] on the common ancestor containing both Home's deck and
 * [PhoneJournalPill] so upward drags starting inside the expanded pill zone (clamped above the
 * bottom system gesture area) raise the full-screen journal without blocking taps or scrolls in the
 * surrounding 14 dp halo.
 */
@Composable
internal fun Modifier.journalSwipeUpFromPill(
    enabled: Boolean,
    pillRectInBox: () -> Rect?,
    safeBottomPx: () -> Float,
    controller: PhoneJournalOverlayController?,
    onCommitOpen: () -> Unit,
): Modifier {
    if (controller == null) return this
    val enabledState by rememberUpdatedState(enabled)
    val pillRectState by rememberUpdatedState(pillRectInBox)
    val safeBottomState by rememberUpdatedState(safeBottomPx)
    val commitState by rememberUpdatedState(onCommitOpen)
    val density = LocalDensity.current.density
    val orientation = LocalConfiguration.current.orientation
    val haloPx = PhoneJournalGestureMath.PILL_HALO_DP * density
    val catchupPx = PhoneJournalGestureMath.RAISE_CATCHUP_DP * density

    LaunchedEffect(enabled, controller) {
        if (!enabled && controller.phase == PhoneJournalOverlayPhase.PEEKING_UP && !controller.droppingBack) {
            controller.finishPeekUp(commit = false, onCommitOpen = commitState)
        }
    }

    return pointerInput(controller, density, orientation) {
        val touchSlop = viewConfiguration.touchSlop
        val longPressTimeoutMs = viewConfiguration.longPressTimeoutMillis
        awaitPointerEventScope {
            var activeId: Long? = null
            var outsideTouchActive = false
            var downPos = Offset.Zero
            var downTimeMs = 0L
            var lockedOut = false
            var claiming = false
            val samples = ArrayList<PhoneJournalGestureMath.DragSample>(16)

            fun reset() {
                activeId = null
                outsideTouchActive = false
                lockedOut = false
                claiming = false
                samples.clear()
            }

            try {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val pressed = event.changes.filter { it.pressed }
                    if (activeId == null) {
                        if (pressed.isEmpty()) {
                            outsideTouchActive = false
                            continue
                        }
                        if (outsideTouchActive) continue
                        if (pressed.size == 1 && enabledState) {
                            val first = pressed[0]
                            if (first.changedToDownIgnoreConsumed()) {
                                val rect = pillRectState()
                                val zone = rect?.let {
                                    PhoneJournalGestureMath.swipeUpStartZone(
                                        pillRect = it,
                                        haloPx = haloPx,
                                        containerWidthPx = size.width.toFloat(),
                                        containerHeightPx = size.height.toFloat(),
                                        safeBottomPx = safeBottomState(),
                                    )
                                }
                                if (zone != null && zone.contains(first.position)) {
                                    activeId = first.id.value
                                    downPos = first.position
                                    downTimeMs = first.uptimeMillis
                                    lockedOut = false
                                    claiming = false
                                    samples.clear()
                                    samples.add(PhoneJournalGestureMath.DragSample(first.position.y, first.uptimeMillis))
                                } else {
                                    outsideTouchActive = true
                                }
                            } else {
                                outsideTouchActive = true
                            }
                        } else {
                            outsideTouchActive = true
                        }
                        continue
                    }

                    // Multi-touch cancels an active peek or locks out the touch immediately.
                    if (pressed.size > 1) {
                        if (claiming) {
                            claiming = false
                            controller.finishPeekUp(commit = false, onCommitOpen = commitState)
                        }
                        lockedOut = true
                        continue
                    }

                    val tracked = event.changes.firstOrNull { it.id.value == activeId }
                    if (tracked == null || !tracked.pressed) {
                        val releaseTime = tracked?.uptimeMillis ?: (samples.lastOrNull()?.timeMs ?: downTimeMs)
                        if (claiming) {
                            claiming = false
                            val upwardPx = (downPos.y - (tracked?.position?.y ?: samples.lastOrNull()?.yPx ?: downPos.y))
                                .coerceAtLeast(0f)
                            val upwardDp = upwardPx / density
                            val heightDp = (controller.containerHeightPx.takeIf { it > 0f } ?: size.height.toFloat()) / density
                            val lastMoveMs = samples.lastOrNull()?.timeMs ?: downTimeMs
                            val pauseMs = (releaseTime - lastMoveMs).coerceAtLeast(0L)
                            val velDp = PhoneJournalGestureMath.releaseVelocityDpPerSec(
                                samples = samples,
                                releaseTimeMs = releaseTime,
                                density = density,
                                upward = true,
                            )
                            val canceled = tracked == null || !tracked.changedToUp()
                            if (tracked != null && !canceled) tracked.consume()
                            val commit = !canceled && PhoneJournalGestureMath.shouldCommitOpen(
                                upwardDp = upwardDp,
                                heightDp = heightDp,
                                velocityUpDpPerSec = velDp,
                                pauseSinceMoveMs = pauseMs,
                            )
                            controller.finishPeekUp(commit = commit, onCommitOpen = commitState)
                        }
                        if (pressed.isEmpty()) reset()
                        continue
                    }

                    if (lockedOut) continue
                    if (!enabledState) {
                        if (claiming) {
                            claiming = false
                            controller.finishPeekUp(commit = false, onCommitOpen = commitState)
                        }
                        lockedOut = true
                        continue
                    }

                    val dx = tracked.position.x - downPos.x
                    val dy = tracked.position.y - downPos.y
                    val upwardPx = -dy

                    if (!claiming) {
                        // Long press is never a pull; clock stops once finger passes touch slop.
                        if (tracked.uptimeMillis - downTimeMs >= longPressTimeoutMs) {
                            lockedOut = true
                            continue
                        }
                        if (dy > touchSlop || (abs(dx) > touchSlop && !PhoneJournalGestureMath.isVerticalCone(upwardPx.coerceAtLeast(0f), abs(dx)))) {
                            lockedOut = true
                            continue
                        }
                        if (upwardPx > touchSlop && PhoneJournalGestureMath.isVerticalCone(upwardPx, abs(dx))) {
                            claiming = true
                            tracked.consume()
                            samples.add(PhoneJournalGestureMath.DragSample(tracked.position.y, tracked.uptimeMillis))
                            controller.beginPeekUp(downPos.y, upwardPx, catchupPx)
                        }
                    } else {
                        tracked.consume()
                        samples.add(PhoneJournalGestureMath.DragSample(tracked.position.y, tracked.uptimeMillis))
                        if (samples.size > 32) samples.removeAt(0)
                        controller.updatePeekUp(downPos.y, upwardPx, catchupPx)
                    }
                }
            } finally {
                if (claiming) {
                    claiming = false
                    controller.finishPeekUp(commit = false, onCommitOpen = commitState)
                }
            }
        }
    }
}

/**
 * Pull-down gesture for the full-screen journal top bar and non-scrolling native covers.
 * Tracks window-stable coordinates so translating the container never feeds back into the drag.
 */
@Composable
fun Modifier.journalPullDown(
    enabled: Boolean,
    controller: PhoneJournalOverlayController?,
    onClose: () -> Unit,
): Modifier {
    if (!enabled || controller == null) return this
    val closeState by rememberUpdatedState(onClose)
    val view = LocalView.current
    val density = LocalDensity.current.density
    val orientation = LocalConfiguration.current.orientation
    var coords by remember { mutableStateOf<LayoutCoordinates?>(null) }

    return onGloballyPositioned { coords = it }
        .pointerInput(controller, density, view, orientation) {
            val touchSlop = viewConfiguration.touchSlop
            val longPressTimeoutMs = viewConfiguration.longPressTimeoutMillis
            awaitPointerEventScope {
                var activeId: Long? = null
                var outsideTouchActive = false
                var downWindow = Offset.Zero
                var claimWindowY = 0f
                var downTimeMs = 0L
                var lockedOut = false
                var claiming = false
                var consumedKeyboard = false
                val samples = ArrayList<PhoneJournalGestureMath.DragSample>(16)

                fun toWindow(local: Offset): Offset {
                    val c = coords
                    return if (c != null && c.isAttached) c.localToWindow(local) else local
                }

                fun reset() {
                    activeId = null
                    outsideTouchActive = false
                    lockedOut = false
                    claiming = false
                    consumedKeyboard = false
                    samples.clear()
                }

                try {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val pressed = event.changes.filter { it.pressed }
                        if (activeId == null) {
                            if (pressed.isEmpty()) {
                                outsideTouchActive = false
                                continue
                            }
                            if (outsideTouchActive) continue
                            if (pressed.size == 1) {
                                val first = pressed[0]
                                if (first.changedToDownIgnoreConsumed()) {
                                    activeId = first.id.value
                                    downWindow = toWindow(first.position)
                                    downTimeMs = first.uptimeMillis
                                    lockedOut = false
                                    claiming = false
                                    consumedKeyboard = false
                                    samples.clear()
                                    samples.add(PhoneJournalGestureMath.DragSample(downWindow.y, first.uptimeMillis))
                                } else {
                                    outsideTouchActive = true
                                }
                            } else {
                                outsideTouchActive = true
                            }
                            continue
                        }

                        if (pressed.size > 1) {
                            if (claiming) {
                                claiming = false
                                controller.finishDragDown(commit = false, onCommitClose = closeState)
                            }
                            lockedOut = true
                            continue
                        }

                        val tracked = event.changes.firstOrNull { it.id.value == activeId }
                        if (tracked == null || !tracked.pressed) {
                            val releaseTime = tracked?.uptimeMillis ?: (samples.lastOrNull()?.timeMs ?: downTimeMs)
                            if (claiming) {
                                claiming = false
                                val currentY = tracked?.let { toWindow(it.position).y }
                                    ?: samples.lastOrNull()?.yPx
                                    ?: claimWindowY
                                val downwardPx = (currentY - claimWindowY).coerceAtLeast(0f)
                                val downwardDp = downwardPx / density
                                val heightDp = (controller.containerHeightPx.takeIf { it > 0f } ?: view.height.toFloat()) / density
                                val lastMoveMs = samples.lastOrNull()?.timeMs ?: downTimeMs
                                val pauseMs = (releaseTime - lastMoveMs).coerceAtLeast(0L)
                                val velDp = PhoneJournalGestureMath.releaseVelocityDpPerSec(
                                    samples = samples,
                                    releaseTimeMs = releaseTime,
                                    density = density,
                                    upward = false,
                                )
                                val canceled = tracked == null || !tracked.changedToUp()
                                if (tracked != null && !canceled) tracked.consume()
                                val commit = !canceled && PhoneJournalGestureMath.shouldCommitClose(
                                    downwardDp = downwardDp,
                                    heightDp = heightDp,
                                    velocityDownDpPerSec = velDp,
                                    pauseSinceMoveMs = pauseMs,
                                )
                                controller.finishDragDown(commit = commit, onCommitClose = closeState)
                            }
                            if (pressed.isEmpty()) reset()
                            continue
                        }

                        if (consumedKeyboard) {
                            tracked.consume()
                            continue
                        }
                        if (lockedOut) continue

                        val posWindow = toWindow(tracked.position)
                        val dx = posWindow.x - downWindow.x
                        val dy = posWindow.y - downWindow.y

                        if (!claiming) {
                            // Long press is never a pull; clock stops when finger passes touch slop.
                            if (tracked.uptimeMillis - downTimeMs >= longPressTimeoutMs) {
                                lockedOut = true
                                continue
                            }
                            if (dy < -touchSlop || (abs(dx) > touchSlop && !PhoneJournalGestureMath.isVerticalCone(dy.coerceAtLeast(0f), abs(dx)))) {
                                lockedOut = true
                                continue
                            }
                            if (dy > touchSlop && PhoneJournalGestureMath.isVerticalCone(dy, abs(dx))) {
                                tracked.consume()
                                if (isSoftKeyboardVisible(view)) {
                                    hideSoftKeyboard(view)
                                    consumedKeyboard = true
                                    continue
                                }
                                claiming = true
                                claimWindowY = posWindow.y
                                samples.clear()
                                samples.add(PhoneJournalGestureMath.DragSample(posWindow.y, tracked.uptimeMillis))
                                controller.beginDragDown()
                                controller.updateDragDown(0f)
                            }
                        } else {
                            tracked.consume()
                            samples.add(PhoneJournalGestureMath.DragSample(posWindow.y, tracked.uptimeMillis))
                            if (samples.size > 32) samples.removeAt(0)
                            controller.updateDragDown((posWindow.y - claimWindowY).coerceAtLeast(0f))
                        }
                    }
                } finally {
                    if (claiming) {
                        claiming = false
                        controller.finishDragDown(commit = false, onCommitClose = closeState)
                    }
                }
            }
        }
}

/**
 * Full-screen one-side journal top bar: decorative grab handle, leading X (`>= 48.dp`), and the
 * journal's mark. Custom layout ensures X is never clipped or overlapped at the largest text sizes,
 * and omits the decorative grab handle if the mark needs that space.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PhoneJournalFullScreenTopBar(
    presentation: JournalMarkPresentation,
    closeLabel: String,
    closeFocus: FocusRequester,
    onClose: () -> Unit,
    overlay: PhoneJournalOverlayController? = LocalPhoneJournalOverlay.current,
    interactive: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val view = LocalView.current
    val pullModifier = if (interactive) {
        Modifier.journalPullDown(enabled = true, controller = overlay, onClose = onClose)
    } else {
        Modifier
    }
    val grabColor = shellSecondaryInk.copy(alpha = 0.55f)
    var barCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }
    var markCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }
    fun publishSheetMarkTop() {
        val bar = barCoords
        val mark = markCoords
        if (overlay != null && bar != null && bar.isAttached && mark != null && mark.isAttached) {
            overlay.sheetMarkTopPx = bar.localBoundingBoxOf(mark).top.coerceAtLeast(0f)
        }
    }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .onGloballyPositioned {
                barCoords = it
                publishSheetMarkTop()
            }
            .background(MaterialTheme.colorScheme.background)
            .then(pullModifier)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)),
    ) {
        Layout(
            content = {
                Box(
                    Modifier
                        .size(width = 36.dp, height = 5.dp)
                        .clip(RoundedCornerShape(3.dp))
                        .background(grabColor)
                        .testTag("journalGrabHandle")
                        .clearAndSetSemantics {},
                )
                IconButton(
                    onClick = {
                        if (interactive) {
                            hideSoftKeyboard(view)
                            if (overlay != null) overlay.commitClose(onClose) else onClose()
                        }
                    },
                    enabled = interactive,
                    modifier = Modifier
                        .focusRequester(closeFocus)
                        .testTag("journalSheetClose"),
                ) {
                    Icon(
                        painter = painterResource(R.drawable.phone_close),
                        contentDescription = closeLabel,
                        tint = MaterialTheme.colorScheme.onBackground,
                    )
                }
                PhoneJournalMarkPill(
                    onClick = null,
                    paired = true,
                    presentation = presentation,
                    isHeading = true,
                    modifier = Modifier.onGloballyPositioned {
                        markCoords = it
                        publishSheetMarkTop()
                    },
                )
            },
            modifier = Modifier
                .fillMaxWidth()
                .testTag("phoneJournalFullBar"),
        ) { measurables, constraints ->
            val width = constraints.maxWidth
            val minBarHeight = TopAppBarDefaults.TopAppBarExpandedHeight.roundToPx()
            val startPad = 4.dp.roundToPx()
            val gap = 4.dp.roundToPx()
            val endPad = 12.dp.roundToPx()
            val grabTop = 3.dp.roundToPx()
            val grabClearance = 2.dp.roundToPx()

            val grabPlaceable = measurables[0].measure(Constraints())
            val closePlaceable = measurables[1].measure(
                Constraints(minWidth = 48.dp.roundToPx(), minHeight = 48.dp.roundToPx(), maxWidth = width),
            )
            val xRight = startPad + closePlaceable.width
            val markMaxWidth = (width - xRight - gap - endPad).coerceAtLeast(0)
            val markPlaceable = measurables[2].measure(
                Constraints(minWidth = 0, maxWidth = markMaxWidth, minHeight = 0, maxHeight = Constraints.Infinity),
            )

            val grabBottom = grabTop + grabPlaceable.height
            val grabSpace = grabBottom + grabClearance
            val compactPad = 6.dp.roundToPx()
            val barHeight = maxOf(
                minBarHeight,
                closePlaceable.height + 8.dp.roundToPx(),
                markPlaceable.height + compactPad * 2,
            )

            val centeredMarkX = (width - markPlaceable.width) / 2
            val markX = if (centeredMarkX >= xRight + gap && centeredMarkX + markPlaceable.width <= width - endPad) {
                centeredMarkX
            } else {
                xRight + gap
            }
            val centeredMarkY = (barHeight - markPlaceable.height) / 2
            // Draw the decorative grab handle when the mark fits comfortably inside the standard bar;
            // drop it when large text wraps or grows the mark so the bar stays compact and clear.
            val drawGrab = barHeight - markPlaceable.height >= grabSpace + compactPad &&
                markPlaceable.height <= minBarHeight - 16.dp.roundToPx()
            val markY = if (drawGrab) max(centeredMarkY, grabSpace) else centeredMarkY

            layout(width, barHeight) {
                if (drawGrab) {
                    grabPlaceable.placeRelative((width - grabPlaceable.width) / 2, grabTop)
                }
                closePlaceable.placeRelative(startPad, (barHeight - closePlaceable.height) / 2)
                markPlaceable.placeRelative(markX, markY)
            }
        }
        HorizontalDivider(thickness = 1.dp, color = shellSideEdge)
    }
}
