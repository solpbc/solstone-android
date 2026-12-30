// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.persistence.room

import android.content.Context
import androidx.room.Room
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

val MIGRATION_1_2 = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE segment ADD COLUMN server_key TEXT")
        db.execSQL("ALTER TABLE segment ADD COLUMN attempt_count INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE segment ADD COLUMN last_status_code INTEGER")
        db.execSQL("ALTER TABLE segment ADD COLUMN last_attempt_at INTEGER")
        db.execSQL("ALTER TABLE segment ADD COLUMN dedupe_checked_at INTEGER")
        db.execSQL("ALTER TABLE segment ADD COLUMN last_error TEXT")
    }
}

val MIGRATION_2_3 = object : Migration(2, 3) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE segment ADD COLUMN dir_segment TEXT NOT NULL DEFAULT ''")
        db.execSQL("UPDATE segment SET dir_segment = segment")
    }
}

val MIGRATION_3_4 = object : Migration(3, 4) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS segment_new (
                id TEXT NOT NULL,
                day TEXT NOT NULL,
                stream TEXT NOT NULL,
                segment TEXT NOT NULL,
                dir_segment TEXT NOT NULL DEFAULT '',
                state TEXT NOT NULL,
                byte_size INTEGER NOT NULL,
                sealed_at INTEGER NOT NULL,
                home_instance_id TEXT,
                observer_handle TEXT,
                attempt_count INTEGER NOT NULL,
                last_status_code INTEGER,
                last_attempt_at INTEGER,
                last_error TEXT,
                PRIMARY KEY(id)
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            INSERT INTO segment_new (
                id, day, stream, segment, dir_segment, state, byte_size, sealed_at,
                home_instance_id, observer_handle, attempt_count, last_status_code, last_attempt_at, last_error
            )
            SELECT
                id, day, stream, segment, dir_segment, state, byte_size, sealed_at,
                home_instance_id, observer_handle, attempt_count, last_status_code, last_attempt_at, last_error
            FROM segment
            """.trimIndent(),
        )
        db.execSQL("DROP TABLE segment")
        db.execSQL("ALTER TABLE segment_new RENAME TO segment")
    }
}

val MIGRATION_4_5 = object : Migration(4, 5) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `import_item` (`id` TEXT NOT NULL, `payload_kind` TEXT NOT NULL, `display_name` TEXT NOT NULL, `mime` TEXT NOT NULL, `byte_size` INTEGER NOT NULL, `state` TEXT NOT NULL, `created_at` INTEGER NOT NULL, `progress_path` TEXT, `progress_timestamp` TEXT, `progress_instance_id` TEXT, `backoff_instance_id` TEXT, `attempt_count` INTEGER NOT NULL, `next_attempt_at` INTEGER, `attention_error` TEXT, `attention_reason_code` TEXT, `attention_kind` TEXT, `attention_instance_id` TEXT, `attention_journal_version` TEXT, PRIMARY KEY(`id`))
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `import_delivery` (`id` INTEGER NOT NULL, `last_delivered_at` INTEGER NOT NULL, `instance_id` TEXT NOT NULL, PRIMARY KEY(`id`))
            """.trimIndent(),
        )
    }
}

val MIGRATION_5_6 = object : Migration(5, 6) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS `calendar_preview` (`generation` INTEGER NOT NULL, `identity_key` TEXT NOT NULL, `calendar_id` INTEGER NOT NULL, `start_epoch_ms` INTEGER NOT NULL, `provider_event_ids` TEXT NOT NULL, `body` TEXT NOT NULL, PRIMARY KEY(`generation`, `identity_key`, `calendar_id`))")
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `calendar_settings` (`id` INTEGER NOT NULL, `enabled` INTEGER NOT NULL, `count_generation` INTEGER NOT NULL, `consent_token` INTEGER NOT NULL, `confirmed_generation` INTEGER, `history_kind` TEXT NOT NULL, `confirmed_history_kind` TEXT, `lower_bound_epoch_day` INTEGER, `confirmed_lower_bound_epoch_day` INTEGER, `fallback_namespace` TEXT NOT NULL, `last_success_at` INTEGER, `import_slice_cursor` INTEGER, `import_done` INTEGER NOT NULL, `import_total` INTEGER, `import_completed` INTEGER NOT NULL, `last_read_failed` INTEGER NOT NULL, PRIMARY KEY(`id`))",
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `calendar_calendar` (`provider_id` INTEGER NOT NULL, `display_name` TEXT NOT NULL, `owner_account` TEXT, `account_type` TEXT, `selected` INTEGER NOT NULL, `confirmed` INTEGER NOT NULL, `visible` INTEGER NOT NULL, PRIMARY KEY(`provider_id`))",
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `calendar_count` (`generation` INTEGER NOT NULL, `selection_fingerprint` TEXT NOT NULL, `span` TEXT NOT NULL, `count` INTEGER NOT NULL, `status` TEXT NOT NULL, `per_calendar` TEXT NOT NULL, `import_cursor` INTEGER, PRIMARY KEY(`generation`))",
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `calendar_identity` (`event` TEXT NOT NULL, `occurrence` TEXT NOT NULL, `published_fingerprint` TEXT, `published_changed_at` TEXT, `published_changed_at_epoch_ms` INTEGER, `pending_fingerprint` TEXT, `pending_changed_at` TEXT, `pending_changed_at_epoch_ms` INTEGER, `pending_canonical` TEXT, `pending_intent_id` TEXT, `last_title` TEXT, `last_calendar` TEXT, `holders` TEXT NOT NULL, `winning_holder` INTEGER, `name_holder` INTEGER, `miss_count` INTEGER NOT NULL, `first_miss_at` INTEGER, `last_change` TEXT, `touched_at` INTEGER, `last_start_epoch_ms` INTEGER, `provider_event_ids` TEXT NOT NULL, PRIMARY KEY(`event`, `occurrence`))",
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `calendar_intent` (`id` TEXT NOT NULL, `day` TEXT NOT NULL, `segment` TEXT NOT NULL, `body` TEXT NOT NULL, `sealed` INTEGER NOT NULL, `identity_keys` TEXT NOT NULL, PRIMARY KEY(`id`))",
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `calendar_capability` (`instance_id` TEXT NOT NULL, `ca_fingerprint` TEXT NOT NULL, `calendar_notes` INTEGER NOT NULL, `observed_at` INTEGER NOT NULL, PRIMARY KEY(`instance_id`, `ca_fingerprint`))",
        )
    }
}

