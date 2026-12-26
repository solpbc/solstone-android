// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import android.content.res.Configuration
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.solstone.core.i18n.phoneText
import app.solstone.core.model.ReasonCode
import app.solstone.core.model.SourceState
import app.solstone.core.pl.CatalogDevice
import app.solstone.core.pl.CatalogDeviceSource
import app.solstone.core.pl.CatalogImporter
import app.solstone.core.pl.CatalogStagedReview
import app.solstone.core.pl.CatalogSync
import app.solstone.core.pl.CatalogWaiting
import app.solstone.core.pl.SourcesCatalog
import app.solstone.observer.harness.LoadState
import app.solstone.observer.harness.ObserverStatus
import app.solstone.observer.harness.SourceStatus
import app.solstone.observer.harness.SourceWish
import app.solstone.observer.harness.SourcesReadModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PhoneAddMoreAndQuietFoldTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun addMoreRendersFourSectionsFiltersBySynonymExcludesSelfAndFiresOneHopRoutes() {
        val openedSources = mutableListOf<String>()
        val openedJournalPaths = mutableListOf<String>()
        var openedImport = 0

        val catalog = sampleCatalog()
        composeRule.setContent {
            CompositionLocalProvider(
                LocalPhoneSourcesCatalog provides PhoneSourcesCatalogBinding(
                    state = PhoneCatalogUiState(PhoneCatalogStatus.LOADED, catalog),
                    selfClientIds = setOf("sha256:this-phone"),
                    journalOpenable = true,
                    onOpenJournalPath = { openedJournalPaths += it },
                ),
            ) {
                PhoneTheme(ThemeVariant.LIGHT_STANDARD) {
                    PhoneAddMorePane(
                        onOpenSource = { openedSources += it },
                        onOpenImport = { openedImport++ },
                        sources = listOf(
                            SourceStatus("audio", SourceWish.On, SourceState.ON, ReasonCode.NONE),
                            SourceStatus("location", SourceWish.Off, SourceState.OFF, ReasonCode.NONE),
                        ),
                    )
                }
            }
        }

        // Section 1 local sources (off before active).
        composeRule.onNodeWithTag("addMoreRow-location").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("addMoreRow-audio").performScrollTo().assertIsDisplayed()

        // Section 2 sync 1-hop route.
        composeRule.onNodeWithTag("addMoreSync-email").performScrollTo().assertIsDisplayed().performClick()
        assertEquals(listOf("/app/sources/email"), openedJournalPaths)

        // Section 3 native picker + importer 1-hop + browse all.
        composeRule.onNodeWithTag("addMoreImportPicker").performScrollTo().assertIsDisplayed().performClick()
        assertEquals(1, openedImport)
        composeRule.onNodeWithTag("addMoreImporter-day_one").performScrollTo().assertIsDisplayed().performClick()
        composeRule.onNodeWithTag("addMoreBrowseAllImporters").performScrollTo().assertIsDisplayed().performClick()
        assertEquals(
            listOf("/app/sources/email", "/app/import/#guide/day_one", "/app/sources/#add"),
            openedJournalPaths,
        )

        // Section 4 excludes self_cid (audio active only on this phone is absent) and is read-only.
        composeRule.onNodeWithTag("addMoreOtherDevice-audio").assertDoesNotExist()
        val terminalNode = composeRule.onNodeWithTag("addMoreOtherDevice-terminal")
            .performScrollTo()
            .assertIsDisplayed()
            .fetchSemanticsNode()
        assertNull(terminalNode.config.getOrNull(SemanticsActions.OnClick))
        assertNull(terminalNode.config.getOrNull(SemanticsProperties.ToggleableState))

        // Unified search matches family/synonym ("wordpress" -> old_blogs) across full catalog.
        composeRule.onNodeWithTag("addMoreSearchField")
            .performScrollTo()
            .performSemanticsAction(SemanticsActions.SetText) { it(AnnotatedString("wordpress")) }
        composeRule.onNodeWithTag("addMoreImporter-old_blogs").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("addMoreSync-email").assertDoesNotExist()
        composeRule.onNodeWithTag("addMoreSearchClear").performScrollTo().performClick()
        composeRule.onNodeWithTag("addMoreSync-email").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun addMoreOfflineFallbackKeepsLocalSourcesInstantAndExposesJournalFallbacks() {
        val openedPaths = mutableListOf<String>()
        var retries = 0
        composeRule.setContent {
            CompositionLocalProvider(
                LocalPhoneSourcesCatalog provides PhoneSourcesCatalogBinding(
                    state = PhoneCatalogUiState(PhoneCatalogStatus.OFFLINE, catalog = null),
                    journalOpenable = true,
                    onRefresh = { retries++ },
                    onOpenJournalPath = { openedPaths += it },
                ),
            ) {
                PhoneTheme(ThemeVariant.LIGHT_STANDARD) {
                    PhoneAddMorePane(
                        onOpenSource = {},
                        sources = listOf(SourceStatus("audio", SourceWish.Off, SourceState.OFF, ReasonCode.NONE)),
                    )
                }
            }
        }

        composeRule.onNodeWithTag("addMoreRow-audio").assertIsDisplayed()
        assertEquals(1, retries)
        composeRule.onNodeWithTag("addMoreImportPicker").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("addMoreRetryCatalog").performScrollTo().performClick()
        assertEquals(2, retries)
        composeRule.onNodeWithTag("addMoreFallbackSources").performScrollTo().performClick()
        composeRule.onNodeWithTag("addMoreFallbackImport").performScrollTo().performClick()
        assertEquals(listOf("/app/sources/", "/app/import/"), openedPaths)
    }

    @Test
    fun homeQuietFoldExpandsAndPromotesBackgroundFaultsOutOfFold() {
        val loadState = LoadState.Loaded(
            SourcesReadModel(
                observer = ObserverStatus(SourceState.ON, ReasonCode.NONE, paired = true),
                sources = listOf(
                    SourceStatus("audio", SourceWish.On, SourceState.ON, ReasonCode.NONE),
                    SourceStatus("camera", SourceWish.Off, SourceState.OFF, ReasonCode.NONE),
                    SourceStatus("screen", SourceWish.Off, SourceState.OFF, ReasonCode.NONE),
                    SourceStatus("location", SourceWish.On, SourceState.NEEDS_ATTENTION, ReasonCode.PERMISSION_REVOKED),
                    SourceStatus("calendar", SourceWish.On, SourceState.ON, ReasonCode.NONE),
                    SourceStatus("obsidian", SourceWish.On, SourceState.ON, ReasonCode.NONE),
                    SourceStatus("screenshots", SourceWish.On, SourceState.ON, ReasonCode.NONE),
                ),
            ),
        )
        composeRule.setContent {
            PhoneTheme(ThemeVariant.LIGHT_STANDARD) {
                PhoneObserverScreen(
                    loadState = loadState,
                    status = connectedStatus(),
                    onToggle = { _, _ -> },
                    onStartObserving = {},
                    onConfirmMark = {},
                    journalPaired = true,
                )
            }
        }

        // Faulty location promoted onto visible tile grid; healthy feeders tucked in collapsed fold.
        composeRule.onNodeWithTag("sourceTile-location").assertIsDisplayed()
        composeRule.onNodeWithTag("quietFoldToggle").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("quietRow-calendar").assertDoesNotExist()
        composeRule.onNodeWithTag("quietRow-location").assertDoesNotExist()

        // Expand fold -> healthy feeders appear; tapping one opens its detail pane.
        composeRule.onNodeWithTag("quietFoldToggle").performClick()
        composeRule.onNodeWithTag("quietRow-calendar").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("quietRow-obsidian").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("quietRow-screenshots").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("quietRow-location").assertDoesNotExist()
    }

    @Test
    fun homeImportTileJumpsToSingleRemoteStagedReviewAndStatusPaneListsIt() {
        val openedPaths = mutableListOf<String>()
        val review = CatalogStagedReview(
            id = "20261204_120000",
            source = "day_one",
            displayName = "Day One",
            fileName = "dayone.zip",
            days = 14L,
            thoughts = 6L,
            href = "/app/import/20261204_120000",
        )
        val catalog = sampleCatalog().copy(waiting = CatalogWaiting(stagedReviews = listOf(review)))
        composeRule.setContent {
            CompositionLocalProvider(
                LocalPhoneImport provides PhoneImportBinding(
                    state = PhoneImportPaneState(journalOpenable = true, offline = false),
                ),
                LocalPhoneSourcesCatalog provides PhoneSourcesCatalogBinding(
                    state = PhoneCatalogUiState(PhoneCatalogStatus.LOADED, catalog),
                    journalOpenable = true,
                    onOpenJournalPath = { openedPaths += it },
                ),
            ) {
                PhoneTheme(ThemeVariant.LIGHT_STANDARD) {
                    PhoneObserverScreen(
                        loadState = LoadState.Loaded(
                            SourcesReadModel(
                                observer = ObserverStatus(SourceState.ON, ReasonCode.NONE, paired = true),
                                sources = listOf(SourceStatus("audio", SourceWish.On, SourceState.ON, ReasonCode.NONE)),
                            ),
                        ),
                        status = connectedStatus().copy(importReviewCount = 1),
                        onToggle = { _, _ -> },
                        onStartObserving = {},
                        onConfirmMark = {},
                        journalPaired = true,
                    )
                }
            }
        }

        // Status pane reflects remote-only staged review with waitingRow-import.
        composeRule.onNodeWithTag("statusPill").performClick()
        composeRule.onNodeWithTag("waitingRow-import").assertIsDisplayed()
        Espresso.pressBack()
        composeRule.onNodeWithTag("statusPane").assertDoesNotExist()

        // Both status pill and home import tile carry the ready-to-review bullseye; tapping tile jumps directly.
        composeRule.onAllNodesWithTag("importMarker-ready_to_review", useUnmergedTree = true).assertCountEquals(2)
        composeRule.onNodeWithTag("importTile").performClick()
        assertEquals(listOf("/app/import/20261204_120000"), openedPaths)
    }

    @Test
    fun unpairedAddMoreHidesGlowAndLabelsGatedSourcesWhilePreservingActiveState() {
        composeRule.setContent {
            CompositionLocalProvider(
                LocalJournalConfirmed provides false,
                LocalPhoneSourcesCatalog provides PhoneSourcesCatalogBinding(
                    state = PhoneCatalogUiState(PhoneCatalogStatus.UNPAIRED, catalog = null),
                ),
            ) {
                PhoneTheme(ThemeVariant.LIGHT_STANDARD) {
                    PhoneAddMorePane(
                        onOpenSource = {},
                        sources = listOf(
                            SourceStatus("audio", SourceWish.Off, SourceState.READY_TO_SET_UP, ReasonCode.NONE),
                            SourceStatus("screenshots", SourceWish.Off, SourceState.READY_TO_SET_UP, ReasonCode.NONE),
                            SourceStatus("folders", SourceWish.Off, SourceState.READY_TO_SET_UP, ReasonCode.NONE),
                            SourceStatus("calendar", SourceWish.On, SourceState.ON, ReasonCode.NONE),
                        ),
                    )
                }
            }
        }

        composeRule.onNodeWithTag("addMoreRow-glow").assertDoesNotExist()
        composeRule.onNodeWithTag("addMoreRow-screenshots")
            .performScrollTo()
            .assertIsDisplayed()
            .assertTextContains(phoneText("android.addmore.needsjournal"), substring = true)
        composeRule.onNodeWithTag("addMoreRow-folders")
            .performScrollTo()
            .assertIsDisplayed()
            .assertTextContains(phoneText("android.addmore.needsjournal"), substring = true)
        composeRule.onNodeWithTag("addMoreRow-calendar")
            .performScrollTo()
            .assertIsDisplayed()
            .assertTextContains(sourceStateCopy(SourceState.ON), substring = true)
    }

    @Test
    fun addMoreAndStatusUseTabletLabelsAtSmallestWidth600DpAndPhoneBelow() {
        var widthDp by mutableIntStateOf(599)
        composeRule.setContent {
            val baseConfig = LocalConfiguration.current
            val overridden = Configuration(baseConfig).apply { smallestScreenWidthDp = widthDp }
            CompositionLocalProvider(
                LocalConfiguration provides overridden,
                LocalPhoneSourcesCatalog provides PhoneSourcesCatalogBinding(
                    state = PhoneCatalogUiState(PhoneCatalogStatus.LOADED, sampleCatalog()),
                ),
            ) {
                PhoneTheme(ThemeVariant.LIGHT_STANDARD) {
                    Column {
                        PhonePairedStatusContent(
                            model = connectedStatus(),
                            waiting = emptyList(),
                            onConfirmMark = {},
                            onOpenSource = {},
                            journalFacts = PhoneJournalFacts(version = "2.0", location = "straight to your journal"),
                        )
                        PhoneAddMorePane(
                            onOpenSource = {},
                            onOpenImport = {},
                            sources = listOf(
                                SourceStatus("audio", SourceWish.On, SourceState.ON, ReasonCode.NONE),
                            ),
                        )
                    }
                }
            }
        }
        // Phone boundary (599 dp): phone labels shown, tablet labels absent.
        composeRule.onNodeWithText(phoneText("android.status.how.phone.connects")).assertExists()
        composeRule.onNodeWithText(phoneText("android.status.how.tablet.connects")).assertDoesNotExist()
        composeRule.onNodeWithText(phoneText("android.addmore.section.this.phone")).assertExists()
        composeRule.onNodeWithText(phoneText("android.addmore.section.this.tablet")).assertDoesNotExist()
        composeRule.onNodeWithTag("addMoreImportPicker")
            .performScrollTo()
            .assertTextContains(phoneText("android.addmore.import.from.phone.sub"), substring = true)

        // Tablet boundary (600 dp): tablet labels shown, phone labels absent.
        composeRule.runOnIdle { widthDp = 600 }
        composeRule.waitForIdle()
        composeRule.onNodeWithText(phoneText("android.status.how.tablet.connects")).assertExists()
        composeRule.onNodeWithText(phoneText("android.status.how.phone.connects")).assertDoesNotExist()
        composeRule.onNodeWithText(phoneText("android.addmore.section.this.tablet")).assertExists()
        composeRule.onNodeWithText(phoneText("android.addmore.section.this.phone")).assertDoesNotExist()
        composeRule.onNodeWithTag("addMoreImportPicker")
            .performScrollTo()
            .assertTextContains(phoneText("android.addmore.import.from.tablet.sub"), substring = true)
    }

    private fun connectedStatus() = PhoneStatusModel(
        paired = true,
        online = true,
        pendingCount = 0,
        hasContentPending = false,
        awaitingMarkConfirmation = false,
        recoveryCompleted = true,
        audioAwaitingCustody = false,
    )

    private fun sampleCatalog() = SourcesCatalog(
        version = 1,
        syncs = listOf(
            CatalogSync("email", "email", "Gmail or IMAP", "mail", "connected", "connected", "/app/sources/email", listOf("gmail")),
            CatalogSync("granola", "Granola", "meeting notes", "file-text", "available", "available", "/app/sources/granola", listOf("meetings")),
        ),
        importers = listOf(
            CatalogImporter("day_one", "Day One", "journal entries", "book", "one-time import", listOf("popular"), listOf("diary"), emptyList(), popular = true, heavyDesktop = false, hasGuide = true, accept = ".zip", href = "/app/import/#guide/day_one"),
            CatalogImporter("old_blogs", "old blogs", "past blog exports", "rss", "one-time import", listOf("blogs"), listOf("blog"), listOf("WordPress", "Blogger"), popular = false, heavyDesktop = false, hasGuide = true, accept = ".xml,.zip", href = "/app/import/#guide/old_blogs"),
        ),
        devices = listOf(
            CatalogDevice("sha256:this-phone", "Pixel", "android", "phone", activeSources = listOf("audio")),
            CatalogDevice("sha256:other-mac", "MacBook Pro", "macos", "mac", activeSources = listOf("terminal")),
        ),
        deviceSources = listOf(
            CatalogDeviceSource("audio", "audio", "ambient voice", "mic", listOf("android", "macos"), "all apps", activeOn = listOf("sha256:this-phone")),
            CatalogDeviceSource("terminal", "terminal", "command-line sessions", "terminal", listOf("macos", "linux", "windows"), "mac, windows, linux", activeOn = listOf("sha256:other-mac")),
        ),
    )
}
