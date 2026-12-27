/*
 * Copyright (c) 2026 Meshtastic LLC
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
package org.meshtastic.core.database

import androidx.room3.testing.MigrationTestHelper
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import kotlinx.coroutines.test.runTest
import java.io.File
import kotlin.io.path.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Creates the earliest exported schema (v3) and walks every auto-migration up to the current version, validating the
 * resulting schema against the exported JSON at each step. This is the guard that a broken migration would trip
 * *before* users hit [MeshtasticDatabase]'s `fallbackToDestructiveMigration(dropAllTables = false)`, which would
 * otherwise silently wipe their data.
 *
 * Runs on the JVM target — so it is part of `:core:database:allTests` and executes in PR CI. The JVM
 * [MigrationTestHelper] reads the exported schemas straight from the module's `schemas/` directory, so no APK/asset
 * packaging is needed (unlike the instrumented `androidDeviceTest` variant, which does not run in the PR pipeline).
 */
class MeshtasticDatabaseMigrationTest {

    // The JVM MigrationTestHelper resolves schemas relative to the Gradle test working directory (the module dir).
    private val schemaDir = Path("schemas")

    private val dbFile = File.createTempFile("meshtastic-migration", ".db").apply { delete() }

    // Not wired as a @Rule: jvmTest runs on the JUnit Platform, where JUnit4 @Rule does not apply. Connections are
    // closed inline instead.
    private val helper =
        MigrationTestHelper(
            schemaDirectoryPath = schemaDir,
            databasePath = dbFile.toPath(),
            driver = BundledSQLiteDriver(),
            databaseClass = MeshtasticDatabase::class,
            databaseFactory = { MeshtasticDatabaseConstructor.initialize() },
        )

    @AfterTest
    fun cleanUp() {
        dbFile.delete()
    }

    @Test
    fun migrateAll() = runTest {
        helper.createDatabase(EARLIEST_SCHEMA_VERSION).close()
        // Every bump is an @AutoMigration except the manual 52→53 (FTS rebuild) and 63→64 (no log table rebuild).
        helper.runMigrationsAndValidate(latestSchemaVersion(), MANUAL_MIGRATIONS).close()
    }

    private fun queryColumn(connection: SQLiteConnection, sql: String): List<String?> =
        connection.prepare(sql).use { statement ->
            buildList {
                while (statement.step()) {
                    add(if (statement.isNull(0)) null else statement.getText(0))
                }
            }
        }

    private fun latestSchemaVersion(): Int {
        val dbSchemas = schemaDir.resolve(checkNotNull(MeshtasticDatabase::class.qualifiedName)).toFile()
        return dbSchemas
            .listFiles { f -> f.extension == "json" }
            ?.mapNotNull { it.nameWithoutExtension.toIntOrNull() }
            ?.maxOrNull() ?: error("No exported Room schemas found in $dbSchemas")
    }

    private companion object {
        const val EARLIEST_SCHEMA_VERSION = 3
        const val FTS_REBUILD_TO_VERSION = 53
        const val MAINTENANCE_UF2_FROM_VERSION = 54
        const val MAINTENANCE_UF2_TO_VERSION = 55
        const val DRAFT_COLUMN_FROM_VERSION = 55
        const val DRAFT_COLUMN_TO_VERSION = 56
        const val PINNED_COLUMN_FROM_VERSION = 56
        const val PINNED_COLUMN_TO_VERSION = 57
        const val HEARD_ON_LORA_FROM_VERSION = 57
        const val HEARD_ON_LORA_TO_VERSION = 58
        const val KEY_MATCH_FROM_VERSION = 58
        const val KEY_MATCH_TO_VERSION = 59
        const val DISPLAY_NAME_FROM_VERSION = 59
        const val DISPLAY_NAME_TO_VERSION = 60
        const val SOIL_WATER_FROM_VERSION = 60
        const val SOIL_WATER_TO_VERSION = 61
        const val IS_MAKER_FROM_VERSION = 61
        const val IS_MAKER_TO_VERSION = 62
        const val REACTION_AUTH_FROM_VERSION = 62
        const val REACTION_AUTH_TO_VERSION = 63
        const val SCHEMA_64_FROM_VERSION = 63
        const val SCHEMA_64_TO_VERSION = 64
        const val REACTION_TRANSPORT_FROM_VERSION = 66
        const val REACTION_TRANSPORT_TO_VERSION = 67
        const val LOG_INDEXES_FROM_VERSION = 67
        const val LOG_INDEXES_TO_VERSION = 68
        const val SIGNAL_SAMPLE_FROM_VERSION = 68
        const val SIGNAL_SAMPLE_TO_VERSION = 69
        const val MY_NODE_COLUMNS_FROM_VERSION = 69
        const val MY_NODE_COLUMNS_TO_VERSION = 70
        const val QUERY_PLAN_DETAIL_COLUMN = 3

        /** Every hand-written migration, which a walk across 52→53, 63→64 or 67→68 must be given. */
        val MANUAL_MIGRATIONS =
            listOf(
                MeshtasticDatabase.MIGRATION_52_53,
                MeshtasticDatabase.MIGRATION_63_64,
                MeshtasticDatabase.MIGRATION_67_68,
                MeshtasticDatabase.MIGRATION_71_72,
                MeshtasticDatabase.MIGRATION_72_73,
                MeshtasticDatabase.MIGRATION_73_74,
            )
        const val PUBLIC_KEY_BYTES = 32
        const val STORED_CHANNEL_SET_HEX = "0A0612044D657368"

        /** Room's runtime FTS content-sync triggers, verbatim from the generated MeshtasticDatabase_Impl. */
        val FTS_SYNC_TRIGGERS =
            listOf(
                "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_packet_fts_BEFORE_UPDATE BEFORE UPDATE ON " +
                    "`packet` BEGIN DELETE FROM `packet_fts` WHERE `rowid`=OLD.`rowid`; END",
                "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_packet_fts_BEFORE_DELETE BEFORE DELETE ON " +
                    "`packet` BEGIN DELETE FROM `packet_fts` WHERE `rowid`=OLD.`rowid`; END",
                "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_packet_fts_AFTER_UPDATE AFTER UPDATE ON " +
                    "`packet` BEGIN INSERT INTO `packet_fts`(`rowid`, `message_text`) VALUES (NEW.`rowid`, " +
                    "NEW.`message_text`); END",
                "CREATE TRIGGER IF NOT EXISTS room_fts_content_sync_packet_fts_AFTER_INSERT AFTER INSERT ON " +
                    "`packet` BEGIN INSERT INTO `packet_fts`(`rowid`, `message_text`) VALUES (NEW.`rowid`, " +
                    "NEW.`message_text`); END",
            )
        const val RSSI_NULLABLE_FROM_VERSION = 50
        const val RSSI_NULLABLE_TO_VERSION = 51
        const val SNR_NULLABLE_FROM_VERSION = 51
        const val SNR_NULLABLE_TO_VERSION = 52
    }
}