/** The calendar's account rides with its last-known name; a row sent before it has none. */
val MIGRATION_6_7 = object : Migration(6, 7) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE calendar_identity ADD COLUMN last_account TEXT")
    }
}

/** Intake starts empty. Rows already stored are not reconstructed. */
val MIGRATION_7_8 = object : Migration(7, 8) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `source_intake` (`source_id` TEXT NOT NULL, `total` INTEGER NOT NULL, `started_at` INTEGER NOT NULL, `last_at` INTEGER NOT NULL, PRIMARY KEY(`source_id`))",
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `source_intake_fix` (`source_id` TEXT NOT NULL, `fix_at` INTEGER NOT NULL, `lat` REAL NOT NULL, `lon` REAL NOT NULL, `accuracy_m` REAL, PRIMARY KEY(`source_id`))",
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `source_intake_seen` (`source_id` TEXT NOT NULL, `seen_key` TEXT NOT NULL, PRIMARY KEY(`source_id`, `seen_key`))",
        )
    }
}

val MIGRATION_8_9 = object : Migration(8, 9) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `watch_bundle_receipt` (`bundle_id` TEXT NOT NULL, `sha256` TEXT NOT NULL, `seal_generation` INTEGER NOT NULL, `segment_id` TEXT NOT NULL, `committed_at` INTEGER NOT NULL, PRIMARY KEY(`bundle_id`))",
        )
    }
}

val MIGRATION_9_10 = object : Migration(9, 10) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE segment ADD COLUMN local_copy_absent INTEGER NOT NULL DEFAULT 0")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_segment_stream_state` ON `segment` (`stream`, `state`)")
    }
}

val MIGRATION_10_11 = object : Migration(10, 11) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE import_item ADD COLUMN review_import_id TEXT")
        db.execSQL("ALTER TABLE import_item ADD COLUMN review_reason_code TEXT")
        db.execSQL("ALTER TABLE import_item ADD COLUMN review_kind TEXT")
        db.execSQL("ALTER TABLE import_item ADD COLUMN review_instance_id TEXT")
        db.execSQL("ALTER TABLE import_item ADD COLUMN review_expired INTEGER NOT NULL DEFAULT 0")
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `import_recent_receipt` (`id` TEXT NOT NULL, `filename` TEXT NOT NULL, `import_id` TEXT, `instance_id` TEXT NOT NULL, `delivered_at` INTEGER NOT NULL, PRIMARY KEY(`id`))
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_import_recent_receipt_instance_id_delivered_at` ON `import_recent_receipt` (`instance_id`, `delivered_at`)")
    }
}

val MIGRATION_11_12 = object : Migration(11, 12) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE import_item ADD COLUMN payload_sha256 TEXT")
        db.execSQL("ALTER TABLE import_item ADD COLUMN upload_id TEXT")
        db.execSQL("ALTER TABLE import_item ADD COLUMN upload_instance_id TEXT")
        db.execSQL("ALTER TABLE import_item ADD COLUMN upload_offset INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE import_item ADD COLUMN upload_resumable INTEGER NOT NULL DEFAULT 0")
    }
}

val MIGRATION_12_13 = object : Migration(12, 13) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_segment_day_stream` ON `segment` (`day`, `stream`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_segment_state_local_copy_absent` ON `segment` (`state`, `local_copy_absent`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_segment_file_segment_id` ON `segment_file` (`segment_id`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_segment_file_sha256` ON `segment_file` (`sha256`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_watch_bundle_receipt_segment_id` ON `watch_bundle_receipt` (`segment_id`)")
    }
}

val MIGRATION_13_14 = object : Migration(13, 14) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE calendar_calendar ADD COLUMN account_name TEXT")
        db.execSQL("CREATE TABLE calendar_cancellation (provider_id INTEGER NOT NULL PRIMARY KEY, display_name TEXT NOT NULL, account_name TEXT)")
    }
}

fun openSolstonePersistenceDatabase(
    context: Context,
    name: String = "solstone-persistence.db",
): SolstonePersistenceDatabase =
    Room.databaseBuilder(context, SolstonePersistenceDatabase::class.java, name)
        .addMigrations(
            MIGRATION_1_2,
            MIGRATION_2_3,
            MIGRATION_3_4,
            MIGRATION_4_5,
            MIGRATION_5_6,
            MIGRATION_6_7,
            MIGRATION_7_8,
            MIGRATION_8_9,
            MIGRATION_9_10,
            MIGRATION_10_11,
            MIGRATION_11_12,
            MIGRATION_12_13,
            MIGRATION_13_14,
        )
        .build()

