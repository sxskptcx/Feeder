package com.example.feeder.graph

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteStatement
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import java.io.File
import kotlin.concurrent.withLock

/** Broad entity types stored in the on-device graph. */
object EntityKinds {
    const val GAME = "game"
    const val MUSIC_ARTIST = "music_artist"
    const val ALBUM = "album"
    const val FILM = "film"
    const val TV_SHOW = "tv_show"
    const val ANIME = "anime"
    const val BOOK = "book"
    const val ATHLETE = "athlete"
    const val TEAM = "team"
    const val CREATOR = "creator"
    const val TECH = "tech"
    const val SCIENCE = "science"
    const val HISTORY = "history"
    const val PLACE = "place"
    const val TOPIC = "topic"
    const val OTHER = "other"
}

/** Minimal SQL abstraction so the same SQL runs on Android SQLite and host JDBC tests. */
interface GraphSqlDriver {
    fun exec(sql: String)
    fun execute(sql: String, bind: (SqlBinder) -> Unit)
    fun query(sql: String, bind: (SqlBinder) -> Unit = {}, read: (SqlRow) -> Unit)
    fun prepare(sql: String): GraphStatement

    /** Optional serialization for drivers that share one non-thread-safe connection. */
    fun lockExclusive() {}
    fun unlockExclusive() {}
}

/** Reusable prepared statement (bind indices 1-based, column reads 0-based). */
interface GraphStatement : AutoCloseable {
    fun reset()
    fun clearBindings()
    fun bindText(index: Int, value: String?)
    fun bindLong(index: Int, value: Long)
    fun bindDouble(index: Int, value: Double)
    fun bindNull(index: Int)
    fun step(): Boolean
    fun isNull(column: Int): Boolean
    fun getText(column: Int): String
    fun getLong(column: Int): Long
    fun getDouble(column: Int): Double
}

interface SqlBinder {
    fun text(index: Int, value: String?)
    fun long(index: Int, value: Long)
    fun double(index: Int, value: Double)
    fun nullValue(index: Int)
}

interface SqlRow {
    fun isNull(column: Int): Boolean
    fun text(column: Int): String
    fun long(column: Int): Long
    fun double(column: Int): Double
}

data class EntityRecord(
    val id: Long = 0,
    val source: String,
    val sourceId: String,
    val name: String,
    val normalizedName: String = EntityTextPolicy.normalizeName(name),
    val kind: String,
    val categories: List<String> = emptyList(),
    val tags: List<String> = emptyList(),
    val aliases: List<String> = emptyList(),
    val popularity: Double = 0.5,
    val releaseYear: Int? = null,
    val startYear: Int? = null,
    val extra: String = "",
    val lastSynced: Long = 0,
)

data class EntityRelation(
    val subjectId: Long,
    val predicate: String,
    val objectId: Long,
    val weight: Double = 0.5,
)

data class EntityMatch(
    val entity: EntityRecord,
    /** FTS5 bm25 score: more negative = better match. */
    val bm25: Double,
)

data class EntityNeighbor(
    val entity: EntityRecord,
    val predicate: String,
    val weight: Double,
)

/**
 * Filter for an indexed `(popularity, release_year)` entity bucket. `releaseYear` bounds are
 * ignored when [requireNullReleaseYear] is true.
 */
data class EntityBucketQuery(
    val kinds: Collection<String> = emptyList(),
    val minPopularity: Double = 0.0,
    val maxPopularity: Double = 1.0,
    val maxPopularityInclusive: Boolean = true,
    val minReleaseYear: Int? = null,
    val maxReleaseYear: Int? = null,
    val requireNullReleaseYear: Boolean = false,
)

data class SyncState(
    val source: String,
    val cursor: String = "",
    val lastSyncedAt: Long = 0,
    val nextAllowedAt: Long = 0,
    val status: String = "idle",
    val error: String = "",
    val updatedAt: Long = 0,
)

data class SyncQuota(
    val source: String,
    val window: String,
    val used: Int = 0,
    val limit: Int = 0,
    val resetAt: Long = 0,
)

/** Schema, sync metadata and entity/relation queries for the knowledge graph. */
object EntityGraphSchema {
    const val VERSION: Int = 1

    /** Exact FTS sync triggers; also recreated after seed bulk import. */
    val FTS_TRIGGER_STATEMENTS: List<String> = listOf(
        """
        CREATE TRIGGER IF NOT EXISTS entities_ai AFTER INSERT ON entities BEGIN
            INSERT INTO entities_fts(rowid, name, aliases, tags, categories)
            VALUES (new.id, new.name, new.aliases, new.tags, new.categories);
        END
        """.trimIndent(),
        """
        CREATE TRIGGER IF NOT EXISTS entities_ad AFTER DELETE ON entities BEGIN
            INSERT INTO entities_fts(entities_fts, rowid, name, aliases, tags, categories)
            VALUES ('delete', old.id, old.name, old.aliases, old.tags, old.categories);
        END
        """.trimIndent(),
        """
        CREATE TRIGGER IF NOT EXISTS entities_au AFTER UPDATE ON entities BEGIN
            INSERT INTO entities_fts(entities_fts, rowid, name, aliases, tags, categories)
            VALUES ('delete', old.id, old.name, old.aliases, old.tags, old.categories);
            INSERT INTO entities_fts(rowid, name, aliases, tags, categories)
            VALUES (new.id, new.name, new.aliases, new.tags, new.categories);
        END
        """.trimIndent(),
    )

    val FTS_TRIGGER_DROP_STATEMENTS: List<String> = listOf(
        "DROP TRIGGER IF EXISTS entities_ai",
        "DROP TRIGGER IF EXISTS entities_ad",
        "DROP TRIGGER IF EXISTS entities_au",
    )

