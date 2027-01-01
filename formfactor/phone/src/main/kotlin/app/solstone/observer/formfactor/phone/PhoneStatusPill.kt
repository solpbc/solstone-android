// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import androidx.compose.animation.core.InfiniteTransition
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.material3.Text
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.takeOrElse
import java.time.ZoneId
import kotlinx.coroutines.delay

/** The one wall-clock read the status surface uses. Callers pass the value onward. */
fun statusWallNow(): Long = System.currentTimeMillis()

fun interface PhoneStatusNow {
    fun nowEpochMs(): Long
}

val LocalPhoneStatusNow = staticCompositionLocalOf<PhoneStatusNow> {
    PhoneStatusNow { statusWallNow() }
}

private const val UNCOVERED_SETTLE_MS = 400L

/**
 * [value], held while [covered] and for a moment after, so the pill's words change only once the
 * pill is back in the accessibility tree.
 *
 * The pairing overlay takes the shell out of that tree. A pill that returns already showing its new
 * state is a new node with nothing changed, and a live region speaks only a change: answering `yes`
 * closed the prompt and a screen reader never heard the state it led to.
 */
@Composable
fun <T> heldWhileCovered(value: T, covered: Boolean): T {
    var shown by remember { mutableStateOf(value) }
    var settling by remember { mutableStateOf(false) }
    if (covered) settling = true
    LaunchedEffect(value, covered) {
        if (covered) return@LaunchedEffect
        if (settling) delay(UNCOVERED_SETTLE_MS)
        settling = false
        shown = value
    }
    return shown
}

/**
 * The status pill in the app bar.
 *
 * Two defects fixed at their cause:
 *
 * ⚠ **The dot was hardcoded to `SourceState.ON`**, so it drew the green "on" disc under
 * *every* pill state — a green dot beside the words `not paired`, which is the pill
 * contradicting itself. § 3's table assigns a dot per state (`connected` a green dot,
 * `offline` and `not paired` a *calm* one, `syncing` a pulse) and the pill now resolves
 * one. Same shape as the iOS defect where the pill rendered two of its four contract
 * states at once.
 *
 * ⚠ **The pill was a solid `primaryContainer` — full-strength sol orange** — which made
 * the loudest object on home a problem state, and put a decoration orange where the
 * approved mock puts a quiet cream-bright surface with a hairline. The pill is a
 * control on the ground, not a banner: the *dot* carries the state, and the surface
 * stays out of the way.
 */
