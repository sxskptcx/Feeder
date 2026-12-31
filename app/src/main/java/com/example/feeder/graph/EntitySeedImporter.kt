package com.example.feeder.graph

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

/** Streaming phases emitted while checking, importing and indexing the bundled entity seed. */
sealed interface SeedImportPhase {
    data object Idle : SeedImportPhase
    data object Checking : SeedImportPhase
    data class Importing(
        val entities: Int,
        val relations: Int,
        val totalEntities: Int,
        val totalRelations: Int,
    ) : SeedImportPhase
    data object IndexingFts : SeedImportPhase
    data object Complete : SeedImportPhase
    data class Failed(val reason: String) : SeedImportPhase
}

sealed interface SeedImportResult {
    data class AlreadyCurrent(
        val entityCount: Int,
        val relationCount: Int,
        val schemaVersion: Int,
        val contentSha256: String,
    ) : SeedImportResult

    data class Imported(
        val entityCount: Int,
        val relationCount: Int,
        val schemaVersion: Int,
        val contentSha256: String,
        val fileSha256: String,
        val durationMs: Long,
    ) : SeedImportResult

    data class Failed(
        val reason: String,
        val cause: Throwable? = null,
    ) : SeedImportResult
}

/**
 * Streaming importer for the gzip-compressed `FEEDER_ENTITY_SEED_V1` asset.
 *
 * The uncompressed payload is never buffered in memory: rows are read line by line into
 * batches (multi-row INSERTs under SQLite's variable limit), validated against the manifest
 * (counts + canonical content SHA-256), written inside a single transaction with the FTS sync
 * triggers temporarily dropped, then indexed in one FTS5 rebuild. The import uses bulk SQLite
 * pragmas (16 MB page cache, in-memory temp store, and `synchronous=OFF` only for a fresh/empty
 * database), restores all original pragmas in `finally`, and truncates the WAL with
 * `PRAGMA wal_checkpoint(TRUNCATE)` after commit. Any failure or cancellation rolls the whole
 * transaction back and leaves `meta` untouched.
 */
