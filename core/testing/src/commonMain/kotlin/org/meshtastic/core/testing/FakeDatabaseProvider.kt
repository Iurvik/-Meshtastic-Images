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
package org.meshtastic.core.testing

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.emitAll
import org.meshtastic.core.database.DatabaseProvider
import org.meshtastic.core.database.MeshtasticDatabase
import org.meshtastic.core.database.getInMemoryDatabaseBuilder
import kotlin.concurrent.Volatile

/** A real [DatabaseProvider] that uses an in-memory database for testing. */
@OptIn(ExperimentalCoroutinesApi::class)
class FakeDatabaseProvider : DatabaseProvider {
    @Volatile private var db: MeshtasticDatabase = getInMemoryDatabaseBuilder().build()
    private val _currentDb = MutableStateFlow(db)
    private val identities = mutableMapOf<MeshtasticDatabase, Long>()
    private var nextIdentity = 0L
    private fun identity(database: MeshtasticDatabase): Long = identities.getOrPut(database) { ++nextIdentity }
    override val currentDb: StateFlow<MeshtasticDatabase> = _currentDb

    /** Optional barrier/fault hook used to prove overlapping repository writes before they enter Room. */
    var beforeWithDb: suspend () -> Unit = {}

    override fun <T> observeCurrentDb(name: String?, query: (MeshtasticDatabase) -> Flow<T>): Flow<T> =
        currentDb.flatMapLatest(query)

    override suspend fun <T> withReadDb(block: suspend (MeshtasticDatabase) -> T): T = block(db)

    override fun <T> observeCurrentDbWithIdentity(name: String?, query: (MeshtasticDatabase, Long) -> Flow<T>): Flow<Pair<Long, T>> =
        currentDb.flatMapLatest { database -> flow { val id = identity(database); emitAll(query(database, id).map { id to it }) } }

    override suspend fun <T> withReadDbIfCurrent(sourceId: Long, block: suspend (MeshtasticDatabase) -> T): T? {
        val current = db
        return if (current === _currentDb.value && identity(current) == sourceId) block(current) else null
    }

    override suspend fun <T> withDb(block: suspend (MeshtasticDatabase) -> T): T? {
        beforeWithDb()
        return block(db)
    }

    override suspend fun <T> withDbForAddress(
        address: String,
        block: suspend (MeshtasticDatabase) -> T,
    ): T? = withDb(block)

    /**
     * Simulates the active-DB switch that happens when the app selects a different device — the new DB has no rows, so
     * any cache that lived only in the previous DB is gone. Closes the prior DB to free its resources.
     */
    fun switchToNewDatabase() {
        val previous = db
        db = getInMemoryDatabaseBuilder().build()
        _currentDb.value = db
        previous.close()
    }

    fun close() {
        db.close()
    }
}
