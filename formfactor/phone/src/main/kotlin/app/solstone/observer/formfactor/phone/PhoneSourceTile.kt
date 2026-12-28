// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import app.solstone.core.i18n.phoneText

import androidx.compose.foundation.layout.width

import androidx.compose.foundation.layout.Spacer

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.CollectionItemInfo
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.collectionItemInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.focused
import androidx.compose.ui.semantics.requestFocus
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.solstone.core.model.ReasonCode
import app.solstone.core.model.SourceState
import app.solstone.observer.harness.SourceStatus
import app.solstone.observer.harness.SourceWish

/**
 * The deck tile — a real surface, not four lines of text on the ground.
 *
 * ⚠ **The previous tile had no container at all.** It was a bare `Column` with 12dp of
 * padding: no background, no shape, no border, no height. That is why the deck read as
 * loose text rather than as a grid, why rows had wildly different heights, and why
 * `import` and a source were visually indistinguishable. Every fix below is at that
 * cause rather than at the symptom.
 *
 * Composition matches the approved mock and the iOS tile it is a sibling of: the
 * source's glyph and its control share the top line, then the name in the brand face,
 * then the state (dot + word), then the state's own sub-line.
 *
 * Beside the journal every tile is as tall as its row ([PhoneTileRow]), so a row is one band
 * rather than differently-sized cards. On one side a tile keeps its own height.
 */
@Composable
fun PhoneSourceTile(
    status: SourceStatus,
    index: Int,
    count: Int,
    onOpen: () -> Unit,
    onToggle: (SourceWish) -> Unit,
    modifier: Modifier = Modifier,
    paired: Boolean = false,
    extraActions: List<CustomAccessibilityAction> = emptyList(),
) {
    val label = sourceLabel(status.sourceId)
    val unreadable = status.reason == ReasonCode.WISH_STORE_UNREADABLE
    val effectiveState = if (
        status.sourceId == "folders" &&
        status.reason !in setOf(ReasonCode.STORAGE_FULL, ReasonCode.WISH_STORE_UNREADABLE)
    ) {
        foldersTileState(LocalPhoneFolders.current.state)
    } else {
        status.state
    }
    val others = otherDevices(status.sourceId, effectiveState)
    val remote = others.firstOrNull()
    val now = LocalPhoneStatusNow.current.nowEpochMs()
    val stateCopy = if (remote == null) sourceStateCopy(effectiveState) else sharedHeading(others.size)
    val earnsSwitch = sourceEarnsSwitch(status.sourceId) &&
        !unreadable &&
        !(sharedKind(status.sourceId) && effectiveState == SourceState.READY_TO_SET_UP)
    val wishOn = status.wish == SourceWish.On
    val overrideLine = if (unreadable) {
        null
    } else {
        when (status.sourceId) {
            "obsidian" -> obsidianSourceSubLine(LocalPhoneObsidian.current.state)
            "screenshots" -> screenshotsSourceSubLine(LocalPhoneScreenshots.current.state, paired)
            "folders" -> if (status.reason == ReasonCode.STORAGE_FULL) null else foldersSourceSubLine(LocalPhoneFolders.current.state, paired)
            "calendar" -> if (status.reason == ReasonCode.PROVIDER_SILENT) calendarSourceSubLine(LocalPhoneCalendar.current.state) else null
            else -> null
        }
    }
    val subLine = overrideLine ?: sourceSubLine(status, paired)
    PhoneTileSurface(
        modifier = modifier
            .testTag("sourceTile-${status.sourceId}")
            .clearAndSetSemantics {
                // Section 5.5: the accessible NAME is the source's own label, and the
                // accessible VALUE is the state word alone, except when the source needs
                // attention or is paused for a reason the owner did not choose (today,
                // microphone silenced). Those two speak the drawn sub-line after the state
                // word, separated by ". ", so TalkBack reads why without altering the
                // visual layout. The drawn glyph, state word, and sub-line do not change;
                // name, role, collection item info, and custom actions do not change.
                //
                // This was one merged `stateDescription = "$label $stateCopy"` with no
                // name and no role. Three consequences, all real: a screen reader
                // announced "audio on" as an undifferentiated value with nothing
                // identifying it as a control; the label was duplicated INTO the value,
                // which is the "nothing added" half of 5.5; and because the tile
                // published no name and no text, no text selector could find it --
                // the release gate had to reach a source through `add more` instead of
                // off the deck.
                contentDescription = label
                stateDescription = if (remote != null) phoneText("android.source.statecopysubline", "statecopy" to stateCopy, "subline" to remote.rows.first().line(remote.label, now, spoken = true))
                    else if (overrideLine != null && effectiveState in setOf(SourceState.NEEDS_ATTENTION, SourceState.PAUSED)) phoneText("android.source.statecopysubline" , "statecopy" to (stateCopy), "subline" to (subLine))
                    else if (status.sourceId == "folders" && status.reason !in setOf(ReasonCode.STORAGE_FULL, ReasonCode.WISH_STORE_UNREADABLE)) stateCopy else sourceStateDescription(status, paired)
                role = Role.Button
                collectionItemInfo = CollectionItemInfo(index, count, 0, 1)
                customActions = buildList {
                    add(CustomAccessibilityAction(label) { onOpen(); true })
                    if (earnsSwitch) {
                        add(
                            CustomAccessibilityAction(if (wishOn) phoneText("android.push.off") else phoneText("android.push.on")) {
                                onToggle(if (wishOn) SourceWish.Off else SourceWish.On)
                                true
                            },
                        )
                    }
                    addAll(extraActions)
                }
            },
        onClick = onOpen,
        bodyTestTag = "sourceBody-${status.sourceId}",
    ) {
        // Glyph and control share the top line. The switch keeps its own 48dp target
        // at the tile's trailing edge; the previous layout dropped it onto a row of
        // its own *below* the body, which is most of why a source tile stood half
        // again as tall as the `import` tile beside it.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = tileGlyphLine(alone = if (earnsSwitch) 48.dp else 24.dp)),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Icon(
                painter = painterResource(sourceGlyph(status.sourceId)),
                contentDescription = null,
                // The glyph carries the state's warmth: brand ink while the source is
                // running, the error ink when it needs attention, quiet otherwise. The
                // approved mock does the same, and it means the tile reads on/off from
                // across the room before any word is read.
                tint = when (effectiveState) {
                    SourceState.ON -> MaterialTheme.colorScheme.onSurfaceVariant
                    SourceState.NEEDS_ATTENTION -> MaterialTheme.colorScheme.error
                    else -> shellSecondaryInk
                },
                modifier = Modifier.size(22.dp),
            )
            if (earnsSwitch) {
                Box(
                    Modifier
                        .minimumInteractiveComponentSize()
                        .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                        .semantics(mergeDescendants = true) {}
                        .testTag("sourceSwitch-${status.sourceId}"),
                    contentAlignment = Alignment.Center,
                ) {
                    Switch(
                        checked = wishOn,
                        onCheckedChange = { checked ->
                            onToggle(if (checked) SourceWish.On else SourceWish.Off)
                        },
                        colors = solstoneSwitchColors(),
                    )
                }
            }
        }
        // The source name never breaks inside itself or clips: when its word is wider than the
        // tile under the largest text and display size, it is set smaller (§ source-name layout).
        // Beside the journal it wraps between words first ([TileTextStep]).
        WholeWordText(
            text = label,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier
                .padding(top = 6.dp)
                .testTag("sourceLabel-${status.sourceId}"),
        )
        TileStateRow(
            gap = 6.dp,
            marker = { if (remote == null) PhoneTileDot(effectiveState) else SharedMarker() },
        ) { words ->
            // Keep short state phrases like "ready to set up" on one line on narrow split tiles
            // without crushing font size below legible bounds; longer strings still wrap whole words.
            WholeWordText(
                text = stateCopy,
                modifier = words,
                style = MaterialTheme.typography.bodyMedium,
                color = if (remote != null) shellSecondaryInk else if (effectiveState == SourceState.NEEDS_ATTENTION) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurface
                },
                preferSingleLineMinFactor = 0.85f,
            )
        }
        if (remote != null) SharedTileLine(remote, now) else if (subLine != null) {
            WholeWordText(
                text = subLine,
                style = MaterialTheme.typography.bodySmall,
                color = shellSecondaryInk,
                // A sub-line longer than a phone's tile shows its cut; the source's own page shows all of it.
                maxLines = tileLines(alone = tileDescriptionLines()),
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
    }
}