@Composable
internal fun PhoneStatusPill(
    model: PhoneStatusModel,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    set: StatusWords? = null,
) {
    val now = LocalPhoneStatusNow.current.nowEpochMs()
    val zone = ZoneId.systemDefault()
    val kind = statusPillKind(model, now, zone)
    val text = statusPillText(model, now, zone)
    val pulse = statusPillPulses(kind)
    // 🔴 The infinite transition exists only while the pill pulses. Running it from 1 to 1 still
    // asked for a frame every vsync, so the app redrew all the time it was open (battery, and a
    // screen that never settles for an accessibility service).
    val pulseAlpha = if (pulse) statusPulseAlpha() else 1f
    // A calm dot is the state having nothing to celebrate and nothing to alarm about:
    // the ring shape at reduced ink. Derived from the scheme so it holds in both
    // appearances rather than pinning a light-ground grey.
    val calm = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f)
    val mark = statusPillMark(kind, model.holdsBack)
    val dotColor = when (kind) {
        StatusPillKind.SWITCHES_UNREADABLE -> MaterialTheme.colorScheme.error
        StatusPillKind.CONNECTED -> if (model.holdsBack) calm else LocalStatusOnGreen.current
        StatusPillKind.SYNCING -> MaterialTheme.colorScheme.primaryContainer
        StatusPillKind.IMPORT_REVIEW -> MaterialTheme.colorScheme.outline
        StatusPillKind.WAITING,
        StatusPillKind.CONNECTING,
        StatusPillKind.OFFLINE,
        StatusPillKind.NOT_PAIRED,
        StatusPillKind.REFUSED,
        StatusPillKind.AWAITING_MARK_CONFIRMATION,
        StatusPillKind.PAIRING_UNFINISHED,
        StatusPillKind.IMPORT_ATTENTION,
        StatusPillKind.UNAVAILABLE,
        -> calm
    }
    Box(
        modifier = modifier
            .testTag("statusPill")
            .heightIn(min = 34.dp)
            .shellSurface(shellSurface, shellHairline, TWO_LINE_SHAPE)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.padding(horizontal = STATUS_PILL_SIDE_PADDING, vertical = STATUS_PILL_VERTICAL_PADDING)) {
            TileStateRow(
                gap = STATUS_PILL_GAP,
                marker = {
                    Box(
                        Modifier
                            .testTag(if (pulse) "statusPulse" else "statusDot")
                            .size(STATUS_PILL_DOT)
                            .alpha(if (pulse) pulseAlpha else 1f),
                    ) {
                        if (kind == StatusPillKind.IMPORT_REVIEW) {
                            ImportStateMarker(kind = ImportMarkerKind.READY_TO_REVIEW)
                        } else {
                            PhoneTileDot(mark = mark, color = dotColor)
                        }
                    }
                },
            ) { place ->
                val style = statusPillTextStyle()
                Text(
                    text = set?.words ?: text,
                    style = if (set == null) style else style.copy(lineHeight = set.lineHeight, fontSize = set.fontSize.takeOrElse { style.fontSize }),
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = place
                        .then(set?.let { with(LocalDensity.current) { Modifier.padding(top = it.above.toDp(), bottom = it.below.toDp()) } } ?: Modifier)
                        .testTag("statusState")
                        .semantics {
                            liveRegion = LiveRegionMode.Polite
                            stateDescription = text
                        },
                )
            }
        }
    }
}

/** The shape of the pill's dot. It is hollow while something on this phone is kept back, when the pill still says connected. */
internal fun statusPillMark(kind: StatusPillKind, holdsBack: Boolean): TileDotMark = when (kind) {
    StatusPillKind.SWITCHES_UNREADABLE -> TileDotMark.DIAMOND
    StatusPillKind.CONNECTED -> if (holdsBack) TileDotMark.RING else TileDotMark.DISC
    StatusPillKind.SYNCING -> TileDotMark.DISC
    StatusPillKind.WAITING,
    StatusPillKind.CONNECTING,
    StatusPillKind.OFFLINE,
    StatusPillKind.NOT_PAIRED,
    StatusPillKind.REFUSED,
    StatusPillKind.AWAITING_MARK_CONFIRMATION,
    StatusPillKind.PAIRING_UNFINISHED,
    StatusPillKind.IMPORT_ATTENTION,
    StatusPillKind.IMPORT_REVIEW,
    StatusPillKind.UNAVAILABLE,
    -> TileDotMark.RING
}

@Composable
internal fun statusPillTextStyle(): TextStyle =
    MaterialTheme.typography.bodyMedium.merge(TextStyle(fontFeatureSettings = "tnum"))

private val STATUS_PILL_SIDE_PADDING = 13.dp
private val STATUS_PILL_DOT = 12.dp
private val STATUS_PILL_GAP = 7.dp
internal val STATUS_PILL_VERTICAL_PADDING = 6.dp

/** What the pill puts beside its words. */
internal val STATUS_PILL_AROUND_WORDS = STATUS_PILL_SIDE_PADDING * 2 + STATUS_PILL_DOT + STATUS_PILL_GAP

/** On one line this is the pill's own round end. */
private val TWO_LINE_SHAPE = RoundedCornerShape(22.dp)

/** Only `syncing` pulses; every other state is still. */
internal fun statusPillPulses(kind: StatusPillKind): Boolean = kind == StatusPillKind.SYNCING

@Composable
internal fun statusPulseAlpha(): Float {
    val infinite: InfiniteTransition = rememberInfiniteTransition(label = "statusPulse")
    val alpha by infinite.animateFloat(
        initialValue = 1f,
        targetValue = 0.35f,
        animationSpec = infiniteRepeatable(tween(900), RepeatMode.Reverse),
        label = "statusPulseAlpha",
    )
    return alpha
}