    /** Secondary indexes recreated after a fresh-database bulk seed insert. */
    val SECONDARY_INDEX_DROP_STATEMENTS: List<String> = listOf(
        "DROP INDEX IF EXISTS idx_entities_kind_name",
        "DROP INDEX IF EXISTS idx_entities_kind",
        "DROP INDEX IF EXISTS idx_entities_popularity",
        "DROP INDEX IF EXISTS idx_entities_release_year",
        "DROP INDEX IF EXISTS idx_entities_popularity_year",
        "DROP INDEX IF EXISTS idx_entities_kind_popularity_year",
        "DROP INDEX IF EXISTS idx_entities_start_year",
        "DROP INDEX IF EXISTS idx_entities_source",
        "DROP INDEX IF EXISTS idx_entities_normalized_name",
        "DROP INDEX IF EXISTS idx_relations_subject",
        "DROP INDEX IF EXISTS idx_relations_object",
        "DROP INDEX IF EXISTS idx_relations_predicate",
        "DROP INDEX IF EXISTS idx_relations_subject_predicate",
        "DROP INDEX IF EXISTS idx_relations_object_predicate",
    )

    val SECONDARY_INDEX_STATEMENTS: List<String> = listOf(
        "CREATE UNIQUE INDEX IF NOT EXISTS idx_entities_kind_name ON entities(kind, normalized_name)",
        "CREATE INDEX IF NOT EXISTS idx_entities_kind ON entities(kind)",
        "CREATE INDEX IF NOT EXISTS idx_entities_popularity ON entities(popularity)",
        "CREATE INDEX IF NOT EXISTS idx_entities_release_year ON entities(release_year)",
        "CREATE INDEX IF NOT EXISTS idx_entities_popularity_year ON entities(popularity, release_year)",
        "CREATE INDEX IF NOT EXISTS idx_entities_kind_popularity_year ON entities(kind, popularity, release_year)",
        "CREATE INDEX IF NOT EXISTS idx_entities_start_year ON entities(start_year)",
        "CREATE INDEX IF NOT EXISTS idx_entities_source ON entities(source, source_id)",
        "CREATE INDEX IF NOT EXISTS idx_entities_normalized_name ON entities(normalized_name)",
        "CREATE INDEX IF NOT EXISTS idx_relations_subject ON relations(subject_id)",
        "CREATE INDEX IF NOT EXISTS idx_relations_object ON relations(object_id)",
        "CREATE INDEX IF NOT EXISTS idx_relations_predicate ON relations(predicate)",
        "CREATE INDEX IF NOT EXISTS idx_relations_subject_predicate ON relations(subject_id, predicate)",
        "CREATE INDEX IF NOT EXISTS idx_relations_object_predicate ON relations(object_id, predicate)",
    )

    val STATEMENTS: List<String> = listOf(
        """
        CREATE TABLE IF NOT EXISTS meta (
            key TEXT PRIMARY KEY NOT NULL,
            value TEXT NOT NULL
        )
        """.trimIndent(),
        """
        CREATE TABLE IF NOT EXISTS entities (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            source TEXT NOT NULL DEFAULT '',
            source_id TEXT NOT NULL DEFAULT '',
            name TEXT NOT NULL,
            normalized_name TEXT NOT NULL,
            kind TEXT NOT NULL,
            categories TEXT NOT NULL DEFAULT '',
            tags TEXT NOT NULL DEFAULT '',
            aliases TEXT NOT NULL DEFAULT '',
            popularity REAL NOT NULL DEFAULT 0.5,
            release_year INTEGER,
            start_year INTEGER,
            extra TEXT NOT NULL DEFAULT '',
            last_synced INTEGER NOT NULL DEFAULT 0
        )
        """.trimIndent(),
        "CREATE UNIQUE INDEX IF NOT EXISTS idx_entities_kind_name ON entities(kind, normalized_name)",
        "CREATE INDEX IF NOT EXISTS idx_entities_kind ON entities(kind)",
        "CREATE INDEX IF NOT EXISTS idx_entities_popularity ON entities(popularity)",
        "CREATE INDEX IF NOT EXISTS idx_entities_release_year ON entities(release_year)",
        "CREATE INDEX IF NOT EXISTS idx_entities_popularity_year ON entities(popularity, release_year)",
        "CREATE INDEX IF NOT EXISTS idx_entities_kind_popularity_year ON entities(kind, popularity, release_year)",
        "CREATE INDEX IF NOT EXISTS idx_entities_start_year ON entities(start_year)",
        "CREATE INDEX IF NOT EXISTS idx_entities_source ON entities(source, source_id)",
        "CREATE INDEX IF NOT EXISTS idx_entities_normalized_name ON entities(normalized_name)",
        """
        CREATE TABLE IF NOT EXISTS relations (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            subject_id INTEGER NOT NULL REFERENCES entities(id) ON DELETE CASCADE,
            predicate TEXT NOT NULL,
            object_id INTEGER NOT NULL REFERENCES entities(id) ON DELETE CASCADE,
            weight REAL NOT NULL DEFAULT 0.5,
            UNIQUE(subject_id, predicate, object_id)
        )
        """.trimIndent(),
        "CREATE INDEX IF NOT EXISTS idx_relations_subject ON relations(subject_id)",
        "CREATE INDEX IF NOT EXISTS idx_relations_object ON relations(object_id)",
        "CREATE INDEX IF NOT EXISTS idx_relations_predicate ON relations(predicate)",
        "CREATE INDEX IF NOT EXISTS idx_relations_subject_predicate ON relations(subject_id, predicate)",
        "CREATE INDEX IF NOT EXISTS idx_relations_object_predicate ON relations(object_id, predicate)",
        """
        CREATE VIRTUAL TABLE IF NOT EXISTS entities_fts USING fts5(
            name,
            aliases,
            tags,
            categories,
            content='entities',
            content_rowid='id',
            tokenize='unicode61 remove_diacritics 2'
        )
        """.trimIndent(),
    ) + FTS_TRIGGER_STATEMENTS + listOf(
        """
        CREATE TABLE IF NOT EXISTS sync_state (
            source TEXT PRIMARY KEY NOT NULL,
            cursor TEXT NOT NULL DEFAULT '',
            last_synced_at INTEGER NOT NULL DEFAULT 0,
            next_allowed_at INTEGER NOT NULL DEFAULT 0,
            status TEXT NOT NULL DEFAULT 'idle',
            error TEXT NOT NULL DEFAULT '',
            updated_at INTEGER NOT NULL DEFAULT 0
        )
        """.trimIndent(),
        """
        CREATE TABLE IF NOT EXISTS sync_quotas (
            source TEXT NOT NULL,
            window TEXT NOT NULL,
            used INTEGER NOT NULL DEFAULT 0,
            limit_count INTEGER NOT NULL DEFAULT 0,
            reset_at INTEGER NOT NULL DEFAULT 0,
            PRIMARY KEY(source, window)
        )
        """.trimIndent(),
    )
}