class EntitySeedImporter(
    private val core: EntityGraphCore,
    private val driver: GraphSqlDriver,
) {
    private val _phase = MutableStateFlow<SeedImportPhase>(SeedImportPhase.Idle)
    val phase: StateFlow<SeedImportPhase> = _phase.asStateFlow()

    /**
     * Blocking importer for host tests/background callers. For Android UI callers use
     * [importOnIo] (or `EntityGraphDatabase.importBundledSeed`), which switches to IO.
     */
    fun import(
        input: InputStream,
        nowMs: Long = System.currentTimeMillis(),
        onProgress: ((SeedImportPhase) -> Unit)? = null,
    ): SeedImportResult = importInternal({ input }, nowMs, onProgress) { }

    /** Runs the full streaming import on [Dispatchers.IO]; cancellation rolls back cleanly. */
    suspend fun importOnIo(
        inputProvider: () -> InputStream,
        nowMs: Long = System.currentTimeMillis(),
        onProgress: ((SeedImportPhase) -> Unit)? = null,
    ): SeedImportResult = withContext(Dispatchers.IO) {
        importInternal(inputProvider, nowMs, onProgress) {
            this.coroutineContext.ensureActive()
        }
    }

    private fun importInternal(
        inputProvider: () -> InputStream,
        nowMs: Long,
        onProgress: ((SeedImportPhase) -> Unit)?,
        checkpoint: () -> Unit,
    ): SeedImportResult {
        val startedAtNanos = System.nanoTime()
        publish(SeedImportPhase.Checking, onProgress)
        return try {
            val result = inputProvider().use { input ->
                streamAndImport(input, nowMs, onProgress, checkpoint, startedAtNanos)
            }
            publish(SeedImportPhase.Complete, onProgress)
            result
        } catch (error: CancellationException) {
            publish(SeedImportPhase.Failed("Cancelled"), onProgress)
            throw error
        } catch (error: Throwable) {
            val reason = error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName
            publish(SeedImportPhase.Failed(reason), onProgress)
            SeedImportResult.Failed(reason, error)
        }
    }

    private fun publish(phase: SeedImportPhase, onProgress: ((SeedImportPhase) -> Unit)?) {
        _phase.value = phase
        onProgress?.invoke(phase)
    }

    private fun streamAndImport(
        input: InputStream,
        nowMs: Long,
        onProgress: ((SeedImportPhase) -> Unit)?,
        checkpoint: () -> Unit,
        startedAtNanos: Long,
    ): SeedImportResult {
        val fileDigest = MessageDigest.getInstance("SHA-256")
        val digestInput = DigestInputStream(BufferedInputStream(input, BUFFER_BYTES), fileDigest)
        GZIPInputStream(digestInput, BUFFER_BYTES).use { gzip ->
            BufferedReader(InputStreamReader(gzip, Charsets.UTF_8), BUFFER_BYTES).use { reader ->
                val magic = reader.readLine() ?: throw SeedFormatException("Seed stream is empty")
                if (magic != MAGIC) {
                    throw SeedFormatException("Invalid seed magic: '${magic.take(40)}'")
                }
                val manifestLine = reader.readLine()
                    ?: throw SeedFormatException("Seed manifest line is missing")
                val manifest = parseManifest(manifestLine)

                if (isAlreadyCurrent(manifest)) {
                    return SeedImportResult.AlreadyCurrent(
                        entityCount = manifest.entityCount,
                        relationCount = manifest.relationCount,
                        schemaVersion = manifest.schemaVersion,
                        contentSha256 = manifest.contentSha256,
                    )
                }

                publish(
                    SeedImportPhase.Importing(
                        entities = 0,
                        relations = 0,
                        totalEntities = manifest.entityCount,
                        totalRelations = manifest.relationCount,
                    ),
                    onProgress,
                )
                return importRows(reader, manifest, fileDigest, nowMs, onProgress, checkpoint, startedAtNanos)
            }
        }
    }

    private fun isAlreadyCurrent(manifest: SeedManifest): Boolean =
        core.meta(META_SEED_SCHEMA_VERSION) == manifest.schemaVersion.toString() &&
            core.meta(META_SEED_CONTENT_SHA256) == manifest.contentSha256 &&
            core.countEntities() > 0

    private fun importRows(
        reader: BufferedReader,
        manifest: SeedManifest,
        fileDigest: MessageDigest,
        nowMs: Long,
        onProgress: ((SeedImportPhase) -> Unit)?,
        checkpoint: () -> Unit,
        startedAtNanos: Long,
    ): SeedImportResult {
        val seedIdToDbId = LongArray(manifest.entityCount + 1)
        val contentDigest = MessageDigest.getInstance("SHA-256")
        var entityCount = 0
        var relationCount = 0
        var expectedEntityId = 1L
        var seenRelation = false
        var hasRelation = false
        var lastSubject = 0L
        var lastPredicate = ""
        var lastObject = 0L
        var lastReportedRows = 0

        // Only a fresh/empty database may skip fsync during the bulk transaction. Upgrades keep
        // NORMAL so live-synced rows stay durable if the process dies mid-import.
        val freshDatabase = core.countEntities() == 0L && core.countRelations() == 0L
        val previousSynchronous = pragmaLong("synchronous", 1L).toInt()
        val previousCacheSize = pragmaLong("cache_size", -2000L)
        val previousTempStore = pragmaLong("temp_store", 0L).toInt()
        val previousAutoCheckpoint = pragmaLong("wal_autocheckpoint", 1000L).toInt()
        driver.exec("PRAGMA cache_size = -64000")
        driver.exec("PRAGMA temp_store = MEMORY")
        driver.exec("PRAGMA synchronous = ${if (freshDatabase) "OFF" else "NORMAL"}")
        // One explicit truncate checkpoint runs after commit; avoid a second automatic one.
        if (freshDatabase) driver.exec("PRAGMA wal_autocheckpoint = 0")

        val entityBatchLimit = ENTITY_BATCH_ROWS
        val relationBatchLimit = RELATION_BATCH_ROWS
        val listParseCache = HashMap<String, String>(4096)
        val freshOrder = FreshRelationOrder()
        val freshEntitySql = StringBuilder(FRESH_ENTITY_INSERT_PREFIX)
        val freshRelationSql = StringBuilder(FRESH_RELATION_INSERT_PREFIX)
        var freshEntityRows = 0
        var freshRelationRows = 0

        return try {
            val result = core.transaction {
                for (drop in EntityGraphSchema.FTS_TRIGGER_DROP_STATEMENTS) driver.exec(drop)
                if (freshDatabase) {
                    for (drop in EntityGraphSchema.SECONDARY_INDEX_DROP_STATEMENTS) driver.exec(drop)
                }

                val entityStatements = HashMap<Int, GraphStatement>()
                val relationStatements = HashMap<Int, GraphStatement>()
                val entityBatch = ArrayList<ParsedEntity>(entityBatchLimit)
                val relationBatch = ArrayList<ParsedRelation>(relationBatchLimit)

                fun statementFor(
                    cache: MutableMap<Int, GraphStatement>,
                    rows: Int,
                    sql: (Int) -> String,
                ): GraphStatement = cache.getOrPut(rows) { driver.prepare(sql(rows)) }

                fun flushEntities() {
                    if (entityBatch.isEmpty()) return
                    val rows = entityBatch.size
                    val statement = statementFor(entityStatements, rows) {
                        buildEntityBatchSql(rows)
                    }
                    statement.reset()
                    statement.clearBindings()
                    var bindIndex = 1
                    val seedIdByKey = HashMap<String, Long>(rows * 2)
                    for (row in entityBatch) {
                        statement.bindText(bindIndex++, row.source)
                        statement.bindText(bindIndex++, row.sourceId)
                        statement.bindText(bindIndex++, row.name)
                        statement.bindText(bindIndex++, row.normalizedName)
                        statement.bindText(bindIndex++, row.kind)
                        statement.bindText(bindIndex++, row.categories)
                        statement.bindText(bindIndex++, row.tags)
                        statement.bindText(bindIndex++, row.aliases)
                        statement.bindDouble(bindIndex++, row.popularity)
                        if (row.releaseYear == null) {
                            statement.bindNull(bindIndex++)
                        } else {
                            statement.bindLong(bindIndex++, row.releaseYear.toLong())
                        }
                        if (row.startYear == null) {
                            statement.bindNull(bindIndex++)
                        } else {
                            statement.bindLong(bindIndex++, row.startYear.toLong())
                        }
                        statement.bindText(bindIndex++, row.extra)
                        statement.bindLong(bindIndex++, row.lastSynced)
                        seedIdByKey["${row.kind}\u0000${row.normalizedName}"] = row.seedId
                    }
                    var returned = 0
                    while (statement.step()) {
                        val dbId = statement.getLong(0)
                        val kind = statement.getText(1)
                        val normalizedName = statement.getText(2)
                        val seedId = seedIdByKey.remove("$kind\u0000$normalizedName")
                            ?: throw SeedFormatException(
                                "Entity upsert returned an unexpected row for '$kind'/'$normalizedName'",
                            )
                        if (dbId <= 0L) {
                            throw SeedFormatException("Entity upsert for seed id $seedId returned invalid id $dbId")
                        }
                        seedIdToDbId[seedId.toInt()] = dbId
                        returned++
                    }
                    if (returned != rows) {
                        throw SeedFormatException(
                            "Entity upsert returned $returned ids for a batch of $rows",
                        )
                    }
                    entityBatch.clear()
                }

                fun flushRelations() {
                    if (relationBatch.isEmpty()) return
                    val rows = relationBatch.size
                    val statement = statementFor(relationStatements, rows) {
                        buildRelationBatchSql(rows)
                    }
                    statement.reset()
                    statement.clearBindings()
                    var bindIndex = 1
                    for (row in relationBatch) {
                        statement.bindLong(bindIndex++, row.subjectDbId)
                        statement.bindText(bindIndex++, row.predicate)
                        statement.bindLong(bindIndex++, row.objectDbId)
                        statement.bindDouble(bindIndex++, row.weight)
                    }
                    statement.step()
                    relationBatch.clear()
                }

                fun flushFreshEntities() {
                    if (freshEntityRows == 0) return
                    driver.exec(freshEntitySql.toString())
                    freshEntitySql.setLength(FRESH_ENTITY_INSERT_PREFIX.length)
                    freshEntityRows = 0
                }

                fun flushFreshRelations() {
                    if (freshRelationRows == 0) return
                    driver.exec(freshRelationSql.toString())
                    freshRelationSql.setLength(FRESH_RELATION_INSERT_PREFIX.length)
                    freshRelationRows = 0
                }

                try {
                    var rowOrdinal = 0
                    while (true) {
                        if ((rowOrdinal and 0xFF) == 0) checkpoint()
                        rowOrdinal++
                        val line = reader.readLine() ?: break
                        contentDigest.update(line.toByteArray(Charsets.UTF_8))
                        contentDigest.update('\n'.code.toByte())

                        when {
                            line.startsWith("E\t") -> {
                                if (seenRelation) {
                                    throw SeedFormatException("Entity row found after relation rows")
                                }
                                if (entityCount >= manifest.entityCount) {
                                    throw SeedFormatException(
                                        "Seed contains more than ${manifest.entityCount} entity rows",
                                    )
                                }
                                if (freshDatabase) {
                                    appendFreshEntitySql(
                                        line = line,
                                        expectedId = expectedEntityId,
                                        entityTotal = manifest.entityCount,
                                        cache = listParseCache,
                                        sb = freshEntitySql,
                                        firstInBatch = freshEntityRows == 0,
                                    )
                                    seedIdToDbId[expectedEntityId.toInt()] = expectedEntityId
                                    freshEntityRows++
                                } else {
                                    val parsed = parseEntityRow(
                                        line = line,
                                        expectedId = expectedEntityId,
                                        entityTotal = manifest.entityCount,
                                        listParseCache = listParseCache,
                                    )
                                    entityBatch += parsed
                                }
                                entityCount++
                                expectedEntityId++
                                if (freshDatabase) {
                                    if (freshEntityRows >= FRESH_SQL_BATCH_ROWS) flushFreshEntities()
                                } else if (entityBatch.size >= entityBatchLimit) {
                                    flushEntities()
                                }
                            }

                            line.startsWith("R\t") -> {
                                seenRelation = true
                                if (entityCount != manifest.entityCount) {
                                    throw SeedFormatException("Relation rows found before all entities")
                                }
                                if (freshDatabase) {
                                    if (freshEntityRows > 0) flushFreshEntities()
                                } else if (entityBatch.isNotEmpty()) {
                                    flushEntities()
                                }
                                if (relationCount >= manifest.relationCount) {
                                    throw SeedFormatException(
                                        "Seed contains more than ${manifest.relationCount} relation rows",
                                    )
                                }
                                if (freshDatabase) {
                                    appendFreshRelationSql(
                                        line = line,
                                        entityTotal = manifest.entityCount,
                                        seedIdToDbId = seedIdToDbId,
                                        sb = freshRelationSql,
                                        firstInBatch = freshRelationRows == 0,
                                        orderOut = freshOrder,
                                    )
                                    val seedSubject = freshOrder.subject
                                    val predicate = freshOrder.predicate
                                    val seedObject = freshOrder.obj
                                    if (hasRelation) {
                                        val inOrder = seedSubject > lastSubject ||
                                            (
                                                seedSubject == lastSubject && (
                                                    predicate > lastPredicate ||
                                                        (predicate == lastPredicate && seedObject > lastObject)
                                                    )
                                                )
                                        if (!inOrder) {
                                            throw SeedFormatException("Relation rows must be strictly sorted")
                                        }
                                    }
                                    hasRelation = true
                                    lastSubject = seedSubject
                                    lastObject = seedObject
                                    lastPredicate = predicate
                                    freshRelationRows++
                                } else {
                                    val parsed = parseRelationRow(
                                        line = line,
                                        entityTotal = manifest.entityCount,
                                        seedIdToDbId = seedIdToDbId,
                                    )
                                    if (hasRelation) {
                                        val inOrder = parsed.seedSubject > lastSubject ||
                                            (
                                                parsed.seedSubject == lastSubject && (
                                                    parsed.predicate > lastPredicate ||
                                                        (parsed.predicate == lastPredicate && parsed.seedObject > lastObject)
                                                    )
                                                )
                                        if (!inOrder) {
                                            throw SeedFormatException("Relation rows must be strictly sorted")
                                        }
                                    }
                                    hasRelation = true
                                    lastSubject = parsed.seedSubject
                                    lastObject = parsed.seedObject
                                    lastPredicate = parsed.predicate
                                    relationBatch += parsed
                                }
                                relationCount++
                                if (freshDatabase) {
                                    if (freshRelationRows >= FRESH_SQL_BATCH_ROWS) flushFreshRelations()
                                } else if (relationBatch.size >= relationBatchLimit) {
                                    flushRelations()
                                }
                            }

                            else -> throw SeedFormatException(
                                "Unexpected seed row prefix: '${line.take(20)}'",
                            )
                        }

                        val processed = entityCount + relationCount
                        if (processed - lastReportedRows >= PROGRESS_ROW_STEP) {
                            lastReportedRows = processed
                            publish(
                                SeedImportPhase.Importing(
                                    entities = entityCount,
                                    relations = relationCount,
                                    totalEntities = manifest.entityCount,
                                    totalRelations = manifest.relationCount,
                                ),
                                onProgress,
                            )
                        }
                    }
                    if (freshDatabase) {
                        if (freshEntityRows > 0) flushFreshEntities()
                        if (freshRelationRows > 0) flushFreshRelations()
                    } else {
                        if (entityBatch.isNotEmpty()) flushEntities()
                        if (relationBatch.isNotEmpty()) flushRelations()
                    }
                } finally {
                    for (statement in entityStatements.values) {
                        try {
                            statement.close()
                        } catch (_: Throwable) {
                            // Best-effort cleanup; original failure wins.
                        }
                    }
                    for (statement in relationStatements.values) {
                        try {
                            statement.close()
                        } catch (_: Throwable) {
                            // Best-effort cleanup; original failure wins.
                        }
                    }
                }

                val fileSha256 = hex(fileDigest.digest())
                if (entityCount != manifest.entityCount) {
                    throw SeedFormatException(
                        "Entity count mismatch: manifest=${manifest.entityCount}, streamed=$entityCount",
                    )
                }
                if (relationCount != manifest.relationCount) {
                    throw SeedFormatException(
                        "Relation count mismatch: manifest=${manifest.relationCount}, streamed=$relationCount",
                    )
                }
                val contentSha256 = hex(contentDigest.digest())
                if (contentSha256 != manifest.contentSha256) {
                    throw SeedFormatException(
                        "Content SHA-256 mismatch: manifest=${manifest.contentSha256}, streamed=$contentSha256",
                    )
                }
                publish(
                    SeedImportPhase.Importing(
                        entities = entityCount,
                        relations = relationCount,
                        totalEntities = manifest.entityCount,
                        totalRelations = manifest.relationCount,
                    ),
                    onProgress,
                )

                if (freshDatabase) {
                    for (statement in EntityGraphSchema.SECONDARY_INDEX_STATEMENTS) driver.exec(statement)
                }
                checkpoint()
                // Recreate the exact FTS sync triggers before rebuilding the index once.
                for (statement in EntityGraphSchema.FTS_TRIGGER_STATEMENTS) driver.exec(statement)
                publish(SeedImportPhase.IndexingFts, onProgress)
                driver.exec("INSERT INTO entities_fts(entities_fts) VALUES('rebuild')")
                driver.exec("INSERT INTO entities_fts(entities_fts) VALUES('optimize')")
                checkpoint()

                core.setMeta(META_SEED_SCHEMA_VERSION, manifest.schemaVersion.toString())
                core.setMeta(META_SEED_CONTENT_SHA256, manifest.contentSha256)
                core.setMeta(META_SEED_FILE_SHA256, fileSha256)
                core.setMeta(META_SEED_ENTITY_COUNT, manifest.entityCount.toString())
                core.setMeta(META_SEED_RELATION_COUNT, manifest.relationCount.toString())
                core.setMeta(META_SEED_IMPORTED_AT, nowMs.coerceAtLeast(0).toString())

                SeedImportResult.Imported(
                    entityCount = manifest.entityCount,
                    relationCount = manifest.relationCount,
                    schemaVersion = manifest.schemaVersion,
                    contentSha256 = manifest.contentSha256,
                    fileSha256 = fileSha256,
                    durationMs = elapsedMs(startedAtNanos),
                )
            }
            // Commit completed; truncate the WAL so the device does not keep a giant -wal file.
            try {
                driver.exec("PRAGMA wal_checkpoint(TRUNCATE)")
            } catch (_: Throwable) {
                // The committed import is valid even if a checkpoint is temporarily unavailable.
            }
            result
        } finally {
            // Restore connection state and guarantee the FTS triggers exist even after rollback.
            try {
                driver.exec("PRAGMA synchronous = $previousSynchronous")
            } catch (_: Throwable) {
                // Best-effort restore; the original failure (if any) wins.
            }
            try {
                driver.exec("PRAGMA cache_size = $previousCacheSize")
            } catch (_: Throwable) {
                // Best-effort restore.
            }
            try {
                driver.exec("PRAGMA temp_store = $previousTempStore")
            } catch (_: Throwable) {
                // Best-effort restore.
            }
            try {
                driver.exec("PRAGMA wal_autocheckpoint = $previousAutoCheckpoint")
            } catch (_: Throwable) {
                // Best-effort restore.
            }
            try {
                for (statement in EntityGraphSchema.FTS_TRIGGER_STATEMENTS) driver.exec(statement)
            } catch (_: Throwable) {
                // The rollback already restores triggers that existed before this import.
            }
        }
    }

    private fun pragmaLong(name: String, default: Long): Long {
        var value = default
        try {
            driver.query("PRAGMA $name") { row -> value = row.long(0) }
        } catch (_: Throwable) {
            value = default
        }
        return value
    }

    private fun parseEntityRow(
        line: String,
        expectedId: Long,
        entityTotal: Int,
        listParseCache: MutableMap<String, String>,
    ): ParsedEntity {
        val fields = line.split('\t')
        if (fields.size != 15) {
            throw SeedFormatException("Entity row must have 15 columns (got ${fields.size})")
        }
        val seedId = fields[1].toLongOrNull()
            ?: throw SeedFormatException("Invalid entity id '${fields[1]}'")
        if (seedId != expectedId) {
            throw SeedFormatException("Entity ids must be sequential: expected $expectedId, got $seedId")
        }
        if (seedId !in 1L..entityTotal.toLong()) {
            throw SeedFormatException("Entity id $seedId out of manifest range")
        }
        val source = fields[2]
        val sourceId = fields[3]
        val name = fields[4]
        val normalizedName = fields[5]
        val kind = fields[6]
        if (source.isBlank() || sourceId.isBlank() || name.isBlank() || normalizedName.isBlank()) {
            throw SeedFormatException("Entity $seedId has a blank required field")
        }
        if (kind !in ALLOWED_KINDS) {
            throw SeedFormatException("Entity $seedId has unknown kind '$kind'")
        }
        val categories = parseCachedJsonStringList(fields[7], "categories", seedId, listParseCache)
        val tags = parseCachedJsonStringList(fields[8], "tags", seedId, listParseCache)
        val aliases = parseCachedJsonStringList(fields[9], "aliases", seedId, listParseCache)
        val popularity = fields[10].toDoubleOrNull()?.takeIf { it.isFinite() && it in 0.0..1.0 }
            ?: throw SeedFormatException("Entity $seedId has invalid popularity '${fields[10]}'")
        val releaseYear = parseOptionalYear(fields[11], "release_year", seedId)
        val startYear = parseOptionalYear(fields[12], "start_year", seedId)
        val extra = fields[13]
        if (extra.length > MAX_EXTRA_CHARS) {
            throw SeedFormatException("Entity $seedId extra exceeds $MAX_EXTRA_CHARS chars")
        }
        val lastSynced = fields[14].toLongOrNull()?.takeIf { it > 0L }
            ?: throw SeedFormatException("Entity $seedId has invalid last_synced '${fields[14]}'")

        return ParsedEntity(
            seedId = seedId,
            source = source,
            sourceId = sourceId,
            name = name.trim().take(EntityTextPolicy.MAX_NAME_CHARS),
            normalizedName = normalizedName,
            kind = kind,
            categories = categories,
            tags = tags,
            aliases = aliases,
            popularity = popularity,
            releaseYear = releaseYear,
            startYear = startYear,
            extra = extra,
            lastSynced = lastSynced,
        )
    }

    private fun parseRelationRow(
        line: String,
        entityTotal: Int,
        seedIdToDbId: LongArray,
    ): ParsedRelation {
        val fields = line.split('\t')
        if (fields.size != 5) {
            throw SeedFormatException("Relation row must have 5 columns (got ${fields.size})")
        }
        val subject = fields[1].toLongOrNull()
            ?: throw SeedFormatException("Invalid relation subject id '${fields[1]}'")
        val predicate = fields[2]
        if (!PREDICATE_REGEX.matches(predicate)) {
            throw SeedFormatException("Invalid relation predicate '$predicate'")
        }
        val obj = fields[3].toLongOrNull()
            ?: throw SeedFormatException("Invalid relation object id '${fields[3]}'")
        if (subject !in 1L..entityTotal.toLong() || obj !in 1L..entityTotal.toLong()) {
            throw SeedFormatException("Relation endpoint out of manifest range: $subject -> $obj")
        }
        if (subject == obj) {
            throw SeedFormatException("Relation must not self-reference entity $subject")
        }
        val weight = fields[4].toDoubleOrNull()?.takeIf { it.isFinite() && it in 0.0..1.0 }
            ?: throw SeedFormatException("Relation has invalid weight '${fields[4]}'")
        val subjectDbId = seedIdToDbId[subject.toInt()]
        val objectDbId = seedIdToDbId[obj.toInt()]
        if (subjectDbId <= 0L || objectDbId <= 0L) {
            throw SeedFormatException("Relation references an unmapped entity: $subject -> $obj")
        }
        return ParsedRelation(
            seedSubject = subject,
            predicate = predicate,
            seedObject = obj,
            subjectDbId = subjectDbId,
            objectDbId = objectDbId,
            weight = weight,
        )
    }

    private fun parseOptionalYear(raw: String, field: String, seedId: Long): Int? {
        if (raw.isEmpty()) return null
        val year = raw.toIntOrNull()?.takeIf { it in 1000..2100 }
            ?: throw SeedFormatException("Entity $seedId has invalid $field '$raw'")
        return year
    }

    private class FreshRelationOrder {
        var subject: Long = 0
        var predicate: String = ""
        var obj: Long = 0
    }

    private fun nextTabOrThrow(line: String, from: Int, message: String): Int {
        val index = line.indexOf('\t', from)
        if (index < 0) throw SeedFormatException(message)
        return index
    }

    private fun hasNonWhitespace(line: String, start: Int, end: Int): Boolean {
        var i = start
        while (i < end) {
            if (!line[i].isWhitespace()) return true
            i++
        }
        return false
    }

    private fun parseLongRange(line: String, start: Int, end: Int): Long? {
        if (start >= end) return null
        var i = start
        val first = line[i]
        if (first !in '0'..'9') return null
        var value = 0L
        while (i < end) {
            val ch = line[i++]
            if (ch !in '0'..'9') return null
            value = value * 10 + (ch - '0')
            if (value < 0L) return null
        }
        return value
    }

    private fun parseYearRange(line: String, start: Int, end: Int): Int? {
        val value = parseLongRange(line, start, end) ?: return null
        if (value !in 1000L..2100L) return null
        return value.toInt()
    }

    private fun parseListRange(
        line: String,
        start: Int,
        end: Int,
        field: String,
        seedId: Long,
        cache: MutableMap<String, String>,
    ): String {
        if (start >= end) return ""
        if (end - start == 2 && line[start] == '[' && line[start + 1] == ']') return ""
        val raw = line.substring(start, end)
        return parseCachedJsonStringList(raw, field, seedId, cache)
    }

    private fun appendSqlStringRange(sb: StringBuilder, value: CharSequence, start: Int, end: Int) {
        sb.append('\'')
        var chunkStart = start
        var i = start
        while (i < end) {
            if (value[i] == '\'') {
                if (i > chunkStart) sb.append(value, chunkStart, i)
                sb.append("''")
                chunkStart = i + 1
            }
            i++
        }
        if (chunkStart < end) sb.append(value, chunkStart, end)
        sb.append('\'')
    }

    private fun appendFreshEntitySql(
        line: String,
        expectedId: Long,
        entityTotal: Int,
        cache: MutableMap<String, String>,
        sb: StringBuilder,
        firstInBatch: Boolean,
    ) {
        var pos = 2
        val idEnd = nextTabOrThrow(line, pos, "Entity row has too few columns")
        val seedId = parseLongRange(line, pos, idEnd)
            ?: throw SeedFormatException("Invalid entity id")
        if (seedId != expectedId) {
            throw SeedFormatException("Entity ids must be sequential: expected $expectedId, got $seedId")
        }
        if (seedId !in 1L..entityTotal.toLong()) {
            throw SeedFormatException("Entity id $seedId out of manifest range")
        }
        if (!firstInBatch) sb.append(',')
        sb.append('(').append(seedId)
        pos = idEnd + 1

        val sourceEnd = nextTabOrThrow(line, pos, "Entity row has too few columns")
        if (!hasNonWhitespace(line, pos, sourceEnd)) {
            throw SeedFormatException("Entity $seedId has a blank required field")
        }
        sb.append(','); appendSqlStringRange(sb, line, pos, sourceEnd)
        pos = sourceEnd + 1

        val sourceIdEnd = nextTabOrThrow(line, pos, "Entity row has too few columns")
        if (!hasNonWhitespace(line, pos, sourceIdEnd)) {
            throw SeedFormatException("Entity $seedId has a blank required field")
        }
        sb.append(','); appendSqlStringRange(sb, line, pos, sourceIdEnd)
        pos = sourceIdEnd + 1

        val nameEnd = nextTabOrThrow(line, pos, "Entity row has too few columns")
        if (!hasNonWhitespace(line, pos, nameEnd)) {
            throw SeedFormatException("Entity $seedId has a blank required field")
        }
        var nameStart = pos
        var trimmedNameEnd = nameEnd
        while (nameStart < trimmedNameEnd && line[nameStart].isWhitespace()) nameStart++
        while (trimmedNameEnd > nameStart && line[trimmedNameEnd - 1].isWhitespace()) trimmedNameEnd--
        if (trimmedNameEnd - nameStart > EntityTextPolicy.MAX_NAME_CHARS) {
            trimmedNameEnd = nameStart + EntityTextPolicy.MAX_NAME_CHARS
        }
        sb.append(','); appendSqlStringRange(sb, line, nameStart, trimmedNameEnd)
        pos = nameEnd + 1

        val normEnd = nextTabOrThrow(line, pos, "Entity row has too few columns")
        if (!hasNonWhitespace(line, pos, normEnd)) {
            throw SeedFormatException("Entity $seedId has a blank required field")
        }
        sb.append(','); appendSqlStringRange(sb, line, pos, normEnd)
        pos = normEnd + 1

        val kindEnd = nextTabOrThrow(line, pos, "Entity row has too few columns")
        val kind = line.substring(pos, kindEnd)
        if (kind !in ALLOWED_KINDS) {
            throw SeedFormatException("Entity $seedId has unknown kind '$kind'")
        }
        sb.append(','); appendSqlStringRange(sb, line, pos, kindEnd)
        pos = kindEnd + 1

        val categoriesEnd = nextTabOrThrow(line, pos, "Entity row has too few columns")
        val categories = parseListRange(line, pos, categoriesEnd, "categories", seedId, cache)
        sb.append(','); appendSqlStringRange(sb, categories, 0, categories.length)
        pos = categoriesEnd + 1

        val tagsEnd = nextTabOrThrow(line, pos, "Entity row has too few columns")
        val tags = parseListRange(line, pos, tagsEnd, "tags", seedId, cache)
        sb.append(','); appendSqlStringRange(sb, tags, 0, tags.length)
        pos = tagsEnd + 1

        val aliasesEnd = nextTabOrThrow(line, pos, "Entity row has too few columns")
        val aliases = parseListRange(line, pos, aliasesEnd, "aliases", seedId, cache)
        sb.append(','); appendSqlStringRange(sb, aliases, 0, aliases.length)
        pos = aliasesEnd + 1

        val popEnd = nextTabOrThrow(line, pos, "Entity row has too few columns")
        val popText = line.substring(pos, popEnd)
        val popularity = popText.toDoubleOrNull()?.takeIf { it.isFinite() && it in 0.0..1.0 }
            ?: throw SeedFormatException("Entity $seedId has invalid popularity '$popText'")
        sb.append(',').append(popText)
        pos = popEnd + 1

        val yearEnd = nextTabOrThrow(line, pos, "Entity row has too few columns")
        sb.append(',')
        if (pos == yearEnd) {
            sb.append("NULL")
        } else {
            val year = parseYearRange(line, pos, yearEnd)
                ?: throw SeedFormatException("Entity $seedId has invalid release_year")
            sb.append(year)
        }
        pos = yearEnd + 1

        val startYearEnd = nextTabOrThrow(line, pos, "Entity row has too few columns")
        sb.append(',')
        if (pos == startYearEnd) {
            sb.append("NULL")
        } else {
            val year = parseYearRange(line, pos, startYearEnd)
                ?: throw SeedFormatException("Entity $seedId has invalid start_year")
            sb.append(year)
        }
        pos = startYearEnd + 1

        val extraEnd = nextTabOrThrow(line, pos, "Entity row has too few columns")
        if (extraEnd - pos > MAX_EXTRA_CHARS) {
            throw SeedFormatException("Entity $seedId extra exceeds $MAX_EXTRA_CHARS chars")
        }
        sb.append(','); appendSqlStringRange(sb, line, pos, extraEnd)
        pos = extraEnd + 1

        if (line.indexOf('\t', pos) >= 0) {
            throw SeedFormatException("Entity row must have 15 columns")
        }
        val lastSynced = parseLongRange(line, pos, line.length)?.takeIf { it > 0L }
            ?: throw SeedFormatException("Entity $seedId has invalid last_synced")
        sb.append(',').append(lastSynced).append(')')
    }

    private fun appendFreshRelationSql(
        line: String,
        entityTotal: Int,
        seedIdToDbId: LongArray,
        sb: StringBuilder,
        firstInBatch: Boolean,
        orderOut: FreshRelationOrder,
    ) {
        var pos = 2
        val subjectEnd = nextTabOrThrow(line, pos, "Relation row has too few columns")
        val subject = parseLongRange(line, pos, subjectEnd)
            ?: throw SeedFormatException("Invalid relation subject id")
        pos = subjectEnd + 1
        val predicateEnd = nextTabOrThrow(line, pos, "Relation row has too few columns")
        if (pos >= predicateEnd) throw SeedFormatException("Invalid relation predicate ''")
        var p = pos
        val firstChar = line[p]
        if (firstChar !in 'a'..'z') {
            throw SeedFormatException("Invalid relation predicate '${line.substring(pos, predicateEnd)}'")
        }
        p++
        while (p < predicateEnd) {
            val ch = line[p++]
            if (!(ch in 'a'..'z' || ch in '0'..'9' || ch == '_')) {
                throw SeedFormatException("Invalid relation predicate '${line.substring(pos, predicateEnd)}'")
            }
        }
        val predicate = line.substring(pos, predicateEnd)
        pos = predicateEnd + 1
        val objEnd = nextTabOrThrow(line, pos, "Relation row has too few columns")
        val obj = parseLongRange(line, pos, objEnd)
            ?: throw SeedFormatException("Invalid relation object id")
        pos = objEnd + 1
        if (line.indexOf('\t', pos) >= 0) {
            throw SeedFormatException("Relation row must have 5 columns")
        }
        val weightText = line.substring(pos)
        val weight = weightText.toDoubleOrNull()?.takeIf { it.isFinite() && it in 0.0..1.0 }
            ?: throw SeedFormatException("Relation has invalid weight '$weightText'")
        if (subject !in 1L..entityTotal.toLong() || obj !in 1L..entityTotal.toLong()) {
            throw SeedFormatException("Relation endpoint out of manifest range: $subject -> $obj")
        }
        if (subject == obj) {
            throw SeedFormatException("Relation must not self-reference entity $subject")
        }
        val subjectDbId = seedIdToDbId[subject.toInt()]
        val objectDbId = seedIdToDbId[obj.toInt()]
        if (subjectDbId <= 0L || objectDbId <= 0L) {
            throw SeedFormatException("Relation references an unmapped entity: $subject -> $obj")
        }
        if (!firstInBatch) sb.append(',')
        sb.append('(').append(subjectDbId).append(',')
        appendSqlStringRange(sb, predicate, 0, predicate.length)
        sb.append(',').append(objectDbId).append(',').append(weightText).append(')')
        orderOut.subject = subject
        orderOut.predicate = predicate
        orderOut.obj = obj
    }

    private fun parseCachedJsonStringList(
        raw: String,
        field: String,
        seedId: Long,
        cache: MutableMap<String, String>,
    ): String {
        if (raw.isEmpty()) return ""
        if (raw == "[]") return ""
        val cached = cache[raw]
        if (cached != null) return cached
        val parsed = parseJsonStringList(raw, field, seedId)
        if (cache.size < 150_000) cache[raw] = parsed
        return parsed
    }

    private fun parseJsonStringList(raw: String, field: String, seedId: Long): String {
        if (raw.isEmpty()) return ""
        if (raw == "[]") return ""
        if (raw.indexOf('\\') < 0 && raw.indexOf('\n') < 0 && raw.indexOf('\r') < 0) {
            return parseSimpleJsonStringList(raw, field, seedId)
        }
        val length = raw.length
        var index = 0
        fun skipWhitespace() {
            while (index < length) {
                when (raw[index]) {
                    ' ', '\t', '\r', '\n' -> index++
                    else -> return
                }
            }
        }
        fun invalid(reason: String): Nothing =
            throw SeedFormatException("Entity $seedId has invalid $field JSON: $reason")

        skipWhitespace()
        if (index >= length || raw[index] != '[') invalid("expected array")
        index++
        val out = StringBuilder(raw.length)
        var count = 0
        while (true) {
            skipWhitespace()
            if (index >= length) invalid("unterminated array")
            if (raw[index] == ']') {
                index++
                break
            }
            if (count > 0) out.append('\n')
            if (raw[index] != '"') invalid("entries must be strings")
            index++
            val valueStart = out.length
            var nonBlank = false
            var closed = false
            while (index < length) {
                val ch = raw[index++]
                when (ch) {
                    '"' -> {
                        closed = true
                        break
                    }
                    '\\' -> {
                        if (index >= length) invalid("truncated escape")
                        val esc = raw[index++]
                        when (esc) {
                            '"', '\\', '/' -> {
                                out.append(esc)
                                nonBlank = true
                            }
                            'b' -> {
                                out.append('\b')
                                nonBlank = true
                            }
                            'f' -> {
                                out.append('\u000C')
                                nonBlank = true
                            }
                            'n' -> invalid("newline in entry")
                            'r' -> {
                                out.append('\r')
                                nonBlank = true
                            }
                            't' -> {
                                out.append('\t')
                                nonBlank = true
                            }
                            'u' -> {
                                if (index + 4 > length) invalid("truncated unicode escape")
                                var code = 0
                                repeat(4) {
                                    val digit = raw[index++]
                                    val value = when (digit) {
                                        in '0'..'9' -> digit - '0'
                                        in 'a'..'f' -> digit - 'a' + 10
                                        in 'A'..'F' -> digit - 'A' + 10
                                        else -> invalid("bad unicode escape")
                                    }
                                    code = (code shl 4) or value
                                }
                                if (code == 0x1f) invalid("control character in entry")
                                val decoded = code.toChar()
                                if (!decoded.isWhitespace()) nonBlank = true
                                out.append(decoded)
                            }
                            else -> invalid("bad escape")
                        }
                    }
                    else -> {
                        if (ch == '\u001f' || ch == '\n' || ch == '\r') invalid("control character in entry")
                        if (!ch.isWhitespace()) nonBlank = true
                        out.append(ch)
                    }
                }
            }
            if (!closed) invalid("unterminated string")
            if (!nonBlank) {
                out.setLength(valueStart)
                invalid("blank entry")
            }
            count++
            skipWhitespace()
            if (index >= length) invalid("unterminated array")
            when (raw[index]) {
                ',' -> {
                    index++
                    skipWhitespace()
                    if (index < length && raw[index] == ']') invalid("trailing comma")
                }
                ']' -> {
                    index++
                    break
                }
                else -> invalid("expected comma or closing bracket")
            }
        }
        skipWhitespace()
        if (index != length) invalid("trailing characters")
        if (count == 0) return ""
        return out.toString()
    }

    private fun parseSimpleJsonStringList(raw: String, field: String, seedId: Long): String {
        fun invalid(reason: String): Nothing =
            throw SeedFormatException("Entity $seedId has invalid $field JSON: $reason")
        val length = raw.length
        var index = 0
        while (index < length && (raw[index] == ' ' || raw[index] == '\t')) index++
        if (index >= length || raw[index] != '[') invalid("expected array")
        index++
        val out = StringBuilder(raw.length)
        var count = 0
        while (true) {
            while (index < length && (raw[index] == ' ' || raw[index] == '\t')) index++
            if (index >= length) invalid("unterminated array")
            if (raw[index] == ']') {
                index++
                break
            }
            if (count > 0) out.append('\n')
            if (raw[index] != '"') invalid("entries must be strings")
            val start = index + 1
            val end = raw.indexOf('"', start)
            if (end < 0) invalid("unterminated string")
            if (end == start) invalid("blank entry")
            var blank = true
            for (i in start until end) {
                val ch = raw[i]
                if (ch == '\u001f') invalid("control character in entry")
                if (!ch.isWhitespace()) {
                    blank = false
                    break
                }
            }
            if (blank) invalid("blank entry")
            out.append(raw, start, end)
            index = end + 1
            while (index < length && (raw[index] == ' ' || raw[index] == '\t')) index++
            if (index >= length) invalid("unterminated array")
            when (raw[index]) {
                ',' -> {
                    index++
                    var next = index
                    while (next < length && (raw[next] == ' ' || raw[next] == '\t')) next++
                    if (next < length && raw[next] == ']') invalid("trailing comma")
                }
                ']' -> {
                    index++
                    break
                }
                else -> invalid("expected comma or closing bracket")
            }
            count++
        }
        while (index < length && (raw[index] == ' ' || raw[index] == '\t')) index++
        if (index != length) invalid("trailing characters")
        return out.toString()
    }

    private fun parseManifest(line: String): SeedManifest {
        if (!line.startsWith("M\t")) {
            throw SeedFormatException("Seed manifest line must start with 'M\\t'")
        }
        val root = try {
            Json.parseToJsonElement(line.substring(2)) as? JsonObject
        } catch (error: Throwable) {
            throw SeedFormatException("Invalid seed manifest JSON", error)
        } ?: throw SeedFormatException("Seed manifest must be a JSON object")

        val format = root.stringField("format")
        if (format != FORMAT_NAME) {
            throw SeedFormatException("Unsupported seed format '$format'")
        }
        val magic = root.stringField("magic")
        if (magic != MAGIC) {
            throw SeedFormatException("Manifest magic mismatch: '$magic'")
        }
        val schemaVersion = root.intField("schema_version")
        if (schemaVersion != SUPPORTED_SCHEMA_VERSION) {
            throw SeedFormatException(
                "Unsupported seed schema version $schemaVersion (supported: $SUPPORTED_SCHEMA_VERSION)",
            )
        }
        val entityCount = root.intField("entity_count")
        if (entityCount !in 1..MAX_ENTITY_COUNT) {
            throw SeedFormatException("Manifest entity_count out of range: $entityCount")
        }
        val relationCount = root.intField("relation_count")
        if (relationCount !in 0..MAX_RELATION_COUNT) {
            throw SeedFormatException("Manifest relation_count out of range: $relationCount")
        }
        val contentSha256 = root.stringField("content_sha256")
        if (!SHA256_REGEX.matches(contentSha256)) {
            throw SeedFormatException("Manifest content_sha256 is not a lowercase SHA-256 hex digest")
        }
        return SeedManifest(
            schemaVersion = schemaVersion,
            entityCount = entityCount,
            relationCount = relationCount,
            contentSha256 = contentSha256,
        )
    }

    private fun JsonObject.stringField(key: String): String {
        val primitive = this[key] as? JsonPrimitive
            ?: throw SeedFormatException("Manifest is missing string field '$key'")
        if (!primitive.isString) {
            throw SeedFormatException("Manifest field '$key' must be a string")
        }
        return primitive.content
    }

    private fun JsonObject.intField(key: String): Int {
        val primitive = this[key] as? JsonPrimitive
            ?: throw SeedFormatException("Manifest is missing integer field '$key'")
        if (primitive.isString) {
            throw SeedFormatException("Manifest field '$key' must be an integer")
        }
        return primitive.content.toIntOrNull()
            ?: throw SeedFormatException("Manifest field '$key' is not a valid integer")
    }

    private fun elapsedMs(startedAtNanos: Long): Long =
        ((System.nanoTime() - startedAtNanos).coerceAtLeast(0L)) / 1_000_000L

    private fun hex(bytes: ByteArray): String {
        val chars = CharArray(bytes.size * 2)
        val digits = "0123456789abcdef"
        for (i in bytes.indices) {
            val value = bytes[i].toInt() and 0xff
            chars[i * 2] = digits[value ushr 4]
            chars[i * 2 + 1] = digits[value and 0x0f]
        }
        return String(chars)
    }

    private data class SeedManifest(
        val schemaVersion: Int,
        val entityCount: Int,
        val relationCount: Int,
        val contentSha256: String,
    )

    private data class ParsedEntity(
        val seedId: Long,
        val source: String,
        val sourceId: String,
        val name: String,
        val normalizedName: String,
        val kind: String,
        val categories: String,
        val tags: String,
        val aliases: String,
        val popularity: Double,
        val releaseYear: Int?,
        val startYear: Int?,
        val extra: String,
        val lastSynced: Long,
    )

    private data class ParsedRelation(
        val seedSubject: Long,
        val predicate: String,
        val seedObject: Long,
        val subjectDbId: Long,
        val objectDbId: Long,
        val weight: Double,
    )

    private class SeedFormatException(message: String, cause: Throwable? = null) : Exception(message, cause)

    companion object {
        const val ASSET_NAME: String = "entities_seed.bin"
        const val MAGIC: String = "FEEDER_ENTITY_SEED_V1"
        const val FORMAT_NAME: String = "feeder.entity_seed"
        const val SUPPORTED_SCHEMA_VERSION: Int = 1

        const val META_SEED_SCHEMA_VERSION: String = "seed_schema_version"
        const val META_SEED_CONTENT_SHA256: String = "seed_content_sha256"
        const val META_SEED_FILE_SHA256: String = "seed_file_sha256"
        const val META_SEED_ENTITY_COUNT: String = "seed_entity_count"
        const val META_SEED_RELATION_COUNT: String = "seed_relation_count"
        const val META_SEED_IMPORTED_AT: String = "seed_imported_at"

        private const val BUFFER_BYTES = 64 * 1024
        private const val PROGRESS_ROW_STEP = 2_000
        private const val MAX_EXTRA_CHARS = 512
        private const val MAX_ENTITY_COUNT = 5_000_000
        private const val MAX_RELATION_COUNT = 20_000_000

        // Upgrade path binds 64*13 = 832 entity vars and 96*4 = 384 relation vars, safely
        // below SQLite's classic 999 bound-variable limit. A fresh/empty database uses
        // generated multi-row literal INSERTs (100 rows/statement) to avoid millions of
        // per-value bind calls on device.
        private const val ENTITY_BATCH_ROWS = 64
        private const val FRESH_SQL_BATCH_ROWS = 400
        private const val RELATION_BATCH_ROWS = 96

        private const val FRESH_ENTITY_INSERT_PREFIX =
            "INSERT INTO entities(id, source, source_id, name, normalized_name, kind, categories, " +
                "tags, aliases, popularity, release_year, start_year, extra, last_synced) VALUES "
        private const val FRESH_RELATION_INSERT_PREFIX =
            "INSERT INTO relations(subject_id, predicate, object_id, weight) VALUES "

        private val SHA256_REGEX = Regex("[0-9a-f]{64}")
        private val PREDICATE_REGEX = Regex("[a-z][a-z0-9_]*")

        private val ALLOWED_KINDS = setOf(
            EntityKinds.GAME,
            EntityKinds.MUSIC_ARTIST,
            EntityKinds.ALBUM,
            EntityKinds.FILM,
            EntityKinds.TV_SHOW,
            EntityKinds.ANIME,
            EntityKinds.BOOK,
            EntityKinds.ATHLETE,
            EntityKinds.TEAM,
            EntityKinds.CREATOR,
            EntityKinds.TECH,
            EntityKinds.SCIENCE,
            EntityKinds.HISTORY,
            EntityKinds.PLACE,
            EntityKinds.TOPIC,
            EntityKinds.OTHER,
        )

        private fun appendSqlString(sb: StringBuilder, value: String) {
            sb.append('\'')
            var start = 0
            for (i in value.indices) {
                if (value[i] == '\'') {
                    sb.append(value, start, i).append("''")
                    start = i + 1
                }
            }
            sb.append(value, start, value.length).append('\'')
        }

        private fun buildEntityBatchSql(rows: Int): String {
            val placeholder = "(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
            val values = List(rows) { placeholder }.joinToString(", ")
            return """
                INSERT INTO entities(
                    source, source_id, name, normalized_name, kind, categories, tags,
                    aliases, popularity, release_year, start_year, extra, last_synced
                ) VALUES $values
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
                RETURNING id, kind, normalized_name
            """.trimIndent()
        }

        private fun buildRelationBatchSql(rows: Int): String {
            val placeholder = "(?, ?, ?, ?)"
            val values = List(rows) { placeholder }.joinToString(", ")
            return """
                INSERT INTO relations(subject_id, predicate, object_id, weight)
                VALUES $values
                ON CONFLICT(subject_id, predicate, object_id) DO UPDATE SET
                    weight = excluded.weight
            """.trimIndent()
        }
    }
}
