package com.example.feeder.graph

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.InputStream

/** Opened database access handed to the sync coordinator on a background dispatcher. */
data class EntityGraphComponents(
    val core: EntityGraphCore,
    val seedImporter: EntitySeedImporter,
    val seedInputProvider: () -> InputStream,
)

/**
 * App-scoped holder for the single production `entity_graph.db` connection.
 *
 * Construction performs no I/O: the bundled SQLite connection (WAL +
 * `PRAGMA foreign_keys = ON` via [EntityGraphCore.initialize]) is opened lazily
 * on [Dispatchers.IO] and cached for the process lifetime.
 */
class EntityGraphDatabaseHolder(
    private val appContext: Context,
    private val opener: (Context) -> EntityGraphDatabase = { EntityGraphDatabase.openFor(it) },
) {
    private val openLock = Mutex()

    @Volatile
    private var opened: EntityGraphDatabase? = null

    suspend fun get(): EntityGraphDatabase {
        opened?.let { return it }
        return openLock.withLock {
            opened?.let { return@withLock it }
            withContext(Dispatchers.IO) { opener(appContext.applicationContext) }
                .also { opened = it }
        }
    }

    suspend fun components(): EntityGraphComponents {
        val database = get()
        val assets = appContext.applicationContext.assets
        return EntityGraphComponents(
            core = database.core,
            seedImporter = database.seedImporter,
            seedInputProvider = { assets.open(EntitySeedImporter.ASSET_NAME) },
        )
    }

    /** Best-effort close for tests/process teardown; production keeps the singleton open. */
    suspend fun close() {
        openLock.withLock {
            opened?.close()
            opened = null
        }
    }
}