class EntityGraphCore(private val db: GraphSqlDriver) {

    /** Wall time of the most recent [initialize] call, including schema/index ensure. */
    @Volatile
    var lastInitializeMs: Long = 0L
        private set

    /** Portion of [lastInitializeMs] spent in `CREATE [UNIQUE] INDEX IF NOT EXISTS`. */
    @Volatile
    var lastIndexEnsureMs: Long = 0L
        private set

    /** Process-wide bucket counts (invalidated on any entity write/import reset). */
    private val bucketCountCache = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** Drops process-wide bucket-count cache on memory pressure. */
    fun clearMemoryCaches() {
        bucketCountCache.clear()
    }

    fun initialize() {
        bucketCountCache.clear()
        val startedAt = System.nanoTime()
        var indexNanos = 0L
        db.exec("PRAGMA foreign_keys = ON")
        db.exec("PRAGMA journal_mode = WAL")
        // Phase 8.0a: bound the connection's RAM footprint at runtime.
        // The importer temporarily raises cache_size/temp_store/WAL for a fast
        // cold import and restores these runtime values afterwards.
        db.exec("PRAGMA cache_size = -8000")
        db.exec("PRAGMA mmap_size = 0")
        db.exec("PRAGMA temp_store = FILE")
        for (statement in EntityGraphSchema.STATEMENTS) {
            val statementStart = System.nanoTime()
            db.exec(statement)
            if (isIndexStatement(statement)) {
                indexNanos += (System.nanoTime() - statementStart).coerceAtLeast(0L)
            }
        }
        if (meta("schema_version") == null) {
            setMeta("schema_version", EntityGraphSchema.VERSION.toString())
        }
        lastInitializeMs = ((System.nanoTime() - startedAt).coerceAtLeast(0L) / 1_000_000L)
        lastIndexEnsureMs = (indexNanos.coerceAtLeast(0L) / 1_000_000L)
    }

    private fun isIndexStatement(sql: String): Boolean {
        val trimmed = sql.trimStart()
        return trimmed.startsWith("CREATE INDEX", ignoreCase = true) ||
            trimmed.startsWith("CREATE UNIQUE INDEX", ignoreCase = true)
    }

    /** Cheap readiness probe: true when at least one entity row is queryable. */
    fun hasEntities(): Boolean {
        var found = false
        db.query("SELECT 1 FROM entities LIMIT 1") { _ -> found = true }
        return found
    }

    fun meta(key: String): String? {
        var result: String? = null
        db.query("SELECT value FROM meta WHERE key = ?", { it.text(1, key) }) { row ->
            result = row.text(0)
        }
        return result
    }

    fun setMeta(key: String, value: String) {
        db.execute(
            "INSERT INTO meta(key, value) VALUES (?, ?) " +
                "ON CONFLICT(key) DO UPDATE SET value = excluded.value",
        ) {
            it.text(1, key)
            it.text(2, value)
        }
    }

    fun deleteMeta(key: String) {
        db.execute("DELETE FROM meta WHERE key = ?") { it.text(1, key) }
    }

    /** Inserts or updates one entity keyed by (kind, normalized_name). Returns its id. */
    fun upsertEntity(record: EntityRecord, nowMs: Long = record.lastSynced): Long {
        val normalized = EntityTextPolicy.normalizeName(record.normalizedName.ifBlank { record.name })
        require(normalized.isNotEmpty()) { "Entity name cannot be blank" }
        val kind = record.kind.ifBlank { EntityKinds.OTHER }
        db.execute(
            """
            INSERT INTO entities(
                source, source_id, name, normalized_name, kind, categories, tags,
                aliases, popularity, release_year, start_year, extra, last_synced
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(kind, normalized_name) DO UPDATE SET
                source = excluded.source,
                source_id = excluded.source_id,
                name = excluded.name,
                categories = excluded.categories,
                tags = excluded.tags,
                aliases = excluded.aliases,
                popularity = excluded.popularity,
                release_year = COALESCE(excluded.release_year, entities.release_year),
                start_year = COALESCE(excluded.start_year, entities.start_year),
                extra = excluded.extra,
                last_synced = excluded.last_synced
            """.trimIndent(),
        ) {
            it.text(1, record.source)
            it.text(2, record.sourceId)
            it.text(3, record.name.trim().take(EntityTextPolicy.MAX_NAME_CHARS))
            it.text(4, normalized)
            it.text(5, kind)
            it.text(6, EntityTextPolicy.encodeList(record.categories))
            it.text(7, EntityTextPolicy.encodeList(record.tags))
            it.text(8, EntityTextPolicy.encodeList(record.aliases))
            it.double(9, record.popularity.coerceIn(0.0, 1.0))
            if (record.releaseYear == null) it.nullValue(10) else it.long(10, record.releaseYear.toLong())
            if (record.startYear == null) it.nullValue(11) else it.long(11, record.startYear.toLong())
            it.text(12, record.extra.take(512))
            it.long(13, nowMs.coerceAtLeast(0))
        }
        var id = 0L
        db.query(
            "SELECT id FROM entities WHERE kind = ? AND normalized_name = ?",
            {
                it.text(1, kind)
                it.text(2, normalized)
            },
        ) { row -> id = row.long(0) }
        bucketCountCache.clear()
        return id
    }

    fun entityById(id: Long): EntityRecord? {
        var result: EntityRecord? = null
        db.query("$ENTITY_SELECT WHERE id = ?", { it.long(1, id) }) { row ->
            result = readEntity(row, 0)
        }
        return result
    }

