// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.persistence.room

import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CalendarMigration13To14Test {
    @get:Rule val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(), SolstonePersistenceDatabase::class.java,
    )

    @Test fun upgradeDoesNotTreatAnOffSwitchAsANewWithdrawal() {
        val name = "calendar-13-14"
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        try {
            helper.createDatabase(name, 13).use {
                it.execSQL("INSERT INTO calendar_calendar (provider_id,display_name,selected,confirmed,visible) VALUES (7,'Work',0,0,1)")
                it.execSQL("INSERT INTO calendar_intent (id,day,segment,body,sealed,identity_keys) VALUES ('one','20261230','120000_60','body',0,'key')")
            }
            helper.runMigrationsAndValidate(name, 14, true, MIGRATION_13_14).close()
            val db = openSolstonePersistenceDatabase(context, name)
            try {
                val dao = db.calendarDao()
                assertEquals("Work", dao.calendars().single().displayName)
                assertNull(dao.calendars().single().accountName)
                assertEquals("body", dao.intents().single().body)
                assertTrue(dao.cancellations().isEmpty())
            } finally {
                db.close()
            }
        } finally {
            context.deleteDatabase(name)
        }
    }
}
