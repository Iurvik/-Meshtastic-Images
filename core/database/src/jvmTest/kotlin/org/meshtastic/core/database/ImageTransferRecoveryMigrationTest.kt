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

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import kotlinx.coroutines.test.runTest
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ImageTransferRecoveryMigrationTest {
    private val dbFile = File.createTempFile("image-recovery-migration", ".db").apply { delete() }

    @AfterTest
    fun cleanUp() {
        dbFile.delete()
    }

    @Test
    fun migration72To73PreservesRequesterReservationsAcrossRounds() = runTest {
        BundledSQLiteDriver().open(dbFile.absolutePath).use { connection ->
            createVersion72Fixture(connection)

            MeshtasticDatabase.MIGRATION_72_73.migrate(connection)

            // A later round for the same requester must coexist with the migrated reservation.
            connection.execSQL(
                "INSERT INTO image_transfer_recovery_request " +
                    "VALUES (1, 100, 7, 3, 10, 300)",
            )

            assertEquals(
                listOf(
                    RecoveryRow(senderNode = 1, imageId = 100, requesterNode = 7, round = 2, requestedMask = 5, updatedAt = 200),
                    RecoveryRow(senderNode = 1, imageId = 100, requesterNode = 7, round = 3, requestedMask = 10, updatedAt = 300),
                    RecoveryRow(senderNode = 1, imageId = 100, requesterNode = 8, round = 2, requestedMask = 3, updatedAt = 250),
                ),
                readRecoveryRows(connection),
            )

            assertEquals(
                listOf("sender_node", "image_id", "requester_node", "round"),
                primaryKeyColumns(connection),
            )
            assertTrue(
                scalarText(
                    connection,
                    "SELECT name FROM sqlite_master WHERE type = 'index' " +
                        "AND name = 'index_image_transfer_recovery_request_sender_node_image_id'",
                ) != null,
            )
            assertEquals(0L, scalarLong(connection, "SELECT count(*) FROM pragma_foreign_key_check"))

            connection.execSQL("DELETE FROM image_transfer WHERE sender_node = 1 AND image_id = 100")
            assertEquals(0L, scalarLong(connection, "SELECT count(*) FROM image_transfer_recovery_request"))
        }
    }

    private fun createVersion72Fixture(connection: SQLiteConnection) {
        connection.execSQL("PRAGMA foreign_keys = ON")
        connection.execSQL(
            "CREATE TABLE image_transfer (" +
                "sender_node INTEGER NOT NULL, image_id INTEGER NOT NULL, " +
                "PRIMARY KEY(sender_node, image_id))",
        )
        connection.execSQL(
            "CREATE TABLE image_transfer_recovery_request (" +
                "sender_node INTEGER NOT NULL, image_id INTEGER NOT NULL, " +
                "requester_node INTEGER NOT NULL, round INTEGER NOT NULL, " +
                "requested_mask INTEGER NOT NULL, updated_at INTEGER NOT NULL, " +
                "PRIMARY KEY(sender_node, image_id, requester_node), " +
                "FOREIGN KEY(sender_node, image_id) REFERENCES image_transfer(sender_node, image_id) " +
                "ON UPDATE NO ACTION ON DELETE CASCADE)",
        )
        connection.execSQL(
            "CREATE INDEX index_image_transfer_recovery_request_sender_node_image_id " +
                "ON image_transfer_recovery_request(sender_node, image_id)",
        )
        connection.execSQL("INSERT INTO image_transfer VALUES (1, 100)")
        connection.execSQL("INSERT INTO image_transfer_recovery_request VALUES (1, 100, 7, 2, 5, 200)")
        connection.execSQL("INSERT INTO image_transfer_recovery_request VALUES (1, 100, 8, 2, 3, 250)")
    }

    private fun readRecoveryRows(connection: SQLiteConnection): List<RecoveryRow> =
        connection.prepare(
            "SELECT sender_node, image_id, requester_node, round, requested_mask, updated_at " +
                "FROM image_transfer_recovery_request ORDER BY requester_node, round",
        ).use { statement ->
            buildList {
                while (statement.step()) {
                    add(
                        RecoveryRow(
                            senderNode = statement.getLong(0),
                            imageId = statement.getLong(1),
                            requesterNode = statement.getLong(2),
                            round = statement.getLong(3).toInt(),
                            requestedMask = statement.getLong(4).toInt(),
                            updatedAt = statement.getLong(5),
                        ),
                    )
                }
            }
        }

    private fun primaryKeyColumns(connection: SQLiteConnection): List<String> =
        connection.prepare("PRAGMA table_info(image_transfer_recovery_request)").use { statement ->
            buildList {
                val columns = mutableListOf<Pair<Long, String>>()
                while (statement.step()) {
                    val position = statement.getLong(5)
                    if (position > 0) columns += position to statement.getText(1)
                }
                addAll(columns.sortedBy { it.first }.map { it.second })
            }
        }

    private fun scalarLong(connection: SQLiteConnection, sql: String): Long =
        connection.prepare(sql).use { statement ->
            check(statement.step())
            statement.getLong(0)
        }

    private fun scalarText(connection: SQLiteConnection, sql: String): String? =
        connection.prepare(sql).use { statement ->
            if (statement.step() && !statement.isNull(0)) statement.getText(0) else null
        }

    private data class RecoveryRow(
        val senderNode: Long,
        val imageId: Long,
        val requesterNode: Long,
        val round: Int,
        val requestedMask: Int,
        val updatedAt: Long,
    )
}
