// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.DarkMode
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.then
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.solstone.core.model.ReasonCode
import app.solstone.core.model.SourceState
import app.solstone.core.pl.TilePin
import app.solstone.core.pl.TilePinIcon
import app.solstone.core.pl.TilePinOrigin
import app.solstone.core.pl.TilesAvailability
import app.solstone.observer.harness.LoadState
import app.solstone.observer.harness.ObserverStatus
import app.solstone.observer.harness.SourceStatus
import app.solstone.observer.harness.SourceWish
import app.solstone.observer.harness.SourcesReadModel
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Pinned tiles on `home`: on, offline and dark, with the card menu and a drag in progress, at
 * phone and tablet sizes in light and dark. All data is synthetic.
 */
@RunWith(AndroidJUnit4::class)
class PhoneHomeTilesScreenshotTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val talk = "tl_0000000000000000000000a1"
    private val gib = "tl_0000000000000000000000b2"
    private val mines = "tl_0000000000000000000000c3"
    private val iconCid = "bafkreisyntheticiconaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
    private val manifest = "bafyreisyntheticmanifestaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"

    private val pins = listOf(
        TilePin(
            tileId = talk,
            manifestCid = manifest,
            name = "who i talked with this month",
            icons = listOf(TilePinIcon(iconCid, "image/png", "192x192")),
            origin = TilePinOrigin.Agent("Claude"),
            pinnedAtMs = 100,
        ),
        TilePin(
            tileId = gib,
            manifestCid = manifest,
            name = "gib the cat",
            themeColor = "#F2C14E",
            backgroundColor = "#1F3A5F",
            origin = TilePinOrigin.OwnerFile,
            pinnedAtMs = 200,
        ),
        TilePin(
            tileId = mines,
            manifestCid = manifest,
            name = "minesweeper",
            themeColor = "#777777",
            backgroundColor = "#888888",
            origin = TilePinOrigin.Record("at://did:plc:example/app.tile/1", "alice.example.com"),
            pinnedAtMs = 300,
        ),
    )

    private val sources = LoadState.Loaded(
        SourcesReadModel(
            observer = ObserverStatus(SourceState.ON, ReasonCode.NONE, paired = true),
            sources = listOf(
                SourceStatus("audio", SourceWish.On, SourceState.ON, ReasonCode.NONE),
                SourceStatus("camera", SourceWish.Off, SourceState.OFF, ReasonCode.NONE),
                SourceStatus("screen", SourceWish.Off, SourceState.OFF, ReasonCode.NONE),
                SourceStatus("location", SourceWish.On, SourceState.ON, ReasonCode.NONE),
            ),
        ),
    )

    private val connected = PhoneStatusModel(
        paired = true,
        online = true,
        pendingCount = 0,
        hasContentPending = false,
        awaitingMarkConfirmation = false,
        recoveryCompleted = true,
        audioAwaitingCustody = false,
    )

    private fun syntheticIcon(): ByteArray {
        val bitmap = Bitmap.createBitmap(192, 192, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(android.graphics.Color.parseColor("#2E6B5E"))
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = android.graphics.Color.parseColor("#F4E9D8") }
        canvas.drawCircle(70f, 80f, 34f, paint)
        paint.color = android.graphics.Color.parseColor("#E8913A")
        canvas.drawCircle(122f, 112f, 34f, paint)
        return ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
    }

    @Test
    fun captureHomeTilesLightAndDark() {
        val dir = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")
            ?.let(::File)
            ?: InstrumentationRegistry.getInstrumentation().targetContext.getExternalFilesDir(null)!!
        dir.mkdirs()
        val icons = mapOf(iconCid to syntheticIcon())
        val on = PhoneTilesUiState(pairing = "fp", availability = TilesAvailability.On("r1"), pins = pins, icons = icons)
        val savedOrders = mutableListOf<List<String>>()

        var currentDark by mutableStateOf(false)
        var currentSize by mutableStateOf<DpSize?>(null)
        var currentTiles by mutableStateOf(PhoneTilesBinding())
        var shotKey by mutableStateOf(0)
        var shot by mutableStateOf<@Composable () -> Unit>({})

        composeRule.setContent {
            val size = currentSize
            val override = if (size == null) {
                DeviceConfigurationOverride.DarkMode(currentDark)
            } else {
                DeviceConfigurationOverride.DarkMode(currentDark) then DeviceConfigurationOverride.ForcedSize(size)
            }
            DeviceConfigurationOverride(override) {
                val variant = if (currentDark) ThemeVariant.DARK_STANDARD else ThemeVariant.LIGHT_STANDARD
                CompositionLocalProvider(LocalPhoneTiles provides currentTiles) {
                    PhoneTheme(variant) {
                        Box(
                            Modifier
                                .fillMaxSize()
                                .testTag("homeTilesShot")
                                .background(MaterialTheme.colorScheme.background),
                        ) {
                            androidx.compose.runtime.key(shotKey) { shot() }
                        }
                    }
                }
            }
        }

        fun binding(state: PhoneTilesUiState, offline: Boolean = false) = PhoneTilesBinding(
            state = state,
            journalOffline = offline,
            onSaveOrder = { savedOrders += it },
        )

        fun show(dark: Boolean, tablet: Boolean, tiles: PhoneTilesBinding, status: PhoneStatusModel = connected) {
            composeRule.runOnIdle {
                currentDark = dark
                currentSize = if (tablet) DpSize(900.dp, 1180.dp) else null
                currentTiles = tiles
                shotKey++
                shot = {
                    PhoneObserverScreen(
                        loadState = sources,
                        status = status,
                        onToggle = { _, _ -> },
                        onStartObserving = {},
                        onConfirmMark = {},
                        journalPaired = true,
                        captureWidthDp = if (tablet) null else 412,
                    )
                }
            }
            composeRule.waitForIdle()
        }

        fun save(name: String) {
            val image = composeRule.onNodeWithTag("homeTilesShot").captureToImage()
            FileOutputStream(File(dir, name)).use { image.asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it) }
        }

        /** The whole screen, so a menu's popup window is in the picture. */
        fun saveScreen(name: String) {
            val bitmap = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
            FileOutputStream(File(dir, name)).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }

        val tileCards = SemanticsMatcher("a tile card") { node ->
            SemanticsProperties.TestTag in node.config && node.config[SemanticsProperties.TestTag].startsWith("tileCard-")
        }

        listOf(false to "light", true to "dark").forEach { (isDark, suffix) ->
            listOf(false to "phone", true to "tablet").forEach { (tablet, form) ->
                // On: sources, then three pins in pin order, then import and add more.
                show(isDark, tablet, binding(on))
                composeRule.onAllNodes(tileCards).assertCountEquals(3)
                save("home-tiles-$form-on-$suffix.png")

                // Offline: the cards stay and go quieter.
                show(isDark, tablet, binding(on, offline = true), connected.copy(online = false))
                composeRule.onAllNodes(tileCards).assertCountEquals(3)
                save("home-tiles-$form-offline-$suffix.png")

                // Dark: the journal doesn't advertise tiles. Nothing stored is drawn.
                show(isDark, tablet, binding(on.copy(availability = TilesAvailability.Off)))
                composeRule.onAllNodes(tileCards).assertCountEquals(0)
                composeRule.onAllNodesWithTag("cardMenu-${HomeCardKey.source("audio")}").assertCountEquals(0)
                save("home-tiles-$form-dark-$suffix.png")
            }

            // The card menu: a long press with no movement.
            show(isDark, tablet = false, tiles = binding(on))
            composeRule.onNodeWithTag("tileCard-$talk").performTouchInput { longClick() }
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("cardMenuUnpin-${HomeCardKey.tile(talk)}").fetchSemanticsNode()
            saveScreen("home-tiles-phone-menu-$suffix.png")

            // A drag in progress: the card lifts and the slot it will land in is dashed.
            show(isDark, tablet = false, tiles = binding(on))
            composeRule.onNodeWithTag("tileCard-$gib").performTouchInput {
                down(center)
                advanceEventTime(viewConfiguration.longPressTimeoutMillis + 200)
                repeat(12) { moveBy(Offset(-36f, -36f)) }
            }
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("dropSlot").fetchSemanticsNode()
            save("home-tiles-phone-drag-$suffix.png")
            composeRule.onNodeWithTag("tileCard-$gib").performTouchInput { up() }
            composeRule.waitForIdle()
            // The move is spoken through a polite live region.
            val spokenMove = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite) and
                SemanticsMatcher.keyIsDefined(SemanticsProperties.ContentDescription)
            composeRule.onAllNodes(spokenMove).assertCountEquals(1)
        }
        // Each drag landed somewhere new and was saved as this device's order.
        assertEquals(2, savedOrders.size)
        assertTrue(savedOrders.all { order -> order.count { HomeCardKey.isTile(it) } == 3 })
    }
}