    /** Exact normalized-name lookup (uses idx_entities_normalized_name). */
    fun entitiesByNormalizedName(rawName: String, limit: Int = 32): List<EntityRecord> {
        val normalized = EntityTextPolicy.normalizeName(rawName)
        if (normalized.isEmpty()) return emptyList()
        val out = ArrayList<EntityRecord>()
        db.query(
            normalizedNameLookupSql(),
            {
                it.text(1, normalized)
                it.long(2, limit.coerceIn(1, 200).toLong())
            },
        ) { row ->
            out += readEntity(row, 0)
        }
        return out
    }

    private fun normalizedNameLookupSql(): String =
        "$ENTITY_SELECT WHERE normalized_name = ? " +
            "ORDER BY popularity DESC, kind ASC, id ASC LIMIT ?"

    /** `EXPLAIN QUERY PLAN` diagnostics for the exact normalized-name lookup query. */
    fun explainNormalizedNameLookupPlan(rawName: String = "minecraft"): List<String> {
        val plan = ArrayList<String>()
        db.query("EXPLAIN QUERY PLAN ${normalizedNameLookupSql()}", {
            it.text(1, EntityTextPolicy.normalizeName(rawName))
            it.long(2, 8L)
        }) { row ->
            plan += row.text(3)
        }
        return plan
    }

    /** Outgoing relations from [entityId] (subject -> object) over optional predicates. */
    fun outgoingNeighbors(
        entityId: Long,
        limit: Int = 50,
        predicates: Collection<String> = emptyList(),
    ): List<EntityNeighbor> {
        val cleanPredicates = predicates.map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        val sql = outgoingNeighborsSql(cleanPredicates)
        val out = ArrayList<EntityNeighbor>()
        db.query(sql, { bind ->
            bind.long(1, entityId)
            var index = 2
            for (predicate in cleanPredicates) bind.text(index++, predicate)
            bind.long(index, limit.coerceIn(1, 500).toLong())
        }) { row ->
            out += EntityNeighbor(
                entity = readEntity(row, 0),
                predicate = row.text(14),
                weight = row.double(15),
            )
        }
        return out
    }

    private fun outgoingNeighborsSql(cleanPredicates: List<String>): String {
        val predicateClause = if (cleanPredicates.isEmpty()) {
            ""
        } else {
            " AND r.predicate IN (${cleanPredicates.joinToString(",") { "?" }})"
        }
        return """
            SELECT e.id, e.source, e.source_id, e.name, e.normalized_name, e.kind,
                   e.categories, e.tags, e.aliases, e.popularity, e.release_year,
                   e.start_year, e.extra, e.last_synced,
                   r.predicate, r.weight
            FROM relations r INDEXED BY idx_relations_subject_predicate
            JOIN entities e ON e.id = r.object_id
            WHERE r.subject_id = ?$predicateClause
            ORDER BY r.weight DESC, e.popularity DESC, e.name COLLATE NOCASE ASC, e.id ASC
            LIMIT ?
        """.trimIndent()
    }

    /** `EXPLAIN QUERY PLAN` diagnostics for the exact outgoing relation traversal. */
    fun explainOutgoingNeighborPlan(
        predicates: Collection<String> = listOf("genre", "developer"),
    ): List<String> {
        val clean = predicates.map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        val plan = ArrayList<String>()
        db.query("EXPLAIN QUERY PLAN ${outgoingNeighborsSql(clean)}", { bind ->
            bind.long(1, 1L)
            var index = 2
            for (predicate in clean) bind.text(index++, predicate)
            bind.long(index, 8L)
        }) { row ->
            plan += row.text(3)
        }
        return plan
    }

    /**
     * Reverse traversal: entities whose relation points at [hubId] (object_id = hub).
     * Uses idx_relations_object_predicate so hub expansion stays bounded and fast.
     */
    fun siblingsByObject(
        hubId: Long,
        excludeEntityId: Long,
        kinds: Collection<String> = emptyList(),
        predicates: Collection<String> = emptyList(),
        limit: Int = 50,
    ): List<EntityNeighbor> {
        val cleanKinds = kinds.map { it.trim() }.filter { it.isNotEmpty() }
        val cleanPredicates = predicates.map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        val sql = siblingsByObjectSql(cleanKinds, cleanPredicates)
        val out = ArrayList<EntityNeighbor>()
        db.query(sql, { bind ->
            bind.long(1, hubId)
            bind.long(2, excludeEntityId)
            var index = 3
            for (kind in cleanKinds) bind.text(index++, kind)
            for (predicate in cleanPredicates) bind.text(index++, predicate)
            bind.long(index, limit.coerceIn(1, 500).toLong())
        }) { row ->
            out += EntityNeighbor(
                entity = readEntity(row, 0),
                predicate = row.text(14),
                weight = row.double(15),
            )
        }
        return out
    }

    private fun siblingsByObjectSql(
        cleanKinds: List<String>,
        cleanPredicates: List<String>,
    ): String {
        val kindClause = if (cleanKinds.isEmpty()) {
            ""
        } else {
            " AND e.kind IN (${cleanKinds.joinToString(",") { "?" }})"
        }
        val predicateClause = if (cleanPredicates.isEmpty()) {
            ""
        } else {
            " AND r.predicate IN (${cleanPredicates.joinToString(",") { "?" }})"
        }
        return """
            SELECT e.id, e.source, e.source_id, e.name, e.normalized_name, e.kind,
                   e.categories, e.tags, e.aliases, e.popularity, e.release_year,
                   e.start_year, e.extra, e.last_synced,
                   r.predicate, r.weight
            FROM relations r INDEXED BY idx_relations_object_predicate
            JOIN entities e ON e.id = r.subject_id
            WHERE r.object_id = ? AND r.subject_id != ?$kindClause$predicateClause
            ORDER BY r.weight DESC, e.popularity DESC, e.name COLLATE NOCASE ASC, e.id ASC
            LIMIT ?
        """.trimIndent()
    }

