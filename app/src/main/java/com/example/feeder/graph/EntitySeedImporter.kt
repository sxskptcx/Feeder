package com.example.feeder.graph

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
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
 * a single transaction, validated against the manifest (counts + canonical content SHA-256),
 * inserted with the FTS sync triggers temporarily dropped, then indexed in one FTS5 rebuild.
 * Any failure or cancellation rolls the whole transaction back and leaves `meta` untouched.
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

        var previousSynchronous = 1
        driver.query("PRAGMA synchronous") { row -> previousSynchronous = row.long(0).toInt() }
        driver.exec("PRAGMA synchronous = NORMAL")

        return try {
            core.transaction {
                for (drop in EntityGraphSchema.FTS_TRIGGER_DROP_STATEMENTS) driver.exec(drop)

                driver.prepare(UPSERT_ENTITY_SQL).use { entityStatement ->
                    driver.prepare(UPSERT_RELATION_SQL).use { relationStatement ->
                        while (true) {
                            checkpoint()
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
                                    val dbId = bindEntityRow(
                                        line = line,
                                        expectedId = expectedEntityId,
                                        entityTotal = manifest.entityCount,
                                        statement = entityStatement,
                                    )
                                    seedIdToDbId[expectedEntityId.toInt()] = dbId
                                    entityCount++
                                    expectedEntityId++
                                }

                                line.startsWith("R\t") -> {
                                    seenRelation = true
                                    if (entityCount != manifest.entityCount) {
                                        throw SeedFormatException("Relation rows found before all entities")
                                    }
                                    if (relationCount >= manifest.relationCount) {
                                        throw SeedFormatException(
                                            "Seed contains more than ${manifest.relationCount} relation rows",
                                        )
                                    }
                                    val bound = bindRelationRow(
                                        line = line,
                                        entityTotal = manifest.entityCount,
                                        seedIdToDbId = seedIdToDbId,
                                        statement = relationStatement,
                                    )
                                    val subject = bound.subject
                                    val predicate = bound.predicate
                                    val obj = bound.obj
                                    if (hasRelation) {
                                        val inOrder = subject > lastSubject ||
                                            (
                                                subject == lastSubject && (
                                                    predicate > lastPredicate ||
                                                        (predicate == lastPredicate && obj > lastObject)
                                                    )
                                                )
                                        if (!inOrder) {
                                            throw SeedFormatException("Relation rows must be strictly sorted")
                                        }
                                    }
                                    hasRelation = true
                                    lastSubject = subject
                                    lastObject = obj
                                    lastPredicate = predicate
                                    relationCount++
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
        } finally {
            // Restore connection state and guarantee the FTS triggers exist even after rollback.
            try {
                driver.exec("PRAGMA synchronous = $previousSynchronous")
            } catch (_: Throwable) {
                // Best-effort restore; the original failure (if any) wins.
            }
            try {
                for (statement in EntityGraphSchema.FTS_TRIGGER_STATEMENTS) driver.exec(statement)
            } catch (_: Throwable) {
                // The rollback already restores triggers that existed before this import.
            }
        }
    }

    private fun bindEntityRow(
        line: String,
        expectedId: Long,
        entityTotal: Int,
        statement: GraphStatement,
    ): Long {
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
        val categories = parseJsonStringList(fields[7], "categories", seedId)
        val tags = parseJsonStringList(fields[8], "tags", seedId)
        val aliases = parseJsonStringList(fields[9], "aliases", seedId)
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

        statement.reset()
        statement.clearBindings()
        statement.bindText(1, source)
        statement.bindText(2, sourceId)
        statement.bindText(3, name.trim().take(EntityTextPolicy.MAX_NAME_CHARS))
        statement.bindText(4, normalizedName)
        statement.bindText(5, kind)
        statement.bindText(6, categories)
        statement.bindText(7, tags)
        statement.bindText(8, aliases)
        statement.bindDouble(9, popularity)
        if (releaseYear == null) statement.bindNull(10) else statement.bindLong(10, releaseYear.toLong())
        if (startYear == null) statement.bindNull(11) else statement.bindLong(11, startYear.toLong())
        statement.bindText(12, extra)
        statement.bindLong(13, lastSynced)
        if (!statement.step()) {
            throw SeedFormatException("Entity upsert for seed id $seedId returned no id")
        }
        val dbId = statement.getLong(0)
        if (dbId <= 0L) {
            throw SeedFormatException("Entity upsert for seed id $seedId returned invalid id $dbId")
        }
        return dbId
    }

    private fun bindRelationRow(
        line: String,
        entityTotal: Int,
        seedIdToDbId: LongArray,
        statement: GraphStatement,
    ): ParsedRelationKey {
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

        statement.reset()
        statement.clearBindings()
        statement.bindLong(1, subjectDbId)
        statement.bindText(2, predicate)
        statement.bindLong(3, objectDbId)
        statement.bindDouble(4, weight)
        statement.step()
        return ParsedRelationKey(subject, predicate, obj)
    }

    private fun parseOptionalYear(raw: String, field: String, seedId: Long): Int? {
        if (raw.isEmpty()) return null
        val year = raw.toIntOrNull()?.takeIf { it in 1000..2100 }
            ?: throw SeedFormatException("Entity $seedId has invalid $field '$raw'")
        return year
    }

    private fun parseJsonStringList(raw: String, field: String, seedId: Long): String {
        if (raw.isEmpty()) return ""
        val element = try {
            Json.parseToJsonElement(raw)
        } catch (error: Throwable) {
            throw SeedFormatException("Entity $seedId has invalid $field JSON", error)
        }
        val array = element as? JsonArray
            ?: throw SeedFormatException("Entity $seedId $field must be a JSON array")
        if (array.isEmpty()) return ""
        val values = ArrayList<String>(array.size)
        for (item in array) {
            val primitive = item as? JsonPrimitive
                ?: throw SeedFormatException("Entity $seedId $field entries must be strings")
            if (!primitive.isString) {
                throw SeedFormatException("Entity $seedId $field entries must be strings")
            }
            val value = primitive.content
            if (value.isBlank() || value.contains('\n') || value.contains('\u001f')) {
                throw SeedFormatException("Entity $seedId $field contains an invalid entry")
            }
            values += value
        }
        return values.joinToString("\n")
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

    private data class ParsedRelationKey(
        val subject: Long,
        val predicate: String,
        val obj: Long,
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

        private val UPSERT_ENTITY_SQL = """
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
            RETURNING id
        """.trimIndent()

        private val UPSERT_RELATION_SQL = """
            INSERT INTO relations(subject_id, predicate, object_id, weight)
            VALUES (?, ?, ?, ?)
            ON CONFLICT(subject_id, predicate, object_id) DO UPDATE SET
                weight = excluded.weight
        """.trimIndent()
    }
}
