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

    /**
     * Best-effort non-creating open for read-only discovery callers: returns
     * the cached connection or opens it only when the on-disk database file
     * already exists. Never blocks on seed hydration and never creates an empty
     * database just because discovery ran before first-boot import.
     */
    suspend fun existingOrNull(): EntityGraphDatabase? {
        opened?.let { return it }
        // Never wait on a concurrent first-open/index upgrade or seed import:
        // discovery can fall back immediately while another worker is opening.
        if (!openLock.tryLock()) return null
        try {
            opened?.let { return it }
            val file = appContext.applicationContext.getDatabasePath(EntityGraphDatabase.FILE_NAME)
            if (!file.exists()) return null
            return withContext(Dispatchers.IO) { opener(appContext.applicationContext) }
                .also { opened = it }
        } finally {
            openLock.unlock()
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

    /** Drops in-memory planner/bucket caches without closing the DB or touching disk. */
    fun dropMemoryCaches() {
        opened?.core?.clearMemoryCaches()
    }

    /** Best-effort close for tests/process teardown; production keeps the singleton open. */
    suspend fun close() {
        openLock.withLock {
            opened?.close()
            opened = null
        }
    }
}
