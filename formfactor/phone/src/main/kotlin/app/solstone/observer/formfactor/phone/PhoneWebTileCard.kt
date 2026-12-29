// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.CollectionItemInfo
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.collectionItemInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.solstone.core.i18n.phoneText
import app.solstone.core.pl.TilePin
import app.solstone.core.pl.TilePinOrigin
import app.solstone.core.pl.TilePins
import app.solstone.core.pl.TilesApi

/** The chip's size. The tiles client picks an icon at least twice this, in pixels. */
const val TILE_CHIP_DP = 34

/** The card's origin line, or null when the journal sent an origin this app does not know. */
fun tileOriginLine(origin: TilePinOrigin): String? = when (origin) {
    is TilePinOrigin.Agent -> phoneText("android.deck.tile.origin.agent", "agent" to origin.label)
    TilePinOrigin.OwnerFile -> phoneText("android.deck.tile.origin.file")
    is TilePinOrigin.Record -> origin.handleHint
        ?.let { phoneText("android.deck.tile.origin.record", "handle" to it) }
        ?: phoneText("android.deck.tile.origin.record.nohandle")
    TilePinOrigin.Other -> null
}

/** The card's sub-line: the origin, or `opens when connected` while the journal can't be reached. */
internal fun tileSubLine(pin: TilePin, offline: Boolean): String? =
    if (offline) phoneText("android.deck.tile.offline") else tileOriginLine(pin.origin)

/**
 * Decodes an icon with the platform decoder, refusing anything over the byte or pixel cap.
 * Null means the card draws the letter chip instead.
 */
internal fun decodeTileIcon(bytes: ByteArray?, targetPx: Int): ImageBitmap? {
    if (bytes == null || bytes.isEmpty() || bytes.size > TilesApi.MAX_ICON_BYTES) return null
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    val w = bounds.outWidth
    val h = bounds.outHeight
    if (w <= 0 || h <= 0 || w > TilesApi.MAX_ICON_PX || h > TilesApi.MAX_ICON_PX) return null
    var sample = 1
    while (minOf(w, h) / (sample * 2) >= targetPx) sample *= 2
    val options = BitmapFactory.Options().apply { inSampleSize = sample }
    return runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)?.asImageBitmap() }.getOrNull()
}

private val chipShape = RoundedCornerShape(9.dp)

/** Greyscale the way a CSS `grayscale(1)` filter does: weights on the encoded channels, not linear light. */
private fun Color.grey(): Color {
    val l = 0.2126f * red + 0.7152f * green + 0.0722f * blue
    return copy(red = l, green = l, blue = l)
}

/** The glyph chip: the package's raster icon, else its first letter on its own colours, else neutral. */
@Composable
internal fun TileChip(pin: TilePin, iconBytes: ByteArray?, offline: Boolean, modifier: Modifier = Modifier) {
    val density = androidx.compose.ui.platform.LocalDensity.current
    val targetPx = with(density) { (TILE_CHIP_DP * 2).dp.roundToPx() }
    val bitmap = remember(iconBytes, targetPx) { decodeTileIcon(iconBytes, targetPx) }
    val chip = modifier
        .size(TILE_CHIP_DP.dp)
        .clip(chipShape)
        .clearAndSetSemantics { }
    if (bitmap != null) {
        val grey = remember { ColorFilter.colorMatrix(ColorMatrix().apply { setToSaturation(0f) }) }
        Image(
            bitmap = bitmap,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            colorFilter = if (offline) grey else null,
            modifier = chip.alpha(if (offline) 0.55f else 1f).testTag("tileChipIcon-${pin.tileId}"),
        )
        return
    }
    val colors = TilePins.letterChipColors(pin)
    val onSurface = MaterialTheme.colorScheme.onSurface
    var ground = colors?.first?.let { Color(it) } ?: onSurface.copy(alpha = 0.06f)
    var ink = colors?.second?.let { Color(it) } ?: onSurface
    if (offline && colors != null) {
        ground = ground.grey()
        ink = ink.grey()
    }
    Box(
        chip
            .alpha(if (offline) 0.55f else 1f)
            .background(ground, chipShape)
            .then(if (colors == null) Modifier.border(1.dp, shellHairline, chipShape) else Modifier)
            .testTag(if (colors == null) "tileChipNeutral-${pin.tileId}" else "tileChipLetter-${pin.tileId}"),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = TilePins.chipLetter(pin),
            color = ink,
            fontFamily = ComfortaaBold,
            fontSize = 17.sp,
            maxLines = 1,
        )
    }
}

/**
 * A pinned tile on `home`.
 *
 * The same surface as a source card ([PhoneTileSurface]). The chip sits where a source has its
 * glyph and the open mark where a source has its switch, so a tile never looks like something you
 * turn on. No preview and no journal data: the title, where it came from, and nothing else.
 */
@Composable
internal fun PhoneWebTileCard(
    pin: TilePin,
    iconBytes: ByteArray?,
    offline: Boolean,
    index: Int,
    count: Int,
    onOpen: () -> Unit,
    actions: List<CustomAccessibilityAction>,
    modifier: Modifier = Modifier,
) {
    val title = pin.title
    val subLine = tileSubLine(pin, offline)
    val kind = phoneText("android.deck.tile.a11y.kind")
    val spokenState = subLine?.let {
        phoneText("android.source.statecopysubline", "statecopy" to kind, "subline" to it)
    } ?: kind
    PhoneTileSurface(
        modifier = modifier
            .testTag("tileCard-${pin.tileId}")
            .clearAndSetSemantics {
                // The whole title is spoken even when the drawn one is cut; then `tile`, then where
                // it came from (or that it opens once the journal is connected).
                contentDescription = title
                stateDescription = spokenState
                role = Role.Button
                collectionItemInfo = CollectionItemInfo(index, count, 0, 1)
                onClick { onOpen(); true }
                customActions = actions
            },
        onClick = onOpen,
        bodyTestTag = "tileBody-${pin.tileId}",
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = tileGlyphLine(alone = TILE_CHIP_DP.dp)),
            verticalAlignment = if (LocalTilePlace.current != null) Alignment.CenterVertically else Alignment.Top,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            TileChip(pin = pin, iconBytes = iconBytes, offline = offline)
            Icon(
                painter = painterResource(R.drawable.phone_tile_open),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurface.copy(alpha = if (offline) 0.2f else 0.45f),
                modifier = Modifier
                    .padding(top = 2.dp, end = 2.dp)
                    .size(22.dp),
            )
        }
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium.withRoomForMarks(title),
            color = if (offline) shellSecondaryInk else MaterialTheme.colorScheme.onSurface,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .padding(top = 6.dp)
                .testTag("tileTitle-${pin.tileId}"),
        )
        if (subLine != null) {
            WholeWordText(
                text = subLine,
                style = MaterialTheme.typography.bodySmall,
                color = shellSecondaryInk,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.testTag("tileSubLine-${pin.tileId}"),
            )
        }
    }
}
