// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.solstone.core.folders.FolderKinds
import app.solstone.core.folders.FolderMode
import app.solstone.core.folders.FolderSpan
import app.solstone.core.folders.FolderSummary
import app.solstone.core.folders.PreviewSummary
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PhoneFolderSetupPreviewTest {
    @get:Rule
    val composeRule = createComposeRule()

    private fun folder(mode: FolderMode, preview: PreviewSummary?) = FolderSummary(
        id = "f1",
        treeUri = "content://tree/f1",
        name = "Notes",
        label = "Notes",
        mode = mode,
        returning = false,
        kinds = FolderKinds(),
        facet = null,
        overlap = null,
        attention = null,
        selectedSpan = FolderSpan.LAST_6_MONTHS,
        preview = preview,
        backfillDone = 0L,
        backfillTotal = 0L,
        waiting = 0,
        itemsTakenIn = 0L,
        lastTakenInMs = null,
        lastCheckedMs = null,
        cantRead = 0L,
        fallbackToDetails = 0L,
        pausedByApp = false,
    )

    private fun render(initial: FolderSummary, requests: MutableList<Pair<String, FolderSpan>>): (FolderSummary) -> Unit {
        var current by mutableStateOf(initial)
        composeRule.setContent {
            CompositionLocalProvider(
                LocalPhoneFolders provides PhoneFoldersBinding(
                    state = PhoneFoldersState(folders = listOf(current)),
                    onRefreshPreview = { id, span -> requests += id to span },
                ),
                LocalPhoneStatusNow provides PhoneStatusNow { 1_800_000_000_000L },
            ) {
                PhoneFolderDetailPane(folderId = "f1", onBack = {})
            }
        }
        composeRule.waitForIdle()
        return { next -> composeRule.runOnIdle { current = next }; composeRule.waitForIdle() }
    }

    @Test
    fun setupWithNoPreviewAsksForOneOnceAndStopsWhenItArrives() {
        val requests = mutableListOf<Pair<String, FolderSpan>>()
        val update = render(folder(FolderMode.SETTING_UP, preview = null), requests)
        assertEquals(listOf("f1" to FolderSpan.LAST_6_MONTHS), requests)

        update(folder(FolderMode.SETTING_UP, preview = PreviewSummary(span = FolderSpan.LAST_6_MONTHS)))
        assertEquals(1, requests.size)
    }

    @Test
    fun setupWithAPreviewAndAnOnFolderAskForNothing() {
        val requests = mutableListOf<Pair<String, FolderSpan>>()
        val update = render(folder(FolderMode.SETTING_UP, preview = PreviewSummary(span = FolderSpan.LAST_6_MONTHS)), requests)
        update(folder(FolderMode.ON, preview = null))
        assertEquals(emptyList<Pair<String, FolderSpan>>(), requests)
    }
}