    /** `EXPLAIN QUERY PLAN` diagnostics for the exact sibling/object traversal. */
    fun explainSiblingByObjectPlan(
        kinds: Collection<String> = listOf(EntityKinds.GAME),
        predicates: Collection<String> = listOf("genre"),
    ): List<String> {
        val cleanKinds = kinds.map { it.trim() }.filter { it.isNotEmpty() }
        val cleanPredicates = predicates.map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        val plan = ArrayList<String>()
        db.query(
            "EXPLAIN QUERY PLAN ${siblingsByObjectSql(cleanKinds, cleanPredicates)}",
            { bind ->
                bind.long(1, 2L)
                bind.long(2, 1L)
                var index = 3
                for (kind in cleanKinds) bind.text(index++, kind)
                for (predicate in cleanPredicates) bind.text(index++, predicate)
                bind.long(index, 8L)
            },
        ) { row ->
            plan += row.text(3)
        }
        return plan
    }

    /** Incoming relation count for a hub (uses idx_relations_object_predicate). */
    fun incomingRelationCount(
        objectId: Long,
        predicates: Collection<String> = emptyList(),
    ): Int {
        val cleanPredicates = predicates.map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        val predicateClause = if (cleanPredicates.isEmpty()) {
            ""
        } else {
            " AND predicate IN (${cleanPredicates.joinToString(",") { "?" }})"
        }
        var count = 0
        db.query(
            "SELECT COUNT(*) FROM relations INDEXED BY idx_relations_object_predicate " +
                "WHERE object_id = ?$predicateClause",
            { bind ->
                bind.long(1, objectId)
                var index = 2
                for (predicate in cleanPredicates) bind.text(index++, predicate)
            },
        ) { row ->
            count = row.long(0).toInt()
        }
        return count
    }

    fun insertRelation(
        subjectId: Long,
        predicate: String,
        objectId: Long,
        weight: Double = 0.5,
    ) {
        val cleanPredicate = predicate.trim().lowercase().ifBlank { "related_to" }
        db.execute(
            """
            INSERT INTO relations(subject_id, predicate, object_id, weight)
            VALUES (?, ?, ?, ?)
            ON CONFLICT(subject_id, predicate, object_id) DO UPDATE SET
                weight = excluded.weight
            """.trimIndent(),
        ) {
            it.long(1, subjectId)
            it.text(2, cleanPredicate)
            it.long(3, objectId)
            it.double(4, weight.coerceIn(0.0, 1.0))
        }
    }

    /** FTS5 BM25 search over name/aliases/tags/categories. */
    fun searchEntities(
        query: String,
        limit: Int = 20,
        kinds: Collection<String> = emptyList(),
        minPopularity: Double = 0.0,
        maxPopularity: Double = 1.0,
    ): List<EntityMatch> {
        val fts = EntityTextPolicy.ftsQuery(query) ?: return emptyList()
        val cap = limit.coerceIn(1, 200)
        val cleanKinds = kinds.map { it.trim() }.filter { it.isNotEmpty() }
        val kindClause = if (cleanKinds.isEmpty()) {
            ""
        } else {
            " AND e.kind IN (${cleanKinds.joinToString(",") { "?" }})"
        }
        val sql = """
            SELECT e.id, e.source, e.source_id, e.name, e.normalized_name, e.kind,
                   e.categories, e.tags, e.aliases, e.popularity, e.release_year,
                   e.start_year, e.extra, e.last_synced,
                   bm25(entities_fts) AS rank
            FROM entities_fts
            CROSS JOIN entities e ON e.id = entities_fts.rowid
            WHERE entities_fts MATCH ?
              AND e.popularity >= ? AND e.popularity <= ?$kindClause
            ORDER BY rank ASC, e.popularity DESC, e.name COLLATE NOCASE ASC
            LIMIT ?
        """.trimIndent()
        val out = ArrayList<EntityMatch>()
        db.query(sql, { bind ->
            bind.text(1, fts)
            bind.double(2, minPopularity.coerceIn(0.0, 1.0))
            bind.double(3, maxPopularity.coerceIn(0.0, 1.0))
            var index = 4
            for (kind in cleanKinds) {
                bind.text(index++, kind)
            }
            bind.long(index, cap.toLong())
        }) { row ->
            out += EntityMatch(
                entity = readEntity(row, 0),
                bm25 = row.double(14),
            )
        }
        return out
    }

    /** One-hop relations in either direction, strongest first. */
    fun neighbors(entityId: Long, limit: Int = 50, predicates: Collection<String> = emptyList()): List<EntityNeighbor> {
        val cleanPredicates = predicates.map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        val predicateClause = if (cleanPredicates.isEmpty()) {
            ""
        } else {
            " AND r.predicate IN (${cleanPredicates.joinToString(",") { "?" }})"
        }
        val sql = """
            SELECT e.id, e.source, e.source_id, e.name, e.normalized_name, e.kind,
                   e.categories, e.tags, e.aliases, e.popularity, e.release_year,
                   e.start_year, e.extra, e.last_synced,
                   r.predicate, r.weight
            FROM relations r
            JOIN entities e ON e.id = CASE WHEN r.subject_id = ? THEN r.object_id ELSE r.subject_id END
            WHERE (r.subject_id = ? OR r.object_id = ?)$predicateClause
            ORDER BY r.weight DESC, e.popularity DESC, e.name COLLATE NOCASE ASC
            LIMIT ?
        """.trimIndent()
        val out = ArrayList<EntityNeighbor>()
        db.query(sql, { bind ->
            bind.long(1, entityId)
            bind.long(2, entityId)
            bind.long(3, entityId)
            var index = 4
            for (predicate in cleanPredicates) bind.text(index++, predicate)
            bind.long(index, limit.coerceIn(1, 500).toLong())
        }) { row ->
            out += EntityNeighbor(
                entity = readEntity(row, 0),
                predicate = row.text(14),
                weight = row.double(15),
            )
        }
        return out
    }

    fun loadSyncState(source: String): SyncState? {
        var state: SyncState? = null
        db.query(
            "SELECT source, cursor, last_synced_at, next_allowed_at, status, error, updated_at " +
                "FROM sync_state WHERE source = ?",
            { it.text(1, source) },
        ) { row ->
            state = SyncState(
                source = row.text(0),
                cursor = row.text(1),
                lastSyncedAt = row.long(2),
                nextAllowedAt = row.long(3),
                status = row.text(4),
                error = row.text(5),
                updatedAt = row.long(6),
            )
        }
        return state
    }

