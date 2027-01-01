// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.calendar

import app.solstone.core.calendar.SeenEvent
import app.solstone.core.calendar.CalendarIdentityRecord
import app.solstone.core.calendar.CalendarIntentRecord
import app.solstone.core.calendar.HistoryKind
import app.solstone.platform.persistence.room.CalendarCalendarRow
import app.solstone.platform.persistence.room.CalendarCountRow
import app.solstone.platform.persistence.room.CalendarSettingsRow
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CalendarRuntimeTest {
    @Test
    fun grantDoesNotEnableAndDenyTurnsOffOnlyWithoutAConfirmation() {
        assertFalse(grantEnablesSource())
        assertTrue(denyLeavesSourceOff(confirmed = false))
        assertFalse(denyLeavesSourceOff(confirmed = true))
        assertFalse(shouldScheduleCalendarWork(confirmed = true, wishOn = false, permission = true))
        assertFalse(shouldScheduleCalendarWork(confirmed = true, wishOn = true, permission = false))
        assertTrue(shouldScheduleCalendarWork(confirmed = true, wishOn = true, permission = true))

        val harness = Harness()
        harness.wish = true
        harness.runtime.onPermissionResult(true)
        assertTrue(harness.enabledCalls.none { it })
        assertEquals(true, harness.wish)
        assertFalse(harness.ledger.settings().enabled)
        assertTrue(harness.sealed == 0)
        assertTrue(harness.ledger.intents().isEmpty())

        val denied = Harness()
        denied.wish = true
        denied.runtime.onPermissionResult(false)
        assertEquals(listOf(false), denied.enabledCalls)
        assertFalse(denied.wish)
        assertTrue(denied.scheduled.last() == false)

        val kept = Harness()
        kept.wish = true
        kept.ledger.saveSettings(
            kept.ledger.settings().copy(confirmedGeneration = 1, confirmedHistoryKind = HistoryKind.DAYS_30.name, enabled = true),
        )
        val consent = kept.ledger.settings().consentToken
        kept.runtime.onPermissionResult(false)
        assertTrue(kept.enabledCalls.isEmpty())
        assertTrue(kept.wish)
        assertTrue(kept.ledger.settings().enabled)
        assertEquals(consent + 1, kept.ledger.settings().consentToken)
    }

    @Test
    fun confirmImportsAndResumeDoesNotMintACount() {
        val harness = Harness()
        assertFalse(harness.runtime.confirm())
        assertTrue(harness.enabledCalls.isEmpty())

        harness.runtime.count()
        val counted = harness.ledger.countFor(harness.ledger.settings().countGeneration)
        assertEquals("ready", counted?.status)
        assertTrue(harness.ledger.intents().isEmpty())
        assertEquals(0, harness.sealed)

        assertTrue(harness.runtime.confirm())
        assertEquals(listOf(true), harness.enabledCalls)
        assertEquals(true, harness.scheduled.last())
        assertTrue(harness.ledger.settings().enabled)
        assertEquals(harness.ledger.settings().countGeneration, harness.ledger.settings().confirmedGeneration)

        val generation = harness.ledger.settings().countGeneration
        val counts = harness.ledger.countGenerations()
        harness.runtime.turnOff()
        assertFalse(harness.wish)
        assertFalse(harness.ledger.settings().enabled)
        assertEquals(generation, harness.ledger.settings().countGeneration)
        assertTrue(harness.runtime.primary())
        assertEquals(generation, harness.ledger.settings().countGeneration)
        assertEquals(counts, harness.ledger.countGenerations())
        assertTrue(harness.wish)
    }

    @Test
    fun spanAndSelectionChangesInvalidateTheCountAndUncheckDoesNotRemove() {
        val harness = Harness()
        harness.ledger.saveCalendars(listOf(row(7, selected = true, confirmed = true)))
        val generation = harness.ledger.settings().countGeneration
        val consent = harness.ledger.settings().consentToken
        harness.runtime.setHistory(HistoryKind.MONTHS_6)
        assertEquals(generation + 1, harness.ledger.settings().countGeneration)
        assertEquals(consent + 1, harness.ledger.settings().consentToken)

        harness.runtime.setSelected(7, false)
        assertFalse(harness.ledger.calendars().single().selected)
        assertFalse(harness.ledger.calendars().single().confirmed)
        assertTrue(harness.ledger.intents().isEmpty())
        assertEquals(0, harness.sealed)
    }

    @Test
    fun firstSyncStartsWithEveryCalendarOffAndBringsInOnlyWhatTheOwnerSwitchesOn() {
        val harness = Harness(listOf(1L to "Family", 2L to "Birthdays", 3L to "Holidays"))
        harness.ledger.saveCalendars(emptyList())
        harness.runtime.refreshPreview()
        harness.runtime.count()
        val first = harness.runtime.ui
        assertEquals(listOf(1L, 2L, 3L), first.rows.map { it.id })
        assertTrue(first.rows.none { it.selected })
        assertNull(first.countStatus)
        assertNull(first.countValue)
        assertFalse(first.confirmEnabled)
        assertFalse(harness.runtime.primary())
        assertTrue(harness.enabledCalls.isEmpty())
        assertTrue(harness.ledger.intents().isEmpty())

        harness.runtime.setSelected(2, true)
        harness.runtime.count()
        assertEquals("ready", harness.runtime.ui.countStatus)
        assertTrue(harness.runtime.ui.confirmEnabled)
        assertTrue(harness.runtime.primary())
        assertEquals(listOf(2L), harness.ledger.calendars().filter { it.confirmed }.map { it.providerId })
    }

    @Test
    fun anEarlierChoiceIsKeptAndACalendarAddedLaterStartsOff() {
        val harness = Harness(listOf(7L to "Work", 8L to "Added later"))
        harness.ledger.saveCalendars(listOf(row(7, selected = true, confirmed = true)))
        harness.ledger.saveSettings(harness.ledger.settings().copy(enabled = true, confirmedGeneration = 1,
            confirmedHistoryKind = HistoryKind.DAYS_30.name))
        harness.runtime.refreshPreview()
        val rows = harness.ledger.calendars().associateBy { it.providerId }
        assertTrue(rows.getValue(7).selected)
        assertTrue(rows.getValue(7).confirmed)
        assertFalse(rows.getValue(8).selected)
        assertTrue(harness.runtime.ui.resume)
    }

    @Test
    fun abandonTurnsOffOnlyAFirstSetupAndKeepsAConfirmedSource() {
        val first = Harness()
        first.wish = true
        first.runtime.abandon()
        assertFalse(first.wish)
        assertFalse(first.ledger.settings().enabled)
        assertNull(first.ledger.settings().confirmedGeneration)

        val widen = Harness()
        widen.ledger.saveCalendars(listOf(row(3, selected = true, confirmed = false)))
        widen.ledger.saveSettings(
            widen.ledger.settings().copy(
                enabled = false,
                confirmedGeneration = 2,
                confirmedHistoryKind = HistoryKind.DAYS_30.name,
                historyKind = HistoryKind.ALL.name,
            ),
        )
        val consent = widen.ledger.settings().consentToken
        val generation = widen.ledger.settings().countGeneration
        widen.runtime.abandon()
        assertFalse(widen.ledger.settings().enabled)
        assertEquals(HistoryKind.DAYS_30.name, widen.ledger.settings().historyKind)
        assertFalse(widen.ledger.calendars().single().selected)
        assertEquals(consent + 1, widen.ledger.settings().consentToken)
        assertEquals(generation + 1, widen.ledger.settings().countGeneration)
        assertTrue(widen.enabledCalls.isEmpty())
    }

    @Test
    fun onlyUnprocessedImportPagesWaitForSetupAfterPairing() {
        val begin = Instant.parse("2026-10-20T15:00:00Z").toEpochMilli()
        val events = (1..65).map { id -> mapOf(CALENDAR_COL_EVENT_ID to id.toLong(),
            CALENDAR_COL_CALENDAR_ID to 1L, CALENDAR_COL_UID to "earlier-$id",
            CALENDAR_COL_BEGIN to begin, CALENDAR_COL_END to begin + 1_800_000L) }
        for (newPairing in listOf(true, false)) {
            val first = Harness(instances = events, failSealer = { true })
            first.runtime.count()
            assertFalse(first.runtime.confirm())
            assertEquals(64, first.ledger.pendingImports().single().importCursor)
            if (newPairing) first.runtime.restartFirstSetup() else first.runtime.turnOff()
            // The provider is now empty. Only the frozen page can produce the last note.
            val next = Harness(sharedLedger = first.ledger)
            assertTrue(next.runtime.onProcessStart())
            assertTrue(next.runtime.runCheck())
            if (newPairing) {
                assertEquals(64, next.sealedEvents.size)
                assertFalse(next.scheduled.last())
                next.runtime.count()
                assertEquals(0, next.runtime.ui.countValue)
                assertEquals(64, next.ledger.pendingImports().single().importCursor)
                assertTrue(next.runtime.confirm())
            }
            assertEquals((1..65).map { "earlier-$it" }.sorted(), next.sealedEvents.sorted())
            assertTrue(next.ledger.pendingImports().isEmpty())
        }
    }

    @Test
    fun aNewPairingAsksHowFarBackAgainKeepsTheCalendarsAndBringsTheEventsInAgain() {
        val begin = Instant.parse("2026-10-20T15:00:00Z").toEpochMilli()
        val harness = Harness(instances = listOf(mapOf(CALENDAR_COL_EVENT_ID to 5L, CALENDAR_COL_CALENDAR_ID to 1L,
            CALENDAR_COL_UID to "standup", CALENDAR_COL_BEGIN to begin, CALENDAR_COL_END to begin + 1_800_000L)))
        harness.runtime.setHistory(HistoryKind.MONTHS_6)
        harness.runtime.count()
        assertTrue(harness.runtime.confirm())
        assertEquals(1, harness.sealed)
        assertTrue(harness.wish)

        harness.now += 3_600_000L
        harness.runtime.restartFirstSetup()
        val restarted = harness.ledger.settings()
        assertNull(restarted.confirmedGeneration)
        assertFalse(restarted.enabled)
        assertFalse(harness.wish, "nothing new comes in until the owner confirms")
        assertEquals(HistoryKind.MONTHS_6.name, restarted.historyKind, "the page opens on the last choice")
        assertEquals(listOf(true), harness.ledger.calendars().map { it.selected }, "the calendars switched on stay")
        assertTrue(harness.ledger.calendars().none { it.confirmed })
        assertFalse(harness.runtime.ui.resume, "the page shows the chooser, not resume")
        assertFalse(harness.runtime.ui.confirmEnabled, "a fresh count comes first")
        assertFalse(harness.runtime.primary())
        assertEquals(1, harness.sealed)

        harness.runtime.count()
        assertEquals(1, harness.runtime.ui.countValue)
        assertTrue(harness.runtime.confirm())
        assertEquals(2, harness.sealed, "the event the last journal had comes into this one")
    }

    @Test
    fun returningSetupAndUnfinishedWorkHoldBackAcrossReopenUntilConfirmedOrTurnedOff() {
        val dir = java.nio.file.Files.createTempDirectory("cal-returning-setup")
        try {
            val streakFile = dir.resolve("calendar-read-streak")
            val begin = Instant.parse("2026-10-20T15:00:00Z").toEpochMilli()
            val event = mapOf(
                CALENDAR_COL_EVENT_ID to 5L,
                CALENDAR_COL_CALENDAR_ID to 1L,
                CALENDAR_COL_UID to "standup",
                CALENDAR_COL_BEGIN to begin,
                CALENDAR_COL_END to begin + 1_800_000L,
            )

            // Never-confirmed restartFirstSetup does not hold back.
            val fresh = Harness(instances = listOf(event), readFailureStreakFile = streakFile)
            assertFalse(fresh.runtime.holdsBack())
            fresh.runtime.restartFirstSetup()
            assertFalse(fresh.runtime.holdsBack())

            // Confirm and complete import -> holdsBack is false.
            fresh.runtime.count()
            assertTrue(fresh.runtime.confirm())
            assertFalse(fresh.runtime.holdsBack())

            // Unsealed intent while enabled holds back until cleared.
            fresh.ledger.saveIntents(
                listOf(
                    CalendarIntentRecord(
                        id = "unsealed-1",
                        day = "20261020",
                        segment = "150000_300",
                        bytes = "{}".toByteArray(Charsets.UTF_8),
                        sealed = false,
                        identityKeys = listOf("standup" to ""),
                    ),
                ),
            )
            assertTrue(fresh.runtime.holdsBack())
            fresh.ledger.saveIntents(emptyList())
            assertFalse(fresh.runtime.holdsBack())

            // Unfinished import while enabled holds back.
            fresh.ledger.saveSettings(fresh.ledger.settings().copy(importDone = false))
            assertTrue(fresh.runtime.holdsBack())
            fresh.ledger.saveSettings(fresh.ledger.settings().copy(importDone = true))
            assertFalse(fresh.runtime.holdsBack())

            // restartFirstSetup on previously confirmed Calendar persists returningSetup across reopen.
            fresh.runtime.restartFirstSetup()
            assertTrue(fresh.runtime.holdsBack())
            assertTrue(fresh.runtime.ui.returningSetup)
            val reopened = Harness(sharedLedger = fresh.ledger, instances = listOf(event), readFailureStreakFile = streakFile)
            assertTrue(reopened.runtime.holdsBack())

            // abandon() does NOT clear returningSetup.
            reopened.runtime.abandon()
            assertTrue(reopened.runtime.holdsBack())
            assertTrue(reopened.runtime.ui.returningSetup)
            val afterAbandon = Harness(sharedLedger = fresh.ledger, instances = listOf(event), readFailureStreakFile = streakFile)
            assertTrue(afterAbandon.runtime.holdsBack())

            // confirm() clears returningSetup.
            afterAbandon.runtime.count()
            assertTrue(afterAbandon.runtime.confirm())
            assertFalse(afterAbandon.runtime.holdsBack())
            assertFalse(afterAbandon.runtime.ui.returningSetup)

            // restartFirstSetup followed by turnOff() clears returningSetup across reopen.
            afterAbandon.runtime.restartFirstSetup()
            assertTrue(afterAbandon.runtime.holdsBack())
            assertTrue(afterAbandon.runtime.ui.returningSetup)
            afterAbandon.runtime.turnOff()
            assertFalse(afterAbandon.runtime.holdsBack())
            assertFalse(afterAbandon.runtime.ui.returningSetup)
            val afterOff = Harness(sharedLedger = fresh.ledger, instances = listOf(event), readFailureStreakFile = streakFile)
            assertFalse(afterOff.runtime.holdsBack())

            // confirm() -> turnOff() -> restartFirstSetup() must NOT flag returningSetup even though confirmedGeneration stayed non-null.
            afterOff.runtime.count()
            assertTrue(afterOff.runtime.confirm())
            afterOff.runtime.turnOff()
            assertTrue(afterOff.ledger.settings().confirmedGeneration != null)
            assertFalse(afterOff.runtime.holdsBack())
            afterOff.runtime.restartFirstSetup()
            assertFalse(afterOff.runtime.holdsBack())
            assertFalse(afterOff.runtime.ui.returningSetup)
            val afterTurnedOffRepair = Harness(
                listed = listOf(1L to "Work", 2L to "Personal"),
                sharedLedger = afterOff.ledger,
                instances = listOf(event),
                readFailureStreakFile = streakFile,
            )
            assertFalse(afterTurnedOffRepair.runtime.holdsBack())

            // Unchecking all calendars during returning setup clears returningSetup across reopen (only once none remain selected).
            afterTurnedOffRepair.ledger.saveCalendars(
                listOf(row(1L, selected = true, confirmed = false), row(2L, selected = true, confirmed = false)),
            )
            afterTurnedOffRepair.runtime.count()
            assertTrue(afterTurnedOffRepair.runtime.confirm())
            afterTurnedOffRepair.runtime.restartFirstSetup()
            assertTrue(afterTurnedOffRepair.runtime.holdsBack())
            assertTrue(afterTurnedOffRepair.runtime.ui.returningSetup)
            afterTurnedOffRepair.runtime.setSelected(2L, false)
            assertTrue(afterTurnedOffRepair.runtime.holdsBack(), "one calendar is still selected")
            assertTrue(afterTurnedOffRepair.runtime.ui.returningSetup)
            afterTurnedOffRepair.runtime.setSelected(1L, false)
            assertFalse(afterTurnedOffRepair.runtime.holdsBack(), "no calendars selected clears returning setup")
            assertFalse(afterTurnedOffRepair.runtime.ui.returningSetup)
            val afterUncheckAll = Harness(
                listed = listOf(1L to "Work", 2L to "Personal"),
                sharedLedger = afterTurnedOffRepair.ledger,
                instances = listOf(event),
                readFailureStreakFile = streakFile,
            )
            assertFalse(afterUncheckAll.runtime.holdsBack())
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun hiddenCalendarsAreReadAndACancelledOrFailedReadIsNotEmpty() {
        val calendars = MapCursor(
            listOf(
                mapOf(
                    CALENDAR_COL_ID to 4L,
                    CALENDAR_COL_DISPLAY_NAME to "Hidden",
                    CALENDAR_COL_OWNER to "owner@example.com",
                    CALENDAR_COL_ACCOUNT_TYPE to "local",
                    CALENDAR_COL_VISIBLE to 0,
                    CALENDAR_COL_ACCOUNT_NAME to "owner@example.com",
                ),
            ),
        )
        val queries = mutableListOf<CalendarQuery>()
        val reader = CalendarReader(object : CalendarQuerySurface {
            override fun query(query: CalendarQuery): CalendarCursor? {
                queries += query
                return when (query.target) {
                    CalendarQueryTarget.CALENDARS -> calendars
                    CalendarQueryTarget.INSTANCES -> MapCursor(emptyList())
                    else -> null
                }
            }
        })

        val read = reader.read(10, 20, setOf(4), "ns")
        val ok = assertIs<CalendarScan.Ok>(read)
        assertEquals(listOf(4L), ok.calendars.map { it.id })
        assertFalse(ok.calendars.single().visible)
        assertEquals("owner@example.com", ok.calendars.single().accountName)
        assertTrue(CALENDAR_COL_ACCOUNT_NAME in queries.first { it.target == CalendarQueryTarget.CALENDARS }.projection)
        assertTrue(ok.instances.isEmpty())
        assertTrue(calendars.closed)
        assertNull(queries.first { it.target == CalendarQueryTarget.CALENDARS }.selection)
        val instances = queries.first { it.target == CalendarQueryTarget.INSTANCES }
        assertEquals(listOf("4"), instances.selectionArgs?.toList())
        assertTrue(instances.selection!!.contains(CALENDAR_COL_CALENDAR_ID))
        assertTrue(queries.none { it.selection?.contains(CALENDAR_COL_VISIBLE) == true })

        val failed = CalendarReader(object : CalendarQuerySurface {
            override fun query(query: CalendarQuery): CalendarCursor? = null
        }).read(10, 20, setOf(4), "ns")
        assertIs<CalendarScan.Failed>(failed)

        var checks = 0
        val cancelledCursor = MapCursor(
            listOf(mapOf(CALENDAR_COL_EVENT_ID to 9L, CALENDAR_COL_CALENDAR_ID to 4L, CALENDAR_COL_BEGIN to 1_000L)),
        )
        val cancelled = CalendarReader(object : CalendarQuerySurface {
            override fun query(query: CalendarQuery): CalendarCursor? = when (query.target) {
                CalendarQueryTarget.CALENDARS -> MapCursor(
                    listOf(mapOf(CALENDAR_COL_ID to 4L, CALENDAR_COL_DISPLAY_NAME to "Hidden", CALENDAR_COL_VISIBLE to 0)),
                )
                CalendarQueryTarget.INSTANCES -> cancelledCursor
                else -> null
            }
        }).read(10, 20, setOf(4), "ns") { ++checks >= 3 }
        assertIs<CalendarScan.Cancelled>(cancelled)
        assertTrue(cancelledCursor.closed)
    }

    @Test
    fun cancelledOccurrenceDoesNotHideAnotherCalendarHolder() {
        val target = Instant.parse("2025-10-23T10:00:00Z").toEpochMilli()
        for (cancelA in listOf(false, true)) {
            for (includeB in listOf(false, true)) {
                val selected = if (includeB) setOf(1L, 2L) else setOf(1L)
                fun master(id: Long, calendar: Long) = mapOf(
                    CALENDAR_COL_ID to id, CALENDAR_COL_CALENDAR_ID to calendar,
                    CALENDAR_COL_UID to "series", "dtstart" to target,
                    "dtend" to target + 3_600_000L, CALENDAR_COL_RRULE to "FREQ=DAILY",
                )
                val rows = listOf(master(10, 1), master(20, 2)) + if (cancelA) listOf(
                    mapOf(CALENDAR_COL_ID to 11L, CALENDAR_COL_CALENDAR_ID to 1L,
                        CALENDAR_COL_UID to "series", CALENDAR_COL_ORIGINAL_ID to 10L,
                        CALENDAR_COL_ORIGINAL_INSTANCE to target, "dtstart" to target,
                        CALENDAR_COL_STATUS to CALENDAR_STATUS_CANCELED),
                ) else emptyList()
                val reader = CalendarReader(object : CalendarQuerySurface {
                    override fun query(query: CalendarQuery): CalendarCursor = when (query.target) {
                        CalendarQueryTarget.CALENDARS -> MapCursor(listOf(
                            mapOf(CALENDAR_COL_ID to 1L, CALENDAR_COL_DISPLAY_NAME to "A"),
                            mapOf(CALENDAR_COL_ID to 2L, CALENDAR_COL_DISPLAY_NAME to "B"),
                        ))
                        CalendarQueryTarget.EVENTS -> if (query.projection.contentEquals(arrayOf(CALENDAR_COL_UID))) {
                            MapCursor(listOf(mapOf(CALENDAR_COL_UID to "series")))
                        } else MapCursor(rows.filter { it[CALENDAR_COL_CALENDAR_ID] in selected })
                        CalendarQueryTarget.INSTANCES -> MapCursor(if (includeB) listOf(
                            mapOf(CALENDAR_COL_EVENT_ID to 20L, CALENDAR_COL_CALENDAR_ID to 2L,
                                CALENDAR_COL_UID to "series", CALENDAR_COL_BEGIN to target,
                                CALENDAR_COL_END to target + 3_600_000L, CALENDAR_COL_RRULE to "FREQ=DAILY"),
                        ) else emptyList())
                        CalendarQueryTarget.ATTENDEES -> MapCursor(emptyList())
                    }
                })
                val identity = CalendarIdentityRecord("series", "2025-10-23T10:00:00Z",
                    holders = selected, winningHolder = 1L, providerEventIds = setOf(10, 20))
                val lookup = reader.lookup(identity, selected, "namespace", ZoneOffset.UTC)
                assertTrue(lookup.readable)
                assertEquals(includeB, lookup.stillPresent,
                    "cancellation in A must preserve B, and canceled-only must remain absent")
                assertEquals(if (includeB) setOf(2L) else emptySet(), lookup.seenAll.map { it.calendarId }.toSet())
            }
        }
    }

    @Test
    fun backgroundReadFailuresUsePersistedTwoStrikeThresholdWhileInteractiveFailsFast() {
        val dir = java.nio.file.Files.createTempDirectory("cal-streak")
        val streakFile = dir.resolve("calendar-read-streak")
        try {
            var failInstances = false
            var failCalendars = false
            val sharedLedger = MemoryLedger()

            fun newHarness() = Harness(
                sharedLedger = sharedLedger,
                readFailureStreakFile = streakFile,
                failInstances = { failInstances },
                failCalendars = { failCalendars },
            )

            val h1 = newHarness()
            h1.runtime.count()
            assertTrue(h1.runtime.confirm())
            assertFalse(h1.runtime.ui.readFailed)

            // 1st background read failure -> persists streak=1, keeps readFailed=false.
            failInstances = true
            assertFalse(h1.runtime.runCheck(interactive = false))
            assertFalse(h1.runtime.ui.readFailed)
            assertEquals("1", String(java.nio.file.Files.readAllBytes(streakFile), Charsets.UTF_8).trim())

            // Fresh CalendarRuntime instance (simulating process restart): 2nd background failure -> readFailed=true.
            val h2 = newHarness()
            h2.wish = true
            assertFalse(h2.runtime.runCheck(interactive = false))
            assertTrue(h2.runtime.ui.readFailed)

            // Successful check resets persisted streak and readFailed.
            failInstances = false
            assertTrue(h2.runtime.runCheck(interactive = false))
            assertFalse(h2.runtime.ui.readFailed)
            assertFalse(java.nio.file.Files.exists(streakFile))

            // Interactive manual check fails fast on strike 1.
            failInstances = true
            assertFalse(h2.runtime.runCheck(interactive = true))
            assertTrue(h2.runtime.ui.readFailed)

            // turnOff resets streak and readFailed.
            h2.runtime.turnOff()
            assertFalse(h2.runtime.ui.readFailed)
            assertFalse(java.nio.file.Files.exists(streakFile))

            // Interactive refreshCalendars fails fast on strike 1.
            failCalendars = true
            h2.runtime.refreshPreview()
            assertTrue(h2.runtime.ui.readFailed)

            // restartFirstSetup resets streak and readFailed.
            h2.runtime.restartFirstSetup()
            assertFalse(h2.runtime.ui.readFailed)
            assertFalse(java.nio.file.Files.exists(streakFile))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun onProcessStartReturnsFalseOnSealFailureSoResumeDoesNotDoubleStrike() {
        val dir = java.nio.file.Files.createTempDirectory("cal-resume-streak")
        try {
            val streakFile = dir.resolve("read-failure-streak.txt")
            var failSeal = false
            val h = Harness(readFailureStreakFile = streakFile, failSealer = { failSeal })
            h.runtime.count()
            assertTrue(h.runtime.confirm())
            // Leave an unsealed pending import intent so finishImports() invokes sealOutstanding().
            h.ledger.saveIntents(
                listOf(
                    CalendarIntentRecord(
                        id = "intent-1",
                        day = "20261022",
                        segment = "160000_000",
                        bytes = "{}".toByteArray(Charsets.UTF_8),
                        sealed = false,
                        identityKeys = listOf("e" to ""),
                    ),
                ),
            )
            failSeal = true
            assertFalse(h.runtime.onProcessStart())
            assertFalse(h.runtime.ui.readFailed)
            assertEquals("1", String(java.nio.file.Files.readAllBytes(streakFile), Charsets.UTF_8).trim())
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun interactiveConfirmSealFailurePersistsSeparatelyFromProviderReadAndClearsOnRestart() {
        val dir = java.nio.file.Files.createTempDirectory("cal-import-seal-fail")
        val streakFile = dir.resolve("calendar-read-streak")
        val sealSidecar = dir.resolve("calendar-read-streak.import-seal-failed")
        try {
            val begin = Instant.parse("2026-10-22T15:00:00Z").toEpochMilli()
            val events = listOf(
                mapOf<String, Any?>(
                    CALENDAR_COL_EVENT_ID to 5L,
                    CALENDAR_COL_CALENDAR_ID to 1L,
                    CALENDAR_COL_UID to "ev-seal",
                    CALENDAR_COL_BEGIN to begin,
                    CALENDAR_COL_END to begin + 1_800_000L,
                ),
            )
            val sharedLedger = MemoryLedger()
            var failSeal = true
            var failInstances = false
            fun newHarness() = Harness(
                instances = events,
                sharedLedger = sharedLedger,
                readFailureStreakFile = streakFile,
                failInstances = { failInstances },
                failSealer = { failSeal },
            )

            val h1 = newHarness()
            h1.runtime.count()
            assertFalse(h1.runtime.confirm())
            assertTrue(h1.runtime.ui.readFailed)
            assertFalse(sharedLedger.settings().lastReadFailed)
            assertTrue(java.nio.file.Files.exists(sealSidecar))

            // Restart while sealer still fails: readFailed survives via sidecar without touching Room lastReadFailed.
            val h2 = newHarness()
            h2.wish = true
            h2.runtime.refreshPreview()
            assertTrue(h2.runtime.ui.readFailed)
            assertFalse(sharedLedger.settings().lastReadFailed)

            // Restart once sealer recovers: finishImports clears importSealFailed and resets streak.
            failSeal = false
            val h3 = newHarness()
            h3.wish = true
            assertTrue(h3.runtime.onProcessStart())
            assertFalse(h3.runtime.ui.readFailed)
            assertFalse(java.nio.file.Files.exists(sealSidecar))
            assertFalse(java.nio.file.Files.exists(streakFile))

            // Next single background provider read failure must still be strike 1 (not pre-tripped by old seal failure).
            failInstances = true
            assertFalse(h3.runtime.runCheck(interactive = false))
            assertFalse(h3.runtime.ui.readFailed)
            assertEquals("1", String(java.nio.file.Files.readAllBytes(streakFile), Charsets.UTF_8).trim())
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun backgroundPublishNotesSealFailureResetsPriorProviderStreakAndUsesTwoStrikes() {
        val dir = java.nio.file.Files.createTempDirectory("cal-publish-seal-strikes")
        val streakFile = dir.resolve("calendar-read-streak")
        val sealSidecar = dir.resolve("calendar-read-streak.import-seal-failed")
        try {
            val begin = Instant.parse("2026-10-22T15:00:00Z").toEpochMilli()
            val events = mutableListOf<Map<String, Any?>>()
            val sharedLedger = MemoryLedger()
            var failInstances = false
            var failSeal = false
            fun newHarness() = Harness(
                instances = events,
                sharedLedger = sharedLedger,
                readFailureStreakFile = streakFile,
                failInstances = { failInstances },
                failSealer = { failSeal },
            )

            val h1 = newHarness()
            h1.runtime.count()
            assertTrue(h1.runtime.confirm())

            // Reach real lastReadFailed=true and streak=2 through provider read failures.
            failInstances = true
            assertFalse(h1.runtime.runCheck(interactive = false))
            assertFalse(h1.runtime.runCheck(interactive = false))
            assertTrue(sharedLedger.settings().lastReadFailed)
            assertEquals("2", String(java.nio.file.Files.readAllBytes(streakFile), Charsets.UTF_8).trim())

            // Provider recovers with a new event, but sealing fails during publishNotes -> resets provider streak,
            // records strike 1 for seal failure, keeps ui.readFailed=false and clears Room lastReadFailed.
            failInstances = false
            failSeal = true
            events += mapOf(
                CALENDAR_COL_EVENT_ID to 9L,
                CALENDAR_COL_CALENDAR_ID to 1L,
                CALENDAR_COL_UID to "ev-routine",
                CALENDAR_COL_BEGIN to begin,
                CALENDAR_COL_END to begin + 1_800_000L,
            )
            assertFalse(h1.runtime.runCheck(interactive = false))
            assertFalse(sharedLedger.settings().lastReadFailed)
            assertFalse(h1.runtime.ui.readFailed)
            assertFalse(java.nio.file.Files.exists(sealSidecar))
            assertEquals("1", String(java.nio.file.Files.readAllBytes(streakFile), Charsets.UTF_8).trim())

            // Strike 2 on restart flips importSealFailed / ui.readFailed while keeping Room lastReadFailed=false.
            val h2 = newHarness()
            h2.wish = true
            assertFalse(h2.runtime.onProcessStart())
            assertTrue(h2.runtime.ui.readFailed)
            assertFalse(sharedLedger.settings().lastReadFailed)
            assertTrue(java.nio.file.Files.exists(sealSidecar))

            // Sealing succeeds on next restart -> clears importSealFailed and sidecar.
            failSeal = false
            val h3 = newHarness()
            h3.wish = true
            assertTrue(h3.runtime.onProcessStart())
            assertFalse(h3.runtime.ui.readFailed)
            assertFalse(java.nio.file.Files.exists(sealSidecar))
            assertFalse(java.nio.file.Files.exists(streakFile))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun finishImportsSuccessPreservesPersistedProviderReadFailureAndSingleReadStrike() {
        val dir = java.nio.file.Files.createTempDirectory("cal-preserve-read-fail")
        val streakFile = dir.resolve("calendar-read-streak")
        try {
            val sharedLedger = MemoryLedger()
            var failInstances = false
            fun newHarness() = Harness(
                sharedLedger = sharedLedger,
                readFailureStreakFile = streakFile,
                failInstances = { failInstances },
            )

            // Part A: real provider read failure survives restart finishImports (both empty and with pending intent).
            val h1 = newHarness()
            h1.runtime.count()
            assertTrue(h1.runtime.confirm())
            failInstances = true
            assertFalse(h1.runtime.runCheck(interactive = true))
            assertTrue(sharedLedger.settings().lastReadFailed)

            val h2 = newHarness()
            h2.wish = true
            assertTrue(h2.runtime.onProcessStart())
            assertTrue(h2.runtime.ui.readFailed)
            assertTrue(sharedLedger.settings().lastReadFailed)

            sharedLedger.saveIntents(
                listOf(
                    CalendarIntentRecord(
                        id = "intent-pending",
                        day = "20261022",
                        segment = "160000_000",
                        bytes = "{}".toByteArray(Charsets.UTF_8),
                        sealed = false,
                        identityKeys = listOf("e" to ""),
                    ),
                ),
            )
            assertTrue(h2.runtime.onProcessStart())
            assertTrue(h2.runtime.ui.readFailed)
            assertTrue(sharedLedger.settings().lastReadFailed)

            // Real provider check clears it.
            failInstances = false
            assertTrue(h2.runtime.runCheck(interactive = false))
            assertFalse(h2.runtime.ui.readFailed)
            assertFalse(sharedLedger.settings().lastReadFailed)

            // Part B: 1-strike background provider read failure survives restart no-op onProcessStart.
            failInstances = true
            assertFalse(h2.runtime.runCheck(interactive = false))
            assertFalse(h2.runtime.ui.readFailed)
            assertEquals("1", String(java.nio.file.Files.readAllBytes(streakFile), Charsets.UTF_8).trim())

            val h3 = newHarness()
            h3.wish = true
            assertTrue(h3.runtime.onProcessStart())
            assertEquals("1", String(java.nio.file.Files.readAllBytes(streakFile), Charsets.UTF_8).trim())
            assertFalse(h3.runtime.runCheck(interactive = false))
            assertTrue(h3.runtime.ui.readFailed)
            assertTrue(sharedLedger.settings().lastReadFailed)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun unwritableSidecarsStillSurfaceInteractiveAndBackgroundSealFailuresInProcess() {
        val dir = java.nio.file.Files.createTempDirectory("cal-unwritable-sidecar")
        val streakFile = dir.resolve("calendar-read-streak")
        val sealSidecar = dir.resolve("calendar-read-streak.import-seal-failed")
        java.nio.file.Files.createDirectory(streakFile)
        java.nio.file.Files.write(streakFile.resolve("block"), byteArrayOf(1))
        java.nio.file.Files.createDirectory(sealSidecar)
        java.nio.file.Files.write(sealSidecar.resolve("block"), byteArrayOf(1))
        try {
            val begin = Instant.parse("2026-10-22T15:00:00Z").toEpochMilli()
            val events = listOf(
                mapOf<String, Any?>(
                    CALENDAR_COL_EVENT_ID to 15L,
                    CALENDAR_COL_CALENDAR_ID to 1L,
                    CALENDAR_COL_UID to "ev-enospc",
                    CALENDAR_COL_BEGIN to begin,
                    CALENDAR_COL_END to begin + 1_800_000L,
                ),
            )
            var failSeal = true
            val h = Harness(
                instances = events,
                readFailureStreakFile = streakFile,
                failSealer = { failSeal },
            )
            h.runtime.count()
            assertFalse(h.runtime.confirm())
            assertTrue(h.runtime.ui.readFailed)
            assertFalse(h.ledger.settings().lastReadFailed)
            assertTrue(java.nio.file.Files.isDirectory(streakFile))
            assertTrue(java.nio.file.Files.isDirectory(sealSidecar))

            failSeal = false
            assertTrue(h.runtime.onProcessStart())
            assertFalse(h.runtime.ui.readFailed)
            assertTrue(java.nio.file.Files.isDirectory(streakFile))
            assertTrue(java.nio.file.Files.isDirectory(sealSidecar))

            // Two consecutive background seal failures escalate in-process even when both sidecar paths fail to write.
            h.ledger.saveIntents(
                listOf(
                    CalendarIntentRecord(
                        id = "intent-enospc",
                        day = "20261022",
                        segment = "160000_000",
                        bytes = "{}".toByteArray(Charsets.UTF_8),
                        sealed = false,
                        identityKeys = listOf("e" to ""),
                    ),
                ),
            )
            failSeal = true
            assertFalse(h.runtime.onProcessStart())
            assertFalse(h.runtime.ui.readFailed)
            assertFalse(h.runtime.onProcessStart())
            assertTrue(h.runtime.ui.readFailed)
            assertFalse(h.ledger.settings().lastReadFailed)
            assertTrue(java.nio.file.Files.isDirectory(streakFile))
            assertTrue(java.nio.file.Files.isDirectory(sealSidecar))

            failSeal = false
            assertTrue(h.runtime.onProcessStart())
            assertFalse(h.runtime.ui.readFailed)
            assertTrue(java.nio.file.Files.isDirectory(streakFile))
            assertTrue(java.nio.file.Files.isDirectory(sealSidecar))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun turnOffAndRestartFirstSetupClearImportSealFailedSidecar() {
        val dir = java.nio.file.Files.createTempDirectory("cal-clear-seal-sidecar")
        val streakFile = dir.resolve("calendar-read-streak")
        val sealSidecar = dir.resolve("calendar-read-streak.import-seal-failed")
        try {
            val begin = Instant.parse("2026-10-22T15:00:00Z").toEpochMilli()
            val events = listOf(
                mapOf<String, Any?>(
                    CALENDAR_COL_EVENT_ID to 21L,
                    CALENDAR_COL_CALENDAR_ID to 1L,
                    CALENDAR_COL_UID to "ev-clear",
                    CALENDAR_COL_BEGIN to begin,
                    CALENDAR_COL_END to begin + 1_800_000L,
                ),
            )
            val h = Harness(
                instances = events,
                readFailureStreakFile = streakFile,
                failSealer = { true },
            )
            h.runtime.count()
            assertFalse(h.runtime.confirm())
            assertTrue(h.runtime.ui.readFailed)
            assertTrue(java.nio.file.Files.exists(sealSidecar))

            h.runtime.turnOff()
            assertFalse(h.runtime.ui.readFailed)
            assertFalse(java.nio.file.Files.exists(sealSidecar))

            h.runtime.setHistory(HistoryKind.MONTHS_6)
            h.runtime.count()
            assertFalse(h.runtime.confirm())
            assertTrue(h.runtime.ui.readFailed)
            assertTrue(java.nio.file.Files.exists(sealSidecar))

            h.runtime.restartFirstSetup()
            assertFalse(h.runtime.ui.readFailed)
            assertFalse(java.nio.file.Files.exists(sealSidecar))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    private class Harness(
        listed: List<Pair<Long, String>> = listOf(1L to "Synthetic"),
        instances: List<Map<String, Any?>> = emptyList(),
        sharedLedger: MemoryLedger = MemoryLedger(),
        readFailureStreakFile: java.nio.file.Path? = null,
        private val failInstances: () -> Boolean = { false },
        private val failCalendars: () -> Boolean = { false },
        private val failSealer: () -> Boolean = { false },
    ) {
        var wish = false
        val enabledCalls = mutableListOf<Boolean>()
        val scheduled = mutableListOf<Boolean>()
        var sealed = 0
        private val sealedBodies = mutableListOf<ByteArray>()
        val sealedEvents get() = sealedBodies.flatMap { body ->
            body.decodeToString().lineSequence().filter { it.isNotEmpty() }
                .map { app.solstone.core.calendar.decodeCalendarLine(it).event }.toList()
        }
        val sealedNames = mutableSetOf<String>()
        var now = Instant.parse("2026-10-22T16:00:00Z").toEpochMilli()
        val ledger = sharedLedger
        val runtime = CalendarRuntime(
            ledger = ledger,
            reader = CalendarReader(object : CalendarQuerySurface {
                override fun query(query: CalendarQuery): CalendarCursor? = when (query.target) {
                    CalendarQueryTarget.CALENDARS -> if (failCalendars()) null else MapCursor(listed.map { (id, name) -> mapOf(CALENDAR_COL_ID to id, CALENDAR_COL_DISPLAY_NAME to name) })
                    CalendarQueryTarget.INSTANCES -> if (failInstances()) null else MapCursor(instances)
                    else -> MapCursor(emptyList())
                }
            }),
            sealer = {
                if (failSealer()) return@CalendarRuntime false
                sealed += 1
                sealedBodies += it.bytes
                sealedNames += it.name
                true
            },
            segmentExists = { intent -> "calendar_${intent.id}.jsonl" in sealedNames },
            permission = { true },
            wishOn = { wish },
            setEnabled = { on ->
                enabledCalls += on
                wish = on
                true
            },
            schedule = { scheduled += it },
            clock = { now },
            zone = { ZoneOffset.UTC },
            readFailureStreakFile = readFailureStreakFile,
        )
    }

    private class MemoryLedger : CalendarLedger {
        override fun withdraw(settings: CalendarSettingsRow, rows: List<CalendarCalendarRow>, off: CalendarCalendarRow) {
            saveConfiguration(settings, rows)
            saveIdentities(app.solstone.core.calendar.dropCalendar(identities, off.providerId))
        }
        override fun cancellationPending() = false
        override fun finishCancellations() = Unit
        private var settings = defaultCalendarSettings().copy(fallbackNamespace = "ns")
        private var calendars = listOf(CalendarCalendarRow(1, "Synthetic", null, null, true, false, true))
        private var identities = emptyList<CalendarIdentityRecord>()
        private var intents = emptyList<CalendarIntentRecord>()
        private val counts = mutableMapOf<Long, CalendarCountRow>()

        override fun settings(): CalendarSettingsRow = settings
        override fun saveSettings(row: CalendarSettingsRow) {
            settings = row.copy(id = 0)
        }
        override fun calendars(): List<CalendarCalendarRow> = calendars
        override fun saveCalendars(rows: List<CalendarCalendarRow>) {
            calendars = rows
        }
        override fun identities(includePendingBody: Boolean): List<CalendarIdentityRecord> = identities
        override fun saveIdentities(rows: List<CalendarIdentityRecord>) {
            identities = rows
        }
        override fun intents(): List<CalendarIntentRecord> = intents
        override fun saveIntents(rows: List<CalendarIntentRecord>) {
            intents = rows
        }
        override fun countFor(generation: Long): CalendarCountRow? = counts[generation]
        override fun saveCount(row: CalendarCountRow) {
            counts[row.generation] = row
        }
        override fun saveConfiguration(settings: CalendarSettingsRow, calendars: List<CalendarCalendarRow>) {
            saveSettings(settings); saveCalendars(calendars)
        }
        override fun stage(identities: List<CalendarIdentityRecord>, intents: List<CalendarIntentRecord>, settings: CalendarSettingsRow?, count: CalendarCountRow?, canCommit: () -> Boolean, addedKeys: List<String>, nowEpochMs: Long): Boolean {
            if (!canCommit()) return false
            saveIdentities(identities); saveIntents(intents); settings?.let(::saveSettings); count?.let(::saveCount)
            return true
        }
        private val previews = mutableMapOf<Long, List<SeenEvent>>()
        override fun clearPreview(generation: Long) { previews.remove(generation) }
        override fun appendPreview(generation: Long, rows: List<SeenEvent>) {
            previews[generation] = (previews[generation].orEmpty() + rows).distinctBy { Triple(it.event, it.occurrence, it.calendarId) }
        }
        override fun previewCount(generation: Long): Int = previews[generation].orEmpty().map { it.event to it.occurrence }.distinct().size
        override fun previewCounts(generation: Long): Map<Long, Int> = previews[generation].orEmpty().groupingBy { it.calendarId }.eachCount()
        override fun previewPage(generation: Long, offset: Int): List<SeenEvent> =
            previews[generation].orEmpty().groupBy { it.event to it.occurrence }.values.drop(offset).take(64).flatten()
        override fun pendingImports(): List<CalendarCountRow> = counts.values.filter { it.importCursor != null }.sortedBy { it.generation }
        override fun confirmImport(count: CalendarCountRow, settings: CalendarSettingsRow, calendars: List<CalendarCalendarRow>) {
            saveCount(count); saveConfiguration(settings, calendars)
        }
        override fun saveImportProgress(count: CalendarCountRow, settings: CalendarSettingsRow) { saveCount(count); saveSettings(settings) }
        override fun prune() = Unit
        fun countGenerations(): Set<Long> = counts.keys.toSet()
    }

    private class MapCursor(private val rows: List<Map<String, Any?>>) : CalendarCursor {
        private val columns = rows.flatMap { it.keys }.distinct()
        private var index = -1
        var closed = false
        override fun moveToNext(): Boolean {
            index += 1
            return index < rows.size
        }
        override fun column(name: String): Int = columns.indexOf(name)
        override fun string(index: Int): String? = value(index) as? String
        override fun long(index: Int): Long = (value(index) as Number).toLong()
        override fun int(index: Int): Int = (value(index) as Number).toInt()
        override fun isNull(index: Int): Boolean = index < 0 || value(index) == null
        override fun close() {
            closed = true
        }
        private fun value(index: Int): Any? = rows[this.index][columns[index]]
    }

    private fun row(id: Long, selected: Boolean, confirmed: Boolean) = CalendarCalendarRow(
        providerId = id,
        displayName = "Work",
        ownerAccount = null,
        accountType = null,
        selected = selected,
        confirmed = confirmed,
        visible = true,
    )
}
