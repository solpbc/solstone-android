// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import app.solstone.core.watch.courier.WatchCourierStrings
import kotlin.test.Test
import kotlin.test.assertEquals

class PhoneScreenVisibilityTest {
    private data class PollingExpectation(
        val imports: Boolean,
        val intake: Boolean,
        val watch: Boolean,
    )

    private fun expectPolling(
        visibility: PhoneScreenVisibility,
        imports: Boolean,
        intake: Boolean,
        watch: Boolean,
        label: String,
    ) {
        assertEquals(
            PollingExpectation(imports, intake, watch),
            PollingExpectation(
                imports = visibility.shouldPollImports(),
                intake = visibility.shouldPollIntake(),
                watch = visibility.shouldPollWatch(),
            ),
            label,
        )
    }

    @Test
    fun welcomePairingAndCompactJournalOverHomePauseAllPolling() {
        val welcome = computePhoneScreenVisibility(
            two = false,
            showWelcomeScreen = true,
            pairingOpen = false,
            journalOverHome = false,
            homeHidden = false,
            journalRests = false,
            onTop = false,
            webTileOpen = false,
            statusOpen = false,
            shelfOpen = false,
            top = null,
        )
        assertEquals(PhoneScreenVisibility.Hidden, welcome)
        expectPolling(welcome, imports = false, intake = false, watch = false, label = "welcome")

        val pairing = computePhoneScreenVisibility(
            two = true,
            showWelcomeScreen = false,
            pairingOpen = true,
            journalOverHome = false,
            homeHidden = false,
            journalRests = false,
            onTop = false,
            webTileOpen = false,
            statusOpen = true,
            shelfOpen = false,
            top = PhoneRoute.Import,
        )
        assertEquals(PhoneScreenVisibility.Hidden, pairing)
        expectPolling(pairing, imports = false, intake = false, watch = false, label = "pairingOpen")

        val journalOverHome = computePhoneScreenVisibility(
            two = false,
            showWelcomeScreen = false,
            pairingOpen = false,
            journalOverHome = true,
            homeHidden = false,
            journalRests = false,
            onTop = false,
            webTileOpen = false,
            statusOpen = false,
            shelfOpen = false,
            top = null,
        )
        assertEquals(PhoneScreenVisibility.Hidden, journalOverHome)
        expectPolling(journalOverHome, imports = false, intake = false, watch = false, label = "journalOverHome")
    }

    @Test
    fun compactRoutesAndPopupsMatchExactConsumers() {
        fun compact(
            top: PhoneRoute? = null,
            statusOpen: Boolean = false,
            shelfOpen: Boolean = false,
        ) = computePhoneScreenVisibility(
            two = false,
            showWelcomeScreen = false,
            pairingOpen = false,
            journalOverHome = false,
            homeHidden = false,
            journalRests = false,
            onTop = false,
            webTileOpen = false,
            statusOpen = statusOpen,
            shelfOpen = shelfOpen,
            top = top,
        )

        expectPolling(compact(), imports = true, intake = true, watch = true, label = "compact Home")
        expectPolling(compact(shelfOpen = true), imports = false, intake = false, watch = false, label = "compact Shelf over Home")
        expectPolling(compact(statusOpen = true), imports = true, intake = true, watch = true, label = "compact Status popup over Home")
        expectPolling(compact(top = PhoneRoute.ThisDevice, statusOpen = true), imports = true, intake = true, watch = false, label = "compact Status popup over ThisDevice")
        expectPolling(compact(top = PhoneRoute.ThisDevice), imports = false, intake = false, watch = false, label = "compact ThisDevice")
        expectPolling(compact(top = PhoneRoute.Help), imports = false, intake = false, watch = false, label = "compact Help")
        expectPolling(compact(top = PhoneRoute.TechnicalDetails), imports = false, intake = false, watch = false, label = "compact TechnicalDetails")
        expectPolling(compact(top = PhoneRoute.Import), imports = true, intake = true, watch = false, label = "compact Import")
        expectPolling(compact(top = PhoneRoute.AddMore), imports = false, intake = false, watch = true, label = "compact AddMore")
        expectPolling(compact(top = PhoneRoute.CalendarSetup), imports = false, intake = true, watch = false, label = "compact CalendarSetup")
        expectPolling(compact(top = PhoneRoute.SourceDetail("audio")), imports = false, intake = true, watch = false, label = "compact SourceDetail(audio)")
        expectPolling(compact(top = PhoneRoute.SourceDetail("calendar")), imports = false, intake = true, watch = false, label = "compact SourceDetail(calendar)")
        expectPolling(compact(top = PhoneRoute.SourceDetail(WatchCourierStrings.WATCH)), imports = false, intake = true, watch = true, label = "compact SourceDetail(watch)")
    }

