// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.persistence.room

import android.content.Context
import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class Migration12To13Test {
    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        SolstonePersistenceDatabase::class.java,
    )

    @After
    fun tearDown() {
        ApplicationProvider.getApplicationContext<Context>().deleteDatabase(TEST_DB)
    }

    @Test
    fun migratesFromVersion12To13PreservingRowsAndCreatingAdditiveIndices() {
        helper.createDatabase(TEST_DB, 12).apply {
            execSQL(
                """
                INSERT INTO segment (
                    id, day, stream, segment, dir_segment, state, byte_size, sealed_at,
                    home_instance_id, observer_handle, attempt_count, last_status_code,
                    last_attempt_at, last_error, local_copy_absent
                ) VALUES (
                    '20261228/watch/120000_60', '20261228', 'watch', '120000_60', '120000_60',
                    'SEALED', 1024, 1700000000000,
                    NULL, NULL, 0, NULL, NULL, NULL, 0
                )
                """.trimIndent(),
            )
            execSQL(
                """
                INSERT INTO segment_file (
                    segment_id, source_id, name, sha256, byte_size, media_type,
                    capture_start_epoch_ms, capture_end_epoch_ms
                ) VALUES (
                    '20261228/watch/120000_60', 'watch-audio', 'audio.m4a',
                    'aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa',
                    1024, 'audio/mp4', 1700000000000, 1700000060000
                )
                """.trimIndent(),
            )
            execSQL(
                """
                INSERT INTO watch_bundle_receipt (
                    bundle_id, sha256, seal_generation, segment_id, committed_at
                ) VALUES (
                    'bundle-v12', 'bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb',
                    1, '20261228/watch/120000_60', 1700000061000
                )
                """.trimIndent(),
            )
            execSQL(
                """
                INSERT INTO event (segment_id, kind, at_epoch_ms, detail)
                VALUES ('20261228/watch/120000_60', 'sealed', 1700000060000, 'v12-row')
                """.trimIndent(),
            )
            close()
        }

        val migrated = helper.runMigrationsAndValidate(TEST_DB, 13, true, MIGRATION_12_13)

        val indices = mutableSetOf<String>()
        migrated.query("SELECT name FROM sqlite_master WHERE type = 'index' AND name NOT LIKE 'sqlite_%'").use { cursor ->
            while (cursor.moveToNext()) {
                indices += cursor.getString(0)
            }
        }
        val expectedIndices = setOf(
            "index_segment_stream_state",
            "index_segment_day_stream",
            "index_segment_state_local_copy_absent",
            "index_segment_file_segment_id",
            "index_segment_file_sha256",
            "index_watch_bundle_receipt_segment_id",
        )
        for (name in expectedIndices) {
            assertTrue("Expected index $name in $indices", name in indices)
        }

        migrated.query("SELECT detail FROM event WHERE segment_id = '20261228/watch/120000_60'").use { cursor ->
            assertEquals(1, cursor.count)
            assertTrue(cursor.moveToFirst())
            assertEquals("v12-row", cursor.getString(0))
        }
        migrated.close()

        val roomDb = Room.databaseBuilder(
            ApplicationProvider.getApplicationContext(),
            SolstonePersistenceDatabase::class.java,
            TEST_DB,
        )
            .addMigrations(MIGRATION_12_13, MIGRATION_13_14)
            .allowMainThreadQueries()
            .build()
        try {
            val dao = roomDb.segmentDao()
            assertEquals(1, dao.segmentsByDay("20261228").size)
            val files = dao.filesBySegmentId("20261228/watch/120000_60")
            assertEquals(1, files.size)
            assertEquals("audio.m4a", files.single().name)
            val dupes = dao.duplicateBySha256("a".repeat(64))
            assertEquals(1, dupes.size)
            val receipt = dao.receiptBySegmentId("20261228/watch/120000_60")
            assertNotNull(receipt)
            assertEquals("bundle-v12", receipt!!.bundleId)
        } finally {
            roomDb.close()
        }
    }

    private companion object {
        const val TEST_DB = "migration-12-13"
    }
}
