// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.test.DarkMode
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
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
import java.io.File
import java.io.FileOutputStream
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PhoneIntakeScaleP3cScreenshotTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun captureIntakeScaleLightAndDarkScreenshots() {
        val now = 1_796_400_000_000L
        val clock = PhoneStatusNow { now }
        val dir = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")
            ?.let(::File)
            ?: InstrumentationRegistry.getInstrumentation().targetContext.getExternalFilesDir(null)!!
        dir.mkdirs()

        val smallActiveSources = LoadState.Loaded(
            SourcesReadModel(
                observer = ObserverStatus(SourceState.ON, ReasonCode.NONE, paired = true),
                sources = listOf(
                    SourceStatus("audio", SourceWish.On, SourceState.ON, ReasonCode.NONE),
                    SourceStatus("camera", SourceWish.Off, SourceState.OFF, ReasonCode.NONE),
                    SourceStatus("screen", SourceWish.Off, SourceState.OFF, ReasonCode.NONE),
                    SourceStatus("location", SourceWish.On, SourceState.ON, ReasonCode.NONE),
                    SourceStatus("calendar", SourceWish.Off, SourceState.READY_TO_SET_UP, ReasonCode.NONE),
                    SourceStatus("obsidian", SourceWish.Off, SourceState.READY_TO_SET_UP, ReasonCode.NONE),
                ),
            ),
        )

        val quietFoldSources = LoadState.Loaded(
            SourcesReadModel(
                observer = ObserverStatus(SourceState.ON, ReasonCode.NONE, paired = true),
                sources = listOf(
                    SourceStatus("audio", SourceWish.On, SourceState.ON, ReasonCode.NONE),
                    SourceStatus("camera", SourceWish.Off, SourceState.OFF, ReasonCode.NONE),
                    SourceStatus("screen", SourceWish.Off, SourceState.OFF, ReasonCode.NONE),
                    SourceStatus("location", SourceWish.On, SourceState.ON, ReasonCode.NONE),
                    SourceStatus("calendar", SourceWish.On, SourceState.ON, ReasonCode.NONE),
                    SourceStatus("obsidian", SourceWish.On, SourceState.ON, ReasonCode.NONE),
                    SourceStatus("screenshots", SourceWish.On, SourceState.ON, ReasonCode.NONE),
                ),
            ),
        )

        val faultPromotedSources = LoadState.Loaded(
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

        val intakeReadings = PhoneIntakeSnapshot(
            bySource = mapOf(
                "location" to PhoneIntakeReading(total = 12L, startedAt = now - 86_400_000L, lastAt = now - 5 * 60_000L),
                "calendar" to PhoneIntakeReading(total = 28L, startedAt = now - 86_400_000L, lastAt = now - 22 * 60_000L),
                "obsidian" to PhoneIntakeReading(total = 140L, startedAt = now - 86_400_000L, lastAt = now - 45 * 60_000L),
                "screenshots" to PhoneIntakeReading(total = 19L, startedAt = now - 86_400_000L, lastAt = now - 90 * 60_000L),
            ),
        )

        val fullCatalog = SourcesCatalog(
            version = 1,
            waiting = CatalogWaiting(
                repairsCount = 1,
                stagedReviews = listOf(
                    CatalogStagedReview(
                        id = "20261204_120000",
                        source = "day_one",
                        displayName = "Day One",
                        fileName = "dayone-export.zip",
                        days = 42L,
                        thoughts = 18L,
                        href = "/app/import/20261204_120000",
                    ),
                ),
                activeUploadsCount = 0,
            ),
            syncs = listOf(
                CatalogSync("email", "email", "Gmail or IMAP", "mail", "attention", "needs sign-in", "/app/sources/email", listOf("gmail", "imap")),
                CatalogSync("granola", "Granola", "meeting notes and transcripts", "file-text", "connected", "connected", "/app/sources/granola", listOf("meetings")),
                CatalogSync("plaud", "Plaud", "voice recordings and summaries", "mic", "available", "available", "/app/sources/plaud", listOf("recorder")),
            ),
            importers = listOf(
                CatalogImporter("day_one", "Day One", "past journal entries", "book", "one-time import", listOf("popular"), listOf("diary"), emptyList(), popular = true, heavyDesktop = false, hasGuide = true, accept = ".zip", href = "/app/import/#guide/day_one"),
                CatalogImporter("chatgpt", "ChatGPT", "past AI conversations", "sparkles", "one-time import", listOf("popular"), listOf("openai", "ai"), emptyList(), popular = true, heavyDesktop = false, hasGuide = true, accept = ".zip", href = "/app/import/#guide/chatgpt"),
                CatalogImporter("old_blogs", "old blogs", "past blog exports", "rss", "one-time import", listOf("blogs"), listOf("blog"), listOf("WordPress", "Blogger", "Tumblr"), popular = true, heavyDesktop = false, hasGuide = true, accept = ".xml,.zip", href = "/app/import/#guide/old_blogs"),
                CatalogImporter("apple_health", "Apple Health", "workouts, sleep, and body records", "heart-pulse", "one-time import", listOf("fitness"), listOf("health"), emptyList(), popular = false, heavyDesktop = true, hasGuide = true, accept = ".zip", href = "/app/import/#guide/apple_health"),
            ),
            devices = listOf(
                CatalogDevice("sha256:this-phone", "Pixel 9", "android", "phone", activeSources = listOf("audio", "location")),
                CatalogDevice("sha256:mac-studio", "MacBook Pro", "macos", "mac", activeSources = listOf("terminal", "obsidian")),
            ),
            deviceSources = listOf(
                CatalogDeviceSource("audio", "audio", "ambient voice", "mic", listOf("android", "ios", "macos"), "all apps", activeOn = listOf("sha256:this-phone")),
                CatalogDeviceSource("obsidian", "Obsidian", "markdown vaults", "book-open", listOf("android", "macos"), "all apps", activeOn = listOf("sha256:mac-studio")),
                CatalogDeviceSource("terminal", "terminal", "command-line sessions", "terminal", listOf("macos", "linux", "windows"), "mac, windows, linux", activeOn = listOf("sha256:mac-studio")),
                CatalogDeviceSource("safari", "Safari", "browsing history", "globe", listOf("ios", "ipados"), "iphone, ipad", activeOn = emptyList()),
            ),
        )

        val connectedStatus = PhoneStatusModel(
            paired = true,
            online = true,
            pendingCount = 0,
            hasContentPending = false,
            awaitingMarkConfirmation = false,
            recoveryCompleted = true,
            audioAwaitingCustody = false,
        )

        var currentDark by mutableStateOf(false)
        var currentImports by mutableStateOf(PhoneImportPaneState(journalOpenable = true))
        var currentCatalog by mutableStateOf(PhoneSourcesCatalogBinding())
        var shotKey by mutableStateOf(0)
        var shot by mutableStateOf<@Composable () -> Unit>({})

        composeRule.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.DarkMode(currentDark)) {
                val variant = if (currentDark) ThemeVariant.DARK_STANDARD else ThemeVariant.LIGHT_STANDARD
                CompositionLocalProvider(
                    LocalPhoneStatusNow provides clock,
                    LocalPhoneIntake provides intakeReadings,
                    LocalPhoneImport provides PhoneImportBinding(state = currentImports),
                    LocalPhoneSourcesCatalog provides currentCatalog,
                ) {
                    PhoneTheme(variant) {
                        Box(
                            Modifier
                                .testTag("p3cShot")
                                .background(MaterialTheme.colorScheme.background),
                        ) {
                            androidx.compose.runtime.key(shotKey) {
                                shot()
                            }
                        }
                    }
                }
            }
        }

        fun capture(
            name: String,
            dark: Boolean,
            imports: PhoneImportPaneState = PhoneImportPaneState(journalOpenable = true),
            catalog: PhoneSourcesCatalogBinding = PhoneSourcesCatalogBinding(journalOpenable = true),
            afterRender: () -> Unit = {},
            content: @Composable () -> Unit,
        ) {
            composeRule.runOnIdle {
                currentDark = dark
                currentImports = imports
                currentCatalog = catalog
                shotKey++
                shot = content
            }
            composeRule.waitForIdle()
            afterRender()
            composeRule.waitForIdle()
            val image = composeRule.onNodeWithTag("p3cShot").captureToImage()
            FileOutputStream(File(dir, name)).use { out ->
                image.asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, out)
            }
        }

        val loadedBinding = PhoneSourcesCatalogBinding(
            state = PhoneCatalogUiState(PhoneCatalogStatus.LOADED, fullCatalog),
            selfClientIds = setOf("sha256:this-phone"),
            journalOpenable = true,
        )
        val offlineBinding = PhoneSourcesCatalogBinding(
            state = PhoneCatalogUiState(PhoneCatalogStatus.OFFLINE, catalog = null),
            selfClientIds = setOf("sha256:this-phone"),
            journalOpenable = true,
        )

        listOf(false to "light", true to "dark").forEach { (isDark, suffix) ->
            // 1. Home deck <= 4 active (no fold).
            capture("p3c-home-small-$suffix.png", isDark) {
                Box(Modifier.width(412.dp).height(860.dp)) {
                    PhoneObserverScreen(
                        loadState = smallActiveSources,
                        status = connectedStatus,
                        onToggle = { _, _ -> },
                        onStartObserving = {},
                        onConfirmMark = {},
                        journalPaired = true,
                        captureWidthDp = 412,
                    )
                }
            }

            // 2. Home deck >= 5 active with running quietly collapsed.
            capture("p3c-home-quiet-collapsed-$suffix.png", isDark) {
                Box(Modifier.width(412.dp).height(860.dp)) {
                    PhoneObserverScreen(
                        loadState = quietFoldSources,
                        status = connectedStatus,
                        onToggle = { _, _ -> },
                        onStartObserving = {},
                        onConfirmMark = {},
                        journalPaired = true,
                        captureWidthDp = 412,
                    )
                }
            }

            // 3. Home deck >= 5 active with running quietly expanded (scrolled so all rows clear the journal pill).
            capture(
                name = "p3c-home-quiet-expanded-$suffix.png",
                dark = isDark,
                afterRender = {
                    composeRule.onNodeWithTag("quietFoldToggle").performScrollTo().performClick()
                    composeRule.onNodeWithTag("quietRow-screenshots").performScrollTo()
                },
            ) {
                Box(Modifier.width(412.dp).height(860.dp)) {
                    PhoneObserverScreen(
                        loadState = quietFoldSources,
                        status = connectedStatus,
                        onToggle = { _, _ -> },
                        onStartObserving = {},
                        onConfirmMark = {},
                        journalPaired = true,
                        captureWidthDp = 412,
                    )
                }
            }

            // 4. Home deck with background fault promoted out of running quietly.
            capture("p3c-home-fault-promoted-$suffix.png", isDark) {
                Box(Modifier.width(412.dp).height(860.dp)) {
                    PhoneObserverScreen(
                        loadState = faultPromotedSources,
                        status = connectedStatus,
                        onToggle = { _, _ -> },
                        onStartObserving = {},
                        onConfirmMark = {},
                        journalPaired = true,
                        captureWidthDp = 412,
                    )
                }
            }

            // 5a. Home deck with live catalog staged review on import tile + pill.
            capture(
                name = "p3c-home-staged-review-$suffix.png",
                dark = isDark,
                catalog = loadedBinding,
            ) {
                Box(Modifier.width(412.dp).height(860.dp)) {
                    PhoneObserverScreen(
                        loadState = smallActiveSources,
                        status = connectedStatus.copy(importReviewCount = 1),
                        onToggle = { _, _ -> },
                        onStartObserving = {},
                        onConfirmMark = {},
                        journalPaired = true,
                        captureWidthDp = 412,
                    )
                }
            }

            // 5b. PhoneImportPane surfacing staged reviews at top.
            capture(
                name = "p3c-import-pane-staged-$suffix.png",
                dark = isDark,
                catalog = loadedBinding,
            ) {
                Box(Modifier.width(412.dp).height(860.dp)) {
                    PhoneObserverScreen(
                        loadState = smallActiveSources,
                        status = connectedStatus.copy(importReviewCount = 1),
                        onToggle = { _, _ -> },
                        onStartObserving = {},
                        onConfirmMark = {},
                        journalPaired = true,
                        initial = PhoneRouteStack.Empty.showInDetail(PhoneRoute.Import),
                        captureWidthDp = 412,
                    )
                }
            }

            // 6a. Universal + add more populated (top: search + Section 1 + Section 2).
            capture(
                name = "p3c-addmore-populated-$suffix.png",
                dark = isDark,
                catalog = loadedBinding,
            ) {
                Box(Modifier.width(412.dp).height(860.dp)) {
                    PhoneObserverScreen(
                        loadState = smallActiveSources,
                        status = connectedStatus,
                        onToggle = { _, _ -> },
                        onStartObserving = {},
                        onConfirmMark = {},
                        journalPaired = true,
                        initial = PhoneRouteStack.Empty.showInDetail(PhoneRoute.AddMore),
                        captureWidthDp = 412,
                    )
                }
            }

            // 6b. Universal + add more scrolled to Section 2 (connect to your journal syncs + status markers).
            capture(
                name = "p3c-addmore-syncs-$suffix.png",
                dark = isDark,
                catalog = loadedBinding,
                afterRender = {
                    composeRule.onNodeWithTag("addMoreImportPicker").performScrollTo()
                },
            ) {
                Box(Modifier.width(412.dp).height(860.dp)) {
                    PhoneObserverScreen(
                        loadState = smallActiveSources,
                        status = connectedStatus,
                        onToggle = { _, _ -> },
                        onStartObserving = {},
                        onConfirmMark = {},
                        journalPaired = true,
                        initial = PhoneRouteStack.Empty.showInDetail(PhoneRoute.AddMore),
                        captureWidthDp = 412,
                    )
                }
            }

            // 6c. Universal + add more scrolled to Sections 3 & 4 (self_cid excluded, read-only other devices).
            capture(
                name = "p3c-addmore-lower-$suffix.png",
                dark = isDark,
                catalog = loadedBinding,
                afterRender = {
                    composeRule.onNodeWithTag("addMoreOtherDevice-safari").performScrollTo()
                },
            ) {
                Box(Modifier.width(412.dp).height(860.dp)) {
                    PhoneObserverScreen(
                        loadState = smallActiveSources,
                        status = connectedStatus,
                        onToggle = { _, _ -> },
                        onStartObserving = {},
                        onConfirmMark = {},
                        journalPaired = true,
                        initial = PhoneRouteStack.Empty.showInDetail(PhoneRoute.AddMore),
                        captureWidthDp = 412,
                    )
                }
            }

            // 7. Universal + add more search synonym match ("wordpress" -> old blogs).
            capture(
                name = "p3c-addmore-search-$suffix.png",
                dark = isDark,
                catalog = loadedBinding,
                afterRender = {
                    composeRule.onNodeWithTag("addMoreSearchField")
                        .performSemanticsAction(SemanticsActions.SetText) { it(AnnotatedString("wordpress")) }
                },
            ) {
                Box(Modifier.width(412.dp).height(860.dp)) {
                    PhoneObserverScreen(
                        loadState = smallActiveSources,
                        status = connectedStatus,
                        onToggle = { _, _ -> },
                        onStartObserving = {},
                        onConfirmMark = {},
                        journalPaired = true,
                        initial = PhoneRouteStack.Empty.showInDetail(PhoneRoute.AddMore),
                        captureWidthDp = 412,
                    )
                }
            }

            // 8. Universal + add more offline fallback (Section 1 instant, graceful fallback below).
            capture(
                name = "p3c-addmore-offline-$suffix.png",
                dark = isDark,
                catalog = offlineBinding,
                afterRender = {
                    composeRule.onNodeWithTag("addMoreFallbackImport").performScrollTo()
                },
            ) {
                Box(Modifier.width(412.dp).height(860.dp)) {
                    PhoneObserverScreen(
                        loadState = smallActiveSources,
                        status = connectedStatus.copy(online = false),
                        onToggle = { _, _ -> },
                        onStartObserving = {},
                        onConfirmMark = {},
                        journalPaired = true,
                        initial = PhoneRouteStack.Empty.showInDetail(PhoneRoute.AddMore),
                        captureWidthDp = 412,
                    )
                }
            }
        }
    }
}