    @Test
    fun twoPaneVisibilityHonorsHomeHiddenRestingDefaultDetailStatusWithPushedDetailAndWebTiles() {
        fun twoPane(
            homeHidden: Boolean = false,
            journalRests: Boolean = true,
            onTop: Boolean = false,
            webTileOpen: Boolean = false,
            statusOpen: Boolean = false,
            shelfOpen: Boolean = false,
            top: PhoneRoute? = null,
        ) = computePhoneScreenVisibility(
            two = true,
            showWelcomeScreen = false,
            pairingOpen = false,
            journalOverHome = false,
            homeHidden = homeHidden,
            journalRests = journalRests,
            onTop = onTop,
            webTileOpen = webTileOpen,
            statusOpen = statusOpen,
            shelfOpen = shelfOpen,
            top = top,
        )

        // Home visible beside resting journal polls all three.
        expectPolling(twoPane(homeHidden = false, journalRests = true), imports = true, intake = true, watch = true, label = "two-pane Home + resting Journal")

        // Home hidden + resting journal pauses all three.
        val hiddenJournal = twoPane(homeHidden = true, journalRests = true)
        assertEquals(PhoneScreenVisibility.Hidden, hiddenJournal)
        expectPolling(hiddenJournal, imports = false, intake = false, watch = false, label = "two-pane homeHidden + resting Journal")

        // Home hidden + resting PhoneDefaultDetailPane (!journalRests && !onTop) polls imports + intake, not watch.
        val hiddenDefaultDetail = twoPane(homeHidden = true, journalRests = false)
        assertEquals(PhoneScreenVisibility(defaultDetailRestingVisible = true), hiddenDefaultDetail)
        expectPolling(hiddenDefaultDetail, imports = true, intake = true, watch = false, label = "two-pane homeHidden + resting DefaultDetail")

        // Home hidden + Status on top polls imports + intake, not watch.
        val hiddenStatus = twoPane(homeHidden = true, onTop = true, statusOpen = true)
        assertEquals(PhoneScreenVisibility(statusVisible = true), hiddenStatus)
        expectPolling(hiddenStatus, imports = true, intake = true, watch = false, label = "two-pane homeHidden + Status on top")

        // Home hidden + Status in paneStates with TechnicalDetails pushed on top: detail replaces Status.
        val pushedOverStatus = twoPane(
            homeHidden = true,
            onTop = true,
            statusOpen = true,
            top = PhoneRoute.TechnicalDetails,
        )
        assertEquals(PhoneScreenVisibility(activeDetailRoute = PhoneRoute.TechnicalDetails), pushedOverStatus)
        expectPolling(pushedOverStatus, imports = false, intake = false, watch = false, label = "two-pane homeHidden + TechnicalDetails over Status")

        // WebTile covers right side even if status/detail were still in pages.
        val webTileHomeHidden = twoPane(
            homeHidden = true,
            journalRests = false,
            onTop = true,
            webTileOpen = true,
            statusOpen = true,
            top = PhoneRoute.Import,
        )
        assertEquals(PhoneScreenVisibility.Hidden, webTileHomeHidden)
        expectPolling(webTileHomeHidden, imports = false, intake = false, watch = false, label = "two-pane homeHidden + webTile")

        val webTileHomeVisible = twoPane(
            homeHidden = false,
            journalRests = false,
            onTop = true,
            webTileOpen = true,
            statusOpen = true,
            top = PhoneRoute.Import,
        )
        assertEquals(PhoneScreenVisibility(homeVisible = true), webTileHomeVisible)
        expectPolling(webTileHomeVisible, imports = true, intake = true, watch = true, label = "two-pane homeVisible + webTile")

        // Home hidden + other right-side pages on top.
        expectPolling(twoPane(homeHidden = true, onTop = true, shelfOpen = true), imports = false, intake = false, watch = false, label = "two-pane homeHidden + Shelf")
        expectPolling(twoPane(homeHidden = true, onTop = true, top = PhoneRoute.Import), imports = true, intake = true, watch = false, label = "two-pane homeHidden + Import")
        expectPolling(twoPane(homeHidden = true, onTop = true, top = PhoneRoute.AddMore), imports = false, intake = false, watch = true, label = "two-pane homeHidden + AddMore")
        expectPolling(twoPane(homeHidden = true, onTop = true, top = PhoneRoute.CalendarSetup), imports = false, intake = true, watch = false, label = "two-pane homeHidden + CalendarSetup")
        expectPolling(twoPane(homeHidden = true, onTop = true, top = PhoneRoute.SourceDetail(WatchCourierStrings.WATCH)), imports = false, intake = true, watch = true, label = "two-pane homeHidden + Watch detail")
        expectPolling(twoPane(homeHidden = true, onTop = true, top = PhoneRoute.Help), imports = false, intake = false, watch = false, label = "two-pane homeHidden + Help")
    }
}