    fun saveSyncState(state: SyncState) {
        db.execute(
            """
            INSERT INTO sync_state(source, cursor, last_synced_at, next_allowed_at, status, error, updated_at)
            VALUES (?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(source) DO UPDATE SET
                cursor = excluded.cursor,
                last_synced_at = excluded.last_synced_at,
                next_allowed_at = excluded.next_allowed_at,
                status = excluded.status,
                error = excluded.error,
                updated_at = excluded.updated_at
            """.trimIndent(),
        ) {
            it.text(1, state.source)
            it.text(2, state.cursor)
            it.long(3, state.lastSyncedAt.coerceAtLeast(0))
            it.long(4, state.nextAllowedAt.coerceAtLeast(0))
            it.text(5, state.status)
            it.text(6, state.error.take(500))
            it.long(7, state.updatedAt.coerceAtLeast(0))
        }
    }

    fun deleteSyncState(source: String) {
        db.execute("DELETE FROM sync_state WHERE source = ?") { it.text(1, source) }
    }

    fun loadQuota(source: String, window: String): SyncQuota? {
        var quota: SyncQuota? = null
        db.query(
            "SELECT source, window, used, limit_count, reset_at FROM sync_quotas " +
                "WHERE source = ? AND window = ?",
            {
                it.text(1, source)
                it.text(2, window)
            },
        ) { row ->
            quota = SyncQuota(
                source = row.text(0),
                window = row.text(1),
                used = row.long(2).toInt(),
                limit = row.long(3).toInt(),
                resetAt = row.long(4),
            )
        }
        return quota
    }

    fun saveQuota(quota: SyncQuota) {
        db.execute(
            """
            INSERT INTO sync_quotas(source, window, used, limit_count, reset_at)
            VALUES (?, ?, ?, ?, ?)
            ON CONFLICT(source, window) DO UPDATE SET
                used = excluded.used,
                limit_count = excluded.limit_count,
                reset_at = excluded.reset_at
            """.trimIndent(),
        ) {
            it.text(1, quota.source)
            it.text(2, quota.window)
            it.long(3, quota.used.coerceAtLeast(0).toLong())
            it.long(4, quota.limit.coerceAtLeast(0).toLong())
            it.long(5, quota.resetAt.coerceAtLeast(0))
        }
    }

    fun countEntities(): Long {
        var count = 0L
        db.query("SELECT COUNT(*) FROM entities") { row -> count = row.long(0) }
        return count
    }

    fun countRelations(): Long {
        var count = 0L
        db.query("SELECT COUNT(*) FROM relations") { row -> count = row.long(0) }
        return count
    }

    fun countEntitiesByKind(): Map<String, Long> {
        val counts = LinkedHashMap<String, Long>()
        db.query("SELECT kind, COUNT(*) FROM entities GROUP BY kind ORDER BY kind") { row ->
            counts[row.text(0)] = row.long(1)
        }
        return counts
    }

    /**
     * Counts entities in a popularity/release-year bucket via the matching covering index.
     * Single-kind queries use `idx_entities_kind_popularity_year`; multi/unfiltered-kind queries
     * use `idx_entities_popularity_year`, so 402k-row samples never fall back to a full scan.
     */
    /** Diagnostics: cumulative bucket-count/sample SQL calls and wall time. */
    @Volatile var bucketCountQueries: Long = 0L
        private set
    @Volatile var bucketSampleQueries: Long = 0L
        private set
    @Volatile var bucketCountNanos: Long = 0L
        private set
    @Volatile var bucketSampleNanos: Long = 0L
        private set

    fun countEntitiesInBucket(query: EntityBucketQuery): Long {
        val bucket = normalizeBucket(query) ?: return 0L
        val sql = bucketCountSql(bucket)
        val cacheKey = buildString {
            append(sql)
            append('|'); append(bucket.kinds.joinToString(","))
            append('|'); append(bucket.minPopularity)
            append('|'); append(bucket.maxPopularity)
            append('|'); append(bucket.maxPopularityInclusive)
            append('|'); append(bucket.minReleaseYear)
            append('|'); append(bucket.maxReleaseYear)
            append('|'); append(bucket.requireNullReleaseYear)
        }
        bucketCountCache[cacheKey]?.let {
            bucketCountQueries++
            return it
        }
        val started = System.nanoTime()
        var count = 0L
        db.query(sql, { bind -> bindBucketWhere(bind, bucket, 1) }) { row ->
            count = row.long(0)
        }
        bucketCountQueries++
        bucketCountNanos += (System.nanoTime() - started).coerceAtLeast(0L)
        if (bucketCountCache.size < 512) bucketCountCache[cacheKey] = count
        return count
    }

    /** Fetches an indexed slice of entities from a bucket, ordered for stable offsets. */
    fun sampleEntitiesInBucket(
        query: EntityBucketQuery,
        limit: Int = 32,
        offset: Long = 0L,
    ): List<EntityRecord> {
        val bucket = normalizeBucket(query) ?: return emptyList()
        val cap = limit.coerceIn(1, 500)
        val start = offset.coerceAtLeast(0L)
        val out = ArrayList<EntityRecord>(cap)
        val started = System.nanoTime()
        db.query(bucketSampleSql(bucket), { bind ->
            val next = bindBucketWhere(bind, bucket, 1)
            bind.long(next, cap.toLong())
            bind.long(next + 1, start)
        }) { row ->
            out += readEntity(row, 0)
        }
        bucketSampleQueries++
        bucketSampleNanos += (System.nanoTime() - started).coerceAtLeast(0L)
        return out
    }