/**
 * The one tile container.
 *
 * `import` and `add more` use it too, so a destination tile and a source tile are the
 * same object with different contents — which is what § 2.1's parity rule (an even
 * grid that must not promote one thing over another) actually requires. ⛔ Do not add
 * a second tile surface for a new kind of tile; that is how two drawings of one object
 * drift, which is exactly what happened to the journal mark on iOS.
 */
@Composable
internal fun PhoneTileSurface(
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
    bodyTestTag: String? = null,
    dashed: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    val hairline = shellHairline
    val surface = shellSurface
    val place = LocalTilePlace.current
    val keys = remember { FocusRequester() }
    var keysHere by remember { mutableStateOf(false) }
    Column(
        // Most cards say everything themselves, which clears what being clickable says about the keys. Out
        // here it stays, and a screen reader follows the keys only to where that is said.
        Modifier
            .semantics {
                focused = keysHere
                requestFocus { keys.requestFocus(); true }
            }
            .then(modifier)
            .opensOnTheRight(place?.tile)
            .fillMaxWidth()
            .fillMaxHeight()
            .heightIn(
                min = if (dashed && place == null) ShellMetrics.utilTileMinHeight else ShellMetrics.tileMinHeight,
            )
            .then(
                if (dashed) {
                    Modifier.shellDashedSurface(hairline, ShellMetrics.tileRadius)
                } else {
                    Modifier.shellSurface(surface, hairline, ShellMetrics.tileShape)
                },
            )
            .focusRequester(keys)
            .onFocusChanged { keysHere = it.isFocused }
            .clickable(onClick = onClick)
            .padding(ShellMetrics.tilePadding)
            .then(if (bodyTestTag != null) Modifier.testTag(bodyTestTag) else Modifier)
            .asTallAsItsRow(place),
        // ⚠ A rhythm, not a height. `PhoneDeckSourceCheckTest` forbids any fixed
        // height in a tile so the tile always grows with the owner's text size, and an
        // arrangement satisfies that by construction rather than by review.
        verticalArrangement = Arrangement.spacedBy(2.dp),
        content = content,
    )
}