    /** `EXPLAIN QUERY PLAN` diagnostics for the indexed bucket-sampling query. */
    fun explainBucketSamplePlan(query: EntityBucketQuery): List<String> {
        val bucket = normalizeBucket(query) ?: return emptyList()
        val plan = ArrayList<String>()
        db.query("EXPLAIN QUERY PLAN ${bucketSampleSql(bucket)}", { bind ->
            val next = bindBucketWhere(bind, bucket, 1)
            bind.long(next, 8L)
            bind.long(next + 1, 0L)
        }) { row ->
            plan += row.text(3)
        }
        return plan
    }

    /** `EXPLAIN QUERY PLAN` diagnostics for the indexed bucket-count query. */
    fun explainBucketCountPlan(query: EntityBucketQuery): List<String> {
        val bucket = normalizeBucket(query) ?: return emptyList()
        val plan = ArrayList<String>()
        db.query("EXPLAIN QUERY PLAN ${bucketCountSql(bucket)}", { bind ->
            bindBucketWhere(bind, bucket, 1)
        }) { row ->
            plan += row.text(3)
        }
        return plan
    }

    private data class NormalizedBucket(
        val kinds: List<String>,
        val minPopularity: Double,
        val maxPopularity: Double,
        val maxPopularityInclusive: Boolean,
        val minReleaseYear: Int?,
        val maxReleaseYear: Int?,
        val requireNullReleaseYear: Boolean,
    )

    private fun normalizeBucket(query: EntityBucketQuery): NormalizedBucket? {
        val min = if (query.minPopularity.isFinite()) query.minPopularity.coerceIn(0.0, 1.0) else 0.0
        val max = if (query.maxPopularity.isFinite()) query.maxPopularity.coerceIn(0.0, 1.0) else 1.0
        if (min > max || (min == max && !query.maxPopularityInclusive)) return null
        val minYear = query.minReleaseYear
        val maxYear = query.maxReleaseYear
        if (!query.requireNullReleaseYear && minYear != null && maxYear != null && minYear > maxYear) {
            return null
        }
        return NormalizedBucket(
            kinds = query.kinds.map { it.trim() }.filter { it.isNotEmpty() }.distinct(),
            minPopularity = min,
            maxPopularity = max,
            maxPopularityInclusive = query.maxPopularityInclusive,
            minReleaseYear = if (query.requireNullReleaseYear) null else minYear,
            maxReleaseYear = if (query.requireNullReleaseYear) null else maxYear,
            requireNullReleaseYear = query.requireNullReleaseYear,
        )
    }

    private fun bucketIndexName(bucket: NormalizedBucket): String =
        if (bucket.kinds.size == 1) {
            "idx_entities_kind_popularity_year"
        } else {
            "idx_entities_popularity_year"
        }

    private fun bucketWhereSql(bucket: NormalizedBucket): String {
        val clauses = ArrayList<String>()
        if (bucket.kinds.isNotEmpty()) {
            clauses += "kind IN (${bucket.kinds.joinToString(",") { "?" }})"
        }
        clauses += if (bucket.maxPopularityInclusive) {
            "popularity >= ? AND popularity <= ?"
        } else {
            "popularity >= ? AND popularity < ?"
        }
        if (bucket.requireNullReleaseYear) {
            clauses += "release_year IS NULL"
        } else {
            if (bucket.minReleaseYear != null) clauses += "release_year >= ?"
            if (bucket.maxReleaseYear != null) clauses += "release_year <= ?"
        }
        return clauses.joinToString(" AND ")
    }

    private fun bucketCountIndexName(bucket: NormalizedBucket): String =
        if (bucket.kinds.isEmpty()) {
            "idx_entities_popularity_year"
        } else {
            "idx_entities_kind_popularity_year"
        }

    private fun bucketCountSql(bucket: NormalizedBucket): String =
        "SELECT COUNT(*) FROM entities INDEXED BY ${bucketCountIndexName(bucket)} " +
            "WHERE ${bucketWhereSql(bucket)}"

    private fun bucketSampleSql(bucket: NormalizedBucket): String =
        "$ENTITY_SELECT INDEXED BY ${bucketIndexName(bucket)} " +
            "WHERE ${bucketWhereSql(bucket)} " +
            "ORDER BY popularity, release_year LIMIT ? OFFSET ?"

    private fun bindBucketWhere(bind: SqlBinder, bucket: NormalizedBucket, startIndex: Int): Int {
        var index = startIndex
        for (kind in bucket.kinds) bind.text(index++, kind)
        bind.double(index++, bucket.minPopularity)
        bind.double(index++, bucket.maxPopularity)
        if (!bucket.requireNullReleaseYear) {
            bucket.minReleaseYear?.let { bind.long(index++, it.toLong()) }
            bucket.maxReleaseYear?.let { bind.long(index++, it.toLong()) }
        }
        return index
    }

    fun deleteEntity(id: Long) {
        db.execute("DELETE FROM entities WHERE id = ?") { it.long(1, id) }
        bucketCountCache.clear()
    }

    fun clearAll() {
        bucketCountCache.clear()
        db.exec("DELETE FROM relations")
        db.exec("DELETE FROM entities")
        db.exec("DELETE FROM sync_state")
        db.exec("DELETE FROM sync_quotas")
    }

    /**
     * Best-effort WAL truncation so a large bulk import/reset does not leave a permanent
     * multi-megabyte `-wal` sidecar next to the database.
     */
    fun checkpointWal() {
        try {
            db.exec("PRAGMA wal_checkpoint(TRUNCATE)")
        } catch (_: Throwable) {
            // Checkpointing is housekeeping; callers keep their original result/error.
        }
    }

    /** Runs [block] inside a SQLite transaction, rolling back on failure. */
    fun <T> transaction(block: () -> T): T {
        db.lockExclusive()
        try {
            db.exec("BEGIN IMMEDIATE")
            return try {
                val result = block()
                db.exec("COMMIT")
                result
            } catch (error: Throwable) {
                try {
                    db.exec("ROLLBACK")
                } catch (_: Throwable) {
                    // Original failure wins.
                }
                throw error
            }
        } finally {
            db.unlockExclusive()
        }
    }

    private fun readEntity(row: SqlRow, offset: Int): EntityRecord {
        val releaseYear = if (row.isNull(offset + 10)) null else row.long(offset + 10).toInt()
        val startYear = if (row.isNull(offset + 11)) null else row.long(offset + 11).toInt()
        return EntityRecord(
            id = row.long(offset + 0),
            source = row.text(offset + 1),
            sourceId = row.text(offset + 2),
            name = row.text(offset + 3),
            normalizedName = row.text(offset + 4),
            kind = row.text(offset + 5),
            categories = EntityTextPolicy.decodeList(row.text(offset + 6)),
            tags = EntityTextPolicy.decodeList(row.text(offset + 7)),
            aliases = EntityTextPolicy.decodeList(row.text(offset + 8)),
            popularity = row.double(offset + 9),
            releaseYear = releaseYear,
            startYear = startYear,
            extra = row.text(offset + 12),
            lastSynced = row.long(offset + 13),
        )
    }

    private companion object {
        const val ENTITY_SELECT =
            "SELECT id, source, source_id, name, normalized_name, kind, categories, tags, " +
                "aliases, popularity, release_year, start_year, extra, last_synced FROM entities"
    }
}

/** JVM/Android wrapper over a SQLite connection. Host unit tests use the JDBC adapter. */
class EntityGraphDatabase private constructor(
    private val connection: SQLiteConnection,
) : AutoCloseable {
    private val driver = BundledConnectionDriver(connection)

    val core: EntityGraphCore = EntityGraphCore(driver).also { it.initialize() }

    val seedImporter: EntitySeedImporter by lazy { EntitySeedImporter(core, driver) }

    /** Streams the bundled seed asset on Dispatchers.IO; safe to call from the main thread. */
    suspend fun importBundledSeed(
        context: android.content.Context,
        nowMs: Long = System.currentTimeMillis(),
        onProgress: ((SeedImportPhase) -> Unit)? = null,
    ): SeedImportResult {
        val assets = context.applicationContext.assets
        return seedImporter.importOnIo(
            inputProvider = { assets.open(EntitySeedImporter.ASSET_NAME) },
            nowMs = nowMs,
            onProgress = onProgress,
        )
    }

    override fun close() {
        connection.close()
    }

    companion object {
        const val FILE_NAME: String = "entity_graph.db"

        fun open(file: File): EntityGraphDatabase {
            file.parentFile?.mkdirs()
            val connection = BundledSQLiteDriver().open(file.absolutePath)
            return EntityGraphDatabase(connection)
        }

        fun openInMemory(): EntityGraphDatabase =
            EntityGraphDatabase(BundledSQLiteDriver().open(":memory:"))

        fun openFor(context: android.content.Context): EntityGraphDatabase =
            open(context.getDatabasePath(FILE_NAME))
    }
}

private class BundledConnectionDriver(private val connection: SQLiteConnection) : GraphSqlDriver {
    private val lock = java.util.concurrent.locks.ReentrantLock()

    override fun lockExclusive() = lock.lock()
    override fun unlockExclusive() = lock.unlock()

    override fun exec(sql: String): Unit = lock.withLock {
        val statement = connection.prepare(sql)
        try {
            statement.step()
        } finally {
            statement.close()
        }
    }

    override fun execute(sql: String, bind: (SqlBinder) -> Unit): Unit = lock.withLock {
        val statement = connection.prepare(sql)
        try {
            bind(BundledBinder(statement))
            statement.step()
        } finally {
            statement.close()
        }
    }

    override fun query(sql: String, bind: (SqlBinder) -> Unit, read: (SqlRow) -> Unit): Unit = lock.withLock {
        val statement = connection.prepare(sql)
        try {
            bind(BundledBinder(statement))
            while (statement.step()) {
                read(BundledRow(statement))
            }
        } finally {
            statement.close()
        }
    }

    override fun prepare(sql: String): GraphStatement = lock.withLock {
        BundledGraphStatement(connection.prepare(sql), lock)
    }
}

private class BundledGraphStatement(
    private val statement: SQLiteStatement,
    private val lock: java.util.concurrent.locks.ReentrantLock,
) : GraphStatement {
    private inline fun <T> locked(block: () -> T): T {
        lock.lock()
        try {
            return block()
        } finally {
            lock.unlock()
        }
    }

    override fun reset() = locked { statement.reset() }
    override fun clearBindings() = locked { statement.clearBindings() }

    override fun bindText(index: Int, value: String?) = locked {
        if (value == null) statement.bindNull(index) else statement.bindText(index, value)
    }

    override fun bindLong(index: Int, value: Long) = locked { statement.bindLong(index, value) }
    override fun bindDouble(index: Int, value: Double) = locked { statement.bindDouble(index, value) }
    override fun bindNull(index: Int) = locked { statement.bindNull(index) }

    override fun step(): Boolean = locked { statement.step() }
    override fun isNull(column: Int): Boolean = locked { statement.isNull(column) }
    override fun getText(column: Int): String = locked {
        if (statement.isNull(column)) "" else statement.getText(column)
    }
    override fun getLong(column: Int): Long = locked {
        if (statement.isNull(column)) 0L else statement.getLong(column)
    }
    override fun getDouble(column: Int): Double = locked {
        if (statement.isNull(column)) 0.0 else statement.getDouble(column)
    }

    override fun close() = locked { statement.close() }
}

private class BundledBinder(private val statement: SQLiteStatement) : SqlBinder {
    override fun text(index: Int, value: String?) {
        if (value == null) statement.bindNull(index) else statement.bindText(index, value)
    }

    override fun long(index: Int, value: Long) {
        statement.bindLong(index, value)
    }

    override fun double(index: Int, value: Double) {
        statement.bindDouble(index, value)
    }

    override fun nullValue(index: Int) {
        statement.bindNull(index)
    }
}

private class BundledRow(private val statement: SQLiteStatement) : SqlRow {
    override fun isNull(column: Int): Boolean = statement.isNull(column)
    override fun text(column: Int): String = if (statement.isNull(column)) "" else statement.getText(column)
    override fun long(column: Int): Long = if (statement.isNull(column)) 0L else statement.getLong(column)
    override fun double(column: Int): Double = if (statement.isNull(column)) 0.0 else statement.getDouble(column)
}
